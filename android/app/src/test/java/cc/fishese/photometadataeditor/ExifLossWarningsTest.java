package cc.fishese.photometadataeditor;

import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import org.junit.Test;
import static org.junit.Assert.*;

public class ExifLossWarningsTest {
    private static final JpegFrameDimensions.Result FRAME = new JpegFrameDimensions.Result(4000, 3000);
    private static ExifTagInventory.Tag tag(int value) { return new ExifTagInventory.Tag(3, 1, new byte[]{(byte) value, 0}); }
    private static ExifTagInventory.Inventory inventory(Map<String, ExifTagInventory.Tag> tags) { return new ExifTagInventory.Inventory(true, true, tags); }

    @Test public void identifiesEachApprovedRemovalForWarning() throws Exception {
        Map<String, ExifTagInventory.Tag> before = new HashMap<>();
        for (String key : Arrays.asList("EXIF:9400", "EXIF:9402", "EXIF:9403", "EXIF:9404", "IFD0:4746", "INTEROP:0002")) before.put(key, tag(3));
        ExifLossWarnings.Result result = ExifLossWarnings.classify(inventory(before), inventory(new HashMap<>()), FRAME);
        assertTrue(result.unexpected.isEmpty());
        assertEquals(new HashSet<>(Arrays.asList("Ambient temperature", "Pressure", "Water depth", "Acceleration", "Rating", "Interoperability version")), new HashSet<>(result.warnings));
        assertThrows(UnsupportedOperationException.class, () -> result.warnings.add("other"));
    }

    @Test public void keepsChangedAddedAndOtherRemovedFieldsBlocked() throws Exception {
        Map<String, ExifTagInventory.Tag> before = new HashMap<>(), after = new HashMap<>();
        before.put("EXIF:9400", tag(1)); after.put("EXIF:9400", tag(2));
        before.put("EXIF:9403", tag(3)); after.put("EXIF:9402", tag(4));
        before.put("EXIF:9003", tag(5));
        ExifLossWarnings.Result result = ExifLossWarnings.classify(inventory(before), inventory(after), FRAME);
        assertEquals(Arrays.asList("Water depth"), result.warnings);
        assertEquals(new HashSet<>(Arrays.asList("EXIF:9400", "EXIF:9402", "EXIF:9003")), new HashSet<>(result.unexpected));
        ExifTagInventory.Inventory reordered = new ExifTagInventory.Inventory(true, false, after);
        assertTrue(ExifLossWarnings.classify(inventory(before), reordered, FRAME).unexpected.contains("byte-order"));
    }
}
