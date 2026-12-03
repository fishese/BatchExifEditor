package cc.fishese.photometadataeditor;

import java.io.*;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructStat;
import java.nio.ByteBuffer;
import java.nio.channels.*;
import java.nio.charset.*;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.util.*;

/**
 * App-private timestamp evidence store. A readable journal never authorizes a mutation.
 * Production callers use the shared operation fence before opening the reserved namespace.
 * Loss of both files of a trailing transition is undetectable. Checked path operations
 * assume a cooperating app-private directory.
 */
final class TimestampTransactionJournal {
    private static final int MAGIC = 0x504d5432, UNBOUND_VERSION = 2, BOUND_VERSION = 3, HASH_BYTES = 32;
    private static final String LOCK_NAME = "timestamp-operation.lock";
    private static final int MAX_RECORDS = 16, MAX_TEXT_BYTES = 4096, MAX_RECORD_BYTES = 32768;
    private static final Set<Path> ACTIVE = new HashSet<>();
    private final Path directory;
    private final Object directoryKey;
    private final DirectorySync directorySync;
    private final MetadataReader metadata;
    private final boolean androidDirectory;
    private final long directoryDevice, directoryInode;
    private final BeforeDirectorySync beforeDirectorySync;
    private final EditJournalStore operationStore;
    private final EditJournalStore.OperationGuard operation;
    private final EditJournalStore.Guard existingPhoto;

    enum State {
        PREPARED(1), BYTE_ATTEMPT(2), BYTES_VERIFIED(3), MTIME_ATTEMPT(4), OUTPUT_VERIFIED(5),
        COMMITTED(6), RESTORE_BYTES_ATTEMPT(7), RESTORE_BYTES_VERIFIED(8), RESTORE_MTIME_ATTEMPT(9),
        RESTORED(10), ABORTED(11);
        final int code;
        State(int code) { this.code = code; }
        static State decode(int code) throws IOException {
            for (State value : values()) if (value.code == code) return value;
            throw new IOException("Unknown timestamp journal state");
        }
        boolean uncertainAttempt() {
            return this == BYTE_ATTEMPT || this == MTIME_ATTEMPT
                || this == RESTORE_BYTES_ATTEMPT || this == RESTORE_MTIME_ATTEMPT;
        }
    }

    static final class Stamp {
        final long seconds;
        final int nanos;
        Stamp(long seconds, int nanos) {
            if (seconds < 0 || nanos < 0 || nanos > 999999999) throw new IllegalArgumentException("Invalid exact timestamp");
            this.seconds = seconds; this.nanos = nanos;
        }
        boolean same(Stamp other) { return other != null && seconds == other.seconds && nanos == other.nanos; }
        private void requireExperimentalRange() {
            if (seconds > Integer.MAX_VALUE) throw new IllegalArgumentException("Timestamp outside experimental native range");
        }
    }

    static final class Snapshot {
        final long device, inode, size;
        final String sha256, bootMount;
        final Stamp mtime, ctime;
        Snapshot(long device, long inode, long size, String sha256, String bootMount, Stamp mtime, Stamp ctime) {
            if (device == 0 || inode == 0 || size < 2 || mtime == null || ctime == null)
                throw new IllegalArgumentException("Incomplete exact identity evidence");
            requireHash(sha256); requireText(bootMount);
            this.device = device; this.inode = inode; this.size = size; this.sha256 = sha256;
            this.bootMount = bootMount; this.mtime = mtime; this.ctime = ctime;
        }
        boolean sameIdentity(Snapshot other) {
            return other != null && device == other.device && inode == other.inode && bootMount.equals(other.bootMount);
        }
        boolean same(Snapshot other) {
            return sameIdentity(other) && size == other.size && sha256.equals(other.sha256)
                && mtime.same(other.mtime) && ctime.same(other.ctime);
        }
    }

    static final class Envelope {
        final String id, reviewSha256, sourceUri, primaryRoot, sourcePath, sourceName, backupSha256;
        final Snapshot original;
        final long stagedSize;
        final String stagedSha256;
        final Stamp target;
        Envelope(String id, String reviewSha256, String sourceUri, String primaryRoot, String sourcePath,
                 String sourceName, Snapshot original, long stagedSize, String stagedSha256,
                 String backupSha256, Stamp target) {
            requireId(id); requireHash(reviewSha256); requireHash(stagedSha256); requireHash(backupSha256);
            requireText(sourceUri); requireText(primaryRoot); requireText(sourcePath); requireText(sourceName);
            if (!sourceUri.matches("content://media/external_primary/images/media/[1-9][0-9]*"))
                throw new IllegalArgumentException("Only exact primary MediaStore image items are supported");
            Long.parseLong(sourceUri.substring(sourceUri.lastIndexOf('/') + 1));
            if (!primaryRoot.matches("/storage/emulated/[0-9]+") || !sourcePath.startsWith(primaryRoot + "/")
                    || sourcePath.contains("//") || sourcePath.contains("\\") || sourcePath.indexOf('\0') >= 0
                    || sourceName.contains("/") || sourceName.contains("\\")
                    || sourceName.equals(".") || sourceName.equals("..") || !sourcePath.endsWith("/" + sourceName))
                throw new IllegalArgumentException("Invalid primary photo path evidence");
            for (String segment : sourcePath.split("/"))
                if (segment.equals(".") || segment.equals("..")) throw new IllegalArgumentException("Path alias is unsupported");
            if (original == null || target == null || stagedSize < 2 || !original.sha256.equals(backupSha256))
                throw new IllegalArgumentException("Incomplete timestamp transaction envelope");
            original.mtime.requireExperimentalRange(); target.requireExperimentalRange();
            this.id = id; this.reviewSha256 = reviewSha256; this.sourceUri = sourceUri;
            this.primaryRoot = primaryRoot; this.sourcePath = sourcePath; this.sourceName = sourceName;
            this.original = original; this.stagedSize = stagedSize; this.stagedSha256 = stagedSha256;
            this.backupSha256 = backupSha256; this.target = target;
        }
    }

