package cc.fishese.photometadataeditor;

import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructStat;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.FileDescriptor;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Append-only per-photo write-ahead records. This class does not edit photos. */
final class EditJournalStore {
    enum State {
        PREPARED(1), WRITE_STARTED(2), OUTPUT_VERIFIED(3), COMMITTED(4), RESTORE_STARTED(5), RESTORED(6), ABORTED(7), CLEANUP_STARTED(8), CLEANED(9), COMMITTED_CLEANUP_STARTED(10), COMMITTED_CLEANED(11);
        final int code;
        State(int code) { this.code = code; }
        static State fromCode(int code) throws IOException {
            for (State state : values()) if (state.code == code) return state;
            throw new IOException("Unknown journal state");
        }
    }
    private static final int MAGIC = 0x504d4a31, MAX_RECORDS = 16, RECORD_LENGTH = 4 + 4 + 32 + 4 + 4 + 32 + 32 + 32;
    private static final Map<Path, StructStat> ACTIVE_OPERATIONS = new HashMap<>();
    private static final Map<String, Map<Path, StructStat>> ACTIVE_PHOTOS = new HashMap<>();
    private final Path directory;
    private final Path suppliedRoot;
    private final StructStat directoryIdentity;
    private final DraftPreparationCheck beforePublication;
    private final DraftPreparationCheck beforeDirectorySync;
    private final PrivateDraftDurability.BeforeSync beforePrivateDraftSync;

    static final class Guard implements AutoCloseable {
        final String id;
        private final EditJournalStore store;
        private final Thread owner;
        private final FileChannel channel;
        private final FileLock lock;
        private final StructStat lockIdentity;
        private boolean closed;
        private TimestampLease timestampLease;

        private Guard(EditJournalStore store, String id, FileChannel channel, FileLock lock, StructStat lockIdentity) {
            this.store = store;
            this.owner = Thread.currentThread();
            this.id = id;
            this.channel = channel;
            this.lock = lock;
            this.lockIdentity = lockIdentity;
        }
        TimestampLease pinTimestampJournal() throws IOException {
            store.requirePhoto(this, id);
            if (timestampLease != null) throw new IOException("Another timestamp journal operation is active");
            timestampLease = new TimestampLease();
            return timestampLease;
        }

        final class TimestampLease implements Closeable {
            private TimestampLease() {}

            @Override public void close() throws IOException {
                if (Thread.currentThread() != owner) throw new IOException("Photo journal lock belongs to another thread");
                if (timestampLease == this) timestampLease = null;
            }
        }

        @Override public void close() throws IOException {
            if (Thread.currentThread() != owner) throw new IOException("Photo journal lock belongs to another thread");
            if (closed) return;
            if (timestampLease != null) throw new IOException("Close the timestamp coordinator before the photo lock");
            closed = true;
            try {
                closeOperation(null, channel, lock);
            } finally {
                store.releasePhotoReservation(id);
            }
        }
    }
    static final class OperationGuard implements AutoCloseable {
        private final EditJournalStore store;
        private final Thread owner;
        private final FileDescriptor directoryDescriptor;
        private final StructStat rootIdentity;
        private final FileChannel channel;
        private final FileLock lock;
        private final StructStat lockIdentity;
        private boolean closed;
        private TimestampLease timestampLease;

        private OperationGuard(EditJournalStore store, FileDescriptor directoryDescriptor, StructStat rootIdentity,
                               FileChannel channel, FileLock lock, StructStat lockIdentity) {
            this.store = store;
            this.owner = Thread.currentThread();
            this.directoryDescriptor = directoryDescriptor;
            this.rootIdentity = rootIdentity;
            this.channel = channel;
            this.lock = lock;
            this.lockIdentity = lockIdentity;
        }

        TimestampLease pinTimestampJournal() throws IOException {
            store.requireTimestampDirectory(this);
            if (timestampLease != null) throw new IOException("Another timestamp journal operation is active");
            timestampLease = new TimestampLease();
            return timestampLease;
        }

        final class TimestampLease implements Closeable {
            private TimestampLease() {}

