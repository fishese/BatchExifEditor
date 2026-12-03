package cc.fishese.photometadataeditor;

import android.os.Build;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import cc.fishese.photometadataeditor.TimestampBoundPreparationInstrumentedTest.Fixture;
import cc.fishese.photometadataeditor.TimestampRestartRecoveryPlanner.BootMountEvidence;
import cc.fishese.photometadataeditor.TimestampRestartRecoveryPlanner.Disposition;
import cc.fishese.photometadataeditor.TimestampRestartRecoveryPlanner.ModeledSource;
import cc.fishese.photometadataeditor.TimestampTransactionInspector.Observation;
import cc.fishese.photometadataeditor.TimestampTransactionJournal.Envelope;
import cc.fishese.photometadataeditor.TimestampTransactionJournal.History;
import cc.fishese.photometadataeditor.TimestampTransactionJournal.Snapshot;
import cc.fishese.photometadataeditor.TimestampTransactionJournal.Stamp;
import cc.fishese.photometadataeditor.TimestampTransactionJournal.State;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.List;
import org.junit.Test;
import org.junit.runner.RunWith;
import static org.junit.Assert.*;
import static org.junit.Assume.assumeTrue;

@RunWith(AndroidJUnit4.class)
public final class TimestampRestartRecoveryPlannerInstrumentedTest {
    private static final String REVIEW = "1".repeat(32);
    private static final byte[] STAGED = { (byte) 0xff, (byte) 0xd8, 3, 4, 5, (byte) 0xff, (byte) 0xd9 };

    @Test public void requiresBothHeadsAndAnExactPreparedSource() throws Exception {
        requireEnabled();
        try (Fixture f = new Fixture()) {
            History reviewed = f.prepare();
            Observation fresh = f.inspect(REVIEW, null);
            ModeledSource source = source(f.review, f.review.original);
            assertEquals(Disposition.CLOSE_UNCHANGED_CANDIDATE, assess(reviewed, fresh, source));
            assertEquals(Disposition.NEEDS_REVIEW, assess(null, fresh, source));
            assertEquals(Disposition.NEEDS_REVIEW, assess(fresh.history, fresh, source));
            assertEquals(Disposition.NEEDS_REVIEW, assess(reviewed, null, source));
            assertEquals(Disposition.NEEDS_REVIEW, assess(reviewed, fresh, null));
            assertFalse(Files.exists(f.claim(1)));
        }
    }

    @Test public void deniesV2AndIncompleteBackupEvidence() throws Exception {
        requireEnabled();
        try (Fixture legacy = new Fixture(); Fixture bound = new Fixture()) {
            History unbound = legacy.publishV2(false);
            assertEquals(Disposition.NEEDS_REVIEW, assess(unbound, legacy.inspect(REVIEW, null),
                source(legacy.review, legacy.review.original)));

            History reviewed = bound.prepare();
            Files.delete(bound.checkpoint);
            assertEquals(Disposition.NEEDS_REVIEW, assess(reviewed, bound.inspect(REVIEW, null),
                source(bound.review, bound.review.original)));
            assertFalse(Files.exists(bound.checkpoint));
        }
    }

