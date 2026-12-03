package cc.fishese.photometadataeditor;

import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.regex.Pattern;

/** Read-only namespace checks used by the operation-guarded journal store. */
final class LegacyTimestampQuarantine {
    enum Kind { CLEAR, TIMESTAMP_EVIDENCE, UNTRUSTED_STORAGE }

    static final class Observation {
        final Kind kind;
        final String reason;

        private Observation(Kind kind, String reason) {
            this.kind = kind;
            this.reason = reason;
        }
    }

    static final class Blocked extends IOException {
        final Observation observation;

        Blocked(Observation observation) {
            super(observation.reason);
            this.observation = observation;
        }
    }

    private static final int MAX_LEGACY_ENTRIES = 50000;
    private static final Pattern LEGACY_ENTRY = Pattern.compile(
        "[a-f0-9]{32}\\.(?:lock|[0-9]{2}\\.(?:journal|[a-f0-9]{32}\\.partial))");

    private LegacyTimestampQuarantine() {}

    // This observation expires on return. All effectful callers and evidence producers
    // must hold the same operation guard for the duration of their work.
    static Observation inspect(Path journals) {
        Path root = journals.getParent();
        Path timestamps = root.resolve("timestamp-transactions");
        try {
            if (Thread.currentThread().isInterrupted()) return untrusted("Timestamp evidence inspection was interrupted");
            BasicFileAttributes rootBefore = directory(root);
            BasicFileAttributes journalsBefore = directory(journals);
            BasicFileAttributes timestampsBefore = optionalDirectory(timestamps);
            if (timestampsBefore != null) {
                try (DirectoryStream<Path> entries = Files.newDirectoryStream(timestamps)) {
                    if (entries.iterator().hasNext()) return evidence("Timestamp transaction evidence requires review");
                }
            }

            Observation mixed = inspectLegacyEntries(journals);
            if (mixed != null) return mixed;

            // Recheck even an absent or empty timestamp namespace after scanning legacy names.
            BasicFileAttributes timestampsAfter = optionalDirectory(timestamps);
            if (timestampsBefore == null ? timestampsAfter != null : !sameDirectory(timestampsBefore, timestampsAfter))
                return untrusted("Timestamp evidence directory changed during inspection");
            if (!sameDirectory(journalsBefore, directory(journals)) || !sameDirectory(rootBefore, directory(root)))
                return untrusted("Private draft storage changed during inspection");
            if (Thread.currentThread().isInterrupted()) return untrusted("Timestamp evidence inspection was interrupted");
            return new Observation(Kind.CLEAR, "No timestamp evidence observed");
        } catch (IOException | RuntimeException failed) {
            return untrusted("Timestamp evidence could not be inspected");
        }
    }

    private static Observation inspectLegacyEntries(Path journals) throws IOException {
        int count = 0;
        try (DirectoryStream<Path> entries = Files.newDirectoryStream(journals)) {
            for (Path entry : entries) {
                if (Thread.currentThread().isInterrupted()) return untrusted("Timestamp evidence inspection was interrupted");
                if (++count > MAX_LEGACY_ENTRIES) return untrusted("Journal inventory exceeds its inspection limit");
                String name = entry.getFileName().toString();
                if (name.equals("timestamp-operation.lock") || name.endsWith(".claim") || name.endsWith(".record"))
                    return evidence("Timestamp evidence is mixed with legacy journal files");
                if (!name.equals("operation.lock") && !LEGACY_ENTRY.matcher(name).matches())
                    return untrusted("An unknown legacy journal entry requires review");
                BasicFileAttributes attributes = attributes(entry);
                if (!attributes.isRegularFile() || attributes.fileKey() == null)
                    return untrusted("A legacy journal entry has an unverified type or identity");
            }
        }
        return null;
    }

    private static BasicFileAttributes attributes(Path path) throws IOException {
        return Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
    }

    private static BasicFileAttributes directory(Path path) throws IOException {
        BasicFileAttributes observed = attributes(path);
        if (!observed.isDirectory() || observed.fileKey() == null)
            throw new IOException("Unverified private evidence directory");
        return observed;
    }

    private static BasicFileAttributes optionalDirectory(Path path) throws IOException {
        try { return directory(path); }
        catch (NoSuchFileException missing) { return null; }
    }

    private static boolean sameDirectory(BasicFileAttributes before, BasicFileAttributes after) {
        return after != null && before.fileKey().equals(after.fileKey()) && before.size() == after.size()
            && before.lastModifiedTime().equals(after.lastModifiedTime());
    }

    private static Observation evidence(String reason) {
        return new Observation(Kind.TIMESTAMP_EVIDENCE, reason);
    }

    static Observation untrusted(String reason) {
        return new Observation(Kind.UNTRUSTED_STORAGE, reason);
    }
}
