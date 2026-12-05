package cc.fishese.photometadataeditor;

import android.content.Context;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** Internal preparation and execution service; no bridge or screen exposes it yet. */
final class AndroidBatchWorkflow {
    static final class Preview {
        final ConfirmedBatchPlanStore.Plan plan;
        final List<PreparedDraftReview> reviews;
        Preview(ConfirmedBatchPlanStore.Plan plan, List<PreparedDraftReview> reviews) {
            this.plan = plan; this.reviews = Collections.unmodifiableList(new ArrayList<>(reviews));
        }
    }
    private final Context context;
    private final Path root;
    private final DraftReviewStore reviews;
    private final EditJournalStore journals;
    private final ConfirmedBatchPlanStore batches;
    private final ConfirmedBatchExecutor.Resolver resolver;
    private final ConfirmedBatchExecutor executor;
    private final BatchHistory history;
    private final CommittedHistoryStore committedHistory;
    private final PrivateDraftWorkflow drafts;
    AndroidBatchWorkflow(Context context, Path root) throws Exception {
        this(context, root, new AndroidBatchSourceResolver(context));
    }
    AndroidBatchWorkflow(Context context, Path root, ConfirmedBatchExecutor.Resolver resolver) throws Exception {
        if (context == null || root == null) throw new IllegalArgumentException("Missing batch storage");
        if (resolver == null) throw new IllegalArgumentException("Missing batch source resolver");
        this.context = context.getApplicationContext();
        this.root = root;
        BackupPlanStore plans = new BackupPlanStore(root.resolve("plans"));
        VerifiedBackupStore backups = new VerifiedBackupStore(root.resolve("backups"));
        BackupCheckpointStore checkpoints = new BackupCheckpointStore(root.resolve("checkpoints"), new BackupPreparation(plans, backups));
        reviews = new DraftReviewStore(root.resolve("reviews"), root.resolve("stages"), plans, checkpoints);
        journals = new EditJournalStore(root.resolve("journals"));
        batches = new ConfirmedBatchPlanStore(root.resolve("batches"), reviews, journals);
        this.resolver = resolver;
        BatchOutcomeStore outcomes = new BatchOutcomeStore(root.resolve("outcomes"));
        committedHistory = new CommittedHistoryStore(root, reviews, journals, backups);
        drafts = new PrivateDraftWorkflow(root, plans, backups, checkpoints, reviews, journals, committedHistory);
        executor = new ConfirmedBatchExecutor(batches, reviews, journals, new SafePhotoWriter(root.resolve("stages"), reviews, journals), outcomes, committedHistory);
        history = new BatchHistory(batches, reviews, journals, outcomes, new MtimeOutcomeStore(context));
    }
    Preview prepare(String batchId, List<String> ids) throws Exception {
        try (EditJournalStore.OperationGuard operation = journals.acquireOperation()) {
            ConfirmedBatchPlanStore.Plan plan = batches.createWithinOperation(operation, batchId, ids);
            List<PreparedDraftReview> checked = new ArrayList<>();
            Set<String> identities = new HashSet<>();
            for (ConfirmedBatchPlanStore.Entry entry : plan.entries) {
                if (Thread.currentThread().isInterrupted()) throw new InterruptedException("Batch review interrupted");
                journals.requireOperation(root, operation);
                try (EditJournalStore.Guard guard = journals.acquire(entry.reviewId)) {
                    DraftPreparationCheck held = () -> EditJournalStore.requirePhotoOperation(root, entry.reviewId, operation, guard);
                    held.check();
                    if (journals.hasEvidence(entry.reviewId)) throw new IOException("Photo write record needs review");
                    PreparedDraftReview review = reviews.read(entry.reviewId);
                    if (!entry.reviewToken.equals(SafePhotoWriter.confirmationToken(review))) throw new IOException("Draft changed during batch review");
                    held.check();
                    journals.requireNoTimestampEvidence(operation);
                    ConfirmedBatchExecutor.Resolved source = resolver.resolve(review.source);
                    journals.requireNoTimestampEvidence(operation);
                    held.check();
                    if (source == null || source.source == null || source.physicalIdentity == null
                        || source.physicalIdentity.isEmpty() || source.physicalIdentity.length() > 4096)
                        throw new IOException("Reliable photo identity unavailable");
                    if (!identities.add(source.physicalIdentity)) throw new IOException("A photo appears more than once");
                    String uri = source.source.uri();
                    held.check();
                    if (!review.source.sourceUri.equals(uri) || !review.source.sourceName.equals(source.source.name()))
                        throw new IOException("Photo identity changed");
                    OriginalBackupPreparer.recheck(review.source, source.source, held);
                    checked.add(review);
                }
            }
            journals.requireOperation(root, operation);
            return new Preview(plan, checked);
        }
    }
    GalleryRefresher.Result refreshCommitted(EditJournalStore.OperationGuard operation, String id) throws Exception {
        journals.requireOperation(root, operation);
        try (EditJournalStore.Guard guard = journals.acquire(id)) {
            EditJournalStore.requirePhotoOperation(root, id, operation, guard);
            PreparedDraftReview review = reviews.readForCleanup(id);
            EditJournalStore.State state = journals.read(guard, review).last();
            if (state != EditJournalStore.State.COMMITTED && state != EditJournalStore.State.COMMITTED_CLEANED) return GalleryRefresher.Result.UNAVAILABLE;
            return GalleryRefresher.refresh(root, operation, guard, context, review.source, review.stagedSha256, review.stagedSize);
        }
    }
    PhotoMtimeUpdater.Result updateCommittedMtime(EditJournalStore.OperationGuard operation, String id, boolean noChange) throws Exception {
        journals.requireOperation(root, operation);
        try (EditJournalStore.Guard guard = journals.acquire(id)) {
            EditJournalStore.requirePhotoOperation(root, id, operation, guard);
            PreparedDraftReview review = reviews.readForCleanup(id);
            if (noChange) {
                if (review.status != StagedDescriptionVerifier.Status.NO_CHANGE) return PhotoMtimeUpdater.Result.UNAVAILABLE;
                PhotoMtimeUpdater.Result updated = PhotoMtimeUpdater.update(
                    context, review.source.sourceUri, review.source.sourceName, review.source.size, review.source.sha256, review.time);
                if (updated == PhotoMtimeUpdater.Result.UPDATED) PhotoMtimeUpdater.scanPrimaryPath(context, review.source.sourceUri);
                return updated;
            }
            EditJournalStore.State state = journals.read(guard, review).last();
            if (state != EditJournalStore.State.COMMITTED && state != EditJournalStore.State.COMMITTED_CLEANED) {
                return PhotoMtimeUpdater.Result.UNAVAILABLE;
            }
            return PhotoMtimeUpdater.update(
                context, review.source.sourceUri, review.source.sourceName, review.stagedSize, review.stagedSha256, review.time);
        }
    }
    String expectedRenameDigest(EditJournalStore.OperationGuard operation, String id, String uri, String name) throws Exception {
        journals.requireOperation(root, operation);
        try (EditJournalStore.Guard guard = journals.acquire(id)) {
            EditJournalStore.requirePhotoOperation(root, id, operation, guard);
            PreparedDraftReview review = reviews.readForCleanup(id);
            if (!review.source.sourceUri.equals(uri) || !review.source.sourceName.equals(name))
                throw new IOException("Rename source differs from reviewed photo");
            EditJournalStore.State state = journals.read(guard, review).last();
            if (state == EditJournalStore.State.COMMITTED || state == EditJournalStore.State.COMMITTED_CLEANED)
                return review.stagedSha256;
            if (state == null && review.status == StagedDescriptionVerifier.Status.NO_CHANGE)
                return review.source.sha256;
            throw new IOException("Photo edit is not ready for renaming");
        }
    }
    boolean cleanupCommitted(EditJournalStore.OperationGuard operation, String id) throws Exception {
        journals.requireOperation(root, operation);
        try (EditJournalStore.Guard guard = journals.acquire(id)) {
            EditJournalStore.requirePhotoOperation(root, id, operation, guard);
            PreparedDraftReview review = reviews.readForCleanup(id);
            EditJournalStore.State state = journals.read(guard, review).last();
            if (state == EditJournalStore.State.COMMITTED_CLEANED) return true;
            if (state != EditJournalStore.State.COMMITTED) return false;
            ConfirmedBatchExecutor.Resolved resolved = resolver.resolve(review.source);
            if (resolved == null || resolved.source == null) throw new IOException("Edited photo source unavailable");
            PhotoWriteRecovery.Observation observed = new PhotoWriteRecovery.Observation(
                EditJournalStore.State.COMMITTED, review.stagedSize, review.stagedSha256);
            drafts.cleanupCommittedWithinOperation(operation, guard, id, resolved.source, observed);
            return true;
        }
    }
    GalleryRefresher.Result refreshRestored(String id) throws Exception {
        try (EditJournalStore.OperationGuard operation = journals.acquireOperation(); EditJournalStore.Guard guard = journals.acquire(id)) {
            EditJournalStore.requirePhotoOperation(root, id, operation, guard);
            PreparedDraftReview review = reviews.readForRecovery(id);
            if (journals.read(guard, review).last() != EditJournalStore.State.RESTORED) return GalleryRefresher.Result.UNAVAILABLE;
            return GalleryRefresher.refresh(root, operation, guard, context, review.source, review.source.sha256, review.source.size);
        }
    }
    GalleryRefresher.Result refreshRecordedPhoto(String id, String uri, EditJournalStore.State expected) throws Exception {
        if (uri == null || !(expected == EditJournalStore.State.COMMITTED || expected == EditJournalStore.State.RESTORED || expected == EditJournalStore.State.COMMITTED_CLEANED))
            throw new IllegalArgumentException("A checked write record is required");
        try (EditJournalStore.OperationGuard operation = journals.acquireOperation(); EditJournalStore.Guard guard = journals.acquire(id)) {
            EditJournalStore.requirePhotoOperation(root, id, operation, guard);
            PreparedDraftReview review = expected == EditJournalStore.State.COMMITTED_CLEANED ? reviews.readForCleanup(id) : reviews.readForRecovery(id);
            if (!review.source.sourceUri.equals(uri) || journals.read(guard, review).last() != expected)
                throw new IOException("Write record changed");
            boolean edited = expected != EditJournalStore.State.RESTORED;
            return GalleryRefresher.refresh(root, operation, guard, context, review.source,
                edited ? review.stagedSha256 : review.source.sha256, edited ? review.stagedSize : review.source.size);
        }
    }
    ConfirmedBatchExecutor.Reopened reopenConfirmed(String id) throws Exception { return executor.reviewConfirmed(id, resolver); }
    BatchHistory history() { return history; }
    CommittedHistoryStore committedHistory() { return committedHistory; }
    void confirm(String id, String reviewedToken) throws Exception { batches.confirmOrResume(id, reviewedToken); }
    ConfirmedBatchExecutor.Result execute(String id, ConfirmedBatchExecutor.Stop stop, ConfirmedBatchExecutor.Progress progress) throws Exception {
        return executor.execute(id, resolver, stop, progress);
    }
}
