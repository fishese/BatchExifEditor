package cc.fishese.photometadataeditor;

import android.content.Context;
import android.media.MediaScannerConnection;
import android.net.Uri;
import android.provider.DocumentsContract;
import androidx.exifinterface.media.ExifInterface;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.Test;
import org.junit.runner.RunWith;
import static org.junit.Assert.*;
import static org.junit.Assume.assumeTrue;

/** Edits a disposable copy of one explicitly selected photo, only in testexif. */
@RunWith(AndroidJUnit4.class)
public class PhoneSampleCopyInstrumentedTest {
    @Test public void writeAndRestoreSuppliedCopy() throws Exception {
        assumeTrue("true".equals(InstrumentationRegistry.getArguments().getString("pmePhoneTest")));
        String id = InstrumentationRegistry.getArguments().getString("pmeFixtureId");
        String sample = InstrumentationRegistry.getArguments().getString("pmeSourceName");
        assertTrue(id != null && id.matches("[a-f0-9]{32}"));
        assertTrue("An explicit testexif JPEG filename is required", sample != null && sample.matches("(?i)[a-z0-9][a-z0-9._ -]{0,119}\\.jpe?g"));
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        Uri tree = PhoneTestFolderInstrumentedTest.tree(context); assertNotNull("testexif grant required", tree);
        Uri originalUri = DocumentsContract.buildDocumentUriUsingTree(tree, "primary:testexif/" + sample);
        MediaStoreOriginalSource originalSource = new MediaStoreOriginalSource(context, originalUri);
        assertEquals(sample, originalSource.name());
        byte[] original;
        try (OriginalBackupPreparer.Opened input = originalSource.openOriginal(); ByteArrayOutputStream bytes = new ByteArrayOutputStream()) {
            assertTrue("Sample must be smaller than 10 MB", input.size() > 0 && input.size() < 10_000_000);
            byte[] buffer = new byte[65536]; int count;
            while ((count = input.stream().read(buffer)) != -1) { if (count > 0) bytes.write(buffer, 0, count); }
            original = bytes.toByteArray(); assertEquals(input.size(), original.length);
        }
        String expected = OriginalStreamDigest.read(new ByteArrayInputStream(original), original.length);
        String copyName = "pme-phone-sample-" + id + ".jpg";
        Uri parent = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree));
        Uri copy = null; Path root = null; boolean safeToClean = true;
        try {
            copy = DocumentsContract.createDocument(context.getContentResolver(), parent, "image/jpeg", copyName);
            assertNotNull(copy); assertEquals("primary:testexif/" + copyName, DocumentsContract.getDocumentId(copy));
            root = Files.createTempDirectory(context.getCacheDir().toPath(), "pme-phone-sample-" + id + "-");
            Path reference = root.resolve("original.jpg"); Files.write(reference, original);
            ExifInterface exif = new ExifInterface(reference.toString());
            String cameraTime = exif.getAttribute(ExifInterface.TAG_DATETIME_ORIGINAL);
            String subseconds = exif.getAttribute(ExifInterface.TAG_SUBSEC_TIME_ORIGINAL);
            assertNotNull("Photo has no EXIF capture time", cameraTime);
            try (OutputStream out = context.getContentResolver().openOutputStream(copy, "w")) { assertNotNull(out); out.write(original); }
            java.util.concurrent.CountDownLatch scanned = new java.util.concurrent.CountDownLatch(1);
            MediaScannerConnection.scanFile(context, new String[]{"/storage/emulated/0/testexif/" + copyName}, new String[]{"image/jpeg"}, (path, uri) -> scanned.countDown());
            assertTrue("Copy scan timed out", scanned.await(30, java.util.concurrent.TimeUnit.SECONDS));
            DocumentPhotoSource source = new DocumentPhotoSource(context, copy);
            OriginalBackupPreparer.Hints hints = source.hints(); assertNotNull(hints);
            try (OriginalBackupPreparer.Opened read = source.openOriginal()) { assertEquals(expected, OriginalStreamDigest.read(read.stream(), read.size())); }
            BackupPlanStore.Plan plan = new BackupPlanStore.Plan(id, copy.toString(), copyName, hints.size, hints.modified, expected);
            Path work = root.resolve("workflow");
            CaptureTimePlan time = CaptureTimePlan.create(cameraTime, subseconds, 10, "Asia/Singapore", true, null);
            PreparedDraftReview review = new PrivateDraftWorkflow(work).prepare(plan, source, time, new GpsDraft(-12.345678, -45.123456), "珊瑚 test",
                "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb", PrivateDraftWorkflow.requiredBytes(original.length));
            if ("true".equals(InstrumentationRegistry.getArguments().getString("pmeRequirePreserved")))
                assertTrue("Supported optional EXIF fields were not all preserved", review.warnings.isEmpty());
            android.os.Bundle status = new android.os.Bundle(); status.putString("warningCount", Integer.toString(review.warnings.size()));
            InstrumentationRegistry.getInstrumentation().sendStatus(0, status);
            Files.copy(work.resolve("stages").resolve(id + ".reference.jpg"), context.getCacheDir().toPath().resolve("pme-phone-sample-before-" + id + ".jpg"));
            Files.copy(work.resolve("stages").resolve(id + ".description.jpg"), context.getCacheDir().toPath().resolve("pme-phone-sample-after-" + id + ".jpg"));
            BackupPlanStore plans = new BackupPlanStore(work.resolve("plans")); VerifiedBackupStore backups = new VerifiedBackupStore(work.resolve("backups"));
            BackupCheckpointStore checkpoints = new BackupCheckpointStore(work.resolve("checkpoints"), new BackupPreparation(plans, backups));
            DraftReviewStore reviews = new DraftReviewStore(work.resolve("reviews"), work.resolve("stages"), plans, checkpoints);
            EditJournalStore journals = new EditJournalStore(work.resolve("journals"));
            PhotoWriteRecovery recovery = new PhotoWriteRecovery(reviews, journals, backups);
            safeToClean = false;
            try {
                assertEquals(SafePhotoWriter.Result.COMMITTED, new SafePhotoWriter(work.resolve("stages"), reviews, journals).apply(id, source, SafePhotoWriter.confirmationToken(review)));
                try (OriginalBackupPreparer.Opened changed = source.openOriginal()) { assertEquals(review.stagedSha256, OriginalStreamDigest.read(changed.stream(), changed.size())); }
            } finally {
                PhotoWriteRecovery.Observation state = recovery.inspect(id, source);
                if (state.state == EditJournalStore.State.PREPARED) recovery.abortPrepared(id, source, state); else recovery.restore(id, source, state);
                try (OriginalBackupPreparer.Opened restored = source.openOriginal()) { assertEquals(expected, OriginalStreamDigest.read(restored.stream(), restored.size())); }
                try (OriginalBackupPreparer.Opened untouched = originalSource.openOriginal()) { assertEquals(expected, OriginalStreamDigest.read(untouched.stream(), untouched.size())); }
                safeToClean = true;
            }
        } finally {
            if (safeToClean) {
                if (copy != null) assertTrue(DocumentsContract.deleteDocument(context.getContentResolver(), copy));
                if (root != null) try (java.util.stream.Stream<Path> paths = Files.walk(root)) {
                    for (Path path : (Iterable<Path>) paths.sorted(java.util.Comparator.reverseOrder())::iterator) Files.delete(path);
                }
            }
        }
    }
}
