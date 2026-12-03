package cc.fishese.photometadataeditor;

import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import cc.fishese.photometadataeditor.PairRenameJournal.ConfirmedPlan;
import cc.fishese.photometadataeditor.PairRenameJournal.Guard;
import cc.fishese.photometadataeditor.PairRenameJournal.History;
import cc.fishese.photometadataeditor.PairRenamePreflight.Entry;
import cc.fishese.photometadataeditor.PairRenamePreflight.FilePlan;
import cc.fishese.photometadataeditor.PairRenamePreflight.Snapshot;
import static cc.fishese.photometadataeditor.PairRenameExecutor.Status.*;
import static cc.fishese.photometadataeditor.PairRenameJournal.State.*;
import static cc.fishese.photometadataeditor.PairRenamePreflight.Layout.*;
import static org.junit.Assert.*;

/** The photo namespace exists only in memory; disk writes are app-private journal fixtures. */
@RunWith(AndroidJUnit4.class)
public class PairRenameExecutorInstrumentedTest {
    private static final String ID = "0123456789abcdef0123456789abcdef";
    private static final String DIRECTORY = "synthetic-directory";
    private Path directory;
    private PairRenameJournal journal;
    private MemoryBackend backend;
    private PairRenameExecutor executor;
    private ConfirmedPlan plan;

    @Before public void setup() throws Exception {
        directory = Files.createTempDirectory(InstrumentationRegistry.getInstrumentation().getTargetContext()
            .getCacheDir().toPath(), "pme-pair-executor-");
        journal = new PairRenameJournal(directory);
        backend = new MemoryBackend();
        backend.files.put("海龜.JPG", new FileValue("jpeg-identity", new byte[] {1, 2, 3}, 1234));
        backend.files.put("海龜.ORF", new FileValue("orf-identity", new byte[] {4, 5, 6, 7}, 5678));
        backend.files.put("Other.txt", new FileValue("unrelated-identity", new byte[] {9}, 10));
        plan = new ConfirmedPlan(ID, "synthetic://pair", new PairRenamePreflight.Plan(DIRECTORY,
            backend.plan("海龜.JPG", "Target.JPG"), backend.plan("海龜.ORF", "Target.ORF")));
        executor = new PairRenameExecutor(journal, backend);
    }

    @After public void cleanup() throws Exception {
        Thread.interrupted();
        if (directory != null) {
            try (DirectoryStream<Path> files = Files.newDirectoryStream(directory)) {
                for (Path file : files) Files.delete(file);
            }
            Files.delete(directory);
        }
    }

    @Test public void commitsAndExplicitlyRollsBackInReverseOrder() throws Exception {
        assertEquals(COMPLETED, executor.execute(plan).status);
        assertEquals(COMMITTED, last().last().state);
        assertEquals(2, backend.moves.size());
        assertEquals("海龜.JPG>Target.JPG", backend.moves.get(0));
        assertEquals("海龜.ORF>Target.ORF", backend.moves.get(1));
        assertEquals(COMPLETED, executor.resume(ID).status);
        assertEquals(2, backend.moves.size());
        assertEquals(COMPLETED, executor.rollback(ID).status);
        assertEquals(ROLLED_BACK, last().last().state);
        assertEquals(12, last().transitions.size());
        assertEquals("Target.ORF>海龜.ORF", backend.moves.get(2));
        assertEquals("Target.JPG>海龜.JPG", backend.moves.get(3));
        assertEquals(COMPLETED, executor.rollback(ID).status);
        assertEquals(4, backend.moves.size());
        assertOriginals();
    }

    @Test public void resumesWhenFirstMoveFailedBeforeChangingNames() throws Exception {
        backend.failBeforeMove = 1;
        assertEquals(RECOVERY_REQUIRED, executor.execute(plan).status);
        assertEquals(JPEG_RENAME_STARTED, last().last().state);
        assertOriginals();
        backend.failBeforeMove = 0;
        assertEquals(COMPLETED, reopened().resume(ID).status);
        assertEquals(2, backend.moves.size());
    }

