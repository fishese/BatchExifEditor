package cc.fishese.photometadataeditor;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.security.MessageDigest;
import org.junit.Test;
import static org.junit.Assert.*;

public class OriginalStreamDigestTest {
    @Test public void readsTheWholeStreamIncludingTrailer() throws Exception {
        byte[] source = {(byte) 0xff, (byte) 0xd8, 1, 2, 3, 4};
        String actual = OriginalStreamDigest.read(new ByteArrayInputStream(source), source.length);
        StringBuilder expected = new StringBuilder();
        for (byte b : MessageDigest.getInstance("SHA-256").digest(source)) expected.append(String.format("%02x", b & 0xff));
        assertEquals(expected.toString(), actual);
        source[source.length - 1]++;
        assertNotEquals(actual, OriginalStreamDigest.read(new ByteArrayInputStream(source), source.length));
    }
    @Test public void rejectsTruncatedExtraAndNonJpegStreams() throws Exception {
        byte[] source = {(byte) 0xff, (byte) 0xd8, 1};
        assertThrows(OriginalStreamDigest.LengthChanged.class, () -> OriginalStreamDigest.read(new ByteArrayInputStream(source), 4));
        assertThrows(OriginalStreamDigest.LengthChanged.class, () -> OriginalStreamDigest.read(new ByteArrayInputStream(source), 2));
        assertThrows(OriginalStreamDigest.InvalidJpeg.class, () -> OriginalStreamDigest.read(new ByteArrayInputStream(new byte[]{1, 2}), 2));
    }
    @Test public void handlesHeaderSplitAcrossReads() throws Exception {
        byte[] source = {(byte) 0xff, (byte) 0xd8, 7};
        InputStream oneByteAtATime = new ByteArrayInputStream(source) {
            @Override public synchronized int read(byte[] b, int off, int len) { return super.read(b, off, Math.min(1, len)); }
        };
        assertEquals(OriginalStreamDigest.read(new ByteArrayInputStream(source), source.length), OriginalStreamDigest.read(oneByteAtATime, source.length));
    }
    @Test public void stopsWhenInterruptedDuringReading() throws Exception {
        InputStream input = new ByteArrayInputStream(new byte[]{(byte) 0xff, (byte) 0xd8, 3}) {
            @Override public synchronized int read(byte[] b, int off, int len) {
                int count = super.read(b, off, len); Thread.currentThread().interrupt(); return count;
            }
        };
        try { assertThrows(InterruptedException.class, () -> OriginalStreamDigest.read(input, 3)); }
        finally { Thread.interrupted(); }
    }
}
