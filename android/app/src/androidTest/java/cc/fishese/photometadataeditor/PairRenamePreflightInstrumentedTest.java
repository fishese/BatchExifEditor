package cc.fishese.photometadataeditor;

import android.system.Os;
import android.system.OsConstants;
import android.system.StructStat;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static cc.fishese.photometadataeditor.PairRenamePreflight.Layout.*;

@RunWith(AndroidJUnit4.class)
public class PairRenamePreflightInstrumentedTest {
    private static final byte[] JPEG = {(byte) 0xff, (byte) 0xd8, 1, 2, (byte) 0xff, (byte) 0xd9};
    private static final byte[] ORF = {0x49, 0x49, 0x52, 0x4f, 3, 4};
    private static final byte[] UNRELATED = {9, 8, 7};
    private Path directory, jpeg, orf, jpegTarget, orfTarget, unrelated;
    private FileTime orfModified;
    private PrivateFolder folder;
    private PairRenamePreflight.Plan plan;

    @Before public void createPrivateFixtures() throws Exception {
        directory = Files.createTempDirectory(InstrumentationRegistry.getInstrumentation()
            .getTargetContext().getCacheDir().toPath(), "pme-pair-inspection-");
        jpeg = Files.write(directory.resolve("Camera.JPG"), JPEG);
        orf = Files.write(directory.resolve("CAMERA.ORF"), ORF);
        unrelated = Files.write(directory.resolve("other.ORF"), UNRELATED);
        jpegTarget = directory.resolve("Target.JPG");
        orfTarget = directory.resolve("Target.ORF");
        orfModified = Files.getLastModifiedTime(orf);
        folder = new PrivateFolder(directory);
        plan = new PairRenamePreflight.Plan(identity(Os.lstat(directory.toString())),
            new PairRenamePreflight.FilePlan(entry(jpeg), name(jpegTarget), digest(JPEG)),
            new PairRenamePreflight.FilePlan(entry(orf), name(orfTarget), digest(ORF)));
    }

    @After public void removePrivateFixtures() throws Exception {
        if (directory == null) return;
        try (DirectoryStream<Path> paths = Files.newDirectoryStream(directory)) {
            for (Path path : paths) Files.delete(path);
        }
        Files.delete(directory);
    }

    @Test public void recognizesInterruptedRenameAndRollbackLayouts() throws Exception {
        assertEquals(ORIGINAL_NAMES, inspect());
        // Only the test changes these names to simulate a stop after either move.
        Files.move(jpeg, jpegTarget);
        assertEquals(JPEG_AT_TARGET, inspect());
        Files.move(orf, orfTarget);
        assertEquals(BOTH_AT_TARGET, inspect());
        Files.move(jpegTarget, jpeg);
        assertEquals(ORF_AT_TARGET, inspect());
        Files.move(orfTarget, orf);
        assertEquals(ORIGINAL_NAMES, inspect());

        assertArrayEquals(JPEG, Files.readAllBytes(jpeg));
        assertArrayEquals(ORF, Files.readAllBytes(orf));
        assertArrayEquals(UNRELATED, Files.readAllBytes(unrelated));
        assertEquals(orfModified, Files.getLastModifiedTime(orf));
        assertFalse(Files.exists(jpegTarget));
        assertFalse(Files.exists(orfTarget));
    }

    @Test public void refusesOccupiedOrAmbiguousStemsWithoutReadingUnrelatedFiles() throws Exception {
        for (String name : new String[]{"Target.JPG", "Target.ORF", "TARGET.JpEg", "ＴＡＲＧＥＴ.orf", "camera.jpeg"}) {
            Path blocked = Files.write(directory.resolve(name), UNRELATED);
            assertEquals(NEEDS_REVIEW, inspect());
            assertArrayEquals(UNRELATED, Files.readAllBytes(blocked));
            Files.delete(blocked);
        }
        assertEquals(0, folder.hashReads);
        assertEquals(ORIGINAL_NAMES, inspect());
        assertEquals(2, folder.hashReads);
    }

