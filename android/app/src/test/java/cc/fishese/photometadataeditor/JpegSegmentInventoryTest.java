package cc.fishese.photometadataeditor;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.junit.Test;
import static org.junit.Assert.*;

public class JpegSegmentInventoryTest {
    private static byte[] jpeg(byte[][] payloads, int[] markers) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream(); out.write(new byte[]{(byte) 255, (byte) 216});
        for (int i = 0; i < payloads.length; i++) { out.write(255); out.write(markers[i]); int length = payloads[i].length + 2; out.write(length >> 8); out.write(length & 255); out.write(payloads[i]); }
        out.write(new byte[]{(byte) 255, (byte) 218}); return out.toByteArray();
    }
    private static List<String> read(byte[] bytes) throws Exception { return JpegSegmentInventory.inspect(new ByteArrayInputStream(bytes)); }
    @Test public void comparesOtherMetadataSegmentsAndIgnoresPlannedXmp() throws Exception {
        byte[] icc = "ICC_PROFILE\0one".getBytes(StandardCharsets.US_ASCII), iptc = "Photoshop 3.0\0data".getBytes(StandardCharsets.US_ASCII);
        byte[] xmp1 = "http://ns.adobe.com/xap/1.0/\0old".getBytes(StandardCharsets.US_ASCII), xmp2 = "http://ns.adobe.com/xap/1.0/\0new".getBytes(StandardCharsets.US_ASCII);
        List<String> before = read(jpeg(new byte[][]{icc, xmp1, iptc}, new int[]{0xe2, 0xe1, 0xed}));
        assertEquals(before, read(jpeg(new byte[][]{icc, xmp2, iptc}, new int[]{0xe2, 0xe1, 0xed})));
        assertNotEquals(before, read(jpeg(new byte[][]{icc, xmp2, "different".getBytes(StandardCharsets.US_ASCII)}, new int[]{0xe2, 0xe1, 0xed})));
        assertNotEquals(before, read(jpeg(new byte[][]{iptc, xmp2, icc}, new int[]{0xed, 0xe1, 0xe2})));
    }
    @Test public void refusesDuplicateOrExtendedXmpAndTruncatedSegments() throws Exception {
        byte[] xmp = "http://ns.adobe.com/xap/1.0/\0x".getBytes(StandardCharsets.US_ASCII), extended = "http://ns.adobe.com/xmp/extension/\0x".getBytes(StandardCharsets.US_ASCII);
        assertThrows(IOException.class, () -> read(jpeg(new byte[][]{xmp, xmp}, new int[]{0xe1, 0xe1})));
        assertThrows(IOException.class, () -> read(jpeg(new byte[][]{extended}, new int[]{0xe1})));
        assertThrows(IOException.class, () -> read(new byte[]{(byte) 255, (byte) 216, (byte) 255, (byte) 226, 0, 8, 1}));
    }
}
