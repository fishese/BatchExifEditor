package cc.fishese.photometadataeditor;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;

/** Bounded, strict UTF-8 reader shared by selected and shared session imports. */
final class JsonImportReader {
    static final int MAX_BYTES = 5_000_000;
    static String read(InputStream input) throws IOException {
        if (input == null) throw new IOException("Session file is unavailable");
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        byte[] buffer = new byte[8192];
        for (;;) {
            if (Thread.currentThread().isInterrupted()) throw new IOException("Session import interrupted");
            int count = input.read(buffer, 0, Math.min(buffer.length, MAX_BYTES - output.size() + 1));
            if (count < 0) break;
            if (count == 0) throw new IOException("Could not read the session file");
            if (count > MAX_BYTES - output.size()) throw new IOException("Session file exceeds 5 MB");
            output.write(buffer, 0, count);
        }
        String text = StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(output.toByteArray())).toString();
        return text.startsWith("\uFEFF") ? text.substring(1) : text;
    }
}
