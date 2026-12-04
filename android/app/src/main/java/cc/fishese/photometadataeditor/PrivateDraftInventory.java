package cc.fishese.photometadataeditor;

import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/** Inventory of private draft artifacts, without reading shared photos. */
final class PrivateDraftInventory {
    static final class Entry {
        final String id, name, uri;
        final long bytes, backupBytes;
        final boolean hasBackupFile, hasReview, suspicious, journalEvidence;
        Entry(String id, String name, String uri, long bytes, boolean hasBackupFile, long backupBytes, boolean hasReview, boolean suspicious, boolean journalEvidence) {
            this.id = id; this.name = name; this.uri = uri; this.bytes = bytes; this.hasBackupFile = hasBackupFile; this.backupBytes = backupBytes;
            this.hasReview = hasReview; this.suspicious = suspicious; this.journalEvidence = journalEvidence;
        }
    }
    private static final class Mutable {
        long bytes, backupBytes = -1; boolean backup, review, suspicious, journal;
    }
    private static final String[][] FILES = {
        {"plans", ".plan"}, {"backups", ".data"}, {"backups", ".record"}, {"checkpoints", ".ready"},
        {"stages", ".reference.jpg"}, {"stages", ".description.jpg"}, {"stages", ".preserve.partial"}, {"reviews", ".review"}
    };
    static List<Entry> scan(Path root, BackupPlanStore plans) throws Exception {
        Map<String, Mutable> found = new TreeMap<>();
        int count = 0;
        for (String[] kind : FILES) {
            Path directory = root.resolve(kind[0]);
            if (!Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)) throw new IOException("Draft storage unavailable");
            try (DirectoryStream<Path> files = Files.newDirectoryStream(directory, "*" + kind[1])) {
                for (Path file : files) {
                    if (Thread.currentThread().isInterrupted()) throw new InterruptedException("Draft inventory cancelled");
                    if (++count > 50000) throw new IOException("Too many draft files");
                    String name = file.getFileName().toString();
                    String id = name.substring(0, name.length() - kind[1].length());
                    if (!id.matches("[a-f0-9]{32}")) continue;
                    Mutable entry = found.get(id);
                    if (entry == null) { entry = new Mutable(); found.put(id, entry); }
                    BasicFileAttributes attrs = Files.readAttributes(file, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                    boolean backupFile = kind[0].equals("backups") && kind[1].equals(".data");
                    if (backupFile) entry.backup = true;
                    if (!attrs.isRegularFile()) entry.suspicious = true;
                    else {
                        if (attrs.size() > Long.MAX_VALUE - entry.bytes) throw new IOException("Draft size unavailable");
                        entry.bytes += attrs.size();
                        if (backupFile) entry.backupBytes = attrs.size();
                    }
                    if (kind[1].equals(".review")) entry.review = true;
                }
            }
        }
        Path journalDirectory = root.resolve("journals");
        if (!Files.isDirectory(journalDirectory, LinkOption.NOFOLLOW_LINKS)) throw new IOException("Journal storage unavailable");
        try (DirectoryStream<Path> files = Files.newDirectoryStream(journalDirectory)) {
            for (Path file : files) {
                if (Thread.currentThread().isInterrupted()) throw new InterruptedException("Draft inventory cancelled");
                String name = file.getFileName().toString();
                if (!name.matches("[a-f0-9]{32}\\..*\\.(journal|partial)")) continue;
                if (++count > 50000) throw new IOException("Too many draft files");
                String id = name.substring(0, 32);
                Mutable entry = found.get(id);
                if (entry == null) { entry = new Mutable(); found.put(id, entry); }
                entry.journal = true;
                BasicFileAttributes attrs = Files.readAttributes(file, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                if (!attrs.isRegularFile()) entry.suspicious = true;
                else {
                    if (attrs.size() > Long.MAX_VALUE - entry.bytes) throw new IOException("Draft size unavailable");
                    entry.bytes += attrs.size();
                }
            }
        }
        List<Entry> entries = new ArrayList<>();
        for (Map.Entry<String, Mutable> item : found.entrySet()) {
            String name = null, uri = null;
            try { BackupPlanStore.Plan plan = plans.read(item.getKey()); name = plan.sourceName; uri = plan.sourceUri; }
            catch (InterruptedException cancelled) { throw cancelled; }
            catch (Exception ignored) { /* Incomplete plan. */ }
            Mutable value = item.getValue();
            entries.add(new Entry(item.getKey(), name, uri, value.bytes, value.backup, value.backupBytes, value.review, value.suspicious, value.journal));
        }
        return Collections.unmodifiableList(entries);
    }
    // After a photo edit is committed and recorded in history, the staged draft
    // copies are no longer needed; keep the verified backup for rollback until cleaned up.
    static void discardStagedCopies(Path root, String id, EditJournalStore.OperationGuard operation,
                                    EditJournalStore.Guard photo) throws IOException, InterruptedException {
        if (id == null || !id.matches("[a-f0-9]{32}")) throw new IllegalArgumentException("Invalid draft ID");
        EditJournalStore.requireNoTimestampEvidence(root, id, operation, photo);
        Path stageDir = root.resolve("stages");
        if (!Files.isDirectory(stageDir, LinkOption.NOFOLLOW_LINKS)) throw new IOException("Draft storage unavailable");
        String[] suffixes = { ".preserve.partial", ".description.jpg", ".reference.jpg" };
        for (String suffix : suffixes) {
            if (Thread.currentThread().isInterrupted()) throw new InterruptedException("Stage cleanup interrupted");
            Path file = stageDir.resolve(id + suffix);
            BasicFileAttributes attributes;
            try { attributes = Files.readAttributes(file, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS); }
            catch (java.nio.file.NoSuchFileException missing) { continue; }
            if (!attributes.isRegularFile()) throw new IOException("Private copy requires review");
            EditJournalStore.requirePhotoOperation(root, id, operation, photo);
            Files.delete(file);
        }
    }
    // Keep the small plan, review, and journal as a durable cleanup record.
    // Delete the backup data last so an interrupted cleanup retains it as long
    // as possible. The workflow verifies the source before calling this.
    static void discardResolvedCopies(Path root, String id, EditJournalStore.OperationGuard operation,
                                      EditJournalStore.Guard photo) throws IOException, InterruptedException {
        if (id == null || !id.matches("[a-f0-9]{32}")) throw new IllegalArgumentException("Invalid draft ID");
        EditJournalStore.requireNoTimestampEvidence(root, id, operation, photo);
        String[][] copies = {
            {"stages", ".preserve.partial"}, {"stages", ".description.jpg"}, {"stages", ".reference.jpg"},
            {"checkpoints", ".ready"}, {"backups", ".record"}, {"backups", ".data"}
        };
        for (String[] kind : copies) {
            if (!Files.isDirectory(root.resolve(kind[0]), LinkOption.NOFOLLOW_LINKS)) throw new IOException("Draft storage unavailable");
        }
        for (String[] kind : copies) {
            if (Thread.currentThread().isInterrupted()) throw new InterruptedException("Backup cleanup interrupted");
            Path file = root.resolve(kind[0]).resolve(id + kind[1]);
            BasicFileAttributes attributes;
            try { attributes = Files.readAttributes(file, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS); }
            catch (java.nio.file.NoSuchFileException missing) { continue; }
            if (!attributes.isRegularFile()) throw new IOException("Private copy requires review");
            EditJournalStore.requirePhotoOperation(root, id, operation, photo);
            Files.delete(file);
        }
    }
    static void discard(Path root, String id, EditJournalStore.OperationGuard operation,
                        EditJournalStore.Guard photo) throws IOException {
        if (id == null || !id.matches("[a-f0-9]{32}")) throw new IllegalArgumentException("Invalid draft ID");
        EditJournalStore.requireNoTimestampEvidence(root, id, operation, photo);
        for (int i = FILES.length - 1; i >= 0; i--) {
            String[] kind = FILES[i];
            Path directory = root.resolve(kind[0]);
            if (!Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)) throw new IOException("Draft storage unavailable");
            EditJournalStore.requirePhotoOperation(root, id, operation, photo);
            Files.deleteIfExists(directory.resolve(id + kind[1]));
        }
    }
}
