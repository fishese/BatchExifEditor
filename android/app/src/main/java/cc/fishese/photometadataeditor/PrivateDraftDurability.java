package cc.fishese.photometadataeditor;

import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructStat;
import java.io.FileDescriptor;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.security.MessageDigest;

/**
 * Revalidates and flushes existing private draft evidence under the photo operation fence.
 * Checked path and descriptor identities protect cooperating private storage. These checks
 * are not a defense against a process that can change files in place or race path resolution.
 */
final class PrivateDraftDurability {
    enum Mode { WRITE, RESTORE }

    interface BeforeSync {
        void check(Path path) throws IOException, InterruptedException;
    }

    interface Fence {
        void check() throws Exception;
    }

    private static final class Expected {
        final long size;
        final byte[] bytes, hash;

        private Expected(long size, byte[] bytes, byte[] hash) {
            this.size = size;
            this.bytes = bytes;
            this.hash = hash;
        }

        static Expected record(byte[] bytes) {
            if (bytes == null || bytes.length == 0 || bytes.length > 1024 * 1024)
                throw new IllegalArgumentException("Invalid private record expectation");
            return new Expected(bytes.length, bytes.clone(), null);
        }

        static Expected image(long size, String hash) {
            if (size <= 0 || hash == null || !hash.matches("[a-f0-9]{64}"))
                throw new IllegalArgumentException("Invalid private image expectation");
            byte[] digest = new byte[32];
            for (int i = 0; i < digest.length; i++) digest[i] = (byte) Integer.parseInt(hash.substring(i * 2, i * 2 + 2), 16);
            return new Expected(size, null, digest);
        }
    }

    private PrivateDraftDurability() {}

    static void sync(Path filesDirectory, Path root, EditJournalStore journals,
                     EditJournalStore.OperationGuard operation, EditJournalStore.Guard photo,
                     PreparedDraftReview reviewed, Mode mode) throws Exception {
        sync(filesDirectory, root, journals, operation, photo, reviewed, mode, path -> {});
    }

    // The declared files directory must be the direct parent of the draft root. Its parent is the
    // OS-provisioned app-data directory and the final sync boundary. The platform is responsible
    // for that directory's own parent entry. An alias above the app-data directory may resolve to
    // the same directory during this call. Symlinks at or below that directory are rejected.
    static void sync(Path filesDirectory, Path root, EditJournalStore journals,
                     EditJournalStore.OperationGuard operation, EditJournalStore.Guard photo,
                     PreparedDraftReview reviewed, Mode mode, BeforeSync beforeSync) throws Exception {
        if (reviewed == null || mode == null
            || filesDirectory == null || root == null || journals == null || beforeSync == null)
            throw new IllegalArgumentException("Missing private durability input");
        Path suppliedFiles = filesDirectory.toAbsolutePath(), suppliedRoot = root.toAbsolutePath();
        Path suppliedData = suppliedFiles.getParent();
        if (suppliedData == null || !suppliedFiles.equals(suppliedRoot.getParent())
            || !suppliedRoot.equals(suppliedRoot.normalize())) throw new IOException("Invalid private draft ancestry");
        BackupPlanStore.Plan source = reviewed.source;
        String id = source.id;
        EditJournalStore.requirePhotoOperation(suppliedRoot, id, operation, photo);
        journals.requireNoTimestampEvidence(operation);
        Path appData = suppliedData.toRealPath();
        try (Pin data = Pin.directory(appData);
             Pin files = Pin.directory(appData.resolve(suppliedFiles.getFileName()));
             Pin draft = Pin.directory(files.path.resolve(suppliedRoot.getFileName()));
             Pin backup = Pin.directory(draft.path.resolve("backups"));
             Pin checkpoint = Pin.directory(draft.path.resolve("checkpoints"));
             Pin plans = Pin.directory(draft.path.resolve("plans"));
             Pin reviews = Pin.directory(draft.path.resolve("reviews"));
             Pin stages = mode == Mode.WRITE ? Pin.directory(draft.path.resolve("stages")) : null;
             Pin original = new Pin(backup.path.resolve(id + ".data"), false);
             Pin record = new Pin(backup.path.resolve(id + ".record"), false);
             Pin ready = new Pin(checkpoint.path.resolve(id + ".ready"), false);
             Pin plan = new Pin(plans.path.resolve(id + ".plan"), false);
             Pin review = new Pin(reviews.path.resolve(id + ".review"), false);
             Pin reference = stages != null && Files.exists(stages.path.resolve(id + ".reference.jpg"), LinkOption.NOFOLLOW_LINKS)
                 ? new Pin(stages.path.resolve(id + ".reference.jpg"), false) : null;
             Pin staged = stages == null ? null : new Pin(stages.path.resolve(id + ".description.jpg"), false)) {
            Fence held = () -> {
                interrupted();
                EditJournalStore.requirePhotoOperation(suppliedRoot, id, operation, photo);
                data.requireAlias(suppliedData);
                files.requireAlias(suppliedFiles);
                draft.requireAlias(suppliedRoot);
                backup.check();
                checkpoint.check();
                plans.check();
                reviews.check();
                if (stages != null) stages.check();
            };
            held.check();
            byte[] buffer = new byte[64 * 1024];
            Expected originalBytes = Expected.image(source.size, source.sha256);
            verify(original, originalBytes, buffer, held, beforeSync);
            verify(record, Expected.record(VerifiedBackupStore.recordBytes(source.size, source.sha256)), buffer, held, beforeSync);
            verify(ready, Expected.record(BackupCheckpointStore.bytes(source)), buffer, held, beforeSync);
            verify(plan, Expected.record(BackupPlanStore.encode(source)), buffer, held, beforeSync);
            verify(review, Expected.record(DraftReviewStore.encode(reviewed)), buffer, held, beforeSync);
            if (stages != null) {
                if (reference != null) verify(reference, originalBytes, buffer, held, beforeSync);
                verify(staged, Expected.image(reviewed.stagedSize, reviewed.stagedSha256), buffer, held, beforeSync);
            }
            backup.sync(held, beforeSync);
            checkpoint.sync(held, beforeSync);
            plans.sync(held, beforeSync);
            reviews.sync(held, beforeSync);
            if (stages != null) stages.sync(held, beforeSync);
            beforeSync.check(draft.path.resolve("journals"));
            held.check();
            journals.syncForEffect(operation);
            draft.sync(held, beforeSync);
            files.sync(held, beforeSync);
            data.sync(held, beforeSync);
            original.check();
            record.check();
            ready.check();
            plan.check();
            review.check();
            if (stages != null) {
                if (reference != null) reference.check();
                staged.check();
            }
            held.check();
            journals.requireNoTimestampEvidence(operation);
        } catch (ErrnoException | LinkageError unavailable) {
            throw new IOException("Cannot establish private draft durability", unavailable);
        }
    }

