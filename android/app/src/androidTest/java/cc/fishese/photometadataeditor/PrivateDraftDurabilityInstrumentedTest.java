package cc.fishese.photometadataeditor;

import android.graphics.Bitmap;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;

import static org.junit.Assert.*;

@RunWith(AndroidJUnit4.class)
public class PrivateDraftDurabilityInstrumentedTest {
    private static final String ID = "0123456789abcdef0123456789abcdef";
    private static final String OTHER_ID = "fedcba9876543210fedcba9876543210";
    private byte[] originalJpeg, stagedJpeg;
    private Path sandbox, data, files, root;
    private EditJournalStore journals;
    private DraftReviewStore reviews;
    private VerifiedBackupStore backups;
    private BackupCheckpointStore checkpoints;
    private PreparedDraftReview reviewed;
    private byte[] reviewBytes;

    @Before public void createFixture() throws Exception {
        originalJpeg = jpeg(0xff336699);
        stagedJpeg = jpeg(0xffcc9966);
        assertFalse(Arrays.equals(originalJpeg, stagedJpeg));
        Path cache = InstrumentationRegistry.getInstrumentation().getTargetContext().getCacheDir().toPath().toRealPath();
        sandbox = Files.createTempDirectory(cache, "pme-private-durability-");
        data = Files.createDirectory(sandbox.resolve("application"));
        files = Files.createDirectory(data.resolve("files"));
        root = Files.createDirectory(files.resolve("private-draft-reviews"));
        populateDraft();
    }

    private void populateDraft() throws Exception {
        for (String directory : Arrays.asList("backups", "checkpoints", "plans", "reviews", "stages")) {
            Files.createDirectory(root.resolve(directory));
        }
        BackupPlanStore plans = new BackupPlanStore(root.resolve("plans"));
        backups = new VerifiedBackupStore(root.resolve("backups"));
        checkpoints = new BackupCheckpointStore(root.resolve("checkpoints"), new BackupPreparation(plans, backups));
        BackupPlanStore.Plan plan = new BackupPlanStore.Plan(ID, "content://test/private-photo", "test.jpg", originalJpeg.length, 0, hash(originalJpeg));
        CaptureTimePlan time = CaptureTimePlan.create("2024:05:12 12:00:00", null, 1, "UTC", true, 0);
        PreparedDraftReview expected = PreparedDraftReview.restore(plan, time, null, "Caption", OTHER_ID, stagedJpeg.length, hash(stagedJpeg),
            StagedDescriptionVerifier.Status.MATCHES_DRAFT, java.util.Collections.emptyList(), root.resolve("stages"), checkpoints);
        reviewBytes = DraftReviewStore.encode(expected);
        Files.write(artifact("backups", ".data"), originalJpeg);
        Files.write(artifact("backups", ".record"), VerifiedBackupStore.recordBytes(plan.size, plan.sha256));
        Files.write(artifact("checkpoints", ".ready"), BackupCheckpointStore.bytes(plan));
        Files.write(artifact("plans", ".plan"), BackupPlanStore.encode(plan));
        Files.write(artifact("reviews", ".review"), reviewBytes);
        Files.write(artifact("stages", ".reference.jpg"), originalJpeg);
        Files.write(artifact("stages", ".description.jpg"), stagedJpeg);
        journals = new EditJournalStore(root.resolve("journals"));
        reviews = new DraftReviewStore(root.resolve("reviews"), root.resolve("stages"), plans, checkpoints);
        reviewed = reviews.read(ID);
    }

    @After public void removeFixture() throws IOException {
        if (sandbox != null) removeTestTree(sandbox);
    }

    private static void removeTestTree(Path tree) throws IOException {
        try (Stream<Path> paths = Files.walk(tree)) {
            for (Path path : paths.sorted(Comparator.reverseOrder()).collect(Collectors.toList())) Files.delete(path);
        }
    }

    @Test public void writeForcesExactFilesThenDirectoriesAndAncestors() throws Exception {
        List<Path> order = new ArrayList<>();
        sync(PrivateDraftDurability.Mode.WRITE, order::add);
        assertEquals(writeOrder(), order);
        assertArrayEquals(originalJpeg, Files.readAllBytes(artifact("backups", ".data")));
        assertFalse(journals.hasEvidence(ID));
    }

