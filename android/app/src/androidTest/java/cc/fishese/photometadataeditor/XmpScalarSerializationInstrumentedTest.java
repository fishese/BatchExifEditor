package cc.fishese.photometadataeditor;

import android.util.Xml;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import java.io.StringReader;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.xmlpull.v1.XmlPullParser;
import static org.junit.Assert.*;

/** Synthetic packet only; exercises the actual Android Transformer and pull reader. */
@RunWith(AndroidJUnit4.class)
public class XmpScalarSerializationInstrumentedTest {
    private static final String HEAD = "<x:xmpmeta xmlns:x='adobe:ns:meta/' xmlns:rdf='http://www.w3.org/1999/02/22-rdf-syntax-ns#' xmlns:dc='http://purl.org/dc/elements/1.1/' xmlns:v='urn:vendor'><rdf:RDF><rdf:Description rdf:about='' v:note='🚀 &amp;#55357;&amp;#56354;'><v:title>🐢 &amp;#xD83D;</v:title><dc:description><rdf:Alt><rdf:li xml:lang='fr'>texte 🚀</rdf:li><rdf:li xml:lang='x-default'>";
    private static final String TAIL = "</rdf:li></rdf:Alt></dc:description></rdf:Description></rdf:RDF></x:xmpmeta>";

    @Test public void scalarOutputPreservesDescriptionAndUnrelatedSupplementaryValues() throws Exception {
        String input = HEAD + "old" + TAIL, desired = "珊瑚 🐢 & &#55357;&#56354;";
        String output = XmpDescriptionDraft.draft(input, true, desired).packet;
        assertTrue(output.chars().allMatch(value -> value < 128));
        XmpDescriptionReader.Result preview = XmpDescriptionReader.inspect(output, "header checked");
        assertEquals("reported", preview.state); assertEquals(desired, preview.value);
        XmlPullParser reader = Xml.newPullParser();
        reader.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, true);
        reader.setInput(new StringReader(output));
        boolean attribute = false, title = false, language = false;
        while (reader.next() != XmlPullParser.END_DOCUMENT) {
            if (reader.getEventType() != XmlPullParser.START_TAG) continue;
            if ("Description".equals(reader.getName())) {
                assertEquals("🚀 &#55357;&#56354;", reader.getAttributeValue("urn:vendor", "note")); attribute = true;
            } else if ("title".equals(reader.getName())) {
                assertEquals("🐢 &#xD83D;", reader.nextText()); title = true;
            } else if ("li".equals(reader.getName()) && "fr".equals(reader.getAttributeValue("http://www.w3.org/XML/1998/namespace", "lang"))) {
                assertEquals("texte 🚀", reader.nextText()); language = true;
            }
        }
        assertTrue(attribute && title && language);
        XmpDescriptionDraft.verify(input, output, true, desired);
        assertTrue(XmpDescriptionDraft.draft(output, true, desired).unchanged);
    }
    @Test public void malformedSurrogateReferencesAreNeverRepairedOnInput() throws Exception {
        for (String text : new String[] { "&#55357;&#56354;", "&#xD83D;&#xDC22;", "&#55357;", "&#56354;", "&#55357;x&#56354;" }) {
            String input = HEAD + text + TAIL;
            assertThrows(Exception.class, () -> XmpDescriptionDraft.draft(input, true, "new"));
            assertEquals("needs review", XmpDescriptionReader.inspect(input, "header checked").state);
        }
    }
}
