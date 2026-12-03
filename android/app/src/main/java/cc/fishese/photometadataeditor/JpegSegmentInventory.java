package cc.fishese.photometadataeditor;

import java.io.BufferedInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

/** Header-segment comparison aid; EXIF, XMP and coded image are checked separately. */
final class JpegSegmentInventory {
    private static final byte[] EXIF = {'E', 'x', 'i', 'f', 0, 0};
    private static final byte[] XMP = "http://ns.adobe.com/xap/1.0/\0".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] EXTENDED = "http://ns.adobe.com/xmp/extension/\0".getBytes(StandardCharsets.US_ASCII);
    private static int read(InputStream in) throws IOException { int value = in.read(); if (value < 0) throw new IOException("Truncated JPEG"); return value; }
    private static boolean starts(byte[] bytes, byte[] prefix) {
        if (bytes.length < prefix.length) return false;
        for (int i = 0; i < prefix.length; i++) if (bytes[i] != prefix[i]) return false;
        return true;
    }
    static List<String> inspect(InputStream source) throws Exception {
        return inspect(source, false, false);
    }
    static List<String> inspect(InputStream source, boolean checkDescription, boolean checkCaptureTime) throws Exception {
        if (source == null) throw new IllegalArgumentException("Missing JPEG");
        InputStream in = new BufferedInputStream(source, 8192); if (read(in) != 255 || read(in) != 216) throw new IOException("Not a JPEG");
        List<String> result = new ArrayList<>(); int exif = 0, xmp = 0, segments = 0; long total = 0;
        while (true) {
            if (Thread.currentThread().isInterrupted()) throw new InterruptedException("Segment inventory cancelled");
            if (read(in) != 255) throw new IOException("Unsupported JPEG header");
            int marker; do { marker = read(in); } while (marker == 255);
            if (marker == 218) return Collections.unmodifiableList(result);
            if (marker == 0 || marker == 216 || marker == 217 || marker >= 208 && marker <= 215 || marker == 1) throw new IOException("Unsupported JPEG marker");
            int length = (read(in) << 8) | read(in); if (length < 2 || ++segments > 1024 || (total += length) > 16_000_000) throw new IOException("Unsupported JPEG header size");
            byte[] payload = new byte[length - 2]; int offset = 0;
            while (offset < payload.length) { int n = in.read(payload, offset, payload.length - offset); if (n <= 0) throw new IOException("Truncated JPEG segment"); offset += n; }
            if (marker == 225 && starts(payload, EXIF)) { if (++exif > 1) throw new IOException("Multiple EXIF segments"); continue; }
            if (marker == 225 && starts(payload, XMP)) { if (++xmp > 1) throw new IOException("Multiple XMP segments"); continue; }
            if (marker == 225 && starts(payload, EXTENDED)) throw new IOException("Extended XMP requires review");
            if (marker == 237 && (checkDescription || checkCaptureTime))
                IptcEditConflictGuard.check(payload, checkDescription, checkCaptureTime);
            if (marker >= 224 && marker <= 239 || marker == 254) {
                StringBuilder hex = new StringBuilder(); for (byte b : MessageDigest.getInstance("SHA-256").digest(payload)) hex.append(String.format(Locale.ROOT, "%02x", b & 255));
                result.add(marker + ":" + payload.length + ":" + hex);
            }
        }
    }
}
