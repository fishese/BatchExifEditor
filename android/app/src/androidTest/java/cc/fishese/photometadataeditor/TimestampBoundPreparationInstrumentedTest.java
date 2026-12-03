package cc.fishese.photometadataeditor;

import android.os.Build;
import android.system.Os;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import cc.fishese.photometadataeditor.TimestampTransactionInspector.Classification;
import cc.fishese.photometadataeditor.TimestampTransactionInspector.Observation;
import cc.fishese.photometadataeditor.TimestampTransactionJournal.Envelope;
import cc.fishese.photometadataeditor.TimestampTransactionJournal.History;
import cc.fishese.photometadataeditor.TimestampTransactionJournal.Snapshot;
import cc.fishese.photometadataeditor.TimestampTransactionJournal.Stamp;
import cc.fishese.photometadataeditor.TimestampTransactionJournal.State;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;
import org.junit.Test;
import org.junit.runner.RunWith;
import static org.junit.Assert.*;
import static org.junit.Assume.assumeFalse;
import static org.junit.Assume.assumeTrue;

@RunWith(AndroidJUnit4.class)
public final class TimestampBoundPreparationInstrumentedTest {
    private static final String REVIEW = "1".repeat(32), TRANSACTION = "2".repeat(32), OTHER = "3".repeat(32);
    private static final String REVIEW_DIGEST = "4".repeat(64);
    private static final byte[] ORIGINAL = { (byte) 0xff, (byte) 0xd8, 1, 2, (byte) 0xff, (byte) 0xd9 };

    @Test public void disabledBuildRejectsBeforeReadingInputs() {
        assumeFalse(enabled());
        IOException failure = assertThrows(IOException.class,
            () -> TimestampTransactionJournal.prepareBound(null, null, null, null, null, null));
        assertEquals("Timestamp transaction experiment is unavailable", failure.getMessage());
    }

    @Test public void publishesOnlyBoundPreparedEvidenceAndInspectsWithReadOnlyCheckpoint() throws Exception {
        assumeTrue(enabled());
        try (Fixture f = new Fixture(); Fixture legacy = new Fixture()) {
            History prepared = f.prepare();
            assertEquals(State.PREPARED, prepared.last());
            assertEquals(3, ByteBuffer.wrap(Files.readAllBytes(f.record(0))).getInt(4));
            assertEquals(REVIEW, prepared.backupBinding.reviewId);
            assertEquals(prepared.backupBinding.checkpointSha256, sha256(Files.readAllBytes(f.checkpoint)));
            assertArrayEquals(ORIGINAL, Files.readAllBytes(f.backup));
            assertFalse(Files.exists(f.claim(1)));

            Os.chmod(f.checkpoint.toString(), 0400);
            Observation reopened = f.inspect(REVIEW, prepared);
            assertEquals(Classification.PREPARED, reopened.classification);
            assertEquals(prepared.backupBinding.checkpointSha256, reopened.history.backupBinding.checkpointSha256);
            assertEquals(Classification.NEEDS_REVIEW, f.inspect(OTHER, null).classification);
            assertThrows(IOException.class, () -> f.inspect(REVIEW, legacy.publishV2(false)));
            assertThrows(LegacyTimestampQuarantine.Blocked.class, f::prepare);
        }
    }

    @Test public void v2RemainsReadableAndCannotAcquireABackupBindingByFilenames() throws Exception {
        assumeTrue(enabled());
        try (Fixture f = new Fixture()) {
            History old = f.publishV2(false);
            assertNull(old.backupBinding);
            assertEquals(Classification.PREPARED, f.inspect(REVIEW, old).classification);
            Files.write(f.backup, ORIGINAL);
            assertNeedsReview(f);
            Files.write(f.checkpoint, new byte[]{1});
            assertNeedsReview(f);
            assertArrayEquals(ORIGINAL, Files.readAllBytes(f.backup));
        }
    }

    @Test public void rejectsMissingBackupHalfUnknownEntriesAndBackupReplacement() throws Exception {
        assumeTrue(enabled());
        try (Fixture f = new Fixture()) {
            f.prepare();
            Path unknown = Files.write(f.namespace.resolve("unrecognized.data"), new byte[]{7});
            assertNeedsReview(f);
            Files.delete(unknown);
            Path retainedCheckpoint = f.root.resolve("retained-checkpoint");
            Files.move(f.checkpoint, retainedCheckpoint);
            assertNeedsReview(f);
            Files.move(retainedCheckpoint, f.checkpoint);
            assertEquals(Classification.PREPARED, f.inspect(REVIEW, null).classification);
            Path retainedBackup = f.root.resolve("retained-backup");
            Files.move(f.backup, retainedBackup);
            assertNeedsReview(f);
            Files.write(f.backup, ORIGINAL);
            assertNeedsReview(f);
            assertArrayEquals(ORIGINAL, Files.readAllBytes(retainedBackup));
        }
    }

