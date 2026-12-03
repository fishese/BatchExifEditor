package cc.fishese.photometadataeditor;

import android.os.Bundle;
import android.content.Context;
import android.content.UriPermission;
import android.database.Cursor;
import android.net.Uri;
import android.provider.DocumentsContract;
import android.provider.MediaStore;
import androidx.test.core.app.ActivityScenario;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import org.json.JSONArray;
import org.json.JSONObject;
import org.json.JSONTokener;
import org.junit.Test;
import org.junit.Before;
import org.junit.runner.RunWith;
import static org.junit.Assert.*;
import static org.junit.Assume.assumeTrue;

/** Read-only feasibility probe; never emits session contents or source URIs. */
@RunWith(AndroidJUnit4.class)
public class ReleaseStateProbeInstrumentedTest {
    private static final String READ = "(()=>{if(location.origin!=='https://localhost')return null;const s=Object.create(null);for(let i=0;i<localStorage.length;i++){const k=localStorage.key(i);s[k]=localStorage.getItem(k)}return JSON.stringify(s)})()";

    @Before public void requireExplicitOptIn() {
        assumeTrue("true".equals(InstrumentationRegistry.getArguments().getString("pmeReleaseStateProbe")));
    }

    private static String evaluate(ActivityScenario<MainActivity> scenario, String js) throws Exception {
        CountDownLatch done = new CountDownLatch(1);
        AtomicReference<String> result = new AtomicReference<>();
        scenario.onActivity(activity -> activity.getBridge().getWebView().evaluateJavascript(js,
            value -> { result.set(value); done.countDown(); }));
        assertTrue("WebView operation timed out", done.await(10, TimeUnit.SECONDS));
        return result.get();
    }
    private static JSONObject readState(ActivityScenario<MainActivity> scenario) throws Exception {
        for (int attempt = 0; attempt < 60; attempt++) {
            String value = evaluate(scenario, READ);
            if (value != null && !"null".equals(value)) {
                Object decoded = new JSONTokener(value).nextValue();
                if (decoded instanceof String) return new JSONObject((String) decoded);
            }
            Thread.sleep(250);
        }
        throw new AssertionError("App WebView did not load");
    }
    private static Context context() { return InstrumentationRegistry.getInstrumentation().getTargetContext(); }
    private static File snapshotFile() {
        String id = InstrumentationRegistry.getArguments().getString("pmeStateId");
        assertTrue("A unique state snapshot ID is required", id != null && id.matches("[a-f0-9]{32}"));
        return new File(context().getFilesDir(), "pme-release-test-state-" + id + ".json");
    }
    private static JSONArray grants() throws Exception {
        JSONArray result = new JSONArray();
        for (UriPermission permission : context().getContentResolver().getPersistedUriPermissions()) {
            result.put(new JSONObject().put("uri", permission.getUri().toString())
                .put("read", permission.isReadPermission()).put("write", permission.isWritePermission()));
        }
        return result;
    }
    private static void requireOriginalGrants(JSONArray original) throws Exception {
        JSONArray current = grants();
        for (int i = 0; i < original.length(); i++) {
            JSONObject prior = original.getJSONObject(i); boolean found = false;
            for (int j = 0; j < current.length(); j++) {
                JSONObject now = current.getJSONObject(j);
                if (prior.getString("uri").equals(now.getString("uri"))
                    && (!prior.getBoolean("read") || now.getBoolean("read"))
                    && (!prior.getBoolean("write") || now.getBoolean("write"))) { found = true; break; }
            }
            assertTrue("An original persisted grant is missing; snapshot retained", found);
        }
    }
    private static boolean sameState(JSONObject a, JSONObject b) throws Exception {
        if (a.length() != b.length()) return false;
        java.util.Iterator<String> keys = a.keys();
        while (keys.hasNext()) { String key = keys.next(); if (!b.has(key) || !a.getString(key).equals(b.getString(key))) return false; }
        return true;
    }
    private static JSONObject readSnapshot(File file) throws Exception {
        assertTrue("Private snapshot is unavailable", file.isFile() && file.length() > 0 && file.length() <= 10_000_000);
        JSONObject data = new JSONObject(new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8));
        assertEquals(1, data.getInt("version")); return data;
    }
    @Test public void canReadStateWithoutWebViewDebugging() throws Exception {
        assertEquals("cc.fishese.photometadataeditor", InstrumentationRegistry.getInstrumentation().getTargetContext().getPackageName());
        try (ActivityScenario<MainActivity> scenario = ActivityScenario.launch(MainActivity.class)) {
            boolean readable = false;
            for (int attempt = 0; attempt < 40 && !readable; attempt++) {
                CountDownLatch done = new CountDownLatch(1);
                AtomicReference<String> result = new AtomicReference<>();
                scenario.onActivity(activity -> activity.getBridge().getWebView().evaluateJavascript(
                    "(()=>location.origin==='https://localhost' ? JSON.stringify({keys:localStorage.length}) : null)()",
                    value -> { result.set(value); done.countDown(); }));
                assertTrue("WebView state probe timed out", done.await(5, TimeUnit.SECONDS));
                readable = result.get() != null && !"null".equals(result.get());
                if (!readable) Thread.sleep(250);
            }
            assertTrue("App WebView did not load", readable);
            Bundle status = new Bundle(); status.putString("stateProbe", "readable");
            InstrumentationRegistry.getInstrumentation().sendStatus(0, status);
        }
    }

    @Test public void savePrivateStateSnapshot() throws Exception {
        assertEquals("cc.fishese.photometadataeditor", context().getPackageName());
        File file = snapshotFile(); assertTrue("Snapshot already exists", file.createNewFile());
        boolean complete = false;
        try (ActivityScenario<MainActivity> scenario = ActivityScenario.launch(MainActivity.class)) {
            JSONObject data = new JSONObject().put("version", 1).put("state", readState(scenario)).put("grants", grants());
            byte[] bytes = data.toString().getBytes(StandardCharsets.UTF_8);
            assertTrue("Snapshot is too large", bytes.length <= 10_000_000);
            try (FileOutputStream output = new FileOutputStream(file)) { output.write(bytes); output.getFD().sync(); }
            JSONObject reread = readSnapshot(file);
            assertTrue("Snapshot readback differs", sameState(data.getJSONObject("state"), reread.getJSONObject("state")));
            requireOriginalGrants(reread.getJSONArray("grants")); complete = true;
        } finally { if (!complete && file.isFile()) file.delete(); }
        Bundle status = new Bundle(); status.putString("stateSnapshot", "saved-and-verified");
        InstrumentationRegistry.getInstrumentation().sendStatus(0, status);
    }

    @Test public void restorePrivateStateSnapshot() throws Exception {
        File file = snapshotFile(); JSONObject data = readSnapshot(file);
        requireOriginalGrants(data.getJSONArray("grants"));
        try (ActivityScenario<MainActivity> scenario = ActivityScenario.launch(MainActivity.class)) {
            readState(scenario);
            String stateLiteral = JSONObject.quote(data.getJSONObject("state").toString());
            String script = "(()=>{const s=JSON.parse(" + stateLiteral + ");localStorage.clear();for(const k of Object.keys(s))localStorage.setItem(k,s[k]);location.reload();return true})()";
            assertEquals("true", evaluate(scenario, script));
        }
        try (ActivityScenario<MainActivity> scenario = ActivityScenario.launch(MainActivity.class)) {
            Thread.sleep(1000);
            assertTrue("Restored app state differs; snapshot retained", sameState(data.getJSONObject("state"), readState(scenario)));
            requireOriginalGrants(data.getJSONArray("grants"));
        }
        Bundle status = new Bundle(); status.putString("stateSnapshot", "restored-and-verified");
        InstrumentationRegistry.getInstrumentation().sendStatus(0, status);
    }

    @Test public void verifyPrivateStateSnapshot() throws Exception {
        JSONObject data = readSnapshot(snapshotFile());
        try (ActivityScenario<MainActivity> scenario = ActivityScenario.launch(MainActivity.class)) {
            Thread.sleep(1000);
            assertTrue("App state differs from snapshot", sameState(data.getJSONObject("state"), readState(scenario)));
            requireOriginalGrants(data.getJSONArray("grants"));
        }
    }

    @Test public void emulatorOnlyAddSyntheticState() throws Exception {
        assertTrue("Synthetic mutation is restricted to emulator", android.os.Build.FINGERPRINT.contains("/sdk_gphone")
            && "ranchu".equals(android.os.Build.HARDWARE));
        try (ActivityScenario<MainActivity> scenario = ActivityScenario.launch(MainActivity.class)) {
            readState(scenario);
            assertEquals("true", evaluate(scenario, "(()=>{localStorage.setItem('pme.test.synthetic.snapshot','changed');return true})()"));
        }
    }

    /** Revoke only new grants proven to name this run's synthetic folder or files. */
    @Test public void releaseSyntheticGrantsAndRemoveSnapshot() throws Exception {
        File file = snapshotFile(); JSONObject data = readSnapshot(file);
        JSONArray prior = data.getJSONArray("grants"); requireOriginalGrants(prior);
        try (ActivityScenario<MainActivity> scenario = ActivityScenario.launch(MainActivity.class)) {
            Thread.sleep(1000);
            assertTrue("App state differs; snapshot retained", sameState(data.getJSONObject("state"), readState(scenario)));
        }
        String id = InstrumentationRegistry.getArguments().getString("pmeStateId");
        String shortId = id.substring(0, 8), folder = "testexif/pme-release-test-" + shortId;
        int released = 0, retained = 0;
        for (UriPermission permission : context().getContentResolver().getPersistedUriPermissions()) {
            Uri uri = permission.getUri(); boolean existed = false;
            for (int i = 0; i < prior.length(); i++) if (uri.toString().equals(prior.getJSONObject(i).getString("uri"))) existed = true;
            if (existed) continue;
            boolean synthetic = false;
            try {
                if (DocumentsContract.isTreeUri(uri)) synthetic = ("primary:" + folder).equalsIgnoreCase(DocumentsContract.getTreeDocumentId(uri));
                else if (DocumentsContract.isDocumentUri(context(), uri)) {
                    String document = DocumentsContract.getDocumentId(uri);
                    for (String letter : new String[]{"d", "e"}) {
                        String expectedName = "pme-e2e-" + shortId + "-" + letter + ".jpg";
                        if (("primary:" + folder + "/" + expectedName).equalsIgnoreCase(document)) synthetic = true;
                        Uri media = MediaStore.getMediaUri(context(), uri);
                        if (media != null) try (Cursor cursor = context().getContentResolver().query(media,
                            new String[]{MediaStore.MediaColumns.DISPLAY_NAME, MediaStore.MediaColumns.RELATIVE_PATH}, null, null, null)) {
                            if (cursor != null && cursor.moveToFirst() && expectedName.equals(cursor.getString(0))
                                && (folder + "/").equalsIgnoreCase(cursor.getString(1))) synthetic = true;
                        }
                    }
                }
            } catch (Exception unknown) { synthetic = false; }
            if (synthetic) {
                int flags = (permission.isReadPermission() ? android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION : 0)
                    | (permission.isWritePermission() ? android.content.Intent.FLAG_GRANT_WRITE_URI_PERMISSION : 0);
                context().getContentResolver().releasePersistableUriPermission(uri, flags); released++;
            } else retained++;
        }
        requireOriginalGrants(prior);
        assertTrue("Verified snapshot could not be removed", file.delete());
        Bundle status = new Bundle(); status.putString("syntheticGrantsReleased", Integer.toString(released));
        status.putString("otherNewGrantsRetained", Integer.toString(retained));
        InstrumentationRegistry.getInstrumentation().sendStatus(0, status);
    }
}
