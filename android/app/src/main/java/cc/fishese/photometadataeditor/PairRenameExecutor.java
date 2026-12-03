package cc.fishese.photometadataeditor;

import java.io.IOException;
import cc.fishese.photometadataeditor.PairRenameJournal.ConfirmedPlan;
import cc.fishese.photometadataeditor.PairRenameJournal.Guard;
import cc.fishese.photometadataeditor.PairRenameJournal.History;
import cc.fishese.photometadataeditor.PairRenameJournal.State;
import cc.fishese.photometadataeditor.PairRenamePreflight.FilePlan;
import cc.fishese.photometadataeditor.PairRenamePreflight.Layout;
import static cc.fishese.photometadataeditor.PairRenameJournal.State.*;
import static cc.fishese.photometadataeditor.PairRenamePreflight.Layout.*;

/** Isolated coordinator. No production storage provider implements its backend contract. */
final class PairRenameExecutor {
    interface Backend {
        /**
         * Open the exact reviewed folder, fail if its identity/locator does not agree,
         * and hold a lease until close. The lease must serialize other coordinators
         * for this folder, including coordinators using another journal directory.
         * All reads and mutations must stay bound to that directory's identity.
         * A content URI or a mutable pathname alone does not meet this contract.
         */
        Session open(ConfirmedPlan plan) throws Exception;
    }

    interface Session extends PairRenamePreflight.Folder, AutoCloseable {
        /**
         * Atomically move only the exact expected regular file from fromName to
         * toName in the bound directory, without replacing any existing entry.
         * At the mutation boundary, require its reviewed identity, size, mtime and
         * exact original-byte SHA-256, and reject aliases, changed directories,
         * conflicting folded names and content mutations. The primitive must
         * fail safely under external races; check-then-rename and provider auto-
         * suffixing/copy-delete fallbacks are forbidden. An exception may mean the
         * move occurred, so callers must recover from journal plus fresh evidence.
         */
        void moveExactNoReplace(FilePlan expected, String fromName, String toName) throws Exception;

        /** Make preceding directory changes durable, or fail; never a best-effort no-op. */
        void syncDirectory() throws Exception;

        @Override void close() throws Exception;
    }

    enum Status { COMPLETED, NEEDS_REVIEW, RECOVERY_REQUIRED, INTERRUPTED }

    static final class Result {
        final Status status;
        final State state;
        final Layout layout;
        final String detail;

        private Result(Status status, State state, Layout layout, String detail) {
            this.status = status;
            this.state = state;
            this.layout = layout;
            this.detail = detail;
        }
    }

    private static final class ReviewRequired extends IOException {
        ReviewRequired() { super("Pair evidence does not agree with its durable transition"); }
    }

    private static final class Operation {
        History history;
        Layout observed;
        Result result(Status status, String detail) {
            return new Result(status, history == null ? null : history.last().state, observed, detail);
        }
    }

    private final PairRenameJournal journal;
    private final Backend backend;

    PairRenameExecutor(PairRenameJournal journal, Backend backend) {
        if (journal == null || backend == null) throw new IllegalArgumentException("Missing pair backend or journal");
        this.journal = journal;
        this.backend = backend;
    }

    // Entry points require an explicitly confirmed plan/action from their caller.
    // Failures never trigger automatic rollback, retries or deletion of evidence.
    Result execute(ConfirmedPlan confirmed) { return run(confirmed, null, false); }
    Result resume(String id) { return run(null, id, false); }
    Result rollback(String id) { return run(null, id, true); }

    private Result run(ConfirmedPlan confirmed, String id, boolean rollback) {
        Operation op = new Operation();
        try {
            checkInterrupted();
            try (Guard guard = journal.acquire()) {
                if (confirmed == null) {
                    op.history = journal.read(guard, id);
                    // Visibility after a crashed append does not establish its
                    // durability. No backend may open until the prefix is synced.
                    op.history = journal.verifyDurable(guard, op.history);
                }
                ConfirmedPlan plan = confirmed == null ? op.history.plan : confirmed;
                try (Session session = backend.open(plan)) {
                    if (session == null) throw new IOException("Pair backend session unavailable");
                    if (confirmed != null) {
                        require(op, plan, session, ORIGINAL_NAMES);
                        checkInterrupted();
                        op.history = journal.begin(guard, plan, ORIGINAL_NAMES);
                    }
                    if (rollback) rollBack(op, guard, session);
                    else forward(op, guard, session);
                }
            }
            return op.result(Status.COMPLETED, rollback ? "Original names verified" : "Both target names verified");
        } catch (InterruptedException stopped) {
            Thread.currentThread().interrupt();
            return op.result(Status.INTERRUPTED, "Stopped; recheck journal and folder before continuing");
        } catch (ReviewRequired changed) {
            return op.result(Status.NEEDS_REVIEW, "Folder evidence and journal need review; no inferred repair performed");
        } catch (Exception failed) {
            if (Thread.currentThread().isInterrupted())
                return op.result(Status.INTERRUPTED, "Stopped; recheck journal and folder before continuing");
            return op.result(Status.RECOVERY_REQUIRED, "Operation could not finish; preserve journal and recheck before continuing");
        }
    }

