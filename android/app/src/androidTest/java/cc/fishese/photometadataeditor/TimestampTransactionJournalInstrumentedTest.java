package cc.fishese.photometadataeditor;

import android.os.Build;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import java.io.IOException;
import java.nio.file.*;
import java.nio.ByteBuffer;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.Comparator;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import static org.junit.Assert.*;
import static org.junit.Assume.assumeTrue;
import static cc.fishese.photometadataeditor.TimestampTransactionJournal.State.*;

/** App-private evidence files only. No shared photo, provider, source write or timestamp syscall. */
@RunWith(AndroidJUnit4.class)
public final class TimestampTransactionJournalInstrumentedTest {
    private static final String ID = "1".repeat(32), HASH = "2".repeat(64);
    private static final TimestampTransactionJournal.Snapshot ORIGINAL = new TimestampTransactionJournal.Snapshot(
        0x1122334455667788L, 0x2233445566778899L, 100, HASH, "synthetic-boot:mount",
        new TimestampTransactionJournal.Stamp(1700000000L, 123456789),
        new TimestampTransactionJournal.Stamp(1700000001L, 987654321));
    @Before public void requireIsolatedPrototype() {
        assumeTrue(BuildConfig.MTIME_PROTOTYPE && Build.VERSION.SDK_INT >= 31);
    }
    private static TimestampTransactionJournal.Envelope envelope() {
        return new TimestampTransactionJournal.Envelope(ID, "4".repeat(64), "content://media/external_primary/images/media/42",
            "/storage/emulated/0", "/storage/emulated/0/Pictures/synthetic.jpg", "synthetic.jpg", ORIGINAL,
            120, "3".repeat(64), HASH, new TimestampTransactionJournal.Stamp(1730615414L, 456000000));
    }
    private static final class Fixture implements AutoCloseable {
        final Path root = Files.createTempDirectory(InstrumentationRegistry.getInstrumentation().getTargetContext()
            .getCacheDir().toPath(), "pme-timestamp-journal-");
        Fixture() throws IOException {}
        Path entry(int index, String extension) { return root.resolve(ID + "." + index + extension); }
        public void close() throws IOException {
            // The fixture creates only immediate private journal files, never recurse or follow links.
            try (DirectoryStream<Path> files = Files.newDirectoryStream(root)) {
                for (Path file : files) Files.delete(file);
            }
            Files.delete(root);
        }
    }
    @Test public void defaultHeldDirectoryFsyncPublishesAndReverifiesExactNanosecondEnvelope() throws Exception {
        try (Fixture fixture = new Fixture()) {
            TimestampTransactionJournal journal = TimestampTransactionJournal.openIsolatedForTest(fixture.root);
            try (TimestampTransactionJournal.Guard guard = journal.acquire()) {
                TimestampTransactionJournal.History h = journal.begin(guard, envelope(), ORIGINAL);
                assertEquals(PREPARED, h.last());
                assertEquals(123456789, h.envelope.original.mtime.nanos);
                assertEquals(987654321, h.envelope.original.ctime.nanos);
                h = journal.append(guard, h, BYTE_ATTEMPT, null);
                assertTrue(h.uncertainAttempt());
                assertFalse(h.matchesReceipt(ORIGINAL));
                assertEquals(BYTE_ATTEMPT, journal.verifyDurable(guard, h).last());
            }
            TimestampTransactionJournal reopened = TimestampTransactionJournal.openIsolatedForTest(fixture.root);
            try (TimestampTransactionJournal.Guard guard = reopened.acquire()) {
                TimestampTransactionJournal.History h = reopened.read(guard, ID);
                assertEquals(2, h.entries.size());
                assertTrue(h.envelope.original.same(ORIGINAL));
                assertEquals(BYTE_ATTEMPT, reopened.verifyDurable(guard, h).last());
            }
        }
    }
    @Test public void syncFailureLeavesClaimAndCannotBeReinterpretedAsClean() throws Exception {
        try (Fixture fixture = new Fixture()) {
            TimestampTransactionJournal journal = TimestampTransactionJournal.withSyncFailureProbeForTest(fixture.root,
                () -> { throw new IOException("Injected before actual directory fsync"); });
            try (TimestampTransactionJournal.Guard guard = journal.acquire()) {
                assertThrows(IOException.class, () -> journal.begin(guard, envelope(), ORIGINAL));
                assertTrue(Files.exists(fixture.entry(0, ".claim")));
                assertFalse(Files.exists(fixture.entry(0, ".record")));
                assertThrows(IOException.class, () -> journal.read(guard, ID));
                assertThrows(IOException.class, () -> journal.begin(guard, envelope(), ORIGINAL));
            }
        }
    }
    @Test public void recoverySyncFailureDoesNotTurnReadablePrefixIntoDurabilityEvidence() throws Exception {
        try (Fixture fixture = new Fixture()) {
            TimestampTransactionJournal normal = TimestampTransactionJournal.openIsolatedForTest(fixture.root);
            try (TimestampTransactionJournal.Guard guard = normal.acquire()) { normal.begin(guard, envelope(), ORIGINAL); }
            TimestampTransactionJournal failing = TimestampTransactionJournal.withSyncFailureProbeForTest(fixture.root,
                () -> { throw new IOException("Injected recovery directory fsync failure"); });
            try (TimestampTransactionJournal.Guard guard = failing.acquire()) {
                TimestampTransactionJournal.History observed = failing.read(guard, ID);
                assertThrows(IOException.class, () -> failing.verifyDurable(guard, observed));
                assertEquals(PREPARED, failing.read(guard, ID).last());
            }
        }
    }
    @Test public void replacedDirectoryIsRejectedEvenWhileOldDirectoryDescriptorRemainsHeld() throws Exception {
        try (Fixture fixture = new Fixture()) {
            TimestampTransactionJournal journal = TimestampTransactionJournal.openIsolatedForTest(fixture.root);
            Path moved = fixture.root.resolveSibling(fixture.root.getFileName() + "-moved");
            try (TimestampTransactionJournal.Guard guard = journal.acquire()) {
                journal.begin(guard, envelope(), ORIGINAL);
                Files.move(fixture.root, moved);
                try {
                    Files.createDirectory(fixture.root);
                    assertThrows(IOException.class, () -> journal.read(guard, ID));
                } finally { Files.delete(fixture.root); Files.move(moved, fixture.root); }
            }
        }
    }

