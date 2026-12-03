package cc.fishese.photometadataeditor;

import java.io.IOException;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;

/** Narrow replacement matrix; an unchanged old fix is not valid evidence for a new location. */
final class GpsReplacementGuard {
    private static final Set<String> SUPPORTED = new HashSet<>(Arrays.asList(
        "GPS:0000", // Format version.
        "GPS:0001", "GPS:0002", "GPS:0003", "GPS:0004", // Coordinates and references.
        "GPS:0010", "GPS:0011")); // Recorded camera direction and reference, preserved unchanged.

    static void check(ExifTagInventory.Inventory original) throws IOException {
        if (original == null) throw new IllegalArgumentException("Missing original GPS inventory");
        for (String key : original.tags.keySet()) {
            if (key.startsWith("GPS:") && !SUPPORTED.contains(key))
                throw new IOException("Existing GPS field requires review before replacement: " + key);
        }
    }
}
