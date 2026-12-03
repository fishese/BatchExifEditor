package cc.fishese.photometadataeditor;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/** Test-only comparisons of independently collected facts. Even a complete match is diagnostic. */
final class JpegMtimeRestartDiagnostics {
    static final int MAX_RECEIPT_BYTES = 5 * 64 + 4;

    private JpegMtimeRestartDiagnostics() {}

    static final class Sample {
        final String fixtureTag, processTag, bootTag, directMountTag, originalMountTag;

        private Sample(String fixtureTag, String processTag, String bootTag, String directMountTag, String originalMountTag) {
            this.fixtureTag = fixtureTag;
            this.processTag = processTag;
            this.bootTag = bootTag;
            this.directMountTag = directMountTag;
            this.originalMountTag = originalMountTag;
        }

        String encode() {
            return String.join("\n", fixtureTag, processTag, bootTag, directMountTag, originalMountTag);
        }
    }

    static Sample sample(String key, String fixture, int pid, String bootId, String directMount, String originalMount)
            throws Exception {
        if (key == null || !key.matches("[0-9a-f]{64}") || fixture == null || fixture.isEmpty() || pid <= 0) {
            throw new IOException("A one-time key, fixture identity and process ID are required");
        }
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(key.getBytes(StandardCharsets.US_ASCII), "HmacSHA256"));
        return new Sample(tag(mac, "fixture", fixture), tag(mac, "process", Integer.toString(pid)),
            tag(mac, "boot", bootId), tag(mac, "direct", directMount), tag(mac, "original", originalMount));
    }

    private static String tag(Mac mac, String field, String value) {
        if (value == null) return "-";
        byte[] digest = mac.doFinal((field + "\n" + value).getBytes(StandardCharsets.UTF_8));
        StringBuilder hex = new StringBuilder(64);
        for (byte b : digest) {
            hex.append(Character.forDigit((b >>> 4) & 15, 16));
            hex.append(Character.forDigit(b & 15, 16));
        }
        return hex.toString();
    }

    static Sample decode(String receipt) throws IOException {
        if (receipt == null || receipt.length() > MAX_RECEIPT_BYTES) throw new IOException("Missing diagnostic receipt");
        String[] tags = receipt.split("\n", -1);
        if (tags.length != 5 || !tags[0].matches("[0-9a-f]{64}") || !tags[1].matches("[0-9a-f]{64}")) {
            throw new IOException("Invalid diagnostic receipt");
        }
        for (int i = 2; i < tags.length; i++) {
            if (!tags[i].matches("-|[0-9a-f]{64}")) throw new IOException("Invalid diagnostic receipt tag");
        }
        return new Sample(tags[0], tags[1], tags[2], tags[3], tags[4]);
    }

    static String compare(Sample before, Sample after) throws IOException {
        if (!before.fixtureTag.equals(after.fixtureTag)) throw new IOException("Diagnostic key or fixture changed");
        if (before.processTag.equals(after.processTag)) throw new IOException("A fresh app process is required");
        return "processChanged=true bootAvailableInBoth=" + available(before.bootTag, after.bootTag)
            + " bootMatches=" + matches(before.bootTag, after.bootTag)
            + " directMountAvailableInBoth=" + available(before.directMountTag, after.directMountTag)
            + " directLegacyNumberMatches=" + matches(before.directMountTag, after.directMountTag)
            + " originalMountAvailableInBoth=" + available(before.originalMountTag, after.originalMountTag)
            + " originalLegacyNumberMatches=" + matches(before.originalMountTag, after.originalMountTag);
    }

    private static boolean available(String before, String after) {
        return !"-".equals(before) && !"-".equals(after);
    }

    private static boolean matches(String before, String after) {
        return available(before, after) && before.equals(after);
    }
}
