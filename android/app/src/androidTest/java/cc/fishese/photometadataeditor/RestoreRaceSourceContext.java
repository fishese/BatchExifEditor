package cc.fishese.photometadataeditor;

import android.content.ContentProvider;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.pm.ProviderInfo;
import android.database.Cursor;
import android.net.Uri;
import android.os.Bundle;
import android.os.ParcelFileDescriptor;
import android.test.mock.MockContentResolver;
import java.io.FileNotFoundException;
import java.lang.reflect.Field;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

/** Test-only original-media mapping for the one synthetic, separately hosted JPEG.
 * Every actual read/update still opens the provider's real file descriptor.
 * No cached backup or original byte array can satisfy restore verification.
 */
final class RestoreRaceSourceContext extends ContextWrapper {
    private final ContentResolver real;
    private final ContentResolver adapted;
    private final Uri document, media;
    private volatile ParcelFileDescriptor lastUpdate;
    final AtomicInteger originalReads = new AtomicInteger();

    RestoreRaceSourceContext(Context context, Uri document) {
        super(context.getApplicationContext());
        this.real = context.getContentResolver();
        this.document = document;
        this.media = new Uri.Builder().scheme("content").authority("media")
            .appendPath("pme-restore-race").appendPath(document.getLastPathSegment()).build();
        MockContentResolver resolver = new MockContentResolver(context) {
            @Override public List<android.content.UriPermission> getPersistedUriPermissions() {
                return real.getPersistedUriPermissions();
            }
        };
        ContentProvider provider = new ContentProvider() {
            @Override public boolean onCreate() { return true; }
            private void requireDocument(Uri uri) {
                if (!document.equals(uri)) throw new SecurityException("Only the synthetic fixture is available");
            }
            @Override public Bundle call(String method, String arg, Bundle extras) {
                if (!"get_media_uri".equals(method) || arg != null || extras == null
                    || !document.equals(extras.getParcelable("uri")))
                    throw new SecurityException("Only the fixture's original-media mapping is available");
                Bundle result = new Bundle(); result.putParcelable("uri", media); return result;
            }
            @Override public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
                if (media.buildUpon().appendQueryParameter("requireOriginal", "1").build().equals(uri)) {
                    if (!"r".equals(mode)) throw new SecurityException("The original-media alias is read-only");
                    ParcelFileDescriptor previous = lastUpdate;
                    if (previous != null && previous.getFileDescriptor().valid())
                        throw new IllegalStateException("Original verification must follow update-session close");
                    // Fresh provider request, independent of the update descriptor.
                    ParcelFileDescriptor opened = real.openFileDescriptor(document, "r");
                    if (opened == null) throw new FileNotFoundException("Synthetic original unavailable");
                    originalReads.incrementAndGet();
                    return opened;
                }
                requireDocument(uri);
                if (!"r".equals(mode) && !"rw".equals(mode)) throw new SecurityException("Unsupported fixture mode");
                ParcelFileDescriptor opened = real.openFileDescriptor(document, mode);
                if ("rw".equals(mode)) lastUpdate = opened;
                return opened;
            }
            @Override public Cursor query(Uri uri, String[] projection, String selection, String[] args, String sort) {
                requireDocument(uri); return real.query(document, projection, selection, args, sort);
            }
            @Override public String getType(Uri uri) { requireDocument(uri); return real.getType(document); }
            @Override public Uri insert(Uri uri, ContentValues values) { throw new UnsupportedOperationException(); }
            @Override public int update(Uri uri, ContentValues values, String selection, String[] args) { throw new UnsupportedOperationException(); }
            @Override public int delete(Uri uri, String selection, String[] args) { throw new UnsupportedOperationException(); }
        };
        ProviderInfo info = new ProviderInfo();
        info.authority = document.getAuthority() + ";media";
        info.exported = true;
        provider.attachInfo(context, info);
        resolver.addProvider(document.getAuthority(), provider);
        resolver.addProvider("media", provider);
        adapted = resolver;
    }

    @Override public Context getApplicationContext() { return this; }
    @Override public ContentResolver getContentResolver() { return adapted; }

    void install(MainActivity activity) throws Exception {
        // ContextWrapper.mBase is the platform's longstanding compatibility field.
        // Only these test Activity objects are wrapped; the Application stays real.
        Field base = ContextWrapper.class.getDeclaredField("mBase");
        base.setAccessible(true);
        Context previous = activity.getBaseContext();
        base.set(activity, new ContextWrapper(previous) {
            @Override public Context getApplicationContext() { return RestoreRaceSourceContext.this; }
            @Override public ContentResolver getContentResolver() { return adapted; }
        });
    }
}
