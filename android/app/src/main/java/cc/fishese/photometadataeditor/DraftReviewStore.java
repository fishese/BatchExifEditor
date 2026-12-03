package cc.fishese.photometadataeditor;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/** Durable private draft-review record. It is not a commit journal. */
final class DraftReviewStore {
    private static final int MAGIC = 0x504d4452, VERSION = 1, MAX_BYTES = 1024 * 1024;
    private final Path directory, stageDirectory;
    private final BackupPlanStore plans;
    private final BackupCheckpointStore checkpoints;

    DraftReviewStore(Path directory, Path stageDirectory, BackupPlanStore plans, BackupCheckpointStore checkpoints) throws IOException {
        if (directory == null || stageDirectory == null || plans == null || checkpoints == null) throw new IllegalArgumentException("Missing review store");
        Files.createDirectories(directory);
        if (!Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)) throw new IOException("Invalid review directory");
        this.directory = directory;
        this.stageDirectory = stageDirectory;
        this.plans = plans;
        this.checkpoints = checkpoints;
    }
    void requireDirectory(Path expected) throws IOException {
        if (!Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS) || !directory.toRealPath().equals(expected))
            throw new IOException("Review store belongs to another private draft root");
    }

    private Path path(String id) {
        if (id == null || !id.matches("[a-f0-9]{32}")) throw new IllegalArgumentException("Invalid review ID");
        return directory.resolve(id + ".review");
    }
    private static void text(DataOutputStream out, String value) throws IOException {
        if (value == null) { out.writeInt(-1); return; }
        ByteBuffer encoded = StandardCharsets.UTF_8.newEncoder().onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT).encode(java.nio.CharBuffer.wrap(value));
        if (encoded.remaining() > MAX_BYTES) throw new IOException("Review text too large");
        out.writeInt(encoded.remaining());
        byte[] bytes = new byte[encoded.remaining()]; encoded.get(bytes); out.write(bytes);
    }
    private static String text(DataInputStream in) throws IOException {
        int length = in.readInt();
        if (length == -1) return null;
        if (length < 0 || length > MAX_BYTES || length > in.available()) throw new IOException("Invalid review text");
        byte[] bytes = new byte[length]; in.readFully(bytes);
        return StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString();
    }
    static byte[] encode(PreparedDraftReview review) throws Exception {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (DataOutputStream out = new DataOutputStream(bytes)) {
            out.writeInt(MAGIC); out.writeInt(VERSION);
            text(out, review.source.id); out.write(BackupPlanStore.fingerprint(review.source));
            text(out, review.jobId); text(out, review.time.original); text(out, review.time.subseconds);
            out.writeLong(review.time.cameraErrorSeconds); text(out, review.time.zone); text(out, review.time.offset);
            text(out, review.description);
            out.writeBoolean(review.gps != null);
            if (review.gps != null) { out.writeDouble(review.gps.latitude); out.writeDouble(review.gps.longitude); }
            out.writeLong(review.stagedSize); text(out, review.stagedSha256); text(out, review.status.name());
            out.writeInt(review.warnings.size());
            for (String warning : review.warnings) text(out, warning);
        }
        byte[] body = bytes.toByteArray();
        if (body.length > MAX_BYTES - 32) throw new IOException("Review too large");
        bytes.write(MessageDigest.getInstance("SHA-256").digest(body));
        return bytes.toByteArray();
    }
    static byte[] fingerprint(PreparedDraftReview review) throws Exception {
        if (review == null) throw new IllegalArgumentException("Missing review");
        return MessageDigest.getInstance("SHA-256").digest(encode(review));
    }
    private static byte[] bounded(Path file) throws IOException {
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) throw new IOException("Review unavailable");
        try (InputStream in = Files.newInputStream(file, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS);
             ByteArrayOutputStream result = new ByteArrayOutputStream()) {
            byte[] buffer = new byte[8192]; int n;
            while ((n = in.read(buffer)) != -1) {
                if (n > MAX_BYTES - result.size()) throw new IOException("Review too large");
                result.write(buffer, 0, n);
            }
            return result.toByteArray();
        }
    }
    void create(PreparedDraftReview review) throws Exception {
        create(review, DraftPreparationCheck.NONE);
    }
    void create(PreparedDraftReview review, DraftPreparationCheck held) throws Exception {
        if (review == null || !review.matchesPrivateCopies()) throw new IOException("Draft requires review");
        byte[] encoded = encode(review);
        Path file = path(review.source.id);
        held.check();
        try (FileChannel out = FileChannel.open(file, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)) {
            ByteBuffer data = ByteBuffer.wrap(encoded);
            while (data.hasRemaining()) {
                if (Thread.currentThread().isInterrupted()) throw new InterruptedException("Review interrupted");
                out.write(data);
            }
            out.force(true);
        }
        if (!Arrays.equals(encoded, bounded(file)) || !review.matchesPrivateCopies()) throw new IOException("Review readback differs");
    }
    PreparedDraftReview read(String id) throws Exception {
        return read(id, 0);
    }
    PreparedDraftReview readForRecovery(String id) throws Exception {
        return read(id, 1);
    }
    // Cleanup retains the checksummed plan and review after the backup is removed.
    PreparedDraftReview readForCleanup(String id) throws Exception {
        return read(id, 2);
    }
    private PreparedDraftReview read(String id, int mode) throws Exception {
        byte[] encoded = bounded(path(id));
        if (encoded.length < 40) throw new IOException("Incomplete review");
        byte[] body = Arrays.copyOf(encoded, encoded.length - 32);
        byte[] checksum = Arrays.copyOfRange(encoded, encoded.length - 32, encoded.length);
        if (!MessageDigest.isEqual(checksum, MessageDigest.getInstance("SHA-256").digest(body))) throw new IOException("Review checksum differs");
        try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(body))) {
            if (in.readInt() != MAGIC || in.readInt() != VERSION || !id.equals(text(in))) throw new IOException("Invalid review header");
            byte[] sourceFingerprint = new byte[32]; in.readFully(sourceFingerprint);
            BackupPlanStore.Plan source = plans.read(id);
            if (!MessageDigest.isEqual(sourceFingerprint, BackupPlanStore.fingerprint(source))) throw new IOException("Source plan differs");
            String jobId = text(in), original = text(in), subseconds = text(in);
            long errorSeconds = in.readLong(); String zone = text(in), offset = text(in);
            if (offset == null || !FirstEditProvenance.validOffset(offset)) throw new IOException("Invalid review offset");
            int minutes = (Integer.parseInt(offset.substring(1, 3)) * 60 + Integer.parseInt(offset.substring(4, 6))) * (offset.charAt(0) == '-' ? -1 : 1);
            CaptureTimePlan time = CaptureTimePlan.create(original, subseconds, errorSeconds, zone, true, minutes);
            if (!time.offset.equals(offset)) throw new IOException("Review timezone differs");
            String description = text(in);
            GpsDraft gps = in.readBoolean() ? new GpsDraft(in.readDouble(), in.readDouble()) : null;
            long size = in.readLong(); String sha256 = text(in), statusName = text(in);
            StagedDescriptionVerifier.Status status = StagedDescriptionVerifier.Status.valueOf(statusName);
            int count = in.readInt();
            if (count < 0 || count > 6) throw new IOException("Invalid warning count");
            List<String> warnings = new ArrayList<>();
            for (int i = 0; i < count; i++) warnings.add(text(in));
            if (in.available() != 0) throw new IOException("Unexpected review data");
            PreparedDraftReview review = PreparedDraftReview.restore(source, time, gps, description, jobId, size, sha256, status, warnings, stageDirectory, checkpoints);
            if (mode == 0 && !review.matchesPrivateCopies()) throw new IOException("Draft or backup requires review");
            if (mode == 1 && !review.matchesBackup()) throw new IOException("Backup requires review");
            return review;
        } catch (IllegalArgumentException | NullPointerException invalid) {
            throw new IOException("Invalid review contents", invalid);
        }
    }
}
