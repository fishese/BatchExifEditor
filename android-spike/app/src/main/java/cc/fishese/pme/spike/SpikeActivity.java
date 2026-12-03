package cc.fishese.pme.spike;

import android.app.Activity;
import android.os.Bundle;
import android.widget.TextView;
import java.io.File;
import java.nio.file.Files;
import java.nio.charset.StandardCharsets;

/** Test-only: reads a file already placed in private storage, edits a private copy. */
public final class SpikeActivity extends Activity {
  private static String color(int value) {
    int r = android.graphics.Color.red(value), g = android.graphics.Color.green(value), b = android.graphics.Color.blue(value);
    if (r > 180 && g < 80 && b < 80) return "R";
    if (g > 180 && r < 80 && b < 80) return "G";
    if (b > 180 && r < 80 && g < 80) return "B";
    if (r > 180 && g > 180 && b < 80) return "Y";
    return "?";
  }
  @Override public void onCreate(Bundle state) {
    super.onCreate(state);
    if (getIntent().getBooleanExtra("storageProbe", false)) {
      android.content.Intent picker = new android.content.Intent(android.content.Intent.ACTION_OPEN_DOCUMENT_TREE);
      picker.addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION | android.content.Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
      picker.putExtra(android.provider.DocumentsContract.EXTRA_INITIAL_URI, android.net.Uri.parse("content://com.android.externalstorage.documents/tree/primary%3Atestexif"));
      startActivityForResult(picker, 45);
      return;
    }
    if (getIntent().getBooleanExtra("pickSample", false)) {
      if (getIntent().getBooleanExtra("originalAccess", false) && android.os.Build.VERSION.SDK_INT >= 29 && checkSelfPermission(android.Manifest.permission.ACCESS_MEDIA_LOCATION) != android.content.pm.PackageManager.PERMISSION_GRANTED) requestPermissions(new String[]{android.Manifest.permission.ACCESS_MEDIA_LOCATION}, 43);
      else prepareSamplePicker();
      return;
    }
    TextView view = new TextView(this);
    view.setText("Running test…"); setContentView(view);
    new Thread(() -> {
    String token = getIntent().getStringExtra("testToken");
    String prefix = token == null ? "" : token + ":";
    try {
      String recovery = getIntent().getStringExtra("recovery");
      String pairRecovery = getIntent().getStringExtra("pairRecovery");
      String photoRecovery = getIntent().getStringExtra("photoRecovery");
      String verifiedBackup = getIntent().getStringExtra("verifiedBackup");
      String verifiedRestore = getIntent().getStringExtra("verifiedRestore");
      boolean xmpPreservation = getIntent().getBooleanExtra("xmpPreservation", false);
      String offsetCase = getIntent().getStringExtra("offsetCase");
      int hashRuns = getIntent().getIntExtra("hashRuns", 0);
      String result;
      if (xmpPreservation) result = XmpPreservationSpike.run(this);
      else if (verifiedRestore != null) result = VerifiedRestoreSpike.run(getFilesDir(), verifiedRestore);
      else if (verifiedBackup != null) result = VerifiedBackupSpike.run(getFilesDir(), verifiedBackup);
      else if (recovery != null) result = RecoverySpike.run(getFilesDir(), recovery);
      else if (pairRecovery != null) result = PairRecoverySpike.run(getFilesDir(), pairRecovery);
      else if (photoRecovery != null) result = PhotoRecoverySpike.run(getFilesDir(), photoRecovery);
      else if (offsetCase != null) result = OffsetSpike.run(this, offsetCase);
      else if (getIntent().getBooleanExtra("verifyPhoto", false)) result = PhotoVerificationSpike.run(getFilesDir());
      else if (getIntent().getBooleanExtra("comparePicker", false)) result = PhotoVerificationSpike.comparePicker(this);
      else if (getIntent().getBooleanExtra("cancelHash", false)) {
        boolean cancelled = false;
        try (java.io.InputStream raw = new java.io.FileInputStream(new File(getFilesDir(), "input.jpg")); java.io.InputStream source = new java.io.FilterInputStream(raw) {
          int count;
          @Override public int read(byte[] b, int off, int len) throws java.io.IOException { int n = super.read(b, off, len); if (n > 0 && (count += n) >= 16000) Thread.currentThread().interrupt(); return n; }
        }) { JpegFingerprint.hash(source); } catch (InterruptedException expected) { cancelled = true; }
        Thread.interrupted(); result = "cancelled=" + cancelled;
      }
      else if (getIntent().getBooleanExtra("hash", false)) { try (java.io.InputStream in = new java.io.FileInputStream(new File(getFilesDir(), "input.jpg"))) { result = "hash=" + JpegFingerprint.hash(in); } }
      else if (hashRuns > 0 && hashRuns <= 100) {
        File input = new File(getFilesDir(), "input.jpg"); long start = System.nanoTime(); String previous = null;
        for (int i = 0; i < hashRuns; i++) { try (java.io.InputStream in = new java.io.FileInputStream(input)) { String current = JpegFingerprint.hash(in); if (previous != null && !previous.equals(current)) throw new Exception("Fingerprint changed"); previous = current; } }
        result = "benchmark=" + ((System.nanoTime() - start) / 1_000_000L) + " runs=" + hashRuns + " bytes=" + input.length();
      }
      else if (getIntent().getIntExtra("ioRuns", 0) > 0) result = IoBenchmark.run(getFilesDir(), getIntent().getIntExtra("ioRuns", 0));
      else if (getIntent().getBooleanExtra("provenanceFields", false)) { androidx.exifinterface.media.ExifInterface exif = new androidx.exifinterface.media.ExifInterface(new File(getFilesDir(), "input.jpg").getAbsolutePath()); ProvenanceReader.Result p = ProvenanceReader.inspect(exif.getAttribute(androidx.exifinterface.media.ExifInterface.TAG_XMP)); result = "provenanceFields=" + p.state + "|" + p.originalFileName + "|" + p.initialJobId + "|" + p.lastAppliedJobId; }
      else if (getIntent().getBooleanExtra("provenance", false)) { androidx.exifinterface.media.ExifInterface exif = new androidx.exifinterface.media.ExifInterface(new File(getFilesDir(), "input.jpg").getAbsolutePath()); result = "provenance=" + ProvenanceReader.inspect(exif.getAttribute(androidx.exifinterface.media.ExifInterface.TAG_XMP)).state; }
      else if (getIntent().getBooleanExtra("xmpLayout", false)) { try (java.io.InputStream in = new java.io.FileInputStream(new File(getFilesDir(), "input.jpg"))) { result = "xmpLayout=" + XmpLayoutGuard.inspect(in); } }
      else if (getIntent().getBooleanExtra("thumbnailFallback", false)) {
        android.graphics.Bitmap bitmap = ThumbnailDecoder.decode(() -> new java.io.FileInputStream(new File(getFilesDir(), "input.jpg")));
        int w = bitmap.getWidth(), h = bitmap.getHeight();
        result = "thumbnail=" + w + "x" + h + ":" + color(bitmap.getPixel(w/4,h/4)) + color(bitmap.getPixel(3*w/4,h/4)) + color(bitmap.getPixel(w/4,3*h/4)) + color(bitmap.getPixel(3*w/4,3*h/4));
        bitmap.recycle();
      }
      else if (getIntent().getBooleanExtra("thumbnailSize", false)) {
        android.graphics.Bitmap bitmap = ThumbnailDecoder.decode(() -> new java.io.FileInputStream(new File(getFilesDir(), "input.jpg")));
        result = "thumbnailSize=" + bitmap.getWidth() + "x" + bitmap.getHeight(); bitmap.recycle();
      }
      else if (getIntent().getBooleanExtra("timezone", false)) { java.util.List<TimeZoneResolver.Candidate> gap = TimeZoneResolver.resolve("2024-03-10T02:30:00", "America/Los_Angeles"), overlap = TimeZoneResolver.resolve("2024-11-03T01:30:00", "America/Los_Angeles"), hk = TimeZoneResolver.resolve("2024-03-10T02:30:00", "Asia/Hong_Kong"); result = "timezone=" + (gap.isEmpty() && overlap.size() == 2 && overlap.get(0).offsetMinutes == -420 && overlap.get(1).offsetMinutes == -480 && hk.size() == 1 && hk.get(0).offsetMinutes == 480); }
      else if (getIntent().getBooleanExtra("perl", false)) result = PerlSpike.run(this);
      else if (getIntent().getBooleanExtra("androidx", false)) result = RerunSpike.run(getFilesDir());
      else result = "idle";
      Files.write(new File(getFilesDir(), "result.txt").toPath(), (prefix + result).getBytes(StandardCharsets.UTF_8));
      runOnUiThread(() -> view.setText(result));
    } catch (Exception e) {
      try { Files.write(new File(getFilesDir(), "result.txt").toPath(), (prefix + "error: " + e).getBytes(StandardCharsets.UTF_8)); } catch (Exception ignored) {}
      runOnUiThread(() -> view.setText("Test failed: " + e));
    }
    }).start();
  }
  private void openSamplePicker() {
    android.content.Intent picker = new android.content.Intent(android.content.Intent.ACTION_OPEN_DOCUMENT);
    picker.addCategory(android.content.Intent.CATEGORY_OPENABLE);
    picker.setType("image/jpeg");
    picker.addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION | android.content.Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
    String initialFolder = getIntent().getStringExtra("initialFolder");
    if (initialFolder != null) picker.putExtra(android.provider.DocumentsContract.EXTRA_INITIAL_URI, android.net.Uri.parse(initialFolder));
    startActivityForResult(picker, 42);
  }
  private void prepareSamplePicker() {
    if (getIntent().getBooleanExtra("mediaAccess", false) && android.os.Build.VERSION.SDK_INT >= 33 && checkSelfPermission(android.Manifest.permission.READ_MEDIA_IMAGES) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
      if (android.os.Build.VERSION.SDK_INT >= 34) requestPermissions(new String[]{android.Manifest.permission.READ_MEDIA_IMAGES, android.Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED}, 44);
      else requestPermissions(new String[]{android.Manifest.permission.READ_MEDIA_IMAGES}, 44);
    } else openSamplePicker();
  }
  @Override public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
    super.onRequestPermissionsResult(requestCode, permissions, grantResults);
    if (requestCode != 43 && requestCode != 44) return;
    boolean granted = false; for (int result : grantResults) if (result == android.content.pm.PackageManager.PERMISSION_GRANTED) granted = true;
    if (granted) { if (requestCode == 43) prepareSamplePicker(); else openSamplePicker(); }
    else {
      try { Files.write(new File(getFilesDir(), "result.txt").toPath(), "originalAccess=denied".getBytes(StandardCharsets.UTF_8)); } catch (Exception ignored) {}
      finish();
    }
  }
  @Override protected void onActivityResult(int requestCode, int resultCode, android.content.Intent data) {
    super.onActivityResult(requestCode, resultCode, data);
    if (requestCode == 45) {
      new Thread(() -> {
        String token = getIntent().getStringExtra("testToken"), result;
        try { if (resultCode != RESULT_OK || data == null) throw new Exception("Folder selection cancelled"); result = StorageProbe.run(getContentResolver(), data.getData()); }
        catch (Exception e) { result = "error: " + e; }
        try { Files.write(new File(getFilesDir(), "result.txt").toPath(), ((token == null ? "" : token + ":") + result).getBytes(StandardCharsets.UTF_8)); } catch (Exception ignored) {}
        finish();
      }).start();
      return;
    }
    if (requestCode != 42) return;
    new Thread(() -> {
      String result;
      try {
        if (resultCode != RESULT_OK || data == null || data.getData() == null) throw new Exception("Sample selection cancelled");
        android.net.Uri source = data.getData();
        if (getIntent().getBooleanExtra("originalAccess", false) && android.os.Build.VERSION.SDK_INT >= 29) {
          getContentResolver().takePersistableUriPermission(source, android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION);
          if (!getIntent().getBooleanExtra("originalDirect", false)) {
            android.net.Uri media = android.provider.MediaStore.getMediaUri(this, source);
            if (media == null) throw new Exception("Original media URI unavailable");
            source = media;
          }
          source = android.provider.MediaStore.setRequireOriginal(source);
        }
        try (java.io.InputStream in = getContentResolver().openInputStream(source)) {
          if (in == null) throw new Exception("Sample unavailable");
          Files.copy(in, new File(getFilesDir(), "input.jpg").toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        }
        result = "sampleCopied=true";
      } catch (Exception e) { result = "error: " + e; }
      try { Files.write(new File(getFilesDir(), "result.txt").toPath(), result.getBytes(StandardCharsets.UTF_8)); } catch (Exception ignored) {}
      finish();
    }).start();
  }
}
