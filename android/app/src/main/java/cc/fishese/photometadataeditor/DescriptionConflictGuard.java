package cc.fishese.photometadataeditor;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;

/** Reject known alternate captions until they can be reconciled. */
final class DescriptionConflictGuard {
    static void check(Path photo, String xmp) throws Exception {
        check(photo, xmp, true, false, false);
    }

    static void check(Path photo, String xmp, boolean description, boolean captureTime, boolean replaceGps) throws Exception {
        if (description) {
            checkDescription(photo);
            XmpDescriptionDraft.requireNoAlternateDescription(xmp);
        } else if (replaceGps && !captureTime) {
            XmpDescriptionDraft.requireWellFormed(xmp);
        }
        if (!description && !captureTime) return;

        try (InputStream input = Files.newInputStream(photo, LinkOption.NOFOLLOW_LINKS)) {
            JpegSegmentInventory.inspect(input, description, captureTime);
        }
    }

    private static void checkDescription(Path photo) throws Exception {
        try (InputStream input = Files.newInputStream(photo, LinkOption.NOFOLLOW_LINKS)) {
            ExifTagInventory.Inventory exif = ExifTagInventory.inspect(input);
            ExifTagInventory.Tag description = exif.tags.get("IFD0:010e");
            if (description != null && !description.isEmptyAsciiText()) throw new IOException("EXIF description requires review");
        }
    }
}