    private static void verify(Pin file, Expected expected, byte[] buffer,
                               Fence held, BeforeSync beforeSync) throws Exception {
        held.check();
        if (file.identity.st_size != expected.size) throw new IOException("Private draft file size differs");
        file.sync(held, beforeSync);
        verifyContents(file, expected, buffer, held);
    }

    private static void verifyContents(Pin file, Expected expected, byte[] buffer, Fence held) throws Exception {
        MessageDigest digest = expected.hash == null ? null : MessageDigest.getInstance("SHA-256");
        long position = 0;
        while (position < expected.size) {
            interrupted();
            int count = Os.pread(file.descriptor, buffer, 0, (int) Math.min(buffer.length, expected.size - position), position);
            if (count <= 0) throw new IOException("Private draft file ended early");
            if (digest != null) digest.update(buffer, 0, count);
            else for (int i = 0; i < count; i++) {
                if (buffer[i] != expected.bytes[(int) position + i]) throw new IOException("Private draft record differs");
            }
            position += count;
        }
        if (digest != null && !MessageDigest.isEqual(expected.hash, digest.digest()))
            throw new IOException("Private draft image differs");
        held.check();
        file.check();
    }

    private static void interrupted() throws InterruptedException {
        if (Thread.currentThread().isInterrupted()) throw new InterruptedException("Private draft durability check interrupted");
    }

    static final class Pin implements AutoCloseable {
        final Path path;
        final FileDescriptor descriptor;
        final StructStat identity;
        final boolean directory;

        static Pin directory(Path path) throws Exception { return new Pin(path, true, false); }
        static Pin record(Path path) throws Exception { return new Pin(path, false, true); }
        static Pin readOnlyRecord(Path path) throws Exception { return new Pin(path, false, false); }

        private Pin(Path path, boolean directory) throws Exception {
            this(path, directory, !directory);
        }

        private Pin(Path path, boolean directory, boolean writable) throws Exception {
            this.path = path;
            this.directory = directory;
            identity = Os.lstat(path.toString());
            requireMatch(identity);
            int access = writable ? OsConstants.O_RDWR : OsConstants.O_RDONLY;
            descriptor = Os.open(path.toString(), access | OsConstants.O_NONBLOCK | OsConstants.O_NOFOLLOW | OsConstants.O_CLOEXEC, 0);
            try {
                check();
            } catch (Exception | Error failure) {
                try { close(); } catch (Exception closeFailure) { failure.addSuppressed(closeFailure); }
                throw failure;
            }
        }

        void requireAlias(Path supplied) throws Exception {
            if (!path.equals(supplied.toRealPath())) throw new IOException("Private draft path changed");
            requireMatch(Os.lstat(supplied.toString()));
            check();
        }

        void check() throws Exception {
            requireMatch(Os.lstat(path.toString()));
            requireMatch(Os.fstat(descriptor));
        }

        void requireRecord(byte[] expected, Fence held) throws Exception {
            held.check();
            check();
            if (identity.st_size != expected.length) throw new IOException("Private draft file size differs");
            verifyContents(this, Expected.record(expected), new byte[4096], held);
        }

        void requireImage(long size, String sha256, Fence held) throws Exception {
            held.check();
            check();
            if (identity.st_size != size) throw new IOException("Private draft image size differs");
            verifyContents(this, Expected.image(size, sha256), new byte[64 * 1024], held);
        }

        private void requireMatch(StructStat current) throws IOException {
            boolean sameFile = OsConstants.S_ISREG(current.st_mode) && current.st_nlink == 1
                && current.st_size == identity.st_size && current.st_mtime == identity.st_mtime && current.st_ctime == identity.st_ctime;
            if (identity.st_dev == 0 || identity.st_ino == 0 || current.st_dev != identity.st_dev || current.st_ino != identity.st_ino
                || !(directory ? OsConstants.S_ISDIR(current.st_mode) : sameFile))
                throw new IOException("Private draft path identity changed or is unsupported");
        }

        void sync(Fence held, BeforeSync beforeSync) throws Exception {
            held.check();
            check();
            beforeSync.check(path);
            held.check();
            check();
            Os.fsync(descriptor);
            held.check();
            check();
        }

        @Override public void close() throws IOException {
            try { Os.close(descriptor); }
            catch (ErrnoException | LinkageError unavailable) { throw new IOException("Cannot close private draft evidence", unavailable); }
        }
    }
}
