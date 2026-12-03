package cc.fishese.photometadataeditor;

import android.app.Activity;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.Intent;
import android.content.SharedPreferences;
import android.net.Uri;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import java.util.UUID;
import org.junit.After;
import org.junit.Test;
import org.junit.runner.RunWith;
import static org.junit.Assert.*;

@RunWith(AndroidJUnit4.class)
public class SelectedJsonImportInstrumentedTest {
    private final Context app = InstrumentationRegistry.getInstrumentation().getTargetContext();
    private final String testStore = "session-json-picker-test-" + UUID.randomUUID();
    private final Context context = new ContextWrapper(app) {
        @Override public Context getApplicationContext() { return this; }
        @Override public SharedPreferences getSharedPreferences(String name, int mode) {
            return super.getSharedPreferences(testStore, mode);
        }
    };

    @After public void cleanUp() {
        app.deleteSharedPreferences(testStore);
    }

    @Test public void restoredPickerKeepsItsTokenAndCancellationSurvivesRecreation() throws Exception {
        SelectedJsonImport before = new SelectedJsonImport(context);
        before.begin("first");
        assertThrows(IllegalStateException.class, () -> before.begin("second"));

        SelectedJsonImport restored = new SelectedJsonImport(context);
        restored.recoverPicker("first");
        assertEquals("waiting", restored.read().getString("status"));
        restored.accept("first", Activity.RESULT_CANCELED, null);
        assertEquals("cancelled", new SelectedJsonImport(context).read().getString("status"));
    }

    @Test public void interruptedPickerReportsErrorAndOldResultsCannotChangeTheNextImport() throws Exception {
        SelectedJsonImport store = new SelectedJsonImport(context);
        store.begin("first");
        store.recoverPicker(null);
        assertEquals("error", store.read().getString("status"));
        store.clear("first");
        store.begin("second");
        store.accept("first", Activity.RESULT_CANCELED, null);
        store.clear("first");
        assertEquals("second", store.read().getString("id"));
        assertEquals("waiting", store.read().getString("status"));

        store.accept("second", Activity.RESULT_OK, new Intent().setData(Uri.parse("file:///synthetic.json")));
        assertEquals("error", store.read().getString("status"));
        store.clear("second");
        assertEquals("idle", store.read().getString("status"));
    }
}
