package cc.fishese.photometadataeditor;

import android.os.Build;
import android.system.ErrnoException;
import android.system.Os;
import android.system.StructStat;
import android.system.StructTimespec;
import cc.fishese.photometadataeditor.PrivateDraftDurability.BeforeSync;
import cc.fishese.photometadataeditor.PrivateDraftDurability.Fence;
import cc.fishese.photometadataeditor.PrivateDraftDurability.Pin;
import cc.fishese.photometadataeditor.TimestampTransactionJournal.Envelope;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;

/** Durable original bytes for the private timestamp experiment. It grants no source access or recovery authority. */
final class TimestampBackupCheckpoint {
    private enum Access { PUBLISH, VERIFY_DURABLE, INSPECT }
    private static final int MAGIC = 0x504d5442;
    private static final int VERSION = 1;
    private static final BeforeSync NO_PROBE = path -> {};

    private TimestampBackupCheckpoint() {}

    /** The caller owns the supplied original stream and its source authorization. */
    static String publish(EditJournalStore store, EditJournalStore.OperationGuard operation,
                          EditJournalStore.Guard photo, String reviewId, Envelope envelope,
                          InputStream original) throws Exception {
        return publishWithSyncProbeForTest(store, operation, photo, reviewId, envelope, original, NO_PROBE);
    }

    static String publishWithSyncProbeForTest(EditJournalStore store, EditJournalStore.OperationGuard operation,
                                              EditJournalStore.Guard photo, String reviewId, Envelope envelope,
                                              InputStream original, BeforeSync probe) throws Exception {
        requireEnabled();
        if (original == null) throw new IOException("Missing reviewed original stream");
        return check(store, operation, photo, reviewId, envelope, original, null, probe, Access.PUBLISH, null);
    }

    static String publishWithinJournal(EditJournalStore store, EditJournalStore.OperationGuard operation,
                                      EditJournalStore.Guard photo, Envelope envelope, InputStream original,
                                      BeforeSync probe, TimestampTransactionJournal journal,
                                      TimestampTransactionJournal.Guard guard) throws Exception {
        requireEnabled();
        if (original == null || journal == null || envelope == null) throw new IOException("Missing fenced timestamp backup input");
        Fence journalFence = () -> journal.requireBackupFence(guard, store, operation, photo, envelope.id, true);
        journalFence.check();
        return check(store, operation, photo, photo.id, envelope, original, null, probe, Access.PUBLISH, journalFence);
    }

    /** Requires a checkpoint digest obtained independently from the files it verifies. */
    static void verifyDurable(EditJournalStore store, EditJournalStore.OperationGuard operation,
                              EditJournalStore.Guard photo, String reviewId, Envelope envelope,
                              String expectedCheckpointSha256) throws Exception {
        requireEnabled();
        if (expectedCheckpointSha256 == null || !expectedCheckpointSha256.matches("[a-f0-9]{64}"))
            throw new IOException("Missing reviewed timestamp checkpoint fingerprint");
        check(store, operation, photo, reviewId, envelope, null, expectedCheckpointSha256, NO_PROBE,
            Access.VERIFY_DURABLE, null);
    }

    static void inspectWithinJournal(EditJournalStore store, EditJournalStore.OperationGuard operation,
                                    EditJournalStore.Guard photo, Envelope envelope, String expectedCheckpointSha256,
                                    TimestampTransactionJournal journal, TimestampTransactionJournal.Guard guard) throws Exception {
        requireEnabled();
        if (journal == null || envelope == null) throw new IOException("Missing timestamp journal fence");
        Fence journalFence = () -> journal.requireBackupFence(guard, store, operation, photo, envelope.id, false);
        journalFence.check();
        check(store, operation, photo, photo.id, envelope, null, expectedCheckpointSha256, NO_PROBE,
            Access.INSPECT, journalFence);
    }

    static String dataName(String id) { return "backup-" + id + ".data"; }
    static String checkpointName(String id) { return "backup-" + id + ".checkpoint"; }

    private static void requireEnabled() throws IOException {
        if (!BuildConfig.DEBUG || !BuildConfig.WRITE_ACCEPTANCE || !BuildConfig.MTIME_PROTOTYPE
            || Build.VERSION.SDK_INT < 31) throw new IOException("Timestamp backup experiment is unavailable");
    }

