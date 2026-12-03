package cc.fishese.photometadataeditor;

import android.os.Build;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import cc.fishese.photometadataeditor.TimestampTransactionJournal.Envelope;
import cc.fishese.photometadataeditor.TimestampTransactionJournal.Snapshot;
import cc.fishese.photometadataeditor.TimestampTransactionJournal.Stamp;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.stream.Stream;
import org.junit.Test;
import org.junit.runner.RunWith;
import static org.junit.Assert.*;
import static org.junit.Assume.assumeFalse;
import static org.junit.Assume.assumeTrue;

@RunWith(AndroidJUnit4.class)
public final class TimestampBackupCheckpointInstrumentedTest {
    private static final String REVIEW = "1".repeat(32);
    private static final String TRANSACTION = "2".repeat(32);
    private static final String OTHER = "3".repeat(32);
    private static final byte[] ORIGINAL = { (byte) 0xff, (byte) 0xd8, 1, 2, (byte) 0xff, (byte) 0xd9 };
    private static final Stamp TARGET = new Stamp(1730615414L, 456789123);

    @Test public void disabledBuildDoesNotOpenInputsOrNamespace() throws Exception {
        assumeFalse(enabled());
        IOException failure = assertThrows(IOException.class, () -> TimestampBackupCheckpoint.publish(
            null, null, null, null, null, null));
        assertEquals("Timestamp backup experiment is unavailable", failure.getMessage());
        assertThrows(IOException.class, () -> TimestampBackupCheckpoint.verifyDurable(null, null, null, null, null, null));
    }

    @Test public void publishesAndReverifiesWithFreshOperationGuards() throws Exception {
        assumeTrue(enabled());
        try (Fixture f = new Fixture()) {
            List<Path> syncs = new ArrayList<>();
            String digest;
            try (EditJournalStore.OperationGuard operation = f.store.acquireOperation();
                 EditJournalStore.Guard photo = f.store.acquire(REVIEW)) {
                digest = TimestampBackupCheckpoint.publishWithSyncProbeForTest(f.store, operation, photo, REVIEW,
                    f.envelope, stream(ORIGINAL), syncs::add);
                assertEquals(LegacyTimestampQuarantine.Kind.TIMESTAMP_EVIDENCE,
                    f.store.observeTimestampEvidence(operation).kind);
            }
            assertArrayEquals(ORIGINAL, Files.readAllBytes(f.backup));
            assertEquals(List.of(f.backup, f.namespace, f.checkpoint, f.namespace,
                f.root, f.root.getParent(), f.root.getParent().getParent()), syncs);
            assertTrue(digest.matches("[a-f0-9]{64}"));
            f.verify(digest);
        }
    }

    @Test public void bindsThePhotoReviewTransactionAndExactTarget() throws Exception {
        assumeTrue(enabled());
        try (Fixture f = new Fixture()) {
            String digest = f.publish(ORIGINAL);
            Envelope changed = envelope(TRANSACTION, new Stamp(TARGET.seconds, TARGET.nanos + 1));
            Envelope differentTransaction = envelope(OTHER, TARGET);
            try (EditJournalStore.OperationGuard operation = f.store.acquireOperation();
                 EditJournalStore.Guard photo = f.store.acquire(REVIEW);
                 EditJournalStore.Guard differentPhoto = f.store.acquire(OTHER)) {
                assertThrows(IOException.class, () -> TimestampBackupCheckpoint.verifyDurable(
                    f.store, operation, photo, REVIEW, changed, digest));
                assertThrows(IOException.class, () -> TimestampBackupCheckpoint.verifyDurable(
                    f.store, operation, photo, REVIEW, differentTransaction, digest));
                assertThrows(IOException.class, () -> TimestampBackupCheckpoint.verifyDurable(
                    f.store, operation, differentPhoto, OTHER, f.envelope, digest));
            }
            f.verify(digest);
        }
    }

