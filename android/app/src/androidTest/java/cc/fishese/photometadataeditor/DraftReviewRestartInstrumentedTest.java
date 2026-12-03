package cc.fishese.photometadataeditor;

import android.graphics.Bitmap;
import androidx.exifinterface.media.ExifInterface;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import org.junit.Test;
import org.junit.runner.RunWith;
import static org.junit.Assert.*;
import static org.junit.Assume.assumeTrue;

@RunWith(AndroidJUnit4.class)
public class DraftReviewRestartInstrumentedTest {
    private String id() {
        String value = InstrumentationRegistry.getArguments().getString("pmeReviewRestartId");
        assumeTrue(value != null && value.matches("[a-f0-9]{32}"));
        return value;
    }
    private Path root(String id) {
        return InstrumentationRegistry.getInstrumentation().getTargetContext().getCacheDir().toPath().resolve("pme-review-restart-" + id);
    }
    private static class Source implements OriginalBackupPreparer.Source {
        final byte[] bytes;
        Source(byte[] bytes) { this.bytes = bytes; }
        public String uri() { return "content://example/synthetic"; }
        public OriginalBackupPreparer.Hints hints() { return new OriginalBackupPreparer.Hints(bytes.length, 42); }
        public OriginalBackupPreparer.Opened openOriginal() {
            InputStream stream = new ByteArrayInputStream(bytes);
            return new OriginalBackupPreparer.Opened() {
                public long size() { return bytes.length; }
                public InputStream stream() { return stream; }
                public void close() throws IOException { stream.close(); }
            };
        }
    }
    private static final class Stores {
        final BackupPlanStore plans;
        final BackupCheckpointStore checkpoints;
        final BackupPreparation preparation;
        final DescriptionStagePreparation stages;
        final DraftReviewStore reviews;
        final VerifiedBackupStore backups;
        final EditJournalStore journals;
        Stores(Path root) throws Exception {
            plans = new BackupPlanStore(root.resolve("plans"));
            backups = new VerifiedBackupStore(root.resolve("backups"));
            preparation = new BackupPreparation(plans, backups);
            checkpoints = new BackupCheckpointStore(root.resolve("checkpoints"), preparation);
            stages = new DescriptionStagePreparation(root.resolve("stages"), backups, checkpoints);
            reviews = new DraftReviewStore(root.resolve("reviews"), root.resolve("stages"), plans, checkpoints);
            journals = new EditJournalStore(root.resolve("journals"));
        }
    }
    private static final class FileSource implements MutablePhotoSource {
        final Path file; final boolean killOnWrite;
        FileSource(Path file, boolean killOnWrite) { this.file = file; this.killOnWrite = killOnWrite; }
        public String uri() { return "content://example/synthetic"; }
        public String name() { return "synthetic.jpg"; }
        public OriginalBackupPreparer.Hints hints() throws Exception { return new OriginalBackupPreparer.Hints(Files.size(file), 42); }
        public OriginalBackupPreparer.Opened openOriginal() throws Exception {
            long size = Files.size(file); InputStream stream = Files.newInputStream(file);
            return new OriginalBackupPreparer.Opened() {
                public long size() { return size; }
                public InputStream stream() { return stream; }
                public void close() throws IOException { stream.close(); }
            };
        }
        public MutablePhotoSource.UpdateSession openForUpdate() {
            return new MutablePhotoSource.UpdateSession() {
                java.io.FileOutputStream output;
                public long size() throws Exception { return Files.size(file); }
                public InputStream openRead() throws Exception { return Files.newInputStream(file); }
                public OutputStream openTruncated() throws Exception {
                    output = new java.io.FileOutputStream(file.toFile(), false);
                    if (!killOnWrite) return output;
                    return new java.io.FilterOutputStream(output) {
                        @Override public void write(byte[] bytes, int offset, int length) throws IOException {
                            out.write(bytes, offset, Math.min(16, length));
                            out.flush();
                            android.os.Process.killProcess(android.os.Process.myPid());
                            throw new IOException("Expected process termination");
                        }
                    };
                }
                public void sync() throws Exception { try (java.nio.channels.FileChannel channel = java.nio.channels.FileChannel.open(file, java.nio.file.StandardOpenOption.WRITE)) { channel.force(true); } }
                public void close() throws IOException { if (output != null) output.close(); }
            };
        }
    }
    @Test public void prepare() throws Exception {
        String id = id(); Path root = root(id); Files.createDirectory(root);
        Bitmap bitmap = Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888);
        ByteArrayOutputStream image = new ByteArrayOutputStream();
        assertTrue(bitmap.compress(Bitmap.CompressFormat.JPEG, 90, image)); bitmap.recycle();
        Path original = root.resolve("synthetic.jpg"); Files.write(original, image.toByteArray());
        ExifInterface exif = new ExifInterface(original.toString());
        exif.setAttribute(ExifInterface.TAG_DATETIME_ORIGINAL, "2026:02:24 00:00:05");
        exif.setAttribute(ExifInterface.TAG_SUBSEC_TIME_ORIGINAL, "123");
        exif.saveAttributes();
        byte[] bytes = Files.readAllBytes(original);
        BackupPlanStore.Plan plan = new BackupPlanStore.Plan(id, "content://example/synthetic", "synthetic.jpg", bytes.length, 42,
            OriginalStreamDigest.read(new ByteArrayInputStream(bytes), bytes.length));
        Stores stores = new Stores(root);
        new BackupWorkflow(new OriginalBackupPreparer(stores.preparation), stores.checkpoints).prepare(plan, new Source(bytes));
        CaptureTimePlan time = CaptureTimePlan.create("2026:02:24 00:00:05", "123", 10, "Asia/Singapore", true, null);
        PreparedDraftReview review = PreparedDraftReview.prepare(stores.stages, stores.checkpoints, root.resolve("stages"), plan, time,
            new GpsDraft(-12.345678, -45.123456), "珊瑚", "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb");
        stores.reviews.create(review);
        assertTrue(stores.reviews.read(id).matchesPrivateCopies());
        if ("true".equals(InstrumentationRegistry.getArguments().getString("pmeJournalRestart"))) {
            EditJournalStore journals = new EditJournalStore(root.resolve("journals"));
            try (EditJournalStore.Guard guard = journals.acquire(id)) {
                journals.append(guard, review, EditJournalStore.State.PREPARED);
                journals.append(guard, review, EditJournalStore.State.WRITE_STARTED);
            }
        }
    }
    @Test public void inspectAfterRestart() throws Exception {
        String id = id(); Path root = root(id);
        try {
            Stores stores = new Stores(root);
            PreparedDraftReview review = stores.reviews.read(id);
            assertEquals("珊瑚", review.description);
            assertEquals("2026:02:23 23:59:55", review.time.corrected);
            assertEquals(-12.345678, review.gps.latitude, 0);
            if ("true".equals(InstrumentationRegistry.getArguments().getString("pmeJournalRestart"))) {
                EditJournalStore journals = new EditJournalStore(root.resolve("journals"));
                try (EditJournalStore.Guard guard = journals.acquire(id)) {
                    assertEquals(EditJournalStore.State.WRITE_STARTED, journals.read(guard, review).last());
                }
                assertThrows(IOException.class, () -> new PrivateDraftWorkflow(root).discard(id, null));
            }
            Path draft = root.resolve("stages").resolve(id + ".description.jpg");
            byte[] bytes = Files.readAllBytes(draft); bytes[bytes.length - 1] ^= 1; Files.write(draft, bytes);
            assertThrows(IOException.class, () -> stores.reviews.read(id));
        } finally {
            try (java.util.stream.Stream<Path> paths = Files.walk(root)) {
                for (Path path : (Iterable<Path>) paths.sorted(Comparator.reverseOrder())::iterator) Files.delete(path);
            }
        }
    }
    @Test public void confirmBatch() throws Exception {
        String id = id(); Path root = root(id); Stores stores = new Stores(root);
        ConfirmedBatchPlanStore batches = new ConfirmedBatchPlanStore(root.resolve("batches"), stores.reviews, stores.journals);
        ConfirmedBatchPlanStore.Plan plan = batches.create(id, java.util.Collections.singletonList(id));
        batches.confirm(id, plan.token);
        assertEquals(plan.token, batches.readConfirmed(id).token);
    }
    @Test public void verifyConfirmedBatchAfterRestart() throws Exception {
        String id = id(); Path root = root(id); Stores stores = new Stores(root);
        ConfirmedBatchPlanStore batches = new ConfirmedBatchPlanStore(root.resolve("batches"), stores.reviews, stores.journals);
        ConfirmedBatchPlanStore.Plan confirmed = batches.readConfirmed(id);
        assertEquals(1, confirmed.entries.size()); assertEquals(id, confirmed.entries.get(0).reviewId);
        assertEquals(SafePhotoWriter.confirmationToken(stores.reviews.read(id)), confirmed.entries.get(0).reviewToken);
        try (java.util.stream.Stream<Path> paths = Files.walk(root)) {
            for (Path path : (Iterable<Path>) paths.sorted(Comparator.reverseOrder())::iterator) Files.delete(path);
        }
    }
    @Test public void killDuringBatchWrite() throws Exception {
        String id = id(); Path root = root(id); Stores stores = new Stores(root);
        ConfirmedBatchPlanStore batches = new ConfirmedBatchPlanStore(root.resolve("batches"), stores.reviews, stores.journals);
        ConfirmedBatchExecutor executor = new ConfirmedBatchExecutor(batches, stores.reviews, stores.journals,
            new SafePhotoWriter(root.resolve("stages"), stores.reviews, stores.journals), new BatchOutcomeStore(root.resolve("outcomes")), new CommittedHistoryStore(root, stores.reviews, stores.journals, stores.backups));
        executor.execute(id, plan -> new ConfirmedBatchExecutor.Resolved(new FileSource(root.resolve("synthetic.jpg"), true), "fixture"), () -> false, null);
        fail("Expected process termination");
    }
    @Test public void killAfterBatchCommitBeforeOutcome() throws Exception {
        String id = id(); Path root = root(id); Stores stores = new Stores(root);
        FileSource source = new FileSource(root.resolve("synthetic.jpg"), false);
        ConfirmedBatchPlanStore batches = new ConfirmedBatchPlanStore(root.resolve("batches"), stores.reviews, stores.journals);
        // History publication requires a committed photo and precedes recording the batch outcome.
        CommittedHistoryStore history = CommittedHistoryStore.withDirectorySyncProbeForTest(root, stores.reviews, stores.journals, stores.backups, () -> {
            android.os.Process.killProcess(android.os.Process.myPid());
            throw new IOException("Expected process termination");
        });
        ConfirmedBatchExecutor executor = new ConfirmedBatchExecutor(batches, stores.reviews, stores.journals,
            new SafePhotoWriter(root.resolve("stages"), stores.reviews, stores.journals), new BatchOutcomeStore(root.resolve("outcomes")), history);
        executor.execute(id, plan -> new ConfirmedBatchExecutor.Resolved(source, "fixture"), () -> false, null);
        fail("Expected process termination");
    }
    @Test public void recoverBatchAfterKill() throws Exception {
        String id = id(); Path root = root(id); Stores stores = new Stores(root); boolean safe = false;
        FileSource source = new FileSource(root.resolve("synthetic.jpg"), false);
        ConfirmedBatchPlanStore batches = new ConfirmedBatchPlanStore(root.resolve("batches"), stores.reviews, stores.journals);
        BatchOutcomeStore outcomes = new BatchOutcomeStore(root.resolve("outcomes"));
        ConfirmedBatchPlanStore.Plan confirmed = batches.readConfirmed(id);
        BatchAttemptStore.Attempt interrupted = outcomes.attempts().read(confirmed);
        assertEquals(BatchAttemptStore.State.STARTED, interrupted.state);
        assertEquals(BatchAttemptStore.Phase.PROCESSING, interrupted.phase); assertEquals(id, interrupted.reviewId);
        assertNull(outcomes.read(confirmed, confirmed.entries.get(0)));
        PhotoWriteRecovery recovery = new PhotoWriteRecovery(stores.reviews, stores.journals, stores.backups);
        PhotoWriteRecovery.Observation observation = recovery.inspect(id, source);
        if ("true".equals(InstrumentationRegistry.getArguments().getString("pmeAfterCommit"))) {
            assertEquals(EditJournalStore.State.COMMITTED, observation.state);
            ConfirmedBatchExecutor executor = new ConfirmedBatchExecutor(batches, stores.reviews, stores.journals,
                new SafePhotoWriter(root.resolve("stages"), stores.reviews, stores.journals), outcomes, new CommittedHistoryStore(root, stores.reviews, stores.journals, stores.backups));
            ConfirmedBatchExecutor.Result resumed = executor.execute(id, plan -> new ConfirmedBatchExecutor.Resolved(source, "fixture"), () -> false, null);
            assertEquals(ConfirmedBatchExecutor.Status.ALREADY_COMMITTED, resumed.items.get(0).status);
            assertEquals(BatchAttemptStore.State.FINISHED, outcomes.attempts().read(confirmed).state);
            assertEquals(BatchOutcomeStore.Status.COMMITTED, outcomes.read(confirmed, confirmed.entries.get(0)));
        } else {
            assertEquals(EditJournalStore.State.WRITE_STARTED, observation.state);
            ConfirmedBatchExecutor executor = new ConfirmedBatchExecutor(batches, stores.reviews, stores.journals,
                new SafePhotoWriter(root.resolve("stages"), stores.reviews, stores.journals), outcomes, new CommittedHistoryStore(root, stores.reviews, stores.journals, stores.backups));
            assertThrows(IOException.class, () -> executor.execute(id, plan -> new ConfirmedBatchExecutor.Resolved(source, "fixture"), () -> false, null));
        }
        recovery.restore(id, source, recovery.inspect(id, source));
        assertEquals(EditJournalStore.State.RESTORED, recovery.inspect(id, source).state);
        assertArrayEquals(Files.readAllBytes(root.resolve("backups").resolve(id + ".data")), Files.readAllBytes(source.file));
        safe = true;
        if (safe) try (java.util.stream.Stream<Path> paths = Files.walk(root)) {
            for (Path path : (Iterable<Path>) paths.sorted(Comparator.reverseOrder())::iterator) Files.delete(path);
        }
    }
    @Test public void killDuringWrite() throws Exception {
        String id = id(); Path root = root(id); Stores stores = new Stores(root);
        PreparedDraftReview review = stores.reviews.read(id);
        SafePhotoWriter writer = new SafePhotoWriter(root.resolve("stages"), stores.reviews, stores.journals);
        writer.apply(id, new FileSource(root.resolve("synthetic.jpg"), true), SafePhotoWriter.confirmationToken(review));
        fail("Expected process termination");
    }
    @Test public void killDuringRestore() throws Exception {
        String id = id(); Path root = root(id); Stores stores = new Stores(root);
        PhotoWriteRecovery recovery = new PhotoWriteRecovery(stores.reviews, stores.journals, stores.backups);
        FileSource source = new FileSource(root.resolve("synthetic.jpg"), true);
        recovery.restore(id, source, recovery.inspect(id, source));
        fail("Expected process termination");
    }
    @Test public void killDuringCommittedCleanup() throws Exception {
        String id = id(); Path root = root(id); Stores stores = new Stores(root);
        PreparedDraftReview review = stores.reviews.read(id);
        assertEquals(SafePhotoWriter.Result.COMMITTED, new SafePhotoWriter(root.resolve("stages"), stores.reviews, stores.journals)
            .apply(id, new FileSource(root.resolve("synthetic.jpg"), false), SafePhotoWriter.confirmationToken(review)));
        try (EditJournalStore.OperationGuard operation = stores.journals.acquireOperation(); EditJournalStore.Guard guard = stores.journals.acquire(id)) {
            new CommittedHistoryStore(root, stores.reviews, stores.journals, stores.backups).record(operation, guard, review);
            stores.journals.append(guard, review, EditJournalStore.State.COMMITTED_CLEANUP_STARTED);
            PrivateDraftInventory.discardResolvedCopies(root, id, operation, guard);
            android.os.Process.killProcess(android.os.Process.myPid());
        }
        fail("Expected process termination");
    }
    @Test public void recoverAfterCommittedCleanupKill() throws Exception {
        String id = id(); Path root = root(id); Stores stores = new Stores(root);
        FileSource source = new FileSource(root.resolve("synthetic.jpg"), false);
        PhotoWriteRecovery recovery = new PhotoWriteRecovery(stores.reviews, stores.journals, stores.backups);
        PhotoWriteRecovery.Observation observation = recovery.inspect(id, source);
        assertEquals(EditJournalStore.State.COMMITTED_CLEANUP_STARTED, observation.state); assertFalse(stores.backups.hasData(id));
        PreparedDraftReview review = stores.reviews.readForCleanup(id);
        assertEquals(review.stagedSha256, observation.sha256); assertEquals(review.stagedSize, observation.size);
        new PrivateDraftWorkflow(root).cleanupCommitted(id, source, observation);
        assertEquals(EditJournalStore.State.COMMITTED_CLEANED, recovery.inspect(id, source).state);
        assertThrows(IOException.class, () -> recovery.restore(id, source, recovery.inspect(id, source)));
        try (java.util.stream.Stream<Path> paths = Files.walk(root)) {
            for (Path path : (Iterable<Path>) paths.sorted(Comparator.reverseOrder())::iterator) Files.delete(path);
        }
    }
    @Test public void killDuringCleanup() throws Exception {
        String id = id(); Path root = root(id); Stores stores = new Stores(root);
        PreparedDraftReview review = stores.reviews.read(id);
        try (EditJournalStore.OperationGuard operation = stores.journals.acquireOperation();
             EditJournalStore.Guard guard = stores.journals.acquire(id)) {
            stores.journals.append(guard, review, EditJournalStore.State.PREPARED);
            stores.journals.append(guard, review, EditJournalStore.State.ABORTED);
            stores.journals.append(guard, review, EditJournalStore.State.CLEANUP_STARTED);
            PrivateDraftInventory.discardResolvedCopies(root, id, operation, guard);
            android.os.Process.killProcess(android.os.Process.myPid());
        }
        fail("Expected process termination");
    }
    @Test public void recoverAfterCleanupKill() throws Exception {
        String id = id(); Path root = root(id); Stores stores = new Stores(root);
        FileSource source = new FileSource(root.resolve("synthetic.jpg"), false);
        PhotoWriteRecovery recovery = new PhotoWriteRecovery(stores.reviews, stores.journals, stores.backups);
        PhotoWriteRecovery.Observation observation = recovery.inspect(id, source);
        assertEquals(EditJournalStore.State.CLEANUP_STARTED, observation.state);
        assertFalse(stores.backups.hasData(id));
        new PrivateDraftWorkflow(root).cleanupResolved(id, source, observation);
        assertEquals(EditJournalStore.State.CLEANED, recovery.inspect(id, source).state);
        PreparedDraftReview review = stores.reviews.readForCleanup(id);
        try (OriginalBackupPreparer.Opened original = source.openOriginal()) {
            assertEquals(review.source.sha256, OriginalStreamDigest.read(original.stream(), original.size()));
        }
        try (java.util.stream.Stream<Path> paths = Files.walk(root)) {
            for (Path path : (Iterable<Path>) paths.sorted(Comparator.reverseOrder())::iterator) Files.delete(path);
        }
    }
    @Test public void recoverAfterKill() throws Exception {
        String id = id(); Path root = root(id);
        try {
            Stores stores = new Stores(root);
            PreparedDraftReview review = stores.reviews.read(id);
            FileSource source = new FileSource(root.resolve("synthetic.jpg"), false);
            PhotoWriteRecovery recovery = new PhotoWriteRecovery(stores.reviews, stores.journals, stores.backups);
            PhotoWriteRecovery.Observation observation = recovery.inspect(id, source);
            assertTrue(observation.state == EditJournalStore.State.WRITE_STARTED || observation.state == EditJournalStore.State.RESTORE_STARTED);
            recovery.restore(id, source, observation);
            assertEquals(EditJournalStore.State.RESTORED, recovery.inspect(id, source).state);
            assertArrayEquals(Files.readAllBytes(root.resolve("backups").resolve(id + ".data")), Files.readAllBytes(source.file));
            assertTrue(review.matchesPrivateCopies());
        } finally {
            try (java.util.stream.Stream<Path> paths = Files.walk(root)) {
                for (Path path : (Iterable<Path>) paths.sorted(Comparator.reverseOrder())::iterator) Files.delete(path);
            }
        }
    }
}
