package cc.fishese.photometadataeditor;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** Immutable, checksummed batch review and explicit confirmation; never writes photos. */
final class ConfirmedBatchPlanStore {
    private static final int MAGIC = 0x504d4250, APPROVAL_MAGIC = 0x504d4241, VERSION = 1, MAX_ITEMS = 256, MAX_BYTES = 20_000;
    static final class Entry {
        final String reviewId, reviewToken;
        Entry(String reviewId, String reviewToken) { this.reviewId = reviewId; this.reviewToken = reviewToken; }
    }
    static final class Plan {
        final String id, token; final List<Entry> entries;
        Plan(String id, String token, List<Entry> entries) {
            this.id = id; this.token = token; this.entries = Collections.unmodifiableList(new ArrayList<>(entries));
        }
    }
    private static final class Guard implements AutoCloseable {
        final FileChannel channel; final FileLock lock;
        Guard(FileChannel channel, FileLock lock) { this.channel = channel; this.lock = lock; }
        public void close() throws IOException { try { lock.release(); } finally { channel.close(); } }
    }
    private final Path directory;
    private final DraftReviewStore reviews;
    private final EditJournalStore journals;
    private final PrivateDraftDurability.BeforeSync beforeDurabilitySync;
    ConfirmedBatchPlanStore(Path directory, DraftReviewStore reviews, EditJournalStore journals) throws IOException {
        this(directory, reviews, journals, path -> {});
    }

