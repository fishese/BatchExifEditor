package cc.fishese.photometadataeditor;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import static org.junit.Assert.*;

public class BackupInventoryTest {
    @Rule public TemporaryFolder temp = new TemporaryFolder();
    private static final String A = "0123456789abcdef0123456789abcdef", B = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa";
    private Path dir(String name) { return temp.getRoot().toPath().resolve(name); }
    private BackupInventory.Result scan(int max) throws Exception { return BackupInventory.scan(dir("plans"), dir("backups"), dir("checkpoints"), dir("restores"), max); }

    @Test public void discoversIncompleteAndSuspiciousFilesWithoutChangingThem() throws Exception {
        Files.createDirectories(dir("plans")); Files.createDirectories(dir("backups")); Files.createDirectories(dir("checkpoints")); Files.createDirectories(dir("restores"));
        Files.write(dir("plans").resolve(A + ".plan"), new byte[]{1});
        Files.write(dir("backups").resolve(A + ".data"), new byte[]{2});
        Files.createDirectory(dir("checkpoints").resolve(A + ".ready"));
        Files.write(dir("restores").resolve(B + ".restore"), new byte[]{3});
        Files.write(dir("backups").resolve("unrecognized.record"), new byte[]{4});
        BackupInventory.Result result = scan(20);
        assertEquals(2, result.entries.size()); assertEquals(1, result.unrecognized);
        BackupInventory.Entry first = result.entries.get(0), second = result.entries.get(1);
        assertEquals(A, first.id); assertTrue(first.plan); assertTrue(first.data); assertFalse(first.record); assertTrue(first.checkpoint); assertTrue(first.suspicious);
        assertEquals(B, second.id); assertTrue(second.restore); assertFalse(second.plan); assertFalse(second.suspicious);
        assertThrows(UnsupportedOperationException.class, () -> result.entries.clear());
        assertArrayEquals(new byte[]{2}, Files.readAllBytes(dir("backups").resolve(A + ".data")));
        assertTrue(Files.isDirectory(dir("checkpoints").resolve(A + ".ready")));
    }
    @Test public void missingDirectoriesAreEmptyAndBoundsNeverReturnPartialResults() throws Exception {
        assertTrue(scan(2).entries.isEmpty());
        Files.createDirectories(dir("plans"));
        Files.write(dir("plans").resolve(A + ".plan"), new byte[]{1}); Files.write(dir("plans").resolve(B + ".plan"), new byte[]{2});
        assertThrows(IOException.class, () -> scan(1)); assertEquals(2, scan(2).entries.size());
        assertThrows(IllegalArgumentException.class, () -> BackupInventory.scan(dir("plans"), dir("plans"), dir("checkpoints"), dir("restores"), 5));
    }
}
