package cc.fishese.photometadataeditor;

import android.graphics.Bitmap;
import android.os.Build;
import android.os.ParcelFileDescriptor;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructStat;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import static org.junit.Assert.*;
import static org.junit.Assume.assumeTrue;

@RunWith(AndroidJUnit4.class)
public class JpegMtimeCapabilityInstrumentedTest {
    private static final long ORIGINAL_MILLIS = 1_700_000_000_123L;
    private static final String PRIMARY_JPEG = "content://media/external_primary/images/media/42";

    @Before public void requirePrototype() {
        assumeTrue(BuildConfig.MTIME_PROTOTYPE && Build.VERSION.SDK_INT >= 30);
    }

    @Test public void acceptsMatchingOriginalAndWritableDescriptorsWithoutMutating() throws Exception {
        try (Photo photo = new Photo();
                ParcelFileDescriptor direct = photo.readOnly();
                ParcelFileDescriptor original = photo.readOnly();
                ParcelFileDescriptor update = photo.readWrite()) {
            StructStat reviewed = Os.fstat(original.getFileDescriptor());
            Os.lseek(update.getFileDescriptor(), 3, OsConstants.SEEK_SET);
            JpegMtimeCapability.checkDescriptors(photo.plan, reviewed, direct.getFileDescriptor(),
                original.getFileDescriptor(), update.getFileDescriptor());
            assertEquals(3, Os.lseek(update.getFileDescriptor(), 0, OsConstants.SEEK_CUR));
            StructStat afterwards = Os.fstat(update.getFileDescriptor());
            assertEquals(reviewed.st_mtim, afterwards.st_mtim);
            assertEquals(reviewed.st_ctim, afterwards.st_ctim);
            assertArrayEquals(photo.bytes, Files.readAllBytes(photo.path));
        }
    }

    @Test public void rejectsDifferentDeviceWithSameInodeAndBytes() throws Exception {
        try (Photo photo = new Photo(); ParcelFileDescriptor original = photo.readOnly()) {
            StructStat real = Os.fstat(original.getFileDescriptor());
            StructStat otherDevice = new StructStat(real.st_dev + 1, real.st_ino, real.st_mode, real.st_nlink,
                real.st_uid, real.st_gid, real.st_rdev, real.st_size, real.st_atim, real.st_mtim, real.st_ctim,
                real.st_blksize, real.st_blocks);
            assertThrows(IOException.class, () -> photo.check(otherDevice));
            assertArrayEquals(photo.bytes, Files.readAllBytes(photo.path));
        }
    }

    @Test public void rejectsAByteIdenticalReplacementAtTheSamePath() throws Exception {
        try (Photo photo = new Photo(); ParcelFileDescriptor held = photo.readOnly()) {
            StructStat reviewed = Os.fstat(held.getFileDescriptor());
            Files.move(photo.path, photo.moved);
            Files.write(photo.path, photo.bytes);
            Files.setLastModifiedTime(photo.path, FileTime.fromMillis(ORIGINAL_MILLIS));

            try (ParcelFileDescriptor reopenedOriginal = photo.readOnly();
                    ParcelFileDescriptor reopenedUpdate = photo.readWrite()) {
                StructStat replacement = Os.fstat(reopenedOriginal.getFileDescriptor());
                assertNotEquals(reviewed.st_ino, replacement.st_ino);
                assertEquals(reviewed.st_mtim, replacement.st_mtim);
                assertThrows(IOException.class, () -> JpegMtimeCapability.checkDescriptors(photo.plan, reviewed,
                    held.getFileDescriptor(), reopenedOriginal.getFileDescriptor(), reopenedUpdate.getFileDescriptor()));
            }
            assertArrayEquals(photo.bytes, Files.readAllBytes(photo.path));
            assertArrayEquals(photo.bytes, Files.readAllBytes(photo.moved));
        }
    }

    @Test public void rejectsSameSizeChangedBytesEvenWhenDescriptorStatsMatchTheInputs() throws Exception {
        try (Photo photo = new Photo()) {
            byte[] changed = photo.bytes.clone();
            changed[changed.length - 3] ^= 1;
            Files.write(photo.path, changed);
            Files.setLastModifiedTime(photo.path, FileTime.fromMillis(ORIGINAL_MILLIS));
            try (ParcelFileDescriptor original = photo.readOnly()) {
                StructStat current = Os.fstat(original.getFileDescriptor());
                assertEquals(photo.plan.size, current.st_size);
                assertThrows(IOException.class, () -> photo.check(current));
            }
            assertArrayEquals(changed, Files.readAllBytes(photo.path));
        }
    }