    static final class Entry {
        final State state;
        final Snapshot receipt;
        Entry(State state, Snapshot receipt) { this.state = state; this.receipt = receipt; }
    }
    static final class BackupBinding {
        final String reviewId, checkpointSha256;

        private BackupBinding(String reviewId, String checkpointSha256) {
            requireId(reviewId);
            requireHash(checkpointSha256);
            this.reviewId = reviewId;
            this.checkpointSha256 = checkpointSha256;
        }

        boolean same(BackupBinding other) {
            return other != null && reviewId.equals(other.reviewId) && checkpointSha256.equals(other.checkpointSha256);
        }
    }
    static final class History {
        final Envelope envelope;
        final BackupBinding backupBinding;
        final List<Entry> entries;
        private final byte[] head;
        private History(Envelope envelope, BackupBinding backupBinding, List<Entry> entries, byte[] head) {
            this.envelope = envelope; this.entries = Collections.unmodifiableList(new ArrayList<>(entries));
            this.backupBinding = backupBinding;
            this.head = head.clone();
        }
        State last() { return entries.get(entries.size() - 1).state; }
        // This classification is not a replay permission. Even a receipt requires fresh review.
        boolean uncertainAttempt() { return last().uncertainAttempt(); }
        Snapshot lastReceipt() {
            for (int i = entries.size() - 1; i >= 0; i--) if (entries.get(i).receipt != null) return entries.get(i).receipt;
            return null;
        }
        boolean matchesReceipt(Snapshot current) {
            return !uncertainAttempt() && lastReceipt() != null && lastReceipt().same(current);
        }
    }

    interface DirectorySync { void sync(Path checkedDirectory) throws IOException; }
    interface MetadataReader { BasicFileAttributes read(Path path) throws IOException; }
    // An injected failure can stop a real Android fsync, but cannot replace it with success.
    interface BeforeDirectorySync { void beforeSync() throws Exception; }

    /** Publishes only private evidence. No version-3 source operation is available. */
    static History prepareBound(EditJournalStore store, EditJournalStore.OperationGuard operation,
                                EditJournalStore.Guard photo, String reviewId, Envelope envelope,
                                InputStream original) throws Exception {
        return prepareBoundWithSyncProbesForTest(store, operation, photo, reviewId, envelope, original, path -> {}, null);
    }

    static History prepareBoundWithSyncProbesForTest(EditJournalStore store, EditJournalStore.OperationGuard operation,
                                                     EditJournalStore.Guard photo, String reviewId, Envelope envelope,
                                                     InputStream original, PrivateDraftDurability.BeforeSync backupProbe,
                                                     BeforeDirectorySync journalProbe) throws Exception {
        TimestampTransactionInspector.requireAvailable();
        if (store == null || envelope == null || original == null || backupProbe == null)
            throw new IOException("Missing timestamp preparation evidence");
        store.requirePhotoOperation(operation, photo, reviewId);
        try (EditJournalStore.Guard.TimestampLease photoLease = photo.pinTimestampJournal()) {
            TimestampTransactionJournal journal = openNew(store, operation, journalProbe);
            try (Guard guard = journal.acquire()) {
                guard.preparingPhoto = photo;
                guard.preparingTransactionId = envelope.id;
                if (!journal.inspectEntries(guard, envelope.id).isEmpty())
                    throw new IOException("Timestamp namespace already has evidence");
                String checkpoint = TimestampBackupCheckpoint.publishWithinJournal(store, operation, photo,
                    envelope, original, backupProbe, journal, guard);
                BackupBinding binding = new BackupBinding(reviewId, checkpoint);
                journal.requireBackupNamespace(guard, envelope.id, Set.of(), true);
                return journal.publish(guard, envelope, binding, 0, new byte[HASH_BYTES], State.PREPARED, envelope.original);
            }
        }
    }

    /**
     * Opens a new publishing session in a clear root. Existing evidence requires separate recovery.
     * The caller owns the operation guard and closes it after the journal guard.
     */
    static TimestampTransactionJournal openNewWithinOperation(EditJournalStore store,
        EditJournalStore.OperationGuard operation) throws IOException {
        return openNew(store, operation, null);
    }

    static TimestampTransactionJournal openNewWithSyncFailureProbeForTest(EditJournalStore store,
        EditJournalStore.OperationGuard operation, BeforeDirectorySync probe) throws IOException {
        if (probe == null) throw new IOException("Missing sync failure probe");
        return openNew(store, operation, probe);
    }

    private static TimestampTransactionJournal openNew(EditJournalStore store,
        EditJournalStore.OperationGuard operation, BeforeDirectorySync probe) throws IOException {
        if (store == null) throw new IOException("Missing photo operation store");
        if (Thread.currentThread().isInterrupted()) throw new IOException("Timestamp journal opening was interrupted");
        store.requireNoTimestampEvidence(operation);
        Path directory = store.prepareTimestampDirectory(operation);
        return new TimestampTransactionJournal(directory, null, TimestampTransactionJournal::defaultMetadata,
            true, probe, store, operation, null);
    }

    static TimestampTransactionJournal openExistingWithinOperation(EditJournalStore store,
        EditJournalStore.OperationGuard operation, EditJournalStore.Guard photo, String reviewId) throws IOException {
        TimestampTransactionInspector.requireAvailable();
        if (store == null) throw new IOException("Missing photo operation store");
        store.requirePhotoOperation(operation, photo, reviewId);
        Path directory = store.requireTimestampDirectory(operation);
        return new TimestampTransactionJournal(directory, null, TimestampTransactionJournal::defaultMetadata,
            true, null, store, operation, photo);
    }