    @Test public void restoreSucceedsWithoutStageNamespace() throws Exception {
        Files.delete(artifact("stages", ".description.jpg"));
        Files.delete(artifact("stages", ".reference.jpg"));
        Files.delete(root.resolve("stages"));
        List<Path> order = new ArrayList<>();
        sync(PrivateDraftDurability.Mode.RESTORE, order::add);
        List<Path> expected = writeOrder();
        expected.removeIf(path -> path.startsWith(root.resolve("stages")));
        assertEquals(expected, order);
        expectIo(() -> sync(PrivateDraftDurability.Mode.WRITE, path -> {}));
        assertFalse(Files.exists(root.resolve("stages")));
    }

    @Test public void syncFailureAtEachStepRetainsEvidenceAndAllowsExplicitRetry() throws Exception {
        for (Path failure : writeOrder()) {
            IOException injected = new IOException("Injected sync failure");
            IOException actual = expectIo(() -> sync(PrivateDraftDurability.Mode.WRITE, path -> {
                if (path.equals(failure)) throw injected;
            }));
            assertSame(injected, actual);
            assertArrayEquals(originalJpeg, Files.readAllBytes(artifact("backups", ".data")));
            assertArrayEquals(reviewBytes, Files.readAllBytes(artifact("reviews", ".review")));
            assertFalse(journals.hasEvidence(ID));
        }
        sync(PrivateDraftDurability.Mode.WRITE, path -> {});
    }

    @Test public void missingAndSameLengthCorruptFilesStayUnchangedForReview() throws Exception {
        Path review = artifact("reviews", ".review");
        byte[] corrupt = reviewBytes.clone();
        corrupt[0] ^= 1;
        Files.write(review, corrupt);
        expectIo(() -> sync(PrivateDraftDurability.Mode.RESTORE, path -> {}));
        assertArrayEquals(corrupt, Files.readAllBytes(review));
        Files.write(review, reviewBytes);
        Path backup = artifact("backups", ".data");
        Files.delete(backup);
        expectIo(() -> sync(PrivateDraftDurability.Mode.RESTORE, path -> {}));
        assertFalse(Files.exists(backup));
    }

    @Test public void replacementDuringSyncRejectsBothNamespaceAndAlreadyVerifiedFile() throws Exception {
        Path original = artifact("backups", ".data");
        expectIo(() -> sync(PrivateDraftDurability.Mode.WRITE, path -> {
            if (path.equals(data)) {
                Files.move(original, original.resolveSibling("retained-original"));
                Files.write(original, originalJpeg);
            }
        }));
        sync(PrivateDraftDurability.Mode.WRITE, path -> {});

        Path stages = root.resolve("stages");
        expectIo(() -> sync(PrivateDraftDurability.Mode.WRITE, path -> {
            if (path.equals(stages)) {
                Files.move(stages, root.resolve("retained-stages"));
                Files.createDirectory(stages);
            }
        }));
        assertArrayEquals(stagedJpeg, Files.readAllBytes(root.resolve("retained-stages").resolve(ID + ".description.jpg")));
    }

    @Test public void wrongGuardOrRootBailsBeforeAnySync() throws Exception {
        List<Path> visited = new ArrayList<>();
        try (EditJournalStore.OperationGuard operation = journals.acquireOperation();
             EditJournalStore.Guard photo = journals.acquire(OTHER_ID)) {
            expectIo(() -> PrivateDraftDurability.sync(files, root, journals, operation, photo,
                reviewed, PrivateDraftDurability.Mode.WRITE, visited::add));
        }
        try (EditJournalStore.OperationGuard operation = journals.acquireOperation();
             EditJournalStore.Guard photo = journals.acquire(ID)) {
            Path otherRoot = Files.createDirectory(files.resolve("wrong-root"));
            expectIo(() -> PrivateDraftDurability.sync(files, otherRoot, journals, operation, photo,
                reviewed, PrivateDraftDurability.Mode.WRITE, visited::add));
        }
        assertTrue(visited.isEmpty());
    }

