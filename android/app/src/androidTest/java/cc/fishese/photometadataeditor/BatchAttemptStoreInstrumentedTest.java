package cc.fishese.photometadataeditor;

import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.Collections;
import java.util.Comparator;
import java.util.stream.Stream;
import org.junit.Test;
import org.junit.runner.RunWith;
import static org.junit.Assert.*;

@RunWith(AndroidJUnit4.class)
public final class BatchAttemptStoreInstrumentedTest {
    private static final String REVIEW_ID = "1".repeat(32);
    private static final String UNKNOWN_ID = "9".repeat(32);
    private static final ConfirmedBatchPlanStore.Plan PLAN = new ConfirmedBatchPlanStore.Plan(
        "3".repeat(32), "4".repeat(64), Collections.singletonList(
            new ConfirmedBatchPlanStore.Entry(REVIEW_ID, "2".repeat(64))));
    private static final DraftPreparationCheck HELD = DraftPreparationCheck.NONE;

    private static final class Fixture implements AutoCloseable {
        final Path appData;
        final Path directory;
        final Path record;
        final BatchAttemptStore store;

        Fixture() throws IOException {
            Path cache = InstrumentationRegistry.getInstrumentation().getTargetContext().getCacheDir().toPath();
            appData = Files.createTempDirectory(cache, "batch-attempt-");
            directory = appData.resolve("files").resolve("drafts").resolve("attempts");
            record = directory.resolve(PLAN.id + ".attempt");
            try {
                store = new BatchAttemptStore(directory);
            } catch (IOException | RuntimeException | Error failure) {
                try { close(); } catch (IOException cleanup) { failure.addSuppressed(cleanup); }
                throw failure;
            }
        }

        @Override public void close() throws IOException {
            try (Stream<Path> paths = Files.walk(appData)) {
                for (Path path : (Iterable<Path>) paths.sorted(Comparator.reverseOrder())::iterator) Files.delete(path);
            }
        }
    }

    private static byte[] record(int version, long number, int state, int phase, String reviewId, int reason) throws Exception {
        int length = 4 + 4 + 32 + 64 + 8 + 4;
        if (version >= 2) length += 4 + 32;
        if (version >= 3) length += 4;
        ByteBuffer body = ByteBuffer.allocate(length);
        body.putInt(0x504d4254).putInt(version);
        body.put(PLAN.id.getBytes(StandardCharsets.US_ASCII)).put(PLAN.token.getBytes(StandardCharsets.US_ASCII));
        body.putLong(number).putInt(state);
        if (version >= 2) body.putInt(phase).put(reviewId.getBytes(StandardCharsets.US_ASCII));
        if (version >= 3) body.putInt(reason);
        byte[] digest = MessageDigest.getInstance("SHA-256").digest(body.array());
        return ByteBuffer.allocate(length + digest.length).put(body.array()).put(digest).array();
    }

    @Test public void readsLegacyRecordsAndPreservesReasonlessEncoding() throws Exception {
        try (Fixture fixture = new Fixture()) {
            Files.write(fixture.record, record(1, 4, 3, 0, null, 0));
            BatchAttemptStore.Attempt v1 = fixture.store.read(PLAN);
            assertEquals(4, v1.number);
            assertEquals(BatchAttemptStore.State.CANCELLED, v1.state);
            assertEquals(BatchAttemptStore.Phase.NONE, v1.phase);
            assertNull(v1.reviewId);
            assertNull(v1.reason);

            assertEquals(5, fixture.store.begin(PLAN, HELD));
            fixture.store.markProcessing(PLAN, 5, REVIEW_ID, HELD);
            assertArrayEquals(record(2, 5, 1, 2, REVIEW_ID, 0), Files.readAllBytes(fixture.record));
            fixture.store.finish(PLAN, 5, BatchAttemptStore.State.NEEDS_REVIEW,
                BatchAttemptStore.Phase.PROCESSING, REVIEW_ID, HELD);

            byte[] legacyV2 = record(2, 5, 4, 2, REVIEW_ID, 0);
            assertArrayEquals(legacyV2, Files.readAllBytes(fixture.record));
            Files.write(fixture.record, legacyV2);
            BatchAttemptStore.Attempt v2 = new BatchAttemptStore(fixture.directory).read(PLAN);
            assertEquals(5, v2.number);
            assertEquals(BatchAttemptStore.State.NEEDS_REVIEW, v2.state);
            assertEquals(BatchAttemptStore.Phase.PROCESSING, v2.phase);
            assertEquals(REVIEW_ID, v2.reviewId);
            assertNull(v2.reason);
        }
    }

