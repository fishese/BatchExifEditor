package cc.fishese.photometadataeditor;

import android.graphics.Bitmap;
import androidx.exifinterface.media.ExifInterface;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import java.io.ByteArrayOutputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.stream.Stream;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;

import static org.junit.Assert.*;

@RunWith(AndroidJUnit4.class)
public class CommittedHistoryAncestorsInstrumentedTest {
    private static final String ID = "0123456789abcdef0123456789abcdef";
    private Path sandbox, boundary, files, root;
    private FilePhoto source;
    private VerifiedBackupStore backups;
    private DraftReviewStore reviews;
    private EditJournalStore journals;
    private PreparedDraftReview review;
    private PrivateDraftWorkflow workflow;

    @Before public void prepareCommittedDraft() throws Exception {
        Path cache = InstrumentationRegistry.getInstrumentation().getTargetContext().getCacheDir().toPath().toRealPath();
        sandbox = Files.createTempDirectory(cache, "pme-history-ancestors-");
        boundary = Files.createDirectory(sandbox.resolve("application"));
        files = Files.createDirectory(boundary.resolve("files"));
        root = Files.createDirectory(files.resolve("private-draft-reviews"));
        Path image = sandbox.resolve("synthetic.jpg");
        Bitmap bitmap = Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888);
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try {
            assertTrue(bitmap.compress(Bitmap.CompressFormat.JPEG, 90, bytes));
        } finally {
            bitmap.recycle();
        }
        Files.write(image, bytes.toByteArray());
        ExifInterface exif = new ExifInterface(image.toString());
        exif.setAttribute(ExifInterface.TAG_DATETIME_ORIGINAL, "2026:02:24 00:00:05");
        exif.saveAttributes();
        source = new FilePhoto(image);
        long size = Files.size(image);
        String digest;
        try (InputStream input = Files.newInputStream(image)) {
            digest = OriginalStreamDigest.read(input, size);
        }
        BackupPlanStore.Plan plan = new BackupPlanStore.Plan(ID, source.uri(), source.name(), size, 42, digest);
        CaptureTimePlan time = CaptureTimePlan.create("2026:02:24 00:00:05", null, 10, "Asia/Singapore", true, null);
        workflow = new PrivateDraftWorkflow(root);
        review = workflow.prepare(plan, source, time, null, "Caption", "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb",
            PrivateDraftWorkflow.requiredBytes(size));
        BackupPlanStore plans = new BackupPlanStore(root.resolve("plans"));
        backups = new VerifiedBackupStore(root.resolve("backups"));
        BackupCheckpointStore checkpoints = new BackupCheckpointStore(root.resolve("checkpoints"), new BackupPreparation(plans, backups));
        reviews = new DraftReviewStore(root.resolve("reviews"), root.resolve("stages"), plans, checkpoints);
        journals = new EditJournalStore(root.resolve("journals"));
        SafePhotoWriter writer = new SafePhotoWriter(root.resolve("stages"), reviews, journals);
        assertEquals(SafePhotoWriter.Result.COMMITTED, writer.apply(ID, source, SafePhotoWriter.confirmationToken(review)));
    }

    @After public void removeFixture() throws IOException {
        if (sandbox == null) return;
        try (Stream<Path> paths = Files.walk(sandbox)) {
            for (Path path : (Iterable<Path>) paths.sorted(Comparator.reverseOrder())::iterator) Files.delete(path);
        }
    }

    @Test public void publicationAndResumeSyncBottomUpBeforeCleanup() throws Exception {
        Path directory = root.resolve("committed-history");
        Path index = directory.resolve(ID + ".history");
        List<Path> order = List.of(directory, root, files, boundary);
        try (EditJournalStore.OperationGuard operation = journals.acquireOperation();
             EditJournalStore.Guard photo = journals.acquire(ID)) {
            for (int i = 0; i < order.size(); i++) {
                Path failAt = order.get(i);
                IOException failure = new IOException("Injected ancestor sync failure");
                List<Path> attempted = new ArrayList<>();
                CommittedHistoryStore history = probe(path -> {
                    assertTrue(Files.isRegularFile(index));
                    attempted.add(path);
                    if (path.equals(failAt)) throw failure;
                });
                assertSame(failure, assertThrows(IOException.class, () -> history.record(operation, photo, review)));
                assertEquals(order.subList(0, i + 1), attempted);
                assertTrue(review.matchesPrivateCopies());
                assertEquals(EditJournalStore.State.COMMITTED, journals.read(photo, review).last());
            }
            List<Path> attempted = new ArrayList<>();
            probe(attempted::add).record(operation, photo, review);
            assertEquals(order, attempted);
            journals.append(operation, photo, review, EditJournalStore.State.COMMITTED_CLEANUP_STARTED);

            IOException failure = new IOException("Injected resume sync failure");
            CommittedHistoryStore history = probe(path -> {
                if (path.equals(boundary)) throw failure;
            });
            assertSame(failure, assertThrows(IOException.class, () -> history.requireIndexForCleanupResume(operation, photo, review)));
            assertTrue(review.matchesPrivateCopies());
            attempted.clear();
            probe(attempted::add).requireIndexForCleanupResume(operation, photo, review);
            assertEquals(order, attempted);
        }
        finishCleanup(EditJournalStore.State.COMMITTED_CLEANUP_STARTED);
        assertTrue(Files.isRegularFile(index));
    }

    @Test public void replacedAncestorFailsEvenWhenTheDraftAndLocksStayAttached() throws Exception {
        Path detached = boundary.resolve("retired-files");
        CommittedHistoryStore replacing = probe(path -> {
            if (!path.equals(boundary)) return;
            Files.move(files, detached);
            Files.createDirectory(files);
            Files.move(detached.resolve(root.getFileName()), root);
        });
        try (EditJournalStore.OperationGuard operation = journals.acquireOperation();
             EditJournalStore.Guard photo = journals.acquire(ID)) {
            assertThrows(IOException.class, () -> replacing.record(operation, photo, review));
            EditJournalStore.requirePhotoOperation(root, ID, operation, photo);
            assertTrue(review.matchesPrivateCopies());
            assertEquals(EditJournalStore.State.COMMITTED, journals.read(photo, review).last());
            assertTrue(Files.isRegularFile(root.resolve("committed-history").resolve(ID + ".history")));
        }
        PhotoWriteRecovery recovery = new PhotoWriteRecovery(reviews, journals, backups);
        PhotoWriteRecovery.Observation observed = recovery.inspect(ID, source);
        assertThrows(IOException.class, () -> workflow.cleanupCommitted(ID, source, observed));
        assertTrue(review.matchesPrivateCopies());

        Files.move(root, detached.resolve(root.getFileName()));
        Files.delete(files);
        Files.move(detached, files);
        finishCleanup(EditJournalStore.State.COMMITTED);
    }

    @Test public void storeDoesNotCreateMissingDraftAncestors() {
        Path missing = sandbox.resolve("missing");
        assertThrows(IOException.class, () -> new CommittedHistoryStore(missing.resolve("files").resolve(root.getFileName()), reviews, journals, backups));
        assertFalse(Files.exists(missing));
    }

    private CommittedHistoryStore probe(CommittedHistoryStore.BeforeHistorySync beforeSync) throws IOException {
        return CommittedHistoryStore.withHistorySyncProbeForTest(root, reviews, journals, backups, beforeSync);
    }

    private void finishCleanup(EditJournalStore.State expected) throws Exception {
        PhotoWriteRecovery recovery = new PhotoWriteRecovery(reviews, journals, backups);
        PhotoWriteRecovery.Observation observed = recovery.inspect(ID, source);
        assertEquals(expected, observed.state);
        workflow.cleanupCommitted(ID, source, observed);
        assertFalse(backups.hasData(ID));
        assertEquals(EditJournalStore.State.COMMITTED_CLEANED, recovery.inspect(ID, source).state);
    }

    private static final class FilePhoto implements MutablePhotoSource {
        private final Path image;

        FilePhoto(Path image) { this.image = image; }

        @Override public String uri() { return "content://example/synthetic"; }
        @Override public String name() { return "synthetic.jpg"; }

        @Override public OriginalBackupPreparer.Hints hints() throws IOException {
            return new OriginalBackupPreparer.Hints(Files.size(image), 42);
        }

        @Override public OriginalBackupPreparer.Opened openOriginal() throws IOException {
            long size = Files.size(image);
            InputStream stream = Files.newInputStream(image);
            return new OriginalBackupPreparer.Opened() {
                @Override public long size() { return size; }
                @Override public InputStream stream() { return stream; }
                @Override public void close() throws IOException { stream.close(); }
            };
        }

        @Override public UpdateSession openForUpdate() {
            return new UpdateSession() {
                private FileOutputStream output;
                @Override public long size() throws IOException { return Files.size(image); }
                @Override public InputStream openRead() throws IOException { return Files.newInputStream(image); }
                @Override public OutputStream openTruncated() throws IOException {
                    output = new FileOutputStream(image.toFile(), false);
                    return output;
                }
                @Override public void sync() throws IOException { output.getFD().sync(); }
                @Override public void close() throws IOException { if (output != null) output.close(); }
            };
        }
    }
}
