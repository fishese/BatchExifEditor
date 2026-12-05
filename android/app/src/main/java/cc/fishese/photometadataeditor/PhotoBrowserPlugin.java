package cc.fishese.photometadataeditor;

import android.app.Activity;
import android.content.Intent;
import android.database.Cursor;
import android.net.Uri;
import android.provider.DocumentsContract;
import android.graphics.Bitmap;
import android.os.Build;
import android.util.Base64;
import android.util.Size;
import androidx.activity.result.ActivityResult;
import androidx.exifinterface.media.ExifInterface;
import com.getcapacitor.JSArray;
import com.getcapacitor.JSObject;
import com.getcapacitor.Plugin;
import com.getcapacitor.PluginCall;
import com.getcapacitor.PluginMethod;
import com.getcapacitor.annotation.ActivityCallback;
import com.getcapacitor.annotation.CapacitorPlugin;
import com.getcapacitor.annotation.Permission;
import com.getcapacitor.annotation.PermissionCallback;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.HashMap;
import java.util.Map;
import org.json.JSONObject;

/** Nonrecursive SAF selection and private draft review; Apply is not exposed. */
@CapacitorPlugin(name = "PhotoBrowser", permissions = {
    @Permission(alias = "legacyPhotos", strings = { android.Manifest.permission.READ_EXTERNAL_STORAGE }),
    @Permission(alias = "photos", strings = { android.Manifest.permission.READ_MEDIA_IMAGES }),
    @Permission(alias = "selectedPhotos", strings = { android.Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED }),
    @Permission(alias = "photoLocation", strings = { android.Manifest.permission.ACCESS_MEDIA_LOCATION }),
    @Permission(alias = "editNotifications", strings = { android.Manifest.permission.POST_NOTIFICATIONS })
})
public final class PhotoBrowserPlugin extends Plugin {
    private static final SourceMutationGate SOURCE_MUTATIONS = new SourceMutationGate();
    private final java.util.concurrent.ExecutorService thumbnailPool = java.util.concurrent.Executors.newFixedThreadPool(2);
    @Override protected void handleOnDestroy() {
        thumbnailPool.shutdownNow();
        synchronized (hashLock) { if (hashThread != null) hashThread.interrupt(); }
        synchronized (originalLock) { if (originalThread != null) originalThread.interrupt(); }
        requestDraftStop();
    }
    @PluginMethod public void resolveWallTime(PluginCall call) {
        String wall = call.getString("wallTime"), zone = call.getString("zone");
        if (!Boolean.TRUE.equals(call.getBoolean("confirmed")) || wall == null || zone == null) { call.reject("A confirmed timezone and wall time are required"); return; }
        if (Build.VERSION.SDK_INT < 26) { call.reject("Timezone resolution requires Android 8 or later"); return; }
        try {
            List<TimeZoneResolver.Candidate> candidates = TimeZoneResolver.resolve(wall, zone);
            JSArray values = new JSArray();
            for (TimeZoneResolver.Candidate candidate : candidates) { JSObject item = new JSObject(); item.put("epochMillis", candidate.epochMillis); item.put("offsetMinutes", candidate.offsetMinutes); values.put(item); }
            JSObject result = new JSObject(); result.put("status", candidates.isEmpty() ? "gap" : candidates.size() == 1 ? "unique" : "ambiguous"); result.put("candidates", values); call.resolve(result);
        } catch (Exception e) { call.reject("Invalid or unsupported time or timezone", e); }
    }
    private final Object hashLock = new Object();
    private Thread hashThread;
    private final Object originalLock = new Object();
    private Thread originalThread;
    private final Object draftLock = new Object();
    private Thread draftThread;
    private void requestDraftStop() {
        synchronized (draftLock) {
            if (draftThread == null) return;
            draftThread.interrupt();
        }
    }
    private void releaseDraftThread() {
        synchronized (draftLock) {
            if (draftThread == Thread.currentThread()) { draftThread = null; }
        }
    }

