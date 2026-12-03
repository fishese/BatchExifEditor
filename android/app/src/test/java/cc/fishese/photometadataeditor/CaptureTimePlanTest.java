package cc.fishese.photometadataeditor;

import org.junit.Test;
import static org.junit.Assert.*;

public class CaptureTimePlanTest {
    @Test public void subtractsCameraErrorAcrossMidnightAndPreservesPrecision() {
        CaptureTimePlan plan = CaptureTimePlan.create("2024:03:01 00:00:05", "123456789", 10, "Asia/Hong_Kong", true, null);
        assertEquals("2024:02:29 23:59:55", plan.corrected);
        assertEquals("123456789", plan.subseconds);
        assertEquals("+08:00", plan.offset);
        assertEquals(java.time.Instant.parse("2024-02-29T15:59:55.123Z").toEpochMilli(), plan.epochMillis);
    }
    @Test public void requiresARealOffsetChoiceForTheCorrectedDate() {
        assertThrows(IllegalArgumentException.class, () -> CaptureTimePlan.create("2024:03:10 02:30:00", null, 0, "America/Los_Angeles", true, null));
        assertThrows(IllegalArgumentException.class, () -> CaptureTimePlan.create("2024:11:03 01:30:00", null, 0, "America/Los_Angeles", true, null));
        CaptureTimePlan first = CaptureTimePlan.create("2024:11:03 01:30:00", null, 0, "America/Los_Angeles", true, -420);
        CaptureTimePlan second = CaptureTimePlan.create("2024:11:03 01:30:00", null, 0, "America/Los_Angeles", true, -480);
        assertEquals("-07:00", first.offset);
        assertEquals("-08:00", second.offset);
        assertEquals(3600000L, second.epochMillis - first.epochMillis);
        assertThrows(IllegalArgumentException.class, () -> CaptureTimePlan.create("2024:11:03 01:30:00", null, 0, "America/Los_Angeles", true, 0));
    }
    @Test public void rejectsUnconfirmedAndInvalidInputsAndSupportsNegativeCorrection() {
        assertThrows(IllegalArgumentException.class, () -> CaptureTimePlan.create("2024:02:30 10:00:00", null, 0, "Asia/Hong_Kong", true, null));
        assertThrows(IllegalArgumentException.class, () -> CaptureTimePlan.create("2024:01:01 10:00:00", null, 0, "Asia/Hong_Kong", false, null));
        assertThrows(IllegalArgumentException.class, () -> CaptureTimePlan.create("2024:01:01 10:00:00", "1234567890", 0, "Asia/Hong_Kong", true, null));
        assertEquals("2024:01:01 10:00:10", CaptureTimePlan.create("2024:01:01 10:00:00", null, -10, "Asia/Hong_Kong", true, null).corrected);
    }
    @Test public void appliesRelativeDiveDayAndResidualClockErrorInOnePlan() {
        long cameraError = -784L * 86_400L + 37L;
        CaptureTimePlan plan = CaptureTimePlan.create("2024:01:01 09:10:00", "123456789", cameraError, "Asia/Singapore", true, 480);
        assertEquals("2026:02:23 09:09:23", plan.corrected);
        assertEquals("123456789", plan.subseconds);
        assertEquals("+08:00", plan.offset);
        assertEquals(java.time.Instant.parse("2026-02-23T01:09:23.123Z").toEpochMilli(), plan.epochMillis);
    }
}
