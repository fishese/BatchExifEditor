package cc.fishese.photometadataeditor;

import android.os.Build;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import cc.fishese.photometadataeditor.TimestampTransactionInspector.Classification;
import cc.fishese.photometadataeditor.TimestampTransactionInspector.Observation;
import cc.fishese.photometadataeditor.TimestampTransactionJournal.Envelope;
import cc.fishese.photometadataeditor.TimestampTransactionJournal.History;
import cc.fishese.photometadataeditor.TimestampTransactionJournal.Snapshot;
import cc.fishese.photometadataeditor.TimestampTransactionJournal.Stamp;
import cc.fishese.photometadataeditor.TimestampTransactionJournal.State;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.stream.Stream;
import org.junit.Test;
import org.junit.runner.RunWith;
import static org.junit.Assert.*;
import static org.junit.Assume.assumeFalse;
import static org.junit.Assume.assumeTrue;

@RunWith(AndroidJUnit4.class)
public final class TimestampTransactionInspectorInstrumentedTest {
    private static final String PHOTO = "1".repeat(32);
    private static final String TRANSACTION = "2".repeat(32);
    private static final String REVIEW_DIGEST = "3".repeat(64);

    @Test public void disabledBuildRejectsBeforeCheckingInputs() {
        assumeFalse(enabled());
        IOException failed = assertThrows(IOException.class, () ->
            TimestampTransactionInspector.inspect(null, null, null, null, null, null, null));
        assertEquals("Timestamp transaction experiment is unavailable", failed.getMessage());
    }

    @Test public void reopenedAttemptNeedsReviewEvenWithAnEarlierReceipt() throws Exception {
        assumeTrue(enabled());
        try (Fixture f = new Fixture()) {
            f.writeUntil(State.MTIME_ATTEMPT);
            Path persistedIntent = f.namespace.resolve(TRANSACTION + ".3.record");
            byte[] before = Files.readAllBytes(persistedIntent);

            Observation result = f.inspect();
            assertEquals(Classification.NEEDS_REVIEW, result.classification);
            assertEquals(State.MTIME_ATTEMPT, result.history.last());
            assertTrue(result.history.lastReceipt().same(f.edited));
            assertArrayEquals(before, Files.readAllBytes(persistedIntent));
            assertFalse(Files.exists(f.namespace.resolve(TRANSACTION + ".4.claim")));
        }
    }

    @Test public void reportsPreparedAndCommittedEvidenceWithoutReusingAStaleHead() throws Exception {
        assumeTrue(enabled());
        try (Fixture prepared = new Fixture(); Fixture committed = new Fixture()) {
            prepared.writeUntil(State.PREPARED);
            assertEquals(Classification.PREPARED, prepared.inspect().classification);

            History earlier = committed.writeUntil(State.COMMITTED);
            Observation result = committed.inspect();
            assertEquals(Classification.RECEIPT_PRESENT, result.classification);
            assertEquals(State.COMMITTED, result.history.last());
            assertTrue(result.history.lastReceipt().mtime.same(committed.target));
            assertThrows(IOException.class, () -> committed.inspect(REVIEW_DIGEST, earlier));
            assertThrows(IOException.class, () -> committed.inspect("4".repeat(64), null));
            assertEquals(Classification.RECEIPT_PRESENT,
                committed.inspect(REVIEW_DIGEST, result.history).classification);
        }
    }

    @Test public void absentAndMissingLockEvidenceNeverCreatesAnything() throws Exception {
        assumeTrue(enabled());
        try (Fixture f = new Fixture()) {
            assertEquals(Classification.NEEDS_REVIEW, f.inspect().classification);
            assertFalse(Files.exists(f.namespace, LinkOption.NOFOLLOW_LINKS));
            f.writeUntil(State.PREPARED);
            Files.delete(f.lock);
            assertEquals(Classification.NEEDS_REVIEW, f.inspect().classification);
            assertFalse(Files.exists(f.lock, LinkOption.NOFOLLOW_LINKS));
            assertTrue(Files.isRegularFile(f.namespace.resolve(TRANSACTION + ".0.record")));
        }
    }

    @Test public void partialOrUnknownEvidenceBlocksOtherwiseCompleteHistory() throws Exception {
        assumeTrue(enabled());
        try (Fixture f = new Fixture()) {
            f.writeUntil(State.PREPARED);
            Path unknown = f.namespace.resolve("backup-" + TRANSACTION + ".data");
            Files.write(unknown, new byte[]{1, 2, 3});
            Observation unknownResult = f.inspect();
            assertEquals(Classification.NEEDS_REVIEW, unknownResult.classification);
            assertNull(unknownResult.history);
            assertArrayEquals(new byte[]{1, 2, 3}, Files.readAllBytes(unknown));
            Files.delete(unknown);

            Files.delete(f.namespace.resolve(TRANSACTION + ".0.record"));
            Observation partialResult = f.inspect();
            assertEquals(Classification.NEEDS_REVIEW, partialResult.classification);
            assertNull(partialResult.history);
            assertTrue(Files.isRegularFile(f.namespace.resolve(TRANSACTION + ".0.claim")));
        }
    }

    @Test public void reportsExactTerminalReceiptAfterReopening() throws Exception {
        assumeTrue(enabled());
        try (Fixture f = new Fixture()) {
            f.writeUntil(State.RESTORED);
            Observation result = f.inspect();
            assertEquals(Classification.TERMINAL_RECEIPT_PRESENT, result.classification);
            assertEquals(State.RESTORED, result.history.last());
            assertTrue(f.original.mtime.same(result.history.lastReceipt().mtime));
        }
    }

