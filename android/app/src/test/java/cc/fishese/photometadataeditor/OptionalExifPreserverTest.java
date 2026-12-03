package cc.fishese.photometadataeditor;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import static org.junit.Assert.*;

public class OptionalExifPreserverTest {
    @Rule public TemporaryFolder temporary = new TemporaryFolder();
    private static void entry(ByteBuffer b, int tag, int type, int count, int value) {
        b.putShort((short) tag).putShort((short) type).putInt(count);
        if (type == 3 && count == 1) b.putShort((short) value).putShort((short) 0); else b.putInt(value);
    }
    private static byte[] payload(boolean little, boolean includeFields, boolean includeInterop) throws Exception {
        ByteBuffer b = ByteBuffer.allocate(800).order(little ? ByteOrder.LITTLE_ENDIAN : ByteOrder.BIG_ENDIAN);
        b.put((byte) (little ? 'I' : 'M')).put((byte) (little ? 'I' : 'M')).putShort((short) 42).putInt(8);
        b.position(8); b.putShort((short) (includeFields ? 3 : 2));
        entry(b, 0x100, 3, 1, 4000); if (includeFields) entry(b, 0x4746, 3, 1, 7); entry(b, 0x8769, 4, 1, 128); b.putInt(400);
        b.position(128); b.putShort((short) ((includeFields ? 4 : 0) + (includeInterop ? 1 : 0) + 1));
        entry(b, 0x927c, 7, 6, 500);
        if (includeFields) {
            entry(b, 0x9400, 10, 1, 600); entry(b, 0x9402, 5, 1, 608);
            entry(b, 0x9403, 10, 1, 616); entry(b, 0x9404, 5, 1, 624);
        }
        if (includeInterop) entry(b, 0xa005, 4, 1, 300);
        b.putInt(0);
        if (includeInterop) {
            b.position(300); b.putShort((short) (includeFields ? 2 : 1));
            b.putShort((short) 1).putShort((short) 2).putInt(4).put(new byte[]{'R', '9', '8', 0});
            if (includeFields) b.putShort((short) 2).putShort((short) 7).putInt(4).put(new byte[]{'0', '1', '0', '0'});
            b.putInt(0);
        }
        b.position(400); b.putShort((short) 2); entry(b, 0x201, 4, 1, 700); entry(b, 0x202, 4, 1, 3); b.putInt(0);
        b.position(500); b.put(new byte[]{1, 2, 3, 4, 5, 6});
        for (int i = 0; i < 4; i++) { b.position(600 + i * 8); b.putInt(100 + i).putInt(10); }
        b.position(700); b.put(new byte[]{7, 8, 9});
        ByteArrayOutputStream out = new ByteArrayOutputStream(); out.write(new byte[]{'E', 'x', 'i', 'f', 0, 0}); out.write(b.array()); return out.toByteArray();
    }
    private static byte[] jpeg(byte[] payload) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream(); int size = payload.length + 2;
        out.write(new byte[]{(byte) 255, (byte) 216, (byte) 255, (byte) 225}); out.write(size >> 8); out.write(size); out.write(payload);
        out.write(new byte[]{(byte) 255, (byte) 218}); return out.toByteArray();
    }
    private static ExifTagInventory.Inventory inspect(byte[] payload) throws Exception { return ExifTagInventory.inspect(new ByteArrayInputStream(jpeg(payload))); }
    @Test public void restoresExactFieldsWithoutChangingOtherTagsOrThumbnail() throws Exception {
        for (boolean little : new boolean[]{true, false}) {
            byte[] original = payload(little, true, true), current = payload(little, false, true);
            ExifTagInventory.Inventory before = inspect(original), after = inspect(current);
            byte[] repaired = OptionalExifPreserver.preservePayload(current, before, after);
            assertNotNull(repaired);
            ExifTagInventory.Inventory result = inspect(repaired);
            assertTrue(ExifTagInventory.unexpected(before, result, new JpegFrameDimensions.Result(4000, 3000)).isEmpty());
            assertNull(OptionalExifPreserver.preservePayload(repaired, before, result));
        }
    }
    @Test public void createsMissingInteropDirectoryAndKeepsOriginalTags() throws Exception {
        byte[] original = payload(true, true, true), current = payload(true, false, false);
        ExifTagInventory.Inventory before = inspect(original), after = inspect(current);
        byte[] repaired = OptionalExifPreserver.preservePayload(current, before, after);
        ExifTagInventory.Inventory result = inspect(repaired);
        assertTrue(before.tags.get("INTEROP:0002").same(result.tags.get("INTEROP:0002")));
        assertTrue("An unrelated missing interop tag still requires review", ExifTagInventory.unexpected(before, result, new JpegFrameDimensions.Result(4000, 3000)).contains("INTEROP:0001"));
    }
    @Test public void restoresAnEntireDroppedInteropDirectoryWhenItOnlyContainsVersion() throws Exception {
        byte[] original = payload(true, true, true), current = payload(true, false, false);
        ByteBuffer editor = ByteBuffer.wrap(original).order(ByteOrder.LITTLE_ENDIAN);
        int ifd = 6 + 300;
        byte[] version = java.util.Arrays.copyOfRange(original, ifd + 14, ifd + 26);
        editor.position(ifd); editor.putShort((short) 1).put(version).putInt(0);
        ExifTagInventory.Inventory before = inspect(original), after = inspect(current);
        ExifLossWarnings.Result dropped = ExifLossWarnings.classify(before, after, new JpegFrameDimensions.Result(4000, 3000));
        assertTrue(dropped.unexpected.contains("EXIF:a005"));
        assertTrue(dropped.warnings.contains("Interoperability version"));
        byte[] repaired = OptionalExifPreserver.preservePayload(current, before, after);
        assertTrue(ExifTagInventory.unexpected(before, inspect(repaired), new JpegFrameDimensions.Result(4000, 3000)).isEmpty());
    }
    @Test public void oversizedExifAndDifferentByteOrderRemainUnmodified() throws Exception {
        byte[] original = payload(true, true, true), current = payload(true, false, true);
        byte[] big = java.util.Arrays.copyOf(current, 65533);
        assertNull(OptionalExifPreserver.preservePayload(big, inspect(original), inspect(current)));
        assertNull(OptionalExifPreserver.preservePayload(current, inspect(original), inspect(payload(false, false, true))));
    }
    @Test public void unsupportedFieldIsLeftForWarningWhileOthersArePreserved() throws Exception {
        byte[] original = payload(true, true, true), current = payload(true, false, true);
        ExifTagInventory.Inventory before = inspect(original), after = inspect(current);
        java.util.Map<String, ExifTagInventory.Tag> changed = new java.util.TreeMap<>(before.tags);
        changed.put("EXIF:9400", new ExifTagInventory.Tag(3, 1, new byte[]{42, 0}));
        ExifTagInventory.Inventory unsupported = new ExifTagInventory.Inventory(true, true, changed);
        byte[] repaired = OptionalExifPreserver.preservePayload(current, unsupported, after);
        ExifTagInventory.Inventory result = inspect(repaired);
        assertFalse(result.tags.containsKey("EXIF:9400"));
        assertTrue(before.tags.get("EXIF:9403").same(result.tags.get("EXIF:9403")));
        assertEquals(java.util.Collections.singletonList("Ambient temperature"), ExifLossWarnings.classify(unsupported, result, new JpegFrameDimensions.Result(4000, 3000)).warnings);
    }
    @Test public void existingDifferentValueIsNeverReplaced() throws Exception {
        byte[] original = payload(true, true, true), current = payload(true, true, true);
        // Change the rating's inline value in the current TIFF.
        current[6 + 8 + 2 + 12 + 8] = 9;
        ExifTagInventory.Inventory before = inspect(original), after = inspect(current);
        assertNull(OptionalExifPreserver.preservePayload(current, before, after));
        assertTrue(ExifTagInventory.unexpected(before, after, new JpegFrameDimensions.Result(4000, 3000)).contains("IFD0:4746"));
    }
    @Test public void candidateDoesNotChangeDraftAndNeverOverwritesExistingFile() throws Exception {
        Path directory = temporary.newFolder("preserve").toPath(); String id = "0123456789abcdef0123456789abcdef";
        Path reference = directory.resolve(id + ".reference.jpg"), draft = directory.resolve(id + ".description.jpg");
        byte[] original = jpeg(payload(true, true, true)), current = jpeg(payload(true, false, true));
        Files.write(reference, original); Files.write(draft, current);
        Path candidate = OptionalExifPreserver.createCandidate(directory, reference, draft, id);
        assertNotNull(candidate); assertArrayEquals(current, Files.readAllBytes(draft));
        assertTrue(ExifTagInventory.unexpected(inspect(payload(true, true, true)),
            ExifTagInventory.inspect(new ByteArrayInputStream(Files.readAllBytes(candidate))), new JpegFrameDimensions.Result(4000, 3000)).isEmpty());
        byte[] created = Files.readAllBytes(candidate);
        assertThrows(java.nio.file.FileAlreadyExistsException.class, () -> OptionalExifPreserver.createCandidate(directory, reference, draft, id));
        assertArrayEquals(created, Files.readAllBytes(candidate)); assertArrayEquals(current, Files.readAllBytes(draft));
    }

    private static final int WIDTH = 0x0100, HEIGHT = 0x0101, SHORT = 3, LONG = 4;
    private static final JpegFrameDimensions.Result FRAME = new JpegFrameDimensions.Result(32, 24);
    private static final String ID = "0123456789abcdef0123456789abcdef";

    private static byte[] dimensionJpeg(boolean little, boolean orientation, int[]... dimensions) throws Exception {
        ByteBuffer tiff = ByteBuffer.allocate(200).order(little ? ByteOrder.LITTLE_ENDIAN : ByteOrder.BIG_ENDIAN);
        tiff.put((byte) (little ? 'I' : 'M')).put((byte) (little ? 'I' : 'M')).putShort((short) 42).putInt(8);
        tiff.putShort((short) (dimensions.length + (orientation ? 1 : 0)));
        for (int[] dimension : dimensions) entry(tiff, dimension[0], dimension[1], dimension[2], dimension[3]);
        if (orientation) entry(tiff, 0x0112, SHORT, 1, 6);
        tiff.putInt(100);
        tiff.position(100);
        tiff.putShort((short) 4);
        entry(tiff, WIDTH, SHORT, 1, 8);
        entry(tiff, HEIGHT, SHORT, 1, 6);
        entry(tiff, 0x0201, LONG, 1, 180);
        entry(tiff, 0x0202, LONG, 1, 3);
        tiff.putInt(0);
        tiff.position(180);
        tiff.put(new byte[]{7, 8, 9});
        ByteArrayOutputStream payload = new ByteArrayOutputStream();
        payload.write(new byte[]{'E', 'x', 'i', 'f', 0, 0});
        payload.write(tiff.array());
        byte[] header = jpeg(payload.toByteArray());
        ByteArrayOutputStream photo = new ByteArrayOutputStream();
        photo.write(header, 0, header.length - 2);
        photo.write(new byte[]{(byte) 255, (byte) 192, 0, 11, 8, 0, 24, 0, 32, 1, 1, 17, 0});
        photo.write(new byte[]{(byte) 255, (byte) 218, 0, 8, 1, 1, 0, 0, 63, 0, 5, (byte) 255, (byte) 217, 42});
        return photo.toByteArray();
    }

    private static int[] dimension(int tag, int format, int value) { return new int[]{tag, format, 1, value}; }

    private static final class DraftCopies {
        final Path directory, reference, staged;
        final byte[] before, after;

        DraftCopies(Path directory, byte[] before, byte[] after) throws IOException {
            this.directory = directory;
            this.before = before;
            this.after = after;
            reference = Files.write(directory.resolve(ID + ".reference.jpg"), before);
            staged = Files.write(directory.resolve(ID + ".description.jpg"), after);
        }

        Path candidate() throws Exception { return OptionalExifPreserver.createCandidate(directory, reference, staged, ID); }

        void assertCopiesUnchanged() throws IOException {
            assertArrayEquals(before, Files.readAllBytes(reference));
            assertArrayEquals(after, Files.readAllBytes(staged));
        }
    }

    private static java.util.List<String> unexpectedDimensions(byte[] before, byte[] after) throws IOException {
        return ExifTagInventory.unexpected(ExifTagInventory.inspect(new ByteArrayInputStream(before)),
            ExifTagInventory.inspect(new ByteArrayInputStream(after)), FRAME);
    }

    @Test public void restoresExactDimensionTypesAndValuesInBothByteOrdersWithoutChangingThumbnailOrImage() throws Exception {
        for (boolean little : new boolean[]{true, false}) {
            byte[] original = dimensionJpeg(little, true, dimension(WIDTH, SHORT, 100), dimension(HEIGHT, LONG, 70000));
            byte[] normalized = dimensionJpeg(little, true, dimension(WIDTH, LONG, 32), dimension(HEIGHT, SHORT, 24));
            DraftCopies copies = new DraftCopies(temporary.newFolder().toPath(), original, normalized);
            assertArrayEquals(original, Files.readAllBytes(copies.candidate()));
            copies.assertCopiesUnchanged();
        }
    }

    @Test public void keepsCorrectAddedDimensionsWhenOneOrBothWereAbsent() throws Exception {
        int[] oldWidth = dimension(WIDTH, SHORT, 32);
        int[] addedHeight = dimension(HEIGHT, LONG, 24);
        byte[] normalized = dimensionJpeg(true, true, dimension(WIDTH, LONG, 32), addedHeight);
        byte[] oneMissing = dimensionJpeg(true, true, oldWidth);
        DraftCopies copies = new DraftCopies(temporary.newFolder().toPath(), oneMissing, normalized);
        byte[] repaired = Files.readAllBytes(copies.candidate());
        assertArrayEquals(dimensionJpeg(true, true, oldWidth, addedHeight), repaired);
        assertTrue(unexpectedDimensions(oneMissing, repaired).isEmpty());
        copies.assertCopiesUnchanged();

        byte[] bothMissing = dimensionJpeg(true, true);
        DraftCopies noOriginalDimensions = new DraftCopies(temporary.newFolder().toPath(), bothMissing, normalized);
        assertNull(noOriginalDimensions.candidate());
        assertTrue(unexpectedDimensions(bothMissing, normalized).isEmpty());
        noOriginalDimensions.assertCopiesUnchanged();
    }

    @Test public void absentMalformedOrUnexplainedChangesStillRequireReview() throws Exception {
        byte[] original = dimensionJpeg(true, true, dimension(WIDTH, SHORT, 100));
        for (byte[] unsupported : new byte[][]{
                dimensionJpeg(true, true), dimensionJpeg(true, true, dimension(WIDTH, LONG, 99)),
                dimensionJpeg(true, true, dimension(WIDTH, LONG, 0))}) {
            DraftCopies copies = new DraftCopies(temporary.newFolder().toPath(), original, unsupported);
            assertNull(copies.candidate());
            assertEquals(java.util.Collections.singletonList("IFD0:0100"), unexpectedDimensions(original, unsupported));
            copies.assertCopiesUnchanged();
        }
        byte[] normalized = dimensionJpeg(true, true, dimension(WIDTH, LONG, 32));
        byte[] malformed = dimensionJpeg(true, true, new int[]{WIDTH, SHORT, 2, 100});
        byte[] duplicate = dimensionJpeg(true, true, dimension(WIDTH, SHORT, 100), dimension(WIDTH, SHORT, 101));
        for (byte[] unsupported : new byte[][]{malformed, duplicate}) {
            DraftCopies copies = new DraftCopies(temporary.newFolder().toPath(), unsupported, normalized);
            assertThrows(IOException.class, copies::candidate);
            assertFalse(Files.exists(copies.directory.resolve(ID + ".preserve.partial")));
            copies.assertCopiesUnchanged();
        }
    }

    @Test public void dimensionRepairDoesNotHideAnUnrelatedTagRemovalOrWrongAddedDimension() throws Exception {
        byte[] original = dimensionJpeg(true, true, dimension(WIDTH, SHORT, 100));
        byte[] normalized = dimensionJpeg(true, false, dimension(WIDTH, LONG, 32), dimension(HEIGHT, LONG, 25));
        DraftCopies copies = new DraftCopies(temporary.newFolder().toPath(), original, normalized);
        assertEquals(java.util.Arrays.asList("IFD0:0101", "IFD0:0112"), unexpectedDimensions(original, Files.readAllBytes(copies.candidate())));
        copies.assertCopiesUnchanged();
    }
}
