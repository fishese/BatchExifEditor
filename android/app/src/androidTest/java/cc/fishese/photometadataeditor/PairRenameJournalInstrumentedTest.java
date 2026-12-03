package cc.fishese.photometadataeditor;

import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Collections;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import cc.fishese.photometadataeditor.PairRenameJournal.ConfirmedPlan;
import cc.fishese.photometadataeditor.PairRenameJournal.Guard;
import cc.fishese.photometadataeditor.PairRenameJournal.History;
import static cc.fishese.photometadataeditor.PairRenameJournal.State.*;
import static cc.fishese.photometadataeditor.PairRenamePreflight.Layout.*;
import static org.junit.Assert.*;

@RunWith(AndroidJUnit4.class)
public class PairRenameJournalInstrumentedTest {
    private static final String ID = "0123456789abcdef0123456789abcdef";
    private static final String OTHER_ID = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa";
    private static final String JPEG_SHA = "32461d5bd1773012acef0ba15636752949bd7c2ce50f9172159d9f56cf0dd9af";
    private static final String ORF_SHA = "3a279840b066a6abd4b94beb2c77e876a07734409d153e11c07228fcd7cf94cf";
    private static final byte[] JPEG_BYTES = { (byte) 0xff, (byte) 0xd8, (byte) 0xff, (byte) 0xd9 };
    private static final byte[] ORF_BYTES = { 0x49, 0x49, 0x52, 0x4f };
    private static final byte[] UNRELATED_BYTES = { 1, 2, 3 };
    private Path root, directory, photos, jpeg, orf, targetJpeg, targetOrf, unrelatedJournal, unrelatedPhoto;
    private PairRenameJournal journal;
    private ConfirmedPlan plan;

    @Before public void setup() throws Exception {
        root = Files.createTempDirectory(InstrumentationRegistry.getInstrumentation().getTargetContext()
            .getCacheDir().toPath(), "pme-pair-journal-");
        directory = Files.createDirectory(root.resolve("journal"));
        photos = Files.createDirectory(root.resolve("photos"));
        jpeg = Files.write(photos.resolve("海龜.JPG"), JPEG_BYTES);
        orf = Files.write(photos.resolve("海龜.ORF"), ORF_BYTES);
        targetJpeg = photos.resolve("Target.JPG");
        targetOrf = photos.resolve("Target.ORF");
        unrelatedPhoto = Files.write(photos.resolve("Other.ORF"), UNRELATED_BYTES);
        unrelatedJournal = Files.write(directory.resolve("unrelated.txt"), UNRELATED_BYTES);
        journal = new PairRenameJournal(directory);
        PairRenamePreflight.Entry jpegEntry = new PairRenamePreflight.Entry("海龜.JPG", "dev:100", 4, 12345);
        PairRenamePreflight.Entry orfEntry = new PairRenamePreflight.Entry("海龜.ORF", "dev:101", 4, 67890);
        plan = new ConfirmedPlan(ID, "content://synthetic/tree/folder", new PairRenamePreflight.Plan("dev:12",
            new PairRenamePreflight.FilePlan(jpegEntry, "Target.JPG", JPEG_SHA),
            new PairRenamePreflight.FilePlan(orfEntry, "Target.ORF", ORF_SHA)));
    }

    @After public void cleanup() throws Exception {
        removeDirectory(directory);
        removeDirectory(photos);
        if (root != null) Files.delete(root);
    }

    @Test public void reopensAfterJpegMoveAndAfterItsInterruptedRollback() throws Exception {
        byte[] firstRecord;
        try (Guard guard = journal.acquire()) {
            History history = journal.begin(guard, plan, ORIGINAL_NAMES);
            assertEquals(PREPARED, history.last().state);
            firstRecord = Files.readAllBytes(record(ID, 0));
            journal.append(guard, history, JPEG_RENAME_STARTED, ORIGINAL_NAMES);
            // Release the lock after the fixture move, before recording completion.
            Files.move(jpeg, targetJpeg);
        }
        PairRenameJournal reopened = new PairRenameJournal(directory);
        try (Guard guard = reopened.acquire()) {
            History history = reopened.read(guard, ID);
            assertEquals(JPEG_RENAME_STARTED, history.last().state);
            assertPlan(history.plan);
            history = reopened.append(guard, history, ROLLBACK_STARTED, JPEG_AT_TARGET);
            reopened.append(guard, history, JPEG_RESTORE_STARTED, JPEG_AT_TARGET);
            Files.move(targetJpeg, jpeg);
        }
        try (Guard guard = journal.acquire()) {
            History history = journal.read(guard, ID);
            assertEquals(JPEG_RESTORE_STARTED, history.last().state);
            history = journal.append(guard, history, JPEG_RESTORED, ORIGINAL_NAMES);
            history = journal.append(guard, history, ROLLED_BACK, ORIGINAL_NAMES);
            assertEquals(6, history.transitions.size());
            assertEquals(ORIGINAL_NAMES, history.last().layout);
        }
        assertArrayEquals(firstRecord, Files.readAllBytes(record(ID, 0)));
        assertOriginalsAndUnrelated();
    }

