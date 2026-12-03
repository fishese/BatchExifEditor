package cc.fishese.photometadataeditor;

import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.format.ResolverStyle;
import java.util.List;
import java.util.Locale;

/** Calculates a proposed capture time from a separately verified original. */
final class CaptureTimePlan {
    private static final DateTimeFormatter EXIF = DateTimeFormatter.ofPattern("uuuu:MM:dd HH:mm:ss", Locale.ROOT)
        .withResolverStyle(ResolverStyle.STRICT);

    final String original, corrected, subseconds, zone, offset;
    final long epochMillis, cameraErrorSeconds;

    private CaptureTimePlan(String original, String corrected, String subseconds, String zone, String offset, long epochMillis, long cameraErrorSeconds) {
        this.original = original;
        this.corrected = corrected;
        this.subseconds = subseconds;
        this.zone = zone;
        this.offset = offset;
        this.epochMillis = epochMillis;
        this.cameraErrorSeconds = cameraErrorSeconds;
    }

    static CaptureTimePlan create(String original, String subseconds, long cameraErrorSeconds,
                                  String zone, boolean zoneConfirmed, Integer selectedOffsetMinutes) {
        if (original == null || !original.matches("[0-9]{4}:[0-9]{2}:[0-9]{2} [0-9]{2}:[0-9]{2}:[0-9]{2}"))
            throw new IllegalArgumentException("Original capture time requires review");
        if (subseconds != null && !subseconds.matches("[0-9]{1,9}"))
            throw new IllegalArgumentException("Invalid original subseconds");
        if (zone == null || !zoneConfirmed) throw new IllegalArgumentException("Site timezone must be confirmed");
        LocalDateTime baseline;
        try {
            baseline = LocalDateTime.parse(original, EXIF);
        } catch (java.time.DateTimeException invalid) {
            throw new IllegalArgumentException("Invalid original capture time", invalid);
        }
        if (baseline.getYear() < 1) throw new IllegalArgumentException("Invalid original year");
        LocalDateTime corrected = baseline.minusSeconds(cameraErrorSeconds);
        if (corrected.getYear() < 1 || corrected.getYear() > 9999) throw new IllegalArgumentException("Corrected time out of range");
        ZoneId site = ZoneId.of(zone);
        List<ZoneOffset> offsets = site.getRules().getValidOffsets(corrected);
        if (offsets.isEmpty()) throw new IllegalArgumentException("Corrected time falls in a timezone gap");
        ZoneOffset chosen = null;
        for (ZoneOffset candidate : offsets) {
            int seconds = candidate.getTotalSeconds();
            if (seconds % 60 != 0 || Math.abs(seconds) > 14 * 3600)
                throw new IllegalArgumentException("Timezone offset cannot be represented in EXIF");
            if (selectedOffsetMinutes != null && selectedOffsetMinutes == seconds / 60) chosen = candidate;
        }
        if (selectedOffsetMinutes == null && offsets.size() == 1) chosen = offsets.get(0);
        if (chosen == null) throw new IllegalArgumentException("Choose a valid timezone offset");
        int minutes = chosen.getTotalSeconds() / 60;
        String offset = String.format(Locale.ROOT, "%s%02d:%02d", minutes < 0 ? "-" : "+", Math.abs(minutes) / 60, Math.abs(minutes) % 60);
        int nanos = subseconds == null ? 0 : Integer.parseInt((subseconds + "000000000").substring(0, 9));
        long epoch = corrected.withNano(nanos).toInstant(chosen).toEpochMilli();
        return new CaptureTimePlan(original, EXIF.format(corrected), subseconds, site.getId(), offset, epoch, cameraErrorSeconds);
    }
}