    private static String check(EditJournalStore store, EditJournalStore.OperationGuard operation,
                                EditJournalStore.Guard photo, String reviewId, Envelope envelope,
                                InputStream original, String expectedCheckpointSha256, BeforeSync probe,
                                Access access, Fence journalFence) throws Exception {
        if (store == null || envelope == null || reviewId == null || !reviewId.matches("[a-f0-9]{32}") || probe == null)
            throw new IOException("Missing timestamp backup review evidence");
        if (Thread.currentThread().isInterrupted()) throw new InterruptedException("Timestamp backup interrupted");
        Path root = store.requireDraftRoot(operation, photo, reviewId);
        Path files = root.getParent();
        if (files == null || files.getParent() == null) throw new IOException("Timestamp backup ancestry is unavailable");
        boolean publishing = access == Access.PUBLISH;
        boolean inspectOnly = access == Access.INSPECT;
        boolean standalonePublication = publishing && journalFence == null;
        if (standalonePublication) store.requireNoTimestampEvidence(operation);
        if (journalFence != null) journalFence.check();
        Path namespace = standalonePublication ? store.prepareTimestampDirectory(operation) : store.requireTimestampDirectory(operation);
        Path backupPath = namespace.resolve(dataName(envelope.id));
        Path checkpointPath = namespace.resolve(checkpointName(envelope.id));

        try (Pin data = Pin.directory(files.getParent()); Pin filesPin = Pin.directory(files);
             Pin rootPin = Pin.directory(root); Pin timestampPin = Pin.directory(namespace)) {
            Fence held = () -> {
                if (Thread.currentThread().isInterrupted()) throw new InterruptedException("Timestamp backup interrupted");
                if (journalFence != null) journalFence.check();
                if (!root.equals(store.requireDraftRoot(operation, photo, reviewId)))
                    throw new IOException("Timestamp backup draft root changed");
                data.check();
                filesPin.check();
                rootPin.check();
                timestampPin.check();
            };
            held.check();
            if (publishing) writeBackup(backupPath, original, envelope.original.size, held);
            try (Pin backup = inspectOnly ? Pin.readOnlyRecord(backupPath) : Pin.record(backupPath)) {
                if (backup.identity.st_dev == envelope.original.device && backup.identity.st_ino == envelope.original.inode)
                    throw new IOException("Timestamp backup aliases the reviewed original");
                requireStableTimes(backup);
                byte[] expectedRecord = encode(reviewId, envelope, backup);
                String checkpointSha256 = hex(digest(expectedRecord));
                if (!publishing && !checkpointSha256.equals(expectedCheckpointSha256))
                    throw new IOException("Timestamp backup identity or review differs from the saved checkpoint fingerprint");

                if (publishing) {
                    backup.sync(held, probe);
                    backup.requireImage(envelope.original.size, envelope.backupSha256, held);
                    timestampPin.sync(held, probe);
                    writeCheckpoint(checkpointPath, expectedRecord, held);
                }
                try (Pin checkpoint = inspectOnly ? Pin.readOnlyRecord(checkpointPath) : Pin.record(checkpointPath)) {
                    checkpoint.requireRecord(expectedRecord, held);
                    if (!publishing) {
                        if (!inspectOnly) backup.sync(held, probe);
                        backup.requireImage(envelope.original.size, envelope.backupSha256, held);
                    }
                    if (!inspectOnly) {
                        checkpoint.sync(held, probe);
                        timestampPin.sync(held, probe);
                        rootPin.sync(held, probe);
                        filesPin.sync(held, probe);
                        data.sync(held, probe);
                    }
                    checkpoint.requireRecord(expectedRecord, held);
                    requireStableTimes(backup);
                    held.check();
                    return checkpointSha256;
                }
            }
        } catch (ErrnoException | LinkageError failed) {
            throw new IOException("Cannot establish private timestamp backup durability", failed);
        }
    }

    private static void writeBackup(Path path, InputStream original, long size, Fence held) throws Exception {
        held.check();
        try (FileChannel out = FileChannel.open(path, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)) {
            byte[] buffer = new byte[64 * 1024];
            long remaining = size;
            int count;
            while ((count = original.read(buffer)) != -1) {
                held.check();
                if (count == 0 || count > remaining) throw new IOException("Timestamp backup input length differs");
                write(out, ByteBuffer.wrap(buffer, 0, count), held);
                remaining -= count;
            }
            if (remaining != 0) throw new IOException("Timestamp backup input length differs");
            held.check();
        }
    }

    private static void writeCheckpoint(Path path, byte[] bytes, Fence held) throws Exception {
        held.check();
        try (FileChannel out = FileChannel.open(path, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)) {
            write(out, ByteBuffer.wrap(bytes), held);
        }
    }

    private static void write(FileChannel out, ByteBuffer bytes, Fence held) throws Exception {
        while (bytes.hasRemaining()) {
            held.check();
            if (out.write(bytes) <= 0) throw new IOException("Cannot write timestamp backup evidence");
        }
    }

    private static byte[] encode(String reviewId, Envelope envelope, Pin backup) throws Exception {
        ByteArrayOutputStream record = new ByteArrayOutputStream();
        try (DataOutputStream output = new DataOutputStream(record)) {
            output.writeInt(MAGIC);
            output.writeInt(VERSION);
            output.writeUTF(reviewId);
            output.writeUTF(envelope.id);
            output.write(digest(TimestampTransactionJournal.encodeEnvelope(envelope)));
            output.writeLong(backup.identity.st_dev);
            output.writeLong(backup.identity.st_ino);
            writeTime(output, backup.identity.st_mtim);
            writeTime(output, backup.identity.st_ctim);
        }
        return record.toByteArray();
    }

    private static void writeTime(DataOutputStream output, StructTimespec stamp) throws IOException {
        output.writeLong(stamp.tv_sec);
        output.writeLong(stamp.tv_nsec);
    }

    private static void requireStableTimes(Pin backup) throws Exception {
        backup.check();
        StructStat initial = backup.identity;
        StructStat opened = Os.fstat(backup.descriptor);
        StructStat named = Os.lstat(backup.path.toString());
        if (initial.st_mtim == null || initial.st_ctim == null
            || !initial.st_mtim.equals(opened.st_mtim) || !initial.st_ctim.equals(opened.st_ctim)
            || !initial.st_mtim.equals(named.st_mtim) || !initial.st_ctim.equals(named.st_ctim)) {
            throw new IOException("Timestamp backup changed or exact private file times are unavailable");
        }
        backup.check();
    }

    private static byte[] digest(byte[] bytes) throws Exception {
        return MessageDigest.getInstance("SHA-256").digest(bytes);
    }

    private static String hex(byte[] bytes) {
        StringBuilder result = new StringBuilder(bytes.length * 2);
        for (byte value : bytes) result.append(Character.forDigit((value & 0xff) >>> 4, 16)).append(Character.forDigit(value & 0xf, 16));
        return result.toString();
    }
}
