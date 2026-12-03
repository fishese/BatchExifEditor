package cc.fishese.photometadataeditor;

import static cc.fishese.photometadataeditor.GpsFillMissingEvidence.State.PRESENT;
import static cc.fishese.photometadataeditor.GpsFillMissingEvidence.State.UNKNOWN;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.util.Locale;

/** Positive EXIF coordinate evidence from an app-private copy of a verified original. */
final class ExifGpsPresence {
    static GpsFillMissingEvidence.State inspect(Path copy, String verifiedOriginalSha256) throws InterruptedException {
        if (copy == null || verifiedOriginalSha256 == null || !verifiedOriginalSha256.matches("[a-f0-9]{64}")) return UNKNOWN;
        try {
            checkInterrupted();
            if (!Files.isRegularFile(copy, LinkOption.NOFOLLOW_LINKS)) return UNKNOWN;
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            try (DigestInputStream input = new DigestInputStream(Files.newInputStream(copy, LinkOption.NOFOLLOW_LINKS), digest)) {
                ExifTagInventory.Inventory exif = ExifTagInventory.inspect(input);
                checkInterrupted();
                if (!validCoordinates(exif)) return UNKNOWN;
                // The EXIF parser buffers ahead. Those bytes have already passed through this digest.
                byte[] buffer = new byte[64 * 1024];
                while (input.read(buffer) != -1) checkInterrupted();
                checkInterrupted();
                if (!matches(verifiedOriginalSha256, digest)) return UNKNOWN;
            }
            try (DigestInputStream input = new DigestInputStream(Files.newInputStream(copy, LinkOption.NOFOLLOW_LINKS), digest)) {
                JpegFingerprint.hash(input, true);
                checkInterrupted();
                return matches(verifiedOriginalSha256, digest) ? PRESENT : UNKNOWN;
            }
        } catch (InterruptedException cancelled) {
            throw cancelled;
        } catch (Exception unavailable) {
            return UNKNOWN;
        }
    }

    private static void checkInterrupted() throws InterruptedException {
        if (Thread.currentThread().isInterrupted()) throw new InterruptedException("EXIF GPS inspection cancelled");
    }

    private static boolean matches(String expected, MessageDigest digest) {
        StringBuilder actual = new StringBuilder(64);
        for (byte value : digest.digest()) actual.append(String.format(Locale.ROOT, "%02x", value & 255));
        return expected.contentEquals(actual);
    }

    private static boolean validCoordinates(ExifTagInventory.Inventory exif) {
        ByteOrder order = exif.littleEndian ? ByteOrder.LITTLE_ENDIAN : ByteOrder.BIG_ENDIAN;
        return exif.tags.containsKey("IFD0:8825")
            && validRef(exif.tags.get("GPS:0001"), 'N', 'S')
            && validAngle(exif.tags.get("GPS:0002"), order, 90)
            && validRef(exif.tags.get("GPS:0003"), 'E', 'W')
            && validAngle(exif.tags.get("GPS:0004"), order, 180);
    }

    private static boolean validRef(ExifTagInventory.Tag tag, char positive, char negative) {
        if (tag == null || tag.format != 2 || tag.count != 2) return false;
        byte[] ref = tag.bytes();
        return ref[1] == 0 && (ref[0] == positive || ref[0] == negative);
    }

    private static boolean validAngle(ExifTagInventory.Tag tag, ByteOrder order, int limit) {
        if (tag == null || tag.format != 5 || tag.count != 3) return false;
        ByteBuffer rationals = ByteBuffer.wrap(tag.bytes()).order(order);
        long degrees = Integer.toUnsignedLong(rationals.getInt());
        long degreesDenominator = Integer.toUnsignedLong(rationals.getInt());
        long minutes = Integer.toUnsignedLong(rationals.getInt());
        long minutesDenominator = Integer.toUnsignedLong(rationals.getInt());
        long seconds = Integer.toUnsignedLong(rationals.getInt());
        long secondsDenominator = Integer.toUnsignedLong(rationals.getInt());
        // Accept whole degrees and minutes with fractional seconds. Other encodings remain unknown.
        return degreesDenominator > 0 && degrees % degreesDenominator == 0 && degrees <= limit * degreesDenominator
            && minutesDenominator > 0 && minutes % minutesDenominator == 0 && minutes < 60 * minutesDenominator
            && secondsDenominator > 0 && seconds < 60 * secondsDenominator
            && (degrees < limit * degreesDenominator || minutes == 0 && seconds == 0);
    }
}