    @Test public void resumesAfterFirstMoveWithoutRepeatingIt() throws Exception {
        backend.failAfterMove = 1;
        assertEquals(RECOVERY_REQUIRED, executor.execute(plan).status);
        assertEquals(JPEG_RENAME_STARTED, last().last().state);
        assertEquals(1, backend.moves.size());
        backend.failAfterMove = 0;
        assertEquals(COMPLETED, reopened().resume(ID).status);
        assertEquals(2, backend.moves.size());
        assertEquals(COMMITTED, last().last().state);
    }

    @Test public void explicitlyRollsBackAnInterruptedSecondMove() throws Exception {
        backend.failAfterMove = 2;
        assertEquals(RECOVERY_REQUIRED, executor.execute(plan).status);
        assertEquals(ORF_RENAME_STARTED, last().last().state);
        backend.failAfterMove = 0;
        assertEquals(COMPLETED, reopened().rollback(ID).status);
        assertEquals(4, backend.moves.size());
        assertOriginals();
    }

    @Test public void resumesBothInterruptedRollbackMovesWithoutRepeatingThem() throws Exception {
        assertEquals(COMPLETED, executor.execute(plan).status);
        backend.failAfterMove = 3;
        assertEquals(RECOVERY_REQUIRED, executor.rollback(ID).status);
        assertEquals(ORF_RESTORE_STARTED, last().last().state);
        assertEquals(PairRenameExecutor.Status.NEEDS_REVIEW, reopened().resume(ID).status);
        backend.failAfterMove = 4;
        assertEquals(RECOVERY_REQUIRED, reopened().rollback(ID).status);
        assertEquals(JPEG_RESTORE_STARTED, last().last().state);
        backend.failAfterMove = 0;
        assertEquals(COMPLETED, reopened().rollback(ID).status);
        assertEquals(4, backend.moves.size());
        assertOriginals();
    }

    @Test public void syncFailureNeverAcknowledgesUndurableMove() throws Exception {
        backend.failSync = 1;
        assertEquals(RECOVERY_REQUIRED, executor.execute(plan).status);
        assertEquals(JPEG_RENAME_STARTED, last().last().state);
        assertEquals(1, backend.moves.size());
        backend.failSync = 0;
        assertEquals(COMPLETED, reopened().resume(ID).status);
        assertEquals(2, backend.moves.size());
        assertTrue(backend.syncs >= 4);
    }

    @Test public void refusesCollisionAndHashChangeWithoutJournalOrMoves() throws Exception {
        backend.files.put("Target.JPG", new FileValue("collision", new byte[] {8}, 11));
        assertEquals(PairRenameExecutor.Status.NEEDS_REVIEW, executor.execute(plan).status);
        assertFalse(Files.exists(directory.resolve(ID + ".0.claim")));
        assertTrue(backend.moves.isEmpty());
        backend.files.remove("Target.JPG");
        backend.files.get("海龜.ORF").bytes[0] = 99;
        assertEquals(PairRenameExecutor.Status.NEEDS_REVIEW, executor.execute(plan).status);
        assertTrue(backend.moves.isEmpty());
    }

    @Test public void refusesImpossibleOrfOnlyLayoutAgainstPreparedJournal() throws Exception {
        try (Guard guard = journal.acquire()) { journal.begin(guard, plan, ORIGINAL_NAMES); }
        backend.files.put("Target.ORF", backend.files.remove("海龜.ORF"));
        assertEquals(PairRenameExecutor.Status.NEEDS_REVIEW, executor.resume(ID).status);
        assertEquals(PairRenameExecutor.Status.NEEDS_REVIEW, executor.rollback(ID).status);
        assertEquals(PREPARED, last().last().state);
        assertTrue(backend.moves.isEmpty());
    }

