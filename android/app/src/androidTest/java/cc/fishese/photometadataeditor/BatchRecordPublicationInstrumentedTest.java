package cc.fishese.photometadataeditor;

import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.Comparator;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;
import org.junit.Test;
import org.junit.runner.RunWith;
import static org.junit.Assert.*;

@RunWith(AndroidJUnit4.class)
public final class BatchRecordPublicationInstrumentedTest {
    private static final ConfirmedBatchPlanStore.Entry ITEM = new ConfirmedBatchPlanStore.Entry(
        "11111111111111111111111111111111", "2".repeat(64));
    private static final ConfirmedBatchPlanStore.Plan PLAN = new ConfirmedBatchPlanStore.Plan(
        "33333333333333333333333333333333", "4".repeat(64), Collections.singletonList(ITEM));

    private static final class Fixture implements AutoCloseable {
        final Path root, journalsDirectory;
        final EditJournalStore journals;

        Fixture() throws IOException {
            Path cache = InstrumentationRegistry.getInstrumentation().getTargetContext().getCacheDir().toPath();
            root = Files.createTempDirectory(cache, "batch-record-publication-");
            journalsDirectory = root.resolve("journals");
            journals = new EditJournalStore(journalsDirectory);
        }

        DraftPreparationCheck loseGuardWhenStaged(EditJournalStore.OperationGuard operation, Path recordDirectory) {
            return () -> {
                if (partials(recordDirectory) != 0) {
                    Path lock = journalsDirectory.resolve("operation.lock");
                    Files.move(lock, journalsDirectory.resolve("displaced.lock"));
                    Files.createFile(lock);
                }
                journals.requireOperation(operation);
            };
        }

        @Override public void close() throws IOException {
            try (Stream<Path> paths = Files.walk(root)) {
                for (Path path : (Iterable<Path>) paths.sorted(Comparator.reverseOrder())::iterator) Files.delete(path);
            }
        }
    }

    private static long partials(Path directory) throws IOException {
        try (Stream<Path> entries = Files.list(directory)) {
            return entries.filter(path -> path.getFileName().toString().endsWith(".partial")).count();
        }
    }

    @Test public void lostGuardCannotReplacePublishedAttemptWithFinishedState() throws Exception {
        try (Fixture fixture = new Fixture()) {
            Path directory = fixture.root.resolve("attempts");
            BatchAttemptStore attempts = new BatchAttemptStore(directory);
            Path record = directory.resolve(PLAN.id + ".attempt");
            long number;
            try (EditJournalStore.OperationGuard operation = fixture.journals.acquireOperation()) {
                DraftPreparationCheck held = () -> fixture.journals.requireOperation(operation);
                number = attempts.begin(PLAN, held);
                attempts.markProcessing(PLAN, number, ITEM.reviewId, held);
                byte[] before = Files.readAllBytes(record);

                DraftPreparationCheck replaceAfterSync = fixture.loseGuardWhenStaged(operation, directory);
                assertThrows(IOException.class, () -> attempts.finish(PLAN, number, BatchAttemptStore.State.FINISHED, replaceAfterSync));
                assertThrows(IOException.class, held::check);
                assertArrayEquals(before, Files.readAllBytes(record));
                assertEquals(0, partials(directory));

                assertThrows(IOException.class, () -> attempts.begin(PLAN, held));
                assertArrayEquals(before, Files.readAllBytes(record));
                assertEquals(0, partials(directory));
            }
            try (EditJournalStore.OperationGuard operation = fixture.journals.acquireOperation()) {
                attempts.finish(PLAN, number, BatchAttemptStore.State.FINISHED,
                    () -> fixture.journals.requireOperation(operation));
                BatchAttemptStore.Attempt finished = attempts.read(PLAN);
                assertEquals(number, finished.number);
                assertEquals(BatchAttemptStore.State.FINISHED, finished.state);
            }
        }
    }

