package cc.fishese.photometadataeditor;

import android.app.Activity;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.net.Uri;
import android.os.Build;
import android.provider.MediaStore;
import androidx.exifinterface.media.ExifInterface;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import com.getcapacitor.JSObject;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.junit.Test;
import org.junit.runner.RunWith;
import static org.junit.Assert.*;
import static org.junit.Assume.assumeTrue;

/** Explicitly opt-in, app-owned synthetic MediaStore fixtures. Never targets user-selected media. */
@RunWith(AndroidJUnit4.class)
public class ConfirmedBatchServiceInstrumentedTest {
    private final android.app.Instrumentation instrumentation = InstrumentationRegistry.getInstrumentation();
    private final Context context = instrumentation.getTargetContext();
    private String id() { return UUID.randomUUID().toString().replace("-", ""); }
    private void optIn() {
        assumeTrue(Build.VERSION.SDK_INT >= 29 && BuildConfig.WRITE_ACCEPTANCE);
        assumeTrue("true".equals(InstrumentationRegistry.getArguments().getString("pmeServiceSynthetic")));
        assertFalse(ConfirmedBatchService.snapshot().optBoolean("running"));
    }
    private Activity resumedActivity() throws Exception { return resumedActivity(null); }
    private Activity resumedActivity(Activity excluded) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
        while (System.nanoTime() < deadline) {
            Activity[] result = { null };
            instrumentation.runOnMainSync(() -> {
                for (Activity activity : androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry.getInstance()
                        .getActivitiesInStage(androidx.test.runner.lifecycle.Stage.RESUMED))
                    if (activity instanceof MainActivity && activity != excluded) result[0] = activity;
            });
            if (result[0] != null) return result[0];
            Thread.sleep(20);
        }
        throw new AssertionError("MainActivity did not resume");
    }
    private Activity launch() throws Exception {
        // singleTask reuses the existing activity after backgrounding; do not await a new instance.
        instrumentation.runOnMainSync(() -> context.startActivity(new Intent(context, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)));
        return resumedActivity();
    }
    private final class Fixture implements AutoCloseable {
        final List<Uri> photos = new ArrayList<>();
        final List<PreparedDraftReview> reviews = new ArrayList<>();
        final Path root = context.getFilesDir().toPath().resolve("private-draft-reviews");
        final AndroidBatchWorkflow workflow;
        final AndroidBatchWorkflow.Preview preview;
        Fixture(int count) throws Exception { this(count, 768); }
        Fixture(int count, int dimension) throws Exception {
            workflow = new AndroidBatchWorkflow(context, root);
            List<String> ids = new ArrayList<>();
            Path temporary = Files.createTempFile(context.getCacheDir().toPath(), "pme-service-synthetic-", ".jpg");
            try {
                Bitmap bitmap = Bitmap.createBitmap(dimension, dimension, Bitmap.Config.ARGB_8888);
                int[] pixels = new int[dimension * dimension]; java.util.Random noise = new java.util.Random(7107);
                for (int i = 0; i < pixels.length; i++) pixels[i] = 0xff000000 | noise.nextInt(0x1000000);
                bitmap.setPixels(pixels, 0, dimension, 0, 0, dimension, dimension);
                try (OutputStream out = Files.newOutputStream(temporary)) { assertTrue(bitmap.compress(Bitmap.CompressFormat.JPEG, 95, out)); }
                bitmap.recycle();
                ExifInterface exif = new ExifInterface(temporary.toString());
                exif.setAttribute(ExifInterface.TAG_DATETIME_ORIGINAL, "2025:04:13 09:00:00"); exif.saveAttributes();
                byte[] original = Files.readAllBytes(temporary);
                for (int i = 0; i < count; i++) {
                    String photoId = id(); ids.add(photoId);
                    ContentValues values = new ContentValues();
                    values.put(MediaStore.Images.Media.DISPLAY_NAME, "pme-service-" + photoId + ".jpg");
                    values.put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg");
                    values.put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/PME-Service-Synthetic");
                    values.put(MediaStore.Images.Media.IS_PENDING, 1);
                    Uri uri = context.getContentResolver().insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values);
                    assertNotNull(uri); photos.add(uri);
                    try (OutputStream out = context.getContentResolver().openOutputStream(uri, "w")) { assertNotNull(out); out.write(original); }
                    ContentValues ready = new ContentValues(); ready.put(MediaStore.Images.Media.IS_PENDING, 0);
                    assertEquals(1, context.getContentResolver().update(uri, ready, null, null));
                    DocumentPhotoSource source = new DocumentPhotoSource(context, uri);
                    OriginalBackupPreparer.Hints hints = source.hints(); assertNotNull(hints);
                    String hash; try (OriginalBackupPreparer.Opened opened = source.openOriginal()) { hash = OriginalStreamDigest.read(opened.stream(), opened.size()); }
                    BackupPlanStore.Plan plan = new BackupPlanStore.Plan(photoId, uri.toString(), source.name(), hints.size, hints.modified, hash);
                    reviews.add(new PrivateDraftWorkflow(root).prepare(plan, source,
                        CaptureTimePlan.create("2025:04:13 09:00:00", null, 10, "Asia/Singapore", true, null),
                        null, "Synthetic service test", id(), PrivateDraftWorkflow.requiredBytes(hints.size)));
                }
                preview = workflow.prepare(id(), ids);
            } finally { Files.deleteIfExists(temporary); }
        }
        Fixture(org.json.JSONObject marker) throws Exception {
            workflow = new AndroidBatchWorkflow(context, root);
            BackupPlanStore plans = new BackupPlanStore(root.resolve("plans"));
            VerifiedBackupStore backups = new VerifiedBackupStore(root.resolve("backups"));
            BackupCheckpointStore checkpoints = new BackupCheckpointStore(root.resolve("checkpoints"), new BackupPreparation(plans, backups));
            DraftReviewStore store = new DraftReviewStore(root.resolve("reviews"), root.resolve("stages"), plans, checkpoints);
            EditJournalStore journals = new EditJournalStore(root.resolve("journals"));
            ConfirmedBatchPlanStore batches = new ConfirmedBatchPlanStore(root.resolve("batches"), store, journals);
            ConfirmedBatchPlanStore.Plan plan = batches.readConfirmed(marker.getString("batchId"));
            org.json.JSONArray ids = marker.getJSONArray("reviewIds"); assertEquals(plan.entries.size(), ids.length());
            for (int i = 0; i < ids.length(); i++) {
                assertEquals(plan.entries.get(i).reviewId, ids.getString(i));
                PreparedDraftReview review = store.readForRecovery(ids.getString(i));
                assertEquals("pme-service-" + review.source.id + ".jpg", review.source.sourceName);
                assertEquals(plan.entries.get(i).reviewToken, SafePhotoWriter.confirmationToken(review));
                reviews.add(review); photos.add(Uri.parse(review.source.sourceUri));
            }
            preview = new AndroidBatchWorkflow.Preview(plan, reviews);
        }
        /** Test-only cleanup of a killed first PREPARED append; no production recovery policy changes. */
        void removeUnpublishedSyntheticPartialIfOriginalsMatch() throws Exception {
            EditJournalStore journals = new EditJournalStore(root.resolve("journals"));
            VerifiedBackupStore backups = new VerifiedBackupStore(root.resolve("backups"));
            try (EditJournalStore.OperationGuard operation = journals.acquireOperation()) {
                List<EditJournalStore.Guard> guards = new ArrayList<>();
                try {
                    for (PreparedDraftReview review : reviews) guards.add(journals.acquire(review.source.id));
                    List<Path> partials = new ArrayList<>(); boolean published = false;
                    for (int i = 0; i < reviews.size(); i++) {
                        PreparedDraftReview review = reviews.get(i);
                        boolean hasPublished = journals.read(guards.get(i), review).last() != null;
                        published |= hasPublished;
                        if (journals.hasPartial(review.source.id) && !hasPublished) {
                            assertEquals("pme-service-" + review.source.id + ".jpg", review.source.sourceName);
                            try (java.nio.file.DirectoryStream<Path> files = Files.newDirectoryStream(root.resolve("journals"), review.source.id + ".*.partial")) {
                                for (Path file : files) {
                                    assertTrue("Only a synthetic first-append partial may be removed", file.getFileName().toString()
                                        .matches(review.source.id + "\\.00\\.[a-f0-9]{32}\\.partial"));
                                    assertTrue("Do not follow non-regular partials", Files.isRegularFile(file, java.nio.file.LinkOption.NOFOLLOW_LINKS));
                                    partials.add(file);
                                }
                            }
                        }
                    }
                    if (partials.isEmpty()) return;
                    assertFalse("Mixed published and unpublished evidence requires separate review", published);
                    // Check every fixture source and its independently reopened verified backup before any deletion.
                    for (int i = 0; i < reviews.size(); i++) {
                        PreparedDraftReview review = reviews.get(i);
                        assertEquals("pme-service-" + review.source.id + ".jpg", review.source.sourceName);
                        assertTrue("Keep the verified backup on any mismatch", review.matchesBackup());
                        String backupHash;
                        try (java.io.InputStream original = backups.openData(review.source.id)) {
                            backupHash = OriginalStreamDigest.read(original, review.source.size);
                        }
                        assertEquals(review.source.sha256, backupHash);
                        DocumentPhotoSource source = new DocumentPhotoSource(context, photos.get(i));
                        assertEquals(review.source.sourceUri, source.uri()); assertEquals(review.source.sourceName, source.name());
                        try (OriginalBackupPreparer.Opened current = source.openOriginal()) {
                            assertEquals(review.source.size, current.size());
                            assertEquals("Source must exactly match its verified original backup", backupHash,
                                OriginalStreamDigest.read(current.stream(), current.size()));
                        }
                    }
                    for (Path partial : partials) Files.delete(partial);
                } finally {
                    for (int i = guards.size() - 1; i >= 0; i--) guards.get(i).close();
                }
            }
        }
        void verifyOutputs(List<String> committed) throws Exception {
            for (int i = 0; i < reviews.size(); i++) {
                PreparedDraftReview review = reviews.get(i);
                try (OriginalBackupPreparer.Opened opened = new DocumentPhotoSource(context, photos.get(i)).openOriginal()) {
                    assertEquals(committed.contains(review.source.id) ? review.stagedSha256 : review.source.sha256,
                        OriginalStreamDigest.read(opened.stream(), opened.size()));
                }
            }
        }
        @Override public void close() throws Exception {
            assertFalse("Do not remove fixtures during execution", ConfirmedBatchService.snapshot().optBoolean("running"));
            BackupPlanStore plans = new BackupPlanStore(root.resolve("plans")); VerifiedBackupStore backups = new VerifiedBackupStore(root.resolve("backups"));
            BackupCheckpointStore checkpoints = new BackupCheckpointStore(root.resolve("checkpoints"), new BackupPreparation(plans, backups));
            DraftReviewStore store = new DraftReviewStore(root.resolve("reviews"), root.resolve("stages"), plans, checkpoints);
            EditJournalStore journals = new EditJournalStore(root.resolve("journals"));
            PhotoWriteRecovery recovery = new PhotoWriteRecovery(store, journals, backups);
            for (int i = 0; i < reviews.size(); i++) {
                PreparedDraftReview review = reviews.get(i); DocumentPhotoSource source = new DocumentPhotoSource(context, photos.get(i));
                if (journals.hasEvidence(review.source.id)) {
                    PhotoWriteRecovery.Observation observed = recovery.inspect(review.source.id, source);
                    if (observed.state == EditJournalStore.State.PREPARED) recovery.abortPrepared(review.source.id, source, observed);
                    else if (observed.state != EditJournalStore.State.RESTORED && observed.state != EditJournalStore.State.ABORTED) recovery.restore(review.source.id, source, observed);
                }
                try (OriginalBackupPreparer.Opened opened = source.openOriginal()) { assertEquals(review.source.sha256, OriginalStreamDigest.read(opened.stream(), opened.size())); }
            }
            // Remove only records named by this test's random IDs, after exact original restoration.
            List<String> owned = new ArrayList<>(); owned.add(preview.plan.id);
            for (PreparedDraftReview review : reviews) owned.add(review.source.id);
            try (java.util.stream.Stream<Path> files = Files.walk(root)) {
                for (Path file : (Iterable<Path>) files.filter(Files::isRegularFile)::iterator)
                    for (String prefix : owned) if (file.getFileName().toString().startsWith(prefix + ".")) { Files.delete(file); break; }
            }
            for (Uri photo : photos) context.getContentResolver().delete(photo, null, null);
        }
    }
    private CompletableFuture<JSObject> start(Activity activity, Fixture fixture, boolean background) {
        @SuppressWarnings("unchecked") CompletableFuture<JSObject>[] result = new CompletableFuture[1];
        instrumentation.runOnMainSync(() -> {
            result[0] = ConfirmedBatchService.startConfirmed(activity, fixture.preview.plan.id, fixture.preview.plan.token);
            if (background) assertTrue(activity.moveTaskToBack(true));
        });
        return result[0];
    }
    private List<String> committed(JSObject result) throws Exception {
        List<String> ids = new ArrayList<>(); org.json.JSONArray items = result.getJSONArray("items");
        for (int i = 0; i < items.length(); i++) {
            assertEquals("COMMITTED", items.getJSONObject(i).getString("status"));
            ids.add(items.getJSONObject(i).getString("reviewId"));
        }
        return ids;
    }
    @Test public void preflightStopReturnsAndExportsReasonWithoutWritingEitherPhoto() throws Exception {
        optIn();
        try (Fixture fixture = new Fixture(2, 32)) {
            DocumentPhotoSource second = new DocumentPhotoSource(context, fixture.photos.get(1));
            byte[] original;
            try (OriginalBackupPreparer.Opened opened = second.openOriginal()) { original = opened.stream().readAllBytes(); }
            byte[] changed = original.clone(); changed[changed.length - 1] ^= 1;
            try {
                try (MutablePhotoSource.UpdateSession update = second.openForUpdate(); OutputStream out = update.openTruncated()) {
                    out.write(changed); out.flush(); update.sync();
                }
                JSObject result = start(launch(), fixture, false).get(30, TimeUnit.SECONDS);
                assertFalse(result.getBoolean("cancelled"));
                assertEquals(0, result.getJSONArray("items").length());
                org.json.JSONObject stop = result.getJSONObject("preflightStop");
                assertEquals(fixture.reviews.get(1).source.id, stop.getString("reviewId"));
                assertEquals("SOURCE_UNVERIFIED", stop.getString("reason"));
                try (OriginalBackupPreparer.Opened first = new DocumentPhotoSource(context, fixture.photos.get(0)).openOriginal()) {
                    assertEquals(fixture.reviews.get(0).source.sha256, OriginalStreamDigest.read(first.stream(), first.size()));
                }
                try (MutablePhotoSource.UpdateSession update = second.openForUpdate(); java.io.InputStream current = update.openRead()) {
                    assertArrayEquals(changed, current.readAllBytes());
                }
                BatchHistory.Batch history = fixture.workflow.history().inspect(fixture.preview.plan.id);
                assertEquals(BatchAttemptStore.State.NEEDS_REVIEW, history.attempt.state);
                assertEquals(BatchAttemptStore.Phase.PREFLIGHT, history.attempt.phase);
                assertEquals(BatchStopReason.SOURCE_UNVERIFIED, history.attempt.reason);
                String report = BatchReport.create(history, "2026-11-28T00:00:00Z");
                org.json.JSONObject last = new org.json.JSONObject(report).getJSONObject("lastAttempt");
                assertEquals(stop.getString("reason"), last.getString("reason"));
                assertFalse(report.contains("Photo changed"));
            } finally {
                try (MutablePhotoSource.UpdateSession update = second.openForUpdate(); OutputStream out = update.openTruncated()) {
                    out.write(original); out.flush(); update.sync();
                }
            }
        }
    }
    @Test public void backgroundFinishesAndReentryDoesNotReapply() throws Exception {
        optIn();
        try (Fixture fixture = new Fixture(2)) {
            Activity activity = launch();
            JSObject result = start(activity, fixture, true).get(90, TimeUnit.SECONDS);
            assertFalse(result.getBoolean("cancelled"));
            List<String> edited = committed(result); assertEquals(2, edited.size()); fixture.verifyOutputs(edited);
            assertEquals(BatchAttemptStore.State.FINISHED, fixture.workflow.history().inspect(fixture.preview.plan.id).attempt.state);
            Activity reopened = launch(); instrumentation.runOnMainSync(reopened::recreate);
            assertNotSame("Explicit recreation replaces the activity", reopened, resumedActivity(reopened));
            assertFalse(ConfirmedBatchService.snapshot().optBoolean("running"));
            assertEquals(1, fixture.workflow.history().inspect(fixture.preview.plan.id).attempt.number);
            fixture.verifyOutputs(edited);
        }
    }
    @Test public void stopDuringPhotoFinishesItAndDoesNotStartNext() throws Exception {
        optIn();
        try (Fixture fixture = new Fixture(4)) {
            Activity activity = launch(); CompletableFuture<JSObject> result = start(activity, fixture, false);
            BatchAttemptStore attempts = new BatchOutcomeStore(fixture.root.resolve("outcomes")).attempts();
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(45); boolean processing = false;
            while (System.nanoTime() < deadline && !result.isDone()) {
                BatchAttemptStore.Attempt attempt = attempts.read(fixture.preview.plan);
                if (attempt != null && attempt.phase == BatchAttemptStore.Phase.PROCESSING) { processing = true; ConfirmedBatchService.requestStop(); break; }
                Thread.sleep(5);
            }
            assertTrue("Observe actual per-photo processing", processing);
            JSObject stopped = result.get(90, TimeUnit.SECONDS); assertTrue(stopped.getBoolean("cancelled"));
            List<String> edited = committed(stopped); assertTrue(edited.size() >= 1 && edited.size() < 4); fixture.verifyOutputs(edited);
            assertEquals(BatchAttemptStore.State.CANCELLED, fixture.workflow.history().inspect(fixture.preview.plan.id).attempt.state);
            assertFalse(ConfirmedBatchService.snapshot().optBoolean("running"));
        }
    }
    @Test public void invalidAndDuplicateStartsDoNotStopOrReplayActiveBatch() throws Exception {
        optIn();
        try (Fixture fixture = new Fixture(2)) {
            CompletableFuture<JSObject> result = start(launch(), fixture, false);
            String capability = ConfirmedBatchService.snapshot().getString("sessionId");
            instrumentation.runOnMainSync(() -> {
                context.startForegroundService(new Intent(context, ConfirmedBatchService.class).setAction("confirmed-start").putExtra("launch", "invalid-capability"));
                context.startForegroundService(new Intent(context, ConfirmedBatchService.class).setAction("confirmed-start").putExtra("launch", capability));
            });
            JSObject applied = result.get(90, TimeUnit.SECONDS); assertFalse(applied.getBoolean("cancelled"));
            List<String> edited = committed(applied); assertEquals(2, edited.size()); fixture.verifyOutputs(edited);
            instrumentation.runOnMainSync(() -> {
                context.startForegroundService(new Intent(context, ConfirmedBatchService.class).setAction("confirmed-start").putExtra("launch", capability));
                context.startForegroundService(new Intent(context, ConfirmedBatchService.class).setAction("confirmed-stop").putExtra("launch", capability));
            });
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
            while (System.nanoTime() < deadline) { assertFalse(ConfirmedBatchService.snapshot().optBoolean("running")); Thread.sleep(20); }
            assertEquals(1, fixture.workflow.history().inspect(fixture.preview.plan.id).attempt.number);
            fixture.verifyOutputs(edited);
        }
    }
    private void waitForPublishedWrite(Fixture fixture, CompletableFuture<JSObject> result) throws Exception {
        BatchAttemptStore attempts = new BatchOutcomeStore(fixture.root.resolve("outcomes")).attempts();
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
        while (System.nanoTime() < deadline && !result.isDone()) {
            BatchAttemptStore.Attempt attempt = attempts.read(fixture.preview.plan);
            if (attempt != null && attempt.phase == BatchAttemptStore.Phase.PROCESSING
                    && Files.isRegularFile(fixture.root.resolve("journals").resolve(attempt.reviewId + ".01.journal"))) return;
            Thread.sleep(2);
        }
        throw new AssertionError("Did not observe an active published WRITE_STARTED boundary; no timing coverage claimed");
    }
    private android.app.Notification editNotification() {
        for (android.service.notification.StatusBarNotification active : context.getSystemService(android.app.NotificationManager.class).getActiveNotifications()) {
            android.app.Notification notification = active.getNotification();
            if ((notification.flags & android.app.Notification.FLAG_FOREGROUND_SERVICE) != 0
                    && "Editing reviewed photos".contentEquals(notification.extras.getCharSequence(android.app.Notification.EXTRA_TITLE, "")))
                return notification;
        }
        return null;
    }
    private Path saveInteractionFixture(Fixture fixture, String test) throws Exception {
        Path marker = context.getCacheDir().toPath().resolve("pme-service-" + test + "-" + fixture.preview.plan.id + ".json");
        org.json.JSONObject saved = new org.json.JSONObject(); saved.put("batchId", fixture.preview.plan.id);
        org.json.JSONArray ids = new org.json.JSONArray();
        for (PreparedDraftReview review : fixture.reviews) ids.put(review.source.id);
        saved.put("reviewIds", ids);
        try (java.nio.channels.FileChannel out = java.nio.channels.FileChannel.open(marker, java.nio.file.StandardOpenOption.CREATE_NEW, java.nio.file.StandardOpenOption.WRITE)) {
            java.nio.ByteBuffer data = java.nio.ByteBuffer.wrap(saved.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8));
            while (data.hasRemaining()) out.write(data); out.force(true);
        }
        // Random synthetic identifiers only. On failure retain sources, backups and this recovery marker.
        System.out.println("Synthetic service fixture retained until success: " + marker.getFileName());
        return marker;
    }
    @Test public void notificationStopActionFinishesCurrentPhoto() throws Exception {
        optIn();
        assertTrue("Grant notifications before running this test; denial coverage is separate",
            androidx.core.app.NotificationManagerCompat.from(context).areNotificationsEnabled());
        Fixture fixture = new Fixture(6, 1536);
        Path marker = saveInteractionFixture(fixture, "notification-stop");
        CompletableFuture<JSObject> result = start(launch(), fixture, true);
        waitForPublishedWrite(fixture, result);
        android.app.Notification notification = editNotification();
        assertNotNull("The real foreground notification must be active", notification);
        assertTrue((notification.flags & android.app.Notification.FLAG_ONGOING_EVENT) != 0);
        assertEquals(fixture.reviews.size(), notification.extras.getInt(android.app.Notification.EXTRA_PROGRESS_MAX));
        String visible = notification.extras.getCharSequence(android.app.Notification.EXTRA_TITLE, "").toString()
            + notification.extras.getCharSequence(android.app.Notification.EXTRA_TEXT, "");
        for (PreparedDraftReview review : fixture.reviews) {
            assertFalse("Notification must not disclose source filenames", visible.contains(review.source.sourceName));
            assertFalse("Notification must not disclose source URIs", visible.contains(review.source.sourceUri));
        }
        android.app.PendingIntent stop = null;
        if (notification.actions != null) for (android.app.Notification.Action action : notification.actions)
            if ("Stop after current photo".contentEquals(action.title)) stop = action.actionIntent;
        assertNotNull("Use the actual notification Stop action", stop);
        assertFalse("Batch finished before notification action delivery; no stop coverage claimed", result.isDone());
        stop.send();
        JSObject stopped = result.get(120, TimeUnit.SECONDS); assertTrue(stopped.getBoolean("cancelled"));
        List<String> edited = committed(stopped);
        assertTrue("At least the active photo finishes; later photos remain untouched", edited.size() >= 1 && edited.size() < fixture.reviews.size());
        fixture.verifyOutputs(edited);
        BatchHistory.Batch saved = fixture.workflow.history().inspect(fixture.preview.plan.id);
        assertEquals(1, saved.attempt.number); assertEquals(BatchAttemptStore.State.CANCELLED, saved.attempt.state);
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (System.nanoTime() < deadline && editNotification() != null) Thread.sleep(20);
        assertNull("Finished service removes its ongoing notification", editNotification());
        assertFalse(ConfirmedBatchService.snapshot().optBoolean("running"));
        fixture.close(); Files.delete(marker);
    }
    /** Reads the replacement activity's real React DOM; no bridge replacement or browser reload. */
    private boolean webCondition(Activity activity, String expression) throws Exception {
        CompletableFuture<String> evaluated = new CompletableFuture<>();
        instrumentation.runOnMainSync(() -> {
            try {
                assertFalse("Replacement activity must remain alive", activity.isDestroyed());
                android.webkit.WebView web = ((MainActivity) activity).getBridge().getWebView();
                assertNotNull("Replacement activity must expose its actual app WebView", web);
                web.evaluateJavascript("Boolean(" + expression + ")", evaluated::complete);
            } catch (Throwable error) { evaluated.completeExceptionally(error); }
        });
        return "true".equals(evaluated.get(5, TimeUnit.SECONDS));
    }
    private void waitForWebCondition(Activity activity, String expression, String failure) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
        while (System.nanoTime() < deadline) {
            if (webCondition(activity, expression)) return;
            Thread.sleep(50);
        }
        throw new AssertionError(failure);
    }
    private void waitForActiveReactReentry(Activity activity, Fixture fixture,
            CompletableFuture<JSObject> result, String sessionId) throws Exception {
        String expression = "(() => { const buttons = [...document.querySelectorAll('button')];"
            + "return buttons.some(b => b.textContent.trim() === 'Stop after current photo' && !b.disabled)"
            + " && buttons.some(b => b.textContent.trim() === 'Check saved batches' && b.disabled)"
            + " && [...document.querySelectorAll('[role=status] p')].some(p => /^Finished [0-9]+ of "
            + fixture.reviews.size() + " photo\\(s\\)\\.$/.test(p.textContent.trim())); })()";
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
        while (System.nanoTime() < deadline) {
            assertFalse("Fixture finished before React displayed active progress; no active React coverage claimed", result.isDone());
            JSObject before = ConfirmedBatchService.snapshot();
            assertTrue("Service must be active while waiting for React reentry", before.optBoolean("running"));
            assertEquals(sessionId, before.getString("sessionId"));
            if (webCondition(activity, expression)) {
                JSObject after = ConfirmedBatchService.snapshot();
                assertFalse("Fixture finished during the DOM assertion; no active React coverage claimed", result.isDone());
                assertTrue("Service must still be active after React displays progress", after.optBoolean("running"));
                assertEquals("React reentry must retain the same execution", sessionId, after.getString("sessionId"));
                assertFalse("Reentry must not request Stop", after.optBoolean("stopping"));
                return;
            }
            Thread.sleep(50);
        }
        throw new AssertionError("Replacement React screen did not display active progress and Stop controls");
    }
    @Test public void activityRecreationDuringPublishedWriteKeepsSameSession() throws Exception {
        optIn();
        Fixture fixture = new Fixture(8, 1536);
        Path marker = saveInteractionFixture(fixture, "active-recreation");
        Activity original = launch(); CompletableFuture<JSObject> result = start(original, fixture, false);
        waitForPublishedWrite(fixture, result);
        String sessionId = ConfirmedBatchService.snapshot().getString("sessionId");
        boolean[] activeAtRecreation = { false };
        instrumentation.runOnMainSync(() -> {
            activeAtRecreation[0] = !result.isDone() && ConfirmedBatchService.snapshot().optBoolean("running");
            if (activeAtRecreation[0]) original.recreate();
        });
        assertTrue("Batch must still be editing when recreation begins; no timing coverage claimed", activeAtRecreation[0]);
        Activity replacement = resumedActivity(original);
        assertNotSame(original, replacement);
        JSObject resumed = ConfirmedBatchService.snapshot();
        assertTrue("Fixture finished before replacement resumed; no active reentry coverage claimed", resumed.optBoolean("running"));
        assertEquals("Recreation must retain the same service execution", sessionId, resumed.getString("sessionId"));
        assertFalse("Activity lifecycle must not request cooperative stop", resumed.optBoolean("stopping"));
        assertEquals(fixture.reviews.size(), resumed.getInt("total"));
        waitForActiveReactReentry(replacement, fixture, result, sessionId);
        JSObject applied = result.get(120, TimeUnit.SECONDS); assertFalse(applied.getBoolean("cancelled"));
        List<String> edited = committed(applied); assertEquals(fixture.reviews.size(), edited.size()); fixture.verifyOutputs(edited);
        BatchHistory.Batch saved = fixture.workflow.history().inspect(fixture.preview.plan.id);
        assertEquals("One confirmed attempt across activity replacement", 1, saved.attempt.number);
        assertEquals(BatchAttemptStore.State.FINISHED, saved.attempt.state);
        waitForWebCondition(replacement,
            "(() => { const buttons = [...document.querySelectorAll('button')]; return "
                + "!buttons.some(b => b.textContent.trim() === 'Stop after current photo')"
                + " && buttons.some(b => b.textContent.trim() === 'Check saved batches' && !b.disabled); })()",
            "Replacement React screen did not release batch controls after completion");
        waitForWebCondition(replacement,
            "(() => { const button = [...document.querySelectorAll('button')].find(b => b.textContent.trim() === 'Check saved batches');"
                + "if (!button || button.disabled) return false; button.click(); return true; })()",
            "Could not open actual saved-batch screen after completion");
        org.json.JSONArray expectedNames = new org.json.JSONArray();
        for (PreparedDraftReview review : fixture.reviews) expectedNames.put(review.source.sourceName);
        waitForWebCondition(replacement,
            "(() => { const section = document.querySelector('[aria-label=\"Saved batches\"]'); if (!section) return false;"
                + "const names = " + expectedNames.toString() + "; return [...section.querySelectorAll('details')].some(batch => "
                + "names.every(name => [...batch.querySelectorAll('li')].some(row => "
                + "row.querySelector('strong')?.textContent === name && [...row.querySelectorAll('span')].some(span => "
                + "span.textContent === 'Edited and checked')))); })()",
            "Replacement React screen did not show completed results for this exact synthetic batch");
        // Preserve the original success-only cleanup: failures retain the exact recovery marker and backups.
        fixture.close(); Files.delete(marker);
    }
    private Path processMarker() { return context.getCacheDir().toPath().resolve("pme-service-process-fixture.json"); }
    private String rawHash(DocumentPhotoSource source) throws Exception {
        java.security.MessageDigest digest = java.security.MessageDigest.getInstance("SHA-256");
        try (MutablePhotoSource.UpdateSession session = source.openForUpdate(); java.io.InputStream in = session.openRead()) {
            byte[] buffer = new byte[65536]; int count;
            while ((count = in.read(buffer)) != -1) if (count > 0) digest.update(buffer, 0, count);
        }
        StringBuilder value = new StringBuilder();
        for (byte part : digest.digest()) value.append(String.format(java.util.Locale.ROOT, "%02x", part & 255));
        return value.toString();
    }
    /** Phase 1 intentionally kills the target/instrumentation process; the host expects no normal test result. */
    @Test public void processDeathDuringPhotoPhase() throws Exception {
        optIn(); assumeTrue("kill".equals(InstrumentationRegistry.getArguments().getString("pmeServiceProcessPhase")));
        assertFalse("Preserve an earlier fixture for explicit recovery", Files.exists(processMarker()));
        Fixture fixture = new Fixture(4);
        org.json.JSONObject marker = new org.json.JSONObject(); marker.put("batchId", fixture.preview.plan.id);
        org.json.JSONArray ids = new org.json.JSONArray();
        for (PreparedDraftReview review : fixture.reviews) ids.put(review.source.id);
        marker.put("reviewIds", ids);
        // No finally cleanup: any failed assertion must preserve the unique sources and verified backups.
        try (java.nio.channels.FileChannel out = java.nio.channels.FileChannel.open(processMarker(), java.nio.file.StandardOpenOption.CREATE_NEW, java.nio.file.StandardOpenOption.WRITE)) {
            java.nio.ByteBuffer data = java.nio.ByteBuffer.wrap(marker.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8));
            while (data.hasRemaining()) out.write(data); out.force(true);
        }
        CompletableFuture<JSObject> result = start(launch(), fixture, true);
        marker.put("launchId", ConfirmedBatchService.snapshot().getString("sessionId"));
        try (java.nio.channels.FileChannel out = java.nio.channels.FileChannel.open(processMarker(), java.nio.file.StandardOpenOption.WRITE, java.nio.file.StandardOpenOption.TRUNCATE_EXISTING)) {
            java.nio.ByteBuffer data = java.nio.ByteBuffer.wrap(marker.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8));
            while (data.hasRemaining()) out.write(data); out.force(true);
        }
        BatchAttemptStore attempts = new BatchOutcomeStore(fixture.root.resolve("outcomes")).attempts();
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(45);
        while (System.nanoTime() < deadline && !result.isDone()) {
            BatchAttemptStore.Attempt attempt = attempts.read(fixture.preview.plan);
            if (attempt != null && attempt.phase == BatchAttemptStore.Phase.PROCESSING
                    && Files.isRegularFile(fixture.root.resolve("journals").resolve(attempt.reviewId + ".01.journal"))) {
                android.os.Process.killProcess(android.os.Process.myPid());
                throw new AssertionError("Process termination returned");
            }
            Thread.sleep(2);
        }
        throw new AssertionError("Did not observe processing with journal evidence; synthetic fixture retained");
    }
    /** Phase 2 runs in a fresh process. Verify no replay before restoring and removing successful fixtures. */
    @Test public void processRestartDoesNotReapplyPhase() throws Exception {
        optIn(); assumeTrue("verify".equals(InstrumentationRegistry.getArguments().getString("pmeServiceProcessPhase")));
        assertTrue("Phase-one marker is required", Files.isRegularFile(processMarker()));
        org.json.JSONObject marker = new org.json.JSONObject(new String(Files.readAllBytes(processMarker()), java.nio.charset.StandardCharsets.UTF_8));
        Fixture fixture = new Fixture(marker);
        BatchAttemptStore attempts = new BatchOutcomeStore(fixture.root.resolve("outcomes")).attempts();
        BatchAttemptStore.Attempt before = attempts.read(fixture.preview.plan);
        assertNotNull(before); assertEquals(1, before.number); assertEquals(BatchAttemptStore.State.STARTED, before.state);
        assertEquals(BatchAttemptStore.Phase.PROCESSING, before.phase); assertNotNull(before.reviewId);
        List<String> beforeHashes = new ArrayList<>();
        for (Uri photo : fixture.photos) beforeHashes.add(rawHash(new DocumentPhotoSource(context, photo)));
        launch();
        // Even redelivery of the exact old opaque launch capability cannot reconstruct an in-memory session.
        instrumentation.runOnMainSync(() -> context.startForegroundService(new Intent(context, ConfirmedBatchService.class)
            .setAction("confirmed-start").putExtra("launch", marker.optString("launchId"))));
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
        while (System.nanoTime() < deadline) { assertFalse(ConfirmedBatchService.snapshot().optBoolean("running")); Thread.sleep(20); }
        BatchAttemptStore.Attempt after = attempts.read(fixture.preview.plan);
        assertEquals(before.number, after.number); assertEquals(before.state, after.state);
        assertEquals(before.phase, after.phase); assertEquals(before.reviewId, after.reviewId);
        for (int i = 0; i < fixture.photos.size(); i++)
            assertEquals("Restart must not mutate interrupted photo bytes", beforeHashes.get(i), rawHash(new DocumentPhotoSource(context, fixture.photos.get(i))));
        BatchHistory.Batch saved = fixture.workflow.history().inspect(fixture.preview.plan.id);
        assertEquals(BatchAttemptStore.State.STARTED, saved.attempt.state);
        assertTrue(saved.items.stream().anyMatch(item -> item.state == BatchHistory.State.NEEDS_RECOVERY || item.state == BatchHistory.State.NEEDS_REVIEW
            || item.state == BatchHistory.State.COMMITTED_RESULT_MISSING || item.state == BatchHistory.State.COMMITTED));
        // Only verified success reaches cleanup. close restores every original exactly before removal.
        fixture.removeUnpublishedSyntheticPartialIfOriginalsMatch();
        fixture.close(); Files.delete(processMarker());
    }

}
