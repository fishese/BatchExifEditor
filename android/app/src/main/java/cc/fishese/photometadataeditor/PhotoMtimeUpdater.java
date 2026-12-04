package cc.fishese.photometadataeditor;

import android.content.Context;
import android.database.Cursor;
import android.media.MediaScannerConnection;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.os.ParcelFileDescriptor;
import android.provider.DocumentsContract;
import android.provider.MediaStore;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructStat;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.FileTime;

/**
 * Best-effort, readback-verified file modification time updater for confirmed JPEG writes.
 * Never alters file bytes and never fails an already-committed EXIF edit.
 */
final class PhotoMtimeUpdater {
    enum Result { UPDATED, UNCHANGED, UNAVAILABLE }

    private static final long MAX_EPOCH_MILLIS = (long) Integer.MAX_VALUE * 1000 + 999;

    interface Ops {
        Result trySourceDescriptor(String sourceUri, long expectedSize, String expectedSha256, long targetMillis) throws Exception;
        Result tryMediaStoreDescriptor(String sourceUri, long expectedSize, String expectedSha256, long targetMillis) throws Exception;
        Result tryPrimaryPath(String sourceUri, String expectedName, long expectedSize, String expectedSha256, long targetMillis) throws Exception;
    }

    private PhotoMtimeUpdater() {}

    static Result update(Context context, String sourceUri, String expectedName, long expectedSize,
                         String expectedSha256, CaptureTimePlan confirmedTime) {
        if (context == null || confirmedTime == null || Build.VERSION.SDK_INT < 29 || !BuildConfig.WRITE_ACCEPTANCE) {
            return Result.UNAVAILABLE;
        }
        return updateWithOps(androidOps(context), sourceUri, expectedName, expectedSize, expectedSha256, confirmedTime.epochMillis);
    }

    static Result updateWithOps(Ops ops, String sourceUri, String expectedName, long expectedSize,
                                String expectedSha256, long targetMillis) {
        if (ops == null || sourceUri == null || !sourceUri.startsWith("content://")
            || expectedSize < 2 || expectedSha256 == null || !expectedSha256.matches("[a-f0-9]{64}")
            || targetMillis < 0 || targetMillis > MAX_EPOCH_MILLIS) {
            return Result.UNAVAILABLE;
        }
        try {
            Result r1 = ops.trySourceDescriptor(sourceUri, expectedSize, expectedSha256, targetMillis);
            if (r1 == Result.UPDATED || r1 == Result.UNCHANGED) return r1;
        } catch (Exception ignored) { /* Try MediaStore writable descriptor next. */ }

        try {
            Result r2 = ops.tryMediaStoreDescriptor(sourceUri, expectedSize, expectedSha256, targetMillis);
            if (r2 == Result.UPDATED || r2 == Result.UNCHANGED) return r2;
        } catch (Exception ignored) { /* Try verified direct primary path next. */ }

        try {
            Result r3 = ops.tryPrimaryPath(sourceUri, expectedName, expectedSize, expectedSha256, targetMillis);
            if (r3 == Result.UPDATED || r3 == Result.UNCHANGED) return r3;
        } catch (Exception ignored) { /* Storage provider denied mtime updates. */ }

        return Result.UNAVAILABLE;
    }

    static void scanPrimaryPath(Context context, String sourceUri) {
        try {
            File target = resolvePrimaryFile(context, Uri.parse(sourceUri));
            if (target != null) {
                MediaScannerConnection.scanFile(context.getApplicationContext(), new String[]{ target.getPath() }, new String[]{ "image/jpeg" }, null);
            }
        } catch (Exception ignored) { /* Best-effort gallery refresh. */ }
    }

