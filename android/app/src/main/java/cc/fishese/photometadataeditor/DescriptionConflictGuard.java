package cc.fishese.photometadataeditor;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;

/** Reject known alternate captions until they can be reconciled. */
final class DescriptionConflictGuard {
    static void check(Path photo, String xmp) throws Exception {
        try (InputStream input = Files.newInputStream(photo, LinkOption.NOFOLLOW_LINKS)) {
            ExifTagInventory.Inventory exif = ExifTagInventory.inspect(input);
            ExifTagInventory.Tag description = exif.tags.get("IFD0:010e");
            if (description != null && !description.isEmptyAsciiText()) throw new IOException("EXIF description requires review");
        }
        checkIptc(photo);
        XmpDescriptionDraft.requireNoAlternateDescription(xmp);
    }
    static void checkIptc(Path photo) throws Exception {
        try (InputStream input = Files.newInputStream(photo, LinkOption.NOFOLLOW_LINKS)) {
            for (String segment : JpegSegmentInventory.inspect(input)) {
                // APP13 can contain IPTC captions. Its contents are not yet
                // reconciled, so preserve it and ask for review.
                if (segment.startsWith("237:")) throw new IOException("IPTC metadata requires review");
            }
        }
    }
}
