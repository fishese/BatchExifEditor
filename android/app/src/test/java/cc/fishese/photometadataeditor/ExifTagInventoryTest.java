package cc.fishese.photometadataeditor;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.List;
import org.junit.Test;
import static org.junit.Assert.*;

public class ExifTagInventoryTest {
    private static void entry(ByteBuffer b, int tag, int format, int value) {
        b.putShort((short) tag).putShort((short) format).putInt(1);
        if (format == 3) b.putShort((short) value).putShort((short) 0); else b.putInt(value);
    }
    private static byte[] jpeg(byte[] tiff) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream(); out.write(new byte[]{(byte) 255, (byte) 216, (byte) 255, (byte) 225});
        int length = 8 + tiff.length; out.write(length >> 8); out.write(length & 255); out.write(new byte[]{'E', 'x', 'i', 'f', 0, 0}); out.write(tiff); out.write(new byte[]{(byte) 255, (byte) 218}); return out.toByteArray();
    }
    private static byte[] photo(Integer width, boolean extra) throws Exception {
        int count = (width == null ? 0 : 1) + (extra ? 1 : 0), childOffset = 8 + 2 + count * 12 + 4;
        ByteBuffer b = ByteBuffer.allocate(childOffset + (extra ? 18 : 0)).order(ByteOrder.LITTLE_ENDIAN);
        b.put((byte) 'I').put((byte) 'I').putShort((short) 42).putInt(8).putShort((short) count);
        if (width != null) entry(b, 0x100, 3, width);
        if (extra) entry(b, 0x8769, 4, childOffset);
        b.putInt(0); if (extra) { b.putShort((short) 1); entry(b, 0x9400, 3, 42); b.putInt(0); }
        return jpeg(b.array());
    }
    private static byte[] thumbnail(int padding, byte value) throws Exception {
        int ifd1 = 14, data = ifd1 + 2 + 24 + 4 + padding;
        ByteBuffer b = ByteBuffer.allocate(data + 3).order(ByteOrder.LITTLE_ENDIAN);
        b.put((byte) 'I').put((byte) 'I').putShort((short) 42).putInt(8).putShort((short) 0).putInt(ifd1);
        b.putShort((short) 2); entry(b, 0x201, 4, data); entry(b, 0x202, 4, 3); b.putInt(0);
        b.position(data); b.put(new byte[]{1, 2, value}); return jpeg(b.array());
    }
    private static ExifTagInventory.Inventory inspect(byte[] bytes) throws Exception { return ExifTagInventory.inspect(new ByteArrayInputStream(bytes)); }
    private static final JpegFrameDimensions.Result FRAME = new JpegFrameDimensions.Result(4000, 3000);
    @Test public void detectsRemovedUnknownTagsAndChangedExistingDimensions() throws Exception {
        ExifTagInventory.Inventory before = inspect(photo(2585, true)), after = inspect(photo(2584, false));
        List<String> differences = ExifTagInventory.unexpected(before, after, FRAME);
        assertTrue(differences.contains("IFD0:0100")); assertTrue(differences.contains("EXIF:9400"));
    }
    @Test public void acceptsOnlyCorrectNewDimensions() throws Exception {
        ExifTagInventory.Inventory before = inspect(photo(null, true));
        assertTrue(ExifTagInventory.unexpected(before, inspect(photo(4000, true)), FRAME).isEmpty());
        assertTrue(ExifTagInventory.unexpected(before, inspect(photo(3999, true)), FRAME).contains("IFD0:0100"));
    }
    @Test public void thumbnailRelocationRequiresIdenticalReferencedBytes() throws Exception {
        ExifTagInventory.Inventory before = inspect(thumbnail(0, (byte) 3));
        assertTrue(ExifTagInventory.unexpected(before, inspect(thumbnail(5, (byte) 3)), FRAME).isEmpty());
        assertTrue(ExifTagInventory.unexpected(before, inspect(thumbnail(5, (byte) 4)), FRAME).contains("IFD1:thumbnail-bytes"));
    }
    @Test public void rejectsInvalidOffsetsAndDuplicateTags() throws Exception {
        byte[] truncated = photo(4000, true); assertThrows(IOException.class, () -> inspect(java.util.Arrays.copyOf(truncated, truncated.length - 8)));
        ByteBuffer b = ByteBuffer.allocate(38).order(ByteOrder.LITTLE_ENDIAN);
        b.put((byte) 'I').put((byte) 'I').putShort((short) 42).putInt(8).putShort((short) 2); entry(b, 0x100, 3, 1); entry(b, 0x100, 3, 2); b.putInt(0);
        assertThrows(IOException.class, () -> inspect(jpeg(b.array())));
    }
    @Test public void acceptsOnlyIdenticalFourDigitExifVersionReencoding() throws Exception {
        byte[] version = new byte[]{'0', '2', '3', '1'};
        java.util.Map<String, ExifTagInventory.Tag> prior = new java.util.HashMap<>(), next = new java.util.HashMap<>();
        prior.put("EXIF:9000", new ExifTagInventory.Tag(7, 4, version));
        next.put("EXIF:9000", new ExifTagInventory.Tag(2, 4, version));
        ExifTagInventory.Inventory original = new ExifTagInventory.Inventory(true, true, prior);
        assertTrue(ExifTagInventory.unexpected(original, new ExifTagInventory.Inventory(true, true, next), FRAME).isEmpty());
        next.put("EXIF:9000", new ExifTagInventory.Tag(2, 4, new byte[]{'0', '2', '3', '2'}));
        assertTrue(ExifTagInventory.unexpected(original, new ExifTagInventory.Inventory(true, true, next), FRAME).contains("EXIF:9000"));
        next.put("EXIF:9000", new ExifTagInventory.Tag(2, 3, new byte[]{'0', '2', '3'}));
        assertTrue(ExifTagInventory.unexpected(original, new ExifTagInventory.Inventory(true, true, next), FRAME).contains("EXIF:9000"));
        prior.put("EXIF:9000", new ExifTagInventory.Tag(7, 4, new byte[]{'0', '2', '3', 0}));
        next.put("EXIF:9000", new ExifTagInventory.Tag(2, 4, new byte[]{'0', '2', '3', 0}));
        assertTrue(ExifTagInventory.unexpected(new ExifTagInventory.Inventory(true, true, prior), new ExifTagInventory.Inventory(true, true, next), FRAME).contains("EXIF:9000"));
        prior.clear(); next.clear(); prior.put("EXIF:9001", new ExifTagInventory.Tag(7, 4, version)); next.put("EXIF:9001", new ExifTagInventory.Tag(2, 4, version));
        assertTrue(ExifTagInventory.unexpected(new ExifTagInventory.Inventory(true, true, prior), new ExifTagInventory.Inventory(true, true, next), FRAME).contains("EXIF:9001"));
    }
    @Test public void identifiesOnlyEmptyAsciiDescriptions() {
        assertTrue(new ExifTagInventory.Tag(2, 1, new byte[]{0}).isEmptyAsciiText());
        assertTrue(new ExifTagInventory.Tag(2, 4, new byte[]{' ', '\t', '\n', 0}).isEmptyAsciiText());
        assertFalse(new ExifTagInventory.Tag(2, 2, new byte[]{'A', 0}).isEmptyAsciiText());
        assertFalse(new ExifTagInventory.Tag(2, 2, new byte[]{(byte) 0xff, 0}).isEmptyAsciiText());
        assertFalse(new ExifTagInventory.Tag(7, 1, new byte[]{0}).isEmptyAsciiText());
    }
}