    @Test public void persistsStableReasonCodesAndDropsReasonOnNextAttempt() throws Exception {
        BatchStopReason[] codes = {
            BatchStopReason.UNSUPPORTED_SOURCE, BatchStopReason.SOURCE_ACCESS_UNAVAILABLE,
            BatchStopReason.SOURCE_UNVERIFIED, BatchStopReason.DUPLICATE_SOURCE,
            BatchStopReason.DRAFT_UNVERIFIED, BatchStopReason.WRITE_RECORD_REVIEW,
            BatchStopReason.RESULT_RECORD_UNVERIFIED, BatchStopReason.CHECK_FAILED,
            BatchStopReason.PROCESSING_FAILED, BatchStopReason.INSUFFICIENT_STORAGE
        };
        try (Fixture fixture = new Fixture()) {
            for (int i = 0; i < codes.length; i++) {
                long number = fixture.store.begin(PLAN, HELD);
                assertNull(fixture.store.read(PLAN).reason);
                boolean processing = codes[i] == BatchStopReason.PROCESSING_FAILED;
                BatchAttemptStore.Phase phase = processing ? BatchAttemptStore.Phase.PROCESSING : BatchAttemptStore.Phase.PREFLIGHT;
                BatchAttemptStore.State state = processing ? BatchAttemptStore.State.NEEDS_RECOVERY : BatchAttemptStore.State.NEEDS_REVIEW;
                fixture.store.finish(PLAN, number, state, phase, REVIEW_ID, codes[i], HELD);

                assertArrayEquals(record(3, number, processing ? 5 : 4, processing ? 2 : 1, REVIEW_ID, i + 1),
                    Files.readAllBytes(fixture.record));
                BatchAttemptStore.Attempt reopened = new BatchAttemptStore(fixture.directory).read(PLAN);
                assertEquals(number, reopened.number);
                assertEquals(state, reopened.state);
                assertEquals(phase, reopened.phase);
                assertEquals(REVIEW_ID, reopened.reviewId);
                assertSame(codes[i], reopened.reason);
            }
        }
    }

    @Test public void rejectsReasonsWithoutMatchingFailureDetail() throws Exception {
        try (Fixture fixture = new Fixture()) {
            long number = fixture.store.begin(PLAN, HELD);
            byte[] started = Files.readAllBytes(fixture.record);
            assertThrows(IllegalArgumentException.class, () -> fixture.store.finish(PLAN, number,
                BatchAttemptStore.State.NEEDS_REVIEW, BatchAttemptStore.Phase.NONE, null, BatchStopReason.CHECK_FAILED, HELD));
            assertThrows(IllegalArgumentException.class, () -> fixture.store.finish(PLAN, number,
                BatchAttemptStore.State.NEEDS_REVIEW, BatchAttemptStore.Phase.PREFLIGHT, UNKNOWN_ID, BatchStopReason.CHECK_FAILED, HELD));
            assertThrows(IllegalArgumentException.class, () -> fixture.store.finish(PLAN, number,
                BatchAttemptStore.State.FINISHED, BatchAttemptStore.Phase.PROCESSING, REVIEW_ID, BatchStopReason.PROCESSING_FAILED, HELD));
            assertArrayEquals(started, Files.readAllBytes(fixture.record));
        }
    }

    @Test public void rejectsInvalidReasonRecordsEvenWithValidChecksums() throws Exception {
        try (Fixture fixture = new Fixture()) {
            byte[][] invalid = {
                record(3, 1, 4, 1, REVIEW_ID, 0),
                record(3, 1, 4, 1, REVIEW_ID, 99),
                record(3, 1, 4, 1, UNKNOWN_ID, 8),
                record(3, 1, 4, 0, "0".repeat(32), 8),
                record(3, 1, 4, 3, REVIEW_ID, 8),
                record(3, 1, 1, 2, REVIEW_ID, 9),
                record(3, 1, 5, 1, REVIEW_ID, 8)
            };
            for (byte[] entry : invalid) {
                Files.write(fixture.record, entry);
                assertThrows(IOException.class, () -> fixture.store.read(PLAN));
            }

            byte[] altered = record(3, 1, 4, 1, REVIEW_ID, 8);
            altered[altered.length - 33] = 5;
            Files.write(fixture.record, altered);
            assertThrows(IOException.class, () -> fixture.store.read(PLAN));
        }
    }
}
