package cc.fishese.photometadataeditor;

import org.junit.Test;
import static org.junit.Assert.*;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;

public class XmpLayoutGuardTest {
    private static byte[] segment(byte[] payload) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream(); out.write(255); out.write(225);
        int size = payload.length + 2; out.write(size >> 8); out.write(size & 255); out.write(payload); return out.toByteArray();
    }
    private static byte[] jpeg(byte[]... segments) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream(); out.write(255); out.write(216);
        for (byte[] segment : segments) out.write(segment); out.write(255); out.write(218); return out.toByteArray();
    }
    @Test public void flagsTiffXmpAndDuplicatePackets() throws Exception {
        byte[] tiff = new byte[] {'E','x','i','f',0,0,'I','I',42,0,8,0,0,0,1,0,(byte)0xbc,2,1,0,1,0,0,0,0,0,0,0,0,0,0,0};
        byte[] app = "http://ns.adobe.com/xap/1.0/\0<xml/>".getBytes(StandardCharsets.US_ASCII);
        assertEquals("header checked", XmpLayoutGuard.inspect(new ByteArrayInputStream(jpeg(segment(app)))));
        assertEquals("needs review", XmpLayoutGuard.inspect(new ByteArrayInputStream(jpeg(segment(tiff), segment(app)))));
        assertEquals("needs review", XmpLayoutGuard.inspect(new ByteArrayInputStream(jpeg(segment(app), segment(app)))));
        assertEquals("needs review", XmpLayoutGuard.inspect(new ByteArrayInputStream(new byte[]{(byte)255,(byte)216,(byte)255,(byte)225,0,8,1})));
    }
    @Test public void flagsExtendedXmpAndDuplicateExif() throws Exception {
        byte[] extended = "http://ns.adobe.com/xmp/extension/\0payload".getBytes(StandardCharsets.US_ASCII);
        byte[] exif = new byte[] {'E','x','i','f',0,0,'I','I',42,0,8,0,0,0,0,0,0,0,0,0};
        assertEquals("needs review", XmpLayoutGuard.inspect(new ByteArrayInputStream(jpeg(segment(extended)))));
        assertEquals("needs review", XmpLayoutGuard.inspect(new ByteArrayInputStream(jpeg(segment(exif), segment(exif)))));
    }
    @Test public void flagsAnEmptyXmpSegmentEvenIfTheMetadataReaderTreatsItAsAbsent() throws Exception {
        byte[] prefix = "http://ns.adobe.com/xap/1.0/\0".getBytes(StandardCharsets.US_ASCII);
        byte[][] suffixes = {new byte[0], {0}, {(byte) 0xef, (byte) 0xbb, (byte) 0xbf},
            {(byte) 0xef, (byte) 0xbb, (byte) 0xbf, 0}};
        for (byte[] suffix : suffixes) {
            ByteArrayOutputStream payload = new ByteArrayOutputStream(); payload.write(prefix); payload.write(suffix);
            assertEquals("needs review", XmpLayoutGuard.inspect(new ByteArrayInputStream(jpeg(segment(payload.toByteArray())))));
        }
        byte[] valid = "http://ns.adobe.com/xap/1.0/\0<xml/>\0".getBytes(StandardCharsets.US_ASCII);
        assertEquals("header checked", XmpLayoutGuard.inspect(new ByteArrayInputStream(jpeg(segment(valid)))));
    }
}
