package cc.fishese.photometadataeditor;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.util.Arrays;

/** Private, immutable source expectations; not a committed editing job. */
final class BackupPlanStore {
    private static final int MAGIC = 0x504d4531, MAX_BYTES = 16384;
    private final Path directory;

    static final class Plan {
        final String id, sourceUri, sourceName, sha256;
        final long size, modified;
        Plan(String id, String sourceUri, String sourceName, long size, long modified, String sha256) {
            if (id == null || !id.matches("[a-f0-9]{32}") || size < 1 || modified < 0 || sha256 == null || !sha256.matches("[a-f0-9]{64}")) throw new IllegalArgumentException("Invalid plan expectation");
            try {
                URI uri = new URI(sourceUri);
                if (!"content".equals(uri.getScheme()) || uri.getRawAuthority() == null) throw new IllegalArgumentException("Invalid source URI");
            } catch (Exception invalid) { throw new IllegalArgumentException("Invalid source URI", invalid); }
            if (sourceName == null || sourceName.isEmpty() || utf8Length(sourceUri) > 8192 || utf8Length(sourceName) > 4096) throw new IllegalArgumentException("Invalid source name or URI");
            this.id = id; this.sourceUri = sourceUri; this.sourceName = sourceName; this.size = size; this.modified = modified; this.sha256 = sha256;
        }
    }
    private static int utf8Length(String value) {
        try { return StandardCharsets.UTF_8.newEncoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT).encode(java.nio.CharBuffer.wrap(value)).remaining(); }
        catch (java.nio.charset.CharacterCodingException invalid) { throw new IllegalArgumentException("Invalid source text", invalid); }
    }
    BackupPlanStore(Path directory) throws IOException {
        Files.createDirectories(directory);
        if (!Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)) throw new IOException("Invalid plan directory");
        this.directory = directory;
    }
    private static void validateId(String id) { if (id == null || !id.matches("[a-f0-9]{32}")) throw new IllegalArgumentException("Invalid plan ID"); }
    private Path path(String id) { validateId(id); return directory.resolve(id + ".plan"); }
    boolean hasPlan(String id) throws IOException {
        try { Files.readAttributes(path(id), java.nio.file.attribute.BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS); return true; }
        catch (java.nio.file.NoSuchFileException missing) { return false; }
    }
    private static void text(DataOutputStream out, String value) throws IOException {
        byte[] data = value.getBytes(StandardCharsets.UTF_8); out.writeInt(data.length); out.write(data);
    }
    private static String text(DataInputStream in, int max) throws IOException {
        int length = in.readInt(); if (length < 1 || length > max || length > in.available()) throw new IOException("Invalid plan text");
        byte[] bytes = new byte[length]; in.readFully(bytes);
        try { return StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString(); }
        catch (java.nio.charset.CharacterCodingException e) { throw new IOException("Invalid plan text", e); }
    }
    static byte[] encode(Plan plan) throws Exception {
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        try (DataOutputStream out = new DataOutputStream(buffer)) {
            out.writeInt(MAGIC); text(out, plan.id); text(out, plan.sourceUri); text(out, plan.sourceName);
            out.writeLong(plan.size); out.writeLong(plan.modified); text(out, plan.sha256);
        }
        byte[] body = buffer.toByteArray(), checksum = MessageDigest.getInstance("SHA-256").digest(body);
        buffer.write(checksum); return buffer.toByteArray();
    }
    static byte[] fingerprint(Plan plan) throws Exception { return MessageDigest.getInstance("SHA-256").digest(encode(plan)); }
    private static byte[] bounded(Path path) throws IOException {
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) throw new IOException("Plan unavailable");
        try (InputStream in = Files.newInputStream(path, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS); ByteArrayOutputStream bytes = new ByteArrayOutputStream()) {
            byte[] buf = new byte[4096]; int n;
            while ((n = in.read(buf)) != -1) { if (n > MAX_BYTES - bytes.size()) throw new IOException("Plan too large"); bytes.write(buf, 0, n); }
            return bytes.toByteArray();
        }
    }
    void create(Plan plan) throws Exception {
        if (plan == null) throw new IllegalArgumentException("Missing plan");
        byte[] encoded = encode(plan);
        try (FileChannel out = FileChannel.open(path(plan.id), StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)) {
            ByteBuffer bytes = ByteBuffer.wrap(encoded);
            while (bytes.hasRemaining()) { if (Thread.currentThread().isInterrupted()) throw new InterruptedException("Plan interrupted"); out.write(bytes); }
            if (Thread.currentThread().isInterrupted()) throw new InterruptedException("Plan interrupted");
            out.force(true);
        }
        if (!Arrays.equals(encoded, bounded(path(plan.id)))) throw new IOException("Plan readback differs");
    }
    Plan read(String id) throws Exception {
        byte[] encoded = bounded(path(id));
        if (encoded.length < 36) throw new EOFException("Incomplete plan");
        int length = encoded.length - 32;
        byte[] body = Arrays.copyOf(encoded, length), checksum = Arrays.copyOfRange(encoded, length, encoded.length);
        if (!MessageDigest.isEqual(checksum, MessageDigest.getInstance("SHA-256").digest(body))) throw new IOException("Plan checksum differs");
        try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(body))) {
            if (in.readInt() != MAGIC) throw new IOException("Unknown plan version");
            Plan plan = new Plan(text(in, 32), text(in, 8192), text(in, 4096), in.readLong(), in.readLong(), text(in, 64));
            if (in.available() != 0 || !plan.id.equals(id)) throw new IOException("Plan identity differs");
            return plan;
        } catch (IllegalArgumentException invalid) { throw new IOException("Invalid plan", invalid); }
    }
}
