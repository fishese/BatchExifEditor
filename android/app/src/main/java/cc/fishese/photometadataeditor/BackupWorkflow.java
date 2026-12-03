package cc.fishese.photometadataeditor;

/** Unconnected private-backup workflow; it never edits or restores a source. */
final class BackupWorkflow {
    private final OriginalBackupPreparer originals;
    private final BackupCheckpointStore checkpoints;
    BackupWorkflow(OriginalBackupPreparer originals, BackupCheckpointStore checkpoints) {
        if (originals == null || checkpoints == null) throw new IllegalArgumentException("Missing backup components");
        this.originals = originals; this.checkpoints = checkpoints;
    }
    void prepare(BackupPlanStore.Plan plan, OriginalBackupPreparer.Source source) throws Exception {
        prepare(plan, source, DraftPreparationCheck.NONE);
    }
    void prepare(BackupPlanStore.Plan plan, OriginalBackupPreparer.Source source,
                 DraftPreparationCheck held) throws Exception {
        OriginalBackupPreparer.Evidence evidence = originals.prepare(plan, source, held);
        checkpoints.record(evidence, held);
    }
}