    @Test public void refusesNonRegularTargets() throws Exception {
        Files.createDirectory(orfTarget);
        assertEquals(NEEDS_REVIEW, inspect());
        Files.delete(orfTarget);
        Files.createSymbolicLink(orfTarget, directory.resolve("missing.ORF"));
        assertEquals(NEEDS_REVIEW, inspect());
        Files.delete(orfTarget);
        assertEquals(0, folder.hashReads);
        assertArrayEquals(JPEG, Files.readAllBytes(jpeg));
        assertArrayEquals(UNRELATED, Files.readAllBytes(unrelated));
    }

    @Test public void refusesAliasedIdentityInAnOtherwiseMatchingListing() throws Exception {
        PrivateFolder aliased = new PrivateFolder(directory) {
            @Override public PairRenamePreflight.Snapshot snapshot() throws Exception {
                PairRenamePreflight.Snapshot actual = super.snapshot();
                List<PairRenamePreflight.Entry> children = new ArrayList<>(actual.children);
                // A provider can expose aliases even when this filesystem disallows hard links.
                PairRenamePreflight.Entry source = entry(jpeg);
                children.add(new PairRenamePreflight.Entry("alias.bin", source.identity, source.size, source.modified));
                return new PairRenamePreflight.Snapshot(actual.directoryIdentity, children);
            }
        };
        assertEquals(NEEDS_REVIEW, PairRenamePreflight.inspect(plan, aliased));
        assertEquals(0, aliased.hashReads);
        assertArrayEquals(JPEG, Files.readAllBytes(jpeg));
        assertArrayEquals(ORF, Files.readAllBytes(orf));
    }

    @Test public void refusesMissingOrSubstitutedFilesEvenIfBytesMatch() throws Exception {
        Path relocated = directory.resolve("unplanned.ORF");
        Files.move(orf, relocated);
        assertEquals(NEEDS_REVIEW, inspect());
        Files.move(relocated, orf);
        // Keep the old inode allocated until the substitute has been created.
        Path original = directory.resolve("saved.jpg");
        Files.move(jpeg, original);
        Files.write(jpeg, JPEG);
        Files.setLastModifiedTime(jpeg, Files.getLastModifiedTime(original));
        assertEquals(NEEDS_REVIEW, inspect());
        assertArrayEquals(JPEG, Files.readAllBytes(original));
        assertArrayEquals(JPEG, Files.readAllBytes(jpeg));
    }

    @Test public void rechecksRawBytesEvenWithTheSameSizeIdentityAndTime() throws Exception {
        Files.move(jpeg, jpegTarget);
        Files.move(orf, orfTarget);
        byte[] changed = ORF.clone();
        changed[changed.length - 1]++;
        Files.write(orfTarget, changed);
        Files.setLastModifiedTime(orfTarget, orfModified);
        assertEquals(plan.orf.source.identity, entry(orfTarget).identity);
        assertEquals(plan.orf.source.modified, entry(orfTarget).modified);
        assertEquals(NEEDS_REVIEW, inspect());
        assertArrayEquals(JPEG, Files.readAllBytes(jpegTarget));
        assertArrayEquals(changed, Files.readAllBytes(orfTarget));
    }

    @Test public void refusesAnOriginalNameReoccupiedAfterInterruption() throws Exception {
        Files.move(jpeg, jpegTarget);
        Files.write(jpeg, UNRELATED);
        assertEquals(NEEDS_REVIEW, inspect());
        assertArrayEquals(UNRELATED, Files.readAllBytes(jpeg));
        assertArrayEquals(JPEG, Files.readAllBytes(jpegTarget));
        assertArrayEquals(ORF, Files.readAllBytes(orf));
    }

