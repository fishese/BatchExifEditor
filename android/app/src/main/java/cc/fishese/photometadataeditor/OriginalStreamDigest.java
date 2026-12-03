package cc.fishese.photometadataeditor;

import java.io.IOException;
import java.io.InputStream;
import java.security.MessageDigest;

/** Hashes a complete requested-original stream; never writes to the source. */
final class OriginalStreamDigest {
    static final class InvalidJpeg extends IOException { InvalidJpeg() { super("Not a JPEG"); } }
    static final class LengthChanged extends IOException { LengthChanged() { super("Source length changed"); } }

    static String read(InputStream in, long expectedSize) throws Exception {
        if (expectedSize < 2) throw new InvalidJpeg();
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        byte[] buffer = new byte[64 * 1024]; long count = 0; int first = -1, second = -1;
        while (true) {
            if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
            int n = in.read(buffer);
            if (n < 0) break;
            if (n == 0) continue;
            if (count > expectedSize - n) throw new LengthChanged();
            if (count == 0) first = buffer[0] & 0xff;
            if (count == 0 && n > 1) second = buffer[1] & 0xff;
            else if (count == 1) second = buffer[0] & 0xff;
            digest.update(buffer, 0, n); count += n;
        }
        if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
        if (count != expectedSize) throw new LengthChanged();
        if (first != 0xff || second != 0xd8) throw new InvalidJpeg();
        StringBuilder hex = new StringBuilder(64);
        for (byte b : digest.digest()) hex.append(String.format(java.util.Locale.ROOT, "%02x", b & 0xff));
        return hex.toString();
    }
}
