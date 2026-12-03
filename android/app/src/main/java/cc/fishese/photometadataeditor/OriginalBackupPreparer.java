package cc.fishese.photometadataeditor;

import java.io.IOException;
import java.io.InputStream;

/** Unconnected preparation step. A successful return is not a committed job. */
final class OriginalBackupPreparer {
    static final class Evidence {
        final BackupPlanStore.Plan plan;
        private final BackupPreparation preparation;

        private Evidence(BackupPlanStore.Plan plan, BackupPreparation preparation) {
            this.plan = plan;
            this.preparation = preparation;
        }

        boolean wasProducedBy(BackupPreparation preparation) {
            return this.preparation == preparation;
        }
    }
    interface Source {
        String uri();
        default String name() throws Exception { return null; }
        Hints hints() throws Exception;
        Opened openOriginal() throws Exception;
    }
    static final class Hints {
        final long size, modified;
        Hints(long size, long modified) { this.size = size; this.modified = modified; }
    }
    interface Opened extends AutoCloseable {
        long size();
        InputStream stream();
        @Override void close() throws IOException;
    }
    private final BackupPreparation preparation;
    OriginalBackupPreparer(BackupPreparation preparation) {
        if (preparation == null) throw new IllegalArgumentException("Missing preparation");
        this.preparation = preparation;
    }
    private static void checkHints(BackupPlanStore.Plan plan, Source source) throws Exception {
        if (Thread.currentThread().isInterrupted()) throw new InterruptedException("Backup cancelled");
        Hints hints = source.hints();
        if (hints == null || hints.size != plan.size || hints.modified != plan.modified) throw new IOException("Source details changed or unavailable");
    }
    Evidence prepare(BackupPlanStore.Plan plan, Source source) throws Exception {
        return prepare(plan, source, DraftPreparationCheck.NONE);
    }
    Evidence prepare(BackupPlanStore.Plan plan, Source source, DraftPreparationCheck held) throws Exception {
        held.check();
        if (plan == null || source == null || !plan.sourceUri.equals(source.uri())) throw new IllegalArgumentException("Source does not match plan");
        held.check();
        checkHints(plan, source);
        held.check();
        try (Opened original = source.openOriginal()) {
            held.check();
            if (original == null || original.size() != plan.size || original.stream() == null) throw new IOException("Original bytes unavailable or size changed");
            preparation.prepare(plan, original.stream(), held);
        }
        recheck(plan, source, held);
        return new Evidence(plan, preparation);
    }
    static void recheck(BackupPlanStore.Plan plan, Source source) throws Exception {
        recheck(plan, source, DraftPreparationCheck.NONE);
    }
    static void recheck(BackupPlanStore.Plan plan, Source source, DraftPreparationCheck held) throws Exception {
        held.check();
        if (plan == null || source == null || !plan.sourceUri.equals(source.uri())) throw new IllegalArgumentException("Source does not match plan");
        held.check();
        checkHints(plan, source);
        held.check();
        try (Opened original = source.openOriginal()) {
            held.check();
            if (original == null || original.size() != plan.size || original.stream() == null) throw new IOException("Original bytes unavailable or size changed");
            if (!OriginalStreamDigest.read(original.stream(), plan.size).equals(plan.sha256)) throw new IOException("Source bytes changed during preparation");
        }
        held.check();
        checkHints(plan, source);
        held.check();
    }
}
