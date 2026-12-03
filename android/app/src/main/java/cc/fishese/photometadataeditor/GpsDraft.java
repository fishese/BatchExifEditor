package cc.fishese.photometadataeditor;

import androidx.exifinterface.media.ExifInterface;
import java.io.IOException;

/** Requested GPS replacement for a private draft. A null request means keep. */
final class GpsDraft {
    final double latitude, longitude;

    GpsDraft(double latitude, double longitude) {
        if (!Double.isFinite(latitude) || !Double.isFinite(longitude)
            || Math.abs(latitude) > 90 || Math.abs(longitude) > 180)
            throw new IllegalArgumentException("Invalid GPS coordinates");
        this.latitude = latitude == 0 ? 0 : latitude;
        this.longitude = longitude == 0 ? 0 : longitude;
    }

    void checkOriginal(ExifTagInventory.Inventory originalTags, String xmp) throws Exception {
        GpsReplacementGuard.check(originalTags);
        XmpDescriptionDraft.requireNoAlternateLocation(xmp);
    }

    boolean matches(ExifInterface exif) {
        double[] actual = exif.getLatLong();
        return actual != null && Math.abs(actual[0] - latitude) <= 0.0000001
            && Math.abs(actual[1] - longitude) <= 0.0000001
            && (latitude < 0 ? "S" : "N").equals(exif.getAttribute(ExifInterface.TAG_GPS_LATITUDE_REF))
            && (longitude < 0 ? "W" : "E").equals(exif.getAttribute(ExifInterface.TAG_GPS_LONGITUDE_REF));
    }

    void verify(ExifInterface staged, ExifTagInventory.Inventory originalTags, String beforeXmp, String stagedXmp) throws Exception {
        checkOriginal(originalTags, beforeXmp);
        XmpDescriptionDraft.requireNoAlternateLocation(stagedXmp);
        if (!matches(staged)) throw new IOException("GPS readback differs");
    }
}
