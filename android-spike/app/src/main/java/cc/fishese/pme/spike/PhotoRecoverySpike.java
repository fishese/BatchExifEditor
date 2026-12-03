package cc.fishese.pme.spike;

import android.os.Process;
import android.util.AtomicFile;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import org.json.JSONObject;

/** App-private copies only. This is an experiment, not production recovery. */
final class PhotoRecoverySpike {
  private static String hash(File file) throws Exception {
    MessageDigest digest = MessageDigest.getInstance("SHA-256");
    try (InputStream in = new FileInputStream(file)) { byte[] buf = new byte[65536]; int n; while ((n = in.read(buf)) != -1) digest.update(buf, 0, n); }
    StringBuilder out = new StringBuilder(); for (byte b : digest.digest()) out.append(String.format(java.util.Locale.ROOT, "%02x", b & 255)); return out.toString();
  }
  private static void copy(File from, File to) throws Exception {
    if (!to.createNewFile()) throw new Exception("Fixture collision");
    try (InputStream in = new FileInputStream(from); FileOutputStream out = new FileOutputStream(to)) {
      byte[] buf = new byte[65536]; int n; while ((n = in.read(buf)) != -1) out.write(buf, 0, n); out.getFD().sync();
    }
  }
  private static void journal(File dir, JSONObject data) throws Exception {
    AtomicFile f = new AtomicFile(new File(dir, "journal.json")); FileOutputStream out = f.startWrite();
    try { out.write(data.toString().getBytes(StandardCharsets.UTF_8)); f.finishWrite(out); }
    catch (Exception e) { f.failWrite(out); throw e; }
  }
  private static void move(File from, File to) throws Exception {
    if (to.exists() || !from.renameTo(to)) throw new Exception("Fixture rename conflict");
  }
  private static void crash(File dir) throws Exception {
    try (FileOutputStream out = new FileOutputStream(new File(dir, "death-pid.txt"))) { out.write(Integer.toString(Process.myPid()).getBytes(StandardCharsets.UTF_8)); out.getFD().sync(); }
    Process.killProcess(Process.myPid());
  }
  static String run(File root, String action) throws Exception {
    File dir = new File(root, "photo-recovery-fixture");
    if (!dir.exists() && !dir.mkdir()) throw new Exception("Cannot create fixture directory");
    File original = new File(dir, "original.jpg"), stage = new File(dir, "stage.jpg"), hold = new File(dir, "hold.jpg"), candidate = new File(dir, "candidate.jpg");
    File stateFile = new File(dir, "journal.json");
    if (action.startsWith("prepare-")) {
      String phase = action.substring("prepare-".length());
      if (!java.util.Arrays.asList("prepared", "held", "installed").contains(phase)) throw new Exception("Invalid phase");
      for (File file : new File[]{original, stage, hold, candidate, stateFile, new File(dir, "journal.json.bak"), new File(dir, "journal.json.new"), new File(dir, "death-pid.txt")}) if (file.exists() && !file.delete()) throw new Exception("Cannot reset fixture");
      copy(new File(root, "input.jpg"), original); copy(new File(root, "edited.jpg"), stage);
      String baseline = hash(original), replacement = hash(stage);
      if (baseline.equals(replacement)) throw new Exception("Fixture must contain a distinct replacement");
      long baselineMtime = original.lastModified(), replacementMtime = stage.lastModified();
      if (baselineMtime <= 0 || replacementMtime <= 0) throw new Exception("Fixture timestamps unavailable");
      JSONObject data = new JSONObject().put("version", 1).put("baseline", baseline).put("replacement", replacement).put("baselineMtime", baselineMtime).put("replacementMtime", replacementMtime).put("state", "prepared");
      journal(dir, data);
      if (phase.equals("prepared")) { crash(dir); return "unexpected"; }
      data.put("state", "moving-original"); journal(dir, data); move(original, hold);
      if (phase.equals("held")) { crash(dir); return "unexpected"; }
      data.put("state", "installing"); journal(dir, data); move(stage, original);
      if (phase.equals("installed")) { crash(dir); return "unexpected"; }
    }
    boolean crashAfterCandidate = action.equals("recover-crash-candidate");
    boolean crashAfterRestore = action.equals("recover-crash-restored");
    if (!action.equals("recover") && !crashAfterCandidate && !crashAfterRestore) throw new Exception("Unknown action");
    JSONObject data = new JSONObject(new String(new AtomicFile(stateFile).readFully(), StandardCharsets.UTF_8));
    String baseline = data.optString("baseline"), replacement = data.optString("replacement");
    long baselineMtime = data.optLong("baselineMtime", -1), replacementMtime = data.optLong("replacementMtime", -1);
    if (data.optInt("version") != 1 || !baseline.matches("[0-9a-f]{64}") || !replacement.matches("[0-9a-f]{64}") || baselineMtime <= 0 || replacementMtime <= 0) throw new Exception("Invalid journal");
    if (hold.exists()) {
      if (!hash(hold).equals(baseline) || hold.lastModified() != baselineMtime) throw new Exception("Original copy failed verification");
      if (original.exists()) {
        if (!hash(original).equals(replacement) || original.lastModified() != replacementMtime) throw new Exception("Unexpected replacement requires review");
        move(original, candidate);
        if (crashAfterCandidate) { crash(dir); return "unexpected"; }
      }
      move(hold, original);
      if (crashAfterRestore) { crash(dir); return "unexpected"; }
    }
    if (!original.exists() || !hash(original).equals(baseline) || original.lastModified() != baselineMtime) throw new Exception("Original copy unavailable");
    if (candidate.exists() && (!hash(candidate).equals(replacement) || candidate.lastModified() != replacementMtime)) throw new Exception("Candidate verification failed");
    data.put("state", "recovered"); journal(dir, data);
    return "photoRecovery=true";
  }
}
