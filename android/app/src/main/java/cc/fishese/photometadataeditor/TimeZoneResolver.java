package cc.fishese.photometadataeditor;

import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;

/** Exact wall-time candidates; callers must separately confirm the zone. */
final class TimeZoneResolver {
    static final class Candidate {
        final long epochMillis; final int offsetMinutes;
        Candidate(long epochMillis, int offsetMinutes) { this.epochMillis = epochMillis; this.offsetMinutes = offsetMinutes; }
    }
    static List<Candidate> resolve(String wallTime, String zoneName) {
        LocalDateTime wall = LocalDateTime.parse(wallTime);
        ZoneId zone = ZoneId.of(zoneName);
        List<Candidate> result = new ArrayList<>();
        for (ZoneOffset offset : zone.getRules().getValidOffsets(wall)) {
            int seconds = offset.getTotalSeconds();
            if (seconds % 60 != 0) throw new IllegalArgumentException("Sub-minute historical offsets are unsupported");
            result.add(new Candidate(wall.toInstant(offset).toEpochMilli(), seconds / 60));
        }
        result.sort((a, b) -> Long.compare(a.epochMillis, b.epochMillis));
        return result;
    }
}