    ConfirmedBatchPlanStore(Path directory, DraftReviewStore reviews, EditJournalStore journals,
                            PrivateDraftDurability.BeforeSync beforeDurabilitySync) throws IOException {
        if (directory == null || reviews == null || journals == null) throw new IllegalArgumentException("Missing batch storage");
        Files.createDirectories(directory);
        if (!Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)) throw new IOException("Invalid batch directory");
        this.directory = directory; this.reviews = reviews; this.journals = journals;
        this.beforeDurabilitySync = java.util.Objects.requireNonNull(beforeDurabilitySync);
    }
    private static void id(String value) {
        if (value == null || !value.matches("[a-f0-9]{32}")) throw new IllegalArgumentException("Invalid batch or review ID");
    }
    private static void token(String value) {
        if (value == null || !value.matches("[a-f0-9]{64}")) throw new IllegalArgumentException("Invalid review token");
    }
    private Path path(String id, String suffix) { id(id); return directory.resolve(id + suffix); }
    private Guard acquire(String id) throws IOException {
        FileChannel channel = FileChannel.open(path(id, ".lock"), StandardOpenOption.CREATE, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS);
        try {
            FileLock lock = channel.tryLock();
            if (lock == null) throw new IOException("Another operation is using this batch");
            return new Guard(channel, lock);
        } catch (OverlappingFileLockException busy) {
            channel.close(); throw new IOException("Another operation is using this batch", busy);
        } catch (IOException | RuntimeException failure) { channel.close(); throw failure; }
    }

    private boolean hasEvidence(String batchId) throws IOException {
        id(batchId);
        try (java.nio.file.DirectoryStream<Path> files = Files.newDirectoryStream(directory, batchId + ".*")) {
            for (Path file : files) if (!file.getFileName().toString().equals(batchId + ".lock")) return true;
            return false;
        }
    }
    private static byte[] hash(byte[] input) throws Exception { return MessageDigest.getInstance("SHA-256").digest(input); }
    private static String hex(byte[] bytes) {
        StringBuilder value = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) value.append(String.format(java.util.Locale.ROOT, "%02x", b & 255));
        return value.toString();
    }
    private static byte[] unhex(String value) {
        token(value); byte[] bytes = new byte[32];
        for (int i = 0; i < bytes.length; i++) bytes[i] = (byte) Integer.parseInt(value.substring(i * 2, i * 2 + 2), 16);
        return bytes;
    }
    private static byte[] encode(String batchId, List<Entry> entries) throws Exception {
        id(batchId);
        if (entries == null || entries.isEmpty() || entries.size() > MAX_ITEMS) throw new IllegalArgumentException("Invalid batch size");
        ByteArrayOutputStream bytes = new ByteArrayOutputStream(); Set<String> unique = new HashSet<>();
        try (DataOutputStream out = new DataOutputStream(bytes)) {
            out.writeInt(MAGIC); out.writeInt(VERSION); out.write(batchId.getBytes(StandardCharsets.US_ASCII)); out.writeInt(entries.size());
            for (Entry entry : entries) {
                if (entry == null) throw new IllegalArgumentException("Missing batch entry");
                id(entry.reviewId); token(entry.reviewToken);
                if (!unique.add(entry.reviewId)) throw new IllegalArgumentException("Duplicate draft in batch");
                out.write(entry.reviewId.getBytes(StandardCharsets.US_ASCII)); out.write(unhex(entry.reviewToken));
            }
        }
        byte[] body = bytes.toByteArray(); bytes.write(hash(body));
        if (bytes.size() > MAX_BYTES) throw new IOException("Batch plan too large");
        return bytes.toByteArray();
    }
    private static byte[] readBounded(Path file) throws IOException {
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) throw new IOException("Batch record unavailable");
        try (InputStream input = Files.newInputStream(file, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS);
             ByteArrayOutputStream output = new ByteArrayOutputStream()) {
            byte[] buffer = new byte[4096]; int count;
            while ((count = input.read(buffer)) != -1) {
                if (count > MAX_BYTES - output.size()) throw new IOException("Batch record too large");
                output.write(buffer, 0, count);
            }
            return output.toByteArray();
        }
    }
    private static Plan decode(String expectedId, byte[] encoded) throws Exception {
        id(expectedId);
        if (encoded.length < 108 || encoded.length > MAX_BYTES) throw new IOException("Invalid batch record size");
        byte[] body = Arrays.copyOf(encoded, encoded.length - 32), checksum = Arrays.copyOfRange(encoded, encoded.length - 32, encoded.length);
        if (!MessageDigest.isEqual(checksum, hash(body))) throw new IOException("Batch checksum differs");
        try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(body))) {
            if (in.readInt() != MAGIC || in.readInt() != VERSION) throw new IOException("Unsupported batch record");
            byte[] bytes = new byte[32]; in.readFully(bytes);
            if (!expectedId.equals(new String(bytes, StandardCharsets.US_ASCII))) throw new IOException("Batch identity differs");
            int count = in.readInt(); if (count < 1 || count > MAX_ITEMS || in.available() != count * 64) throw new IOException("Invalid batch size");
            List<Entry> entries = new ArrayList<>(); Set<String> unique = new HashSet<>();
            for (int i = 0; i < count; i++) {
                byte[] review = new byte[32], value = new byte[32]; in.readFully(review); in.readFully(value);
                String reviewId = new String(review, StandardCharsets.US_ASCII); id(reviewId);
                if (!unique.add(reviewId)) throw new IOException("Duplicate batch entry");
                entries.add(new Entry(reviewId, hex(value)));
            }
            return new Plan(expectedId, hex(hash(encoded)), entries);
        } catch (IllegalArgumentException invalid) { throw new IOException("Invalid batch entry", invalid); }
    }
    private void createAtomic(EditJournalStore.OperationGuard operation, Path target, byte[] encoded) throws Exception {
        journals.requireNoTimestampEvidence(operation);
        try { Files.readAttributes(target, java.nio.file.attribute.BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS); throw new java.nio.file.FileAlreadyExistsException(target.toString()); }
        catch (java.nio.file.NoSuchFileException missing) { /* Create only when absent. */ }
        Path partial = directory.resolve(target.getFileName().toString() + "." + java.util.UUID.randomUUID().toString().replace("-", "") + ".partial");
        try (FileChannel out = FileChannel.open(partial, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)) {
            ByteBuffer data = ByteBuffer.wrap(encoded);
            while (data.hasRemaining()) { if (Thread.currentThread().isInterrupted()) throw new InterruptedException("Batch preparation cancelled"); out.write(data); }
            if (Thread.currentThread().isInterrupted()) throw new InterruptedException("Batch preparation cancelled");
            out.force(true);
        }
        if (Thread.currentThread().isInterrupted()) throw new InterruptedException("Batch preparation cancelled");
        journals.requireNoTimestampEvidence(operation);
        Files.move(partial, target, StandardCopyOption.ATOMIC_MOVE);
        if (!Arrays.equals(encoded, readBounded(target))) throw new IOException("Batch record readback differs");
    }
    private List<EditJournalStore.Guard> lockItems(List<String> ids) throws Exception {
        List<String> ordered = new ArrayList<>(ids); Collections.sort(ordered);
        List<EditJournalStore.Guard> guards = new ArrayList<>();
        try { for (String item : ordered) guards.add(journals.acquire(item)); return guards; }
        catch (Exception failed) { closeItems(guards); throw failed; }
    }
    private static void closeItems(List<EditJournalStore.Guard> guards) throws IOException {
        IOException error = null;
        for (int i = guards.size() - 1; i >= 0; i--) try { guards.get(i).close(); } catch (IOException failed) { if (error == null) error = failed; }
        if (error != null) throw error;
    }
    private List<Entry> current(List<String> ids) throws Exception {
        List<Entry> result = new ArrayList<>(); Set<String> uris = new HashSet<>();
        for (String item : ids) {
            if (Thread.currentThread().isInterrupted()) throw new InterruptedException("Batch preparation cancelled");
            if (journals.hasEvidence(item)) throw new IOException("A photo already has a write record");
            PreparedDraftReview review = reviews.read(item);
            if (!uris.add(review.source.sourceUri)) throw new IOException("A photo appears more than once");
            result.add(new Entry(item, SafePhotoWriter.confirmationToken(review)));
        }
        return result;
    }
    private static List<String> validateReviewIds(String batchId, List<String> reviewIds) {
        id(batchId);
        if (reviewIds == null || reviewIds.isEmpty() || reviewIds.size() > MAX_ITEMS) throw new IllegalArgumentException("Invalid batch size");
        List<String> ids = new ArrayList<>(reviewIds); Set<String> unique = new HashSet<>();
        for (String item : ids) { id(item); if (!unique.add(item)) throw new IllegalArgumentException("Duplicate draft in batch"); }
        return ids;
    }

    Plan create(String batchId, List<String> reviewIds) throws Exception {
        List<String> ids = validateReviewIds(batchId, reviewIds);
        try (EditJournalStore.OperationGuard operation = journals.acquireOperation()) {
            return createWithValidatedInputs(operation, batchId, ids);
        }
    }

    Plan createWithinOperation(EditJournalStore.OperationGuard operation, String batchId, List<String> reviewIds) throws Exception {
        return createWithValidatedInputs(operation, batchId, validateReviewIds(batchId, reviewIds));
    }

    private Plan createWithValidatedInputs(EditJournalStore.OperationGuard operation, String batchId, List<String> ids) throws Exception {
        journals.requireNoTimestampEvidence(operation);
        try (Guard batch = acquire(batchId)) {
            if (hasEvidence(batchId)) throw new IOException("Batch ID already has records");
            List<EditJournalStore.Guard> guards = lockItems(ids);
            try {
                journals.requireOperation(operation);
                byte[] encoded = encode(batchId, current(ids));
                createAtomic(operation, path(batchId, ".batch"), encoded);
                return decode(batchId, encoded);
            } finally { closeItems(guards); }
        }
    }
    Plan read(String batchId) throws Exception { return decode(batchId, readBounded(path(batchId, ".batch"))); }
    /** IDs only; callers must independently validate each confirmation and plan. */
    List<String> confirmedIds() throws IOException {
        List<String> ids = new ArrayList<>();
        try (java.nio.file.DirectoryStream<Path> files = Files.newDirectoryStream(directory, "*.confirmed")) {
            for (Path file : files) {
                if (Thread.currentThread().isInterrupted()) throw new IOException("Batch listing interrupted");
                String name = file.getFileName().toString();
                if (!name.matches("[a-f0-9]{32}\\.confirmed")) continue;
                if (ids.size() >= 4096) throw new IOException("Too many batch records to list safely");
                ids.add(name.substring(0, 32));
            }
        }
        Collections.sort(ids); return ids;
    }
    private static byte[] approval(Plan plan) throws Exception {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (DataOutputStream out = new DataOutputStream(bytes)) {
            out.writeInt(APPROVAL_MAGIC); out.writeInt(VERSION); out.write(plan.id.getBytes(StandardCharsets.US_ASCII)); out.write(unhex(plan.token));
        }
        byte[] body = bytes.toByteArray(); bytes.write(hash(body)); return bytes.toByteArray();
    }
    private Plan readReviewedPlan(String batchId, String reviewedToken) throws Exception {
        Plan plan = read(batchId);
        if (!plan.token.equals(reviewedToken)) throw new IOException("Reviewed batch changed");
        return plan;
    }

    private void confirmLocked(EditJournalStore.OperationGuard operation, Plan plan) throws Exception {
        List<String> ids = new ArrayList<>();
        for (Entry entry : plan.entries) ids.add(entry.reviewId);
        List<EditJournalStore.Guard> guards = lockItems(ids);
        try {
            journals.requireOperation(operation);
            List<Entry> currentEntries = current(ids);
            for (int i = 0; i < currentEntries.size(); i++) {
                if (!plan.entries.get(i).reviewToken.equals(currentEntries.get(i).reviewToken))
                    throw new IOException("Reviewed draft changed");
            }
            createAtomic(operation, path(plan.id, ".confirmed"), approval(plan));
        } finally { closeItems(guards); }
    }

    void confirm(String batchId, String reviewedToken) throws Exception {
        id(batchId); token(reviewedToken);
        try (EditJournalStore.OperationGuard operation = journals.acquireOperation()) {
            journals.requireNoTimestampEvidence(operation);
            journals.syncForEffect(operation);
            try (Guard batch = acquire(batchId)) {
                confirmLocked(operation, readReviewedPlan(batchId, reviewedToken));
            }
        }
    }

    /** Confirm a fresh review, or verify an existing confirmation for an explicitly reviewed retry. */
    void confirmOrResume(String batchId, String reviewedToken) throws Exception {
        id(batchId); token(reviewedToken);
        try (EditJournalStore.OperationGuard operation = journals.acquireOperation()) {
            journals.requireNoTimestampEvidence(operation);
            journals.syncForEffect(operation);
            try (Guard batch = acquire(batchId)) {
                Plan plan = readReviewedPlan(batchId, reviewedToken);
                try {
                    Files.readAttributes(path(batchId, ".confirmed"), java.nio.file.attribute.BasicFileAttributes.class,
                        LinkOption.NOFOLLOW_LINKS);
                } catch (java.nio.file.NoSuchFileException missing) {
                    confirmLocked(operation, plan);
                    return;
                }
                requireConfirmation(plan);
                journals.requireNoTimestampEvidence(operation);
            }
        }
    }

    private void requireConfirmation(Plan plan) throws Exception {
        if (!MessageDigest.isEqual(approval(plan), readBounded(path(plan.id, ".confirmed"))))
            throw new IOException("Batch confirmation differs");
    }

    interface ConfirmedWork<T> { T run(Plan plan) throws Exception; }
    interface OperationConfirmedWork<T> {
        T run(EditJournalStore.OperationGuard operation, Plan plan) throws Exception;
    }
    <T> T withConfirmed(String batchId, ConfirmedWork<T> work) throws Exception {
        if (work == null) throw new IllegalArgumentException("Missing confirmed work");
        return withConfirmedOperation(batchId, (operation, plan) -> work.run(plan));
    }
    /** Runs confirmed work under the operation lock followed by the batch lock. */
    <T> T withConfirmedOperation(String batchId, OperationConfirmedWork<T> work) throws Exception {
        return withConfirmedOperation(batchId, work, false);
    }

    /** Only execution needs to stabilize the confirmation before it records an attempt or opens a source. */
    <T> T withDurableConfirmedOperation(String batchId, OperationConfirmedWork<T> work) throws Exception {
        return withConfirmedOperation(batchId, work, true);
    }

    private <T> T withConfirmedOperation(String batchId, OperationConfirmedWork<T> work, boolean durable) throws Exception {
        if (work == null) throw new IllegalArgumentException("Missing confirmed work");
        try (EditJournalStore.OperationGuard operation = journals.acquireOperation(); Guard batch = acquire(batchId)) {
            byte[] encoded = readBounded(path(batchId, ".batch"));
            Plan plan = decode(batchId, encoded);
            requireConfirmation(plan);
            journals.requireOperation(operation);
            if (durable) {
                Path root = directory.toAbsolutePath().getParent();
                journals.requireNoTimestampEvidence(operation);
                ConfirmedBatchPlanDurability.sync(directory, plan.id, encoded, approval(plan), () -> {
                    if (!batch.lock.isValid()) throw new IOException("Batch lock is unavailable");
                    journals.requireOperation(root, operation);
                }, beforeDurabilitySync);
                journals.requireNoTimestampEvidence(operation);
            }
            return work.run(operation, plan);
        }
    }
    Plan readConfirmed(String batchId) throws Exception { return withConfirmed(batchId, plan -> plan); }
}
