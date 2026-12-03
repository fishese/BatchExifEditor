package cc.fishese.photometadataeditor;

import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import org.junit.Test;
import org.junit.runner.RunWith;
import static cc.fishese.photometadataeditor.LegacyTimestampQuarantine.Kind.*;
import static org.junit.Assert.*;

@RunWith(AndroidJUnit4.class)
public final class LegacyTimestampQuarantineInstrumentedTest {
    private static final String ID = "1".repeat(32);

    private static final class Fixture implements AutoCloseable {
        final Path base;
        final Path root;
        final Path journalDirectory;
        final Path timestampDirectory;
        final EditJournalStore journals;

        Fixture() throws IOException {
            Path cache = InstrumentationRegistry.getInstrumentation().getTargetContext().getCacheDir().toPath();
            base = Files.createTempDirectory(cache, "pme-timestamp-quarantine-").toRealPath();
            root = base.resolve("drafts");
            journalDirectory = root.resolve("journals");
            timestampDirectory = root.resolve("timestamp-transactions");
            journals = new EditJournalStore(journalDirectory);
        }

        @Override public void close() throws IOException {
            try (Stream<Path> files = Files.walk(base)) {
                for (Path file : files.sorted(Comparator.reverseOrder()).toArray(Path[]::new)) Files.delete(file);
            }
        }
    }

    @Test public void absentAndEmptyNamespaceAllowAnObservationWithOrdinaryJournalNames() throws Exception {
        try (Fixture fixture = new Fixture();
             EditJournalStore.OperationGuard operation = fixture.journals.acquireOperation()) {
            Files.createFile(fixture.journalDirectory.resolve(ID + ".lock"));
            byte[] journal = {1, 2, 3};
            Path record = Files.write(fixture.journalDirectory.resolve(ID + ".00.journal"), journal);
            Files.createFile(fixture.journalDirectory.resolve(ID + ".01." + "2".repeat(32) + ".partial"));

            assertEquals(CLEAR, fixture.journals.observeTimestampEvidence(operation).kind);
            assertFalse(Files.exists(fixture.timestampDirectory, LinkOption.NOFOLLOW_LINKS));
            Files.createDirectory(fixture.timestampDirectory);
            fixture.journals.requireNoTimestampEvidence(operation);

            assertArrayEquals(journal, Files.readAllBytes(record));
            try (Stream<Path> entries = Files.list(fixture.timestampDirectory)) {
                assertEquals(0, entries.count());
            }
        }
    }

    @Test public void anyTimestampEntryBlocksAndFreshCheckInvalidatesEarlierClearObservation() throws Exception {
        try (Fixture fixture = new Fixture();
             EditJournalStore.OperationGuard operation = fixture.journals.acquireOperation()) {
            Files.createDirectory(fixture.timestampDirectory);
            assertEquals(CLEAR, fixture.journals.observeTimestampEvidence(operation).kind);

            for (String name : new String[]{"timestamp-operation.lock", "lone.claim", "COMMITTED.record", "unknown"}) {
                byte[] content = {0, 9};
                Path evidence = Files.write(fixture.timestampDirectory.resolve(name), content);
                LegacyTimestampQuarantine.Blocked blocked = assertThrows(LegacyTimestampQuarantine.Blocked.class,
                    () -> fixture.journals.requireNoTimestampEvidence(operation));
                assertEquals(TIMESTAMP_EVIDENCE, blocked.observation.kind);
                assertArrayEquals(content, Files.readAllBytes(evidence));
                Files.delete(evidence);
            }
            Path nested = Files.createDirectory(fixture.timestampDirectory.resolve("unexpected-directory"));
            assertEquals(TIMESTAMP_EVIDENCE, fixture.journals.observeTimestampEvidence(operation).kind);
            assertTrue(Files.isDirectory(nested, LinkOption.NOFOLLOW_LINKS));
        }
    }

    @Test public void looseTimestampNamesInLegacyDirectoryQuarantineTheRoot() throws Exception {
        try (Fixture fixture = new Fixture();
             EditJournalStore.OperationGuard operation = fixture.journals.acquireOperation()) {
            for (String name : new String[]{"timestamp-operation.lock", ID + ".00.claim", ID + ".00.record"}) {
                Path evidence = Files.createFile(fixture.journalDirectory.resolve(name));
                assertEquals(TIMESTAMP_EVIDENCE, fixture.journals.observeTimestampEvidence(operation).kind);
                assertTrue(Files.isRegularFile(evidence, LinkOption.NOFOLLOW_LINKS));
                Files.delete(evidence);
            }
        }
    }

