package cc.fishese.photometadataeditor;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.nio.channels.ClosedByInterruptException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/** Historical journal observations. They do not prove the current shared photo is unchanged. */
final class BatchHistory {
    static final String ATTEMPT_UNAVAILABLE = "UNAVAILABLE";
    enum State { PENDING, NO_CHANGE, COMMITTED, COMMITTED_RESULT_MISSING, NEEDS_RECOVERY, RESTORED, ABORTED, CLEANUP_INTERRUPTED, CLEANED, EDITED_CLEANUP_INTERRUPTED, EDITED_BACKUP_REMOVED, NEEDS_REVIEW }
    static final class Item {
        final String id, name, mtimeStatus; final State state; final PreparedDraftReview review;
        Item(String id, String name, State state, PreparedDraftReview review) { this(id, name, state, review, null); }
        Item(String id, String name, State state, PreparedDraftReview review, String mtimeStatus) { this.id = id; this.name = name; this.state = state; this.review = review; this.mtimeStatus = mtimeStatus; }
    }
    static final class Batch {
        final String id; final List<Item> items; final BatchAttemptStore.Attempt attempt;
        final boolean attemptUnavailable;
        final LegacyTimestampQuarantine.Kind timestampEvidence;
        Batch(String id, List<Item> items, BatchAttemptStore.Attempt attempt) {
            this(id, items, attempt, false, LegacyTimestampQuarantine.Kind.CLEAR);
        }
        Batch(String id, List<Item> items, BatchAttemptStore.Attempt attempt, boolean attemptUnavailable,
              LegacyTimestampQuarantine.Kind timestampEvidence) {
            this.id = id; this.items = Collections.unmodifiableList(new ArrayList<>(items)); this.attempt = attempt;
            this.timestampEvidence = timestampEvidence;
            this.attemptUnavailable = attemptUnavailable;
        }
    }
    private final ConfirmedBatchPlanStore batches;
    private final DraftReviewStore reviews;
    private final EditJournalStore journals;
    private final BatchOutcomeStore outcomes;
    private final MtimeOutcomeStore mtime;
    BatchHistory(ConfirmedBatchPlanStore batches, DraftReviewStore reviews, EditJournalStore journals, BatchOutcomeStore outcomes) throws IOException {
        this(batches, reviews, journals, outcomes, null);
    }
    BatchHistory(ConfirmedBatchPlanStore batches, DraftReviewStore reviews, EditJournalStore journals, BatchOutcomeStore outcomes, MtimeOutcomeStore mtime) throws IOException {
        if (batches == null || reviews == null || journals == null || outcomes == null) throw new IllegalArgumentException("Missing batch history components");
        this.batches = batches; this.reviews = reviews; this.journals = journals; this.outcomes = outcomes; this.mtime = mtime;
    }
    List<String> ids() throws IOException { return batches.confirmedIds(); }
    Batch inspect(String id) throws Exception {
        if (Thread.currentThread().isInterrupted()) throw new InterruptedException("Batch history cancelled");
        return batches.withConfirmedOperation(id, (operation, plan) -> {
            List<Item> items = new ArrayList<>();
            for (ConfirmedBatchPlanStore.Entry entry : plan.entries) {
                if (Thread.currentThread().isInterrupted()) throw new InterruptedException("Batch history cancelled");
                try (EditJournalStore.Guard guard = journals.acquire(entry.reviewId)) {
                    String name = null; State state = State.NEEDS_REVIEW; PreparedDraftReview verifiedReview = null;
                    try {
                        PreparedDraftReview review = reviews.readForCleanup(entry.reviewId);
                        if (!entry.reviewToken.equals(SafePhotoWriter.confirmationToken(review))) throw new IOException("Review changed");
                        verifiedReview = review; name = review.source.sourceName;
                        EditJournalStore.State last = journals.read(guard, review).last();
                        boolean evidence = journals.hasEvidence(entry.reviewId);
                        BatchOutcomeStore.Status saved = outcomes.read(plan, entry);
                        if (journals.hasPartial(entry.reviewId)) state = State.NEEDS_REVIEW;
                        else if (last == EditJournalStore.State.RESTORED) state = State.RESTORED;
                        else if (last == EditJournalStore.State.ABORTED) state = State.ABORTED;
                        else if (last == EditJournalStore.State.CLEANUP_STARTED) state = State.CLEANUP_INTERRUPTED;
                        else if (last == EditJournalStore.State.CLEANED) state = State.CLEANED;
                        else if (last == EditJournalStore.State.COMMITTED_CLEANUP_STARTED) state = State.EDITED_CLEANUP_INTERRUPTED;
                        else if (last == EditJournalStore.State.COMMITTED_CLEANED) state = State.EDITED_BACKUP_REMOVED;
                        else if (last == EditJournalStore.State.COMMITTED && saved == BatchOutcomeStore.Status.COMMITTED) state = State.COMMITTED;
                        else if (last == EditJournalStore.State.COMMITTED && saved == null) state = State.COMMITTED_RESULT_MISSING;
                        else if (last == EditJournalStore.State.PREPARED || last == EditJournalStore.State.WRITE_STARTED
                                || last == EditJournalStore.State.OUTPUT_VERIFIED || last == EditJournalStore.State.RESTORE_STARTED) state = State.NEEDS_RECOVERY;
                        else if (last == null && !evidence && saved == BatchOutcomeStore.Status.NO_CHANGE && review.status == StagedDescriptionVerifier.Status.NO_CHANGE) state = State.NO_CHANGE;
                        else if (last == null && !evidence && saved == null) state = State.PENDING;
                    } catch (InterruptedException cancelled) { throw cancelled; }
                    catch (Exception invalid) { state = State.NEEDS_REVIEW; }
                    items.add(new Item(entry.reviewId, name, state, verifiedReview, mtime == null ? null : mtime.read(plan.id, entry.reviewId)));
                }
            }
            BatchAttemptStore.Attempt attempt = null;
            boolean attemptUnavailable = false;
            try { attempt = outcomes.readAttempt(plan); }
            catch (InterruptedIOException | ClosedByInterruptException interrupted) {
                InterruptedException cancelled = new InterruptedException("Batch history cancelled");
                cancelled.initCause(interrupted);
                throw cancelled;
            }
            catch (IOException | SecurityException unreadable) { attemptUnavailable = true; }
            if (Thread.currentThread().isInterrupted()) throw new InterruptedException("Batch history cancelled");
            LegacyTimestampQuarantine.Kind timestampEvidence = journals.observeTimestampEvidence(operation).kind;
            if (timestampEvidence != LegacyTimestampQuarantine.Kind.CLEAR) {
                List<Item> historical = new ArrayList<>();
                for (Item item : items) historical.add(new Item(item.id, item.name, State.NEEDS_REVIEW, item.review, item.mtimeStatus));
                items = historical;
            }
            return new Batch(plan.id, items, attempt, attemptUnavailable, timestampEvidence);
        });
    }
}
