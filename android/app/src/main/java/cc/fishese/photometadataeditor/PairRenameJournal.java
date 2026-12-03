package cc.fishese.photometadataeditor;

import android.os.ParcelFileDescriptor;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructStat;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.FileDescriptor;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryIteratorException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import cc.fishese.photometadataeditor.PairRenamePreflight.Layout;
import static cc.fishese.photometadataeditor.PairRenamePreflight.Layout.BOTH_AT_TARGET;
import static cc.fishese.photometadataeditor.PairRenamePreflight.Layout.JPEG_AT_TARGET;
import static cc.fishese.photometadataeditor.PairRenamePreflight.Layout.ORIGINAL_NAMES;

/**
 * App-private write-ahead records for a confirmed pair plan.
 * Losing both files of a trailing transition is indistinguishable from the
 * journal having stopped before that transition.
 */
final class PairRenameJournal {
    enum State {
        PREPARED, JPEG_RENAME_STARTED, JPEG_RENAMED, ORF_RENAME_STARTED, ORF_RENAMED, COMMITTED,
        ROLLBACK_STARTED, ORF_RESTORE_STARTED, ORF_RESTORED, JPEG_RESTORE_STARTED, JPEG_RESTORED, ROLLED_BACK
    }

    private static final int MAGIC = 0x504d5250, VERSION = 1, HASH_BYTES = 32;
    private static final int MAX_RECORDS = 12, MAX_TEXT = 4096, MAX_RECORD_BYTES = 32 * 1024;
    static final int MAX_INVENTORY_FILES = 8192;
    private static final String LOCK_NAME = "pair-rename-operation.lock";
    private static final String ID_PATTERN = "[a-f0-9]{32}";
    private static final Pattern EVIDENCE_NAME = Pattern.compile("(" + ID_PATTERN + ")\\.(0|[1-9][0-9]?)\\.(claim|record)");
    // Check this before opening another channel to the same lock file. Closing an
    // overlapping channel can release process-owned locks on some filesystems.
    private static final Set<Path> ACTIVE_DIRECTORIES = new HashSet<>();
    private final Path directory;
    private final long directoryDevice, directoryInode;
    private final RecoverySyncProbe recoverySyncProbe;

    // Test seam: a probe can fail or interrupt a sync, but cannot replace or skip
    // the actual fsync. Production construction does not install a probe.
    interface RecoverySyncProbe { void beforeSync(String entry) throws Exception; }

    static final class ConfirmedPlan {
        final String id, folderLocator;
        final PairRenamePreflight.Plan pair;

        ConfirmedPlan(String id, String folderLocator, PairRenamePreflight.Plan pair) {
            validateId(id);
            if (pair == null) throw new IllegalArgumentException("Missing pair plan");
            validateText(folderLocator);
            validateText(pair.directoryIdentity);
            validateText(pair.jpeg.source.identity);
            validateText(pair.orf.source.identity);
            this.id = id;
            this.folderLocator = folderLocator;
            this.pair = pair;
        }
    }

    static final class Transition {
        final State state;
        final Layout layout;

        private Transition(State state, Layout layout) {
            if (state == null || layout == null) throw new IllegalArgumentException("Missing pair transition");
            this.state = state;
            this.layout = layout;
        }

        private boolean is(State expected, Layout observed) {
            return state == expected && layout == observed;
        }
    }

    static final class History {
        final ConfirmedPlan plan;
        final List<Transition> transitions;
        private final byte[] lastHash;

        private History(ConfirmedPlan plan, List<Transition> transitions, byte[] lastHash) {
            this.plan = plan;
            this.transitions = Collections.unmodifiableList(transitions);
            this.lastHash = lastHash;
        }

        Transition last() { return transitions.get(transitions.size() - 1); }
    }

    final class Guard implements AutoCloseable {
        private final Thread owner = Thread.currentThread();
        private final ParcelFileDescriptor.AutoCloseOutputStream lockStream;
        private final FileLock lock;
        private final FileDescriptor directoryDescriptor;
        private final StructStat lockIdentity;
        private boolean closed;

