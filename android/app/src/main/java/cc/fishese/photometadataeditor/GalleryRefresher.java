package cc.fishese.photometadataeditor;

import android.content.ContentUris;
import android.content.Context;
import android.database.Cursor;
import android.media.MediaScannerConnection;
import android.net.Uri;
import android.os.Environment;
import android.provider.MediaStore;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructStat;
import java.io.File;
import java.io.IOException;
import java.nio.file.Path;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/** Best-effort scan of the exact verified primary-storage photo; never changes photo bytes. */
final class GalleryRefresher {
    enum Result { SCANNED, UNAVAILABLE, TIMED_OUT }
    static Result refresh(Path root, EditJournalStore.OperationGuard operation, EditJournalStore.Guard photo,
                          Context context, BackupPlanStore.Plan plan, String expectedSha, long expectedSize)
        throws IOException, InterruptedException {
        return refresh(root, operation, photo, context, plan, expectedSha, expectedSize, reason -> {});
    }
    private static Result unavailable(java.util.function.Consumer<String> diagnostic, String reason) {
        diagnostic.accept(reason); return Result.UNAVAILABLE;
    }
    static Result refresh(Path root, EditJournalStore.OperationGuard operation, EditJournalStore.Guard photo,
                          Context context, BackupPlanStore.Plan plan, String expectedSha, long expectedSize,
                          java.util.function.Consumer<String> diagnostic) throws IOException, InterruptedException {
        if (diagnostic == null) throw new IllegalArgumentException("Missing diagnostic callback");
        if (context == null || plan == null || expectedSha == null || !expectedSha.matches("[a-f0-9]{64}") || expectedSize < 0)
            return unavailable(diagnostic, "invalid input");
        DraftPreparationCheck held = () -> EditJournalStore.requirePhotoOperation(root, plan.id, operation, photo);
        DraftPreparationCheck clear = () -> EditJournalStore.requireNoTimestampEvidence(root, plan.id, operation, photo);
        clear.check();
        EditJournalStore.syncForEffect(root, plan.id, operation, photo);
        Result result;
        try {
            result = refreshChecked(context, plan, expectedSha, expectedSize, diagnostic, held, clear);
        } catch (LegacyTimestampQuarantine.Blocked blocked) {
            throw blocked;
        } catch (InterruptedException cancelled) {
            throw cancelled;
        } catch (Exception failure) {
            held.check();
            return unavailable(diagnostic, "exception " + failure.getClass().getSimpleName());
        }
        held.check();
        return result;
    }

    private static Result refreshChecked(Context context, BackupPlanStore.Plan plan, String expectedSha, long expectedSize,
                                         java.util.function.Consumer<String> diagnostic, DraftPreparationCheck held,
                                         DraftPreparationCheck clear) throws Exception {
        ConfirmedBatchExecutor.Resolved resolved = new AndroidBatchSourceResolver(context).resolve(plan);
        held.check();
        if (!plan.sourceName.equals(resolved.source.name())) return unavailable(diagnostic, "name mismatch");
        held.check();
        try (OriginalBackupPreparer.Opened current = resolved.source.openOriginal()) {
            if (current == null || current.size() != expectedSize || current.stream() == null
                || !expectedSha.equals(OriginalStreamDigest.read(current.stream(), expectedSize))) return unavailable(diagnostic, "content mismatch");
        }
        held.check();
        Uri source = Uri.parse(plan.sourceUri);
        Uri media = "media".equals(source.getAuthority()) ? source : MediaStore.getMediaUri(context, source);
        if (media == null) return unavailable(diagnostic, "media URI unavailable");
        String path;
        held.check();
        try (Cursor cursor = context.getContentResolver().query(media, new String[]{MediaStore.MediaColumns.DATA}, null, null, null)) {
            if (cursor == null || !cursor.moveToFirst() || cursor.isNull(0)) return unavailable(diagnostic, "media path unavailable");
            path = cursor.getString(0);
            if (cursor.moveToNext()) return unavailable(diagnostic, "multiple media rows");
        }
        if (path == null || path.isEmpty()) return unavailable(diagnostic, "empty media path");
        held.check();
        File base = Environment.getExternalStorageDirectory().getCanonicalFile(), file = new File(path).getCanonicalFile();
        if (!file.toPath().startsWith(base.toPath()) || file.equals(base) || !plan.sourceName.equals(file.getName())) return unavailable(diagnostic, "path mismatch");
        StructStat stat = Os.stat(file.getPath());
        if (!OsConstants.S_ISREG(stat.st_mode) || stat.st_size != expectedSize) return unavailable(diagnostic, "file path size or type differs");
        // Android may expose the same file through different storage mounts with different
        // device/inode values. When they differ, independently verify the provider's exact
        // path against the already verified output bytes before asking the scanner to read it.
        if (!(stat.st_dev + ":" + stat.st_ino).equals(resolved.physicalIdentity)) {
            held.check();
            try (java.io.InputStream pathBytes = java.nio.file.Files.newInputStream(file.toPath())) {
                if (!expectedSha.equals(OriginalStreamDigest.read(pathBytes, expectedSize))) return unavailable(diagnostic, "file path bytes differ");
            }
        }
        long expectedMediaId = ContentUris.parseId(media);
        CountDownLatch done = new CountDownLatch(1); AtomicBoolean matched = new AtomicBoolean();
        clear.check();
        MediaScannerConnection.scanFile(context, new String[]{file.getPath()}, new String[]{"image/jpeg"}, (scannedPath, scannedUri) -> {
            try {
                if (file.getPath().equals(scannedPath) && scannedUri != null && "media".equals(scannedUri.getAuthority())
                    && MediaStore.VOLUME_EXTERNAL_PRIMARY.equals(MediaStore.getVolumeName(scannedUri))
                    && ContentUris.parseId(scannedUri) == expectedMediaId) matched.set(true);
            } catch (RuntimeException invalid) { /* Unverified scanner response. */ }
            finally { done.countDown(); }
        });
        if (!done.await(15, TimeUnit.SECONDS)) return Result.TIMED_OUT;
        return matched.get() ? Result.SCANNED : unavailable(diagnostic, "unmatched scanner response");
    }
}
