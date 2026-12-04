package cc.fishese.photometadataeditor;

import androidx.exifinterface.media.ExifInterface;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.file.DirectoryStream;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/**
 * Private, checksummed lookup hints created only from a verified committed edit.
 * Index stabilization syncs this directory and its parent links through the
 * app-data directory. The app-data directory itself is provisioned by Android.
 */
final class CommittedHistoryStore {
    private static final int MAGIC = 0x504d4849, VERSION = 1, MAX_BYTES = 131072;
    static final class Entry {
        final String id, reviewToken, codedSha256, originalCaptureTime, originalSubseconds, originalFileName, initialJobId, originalOffset;
        Entry(String id, String reviewToken, String codedSha256, String originalCaptureTime, String originalSubseconds,
              String originalFileName, String initialJobId, String originalOffset) {
            this.id = id; this.reviewToken = reviewToken; this.codedSha256 = codedSha256; this.originalCaptureTime = originalCaptureTime;
            this.originalSubseconds = originalSubseconds; this.originalFileName = originalFileName; this.initialJobId = initialJobId; this.originalOffset = originalOffset;
        }
    }
    private final Path root, stages;
    private static final String HISTORY = "committed-history";

    interface BeforeHistorySync {
        void run(Path directory) throws IOException;
    }

    private final BackupDirectory directory, draftRoot, rootParent, appData;
    private final DraftReviewStore reviews;
    private final EditJournalStore journals;
    private final VerifiedBackupStore backups;
    CommittedHistoryStore(Path root, DraftReviewStore reviews, EditJournalStore journals, VerifiedBackupStore backups) throws IOException {
        this(root, reviews, journals, backups, path -> {});
    }

    static CommittedHistoryStore withDirectorySyncProbeForTest(Path root, DraftReviewStore reviews, EditJournalStore journals,
                                                                VerifiedBackupStore backups, BackupDirectory.BeforeSync probe)
        throws IOException {
        Objects.requireNonNull(probe);
        return new CommittedHistoryStore(root, reviews, journals, backups, path -> {
            if (HISTORY.equals(path.getFileName().toString())) probe.run();
        });
    }

    static CommittedHistoryStore withHistorySyncProbeForTest(Path root, DraftReviewStore reviews, EditJournalStore journals,
                                                              VerifiedBackupStore backups, BeforeHistorySync probe) throws IOException {
        return new CommittedHistoryStore(root, reviews, journals, backups, Objects.requireNonNull(probe));
    }

    private CommittedHistoryStore(Path root, DraftReviewStore reviews, EditJournalStore journals, VerifiedBackupStore backups,
                                  BeforeHistorySync probe) throws IOException {
        if (root == null || reviews == null || journals == null || backups == null) throw new IllegalArgumentException("Missing history storage");
        this.root = root;
        Path absoluteRoot = root.toAbsolutePath();
        Path parent = absoluteRoot.getParent();
        Path boundary = parent == null ? null : parent.getParent();
        if (boundary == null || boundary.getParent() == null) throw new IOException("Missing history storage boundary");
        appData = historyDirectory(boundary, probe);
        rootParent = historyDirectory(parent, probe);
        draftRoot = historyDirectory(absoluteRoot, probe);
        requireChild(appData, rootParent);
        requireChild(rootParent, draftRoot);
        Path historyPath = draftRoot.resolve(HISTORY);
        try {
            Files.createDirectory(historyPath);
        } catch (FileAlreadyExistsException existing) {
            // The existing-only open below still requires a checked directory identity.
        }
        directory = historyDirectory(historyPath, probe);
        requireChild(draftRoot, directory);
        appData.requireAttached();
        rootParent.requireAttached();
        draftRoot.requireAttached();
        this.stages = root.resolve("stages");
        this.reviews = reviews; this.journals = journals; this.backups = backups;
    }
    Path root() { return root; }
    private static BackupDirectory historyDirectory(Path path, BeforeHistorySync probe) throws IOException {
        return BackupDirectory.existingAndroid(path, () -> probe.run(path));
    }

    private static void requireChild(BackupDirectory parent, BackupDirectory child) throws IOException {
        if (!parent.resolve("").equals(child.resolve("").getParent())) throw new IOException("History directory ancestry changed");
    }

