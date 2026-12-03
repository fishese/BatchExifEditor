package cc.fishese.pme.spike;

import android.os.Process;
import android.util.AtomicFile;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.Locale;
import org.json.JSONObject;

/** Synthetic app-private files only. Not a production backup or recovery engine. */
final class VerifiedBackupSpike {
  static final int SIZE = 131101;
  private static final byte[] SENTINEL = "existing fixture".getBytes(StandardCharsets.UTF_8);
  private static File file(File dir, String name) { return new File(dir, name); }
  private static void require(boolean value, String message) throws Exception { if (!value) throw new Exception(message); }
  private static String hex(byte[] bytes) { StringBuilder out = new StringBuilder(); for (byte b : bytes) out.append(String.format(Locale.ROOT, "%02x", b & 255)); return out.toString(); }
  static String hash(File input) throws Exception {
    MessageDigest digest = MessageDigest.getInstance("SHA-256");
    try (InputStream in = new FileInputStream(input)) { byte[] buffer = new byte[16384]; int n; while ((n = in.read(buffer)) != -1) digest.update(buffer, 0, n); }
    return hex(digest.digest());
  }
  static void reset(File dir) throws Exception {
    for (String name : new String[]{"source.bin", "backup.part", "backup.bin", "restore.part", "manifest.json", "manifest.json.new", "manifest.json.bak", "death-pid.txt"}) {
      File f = file(dir, name); if (f.exists() && !f.delete()) throw new Exception("Could not reset synthetic fixture");
    }
    byte[] bytes = new byte[SIZE]; for (int i = 0; i < bytes.length; i++) bytes[i] = (byte) (i * 31 + i / 97);
    try (FileOutputStream out = new FileOutputStream(file(dir, "source.bin"))) { out.write(bytes); out.getFD().sync(); }
  }
  static void crash(File dir) throws Exception {
    try (FileOutputStream out = new FileOutputStream(file(dir, "death-pid.txt"))) { out.write(Integer.toString(Process.myPid()).getBytes(StandardCharsets.UTF_8)); out.getFD().sync(); }
    Process.killProcess(Process.myPid());
    throw new Exception("Process did not terminate");
  }
  private static void writeManifest(File dir, long size, String digest, boolean injectFailure) throws Exception {
    AtomicFile atomic = new AtomicFile(file(dir, "manifest.json")); FileOutputStream out = atomic.startWrite();
    try {
      if (injectFailure) { out.write("{\"partial\":".getBytes(StandardCharsets.UTF_8)); throw new java.io.IOException("Injected manifest failure"); }
      out.write(new JSONObject().put("version", 1).put("size", size).put("sha256", digest).toString().getBytes(StandardCharsets.UTF_8)); atomic.finishWrite(out);
    }
    catch (Exception e) { atomic.failWrite(out); throw e; }
  }
  private static boolean manifestConflict(File dir) {
    return file(dir, "manifest.json").exists() || file(dir, "manifest.json.new").exists() || file(dir, "manifest.json.bak").exists();
  }

