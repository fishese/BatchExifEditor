package cc.fishese.photometadataeditor;

import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.Collections;
import java.util.Comparator;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import org.junit.Test;
import org.junit.runner.RunWith;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

@RunWith(AndroidJUnit4.class)
public final class EditJournalPhotoGuardInstrumentedTest {
    private static final String ID = "1".repeat(32);
    private static final String PHOTO_LOCK = ID + ".lock";
    private static final String OPERATION_LOCK = "operation.lock";

    private static final class Fixture implements AutoCloseable {
        final Path root;
        final Path directory;
        final Path prepared;
        final PreparedDraftReview review;

        Fixture() throws Exception {
            Path cache = InstrumentationRegistry.getInstrumentation().getTargetContext().getCacheDir().toPath();
            root = Files.createTempDirectory(cache, "pme-photo-journal-guard-");
            directory = root.resolve("journals");
            prepared = directory.resolve(ID + ".00.journal");
            Path stages = Files.createDirectory(root.resolve("stages"));
            byte[] bytes = {(byte) 0xff, (byte) 0xd8, (byte) 0xff, (byte) 0xd9};
            Path reference = Files.write(stages.resolve(ID + ".reference.jpg"), bytes);
            Files.write(stages.resolve(ID + ".description.jpg"), bytes);
            String digest = VerifiedBackupStore.digest(reference, bytes.length);
            BackupPlanStore.Plan plan = new BackupPlanStore.Plan(
                ID, "content://example/guard.jpg", "guard.jpg", bytes.length, 0, digest);
            BackupPreparation preparation = new BackupPreparation(new BackupPlanStore(root.resolve("plans")),
                new VerifiedBackupStore(root.resolve("backups")));
            BackupCheckpointStore checkpoints = new BackupCheckpointStore(root.resolve("checkpoints"), preparation);
            OriginalBackupPreparer.Source original = new OriginalBackupPreparer.Source() {
                @Override public String uri() { return plan.sourceUri; }
                @Override public OriginalBackupPreparer.Hints hints() {
                    return new OriginalBackupPreparer.Hints(plan.size, plan.modified);
                }
                @Override public OriginalBackupPreparer.Opened openOriginal() {
                    return new OriginalBackupPreparer.Opened() {
                        private final ByteArrayInputStream stream = new ByteArrayInputStream(bytes);
                        @Override public long size() { return bytes.length; }
                        @Override public ByteArrayInputStream stream() { return stream; }
                        @Override public void close() throws IOException { stream.close(); }
                    };
                }
            };
            checkpoints.record(new OriginalBackupPreparer(preparation).prepare(plan, original));
            CaptureTimePlan time = CaptureTimePlan.create("2026:02:24 00:00:05", "123", 10, "Asia/Singapore", true, null);
            review = PreparedDraftReview.restore(plan, time, null, null, "2".repeat(32), bytes.length, digest,
                StagedDescriptionVerifier.Status.MATCHES_DRAFT, Collections.emptyList(), stages, checkpoints);
            assertTrue(review.matchesPrivateCopies());
        }

        long countPartials() throws IOException {
            try (Stream<Path> records = Files.list(directory)) {
                return records.filter(path -> path.getFileName().toString().endsWith(".partial")).count();
            }
        }

        void replaceLock(String filename) throws IOException {
            Path lock = directory.resolve(filename);
            Files.move(lock, root.resolve("retired-lock"));
            Files.createFile(lock);
        }

        @Override public void close() throws IOException {
            try (Stream<Path> files = Files.walk(root)) {
                for (Path file : files.sorted(Comparator.reverseOrder()).toArray(Path[]::new)) Files.delete(file);
            }
        }
    }

    @Test public void rejectsPhotoGuardFromAnotherStoreWithSameId() throws Exception {
        try (Fixture fixture = new Fixture()) {
            EditJournalStore store = new EditJournalStore(fixture.directory);
            EditJournalStore sameDirectory = new EditJournalStore(fixture.directory);
            EditJournalStore otherDirectory = new EditJournalStore(fixture.root.resolve("other"));
            try (EditJournalStore.OperationGuard operation = store.acquireOperation();
                 EditJournalStore.Guard held = store.acquire(ID);
                 EditJournalStore.Guard unrelated = otherDirectory.acquire(ID)) {
                assertThrows(IOException.class, () -> sameDirectory.read(held, fixture.review));
                assertThrows(IOException.class, () -> store.read(unrelated, fixture.review));
                assertThrows(IOException.class, () -> store.append(unrelated, fixture.review, EditJournalStore.State.PREPARED));
                assertThrows(IOException.class,
                    () -> store.append(operation, unrelated, fixture.review, EditJournalStore.State.PREPARED));
                assertFalse(store.hasEvidence(ID));
                store.append(operation, held, fixture.review, EditJournalStore.State.PREPARED);
                assertEquals(EditJournalStore.State.PREPARED, store.read(held, fixture.review).last());
            }
        }
    }

