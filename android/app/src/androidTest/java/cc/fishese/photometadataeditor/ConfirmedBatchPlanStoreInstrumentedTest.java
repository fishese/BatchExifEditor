package cc.fishese.photometadataeditor;

import android.graphics.Bitmap;
import androidx.exifinterface.media.ExifInterface;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.stream.Stream;
import org.junit.Test;
import org.junit.runner.RunWith;
import static org.junit.Assert.*;

@RunWith(AndroidJUnit4.class)
public final class ConfirmedBatchPlanStoreInstrumentedTest {
    static final String PHOTO_ID = "11111111111111111111111111111111";
    private static final String DIRECT_BATCH = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa";
    private static final String RESUME_BATCH = "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb";
    private static final String CONFIRMED_BATCH = "cccccccccccccccccccccccccccccccc";
    private static final String NEW_BATCH = "dddddddddddddddddddddddddddddddd";

    static void prepareReview(Path root) throws Exception {
        Path original = root.resolve("synthetic.jpg");
        Bitmap bitmap = Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888);
        try (OutputStream out = Files.newOutputStream(original)) {
            assertTrue(bitmap.compress(Bitmap.CompressFormat.JPEG, 90, out));
        } finally {
            bitmap.recycle();
        }
        ExifInterface exif = new ExifInterface(original.toString());
        exif.setAttribute(ExifInterface.TAG_DATETIME_ORIGINAL, "2026:02:24 00:00:05");
        exif.saveAttributes();
        byte[] bytes = Files.readAllBytes(original);
        String uri = "content://example/synthetic";
        String name = original.getFileName().toString();
        OriginalBackupPreparer.Source source = new OriginalBackupPreparer.Source() {
            public String uri() { return uri; }
            public String name() { return name; }
            public OriginalBackupPreparer.Hints hints() {
                return new OriginalBackupPreparer.Hints(bytes.length, 42);
            }
            public OriginalBackupPreparer.Opened openOriginal() {
                ByteArrayInputStream input = new ByteArrayInputStream(bytes);
                return new OriginalBackupPreparer.Opened() {
                    public long size() { return bytes.length; }
                    public InputStream stream() { return input; }
                    public void close() throws IOException { input.close(); }
                };
            }
        };
        String digest = OriginalStreamDigest.read(new ByteArrayInputStream(bytes), bytes.length);
        BackupPlanStore.Plan plan = new BackupPlanStore.Plan(PHOTO_ID, uri, name, bytes.length, 42, digest);
        CaptureTimePlan time = CaptureTimePlan.create("2026:02:24 00:00:05", null, 10, "Asia/Singapore", true, null);
        new PrivateDraftWorkflow(root).prepare(plan, source, time, null, "Synthetic batch review", PHOTO_ID,
            PrivateDraftWorkflow.requiredBytes(bytes.length));
    }

    private static ConfirmedBatchPlanStore store(Path root) throws Exception {
        prepareReview(root);
        BackupPlanStore plans = new BackupPlanStore(root.resolve("plans"));
        VerifiedBackupStore backups = new VerifiedBackupStore(root.resolve("backups"));
        BackupCheckpointStore checkpoints = new BackupCheckpointStore(root.resolve("checkpoints"),
            new BackupPreparation(plans, backups));
        DraftReviewStore reviews = new DraftReviewStore(root.resolve("reviews"), root.resolve("stages"), plans, checkpoints);
        return new ConfirmedBatchPlanStore(root.resolve("batches"), reviews, new EditJournalStore(root.resolve("journals")));
    }

    @Test public void timestampEvidenceBlocksPublicationAndResumeButAllowsReadingApproval() throws Exception {
        Path cache = InstrumentationRegistry.getInstrumentation().getTargetContext().getCacheDir().toPath();
        Path root = Files.createTempDirectory(cache, "batch-plan-timestamp-");
        try {
            ConfirmedBatchPlanStore batches = store(root);
            Path directory = root.resolve("batches");
            List<String> items = Collections.singletonList(PHOTO_ID);
            ConfirmedBatchPlanStore.Plan direct = batches.create(DIRECT_BATCH, items);
            ConfirmedBatchPlanStore.Plan pending = batches.create(RESUME_BATCH, items);
            ConfirmedBatchPlanStore.Plan confirmed = batches.create(CONFIRMED_BATCH, items);
            batches.confirm(confirmed.id, confirmed.token);
            Path savedPlan = directory.resolve(confirmed.id + ".batch");
            Path savedApproval = directory.resolve(confirmed.id + ".confirmed");
            byte[] planBytes = Files.readAllBytes(savedPlan);
            byte[] approvalBytes = Files.readAllBytes(savedApproval);
            byte[] evidenceBytes = {1, 2, 3};
            Path evidence = Files.write(Files.createDirectory(root.resolve("timestamp-transactions"))
                .resolve("synthetic.partial"), evidenceBytes);

            LegacyTimestampQuarantine.Blocked blocked = assertThrows(LegacyTimestampQuarantine.Blocked.class,
                () -> batches.create(NEW_BATCH, items));
            assertEquals(LegacyTimestampQuarantine.Kind.TIMESTAMP_EVIDENCE, blocked.observation.kind);
            assertThrows(LegacyTimestampQuarantine.Blocked.class, () -> batches.confirm(direct.id, direct.token));
            assertThrows(LegacyTimestampQuarantine.Blocked.class, () -> batches.confirmOrResume(pending.id, pending.token));
            assertThrows(LegacyTimestampQuarantine.Blocked.class, () -> batches.confirmOrResume(confirmed.id, confirmed.token));

            assertFalse(Files.exists(directory.resolve(NEW_BATCH + ".lock")));
            assertFalse(Files.exists(directory.resolve(NEW_BATCH + ".batch")));
            assertEquals(Collections.singletonList(confirmed.id), batches.confirmedIds());
            assertEquals(confirmed.token, batches.withConfirmed(confirmed.id, plan -> plan.token));
            assertEquals(pending.token, batches.read(pending.id).token);
            assertArrayEquals(planBytes, Files.readAllBytes(savedPlan));
            assertArrayEquals(approvalBytes, Files.readAllBytes(savedApproval));
            assertArrayEquals(evidenceBytes, Files.readAllBytes(evidence));
            try (Stream<Path> entries = Files.list(directory)) {
                assertFalse(entries.anyMatch(path -> path.getFileName().toString().endsWith(".partial")));
            }
        } finally {
            try (Stream<Path> paths = Files.walk(root)) {
                for (Path path : (Iterable<Path>) paths.sorted(Comparator.reverseOrder())::iterator) Files.delete(path);
            }
        }
    }

    @Test public void sharedOperationBlocksBatchPublicationAndResumeUntilReleased() throws Exception {
        Path cache = InstrumentationRegistry.getInstrumentation().getTargetContext().getCacheDir().toPath();
        Path root = Files.createTempDirectory(cache, "batch-plan-operation-");
        try {
            ConfirmedBatchPlanStore batches = store(root);
            Path directory = root.resolve("batches");
            List<String> items = Collections.singletonList(PHOTO_ID);
            ConfirmedBatchPlanStore.Plan direct = batches.create(DIRECT_BATCH, items);
            ConfirmedBatchPlanStore.Plan pending = batches.create(RESUME_BATCH, items);
            ConfirmedBatchPlanStore.Plan confirmed = batches.create(CONFIRMED_BATCH, items);
            batches.confirm(confirmed.id, confirmed.token);
            Path savedApproval = directory.resolve(confirmed.id + ".confirmed");
            byte[] approval = Files.readAllBytes(savedApproval);

            EditJournalStore contender = new EditJournalStore(root.resolve("journals"));
            try (EditJournalStore.OperationGuard held = contender.acquireOperation()) {
                assertThrows(IOException.class, () -> batches.create(NEW_BATCH, items));
                assertThrows(IOException.class, () -> batches.confirm(direct.id, direct.token));
                assertThrows(IOException.class, () -> batches.confirmOrResume(pending.id, pending.token));
                assertThrows(IOException.class, () -> batches.confirmOrResume(confirmed.id, confirmed.token));
                contender.requireOperation(held);

                assertFalse(Files.exists(directory.resolve(NEW_BATCH + ".lock")));
                assertFalse(Files.exists(directory.resolve(NEW_BATCH + ".batch")));
                assertEquals(Collections.singletonList(confirmed.id), batches.confirmedIds());
                assertEquals(pending.token, batches.read(pending.id).token);
                try (Stream<Path> entries = Files.list(directory)) {
                    assertFalse(entries.anyMatch(path -> path.getFileName().toString().endsWith(".partial")));
                }
                assertArrayEquals(approval, Files.readAllBytes(savedApproval));
            }

            assertEquals(NEW_BATCH, batches.create(NEW_BATCH, items).id);
            batches.confirm(direct.id, direct.token);
            batches.confirmOrResume(pending.id, pending.token);
            batches.confirmOrResume(confirmed.id, confirmed.token);
            assertEquals(direct.token, batches.readConfirmed(direct.id).token);
            assertEquals(pending.token, batches.readConfirmed(pending.id).token);
            assertEquals(confirmed.token, batches.readConfirmed(confirmed.id).token);
            assertArrayEquals(approval, Files.readAllBytes(savedApproval));
        } finally {
            try (Stream<Path> paths = Files.walk(root)) {
                for (Path path : (Iterable<Path>) paths.sorted(Comparator.reverseOrder())::iterator) Files.delete(path);
            }
        }
    }
}