            @Override public void close() throws IOException {
                if (Thread.currentThread() != owner) throw new IOException("Photo operation lock belongs to another thread");
                if (timestampLease == this) timestampLease = null;
            }
        }

        @Override public void close() throws IOException {
            if (Thread.currentThread() != owner) throw new IOException("Photo operation lock belongs to another thread");
            if (closed) return;
            if (timestampLease != null) throw new IOException("Close the timestamp journal guard before the photo operation lock");
            closed = true;
            try {
                closeOperation(directoryDescriptor, channel, lock);
            } finally {
                store.releaseOperationReservation();
            }
        }
    }
    static final class History {
        final List<State> states;
        private final byte[] lastHash;
        private History(List<State> states, byte[] lastHash) {
            this.states = Collections.unmodifiableList(new ArrayList<>(states)); this.lastHash = lastHash;
        }
        State last() { return states.isEmpty() ? null : states.get(states.size() - 1); }
    }
    EditJournalStore(Path directory) throws IOException {
        this(directory, DraftPreparationCheck.NONE, DraftPreparationCheck.NONE, path -> {});
    }

    /** Test seam for changing lock evidence between record sync and publication. */
    static EditJournalStore withPublicationProbe(Path directory, DraftPreparationCheck beforePublication) throws IOException {
        if (beforePublication == null) throw new IllegalArgumentException("Missing journal publication probe");
        return new EditJournalStore(directory, beforePublication, DraftPreparationCheck.NONE, path -> {});
    }

    static EditJournalStore withDirectorySyncProbeForTest(Path directory, DraftPreparationCheck beforeDirectorySync) throws IOException {
        if (beforeDirectorySync == null) throw new IllegalArgumentException("Missing journal directory sync probe");
        return new EditJournalStore(directory, DraftPreparationCheck.NONE, beforeDirectorySync, path -> {});
    }

    static EditJournalStore withPrivateDraftSyncProbeForTest(Path directory, PrivateDraftDurability.BeforeSync probe) throws IOException {
        if (probe == null) throw new IllegalArgumentException("Missing private draft sync probe");
        return new EditJournalStore(directory, DraftPreparationCheck.NONE, DraftPreparationCheck.NONE, probe);
    }

