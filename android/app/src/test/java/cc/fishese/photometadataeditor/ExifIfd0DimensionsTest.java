package cc.fishese.photometadataeditor;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import org.junit.Test;
import static org.junit.Assert.*;

public class ExifIfd0DimensionsTest {
    private static byte[] jpeg(boolean little, int nextIfd, int[][] entries) throws Exception {
        ByteBuffer tiff = ByteBuffer.allocate(8 + 2 + entries.length * 12 + 4).order(little ? ByteOrder.LITTLE_ENDIAN : ByteOrder.BIG_ENDIAN);
        tiff.put((byte) (little ? 'I' : 'M')).put((byte) (little ? 'I' : 'M')).putShort((short) 42).putInt(8).putShort((short) entries.length);
        for (int[] entry : entries) {
            tiff.putShort((short) entry[0]).putShort((short) entry[1]).putInt(entry[2]);
            if (entry[1] == 3) tiff.putShort((short) entry[3]).putShort((short) 0); else tiff.putInt(entry[3]);
        }
        tiff.putInt(nextIfd);
        ByteArrayOutputStream out = new ByteArrayOutputStream(); out.write(new byte[]{(byte) 255, (byte) 216, (byte) 255, (byte) 225});
        int length = 2 + 6 + tiff.capacity(); out.write(length >> 8); out.write(length & 255); out.write(new byte[]{'E', 'x', 'i', 'f', 0, 0}); out.write(tiff.array()); out.write(new byte[]{(byte) 255, (byte) 218}); return out.toByteArray();
    }
    @Test public void readsOriginalDimensionsForBothByteOrders() throws Exception {
        for (boolean little : new boolean[]{true, false}) {
            ExifIfd0Dimensions.Result result = ExifIfd0Dimensions.read(new ByteArrayInputStream(jpeg(little, 0, new int[][]{{0x100, 3, 1, 2585}, {0x101, 4, 1, 1791}})));
            assertEquals(Integer.valueOf(2585), result.width); assertEquals(Integer.valueOf(1791), result.height);
        }
    }
    @Test public void missingFieldsRemainMissing() throws Exception {
        ExifIfd0Dimensions.Result result = ExifIfd0Dimensions.read(new ByteArrayInputStream(jpeg(true, 0, new int[][]{})));
        assertNull(result.width); assertNull(result.height);
        ExifIfd0Dimensions.Result noExif = ExifIfd0Dimensions.read(new ByteArrayInputStream(new byte[]{(byte) 255, (byte) 216, (byte) 255, (byte) 218}));
        assertNull(noExif.width); assertNull(noExif.height);
    }
    @Test public void recognizesAValidThumbnailIfdWithoutTreatingItAsSafeToRewrite() throws Exception {
        ByteBuffer tiff = ByteBuffer.allocate(8 + 2 + 12 + 4 + 2 + 4).order(ByteOrder.LITTLE_ENDIAN);
        tiff.put((byte) 'I').put((byte) 'I').putShort((short) 42).putInt(8).putShort((short) 1);
        tiff.putShort((short) 0x100).putShort((short) 3).putInt(1).putShort((short) 100).putShort((short) 0);
        tiff.putInt(26).putShort((short) 0).putInt(0);
        ByteArrayOutputStream out = new ByteArrayOutputStream(); out.write(new byte[]{(byte) 255, (byte) 216, (byte) 255, (byte) 225});
        int size = tiff.capacity() + 8; out.write(size >> 8); out.write(size & 255); out.write(new byte[]{'E', 'x', 'i', 'f', 0, 0}); out.write(tiff.array()); out.write(new byte[]{(byte) 255, (byte) 218});
        ExifIfd0Dimensions.Result result = ExifIfd0Dimensions.read(new ByteArrayInputStream(out.toByteArray()));
        assertTrue(result.thumbnailIfd); assertEquals(Integer.valueOf(100), result.width); assertNull(result.height);
    }
    @Test public void rejectsAmbiguousOrUnsupportedDimensionsAndThumbnailIfd() throws Exception {
        for (int[][] entries : new int[][][]{{{0x100, 3, 1, 4}, {0x100, 3, 1, 5}}, {{0x100, 2, 1, 4}}, {{0x101, 3, 2, 4}}, {{0x100, 4, 1, 0}}}) {
            assertThrows(IOException.class, () -> ExifIfd0Dimensions.read(new ByteArrayInputStream(jpeg(true, 0, entries))));
        }
        assertThrows(IOException.class, () -> ExifIfd0Dimensions.read(new ByteArrayInputStream(jpeg(true, 1, new int[][]{}))));
        byte[] complete = jpeg(true, 0, new int[][]{{0x100, 3, 1, 4}});
        assertThrows(IOException.class, () -> ExifIfd0Dimensions.read(new ByteArrayInputStream(java.util.Arrays.copyOf(complete, complete.length - 5))));
    }
}
