package cc.fishese.photometadataeditor;

import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/** Names only: discovery does not verify bytes, recover files or authorize edits. */
final class BackupInventory {
    static final class Entry {
        final String id;
        final boolean plan, data, record, checkpoint, restore, suspicious;
        private Entry(Mutable value) {
            id = value.id; plan = value.plan; data = value.data; record = value.record;
            checkpoint = value.checkpoint; restore = value.restore; suspicious = value.suspicious;
        }
    }
    static final class Result {
        final List<Entry> entries; final int unrecognized;
        private Result(Map<String, Mutable> values, int unrecognized) {
            List<Entry> result = new ArrayList<>(); for (Mutable value : values.values()) result.add(new Entry(value));
            this.entries = Collections.unmodifiableList(result); this.unrecognized = unrecognized;
        }
    }
    private static final class Mutable {
        final String id; boolean plan, data, record, checkpoint, restore, suspicious;
        Mutable(String id) { this.id = id; }
    }
    private static final class Count { int seen, unknown; }

    // Directories must be distinct, app-owned locations. Exceeding the bound
    // fails the whole scan rather than silently hiding later entries.
    static Result scan(Path plans, Path backups, Path checkpoints, Path restores, int maxEntries) throws IOException {
        if (maxEntries < 1 || maxEntries > 100_000) throw new IllegalArgumentException("Invalid inventory bound");
        Path[] directories = {plans, backups, checkpoints, restores};
        for (int i = 0; i < directories.length; i++) {
            if (directories[i] == null) throw new IllegalArgumentException("Missing inventory directory");
            directories[i] = directories[i].toAbsolutePath().normalize();
            for (int j = 0; j < i; j++) if (directories[i].equals(directories[j])) throw new IllegalArgumentException("Inventory directories must be distinct");
        }
        Map<String, Mutable> entries = new TreeMap<>(); Count count = new Count();
        scanDirectory(directories[0], new String[]{".plan"}, entries, count, maxEntries);
        scanDirectory(directories[1], new String[]{".data", ".record"}, entries, count, maxEntries);
        scanDirectory(directories[2], new String[]{".ready"}, entries, count, maxEntries);
        scanDirectory(directories[3], new String[]{".restore"}, entries, count, maxEntries);
        return new Result(entries, count.unknown);
    }
    private static void scanDirectory(Path directory, String[] suffixes, Map<String, Mutable> entries, Count count, int max) throws IOException {
        try {
            BasicFileAttributes root = Files.readAttributes(directory, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            if (!root.isDirectory()) throw new IOException("Invalid inventory directory");
        } catch (NoSuchFileException absent) { return; }
        try (DirectoryStream<Path> paths = Files.newDirectoryStream(directory)) {
            for (Path path : paths) {
                if (Thread.currentThread().isInterrupted()) throw new IOException("Inventory cancelled");
                if (++count.seen > max) throw new IOException("Inventory bound exceeded");
                String name = path.getFileName().toString(), suffix = null;
                for (String candidate : suffixes) if (name.endsWith(candidate)) { suffix = candidate; break; }
                if (suffix == null) { count.unknown++; continue; }
                String id = name.substring(0, name.length() - suffix.length());
                if (!id.matches("[a-f0-9]{32}")) { count.unknown++; continue; }
                Mutable entry = entries.get(id); if (entry == null) { entry = new Mutable(id); entries.put(id, entry); }
                BasicFileAttributes attrs = Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                if (!attrs.isRegularFile()) entry.suspicious = true;
                switch (suffix) {
                    case ".plan": entry.plan = true; break;
                    case ".data": entry.data = true; break;
                    case ".record": entry.record = true; break;
                    case ".ready": entry.checkpoint = true; break;
                    case ".restore": entry.restore = true; break;
                    default: throw new IOException("Unexpected inventory suffix");
                }
            }
        }
    }
}
