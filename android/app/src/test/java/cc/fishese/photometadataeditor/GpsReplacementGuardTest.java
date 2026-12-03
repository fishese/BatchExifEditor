package cc.fishese.photometadataeditor;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.Test;
import static org.junit.Assert.*;

public class GpsReplacementGuardTest {
    private static ExifTagInventory.Inventory inventory(String... keys) {
        Map<String, ExifTagInventory.Tag> tags = new LinkedHashMap<>();
        for (String key : keys) tags.put(key, new ExifTagInventory.Tag(1, 1, new byte[]{1}));
        return new ExifTagInventory.Inventory(true, true, tags);
    }

    @Test public void allowsCoordinateReplacementAndPreservedCameraDirection() throws Exception {
        ExifTagInventory.Inventory original = inventory("GPS:0000", "GPS:0001", "GPS:0002", "GPS:0003",
            "GPS:0004", "GPS:0010", "GPS:0011", "IFD0:8825", "EXIF:9003", "EXIF:9400");
        Map<String, ExifTagInventory.Tag> before = new LinkedHashMap<>(original.tags);
        GpsReplacementGuard.check(original);
        assertEquals(before, original.tags);
    }

    @Test public void blocksOldAltitudeFixTimeDatumDestinationAndUnknownGpsDetails() {
        for (String key : new String[]{"GPS:0005", "GPS:0006", "GPS:0007", "GPS:001d", "GPS:0012",
                "GPS:0013", "GPS:0014", "GPS:0015", "GPS:0016", "GPS:001f", "GPS:ffff"}) {
            ExifTagInventory.Inventory original = inventory("GPS:0001", "GPS:0002", "GPS:0003", "GPS:0004", key);
            IOException blocked = assertThrows(IOException.class, () -> GpsReplacementGuard.check(original));
            assertTrue(blocked.getMessage().contains(key));
            assertTrue(original.tags.containsKey(key));
            assertArrayEquals(new byte[]{1}, original.tags.get(key).bytes());
        }
    }

    @Test public void permitsAddingCoordinatesWithoutOriginalGpsAndDoesNotConfuseCameraEnvironmentalFields() throws Exception {
        GpsReplacementGuard.check(inventory());
        GpsReplacementGuard.check(inventory("EXIF:9400", "EXIF:9402", "EXIF:9403", "EXIF:9404"));
        assertThrows(IllegalArgumentException.class, () -> GpsReplacementGuard.check(null));
    }
}