    @Test public void rejectsChangedLocationIdentityBytesAndExactTimes() throws Exception {
        requireEnabled();
        try (Fixture f = new Fixture()) {
            History reviewed = f.prepare();
            Observation fresh = f.inspect(REVIEW, null);
            Envelope envelope = f.review;
            Snapshot exact = envelope.original;
            List<Snapshot> mismatches = List.of(
                new Snapshot(exact.device + 1, exact.inode, exact.size, exact.sha256, exact.bootMount, exact.mtime, exact.ctime),
                new Snapshot(exact.device, exact.inode + 1, exact.size, exact.sha256, exact.bootMount, exact.mtime, exact.ctime),
                new Snapshot(exact.device, exact.inode, exact.size + 1, exact.sha256, exact.bootMount, exact.mtime, exact.ctime),
                new Snapshot(exact.device, exact.inode, exact.size, "a".repeat(64), exact.bootMount, exact.mtime, exact.ctime),
                new Snapshot(exact.device, exact.inode, exact.size, exact.sha256, "other-boot/same-mount", exact.mtime, exact.ctime),
                new Snapshot(exact.device, exact.inode, exact.size, exact.sha256, "same-boot/other-mount", exact.mtime, exact.ctime),
                new Snapshot(exact.device, exact.inode, exact.size, exact.sha256, exact.bootMount, changed(exact.mtime), exact.ctime),
                new Snapshot(exact.device, exact.inode, exact.size, exact.sha256, exact.bootMount, exact.mtime, changed(exact.ctime)));
            for (Snapshot mismatch : mismatches)
                assertEquals(Disposition.NEEDS_REVIEW, assess(reviewed, fresh, source(envelope, mismatch)));

            List<ModeledSource> wrongLocation = List.of(
                new ModeledSource("content://other.provider/items/42", envelope.primaryRoot, envelope.sourcePath,
                    envelope.sourceName, true, 1, BootMountEvidence.MODELED_AVAILABLE, exact),
                new ModeledSource(envelope.sourceUri, "/storage/emulated/1", envelope.sourcePath,
                    envelope.sourceName, true, 1, BootMountEvidence.MODELED_AVAILABLE, exact),
                new ModeledSource(envelope.sourceUri, envelope.primaryRoot, envelope.sourcePath + ".old",
                    envelope.sourceName, true, 1, BootMountEvidence.MODELED_AVAILABLE, exact),
                new ModeledSource(envelope.sourceUri, envelope.primaryRoot, envelope.sourcePath,
                    "renamed.jpg", true, 1, BootMountEvidence.MODELED_AVAILABLE, exact),
                new ModeledSource(envelope.sourceUri, envelope.primaryRoot, envelope.sourcePath,
                    envelope.sourceName, false, 1, BootMountEvidence.MODELED_AVAILABLE, exact),
                new ModeledSource(envelope.sourceUri, envelope.primaryRoot, envelope.sourcePath,
                    envelope.sourceName, true, 2, BootMountEvidence.MODELED_AVAILABLE, exact),
                new ModeledSource(envelope.sourceUri, envelope.primaryRoot, envelope.sourcePath,
                    envelope.sourceName, true, 1, BootMountEvidence.UNAVAILABLE, exact),
                source(envelope, null));
            for (ModeledSource mismatch : wrongLocation)
                assertEquals(Disposition.NEEDS_REVIEW, assess(reviewed, fresh, mismatch));
        }
    }

    @Test public void recognizesExactReceiptsButNeverUsesAnyOfTheFourIntents() throws Exception {
        requireEnabled();
        try (Fixture f = new Fixture(STAGED)) {
            f.prepare();
            Snapshot original = f.review.original;
            Snapshot edited = editedSnapshot(f.review);
            Snapshot timed = new Snapshot(edited.device, edited.inode, edited.size, edited.sha256,
                edited.bootMount, f.review.target, changed(edited.ctime));
            Snapshot restoredBytes = new Snapshot(original.device, original.inode, original.size, original.sha256,
                original.bootMount, changed(timed.mtime), changed(timed.ctime));
            Snapshot restored = new Snapshot(original.device, original.inode, original.size, original.sha256,
                original.bootMount, original.mtime, changed(restoredBytes.ctime));

            checkStep(f, 1, State.BYTE_ATTEMPT, null, edited, Disposition.NEEDS_REVIEW);
            checkStep(f, 2, State.BYTES_VERIFIED, edited, edited, Disposition.RESTORE_ORIGINAL_BYTES_CANDIDATE);
            checkStep(f, 3, State.MTIME_ATTEMPT, null, timed, Disposition.NEEDS_REVIEW);
            checkStep(f, 4, State.OUTPUT_VERIFIED, timed, timed, Disposition.RESTORE_ORIGINAL_BYTES_CANDIDATE);
            checkStep(f, 5, State.COMMITTED, null, timed, Disposition.RESTORE_ORIGINAL_BYTES_CANDIDATE);
            checkStep(f, 6, State.RESTORE_BYTES_ATTEMPT, null, restoredBytes, Disposition.NEEDS_REVIEW);
            checkStep(f, 7, State.RESTORE_BYTES_VERIFIED, restoredBytes, restoredBytes, Disposition.RESTORE_EXACT_MTIME_CANDIDATE);
            checkStep(f, 8, State.RESTORE_MTIME_ATTEMPT, null, restored, Disposition.NEEDS_REVIEW);
            checkStep(f, 9, State.RESTORED, restored, restored, Disposition.NO_PENDING_RECOVERY_CANDIDATE);
            assertFalse(Files.exists(f.claim(10)));
        }
    }

