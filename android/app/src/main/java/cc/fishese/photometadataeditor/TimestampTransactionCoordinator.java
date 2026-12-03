package cc.fishese.photometadataeditor;

import android.os.Build;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import cc.fishese.photometadataeditor.TimestampTransactionJournal.BeforeDirectorySync;
import cc.fishese.photometadataeditor.TimestampTransactionJournal.Envelope;
import cc.fishese.photometadataeditor.TimestampTransactionJournal.History;
import cc.fishese.photometadataeditor.TimestampTransactionJournal.Snapshot;
import cc.fishese.photometadataeditor.TimestampTransactionJournal.Stamp;
import cc.fishese.photometadataeditor.TimestampTransactionJournal.State;

/**
 * One live, opt-in timestamp transaction for synthetic private fixtures.
 * Assumes fixture backup storage. A real adapter requires authenticated review/checkpoint binding,
 * durable backup publication and provider-specific acceptance before any application wiring.
 */
final class TimestampTransactionCoordinator implements AutoCloseable {
    /**
     * The caller owns this operation-scoped backend. Effects must recheck the expected snapshot
     * before modifying the same held source. Observations independently verify full bytes and time.
     */
    interface PrivateFixtureBackend {
        Snapshot observe() throws Exception;
        Snapshot observeBackup() throws Exception;
        byte[] readBackup() throws Exception;
        void replaceBytes(Snapshot expected, byte[] verifiedBytes) throws Exception;
        void setMtime(Snapshot expected, Stamp target) throws Exception;
        void sync() throws Exception;
    }

    private interface CheckedAction { void run() throws Exception; }

    private final EditJournalStore store;
    private final EditJournalStore.OperationGuard operation;
    private final EditJournalStore.Guard photo;
    private final EditJournalStore.Guard.TimestampLease photoLease;
    private final String reviewId;
    private final TimestampTransactionJournal journal;
    private final TimestampTransactionJournal.Guard guard;
    private final Envelope review;
    private final byte[] staged;
    private final Snapshot reviewedBackup;
    private final PrivateFixtureBackend backend;
    private boolean started;
    private History restorableHead;

    private TimestampTransactionCoordinator(EditJournalStore store, EditJournalStore.OperationGuard operation,
        EditJournalStore.Guard photo, EditJournalStore.Guard.TimestampLease photoLease, String reviewId,
        TimestampTransactionJournal journal,
        TimestampTransactionJournal.Guard guard, Envelope review, byte[] staged, Snapshot reviewedBackup,
        PrivateFixtureBackend backend) {
        this.store = store;
        this.operation = operation;
        this.photo = photo;
        this.photoLease = photoLease;
        this.reviewId = reviewId;
        this.journal = journal;
        this.guard = guard;
        this.review = review;
        this.staged = staged;
        this.reviewedBackup = reviewedBackup;
        this.backend = backend;
    }

    /**
     * The caller holds and closes the supplied guards after this coordinator.
     * The supplied photo review ID selects the photo lock. The envelope ID identifies the transaction.
     */
    static TimestampTransactionCoordinator openNew(EditJournalStore store, EditJournalStore.OperationGuard operation,
        EditJournalStore.Guard photo, String reviewId, Envelope review, byte[] staged, Snapshot reviewedBackup,
        PrivateFixtureBackend backend) throws Exception {
        return open(store, operation, photo, reviewId, review, staged, reviewedBackup, backend, null);
    }

    static TimestampTransactionCoordinator openNewWithSyncFailureProbeForTest(EditJournalStore store,
        EditJournalStore.OperationGuard operation, EditJournalStore.Guard photo, String reviewId,
        Envelope review, byte[] staged, Snapshot reviewedBackup, PrivateFixtureBackend backend,
        BeforeDirectorySync probe) throws Exception {
        return open(store, operation, photo, reviewId, review, staged, reviewedBackup, backend, probe);
    }

    private static TimestampTransactionCoordinator open(EditJournalStore store, EditJournalStore.OperationGuard operation,
        EditJournalStore.Guard photo, String reviewId, Envelope review, byte[] staged, Snapshot reviewedBackup,
        PrivateFixtureBackend backend, BeforeDirectorySync probe) throws Exception {
        if (!BuildConfig.DEBUG || !BuildConfig.WRITE_ACCEPTANCE || !BuildConfig.MTIME_PROTOTYPE
            || Build.VERSION.SDK_INT < 31) {
            throw new IOException("Timestamp transaction experiment is unavailable");
        }
        if (store == null || review == null || backend == null) throw new IOException("Missing timestamp review inputs");
        store.requirePhotoOperation(operation, photo, reviewId);
        store.requireNoTimestampEvidence(operation);
        byte[] editedBytes = verifiedCopy(staged, review.stagedSize, review.stagedSha256);
        if (reviewedBackup == null || (review.original.device == reviewedBackup.device
            && review.original.inode == reviewedBackup.inode)
            || review.original.size != reviewedBackup.size || !review.backupSha256.equals(reviewedBackup.sha256)) {
            throw new IOException("Private fixture backup does not match the review");
        }
        CheckedAction preflight = () -> {
            if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
            store.requirePhotoOperation(operation, photo, reviewId);
        };
        EditJournalStore.Guard.TimestampLease photoLease = photo.pinTimestampJournal();
        try {
            verifyBackup(backend, reviewedBackup, preflight);
            requireSame(review.original, backend.observe());
            preflight.run();
            TimestampTransactionJournal journal = probe == null
                ? TimestampTransactionJournal.openNewWithinOperation(store, operation)
                : TimestampTransactionJournal.openNewWithSyncFailureProbeForTest(store, operation, probe);
            return new TimestampTransactionCoordinator(store, operation, photo, photoLease, reviewId, journal,
                journal.acquire(), review, editedBytes, reviewedBackup, backend);
        } catch (Exception | Error failure) {
            try {
                photoLease.close();
            } catch (IOException closing) {
                failure.addSuppressed(closing);
            }
            throw failure;
        }
    }