    /** Android prototype seam for an already provisioned, isolated test directory. */
    static TimestampTransactionJournal openIsolatedForTest(Path directory) throws IOException {
        return new TimestampTransactionJournal(directory, null, TimestampTransactionJournal::defaultMetadata,
            true, null, null, null, null);
    }

    static TimestampTransactionJournal withSyncFailureProbeForTest(Path directory, BeforeDirectorySync probe) throws IOException {
        if (probe == null) throw new IOException("Missing sync failure probe");
        return new TimestampTransactionJournal(directory, null, TimestampTransactionJournal::defaultMetadata,
            true, probe, null, null, null);
    }

    /** Explicit host-test seam for isolated storage with an injected, host-specific sync. */
    TimestampTransactionJournal(Path directory, DirectorySync directorySync, MetadataReader metadata) throws IOException {
        this(directory, directorySync, metadata, false, null, null, null, null);
    }

    private TimestampTransactionJournal(Path directory, DirectorySync directorySync, MetadataReader metadata,
        boolean androidDirectory, BeforeDirectorySync beforeDirectorySync, EditJournalStore operationStore,
        EditJournalStore.OperationGuard operation, EditJournalStore.Guard existingPhoto) throws IOException {
        if (metadata == null || directory == null || (!androidDirectory && directorySync == null))
            throw new IOException("Missing verifiable journal directory backend");
        this.metadata = metadata;
        Path absolute = directory.toAbsolutePath().normalize();
        // Android may legitimately alias a parent (/data/user/0 -> /data/data).
        // Reject the supplied final entry itself if it is a link, then retain only
        // the verified canonical directory. Never follow the caller's alias again.
        BasicFileAttributes supplied = metadata.read(absolute);
        if (!supplied.isDirectory() || supplied.isSymbolicLink() || supplied.fileKey() == null)
            throw new IOException("Supplied final journal directory is not a verifiable real directory");
        this.directory = absolute.toRealPath();
        this.operationStore = operationStore;
        this.operation = operation;
        this.existingPhoto = existingPhoto;
        if (operationStore == null) {
            for (Path component : this.directory) {
                if (component.toString().equals("timestamp-transactions"))
                    throw new IOException("The reserved timestamp journal directory requires a photo operation guard");
            }
        }
        checkOperation();
        BasicFileAttributes attributes = directoryAttributes();
        BasicFileAttributes suppliedAgain = metadata.read(absolute);
        if (!attributes.isDirectory() || attributes.isSymbolicLink() || attributes.fileKey() == null
                || !supplied.fileKey().equals(attributes.fileKey()) || !suppliedAgain.isDirectory()
                || suppliedAgain.isSymbolicLink() || !supplied.fileKey().equals(suppliedAgain.fileKey()))
            throw new IOException("Journal directory changed during canonicalization");
        this.directoryKey = attributes.fileKey();
        this.directorySync = directorySync;
        this.androidDirectory = androidDirectory;
        this.beforeDirectorySync = beforeDirectorySync;
        if (androidDirectory) {
            StructStat identity = androidDirectoryStat(this.directory);
            directoryDevice = identity.st_dev; directoryInode = identity.st_ino;
        } else { directoryDevice = 0; directoryInode = 0; }
    }
    private static BasicFileAttributes defaultMetadata(Path path) throws IOException {
        return Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
    }
    private static StructStat androidDirectoryStat(Path path) throws IOException {
        try {
            StructStat stat = Os.lstat(path.toString());
            if (!OsConstants.S_ISDIR(stat.st_mode) || stat.st_dev == 0 || stat.st_ino == 0)
                throw new IOException("Android timestamp journal directory identity unavailable");
            return stat;
        } catch (ErrnoException | LinkageError unavailable) {
            throw new IOException("Android timestamp journal directory is unavailable", unavailable);
        }
    }
    private StructStat androidLockStat() throws IOException {
        try {
            StructStat stat = Os.lstat(directory.resolve(LOCK_NAME).toString());
            if (!OsConstants.S_ISREG(stat.st_mode) || stat.st_nlink != 1 || stat.st_dev == 0 || stat.st_ino == 0
                    || (existingPhoto != null && stat.st_size != 0))
                throw new IOException("Invalid timestamp operation lock file");
            return stat;
        } catch (ErrnoException | LinkageError unavailable) {
            throw new IOException("Timestamp operation lock file is unavailable", unavailable);
        }
    }
    private void requireLockFile(StructStat expected) throws IOException {
        if (expected == null) return;
        StructStat current = androidLockStat();
        if (current.st_dev != expected.st_dev || current.st_ino != expected.st_ino)
            throw new IOException("Timestamp operation lock file changed");
    }
    private void requireAndroidDirectory(StructStat actual) throws IOException {
        if (!OsConstants.S_ISDIR(actual.st_mode) || actual.st_dev != directoryDevice || actual.st_ino != directoryInode)
            throw new IOException("Android timestamp journal directory changed");
    }
    private static void closeAndroidDirectory(FileDescriptor descriptor) throws IOException {
        try { Os.close(descriptor); }
        catch (ErrnoException failed) { throw new IOException("Timestamp journal directory close failed", failed); }
    }
    private BasicFileAttributes directoryAttributes() throws IOException {
        return metadata.read(directory);
    }
    private void checkOperation() throws IOException {
        if (operationStore != null && !directory.equals(operationStore.requireTimestampDirectory(operation)))
            throw new IOException("Timestamp journal directory changed");
        if (existingPhoto != null) operationStore.requirePhotoOperation(operation, existingPhoto, existingPhoto.id);
    }
    private void checkDirectory() throws IOException {
        BasicFileAttributes actual = directoryAttributes();
        if (!actual.isDirectory() || actual.fileKey() == null || !directoryKey.equals(actual.fileKey())
                || !directory.equals(directory.toRealPath())) throw new IOException("Timestamp journal directory changed");
    }
    final class Guard implements AutoCloseable {
        private final Thread owner = Thread.currentThread();
        private final FileChannel channel;
        private final FileLock lock;
        private final FileDescriptor directoryDescriptor;
        private final StructStat lockIdentity;
        private final EditJournalStore.OperationGuard.TimestampLease operationLease;
        private final EditJournalStore.Guard.TimestampLease photoLease;
        private EditJournalStore.Guard preparingPhoto;
        private String preparingTransactionId, inspectedBackupId;
        // In-memory continuity only; neither reading nor re-forcing persisted intent grants it.
        private String ownedAttemptId;
        private byte[] ownedAttemptHead;
        private boolean closed;
        private Guard(FileChannel channel, FileLock lock, FileDescriptor directoryDescriptor, StructStat lockIdentity,
            EditJournalStore.OperationGuard.TimestampLease operationLease, EditJournalStore.Guard.TimestampLease photoLease) {
            this.channel = channel; this.lock = lock; this.directoryDescriptor = directoryDescriptor;
            this.lockIdentity = lockIdentity;
            this.operationLease = operationLease;
            this.photoLease = photoLease;
        }
        private void check(TimestampTransactionJournal expected) throws IOException, InterruptedException {
            if (TimestampTransactionJournal.this != expected || Thread.currentThread() != owner || closed || !lock.isValid())
                throw new IOException("Timestamp journal guard unavailable");
            interrupted(); checkOperation(); checkDirectory(); requireLockFile(lockIdentity);
            if (preparingPhoto != null) operationStore.requirePhotoOperation(operation, preparingPhoto, preparingPhoto.id);
            if (androidDirectory) {
                requireAndroidDirectory(androidDirectoryStat(directory));
                try { requireAndroidDirectory(Os.fstat(directoryDescriptor)); }
                catch (ErrnoException | LinkageError failed) { throw new IOException("Held timestamp directory identity unavailable", failed); }
            }
        }
        private void requireOwnedAttempt(History history) throws IOException {
            if (history.last().uncertainAttempt() && (!history.envelope.id.equals(ownedAttemptId)
                    || ownedAttemptHead == null || !MessageDigest.isEqual(history.head, ownedAttemptHead)))
                throw new IOException("Persisted timestamp attempt has no live publishing guard; review required");
        }
        private void invalidateAttempt() { ownedAttemptId = null; ownedAttemptHead = null; }
        private void observeHead(History history) {
            if (history.envelope.id.equals(ownedAttemptId) && (ownedAttemptHead == null
                    || !MessageDigest.isEqual(ownedAttemptHead, history.head))) invalidateAttempt();
        }
        private void published(History history) {
            if (history.last().uncertainAttempt()) {
                ownedAttemptId = history.envelope.id;
                ownedAttemptHead = history.head.clone();
            } else if (history.envelope.id.equals(ownedAttemptId)) {
                ownedAttemptId = null;
                ownedAttemptHead = null;
            }
        }
        public void close() throws IOException {
            if (Thread.currentThread() != owner) throw new IOException("Timestamp journal guard belongs to another thread");
            if (closed) return;
            closed = true;
            ownedAttemptId = null; ownedAttemptHead = null;
            try (EditJournalStore.Guard.TimestampLease item = photoLease;
                 EditJournalStore.OperationGuard.TimestampLease lease = operationLease) {
                try { try { lock.release(); } finally { channel.close(); } }
                finally { if (directoryDescriptor != null) closeAndroidDirectory(directoryDescriptor); }
            } finally { synchronized (ACTIVE) { ACTIVE.remove(directory); } }
        }
    }
    Guard acquire() throws IOException {
        checkOperation();
        if (operation != null && Thread.currentThread().isInterrupted())
            throw new IOException("Timestamp journal acquisition was interrupted");
        synchronized (ACTIVE) { if (!ACTIVE.add(directory)) throw new IOException("Another timestamp journal operation is active"); }
        FileChannel channel = null;
        FileDescriptor directoryDescriptor = null;
        EditJournalStore.OperationGuard.TimestampLease operationLease = null;
        EditJournalStore.Guard.TimestampLease photoLease = null;
        try {
            if (existingPhoto != null) photoLease = existingPhoto.pinTimestampJournal();
            if (operation != null) operationLease = operation.pinTimestampJournal();
            checkDirectory();
            if (androidDirectory) {
                requireAndroidDirectory(androidDirectoryStat(directory));
                try {
                    directoryDescriptor = Os.open(directory.toString(), OsConstants.O_RDONLY | OsConstants.O_NOFOLLOW
                        | OsConstants.O_CLOEXEC | OsConstants.O_NONBLOCK, 0);
                    requireAndroidDirectory(Os.fstat(directoryDescriptor));
                } catch (ErrnoException failed) { throw new IOException("Cannot pin timestamp journal directory", failed); }
            }
            checkOperation();
            StructStat lockIdentity;
            Path lockPath = directory.resolve(LOCK_NAME);
            if (existingPhoto != null) {
                lockIdentity = androidLockStat();
                channel = FileChannel.open(lockPath, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS);
            } else {
                if (operationStore != null) operationStore.requireNoTimestampEvidence(operation);
                StandardOpenOption create = operation == null ? StandardOpenOption.CREATE : StandardOpenOption.CREATE_NEW;
                channel = FileChannel.open(lockPath, create, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS);
                lockIdentity = operation == null ? null : androidLockStat();
            }
            FileLock lock = channel.tryLock();
            if (lock == null) throw new IOException("Another timestamp journal operation is active");
            checkOperation();
            checkDirectory();
            requireLockFile(lockIdentity);
            return new Guard(channel, lock, directoryDescriptor, lockIdentity, operationLease, photoLease);
        } catch (IOException | RuntimeException | Error failure) {
            try (EditJournalStore.Guard.TimestampLease item = photoLease;
                 EditJournalStore.OperationGuard.TimestampLease lease = operationLease) {
                try { if (channel != null) channel.close(); }
                finally { if (directoryDescriptor != null) closeAndroidDirectory(directoryDescriptor); }
            } catch (IOException closeFailure) { failure.addSuppressed(closeFailure); }
            finally { synchronized (ACTIVE) { ACTIVE.remove(directory); } }
            if (failure instanceof OverlappingFileLockException) throw new IOException("Another timestamp journal operation is active", failure);
            if (failure instanceof LinkageError) throw new IOException("Android timestamp directory operations unavailable", failure);
            throw failure;
        }
    }

