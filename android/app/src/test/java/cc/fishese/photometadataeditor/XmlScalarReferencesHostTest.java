package cc.fishese.photometadataeditor;

import java.io.IOException;
import java.io.StringReader;
import java.io.StringWriter;
import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.transform.OutputKeys;
import javax.xml.transform.Transformer;
import javax.xml.transform.TransformerFactory;
import javax.xml.transform.dom.DOMSource;
import javax.xml.transform.stream.StreamResult;
import org.junit.Test;
import org.w3c.dom.Document;
import org.xml.sax.InputSource;

/** Standalone host regression; uses the JDK's strict XML parser independently. */
public final class XmlScalarReferencesHostTest {
    private static int checks;
    @Test public void strictXmlScalarValidation() throws Exception { main(new String[0]); }
    private static void equal(Object expected, Object actual) {
        if (!expected.equals(actual)) throw new AssertionError(expected + " != " + actual);
        checks++;
    }
    private static Document strict(String xml) throws Exception {
        DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
        factory.setNamespaceAware(true);
        return factory.newDocumentBuilder().parse(new InputSource(new StringReader(xml)));
    }
    private static void invalid(String xml, boolean serializer) throws Exception {
        try {
            if (serializer) XmlScalarReferences.fromSerializer(xml); else XmlScalarReferences.requireValid(xml);
        } catch (IOException expected) { checks++; return; }
        throw new AssertionError("Accepted invalid scalar reference");
    }
    public static void main(String[] args) throws Exception {
        String source = "<r note='&#xD83D;&#xDC22;'><d>&#55357;&#56354;</d><v>&#55357;&#56960;</v></r>";
        String repaired = XmlScalarReferences.fromSerializer(source);
        Document doc = strict(repaired);
        equal("🐢", doc.getDocumentElement().getAttribute("note"));
        equal("🐢", doc.getElementsByTagName("d").item(0).getTextContent());
        equal("🚀", doc.getElementsByTagName("v").item(0).getTextContent());
        equal(repaired, XmlScalarReferences.fromSerializer(repaired));
        XmlScalarReferences.requireValid(repaired);
        invalid(source, false); // Surrogate references are invalid XML even in pairs.
        for (String value : new String[] { "&#55357;", "&#56354;", "&#55357;x&#56354;", "&#55357;&#65;",
            "&#56354;&#55357;", "&#xD800;&#xD800;", "&#x110000;", "&#0;", "&#xFFFE;", "&#xZZ;", "&#;", "&#123" }) {
            invalid("<r>" + value + "</r>", true); invalid("<r a='" + value + "'/>", false);
        }
        invalid("<r>\ud800</r>", false); invalid("<r>\udc22</r>", true);
        String literals = "<r a='&amp;#55357;&amp;#56354;'><!--&#55357;--><?p &#56354;?><![CDATA[&#55357;&#56354;]]></r>";
        equal(literals, XmlScalarReferences.fromSerializer(literals));
        XmlScalarReferences.requireValid(literals);
        equal("&#55357;&#56354;", strict(literals).getDocumentElement().getAttribute("a"));
        equal("&#55357;&#56354;", strict(literals).getDocumentElement().getTextContent());
        String unicode = "<r note='🐢'><d>珊瑚 🐢</d><v>🚀</v></r>";
        Document original = strict(unicode);
        Transformer transformer = TransformerFactory.newInstance().newTransformer();
        transformer.setOutputProperty(OutputKeys.ENCODING, "US-ASCII");
        StringWriter output = new StringWriter();
        transformer.transform(new DOMSource(original), new StreamResult(output));
        String serialized = XmlScalarReferences.fromSerializer(output.toString());
        equal("珊瑚 🐢", strict(serialized).getElementsByTagName("d").item(0).getTextContent());
        equal("🚀", strict(serialized).getElementsByTagName("v").item(0).getTextContent());
        equal("🐢", strict(serialized).getDocumentElement().getAttribute("note"));
        System.out.println("Passed " + checks + " independent XML scalar checks");
    }
}