    @Test public void legitimateParentAliasUsesVerifiedRealDirectoryAndDefaultFsync() throws Exception {
        try (Fixture fixture = new Fixture()) {
            Path parentAlias = fixture.root.resolveSibling(fixture.root.getFileName() + "-parent-alias");
            Files.createSymbolicLink(parentAlias, fixture.root.getParent().toRealPath());
            try {
                Path aliasedDirectory = parentAlias.resolve(fixture.root.getFileName());
                TimestampTransactionJournal journal = TimestampTransactionJournal.openIsolatedForTest(aliasedDirectory);
                try (TimestampTransactionJournal.Guard guard = journal.acquire()) {
                    TimestampTransactionJournal.History h = journal.begin(guard, envelope(), ORIGINAL);
                    assertEquals(PREPARED, journal.verifyDurable(guard, h).last());
                    assertTrue(Files.exists(fixture.entry(0, ".record")));
                }
            } finally { Files.delete(parentAlias); }
        }
    }
    @Test public void finalSuppliedDirectorySymlinkIsRejectedBeforeCreatingEvidence() throws Exception {
        try (Fixture fixture = new Fixture()) {
            Path finalAlias = fixture.root.resolveSibling(fixture.root.getFileName() + "-final-alias");
            Files.createSymbolicLink(finalAlias, fixture.root.toRealPath());
            try {
                assertThrows(IOException.class, () -> TimestampTransactionJournal.openIsolatedForTest(finalAlias));
                try (DirectoryStream<Path> files = Files.newDirectoryStream(fixture.root)) {
                    assertFalse("Rejected final symlink must not create even a journal lock", files.iterator().hasNext());
                }
            } finally { Files.delete(finalAlias); }
        }
    }