    @Test public void rechecksNamespaceAfterReadingThePair() throws Exception {
        PrivateFolder changingFolder = new PrivateFolder(directory) {
            @Override public String sha256(PairRenamePreflight.Entry item) throws Exception {
                String found = super.sha256(item);
                if (item.name.equals(name(orf))) Files.write(orfTarget, UNRELATED);
                return found;
            }
        };
        assertEquals(NEEDS_REVIEW, PairRenamePreflight.inspect(plan, changingFolder));
        assertArrayEquals(UNRELATED, Files.readAllBytes(orfTarget));
        assertArrayEquals(JPEG, Files.readAllBytes(jpeg));
        assertArrayEquals(ORF, Files.readAllBytes(orf));
    }

    @Test public void refusesWrongFolderAndInvalidPlans() throws Exception {
        PairRenamePreflight.Plan otherFolder = new PairRenamePreflight.Plan("wrong-folder", plan.jpeg, plan.orf);
        assertEquals(NEEDS_REVIEW, PairRenamePreflight.inspect(otherFolder, folder));
        assertEquals(0, folder.hashReads);
        assertThrows(IllegalArgumentException.class, () ->
            new PairRenamePreflight.FilePlan(plan.jpeg.source, "../Target.JPG", plan.jpeg.sha256));
        assertThrows(IllegalArgumentException.class, () ->
            new PairRenamePreflight.Plan(plan.directoryIdentity, plan.jpeg,
                new PairRenamePreflight.FilePlan(plan.orf.source, "Different.ORF", plan.orf.sha256)));
        assertThrows(IllegalArgumentException.class, () ->
            new PairRenamePreflight.Plan(plan.directoryIdentity,
                new PairRenamePreflight.FilePlan(plan.jpeg.source, "camera.JPG", plan.jpeg.sha256),
                new PairRenamePreflight.FilePlan(plan.orf.source, "camera.ORF", plan.orf.sha256)));
    }

    private PairRenamePreflight.Layout inspect() throws Exception {
        return PairRenamePreflight.inspect(plan, folder);
    }

    private static String name(Path path) {
        return path.getFileName().toString();
    }

    private static String identity(StructStat stat) {
        return stat.st_dev + ":" + stat.st_ino;
    }

    private static PairRenamePreflight.Entry entry(Path path) throws Exception {
        StructStat stat = Os.lstat(path.toString());
        return new PairRenamePreflight.Entry(name(path), OsConstants.S_ISREG(stat.st_mode) ? identity(stat) : null,
            stat.st_size, Files.getLastModifiedTime(path, LinkOption.NOFOLLOW_LINKS).toMillis());
    }

    private static String digest(byte[] bytes) throws Exception {
        StringBuilder hex = new StringBuilder(64);
        for (byte value : MessageDigest.getInstance("SHA-256").digest(bytes))
            hex.append(String.format(Locale.ROOT, "%02x", value & 0xff));
        return hex.toString();
    }

    private static class PrivateFolder implements PairRenamePreflight.Folder {
        private final Path directory;
        int hashReads;

        PrivateFolder(Path directory) {
            this.directory = directory;
        }

        @Override public PairRenamePreflight.Snapshot snapshot() throws Exception {
            List<PairRenamePreflight.Entry> children = new ArrayList<>();
            try (DirectoryStream<Path> paths = Files.newDirectoryStream(directory)) {
                for (Path path : paths) children.add(entry(path));
            }
            return new PairRenamePreflight.Snapshot(identity(Os.lstat(directory.toString())), children);
        }

        @Override public String sha256(PairRenamePreflight.Entry expected) throws Exception {
            hashReads++;
            Path path = directory.resolve(expected.name);
            verify(expected, entry(path));
            byte[] bytes = Files.readAllBytes(path);
            verify(expected, entry(path));
            if (expected.size != bytes.length) throw new IOException("Private fixture size changed");
            return digest(bytes);
        }

        private static void verify(PairRenamePreflight.Entry expected, PairRenamePreflight.Entry current) throws IOException {
            if (!expected.identity.equals(current.identity) || expected.size != current.size
                    || expected.modified != current.modified) throw new IOException("Private fixture changed");
        }
    }
}
