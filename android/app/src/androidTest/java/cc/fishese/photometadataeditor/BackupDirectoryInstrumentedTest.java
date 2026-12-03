package cc.fishese.photometadataeditor;

import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;

import static org.junit.Assert.*;

@RunWith(AndroidJUnit4.class)
public class BackupDirectoryInstrumentedTest {
    private static final String ID = "0123456789abcdef0123456789abcdef";
    private static final String URI = "content://example/synthetic";
    private static final byte[] SOURCE = {(byte) 0xff, (byte) 0xd8, 1, 2, (byte) 0xff, (byte) 0xd9};
    private static final String DATA = ID + ".data";
    private static final String RECORD = ID + ".record";
    private static final String READY = ID + ".ready";

    private Path root;
    private String hash;

    @Before public void setUp() throws Exception {
        Path cache = InstrumentationRegistry.getInstrumentation().getTargetContext().getCacheDir().toPath();
        root = Files.createTempDirectory(cache, "pme-backup-durability-");
        StringBuilder digest = new StringBuilder();
        for (byte value : MessageDigest.getInstance("SHA-256").digest(SOURCE)) {
            digest.append(String.format(Locale.ROOT, "%02x", value & 0xff));
        }
        hash = digest.toString();
    }

    @After public void removeFixtures() throws IOException {
        if (root == null) return;
        List<Path> paths;
        try (Stream<Path> tree = Files.walk(root)) {
            paths = tree.sorted(Comparator.reverseOrder()).collect(Collectors.toList());
        }
        for (Path path : paths) Files.delete(path);
    }

    private void create(VerifiedBackupStore store) throws Exception {
        store.create(ID, new ByteArrayInputStream(SOURCE), SOURCE.length, hash);
    }

    @Test public void syncsDataBeforePublishingRecordAndSyncsRecordBeforeReturning() throws Exception {
        Path backup = root.resolve("backup");
        int[] syncs = {0};
        VerifiedBackupStore store = new VerifiedBackupStore(BackupDirectory.withSyncProbeForTest(backup, () -> {
            int current = ++syncs[0];
            assertArrayEquals(SOURCE, Files.readAllBytes(backup.resolve(DATA)));
            if (current == 1) assertFalse(Files.exists(backup.resolve(RECORD)));
            else assertTrue(Files.size(backup.resolve(RECORD)) > 0);
        }));
        create(store);
        assertEquals(2, syncs[0]);
        assertTrue(store.verify(ID, SOURCE.length, hash));
    }

    @Test public void failedDataSyncStopsBeforeRecordAndRetainsDataWithoutRetrying() throws Exception {
        Path backup = root.resolve("backup");
        IOException failure = new IOException("injected data sync failure");
        VerifiedBackupStore store = new VerifiedBackupStore(BackupDirectory.withSyncProbeForTest(backup, () -> {
            throw failure;
        }));
        assertSame(failure, assertThrows(IOException.class, () -> create(store)));
        assertFalse(Files.exists(backup.resolve(RECORD)));
        assertThrows(IOException.class, () -> create(store));
        assertArrayEquals(SOURCE, Files.readAllBytes(backup.resolve(DATA)));
    }

    @Test public void failedRecordSyncRejectsCreationAndPreservesThePublishedEvidence() throws Exception {
        Path backup = root.resolve("backup");
        IOException failure = new IOException("injected record sync failure");
        int[] syncs = {0};
        VerifiedBackupStore store = new VerifiedBackupStore(BackupDirectory.withSyncProbeForTest(backup, () -> {
            if (++syncs[0] == 2) throw failure;
        }));
        assertSame(failure, assertThrows(IOException.class, () -> create(store)));
        byte[] record = Files.readAllBytes(backup.resolve(RECORD));
        assertThrows(IOException.class, () -> create(store));
        assertArrayEquals(SOURCE, Files.readAllBytes(backup.resolve(DATA)));
        assertArrayEquals(record, Files.readAllBytes(backup.resolve(RECORD)));
        assertEquals(2, syncs[0]);
        // A readable structural match does not prove the failed directory sync completed.
        assertTrue(new VerifiedBackupStore(backup).verify(ID, SOURCE.length, hash));
        assertFalse(Files.exists(root.resolve("reviews").resolve(ID + ".review")));
    }

    @Test public void replacingPinnedBackupDirectoryAbortsBeforeRecord() throws Exception {
        Path backup = root.resolve("backup");
        Path renamed = root.resolve("renamed-backup");
        VerifiedBackupStore store = new VerifiedBackupStore(BackupDirectory.withSyncProbeForTest(backup, () -> {
            Files.move(backup, renamed);
            Files.createDirectory(backup);
        }));
        assertThrows(IOException.class, () -> create(store));
        assertArrayEquals(SOURCE, Files.readAllBytes(renamed.resolve(DATA)));
        assertFalse(Files.exists(renamed.resolve(RECORD)));
        assertFalse(Files.exists(backup.resolve(DATA)));
        assertFalse(Files.exists(backup.resolve(RECORD)));
        assertThrows(IOException.class, () -> create(store));
    }

