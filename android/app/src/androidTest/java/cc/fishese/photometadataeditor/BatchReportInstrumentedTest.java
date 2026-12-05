package cc.fishese.photometadataeditor;

import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import org.json.JSONObject;
import org.junit.Test;
import org.junit.runner.RunWith;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

@RunWith(AndroidJUnit4.class)
public final class BatchReportInstrumentedTest {
    private static final String BATCH_ID = "1".repeat(32);
    private static final String REVIEW_ID = "2".repeat(32);

    @Test public void reportsFilenameAndModificationTimeActionsForAnAvailablePlan() throws Exception {
        Path cache = InstrumentationRegistry.getInstrumentation().getTargetContext().getCacheDir().toPath();
        Path root = Files.createTempDirectory(cache, "batch-report-");
        Path plans = root.resolve("plans");
        Path backups = root.resolve("backups");
        Path checkpoints = root.resolve("checkpoints");
        try {
            BackupPreparation preparation = new BackupPreparation(new BackupPlanStore(plans), new VerifiedBackupStore(backups));
            BackupCheckpointStore checkpointStore = new BackupCheckpointStore(checkpoints, preparation);
            BackupPlanStore.Plan source = new BackupPlanStore.Plan(REVIEW_ID, "content://example/synthetic.jpg",
                "1700000000000.jpg", 2, 1700001000000L, "a".repeat(64));
            CaptureTimePlan time = CaptureTimePlan.create("2026:02:24 00:00:05", null, 10, "Asia/Singapore", true, null);
            PreparedDraftReview review = PreparedDraftReview.restore(source, time, null, null, "3".repeat(32),
                2, "b".repeat(64), StagedDescriptionVerifier.Status.MATCHES_DRAFT, Collections.emptyList(), root, checkpointStore);

            JSONObject report = reportFor(new BatchHistory.Item(REVIEW_ID, source.sourceName, BatchHistory.State.PENDING, review));
            assertEquals("photo-metadata-editor-batch-report", report.getString("format"));
            assertEquals(1, report.getInt("version"));
            JSONObject photo = report.getJSONArray("photos").getJSONObject(0);
            assertTrue(photo.getBoolean("planAvailable"));
            assertEquals("PENDING", photo.getString("recordedState"));
            assertEquals(source.sourceName, photo.getString("fileName"));
            assertEquals("2026:02:23 23:59:55", photo.getJSONObject("plannedTime").getString("correctedCaptureTime"));

            JSONObject fileName = photo.getJSONObject("plannedFileName");
            assertEquals("notRecorded", fileName.getString("action"));
            assertEquals(1, fileName.length());
            JSONObject modificationTime = photo.getJSONObject("plannedFileModificationTime");
            assertEquals("notRecorded", modificationTime.getString("action"));
            assertTrue(modificationTime.getBoolean("mayChangeOnWrite"));
            assertEquals(2, modificationTime.length());
            assertFalse(photo.toString().contains(Long.toString(source.modified)));
        } finally {
            Files.deleteIfExists(checkpoints);
            Files.deleteIfExists(backups);
            Files.deleteIfExists(plans);
            Files.delete(root);
        }
    }

    @Test public void omitsPlannedActionsWhenReviewIsUnavailable() throws Exception {
        JSONObject report = reportFor(new BatchHistory.Item(REVIEW_ID, null, BatchHistory.State.NEEDS_REVIEW, null));
        JSONObject photo = report.getJSONArray("photos").getJSONObject(0);
        assertFalse(photo.getBoolean("planAvailable"));
        assertFalse(photo.has("plannedFileName"));
        assertFalse(photo.has("plannedFileModificationTime"));
    }

    private static JSONObject reportFor(BatchHistory.Item item) throws Exception {
        BatchHistory.Batch batch = new BatchHistory.Batch(BATCH_ID, Collections.singletonList(item), null);
        return new JSONObject(BatchReport.create(batch, "2026-11-29T00:00:00Z"));
    }
}
