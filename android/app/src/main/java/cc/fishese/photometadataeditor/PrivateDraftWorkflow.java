package cc.fishese.photometadataeditor;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;

/** Backs up an original and persists a review of a private draft only. */
final class PrivateDraftWorkflow {
    private static final long OVERHEAD = 2L * 1024 * 1024;
    private final BackupPlanStore plans;
    private final VerifiedBackupStore backupStore;
    private final BackupCheckpointStore checkpoints;
    private final BackupWorkflow backups;
    private final DescriptionStagePreparation stages;
    private final DraftReviewStore reviews;
    private final EditJournalStore journals;
    private final CommittedHistoryStore committedHistory;
    private final Path stageDirectory;
    private final Path root;

    PrivateDraftWorkflow(Path root) throws IOException {
        if (root == null) throw new IllegalArgumentException("Missing private storage");
        Files.createDirectories(root);
        if (!Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)) throw new IOException("Invalid private storage");
        this.root = root;
        plans = new BackupPlanStore(root.resolve("plans"));
        backupStore = new VerifiedBackupStore(root.resolve("backups"));
        BackupPreparation preparation = new BackupPreparation(plans, backupStore);
        checkpoints = new BackupCheckpointStore(root.resolve("checkpoints"), preparation);
        backups = new BackupWorkflow(new OriginalBackupPreparer(preparation), checkpoints);
        stageDirectory = root.resolve("stages");
        stages = new DescriptionStagePreparation(stageDirectory, backupStore, checkpoints);
        reviews = new DraftReviewStore(root.resolve("reviews"), stageDirectory, plans, checkpoints);
        journals = new EditJournalStore(root.resolve("journals"));
        committedHistory = new CommittedHistoryStore(root, reviews, journals, backupStore);
    }

    PrivateDraftWorkflow(Path root, BackupPlanStore plans, VerifiedBackupStore backupStore,
                         BackupCheckpointStore checkpoints, DraftReviewStore reviews,
                         EditJournalStore journals, CommittedHistoryStore committedHistory) throws IOException {
        if (root == null || plans == null || backupStore == null || checkpoints == null
            || reviews == null || journals == null || committedHistory == null)
            throw new IllegalArgumentException("Missing private storage");
        if (!Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)) throw new IOException("Invalid private storage");
        this.root = root;
        this.plans = plans;
        this.backupStore = backupStore;
        this.checkpoints = checkpoints;
        this.backups = new BackupWorkflow(new OriginalBackupPreparer(new BackupPreparation(plans, backupStore)), checkpoints);
        this.stageDirectory = root.resolve("stages");
        this.stages = new DescriptionStagePreparation(stageDirectory, backupStore, checkpoints);
        this.reviews = reviews;
        this.journals = journals;
        this.committedHistory = committedHistory;
    }

    private static void checkName(BackupPlanStore.Plan plan, OriginalBackupPreparer.Source source) throws Exception {
        if (!plan.sourceName.equals(source.name())) throw new IOException("Photo name changed or unavailable");
    }
    static long requiredBytes(long sourceSize) {
        if (sourceSize < 1 || sourceSize > (Long.MAX_VALUE - OVERHEAD) / 3) throw new IllegalArgumentException("Invalid photo size");
        return sourceSize * 3 + OVERHEAD;
    }
    PreparedDraftReview prepare(BackupPlanStore.Plan plan, OriginalBackupPreparer.Source source, CaptureTimePlan time,
                                GpsDraft gps, String description, String jobId, long availableBytes) throws Exception {
        return prepare(plan, source, time, gps, description, jobId, availableBytes, false);
    }
    PreparedDraftReview prepare(BackupPlanStore.Plan plan, OriginalBackupPreparer.Source source, CaptureTimePlan time,
                                GpsDraft gps, String description, String jobId, long availableBytes, boolean allowMissingExif) throws Exception {
        if (plan == null || source == null || time == null || jobId == null)
            throw new IllegalArgumentException("Missing draft input");
        if (availableBytes < requiredBytes(plan.size)) throw new IOException("Not enough private storage for backup and draft");
        try (EditJournalStore.OperationGuard operation = journals.acquireOperation();
             EditJournalStore.Guard photo = journals.acquire(plan.id)) {
            journals.requireNoTimestampEvidence(operation);
            requireNoWriteEvidence(photo.id);
            DraftPreparationCheck held = () -> journals.requirePhotoOperation(operation, photo, plan.id);
            held.check();
            checkName(plan, source);
            backups.prepare(plan, source, held);
            held.check();
            PreparedDraftReview review = PreparedDraftReview.prepare(stages, checkpoints, stageDirectory, plan, time, gps, description, jobId, held, allowMissingExif);
            verifySource(plan, source, held);
            reviews.create(review, held);
            return reopenWithinOperation(operation, photo, source);
        }
    }
    PreparedDraftReview reopen(String id, OriginalBackupPreparer.Source source) throws Exception {
        if (source == null) throw new IllegalArgumentException("Missing photo source");
        try (EditJournalStore.OperationGuard operation = journals.acquireOperation();
             EditJournalStore.Guard photo = journals.acquire(id)) {
            return reopenWithinOperation(operation, photo, source);
        }
    }
    private PreparedDraftReview reopenWithinOperation(EditJournalStore.OperationGuard operation, EditJournalStore.Guard photo,
                                                       OriginalBackupPreparer.Source source) throws Exception {
        journals.requireNoTimestampEvidence(operation);
        requireNoWriteEvidence(photo.id);
        PreparedDraftReview review = reviews.read(photo.id);
        verifySource(review.source, source, () -> journals.requireOperation(operation));
        if (!review.matchesPrivateCopies()) throw new IOException("Draft or backup changed");
        journals.requireOperation(operation);
        return review;
    }
    private void requireNoWriteEvidence(String id) throws IOException {
        if (journals.hasEvidence(id)) throw new IOException("A write or recovery journal needs review");
    }
    private static void verifySource(BackupPlanStore.Plan plan, OriginalBackupPreparer.Source source,
                                     DraftPreparationCheck held) throws Exception {
        held.check();
        checkName(plan, source);
        OriginalBackupPreparer.recheck(plan, source, held);
        held.check();
        checkName(plan, source);
        held.check();
    }
    java.util.List<PrivateDraftInventory.Entry> list() throws Exception {
        return PrivateDraftInventory.scan(root, plans);
    }
    private static void verifyOriginalForCleanup(BackupPlanStore.Plan plan, OriginalBackupPreparer.Source source,
                                                 DraftPreparationCheck held) throws Exception {
        held.check();
        if (source == null || !plan.sourceUri.equals(source.uri())) throw new IOException("Photo identity changed");
        held.check();
        checkName(plan, source);
        held.check();
        try (OriginalBackupPreparer.Opened original = source.openOriginal()) {
            if (original == null || original.stream() == null || original.size() != plan.size
                || !plan.sha256.equals(OriginalStreamDigest.read(original.stream(), plan.size)))
                throw new IOException("Original photo changed or is unavailable");
        }
        held.check();
        checkName(plan, source);
        held.check();
    }
    /** User-confirmed cleanup after restoration or an unstarted write. */
    void cleanupResolved(String id, OriginalBackupPreparer.Source source, PhotoWriteRecovery.Observation confirmed) throws Exception {
        if (confirmed == null || confirmed.sha256 == null || !confirmed.sha256.matches("[a-f0-9]{64}"))
            throw new IllegalArgumentException("Confirmed photo observation required");
        try (EditJournalStore.OperationGuard operation = journals.acquireOperation(); EditJournalStore.Guard guard = journals.acquire(id)) {
            DraftPreparationCheck held = () -> EditJournalStore.requirePhotoOperation(root, id, operation, guard);
            held.check();
            journals.requireNoTimestampEvidence(operation);
            journals.syncForEffect(operation);
            PreparedDraftReview review = reviews.readForCleanup(id);
            EditJournalStore.State state = journals.read(guard, review).last();
            if (state != confirmed.state || !(state == EditJournalStore.State.RESTORED || state == EditJournalStore.State.ABORTED
                || state == EditJournalStore.State.CLEANUP_STARTED)) throw new IOException("Cleanup state changed");
            if (confirmed.size != review.source.size || !review.source.sha256.equals(confirmed.sha256))
                throw new IOException("Original photo differs from the backup");
            if (state != EditJournalStore.State.CLEANUP_STARTED && !review.matchesBackup()) throw new IOException("Backup requires review");
            verifyOriginalForCleanup(review.source, source, held);
            held.check();
            if (state != EditJournalStore.State.CLEANUP_STARTED) journals.append(operation, guard, review, EditJournalStore.State.CLEANUP_STARTED);
            verifyOriginalForCleanup(review.source, source, held);
            PrivateDraftInventory.discardResolvedCopies(root, id, operation, guard);
            held.check();
            journals.append(operation, guard, review, EditJournalStore.State.CLEANED);
        }
    }
    private static void verifyEditedForCleanup(PreparedDraftReview review, OriginalBackupPreparer.Source source,
                                               DraftPreparationCheck held) throws Exception {
        held.check();
        if (source == null || !review.source.sourceUri.equals(source.uri())) throw new IOException("Photo identity changed");
        held.check();
        checkName(review.source, source);
        held.check();
        try (OriginalBackupPreparer.Opened edited = source.openOriginal()) {
            if (edited == null || edited.stream() == null || edited.size() != review.stagedSize
                || !review.stagedSha256.equals(OriginalStreamDigest.read(edited.stream(), review.stagedSize)))
                throw new IOException("Edited photo changed or is unavailable");
        }
        held.check();
        checkName(review.source, source);
        held.check();
    }
    /** Remove a committed edit's backup only after explicit confirmation and output rechecks. */
    void cleanupCommitted(String id, OriginalBackupPreparer.Source source, PhotoWriteRecovery.Observation confirmed) throws Exception {
        if (confirmed == null || confirmed.sha256 == null || !confirmed.sha256.matches("[a-f0-9]{64}"))
            throw new IllegalArgumentException("Confirmed photo observation required");
        try (EditJournalStore.OperationGuard operation = journals.acquireOperation(); EditJournalStore.Guard guard = journals.acquire(id)) {
            cleanupCommittedWithinOperation(operation, guard, id, source, confirmed);
        }
    }
    void cleanupCommittedWithinOperation(EditJournalStore.OperationGuard operation, EditJournalStore.Guard guard,
                                         String id, OriginalBackupPreparer.Source source, PhotoWriteRecovery.Observation confirmed) throws Exception {
        DraftPreparationCheck held = () -> EditJournalStore.requirePhotoOperation(root, id, operation, guard);
        held.check();
        journals.requireNoTimestampEvidence(operation);
        journals.syncForEffect(operation);
        PreparedDraftReview review = reviews.readForCleanup(id);
        EditJournalStore.State state = journals.read(guard, review).last();
        if (state != confirmed.state || !(state == EditJournalStore.State.COMMITTED || state == EditJournalStore.State.COMMITTED_CLEANUP_STARTED))
            throw new IOException("Cleanup state changed");
        if (confirmed.size != review.stagedSize || !review.stagedSha256.equals(confirmed.sha256))
            throw new IOException("Edited photo differs from the verified result");
        if (state == EditJournalStore.State.COMMITTED && !review.matchesBackup()) throw new IOException("Backup requires review");
        verifyEditedForCleanup(review, source, held);
        if (state == EditJournalStore.State.COMMITTED) {
            held.check();
            committedHistory.record(operation, guard, review);
            held.check();
            journals.append(operation, guard, review, EditJournalStore.State.COMMITTED_CLEANUP_STARTED);
        } else {
            committedHistory.requireIndexForCleanupResume(operation, guard, review);
        }
        verifyEditedForCleanup(review, source, held);
        PrivateDraftInventory.discardResolvedCopies(root, id, operation, guard);
        held.check();
        journals.append(operation, guard, review, EditJournalStore.State.COMMITTED_CLEANED);
    }
    void discard(String id, OriginalBackupPreparer.Source source) throws Exception {
        if (id == null || !id.matches("[a-f0-9]{32}")) throw new IllegalArgumentException("Invalid draft ID");
        try (EditJournalStore.OperationGuard operation = journals.acquireOperation(); EditJournalStore.Guard guard = journals.acquire(id)) {
            DraftPreparationCheck held = () -> EditJournalStore.requirePhotoOperation(root, id, operation, guard);
            held.check();
            journals.requireNoTimestampEvidence(operation);
            journals.syncForEffect(operation);
            if (journals.hasEvidence(id)) throw new IOException("A write or recovery journal needs review before cleanup");
            boolean originalCopy = backupStore.hasData(id) || Files.exists(stageDirectory.resolve(id + ".reference.jpg"), LinkOption.NOFOLLOW_LINKS);
            if (originalCopy) {
                BackupPlanStore.Plan plan = plans.read(id);
                if (source == null) throw new IOException("Original photo access is needed before removing its backup");
                held.check();
                checkName(plan, source);
                OriginalBackupPreparer.recheck(plan, source, held);
                held.check();
                checkName(plan, source);
            }
            PrivateDraftInventory.discard(root, id, operation, guard);
        }
    }
    /**
     * Explicitly confirmed cleanup for orphaned incomplete preparations only.
     * Refuses if a completed review (.review) or any write/recovery journal exists.
     */
    void discardIncomplete(String id) throws Exception {
        if (id == null || !id.matches("[a-f0-9]{32}")) throw new IllegalArgumentException("Invalid draft ID");
        try (EditJournalStore.OperationGuard operation = journals.acquireOperation(); EditJournalStore.Guard guard = journals.acquire(id)) {
            DraftPreparationCheck held = () -> EditJournalStore.requirePhotoOperation(root, id, operation, guard);
            held.check();
            journals.requireNoTimestampEvidence(operation);
            journals.syncForEffect(operation);
            if (journals.hasEvidence(id)) throw new IOException("A write or recovery journal needs review before cleanup");
            if (Files.exists(root.resolve("reviews").resolve(id + ".review"), LinkOption.NOFOLLOW_LINKS)) {
                throw new IOException("Completed draft review cannot be force-discarded as incomplete");
            }
            PrivateDraftInventory.discard(root, id, operation, guard);
        }
    }
}
