package cc.fishese.photometadataeditor;

import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.exifinterface.media.ExifInterface;
import android.graphics.Bitmap;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import org.junit.Test;
import org.junit.runner.RunWith;
import static org.junit.Assert.*;

@RunWith(AndroidJUnit4.class)
public class XmpDescriptionReaderInstrumentedTest {
    private static final String HEAD = "<x:xmpmeta xmlns:x='adobe:ns:meta/' xmlns:rdf='http://www.w3.org/1999/02/22-rdf-syntax-ns#' xmlns:dc='http://purl.org/dc/elements/1.1/'><rdf:RDF><rdf:Description>";
    private static final String TAIL = "</rdf:Description></rdf:RDF></x:xmpmeta>";
    private static String packet(String content) { return HEAD + content + TAIL; }
    private static String alt(String items) { return "<dc:description><rdf:Alt>" + items + "</rdf:Alt></dc:description>"; }
    private static String item(String lang, String text) { return "<rdf:li xml:lang='" + lang + "'>" + text + "</rdf:li>"; }
    private static XmpDescriptionReader.Result read(String packet) { return XmpDescriptionReader.inspect(packet, "header checked"); }

    @Test public void readsDefaultTextAndCountsLanguagesWithoutGuessing() {
        XmpDescriptionReader.Result result = read(packet(alt(item("x-default", "珊瑚 &amp; 海龜") + item("fr", "corail"))));
        assertEquals("reported", result.state); assertEquals("珊瑚 & 海龜", result.value); assertEquals(2, result.alternatives);
        XmpDescriptionReader.Result noDefault = read(packet(alt(item("fr", "corail"))));
        assertEquals("no default text", noDefault.state); assertNull(noDefault.value); assertEquals(1, noDefault.alternatives);
        assertEquals("not found", read(packet("")).state); assertEquals("not found", read(null).state);
        assertEquals("reported", read(packet(alt(item("x-default", "")))).state);
    }
    @Test public void ambiguousUnsupportedAndUnsafePacketsRequireReview() {
        String duplicate = alt(item("x-default", "one") + item("X-DEFAULT", "two"));
        String[] packets = { packet(duplicate), packet(alt(item("x-default", "one")) + alt(item("fr", "two"))), packet("<dc:description>text</dc:description>"), packet(alt(item("fr", "<rdf:Description/>"))), packet(alt("")), "<!DOCTYPE x [<!ENTITY bad SYSTEM 'file:///not-read'>]><x>&bad;</x>", "<invalid" };
        for (String packet : packets) assertEquals("needs review", read(packet).state);
        assertEquals("needs review", XmpDescriptionReader.inspect(packet(alt(item("x-default", "text"))), "needs review").state);
        assertEquals("needs review", read("<root xmlns:dc='http://purl.org/dc/elements/1.1/' xmlns:rdf='http://www.w3.org/1999/02/22-rdf-syntax-ns#'>" + alt(item("x-default", "misplaced")) + "</root>").state);
        String attribute = HEAD.replace("<rdf:Description>", "<rdf:Description dc:description='old'>") + TAIL;
        assertEquals("needs review", read(attribute).state);
    }
    @Test public void readsActualSyntheticJpegAndRejectsDuplicateXmpPackets() throws Exception {
        Bitmap bitmap = Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888);
        ByteArrayOutputStream jpeg = new ByteArrayOutputStream(); assertTrue(bitmap.compress(Bitmap.CompressFormat.JPEG, 90, jpeg)); bitmap.recycle();
        byte[] image = jpeg.toByteArray();
        byte[] xmp = ("http://ns.adobe.com/xap/1.0/\0" + packet(alt(item("x-default", "海龜")))).getBytes(StandardCharsets.UTF_8);
        ByteArrayOutputStream single = new ByteArrayOutputStream(); single.write(image, 0, 2); segment(single, xmp); single.write(image, 2, image.length - 2);
        byte[] photo = single.toByteArray();
        String layout = XmpLayoutGuard.inspect(new ByteArrayInputStream(photo));
        assertEquals("header checked", layout);
        String extracted = XmpDescriptionReader.decode(new ExifInterface(new ByteArrayInputStream(photo)).getAttributeBytes(ExifInterface.TAG_XMP));
        XmpDescriptionReader.Result result = XmpDescriptionReader.inspect(extracted, layout);
        assertEquals("reported", result.state); assertEquals("海龜", result.value);
        ByteArrayOutputStream duplicate = new ByteArrayOutputStream(); duplicate.write(image, 0, 2); segment(duplicate, xmp); segment(duplicate, xmp); duplicate.write(image, 2, image.length - 2);
        assertEquals("needs review", XmpLayoutGuard.inspect(new ByteArrayInputStream(duplicate.toByteArray())));
    }
    @Test public void invalidUtf8IsRejectedInsteadOfReplacingCharacters() throws Exception {
        assertThrows(java.io.IOException.class, () -> XmpDescriptionReader.decode(new byte[]{(byte) 0xff, (byte) 0xfe, 0, 1}));
        assertEquals("海龜", XmpDescriptionReader.decode("海龜".getBytes(StandardCharsets.UTF_8)));
    }
    private static void segment(ByteArrayOutputStream out, byte[] bytes) throws Exception {
        int size = bytes.length + 2; out.write(255); out.write(225); out.write(size >> 8); out.write(size & 255); out.write(bytes);
    }
}
