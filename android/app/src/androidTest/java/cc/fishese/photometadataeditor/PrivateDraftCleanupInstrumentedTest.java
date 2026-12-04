package cc.fishese.photometadataeditor;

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
import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

@RunWith(AndroidJUnit4.class)
public class PrivateDraftCleanupInstrumentedTest {
    private static final String ID = "0123456789abcdef0123456789abcdef";
    private static final String OTHER_ID = "fedcba9876543210fedcba9876543210";
    private Path fixture;
    private Path root;
    private Path stage;
    private Path backup;
    private EditJournalStore journals;

    @Before public void createFixture() throws Exception {
        Path cache = InstrumentationRegistry.getInstrumentation().getTargetContext().getCacheDir().toPath();
        fixture = Files.createTempDirectory(cache, "draft-cleanup-");
        root = fixture.resolve("drafts");
        new PrivateDraftWorkflow(root);
        journals = new EditJournalStore(root.resolve("journals"));
        stage = root.resolve("stages").resolve(ID + ".description.jpg");
        backup = root.resolve("backups").resolve(ID + ".data");
        Files.write(stage, new byte[] {1});
        Files.write(backup, new byte[] {2});
    }

    @After public void removeFixture() throws IOException {
        if (fixture == null) return;
        try (Stream<Path> paths = Files.walk(fixture)) {
            for (Path path : (Iterable<Path>) paths.sorted(Comparator.reverseOrder())::iterator) {
                Files.delete(path);
            }
        }
    }

    private void assertDeletionRejected(EditJournalStore.OperationGuard operation, EditJournalStore.Guard photo)
        throws IOException {
        assertThrows(IOException.class, () -> PrivateDraftInventory.discard(root, ID, operation, photo));
        assertThrows(IOException.class, () -> PrivateDraftInventory.discardResolvedCopies(root, ID, operation, photo));
        assertArrayEquals(new byte[] {1}, Files.readAllBytes(stage));
        assertArrayEquals(new byte[] {2}, Files.readAllBytes(backup));
    }

    @Test public void rejectsMissingClosedAndMismatchedGuards() throws Exception {
        Path other = fixture.resolve("other-drafts");
        EditJournalStore otherStore = new EditJournalStore(other.resolve("journals"));
        try (EditJournalStore.OperationGuard operation = otherStore.acquireOperation();
             EditJournalStore.Guard photo = otherStore.acquire(ID)) {
            assertDeletionRejected(operation, photo);
        }

        EditJournalStore.OperationGuard closedOperation = journals.acquireOperation();
        closedOperation.close();
        try (EditJournalStore.OperationGuard operation = journals.acquireOperation();
             EditJournalStore.Guard wrongPhoto = journals.acquire(OTHER_ID)) {
            assertDeletionRejected(operation, wrongPhoto);
            assertDeletionRejected(operation, null);
            EditJournalStore anotherInstance = new EditJournalStore(root.resolve("journals"));
            try (EditJournalStore.Guard photo = anotherInstance.acquire(ID)) {
                assertDeletionRejected(operation, photo);
            }

            EditJournalStore.Guard closedPhoto = journals.acquire(ID);
            closedPhoto.close();
            assertDeletionRejected(operation, closedPhoto);
            try (EditJournalStore.Guard photo = journals.acquire(ID)) {
                assertDeletionRejected(closedOperation, photo);
                assertDeletionRejected(null, photo);
                PrivateDraftInventory.discard(root, ID, operation, photo);
            }
        }
        assertFalse(Files.exists(stage));
        assertFalse(Files.exists(backup));
    }

    @Test public void rejectsAReplacedPhotoLockAndAllowsRetryWithLiveGuards() throws Exception {
        try (EditJournalStore.OperationGuard operation = journals.acquireOperation();
             EditJournalStore.Guard photo = journals.acquire(ID)) {
            Path lock = root.resolve("journals").resolve(ID + ".lock");
            Files.move(lock, lock.resolveSibling(ID + ".retired-lock"));
            Files.createFile(lock);
            assertDeletionRejected(operation, photo);
        }
        try (EditJournalStore.OperationGuard operation = journals.acquireOperation();
             EditJournalStore.Guard photo = journals.acquire(ID)) {
            PrivateDraftInventory.discardResolvedCopies(root, ID, operation, photo);
        }
        assertFalse(Files.exists(stage));
        assertFalse(Files.exists(backup));
    }

    @Test public void resolvedCleanupKeepsBackupLastAndResumesAfterFailure() throws Exception {
        Path record = root.resolve("backups").resolve(ID + ".record");
        Files.createDirectory(record);
        try (EditJournalStore.OperationGuard operation = journals.acquireOperation();
             EditJournalStore.Guard photo = journals.acquire(ID)) {
            IOException failure = assertThrows(IOException.class,
                () -> PrivateDraftInventory.discardResolvedCopies(root, ID, operation, photo));
            assertEquals("Private copy requires review", failure.getMessage());
        }
        assertFalse(Files.exists(stage));
        assertTrue(Files.isDirectory(record));
        assertArrayEquals(new byte[] {2}, Files.readAllBytes(backup));

        Files.delete(record);
        Files.write(record, new byte[] {3});
        try (EditJournalStore.OperationGuard operation = journals.acquireOperation();
             EditJournalStore.Guard photo = journals.acquire(ID)) {
            PrivateDraftInventory.discardResolvedCopies(root, ID, operation, photo);
        }
        assertFalse(Files.exists(record));
        assertFalse(Files.exists(backup));
    }

    @Test public void discardIncompleteRefusesCompletedReviewsAndJournalsButCleansOrphans() throws Exception {
        PrivateDraftWorkflow workflow = new PrivateDraftWorkflow(root);
        Path reviewFile = root.resolve("reviews").resolve(ID + ".review");
        Files.write(reviewFile, new byte[] {9});
        assertThrows(IOException.class, () -> workflow.discardIncomplete(ID));
        assertTrue(Files.exists(backup));

        Files.delete(reviewFile);
        Path partialJournal = root.resolve("journals").resolve(ID + ".00.partial");
        Files.write(partialJournal, new byte[] {7});
        assertThrows(IOException.class, () -> workflow.discardIncomplete(ID));
        assertTrue(Files.exists(backup));

        Files.delete(partialJournal);
        workflow.discardIncomplete(ID);
        assertFalse(Files.exists(stage));
        assertFalse(Files.exists(backup));
    }
}
