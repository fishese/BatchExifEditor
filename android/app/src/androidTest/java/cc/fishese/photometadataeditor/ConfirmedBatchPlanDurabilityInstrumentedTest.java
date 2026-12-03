package cc.fishese.photometadataeditor;

import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;
import org.junit.Test;
import org.junit.runner.RunWith;
import static org.junit.Assert.*;

@RunWith(AndroidJUnit4.class)
public final class ConfirmedBatchPlanDurabilityInstrumentedTest {
    private static final String BATCH_ID = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa";
    // The attempt file is synced for STARTED, for its recheck, and again for PROCESSING.
    private static final int FIRST_PROCESSING_FILE_SYNC = 3;

    private static final class Fixture implements AutoCloseable {
        final Path data, files, root, directory, planFile, approvalFile;
        final ConfirmedBatchPlanStore batches;
        final ConfirmedBatchPlanStore.Plan plan;
        final BatchAttemptStore attempts;
        final BatchHistory history;
        final ConfirmedBatchExecutor executor;
        final AtomicInteger resolved = new AtomicInteger();
        final List<Path> syncs = new ArrayList<>();
        Path failAt, alterRecordAtBoundary, interruptAt;
        boolean replaceBatchDirectory, stopRequested;
        int attemptFileSyncs, failAttemptFileSyncAt, stopAttemptFileSyncAt;

        Fixture() throws Exception {
            Path cache = InstrumentationRegistry.getInstrumentation().getTargetContext().getCacheDir().toPath().toRealPath();
            data = Files.createTempDirectory(cache, "batch-plan-durability-");
            try {
                files = Files.createDirectory(data.resolve("files"));
                root = Files.createDirectory(files.resolve("drafts"));
                ConfirmedBatchPlanStoreInstrumentedTest.prepareReview(root);
                directory = root.resolve("batches");
                planFile = directory.resolve(BATCH_ID + ".batch");
                approvalFile = directory.resolve(BATCH_ID + ".confirmed");
                BackupPlanStore plans = new BackupPlanStore(root.resolve("plans"));
                VerifiedBackupStore backups = new VerifiedBackupStore(root.resolve("backups"));
                BackupCheckpointStore checkpoints = new BackupCheckpointStore(root.resolve("checkpoints"), new BackupPreparation(plans, backups));
                DraftReviewStore reviews = new DraftReviewStore(root.resolve("reviews"), root.resolve("stages"), plans, checkpoints);
                EditJournalStore journals = new EditJournalStore(root.resolve("journals"));
                batches = new ConfirmedBatchPlanStore(directory, reviews, journals, this::beforeSync);
                plan = batches.create(BATCH_ID, Collections.singletonList(ConfirmedBatchPlanStoreInstrumentedTest.PHOTO_ID));
                batches.confirm(plan.id, plan.token);
                BatchOutcomeStore outcomes = new BatchOutcomeStore(root.resolve("outcomes"), path -> {
                    if (!path.getFileName().toString().endsWith(".attempt")) return;
                    attemptFileSyncs++;
                    if (attemptFileSyncs == failAttemptFileSyncAt)
                        throw new IOException("Injected attempt file sync failure");
                    if (attemptFileSyncs == stopAttemptFileSyncAt) stopRequested = true;
                });
                attempts = outcomes.attempts();
                history = new BatchHistory(batches, reviews, journals, outcomes);
                executor = new ConfirmedBatchExecutor(batches, reviews, journals, new SafePhotoWriter(root.resolve("stages"), reviews, journals),
                    outcomes, new CommittedHistoryStore(root, reviews, journals, backups));
            } catch (Exception | Error failure) {
                try { close(); } catch (IOException cleanup) { failure.addSuppressed(cleanup); }
                throw failure;
            }
        }

        private void beforeSync(Path path) throws IOException {
            syncs.add(path);
            if (path.equals(failAt)) throw new IOException("Injected batch record sync failure");
            if (path.equals(data) && alterRecordAtBoundary != null) {
                byte[] altered = Files.readAllBytes(alterRecordAtBoundary);
                altered[altered.length - 1] ^= 1;
                Files.write(alterRecordAtBoundary, altered);
            }
            if (path.equals(directory) && replaceBatchDirectory) {
                Path displaced = Files.move(directory, root.resolve("displaced-batches"));
                Files.createDirectory(directory);
                Files.copy(displaced.resolve(planFile.getFileName()), planFile);
                Files.copy(displaced.resolve(approvalFile.getFileName()), approvalFile);
            }
            if (path.equals(interruptAt)) Thread.currentThread().interrupt();
        }