    @Test public void replacedRootStopsBeforeSyncingItsParent() throws Exception {
        List<Path> visited = new ArrayList<>();
        Path retained = files.resolve("retained-drafts");
        expectIo(() -> sync(PrivateDraftDurability.Mode.WRITE, path -> {
            visited.add(path);
            if (path.equals(root)) {
                Files.move(root, retained);
                Files.createDirectory(root);
            }
        }));
        assertFalse(visited.contains(files));
        assertArrayEquals(originalJpeg, Files.readAllBytes(retained.resolve("backups").resolve(ID + ".data")));
    }

    @Test public void realAppFilesDirectorySupportsWriteBarrier() throws Exception {
        files = InstrumentationRegistry.getInstrumentation().getTargetContext().getFilesDir().toPath();
        root = Files.createTempDirectory(files, "pme-private-durability-").toRealPath();
        try {
            files = root.getParent();
            populateDraft();
            try (EditJournalStore.OperationGuard operation = journals.acquireOperation();
                 EditJournalStore.Guard guard = journals.acquire(ID)) {
                journals.syncPrivateDraftForEffect(operation, guard, reviewed, PrivateDraftDurability.Mode.WRITE);
            }
            assertFalse(journals.hasEvidence(ID));
        } finally { removeTestTree(root); }
    }

    @Test public void interruptionBeforeSyncRetainsExistingEvidence() throws Exception {
        try {
            sync(PrivateDraftDurability.Mode.WRITE, path -> {
                if (path.equals(root)) Thread.currentThread().interrupt();
            });
            fail("Expected a durability interruption");
        } catch (InterruptedException expected) {
            assertTrue(Thread.currentThread().isInterrupted());
        } finally { Thread.interrupted(); }
        assertArrayEquals(originalJpeg, Files.readAllBytes(artifact("backups", ".data")));
        assertFalse(journals.hasEvidence(ID));
    }

    @Test public void writeDurabilityFailureLeavesSourceAndJournalUntouchedThenRetryCommits() throws Exception {
        LocalSource source = new LocalSource();
        IOException failure = new IOException("Injected pre-write root sync failure");
        EditJournalStore failing = EditJournalStore.withPrivateDraftSyncProbeForTest(root.resolve("journals"), path -> {
            if (path.equals(root)) throw failure;
        });
        String token = SafePhotoWriter.confirmationToken(reviewed);
        SafePhotoWriter writer = new SafePhotoWriter(root.resolve("stages"), reviews, failing);

        assertSame(failure, expectIo(() -> writer.apply(ID, source, token)));
        assertEquals(0, source.updateOpens);
        assertEquals(0, source.originalOpens);
        assertFalse(failing.hasEvidence(ID));
        assertArrayEquals(originalJpeg, Files.readAllBytes(source.file));
        assertArrayEquals(originalJpeg, Files.readAllBytes(artifact("backups", ".data")));
        assertArrayEquals(reviewBytes, Files.readAllBytes(artifact("reviews", ".review")));

        assertEquals(SafePhotoWriter.Result.COMMITTED, new SafePhotoWriter(root.resolve("stages"), reviews, journals).apply(ID, source, token));
        assertEquals(1, source.truncations);
        assertArrayEquals(stagedJpeg, Files.readAllBytes(source.file));
    }

    @Test public void restoreDurabilityFailureLeavesCommittedSourceAndBackupThenRetryRestoresWithoutStages() throws Exception {
        LocalSource source = committedSource();
        Files.delete(artifact("stages", ".reference.jpg"));
        Files.delete(artifact("stages", ".description.jpg"));
        Files.delete(root.resolve("stages"));
        IOException failure = new IOException("Injected pre-restore backup sync failure");
        EditJournalStore failing = EditJournalStore.withPrivateDraftSyncProbeForTest(root.resolve("journals"), path -> {
            if (path.equals(artifact("backups", ".data"))) throw failure;
        });
        PhotoWriteRecovery recovery = new PhotoWriteRecovery(reviews, failing, backups);
        PhotoWriteRecovery.Observation observation = recovery.inspect(ID, source);
        assertEquals(EditJournalStore.State.COMMITTED, observation.state);
        int opens = source.updateOpens;

        assertSame(failure, expectIo(() -> recovery.restore(ID, source, observation)));
        assertEquals(opens, source.updateOpens);
        assertArrayEquals(stagedJpeg, Files.readAllBytes(source.file));
        assertArrayEquals(originalJpeg, Files.readAllBytes(artifact("backups", ".data")));
        try (EditJournalStore.Guard guard = failing.acquire(ID)) {
            assertEquals(EditJournalStore.State.COMMITTED, failing.read(guard, reviewed).last());
        }

        new PhotoWriteRecovery(reviews, journals, backups).restore(ID, source, observation);
        assertEquals(2, source.truncations);
        assertArrayEquals(originalJpeg, Files.readAllBytes(source.file));
    }

