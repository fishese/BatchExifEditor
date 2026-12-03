package cc.fishese.photometadataeditor;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import static org.junit.Assert.*;

public class BackupRecoveryReviewTest {
    @Rule public TemporaryFolder temp = new TemporaryFolder();
    private static final String ID = "0123456789abcdef0123456789abcdef", OTHER = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa", URI = "content://example/photo";
    private static final byte[] JPEG = {(byte) 0xff, (byte) 0xd8, 1, 2, 3};
    private static class Source implements OriginalBackupPreparer.Source {
        @Override public String uri() { return URI; }
        @Override public OriginalBackupPreparer.Hints hints() { return new OriginalBackupPreparer.Hints(JPEG.length, 42); }
        @Override public OriginalBackupPreparer.Opened openOriginal() {
            InputStream in = new ByteArrayInputStream(JPEG);
            return new OriginalBackupPreparer.Opened() {
                @Override public long size() { return JPEG.length; }
                @Override public InputStream stream() { return in; }
                @Override public void close() throws IOException { in.close(); }
            };
        }
    }
    private static class Fixture {
        final Path plansDir, backupDir, checkpointDir, restoreDir; final BackupPlanStore plans; final BackupRestoreStaging restores;
        final BackupPlanStore.Plan plan; final BackupWorkflow workflow; final BackupRecoveryReview review;
        Fixture(Path root) throws Exception {
            plansDir = root.resolve("plans"); backupDir = root.resolve("backups"); checkpointDir = root.resolve("checkpoints"); restoreDir = root.resolve("restores");
            StringBuilder hash = new StringBuilder(); for (byte b : MessageDigest.getInstance("SHA-256").digest(JPEG)) hash.append(String.format("%02x", b & 255));
            plan = new BackupPlanStore.Plan(ID, URI, "photo.jpg", JPEG.length, 42, hash.toString());
            plans = new BackupPlanStore(plansDir); VerifiedBackupStore backups = BackupDirectoryForJvmTest.backups(backupDir);
            BackupPreparation preparation = new BackupPreparation(plans, backups); BackupCheckpointStore checkpoints = BackupDirectoryForJvmTest.checkpoints(checkpointDir, preparation);
            restores = new BackupRestoreStaging(restoreDir, backups, checkpoints); workflow = new BackupWorkflow(new OriginalBackupPreparer(preparation), checkpoints);
            review = new BackupRecoveryReview(plans, preparation, checkpoints, restores);
        }
        BackupInventory.Result inventory() throws Exception { return BackupInventory.scan(plansDir, backupDir, checkpointDir, restoreDir, 100); }
    }
    @Test public void reviewsMatchingAndDamagedCopiesWithoutClaimingACommittedJob() throws Exception {
        Fixture f = new Fixture(temp.getRoot().toPath()); f.workflow.prepare(f.plan, new Source());
        BackupInventory.Entry entry = f.inventory().entries.get(0);
        BackupRecoveryReview.Result first = f.review.inspect(entry);
        assertEquals(BackupRecoveryReview.Status.BACKUP_MATCHES_SAVED_PLAN, first.status); assertEquals(URI, first.savedPlan.sourceUri);
        f.restores.stage(f.plan);
        assertEquals(BackupRecoveryReview.Status.RESTORE_STAGE_MATCHES_SAVED_PLAN, f.review.inspect(f.inventory().entries.get(0)).status);
        Files.write(f.restoreDir.resolve(ID + ".restore"), new byte[]{9});
        assertEquals(BackupRecoveryReview.Status.NEEDS_REVIEW, f.review.inspect(f.inventory().entries.get(0)).status);
        assertArrayEquals(JPEG, Files.readAllBytes(f.backupDir.resolve(ID + ".data")));
    }
    @Test public void leavesIncompleteAndOrphanedFilesForReview() throws Exception {
        Fixture f = new Fixture(temp.getRoot().toPath()); f.plans.create(f.plan); Files.write(f.backupDir.resolve(OTHER + ".data"), new byte[]{3});
        BackupInventory.Result inventory = f.inventory(); assertEquals(2, inventory.entries.size());
        assertEquals(BackupRecoveryReview.Status.UNFINISHED, f.review.inspect(inventory.entries.get(0)).status);
        assertEquals(BackupRecoveryReview.Status.NEEDS_REVIEW, f.review.inspect(inventory.entries.get(1)).status);
        Files.write(f.plansDir.resolve(ID + ".plan"), new byte[]{1});
        assertEquals(BackupRecoveryReview.Status.NEEDS_REVIEW, f.review.inspect(f.inventory().entries.get(0)).status);
        assertArrayEquals(new byte[]{3}, Files.readAllBytes(f.backupDir.resolve(OTHER + ".data")));
    }
}
