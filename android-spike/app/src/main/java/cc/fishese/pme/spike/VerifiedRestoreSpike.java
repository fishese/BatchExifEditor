package cc.fishese.pme.spike;

import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardOpenOption;
import java.util.Arrays;

/** Restores only a synthetic app-private fixture; not production recovery. */
final class VerifiedRestoreSpike {
  private static final byte[] CONFLICT = "different existing file".getBytes(StandardCharsets.UTF_8);
  private static File file(File dir, String name) { return new File(dir, name); }
  private static void require(boolean value, String message) throws Exception { if (!value) throw new Exception(message); }
  private static void prepare(File dir) throws Exception {
    VerifiedBackupSpike.reset(dir);
    File source = file(dir, "source.bin");
    VerifiedBackupSpike.create(dir, source.length(), VerifiedBackupSpike.expectedSyntheticHash(), "none");
    require(VerifiedBackupSpike.verify(dir), "Synthetic backup unavailable");
  }
  private static void removeSyntheticSource(File dir) throws Exception {
    require(file(dir, "source.bin").delete(), "Cannot remove synthetic source fixture");
  }
  private static boolean trustedBackup(File dir, String expected) throws Exception {
    File backup = file(dir, "backup.bin");
    return VerifiedBackupSpike.verify(dir) && backup.length() == VerifiedBackupSpike.SIZE && VerifiedBackupSpike.hash(backup).equals(expected);
  }
  // Refuses every existing destination or partial copy; a caller must review
  // orphaned data. The hard-coded expected digest is specific to this fixture.
  private static void restore(File dir, String failure) throws Exception {
    File source = file(dir, "source.bin"), part = file(dir, "restore.part"), backup = file(dir, "backup.bin");
    String expected = VerifiedBackupSpike.expectedSyntheticHash();
    require(!source.exists() && trustedBackup(dir, expected), "Destination exists or backup cannot be verified");
    try (InputStream in = new FileInputStream(backup); FileChannel out = FileChannel.open(part.toPath(), StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
      byte[] buffer = new byte[16384]; long total = 0; int n;
      while ((n = in.read(buffer)) != -1) {
        total += n; require(total <= VerifiedBackupSpike.SIZE, "Backup length changed");
        ByteBuffer chunk = ByteBuffer.wrap(buffer, 0, n); while (chunk.hasRemaining()) out.write(chunk);
        if (failure.equals("copy-failure")) throw new java.io.IOException("Injected restore write failure");
        if (failure.equals("crash-partial")) { out.force(true); VerifiedBackupSpike.crash(dir); }
      }
      out.force(true);
      require(total == VerifiedBackupSpike.SIZE, "Backup incomplete");
    }
    if (failure.equals("tamper-part")) { try (RandomAccessFile f = new RandomAccessFile(part, "rw")) { f.seek(0); f.write(7); f.getFD().sync(); } }
    if (failure.equals("tamper-backup")) { try (RandomAccessFile f = new RandomAccessFile(backup, "rw")) { f.seek(0); f.write(7); f.getFD().sync(); } }
    require(part.length() == VerifiedBackupSpike.SIZE && VerifiedBackupSpike.hash(part).equals(expected), "Restore copy failed verification");
    require(trustedBackup(dir, expected), "Backup changed during restore");
    if (failure.equals("crash-prepared")) VerifiedBackupSpike.crash(dir);
    if (failure.equals("late-collision")) Files.write(source.toPath(), CONFLICT, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
    require(!source.exists(), "Destination collision");
    Files.move(part.toPath(), source.toPath());
    if (failure.equals("crash-installed")) VerifiedBackupSpike.crash(dir);
    require(source.length() == VerifiedBackupSpike.SIZE && VerifiedBackupSpike.hash(source).equals(expected), "Restored copy failed verification");
  }
  private static void expectFailure(File dir, String phase) throws Exception {
    prepare(dir); File source = file(dir, "source.bin"), backup = file(dir, "backup.bin"), part = file(dir, "restore.part");
    String expected = VerifiedBackupSpike.expectedSyntheticHash();
    if (!phase.equals("source-collision") && !phase.equals("source-conflict")) removeSyntheticSource(dir);
    if (phase.equals("source-conflict")) Files.write(source.toPath(), CONFLICT);
    if (phase.equals("part-collision")) Files.write(part.toPath(), "existing".getBytes(StandardCharsets.UTF_8));
    if (phase.equals("bad-backup")) { try (RandomAccessFile f = new RandomAccessFile(backup, "rw")) { f.seek(0); f.write(7); f.getFD().sync(); } }
    if (phase.equals("bad-manifest")) Files.write(file(dir, "manifest.json").toPath(), "{partial".getBytes(StandardCharsets.UTF_8));
    boolean failed = false; try { restore(dir, phase); } catch (Exception expectedFailure) { failed = true; }
    require(failed, "Unexpected restore success: " + phase);
    if (phase.equals("source-collision")) require(source.isFile() && VerifiedBackupSpike.hash(source).equals(expected), "Existing source changed");
    else if (phase.equals("source-conflict") || phase.equals("late-collision")) require(source.isFile() && Arrays.equals(Files.readAllBytes(source.toPath()), CONFLICT), "Conflicting destination changed");
    else require(!source.exists(), "Unexpected source installed");
    if (phase.equals("part-collision")) require(Arrays.equals(Files.readAllBytes(part.toPath()), "existing".getBytes(StandardCharsets.UTF_8)), "Existing partial overwritten");
    if (!phase.equals("bad-backup") && !phase.equals("tamper-backup")) require(VerifiedBackupSpike.hash(backup).equals(expected), "Backup changed");
  }
  static String run(File root, String action) throws Exception {
    File dir = file(root, "verified-backup-fixture");
    if (!dir.isDirectory() && !dir.mkdir()) throw new Exception("Cannot create fixture directory");
    if (action.equals("exercise")) {
      for (String phase : new String[]{"source-collision", "source-conflict", "late-collision", "part-collision", "bad-backup", "bad-manifest", "copy-failure", "tamper-part", "tamper-backup"}) expectFailure(dir, phase);
      prepare(dir); removeSyntheticSource(dir); restore(dir, "none");
      require(VerifiedBackupSpike.hash(file(dir, "source.bin")).equals(VerifiedBackupSpike.expectedSyntheticHash()) && trustedBackup(dir, VerifiedBackupSpike.expectedSyntheticHash()), "Restore failed");
      boolean blocked = false; try { restore(dir, "none"); } catch (Exception expected) { blocked = true; }
      require(blocked && trustedBackup(dir, VerifiedBackupSpike.expectedSyntheticHash()), "Repeated restore was not blocked");
      return "verifiedRestore=true";
    }
    if (Arrays.asList("crash-partial", "crash-prepared", "crash-installed").contains(action)) {
      prepare(dir); removeSyntheticSource(dir); restore(dir, action); throw new Exception("Expected process death");
    }
    if (action.equals("inspect")) {
      File source = file(dir, "source.bin"), part = file(dir, "restore.part"); String expected = VerifiedBackupSpike.expectedSyntheticHash();
      String sourceState = !source.exists() ? "missing" : VerifiedBackupSpike.hash(source).equals(expected) ? "matches" : "other";
      return "source=" + sourceState + " partial=" + part.exists() + " backupVerified=" + trustedBackup(dir, expected);
    }
    if (action.equals("retry")) {
      File source = file(dir, "source.bin"), part = file(dir, "restore.part");
      String sourceHash = source.exists() ? VerifiedBackupSpike.hash(source) : null, partHash = part.exists() ? VerifiedBackupSpike.hash(part) : null;
      boolean failed = false; try { restore(dir, "none"); } catch (Exception expected) { failed = true; }
      boolean intact = (sourceHash == null ? !source.exists() : source.exists() && VerifiedBackupSpike.hash(source).equals(sourceHash)) && (partHash == null ? !part.exists() : part.exists() && VerifiedBackupSpike.hash(part).equals(partHash));
      return "retryBlocked=" + (failed && intact && trustedBackup(dir, VerifiedBackupSpike.expectedSyntheticHash()));
    }
    throw new Exception("Unknown restore action");
  }
}
