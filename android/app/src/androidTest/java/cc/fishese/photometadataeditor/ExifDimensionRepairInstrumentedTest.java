package cc.fishese.photometadataeditor;

import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;
import org.junit.Test;
import org.junit.runner.RunWith;
import static org.junit.Assert.*;

@RunWith(AndroidJUnit4.class)
public class ExifDimensionRepairInstrumentedTest {
    private static byte[] fixture(boolean little, int width, int height, int widthFormat) throws Exception {
        ByteBuffer tiff = ByteBuffer.allocate(68).order(little ? ByteOrder.LITTLE_ENDIAN : ByteOrder.BIG_ENDIAN);
        tiff.put((byte) (little ? 'I' : 'M')).put((byte) (little ? 'I' : 'M')).putShort((short) 42).putInt(8).putShort((short) 2);
        entry(tiff, 0x100, widthFormat, width); entry(tiff, 0x101, 4, height); tiff.putInt(38).putShort((short) 2);
        entry(tiff, 0x100, 3, 16); entry(tiff, 0x101, 3, 12); tiff.putInt(0);
        ByteArrayOutputStream out = new ByteArrayOutputStream(); out.write(new byte[]{(byte) 255, (byte) 216, (byte) 255, (byte) 225});
        int length = tiff.capacity() + 8; out.write(length >> 8); out.write(length & 255); out.write(new byte[]{'E', 'x', 'i', 'f', 0, 0}); out.write(tiff.array()); out.write(new byte[]{(byte) 255, (byte) 218}); return out.toByteArray();
    }
    private static void entry(ByteBuffer out, int tag, int format, int value) {
        out.putShort((short) tag).putShort((short) format).putInt(1);
        if (format == 3) out.putShort((short) value).putShort((short) 0); else out.putInt(value);
    }
    private static byte[] withoutMainDimensions() throws Exception {
        ByteBuffer tiff = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN);
        tiff.put((byte) 'I').put((byte) 'I').putShort((short) 42).putInt(8).putShort((short) 0).putInt(14).putShort((short) 2);
        entry(tiff, 0x100, 3, 16); entry(tiff, 0x101, 3, 12); tiff.putInt(0);
        ByteArrayOutputStream out = new ByteArrayOutputStream(); out.write(new byte[]{(byte) 255, (byte) 216, (byte) 255, (byte) 225});
        int length = tiff.capacity() + 8; out.write(length >> 8); out.write(length & 255); out.write(new byte[]{'E', 'x', 'i', 'f', 0, 0}); out.write(tiff.array()); out.write(new byte[]{(byte) 255, (byte) 218}); return out.toByteArray();
    }
    @Test public void changesOnlyTheTwoVerifiedIfd0ValuesInEitherByteOrder() throws Exception {
        Path cache = InstrumentationRegistry.getInstrumentation().getTargetContext().getCacheDir().toPath();
        for (boolean little : new boolean[]{true, false}) {
            Path staged = cache.resolve("pme-xmp-output-" + UUID.randomUUID().toString().replace("-", "") + ".jpg");
            byte[] before = fixture(little, 100, 200, 3), target = fixture(little, 103, 205, 3); Files.write(staged, before);
            try {
                ExifIfd0Dimensions.Result original = ExifIfd0Dimensions.read(new ByteArrayInputStream(target));
                ExifIfd0Dimensions.Result current = ExifIfd0Dimensions.read(new ByteArrayInputStream(before));
                ExifDimensionRepairExperiment.repair(cache, staged, original, new JpegFrameDimensions.Result(100, 200)); byte[] after = Files.readAllBytes(staged);
                assertArrayEquals(target, after);
                for (int i = 0; i < before.length; i++) {
                    boolean dimensionByte = i >= current.widthOffset && i < current.widthOffset + 2 || i >= current.heightOffset && i < current.heightOffset + 4;
                    if (!dimensionByte) assertEquals(before[i], after[i]);
                }
            } finally { Files.deleteIfExists(staged); }
        }
    }
    @Test public void refusesChangedDimensionTypesWithoutChangingTheStage() throws Exception {
        Path cache = InstrumentationRegistry.getInstrumentation().getTargetContext().getCacheDir().toPath();
        Path staged = cache.resolve("pme-xmp-output-" + UUID.randomUUID().toString().replace("-", "") + ".jpg");
        byte[] before = fixture(true, 100, 200, 3); Files.write(staged, before);
        try {
            ExifIfd0Dimensions.Result differentType = ExifIfd0Dimensions.read(new ByteArrayInputStream(fixture(true, 103, 205, 4)));
            assertThrows(IOException.class, () -> ExifDimensionRepairExperiment.repair(cache, staged, differentType, new JpegFrameDimensions.Result(100, 200)));
            assertArrayEquals(before, Files.readAllBytes(staged));
        } finally { Files.deleteIfExists(staged); }
    }
    @Test public void acceptsOnlyNewDimensionsMatchingTheEncodedFrame() throws Exception {
        Path cache = InstrumentationRegistry.getInstrumentation().getTargetContext().getCacheDir().toPath();
        Path staged = cache.resolve("pme-xmp-output-" + UUID.randomUUID().toString().replace("-", "") + ".jpg");
        byte[] before = fixture(true, 100, 200, 3); Files.write(staged, before);
        try {
            ExifIfd0Dimensions.Result absent = ExifIfd0Dimensions.read(new ByteArrayInputStream(withoutMainDimensions()));
            assertThrows(IOException.class, () -> ExifDimensionRepairExperiment.repair(cache, staged, absent, new JpegFrameDimensions.Result(101, 200)));
            assertArrayEquals(before, Files.readAllBytes(staged));
            ExifDimensionRepairExperiment.repair(cache, staged, absent, new JpegFrameDimensions.Result(100, 200));
            assertArrayEquals(before, Files.readAllBytes(staged));
        } finally { Files.deleteIfExists(staged); }
    }
}
