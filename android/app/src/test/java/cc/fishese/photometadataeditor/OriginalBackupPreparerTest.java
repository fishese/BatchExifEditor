package cc.fishese.photometadataeditor;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Path;
import java.security.MessageDigest;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import static org.junit.Assert.*;

public class OriginalBackupPreparerTest {
    @Rule public TemporaryFolder temp = new TemporaryFolder();
    private static final String ID = "0123456789abcdef0123456789abcdef", URI = "content://example/photo";
    private static final byte[] JPEG = {(byte) 0xff, (byte) 0xd8, 1, 2, 3};
    private static String sha(byte[] bytes) throws Exception {
        StringBuilder out = new StringBuilder(); for (byte b : MessageDigest.getInstance("SHA-256").digest(bytes)) out.append(String.format("%02x", b & 255)); return out.toString();
    }
    private BackupPlanStore.Plan plan() throws Exception { return new BackupPlanStore.Plan(ID, URI, "photo.jpg", JPEG.length, 42, sha(JPEG)); }
    private BackupPreparation storage() throws Exception {
        Path root = temp.getRoot().toPath(); return new BackupPreparation(new BackupPlanStore(root.resolve("plans")), BackupDirectoryForJvmTest.backups(root.resolve("backups")));
    }
    private static class FakeSource implements OriginalBackupPreparer.Source {
        int hints, opens, closes; int changedHintsAt = -1; boolean changedSecond, badSize, denied;
        @Override public String uri() { return URI; }
        @Override public OriginalBackupPreparer.Hints hints() { hints++; return new OriginalBackupPreparer.Hints(JPEG.length, hints == changedHintsAt ? 43 : 42); }
        @Override public OriginalBackupPreparer.Opened openOriginal() {
            if (denied) throw new SecurityException("denied");
            opens++; byte[] data = JPEG.clone(); if (changedSecond && opens == 2) data[data.length - 1]++;
            InputStream stream = new ByteArrayInputStream(data);
            return new OriginalBackupPreparer.Opened() {
                @Override public long size() { return badSize ? -1 : data.length; }
                @Override public InputStream stream() { return stream; }
                @Override public void close() throws IOException { closes++; stream.close(); }
            };
        }
    }
    @Test public void readsOriginalTwiceAndRechecksSourceHintsAroundPreparation() throws Exception {
        BackupPreparation storage = storage(); FakeSource source = new FakeSource(); BackupPlanStore.Plan plan = plan();
        new OriginalBackupPreparer(storage).prepare(plan, source);
        assertEquals(3, source.hints); assertEquals(2, source.opens); assertEquals(2, source.closes);
        assertEquals(BackupPreparation.Inspection.COPY_MATCHES, storage.inspect(plan));
    }
    @Test public void sourceChangesWithSameHintsDoNotProduceSuccessfulPreparation() throws Exception {
        BackupPreparation storage = storage(); FakeSource source = new FakeSource(); source.changedSecond = true; BackupPlanStore.Plan plan = plan();
        assertThrows(IOException.class, () -> new OriginalBackupPreparer(storage).prepare(plan, source));
        assertEquals(2, source.closes);
        assertEquals(BackupPreparation.Inspection.COPY_MATCHES, storage.inspect(plan)); // Matching backup does not mean source is unchanged or job committed.
    }
    @Test public void changedHintsAfterBackupAndUnavailableOriginalFailClosed() throws Exception {
        BackupPreparation storage = storage(); FakeSource source = new FakeSource(); source.changedHintsAt = 2;
        assertThrows(IOException.class, () -> new OriginalBackupPreparer(storage).prepare(plan(), source));
        assertEquals(1, source.opens); assertEquals(1, source.closes);
    }
    @Test public void invalidSizeOrPermissionDoesNotCreateAPlan() throws Exception {
        BackupPreparation storage = storage(); FakeSource source = new FakeSource(); source.badSize = true; BackupPlanStore.Plan plan = plan();
        assertThrows(IOException.class, () -> new OriginalBackupPreparer(storage).prepare(plan, source));
        assertEquals(1, source.closes); assertEquals(BackupPreparation.Inspection.NOTHING_FOUND, storage.inspect(plan));
        source.badSize = false; source.denied = true;
        assertThrows(SecurityException.class, () -> new OriginalBackupPreparer(storage).prepare(plan, source));
        assertEquals(BackupPreparation.Inspection.NOTHING_FOUND, storage.inspect(plan));
    }
}
