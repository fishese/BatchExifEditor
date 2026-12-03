package cc.fishese.photometadataeditor;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import static org.junit.Assert.*;

public class BackupPlanStoreTest {
    @Rule public TemporaryFolder temp = new TemporaryFolder();
    private static final String ID = "0123456789abcdef0123456789abcdef", OTHER = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa", HASH = "a".repeat(64);
    private BackupPlanStore.Plan plan() { return new BackupPlanStore.Plan(ID, "content://example/tree/a%3Ab/photo.jpg", "海龜 🐢.jpg", 1234, 5678, HASH); }
    private Path directory() { return temp.getRoot().toPath().resolve("plans"); }

    @Test public void preservesUnicodeSourceIdentityAndExpectedFingerprint() throws Exception {
        BackupPlanStore store = new BackupPlanStore(directory()); store.create(plan());
        BackupPlanStore.Plan restored = store.read(ID);
        assertEquals(ID, restored.id); assertEquals("content://example/tree/a%3Ab/photo.jpg", restored.sourceUri);
        assertEquals("海龜 🐢.jpg", restored.sourceName); assertEquals(1234, restored.size); assertEquals(5678, restored.modified); assertEquals(HASH, restored.sha256);
        byte[] before = Files.readAllBytes(directory().resolve(ID + ".plan"));
        assertThrows(IOException.class, () -> store.create(plan()));
        assertArrayEquals(before, Files.readAllBytes(directory().resolve(ID + ".plan")));
    }
    @Test public void rejectsCorruptionTruncationOversizedAndWrongIdentity() throws Exception {
        BackupPlanStore store = new BackupPlanStore(directory()); store.create(plan());
        Path path = directory().resolve(ID + ".plan"); byte[] complete = Files.readAllBytes(path);
        Files.write(path, Arrays.copyOf(complete, complete.length - 1)); assertThrows(IOException.class, () -> store.read(ID));
        byte[] changed = complete.clone(); changed[10] ^= 1; Files.write(path, changed); assertThrows(IOException.class, () -> store.read(ID));
        Files.write(path, new byte[16385]); assertThrows(IOException.class, () -> store.read(ID));
        Files.write(directory().resolve(OTHER + ".plan"), complete); assertThrows(IOException.class, () -> store.read(OTHER));
    }
    @Test public void rejectsUnsafeOrInvalidExpectations() throws Exception {
        BackupPlanStore store = new BackupPlanStore(directory());
        assertThrows(IllegalArgumentException.class, () -> store.read("../outside"));
        assertThrows(IllegalArgumentException.class, () -> new BackupPlanStore.Plan(ID, "file:///example", "a.jpg", 1, 1, HASH));
        assertThrows(IllegalArgumentException.class, () -> new BackupPlanStore.Plan(ID, "content://example/a", "", 1, 1, HASH));
        assertThrows(IllegalArgumentException.class, () -> new BackupPlanStore.Plan(ID, "content://example/a", "broken\ud800.jpg", 1, 1, HASH));
        assertThrows(IllegalArgumentException.class, () -> new BackupPlanStore.Plan(ID, "content://example/a", "a.jpg", 1, -1, HASH));
        assertThrows(IllegalArgumentException.class, () -> new BackupPlanStore.Plan(ID, "content://example/a", "a.jpg", 1, 1, "bad"));
    }
    @Test public void cancelledPlanIsNeverOverwrittenOrAccepted() throws Exception {
        BackupPlanStore store = new BackupPlanStore(directory());
        try { Thread.currentThread().interrupt(); assertThrows(InterruptedException.class, () -> store.create(plan())); }
        finally { Thread.interrupted(); }
        assertThrows(IOException.class, () -> store.read(ID));
        byte[] partial = Files.readAllBytes(directory().resolve(ID + ".plan"));
        assertThrows(IOException.class, () -> store.create(plan()));
        assertArrayEquals(partial, Files.readAllBytes(directory().resolve(ID + ".plan")));
    }
}
