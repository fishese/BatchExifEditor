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

public class BackupWorkflowTest {
    @Rule public TemporaryFolder temp = new TemporaryFolder();
    private static final String ID = "0123456789abcdef0123456789abcdef", URI = "content://example/photo";
    private static final byte[] JPEG = {(byte) 0xff, (byte) 0xd8, 1, 2, 3};
    private BackupPlanStore.Plan plan() throws Exception {
        StringBuilder hash = new StringBuilder(); for (byte b : MessageDigest.getInstance("SHA-256").digest(JPEG)) hash.append(String.format("%02x", b & 255));
        return new BackupPlanStore.Plan(ID, URI, "photo.jpg", JPEG.length, 42, hash.toString());
    }
    private static class FakeSource implements OriginalBackupPreparer.Source {
        int opens; boolean changed;
        @Override public String uri() { return URI; }
        @Override public OriginalBackupPreparer.Hints hints() { return new OriginalBackupPreparer.Hints(JPEG.length, 42); }
        @Override public OriginalBackupPreparer.Opened openOriginal() {
            opens++; byte[] bytes = JPEG.clone(); if (changed && opens == 2) bytes[bytes.length - 1]++;
            InputStream in = new ByteArrayInputStream(bytes);
            return new OriginalBackupPreparer.Opened() {
                @Override public long size() { return bytes.length; }
                @Override public InputStream stream() { return in; }
                @Override public void close() throws IOException { in.close(); }
            };
        }
    }
    private static class Stores {
        final BackupPreparation preparation; final OriginalBackupPreparer originals; final BackupCheckpointStore checkpoints;
        Stores(Path root) throws Exception {
            preparation = new BackupPreparation(new BackupPlanStore(root.resolve("plans")), BackupDirectoryForJvmTest.backups(root.resolve("backups")));
            originals = new OriginalBackupPreparer(preparation); checkpoints = BackupDirectoryForJvmTest.checkpoints(root.resolve("checkpoints"), preparation);
        }
    }
    @Test public void checkpointBindsTheVerifiedCopyAndFullPlanWithoutOverwriting() throws Exception {
        Path root = temp.getRoot().toPath(); Stores stores = new Stores(root); BackupPlanStore.Plan plan = plan();
        OriginalBackupPreparer.Evidence evidence = stores.originals.prepare(plan, new FakeSource());
        assertEquals(BackupCheckpointStore.Inspection.NO_CHECKPOINT, stores.checkpoints.inspect(plan));
        stores.checkpoints.record(evidence);
        assertEquals(BackupCheckpointStore.Inspection.MATCHING_CHECKPOINT, new Stores(root).checkpoints.inspect(plan));
        Path checkpoint = root.resolve("checkpoints").resolve(ID + ".ready"); byte[] prior = Files.readAllBytes(checkpoint);
        assertThrows(IOException.class, () -> stores.checkpoints.record(evidence)); assertArrayEquals(prior, Files.readAllBytes(checkpoint));
        BackupPlanStore.Plan other = new BackupPlanStore.Plan(ID, "content://example/other", plan.sourceName, plan.size, plan.modified, plan.sha256);
        assertEquals(BackupCheckpointStore.Inspection.NEEDS_REVIEW, stores.checkpoints.inspect(other));
        Files.write(checkpoint, new byte[]{1, 2}); assertEquals(BackupCheckpointStore.Inspection.NEEDS_REVIEW, stores.checkpoints.inspect(plan));
    }
    @Test public void evidenceFromAnotherPreparationCannotCheckpointAMatchingCopy() throws Exception {
        Stores origin = new Stores(temp.newFolder("origin").toPath());
        Path destinationRoot = temp.newFolder("destination").toPath();
        Stores destination = new Stores(destinationRoot);
        BackupPlanStore.Plan plan = plan();
        OriginalBackupPreparer.Evidence evidence = origin.originals.prepare(plan, new FakeSource());
        destination.preparation.prepare(plan, new ByteArrayInputStream(JPEG));

        assertEquals(BackupPreparation.Inspection.COPY_MATCHES, origin.preparation.inspect(plan));
        assertEquals(BackupPreparation.Inspection.COPY_MATCHES, destination.preparation.inspect(plan));
        assertThrows(IOException.class, () -> destination.checkpoints.record(evidence));
        assertTrue(Files.notExists(destinationRoot.resolve("checkpoints").resolve(ID + ".ready")));
    }
    @Test public void changedSourceNeverCreatesCheckpoint() throws Exception {
        Stores stores = new Stores(temp.getRoot().toPath()); FakeSource source = new FakeSource(); source.changed = true; BackupPlanStore.Plan plan = plan();
        assertThrows(IOException.class, () -> new BackupWorkflow(stores.originals, stores.checkpoints).prepare(plan, source));
        assertEquals(BackupPreparation.Inspection.COPY_MATCHES, stores.preparation.inspect(plan));
        assertEquals(BackupCheckpointStore.Inspection.NO_CHECKPOINT, stores.checkpoints.inspect(plan));
    }
    @Test public void damagedBackupAndInterruptedCheckpointRequireReview() throws Exception {
        Path root = temp.getRoot().toPath(); Stores stores = new Stores(root); BackupPlanStore.Plan plan = plan();
        OriginalBackupPreparer.Evidence evidence = stores.originals.prepare(plan, new FakeSource());
        Path data = root.resolve("backups").resolve(ID + ".data"); byte[] original = Files.readAllBytes(data); Files.write(data, new byte[]{1});
        assertThrows(IOException.class, () -> stores.checkpoints.record(evidence));
        assertEquals(BackupCheckpointStore.Inspection.NEEDS_REVIEW, stores.checkpoints.inspect(plan));
        Files.write(data, original);
        try { Thread.currentThread().interrupt(); assertThrows(InterruptedException.class, () -> stores.checkpoints.record(evidence)); }
        finally { Thread.interrupted(); }
        assertEquals(BackupCheckpointStore.Inspection.NO_CHECKPOINT, stores.checkpoints.inspect(plan));
        Files.write(root.resolve("checkpoints").resolve(ID + ".ready"), new byte[]{1, 2});
        assertEquals(BackupCheckpointStore.Inspection.NEEDS_REVIEW, stores.checkpoints.inspect(plan));
        assertThrows(IOException.class, () -> stores.checkpoints.record(evidence));
    }
}