    private void forward(Operation op, Guard guard, Session session) throws Exception {
        while (true) {
            checkInterrupted();
            switch (op.history.last().state) {
                case PREPARED:
                    append(op, guard, session, JPEG_RENAME_STARTED, ORIGINAL_NAMES);
                    break;
                case JPEG_RENAME_STARTED:
                    completeMove(op, session, op.history.plan.pair.jpeg, false, ORIGINAL_NAMES, JPEG_AT_TARGET);
                    append(op, guard, session, JPEG_RENAMED, JPEG_AT_TARGET);
                    break;
                case JPEG_RENAMED:
                    append(op, guard, session, ORF_RENAME_STARTED, JPEG_AT_TARGET);
                    break;
                case ORF_RENAME_STARTED:
                    completeMove(op, session, op.history.plan.pair.orf, false, JPEG_AT_TARGET, BOTH_AT_TARGET);
                    append(op, guard, session, ORF_RENAMED, BOTH_AT_TARGET);
                    break;
                case ORF_RENAMED:
                    syncAndRequire(op, session, BOTH_AT_TARGET);
                    append(op, guard, session, COMMITTED, BOTH_AT_TARGET);
                    break;
                case COMMITTED:
                    require(op, op.history.plan, session, BOTH_AT_TARGET);
                    return;
                default:
                    // A rollback cannot be turned into a new forward operation.
                    throw new ReviewRequired();
            }
        }
    }

    private void rollBack(Operation op, Guard guard, Session session) throws Exception {
        State state = op.history.last().state;
        if (state == PREPARED || state == JPEG_RENAME_STARTED || state == JPEG_RENAMED
                || state == ORF_RENAME_STARTED || state == ORF_RENAMED || state == COMMITTED) {
            Layout layout = inspect(op, op.history.plan, session);
            boolean agrees;
            switch (state) {
                case PREPARED: agrees = layout == ORIGINAL_NAMES; break;
                case JPEG_RENAME_STARTED: agrees = layout == ORIGINAL_NAMES || layout == JPEG_AT_TARGET; break;
                case JPEG_RENAMED: agrees = layout == JPEG_AT_TARGET; break;
                case ORF_RENAME_STARTED: agrees = layout == JPEG_AT_TARGET || layout == BOTH_AT_TARGET; break;
                default: agrees = layout == BOTH_AT_TARGET;
            }
            if (!agrees) throw new ReviewRequired();
            // Even when the intent was interrupted, sync observed moves before
            // publishing an observation on which subsequent recovery will rely.
            syncAndRequire(op, session, layout);
            append(op, guard, session, ROLLBACK_STARTED, layout);
        }
        while (true) {
            checkInterrupted();
            switch (op.history.last().state) {
                case ROLLBACK_STARTED:
                    Layout layout = op.history.last().layout;
                    require(op, op.history.plan, session, layout);
                    if (layout == BOTH_AT_TARGET) append(op, guard, session, ORF_RESTORE_STARTED, layout);
                    else if (layout == JPEG_AT_TARGET) append(op, guard, session, JPEG_RESTORE_STARTED, layout);
                    else if (layout == ORIGINAL_NAMES) append(op, guard, session, ROLLED_BACK, layout);
                    else throw new ReviewRequired();
                    break;
                case ORF_RESTORE_STARTED:
                    completeMove(op, session, op.history.plan.pair.orf, true, BOTH_AT_TARGET, JPEG_AT_TARGET);
                    append(op, guard, session, ORF_RESTORED, JPEG_AT_TARGET);
                    break;
                case ORF_RESTORED:
                    append(op, guard, session, JPEG_RESTORE_STARTED, JPEG_AT_TARGET);
                    break;
                case JPEG_RESTORE_STARTED:
                    completeMove(op, session, op.history.plan.pair.jpeg, true, JPEG_AT_TARGET, ORIGINAL_NAMES);
                    append(op, guard, session, JPEG_RESTORED, ORIGINAL_NAMES);
                    break;
                case JPEG_RESTORED:
                    syncAndRequire(op, session, ORIGINAL_NAMES);
                    append(op, guard, session, ROLLED_BACK, ORIGINAL_NAMES);
                    break;
                case ROLLED_BACK:
                    require(op, op.history.plan, session, ORIGINAL_NAMES);
                    return;
                default: throw new ReviewRequired();
            }
        }
    }

    private void completeMove(Operation op, Session session, FilePlan file, boolean restore,
                              Layout before, Layout after) throws Exception {
        Layout observed = inspect(op, op.history.plan, session);
        if (observed != before && observed != after) throw new ReviewRequired();
        if (observed == before) {
            checkInterrupted();
            session.moveExactNoReplace(file, restore ? file.target : file.source.name,
                restore ? file.source.name : file.target);
        }
        // If a prior process moved the file but failed before sync or completion,
        // sync the observed layout before acknowledging completion, without moving again.
        syncAndRequire(op, session, after);
    }

    private void syncAndRequire(Operation op, Session session, Layout layout) throws Exception {
        checkInterrupted();
        session.syncDirectory();
        require(op, op.history.plan, session, layout);
    }

    private void append(Operation op, Guard guard, Session session, State state, Layout layout) throws Exception {
        require(op, op.history.plan, session, layout);
        checkInterrupted();
        op.history = journal.append(guard, op.history, state, layout);
    }

    private static Layout inspect(Operation op, ConfirmedPlan plan, Session session) throws Exception {
        checkInterrupted();
        op.observed = PairRenamePreflight.inspect(plan.pair, session);
        checkInterrupted();
        return op.observed;
    }

    private static void require(Operation op, ConfirmedPlan plan, Session session, Layout expected) throws Exception {
        if (inspect(op, plan, session) != expected) throw new ReviewRequired();
    }

    private static void checkInterrupted() throws InterruptedException {
        if (Thread.currentThread().isInterrupted()) throw new InterruptedException("Pair operation interrupted");
    }
}