    private EditJournalStore(Path directory, DraftPreparationCheck beforePublication,
                             DraftPreparationCheck beforeDirectorySync, PrivateDraftDurability.BeforeSync beforePrivateDraftSync) throws IOException {
        if (directory == null) throw new IllegalArgumentException("Missing journal directory");
        Files.createDirectories(directory);
        if (!Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)) throw new IOException("Invalid journal directory");
        this.directory = directory.toRealPath();
        suppliedRoot = directory.toAbsolutePath().normalize().getParent();
        this.beforePublication = beforePublication;
        this.beforeDirectorySync = beforeDirectorySync;
        this.beforePrivateDraftSync = beforePrivateDraftSync;
        directoryIdentity = stat(this.directory);
        if (!OsConstants.S_ISDIR(directoryIdentity.st_mode)) throw new IOException("Invalid journal directory");
    }
    private static void validate(String id) {
        if (id == null || !id.matches("[a-f0-9]{32}")) throw new IllegalArgumentException("Invalid journal ID");
    }
    private Path record(String id, int index) {
        validate(id);
        if (index < 0 || index >= MAX_RECORDS) throw new IllegalArgumentException("Invalid journal index");
        return directory.resolve(id + "." + String.format(java.util.Locale.ROOT, "%02d", index) + ".journal");
    }
    Guard acquire(String id) throws IOException {
        validate(id);
        reservePhoto(id);
        FileChannel channel = null;
        FileLock lock = null;
        try {
            requireDirectoryIdentity(stat(directory));
            Path path = photoLockPath(id);
            createLockFileIfMissing(path);
            StructStat lockIdentity = photoLockIdentity(path);
            channel = FileChannel.open(path, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS);
            try {
                lock = channel.tryLock();
            } catch (OverlappingFileLockException busy) {
                throw new IOException("Another operation is using this photo", busy);
            }
            if (lock == null) throw new IOException("Another operation is using this photo");
            Guard guard = new Guard(this, id, channel, lock, lockIdentity);
            requirePhoto(guard, id);
            return guard;
        } catch (IOException | RuntimeException | Error failed) {
            try {
                closeOperation(null, channel, lock);
            } catch (IOException | RuntimeException | Error closing) {
                if (closing != failed) failed.addSuppressed(closing);
            } finally {
                releasePhotoReservation(id);
            }
            throw failed;
        }
    }
    /** Serializes app-owned batch execution, recovery and private-copy removal. */
    OperationGuard acquireOperation() throws IOException {
        reserveOperation();
        FileDescriptor descriptor = null;
        FileChannel channel = null;
        FileLock lock = null;
        try {
            requireDirectoryIdentity(stat(directory));
            descriptor = openDirectory(directory);
            requireHeldDirectory(descriptor);

            Path root = directory.getParent();
            StructStat rootIdentity = root == null ? null : stat(root);
            Path path = directory.resolve("operation.lock");
            createLockFileIfMissing(path);
            StructStat lockIdentity = operationLockIdentity(path);
            channel = FileChannel.open(path, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS);
            try {
                lock = channel.tryLock();
            } catch (OverlappingFileLockException busy) {
                throw new IOException("Another photo operation is running", busy);
            }
            if (lock == null) throw new IOException("Another photo operation is running");
            OperationGuard operation = new OperationGuard(this, descriptor, rootIdentity, channel, lock, lockIdentity);
            requireOperation(operation);
            return operation;
        } catch (IOException | RuntimeException | Error failed) {
            try {
                closeOperation(descriptor, channel, lock);
            } catch (IOException | RuntimeException | Error closing) {
                if (closing != failed) failed.addSuppressed(closing);
            } finally {
                releaseOperationReservation();
            }
            throw failed;
        }
    }

    void requireOperation(OperationGuard operation) throws IOException {
        if (operation == null || operation.store != this || operation.owner != Thread.currentThread()
            || operation.closed || !operation.lock.isValid()) {
            throw new IOException("Photo operation lock is unavailable for this operation");
        }
        requireHeldDirectory(operation.directoryDescriptor);
        // Cooperating processes leave the lock file in place. Detect pathname replacements
        // between checks, while the file lock itself is held on the opened channel.
        if (!sameIdentity(operation.lockIdentity, operationLockIdentity(directory.resolve("operation.lock")))) {
            throw new IOException("Photo operation lock file changed");
        }
    }

    /** Flushes journal entries before an operation uses them to authorize effects. */
    void syncForEffect(OperationGuard operation) throws IOException, InterruptedException {
        requireOperation(operation);
        checkSyncInterruption();
        beforeDirectorySync.check();
        requireOperation(operation);
        checkSyncInterruption();
        try {
            Os.fsync(operation.directoryDescriptor);
        } catch (ErrnoException | LinkageError failed) {
            throw new IOException("Photo journal directory sync failed", failed);
        }
        checkSyncInterruption();
        requireOperation(operation);
    }

    static void syncForEffect(Path root, String id, OperationGuard operation, Guard photo)
        throws IOException, InterruptedException {
        requirePhotoOperation(root, id, operation, photo);
        operation.store.syncForEffect(operation);
        requirePhotoOperation(root, id, operation, photo);
    }

    Path requireDraftRoot(OperationGuard operation, Guard photo, String id) throws IOException {
        requirePhotoOperation(operation, photo, id);
        requireTimestampRoot(operation);
        return directory.getParent();
    }

    void syncPrivateDraftForEffect(OperationGuard operation, Guard photo, PreparedDraftReview review,
                                   PrivateDraftDurability.Mode mode) throws Exception {
        Path root = requireDraftRoot(operation, photo, review.source.id);
        PrivateDraftDurability.sync(root.getParent(), root, this, operation, photo, review, mode, beforePrivateDraftSync);
    }

    private static void checkSyncInterruption() throws InterruptedException {
        if (Thread.currentThread().isInterrupted()) throw new InterruptedException("Photo journal directory sync interrupted");
    }

    LegacyTimestampQuarantine.Observation observeTimestampEvidence(OperationGuard operation) throws IOException {
        requireOperation(operation);
        LegacyTimestampQuarantine.Observation observed;
        try {
            requireTimestampRoot(operation);
            observed = LegacyTimestampQuarantine.inspect(directory);
            requireTimestampRoot(operation);
        } catch (IOException | RuntimeException untrusted) {
            observed = LegacyTimestampQuarantine.untrusted("Private draft storage identity could not be verified");
        }
        requireOperation(operation);
        return observed;
    }

    void requireNoTimestampEvidence(OperationGuard operation) throws IOException {
        LegacyTimestampQuarantine.Observation observed = observeTimestampEvidence(operation);
        if (observed.kind != LegacyTimestampQuarantine.Kind.CLEAR) throw new LegacyTimestampQuarantine.Blocked(observed);
    }

    static void requireNoTimestampEvidence(Path root, String id, OperationGuard operation, Guard photo) throws IOException {
        requirePhotoOperation(root, id, operation, photo);
        operation.store.requireNoTimestampEvidence(operation);
    }

    Path requireTimestampDirectory(OperationGuard operation) throws IOException {
        requireOperation(operation);
        requireTimestampRoot(operation);
        return directory.getParent().resolve("timestamp-transactions");
    }

    Path prepareTimestampDirectory(OperationGuard operation) throws IOException {
        Path namespace = requireTimestampDirectory(operation);
        FileDescriptor parent = openDirectory(namespace.getParent());
        try (Closeable closeParent = () -> closeOperation(parent, null, null)) {
            requireTimestampParent(operation, parent);
            try {
                Files.createDirectory(namespace);
            } catch (FileAlreadyExistsException existing) {
                // The journal verifies that the existing final entry is a genuine directory.
            }
            requireTimestampParent(operation, parent);
            Os.fsync(parent);
            requireTimestampDirectory(operation);
            return namespace;
        } catch (ErrnoException failed) {
            throw new IOException("Cannot sync the private timestamp journal parent", failed);
        }
    }

    private void requireTimestampParent(OperationGuard operation, FileDescriptor parent) throws IOException, ErrnoException {
        requireTimestampDirectory(operation);
        StructStat held = Os.fstat(parent);
        if (!OsConstants.S_ISDIR(held.st_mode) || !sameIdentity(operation.rootIdentity, held)) {
            throw new IOException("Held private draft root changed");
        }
    }

    private void requireTimestampRoot(OperationGuard operation) throws IOException {
        if (suppliedRoot == null || operation.rootIdentity == null || directory.getFileName() == null
            || !"journals".equals(directory.getFileName().toString())) {
            throw new IOException("Private draft root is unavailable");
        }
        StructStat canonical = stat(directory.getParent());
        StructStat supplied = stat(suppliedRoot);
        if (!OsConstants.S_ISDIR(canonical.st_mode) || !OsConstants.S_ISDIR(supplied.st_mode)
            || !sameIdentity(operation.rootIdentity, canonical) || !sameIdentity(canonical, supplied)) {
            throw new IOException("Private draft root changed");
        }
    }

    void requireOperation(Path root, OperationGuard operation) throws IOException {
        requireOperation(operation);
        if (!directory.equals(root.toRealPath().resolve("journals"))) {
            throw new IOException("Photo operation lock belongs to another draft store");
        }
    }

    static void requirePhotoOperation(Path root, String id, OperationGuard operation, Guard photo) throws IOException {
        if (operation == null) throw new IOException("Photo operation lock is unavailable for this operation");
        EditJournalStore store = operation.store;
        store.requireOperation(root, operation);
        store.requirePhoto(photo, id);
    }

    void requirePhotoOperation(OperationGuard operation, Guard photo, String id) throws IOException {
        requireOperation(operation);
        requirePhoto(photo, id);
    }

    private void requirePhoto(Guard photo, String id) throws IOException {
        if (photo == null || photo.store != this || photo.owner != Thread.currentThread() || photo.closed
            || !photo.id.equals(id) || !photo.lock.isValid()) {
            throw new IOException("Photo journal lock is unavailable for this operation");
        }
        requireDirectoryIdentity(stat(directory));
        if (!sameIdentity(photo.lockIdentity, photoLockIdentity(photoLockPath(id)))) {
            throw new IOException("Photo journal lock file changed");
        }
    }

    private Path photoLockPath(String id) {
        return directory.resolve(id + ".lock");
    }

    private static void createLockFileIfMissing(Path path) throws IOException {
        if (Files.notExists(path, LinkOption.NOFOLLOW_LINKS)) {
            try {
                Files.createFile(path);
            } catch (FileAlreadyExistsException createdByAnotherProcess) {
                // Cooperating processes share the same lock file.
            }
        }
    }

    private void reserveOperation() throws IOException {
        synchronized (ACTIVE_OPERATIONS) {
            // Opening and closing a second descriptor can release a process-wide file lock.
            // Reject both a replacement at this path and another name for the held directory.
            if (ACTIVE_OPERATIONS.containsKey(directory)
                || ACTIVE_OPERATIONS.values().stream().anyMatch(held -> sameIdentity(directoryIdentity, held))) {
                throw new IOException("Another photo operation is running");
            }
            ACTIVE_OPERATIONS.put(directory, directoryIdentity);
        }
    }

    private void releaseOperationReservation() {
        synchronized (ACTIVE_OPERATIONS) {
            ACTIVE_OPERATIONS.remove(directory);
        }
    }

    private void reservePhoto(String id) throws IOException {
        synchronized (ACTIVE_PHOTOS) {
            Map<Path, StructStat> held = ACTIVE_PHOTOS.computeIfAbsent(id, ignored -> new HashMap<>());
            // Opening and closing another channel can release the held process-wide file lock.
            if (held.containsKey(directory)
                || held.values().stream().anyMatch(identity -> sameIdentity(directoryIdentity, identity))) {
                throw new IOException("Another operation is using this photo");
            }
            held.put(directory, directoryIdentity);
        }
    }

    private void releasePhotoReservation(String id) {
        synchronized (ACTIVE_PHOTOS) {
            Map<Path, StructStat> held = ACTIVE_PHOTOS.get(id);
            held.remove(directory);
            if (held.isEmpty()) ACTIVE_PHOTOS.remove(id);
        }
    }

    private static StructStat stat(Path path) throws IOException {
        try {
            return Os.lstat(path.toString());
        } catch (ErrnoException failed) {
            throw new IOException("Photo journal path is unavailable", failed);
        }
    }

    private static FileDescriptor openDirectory(Path path) throws IOException {
        try {
            return Os.open(path.toString(), OsConstants.O_RDONLY | OsConstants.O_NONBLOCK
                | OsConstants.O_NOFOLLOW | OsConstants.O_CLOEXEC, 0);
        } catch (ErrnoException failed) {
            throw new IOException("Photo journal directory is unavailable", failed);
        }
    }

    private void requireHeldDirectory(FileDescriptor descriptor) throws IOException {
        try {
            requireDirectoryIdentity(Os.fstat(descriptor));
        } catch (ErrnoException failed) {
            throw new IOException("Photo journal directory is unavailable", failed);
        }
        requireDirectoryIdentity(stat(directory));
    }

    private void requireDirectoryIdentity(StructStat actual) throws IOException {
        if (!OsConstants.S_ISDIR(actual.st_mode) || !sameIdentity(directoryIdentity, actual)) {
            throw new IOException("Photo journal directory changed");
        }
    }

    private static StructStat operationLockIdentity(Path path) throws IOException {
        return lockFileIdentity(path, "Invalid photo operation lock file");
    }

    private static StructStat photoLockIdentity(Path path) throws IOException {
        return lockFileIdentity(path, "Invalid photo journal lock file");
    }

    private static StructStat lockFileIdentity(Path path, String invalidFileMessage) throws IOException {
        StructStat identity = stat(path);
        if (!OsConstants.S_ISREG(identity.st_mode) || identity.st_nlink != 1) {
            throw new IOException(invalidFileMessage);
        }
        return identity;
    }

    private static boolean sameIdentity(StructStat first, StructStat second) {
        return first.st_dev == second.st_dev && first.st_ino == second.st_ino;
    }

    private static void closeOperation(FileDescriptor descriptor, FileChannel channel, FileLock lock)
        throws IOException {
        try (Closeable closeDirectory = () -> {
            if (descriptor != null) {
                try {
                    Os.close(descriptor);
                } catch (ErrnoException failed) {
                    throw new IOException("Photo journal directory close failed", failed);
                }
            }
        }; FileChannel closeChannel = channel; FileLock releaseLock = lock) {
            // Close in reverse order and preserve each failure.
        }
    }
    boolean hasEvidence(String id) throws IOException {
        validate(id);
        try (DirectoryStream<Path> files = Files.newDirectoryStream(directory, id + ".*.journal")) {
            if (files.iterator().hasNext()) return true;
        }
        try (DirectoryStream<Path> files = Files.newDirectoryStream(directory, id + ".*.partial")) {
            return files.iterator().hasNext();
        }
    }
    boolean hasPartial(String id) throws IOException {
        validate(id);
        try (DirectoryStream<Path> files = Files.newDirectoryStream(directory, id + ".*.partial")) {
            return files.iterator().hasNext();
        }
    }
    private static boolean allowed(State previous, State next) {
        if (previous == null) return next == State.PREPARED;
        switch (previous) {
            case PREPARED: return next == State.WRITE_STARTED || next == State.ABORTED;
            case WRITE_STARTED: return next == State.OUTPUT_VERIFIED || next == State.RESTORE_STARTED;
            case OUTPUT_VERIFIED: return next == State.COMMITTED || next == State.RESTORE_STARTED;
            case COMMITTED: return next == State.RESTORE_STARTED || next == State.COMMITTED_CLEANUP_STARTED;
            case RESTORE_STARTED: return next == State.RESTORED;
            case RESTORED: case ABORTED: return next == State.CLEANUP_STARTED;
            case CLEANUP_STARTED: return next == State.CLEANED;
            case COMMITTED_CLEANUP_STARTED: return next == State.COMMITTED_CLEANED;
            default: return false;
        }
    }
    History read(Guard guard, PreparedDraftReview review) throws Exception {
        if (guard == null || review == null) throw new IllegalArgumentException("Missing journal input");
        String id = review.source.id;
        requirePhoto(guard, id);
        List<Path> files = new ArrayList<>();
        try (DirectoryStream<Path> paths = Files.newDirectoryStream(directory, id + ".*.journal")) {
            for (Path path : paths) {
                if (files.size() >= MAX_RECORDS) throw new IOException("Too many journal records");
                files.add(path);
            }
        }
        files.sort((a, b) -> a.getFileName().toString().compareTo(b.getFileName().toString()));
        List<State> states = new ArrayList<>();
        byte[] previousHash = new byte[32], reviewHash = DraftReviewStore.fingerprint(review);
        for (int i = 0; i < files.size(); i++) {
            if (Thread.currentThread().isInterrupted()) throw new InterruptedException("Journal read cancelled");
            Path file = files.get(i);
            if (!file.getFileName().equals(record(id, i).getFileName()) || !Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS))
                throw new IOException("Journal sequence requires review");
            if (Files.size(file) != RECORD_LENGTH) throw new IOException("Incomplete journal record");
            byte[] data;
            try (java.io.InputStream in = Files.newInputStream(file, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS);
                 ByteArrayOutputStream bytes = new ByteArrayOutputStream()) {
                byte[] buffer = new byte[256]; int n;
                while ((n = in.read(buffer)) != -1) {
                    if (n > RECORD_LENGTH - bytes.size()) throw new IOException("Invalid journal record length");
                    bytes.write(buffer, 0, n);
                }
                data = bytes.toByteArray();
            }
            if (data.length != RECORD_LENGTH) throw new IOException("Incomplete journal record");
            byte[] body = Arrays.copyOf(data, data.length - 32), checksum = Arrays.copyOfRange(data, data.length - 32, data.length);
            if (!MessageDigest.isEqual(checksum, MessageDigest.getInstance("SHA-256").digest(body))) throw new IOException("Journal checksum differs");
            try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(body))) {
                byte[] savedId = new byte[32], savedReview = new byte[32], savedPrevious = new byte[32];
                if (in.readInt() != MAGIC || in.readInt() != 1) throw new IOException("Unknown journal version");
                in.readFully(savedId); int index = in.readInt(), stateIndex = in.readInt();
                in.readFully(savedReview); in.readFully(savedPrevious);
                if (!id.equals(new String(savedId, StandardCharsets.US_ASCII)) || index != i
                    || !MessageDigest.isEqual(savedReview, reviewHash) || !MessageDigest.isEqual(savedPrevious, previousHash))
                    throw new IOException("Journal does not match its review");
                State state = State.fromCode(stateIndex), prior = states.isEmpty() ? null : states.get(states.size() - 1);
                if (!allowed(prior, state)) throw new IOException("Invalid journal transition");
                states.add(state); previousHash = checksum;
            }
        }
        requirePhoto(guard, id);
        return new History(states, previousHash);
    }

    void append(Guard guard, PreparedDraftReview review, State state) throws Exception {
        appendChecked(null, guard, review, state, () -> requirePhoto(guard, review.source.id));
    }

    void append(OperationGuard operation, Guard guard, PreparedDraftReview review, State state) throws Exception {
        appendChecked(operation, guard, review, state, () -> {
            requirePhotoOperation(operation, guard, review.source.id);
            requireNoTimestampEvidence(operation);
        });
    }

    private void appendChecked(OperationGuard operation, Guard guard, PreparedDraftReview review, State state,
                               DraftPreparationCheck held) throws Exception {
        if (guard == null || review == null || state == null) throw new IllegalArgumentException("Missing journal input");
        held.check();
        History history = read(guard, review);
        if (!allowed(history.last(), state) || history.states.size() >= MAX_RECORDS) throw new IOException("Invalid journal transition");
        if (state == State.PREPARED && !review.matchesPrivateCopies()) throw new IOException("Prepared draft changed");
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (DataOutputStream out = new DataOutputStream(bytes)) {
            out.writeInt(MAGIC); out.writeInt(1); out.write(review.source.id.getBytes(StandardCharsets.US_ASCII));
            out.writeInt(history.states.size()); out.writeInt(state.code);
            out.write(DraftReviewStore.fingerprint(review)); out.write(history.lastHash);
        }
        byte[] body = bytes.toByteArray(); bytes.write(MessageDigest.getInstance("SHA-256").digest(body));
        byte[] encoded = bytes.toByteArray();
        Path target = record(review.source.id, history.states.size());
        Path partial = directory.resolve(review.source.id + "." + String.format(java.util.Locale.ROOT, "%02d", history.states.size())
            + "." + java.util.UUID.randomUUID().toString().replace("-", "") + ".partial");
        try (FileChannel out = FileChannel.open(partial, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)) {
            ByteBuffer data = ByteBuffer.wrap(encoded);
            while (data.hasRemaining()) {
                if (Thread.currentThread().isInterrupted()) throw new InterruptedException("Journal write cancelled");
                out.write(data);
            }
            if (Thread.currentThread().isInterrupted()) throw new InterruptedException("Journal write cancelled");
            out.force(true);
        }
        beforePublication.check();
        if (Thread.currentThread().isInterrupted()) throw new InterruptedException("Journal write cancelled");
        held.check();
        Files.move(partial, target, java.nio.file.StandardCopyOption.ATOMIC_MOVE);
        if (operation != null) {
            // Leave published evidence in place if its durability cannot be confirmed.
            requirePhotoOperation(operation, guard, review.source.id);
            syncForEffect(operation);
            requirePhoto(guard, review.source.id);
        }
        History reread = read(guard, review);
        held.check();
        if (reread.last() != state || reread.states.size() != history.states.size() + 1) throw new IOException("Journal readback differs");
    }
}