    @Test public void reopensAfterOrfMoveAndRestoresOrfBeforeJpeg() throws Exception {
        try (Guard guard = journal.acquire()) {
            History history = journal.begin(guard, plan, ORIGINAL_NAMES);
            history = journal.append(guard, history, JPEG_RENAME_STARTED, ORIGINAL_NAMES);
            Files.move(jpeg, targetJpeg);
            history = journal.append(guard, history, JPEG_RENAMED, JPEG_AT_TARGET);
            journal.append(guard, history, ORF_RENAME_STARTED, JPEG_AT_TARGET);
            Files.move(orf, targetOrf);
        }
        try (Guard guard = journal.acquire()) {
            History history = journal.read(guard, ID);
            assertEquals(ORF_RENAME_STARTED, history.last().state);
            History rollback = journal.append(guard, history, ROLLBACK_STARTED, BOTH_AT_TARGET);
            assertThrows(IOException.class, () -> journal.append(guard, rollback, JPEG_RESTORE_STARTED, JPEG_AT_TARGET));
            journal.append(guard, rollback, ORF_RESTORE_STARTED, BOTH_AT_TARGET);
            Files.move(targetOrf, orf);
        }
        try (Guard guard = journal.acquire()) {
            History history = journal.read(guard, ID);
            assertEquals(ORF_RESTORE_STARTED, history.last().state);
            history = journal.append(guard, history, ORF_RESTORED, JPEG_AT_TARGET);
            history = journal.append(guard, history, JPEG_RESTORE_STARTED, JPEG_AT_TARGET);
            Files.move(targetJpeg, jpeg);
            history = journal.append(guard, history, JPEG_RESTORED, ORIGINAL_NAMES);
            assertEquals(ROLLED_BACK, journal.append(guard, history, ROLLED_BACK, ORIGINAL_NAMES).last().state);
        }
        assertOriginalsAndUnrelated();
    }

    @Test public void recordsSuccessfulBothMoveCommitAndLaterConfirmedRollback() throws Exception {
        try (Guard guard = journal.acquire()) {
            History history = journal.begin(guard, plan, ORIGINAL_NAMES);
            history = journal.append(guard, history, JPEG_RENAME_STARTED, ORIGINAL_NAMES);
            Files.move(jpeg, targetJpeg);
            history = journal.append(guard, history, JPEG_RENAMED, JPEG_AT_TARGET);
            history = journal.append(guard, history, ORF_RENAME_STARTED, JPEG_AT_TARGET);
            Files.move(orf, targetOrf);
            history = journal.append(guard, history, ORF_RENAMED, BOTH_AT_TARGET);
            history = journal.append(guard, history, COMMITTED, BOTH_AT_TARGET);
            assertArrayEquals(JPEG_BYTES, Files.readAllBytes(targetJpeg));
            assertArrayEquals(ORF_BYTES, Files.readAllBytes(targetOrf));
            history = journal.append(guard, history, ROLLBACK_STARTED, BOTH_AT_TARGET);
            history = journal.append(guard, history, ORF_RESTORE_STARTED, BOTH_AT_TARGET);
            Files.move(targetOrf, orf);
            history = journal.append(guard, history, ORF_RESTORED, JPEG_AT_TARGET);
            history = journal.append(guard, history, JPEG_RESTORE_STARTED, JPEG_AT_TARGET);
            Files.move(targetJpeg, jpeg);
            history = journal.append(guard, history, JPEG_RESTORED, ORIGINAL_NAMES);
            history = journal.append(guard, history, ROLLED_BACK, ORIGINAL_NAMES);
            assertEquals(12, history.transitions.size());
            History terminal = history;
            assertThrows(IOException.class, () -> journal.append(guard, terminal, JPEG_RENAME_STARTED, ORIGINAL_NAMES));
        }
        assertOriginalsAndUnrelated();
    }

