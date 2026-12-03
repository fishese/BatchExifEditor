package cc.fishese.photometadataeditor;

import android.app.Activity;
import android.content.ContentResolver;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.UriPermission;
import android.net.Uri;
import com.getcapacitor.JSObject;
import java.io.IOException;
import java.io.InputStream;

/** Persists picker state and access ownership. The JSON is read only when the WebView requests it. */
final class SelectedJsonImport {
    private static final Object LOCK = new Object();
    private static final int READ = Intent.FLAG_GRANT_READ_URI_PERMISSION;
    private static final String UNAVAILABLE = "The selected session file is unavailable. Select it again.";
    private final ContentResolver resolver;
    private final SharedPreferences preferences;

    SelectedJsonImport(Context context) {
        Context app = context.getApplicationContext();
        resolver = app.getContentResolver();
        preferences = app.getSharedPreferences("session-json-picker", Context.MODE_PRIVATE);
    }

    void begin(String id) throws IOException {
        synchronized (LOCK) {
            if (preferences.contains("id")) throw new IllegalStateException("A session import is pending");
            save(preferences.edit().putString("id", id).putString("status", "waiting"));
        }
    }

    void recoverPicker(String launchId) {
        synchronized (LOCK) {
            if ("waiting".equals(status()) && !matches(launchId)) {
                setError("The session file picker was interrupted. Select the file again.");
            }
        }
    }

    void accept(String id, int resultCode, Intent data) {
        synchronized (LOCK) {
            if (!matches(id) || !"waiting".equals(status())) return;
            if (resultCode != Activity.RESULT_OK) {
                preferences.edit().putString("status", "cancelled").commit();
                return;
            }
            Uri uri = data == null ? null : data.getData();
            if (uri == null || !ContentResolver.SCHEME_CONTENT.equals(uri.getScheme())) {
                setError(UNAVAILABLE);
                return;
            }
            try {
                boolean acquire = !hasReadGrant(uri);
                // Record ownership before taking the grant so cleanup can resume after process death.
                save(preferences.edit().putString("uri", uri.toString())
                    .putBoolean("acquired", acquire).putString("status", "selected"));
                if (acquire) resolver.takePersistableUriPermission(uri, READ);
            } catch (Exception unavailable) {
                setError(UNAVAILABLE);
            }
        }
    }

    JSObject read() throws IOException {
        String id;
        String raw;
        synchronized (LOCK) {
            id = preferences.getString("id", null);
            String state = status();
            if (id == null) return result(null, "idle");
            if ("closing".equals(state)) {
                clear(id);
                return result(null, "idle");
            }
            if ("error".equals(state)) return result(id, state).put("message", preferences.getString("message", UNAVAILABLE));
            if (!"selected".equals(state)) return result(id, state);
            raw = preferences.getString("uri", null);
        }

        JSObject outcome;
        try (InputStream input = resolver.openInputStream(Uri.parse(raw))) {
            outcome = result(id, "ready").put("text", JsonImportReader.read(input));
        } catch (Exception unavailable) {
            outcome = result(id, "error").put("message",
                "Could not read session JSON. Choose a UTF-8 file of at most 5 MB and select it again.");
        }
        synchronized (LOCK) {
            return matches(id) && "selected".equals(status()) ? outcome : result(null, "idle");
        }
    }

    void clear(String id) throws IOException {
        synchronized (LOCK) {
            if (!matches(id)) return;
            save(preferences.edit().putString("status", "closing"));
            String storedUri = preferences.getString("uri", null);
            if (storedUri != null && preferences.getBoolean("acquired", false)) {
                Uri uri = Uri.parse(storedUri);
                if (hasReadGrant(uri)) resolver.releasePersistableUriPermission(uri, READ);
            }
            // Keep ownership recorded until the read grant has been released.
            save(preferences.edit().clear());
        }
    }

    private boolean matches(String id) {
        return id != null && id.equals(preferences.getString("id", null));
    }

    private String status() {
        return preferences.getString("status", "idle");
    }

    private boolean hasReadGrant(Uri uri) {
        for (UriPermission grant : resolver.getPersistedUriPermissions()) {
            if (uri.equals(grant.getUri()) && grant.isReadPermission()) return true;
        }
        return false;
    }

    private void setError(String message) {
        preferences.edit().putString("status", "error").putString("message", message).commit();
    }

    private static void save(SharedPreferences.Editor edit) throws IOException {
        if (!edit.commit()) throw new IOException("Could not save session import state");
    }

    private static JSObject result(String id, String status) {
        JSObject value = new JSObject().put("status", status);
        return id == null ? value : value.put("id", id);
    }
}