    @Test public void rejectsTamperedBackupDigestAndMixedRecordVersionsEvenWithValidChecksums() throws Exception {
        assumeTrue(enabled());
        try (Fixture f = new Fixture(); Fixture legacy = new Fixture()) {
            f.prepare();
            byte[] prepared = Files.readAllBytes(f.record(0));
            byte[] tampered = prepared.clone();
            int envelopeLength = ByteBuffer.wrap(tampered).getInt(44);
            int digestOffset = 48 + envelopeLength + Integer.BYTES + REVIEW.length() + Integer.BYTES;
            tampered[digestOffset] = tampered[digestOffset] == '0' ? (byte) '1' : (byte) '0';
            f.rewriteRecord(0, tampered);
            assertNeedsReview(f);
            f.rewriteRecord(0, prepared);
            assertEquals(Classification.PREPARED, f.inspect(REVIEW, null).classification);

            legacy.publishV2(true);
            byte[] mixed = Files.readAllBytes(legacy.record(1));
            byte[] head = Files.readAllBytes(f.claim(0));
            System.arraycopy(head, 0, mixed, 12, head.length);
            f.rewriteRecord(1, mixed);
            assertNeedsReview(f);
        }
    }

    @Test public void backupCheckpointAndAncestorSyncFailuresNeverPublishPrepared() throws Exception {
        assumeTrue(enabled());
        for (String failurePoint : List.of("backup", "checkpoint", "draft")) {
            try (Fixture f = new Fixture()) {
                Path failPath = failurePoint.equals("backup") ? f.backup
                    : failurePoint.equals("checkpoint") ? f.checkpoint : f.root;
                assertThrows(IOException.class, () -> f.prepare(path -> {
                    if (path.equals(failPath)) throw new IOException("Injected sync failure");
                }, null));
                assertFalse(Files.exists(f.claim(0)));
                assertFalse(Files.exists(f.record(0)));
                assertArrayEquals(ORIGINAL, Files.readAllBytes(f.backup));
                assertNeedsReview(f);
                assertThrows(LegacyTimestampQuarantine.Blocked.class, f::prepare);
            }
        }
    }

    @Test public void preparedSyncFailureReturnsNoHistoryAndRetainsBothBackupFiles() throws Exception {
        assumeTrue(enabled());
        try (Fixture f = new Fixture()) {
            AtomicInteger syncs = new AtomicInteger();
            assertThrows(IOException.class, () -> f.prepare(path -> {}, () -> {
                if (syncs.incrementAndGet() == 2) throw new IOException("Injected PREPARED sync failure");
            }));
            assertArrayEquals(ORIGINAL, Files.readAllBytes(f.backup));
            assertTrue(Files.isRegularFile(f.checkpoint));
            assertTrue(Files.isRegularFile(f.record(0)));
            // A fresh inspection can report complete readable evidence even though publication failed.
            assertEquals(Classification.PREPARED, f.inspect(REVIEW, null).classification);
            assertFalse(Files.exists(f.claim(1)));
            assertThrows(LegacyTimestampQuarantine.Blocked.class, f::prepare);
        }
    }

    @Test public void photoLockReplacementDuringPreparedClaimSyncStopsPublication() throws Exception {
        assumeTrue(enabled());
        try (Fixture f = new Fixture()) {
            IOException failure = assertThrows(IOException.class, () -> f.prepare(path -> {}, () -> {
                Path photoLock = f.root.resolve("journals").resolve(REVIEW + ".lock");
                Files.move(photoLock, f.root.resolve("old-photo-lock"));
                Files.createFile(photoLock);
            }));
            assertEquals("Photo journal lock file changed", failure.getMessage());
            assertTrue(Files.isRegularFile(f.claim(0)));
            assertFalse(Files.exists(f.record(0)));
            assertArrayEquals(ORIGINAL, Files.readAllBytes(f.backup));
            assertNeedsReview(f);
        }
    }

    private static boolean enabled() {
        return BuildConfig.DEBUG && BuildConfig.WRITE_ACCEPTANCE && BuildConfig.MTIME_PROTOTYPE && Build.VERSION.SDK_INT >= 31;
    }

