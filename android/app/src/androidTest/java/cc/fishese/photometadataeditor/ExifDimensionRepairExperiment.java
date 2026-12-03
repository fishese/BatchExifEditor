package cc.fishese.photometadataeditor;

import java.io.IOException;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.Objects;

/** Test-only in-place repair of uniquely named app-private staged copies. */
final class ExifDimensionRepairExperiment {
    private static void require(boolean value, String message) throws IOException { if (!value) throw new IOException(message); }
    private static void put(RandomAccessFile file, long offset, int format, boolean little, int value) throws IOException {
        int size = format == 3 ? 2 : format == 4 ? 4 : 0;
        require(size > 0 && offset >= 0 && offset <= file.length() - size && (size != 2 || value <= 0xffff), "Unsupported dimension patch");
        file.seek(offset);
        for (int i = 0; i < size; i++) file.write((value >>> (8 * (little ? i : size - 1 - i))) & 255);
    }
    static void repair(Path privateDirectory, Path staged, ExifIfd0Dimensions.Result original, JpegFrameDimensions.Result frame) throws Exception {
        require(original != null && frame != null && Files.isRegularFile(staged, LinkOption.NOFOLLOW_LINKS), "Invalid staged file");
        require(staged.toRealPath(LinkOption.NOFOLLOW_LINKS).getParent().equals(privateDirectory.toRealPath(LinkOption.NOFOLLOW_LINKS)), "Staged file outside test directory");
        require(staged.getFileName().toString().matches("pme-xmp-output-[a-f0-9]{32}\\.jpg"), "Unexpected staged file name");
        ExifIfd0Dimensions.Result current;
        try (InputStream in = Files.newInputStream(staged, LinkOption.NOFOLLOW_LINKS)) { current = ExifIfd0Dimensions.read(in); }
        require(original.thumbnailIfd == current.thumbnailIfd && original.littleEndian == current.littleEndian, "EXIF layout changed");
        require(original.width == null ? current.width == null || current.width == frame.width : current.width != null, "Width tag changed unexpectedly");
        require(original.height == null ? current.height == null || current.height == frame.height : current.height != null, "Height tag changed unexpectedly");
        require((original.width == null || original.widthFormat == current.widthFormat) && (original.height == null || original.heightFormat == current.heightFormat), "Dimension types changed");
        try (RandomAccessFile file = new RandomAccessFile(staged.toFile(), "rw")) {
            if (original.width != null && !Objects.equals(original.width, current.width)) put(file, current.widthOffset, current.widthFormat, current.littleEndian, original.width);
            if (original.height != null && !Objects.equals(original.height, current.height)) put(file, current.heightOffset, current.heightFormat, current.littleEndian, original.height);
            file.getFD().sync();
        }
        try (InputStream in = Files.newInputStream(staged, LinkOption.NOFOLLOW_LINKS)) {
            ExifIfd0Dimensions.Result after = ExifIfd0Dimensions.read(in);
            boolean widthOk = original.width == null ? after.width == null || after.width == frame.width : Objects.equals(original.width, after.width);
            boolean heightOk = original.height == null ? after.height == null || after.height == frame.height : Objects.equals(original.height, after.height);
            require(widthOk && heightOk && original.thumbnailIfd == after.thumbnailIfd, "Dimension repair failed readback");
        }
    }
}
