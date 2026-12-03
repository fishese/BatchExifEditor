package cc.fishese.photometadataeditor;

import android.Manifest;
import android.content.ContentResolver;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.os.ParcelFileDescriptor;
import android.os.Process;
import android.provider.MediaStore;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructStat;
import androidx.annotation.RequiresApi;
import java.io.File;
import java.io.FileDescriptor;
import java.io.IOException;
import java.io.InputStream;

/**
 * Opt-in disconnected, read-only eligibility probe. It never calls a timestamp syscall.
 * A successful return is temporary evidence only, not proof futimens works or authorization.
 * Provider opening/reading may itself affect atime or provider bookkeeping.
 */
@RequiresApi(30)
final class JpegMtimeCapability {
    private JpegMtimeCapability() {}
    private static class NativeLibrary {
        static { System.loadLibrary("pme_mtime"); }
        static void load() {}
    }
    private static native int inspectFilesystem(int fd);

    /**
     * Checks temporary descriptor eligibility. The reviewed stat must come from the same
     * independently verified JPEG as the plan. This result does not retain a descriptor or grant.
     */
    static void check(Context context, BackupPlanStore.Plan plan, StructStat reviewed) throws Exception {
        if (context == null || plan == null) throw new IllegalArgumentException("Missing timestamp review inputs");
        if (!BuildConfig.MTIME_PROTOTYPE || Build.VERSION.SDK_INT < 30) {
            throw new IOException("Timestamp capability probe unavailable");
        }
        Uri media = primaryImageUri(plan.sourceUri);
        requireReadAccess(context, media);
        requireWriteGrant(context, media);
        ContentResolver resolver = context.getContentResolver();
        File primaryRoot = Environment.getExternalStorageDirectory().getCanonicalFile();
        File path = currentPath(resolver, media, plan, primaryRoot);
        Uri original = MediaStore.setRequireOriginal(media);
        FileDescriptor held = openReadOnly(path);
        try (ParcelFileDescriptor source = resolver.openFileDescriptor(original, "r");
                ParcelFileDescriptor candidate = resolver.openFileDescriptor(media, "rw")) {
            FileDescriptor originalFd = requireDescriptor(source);
            FileDescriptor candidateFd = requireDescriptor(candidate);
            checkDescriptors(plan, reviewed, held, originalFd, candidateFd);

            requireWriteGrant(context, media);
            if (!path.equals(currentPath(resolver, media, plan, primaryRoot))) {
                throw new IOException("MediaStore photo path changed");
            }
            FileDescriptor reopened = openReadOnly(path);
            try (ParcelFileDescriptor freshOriginal = resolver.openFileDescriptor(original, "r");
                    ParcelFileDescriptor freshUpdate = resolver.openFileDescriptor(media, "rw")) {
                checkDescriptors(plan, reviewed, reopened, requireDescriptor(freshOriginal),
                    requireDescriptor(freshUpdate));
                checkDescriptors(plan, reviewed, held, originalFd, candidateFd);
            } finally {
                Os.close(reopened);
            }
            requireWriteGrant(context, media);
            if (!path.equals(currentPath(resolver, media, plan, primaryRoot))) {
                throw new IOException("MediaStore photo path changed");
            }
        } finally {
            Os.close(held);
        }
    }

    /** Positional full reads verify the JPEG bytes on each handle. */
    static void checkDescriptors(BackupPlanStore.Plan plan, StructStat reviewed, FileDescriptor held,
                                 FileDescriptor original, FileDescriptor update) throws Exception {
        if (plan == null || reviewed == null || held == null || original == null || update == null) {
            throw new IllegalArgumentException("Missing timestamp descriptor evidence");
        }
        if (plan.modified % 1000 != 0 || reviewed.st_mtim == null
                || reviewed.st_mtim.tv_sec != plan.modified / 1000) {
            throw new IOException("Reviewed JPEG time differs from the original plan");
        }
        JpegMtimeEvidence.check(state(reviewed, OsConstants.O_RDONLY, true), plan.size, plan.sha256,
            handle(held), handle(original), handle(update));
    }

    private static JpegMtimeEvidence.Handle handle(FileDescriptor fd) {
        return new JpegMtimeEvidence.Handle() {
            @Override public JpegMtimeEvidence.State state() throws Exception {
                int flags = Os.fcntlInt(fd, OsConstants.F_GETFL, 0);
                // These filesystem types are a narrow experimental eligibility hypothesis.
                // Even an eligible writable mount can deny futimens; no syscall is attempted.
                boolean supported;
                try {
                    NativeLibrary.load();
                    try (ParcelFileDescriptor duplicate = ParcelFileDescriptor.dup(fd)) {
                        supported = inspectFilesystem(duplicate.getFd()) == 0;
                    }
                } catch (LinkageError unavailable) {
                    throw new IOException("Read-only filesystem inspection unavailable", unavailable);
                }
                return JpegMtimeCapability.state(Os.fstat(fd), flags & OsConstants.O_ACCMODE, supported);
            }
            @Override public String fullHash(long size) throws Exception {
                return hash(fd, size);
            }
        };
    }