    @Test public void sameGuardMayRecordReceiptButReacquiredGuardCannotResolvePersistedIntent() throws Exception {
        try (Fixture fixture = new Fixture()) {
            TimestampTransactionJournal journal = TimestampTransactionJournal.openIsolatedForTest(fixture.root);
            TimestampTransactionJournal.Snapshot staged = new TimestampTransactionJournal.Snapshot(
                ORIGINAL.device, ORIGINAL.inode, 120, "3".repeat(64), ORIGINAL.bootMount,
                new TimestampTransactionJournal.Stamp(1700000002L, 100),
                new TimestampTransactionJournal.Stamp(1700000002L, 200));
            try (TimestampTransactionJournal.Guard guard = journal.acquire()) {
                TimestampTransactionJournal.History h = journal.begin(guard, envelope(), ORIGINAL);
                h = journal.append(guard, h, BYTE_ATTEMPT, null);
                h = journal.append(guard, h, BYTES_VERIFIED, staged);
                assertEquals(BYTES_VERIFIED, h.last());
                journal.append(guard, h, MTIME_ATTEMPT, null);
            }
            try (TimestampTransactionJournal.Guard guard = journal.acquire()) {
                TimestampTransactionJournal.History observed = journal.verifyDurable(guard, journal.read(guard, ID));
                TimestampTransactionJournal.Snapshot output = new TimestampTransactionJournal.Snapshot(
                    ORIGINAL.device, ORIGINAL.inode, 120, "3".repeat(64), ORIGINAL.bootMount,
                    envelope().target, new TimestampTransactionJournal.Stamp(1700000003L, 300));
                assertTrue(observed.uncertainAttempt());
                assertThrows(IOException.class, () -> journal.append(guard, observed, OUTPUT_VERIFIED, output));
                assertFalse(Files.exists(fixture.entry(4, ".claim")));
            }
        }
    }
    @Test public void failedReceiptAppendRevokesSameGuardContinuityBeforeAnyRetry() throws Exception {
        try (Fixture fixture = new Fixture()) {
            TimestampTransactionJournal journal = TimestampTransactionJournal.openIsolatedForTest(fixture.root);
            try (TimestampTransactionJournal.Guard guard = journal.acquire()) {
                TimestampTransactionJournal.History h = journal.begin(guard, envelope(), ORIGINAL);
                TimestampTransactionJournal.History intent = journal.append(guard, h, BYTE_ATTEMPT, null);
                assertThrows(IOException.class, () -> journal.append(guard, intent, BYTES_VERIFIED, ORIGINAL));
                TimestampTransactionJournal.Snapshot staged = new TimestampTransactionJournal.Snapshot(
                    ORIGINAL.device, ORIGINAL.inode, 120, "3".repeat(64), ORIGINAL.bootMount,
                    new TimestampTransactionJournal.Stamp(1700000002L, 100),
                    new TimestampTransactionJournal.Stamp(1700000002L, 200));
                assertThrows(IOException.class, () -> journal.append(guard, intent, BYTES_VERIFIED, staged));
                assertFalse(Files.exists(fixture.entry(2, ".claim")));
            }
        }
    }