    private static void id(String value) {
        if (value == null || !value.matches("[a-f0-9]{32}")) throw new IllegalArgumentException("Invalid history ID");
    }
    private Path path(String value) { id(value); return directory.resolve(value + ".history"); }
    private static void nullable(DataOutputStream out, String value) throws IOException { out.writeBoolean(value != null); if (value != null) out.writeUTF(value); }
    private static String nullable(DataInputStream in) throws IOException { return in.readBoolean() ? in.readUTF() : null; }
    private static byte[] encode(Entry entry) throws Exception {
        id(entry.id);
        if (entry.reviewToken == null || !entry.reviewToken.matches("[a-f0-9]{64}") || entry.codedSha256 == null || !entry.codedSha256.matches("[a-f0-9]{64}")
            || entry.originalCaptureTime == null || !entry.originalCaptureTime.matches("[0-9]{4}:[0-9]{2}:[0-9]{2} [0-9]{2}:[0-9]{2}:[0-9]{2}")
            || entry.originalSubseconds != null && !entry.originalSubseconds.matches("[0-9]{1,9}")
            || entry.originalFileName == null || entry.originalFileName.isEmpty() || entry.initialJobId == null || !entry.initialJobId.matches("[a-f0-9]{32}")
            || entry.originalOffset != null && !FirstEditProvenance.validOffset(entry.originalOffset)) throw new IOException("Invalid committed history");
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (DataOutputStream out = new DataOutputStream(bytes)) {
            out.writeInt(MAGIC); out.writeInt(VERSION); out.writeUTF(entry.id); out.writeUTF(entry.reviewToken); out.writeUTF(entry.codedSha256);
            out.writeUTF(entry.originalCaptureTime); nullable(out, entry.originalSubseconds); out.writeUTF(entry.originalFileName);
            out.writeUTF(entry.initialJobId); nullable(out, entry.originalOffset);
        }
        byte[] body = bytes.toByteArray(); if (body.length > MAX_BYTES - 32) throw new IOException("History record too large");
        bytes.write(MessageDigest.getInstance("SHA-256").digest(body)); return bytes.toByteArray();
    }
    private static byte[] bounded(Path file) throws IOException {
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) throw new IOException("History record unavailable");
        try (InputStream in = Files.newInputStream(file, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
            return bounded(in);
        }
    }