  // The caller supplies an independently captured expected digest. Refuse an
  // existing destination; preserve orphaned files rather than adopting them.
  static void create(File dir, long expectedSize, String expectedHash, String failure) throws Exception {
    File source = file(dir, "source.bin"), part = file(dir, "backup.part"), backup = file(dir, "backup.bin"), manifest = file(dir, "manifest.json");
    require(expectedSize >= 0 && expectedHash.matches("[0-9a-f]{64}"), "Invalid expectation");
    require(!backup.exists() && !manifestConflict(dir), "Backup collision");
    long beforeTime = source.lastModified();
    require(source.isFile() && source.length() == expectedSize && beforeTime > 0, "Source unavailable");
    MessageDigest digest = MessageDigest.getInstance("SHA-256"); long count = 0;
    try (InputStream in = new FileInputStream(source); FileChannel out = FileChannel.open(part.toPath(), StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
      byte[] buffer = new byte[16384]; int n;
      while ((n = in.read(buffer)) != -1) {
        count += n; if (count > expectedSize) throw new Exception("Source length changed");
        digest.update(buffer, 0, n); ByteBuffer chunk = ByteBuffer.wrap(buffer, 0, n); while (chunk.hasRemaining()) out.write(chunk);
        if (failure.equals("copy-failure")) throw new java.io.IOException("Injected copy failure");
        if (failure.equals("crash-partial")) { out.force(true); crash(dir); }
      }
      out.force(true);
    }
    require(count == expectedSize && hex(digest.digest()).equals(expectedHash), "Copied bytes differ from expected source");
    if (failure.equals("tamper-part")) { try (java.io.RandomAccessFile f = new java.io.RandomAccessFile(part, "rw")) { f.seek(0); f.write(7); f.getFD().sync(); } }
    if (failure.equals("source-changed-after-copy")) {
      try (java.io.RandomAccessFile f = new java.io.RandomAccessFile(source, "rw")) { f.seek(0); f.write(99); f.getFD().sync(); }
      require(source.setLastModified(beforeTime), "Cannot restore synthetic source timestamp");
      require(source.lastModified() == beforeTime && source.length() == expectedSize, "Synthetic source hints changed");
    }
    require(part.length() == expectedSize && hash(part).equals(expectedHash), "Saved backup did not verify");
    require(source.length() == expectedSize && source.lastModified() == beforeTime && hash(source).equals(expectedHash), "Source changed during backup");
    require(!backup.exists() && !manifestConflict(dir), "Backup collision");
    Files.move(part.toPath(), backup.toPath());
    if (failure.equals("crash-published")) crash(dir);
    if (failure.equals("tamper-published")) { try (java.io.RandomAccessFile f = new java.io.RandomAccessFile(backup, "rw")) { f.seek(0); f.write(7); f.getFD().sync(); } }
    require(backup.length() == expectedSize && hash(backup).equals(expectedHash), "Published backup did not verify");
    writeManifest(dir, expectedSize, expectedHash, failure.equals("manifest-failure"));
    if (failure.equals("crash-manifest")) crash(dir);
  }
  static boolean verify(File dir) throws Exception {
    File manifest = file(dir, "manifest.json"), backup = file(dir, "backup.bin");
    if (!manifest.exists() || !backup.isFile()) return false;
    try {
      JSONObject data = new JSONObject(new String(new AtomicFile(manifest).readFully(), StandardCharsets.UTF_8));
      String expected = data.optString("sha256", ""); long size = data.optLong("size", -1);
      return data.optInt("version", 0) == 1 && size >= 0 && expected.matches("[0-9a-f]{64}") && backup.length() == size && hash(backup).equals(expected);
    } catch (Exception invalid) { return false; }
  }
  private static void expectFailure(File dir, String phase) throws Exception {
    reset(dir); File source = file(dir, "source.bin"); String original = hash(source); long size = source.length();
    if (phase.equals("source-changed")) { try (java.io.RandomAccessFile f = new java.io.RandomAccessFile(source, "rw")) { f.seek(0); f.write(99); f.getFD().sync(); } }
    if (phase.equals("part-collision")) Files.write(file(dir, "backup.part").toPath(), SENTINEL);
    if (phase.equals("backup-collision")) Files.write(file(dir, "backup.bin").toPath(), SENTINEL);
    String manifestCollision = phase.equals("manifest-collision") ? "manifest.json" : phase.equals("manifest-new-collision") ? "manifest.json.new" : phase.equals("manifest-bak-collision") ? "manifest.json.bak" : null;
    if (manifestCollision != null) Files.write(file(dir, manifestCollision).toPath(), SENTINEL);
    boolean failed = false; try { create(dir, size, original, phase); } catch (Exception expected) { failed = true; }
    require(failed && !verify(dir) && (manifestCollision != null || !file(dir, "manifest.json").exists()), "Failure was accepted as a backup: " + phase);
    if (!phase.equals("source-changed") && !phase.equals("source-changed-after-copy")) require(hash(source).equals(original), "Source modified during failed copy");
    if (phase.equals("part-collision")) require(Arrays.equals(Files.readAllBytes(file(dir, "backup.part").toPath()), SENTINEL), "Part collision overwritten");
    if (phase.equals("backup-collision")) require(Arrays.equals(Files.readAllBytes(file(dir, "backup.bin").toPath()), SENTINEL), "Backup collision overwritten");
    if (manifestCollision != null) require(Arrays.equals(Files.readAllBytes(file(dir, manifestCollision).toPath()), SENTINEL), "Manifest collision overwritten");
  }
  static String run(File root, String action) throws Exception {
    File dir = file(root, "verified-backup-fixture");
    if (!dir.isDirectory() && !dir.mkdir()) throw new Exception("Cannot create fixture directory");
    if (action.equals("exercise")) {
      for (String phase : new String[]{"source-changed", "source-changed-after-copy", "copy-failure", "tamper-part", "tamper-published", "manifest-failure", "part-collision", "backup-collision", "manifest-collision", "manifest-new-collision", "manifest-bak-collision"}) expectFailure(dir, phase);
      reset(dir); File source = file(dir, "source.bin"); String original = hash(source);
      create(dir, source.length(), original, "none");
      require(verify(dir) && hash(source).equals(original), "Valid backup failed");
      try (java.io.RandomAccessFile f = new java.io.RandomAccessFile(file(dir, "backup.bin"), "rw")) { f.seek(0); f.write(42); f.getFD().sync(); }
      require(!verify(dir) && hash(source).equals(original), "Tampered backup accepted");
      reset(dir); source = file(dir, "source.bin"); create(dir, source.length(), hash(source), "none");
      Files.write(file(dir, "manifest.json").toPath(), "{\"partial\":".getBytes(StandardCharsets.UTF_8));
      require(!verify(dir), "Malformed manifest accepted");
      return "verifiedBackup=true";
    }
    if (Arrays.asList("crash-partial", "crash-published", "crash-manifest").contains(action)) {
      reset(dir); File source = file(dir, "source.bin"); create(dir, source.length(), hash(source), action);
      throw new Exception("Expected process death");
    }
    if (action.equals("inspect")) return "backupVerified=" + verify(dir) + " sourceIntact=" + (file(dir, "source.bin").length() == SIZE && hash(file(dir, "source.bin")).equals(expectedSyntheticHash()));
    if (action.equals("retry")) {
      File source = file(dir, "source.bin"), part = file(dir, "backup.part"), backup = file(dir, "backup.bin"), manifest = file(dir, "manifest.json");
      String priorPart = part.exists() ? hash(part) : null, priorBackup = backup.exists() ? hash(backup) : null, priorManifest = manifest.exists() ? hash(manifest) : null;
      boolean failed = false; try { create(dir, SIZE, expectedSyntheticHash(), "none"); } catch (Exception expected) { failed = true; }
      boolean intact = (priorPart == null ? !part.exists() : part.exists() && hash(part).equals(priorPart)) && (priorBackup == null ? !backup.exists() : backup.exists() && hash(backup).equals(priorBackup)) && (priorManifest == null ? !manifest.exists() : manifest.exists() && hash(manifest).equals(priorManifest));
      return "retryBlocked=" + (failed && intact && hash(source).equals(expectedSyntheticHash()));
    }
    throw new Exception("Unknown backup action");
  }
  static String expectedSyntheticHash() throws Exception {
    MessageDigest digest = MessageDigest.getInstance("SHA-256");
    for (int i = 0; i < SIZE; i++) digest.update((byte) (i * 31 + i / 97));
    return hex(digest.digest());
  }
}