    @Test public void abortedEvidenceHasNoPendingRecovery() throws Exception {
        requireEnabled();
        try (Fixture f = new Fixture()) {
            f.prepare();
            checkStep(f, 1, State.ABORTED, f.review.original, f.review.original, Disposition.NO_PENDING_RECOVERY_CANDIDATE);
            assertTrue(Files.isRegularFile(f.backup));
        }
    }

    @Test public void sourceMatchingANewerVerifiedReceiptStillRequiresReview() throws Exception {
        requireEnabled();
        try (Fixture f = new Fixture(STAGED)) {
            History reviewed = f.prepare();
            Snapshot edited = editedSnapshot(f.review);
            writeSynthetic(f, 1, State.BYTE_ATTEMPT, null, false);
            writeSynthetic(f, 2, State.BYTES_VERIFIED, edited, false);
            Observation fresh = f.inspect(REVIEW, null);
            ModeledSource source = source(f.review, edited);

            assertEquals(State.BYTES_VERIFIED, fresh.history.last());
            assertEquals(Disposition.NEEDS_REVIEW, assess(reviewed, fresh, source));
            assertEquals(Disposition.RESTORE_ORIGINAL_BYTES_CANDIDATE,
                assess(fresh.history, f.inspect(REVIEW, null), source));
        }
    }

    @Test public void rejectsAChangedReceiptAtTheSameSequenceAndState() throws Exception {
        requireEnabled();
        try (Fixture f = new Fixture(STAGED)) {
            f.prepare();
            Snapshot edited = editedSnapshot(f.review);
            writeSynthetic(f, 1, State.BYTE_ATTEMPT, null, false);
            writeSynthetic(f, 2, State.BYTES_VERIFIED, edited, false);
            History reviewed = f.inspect(REVIEW, null).history;

            Snapshot changedReceipt = new Snapshot(edited.device, edited.inode, edited.size, edited.sha256,
                edited.bootMount, edited.mtime, changed(edited.ctime));
            writeSynthetic(f, 2, State.BYTES_VERIFIED, changedReceipt, false);
            Observation fresh = f.inspect(REVIEW, null);
            ModeledSource source = source(f.review, changedReceipt);

            assertEquals(reviewed.entries.size(), fresh.history.entries.size());
            assertEquals(reviewed.last(), fresh.history.last());
            assertEquals(Disposition.NEEDS_REVIEW, assess(reviewed, fresh, source));
            assertEquals(Disposition.RESTORE_ORIGINAL_BYTES_CANDIDATE,
                assess(fresh.history, f.inspect(REVIEW, null), source));
            assertEquals(Disposition.NEEDS_REVIEW,
                assess(fresh.history, f.inspect(REVIEW, null), source(f.review, edited)));
        }
    }

    @Test public void laterWitnessRejectsAnEarlierPrefixAfterBothTrailingFilesDisappear() throws Exception {
        requireEnabled();
        try (Fixture f = new Fixture()) {
            History prepared = f.prepare();
            writeSynthetic(f, 1, State.BYTE_ATTEMPT, null, false);
            History later = f.inspect(REVIEW, null).history;
            assertNotNull(later);
            Files.delete(f.claim(1));
            Files.delete(f.record(1));
            Observation earlier = f.inspect(REVIEW, null);
            ModeledSource original = source(f.review, f.review.original);
            assertEquals(Disposition.NEEDS_REVIEW, assess(later, earlier, original));
            // Without the later witness, both observations see the valid prefix. The result is advisory.
            assertEquals(Disposition.CLOSE_UNCHANGED_CANDIDATE, assess(prepared, earlier, original));
        }
    }