    private static Ops androidOps(Context context) {
        Context app = context.getApplicationContext();
        return new Ops() {
            @Override public Result trySourceDescriptor(String sourceUri, long expectedSize, String expectedSha256, long targetMillis) throws Exception {
                return applyViaDescriptor(app, Uri.parse(sourceUri), expectedSize, expectedSha256, targetMillis);
            }

            @Override public Result tryMediaStoreDescriptor(String sourceUri, long expectedSize, String expectedSha256, long targetMillis) throws Exception {
                Uri parsed = Uri.parse(sourceUri);
                if ("media".equals(parsed.getAuthority())) return Result.UNAVAILABLE;
                Uri mediaUri = MediaStore.getMediaUri(app, parsed);
                if (mediaUri == null) return Result.UNAVAILABLE;
                return applyViaDescriptor(app, mediaUri, expectedSize, expectedSha256, targetMillis);
            }

            @Override public Result tryPrimaryPath(String sourceUri, String expectedName, long expectedSize, String expectedSha256, long targetMillis) throws Exception {
                File file = resolvePrimaryFile(app, Uri.parse(sourceUri));
                if (file == null || (expectedName != null && !expectedName.equals(file.getName()))) return Result.UNAVAILABLE;
                Path path = file.toPath();
                if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) || Files.size(path) != expectedSize) return Result.UNAVAILABLE;
                try (InputStream in = Files.newInputStream(path, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
                    if (!expectedSha256.equals(OriginalStreamDigest.read(in, expectedSize))) return Result.UNAVAILABLE;
                }
                long currentSec = Files.getLastModifiedTime(path, LinkOption.NOFOLLOW_LINKS).toMillis() / 1000;
                long targetSec = targetMillis / 1000;
                if (currentSec == targetSec) return Result.UNCHANGED;
                Files.setLastModifiedTime(path, FileTime.fromMillis(targetMillis));
                long readbackSec = Files.getLastModifiedTime(path, LinkOption.NOFOLLOW_LINKS).toMillis() / 1000;
                if (readbackSec != targetSec || Files.size(path) != expectedSize) return Result.UNAVAILABLE;
                try (InputStream in = Files.newInputStream(path, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
                    if (!expectedSha256.equals(OriginalStreamDigest.read(in, expectedSize))) return Result.UNAVAILABLE;
                }
                return Result.UPDATED;
            }
        };
    }

    private static Result applyViaDescriptor(Context context, Uri uri, long expectedSize, String expectedSha256, long targetMillis) throws Exception {
        try (ParcelFileDescriptor pfd = context.getContentResolver().openFileDescriptor(uri, "rw")) {
            if (pfd == null) return Result.UNAVAILABLE;
            StructStat stat = Os.fstat(pfd.getFileDescriptor());
            if (!OsConstants.S_ISREG(stat.st_mode) || stat.st_ino == 0 || stat.st_size != expectedSize) {
                return Result.UNAVAILABLE;
            }
            DocumentPhotoSource.FileIdentity identity = new DocumentPhotoSource.FileIdentity(stat.st_dev, stat.st_ino);
            JpegModificationTime.Result applied = JpegModificationTime.applyConfirmedWrite(
                pfd, identity, expectedSize, expectedSha256, targetMillis);
            return applied == JpegModificationTime.Result.UNCHANGED ? Result.UNCHANGED : Result.UPDATED;
        }
    }

    private static File resolvePrimaryFile(Context context, Uri uri) throws IOException {
        File base = Environment.getExternalStorageDirectory().getCanonicalFile();
        String rel = null;
        if ("com.android.externalstorage.documents".equals(uri.getAuthority())) {
            String docId = DocumentsContract.getDocumentId(uri);
            if (docId != null && docId.startsWith("primary:")) rel = docId.substring("primary:".length());
        } else {
            Uri media = "media".equals(uri.getAuthority()) ? uri : MediaStore.getMediaUri(context, uri);
            if (media != null) {
                try (Cursor cursor = context.getContentResolver().query(media, new String[]{ MediaStore.MediaColumns.DATA }, null, null, null)) {
                    if (cursor != null && cursor.moveToFirst() && !cursor.isNull(0)) {
                        File candidate = new File(cursor.getString(0)).getCanonicalFile();
                        if (candidate.toPath().startsWith(base.toPath()) && !candidate.equals(base)) return candidate;
                    }
                }
            }
        }
        if (rel == null || rel.isEmpty()) return null;
        File candidate = new File(base, rel).getCanonicalFile();
        return candidate.toPath().startsWith(base.toPath()) && !candidate.equals(base) ? candidate : null;
    }
}
