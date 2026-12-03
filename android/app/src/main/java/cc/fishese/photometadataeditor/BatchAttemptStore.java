package cc.fishese.photometadataeditor;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;

/** Last batch attempt, bound to its confirmed plan. The caller holds the batch operation lock. */
final class BatchAttemptStore {
    // Ordinal-based state and phase codes are persisted. Append new values only.
    enum State { STARTED, FINISHED, CANCELLED, NEEDS_REVIEW, NEEDS_RECOVERY }
    enum Phase { NONE, PREFLIGHT, PROCESSING }
    private static final int MAGIC = 0x504d4254;
    private static final int VERSION_WITH_PHASE = 2;
    private static final int VERSION_WITH_REASON = 3;
    private static final int V1_LENGTH = 4 + 4 + 32 + 64 + 8 + 4 + 32;
    private static final int V2_LENGTH = V1_LENGTH + 4 + 32;
    private static final int V3_LENGTH = V2_LENGTH + 4;
    static final class Attempt {
        final long number;
        final State state;
        final Phase phase;
        final String reviewId;
        final BatchStopReason reason;
        private final byte[] encoded;

        private Attempt(long number, State state, Phase phase, String reviewId, BatchStopReason reason, byte[] encoded) {
            this.number = number;
            this.state = state;
            this.phase = phase;
            this.reviewId = reviewId;
            this.reason = reason;
            this.encoded = encoded;
        }
    }
    private final Path directory;
    private final PrivateDraftDurability.BeforeSync beforeSync;
    BatchAttemptStore(Path directory) throws IOException {
        this(directory, path -> {});
    }

