package cc.fishese.photometadataeditor;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import static org.junit.Assert.*;

public class BackupPreparationTest {
    @Rule public TemporaryFolder temp = new TemporaryFolder();
    private static final String ID = "0123456789abcdef0123456789abcdef";
    private static final byte[] SOURCE = "synthetic photo".getBytes(StandardCharsets.UTF_8);
    private static String sha(byte[] bytes) throws Exception {
        StringBuilder out = new StringBuilder();
        for (byte b : MessageDigest.getInstance("SHA-256").digest(bytes)) out.append(String.format("%02x", b & 0xff));
        return out.toString();
    }
    private BackupPlanStore.Plan plan() throws Exception { return new BackupPlanStore.Plan(ID, "content://example/source", "photo.jpg", SOURCE.length, 42, sha(SOURCE)); }
    @Test public void bindsPrivateBackupToTheSavedSourceExpectation() throws Exception {
        Path root = temp.getRoot().toPath(); BackupPlanStore plans = new BackupPlanStore(root.resolve("plans")); VerifiedBackupStore backups = BackupDirectoryForJvmTest.backups(root.resolve("backups"));
        BackupPlanStore.Plan plan = plan(); new BackupPreparation(plans, backups).prepare(plan, new ByteArrayInputStream(SOURCE));
        BackupPlanStore.Plan saved = plans.read(ID);
        assertEquals(plan.sourceUri, saved.sourceUri); assertEquals(plan.modified, saved.modified);
        assertTrue(backups.verify(saved.id, saved.size, saved.sha256));
        assertThrows(IOException.class, () -> new BackupPreparation(plans, backups).prepare(plan, new ByteArrayInputStream(SOURCE)));
    }
    @Test public void changedSourceLeavesEvidenceButNoVerifiedBackup() throws Exception {
        Path root = temp.getRoot().toPath(); BackupPlanStore plans = new BackupPlanStore(root.resolve("plans")); VerifiedBackupStore backups = BackupDirectoryForJvmTest.backups(root.resolve("backups"));
        BackupPlanStore.Plan plan = plan(); byte[] changed = SOURCE.clone(); changed[0]++;
        assertThrows(IOException.class, () -> new BackupPreparation(plans, backups).prepare(plan, new ByteArrayInputStream(changed)));
        assertEquals(plan.sourceUri, plans.read(ID).sourceUri); assertFalse(backups.verify(ID, plan.size, plan.sha256));
        assertTrue(Files.exists(root.resolve("backups").resolve(ID + ".data")));
        assertThrows(IOException.class, () -> new BackupPreparation(plans, backups).prepare(plan, new ByteArrayInputStream(SOURCE)));
    }
    @Test public void alteredSavedExpectationCannotProduceSuccessfulPreparation() throws Exception {
        Path root = temp.getRoot().toPath(); BackupPlanStore plans = new BackupPlanStore(root.resolve("plans")); VerifiedBackupStore backups = BackupDirectoryForJvmTest.backups(root.resolve("backups"));
        BackupPlanStore.Plan plan = plan(); Path planPath = root.resolve("plans").resolve(ID + ".plan");
        ByteArrayInputStream source = new ByteArrayInputStream(SOURCE) {
            private boolean altered;
            @Override public synchronized int read(byte[] b, int off, int len) {
                if (!altered) { try { Files.write(planPath, new byte[]{1, 2, 3}); } catch (IOException e) { throw new RuntimeException(e); } altered = true; }
                return super.read(b, off, len);
            }
        };
        assertThrows(IOException.class, () -> new BackupPreparation(plans, backups).prepare(plan, source));
        assertThrows(IOException.class, () -> plans.read(ID));
        assertTrue(backups.verify(ID, plan.size, plan.sha256)); // Bytes alone do not commit a job.
    }
    @Test public void inspectionDistinguishesMissingPartialAndConflictingFilesWithoutChangingThem() throws Exception {
        Path root = temp.getRoot().toPath(); BackupPlanStore plans = new BackupPlanStore(root.resolve("plans")); VerifiedBackupStore backups = BackupDirectoryForJvmTest.backups(root.resolve("backups"));
        BackupPlanStore.Plan plan = plan(); BackupPreparation preparation = new BackupPreparation(plans, backups);
        assertEquals(BackupPreparation.Inspection.NOTHING_FOUND, preparation.inspect(plan));
        Path data = root.resolve("backups").resolve(ID + ".data"), record = root.resolve("backups").resolve(ID + ".record");
        Files.write(data, SOURCE); assertEquals(BackupPreparation.Inspection.NEEDS_REVIEW, preparation.inspect(plan));
        Files.delete(data); plans.create(plan); assertEquals(BackupPreparation.Inspection.PLAN_ONLY, preparation.inspect(plan));
        Files.write(data, SOURCE); assertEquals(BackupPreparation.Inspection.INCOMPLETE_COPY, preparation.inspect(plan));
        Files.write(record, new byte[]{1, 2, 3}); assertEquals(BackupPreparation.Inspection.NEEDS_REVIEW, preparation.inspect(plan));
        assertArrayEquals(SOURCE, Files.readAllBytes(data)); assertArrayEquals(new byte[]{1, 2, 3}, Files.readAllBytes(record));
        Files.delete(data); assertEquals(BackupPreparation.Inspection.NEEDS_REVIEW, preparation.inspect(plan));
    }
    @Test public void inspectionAfterReopeningRequiresMatchingSourceExpectationAndBytes() throws Exception {
        Path root = temp.getRoot().toPath(); BackupPlanStore.Plan plan = plan();
        new BackupPreparation(new BackupPlanStore(root.resolve("plans")), BackupDirectoryForJvmTest.backups(root.resolve("backups"))).prepare(plan, new ByteArrayInputStream(SOURCE));
        BackupPreparation reopened = new BackupPreparation(new BackupPlanStore(root.resolve("plans")), BackupDirectoryForJvmTest.backups(root.resolve("backups")));
        assertEquals(BackupPreparation.Inspection.COPY_MATCHES, reopened.inspect(plan));
        BackupPlanStore.Plan other = new BackupPlanStore.Plan(ID, "content://example/other", "photo.jpg", plan.size, plan.modified, plan.sha256);
        assertEquals(BackupPreparation.Inspection.NEEDS_REVIEW, reopened.inspect(other));
        Files.write(root.resolve("backups").resolve(ID + ".data"), new byte[]{1});
        assertEquals(BackupPreparation.Inspection.NEEDS_REVIEW, reopened.inspect(plan));
    }
}