    private static TimestampTransactionJournal.Snapshot snapshot(boolean staged,
            TimestampTransactionJournal.Stamp mtime, int ctimeNanos) {
        return new TimestampTransactionJournal.Snapshot(ORIGINAL.device, ORIGINAL.inode,
            staged ? 120 : ORIGINAL.size, staged ? "3".repeat(64) : HASH, ORIGINAL.bootMount,
            mtime, new TimestampTransactionJournal.Stamp(1730615500L, ctimeNanos));
    }
    private interface RecordMutation { void mutate(ByteBuffer body); }
    private static void rewriteWithValidChecksum(Fixture fixture, int index, RecordMutation mutation) throws Exception {
        byte[] encoded = Files.readAllBytes(fixture.entry(index, ".record"));
        byte[] body = Arrays.copyOf(encoded, encoded.length - 32);
        mutation.mutate(ByteBuffer.wrap(body));
        byte[] checksum = MessageDigest.getInstance("SHA-256").digest(body);
        System.arraycopy(body, 0, encoded, 0, body.length);
        System.arraycopy(checksum, 0, encoded, body.length, checksum.length);
        Files.write(fixture.entry(index, ".record"), encoded);
        Files.write(fixture.entry(index, ".claim"), checksum);
    }
    @Test public void checksumsAndRecomputedChecksumChainOrEnvelopeTamperingAreRejected() throws Exception {
        for (int variant = 0; variant < 4; variant++) {
            try (Fixture fixture = new Fixture()) {
                TimestampTransactionJournal journal = TimestampTransactionJournal.openIsolatedForTest(fixture.root);
                try (TimestampTransactionJournal.Guard guard = journal.acquire()) {
                    TimestampTransactionJournal.History h = journal.begin(guard, envelope(), ORIGINAL);
                    journal.append(guard, h, BYTE_ATTEMPT, null);
                    if (variant == 0) {
                        byte[] record = Files.readAllBytes(fixture.entry(1, ".record"));
                        record[20] ^= 1;
                        Files.write(fixture.entry(1, ".record"), record); // Invalid body checksum.
                    } else if (variant == 1) {
                        byte[] claim = Files.readAllBytes(fixture.entry(1, ".claim"));
                        claim[0] ^= 1;
                        Files.write(fixture.entry(1, ".claim"), claim); // Claim differs from record checksum.
                    } else if (variant == 2) {
                        // Version-2 header: magic/version/index then 32-byte predecessor at byte 12.
                        rewriteWithValidChecksum(fixture, 1, body -> body.put(12, (byte) (body.get(12) ^ 1)));
                    } else {
                        // Header/envelope-length ends at byte 48; envelope starts with length+32-byte ID,
                        // then length+review hash. Change one valid hex digit, retaining valid checksums.
                        rewriteWithValidChecksum(fixture, 1, body -> body.put(48 + 4 + 32 + 4, (byte) 'a'));
                    }
                    assertThrows(IOException.class, () -> journal.read(guard, ID));
                }
            }
        }
    }
    @Test public void missingClaimRecordMiddleGapAndUnstartedCollisionRemainForReview() throws Exception {
        for (int variant = 0; variant < 4; variant++) {
            try (Fixture fixture = new Fixture()) {
                TimestampTransactionJournal journal = TimestampTransactionJournal.openIsolatedForTest(fixture.root);
                try (TimestampTransactionJournal.Guard guard = journal.acquire()) {
                    if (variant == 3) {
                        byte[] sentinel = {7, 8, 9};
                        Files.write(fixture.entry(0, ".claim"), sentinel);
                        assertThrows(IOException.class, () -> journal.begin(guard, envelope(), ORIGINAL));
                        assertArrayEquals(sentinel, Files.readAllBytes(fixture.entry(0, ".claim")));
                        assertFalse(Files.exists(fixture.entry(0, ".record")));
                    } else {
                        TimestampTransactionJournal.History h = journal.begin(guard, envelope(), ORIGINAL);
                        h = journal.append(guard, h, BYTE_ATTEMPT, null);
                        journal.append(guard, h, BYTES_VERIFIED,
                            snapshot(true, new TimestampTransactionJournal.Stamp(1700000002L, 100), 200));
                        byte[] preserved = Files.readAllBytes(fixture.entry(0, ".record"));
                        if (variant == 0) Files.delete(fixture.entry(2, ".claim"));
                        if (variant == 1) Files.delete(fixture.entry(2, ".record"));
                        if (variant == 2) {
                            Files.delete(fixture.entry(1, ".claim"));
                            Files.delete(fixture.entry(1, ".record"));
                        }
                        assertThrows(IOException.class, () -> journal.read(guard, ID));
                        assertThrows(IOException.class, () -> journal.begin(guard, envelope(), ORIGINAL));
                        assertArrayEquals(preserved, Files.readAllBytes(fixture.entry(0, ".record")));
                    }
                }
            }
        }
    }
    @Test public void truncatedOversizedAndChecksumValidMalformedBoundedRecordsAreRejected() throws Exception {
        for (int variant = 0; variant < 7; variant++) {
            try (Fixture fixture = new Fixture()) {
                TimestampTransactionJournal journal = TimestampTransactionJournal.openIsolatedForTest(fixture.root);
                try (TimestampTransactionJournal.Guard guard = journal.acquire()) {
                    journal.begin(guard, envelope(), ORIGINAL);
                    if (variant == 0) {
                        byte[] record = Files.readAllBytes(fixture.entry(0, ".record"));
                        Files.write(fixture.entry(0, ".record"), Arrays.copyOf(record, record.length - 1));
                    } else if (variant == 1) {
                        Files.write(fixture.entry(0, ".record"), new byte[32769]); // Beyond 32-KiB allocation/read limit.
                    } else if (variant == 2) {
                        Files.write(fixture.entry(0, ".claim"), new byte[31]);
                    } else if (variant == 3) {
                        rewriteWithValidChecksum(fixture, 0, body -> body.putInt(44, Integer.MAX_VALUE));
                    } else if (variant == 4) {
                        rewriteWithValidChecksum(fixture, 0, body -> body.putInt(48, Integer.MAX_VALUE));
                    } else if (variant == 5) {
                        rewriteWithValidChecksum(fixture, 0, body -> body.put(52 + body.getInt(44), (byte) 2));
                    } else {
                        rewriteWithValidChecksum(fixture, 0, body -> body.putInt(48 + body.getInt(44), COMMITTED.code));
                    }
                    assertThrows(IOException.class, () -> journal.read(guard, ID));
                }
            }
        }
    }
    @Test public void committedRestartRestoresBytesBeforeExactOriginalNanosecondsAndRereadsThem() throws Exception {
        try (Fixture fixture = new Fixture()) {
            TimestampTransactionJournal journal = TimestampTransactionJournal.openIsolatedForTest(fixture.root);
            try (TimestampTransactionJournal.Guard guard = journal.acquire()) {
                TimestampTransactionJournal.History h = journal.begin(guard, envelope(), ORIGINAL);
                h = journal.append(guard, h, BYTE_ATTEMPT, null);
                h = journal.append(guard, h, BYTES_VERIFIED,
                    snapshot(true, new TimestampTransactionJournal.Stamp(1700000002L, 100), 200));
                h = journal.append(guard, h, MTIME_ATTEMPT, null);
                h = journal.append(guard, h, OUTPUT_VERIFIED, snapshot(true, envelope().target, 300));
                journal.append(guard, h, COMMITTED, null);
            }
            TimestampTransactionJournal reopened = TimestampTransactionJournal.openIsolatedForTest(fixture.root);
            try (TimestampTransactionJournal.Guard guard = reopened.acquire()) {
                TimestampTransactionJournal.History committed = reopened.verifyDurable(guard, reopened.read(guard, ID));
                assertEquals(COMMITTED, committed.last());
                assertEquals(123456789, committed.envelope.original.mtime.nanos);
                assertEquals(456000000, committed.envelope.target.nanos);
                assertThrows(IOException.class, () -> reopened.append(guard, committed, RESTORE_MTIME_ATTEMPT, null));
                assertFalse(Files.exists(fixture.entry(6, ".claim")));
                TimestampTransactionJournal.History h = reopened.append(guard, committed, RESTORE_BYTES_ATTEMPT, null);
                h = reopened.append(guard, h, RESTORE_BYTES_VERIFIED,
                    snapshot(false, new TimestampTransactionJournal.Stamp(1730615500L, 777), 400));
                h = reopened.append(guard, h, RESTORE_MTIME_ATTEMPT, null);
                TimestampTransactionJournal.Snapshot restored = snapshot(false, ORIGINAL.mtime, 500);
                h = reopened.append(guard, h, RESTORED, restored);
                assertTrue(h.matchesReceipt(restored));
            }
            TimestampTransactionJournal afterRestore = TimestampTransactionJournal.openIsolatedForTest(fixture.root);
            try (TimestampTransactionJournal.Guard guard = afterRestore.acquire()) {
                TimestampTransactionJournal.History h = afterRestore.verifyDurable(guard, afterRestore.read(guard, ID));
                assertEquals(RESTORED, h.last());
                assertEquals(10, h.entries.size());
                assertEquals(1700000000L, h.lastReceipt().mtime.seconds);
                assertEquals(123456789, h.lastReceipt().mtime.nanos);
                assertEquals(HASH, h.lastReceipt().sha256);
                assertEquals(ORIGINAL.size, h.lastReceipt().size);
            }
        }
    }

