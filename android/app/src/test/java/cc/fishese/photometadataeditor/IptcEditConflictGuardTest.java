package cc.fishese.photometadataeditor;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;

public class IptcEditConflictGuardTest {
    private static final byte[] PHOTOSHOP = "Photoshop 3.0\0".getBytes(StandardCharsets.US_ASCII);

    @Test public void permitsLocationAndUnrelatedMetadataDuringBothEdits() throws Exception {
        byte[] locationAndKeywords = {0x1c, 2, 90, 0, 1, 'A', 0x1c, 2, 25, (byte) 0x80, 1, 2, 'A', 'B'};
        IptcEditConflictGuard.check(app13(0x0404, locationAndKeywords), true, true);
        IptcEditConflictGuard.check(app13(0x0425, new byte[16]), true, true);
    }

    @Test public void competingIptcFieldsBlockOnlyEditsThatTargetTheirField() throws Exception {
        byte[] caption = app13(0x0404, new byte[]{0x1c, 2, 120, 0, 1, 'A'});
        IptcEditConflictGuard.check(caption, false, true);
        assertEquals("IPTC caption requires review", assertThrows(IOException.class,
            () -> IptcEditConflictGuard.check(caption, true, false)).getMessage());

        for (byte dataset : new byte[]{55, 60, 62, 63}) {
            byte[] time = app13(0x0404, new byte[]{0x1c, 2, dataset, 0, 1, 'A'});
            IptcEditConflictGuard.check(time, true, false);
            assertEquals("IPTC capture time requires review", assertThrows(IOException.class,
                () -> IptcEditConflictGuard.check(time, false, true)).getMessage());
        }
    }

    @Test public void rejectsACompetingPhotoshopCaptionAndAlternateExifOrXmp() {
        assertThrows(IOException.class,
            () -> IptcEditConflictGuard.check(app13(0x03f0, new byte[]{1, 'A'}), true, false));
        for (int id : new int[]{0x0422, 0x0423, 0x0424}) {
            assertThrows(IOException.class, () -> IptcEditConflictGuard.check(app13(id, new byte[0]), false, true));
        }
    }

    @Test public void rejectsUnknownLayoutsAndTruncatedIptcAndResourcePadding() {
        assertThrows(IOException.class, () -> IptcEditConflictGuard.check(new byte[]{1, 2}, true, false));
        byte[] truncatedDataset = app13(0x0404, new byte[]{0x1c, 2, 90, (byte) 0x80, 1, 7, 'A'});
        assertThrows(IOException.class, () -> IptcEditConflictGuard.check(truncatedDataset, true, false));
        byte[] paddedResource = app13(0x0425, new byte[]{1});
        assertThrows(IOException.class,
            () -> IptcEditConflictGuard.check(Arrays.copyOf(paddedResource, paddedResource.length - 1), true, false));
    }

    @Test public void descriptionConflictGuardTreatsKeepAndReplaceGpsConsistentlyForApp13() throws Exception {
        Path root = Files.createTempDirectory("pme-iptc-guard-");
        Path photo = root.resolve("synthetic.jpg");
        try {
            byte[] locationOnly = app13(0x0404, new byte[]{0x1c, 2, 90, 0, 1, 'A'});
            Files.write(photo, jpegWithApp13(locationOnly));
            DescriptionConflictGuard.check(photo, null, false, true, false);
            DescriptionConflictGuard.check(photo, null, false, true, true);

            byte[] competingCaption = app13(0x0404, new byte[]{0x1c, 2, 120, 0, 1, 'A'});
            Files.write(photo, jpegWithApp13(competingCaption));
            assertThrows(IOException.class, () -> DescriptionConflictGuard.check(photo, null, true, false, false));
            DescriptionConflictGuard.check(photo, null, false, true, false);

            Files.write(photo, jpegWithApp13(new byte[]{1, 2, 3, 4}));
            assertThrows(IOException.class, () -> DescriptionConflictGuard.check(photo, null, true, false, false));
        } finally {
            Files.deleteIfExists(photo);
            Files.deleteIfExists(root);
        }
    }

    private static byte[] jpegWithApp13(byte[] app13) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(0xff); out.write(0xd8);
        int length = app13.length + 2;
        out.write(0xff); out.write(0xed); out.write(length >> 8); out.write(length);
        out.write(app13, 0, app13.length);
        out.write(0xff); out.write(0xda);
        return out.toByteArray();
    }

    private static byte[] app13(int id, byte[] data) {
        ByteBuffer out = ByteBuffer.allocate(PHOTOSHOP.length + 12 + data.length + (data.length & 1));
        return out.put(PHOTOSHOP).putInt(0x3842494d).putShort((short) id).put((byte) 1).put((byte) 'n')
            .putInt(data.length).put(data).array();
    }
}
