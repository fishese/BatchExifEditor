package cc.fishese.photometadataeditor;

import java.io.BufferedInputStream;
import java.io.IOException;
import java.io.InputStream;

/** Read-only, conservative EXIF dimension capture for staged-writer experiments. */
final class ExifIfd0Dimensions {
    static final class Result {
        final Integer width, height; final boolean thumbnailIfd, littleEndian;
        final long widthOffset, heightOffset; final int widthFormat, heightFormat;
        Result(Integer width, Integer height, boolean thumbnailIfd, boolean littleEndian, long widthOffset, long heightOffset, int widthFormat, int heightFormat) {
            this.width = width; this.height = height; this.thumbnailIfd = thumbnailIfd; this.littleEndian = littleEndian;
            this.widthOffset = widthOffset; this.heightOffset = heightOffset; this.widthFormat = widthFormat; this.heightFormat = heightFormat;
        }
    }
    private static final class PositionedInput extends java.io.FilterInputStream {
        long position;
        PositionedInput(InputStream in) { super(in); }
        @Override public int read() throws IOException { int value = in.read(); if (value >= 0) position++; return value; }
        @Override public int read(byte[] bytes, int offset, int length) throws IOException { int count = in.read(bytes, offset, length); if (count > 0) position += count; return count; }
    }
    private static int readByte(InputStream in) throws IOException { int value = in.read(); if (value < 0) throw new IOException("Truncated JPEG"); return value; }
    private static long integer(byte[] bytes, int offset, int count, boolean little) throws IOException {
        if (offset < 0 || count < 1 || (long) offset + count > bytes.length) throw new IOException("Truncated TIFF");
        long result = 0;
        for (int i = 0; i < count; i++) { int at = little ? offset + count - 1 - i : offset + i; result = (result << 8) | (bytes[at] & 255); }
        return result;
    }
    private static boolean exif(byte[] bytes) {
        return bytes.length >= 6 && bytes[0] == 'E' && bytes[1] == 'x' && bytes[2] == 'i' && bytes[3] == 'f' && bytes[4] == 0 && bytes[5] == 0;
    }
    private static Result parse(byte[] bytes, long payloadOffset) throws IOException {
        int base = 6;
        if (bytes.length < base + 8) throw new IOException("Truncated TIFF");
        boolean little = bytes[base] == 'I' && bytes[base + 1] == 'I';
        boolean big = bytes[base] == 'M' && bytes[base + 1] == 'M';
        if ((!little && !big) || integer(bytes, base + 2, 2, little) != 42) throw new IOException("Unsupported TIFF");
        long relative = integer(bytes, base + 4, 4, little);
        if (relative < 8 || relative > bytes.length - base - 2L) throw new IOException("Invalid IFD0 offset");
        int start = base + (int) relative, count = (int) integer(bytes, start, 2, little);
        long next = (long) start + 2 + 12L * count;
        if (next + 4 > bytes.length) throw new IOException("Truncated IFD0");
        long thumbnailOffset = integer(bytes, (int) next, 4, little);
        if (thumbnailOffset != 0) {
            if (thumbnailOffset < next + 4 - base || thumbnailOffset > bytes.length - base - 2L) throw new IOException("Invalid thumbnail IFD");
            int thumbnail = base + (int) thumbnailOffset, entries = (int) integer(bytes, thumbnail, 2, little);
            long tail = (long) thumbnail + 2 + 12L * entries;
            if (tail + 4 > bytes.length || integer(bytes, (int) tail, 4, little) != 0) throw new IOException("Unsupported thumbnail IFD chain");
        }
        Integer width = null, height = null; long widthOffset = -1, heightOffset = -1; int widthFormat = 0, heightFormat = 0;
        for (int i = 0; i < count; i++) {
            int entry = start + 2 + 12 * i, tag = (int) integer(bytes, entry, 2, little);
            if (tag != 0x0100 && tag != 0x0101) continue;
            if (tag == 0x0100 && width != null || tag == 0x0101 && height != null) throw new IOException("Duplicate dimension");
            long format = integer(bytes, entry + 2, 2, little), elements = integer(bytes, entry + 4, 4, little);
            if ((format != 3 && format != 4) || elements != 1) throw new IOException("Unsupported dimension representation");
            long value = integer(bytes, entry + 8, format == 3 ? 2 : 4, little);
            if (value < 1 || value > Integer.MAX_VALUE) throw new IOException("Invalid dimension");
            if (tag == 0x0100) { width = (int) value; widthOffset = payloadOffset + entry + 8; widthFormat = (int) format; }
            else { height = (int) value; heightOffset = payloadOffset + entry + 8; heightFormat = (int) format; }
        }
        return new Result(width, height, thumbnailOffset != 0, little, widthOffset, heightOffset, widthFormat, heightFormat);
    }
    static Result read(InputStream source) throws IOException {
        if (source == null) throw new IllegalArgumentException("Missing JPEG");
        PositionedInput in = new PositionedInput(new BufferedInputStream(source, 8192));
        if (readByte(in) != 0xff || readByte(in) != 0xd8) throw new IOException("Not a JPEG");
        Result result = new Result(null, null, false, false, -1, -1, 0, 0); boolean found = false;
        while (true) {
            if (readByte(in) != 0xff) throw new IOException("Unsupported JPEG header");
            int marker; do { marker = readByte(in); } while (marker == 0xff);
            if (marker == 0xda) return result;
            if (marker == 0 || marker == 0xd8 || marker == 0xd9 || marker >= 0xd0 && marker <= 0xd7 || marker == 1) throw new IOException("Unsupported JPEG marker");
            int length = (readByte(in) << 8) | readByte(in); if (length < 2) throw new IOException("Invalid JPEG segment");
            long payloadOffset = in.position; byte[] payload = new byte[length - 2]; int offset = 0;
            while (offset < payload.length) { int n = in.read(payload, offset, payload.length - offset); if (n <= 0) throw new IOException("Truncated JPEG segment"); offset += n; }
            if (marker == 0xe1 && exif(payload)) {
                if (found) throw new IOException("Multiple EXIF segments");
                found = true; result = parse(payload, payloadOffset);
            }
        }
    }
}