    @Test public void rejectsCorruptCheckpointAndCorruptBackup() throws Exception {
        assumeTrue(enabled());
        try (Fixture f = new Fixture()) {
            String digest = f.publish(ORIGINAL);
            byte[] checkpoint = Files.readAllBytes(f.checkpoint);
            byte[] corrupt = checkpoint.clone();
            corrupt[corrupt.length - 1] ^= 1;
            Files.write(f.checkpoint, corrupt, StandardOpenOption.WRITE);
            assertThrows(IOException.class, () -> f.verify(digest));
            assertArrayEquals(corrupt, Files.readAllBytes(f.checkpoint));

            Files.write(f.checkpoint, checkpoint, StandardOpenOption.WRITE);
            byte[] corruptBackup = ORIGINAL.clone();
            corruptBackup[2] ^= 1;
            Files.write(f.backup, corruptBackup, StandardOpenOption.WRITE);
            assertThrows(IOException.class, () -> f.verify(digest));
            assertArrayEquals(corruptBackup, Files.readAllBytes(f.backup));
        }
    }

    @Test public void rejectsBackupReplacementWithIdenticalBytes() throws Exception {
        assumeTrue(enabled());
        try (Fixture f = new Fixture()) {
            String digest = f.publish(ORIGINAL);
            Path retained = f.root.resolve("retained-backup");
            Files.move(f.backup, retained);
            Files.write(f.backup, ORIGINAL, StandardOpenOption.CREATE_NEW);
            assertThrows(IOException.class, () -> f.verify(digest));
            assertArrayEquals(ORIGINAL, Files.readAllBytes(retained));
            assertArrayEquals(ORIGINAL, Files.readAllBytes(f.backup));
        }
    }

    @Test public void wrongOriginalLeavesPartialEvidenceAndBlocksRetry() throws Exception {
        assumeTrue(enabled());
        try (Fixture f = new Fixture()) {
            byte[] changed = ORIGINAL.clone();
            changed[2] ^= 1;
            assertThrows(IOException.class, () -> f.publish(changed));
            assertArrayEquals(changed, Files.readAllBytes(f.backup));
            assertFalse(Files.exists(f.checkpoint, LinkOption.NOFOLLOW_LINKS));
            assertThrows(LegacyTimestampQuarantine.Blocked.class, () -> f.publish(ORIGINAL));
            assertArrayEquals(changed, Files.readAllBytes(f.backup));
        }
    }

    @Test public void directorySyncFailureRetainsCompleteFilesWithoutPublishingFingerprint() throws Exception {
        assumeTrue(enabled());
        try (Fixture f = new Fixture()) {
            try (EditJournalStore.OperationGuard operation = f.store.acquireOperation();
                 EditJournalStore.Guard photo = f.store.acquire(REVIEW)) {
                IOException failure = assertThrows(IOException.class, () -> TimestampBackupCheckpoint.publishWithSyncProbeForTest(
                    f.store, operation, photo, REVIEW, f.envelope, stream(ORIGINAL), path -> {
                        if (path.equals(f.root)) throw new IOException("Injected draft directory sync failure");
                    }));
                assertEquals("Injected draft directory sync failure", failure.getMessage());
            }
            byte[] retained = Files.readAllBytes(f.checkpoint);
            assertTrue(retained.length > 0);
            assertArrayEquals(ORIGINAL, Files.readAllBytes(f.backup));
            assertThrows(LegacyTimestampQuarantine.Blocked.class, () -> f.publish(ORIGINAL));
            assertArrayEquals(retained, Files.readAllBytes(f.checkpoint));
        }
    }

    @Test public void guardLossStopsBeforeCheckpointCreation() throws Exception {
        assumeTrue(enabled());
        try (Fixture f = new Fixture(); EditJournalStore.OperationGuard operation = f.store.acquireOperation();
             EditJournalStore.Guard photo = f.store.acquire(REVIEW)) {
            assertThrows(IOException.class, () -> TimestampBackupCheckpoint.publishWithSyncProbeForTest(
                f.store, operation, photo, REVIEW, f.envelope, stream(ORIGINAL), path -> {
                    if (path.equals(f.namespace)) photo.close();
                }));
            assertArrayEquals(ORIGINAL, Files.readAllBytes(f.backup));
            assertFalse(Files.exists(f.checkpoint, LinkOption.NOFOLLOW_LINKS));
        }
    }

