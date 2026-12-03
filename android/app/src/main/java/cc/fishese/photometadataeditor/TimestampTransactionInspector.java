package cc.fishese.photometadataeditor;

import android.os.Build;
import cc.fishese.photometadataeditor.TimestampTransactionJournal.History;
import cc.fishese.photometadataeditor.TimestampTransactionJournal.State;
import java.io.IOException;

/** Read-only evidence review for the opt-in timestamp experiment. */
final class TimestampTransactionInspector {
    enum Classification { PREPARED, RECEIPT_PRESENT, TERMINAL_RECEIPT_PRESENT, NEEDS_REVIEW }

    static final class Observation {
        final Classification classification;
        // Null when the namespace, chain, or required backup evidence cannot be verified.
        final History history;

        private Observation(Classification classification, History history) {
            this.classification = classification;
            this.history = history;
        }
    }

    private TimestampTransactionInspector() {}

    static void requireAvailable() throws IOException {
        if (!BuildConfig.DEBUG || !BuildConfig.WRITE_ACCEPTANCE || !BuildConfig.MTIME_PROTOTYPE
            || Build.VERSION.SDK_INT < 31) {
            throw new IOException("Timestamp transaction experiment is unavailable");
        }
    }

    /**
     * Reads retained evidence under caller-owned operation and photo locks. The expected review
     * digest comes from the caller's review. For bound histories this also checks retained backup
     * identity and contents through read-only handles. An observation conveys no source access,
     * recovery authorization, current source facts, or proof of storage durability.
     */
    static Observation inspect(EditJournalStore store, EditJournalStore.OperationGuard operation,
        EditJournalStore.Guard photo, String reviewId, String transactionId, String expectedReviewSha256,
        History previouslyObserved) throws Exception {
        requireAvailable();
        if (store == null || transactionId == null || !transactionId.matches("[a-f0-9]{32}")
            || expectedReviewSha256 == null || !expectedReviewSha256.matches("[a-f0-9]{64}")) {
            throw new IOException("Missing or invalid timestamp review evidence");
        }
        if (Thread.currentThread().isInterrupted()) throw new InterruptedException("Timestamp inspection interrupted");
        store.requirePhotoOperation(operation, photo, reviewId);
        History history;
        try {
            TimestampTransactionJournal journal =
                TimestampTransactionJournal.openExistingWithinOperation(store, operation, photo, reviewId);
            try (TimestampTransactionJournal.Guard guard = journal.acquire()) {
                history = journal.read(guard, transactionId);
            }
        } catch (IOException incomplete) {
            if (Thread.currentThread().isInterrupted()) throw new InterruptedException("Timestamp inspection interrupted");
            store.requirePhotoOperation(operation, photo, reviewId);
            return new Observation(Classification.NEEDS_REVIEW, null);
        }
        store.requirePhotoOperation(operation, photo, reviewId);
        if (!expectedReviewSha256.equals(history.envelope.reviewSha256)) {
            throw new IOException("Timestamp journal belongs to a different review");
        }
        if (previouslyObserved != null) TimestampTransactionJournal.sameHead(previouslyObserved, history);
        if (history.uncertainAttempt()) return new Observation(Classification.NEEDS_REVIEW, history);
        if (history.last() == State.PREPARED) return new Observation(Classification.PREPARED, history);
        boolean terminal = history.last() == State.ABORTED || history.last() == State.RESTORED;
        return new Observation(terminal ? Classification.TERMINAL_RECEIPT_PRESENT
            : Classification.RECEIPT_PRESENT, history);
    }
}
