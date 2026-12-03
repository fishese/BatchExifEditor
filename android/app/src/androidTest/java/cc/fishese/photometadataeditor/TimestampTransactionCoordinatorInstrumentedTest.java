package cc.fishese.photometadataeditor;

import android.os.Build;
import android.system.Os;
import android.system.StructStat;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import cc.fishese.photometadataeditor.TimestampTransactionJournal.BeforeDirectorySync;
import cc.fishese.photometadataeditor.TimestampTransactionJournal.Envelope;
import cc.fishese.photometadataeditor.TimestampTransactionJournal.History;
import cc.fishese.photometadataeditor.TimestampTransactionJournal.Snapshot;
import cc.fishese.photometadataeditor.TimestampTransactionJournal.Stamp;
import cc.fishese.photometadataeditor.TimestampTransactionJournal.State;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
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

/** Real private fixture bytes and journal fsync, with exact time modeled in the fake backend. */
@RunWith(AndroidJUnit4.class)
public final class TimestampTransactionCoordinatorInstrumentedTest {
    private static final String REVIEW = "1".repeat(32), TRANSACTION = "2".repeat(32);
    private static final byte[] ORIGINAL = { (byte) 0xff, (byte) 0xd8, 1, 2, (byte) 0xff, (byte) 0xd9 };
    private static final byte[] STAGED = { (byte) 0xff, (byte) 0xd8, 3, 4, 5, (byte) 0xff, (byte) 0xd9 };
    private static final Stamp INITIAL = new Stamp(1700000000L, 123456789);
    private static final Stamp TARGET = new Stamp(1730615414L, 456789123);

    @Test public void disabledBuildDoesNotOpenJournalOrBackend() throws Exception {
        assumeFalse(enabled());
        try (Fixture f = new Fixture(Build.VERSION.SDK_INT >= 31)) {
            IOException failure = assertThrows(IOException.class, f::open);
            assertEquals("Timestamp transaction experiment is unavailable", failure.getMessage());
            assertEquals(0, f.backend.observations);
            assertFalse(Files.exists(f.namespace, LinkOption.NOFOLLOW_LINKS));
        }
    }

    @Test public void commitsAndExplicitlyRestoresExactNanoseconds() throws Exception {
        assumeTrue(enabled());
        try (Fixture f = new Fixture(true); TimestampTransactionCoordinator tx = f.open()) {
            f.backend.beforeReplace = () -> {
                assertTrue(tx.inspect().last().uncertainAttempt());
                assertThrows(IOException.class, f.photo::close);
            };
            f.backend.beforeTime = () -> assertTrue(tx.inspect().last().uncertainAttempt());

            History committed = tx.apply();
            assertEquals(State.COMMITTED, committed.last());
            assertEquals(TRANSACTION, committed.envelope.id);
            assertArrayEquals(STAGED, Files.readAllBytes(f.source));
            assertTrue(TARGET.same(committed.lastReceipt().mtime));
            assertEquals(List.of("write", "sync", "mtime", "sync"), f.backend.effects);

            History restored = tx.restore(tx.inspect());
            assertEquals(State.RESTORED, restored.last());
            assertArrayEquals(ORIGINAL, Files.readAllBytes(f.source));
            assertTrue(INITIAL.same(restored.lastReceipt().mtime));
            assertFalse(restored.lastReceipt().ctime.same(restored.envelope.original.ctime));
            assertEquals(List.of("write", "sync", "mtime", "sync", "write", "sync", "mtime", "sync"),
                f.backend.effects);
        }
    }

    @Test public void failureAfterSyncedBytesButBeforeTheirReceiptLeavesUnresolvedAttempt() throws Exception {
        assumeTrue(enabled());
        try (Fixture f = new Fixture(true); TimestampTransactionCoordinator tx = f.open()) {
            f.backend.afterSync = () -> { throw new IOException("Injected after syncing changed bytes"); };
            assertThrows(IOException.class, tx::apply);

            History evidence = tx.inspect();
            assertEquals(State.BYTE_ATTEMPT, evidence.last());
            assertTrue(evidence.uncertainAttempt());
            assertArrayEquals(STAGED, Files.readAllBytes(f.source));
            assertArrayEquals(ORIGINAL, Files.readAllBytes(f.backup));
            assertThrows(IOException.class, () -> tx.restore(evidence));
            assertEquals(List.of("write", "sync"), f.backend.effects);
            assertFalse(TARGET.same(f.backend.mtime));
            assertEquals(State.BYTE_ATTEMPT, tx.inspect().last());
        }
    }

