package cc.fishese.photometadataeditor;

import android.content.Context;
import android.content.ContextWrapper;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.stream.Stream;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

@RunWith(AndroidJUnit4.class)
public class HistoryGalleryGuardInstrumentedTest {
    private static final String ID = "0123456789abcdef0123456789abcdef";
    private static final String OTHER_ID = "fedcba9876543210fedcba9876543210";
    private static final String DIGEST = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa";
    private static final String URI = "content://example/synthetic.jpg";

    private Context context;
    private Path fixture;
    private Path root;
    private EditJournalStore journals;
    private CommittedHistoryStore history;

    @Before public void createFixture() throws Exception {
        context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        fixture = Files.createTempDirectory(context.getCacheDir().toPath(), "checked-history-gallery-");
        root = fixture.resolve("drafts");
        BackupPlanStore plans = new BackupPlanStore(root.resolve("plans"));
        VerifiedBackupStore backups = new VerifiedBackupStore(root.resolve("backups"));
        BackupCheckpointStore checkpoints = new BackupCheckpointStore(root.resolve("checkpoints"), new BackupPreparation(plans, backups));
        DraftReviewStore reviews = new DraftReviewStore(root.resolve("reviews"), root.resolve("stages"), plans, checkpoints);
        journals = new EditJournalStore(root.resolve("journals"));
        history = new CommittedHistoryStore(root, reviews, journals, backups);
    }

    @After public void removeFixture() throws IOException {
        if (fixture == null) return;
        try (Stream<Path> paths = Files.walk(fixture)) {
            for (Path path : (Iterable<Path>) paths.sorted(Comparator.reverseOrder())::iterator) {
                Files.delete(path);
            }
        }
    }

    @Test public void historyChecksOperationBeforeAcquiringPhotoOrListingRecords() throws Exception {
        EditJournalStore other = new EditJournalStore(fixture.resolve("other").resolve("journals"));
        try (EditJournalStore.OperationGuard operation = other.acquireOperation()) {
            assertThrows(IOException.class, () -> history.record(operation, ID));
        }
        assertThrows(IOException.class, () -> history.record(null, ID));

        try (EditJournalStore.OperationGuard operation = journals.acquireOperation()) {
            assertThrows(IOException.class, () -> history.find(null));
            Path lock = root.resolve("journals").resolve("operation.lock");
            Files.move(lock, root.resolve("retired-operation.lock"));
            Files.createFile(lock);
            IOException changed = assertThrows(IOException.class, () -> history.record(operation, ID));
            assertEquals("Photo operation lock file changed", changed.getMessage());
        }

        assertFalse(Files.exists(root.resolve("journals").resolve(ID + ".lock")));
        assertTrue(history.find(null).isEmpty());
        try (Stream<Path> records = Files.list(root.resolve("committed-history"))) {
            assertEquals(0, records.count());
        }
    }

    @Test public void committedRefreshRejectsForeignGuardBeforeAcquiringPhoto() throws Exception {
        AndroidBatchWorkflow workflow = new AndroidBatchWorkflow(context, root);
        try (EditJournalStore.OperationGuard foreign = journals.acquireOperation()) {
            IOException changed = assertThrows(IOException.class, () -> workflow.refreshCommitted(foreign, ID));
            assertEquals("Photo operation lock is unavailable for this operation", changed.getMessage());
            assertThrows(IOException.class, () -> workflow.refreshRestored(ID));
            assertThrows(IOException.class, () -> workflow.refreshRecordedPhoto(ID, URI, EditJournalStore.State.COMMITTED));
        }
        assertFalse(Files.exists(root.resolve("journals").resolve(ID + ".lock")));
    }

    @Test public void scannerRequiresJournalSyncBeforeProviderResolution() throws Exception {
        BackupPlanStore.Plan plan = new BackupPlanStore.Plan(ID, URI, "synthetic.jpg", 1, 0, DIGEST);
        Context noProvider = new ContextWrapper(context) {
            @Override public Context getApplicationContext() {
                throw new AssertionError("Provider resolver was created without a successful journal sync");
            }
        };
        IOException injected = new IOException("Injected journal directory sync failure");
        EditJournalStore store = EditJournalStore.withDirectorySyncProbeForTest(root.resolve("journals"), () -> { throw injected; });
        try (EditJournalStore.OperationGuard operation = store.acquireOperation();
             EditJournalStore.Guard photo = store.acquire(ID)) {
            assertEquals(injected, assertThrows(IOException.class,
                () -> GalleryRefresher.refresh(root, operation, photo, noProvider, plan, DIGEST, 1)));
        }
    }

    @Test public void scannerRejectsMismatchedAndReplacedLocksBeforeProviderResolution() throws Exception {
        BackupPlanStore.Plan plan = new BackupPlanStore.Plan(ID, URI, "synthetic.jpg", 1, 0, DIGEST);
        Context noProvider = new ContextWrapper(context) {
            @Override public Context getApplicationContext() {
                throw new AssertionError("Provider resolver was created without live photo locks");
            }
        };
        try (EditJournalStore.OperationGuard operation = journals.acquireOperation();
             EditJournalStore.Guard otherPhoto = journals.acquire(OTHER_ID);
             EditJournalStore.Guard photo = journals.acquire(ID)) {
            assertThrows(IOException.class,
                () -> GalleryRefresher.refresh(root, operation, otherPhoto, noProvider, plan, DIGEST, 1));
            Path lock = root.resolve("journals").resolve(ID + ".lock");
            Files.move(lock, lock.resolveSibling("retired-photo.lock"));
            Files.createFile(lock);
            IOException changed = assertThrows(IOException.class,
                () -> GalleryRefresher.refresh(root, operation, photo, noProvider, plan, DIGEST, 1));
            assertEquals("Photo journal lock file changed", changed.getMessage());
        }
    }
}
