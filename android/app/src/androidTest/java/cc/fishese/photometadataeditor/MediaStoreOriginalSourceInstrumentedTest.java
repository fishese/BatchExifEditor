package cc.fishese.photometadataeditor;

import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.graphics.Bitmap;
import android.net.Uri;
import android.os.Build;
import android.provider.DocumentsContract;
import android.provider.MediaStore;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import androidx.test.core.app.ActivityScenario;
import androidx.exifinterface.media.ExifInterface;
import com.getcapacitor.JSObject;
import com.getcapacitor.PluginCall;
import java.io.ByteArrayOutputStream;
import java.io.FileNotFoundException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.UUID;
import org.junit.Test;
import org.junit.runner.RunWith;
import static org.junit.Assert.*;
import static org.junit.Assume.assumeTrue;

@RunWith(AndroidJUnit4.class)
public class MediaStoreOriginalSourceInstrumentedTest {
    private static void reserveSourceMutation(PhotoBrowserPlugin plugin, JSObject payload) throws Exception {
        Call reservation = new Call("reserveSourceMutation", new JSObject());
        plugin.reserveSourceMutation(reservation);
        payload.put("mutationId", reservation.await().getString("mutationId"));
    }

    private static final class Call extends PluginCall {
        final java.util.concurrent.CountDownLatch done = new java.util.concurrent.CountDownLatch(1);
        volatile JSObject result;
        volatile String error;
        Call(String method, JSObject data) { super(null, "PhotoBrowser", "test", method, data); }
        @Override public void resolve(JSObject data) { result = data; done.countDown(); }
        @Override public void resolve() { result = new JSObject(); done.countDown(); }
        @Override public void reject(String message) { error = message; done.countDown(); }
        JSObject await() throws Exception {
            assertTrue("Native draft call timed out", done.await(30, java.util.concurrent.TimeUnit.SECONDS));
            assertNull(error, error);
            return result;
        }
        void awaitError() throws Exception {
            assertTrue("Native draft call timed out", done.await(30, java.util.concurrent.TimeUnit.SECONDS));
            assertNotNull("Expected native rejection", error);
        }
    }
    @Test public void unavailableEditingRejectsBridgeAndServiceLaunch() throws Exception {
        assumeTrue(Build.VERSION.SDK_INT < 29 || !BuildConfig.WRITE_ACCEPTANCE);
        String reason = Build.VERSION.SDK_INT < 29 ? "Editing original photos requires Android 10 or later"
            : "Editing is not enabled in this build";
        try (ActivityScenario<MainActivity> scenario = ActivityScenario.launch(MainActivity.class)) {
            java.util.concurrent.atomic.AtomicReference<PhotoBrowserPlugin> plugin = new java.util.concurrent.atomic.AtomicReference<>();
            String batchId = "a".repeat(32), token = "b".repeat(64);
            scenario.onActivity(activity -> {
                plugin.set((PhotoBrowserPlugin) activity.getBridge().getPlugin("PhotoBrowser").getInstance());
                assertEquals(reason, assertThrows(IllegalStateException.class,
                    () -> ConfirmedBatchService.startConfirmed(activity, batchId, token)).getMessage());
            });
            Call available = new Call("writeAvailability", new JSObject()); plugin.get().writeAvailability(available);
            JSObject availability = available.await();
            assertFalse(availability.getBoolean("enabled"));
            assertEquals(reason, availability.getString("reason"));
            JSObject data = new JSObject(); data.put("confirmed", true); data.put("batchId", batchId); data.put("reviewToken", token);
            Call apply = new Call("applyBatchReview", data); plugin.get().applyBatchReview(apply); apply.awaitError();
            assertEquals(reason, apply.error);
            assertFalse(ConfirmedBatchService.snapshot().getBoolean("running"));
        }
    }
    @Test public void savesAndVerifiesOnlyTheSelectedSyntheticReport() throws Exception {
        assumeTrue(Build.VERSION.SDK_INT >= 29 && ("ranchu".equals(Build.HARDWARE) || "goldfish".equals(Build.HARDWARE))
            && "true".equals(InstrumentationRegistry.getArguments().getString("pmeReportTest")));
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext(); ContentResolver resolver = context.getContentResolver();
        ContentValues values = new ContentValues(); values.put(MediaStore.MediaColumns.DISPLAY_NAME, "pme-report-" + UUID.randomUUID() + ".json");
        values.put(MediaStore.MediaColumns.MIME_TYPE, "application/json"); values.put(MediaStore.MediaColumns.RELATIVE_PATH, "Download/PME-Report-Test/");
        values.put(MediaStore.MediaColumns.IS_PENDING, 1);
        Uri destination = resolver.insert(MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), values); assertNotNull(destination);
        String report = "{\"format\":\"photo-metadata-editor-batch-report\",\"name\":\"珊瑚\"}\n";
        try (ActivityScenario<MainActivity> scenario = ActivityScenario.launch(MainActivity.class)) {
            java.util.concurrent.atomic.AtomicReference<PhotoBrowserPlugin> plugin = new java.util.concurrent.atomic.AtomicReference<>();
            scenario.onActivity(activity -> plugin.set((PhotoBrowserPlugin) activity.getBridge().getPlugin("PhotoBrowser").getInstance()));
            JSObject data = new JSObject(); data.put("_pmeBatchReport", report);
            Call cancelled = new Call("exportBatchReport", data); plugin.get().acceptBatchReportResult(cancelled, android.app.Activity.RESULT_CANCELED, null);
            assertTrue(cancelled.await().getBoolean("cancelled"));
            Call saved = new Call("exportBatchReport", data);
            plugin.get().acceptBatchReportResult(saved, android.app.Activity.RESULT_OK, new android.content.Intent().setData(destination));
            JSObject result = saved.await(); assertFalse(result.getBoolean("cancelled")); assertTrue(result.getBoolean("verified"));
            try (InputStream read = resolver.openInputStream(destination)) {
                assertNotNull(read); assertArrayEquals(report.getBytes(java.nio.charset.StandardCharsets.UTF_8), read.readAllBytes());
            }
            Call invalid = new Call("exportBatchReport", data);
            plugin.get().acceptBatchReportResult(invalid, android.app.Activity.RESULT_OK, new android.content.Intent().setData(Uri.parse("file:///not-a-selected-document")));
            invalid.awaitError();
            try (InputStream read = resolver.openInputStream(destination)) {
                assertNotNull(read); assertArrayEquals(report.getBytes(java.nio.charset.StandardCharsets.UTF_8), read.readAllBytes());
            }
        } finally { assertEquals(1, resolver.delete(destination, null, null)); }
    }
    @Test public void refusesOriginalReadWhenLocationPermissionIsDenied() throws Exception {
        assumeTrue(Build.VERSION.SDK_INT >= 29 && "true".equals(InstrumentationRegistry.getArguments().getString("pmeExpectDenied")));
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        MediaStoreOriginalSource original = new MediaStoreOriginalSource(context, Uri.parse("content://media/external/images/media/1"));
        assertThrows(SecurityException.class, original::openOriginal);
    }
    @Test public void preparesBackupFromSyntheticOriginalMedia() throws Exception {
        exercise(false);
    }
    @Test public void preparesBackupFromSyntheticSelectedFolder() throws Exception {
        assumeTrue("true".equals(InstrumentationRegistry.getArguments().getString("pmeSelectedFolder")));
        exercise(true);
    }
    @Test public void selectedSyntheticDocumentHasPersistentWritableAccess() throws Exception {
        String raw = InstrumentationRegistry.getArguments().getString("pmeDocumentUri");
        String grant = InstrumentationRegistry.getArguments().getString("pmeGrantUri");
        assumeTrue(raw != null && grant != null);
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        boolean persisted = false;
        for (android.content.UriPermission permission : context.getContentResolver().getPersistedUriPermissions()) {
            if (grant.equals(permission.getUri().toString())) persisted = permission.isReadPermission() && permission.isWritePermission();
        }
        assertTrue("Selected access must survive restart for the writer", persisted);
        DocumentPhotoSource source = new DocumentPhotoSource(context, Uri.parse(raw));
        String expected; long size;
        try (OriginalBackupPreparer.Opened original = source.openOriginal()) {
            size = original.size(); expected = OriginalStreamDigest.read(original.stream(), size);
        }
        try (MutablePhotoSource.UpdateSession update = source.openForUpdate(); java.io.InputStream input = update.openRead()) {
            assertEquals(size, update.size());
            assertEquals(expected, OriginalStreamDigest.read(input, size));
        }
    }
    @Test public void selectedSyntheticDocumentCanBeWrittenAndRestored() throws Exception {
        String raw = InstrumentationRegistry.getArguments().getString("pmeDocumentUri");
        assumeTrue(raw != null && "true".equals(InstrumentationRegistry.getArguments().getString("pmeWriteSelectedFixture")));
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        DocumentPhotoSource source = new DocumentPhotoSource(context, Uri.parse(raw));
        String fixtureName = source.name();
        assertTrue("Synthetic fixture required", "pme-provider-grant-fixture.jpg".equals(fixtureName) || "pme-gps.jpg".equals(fixtureName));
        OriginalBackupPreparer.Hints hints = source.hints();
        assertNotNull(hints);
        String hash;
        try (OriginalBackupPreparer.Opened original = source.openOriginal()) { hash = OriginalStreamDigest.read(original.stream(), original.size()); }
        String id = UUID.randomUUID().toString().replace("-", "");
        Path root = Files.createTempDirectory(context.getCacheDir().toPath(), "pme-selected-provider-");
        boolean restored = false;
        try {
            BackupPlanStore.Plan plan = new BackupPlanStore.Plan(id, raw, source.name(), hints.size, hints.modified, hash);
            PrivateDraftWorkflow workflow = new PrivateDraftWorkflow(root);
            String cameraTime = "pme-gps.jpg".equals(fixtureName) ? "2024:03:10 04:30:00" : "2026:02:24 00:00:05";
            CaptureTimePlan time = CaptureTimePlan.create(cameraTime, "123", 10, "Asia/Singapore", true, null);
            PreparedDraftReview review = workflow.prepare(plan, source, time, null, "Synthetic test",
                "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb", PrivateDraftWorkflow.requiredBytes(hints.size));
            BackupPlanStore plans = new BackupPlanStore(root.resolve("plans"));
            VerifiedBackupStore backups = new VerifiedBackupStore(root.resolve("backups"));
            BackupCheckpointStore checkpoints = new BackupCheckpointStore(root.resolve("checkpoints"), new BackupPreparation(plans, backups));
            DraftReviewStore reviews = new DraftReviewStore(root.resolve("reviews"), root.resolve("stages"), plans, checkpoints);
            EditJournalStore journals = new EditJournalStore(root.resolve("journals"));
            PhotoWriteRecovery recovery = new PhotoWriteRecovery(reviews, journals, backups);
            try {
                SafePhotoWriter writer = new SafePhotoWriter(root.resolve("stages"), reviews, journals);
                if ("true".equals(InstrumentationRegistry.getArguments().getString("pmeFailSelectedWrite"))) {
                    MutablePhotoSource failing = new MutablePhotoSource() {
                        public String uri() { return source.uri(); }
                        public String name() throws Exception { return source.name(); }
                        public OriginalBackupPreparer.Hints hints() throws Exception { return source.hints(); }
                        public OriginalBackupPreparer.Opened openOriginal() throws Exception { return source.openOriginal(); }
                        public UpdateSession openForUpdate() throws Exception {
                            UpdateSession delegate = source.openForUpdate();
                            return new UpdateSession() {
                                public long size() throws Exception { return delegate.size(); }
                                public java.io.InputStream openRead() throws Exception { return delegate.openRead(); }
                                public OutputStream openTruncated() throws Exception {
                                    OutputStream out = delegate.openTruncated();
                                    return new java.io.FilterOutputStream(out) {
                                        @Override public void write(byte[] b, int off, int len) throws java.io.IOException {
                                            out.write(b, off, Math.min(32, len)); throw new java.io.IOException("Injected partial provider write");
                                        }
                                    };
                                }
                                public void sync() throws Exception { delegate.sync(); }
                                public void close() throws java.io.IOException { delegate.close(); }
                            };
                        }
                    };
                    assertThrows(java.io.IOException.class, () -> writer.apply(id, failing, SafePhotoWriter.confirmationToken(review)));
                    assertEquals(EditJournalStore.State.WRITE_STARTED, recovery.inspect(id, source).state);
                } else {
                    assertEquals(SafePhotoWriter.Result.COMMITTED, writer.apply(id, source, SafePhotoWriter.confirmationToken(review)));
                    try (OriginalBackupPreparer.Opened output = source.openOriginal()) {
                        assertEquals(review.stagedSha256, OriginalStreamDigest.read(output.stream(), output.size()));
                    }
                }
            } finally {
                PhotoWriteRecovery.Observation current = recovery.inspect(id, source);
                if (current.state == EditJournalStore.State.PREPARED) recovery.abortPrepared(id, source, current);
                else recovery.restore(id, source, current);
                try (OriginalBackupPreparer.Opened original = source.openOriginal()) {
                    assertEquals(hash, OriginalStreamDigest.read(original.stream(), original.size()));
                    restored = true;
                }
            }
        } finally {
            if (restored) try (java.util.stream.Stream<Path> paths = Files.walk(root)) {
                for (Path path : (Iterable<Path>) paths.sorted(java.util.Comparator.reverseOrder())::iterator) Files.delete(path);
            }
        }
    }
    private void exercise(boolean selectedFolder) throws Exception {
        assumeTrue(Build.VERSION.SDK_INT >= 29);
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext(); ContentResolver resolver = context.getContentResolver();
        Bitmap bitmap = Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888);
        ByteArrayOutputStream encoded = new ByteArrayOutputStream(); assertTrue(bitmap.compress(Bitmap.CompressFormat.JPEG, 90, encoded)); bitmap.recycle();
        Path fixture = Files.createTempFile(context.getCacheDir().toPath(), "pme-gps-fixture-", ".jpg"); byte[] jpeg;
        try {
            Files.write(fixture, encoded.toByteArray());
            ExifInterface exif = new ExifInterface(fixture.toString()); exif.setLatLong(12.25, -23.5);
            exif.setAttribute(ExifInterface.TAG_DATETIME_ORIGINAL, "2026:02:24 00:00:05");
            exif.setAttribute(ExifInterface.TAG_SUBSEC_TIME_ORIGINAL, "123");
            exif.saveAttributes();
            Files.write(fixture, new byte[]{1, 2, 3, 4}, java.nio.file.StandardOpenOption.APPEND);
            jpeg = Files.readAllBytes(fixture);
        } finally { Files.deleteIfExists(fixture); }
        StringBuilder hash = new StringBuilder();
        for (byte b : MessageDigest.getInstance("SHA-256").digest(jpeg)) hash.append(String.format("%02x", b & 255));
        String name = "pme-original-backup-" + UUID.randomUUID() + ".jpg", id = UUID.randomUUID().toString().replace("-", "");
        ContentValues values = new ContentValues(); values.put(MediaStore.Images.Media.DISPLAY_NAME, name); values.put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg");
        values.put(MediaStore.Images.Media.RELATIVE_PATH, selectedFolder ? "Pictures/PME-Original-Access" : "Pictures/PME-Original-Backup-Test"); values.put(MediaStore.Images.Media.IS_PENDING, 1);
        Uri media = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values);
        assertNotNull(media); Path root = Files.createTempDirectory(context.getCacheDir().toPath(), "pme-original-test-");
        try {
            try (OutputStream out = resolver.openOutputStream(media, "w")) { if (out == null) throw new FileNotFoundException(); out.write(jpeg); }
            ContentValues ready = new ContentValues(); ready.put(MediaStore.Images.Media.IS_PENDING, 0); assertEquals(1, resolver.update(media, ready, null, null));
            Uri document = media;
            if (selectedFolder) {
                Uri direct = MediaStore.getDocumentUri(context, media); assertNotNull(direct);
                Uri tree = Uri.parse("content://com.android.externalstorage.documents/tree/primary%3APictures%2FPME-Original-Access");
                document = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getDocumentId(direct));
            }
            MediaStoreOriginalSource original = new MediaStoreOriginalSource(context, document);
            assertEquals(name, original.name());
            OriginalBackupPreparer.Hints hints = original.hints(); assertNotNull(hints); assertEquals(jpeg.length, hints.size);
            BackupPlanStore.Plan plan = new BackupPlanStore.Plan(id, document.toString(), name, hints.size, hints.modified, hash.toString());
            BackupPreparation preparation = new BackupPreparation(new BackupPlanStore(root), new VerifiedBackupStore(root));
            BackupCheckpointStore checkpoints = new BackupCheckpointStore(root, preparation);
            new BackupWorkflow(new OriginalBackupPreparer(preparation), checkpoints).prepare(plan, original);
            assertEquals(BackupPreparation.Inspection.COPY_MATCHES, preparation.inspect(plan));
            assertEquals(BackupCheckpointStore.Inspection.MATCHING_CHECKPOINT, checkpoints.inspect(plan));
            assertArrayEquals(jpeg, Files.readAllBytes(root.resolve(id + ".data")));
            PrivateDraftWorkflow workflow = new PrivateDraftWorkflow(root.resolve("workflow"));
            CaptureTimePlan time = CaptureTimePlan.create("2026:02:24 00:00:05", "123", 10, "Asia/Singapore", true, null);
            PreparedDraftReview review = workflow.prepare(plan, original, time, null, "珊瑚", "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb", PrivateDraftWorkflow.requiredBytes(jpeg.length));
            assertEquals(StagedDescriptionVerifier.Status.MATCHES_DRAFT, review.status);
            assertEquals(review.stagedSha256, workflow.reopen(id, original).stagedSha256);
            try (OriginalBackupPreparer.Opened reread = original.openOriginal()) {
                assertEquals(hash.toString(), OriginalStreamDigest.read(reread.stream(), jpeg.length));
            }
            if ("true".equals(InstrumentationRegistry.getArguments().getString("pmeProviderWriteTest"))) {
                Path workflowRoot = root.resolve("workflow");
                BackupPlanStore plans = new BackupPlanStore(workflowRoot.resolve("plans"));
                VerifiedBackupStore backupStore = new VerifiedBackupStore(workflowRoot.resolve("backups"));
                BackupPreparation prep = new BackupPreparation(plans, backupStore);
                BackupCheckpointStore workflowCheckpoints = new BackupCheckpointStore(workflowRoot.resolve("checkpoints"), prep);
                DraftReviewStore reviews = new DraftReviewStore(workflowRoot.resolve("reviews"), workflowRoot.resolve("stages"), plans, workflowCheckpoints);
                EditJournalStore journals = new EditJournalStore(workflowRoot.resolve("journals"));
                DocumentPhotoSource writable = new DocumentPhotoSource(context, document);
                SafePhotoWriter writer = new SafePhotoWriter(workflowRoot.resolve("stages"), reviews, journals);
                assertEquals(SafePhotoWriter.Result.COMMITTED, writer.apply(id, writable, SafePhotoWriter.confirmationToken(review)));
                try (OriginalBackupPreparer.Opened after = writable.openOriginal()) {
                    assertEquals(review.stagedSize, after.size());
                    assertEquals(review.stagedSha256, OriginalStreamDigest.read(after.stream(), after.size()));
                }
                if ("true".equals(InstrumentationRegistry.getArguments().getString("pmeGalleryTest"))) {
                    java.util.concurrent.atomic.AtomicReference<String> reason = new java.util.concurrent.atomic.AtomicReference<>();
                    try (EditJournalStore.OperationGuard operation = journals.acquireOperation();
                         EditJournalStore.Guard photo = journals.acquire(id)) {
                        assertEquals(GalleryRefresher.Result.UNAVAILABLE,
                            GalleryRefresher.refresh(workflowRoot, operation, photo, context, plan, "0".repeat(64), review.stagedSize));
                        GalleryRefresher.Result refreshed = GalleryRefresher.refresh(workflowRoot, operation, photo,
                            context, plan, review.stagedSha256, review.stagedSize, reason::set);
                        assertEquals("Gallery refresh: " + reason.get(), GalleryRefresher.Result.SCANNED, refreshed);
                    }
                    try (android.database.Cursor indexed = resolver.query(media, new String[]{MediaStore.Images.Media.DATE_TAKEN}, null, null, null)) {
                        assertNotNull(indexed); assertTrue(indexed.moveToFirst()); assertFalse(indexed.isNull(0));
                        assertEquals("Gallery capture time should match the edited photo", time.epochMillis, indexed.getLong(0));
                    }
                }
                PhotoWriteRecovery recovery = new PhotoWriteRecovery(reviews, journals, backupStore);
                PhotoWriteRecovery.Observation observed = recovery.inspect(id, writable);
                recovery.restore(id, writable, observed);
                try (OriginalBackupPreparer.Opened restored = writable.openOriginal()) {
                    assertEquals(jpeg.length, restored.size());
                    assertEquals(hash.toString(), OriginalStreamDigest.read(restored.stream(), restored.size()));
                }
                if ("true".equals(InstrumentationRegistry.getArguments().getString("pmeGalleryTest"))) {
                    try (EditJournalStore.OperationGuard operation = journals.acquireOperation();
                         EditJournalStore.Guard photo = journals.acquire(id)) {
                        assertEquals(GalleryRefresher.Result.SCANNED,
                            GalleryRefresher.refresh(workflowRoot, operation, photo, context, plan, hash.toString(), jpeg.length));
                    }
                }
            }
            if ("true".equals(InstrumentationRegistry.getArguments().getString("pmeBridgeTest"))) {
                // A preceding write/restore can change the provider's modification hint even when bytes are restored.
                OriginalBackupPreparer.Hints currentHints = original.hints();
                assertNotNull(currentHints);
                assertEquals(jpeg.length, currentHints.size);
                exerciseBridge(document, name, currentHints, hash.toString());
            }
        } finally {
            resolver.delete(media, null, null);
            try (java.util.stream.Stream<Path> paths = Files.walk(root)) {
                for (Path path : (Iterable<Path>) paths.sorted(java.util.Comparator.reverseOrder())::iterator) Files.delete(path);
            }
        }
    }
    private void exerciseBridge(Uri uri, String name, OriginalBackupPreparer.Hints hints, String hash) throws Exception {
        try (ActivityScenario<MainActivity> scenario = ActivityScenario.launch(MainActivity.class)) {
            java.util.concurrent.atomic.AtomicReference<PhotoBrowserPlugin> plugin = new java.util.concurrent.atomic.AtomicReference<>();
            scenario.onActivity(activity -> plugin.set((PhotoBrowserPlugin) activity.getBridge().getPlugin("PhotoBrowser").getInstance()));
            assertNotNull(plugin.get());
            JSObject request = new JSObject();
            request.put("uri", uri.toString()); request.put("name", name); request.put("size", hints.size); request.put("modified", hints.modified);
            request.put("sha256", hash); request.put("original", "2026:02:24 00:00:05"); request.put("subseconds", "123");
            request.put("cameraErrorSeconds", 10); request.put("zone", "Asia/Singapore"); request.put("zoneConfirmed", true);
            request.put("selectedOffsetMinutes", 480); request.put("expectedCorrected", "2026:02:23 23:59:55");
            request.put("descriptionAction", "replace"); request.put("description", "珊瑚");
            request.put("gpsAction", "keep");
            Call prepare = new Call("prepareDraftReview", request);
            plugin.get().prepareDraftReview(prepare);
            JSObject response = prepare.await();
            String reviewId = response.getString("reviewId");
            assertEquals("MATCHES_DRAFT", response.getString("status"));
            assertEquals("2026:02:23 23:59:55", response.getString("corrected"));
            boolean testRecovery = "true".equals(InstrumentationRegistry.getArguments().getString("pmeBridgeRecovery"));
            boolean testBatch = "true".equals(InstrumentationRegistry.getArguments().getString("pmeBridgeApply"));
            try {
                Call list = new Call("listDraftReviews", new JSObject()); plugin.get().listDraftReviews(list);
                org.json.JSONArray entries = list.await().getJSONArray("items");
                boolean found = false;
                for (int i = 0; i < entries.length(); i++) if (reviewId.equals(entries.getJSONObject(i).getString("reviewId"))) {
                    org.json.JSONObject item = entries.getJSONObject(i);
                    assertTrue(item.getBoolean("hasBackupFile")); assertEquals(hints.size, item.getLong("backupBytes"));
                    assertTrue(item.getLong("bytes") >= item.getLong("backupBytes")); found = true;
                }
                assertTrue(found);
                JSObject reopenData = new JSObject(); reopenData.put("reviewId", reviewId); reopenData.put("uri", uri.toString());
                Call reopen = new Call("reopenDraftReview", reopenData); plugin.get().reopenDraftReview(reopen);
                assertEquals(reviewId, reopen.await().getString("reviewId"));
                if (testRecovery || testBatch) {
                    exerciseRecoveryBridge(plugin.get(), uri, reviewId, hash, testBatch);
                }
            } finally {
                if (!testRecovery && !testBatch) {
                    JSObject discardData = new JSObject(); discardData.put("reviewId", reviewId); discardData.put("uri", uri.toString());
                    Call discard = new Call("discardDraftReview", discardData); plugin.get().discardDraftReview(discard); discard.await();
                }
            }
        }
    }
    private void exerciseRecoveryBridge(PhotoBrowserPlugin plugin, Uri uri, String id, String originalHash, boolean testBatch) throws Exception {
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        Path root = context.getFilesDir().toPath().resolve("private-draft-reviews");
        BackupPlanStore plans = new BackupPlanStore(root.resolve("plans"));
        VerifiedBackupStore backups = new VerifiedBackupStore(root.resolve("backups"));
        BackupCheckpointStore checkpoints = new BackupCheckpointStore(root.resolve("checkpoints"), new BackupPreparation(plans, backups));
        DraftReviewStore reviews = new DraftReviewStore(root.resolve("reviews"), root.resolve("stages"), plans, checkpoints);
        EditJournalStore journals = new EditJournalStore(root.resolve("journals"));
        PhotoWriteRecovery recovery = new PhotoWriteRecovery(reviews, journals, backups);
        DocumentPhotoSource source = new DocumentPhotoSource(context, uri);
        boolean cleanupChecked = false;
        try {
            PreparedDraftReview review = reviews.read(id);
            if (testBatch) {
                com.getcapacitor.JSArray ids = new com.getcapacitor.JSArray(); ids.put(id);
                JSObject selection = new JSObject(); selection.put("reviewIds", ids);
                Call preview = new Call("prepareBatchReview", selection); plugin.prepareBatchReview(preview);
                JSObject batch = preview.await(); String batchId = batch.getString("batchId"), token = batch.getString("reviewToken");
                assertEquals(1, batch.getJSONArray("items").length());
                JSObject apply = new JSObject(); apply.put("batchId", batchId); apply.put("reviewToken", token); apply.put("confirmed", false);
                Call unconfirmed = new Call("applyBatchReview", apply); plugin.applyBatchReview(unconfirmed); unconfirmed.awaitError();
                apply.put("confirmed", true); apply.put("reviewToken", "0".repeat(64));
                reserveSourceMutation(plugin, apply);
                Call changed = new Call("applyBatchReview", apply); plugin.applyBatchReview(changed); changed.awaitError();
                assertFalse(journals.hasEvidence(id));
                try (OriginalBackupPreparer.Opened current = source.openOriginal()) { assertEquals(originalHash, OriginalStreamDigest.read(current.stream(), current.size())); }
                apply.put("reviewToken", token);
                reserveSourceMutation(plugin, apply);
                Call execute = new Call("applyBatchReview", apply); plugin.applyBatchReview(execute);
                JSObject executed = execute.await(); assertFalse(executed.getBoolean("cancelled"));
                assertEquals("COMMITTED", executed.getJSONArray("items").getJSONObject(0).getString("status"));
                assertEquals("SCANNED", executed.getJSONArray("items").getJSONObject(0).getString("gallery"));
                String coded;
                try (java.io.InputStream original = backups.openData(id)) { coded = JpegFingerprint.hash(original).split(" ", 2)[0]; }
                Call countHistory = new Call("queryCommittedHistory", new JSObject()); plugin.queryCommittedHistory(countHistory);
                assertTrue(countHistory.await().getInt("count") >= 1);
                JSObject lookup = new JSObject(); lookup.put("sha256", coded);
                Call history = new Call("queryCommittedHistory", lookup); plugin.queryCommittedHistory(history);
                org.json.JSONArray candidates = history.await().getJSONArray("items"); boolean found = false;
                for (int i = 0; i < candidates.length(); i++) {
                    org.json.JSONObject candidate = candidates.getJSONObject(i);
                    if (id.equals(candidate.getString("id"))) {
                        assertEquals("2026:02:24 00:00:05", candidate.getString("originalCaptureTime"));
                        assertEquals(source.name(), candidate.getString("originalFileName")); found = true;
                    }
                }
                assertTrue("Verified commit should be available as a history hint", found);
                Path historyFile = root.resolve("committed-history").resolve(id + ".history"); byte[] savedHistory = Files.readAllBytes(historyFile), damagedHistory = savedHistory.clone();
                damagedHistory[damagedHistory.length - 1] ^= 1; Files.write(historyFile, damagedHistory);
                Call corrupt = new Call("queryCommittedHistory", lookup); plugin.queryCommittedHistory(corrupt); corrupt.awaitError();
                Files.write(historyFile, savedHistory);
                Uri media = "media".equals(uri.getAuthority()) ? uri : MediaStore.getMediaUri(context, uri);
                try (android.database.Cursor indexed = context.getContentResolver().query(media, new String[]{MediaStore.Images.Media.DATE_TAKEN}, null, null, null)) {
                    assertNotNull(indexed); assertTrue(indexed.moveToFirst()); assertFalse(indexed.isNull(0));
                    assertEquals(java.time.Instant.parse("2026-02-23T15:59:55.123Z").toEpochMilli(), indexed.getLong(0));
                }
                reserveSourceMutation(plugin, apply);
                Call retry = new Call("applyBatchReview", apply); plugin.applyBatchReview(retry);
                assertEquals("ALREADY_COMMITTED", retry.await().getJSONArray("items").getJSONObject(0).getString("status"));
                apply.put("reviewToken", "0".repeat(64));
                reserveSourceMutation(plugin, apply);
                Call stale = new Call("applyBatchReview", apply); plugin.applyBatchReview(stale); stale.awaitError();
                // These records belong only to this unique synthetic batch; the photo journal remains until restoration.
                Files.deleteIfExists(root.resolve("outcomes").resolve(batchId + "." + id + ".outcome"));
                Files.deleteIfExists(root.resolve("batches").resolve(batchId + ".confirmed"));
                Files.deleteIfExists(root.resolve("batches").resolve(batchId + ".batch"));
                Files.deleteIfExists(root.resolve("batches").resolve(batchId + ".lock"));
            } else {
                assertEquals(SafePhotoWriter.Result.COMMITTED, new SafePhotoWriter(root.resolve("stages"), reviews, journals).apply(id, source, SafePhotoWriter.confirmationToken(review)));
            }
            JSObject request = new JSObject(); request.put("reviewId", id); request.put("uri", uri.toString());
            Call inspect = new Call("inspectWriteRecovery", request); plugin.inspectWriteRecovery(inspect);
            JSObject observed = inspect.await(); assertEquals("COMMITTED", observed.getString("state"));
            if (testBatch) {
                JSObject gallery = new JSObject(); gallery.put("reviewId", id); gallery.put("uri", uri.toString()); gallery.put("state", "RESTORED");
                Call staleGallery = new Call("refreshWriteGallery", gallery); plugin.refreshWriteGallery(staleGallery); staleGallery.awaitError();
                gallery.put("state", "COMMITTED"); gallery.put("uri", "content://example/other");
                Call wrongPhoto = new Call("refreshWriteGallery", gallery); plugin.refreshWriteGallery(wrongPhoto); wrongPhoto.awaitError();
                gallery.put("uri", uri.toString());
                Call retryGallery = new Call("refreshWriteGallery", gallery); plugin.refreshWriteGallery(retryGallery);
                assertEquals("SCANNED", retryGallery.await().getString("gallery"));
            }
            JSObject finish = new JSObject(); finish.put("reviewId", id); finish.put("uri", uri.toString()); finish.put("action", "restore");
            finish.put("confirmed", true); finish.put("state", observed.getString("state")); finish.put("size", observed.getLong("size")); finish.put("sha256", "a".repeat(64));
            reserveSourceMutation(plugin, finish);
            Call stale = new Call("finishWriteRecovery", finish); plugin.finishWriteRecovery(stale); stale.awaitError();
            finish.put("sha256", observed.getString("sha256"));
            reserveSourceMutation(plugin, finish);
            Call restore = new Call("finishWriteRecovery", finish); plugin.finishWriteRecovery(restore);
            JSObject restoreResult = restore.await(); if (testBatch) assertEquals("SCANNED", restoreResult.getString("gallery"));
            Call restoredCheck = new Call("inspectWriteRecovery", request); plugin.inspectWriteRecovery(restoredCheck);
            JSObject restored = restoredCheck.await(); assertEquals("RESTORED", restored.getString("state"));
            if (testBatch) {
                JSObject gallery = new JSObject(); gallery.put("reviewId", id); gallery.put("uri", uri.toString()); gallery.put("state", "RESTORED");
                Call retryGallery = new Call("refreshWriteGallery", gallery); plugin.refreshWriteGallery(retryGallery);
                assertEquals("SCANNED", retryGallery.await().getString("gallery"));
            }
            JSObject cleanup = new JSObject(); cleanup.put("reviewId", id); cleanup.put("uri", uri.toString()); cleanup.put("action", "cleanup");
            cleanup.put("confirmed", false); cleanup.put("state", restored.getString("state")); cleanup.put("size", restored.getLong("size")); cleanup.put("sha256", restored.getString("sha256"));
            Call unconfirmed = new Call("finishWriteRecovery", cleanup); plugin.finishWriteRecovery(unconfirmed); unconfirmed.awaitError();
            assertTrue(backups.hasData(id));
            cleanup.put("confirmed", true); cleanup.put("sha256", "a".repeat(64));
            Call changed = new Call("finishWriteRecovery", cleanup); plugin.finishWriteRecovery(changed); changed.awaitError();
            assertTrue(backups.hasData(id));
            cleanup.put("sha256", restored.getString("sha256"));
            Call remove = new Call("finishWriteRecovery", cleanup); plugin.finishWriteRecovery(remove); remove.await();
            assertEquals(EditJournalStore.State.CLEANED, recovery.inspect(id, source).state);
            assertFalse(backups.hasData(id));
            cleanupChecked = true;
        } finally {
            PhotoWriteRecovery.Observation state = recovery.inspect(id, source);
            if (state.state != EditJournalStore.State.RESTORED && state.state != EditJournalStore.State.CLEANED) recovery.restore(id, source, state);
            try (OriginalBackupPreparer.Opened current = source.openOriginal()) {
                assertEquals(originalHash, OriginalStreamDigest.read(current.stream(), current.size()));
            }
            try (EditJournalStore.OperationGuard operation = journals.acquireOperation()) {
                if (cleanupChecked) {
                    try (EditJournalStore.Guard guard = journals.acquire(id)) {
                        PrivateDraftInventory.discard(root, id, operation, guard);
                    }
                }
                Files.deleteIfExists(root.resolve("committed-history").resolve(id + ".history"));
                try (java.nio.file.DirectoryStream<Path> files = Files.newDirectoryStream(root.resolve("journals"), id + ".*")) {
                    for (Path file : files) Files.delete(file);
                }
            }
        }
    }
}
