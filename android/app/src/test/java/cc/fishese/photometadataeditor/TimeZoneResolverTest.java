package cc.fishese.photometadataeditor;

import org.junit.Test;
import static org.junit.Assert.*;

public class TimeZoneResolverTest {
    @Test public void reportsGapsAndBothOverlapInstants() {
        assertEquals(0, TimeZoneResolver.resolve("2024-03-10T02:30:00", "America/Los_Angeles").size());
        java.util.List<TimeZoneResolver.Candidate> overlap = TimeZoneResolver.resolve("2024-11-03T01:30:00", "America/Los_Angeles");
        assertEquals(2, overlap.size());
        assertEquals(-420, overlap.get(0).offsetMinutes);
        assertEquals(-480, overlap.get(1).offsetMinutes);
        assertEquals(3600000L, overlap.get(1).epochMillis - overlap.get(0).epochMillis);
    }
    @Test public void resolvesHongKongAndRejectsInvalidZone() {
        assertEquals(480, TimeZoneResolver.resolve("2024-03-10T02:30:00", "Asia/Hong_Kong").get(0).offsetMinutes);
        try { TimeZoneResolver.resolve("2024-01-01T00:00:00", "Not/AZone"); fail("invalid timezone accepted"); }
        catch (java.time.DateTimeException expected) { }
    }
}