    @Test public void cancellationAtSyncKeepsInterruptAndDoesNotPublishRecord() throws Exception {
        Path backup = root.resolve("backup");
        VerifiedBackupStore store = new VerifiedBackupStore(BackupDirectory.withSyncProbeForTest(backup, () -> {
            Thread.currentThread().interrupt();
        }));
        try {
            assertThrows(InterruptedException.class, () -> create(store));
            assertTrue(Thread.currentThread().isInterrupted());
        } finally {
            Thread.interrupted();
        }
        assertArrayEquals(SOURCE, Files.readAllBytes(backup.resolve(DATA)));
        assertFalse(Files.exists(backup.resolve(RECORD)));
    }

    @Test public void canonicalBindingIgnoresRetargetedParentAliasAndRejectsFinalAlias() throws Exception {
        Path original = Files.createDirectory(root.resolve("original"));
        Path replacement = Files.createDirectory(root.resolve("replacement"));
        Path alias = Files.createSymbolicLink(root.resolve("alias"), original);
        Path originalBackup = Files.createDirectory(original.resolve("backup"));
        Path replacementBackup = Files.createDirectory(replacement.resolve("backup"));
        VerifiedBackupStore store = new VerifiedBackupStore(alias.resolve("backup"));

        Files.delete(alias);
        Files.createSymbolicLink(alias, replacement);
        create(store);
        assertArrayEquals(SOURCE, Files.readAllBytes(originalBackup.resolve(DATA)));
        assertFalse(Files.exists(replacementBackup.resolve(DATA)));

        Path finalAlias = Files.createSymbolicLink(root.resolve("final-alias"), originalBackup);
        assertThrows(IOException.class, () -> new VerifiedBackupStore(finalAlias));
    }

    @Test public void failedCheckpointSyncRejectsPublicationAndPreservesEvidence() throws Exception {
        Prepared prepared = new Prepared();
        Path checkpoints = root.resolve("checkpoints");
        IOException failure = new IOException("injected checkpoint sync failure");
        BackupCheckpointStore store = new BackupCheckpointStore(
                BackupDirectory.withSyncProbeForTest(checkpoints, () -> { throw failure; }), prepared.preparation);
        assertSame(failure, assertThrows(IOException.class, () -> store.record(prepared.evidence)));
        byte[] checkpoint = Files.readAllBytes(checkpoints.resolve(READY));
        assertThrows(IOException.class, () -> store.record(prepared.evidence));
        assertArrayEquals(checkpoint, Files.readAllBytes(checkpoints.resolve(READY)));
        assertEquals(BackupPreparation.Inspection.COPY_MATCHES, prepared.preparation.inspect(prepared.evidence.plan));
        // Reopening can see the bytes but cannot establish the failed sync was durable.
        assertEquals(BackupCheckpointStore.Inspection.MATCHING_CHECKPOINT,
            new BackupCheckpointStore(checkpoints, prepared.preparation).inspect(prepared.evidence.plan));
        assertFalse(Files.exists(root.resolve("reviews").resolve(ID + ".review")));
    }

    @Test public void replacingPinnedCheckpointDirectoryRejectsPublicationAndInspection() throws Exception {
        Prepared prepared = new Prepared();
        Path checkpoints = root.resolve("checkpoints");
        Path renamed = root.resolve("renamed-checkpoints");
        BackupCheckpointStore store = new BackupCheckpointStore(
                BackupDirectory.withSyncProbeForTest(checkpoints, () -> {
                    Files.move(checkpoints, renamed);
                    Files.createDirectory(checkpoints);
                    Files.copy(renamed.resolve(READY), checkpoints.resolve(READY));
                }), prepared.preparation);
        assertThrows(IOException.class, () -> store.record(prepared.evidence));
        assertTrue(Files.size(renamed.resolve(READY)) > 0);
        assertEquals(BackupCheckpointStore.Inspection.NEEDS_REVIEW, store.inspect(prepared.evidence.plan));
    }

    @Test public void androidRejectsHostOnlyNoSyncBackend() throws Exception {
        BackupDirectory.Backend unused = new BackupDirectory.Backend() {
            public Object identity(Path path) { throw new AssertionError("Host backend must not be invoked on Android"); }
            public BackupDirectory.Handle open(Path path) { throw new AssertionError("Host backend must not be invoked on Android"); }
        };
        assertThrows(IllegalStateException.class, () -> BackupDirectory.withBackendForJvmTest(root.resolve("host-only"), unused));
        assertFalse(Files.exists(root.resolve("host-only")));
    }

    private final class Prepared {
        final BackupPreparation preparation;
        final OriginalBackupPreparer.Evidence evidence;

        Prepared() throws Exception {
            preparation = new BackupPreparation(new BackupPlanStore(root.resolve("plans")),
                    new VerifiedBackupStore(root.resolve("backup")));
            BackupPlanStore.Plan plan = new BackupPlanStore.Plan(ID, URI, "synthetic.jpg", SOURCE.length, 42, hash);
            evidence = new OriginalBackupPreparer(preparation).prepare(plan, new OriginalBackupPreparer.Source() {
                @Override public String uri() { return URI; }
                @Override public OriginalBackupPreparer.Hints hints() {
                    return new OriginalBackupPreparer.Hints(SOURCE.length, 42);
                }
                @Override public OriginalBackupPreparer.Opened openOriginal() {
                    return new OriginalBackupPreparer.Opened() {
                        final InputStream input = new ByteArrayInputStream(SOURCE);
                        @Override public long size() { return SOURCE.length; }
                        @Override public InputStream stream() { return input; }
                        @Override public void close() throws IOException { input.close(); }
                    };
                }
            });
        }
    }
}