        private Guard(ParcelFileDescriptor.AutoCloseOutputStream lockStream, FileLock lock,
                      FileDescriptor directoryDescriptor, StructStat lockIdentity) {
            this.lockStream = lockStream;
            this.lock = lock;
            this.directoryDescriptor = directoryDescriptor;
            this.lockIdentity = lockIdentity;
        }

        private void check(PairRenameJournal journal) throws IOException {
            if (PairRenameJournal.this != journal || Thread.currentThread() != owner || closed || !lock.isValid())
                throw new IOException("Pair journal lock is unavailable for this operation");
            requireDirectoryIdentity(statDirectory(directory));
            requireLockIdentity(lockIdentity);
        }

        @Override public void close() throws IOException {
            if (Thread.currentThread() != owner) throw new IOException("Pair journal lock belongs to another thread");
            if (closed) return;
            closed = true;
            try {
                try (ParcelFileDescriptor.AutoCloseOutputStream ignored = lockStream) {
                    lock.release();
                } finally {
                    closeDirectory(directoryDescriptor);
                }
            } finally {
                releaseLocalLock();
            }
        }
    }

    // The caller provisions a dedicated app-private directory and ensures its
    // entry is durable before starting any operation that can move originals.
    PairRenameJournal(Path directory) throws IOException {
        this(directory, null);
    }

