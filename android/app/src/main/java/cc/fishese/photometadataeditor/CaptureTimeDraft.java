package cc.fishese.photometadataeditor;

import androidx.exifinterface.media.ExifInterface;
import java.io.IOException;
import java.util.Objects;

/** Narrow first-edit time check for private drafts; provenance is not written. */
final class CaptureTimeDraft {
    static boolean checkOriginal(ExifInterface original, ExifTagInventory.Inventory tags, String xmp, CaptureTimePlan plan) throws Exception {
        return checkOriginal(original, tags, xmp, plan, false);
    }

    static boolean checkOriginal(ExifInterface original, ExifTagInventory.Inventory tags, String xmp, CaptureTimePlan plan, boolean allowMissingExif) throws Exception {
        if (!tags.tags.containsKey("EXIF:9003")) {
            if (!allowMissingExif) throw new IOException("Original capture time changed");
            XmpDescriptionDraft.requireNoAlternateCaptureTime(xmp);
            return false;
        }
        if (!plan.original.equals(original.getAttribute(ExifInterface.TAG_DATETIME_ORIGINAL))
            || !Objects.equals(plan.subseconds, original.getAttribute(ExifInterface.TAG_SUBSEC_TIME_ORIGINAL)))
            throw new IOException("Original capture time changed");
        boolean digitized = tags.tags.containsKey("EXIF:9004");
        boolean digitizedSubseconds = tags.tags.containsKey("EXIF:9292");
        boolean digitizedOffset = tags.tags.containsKey("EXIF:9012");
        if (!digitized && (digitizedSubseconds || digitizedOffset)) throw new IOException("Incomplete digitized capture time");
        if (digitized) {
            if (!plan.original.equals(original.getAttribute(ExifInterface.TAG_DATETIME_DIGITIZED)))
                throw new IOException("Digitized capture time differs");
            if (digitizedSubseconds && !Objects.equals(plan.subseconds, original.getAttribute(ExifInterface.TAG_SUBSEC_TIME_DIGITIZED)))
                throw new IOException("Digitized subseconds differ");
            if (digitizedOffset && (!tags.tags.containsKey("EXIF:9011") || !Objects.equals(original.getAttribute(ExifInterface.TAG_OFFSET_TIME_ORIGINAL), original.getAttribute(ExifInterface.TAG_OFFSET_TIME_DIGITIZED))))
                throw new IOException("Digitized offset differs");
        }
        XmpDescriptionDraft.requireNoAlternateCaptureTime(xmp);
        return digitized;
    }

    static boolean verify(ExifInterface original, ExifInterface staged, ExifTagInventory.Inventory originalTags, ExifTagInventory.Inventory stagedTags, String originalXmp, String stagedXmp, CaptureTimePlan plan, FirstEditProvenance previous, boolean allowProvenance) throws Exception {
        return verify(original, staged, originalTags, stagedTags, originalXmp, stagedXmp, plan, previous, allowProvenance, false);
    }

    static boolean verify(ExifInterface original, ExifInterface staged, ExifTagInventory.Inventory originalTags, ExifTagInventory.Inventory stagedTags, String originalXmp, String stagedXmp, CaptureTimePlan plan, FirstEditProvenance previous, boolean allowProvenance, boolean allowMissingExif) throws Exception {
        boolean digitized;
        if (previous == null) digitized = checkOriginal(original, originalTags, originalXmp, plan, allowMissingExif);
        else {
            PriorEditProvenance prior = PriorEditProvenance.inspect(original, originalTags, originalXmp, plan);
            if (!prior.previous.values.equals(previous.values)) throw new IOException("Prior provenance changed");
            digitized = prior.digitized;
        }
        XmpDescriptionDraft.requireNoAlternateCaptureTime(stagedXmp, allowProvenance);
        if (!plan.corrected.equals(staged.getAttribute(ExifInterface.TAG_DATETIME_ORIGINAL))
            || !plan.offset.equals(staged.getAttribute(ExifInterface.TAG_OFFSET_TIME_ORIGINAL))
            || !Objects.equals(plan.subseconds, staged.getAttribute(ExifInterface.TAG_SUBSEC_TIME_ORIGINAL)))
            throw new IOException("Capture time readback differs");
        if (digitized && (!stagedTags.tags.containsKey("EXIF:9004") || !stagedTags.tags.containsKey("EXIF:9012")
            || !plan.corrected.equals(staged.getAttribute(ExifInterface.TAG_DATETIME_DIGITIZED))
            || !plan.offset.equals(staged.getAttribute(ExifInterface.TAG_OFFSET_TIME_DIGITIZED))))
            throw new IOException("Digitized time readback differs");
        return digitized;
    }
}