    @Test public void rejectsWrongLayoutOutOfOrderAndChangedPlan() throws Exception {
        try (Guard guard = journal.acquire()) {
            assertThrows(IOException.class, () -> journal.begin(guard, plan, BOTH_AT_TARGET));
            History prepared = journal.begin(guard, plan, ORIGINAL_NAMES);
            assertThrows(IOException.class, () -> journal.append(guard, prepared, JPEG_RENAMED, JPEG_AT_TARGET));
            assertThrows(IOException.class, () -> journal.append(guard, prepared, ROLLBACK_STARTED, ORF_AT_TARGET));
            assertThrows(IOException.class, () -> journal.begin(guard, new ConfirmedPlan(ID, "content://synthetic/tree/other",
                plan.pair), ORIGINAL_NAMES));
            assertFalse(Files.exists(record(ID, 1)));
            History started = journal.append(guard, prepared, JPEG_RENAME_STARTED, ORIGINAL_NAMES);
            assertThrows(IOException.class, () -> journal.append(guard, prepared, ROLLBACK_STARTED, ORIGINAL_NAMES));
            History rollback = journal.append(guard, started, ROLLBACK_STARTED, ORIGINAL_NAMES);
            assertEquals(ROLLED_BACK, journal.append(guard, rollback, ROLLED_BACK, ORIGINAL_NAMES).last().state);
        }
        assertOriginalsAndUnrelated();
    }

    @Test public void refusesDamagedRecordAndPreservesEvidence() throws Exception {
        try (Guard guard = journal.acquire()) {
            History prepared = journal.begin(guard, plan, ORIGINAL_NAMES);
            byte[] changed = Files.readAllBytes(record(ID, 0));
            changed[changed.length - 1] ^= 1;
            Files.write(record(ID, 0), changed);
            assertThrows(IOException.class, () -> journal.read(guard, ID));
            assertThrows(IOException.class, () -> journal.append(guard, prepared, JPEG_RENAME_STARTED, ORIGINAL_NAMES));
            assertArrayEquals(changed, Files.readAllBytes(record(ID, 0)));
            assertFalse(Files.exists(record(ID, 1)));
        }
        assertOriginalsAndUnrelated();
    }

    @Test public void rejectsMissingTailClaimOrRecordAndIncompleteAppend() throws Exception {
        try (Guard guard = journal.acquire()) {
            History prepared = journal.begin(guard, plan, ORIGINAL_NAMES);
            journal.append(guard, prepared, JPEG_RENAME_STARTED, ORIGINAL_NAMES);
            byte[] saved = Files.readAllBytes(record(ID, 1));
            Files.delete(record(ID, 1));
            assertThrows(IOException.class, () -> journal.read(guard, ID));
            Files.write(record(ID, 1), saved);
            byte[] savedClaim = Files.readAllBytes(claim(ID, 1));
            Files.delete(claim(ID, 1));
            assertThrows(IOException.class, () -> journal.read(guard, ID));
            Files.write(claim(ID, 1), savedClaim);
            byte[] partial = { 9, 8 };
            Files.write(claim(ID, 2), partial);
            assertThrows(IOException.class, () -> journal.read(guard, ID));
            assertArrayEquals(partial, Files.readAllBytes(claim(ID, 2)));
            assertThrows(IOException.class, () -> journal.begin(guard, plan, ORIGINAL_NAMES));
        }
        assertOriginalsAndUnrelated();
    }

    @Test public void rejectsSequenceGapAndTransplantedRecords() throws Exception {
        try (Guard guard = journal.acquire()) {
            History prepared = journal.begin(guard, plan, ORIGINAL_NAMES);
            History started = journal.append(guard, prepared, JPEG_RENAME_STARTED, ORIGINAL_NAMES);
            journal.append(guard, started, ROLLBACK_STARTED, ORIGINAL_NAMES);
            Files.delete(claim(ID, 1));
            Files.delete(record(ID, 1));
            assertThrows(IOException.class, () -> journal.read(guard, ID));

            Files.copy(claim(ID, 0), claim(OTHER_ID, 0));
            Files.copy(record(ID, 0), record(OTHER_ID, 0));
            assertThrows(IOException.class, () -> journal.read(guard, OTHER_ID));
        }
        assertOriginalsAndUnrelated();
    }

