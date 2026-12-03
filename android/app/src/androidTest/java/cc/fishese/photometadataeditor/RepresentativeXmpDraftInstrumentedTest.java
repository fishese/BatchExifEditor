package cc.fishese.photometadataeditor;

import androidx.exifinterface.media.ExifInterface;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import org.junit.Test;
import org.junit.runner.RunWith;
import static org.junit.Assert.*;
import static org.junit.Assume.assumeTrue;

/** Explicitly supplied app-private copies only; never edits the input. */
@RunWith(AndroidJUnit4.class)
public class RepresentativeXmpDraftInstrumentedTest {
    @Test public void testsDescriptionOnPrivateCopy() throws Exception {
        String id = InstrumentationRegistry.getArguments().getString("pmeSampleId");
        assumeTrue(id != null && id.matches("[a-f0-9]{32}"));
        Path cache = InstrumentationRegistry.getInstrumentation().getTargetContext().getCacheDir().toPath();
        Path input = cache.resolve("pme-xmp-input-" + id + ".jpg"), output = cache.resolve("pme-xmp-output-" + id + ".jpg"), result = cache.resolve("pme-xmp-result-" + id + ".txt"), detail = cache.resolve("pme-xmp-detail-" + id + ".txt");
        byte[] before = Files.readAllBytes(input); assertTrue(before.length <= 20_000_000);
        if (!"header checked".equals(XmpLayoutGuard.inspect(new ByteArrayInputStream(before)))) { Files.write(result, "unsupported-layout".getBytes(StandardCharsets.UTF_8)); return; }
        ExifIfd0Dimensions.Result dimensions;
        try { dimensions = ExifIfd0Dimensions.read(new ByteArrayInputStream(before)); }
        catch (java.io.IOException unsupported) { Files.write(detail, String.valueOf(unsupported.getMessage()).getBytes(StandardCharsets.UTF_8)); Files.write(result, "unsupported-dimensions-parse".getBytes(StandardCharsets.UTF_8)); return; }
        JpegFrameDimensions.Result frame;
        try { frame = JpegFrameDimensions.inspect(new ByteArrayInputStream(before)); }
        catch (java.io.IOException unsupported) { Files.write(result, "unsupported-frame".getBytes(StandardCharsets.UTF_8)); return; }
        ExifTagInventory.Inventory originalTags;
        try { originalTags = ExifTagInventory.inspect(new ByteArrayInputStream(before)); }
        catch (java.io.IOException unsupported) { Files.write(detail, String.valueOf(unsupported.getMessage()).getBytes(StandardCharsets.UTF_8)); Files.write(result, "unsupported-exif-inventory".getBytes(StandardCharsets.UTF_8)); return; }
        java.util.List<String> originalSegments;
        try { originalSegments = JpegSegmentInventory.inspect(new ByteArrayInputStream(before)); }
        catch (java.io.IOException unsupported) { Files.write(detail, String.valueOf(unsupported.getMessage()).getBytes(StandardCharsets.UTF_8)); Files.write(result, "unsupported-segment-inventory".getBytes(StandardCharsets.UTF_8)); return; }
        String imageBefore;
        try { imageBefore = JpegFingerprint.hash(new ByteArrayInputStream(before), true); }
        catch (Exception unsupported) { Files.write(result, "unsupported-image".getBytes(StandardCharsets.UTF_8)); return; }
        Files.copy(input, output);
        ExifInterface original = new ExifInterface(input.toString()), staged = new ExifInterface(output.toString());
        String existing;
        try { existing = XmpDescriptionReader.decode(staged.getAttributeBytes(ExifInterface.TAG_XMP)); }
        catch (java.io.IOException unsupported) { Files.write(result, "unsupported-encoding".getBytes(StandardCharsets.UTF_8)); return; }
        XmpDescriptionDraft.Result draft;
        try { draft = XmpDescriptionDraft.draft(existing, true, "珊瑚テスト 🐢 & coral"); }
        catch (Exception unsupported) { Files.write(detail, String.valueOf(unsupported.getMessage()).getBytes(StandardCharsets.UTF_8)); Files.write(result, "unsupported-xmp".getBytes(StandardCharsets.UTF_8)); return; }
        if (draft.unchanged) { Files.write(result, "already-unchanged".getBytes(StandardCharsets.UTF_8)); return; }
        staged.setAttribute(ExifInterface.TAG_XMP, draft.packet);
        if (!dimensions.thumbnailIfd) {
            staged.setAttribute(ExifInterface.TAG_IMAGE_WIDTH, dimensions.width == null ? null : dimensions.width.toString());
            staged.setAttribute(ExifInterface.TAG_IMAGE_LENGTH, dimensions.height == null ? null : dimensions.height.toString());
        }
        staged.saveAttributes();
        if (dimensions.thumbnailIfd) {
            try { ExifDimensionRepairExperiment.repair(cache, output, dimensions, frame); }
            catch (java.io.IOException unsupported) { Files.write(detail, String.valueOf(unsupported.getMessage()).getBytes(StandardCharsets.UTF_8)); Files.write(result, "unsupported-dimension-repair".getBytes(StandardCharsets.UTF_8)); return; }
        }
        byte[] after = Files.readAllBytes(output); assertEquals(imageBefore, JpegFingerprint.hash(new ByteArrayInputStream(after), true));
        try {
            if (!originalSegments.equals(JpegSegmentInventory.inspect(new ByteArrayInputStream(after)))) { Files.write(result, "rejected-segment-changes".getBytes(StandardCharsets.UTF_8)); return; }
        } catch (java.io.IOException unsupported) { Files.write(detail, String.valueOf(unsupported.getMessage()).getBytes(StandardCharsets.UTF_8)); Files.write(result, "unsupported-segment-inventory".getBytes(StandardCharsets.UTF_8)); return; }
        try {
            ExifLossWarnings.Result changes = ExifLossWarnings.classify(originalTags, ExifTagInventory.inspect(new ByteArrayInputStream(after)), frame);
            if (!changes.unexpected.isEmpty()) { Files.write(detail, String.join(",", changes.unexpected).getBytes(StandardCharsets.UTF_8)); Files.write(result, "rejected-exif-changes".getBytes(StandardCharsets.UTF_8)); return; }
        } catch (java.io.IOException unsupported) { Files.write(detail, String.valueOf(unsupported.getMessage()).getBytes(StandardCharsets.UTF_8)); Files.write(result, "unsupported-exif-inventory".getBytes(StandardCharsets.UTF_8)); return; }
        ExifIfd0Dimensions.Result afterDimensions = ExifIfd0Dimensions.read(new ByteArrayInputStream(after));
        if (dimensions.width == null) assertTrue(afterDimensions.width == null || afterDimensions.width == frame.width); else assertEquals(dimensions.width, afterDimensions.width);
        if (dimensions.height == null) assertTrue(afterDimensions.height == null || afterDimensions.height == frame.height); else assertEquals(dimensions.height, afterDimensions.height);
        ExifInterface reread = new ExifInterface(output.toString());
        assertArrayEquals(original.getAttributeBytes(ExifInterface.TAG_MAKER_NOTE), reread.getAttributeBytes(ExifInterface.TAG_MAKER_NOTE));
        assertArrayEquals(original.getThumbnailBytes(), reread.getThumbnailBytes());
        for (String tag : new String[]{ExifInterface.TAG_MAKE, ExifInterface.TAG_MODEL, ExifInterface.TAG_DATETIME_ORIGINAL, ExifInterface.TAG_DATETIME_DIGITIZED, ExifInterface.TAG_DATETIME, ExifInterface.TAG_OFFSET_TIME_ORIGINAL, ExifInterface.TAG_OFFSET_TIME_DIGITIZED, ExifInterface.TAG_SUBSEC_TIME_ORIGINAL, ExifInterface.TAG_SUBSEC_TIME_DIGITIZED, ExifInterface.TAG_GPS_LATITUDE, ExifInterface.TAG_GPS_LONGITUDE, ExifInterface.TAG_GPS_LATITUDE_REF, ExifInterface.TAG_GPS_LONGITUDE_REF}) assertEquals(original.getAttribute(tag), reread.getAttribute(tag));
        String xmp = XmpDescriptionReader.decode(reread.getAttributeBytes(ExifInterface.TAG_XMP));
        XmpDescriptionReader.Result description = XmpDescriptionReader.inspect(xmp, XmpLayoutGuard.inspect(new ByteArrayInputStream(after)));
        assertEquals("reported", description.state); assertEquals("珊瑚テスト 🐢 & coral", description.value);
        assertTrue(XmpDescriptionDraft.draft(xmp, true, "珊瑚テスト 🐢 & coral").unchanged);
        StagedDescriptionVerifier.Result verified = StagedDescriptionVerifier.verify(cache, input, output, "珊瑚テスト 🐢 & coral");
        if (verified.status != StagedDescriptionVerifier.Status.MATCHES_DRAFT && verified.status != StagedDescriptionVerifier.Status.MATCHES_DRAFT_WITH_WARNINGS) { Files.write(detail, String.valueOf(verified.reason).getBytes(StandardCharsets.UTF_8)); Files.write(result, "rejected-combined-verification".getBytes(StandardCharsets.UTF_8)); return; }
        assertArrayEquals(before, Files.readAllBytes(input));
        if (!verified.warnings.isEmpty()) Files.write(detail, String.join(", ", verified.warnings).getBytes(StandardCharsets.UTF_8));
        Files.write(result, (verified.warnings.isEmpty() ? "tested" : "tested-with-warnings").getBytes(StandardCharsets.UTF_8));
    }
}
