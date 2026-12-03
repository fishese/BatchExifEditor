package cc.fishese.photometadataeditor;

import java.io.StringReader;
import javax.xml.parsers.DocumentBuilderFactory;
import org.junit.Test;
import org.w3c.dom.Document;
import org.xml.sax.InputSource;
import static org.junit.Assert.*;

public class XmpDescriptionDraftTest {
    private static final String HEAD = "<x:xmpmeta xmlns:x='adobe:ns:meta/' xmlns:rdf='http://www.w3.org/1999/02/22-rdf-syntax-ns#' xmlns:dc='http://purl.org/dc/elements/1.1/' xmlns:v='urn:vendor'><rdf:RDF><rdf:Description rdf:about='' v:note='保留'>";
    private static final String TAIL = "</rdf:Description></rdf:RDF></x:xmpmeta>";
    private static String alt(String contents) { return "<dc:description><rdf:Alt>" + contents + "</rdf:Alt></dc:description>"; }
    private static String li(String lang, String text) { return "<rdf:li xml:lang='" + lang + "'>" + text + "</rdf:li>"; }
    private static Document parse(String value) throws Exception { DocumentBuilderFactory f = DocumentBuilderFactory.newInstance(); f.setNamespaceAware(true); return f.newDocumentBuilder().parse(new InputSource(new StringReader(value))); }