    @Test public void atomicBackendRefusesDestinationAppearingAfterPreflight() throws Exception {
        backend.race = () -> backend.files.put("Target.JPG", new FileValue("outsider", new byte[] {8}, 11));
        assertEquals(RECOVERY_REQUIRED, executor.execute(plan).status);
        assertEquals(JPEG_RENAME_STARTED, last().last().state);
        assertTrue(backend.moves.isEmpty());
        assertArrayEquals(new byte[] {8}, backend.files.get("Target.JPG").bytes);
        assertEquals(PairRenameExecutor.Status.NEEDS_REVIEW, executor.rollback(ID).status);
        assertTrue(backend.files.containsKey("海龜.JPG"));
    }

    @Test public void atomicBackendRefusesSourceSubstitutionAfterPreflight() throws Exception {
        backend.race = () -> backend.files.put("海龜.JPG", new FileValue("substitute", new byte[] {1, 2, 3}, 1234));
        assertEquals(RECOVERY_REQUIRED, executor.execute(plan).status);
        assertTrue(backend.moves.isEmpty());
        assertEquals("substitute", backend.files.get("海龜.JPG").identity);
        assertEquals(PairRenameExecutor.Status.NEEDS_REVIEW, executor.resume(ID).status);
    }

    @Test public void interruptedAfterMovePreservesFlagAndRequiresExplicitRecovery() throws Exception {
        backend.interruptAfterMove = 1;
        assertEquals(INTERRUPTED, executor.execute(plan).status);
        assertTrue(Thread.currentThread().isInterrupted());
        Thread.interrupted();
        assertEquals(JPEG_RENAME_STARTED, last().last().state);
        backend.interruptAfterMove = 0;
        assertEquals(COMPLETED, reopened().rollback(ID).status);
        assertEquals(2, backend.moves.size());
        assertOriginals();
    }

    @Test public void corruptJournalStopsBeforeOpeningFolder() throws Exception {
        backend.failBeforeMove = 1;
        assertEquals(RECOVERY_REQUIRED, executor.execute(plan).status);
        Path record = directory.resolve(ID + ".1.record");
        byte[] bytes = Files.readAllBytes(record);
        bytes[0] ^= 1;
        Files.write(record, bytes);
        int opens = backend.opens;
        assertEquals(RECOVERY_REQUIRED, reopened().rollback(ID).status);
        assertEquals(opens, backend.opens);
        assertTrue(backend.moves.isEmpty());
        assertArrayEquals(bytes, Files.readAllBytes(record));
    }

    @Test public void recoverySyncFailureAtEveryPrefixBoundaryStopsBeforeFolderOpen() throws Exception {
        backend.failBeforeMove = 1;
        assertEquals(RECOVERY_REQUIRED, executor.execute(plan).status);
        int opens = backend.opens;
        // PREPARED + JPEG_RENAME_STARTED: four files followed by directory fsync.
        for (int point = 1; point <= 5; point++) {
            final int failAt = point;
            final int[] calls = {0};
            PairRenameJournal failing = new PairRenameJournal(directory, entry -> {
                if (++calls[0] == failAt) throw new IOException("Injected recovery sync failure");
            });
            assertEquals(RECOVERY_REQUIRED, new PairRenameExecutor(failing, backend).resume(ID).status);
            assertEquals(failAt, calls[0]);
            assertEquals(opens, backend.opens);
            assertTrue(backend.moves.isEmpty());
        }
        assertEquals(JPEG_RENAME_STARTED, last().last().state);
        assertOriginals();
    }

    @Test public void interruptionAtEveryRecoverySyncBoundaryPreservesEvidenceAndFlag() throws Exception {
        backend.failBeforeMove = 1;
        assertEquals(RECOVERY_REQUIRED, executor.execute(plan).status);
        int opens = backend.opens;
        for (int point = 1; point <= 5; point++) {
            final int stopAt = point;
            final int[] calls = {0};
            PairRenameJournal interrupted = new PairRenameJournal(directory, entry -> {
                if (++calls[0] == stopAt) throw new InterruptedException("Injected before recovery fsync");
            });
            assertEquals(INTERRUPTED, new PairRenameExecutor(interrupted, backend).rollback(ID).status);
            assertTrue(Thread.currentThread().isInterrupted());
            Thread.interrupted();
            assertEquals(opens, backend.opens);
            assertTrue(backend.moves.isEmpty());
            assertEquals(JPEG_RENAME_STARTED, last().last().state);
        }
        backend.failBeforeMove = 0;
        assertEquals(COMPLETED, reopened().resume(ID).status);
        assertEquals(2, backend.moves.size());
    }

