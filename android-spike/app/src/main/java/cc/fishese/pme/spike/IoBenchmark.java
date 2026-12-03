package cc.fishese.pme.spike;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.security.MessageDigest;
import java.util.Arrays;

/** Test-only, app-private single-file staging benchmark; not a writer or recovery engine. */
final class IoBenchmark {
  private static byte[] digest(File file) throws Exception {
    MessageDigest hash = MessageDigest.getInstance("SHA-256");
    try (InputStream in = new FileInputStream(file)) {
      byte[] buffer = new byte[65536]; int n;
      while ((n = in.read(buffer)) != -1) hash.update(buffer, 0, n);
    }
    return hash.digest();
  }
  static String run(File root, int runs) throws Exception {
    if (runs < 1 || runs > 100) throw new Exception("Invalid benchmark count");
    File source = new File(root, "input.jpg"), stage = new File(root, "pme-io-stage.jpg");
    if (stage.exists()) throw new Exception("Existing benchmark stage requires review");
    byte[] original = digest(source);
    String coded; try (InputStream in = new FileInputStream(source)) { coded = JpegFingerprint.hash(in); }
    long start = System.nanoTime();
    for (int i = 0; i < runs; i++) {
      if (!stage.createNewFile()) throw new Exception("Stage collision");
      try {
        try (InputStream in = new FileInputStream(source); FileOutputStream out = new FileOutputStream(stage)) {
          byte[] buffer = new byte[65536]; int n;
          while ((n = in.read(buffer)) != -1) out.write(buffer, 0, n);
          out.getFD().sync();
        }
        if (!Arrays.equals(original, digest(stage))) throw new Exception("Whole-file verification failed");
        try (InputStream in = new FileInputStream(stage)) { if (!coded.equals(JpegFingerprint.hash(in))) throw new Exception("Coded image verification failed"); }
      } finally { if (stage.exists() && !stage.delete()) throw new Exception("Could not remove synthetic stage"); }
    }
    if (!Arrays.equals(original, digest(source))) throw new Exception("Source changed");
    return "ioBenchmark=true runs=" + runs + " bytesEach=" + source.length() + " elapsedMs=" + ((System.nanoTime() - start) / 1_000_000L);
  }
}
