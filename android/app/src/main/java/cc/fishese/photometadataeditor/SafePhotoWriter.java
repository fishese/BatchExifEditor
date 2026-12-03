package cc.fishese.photometadataeditor;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.Locale;

/** Journaled byte replacement. No UI or shared-storage adapter is connected. */
final class SafePhotoWriter {
    enum Result { NO_CHANGE, COMMITTED }
    private final Path stages;
    private final DraftReviewStore reviews;
    private final EditJournalStore journals;

    SafePhotoWriter(Path stages, DraftReviewStore reviews, EditJournalStore journals) {
        if (stages == null || reviews == null || journals == null) throw new IllegalArgumentException("Missing writer components");
        this.stages = stages; this.reviews = reviews; this.journals = journals;
    }
    static String confirmationToken(PreparedDraftReview review) throws Exception {
        StringBuilder text = new StringBuilder(64);
        for (byte item : DraftReviewStore.fingerprint(review)) text.append(String.format(Locale.ROOT, "%02x", item & 255));
        return text.toString();
    }
    private void checkSourceName(EditJournalStore.OperationGuard operation, PreparedDraftReview review, MutablePhotoSource source) throws Exception {
        journals.requireNoTimestampEvidence(operation);
        if (!review.source.sourceUri.equals(source.uri())) throw new IOException("Photo identity changed");
        journals.requireOperation(operation);
        if (!review.source.sourceName.equals(source.name())) throw new IOException("Photo identity changed");
        journals.requireNoTimestampEvidence(operation);
    }
    private void verifyReopenedOriginal(EditJournalStore.OperationGuard operation, EditJournalStore.Guard guard,
                                        PreparedDraftReview review, MutablePhotoSource source) throws Exception {
        checkSourceName(operation, review, source);
        journals.requirePhotoOperation(operation, guard, review.source.id);
        try (OriginalBackupPreparer.Opened original = source.openOriginal()) {
            journals.requirePhotoOperation(operation, guard, review.source.id);
            journals.requireNoTimestampEvidence(operation);
            InputStream input = original == null ? null : original.stream();
            if (input == null || original.size() != review.stagedSize)
                throw new IOException("Reopened photo unavailable or size differs");
            if (!review.stagedSha256.equals(OriginalStreamDigest.read(input, review.stagedSize)))
                throw new IOException("Reopened photo readback differs");
        }
        checkSourceName(operation, review, source);
        journals.requirePhotoOperation(operation, guard, review.source.id);
    }
    Result apply(String id, MutablePhotoSource source, String confirmedToken) throws Exception {
        try (EditJournalStore.OperationGuard operation = journals.acquireOperation()) {
            return applyWithinOperation(operation, id, source, confirmedToken);
        }
    }
    Result applyWithinOperation(EditJournalStore.OperationGuard operation, String id,
                                MutablePhotoSource source, String confirmedToken) throws Exception {
        journals.requireNoTimestampEvidence(operation);
        if (source == null || confirmedToken == null || !confirmedToken.matches("[a-f0-9]{64}"))
            throw new IllegalArgumentException("Confirmed review required");
        journals.syncForEffect(operation);
        try (EditJournalStore.Guard guard = journals.acquire(id)) {
            journals.requirePhotoOperation(operation, guard, id);
            PreparedDraftReview review = reviews.read(id);
            if (!confirmationToken(review).equals(confirmedToken)) throw new IOException("Confirmed review changed");
            if (journals.hasEvidence(id)) throw new IOException("An earlier write needs review");
            Path writeStages = stages;
            if (review.status != StagedDescriptionVerifier.Status.NO_CHANGE) {
                Path root = journals.requireDraftRoot(operation, guard, id);
                reviews.requireDirectory(root.resolve("reviews"));
                writeStages = root.resolve("stages");
                if (!Files.isDirectory(stages, LinkOption.NOFOLLOW_LINKS) || !stages.toRealPath().equals(writeStages))
                    throw new IOException("Stage store belongs to another private draft root");
                journals.syncPrivateDraftForEffect(operation, guard, review, PrivateDraftDurability.Mode.WRITE);
            }
            checkSourceName(operation, review, source);
            OriginalBackupPreparer.recheck(review.source, source, () -> journals.requireOperation(operation));
            if (!review.matchesPrivateCopies()) throw new IOException("Draft or backup changed");
            if (review.status == StagedDescriptionVerifier.Status.NO_CHANGE) {
                journals.requireNoTimestampEvidence(operation);
                return Result.NO_CHANGE;
            }
            journals.append(operation, guard, review, EditJournalStore.State.PREPARED);
            journals.requirePhotoOperation(operation, guard, id);
            journals.requireNoTimestampEvidence(operation);
            try (MutablePhotoSource.UpdateSession session = source.openForUpdate()) {
                checkSourceName(operation, review, source);
                if (session.size() != review.source.size) throw new IOException("Photo size changed");
                try (InputStream input = session.openRead()) {
                    if (!review.source.sha256.equals(OriginalStreamDigest.read(input, review.source.size))) throw new IOException("Photo bytes changed");
                }
                checkSourceName(operation, review, source);
                if (!review.matchesPrivateCopies()) throw new IOException("Draft or backup changed");
                journals.append(operation, guard, review, EditJournalStore.State.WRITE_STARTED);
                checkSourceName(operation, review, source);
                if (Thread.currentThread().isInterrupted()) throw new InterruptedException("Write interrupted");
                Path draft = writeStages.resolve(id + ".description.jpg");
                MessageDigest copied = MessageDigest.getInstance("SHA-256");
                long count = 0;
                try (InputStream in = Files.newInputStream(draft, LinkOption.NOFOLLOW_LINKS)) {
                    journals.requirePhotoOperation(operation, guard, id);
                    journals.requireNoTimestampEvidence(operation);
                    try (OutputStream out = session.openTruncated()) {
                        byte[] buffer = new byte[64 * 1024]; int n;
                        while (true) {
                            if (Thread.currentThread().isInterrupted()) throw new InterruptedException("Write interrupted");
                            n = in.read(buffer); if (n < 0) break; if (n == 0) continue;
                            if (count > review.stagedSize - n) throw new IOException("Draft length changed");
                            out.write(buffer, 0, n); copied.update(buffer, 0, n); count += n;
                        }
                        if (count != review.stagedSize || !hex(copied.digest()).equals(review.stagedSha256)) throw new IOException("Draft bytes changed");
                        out.flush();
                        journals.requireNoTimestampEvidence(operation);
                        session.sync();
                    }
                }
                journals.requireNoTimestampEvidence(operation);
                if (session.size() != review.stagedSize) throw new IOException("Written photo size differs");
                try (InputStream input = session.openRead()) {
                    if (!review.stagedSha256.equals(OriginalStreamDigest.read(input, review.stagedSize))) throw new IOException("Written photo readback differs");
                }
            }
            // A successful descriptor read can differ from what a fresh original read returns.
            verifyReopenedOriginal(operation, guard, review, source);
            if (!review.matchesPrivateCopies()) throw new IOException("Draft or backup changed");
            journals.append(operation, guard, review, EditJournalStore.State.OUTPUT_VERIFIED);
            journals.append(operation, guard, review, EditJournalStore.State.COMMITTED);
            return Result.COMMITTED;
        }
    }
    private static String hex(byte[] bytes) {
        StringBuilder text = new StringBuilder(64);
        for (byte item : bytes) text.append(String.format(Locale.ROOT, "%02x", item & 255));
        return text.toString();
    }
}