    @Test public void visibleStartedPrefixIsResyncedAndRecheckedBeforeReplay() throws Exception {
        backend.failBeforeMove = 1;
        assertEquals(RECOVERY_REQUIRED, executor.execute(plan).status);
        // Rewrite the same readable evidence without explicitly syncing it. This
        // models visibility after process interruption, not actual power loss.
        Path tail = directory.resolve(ID + ".1.record");
        Files.write(tail, Files.readAllBytes(tail));
        List<String> synced = new ArrayList<>();
        PairRenameJournal observed = new PairRenameJournal(directory, synced::add);
        backend.beforeOpen = () -> {
            assertEquals(5, synced.size());
            assertEquals(ID + ".0.claim", synced.get(0));
            assertEquals(ID + ".0.record", synced.get(1));
            assertEquals(ID + ".1.claim", synced.get(2));
            assertEquals(ID + ".1.record", synced.get(3));
            assertEquals("directory", synced.get(4));
        };
        backend.failBeforeMove = 0;
        assertEquals(COMPLETED, new PairRenameExecutor(observed, backend).resume(ID).status);
        assertEquals(2, backend.moves.size());
    }

    @Test public void prefixChangedDuringRecoverySyncStopsBeforeFolderOpen() throws Exception {
        backend.failBeforeMove = 1;
        assertEquals(RECOVERY_REQUIRED, executor.execute(plan).status);
        int opens = backend.opens;
        PairRenameJournal changed = new PairRenameJournal(directory, entry -> {
            if (entry.equals("directory")) {
                Path file = directory.resolve(ID + ".1.record");
                byte[] bytes = Files.readAllBytes(file);
                bytes[0] ^= 1;
                Files.write(file, bytes);
            }
        });
        assertEquals(RECOVERY_REQUIRED, new PairRenameExecutor(changed, backend).resume(ID).status);
        assertEquals(opens, backend.opens);
        assertTrue(backend.moves.isEmpty());
    }

    @Test public void staleAndMissingPrefixCannotBeAcknowledgedDurable() throws Exception {
        try (Guard guard = journal.acquire()) {
            History prepared = journal.begin(guard, plan, ORIGINAL_NAMES);
            journal.append(guard, prepared, JPEG_RENAME_STARTED, ORIGINAL_NAMES);
            assertThrows(IOException.class, () -> journal.verifyDurable(guard, prepared));
        }
        Files.delete(directory.resolve(ID + ".1.claim"));
        assertEquals(RECOVERY_REQUIRED, reopened().rollback(ID).status);
        assertEquals(0, backend.opens);
        assertTrue(backend.moves.isEmpty());
    }

    private PairRenameExecutor reopened() throws Exception {
        return new PairRenameExecutor(new PairRenameJournal(directory), backend);
    }

    private History last() throws Exception {
        try (Guard guard = journal.acquire()) { return journal.read(guard, ID); }
    }

    private void assertOriginals() {
        assertArrayEquals(new byte[] {1, 2, 3}, backend.files.get("海龜.JPG").bytes);
        assertArrayEquals(new byte[] {4, 5, 6, 7}, backend.files.get("海龜.ORF").bytes);
        assertArrayEquals(new byte[] {9}, backend.files.get("Other.txt").bytes);
        assertFalse(backend.files.containsKey("Target.JPG"));
        assertFalse(backend.files.containsKey("Target.ORF"));
    }

    private static final class FileValue {
        final String identity;
        final byte[] bytes;
        final long modified;
        FileValue(String identity, byte[] bytes, long modified) {
            this.identity = identity; this.bytes = bytes; this.modified = modified;
        }
        Entry entry(String name) { return new Entry(name, identity, bytes.length, modified); }
    }

