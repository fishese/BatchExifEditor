package cc.fishese.photometadataeditor;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Arrays;

/** Private preparation checkpoints. No checkpoint authorizes a write or restore. */
final class BackupCheckpointStore {
    enum Inspection { NO_CHECKPOINT, MATCHING_CHECKPOINT, NEEDS_REVIEW }
    private static final byte[] MAGIC = "pme-backup-checkpoint-v1\n".getBytes(StandardCharsets.US_ASCII);
    private final BackupDirectory directory;
    private final BackupPreparation preparation;

    BackupCheckpointStore(Path directory, BackupPreparation preparation) throws IOException {
        this(BackupDirectory.android(directory), preparation);
    }

    BackupCheckpointStore(BackupDirectory directory, BackupPreparation preparation) {
        if (preparation == null) throw new IllegalArgumentException("Missing preparation");
        this.directory = directory;
        this.preparation = preparation;
    }
    private Path path(String id) {
        if (id == null || !id.matches("[a-f0-9]{32}")) throw new IllegalArgumentException("Invalid checkpoint ID");
        return directory.resolve(id + ".ready");
    }
    static byte[] bytes(BackupPlanStore.Plan plan) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(MAGIC); out.write(plan.id.getBytes(StandardCharsets.US_ASCII)); out.write('\n'); out.write(BackupPlanStore.fingerprint(plan));
        return out.toByteArray();
    }
    void record(OriginalBackupPreparer.Evidence evidence) throws Exception {
        record(evidence, DraftPreparationCheck.NONE);
    }
    void record(OriginalBackupPreparer.Evidence evidence, DraftPreparationCheck held) throws Exception {
        if (evidence == null) throw new IllegalArgumentException("Missing original-source evidence");
        if (!evidence.wasProducedBy(preparation)) throw new IOException("Original-source evidence belongs to a different backup preparation");
        BackupPlanStore.Plan plan = evidence.plan;
        if (preparation.inspect(plan) != BackupPreparation.Inspection.COPY_MATCHES) throw new IOException("Prepared copy requires review");
        byte[] expected = bytes(plan);
        try (BackupDirectory.Pin pin = directory.pin()) {
            held.check();
            pin.check();
            writeCheckpoint(path(plan.id), expected);
            held.check();
            pin.sync();
            if (inspect(plan) != Inspection.MATCHING_CHECKPOINT) throw new IOException("Checkpoint readback differs");
            held.check();
            pin.check();
        }
    }

    private static void writeCheckpoint(Path path, byte[] expected) throws IOException, InterruptedException {
        try (FileChannel out = FileChannel.open(path, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)) {
            ByteBuffer data = ByteBuffer.wrap(expected);
            while (data.hasRemaining()) {
                if (Thread.currentThread().isInterrupted()) throw new InterruptedException("Checkpoint interrupted");
                out.write(data);
            }
            if (Thread.currentThread().isInterrupted()) throw new InterruptedException("Checkpoint interrupted");
            out.force(true);
        }
    }
    // Inspection reports structural evidence only, including for legacy checkpoints
    // and readable files retained after failed fsync. A match provides no proof of
    // directory durability or authority to commit, edit, or recover a transaction.
    Inspection inspect(BackupPlanStore.Plan plan) throws Exception {
        if (plan == null) throw new IllegalArgumentException("Missing source expectation");
        Path file = path(plan.id);
        try {
            directory.requireAttached();
            try { Files.readAttributes(file, java.nio.file.attribute.BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS); }
            catch (java.nio.file.NoSuchFileException missing) {
                return preparation.inspect(plan) == BackupPreparation.Inspection.NEEDS_REVIEW ? Inspection.NEEDS_REVIEW : Inspection.NO_CHECKPOINT;
            }
            if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) || preparation.inspect(plan) != BackupPreparation.Inspection.COPY_MATCHES) return Inspection.NEEDS_REVIEW;
            byte[] expected = bytes(plan);
            try (InputStream in = Files.newInputStream(file, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS); ByteArrayOutputStream actual = new ByteArrayOutputStream()) {
                int b; while ((b = in.read()) != -1) { if (Thread.currentThread().isInterrupted()) throw new InterruptedException("Checkpoint interrupted"); if (actual.size() >= expected.length) return Inspection.NEEDS_REVIEW; actual.write(b); }
                directory.requireAttached();
                return Arrays.equals(expected, actual.toByteArray()) ? Inspection.MATCHING_CHECKPOINT : Inspection.NEEDS_REVIEW;
            }
        } catch (IOException inaccessible) { return Inspection.NEEDS_REVIEW; }
    }
}