    @Test public void rejectsChangedTimestampAndDowngradedWritableDescriptor() throws Exception {
        try (Photo photo = new Photo(); ParcelFileDescriptor original = photo.readOnly()) {
            StructStat reviewed = Os.fstat(original.getFileDescriptor());
            assertThrows(IOException.class, () -> JpegMtimeCapability.checkDescriptors(photo.plan, reviewed,
                original.getFileDescriptor(), original.getFileDescriptor(), original.getFileDescriptor()));
            Files.setLastModifiedTime(photo.path, FileTime.fromMillis(ORIGINAL_MILLIS + 250));
            assertThrows(IOException.class, () -> photo.check(reviewed));
            assertEquals(ORIGINAL_MILLIS + 250, Files.getLastModifiedTime(photo.path).toMillis());
            assertArrayEquals(photo.bytes, Files.readAllBytes(photo.path));
        }
    }

    @Test public void supportsOnlyCanonicalPrimaryMediaStoreImageItems() throws Exception {
        assertEquals(PRIMARY_JPEG, JpegMtimeCapability.primaryImageUri(PRIMARY_JPEG).toString());
        for (String unsupported : new String[]{
            "content://other/external_primary/images/media/42",
            "content://com.android.externalstorage.documents/document/primary%3AFolder%2Ffixture.jpg",
            "content://media/external/images/media/42",
            "content://media/1234-5678/images/media/42",
            "content://media/external_primary/video/media/42",
            "content://media/external_primary/images/media",
            "content://media/external_primary/images/media/42?requireOriginal=1",
            "content://media/external_primary/images/media/9223372036854775808"
        }) {
            assertThrows(IOException.class, () -> JpegMtimeCapability.primaryImageUri(unsupported));
        }
    }

    private static final class Photo implements AutoCloseable {
        final Path root, path, moved;
        final byte[] bytes;
        final BackupPlanStore.Plan plan;

        Photo() throws Exception {
            root = Files.createTempDirectory(InstrumentationRegistry.getInstrumentation().getTargetContext()
                .getCacheDir().toPath(), "pme-mtime-capability-");
            path = root.resolve("test.jpg");
            moved = root.resolve("old.jpg");
            Bitmap bitmap = Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888);
            try {
                ByteArrayOutputStream content = new ByteArrayOutputStream();
                assertTrue(bitmap.compress(Bitmap.CompressFormat.JPEG, 90, content));
                bytes = content.toByteArray();
            } finally {
                bitmap.recycle();
            }
            Files.write(path, bytes);
            Files.setLastModifiedTime(path, FileTime.fromMillis(ORIGINAL_MILLIS));
            plan = new BackupPlanStore.Plan("4".repeat(32), PRIMARY_JPEG, "test.jpg", bytes.length,
                ORIGINAL_MILLIS / 1000 * 1000, OriginalStreamDigest.read(new ByteArrayInputStream(bytes), bytes.length));
        }

        ParcelFileDescriptor readOnly() throws IOException {
            return ParcelFileDescriptor.open(path.toFile(), ParcelFileDescriptor.MODE_READ_ONLY);
        }

        ParcelFileDescriptor readWrite() throws IOException {
            return ParcelFileDescriptor.open(path.toFile(), ParcelFileDescriptor.MODE_READ_WRITE);
        }

        void check(StructStat reviewed) throws Exception {
            try (ParcelFileDescriptor direct = readOnly();
                    ParcelFileDescriptor original = readOnly();
                    ParcelFileDescriptor update = readWrite()) {
                JpegMtimeCapability.checkDescriptors(plan, reviewed, direct.getFileDescriptor(),
                    original.getFileDescriptor(), update.getFileDescriptor());
            }
        }

        @Override public void close() throws IOException {
            Files.deleteIfExists(path);
            Files.deleteIfExists(moved);
            Files.deleteIfExists(root);
        }
    }
}