    @Test public void rejectsChangingTheBindingInALaterVersionThreeRecord() throws Exception {
        requireEnabled();
        try (Fixture f = new Fixture()) {
            History prepared = f.prepare();
            writeSynthetic(f, 1, State.BYTE_ATTEMPT, null, true);
            Observation invalid = f.inspect(REVIEW, null);
            assertNull(invalid.history);
            assertEquals(Disposition.NEEDS_REVIEW, assess(prepared, invalid, source(f.review, f.review.original)));
        }
    }

    private static void requireEnabled() {
        assumeTrue(BuildConfig.DEBUG && BuildConfig.WRITE_ACCEPTANCE && BuildConfig.MTIME_PROTOTYPE
            && Build.VERSION.SDK_INT >= 31);
    }

    private static Stamp changed(Stamp time) { return new Stamp(time.seconds, time.nanos + 1); }

    private static Snapshot editedSnapshot(Envelope envelope) {
        Snapshot original = envelope.original;
        return new Snapshot(original.device, original.inode, envelope.stagedSize, envelope.stagedSha256,
            original.bootMount, changed(original.mtime), changed(original.ctime));
    }

    private static Disposition assess(History reviewed, Observation fresh, ModeledSource source) {
        return TimestampRestartRecoveryPlanner.assess(reviewed, fresh, source);
    }

    private static ModeledSource source(Envelope envelope, Snapshot snapshot) {
        return new ModeledSource(envelope.sourceUri, envelope.primaryRoot, envelope.sourcePath, envelope.sourceName,
            true, 1, BootMountEvidence.MODELED_AVAILABLE, snapshot);
    }

    private static void checkStep(Fixture f, int index, State state, Snapshot receipt, Snapshot source,
                                  Disposition expected) throws Exception {
        writeSynthetic(f, index, state, receipt, false);
        History reviewed = f.inspect(REVIEW, null).history;
        assertNotNull(reviewed);
        assertEquals(state, reviewed.last());
        assertEquals(expected, assess(reviewed, f.inspect(REVIEW, null), source(f.review, source)));
    }

    // Production only publishes PREPARED. This fixture supplies later records without touching a source.
    private static void writeSynthetic(Fixture f, int index, State state, Snapshot receipt, boolean changeBinding) throws Exception {
        byte[] prepared = Files.readAllBytes(f.record(0));
        ByteBuffer template = ByteBuffer.wrap(prepared);
        template.position(44);
        template.position(template.position() + Integer.BYTES + template.getInt(template.position()));
        template.position(template.position() + Integer.BYTES + template.getInt(template.position()));
        int digestStart = template.position() + Integer.BYTES;
        int stateOffset = digestStart + template.getInt(template.position());
        byte[] header = Arrays.copyOf(prepared, stateOffset);
        ByteBuffer.wrap(header).putInt(8, index);
        System.arraycopy(Files.readAllBytes(f.claim(index - 1)), 0, header, 12, 32);
        if (changeBinding) header[digestStart] = header[digestStart] == 'a' ? (byte) 'b' : (byte) 'a';
        ByteArrayOutputStream encoded = new ByteArrayOutputStream();
        try (DataOutputStream out = new DataOutputStream(encoded)) {
            out.write(header);
            out.writeInt(state.code);
            out.writeBoolean(receipt != null);
            if (receipt != null) {
                out.writeLong(receipt.device);
                out.writeLong(receipt.inode);
                out.writeLong(receipt.size);
                text(out, receipt.sha256);
                text(out, receipt.bootMount);
                out.writeLong(receipt.mtime.seconds);
                out.writeInt(receipt.mtime.nanos);
                out.writeLong(receipt.ctime.seconds);
                out.writeInt(receipt.ctime.nanos);
            }
            out.write(new byte[32]);
        }
        f.rewriteRecord(index, encoded.toByteArray());
    }

    private static void text(DataOutputStream out, String value) throws Exception {
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        out.writeInt(bytes.length);
        out.write(bytes);
    }
}
