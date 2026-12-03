package cc.fishese.pme.spike;

import androidx.exifinterface.media.ExifInterface;
import android.content.Context;
import java.io.File;
import java.io.FileInputStream;
import java.util.Arrays;

/** On-device checks for private photo copies only; not a production validator. */
final class PhotoVerificationSpike {
  private static String fingerprint(File file) throws Exception {
    try (FileInputStream in = new FileInputStream(file)) { return JpegFingerprint.hash(in); }
  }
  static String run(File root) throws Exception {
    File original = new File(root, "input.jpg"), first = new File(root, "offset-first.jpg"), redo = new File(root, "offset-redo.jpg");
    String before = fingerprint(original);
    boolean imageAndTrailer = before.equals(fingerprint(first)) && before.equals(fingerprint(redo));
    ExifInterface sourceExif = new ExifInterface(original.getAbsolutePath());
    ExifInterface firstExif = new ExifInterface(first.getAbsolutePath());
    ExifInterface redoExif = new ExifInterface(redo.getAbsolutePath());
    String sourceTime = sourceExif.getAttribute(ExifInterface.TAG_DATETIME_ORIGINAL);
    String firstTime = firstExif.getAttribute(ExifInterface.TAG_DATETIME_ORIGINAL);
    String redoTime = redoExif.getAttribute(ExifInterface.TAG_DATETIME_ORIGINAL);
    boolean independentTimes = sourceTime != null && PerlSpike.shifted(sourceTime, 3600).equals(firstTime) && PerlSpike.shifted(sourceTime, 14400).equals(redoTime);
    byte[] thumbnail = sourceExif.getThumbnailBytes(), firstThumbnail = firstExif.getThumbnailBytes(), redoThumbnail = redoExif.getThumbnailBytes();
    boolean thumbnailPresent = thumbnail != null && thumbnail.length > 0;
    boolean thumbnailSame = Arrays.equals(thumbnail, firstThumbnail) && Arrays.equals(thumbnail, redoThumbnail);
    return "photoVerified=" + (imageAndTrailer && independentTimes && thumbnailSame) + " codedAndTrailer=" + imageAndTrailer + " independentTimes=" + independentTimes + " thumbnailPresent=" + thumbnailPresent + " thumbnailSame=" + thumbnailSame;
  }
  static String comparePicker(Context context) throws Exception {
    File root = context.getFilesDir();
    PerlSpike.RuntimeFiles runtime = PerlSpike.prepare(context);
    org.json.JSONObject original = inventory(context, runtime, new File(root, "raw-reference.jpg"));
    org.json.JSONObject picked = inventory(context, runtime, new File(root, "input.jpg"));
    java.util.Set<String> keys = new java.util.HashSet<>();
    original.keys().forEachRemaining(keys::add); picked.keys().forEachRemaining(keys::add);
    int gps = 0, exif = 0, other = 0;
    for (String key : keys) {
      if (key.equals("SourceFile") || java.util.Objects.equals(String.valueOf(original.opt(key)), String.valueOf(picked.opt(key)))) continue;
      if (key.startsWith("GPS:")) gps++;
      else if (key.startsWith("IFD") || key.startsWith("ExifIFD:") || key.startsWith("InteropIFD:")) exif++;
      else other++;
    }
    return "pickerCompared=true gpsFieldsChanged=" + gps + " exifFieldsChanged=" + exif + " otherFieldsChanged=" + other;
  }
  private static org.json.JSONObject inventory(Context context, PerlSpike.RuntimeFiles runtime, File file) throws Exception {
    String json = PerlSpike.invoke(context, runtime.base, runtime.config, "-j", "-n", "-e", "-a", "-G1:4", "-s", "-u", "-GPS:all", "-EXIF:all", "-XMP:all", "-IPTC:all", "-Warning", "-Error", file.getAbsolutePath());
    org.json.JSONObject data = new org.json.JSONArray(json).getJSONObject(0);
    java.util.Iterator<String> keys = data.keys();
    while (keys.hasNext()) if (keys.next().matches("ExifTool:(Copy[0-9]+:)?(Warning|Error)")) throw new Exception("Metadata parser reported a warning or error");
    return data;
  }
}
