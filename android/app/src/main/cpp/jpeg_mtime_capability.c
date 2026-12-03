#include <errno.h>
#include <jni.h>
#include <linux/magic.h>
#include <stdint.h>
#include <sys/vfs.h>
#include <sys/statvfs.h>

/* Read-only eligibility, not a futimens test or a promise that futimens will work. */
JNIEXPORT jint JNICALL
Java_cc_fishese_photometadataeditor_JpegMtimeCapability_inspectFilesystem(
        JNIEnv *env, jclass type, jint fd) {
    (void) env;
    (void) type;
    struct statfs filesystem;
    struct statvfs mount;
    if (fstatfs(fd, &filesystem) != 0) return -errno;
    if (fstatvfs(fd, &mount) != 0) return -errno;
    if (mount.f_flag & ST_RDONLY) return -EROFS;
    switch ((uint32_t) filesystem.f_type) {
        case EXT4_SUPER_MAGIC:
        case F2FS_SUPER_MAGIC:
        case FUSE_SUPER_MAGIC:
            return 0;
        default:
            return -EOPNOTSUPP;
    }
}
