package cc.fishese.photometadataeditor;

import java.util.regex.Pattern;

/** Advisory location evidence for one fingerprinted original. */
final class GpsFillMissingEvidence {
    private static final Pattern SHA_256 = Pattern.compile("[a-f0-9]{64}");

    enum State { ABSENT, PRESENT, UNKNOWN }

    /**
     * The caller must independently verify the original's full byte digest and
     * inspect those same bytes. Each scope must be completely understood before
     * reporting absence. Partial fields, parse failures and opaque containers
     * must be reported as unknown. The other scope includes metadata outside
     * the primary EXIF, XMP and IPTC containers, including an opaque trailer.
     */
    static State assess(String verifiedOriginalSha256, String inspectedSha256,
                        State exif, State xmp, State iptc, State other) {
        if (verifiedOriginalSha256 == null || !SHA_256.matcher(verifiedOriginalSha256).matches()
            || !verifiedOriginalSha256.equals(inspectedSha256)) return State.UNKNOWN;

        int present = 0;
        for (State scope : new State[]{exif, xmp, iptc, other}) {
            if (scope == null || scope == State.UNKNOWN) return State.UNKNOWN;
            if (scope == State.PRESENT) present++;
        }
        // Multiple fix sources require reconciliation outside this advisory check.
        if (present > 1) return State.UNKNOWN;
        return present == 1 ? State.PRESENT : State.ABSENT;
    }
}
