package cc.fishese.pme.spike;

import android.os.Process;
import android.util.AtomicFile;
import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Arrays;

/** Synthetic data only; process-death experiment, not production recovery. */
final class RecoverySpike {
  private static final byte[] ORIGINAL = "synthetic original".getBytes(StandardCharsets.UTF_8);
  private static final byte[] REPLACEMENT = "synthetic replacement".getBytes(StandardCharsets.UTF_8);
  private static void durable(File file, byte[] data) throws Exception {
    try (FileOutputStream out = new FileOutputStream(file)) { out.write(data); out.getFD().sync(); }
  }
  private static void journal(File dir, String state) throws Exception {
    journal(dir, state, false);
  }
  private static void journal(File dir, String state, boolean simulateNoSpace) throws Exception {
    AtomicFile f = new AtomicFile(new File(dir, "journal.json")); FileOutputStream out = f.startWrite();
    try { if (simulateNoSpace) { out.write("{\"partial\":".getBytes(StandardCharsets.UTF_8)); throw new java.io.IOException("Simulated ENOSPC"); } out.write(("{\"state\":\"" + state + "\"}").getBytes(StandardCharsets.UTF_8)); f.finishWrite(out); }
    catch (Exception e) { f.failWrite(out); throw e; }
  }
  private static void move(File a, File b) throws Exception {
    if (b.exists() || !a.renameTo(b)) throw new Exception("Rename failed or destination exists");
  }
  private static void crash(File dir) throws Exception {
    durable(new File(dir, "death-pid.txt"), Integer.toString(Process.myPid()).getBytes(StandardCharsets.UTF_8));
    Process.killProcess(Process.myPid());
  }
  static String run(File root, String action) throws Exception {
    File dir = new File(root, "recovery-fixture");
    if (!dir.exists() && !dir.mkdir()) throw new Exception("Cannot create fixture directory");
    File original = new File(dir, "original.bin"), stage = new File(dir, "stage.bin"), hold = new File(dir, "hold.bin"), candidate = new File(dir, "candidate.bin");
    if (action.startsWith("prepare-") || action.startsWith("simulate-full-")) {
      for (File f : new File[] {original, stage, hold, candidate, new File(dir,"journal.json"), new File(dir,"journal.json.bak"), new File(dir,"journal.json.new"), new File(dir,"death-pid.txt")}) if (f.exists() && !f.delete()) throw new Exception("Cannot reset synthetic fixture");
      if (action.startsWith("simulate-full-")) {
        String failure = action.substring("simulate-full-".length());
        if (!Arrays.asList("prepared", "moving-original", "installing", "installed").contains(failure)) throw new Exception("Unknown failure phase");
        durable(original, ORIGINAL); durable(stage, REPLACEMENT);
        try {
          journal(dir, "prepared", failure.equals("prepared"));
          journal(dir, "moving-original", failure.equals("moving-original")); move(original, hold);
          journal(dir, "installing", failure.equals("installing")); move(stage, original);
          journal(dir, "installed", failure.equals("installed"));
          throw new Exception("Failure was not injected");
        } catch (java.io.IOException expected) {
          if (!"Simulated ENOSPC".equals(expected.getMessage())) throw expected;
        }
        if (failure.equals("prepared")) {
          return "fullRecovery=" + (original.exists() && Arrays.equals(Files.readAllBytes(original.toPath()), ORIGINAL) && !new File(dir, "journal.json").exists());
        }
        String previous = new String(new AtomicFile(new File(dir, "journal.json")).readFully(), StandardCharsets.UTF_8);
        String expected = failure.equals("moving-original") ? "prepared" : failure.equals("installing") ? "moving-original" : "installing";
        if (!previous.equals("{\"state\":\"" + expected + "\"}")) throw new Exception("Last good journal was not retained");
        String recovery = run(root, "recover");
        return "fullRecovery=" + recovery.equals("recovery=true");
      }
      durable(original, ORIGINAL); durable(stage, REPLACEMENT); journal(dir, "prepared");
      if (action.equals("prepare-prepared")) { crash(dir); return "unexpected"; }
      journal(dir, "moving-original"); move(original, hold);
      if (action.equals("prepare-held")) { crash(dir); return "unexpected"; }
      journal(dir, "installing"); move(stage, original);
      if (action.equals("prepare-installed")) { crash(dir); return "unexpected"; }
      throw new Exception("Unknown phase");
    }
    if (!Arrays.asList("recover", "recover-crash-displaced", "recover-crash-restored").contains(action)) throw new Exception("Unknown action");
    byte[] journalBytes = new AtomicFile(new File(dir, "journal.json")).readFully();
    if (journalBytes.length == 0) throw new Exception("Missing journal");
    if (hold.exists()) {
      if (!Arrays.equals(Files.readAllBytes(hold.toPath()), ORIGINAL)) throw new Exception("Hold verification failed");
      if (original.exists()) move(original, candidate);
      if (action.equals("recover-crash-displaced")) { crash(dir); return "unexpected"; }
      move(hold, original);
      if (action.equals("recover-crash-restored")) { crash(dir); return "unexpected"; }
    }
    boolean ok = original.exists() && Arrays.equals(Files.readAllBytes(original.toPath()), ORIGINAL);
    if (candidate.exists()) ok = ok && Arrays.equals(Files.readAllBytes(candidate.toPath()), REPLACEMENT);
    journal(dir, "recovered");
    return "recovery=" + ok;
  }
}
