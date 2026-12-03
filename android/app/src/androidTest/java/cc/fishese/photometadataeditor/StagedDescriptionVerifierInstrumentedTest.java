package cc.fishese.photometadataeditor;

import android.graphics.Bitmap;
import androidx.exifinterface.media.ExifInterface;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.Test;
import org.junit.runner.RunWith;
import static org.junit.Assert.*;

@RunWith(AndroidJUnit4.class)
public class StagedDescriptionVerifierInstrumentedTest {
    private static final String BASE = "<x:xmpmeta xmlns:x='adobe:ns:meta/' xmlns:rdf='http://www.w3.org/1999/02/22-rdf-syntax-ns#' xmlns:dc='http://purl.org/dc/elements/1.1/'><rdf:RDF><rdf:Description><dc:description><rdf:Alt><rdf:li xml:lang='x-default'>old</rdf:li><rdf:li xml:lang='fr'>corail</rdf:li></rdf:Alt></dc:description></rdf:Description></rdf:RDF></x:xmpmeta>";
    @Test public void checksDescriptionImageExifAndOtherSegmentsTogether() throws Exception {
        Path root = Files.createTempDirectory(InstrumentationRegistry.getInstrumentation().getTargetContext().getCacheDir().toPath(), "pme-stage-verify-");
        Path original = root.resolve("original.jpg"), staged = root.resolve("staged.jpg");
        try {
            Bitmap bitmap = Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888); ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            assertTrue(bitmap.compress(Bitmap.CompressFormat.JPEG, 90, bytes)); bitmap.recycle(); Files.write(original, bytes.toByteArray());
            ExifInterface base = new ExifInterface(original.toString()); base.setAttribute(ExifInterface.TAG_XMP, BASE); base.saveAttributes();
            Files.write(original, new byte[]{4, 5, 6}, java.nio.file.StandardOpenOption.APPEND); Files.copy(original, staged);
            assertEquals(StagedDescriptionVerifier.Status.NO_CHANGE, StagedDescriptionVerifier.verify(root, original, staged, "old").status);
            String existing = XmpDescriptionReader.decode(new ExifInterface(staged.toString()).getAttributeBytes(ExifInterface.TAG_XMP));
            XmpDescriptionDraft.Result draft = XmpDescriptionDraft.draft(existing, true, "海龜 🐢");
            ExifInterface editor = new ExifInterface(staged.toString()); editor.setAttribute(ExifInterface.TAG_XMP, draft.packet); editor.saveAttributes();
            StagedDescriptionVerifier.Result verified = StagedDescriptionVerifier.verify(root, original, staged, "海龜 🐢");
            assertEquals(verified.reason, StagedDescriptionVerifier.Status.MATCHES_DRAFT, verified.status);
            byte[] edited = Files.readAllBytes(staged); ByteArrayOutputStream changed = new ByteArrayOutputStream();
            changed.write(edited, 0, 2); changed.write(new byte[]{(byte) 255, (byte) 237, 0, 6, 1, 2, 3, 4}); changed.write(edited, 2, edited.length - 2); Files.write(staged, changed.toByteArray());
            assertEquals(StagedDescriptionVerifier.Status.REQUIRES_REVIEW, StagedDescriptionVerifier.verify(root, original, staged, "海龜 🐢").status);
        } finally { Files.deleteIfExists(staged); Files.deleteIfExists(original); Files.delete(root); }
    }

    private static void segment(ByteArrayOutputStream out, byte[] payload) throws Exception {
        out.write(255); out.write(225); int length = payload.length + 2; out.write(length >> 8); out.write(length & 255); out.write(payload);
    }
    private static byte[] photo(byte[] image, int tag, String xmp) throws Exception {
        boolean hasTag = tag != 0;
        ByteBuffer tiff = ByteBuffer.allocate(hasTag ? 26 : 14).order(ByteOrder.LITTLE_ENDIAN);
        tiff.put((byte) 'I').put((byte) 'I').putShort((short) 42).putInt(8).putShort((short) (hasTag ? 1 : 0));
        if (hasTag) tiff.putShort((short) tag).putShort((short) 3).putInt(1).putShort((short) 3).putShort((short) 0);
        tiff.putInt(0);
        ByteArrayOutputStream exif = new ByteArrayOutputStream(); exif.write(new byte[]{'E','x','i','f',0,0}); exif.write(tiff.array());
        ByteArrayOutputStream packet = new ByteArrayOutputStream(); packet.write("http://ns.adobe.com/xap/1.0/\0".getBytes(StandardCharsets.US_ASCII)); packet.write(xmp.getBytes(StandardCharsets.UTF_8));
        ByteArrayOutputStream out = new ByteArrayOutputStream(); out.write(image, 0, 2); segment(out, exif.toByteArray()); segment(out, packet.toByteArray()); out.write(image, 2, image.length - 2); return out.toByteArray();
    }
    @Test public void reportsApprovedRemovalAndStillRejectsOtherLosses() throws Exception {
        Path root = Files.createTempDirectory(InstrumentationRegistry.getInstrumentation().getTargetContext().getCacheDir().toPath(), "pme-loss-verify-");
        Path original = root.resolve("original.jpg"), staged = root.resolve("staged.jpg");
        try {
            Bitmap bitmap = Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888); ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            assertTrue(bitmap.compress(Bitmap.CompressFormat.JPEG, 90, bytes)); bitmap.recycle(); byte[] image = bytes.toByteArray();
            Files.write(original, photo(image, 0x4746, BASE)); Files.write(staged, photo(image, 0, BASE.replace(">old<", ">new<")));
            StagedDescriptionVerifier.Result warning = StagedDescriptionVerifier.verify(root, original, staged, "new");
            assertEquals(warning.reason, StagedDescriptionVerifier.Status.MATCHES_DRAFT_WITH_WARNINGS, warning.status);
            assertEquals(java.util.Collections.singletonList("Rating"), warning.warnings);
            Files.write(original, photo(image, 0x010f, BASE));
            assertEquals(StagedDescriptionVerifier.Status.REQUIRES_REVIEW, StagedDescriptionVerifier.verify(root, original, staged, "new").status);
        } finally { Files.deleteIfExists(staged); Files.deleteIfExists(original); Files.delete(root); }
    }
    @Test public void blocksAlternateExifAndIptcDescriptions() throws Exception {
        Path root = Files.createTempDirectory(InstrumentationRegistry.getInstrumentation().getTargetContext().getCacheDir().toPath(), "pme-caption-conflict-");
        Path photo = root.resolve("photo.jpg");
        try {
            Bitmap bitmap = Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888);
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            assertTrue(bitmap.compress(Bitmap.CompressFormat.JPEG, 90, bytes));
            bitmap.recycle();
            Files.write(photo, bytes.toByteArray());
            DescriptionConflictGuard.check(photo, null);
            ExifInterface exif = new ExifInterface(photo.toString());
            exif.setAttribute(ExifInterface.TAG_IMAGE_DESCRIPTION, "existing caption");
            exif.saveAttributes();
            assertThrows(java.io.IOException.class, () -> DescriptionConflictGuard.check(photo, null));
            byte[] jpeg = bytes.toByteArray();
            ByteArrayOutputStream withApp13 = new ByteArrayOutputStream();
            withApp13.write(jpeg, 0, 2);
            withApp13.write(new byte[]{(byte) 255, (byte) 237, 0, 6, 1, 2, 3, 4});
            withApp13.write(jpeg, 2, jpeg.length - 2);
            Files.write(photo, withApp13.toByteArray());
            assertThrows(java.io.IOException.class, () -> DescriptionConflictGuard.check(photo, null));
        } finally { Files.deleteIfExists(photo); Files.delete(root); }
    }
}
