package cc.fishese.photometadataeditor;

import android.os.Build;
import android.os.ParcelFileDescriptor;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructStat;
import androidx.annotation.RequiresApi;
import java.io.FileDescriptor;
import java.io.IOException;
import java.io.InputStream;

/** Descriptor-only timestamp prototype. Application write and recovery paths do not call it. */
final class JpegModificationTime {
    enum Result { UNCHANGED, UPDATED }

    /** The operation may have changed the timestamp. Inspect the file before retrying. */
    static final class Unverified extends IOException {
        Unverified(String message) { super(message); }
        Unverified(String message, Throwable cause) { super(message, cause); }
    }

    private static final long MAX_EPOCH_MILLIS = (long) Integer.MAX_VALUE * 1000 + 999;
    private static final int UNCHANGED = 0;
    private static final int UPDATED = 1;

    private JpegModificationTime() {}

    private static class NativeLibrary {
        static {
            System.loadLibrary("pme_mtime");
        }

        static void load() {}
    }

    /**
     * Call only inside a confirmed, journaled write, with the verified JPEG and expected file
     * identity from the supported primary-storage provider. The caller owns the supplied handle.
     */
    static Result apply(ParcelFileDescriptor descriptor, DocumentPhotoSource.FileIdentity identity,
                        long size, String sha256, CaptureTimePlan confirmedTime) throws Exception {
        if (descriptor == null || identity == null || identity.inode == 0 || size < 2
                || sha256 == null || !sha256.matches("[a-f0-9]{64}") || confirmedTime == null) {
            throw new IllegalArgumentException("Verified JPEG identity and confirmed capture time required");
        }
        long timestamp = confirmedTime.epochMillis;
        if (timestamp < 0 || timestamp > MAX_EPOCH_MILLIS) {
            throw new IllegalArgumentException("Modification time is outside the supported filesystem range");
        }
        if (!BuildConfig.MTIME_PROTOTYPE || Build.VERSION.SDK_INT < 29) {
            throw new IOException("Descriptor modification times are unavailable");
        }
        return applyVerified(descriptor, identity, size, sha256, timestamp, true);
    }

    /**
     * Opt-in post-EXIF modification-time update for confirmed internal-release writes.
     * Verifies descriptor identity, regular single-link status, and full JPEG byte hash
     * before and after futimens, allowing 1-second filesystem timestamp granularity.
     */
    static Result applyConfirmedWrite(ParcelFileDescriptor descriptor, DocumentPhotoSource.FileIdentity identity,
                                      long size, String sha256, long epochMillis) throws Exception {
        if (descriptor == null || identity == null || identity.inode == 0 || size < 2
                || sha256 == null || !sha256.matches("[a-f0-9]{64}")) {
            throw new IllegalArgumentException("Verified JPEG identity required");
        }
        if (epochMillis < 0 || epochMillis > MAX_EPOCH_MILLIS) {
            throw new IllegalArgumentException("Modification time is outside the supported filesystem range");
        }
        if (!BuildConfig.WRITE_ACCEPTANCE || Build.VERSION.SDK_INT < 29) {
            throw new IOException("Descriptor modification times are unavailable");
        }
        return applyVerified(descriptor, identity, size, sha256, epochMillis, false);
    }

    @RequiresApi(29)
    private static Result applyVerified(ParcelFileDescriptor descriptor, DocumentPhotoSource.FileIdentity identity,
                                        long size, String sha256, long timestamp, boolean strictNanos) throws Exception {
        boolean attempted = false;
        try (ParcelFileDescriptor owned = descriptor.dup()) {
            FileDescriptor fd = owned.getFileDescriptor();
            StructStat before = checkFile(fd, identity, size);
            checkBytes(fd, size, sha256);
            StructStat checked = checkFile(fd, identity, size);
            if (!before.st_mtim.equals(checked.st_mtim) || !before.st_ctim.equals(checked.st_ctim)) {
                throw new IOException("JPEG changed during modification-time verification");
            }
            if (Thread.currentThread().isInterrupted()) throw new InterruptedException();

            final int result;
            try {
                // Loading is deferred until a prototype call has passed its read-only checks.
                NativeLibrary.load();
                result = setVerifiedTime(owned.getFd(), identity.device, identity.inode, size, timestamp);
            } catch (LinkageError unavailable) {
                throw new IOException("Native descriptor modification times are unavailable", unavailable);
            }
            if (result < 0) {
                throw new IOException("File cannot safely receive a modification time", new ErrnoException("timestamp preflight", -result));
            }

            attempted = result != UNCHANGED;
            if (result > UPDATED) {
                throw new Unverified("Filesystem modification-time syscall failed",
                    new ErrnoException("futimens", result - UPDATED));
            }
            if (attempted) {
                Os.fsync(fd);
                checkBytes(fd, size, sha256);
            }
            StructStat readback = checkFile(fd, identity, size);
            boolean secMatch = readback.st_mtim.tv_sec == timestamp / 1000;
            boolean nsecMatch = !strictNanos || readback.st_mtim.tv_nsec == timestamp % 1000 * 1_000_000;
            if (!secMatch || !nsecMatch) {
                throw new IOException("Filesystem modification-time readback differs");
            }
            return attempted ? Result.UPDATED : Result.UNCHANGED;
        } catch (Unverified failure) {
            throw failure;
        } catch (Exception failure) {
            if (attempted) throw new Unverified("Modification time or JPEG contents could not be verified", failure);
            throw failure;
        }
    }

    private static StructStat checkFile(FileDescriptor fd, DocumentPhotoSource.FileIdentity identity, long size)
            throws ErrnoException, IOException {
        StructStat stat = Os.fstat(fd);
        if (!OsConstants.S_ISREG(stat.st_mode) || stat.st_nlink != 1 || stat.st_dev != identity.device
                || stat.st_ino != identity.inode || stat.st_size != size) {
            throw new IOException("JPEG descriptor identity or size changed");
        }
        return stat;
    }

    private static void checkBytes(FileDescriptor fd, long size, String sha256) throws Exception {
        // Positional reads leave the provider session's file offset alone, even on duplicated FDs.
        try (InputStream input = new InputStream() {
            private final byte[] singleByte = new byte[1];
            private long position;

            @Override public int read() throws IOException {
                return read(singleByte, 0, 1) < 0 ? -1 : singleByte[0] & 0xff;
            }

            @Override public int read(byte[] bytes, int offset, int length) throws IOException {
                if (length == 0) return 0;
                try {
                    int count = Os.pread(fd, bytes, offset, length, position);
                    position += count;
                    return count == 0 ? -1 : count;
                } catch (ErrnoException failure) {
                    throw new IOException("JPEG descriptor could not be read", failure);
                }
            }
        }) {
            if (!sha256.equals(OriginalStreamDigest.read(input, size))) {
                throw new IOException("JPEG bytes changed");
            }
        }
    }

    private static native int setVerifiedTime(int fd, long device, long inode, long size, long epochMillis);
}
