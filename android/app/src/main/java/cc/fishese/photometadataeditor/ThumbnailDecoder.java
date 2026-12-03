package cc.fishese.photometadataeditor;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Matrix;
import androidx.exifinterface.media.ExifInterface;
import java.io.IOException;
import java.io.InputStream;

/** Bounded preview decoder for providers or Android versions without loadThumbnail. */
final class ThumbnailDecoder {
    interface Opener { InputStream open() throws IOException; }
    static Bitmap decode(Opener source) throws Exception {
        BitmapFactory.Options bounds = new BitmapFactory.Options(); bounds.inJustDecodeBounds = true;
        try (InputStream in = source.open()) { if (in == null) throw new IOException("Photo unavailable"); BitmapFactory.decodeStream(in, null, bounds); }
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) throw new IOException("Invalid image dimensions");
        int sample = 1, maximum = Math.max(bounds.outWidth, bounds.outHeight);
        while (maximum / sample > 320 && sample < (1 << 30)) sample *= 2;
        BitmapFactory.Options options = new BitmapFactory.Options(); options.inSampleSize = sample;
        Bitmap image;
        try (InputStream in = source.open()) { if (in == null) throw new IOException("Photo unavailable"); image = BitmapFactory.decodeStream(in, null, options); }
        if (image == null) throw new IOException("Cannot decode photo");
        try {
            ExifInterface exif;
            try (InputStream in = source.open()) { if (in == null) throw new IOException("Photo unavailable"); exif = new ExifInterface(in); }
            boolean flip = exif.isFlipped(); int rotation = exif.getRotationDegrees();
            if (!flip && rotation == 0) return image;
            Matrix transform = new Matrix();
            if (flip) transform.setScale(-1, 1);
            if (rotation != 0) transform.postRotate(rotation);
            Bitmap oriented = Bitmap.createBitmap(image, 0, 0, image.getWidth(), image.getHeight(), transform, true);
            if (oriented != image) image.recycle();
            return oriented;
        } catch (Exception e) { image.recycle(); throw e; }
    }
}
