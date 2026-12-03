package cc.fishese.photometadataeditor;

import java.io.IOException;
import java.io.InputStream;

/** Internal preparation only; it neither commits a job nor edits a source. */
final class BackupPreparation {
    enum Inspection { NOTHING_FOUND, PLAN_ONLY, INCOMPLETE_COPY, COPY_MATCHES, NEEDS_REVIEW }
    private final BackupPlanStore plans;
    private final VerifiedBackupStore backups;
    BackupPreparation(BackupPlanStore plans, VerifiedBackupStore backups) {
        if (plans == null || backups == null) throw new IllegalArgumentException("Missing backup stores");
        this.plans = plans; this.backups = backups;
    }
    private static boolean matches(BackupPlanStore.Plan a, BackupPlanStore.Plan b) {
        return a.id.equals(b.id) && a.sourceUri.equals(b.sourceUri) && a.sourceName.equals(b.sourceName)
                && a.size == b.size && a.modified == b.modified && a.sha256.equals(b.sha256);
    }
    void prepare(BackupPlanStore.Plan expected, InputStream original) throws Exception {
        prepare(expected, original, DraftPreparationCheck.NONE);
    }
    void prepare(BackupPlanStore.Plan expected, InputStream original, DraftPreparationCheck held) throws Exception {
        if (expected == null || original == null) throw new IllegalArgumentException("Missing source expectation");
        held.check();
        plans.create(expected);
        if (!matches(expected, plans.read(expected.id))) throw new IOException("Saved source expectation differs");
        backups.create(expected.id, original, expected.size, expected.sha256, held);
        if (!matches(expected, plans.read(expected.id)) || !backups.verify(expected.id, expected.size, expected.sha256)) throw new IOException("Backup preparation could not be verified");
    }
    // Read-only inspection against an independently supplied expectation.
    // COPY_MATCHES never means that a job committed or a source is unchanged.
    Inspection inspect(BackupPlanStore.Plan expected) throws Exception {
        if (expected == null) throw new IllegalArgumentException("Missing source expectation");
        try {
            boolean hasPlan = plans.hasPlan(expected.id), hasData = backups.hasData(expected.id), hasRecord = backups.hasRecord(expected.id);
            if (!hasPlan) return hasData || hasRecord ? Inspection.NEEDS_REVIEW : Inspection.NOTHING_FOUND;
            if (!matches(expected, plans.read(expected.id))) return Inspection.NEEDS_REVIEW;
            if (!hasData && !hasRecord) return Inspection.PLAN_ONLY;
            if (hasData && !hasRecord) return Inspection.INCOMPLETE_COPY;
            if (!hasData) return Inspection.NEEDS_REVIEW;
            return backups.verify(expected.id, expected.size, expected.sha256) ? Inspection.COPY_MATCHES : Inspection.NEEDS_REVIEW;
        } catch (IOException inaccessible) { return Inspection.NEEDS_REVIEW; }
    }
}