    @Test public void namespaceReplacementStopsPublicationAndKeepsOriginalEvidence() throws Exception {
        assumeTrue(enabled());
        try (Fixture f = new Fixture(); EditJournalStore.OperationGuard operation = f.store.acquireOperation();
             EditJournalStore.Guard photo = f.store.acquire(REVIEW)) {
            Path retained = f.root.resolve("retained-namespace");
            assertThrows(IOException.class, () -> TimestampBackupCheckpoint.publishWithSyncProbeForTest(
                f.store, operation, photo, REVIEW, f.envelope, stream(ORIGINAL), path -> {
                    if (path.equals(f.root)) {
                        Files.move(f.namespace, retained);
                        Files.createDirectory(f.namespace);
                    }
                }));
            assertArrayEquals(ORIGINAL, Files.readAllBytes(retained.resolve(f.backup.getFileName())));
            assertTrue(Files.isRegularFile(retained.resolve(f.checkpoint.getFileName()), LinkOption.NOFOLLOW_LINKS));
            assertFalse(Files.exists(f.checkpoint, LinkOption.NOFOLLOW_LINKS));
        }
    }

    private static boolean enabled() {
        return BuildConfig.DEBUG && BuildConfig.WRITE_ACCEPTANCE && BuildConfig.MTIME_PROTOTYPE
            && Build.VERSION.SDK_INT >= 31;
    }

    private static ByteArrayInputStream stream(byte[] bytes) { return new ByteArrayInputStream(bytes); }

    private static Envelope envelope(String transaction, Stamp target) throws Exception {
        String digest = OriginalStreamDigest.read(stream(ORIGINAL), ORIGINAL.length);
        Snapshot original = new Snapshot(17, 12345, ORIGINAL.length, digest, "private-test-boot-mount",
            new Stamp(1700000000L, 123456789), new Stamp(1700000001L, 987654321));
        return new Envelope(transaction, "4".repeat(64), "content://media/external_primary/images/media/42",
            "/storage/emulated/0", "/storage/emulated/0/Pictures/fixture.jpg", "fixture.jpg", original,
            ORIGINAL.length, digest, digest, target);
    }

    private static final class Fixture implements AutoCloseable {
        final Path root = Files.createTempDirectory(InstrumentationRegistry.getInstrumentation()
            .getTargetContext().getFilesDir().toPath(), "pme-timestamp-backup-").toRealPath();
        final Path namespace = root.resolve("timestamp-transactions");
        final Path backup = namespace.resolve("backup-" + TRANSACTION + ".data");
        final Path checkpoint = namespace.resolve("backup-" + TRANSACTION + ".checkpoint");
        final EditJournalStore store = new EditJournalStore(root.resolve("journals"));
        final Envelope envelope = envelope(TRANSACTION, TARGET);

        Fixture() throws Exception {}

        String publish(byte[] bytes) throws Exception {
            try (EditJournalStore.OperationGuard operation = store.acquireOperation();
                 EditJournalStore.Guard photo = store.acquire(REVIEW)) {
                return TimestampBackupCheckpoint.publish(store, operation, photo, REVIEW, envelope, stream(bytes));
            }
        }

        void verify(String digest) throws Exception {
            try (EditJournalStore.OperationGuard operation = store.acquireOperation();
                 EditJournalStore.Guard photo = store.acquire(REVIEW)) {
                TimestampBackupCheckpoint.verifyDurable(store, operation, photo, REVIEW, envelope, digest);
            }
        }

        @Override public void close() throws IOException {
            try (Stream<Path> paths = Files.walk(root)) {
                for (Path path : paths.sorted(Comparator.reverseOrder()).toArray(Path[]::new)) Files.delete(path);
            }
        }
    }
}
