package cc.fishese.photometadataeditor;

import android.app.Activity;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.IBinder;
import androidx.core.app.NotificationCompat;
import com.getcapacitor.JSArray;
import com.getcapacitor.JSObject;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

/** In-process execution only. A recreated service can never reconstruct or replay a write request. */
public final class ConfirmedBatchService extends Service {
    private static final Object LOCK = new Object();
    private static final String CHANNEL = "confirmed-photo-edits", START = "confirmed-start", STOP = "confirmed-stop";
    private static final int NOTIFICATION = 4107;
    private static Session latest;
    private Session owned;
    private int ownedStartId;
    private static final class Session {
        final String launchId = java.util.UUID.randomUUID().toString();
        final String batchId, token;
        final boolean removeBackupAfterApply, updateFileMtime;
        final CompletableFuture<JSObject> completion = new CompletableFuture<>();
        volatile boolean stop, started, finished, timeout;
        volatile int completed, total;
        Session(String batchId, String token, boolean removeBackupAfterApply, boolean updateFileMtime) {
            this.batchId = batchId; this.token = token;
            this.removeBackupAfterApply = removeBackupAfterApply;
            this.updateFileMtime = updateFileMtime;
        }
    }
    static CompletableFuture<JSObject> startConfirmed(Activity activity, String batchId, String token) {
        return startConfirmed(activity, batchId, token, false, false);
    }
    static CompletableFuture<JSObject> startConfirmed(Activity activity, String batchId, String token, boolean removeBackupAfterApply) {
        return startConfirmed(activity, batchId, token, removeBackupAfterApply, false);
    }
    static CompletableFuture<JSObject> startConfirmed(Activity activity, String batchId, String token, boolean removeBackupAfterApply, boolean updateFileMtime) {
        OriginalPhotoEditing.requireAvailable(Build.VERSION.SDK_INT, BuildConfig.WRITE_ACCEPTANCE);
        if (!(activity instanceof MainActivity)
                || !((MainActivity) activity).isResumedForBatchStart()) throw new IllegalStateException("Visible confirmation required");
        Session session;
        synchronized (LOCK) {
            if (latest != null && !latest.finished) throw new IllegalStateException("An edit is already running");
            latest = session = new Session(batchId, token, removeBackupAfterApply, updateFileMtime);
        }
        try {
            // Only an unguessable, in-memory launch capability crosses the service boundary.
            activity.startForegroundService(new Intent(activity, ConfirmedBatchService.class).setAction(START).putExtra("launch", session.launchId));
        } catch (RuntimeException failed) {
            synchronized (LOCK) { session.finished = true; }
            session.completion.completeExceptionally(failed);
            throw failed;
        }
        return session.completion;
    }
    static void requestStop() { synchronized (LOCK) { if (latest != null && !latest.finished) latest.stop = true; } }
    static JSObject snapshot() {
        synchronized (LOCK) {
            JSObject result = new JSObject();
            result.put("running", latest != null && !latest.finished);
            if (latest != null) {
                result.put("sessionId", latest.launchId); result.put("batchId", latest.batchId);
                result.put("completed", latest.completed); result.put("total", latest.total);
                result.put("stopping", latest.stop); result.put("timedOut", latest.timeout);
            }
            return result;
        }
    }
    @Override public IBinder onBind(Intent intent) { return null; }
    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        boolean enabled = OriginalPhotoEditing.unavailableReason(Build.VERSION.SDK_INT, BuildConfig.WRITE_ACCEPTANCE) == null;
        Session session; boolean launch = false;
        synchronized (LOCK) {
            ownedStartId = startId;
            session = latest;
            boolean matching = intent != null && session != null && !session.finished
                && session.launchId.equals(intent.getStringExtra("launch"));
            if (enabled && matching && STOP.equals(intent.getAction())) session.stop = true;
            if (enabled && matching && START.equals(intent.getAction()) && !session.started) {
                session.started = true; owned = session; launch = true;
            }
        }
        if (!launch) {
            // An incoming startForegroundService command must be acknowledged even when its
            // opaque launch capability has expired. Never reconstruct work from that intent.
            if (owned != null && !owned.finished && !owned.timeout) {
                try { promote(notification()); }
                catch (RuntimeException unavailable) {
                    owned.stop = true; stopForeground(STOP_FOREGROUND_REMOVE); stopSelf(startId);
                }
            } else {
                try { promote(idleNotification()); }
                catch (RuntimeException unavailable) { /* Rejected startup must not run any work. */ }
                finally { stopForeground(STOP_FOREGROUND_REMOVE); stopSelf(startId); }
            }
            return START_NOT_STICKY;
        }
        try {
            promote(notification());
            new Thread(() -> execute(session), "confirmed-photo-edits").start();
        } catch (RuntimeException failed) { finish(session, null, failed); }
        return START_NOT_STICKY;
    }
    private void promote(Notification value) {
        getSystemService(NotificationManager.class).createNotificationChannel(new NotificationChannel(CHANNEL, "Photo edits", NotificationManager.IMPORTANCE_LOW));
        int type = Build.VERSION.SDK_INT >= 35 ? ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROCESSING : ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC;
        if (Build.VERSION.SDK_INT >= 29) startForeground(NOTIFICATION, value, type);
        else startForeground(NOTIFICATION, value);
    }
    private Notification idleNotification() {
        return new NotificationCompat.Builder(this, CHANNEL).setSmallIcon(R.drawable.ic_stat_photo_edit)
            .setContentTitle("Photo edit status").setContentText("No active confirmed edit. Check saved batches.")
            .setOnlyAlertOnce(true).build();
    }
    private static PhotoMtimeUpdater.Result recordMtime(MtimeOutcomeStore store, String batchId,
            AndroidBatchWorkflow workflow, EditJournalStore.OperationGuard operation, String reviewId,
            boolean noChange) throws Exception {
        store.record(batchId, reviewId, "STARTED");
        PhotoMtimeUpdater.Result result;
        try {
            result = workflow.updateCommittedMtime(operation, reviewId, noChange);
        } catch (InterruptedException interrupted) {
            throw interrupted; // STARTED remains an explicitly uncertain result.
        } catch (Exception unavailable) {
            result = PhotoMtimeUpdater.Result.UNAVAILABLE;
        }
        store.record(batchId, reviewId, result == PhotoMtimeUpdater.Result.UNAVAILABLE ? "UNVERIFIED" : result.name());
        return result;
    }

    private void execute(Session session) {
        JSObject response = null; Exception failure = null;
        try {
            OriginalPhotoEditing.requireAvailable(Build.VERSION.SDK_INT, BuildConfig.WRITE_ACCEPTANCE);
            Context context = getApplicationContext();
            Path root = context.getFilesDir().toPath().resolve("private-draft-reviews");
            AndroidBatchWorkflow workflow = new AndroidBatchWorkflow(context, root);
            // No confirmation or attempt is persisted until foreground promotion succeeded.
            if (session.stop) {
                response = new JSObject(); response.put("cancelled", true); response.put("items", new JSArray());
            } else {
                workflow.confirm(session.batchId, session.token);
                BatchHistory.Batch confirmed = workflow.history().inspect(session.batchId);
                session.total = confirmed.items.size();
                MtimeOutcomeStore mtimeStore = new MtimeOutcomeStore(context);
                if (session.updateFileMtime) mtimeStore.request(session.batchId, confirmed.items);
                updateNotification();
                Map<String, GalleryRefresher.Result> gallery = new HashMap<>();
                Map<String, Boolean> backupRemoved = new HashMap<>();
                Map<String, PhotoMtimeUpdater.Result> mtimeResults = new HashMap<>();
                ConfirmedBatchExecutor.Result result = workflow.execute(session.batchId, () -> session.stop, (operation, item) -> {
                    if (item.status == ConfirmedBatchExecutor.Status.COMMITTED || item.status == ConfirmedBatchExecutor.Status.ALREADY_COMMITTED) {
                        if (session.updateFileMtime && !Thread.currentThread().isInterrupted()) {
                            try { mtimeResults.put(item.reviewId, recordMtime(mtimeStore, session.batchId, workflow, operation, item.reviewId, false)); }
                            catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); mtimeResults.put(item.reviewId, PhotoMtimeUpdater.Result.UNAVAILABLE); }
                            catch (Exception unavailable) { mtimeResults.put(item.reviewId, PhotoMtimeUpdater.Result.UNAVAILABLE); }
                        }
                        try { gallery.put(item.reviewId, workflow.refreshCommitted(operation, item.reviewId)); }
                        catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); gallery.put(item.reviewId, GalleryRefresher.Result.UNAVAILABLE); }
                        catch (Exception unavailable) { gallery.put(item.reviewId, GalleryRefresher.Result.UNAVAILABLE); }
                        if (session.removeBackupAfterApply && !Thread.currentThread().isInterrupted()) {
                            try {
                                if (workflow.cleanupCommitted(operation, item.reviewId)) backupRemoved.put(item.reviewId, Boolean.TRUE);
                            } catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
                            catch (Exception unavailable) { /* Retain backup safely for manual cleanup if automatic cleanup could not verify. */ }
                        }
                    } else if (item.status == ConfirmedBatchExecutor.Status.NO_CHANGE && session.updateFileMtime && !Thread.currentThread().isInterrupted()) {
                        try { mtimeResults.put(item.reviewId, recordMtime(mtimeStore, session.batchId, workflow, operation, item.reviewId, true)); }
                        catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); mtimeResults.put(item.reviewId, PhotoMtimeUpdater.Result.UNAVAILABLE); }
                        catch (Exception unavailable) { mtimeResults.put(item.reviewId, PhotoMtimeUpdater.Result.UNAVAILABLE); }
                    }
                    session.completed++; updateNotification();
                });
                JSArray items = new JSArray();
                for (ConfirmedBatchExecutor.Item item : result.items) {
                    JSObject entry = new JSObject(); entry.put("reviewId", item.reviewId); entry.put("status", item.status.name());
                    if (item.reason != null) entry.put("reason", item.reason.name());
                    if (gallery.containsKey(item.reviewId)) entry.put("gallery", gallery.get(item.reviewId).name());
                    if (Boolean.TRUE.equals(backupRemoved.get(item.reviewId))) entry.put("backupRemoved", true);
                    if (mtimeResults.containsKey(item.reviewId)) entry.put("mtime", mtimeResults.get(item.reviewId).name());
                    items.put(entry);
                }
                response = new JSObject(); response.put("cancelled", result.cancelled); response.put("items", items);
            }
        } catch (ConfirmedBatchExecutor.PreflightStopped stopped) {
            JSObject detail = new JSObject(); detail.put("reviewId", stopped.reviewId); detail.put("reason", stopped.reason.name());
            response = new JSObject(); response.put("cancelled", false); response.put("items", new JSArray()); response.put("preflightStop", detail);
        } catch (Exception failed) { failure = failed; }
        final JSObject result = response; final Exception error = failure;
        new android.os.Handler(getMainLooper()).post(() -> finish(session, result, error));
    }
    private void finish(Session session, JSObject result, Exception failure) {
        stopForeground(STOP_FOREGROUND_REMOVE);
        stopSelf(ownedStartId);
        synchronized (LOCK) { session.finished = true; }
        if (failure == null) session.completion.complete(result);
        else session.completion.completeExceptionally(failure);
    }
    private Notification notification() {
        Session session = owned;
        PendingIntent open = PendingIntent.getActivity(this, 0, new Intent(this, MainActivity.class), PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        PendingIntent stop = PendingIntent.getService(this, 1, new Intent(this, ConfirmedBatchService.class).setAction(STOP).putExtra("launch", session.launchId), PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        return new NotificationCompat.Builder(this, CHANNEL).setSmallIcon(R.drawable.ic_stat_photo_edit)
            .setContentTitle("Editing reviewed photos")
            .setContentText(session.stop ? "Stopping after the current photo" : session.total == 0 ? "Checking reviewed photos" : "Finished " + session.completed + " of " + session.total + " photos")
            .setContentIntent(open).setOngoing(true).setOnlyAlertOnce(true)
            .setProgress(session.total, session.completed, session.total == 0)
            .addAction(0, "Stop after current photo", stop).build();
    }
    private void updateNotification() {
        // Notification denial does not prevent foreground execution; the in-app Stop remains available.
        if (owned == null || owned.finished || owned.timeout) return;
        try { getSystemService(NotificationManager.class).notify(NOTIFICATION, notification()); }
        catch (RuntimeException unavailable) { /* Existing journals and in-app progress remain authoritative. */ }
    }
    @Override public void onTimeout(int startId, int fgsType) {
        if (owned != null) { owned.timeout = true; owned.stop = true; }
        // Android requires immediate service shutdown. Never interrupt an in-flight photo write.
        // Its worker may finish cooperatively, or process death leaves the journal for explicit recovery.
        stopForeground(STOP_FOREGROUND_REMOVE); stopSelf();
    }
    @Override public void onDestroy() {
        if (owned != null && !owned.finished) owned.stop = true;
        super.onDestroy();
    }
}
