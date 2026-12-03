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

public class BackupRestoreStagingTest {
    @Rule public TemporaryFolder temp = new TemporaryFolder();
    private static final String ID = "0123456789abcdef0123456789abcdef", URI = "content://example/photo";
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
        final Path root; final BackupPlanStore.Plan plan; final BackupRestoreStaging restores;
        Fixture(Path root) throws Exception {
            this.root = root; StringBuilder hash = new StringBuilder();
            for (byte b : MessageDigest.getInstance("SHA-256").digest(JPEG)) hash.append(String.format("%02x", b & 255));
            plan = new BackupPlanStore.Plan(ID, URI, "photo.jpg", JPEG.length, 42, hash.toString());
            BackupPlanStore plans = new BackupPlanStore(root.resolve("plans")); VerifiedBackupStore backups = BackupDirectoryForJvmTest.backups(root.resolve("backups"));
            BackupPreparation preparation = new BackupPreparation(plans, backups); BackupCheckpointStore checkpoints = BackupDirectoryForJvmTest.checkpoints(root.resolve("checkpoints"), preparation);
            new BackupWorkflow(new OriginalBackupPreparer(preparation), checkpoints).prepare(plan, new Source());
            restores = new BackupRestoreStaging(root.resolve("restore"), backups, checkpoints);
        }
        Path copy() { return root.resolve("restore").resolve(ID + ".restore"); }
    }
    @Test public void stagesVerifiedPrivateCopyWithoutOverwritingIt() throws Exception {
        Fixture fixture = new Fixture(temp.getRoot().toPath());
        assertEquals(BackupRestoreStaging.Inspection.NO_COPY, fixture.restores.inspect(fixture.plan));
        fixture.restores.stage(fixture.plan);
        assertArrayEquals(JPEG, Files.readAllBytes(fixture.copy()));
        assertEquals(BackupRestoreStaging.Inspection.COPY_MATCHES, fixture.restores.inspect(fixture.plan));
        assertThrows(IOException.class, () -> fixture.restores.stage(fixture.plan));
        assertArrayEquals(JPEG, Files.readAllBytes(fixture.copy()));
        Files.write(fixture.copy(), new byte[]{1});
        assertEquals(BackupRestoreStaging.Inspection.NEEDS_REVIEW, fixture.restores.inspect(fixture.plan));
        assertArrayEquals(JPEG, Files.readAllBytes(fixture.root.resolve("backups").resolve(ID + ".data")));
    }
    @Test public void refusesCorruptBackupOrCheckpointBeforeCreatingRestoreCopy() throws Exception {
        Fixture fixture = new Fixture(temp.getRoot().toPath());
        Path backup = fixture.root.resolve("backups").resolve(ID + ".data"); Files.write(backup, new byte[]{1});
        assertThrows(IOException.class, () -> fixture.restores.stage(fixture.plan)); assertFalse(Files.exists(fixture.copy()));
        Files.write(backup, JPEG); Files.write(fixture.root.resolve("checkpoints").resolve(ID + ".ready"), new byte[]{2});
        assertThrows(IOException.class, () -> fixture.restores.stage(fixture.plan)); assertFalse(Files.exists(fixture.copy()));
    }
    @Test public void preexistingPartialAndCancellationAreNeverAdopted() throws Exception {
        Fixture fixture = new Fixture(temp.getRoot().toPath());
        try { Thread.currentThread().interrupt(); assertThrows(InterruptedException.class, () -> fixture.restores.stage(fixture.plan)); }
        finally { Thread.interrupted(); }
        assertFalse(Files.exists(fixture.copy()));
        Files.write(fixture.copy(), new byte[]{9});
        assertEquals(BackupRestoreStaging.Inspection.NEEDS_REVIEW, fixture.restores.inspect(fixture.plan));
        assertThrows(IOException.class, () -> fixture.restores.stage(fixture.plan));
        assertArrayEquals(new byte[]{9}, Files.readAllBytes(fixture.copy()));
    }
}
