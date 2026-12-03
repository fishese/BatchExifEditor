package cc.fishese.photometadataeditor;

import androidx.test.ext.junit.runners.AndroidJUnit4;
import org.junit.Test;
import org.junit.runner.RunWith;
import static org.junit.Assert.*;

@RunWith(AndroidJUnit4.class)
public class CaptureTimePlanInstrumentedTest {
    @Test public void calculatesConfirmedLocalTimeOnAndroid() {
        CaptureTimePlan plan = CaptureTimePlan.create("2026:02:24 00:00:05", "001", 10, "Asia/Singapore", true, null);
        assertEquals("2026:02:23 23:59:55", plan.corrected);
        assertEquals("001", plan.subseconds);
        assertEquals("+08:00", plan.offset);
        assertEquals(TimeZoneResolver.resolve("2026-02-23T23:59:55.001", "Asia/Singapore").get(0).epochMillis, plan.epochMillis);
        assertThrows(IllegalArgumentException.class, () -> CaptureTimePlan.create("2024:11:03 01:30:00", null, 0, "America/Los_Angeles", true, null));
    }
}
