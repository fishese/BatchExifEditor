#define _GNU_SOURCE
#include <errno.h>
#include <jni.h>
#include <stdio.h>
#include <sys/stat.h>
#include <unistd.h>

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
    if (fstat(directory_fd, &directory) != 0) return -errno;
    if (!S_ISDIR(directory.st_mode)) return -ENOTDIR;
    if (directory.st_uid != geteuid() || (directory.st_mode & 0777) != 0700) return -EACCES;

    if (renameat2(directory_fd, source, directory_fd, target, RENAME_NOREPLACE) != 0) return -errno;
    return 0;
}
