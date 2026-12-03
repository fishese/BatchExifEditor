package cc.fishese.photometadataeditor;

import android.content.Context;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;
import android.os.ParcelFileDescriptor;
import android.provider.DocumentsContract;
import android.provider.MediaStore;
import androidx.core.content.ContextCompat;
import java.io.IOException;
import java.io.InputStream;

/** Original-only source adapter; never falls back to a redacted provider read. */
final class MediaStoreOriginalSource implements OriginalBackupPreparer.Source {
    private final Context context;
    private final Uri uri;
    MediaStoreOriginalSource(Context context, Uri uri) {
        if (context == null || uri == null || !"content".equals(uri.getScheme())) throw new IllegalArgumentException("Invalid source");
        this.context = context.getApplicationContext(); this.uri = uri;
    }
    @Override public String uri() { return uri.toString(); }
    @Override public String name() throws Exception {
        try (Cursor c = context.getContentResolver().query(uri, new String[]{android.provider.OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            return c == null || !c.moveToFirst() || c.isNull(0) ? null : c.getString(0);
        }
    }
    @Override public OriginalBackupPreparer.Hints hints() throws Exception {
        boolean media = "media".equals(uri.getAuthority());
        String[] columns = media ? new String[]{MediaStore.MediaColumns.SIZE, MediaStore.MediaColumns.DATE_MODIFIED}
                : new String[]{DocumentsContract.Document.COLUMN_SIZE, DocumentsContract.Document.COLUMN_LAST_MODIFIED};
        try (Cursor c = context.getContentResolver().query(uri, columns, null, null, null)) {
            if (c == null || !c.moveToFirst() || c.isNull(0) || c.isNull(1)) return null;
            long modified = c.getLong(1);
            if (media) { if (modified < 0 || modified > Long.MAX_VALUE / 1000) return null; modified *= 1000; }
            return new OriginalBackupPreparer.Hints(c.getLong(0), modified);
        }
    }
    @Override public OriginalBackupPreparer.Opened openOriginal() throws Exception {
        if (Build.VERSION.SDK_INT < 29) throw new IOException("Original-media access requires Android 10 or later");
        if (ContextCompat.checkSelfPermission(context, android.Manifest.permission.ACCESS_MEDIA_LOCATION) != PackageManager.PERMISSION_GRANTED) throw new SecurityException("Photo location permission required");
        Uri media = "media".equals(uri.getAuthority()) ? uri : MediaStore.getMediaUri(context, uri);
        if (media == null) throw new IOException("Original media URI unavailable");
        ParcelFileDescriptor descriptor = context.getContentResolver().openFileDescriptor(MediaStore.setRequireOriginal(media), "r");
        if (descriptor == null) throw new IOException("Original bytes unavailable");
        final long size = descriptor.getStatSize();
        final InputStream stream = new ParcelFileDescriptor.AutoCloseInputStream(descriptor);
        return new OriginalBackupPreparer.Opened() {
            @Override public long size() { return size; }
            @Override public InputStream stream() { return stream; }
            @Override public void close() throws IOException { stream.close(); }
        };
    }
}
