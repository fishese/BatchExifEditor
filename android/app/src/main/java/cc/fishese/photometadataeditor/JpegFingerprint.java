package cc.fishese.photometadataeditor;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.security.MessageDigest;

/** Streaming jpeg-coded-image-v1 prototype; not a full JPEG validator. */
final class JpegFingerprint {
  private static final class Reader {
    final InputStream source; int reads;
    Reader(InputStream source) { this.source = new BufferedInputStream(source, 65536); }
    int read() throws Exception {
      if ((reads++ & 8191) == 0 && Thread.currentThread().isInterrupted()) throw new InterruptedException();
      return source.read();
    }
    int read(byte[] bytes) throws Exception {
      if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
      return source.read(bytes);
    }
  }
  private static int required(Reader in) throws Exception {
    int value = in.read(); if (value < 0) throw new Exception("Truncated JPEG"); return value;
  }
  private static String hex(byte[] data) {
    StringBuilder b = new StringBuilder(); for (byte x : data) b.append(String.format(java.util.Locale.ROOT, "%02x", x & 255)); return b.toString();
  }
  private static void flush(MessageDigest digest, ByteArrayOutputStream data) {
    if (data.size() > 0) { digest.update(data.toByteArray()); data.reset(); }
  }
  static String hash(InputStream source) throws Exception {
    return hash(source, false);
  }
  // Optional writer-spike guard: metadata between scans is not yet reconciled.
  static String hash(InputStream source, boolean rejectPostScanMetadata) throws Exception {
    Reader in = new Reader(source);
    MessageDigest coded = MessageDigest.getInstance("SHA-256"), trailer = MessageDigest.getInstance("SHA-256");
    if (required(in) != 0xff || required(in) != 0xd8) throw new Exception("Missing JPEG SOI");
    boolean frame = false, scan = false; int scans = 0, frameType = 0, restartInterval = 0, expectedRestart = 0; long trailerLength = 0;
    java.util.Set<Integer> components = new java.util.HashSet<>();
    while (true) {
      int marker;
      if (scan) {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream(8192);
        while (true) {
          int b = required(in);
          if (b != 0xff) bytes.write(b);
          else {
            int n = required(in), fill = 0;
            while (n == 0xff) { fill++; n = required(in); }
            if (n == 0 || (n >= 0xd0 && n <= 0xd7)) {
              if (n != 0) { if (restartInterval == 0 || n != 0xd0 + expectedRestart) throw new Exception("Invalid restart marker"); expectedRestart = (expectedRestart + 1) % 8; }
              bytes.write(0xff); for (int i = 0; i < fill; i++) bytes.write(0xff); bytes.write(n);
            } else { flush(coded, bytes); marker = n; scan = false; break; }
          }
          if (bytes.size() >= 8192) flush(coded, bytes);
        }
      } else {
        if (required(in) != 0xff) throw new Exception("Expected JPEG marker");
        do { marker = required(in); } while (marker == 0xff);
      }
      if (marker == 0xd9) {
        if (!frame || scans == 0) throw new Exception("No supported frame and scan");
        byte[] block = new byte[8192]; int n;
        while ((n = in.read(block)) != -1) { if (Thread.currentThread().isInterrupted()) throw new InterruptedException(); trailer.update(block, 0, n); trailerLength += n; }
        return hex(coded.digest()) + " " + trailerLength + " " + hex(trailer.digest());
      }
      if (marker == 0 || marker == 0xd8 || marker == 1 || (marker >= 0xd0 && marker <= 0xd7)) throw new Exception("Unexpected standalone marker");
      if (rejectPostScanMetadata && scans > 0 && ((marker >= 0xe0 && marker <= 0xef) || marker == 0xfe)) throw new Exception("Unsupported metadata after first scan");
      int hi = required(in), lo = required(in), length = (hi << 8) | lo;
      if (length < 2) throw new Exception("Invalid segment length");
      byte[] payload = new byte[length - 2];
      for (int i = 0; i < payload.length; i++) payload[i] = (byte) required(in);
      if (marker == 0xc0 || marker == 0xc2) {
        if (frame || payload.length < 6 || (payload[0] & 255) != 8 || ((payload[1] & 255) * 256 + (payload[2] & 255)) == 0 || ((payload[3] & 255) * 256 + (payload[4] & 255)) == 0) throw new Exception("Unsupported or invalid frame");
        int count = payload[5] & 255;
        if (count < 1 || count > 4 || payload.length != 6 + 3 * count) throw new Exception("Invalid frame components");
        for (int i = 0; i < count; i++) {
          int id = payload[6 + 3 * i] & 255, sampling = payload[7 + 3 * i] & 255, table = payload[8 + 3 * i] & 255;
          if (components.contains(id) || (sampling >> 4) < 1 || (sampling >> 4) > 4 || (sampling & 15) < 1 || (sampling & 15) > 4 || table > 3) throw new Exception("Invalid frame component");
          components.add(id);
        }
        frame = true; frameType = marker;
      }
      if (marker == 0xdb) {
        int i = 0;
        while (i < payload.length) {
          int table = payload[i++] & 255, precision = table >> 4, id = table & 15;
          if (precision > 1 || id > 3 || i + 64 * (precision + 1) > payload.length) throw new Exception("Invalid quantization table");
          for (int n = 0; n < 64; n++) { int value = precision != 0 ? ((payload[i] & 255) << 8) | (payload[i + 1] & 255) : payload[i] & 255; if (value == 0) throw new Exception("Invalid quantization value"); i += precision + 1; }
        }
        if (payload.length == 0) throw new Exception("Empty quantization table");
      }
      if (marker == 0xc4) {
        int i = 0;
        while (i < payload.length) {
          int table = payload[i++] & 255;
          if ((table >> 4) > 1 || (table & 15) > 3 || i + 16 > payload.length) throw new Exception("Invalid Huffman table");
          int symbols = 0, available = 1;
          for (int n = 0; n < 16; n++) { int count = payload[i++] & 255; symbols += count; available = available * 2 - count; if (available < 0) throw new Exception("Oversubscribed Huffman table"); }
          if (symbols == 0 || symbols > 256 || i + symbols > payload.length) throw new Exception("Invalid Huffman symbols");
          i += symbols;
        }
        if (payload.length == 0) throw new Exception("Empty Huffman table");
      }
      if (marker == 0xdd) { if (payload.length != 2) throw new Exception("Invalid restart interval"); restartInterval = ((payload[0] & 255) << 8) | (payload[1] & 255); }
      if (marker == 0xda) {
        if (!frame || payload.length < 4) throw new Exception("Invalid scan");
        int count = payload[0] & 255;
        if (count < 1 || count > 4 || payload.length != 1 + 2 * count + 3) throw new Exception("Invalid scan components");
        java.util.Set<Integer> used = new java.util.HashSet<>();
        for (int i = 0; i < count; i++) { int id = payload[1 + 2 * i] & 255, tables = payload[2 + 2 * i] & 255; if (!components.contains(id) || used.contains(id) || (tables >> 4) > 3 || (tables & 15) > 3) throw new Exception("Invalid scan component"); used.add(id); }
        int start = payload[1 + 2 * count] & 255, end = payload[2 + 2 * count] & 255, approximation = payload[3 + 2 * count] & 255, high = approximation >> 4, low = approximation & 15;
        if (frameType == 0xc0 ? start != 0 || end != 63 || approximation != 0 : start > end || end > 63 || (start == 0 && end != 0) || (start > 0 && count != 1) || high > 13 || low > 13 || (high != 0 && high != low + 1)) throw new Exception("Invalid scan parameters");
        scan = true; scans++; expectedRestart = 0;
      }
      boolean include = marker == 0xc0 || marker == 0xc2 || marker == 0xc4 || marker == 0xdb || marker == 0xdd || marker == 0xda;
      if (include) { coded.update(new byte[] {(byte)0xff, (byte)marker, (byte)hi, (byte)lo}); coded.update(payload); }
      else if (!((marker >= 0xe0 && marker <= 0xef) || marker == 0xfe)) throw new Exception("Unsupported JPEG marker");
    }
  }
}
