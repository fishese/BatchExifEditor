package cc.fishese.photometadataeditor;

import java.io.IOException;

/** Read-only recovery review. Results never authorize source edits or restore. */
final class BackupRecoveryReview {
    enum Status { UNFINISHED, BACKUP_MATCHES_SAVED_PLAN, RESTORE_STAGE_MATCHES_SAVED_PLAN, NEEDS_REVIEW }
    static final class Result {
        final String id; final Status status; final BackupPlanStore.Plan savedPlan;
        private Result(String id, Status status, BackupPlanStore.Plan plan) { this.id = id; this.status = status; this.savedPlan = plan; }
    }
    private final BackupPlanStore plans;
    private final BackupPreparation preparation;
    private final BackupCheckpointStore checkpoints;
    private final BackupRestoreStaging restores;
    BackupRecoveryReview(BackupPlanStore plans, BackupPreparation preparation, BackupCheckpointStore checkpoints, BackupRestoreStaging restores) {
        if (plans == null || preparation == null || checkpoints == null || restores == null) throw new IllegalArgumentException("Missing recovery components");
        this.plans = plans; this.preparation = preparation; this.checkpoints = checkpoints; this.restores = restores;
    }
    Result inspect(BackupInventory.Entry entry) throws Exception {
        if (entry == null) throw new IllegalArgumentException("Missing inventory entry");
        if (entry.suspicious || !entry.plan) return new Result(entry.id, Status.NEEDS_REVIEW, null);
        BackupPlanStore.Plan plan;
        try { plan = plans.read(entry.id); }
        catch (IOException invalid) { return new Result(entry.id, Status.NEEDS_REVIEW, null); }
        BackupPreparation.Inspection backup = preparation.inspect(plan);
        BackupCheckpointStore.Inspection checkpoint = checkpoints.inspect(plan);
        BackupRestoreStaging.Inspection restore = restores.inspect(plan);
        if (backup == BackupPreparation.Inspection.NEEDS_REVIEW || checkpoint == BackupCheckpointStore.Inspection.NEEDS_REVIEW || restore == BackupRestoreStaging.Inspection.NEEDS_REVIEW) return new Result(entry.id, Status.NEEDS_REVIEW, plan);
        if (restore == BackupRestoreStaging.Inspection.COPY_MATCHES) return new Result(entry.id, Status.RESTORE_STAGE_MATCHES_SAVED_PLAN, plan);
        if (backup == BackupPreparation.Inspection.COPY_MATCHES && checkpoint == BackupCheckpointStore.Inspection.MATCHING_CHECKPOINT) return new Result(entry.id, Status.BACKUP_MATCHES_SAVED_PLAN, plan);
        return new Result(entry.id, Status.UNFINISHED, plan);
    }
}
