package cc.fishese.photometadataeditor;

import android.util.Log;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import java.io.IOException;
import java.nio.file.AccessDeniedException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import org.junit.Test;
import org.junit.runner.RunWith;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;

/** Exercises journal locks using only dedicated app-private cache files. */
@RunWith(AndroidJUnit4.class)
public final class EditJournalOperationGuardInstrumentedTest {
    private static final String PHOTO_ID = "0123456789abcdef0123456789abcdef";
    private static final String OTHER_PHOTO_ID = "abcdef0123456789abcdef0123456789";

    private static final class Fixture implements AutoCloseable {
        final Path root = Files.createTempDirectory(InstrumentationRegistry.getInstrumentation()
            .getTargetContext().getCacheDir().toPath(), "pme-operation-guard-").toRealPath();
        final Path directory = root.resolve("journals");
        final Path lock = directory.resolve("operation.lock");

        Fixture() throws IOException {}

        @Override public void close() throws IOException {
            // Walk the dedicated fixture tree without following any alias created by a test.
            try (Stream<Path> files = Files.walk(root)) {
                for (Path path : files.sorted(Comparator.reverseOrder()).toArray(Path[]::new)) {
                    Files.delete(path);
                }
            }
        }
    }

    @Test public void guardRequiresExactStoreAndLiveOwner() throws Exception {
        try (Fixture fixture = new Fixture()) {
            EditJournalStore store = new EditJournalStore(fixture.directory);
            EditJournalStore sameDirectory = new EditJournalStore(fixture.directory);
            EditJournalStore otherDirectory = new EditJournalStore(fixture.root.resolve("other"));
            EditJournalStore.OperationGuard operation;
            try (EditJournalStore.OperationGuard held = store.acquireOperation();
                 EditJournalStore.OperationGuard unrelated = otherDirectory.acquireOperation()) {
                operation = held;
                store.requireOperation(held);
                otherDirectory.requireOperation(unrelated);
                assertThrows(IOException.class, () -> store.requireOperation(null));
                assertThrows(IOException.class, () -> sameDirectory.requireOperation(held));
                assertThrows(IOException.class, () -> otherDirectory.requireOperation(held));
            }
            assertThrows(IOException.class, () -> store.requireOperation(operation));
            operation.close();
            try (EditJournalStore.OperationGuard next = sameDirectory.acquireOperation()) {
                sameDirectory.requireOperation(next);
                assertThrows(IOException.class, () -> store.requireOperation(operation));
            }
        }
    }

    @Test public void wrongThreadCannotUseOrCloseGuard() throws Exception {
        try (Fixture fixture = new Fixture()) {
            EditJournalStore store = new EditJournalStore(fixture.directory);
            try (EditJournalStore.OperationGuard held = store.acquireOperation()) {
                FutureTask<Void> check = new FutureTask<>(() -> {
                    assertThrows(IOException.class, () -> store.requireOperation(held));
                    assertThrows(IOException.class, held::close);
                    assertNull(assertThrows(IOException.class, store::acquireOperation).getCause());
                    return null;
                });
                Thread contender = new Thread(check, "test-photo-operation-contender");
                contender.setDaemon(true);
                contender.start();
                check.get(5, TimeUnit.SECONDS);
                store.requireOperation(held);
            }
            try (EditJournalStore.OperationGuard next = store.acquireOperation()) {
                store.requireOperation(next);
            }
        }
    }

    @Test public void aliasedAndSameRootContendersAreRefusedBeforeChannelOverlap() throws Exception {
        try (Fixture fixture = new Fixture()) {
            EditJournalStore store = new EditJournalStore(fixture.directory);
            EditJournalStore sameDirectory = new EditJournalStore(fixture.directory);
            Path parentAlias = Files.createSymbolicLink(fixture.root.resolve("parent-alias"), fixture.root);
            EditJournalStore aliasedStore = new EditJournalStore(parentAlias.resolve("journals"));
            try (EditJournalStore.OperationGuard held = store.acquireOperation()) {
                assertNull(assertThrows(IOException.class, store::acquireOperation).getCause());
                assertNull(assertThrows(IOException.class, sameDirectory::acquireOperation).getCause());
                assertNull(assertThrows(IOException.class, aliasedStore::acquireOperation).getCause());
                store.requireOperation(held);
            }
            try (EditJournalStore.OperationGuard next = aliasedStore.acquireOperation()) {
                aliasedStore.requireOperation(next);
            }
        }
    }

