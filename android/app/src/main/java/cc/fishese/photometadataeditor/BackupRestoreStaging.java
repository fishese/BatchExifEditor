package cc.fishese.photometadataeditor;

import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.util.Locale;

/** Prepares an app-private restore copy only; never touches the source file. */
final class BackupRestoreStaging {
    enum Inspection { NO_COPY, COPY_MATCHES, NEEDS_REVIEW }
    private final Path directory;
    private final VerifiedBackupStore backups;
    private final BackupCheckpointStore checkpoints;
    BackupRestoreStaging(Path directory, VerifiedBackupStore backups, BackupCheckpointStore checkpoints) throws IOException {
        if (backups == null || checkpoints == null) throw new IllegalArgumentException("Missing backup components");
        Files.createDirectories(directory);
        if (!Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)) throw new IOException("Invalid restore directory");
        this.directory = directory; this.backups = backups; this.checkpoints = checkpoints;
    }
    private Path path(String id) {
        if (id == null || !id.matches("[a-f0-9]{32}")) throw new IllegalArgumentException("Invalid restore ID");
        return directory.resolve(id + ".restore");
    }
    private static String hex(byte[] bytes) {
        StringBuilder out = new StringBuilder(64); for (byte b : bytes) out.append(String.format(Locale.ROOT, "%02x", b & 255)); return out.toString();
    }
    void stage(BackupPlanStore.Plan plan) throws Exception {
        if (plan == null) throw new IllegalArgumentException("Missing source expectation");
        if (checkpoints.inspect(plan) != BackupCheckpointStore.Inspection.MATCHING_CHECKPOINT) throw new IOException("Backup requires review");
        MessageDigest digest = MessageDigest.getInstance("SHA-256"); long count = 0;
        try (InputStream in = backups.openData(plan.id); FileChannel out = FileChannel.open(path(plan.id), StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)) {
            byte[] buffer = new byte[64 * 1024]; int n;
            while (true) {
                if (Thread.currentThread().isInterrupted()) throw new InterruptedException("Restore preparation cancelled");
                n = in.read(buffer); if (n < 0) break; if (n == 0) continue;
                if (count > plan.size - n) throw new IOException("Backup length changed");
                count += n; digest.update(buffer, 0, n); ByteBuffer chunk = ByteBuffer.wrap(buffer, 0, n);
                while (chunk.hasRemaining()) { if (Thread.currentThread().isInterrupted()) throw new InterruptedException("Restore preparation cancelled"); out.write(chunk); }
            }
            if (count != plan.size || !hex(digest.digest()).equals(plan.sha256)) throw new IOException("Backup bytes changed");
            if (Thread.currentThread().isInterrupted()) throw new InterruptedException("Restore preparation cancelled");
            out.force(true);
        }
        if (!VerifiedBackupStore.digest(path(plan.id), plan.size).equals(plan.sha256) || checkpoints.inspect(plan) != BackupCheckpointStore.Inspection.MATCHING_CHECKPOINT) throw new IOException("Restore copy could not be verified");
    }
    // A matching private copy is not a restored source or a committed job.
    Inspection inspect(BackupPlanStore.Plan plan) throws Exception {
        if (plan == null) throw new IllegalArgumentException("Missing source expectation");
        Path copy = path(plan.id);
        try {
            try { Files.readAttributes(copy, java.nio.file.attribute.BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS); }
            catch (java.nio.file.NoSuchFileException missing) { return Inspection.NO_COPY; }
            if (checkpoints.inspect(plan) != BackupCheckpointStore.Inspection.MATCHING_CHECKPOINT) return Inspection.NEEDS_REVIEW;
            return VerifiedBackupStore.digest(copy, plan.size).equals(plan.sha256) ? Inspection.COPY_MATCHES : Inspection.NEEDS_REVIEW;
        } catch (IOException inaccessible) { return Inspection.NEEDS_REVIEW; }
    }
}
