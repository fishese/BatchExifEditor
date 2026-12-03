package cc.fishese.photometadataeditor;

import android.os.Build;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructStat;
import java.io.FileDescriptor;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * Binds backup publication to one app-private directory for cooperating callers.
 * Only entries within the held directory are synced. Provisioning ancestor
 * directories and establishing transaction or power-loss durability are separate.
 */
final class BackupDirectory {
    interface Backend {
        Object identity(Path path) throws IOException;
        Handle open(Path path) throws IOException;
    }

    interface Handle extends AutoCloseable {
        Object identity() throws IOException;
        void sync() throws IOException;
        @Override void close() throws IOException;
    }

    // A probe can fail or change the directory before fsync, but cannot replace fsync.
    interface BeforeSync {
        void run() throws IOException;
    }

    private static final Backend ANDROID = new AndroidBackend();
    private final Path path;
    private final Object identity;
    private final Backend backend;
    private final BeforeSync beforeSync;

    static BackupDirectory android(Path path) throws IOException {
        return new BackupDirectory(path, ANDROID, () -> {}, true);
    }

    static BackupDirectory withSyncProbeForTest(Path path, BeforeSync probe) throws IOException {
        return new BackupDirectory(path, ANDROID, probe, true);
    }

    static BackupDirectory withBackendForJvmTest(Path path, Backend backend) throws IOException {
        // SDK_INT is zero in the host stub and nonzero on every supported Android device.
        if (Build.VERSION.SDK_INT != 0) throw new IllegalStateException("Host test backend is unavailable on Android");
        return new BackupDirectory(path, backend, () -> {}, true);
    }

    static BackupDirectory existingAndroid(Path path, BeforeSync beforeSync) throws IOException {
        return new BackupDirectory(path, ANDROID, beforeSync, false);
    }

    private BackupDirectory(Path supplied, Backend backend, BeforeSync beforeSync, boolean create) throws IOException {
        this.backend = backend;
        this.beforeSync = beforeSync;
        // Resolve platform or caller aliases in parents only after checking the supplied final entry.
        Path absolute = supplied.toAbsolutePath();
        if (create) Files.createDirectories(absolute);
        identity = backend.identity(absolute);
        path = absolute.toRealPath();
        requireAttached();
        requireIdentity(backend.identity(absolute));
    }

    Path resolve(String name) {
        return path.resolve(name);
    }

    void requireAttached() throws IOException {
        requireIdentity(backend.identity(path));
        if (!path.equals(path.toRealPath())) throw new IOException("Backup directory path changed");
    }

    private void requireIdentity(Object actual) throws IOException {
        if (identity == null || !identity.equals(actual)) throw new IOException("Backup directory identity changed or unavailable");
    }

    private static void checkInterrupted() throws InterruptedException {
        if (Thread.currentThread().isInterrupted()) throw new InterruptedException("Backup publication interrupted");
    }

    Pin pin() throws IOException, InterruptedException {
        checkInterrupted();
        requireAttached();
        Pin pin = new Pin(backend.open(path));
        try {
            pin.check();
            return pin;
        } catch (IOException | InterruptedException | RuntimeException | Error failure) {
            try {
                pin.close();
            } catch (IOException closeFailure) {
                failure.addSuppressed(closeFailure);
            }
            throw failure;
        }
    }

    final class Pin implements AutoCloseable {
        private final Handle handle;

        private Pin(Handle handle) {
            this.handle = handle;
        }

        void check() throws IOException, InterruptedException {
            checkInterrupted();
            requireIdentity(handle.identity());
            requireAttached();
        }

        void sync() throws IOException, InterruptedException {
            check();
            beforeSync.run();
            check();
            handle.sync();
            check();
        }

        @Override public void close() throws IOException {
            handle.close();
        }
    }

    private static final class AndroidBackend implements Backend {
        @Override public Object identity(Path path) throws IOException {
            try {
                return directoryIdentity(Os.lstat(path.toString()));
            } catch (ErrnoException | LinkageError failure) {
                throw new IOException("Cannot identify backup directory", failure);
            }
        }

        @Override public Handle open(Path path) throws IOException {
            try {
                FileDescriptor descriptor = Os.open(path.toString(), OsConstants.O_RDONLY
                        | OsConstants.O_NONBLOCK | OsConstants.O_NOFOLLOW | OsConstants.O_CLOEXEC, 0);
                return new AndroidHandle(descriptor);
            } catch (ErrnoException | LinkageError failure) {
                throw new IOException("Cannot open backup directory", failure);
            }
        }
    }

    private static final class AndroidHandle implements Handle {
        private final FileDescriptor descriptor;

        AndroidHandle(FileDescriptor descriptor) {
            this.descriptor = descriptor;
        }

        @Override public Object identity() throws IOException {
            try {
                return directoryIdentity(Os.fstat(descriptor));
            } catch (ErrnoException | LinkageError failure) {
                throw new IOException("Cannot identify held backup directory", failure);
            }
        }

        @Override public void sync() throws IOException {
            try {
                Os.fsync(descriptor);
            } catch (ErrnoException | LinkageError failure) {
                throw new IOException("Cannot sync backup directory", failure);
            }
        }

        @Override public void close() throws IOException {
            try {
                Os.close(descriptor);
            } catch (ErrnoException | LinkageError failure) {
                throw new IOException("Cannot close backup directory", failure);
            }
        }
    }

    private static String directoryIdentity(StructStat stat) throws IOException {
        if (!OsConstants.S_ISDIR(stat.st_mode) || stat.st_dev == 0 || stat.st_ino == 0) {
            throw new IOException("Invalid or unavailable backup directory identity");
        }
        return stat.st_dev + ":" + stat.st_ino;
    }
}
