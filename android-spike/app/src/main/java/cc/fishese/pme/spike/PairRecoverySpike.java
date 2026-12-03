package cc.fishese.pme.spike;

import android.os.Process;
import android.util.AtomicFile;
import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Arrays;
import org.json.JSONObject;

/** Synthetic-only process-death test. Not a production rename engine. */
final class PairRecoverySpike {
  private static final byte[] JPEG = "synthetic jpeg".getBytes(StandardCharsets.UTF_8), RAW = "synthetic raw".getBytes(StandardCharsets.UTF_8);
  private static void durable(File f, byte[] b) throws Exception { try (FileOutputStream out = new FileOutputStream(f)) { out.write(b); out.getFD().sync(); } }
  private static void journal(File dir, String state, long rawMtime) throws Exception {
    AtomicFile file = new AtomicFile(new File(dir, "pair.json")); FileOutputStream out = file.startWrite();
    try { out.write(new JSONObject().put("state", state).put("rawMtime", rawMtime).toString().getBytes(StandardCharsets.UTF_8)); file.finishWrite(out); }
    catch (Exception e) { file.failWrite(out); throw e; }
  }
  private static void move(File from, File to) throws Exception { if (to.exists() || !from.renameTo(to)) throw new Exception("Rename blocked"); }
  private static void crash() { Process.killProcess(Process.myPid()); }
  static String run(File root, String action) throws Exception {
    File dir = new File(root, "pair-fixture"); if (!dir.exists() && !dir.mkdir()) throw new Exception("Cannot create fixture");
    File oldJpeg = new File(dir, "old.JPG"), oldRaw = new File(dir, "old.ORF"), newJpeg = new File(dir, "new.JPG"), newRaw = new File(dir, "new.ORF");
    if (action.startsWith("prepare-")) {
      for (File f : new File[]{oldJpeg, oldRaw, newJpeg, newRaw, new File(dir,"pair.json"), new File(dir,"pair.json.bak"), new File(dir,"recovery-crash.pid")}) if (f.exists() && !f.delete()) throw new Exception("Cannot reset fixture");
      durable(oldJpeg, JPEG); durable(oldRaw, RAW); long rawMtime = oldRaw.lastModified();
      journal(dir, "prepared", rawMtime);
      if (action.equals("prepare-prepared")) { crash(); return "unexpected"; }
      journal(dir, "moving-jpeg", rawMtime); move(oldJpeg, newJpeg);
      if (action.equals("prepare-jpeg")) { crash(); return "unexpected"; }
      journal(dir, "moving-raw", rawMtime); move(oldRaw, newRaw);
      if (action.equals("prepare-raw")) { crash(); return "unexpected"; }
      throw new Exception("Unknown phase");
    }
    if (!action.equals("recover") && !action.equals("recover-crash")) throw new Exception("Unknown action");
    JSONObject state = new JSONObject(new String(new AtomicFile(new File(dir, "pair.json")).readFully(), StandardCharsets.UTF_8));
    long rawMtime = state.getLong("rawMtime");
    if (oldJpeg.exists() == newJpeg.exists() || oldRaw.exists() == newRaw.exists()) throw new Exception("Pair needs review");
    if (!Arrays.equals(Files.readAllBytes((oldJpeg.exists() ? oldJpeg : newJpeg).toPath()), JPEG) || !Arrays.equals(Files.readAllBytes((oldRaw.exists() ? oldRaw : newRaw).toPath()), RAW)) throw new Exception("Pair identity mismatch");
    if (newJpeg.exists()) { move(newJpeg, oldJpeg); if (action.equals("recover-crash")) { durable(new File(dir, "recovery-crash.pid"), Integer.toString(Process.myPid()).getBytes(StandardCharsets.UTF_8)); crash(); return "unexpected"; } }
    if (newRaw.exists()) move(newRaw, oldRaw);
    boolean ok = oldJpeg.exists() && oldRaw.exists() && !newJpeg.exists() && !newRaw.exists() && oldRaw.lastModified() == rawMtime && Arrays.equals(Files.readAllBytes(oldRaw.toPath()), RAW);
    journal(dir, "recovered", rawMtime); return "pairRecovery=" + ok;
  }
}
