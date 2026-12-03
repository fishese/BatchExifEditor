package cc.fishese.photometadataeditor;

import android.graphics.Bitmap;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Comparator;
import java.util.List;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

@RunWith(AndroidJUnit4.class)
public class SafePhotoWriterReadbackInstrumentedTest {
    private static final String ID = "0123456789abcdef0123456789abcdef";
    private static final String URI = "content://test/readback-photo";
    private static final String NAME = "test.jpg";
    private enum Readback { MATCHING, DIFFERENT, UNAVAILABLE }

    private Path sandbox;
    private Path photo;
    private Path backup;
    private byte[] original;
    private byte[] staged;
    private PreparedDraftReview review;
    private SafePhotoWriter writer;
    private EditJournalStore journals;
    private PhotoWriteRecovery recovery;

    @Before public void prepareDraft() throws Exception {
        Path cache = InstrumentationRegistry.getInstrumentation().getTargetContext().getCacheDir().toPath().toRealPath();
        sandbox = Files.createTempDirectory(cache, "pme-writer-readback-");
        Path files = Files.createDirectory(sandbox.resolve("files"));
        Path root = Files.createDirectory(files.resolve("private-draft-reviews"));
        for (String directory : List.of("backups", "checkpoints", "plans", "reviews", "stages"))
            Files.createDirectory(root.resolve(directory));

        original = jpeg(0xff336699);
        staged = jpeg(0xffcc9966);
        photo = Files.write(sandbox.resolve(NAME), original);
        BackupPlanStore plans = new BackupPlanStore(root.resolve("plans"));
        VerifiedBackupStore backups = new VerifiedBackupStore(root.resolve("backups"));
        BackupCheckpointStore checkpoints = new BackupCheckpointStore(root.resolve("checkpoints"), new BackupPreparation(plans, backups));
        BackupPlanStore.Plan plan = new BackupPlanStore.Plan(ID, URI, NAME, original.length, 0, hash(original));
        CaptureTimePlan time = CaptureTimePlan.create("2024:05:12 12:00:00", null, 1, "UTC", true, 0);
        Path stages = root.resolve("stages");
        PreparedDraftReview draft = PreparedDraftReview.restore(plan, time, null, "Caption", "fedcba9876543210fedcba9876543210",
            staged.length, hash(staged), StagedDescriptionVerifier.Status.MATCHES_DRAFT, java.util.Collections.emptyList(), stages, checkpoints);
        backup = Files.write(root.resolve("backups").resolve(ID + ".data"), original);
        Files.write(root.resolve("backups").resolve(ID + ".record"), VerifiedBackupStore.recordBytes(plan.size, plan.sha256));
        Files.write(root.resolve("checkpoints").resolve(ID + ".ready"), BackupCheckpointStore.bytes(plan));
        Files.write(root.resolve("plans").resolve(ID + ".plan"), BackupPlanStore.encode(plan));
        Files.write(root.resolve("reviews").resolve(ID + ".review"), DraftReviewStore.encode(draft));
        Files.write(stages.resolve(ID + ".reference.jpg"), original);
        Files.write(stages.resolve(ID + ".description.jpg"), staged);
        DraftReviewStore reviews = new DraftReviewStore(root.resolve("reviews"), stages, plans, checkpoints);
        review = reviews.read(ID);
        journals = new EditJournalStore(root.resolve("journals"));
        writer = new SafePhotoWriter(stages, reviews, journals);
        recovery = new PhotoWriteRecovery(reviews, journals, backups);
    }

    @After public void cleanUp() throws IOException {
        if (sandbox == null) return;
        try (Stream<Path> paths = Files.walk(sandbox)) {
            for (Path path : paths.sorted(Comparator.reverseOrder()).collect(Collectors.toList())) Files.delete(path);
        }
    }

    @Test public void matchingReopenedOriginalCommits() throws Exception {
        SyntheticSource source = new SyntheticSource(Readback.MATCHING);
        assertEquals(SafePhotoWriter.Result.COMMITTED, writer.apply(ID, source, SafePhotoWriter.confirmationToken(review)));
        assertEquals(1, source.postWriteOpens);
        assertEquals(List.of(EditJournalStore.State.PREPARED, EditJournalStore.State.WRITE_STARTED,
            EditJournalStore.State.OUTPUT_VERIFIED, EditJournalStore.State.COMMITTED), states());
        assertArrayEquals(staged, Files.readAllBytes(photo));
    }

    @Test public void differentReopenedBytesRetainRecoverableWrite() throws Exception {
        assertRecoverableReadbackFailure(Readback.DIFFERENT, "Reopened photo readback differs");
    }

    @Test public void unavailableReopenedBytesRetainRecoverableWrite() throws Exception {
        assertRecoverableReadbackFailure(Readback.UNAVAILABLE, "Original read unavailable");
    }

    @Test public void restoreCloseFailureRetainsRecoverableRestore() throws Exception {
        assertRecoverableRestoreFailure(Readback.MATCHING, true, "Update close failed");
    }

    @Test public void differentReopenedBytesRetainRecoverableRestore() throws Exception {
        assertRecoverableRestoreFailure(Readback.DIFFERENT, false, "Reopened restored photo readback differs");
    }

    @Test public void unavailableReopenedBytesRetainRecoverableRestore() throws Exception {
        assertRecoverableRestoreFailure(Readback.UNAVAILABLE, false, "Original read unavailable");
    }