    @Test public void failureBeforeTimestampIntentLeavesVerifiedByteReceiptForExplicitRestore() throws Exception {
        assumeTrue(enabled());
        try (Fixture f = new Fixture(true); TimestampTransactionCoordinator tx = f.open()) {
            f.backend.beforeObserve = () -> {
                if (Files.exists(f.record(2), LinkOption.NOFOLLOW_LINKS)) {
                    f.backend.beforeObserve = () -> {};
                    throw new IOException("Injected after durable byte receipt");
                }
            };
            assertThrows(IOException.class, tx::apply);
            assertEquals(State.BYTES_VERIFIED, tx.inspect().last());
            assertEquals(List.of("write", "sync"), f.backend.effects);
            assertArrayEquals(STAGED, Files.readAllBytes(f.source));
            assertFalse(TARGET.same(f.backend.mtime));

            assertEquals(State.RESTORED, tx.restore(tx.inspect()).last());
            assertArrayEquals(ORIGINAL, Files.readAllBytes(f.source));
            assertTrue(INITIAL.same(f.backend.mtime));
        }
    }

    @Test public void matchingTargetAfterFailedSetterStillCannotAuthorizeRecovery() throws Exception {
        assumeTrue(enabled());
        try (Fixture f = new Fixture(true); TimestampTransactionCoordinator tx = f.open()) {
            f.backend.afterTime = () -> { throw new IOException("Injected after simulated setter effect"); };
            assertThrows(IOException.class, tx::apply);
            History evidence = tx.inspect();
            assertEquals(State.MTIME_ATTEMPT, evidence.last());
            assertTrue(TARGET.same(f.backend.mtime));
            assertArrayEquals(STAGED, Files.readAllBytes(f.source));
            assertThrows(IOException.class, () -> tx.restore(evidence));
            assertEquals(List.of("write", "sync", "mtime"), f.backend.effects);
        }
    }

    @Test public void readableReceiptFromFailedPublicationCannotAuthorizeRestore() throws Exception {
        assumeTrue(enabled());
        try (Fixture f = new Fixture(true);
             TimestampTransactionCoordinator tx = f.openWithFailureProbe(() -> {
                 if (Files.exists(f.record(2), LinkOption.NOFOLLOW_LINKS)) {
                     throw new IOException("Injected failure after the byte receipt file was created");
                 }
             })) {
            assertThrows(IOException.class, tx::apply);
            History evidence = tx.inspect();
            assertEquals(State.BYTES_VERIFIED, evidence.last());
            assertArrayEquals(STAGED, Files.readAllBytes(f.source));
            assertThrows(IOException.class, () -> tx.restore(evidence));
            assertEquals(List.of("write", "sync"), f.backend.effects);
        }
    }

    @Test public void losingLaterIntentFilesCannotReauthorizeEarlierByteReceipt() throws Exception {
        assumeTrue(enabled());
        try (Fixture f = new Fixture(true); TimestampTransactionCoordinator tx = f.open()) {
            f.backend.beforeTime = () -> { throw new IOException("Injected before the setter effect"); };
            assertThrows(IOException.class, tx::apply);
            assertEquals(State.MTIME_ATTEMPT, tx.inspect().last());
            Files.delete(f.record(3));
            Files.delete(f.namespace.resolve(TRANSACTION + ".3.claim"));

            History apparentEarlierHead = tx.inspect();
            assertEquals(State.BYTES_VERIFIED, apparentEarlierHead.last());
            assertThrows(IOException.class, () -> tx.restore(apparentEarlierHead));
            assertEquals(List.of("write", "sync"), f.backend.effects);
        }
    }

    @Test public void interruptionAfterByteWriteLeavesIntentAndStopsLaterEffects() throws Exception {
        assumeTrue(enabled());
        try (Fixture f = new Fixture(true); TimestampTransactionCoordinator tx = f.open()) {
            f.backend.afterReplace = () -> Thread.currentThread().interrupt();
            try {
                assertThrows(InterruptedException.class, tx::apply);
                assertTrue(Thread.currentThread().isInterrupted());
            } finally {
                Thread.interrupted();
            }
            assertEquals(State.BYTE_ATTEMPT, tx.inspect().last());
            assertEquals(List.of("write"), f.backend.effects);
        }
    }

