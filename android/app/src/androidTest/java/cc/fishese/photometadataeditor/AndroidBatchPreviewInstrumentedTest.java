package cc.fishese.photometadataeditor;

import android.content.Context;
import android.graphics.Bitmap;
import androidx.exifinterface.media.ExifInterface;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.stream.Stream;
import org.junit.Test;
import org.junit.runner.RunWith;
import static org.junit.Assert.*;

@RunWith(AndroidJUnit4.class)
public final class AndroidBatchPreviewInstrumentedTest {
    private static final String PHOTO_ID = "11111111111111111111111111111111";
    private static final String FIRST_BATCH = "22222222222222222222222222222222";
    private static final String SECOND_BATCH = "33333333333333333333333333333333";

    private static class SyntheticSource implements MutablePhotoSource {
        final byte[] bytes;
        SyntheticSource(byte[] bytes) { this.bytes = bytes; }
        public String uri() { return "content://example/batch-preview"; }
        public String name() { return "synthetic.jpg"; }
        public OriginalBackupPreparer.Hints hints() { return new OriginalBackupPreparer.Hints(bytes.length, 42); }
        public OriginalBackupPreparer.Opened openOriginal() {
            ByteArrayInputStream input = new ByteArrayInputStream(bytes);
            return new OriginalBackupPreparer.Opened() {
                public long size() { return bytes.length; }
                public InputStream stream() { return input; }
                public void close() throws IOException { input.close(); }
            };
        }
        public UpdateSession openForUpdate() { throw new AssertionError("Preview cannot open a replacement session"); }
    }

    private static final class MutableMemorySource implements MutablePhotoSource {
        private byte[] bytes;
        MutableMemorySource(byte[] bytes) { this.bytes = bytes.clone(); }
        public String uri() { return "content://example/batch-preview"; }
        public String name() { return "synthetic.jpg"; }
        public OriginalBackupPreparer.Hints hints() { return new OriginalBackupPreparer.Hints(bytes.length, 42); }
        public OriginalBackupPreparer.Opened openOriginal() {
            byte[] snapshot = bytes.clone();
            ByteArrayInputStream input = new ByteArrayInputStream(snapshot);
            return new OriginalBackupPreparer.Opened() {
                public long size() { return snapshot.length; }
                public InputStream stream() { return input; }
                public void close() throws IOException { input.close(); }
            };
        }
        public UpdateSession openForUpdate() {
            return new UpdateSession() {
                public long size() { return bytes.length; }
                public InputStream openRead() { return new ByteArrayInputStream(bytes.clone()); }
                public OutputStream openTruncated() {
                    bytes = new byte[0];
                    return new java.io.ByteArrayOutputStream() {
                        @Override public void flush() { bytes = toByteArray(); }
                        @Override public void close() throws IOException { flush(); super.close(); }
                    };
                }
                public void sync() {}
                public void close() {}
            };
        }
    }

    private static byte[] prepareDraft(Path root) throws Exception {
        Path original = root.resolve("synthetic.jpg");
        Bitmap bitmap = Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888);
        try (OutputStream out = Files.newOutputStream(original)) {
            assertTrue(bitmap.compress(Bitmap.CompressFormat.JPEG, 90, out));
        } finally {
            bitmap.recycle();
        }
        ExifInterface exif = new ExifInterface(original.toString());
        exif.setAttribute(ExifInterface.TAG_DATETIME_ORIGINAL, "2026:02:24 00:00:05");
        exif.saveAttributes();

