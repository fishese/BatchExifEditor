package cc.fishese.photometadataeditor;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import org.junit.Test;
import static org.junit.Assert.*;

public class JpegFrameDimensionsTest {
    private static byte[] jpeg(boolean duplicate, int width, int height) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream(); out.write(new byte[]{(byte) 255, (byte) 216});
        byte[] frame = {(byte) 255, (byte) 192, 0, 11, 8, (byte) (height >> 8), (byte) height, (byte) (width >> 8), (byte) width, 1, 1, 0x11, 0};
        out.write(frame); if (duplicate) out.write(frame); out.write(new byte[]{(byte) 255, (byte) 218}); return out.toByteArray();
    }
    @Test public void readsEncodedFrameRatherThanExifTags() throws Exception {
        JpegFrameDimensions.Result result = JpegFrameDimensions.inspect(new ByteArrayInputStream(jpeg(false, 4000, 3000)));
        assertEquals(4000, result.width); assertEquals(3000, result.height);
    }
    @Test public void refusesMissingAmbiguousOrInvalidFrames() throws Exception {
        assertThrows(IOException.class, () -> JpegFrameDimensions.inspect(new ByteArrayInputStream(jpeg(true, 4000, 3000))));
        assertThrows(IOException.class, () -> JpegFrameDimensions.inspect(new ByteArrayInputStream(jpeg(false, 0, 3000))));
        assertThrows(IOException.class, () -> JpegFrameDimensions.inspect(new ByteArrayInputStream(new byte[]{(byte) 255, (byte) 216, (byte) 255, (byte) 218})));
    }
}
