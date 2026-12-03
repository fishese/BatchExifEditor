package cc.fishese.photometadataeditor;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import org.junit.Test;
import static org.junit.Assert.*;

public class JsonImportReaderTest {
    @Test public void preservesUtf8ValuesAndSkipsAFileBom() throws Exception {
        String json = "{\"site\":\"海龜 🌊\"}";
        byte[] input = ("\uFEFF" + json).getBytes(StandardCharsets.UTF_8);
        assertEquals(json, JsonImportReader.read(new ByteArrayInputStream(input)));
    }

    @Test public void boundsStreamsByBytesWithoutDependingOnSizeMetadata() throws Exception {
        byte[] input = new byte[JsonImportReader.MAX_BYTES + 100];
        Arrays.fill(input, (byte) 'a');
        assertEquals(JsonImportReader.MAX_BYTES,
            JsonImportReader.read(new ByteArrayInputStream(input, 0, JsonImportReader.MAX_BYTES)).length());

        ByteArrayInputStream oversized = new ByteArrayInputStream(input);
        assertThrows(IOException.class, () -> JsonImportReader.read(oversized));
        assertEquals(99, oversized.available());
    }

    @Test public void rejectsUnavailableAndMalformedDocuments() {
        assertThrows(IOException.class, () -> JsonImportReader.read(null));
        byte[] malformed = {(byte) 0xc3, 0x28};
        assertThrows(CharacterCodingException.class, () -> JsonImportReader.read(new ByteArrayInputStream(malformed)));
    }
}
