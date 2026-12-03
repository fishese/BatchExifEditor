#define _GNU_SOURCE
#include <errno.h>
#include <fcntl.h>
#include <jni.h>
#include <stdio.h>
#include <sys/stat.h>
#include <unistd.h>

static int check_fixture_directory(int fd, struct stat *directory) {
    if (fstat(fd, directory) != 0) return -errno;
    if (!S_ISDIR(directory->st_mode)) return -ENOTDIR;
    if (directory->st_uid != geteuid() || (directory->st_mode & 0777) != 0700) return -EACCES;
    return 0;
}

// This test probes only exact target-name exclusion. The kernel does not
// compare the inode or digest of the source, or other folded names.
JNIEXPORT jint JNICALL
Java_cc_fishese_photometadataeditor_PairRenameSyscallInstrumentedTest_renameFixtureNoReplace(
        JNIEnv *env, jclass type, jint directory_fd, jint fixture) {
    (void) env;
    (void) type;

    const char *source;
    const char *target;
    switch (fixture) {
        case 0:
            source = "Fixture.JPG";
            target = "Renamed.JPG";
            break;
        case 1:
            source = "Fixture.ORF";
            target = "Renamed.ORF";
            break;
        default:
            return -EINVAL;
    }

    struct stat directory;
    int checked = check_fixture_directory(directory_fd, &directory);
    if (checked != 0) return checked;

    if (renameat2(directory_fd, source, directory_fd, target, RENAME_NOREPLACE) != 0) return -errno;
    return 0;
}

// Try each descriptor-anchored form independently. Neither route removes a name.
JNIEXPORT jint JNICALL
Java_cc_fishese_photometadataeditor_PairRenameSyscallInstrumentedTest_linkHeldJpegFixture(
        JNIEnv *env, jclass type, jint directory_fd, jint source_fd, jboolean proc_fd_route) {
    (void) env;
    (void) type;

    struct stat directory;
    int checked = check_fixture_directory(directory_fd, &directory);
    if (checked != 0) return checked;
    struct stat source;
    if (fstat(source_fd, &source) != 0) return -errno;
    if (!S_ISREG(source.st_mode) || source.st_uid != geteuid() || source.st_nlink != 1) return -ESTALE;
    if (source.st_dev != directory.st_dev) return -EXDEV;

    if (proc_fd_route) {
        char path[64];
        int length = snprintf(path, sizeof(path), "/proc/self/fd/%d", source_fd);
        if (length < 0 || (size_t) length >= sizeof(path)) return -EINVAL;
        if (linkat(AT_FDCWD, path, directory_fd, "Renamed.JPG", AT_SYMLINK_FOLLOW) != 0) return -errno;
    } else {
        if (linkat(source_fd, "", directory_fd, "Renamed.JPG", AT_EMPTY_PATH) != 0) return -errno;
    }
    return 0;
}
