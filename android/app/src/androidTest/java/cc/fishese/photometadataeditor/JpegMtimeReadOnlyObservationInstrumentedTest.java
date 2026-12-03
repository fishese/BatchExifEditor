package cc.fishese.photometadataeditor;

import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.ParcelFileDescriptor;
import android.os.Process;
import android.provider.MediaStore;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructStat;
import android.util.Log;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import java.io.File;
import java.io.FileDescriptor;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.Test;
import org.junit.runner.RunWith;
import static org.junit.Assert.*;
import static org.junit.Assume.assumeTrue;

@RunWith(AndroidJUnit4.class)
public final class JpegMtimeReadOnlyObservationInstrumentedTest {
    private static final Pattern FDINFO_MOUNT = Pattern.compile("(?m)^mnt_id:[ \\t]*([1-9][0-9]{0,19})[ \\t]*$");

    @Test public void disabledBuildRejectsBeforeOpeningAnySource() {
        assumeTrue(!BuildConfig.DEBUG || !BuildConfig.WRITE_ACCEPTANCE || !BuildConfig.MTIME_PROTOTYPE
            || Build.VERSION.SDK_INT < 31);
        assertThrows(IOException.class, () -> JpegMtimeReadOnlyObservation.observe(null, null, null));
    }

    @Test public void observesOnlyAnExplicitSyntheticPrimaryItemWithoutChangingIt() throws Exception {
        assumeTrue(BuildConfig.DEBUG && BuildConfig.WRITE_ACCEPTANCE && BuildConfig.MTIME_PROTOTYPE
            && Build.VERSION.SDK_INT >= 31);
        assumeTrue("Emulator required", "ranchu".equals(Build.HARDWARE) || "goldfish".equals(Build.HARDWARE));
        Bundle args = InstrumentationRegistry.getArguments();
        String uri = args.getString("pmeMtimeReadOnlyFixtureUri");
        String id = args.getString("pmeMtimeReadOnlyFixtureId");
        String sha256 = args.getString("pmeMtimeReadOnlyFixtureSha256");
        assumeTrue("A pre-seeded synthetic JPEG and its expected digest are required", uri != null && id != null && sha256 != null);
        assertTrue(id.matches("[a-f0-9]{32}"));
        assertTrue(sha256.matches("[a-f0-9]{64}"));

        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        Uri media = JpegMtimeCapability.primaryImageUri(uri);
        String name = "pme-mtime-readonly-" + id + ".jpg";
        File primaryRoot = Environment.getExternalStorageDirectory().getCanonicalFile();
        File path = new File(primaryRoot, "testexif/" + name);
        String[] columns = {MediaStore.MediaColumns.DATA, MediaStore.MediaColumns.DISPLAY_NAME,
            MediaStore.MediaColumns.DATE_MODIFIED, MediaStore.MediaColumns.SIZE};
        BackupPlanStore.Plan review;
        try (Cursor row = context.getContentResolver().query(media, columns, null, null, null)) {
            assertNotNull(row);
            assertTrue(row.moveToFirst());
            for (int i = 0; i < columns.length; i++) assertFalse(row.isNull(i));
            assertEquals(path.getPath(), row.getString(0));
            assertEquals(name, row.getString(1));
            review = new BackupPlanStore.Plan(id, uri, name, row.getLong(3), Math.multiplyExact(row.getLong(2), 1000L), sha256);
            assertFalse(row.moveToNext());
        }
        assertEquals(path, JpegMtimeCapability.currentPath(context.getContentResolver(), media, review, primaryRoot));
        StructStat before = Os.lstat(path.getPath());
        JpegMtimeReadOnlyObservation found = JpegMtimeReadOnlyObservation.observe(context, review, path);
        assertEquals(uri, found.sourceUri);
        assertEquals(primaryRoot.getPath(), found.primaryRoot);
        assertEquals(path.getPath(), found.sourcePath);
        assertEquals(sha256, found.sha256);
        assertEquals(before.st_dev, found.device);
        assertEquals(before.st_ino, found.inode);
        assertEquals(before.st_size, found.size);
        assertEquals(before.st_mtim.tv_sec, found.modifiedSeconds);
        assertEquals(before.st_mtim.tv_nsec, found.modifiedNanos);
        assertEquals(before.st_ctim.tv_sec, found.changedSeconds);
        assertEquals(before.st_ctim.tv_nsec, found.changedNanos);

        File differentPath = new File(path.getParentFile(), "other-" + name);
        assertThrows(IOException.class, () -> JpegMtimeReadOnlyObservation.observe(context, review, differentPath));
        try (InputStream bytes = Files.newInputStream(path.toPath())) {
            assertEquals(sha256, OriginalStreamDigest.read(bytes, before.st_size));
        }
        StructStat after = Os.lstat(path.getPath());
        assertEquals(before.st_dev, after.st_dev);
        assertEquals(before.st_ino, after.st_ino);
        assertEquals(before.st_mtim, after.st_mtim);
        assertEquals(before.st_ctim, after.st_ctim);

        String comparisonPhase = args.getString("pmeMtimeKernelComparison");
        if (comparisonPhase != null || "true".equals(args.getString("pmeMtimeKernelDiagnostics"))) {
            logKernelAvailability(context, media, path, before, review, comparisonPhase,
                args.getString("pmeMtimeKernelComparisonKey"));
        }
    }

