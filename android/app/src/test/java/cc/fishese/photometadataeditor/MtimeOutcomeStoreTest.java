package cc.fishese.photometadataeditor;

import android.content.SharedPreferences;
import java.io.IOException;
import java.lang.reflect.Proxy;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import org.junit.Test;
import static org.junit.Assert.*;

public final class MtimeOutcomeStoreTest {
    @Test public void preservesRequestedStartedAndVerifiedOutcomes() throws Exception {
        Map<String, String> values = new HashMap<>();
        SharedPreferences.Editor editor = (SharedPreferences.Editor) Proxy.newProxyInstance(
            getClass().getClassLoader(), new Class<?>[]{SharedPreferences.Editor.class}, (proxy, method, args) -> {
                if (method.getName().equals("putString")) { values.put((String) args[0], (String) args[1]); return proxy; }
                if (method.getName().equals("commit")) return true;
                throw new UnsupportedOperationException(method.getName());
            });
        SharedPreferences prefs = (SharedPreferences) Proxy.newProxyInstance(getClass().getClassLoader(),
            new Class<?>[]{SharedPreferences.class}, (proxy, method, args) -> {
                if (method.getName().equals("edit")) return editor;
                if (method.getName().equals("getString")) return values.getOrDefault((String) args[0], (String) args[1]);
                throw new UnsupportedOperationException(method.getName());
            });
        MtimeOutcomeStore store = new MtimeOutcomeStore(prefs);
        String batch = "a".repeat(32), photo = "b".repeat(32);
        store.request(batch, Collections.singletonList(new BatchHistory.Item(photo, "x.jpg", BatchHistory.State.PENDING, null)));
        assertEquals("REQUESTED", store.read(batch, photo));
        store.record(batch, photo, "STARTED");
        assertEquals("STARTED", new MtimeOutcomeStore(prefs).read(batch, photo));
        store.record(batch, photo, "UPDATED");
        assertEquals("UPDATED", store.read(batch, photo));
        values.put(batch + "." + photo, "unexpected");
        assertEquals("UNVERIFIED", store.read(batch, photo));
    }

    @Test public void failedCommitIsReported() throws Exception {
        SharedPreferences.Editor editor = (SharedPreferences.Editor) Proxy.newProxyInstance(
            getClass().getClassLoader(), new Class<?>[]{SharedPreferences.Editor.class}, (proxy, method, args) ->
                method.getName().equals("putString") ? proxy : false);
        SharedPreferences prefs = (SharedPreferences) Proxy.newProxyInstance(getClass().getClassLoader(),
            new Class<?>[]{SharedPreferences.class}, (proxy, method, args) -> editor);
        try {
            new MtimeOutcomeStore(prefs).record("a".repeat(32), "b".repeat(32), "STARTED");
            fail("Expected failed persistence");
        } catch (IOException expected) { assertTrue(expected.getMessage().contains("outcome")); }
    }
}