    @Test public void lostGuardCannotPublishOutcomeAfterStaging() throws Exception {
        try (Fixture fixture = new Fixture()) {
            Path directory = fixture.root.resolve("outcomes");
            BatchOutcomeStore outcomes = new BatchOutcomeStore(directory);
            try (EditJournalStore.OperationGuard operation = fixture.journals.acquireOperation()) {
                DraftPreparationCheck replaceAfterSync = fixture.loseGuardWhenStaged(operation, directory);
                assertThrows(IOException.class, () -> outcomes.record(PLAN, ITEM, BatchOutcomeStore.Status.COMMITTED, replaceAfterSync));
                assertThrows(IOException.class, () -> fixture.journals.requireOperation(operation));
                assertNull(outcomes.read(PLAN, ITEM));
                assertEquals(1, partials(directory));

                assertThrows(IOException.class, () -> outcomes.record(PLAN, ITEM, BatchOutcomeStore.Status.COMMITTED,
                    () -> fixture.journals.requireOperation(operation)));
                assertNull(outcomes.read(PLAN, ITEM));
                assertEquals(1, partials(directory));
            }
            try (EditJournalStore.OperationGuard operation = fixture.journals.acquireOperation()) {
                outcomes.record(PLAN, ITEM, BatchOutcomeStore.Status.COMMITTED,
                    () -> fixture.journals.requireOperation(operation));
                assertEquals(BatchOutcomeStore.Status.COMMITTED, outcomes.read(PLAN, ITEM));
            }
        }
    }
    @Test public void interruptedAttemptPublicationMustBeStabilizedBeforeANewAttempt() throws Exception {
        try (Fixture fixture = new Fixture()) {
            Path directory = fixture.root.resolve("attempts");
            Path record = directory.resolve(PLAN.id + ".attempt");
            AtomicReference<Path> failAt = new AtomicReference<>(fixture.root.toRealPath());
            BatchAttemptStore attempts = new BatchAttemptStore(directory, path -> {
                if (path.equals(failAt.get())) throw new IOException("Injected attempt sync failure");
            });
            try (EditJournalStore.OperationGuard operation = fixture.journals.acquireOperation()) {
                DraftPreparationCheck held = () -> fixture.journals.requireOperation(operation);
                assertThrows(BatchRecordDurability.Unverified.class, () -> attempts.begin(PLAN, held));
                BatchAttemptStore.Attempt observed = attempts.read(PLAN);
                assertEquals(BatchAttemptStore.State.STARTED, observed.state);
                assertEquals(1L, observed.number);
                byte[] original = Files.readAllBytes(record);

                failAt.set(record.toRealPath());
                assertThrows(BatchRecordDurability.Unverified.class, () -> attempts.begin(PLAN, held));
                assertArrayEquals(original, Files.readAllBytes(record));
                assertEquals(0L, partials(directory));

                failAt.set(null);
                assertEquals(2L, attempts.begin(PLAN, held));
                assertEquals(2L, attempts.read(PLAN).number);
            }
        }
    }

    @Test public void visibleOutcomeMustBeReforcedBeforeIdempotentSuccess() throws Exception {
        try (Fixture fixture = new Fixture()) {
            Path directory = fixture.root.resolve("outcomes");
            Path record = directory.resolve(PLAN.id + "." + ITEM.reviewId + ".outcome");
            AtomicReference<Path> failAt = new AtomicReference<>(fixture.root.toRealPath());
            BatchOutcomeStore outcomes = new BatchOutcomeStore(directory, path -> {
                if (path.equals(failAt.get())) throw new IOException("Injected outcome sync failure");
            });
            try (EditJournalStore.OperationGuard operation = fixture.journals.acquireOperation()) {
                DraftPreparationCheck held = () -> fixture.journals.requireOperation(operation);
                BatchOutcomeStore.Status expected = BatchOutcomeStore.Status.NO_CHANGE;
                assertThrows(BatchRecordDurability.Unverified.class, () -> outcomes.record(PLAN, ITEM, expected, held));
                assertEquals(expected, outcomes.read(PLAN, ITEM));
                byte[] original = Files.readAllBytes(record);

                failAt.set(record.toRealPath());
                assertThrows(BatchRecordDurability.Unverified.class, () -> outcomes.record(PLAN, ITEM, expected, held));
                assertArrayEquals(original, Files.readAllBytes(record));
                assertEquals(0L, partials(directory));

                failAt.set(null);
                outcomes.record(PLAN, ITEM, expected, held);
                assertArrayEquals(original, Files.readAllBytes(record));
                assertThrows(IOException.class, () -> outcomes.record(PLAN, ITEM, BatchOutcomeStore.Status.COMMITTED, held));
                assertEquals(expected, outcomes.read(PLAN, ITEM));
            }
        }
    }
}
