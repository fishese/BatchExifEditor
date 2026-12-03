package cc.fishese.photometadataeditor;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;

/** Host fixture that exercises backup logic without claiming native directory durability. */
final class BackupDirectoryForJvmTest {
    private static final BackupDirectory.Backend BACKEND = new BackupDirectory.Backend() {
        @Override public Object identity(Path path) throws IOException {
            BasicFileAttributes attributes = Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            if (!attributes.isDirectory()) throw new IOException("Directory identity unavailable");
            // Windows JDKs may not expose fileKey. This weaker host-only identity is
            // sufficient for logic tests; Android instrumentation tests real inode changes.
            return attributes.fileKey() != null ? attributes.fileKey()
                : path.toRealPath().toString() + "|" + attributes.creationTime();
        }

        @Override public BackupDirectory.Handle open(Path path) throws IOException {
            Object observed = identity(path);
            return new BackupDirectory.Handle() {
                @Override public Object identity() { return observed; }
                @Override public void sync() {}
                @Override public void close() {}
            };
        }
    };

    static VerifiedBackupStore backups(Path directory) throws IOException {
        return new VerifiedBackupStore(BackupDirectory.withBackendForJvmTest(directory, BACKEND));
    }

    static BackupCheckpointStore checkpoints(Path directory, BackupPreparation preparation) throws IOException {
        return new BackupCheckpointStore(BackupDirectory.withBackendForJvmTest(directory, BACKEND), preparation);
    }

    private BackupDirectoryForJvmTest() {}
}
