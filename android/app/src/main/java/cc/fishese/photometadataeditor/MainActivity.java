package cc.fishese.photometadataeditor;

import com.getcapacitor.BridgeActivity;
import android.os.Bundle;
import android.content.Intent;

public class MainActivity extends BridgeActivity {
    // Keep this separate from the registry request codes used by Capacitor's photo picker.
    private static final int FIRST_SESSION_IMPORT_REQUEST = 0x4000;
    private static final int LAST_SESSION_IMPORT_REQUEST = 0x7fff;
    private static final String SESSION_IMPORT_ID = "sessionImportLaunchId";
    private static final String SESSION_IMPORT_REQUEST = "sessionImportRequestCode";
    private String sessionImportLaunchId;
    private int sessionImportRequest = LAST_SESSION_IMPORT_REQUEST;
    private boolean resumed;
    boolean isResumedForBatchStart() { return resumed; }
    @Override public void onResume() { super.onResume(); resumed = true; }
    @Override public void onCreate(Bundle state) {
        sessionImportLaunchId = state == null ? null : state.getString(SESSION_IMPORT_ID);
        if (state != null) sessionImportRequest = state.getInt(SESSION_IMPORT_REQUEST, LAST_SESSION_IMPORT_REQUEST);
        registerPlugin(PhotoBrowserPlugin.class);
        super.onCreate(state);
        new SelectedJsonImport(this).recoverPicker(sessionImportLaunchId);
    }
    void launchSessionImport(String id) throws Exception {
        SelectedJsonImport imports = new SelectedJsonImport(this);
        imports.begin(id);
        sessionImportLaunchId = id;
        sessionImportRequest = sessionImportRequest == LAST_SESSION_IMPORT_REQUEST
            ? FIRST_SESSION_IMPORT_REQUEST : sessionImportRequest + 1;
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT)
            .addCategory(Intent.CATEGORY_OPENABLE)
            .setType("application/json");
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
        try {
            startActivityForResult(intent, sessionImportRequest);
        } catch (RuntimeException failed) {
            sessionImportLaunchId = null;
            imports.clear(id);
            throw failed;
        }
    }
    @Override public void onSaveInstanceState(Bundle state) {
        state.putString(SESSION_IMPORT_ID, sessionImportLaunchId);
        state.putInt(SESSION_IMPORT_REQUEST, sessionImportRequest);
        super.onSaveInstanceState(state);
    }
    @Override public void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        if (getBridge() != null && getBridge().getPlugin("PhotoBrowser") != null) {
            PhotoBrowserPlugin plugin = (PhotoBrowserPlugin) getBridge().getPlugin("PhotoBrowser").getInstance();
            if (plugin != null) plugin.sharedIntentReceived();
        }
    }
    @Override public void onPause() {
        resumed = false;
        if (getBridge() != null && getBridge().getPlugin("PhotoBrowser") != null) {
            PhotoBrowserPlugin plugin = (PhotoBrowserPlugin) getBridge().getPlugin("PhotoBrowser").getInstance();
            if (plugin != null) plugin.appPaused();
        }
        super.onPause();
    }
    @Override protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        if (requestCode >= FIRST_SESSION_IMPORT_REQUEST && requestCode <= LAST_SESSION_IMPORT_REQUEST) {
            if (requestCode != sessionImportRequest) return;
            String id = sessionImportLaunchId;
            sessionImportLaunchId = null;
            new SelectedJsonImport(this).accept(id, resultCode, data);
            return;
        }
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode < 65536 || getBridge() == null || getBridge().getPlugin("PhotoBrowser") == null) return;
        if (resultCode == android.app.Activity.RESULT_OK && !containsJpeg(data)) return;
        PhotoBrowserPlugin plugin = (PhotoBrowserPlugin) getBridge().getPlugin("PhotoBrowser").getInstance();
        if (plugin != null) plugin.acceptPhotoResult(null, resultCode, data);
    }
    private boolean containsJpeg(Intent data) {
        if (data == null) return false;
        android.content.ClipData clip = data.getClipData();
        if (clip != null && clip.getDescription().hasMimeType("image/jpeg")) return true;
        android.net.Uri uri = data.getData();
        if (uri == null && clip != null && clip.getItemCount() > 0) uri = clip.getItemAt(0).getUri();
        try { return uri != null && "image/jpeg".equalsIgnoreCase(getContentResolver().getType(uri)); }
        catch (Exception ignored) { return false; }
    }
}
