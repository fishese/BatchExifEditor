package cc.fishese.photometadataeditor;

import androidx.exifinterface.media.ExifInterface;
import java.io.IOException;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/** Expected first-edit fields for an isolated staged copy. */
final class FirstEditProvenance {
    final Map<String, String> values;

    FirstEditProvenance(Map<String, String> values) {
        this.values = Collections.unmodifiableMap(new LinkedHashMap<>(values));
    }
    FirstEditProvenance(BackupPlanStore.Plan source, CaptureTimePlan time, String jobId,
                        ExifInterface original, ExifTagInventory.Inventory tags) throws IOException {
        if (source == null || time == null || jobId == null || !jobId.matches("[a-f0-9]{32}"))
            throw new IllegalArgumentException("A source, capture plan and job ID are required");
        String originalOffset = tags.tags.containsKey("EXIF:9011")
            ? original.getAttribute(ExifInterface.TAG_OFFSET_TIME_ORIGINAL) : null;
        if (originalOffset != null && !validOffset(originalOffset)) throw new IOException("Original offset requires review");
        if (tags.tags.containsKey("EXIF:9011") && originalOffset == null) throw new IOException("Original offset unreadable");
        boolean hasOriginalCaptureTime = tags.tags.containsKey("EXIF:9003");
        Map<String, String> fields = new LinkedHashMap<>();
        fields.put("provenanceVersion", "1");
        fields.put("originalCaptureTimeStatus", hasOriginalCaptureTime ? "present" : "missing");
        if (hasOriginalCaptureTime) fields.put("originalCaptureTime", time.original);
        fields.put("originalFileName", source.sourceName);
        fields.put("initialJobId", jobId);
        fields.put("lastAppliedJobId", jobId);
        fields.put("lastAppliedCaptureTime", time.corrected);
        fields.put("originalOffsetTimeStatus", originalOffset == null ? "missing" : "present");
        if (originalOffset != null) fields.put("originalOffsetTime", originalOffset);
        boolean hasOriginalSubseconds = hasOriginalCaptureTime && time.subseconds != null;
        fields.put("originalSubsecondsStatus", hasOriginalSubseconds ? "present" : "missing");
        if (hasOriginalSubseconds) fields.put("originalSubseconds", time.subseconds);
        fields.put("lastAppliedZone", time.zone);
        fields.put("lastAppliedOffsetTime", time.offset);
        values = Collections.unmodifiableMap(fields);
    }

    static boolean validOffset(String offset) {
        if (!offset.matches("[+-][0-9]{2}:[0-9]{2}")) return false;
        int hours = Integer.parseInt(offset.substring(1, 3)), minutes = Integer.parseInt(offset.substring(4, 6));
        return hours <= 14 && minutes < 60 && (hours != 14 || minutes == 0);
    }
}