    @Test public void rejectsCrossThreadReadAppendAndClose() throws Exception {
        try (Fixture fixture = new Fixture()) {
            EditJournalStore store = new EditJournalStore(fixture.directory);
            try (EditJournalStore.Guard guard = store.acquire(ID)) {
                FutureTask<Void> attempt = new FutureTask<>(() -> {
                    assertThrows(IOException.class, () -> store.read(guard, fixture.review));
                    assertThrows(IOException.class, () -> store.append(guard, fixture.review, EditJournalStore.State.PREPARED));
                    assertThrows(IOException.class, guard::close);
                    return null;
                });
                Thread other = new Thread(attempt, "test-photo-journal-guard-contender");
                other.setDaemon(true);
                other.start();
                attempt.get(5, TimeUnit.SECONDS);
                assertFalse(store.hasEvidence(ID));
                assertNull(store.read(guard, fixture.review).last());
            }
        }
    }

    @Test public void replacedPhotoLockInvalidatesReadAndAppend() throws Exception {
        try (Fixture fixture = new Fixture()) {
            EditJournalStore store = new EditJournalStore(fixture.directory);
            try (EditJournalStore.Guard guard = store.acquire(ID)) {
                fixture.replaceLock(PHOTO_LOCK);
                assertThrows(IOException.class, () -> store.read(guard, fixture.review));
                assertThrows(IOException.class, () -> store.append(guard, fixture.review, EditJournalStore.State.PREPARED));
                assertFalse(store.hasEvidence(ID));
            }
        }
    }

    private static void rejectPublicationWhenLockChanges(String lock) throws Exception {
        try (Fixture fixture = new Fixture()) {
            EditJournalStore store = EditJournalStore.withPublicationProbe(fixture.directory, () -> {
                assertEquals(1, fixture.countPartials());
                assertFalse(Files.exists(fixture.prepared, LinkOption.NOFOLLOW_LINKS));
                fixture.replaceLock(lock);
            });
            try (EditJournalStore.OperationGuard operation = store.acquireOperation();
                 EditJournalStore.Guard guard = store.acquire(ID)) {
                assertThrows(IOException.class,
                    () -> store.append(operation, guard, fixture.review, EditJournalStore.State.PREPARED));
                assertFalse(Files.exists(fixture.prepared, LinkOption.NOFOLLOW_LINKS));
                assertEquals(1, fixture.countPartials());
                assertTrue(store.hasPartial(ID));
            }
        }
    }

    @Test public void interruptedDirectorySyncRetainsPublicationAndPreservesInterrupt() throws Exception {
        try (Fixture fixture = new Fixture()) {
            EditJournalStore store = EditJournalStore.withDirectorySyncProbeForTest(fixture.directory, () -> {
                assertTrue(Files.isRegularFile(fixture.prepared));
                Thread.currentThread().interrupt();
            });
            try (EditJournalStore.OperationGuard operation = store.acquireOperation();
                 EditJournalStore.Guard guard = store.acquire(ID)) {
                try {
                    assertThrows(InterruptedException.class,
                        () -> store.append(operation, guard, fixture.review, EditJournalStore.State.PREPARED));
                    assertTrue(Thread.currentThread().isInterrupted());
                } finally {
                    Thread.interrupted();
                }
                assertFalse(store.hasPartial(ID));
                assertEquals(EditJournalStore.State.PREPARED, store.read(guard, fixture.review).last());
            }
        }
    }

    @Test public void checkedAppendRevalidatesPhotoLockAfterFsync() throws Exception {
        rejectPublicationWhenLockChanges(PHOTO_LOCK);
    }

    @Test public void checkedAppendRevalidatesOperationLockAfterFsync() throws Exception {
        rejectPublicationWhenLockChanges(OPERATION_LOCK);
    }
}