        byte[] bytes = Files.readAllBytes(original);
        SyntheticSource source = new SyntheticSource(bytes);
        String hash = OriginalStreamDigest.read(new ByteArrayInputStream(bytes), bytes.length);
        BackupPlanStore.Plan plan = new BackupPlanStore.Plan(PHOTO_ID, source.uri(), source.name(), bytes.length, 42, hash);
        CaptureTimePlan time = CaptureTimePlan.create("2026:02:24 00:00:05", null, 10, "Asia/Singapore", true, null);
        new PrivateDraftWorkflow(root).prepare(plan, source, time, null, "Synthetic batch preview", PHOTO_ID,
            PrivateDraftWorkflow.requiredBytes(bytes.length));
        return bytes;
    }

    private static void assertOperationHeld(EditJournalStore contender) {
        assertThrows(IOException.class, () -> {
            try (EditJournalStore.OperationGuard unexpected = contender.acquireOperation()) {}
        });
    }

    @Test public void previewKeepsPlanAndStopsSourceChecksWhenResolverLosesGuard() throws Exception {
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        Path root = Files.createTempDirectory(context.getCacheDir().toPath(), "batch-preview-");
        try {
            byte[] original = prepareDraft(root);
            Path journals = root.resolve("journals");
            EditJournalStore contender = new EditJournalStore(journals);
            Path firstPlan = root.resolve("batches").resolve(FIRST_BATCH + ".batch");
            Path lock = journals.resolve("operation.lock");
            SyntheticSource denied = new SyntheticSource(original) {
                @Override public String uri() { throw new AssertionError("Preview accessed source after operation lock loss"); }
                @Override public OriginalBackupPreparer.Opened openOriginal() {
                    throw new AssertionError("Preview opened source after operation lock loss");
                }
            };
            AndroidBatchWorkflow interrupted = new AndroidBatchWorkflow(context, root, plan -> {
                assertOperationHeld(contender);
                assertEquals(PHOTO_ID, plan.id);
                assertTrue(Files.isRegularFile(firstPlan));
                Files.move(lock, journals.resolve("displaced.lock"));
                Files.createFile(lock);
                return new ConfirmedBatchExecutor.Resolved(denied, "synthetic-preview");
            });
            List<String> items = Collections.singletonList(PHOTO_ID);
            assertThrows(IOException.class, () -> interrupted.prepare(FIRST_BATCH, items));
            assertTrue(Files.isRegularFile(firstPlan));
            assertFalse(Files.exists(root.resolve("batches").resolve(FIRST_BATCH + ".confirmed")));
            // The injected unknown journal entry must be resolved before a new operation;
            // otherwise the quarantine correctly blocks the retry.
            Files.delete(journals.resolve("displaced.lock"));

            SyntheticSource checked = new SyntheticSource(original) {
                @Override public OriginalBackupPreparer.Opened openOriginal() {
                    assertOperationHeld(contender);
                    return super.openOriginal();
                }
            };
            AndroidBatchWorkflow retry = new AndroidBatchWorkflow(context, root, plan -> {
                assertOperationHeld(contender);
                return new ConfirmedBatchExecutor.Resolved(checked, "synthetic-preview");
            });
            AndroidBatchWorkflow.Preview preview = retry.prepare(SECOND_BATCH, items);
            assertEquals(SECOND_BATCH, preview.plan.id);
            assertEquals(1, preview.reviews.size());
            assertEquals(PHOTO_ID, preview.reviews.get(0).source.id);
            assertTrue(Files.isRegularFile(firstPlan));
            assertArrayEquals(original, Files.readAllBytes(root.resolve("synthetic.jpg")));
        } finally {
            try (Stream<Path> paths = Files.walk(root)) {
                for (Path path : (Iterable<Path>) paths.sorted(Comparator.reverseOrder())::iterator) Files.delete(path);
            }
        }
    }

    @Test public void cleanupCommittedWithinExecuteRemovesBackupAndReachesCommittedCleaned() throws Exception {
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        Path root = Files.createTempDirectory(context.getCacheDir().toPath(), "batch-autoclean-");
        try {
            byte[] original = prepareDraft(root);
            MutableMemorySource source = new MutableMemorySource(original);
            AndroidBatchWorkflow workflow = new AndroidBatchWorkflow(context, root,
                plan -> new ConfirmedBatchExecutor.Resolved(source, "synthetic-autoclean"));
            AndroidBatchWorkflow.Preview preview = workflow.prepare(FIRST_BATCH, Collections.singletonList(PHOTO_ID));
            workflow.confirm(FIRST_BATCH, preview.plan.token);
            boolean[] cleaned = {false};
            Exception[] cleanupFailure = {null};
            ConfirmedBatchExecutor.Result result = workflow.execute(FIRST_BATCH, () -> false, (operation, item) -> {
                if (item.status == ConfirmedBatchExecutor.Status.COMMITTED) {
                    try { cleaned[0] = workflow.cleanupCommitted(operation, item.reviewId); }
                    catch (Exception failed) { cleanupFailure[0] = failed; }
                }
            });
            assertNull(cleanupFailure[0]);
            assertEquals(1, result.items.size());
            assertEquals(ConfirmedBatchExecutor.Status.COMMITTED, result.items.get(0).status);
            assertTrue("Automatic post-commit backup cleanup must succeed within active OperationGuard", cleaned[0]);
            assertFalse(Files.exists(root.resolve("stages").resolve(PHOTO_ID + ".description.jpg")));
            assertFalse(Files.exists(root.resolve("backups").resolve(PHOTO_ID + ".data")));
            assertTrue(Files.isRegularFile(root.resolve("committed-history").resolve(PHOTO_ID + ".history")));
            ConfirmedBatchExecutor.Reopened reopened = workflow.reopenConfirmed(FIRST_BATCH);
            assertEquals(1, reopened.items.size());
            assertTrue(reopened.items.get(0).committed);
            assertTrue(reopened.items.get(0).backupCleaned);
        } finally {
            try (Stream<Path> paths = Files.walk(root)) {
                for (Path path : (Iterable<Path>) paths.sorted(Comparator.reverseOrder())::iterator) Files.delete(path);
            }
        }
    }
}
