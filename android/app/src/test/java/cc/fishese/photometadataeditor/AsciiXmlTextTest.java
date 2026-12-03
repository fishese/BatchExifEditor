package cc.fishese.photometadataeditor;

import java.io.StringReader;
import javax.xml.parsers.DocumentBuilderFactory;
import org.junit.Test;
import org.xml.sax.InputSource;
import static org.junit.Assert.*;

public class AsciiXmlTextTest {
    @Test public void preservesUnicodeMarkupCharactersAndCarriageReturnAsAsciiXml() throws Exception {
        String original = "海龜 🐢 & <coral> \"quote\" 'one'\r\nnext";
        String encoded = AsciiXmlText.encode(original);
        assertTrue(encoded.chars().allMatch(value -> value < 128));
        assertTrue(encoded.contains("&#x1F422;")); assertTrue(encoded.contains("&#xD;"));
        String decoded = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(new InputSource(new StringReader("<value>" + encoded + "</value>"))).getDocumentElement().getTextContent();
        assertEquals(original, decoded);
    }
    @Test public void rejectsForbiddenXmlCharactersAndUnpairedSurrogates() {
        assertThrows(IllegalArgumentException.class, () -> AsciiXmlText.encode("bad\u0000text"));
        assertThrows(IllegalArgumentException.class, () -> AsciiXmlText.encode("bad\ud800text"));
        assertThrows(IllegalArgumentException.class, () -> AsciiXmlText.encode("bad\ufffftext"));
    }
}