    @Test public void sharedGuardLossAfterByteWriteStopsSyncReceiptAndTimestamp() throws Exception {
        assumeTrue(enabled());
        try (Fixture f = new Fixture(true); TimestampTransactionCoordinator tx = f.open()) {
            f.backend.afterReplace = () -> {
                Path common = f.root.resolve("journals/operation.lock");
                Files.move(common, f.base.resolve("retired-operation.lock"));
                Files.createFile(common);
            };
            assertThrows(IOException.class, tx::apply);
            assertThrows(IOException.class, tx::inspect);
            assertTrue(Files.isRegularFile(f.record(1), LinkOption.NOFOLLOW_LINKS));
            assertFalse(Files.exists(f.record(2), LinkOption.NOFOLLOW_LINKS));
            assertEquals(List.of("write"), f.backend.effects);
        }
    }

    @Test public void backupReplacementWithIdenticalBytesBlocksRestoreBeforeIntent() throws Exception {
        assumeTrue(enabled());
        try (Fixture f = new Fixture(true); TimestampTransactionCoordinator tx = f.open()) {
            History committed = tx.apply();
            Files.move(f.backup, f.base.resolve("retired.backup"));
            Files.write(f.backup, ORIGINAL, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
            assertThrows(IOException.class, () -> tx.restore(committed));
            assertEquals(State.COMMITTED, tx.inspect().last());
            assertEquals(List.of("write", "sync", "mtime", "sync"), f.backend.effects);
        }
    }

    @Test public void backupAliasCannotHideItsSharedInodeBehindAnotherBootMountValue() throws Exception {
        assumeTrue(enabled());
        try (Fixture f = new Fixture(true)) {
            Snapshot original = f.review.original;
            Snapshot alias = new Snapshot(original.device, original.inode, original.size, original.sha256,
                "other-synthetic-boot:mount", original.mtime, original.ctime);
            assertThrows(IOException.class, () -> TimestampTransactionCoordinator.openNew(
                f.store, f.operation, f.photo, REVIEW, f.review, STAGED, alias, f.backend));
            assertEquals(0, f.backend.observations);
            assertFalse(Files.exists(f.namespace, LinkOption.NOFOLLOW_LINKS));
        }
    }

    @Test public void editedByteMismatchFailsBeforeOpeningNamespaceOrBackend() throws Exception {
        assumeTrue(enabled());
        try (Fixture f = new Fixture(true)) {
            byte[] unreviewed = STAGED.clone();
            unreviewed[2] ^= 1;
            assertThrows(IOException.class, () -> TimestampTransactionCoordinator.openNew(
                f.store, f.operation, f.photo, REVIEW, f.review, unreviewed, f.reviewedBackup, f.backend));
            assertEquals(0, f.backend.observations);
            assertFalse(Files.exists(f.namespace, LinkOption.NOFOLLOW_LINKS));
        }
    }

    private static boolean enabled() {
        return BuildConfig.DEBUG && BuildConfig.WRITE_ACCEPTANCE && BuildConfig.MTIME_PROTOTYPE
            && Build.VERSION.SDK_INT >= 31;
    }

    private static String digest(byte[] bytes) throws Exception {
        return OriginalStreamDigest.read(new ByteArrayInputStream(bytes), bytes.length);
    }

    private static final class Fixture implements AutoCloseable {
        final Path base = Files.createTempDirectory(InstrumentationRegistry.getInstrumentation()
            .getTargetContext().getCacheDir().toPath(), "pme-timestamp-coordinator-").toRealPath();
        final Path root = base.resolve("private-draft-reviews");
        final Path namespace = root.resolve("timestamp-transactions");
        final Path source = base.resolve("fixture.jpg");
        final Path backup = base.resolve("fixture.backup");
        final EditJournalStore store = new EditJournalStore(root.resolve("journals"));
        final EditJournalStore.OperationGuard operation;
        final EditJournalStore.Guard photo;
        final FakeBackend backend;
        final Envelope review;
        final Snapshot reviewedBackup;

        Fixture(boolean prepare) throws Exception {
            Files.write(source, ORIGINAL, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
            Files.write(backup, ORIGINAL, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
            backend = new FakeBackend(source, backup);
            review = prepare ? new Envelope(TRANSACTION, "3".repeat(64),
                "content://media/external_primary/images/media/42", "/storage/emulated/0",
                "/storage/emulated/0/Pictures/fixture.jpg", "fixture.jpg", backend.sourceSnapshot(),
                STAGED.length, digest(STAGED), digest(ORIGINAL), TARGET) : null;
            reviewedBackup = prepare ? backend.backupSnapshot() : null;
            operation = prepare ? store.acquireOperation() : null;
            photo = prepare ? store.acquire(REVIEW) : null;
        }

        TimestampTransactionCoordinator open() throws Exception {
            return TimestampTransactionCoordinator.openNew(store, operation, photo, REVIEW, review, STAGED, reviewedBackup, backend);
        }

        TimestampTransactionCoordinator openWithFailureProbe(BeforeDirectorySync probe) throws Exception {
            return TimestampTransactionCoordinator.openNewWithSyncFailureProbeForTest(
                store, operation, photo, REVIEW, review, STAGED, reviewedBackup, backend, probe);
        }

        Path record(int index) { return namespace.resolve(TRANSACTION + "." + index + ".record"); }

        @Override public void close() throws IOException {
            try (EditJournalStore.OperationGuard common = operation; EditJournalStore.Guard item = photo) {
                // Release both guards before deleting the fixture.
            } finally {
                try (Stream<Path> files = Files.walk(base)) {
                    for (Path path : files.sorted(Comparator.reverseOrder()).toArray(Path[]::new)) Files.delete(path);
                }
            }
        }
    }

    private interface Probe { void run() throws Exception; }

    private static final class FakeBackend implements TimestampTransactionCoordinator.PrivateFixtureBackend {
        private final Path source;
        private final Path backup;
        final List<String> effects = new ArrayList<>();
        Stamp mtime = INITIAL;
        int generation;
        int observations;
        Probe beforeObserve = () -> {};
        Probe beforeReplace = () -> {};
        Probe afterReplace = () -> {};
        Probe beforeTime = () -> {};
        Probe afterTime = () -> {};
        Probe afterSync = () -> {};

        FakeBackend(Path source, Path backup) {
            this.source = source;
            this.backup = backup;
        }

        private Snapshot sourceSnapshot() throws Exception {
            StructStat stat = Os.lstat(source.toString());
            byte[] bytes = Files.readAllBytes(source);
            return new Snapshot(stat.st_dev, stat.st_ino, bytes.length, digest(bytes), "synthetic-boot:mount",
                mtime, new Stamp(1700000000L, generation));
        }

        private Snapshot backupSnapshot() throws Exception {
            StructStat stat = Os.lstat(backup.toString());
            byte[] bytes = Files.readAllBytes(backup);
            return new Snapshot(stat.st_dev, stat.st_ino, bytes.length, digest(bytes), "synthetic-boot:mount",
                new Stamp(stat.st_mtim.tv_sec, (int) stat.st_mtim.tv_nsec),
                new Stamp(stat.st_ctim.tv_sec, (int) stat.st_ctim.tv_nsec));
        }

        @Override public Snapshot observe() throws Exception {
            observations++;
            beforeObserve.run();
            return sourceSnapshot();
        }

        @Override public Snapshot observeBackup() throws Exception {
            observations++;
            return backupSnapshot();
        }

        @Override public byte[] readBackup() throws IOException { return Files.readAllBytes(backup); }

        @Override public void replaceBytes(Snapshot expected, byte[] bytes) throws Exception {
            beforeReplace.run();
            if (!expected.same(sourceSnapshot())) throw new IOException("Private source changed");
            try (FileChannel channel = FileChannel.open(source, StandardOpenOption.WRITE,
                StandardOpenOption.TRUNCATE_EXISTING, LinkOption.NOFOLLOW_LINKS)) {
                ByteBuffer buffer = ByteBuffer.wrap(bytes);
                while (buffer.hasRemaining()) channel.write(buffer);
            }
            mtime = new Stamp(1700000100L, ++generation);
            effects.add("write");
            afterReplace.run();
        }

        @Override public void setMtime(Snapshot expected, Stamp target) throws Exception {
            beforeTime.run();
            if (!expected.same(sourceSnapshot())) throw new IOException("Private source changed");
            mtime = target;
            generation++;
            effects.add("mtime");
            afterTime.run();
        }

        @Override public void sync() throws Exception {
            try (FileChannel file = FileChannel.open(source, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)) {
                file.force(true);
            }
            effects.add("sync");
            afterSync.run();
        }
    }
}
