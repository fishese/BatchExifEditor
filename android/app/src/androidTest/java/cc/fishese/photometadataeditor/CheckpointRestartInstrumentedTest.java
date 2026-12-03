package cc.fishese.photometadataeditor;

import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import org.junit.Test;
import org.junit.runner.RunWith;
import static org.junit.Assert.*;
import static org.junit.Assume.assumeTrue;

/** Two test invocations surround an explicit emulator process stop. */
@RunWith(AndroidJUnit4.class)
public class CheckpointRestartInstrumentedTest {
    private static final byte[] JPEG = {(byte) 0xff, (byte) 0xd8, 1, 2, 3};
    private String id() {
        String id = InstrumentationRegistry.getArguments().getString("pmeRestartId");
        assumeTrue(id != null && id.matches("[a-f0-9]{32}")); return id;
    }
    private Path root(String id) { return InstrumentationRegistry.getInstrumentation().getTargetContext().getCacheDir().toPath().resolve("pme-checkpoint-" + id); }
    private BackupPlanStore.Plan plan(String id) throws Exception {
        StringBuilder hash = new StringBuilder(); for (byte b : MessageDigest.getInstance("SHA-256").digest(JPEG)) hash.append(String.format("%02x", b & 255));
        return new BackupPlanStore.Plan(id, "content://example/synthetic", "synthetic.jpg", JPEG.length, 42, hash.toString());
    }
    private BackupPreparation preparation(Path root) throws Exception { return new BackupPreparation(new BackupPlanStore(root), new VerifiedBackupStore(root)); }
    @Test public void prepare() throws Exception {
        String id = id(); Path root = root(id); Files.createDirectory(root);
        BackupPlanStore.Plan plan = plan(id); BackupPreparation preparation = preparation(root);
        BackupCheckpointStore checkpoints = new BackupCheckpointStore(root, preparation);
        OriginalBackupPreparer.Source source = new OriginalBackupPreparer.Source() {
            @Override public String uri() { return "content://example/synthetic"; }
            @Override public OriginalBackupPreparer.Hints hints() { return new OriginalBackupPreparer.Hints(JPEG.length, 42); }
            @Override public OriginalBackupPreparer.Opened openOriginal() {
                InputStream in = new ByteArrayInputStream(JPEG);
                return new OriginalBackupPreparer.Opened() {
                    @Override public long size() { return JPEG.length; }
                    @Override public InputStream stream() { return in; }
                    @Override public void close() throws IOException { in.close(); }
                };
            }
        };
        new BackupWorkflow(new OriginalBackupPreparer(preparation), checkpoints).prepare(plan, source);
        assertEquals(BackupCheckpointStore.Inspection.MATCHING_CHECKPOINT, checkpoints.inspect(plan));
    }
    @Test public void inspectAfterRestart() throws Exception {
        String id = id(); Path root = root(id);
        try {
            BackupPreparation preparation = preparation(root); BackupCheckpointStore checkpoints = new BackupCheckpointStore(root, preparation);
            assertEquals(BackupCheckpointStore.Inspection.MATCHING_CHECKPOINT, checkpoints.inspect(plan(id)));
            Files.write(root.resolve(id + ".data"), new byte[]{1});
            assertEquals(BackupCheckpointStore.Inspection.NEEDS_REVIEW, checkpoints.inspect(plan(id)));
        } finally {
            for (String suffix : new String[]{".plan", ".data", ".record", ".ready"}) Files.deleteIfExists(root.resolve(id + suffix));
            Files.delete(root);
        }
    }
    @Test public void crashDuringCopy() throws Exception { crashPreparation(false); }
    @Test public void crashAfterCopy() throws Exception { crashPreparation(true); }
    private void crashPreparation(boolean afterCopy) throws Exception {
        String id = id(); Path root = root(id); Files.createDirectory(root);
        BackupPreparation preparation = preparation(root); BackupCheckpointStore checkpoints = new BackupCheckpointStore(root, preparation);
        OriginalBackupPreparer.Source source = new OriginalBackupPreparer.Source() {
            int opens;
            @Override public String uri() { return "content://example/synthetic"; }
            @Override public OriginalBackupPreparer.Hints hints() { return new OriginalBackupPreparer.Hints(JPEG.length, 42); }
            @Override public OriginalBackupPreparer.Opened openOriginal() {
                opens++;
                if (afterCopy && opens == 2) android.os.Process.killProcess(android.os.Process.myPid());
                ByteArrayInputStream in = new ByteArrayInputStream(JPEG) {
                    int reads;
                    @Override public synchronized int read(byte[] bytes, int offset, int length) {
                        if (!afterCopy && reads++ > 0) android.os.Process.killProcess(android.os.Process.myPid());
                        return super.read(bytes, offset, Math.min(length, 2));
                    }
                };
                return new OriginalBackupPreparer.Opened() {
                    @Override public long size() { return JPEG.length; }
                    @Override public InputStream stream() { return in; }
                    @Override public void close() throws IOException { in.close(); }
                };
            }
        };
        new BackupWorkflow(new OriginalBackupPreparer(preparation), checkpoints).prepare(plan(id), source);
        fail("Expected process death");
    }
    @Test public void inspectInterrupted() throws Exception {
        String id = id(), phase = InstrumentationRegistry.getArguments().getString("pmeCrashPhase"); Path root = root(id);
        try {
            BackupPreparation preparation = preparation(root); BackupCheckpointStore checkpoints = new BackupCheckpointStore(root, preparation);
            BackupPreparation.Inspection expected = "copy".equals(phase) ? BackupPreparation.Inspection.INCOMPLETE_COPY : BackupPreparation.Inspection.COPY_MATCHES;
            assertEquals(expected, preparation.inspect(plan(id)));
            assertEquals(BackupCheckpointStore.Inspection.NO_CHECKPOINT, checkpoints.inspect(plan(id)));
            byte[] prior = Files.readAllBytes(root.resolve(id + ".data"));
            assertThrows(IOException.class, () -> new BackupPreparation(new BackupPlanStore(root), new VerifiedBackupStore(root)).prepare(plan(id), new ByteArrayInputStream(JPEG)));
            assertArrayEquals(prior, Files.readAllBytes(root.resolve(id + ".data")));
        } finally {
            for (String suffix : new String[]{".plan", ".data", ".record", ".ready"}) Files.deleteIfExists(root.resolve(id + suffix));
            Files.delete(root);
        }
    }
}
