package cc.fishese.photometadataeditor;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import static org.junit.Assert.*;

public class VerifiedBackupStoreTest {
    @Rule public TemporaryFolder temp = new TemporaryFolder();
    private static final String ID = "0123456789abcdef0123456789abcdef";
    private static final byte[] SOURCE = "synthetic original and trailer".getBytes(StandardCharsets.UTF_8);
    private static String sha(byte[] bytes) throws Exception {
        StringBuilder out = new StringBuilder();
        for (byte b : MessageDigest.getInstance("SHA-256").digest(bytes)) out.append(String.format("%02x", b & 0xff));
        return out.toString();
    }
    private Path directory() { return temp.getRoot().toPath().resolve("backups"); }
    private Path data() { return directory().resolve(ID + ".data"); }
    private Path record() { return directory().resolve(ID + ".record"); }

    @Test public void writesAndIndependentlyVerifiesCompleteBytes() throws Exception {
        VerifiedBackupStore store = BackupDirectoryForJvmTest.backups(directory()); String hash = sha(SOURCE);
        store.create(ID, new ByteArrayInputStream(SOURCE), SOURCE.length, hash);
        assertArrayEquals(SOURCE, Files.readAllBytes(data()));
        assertTrue(store.verify(ID, SOURCE.length, hash));
        assertFalse(store.verify(ID, SOURCE.length, sha("different".getBytes(StandardCharsets.UTF_8))));
        Files.write(data(), "tampered".getBytes(StandardCharsets.UTF_8));
        assertFalse(store.verify(ID, SOURCE.length, hash));
    }
    @Test public void rejectsChangedOrIncompleteInputAndNeverAdoptsPartialFiles() throws Exception {
        for (byte[] bytes : new byte[][] {new byte[0], new byte[SOURCE.length + 1], new byte[SOURCE.length]}) {
            Path root = Files.createTempDirectory(directory().getParent(), "case-");
            VerifiedBackupStore store = BackupDirectoryForJvmTest.backups(root); String hash = sha(SOURCE);
            assertThrows(IOException.class, () -> store.create(ID, new ByteArrayInputStream(bytes), SOURCE.length, hash));
            assertFalse(store.verify(ID, SOURCE.length, hash));
            byte[] partial = Files.readAllBytes(root.resolve(ID + ".data"));
            assertThrows(IOException.class, () -> store.create(ID, new ByteArrayInputStream(SOURCE), SOURCE.length, hash));
            assertArrayEquals(partial, Files.readAllBytes(root.resolve(ID + ".data")));
            assertFalse(Files.exists(root.resolve(ID + ".record")));
        }
    }
    @Test public void failuresAndCancellationLeaveNoCompletedRecord() throws Exception {
        VerifiedBackupStore store = BackupDirectoryForJvmTest.backups(directory()); String hash = sha(SOURCE);
        InputStream failing = new InputStream() {
            private int count;
            @Override public int read() throws IOException { if (count++ >= 5) throw new IOException("injected"); return 1; }
        };
        assertThrows(IOException.class, () -> store.create(ID, failing, SOURCE.length, hash));
        assertFalse(Files.exists(record())); assertFalse(store.verify(ID, SOURCE.length, hash));
        String other = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa";
        InputStream cancelled = new ByteArrayInputStream(SOURCE) {
            @Override public synchronized int read(byte[] b, int off, int len) { int n = super.read(b, off, len); Thread.currentThread().interrupt(); return n; }
        };
        try { assertThrows(InterruptedException.class, () -> store.create(other, cancelled, SOURCE.length, hash)); }
        finally { Thread.interrupted(); }
        assertFalse(Files.exists(directory().resolve(other + ".record")));
        assertFalse(store.verify(other, SOURCE.length, hash));
    }
    @Test public void existingRecordsAndMalformedRecordsFailClosed() throws Exception {
        VerifiedBackupStore store = BackupDirectoryForJvmTest.backups(directory()); String hash = sha(SOURCE);
        byte[] existing = "existing record".getBytes(StandardCharsets.UTF_8); Files.write(record(), existing);
        assertThrows(IOException.class, () -> store.create(ID, new ByteArrayInputStream(SOURCE), SOURCE.length, hash));
        assertArrayEquals(existing, Files.readAllBytes(record())); assertFalse(Files.exists(data()));
        Files.write(data(), SOURCE);
        assertFalse(store.verify(ID, SOURCE.length, hash));
        Files.write(record(), new byte[1024]);
        assertFalse(store.verify(ID, SOURCE.length, hash));
    }
    @Test public void rejectsPathTraversalAndInvalidExpectations() throws Exception {
        VerifiedBackupStore store = BackupDirectoryForJvmTest.backups(directory()); String hash = sha(SOURCE);
        assertThrows(IllegalArgumentException.class, () -> store.create("../other", new ByteArrayInputStream(SOURCE), SOURCE.length, hash));
        assertThrows(IllegalArgumentException.class, () -> store.verify(ID, -1, hash));
        assertThrows(IllegalArgumentException.class, () -> store.verify(ID, SOURCE.length, "invalid"));
    }
}
