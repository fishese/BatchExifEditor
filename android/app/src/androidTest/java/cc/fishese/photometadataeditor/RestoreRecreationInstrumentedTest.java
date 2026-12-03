package cc.fishese.photometadataeditor;

import android.content.ContentResolver;
import android.content.Context;
import android.graphics.Bitmap;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.SystemClock;
import android.webkit.WebView;
import androidx.exifinterface.media.ExifInterface;
import androidx.test.core.app.ActivityScenario;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import com.getcapacitor.JSObject;
import com.getcapacitor.PluginCall;
import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;
import org.junit.runner.RunWith;
import static org.junit.Assert.*;
import static org.junit.Assume.assumeTrue;

@RunWith(AndroidJUnit4.class)
public final class RestoreRecreationInstrumentedTest {
    private static final String SELECTION = "pme.batch.v1", MUTATION = "pme.sourceMutation.v1";
    private static final String MARKER = "JSON.parse(localStorage.getItem('" + MUTATION + "'))";
    private static final String BATCH = "JSON.parse(localStorage.getItem('" + SELECTION + "'))";
    private static final String READY = "!document.querySelector('button')?.disabled";
    private static final String RESCAN = "Rescan selected photos";
    private static final String REVIEW = "Create review snapshot";
    private static final String ORIGINAL_TIME = "2025:04:13 09:00:00", EDITED_TIME = "2025:04:13 08:59:50";

    private static String quote(String value) { return JSONObject.quote(value); }

    private static String eval(ActivityScenario<MainActivity> screen, String script) throws Exception {
        return eval(screen, script, 5_000);
    }

    private static String eval(ActivityScenario<MainActivity> screen, String script, long timeoutMillis) throws Exception {
        CompletableFuture<String> result = new CompletableFuture<>();
        screen.onActivity(activity -> {
            WebView web = activity.getBridge().getWebView();
            assertNotNull("Expected the app's real WebView", web);
            web.evaluateJavascript(script, result::complete);
        });
        return result.get(timeoutMillis, TimeUnit.MILLISECONDS);
    }

    private static void waitWeb(ActivityScenario<MainActivity> screen, String condition, String detail) throws Exception {
        waitWeb(screen, condition, detail, true);
    }

    private static void waitWeb(ActivityScenario<MainActivity> screen, String condition, String detail,
                                boolean retryReadTimeout) throws Exception {
        long deadline = SystemClock.elapsedRealtime() + 20_000;
        TimeoutException lastTimeout = null;
        long remaining = deadline - SystemClock.elapsedRealtime();
        while (remaining > 0) {
            try {
                if ("true".equals(eval(screen, "Boolean(" + condition + ")", Math.min(5_000, remaining)))) return;
            } catch (TimeoutException timeout) {
                // Navigation can drop a WebView callback. Only retry observations.
                if (!retryReadTimeout) throw new AssertionError(detail + " (WebView callback timed out)", timeout);
                lastTimeout = timeout;
            }
            Thread.sleep(50);
            remaining = deadline - SystemClock.elapsedRealtime();
        }
        if (lastTimeout != null) throw new AssertionError(detail + " (WebView callback timed out during polling)", lastTimeout);
        fail(detail);
    }

    private static String button(String label) {
        return "[...document.querySelectorAll('button')].find(button => button.textContent.trim() === " + quote(label) + ")";
    }

    private static void click(ActivityScenario<MainActivity> screen, String search) throws Exception {
        waitWeb(screen, "(() => { const found = " + search + "; return found && !found.disabled; })()",
            "Expected an enabled app control: " + search);
        try {
            assertEquals("The app control changed before the click: " + search, "true", eval(screen,
                "(() => { const found = " + search + "; if (!found || found.disabled) return false; found.click(); return true; })()"));
        } catch (TimeoutException timeout) {
            throw new AssertionError("The WebView did not acknowledge the click: " + search, timeout);
        }
    }

    private static String writeRecord(Fixture fixture) {
        return "[...document.querySelectorAll('li')].find(row => row.querySelector('strong')?.textContent === " + quote(fixture.name)
            + " && row.textContent.includes('Write record · check status'))";
    }

