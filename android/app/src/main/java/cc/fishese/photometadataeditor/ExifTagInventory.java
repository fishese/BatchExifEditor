package cc.fishese.photometadataeditor;

import java.io.BufferedInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/** Narrow EXIF comparison aid for staged copies; not a complete validator. */
final class ExifTagInventory {
    static final class Tag {
        final int format; final long count; private final byte[] value;
        Tag(int format, long count, byte[] value) { this.format = format; this.count = count; this.value = value.clone(); }
        byte[] bytes() { return value.clone(); }
        boolean same(Tag other) { return other != null && format == other.format && count == other.count && Arrays.equals(value, other.value); }
        boolean isEmptyAsciiText() {
            if (format != 2 || count != value.length) return false;
            for (byte item : value) {
                if (item != 0 && item != ' ' && item != '\t' && item != '\r' && item != '\n') return false;
            }
            return true;
        }
        boolean sameExifVersionReencoded(Tag other) {
            if (other == null || format != 7 || other.format != 2 || count != 4 || other.count != 4 || value.length != 4 || !Arrays.equals(value, other.value)) return false;
            for (byte digit : value) if (digit < '0' || digit > '9') return false;
            return true;
        }
        long unsigned(boolean little) throws IOException {
            if (count != 1 || (format != 3 && format != 4)) throw new IOException("Unsupported dimension");
            return integer(value, 0, value.length, little);
        }
    }
    static final class Inventory {
        final boolean exif, littleEndian; final Map<String, Tag> tags;
        Inventory(boolean exif, boolean littleEndian, Map<String, Tag> tags) { this.exif = exif; this.littleEndian = littleEndian; this.tags = Collections.unmodifiableMap(new TreeMap<>(tags)); }
    }
    private static final class Parser {
        final byte[] bytes; final int base = 6; final boolean little; final Map<String, Tag> tags = new TreeMap<>(); final Set<Long> visited = new HashSet<>(); int entries;
        Parser(byte[] bytes) throws IOException {
            this.bytes = bytes;
            if (bytes.length < 14) throw new IOException("Truncated EXIF");
            little = bytes[6] == 'I' && bytes[7] == 'I'; boolean big = bytes[6] == 'M' && bytes[7] == 'M';
            if ((!little && !big) || integer(bytes, 8, 2, little) != 42) throw new IOException("Unsupported TIFF");
        }
        long number(int offset, int size) throws IOException { return integer(bytes, offset, size, little); }
        byte[] value(int entry, int format, long count) throws IOException {
            int size;
            switch (format) {
                case 1: case 2: case 6: case 7: size = 1; break;
                case 3: case 8: size = 2; break;
                case 4: case 9: case 11: case 13: size = 4; break;
                case 5: case 10: case 12: size = 8; break;
                default: throw new IOException("Unsupported TIFF field type");
            }
            if (count < 1 || count > (bytes.length / size)) throw new IOException("Invalid TIFF field count");
            int length = (int) count * size; long start = length <= 4 ? entry + 8L : base + number(entry + 8, 4);
            if (start < base || start + length > bytes.length) throw new IOException("Invalid TIFF field offset");
            return Arrays.copyOfRange(bytes, (int) start, (int) start + length);
        }
        void ifd(long relative, String name, boolean allowNext) throws IOException {
            if (relative < 8 || relative > bytes.length - base - 2L || !visited.add(relative)) throw new IOException("Invalid or repeated IFD");
            int start = base + (int) relative, count = (int) number(start, 2); entries += count;
            long end = (long) start + 2 + 12L * count; if (entries > 4096 || end + 4 > bytes.length) throw new IOException("Unsupported IFD size");
            long next = number((int) end, 4), thumbnailOffset = -1, thumbnailLength = -1;
            List<long[]> children = new ArrayList<>();
            for (int i = 0; i < count; i++) {
                int entry = start + 2 + 12 * i, tag = (int) number(entry, 2), format = (int) number(entry + 2, 2); long countValue = number(entry + 4, 4);
                String key = name + ":" + String.format(java.util.Locale.ROOT, "%04x", tag);
                if (tags.containsKey(key)) throw new IOException("Duplicate EXIF tag");
                byte[] raw = value(entry, format, countValue);
                boolean pointer = name.equals("IFD0") && (tag == 0x8769 || tag == 0x8825) || name.equals("EXIF") && tag == 0xa005;
                if (name.equals("IFD0") && tag == 0x014a) throw new IOException("Unsupported sub-IFD list");
                if (pointer) {
                    if ((format != 4 && format != 13) || countValue != 1) throw new IOException("Invalid IFD pointer");
                    long child = integer(raw, 0, 4, little); children.add(new long[]{tag, child}); raw = new byte[0];
                }
                if (name.equals("IFD1") && (tag == 0x0111 || tag == 0x0117)) throw new IOException("Unsupported thumbnail strips");
                if (name.equals("IFD1") && (tag == 0x0201 || tag == 0x0202)) {
                    if (format != 4 || countValue != 1) throw new IOException("Unsupported thumbnail pointer");
                    long value = integer(raw, 0, 4, little);
                    if (tag == 0x0201) { thumbnailOffset = value; raw = new byte[0]; } else thumbnailLength = value;
                }
                tags.put(key, new Tag(format, countValue, raw));
            }
            if ((thumbnailOffset < 0) != (thumbnailLength < 0)) throw new IOException("Incomplete thumbnail pointer");
            if (thumbnailOffset >= 0) {
                long begin = base + thumbnailOffset;
                if (thumbnailLength < 1 || begin < base || begin + thumbnailLength > bytes.length) throw new IOException("Invalid thumbnail bytes");
                tags.put("IFD1:thumbnail-bytes", new Tag(7, thumbnailLength, Arrays.copyOfRange(bytes, (int) begin, (int) (begin + thumbnailLength))));
            }
            for (long[] child : children) ifd(child[1], child[0] == 0x8769 ? "EXIF" : child[0] == 0x8825 ? "GPS" : "INTEROP", false);
            if (next != 0) { if (!allowNext) throw new IOException("Unsupported IFD chain"); ifd(next, "IFD1", false); }
        }
    }
    private static long integer(byte[] bytes, int offset, int size, boolean little) throws IOException {
        if (offset < 0 || size < 1 || size > 4 || (long) offset + size > bytes.length) throw new IOException("Truncated TIFF");
        long value = 0; for (int i = 0; i < size; i++) value = (value << 8) | (bytes[little ? offset + size - 1 - i : offset + i] & 255); return value;
    }
    static Inventory inspectPayload(byte[] payload) throws IOException {
        Parser parser = new Parser(payload);
        parser.ifd(parser.number(10, 4), "IFD0", true);
        return new Inventory(true, parser.little, parser.tags);
    }
    private static int read(InputStream in) throws IOException { int value = in.read(); if (value < 0) throw new IOException("Truncated JPEG"); return value; }
    static Inventory inspect(InputStream source) throws IOException {
        if (source == null) throw new IllegalArgumentException("Missing JPEG");
        InputStream in = new BufferedInputStream(source, 8192); if (read(in) != 255 || read(in) != 216) throw new IOException("Not a JPEG");
        Inventory result = new Inventory(false, false, Collections.emptyMap());
        while (true) {
            if (read(in) != 255) throw new IOException("Unsupported JPEG header");
            int marker; do { marker = read(in); } while (marker == 255);
            if (marker == 218) return result;
            if (marker == 0 || marker == 216 || marker == 217 || marker >= 208 && marker <= 215 || marker == 1) throw new IOException("Unsupported JPEG marker");
            int length = (read(in) << 8) | read(in); if (length < 2) throw new IOException("Invalid JPEG segment");
            byte[] payload = new byte[length - 2]; int offset = 0;
            while (offset < payload.length) { int n = in.read(payload, offset, payload.length - offset); if (n <= 0) throw new IOException("Truncated JPEG segment"); offset += n; }
            if (marker == 225 && payload.length >= 6 && payload[0] == 'E' && payload[1] == 'x' && payload[2] == 'i' && payload[3] == 'f' && payload[4] == 0 && payload[5] == 0) {
                if (result.exif) throw new IOException("Multiple EXIF segments");
                result = inspectPayload(payload);
            }
        }
    }
    // Accept only a correct new frame dimension and the user-approved EXIF
    // version type re-encoding with all four version bytes unchanged.
    static List<String> unexpected(Inventory before, Inventory after, JpegFrameDimensions.Result frame) throws IOException {
        if (before == null || after == null || frame == null) throw new IllegalArgumentException("Missing inventory");
        List<String> differences = new ArrayList<>();
        if (before.exif && after.exif && before.littleEndian != after.littleEndian) differences.add("byte-order");
        Set<String> keys = new java.util.TreeSet<>(); keys.addAll(before.tags.keySet()); keys.addAll(after.tags.keySet());
        for (String key : keys) {
            Tag old = before.tags.get(key), current = after.tags.get(key);
            if (old == null && current != null && (key.equals("IFD0:0100") || key.equals("IFD0:0101"))) {
                try { if (current.unsigned(after.littleEndian) == (key.endsWith("0100") ? frame.width : frame.height)) continue; } catch (IOException ignored) {}
            }
            if (key.equals("EXIF:9000") && old != null && old.sameExifVersionReencoded(current)) continue;
            if (old == null || !old.same(current)) differences.add(key);
        }
        return Collections.unmodifiableList(differences);
    }
}