    private static final class SharedFixture implements AutoCloseable {
        final Path base = Files.createTempDirectory(InstrumentationRegistry.getInstrumentation().getTargetContext()
            .getCacheDir().toPath(), "pme-shared-timestamp-journal-").toRealPath();
        final Path root = base.resolve("private-draft-reviews");
        final Path namespace = root.resolve("timestamp-transactions");
        final Path lock = namespace.resolve("timestamp-operation.lock");
        final EditJournalStore store = new EditJournalStore(root.resolve("journals"));

        SharedFixture() throws IOException {}

        @Override public void close() throws IOException {
            try (Stream<Path> files = Files.walk(base)) {
                for (Path file : files.sorted(Comparator.reverseOrder()).toArray(Path[]::new)) Files.delete(file);
            }
        }
    }

    private static void onContendingThread(FutureTask<Void> attempt) throws Exception {
        Thread contender = new Thread(attempt, "test-timestamp-operation-contender");
        contender.setDaemon(true);
        contender.start();
        attempt.get(5, TimeUnit.SECONDS);
    }

    @Test public void guardedFactoryRejectsInvalidOperationBeforeCreatingNamespace() throws Exception {
        try (SharedFixture fixture = new SharedFixture()) {
            EditJournalStore sameRoot = new EditJournalStore(fixture.root.resolve("journals"));
            EditJournalStore otherRoot = new EditJournalStore(fixture.base.resolve("unrelated/journals"));
            EditJournalStore.OperationGuard issued = fixture.store.acquireOperation();
            try (EditJournalStore.OperationGuard operation = issued;
                 EditJournalStore.OperationGuard other = otherRoot.acquireOperation()) {
                assertThrows(IOException.class,
                    () -> TimestampTransactionJournal.openNewWithinOperation(fixture.store, null));
                assertThrows(IOException.class,
                    () -> TimestampTransactionJournal.openNewWithinOperation(sameRoot, operation));
                assertThrows(IOException.class,
                    () -> TimestampTransactionJournal.openNewWithinOperation(fixture.store, other));
                onContendingThread(new FutureTask<>(() -> {
                    assertThrows(IOException.class,
                        () -> TimestampTransactionJournal.openNewWithinOperation(fixture.store, operation));
                    return null;
                }));
                assertFalse(Files.exists(fixture.namespace, LinkOption.NOFOLLOW_LINKS));
                assertFalse(Files.exists(fixture.base.resolve("unrelated/timestamp-transactions"), LinkOption.NOFOLLOW_LINKS));
            }
            assertThrows(IOException.class, () -> TimestampTransactionJournal.openNewWithinOperation(fixture.store, issued));
            assertFalse(Files.exists(fixture.namespace, LinkOption.NOFOLLOW_LINKS));
        }
    }

