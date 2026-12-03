package cc.fishese.photometadataeditor;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.util.Arrays;

/** Immutable successful per-photo outcomes; callers must hold the batch execution lock. */
final class BatchOutcomeStore {
    private static final int MAGIC = 0x504d424f, VERSION = 1, LENGTH = 4 + 4 + 32 + 64 + 32 + 64 + 4 + 32;
    enum Status { COMMITTED, NO_CHANGE }
    private final Path directory;
    private final PrivateDraftDurability.BeforeSync beforeSync;
    BatchOutcomeStore(Path directory) throws IOException {
        this(directory, path -> {});
    }

    BatchOutcomeStore(Path directory, PrivateDraftDurability.BeforeSync beforeSync) throws IOException {
        if (directory == null) throw new IllegalArgumentException("Missing outcome directory");
        Files.createDirectories(directory);
        if (!Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)) throw new IOException("Invalid outcome directory");
        this.directory = directory;
        this.beforeSync = java.util.Objects.requireNonNull(beforeSync);
    }
    BatchAttemptStore attempts() throws IOException { return new BatchAttemptStore(directory.resolveSibling("attempts"), beforeSync); }
    BatchAttemptStore.Attempt readAttempt(ConfirmedBatchPlanStore.Plan plan) throws Exception {
        return BatchAttemptStore.readExisting(directory.resolveSibling("attempts"), plan);
    }
    void requireOperation(EditJournalStore journals, EditJournalStore.OperationGuard operation) throws IOException {
        journals.requireOperation(directory.toAbsolutePath().getParent(), operation);
    }
    private static void id(String value) {
        if (value == null || !value.matches("[a-f0-9]{32}")) throw new IllegalArgumentException("Invalid outcome ID");
    }
    private static void token(String value) {
        if (value == null || !value.matches("[a-f0-9]{64}")) throw new IllegalArgumentException("Invalid outcome token");
    }
    private Path path(ConfirmedBatchPlanStore.Plan plan, ConfirmedBatchPlanStore.Entry entry) {
        id(plan.id); id(entry.reviewId); return directory.resolve(plan.id + "." + entry.reviewId + ".outcome");
    }
    private static byte[] encode(ConfirmedBatchPlanStore.Plan plan, ConfirmedBatchPlanStore.Entry entry, Status status) throws Exception {
        if (plan == null || entry == null || status == null) throw new IllegalArgumentException("Missing outcome");
        id(plan.id); id(entry.reviewId); token(plan.token); token(entry.reviewToken);
        boolean member = false;
        for (ConfirmedBatchPlanStore.Entry item : plan.entries)
            if (entry.reviewId.equals(item.reviewId) && entry.reviewToken.equals(item.reviewToken)) member = true;
        if (!member) throw new IOException("Outcome does not belong to batch");
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (DataOutputStream out = new DataOutputStream(bytes)) {
            out.writeInt(MAGIC); out.writeInt(VERSION);
            out.write(plan.id.getBytes(StandardCharsets.US_ASCII)); out.write(plan.token.getBytes(StandardCharsets.US_ASCII));
            out.write(entry.reviewId.getBytes(StandardCharsets.US_ASCII)); out.write(entry.reviewToken.getBytes(StandardCharsets.US_ASCII));
            out.writeInt(status == Status.COMMITTED ? 1 : 2);
        }
        byte[] body = bytes.toByteArray(); bytes.write(MessageDigest.getInstance("SHA-256").digest(body));
        return bytes.toByteArray();
    }
    Status read(ConfirmedBatchPlanStore.Plan plan, ConfirmedBatchPlanStore.Entry entry) throws Exception {
        Path file = path(plan, entry);
        try { Files.readAttributes(file, java.nio.file.attribute.BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS); }
        catch (java.nio.file.NoSuchFileException missing) { return null; }
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) throw new IOException("Invalid outcome record");
        byte[] data;
        try (java.io.InputStream in = Files.newInputStream(file, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS);
             ByteArrayOutputStream bytes = new ByteArrayOutputStream()) {
            byte[] buffer = new byte[256]; int n;
            while ((n = in.read(buffer)) != -1) { if (n > LENGTH - bytes.size()) throw new IOException("Invalid outcome length"); bytes.write(buffer, 0, n); }
            data = bytes.toByteArray();
        }
        if (data.length != LENGTH) throw new IOException("Invalid outcome length");
        byte[] body = Arrays.copyOf(data, data.length - 32), checksum = Arrays.copyOfRange(data, data.length - 32, data.length);
        if (!MessageDigest.isEqual(checksum, MessageDigest.getInstance("SHA-256").digest(body))) throw new IOException("Outcome checksum differs");
        try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(body))) {
            if (in.readInt() != MAGIC || in.readInt() != VERSION) throw new IOException("Unknown outcome version");
            byte[] batch = new byte[32], batchToken = new byte[64], review = new byte[32], reviewToken = new byte[64];
            in.readFully(batch); in.readFully(batchToken); in.readFully(review); in.readFully(reviewToken); int code = in.readInt();
            Status status = code == 1 ? Status.COMMITTED : code == 2 ? Status.NO_CHANGE : null;
            if (status == null || !MessageDigest.isEqual(data, encode(plan, entry, status))) throw new IOException("Outcome does not match batch");
            return status;
        }
    }
    void record(ConfirmedBatchPlanStore.Plan plan, ConfirmedBatchPlanStore.Entry entry, Status status,
                DraftPreparationCheck held) throws Exception {
        Status old = read(plan, entry);
        held.check();
        if (old != null && old != status) throw new IOException("Conflicting batch outcome");
        byte[] data = encode(plan, entry, status);
        BatchRecordDurability.update(path(plan, entry), old == null ? null : data, old == null ? data : null,
            true, held, beforeSync);
    }
}