    BatchAttemptStore(Path directory, PrivateDraftDurability.BeforeSync beforeSync) throws IOException {
        if (directory == null) throw new IllegalArgumentException("Missing batch attempt directory");
        Files.createDirectories(directory);
        if (!Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)) throw new IOException("Invalid batch attempt directory");
        this.directory = directory;
        this.beforeSync = java.util.Objects.requireNonNull(beforeSync);
    }
    private Path path(ConfirmedBatchPlanStore.Plan plan) {
        return path(directory, plan);
    }
    private static Path path(Path directory, ConfirmedBatchPlanStore.Plan plan) {
        if (plan == null || plan.id == null || !plan.id.matches("[a-f0-9]{32}") || plan.token == null || !plan.token.matches("[a-f0-9]{64}"))
            throw new IllegalArgumentException("Invalid confirmed batch");
        return directory.resolve(plan.id + ".attempt");
    }
    private static int recordLength(int version) {
        switch (version) {
            case 1: return V1_LENGTH;
            case VERSION_WITH_PHASE: return V2_LENGTH;
            case VERSION_WITH_REASON: return V3_LENGTH;
            default: return -1;
        }
    }

    private static byte[] encode(ConfirmedBatchPlanStore.Plan plan, int version, long number, State state,
                                 Phase phase, String reviewId, BatchStopReason reason) throws Exception {
        if (number < 1 || state == null || phase == null || (phase == Phase.NONE) != (reviewId == null)) throw new IllegalArgumentException("Invalid batch attempt");
        if (reviewId != null) {
            boolean member = false;
            for (ConfirmedBatchPlanStore.Entry entry : plan.entries) if (entry.reviewId.equals(reviewId)) member = true;
            if (!member) throw new IllegalArgumentException("Photo is not in batch");
            if (state == State.FINISHED || state == State.CANCELLED || state == State.STARTED && phase != Phase.PROCESSING)
                throw new IllegalArgumentException("Invalid attempt detail");
        }
        if (reason != null && (reviewId == null
            || !(state == State.NEEDS_REVIEW || state == State.NEEDS_RECOVERY && phase == Phase.PROCESSING)))
            throw new IllegalArgumentException("Invalid attempt reason");
        int length = recordLength(version);
        if (length < 0 || version == 1 && phase != Phase.NONE || (version == VERSION_WITH_REASON) != (reason != null))
            throw new IllegalArgumentException("Invalid batch attempt version");
        ByteBuffer body = ByteBuffer.allocate(length - 32);
        body.putInt(MAGIC).putInt(version).put(plan.id.getBytes(StandardCharsets.US_ASCII)).put(plan.token.getBytes(StandardCharsets.US_ASCII));
        body.putLong(number).putInt(state.ordinal() + 1);
        if (version >= VERSION_WITH_PHASE) {
            body.putInt(phase.ordinal());
            body.put((reviewId == null ? "00000000000000000000000000000000" : reviewId).getBytes(StandardCharsets.US_ASCII));
        }
        if (reason != null) body.putInt(reason.code);
        byte[] bytes = body.array();
        return ByteBuffer.allocate(length).put(bytes).put(MessageDigest.getInstance("SHA-256").digest(bytes)).array();
    }
    Attempt read(ConfirmedBatchPlanStore.Plan plan) throws Exception {
        return readExisting(directory, plan);
    }
    static Attempt readExisting(Path directory, ConfirmedBatchPlanStore.Plan plan) throws Exception {
        Path file = path(directory, plan);
        try {
            if (!Files.readAttributes(directory, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS).isDirectory())
                throw new IOException("Invalid batch attempt directory");
        } catch (NoSuchFileException missing) { return null; }
        try {
            if (!Files.readAttributes(file, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS).isRegularFile())
                throw new IOException("Invalid batch attempt record");
        } catch (NoSuchFileException missing) { return null; }
        byte[] data;
        try (java.io.InputStream in = Files.newInputStream(file, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS);
             java.io.ByteArrayOutputStream bytes = new java.io.ByteArrayOutputStream()) {
            byte[] buffer = new byte[256]; int n;
            while ((n = in.read(buffer)) != -1) { if (n > V3_LENGTH - bytes.size()) throw new IOException("Invalid batch attempt length"); bytes.write(buffer, 0, n); }
            data = bytes.toByteArray();
        }
        if (data.length != V1_LENGTH && data.length != V2_LENGTH && data.length != V3_LENGTH) throw new IOException("Invalid batch attempt length");
        ByteBuffer value = ByteBuffer.wrap(data);
        if (value.getInt() != MAGIC) throw new IOException("Unknown batch attempt");
        int version = value.getInt();
        if (data.length != recordLength(version)) throw new IOException("Unknown batch attempt version");
        value.position(4 + 4 + 32 + 64); long number = value.getLong(); int code = value.getInt();
        if (number < 1 || code < 1 || code > State.values().length) throw new IOException("Invalid batch attempt");
        State state = State.values()[code - 1]; Phase phase = Phase.NONE; String reviewId = null;
        if (version >= VERSION_WITH_PHASE) {
            int phaseCode = value.getInt(); if (phaseCode < 0 || phaseCode >= Phase.values().length) throw new IOException("Invalid batch attempt phase");
            phase = Phase.values()[phaseCode]; byte[] raw = new byte[32]; value.get(raw);
            if (phase != Phase.NONE) reviewId = new String(raw, StandardCharsets.US_ASCII);
        }
        BatchStopReason reason = version == VERSION_WITH_REASON ? BatchStopReason.fromCode(value.getInt()) : null;
        try {
            if (!MessageDigest.isEqual(data, encode(plan, version, number, state, phase, reviewId, reason))) throw new IOException("Batch attempt does not match confirmed plan");
        } catch (IllegalArgumentException invalid) { throw new IOException("Invalid batch attempt detail", invalid); }
        return new Attempt(number, state, phase, reviewId, reason, data);
    }
    private void write(ConfirmedBatchPlanStore.Plan plan, Attempt previous, long number, State state, Phase phase, String reviewId,
                       BatchStopReason reason, DraftPreparationCheck held) throws Exception {
        int version = reason == null ? VERSION_WITH_PHASE : VERSION_WITH_REASON;
        byte[] next = encode(plan, version, number, state, phase, reviewId, reason);
        BatchRecordDurability.update(path(plan), previous == null ? null : previous.encoded, next, false, held, beforeSync);
    }
    long begin(ConfirmedBatchPlanStore.Plan plan, DraftPreparationCheck held) throws Exception {
        Attempt previous = read(plan);
        if (previous != null && previous.number == Long.MAX_VALUE) throw new IOException("Too many batch attempts");
        long number = previous == null ? 1 : previous.number + 1;
        write(plan, previous, number, State.STARTED, Phase.NONE, null, null, held); return number;
    }
    void markProcessing(ConfirmedBatchPlanStore.Plan plan, long number, String reviewId, DraftPreparationCheck held) throws Exception {
        Attempt previous = read(plan);
        if (previous == null || previous.number != number || previous.state != State.STARTED) throw new IOException("Batch attempt changed");
        write(plan, previous, number, State.STARTED, Phase.PROCESSING, reviewId, null, held);
    }
    void finish(ConfirmedBatchPlanStore.Plan plan, long number, State state, DraftPreparationCheck held) throws Exception {
        finish(plan, number, state, Phase.NONE, null, held);
    }
    void finish(ConfirmedBatchPlanStore.Plan plan, long number, State state, Phase phase, String reviewId,
                DraftPreparationCheck held) throws Exception {
        finish(plan, number, state, phase, reviewId, null, held);
    }
    void finish(ConfirmedBatchPlanStore.Plan plan, long number, State state, Phase phase, String reviewId,
                BatchStopReason reason, DraftPreparationCheck held) throws Exception {
        if (state == State.STARTED) throw new IllegalArgumentException("Cannot finish with started state");
        Attempt previous = read(plan);
        if (previous == null || previous.number != number || previous.state != State.STARTED) throw new IOException("Batch attempt changed");
        write(plan, previous, number, state, phase, reviewId, reason, held);
    }
}