    private static byte[] bounded(InputStream in) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        byte[] buffer = new byte[4096];
        int count;
        while ((count = in.read(buffer)) != -1) {
            if (count > MAX_BYTES - bytes.size()) throw new IOException("History record too large");
            bytes.write(buffer, 0, count);
        }
        return bytes.toByteArray();
    }

    private static Entry decode(String expectedId, byte[] data) throws Exception {
        if (data.length < 40) throw new IOException("Incomplete history record");
        byte[] body = Arrays.copyOf(data, data.length - 32), checksum = Arrays.copyOfRange(data, data.length - 32, data.length);
        if (!MessageDigest.isEqual(checksum, MessageDigest.getInstance("SHA-256").digest(body))) throw new IOException("History checksum differs");
        try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(body))) {
            if (in.readInt() != MAGIC || in.readInt() != VERSION) throw new IOException("Unsupported history record");
            Entry entry = new Entry(in.readUTF(), in.readUTF(), in.readUTF(), in.readUTF(), nullable(in), in.readUTF(), in.readUTF(), nullable(in));
            if (in.available() != 0 || !expectedId.equals(entry.id) || !MessageDigest.isEqual(data, encode(entry))) throw new IOException("History record differs");
            return entry;
        }
    }
    private DraftPreparationCheck requireCommittedReview(EditJournalStore.OperationGuard operation, EditJournalStore.Guard guard,
                                                         PreparedDraftReview review, EditJournalStore.State expectedState) throws Exception {
        journals.requireOperation(root, operation);
        if (review == null) throw new IOException("Missing committed review");
        DraftPreparationCheck held = () -> EditJournalStore.requirePhotoOperation(root, review.source.id, operation, guard);
        held.check();
        journals.requireNoTimestampEvidence(operation);
        journals.syncForEffect(operation);
        if (journals.read(guard, review).last() != expectedState || journals.hasPartial(review.source.id))
            throw new IOException("Committed journal needs review");
        return held;
    }

    void record(EditJournalStore.OperationGuard operation, EditJournalStore.Guard guard, PreparedDraftReview review)
        throws Exception {
        DraftPreparationCheck held = requireCommittedReview(operation, guard, review, EditJournalStore.State.COMMITTED);
        Path target = path(review.source.id);
        if (hasIndex(target)) {
            if (!review.matchesBackup()) throw new IOException("Committed backup needs review");
            try (BackupDirectory.Pin boundary = appData.pin();
                 BackupDirectory.Pin parent = rootParent.pin();
                 BackupDirectory.Pin draft = draftRoot.pin();
                 BackupDirectory.Pin history = directory.pin()) {
                List<BackupDirectory.Pin> pins = Arrays.asList(history, draft, parent, boundary);
                checkStorage(operation, held, pins);
                byte[] existing = bounded(target);
                Entry decoded = decode(review.source.id, existing);
                if (!decoded.reviewToken.equals(SafePhotoWriter.confirmationToken(review))
                    || !decoded.originalCaptureTime.equals(review.time.original)
                    || !Objects.equals(decoded.originalSubseconds, review.time.subseconds))
                    throw new IOException("Existing history differs");
                forceMatchingIndex(target, existing);
                syncIndex(operation, held, pins, target, existing);
            }
            return;
        }
        if (!review.matchesPrivateCopies()) throw new IOException("Committed copies need review");
        String sourceHash, stagedHash;
        held.check();
        try (InputStream original = backups.openData(review.source.id)) { sourceHash = JpegFingerprint.hash(original, true); }
        Path staged = stages.resolve(review.source.id + ".description.jpg");
        held.check();
        try (InputStream input = Files.newInputStream(staged, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) { stagedHash = JpegFingerprint.hash(input, true); }
        if (!sourceHash.equals(stagedHash)) throw new IOException("Committed image data differs");
        String coded = sourceHash.split(" ", 2)[0], layout;
        held.check();
        try (InputStream input = Files.newInputStream(staged, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) { layout = XmpLayoutGuard.inspect(input); }
        if (!"header checked".equals(layout)) throw new IOException("Committed provenance needs review");
        ProvenanceReader.Result provenance;
        held.check();
        try (InputStream input = Files.newInputStream(staged, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
            ExifInterface exif = new ExifInterface(input);
            provenance = ProvenanceReader.inspect(XmpDescriptionReader.decode(exif.getAttributeBytes(ExifInterface.TAG_XMP)));
        }
        boolean missingOriginalBaseline = provenance.baseline == null && review.time.subseconds == null;
        if (!"detected".equals(provenance.state)
            || (!missingOriginalBaseline && (provenance.baseline == null || !provenance.baseline.substring(0, 19).equals(review.time.original)))
            || !Objects.equals(provenance.subseconds, review.time.subseconds)) throw new IOException("Committed baseline needs review");
        Entry entry = new Entry(review.source.id, SafePhotoWriter.confirmationToken(review), coded, review.time.original, review.time.subseconds,
            provenance.originalFileName, provenance.initialJobId, provenance.originalOffset);
        byte[] encoded = encode(entry);
        try (BackupDirectory.Pin boundary = appData.pin();
             BackupDirectory.Pin parent = rootParent.pin();
             BackupDirectory.Pin draft = draftRoot.pin();
             BackupDirectory.Pin history = directory.pin()) {
            List<BackupDirectory.Pin> pins = Arrays.asList(history, draft, parent, boundary);
            checkStorage(operation, held, pins);
            if (hasIndex(target)) {
                forceMatchingIndex(target, encoded);
            } else {
                if (!review.matchesPrivateCopies()) throw new IOException("Committed copies changed");
                Path partial = directory.resolve(entry.id + "." + UUID.randomUUID().toString().replace("-", "") + ".partial");
                checkStorage(operation, held, pins);
                try (FileChannel out = FileChannel.open(partial, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)) {
                    ByteBuffer data = ByteBuffer.wrap(encoded);
                    while (data.hasRemaining()) {
                        if (Thread.currentThread().isInterrupted()) throw new InterruptedException("History write interrupted");
                        out.write(data);
                    }
                    out.force(true);
                }
                checkStorage(operation, held, pins);
                Files.move(partial, target, StandardCopyOption.ATOMIC_MOVE);
            }
            syncIndex(operation, held, pins, target, encoded);
        }
    }

    private static boolean hasIndex(Path target) throws IOException {
        try {
            Files.readAttributes(target, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            return true;
        } catch (NoSuchFileException missing) {
            return false;
        }
    }

    private static void forceMatchingIndex(Path target, byte[] expected) throws IOException {
        if (!Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS)) throw new IOException("History record unavailable");
        try (FileChannel file = FileChannel.open(target, StandardOpenOption.READ, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)) {
            if (!MessageDigest.isEqual(expected, bounded(Channels.newInputStream(file)))) throw new IOException("Existing history differs");
            file.force(true);
        }
    }

    private void checkStorage(EditJournalStore.OperationGuard operation, DraftPreparationCheck held,
                              List<BackupDirectory.Pin> pins) throws Exception {
        held.check();
        journals.requireNoTimestampEvidence(operation);
        for (BackupDirectory.Pin pin : pins) pin.check();
    }

    private void syncIndex(EditJournalStore.OperationGuard operation, DraftPreparationCheck held, List<BackupDirectory.Pin> pins,
                           Path target, byte[] expected) throws Exception {
        for (BackupDirectory.Pin pin : pins) {
            checkStorage(operation, held, pins);
            pin.sync();
        }
        checkStorage(operation, held, pins);
        if (!MessageDigest.isEqual(expected, bounded(target))) throw new IOException("History readback differs");
        checkStorage(operation, held, pins);
    }

    void requireIndexForCleanupResume(EditJournalStore.OperationGuard operation, EditJournalStore.Guard guard,
                                      PreparedDraftReview review) throws Exception {
        DraftPreparationCheck held = requireCommittedReview(operation, guard, review, EditJournalStore.State.COMMITTED_CLEANUP_STARTED);
        Path target = path(review.source.id);
        try (BackupDirectory.Pin boundary = appData.pin();
             BackupDirectory.Pin parent = rootParent.pin();
             BackupDirectory.Pin draft = draftRoot.pin();
             BackupDirectory.Pin history = directory.pin()) {
            List<BackupDirectory.Pin> pins = Arrays.asList(history, draft, parent, boundary);
            checkStorage(operation, held, pins);
            byte[] encoded = bounded(target);
            Entry entry = decode(review.source.id, encoded);
            if (!entry.reviewToken.equals(SafePhotoWriter.confirmationToken(review)) || !entry.originalCaptureTime.equals(review.time.original)
                || !Objects.equals(entry.originalSubseconds, review.time.subseconds)) throw new IOException("History record needs review");
            checkStorage(operation, held, pins);
            forceMatchingIndex(target, encoded);
            syncIndex(operation, held, pins, target, encoded);
        }
    }
    void record(EditJournalStore.OperationGuard operation, String id) throws Exception {
        journals.requireOperation(root, operation);
        try (EditJournalStore.Guard guard = journals.acquire(id)) {
            EditJournalStore.requirePhotoOperation(root, id, operation, guard);
            record(operation, guard, hasIndex(path(id)) ? reviews.readForRecovery(id) : reviews.read(id));
        }
    }
    private List<String> ids(EditJournalStore.OperationGuard operation) throws IOException {
        journals.requireOperation(root, operation);
        List<String> ids = new ArrayList<>();
        directory.requireAttached();
        try (DirectoryStream<Path> files = Files.newDirectoryStream(directory.resolve(""), "*.history")) {
            for (Path file : files) {
                if (Thread.currentThread().isInterrupted()) throw new IOException("History lookup interrupted");
                journals.requireOperation(operation);
                String name = file.getFileName().toString(); if (!name.matches("[a-f0-9]{32}\\.history")) continue;
                if (ids.size() >= 10000) throw new IOException("Too many history records");
                ids.add(name.substring(0, 32));
            }
        }
        directory.requireAttached();
        Collections.sort(ids); return ids;
    }
    List<Entry> find(String codedSha256) throws Exception {
        if (codedSha256 != null && !codedSha256.matches("[a-f0-9]{64}")) throw new IllegalArgumentException("Invalid coded-image digest");
        List<Entry> found = new ArrayList<>();
        try (EditJournalStore.OperationGuard operation = journals.acquireOperation()) {
            journals.requireNoTimestampEvidence(operation);
            for (String id : ids(operation)) {
                if (Thread.currentThread().isInterrupted()) throw new InterruptedException("History lookup cancelled");
                journals.requireOperation(operation);
                try (EditJournalStore.Guard guard = journals.acquire(id)) {
                    EditJournalStore.requirePhotoOperation(root, id, operation, guard);
                    directory.requireAttached();
                    Entry entry = decode(id, bounded(path(id))); PreparedDraftReview review = reviews.readForCleanup(id);
                    if (!entry.reviewToken.equals(SafePhotoWriter.confirmationToken(review)) || journals.hasPartial(id)
                        || !journals.read(guard, review).states.contains(EditJournalStore.State.COMMITTED)) throw new IOException("History record needs review");
                    EditJournalStore.requirePhotoOperation(root, id, operation, guard);
                    directory.requireAttached();
                    if (codedSha256 == null || entry.codedSha256.equals(codedSha256)) found.add(entry);
                }
            }
            journals.requireOperation(root, operation);
        }
        return found;
    }
}