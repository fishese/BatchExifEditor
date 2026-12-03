package cc.fishese.photometadataeditor;

import java.nio.charset.StandardCharsets;
import org.junit.Test;
import static org.junit.Assert.*;

public class XmpPacketDecodeTest {
    @Test public void permitsOneTrailingPacketTerminatorButNotInteriorOrRepeatedNuls() throws Exception {
        String xml = "<a>珊瑚 🐢</a>";
        String decoded = XmpDescriptionReader.decode((xml + "\0").getBytes(StandardCharsets.UTF_8));
        assertEquals(xml, decoded);
        XmlScalarReferences.requireValid(decoded);
        String internal = XmpDescriptionReader.decode("<a>\0text</a>\0".getBytes(StandardCharsets.UTF_8));
        assertThrows(java.io.IOException.class, () -> XmlScalarReferences.requireValid(internal));
        String repeated = XmpDescriptionReader.decode((xml + "\0\0").getBytes(StandardCharsets.UTF_8));
        assertThrows(java.io.IOException.class, () -> XmlScalarReferences.requireValid(repeated));
        assertThrows(java.io.IOException.class, () -> XmpDescriptionReader.decode(new byte[] {(byte) 0xc3, 0}));
    }

    @Test public void distinguishesAbsentXmpFromAnEmptyOrTerminatorOnlyPacket() throws Exception {
        assertNull(XmpDescriptionReader.decode(null));
        byte[][] invalid = {new byte[0], {0}, {(byte) 0xef, (byte) 0xbb, (byte) 0xbf},
            {(byte) 0xef, (byte) 0xbb, (byte) 0xbf, 0}};
        for (byte[] bytes : invalid)
            assertThrows(java.io.IOException.class, () -> XmpDescriptionReader.decode(bytes));
    }
}