    private static long exactInteger(PluginCall call, String key) {
        Object value = call.getData().opt(key);
        if (!(value instanceof Number)) throw new IllegalArgumentException("Invalid " + key);
        double number = ((Number) value).doubleValue();
        if (!Double.isFinite(number) || number != Math.rint(number) || Math.abs(number) > 9007199254740991d)
            throw new IllegalArgumentException("Invalid " + key);
        return (long) number;
    }
    private JSObject draftResponse(PreparedDraftReview review) {
        JSObject response = new JSObject();
        response.put("reviewId", review.source.id);
        response.put("name", review.source.sourceName);
        response.put("uri", review.source.sourceUri);
        response.put("status", review.status.name());
        response.put("original", review.time.original);
        response.put("corrected", review.time.corrected);
        response.put("subseconds", review.time.subseconds);
        response.put("zone", review.time.zone);
        response.put("offset", review.time.offset);
        response.put("description", review.description);
        response.put("gpsAction", review.gps == null ? "keep" : "replace");
        if (review.gps != null) {
            JSObject coordinates = new JSObject(); coordinates.put("latitude", review.gps.latitude); coordinates.put("longitude", review.gps.longitude);
            response.put("gps", coordinates);
        }
        // Show metadata from the verified private original, not the staged output.
        try {
            Path root = getContext().getFilesDir().toPath().resolve("private-draft-reviews");
            Path backup = root.resolve("backups").resolve(review.source.id + ".data");
            Path legacyReference = root.resolve("stages").resolve(review.source.id + ".reference.jpg");
            Path reference = Files.exists(backup, LinkOption.NOFOLLOW_LINKS) ? backup : legacyReference;
            String layout;
            try (InputStream header = java.nio.file.Files.newInputStream(reference, java.nio.file.LinkOption.NOFOLLOW_LINKS)) { layout = XmpLayoutGuard.inspect(header); }
            try (InputStream input = java.nio.file.Files.newInputStream(reference, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
                ExifInterface exif = new ExifInterface(input);
                String currentTime = exif.getAttribute(ExifInterface.TAG_DATETIME_ORIGINAL);
                String currentOffset = exif.getAttribute(ExifInterface.TAG_OFFSET_TIME_ORIGINAL);
                response.put("currentCaptureTimeState", currentTime == null ? "not found" : "reported");
                response.put("currentOffsetState", currentOffset == null ? "not found" : "reported");
                if (currentTime != null) response.put("currentCaptureTime", currentTime);
                if (currentOffset != null) response.put("currentOffset", currentOffset);
                response.put("currentSubseconds", exif.getAttribute(ExifInterface.TAG_SUBSEC_TIME_ORIGINAL));
                String description = exif.getAttribute(ExifInterface.TAG_IMAGE_DESCRIPTION);
                response.put("currentExifDescriptionState", description == null ? "not found" : "reported");
                if (description != null) response.put("currentExifDescription", description);
                try {
                    XmpDescriptionReader.Result xmp = XmpDescriptionReader.inspect(XmpDescriptionReader.decode(exif.getAttributeBytes(ExifInterface.TAG_XMP)), layout);
                    response.put("currentXmpDescriptionState", xmp.state);
                    if (xmp.value != null) response.put("currentXmpDescription", xmp.value);
                    response.put("currentXmpDescriptionAlternatives", xmp.alternatives);
                } catch (Exception unsupported) { response.put("currentXmpDescriptionState", "needs review"); }
                double[] gps = exif.getLatLong();
                if (gps != null && Double.isFinite(gps[0]) && Double.isFinite(gps[1]) && Math.abs(gps[0]) <= 90 && Math.abs(gps[1]) <= 180) {
                    JSObject coordinates = new JSObject(); coordinates.put("latitude", gps[0]); coordinates.put("longitude", gps[1]);
                    response.put("currentGps", coordinates); response.put("currentGpsState", "reported");
                } else {
                    boolean present = exif.getAttribute(ExifInterface.TAG_GPS_LATITUDE) != null || exif.getAttribute(ExifInterface.TAG_GPS_LONGITUDE) != null
                        || exif.getAttribute(ExifInterface.TAG_GPS_LATITUDE_REF) != null || exif.getAttribute(ExifInterface.TAG_GPS_LONGITUDE_REF) != null;
                    response.put("currentGpsState", present ? "needs review" : "not found");
                }
            }
        } catch (Exception unavailable) {
            response.put("currentCaptureTimeState", "unavailable"); response.put("currentOffsetState", "unavailable"); response.put("currentGpsState", "unavailable"); response.put("currentExifDescriptionState", "unavailable"); response.put("currentXmpDescriptionState", "unavailable");
        }
        response.put("stagedSize", review.stagedSize);
        JSArray warnings = new JSArray(); for (String warning : review.warnings) warnings.put(warning);
        response.put("warnings", warnings);
        return response;
    }
    @PluginMethod public void prepareDraftReview(PluginCall call) {
        synchronized (draftLock) {
            if (draftThread != null) { call.reject("A draft is already being prepared"); return; }
            draftThread = new Thread(() -> {
                try {
                    String raw = call.getString("uri"), name = call.getString("name"), hash = call.getString("sha256");
                    String original = call.getString("original"), subseconds = call.getString("subseconds");
                    String zone = call.getString("zone"), expected = call.getString("expectedCorrected");
                    long size = exactInteger(call, "size"), modified = exactInteger(call, "modified"), correction = exactInteger(call, "cameraErrorSeconds");
                    long selected = exactInteger(call, "selectedOffsetMinutes");
                    if (selected < -840 || selected > 840 || !Boolean.TRUE.equals(call.getBoolean("zoneConfirmed")))
                        throw new IllegalArgumentException("Confirmed timezone required");
                    CaptureTimePlan time = CaptureTimePlan.create(original, subseconds, correction, zone, true, (int) selected);
                    if (!time.corrected.equals(expected)) throw new IllegalArgumentException("Preview time changed");
                    JSObject gpsValue = call.getObject("gps");
                    String gpsAction = call.getString("gpsAction");
                    if (!"keep".equals(gpsAction) && !"replace".equals(gpsAction)) throw new IllegalArgumentException("Invalid GPS action");
                    if ("keep".equals(gpsAction) && gpsValue != null || "replace".equals(gpsAction) && gpsValue == null)
                        throw new IllegalArgumentException("GPS details do not match the requested action");
                    GpsDraft gps = gpsValue == null ? null : new GpsDraft(gpsValue.optDouble("latitude", Double.NaN), gpsValue.optDouble("longitude", Double.NaN));
                    String descriptionAction = call.getString("descriptionAction"), description = call.getString("description");
                    if (!"keep".equals(descriptionAction) && !"replace".equals(descriptionAction)) throw new IllegalArgumentException("Invalid description action");
                    if ("keep".equals(descriptionAction) && description != null || "replace".equals(descriptionAction) && (description == null || description.isEmpty()))
                        throw new IllegalArgumentException("Description does not match the requested action");
                    String id = java.util.UUID.randomUUID().toString().replace("-", "");
                    String jobId = java.util.UUID.randomUUID().toString().replace("-", "");
                    BackupPlanStore.Plan source = new BackupPlanStore.Plan(id, raw, name, size, modified, hash);
                    MediaStoreOriginalSource originalSource = new MediaStoreOriginalSource(getContext(), Uri.parse(raw));
                    Path root = getContext().getFilesDir().toPath().resolve("private-draft-reviews");
                    long available = new android.os.StatFs(getContext().getFilesDir().getAbsolutePath()).getAvailableBytes();
                    boolean allowMissingExif = Boolean.TRUE.equals(call.getBoolean("allowMissingExif"));
                    PreparedDraftReview review = new PrivateDraftWorkflow(root).prepare(source, originalSource, time, gps, description, jobId, available, allowMissingExif);
                    if (Thread.currentThread().isInterrupted()) throw new InterruptedException("Draft preparation cancelled");
                    JSObject response = draftResponse(review); releaseDraftThread(); call.resolve(response);
                } catch (InterruptedException e) { releaseDraftThread(); call.reject("Draft preparation cancelled"); }
                catch (Exception e) { releaseDraftThread(); call.reject("Could not prepare draft: " + (e.getMessage() == null ? "photo needs review" : e.getMessage())); }
                finally { releaseDraftThread(); }
            });
            draftThread.start();
        }
    }
    @PluginMethod public void stopBatchWrite(PluginCall call) {
        ConfirmedBatchService.requestStop(); call.resolve();
    }
    @PluginMethod public void reserveSourceMutation(PluginCall call) {
        try {
            JSObject result = new JSObject();
            result.put("mutationId", SOURCE_MUTATIONS.reserve());
            call.resolve(result);
        } catch (IllegalStateException busy) { call.reject(busy.getMessage()); }
    }
    @PluginMethod public void batchWriteStatus(PluginCall call) {
        // The caller observed this pending marker before requesting native state.
        // Revoke any unclaimed launch for that exact marker before reporting idle.
        boolean idle = SOURCE_MUTATIONS.abandonIfIdle(call.getString("abandonMutationId"));
        JSObject result = ConfirmedBatchService.snapshot();
        result.put("sourceMutationIdle", idle);
        call.resolve(result);
    }
    @PluginMethod public void cancelDraftReview(PluginCall call) {
        requestDraftStop();
        call.resolve();
    }
    @PluginMethod public void prepareBatchReview(PluginCall call) {
        synchronized (draftLock) {
            if (draftThread != null) { call.reject("A draft operation is already running"); return; }
            draftThread = new Thread(() -> {
                try {
                    JSArray requested = call.getArray("reviewIds");
                    if (requested == null || requested.length() < 1 || requested.length() > 256) throw new IllegalArgumentException("Choose 1 to 256 checked drafts");
                    List<String> ids = new ArrayList<>();
                    for (int i = 0; i < requested.length(); i++) {
                        Object value = requested.get(i);
                        if (!(value instanceof String)) throw new IllegalArgumentException("Invalid draft selection");
                        ids.add((String) value);
                    }
                    String id = java.util.UUID.randomUUID().toString().replace("-", "");
                    Path root = getContext().getFilesDir().toPath().resolve("private-draft-reviews");
                    AndroidBatchWorkflow.Preview preview = new AndroidBatchWorkflow(getContext(), root).prepare(id, ids);
                    if (Thread.currentThread().isInterrupted()) throw new InterruptedException("Batch review cancelled");
                    JSArray items = new JSArray(); for (PreparedDraftReview review : preview.reviews) items.put(draftResponse(review));
                    JSObject response = new JSObject(); response.put("batchId", preview.plan.id); response.put("reviewToken", preview.plan.token); response.put("items", items);
                    releaseDraftThread(); call.resolve(response);
                } catch (InterruptedException e) { releaseDraftThread(); call.reject("Batch review cancelled"); }
                catch (Exception e) { releaseDraftThread(); call.reject("Could not review this batch. Check photo access and each saved draft, then try again."); }
                finally { releaseDraftThread(); }
            });
            draftThread.start();
        }
    }
    @PluginMethod public void reopenBatchReview(PluginCall call) {
        synchronized (draftLock) {
            if (draftThread != null) { call.reject("A draft operation is already running"); return; }
            draftThread = new Thread(() -> {
                try {
                    Path root = getContext().getFilesDir().toPath().resolve("private-draft-reviews");
                    ConfirmedBatchExecutor.Reopened reopened = new AndroidBatchWorkflow(getContext(), root).reopenConfirmed(call.getString("batchId"));
                    JSArray items = new JSArray();
                    for (ConfirmedBatchExecutor.Reviewed item : reopened.items) {
                        if (Thread.currentThread().isInterrupted()) throw new InterruptedException("Batch review cancelled");
                        if (!item.backupCleaned && !(item.committed ? item.review.matchesBackup() : item.review.matchesPrivateCopies()))
                            throw new IOException("Draft or backup changed");
                        JSObject value = draftResponse(item.review);
                        if (!item.backupCleaned && !(item.committed ? item.review.matchesBackup() : item.review.matchesPrivateCopies()))
                            throw new IOException("Draft or backup changed");
                        value.put("batchState", item.committed ? "COMMITTED" : item.completedNoChange ? "NO_CHANGE" : "PENDING"); items.put(value);
                    }
                    JSObject response = new JSObject(); response.put("batchId", reopened.plan.id); response.put("reviewToken", reopened.plan.token); response.put("items", items);
                    releaseDraftThread(); call.resolve(response);
                } catch (InterruptedException e) { releaseDraftThread(); call.reject("Batch review cancelled"); }
                catch (Exception e) { releaseDraftThread(); call.reject("Could not reopen this batch. Check photo access and write records before trying again."); }
                finally { releaseDraftThread(); }
            });
            draftThread.start();
        }
    }
    @PluginMethod public void writeAvailability(PluginCall call) {
        String reason = OriginalPhotoEditing.unavailableReason(Build.VERSION.SDK_INT, BuildConfig.WRITE_ACCEPTANCE);
        JSObject response = new JSObject();
        response.put("enabled", reason == null);
        if (reason != null) response.put("reason", reason);
        response.put("notificationsEnabled", androidx.core.app.NotificationManagerCompat.from(getContext()).areNotificationsEnabled());
        call.resolve(response);
    }
    @PluginMethod public void requestEditNotifications(PluginCall call) {
        if (Build.VERSION.SDK_INT < 33) { editNotificationPermissionResult(call); return; }
        requestPermissionForAliases(new String[] { "editNotifications" }, call, "editNotificationPermissionResult");
    }
    @PermissionCallback private void editNotificationPermissionResult(PluginCall call) {
        if (call == null) return;
        JSObject result = new JSObject();
        result.put("notificationsEnabled", androidx.core.app.NotificationManagerCompat.from(getContext()).areNotificationsEnabled());
        call.resolve(result);
    }
    /** Launch only from this visible, explicitly confirmed action; the service owns execution. */
    @PluginMethod public void applyBatchReview(PluginCall call) {
        String reason = OriginalPhotoEditing.unavailableReason(Build.VERSION.SDK_INT, BuildConfig.WRITE_ACCEPTANCE);
        if (reason != null) { call.reject(reason); return; }
        if (!Boolean.TRUE.equals(call.getBoolean("confirmed"))) { call.reject("Confirm the reviewed batch before editing"); return; }
        String batchId = call.getString("batchId"), token = call.getString("reviewToken");
        if (batchId == null || !batchId.matches("[a-f0-9]{32}") || token == null || !token.matches("[a-f0-9]{64}")) {
            call.reject("The reviewed batch is unavailable"); return;
        }
        synchronized (draftLock) {
            if (draftThread != null) { call.reject("A draft operation is already running"); return; }
        }
        Activity activity = getActivity();
        if (activity == null) { call.reject("Return to the app before confirming edits"); return; }
        String mutationId = call.getString("mutationId");
        boolean removeBackupAfterApply = Boolean.TRUE.equals(call.getBoolean("removeBackupAfterApply"));
        boolean updateFileMtime = Boolean.TRUE.equals(call.getBoolean("updateFileMtime"));
        activity.runOnUiThread(() -> {
            if (!SOURCE_MUTATIONS.claim(mutationId)) {
                call.reject("The edit expired. Check saved batches and review it again.");
                return;
            }
            try {
                if (getActivity() != activity || activity.isFinishing() || activity.isDestroyed()
                        || !(activity instanceof MainActivity) || !((MainActivity) activity).isResumedForBatchStart())
                    throw new IllegalStateException("Return to the app before confirming edits");
                ConfirmedBatchService.startConfirmed(activity, batchId, token, removeBackupAfterApply, updateFileMtime).whenComplete((result, failure) -> {
                    SOURCE_MUTATIONS.finish(mutationId);
                    if (failure != null) call.reject("The batch could not finish. Check saved batches and write records before trying again.");
                    else call.resolve(result);
                });
            } catch (Exception unavailable) {
                SOURCE_MUTATIONS.finish(mutationId);
                call.reject("Could not start editing. Return to the app and check saved batches before trying again.");
            }
        });
    }
    @PluginMethod public void refreshWriteGallery(PluginCall call) {
        synchronized (draftLock) {
            if (draftThread != null) { call.reject("A draft operation is already running"); return; }
            draftThread = new Thread(() -> {
                try {
                    String uri = call.getString("uri"), state = call.getString("state");
                    if (uri == null || !uri.startsWith("content://") || state == null) throw new IllegalArgumentException("Checked photo required");
                    Path root = getContext().getFilesDir().toPath().resolve("private-draft-reviews");
                    GalleryRefresher.Result gallery = new AndroidBatchWorkflow(getContext(), root).refreshRecordedPhoto(
                        call.getString("reviewId"), uri, EditJournalStore.State.valueOf(state));
                    JSObject result = new JSObject(); result.put("gallery", gallery.name()); releaseDraftThread(); call.resolve(result);
                } catch (Exception e) { releaseDraftThread(); call.reject("Could not refresh the gallery. Check the write record and photo again."); }
                finally { releaseDraftThread(); }
            });
            draftThread.start();
        }
    }
    @PluginMethod public void queryCommittedHistory(PluginCall call) {
        synchronized (draftLock) {
            if (draftThread != null) { call.reject("A draft operation is already running"); return; }
            draftThread = new Thread(() -> {
                try {
                    Object raw = call.getData().opt("sha256");
                    if (raw != null && raw != JSONObject.NULL && !(raw instanceof String)) throw new IllegalArgumentException("Invalid image fingerprint");
                    String digest = raw instanceof String ? (String) raw : null;
                    Path root = getContext().getFilesDir().toPath().resolve("private-draft-reviews");
                    List<CommittedHistoryStore.Entry> matches = new AndroidBatchWorkflow(getContext(), root).committedHistory().find(digest);
                    JSObject result = new JSObject(); result.put("count", matches.size());
                    if (digest != null) {
                        JSArray items = new JSArray();
                        for (CommittedHistoryStore.Entry entry : matches) {
                            JSObject item = new JSObject(); item.put("id", entry.id); item.put("codedSha256", entry.codedSha256);
                            item.put("originalCaptureTime", entry.originalCaptureTime); item.put("originalSubseconds", entry.originalSubseconds);
                            item.put("originalFileName", entry.originalFileName); item.put("initialJobId", entry.initialJobId); item.put("originalOffset", entry.originalOffset);
                            items.put(item);
                        }
                        result.put("items", items);
                    }
                    releaseDraftThread(); call.resolve(result);
                } catch (Exception e) { releaseDraftThread(); call.reject("Local edit history needs review or is unavailable."); }
                finally { releaseDraftThread(); }
            });
            draftThread.start();
        }
    }
    @PluginMethod public void listBatchHistory(PluginCall call) {
        synchronized (draftLock) {
            if (draftThread != null) { call.reject("A draft operation is already running"); return; }
            draftThread = new Thread(() -> {
                try {
                    Path root = getContext().getFilesDir().toPath().resolve("private-draft-reviews");
                    BatchHistory history = new AndroidBatchWorkflow(getContext(), root).history();
                    JSArray batches = new JSArray();
                    for (String id : history.ids()) {
                        if (Thread.currentThread().isInterrupted()) throw new InterruptedException("Batch history cancelled");
                        JSObject item = new JSObject(); item.put("batchId", id);
                        try {
                            BatchHistory.Batch batch = history.inspect(id); JSArray photos = new JSArray();
                            for (BatchHistory.Item photo : batch.items) {
                                JSObject value = new JSObject(); value.put("reviewId", photo.id); value.put("name", photo.name); value.put("state", photo.state.name());
                                if (photo.mtimeStatus != null) value.put("mtimeStatus", photo.mtimeStatus);
                                photos.put(value);
                            }
                            item.put("available", true); item.put("photos", photos);
                            if (batch.timestampEvidence == LegacyTimestampQuarantine.Kind.TIMESTAMP_EVIDENCE)
                                item.put("timestampEvidenceStatus", "TIMESTAMP_EVIDENCE_REQUIRES_REVIEW");
                            else if (batch.timestampEvidence == LegacyTimestampQuarantine.Kind.UNTRUSTED_STORAGE)
                                item.put("timestampEvidenceStatus", "STORAGE_UNTRUSTED");
                            if (batch.attemptUnavailable) item.put("attemptRecordStatus", BatchHistory.ATTEMPT_UNAVAILABLE);
                            else if (batch.attempt != null) {
                                item.put("attemptState", batch.attempt.state.name());
                                if (batch.attempt.reason != null) item.put("attemptReason", batch.attempt.reason.name());
                                if (batch.attempt.reviewId != null) { item.put("attemptReviewId", batch.attempt.reviewId); item.put("attemptPhase", batch.attempt.phase.name()); }
                            }
                        } catch (InterruptedException cancelled) { throw cancelled; }
                        catch (Exception invalid) { item.put("available", false); }
                        batches.put(item);
                    }
                    JSObject response = new JSObject(); response.put("batches", batches); releaseDraftThread(); call.resolve(response);
                } catch (Exception e) { releaseDraftThread(); call.reject("Could not check saved batches. Keep your backups and try again."); }
                finally { releaseDraftThread(); }
            });
            draftThread.start();
        }
    }
    /** Creates a fresh history snapshot and asks the user where to save it. */
    @PluginMethod public void exportBatchReport(PluginCall call) {
        String id = call.getString("batchId");
        if (id == null || !id.matches("[a-f0-9]{32}")) { call.reject("Choose a saved batch"); return; }
        synchronized (draftLock) {
            if (draftThread != null) { call.reject("A draft operation is already running"); return; }
            draftThread = new Thread(() -> {
                try {
                    Path root = getContext().getFilesDir().toPath().resolve("private-draft-reviews");
                    BatchHistory.Batch batch = new AndroidBatchWorkflow(getContext(), root).history().inspect(id);
                    String report = BatchReport.create(batch, java.time.Instant.now().toString());
                    call.getData().put("_pmeBatchReport", report);
                    Intent intent = new Intent(Intent.ACTION_CREATE_DOCUMENT); intent.addCategory(Intent.CATEGORY_OPENABLE);
                    intent.setType("application/json"); intent.putExtra(Intent.EXTRA_TITLE, "photo-metadata-batch-" + id.substring(0, 8) + ".json");
                    intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
                    releaseDraftThread();
                    if (getActivity() == null) { call.reject("Could not open the save dialog"); return; }
                    getActivity().runOnUiThread(() -> {
                        try { startActivityForResult(call, intent, "batchReportSelected"); }
                        catch (Exception unavailable) { call.reject("Could not open the save dialog"); }
                    });
                } catch (Exception e) { releaseDraftThread(); call.reject("Could not prepare the batch report. Check the saved batch and try again."); }
                finally { releaseDraftThread(); }
            });
            draftThread.start();
        }
    }
    @ActivityCallback private void batchReportSelected(PluginCall call, ActivityResult result) {
        acceptBatchReportResult(call, result.getResultCode(), result.getData());
    }
    void acceptBatchReportResult(PluginCall call, int resultCode, Intent data) {
        if (call == null || PluginCall.CALLBACK_ID_DANGLING.equals(call.getCallbackId())) return;
        if (resultCode != Activity.RESULT_OK || data == null || data.getData() == null) {
            JSObject result = new JSObject(); result.put("cancelled", true); call.resolve(result); return;
        }
        Uri destination = data.getData(); String report = call.getString("_pmeBatchReport");
        new Thread(() -> {
            try {
                boolean verified = BatchReport.writeSelected(getContext().getContentResolver(), destination, report);
                JSObject result = new JSObject(); result.put("cancelled", false); result.put("verified", verified); call.resolve(result);
            } catch (Exception e) { call.reject("Could not save the batch report. The selected file may be incomplete."); }
        }).start();
    }
    @PluginMethod public void listDraftReviews(PluginCall call) {
        synchronized (draftLock) {
            if (draftThread != null) { call.reject("A draft operation is already running"); return; }
            draftThread = new Thread(() -> {
                try {
                    Path root = getContext().getFilesDir().toPath().resolve("private-draft-reviews");
                    JSObject result = draftInventoryResponse(root);
                    releaseDraftThread(); call.resolve(result);
                } catch (Exception e) { releaseDraftThread(); call.reject("Could not list private drafts"); }
                finally { releaseDraftThread(); }
            });
            draftThread.start();
        }
    }
    static JSObject draftInventoryResponse(Path root) {
        JSArray items = null;
        boolean scannedUnderOperation = false;
        LegacyTimestampQuarantine.Kind kind = LegacyTimestampQuarantine.Kind.UNTRUSTED_STORAGE;
        try {
            Files.createDirectories(root);
            if (!Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)) throw new IOException("Invalid private storage");
            EditJournalStore journals = new EditJournalStore(root.resolve("journals"));
            try (EditJournalStore.OperationGuard operation = journals.acquireOperation()) {
                scannedUnderOperation = true;
                items = readDraftInventoryItems(root);
                // Complete the namespace check after the inventory, under the same operation guard.
                kind = journals.observeTimestampEvidence(operation).kind;
            }
        } catch (IOException | RuntimeException unavailable) {
            // Lock contention and failed identity checks leave the observation inconclusive.
            kind = LegacyTimestampQuarantine.Kind.UNTRUSTED_STORAGE;
        }
        if (!scannedUnderOperation) items = readDraftInventoryItems(root);

        JSObject result = new JSObject();
        if (items != null) result.put("items", items);
        if (kind == LegacyTimestampQuarantine.Kind.TIMESTAMP_EVIDENCE) {
            result.put("timestampEvidenceStatus", "TIMESTAMP_EVIDENCE_REQUIRES_REVIEW");
        } else if (kind == LegacyTimestampQuarantine.Kind.CLEAR && items != null) {
            result.put("timestampEvidenceStatus", "CLEAR");
        } else {
            result.put("timestampEvidenceStatus", "STORAGE_UNTRUSTED");
        }
        return result;
    }
    private static JSArray readDraftInventoryItems(Path root) {
        try {
            JSArray items = new JSArray();
            for (PrivateDraftInventory.Entry entry : new PrivateDraftWorkflow(root).list()) {
                JSObject item = new JSObject(); item.put("reviewId", entry.id); item.put("name", entry.name); item.put("uri", entry.uri);
                item.put("bytes", entry.bytes); item.put("hasBackupFile", entry.hasBackupFile);
                if (entry.backupBytes >= 0) item.put("backupBytes", entry.backupBytes);
                item.put("hasReview", entry.hasReview); item.put("suspicious", entry.suspicious); item.put("journalEvidence", entry.journalEvidence);
                items.put(item);
            }
            return items;
        } catch (InterruptedException cancelled) {
            Thread.currentThread().interrupt();
            return null;
        } catch (Exception unavailable) {
            return null;
        }
    }
    @PluginMethod public void discardDraftReview(PluginCall call) {
        synchronized (draftLock) {
            if (draftThread != null) { call.reject("A draft operation is already running"); return; }
            draftThread = new Thread(() -> {
                try {
                    Path root = getContext().getFilesDir().toPath().resolve("private-draft-reviews");
                    if (Boolean.TRUE.equals(call.getBoolean("forceIncomplete")) && Boolean.TRUE.equals(call.getBoolean("confirmed"))) {
                        new PrivateDraftWorkflow(root).discardIncomplete(call.getString("reviewId"));
                    } else {
                        String raw = call.getString("uri");
                        OriginalBackupPreparer.Source source = raw == null ? null : new MediaStoreOriginalSource(getContext(), Uri.parse(raw));
                        new PrivateDraftWorkflow(root).discard(call.getString("reviewId"), source);
                    }
                    releaseDraftThread(); call.resolve();
                } catch (Exception e) {
                    releaseDraftThread();
                    if (e.getMessage() != null && e.getMessage().contains("journal needs review"))
                        call.reject("This draft has a write or recovery record and cannot be removed yet.");
                    else call.reject("Could not remove private copies. Check that the original photo is available and unchanged.");
                }
                finally { releaseDraftThread(); }
            });
            draftThread.start();
        }
    }
    @PluginMethod public void reopenDraftReview(PluginCall call) {
        synchronized (draftLock) {
            if (draftThread != null) { call.reject("A draft operation is already running"); return; }
            draftThread = new Thread(() -> {
                try {
                    String raw = call.getString("uri");
                    if (raw == null || !raw.startsWith("content://")) throw new IllegalArgumentException("Photo source unavailable");
                    Path root = getContext().getFilesDir().toPath().resolve("private-draft-reviews");
                    PreparedDraftReview review = new PrivateDraftWorkflow(root).reopen(call.getString("reviewId"), new MediaStoreOriginalSource(getContext(), Uri.parse(raw)));
                    JSObject response = draftResponse(review); releaseDraftThread(); call.resolve(response);
                } catch (InterruptedException e) { releaseDraftThread(); call.reject("Draft check cancelled"); }
                catch (Exception e) { releaseDraftThread(); call.reject("Could not reopen draft: " + (e.getMessage() == null ? "photo needs review" : e.getMessage())); }
                finally { releaseDraftThread(); }
            });
            draftThread.start();
        }
    }
    private PhotoWriteRecovery recoveryAt(Path root) throws Exception {
        BackupPlanStore plans = new BackupPlanStore(root.resolve("plans"));
        VerifiedBackupStore backups = new VerifiedBackupStore(root.resolve("backups"));
        BackupCheckpointStore checkpoints = new BackupCheckpointStore(root.resolve("checkpoints"), new BackupPreparation(plans, backups));
        DraftReviewStore reviews = new DraftReviewStore(root.resolve("reviews"), root.resolve("stages"), plans, checkpoints);
        return new PhotoWriteRecovery(reviews, new EditJournalStore(root.resolve("journals")), backups);
    }
    @PluginMethod public void inspectWriteRecovery(PluginCall call) {
        synchronized (draftLock) {
            if (draftThread != null) { call.reject("A draft operation is already running"); return; }
            draftThread = new Thread(() -> {
                try {
                    String raw = call.getString("uri");
                    if (raw == null || !raw.startsWith("content://")) throw new IllegalArgumentException("Photo source unavailable");
                    Path root = getContext().getFilesDir().toPath().resolve("private-draft-reviews");
                    PhotoWriteRecovery.Observation observation = recoveryAt(root).inspect(call.getString("reviewId"), new DocumentPhotoSource(getContext(), Uri.parse(raw)));
                    JSObject result = new JSObject(); result.put("state", observation.state.name()); result.put("size", observation.size); result.put("sha256", observation.sha256);
                    releaseDraftThread(); call.resolve(result);
                } catch (Exception e) { releaseDraftThread(); call.reject("Could not check the write record. Keep any remaining private copies and ensure the photo and its permissions are available."); }
                finally { releaseDraftThread(); }
            });
            draftThread.start();
        }
    }
    @PluginMethod public void finishWriteRecovery(PluginCall call) {
        String action = call.getString("action"), mutationId = call.getString("mutationId");
        boolean restoring = "restore".equals(action);
        String restoreUnavailable = restoring ? OriginalPhotoEditing.restoreUnavailableReason(Build.VERSION.SDK_INT) : null;
        if (restoreUnavailable != null) { call.reject(restoreUnavailable); return; }
        synchronized (draftLock) {
            if (draftThread != null) { call.reject("A draft operation is already running"); return; }
            if (restoring && !SOURCE_MUTATIONS.claim(mutationId)) {
                call.reject("The restore expired. Check the write record and review it again.");
                return;
            }
            draftThread = new Thread(() -> {
                JSObject result = null;
                try {
                    String raw = call.getString("uri");
                    if (raw == null || !raw.startsWith("content://") || !Boolean.TRUE.equals(call.getBoolean("confirmed")))
                        throw new IllegalArgumentException("Confirmed recovery required");
                    long size = exactInteger(call, "size");
                    if (size < 0) throw new IllegalArgumentException("Invalid observed photo size");
                    PhotoWriteRecovery.Observation observed = new PhotoWriteRecovery.Observation(EditJournalStore.State.valueOf(call.getString("state")), size, call.getString("sha256"));
                    Path root = getContext().getFilesDir().toPath().resolve("private-draft-reviews");
                    PhotoWriteRecovery recovery = recoveryAt(root);
                    DocumentPhotoSource source = new DocumentPhotoSource(getContext(), Uri.parse(raw));
                    GalleryRefresher.Result gallery = null;
                    if ("restore".equals(action)) {
                        recovery.restore(call.getString("reviewId"), source, observed);
                        try { gallery = new AndroidBatchWorkflow(getContext(), root).refreshRestored(call.getString("reviewId")); }
                        catch (InterruptedException cancelled) { Thread.currentThread().interrupt(); gallery = GalleryRefresher.Result.UNAVAILABLE; }
                        catch (Exception unavailable) { gallery = GalleryRefresher.Result.UNAVAILABLE; }
                    } else if ("cleanup-committed".equals(action)) new PrivateDraftWorkflow(root).cleanupCommitted(call.getString("reviewId"), source, observed);
                    else if ("abort".equals(action)) recovery.abortPrepared(call.getString("reviewId"), source, observed);
                    else if ("cleanup".equals(action)) new PrivateDraftWorkflow(root).cleanupResolved(call.getString("reviewId"), source, observed);
                    else throw new IllegalArgumentException("Invalid recovery action");
                    result = new JSObject();
                    if (gallery != null) result.put("gallery", gallery.name());
                } catch (Exception failed) { result = null; }
                finally {
                    releaseDraftThread();
                    if (restoring) SOURCE_MUTATIONS.finish(mutationId);
                }
                if (result == null) call.reject("Recovery could not finish. Check the record and photo again; any remaining private copies are retained.");
                else call.resolve(result);
            });
            try { draftThread.start(); }
            catch (RuntimeException unavailable) {
                draftThread = null;
                if (restoring) SOURCE_MUTATIONS.finish(mutationId);
                call.reject("Could not start recovery. Check the write record and try again.");
            }
        }
    }
    @PluginMethod public void storageHints(PluginCall call) {
        new Thread(() -> {
            JSObject result = new JSObject();
            try {
                String state = android.os.Environment.getExternalStorageState();
                if (android.os.Environment.MEDIA_MOUNTED.equals(state) || android.os.Environment.MEDIA_MOUNTED_READ_ONLY.equals(state)) result.put("primaryAvailable", new android.os.StatFs(android.os.Environment.getExternalStorageDirectory().getAbsolutePath()).getAvailableBytes());
            }
            catch (Exception ignored) { /* Availability remains unknown. */ }
            try { result.put("privateAvailable", new android.os.StatFs(getContext().getFilesDir().getAbsolutePath()).getAvailableBytes()); }
            catch (Exception ignored) { /* Availability remains unknown. */ }
            call.resolve(result);
        }).start();
    }
    @PluginMethod public void requestOriginalAccess(PluginCall call) {
        if (Build.VERSION.SDK_INT < 29) { call.reject("Original-media access checking requires Android 10 or later"); return; }
        String[] aliases = Build.VERSION.SDK_INT >= 34 ? new String[] { "photos", "selectedPhotos", "photoLocation" }
            : Build.VERSION.SDK_INT >= 33 ? new String[] { "photos", "photoLocation" } : new String[] { "legacyPhotos", "photoLocation" };
        requestPermissionForAliases(aliases, call, "originalAccessPermissionResult");
    }
    @PermissionCallback private void originalAccessPermissionResult(PluginCall call) {
        if (call == null) return;
        JSObject result = new JSObject();
        result.put("locationGranted", androidx.core.content.ContextCompat.checkSelfPermission(getContext(), android.Manifest.permission.ACCESS_MEDIA_LOCATION) == android.content.pm.PackageManager.PERMISSION_GRANTED);
        call.resolve(result);
    }
    // A full-stream hash is evidence about the bytes returned by this request;
    // it is not a backup, proof of identity, or write permission.
    @PluginMethod public void checkOriginalAccess(PluginCall call) {
        JSArray sources = call.getArray("sources");
        if (sources == null || sources.length() > 10000) { call.reject("Invalid source list"); return; }
        synchronized (originalLock) {
        if (originalThread != null) { call.reject("An original photo check is already running"); return; }
        originalThread = new Thread(() -> {
            JSObject response = null; String rejection = null; Exception failure = null;
            try {
                JSArray results = new JSArray();
                for (int i = 0; i < sources.length(); i++) {
                    if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
                    JSObject progress = new JSObject(); progress.put("current", i + 1); progress.put("total", sources.length()); notifyListeners("originalCheckProgress", progress);
                    JSONObject source = sources.getJSONObject(i); String raw = source.optString("uri", "");
                    String state = "unavailable", sha256 = null;
                    if (Build.VERSION.SDK_INT < 29) state = "unsupported";
                    else if (androidx.core.content.ContextCompat.checkSelfPermission(getContext(), android.Manifest.permission.ACCESS_MEDIA_LOCATION) != android.content.pm.PackageManager.PERMISSION_GRANTED) state = "permission required";
                    else if (raw.startsWith("content://")) {
                        try {
                            Uri uri = Uri.parse(raw);
                            long[] before = sourceHints(uri);
                            long expectedSize = source.optLong("size", -1), expectedTime = source.optLong("modified", -1);
                            if (before == null || expectedSize < 0 || expectedTime < 0) state = "source unknown";
                            else if (before[0] != expectedSize || before[1] != expectedTime) state = "source changed";
                            else {
                                Uri media = "media".equals(uri.getAuthority()) ? uri : android.provider.MediaStore.getMediaUri(getContext(), uri);
                                if (media == null) state = "unsupported";
                                else {
                                    Uri original = android.provider.MediaStore.setRequireOriginal(media);
                                    android.os.ParcelFileDescriptor descriptor = getContext().getContentResolver().openFileDescriptor(original, "r");
                                    if (descriptor == null) throw new java.io.IOException("Original unavailable");
                                    long size = descriptor.getStatSize();
                                    try (InputStream in = new android.os.ParcelFileDescriptor.AutoCloseInputStream(descriptor)) {
                                        if (size < 0) state = "source unknown";
                                        else if (size != expectedSize) state = "source changed";
                                        else {
                                            String digest = OriginalStreamDigest.read(in, expectedSize);
                                            long[] after = sourceHints(uri);
                                            if (after == null) state = "source unknown";
                                            else if (after[0] != expectedSize || after[1] != expectedTime) state = "source changed";
                                            else { sha256 = digest; state = "original bytes fingerprinted"; }
                                        }
                                    }
                                }
                            }
                        } catch (InterruptedException e) { throw e; }
                        catch (OriginalStreamDigest.LengthChanged e) { state = "source changed"; }
                        catch (OriginalStreamDigest.InvalidJpeg e) { state = "unsupported"; }
                        catch (SecurityException e) { state = "permission required"; }
                        catch (UnsupportedOperationException | IllegalArgumentException e) { state = "unsupported"; }
                        catch (Exception ignored) { state = "unavailable"; }
                    }
                    if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
                    JSObject item = new JSObject(); item.put("uri", raw); item.put("state", state); if (sha256 != null) item.put("sha256", sha256); results.put(item);
                }
                if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
                response = new JSObject(); response.put("results", results);
            } catch (InterruptedException e) { rejection = "Original photo check cancelled"; }
            catch (Exception e) { rejection = "Could not check original photo access"; failure = e; }
            finally { synchronized (originalLock) { if (originalThread == Thread.currentThread()) originalThread = null; } }
            if (rejection == null) call.resolve(response);
            else if (failure == null) call.reject(rejection);
            else call.reject(rejection, failure);
        });
        originalThread.start();
        }
    }
    @PluginMethod public void cancelOriginalAccess(PluginCall call) {
        synchronized (originalLock) { if (originalThread != null) originalThread.interrupt(); }
        call.resolve();
    }
    private long[] sourceHints(Uri uri) {
        try {
            OriginalBackupPreparer.Hints hints = new MediaStoreOriginalSource(getContext(), uri).hints();
            return hints == null ? null : new long[]{hints.size, hints.modified};
        } catch (Exception e) { return null; }
    }
    @PluginMethod public void fingerprint(PluginCall call) {
        String value = call.getString("uri");
        if (value == null || !value.startsWith("content://")) { call.reject("Invalid photo URI"); return; }
        synchronized (hashLock) {
            if (hashThread != null) { call.reject("A fingerprint is already running"); return; }
            hashThread = new Thread(() -> {
                try (InputStream in = getContext().getContentResolver().openInputStream(Uri.parse(value))) {
                    if (in == null) throw new Exception("Photo unavailable");
                    String[] values = JpegFingerprint.hash(in).split(" ");
                    if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
                    JSObject response = new JSObject(); response.put("version", "jpeg-coded-image-v1"); response.put("sha256", values[0]); response.put("trailerLength", Long.parseLong(values[1])); response.put("trailerSha256", values[2]); call.resolve(response);
                } catch (InterruptedException e) { call.reject("Fingerprint cancelled"); }
                catch (Exception e) { call.reject("Fingerprint unavailable", e); }
                finally { synchronized (hashLock) { hashThread = null; } }
            });
            hashThread.start();
        }
    }
    @PluginMethod public void cancelFingerprint(PluginCall call) {
        synchronized (hashLock) { if (hashThread != null) hashThread.interrupt(); }
        call.resolve();
    }
    @PluginMethod public void recheck(PluginCall call) {
        JSArray sources = call.getArray("sources");
        if (sources == null || sources.length() > 10000) { call.reject("Invalid source list"); return; }
        new Thread(() -> {
            try {
                JSArray results = new JSArray();
                for (int i = 0; i < sources.length(); i++) {
                    JSONObject source = sources.getJSONObject(i); String raw = source.optString("uri", "");
                    String state = "unavailable";
                    if (raw.startsWith("content://")) {
                        long[] current = sourceHints(Uri.parse(raw));
                        long oldSize = source.optLong("size", -1), oldTime = source.optLong("modified", -1);
                        if (current == null || oldSize < 0 || oldTime < 0 || current[0] < 0 || current[1] < 0) state = "unknown";
                        else state = oldSize == current[0] && oldTime == current[1] ? "no metadata change observed" : "changed";
                    }
                    JSObject item = new JSObject(); item.put("uri", raw); item.put("state", state); results.put(item);
                }
                JSObject response = new JSObject(); response.put("results", results); call.resolve(response);
            } catch (Exception e) { call.reject("Could not recheck sources", e); }
        }).start();
    }
    public void sharedIntentReceived() { notifyListeners("sharedImport", new JSObject(), true); }
    @PluginMethod public void selectSessionJson(PluginCall call) {
        Activity activity = getActivity();
        if (!(activity instanceof MainActivity)) { call.reject("Return to the app before importing sessions."); return; }
        activity.runOnUiThread(() -> {
            try {
                String id = java.util.UUID.randomUUID().toString();
                ((MainActivity) activity).launchSessionImport(id);
                JSObject result = new JSObject(); result.put("id", id); result.put("status", "waiting"); call.resolve(result);
            } catch (Exception failed) { call.reject("Could not open session import. Finish or cancel any pending import first."); }
        });
    }
    @PluginMethod public void readSessionJson(PluginCall call) {
        new Thread(() -> {
            try { call.resolve(new SelectedJsonImport(getContext()).read()); }
            catch (Exception failed) { call.reject("Could not read session import state"); }
        }).start();
    }
    @PluginMethod public void closeSessionJson(PluginCall call) {
        try { new SelectedJsonImport(getContext()).clear(call.getString("id")); call.resolve(); }
        catch (Exception failed) { call.reject("Could not close session import"); }
    }
    void appPaused() { synchronized (originalLock) { if (originalThread != null) originalThread.interrupt(); } requestDraftStop(); notifyListeners("appPaused", new JSObject()); }
    @PluginMethod public void readSharedImport(PluginCall call) {
        Activity activity = getActivity();
        Intent intent = activity == null ? null : activity.getIntent();
        if (intent == null || !Intent.ACTION_SEND.equals(intent.getAction()) || !"application/json".equals(intent.getType())) { call.resolve(new JSObject()); return; }
        Uri uri = intent.getParcelableExtra(Intent.EXTRA_STREAM);
        intent.setAction(null);
        if (uri == null || !"content".equals(uri.getScheme())) { call.reject("Shared file is unavailable"); return; }
        new Thread(() -> {
            try (InputStream in = getContext().getContentResolver().openInputStream(uri)) {
                if (in == null) throw new Exception("Unavailable");
                JSObject result = new JSObject(); result.put("text", JsonImportReader.read(in)); call.resolve(result);
            } catch (Exception unreadable) { call.reject("Could not read shared JSON"); }
        }).start();
    }
    @PluginMethod public void thumbnail(PluginCall call) {
        String value = call.getString("uri");
        if (value == null || !value.startsWith("content://")) { call.reject("Invalid photo URI"); return; }
        thumbnailPool.execute(() -> {
            try {
                Uri uri = Uri.parse(value); Bitmap image = null;
                if (Build.VERSION.SDK_INT >= 29) {
                    try { image = getContext().getContentResolver().loadThumbnail(uri, new Size(160, 160), null); }
                    catch (Exception ignored) { /* Fall back to bounded decoding. */ }
                }
                if (image == null) image = ThumbnailDecoder.decode(() -> getContext().getContentResolver().openInputStream(uri));
                java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
                image.compress(Bitmap.CompressFormat.JPEG, 65, out); image.recycle();
                JSObject result = new JSObject(); result.put("data", "data:image/jpeg;base64," + Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)); call.resolve(result);
            } catch (Exception e) { call.reject("Thumbnail unavailable", e); }
        });
    }
    private void readMetadata(JSObject photo, Uri uri) {
    try (InputStream header = getContext().getContentResolver().openInputStream(uri)) {
        photo.put("xmpLayout", header == null ? "needs review" : XmpLayoutGuard.inspect(header));
    } catch (Exception e) { photo.put("xmpLayout", "needs review"); }
    try (InputStream in = getContext().getContentResolver().openInputStream(uri)) {
        if (in == null) throw new Exception("Unavailable");
        ExifInterface exif = new ExifInterface(in);
        photo.put("captureTime", exif.getAttribute(ExifInterface.TAG_DATETIME_ORIGINAL));
        photo.put("digitizedTime", exif.getAttribute(ExifInterface.TAG_DATETIME_DIGITIZED));
        photo.put("modifiedTime", exif.getAttribute(ExifInterface.TAG_DATETIME));
        String description = exif.getAttribute(ExifInterface.TAG_IMAGE_DESCRIPTION);
        if (description != null) photo.put("exifDescription", description);
        photo.put("exifDescriptionState", description == null ? "not found" : "reported");
        photo.put("cameraMake", exif.getAttribute(ExifInterface.TAG_MAKE));
        photo.put("cameraModel", exif.getAttribute(ExifInterface.TAG_MODEL));
        photo.put("imageWidth", exif.getAttributeInt(ExifInterface.TAG_IMAGE_WIDTH, 0));
        photo.put("imageHeight", exif.getAttributeInt(ExifInterface.TAG_IMAGE_LENGTH, 0));
        photo.put("subseconds", exif.getAttribute(ExifInterface.TAG_SUBSEC_TIME_ORIGINAL));
        photo.put("digitizedSubseconds", exif.getAttribute(ExifInterface.TAG_SUBSEC_TIME_DIGITIZED));
        photo.put("exifOffset", exif.getAttribute(ExifInterface.TAG_OFFSET_TIME_ORIGINAL));
        String xmp = null; boolean xmpReadable = true;
        try { xmp = XmpDescriptionReader.decode(exif.getAttributeBytes(ExifInterface.TAG_XMP)); }
        catch (java.io.IOException unsupported) { xmpReadable = false; }
        XmpDescriptionReader.Result xmpDescription = XmpDescriptionReader.inspect(xmp, xmpReadable ? photo.getString("xmpLayout") : "needs review");
        photo.put("xmpDescriptionState", xmpDescription.state);
        if (xmpDescription.value != null) photo.put("xmpDescription", xmpDescription.value);
        photo.put("xmpDescriptionAlternatives", xmpDescription.alternatives);
        ProvenanceReader.Result provenance = ProvenanceReader.inspect(xmp);
        photo.put("provenance", !xmpReadable || "needs review".equals(photo.getString("xmpLayout")) ? "invalid" : provenance.state);
        if (provenance.baseline != null) photo.put("embeddedBaseline", provenance.baseline);
        if (provenance.subseconds != null) photo.put("embeddedSubseconds", provenance.subseconds);
        if (provenance.originalOffset != null) photo.put("embeddedOriginalOffset", provenance.originalOffset);
        if (provenance.originalFileName != null) photo.put("embeddedOriginalFileName", provenance.originalFileName);
        if (provenance.initialJobId != null) photo.put("embeddedInitialJobId", provenance.initialJobId);
        if (provenance.lastAppliedJobId != null) photo.put("embeddedLastAppliedJobId", provenance.lastAppliedJobId);
        if (provenance.lastAppliedZone != null) photo.put("embeddedLastAppliedZone", provenance.lastAppliedZone);
        if (provenance.lastAppliedOffset != null) photo.put("embeddedLastAppliedOffset", provenance.lastAppliedOffset);
        double[] location = exif.getLatLong();
        if (location != null && Double.isFinite(location[0]) && Double.isFinite(location[1]) && Math.abs(location[0]) <= 90 && Math.abs(location[1]) <= 180) {
            JSObject gps = new JSObject(); gps.put("latitude", location[0]); gps.put("longitude", location[1]); photo.put("gps", gps);
        } else if (exif.getAttribute(ExifInterface.TAG_GPS_LATITUDE) != null || exif.getAttribute(ExifInterface.TAG_GPS_LONGITUDE) != null || exif.getAttribute(ExifInterface.TAG_GPS_LATITUDE_REF) != null || exif.getAttribute(ExifInterface.TAG_GPS_LONGITUDE_REF) != null) photo.put("gpsWarning", "Existing GPS coordinates are incomplete or invalid");
        photo.put("metadataStatus", "needs review");
    } catch (Exception e) { photo.put("metadataStatus", "unreadable"); photo.put("exifDescriptionState", "unreadable"); photo.put("xmpDescriptionState", "unreadable"); }
    }
    @PluginMethod public void choosePhotos(PluginCall call) {
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("image/jpeg");
        intent.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
        getContext().getSharedPreferences("photo-picker", android.content.Context.MODE_PRIVATE).edit().putBoolean("pending", true).commit();
        startActivityForResult(call, intent, "photosSelected");
    }
    @ActivityCallback private void photosSelected(PluginCall call, ActivityResult result) {
        acceptPhotoResult(call, result.getResultCode(), result.getData());
    }
    void acceptPhotoResult(PluginCall call, int resultCode, Intent data) {
        android.content.SharedPreferences prefs = getContext().getSharedPreferences("photo-picker", android.content.Context.MODE_PRIVATE);
        if (!prefs.getBoolean("pending", false)) return;
        prefs.edit().putBoolean("pending", false).commit();
        boolean recovered = call == null || PluginCall.CALLBACK_ID_DANGLING.equals(call.getCallbackId());
        if (resultCode != Activity.RESULT_OK || data == null) { if (!recovered) call.reject("Photo selection cancelled"); return; }
        List<Uri> uris = new ArrayList<>();
        android.content.ClipData clip = data.getClipData();
        if (clip != null) for (int i = 0; i < clip.getItemCount(); i++) {
            Uri uri = clip.getItemAt(i).getUri(); if (uri != null && !uris.contains(uri)) uris.add(uri);
        }
        if (data.getData() != null && !uris.contains(data.getData())) uris.add(data.getData());
        if (uris.isEmpty() || uris.size() > 10000) { if (!recovered) call.reject("Choose between 1 and 10,000 JPEG photos"); return; }
        int granted = data.getFlags() & (Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
        scanSelected(call, uris, true, recovered, granted);
    }
    private java.util.Set<String> persistedPhotoUris() {
        java.util.Set<String> result = new java.util.HashSet<>();
        for (android.content.UriPermission permission : getContext().getContentResolver().getPersistedUriPermissions()) {
            if (permission.isReadPermission()) result.add(permission.getUri().toString());
        }
        return result;
    }
    private int persistedFlags(Uri uri) {
        for (android.content.UriPermission permission : getContext().getContentResolver().getPersistedUriPermissions()) {
            if (permission.getUri().equals(uri)) return (permission.isReadPermission() ? Intent.FLAG_GRANT_READ_URI_PERMISSION : 0)
                | (permission.isWritePermission() ? Intent.FLAG_GRANT_WRITE_URI_PERMISSION : 0);
        }
        return 0;
    }
    private void releasePersisted(Uri uri, int flags) {
        if (flags == 0) return;
        try { getContext().getContentResolver().releasePersistableUriPermission(uri, flags); }
        catch (SecurityException ignored) { /* Permission was already removed. */ }
    }
    private void scanSelected(PluginCall call, List<Uri> uris, boolean takePermission, boolean recovered, int grantedFlags) {
        new Thread(() -> {
            try {
                JSArray photos = new JSArray(); int skipped = 0, noGrant = 0, unavailable = 0, unsupported = 0;
                List<Uri> accepted = new ArrayList<>();
                java.util.Set<String> saved = persistedPhotoUris();
                Map<String, Integer> initialFlags = new HashMap<>();
                for (Uri uri : uris) initialFlags.put(uri.toString(), persistedFlags(uri));
                for (Uri uri : uris) {
                    try {
                    if (!"content".equals(uri.getScheme())) { skipped++; unsupported++; continue; }
                    if (!takePermission && !saved.contains(uri.toString())) { skipped++; noGrant++; continue; }
                    String name = null; long size = -1, modified = -1;
                    try (Cursor c = getContext().getContentResolver().query(uri, null, null, null, null)) {
                        if (c == null || !c.moveToFirst()) { skipped++; unavailable++; continue; }
                        else {
                            int n = c.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME), s = c.getColumnIndex(android.provider.OpenableColumns.SIZE), m = c.getColumnIndex(DocumentsContract.Document.COLUMN_LAST_MODIFIED);
                            if (n >= 0 && !c.isNull(n)) name = c.getString(n);
                            if (s >= 0 && !c.isNull(s)) size = c.getLong(s);
                            if (m >= 0 && !c.isNull(m)) modified = c.getLong(m);
                            if (modified < 0 && "media".equals(uri.getAuthority())) {
                                int seconds = c.getColumnIndex(android.provider.MediaStore.MediaColumns.DATE_MODIFIED);
                                if (seconds >= 0 && !c.isNull(seconds)) { long value = c.getLong(seconds); if (value >= 0 && value <= Long.MAX_VALUE / 1000) modified = value * 1000; }
                            }
                        }
                    }
                    String mime = getContext().getContentResolver().getType(uri);
                    if (name == null) name = "photo-" + (photos.length() + 1) + ".jpg";
                    if (!name.toLowerCase(Locale.ROOT).matches(".*\\.jpe?g$") && !"image/jpeg".equalsIgnoreCase(mime)) { skipped++; unsupported++; continue; }
                    JSObject photo = new JSObject(); photo.put("name", name); photo.put("uri", uri.toString()); photo.put("size", size); photo.put("modified", modified);
                    photo.put("companion", "not checked for individually selected photos"); photo.put("history", "unchecked");
                    readMetadata(photo, uri); photos.put(photo); accepted.add(uri);
                    if (takePermission) {
                        int flags = grantedFlags & (Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
                        try { if ((flags & Intent.FLAG_GRANT_READ_URI_PERMISSION) != 0) getContext().getContentResolver().takePersistableUriPermission(uri, flags); }
                        catch (RuntimeException ignored) {
                            // Some providers allow persistence of read access only.
                            try { if ((flags & Intent.FLAG_GRANT_READ_URI_PERMISSION) != 0) getContext().getContentResolver().takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION); }
                            catch (RuntimeException permissionUnavailable) { /* Temporary access only. */ }
                        }
                    }
                    } catch (SecurityException ignored) { skipped++; noGrant++; }
                    catch (Exception ignored) { skipped++; unavailable++; }
                }
                saved = persistedPhotoUris();
                boolean persisted = !accepted.isEmpty();
                for (Uri uri : accepted) if (!saved.contains(uri.toString())) persisted = false;
                if (takePermission && !persisted) {
                    // Do not leave newly granted access behind when the full
                    // selection cannot be resumed; preserve older grants.
                    for (Uri uri : accepted) releasePersisted(uri, persistedFlags(uri) & ~initialFlags.get(uri.toString()));
                }
                JSObject response = new JSObject(); response.put("photos", photos); response.put("skipped", skipped); response.put("persisted", persisted);
                JSObject skippedReasons = new JSObject(); skippedReasons.put("access", noGrant); skippedReasons.put("unavailable", unavailable); skippedReasons.put("unsupported", unsupported); response.put("skippedReasons", skippedReasons);
                if (recovered) notifyListeners("photoSelectionRecovered", response, true); else call.resolve(response);
            } catch (Exception e) {
                if (recovered) { JSObject error = new JSObject(); error.put("error", "Could not read the selected photos"); notifyListeners("photoSelectionRecovered", error, true); }
                else call.reject("Could not read the selected photos", e);
            }
        }).start();
    }
    private List<Uri> requestedPhotoUris(PluginCall call) throws Exception {
        JSArray values = call.getArray("uris");
        if (values == null || values.length() < 1 || values.length() > 10000) throw new Exception("Invalid photo list");
        List<Uri> uris = new ArrayList<>();
        for (int i = 0; i < values.length(); i++) {
            String value = values.getString(i);
            if (value == null || !value.startsWith("content://")) throw new Exception("Invalid photo URI");
            Uri uri = Uri.parse(value); if (!uris.contains(uri)) uris.add(uri);
        }
        return uris;
    }
    @PluginMethod public void resumePhotos(PluginCall call) {
        try { scanSelected(call, requestedPhotoUris(call), false, false, 0); }
        catch (Exception e) { call.reject("Invalid saved photo selection", e); }
    }
    @PluginMethod public void forgetPhotos(PluginCall call) {
        try {
            for (Uri uri : requestedPhotoUris(call)) {
                releasePersisted(uri, persistedFlags(uri));
            }
            call.resolve();
        } catch (Exception e) { call.reject("Could not release saved photo access", e); }
    }
    @PluginMethod public void chooseFolder(PluginCall call) {
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
        startActivityForResult(call, intent, "folderSelected");
    }
    private static final class Item {
        String name, id; long size, modified;
        Item(String n, String i, long s, long m) { name=n; id=i; size=s; modified=m; }
    }
    @ActivityCallback private void folderSelected(PluginCall call, ActivityResult result) {
        if (call == null) return;
        if (result.getResultCode() != Activity.RESULT_OK || result.getData() == null || result.getData().getData() == null) { call.reject("Folder selection cancelled"); return; }
        Uri tree = result.getData().getData();
        try { if (!DocumentsContract.getTreeDocumentId(tree).toLowerCase(Locale.ROOT).startsWith("primary:")) { call.reject("Choose a folder on internal shared storage"); return; } }
        catch (Exception e) { call.reject("Unsupported folder"); return; }
        boolean persisted = false;
        int flags = result.getData().getFlags() & (Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
        try { if ((flags & Intent.FLAG_GRANT_READ_URI_PERMISSION) != 0) getContext().getContentResolver().takePersistableUriPermission(tree, flags); persisted = (persistedFlags(tree) & Intent.FLAG_GRANT_READ_URI_PERMISSION) != 0; }
        catch (SecurityException ignored) {
            try { if ((flags & Intent.FLAG_GRANT_READ_URI_PERMISSION) != 0) getContext().getContentResolver().takePersistableUriPermission(tree, Intent.FLAG_GRANT_READ_URI_PERMISSION); persisted = (persistedFlags(tree) & Intent.FLAG_GRANT_READ_URI_PERMISSION) != 0; }
            catch (SecurityException unavailable) { /* Temporary access only. */ }
        }
        scanTree(call, tree, persisted);
    }
    @PluginMethod public void resumeFolder(PluginCall call) {
        String uri = call.getString("uri");
        if (uri == null || !uri.startsWith("content://")) { call.reject("Invalid folder"); return; }
        scanTree(call, Uri.parse(uri), true);
    }
    @PluginMethod public void forgetFolder(PluginCall call) {
        String uri = call.getString("uri");
        if (uri == null || !uri.startsWith("content://")) { call.reject("Invalid folder"); return; }
        Uri tree = Uri.parse(uri);
        releasePersisted(tree, persistedFlags(tree));
        call.resolve();
    }
    private void scanTree(PluginCall call, Uri tree, boolean persisted) {
        String treeId;
        try { treeId = DocumentsContract.getTreeDocumentId(tree); }
        catch (Exception e) { call.reject("Unsupported folder"); return; }
        if (!treeId.toLowerCase(Locale.ROOT).startsWith("primary:")) { call.reject("Choose a folder on internal shared storage"); return; }
        new Thread(() -> {
            try {
                Uri children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, treeId);
                String[] cols = { DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME, DocumentsContract.Document.COLUMN_SIZE, DocumentsContract.Document.COLUMN_LAST_MODIFIED, DocumentsContract.Document.COLUMN_MIME_TYPE };
                List<Item> items = new ArrayList<>();
                JSArray occupiedNames = new JSArray();
                try (Cursor c = getContext().getContentResolver().query(children, cols, null, null, null)) {
                    if (c == null) throw new Exception("Could not read folder");
                    while (c.moveToNext()) {
                        String name = c.getString(1), id = c.getString(0);
                        if (name != null) occupiedNames.put(name);
                        if (DocumentsContract.Document.MIME_TYPE_DIR.equals(c.getString(4))) continue;
                        if (name != null && id != null) items.add(new Item(name, id, c.isNull(2) ? -1 : c.getLong(2), c.isNull(3) ? -1 : c.getLong(3)));
                    }
                }
                Map<String, Integer> rawCounts = new HashMap<>(), jpegCounts = new HashMap<>();
                Map<String, String> rawNames = new HashMap<>(), rawIds = new HashMap<>();
                for (Item candidate : items) {
                    int dot = candidate.name.lastIndexOf('.');
                    if (dot < 0) continue;
                    String extension = candidate.name.substring(dot).toLowerCase(Locale.ROOT);
                    String stemKey = candidate.name.substring(0, dot).toLowerCase(Locale.ROOT);
                    Map<String, Integer> counts = extension.equals(".orf") ? rawCounts : (extension.equals(".jpg") || extension.equals(".jpeg")) ? jpegCounts : null;
                    if (counts != null) counts.put(stemKey, counts.containsKey(stemKey) ? counts.get(stemKey) + 1 : 1);
                    if (extension.equals(".orf")) { rawNames.put(stemKey, candidate.name); rawIds.put(stemKey, candidate.id); }
                }
                List<String> orphanRaws = new ArrayList<>();
                for (Item candidate : items) {
                    int dot = candidate.name.lastIndexOf('.');
                    if (dot < 0 || !candidate.name.substring(dot).equalsIgnoreCase(".orf")) continue;
                    if (!jpegCounts.containsKey(candidate.name.substring(0, dot).toLowerCase(Locale.ROOT))) orphanRaws.add(candidate.name);
                }
                java.util.Collections.sort(orphanRaws, String.CASE_INSENSITIVE_ORDER);
                List<Item> jpegItems = new ArrayList<>();
                for (Item item : items) {
                    String lower = item.name.toLowerCase(Locale.ROOT);
                    if (lower.endsWith(".jpg") || lower.endsWith(".jpeg")) jpegItems.add(item);
                }
                JSObject[] scannedPhotos = new JSObject[jpegItems.size()];
                int threads = Math.min(4, Math.max(1, Runtime.getRuntime().availableProcessors()));
                java.util.concurrent.ExecutorService scanPool = java.util.concurrent.Executors.newFixedThreadPool(threads);
                try {
                    List<java.util.concurrent.Future<?>> tasks = new ArrayList<>(jpegItems.size());
                    for (int idx = 0; idx < jpegItems.size(); idx++) {
                        final int index = idx;
                        final Item item = jpegItems.get(idx);
                        tasks.add(scanPool.submit(() -> {
                            Uri uri = DocumentsContract.buildDocumentUriUsingTree(tree, item.id);
                            JSObject photo = new JSObject(); photo.put("name", item.name); photo.put("uri", uri.toString()); photo.put("size", item.size); photo.put("modified", item.modified);
                            String stem = item.name.substring(0, item.name.lastIndexOf('.')).toLowerCase(Locale.ROOT);
                            int matches = rawCounts.containsKey(stem) ? rawCounts.get(stem) : 0;
                            int matchingJpegs = jpegCounts.containsKey(stem) ? jpegCounts.get(stem) : 0;
                            photo.put("companion", matches == 0 ? "none found" : matches == 1 && matchingJpegs == 1 ? "ORF candidate" : "ambiguous ORF");
                            if (matches == 1 && matchingJpegs == 1) {
                                photo.put("companionName", rawNames.get(stem));
                                String rawId = rawIds.get(stem);
                                if (rawId != null) photo.put("companionUri", DocumentsContract.buildDocumentUriUsingTree(tree, rawId).toString());
                            }
                            photo.put("history", "unchecked");
                            readMetadata(photo, uri);
                            scannedPhotos[index] = photo;
                        }));
                    }
                    for (java.util.concurrent.Future<?> task : tasks) task.get();
                } finally {
                    scanPool.shutdownNow();
                }
                JSArray photos = new JSArray();
                for (JSObject photo : scannedPhotos) if (photo != null) photos.put(photo);
                JSArray orphans = new JSArray(); for (String name : orphanRaws) orphans.put(name);
                JSObject response = new JSObject(); response.put("photos", photos); response.put("orphanRaws", orphans); response.put("occupiedNames", occupiedNames); response.put("folder", treeId); response.put("folderUri", tree.toString()); response.put("persisted", persisted); call.resolve(response);
            } catch (Exception e) { call.reject("Could not scan the folder. Check that it is available and choose it again.", e); }
        }).start();
    }
    private SafRenameManager renameManager() throws IOException {
        Path dir = getContext().getFilesDir().toPath().resolve("rename-history");
        return new SafRenameManager(dir, SafRenameManager.androidFolderOps(getContext()));
    }
    private static JSObject renameRecordJson(SafRenameManager.BatchRecord record) {
        JSObject obj = new JSObject();
        obj.put("renameId", record.renameId);
        obj.put("createdAt", record.createdAt);
        obj.put("folderUri", record.folderUri);
        obj.put("status", record.status);
        JSArray arr = new JSArray();
        for (SafRenameManager.RecordItem item : record.items) {
            JSObject row = new JSObject();
            if (item.reviewId != null) row.put("reviewId", item.reviewId);
            row.put("originalJpegName", item.originalJpegName);
            row.put("targetJpegName", item.targetJpegName);
            if (item.actualJpegName != null) row.put("actualJpegName", item.actualJpegName);
            if (item.originalJpegUri != null) row.put("originalJpegUri", item.originalJpegUri);
            if (item.newJpegUri != null) row.put("newJpegUri", item.newJpegUri);
            if (item.originalOrfName != null) row.put("originalOrfName", item.originalOrfName);
            if (item.targetOrfName != null) row.put("targetOrfName", item.targetOrfName);
            if (item.actualOrfName != null) row.put("actualOrfName", item.actualOrfName);
            if (item.originalOrfUri != null) row.put("originalOrfUri", item.originalOrfUri);
            if (item.newOrfUri != null) row.put("newOrfUri", item.newOrfUri);
            row.put("status", item.status);
            if (item.reason != null) row.put("reason", item.reason);
            row.put("reverted", item.reverted);
            if (item.revertNote != null) row.put("revertNote", item.revertNote);
            arr.put(row);
        }
        obj.put("items", arr);
        return obj;
    }
    @PluginMethod public void applyFolderRenames(PluginCall call) {
        String reason = OriginalPhotoEditing.unavailableReason(Build.VERSION.SDK_INT, BuildConfig.WRITE_ACCEPTANCE);
        if (reason != null) { call.reject(reason); return; }
        if (!Boolean.TRUE.equals(call.getBoolean("confirmed"))) { call.reject("Confirm renaming before changing filenames"); return; }
        String folderUri = call.getString("folderUri");
        JSArray rawItems = call.getArray("items");
        if (folderUri == null || !folderUri.startsWith("content://") || rawItems == null || rawItems.length() == 0) {
            call.reject("Select an internal folder with planned renames"); return;
        }
        synchronized (draftLock) {
            if (draftThread != null) { call.reject("Another draft or rename operation is already running"); return; }
            draftThread = new Thread(() -> {
                try {
                    List<SafRenameManager.RenameRequest> requests = new ArrayList<>();
                    for (int i = 0; i < rawItems.length(); i++) {
                        JSONObject row = rawItems.getJSONObject(i);
                        String compName = row.isNull("originalOrfName") ? null : row.optString("originalOrfName", null);
                        String compUri = row.isNull("companionUri") ? null : row.optString("companionUri", null);
                        String targetOrf = row.isNull("targetOrfName") ? null : row.optString("targetOrfName", null);
                        String revId = row.isNull("reviewId") ? null : row.optString("reviewId", null);
                        requests.add(new SafRenameManager.RenameRequest(
                            revId,
                            row.optString("jpegUri", ""),
                            row.optString("originalJpegName", ""),
                            row.optString("targetJpegName", ""),
                            compUri,
                            compName,
                            targetOrf
                        ));
                    }
                    Path root = getContext().getFilesDir().toPath().resolve("private-draft-reviews");
                    EditJournalStore journals = new EditJournalStore(root.resolve("journals"));
                    SafRenameManager.BatchRecord record;
                    try (EditJournalStore.OperationGuard operation = journals.acquireOperation()) {
                        journals.requireNoTimestampEvidence(operation);
                        AndroidBatchWorkflow workflow = new AndroidBatchWorkflow(getContext(), root);
                        List<SafRenameManager.RenameRequest> checked = new ArrayList<>();
                        for (SafRenameManager.RenameRequest request : requests) {
                            String expected = workflow.expectedRenameDigest(operation, request.reviewId, request.jpegUri, request.originalJpegName);
                            checked.add(new SafRenameManager.RenameRequest(request.reviewId, request.jpegUri, request.originalJpegName,
                                request.targetJpegName, request.companionUri, request.originalOrfName, request.targetOrfName, expected));
                        }
                        record = renameManager().applyBatch(folderUri, checked);
                    }
                    JSObject response = renameRecordJson(record);
                    releaseDraftThread(); call.resolve(response);
                } catch (InterruptedException cancelled) {
                    releaseDraftThread(); call.reject("Renaming cancelled");
                } catch (Exception failed) {
                    releaseDraftThread(); call.reject("Could not rename files: " + (failed.getMessage() == null ? "check folder access and try again" : failed.getMessage()));
                } finally { releaseDraftThread(); }
            });
            draftThread.start();
        }
    }
    @PluginMethod public void listRenameHistory(PluginCall call) {
        new Thread(() -> {
            try {
                List<SafRenameManager.BatchRecord> records = renameManager().listHistory();
                JSArray array = new JSArray();
                for (SafRenameManager.BatchRecord record : records) array.put(renameRecordJson(record));
                JSObject response = new JSObject(); response.put("records", array);
                call.resolve(response);
            } catch (Exception failed) {
                call.reject("Could not read rename history");
            }
        }).start();
    }
    @PluginMethod public void revertRenameBatch(PluginCall call) {
        String reason = OriginalPhotoEditing.unavailableReason(Build.VERSION.SDK_INT, BuildConfig.WRITE_ACCEPTANCE);
        if (reason != null) { call.reject(reason); return; }
        if (!Boolean.TRUE.equals(call.getBoolean("confirmed"))) { call.reject("Confirm revert before restoring filenames"); return; }
        String renameId = call.getString("renameId");
        synchronized (draftLock) {
            if (draftThread != null) { call.reject("Another draft or rename operation is already running"); return; }
            draftThread = new Thread(() -> {
                try {
                    Path root = getContext().getFilesDir().toPath().resolve("private-draft-reviews");
                    EditJournalStore journals = new EditJournalStore(root.resolve("journals"));
                    SafRenameManager.BatchRecord record;
                    try (EditJournalStore.OperationGuard operation = journals.acquireOperation()) {
                        journals.requireNoTimestampEvidence(operation);
                        record = renameManager().revertBatch(renameId);
                    }
                    JSObject response = renameRecordJson(record);
                    releaseDraftThread(); call.resolve(response);
                } catch (Exception failed) {
                    releaseDraftThread(); call.reject("Could not revert renames: " + (failed.getMessage() == null ? "check folder access and try again" : failed.getMessage()));
                } finally { releaseDraftThread(); }
            });
            draftThread.start();
        }
    }
}
