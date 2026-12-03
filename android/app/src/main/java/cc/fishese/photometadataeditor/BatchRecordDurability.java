package cc.fishese.photometadataeditor;

import android.system.ErrnoException;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.UUID;

/** Publishes or revalidates one batch record while the caller holds the shared operation lock. */
final class BatchRecordDurability {
    static final class Unverified extends IOException {
        Unverified(Throwable cause) { super("Batch record durability could not be established", cause); }
    }

    private BatchRecordDurability() {}

    static void update(Path target, byte[] previous, byte[] next, boolean retainPartial, DraftPreparationCheck held,
                       PrivateDraftDurability.BeforeSync beforeSync) throws Exception {
        Path supplied = target.toAbsolutePath().getParent();
        Path draft = supplied.getParent();
        Path files = draft == null ? null : draft.getParent();
        Path data = files == null ? null : files.getParent();
        if (data == null || data.getParent() == null || !supplied.equals(supplied.normalize()))
            throw new IOException("Invalid batch record ancestry");
        try {
            held.check();
            Path canonical = data.toRealPath();
            try (PrivateDraftDurability.Pin dataPin = PrivateDraftDurability.Pin.directory(canonical);
                 PrivateDraftDurability.Pin filesPin = PrivateDraftDurability.Pin.directory(canonical.resolve(files.getFileName()));
                 PrivateDraftDurability.Pin draftPin = PrivateDraftDurability.Pin.directory(filesPin.path.resolve(draft.getFileName()));
                 PrivateDraftDurability.Pin storePin = PrivateDraftDurability.Pin.directory(draftPin.path.resolve(supplied.getFileName()))) {
                Path record = storePin.path.resolve(target.getFileName());
                PrivateDraftDurability.Pin[] directories = {storePin, draftPin, filesPin, dataPin};
                PrivateDraftDurability.Fence storage = () -> {
                    if (Thread.currentThread().isInterrupted()) throw new InterruptedException("Batch record sync interrupted");
                    dataPin.requireAlias(data);
                    filesPin.requireAlias(files);
                    draftPin.requireAlias(draft);
                    storePin.requireAlias(supplied);
                };
                PrivateDraftDurability.Fence operation = () -> { held.check(); storage.check(); };
                operation.check();
                try (PrivateDraftDurability.Pin existing = previous == null ? null : PrivateDraftDurability.Pin.record(record)) {
                    if (existing != null) {
                        PrivateDraftDurability.Fence attached = () -> { operation.check(); existing.check(); };
                        existing.requireRecord(previous, attached);
                        existing.sync(attached, beforeSync);
                        syncDirectories(directories, attached, beforeSync);
                        existing.requireRecord(previous, attached);
                    }
                    if (next != null) publish(record, existing, previous, next, retainPartial, directories, storage, operation, beforeSync);
                }
            }
        } catch (LegacyTimestampQuarantine.Blocked stopped) {
            throw stopped;
        } catch (IOException | ErrnoException | LinkageError unavailable) {
            throw new Unverified(unavailable);
        }
    }

    private static void syncDirectories(PrivateDraftDurability.Pin[] directories, PrivateDraftDurability.Fence held,
                                        PrivateDraftDurability.BeforeSync beforeSync) throws Exception {
        // The final app-data directory is provisioned by Android.
        for (PrivateDraftDurability.Pin directory : directories) directory.sync(held, beforeSync);
    }

    private static void requireAbsent(Path target) throws IOException {
        try { Files.readAttributes(target, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS); }
        catch (NoSuchFileException absent) { return; }
        throw new IOException("Unexpected batch record at publication");
    }

    private static void publish(Path record, PrivateDraftDurability.Pin previousPin, byte[] previous, byte[] next,
                                boolean retainPartial, PrivateDraftDurability.Pin[] directories, PrivateDraftDurability.Fence storage,
                                PrivateDraftDurability.Fence held, PrivateDraftDurability.BeforeSync beforeSync) throws Exception {
        Path partial = record.resolveSibling(record.getFileName() + "." + UUID.randomUUID().toString().replace("-", "") + ".partial");
        boolean created = false, moved = false;
        try {
            held.check();
            if (previousPin == null) requireAbsent(record);
            try (FileChannel out = FileChannel.open(partial, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)) {
                created = true;
                ByteBuffer buffer = ByteBuffer.wrap(next);
                while (buffer.hasRemaining()) {
                    if (Thread.currentThread().isInterrupted()) throw new InterruptedException("Batch record publication interrupted");
                    out.write(buffer);
                }
                out.force(true);
            }
            held.check();
            if (previousPin == null) {
                requireAbsent(record);
                Files.move(partial, record, StandardCopyOption.ATOMIC_MOVE);
            } else {
                previousPin.requireRecord(previous, held);
                Files.move(partial, record, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            }
            moved = true;
            held.check();
            try (PrivateDraftDurability.Pin published = PrivateDraftDurability.Pin.record(record)) {
                PrivateDraftDurability.Fence attached = () -> { held.check(); published.check(); };
                published.requireRecord(next, attached);
                published.sync(attached, beforeSync);
                syncDirectories(directories, attached, beforeSync);
                published.requireRecord(next, attached);
            }
        } catch (Exception | Error failure) {
            // A successfully renamed record is retained even if a later sync or readback fails.
            if (created && !moved && !retainPartial) {
                try {
                    storage.check();
                    Files.deleteIfExists(partial);
                } catch (Exception cleanup) { failure.addSuppressed(cleanup); }
            }
            throw failure;
        }
    }
}