    @Test public void draftsAsciiPacketAndPreservesOtherLanguagesAndVendorFields() throws Exception {
        String input = HEAD + "<v:title>海洋</v:title>" + alt(li("x-default", "old") + li("FR", "français")) + TAIL;
        String desired = "海龜 🐢 & coral";
        XmpDescriptionDraft.Result result = XmpDescriptionDraft.draft(input, true, desired);
        assertFalse(result.unchanged); assertNotNull(result.packet); assertTrue(result.packet.chars().allMatch(c -> c < 128));
        XmpDescriptionDraft.verify(input, result.packet, true, desired);
        String altered = result.packet.replace("urn:vendor", "urn:changed");
        assertNotEquals(result.packet, altered);
        assertThrows(Exception.class, () -> XmpDescriptionDraft.verify(input, altered, true, desired));
        Document doc = parse(result.packet);
        assertEquals("保留", doc.getElementsByTagNameNS("http://www.w3.org/1999/02/22-rdf-syntax-ns#", "Description").item(0).getAttributes().getNamedItemNS("urn:vendor", "note").getNodeValue());
        assertEquals("海洋", doc.getElementsByTagNameNS("urn:vendor", "title").item(0).getTextContent());
        assertEquals(desired, doc.getElementsByTagNameNS("http://www.w3.org/1999/02/22-rdf-syntax-ns#", "li").item(0).getTextContent());
        assertEquals("français", doc.getElementsByTagNameNS("http://www.w3.org/1999/02/22-rdf-syntax-ns#", "li").item(1).getTextContent());
        assertEquals("FR", ((org.w3c.dom.Element) doc.getElementsByTagNameNS("http://www.w3.org/1999/02/22-rdf-syntax-ns#", "li").item(1)).getAttributeNS("http://www.w3.org/XML/1998/namespace", "lang"));
    }
    @Test public void addsDefaultWithoutDiscardingExistingLanguagesAndLeavesNoOpsUnwritten() throws Exception {
        String input = HEAD + alt(li("fr", "corail")) + TAIL;
        XmpDescriptionDraft.Result result = XmpDescriptionDraft.draft(input, true, "珊瑚");
        assertFalse(result.unchanged); assertEquals(2, parse(result.packet).getElementsByTagNameNS("http://www.w3.org/1999/02/22-rdf-syntax-ns#", "li").getLength());
        XmpDescriptionDraft.Result unchanged = XmpDescriptionDraft.draft(result.packet, true, "珊瑚");
        assertTrue(unchanged.unchanged); assertNull(unchanged.packet);
        XmpDescriptionDraft.verify(result.packet, result.packet, true, "珊瑚");
        assertFalse(XmpDescriptionDraft.draft(null, true, "new").unchanged);
        assertFalse(XmpDescriptionDraft.draft(HEAD + "<v:title>preserve</v:title>" + TAIL, true, "new").unchanged);
    }
    @Test public void preservesSupplementaryVendorTextAttributesLanguagesAndLiteralReferences() throws Exception {
        String input = HEAD.replace("保留", "保留 🚀 &amp;#55357;&amp;#56354;")
            + "<v:title>海洋 🐢 &amp;#xD83D;</v:title>" + alt(li("x-default", "old") + li("fr", "texte 🚀")) + TAIL;
        String desired = "珊瑚 🐢 & &#55357;&#56354;";
        XmpDescriptionDraft.Result result = XmpDescriptionDraft.draft(input, true, desired);
        Document doc = parse(result.packet);
        assertEquals(desired, doc.getElementsByTagNameNS("http://www.w3.org/1999/02/22-rdf-syntax-ns#", "li").item(0).getTextContent());
        assertEquals("texte 🚀", doc.getElementsByTagNameNS("http://www.w3.org/1999/02/22-rdf-syntax-ns#", "li").item(1).getTextContent());
        assertEquals("海洋 🐢 &#xD83D;", doc.getElementsByTagNameNS("urn:vendor", "title").item(0).getTextContent());
        assertEquals("保留 🚀 &#55357;&#56354;", ((org.w3c.dom.Element) doc.getElementsByTagNameNS("http://www.w3.org/1999/02/22-rdf-syntax-ns#", "Description").item(0)).getAttributeNS("urn:vendor", "note"));
        XmpDescriptionDraft.verify(input, result.packet, true, desired);
        assertTrue(XmpDescriptionDraft.draft(result.packet, true, desired).unchanged);
    }
    @Test public void rejectsSurrogateNumericReferencesEvenWhenAndroidWouldReadThemAsAPair() {
        for (String reference : new String[] { "&#55357;&#56354;", "&#xD83D;&#xDC22;", "&#55357;", "&#56354;", "&#55357;x&#56354;" }) {
            String input = HEAD + alt(li("x-default", reference)) + TAIL;
            assertThrows(Exception.class, () -> XmpDescriptionDraft.draft(input, true, "new"));
            assertThrows(Exception.class, () -> XmpDescriptionDraft.verify(HEAD + TAIL, input, true, "new"));
        }
    }
    @Test public void rejectsAmbiguousUnsafeAndInvalidInputs() {
        String duplicate = HEAD + alt(li("x-default", "one") + li("X-DEFAULT", "two")) + TAIL;
        String nested = HEAD + alt(li("x-default", "<v:structured/>")) + TAIL;
        String attribute = HEAD.replace("rdf:about=''", "rdf:about='' dc:description='old'") + TAIL;
        for (String packet : new String[]{duplicate, nested, attribute, "<!DOCTYPE x [<!ENTITY e SYSTEM 'file:///not-read'>]><x>&e;</x>", "<invalid"}) assertThrows(Exception.class, () -> XmpDescriptionDraft.draft(packet, true, "new"));
        assertThrows(Exception.class, () -> XmpDescriptionDraft.draft(null, false, "new"));
        assertThrows(Exception.class, () -> XmpDescriptionDraft.draft(null, true, "bad\u0000text"));
    }
    @Test public void standardUtf8PacketMarkerCanBeNormalizedWithoutChangingItsId() throws Exception {
        String wrapped = "<?xpacket begin='\ufeff' id='W5M0MpCehiHzreSzNTczkc9d'?>" + HEAD + alt(li("x-default", "old")) + TAIL + "<?xpacket end='w'?>";
        XmpDescriptionDraft.Result result = XmpDescriptionDraft.draft(wrapped, true, "海龜");
        assertTrue(result.packet.chars().allMatch(c -> c < 128));
        assertTrue(result.packet.contains("W5M0MpCehiHzreSzNTczkc9d")); assertTrue(result.packet.contains("xpacket"));
        assertEquals("海龜", parse(result.packet).getElementsByTagNameNS("http://www.w3.org/1999/02/22-rdf-syntax-ns#", "li").item(0).getTextContent());
        assertThrows(Exception.class, () -> XmpDescriptionDraft.draft(wrapped.replace("W5M0MpCehiHzreSzNTczkc9d", "unexpected"), true, "new"));
    }
    @Test public void acceptsOnlyUnambiguousTopLevelDescriptionsAndPreservesEachGroup() throws Exception {
        String input = HEAD + "<v:title>keep</v:title></rdf:Description><rdf:Description rdf:about=''>" + alt(li("x-default", "old") + li("fr", "texte")) + TAIL;
        XmpDescriptionDraft.Result result = XmpDescriptionDraft.draft(input, true, "new");
        XmpDescriptionDraft.verify(input, result.packet, true, "new");
        assertEquals(2, parse(result.packet).getElementsByTagNameNS("http://www.w3.org/1999/02/22-rdf-syntax-ns#", "Description").getLength());
        assertThrows(Exception.class, () -> XmpDescriptionDraft.verify(input, result.packet.replace("keep", "lost"), true, "new"));
        assertThrows(Exception.class, () -> XmpDescriptionDraft.draft(input.replaceFirst("rdf:about=''", "rdf:about='different'"), true, "new"));
        assertThrows(Exception.class, () -> XmpDescriptionDraft.draft(input.replaceFirst("rdf:about=''", "rdf:nodeID='n'"), true, "new"));
        assertThrows(Exception.class, () -> XmpDescriptionDraft.draft(input.replaceFirst("rdf:about=''", "rdf:about='' xml:base='https://example.invalid/'"), true, "new"));
        assertThrows(Exception.class, () -> XmpDescriptionDraft.draft(input.replace("<v:title>keep</v:title>", alt(li("x-default", "other"))), true, "new"));
    }
    @Test public void rejectsAlternateTiffDescriptionsInElementsAndAttributes() throws Exception {
        String namespace = "http://ns.adobe.com/tiff/1.0/";
        String unrelated = HEAD + "<v:title>keep</v:title>" + TAIL;
        XmpDescriptionDraft.requireNoAlternateDescription(unrelated);
        String element = HEAD + "<t:ImageDescription xmlns:t='" + namespace + "'>old</t:ImageDescription>" + TAIL;
        String attribute = HEAD.replace("rdf:about=''", "rdf:about='' xmlns:t='" + namespace + "' t:ImageDescription='old'") + TAIL;
        assertThrows(Exception.class, () -> XmpDescriptionDraft.requireNoAlternateDescription(element));
        assertThrows(Exception.class, () -> XmpDescriptionDraft.requireNoAlternateDescription(attribute));
    }
    @Test public void rejectsExistingCaptureAlternativesAndPriorEditorProvenance() throws Exception {
        XmpDescriptionDraft.requireNoAlternateCaptureTime(HEAD + TAIL);
        String exif = HEAD + "<e:DateTimeOriginal xmlns:e='http://ns.adobe.com/exif/1.0/'>old</e:DateTimeOriginal>" + TAIL;
        String xmpAttribute = HEAD.replace("rdf:about=''", "rdf:about='' xmlns:z='http://ns.adobe.com/xap/1.0/' z:CreateDate='old'") + TAIL;
        String provenance = HEAD + "<p:originalCaptureTime xmlns:p='https://fishese.cc/ns/photo-metadata-editor/1.0/'>old</p:originalCaptureTime>" + TAIL;
        assertThrows(Exception.class, () -> XmpDescriptionDraft.requireNoAlternateCaptureTime(exif));
        assertThrows(Exception.class, () -> XmpDescriptionDraft.requireNoAlternateCaptureTime(xmpAttribute));
        assertThrows(Exception.class, () -> XmpDescriptionDraft.requireNoAlternateCaptureTime(provenance));
    }
    @Test public void rejectsAlternateLocationElementsAndAttributes() throws Exception {
        XmpDescriptionDraft.requireNoAlternateLocation(HEAD + TAIL);
        String gps = HEAD + "<e:GPSLatitude xmlns:e='http://ns.adobe.com/exif/1.0/'>12</e:GPSLatitude>" + TAIL;
        String city = HEAD.replace("rdf:about=''", "rdf:about='' xmlns:p='http://ns.adobe.com/photoshop/1.0/' p:City='city'") + TAIL;
        assertThrows(Exception.class, () -> XmpDescriptionDraft.requireNoAlternateLocation(gps));
        assertThrows(Exception.class, () -> XmpDescriptionDraft.requireNoAlternateLocation(city));
    }
}