    private static String rowButton(String row, String label) {
        return "[...((" + row + ")?.querySelectorAll('button') || [])]"
            + ".find(button => button.textContent.trim() === " + quote(label) + ")";
    }

    private static void beginRestore(ActivityScenario<MainActivity> screen, Fixture fixture) throws Exception {
        String row = writeRecord(fixture);
        eval(screen, "(() => { const cap = window.Capacitor, call = cap?.nativePromise;"
            + "if (typeof call !== 'function') return;"
            + "const trace = window.__pmeFixtureRecovery = {};"
            + "const wrapped = cap.nativePromise = function(plugin, method, payload) {"
            + "const pending = call.apply(this, arguments);"
            + "if (plugin !== 'PhotoBrowser' || method !== 'inspectWriteRecovery'"
            + " || payload?.reviewId !== " + quote(fixture.id) + ") return pending;"
            + "const entry = trace.inspect = { status: 'pending', uriMatches: payload.uri === " + quote(fixture.uri.toString()) + " };"
            + "pending.then(response => { entry.status = 'resolved';"
            + "entry.state = /^[A-Z_]{1,40}$/.test(response?.state) ? response.state : null;"
            + "entry.matchesEditedSize = response?.size === " + fixture.edited.length + ";"
            + "entry.matchesEditedDigest = response?.sha256 === " + quote(fixture.review.stagedSha256) + ";"
            + "}, error => { entry.status = error?.message === 'A draft operation is already running'"
            + " ? 'draft-worker-busy' : error?.message?.startsWith('Could not check the write record.')"
            + " ? 'native-check-failed' : 'rejected'; });"
            + "return pending; };"
            + "trace.restore = () => { if (cap.nativePromise === wrapped) cap.nativePromise = call;"
            + "delete window.__pmeFixtureRecovery; }; })()");
        try {
            // React loads saved drafts on mount. Native listing releases the draft
            // worker before resolving. Refreshing an already visible row would
            // start another listing while its Check button stays enabled.
            click(screen, rowButton(row, "Check write record"));
            waitWeb(screen, "(() => { const restore = " + rowButton(row, "Restore original backup")
                + "; return restore && !restore.disabled; })()", "The real bridge did not return a restorable observation");
        } catch (AssertionError failure) {
            String web;
            try {
                web = eval(screen, "(() => { const row = " + row + "; return { trace: window.__pmeFixtureRecovery,"
                    + " rowPresent: !!row, hasRowError: !!row?.querySelector('.error'),"
                    + " buttons: [...(row?.querySelectorAll('button') || [])].map(button =>"
                    + " ({ label: button.textContent.trim(), disabled: button.disabled })) }; })()");
            } catch (Exception failed) {
                web = failed.getClass().getSimpleName();
            }
            AssertionError diagnostic = new AssertionError(failure.getMessage()
                + "\nFixture bridge and controls: " + web
                + "\nFixture metadata: " + fixtureFileMetadata(fixture)
                + "\nDirect native inspection after timeout: " + probeFixtureRecovery(fixture));
            diagnostic.initCause(failure);
            throw diagnostic;
        } finally {
            try { eval(screen, "window.__pmeFixtureRecovery?.restore()"); }
            catch (Exception ignored) { /* Preserve the original test result. */ }
        }
    }