    History apply() throws Exception {
        requireLive();
        if (started) throw new IOException("Timestamp transaction has already been started");
        started = true;
        verifyBackup(backend, reviewedBackup, this::requireLive);
        Snapshot original = observe();
        requireSame(review.original, original);
        History prepared = journal.begin(guard, review, original);
        History byteIntent = advance(prepared, State.BYTE_ATTEMPT, null);
        Snapshot bytes = perform(byteIntent, State.BYTE_ATTEMPT, original, () -> backend.replaceBytes(original, staged.clone()));
        History bytesVerified = advance(byteIntent, State.BYTES_VERIFIED, bytes);

        requireSame(bytes, observe());
        History timeIntent = advance(bytesVerified, State.MTIME_ATTEMPT, null);
        Snapshot output = perform(timeIntent, State.MTIME_ATTEMPT, bytes, () -> backend.setMtime(bytes, review.target));
        History outputVerified = advance(timeIntent, State.OUTPUT_VERIFIED, output);
        return advance(outputVerified, State.COMMITTED, null);
    }

    /** Journal evidence for review, including uncertain attempts that cannot be replayed. */
    History inspect() throws Exception {
        requireLive();
        return journal.read(guard, review.id);
    }

    /** Explicitly restore from a reviewed, current durable receipt in this same live session. */
    History restore(History reviewed) throws Exception {
        requireLive();
        if (reviewed == null || restorableHead == null)
            throw new IOException("Timestamp evidence lacks a live restore receipt");
        TimestampTransactionJournal.sameHead(restorableHead, reviewed);
        History current = journal.verifyDurable(guard, restorableHead);
        byte[] backup = verifyBackup(backend, reviewedBackup, this::requireLive);
        Snapshot edited = observe();
        requireSame(current.lastReceipt(), edited);
        History byteIntent = advance(current, State.RESTORE_BYTES_ATTEMPT, null);
        Snapshot bytes = perform(byteIntent, State.RESTORE_BYTES_ATTEMPT, edited,
            () -> backend.replaceBytes(edited, backup));
        History bytesVerified = advance(byteIntent, State.RESTORE_BYTES_VERIFIED, bytes);

        requireSame(bytes, observe());
        History timeIntent = advance(bytesVerified, State.RESTORE_MTIME_ATTEMPT, null);
        Snapshot restored = perform(timeIntent, State.RESTORE_MTIME_ATTEMPT, bytes,
            () -> backend.setMtime(bytes, review.original.mtime));
        return advance(timeIntent, State.RESTORED, restored);
    }

    private History advance(History previous, State next, Snapshot receipt) throws Exception {
        // A failed publication can leave readable evidence. It never preserves restore permission.
        restorableHead = null;
        History updated = journal.append(guard, previous, next, receipt);
        if (next == State.BYTES_VERIFIED || next == State.OUTPUT_VERIFIED || next == State.COMMITTED)
            restorableHead = updated;
        return updated;
    }

    private Snapshot perform(History pending, State intent, Snapshot expected, CheckedAction effect) throws Exception {
        requireSame(expected, observe());
        journal.requireOwnedIntent(guard, pending, intent);
        requireLive();
        effect.run();
        requireLive();
        backend.sync();
        return observe();
    }

    private Snapshot observe() throws Exception {
        requireLive();
        Snapshot current = backend.observe();
        requireLive();
        return current;
    }

    private void requireLive() throws IOException, InterruptedException {
        store.requirePhotoOperation(operation, photo, reviewId);
        journal.requireLiveGuard(guard);
    }

    private static void requireSame(Snapshot expected, Snapshot actual) throws IOException {
        if (expected == null || !expected.same(actual)) throw new IOException("Timestamp source differs from reviewed evidence");
    }

    private static byte[] verifyBackup(PrivateFixtureBackend backend, Snapshot expected, CheckedAction check) throws Exception {
        check.run();
        requireSame(expected, backend.observeBackup());
        check.run();
        byte[] backup = verifiedCopy(backend.readBackup(), expected.size, expected.sha256);
        check.run();
        requireSame(expected, backend.observeBackup());
        check.run();
        return backup;
    }

    private static byte[] verifiedCopy(byte[] bytes, long size, String expectedHash) throws Exception {
        if (bytes == null || bytes.length != size) throw new IOException("Timestamp transaction bytes differ in size");
        byte[] copy = bytes.clone();
        String actual = OriginalStreamDigest.read(new ByteArrayInputStream(copy), size);
        if (!expectedHash.equals(actual)) throw new IOException("Timestamp transaction bytes differ from reviewed hash");
        return copy;
    }

    @Override public void close() throws IOException {
        try (EditJournalStore.Guard.TimestampLease lease = photoLease) {
            guard.close();
        }
    }
}
