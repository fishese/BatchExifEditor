package cc.fishese.photometadataeditor;

import android.content.Context;
import android.content.pm.ApplicationInfo;
import android.os.Build;
import android.os.ParcelFileDescriptor;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructStat;
import android.util.Log;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import java.io.File;
import java.io.FileDescriptor;
import java.nio.file.DirectoryStream;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Arrays;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import static org.junit.Assert.*;
import static org.junit.Assume.assumeTrue;

@RunWith(AndroidJUnit4.class)
public class PairRenameSyscallInstrumentedTest {
    private static final byte[] JPEG_BYTES = {(byte) 0xff, (byte) 0xd8, (byte) 0xff, (byte) 0xd9};
    private static final byte[] ORF_BYTES = {0x49, 0x49, 0x52, 0x4f};
    private static final byte[] OCCUPANT = {4, 6, 2};
    private static final int JPEG = 0, ORF = 1;
    private Path directory, jpeg, orf, jpegTarget, orfTarget;
    private ParcelFileDescriptor heldDirectory;

    // The test-only library accepts only these fixture selectors and has no path input.
    private static native int renameFixtureNoReplace(int directoryFd, int fixture);
    private static native int linkHeldJpegFixture(int directoryFd, int sourceFd, boolean procFdRoute);

    @Before public void openSyntheticDirectory() throws Exception {
        assumeTrue("Explicit emulator syscall opt-in required", "true".equals(
            InstrumentationRegistry.getArguments().getString("pmePairRenameSyscallProbe")));
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        assertEquals("cc.fishese.photometadataeditor.phoneacceptance", context.getPackageName());
        assertTrue("Use an Android 11+ x86_64 emulator", Build.VERSION.SDK_INT >= 30
            && Arrays.asList(Build.SUPPORTED_ABIS).contains("x86_64")
            && ("ranchu".equals(Build.HARDWARE) || "goldfish".equals(Build.HARDWARE)));
        ApplicationInfo testApp = InstrumentationRegistry.getInstrumentation().getContext().getApplicationInfo();
        String library = "libpme_pair_rename_probe.so";
        File unpacked = new File(testApp.nativeLibraryDir, library);
        System.load(unpacked.isFile() ? unpacked.getAbsolutePath() : testApp.sourceDir + "!/lib/x86_64/" + library);

        directory = Files.createTempDirectory(context.getCacheDir().toPath(), "pme-rename-syscall-");
        FileDescriptor raw = Os.open(directory.toString(), OsConstants.O_RDONLY | OsConstants.O_NONBLOCK
            | OsConstants.O_CLOEXEC | OsConstants.O_NOFOLLOW, 0);
        try {
            StructStat opened = Os.fstat(raw);
            assertTrue(OsConstants.S_ISDIR(opened.st_mode));
            assertSameIdentity(Os.lstat(directory.toString()), opened);
            heldDirectory = ParcelFileDescriptor.dup(raw);
        } finally {
            Os.close(raw);
        }
        jpeg = directory.resolve("Fixture.JPG");
        orf = directory.resolve("Fixture.ORF");
        jpegTarget = directory.resolve("Renamed.JPG");
        orfTarget = directory.resolve("Renamed.ORF");
    }

    @After public void cleanSyntheticDirectory() throws Exception {
        try {
            if (heldDirectory != null) heldDirectory.close();
        } finally {
            if (directory != null) {
                try (DirectoryStream<Path> children = Files.newDirectoryStream(directory)) {
                    for (Path child : children) Files.delete(child);
                }
                Files.delete(directory);
            }
        }
    }

    @Test public void movesBothNamesIndividuallyWithInodesAndContentsIntact() throws Exception {
        Files.write(jpeg, JPEG_BYTES);
        Files.write(orf, ORF_BYTES);
        StructStat jpegBefore = Os.lstat(jpeg.toString());
        StructStat orfBefore = Os.lstat(orf.toString());

        assertEquals(0, rename(JPEG));
        assertFalse(Files.exists(jpeg));
        assertArrayEquals(ORF_BYTES, Files.readAllBytes(orf));
        assertFalse(Files.exists(orfTarget));
        assertEquals(0, rename(ORF));
        assertFalse(Files.exists(orf));
        assertSameIdentity(jpegBefore, Os.lstat(jpegTarget.toString()));
        assertSameIdentity(orfBefore, Os.lstat(orfTarget.toString()));
        assertArrayEquals(JPEG_BYTES, Files.readAllBytes(jpegTarget));
        assertArrayEquals(ORF_BYTES, Files.readAllBytes(orfTarget));
    }

