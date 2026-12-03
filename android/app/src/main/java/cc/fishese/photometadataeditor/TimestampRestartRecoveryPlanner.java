package cc.fishese.photometadataeditor;

import cc.fishese.photometadataeditor.TimestampTransactionInspector.Classification;
import cc.fishese.photometadataeditor.TimestampTransactionInspector.Observation;
import cc.fishese.photometadataeditor.TimestampTransactionJournal.Envelope;
import cc.fishese.photometadataeditor.TimestampTransactionJournal.History;
import cc.fishese.photometadataeditor.TimestampTransactionJournal.Snapshot;
import java.io.IOException;

/** Models possible restart dispositions. It performs no I/O and grants no source or journal authority. */
final class TimestampRestartRecoveryPlanner {
    enum Disposition {
        NEEDS_REVIEW,
        CLOSE_UNCHANGED_CANDIDATE,
        RESTORE_ORIGINAL_BYTES_CANDIDATE,
        RESTORE_EXACT_MTIME_CANDIDATE,
        NO_PENDING_RECOVERY_CANDIDATE
    }

    enum BootMountEvidence { MODELED_AVAILABLE, UNAVAILABLE }

    /**
     * Modeled facts from one stable observation. This type does not establish source provenance.
     * A future caller must establish original-byte access and trusted boot/mount identity separately.
     */
    static final class ModeledSource {
        final String uri, primaryRoot, path, name;
        final boolean regularFile;
        final long linkCount;
        final BootMountEvidence bootMountEvidence;
        final Snapshot snapshot;

        ModeledSource(String uri, String primaryRoot, String path, String name, boolean regularFile, long linkCount,
                      BootMountEvidence bootMountEvidence, Snapshot snapshot) {
            this.uri = uri;
            this.primaryRoot = primaryRoot;
            this.path = path;
            this.name = name;
            this.regularFile = regularFile;
            this.linkCount = linkCount;
            this.bootMountEvidence = bootMountEvidence;
            this.snapshot = snapshot;
        }

        boolean matchesLocation(Envelope envelope) {
            return bootMountEvidence == BootMountEvidence.MODELED_AVAILABLE && regularFile && linkCount == 1
                && envelope.sourceUri.equals(uri) && envelope.primaryRoot.equals(primaryRoot)
                && envelope.sourcePath.equals(path) && envelope.sourceName.equals(name);
        }
    }

    private TimestampRestartRecoveryPlanner() {}

    /**
     * Both the initially reviewed head and a fresh read-only observation are required. Equal heads
     * cannot reveal an intent whose claim and record both disappeared before either observation.
     * A candidate is advisory even when the modeled source and retained backup exactly match.
     */
    static Disposition assess(History reviewedHead, Observation fresh, ModeledSource source) {
        if (reviewedHead == null || fresh == null || fresh.history == null || reviewedHead == fresh.history
            || fresh.classification == Classification.NEEDS_REVIEW || source == null) return Disposition.NEEDS_REVIEW;
        History current = fresh.history;
        if (current.backupBinding == null || current.uncertainAttempt()) return Disposition.NEEDS_REVIEW;
        try {
            TimestampTransactionJournal.sameHead(reviewedHead, current);
        } catch (IOException stale) {
            return Disposition.NEEDS_REVIEW;
        }
        if (!source.matchesLocation(current.envelope) || !current.matchesReceipt(source.snapshot)) return Disposition.NEEDS_REVIEW;

        switch (current.last()) {
            case PREPARED: return Disposition.CLOSE_UNCHANGED_CANDIDATE;
            case BYTES_VERIFIED:
            case OUTPUT_VERIFIED:
            case COMMITTED: return Disposition.RESTORE_ORIGINAL_BYTES_CANDIDATE;
            case RESTORE_BYTES_VERIFIED: return Disposition.RESTORE_EXACT_MTIME_CANDIDATE;
            case ABORTED:
            case RESTORED: return Disposition.NO_PENDING_RECOVERY_CANDIDATE;
            default: return Disposition.NEEDS_REVIEW;
        }
    }
}