    @Test public void symlinkNonDirectoryAndUnknownJournalEntriesAreUntrusted() throws Exception {
        try (Fixture fixture = new Fixture();
             EditJournalStore.OperationGuard operation = fixture.journals.acquireOperation()) {
            Path other = Files.createDirectory(fixture.base.resolve("other"));
            Files.createSymbolicLink(fixture.timestampDirectory, other);
            assertEquals(UNTRUSTED_STORAGE, fixture.journals.observeTimestampEvidence(operation).kind);
            Files.delete(fixture.timestampDirectory);
            Files.createFile(fixture.timestampDirectory);
            assertEquals(UNTRUSTED_STORAGE, fixture.journals.observeTimestampEvidence(operation).kind);
            Files.delete(fixture.timestampDirectory);

            Path name = Files.createFile(fixture.journalDirectory.resolve("unknown"));
            assertEquals(UNTRUSTED_STORAGE, fixture.journals.observeTimestampEvidence(operation).kind);
            Files.delete(name);
            Path record = fixture.journalDirectory.resolve(ID + ".00.journal");
            Files.createSymbolicLink(record, other);
            assertEquals(UNTRUSTED_STORAGE, fixture.journals.observeTimestampEvidence(operation).kind);
            Files.delete(record);
            Files.createDirectory(record);
            assertEquals(UNTRUSTED_STORAGE, fixture.journals.observeTimestampEvidence(operation).kind);
        }
    }

    @Test public void verifiesParentAliasesAndRejectsFinalRootSymlink() throws Exception {
        try (Fixture fixture = new Fixture()) {
            Path aliasedParent = Files.createSymbolicLink(fixture.base.resolve("parent-alias"), fixture.base);
            EditJournalStore parentAlias = new EditJournalStore(aliasedParent.resolve("drafts").resolve("journals"));
            try (EditJournalStore.OperationGuard operation = parentAlias.acquireOperation()) {
                assertEquals(CLEAR, parentAlias.observeTimestampEvidence(operation).kind);
            }

            Path aliasedRoot = Files.createSymbolicLink(fixture.base.resolve("root-alias"), fixture.root);
            EditJournalStore rootAlias = new EditJournalStore(aliasedRoot.resolve("journals"));
            try (EditJournalStore.OperationGuard operation = rootAlias.acquireOperation()) {
                assertEquals(UNTRUSTED_STORAGE, rootAlias.observeTimestampEvidence(operation).kind);
            }
        }
    }

    @Test public void replacingTheRootWhilePreservingTheHeldJournalInodeIsUntrusted() throws Exception {
        try (Fixture fixture = new Fixture();
             EditJournalStore.OperationGuard operation = fixture.journals.acquireOperation()) {
            assertEquals(CLEAR, fixture.journals.observeTimestampEvidence(operation).kind);
            Path retired = Files.move(fixture.root, fixture.base.resolve("retired"));
            Files.createDirectory(fixture.root);
            Files.move(retired.resolve("journals"), fixture.journalDirectory);

            fixture.journals.requireOperation(operation);
            assertEquals(UNTRUSTED_STORAGE, fixture.journals.observeTimestampEvidence(operation).kind);
            assertFalse(Files.exists(fixture.timestampDirectory, LinkOption.NOFOLLOW_LINKS));
        }
    }

    @Test public void observesOnlyWithAnExactLiveOperationGuard() throws Exception {
        try (Fixture fixture = new Fixture()) {
            EditJournalStore sameRoot = new EditJournalStore(fixture.journalDirectory);
            EditJournalStore.OperationGuard operation = fixture.journals.acquireOperation();
            try (EditJournalStore.OperationGuard held = operation) {
                assertThrows(IOException.class, () -> sameRoot.observeTimestampEvidence(held));
                FutureTask<Void> attempt = new FutureTask<>(() -> {
                    assertThrows(IOException.class, () -> fixture.journals.observeTimestampEvidence(held));
                    return null;
                });
                Thread other = new Thread(attempt, "test-timestamp-observation-contender");
                other.setDaemon(true);
                other.start();
                attempt.get(5, TimeUnit.SECONDS);
                assertEquals(CLEAR, fixture.journals.observeTimestampEvidence(held).kind);
            }
            assertThrows(IOException.class, () -> fixture.journals.observeTimestampEvidence(operation));
        }
    }

    @Test public void interruptedObservationFailsClosedAndPreservesCancellation() throws Exception {
        try (Fixture fixture = new Fixture();
             EditJournalStore.OperationGuard operation = fixture.journals.acquireOperation()) {
            Thread.currentThread().interrupt();
            try {
                assertEquals(UNTRUSTED_STORAGE, fixture.journals.observeTimestampEvidence(operation).kind);
                assertTrue(Thread.currentThread().isInterrupted());
            } finally {
                Thread.interrupted();
            }
        }
    }
}