    private static String probeFixtureRecovery(Fixture fixture) {
        CompletableFuture<String> result = new CompletableFuture<>();
        Thread probe = new Thread(() -> {
            try {
                Path root = fixture.root;
                BackupPlanStore plans = new BackupPlanStore(root.resolve("plans"));
                VerifiedBackupStore backups = new VerifiedBackupStore(root.resolve("backups"));
                BackupCheckpointStore checkpoints = new BackupCheckpointStore(root.resolve("checkpoints"), new BackupPreparation(plans, backups));
                DraftReviewStore reviews = new DraftReviewStore(root.resolve("reviews"), root.resolve("stages"), plans, checkpoints);
                PhotoWriteRecovery recovery = new PhotoWriteRecovery(reviews, fixture.journals, backups);
                Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
                PhotoWriteRecovery.Observation observed = recovery.inspect(fixture.id, new DocumentPhotoSource(context, fixture.uri));
                result.complete("state=" + observed.state + " matchesEditedSize=" + (observed.size == fixture.edited.length)
                    + " matchesEditedDigest=" + fixture.review.stagedSha256.equals(observed.sha256));
            } catch (Exception failed) {
                String message = failed.getMessage();
                String lock = "Another photo operation is running".equals(message) ? " (operation lock busy)"
                    : "Another operation is using this photo".equals(message) ? " (photo lock busy)" : "";
                StringBuilder causes = new StringBuilder(lock);
                for (Throwable cause = failed; cause != null; cause = cause.getCause()) {
                    StackTraceElement[] stack = cause.getStackTrace();
                    causes.append(" ").append(cause.getClass().getSimpleName());
                    if (stack.length > 0) causes.append(" at ").append(stack[0]);
                }
                result.complete(causes.toString());
            }
        }, "restore-fixture-inspection-probe");
        probe.setDaemon(true);
        probe.start();
        try {
            return result.get(5, TimeUnit.SECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return "diagnostic interrupted";
        } catch (Exception unavailable) {
            return unavailable.getClass().getSimpleName();
        } finally {
            if (!result.isDone()) probe.interrupt();
        }
    }

    private static void confirmRestore(ActivityScenario<MainActivity> screen, Fixture fixture) throws Exception {
        eval(screen, "window.confirm = message => message.startsWith("
            + quote("Restore the saved original for " + fixture.name + "?") + ")");
        click(screen, rowButton(writeRecord(fixture), "Restore original backup"));
    }

    private static String reviewRow(Fixture fixture) {
        return "[...document.querySelectorAll('li')].find(row => row.querySelector('strong')?.textContent === " + quote(fixture.name)
            + " && [...row.querySelectorAll('span')].some(span => span.textContent.startsWith('Current capture time: ')))";
    }

    private static String photoTile(Fixture fixture) {
        return "[...document.querySelectorAll('.photo-tile')].find(tile => tile.querySelector('span[title]')?.textContent.trim() === " + quote(fixture.name) + ")";
    }

    private static void waitForFixtureReview(ActivityScenario<MainActivity> screen, Fixture fixture, String time) throws Exception {
        String expected = "Current capture time: " + time + ".123";
        try {
            waitWeb(screen, "(() => { const row = " + reviewRow(fixture) + ";"
                + "if (row) return [...row.querySelectorAll('span')].some(span => span.textContent === " + quote(expected) + ");"
                + "const create = " + button(REVIEW) + ", recheck = " + button("Recheck sources") + ";"
                + "if ((" + photoTile(fixture) + ") && create && !create.disabled && !recheck) create.click();"
                + "return false; })()", "Expected an actual preview of the synthetic JPEG showing " + time + ".123", false);
        } catch (AssertionError failure) {
            AssertionError diagnostic = new AssertionError(failure.getMessage()
                + "\nFixture metadata: " + fixtureFileMetadata(fixture)
                + "\nNative scan: " + fixtureNativeScan(screen, fixture)
                + "\nReact fixture state: " + fixtureWebState(screen, fixture));
            diagnostic.initCause(failure);
            throw diagnostic;
        }
    }

    private static String fixtureFileMetadata(Fixture fixture) {
        try {
            byte[] bytes = fixture.read();
            ExifInterface exif = new ExifInterface(new ByteArrayInputStream(bytes));
            boolean granted = fixture.resolver.getPersistedUriPermissions().stream().anyMatch(permission ->
                fixture.uri.equals(permission.getUri()) && permission.isReadPermission() && permission.isWritePermission());
            return new JSONObject().put("name", fixture.name).put("size", bytes.length).put("grantPersisted", granted)
                .put("matchesOriginalBytes", java.util.Arrays.equals(bytes, fixture.original))
                .put("matchesEditedBytes", java.util.Arrays.equals(bytes, fixture.edited))
                .put("captureTime", exif.getAttribute(ExifInterface.TAG_DATETIME_ORIGINAL))
                .put("subseconds", exif.getAttribute(ExifInterface.TAG_SUBSEC_TIME_ORIGINAL)).toString();
        } catch (Exception unavailable) { return unavailable.getClass().getSimpleName(); }
    }

    private static String fixtureNativeScan(ActivityScenario<MainActivity> screen, Fixture fixture) {
        try {
            CompletableFuture<JSObject> result = new CompletableFuture<>();
            JSObject request = new JSObject();
            request.put("uris", new com.getcapacitor.JSArray().put(fixture.uri.toString()));
            screen.onActivity(activity -> currentPlugin(activity).resumePhotos(
                new PluginCall(null, "PhotoBrowser", "fixture-scan", "resumePhotos", request) {
                    @Override public void resolve(JSObject data) { result.complete(data); }
                    @Override public void reject(String message) { result.completeExceptionally(new IllegalStateException("Fixture scan rejected")); }
                    @Override public void reject(String message, Exception error) { reject(message); }
                }));
            JSObject response = result.get(5, TimeUnit.SECONDS);
            JSONArray photos = response.getJSONArray("photos");
            JSONObject facts = new JSONObject().put("photoCount", photos.length()).put("skipped", response.optInt("skipped"))
                .put("skipReasons", response.optJSONObject("skippedReasons")).put("persisted", response.optBoolean("persisted"));
            if (photos.length() == 1 && fixture.uri.toString().equals(photos.getJSONObject(0).optString("uri"))) {
                JSONObject photo = photos.getJSONObject(0);
                for (String key : new String[] {"name", "size", "modified", "metadataStatus", "captureTime", "subseconds"}) {
                    facts.put(key, photo.opt(key));
                }
            }
            return facts.toString();
        } catch (Exception unavailable) { return unavailable.getClass().getSimpleName(); }
    }

    private static String fixtureWebState(ActivityScenario<MainActivity> screen, Fixture fixture) {
        try {
            String uri = quote(fixture.uri.toString());
            return eval(screen, "(() => { const saved = " + BATCH + ", marker = " + MARKER
                + ", tile = " + photoTile(fixture) + ", row = " + reviewRow(fixture) + ";"
                + "const section = [...document.querySelectorAll('section')].find(section => section.querySelector('h2')?.textContent === 'Photos');"
                + "const fixedStatus = ['Saved photos rescanned.', 'Saved photos are unavailable.', 'Could not resume the saved photos.', 'Saved photos rescanned'];"
                + "const status = fixedStatus.find(message => section?.innerText.includes(message));"
                + "const create = " + button(REVIEW) + ", recheck = " + button("Recheck sources") + ";"
                + "return { fixtureTile: !!tile, snapshotAvailable: !!recheck, createDisabled: create?.disabled, status,"
                + " selectionContainsFixture: saved?.photoUris?.includes(" + uri + "), rescanLock: saved?.needsRescan?.includes(" + uri + "),"
                + " markerSettled: marker?.uris?.includes(" + uri + ") ? !!marker.settled : undefined,"
                + " fixturePreview: row ? [...row.querySelectorAll('span')].map(span => span.textContent)"
                + ".filter(text => /^(Current capture time: |EXIF offset: |Source check: )/.test(text)) : [] }; })()");
        } catch (Exception unavailable) { return unavailable.getClass().getSimpleName(); }
    }

    private static void rescanAndReview(ActivityScenario<MainActivity> screen, Fixture fixture, String time) throws Exception {
        click(screen, button(RESCAN));
        waitWeb(screen, MARKER + " === null && (" + BATCH + ")?.needsRescan?.length === 0"
            + " && (" + BATCH + ")?.moves?.[" + quote(fixture.uri.toString()) + "] === ''",
            "A post-worker scan did not acknowledge the fixture and reset its assignment");
        waitForFixtureReview(screen, fixture, time);
    }

    private static PhotoBrowserPlugin currentPlugin(MainActivity activity) {
        return (PhotoBrowserPlugin) activity.getBridge().getPlugin("PhotoBrowser").getInstance();
    }

    private static JSObject status(PhotoBrowserPlugin plugin, String id) {
        AtomicReference<JSObject> result = new AtomicReference<>();
        JSObject payload = new JSObject();
        if (id != null) payload.put("abandonMutationId", id);
        plugin.batchWriteStatus(new PluginCall(null, "PhotoBrowser", "fixture-status", "batchWriteStatus", payload) {
            @Override public void resolve(JSObject data) { result.set(data); }
        });
        assertNotNull("Expected actual native restore status", result.get());
        return result.get();
    }

    private static void waitNativeIdle(String id) throws Exception {
        long deadline = SystemClock.elapsedRealtime() + 20_000;
        PhotoBrowserPlugin probe = new PhotoBrowserPlugin();
        do {
            if (status(probe, id).optBoolean("sourceMutationIdle")) return;
            Thread.sleep(50);
        } while (SystemClock.elapsedRealtime() < deadline);
        fail("Old restore worker did not exit after test provider released its descriptor");
    }

    @Test public void replacementWebViewCannotAcknowledgeRescanWhileOldRestoreIsBlocked() throws Exception {
        assumeTrue(BuildConfig.WRITE_ACCEPTANCE && Build.VERSION.SDK_INT >= 29
            && ("ranchu".equals(Build.HARDWARE) || "goldfish".equals(Build.HARDWARE))
            && "true".equals(InstrumentationRegistry.getArguments().getString("pmeRestoreRace")));
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        Fixture fixture = new Fixture(context);
        String mutationId = null;
        boolean seeded = false;
        try (ActivityScenario<MainActivity> screen = ActivityScenario.launch(MainActivity.class)) {
            try {
                fixture.installSourceContext(screen);
                waitWeb(screen, READY + " && !!(" + button("Select photos") + ")", "React screen did not load");
                // reload() keeps the plugin, so let the initial inventory finish
                // before the next document requests its own list.
                waitWeb(screen, "!!(" + rowButton(writeRecord(fixture), "Check write record") + ")",
                    "The initial React screen did not list the fixture write record");
                assertEquals("true", eval(screen, "(() => { if (" + BATCH + " || " + MARKER + ") return false;"
                    + "localStorage.setItem('" + SELECTION + "', " + quote(fixture.selection().toString()) + "); return true; })()"));
                seeded = true;
                screen.onActivity(activity -> activity.getBridge().getWebView().reload());
                click(screen, button("Resume saved photos"));
                waitForFixtureReview(screen, fixture, EDITED_TIME);

                beginRestore(screen, fixture);
                fixture.control("arm", null);
                confirmRestore(screen, fixture);
                assertTrue("The actual restore worker never reached the provider latch", fixture.control("awaitEntered", null).getBoolean("entered"));
                JSONObject pending = new JSONObject(eval(screen, MARKER));
                mutationId = pending.getString("id");
                assertEquals("restore", pending.getString("kind"));
                assertEquals(fixture.uri.toString(), pending.getJSONArray("uris").getString(0));
                assertFalse(pending.optBoolean("settled"));

                AtomicReference<MainActivity> original = new AtomicReference<>();
                AtomicReference<WebView> oldWeb = new AtomicReference<>();
                AtomicReference<PhotoBrowserPlugin> oldPlugin = new AtomicReference<>(), newPlugin = new AtomicReference<>();
                screen.onActivity(activity -> {
                    original.set(activity);
                    oldWeb.set(activity.getBridge().getWebView());
                    oldPlugin.set(currentPlugin(activity));
                });
                assertFalse(status(oldPlugin.get(), mutationId).optBoolean("sourceMutationIdle"));
                screen.recreate();
                fixture.installSourceContext(screen);
                screen.onActivity(activity -> {
                    assertNotSame("The Activity must actually be replaced", original.get(), activity);
                    assertNotSame("The WebView must actually be replaced", oldWeb.get(), activity.getBridge().getWebView());
                    newPlugin.set(currentPlugin(activity));
                    assertNotSame("The plugin must actually be replaced", oldPlugin.get(), newPlugin.get());
                });
                JSObject nativeStatus = status(newPlugin.get(), mutationId);
                assertFalse("This is a restore, with no foreground batch", nativeStatus.optBoolean("running"));
                assertFalse("A replacement bridge must see the old restore", nativeStatus.optBoolean("sourceMutationIdle"));

                waitWeb(screen, "!!(" + button(RESCAN) + ")", "The replacement screen did not display its persisted rescan lock");
                // Observe only delegated calls from React's real polling code.
                eval(screen, "(() => { const cap = window.Capacitor, call = cap.nativePromise;"
                    + "cap.nativePromise = function(plugin, method, payload) { const pending = call.call(this, plugin, method, payload);"
                    + "if (plugin !== 'PhotoBrowser' || method !== 'batchWriteStatus' || payload?.abandonMutationId !== " + quote(mutationId)
                    + ") return pending; return pending.then(status => { window.__pmeRestorePoll = status; return status; }); }; })()");
                waitWeb(screen, "window.__pmeRestorePoll?.running === false && window.__pmeRestorePoll?.sourceMutationIdle === false",
                    "The replacement React screen did not receive authoritative active restore status");

                click(screen, button(RESCAN));
                waitWeb(screen, "document.body.innerText.includes('Saved photos rescanned.') && ("
                    + button(REVIEW) + ")?.disabled && (" + MARKER + ")?.id === " + quote(mutationId) + " && !(" + MARKER + ")?.settled"
                    + " && (" + BATCH + ")?.needsRescan?.includes(" + quote(fixture.uri.toString()) + ")",
                    "A real read scan during restore must retain the same pending marker and keep review blocked");
                assertFalse("The read scan must complete while the old worker is still blocked", status(newPlugin.get(), mutationId).optBoolean("sourceMutationIdle"));
                assertArrayEquals("The blocked provider must still expose the edited fixture", fixture.edited, fixture.read());

                fixture.control("release", null);
                waitNativeIdle(mutationId);
                waitWeb(screen, "window.__pmeRestorePoll?.sourceMutationIdle === true && (" + MARKER + ")?.settled === true",
                    "The replacement React screen did not settle after the worker exited");
                if (fixture.state() == EditJournalStore.State.RESTORED) {
                    rescanAndReview(screen, fixture, ORIGINAL_TIME);
                } else {
                    // Destroying the old plugin can interrupt its worker. Recovery
                    // remains available, and the first post-worker scan reads edited bytes.
                    rescanAndReview(screen, fixture, EDITED_TIME);
                    beginRestore(screen, fixture);
                    confirmRestore(screen, fixture);
                    waitWeb(screen, "document.body.innerText.includes('Original photo restored and checked') && (" + MARKER + ")?.settled === true",
                        "The replacement WebView did not finish a real retry");
                    rescanAndReview(screen, fixture, ORIGINAL_TIME);
                }
                assertEquals(EditJournalStore.State.RESTORED, fixture.state());
                assertTrue("Real UI recovery must freshly reopen the provider after closing its update session",
                    fixture.sourceContext.originalReads.get() > 0);
                assertArrayEquals("Recovery must restore the original synthetic JPEG byte for byte", fixture.original, fixture.read());
                click(screen, button("Forget saved photos"));
                waitWeb(screen, BATCH + " === null && " + MARKER + " === null", "The synthetic selection was not forgotten");
                seeded = false;
            } finally {
                fixture.control("release", null);
                waitNativeIdle(mutationId);
                // Remove only this test's keys if a failed assertion left them behind.
                if (seeded) eval(screen, "(() => {const saved = " + BATCH + ", marker = " + MARKER + ";"
                    + "if (saved?.photoUris?.length === 1 && saved.photoUris[0] === " + quote(fixture.uri.toString())
                    + ") localStorage.removeItem('" + SELECTION + "');"
                    + "if (marker?.uris?.length === 1 && marker.uris[0] === " + quote(fixture.uri.toString())
                    + ") localStorage.removeItem('" + MUTATION + "');})()");
            }
        } finally {
            fixture.restoreAndRemove();
        }
    }

    @Test public void fixtureOriginalAdapterReopensOnlyItsClosedSyntheticSource() throws Exception {
        assumeTrue(BuildConfig.WRITE_ACCEPTANCE && Build.VERSION.SDK_INT >= 29
            && ("ranchu".equals(Build.HARDWARE) || "goldfish".equals(Build.HARDWARE))
            && "true".equals(InstrumentationRegistry.getArguments().getString("pmeRestoreRace")));
        Fixture fixture = new Fixture(InstrumentationRegistry.getInstrumentation().getTargetContext());
        try {
            DocumentPhotoSource source = new DocumentPhotoSource(fixture.sourceContext, fixture.uri);
            try (MutablePhotoSource.UpdateSession update = source.openForUpdate()) {
                assertThrows("The adapter must reject verification through a still-open update session",
                    IllegalStateException.class, source::openOriginal);
            }
            try (OriginalBackupPreparer.Opened reopened = source.openOriginal()) {
                assertArrayEquals("The adapter must read the current edited provider file, not the saved original",
                    fixture.edited, reopened.stream().readAllBytes());
            }
            assertEquals(1, fixture.sourceContext.originalReads.get());
            assertThrows(SecurityException.class, () -> new MediaStoreOriginalSource(fixture.sourceContext,
                fixture.uri.buildUpon().appendPath("unrelated").build()).openOriginal());
            assertThrows(SecurityException.class, () -> new MediaStoreOriginalSource(fixture.sourceContext,
                Uri.parse("content://media/external/images/media/1")).openOriginal());
        } finally {
            fixture.restoreAndRemove();
        }
    }

    private static final class Fixture {
        final String id = UUID.randomUUID().toString().replace("-", "");
        final Uri controlUri = RestoreRaceFixtureProvider.controlUri(InstrumentationRegistry.getInstrumentation().getContext());
        final Uri uri = controlUri.buildUpon().appendPath(id).build();
        final String name = RestoreRaceFixtureProvider.name(id);
        final byte[] original, edited;
        final ContentResolver resolver;
        final Path root;
        final EditJournalStore journals;
        final PreparedDraftReview review;
        final RestoreRaceSourceContext sourceContext;

        Fixture(Context context) throws Exception {
            resolver = context.getContentResolver();
            root = context.getFilesDir().toPath().resolve("private-draft-reviews");
            Path image = Files.createTempFile(context.getCacheDir().toPath(), "pme-restore-race-", ".jpg");
            try {
                Bitmap bitmap = Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888);
                try (java.io.OutputStream stream = Files.newOutputStream(image)) {
                    assertTrue(bitmap.compress(Bitmap.CompressFormat.JPEG, 90, stream));
                } finally { bitmap.recycle(); }
                ExifInterface exif = new ExifInterface(image.toString());
                exif.setAttribute(ExifInterface.TAG_DATETIME_ORIGINAL, ORIGINAL_TIME);
                exif.setAttribute(ExifInterface.TAG_SUBSEC_TIME_ORIGINAL, "123");
                exif.saveAttributes();
                original = Files.readAllBytes(image);
            } finally { Files.deleteIfExists(image); }
            BackupPlanStore.Plan plan = new BackupPlanStore.Plan(id, uri.toString(), name, original.length,
                RestoreRaceFixtureProvider.MODIFIED, OriginalStreamDigest.read(new ByteArrayInputStream(original), original.length));
            OriginalBackupPreparer.Source source = new OriginalBackupPreparer.Source() {
                public String uri() { return uri.toString(); }
                public String name() { return name; }
                public OriginalBackupPreparer.Hints hints() { return new OriginalBackupPreparer.Hints(original.length, RestoreRaceFixtureProvider.MODIFIED); }
                public OriginalBackupPreparer.Opened openOriginal() {
                    ByteArrayInputStream bytes = new ByteArrayInputStream(original);
                    return new OriginalBackupPreparer.Opened() {
                        public long size() { return original.length; }
                        public InputStream stream() { return bytes; }
                        public void close() { }
                    };
                }
            };
            CaptureTimePlan time = CaptureTimePlan.create(ORIGINAL_TIME, "123", 10, "Asia/Singapore", true, null);
            review = new PrivateDraftWorkflow(root).prepare(plan, source, time, null,
                "Synthetic restore recreation", id, PrivateDraftWorkflow.requiredBytes(original.length));
            edited = Files.readAllBytes(root.resolve("stages").resolve(id + ".description.jpg"));
            assertFalse(java.util.Arrays.equals(original, edited));
            Bundle bytes = new Bundle(); bytes.putByteArray("jpeg", edited);
            control("create", bytes);
            resolver.takePersistableUriPermission(uri, RestoreRaceFixtureProvider.ACCESS);
            sourceContext = new RestoreRaceSourceContext(context, uri);
            journals = new EditJournalStore(root.resolve("journals"));
            try (EditJournalStore.Guard guard = journals.acquire(id)) {
                for (EditJournalStore.State step : new EditJournalStore.State[] { EditJournalStore.State.PREPARED,
                        EditJournalStore.State.WRITE_STARTED, EditJournalStore.State.OUTPUT_VERIFIED, EditJournalStore.State.COMMITTED }) {
                    journals.append(guard, review, step);
                }
            }
        }

        JSONObject selection() throws Exception {
            JSONObject item = new JSONObject().put("uri", uri.toString()).put("size", edited.length)
                .put("modified", RestoreRaceFixtureProvider.MODIFIED);
            return new JSONObject().put("photoUris", new JSONArray().put(uri.toString())).put("sources", new JSONArray().put(item))
                .put("needsRescan", new JSONArray()).put("moves", new JSONObject());
        }

        void installSourceContext(ActivityScenario<MainActivity> screen) {
            screen.onActivity(activity -> {
                try { sourceContext.install(activity); }
                catch (Exception unavailable) { throw new AssertionError("Could not install the test-only source adapter", unavailable); }
            });
        }

        Bundle control(String method, Bundle values) {
            Bundle result = resolver.call(controlUri, method, id, values);
            assertNotNull("The instrumentation APK must expose its fixture provider", result);
            return result;
        }

        byte[] read() throws Exception {
            try (InputStream bytes = resolver.openInputStream(uri)) {
                assertNotNull(bytes);
                return bytes.readAllBytes();
            }
        }

        EditJournalStore.State state() throws Exception {
            try (EditJournalStore.Guard guard = journals.acquire(id)) {
                return journals.read(guard, review).last();
            }
        }

        void restoreAndRemove() throws Exception {
            // Leave the synthetic image, journal and backup if the guard or
            // verification fails. An assertion failure must not erase evidence.
            Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
            control("release", null);
            waitNativeIdle(null);
            if (state() != EditJournalStore.State.RESTORED) {
                BackupPlanStore plans = new BackupPlanStore(root.resolve("plans"));
                VerifiedBackupStore backups = new VerifiedBackupStore(root.resolve("backups"));
                BackupCheckpointStore checkpoints = new BackupCheckpointStore(root.resolve("checkpoints"), new BackupPreparation(plans, backups));
                DraftReviewStore reviews = new DraftReviewStore(root.resolve("reviews"), root.resolve("stages"), plans, checkpoints);
                PhotoWriteRecovery recovery = new PhotoWriteRecovery(reviews, journals, backups);
                DocumentPhotoSource source = new DocumentPhotoSource(sourceContext, uri);
                recovery.restore(id, source, recovery.inspect(id, source));
            }
            assertArrayEquals("Keep all evidence if cleanup cannot verify the original bytes", original, read());
            try (EditJournalStore.OperationGuard operation = journals.acquireOperation()) {
                try (EditJournalStore.Guard guard = journals.acquire(id)) {
                    PrivateDraftInventory.discard(root, id, operation, guard);
                }
                try (java.nio.file.DirectoryStream<Path> files = Files.newDirectoryStream(root.resolve("journals"), id + ".*")) {
                    for (Path file : files) Files.delete(file);
                }
            }
            try { resolver.releasePersistableUriPermission(uri, RestoreRaceFixtureProvider.ACCESS); }
            catch (SecurityException forgottenByScreen) { /* The screen may have already released the saved grant. */ }
            control("remove", null);
        }
    }
}
