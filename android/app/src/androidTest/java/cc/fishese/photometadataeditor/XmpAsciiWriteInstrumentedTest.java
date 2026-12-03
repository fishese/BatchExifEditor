package cc.fishese.photometadataeditor;

import android.graphics.Bitmap;
import androidx.exifinterface.media.ExifInterface;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.charset.StandardCharsets;
import org.junit.Test;
import org.junit.runner.RunWith;
import static org.junit.Assert.*;

/** Synthetic copies only: evaluates a possible encoding, not a selected writer. */
@RunWith(AndroidJUnit4.class)
public class XmpAsciiWriteInstrumentedTest {
    private static final String HEAD = "<x:xmpmeta xmlns:x='adobe:ns:meta/' xmlns:rdf='http://www.w3.org/1999/02/22-rdf-syntax-ns#' xmlns:dc='http://purl.org/dc/elements/1.1/'><rdf:RDF><rdf:Description><dc:description><rdf:Alt><rdf:li xml:lang='x-default'>";
    private static final String TAIL = "</rdf:li><rdf:li xml:lang='fr'>corail</rdf:li></rdf:Alt></dc:description></rdf:Description></rdf:RDF></x:xmpmeta>";
    private static Path fixture() throws Exception {
        Path path = Files.createTempFile(InstrumentationRegistry.getInstrumentation().getTargetContext().getCacheDir().toPath(), "pme-xmp-write-", ".jpg");
        Bitmap bitmap = Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888); ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        assertTrue(bitmap.compress(Bitmap.CompressFormat.JPEG, 90, bytes)); bitmap.recycle(); Files.write(path, bytes.toByteArray()); return path;
    }
    private static XmpDescriptionReader.Result writeAndRead(Path path, String text) throws Exception {
        ExifInterface writer = new ExifInterface(path.toString()); writer.setAttribute(ExifInterface.TAG_XMP, HEAD + text + TAIL); writer.saveAttributes();
        byte[] jpeg = Files.readAllBytes(path); String layout = XmpLayoutGuard.inspect(new ByteArrayInputStream(jpeg));
        assertEquals("header checked", layout);
        return XmpDescriptionReader.inspect(XmpDescriptionReader.decode(new ExifInterface(path.toString()).getAttributeBytes(ExifInterface.TAG_XMP)), layout);
    }
    @Test public void directUnicodeIsNotSafeWithTheCurrentExifInterface() throws Exception {
        Path path = fixture();
        try { XmpDescriptionReader.Result result = writeAndRead(path, "海龜"); assertNotEquals("海龜", result.value); }
        finally { Files.deleteIfExists(path); }
    }
    @Test public void asciiCharacterReferencesRoundTripUnicodeAndAlternatives() throws Exception {
        Path path = fixture(); String original = "海龜 🐢 & coral\r\nnext";
        try {
            XmpDescriptionReader.Result result = writeAndRead(path, AsciiXmlText.encode(original));
            assertEquals("reported", result.state); assertEquals(original, result.value); assertEquals(2, result.alternatives);
        } finally { Files.deleteIfExists(path); }
    }
    @Test public void draftPreservesExistingUnicodeFieldsAndJpegPayloadOnSyntheticCopy() throws Exception {
        Path path = fixture(); String desired = "海龜 🐢 & 珊瑚\r\nsecond line";
        String old = HEAD.replace("<rdf:Description>", "<rdf:Description xmlns:v='urn:vendor' v:note='保留'><v:title>海洋</v:title>") + "old" + TAIL.replace("corail", "français");
        try {
            byte[] image = Files.readAllBytes(path);
            byte[] packet = ("http://ns.adobe.com/xap/1.0/\0" + old).getBytes(StandardCharsets.UTF_8);
            ByteArrayOutputStream bytes = new ByteArrayOutputStream(); bytes.write(image, 0, 2);
            int size = packet.length + 2; bytes.write(255); bytes.write(225); bytes.write(size >> 8); bytes.write(size & 255); bytes.write(packet);
            bytes.write(image, 2, image.length - 2); bytes.write(new byte[]{5, 6, 7, 8}); Files.write(path, bytes.toByteArray());
            String originalImageHash = JpegFingerprint.hash(new ByteArrayInputStream(Files.readAllBytes(path)));
            java.util.List<String> originalSegments = JpegSegmentInventory.inspect(new ByteArrayInputStream(Files.readAllBytes(path)));
            ExifTagInventory.Inventory originalTags = ExifTagInventory.inspect(new ByteArrayInputStream(Files.readAllBytes(path)));
            JpegFrameDimensions.Result frame = JpegFrameDimensions.inspect(new ByteArrayInputStream(Files.readAllBytes(path)));
            ExifInterface original = new ExifInterface(path.toString()); String existing = XmpDescriptionReader.decode(original.getAttributeBytes(ExifInterface.TAG_XMP));
            XmpDescriptionDraft.Result draft = XmpDescriptionDraft.draft(existing, true, desired);
            assertFalse(draft.unchanged); assertNotNull(draft.packet);
            original.setAttribute(ExifInterface.TAG_XMP, draft.packet); original.saveAttributes();
            byte[] output = Files.readAllBytes(path);
            assertEquals(originalImageHash, JpegFingerprint.hash(new ByteArrayInputStream(output)));
            assertEquals(originalSegments, JpegSegmentInventory.inspect(new ByteArrayInputStream(output)));
            java.util.List<String> differences = ExifTagInventory.unexpected(originalTags, ExifTagInventory.inspect(new ByteArrayInputStream(output)), frame);
            // The library adds other EXIF fields to this bare synthetic JPEG.
            // The preservation gate must block these even though XMP survives.
            assertTrue(differences.contains("IFD0:0112")); assertTrue(differences.contains("EXIF:9208"));
            String packetAfter = XmpDescriptionReader.decode(new ExifInterface(path.toString()).getAttributeBytes(ExifInterface.TAG_XMP));
            XmpDescriptionReader.Result result = XmpDescriptionReader.inspect(packetAfter, XmpLayoutGuard.inspect(new ByteArrayInputStream(output)));
            assertEquals("reported", result.state); assertEquals(desired, result.value); assertEquals(2, result.alternatives);
            javax.xml.parsers.DocumentBuilderFactory factory = javax.xml.parsers.DocumentBuilderFactory.newInstance(); factory.setNamespaceAware(true);
            org.w3c.dom.Document doc = factory.newDocumentBuilder().parse(new org.xml.sax.InputSource(new java.io.StringReader(packetAfter)));
            assertEquals("海洋", doc.getElementsByTagNameNS("urn:vendor", "title").item(0).getTextContent());
            assertEquals("保留", doc.getElementsByTagNameNS("http://www.w3.org/1999/02/22-rdf-syntax-ns#", "Description").item(0).getAttributes().getNamedItemNS("urn:vendor", "note").getNodeValue());
            assertEquals("français", doc.getElementsByTagNameNS("http://www.w3.org/1999/02/22-rdf-syntax-ns#", "li").item(1).getTextContent());
            XmpDescriptionDraft.Result repeat = XmpDescriptionDraft.draft(packetAfter, true, desired); assertTrue(repeat.unchanged); assertNull(repeat.packet);
        } finally { Files.deleteIfExists(path); }
    }
}