    @Test public void alreadyOriginalRestoreStartedStillRunsBarrierWithoutTruncatingOnRetry() throws Exception {
        LocalSource source = committedSource();
        try (EditJournalStore.OperationGuard operation = journals.acquireOperation();
             EditJournalStore.Guard guard = journals.acquire(ID)) {
            journals.append(operation, guard, reviewed, EditJournalStore.State.RESTORE_STARTED);
        }
        Files.write(source.file, originalJpeg);
        IOException failure = new IOException("Injected pre-restore parent sync failure");
        EditJournalStore failing = EditJournalStore.withPrivateDraftSyncProbeForTest(root.resolve("journals"), path -> {
            if (path.equals(files)) throw failure;
        });
        PhotoWriteRecovery recovery = new PhotoWriteRecovery(reviews, failing, backups);
        PhotoWriteRecovery.Observation observation = recovery.inspect(ID, source);
        assertEquals(EditJournalStore.State.RESTORE_STARTED, observation.state);
        int opens = source.updateOpens;

        assertSame(failure, expectIo(() -> recovery.restore(ID, source, observation)));
        assertEquals(opens, source.updateOpens);
        assertArrayEquals(originalJpeg, Files.readAllBytes(source.file));

        new PhotoWriteRecovery(reviews, journals, backups).restore(ID, source, observation);
        assertEquals(1, source.truncations);
        assertArrayEquals(originalJpeg, Files.readAllBytes(source.file));
    }

    @Test public void mismatchedStageAndBackupStoresFailBeforeUpdate() throws Exception {
        LocalSource source = new LocalSource();
        Path otherStages = Files.createDirectory(files.resolve("other-stages"));
        Files.write(otherStages.resolve(ID + ".description.jpg"), stagedJpeg);
        String token = SafePhotoWriter.confirmationToken(reviewed);
        expectIo(() -> new SafePhotoWriter(otherStages, reviews, journals).apply(ID, source, token));
        assertEquals(0, source.updateOpens);
        assertFalse(journals.hasEvidence(ID));
        assertArrayEquals(originalJpeg, Files.readAllBytes(source.file));

        new SafePhotoWriter(root.resolve("stages"), reviews, journals).apply(ID, source, token);
        PhotoWriteRecovery.Observation observation = new PhotoWriteRecovery(reviews, journals, backups).inspect(ID, source);
        int opens = source.updateOpens;
        Path otherBackups = Files.createDirectory(files.resolve("other-backups"));
        Files.write(otherBackups.resolve(ID + ".data"), originalJpeg);
        PhotoWriteRecovery other = new PhotoWriteRecovery(reviews, journals, new VerifiedBackupStore(otherBackups));
        expectIo(() -> other.restore(ID, source, observation));
        assertEquals(opens, source.updateOpens);
        assertArrayEquals(stagedJpeg, Files.readAllBytes(source.file));
    }

    @Test public void noChangeKeepsReadOnlySourceCheckAndSkipsPrivateDurabilityBarrier() throws Exception {
        LocalSource source = new LocalSource();
        PreparedDraftReview noChange = PreparedDraftReview.restore(reviewed.source, reviewed.time, reviewed.gps,
            reviewed.description, reviewed.jobId, originalJpeg.length, hash(originalJpeg),
            StagedDescriptionVerifier.Status.NO_CHANGE, java.util.Collections.emptyList(), root.resolve("stages"), checkpoints);
        Files.write(artifact("stages", ".description.jpg"), originalJpeg);
        Files.write(artifact("reviews", ".review"), DraftReviewStore.encode(noChange));
        EditJournalStore failing = EditJournalStore.withPrivateDraftSyncProbeForTest(root.resolve("journals"), path -> {
            throw new IOException("No-change must not reach this probe");
        });
        SafePhotoWriter writer = new SafePhotoWriter(root.resolve("stages"), reviews, failing);
        assertEquals(SafePhotoWriter.Result.NO_CHANGE, writer.apply(ID, source, SafePhotoWriter.confirmationToken(noChange)));
        assertTrue(source.originalOpens > 0);
        assertEquals(0, source.updateOpens);
        assertFalse(journals.hasEvidence(ID));
        assertArrayEquals(originalJpeg, Files.readAllBytes(source.file));
    }

