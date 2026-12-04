package cc.fishese.photometadataeditor;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.util.Locale;

/**
 * App-private backup primitive. It is not connected to editing or restore.
 * A caller must establish original-byte access, retain the trusted expectation
 * and associate this ID with a durable job before considering a backup usable.
 */
final class VerifiedBackupStore {
    private static final int BUFFER_SIZE = 64 * 1024;
    private final BackupDirectory directory;

    VerifiedBackupStore(Path directory) throws IOException {
        this(BackupDirectory.android(directory));
    }

    VerifiedBackupStore(BackupDirectory directory) {
        this.directory = directory;
    }

    void requireDirectory(Path expected) throws IOException {
        directory.requireAttached();
        if (!directory.resolve("").equals(expected)) throw new IOException("Backup store belongs to another private draft root");
    }

    private static void validate(String id, long size, String sha256) {
        if (id == null || !id.matches("[a-f0-9]{32}") || size < 1 || sha256 == null || !sha256.matches("[a-f0-9]{64}")) throw new IllegalArgumentException("Invalid backup expectation");
    }
    private Path data(String id) { return directory.resolve(id + ".data"); }
    private Path record(String id) { return directory.resolve(id + ".record"); }
    private static boolean present(Path path) throws IOException {
        try { Files.readAttributes(path, java.nio.file.attribute.BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS); return true; }
        catch (java.nio.file.NoSuchFileException missing) { return false; }
    }
    boolean hasData(String id) throws IOException {
        validateId(id);
        directory.requireAttached();
        return present(data(id));
    }

    boolean hasRecord(String id) throws IOException {
        validateId(id);
        directory.requireAttached();
        return present(record(id));
    }

    private static void validateId(String id) {
        if (id == null || !id.matches("[a-f0-9]{32}")) throw new IllegalArgumentException("Invalid backup ID");
    }
    Path dataPath(String id) throws IOException {
        validateId(id);
        directory.requireAttached();
        return data(id);
    }
    InputStream openData(String id) throws IOException {
        validateId(id);
        directory.requireAttached();
        if (!Files.isRegularFile(data(id), LinkOption.NOFOLLOW_LINKS)) throw new IOException("Backup data unavailable");
        return Files.newInputStream(data(id), StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS);
    }
    private static void interrupted() throws InterruptedException { if (Thread.currentThread().isInterrupted()) throw new InterruptedException("Backup interrupted"); }
    private static String hex(byte[] bytes) {
        StringBuilder result = new StringBuilder(64);
        for (byte b : bytes) result.append(String.format(Locale.ROOT, "%02x", b & 0xff));
        return result.toString();
    }
    static String digest(Path path, long expectedSize) throws Exception {
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) throw new IOException("Backup data unavailable");
        MessageDigest digest = MessageDigest.getInstance("SHA-256"); long count = 0;
        try (InputStream in = Files.newInputStream(path, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
            byte[] buffer = new byte[BUFFER_SIZE]; int n;
            while (true) {
                interrupted(); n = in.read(buffer); if (n < 0) break; if (n == 0) continue;
                if (count > expectedSize - n) throw new IOException("Backup length differs");
                count += n; digest.update(buffer, 0, n);
            }
        }
        interrupted();
        if (count != expectedSize) throw new IOException("Backup length differs");
        return hex(digest.digest());
    }
    static byte[] recordBytes(long size, String sha256) {
        return ("pme-backup-v1\n" + size + "\n" + sha256 + "\n").getBytes(StandardCharsets.US_ASCII);
    }

    // The input remains owned by the caller. Incomplete files are deliberately
    // retained for a future recovery policy and are never overwritten on retry.
    // Even a structurally complete record cannot prove a job committed: the
    // future journal must establish that separately after create returns.
    void create(String id, InputStream input, long expectedSize, String expectedHash) throws Exception {
        create(id, input, expectedSize, expectedHash, DraftPreparationCheck.NONE);
    }
    void create(String id, InputStream input, long expectedSize, String expectedHash,
                DraftPreparationCheck held) throws Exception {
        validate(id, expectedSize, expectedHash);
        if (input == null) throw new IllegalArgumentException("Missing source stream");
        Path data = data(id), record = record(id);
        try (BackupDirectory.Pin pin = directory.pin()) {
            if (present(data) || present(record)) throw new IOException("Backup ID already exists");

            held.check();
            pin.check();
            writeData(data, input, expectedSize, expectedHash);
            held.check();
            pin.sync();
            if (!digest(data, expectedSize).equals(expectedHash)) throw new IOException("Backup readback differs");

            held.check();
            pin.check();
            writeRecord(record, recordBytes(expectedSize, expectedHash));
            held.check();
            pin.sync();
            if (!verify(id, expectedSize, expectedHash)) throw new IOException("Backup verification failed");
            held.check();
            pin.check();
        }
    }

    private static void writeData(Path data, InputStream input, long expectedSize, String expectedHash) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        long count = 0;
        try (FileChannel out = FileChannel.open(data, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)) {
            byte[] buffer = new byte[BUFFER_SIZE]; int n;
            while (true) {
                interrupted(); n = input.read(buffer); if (n < 0) break; if (n == 0) continue;
                if (count > expectedSize - n) throw new IOException("Source length differs");
                digest.update(buffer, 0, n); count += n;
                ByteBuffer chunk = ByteBuffer.wrap(buffer, 0, n);
                while (chunk.hasRemaining()) { interrupted(); out.write(chunk); }
            }
            interrupted();
            if (count != expectedSize || !hex(digest.digest()).equals(expectedHash)) throw new IOException("Source does not match reviewed fingerprint");
            out.force(true);
        }
    }

    private static void writeRecord(Path record, byte[] expected) throws IOException, InterruptedException {
        try (FileChannel out = FileChannel.open(record, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)) {
            ByteBuffer bytes = ByteBuffer.wrap(expected);
            while (bytes.hasRemaining()) { interrupted(); out.write(bytes); }
            interrupted();
            out.force(true);
        }
    }

    // Verify against an expectation supplied independently of the record. A
    // record and matching bytes alone cannot establish original-file identity,
    // successful journal commit, or completion of the publication fsyncs.
    boolean verify(String id, long expectedSize, String expectedHash) throws Exception {
        validate(id, expectedSize, expectedHash);
        directory.requireAttached();
        Path record = record(id), data = data(id);
        if (!Files.isRegularFile(record, LinkOption.NOFOLLOW_LINKS) || !Files.isRegularFile(data, LinkOption.NOFOLLOW_LINKS)) return false;
        byte[] expected = recordBytes(expectedSize, expectedHash);
        try (InputStream in = Files.newInputStream(record, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS); ByteArrayOutputStream bytes = new ByteArrayOutputStream()) {
            int b; while ((b = in.read()) != -1) { interrupted(); if (bytes.size() >= expected.length) return false; bytes.write(b); }
            if (!java.util.Arrays.equals(expected, bytes.toByteArray())) return false;
        } catch (IOException inaccessible) { return false; }
        try {
            boolean matches = digest(data, expectedSize).equals(expectedHash);
            directory.requireAttached();
            return matches;
        } catch (IOException inaccessible) { return false; }
    }
}
