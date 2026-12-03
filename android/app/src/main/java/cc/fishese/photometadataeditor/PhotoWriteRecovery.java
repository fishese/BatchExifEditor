package cc.fishese.photometadataeditor;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.Locale;

/** Inspects and restores journaled edits. No UI or shared-storage adapter is connected. */
final class PhotoWriteRecovery {
    static final class Observation {
        final EditJournalStore.State state;
        final long size;
        final String sha256;
        Observation(EditJournalStore.State state, long size, String sha256) {
            this.state = state; this.size = size; this.sha256 = sha256;
        }
    }
    private final DraftReviewStore reviews;
    private final EditJournalStore journals;
    private final VerifiedBackupStore backups;
    PhotoWriteRecovery(DraftReviewStore reviews, EditJournalStore journals, VerifiedBackupStore backups) {
        if (reviews == null || journals == null || backups == null) throw new IllegalArgumentException("Missing recovery components");
        this.reviews = reviews; this.journals = journals; this.backups = backups;
    }
    private void checkIdentity(EditJournalStore.OperationGuard operation, PreparedDraftReview review,
                               MutablePhotoSource source) throws Exception {
        journals.requireNoTimestampEvidence(operation);
        if (!review.source.sourceUri.equals(source.uri()) || !review.source.sourceName.equals(source.name()))
            throw new IOException("Photo identity changed");
        journals.requireNoTimestampEvidence(operation);
    }
    private static String digest(InputStream input, long expectedSize) throws Exception {
        if (expectedSize < 0) throw new IOException("Photo size unavailable");
        MessageDigest digest = MessageDigest.getInstance("SHA-256"); long total = 0; byte[] buffer = new byte[64 * 1024];
        while (true) {
            if (Thread.currentThread().isInterrupted()) throw new InterruptedException("Recovery cancelled");
            int count = input.read(buffer); if (count < 0) break; if (count == 0) continue;
            if (total > expectedSize - count) throw new IOException("Photo changed during read");
            digest.update(buffer, 0, count); total += count;
        }
        if (total != expectedSize) throw new IOException("Photo changed during read");
        return hex(digest.digest());
    }
    private static String hex(byte[] bytes) {
        StringBuilder text = new StringBuilder(64);
        for (byte item : bytes) text.append(String.format(Locale.ROOT, "%02x", item & 255));
        return text.toString();
    }
    Observation inspect(String id, MutablePhotoSource source) throws Exception {
        if (source == null) throw new IllegalArgumentException("Missing photo source");
        try (EditJournalStore.OperationGuard operation = journals.acquireOperation()) {
            journals.requireNoTimestampEvidence(operation);
            try (EditJournalStore.Guard guard = journals.acquire(id)) {
                PreparedDraftReview review = reviews.readForCleanup(id);
                EditJournalStore.State state = journals.read(guard, review).last();
                if (state == null) throw new IOException("No write record");
                if (state != EditJournalStore.State.CLEANUP_STARTED && state != EditJournalStore.State.CLEANED && state != EditJournalStore.State.COMMITTED_CLEANUP_STARTED && state != EditJournalStore.State.COMMITTED_CLEANED && !review.matchesBackup())
                    throw new IOException("Backup requires review");
                checkIdentity(operation, review, source);
                if (state == EditJournalStore.State.PREPARED || state == EditJournalStore.State.ABORTED || state == EditJournalStore.State.RESTORED
                    || state == EditJournalStore.State.CLEANUP_STARTED || state == EditJournalStore.State.CLEANED
                    || state == EditJournalStore.State.COMMITTED_CLEANUP_STARTED || state == EditJournalStore.State.COMMITTED_CLEANED) {
                    try (OriginalBackupPreparer.Opened current = source.openOriginal()) {
                        journals.requireNoTimestampEvidence(operation);
                        if (current == null || current.stream() == null) throw new IOException("Photo unavailable");
                        long size = current.size(); String hash = digest(current.stream(), size);
                        checkIdentity(operation, review, source);
                        return new Observation(state, size, hash);
                    }
                } else {
                    // A partially written JPEG might no longer map to a MediaStore
                    // image. Inspect the selected document's non-truncating file
                    // descriptor directly, as restoration will do.
                    try (MutablePhotoSource.UpdateSession session = source.openForUpdate()) {
                        journals.requireNoTimestampEvidence(operation);
                        try (InputStream current = session.openRead()) {
                            long size = session.size(); String hash = digest(current, size);
                            checkIdentity(operation, review, source);
                            return new Observation(state, size, hash);
                        }
                    }
                }
            }
        }
    }
    /** Close a write that stopped before it was allowed to truncate the source. */
    void abortPrepared(String id, MutablePhotoSource source, Observation confirmed) throws Exception {
        if (source == null || confirmed == null || confirmed.state != EditJournalStore.State.PREPARED)
            throw new IllegalArgumentException("Confirmed prepared observation required");
        try (EditJournalStore.OperationGuard operation = journals.acquireOperation()) {
            journals.requireNoTimestampEvidence(operation);
            journals.syncForEffect(operation);
            try (EditJournalStore.Guard guard = journals.acquire(id)) {
                PreparedDraftReview review = reviews.readForRecovery(id);
                if (journals.read(guard, review).last() != EditJournalStore.State.PREPARED
                    || confirmed.size != review.source.size || !review.source.sha256.equals(confirmed.sha256))
                    throw new IOException("Prepared photo requires review");
                checkIdentity(operation, review, source);
                try (OriginalBackupPreparer.Opened current = source.openOriginal()) {
                    journals.requireNoTimestampEvidence(operation);
                    if (current == null || current.stream() == null || current.size() != confirmed.size
                        || !confirmed.sha256.equals(digest(current.stream(), confirmed.size)))
                        throw new IOException("Photo changed since recovery review");
                }
                checkIdentity(operation, review, source);
                if (!review.matchesBackup()) throw new IOException("Backup requires review");
                journals.append(operation, guard, review, EditJournalStore.State.ABORTED);
            }
        }
    }
    void restore(String id, MutablePhotoSource source, Observation confirmed) throws Exception {
        if (source == null || confirmed == null || confirmed.sha256 == null || !confirmed.sha256.matches("[a-f0-9]{64}"))
            throw new IllegalArgumentException("Confirmed photo observation required");
        try (EditJournalStore.OperationGuard operation = journals.acquireOperation()) {
            journals.requireNoTimestampEvidence(operation);
            journals.syncForEffect(operation);
            try (EditJournalStore.Guard guard = journals.acquire(id)) {
                PreparedDraftReview review = reviews.readForRecovery(id);
                EditJournalStore.State state = journals.read(guard, review).last();
                if (state != confirmed.state || !(state == EditJournalStore.State.WRITE_STARTED || state == EditJournalStore.State.OUTPUT_VERIFIED
                    || state == EditJournalStore.State.COMMITTED || state == EditJournalStore.State.RESTORE_STARTED))
                    throw new IOException("Recovery state changed");
                checkIdentity(operation, review, source);
                Path root = journals.requireDraftRoot(operation, guard, id);
                reviews.requireDirectory(root.resolve("reviews"));
                backups.requireDirectory(root.resolve("backups"));
                journals.syncPrivateDraftForEffect(operation, guard, review, PrivateDraftDurability.Mode.RESTORE);
                try (MutablePhotoSource.UpdateSession session = source.openForUpdate()) {
                    journals.requireNoTimestampEvidence(operation);
                    if (session.size() != confirmed.size) throw new IOException("Photo changed since recovery review");
                    try (InputStream current = session.openRead()) {
                        if (!confirmed.sha256.equals(digest(current, confirmed.size))) throw new IOException("Photo changed since recovery review");
                    }
                    checkIdentity(operation, review, source);
                    if (!review.matchesBackup()) throw new IOException("Backup requires review");
                    if (state != EditJournalStore.State.RESTORE_STARTED) journals.append(operation, guard, review, EditJournalStore.State.RESTORE_STARTED);
                    checkIdentity(operation, review, source);
                    if (confirmed.size != review.source.size || !confirmed.sha256.equals(review.source.sha256)) {
                        if (Thread.currentThread().isInterrupted()) throw new InterruptedException("Restore interrupted");
                        MessageDigest copied = MessageDigest.getInstance("SHA-256"); long total = 0;
                        try (InputStream in = backups.openData(id)) {
                            journals.requirePhotoOperation(operation, guard, id);
                            journals.requireNoTimestampEvidence(operation);
                            try (OutputStream out = session.openTruncated()) {
                                byte[] buffer = new byte[64 * 1024]; int count;
                                while (true) {
                                    if (Thread.currentThread().isInterrupted()) throw new InterruptedException("Restore interrupted");
                                    count = in.read(buffer); if (count < 0) break; if (count == 0) continue;
                                    if (total > review.source.size - count) throw new IOException("Backup length changed");
                                    out.write(buffer, 0, count); copied.update(buffer, 0, count); total += count;
                                }
                                if (total != review.source.size || !review.source.sha256.equals(hex(copied.digest()))) throw new IOException("Backup bytes changed");
                                out.flush();
                                journals.requireNoTimestampEvidence(operation);
                                session.sync();
                            }
                        }
                    }
                    // A previous restore may have stopped after the last byte but
                    // before its flush; sync even when no new copy was necessary.
                    journals.requireNoTimestampEvidence(operation);
                    session.sync();
                    journals.requireNoTimestampEvidence(operation);
                    if (session.size() != review.source.size) throw new IOException("Restored photo size differs");
                    try (InputStream restored = session.openRead()) {
                        if (!review.source.sha256.equals(digest(restored, review.source.size))) throw new IOException("Restored photo readback differs");
                    }
                }
                // The original read path can expose different bytes after the update closes.
                checkIdentity(operation, review, source);
                journals.requirePhotoOperation(operation, guard, id);
                try (OriginalBackupPreparer.Opened original = source.openOriginal()) {
                    journals.requirePhotoOperation(operation, guard, id);
                    journals.requireNoTimestampEvidence(operation);
                    InputStream input = original == null ? null : original.stream();
                    if (input == null || original.size() != review.source.size)
                        throw new IOException("Reopened restored photo unavailable or size differs");
                    if (!review.source.sha256.equals(digest(input, review.source.size)))
                        throw new IOException("Reopened restored photo readback differs");
                }
                checkIdentity(operation, review, source);
                journals.requirePhotoOperation(operation, guard, id);
                if (!review.matchesBackup()) throw new IOException("Backup changed");
                journals.append(operation, guard, review, EditJournalStore.State.RESTORED);
            }
        }
    }
}