        void execute() throws Exception {
            executor.execute(BATCH_ID, source -> {
                resolved.incrementAndGet();
                throw new ConfirmedBatchExecutor.UnsupportedSource();
            }, () -> false, null);
        }

        @Override public void close() throws IOException {
            try (Stream<Path> paths = Files.walk(data)) {
                for (Path path : (Iterable<Path>) paths.sorted(Comparator.reverseOrder())::iterator) Files.delete(path);
            }
        }
    }

    private static MutablePhotoSource originalOnlySource(byte[] original, AtomicInteger updateOpened) {
        return new MutablePhotoSource() {
            @Override public String uri() { return "content://example/synthetic"; }
            @Override public String name() { return "synthetic.jpg"; }
            @Override public OriginalBackupPreparer.Hints hints() { return new OriginalBackupPreparer.Hints(original.length, 42); }
            @Override public OriginalBackupPreparer.Opened openOriginal() {
                ByteArrayInputStream input = new ByteArrayInputStream(original);
                return new OriginalBackupPreparer.Opened() {
                    @Override public long size() { return original.length; }
                    @Override public InputStream stream() { return input; }
                    @Override public void close() throws IOException { input.close(); }
                };
            }
            @Override public UpdateSession openForUpdate() {
                updateOpened.incrementAndGet();
                throw new AssertionError("The photo should not be opened for update");
            }
        };
    }

    @Test public void everyFailedSyncBlocksAttemptAndResolverUntilExactRecordsCanBeSynced() throws Exception {
        try (Fixture fixture = new Fixture()) {
            byte[] plan = Files.readAllBytes(fixture.planFile);
            byte[] approval = Files.readAllBytes(fixture.approvalFile);
            List<Path> order = Arrays.asList(fixture.planFile, fixture.approvalFile, fixture.directory,
                fixture.root, fixture.files, fixture.data);
            for (int i = 0; i < order.size(); i++) {
                fixture.failAt = order.get(i);
                fixture.syncs.clear();
                IOException failure = assertThrows(IOException.class, fixture::execute);
                assertEquals("Injected batch record sync failure", failure.getMessage());
                assertEquals(order.subList(0, i + 1), fixture.syncs);
                assertEquals(0, fixture.resolved.get());
                assertNull(fixture.attempts.read(fixture.plan));
                assertEquals(BatchHistory.State.PENDING, fixture.history.inspect(BATCH_ID).items.get(0).state);
                assertEquals(order.subList(0, i + 1), fixture.syncs);
                assertArrayEquals(plan, Files.readAllBytes(fixture.planFile));
                assertArrayEquals(approval, Files.readAllBytes(fixture.approvalFile));
            }

            fixture.failAt = null;
            fixture.syncs.clear();
            ConfirmedBatchExecutor.PreflightStopped stopped = assertThrows(ConfirmedBatchExecutor.PreflightStopped.class, fixture::execute);
            assertEquals(BatchStopReason.UNSUPPORTED_SOURCE, stopped.reason);
            assertEquals(order, fixture.syncs);
            assertEquals(1, fixture.resolved.get());
            BatchAttemptStore.Attempt saved = fixture.attempts.read(fixture.plan);
            assertEquals(1L, saved.number);
            assertEquals(BatchAttemptStore.State.NEEDS_REVIEW, saved.state);
            assertArrayEquals(plan, Files.readAllBytes(fixture.planFile));
            assertArrayEquals(approval, Files.readAllBytes(fixture.approvalFile));
        }
    }

    @Test public void missingOrChangedApprovalCannotAuthorizeAnAttempt() throws Exception {
        try (Fixture fixture = new Fixture()) {
            byte[] approval = Files.readAllBytes(fixture.approvalFile);
            Files.delete(fixture.approvalFile);
            assertThrows(IOException.class, fixture::execute);
            assertTrue(fixture.syncs.isEmpty());

            Files.write(fixture.approvalFile, approval);
            fixture.alterRecordAtBoundary = fixture.approvalFile;
            assertThrows(IOException.class, fixture::execute);
            assertEquals(fixture.data, fixture.syncs.get(fixture.syncs.size() - 1));
            assertEquals(0, fixture.resolved.get());
            assertNull(fixture.attempts.read(fixture.plan));
        }
    }

    @Test public void changedPlanAtBoundaryCannotAuthorizeAnAttempt() throws Exception {
        try (Fixture fixture = new Fixture()) {
            fixture.alterRecordAtBoundary = fixture.planFile;
            assertThrows(IOException.class, fixture::execute);
            assertEquals(fixture.data, fixture.syncs.get(fixture.syncs.size() - 1));
            assertEquals(0, fixture.resolved.get());
            assertNull(fixture.attempts.read(fixture.plan));
        }
    }

