package cc.fishese.photometadataeditor;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Arrays;
import java.util.Map;
import java.util.TreeMap;

/** Preserves selected original EXIF fields in a private draft candidate. */
final class OptionalExifPreserver {
    private static final byte[] SIGNATURE = {'E', 'x', 'i', 'f', 0, 0};
    private static final String WIDTH = "IFD0:0100", HEIGHT = "IFD0:0101";
    private static final class Field {
        final String key; final int tag, format, count;
        Field(String key, int tag, int format, int count) { this.key = key; this.tag = tag; this.format = format; this.count = count; }
    }
    private static final Field RATING = new Field("IFD0:4746", 0x4746, 3, 1);
    private static final Field VERSION = new Field("INTEROP:0002", 0x0002, 7, 4);
    private static final Field[] ENVIRONMENT = {
        new Field("EXIF:9400", 0x9400, 10, 1), new Field("EXIF:9402", 0x9402, 5, 1),
        new Field("EXIF:9403", 0x9403, 10, 1), new Field("EXIF:9404", 0x9404, 5, 1)
    };
    private static final class Ifd {
        final TreeMap<Integer, byte[]> entries = new TreeMap<>(); final long next;
        Ifd(long next) { this.next = next; }
    }
    private static long number(byte[] data, int offset, int length, boolean little) throws IOException {
        if (offset < 0 || length < 1 || length > 4 || (long) offset + length > data.length) throw new IOException("Invalid EXIF offset");
        long result = 0;
        for (int i = 0; i < length; i++) result = (result << 8) | (data[little ? offset + length - i - 1 : offset + i] & 255);
        return result;
    }
    private static void put(byte[] data, int offset, int length, long value, boolean little) throws IOException {
        if (offset < 0 || length < 1 || length > 4 || (long) offset + length > data.length || value < 0 || value >= (1L << (8 * length))) throw new IOException("Invalid EXIF value");
        for (int i = 0; i < length; i++) data[offset + (little ? i : length - i - 1)] = (byte) (value >>> (8 * i));
    }
    private static Ifd readIfd(byte[] tiff, long offset, boolean little, boolean allowNext) throws IOException {
        if (offset < 8 || offset > tiff.length - 2L) throw new IOException("Invalid EXIF directory");
        int start = (int) offset, count = (int) number(tiff, start, 2, little);
        long end = start + 2L + count * 12L;
        if (count > 4096 || end + 4 > tiff.length) throw new IOException("Invalid EXIF directory size");
        long next = number(tiff, (int) end, 4, little);
        if (!allowNext && next != 0) throw new IOException("Unsupported EXIF directory chain");
        Ifd ifd = new Ifd(next);
        for (int i = 0; i < count; i++) {
            int index = start + 2 + i * 12, tag = (int) number(tiff, index, 2, little);
            if (ifd.entries.put(tag, Arrays.copyOfRange(tiff, index, index + 12)) != null) throw new IOException("Duplicate EXIF tag");
        }
        return ifd;
    }
    private static long pointer(byte[] entry, boolean little) throws IOException {
        if (entry == null || (number(entry, 2, 2, little) != 4 && number(entry, 2, 2, little) != 13) || number(entry, 4, 4, little) != 1)
            throw new IOException("Unsupported EXIF directory pointer");
        return number(entry, 8, 4, little);
    }
    private static void align(ByteArrayOutputStream out) { if ((out.size() & 1) != 0) out.write(0); }
    private static byte[] newEntry(ByteArrayOutputStream out, Field field, ExifTagInventory.Tag tag, boolean little) throws IOException {
        byte[] value = tag.bytes(), entry = new byte[12];
        put(entry, 0, 2, field.tag, little); put(entry, 2, 2, field.format, little); put(entry, 4, 4, field.count, little);
        if (value.length <= 4) System.arraycopy(value, 0, entry, 8, value.length);
        else { align(out); put(entry, 8, 4, out.size(), little); out.write(value); }
        return entry;
    }
    private static long appendIfd(ByteArrayOutputStream out, Ifd ifd, boolean little) throws IOException {
        if (ifd.entries.size() > 4096) throw new IOException("Too many EXIF fields");
        align(out); long offset = out.size(); byte[] data = new byte[2 + ifd.entries.size() * 12 + 4];
        put(data, 0, 2, ifd.entries.size(), little); int position = 2;
        for (Map.Entry<Integer, byte[]> entry : ifd.entries.entrySet()) { System.arraycopy(entry.getValue(), 0, data, position, 12); position += 12; }
        put(data, position, 4, ifd.next, little); out.write(data); return offset;
    }
    private static ExifTagInventory.Tag missing(ExifTagInventory.Inventory original, ExifTagInventory.Inventory current, Field field) {
        ExifTagInventory.Tag tag = original.tags.get(field.key);
        int bytes = field.format == 3 ? 2 : field.format == 7 ? 4 : 8;
        return tag != null && !current.tags.containsKey(field.key) && tag.format == field.format && tag.count == field.count && tag.bytes().length == bytes ? tag : null;
    }
    private static boolean dimensionChanged(ExifTagInventory.Inventory original, ExifTagInventory.Inventory current, String key) {
        ExifTagInventory.Tag before = original.tags.get(key), after = current.tags.get(key);
        return before != null && after != null && !before.same(after);
    }
    private static byte[] preserveDimensions(byte[] payload, ExifTagInventory.Inventory original,
                                             ExifTagInventory.Inventory current, JpegFrameDimensions.Result frame) throws IOException {
        boolean little = current.littleEndian;
        int ifd0 = SIGNATURE.length + (int) number(payload, 10, 4, little);
        int count = (int) number(payload, ifd0, 2, little);
        byte[] replacement = null;
        for (int i = 0; i < count; i++) {
            int entry = ifd0 + 2 + 12 * i;
            int tag = (int) number(payload, entry, 2, little);
            String key = tag == 0x0100 ? WIDTH : tag == 0x0101 ? HEIGHT : null;
            if (key == null || !dimensionChanged(original, current, key)) continue;
            ExifTagInventory.Tag before = original.tags.get(key), after = current.tags.get(key);
            int encodedDimension = tag == 0x0100 ? frame.width : frame.height;
            // Restore the exact original type and value only for frame-derived replacements.
            if (before.unsigned(little) == 0 || after.unsigned(little) != encodedDimension) continue;
            if (replacement == null) replacement = payload.clone();
            put(replacement, entry + 2, 2, before.format, little);
            byte[] value = before.bytes();
            Arrays.fill(replacement, entry + 8, entry + 12, (byte) 0);
            System.arraycopy(value, 0, replacement, entry + 8, value.length);
        }
        return replacement;
    }
    /** Returns null when no supported absent fields can safely be added. */
    static byte[] preservePayload(byte[] payload, ExifTagInventory.Inventory original, ExifTagInventory.Inventory current) throws IOException {
        if (payload == null || original == null || current == null || !original.exif || !current.exif || original.littleEndian != current.littleEndian
            || payload.length < 14 || !starts(payload, SIGNATURE)) return null;
        boolean little = current.littleEndian;
        byte[] tiff = Arrays.copyOfRange(payload, 6, payload.length);
        if ((little && !(tiff[0] == 'I' && tiff[1] == 'I')) || (!little && !(tiff[0] == 'M' && tiff[1] == 'M')) || number(tiff, 2, 2, little) != 42) return null;
        Ifd ifd0 = readIfd(tiff, number(tiff, 4, 4, little), little, true);
        ExifTagInventory.Tag rating = missing(original, current, RATING), version = missing(original, current, VERSION);
        boolean wantsExif = version != null;
        for (Field field : ENVIRONMENT) wantsExif |= missing(original, current, field) != null;
        byte[] exifPointer = ifd0.entries.get(0x8769);
        if (exifPointer == null) { wantsExif = false; version = null; }
        if (rating == null && !wantsExif) return null;
        ByteArrayOutputStream out = new ByteArrayOutputStream(); out.write(tiff);
        if (wantsExif) {
            Ifd exif = readIfd(tiff, pointer(exifPointer, little), little, false);
            if (version != null) {
                byte[] interopPointer = exif.entries.get(0xa005);
                Ifd interop = interopPointer == null ? new Ifd(0) : readIfd(tiff, pointer(interopPointer, little), little, false);
                interop.entries.put(VERSION.tag, newEntry(out, VERSION, version, little));
                long offset = appendIfd(out, interop, little);
                if (interopPointer == null) {
                    interopPointer = new byte[12]; put(interopPointer, 0, 2, 0xa005, little); put(interopPointer, 2, 2, 4, little); put(interopPointer, 4, 4, 1, little);
                }
                put(interopPointer, 8, 4, offset, little); exif.entries.put(0xa005, interopPointer);
            }
            for (Field field : ENVIRONMENT) {
                ExifTagInventory.Tag tag = missing(original, current, field);
                if (tag != null) exif.entries.put(field.tag, newEntry(out, field, tag, little));
            }
            long offset = appendIfd(out, exif, little); put(exifPointer, 8, 4, offset, little); ifd0.entries.put(0x8769, exifPointer);
        }
        if (rating != null) ifd0.entries.put(RATING.tag, newEntry(out, RATING, rating, little));
        long offset = appendIfd(out, ifd0, little); byte[] rebuilt = out.toByteArray(); put(rebuilt, 4, 4, offset, little);
        if (rebuilt.length + SIGNATURE.length > 65533) return null;
        ByteArrayOutputStream result = new ByteArrayOutputStream(); result.write(SIGNATURE); result.write(rebuilt); return result.toByteArray();
    }
    private static boolean starts(byte[] bytes, byte[] prefix) {
        if (bytes.length < prefix.length) return false;
        for (int i = 0; i < prefix.length; i++) if (bytes[i] != prefix[i]) return false;
        return true;
    }
    private static int read(InputStream in) throws IOException { int b = in.read(); if (b < 0) throw new IOException("Truncated JPEG"); return b; }
    private static byte[] readExif(Path path) throws IOException {
        try (InputStream in = new BufferedInputStream(Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS))) {
            if (read(in) != 255 || read(in) != 216) throw new IOException("Not a JPEG");
            while (true) {
                if (read(in) != 255) throw new IOException("Invalid JPEG marker");
                int marker; do { marker = read(in); } while (marker == 255);
                if (marker == 218) return null;
                if (marker == 0 || marker == 216 || marker == 217 || marker >= 208 && marker <= 215 || marker == 1) throw new IOException("Unsupported JPEG marker");
                int size = (read(in) << 8) | read(in); if (size < 2) throw new IOException("Invalid JPEG segment");
                byte[] payload = new byte[size - 2]; int pos = 0;
                while (pos < payload.length) { int n = in.read(payload, pos, payload.length - pos); if (n <= 0) throw new IOException("Truncated JPEG segment"); pos += n; }
                if (marker == 225 && starts(payload, SIGNATURE)) return payload;
            }
        }
    }
    private static void rewrite(Path staged, Path candidate, byte[] replacement) throws Exception {
        boolean created = false, complete = false;
        try {
            try (InputStream in = new BufferedInputStream(Files.newInputStream(staged, LinkOption.NOFOLLOW_LINKS));
                 FileChannel file = FileChannel.open(candidate, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)) {
                created = true; OutputStream out = Channels.newOutputStream(file);
                int a = read(in), b = read(in); if (a != 255 || b != 216) throw new IOException("Not a JPEG"); out.write(a); out.write(b);
                boolean replaced = false;
                while (true) {
                    if (Thread.currentThread().isInterrupted()) throw new InterruptedException("EXIF preservation cancelled");
                    if (read(in) != 255) throw new IOException("Invalid JPEG marker"); out.write(255);
                    int marker; do { marker = read(in); out.write(marker); } while (marker == 255);
                    if (marker == 218) {
                        if (!replaced) throw new IOException("EXIF unavailable");
                        byte[] buffer = new byte[64 * 1024]; int n;
                        while ((n = in.read(buffer)) != -1) { if (Thread.currentThread().isInterrupted()) throw new InterruptedException("EXIF preservation cancelled"); if (n > 0) out.write(buffer, 0, n); }
                        break;
                    }
                    if (marker == 0 || marker == 216 || marker == 217 || marker >= 208 && marker <= 215 || marker == 1) throw new IOException("Unsupported JPEG marker");
                    int size = (read(in) << 8) | read(in); if (size < 2) throw new IOException("Invalid JPEG segment");
                    byte[] payload = new byte[size - 2]; int pos = 0;
                    while (pos < payload.length) { int n = in.read(payload, pos, payload.length - pos); if (n <= 0) throw new IOException("Truncated JPEG segment"); pos += n; }
                    if (marker == 225 && starts(payload, SIGNATURE)) {
                        if (replaced) throw new IOException("Multiple EXIF segments");
                        payload = replacement; size = payload.length + 2; replaced = true;
                    }
                    out.write(size >> 8); out.write(size & 255); out.write(payload);
                }
                out.flush(); file.force(true);
            }
            complete = true;
        } finally { if (created && !complete) Files.deleteIfExists(candidate); }
    }
    static Path createCandidate(Path directory, Path reference, Path staged, String id) throws Exception {
        if (id == null || !id.matches("[a-f0-9]{32}")) throw new IllegalArgumentException("Invalid stage ID");
        if (!Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)
            || !Files.isRegularFile(reference, LinkOption.NOFOLLOW_LINKS)
            || !Files.isRegularFile(staged, LinkOption.NOFOLLOW_LINKS))
            throw new IOException("Private draft required");
        Path dir = directory.toRealPath();
        Path realRef = reference.toRealPath(), realStaged = staged.toRealPath();
        Path siblingBackups = dir.getParent() != null ? dir.getParent().resolve("backups") : null;
        boolean validRef = dir.equals(realRef.getParent()) && reference.getFileName().toString().equals(id + ".reference.jpg")
            || siblingBackups != null && Files.isDirectory(siblingBackups, LinkOption.NOFOLLOW_LINKS)
                && siblingBackups.toRealPath().equals(realRef.getParent())
                && reference.getFileName().toString().equals(id + ".data");
        if (!validRef || !dir.equals(realStaged.getParent())
            || !staged.getFileName().toString().equals(id + ".description.jpg")) throw new IOException("Private draft required");
        ExifTagInventory.Inventory before;
        try (InputStream in = Files.newInputStream(reference, LinkOption.NOFOLLOW_LINKS)) { before = ExifTagInventory.inspect(in); }
        byte[] payload = readExif(staged);
        if (payload == null || !before.exif) return null;
        ExifTagInventory.Inventory after = ExifTagInventory.inspectPayload(payload);
        if (before.littleEndian != after.littleEndian) return null;
        byte[] dimensions = null;
        if (dimensionChanged(before, after, WIDTH) || dimensionChanged(before, after, HEIGHT)) {
            try (InputStream in = Files.newInputStream(reference, LinkOption.NOFOLLOW_LINKS)) {
                dimensions = preserveDimensions(payload, before, after, JpegFrameDimensions.inspect(in));
            }
        }
        byte[] replacement = preservePayload(dimensions == null ? payload : dimensions, before, after);
        if (replacement == null) replacement = dimensions;
        if (replacement == null) return null;
        Path candidate = dir.resolve(id + ".preserve.partial");
        rewrite(staged, candidate, replacement); return candidate;
    }
}