    @Test public void heldDirectoryReplacementAndRenamedAliasAreRejected() throws Exception {
        try (Fixture fixture = new Fixture()) {
            EditJournalStore original = new EditJournalStore(fixture.directory);
            try (EditJournalStore.OperationGuard held = original.acquireOperation()) {
                Path moved = Files.move(fixture.directory, fixture.root.resolve("moved"));
                EditJournalStore replacement = new EditJournalStore(fixture.directory);
                EditJournalStore movedStore = new EditJournalStore(moved);
                assertThrows(IOException.class, () -> original.requireOperation(held));
                assertNull(assertThrows(IOException.class, replacement::acquireOperation).getCause());
                assertNull(assertThrows(IOException.class, movedStore::acquireOperation).getCause());
                assertFalse(Files.exists(fixture.lock, LinkOption.NOFOLLOW_LINKS));
            }
            assertThrows(IOException.class, original::acquireOperation);
            EditJournalStore replacement = new EditJournalStore(fixture.directory);
            try (EditJournalStore.OperationGuard next = replacement.acquireOperation()) {
                replacement.requireOperation(next);
            }
        }
    }

    @Test public void lockFileReplacementInvalidatesHeldGuard() throws Exception {
        try (Fixture fixture = new Fixture()) {
            EditJournalStore store = new EditJournalStore(fixture.directory);
            try (EditJournalStore.OperationGuard held = store.acquireOperation()) {
                Files.move(fixture.lock, fixture.root.resolve("moved-lock"));
                Files.createFile(fixture.lock);
                assertThrows(IOException.class, () -> store.requireOperation(held));
                assertNull(assertThrows(IOException.class, store::acquireOperation).getCause());
            }
            try (EditJournalStore.OperationGuard next = store.acquireOperation()) {
                store.requireOperation(next);
            }
        }
    }

    @Test public void invalidLockPathDoesNotLeakReservation() throws Exception {
        try (Fixture fixture = new Fixture()) {
            EditJournalStore store = new EditJournalStore(fixture.directory);
            Files.createDirectory(fixture.lock);
            assertThrows(IOException.class, store::acquireOperation);
            Files.delete(fixture.lock);
            Path target = Files.createFile(fixture.root.resolve("target"));
            Files.createSymbolicLink(fixture.lock, target);
            assertThrows(IOException.class, store::acquireOperation);
            Files.delete(fixture.lock);
            boolean hardLinkCreated = false;
            try {
                Files.createLink(fixture.lock, target);
                hardLinkCreated = true;
            } catch (AccessDeniedException | UnsupportedOperationException unavailable) {
                Log.i("EditJournalGuardTest", "Hard-link case unavailable in app-private storage");
            }
            if (hardLinkCreated) {
                assertThrows(IOException.class, store::acquireOperation);
                Files.delete(fixture.lock);
            }
            try (EditJournalStore.OperationGuard next = store.acquireOperation()) {
                store.requireOperation(next);
            }
        }
    }

    @Test public void finalDirectorySymlinkDoesNotProvisionLock() throws Exception {
        try (Fixture fixture = new Fixture()) {
            Files.createDirectory(fixture.directory);
            Path alias = Files.createSymbolicLink(fixture.root.resolve("journal-alias"), fixture.directory);
            assertThrows(IOException.class, () -> new EditJournalStore(alias));
            assertFalse(Files.exists(fixture.lock, LinkOption.NOFOLLOW_LINKS));
            EditJournalStore store = new EditJournalStore(fixture.directory);
            try (EditJournalStore.OperationGuard next = store.acquireOperation()) {
                store.requireOperation(next);
            }
        }
    }

