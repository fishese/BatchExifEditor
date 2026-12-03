package cc.fishese.photometadataeditor;

import android.content.Context;
import android.net.Uri;
import android.os.Build;
import android.provider.DocumentsContract;
import android.provider.MediaStore;
import java.io.IOException;

/** Internal-storage identity experiment. Not exposed to the app or Apply screen. */
final class AndroidBatchSourceResolver implements ConfirmedBatchExecutor.Resolver {
    private final Context context;
    AndroidBatchSourceResolver(Context context) {
        if (context == null) throw new IllegalArgumentException("Missing Android context");
        this.context = context.getApplicationContext();
    }
    private boolean primaryMedia(Uri uri) throws Exception {
        if (uri == null || !"media".equals(uri.getAuthority())) return false;
        try {
            String volume = MediaStore.getVolumeName(uri);
            if (MediaStore.VOLUME_EXTERNAL_PRIMARY.equals(volume)) return true;
            if (!MediaStore.VOLUME_EXTERNAL.equals(volume)) return false;
            // The aggregate collection spans volumes; verify this row's actual volume.
            try (android.database.Cursor cursor = context.getContentResolver().query(uri,
                    new String[]{MediaStore.MediaColumns.VOLUME_NAME}, null, null, null)) {
                return cursor != null && cursor.moveToFirst() && !cursor.isNull(0)
                    && MediaStore.VOLUME_EXTERNAL_PRIMARY.equals(cursor.getString(0)) && !cursor.moveToNext();
            }
        } catch (IllegalArgumentException invalid) { return false; }
    }
    @Override public ConfirmedBatchExecutor.Resolved resolve(BackupPlanStore.Plan plan) throws Exception {
        if (Build.VERSION.SDK_INT < 29 || plan == null) throw new ConfirmedBatchExecutor.UnsupportedSource();
        Uri uri = Uri.parse(plan.sourceUri);
        if (!"content".equals(uri.getScheme())) throw new ConfirmedBatchExecutor.UnsupportedSource();
        boolean internal = false; Uri mappedMedia = null;
        if ("com.android.externalstorage.documents".equals(uri.getAuthority()) && DocumentsContract.isDocumentUri(context, uri)) {
            String id = DocumentsContract.getDocumentId(uri);
            internal = id != null && id.startsWith("primary:") && id.length() > "primary:".length();
        } else if ("com.android.providers.media.documents".equals(uri.getAuthority()) && DocumentsContract.isDocumentUri(context, uri)) {
            String id = DocumentsContract.getDocumentId(uri);
            if (id != null && id.matches("image:[0-9]+")) {
                mappedMedia = MediaStore.getMediaUri(context, uri);
                internal = primaryMedia(mappedMedia);
            }
        } else if ("media".equals(uri.getAuthority())) internal = primaryMedia(uri);
        if (!internal) throw new ConfirmedBatchExecutor.UnsupportedSource();
        DocumentPhotoSource source = new DocumentPhotoSource(context, uri);
        DocumentPhotoSource.FileIdentity identity = source.writableIdentity();
        if (mappedMedia != null) {
            // Refuse aliases unless the selected writable descriptor and original-media descriptor identify the same file.
            DocumentPhotoSource mapped = new DocumentPhotoSource(context, mappedMedia);
            if (!identity.matches(mapped.originalIdentity()) || !java.util.Objects.equals(source.name(), mapped.name()))
                throw new IOException("Photo document and media file do not match");
        }
        return new ConfirmedBatchExecutor.Resolved(new DocumentPhotoSource(context, uri, identity), identity.key());
    }
}