package cc.fishese.photometadataeditor;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** Internal execution groundwork. Not connected to a provider, bridge, or UI. */
final class ConfirmedBatchExecutor {
    /** Identity must identify the underlying file, even when it has more than one URI. */
    interface Resolver { Resolved resolve(BackupPlanStore.Plan plan) throws Exception; }
    interface Stop { boolean requested(); }
    interface Progress { void completed(EditJournalStore.OperationGuard operation, Item item); }
    static final class Resolved {
        final MutablePhotoSource source;
        final String physicalIdentity;
        Resolved(MutablePhotoSource source, String physicalIdentity) {
            this.source = source; this.physicalIdentity = physicalIdentity;
        }
    }
    enum Status { COMMITTED, ALREADY_COMMITTED, NO_CHANGE, NEEDS_REVIEW, NEEDS_RECOVERY }
    static final class Item {
        final String reviewId; final Status status; final BatchStopReason reason;
        Item(String reviewId, Status status) { this(reviewId, status, null); }
        Item(String reviewId, Status status, BatchStopReason reason) { this.reviewId = reviewId; this.status = status; this.reason = reason; }
    }
    static final class Result {
        final List<Item> items; final boolean cancelled;
        Result(List<Item> items, boolean cancelled) {
            this.items = Collections.unmodifiableList(new ArrayList<>(items)); this.cancelled = cancelled;
        }
    }
    static final class Reviewed {
        final PreparedDraftReview review; final boolean committed, completedNoChange, backupCleaned;
        Reviewed(PreparedDraftReview review, boolean committed, boolean completedNoChange) {
            this(review, committed, completedNoChange, false);
        }
        Reviewed(PreparedDraftReview review, boolean committed, boolean completedNoChange, boolean backupCleaned) {
            this.review = review; this.committed = committed; this.completedNoChange = completedNoChange; this.backupCleaned = backupCleaned;
        }
    }
    static final class Reopened {
        final ConfirmedBatchPlanStore.Plan plan; final List<Reviewed> items;
        Reopened(ConfirmedBatchPlanStore.Plan plan, List<Reviewed> items) {
            this.plan = plan; this.items = Collections.unmodifiableList(new ArrayList<>(items));
        }
    }
    /** Explicit provider-support failure; no provider message is sent to the UI. */
    static final class UnsupportedSource extends IOException {
        UnsupportedSource() { super("Unsupported photo provider"); }
    }
    /** A preflight stop is exposed only after its attempt record was saved. */
    static final class PreflightStopped extends IOException {
        final String reviewId; final BatchStopReason reason;
        PreflightStopped(String reviewId, BatchStopReason reason, Throwable cause) {
            super("Batch preflight stopped", cause); this.reviewId = reviewId; this.reason = reason;
        }
    }
    private static final class PreflightFailure extends IOException {
        final BatchStopReason reason;
        PreflightFailure(BatchStopReason reason, Throwable cause) { super("Batch preflight requires review", cause); this.reason = reason; }
    }
    private static final class Checked {
        final ConfirmedBatchPlanStore.Entry entry; final Resolved resolved; final Reviewed reviewed;
        Checked(ConfirmedBatchPlanStore.Entry entry, Resolved resolved, Reviewed reviewed) {
            this.entry = entry; this.resolved = resolved; this.reviewed = reviewed;
        }
    }
    private final ConfirmedBatchPlanStore batches;
    private final DraftReviewStore reviews;
    private final EditJournalStore journals;
    private final SafePhotoWriter writer;
    private final BatchOutcomeStore outcomes;
    private final CommittedHistoryStore committedHistory;
    ConfirmedBatchExecutor(ConfirmedBatchPlanStore batches, DraftReviewStore reviews,
                           EditJournalStore journals, SafePhotoWriter writer, BatchOutcomeStore outcomes, CommittedHistoryStore committedHistory) throws IOException {
        if (batches == null || reviews == null || journals == null || writer == null || outcomes == null || committedHistory == null)
            throw new IllegalArgumentException("Missing batch components");
        this.batches = batches; this.reviews = reviews; this.journals = journals; this.writer = writer; this.outcomes = outcomes; this.committedHistory = committedHistory;
    }
    private static void identity(PreparedDraftReview review, MutablePhotoSource source) throws Exception {
        if (!review.source.sourceUri.equals(source.uri()) || !review.source.sourceName.equals(source.name()))
            throw new IOException("Photo identity changed");
    }
    private static void verifyCommitted(PreparedDraftReview review, MutablePhotoSource source, DraftPreparationCheck held) throws Exception {
        held.check();
        identity(review, source);
        held.check();
        try (OriginalBackupPreparer.Opened opened = source.openOriginal()) {
            if (opened == null || opened.size() != review.stagedSize || opened.stream() == null
                || !review.stagedSha256.equals(OriginalStreamDigest.read(opened.stream(), review.stagedSize)))
                throw new IOException("Previously written photo changed");
        }
        held.check();
        identity(review, source);
        held.check();
    }
    // Returns null only when cancellation was requested before all photos were checked.
    private List<Checked> preflight(EditJournalStore.OperationGuard operation, ConfirmedBatchPlanStore.Plan plan, Resolver resolver, Stop stop, java.util.function.Consumer<String> checking) throws Exception {
        List<Checked> checked = new ArrayList<>(); Set<String> identities = new HashSet<>();
        for (ConfirmedBatchPlanStore.Entry entry : plan.entries) {
            if (Thread.currentThread().isInterrupted()) throw new InterruptedException("Batch preflight interrupted");
            if (stop.requested()) return null;
            if (checking != null) checking.accept(entry.reviewId);
            BatchStopReason stage = BatchStopReason.CHECK_FAILED;
            try {
                journals.requireOperation(operation);
                try (EditJournalStore.Guard guard = journals.acquire(entry.reviewId)) {
                    stage = BatchStopReason.DRAFT_UNVERIFIED;
                    PreparedDraftReview review = reviews.readForCleanup(entry.reviewId);
                    if (!entry.reviewToken.equals(SafePhotoWriter.confirmationToken(review))) throw new IOException("Confirmed draft changed");
                    stage = BatchStopReason.SOURCE_UNVERIFIED;
                    journals.requireNoTimestampEvidence(operation);
                    Resolved resolved = resolver.resolve(review.source);
                    journals.requireNoTimestampEvidence(operation);
                    if (resolved == null || resolved.source == null || resolved.physicalIdentity == null
                        || resolved.physicalIdentity.isEmpty() || resolved.physicalIdentity.length() > 4096)
                        throw new IOException("Reliable photo identity unavailable");
                    if (!identities.add(resolved.physicalIdentity)) {
                        stage = BatchStopReason.DUPLICATE_SOURCE;
                        throw new IOException("A photo appears more than once");
                    }
                    identity(review, resolved.source);
                    stage = BatchStopReason.WRITE_RECORD_REVIEW;
                    boolean evidence = journals.hasEvidence(entry.reviewId);
                    if (journals.hasPartial(entry.reviewId)) throw new IOException("Photo write record needs recovery");
                    EditJournalStore.State last = journals.read(guard, review).last();
                    boolean committedState = last == EditJournalStore.State.COMMITTED || last == EditJournalStore.State.COMMITTED_CLEANED;
                    if (last == EditJournalStore.State.COMMITTED) {
                        stage = BatchStopReason.DRAFT_UNVERIFIED;
                        if (!review.matchesBackup()) throw new IOException("Backup requires review");
                        stage = BatchStopReason.WRITE_RECORD_REVIEW;
                    } else if (last != EditJournalStore.State.COMMITTED_CLEANED) {
                        stage = BatchStopReason.DRAFT_UNVERIFIED;
                        if (!review.matchesPrivateCopies()) throw new IOException("Draft or backup requires review");
                        stage = BatchStopReason.WRITE_RECORD_REVIEW;
                    }
                    BatchOutcomeStore.Status saved = outcomes.read(plan, entry);
                    if (saved == BatchOutcomeStore.Status.COMMITTED && !committedState)
                        throw new IOException("Saved batch outcome differs from photo journal");
                    if (saved == BatchOutcomeStore.Status.NO_CHANGE && (evidence || review.status != StagedDescriptionVerifier.Status.NO_CHANGE))
                        throw new IOException("Saved batch outcome differs from photo review");
                    if (evidence && !committedState) throw new IOException("Photo write record needs recovery");
                    stage = BatchStopReason.SOURCE_UNVERIFIED;
                    DraftPreparationCheck held = () -> journals.requireOperation(operation);
                    held.check();
                    if (committedState) verifyCommitted(review, resolved.source, held);
                    else OriginalBackupPreparer.recheck(review.source, resolved.source, held);
                    journals.requireNoTimestampEvidence(operation);
                    checked.add(new Checked(entry, resolved, new Reviewed(review, committedState, saved == BatchOutcomeStore.Status.NO_CHANGE, last == EditJournalStore.State.COMMITTED_CLEANED)));
                }
            } catch (InterruptedException | LegacyTimestampQuarantine.Blocked stopped) {
                throw stopped;
            } catch (Exception failed) {
                try { journals.requireNoTimestampEvidence(operation); }
                catch (IOException lost) { lost.addSuppressed(failed); throw lost; }
                BatchStopReason reason = failed instanceof UnsupportedSource && stage == BatchStopReason.SOURCE_UNVERIFIED
                    ? BatchStopReason.UNSUPPORTED_SOURCE
                    : failed instanceof SecurityException && stage == BatchStopReason.SOURCE_UNVERIFIED
                    ? BatchStopReason.SOURCE_ACCESS_UNAVAILABLE : stage;
                throw new PreflightFailure(BatchStopReason.withStorageCause(failed, reason), failed);
            }
        }
        return checked;
    }
    Reopened reviewConfirmed(String batchId, Resolver resolver) throws Exception {
        if (resolver == null) throw new IllegalArgumentException("Missing batch resolver");
        return batches.withConfirmedOperation(batchId, (operation, plan) -> {
            journals.requireNoTimestampEvidence(operation);
            outcomes.readAttempt(plan); // A corrupt prior attempt cannot be used to reopen a retry.
            List<Checked> checked = preflight(operation, plan, resolver, () -> false, null);
            List<Reviewed> items = new ArrayList<>(); for (Checked item : checked) items.add(item.reviewed);
            return new Reopened(plan, items);
        });
    }
    Result execute(String batchId, Resolver resolver, Stop stop, Progress progress) throws Exception {
        if (resolver == null || stop == null) throw new IllegalArgumentException("Missing batch execution inputs");
        return batches.withDurableConfirmedOperation(batchId, (operation, plan) -> {
            DraftPreparationCheck held = () -> outcomes.requireOperation(journals, operation);
            journals.requireNoTimestampEvidence(operation);
            journals.syncForEffect(operation);
            BatchAttemptStore attempts = outcomes.attempts();
            long attempt = attempts.begin(plan, held);
            Result result; String[] checking = {null};
            try { result = executeConfirmed(operation, plan, resolver, stop, progress, attempts, attempt, checking, held); }
            catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); throw interrupted; }
            // An uncertain attempt write must be observed on explicit retry, without another transition now.
            catch (LegacyTimestampQuarantine.Blocked | BatchRecordDurability.Unverified stopped) { throw stopped; }
            catch (Exception failure) {
                if (checking[0] != null && failure instanceof PreflightFailure) {
                    BatchStopReason reason = ((PreflightFailure) failure).reason;
                    try {
                        journals.requireNoTimestampEvidence(operation);
                        attempts.finish(plan, attempt, BatchAttemptStore.State.NEEDS_REVIEW,
                            BatchAttemptStore.Phase.PREFLIGHT, checking[0], reason, held);
                        journals.requireNoTimestampEvidence(operation);
                    } catch (LegacyTimestampQuarantine.Blocked blocked) {
                        throw blocked;
                    } catch (Exception recordFailure) {
                        failure.addSuppressed(recordFailure);
                        throw failure;
                    }
                    throw new PreflightStopped(checking[0], reason, failure);
                }
                try { journals.requireNoTimestampEvidence(operation); attempts.finish(plan, attempt, BatchAttemptStore.State.NEEDS_REVIEW,
                    BatchAttemptStore.Phase.NONE, null, held); }
                catch (LegacyTimestampQuarantine.Blocked blocked) { throw blocked; }
                catch (Exception recordFailure) { failure.addSuppressed(recordFailure); }
                throw failure;
            }
            BatchAttemptStore.State state = result.cancelled ? BatchAttemptStore.State.CANCELLED : BatchAttemptStore.State.FINISHED;
            String failedId = null; BatchStopReason failedReason = null;
            for (Item item : result.items) {
                if (item.status == Status.NEEDS_RECOVERY) { state = BatchAttemptStore.State.NEEDS_RECOVERY; failedId = item.reviewId; failedReason = item.reason; }
                else if (item.status == Status.NEEDS_REVIEW && state != BatchAttemptStore.State.NEEDS_RECOVERY) { state = BatchAttemptStore.State.NEEDS_REVIEW; failedId = item.reviewId; failedReason = item.reason; }
            }
            journals.requireNoTimestampEvidence(operation);
            if (failedId == null) attempts.finish(plan, attempt, state, BatchAttemptStore.Phase.NONE, null, held);
            else attempts.finish(plan, attempt, state, BatchAttemptStore.Phase.PROCESSING, failedId, failedReason, held);
            journals.requireNoTimestampEvidence(operation);
            return result;
        });
    }
    private Result executeConfirmed(EditJournalStore.OperationGuard operation, ConfirmedBatchPlanStore.Plan plan,
                                    Resolver resolver, Stop stop, Progress progress, BatchAttemptStore attempts, long attempt, String[] checking,
                                    DraftPreparationCheck held) throws Exception {
            // Check the entire selection before writing any file. Each write rechecks its own inputs.
            List<Checked> checked = preflight(operation, plan, resolver, stop, id -> checking[0] = id);
            checking[0] = null;
            if (checked == null) return new Result(Collections.emptyList(), true);
            List<Item> completed = new ArrayList<>();
            for (Checked item : checked) {
                if (stop.requested()) return new Result(completed, true);
                if (Thread.currentThread().isInterrupted()) throw new InterruptedException("Batch interrupted");
                journals.requireNoTimestampEvidence(operation);
                attempts.markProcessing(plan, attempt, item.entry.reviewId, held);
                journals.requireNoTimestampEvidence(operation);
                if (stop.requested()) return new Result(completed, true);
                Status status;
                boolean verifiedPhotoResult = item.reviewed.committed;
                try {
                    if (item.reviewed.committed) status = Status.ALREADY_COMMITTED;
                    else {
                        SafePhotoWriter.Result result = writer.applyWithinOperation(operation,
                            item.entry.reviewId, item.resolved.source, item.entry.reviewToken);
                        status = result == SafePhotoWriter.Result.COMMITTED ? Status.COMMITTED : Status.NO_CHANGE;
                        verifiedPhotoResult = true;
                    }
                    journals.requireNoTimestampEvidence(operation);
                    if ((status == Status.COMMITTED || status == Status.ALREADY_COMMITTED) && !item.reviewed.backupCleaned)
                        committedHistory.record(operation, item.entry.reviewId);
                    journals.requireNoTimestampEvidence(operation);
                    outcomes.record(plan, item.entry,
                        status == Status.NO_CHANGE ? BatchOutcomeStore.Status.NO_CHANGE : BatchOutcomeStore.Status.COMMITTED, held);
                    journals.requireNoTimestampEvidence(operation);
                    if ((status == Status.COMMITTED || status == Status.ALREADY_COMMITTED) && !item.reviewed.backupCleaned) {
                        try (EditJournalStore.Guard guard = journals.acquire(item.entry.reviewId)) {
                            PrivateDraftInventory.discardStagedCopies(committedHistory.root(), item.entry.reviewId, operation, guard);
                        } catch (InterruptedException interrupted) {
                            Thread.currentThread().interrupt(); throw interrupted;
                        } catch (Exception ignored) { /* Staged draft cleanup is best-effort; committed edit and backup remain intact. */ }
                    }
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt(); throw interrupted;
                } catch (LegacyTimestampQuarantine.Blocked blocked) {
                    throw blocked;
                } catch (Exception failure) {
                    try { journals.requireOperation(operation); }
                    catch (IOException lost) { lost.addSuppressed(failure); throw lost; }
                    // A damaged or incomplete record also counts as requiring recovery.
                    try { status = journals.hasEvidence(item.entry.reviewId) ? Status.NEEDS_RECOVERY : Status.NEEDS_REVIEW; }
                    catch (Exception unavailable) { status = Status.NEEDS_RECOVERY; }
                    BatchStopReason reason = verifiedPhotoResult ? BatchStopReason.RESULT_RECORD_UNVERIFIED : BatchStopReason.PROCESSING_FAILED;
                    completed.add(new Item(item.entry.reviewId, status, BatchStopReason.withStorageCause(failure, reason)));
                    return new Result(completed, false);
                }
                Item outcome = new Item(item.entry.reviewId, status); completed.add(outcome);
                if (progress != null) { journals.requireOperation(operation); progress.completed(operation, outcome); }
            }
            return new Result(completed, false);
    }
}
