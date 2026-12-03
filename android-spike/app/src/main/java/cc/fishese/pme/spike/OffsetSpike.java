package cc.fishese.pme.spike;

import android.content.Context;
import java.io.File;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Iterator;
import java.util.List;
import org.json.JSONObject;

/** Synthetic-copy-only timezone experiment; not a production writer. */
final class OffsetSpike {
  private static String wall(String exif) { return exif.substring(0, 10).replace(':', '-') + "T" + exif.substring(11); }
  private static String formatOffset(int minutes) {
    if (Math.abs(minutes) > 840) throw new IllegalArgumentException("Unsupported offset");
    return String.format(java.util.Locale.ROOT, "%s%02d:%02d", minutes < 0 ? "-" : "+", Math.abs(minutes) / 60, Math.abs(minutes) % 60);
  }
  private static String resolve(String corrected, String zone, Integer chosenMinutes) throws Exception {
    if (zone == null || zone.isEmpty()) throw new Exception("Timezone not confirmed");
    List<TimeZoneResolver.Candidate> candidates = TimeZoneResolver.resolve(wall(corrected), zone);
    if (candidates.isEmpty()) throw new Exception("Nonexistent local time");
    if (candidates.size() == 1) return formatOffset(candidates.get(0).offsetMinutes);
    if (chosenMinutes == null) throw new Exception("Repeated local time requires selection");
    for (TimeZoneResolver.Candidate candidate : candidates) if (candidate.offsetMinutes == chosenMinutes) return formatOffset(candidate.offsetMinutes);
    throw new Exception("Selected offset is not valid for this time");
  }
  private static boolean candidateMatches(String corrected, String zone, String offset) throws Exception {
    for (TimeZoneResolver.Candidate candidate : TimeZoneResolver.resolve(wall(corrected), zone)) if (formatOffset(candidate.offsetMinutes).equals(offset)) return true;
    return false;
  }
  private static boolean validOffset(String offset) {
    if (!offset.matches("[+-][0-9]{2}:[0-9]{2}")) return false;
    int h = Integer.parseInt(offset.substring(1, 3)), m = Integer.parseInt(offset.substring(4, 6));
    return h <= 14 && m < 60 && (h != 14 || m == 0);
  }
  private static void apply(Context c, PerlSpike.RuntimeFiles runtime, File file, int seconds, String zone, Integer choice) throws Exception {
    PerlSpike.checkLayout(file);
    JSONObject m = PerlSpike.metadata(c, runtime.base, runtime.config, file); PerlSpike.rejectCopies(m);
    Iterator<String> keys = m.keys();
    while (keys.hasNext()) {
      String key = keys.next();
      if ((key.endsWith(":DateTimeOriginal") && !key.equals("ExifIFD:DateTimeOriginal")) || (key.endsWith(":CreateDate") && !key.equals("ExifIFD:CreateDate"))) throw new Exception("Unsupported capture-time metadata location");
    }
    for (String key : new String[]{"IFD0:ApplicationNotes", "XMP-photoshop:DateCreated", "IPTC:DateCreated", "IPTC:TimeCreated", "IPTC:DigitalCreationDate", "IPTC:DigitalCreationTime"}) if (m.has(key)) throw new Exception("Unsupported capture-time metadata");
    String current = m.optString("ExifIFD:DateTimeOriginal", ""), digitized = m.optString("ExifIFD:CreateDate", "");
    if (current.isEmpty() || (!digitized.isEmpty() && !current.equals(digitized))) throw new Exception("Capture times require review");
    if (m.has("ExifIFD:SubSecTimeOriginal") && !m.optString("ExifIFD:SubSecTimeOriginal").matches("[0-9]{1,9}")) throw new Exception("Invalid EXIF subseconds");
    if (m.has("ExifIFD:SubSecTimeDigitized") && !m.optString("ExifIFD:SubSecTimeDigitized").matches("[0-9]{1,9}")) throw new Exception("Invalid EXIF subseconds");
    if (m.has("ExifIFD:SubSecTimeDigitized") && !m.optString("ExifIFD:SubSecTimeDigitized").equals(m.optString("ExifIFD:SubSecTimeOriginal"))) throw new Exception("Conflicting EXIF subseconds");
    String currentOffset = m.optString("ExifIFD:OffsetTimeOriginal", ""), digitizedOffset = m.optString("ExifIFD:OffsetTimeDigitized", "");
    if ((!currentOffset.isEmpty() && !validOffset(currentOffset)) || (!digitizedOffset.isEmpty() && (!validOffset(digitizedOffset) || digitized.isEmpty() || !digitizedOffset.equals(currentOffset)))) throw new Exception("Existing offsets require review");
    boolean first = !m.has("XMP-pme:ProvenanceVersion");
    String original = first ? current : m.optString("XMP-pme:OriginalCaptureTime", "");
    if (first) {
      Iterator<String> provenance = m.keys(); while (provenance.hasNext()) if (provenance.next().startsWith("XMP-pme:")) throw new Exception("Partial provenance");
    } else {
      String previous = m.optString("XMP-pme:LastAppliedJobId", ""), previousZone = m.optString("XMP-pme:LastAppliedZone", ""), previousOffset = m.optString("XMP-pme:LastAppliedOffsetTime", "");
      if (!"1".equals(m.optString("XMP-pme:ProvenanceVersion")) || !"present".equals(m.optString("XMP-pme:OriginalCaptureTimeStatus")) || original.isEmpty() || m.optString("XMP-pme:OriginalFileName").isEmpty() || m.optString("XMP-pme:InitialJobId").isEmpty() || !previous.matches("offset--?[0-9]+") || previousZone.isEmpty() || !validOffset(previousOffset)) throw new Exception("Incomplete timezone provenance");
      String originalOffsetStatus = m.optString("XMP-pme:OriginalOffsetTimeStatus", ""), originalSubsecondsStatus = m.optString("XMP-pme:OriginalSubsecondsStatus", "");
      if (!("present".equals(originalOffsetStatus) && validOffset(m.optString("XMP-pme:OriginalOffsetTime", "")) || "missing".equals(originalOffsetStatus) && !m.has("XMP-pme:OriginalOffsetTime"))) throw new Exception("Incomplete original offset provenance");
      if (!("present".equals(originalSubsecondsStatus) && m.has("ExifIFD:SubSecTimeOriginal") && m.optString("XMP-pme:OriginalSubseconds", "").equals(m.optString("ExifIFD:SubSecTimeOriginal")) || "missing".equals(originalSubsecondsStatus) && !m.has("XMP-pme:OriginalSubseconds") && !m.has("ExifIFD:SubSecTimeOriginal"))) throw new Exception("Contradictory original subseconds");
      if (!current.equals(PerlSpike.shifted(original, Integer.parseInt(previous.substring(7)))) || !currentOffset.equals(previousOffset) || (!digitized.isEmpty() && !digitizedOffset.equals(previousOffset)) || !candidateMatches(current, previousZone, previousOffset)) throw new Exception("Contradictory timezone provenance");
    }
    String target = PerlSpike.shifted(original, seconds), targetOffset = resolve(target, zone, choice);
    if (!first && current.equals(target) && currentOffset.equals(targetOffset) && zone.equals(m.optString("XMP-pme:LastAppliedZone"))) return;
    List<String> args = new ArrayList<>(Arrays.asList("-overwrite_original", "-DateTimeOriginal=" + target, "-OffsetTimeOriginal=" + targetOffset, "-XMP-pme:LastAppliedJobId=offset-" + seconds, "-XMP-pme:LastAppliedZone=" + zone, "-XMP-pme:LastAppliedOffsetTime=" + targetOffset));
    if (!digitized.isEmpty()) { args.add("-CreateDate=" + target); args.add("-OffsetTimeDigitized=" + targetOffset); }
    if (first) {
      args.addAll(Arrays.asList("-XMP-pme:ProvenanceVersion=1", "-XMP-pme:OriginalCaptureTime=" + original, "-XMP-pme:OriginalCaptureTimeStatus=present", "-XMP-pme:OriginalFileName=input.jpg", "-XMP-pme:InitialJobId=offset-first"));
      args.add("-XMP-pme:OriginalOffsetTimeStatus=" + (currentOffset.isEmpty() ? "missing" : "present"));
      args.add("-XMP-pme:OriginalSubsecondsStatus=" + (m.has("ExifIFD:SubSecTimeOriginal") ? "present" : "missing"));
      if (!currentOffset.isEmpty()) args.add("-XMP-pme:OriginalOffsetTime=" + currentOffset);
      if (m.has("ExifIFD:SubSecTimeOriginal")) args.add("-XMP-pme:OriginalSubseconds=" + m.optString("ExifIFD:SubSecTimeOriginal"));
      if (m.optString("XMP-xmpMM:PreservedFileName", "").isEmpty()) args.add("-XMP-xmpMM:PreservedFileName=input.jpg");
    }
    args.addAll(Arrays.asList("-tagsFromFile", "@", "-XMP-x:XMPToolkit>XMP-x:XMPToolkit", file.getAbsolutePath()));
    PerlSpike.invoke(c, runtime.base, runtime.config, args.toArray(new String[0]));
    JSONObject after = PerlSpike.metadata(c, runtime.base, runtime.config, file); PerlSpike.rejectCopies(after);
    if (!target.equals(after.optString("ExifIFD:DateTimeOriginal")) || !targetOffset.equals(after.optString("ExifIFD:OffsetTimeOriginal")) || !original.equals(after.optString("XMP-pme:OriginalCaptureTime")) || !zone.equals(after.optString("XMP-pme:LastAppliedZone")) || !targetOffset.equals(after.optString("XMP-pme:LastAppliedOffsetTime")) || (!digitized.isEmpty() && (!target.equals(after.optString("ExifIFD:CreateDate")) || !targetOffset.equals(after.optString("ExifIFD:OffsetTimeDigitized"))))) throw new Exception("Timezone metadata readback failed");
  }
  private static void applyCombined(Context c, PerlSpike.RuntimeFiles runtime, File file, int seconds, String zone, Integer selected, boolean gps, String gpsMode, double latitude, double longitude, boolean description) throws Exception {
    if (description) PerlSpike.checkDescription(c, runtime.base, runtime.config, file);
    if (gps) PerlSpike.checkGps(c, runtime.base, runtime.config, file, gpsMode, latitude, longitude);
    apply(c, runtime, file, seconds, zone, selected);
    if (gps) PerlSpike.applyGps(c, runtime.base, runtime.config, file, gpsMode, latitude, longitude);
    if (description) PerlSpike.applyDescription(c, runtime.base, runtime.config, file, "珊瑚テスト");
  }
  static String run(Context c, String scenario) throws Exception {
    PerlSpike.RuntimeFiles runtime = PerlSpike.prepare(c); File root = c.getFilesDir(), input = new File(root, "input.jpg"), first = new File(root, "offset-first.jpg"), repeat = new File(root, "offset-repeat.jpg"), redo = new File(root, "offset-redo.jpg");
    Files.copy(input.toPath(), first.toPath(), StandardCopyOption.REPLACE_EXISTING);
    int seconds = scenario.equals("negative") ? -3600 : 3600; String zone = scenario.equals("unconfirmed") ? null : "America/Los_Angeles";
    Integer selected = null;
    if (scenario.equals("early")) selected = -420;
    else if (scenario.equals("late")) selected = -480;
    if (scenario.equals("metadata-warning")) {
      String expected = "Metadata parser reported a warning or error";
      try { applyCombined(c, runtime, first, seconds, zone, selected, false, "keep", 0, 0, false); throw new Exception("Expected rejection did not occur"); }
      catch (Exception e) { if (!expected.equals(e.getMessage())) throw e; }
      return "offsetRejected=" + expected + " unchanged=" + Arrays.equals(Files.readAllBytes(input.toPath()), Files.readAllBytes(first.toPath()));
    }
    if (scenario.startsWith("description-") || scenario.startsWith("location-")) {
      String expected = scenario.startsWith("description-") ? "Alternate description requires review" : "Unsupported alternate location metadata";
      try { applyCombined(c, runtime, first, seconds, zone, selected, true, "replace", 0, 114, scenario.startsWith("description-")); throw new Exception("Expected rejection did not occur"); }
      catch (Exception e) { if (!expected.equals(e.getMessage())) throw e; }
      return "offsetRejected=" + expected + " unchanged=" + Arrays.equals(Files.readAllBytes(input.toPath()), Files.readAllBytes(first.toPath()));
    }
    if (Arrays.asList("gap", "overlap", "unconfirmed", "invalid-subseconds", "invalid-offset").contains(scenario)) {
      String expected = scenario.equals("gap") ? "Nonexistent local time" : scenario.equals("overlap") ? "Repeated local time requires selection" : scenario.equals("invalid-subseconds") ? "Invalid EXIF subseconds" : scenario.equals("invalid-offset") ? "Existing offsets require review" : "Timezone not confirmed";
      try { apply(c, runtime, first, seconds, zone, selected); throw new Exception("Expected rejection did not occur"); }
      catch (Exception e) { if (!expected.equals(e.getMessage())) throw e; }
      return "offsetRejected=" + expected + " unchanged=" + Arrays.equals(Files.readAllBytes(input.toPath()), Files.readAllBytes(first.toPath()));
    }
    if (!Arrays.asList("unique", "unique-missing", "leading", "negative", "early", "late", "switch", "tampered", "lost-baseline", "altered-subseconds", "combined", "keep", "south", "decimal", "all").contains(scenario)) throw new Exception("Unknown offset scenario");
    boolean gpsScenario = Arrays.asList("combined", "keep", "south", "decimal", "all").contains(scenario);
    String gpsMode = scenario.equals("keep") ? "keep" : "replace";
    double latitude = scenario.equals("south") ? -22.3 : scenario.equals("decimal") ? 22.123456789 : 0, longitude = scenario.equals("south") ? -114.125 : scenario.equals("decimal") ? -114.987654321 : 114;
    applyCombined(c, runtime, first, seconds, zone, selected, gpsScenario, gpsMode, latitude, longitude, scenario.equals("all"));
    JSONObject firstMeta = PerlSpike.metadata(c, runtime.base, runtime.config, first);
    Files.copy(first.toPath(), repeat.toPath(), StandardCopyOption.REPLACE_EXISTING);
    if (Arrays.asList("tampered", "lost-baseline", "altered-subseconds").contains(scenario)) {
      String alteration = scenario.equals("tampered") ? "-OffsetTimeOriginal=+00:00" : scenario.equals("lost-baseline") ? "-XMP-pme:OriginalOffsetTime=" : "-XMP-pme:OriginalSubseconds=456";
      PerlSpike.invoke(c, runtime.base, runtime.config, "-overwrite_original", alteration, repeat.getAbsolutePath());
      byte[] altered = Files.readAllBytes(repeat.toPath());
      try { apply(c, runtime, repeat, seconds, zone, selected); throw new Exception("Expected rejection did not occur"); }
      catch (Exception e) { if (!Arrays.asList("Existing offsets require review", "Contradictory timezone provenance", "Incomplete original offset provenance", "Contradictory original subseconds").contains(e.getMessage())) throw e; }
      return "offsetTampered=" + scenario + " rejected unchanged=" + Arrays.equals(altered, Files.readAllBytes(repeat.toPath()));
    }
    applyCombined(c, runtime, repeat, seconds, zone, selected, gpsScenario, gpsMode, latitude, longitude, scenario.equals("all"));
    Files.copy(repeat.toPath(), redo.toPath(), StandardCopyOption.REPLACE_EXISTING);
    int redoSeconds = scenario.equals("negative") ? -7200 : Arrays.asList("unique", "unique-missing", "leading", "combined", "keep", "south", "decimal", "all").contains(scenario) ? 14400 : scenario.equals("switch") ? 3600 : 7200;
    String redoZone = scenario.equals("switch") ? "Asia/Hong_Kong" : zone;
    applyCombined(c, runtime, redo, redoSeconds, redoZone, null, gpsScenario, gpsMode, latitude, longitude, scenario.equals("all"));
    JSONObject redoMeta = PerlSpike.metadata(c, runtime.base, runtime.config, redo);
    boolean noOp = Arrays.equals(Files.readAllBytes(first.toPath()), Files.readAllBytes(repeat.toPath()));
    boolean baseline = firstMeta.optString("XMP-pme:OriginalCaptureTime").equals(redoMeta.optString("XMP-pme:OriginalCaptureTime")) && firstMeta.optString("XMP-pme:OriginalOffsetTime").equals(redoMeta.optString("XMP-pme:OriginalOffsetTime")) && PerlSpike.shifted(firstMeta.optString("XMP-pme:OriginalCaptureTime"), redoSeconds).equals(redoMeta.optString("ExifIFD:DateTimeOriginal"));
    return "offsetPassed=" + scenario + " first=" + firstMeta.optString("ExifIFD:OffsetTimeOriginal") + " redo=" + redoMeta.optString("ExifIFD:OffsetTimeOriginal") + " noOp=" + noOp + " baseline=" + baseline;
  }
}
