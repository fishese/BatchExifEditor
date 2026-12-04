package cc.fishese.photometadataeditor;

import androidx.exifinterface.media.ExifInterface;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.List;

/** Private staged-copy check; matching results do not authorize replacement. */
final class StagedDescriptionVerifier {
    enum Status { MATCHES_DRAFT, MATCHES_DRAFT_WITH_WARNINGS, NO_CHANGE, REQUIRES_REVIEW }
    static final class Result {
        final Status status; final String reason; final List<String> warnings;
        final long verifiedSize; final String verifiedSha256;
        Result(Status status, String reason) { this(status, reason, java.util.Collections.emptyList()); }
        Result(Status status, String reason, List<String> warnings) {
            this(status, reason, warnings, -1, null);
        }
        Result(Status status, String reason, List<String> warnings, long verifiedSize, String verifiedSha256) {
            this.status = status; this.reason = reason;
            this.warnings = java.util.Collections.unmodifiableList(new java.util.ArrayList<>(warnings));
            this.verifiedSize = verifiedSize; this.verifiedSha256 = verifiedSha256;
        }
    }
    private static final class Snapshot {
        final JpegFrameDimensions.Result frame; final ExifTagInventory.Inventory exif;
        final List<String> segments; final String codedAndTrailer, xmp;
        Snapshot(JpegFrameDimensions.Result frame, ExifTagInventory.Inventory exif, List<String> segments, String codedAndTrailer, String xmp) {
            this.frame = frame; this.exif = exif; this.segments = segments; this.codedAndTrailer = codedAndTrailer; this.xmp = xmp;
        }
    }
    private static InputStream open(Path file) throws IOException { return Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS); }
    private static byte[] hash(Path file, long expectedSize) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256"); long count = 0;
        try (InputStream in = open(file)) {
            byte[] buffer = new byte[64 * 1024]; int n;
            while (true) {
                if (Thread.currentThread().isInterrupted()) throw new InterruptedException("Verification cancelled");
                n = in.read(buffer); if (n < 0) break; if (n == 0) continue;
                if (count > expectedSize - n) throw new IOException("Staged file length changed");
                count += n; digest.update(buffer, 0, n);
            }
        }
        if (count != expectedSize) throw new IOException("Staged file length changed");
        return digest.digest();
    }
    private static String hex(byte[] bytes) {
        StringBuilder value = new StringBuilder(64);
        for (byte item : bytes) value.append(String.format(java.util.Locale.ROOT, "%02x", item & 255));
        return value.toString();
    }
    private static Snapshot snapshot(Path file) throws Exception {
        try (InputStream in = open(file)) { if (!"header checked".equals(XmpLayoutGuard.inspect(in))) throw new IOException("Unsupported XMP layout"); }
        JpegFrameDimensions.Result frame; try (InputStream in = open(file)) { frame = JpegFrameDimensions.inspect(in); }
        ExifTagInventory.Inventory exif; try (InputStream in = open(file)) { exif = ExifTagInventory.inspect(in); }
        List<String> segments; try (InputStream in = open(file)) { segments = JpegSegmentInventory.inspect(in); }
        String coded; try (InputStream in = open(file)) { coded = JpegFingerprint.hash(in, true); }
        String xmp; try (InputStream in = open(file)) { xmp = XmpDescriptionReader.decode(new ExifInterface(in).getAttributeBytes(ExifInterface.TAG_XMP)); }
        return new Snapshot(frame, exif, segments, coded, xmp);
    }
    static Result verify(Path privateDirectory, Path original, Path staged, String desired) throws InterruptedException {
        return verify(privateDirectory, original, staged, desired, null);
    }
    static Result verify(Path privateDirectory, Path original, Path staged, String desired, CaptureTimePlan captureTime) throws InterruptedException {
        return verify(privateDirectory, original, staged, desired, captureTime, null);
    }
    static Result verify(Path privateDirectory, Path original, Path staged, String desired, CaptureTimePlan captureTime, GpsDraft gps) throws InterruptedException {
        return verify(privateDirectory, original, staged, desired, captureTime, gps, null);
    }
    static Result verify(Path privateDirectory, Path original, Path staged, String desired, CaptureTimePlan captureTime, GpsDraft gps, FirstEditProvenance provenance) throws InterruptedException {
        return verify(privateDirectory, original, staged, desired, captureTime, gps, null, provenance);
    }
    static Result verify(Path privateDirectory, Path original, Path staged, String desired, CaptureTimePlan captureTime, GpsDraft gps, FirstEditProvenance previous, FirstEditProvenance provenance) throws InterruptedException {
        return verify(privateDirectory, original, staged, desired, captureTime, gps, previous, provenance, false);
    }
    static Result verify(Path privateDirectory, Path original, Path staged, String desired, CaptureTimePlan captureTime, GpsDraft gps, FirstEditProvenance previous, FirstEditProvenance provenance, boolean allowMissingExif) throws InterruptedException {
        if (privateDirectory == null || original == null || staged == null) throw new IllegalArgumentException("Missing verification input");
        if ((provenance != null && captureTime == null) || previous != null && provenance == null) throw new IllegalArgumentException("Provenance needs a capture plan");
        String step = "private copies";
        try {
            Path directory = privateDirectory.toRealPath(LinkOption.NOFOLLOW_LINKS);
            if (!Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS) || !Files.isRegularFile(original, LinkOption.NOFOLLOW_LINKS) || !Files.isRegularFile(staged, LinkOption.NOFOLLOW_LINKS)) return new Result(Status.REQUIRES_REVIEW, "Private copies unavailable");
            Path before = original.toRealPath(LinkOption.NOFOLLOW_LINKS), after = staged.toRealPath(LinkOption.NOFOLLOW_LINKS);
            Path siblingBackups = directory.getParent() != null ? directory.getParent().resolve("backups") : null;
            boolean beforeAllowed = directory.equals(before.getParent())
                || siblingBackups != null && Files.isDirectory(siblingBackups, LinkOption.NOFOLLOW_LINKS)
                    && siblingBackups.toRealPath(LinkOption.NOFOLLOW_LINKS).equals(before.getParent());
            if (!beforeAllowed || !directory.equals(after.getParent()) || before.equals(after)) return new Result(Status.REQUIRES_REVIEW, "Private copies required");
            long beforeSize = Files.size(before), afterSize = Files.size(after);
            step = "file bytes"; byte[] beforeHash = hash(before, beforeSize), afterHash = hash(after, afterSize);
            step = "JPEG metadata";
            Snapshot old = snapshot(before), current = snapshot(after);
            DescriptionConflictGuard.check(before, old.xmp, desired != null, captureTime != null, gps != null);
            DescriptionConflictGuard.check(after, current.xmp, desired != null, captureTime != null, gps != null);
            if (!Arrays.equals(beforeHash, hash(before, beforeSize)) || !Arrays.equals(afterHash, hash(after, afterSize))) return new Result(Status.REQUIRES_REVIEW, "Copies changed during verification");
            if (old.frame.width != current.frame.width || old.frame.height != current.frame.height || !old.codedAndTrailer.equals(current.codedAndTrailer)) return new Result(Status.REQUIRES_REVIEW, "Image data or trailer changed");
            if (!old.segments.equals(current.segments)) return new Result(Status.REQUIRES_REVIEW, "Other JPEG metadata changed");
            ExifLossWarnings.Result changes = ExifLossWarnings.classify(old.exif, current.exif, old.frame);
            java.util.List<String> unexpected = new java.util.ArrayList<>(changes.unexpected);
            if (captureTime != null) {
                step = "capture time";
                boolean missingOriginalCapture = !old.exif.tags.containsKey("EXIF:9003");
                if ((missingOriginalCapture && !allowMissingExif) || !current.exif.tags.containsKey("EXIF:9003") || !current.exif.tags.containsKey("EXIF:9011")) return new Result(Status.REQUIRES_REVIEW, "Capture tags missing");
                try (InputStream beforeInput = open(before); InputStream afterInput = open(after)) {
                    boolean digitized = CaptureTimeDraft.verify(new ExifInterface(beforeInput), new ExifInterface(afterInput), old.exif, current.exif, old.xmp, current.xmp, captureTime, previous, provenance != null, allowMissingExif);
                    if (digitized) {
                        unexpected.remove("EXIF:9004");
                        unexpected.remove("EXIF:9012");
                    }
                }
                unexpected.remove("EXIF:9003");
                unexpected.remove("EXIF:9011");
                if (allowMissingExif && !old.exif.tags.containsKey("IFD0:8769") && current.exif.tags.containsKey("IFD0:8769")) unexpected.remove("IFD0:8769");
                if (allowMissingExif && !old.exif.tags.containsKey("EXIF:9000") && current.exif.tags.containsKey("EXIF:9000")) unexpected.remove("EXIF:9000");
            }
            if (gps != null) {
                step = "GPS";
                for (String key : new String[]{"GPS:0001", "GPS:0002", "GPS:0003", "GPS:0004"}) {
                    if (!current.exif.tags.containsKey(key)) return new Result(Status.REQUIRES_REVIEW, "GPS tags missing");
                }
                try (InputStream afterInput = open(after)) {
                    gps.verify(new ExifInterface(afterInput));
                }
                unexpected.remove("GPS:0001");
                unexpected.remove("GPS:0002");
                unexpected.remove("GPS:0003");
                unexpected.remove("GPS:0004");
                if (!old.exif.tags.containsKey("IFD0:8825") && current.exif.tags.containsKey("IFD0:8825")) unexpected.remove("IFD0:8825");
            }
            if (!unexpected.isEmpty()) return new Result(Status.REQUIRES_REVIEW, "EXIF metadata changed unexpectedly: " + String.join(", ", unexpected), changes.warnings);
            step = "XMP descriptions"; XmpDescriptionDraft.verify(old.xmp, current.xmp, true, desired, previous, provenance);
            if (!Arrays.equals(beforeHash, hash(before, beforeSize)) || !Arrays.equals(afterHash, hash(after, afterSize))) return new Result(Status.REQUIRES_REVIEW, "Copies changed during verification");
            Status status = Arrays.equals(beforeHash, afterHash) ? Status.NO_CHANGE : changes.warnings.isEmpty() ? Status.MATCHES_DRAFT : Status.MATCHES_DRAFT_WITH_WARNINGS;
            return new Result(status, null, changes.warnings, afterSize, hex(afterHash));
        } catch (InterruptedException cancelled) { throw cancelled; }
        catch (Exception invalid) { return new Result(Status.REQUIRES_REVIEW, "Could not verify " + step); }
    }
}