    @Test public void commonLockSerializesLegacyAndTimestampProducersForEntireGuardLifetime() throws Exception {
        try (SharedFixture fixture = new SharedFixture()) {
            EditJournalStore contender = new EditJournalStore(fixture.root.resolve("journals"));
            try (EditJournalStore.OperationGuard legacy = fixture.store.acquireOperation()) {
                onContendingThread(new FutureTask<>(() -> {
                    assertThrows(IOException.class, () -> {
                        try (EditJournalStore.OperationGuard operation = contender.acquireOperation()) {
                            TimestampTransactionJournal.openNewWithinOperation(contender, operation);
                        }
                    });
                    return null;
                }));
                fixture.store.requireOperation(legacy);
                assertFalse(Files.exists(fixture.namespace, LinkOption.NOFOLLOW_LINKS));
            }

            try (EditJournalStore.OperationGuard operation = fixture.store.acquireOperation()) {
                TimestampTransactionJournal journal = TimestampTransactionJournal.openNewWithinOperation(fixture.store, operation);
                assertEquals(LegacyTimestampQuarantine.Kind.CLEAR, fixture.store.observeTimestampEvidence(operation).kind);
                try (TimestampTransactionJournal.Guard guard = journal.acquire()) {
                    assertTrue(Files.isRegularFile(fixture.lock, LinkOption.NOFOLLOW_LINKS));
                    assertThrows(IOException.class, operation::close);
                    onContendingThread(new FutureTask<>(() -> {
                        assertThrows(IOException.class, () -> {
                            try (EditJournalStore.OperationGuard legacy = contender.acquireOperation()) {
                                // Reaching this scope would mean the legacy caller entered its effect boundary.
                            }
                        });
                        return null;
                    }));
                    fixture.store.requireOperation(operation);
                    assertEquals(LegacyTimestampQuarantine.Kind.TIMESTAMP_EVIDENCE,
                        fixture.store.observeTimestampEvidence(operation).kind);
                    assertThrows(IOException.class, journal::acquire);
                    TimestampTransactionJournal.History history = journal.begin(guard, envelope(), ORIGINAL);
                    assertEquals(PREPARED, journal.verifyDurable(guard, history).last());
                }
            }

            try (EditJournalStore.OperationGuard legacy = contender.acquireOperation()) {
                contender.requireOperation(legacy);
                assertThrows(LegacyTimestampQuarantine.Blocked.class, () -> contender.requireNoTimestampEvidence(legacy));
                assertThrows(LegacyTimestampQuarantine.Blocked.class,
                    () -> TimestampTransactionJournal.openNewWithinOperation(contender, legacy));
            }
        }
    }