    private static void assertNeedsReview(Fixture f) throws Exception {
        Observation observation = f.inspect(REVIEW, null);
        assertEquals(Classification.NEEDS_REVIEW, observation.classification);
        assertNull(observation.history);
    }

    private static String sha256(byte[] bytes) throws Exception {
        StringBuilder hex = new StringBuilder(64);
        for (byte value : MessageDigest.getInstance("SHA-256").digest(bytes))
            hex.append(String.format(java.util.Locale.ROOT, "%02x", value & 0xff));
        return hex.toString();
    }

    static final class Fixture implements AutoCloseable {
        final Path root = Files.createTempDirectory(InstrumentationRegistry.getInstrumentation()
            .getTargetContext().getFilesDir().toPath(), "pme-timestamp-bound-").toRealPath();
        final Path namespace = root.resolve("timestamp-transactions");
        final Path backup = namespace.resolve(TimestampBackupCheckpoint.dataName(TRANSACTION));
        final Path checkpoint = namespace.resolve(TimestampBackupCheckpoint.checkpointName(TRANSACTION));
        final EditJournalStore store = new EditJournalStore(root.resolve("journals"));
        final Envelope review;

        Fixture() throws Exception { this(ORIGINAL); }

        Fixture(byte[] staged) throws Exception {
            String digest = sha256(ORIGINAL);
            Snapshot original = new Snapshot(17, 12345, ORIGINAL.length, digest, "private-test-boot-mount",
                new Stamp(1700000000L, 123456789), new Stamp(1700000001L, 987654321));
            review = new Envelope(TRANSACTION, REVIEW_DIGEST, "content://media/external_primary/images/media/42",
                "/storage/emulated/0", "/storage/emulated/0/Pictures/fixture.jpg", "fixture.jpg", original,
                staged.length, sha256(staged), digest, new Stamp(1730615414L, 456789123));
        }

        Path record(int index) { return namespace.resolve(TRANSACTION + "." + index + ".record"); }
        Path claim(int index) { return namespace.resolve(TRANSACTION + "." + index + ".claim"); }

        History prepare() throws Exception {
            try (EditJournalStore.OperationGuard operation = store.acquireOperation(); EditJournalStore.Guard photo = store.acquire(REVIEW)) {
                return TimestampTransactionJournal.prepareBound(store, operation, photo, REVIEW, review,
                    new ByteArrayInputStream(ORIGINAL));
            }
        }

        History prepare(PrivateDraftDurability.BeforeSync backupProbe, TimestampTransactionJournal.BeforeDirectorySync journalProbe)
            throws Exception {
            try (EditJournalStore.OperationGuard operation = store.acquireOperation(); EditJournalStore.Guard photo = store.acquire(REVIEW)) {
                return TimestampTransactionJournal.prepareBoundWithSyncProbesForTest(store, operation, photo, REVIEW, review,
                    new ByteArrayInputStream(ORIGINAL), backupProbe, journalProbe);
            }
        }

        History publishV2(boolean attempt) throws Exception {
            try (EditJournalStore.OperationGuard operation = store.acquireOperation(); EditJournalStore.Guard photo = store.acquire(REVIEW)) {
                TimestampTransactionJournal journal = TimestampTransactionJournal.openNewWithinOperation(store, operation);
                try (TimestampTransactionJournal.Guard guard = journal.acquire()) {
                    History prepared = journal.begin(guard, review, review.original);
                    return attempt ? journal.append(guard, prepared, State.BYTE_ATTEMPT, null) : prepared;
                }
            }
        }

        Observation inspect(String id, History previous) throws Exception {
            try (EditJournalStore.OperationGuard operation = store.acquireOperation(); EditJournalStore.Guard photo = store.acquire(id)) {
                return TimestampTransactionInspector.inspect(store, operation, photo, id, TRANSACTION, REVIEW_DIGEST, previous);
            }
        }

        void rewriteRecord(int index, byte[] encoded) throws Exception {
            byte[] body = Arrays.copyOf(encoded, encoded.length - 32);
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(body);
            System.arraycopy(digest, 0, encoded, body.length, digest.length);
            Files.write(record(index), encoded);
            Files.write(claim(index), digest);
        }

        @Override public void close() throws IOException {
            try (Stream<Path> paths = Files.walk(root)) {
                for (Path path : paths.sorted(Comparator.reverseOrder()).toArray(Path[]::new)) Files.delete(path);
            }
        }
    }
}
