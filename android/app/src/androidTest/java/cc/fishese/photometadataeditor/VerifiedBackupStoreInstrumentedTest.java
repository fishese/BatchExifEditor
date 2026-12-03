package cc.fishese.photometadataeditor;

import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import org.junit.Test;
import org.junit.runner.RunWith;
import static org.junit.Assert.*;

@RunWith(AndroidJUnit4.class)
public class VerifiedBackupStoreInstrumentedTest {
    @Test public void inventoriesUnfinishedPrivateFilesWithoutChangingThem() throws Exception {
        Path root = Files.createTempDirectory(InstrumentationRegistry.getInstrumentation().getTargetContext().getCacheDir().toPath(), "pme-inventory-test-");
        Path plans = root.resolve("plans"), backups = root.resolve("backups"), checkpoints = root.resolve("checkpoints"), restores = root.resolve("restores");
        String id = "0123456789abcdef0123456789abcdef";
        try {
            Files.createDirectory(plans); Files.createDirectory(backups); Files.createDirectory(checkpoints); Files.createDirectory(restores);
            Files.write(plans.resolve(id + ".plan"), new byte[]{1}); Files.write(backups.resolve(id + ".data"), new byte[]{2});
            BackupInventory.Result result = BackupInventory.scan(plans, backups, checkpoints, restores, 10);
            assertEquals(1, result.entries.size()); assertTrue(result.entries.get(0).plan); assertTrue(result.entries.get(0).data); assertFalse(result.entries.get(0).checkpoint);
            BackupPlanStore planStore = new BackupPlanStore(plans); VerifiedBackupStore backupStore = new VerifiedBackupStore(backups);
            BackupPreparation preparation = new BackupPreparation(planStore, backupStore); BackupCheckpointStore checkpointStore = new BackupCheckpointStore(checkpoints, preparation);
            BackupRecoveryReview review = new BackupRecoveryReview(planStore, preparation, checkpointStore, new BackupRestoreStaging(restores, backupStore, checkpointStore));
            assertEquals(BackupRecoveryReview.Status.NEEDS_REVIEW, review.inspect(result.entries.get(0)).status);
            assertArrayEquals(new byte[]{2}, Files.readAllBytes(backups.resolve(id + ".data")));
        } finally {
            Files.deleteIfExists(plans.resolve(id + ".plan")); Files.deleteIfExists(backups.resolve(id + ".data"));
            Files.deleteIfExists(plans); Files.deleteIfExists(backups); Files.deleteIfExists(checkpoints); Files.deleteIfExists(restores); Files.delete(root);
        }
    }
    @Test public void appPrivateCopyIsVerifiedAndCorruptionIsRejected() throws Exception {
        Path root = Files.createTempDirectory(InstrumentationRegistry.getInstrumentation().getTargetContext().getCacheDir().toPath(), "pme-backup-test-");
        String id = "0123456789abcdef0123456789abcdef", failedId = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa";
        byte[] source = {(byte) 0xff, (byte) 0xd8, 1, 2, 3};
        StringBuilder hex = new StringBuilder();
        for (byte b : MessageDigest.getInstance("SHA-256").digest(source)) hex.append(String.format("%02x", b & 0xff));
        try {
            VerifiedBackupStore store = new VerifiedBackupStore(root);
            BackupPlanStore plans = new BackupPlanStore(root);
            BackupPlanStore.Plan requested = new BackupPlanStore.Plan(id, "content://example/synthetic", "海龜.jpg", source.length, 42, hex.toString());
            OriginalBackupPreparer.Source synthetic = new OriginalBackupPreparer.Source() {
                @Override public String uri() { return "content://example/synthetic"; }
                @Override public OriginalBackupPreparer.Hints hints() { return new OriginalBackupPreparer.Hints(source.length, 42); }
                @Override public OriginalBackupPreparer.Opened openOriginal() {
                    ByteArrayInputStream in = new ByteArrayInputStream(source);
                    return new OriginalBackupPreparer.Opened() {
                        @Override public long size() { return source.length; }
                        @Override public java.io.InputStream stream() { return in; }
                        @Override public void close() throws java.io.IOException { in.close(); }
                    };
                }
            };
            BackupPreparation preparation = new BackupPreparation(plans, store);
            BackupCheckpointStore checkpoints = new BackupCheckpointStore(root, preparation);
            new BackupWorkflow(new OriginalBackupPreparer(preparation), checkpoints).prepare(requested, synthetic);
            assertEquals(BackupCheckpointStore.Inspection.MATCHING_CHECKPOINT, checkpoints.inspect(requested));
            BackupRestoreStaging restore = new BackupRestoreStaging(root, store, checkpoints);
            restore.stage(requested);
            assertEquals(BackupRestoreStaging.Inspection.COPY_MATCHES, restore.inspect(requested));
            BackupPreparation reopened = new BackupPreparation(new BackupPlanStore(root), new VerifiedBackupStore(root));
            assertEquals(BackupPreparation.Inspection.COPY_MATCHES, reopened.inspect(requested));
            BackupPlanStore.Plan plan = plans.read(id);
            assertEquals("海龜.jpg", plan.sourceName);
            assertEquals("content://example/synthetic", plan.sourceUri);
            assertTrue(store.verify(plan.id, plan.size, plan.sha256));
            byte[] changed = source.clone(); changed[0]++;
            assertThrows(java.io.IOException.class, () -> store.create(failedId, new ByteArrayInputStream(changed), source.length, hex.toString()));
            assertFalse(store.verify(failedId, source.length, hex.toString()));
            Files.write(root.resolve(id + ".data"), changed);
            assertFalse(store.verify(id, source.length, hex.toString()));
            assertEquals(BackupPreparation.Inspection.NEEDS_REVIEW, reopened.inspect(requested));
            assertEquals(BackupCheckpointStore.Inspection.NEEDS_REVIEW, checkpoints.inspect(requested));
            assertEquals(BackupRestoreStaging.Inspection.NEEDS_REVIEW, restore.inspect(requested));
        } finally {
            for (String name : new String[]{id + ".plan", id + ".data", id + ".record", id + ".ready", id + ".restore", failedId + ".data", failedId + ".record"}) Files.deleteIfExists(root.resolve(name));
            Files.delete(root);
        }
    }
}
