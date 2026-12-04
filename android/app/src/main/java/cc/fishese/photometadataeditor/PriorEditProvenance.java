package cc.fishese.photometadataeditor;

import androidx.exifinterface.media.ExifInterface;
import java.io.IOException;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/** Validates a previously staged edit before recalculating from its baseline. */
final class PriorEditProvenance {
    final FirstEditProvenance previous;
    final boolean digitized;

    private PriorEditProvenance(Map<String, String> fields, boolean digitized) {
        this.previous = new FirstEditProvenance(fields);
        this.digitized = digitized;
    }

    static PriorEditProvenance inspect(ExifInterface current, ExifTagInventory.Inventory tags, String packet, CaptureTimePlan next) throws Exception {
        Map<String, String> fields = XmpDescriptionDraft.readProvenance(packet);
        String captureStatus = fields.get("originalCaptureTimeStatus");
        boolean originalPresent = "present".equals(captureStatus);
        if (!originalPresent && !"missing".equals(captureStatus)) throw new IOException("Prior edit baseline requires review");
        Set<String> required = new HashSet<>(Arrays.asList("provenanceVersion", "originalCaptureTimeStatus",
            "originalFileName", "initialJobId", "lastAppliedJobId", "originalOffsetTimeStatus", "originalSubsecondsStatus",
            "lastAppliedZone", "lastAppliedOffsetTime", "lastAppliedCaptureTime"));
        if (originalPresent) required.add("originalCaptureTime");
        if ("present".equals(fields.get("originalOffsetTimeStatus"))) required.add("originalOffsetTime");
        else if (!"missing".equals(fields.get("originalOffsetTimeStatus"))) throw new IOException("Original offset status requires review");
        if ("present".equals(fields.get("originalSubsecondsStatus"))) {
            if (!originalPresent) throw new IOException("Original subseconds status requires review");
            required.add("originalSubseconds");
        } else if (!"missing".equals(fields.get("originalSubsecondsStatus"))) throw new IOException("Original subseconds status requires review");
        if (!fields.keySet().equals(required) || !"1".equals(fields.get("provenanceVersion"))
            || (originalPresent && !next.original.equals(fields.get("originalCaptureTime")))
            || !java.util.Objects.equals(next.subseconds, fields.get("originalSubseconds"))
            || fields.get("originalFileName").isEmpty()
            || !fields.get("initialJobId").matches("[a-f0-9]{32}")
            || !fields.get("lastAppliedJobId").matches("[a-f0-9]{32}"))
            throw new IOException("Prior edit baseline requires review");
        if (fields.containsKey("originalOffsetTime") && !FirstEditProvenance.validOffset(fields.get("originalOffsetTime")))
            throw new IOException("Original offset requires review");
        String lastTime = fields.get("lastAppliedCaptureTime"), lastOffset = fields.get("lastAppliedOffsetTime");
        if (!lastTime.matches("[0-9]{4}:[0-9]{2}:[0-9]{2} [0-9]{2}:[0-9]{2}:[0-9]{2}")
            || !FirstEditProvenance.validOffset(lastOffset)) throw new IOException("Prior edit time requires review");
        int minutes = (Integer.parseInt(lastOffset.substring(1, 3)) * 60 + Integer.parseInt(lastOffset.substring(4, 6)))
            * (lastOffset.charAt(0) == '-' ? -1 : 1);
        String wall = lastTime.substring(0, 10).replace(':', '-') + "T" + lastTime.substring(11);
        boolean validOffset = false;
        for (TimeZoneResolver.Candidate candidate : TimeZoneResolver.resolve(wall, fields.get("lastAppliedZone")))
            if (candidate.offsetMinutes == minutes) validOffset = true;
        if (!validOffset || !lastTime.equals(current.getAttribute(ExifInterface.TAG_DATETIME_ORIGINAL))
            || !lastOffset.equals(current.getAttribute(ExifInterface.TAG_OFFSET_TIME_ORIGINAL))
            || !java.util.Objects.equals(next.subseconds, current.getAttribute(ExifInterface.TAG_SUBSEC_TIME_ORIGINAL)))
            throw new IOException("Current capture time differs from prior edit");
        boolean digitized = tags.tags.containsKey("EXIF:9004");
        if (!digitized && (tags.tags.containsKey("EXIF:9012") || tags.tags.containsKey("EXIF:9292")))
            throw new IOException("Incomplete digitized capture time");
        if (digitized && (!lastTime.equals(current.getAttribute(ExifInterface.TAG_DATETIME_DIGITIZED))
            || !lastOffset.equals(current.getAttribute(ExifInterface.TAG_OFFSET_TIME_DIGITIZED))
            || tags.tags.containsKey("EXIF:9292") && !java.util.Objects.equals(next.subseconds, current.getAttribute(ExifInterface.TAG_SUBSEC_TIME_DIGITIZED))))
            throw new IOException("Current digitized time differs from prior edit");
        XmpDescriptionDraft.requireNoAlternateCaptureTime(packet, true);
        return new PriorEditProvenance(fields, digitized);
    }

    FirstEditProvenance next(CaptureTimePlan time, String jobId) {
        if (jobId == null || !jobId.matches("[a-f0-9]{32}")) throw new IllegalArgumentException("Invalid job ID");
        Map<String, String> fields = new LinkedHashMap<>(previous.values);
        fields.put("lastAppliedJobId", jobId);
        fields.put("lastAppliedCaptureTime", time.corrected);
        fields.put("lastAppliedZone", time.zone);
        fields.put("lastAppliedOffsetTime", time.offset);
        return new FirstEditProvenance(fields);
    }
}