    private void assertRecoverableReadbackFailure(Readback readback, String message) throws Exception {
        SyntheticSource source = new SyntheticSource(readback);
        IOException failure = assertThrows(IOException.class, () -> writer.apply(ID, source, SafePhotoWriter.confirmationToken(review)));
        assertEquals(message, failure.getMessage());
        assertEquals(1, source.postWriteOpens);
        assertEquals(List.of(EditJournalStore.State.PREPARED, EditJournalStore.State.WRITE_STARTED), states());
        assertArrayEquals(staged, Files.readAllBytes(photo));
        assertArrayEquals(original, Files.readAllBytes(backup));

        PhotoWriteRecovery.Observation observation = recovery.inspect(ID, source);
        assertEquals(EditJournalStore.State.WRITE_STARTED, observation.state);
        assertEquals(review.stagedSha256, observation.sha256);
        recovery.restore(ID, new SyntheticSource(Readback.MATCHING), observation);
        assertArrayEquals(original, Files.readAllBytes(photo));
        assertEquals(List.of(EditJournalStore.State.PREPARED, EditJournalStore.State.WRITE_STARTED,
            EditJournalStore.State.RESTORE_STARTED, EditJournalStore.State.RESTORED), states());
    }

    private void assertRecoverableRestoreFailure(Readback readback, boolean failClose, String message) throws Exception {
        SyntheticSource available = new SyntheticSource(Readback.MATCHING);
        assertEquals(SafePhotoWriter.Result.COMMITTED, writer.apply(ID, available, SafePhotoWriter.confirmationToken(review)));
        PhotoWriteRecovery.Observation before = recovery.inspect(ID, available);
        assertEquals(EditJournalStore.State.COMMITTED, before.state);
        assertEquals(review.stagedSha256, before.sha256);

        SyntheticSource failing = new SyntheticSource(readback, failClose);
        IOException failure = assertThrows(IOException.class, () -> recovery.restore(ID, failing, before));
        assertEquals(message, failure.getMessage());
        assertEquals(failClose ? 0 : 1, failing.postWriteOpens);
        assertEquals(1, failing.truncations);
        List<EditJournalStore.State> pending = List.of(EditJournalStore.State.PREPARED, EditJournalStore.State.WRITE_STARTED,
            EditJournalStore.State.OUTPUT_VERIFIED, EditJournalStore.State.COMMITTED, EditJournalStore.State.RESTORE_STARTED);
        assertEquals(pending, states());
        assertArrayEquals(original, Files.readAllBytes(photo));
        assertArrayEquals(original, Files.readAllBytes(backup));

        SyntheticSource retry = new SyntheticSource(Readback.MATCHING);
        PhotoWriteRecovery.Observation interrupted = recovery.inspect(ID, retry);
        assertEquals(EditJournalStore.State.RESTORE_STARTED, interrupted.state);
        assertEquals(review.source.sha256, interrupted.sha256);
        recovery.restore(ID, retry, interrupted);
        assertEquals(0, retry.truncations);
        assertEquals(1, retry.postWriteOpens);
        assertEquals(EditJournalStore.State.RESTORED, recovery.inspect(ID, retry).state);
        assertArrayEquals(original, Files.readAllBytes(photo));
        assertArrayEquals(original, Files.readAllBytes(backup));
    }

    private List<EditJournalStore.State> states() throws Exception {
        try (EditJournalStore.Guard guard = journals.acquire(ID)) {
            return journals.read(guard, review).states;
        }
    }

    private final class SyntheticSource implements MutablePhotoSource {
        private final Readback readback;
        private final boolean failClose;
        private boolean updateOpen;
        private boolean synced;
        private int postWriteOpens;
        private int truncations;

        SyntheticSource(Readback readback) { this(readback, false); }
        SyntheticSource(Readback readback, boolean failClose) {
            this.readback = readback;
            this.failClose = failClose;
        }
        @Override public String uri() { return URI; }
        @Override public String name() { return NAME; }
        @Override public OriginalBackupPreparer.Hints hints() throws IOException {
            return new OriginalBackupPreparer.Hints(Files.size(photo), 0);
        }
        @Override public OriginalBackupPreparer.Opened openOriginal() throws IOException {
            assertFalse("Update session must close before original read", updateOpen);
            byte[] bytes = Files.readAllBytes(photo);
            if (synced) {
                postWriteOpens++;
                if (readback == Readback.UNAVAILABLE) throw new IOException("Original read unavailable");
                if (readback == Readback.DIFFERENT) bytes[bytes.length - 1] ^= 1;
            }
            InputStream input = new ByteArrayInputStream(bytes);
            return new OriginalBackupPreparer.Opened() {
                @Override public long size() { return bytes.length; }
                @Override public InputStream stream() { return input; }
                @Override public void close() throws IOException { input.close(); }
            };
        }
        @Override public UpdateSession openForUpdate() {
            assertFalse(updateOpen);
            updateOpen = true;
            return new UpdateSession() {
                @Override public long size() throws IOException { return Files.size(photo); }
                @Override public InputStream openRead() throws IOException { return Files.newInputStream(photo); }
                @Override public OutputStream openTruncated() throws IOException {
                    truncations++;
                    return Files.newOutputStream(photo, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING);
                }
                @Override public void sync() throws IOException {
                    try (FileChannel channel = FileChannel.open(photo, StandardOpenOption.WRITE)) { channel.force(true); }
                    synced = true;
                }
                @Override public void close() throws IOException {
                    updateOpen = false;
                    if (failClose) throw new IOException("Update close failed");
                }
            };
        }
    }

    private static String hash(byte[] bytes) throws Exception {
        return OriginalStreamDigest.read(new ByteArrayInputStream(bytes), bytes.length);
    }

    private static byte[] jpeg(int color) {
        Bitmap bitmap = Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888);
        try {
            bitmap.eraseColor(color);
            ByteArrayOutputStream jpeg = new ByteArrayOutputStream();
            assertTrue(bitmap.compress(Bitmap.CompressFormat.JPEG, 90, jpeg));
            return jpeg.toByteArray();
        } finally { bitmap.recycle(); }
    }
}