    static JpegMtimeEvidence.State state(StructStat stat, int access, boolean supported) throws IOException {
        if (stat.st_mtim == null || stat.st_ctim == null) throw new IOException("Nanosecond file times unavailable");
        return new JpegMtimeEvidence.State(stat.st_dev, stat.st_ino, stat.st_size,
            stat.st_mtim.tv_sec, stat.st_mtim.tv_nsec, stat.st_ctim.tv_sec, stat.st_ctim.tv_nsec,
            OsConstants.S_ISREG(stat.st_mode), stat.st_nlink == 1, supported, access);
    }

    static String hash(FileDescriptor fd, long size) throws Exception {
        // Positional reads preserve offsets on duplicated provider file descriptions.
        return OriginalStreamDigest.read(new InputStream() {
            private long position;
            private final byte[] one = new byte[1];
            @Override public int read() throws IOException {
                int count = read(one, 0, 1);
                return count < 0 ? -1 : one[0] & 0xff;
            }
            @Override public int read(byte[] bytes, int offset, int length) throws IOException {
                if (length == 0) return 0;
                try {
                    int count = Os.pread(fd, bytes, offset, length, position);
                    position += count;
                    return count == 0 ? -1 : count;
                } catch (android.system.ErrnoException unavailable) {
                    throw new IOException("Original JPEG bytes unavailable", unavailable);
                }
            }
        }, size);
    }

    static void requireReadAccess(Context context, Uri media) throws IOException {
        if (context.checkSelfPermission(Manifest.permission.ACCESS_MEDIA_LOCATION) != PackageManager.PERMISSION_GRANTED) {
            throw new IOException("Original media access unavailable");
        }
        boolean readGrant = context.checkUriPermission(media, Process.myPid(), Process.myUid(),
            Intent.FLAG_GRANT_READ_URI_PERMISSION) == PackageManager.PERMISSION_GRANTED;
        String readPermission = Build.VERSION.SDK_INT >= 33
            ? Manifest.permission.READ_MEDIA_IMAGES : Manifest.permission.READ_EXTERNAL_STORAGE;
        if (!readGrant && context.checkSelfPermission(readPermission) != PackageManager.PERMISSION_GRANTED) {
            throw new IOException("Primary photo read permission unavailable");
        }
    }

    static Uri primaryImageUri(String raw) throws IOException {
        if (raw == null || !raw.matches("content://media/external_primary/images/media/[1-9][0-9]*")) {
            throw new IOException("Only exact primary MediaStore image items are supported");
        }
        Uri media = Uri.parse(raw);
        try {
            Long.parseLong(media.getLastPathSegment());
            return media;
        } catch (NumberFormatException invalid) {
            throw new IOException("Invalid MediaStore row ID", invalid);
        }
    }

    private static void requireWriteGrant(Context context, Uri media) throws IOException {
        if (context.checkUriPermission(media, Process.myPid(), Process.myUid(), Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
                != PackageManager.PERMISSION_GRANTED) {
            throw new IOException("Photo has no active MediaStore write grant");
        }
    }

    static File currentPath(ContentResolver resolver, Uri media, BackupPlanStore.Plan plan, File root)
            throws IOException {
        String[] fields = { MediaStore.MediaColumns.DATA, MediaStore.MediaColumns.DISPLAY_NAME,
            MediaStore.MediaColumns.SIZE, MediaStore.MediaColumns.DATE_MODIFIED,
            MediaStore.MediaColumns.IS_PENDING, MediaStore.MediaColumns.IS_TRASHED,
            MediaStore.MediaColumns.MIME_TYPE, MediaStore.MediaColumns.VOLUME_NAME };
        try (Cursor row = resolver.query(media, fields, null, null, null)) {
            if (row == null || !row.moveToFirst()) throw new IOException("MediaStore photo unavailable");
            for (int i = 0; i < fields.length; i++) {
                if (row.isNull(i)) throw new IOException("MediaStore photo metadata incomplete");
            }
            if (!plan.sourceName.equals(row.getString(1)) || plan.size != row.getLong(2)
                    || plan.modified % 1000 != 0 || plan.modified / 1000 != row.getLong(3)
                    || row.getInt(4) != 0 || row.getInt(5) != 0 || !"image/jpeg".equals(row.getString(6))
                    || !MediaStore.VOLUME_EXTERNAL_PRIMARY.equals(row.getString(7))) {
                throw new IOException("MediaStore photo no longer matches the reviewed item");
            }

            File path = new File(row.getString(0));
            if (!path.isAbsolute() || !path.equals(path.getCanonicalFile())
                    || !path.toPath().startsWith(root.toPath()) || !plan.sourceName.equals(path.getName())
                    || row.moveToNext()) {
                throw new IOException("MediaStore photo path cannot be verified");
            }
            return path;
        }
    }

    static FileDescriptor openReadOnly(File path) throws Exception {
        return Os.open(path.getPath(), OsConstants.O_RDONLY | OsConstants.O_NOFOLLOW
            | OsConstants.O_CLOEXEC | OsConstants.O_NONBLOCK, 0);
    }

    static FileDescriptor requireDescriptor(ParcelFileDescriptor descriptor) throws IOException {
        if (descriptor == null) throw new IOException("MediaStore did not provide a photo descriptor");
        return descriptor.getFileDescriptor();
    }
}