    @Test public void staleSessionAndEvidenceAppearingAfterFactoryCannotCreateTimestampLock() throws Exception {
        try (SharedFixture fixture = new SharedFixture()) {
            TimestampTransactionJournal stale;
            try (EditJournalStore.OperationGuard earlier = fixture.store.acquireOperation()) {
                stale = TimestampTransactionJournal.openNewWithinOperation(fixture.store, earlier);
            }

            try (EditJournalStore.OperationGuard operation = fixture.store.acquireOperation()) {
                assertThrows(IOException.class, stale::acquire);
                assertFalse(Files.exists(fixture.lock, LinkOption.NOFOLLOW_LINKS));

                TimestampTransactionJournal journal = TimestampTransactionJournal.openNewWithinOperation(fixture.store, operation);
                Path evidence = fixture.namespace.resolve("unknown-evidence");
                byte[] original = new byte[] { 1, 2, 3 };
                Files.write(evidence, original, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
                assertThrows(LegacyTimestampQuarantine.Blocked.class, journal::acquire);
                assertArrayEquals(original, Files.readAllBytes(evidence));
                assertFalse(Files.exists(fixture.lock, LinkOption.NOFOLLOW_LINKS));
            }
        }
    }

    @Test public void changedCommonLockStopsClaimPublicationAndAllowsGuardCleanup() throws Exception {
        try (SharedFixture fixture = new SharedFixture();
             EditJournalStore.OperationGuard operation = fixture.store.acquireOperation()) {
            TimestampTransactionJournal journal = TimestampTransactionJournal.openNewWithinOperation(fixture.store, operation);
            try (TimestampTransactionJournal.Guard guard = journal.acquire()) {
                Path commonLock = fixture.root.resolve("journals/operation.lock");
                Files.move(commonLock, fixture.base.resolve("retired-operation.lock"));
                Files.createFile(commonLock);
                assertThrows(IOException.class, () -> journal.begin(guard, envelope(), ORIGINAL));
                assertFalse(Files.exists(fixture.namespace.resolve(ID + ".0.claim"), LinkOption.NOFOLLOW_LINKS));
                assertFalse(Files.exists(fixture.namespace.resolve(ID + ".0.record"), LinkOption.NOFOLLOW_LINKS));
            }
        }
    }

    @Test public void changedTimestampLockStopsClaimPublication() throws Exception {
        try (SharedFixture fixture = new SharedFixture();
             EditJournalStore.OperationGuard operation = fixture.store.acquireOperation()) {
            TimestampTransactionJournal journal = TimestampTransactionJournal.openNewWithinOperation(fixture.store, operation);
            try (TimestampTransactionJournal.Guard guard = journal.acquire()) {
                Files.move(fixture.lock, fixture.base.resolve("retired-timestamp-operation.lock"));
                Files.createFile(fixture.lock);
                fixture.store.requireOperation(operation);
                assertThrows(IOException.class, () -> journal.begin(guard, envelope(), ORIGINAL));
                assertFalse(Files.exists(fixture.namespace.resolve(ID + ".0.claim"), LinkOption.NOFOLLOW_LINKS));
                assertFalse(Files.exists(fixture.namespace.resolve(ID + ".0.record"), LinkOption.NOFOLLOW_LINKS));
            }
        }
    }

    @Test public void isolatedPrototypeCannotOpenReservedNamespaceOrItsChild() throws Exception {
        try (SharedFixture fixture = new SharedFixture()) {
            Path nested = Files.createDirectories(fixture.namespace.resolve("nested"));
            assertThrows(IOException.class, () -> TimestampTransactionJournal.openIsolatedForTest(fixture.namespace));
            assertThrows(IOException.class, () -> TimestampTransactionJournal.openIsolatedForTest(nested));
            assertFalse(Files.exists(fixture.lock, LinkOption.NOFOLLOW_LINKS));
            assertFalse(Files.exists(nested.resolve("timestamp-operation.lock"), LinkOption.NOFOLLOW_LINKS));
        }
    }
}