    void requireLiveGuard(Guard guard) throws IOException, InterruptedException {
        if (guard == null) throw new IOException("Missing timestamp journal guard");
        guard.check(this);
    }

    void requireBackupFence(Guard guard, EditJournalStore store, EditJournalStore.OperationGuard common,
                            EditJournalStore.Guard photo, String transactionId, boolean publishing)
        throws IOException, InterruptedException {
        requireLiveGuard(guard);
        EditJournalStore.Guard expectedPhoto = !publishing && existingPhoto != null ? existingPhoto : guard.preparingPhoto;
        String expectedId = publishing ? guard.preparingTransactionId : guard.inspectedBackupId;
        if (operationStore != store || operation != common || photo == null || photo != expectedPhoto
            || expectedId == null || !expectedId.equals(transactionId))
            throw new IOException("Timestamp backup is outside its journal fence");
        store.requirePhotoOperation(operation, photo, photo.id);
    }

    void requireOwnedIntent(Guard guard, History expected, State intent) throws Exception {
        History current = verifyDurable(guard, expected);
        if (current.last() != intent || !intent.uncertainAttempt())
            throw new IOException("Missing expected timestamp mutation intent");
        guard.requireOwnedAttempt(current);
        requireLiveGuard(guard);
    }

    History begin(Guard guard, Envelope envelope, Snapshot original) throws Exception {
        requireWritable();
        guard.check(this);
        if (envelope == null || !envelope.original.same(original)) throw new IOException("Original evidence differs");
        if (!entries(envelope.id).isEmpty()) throw new IOException("Timestamp transaction already has evidence");
        return publish(guard, envelope, null, 0, new byte[HASH_BYTES], State.PREPARED, original);
    }
    History append(Guard guard, History expected, State next, Snapshot receipt) throws Exception {
        try { return appendChecked(guard, expected, next, receipt); }
        catch (Exception | Error failure) {
            if (guard != null) guard.invalidateAttempt();
            throw failure;
        }
    }
    private History appendChecked(Guard guard, History expected, State next, Snapshot receipt) throws Exception {
        requireWritable();
        guard.check(this);
        if (expected == null || next == null) throw new IOException("Missing timestamp transition");
        History current = read(guard, expected.envelope.id);
        sameHead(expected, current);
        if (current.backupBinding != null) throw new IOException("Bound timestamp evidence has no effectful transitions");
        guard.requireOwnedAttempt(current);
        if (!allowed(current.last(), next)) throw new IOException("Invalid timestamp transition");
        validateReceipt(current.envelope, next, receipt);
        if (current.entries.size() >= MAX_RECORDS) throw new IOException("Too many timestamp transitions");
        return publish(guard, current.envelope, null, current.entries.size(), current.head, next, receipt);
    }
    History read(Guard guard, String id) throws Exception {
        try {
            History history = readChecked(guard, id);
            guard.observeHead(history);
            return history;
        } catch (Exception | Error failure) {
            if (guard != null) guard.invalidateAttempt();
            throw failure;
        }
    }
    private History readChecked(Guard guard, String id) throws Exception {
        guard.check(this);
        Set<String> inspected = existingPhoto == null ? null : inspectEntries(guard, id);
        Set<String> files = inspected == null ? entries(id) : new HashSet<>(inspected);
        files.remove(TimestampBackupCheckpoint.dataName(id));
        files.remove(TimestampBackupCheckpoint.checkpointName(id));
        if (files.isEmpty() || files.size() > MAX_RECORDS * 2 || files.size() % 2 != 0)
            throw new IOException("Missing or incomplete timestamp evidence");
        List<Entry> states = new ArrayList<>(); Envelope envelope = null;
        BackupBinding binding = null;
        int journalVersion = 0;
        byte[] prior = new byte[HASH_BYTES], envelopeBytes = null;
        for (int index = 0; index < files.size() / 2; index++) {
            guard.check(this);
            Path claim = file(id, index, ".claim"), record = file(id, index, ".record");
            if (!files.contains(claim.getFileName().toString()) || !files.contains(record.getFileName().toString()))
                throw new IOException("Timestamp journal gap or unknown entry");
            byte[] claimed = readBounded(claim, HASH_BYTES);
            byte[] encoded = readBounded(record, MAX_RECORD_BYTES);
            if (claimed.length != HASH_BYTES || encoded.length <= HASH_BYTES) throw new IOException("Incomplete timestamp journal record");
            byte[] body = Arrays.copyOf(encoded, encoded.length - HASH_BYTES);
            byte[] checksum = Arrays.copyOfRange(encoded, body.length, encoded.length);
            if (!MessageDigest.isEqual(checksum, hash(body)) || !MessageDigest.isEqual(checksum, claimed))
                throw new IOException("Timestamp journal checksum differs");
            try (DataInputStream input = new DataInputStream(new ByteArrayInputStream(body))) {
                int magic = input.readInt(), version = input.readInt();
                if (magic != MAGIC || (version != UNBOUND_VERSION && version != BOUND_VERSION)
                    || (index != 0 && version != journalVersion) || input.readInt() != index)
                    throw new IOException("Unsupported timestamp journal header");
                journalVersion = version;
                byte[] previous = new byte[HASH_BYTES]; input.readFully(previous);
                if (!MessageDigest.isEqual(prior, previous)) throw new IOException("Timestamp journal chain differs");
                int envelopeLength = input.readInt();
                if (envelopeLength < 1 || envelopeLength > MAX_RECORD_BYTES || envelopeLength > input.available())
                    throw new IOException("Invalid timestamp envelope size");
                byte[] currentEnvelope = new byte[envelopeLength]; input.readFully(currentEnvelope);
                Envelope decoded = decodeEnvelope(currentEnvelope);
                if (!id.equals(decoded.id) || (envelopeBytes != null && !Arrays.equals(envelopeBytes, currentEnvelope)))
                    throw new IOException("Timestamp envelope differs across records");
                if (envelope == null) { envelope = decoded; envelopeBytes = currentEnvelope; }
                if (version == BOUND_VERSION) {
                    BackupBinding decodedBinding = new BackupBinding(text(input), text(input));
                    if (binding != null && !binding.same(decodedBinding))
                        throw new IOException("Timestamp backup binding differs across records");
                    binding = decodedBinding;
                }
                State state = State.decode(input.readInt());
                int hasReceipt = input.readUnsignedByte();
                if (hasReceipt != 0 && hasReceipt != 1) throw new IOException("Invalid receipt flag");
                Snapshot receipt = hasReceipt == 1 ? snapshot(input) : null;
                if (input.read() != -1) throw new IOException("Unexpected timestamp record data");
                if (!allowed(states.isEmpty() ? null : states.get(states.size() - 1).state, state))
                    throw new IOException("Invalid persisted timestamp transition");
                validateReceipt(envelope, state, receipt);
                states.add(new Entry(state, receipt)); prior = checksum;
            } catch (IllegalArgumentException malformed) { throw new IOException("Invalid timestamp journal data", malformed); }
        }
        if (inspected != null && !inspected.equals(namespaceFiles(id, files, binding != null)))
            throw new IOException("Timestamp backup files do not match the journal version");
        if (binding != null) {
            EditJournalStore.Guard photo = existingPhoto == null ? guard.preparingPhoto : existingPhoto;
            if (photo == null || !binding.reviewId.equals(photo.id))
                throw new IOException("Timestamp backup belongs to another photo review");
            requireBackupNamespace(guard, id, files, true);
            guard.inspectedBackupId = id;
            try {
                TimestampBackupCheckpoint.inspectWithinJournal(operationStore, operation, photo, envelope,
                    binding.checkpointSha256, this, guard);
            } finally {
                guard.inspectedBackupId = null;
            }
        }
        if (inspected != null || binding != null) requireBackupNamespace(guard, id, files, binding != null);
        guard.check(this);
        return new History(envelope, binding, states, prior);
    }
    /** Re-force a complete observed prefix after restart; no mutation authorization is returned. */
    History verifyDurable(Guard guard, History expected) throws Exception {
        try { return verifyDurableChecked(guard, expected); }
        catch (Exception | Error failure) {
            if (guard != null) guard.invalidateAttempt();
            throw failure;
        }
    }
    private History verifyDurableChecked(Guard guard, History expected) throws Exception {
        requireWritable();
        guard.check(this);
        if (expected == null) throw new IOException("Missing reviewed timestamp history");
        History current = read(guard, expected.envelope.id); sameHead(expected, current);
        if (current.backupBinding != null) throw new IOException("Bound timestamp evidence has no effectful transitions");
        for (int index = 0; index < current.entries.size(); index++) {
            for (String suffix : new String[]{".claim", ".record"}) {
                guard.check(this);
                Path path = file(current.envelope.id, index, suffix);
                BasicFileAttributes before = regular(path);
                try (FileChannel channel = FileChannel.open(path, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)) {
                    channel.force(true);
                }
                requireStable(before, regular(path));
            }
        }
        syncDirectory(guard);
        History verified = read(guard, current.envelope.id); sameHead(current, verified);
        return verified;
    }
    private History publish(Guard guard, Envelope envelope, BackupBinding binding, int index, byte[] previous,
                            State state, Snapshot receipt) throws Exception {
        validateReceipt(envelope, state, receipt);
        byte[] envelopeBytes = encodeEnvelope(envelope);
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (DataOutputStream out = new DataOutputStream(bytes)) {
            out.writeInt(MAGIC); out.writeInt(binding == null ? UNBOUND_VERSION : BOUND_VERSION); out.writeInt(index); out.write(previous);
            out.writeInt(envelopeBytes.length); out.write(envelopeBytes);
            if (binding != null) { text(out, binding.reviewId); text(out, binding.checkpointSha256); }
            out.writeInt(state.code); out.writeByte(receipt == null ? 0 : 1);
            if (receipt != null) snapshot(out, receipt);
        }
        if (bytes.size() > MAX_RECORD_BYTES - HASH_BYTES) throw new IOException("Timestamp record is too large");
        byte[] checksum = hash(bytes.toByteArray()); bytes.write(checksum);
        // Exclusive claim remains forever. Half-published or truncated pairs are always rejected.
        writeNew(guard, file(envelope.id, index, ".claim"), checksum);
        writeNew(guard, file(envelope.id, index, ".record"), bytes.toByteArray());
        History verified = read(guard, envelope.id);
        if (verified.entries.size() != index + 1 || !MessageDigest.isEqual(verified.head, checksum))
            throw new IOException("Timestamp journal publication readback differs");
        guard.published(verified);
        return verified;
    }
    private void writeNew(Guard guard, Path path, byte[] bytes) throws Exception {
        guard.check(this);
        try (FileChannel channel = FileChannel.open(path, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)) {
            ByteBuffer data = ByteBuffer.wrap(bytes);
            while (data.hasRemaining()) { interrupted(); channel.write(data); }
            interrupted(); channel.force(true);
        }
        guard.check(this); syncDirectory(guard);
    }
    private void syncDirectory(Guard guard) throws Exception {
        guard.check(this);
        if (androidDirectory) {
            if (beforeDirectorySync != null) beforeDirectorySync.beforeSync();
            guard.check(this);
            try { Os.fsync(guard.directoryDescriptor); }
            catch (ErrnoException | LinkageError failed) { throw new IOException("Timestamp journal directory fsync failed", failed); }
        } else { directorySync.sync(directory); }
        guard.check(this);
    }
    private Set<String> entries(String id) throws IOException {
        requireId(id);
        Set<String> names = new HashSet<>();
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(directory, id + ".*")) {
            for (Path file : stream) {
                if (names.size() >= MAX_RECORDS * 2) throw new IOException("Too many timestamp journal entries");
                names.add(file.getFileName().toString());
            }
        }
        return names;
    }

    private Set<String> inspectEntries(Guard guard, String id) throws IOException, InterruptedException {
        requireId(id);
        guard.check(this);
        BasicFileAttributes before = directoryAttributes();
        Set<String> names = new HashSet<>();
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(directory)) {
            boolean lockSeen = false;
            for (Path entry : stream) {
                interrupted();
                String name = entry.getFileName().toString();
                if (LOCK_NAME.equals(name)) {
                    lockSeen = true;
                } else if (name.startsWith(id + ".") || name.equals(TimestampBackupCheckpoint.dataName(id))
                    || name.equals(TimestampBackupCheckpoint.checkpointName(id))) {
                    if (names.size() >= MAX_RECORDS * 2 + 2)
                        throw new IOException("Too many timestamp journal entries");
                    names.add(name);
                } else {
                    throw new IOException("Unexpected evidence in the timestamp namespace");
                }
            }
            if (!lockSeen) throw new IOException("Missing timestamp operation lock");
        } catch (DirectoryIteratorException failed) {
            throw new IOException("Cannot inspect the timestamp namespace", failed);
        }
        requireStable(before, directoryAttributes());
        guard.check(this);
        return names;
    }

    private static Set<String> namespaceFiles(String id, Set<String> chain, boolean bound) {
        if (!bound) return chain;
        Set<String> names = new HashSet<>(chain);
        names.add(TimestampBackupCheckpoint.dataName(id));
        names.add(TimestampBackupCheckpoint.checkpointName(id));
        return names;
    }

    private void requireBackupNamespace(Guard guard, String id, Set<String> chain, boolean bound)
        throws IOException, InterruptedException {
        if (!namespaceFiles(id, chain, bound).equals(inspectEntries(guard, id)))
            throw new IOException("Timestamp namespace changed or is incomplete");
    }

    private void requireWritable() throws IOException {
        if (existingPhoto != null) throw new IOException("Existing timestamp evidence is read-only");
    }
    private Path file(String id, int index, String suffix) {
        requireId(id);
        if (index < 0 || index >= MAX_RECORDS) throw new IllegalArgumentException("Invalid timestamp record index");
        return directory.resolve(id + "." + index + suffix);
    }
    private BasicFileAttributes regular(Path path) throws IOException {
        BasicFileAttributes value = metadata.read(path);
        if (!value.isRegularFile() || value.fileKey() == null) throw new IOException("Timestamp record is not a verifiable regular file");
        if (existingPhoto != null) {
            try {
                StructStat stat = Os.lstat(path.toString());
                if (!OsConstants.S_ISREG(stat.st_mode) || stat.st_nlink != 1 || stat.st_dev == 0 || stat.st_ino == 0)
                    throw new IOException("Unexpected timestamp record identity");
            } catch (ErrnoException | LinkageError unavailable) {
                throw new IOException("Timestamp record identity is unavailable", unavailable);
            }
        }
        return value;
    }
    private static void requireStable(BasicFileAttributes before, BasicFileAttributes after) throws IOException {
        if (!before.fileKey().equals(after.fileKey()) || before.size() != after.size()
                || !before.lastModifiedTime().equals(after.lastModifiedTime())) throw new IOException("Timestamp record changed during inspection");
    }
    private byte[] readBounded(Path path, int limit) throws IOException {
        BasicFileAttributes before = regular(path);
        if (before.size() > limit) throw new IOException("Timestamp record exceeds its bound");
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (InputStream input = Files.newInputStream(path, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
            byte[] buffer = new byte[1024]; int count;
            while ((count = input.read(buffer)) != -1) {
                if (count > limit - bytes.size()) throw new IOException("Timestamp record grew beyond its bound");
                bytes.write(buffer, 0, count);
            }
        }
        requireStable(before, regular(path));
        if (bytes.size() != before.size()) throw new IOException("Timestamp record length changed");
        return bytes.toByteArray();
    }
    static void sameHead(History expected, History actual) throws IOException {
        if (!expected.envelope.id.equals(actual.envelope.id) || expected.entries.size() != actual.entries.size()
                || !MessageDigest.isEqual(expected.head, actual.head)) throw new IOException("Timestamp journal changed since review");
    }
    private static boolean allowed(State previous, State next) {
        if (previous == null) return next == State.PREPARED;
        switch (previous) {
            case PREPARED: return next == State.BYTE_ATTEMPT || next == State.ABORTED;
            case BYTE_ATTEMPT: return next == State.BYTES_VERIFIED;
            case BYTES_VERIFIED: return next == State.MTIME_ATTEMPT || next == State.RESTORE_BYTES_ATTEMPT;
            case MTIME_ATTEMPT: return next == State.OUTPUT_VERIFIED;
            case OUTPUT_VERIFIED: return next == State.COMMITTED || next == State.RESTORE_BYTES_ATTEMPT;
            case COMMITTED: return next == State.RESTORE_BYTES_ATTEMPT;
            case RESTORE_BYTES_ATTEMPT: return next == State.RESTORE_BYTES_VERIFIED;
            case RESTORE_BYTES_VERIFIED: return next == State.RESTORE_MTIME_ATTEMPT;
            case RESTORE_MTIME_ATTEMPT: return next == State.RESTORED;
            default: return false;
        }
    }
    private static void validateReceipt(Envelope envelope, State state, Snapshot receipt) throws IOException {
        if (state == null) throw new IOException("Missing timestamp journal state");
        switch (state) {
            case PREPARED: case ABORTED:
                if (!envelope.original.same(receipt)) throw new IOException("Original receipt differs");
                return;
            case BYTES_VERIFIED: case OUTPUT_VERIFIED: case RESTORE_BYTES_VERIFIED: case RESTORED:
                if (!envelope.original.sameIdentity(receipt)) throw new IOException("Timestamp receipt identity differs");
                boolean staged = state == State.BYTES_VERIFIED || state == State.OUTPUT_VERIFIED;
                if (receipt.size != (staged ? envelope.stagedSize : envelope.original.size)
                        || !receipt.sha256.equals(staged ? envelope.stagedSha256 : envelope.original.sha256))
                    throw new IOException("Timestamp receipt content differs");
                if (state == State.OUTPUT_VERIFIED && !envelope.target.same(receipt.mtime)) throw new IOException("Target timestamp differs");
                if (state == State.RESTORED && !envelope.original.mtime.same(receipt.mtime)) throw new IOException("Exact original timestamp differs");
                return;
            default:
                if (receipt != null) throw new IOException("Unexpected receipt on timestamp intent or commit");
        }
    }
    static byte[] encodeEnvelope(Envelope envelope) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (DataOutputStream out = new DataOutputStream(bytes)) {
            text(out, envelope.id); text(out, envelope.reviewSha256); text(out, envelope.sourceUri);
            text(out, envelope.primaryRoot); text(out, envelope.sourcePath); text(out, envelope.sourceName);
            snapshot(out, envelope.original); out.writeLong(envelope.stagedSize); text(out, envelope.stagedSha256);
            text(out, envelope.backupSha256); stamp(out, envelope.target);
        }
        return bytes.toByteArray();
    }
    private static Envelope decodeEnvelope(byte[] bytes) throws IOException {
        try (DataInputStream input = new DataInputStream(new ByteArrayInputStream(bytes))) {
            Envelope value = new Envelope(text(input), text(input), text(input), text(input), text(input), text(input),
                snapshot(input), input.readLong(), text(input), text(input), stamp(input));
            if (input.read() != -1) throw new IOException("Unexpected timestamp envelope data");
            return value;
        } catch (IllegalArgumentException invalid) { throw new IOException("Invalid timestamp envelope", invalid); }
    }
    private static void snapshot(DataOutputStream out, Snapshot value) throws IOException {
        out.writeLong(value.device); out.writeLong(value.inode); out.writeLong(value.size);
        text(out, value.sha256); text(out, value.bootMount); stamp(out, value.mtime); stamp(out, value.ctime);
    }
    private static Snapshot snapshot(DataInputStream input) throws IOException {
        return new Snapshot(input.readLong(), input.readLong(), input.readLong(), text(input), text(input), stamp(input), stamp(input));
    }
    private static void stamp(DataOutputStream out, Stamp value) throws IOException { out.writeLong(value.seconds); out.writeInt(value.nanos); }
    private static Stamp stamp(DataInputStream input) throws IOException { return new Stamp(input.readLong(), input.readInt()); }
    private static void text(DataOutputStream out, String value) throws IOException {
        requireText(value); byte[] bytes = value.getBytes(StandardCharsets.UTF_8); out.writeInt(bytes.length); out.write(bytes);
    }
    private static String text(DataInputStream input) throws IOException {
        int length = input.readInt();
        if (length < 1 || length > MAX_TEXT_BYTES || length > input.available()) throw new IOException("Invalid timestamp text length");
        byte[] bytes = new byte[length]; input.readFully(bytes);
        try {
            String value = StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString();
            requireText(value); return value;
        } catch (CharacterCodingException | IllegalArgumentException invalid) { throw new IOException("Invalid timestamp text", invalid); }
    }
    private static void requireText(String value) {
        if (value == null || value.trim().isEmpty() || value.indexOf('\0') >= 0 || value.length() > MAX_TEXT_BYTES
                || !StandardCharsets.UTF_8.newEncoder().canEncode(value)
                || value.getBytes(StandardCharsets.UTF_8).length > MAX_TEXT_BYTES) throw new IllegalArgumentException("Invalid bounded timestamp text");
    }
    private static void requireId(String id) { if (id == null || !id.matches("[a-f0-9]{32}")) throw new IllegalArgumentException("Invalid timestamp transaction ID"); }
    private static void requireHash(String hash) { if (hash == null || !hash.matches("[a-f0-9]{64}")) throw new IllegalArgumentException("Invalid timestamp digest"); }
    private static byte[] hash(byte[] bytes) throws Exception { return MessageDigest.getInstance("SHA-256").digest(bytes); }
    private static void interrupted() throws InterruptedException {
        if (Thread.currentThread().isInterrupted()) throw new InterruptedException("Timestamp journal interrupted");
    }
}