    @Test public void refusesExistingDestinationsIncludingDanglingSymlinks() throws Exception {
        Files.write(jpeg, JPEG_BYTES);
        Files.write(orf, ORF_BYTES);
        Files.write(jpegTarget, OCCUPANT);
        Path missing = directory.resolve("NoSuchFile");
        Files.createSymbolicLink(orfTarget, missing);
        assertEquals(-OsConstants.EEXIST, rename(JPEG));
        assertEquals(-OsConstants.EEXIST, rename(ORF));
        assertArrayEquals(JPEG_BYTES, Files.readAllBytes(jpeg));
        assertArrayEquals(ORF_BYTES, Files.readAllBytes(orf));
        assertArrayEquals(OCCUPANT, Files.readAllBytes(jpegTarget));
        assertEquals(missing, Files.readSymbolicLink(orfTarget));
        assertFalse(Files.exists(missing));
    }

    @Test public void racesExclusiveCreationWithoutClobberingItsWinner() throws Exception {
        ExecutorService workers = Executors.newFixedThreadPool(2);
        try {
            for (int iteration = 0; iteration < 16; iteration++) {
                Files.write(jpeg, JPEG_BYTES, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
                CountDownLatch start = new CountDownLatch(1);
                Future<Integer> renamer = workers.submit(() -> {
                    assertTrue(start.await(5, TimeUnit.SECONDS));
                    return rename(JPEG);
                });
                Future<Boolean> creator = workers.submit(() -> {
                    assertTrue(start.await(5, TimeUnit.SECONDS));
                    try {
                        Files.write(jpegTarget, OCCUPANT, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
                        return true;
                    } catch (FileAlreadyExistsException collision) {
                        return false;
                    }
                });
                start.countDown();
                int result = renamer.get(5, TimeUnit.SECONDS);
                if (creator.get(5, TimeUnit.SECONDS)) {
                    assertEquals(-OsConstants.EEXIST, result);
                    assertArrayEquals(OCCUPANT, Files.readAllBytes(jpegTarget));
                    assertArrayEquals(JPEG_BYTES, Files.readAllBytes(jpeg));
                    Files.delete(jpeg);
                } else {
                    assertEquals(0, result);
                    assertArrayEquals(JPEG_BYTES, Files.readAllBytes(jpegTarget));
                    assertFalse(Files.exists(jpeg));
                }
                Files.delete(jpegTarget);
            }
        } finally {
            workers.shutdownNow();
            assertTrue(workers.awaitTermination(5, TimeUnit.SECONDS));
        }
    }

    @Test public void reportsInvalidOrMissingFixturesWithoutFallback() throws Exception {
        assertEquals(-OsConstants.ENOENT, rename(JPEG));
        assertFalse(Files.exists(jpegTarget));
        Files.write(jpeg, JPEG_BYTES);
        try (ParcelFileDescriptor regular = ParcelFileDescriptor.open(jpeg.toFile(), ParcelFileDescriptor.MODE_READ_ONLY)) {
            assertEquals(-OsConstants.ENOTDIR, renameFixtureNoReplace(regular.getFd(), JPEG));
        }
        assertEquals(-OsConstants.EBADF, renameFixtureNoReplace(-1, JPEG));
        assertEquals(-OsConstants.EINVAL, rename(99));
        assertArrayEquals(JPEG_BYTES, Files.readAllBytes(jpeg));
        assertFalse(Files.exists(jpegTarget));
    }

    @Test public void movesTheCurrentSourceBindingEvenAfterAnInodeSubstitution() throws Exception {
        Files.write(jpeg, JPEG_BYTES);
        StructStat reviewed = Os.lstat(jpeg.toString());
        Path saved = Files.move(jpeg, directory.resolve("Reviewed.JPG"));
        Files.write(jpeg, OCCUPANT);
        StructStat replacement = Os.lstat(jpeg.toString());
        assertNotEquals(reviewed.st_ino, replacement.st_ino);

        assertEquals(0, rename(JPEG));
        assertSameIdentity(replacement, Os.lstat(jpegTarget.toString()));
        assertArrayEquals(OCCUPANT, Files.readAllBytes(jpegTarget));
        assertSameIdentity(reviewed, Os.lstat(saved.toString()));
        assertArrayEquals(JPEG_BYTES, Files.readAllBytes(saved));
    }

    @Test public void emptyPathLinkBindsTheHeldInodeOrLeavesEveryNameAlone() throws Exception {
        observeDescriptorLink(false);
    }

    @Test public void procFdLinkBindsTheHeldInodeOrLeavesEveryNameAlone() throws Exception {
        observeDescriptorLink(true);
    }

    @Test public void descriptorLinkDoesNotReplaceAFileOrDanglingSymlink() throws Exception {
        Files.write(jpeg, JPEG_BYTES);
        try (ParcelFileDescriptor source = openJpeg()) {
            for (boolean procFdRoute : new boolean[]{false, true}) {
                Files.write(jpegTarget, OCCUPANT);
                StructStat occupant = Os.lstat(jpegTarget.toString());
                assertBlockedLink(link(source, procFdRoute));
                assertSameIdentity(occupant, Os.lstat(jpegTarget.toString()));
                assertArrayEquals(OCCUPANT, Files.readAllBytes(jpegTarget));
                Files.delete(jpegTarget);

                Path missing = directory.resolve("NoSuchFile");
                Files.createSymbolicLink(jpegTarget, missing);
                assertBlockedLink(link(source, procFdRoute));
                assertEquals(missing, Files.readSymbolicLink(jpegTarget));
                assertFalse(Files.exists(missing));
                Files.delete(jpegTarget);
                assertArrayEquals(JPEG_BYTES, Files.readAllBytes(jpeg));
                assertEquals(1, Os.fstat(source.getFileDescriptor()).st_nlink);
            }
        }
    }

    @Test public void refusesAnUnlinkedSourceDescriptor() throws Exception {
        Files.write(jpeg, JPEG_BYTES);
        try (ParcelFileDescriptor source = openJpeg()) {
            Files.delete(jpeg);
            assertEquals(0, Os.fstat(source.getFileDescriptor()).st_nlink);
            assertEquals(-OsConstants.ESTALE, link(source, false));
            assertEquals(-OsConstants.ESTALE, link(source, true));
            assertFalse(Files.exists(jpegTarget, LinkOption.NOFOLLOW_LINKS));
        }
    }

    private void observeDescriptorLink(boolean procFdRoute) throws Exception {
        Files.write(jpeg, JPEG_BYTES);
        try (ParcelFileDescriptor source = openJpeg()) {
            StructStat reviewed = Os.fstat(source.getFileDescriptor());
            Path saved = Files.move(jpeg, directory.resolve("Reviewed.JPG"));
            Files.write(jpeg, OCCUPANT);
            StructStat replacement = Os.lstat(jpeg.toString());
            assertNotEquals(reviewed.st_ino, replacement.st_ino);

            int result = link(source, procFdRoute);
            Log.i("PMEPairLinkProbe", (procFdRoute ? "PROC_FD" : "AT_EMPTY_PATH") + " linkat result=" + result
                + (result < 0 ? " (" + Os.strerror(-result) + ")" : ""));
            if (result == 0) {
                assertSameIdentity(reviewed, Os.lstat(jpegTarget.toString()));
                assertArrayEquals(JPEG_BYTES, Files.readAllBytes(jpegTarget));
                assertEquals(2, Os.fstat(source.getFileDescriptor()).st_nlink);
            } else {
                assertPathRouteUnavailable(result);
                assertFalse(Files.exists(jpegTarget, LinkOption.NOFOLLOW_LINKS));
                assertEquals(1, Os.fstat(source.getFileDescriptor()).st_nlink);
            }
            assertSameIdentity(reviewed, Os.lstat(saved.toString()));
            assertArrayEquals(JPEG_BYTES, Files.readAllBytes(saved));
            assertSameIdentity(replacement, Os.lstat(jpeg.toString()));
            assertArrayEquals(OCCUPANT, Files.readAllBytes(jpeg));
        }
    }

    private static void assertBlockedLink(int result) {
        if (result != -OsConstants.EEXIST) assertPathRouteUnavailable(result);
    }

    private static void assertPathRouteUnavailable(int result) {
        assertTrue("Unexpected descriptor link result " + result,
            result == -OsConstants.EPERM || result == -OsConstants.EACCES || result == -OsConstants.ENOENT
                || result == -OsConstants.EOPNOTSUPP || result == -OsConstants.ENOSYS
                || result == -OsConstants.EINVAL || result == -OsConstants.EXDEV);
    }

    private ParcelFileDescriptor openJpeg() throws Exception {
        return ParcelFileDescriptor.open(jpeg.toFile(), ParcelFileDescriptor.MODE_READ_ONLY);
    }

    private int link(ParcelFileDescriptor source, boolean procFdRoute) {
        return linkHeldJpegFixture(heldDirectory.getFd(), source.getFd(), procFdRoute);
    }

    private int rename(int fixture) { return renameFixtureNoReplace(heldDirectory.getFd(), fixture); }

    private static void assertSameIdentity(StructStat expected, StructStat actual) {
        assertEquals(expected.st_dev, actual.st_dev);
        assertEquals(expected.st_ino, actual.st_ino);
    }
}
