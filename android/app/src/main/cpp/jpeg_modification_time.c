#include <errno.h>
#include <fcntl.h>
#include <jni.h>
#include <linux/magic.h>
#include <stdint.h>
#include <sys/stat.h>
#include <sys/vfs.h>

/* Negative errno indicates a preflight rejection. UPDATED + errno indicates a
 * failed futimens call whose effects must be inspected. */
enum { UNCHANGED, UPDATED };

JNIEXPORT jint JNICALL
Java_cc_fishese_photometadataeditor_JpegModificationTime_setVerifiedTime(
        JNIEnv *env, jclass type, jint fd, jlong device, jlong inode,
        jlong size, jlong epoch_millis) {
    (void) env;
    (void) type;

    if (epoch_millis < 0 || epoch_millis / 1000 > INT32_MAX) return -ERANGE;
    struct stat file;
    if (fstat(fd, &file) != 0) return -errno;
    if (!S_ISREG(file.st_mode) || file.st_nlink != 1 || file.st_ino == 0
            || (uint64_t) file.st_dev != (uint64_t) device
            || (uint64_t) file.st_ino != (uint64_t) inode || file.st_size != size) {
        return -ESTALE;
    }

    int flags = fcntl(fd, F_GETFL);
    if (flags < 0) return -errno;
    if ((flags & O_ACCMODE) != O_RDWR) return -EBADF;

    struct statfs filesystem;
    if (fstatfs(fd, &filesystem) != 0) return -errno;
    /* The Android resolver must separately restrict FUSE to primary internal storage. */
    switch ((uint32_t) filesystem.f_type) {
        case EXT4_SUPER_MAGIC:
        case F2FS_SUPER_MAGIC:
        case FUSE_SUPER_MAGIC:
            break;
        default:
            return -EOPNOTSUPP;
    }

    const time_t seconds = (time_t) (epoch_millis / 1000);
    const long nanos = (long) (epoch_millis % 1000) * 1000000L;
    if (file.st_mtim.tv_sec == seconds && file.st_mtim.tv_nsec == nanos) return UNCHANGED;

    const struct timespec times[2] = {{0, UTIME_OMIT}, {seconds, nanos}};
    if (futimens(fd, times) != 0) return UPDATED + errno;
    return UPDATED;
}