    private LocalSource committedSource() throws Exception {
        LocalSource source = new LocalSource();
        SafePhotoWriter writer = new SafePhotoWriter(root.resolve("stages"), reviews, journals);
        assertEquals(SafePhotoWriter.Result.COMMITTED, writer.apply(ID, source, SafePhotoWriter.confirmationToken(reviewed)));
        return source;
    }

    private final class LocalSource implements MutablePhotoSource {
        final Path file = data.resolve("synthetic-source.jpg");
        int originalOpens, updateOpens, truncations;

        LocalSource() throws IOException { Files.write(file, originalJpeg); }
        @Override public String uri() { return reviewed.source.sourceUri; }
        @Override public String name() { return reviewed.source.sourceName; }
        @Override public OriginalBackupPreparer.Hints hints() throws IOException {
            return new OriginalBackupPreparer.Hints(Files.size(file), reviewed.source.modified);
        }
        @Override public OriginalBackupPreparer.Opened openOriginal() throws IOException {
            originalOpens++;
            long size = Files.size(file);
            InputStream input = Files.newInputStream(file);
            return new OriginalBackupPreparer.Opened() {
                @Override public long size() { return size; }
                @Override public InputStream stream() { return input; }
                @Override public void close() throws IOException { input.close(); }
            };
        }
        @Override public UpdateSession openForUpdate() {
            updateOpens++;
            return new UpdateSession() {
                @Override public long size() throws IOException { return Files.size(file); }
                @Override public InputStream openRead() throws IOException { return Files.newInputStream(file); }
                @Override public OutputStream openTruncated() throws IOException {
                    truncations++;
                    return Files.newOutputStream(file, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING);
                }
                @Override public void sync() throws IOException {
                    try (FileChannel channel = FileChannel.open(file, StandardOpenOption.WRITE)) { channel.force(true); }
                }
                @Override public void close() {}
            };
        }
    }

    private void sync(PrivateDraftDurability.Mode mode, PrivateDraftDurability.BeforeSync probe) throws Exception {
        try (EditJournalStore.OperationGuard operation = journals.acquireOperation(); EditJournalStore.Guard photo = journals.acquire(ID)) {
            PrivateDraftDurability.sync(files, root, journals, operation, photo, reviewed, mode, probe);
        }
    }

    private Path artifact(String directory, String suffix) {
        return root.resolve(directory).resolve(ID + suffix);
    }

    private List<Path> writeOrder() {
        return new ArrayList<>(Arrays.asList(artifact("backups", ".data"), artifact("backups", ".record"), artifact("checkpoints", ".ready"),
            artifact("plans", ".plan"), artifact("reviews", ".review"), artifact("stages", ".reference.jpg"), artifact("stages", ".description.jpg"),
            root.resolve("backups"), root.resolve("checkpoints"), root.resolve("plans"), root.resolve("reviews"), root.resolve("stages"),
            root.resolve("journals"), root, files, data));
    }

    private interface Checked { void run() throws Exception; }

    private static IOException expectIo(Checked action) throws Exception {
        try { action.run(); }
        catch (IOException expected) { return expected; }
        throw new AssertionError("Expected an I/O failure");
    }

    private static byte[] jpeg(int color) {
        Bitmap bitmap = Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888);
        try {
            bitmap.eraseColor(color);
            ByteArrayOutputStream jpeg = new ByteArrayOutputStream();
            assertTrue(bitmap.compress(Bitmap.CompressFormat.JPEG, 90, jpeg));
            return jpeg.toByteArray();
        } finally { bitmap.recycle(); }
    }

    private static String hash(byte[] bytes) throws Exception {
        StringBuilder hex = new StringBuilder(64);
        for (byte b : MessageDigest.getInstance("SHA-256").digest(bytes)) hex.append(String.format(Locale.ROOT, "%02x", b & 255));
        return hex.toString();
    }
}