    @Test public void discoversDistinctOperationIdsAndPreservesIncompleteEvidence() throws Exception {
        Files.delete(unrelatedJournal);
        String recordOnlyId = "00000000000000000000000000000000";
        try (Guard guard = journal.acquire()) {
            assertEquals(Collections.emptyList(), journal.discover(guard));
            journal.begin(guard, plan, ORIGINAL_NAMES);
            Files.write(claim(OTHER_ID, 2), UNRELATED_BYTES);
            Files.write(record(recordOnlyId, 1), UNRELATED_BYTES);
        }
        PairRenameJournal reopened = new PairRenameJournal(directory);
        try (Guard guard = reopened.acquire()) {
            assertEquals(Arrays.asList(recordOnlyId, ID, OTHER_ID), reopened.discover(guard));
            assertEquals(PREPARED, reopened.read(guard, ID).last().state);
            assertThrows(IOException.class, () -> reopened.read(guard, OTHER_ID));
            assertThrows(IOException.class, () -> reopened.read(guard, recordOnlyId));
            assertArrayEquals(UNRELATED_BYTES, Files.readAllBytes(claim(OTHER_ID, 2)));
            assertArrayEquals(UNRELATED_BYTES, Files.readAllBytes(record(recordOnlyId, 1)));
        }
    }

    @Test public void rejectsUnknownNamesAndNonRegularEvidenceWithoutFollowingIt() throws Exception {
        try (Guard guard = journal.acquire()) {
            journal.begin(guard, plan, ORIGINAL_NAMES);
            assertThrows(IOException.class, () -> journal.discover(guard));
            assertArrayEquals(UNRELATED_BYTES, Files.readAllBytes(unrelatedJournal));
            Files.delete(unrelatedJournal);
            for (String malformed : new String[]{OTHER_ID + ".00.claim", OTHER_ID + ".12.record", OTHER_ID + ".0.tmp"}) {
                Path unexpected = Files.write(directory.resolve(malformed), UNRELATED_BYTES);
                assertThrows(IOException.class, () -> journal.discover(guard));
                assertArrayEquals(UNRELATED_BYTES, Files.readAllBytes(unexpected));
                Files.delete(unexpected);
            }
            Files.createDirectory(claim(OTHER_ID, 0));
            assertThrows(IOException.class, () -> journal.discover(guard));
            assertTrue(Files.isDirectory(claim(OTHER_ID, 0)));
            Files.delete(claim(OTHER_ID, 0));
            Files.createSymbolicLink(claim(OTHER_ID, 0), unrelatedPhoto);
            assertThrows(IOException.class, () -> journal.discover(guard));
            assertTrue(Files.isSymbolicLink(claim(OTHER_ID, 0)));
            assertArrayEquals(UNRELATED_BYTES, Files.readAllBytes(unrelatedPhoto));
        }
    }

    @Test public void refusesAnOversizedInventoryInsteadOfReturningAPartialList() throws Exception {
        Files.delete(unrelatedJournal);
        try (Guard guard = journal.acquire()) {
            for (int index = 0; index < PairRenameJournal.MAX_INVENTORY_FILES; index++)
                Files.createFile(claim(String.format(Locale.ROOT, "%032x", index), 0));
            assertEquals(PairRenameJournal.MAX_INVENTORY_FILES, journal.discover(guard).size());
            Files.createFile(claim(OTHER_ID, 0));
            assertThrows(IOException.class, () -> journal.discover(guard));
            assertTrue(Files.isRegularFile(claim(OTHER_ID, 0)));
        }
    }

    @Test public void refusesInventoryAfterTheLockFileIsReplacedOrGuardClosed() throws Exception {
        Files.delete(unrelatedJournal);
        Path activeLock = directory.resolve("pair-rename-operation.lock");
        Path originalLock = root.resolve("original.lock");
        Guard guard = journal.acquire();
        try (Guard ignored = guard) {
            journal.begin(guard, plan, ORIGINAL_NAMES);
            Files.move(activeLock, originalLock);
            try {
                Files.createFile(activeLock);
                assertThrows(IOException.class, () -> journal.discover(guard));
            } finally {
                Files.deleteIfExists(activeLock);
                Files.move(originalLock, activeLock);
            }
            assertEquals(Collections.singletonList(ID), journal.discover(guard));
        }
        assertThrows(IOException.class, () -> journal.discover(guard));
    }

    @Test public void rejectsConcurrentStoresAndWrongThreadAndReleasesOnClose() throws Exception {
        PairRenameJournal sameDirectory = new PairRenameJournal(directory);
        ExecutorService worker = Executors.newSingleThreadExecutor();
        try (Guard guard = journal.acquire()) {
            journal.begin(guard, plan, ORIGINAL_NAMES);
            Future<?> rejected = worker.submit(() -> {
                assertThrows(IOException.class, () -> {
                    try (Guard ignored = sameDirectory.acquire()) { }
                });
                assertThrows(IOException.class, () -> journal.read(guard, ID));
                assertThrows(IOException.class, () -> journal.discover(guard));
                assertThrows(IOException.class, guard::close);
            });
            rejected.get(5, TimeUnit.SECONDS);
            assertThrows(IOException.class, () -> sameDirectory.read(guard, ID));
            assertEquals(PREPARED, journal.read(guard, ID).last().state);
        } finally {
            worker.shutdownNow();
        }
        try (Guard guard = sameDirectory.acquire()) {
            assertEquals(PREPARED, sameDirectory.read(guard, ID).last().state);
        }
        assertOriginalsAndUnrelated();
    }

