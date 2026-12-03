package cc.fishese.photometadataeditor;

import static cc.fishese.photometadataeditor.GpsFillMissingEvidence.State.PRESENT;
import static cc.fishese.photometadataeditor.GpsFillMissingEvidence.State.UNKNOWN;
import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.Base64;
import java.util.HexFormat;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public class ExifGpsPresenceTest {
    private static final ByteOrder LITTLE = ByteOrder.LITTLE_ENDIAN;
    private static final int GPS_DIRECTORY = 26;
    private static final byte[] BASELINE_JPEG = Base64.getDecoder().decode(
        "/9j/4AAQSkZJRgABAQAAAQABAAD/2wBDAAgGBgcGBQgHBwcJCQgKDBQNDAsLDBkSEw8UHRof"
        + "Hh0aHBwgJC4nICIsIxwcKDcpLDAxNDQ0Hyc5PTgyPC4zNDL/wAALCAABAAEBAREA/8QAFAAB"
        + "AAAAAAAAAAAAAAAAAAAACP/EABQQAQAAAAAAAAAAAAAAAAAAAAD/2gAIAQEAAD8AP7//2Q==");

    @Rule public TemporaryFolder temp = new TemporaryFolder();

    @Test public void findsExistingLatLongInBothByteOrdersIncludingZero() throws Exception {
        assertEquals(PRESENT, inspect(jpeg(exif(LITTLE, 4, 'S', 12, 1, GPS_DIRECTORY))));
        assertEquals(PRESENT, inspect(jpeg(exif(ByteOrder.BIG_ENDIAN, 4, 'N', 0, 1, GPS_DIRECTORY))));
    }

    @Test public void anEmptyOrPartialDirectoryNeverShowsAbsenceOrACompleteFix() throws Exception {
        assertEquals(UNKNOWN, inspect(jpeg(null)));
        assertEquals(UNKNOWN, inspect(jpeg(exif(LITTLE, 0, 'N', 12, 1, GPS_DIRECTORY))));
        assertEquals(UNKNOWN, inspect(jpeg(exif(LITTLE, 3, 'N', 12, 1, GPS_DIRECTORY))));
    }

    @Test public void malformedPointersReferencesRationalsAndTruncatedFilesStayUnknown() throws Exception {
        assertEquals(UNKNOWN, inspect(jpeg(exif(LITTLE, 4, 'N', 12, 1, 9999))));
        assertEquals(UNKNOWN, inspect(jpeg(exif(LITTLE, 4, 'E', 12, 1, GPS_DIRECTORY))));
        assertEquals(UNKNOWN, inspect(jpeg(exif(LITTLE, 4, 'N', 12, 0, GPS_DIRECTORY))));
        assertEquals(UNKNOWN, inspect(jpeg(exif(LITTLE, 4, 'N', 91, 1, GPS_DIRECTORY))));
        byte[] original = jpeg(exif(LITTLE, 4, 'N', 12, 1, GPS_DIRECTORY));
        assertEquals(UNKNOWN, inspect(Arrays.copyOf(original, 50)));
        assertEquals(UNKNOWN, inspect(Arrays.copyOf(original, original.length - 2)));
    }

    @Test public void completePhotoFingerprintIncludesBytesBeyondTheExifReadBuffer() throws Exception {
        byte[] jpeg = jpeg(exif(LITTLE, 4, 'N', 12, 1, GPS_DIRECTORY));
        byte[] original = Arrays.copyOf(jpeg, jpeg.length + 10_000);
        assertEquals(PRESENT, inspect(original));
        Path copy = temp.newFile().toPath();
        byte[] changed = original.clone();
        changed[changed.length - 1] = 1;
        Files.write(copy, changed);
        assertEquals(UNKNOWN, ExifGpsPresence.inspect(copy, sha256(original)));
        assertEquals(UNKNOWN, ExifGpsPresence.inspect(copy, null));
        assertArrayEquals(changed, Files.readAllBytes(copy));
    }

    @Test public void exifInTheHeaderDoesNotBypassChecksForUnsupportedMetadataAfterTheScan() throws Exception {
        byte[] jpeg = jpeg(exif(LITTLE, 4, 'N', 12, 1, GPS_DIRECTORY));
        byte[] withLateSegment = ByteBuffer.allocate(jpeg.length + 4)
            .put(jpeg, 0, jpeg.length - 2)
            .put(new byte[]{(byte) 0xff, (byte) 0xed, 0, 2})
            .put(jpeg, jpeg.length - 2, 2).array();
        assertEquals(UNKNOWN, inspect(withLateSegment));
    }

    private GpsFillMissingEvidence.State inspect(byte[] bytes) throws Exception {
        Path copy = temp.newFile().toPath();
        Files.write(copy, bytes);
        return ExifGpsPresence.inspect(copy, sha256(bytes));
    }

    private static String sha256(byte[] bytes) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    }

    private static byte[] jpeg(byte[] tiff) throws Exception {
        if (tiff == null) return BASELINE_JPEG.clone();

        ByteArrayOutputStream withExif = new ByteArrayOutputStream();
        withExif.write(BASELINE_JPEG, 0, 2);
        withExif.write(new byte[]{(byte) 0xff, (byte) 0xe1, 0, (byte) (8 + tiff.length), 'E', 'x', 'i', 'f', 0, 0});
        withExif.write(tiff);
        withExif.write(BASELINE_JPEG, 2, BASELINE_JPEG.length - 2);
        return withExif.toByteArray();
    }

    private static byte[] exif(ByteOrder order, int gpsCount, char latitudeRef, int latitude, int latitudeDenominator, int pointer) {
        int latitudeOffset = GPS_DIRECTORY + 2 + gpsCount * 12 + 4;
        ByteBuffer tiff = ByteBuffer.allocate(latitudeOffset + 48).order(order);
        byte orderMarker = (byte) (order == LITTLE ? 'I' : 'M');
        tiff.put(orderMarker).put(orderMarker).putShort((short) 42).putInt(8).putShort((short) 1);
        entry(tiff, 0x8825, 4, 1).putInt(pointer);
        tiff.putInt(0).putShort((short) gpsCount);
        if (gpsCount > 0) entry(tiff, 1, 2, 2).put((byte) latitudeRef).put(new byte[3]);
        if (gpsCount > 1) entry(tiff, 2, 5, 3).putInt(latitudeOffset);
        if (gpsCount > 2) entry(tiff, 3, 2, 2).put((byte) 'E').put(new byte[3]);
        if (gpsCount > 3) entry(tiff, 4, 5, 3).putInt(latitudeOffset + 24);
        tiff.putInt(0);
        angle(tiff, latitude, latitudeDenominator);
        angle(tiff, 0, 1);
        return tiff.array();
    }

    private static ByteBuffer entry(ByteBuffer bytes, int id, int type, int count) {
        return bytes.putShort((short) id).putShort((short) type).putInt(count);
    }

    private static void angle(ByteBuffer bytes, int degrees, int denominator) {
        bytes.putInt(degrees).putInt(denominator).putInt(0).putInt(1).putInt(0).putInt(1);
    }
}
