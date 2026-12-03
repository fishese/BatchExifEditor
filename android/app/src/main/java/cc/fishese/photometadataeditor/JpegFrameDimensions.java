package cc.fishese.photometadataeditor;

import java.io.BufferedInputStream;
import java.io.IOException;
import java.io.InputStream;

/** Reads encoded frame dimensions, independently of metadata tags. */
final class JpegFrameDimensions {
    static final class Result { final int width, height; Result(int width, int height) { this.width = width; this.height = height; } }
    private static int read(InputStream in) throws IOException { int value = in.read(); if (value < 0) throw new IOException("Truncated JPEG"); return value; }
    private static boolean frame(int marker) {
        return marker >= 0xc0 && marker <= 0xcf && marker != 0xc4 && marker != 0xc8 && marker != 0xcc;
    }
    static Result inspect(InputStream source) throws IOException {
        if (source == null) throw new IllegalArgumentException("Missing JPEG");
        InputStream in = new BufferedInputStream(source, 8192); Result result = null;
        if (read(in) != 0xff || read(in) != 0xd8) throw new IOException("Not a JPEG");
        while (true) {
            if (read(in) != 0xff) throw new IOException("Unsupported JPEG header");
            int marker; do { marker = read(in); } while (marker == 0xff);
            if (marker == 0xda) { if (result == null) throw new IOException("Missing JPEG frame"); return result; }
            if (marker == 0 || marker == 0xd8 || marker == 0xd9 || marker >= 0xd0 && marker <= 0xd7 || marker == 1) throw new IOException("Unsupported JPEG marker");
            int length = (read(in) << 8) | read(in); if (length < 2) throw new IOException("Invalid JPEG segment");
            byte[] payload = new byte[length - 2]; int offset = 0;
            while (offset < payload.length) { int n = in.read(payload, offset, payload.length - offset); if (n <= 0) throw new IOException("Truncated JPEG segment"); offset += n; }
            if (frame(marker)) {
                if (result != null || payload.length < 6) throw new IOException("Ambiguous JPEG frames");
                int height = ((payload[1] & 255) << 8) | (payload[2] & 255), width = ((payload[3] & 255) << 8) | (payload[4] & 255), components = payload[5] & 255;
                if (width == 0 || height == 0 || components == 0 || payload.length != 6 + 3 * components) throw new IOException("Invalid JPEG frame dimensions");
                result = new Result(width, height);
            }
        }
    }
}
