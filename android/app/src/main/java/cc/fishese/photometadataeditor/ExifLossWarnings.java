package cc.fishese.photometadataeditor;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Classifies only specifically approved removals. It never authorizes a write. */
final class ExifLossWarnings {
    private static final Map<String, String> APPROVED;
    static {
        Map<String, String> approved = new LinkedHashMap<>();
        approved.put("EXIF:9400", "Ambient temperature");
        approved.put("EXIF:9402", "Pressure");
        approved.put("EXIF:9403", "Water depth");
        approved.put("EXIF:9404", "Acceleration");
        approved.put("IFD0:4746", "Rating");
        approved.put("INTEROP:0002", "Interoperability version");
        APPROVED = Collections.unmodifiableMap(approved);
    }

    static final class Result {
        final List<String> warnings, unexpected;
        Result(List<String> warnings, List<String> unexpected) {
            this.warnings = Collections.unmodifiableList(new ArrayList<>(warnings));
            this.unexpected = Collections.unmodifiableList(new ArrayList<>(unexpected));
        }
    }

    static Result classify(ExifTagInventory.Inventory before, ExifTagInventory.Inventory after, JpegFrameDimensions.Result frame) throws IOException {
        List<String> warnings = new ArrayList<>(), unexpected = new ArrayList<>();
        for (String key : ExifTagInventory.unexpected(before, after, frame)) {
            String label = APPROVED.get(key);
            // This exception covers removal only. A changed or added value,
            // byte-order change, and unrelated tags still require review.
            if (label != null && before.tags.containsKey(key) && !after.tags.containsKey(key)) warnings.add(label);
            else unexpected.add(key);
        }
        return new Result(warnings, unexpected);
    }
}
