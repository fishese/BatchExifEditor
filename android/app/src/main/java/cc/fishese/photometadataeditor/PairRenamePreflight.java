package cc.fishese.photometadataeditor;

import java.nio.charset.StandardCharsets;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;

/** Read-only evidence check for a reviewed JPEG/ORF pair in one directory. */
final class PairRenamePreflight {
    enum Layout { ORIGINAL_NAMES, JPEG_AT_TARGET, ORF_AT_TARGET, BOTH_AT_TARGET, NEEDS_REVIEW }

    interface Folder {
        // Return a complete direct-child listing, including occupied names of non-files.
        // The directory and regular-file identities must be stable across a rename.
        Snapshot snapshot() throws Exception;

        // Read exact, unredacted bytes tied to this entry's identity and size, or fail.
        String sha256(Entry entry) throws Exception;
    }

    static final class Snapshot {
        final String directoryIdentity;
        final List<Entry> children;

        Snapshot(String directoryIdentity, List<Entry> children) {
            this.directoryIdentity = directoryIdentity;
            this.children = new ArrayList<>(children);
        }
    }

    static final class Entry {
        final String name, identity;
        final long size, modified;

        Entry(String name, String identity, long size, long modified) {
            this.name = Objects.requireNonNull(name);
            this.identity = identity;
            this.size = size;
            this.modified = modified;
        }
    }

    static final class FilePlan {
        final Entry source;
        final String target, sha256;

        FilePlan(Entry source, String target, String sha256) {
            if (source == null || !validName(source.name) || !validName(target)
                    || !hasIdentity(source.identity) || source.size < 1 || source.modified < 0
                    || sha256 == null || !sha256.matches("[a-f0-9]{64}"))
                throw new IllegalArgumentException("Invalid pair file expectation");
            this.source = source;
            this.target = target;
            this.sha256 = sha256;
        }

        private boolean hasName(String name) {
            return source.name.equals(name) || target.equals(name);
        }

        private boolean matches(Entry actual) {
            return source.identity.equals(actual.identity) && source.size == actual.size
                && source.modified == actual.modified;
        }
    }

    static final class Plan {
        final String directoryIdentity;
        final FilePlan jpeg, orf;
        private final String sourceStem, targetStem;

        Plan(String directoryIdentity, FilePlan jpeg, FilePlan orf) {
            if (!hasIdentity(directoryIdentity) || jpeg == null || orf == null
                    || jpeg.source.identity.equals(orf.source.identity)
                    || jpegExtension(jpeg.source.name) == null
                    || !extension(orf.source.name).equalsIgnoreCase(".orf")
                    || !extension(jpeg.target).equals(extension(jpeg.source.name))
                    || !extension(orf.target).equals(extension(orf.source.name)))
                throw new IllegalArgumentException("Invalid JPEG/ORF pair expectation");
            sourceStem = photoStem(jpeg.source.name);
            targetStem = photoStem(jpeg.target);
            if (sourceStem == null || targetStem == null || sourceStem.equals(targetStem)
                    || !sourceStem.equals(photoStem(orf.source.name))
                    || !stem(jpeg.target).equals(stem(orf.target)))
                throw new IllegalArgumentException("Invalid JPEG/ORF pair stems");
            this.directoryIdentity = directoryIdentity;
            this.jpeg = jpeg;
            this.orf = orf;
        }
    }

    private static final class Placement {
        final Entry jpeg, orf;

        Placement(Entry jpeg, Entry orf) {
            this.jpeg = jpeg;
            this.orf = orf;
        }

        Layout layout(Plan plan) {
            boolean jpegMoved = jpeg.name.equals(plan.jpeg.target);
            boolean orfMoved = orf.name.equals(plan.orf.target);
            if (jpegMoved) return orfMoved ? Layout.BOTH_AT_TARGET : Layout.JPEG_AT_TARGET;
            return orfMoved ? Layout.ORF_AT_TARGET : Layout.ORIGINAL_NAMES;
        }
    }

    // A layout describes the observed names only. Commit and rollback require a
    // separate durable journal, coordination and an exact no-replace rename primitive.
    static Layout inspect(Plan plan, Folder folder) throws Exception {
        Placement before = locate(plan, folder.snapshot());
        if (before == null || !plan.jpeg.sha256.equals(folder.sha256(before.jpeg))
                || !plan.orf.sha256.equals(folder.sha256(before.orf))) return Layout.NEEDS_REVIEW;
        Placement after = locate(plan, folder.snapshot());
        Layout layout = before.layout(plan);
        return after != null && layout == after.layout(plan) ? layout : Layout.NEEDS_REVIEW;
    }

    private static Placement locate(Plan plan, Snapshot snapshot) {
        if (snapshot == null || !plan.directoryIdentity.equals(snapshot.directoryIdentity)) return null;
        Entry jpeg = null, orf = null;
        for (Entry entry : snapshot.children) {
            if (entry == null) return null;
            if (plan.jpeg.hasName(entry.name)) {
                if (jpeg != null || !plan.jpeg.matches(entry)) return null;
                jpeg = entry;
            } else if (plan.orf.hasName(entry.name)) {
                if (orf != null || !plan.orf.matches(entry)) return null;
                orf = entry;
            } else {
                String otherStem = photoStem(entry.name);
                if (plan.sourceStem.equals(otherStem) || plan.targetStem.equals(otherStem)
                        || plan.jpeg.source.identity.equals(entry.identity)
                        || plan.orf.source.identity.equals(entry.identity)) return null;
            }
        }
        return jpeg != null && orf != null ? new Placement(jpeg, orf) : null;
    }

    private static boolean hasIdentity(String value) {
        return value != null && !value.trim().isEmpty();
    }

    static boolean exactOriginalPairNames(String jpegName, String orfName) {
        return validName(jpegName) && validName(orfName) && jpegExtension(jpegName) != null
            && extension(orfName).equalsIgnoreCase(".orf") && stem(jpegName).equals(stem(orfName));
    }

    private static boolean validName(String value) {
        return value != null && stem(value).length() > 0 && !value.contains("/") && !value.contains("\\")
            && value.codePoints().noneMatch(Character::isISOControl)
            && StandardCharsets.UTF_8.newEncoder().canEncode(value)
            && value.getBytes(StandardCharsets.UTF_8).length <= 255;
    }

    private static String extension(String name) {
        int dot = name.lastIndexOf('.');
        return dot < 0 ? "" : name.substring(dot);
    }

    private static String stem(String name) {
        return name.substring(0, name.length() - extension(name).length());
    }

    private static String jpegExtension(String name) {
        String suffix = extension(name);
        return suffix.equalsIgnoreCase(".jpg") || suffix.equalsIgnoreCase(".jpeg") ? suffix : null;
    }

    private static String photoStem(String name) {
        String folded = Normalizer.normalize(name, Normalizer.Form.NFKC)
            .toUpperCase(Locale.ROOT).toLowerCase(Locale.ROOT);
        if (jpegExtension(folded) == null && !extension(folded).equals(".orf")) return null;
        String stem = stem(folded);
        return stem.isEmpty() ? null : stem;
    }
}
