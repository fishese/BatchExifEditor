package cc.fishese.photometadataeditor;

import android.content.Context;
import android.content.UriPermission;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.provider.DocumentsContract;
import android.media.MediaScannerConnection;
import android.graphics.Bitmap;
import androidx.exifinterface.media.ExifInterface;
import androidx.core.content.ContextCompat;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import androidx.test.core.app.ActivityScenario;
import com.getcapacitor.JSObject;
import com.getcapacitor.PluginCall;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.Test;
import org.junit.runner.RunWith;
import static org.junit.Assert.*;
import static org.junit.Assume.assumeTrue;

/** Phone tests are restricted to the explicitly named testexif tree. */
@RunWith(AndroidJUnit4.class)
public class PhoneTestFolderInstrumentedTest {
    static final class Call extends PluginCall {
        final java.util.concurrent.CountDownLatch done = new java.util.concurrent.CountDownLatch(1);
        volatile JSObject result; volatile String error;
        Call(String method) { super(null, "PhotoBrowser", "phone-test", method, new JSObject()); }
        @Override public void resolve(JSObject value) { result = value; done.countDown(); }
        @Override public void reject(String message) { error = message; done.countDown(); }
    }
    static Uri tree(Context context) {
        for (UriPermission permission : context.getContentResolver().getPersistedUriPermissions()) {
            Uri uri = permission.getUri();
            try {
                if ("com.android.externalstorage.documents".equals(uri.getAuthority())
                    && "primary:testexif".equalsIgnoreCase(DocumentsContract.getTreeDocumentId(uri))
                    && permission.isReadPermission() && permission.isWritePermission()) return uri;
            } catch (IllegalArgumentException ignored) { /* Not a tree grant. */ }
        }
        return null;
    }
    @Test public void checkAuthorizedTestFolderAccess() {
        assumeTrue("true".equals(InstrumentationRegistry.getArguments().getString("pmePhoneTest")));
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        boolean location = ContextCompat.checkSelfPermission(context, android.Manifest.permission.ACCESS_MEDIA_LOCATION) == PackageManager.PERMISSION_GRANTED;
        android.os.Bundle status = new android.os.Bundle();
        status.putString("testexifWritable", Boolean.toString(tree(context) != null));
        status.putString("originalPhotoPermission", Boolean.toString(location));
        InstrumentationRegistry.getInstrumentation().sendStatus(0, status);
    }
    @Test public void selectAuthorizedTestFolder() throws Exception {
        assumeTrue("true".equals(InstrumentationRegistry.getArguments().getString("pmePhoneTest")));
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        try (ActivityScenario<MainActivity> scenario = ActivityScenario.launch(MainActivity.class)) {
            Call call = new Call("chooseFolder");
            scenario.onActivity(activity -> ((PhotoBrowserPlugin) activity.getBridge().getPlugin("PhotoBrowser").getInstance()).chooseFolder(call));
            assertTrue("Folder selection timed out", call.done.await(120, java.util.concurrent.TimeUnit.SECONDS));
            assertNull(call.error, call.error);
            assertNotNull(call.result);
            assertEquals("primary:testexif", call.result.getString("folder").toLowerCase(java.util.Locale.ROOT));
            assertNotNull("Folder was not granted persistent write access", tree(context));
        }
    }
    @Test public void requestOriginalPhotoPermission() throws Exception {
        assumeTrue("true".equals(InstrumentationRegistry.getArguments().getString("pmePhoneTest")));
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        try (ActivityScenario<MainActivity> scenario = ActivityScenario.launch(MainActivity.class)) {
            Call call = new Call("requestOriginalAccess");
            scenario.onActivity(activity -> ((PhotoBrowserPlugin) activity.getBridge().getPlugin("PhotoBrowser").getInstance()).requestOriginalAccess(call));
            assertTrue("Photo permission request timed out", call.done.await(120, java.util.concurrent.TimeUnit.SECONDS));
            assertNull(call.error, call.error);
            assertEquals(PackageManager.PERMISSION_GRANTED, ContextCompat.checkSelfPermission(context, android.Manifest.permission.ACCESS_MEDIA_LOCATION));
        }
    }
    @Test public void writeAndRecoverSyntheticPhotoInTestFolder() throws Exception {
        assumeTrue("true".equals(InstrumentationRegistry.getArguments().getString("pmePhoneTest")));
        String id = InstrumentationRegistry.getArguments().getString("pmeFixtureId");
        assertTrue("A unique test ID is required", id != null && id.matches("[a-f0-9]{32}"));
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        Uri tree = tree(context); assertNotNull("testexif folder access required", tree);
        assertEquals(PackageManager.PERMISSION_GRANTED, ContextCompat.checkSelfPermission(context, android.Manifest.permission.ACCESS_MEDIA_LOCATION));
        String name = "pme-phone-recovery-" + id + ".jpg";
        Uri parent = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree));
        Uri document = null; Path root = null; boolean safeToClean = true;
        try {
            document = DocumentsContract.createDocument(context.getContentResolver(), parent, "image/jpeg", name);
            assertNotNull(document);
            assertEquals("Unexpected synthetic document location", "primary:testexif/" + name, DocumentsContract.getDocumentId(document));
            root = Files.createTempDirectory(context.getCacheDir().toPath(), "pme-phone-recovery-" + id + "-");
            Bitmap bitmap = Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888);
            ByteArrayOutputStream jpeg = new ByteArrayOutputStream(); assertTrue(bitmap.compress(Bitmap.CompressFormat.JPEG, 90, jpeg)); bitmap.recycle();
            Path fixture = root.resolve("fixture.jpg"); Files.write(fixture, jpeg.toByteArray());
            ExifInterface exif = new ExifInterface(fixture.toString());
            exif.setAttribute(ExifInterface.TAG_DATETIME_ORIGINAL, "2026:02:24 00:00:05");
            exif.setAttribute(ExifInterface.TAG_SUBSEC_TIME_ORIGINAL, "123");
            exif.setLatLong(1.25, 103.5); exif.saveAttributes();
            Files.write(fixture, new byte[]{1, 2, 3, 4}, java.nio.file.StandardOpenOption.APPEND);
            byte[] original = Files.readAllBytes(fixture);
            try (OutputStream out = context.getContentResolver().openOutputStream(document, "w")) { assertNotNull(out); out.write(original); }
            java.util.concurrent.CountDownLatch scanned = new java.util.concurrent.CountDownLatch(1);
            MediaScannerConnection.scanFile(context, new String[]{"/storage/emulated/0/testexif/" + name}, new String[]{"image/jpeg"}, (path, uri) -> scanned.countDown());
            assertTrue("Synthetic photo scan timed out", scanned.await(30, java.util.concurrent.TimeUnit.SECONDS));
            DocumentPhotoSource source = new DocumentPhotoSource(context, document);
            assertEquals(name, source.name());
            OriginalBackupPreparer.Hints hints = source.hints(); assertNotNull("Photo details unavailable", hints);
            String expected = OriginalStreamDigest.read(new java.io.ByteArrayInputStream(original), original.length);
            try (OriginalBackupPreparer.Opened read = source.openOriginal()) {
                assertEquals(original.length, read.size());
                assertEquals("Provider did not return exact original bytes", expected, OriginalStreamDigest.read(read.stream(), read.size()));
            }
            BackupPlanStore.Plan plan = new BackupPlanStore.Plan(id, document.toString(), name, hints.size, hints.modified, expected);
            Path work = root.resolve("workflow");
            PrivateDraftWorkflow workflow = new PrivateDraftWorkflow(work);
            CaptureTimePlan time = CaptureTimePlan.create("2026:02:24 00:00:05", "123", 10, "Asia/Singapore", true, null);
            PreparedDraftReview review = workflow.prepare(plan, source, time, new GpsDraft(-12.345678, -45.123456), "Synthetic phone test 珊瑚",
                "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb", PrivateDraftWorkflow.requiredBytes(original.length));
            if ("true".equals(InstrumentationRegistry.getArguments().getString("pmeExportAudit"))) {
                Files.copy(work.resolve("stages").resolve(id + ".reference.jpg"), context.getCacheDir().toPath().resolve("pme-phone-audit-before-" + id + ".jpg"));
                Files.copy(work.resolve("stages").resolve(id + ".description.jpg"), context.getCacheDir().toPath().resolve("pme-phone-audit-after-" + id + ".jpg"));
            }
            BackupPlanStore plans = new BackupPlanStore(work.resolve("plans"));
            VerifiedBackupStore backups = new VerifiedBackupStore(work.resolve("backups"));
            BackupCheckpointStore checkpoints = new BackupCheckpointStore(work.resolve("checkpoints"), new BackupPreparation(plans, backups));
            DraftReviewStore reviews = new DraftReviewStore(work.resolve("reviews"), work.resolve("stages"), plans, checkpoints);
            EditJournalStore journals = new EditJournalStore(work.resolve("journals"));
            PhotoWriteRecovery recovery = new PhotoWriteRecovery(reviews, journals, backups);
            SafePhotoWriter writer = new SafePhotoWriter(work.resolve("stages"), reviews, journals);
            boolean failWrite = "true".equals(InstrumentationRegistry.getArguments().getString("pmeFailSelectedWrite"));
            safeToClean = false;
            try {
                if (failWrite) {
                    MutablePhotoSource failing = new MutablePhotoSource() {
                        public String uri() { return source.uri(); }
                        public String name() throws Exception { return source.name(); }
                        public OriginalBackupPreparer.Hints hints() throws Exception { return source.hints(); }
                        public OriginalBackupPreparer.Opened openOriginal() throws Exception { return source.openOriginal(); }
                        public UpdateSession openForUpdate() throws Exception {
                            UpdateSession delegate = source.openForUpdate();
                            return new UpdateSession() {
                                public long size() throws Exception { return delegate.size(); }
                                public InputStream openRead() throws Exception { return delegate.openRead(); }
                                public OutputStream openTruncated() throws Exception {
                                    return new java.io.FilterOutputStream(delegate.openTruncated()) {
                                        @Override public void write(byte[] bytes, int offset, int length) throws IOException {
                                            out.write(bytes, offset, Math.min(32, length)); throw new IOException("Injected synthetic write interruption");
                                        }
                                    };
                                }
                                public void sync() throws Exception { delegate.sync(); }
                                public void close() throws IOException { delegate.close(); }
                            };
                        }
                    };
                    assertThrows(IOException.class, () -> writer.apply(id, failing, SafePhotoWriter.confirmationToken(review)));
                    assertEquals(EditJournalStore.State.WRITE_STARTED, recovery.inspect(id, source).state);
                } else {
                    assertEquals(SafePhotoWriter.Result.COMMITTED, writer.apply(id, source, SafePhotoWriter.confirmationToken(review)));
                    try (OriginalBackupPreparer.Opened edited = source.openOriginal()) {
                        assertEquals(review.stagedSha256, OriginalStreamDigest.read(edited.stream(), edited.size()));
                    }
                    if ("true".equals(InstrumentationRegistry.getArguments().getString("pmeGalleryProbe"))) {
                        long immediate = mediaCaptureTime(context, document);
                        java.util.concurrent.CountDownLatch refresh = new java.util.concurrent.CountDownLatch(1);
                        MediaScannerConnection.scanFile(context, new String[]{"/storage/emulated/0/testexif/" + name}, new String[]{"image/jpeg"}, (path, uri) -> refresh.countDown());
                        assertTrue("Synthetic media refresh timed out", refresh.await(30, java.util.concurrent.TimeUnit.SECONDS));
                        long refreshed = mediaCaptureTime(context, document);
                        long expectedCapture = java.time.LocalDateTime.of(2026, 2, 23, 23, 59, 55, 123_000_000).atZone(java.time.ZoneId.of("Asia/Singapore")).toInstant().toEpochMilli();
                        android.os.Bundle gallery = new android.os.Bundle();
                        gallery.putString("immediateCaptureMatches", Boolean.toString(immediate == expectedCapture));
                        gallery.putString("refreshedCaptureMatches", Boolean.toString(refreshed == expectedCapture));
                        gallery.putString("immediateCaptureEpoch", Long.toString(immediate));
                        gallery.putString("refreshedCaptureEpoch", Long.toString(refreshed));
                        gallery.putString("expectedCaptureEpoch", Long.toString(expectedCapture));
                        InstrumentationRegistry.getInstrumentation().sendStatus(0, gallery);
                    }
                    if ("true".equals(InstrumentationRegistry.getArguments().getString("pmePhoneRerun")))
                        checkNoOpAndRedo(root, source, name, review.stagedSha256);
                }
            } finally {
                PhotoWriteRecovery.Observation observation = recovery.inspect(id, source);
                if (observation.state == EditJournalStore.State.PREPARED) recovery.abortPrepared(id, source, observation);
                else recovery.restore(id, source, observation);
                try (OriginalBackupPreparer.Opened restored = source.openOriginal()) {
                    assertEquals(original.length, restored.size());
                    assertEquals(expected, OriginalStreamDigest.read(restored.stream(), restored.size()));
                    safeToClean = true;
                }
            }
        } finally {
            if (safeToClean) {
                if (document != null) assertTrue("Could not remove synthetic photo", DocumentsContract.deleteDocument(context.getContentResolver(), document));
                if (root != null) try (java.util.stream.Stream<Path> paths = Files.walk(root)) {
                    for (Path path : (Iterable<Path>) paths.sorted(java.util.Comparator.reverseOrder())::iterator) Files.delete(path);
                }
            }
        }
    }
    private long mediaCaptureTime(Context context, Uri document) throws Exception {
        Uri media = android.provider.MediaStore.getMediaUri(context, document);
        if (media == null) return -1;
        try (android.database.Cursor cursor = context.getContentResolver().query(media, new String[]{android.provider.MediaStore.Images.Media.DATE_TAKEN}, null, null, null)) {
            return cursor != null && cursor.moveToFirst() && !cursor.isNull(0) ? cursor.getLong(0) : -1;
        }
    }
    private void checkNoOpAndRedo(Path root, DocumentPhotoSource source, String name, String firstHash) throws Exception {
        for (boolean redo : new boolean[]{false, true}) {
            String id = java.util.UUID.randomUUID().toString().replace("-", "");
            Path work = root.resolve(redo ? "redo" : "repeat");
            OriginalBackupPreparer.Hints hints = source.hints(); assertNotNull(hints);
            try (OriginalBackupPreparer.Opened current = source.openOriginal()) {
                assertEquals(firstHash, OriginalStreamDigest.read(current.stream(), current.size()));
            }
            BackupPlanStore.Plan plan = new BackupPlanStore.Plan(id, source.uri(), name, hints.size, hints.modified, firstHash);
            CaptureTimePlan time = CaptureTimePlan.create("2026:02:24 00:00:05", "123", redo ? 70 : 10, "Asia/Singapore", true, null);
            PreparedDraftReview review = new PrivateDraftWorkflow(work).prepare(plan, source, time, new GpsDraft(-12.345678, -45.123456), "Synthetic phone test 珊瑚",
                "cccccccccccccccccccccccccccccccc", PrivateDraftWorkflow.requiredBytes(hints.size));
            BackupPlanStore plans = new BackupPlanStore(work.resolve("plans")); VerifiedBackupStore backups = new VerifiedBackupStore(work.resolve("backups"));
            BackupCheckpointStore checkpoints = new BackupCheckpointStore(work.resolve("checkpoints"), new BackupPreparation(plans, backups));
            DraftReviewStore reviews = new DraftReviewStore(work.resolve("reviews"), work.resolve("stages"), plans, checkpoints);
            EditJournalStore journals = new EditJournalStore(work.resolve("journals"));
            SafePhotoWriter writer = new SafePhotoWriter(work.resolve("stages"), reviews, journals);
            if (!redo) {
                assertEquals(StagedDescriptionVerifier.Status.NO_CHANGE, review.status);
                assertEquals(SafePhotoWriter.Result.NO_CHANGE, writer.apply(id, source, SafePhotoWriter.confirmationToken(review)));
                assertFalse(journals.hasEvidence(id));
            } else {
                assertEquals("2026:02:23 23:58:55", review.time.corrected);
                PhotoWriteRecovery recovery = new PhotoWriteRecovery(reviews, journals, backups);
                try {
                    assertEquals(SafePhotoWriter.Result.COMMITTED, writer.apply(id, source, SafePhotoWriter.confirmationToken(review)));
                    try (OriginalBackupPreparer.Opened edited = source.openOriginal()) {
                        assertEquals(review.stagedSha256, OriginalStreamDigest.read(edited.stream(), edited.size()));
                    }
                } finally {
                    PhotoWriteRecovery.Observation state = recovery.inspect(id, source);
                    if (state.state == EditJournalStore.State.PREPARED) recovery.abortPrepared(id, source, state); else recovery.restore(id, source, state);
                }
            }
            try (OriginalBackupPreparer.Opened current = source.openOriginal()) { assertEquals(firstHash, OriginalStreamDigest.read(current.stream(), current.size())); }
        }
    }
}