    /** Samples under the target app's ordinary policy. Only availability and equality are reported. */
    private static void logKernelAvailability(Context context, Uri media, File path, StructStat expected,
            BackupPlanStore.Plan review, String phase, String key) throws Exception {
        JpegMtimeCapability.requireReadAccess(context, media);
        FileDescriptor direct = JpegMtimeCapability.openReadOnly(path);
        try (ParcelFileDescriptor directFd = ParcelFileDescriptor.dup(direct);
            ParcelFileDescriptor originalFd = context.getContentResolver().openFileDescriptor(MediaStore.setRequireOriginal(media), "r")) {
            for (FileDescriptor observed : new FileDescriptor[]{direct, JpegMtimeCapability.requireDescriptor(originalFd)}) {
                int mode = Os.fcntlInt(observed, OsConstants.F_GETFL, 0) & OsConstants.O_ACCMODE;
                StructStat actual = Os.fstat(observed);
                assertEquals(OsConstants.O_RDONLY, mode);
                assertTrue(OsConstants.S_ISREG(actual.st_mode));
                assertEquals(expected.st_dev, actual.st_dev);
                assertEquals(expected.st_ino, actual.st_ino);
            }
            String bootId = readSmallText(Paths.get("/proc/sys/kernel/random/boot_id"), 37);
            bootId = bootId != null && bootId.matches("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}\\n?")
                ? bootId.trim() : null;
            String directMount = legacyMountId(directFd);
            String originalMount = legacyMountId(originalFd);
            Log.i("PmeMtimeKernelProbe", "kernelBootIdAvailable=" + (bootId != null)
                + " directLegacyMountIdAvailable=" + (directMount != null)
                + " originalLegacyMountIdAvailable=" + (originalMount != null)
                + " legacyMountIdsMatch=" + (directMount != null && directMount.equals(originalMount)));
            if (phase != null) {
                JpegMtimeRestartDiagnostics.Sample sample = JpegMtimeRestartDiagnostics.sample(key,
                    review.id + "\n" + review.sourceUri + "\n" + review.sha256, Process.myPid(), bootId, directMount, originalMount);
                compareAcrossProcesses(context, review.id, phase, sample);
            }
        } finally {
            Os.close(direct);
        }
    }

    private static void compareAcrossProcesses(Context context, String fixtureId, String phase,
            JpegMtimeRestartDiagnostics.Sample sample) throws Exception {
        Path receipt = context.getCacheDir().toPath().resolve("pme-mtime-kernel-" + fixtureId + ".receipt");
        switch (phase) {
            case "capture":
                Files.write(receipt, sample.encode().getBytes(StandardCharsets.US_ASCII), StandardOpenOption.WRITE,
                    StandardOpenOption.CREATE_NEW, LinkOption.NOFOLLOW_LINKS);
                return;
            case "compare":
                try {
                    JpegMtimeRestartDiagnostics.Sample previous = JpegMtimeRestartDiagnostics.decode(
                        readSmallText(receipt, JpegMtimeRestartDiagnostics.MAX_RECEIPT_BYTES));
                    Log.i("PmeMtimeKernelProbe", JpegMtimeRestartDiagnostics.compare(previous, sample));
                } finally {
                    Files.deleteIfExists(receipt);
                }
                return;
            default:
                throw new IOException("Unknown diagnostic test phase");
        }
    }

    private static String legacyMountId(ParcelFileDescriptor descriptor) {
        String text = readSmallText(Paths.get("/proc/self/fdinfo", Integer.toString(descriptor.getFd())), 4096);
        if (text == null) return null;
        Matcher matcher = FDINFO_MOUNT.matcher(text);
        if (!matcher.find()) return null;
        String mountId = matcher.group(1);
        return matcher.find() ? null : mountId;
    }

    private static String readSmallText(Path path, int limit) {
        byte[] bytes = new byte[limit + 1];
        try (InputStream input = Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS)) {
            int length = 0;
            while (length < bytes.length) {
                int read = input.read(bytes, length, bytes.length - length);
                if (read < 0) return new String(bytes, 0, length, StandardCharsets.US_ASCII);
                if (read == 0) return null;
                length += read;
            }
        } catch (IOException | SecurityException unavailable) {
            return null;
        }
        return null;
    }
}