    @Test public void existingGuardRefusesPublishingAndEffectSync() throws Exception {
        assumeTrue(enabled());
        try (Fixture f = new Fixture()) {
            f.writeUntil(State.PREPARED);
            try (EditJournalStore.OperationGuard operation = f.store.acquireOperation();
                 EditJournalStore.Guard photo = f.store.acquire(PHOTO)) {
                assertThrows(IOException.class, () ->
                    TimestampTransactionInspector.inspect(f.store, operation, photo, TRANSACTION,
                        TRANSACTION, REVIEW_DIGEST, null));
                TimestampTransactionJournal journal =
                    TimestampTransactionJournal.openExistingWithinOperation(f.store, operation, photo, PHOTO);
                try (TimestampTransactionJournal.Guard guard = journal.acquire()) {
                    History current = journal.read(guard, TRANSACTION);
                    assertThrows(IOException.class, () -> journal.begin(guard, f.envelope, f.original));
                    assertThrows(IOException.class, () -> journal.append(guard, current, State.ABORTED, f.original));
                    assertThrows(IOException.class, () -> journal.verifyDurable(guard, current));
                    assertThrows(IOException.class, operation::close);
                    assertThrows(IOException.class, photo::close);
                    TimestampTransactionJournal.sameHead(current, journal.read(guard, TRANSACTION));
                }
            }
            assertEquals(Classification.PREPARED, f.inspect().classification);
            assertFalse(Files.exists(f.namespace.resolve(TRANSACTION + ".1.claim")));
        }
    }

    private static boolean enabled() {
        return BuildConfig.DEBUG && BuildConfig.WRITE_ACCEPTANCE && BuildConfig.MTIME_PROTOTYPE
            && Build.VERSION.SDK_INT >= 31;
    }

    private static final class Fixture implements AutoCloseable {
        private final Path base = Files.createTempDirectory(InstrumentationRegistry.getInstrumentation()
            .getTargetContext().getCacheDir().toPath(), "pme-timestamp-inspect-").toRealPath();
        private final Path root = base.resolve("private-draft-reviews");
        final Path namespace = root.resolve("timestamp-transactions");
        final Path lock = namespace.resolve("timestamp-operation.lock");
        final EditJournalStore store = new EditJournalStore(root.resolve("journals"));
        private final Stamp originalTime = new Stamp(1700000000L, 123456789);
        final Stamp target = new Stamp(1700000001L, 987654321);
        final Snapshot original = new Snapshot(1, 2, 3, "4".repeat(64), "boot-mount", originalTime, originalTime);
        final Snapshot edited = new Snapshot(1, 2, 4, "5".repeat(64), "boot-mount", originalTime, target);
        private final Snapshot output = new Snapshot(1, 2, 4, edited.sha256, "boot-mount", target, target);
        final Envelope envelope = new Envelope(TRANSACTION, REVIEW_DIGEST,
            "content://media/external_primary/images/media/42", "/storage/emulated/0",
            "/storage/emulated/0/Pictures/fixture.jpg", "fixture.jpg", original, edited.size,
            edited.sha256, original.sha256, target);

        Fixture() throws IOException {}

        History writeUntil(State stop) throws Exception {
            try (EditJournalStore.OperationGuard operation = store.acquireOperation();
                 EditJournalStore.Guard photo = store.acquire(PHOTO)) {
                TimestampTransactionJournal journal = TimestampTransactionJournal.openNewWithinOperation(store, operation);
                try (TimestampTransactionJournal.Guard guard = journal.acquire()) {
                    History prepared = journal.begin(guard, envelope, original);
                    if (stop == State.PREPARED) return prepared;
                    History bytesIntent = journal.append(guard, prepared, State.BYTE_ATTEMPT, null);
                    History verified = journal.append(guard, bytesIntent, State.BYTES_VERIFIED, edited);
                    History timeIntent = journal.append(guard, verified, State.MTIME_ATTEMPT, null);
                    if (stop == State.MTIME_ATTEMPT) return prepared;
                    History outputVerified = journal.append(guard, timeIntent, State.OUTPUT_VERIFIED, output);
                    History committed = journal.append(guard, outputVerified, State.COMMITTED, null);
                    if (stop == State.RESTORED) {
                        History restoreBytes = journal.append(guard, committed, State.RESTORE_BYTES_ATTEMPT, null);
                        Snapshot backup = new Snapshot(original.device, original.inode, original.size,
                            original.sha256, original.bootMount, target, target);
                        History backupVerified = journal.append(guard, restoreBytes, State.RESTORE_BYTES_VERIFIED, backup);
                        History restoreTime = journal.append(guard, backupVerified, State.RESTORE_MTIME_ATTEMPT, null);
                        Snapshot restored = new Snapshot(original.device, original.inode, original.size,
                            original.sha256, original.bootMount, originalTime, target);
                        journal.append(guard, restoreTime, State.RESTORED, restored);
                    }
                    return prepared;
                }
            }
        }

        Observation inspect() throws Exception {
            return inspect(REVIEW_DIGEST, null);
        }

        Observation inspect(String expectedReviewDigest, History previouslyObserved) throws Exception {
            try (EditJournalStore.OperationGuard operation = store.acquireOperation();
                 EditJournalStore.Guard photo = store.acquire(PHOTO)) {
                return TimestampTransactionInspector.inspect(store, operation, photo, PHOTO, TRANSACTION,
                    expectedReviewDigest, previouslyObserved);
            }
        }

        @Override public void close() throws IOException {
            try (Stream<Path> files = Files.walk(base)) {
                for (Path path : files.sorted(Comparator.reverseOrder()).toArray(Path[]::new)) Files.delete(path);
            }
        }
    }
}