    PairRenameJournal(Path directory, RecoverySyncProbe recoverySyncProbe) throws IOException {
        if (directory == null || !Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS))
            throw new IOException("Pair journal directory is unavailable");
        this.directory = directory.toRealPath();
        StructStat identity = statDirectory(this.directory);
        if (!OsConstants.S_ISDIR(identity.st_mode)) throw new IOException("Pair journal directory is unavailable");
        directoryDevice = identity.st_dev;
        directoryInode = identity.st_ino;
        this.recoverySyncProbe = recoverySyncProbe;
    }

    Guard acquire() throws IOException {
        synchronized (ACTIVE_DIRECTORIES) {
            if (!ACTIVE_DIRECTORIES.add(directory)) throw new IOException("Another pair operation is active");
        }
        ParcelFileDescriptor.AutoCloseOutputStream lockStream = null;
        FileDescriptor directoryDescriptor = null;
        try {
            requireDirectoryIdentity(statDirectory(directory));
            try {
                directoryDescriptor = Os.open(directory.toString(),
                    OsConstants.O_RDONLY | OsConstants.O_NOFOLLOW | OsConstants.O_CLOEXEC | OsConstants.O_NONBLOCK, 0);
                requireDirectoryIdentity(Os.fstat(directoryDescriptor));
            } catch (ErrnoException failed) {
                throw new IOException("Pair journal directory is unavailable", failed);
            }
            ParcelFileDescriptor lockDescriptor = openLock();
            lockStream = new ParcelFileDescriptor.AutoCloseOutputStream(lockDescriptor);
            StructStat lockIdentity = statOpenLock(lockDescriptor.getFileDescriptor());
            FileLock lock = lockStream.getChannel().tryLock();
            if (lock == null) throw new IOException("Another pair operation is active");
            requireDirectoryIdentity(statDirectory(directory));
            requireLockIdentity(lockIdentity);
            return new Guard(lockStream, lock, directoryDescriptor, lockIdentity);
        } catch (IOException | RuntimeException failed) {
            try {
                try {
                    if (lockStream != null) lockStream.close();
                } finally {
                    if (directoryDescriptor != null) closeDirectory(directoryDescriptor);
                }
            } catch (IOException closing) {
                failed.addSuppressed(closing);
            } finally {
                releaseLocalLock();
            }
            if (failed instanceof OverlappingFileLockException) throw new IOException("Another pair operation is active", failed);
            throw failed;
        }
    }

    private static StructStat statDirectory(Path directory) throws IOException {
        try { return Os.lstat(directory.toString()); }
        catch (ErrnoException failed) { throw new IOException("Pair journal directory is unavailable", failed); }
    }

    private ParcelFileDescriptor openLock() throws IOException {
        FileDescriptor raw = null;
        try {
            raw = Os.open(directory.resolve(LOCK_NAME).toString(), OsConstants.O_WRONLY | OsConstants.O_CREAT
                | OsConstants.O_NOFOLLOW | OsConstants.O_CLOEXEC | OsConstants.O_NONBLOCK, 0600);
            // Close the initial descriptor before obtaining a process-owned file lock.
            return ParcelFileDescriptor.dup(raw);
        } catch (ErrnoException failed) {
            throw new IOException("Pair journal lock is unavailable", failed);
        } finally {
            if (raw != null) closeDirectory(raw);
        }
    }

    private static StructStat statOpenLock(FileDescriptor descriptor) throws IOException {
        try {
            StructStat stat = Os.fstat(descriptor);
            if (!OsConstants.S_ISREG(stat.st_mode)) throw new IOException("Pair journal lock is not a regular file");
            return stat;
        } catch (ErrnoException failed) {
            throw new IOException("Pair journal lock is unavailable", failed);
        }
    }

    private void requireLockIdentity(StructStat expected) throws IOException {
        try {
            StructStat stat = Os.lstat(directory.resolve(LOCK_NAME).toString());
            if (!OsConstants.S_ISREG(stat.st_mode) || stat.st_dev != expected.st_dev || stat.st_ino != expected.st_ino)
                throw new IOException("Pair journal lock file changed");
        } catch (ErrnoException failed) {
            throw new IOException("Pair journal lock is unavailable", failed);
        }
    }

    private void requireDirectoryIdentity(StructStat actual) throws IOException {
        if (!OsConstants.S_ISDIR(actual.st_mode) || directoryDevice != actual.st_dev || directoryInode != actual.st_ino)
            throw new IOException("Pair journal directory changed");
    }

    private static void closeDirectory(FileDescriptor descriptor) throws IOException {
        try { Os.close(descriptor); }
        catch (ErrnoException failed) { throw new IOException("Pair journal directory close failed", failed); }
    }

    private void releaseLocalLock() {
        synchronized (ACTIVE_DIRECTORIES) { ACTIVE_DIRECTORIES.remove(directory); }
    }

    History begin(Guard guard, ConfirmedPlan plan, Layout verifiedLayout) throws Exception {
        guard.check(this);
        if (plan == null || verifiedLayout != ORIGINAL_NAMES) throw new IOException("Pair plan is not ready");
        if (countFiles(plan.id) != 0) throw new IOException("Pair operation ID already has journal evidence");
        return publish(guard, plan, 0, new byte[HASH_BYTES], new Transition(State.PREPARED, verifiedLayout));
    }

    // Candidate IDs only. Even a single claim or record is visible here, and
    // recovery still requires a guarded read and independent durability checks.
    List<String> discover(Guard guard) throws IOException, InterruptedException {
        guard.check(this);
        checkInterrupted();
        Set<String> ids = new TreeSet<>();
        int count = 0;
        try (DirectoryStream<Path> files = Files.newDirectoryStream(directory)) {
            for (Path file : files) {
                checkInterrupted();
                String name = file.getFileName().toString();
                if (LOCK_NAME.equals(name)) continue; // The guard verifies the lock file separately.
                if (++count > MAX_INVENTORY_FILES) throw new IOException("Too much pair journal evidence to inventory");
                Matcher evidence = EVIDENCE_NAME.matcher(name);
                if (!evidence.matches() || Integer.parseInt(evidence.group(2)) >= MAX_RECORDS)
                    throw new IOException("Unrecognized pair journal entry");
                if (!Files.readAttributes(file, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS).isRegularFile())
                    throw new IOException("Pair journal evidence is not a regular file");
                ids.add(evidence.group(1));
            }
        } catch (DirectoryIteratorException failed) {
            throw failed.getCause();
        }
        checkInterrupted();
        guard.check(this);
        return Collections.unmodifiableList(new ArrayList<>(ids));
    }

    History read(Guard guard, String id) throws Exception {
        guard.check(this);
        int files = countFiles(id);
        if (files == 0 || files % 2 != 0) throw new IOException("Pair journal records are missing or incomplete");
        List<Transition> transitions = new ArrayList<>();
        ConfirmedPlan plan = null;
        byte[] lastHash = new byte[HASH_BYTES];
        for (int index = 0; index < files / 2; index++) {
            checkInterrupted();
            byte[] claimed = readBounded(file(id, index, ".claim"), HASH_BYTES);
            byte[] encoded = readBounded(file(id, index, ".record"), MAX_RECORD_BYTES);
            if (encoded.length <= HASH_BYTES) throw new IOException("Incomplete pair journal record");
            int bodyLength = encoded.length - HASH_BYTES;
            byte[] body = Arrays.copyOf(encoded, bodyLength);
            byte[] checksum = Arrays.copyOfRange(encoded, bodyLength, encoded.length);
            if (!MessageDigest.isEqual(checksum, hash(body)) || !MessageDigest.isEqual(checksum, claimed))
                throw new IOException("Pair journal checksum differs");
            try (DataInputStream input = new DataInputStream(new ByteArrayInputStream(body))) {
                if (input.readInt() != MAGIC || input.readInt() != VERSION || !id.equals(input.readUTF()) || index != input.readInt())
                    throw new IOException("Pair journal record identity differs");
                byte[] predecessor = new byte[HASH_BYTES];
                input.readFully(predecessor);
                if (!MessageDigest.isEqual(lastHash, predecessor)) throw new IOException("Pair journal sequence differs");
                Transition next = new Transition(State.valueOf(input.readUTF()), Layout.valueOf(input.readUTF()));
                Transition prior = transitions.isEmpty() ? null : transitions.get(index - 1);
                if (!allowed(prior, next)) throw new IOException("Invalid pair journal transition");
                if (index == 0) plan = decodePlan(id, input);
                if (input.read() != -1) throw new IOException("Unexpected pair journal record data");
                transitions.add(next);
                lastHash = checksum;
            } catch (IllegalArgumentException invalid) {
                throw new IOException("Invalid pair journal data", invalid);
            }
        }
        guard.check(this);
        return new History(plan, transitions, lastHash);
    }

    /**
     * Readable evidence may have survived process death before its original fsync.
     * Before replaying any mutation, make the complete observed prefix durable and
     * verify it again. This cannot detect loss of BOTH files of a trailing record.
     */
    History verifyDurable(Guard guard, History expected) throws Exception {
        guard.check(this);
        History current = read(guard, expected.plan.id);
        requireSamePrefix(expected, current);
        for (int index = 0; index < current.transitions.size(); index++) {
            syncRecord(guard, file(current.plan.id, index, ".claim"));
            syncRecord(guard, file(current.plan.id, index, ".record"));
        }
        checkInterrupted();
        guard.check(this);
        if (recoverySyncProbe != null) recoverySyncProbe.beforeSync("directory");
        checkInterrupted();
        try { Os.fsync(guard.directoryDescriptor); }
        catch (ErrnoException failed) { throw new IOException("Pair recovery directory sync failed", failed); }
        checkInterrupted();
        History verified = read(guard, current.plan.id);
        requireSamePrefix(current, verified);
        return verified;
    }

    private static void requireSamePrefix(History expected, History actual) throws IOException {
        if (actual.transitions.size() != expected.transitions.size()
                || !MessageDigest.isEqual(actual.lastHash, expected.lastHash))
            throw new IOException("Pair journal changed since review");
    }

    private void syncRecord(Guard guard, Path file) throws Exception {
        checkInterrupted();
        guard.check(this);
        if (recoverySyncProbe != null) recoverySyncProbe.beforeSync(file.getFileName().toString());
        checkInterrupted();
        FileDescriptor descriptor = null;
        try {
            descriptor = Os.open(file.toString(), OsConstants.O_RDONLY | OsConstants.O_NOFOLLOW
                | OsConstants.O_CLOEXEC | OsConstants.O_NONBLOCK, 0);
            if (!OsConstants.S_ISREG(Os.fstat(descriptor).st_mode))
                throw new IOException("Pair journal record is not a regular file");
            Os.fsync(descriptor);
        } catch (ErrnoException failed) {
            throw new IOException("Pair recovery record sync failed", failed);
        } finally {
            if (descriptor != null) closeDirectory(descriptor);
        }
        checkInterrupted();
        guard.check(this);
    }

    History append(Guard guard, History expected, State state, Layout verifiedLayout) throws Exception {
        guard.check(this);
        History current = read(guard, expected.plan.id);
        if (current.transitions.size() != expected.transitions.size() || !MessageDigest.isEqual(current.lastHash, expected.lastHash))
            throw new IOException("Pair journal changed since review");
        Transition next = new Transition(state, verifiedLayout);
        if (!allowed(current.last(), next) || current.transitions.size() >= MAX_RECORDS)
            throw new IOException("Invalid pair journal transition");
        return publish(guard, current.plan, current.transitions.size(), current.lastHash, next);
    }

    private History publish(Guard guard, ConfirmedPlan plan, int index, byte[] predecessor, Transition next) throws Exception {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (DataOutputStream output = new DataOutputStream(bytes)) {
            output.writeInt(MAGIC);
            output.writeInt(VERSION);
            output.writeUTF(plan.id);
            output.writeInt(index);
            output.write(predecessor);
            output.writeUTF(next.state.name());
            output.writeUTF(next.layout.name());
            if (index == 0) encodePlan(plan, output);
        }
        if (bytes.size() > MAX_RECORD_BYTES - HASH_BYTES) throw new IOException("Pair journal record is too large");
        byte[] checksum = hash(bytes.toByteArray());
        bytes.write(checksum);
        // Retain both files so a missing last record or an interrupted append leaves
        // evidence that requires review. Neither file ever replaces an existing file.
        writeNew(guard, file(plan.id, index, ".claim"), checksum);
        writeNew(guard, file(plan.id, index, ".record"), bytes.toByteArray());
        History verified = read(guard, plan.id);
        if (verified.transitions.size() != index + 1 || !MessageDigest.isEqual(verified.lastHash, checksum))
            throw new IOException("Pair journal readback differs");
        return verified;
    }

    private int countFiles(String id) throws IOException {
        validateId(id);
        int count = 0;
        try (DirectoryStream<Path> files = Files.newDirectoryStream(directory, id + ".*")) {
            for (Path file : files) if (++count > MAX_RECORDS * 2) throw new IOException("Too many pair journal files");
        }
        return count;
    }

    private Path file(String id, int index, String extension) {
        return directory.resolve(id + "." + index + extension);
    }

    private static byte[] readBounded(Path file, int limit) throws IOException {
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) throw new IOException("Pair journal file is unavailable");
        try (InputStream input = Files.newInputStream(file, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS);
             ByteArrayOutputStream bytes = new ByteArrayOutputStream()) {
            byte[] buffer = new byte[1024];
            int count;
            while ((count = input.read(buffer)) != -1) {
                if (count > limit - bytes.size()) throw new IOException("Pair journal file is too large");
                bytes.write(buffer, 0, count);
            }
            return bytes.toByteArray();
        }
    }

    // Operations use paths in this cooperating app-private directory. The identity
    // checks catch observable replacement, but do not make path opens race-free.
    private void writeNew(Guard guard, Path file, byte[] bytes) throws Exception {
        guard.check(this);
        checkInterrupted();
        try (FileChannel output = FileChannel.open(file, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)) {
            ByteBuffer buffer = ByteBuffer.wrap(bytes);
            while (buffer.hasRemaining()) {
                checkInterrupted();
                output.write(buffer);
            }
            output.force(true);
        }
        guard.check(this);
        try { Os.fsync(guard.directoryDescriptor); }
        catch (ErrnoException unsupported) {
            throw new IOException("Pair journal directory sync failed", unsupported);
        }
        guard.check(this);
    }

    private static void checkInterrupted() throws InterruptedException {
        if (Thread.currentThread().isInterrupted()) throw new InterruptedException("Pair journal operation interrupted");
    }

    private static boolean allowed(Transition prior, Transition next) {
        if (prior == null) return next.is(State.PREPARED, ORIGINAL_NAMES);
        switch (prior.state) {
            case PREPARED:
                return next.is(State.JPEG_RENAME_STARTED, ORIGINAL_NAMES) || next.is(State.ROLLBACK_STARTED, ORIGINAL_NAMES);
            case JPEG_RENAME_STARTED:
                return next.is(State.JPEG_RENAMED, JPEG_AT_TARGET) || next.is(State.ROLLBACK_STARTED, ORIGINAL_NAMES)
                    || next.is(State.ROLLBACK_STARTED, JPEG_AT_TARGET);
            case JPEG_RENAMED:
                return next.is(State.ORF_RENAME_STARTED, JPEG_AT_TARGET) || next.is(State.ROLLBACK_STARTED, JPEG_AT_TARGET);
            case ORF_RENAME_STARTED:
                return next.is(State.ORF_RENAMED, BOTH_AT_TARGET) || next.is(State.ROLLBACK_STARTED, JPEG_AT_TARGET)
                    || next.is(State.ROLLBACK_STARTED, BOTH_AT_TARGET);
            case ORF_RENAMED:
                return next.is(State.COMMITTED, BOTH_AT_TARGET) || next.is(State.ROLLBACK_STARTED, BOTH_AT_TARGET);
            case COMMITTED:
                return next.is(State.ROLLBACK_STARTED, BOTH_AT_TARGET);
            case ROLLBACK_STARTED:
                switch (prior.layout) {
                    case BOTH_AT_TARGET: return next.is(State.ORF_RESTORE_STARTED, BOTH_AT_TARGET);
                    case JPEG_AT_TARGET: return next.is(State.JPEG_RESTORE_STARTED, JPEG_AT_TARGET);
                    case ORIGINAL_NAMES: return next.is(State.ROLLED_BACK, ORIGINAL_NAMES);
                    default: return false;
                }
            case ORF_RESTORE_STARTED: return next.is(State.ORF_RESTORED, JPEG_AT_TARGET);
            case ORF_RESTORED: return next.is(State.JPEG_RESTORE_STARTED, JPEG_AT_TARGET);
            case JPEG_RESTORE_STARTED: return next.is(State.JPEG_RESTORED, ORIGINAL_NAMES);
            case JPEG_RESTORED: return next.is(State.ROLLED_BACK, ORIGINAL_NAMES);
            default: return false;
        }
    }

    private static void encodePlan(ConfirmedPlan plan, DataOutputStream output) throws IOException {
        output.writeUTF(plan.folderLocator);
        output.writeUTF(plan.pair.directoryIdentity);
        encodeFile(plan.pair.jpeg, output);
        encodeFile(plan.pair.orf, output);
    }

    private static ConfirmedPlan decodePlan(String id, DataInputStream input) throws IOException {
        String locator = input.readUTF(), directoryIdentity = input.readUTF();
        return new ConfirmedPlan(id, locator, new PairRenamePreflight.Plan(directoryIdentity, decodeFile(input), decodeFile(input)));
    }

    private static void encodeFile(PairRenamePreflight.FilePlan file, DataOutputStream output) throws IOException {
        output.writeUTF(file.source.name);
        output.writeUTF(file.source.identity);
        output.writeLong(file.source.size);
        output.writeLong(file.source.modified);
        output.writeUTF(file.target);
        output.writeUTF(file.sha256);
    }

    private static PairRenamePreflight.FilePlan decodeFile(DataInputStream input) throws IOException {
        PairRenamePreflight.Entry source = new PairRenamePreflight.Entry(input.readUTF(), input.readUTF(), input.readLong(), input.readLong());
        return new PairRenamePreflight.FilePlan(source, input.readUTF(), input.readUTF());
    }

    private static void validateId(String id) {
        if (id == null || !id.matches(ID_PATTERN)) throw new IllegalArgumentException("Invalid pair operation ID");
    }

    private static void validateText(String value) {
        if (value == null || value.trim().isEmpty() || value.length() > MAX_TEXT
                || !StandardCharsets.UTF_8.newEncoder().canEncode(value)
                || value.getBytes(StandardCharsets.UTF_8).length > MAX_TEXT)
            throw new IllegalArgumentException("Invalid pair plan identity or locator");
    }

    private static byte[] hash(byte[] bytes) throws Exception {
        return MessageDigest.getInstance("SHA-256").digest(bytes);
    }
}
