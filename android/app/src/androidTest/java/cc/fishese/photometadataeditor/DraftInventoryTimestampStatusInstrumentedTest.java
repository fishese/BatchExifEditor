package cc.fishese.photometadataeditor;

import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import com.getcapacitor.JSObject;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.stream.Stream;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;

@RunWith(AndroidJUnit4.class)
public class DraftInventoryTimestampStatusInstrumentedTest {
    private static final String REVIEW_ID = "0123456789abcdef0123456789abcdef";
    private Path fixture;
    private Path root;

    @Before public void createFixture() throws IOException {
        Path cache = InstrumentationRegistry.getInstrumentation().getTargetContext().getCacheDir().toPath();
        fixture = Files.createTempDirectory(cache, "draft-inventory-status-");
        root = fixture.resolve("drafts");
    }

    @After public void removeFixture() throws IOException {
        if (fixture == null) return;
        try (Stream<Path> paths = Files.walk(fixture)) {
            for (Path path : (Iterable<Path>) paths.sorted(Comparator.reverseOrder())::iterator) {
                Files.delete(path);
            }
        }
    }

    @Test public void clearRootReturnsEmptyInventory() throws Exception {
        JSObject response = PhotoBrowserPlugin.draftInventoryResponse(root);

        assertEquals("CLEAR", response.getString("timestampEvidenceStatus"));
        assertEquals(0, response.getJSONArray("items").length());
    }

    @Test public void namespaceEvidenceIsReportedWithNoLegacyRows() throws Exception {
        Path timestamps = Files.createDirectories(root.resolve("timestamp-transactions"));
        Files.createFile(timestamps.resolve("timestamp-operation.lock"));

        JSObject response = PhotoBrowserPlugin.draftInventoryResponse(root);

        assertEquals("TIMESTAMP_EVIDENCE_REQUIRES_REVIEW", response.getString("timestampEvidenceStatus"));
        assertEquals(0, response.getJSONArray("items").length());
    }

    @Test public void busyOperationKeepsReadableDraftRows() throws Exception {
        Path stages = Files.createDirectories(root.resolve("stages"));
        Files.write(stages.resolve(REVIEW_ID + ".description.jpg"), new byte[] {1, 2, 3});
        EditJournalStore journals = new EditJournalStore(root.resolve("journals"));

        try (EditJournalStore.OperationGuard operation = journals.acquireOperation()) {
            JSObject response = PhotoBrowserPlugin.draftInventoryResponse(root);

            assertEquals("STORAGE_UNTRUSTED", response.getString("timestampEvidenceStatus"));
            JSONArray items = response.getJSONArray("items");
            assertEquals(1, items.length());
            JSONObject row = items.getJSONObject(0);
            assertEquals(REVIEW_ID, row.getString("reviewId"));
            assertEquals(3, row.getLong("bytes"));
        }

        assertEquals("CLEAR", PhotoBrowserPlugin.draftInventoryResponse(root).getString("timestampEvidenceStatus"));
    }

    @Test public void invalidNamespaceKeepsReadableEmptyInventory() throws Exception {
        Files.createDirectories(root);
        Files.createFile(root.resolve("timestamp-transactions"));

        JSObject response = PhotoBrowserPlugin.draftInventoryResponse(root);

        assertEquals("STORAGE_UNTRUSTED", response.getString("timestampEvidenceStatus"));
        assertEquals(0, response.getJSONArray("items").length());
    }

    @Test public void unreadableInventoryDoesNotReportClearOrReturnEmptyRows() throws Exception {
        Files.createDirectories(root);
        Files.createFile(root.resolve("stages"));

        JSObject response = PhotoBrowserPlugin.draftInventoryResponse(root);

        assertEquals("STORAGE_UNTRUSTED", response.getString("timestampEvidenceStatus"));
        assertFalse(response.has("items"));
    }
}