    private static String digest(byte[] bytes) throws Exception {
        byte[] hash = MessageDigest.getInstance("SHA-256").digest(bytes);
        StringBuilder encoded = new StringBuilder();
        for (byte b : hash) encoded.append(String.format(java.util.Locale.ROOT, "%02x", b & 255));
        return encoded.toString();
    }

    private final class MemoryBackend implements PairRenameExecutor.Backend {
        final Map<String, FileValue> files = new LinkedHashMap<>();
        final List<String> moves = new ArrayList<>();
        int failBeforeMove, failAfterMove, interruptAfterMove, failSync, syncs, opens;
        boolean active;
        Runnable race, beforeOpen;

        FilePlan plan(String source, String target) throws Exception {
            FileValue value = files.get(source);
            return new FilePlan(value.entry(source), target, digest(value.bytes));
        }

        @Override public PairRenameExecutor.Session open(ConfirmedPlan confirmed) throws Exception {
            if (beforeOpen != null) beforeOpen.run();
            if (active || !DIRECTORY.equals(confirmed.pair.directoryIdentity)
                    || !"synthetic://pair".equals(confirmed.folderLocator)) throw new IOException("Wrong folder or lease held");
            active = true;
            opens++;
            return new PairRenameExecutor.Session() {
                @Override public Snapshot snapshot() {
                    List<Entry> entries = new ArrayList<>();
                    for (Map.Entry<String, FileValue> item : files.entrySet()) entries.add(item.getValue().entry(item.getKey()));
                    return new Snapshot(DIRECTORY, entries);
                }

                @Override public String sha256(Entry entry) throws Exception {
                    FileValue value = files.get(entry.name);
                    if (value == null || !value.identity.equals(entry.identity) || value.bytes.length != entry.size)
                        throw new IOException("Identity changed");
                    return digest(value.bytes);
                }

                @Override public void moveExactNoReplace(FilePlan expected, String from, String to) throws Exception {
                    int next = moves.size() + 1;
                    boolean restore = from.equals(expected.target);
                    boolean isOrf = expected.source.identity.equals(confirmed.pair.orf.source.identity);
                    String required = restore
                        ? (isOrf ? "ORF_RESTORE_STARTED" : "JPEG_RESTORE_STARTED")
                        : (isOrf ? "ORF_RENAME_STARTED" : "JPEG_RENAME_STARTED");
                    // The mutation is called only after a complete durable intent record.
                    byte[] latest = null;
                    for (int i = 0; i < 12 && Files.exists(directory.resolve(ID + "." + i + ".record")); i++)
                        latest = Files.readAllBytes(directory.resolve(ID + "." + i + ".record"));
                    assertNotNull(latest);
                    assertTrue(new String(latest, StandardCharsets.ISO_8859_1).contains(required));
                    if (next == failBeforeMove) throw new IOException("Injected before move");
                    if (race != null) { Runnable action = race; race = null; action.run(); }
                    FileValue value = files.get(from);
                    if (value == null || files.containsKey(to) || !value.identity.equals(expected.source.identity)
                            || value.modified != expected.source.modified || value.bytes.length != expected.source.size
                            || !digest(value.bytes).equals(expected.sha256)
                            || PairRenamePreflight.inspect(confirmed.pair, this) == PairRenamePreflight.Layout.NEEDS_REVIEW)
                        throw new IOException("Atomic move condition failed");
                    files.remove(from);
                    files.put(to, value);
                    moves.add(from + ">" + to);
                    if (next == interruptAfterMove) {
                        Thread.currentThread().interrupt();
                        throw new InterruptedException("Injected interruption");
                    }
                    if (next == failAfterMove) throw new IOException("Injected after move");
                }

                @Override public void syncDirectory() throws Exception {
                    if (++syncs == failSync) throw new IOException("Injected sync failure");
                }

                @Override public void close() { active = false; }
            };
        }
    }
}
