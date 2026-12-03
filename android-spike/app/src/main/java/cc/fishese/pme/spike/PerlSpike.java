package cc.fishese.pme.spike;

import android.content.Context;
import android.system.Os;
import java.io.File;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.List;
import java.util.ArrayList;
import java.util.Locale;

/** Isolated emulator experiment with third-party test binaries; never a production writer. */
final class PerlSpike {
  static String invoke(Context c, File base, File config, String... args) throws Exception {
    List<String> cmd = new ArrayList<>(java.util.Arrays.asList(new File(c.getApplicationInfo().nativeLibraryDir, "libperl.so").getAbsolutePath(), "-I", new File(base, "arch").getAbsolutePath(), "-I", new File(base, "lib").getAbsolutePath(), new File(base, "exiftool").getAbsolutePath(), "-config", config.getAbsolutePath()));
    cmd.addAll(java.util.Arrays.asList(args));
    Process process = new ProcessBuilder(cmd).redirectErrorStream(true).start();
    java.io.ByteArrayOutputStream buffer = new java.io.ByteArrayOutputStream();
    byte[] chunk = new byte[8192]; int n;
    while ((n = process.getInputStream().read(chunk)) != -1) buffer.write(chunk, 0, n);
    String message = new String(buffer.toByteArray(), java.nio.charset.StandardCharsets.UTF_8);
    if (process.waitFor() != 0) throw new Exception("ExifTool rejected test copy: " + message);
    return message.trim();
  }
  static String shifted(String original, int seconds) throws Exception {
    if (original == null || !original.matches("[0-9]{4}:[0-9]{2}:[0-9]{2} [0-9]{2}:[0-9]{2}:[0-9]{2}")) throw new Exception("Invalid original time");
    java.time.format.DateTimeFormatter f = java.time.format.DateTimeFormatter.ofPattern("uuuu:MM:dd HH:mm:ss", Locale.US).withResolverStyle(java.time.format.ResolverStyle.STRICT);
    java.time.LocalDateTime source = java.time.LocalDateTime.parse(original, f), target = source.minusSeconds(seconds);
    if (source.getYear() < 1 || target.getYear() < 1 || target.getYear() > 9999) throw new Exception("Original or target time out of range");
    return target.format(f);
  }
  static org.json.JSONObject metadata(Context c, File base, File config, File file) throws Exception {
    String text = invoke(c, base, config, "-json", "-e", "-a", "-G1:4", "-s", "-Warning", "-Error", "-EXIF:ApplicationNotes", "-DateTimeOriginal", "-SubSecTimeOriginal", "-SubSecTimeDigitized", "-OffsetTime", "-OffsetTimeOriginal", "-OffsetTimeDigitized", "-CreateDate", "-ModifyDate", "-XMP-dc:Description", "-XMP-xmpMM:PreservedFileName", "-XMP-pme:all", "-XMP-exif:DateTimeOriginal", "-XMP-xmp:CreateDate", "-XMP-photoshop:DateCreated", "-IPTC:DateCreated", "-IPTC:TimeCreated", "-IPTC:DigitalCreationDate", "-IPTC:DigitalCreationTime", file.getAbsolutePath());
    return new org.json.JSONArray(text).getJSONObject(0);
  }
  // Demonstration on test copies: unsupported duplicate capture-time fields
  // and incomplete provenance are rejected, never silently overwritten.
  static void checkLayout(File file) throws Exception {
    try (InputStream in = new java.io.FileInputStream(file)) {
      if (!"header checked".equals(XmpLayoutGuard.inspect(in))) throw new Exception("Unsupported XMP layout");
    }
    try (InputStream in = new java.io.FileInputStream(file)) { JpegFingerprint.hash(in, true); }
    catch (Exception e) { throw new Exception("Unsupported JPEG metadata layout", e); }
  }
  static void rejectCopies(org.json.JSONObject data) throws Exception {
    java.util.Iterator<String> keys = data.keys();
    while (keys.hasNext()) {
      String key = keys.next();
      if (key.matches("ExifTool:(Copy[0-9]+:)?(Warning|Error)")) throw new Exception("Metadata parser reported a warning or error");
      if (key.matches(".*:Copy[0-9]+:.*") || key.matches("IPTC[0-9]+:.*")) throw new Exception("Unsupported duplicate metadata instance");
    }
  }
  private static void apply(Context c, File base, File config, File file, int seconds) throws Exception {
    checkLayout(file);
    checkDescription(c, base, config, file);
    org.json.JSONObject m = metadata(c, base, config, file);
    rejectCopies(m);
    java.util.Iterator<String> keys = m.keys();
    while (keys.hasNext()) {
      String key = keys.next();
      if ((key.endsWith(":DateTimeOriginal") && !key.equals("ExifIFD:DateTimeOriginal")) || (key.endsWith(":CreateDate") && !key.equals("ExifIFD:CreateDate"))) throw new Exception("Unsupported capture-time metadata location");
    }
    if (m.has("IFD0:ApplicationNotes")) throw new Exception("Unsupported TIFF XMP location");
    for (String key : new String[] {"XMP-exif:DateTimeOriginal", "XMP-xmp:CreateDate", "XMP-photoshop:DateCreated", "IPTC:DateCreated", "IPTC:TimeCreated", "IPTC:DigitalCreationDate", "IPTC:DigitalCreationTime"})
      if (m.has(key)) throw new Exception("Unsupported duplicate capture-time metadata");
    String current = m.optString("ExifIFD:DateTimeOriginal", "");
    if (current.isEmpty()) throw new Exception("Missing capture time");
    if (m.has("ExifIFD:OffsetTimeOriginal") || m.has("ExifIFD:OffsetTimeDigitized")) throw new Exception("Unresolved EXIF capture offset");
    if (m.has("ExifIFD:SubSecTimeDigitized") && !m.optString("ExifIFD:SubSecTimeDigitized").equals(m.optString("ExifIFD:SubSecTimeOriginal"))) throw new Exception("Conflicting EXIF subseconds");
    for (String key : new String[] {"ExifIFD:CreateDate"})
      if (m.has(key) && !current.equals(m.optString(key))) throw new Exception("Conflicting EXIF capture times");
    String version = m.optString("XMP-pme:ProvenanceVersion", "");
    boolean firstEdit = version.isEmpty();
    String original = firstEdit ? current : m.optString("XMP-pme:OriginalCaptureTime", "");
    if (firstEdit) {
      java.util.Iterator<String> provenanceKeys = m.keys();
      while (provenanceKeys.hasNext()) if (provenanceKeys.next().startsWith("XMP-pme:")) throw new Exception("Partial provenance");
    } else {
      if (!"1".equals(version) || !"present".equals(m.optString("XMP-pme:OriginalCaptureTimeStatus")) || original.isEmpty() || m.optString("XMP-pme:OriginalFileName").isEmpty() || m.optString("XMP-pme:InitialJobId").isEmpty()) throw new Exception("Incomplete provenance");
      String last = m.optString("XMP-pme:LastAppliedJobId", "");
      if (!last.matches("spike--?[0-9]+") || !current.equals(shifted(original, Integer.parseInt(last.substring(6))))) throw new Exception("Contradictory provenance");
    }
    String target = shifted(original, seconds);
    if (!firstEdit && target.equals(current) && "珊瑚テスト".equals(m.optString("XMP-dc:Description"))) return;
    List<String> args = new ArrayList<>(java.util.Arrays.asList("-overwrite_original", "-DateTimeOriginal=" + target, "-XMP-dc:Description-x-default=珊瑚テスト", "-XMP-pme:LastAppliedJobId=spike-" + seconds));
    if (m.has("ExifIFD:CreateDate")) args.add("-CreateDate=" + target);
    if (firstEdit) {
      args.addAll(java.util.Arrays.asList("-XMP-pme:ProvenanceVersion=1", "-XMP-pme:OriginalCaptureTime=" + original, "-XMP-pme:OriginalCaptureTimeStatus=present", "-XMP-pme:OriginalFileName=input.jpg", "-XMP-pme:InitialJobId=spike-first"));
      if (!m.has("XMP-xmpMM:PreservedFileName") || m.optString("XMP-xmpMM:PreservedFileName").isEmpty()) args.add("-XMP-xmpMM:PreservedFileName=input.jpg");
      if (m.has("ExifIFD:SubSecTimeOriginal")) args.add("-XMP-pme:OriginalSubseconds=" + m.optString("ExifIFD:SubSecTimeOriginal"));
      if (m.has("ExifIFD:OffsetTimeOriginal")) args.add("-XMP-pme:OriginalOffsetTime=" + m.optString("ExifIFD:OffsetTimeOriginal"));
    }
    args.addAll(java.util.Arrays.asList("-tagsFromFile", "@", "-XMP-x:XMPToolkit>XMP-x:XMPToolkit", file.getAbsolutePath()));
    invoke(c, base, config, args.toArray(new String[0]));
    org.json.JSONObject after = metadata(c, base, config, file);
    if (!target.equals(after.optString("ExifIFD:DateTimeOriginal")) || !original.equals(after.optString("XMP-pme:OriginalCaptureTime"))) throw new Exception("Metadata readback failed");
  }
  // Validate the complete GPS request before any other stage edits the copy.
  static org.json.JSONObject checkGps(Context c, File base, File config, File file, String mode, double latitude, double longitude) throws Exception {
    if ("keep".equals(mode)) return null;
    if (!"replace".equals(mode) || !Double.isFinite(latitude) || !Double.isFinite(longitude) || Math.abs(latitude) > 90 || Math.abs(longitude) > 180) throw new Exception("Invalid GPS policy or coordinates");
    checkLayout(file);
    org.json.JSONObject extra = new org.json.JSONArray(invoke(c, base, config, "-json", "-n", "-e", "-a", "-G1:4", "-s", "-Warning", "-Error", "-GPS:all", "-XMP-exif:GPSLatitude", "-XMP-exif:GPSLongitude", "-XMP-exif:GPSLatitudeRef", "-XMP-exif:GPSLongitudeRef", "-XMP-iptcExt:LocationShown*", "-XMP-iptcExt:LocationCreated*", "-XMP-iptcCore:Location", "-XMP-photoshop:City", "-XMP-photoshop:State", "-XMP-photoshop:Country", "-IPTC:Sub-location", "-IPTC:City", "-IPTC:Province-State", "-IPTC:Country-PrimaryLocationName", file.getAbsolutePath())).getJSONObject(0);
    rejectCopies(extra);
    java.util.Iterator<String> keys = extra.keys();
    List<String> safeGps = java.util.Arrays.asList("SourceFile", "GPS:GPSVersionID", "GPS:GPSLatitude", "GPS:GPSLatitudeRef", "GPS:GPSLongitude", "GPS:GPSLongitudeRef", "GPS:GPSImgDirection", "GPS:GPSImgDirectionRef");
    while (keys.hasNext()) if (!safeGps.contains(keys.next())) throw new Exception("Unsupported alternate location metadata");
    return extra;
  }
  static void applyGps(Context c, File base, File config, File file, String mode, double latitude, double longitude) throws Exception {
    org.json.JSONObject extra = checkGps(c, base, config, file, mode, latitude, longitude);
    if (extra == null) return;
    if (gpsMatches(extra, latitude, longitude)) return;
    invoke(c, base, config, "-overwrite_original", "-GPSLatitude=" + Math.abs(latitude), "-GPSLatitudeRef=" + (latitude < 0 ? "S" : "N"), "-GPSLongitude=" + Math.abs(longitude), "-GPSLongitudeRef=" + (longitude < 0 ? "W" : "E"), file.getAbsolutePath());
    org.json.JSONObject after = checkGps(c, base, config, file, mode, latitude, longitude);
    if (!gpsMatches(after, latitude, longitude)) throw new Exception("GPS metadata readback failed");
    for (String key : new String[] {"GPS:GPSImgDirection", "GPS:GPSImgDirectionRef"}) {
      if (extra.has(key) != after.has(key) || extra.has(key) && !java.util.Objects.equals(extra.opt(key), after.opt(key))) throw new Exception("GPS direction changed");
    }
  }
  // EXIF stores rational values; accept a small rounding difference on readback.
  private static boolean gpsMatches(org.json.JSONObject data, double latitude, double longitude) {
    double lat = data.optDouble("GPS:GPSLatitude", Double.NaN), lon = data.optDouble("GPS:GPSLongitude", Double.NaN);
    return Double.isFinite(lat) && Double.isFinite(lon) && Math.abs(lat - Math.abs(latitude)) <= 0.0000001 && Math.abs(lon - Math.abs(longitude)) <= 0.0000001
        && (latitude < 0 ? "S" : "N").equals(data.optString("GPS:GPSLatitudeRef")) && (longitude < 0 ? "W" : "E").equals(data.optString("GPS:GPSLongitudeRef"));
  }
  // This experiment edits XMP only. Reject other caption representations until a
  // deliberate, tested reconciliation policy can keep them consistent.
  static void checkDescription(Context c, File base, File config, File file) throws Exception {
    checkLayout(file);
    org.json.JSONObject alternate = new org.json.JSONArray(invoke(c, base, config, "-json", "-e", "-a", "-G1:4", "-s", "-Warning", "-Error", "-ImageDescription", "-Caption-Abstract", file.getAbsolutePath())).getJSONObject(0);
    rejectCopies(alternate);
    java.util.Iterator<String> keys = alternate.keys();
    while (keys.hasNext()) if (!"SourceFile".equals(keys.next())) throw new Exception("Alternate description requires review");
  }
  static void applyDescription(Context c, File base, File config, File file, String description) throws Exception {
    if (description == null || description.isEmpty()) throw new Exception("Empty description is unsupported in this experiment");
    checkDescription(c, base, config, file);
    org.json.JSONObject before = new org.json.JSONArray(invoke(c, base, config, "-json", "-e", "-a", "-G1:4", "-s", "-Warning", "-Error", "-XMP-dc:Description*", file.getAbsolutePath())).getJSONObject(0);
    rejectCopies(before);
    if (description.equals(before.optString("XMP-dc:Description", ""))) return;
    invoke(c, base, config, "-overwrite_original", "-XMP-dc:Description-x-default=" + description, "-tagsFromFile", "@", "-XMP-x:XMPToolkit>XMP-x:XMPToolkit", file.getAbsolutePath());
    org.json.JSONObject after = new org.json.JSONArray(invoke(c, base, config, "-json", "-e", "-a", "-G1:4", "-s", "-Warning", "-Error", "-XMP-dc:Description*", file.getAbsolutePath())).getJSONObject(0);
    rejectCopies(after);
    if (!description.equals(after.optString("XMP-dc:Description", ""))) throw new Exception("Description readback failed");
  }
  private static void extract(Context c, String name, File dest) throws Exception {
    String[] children = c.getAssets().list(name);
    if (children != null && children.length > 0) {
      if (!dest.mkdirs() && !dest.isDirectory()) throw new Exception("Cannot create runtime directory");
      for (String child : children) extract(c, name + "/" + child, new File(dest, child));
    } else {
      try (InputStream in = c.getAssets().open(name)) { Files.copy(in, dest.toPath(), StandardCopyOption.REPLACE_EXISTING); }
    }
  }
  static final class RuntimeFiles {
    final File base, config;
    RuntimeFiles(File base, File config) { this.base = base; this.config = config; }
  }
  static RuntimeFiles prepare(Context c) throws Exception {
    File base = new File(c.getFilesDir(), "perl5");
    File config = new File(c.getFilesDir(), "pme-exiftool.config");
    try (InputStream source = c.getAssets().open("pme-exiftool.config")) { Files.copy(source, config.toPath(), StandardCopyOption.REPLACE_EXISTING); }
    if (!new File(base, "exiftool").exists()) extract(c, "perl5", base);
    String libdir = c.getApplicationInfo().nativeLibraryDir;
    for (String line : Files.readAllLines(new File(base, "xs_manifest.txt").toPath())) {
      String[] pieces = line.trim().split(" ");
      if (pieces.length != 2 || pieces[0].contains("..") || pieces[1].contains("/")) throw new Exception("Invalid XS manifest");
      File target = new File(libdir, pieces[1]), link = new File(base, "arch/auto/" + pieces[0]);
      if (!target.isFile()) throw new Exception("Missing native module");
      if (!link.getParentFile().mkdirs() && !link.getParentFile().isDirectory()) throw new Exception("Cannot create module directory");
      try { Os.remove(link.getAbsolutePath()); } catch (Exception ignored) {}
      Os.symlink(target.getAbsolutePath(), link.getAbsolutePath());
    }
    return new RuntimeFiles(base, config);
  }
  static String run(Context c) throws Exception {
    RuntimeFiles runtime = prepare(c); File base = runtime.base, config = runtime.config;
    File input = new File(c.getFilesDir(), "input.jpg"), output = new File(c.getFilesDir(), "perl-output.jpg");
    File first = new File(c.getFilesDir(), "perl-first.jpg"), repeat = new File(c.getFilesDir(), "perl-repeat.jpg");
    File gpsKeep = new File(c.getFilesDir(), "gps-keep.jpg"), gpsReplace = new File(c.getFilesDir(), "gps-replace.jpg");
    long startNanos = System.nanoTime();
    String original = invoke(c, base, config, "-s3", "-DateTimeOriginal", input.getAbsolutePath());
    Files.copy(input.toPath(), first.toPath(), StandardCopyOption.REPLACE_EXISTING);
    apply(c, base, config, first, 60);
    String baseline = invoke(c, base, config, "-s3", "-XMP-pme:OriginalCaptureTime", first.getAbsolutePath());
    if (!original.equals(baseline)) throw new Exception("Provenance readback failed");
    Files.copy(first.toPath(), repeat.toPath(), StandardCopyOption.REPLACE_EXISTING);
    apply(c, base, config, repeat, 60);
    Files.copy(repeat.toPath(), output.toPath(), StandardCopyOption.REPLACE_EXISTING);
    apply(c, base, config, output, 120);
    String after = invoke(c, base, config, "-s3", "-DateTimeOriginal", output.getAbsolutePath());
    boolean noOp = java.util.Arrays.equals(Files.readAllBytes(first.toPath()), Files.readAllBytes(repeat.toPath()));
    boolean redo = shifted(original, 120).equals(after);
    Files.copy(input.toPath(), gpsKeep.toPath(), StandardCopyOption.REPLACE_EXISTING);
    applyGps(c, base, config, gpsKeep, "keep", 0, 0);
    boolean keep = java.util.Arrays.equals(Files.readAllBytes(input.toPath()), Files.readAllBytes(gpsKeep.toPath()));
    Files.copy(input.toPath(), gpsReplace.toPath(), StandardCopyOption.REPLACE_EXISTING);
    applyGps(c, base, config, gpsReplace, "replace", 0, 114);
    org.json.JSONObject gps = new org.json.JSONArray(invoke(c, base, config, "-j", "-n", "-GPSLatitude", "-GPSLongitude", "-GPSLatitudeRef", "-GPSLongitudeRef", gpsReplace.getAbsolutePath())).getJSONObject(0);
    boolean replace = gps.has("GPSLatitude") && gps.has("GPSLongitude") && gps.getDouble("GPSLatitude") == 0 && gps.getDouble("GPSLongitude") == 114 && "N".equals(gps.optString("GPSLatitudeRef")) && "E".equals(gps.optString("GPSLongitudeRef"));
    long elapsedMillis = (System.nanoTime() - startNanos) / 1_000_000L;
    return "perlExit=0 noOp=" + noOp + " redo=" + redo + " gpsKeep=" + keep + " gpsReplace=" + replace + " elapsedMs=" + elapsedMillis;
  }
}