    @Test public void refusesDirectoryReplacementBeforeAcquiringTheGuard() throws Exception {
        Path original = replaceJournalDirectory();
        try {
            assertThrows(IOException.class, () -> {
                try (Guard ignored = journal.acquire()) { }
            });
            assertFalse(Files.exists(directory.resolve("pair-rename-operation.lock")));
            assertArrayEquals(UNRELATED_BYTES, Files.readAllBytes(original.resolve("unrelated.txt")));
            assertArrayEquals(UNRELATED_BYTES, Files.readAllBytes(directory.resolve("replacement.txt")));
        } finally {
            restoreJournalDirectory(original);
        }
        try (Guard guard = journal.acquire()) {
            assertEquals(PREPARED, journal.begin(guard, plan, ORIGINAL_NAMES).last().state);
        }
        assertOriginalsAndUnrelated();
    }

    @Test public void refusesDirectoryReplacementWhileTheGuardIsHeld() throws Exception {
        try (Guard guard = journal.acquire()) {
            History prepared = journal.begin(guard, plan, ORIGINAL_NAMES);
            byte[] originalRecord = Files.readAllBytes(record(ID, 0));
            Path original = replaceJournalDirectory();
            try {
                assertThrows(IOException.class, () -> journal.read(guard, ID));
                assertThrows(IOException.class, () -> journal.append(guard, prepared, JPEG_RENAME_STARTED, ORIGINAL_NAMES));
                assertArrayEquals(UNRELATED_BYTES, Files.readAllBytes(directory.resolve("replacement.txt")));
                assertFalse(Files.exists(claim(ID, 1)));
                assertFalse(Files.exists(original.resolve(ID + ".1.claim")));
            } finally {
                restoreJournalDirectory(original);
            }
            assertArrayEquals(originalRecord, Files.readAllBytes(record(ID, 0)));
            assertEquals(PREPARED, journal.read(guard, ID).last().state);
        }
        assertOriginalsAndUnrelated();
    }

    private Path replaceJournalDirectory() throws IOException {
        Path original = Files.move(directory, root.resolve("original-journal"));
        Files.createDirectory(directory);
        Files.write(directory.resolve("replacement.txt"), UNRELATED_BYTES);
        return original;
    }

    private void restoreJournalDirectory(Path original) throws IOException {
        removeDirectory(directory);
        Files.move(original, directory);
    }

    private Path record(String id, int index) { return directory.resolve(id + "." + index + ".record"); }
    private Path claim(String id, int index) { return directory.resolve(id + "." + index + ".claim"); }

    private void assertPlan(ConfirmedPlan actual) {
        assertEquals(ID, actual.id);
        assertEquals(plan.folderLocator, actual.folderLocator);
        assertEquals(plan.pair.directoryIdentity, actual.pair.directoryIdentity);
        assertFilePlan(plan.pair.jpeg, actual.pair.jpeg);
        assertFilePlan(plan.pair.orf, actual.pair.orf);
    }

    private static void assertFilePlan(PairRenamePreflight.FilePlan expected, PairRenamePreflight.FilePlan actual) {
        assertEquals(expected.source.name, actual.source.name);
        assertEquals(expected.source.identity, actual.source.identity);
        assertEquals(expected.source.size, actual.source.size);
        assertEquals(expected.source.modified, actual.source.modified);
        assertEquals(expected.target, actual.target);
        assertEquals(expected.sha256, actual.sha256);
    }

    private void assertOriginalsAndUnrelated() throws IOException {
        assertArrayEquals(JPEG_BYTES, Files.readAllBytes(jpeg));
        assertArrayEquals(ORF_BYTES, Files.readAllBytes(orf));
        assertArrayEquals(UNRELATED_BYTES, Files.readAllBytes(unrelatedPhoto));
        assertArrayEquals(UNRELATED_BYTES, Files.readAllBytes(unrelatedJournal));
        assertFalse(Files.exists(targetJpeg));
        assertFalse(Files.exists(targetOrf));
    }

    private static void removeDirectory(Path directory) throws IOException {
        if (directory == null) return;
        try (DirectoryStream<Path> files = Files.newDirectoryStream(directory)) {
            for (Path file : files) Files.delete(file);
        }
        Files.delete(directory);
    }
}
