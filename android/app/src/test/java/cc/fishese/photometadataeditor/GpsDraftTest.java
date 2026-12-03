package cc.fishese.photometadataeditor;

import org.junit.Test;
import static org.junit.Assert.*;

public class GpsDraftTest {
    @Test public void validatesCoordinatesAndNormalizesNegativeZero() {
        GpsDraft equator = new GpsDraft(-0.0, -0.0);
        assertEquals(0, Double.compare(0.0, equator.latitude));
        assertEquals(0, Double.compare(0.0, equator.longitude));
        new GpsDraft(-90, 180);
        assertThrows(IllegalArgumentException.class, () -> new GpsDraft(90.1, 0));
        assertThrows(IllegalArgumentException.class, () -> new GpsDraft(0, -180.1));
        assertThrows(IllegalArgumentException.class, () -> new GpsDraft(Double.NaN, 0));
        assertThrows(IllegalArgumentException.class, () -> new GpsDraft(0, Double.POSITIVE_INFINITY));
    }
}