    @Test public void replacedBatchDirectoryWithExactRecordsCannotAuthorizeAnAttempt() throws Exception {
        try (Fixture fixture = new Fixture()) {
            byte[] plan = Files.readAllBytes(fixture.planFile);
            byte[] approval = Files.readAllBytes(fixture.approvalFile);
            fixture.replaceBatchDirectory = true;
            assertThrows(IOException.class, fixture::execute);
            assertEquals(Arrays.asList(fixture.planFile, fixture.approvalFile, fixture.directory), fixture.syncs);
            assertArrayEquals(plan, Files.readAllBytes(fixture.planFile));
            assertArrayEquals(approval, Files.readAllBytes(fixture.approvalFile));
            assertEquals(0, fixture.resolved.get());
            assertNull(fixture.attempts.read(fixture.plan));
        }
    }

    @Test public void interruptionDuringSyncCannotAuthorizeAnAttempt() throws Exception {
        try (Fixture fixture = new Fixture()) {
            fixture.interruptAt = fixture.root;
            try {
                assertThrows(InterruptedException.class, fixture::execute);
                assertTrue(Thread.currentThread().isInterrupted());
            } finally {
                Thread.interrupted();
            }
            assertEquals(Arrays.asList(fixture.planFile, fixture.approvalFile, fixture.directory, fixture.root), fixture.syncs);
            assertEquals(0, fixture.resolved.get());
            assertNull(fixture.attempts.read(fixture.plan));
        }
    }
    @Test public void processingSyncFailureStopsBeforePhotoWriteAndPreservesMarker() throws Exception {
        try (Fixture fixture = new Fixture()) {
            fixture.failAttemptFileSyncAt = FIRST_PROCESSING_FILE_SYNC;
            byte[] original = Files.readAllBytes(fixture.root.resolve("synthetic.jpg"));
            AtomicInteger updateOpened = new AtomicInteger();
            MutablePhotoSource source = originalOnlySource(original, updateOpened);
            assertThrows(BatchRecordDurability.Unverified.class, () -> fixture.executor.execute(BATCH_ID,
                ignored -> new ConfirmedBatchExecutor.Resolved(source, "synthetic"), () -> false, null));

            assertEquals(0, updateOpened.get());
            BatchHistory.Batch history = fixture.history.inspect(BATCH_ID);
            assertEquals(BatchHistory.State.PENDING, history.items.get(0).state);
            assertEquals(BatchAttemptStore.State.STARTED, history.attempt.state);
            assertEquals(BatchAttemptStore.Phase.PROCESSING, history.attempt.phase);
            assertEquals(ConfirmedBatchPlanStoreInstrumentedTest.PHOTO_ID, history.attempt.reviewId);
            assertEquals(1L, history.attempt.number);
            assertArrayEquals(original, Files.readAllBytes(fixture.root.resolve("synthetic.jpg")));

            fixture.failAttemptFileSyncAt = 0;
            assertThrows(ConfirmedBatchExecutor.PreflightStopped.class, fixture::execute);
            assertEquals(2L, fixture.attempts.read(fixture.plan).number);
        }
    }

    @Test public void stopDuringProcessingSyncCancelsBeforePhotoWrite() throws Exception {
        try (Fixture fixture = new Fixture()) {
            fixture.stopAttemptFileSyncAt = FIRST_PROCESSING_FILE_SYNC;
            Path photo = fixture.root.resolve("synthetic.jpg");
            byte[] original = Files.readAllBytes(photo);
            AtomicInteger updateOpened = new AtomicInteger();
            MutablePhotoSource source = originalOnlySource(original, updateOpened);

            ConfirmedBatchExecutor.Result result = fixture.executor.execute(BATCH_ID,
                ignored -> new ConfirmedBatchExecutor.Resolved(source, "synthetic"), () -> fixture.stopRequested,
                (operation, item) -> fail("Cancelled photo should not report progress"));

            assertTrue(fixture.stopRequested);
            assertTrue(result.cancelled);
            assertTrue(result.items.isEmpty());
            assertEquals(0, updateOpened.get());
            assertArrayEquals(original, Files.readAllBytes(photo));
            BatchHistory.Batch history = fixture.history.inspect(BATCH_ID);
            assertEquals(BatchHistory.State.PENDING, history.items.get(0).state);
            assertEquals(1L, history.attempt.number);
            assertEquals(BatchAttemptStore.State.CANCELLED, history.attempt.state);
            assertEquals(BatchAttemptStore.Phase.NONE, history.attempt.phase);
            assertNull(history.attempt.reviewId);
        }
    }
}
