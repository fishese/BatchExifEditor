package cc.fishese.photometadataeditor;

import android.content.Context;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;

/** Opens a selected provider document for non-truncating inspection and update. */
final class DocumentPhotoSource implements MutablePhotoSource {
    private final Context context;
    private final Uri uri;
    private final MediaStoreOriginalSource original;
    private final FileIdentity expectedIdentity;
    static final class FileIdentity {
        final long device, inode;
        FileIdentity(long device, long inode) { this.device = device; this.inode = inode; }
        String key() { return device + ":" + inode; }
        boolean matches(FileIdentity other) { return other != null && device == other.device && inode == other.inode; }
    }
    DocumentPhotoSource(Context context, Uri uri) { this(context, uri, null); }
    DocumentPhotoSource(Context context, Uri uri, FileIdentity expectedIdentity) {
        if (context == null || uri == null || !"content".equals(uri.getScheme())) throw new IllegalArgumentException("Invalid photo URI");
        this.context = context.getApplicationContext();
        this.uri = uri;
        this.expectedIdentity = expectedIdentity;
        this.original = new MediaStoreOriginalSource(this.context, uri);
    }
    private static FileIdentity identity(ParcelFileDescriptor descriptor) throws IOException {
        try {
            android.system.StructStat stat = Os.fstat(descriptor.getFileDescriptor());
            if (!OsConstants.S_ISREG(stat.st_mode)) throw new IOException("Regular file unavailable");
            return new FileIdentity(stat.st_dev, stat.st_ino);
        } catch (ErrnoException unsupported) { throw new IOException("File identity unavailable", unsupported); }
    }
    private static FileIdentity writableIdentity(ParcelFileDescriptor descriptor) throws IOException {
        try {
            // Requesting "rw" is insufficient: a provider can return a downgraded
            // descriptor. Both reading and updating must be available before any
            // source-write transition is recorded or truncation is attempted.
            int flags = Os.fcntlInt(descriptor.getFileDescriptor(), OsConstants.F_GETFL, 0);
            if ((flags & OsConstants.O_ACCMODE) != OsConstants.O_RDWR)
                throw new IOException("Photo provider did not supply read-write access");
        } catch (ErrnoException unavailable) {
            throw new IOException("Photo descriptor access mode unavailable", unavailable);
        }
        return identity(descriptor);
    }
    FileIdentity writableIdentity() throws Exception {
        try (ParcelFileDescriptor descriptor = context.getContentResolver().openFileDescriptor(uri, "rw")) {
            if (descriptor == null) throw new IOException("Photo is unavailable for writing");
            FileIdentity found = writableIdentity(descriptor);
            if (found.inode == 0) throw new IOException("Reliable file identity unavailable");
            return found;
        }
    }
    FileIdentity originalIdentity() throws Exception {
        if (android.os.Build.VERSION.SDK_INT < 29 || !"media".equals(uri.getAuthority())) throw new IOException("Original-media identity unavailable");
        if (androidx.core.content.ContextCompat.checkSelfPermission(context, android.Manifest.permission.ACCESS_MEDIA_LOCATION) != android.content.pm.PackageManager.PERMISSION_GRANTED)
            throw new SecurityException("Photo location permission required");
        try (ParcelFileDescriptor descriptor = context.getContentResolver().openFileDescriptor(android.provider.MediaStore.setRequireOriginal(uri), "r")) {
            if (descriptor == null) throw new IOException("Original photo unavailable");
            FileIdentity found = identity(descriptor);
            if (found.inode == 0) throw new IOException("Reliable file identity unavailable");
            return found;
        }
    }
    @Override public String uri() { return original.uri(); }
    @Override public String name() throws Exception { return original.name(); }
    @Override public OriginalBackupPreparer.Hints hints() throws Exception { return original.hints(); }
    @Override public OriginalBackupPreparer.Opened openOriginal() throws Exception { return original.openOriginal(); }
    @Override public UpdateSession openForUpdate() throws Exception {
        ParcelFileDescriptor descriptor = context.getContentResolver().openFileDescriptor(uri, "rw");
        if (descriptor == null) throw new IOException("Photo is unavailable for writing");
        try {
            FileIdentity actual = writableIdentity(descriptor);
            if (expectedIdentity != null && !expectedIdentity.matches(actual)) throw new IOException("Photo file identity changed");
        } catch (IOException unsupported) {
            descriptor.close();
            throw new IOException("Photo provider does not support the expected file update", unsupported);
        }
        return new UpdateSession() {
            private void seekStart() throws IOException {
                try { Os.lseek(descriptor.getFileDescriptor(), 0, OsConstants.SEEK_SET); }
                catch (ErrnoException e) { throw new IOException("Photo provider does not support seeking", e); }
            }
            @Override public long size() throws IOException {
                try { return Os.fstat(descriptor.getFileDescriptor()).st_size; }
                catch (ErrnoException e) { throw new IOException("Photo size unavailable", e); }
            }
            @Override public InputStream openRead() throws IOException {
                seekStart();
                return new ParcelFileDescriptor.AutoCloseInputStream(ParcelFileDescriptor.dup(descriptor.getFileDescriptor()));
            }
            @Override public OutputStream openTruncated() throws IOException {
                seekStart();
                try { Os.ftruncate(descriptor.getFileDescriptor(), 0); }
                catch (ErrnoException e) { throw new IOException("Photo provider cannot replace bytes", e); }
                return new ParcelFileDescriptor.AutoCloseOutputStream(ParcelFileDescriptor.dup(descriptor.getFileDescriptor()));
            }
            @Override public void sync() throws IOException {
                try { Os.fsync(descriptor.getFileDescriptor()); }
                catch (ErrnoException e) { throw new IOException("Photo provider could not flush changes", e); }
            }
            @Override public void close() throws IOException { descriptor.close(); }
        };
    }
}