    @Test public void photoReservationRejectsDuplicateChannelsAndAllowsIndependentGuards() throws Exception {
        try (Fixture fixture = new Fixture()) {
            EditJournalStore store = new EditJournalStore(fixture.directory);
            EditJournalStore sameDirectory = new EditJournalStore(fixture.directory);
            Path parentAlias = Files.createSymbolicLink(fixture.root.resolve("parent-alias"), fixture.root);
            EditJournalStore aliasedStore = new EditJournalStore(parentAlias.resolve("journals"));
            EditJournalStore otherDirectory = new EditJournalStore(fixture.root.resolve("other"));
            try (EditJournalStore.Guard held = store.acquire(PHOTO_ID);
                 EditJournalStore.Guard otherPhoto = sameDirectory.acquire(OTHER_PHOTO_ID);
                 EditJournalStore.Guard otherRoot = otherDirectory.acquire(PHOTO_ID)) {
                assertNull(assertThrows(IOException.class, () -> store.acquire(PHOTO_ID)).getCause());
                assertNull(assertThrows(IOException.class, () -> sameDirectory.acquire(PHOTO_ID)).getCause());
                assertNull(assertThrows(IOException.class, () -> aliasedStore.acquire(PHOTO_ID)).getCause());
                FutureTask<Void> check = new FutureTask<>(() -> {
                    assertThrows(IOException.class, held::close);
                    assertNull(assertThrows(IOException.class, () -> sameDirectory.acquire(PHOTO_ID)).getCause());
                    return null;
                });
                Thread contender = new Thread(check, "test-photo-lock-contender");
                contender.setDaemon(true);
                contender.start();
                check.get(5, TimeUnit.SECONDS);
            }
            try (EditJournalStore.Guard next = aliasedStore.acquire(PHOTO_ID)) {
                assertNull(assertThrows(IOException.class, () -> store.acquire(PHOTO_ID)).getCause());
            }
        }
    }

    @Test public void photoReservationRejectsReplacedPathAndMovedDirectoryIdentity() throws Exception {
        try (Fixture fixture = new Fixture()) {
            EditJournalStore original = new EditJournalStore(fixture.directory);
            EditJournalStore replacement;
            EditJournalStore movedStore;
            try (EditJournalStore.Guard held = original.acquire(PHOTO_ID)) {
                Path moved = Files.move(fixture.directory, fixture.root.resolve("moved"));
                replacement = new EditJournalStore(fixture.directory);
                movedStore = new EditJournalStore(moved);
                assertNull(assertThrows(IOException.class, () -> replacement.acquire(PHOTO_ID)).getCause());
                assertNull(assertThrows(IOException.class, () -> movedStore.acquire(PHOTO_ID)).getCause());
                assertFalse(Files.exists(fixture.directory.resolve(PHOTO_ID + ".lock"), LinkOption.NOFOLLOW_LINKS));
            }
            try (EditJournalStore.Guard replacementGuard = replacement.acquire(PHOTO_ID);
                 EditJournalStore.Guard movedGuard = movedStore.acquire(PHOTO_ID)) {
                // These now refer to physically different directories.
            }
        }
    }

    @Test public void invalidPhotoLockPathDoesNotLeakReservation() throws Exception {
        try (Fixture fixture = new Fixture()) {
            EditJournalStore store = new EditJournalStore(fixture.directory);
            Path obstruction = Files.createDirectory(fixture.directory.resolve(PHOTO_ID + ".lock"));
            assertThrows(IOException.class, () -> store.acquire(PHOTO_ID));
            Files.delete(obstruction);
            try (EditJournalStore.Guard next = store.acquire(PHOTO_ID)) {
                assertNull(assertThrows(IOException.class, () -> store.acquire(PHOTO_ID)).getCause());
            }
        }
    }
}
