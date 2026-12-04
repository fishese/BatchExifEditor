package cc.fishese.photometadataeditor;

import android.graphics.Bitmap;
import androidx.exifinterface.media.ExifInterface;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.Test;
import org.junit.runner.RunWith;
import static org.junit.Assert.*;

@RunWith(AndroidJUnit4.class)
public class DescriptionStagePreparationInstrumentedTest {
    private static final String ID = "0123456789abcdef0123456789abcdef", URI = "content://example/photo";
    private static final String XMP = "<x:xmpmeta xmlns:x='adobe:ns:meta/' xmlns:rdf='http://www.w3.org/1999/02/22-rdf-syntax-ns#' xmlns:dc='http://purl.org/dc/elements/1.1/'><rdf:RDF><rdf:Description><dc:description><rdf:Alt><rdf:li xml:lang='x-default'>old</rdf:li><rdf:li xml:lang='fr'>texte</rdf:li></rdf:Alt></dc:description></rdf:Description></rdf:RDF></x:xmpmeta>";
    private static class Source implements OriginalBackupPreparer.Source {
        final byte[] data;
        Source(byte[] data) { this.data = data; }
        public String uri() { return URI; }
        public String name() { return "synthetic.jpg"; }
        public OriginalBackupPreparer.Hints hints() { return new OriginalBackupPreparer.Hints(data.length, 42); }
        public OriginalBackupPreparer.Opened openOriginal() {
            InputStream in = new ByteArrayInputStream(data);
            return new OriginalBackupPreparer.Opened() {
                public long size() { return data.length; }
                public InputStream stream() { return in; }
                public void close() throws IOException { in.close(); }
            };
        }
    }
    private static final class FileSource implements MutablePhotoSource {
        final Path file;
        final IOException writeFailure;
        FileSource(Path file, boolean failWrite) {
            this(file, failWrite ? new IOException("Injected write failure") : null);
        }
        FileSource(Path file, IOException writeFailure) {
            this.file = file;
            this.writeFailure = writeFailure;
        }
        public String uri() { return URI; }
        public String name() { return "synthetic.jpg"; }
        public OriginalBackupPreparer.Hints hints() throws Exception { return new OriginalBackupPreparer.Hints(Files.size(file), 42); }
        public OriginalBackupPreparer.Opened openOriginal() throws Exception {
            long size = Files.size(file); InputStream input = Files.newInputStream(file);
            return new OriginalBackupPreparer.Opened() {
                public long size() { return size; }
                public InputStream stream() { return input; }
                public void close() throws IOException { input.close(); }
            };
        }
        public MutablePhotoSource.UpdateSession openForUpdate() {
            return new MutablePhotoSource.UpdateSession() {
                java.io.FileOutputStream output;
                public long size() throws Exception { return Files.size(file); }
                public InputStream openRead() throws Exception { return Files.newInputStream(file); }
                public java.io.OutputStream openTruncated() throws Exception {
                    output = new java.io.FileOutputStream(file.toFile(), false);
                    if (writeFailure == null) return output;
                    return new java.io.FilterOutputStream(output) {
                        @Override public void write(byte[] bytes, int offset, int length) throws IOException {
                            out.write(bytes, offset, Math.min(16, length));
                            throw writeFailure;
                        }
                    };
                }
                public void sync() throws Exception { try (java.nio.channels.FileChannel channel = java.nio.channels.FileChannel.open(file, java.nio.file.StandardOpenOption.WRITE)) { channel.force(true); } }
                public void close() throws IOException { if (output != null) output.close(); }
            };
        }
    }
    private static byte[] photo(Path root, boolean alternateDescription, boolean captureTime, boolean digitizedTime, boolean differentDigitized, boolean existingGps) throws Exception {
        Bitmap bitmap = Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888); ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        assertTrue(bitmap.compress(Bitmap.CompressFormat.JPEG, 90, bytes)); bitmap.recycle();
        Path file = root.resolve("synthetic.jpg"); Files.write(file, bytes.toByteArray());
        ExifInterface exif = new ExifInterface(file.toString()); exif.setAttribute(ExifInterface.TAG_XMP, XMP);
        if (alternateDescription) exif.setAttribute(ExifInterface.TAG_IMAGE_DESCRIPTION, "existing caption");
        if (captureTime) {
            exif.setAttribute(ExifInterface.TAG_DATETIME_ORIGINAL, "2026:02:24 00:00:05");
            exif.setAttribute(ExifInterface.TAG_SUBSEC_TIME_ORIGINAL, "123");
        }
        if (digitizedTime) exif.setAttribute(ExifInterface.TAG_DATETIME_DIGITIZED, differentDigitized ? "2026:02:24 00:00:06" : "2026:02:24 00:00:05");
        if (existingGps) {
            if (captureTime) exif.setAttribute(ExifInterface.TAG_OFFSET_TIME_ORIGINAL, "+08:00");
            exif.setLatLong(1.25, 103.75);
            exif.setAttribute(ExifInterface.TAG_GPS_IMG_DIRECTION, "90/1");
            exif.setAttribute(ExifInterface.TAG_GPS_IMG_DIRECTION_REF, "T");
        }
        exif.saveAttributes();
        return Files.readAllBytes(file);
    }
    private static final class Fixture {
        final Path root, stages, checkpointDir; final byte[] original; final BackupPlanStore.Plan plan;
        final DescriptionStagePreparation stagesWorkflow;
        final BackupCheckpointStore checkpoints;
        final BackupPlanStore plans;
        Fixture() throws Exception { this(false); }
        Fixture(boolean alternateDescription) throws Exception { this(alternateDescription, false, false); }
        Fixture(boolean alternateDescription, boolean captureTime, boolean digitizedTime) throws Exception { this(alternateDescription, captureTime, digitizedTime, false); }
        Fixture(boolean alternateDescription, boolean captureTime, boolean digitizedTime, boolean differentDigitized) throws Exception { this(alternateDescription, captureTime, digitizedTime, differentDigitized, false); }
        Fixture(boolean alternateDescription, boolean captureTime, boolean digitizedTime, boolean differentDigitized, boolean existingGps) throws Exception { this(alternateDescription, captureTime, digitizedTime, differentDigitized, existingGps, null); }
        Fixture(byte[] input) throws Exception { this(false, false, false, false, false, input); }
        Fixture(boolean alternateDescription, boolean captureTime, boolean digitizedTime, boolean differentDigitized, boolean existingGps, byte[] input) throws Exception {
            root = Files.createTempDirectory(InstrumentationRegistry.getInstrumentation().getTargetContext().getCacheDir().toPath(), "pme-description-stage-");
            original = input == null ? photo(root, alternateDescription, captureTime, digitizedTime, differentDigitized, existingGps) : input.clone();
            if (input != null) Files.write(root.resolve("synthetic.jpg"), original);
            stages = root.resolve("stages"); checkpointDir = root.resolve("checkpoints");
            plan = new BackupPlanStore.Plan(ID, URI, "synthetic.jpg", original.length, 42, OriginalStreamDigest.read(new ByteArrayInputStream(original), original.length));
            plans = new BackupPlanStore(root.resolve("plans")); VerifiedBackupStore backups = new VerifiedBackupStore(root.resolve("backups"));
            BackupPreparation prep = new BackupPreparation(plans, backups); checkpoints = new BackupCheckpointStore(checkpointDir, prep);
            new BackupWorkflow(new OriginalBackupPreparer(prep), checkpoints).prepare(plan, new Source(original));
            stagesWorkflow = new DescriptionStagePreparation(stages, backups, checkpoints);
        }
        void clean() throws Exception {
            try (java.util.stream.Stream<Path> paths = Files.walk(root)) {
                for (Path p : (Iterable<Path>) paths.sorted(Comparator.reverseOrder())::iterator) Files.delete(p);
            }
        }
    }
    @Test public void preparesAndVerifiesAnIndependentPrivateDraft() throws Exception {
        Fixture f = new Fixture();
        try {
            StagedDescriptionVerifier.Result result = f.stagesWorkflow.prepare(f.plan, "珊瑚 🐢");
            assertEquals(result.reason, StagedDescriptionVerifier.Status.MATCHES_DRAFT, result.status);
            assertTrue(result.warnings.isEmpty());
            assertArrayEquals(f.original, Files.readAllBytes(f.stages.resolve(ID + ".reference.jpg")));
            assertArrayEquals(f.original, Files.readAllBytes(f.root.resolve("synthetic.jpg")));
            byte[] staged = Files.readAllBytes(f.stages.resolve(ID + ".description.jpg"));
            assertThrows(IOException.class, () -> f.stagesWorkflow.prepare(f.plan, "another"));
            assertArrayEquals(staged, Files.readAllBytes(f.stages.resolve(ID + ".description.jpg")));
        } finally { f.clean(); }
    }
    @Test public void stagesJpegWithNullTerminatedXmpPacketWithoutChangingOriginal() throws Exception {
        Path root = Files.createTempDirectory(InstrumentationRegistry.getInstrumentation().getTargetContext().getCacheDir().toPath(), "pme-xmp-terminator-");
        try {
            Bitmap bitmap = Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888);
            ByteArrayOutputStream encoded = new ByteArrayOutputStream();
            assertTrue(bitmap.compress(Bitmap.CompressFormat.JPEG, 90, encoded)); bitmap.recycle();
            byte[] jpeg = encoded.toByteArray();
            byte[] header = "http://ns.adobe.com/xap/1.0/\0".getBytes(java.nio.charset.StandardCharsets.US_ASCII);
            byte[] packet = XMP.getBytes(java.nio.charset.StandardCharsets.UTF_8);
            int length = 2 + header.length + packet.length + 1;
            ByteArrayOutputStream output = new ByteArrayOutputStream();
            output.write(jpeg, 0, 2); output.write(0xff); output.write(0xe1);
            output.write(length >>> 8); output.write(length & 0xff);
            output.write(header); output.write(packet); output.write(0);
            output.write(jpeg, 2, jpeg.length - 2);
            byte[] source = output.toByteArray();
            Fixture fixture = new Fixture(source);
            try {
                byte[] raw = new ExifInterface(fixture.root.resolve("synthetic.jpg").toString()).getAttributeBytes(ExifInterface.TAG_XMP);
                assertNotNull(raw); assertEquals(0, raw[raw.length - 1]);
                StagedDescriptionVerifier.Result result = fixture.stagesWorkflow.prepare(fixture.plan, "Coral 🐢");
                assertEquals(result.reason, StagedDescriptionVerifier.Status.MATCHES_DRAFT, result.status);
                assertArrayEquals(source, Files.readAllBytes(fixture.root.resolve("synthetic.jpg")));
                assertArrayEquals(source, Files.readAllBytes(fixture.stages.resolve(ID + ".reference.jpg")));
            } finally { fixture.clean(); }
        } finally { Files.delete(root); }
    }
    @Test public void emptyXmpSegmentsStopBeforeTheSyntheticSourceOrDraftAreChanged() throws Exception {
        Bitmap bitmap = Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888);
        ByteArrayOutputStream encoded = new ByteArrayOutputStream();
        assertTrue(bitmap.compress(Bitmap.CompressFormat.JPEG, 90, encoded)); bitmap.recycle();
        byte[] jpeg = encoded.toByteArray();
        byte[] header = "http://ns.adobe.com/xap/1.0/\0".getBytes(java.nio.charset.StandardCharsets.US_ASCII);
        byte[][] variants = {new byte[0], {0}, {(byte) 0xef, (byte) 0xbb, (byte) 0xbf},
            {(byte) 0xef, (byte) 0xbb, (byte) 0xbf, 0}};
        for (byte[] variant : variants) {
            int length = 2 + header.length + variant.length;
            ByteArrayOutputStream output = new ByteArrayOutputStream();
            output.write(jpeg, 0, 2); output.write(0xff); output.write(0xe1);
            output.write(length >>> 8); output.write(length & 0xff);
            output.write(header); output.write(variant); output.write(jpeg, 2, jpeg.length - 2);
            byte[] source = output.toByteArray(); Fixture fixture = new Fixture(source);
            try {
                assertThrows(IOException.class, () -> fixture.stagesWorkflow.prepare(fixture.plan, "Synthetic caption"));
                assertArrayEquals(source, Files.readAllBytes(fixture.root.resolve("synthetic.jpg")));
                assertArrayEquals(source, Files.readAllBytes(fixture.stages.resolve(ID + ".reference.jpg")));
                assertArrayEquals(source, Files.readAllBytes(fixture.stages.resolve(ID + ".description.jpg")));
            } finally { fixture.clean(); }
        }
    }
    @Test public void preservesExistingIfd0DimensionsWhenAndroidXUsesTheJpegFrame() throws Exception {
        Fixture template = new Fixture();
        try {
            byte[] source = template.original.clone();
            ExifIfd0Dimensions.Result dimensions = ExifIfd0Dimensions.read(new ByteArrayInputStream(source));
            ByteBuffer tiff = ByteBuffer.wrap(source).order(dimensions.littleEndian ? ByteOrder.LITTLE_ENDIAN : ByteOrder.BIG_ENDIAN);
            int widthOffset = Math.toIntExact(dimensions.widthOffset), heightOffset = Math.toIntExact(dimensions.heightOffset);
            tiff.putShort(widthOffset - 6, (short) 3).putShort(widthOffset, (short) 101).putShort(widthOffset + 2, (short) 0);
            tiff.putShort(heightOffset - 6, (short) 4).putInt(heightOffset, 102);
            JpegFrameDimensions.Result frame = JpegFrameDimensions.inspect(new ByteArrayInputStream(source));
            assertEquals(8, frame.width);
            assertEquals(8, frame.height);
            Fixture f = new Fixture(source);
            try {
                StagedDescriptionVerifier.Result result = f.stagesWorkflow.prepare(f.plan, "珊瑚");
                assertEquals(result.reason, StagedDescriptionVerifier.Status.MATCHES_DRAFT, result.status);
                assertTrue(result.warnings.isEmpty());
                assertArrayEquals(source, Files.readAllBytes(f.root.resolve("synthetic.jpg")));
                assertArrayEquals(source, Files.readAllBytes(f.stages.resolve(ID + ".reference.jpg")));
                try (InputStream draft = Files.newInputStream(f.stages.resolve(ID + ".description.jpg"))) {
                    ExifIfd0Dimensions.Result staged = ExifIfd0Dimensions.read(draft);
                    assertEquals(Integer.valueOf(101), staged.width);
                    assertEquals(Integer.valueOf(102), staged.height);
                    assertEquals(3, staged.widthFormat);
                    assertEquals(4, staged.heightFormat);
                }
                assertFalse(Files.exists(f.stages.resolve(ID + ".preserve.partial")));
            } finally { f.clean(); }
        } finally { template.clean(); }
    }
    @Test public void absentOrientationAndLightSourceStayAbsent() throws Exception {
        Fixture template = new Fixture(false, true, false);
        try {
            Path input = template.root.resolve("synthetic.jpg");
            ExifInterface exif = new ExifInterface(input.toString());
            exif.setAttribute(ExifInterface.TAG_ORIENTATION, null);
            exif.setAttribute(ExifInterface.TAG_LIGHT_SOURCE, null);
            exif.saveAttributes();
            Fixture f = new Fixture(Files.readAllBytes(input));
            try {
                try (InputStream in = Files.newInputStream(f.root.resolve("synthetic.jpg"))) {
                    ExifTagInventory.Inventory tags = ExifTagInventory.inspect(in);
                    assertFalse(tags.tags.containsKey("IFD0:0112"));
                    assertFalse(tags.tags.containsKey("EXIF:9208"));
                }
                CaptureTimePlan time = CaptureTimePlan.create("2026:02:24 00:00:05", "123", 10, "Asia/Singapore", true, null);
                StagedDescriptionVerifier.Result result = f.stagesWorkflow.prepare(f.plan, "珊瑚", time, null, "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb");
                assertEquals(result.reason, StagedDescriptionVerifier.Status.MATCHES_DRAFT, result.status);
                try (InputStream in = Files.newInputStream(f.stages.resolve(ID + ".description.jpg"))) {
                    ExifTagInventory.Inventory tags = ExifTagInventory.inspect(in);
                    assertFalse(tags.tags.containsKey("IFD0:0112"));
                    assertFalse(tags.tags.containsKey("EXIF:9208"));
                }
            } finally { f.clean(); }
        } finally { template.clean(); }
    }
    @Test public void handlesNoOpAndRefusesAnUnverifiedBackup() throws Exception {
        Fixture f = new Fixture();
        try {
            assertEquals(StagedDescriptionVerifier.Status.NO_CHANGE, f.stagesWorkflow.prepare(f.plan, "old").status);
            assertArrayEquals(f.original, Files.readAllBytes(f.stages.resolve(ID + ".description.jpg")));
        } finally { f.clean(); }
        Fixture g = new Fixture();
        try {
            Files.delete(g.checkpointDir.resolve(ID + ".ready"));
            assertThrows(IOException.class, () -> g.stagesWorkflow.prepare(g.plan, "new"));
            assertFalse(Files.exists(g.stages.resolve(ID + ".reference.jpg")));
            assertArrayEquals(g.original, Files.readAllBytes(g.root.resolve("synthetic.jpg")));
        } finally { g.clean(); }
    }
    @Test public void rejectsAlternateCaptionBeforeChangingTheDraft() throws Exception {
        Fixture f = new Fixture(true);
        try {
            assertThrows(IOException.class, () -> f.stagesWorkflow.prepare(f.plan, "new caption"));
            assertArrayEquals(f.original, Files.readAllBytes(f.stages.resolve(ID + ".reference.jpg")));
            assertArrayEquals(f.original, Files.readAllBytes(f.stages.resolve(ID + ".description.jpg")));
            assertArrayEquals(f.original, Files.readAllBytes(f.root.resolve("synthetic.jpg")));
        } finally { f.clean(); }
    }
    @Test public void stagesAndVerifiesTimeAndDescriptionTogether() throws Exception {
        Fixture f = new Fixture(false, true, false);
        try {
            CaptureTimePlan time = CaptureTimePlan.create("2026:02:24 00:00:05", "123", 10, "Asia/Singapore", true, null);
            StagedDescriptionVerifier.Result result = f.stagesWorkflow.prepare(f.plan, "珊瑚 🐢", time);
            Path draft = f.stages.resolve(ID + ".description.jpg");
            ExifInterface exif = new ExifInterface(draft.toString());
            ExifInterface reference = new ExifInterface(f.stages.resolve(ID + ".reference.jpg").toString());
            ExifTagInventory.Inventory oldTags = ExifTagInventory.inspect(new ByteArrayInputStream(f.original));
            ExifTagInventory.Inventory newTags = ExifTagInventory.inspect(new ByteArrayInputStream(Files.readAllBytes(draft)));
            assertEquals(result.reason + " modification tag present " + oldTags.tags.containsKey("IFD0:0132") + " -> " + newTags.tags.containsKey("IFD0:0132"), StagedDescriptionVerifier.Status.MATCHES_DRAFT, result.status);
            assertEquals("2026:02:23 23:59:55", exif.getAttribute(ExifInterface.TAG_DATETIME_ORIGINAL));
            assertEquals("+08:00", exif.getAttribute(ExifInterface.TAG_OFFSET_TIME_ORIGINAL));
            assertEquals("123", exif.getAttribute(ExifInterface.TAG_SUBSEC_TIME_ORIGINAL));
            assertArrayEquals(f.original, Files.readAllBytes(f.root.resolve("synthetic.jpg")));
            exif.setAttribute(ExifInterface.TAG_OFFSET_TIME_ORIGINAL, "+09:00");
            exif.saveAttributes();
            assertEquals(StagedDescriptionVerifier.Status.REQUIRES_REVIEW, StagedDescriptionVerifier.verify(f.stages, f.stages.resolve(ID + ".reference.jpg"), draft, "珊瑚 🐢", time).status);
        } finally { f.clean(); }
    }
    @Test public void stagesRelativeDiveDateAndResidualClockCorrection() throws Exception {
        Fixture template = new Fixture(false, true, false);
        try {
            Path file = template.root.resolve("synthetic.jpg");
            ExifInterface original = new ExifInterface(file.toString());
            original.setAttribute(ExifInterface.TAG_DATETIME_ORIGINAL, "2024:01:01 09:10:00");
            original.setAttribute(ExifInterface.TAG_SUBSEC_TIME_ORIGINAL, "123");
            original.saveAttributes();
            byte[] source = Files.readAllBytes(file);
            Fixture fixture = new Fixture(source);
            try {
                long error = -784L * 86_400L + 37L;
                CaptureTimePlan time = CaptureTimePlan.create("2024:01:01 09:10:00", "123", error, "Asia/Singapore", true, 480);
                StagedDescriptionVerifier.Result result = fixture.stagesWorkflow.prepare(fixture.plan, "Synthetic dive", time);
                assertEquals(result.reason, StagedDescriptionVerifier.Status.MATCHES_DRAFT, result.status);
                ExifInterface edited = new ExifInterface(fixture.stages.resolve(ID + ".description.jpg").toString());
                assertEquals("2026:02:23 09:09:23", edited.getAttribute(ExifInterface.TAG_DATETIME_ORIGINAL));
                assertEquals("123", edited.getAttribute(ExifInterface.TAG_SUBSEC_TIME_ORIGINAL));
                assertEquals("+08:00", edited.getAttribute(ExifInterface.TAG_OFFSET_TIME_ORIGINAL));
                assertArrayEquals(source, Files.readAllBytes(fixture.root.resolve("synthetic.jpg")));
                assertArrayEquals(source, Files.readAllBytes(fixture.stages.resolve(ID + ".reference.jpg")));
            } finally { fixture.clean(); }
        } finally { template.clean(); }
    }
    @Test public void blocksChangedBaselineAndConflictingDigitizedTime() throws Exception {
        Fixture f = new Fixture(false, true, false);
        try {
            CaptureTimePlan wrong = CaptureTimePlan.create("2026:02:24 00:00:06", "123", 10, "Asia/Singapore", true, null);
            assertThrows(IOException.class, () -> f.stagesWorkflow.prepare(f.plan, "new", wrong));
            assertArrayEquals(f.original, Files.readAllBytes(f.stages.resolve(ID + ".description.jpg")));
        } finally { f.clean(); }
        Fixture g = new Fixture(false, true, true, true);
        try {
            CaptureTimePlan time = CaptureTimePlan.create("2026:02:24 00:00:05", "123", 10, "Asia/Singapore", true, null);
            assertThrows(IOException.class, () -> g.stagesWorkflow.prepare(g.plan, "new", time));
            assertArrayEquals(g.original, Files.readAllBytes(g.stages.resolve(ID + ".description.jpg")));
        } finally { g.clean(); }
    }
    @Test public void updatesMatchingDigitizedTimeAlongsideCaptureTime() throws Exception {
        Fixture f = new Fixture(false, true, true);
        try {
            CaptureTimePlan time = CaptureTimePlan.create("2026:02:24 00:00:05", "123", 10, "Asia/Singapore", true, null);
            StagedDescriptionVerifier.Result result = f.stagesWorkflow.prepare(f.plan, "珊瑚", time);
            assertEquals(result.reason, StagedDescriptionVerifier.Status.MATCHES_DRAFT, result.status);
            Path draft = f.stages.resolve(ID + ".description.jpg");
            ExifInterface exif = new ExifInterface(draft.toString());
            assertEquals(time.corrected, exif.getAttribute(ExifInterface.TAG_DATETIME_ORIGINAL));
            assertEquals(time.corrected, exif.getAttribute(ExifInterface.TAG_DATETIME_DIGITIZED));
            assertEquals(time.offset, exif.getAttribute(ExifInterface.TAG_OFFSET_TIME_DIGITIZED));
            assertArrayEquals(f.original, Files.readAllBytes(f.root.resolve("synthetic.jpg")));
            exif.setAttribute(ExifInterface.TAG_DATETIME_DIGITIZED, "2026:02:23 23:59:56");
            exif.saveAttributes();
            assertEquals(StagedDescriptionVerifier.Status.REQUIRES_REVIEW, StagedDescriptionVerifier.verify(f.stages, f.stages.resolve(ID + ".reference.jpg"), draft, "珊瑚", time).status);
        } finally { f.clean(); }
    }
    @Test public void stagesAndChecksGpsWithTimeAndDescription() throws Exception {
        Fixture f = new Fixture(false, true, true);
        try {
            CaptureTimePlan time = CaptureTimePlan.create("2026:02:24 00:00:05", "123", 10, "Asia/Singapore", true, null);
            GpsDraft gps = new GpsDraft(-12.345678, -45.123456);
            StagedDescriptionVerifier.Result result = f.stagesWorkflow.prepare(f.plan, "珊瑚", time, gps);
            assertEquals(result.reason, StagedDescriptionVerifier.Status.MATCHES_DRAFT, result.status);
            Path draft = f.stages.resolve(ID + ".description.jpg");
            ExifInterface exif = new ExifInterface(draft.toString());
            assertTrue(gps.matches(exif));
            assertArrayEquals(f.original, Files.readAllBytes(f.root.resolve("synthetic.jpg")));
            exif.setLatLong(-12.345678, -45.5);
            exif.saveAttributes();
            assertEquals(StagedDescriptionVerifier.Status.REQUIRES_REVIEW, StagedDescriptionVerifier.verify(f.stages, f.stages.resolve(ID + ".reference.jpg"), draft, "珊瑚", time, gps).status);
        } finally { f.clean(); }
    }
    @Test public void stagesValidZeroCoordinates() throws Exception {
        Fixture f = new Fixture(false, true, false);
        try {
            GpsDraft gps = new GpsDraft(0, 0);
            StagedDescriptionVerifier.Result result = f.stagesWorkflow.prepare(f.plan, "old", null, gps);
            assertEquals(result.reason, StagedDescriptionVerifier.Status.MATCHES_DRAFT, result.status);
            assertTrue(gps.matches(new ExifInterface(f.stages.resolve(ID + ".description.jpg").toString())));
        } finally { f.clean(); }
    }
    @Test public void replacesExistingCoordinatesAndPreservesCameraDirection() throws Exception {
        Fixture f = new Fixture(false, true, false, false, true);
        try {
            GpsDraft gps = new GpsDraft(22.3, 114.2);
            StagedDescriptionVerifier.Result result = f.stagesWorkflow.prepare(f.plan, "old", null, gps);
            assertEquals(result.reason, StagedDescriptionVerifier.Status.MATCHES_DRAFT, result.status);
            ExifInterface exif = new ExifInterface(f.stages.resolve(ID + ".description.jpg").toString());
            assertTrue(gps.matches(exif));
            assertEquals("90/1", exif.getAttribute(ExifInterface.TAG_GPS_IMG_DIRECTION));
            assertEquals("T", exif.getAttribute(ExifInterface.TAG_GPS_IMG_DIRECTION_REF));
        } finally { f.clean(); }
    }
    @Test public void exportsSyntheticCopiesForIndependentAudit() throws Exception {
        String id = InstrumentationRegistry.getArguments().getString("pmeAuditId");
        org.junit.Assume.assumeTrue(id != null && id.matches("[a-f0-9]{32}"));
        Fixture f = new Fixture(false, true, true, false, true);
        try {
            CaptureTimePlan time = CaptureTimePlan.create("2026:02:24 00:00:05", "123", 10, "Asia/Singapore", true, null);
            GpsDraft gps = new GpsDraft(-12.345678, -45.123456);
            StagedDescriptionVerifier.Result result = f.stagesWorkflow.prepare(f.plan, "珊瑚", time, gps, "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb");
            assertEquals(result.reason, StagedDescriptionVerifier.Status.MATCHES_DRAFT, result.status);
            Path cache = InstrumentationRegistry.getInstrumentation().getTargetContext().getCacheDir().toPath();
            Files.copy(f.root.resolve("synthetic.jpg"), cache.resolve("pme-audit-before-" + id + ".jpg"));
            Files.copy(f.stages.resolve(ID + ".description.jpg"), cache.resolve("pme-audit-after-" + id + ".jpg"));
        } finally { f.clean(); }
    }
    /** Offline-prepared repository asset only. No provider, source write or device selection. */
    @Test public void exportsRichSyntheticPreservationCopiesForIndependentAudit() throws Exception {
        String id = InstrumentationRegistry.getArguments().getString("pmePreservationAuditId");
        org.junit.Assume.assumeTrue(id != null && id.matches("[a-f0-9]{32}"));
        byte[] input;
        try (InputStream asset = InstrumentationRegistry.getInstrumentation().getContext().getAssets().open("synthetic-preservation.jpg")) {
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            byte[] buffer = new byte[4096]; int count;
            while ((count = asset.read(buffer)) != -1) {
                if (bytes.size() + count > 65536) throw new IOException("Synthetic asset too large");
                bytes.write(buffer, 0, count);
            }
            input = bytes.toByteArray();
        }
        Path cache = InstrumentationRegistry.getInstrumentation().getTargetContext().getCacheDir().toPath();
        for (String mode : new String[] { "keep", "replace" }) {
            Fixture f = new Fixture(input);
            try {
                CaptureTimePlan time = CaptureTimePlan.create("2026:02:24 00:00:05", "123", 10, "Asia/Singapore", true, null);
                GpsDraft gps = "replace".equals(mode) ? new GpsDraft(-12.345678, -45.123456) : null;
                StagedDescriptionVerifier.Result result = f.stagesWorkflow.prepare(f.plan, "珊瑚 🐢", time, gps, "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb");
                assertEquals(result.reason, StagedDescriptionVerifier.Status.MATCHES_DRAFT, result.status);
                assertTrue(result.warnings.isEmpty());
                assertArrayEquals(input, Files.readAllBytes(f.root.resolve("synthetic.jpg")));
                assertArrayEquals(input, Files.readAllBytes(f.stages.resolve(ID + ".reference.jpg")));
                // CREATE_NEW semantics: never overwrite evidence from an earlier run.
                Files.copy(f.root.resolve("synthetic.jpg"), cache.resolve("pme-preservation-" + mode + "-before-" + id + ".jpg"));
                Files.copy(f.stages.resolve(ID + ".description.jpg"), cache.resolve("pme-preservation-" + mode + "-after-" + id + ".jpg"));
            } finally { f.clean(); }
        }
        // A competing EXIF caption must still block before editing, while extra EXIF GPS fields are preserved.
        Fixture conflictingCaption = new Fixture(input);
        try {
            Path file = conflictingCaption.root.resolve("synthetic.jpg");
            ExifInterface editor = new ExifInterface(file.toString());
            editor.setAttribute(ExifInterface.TAG_IMAGE_DESCRIPTION, "existing caption");
            editor.saveAttributes();
            assertRejectedUnchanged(Files.readAllBytes(file));
        } finally { conflictingCaption.clean(); }
        // Corrupt only the TIFF root pointer; no invalid bytes are handed to a writer.
        byte[] invalid = input.clone();
        assertEquals('I', invalid[12]); assertEquals('I', invalid[13]);
        ByteBuffer.wrap(invalid).order(ByteOrder.LITTLE_ENDIAN).putInt(16, Integer.MAX_VALUE);
        assertRejectedUnchanged(invalid);
    }
    private static void assertRejectedUnchanged(byte[] input) throws Exception {
        Fixture f = new Fixture(input);
        try {
            CaptureTimePlan time = CaptureTimePlan.create("2026:02:24 00:00:05", "123", 10, "Asia/Singapore", true, null);
            assertThrows(IOException.class, () -> f.stagesWorkflow.prepare(f.plan, "珊瑚 🐢", time,
                new GpsDraft(-12.345678, -45.123456), "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb"));
            assertArrayEquals(input, Files.readAllBytes(f.root.resolve("synthetic.jpg")));
            assertArrayEquals(input, Files.readAllBytes(f.stages.resolve(ID + ".reference.jpg")));
            assertArrayEquals(input, Files.readAllBytes(f.stages.resolve(ID + ".description.jpg")));
        } finally { f.clean(); }
    }
    @Test public void recordsAndVerifiesFirstEditProvenanceOnTheCombinedDraft() throws Exception {
        Fixture f = new Fixture(false, true, true, false, true);
        try {
            String jobId = "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb";
            CaptureTimePlan time = CaptureTimePlan.create("2026:02:24 00:00:05", "123", 10, "Asia/Singapore", true, null);
            GpsDraft gps = new GpsDraft(-12.345678, -45.123456);
            StagedDescriptionVerifier.Result result = f.stagesWorkflow.prepare(f.plan, "珊瑚", time, gps, jobId);
            assertEquals(result.reason, StagedDescriptionVerifier.Status.MATCHES_DRAFT, result.status);
            Path draft = f.stages.resolve(ID + ".description.jpg");
            ExifInterface edited = new ExifInterface(draft.toString());
            String packet = XmpDescriptionReader.decode(edited.getAttributeBytes(ExifInterface.TAG_XMP));
            ProvenanceReader.Result stored = ProvenanceReader.inspect(packet);
            assertEquals("detected", stored.state);
            assertEquals(time.original, stored.baseline);
            assertEquals("123", stored.subseconds);
            assertEquals("+08:00", stored.originalOffset);
            assertEquals("synthetic.jpg", stored.originalFileName);
            assertEquals(jobId, stored.initialJobId);
            assertEquals(jobId, stored.lastAppliedJobId);
            assertArrayEquals(f.original, Files.readAllBytes(f.root.resolve("synthetic.jpg")));
            ExifInterface reference = new ExifInterface(f.stages.resolve(ID + ".reference.jpg").toString());
            ExifTagInventory.Inventory tags = ExifTagInventory.inspect(new ByteArrayInputStream(f.original));
            FirstEditProvenance expected = new FirstEditProvenance(f.plan, time, jobId, reference, tags);
            edited.setAttribute(ExifInterface.TAG_XMP, packet.replace(jobId, "cccccccccccccccccccccccccccccccc"));
            edited.saveAttributes();
            assertEquals(StagedDescriptionVerifier.Status.REQUIRES_REVIEW, StagedDescriptionVerifier.verify(f.stages, f.stages.resolve(ID + ".reference.jpg"), draft, "珊瑚", time, gps, expected).status);
        } finally { f.clean(); }
    }
    @Test public void anUnchangedFirstEditLeavesTheCopyByteIdentical() throws Exception {
        Fixture f = new Fixture(false, true, false, false, true);
        try {
            CaptureTimePlan time = CaptureTimePlan.create("2026:02:24 00:00:05", "123", 0, "Asia/Singapore", true, null);
            StagedDescriptionVerifier.Result result = f.stagesWorkflow.prepare(f.plan, "old", time, new GpsDraft(1.25, 103.75), "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb");
            assertEquals(result.reason, StagedDescriptionVerifier.Status.NO_CHANGE, result.status);
            assertArrayEquals(f.original, Files.readAllBytes(f.stages.resolve(ID + ".description.jpg")));
        } finally { f.clean(); }
    }
    @Test public void repeatsWithoutChangesAndRedoesFromTheOriginalBaseline() throws Exception {
        Fixture first = new Fixture(false, true, true, false, true);
        byte[] firstEdited;
        String firstJob = "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb", nextJob = "cccccccccccccccccccccccccccccccc";
        try {
            CaptureTimePlan time = CaptureTimePlan.create("2026:02:24 00:00:05", "123", 10, "Asia/Singapore", true, null);
            assertEquals(StagedDescriptionVerifier.Status.MATCHES_DRAFT, first.stagesWorkflow.prepare(first.plan, "珊瑚", time, null, firstJob).status);
            firstEdited = Files.readAllBytes(first.stages.resolve(ID + ".description.jpg"));
        } finally { first.clean(); }
        Fixture repeat = new Fixture(firstEdited);
        try {
            CaptureTimePlan same = CaptureTimePlan.create("2026:02:24 00:00:05", "123", 10, "Asia/Singapore", true, null);
            StagedDescriptionVerifier.Result result = repeat.stagesWorkflow.prepare(repeat.plan, "珊瑚", same, null, nextJob);
            assertEquals(result.reason, StagedDescriptionVerifier.Status.NO_CHANGE, result.status);
            assertArrayEquals(firstEdited, Files.readAllBytes(repeat.stages.resolve(ID + ".description.jpg")));
        } finally { repeat.clean(); }
        Fixture redo = new Fixture(firstEdited);
        try {
            CaptureTimePlan different = CaptureTimePlan.create("2026:02:24 00:00:05", "123", 20, "Asia/Singapore", true, null);
            StagedDescriptionVerifier.Result result = redo.stagesWorkflow.prepare(redo.plan, "珊瑚", different, null, nextJob);
            assertEquals(result.reason, StagedDescriptionVerifier.Status.MATCHES_DRAFT, result.status);
            ExifInterface exif = new ExifInterface(redo.stages.resolve(ID + ".description.jpg").toString());
            assertEquals("2026:02:23 23:59:45", exif.getAttribute(ExifInterface.TAG_DATETIME_ORIGINAL));
            assertEquals("2026:02:23 23:59:45", exif.getAttribute(ExifInterface.TAG_DATETIME_DIGITIZED));
            ProvenanceReader.Result stored = ProvenanceReader.inspect(XmpDescriptionReader.decode(exif.getAttributeBytes(ExifInterface.TAG_XMP)));
            assertEquals("2026:02:24 00:00:05", stored.baseline);
            assertEquals(firstJob, stored.initialJobId);
            assertEquals(nextJob, stored.lastAppliedJobId);
            assertArrayEquals(firstEdited, Files.readAllBytes(redo.root.resolve("synthetic.jpg")));
        } finally { redo.clean(); }
    }
    @Test public void rejectsDamagedPriorEditBeforeChangingTheCopy() throws Exception {
        Fixture first = new Fixture(false, true, false, false, true);
        byte[] firstEdited;
        try {
            CaptureTimePlan time = CaptureTimePlan.create("2026:02:24 00:00:05", "123", 10, "Asia/Singapore", true, null);
            assertEquals(StagedDescriptionVerifier.Status.MATCHES_DRAFT, first.stagesWorkflow.prepare(first.plan, "珊瑚", time, null, "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb").status);
            firstEdited = Files.readAllBytes(first.stages.resolve(ID + ".description.jpg"));
        } finally { first.clean(); }
        Fixture altered = new Fixture(firstEdited);
        byte[] changed;
        try {
            Path file = altered.root.resolve("synthetic.jpg");
            ExifInterface exif = new ExifInterface(file.toString());
            exif.setAttribute(ExifInterface.TAG_DATETIME_ORIGINAL, "2026:02:23 23:59:54");
            exif.saveAttributes();
            changed = Files.readAllBytes(file);
        } finally { altered.clean(); }
        Fixture invalid = new Fixture(changed);
        try {
            CaptureTimePlan time = CaptureTimePlan.create("2026:02:24 00:00:05", "123", 20, "Asia/Singapore", true, null);
            assertThrows(IOException.class, () -> invalid.stagesWorkflow.prepare(invalid.plan, "珊瑚", time, null, "cccccccccccccccccccccccccccccccc"));
            assertArrayEquals(changed, Files.readAllBytes(invalid.stages.resolve(ID + ".description.jpg")));
            assertArrayEquals(changed, Files.readAllBytes(invalid.root.resolve("synthetic.jpg")));
        } finally { invalid.clean(); }
        Fixture missing = new Fixture(firstEdited);
        byte[] incomplete;
        try {
            Path file = missing.root.resolve("synthetic.jpg");
            ExifInterface exif = new ExifInterface(file.toString());
            String packet = XmpDescriptionReader.decode(exif.getAttributeBytes(ExifInterface.TAG_XMP));
            exif.setAttribute(ExifInterface.TAG_XMP, packet.replace("lastAppliedCaptureTime", "unknownCaptureTime"));
            exif.saveAttributes();
            incomplete = Files.readAllBytes(file);
        } finally { missing.clean(); }
        Fixture invalidProvenance = new Fixture(incomplete);
        try {
            CaptureTimePlan time = CaptureTimePlan.create("2026:02:24 00:00:05", "123", 20, "Asia/Singapore", true, null);
            assertThrows(IOException.class, () -> invalidProvenance.stagesWorkflow.prepare(invalidProvenance.plan, "珊瑚", time, null, "cccccccccccccccccccccccccccccccc"));
            assertArrayEquals(incomplete, Files.readAllBytes(invalidProvenance.stages.resolve(ID + ".description.jpg")));
        } finally { invalidProvenance.clean(); }
    }
    @Test public void checksExplicitSampleCopyWithCombinedDraft() throws Exception {
        String id = InstrumentationRegistry.getArguments().getString("pmeCombinedSampleId");
        org.junit.Assume.assumeTrue(id != null && id.matches("[a-f0-9]{32}"));
        Path cache = InstrumentationRegistry.getInstrumentation().getTargetContext().getCacheDir().toPath();
        Path input = cache.resolve("pme-combined-input-" + id + ".jpg");
        Path output = cache.resolve("pme-combined-output-" + id + ".jpg");
        Path status = cache.resolve("pme-combined-status-" + id + ".txt");
        byte[] data = Files.readAllBytes(input);
        assertTrue(data.length <= 20_000_000);
        Fixture f = new Fixture(data);
        try {
            ExifInterface exif = new ExifInterface(input.toString());
            String original = exif.getAttribute(ExifInterface.TAG_DATETIME_ORIGINAL);
            String subseconds = exif.getAttribute(ExifInterface.TAG_SUBSEC_TIME_ORIGINAL);
            String xmp = XmpDescriptionReader.decode(exif.getAttributeBytes(ExifInterface.TAG_XMP));
            ProvenanceReader.Result prior = ProvenanceReader.inspect(xmp);
            if ("detected".equals(prior.state)) { original = prior.baseline; subseconds = prior.subseconds; }
            String error = InstrumentationRegistry.getArguments().getString("pmeCombinedCameraError", "10");
            String job = InstrumentationRegistry.getArguments().getString("pmeCombinedJobId", "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb");
            CaptureTimePlan time;
            try { time = CaptureTimePlan.create(original, subseconds, Long.parseLong(error), "Asia/Singapore", true, null); }
            catch (Exception unsupported) {
                Files.write(status, ("unsupported capture time: " + unsupported.getClass().getSimpleName()).getBytes(java.nio.charset.StandardCharsets.UTF_8));
                return;
            }
            try {
                StagedDescriptionVerifier.Result result = f.stagesWorkflow.prepare(f.plan, "珊瑚 test", time, new GpsDraft(-12.345678, -45.123456), job);
                if (result.status != StagedDescriptionVerifier.Status.MATCHES_DRAFT && result.status != StagedDescriptionVerifier.Status.MATCHES_DRAFT_WITH_WARNINGS && result.status != StagedDescriptionVerifier.Status.NO_CHANGE) {
                    Files.write(status, ("requires review: " + result.reason).getBytes(java.nio.charset.StandardCharsets.UTF_8));
                    return;
                }
                Files.copy(f.stages.resolve(ID + ".description.jpg"), output);
                Files.write(status, (result.status == StagedDescriptionVerifier.Status.NO_CHANGE ? "unchanged" : "passed" + (result.warnings.isEmpty() ? "" : " with warnings")).getBytes(java.nio.charset.StandardCharsets.UTF_8));
                assertArrayEquals(data, Files.readAllBytes(input));
            } catch (IOException unsupported) {
                Files.write(status, ("requires review: " + unsupported.getMessage()).getBytes(java.nio.charset.StandardCharsets.UTF_8));
            }
        } finally { f.clean(); }
    }
    @Test public void reviewIsBoundToVerifiedDraftAndBackupBytes() throws Exception {
        Fixture f = new Fixture(false, true, true, false, true);
        try {
            CaptureTimePlan time = CaptureTimePlan.create("2026:02:24 00:00:05", "123", 10, "Asia/Singapore", true, null);
            PreparedDraftReview review = PreparedDraftReview.prepare(f.stagesWorkflow, f.checkpoints, f.stages, f.plan, time,
                new GpsDraft(-12.345678, -45.123456), "珊瑚", "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb");
            assertEquals(StagedDescriptionVerifier.Status.MATCHES_DRAFT, review.status);
            assertTrue(review.matchesPrivateCopies());
            assertEquals("2026:02:23 23:59:55", review.time.corrected);
            Path draft = f.stages.resolve(ID + ".description.jpg");
            byte[] originalDraft = Files.readAllBytes(draft);
            byte[] modified = originalDraft.clone();
            modified[modified.length - 1] ^= 1;
            Files.write(draft, modified);
            assertFalse(review.matchesPrivateCopies());
            Files.write(draft, originalDraft);
            assertTrue(review.matchesPrivateCopies());
            Files.delete(f.checkpointDir.resolve(ID + ".ready"));
            assertFalse(review.matchesPrivateCopies());
            assertArrayEquals(f.original, Files.readAllBytes(f.root.resolve("synthetic.jpg")));
        } finally { f.clean(); }
    }
    @Test public void rejectsConflictingDigitizedSubsecondsAndOffsets() throws Exception {
        Fixture source = new Fixture(false, true, true, false, true);
        byte[] baseline;
        try { baseline = source.original.clone(); } finally { source.clean(); }
        for (String tag : new String[]{ExifInterface.TAG_SUBSEC_TIME_DIGITIZED, ExifInterface.TAG_OFFSET_TIME_DIGITIZED}) {
            Fixture altered = new Fixture(baseline);
            byte[] conflicting;
            try {
                Path file = altered.root.resolve("synthetic.jpg");
                ExifInterface exif = new ExifInterface(file.toString());
                exif.setAttribute(tag, tag.equals(ExifInterface.TAG_SUBSEC_TIME_DIGITIZED) ? "999" : "+09:00");
                exif.saveAttributes();
                conflicting = Files.readAllBytes(file);
            } finally { altered.clean(); }
            Fixture test = new Fixture(conflicting);
            try {
                CaptureTimePlan time = CaptureTimePlan.create("2026:02:24 00:00:05", "123", 10, "Asia/Singapore", true, null);
                assertThrows(IOException.class, () -> test.stagesWorkflow.prepare(test.plan, "珊瑚", time, null, "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb"));
                assertArrayEquals(conflicting, Files.readAllBytes(test.stages.resolve(ID + ".description.jpg")));
            } finally { test.clean(); }
        }
    }
    @Test public void savesAndReopensReviewOnlyWhileItsVerifiedCopiesMatch() throws Exception {
        Fixture f = new Fixture(false, true, true, false, true);
        try {
            CaptureTimePlan time = CaptureTimePlan.create("2026:02:24 00:00:05", "123", 10, "Asia/Singapore", true, null);
            PreparedDraftReview review = PreparedDraftReview.prepare(f.stagesWorkflow, f.checkpoints, f.stages, f.plan, time,
                new GpsDraft(-12.345678, -45.123456), "珊瑚 🐢", "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb");
            Path reviews = f.root.resolve("reviews");
            DraftReviewStore store = new DraftReviewStore(reviews, f.stages, f.plans, f.checkpoints);
            store.create(review);
            DraftReviewStore reopened = new DraftReviewStore(reviews, f.stages, f.plans, f.checkpoints);
            PreparedDraftReview loaded = reopened.read(ID);
            assertEquals(review.description, loaded.description);
            assertEquals(review.stagedSha256, loaded.stagedSha256);
            assertEquals(review.time.corrected, loaded.time.corrected);
            assertEquals(review.time.offset, loaded.time.offset);
            assertEquals(review.gps.latitude, loaded.gps.latitude, 0);
            assertEquals(review.gps.longitude, loaded.gps.longitude, 0);
            assertThrows(IOException.class, () -> store.create(review));
            Path draft = f.stages.resolve(ID + ".description.jpg");
            byte[] data = Files.readAllBytes(draft);
            byte[] damaged = data.clone(); damaged[damaged.length - 1] ^= 1;
            Files.write(draft, damaged);
            assertThrows(IOException.class, () -> reopened.read(ID));
            Files.write(draft, data);
            assertTrue(reopened.read(ID).matchesPrivateCopies());
            Path record = reviews.resolve(ID + ".review");
            byte[] recordBytes = Files.readAllBytes(record);
            recordBytes[recordBytes.length - 1] ^= 1;
            Files.write(record, recordBytes);
            assertThrows(IOException.class, () -> reopened.read(ID));
            assertArrayEquals(f.original, Files.readAllBytes(f.root.resolve("synthetic.jpg")));
        } finally { f.clean(); }
    }
    @Test public void workflowRechecksOriginalBytesAndNameBeforeReturningReview() throws Exception {
        Fixture f = new Fixture(false, true, true, false, true);
        try {
            PrivateDraftWorkflow workflow = new PrivateDraftWorkflow(f.root.resolve("workflow"));
            CaptureTimePlan time = CaptureTimePlan.create("2026:02:24 00:00:05", "123", 10, "Asia/Singapore", true, null);
            long needed = PrivateDraftWorkflow.requiredBytes(f.original.length);
            assertEquals(4L * f.original.length + 2L * 1024 * 1024, needed);
            assertThrows(IllegalArgumentException.class, () -> PrivateDraftWorkflow.requiredBytes(Long.MAX_VALUE));
            assertThrows(IOException.class, () -> workflow.prepare(f.plan, new Source(f.original), time, null, "珊瑚", "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb", needed - 1));
            PreparedDraftReview review = workflow.prepare(f.plan, new Source(f.original), time, null, "珊瑚", "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb", needed);
            assertTrue(review.matchesPrivateCopies());
            assertEquals(review.stagedSha256, workflow.reopen(ID, new Source(f.original)).stagedSha256);
            byte[] changed = f.original.clone(); changed[changed.length - 1] ^= 1;
            assertThrows(IOException.class, () -> workflow.reopen(ID, new Source(changed)));
            Source renamed = new Source(f.original) { @Override public String name() { return "renamed.jpg"; } };
            assertThrows(IOException.class, () -> workflow.reopen(ID, renamed));
            Path interruptedCandidate = f.root.resolve("workflow").resolve("stages").resolve(ID + ".preserve.partial");
            Files.write(interruptedCandidate, new byte[]{1, 2, 3});
            java.util.List<PrivateDraftInventory.Entry> entries = workflow.list();
            assertEquals(1, entries.size());
            assertEquals("synthetic.jpg", entries.get(0).name);
            assertTrue(entries.get(0).hasReview);
            assertTrue(entries.get(0).hasBackupFile);
            assertEquals(f.original.length, entries.get(0).backupBytes);
            assertTrue(entries.get(0).bytes > entries.get(0).backupBytes);
            assertThrows(IllegalArgumentException.class, () -> workflow.discard("../invalid", null));
            assertThrows(IOException.class, () -> workflow.discard(ID, new Source(changed)));
            assertEquals(1, workflow.list().size());
            workflow.discard(ID, new Source(f.original));
            assertTrue(workflow.list().isEmpty());
            assertFalse(Files.exists(interruptedCandidate));
            assertArrayEquals(f.original, Files.readAllBytes(f.root.resolve("synthetic.jpg")));
        } finally { f.clean(); }
    }
    @Test public void draftPrepareAndReopenRefuseBusyLocksBeforeSourceAccess() throws Exception {
        Fixture f = new Fixture(false, true, true, false, true);
        try {
            Path root = f.root.resolve("draft-locks");
            PrivateDraftWorkflow workflow = new PrivateDraftWorkflow(root);
            EditJournalStore contender = new EditJournalStore(root.resolve("journals"));
            CaptureTimePlan time = CaptureTimePlan.create("2026:02:24 00:00:05", "123", 10, "Asia/Singapore", true, 480);
            long available = PrivateDraftWorkflow.requiredBytes(f.original.length);
            String job = "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb";
            Source untouched = new Source(f.original) {
                @Override public String uri() { throw new AssertionError("Photo URI read while lock busy"); }
                @Override public String name() { throw new AssertionError("Photo name read while lock busy"); }
                @Override public OriginalBackupPreparer.Hints hints() { throw new AssertionError("Photo hints read while lock busy"); }
                @Override public OriginalBackupPreparer.Opened openOriginal() { throw new AssertionError("Photo opened while lock busy"); }
            };
            try (EditJournalStore.OperationGuard held = contender.acquireOperation()) {
                assertThrows(IOException.class, () -> workflow.prepare(f.plan, untouched, time, null, "draft", job, available));
                assertThrows(IOException.class, () -> workflow.reopen(ID, untouched));
                contender.requireOperation(held);
            }
            assertTrue(workflow.list().isEmpty());
            try (EditJournalStore.Guard held = contender.acquire(ID)) {
                assertThrows(IOException.class, () -> workflow.prepare(f.plan, untouched, time, null, "draft", job, available));
            }
            assertTrue(workflow.list().isEmpty());

            PreparedDraftReview review = workflow.prepare(f.plan, new Source(f.original), time, null, "draft", job, available);
            try (EditJournalStore.OperationGuard held = contender.acquireOperation()) {
                assertThrows(IOException.class, () -> workflow.reopen(ID, untouched));
                contender.requireOperation(held);
            }
            try (EditJournalStore.Guard held = contender.acquire(ID)) {
                assertThrows(IOException.class, () -> workflow.reopen(ID, untouched));
            }
            PreparedDraftReview reopened = workflow.reopen(ID, new Source(f.original));
            assertEquals(review.stagedSha256, reopened.stagedSha256);
            assertTrue(reopened.matchesPrivateCopies());
            assertArrayEquals(f.original, Files.readAllBytes(f.root.resolve("synthetic.jpg")));
        } finally { f.clean(); }
    }
    private static void replaceDraftOperationLock(Path root, String movedName) throws IOException {
        Path lock = root.resolve("journals").resolve("operation.lock");
        Files.move(lock, root.resolve(movedName));
        Files.createFile(lock);
    }
    @Test public void draftPrepareRefusesBackupRecordWhenGuardChangesDuringCopy() throws Exception {
        Fixture f = new Fixture(false, true, true, false, true);
        try {
            Path root = f.root.resolve("draft-copy-lock");
            PrivateDraftWorkflow workflow = new PrivateDraftWorkflow(root);
            CaptureTimePlan time = CaptureTimePlan.create("2026:02:24 00:00:05", "123", 10, "Asia/Singapore", true, 480);
            Source replacing = new Source(f.original) {
                @Override public OriginalBackupPreparer.Opened openOriginal() {
                    InputStream input = new java.io.FilterInputStream(new ByteArrayInputStream(data)) {
                        private boolean replaced;
                        @Override public int read(byte[] buffer, int offset, int length) throws IOException {
                            if (!replaced) {
                                replaceDraftOperationLock(root, "copy-operation.lock");
                                replaced = true;
                            }
                            return super.read(buffer, offset, length);
                        }
                    };
                    return new OriginalBackupPreparer.Opened() {
                        public long size() { return data.length; }
                        public InputStream stream() { return input; }
                        public void close() throws IOException { input.close(); }
                    };
                }
            };
            IOException failure = assertThrows(IOException.class, () -> workflow.prepare(f.plan, replacing, time, null, "draft",
                "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb", PrivateDraftWorkflow.requiredBytes(f.original.length)));
            assertEquals("Photo operation lock file changed", failure.getMessage());
            assertTrue(Files.exists(root.resolve("backups").resolve(ID + ".data")));
            assertFalse(Files.exists(root.resolve("backups").resolve(ID + ".record")));
            assertFalse(Files.exists(root.resolve("checkpoints").resolve(ID + ".ready")));
            assertFalse(Files.exists(root.resolve("stages").resolve(ID + ".description.jpg")));
            assertFalse(Files.exists(root.resolve("reviews").resolve(ID + ".review")));
            assertArrayEquals(f.original, Files.readAllBytes(f.root.resolve("synthetic.jpg")));
        } finally { f.clean(); }
    }
    @Test public void draftPrepareRefusesBackupRecordWhenPhotoLockChangesDuringCopy() throws Exception {
        Fixture f = new Fixture(false, true, true, false, true);
        try {
            Path root = f.root.resolve("draft-copy-photo-lock");
            PrivateDraftWorkflow workflow = new PrivateDraftWorkflow(root);
            CaptureTimePlan time = CaptureTimePlan.create("2026:02:24 00:00:05", "123", 10, "Asia/Singapore", true, 480);
            Source replacing = new Source(f.original) {
                @Override public OriginalBackupPreparer.Opened openOriginal() {
                    InputStream input = new java.io.FilterInputStream(new ByteArrayInputStream(data)) {
                        boolean changed;
                        @Override public int read(byte[] buffer, int offset, int length) throws IOException {
                            if (!changed) {
                                Path lock = root.resolve("journals").resolve(ID + ".lock");
                                Files.move(lock, root.resolve("moved-photo-lock"));
                                Files.createFile(lock);
                                changed = true;
                            }
                            return super.read(buffer, offset, length);
                        }
                    };
                    return new OriginalBackupPreparer.Opened() {
                        public long size() { return data.length; }
                        public InputStream stream() { return input; }
                        public void close() throws IOException { input.close(); }
                    };
                }
            };
            IOException failure = assertThrows(IOException.class, () -> workflow.prepare(f.plan, replacing, time, null, "draft",
                "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb", PrivateDraftWorkflow.requiredBytes(f.original.length)));
            assertEquals("Photo journal lock file changed", failure.getMessage());
            assertTrue(Files.exists(root.resolve("backups").resolve(ID + ".data")));
            assertFalse(Files.exists(root.resolve("backups").resolve(ID + ".record")));
            assertFalse(Files.exists(root.resolve("checkpoints").resolve(ID + ".ready")));
            assertFalse(Files.exists(root.resolve("reviews").resolve(ID + ".review")));
            assertArrayEquals(f.original, Files.readAllBytes(f.root.resolve("synthetic.jpg")));
        } finally { f.clean(); }
    }
    @Test public void draftGuardChangesBlockReviewPublicationAndFurtherSourceAccess() throws Exception {
        Fixture f = new Fixture(false, true, true, false, true);
        try {
            Path root = f.root.resolve("draft-review-lock");
            PrivateDraftWorkflow workflow = new PrivateDraftWorkflow(root);
            CaptureTimePlan time = CaptureTimePlan.create("2026:02:24 00:00:05", "123", 10, "Asia/Singapore", true, 480);
            OriginalBackupPreparer.Source replacing = new OriginalBackupPreparer.Source() {
                private final Source delegate = new Source(f.original);
                private int nameChecks;
                public String uri() { return delegate.uri(); }
                public String name() throws IOException {
                    if (++nameChecks == 3) replaceDraftOperationLock(root, "review-operation.lock");
                    if (nameChecks > 3) throw new AssertionError("Photo accessed after operation lock changed");
                    return delegate.name();
                }
                public OriginalBackupPreparer.Hints hints() { return delegate.hints(); }
                public OriginalBackupPreparer.Opened openOriginal() { return delegate.openOriginal(); }
            };
            IOException failure = assertThrows(IOException.class, () -> workflow.prepare(f.plan, replacing, time, null, "draft",
                "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb", PrivateDraftWorkflow.requiredBytes(f.original.length)));
            assertEquals("Photo operation lock file changed", failure.getMessage());
            assertTrue(Files.exists(root.resolve("stages").resolve(ID + ".description.jpg")));
            assertFalse(Files.exists(root.resolve("reviews").resolve(ID + ".review")));
            assertArrayEquals(f.original, Files.readAllBytes(f.root.resolve("synthetic.jpg")));

            Path reopenRoot = f.root.resolve("draft-reopen-lock");
            PrivateDraftWorkflow reopenWorkflow = new PrivateDraftWorkflow(reopenRoot);
            PreparedDraftReview review = reopenWorkflow.prepare(f.plan, new Source(f.original), time, null, "draft",
                "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb", PrivateDraftWorkflow.requiredBytes(f.original.length));
            OriginalBackupPreparer.Source replacingOnReopen = new OriginalBackupPreparer.Source() {
                public String uri() { throw new AssertionError("Photo URI read after operation lock changed"); }
                public String name() throws IOException {
                    replaceDraftOperationLock(reopenRoot, "reopen-operation.lock");
                    return "synthetic.jpg";
                }
                public OriginalBackupPreparer.Hints hints() { throw new AssertionError("Photo hints read after operation lock changed"); }
                public OriginalBackupPreparer.Opened openOriginal() { throw new AssertionError("Photo opened after operation lock changed"); }
            };
            failure = assertThrows(IOException.class, () -> reopenWorkflow.reopen(ID, replacingOnReopen));
            assertEquals("Photo operation lock file changed", failure.getMessage());
            assertEquals(review.stagedSha256, reopenWorkflow.reopen(ID, new Source(f.original)).stagedSha256);
        } finally { f.clean(); }
    }
    @Test public void discardKeepsPrivateCopiesWhenOperationLockChangesDuringSourceCheck() throws Exception {
        Fixture f = new Fixture(false, true, true, false, true);
        try {
            Path root = f.root.resolve("draft-discard-lock");
            PrivateDraftWorkflow workflow = new PrivateDraftWorkflow(root);
            CaptureTimePlan time = CaptureTimePlan.create("2026:02:24 00:00:05", "123", 10, "Asia/Singapore", true, 480);
            workflow.prepare(f.plan, new Source(f.original), time, null, "draft",
                "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb", PrivateDraftWorkflow.requiredBytes(f.original.length));
            Path backup = root.resolve("backups").resolve(ID + ".data");
            byte[] savedBackup = Files.readAllBytes(backup);
            OriginalBackupPreparer.Source replacing = new OriginalBackupPreparer.Source() {
                private final Source delegate = new Source(f.original);
                public String uri() { return delegate.uri(); }
                public String name() throws IOException {
                    replaceDraftOperationLock(root, "discard-operation.lock");
                    return delegate.name();
                }
                public OriginalBackupPreparer.Hints hints() { return delegate.hints(); }
                public OriginalBackupPreparer.Opened openOriginal() { return delegate.openOriginal(); }
            };
            IOException failure = assertThrows(IOException.class, () -> workflow.discard(ID, replacing));
            assertEquals("Photo operation lock file changed", failure.getMessage());
            assertArrayEquals(savedBackup, Files.readAllBytes(backup));
            assertTrue(Files.exists(root.resolve("reviews").resolve(ID + ".review")));
            assertArrayEquals(f.original, Files.readAllBytes(f.root.resolve("synthetic.jpg")));
            workflow.discard(ID, new Source(f.original));
            assertFalse(Files.exists(backup));
        } finally { f.clean(); }
    }
    @Test public void backupInventoryDoesNotFollowNonRegularFiles() throws Exception {
        Fixture f = new Fixture(false, true, true, false, true);
        try {
            Path root = f.root.resolve("inventory-suspicious"); PrivateDraftWorkflow workflow = new PrivateDraftWorkflow(root);
            Path link = root.resolve("backups").resolve(ID + ".data");
            Files.createSymbolicLink(link, f.root.resolve("synthetic.jpg"));
            PrivateDraftInventory.Entry entry = workflow.list().get(0);
            assertTrue(entry.hasBackupFile); assertTrue(entry.suspicious);
            assertEquals(-1, entry.backupBytes); assertEquals(0, entry.bytes);
            assertArrayEquals(f.original, Files.readAllBytes(f.root.resolve("synthetic.jpg")));
        } finally { f.clean(); }
    }
    @Test public void keepsExistingDescriptionsWhenNoReplacementIsRequested() throws Exception {
        Fixture f = new Fixture(true, true, false);
        try {
            CaptureTimePlan time = CaptureTimePlan.create("2026:02:24 00:00:05", "123", 10, "Asia/Singapore", true, null);
            PreparedDraftReview review = PreparedDraftReview.prepare(f.stagesWorkflow, f.checkpoints, f.stages, f.plan, time,
                null, null, "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb");
            assertEquals(StagedDescriptionVerifier.Status.MATCHES_DRAFT, review.status);
            assertNull(review.description);
            ExifInterface edited = new ExifInterface(f.stages.resolve(ID + ".description.jpg").toString());
            assertEquals("existing caption", edited.getAttribute(ExifInterface.TAG_IMAGE_DESCRIPTION));
            String packet = XmpDescriptionReader.decode(edited.getAttributeBytes(ExifInterface.TAG_XMP));
            assertTrue(packet.contains(">old<"));
            DraftReviewStore store = new DraftReviewStore(f.root.resolve("reviews"), f.stages, f.plans, f.checkpoints);
            store.create(review);
            assertNull(store.read(ID).description);
        } finally { f.clean(); }
    }
    @Test public void journalsValidTransitionsAndKeepsBackupsWhenJournalExists() throws Exception {
        Fixture f = new Fixture(false, true, true, false, true);
        try {
            Path root = f.root.resolve("workflow");
            PrivateDraftWorkflow workflow = new PrivateDraftWorkflow(root);
            CaptureTimePlan time = CaptureTimePlan.create("2026:02:24 00:00:05", "123", 10, "Asia/Singapore", true, null);
            PreparedDraftReview review = workflow.prepare(f.plan, new Source(f.original), time, null, "珊瑚",
                "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb", PrivateDraftWorkflow.requiredBytes(f.original.length));
            EditJournalStore journals = new EditJournalStore(root.resolve("journals"));
            try (EditJournalStore.Guard guard = journals.acquire(ID)) {
                assertThrows(IOException.class, () -> journals.acquire(ID));
                assertThrows(IOException.class, () -> journals.append(guard, review, EditJournalStore.State.OUTPUT_VERIFIED));
                journals.append(guard, review, EditJournalStore.State.PREPARED);
                journals.append(guard, review, EditJournalStore.State.WRITE_STARTED);
                journals.append(guard, review, EditJournalStore.State.OUTPUT_VERIFIED);
                journals.append(guard, review, EditJournalStore.State.COMMITTED);
                assertEquals(java.util.Arrays.asList(EditJournalStore.State.PREPARED, EditJournalStore.State.WRITE_STARTED,
                    EditJournalStore.State.OUTPUT_VERIFIED, EditJournalStore.State.COMMITTED), journals.read(guard, review).states);
                assertThrows(IOException.class, () -> journals.append(guard, review, EditJournalStore.State.WRITE_STARTED));
            }
            assertThrows(IOException.class, () -> workflow.discard(ID, new Source(f.original)));
            assertThrows(IOException.class, () -> workflow.reopen(ID, new Source(f.original)));
            assertTrue(Files.exists(root.resolve("backups").resolve(ID + ".data")));
            assertArrayEquals(f.original, Files.readAllBytes(f.root.resolve("synthetic.jpg")));
        } finally { f.clean(); }
    }
    @Test public void incompleteJournalRecordBlocksFurtherTransitions() throws Exception {
        Fixture f = new Fixture(false, true, false);
        try {
            Path root = f.root.resolve("workflow");
            PrivateDraftWorkflow workflow = new PrivateDraftWorkflow(root);
            CaptureTimePlan time = CaptureTimePlan.create("2026:02:24 00:00:05", "123", 10, "Asia/Singapore", true, null);
            PreparedDraftReview review = workflow.prepare(f.plan, new Source(f.original), time, null, "珊瑚",
                "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb", PrivateDraftWorkflow.requiredBytes(f.original.length));
            EditJournalStore journals = new EditJournalStore(root.resolve("journals"));
            try (EditJournalStore.Guard guard = journals.acquire(ID)) {
                journals.append(guard, review, EditJournalStore.State.PREPARED);
                Path partial = root.resolve("journals").resolve(ID + ".01.journal");
                Files.write(partial, new byte[]{1, 2, 3});
                assertThrows(IOException.class, () -> journals.read(guard, review));
                assertThrows(IOException.class, () -> journals.append(guard, review, EditJournalStore.State.WRITE_STARTED));
                assertArrayEquals(new byte[]{1, 2, 3}, Files.readAllBytes(partial));
            }
            assertThrows(IOException.class, () -> workflow.discard(ID, new Source(f.original)));
        } finally { f.clean(); }
    }
    @Test public void interruptedTemporaryJournalRecordCanBeRetriedWithoutOverwritingIt() throws Exception {
        Fixture f = new Fixture(false, true, false);
        try {
            Path root = f.root.resolve("workflow");
            PrivateDraftWorkflow workflow = new PrivateDraftWorkflow(root);
            CaptureTimePlan time = CaptureTimePlan.create("2026:02:24 00:00:05", "123", 10, "Asia/Singapore", true, null);
            PreparedDraftReview review = workflow.prepare(f.plan, new Source(f.original), time, null, "珊瑚",
                "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb", PrivateDraftWorkflow.requiredBytes(f.original.length));
            Path directory = root.resolve("journals");
            EditJournalStore journals = new EditJournalStore(directory);
            try (EditJournalStore.Guard guard = journals.acquire(ID)) {
                Path partial = directory.resolve(ID + ".00.aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa.partial");
                Files.write(partial, new byte[]{1, 2, 3});
                assertTrue(journals.hasEvidence(ID));
                assertNull(journals.read(guard, review).last());
                journals.append(guard, review, EditJournalStore.State.PREPARED);
                assertEquals(EditJournalStore.State.PREPARED, journals.read(guard, review).last());
                assertArrayEquals(new byte[]{1, 2, 3}, Files.readAllBytes(partial));
            }
            assertThrows(IOException.class, () -> workflow.discard(ID, new Source(f.original)));
        } finally { f.clean(); }
    }
    @Test public void journaledWriterVerifiesBytesBeforeAndAfterReplacement() throws Exception {
        Fixture f = new Fixture(false, true, true, false, true);
        try {
            Path root = f.root.resolve("writer");
            PrivateDraftWorkflow workflow = new PrivateDraftWorkflow(root);
            FileSource source = new FileSource(f.root.resolve("synthetic.jpg"), false);
            CaptureTimePlan time = CaptureTimePlan.create("2026:02:24 00:00:05", "123", 10, "Asia/Singapore", true, null);
            PreparedDraftReview review = workflow.prepare(f.plan, source, time, new GpsDraft(22.3, 114.2), "珊瑚",
                "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb", PrivateDraftWorkflow.requiredBytes(f.original.length));
            BackupPlanStore plans = new BackupPlanStore(root.resolve("plans"));
            BackupPreparation prep = new BackupPreparation(plans, new VerifiedBackupStore(root.resolve("backups")));
            BackupCheckpointStore checkpoints = new BackupCheckpointStore(root.resolve("checkpoints"), prep);
            DraftReviewStore reviews = new DraftReviewStore(root.resolve("reviews"), root.resolve("stages"), plans, checkpoints);
            EditJournalStore journal = new EditJournalStore(root.resolve("journals"));
            SafePhotoWriter writer = new SafePhotoWriter(root.resolve("stages"), reviews, journal);
            assertThrows(IOException.class, () -> writer.apply(ID, source, "a".repeat(64)));
            assertArrayEquals(f.original, Files.readAllBytes(source.file));
            assertEquals(SafePhotoWriter.Result.COMMITTED, writer.apply(ID, source, SafePhotoWriter.confirmationToken(review)));
            assertArrayEquals(Files.readAllBytes(root.resolve("stages").resolve(ID + ".description.jpg")), Files.readAllBytes(source.file));
            assertArrayEquals(f.original, Files.readAllBytes(root.resolve("backups").resolve(ID + ".data")));
            try (EditJournalStore.Guard guard = journal.acquire(ID)) {
                assertEquals(EditJournalStore.State.COMMITTED, journal.read(guard, review).last());
            }
            assertThrows(IOException.class, () -> workflow.discard(ID, source));
            PhotoWriteRecovery recovery = new PhotoWriteRecovery(reviews, journal, new VerifiedBackupStore(root.resolve("backups")));
            PhotoWriteRecovery.Observation observation = recovery.inspect(ID, source);
            assertEquals(EditJournalStore.State.COMMITTED, observation.state);
            recovery.restore(ID, source, observation);
            assertArrayEquals(f.original, Files.readAllBytes(source.file));
            assertEquals(EditJournalStore.State.RESTORED, recovery.inspect(ID, source).state);
        } finally { f.clean(); }
    }
    @Test public void alreadyRestoredBytesMustBeFlushedBeforeFinishingRecovery() throws Exception {
        Fixture f = new Fixture(false, true, false);
        try {
            Path root = f.root.resolve("restore-flush");
            PrivateDraftWorkflow workflow = new PrivateDraftWorkflow(root);
            FileSource source = new FileSource(f.root.resolve("synthetic.jpg"), false);
            CaptureTimePlan time = CaptureTimePlan.create("2026:02:24 00:00:05", "123", 10, "Asia/Singapore", true, null);
            PreparedDraftReview review = workflow.prepare(f.plan, source, time, null, "珊瑚", "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb", PrivateDraftWorkflow.requiredBytes(f.original.length));
            BackupPlanStore plans = new BackupPlanStore(root.resolve("plans"));
            VerifiedBackupStore backups = new VerifiedBackupStore(root.resolve("backups"));
            BackupCheckpointStore checkpoints = new BackupCheckpointStore(root.resolve("checkpoints"), new BackupPreparation(plans, backups));
            DraftReviewStore reviews = new DraftReviewStore(root.resolve("reviews"), root.resolve("stages"), plans, checkpoints);
            EditJournalStore journal = new EditJournalStore(root.resolve("journals"));
            try (EditJournalStore.Guard guard = journal.acquire(ID)) {
                journal.append(guard, review, EditJournalStore.State.PREPARED);
                journal.append(guard, review, EditJournalStore.State.WRITE_STARTED);
                journal.append(guard, review, EditJournalStore.State.RESTORE_STARTED);
            }
            MutablePhotoSource failingSync = new MutablePhotoSource() {
                public String uri() { return source.uri(); }
                public String name() { return source.name(); }
                public OriginalBackupPreparer.Hints hints() throws Exception { return source.hints(); }
                public OriginalBackupPreparer.Opened openOriginal() throws Exception { return source.openOriginal(); }
                public UpdateSession openForUpdate() throws Exception {
                    UpdateSession delegate = source.openForUpdate();
                    return new UpdateSession() {
                        public long size() throws Exception { return delegate.size(); }
                        public InputStream openRead() throws Exception { return delegate.openRead(); }
                        public java.io.OutputStream openTruncated() throws Exception { return delegate.openTruncated(); }
                        public void sync() throws IOException { throw new IOException("Injected flush failure"); }
                        public void close() throws IOException { delegate.close(); }
                    };
                }
            };
            PhotoWriteRecovery recovery = new PhotoWriteRecovery(reviews, journal, backups);
            assertThrows(IOException.class, () -> recovery.restore(ID, failingSync, recovery.inspect(ID, failingSync)));
            assertEquals(EditJournalStore.State.RESTORE_STARTED, recovery.inspect(ID, source).state);
            recovery.restore(ID, source, recovery.inspect(ID, source));
            assertEquals(EditJournalStore.State.RESTORED, recovery.inspect(ID, source).state);
            assertArrayEquals(f.original, Files.readAllBytes(source.file));
        } finally { f.clean(); }
    }
    @Test public void preparedWriteCanBeAbortedOnlyWhileOriginalMatches() throws Exception {
        Fixture f = new Fixture(false, true, false);
        try {
            Path root = f.root.resolve("prepared-abort");
            PrivateDraftWorkflow workflow = new PrivateDraftWorkflow(root);
            FileSource source = new FileSource(f.root.resolve("synthetic.jpg"), false);
            CaptureTimePlan time = CaptureTimePlan.create("2026:02:24 00:00:05", "123", 10, "Asia/Singapore", true, null);
            PreparedDraftReview review = workflow.prepare(f.plan, source, time, null, "珊瑚",
                "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb", PrivateDraftWorkflow.requiredBytes(f.original.length));
            BackupPlanStore plans = new BackupPlanStore(root.resolve("plans"));
            VerifiedBackupStore backups = new VerifiedBackupStore(root.resolve("backups"));
            BackupCheckpointStore checkpoints = new BackupCheckpointStore(root.resolve("checkpoints"), new BackupPreparation(plans, backups));
            DraftReviewStore reviews = new DraftReviewStore(root.resolve("reviews"), root.resolve("stages"), plans, checkpoints);
            EditJournalStore journal = new EditJournalStore(root.resolve("journals"));
            try (EditJournalStore.Guard guard = journal.acquire(ID)) { journal.append(guard, review, EditJournalStore.State.PREPARED); }
            assertTrue(workflow.list().get(0).journalEvidence);
            String orphan = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa";
            Files.write(root.resolve("journals").resolve(orphan + ".00." + "1".repeat(32) + ".partial"), new byte[]{1});
            assertTrue(workflow.list().stream().anyMatch(entry -> entry.id.equals(orphan) && entry.journalEvidence));
            PhotoWriteRecovery recovery = new PhotoWriteRecovery(reviews, journal, backups);
            PhotoWriteRecovery.Observation observed = recovery.inspect(ID, source);
            Files.write(source.file, new byte[]{1, 2, 3});
            assertThrows(IOException.class, () -> recovery.abortPrepared(ID, source, observed));
            Files.write(source.file, f.original);
            recovery.abortPrepared(ID, source, recovery.inspect(ID, source));
            assertEquals(EditJournalStore.State.ABORTED, recovery.inspect(ID, source).state);
            assertArrayEquals(f.original, Files.readAllBytes(source.file));
            assertThrows(IOException.class, () -> workflow.discard(ID, source));
        } finally { f.clean(); }
    }
    private static final class BatchFileSource implements MutablePhotoSource {
        final FileSource delegate; final String uri, name;
        BatchFileSource(Path file, String uri, String name, boolean failWrite) { delegate = new FileSource(file, failWrite); this.uri = uri; this.name = name; }
        public String uri() { return uri; }
        public String name() { return name; }
        public OriginalBackupPreparer.Hints hints() throws Exception { return delegate.hints(); }
        public OriginalBackupPreparer.Opened openOriginal() throws Exception { return delegate.openOriginal(); }
        public MutablePhotoSource.UpdateSession openForUpdate() throws Exception { return delegate.openForUpdate(); }
    }
    private static MutablePhotoSource observeSourceAccess(MutablePhotoSource source, Runnable onAccess) {
        return new MutablePhotoSource() {
            public String uri() { onAccess.run(); return source.uri(); }
            public String name() throws Exception { onAccess.run(); return source.name(); }
            public OriginalBackupPreparer.Hints hints() throws Exception {
                onAccess.run();
                return source.hints();
            }
            public OriginalBackupPreparer.Opened openOriginal() throws Exception {
                onAccess.run();
                return source.openOriginal();
            }
            public UpdateSession openForUpdate() throws Exception {
                onAccess.run();
                return source.openForUpdate();
            }
        };
    }
    private static final class BatchFixture {
        final Fixture f; final Path root; final BatchFileSource one, two, failingTwo;
        final String secondId = "fedcba9876543210fedcba9876543210", batchId = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa";
        final ConfirmedBatchPlanStore batches; final ConfirmedBatchExecutor executor; final EditJournalStore journals;
        final SafePhotoWriter writer;
        final DraftReviewStore reviews;
        final PhotoWriteRecovery recovery;
        BatchFixture() throws Exception {
            f = new Fixture(false, true, false); root = f.root.resolve("batch-execute");
            Path secondFile = f.root.resolve("second.jpg"); Files.write(secondFile, f.original);
            one = new BatchFileSource(f.root.resolve("synthetic.jpg"), URI, "synthetic.jpg", false);
            two = new BatchFileSource(secondFile, "content://example/second", "second.jpg", false);
            failingTwo = new BatchFileSource(secondFile, two.uri, two.name, true);
            PrivateDraftWorkflow workflow = new PrivateDraftWorkflow(root);
            CaptureTimePlan time = CaptureTimePlan.create("2026:02:24 00:00:05", "123", 10, "Asia/Singapore", true, null);
            workflow.prepare(f.plan, one, time, null, "first", "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb", PrivateDraftWorkflow.requiredBytes(f.original.length));
            BackupPlanStore.Plan second = new BackupPlanStore.Plan(secondId, two.uri, two.name, f.original.length, 42, f.plan.sha256);
            workflow.prepare(second, two, time, null, "second", "cccccccccccccccccccccccccccccccc", PrivateDraftWorkflow.requiredBytes(f.original.length));
            BackupPlanStore plans = new BackupPlanStore(root.resolve("plans")); VerifiedBackupStore backups = new VerifiedBackupStore(root.resolve("backups"));
            BackupCheckpointStore checkpoints = new BackupCheckpointStore(root.resolve("checkpoints"), new BackupPreparation(plans, backups));
            reviews = new DraftReviewStore(root.resolve("reviews"), root.resolve("stages"), plans, checkpoints);
            journals = new EditJournalStore(root.resolve("journals"));
            recovery = new PhotoWriteRecovery(reviews, journals, backups);
            batches = new ConfirmedBatchPlanStore(root.resolve("batches"), reviews, journals);
            writer = new SafePhotoWriter(root.resolve("stages"), reviews, journals);
            executor = new ConfirmedBatchExecutor(batches, reviews, journals, writer, new BatchOutcomeStore(root.resolve("outcomes")), new CommittedHistoryStore(root, reviews, journals, backups));
            ConfirmedBatchPlanStore.Plan plan = batches.create(batchId, java.util.Arrays.asList(ID, secondId));
            batches.confirm(batchId, plan.token);
        }
        ConfirmedBatchExecutor.Resolver resolver(boolean fail, boolean duplicate) {
            return plan -> new ConfirmedBatchExecutor.Resolved(plan.id.equals(ID) ? one : (fail ? failingTwo : two),
                duplicate ? "same-file" : plan.id);
        }
    }
    @Test public void restoresExactOriginalAfterStorageFillsDuringWriteAndRestore() throws Exception {
        BatchFixture b = new BatchFixture();
        try {
            Path photo = b.one.delegate.file;
            Path backup = b.root.resolve("backups").resolve(ID + ".data");
            Path stage = b.root.resolve("stages").resolve(ID + ".description.jpg");
            byte[] staged = Files.readAllBytes(stage);
            String token = b.batches.readConfirmed(b.batchId).entries.get(0).reviewToken;
            IOException writeFailure = new IOException(new android.system.ErrnoException("write", android.system.OsConstants.ENOSPC));
            IOException restoreFailure = new IOException(new android.system.ErrnoException("write", android.system.OsConstants.ENOSPC));

            assertSame(writeFailure, assertThrows(IOException.class,
                () -> b.writer.apply(ID, new FileSource(photo, writeFailure), token)));
            assertArrayEquals(java.util.Arrays.copyOf(staged, 16), Files.readAllBytes(photo));
            assertArrayEquals(b.f.original, Files.readAllBytes(backup));
            PhotoWriteRecovery.Observation interruptedWrite = b.recovery.inspect(ID, b.one);
            assertEquals(EditJournalStore.State.WRITE_STARTED, interruptedWrite.state);
            assertThrows(IOException.class, () -> b.writer.apply(ID, b.one, token));

            assertSame(restoreFailure, assertThrows(IOException.class,
                () -> b.recovery.restore(ID, new FileSource(photo, restoreFailure), interruptedWrite)));
            assertArrayEquals(java.util.Arrays.copyOf(b.f.original, 16), Files.readAllBytes(photo));
            assertArrayEquals(b.f.original, Files.readAllBytes(backup));
            assertArrayEquals(staged, Files.readAllBytes(stage));

            PhotoWriteRecovery reopened = new PhotoWriteRecovery(b.reviews,
                new EditJournalStore(b.root.resolve("journals")), new VerifiedBackupStore(b.root.resolve("backups")));
            PhotoWriteRecovery.Observation interruptedRestore = reopened.inspect(ID, b.one);
            assertEquals(EditJournalStore.State.RESTORE_STARTED, interruptedRestore.state);
            reopened.restore(ID, b.one, interruptedRestore);
            assertEquals(EditJournalStore.State.RESTORED, reopened.inspect(ID, b.one).state);
            assertArrayEquals(b.f.original, Files.readAllBytes(photo));
            assertArrayEquals(b.f.original, Files.readAllBytes(backup));
            assertArrayEquals(b.f.original, Files.readAllBytes(b.two.delegate.file));
        } finally { b.f.clean(); }
    }
    @Test public void batchReportsTypedLowSpaceDuringPreflightAndPartialWrite() throws Exception {
        BatchFixture b = new BatchFixture();
        try {
            BatchHistory history = new BatchHistory(b.batches, b.reviews, b.journals,
                new BatchOutcomeStore(b.root.resolve("outcomes")));
            android.system.ErrnoException noSpace = new android.system.ErrnoException("provider detail", android.system.OsConstants.ENOSPC);
            IOException unrelated = new IOException("No space left on device");
            unrelated.addSuppressed(noSpace);
            ConfirmedBatchExecutor.PreflightStopped untyped = assertThrows(ConfirmedBatchExecutor.PreflightStopped.class,
                () -> b.executor.execute(b.batchId, plan -> { throw unrelated; }, () -> false, null));
            assertEquals(BatchStopReason.SOURCE_UNVERIFIED, untyped.reason);

            ConfirmedBatchExecutor.PreflightStopped stopped = assertThrows(ConfirmedBatchExecutor.PreflightStopped.class,
                () -> b.executor.execute(b.batchId, plan -> {
                    if (plan.id.equals(b.secondId)) throw new IOException("Wrapper", new IOException(noSpace));
                    return new ConfirmedBatchExecutor.Resolved(b.one, plan.id);
                }, () -> false, null));
            assertEquals(BatchStopReason.INSUFFICIENT_STORAGE, stopped.reason);
            assertEquals(b.secondId, stopped.reviewId);
            assertFalse(b.journals.hasEvidence(ID));
            assertFalse(b.journals.hasEvidence(b.secondId));
            assertArrayEquals(b.f.original, Files.readAllBytes(b.one.delegate.file));
            assertArrayEquals(b.f.original, Files.readAllBytes(b.two.delegate.file));
            assertSavedStorageStop(history.inspect(b.batchId), b.secondId,
                BatchAttemptStore.State.NEEDS_REVIEW, BatchAttemptStore.Phase.PREFLIGHT);

            MutablePhotoSource failing = new FileSource(b.one.delegate.file, new IOException("Wrapper", new IOException(noSpace)));
            ConfirmedBatchExecutor.Result result = b.executor.execute(b.batchId, plan ->
                new ConfirmedBatchExecutor.Resolved(plan.id.equals(ID) ? failing : b.two, plan.id), () -> false, null);
            assertEquals(1, result.items.size());
            assertEquals(ID, result.items.get(0).reviewId);
            assertEquals(ConfirmedBatchExecutor.Status.NEEDS_RECOVERY, result.items.get(0).status);
            assertEquals(BatchStopReason.INSUFFICIENT_STORAGE, result.items.get(0).reason);
            assertSavedStorageStop(history.inspect(b.batchId), ID,
                BatchAttemptStore.State.NEEDS_RECOVERY, BatchAttemptStore.Phase.PROCESSING);

            PhotoWriteRecovery.Observation interrupted = b.recovery.inspect(ID, b.one);
            assertEquals(EditJournalStore.State.WRITE_STARTED, interrupted.state);
            assertFalse(b.journals.hasEvidence(b.secondId));
            assertArrayEquals(b.f.original, Files.readAllBytes(b.two.delegate.file));
            b.recovery.restore(ID, b.one, interrupted);
            assertArrayEquals(b.f.original, Files.readAllBytes(b.one.delegate.file));
        } finally { b.f.clean(); }
    }
    private static void assertSavedStorageStop(BatchHistory.Batch batch, String reviewId,
                                              BatchAttemptStore.State state, BatchAttemptStore.Phase phase) throws Exception {
        assertEquals(BatchStopReason.INSUFFICIENT_STORAGE, batch.attempt.reason);
        assertEquals(state, batch.attempt.state);
        assertEquals(phase, batch.attempt.phase);
        assertEquals(reviewId, batch.attempt.reviewId);
        String report = BatchReport.create(batch, "2026-11-30T00:00:00Z");
        org.json.JSONObject lastAttempt = new org.json.JSONObject(report).getJSONObject("lastAttempt");
        assertEquals("INSUFFICIENT_STORAGE", lastAttempt.getString("reason"));
        assertEquals(phase.name(), lastAttempt.getString("phase"));
        assertFalse(report.contains("provider detail"));
    }
    @Test public void directWriterHoldsOperationBeforeSourceAccessAndRefusesContenders() throws Exception {
        BatchFixture b = new BatchFixture();
        try {
            String token = b.batches.readConfirmed(b.batchId).entries.get(0).reviewToken;
            AtomicInteger accesses = new AtomicInteger();
            MutablePhotoSource source = observeSourceAccess(b.one, () -> {
                accesses.incrementAndGet();
                assertThrows(IOException.class, () -> {
                    try (EditJournalStore.OperationGuard unexpected = b.journals.acquireOperation()) {}
                });
            });
            EditJournalStore otherStore = new EditJournalStore(b.root.resolve("journals"));
            try (EditJournalStore.OperationGuard held = otherStore.acquireOperation()) {
                assertThrows(IOException.class, () -> b.writer.apply(ID, source, token));
                otherStore.requireOperation(held);
                assertEquals(0, accesses.get());
                assertFalse(b.journals.hasEvidence(ID));
                assertArrayEquals(b.f.original, Files.readAllBytes(b.one.delegate.file));
            }
            assertEquals(SafePhotoWriter.Result.COMMITTED, b.writer.apply(ID, source, token));
            assertTrue(accesses.get() > 0);
            assertArrayEquals(Files.readAllBytes(b.root.resolve("stages").resolve(ID + ".description.jpg")),
                Files.readAllBytes(b.one.delegate.file));
        } finally { b.f.clean(); }
    }
    @Test public void failedJournalSyncLeavesPublishedEvidenceAndBarsEffectsUntilResynced() throws Exception {
        EditJournalStore.State[] states = {
            EditJournalStore.State.PREPARED, EditJournalStore.State.WRITE_STARTED,
            EditJournalStore.State.OUTPUT_VERIFIED, EditJournalStore.State.COMMITTED
        };
        for (int index = 0; index < states.length; index++) {
            BatchFixture b = new BatchFixture();
            try {
                Path directory = b.root.resolve("journals");
                Path target = directory.resolve(String.format(java.util.Locale.ROOT, "%s.%02d.journal", ID, index));
                IOException injected = new IOException("Injected journal directory sync failure");
                java.util.concurrent.atomic.AtomicBoolean fail = new java.util.concurrent.atomic.AtomicBoolean(true);
                DraftPreparationCheck probe = () -> {
                    if (fail.get() && Files.exists(target)) throw injected;
                };
                EditJournalStore journal = EditJournalStore.withDirectorySyncProbeForTest(directory, probe);
                SafePhotoWriter writer = new SafePhotoWriter(b.root.resolve("stages"), b.reviews, journal);
                VerifiedBackupStore backups = new VerifiedBackupStore(b.root.resolve("backups"));
                PhotoWriteRecovery recovery = new PhotoWriteRecovery(b.reviews, journal, backups);
                String token = SafePhotoWriter.confirmationToken(b.reviews.read(ID));

                assertSame(injected, assertThrows(IOException.class, () -> writer.apply(ID, b.one, token)));
                assertTrue(Files.isRegularFile(target));
                assertFalse(journal.hasPartial(ID));
                byte[] expected = index < 2 ? b.f.original : Files.readAllBytes(b.root.resolve("stages").resolve(ID + ".description.jpg"));
                assertArrayEquals(expected, Files.readAllBytes(b.one.delegate.file));

                PhotoWriteRecovery.Observation observation = recovery.inspect(ID, b.one);
                assertEquals(states[index], observation.state);
                AtomicInteger accesses = new AtomicInteger();
                MutablePhotoSource watched = observeSourceAccess(b.one, accesses::incrementAndGet);
                org.junit.function.ThrowingRunnable recover = observation.state == EditJournalStore.State.PREPARED
                    ? () -> recovery.abortPrepared(ID, watched, observation)
                    : () -> recovery.restore(ID, watched, observation);
                assertSame(injected, assertThrows(IOException.class, recover));
                assertEquals(0, accesses.get());
                assertArrayEquals(expected, Files.readAllBytes(b.one.delegate.file));

                fail.set(false);
                if (observation.state == EditJournalStore.State.PREPARED) recovery.abortPrepared(ID, watched, observation);
                else recovery.restore(ID, watched, observation);
                assertEquals(observation.state == EditJournalStore.State.PREPARED
                    ? EditJournalStore.State.ABORTED : EditJournalStore.State.RESTORED,
                    recovery.inspect(ID, b.one).state);
                assertArrayEquals(b.f.original, Files.readAllBytes(b.one.delegate.file));
            } finally { b.f.clean(); }
        }
    }

    @Test public void timestampEvidenceBlocksWriterAndRecoveryBeforeAnyProviderAccess() throws Exception {
        BatchFixture b = new BatchFixture();
        try {
            PreparedDraftReview first = b.reviews.read(ID);
            String token = SafePhotoWriter.confirmationToken(first);
            AtomicInteger accesses = new AtomicInteger();
            MutablePhotoSource blockedFirst = observeSourceAccess(b.one, accesses::incrementAndGet);
            MutablePhotoSource blockedSecond = observeSourceAccess(b.two, accesses::incrementAndGet);
            Path evidence = Files.createDirectory(b.root.resolve("timestamp-transactions")).resolve("retained.claim");
            byte[] contents = {1, 2, 3};
            Files.write(evidence, contents);

            assertThrows(LegacyTimestampQuarantine.Blocked.class, () -> b.writer.apply(ID, blockedFirst, token));
            assertFalse(b.journals.hasEvidence(ID));
            assertEquals(0, accesses.get());
            assertArrayEquals(b.f.original, Files.readAllBytes(b.one.delegate.file));
            assertArrayEquals(contents, Files.readAllBytes(evidence));

            Files.delete(evidence);
            assertEquals(SafePhotoWriter.Result.COMMITTED, b.writer.apply(ID, b.one, token));
            PreparedDraftReview second = b.reviews.read(b.secondId);
            try (EditJournalStore.OperationGuard operation = b.journals.acquireOperation();
                 EditJournalStore.Guard photo = b.journals.acquire(b.secondId)) {
                b.journals.append(operation, photo, second, EditJournalStore.State.PREPARED);
            }
            PhotoWriteRecovery.Observation committed = b.recovery.inspect(ID, b.one);
            PhotoWriteRecovery.Observation prepared = b.recovery.inspect(b.secondId, b.two);
            byte[] edited = Files.readAllBytes(b.one.delegate.file);
            Files.write(evidence, contents);

            assertThrows(LegacyTimestampQuarantine.Blocked.class, () -> b.recovery.inspect(ID, blockedFirst));
            assertThrows(LegacyTimestampQuarantine.Blocked.class, () -> b.recovery.inspect(b.secondId, blockedSecond));
            assertThrows(LegacyTimestampQuarantine.Blocked.class, () -> b.recovery.restore(ID, blockedFirst, committed));
            assertThrows(LegacyTimestampQuarantine.Blocked.class, () -> b.recovery.abortPrepared(b.secondId, blockedSecond, prepared));
            assertEquals(0, accesses.get());
            assertArrayEquals(contents, Files.readAllBytes(evidence));
            assertArrayEquals(edited, Files.readAllBytes(b.one.delegate.file));
            assertArrayEquals(b.f.original, Files.readAllBytes(b.two.delegate.file));
            assertArrayEquals(b.f.original, Files.readAllBytes(b.root.resolve("backups").resolve(ID + ".data")));
            assertArrayEquals(b.f.original, Files.readAllBytes(b.root.resolve("backups").resolve(b.secondId + ".data")));
            try (EditJournalStore.Guard photo = b.journals.acquire(ID)) {
                assertEquals(EditJournalStore.State.COMMITTED, b.journals.read(photo, first).last());
            }
            try (EditJournalStore.Guard photo = b.journals.acquire(b.secondId)) {
                assertEquals(EditJournalStore.State.PREPARED, b.journals.read(photo, second).last());
            }
        } finally { b.f.clean(); }
    }

    private static MutablePhotoSource publishTimestampEvidenceAfter(MutablePhotoSource source, Path intent,
                                                                    Path evidence, byte[] contents) {
        return observeSourceAccess(source, () -> {
            if (!Files.exists(intent) || Files.exists(evidence)) return;
            try { Files.write(evidence, contents); }
            catch (IOException failure) { throw new AssertionError(failure); }
        });
    }

    @Test public void timestampEvidenceAfterDurableIntentsStopsWriterAndRestoreBeforeTruncation() throws Exception {
        BatchFixture b = new BatchFixture();
        try {
            Path records = b.root.resolve("journals");
            Path evidence = Files.createDirectory(b.root.resolve("timestamp-transactions")).resolve("retained.record");
            byte[] contents = {4, 5, 6};
            PreparedDraftReview first = b.reviews.read(ID);
            String token = SafePhotoWriter.confirmationToken(first);
            MutablePhotoSource writeSource = publishTimestampEvidenceAfter(b.one, records.resolve(ID + ".01.journal"), evidence, contents);

            assertThrows(LegacyTimestampQuarantine.Blocked.class, () -> b.writer.apply(ID, writeSource, token));
            assertArrayEquals(contents, Files.readAllBytes(evidence));
            assertArrayEquals(b.f.original, Files.readAllBytes(b.one.delegate.file));
            assertArrayEquals(b.f.original, Files.readAllBytes(b.root.resolve("backups").resolve(ID + ".data")));
            try (EditJournalStore.Guard photo = b.journals.acquire(ID)) {
                assertEquals(EditJournalStore.State.WRITE_STARTED, b.journals.read(photo, first).last());
            }

            Files.delete(evidence);
            PreparedDraftReview second = b.reviews.read(b.secondId);
            assertEquals(SafePhotoWriter.Result.COMMITTED, b.writer.apply(b.secondId, b.two, SafePhotoWriter.confirmationToken(second)));
            PhotoWriteRecovery.Observation committed = b.recovery.inspect(b.secondId, b.two);
            byte[] edited = Files.readAllBytes(b.two.delegate.file);
            MutablePhotoSource restoreSource = publishTimestampEvidenceAfter(b.two,
                records.resolve(b.secondId + ".04.journal"), evidence, contents);

            assertThrows(LegacyTimestampQuarantine.Blocked.class, () -> b.recovery.restore(b.secondId, restoreSource, committed));
            assertArrayEquals(contents, Files.readAllBytes(evidence));
            assertArrayEquals(edited, Files.readAllBytes(b.two.delegate.file));
            assertArrayEquals(b.f.original, Files.readAllBytes(b.root.resolve("backups").resolve(b.secondId + ".data")));
            try (EditJournalStore.Guard photo = b.journals.acquire(b.secondId)) {
                assertEquals(EditJournalStore.State.RESTORE_STARTED, b.journals.read(photo, second).last());
            }
        } finally { b.f.clean(); }
    }

    @Test public void writerRejectsInvalidOperationGuardsBeforeSourceAccess() throws Exception {
        BatchFixture b = new BatchFixture();
        try {
            String token = b.batches.readConfirmed(b.batchId).entries.get(0).reviewToken;
            MutablePhotoSource untouched = observeSourceAccess(b.one, () -> fail("Writer accessed source without its operation guard"));
            assertThrows(IOException.class, () -> b.writer.applyWithinOperation(null, ID, untouched, token));
            EditJournalStore sameRoot = new EditJournalStore(b.root.resolve("journals"));
            try (EditJournalStore.OperationGuard wrongStore = sameRoot.acquireOperation()) {
                assertThrows(IOException.class, () -> b.writer.applyWithinOperation(wrongStore, ID, untouched, token));
            }
            EditJournalStore otherRoot = new EditJournalStore(b.root.resolve("other-journals"));
            try (EditJournalStore.OperationGuard wrongRoot = otherRoot.acquireOperation()) {
                assertThrows(IOException.class, () -> b.writer.applyWithinOperation(wrongRoot, ID, untouched, token));
            }
            EditJournalStore.OperationGuard expired = b.batches.withConfirmedOperation(b.batchId, (operation, plan) -> {
                b.journals.requireOperation(operation);
                FutureTask<IOException> attempt = new FutureTask<>(() -> assertThrows(IOException.class,
                    () -> b.writer.applyWithinOperation(operation, ID, untouched, token)));
                Thread contender = new Thread(attempt, "test-writer-operation-owner");
                contender.setDaemon(true);
                contender.start();
                attempt.get(5, TimeUnit.SECONDS);
                return operation;
            });
            assertThrows(IOException.class, () -> b.writer.applyWithinOperation(expired, ID, untouched, token));
            assertFalse(b.journals.hasEvidence(ID));
            assertArrayEquals(b.f.original, Files.readAllBytes(b.one.delegate.file));
        } finally { b.f.clean(); }
    }
    @Test public void timestampEvidenceBlocksDraftReopenAndAllPrivateCopyDeletion() throws Exception {
        BatchFixture b = new BatchFixture();
        try {
            Path backup = b.root.resolve("backups").resolve(ID + ".data");
            Path draft = b.root.resolve("stages").resolve(ID + ".description.jpg");
            byte[] savedBackup = Files.readAllBytes(backup), savedDraft = Files.readAllBytes(draft);
            Path namespace = b.root.resolve("timestamp-transactions");
            Files.createDirectory(namespace);
            byte[] evidence = new byte[] {4, 5, 6};
            Path marker = namespace.resolve("unknown.claim"); Files.write(marker, evidence);
            MutablePhotoSource untouched = observeSourceAccess(b.one, () -> fail("Source accessed despite timestamp evidence"));
            PrivateDraftWorkflow workflow = new PrivateDraftWorkflow(b.root);
            CaptureTimePlan time = CaptureTimePlan.create("2026:02:24 00:00:05", "123", 10, "Asia/Singapore", true, null);
            assertThrows(LegacyTimestampQuarantine.Blocked.class, () -> workflow.prepare(b.f.plan, untouched, time, null, "draft",
                "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb", PrivateDraftWorkflow.requiredBytes(b.f.original.length)));
            assertThrows(LegacyTimestampQuarantine.Blocked.class, () -> workflow.reopen(ID, untouched));
            assertThrows(LegacyTimestampQuarantine.Blocked.class, () -> workflow.discard(ID, untouched));
            try (EditJournalStore.OperationGuard operation = b.journals.acquireOperation();
                 EditJournalStore.Guard photo = b.journals.acquire(ID)) {
                assertThrows(LegacyTimestampQuarantine.Blocked.class,
                    () -> PrivateDraftInventory.discard(b.root, ID, operation, photo));
                assertThrows(LegacyTimestampQuarantine.Blocked.class,
                    () -> PrivateDraftInventory.discardResolvedCopies(b.root, ID, operation, photo));
                CommittedHistoryStore history = new CommittedHistoryStore(b.root, b.reviews, b.journals,
                    new VerifiedBackupStore(b.root.resolve("backups")));
                assertThrows(LegacyTimestampQuarantine.Blocked.class, () -> history.record(operation, photo, b.reviews.read(ID)));
                assertThrows(LegacyTimestampQuarantine.Blocked.class, () -> GalleryRefresher.refresh(b.root, operation, photo,
                    InstrumentationRegistry.getInstrumentation().getTargetContext(), b.f.plan, b.f.plan.sha256, b.f.plan.size));
            }
            assertThrows(LegacyTimestampQuarantine.Blocked.class, () -> new CommittedHistoryStore(b.root, b.reviews, b.journals,
                new VerifiedBackupStore(b.root.resolve("backups"))).find(null));
            assertArrayEquals(savedBackup, Files.readAllBytes(backup));
            assertArrayEquals(savedDraft, Files.readAllBytes(draft));
            assertArrayEquals(evidence, Files.readAllBytes(marker));
            assertArrayEquals(b.f.original, Files.readAllBytes(b.one.delegate.file));
            Files.delete(marker); Files.delete(namespace);
            assertEquals(ID, workflow.reopen(ID, b.one).source.id);
        } finally { b.f.clean(); }
    }
    @Test public void timestampEvidencePreservesCommittedAndRestoredBackups() throws Exception {
        BatchFixture b = new BatchFixture();
        try {
            ConfirmedBatchPlanStore.Plan plan = b.batches.readConfirmed(b.batchId);
            assertEquals(SafePhotoWriter.Result.COMMITTED, b.writer.apply(ID, b.one, plan.entries.get(0).reviewToken));
            assertEquals(SafePhotoWriter.Result.COMMITTED, b.writer.apply(b.secondId, b.two, plan.entries.get(1).reviewToken));
            PhotoWriteRecovery.Observation committed = b.recovery.inspect(ID, b.one);
            b.recovery.restore(b.secondId, b.two, b.recovery.inspect(b.secondId, b.two));
            PhotoWriteRecovery.Observation restored = b.recovery.inspect(b.secondId, b.two);
            byte[] editedBytes = Files.readAllBytes(b.one.delegate.file);
            Path firstBackup = b.root.resolve("backups").resolve(ID + ".data");
            Path secondBackup = b.root.resolve("backups").resolve(b.secondId + ".data");
            byte[] firstBytes = Files.readAllBytes(firstBackup), secondBytes = Files.readAllBytes(secondBackup);
            Path namespace = Files.createDirectory(b.root.resolve("timestamp-transactions"));
            Files.write(namespace.resolve("unknown.claim"), new byte[]{1});
            PrivateDraftWorkflow workflow = new PrivateDraftWorkflow(b.root);
            MutablePhotoSource untouchedFirst = observeSourceAccess(b.one, () -> fail("Committed source accessed despite quarantine"));
            MutablePhotoSource untouchedSecond = observeSourceAccess(b.two, () -> fail("Restored source accessed despite quarantine"));
            assertThrows(LegacyTimestampQuarantine.Blocked.class, () -> workflow.cleanupCommitted(ID, untouchedFirst, committed));
            assertThrows(LegacyTimestampQuarantine.Blocked.class, () -> workflow.cleanupResolved(b.secondId, untouchedSecond, restored));
            assertArrayEquals(firstBytes, Files.readAllBytes(firstBackup));
            assertArrayEquals(secondBytes, Files.readAllBytes(secondBackup));
            assertArrayEquals(editedBytes, Files.readAllBytes(b.one.delegate.file));
            assertArrayEquals(b.f.original, Files.readAllBytes(b.two.delegate.file));
        } finally { b.f.clean(); }
    }
    @Test public void writerDoesNotCommitWhenOperationLockChangesDuringWrite() throws Exception {
        BatchFixture b = new BatchFixture();
        try {
            String token = b.batches.readConfirmed(b.batchId).entries.get(0).reviewToken;
            MutablePhotoSource replacing = new MutablePhotoSource() {
                public String uri() { return b.one.uri(); }
                public String name() throws Exception { return b.one.name(); }
                public OriginalBackupPreparer.Hints hints() throws Exception { return b.one.hints(); }
                public OriginalBackupPreparer.Opened openOriginal() throws Exception { return b.one.openOriginal(); }
                public UpdateSession openForUpdate() throws Exception {
                    UpdateSession inner = b.one.openForUpdate();
                    return new UpdateSession() {
                        public long size() throws Exception { return inner.size(); }
                        public InputStream openRead() throws Exception { return inner.openRead(); }
                        public java.io.OutputStream openTruncated() throws Exception { return inner.openTruncated(); }
                        public void sync() throws Exception {
                            inner.sync();
                            replaceDraftOperationLock(b.root, "writer-operation.lock");
                        }
                        public void close() throws IOException { inner.close(); }
                    };
                }
            };
            IOException failure = assertThrows(IOException.class, () -> b.writer.apply(ID, replacing, token));
            assertEquals("Photo operation lock file changed", failure.getMessage());
            PhotoWriteRecovery.Observation observation = b.recovery.inspect(ID, b.one);
            assertEquals(EditJournalStore.State.WRITE_STARTED, observation.state);
            assertTrue(Files.exists(b.root.resolve("backups").resolve(ID + ".data")));
            b.recovery.restore(ID, b.one, observation);
            assertEquals(EditJournalStore.State.RESTORED, b.recovery.inspect(ID, b.one).state);
            assertArrayEquals(b.f.original, Files.readAllBytes(b.one.delegate.file));
        } finally { b.f.clean(); }
    }
    @Test public void timestampEvidenceBlocksBatchPreflightAndLeavesSavedAttempt() throws Exception {
        BatchFixture b = new BatchFixture();
        try {
            ConfirmedBatchPlanStore.Plan plan = b.batches.readConfirmed(b.batchId);
            ConfirmedBatchExecutor.Result cancelled = b.executor.execute(b.batchId, b.resolver(false, false), () -> true, null);
            assertTrue(cancelled.cancelled);
            Path attempt = b.root.resolve("attempts").resolve(b.batchId + ".attempt");
            byte[] attemptBytes = Files.readAllBytes(attempt);
            byte[] evidenceBytes = {1, 2, 3};
            Path evidence = Files.write(Files.createDirectory(b.root.resolve("timestamp-transactions"))
                .resolve("synthetic.partial"), evidenceBytes);
            AtomicInteger resolutions = new AtomicInteger();
            AtomicInteger accesses = new AtomicInteger();
            MutablePhotoSource source = observeSourceAccess(b.one, accesses::incrementAndGet);
            ConfirmedBatchExecutor.Resolver resolver = sourcePlan -> {
                resolutions.incrementAndGet();
                return new ConfirmedBatchExecutor.Resolved(source, sourcePlan.id);
            };

            assertThrows(LegacyTimestampQuarantine.Blocked.class, () -> b.executor.reviewConfirmed(b.batchId, resolver));
            assertThrows(LegacyTimestampQuarantine.Blocked.class, () -> b.executor.execute(b.batchId, resolver, () -> false, null));
            assertEquals(0, resolutions.get());
            assertEquals(0, accesses.get());
            assertArrayEquals(attemptBytes, Files.readAllBytes(attempt));
            assertArrayEquals(evidenceBytes, Files.readAllBytes(evidence));
            assertArrayEquals(b.f.original, Files.readAllBytes(b.one.delegate.file));
            assertArrayEquals(b.f.original, Files.readAllBytes(b.two.delegate.file));
            assertFalse(b.journals.hasEvidence(ID));
            assertFalse(b.journals.hasEvidence(b.secondId));
            BatchOutcomeStore savedOutcomes = new BatchOutcomeStore(b.root.resolve("outcomes"));
            assertNull(savedOutcomes.read(plan, plan.entries.get(0)));
            BatchHistory.Batch history = new BatchHistory(b.batches, b.reviews, b.journals, savedOutcomes).inspect(b.batchId);
            assertEquals(LegacyTimestampQuarantine.Kind.TIMESTAMP_EVIDENCE, history.timestampEvidence);
            assertEquals(BatchHistory.State.NEEDS_REVIEW, history.items.get(0).state);
            assertEquals(BatchHistory.State.NEEDS_REVIEW, history.items.get(1).state);
            org.json.JSONObject report = new org.json.JSONObject(BatchReport.create(history, "2026-11-28T00:00:00Z"));
            assertEquals("TIMESTAMP_EVIDENCE_REQUIRES_REVIEW", report.getString("timestampEvidenceStatus"));
            assertEquals("NEEDS_REVIEW", report.getJSONArray("photos").getJSONObject(0).getString("recordedState"));
        } finally { b.f.clean(); }
    }

    @Test public void timestampEvidenceAppearingDuringBatchPreflightLeavesAttemptStarted() throws Exception {
        BatchFixture b = new BatchFixture();
        try {
            ConfirmedBatchPlanStore.Plan plan = b.batches.readConfirmed(b.batchId);
            Path evidence = b.root.resolve("journals").resolve("synthetic.claim");
            byte[] evidenceBytes = {4, 5, 6};
            AtomicInteger resolutions = new AtomicInteger();
            AtomicInteger accesses = new AtomicInteger();
            MutablePhotoSource source = observeSourceAccess(b.one, accesses::incrementAndGet);
            LegacyTimestampQuarantine.Blocked blocked = assertThrows(LegacyTimestampQuarantine.Blocked.class,
                () -> b.executor.execute(b.batchId, sourcePlan -> {
                    resolutions.incrementAndGet();
                    Files.write(evidence, evidenceBytes);
                    return new ConfirmedBatchExecutor.Resolved(source, sourcePlan.id);
                }, () -> false, null));

            assertEquals(LegacyTimestampQuarantine.Kind.TIMESTAMP_EVIDENCE, blocked.observation.kind);
            assertEquals(1, resolutions.get());
            assertEquals(0, accesses.get());
            assertArrayEquals(evidenceBytes, Files.readAllBytes(evidence));
            BatchAttemptStore.Attempt attempt = new BatchAttemptStore(b.root.resolve("attempts")).read(plan);
            assertEquals(BatchAttemptStore.State.STARTED, attempt.state);
            assertEquals(BatchAttemptStore.Phase.NONE, attempt.phase);
            assertNull(attempt.reason);
            assertFalse(b.journals.hasEvidence(ID));
            assertFalse(b.journals.hasEvidence(b.secondId));
            assertArrayEquals(b.f.original, Files.readAllBytes(b.one.delegate.file));
            assertArrayEquals(b.f.original, Files.readAllBytes(b.two.delegate.file));
        } finally { b.f.clean(); }
    }

    @Test public void timestampEvidenceStopsDispatchAfterFirstBatchPhoto() throws Exception {
        BatchFixture b = new BatchFixture();
        try {
            ConfirmedBatchPlanStore.Plan plan = b.batches.readConfirmed(b.batchId);
            Path attemptFile = b.root.resolve("attempts").resolve(b.batchId + ".attempt");
            Path evidence = b.root.resolve("journals").resolve("synthetic.record");
            byte[] evidenceBytes = {7, 8, 9};
            AtomicInteger secondAccesses = new AtomicInteger();
            AtomicInteger accessesAtFirstCompletion = new AtomicInteger();
            AtomicReference<byte[]> savedAttempt = new AtomicReference<>();
            MutablePhotoSource second = observeSourceAccess(b.two, secondAccesses::incrementAndGet);
            assertThrows(LegacyTimestampQuarantine.Blocked.class, () -> b.executor.execute(b.batchId,
                sourcePlan -> new ConfirmedBatchExecutor.Resolved(sourcePlan.id.equals(ID) ? b.one : second, sourcePlan.id),
                () -> false, (operation, item) -> {
                    assertEquals(ID, item.reviewId);
                    assertEquals(ConfirmedBatchExecutor.Status.COMMITTED, item.status);
                    accessesAtFirstCompletion.set(secondAccesses.get());
                    try {
                        savedAttempt.set(Files.readAllBytes(attemptFile));
                        Files.write(evidence, evidenceBytes);
                    } catch (IOException failure) {
                        throw new AssertionError(failure);
                    }
                }));

            assertTrue(accessesAtFirstCompletion.get() > 0);
            assertEquals(accessesAtFirstCompletion.get(), secondAccesses.get());
            assertArrayEquals(savedAttempt.get(), Files.readAllBytes(attemptFile));
            assertArrayEquals(evidenceBytes, Files.readAllBytes(evidence));
            BatchOutcomeStore outcomes = new BatchOutcomeStore(b.root.resolve("outcomes"));
            assertEquals(BatchOutcomeStore.Status.COMMITTED, outcomes.read(plan, plan.entries.get(0)));
            assertNull(outcomes.read(plan, plan.entries.get(1)));
            assertTrue(b.journals.hasEvidence(ID));
            assertFalse(b.journals.hasEvidence(b.secondId));
            assertArrayEquals(b.f.original, Files.readAllBytes(b.two.delegate.file));
        } finally { b.f.clean(); }
    }

    @Test public void batchDoesNotRecordCompletionAfterItsOperationLockChanges() throws Exception {
        BatchFixture b = new BatchFixture();
        try {
            ConfirmedBatchPlanStore.Plan plan = b.batches.readConfirmed(b.batchId);
            AtomicInteger accessed = new AtomicInteger();
            MutablePhotoSource untouched = observeSourceAccess(b.one, accessed::incrementAndGet);
            IOException failure = assertThrows(IOException.class, () -> b.executor.execute(b.batchId, sourcePlan -> {
                replaceDraftOperationLock(b.root, "batch-preflight-operation.lock");
                return new ConfirmedBatchExecutor.Resolved(untouched, sourcePlan.id);
            }, () -> false, null));
            assertEquals("Photo operation lock file changed", failure.getMessage());
            assertEquals(0, accessed.get());
            assertFalse(b.journals.hasEvidence(ID));
            assertFalse(b.journals.hasEvidence(b.secondId));
            assertArrayEquals(b.f.original, Files.readAllBytes(b.one.delegate.file));
            assertArrayEquals(b.f.original, Files.readAllBytes(b.two.delegate.file));
            BatchAttemptStore.Attempt attempt = new BatchAttemptStore(b.root.resolve("attempts")).read(plan);
            assertEquals(BatchAttemptStore.State.STARTED, attempt.state);
            assertNull(new BatchOutcomeStore(b.root.resolve("outcomes")).read(plan, plan.entries.get(0)));
        } finally { b.f.clean(); }
    }
    @Test public void recoveryRefusesBusyOperationBeforeInspectingOrChangingSources() throws Exception {
        BatchFixture b = new BatchFixture();
        try {
            String token = b.batches.readConfirmed(b.batchId).entries.get(0).reviewToken;
            assertEquals(SafePhotoWriter.Result.COMMITTED, b.writer.apply(ID, b.one, token));
            try (EditJournalStore.OperationGuard operation = b.journals.acquireOperation();
                 EditJournalStore.Guard photo = b.journals.acquire(b.secondId)) {
                b.journals.requireOperation(operation);
                b.journals.append(photo, b.reviews.read(b.secondId), EditJournalStore.State.PREPARED);
            }
            PhotoWriteRecovery.Observation committed = b.recovery.inspect(ID, b.one);
            PhotoWriteRecovery.Observation prepared = b.recovery.inspect(b.secondId, b.two);
            assertEquals(EditJournalStore.State.COMMITTED, committed.state);
            assertEquals(EditJournalStore.State.PREPARED, prepared.state);
            byte[] edited = Files.readAllBytes(b.one.delegate.file);
            MutablePhotoSource untouched = observeSourceAccess(b.one, () -> fail("Recovery accessed source while the operation was busy"));
            EditJournalStore otherStore = new EditJournalStore(b.root.resolve("journals"));
            try (EditJournalStore.OperationGuard held = otherStore.acquireOperation()) {
                assertThrows(IOException.class, () -> b.recovery.inspect(ID, untouched));
                assertThrows(IOException.class, () -> b.recovery.inspect(b.secondId, untouched));
                assertThrows(IOException.class, () -> b.recovery.restore(ID, untouched, committed));
                assertThrows(IOException.class, () -> b.recovery.abortPrepared(b.secondId, untouched, prepared));
                otherStore.requireOperation(held);
            }
            assertEquals(EditJournalStore.State.COMMITTED, b.recovery.inspect(ID, b.one).state);
            assertEquals(EditJournalStore.State.PREPARED, b.recovery.inspect(b.secondId, b.two).state);
            assertArrayEquals(edited, Files.readAllBytes(b.one.delegate.file));
            assertArrayEquals(b.f.original, Files.readAllBytes(b.two.delegate.file));
            b.recovery.restore(ID, b.one, committed);
            b.recovery.abortPrepared(b.secondId, b.two, prepared);
            assertEquals(EditJournalStore.State.RESTORED, b.recovery.inspect(ID, b.one).state);
            assertEquals(EditJournalStore.State.ABORTED, b.recovery.inspect(b.secondId, b.two).state);
            assertArrayEquals(b.f.original, Files.readAllBytes(b.one.delegate.file));
        } finally { b.f.clean(); }
    }
    @Test public void restoreRechecksOperationAfterRecordingIntentAndBeforeTruncating() throws Exception {
        BatchFixture b = new BatchFixture();
        try {
            String token = b.batches.readConfirmed(b.batchId).entries.get(0).reviewToken;
            assertEquals(SafePhotoWriter.Result.COMMITTED, b.writer.apply(ID, b.one, token));
            PhotoWriteRecovery.Observation committed = b.recovery.inspect(ID, b.one);
            byte[] edited = Files.readAllBytes(b.one.delegate.file);
            Path lock = b.root.resolve("journals").resolve("operation.lock");
            Path movedLock = b.root.resolve("moved-restore-lock");
            MutablePhotoSource replacing = new MutablePhotoSource() {
                private int nameChecks;
                public String uri() { return b.one.uri(); }
                public String name() throws Exception {
                    // Restore rechecks the name after it records RESTORE_STARTED.
                    if (++nameChecks == 3) {
                        Files.move(lock, movedLock);
                        Files.createFile(lock);
                    }
                    return b.one.name();
                }
                public OriginalBackupPreparer.Hints hints() throws Exception { return b.one.hints(); }
                public OriginalBackupPreparer.Opened openOriginal() throws Exception { return b.one.openOriginal(); }
                public UpdateSession openForUpdate() throws Exception { return b.one.openForUpdate(); }
            };
            assertThrows(IOException.class, () -> b.recovery.restore(ID, replacing, committed));
            assertTrue(Files.isRegularFile(movedLock));
            assertArrayEquals(edited, Files.readAllBytes(b.one.delegate.file));
            PhotoWriteRecovery.Observation interrupted = b.recovery.inspect(ID, b.one);
            assertEquals(EditJournalStore.State.RESTORE_STARTED, interrupted.state);
            b.recovery.restore(ID, b.one, interrupted);
            assertEquals(EditJournalStore.State.RESTORED, b.recovery.inspect(ID, b.one).state);
            assertArrayEquals(b.f.original, Files.readAllBytes(b.one.delegate.file));
        } finally { b.f.clean(); }
    }
    @Test public void writerRefusesTruncationWhenPhotoLockChangesAfterIntent() throws Exception {
        BatchFixture b = new BatchFixture();
        try {
            String token = b.batches.readConfirmed(b.batchId).entries.get(0).reviewToken;
            MutablePhotoSource replacing = new MutablePhotoSource() {
                int nameChecks;
                public String uri() { return b.one.uri(); }
                public String name() throws Exception {
                    if (++nameChecks == 4) {
                        Path lock = b.root.resolve("journals").resolve(ID + ".lock");
                        Files.move(lock, b.root.resolve("moved-write-photo-lock"));
                        Files.createFile(lock);
                    }
                    return b.one.name();
                }
                public OriginalBackupPreparer.Hints hints() throws Exception { return b.one.hints(); }
                public OriginalBackupPreparer.Opened openOriginal() throws Exception { return b.one.openOriginal(); }
                public UpdateSession openForUpdate() throws Exception { return b.one.openForUpdate(); }
            };
            assertThrows(IOException.class, () -> b.writer.apply(ID, replacing, token));
            assertArrayEquals(b.f.original, Files.readAllBytes(b.one.delegate.file));
            PhotoWriteRecovery.Observation interrupted = b.recovery.inspect(ID, b.one);
            assertEquals(EditJournalStore.State.WRITE_STARTED, interrupted.state);
            b.recovery.restore(ID, b.one, interrupted);
            assertArrayEquals(b.f.original, Files.readAllBytes(b.one.delegate.file));
        } finally { b.f.clean(); }
    }
    @Test public void restoreRefusesTruncationWhenPhotoLockChangesAfterIntent() throws Exception {
        BatchFixture b = new BatchFixture();
        try {
            String token = b.batches.readConfirmed(b.batchId).entries.get(0).reviewToken;
            assertEquals(SafePhotoWriter.Result.COMMITTED, b.writer.apply(ID, b.one, token));
            PhotoWriteRecovery.Observation committed = b.recovery.inspect(ID, b.one);
            byte[] edited = Files.readAllBytes(b.one.delegate.file);
            MutablePhotoSource replacing = new MutablePhotoSource() {
                int nameChecks;
                public String uri() { return b.one.uri(); }
                public String name() throws Exception {
                    if (++nameChecks == 3) {
                        Path lock = b.root.resolve("journals").resolve(ID + ".lock");
                        Files.move(lock, b.root.resolve("moved-photo-lock"));
                        Files.createFile(lock);
                    }
                    return b.one.name();
                }
                public OriginalBackupPreparer.Hints hints() throws Exception { return b.one.hints(); }
                public OriginalBackupPreparer.Opened openOriginal() throws Exception { return b.one.openOriginal(); }
                public UpdateSession openForUpdate() throws Exception { return b.one.openForUpdate(); }
            };
            assertThrows(IOException.class, () -> b.recovery.restore(ID, replacing, committed));
            assertArrayEquals(edited, Files.readAllBytes(b.one.delegate.file));
            PhotoWriteRecovery.Observation interrupted = b.recovery.inspect(ID, b.one);
            assertEquals(EditJournalStore.State.RESTORE_STARTED, interrupted.state);
            b.recovery.restore(ID, b.one, interrupted);
            assertArrayEquals(b.f.original, Files.readAllBytes(b.one.delegate.file));
        } finally { b.f.clean(); }
    }
    @Test public void batchExecutorPreflightsAndResumesAfterCancellation() throws Exception {
        BatchFixture b = new BatchFixture();
        try {
            String anotherBatch = "dddddddddddddddddddddddddddddddd";
            ConfirmedBatchPlanStore.Plan other = b.batches.create(anotherBatch, java.util.Arrays.asList(ID, b.secondId));
            b.batches.confirm(anotherBatch, other.token);
            b.batches.withConfirmed(b.batchId, plan -> {
                assertThrows(IOException.class, () -> b.executor.execute(anotherBatch, b.resolver(false, false), () -> false, null));
                return null;
            });
            ConfirmedBatchExecutor.PreflightStopped duplicate = assertThrows(ConfirmedBatchExecutor.PreflightStopped.class,
                () -> b.executor.execute(b.batchId, b.resolver(false, true), () -> false, null));
            assertEquals(BatchStopReason.DUPLICATE_SOURCE, duplicate.reason); assertEquals(b.secondId, duplicate.reviewId);
            BatchAttemptStore.Attempt duplicateAttempt = new BatchOutcomeStore(b.root.resolve("outcomes")).attempts().read(b.batches.readConfirmed(b.batchId));
            assertEquals(BatchStopReason.DUPLICATE_SOURCE, duplicateAttempt.reason);
            assertArrayEquals(b.f.original, Files.readAllBytes(b.one.delegate.file)); assertArrayEquals(b.f.original, Files.readAllBytes(b.two.delegate.file));
            assertFalse(b.journals.hasEvidence(ID)); assertFalse(b.journals.hasEvidence(b.secondId));
            byte[] changed = b.f.original.clone(); changed[changed.length - 1] ^= 1; Files.write(b.two.delegate.file, changed);
            ConfirmedBatchExecutor.PreflightStopped changedSource = assertThrows(ConfirmedBatchExecutor.PreflightStopped.class,
                () -> b.executor.execute(b.batchId, b.resolver(false, false), () -> false, null));
            assertEquals(BatchStopReason.SOURCE_UNVERIFIED, changedSource.reason); assertEquals(b.secondId, changedSource.reviewId);
            assertArrayEquals(b.f.original, Files.readAllBytes(b.one.delegate.file)); assertFalse(b.journals.hasEvidence(ID));
            Files.write(b.two.delegate.file, b.f.original);
            java.util.concurrent.atomic.AtomicBoolean stop = new java.util.concurrent.atomic.AtomicBoolean();
            MutablePhotoSource untouched = observeSourceAccess(b.two, () -> fail("Nested direct writer accessed source"));
            String secondToken = other.entries.get(1).reviewToken;
            ConfirmedBatchExecutor.Result first = b.executor.execute(b.batchId, b.resolver(false, false), stop::get, (heldOperation, item) -> {
                assertThrows(IOException.class, () -> b.writer.apply(b.secondId, untouched, secondToken));
                stop.set(true);
            });
            assertTrue(first.cancelled); assertEquals(1, first.items.size()); assertEquals(ConfirmedBatchExecutor.Status.COMMITTED, first.items.get(0).status);
            assertEquals(BatchAttemptStore.State.CANCELLED, new BatchOutcomeStore(b.root.resolve("outcomes")).attempts().read(b.batches.readConfirmed(b.batchId)).state);
            assertArrayEquals(b.f.original, Files.readAllBytes(b.two.delegate.file)); assertFalse(b.journals.hasEvidence(b.secondId));
            ConfirmedBatchExecutor.Reopened reopened = b.executor.reviewConfirmed(b.batchId, b.resolver(false, false));
            assertEquals(2, reopened.items.size()); assertTrue(reopened.items.get(0).committed); assertFalse(reopened.items.get(1).committed);
            assertEquals(ID, reopened.items.get(0).review.source.id); assertEquals(b.secondId, reopened.items.get(1).review.source.id);
            assertThrows(IOException.class, () -> b.executor.reviewConfirmed(b.batchId, b.resolver(false, true)));
            byte[] changedAgain = b.f.original.clone(); changedAgain[changedAgain.length - 1] ^= 1; Files.write(b.two.delegate.file, changedAgain);
            assertThrows(IOException.class, () -> b.executor.reviewConfirmed(b.batchId, b.resolver(false, false)));
            assertFalse(b.journals.hasEvidence(b.secondId)); Files.write(b.two.delegate.file, b.f.original);
            ConfirmedBatchPlanStore.Plan confirmed = b.batches.readConfirmed(b.batchId);
            assertThrows(IOException.class, () -> b.batches.confirmOrResume(b.batchId, "0".repeat(64)));
            b.batches.confirmOrResume(b.batchId, confirmed.token);
            BatchOutcomeStore outcomes = new BatchOutcomeStore(b.root.resolve("outcomes"));
            assertEquals(BatchOutcomeStore.Status.COMMITTED, outcomes.read(confirmed, confirmed.entries.get(0)));
            assertNull(outcomes.read(confirmed, confirmed.entries.get(1)));
            Path record = b.root.resolve("outcomes").resolve(b.batchId + "." + ID + ".outcome");
            byte[] saved = Files.readAllBytes(record), damaged = saved.clone(); damaged[damaged.length - 1] ^= 1; Files.write(record, damaged);
            assertThrows(IOException.class, () -> b.executor.execute(b.batchId, b.resolver(false, false), () -> false, null));
            assertFalse(b.journals.hasEvidence(b.secondId)); Files.write(record, saved);
            // A crash after commit but before the result record can be reconstructed from the journal.
            Files.delete(record);
            ConfirmedBatchExecutor.Result resumed = b.executor.execute(b.batchId, b.resolver(false, false), () -> false, null);
            assertEquals(BatchOutcomeStore.Status.COMMITTED, outcomes.read(confirmed, confirmed.entries.get(0)));
            assertEquals(BatchOutcomeStore.Status.COMMITTED, outcomes.read(confirmed, confirmed.entries.get(1)));
            assertThrows(IOException.class, () -> outcomes.record(confirmed, confirmed.entries.get(0), BatchOutcomeStore.Status.NO_CHANGE, DraftPreparationCheck.NONE));
            assertFalse(resumed.cancelled); assertEquals(2, resumed.items.size());
            assertEquals(ConfirmedBatchExecutor.Status.ALREADY_COMMITTED, resumed.items.get(0).status);
            assertEquals(ConfirmedBatchExecutor.Status.COMMITTED, resumed.items.get(1).status);
            assertFalse(java.util.Arrays.equals(b.f.original, Files.readAllBytes(b.one.delegate.file)));
            assertFalse(java.util.Arrays.equals(b.f.original, Files.readAllBytes(b.two.delegate.file)));
        } finally { b.f.clean(); }
    }
    @Test public void batchAttemptRecordSurvivesRestartAndRejectsDamage() throws Exception {
        BatchFixture b = new BatchFixture();
        try {
            ConfirmedBatchPlanStore.Plan plan = b.batches.readConfirmed(b.batchId);
            BatchAttemptStore store = new BatchOutcomeStore(b.root.resolve("outcomes")).attempts();
            assertNull(store.read(plan)); long first = store.begin(plan, DraftPreparationCheck.NONE); assertEquals(1, first);
            BatchAttemptStore.Attempt interrupted = new BatchOutcomeStore(b.root.resolve("outcomes")).attempts().read(plan);
            assertEquals(1, interrupted.number); assertEquals(BatchAttemptStore.State.STARTED, interrupted.state);
            assertEquals(BatchAttemptStore.Phase.NONE, interrupted.phase); assertNull(interrupted.reviewId);
            assertThrows(IllegalArgumentException.class, () -> store.markProcessing(plan, first, "0".repeat(32), DraftPreparationCheck.NONE));
            store.markProcessing(plan, first, b.secondId, DraftPreparationCheck.NONE);
            interrupted = new BatchOutcomeStore(b.root.resolve("outcomes")).attempts().read(plan);
            assertEquals(BatchAttemptStore.Phase.PROCESSING, interrupted.phase); assertEquals(b.secondId, interrupted.reviewId);
            assertThrows(IOException.class, () -> store.finish(plan, first + 1, BatchAttemptStore.State.CANCELLED, DraftPreparationCheck.NONE));
            store.finish(plan, first, BatchAttemptStore.State.CANCELLED, DraftPreparationCheck.NONE);
            assertEquals(BatchAttemptStore.State.CANCELLED, store.read(plan).state);
            long second = store.begin(plan, DraftPreparationCheck.NONE); assertEquals(2, second);
            store.finish(plan, second, BatchAttemptStore.State.NEEDS_RECOVERY, DraftPreparationCheck.NONE);
            assertEquals(BatchAttemptStore.State.NEEDS_RECOVERY, store.read(plan).state);
            Path record = b.root.resolve("attempts").resolve(b.batchId + ".attempt");
            byte[] good = Files.readAllBytes(record), damaged = good.clone(); damaged[damaged.length - 1] ^= 1; Files.write(record, damaged);
            assertThrows(IOException.class, () -> store.read(plan));
            assertThrows(IOException.class, () -> b.executor.execute(b.batchId, b.resolver(false, false), () -> false, null));
            assertArrayEquals(b.f.original, Files.readAllBytes(b.one.delegate.file)); assertArrayEquals(b.f.original, Files.readAllBytes(b.two.delegate.file));
            assertFalse(b.journals.hasEvidence(ID)); assertFalse(b.journals.hasEvidence(b.secondId));
            Files.write(record, good);
        } finally { b.f.clean(); }
    }
    @Test public void batchAttemptReadsVersionOneRecords() throws Exception {
        BatchFixture b = new BatchFixture();
        try {
            ConfirmedBatchPlanStore.Plan plan = b.batches.readConfirmed(b.batchId);
            BatchAttemptStore store = new BatchOutcomeStore(b.root.resolve("outcomes")).attempts();
            java.nio.ByteBuffer body = java.nio.ByteBuffer.allocate(4 + 4 + 32 + 64 + 8 + 4);
            body.putInt(0x504d4254).putInt(1).put(plan.id.getBytes(java.nio.charset.StandardCharsets.US_ASCII))
                .put(plan.token.getBytes(java.nio.charset.StandardCharsets.US_ASCII)).putLong(3).putInt(3);
            byte[] bytes = body.array(); byte[] checksum = java.security.MessageDigest.getInstance("SHA-256").digest(bytes);
            Files.write(b.root.resolve("attempts").resolve(b.batchId + ".attempt"), java.nio.ByteBuffer.allocate(bytes.length + checksum.length).put(bytes).put(checksum).array());
            BatchAttemptStore.Attempt old = store.read(plan);
            assertEquals(3, old.number); assertEquals(BatchAttemptStore.State.CANCELLED, old.state);
            assertEquals(BatchAttemptStore.Phase.NONE, old.phase); assertNull(old.reviewId);
            assertEquals(4, store.begin(plan, DraftPreparationCheck.NONE)); store.markProcessing(plan, 4, ID, DraftPreparationCheck.NONE);
            assertEquals(ID, store.read(plan).reviewId);
        } finally { b.f.clean(); }
    }
    @Test public void batchStopsSafelyWhenWriteAccessIsDenied() throws Exception {
        BatchFixture b = new BatchFixture();
        try {
            ConfirmedBatchExecutor.PreflightStopped unsupported = assertThrows(ConfirmedBatchExecutor.PreflightStopped.class,
                () -> b.executor.execute(b.batchId, plan -> {
                    if (plan.id.equals(b.secondId)) throw new ConfirmedBatchExecutor.UnsupportedSource();
                    return new ConfirmedBatchExecutor.Resolved(b.one, plan.id);
                }, () -> false, null));
            assertEquals(BatchStopReason.UNSUPPORTED_SOURCE, unsupported.reason);
            assertEquals(b.secondId, unsupported.reviewId);
            assertArrayEquals(b.f.original, Files.readAllBytes(b.one.delegate.file));
            assertArrayEquals(b.f.original, Files.readAllBytes(b.two.delegate.file));
            // A provider that refuses write access during preflight must stop the whole batch.
            ConfirmedBatchExecutor.Resolver deniedPreflight = plan -> {
                if (plan.id.equals(b.secondId)) throw new SecurityException("Simulated read-only provider");
                return new ConfirmedBatchExecutor.Resolved(b.one, plan.id);
            };
            ConfirmedBatchExecutor.PreflightStopped denied = assertThrows(ConfirmedBatchExecutor.PreflightStopped.class,
                () -> b.executor.execute(b.batchId, deniedPreflight, () -> false, null));
            assertEquals(BatchStopReason.SOURCE_ACCESS_UNAVAILABLE, denied.reason); assertEquals(b.secondId, denied.reviewId);
            BatchAttemptStore.Attempt failedCheck = new BatchOutcomeStore(b.root.resolve("outcomes")).attempts().read(b.batches.readConfirmed(b.batchId));
            assertEquals(BatchAttemptStore.State.NEEDS_REVIEW, failedCheck.state);
            assertEquals(BatchAttemptStore.Phase.PREFLIGHT, failedCheck.phase); assertEquals(b.secondId, failedCheck.reviewId); assertEquals(BatchStopReason.SOURCE_ACCESS_UNAVAILABLE, failedCheck.reason);
            assertArrayEquals(b.f.original, Files.readAllBytes(b.one.delegate.file));
            assertArrayEquals(b.f.original, Files.readAllBytes(b.two.delegate.file));
            assertFalse(b.journals.hasEvidence(ID)); assertFalse(b.journals.hasEvidence(b.secondId));

            // If access is lost after preflight, an earlier verified commit remains committed;
            // the unmodified second photo retains a PREPARED journal that can be safely closed.
            MutablePhotoSource deniedUpdate = new MutablePhotoSource() {
                public String uri() { return b.two.uri(); }
                public String name() { return b.two.name(); }
                public OriginalBackupPreparer.Hints hints() throws Exception { return b.two.hints(); }
                public OriginalBackupPreparer.Opened openOriginal() throws Exception { return b.two.openOriginal(); }
                public UpdateSession openForUpdate() { throw new SecurityException("Simulated revoked write access"); }
            };
            ConfirmedBatchExecutor.Resolver deniedLater = plan -> new ConfirmedBatchExecutor.Resolved(
                plan.id.equals(ID) ? b.one : deniedUpdate, plan.id);
            ConfirmedBatchExecutor.Result result = b.executor.execute(b.batchId, deniedLater, () -> false, null);
            assertEquals(2, result.items.size());
            assertEquals(ConfirmedBatchExecutor.Status.COMMITTED, result.items.get(0).status);
            assertEquals(ConfirmedBatchExecutor.Status.NEEDS_RECOVERY, result.items.get(1).status);
            assertEquals(BatchStopReason.PROCESSING_FAILED, result.items.get(1).reason);
            BatchAttemptStore.Attempt failedWrite = new BatchOutcomeStore(b.root.resolve("outcomes")).attempts().read(b.batches.readConfirmed(b.batchId));
            assertEquals(BatchAttemptStore.State.NEEDS_RECOVERY, failedWrite.state);
            assertEquals(BatchAttemptStore.Phase.PROCESSING, failedWrite.phase); assertEquals(b.secondId, failedWrite.reviewId); assertEquals(BatchStopReason.PROCESSING_FAILED, failedWrite.reason);
            assertFalse(java.util.Arrays.equals(b.f.original, Files.readAllBytes(b.one.delegate.file)));
            assertArrayEquals(b.f.original, Files.readAllBytes(b.two.delegate.file));
            BackupPlanStore plans = new BackupPlanStore(b.root.resolve("plans"));
            VerifiedBackupStore backups = new VerifiedBackupStore(b.root.resolve("backups"));
            BackupCheckpointStore checkpoints = new BackupCheckpointStore(b.root.resolve("checkpoints"), new BackupPreparation(plans, backups));
            DraftReviewStore reviews = new DraftReviewStore(b.root.resolve("reviews"), b.root.resolve("stages"), plans, checkpoints);
            PhotoWriteRecovery recovery = new PhotoWriteRecovery(reviews, b.journals, backups);
            assertEquals(EditJournalStore.State.PREPARED, recovery.inspect(b.secondId, b.two).state);
            recovery.abortPrepared(b.secondId, b.two, recovery.inspect(b.secondId, b.two));
            assertEquals(EditJournalStore.State.ABORTED, recovery.inspect(b.secondId, b.two).state);
            assertArrayEquals(b.f.original, Files.readAllBytes(b.two.delegate.file));
            recovery.restore(ID, b.one, recovery.inspect(ID, b.one));
            assertArrayEquals(b.f.original, Files.readAllBytes(b.one.delegate.file));
        } finally { b.f.clean(); }
    }
    @Test public void batchHistoryReconstructsResultsAndRecoveryStates() throws Exception {
        BatchFixture b = new BatchFixture();
        try {
            BackupPlanStore plans = new BackupPlanStore(b.root.resolve("plans")); VerifiedBackupStore backups = new VerifiedBackupStore(b.root.resolve("backups"));
            BackupCheckpointStore checkpoints = new BackupCheckpointStore(b.root.resolve("checkpoints"), new BackupPreparation(plans, backups));
            DraftReviewStore reviews = new DraftReviewStore(b.root.resolve("reviews"), b.root.resolve("stages"), plans, checkpoints);
            BatchOutcomeStore outcomes = new BatchOutcomeStore(b.root.resolve("outcomes"));
            BatchHistory history = new BatchHistory(b.batches, reviews, b.journals, outcomes);
            assertEquals(java.util.Collections.singletonList(b.batchId), history.ids());
            BatchHistory.Batch initial = history.inspect(b.batchId);
            assertEquals(BatchHistory.State.PENDING, initial.items.get(0).state); assertEquals(BatchHistory.State.PENDING, initial.items.get(1).state);
            assertEquals("synthetic.jpg", initial.items.get(0).name);
            java.util.concurrent.atomic.AtomicBoolean stop = new java.util.concurrent.atomic.AtomicBoolean();
            b.executor.execute(b.batchId, b.resolver(false, false), stop::get, (heldOperation, item) -> stop.set(true));
            BatchHistory.Batch partial = history.inspect(b.batchId);
            assertEquals(BatchHistory.State.COMMITTED, partial.items.get(0).state); assertEquals(BatchHistory.State.PENDING, partial.items.get(1).state);
            Path outcome = b.root.resolve("outcomes").resolve(b.batchId + "." + ID + ".outcome");
            byte[] good = Files.readAllBytes(outcome), bad = good.clone(); bad[bad.length - 1] ^= 1; Files.write(outcome, bad);
            assertEquals(BatchHistory.State.NEEDS_REVIEW, history.inspect(b.batchId).items.get(0).state);
            Files.delete(outcome);
            assertEquals(BatchHistory.State.COMMITTED_RESULT_MISSING, history.inspect(b.batchId).items.get(0).state);
            Files.write(outcome, good);
            PhotoWriteRecovery recovery = new PhotoWriteRecovery(reviews, b.journals, backups);
            recovery.restore(ID, b.one, recovery.inspect(ID, b.one));
            assertEquals(BatchHistory.State.RESTORED, history.inspect(b.batchId).items.get(0).state);
            new PrivateDraftWorkflow(b.root).cleanupResolved(ID, b.one, recovery.inspect(ID, b.one));
            assertEquals(BatchHistory.State.CLEANED, history.inspect(b.batchId).items.get(0).state);
            assertEquals(BatchHistory.State.PENDING, history.inspect(b.batchId).items.get(1).state);
            assertArrayEquals(b.f.original, Files.readAllBytes(b.one.delegate.file));
            assertArrayEquals(b.f.original, Files.readAllBytes(b.two.delegate.file));
        } finally { b.f.clean(); }
    }
    @Test public void committedHistoryRequiresVerifiedCommitAndSurvivesBackupRemoval() throws Exception {
        BatchFixture b = new BatchFixture();
        try {
            BackupPlanStore plans = new BackupPlanStore(b.root.resolve("plans")); VerifiedBackupStore backups = new VerifiedBackupStore(b.root.resolve("backups"));
            BackupCheckpointStore checkpoints = new BackupCheckpointStore(b.root.resolve("checkpoints"), new BackupPreparation(plans, backups));
            DraftReviewStore reviews = new DraftReviewStore(b.root.resolve("reviews"), b.root.resolve("stages"), plans, checkpoints);
            CommittedHistoryStore history = new CommittedHistoryStore(b.root, reviews, b.journals, backups);
            assertTrue(history.find(null).isEmpty());
            try (EditJournalStore.OperationGuard operation = b.journals.acquireOperation();
                 EditJournalStore.Guard guard = b.journals.acquire(ID)) {
                PreparedDraftReview uncommitted = reviews.read(ID);
                assertThrows(IOException.class, () -> history.record(operation, guard, uncommitted));
            }
            String coded;
            try (InputStream in = new ByteArrayInputStream(b.f.original)) { coded = JpegFingerprint.hash(in).split(" ", 2)[0]; }
            ConfirmedBatchExecutor.Result result = b.executor.execute(b.batchId, b.resolver(false, false), () -> false, null);
            assertEquals(2, result.items.size()); assertEquals(ConfirmedBatchExecutor.Status.COMMITTED, result.items.get(0).status);
            java.util.List<CommittedHistoryStore.Entry> candidates = history.find(coded);
            assertEquals(2, candidates.size());
            CommittedHistoryStore.Entry first = candidates.stream().filter(item -> ID.equals(item.id)).findFirst().orElseThrow();
            assertEquals("2026:02:24 00:00:05", first.originalCaptureTime); assertEquals("123", first.originalSubseconds);
            assertEquals("synthetic.jpg", first.originalFileName); assertEquals("bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb", first.initialJobId);
            assertNull(first.originalOffset); assertTrue(history.find("0".repeat(64)).isEmpty());
            PhotoWriteRecovery recovery = new PhotoWriteRecovery(reviews, b.journals, backups);
            new PrivateDraftWorkflow(b.root).cleanupCommitted(ID, b.one, recovery.inspect(ID, b.one));
            assertFalse(backups.hasData(ID)); assertEquals(2, new CommittedHistoryStore(b.root, reviews, b.journals, backups).find(coded).size());
            Path record = b.root.resolve("committed-history").resolve(ID + ".history"); byte[] valid = Files.readAllBytes(record), damaged = valid.clone();
            damaged[damaged.length - 1] ^= 1; Files.write(record, damaged);
            assertThrows(IOException.class, () -> history.find(coded)); Files.write(record, valid);
            assertEquals(2, history.find(coded).size());
        } finally { b.f.clean(); }
    }
    @Test public void committedHistorySyncsNewAndExistingIndexBeforeReturning() throws Exception {
        BatchFixture b = new BatchFixture();
        try {
            PreparedDraftReview review = b.reviews.read(ID);
            assertEquals(SafePhotoWriter.Result.COMMITTED, b.writer.apply(ID, b.one, SafePhotoWriter.confirmationToken(review)));
            VerifiedBackupStore backups = new VerifiedBackupStore(b.root.resolve("backups"));
            Path index = b.root.resolve("committed-history").resolve(ID + ".history");
            IOException failure = new IOException("Injected history directory sync failure");
            AtomicInteger syncs = new AtomicInteger();
            CommittedHistoryStore failing = CommittedHistoryStore.withDirectorySyncProbeForTest(b.root, b.reviews, b.journals, backups, () -> {
                assertTrue(Files.isRegularFile(index));
                assertTrue(backups.hasData(ID));
                syncs.incrementAndGet();
                throw failure;
            });

            try (EditJournalStore.OperationGuard operation = b.journals.acquireOperation();
                 EditJournalStore.Guard guard = b.journals.acquire(ID)) {
                assertFalse(Files.exists(index));
                assertSame(failure, assertThrows(IOException.class, () -> failing.record(operation, guard, review)));
                byte[] published = Files.readAllBytes(index);
                assertEquals(1, syncs.get());

                android.system.Os.chmod(index.toString(), 0400);
                try {
                    assertThrows(IOException.class, () -> failing.record(operation, guard, review));
                    assertEquals(1, syncs.get());
                } finally {
                    android.system.Os.chmod(index.toString(), 0600);
                }

                assertSame(failure, assertThrows(IOException.class, () -> failing.record(operation, guard, review)));
                assertEquals(2, syncs.get());
                assertArrayEquals(published, Files.readAllBytes(index));
                assertTrue(backups.hasData(ID));
                assertEquals(EditJournalStore.State.COMMITTED, b.journals.read(guard, review).last());

                Path directory = index.getParent();
                Path detached = b.root.resolve("detached-history");
                CommittedHistoryStore replacing = CommittedHistoryStore.withDirectorySyncProbeForTest(b.root, b.reviews, b.journals, backups, () -> {
                    Files.move(directory, detached);
                    Files.createDirectory(directory);
                    Files.copy(detached.resolve(index.getFileName()), index);
                });
                assertThrows(IOException.class, () -> replacing.record(operation, guard, review));
                assertArrayEquals(published, Files.readAllBytes(index));
                assertTrue(backups.hasData(ID));
                Files.delete(index);
                Files.delete(directory);
                Files.move(detached, directory);

                new CommittedHistoryStore(b.root, b.reviews, b.journals, backups).record(operation, guard, review);
                assertArrayEquals(published, Files.readAllBytes(index));
            }
        } finally { b.f.clean(); }
    }

    @Test public void committedCleanupResumeKeepsCopiesUntilExistingHistoryCanBeSynced() throws Exception {
        BatchFixture b = new BatchFixture();
        try {
            PreparedDraftReview review = b.reviews.read(ID);
            assertEquals(SafePhotoWriter.Result.COMMITTED, b.writer.apply(ID, b.one, SafePhotoWriter.confirmationToken(review)));
            VerifiedBackupStore backups = new VerifiedBackupStore(b.root.resolve("backups"));
            CommittedHistoryStore history = new CommittedHistoryStore(b.root, b.reviews, b.journals, backups);
            Path index = b.root.resolve("committed-history").resolve(ID + ".history");
            try (EditJournalStore.OperationGuard operation = b.journals.acquireOperation();
                 EditJournalStore.Guard guard = b.journals.acquire(ID)) {
                history.record(operation, guard, review);
                b.journals.append(operation, guard, review, EditJournalStore.State.COMMITTED_CLEANUP_STARTED);
            }

            byte[] valid = Files.readAllBytes(index);
            PrivateDraftWorkflow workflow = new PrivateDraftWorkflow(b.root);
            PhotoWriteRecovery.Observation confirmed = b.recovery.inspect(ID, b.one);
            assertEquals(EditJournalStore.State.COMMITTED_CLEANUP_STARTED, confirmed.state);

            Files.delete(index);
            assertThrows(IOException.class, () -> workflow.cleanupCommitted(ID, b.one, confirmed));
            assertFalse(Files.exists(index));
            assertTrue(review.matchesPrivateCopies());

            byte[] corrupt = valid.clone();
            corrupt[corrupt.length - 1] ^= 1;
            Files.write(index, corrupt);
            assertThrows(IOException.class, () -> workflow.cleanupCommitted(ID, b.one, confirmed));
            assertArrayEquals(corrupt, Files.readAllBytes(index));
            assertTrue(review.matchesPrivateCopies());

            Files.write(index, valid);
            android.system.Os.chmod(index.toString(), 0400);
            try {
                assertThrows(IOException.class, () -> workflow.cleanupCommitted(ID, b.one, confirmed));
                assertTrue(review.matchesPrivateCopies());
                assertEquals(EditJournalStore.State.COMMITTED_CLEANUP_STARTED, b.recovery.inspect(ID, b.one).state);
            } finally {
                android.system.Os.chmod(index.toString(), 0600);
            }

            workflow.cleanupCommitted(ID, b.one, confirmed);
            assertFalse(backups.hasData(ID));
            assertEquals(EditJournalStore.State.COMMITTED_CLEANED, b.recovery.inspect(ID, b.one).state);
            assertEquals(1, history.find(null).size());
        } finally { b.f.clean(); }
    }

    @Test public void batchReportIncludesVerifiedPlansAndSurvivesBackupRemoval() throws Exception {
        BatchFixture b = new BatchFixture();
        try {
            BackupPlanStore plans = new BackupPlanStore(b.root.resolve("plans")); VerifiedBackupStore backups = new VerifiedBackupStore(b.root.resolve("backups"));
            BackupCheckpointStore checkpoints = new BackupCheckpointStore(b.root.resolve("checkpoints"), new BackupPreparation(plans, backups));
            DraftReviewStore reviews = new DraftReviewStore(b.root.resolve("reviews"), b.root.resolve("stages"), plans, checkpoints);
            BatchHistory history = new BatchHistory(b.batches, reviews, b.journals, new BatchOutcomeStore(b.root.resolve("outcomes")));
            java.util.concurrent.atomic.AtomicBoolean stop = new java.util.concurrent.atomic.AtomicBoolean();
            b.executor.execute(b.batchId, b.resolver(false, false), stop::get, (heldOperation, item) -> stop.set(true));
            String encoded = BatchReport.create(history.inspect(b.batchId), "2026-11-26T00:00:00Z");
            org.json.JSONObject report = new org.json.JSONObject(encoded);
            assertEquals("photo-metadata-editor-batch-report", report.getString("format")); assertEquals(1, report.getInt("version"));
            assertEquals("CANCELLED", report.getJSONObject("lastAttempt").getString("state"));
            org.json.JSONObject first = report.getJSONArray("photos").getJSONObject(0), second = report.getJSONArray("photos").getJSONObject(1);
            assertEquals("synthetic.jpg", first.getString("fileName")); assertEquals("COMMITTED", first.getString("recordedState"));
            assertEquals("2026:02:24 00:00:05", first.getJSONObject("plannedTime").getString("originalCameraTime"));
            assertEquals("2026:02:23 23:59:55", first.getJSONObject("plannedTime").getString("correctedCaptureTime"));
            assertEquals("Asia/Singapore", first.getJSONObject("plannedTime").getString("timezone"));
            assertEquals("first", first.getJSONObject("plannedDescription").getString("value"));
            assertEquals("keep", first.getJSONObject("plannedLocation").getString("action"));
            assertEquals("PENDING", second.getString("recordedState")); assertFalse(encoded.contains("content://"));
            PhotoWriteRecovery recovery = new PhotoWriteRecovery(reviews, b.journals, backups);
            new PrivateDraftWorkflow(b.root).cleanupCommitted(ID, b.one, recovery.inspect(ID, b.one));
            report = new org.json.JSONObject(BatchReport.create(history.inspect(b.batchId), "2026-11-26T00:00:01Z"));
            first = report.getJSONArray("photos").getJSONObject(0);
            assertEquals("EDITED_BACKUP_REMOVED", first.getString("recordedState")); assertTrue(first.getBoolean("planAvailable"));
            assertEquals("first", first.getJSONObject("plannedDescription").getString("value"));
            Path reviewFile = b.root.resolve("reviews").resolve(b.secondId + ".review"); byte[] original = Files.readAllBytes(reviewFile);
            byte[] damaged = original.clone(); damaged[damaged.length - 1] ^= 1; Files.write(reviewFile, damaged);
            report = new org.json.JSONObject(BatchReport.create(history.inspect(b.batchId), "2026-11-26T00:00:02Z"));
            second = report.getJSONArray("photos").getJSONObject(1);
            assertEquals("NEEDS_REVIEW", second.getString("recordedState")); assertFalse(second.getBoolean("planAvailable"));
            assertFalse(second.has("plannedTime")); Files.write(reviewFile, original);
        } finally { b.f.clean(); }
    }
    @Test public void unreadableBatchAttemptKeepsVerifiedPhotoHistoryAndBlocksRetry() throws Exception {
        BatchFixture b = new BatchFixture();
        try {
            ConfirmedBatchExecutor.Resolver cannotOpen = source -> { throw new AssertionError("Retry accessed a provider"); };
            android.content.Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
            AndroidBatchWorkflow workflow = new AndroidBatchWorkflow(context, b.root, cannotOpen);
            Path attempts = b.root.resolve("attempts");
            assertFalse(Files.exists(attempts));
            BatchHistory.Batch initial = workflow.history().inspect(b.batchId);
            assertFalse(initial.attemptUnavailable);
            assertNull(initial.attempt);
            assertFalse(Files.exists(attempts));

            java.util.concurrent.atomic.AtomicBoolean stop = new java.util.concurrent.atomic.AtomicBoolean();
            b.executor.execute(b.batchId, b.resolver(false, false), stop::get, (operation, item) -> stop.set(true));
            Path record = attempts.resolve(b.batchId + ".attempt");
            byte[] corrupt = Files.readAllBytes(record);
            corrupt[corrupt.length - 1] ^= 1;
            Files.write(record, corrupt);

            assertUnreadableAttemptReport(workflow.history().inspect(b.batchId));
            assertThrows(IOException.class, () -> workflow.reopenConfirmed(b.batchId));
            assertThrows(IOException.class, () -> workflow.execute(b.batchId, () -> false, null));
            assertArrayEquals(corrupt, Files.readAllBytes(record));

            Path retained = Files.move(attempts, b.root.resolve("attempts-evidence"));
            byte[] blocker = {1};
            Files.write(attempts, blocker);
            AndroidBatchWorkflow reopened = new AndroidBatchWorkflow(context, b.root, cannotOpen);
            assertUnreadableAttemptReport(reopened.history().inspect(b.batchId));
            assertThrows(IOException.class, () -> reopened.reopenConfirmed(b.batchId));
            assertThrows(IOException.class, () -> reopened.execute(b.batchId, () -> false, null));
            assertArrayEquals(blocker, Files.readAllBytes(attempts));
            assertArrayEquals(corrupt, Files.readAllBytes(retained.resolve(record.getFileName())));
            assertArrayEquals(b.f.original, Files.readAllBytes(b.two.delegate.file));
        } finally { b.f.clean(); }
    }

    private static void assertUnreadableAttemptReport(BatchHistory.Batch saved) throws Exception {
        assertTrue(saved.attemptUnavailable);
        assertNull(saved.attempt);
        assertEquals(BatchHistory.State.COMMITTED, saved.items.get(0).state);
        assertEquals(BatchHistory.State.PENDING, saved.items.get(1).state);
        org.json.JSONObject report = new org.json.JSONObject(BatchReport.create(saved, "2026-11-26T00:00:00Z"));
        assertEquals("UNAVAILABLE", report.getString("attemptRecordStatus"));
        assertFalse(report.has("lastAttempt"));
        org.json.JSONArray photos = report.getJSONArray("photos");
        assertEquals("COMMITTED", photos.getJSONObject(0).getString("recordedState"));
        assertEquals("PENDING", photos.getJSONObject(1).getString("recordedState"));
        assertTrue(photos.getJSONObject(0).getBoolean("planAvailable"));
        assertTrue(photos.getJSONObject(1).getBoolean("planAvailable"));
    }

    @Test public void batchHistoryPreservesCancellationAndRejectsInvalidConfirmation() throws Exception {
        BatchFixture b = new BatchFixture();
        try {
            BatchHistory history = new AndroidBatchWorkflow(
                InstrumentationRegistry.getInstrumentation().getTargetContext(), b.root).history();
            Files.write(b.root.resolve("attempts"), new byte[]{1});
            Thread.currentThread().interrupt();
            try { assertThrows(InterruptedException.class, () -> history.inspect(b.batchId)); }
            finally { Thread.interrupted(); }

            Files.write(b.root.resolve("batches").resolve(b.batchId + ".confirmed"), new byte[]{1});
            assertThrows(IOException.class, () -> history.inspect(b.batchId));
        } finally { b.f.clean(); }
    }

    @Test public void batchReportPreservesUnicodeCoordinatesAndWarnings() throws Exception {
        BatchFixture b = new BatchFixture();
        try {
            BackupPlanStore plans = new BackupPlanStore(b.root.resolve("plans")); VerifiedBackupStore backups = new VerifiedBackupStore(b.root.resolve("backups"));
            BackupCheckpointStore checkpoints = new BackupCheckpointStore(b.root.resolve("checkpoints"), new BackupPreparation(plans, backups));
            DraftReviewStore reviews = new DraftReviewStore(b.root.resolve("reviews"), b.root.resolve("stages"), plans, checkpoints);
            PreparedDraftReview saved = reviews.read(ID);
            PreparedDraftReview reviewed = PreparedDraftReview.restore(saved.source, saved.time, new GpsDraft(-12.345678, 145.5), "珊瑚礁 🐠", saved.jobId,
                saved.stagedSize, saved.stagedSha256, StagedDescriptionVerifier.Status.MATCHES_DRAFT_WITH_WARNINGS,
                java.util.Collections.singletonList("optional-field"), b.root.resolve("stages"), checkpoints);
            BatchHistory.Item item = new BatchHistory.Item(ID, "synthetic.jpg", BatchHistory.State.COMMITTED, reviewed);
            BatchHistory.Batch batch = new BatchHistory.Batch(b.batchId, java.util.Collections.singletonList(item), null);
            org.json.JSONObject photo = new org.json.JSONObject(BatchReport.create(batch, "2026-11-26T00:00:00Z")).getJSONArray("photos").getJSONObject(0);
            assertEquals("珊瑚礁 🐠", photo.getJSONObject("plannedDescription").getString("value"));
            assertEquals("replace", photo.getJSONObject("plannedLocation").getString("action"));
            assertEquals(-12.345678, photo.getJSONObject("plannedLocation").getDouble("latitude"), 0.0000001);
            assertEquals(145.5, photo.getJSONObject("plannedLocation").getDouble("longitude"), 0.0000001);
            assertEquals("optional-field", photo.getJSONArray("warnings").getString(0));
        } finally { b.f.clean(); }
    }
    @Test public void batchReportRefusesOversizedContentBeforeSaving() throws Exception {
        BatchFixture b = new BatchFixture();
        try {
            BackupPlanStore plans = new BackupPlanStore(b.root.resolve("plans")); VerifiedBackupStore backups = new VerifiedBackupStore(b.root.resolve("backups"));
            BackupCheckpointStore checkpoints = new BackupCheckpointStore(b.root.resolve("checkpoints"), new BackupPreparation(plans, backups));
            DraftReviewStore reviews = new DraftReviewStore(b.root.resolve("reviews"), b.root.resolve("stages"), plans, checkpoints);
            PreparedDraftReview saved = reviews.read(ID);
            PreparedDraftReview oversized = PreparedDraftReview.restore(saved.source, saved.time, saved.gps, "x".repeat(BatchReport.MAX_BYTES), saved.jobId,
                saved.stagedSize, saved.stagedSha256, saved.status, saved.warnings, b.root.resolve("stages"), checkpoints);
            BatchHistory.Item item = new BatchHistory.Item(ID, "synthetic.jpg", BatchHistory.State.PENDING, oversized);
            BatchHistory.Batch batch = new BatchHistory.Batch(b.batchId, java.util.Collections.singletonList(item), null);
            assertThrows(IOException.class, () -> BatchReport.create(batch, "2026-11-26T00:00:00Z"));
        } finally { b.f.clean(); }
    }
    @Test public void batchHistoryDistinguishesEditedBackupRemoval() throws Exception {
        BatchFixture b = new BatchFixture();
        try {
            BackupPlanStore plans = new BackupPlanStore(b.root.resolve("plans")); VerifiedBackupStore backups = new VerifiedBackupStore(b.root.resolve("backups"));
            BackupCheckpointStore checkpoints = new BackupCheckpointStore(b.root.resolve("checkpoints"), new BackupPreparation(plans, backups));
            DraftReviewStore reviews = new DraftReviewStore(b.root.resolve("reviews"), b.root.resolve("stages"), plans, checkpoints);
            BatchHistory history = new BatchHistory(b.batches, reviews, b.journals, new BatchOutcomeStore(b.root.resolve("outcomes")));
            java.util.concurrent.atomic.AtomicBoolean stop = new java.util.concurrent.atomic.AtomicBoolean();
            b.executor.execute(b.batchId, b.resolver(false, false), stop::get, (heldOperation, item) -> stop.set(true));
            byte[] edited = Files.readAllBytes(b.one.delegate.file); PreparedDraftReview review = reviews.read(ID);
            try (EditJournalStore.OperationGuard operation = b.journals.acquireOperation();
                 EditJournalStore.Guard guard = b.journals.acquire(ID)) {
                b.journals.append(guard, review, EditJournalStore.State.COMMITTED_CLEANUP_STARTED);
                PrivateDraftInventory.discardResolvedCopies(b.root, ID, operation, guard);
            }
            assertEquals(BatchHistory.State.EDITED_CLEANUP_INTERRUPTED, history.inspect(b.batchId).items.get(0).state);
            PhotoWriteRecovery recovery = new PhotoWriteRecovery(reviews, b.journals, backups);
            new PrivateDraftWorkflow(b.root).cleanupCommitted(ID, b.one, recovery.inspect(ID, b.one));
            assertEquals(BatchHistory.State.EDITED_BACKUP_REMOVED, history.inspect(b.batchId).items.get(0).state);
            assertArrayEquals(edited, Files.readAllBytes(b.one.delegate.file));
            assertArrayEquals(b.f.original, Files.readAllBytes(b.two.delegate.file));
        } finally { b.f.clean(); }
    }
    @Test public void batchCancellationWaitsForCurrentPhotoToFinish() throws Exception {
        BatchFixture b = new BatchFixture();
        java.util.concurrent.CountDownLatch writing = new java.util.concurrent.CountDownLatch(1), resume = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.atomic.AtomicBoolean stop = new java.util.concurrent.atomic.AtomicBoolean();
        java.util.concurrent.atomic.AtomicReference<ConfirmedBatchExecutor.Result> result = new java.util.concurrent.atomic.AtomicReference<>();
        java.util.concurrent.atomic.AtomicReference<Throwable> failure = new java.util.concurrent.atomic.AtomicReference<>();
        MutablePhotoSource blocked = new MutablePhotoSource() {
            public String uri() { return b.one.uri(); }
            public String name() { return b.one.name(); }
            public OriginalBackupPreparer.Hints hints() throws Exception { return b.one.hints(); }
            public OriginalBackupPreparer.Opened openOriginal() throws Exception { return b.one.openOriginal(); }
            public UpdateSession openForUpdate() throws Exception {
                UpdateSession inner = b.one.openForUpdate();
                return new UpdateSession() {
                    public long size() throws Exception { return inner.size(); }
                    public InputStream openRead() throws Exception { return inner.openRead(); }
                    public java.io.OutputStream openTruncated() throws Exception {
                        return new java.io.FilterOutputStream(inner.openTruncated()) {
                            @Override public void write(byte[] bytes, int offset, int length) throws IOException {
                                writing.countDown();
                                try { if (!resume.await(20, java.util.concurrent.TimeUnit.SECONDS)) throw new IOException("Synthetic writer timed out"); }
                                catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); throw new IOException("Synthetic writer interrupted", interrupted); }
                                out.write(bytes, offset, length);
                            }
                        };
                    }
                    public void sync() throws Exception { inner.sync(); }
                    public void close() throws IOException { inner.close(); }
                };
            }
        };
        Thread worker = new Thread(() -> {
            try { result.set(b.executor.execute(b.batchId, plan -> new ConfirmedBatchExecutor.Resolved(plan.id.equals(ID) ? blocked : b.two, plan.id), stop::get, null)); }
            catch (Throwable caught) { failure.set(caught); }
        });
        try {
            worker.start(); assertTrue("Writer did not start", writing.await(20, java.util.concurrent.TimeUnit.SECONDS));
            stop.set(true); resume.countDown(); worker.join(30000);
            assertFalse("Writer did not finish", worker.isAlive()); assertNull(String.valueOf(failure.get()), failure.get());
            assertNotNull(result.get()); assertTrue(result.get().cancelled); assertEquals(1, result.get().items.size());
            assertEquals(ConfirmedBatchExecutor.Status.COMMITTED, result.get().items.get(0).status);
            assertFalse(java.util.Arrays.equals(b.f.original, Files.readAllBytes(b.one.delegate.file)));
            assertArrayEquals(b.f.original, Files.readAllBytes(b.two.delegate.file)); assertFalse(b.journals.hasEvidence(b.secondId));
        } finally {
            resume.countDown(); worker.join(30000);
            if (!worker.isAlive()) b.f.clean();
        }
    }
    @Test public void batchLockExcludesRestorationAndPrivateCleanupAcrossDrafts() throws Exception {
        BatchFixture b = new BatchFixture();
        try {
            BackupPlanStore plans = new BackupPlanStore(b.root.resolve("plans")); VerifiedBackupStore backups = new VerifiedBackupStore(b.root.resolve("backups"));
            BackupCheckpointStore checkpoints = new BackupCheckpointStore(b.root.resolve("checkpoints"), new BackupPreparation(plans, backups));
            DraftReviewStore reviews = new DraftReviewStore(b.root.resolve("reviews"), b.root.resolve("stages"), plans, checkpoints);
            PhotoWriteRecovery recovery = new PhotoWriteRecovery(reviews, b.journals, backups);
            PrivateDraftWorkflow workflow = new PrivateDraftWorkflow(b.root);
            PhotoWriteRecovery.Observation committed = new PhotoWriteRecovery.Observation(EditJournalStore.State.COMMITTED, b.f.original.length, b.f.plan.sha256);
            PhotoWriteRecovery.Observation restored = new PhotoWriteRecovery.Observation(EditJournalStore.State.RESTORED, b.f.original.length, b.f.plan.sha256);
            b.batches.withConfirmed(b.batchId, plan -> {
                assertThrows(IOException.class, () -> recovery.restore(ID, b.one, committed));
                assertThrows(IOException.class, () -> recovery.abortPrepared(b.secondId, b.two, new PhotoWriteRecovery.Observation(EditJournalStore.State.PREPARED, b.f.original.length, b.f.plan.sha256)));
                assertThrows(IOException.class, () -> workflow.discard(b.secondId, b.two));
                assertThrows(IOException.class, () -> workflow.cleanupResolved(ID, b.one, restored));
                return null;
            });
            assertArrayEquals(b.f.original, Files.readAllBytes(b.one.delegate.file));
            assertArrayEquals(b.f.original, Files.readAllBytes(b.two.delegate.file));
            assertTrue(backups.hasData(ID)); assertTrue(backups.hasData(b.secondId));
            // Once the batch lock is released, an unrelated unstarted draft can be removed safely.
            workflow.discard(b.secondId, b.two);
            assertFalse(backups.hasData(b.secondId));
        } finally { b.f.clean(); }
    }
    @Test public void batchExecutorPersistsAConfirmedNoChangeOutcome() throws Exception {
        Fixture f = new Fixture(false, true, false, false, true);
        try {
            Path root = f.root.resolve("batch-no-change"); FileSource source = new FileSource(f.root.resolve("synthetic.jpg"), false);
            PrivateDraftWorkflow workflow = new PrivateDraftWorkflow(root);
            CaptureTimePlan time = CaptureTimePlan.create("2026:02:24 00:00:05", "123", 0, "Asia/Singapore", true, null);
            PreparedDraftReview review = workflow.prepare(f.plan, source, time, new GpsDraft(1.25, 103.75), "old", "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb", PrivateDraftWorkflow.requiredBytes(f.original.length));
            assertEquals(StagedDescriptionVerifier.Status.NO_CHANGE, review.status);
            BackupPlanStore plans = new BackupPlanStore(root.resolve("plans")); VerifiedBackupStore backups = new VerifiedBackupStore(root.resolve("backups"));
            BackupCheckpointStore checkpoints = new BackupCheckpointStore(root.resolve("checkpoints"), new BackupPreparation(plans, backups));
            DraftReviewStore reviews = new DraftReviewStore(root.resolve("reviews"), root.resolve("stages"), plans, checkpoints);
            EditJournalStore journals = new EditJournalStore(root.resolve("journals"));
            ConfirmedBatchPlanStore batches = new ConfirmedBatchPlanStore(root.resolve("batches"), reviews, journals);
            BatchOutcomeStore outcomes = new BatchOutcomeStore(root.resolve("outcomes"));
            String id = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa";
            ConfirmedBatchPlanStore.Plan plan = batches.create(id, java.util.Collections.singletonList(ID)); batches.confirm(id, plan.token);
            ConfirmedBatchExecutor executor = new ConfirmedBatchExecutor(batches, reviews, journals, new SafePhotoWriter(root.resolve("stages"), reviews, journals), outcomes, new CommittedHistoryStore(root, reviews, journals, backups));
            ConfirmedBatchExecutor.Result result = executor.execute(id, ignored -> new ConfirmedBatchExecutor.Resolved(source, "file-one"), () -> false, null);
            assertEquals(ConfirmedBatchExecutor.Status.NO_CHANGE, result.items.get(0).status);
            assertEquals(BatchOutcomeStore.Status.NO_CHANGE, new BatchOutcomeStore(root.resolve("outcomes")).read(plan, plan.entries.get(0)));
            assertFalse(journals.hasEvidence(ID)); assertArrayEquals(f.original, Files.readAllBytes(source.file));
            assertEquals(ConfirmedBatchExecutor.Status.NO_CHANGE, executor.execute(id, ignored -> new ConfirmedBatchExecutor.Resolved(source, "file-one"), () -> false, null).items.get(0).status);
            String failedBatch = "cccccccccccccccccccccccccccccccc";
            ConfirmedBatchPlanStore.Plan failedPlan = batches.create(failedBatch, java.util.Collections.singletonList(ID));
            batches.confirm(failedBatch, failedPlan.token);
            MutablePhotoSource failingOutcome = new MutablePhotoSource() {
                int opens;
                public String uri() { return source.uri(); }
                public String name() { return source.name(); }
                public OriginalBackupPreparer.Hints hints() throws Exception { return source.hints(); }
                public OriginalBackupPreparer.Opened openOriginal() throws Exception {
                    if (++opens == 2) Files.write(root.resolve("outcomes").resolve(failedBatch + "." + ID + ".outcome"), new byte[]{1});
                    return source.openOriginal();
                }
                public UpdateSession openForUpdate() throws Exception { return source.openForUpdate(); }
            };
            ConfirmedBatchExecutor.Result failed = executor.execute(failedBatch,
                ignored -> new ConfirmedBatchExecutor.Resolved(failingOutcome, "file-one"), () -> false, null);
            assertEquals(ConfirmedBatchExecutor.Status.NEEDS_REVIEW, failed.items.get(0).status);
            assertEquals(BatchStopReason.RESULT_RECORD_UNVERIFIED, failed.items.get(0).reason);
            assertEquals(BatchStopReason.RESULT_RECORD_UNVERIFIED, outcomes.attempts().read(failedPlan).reason);
            assertFalse(journals.hasEvidence(ID)); assertArrayEquals(f.original, Files.readAllBytes(source.file));
        } finally { f.clean(); }
    }
    @Test public void batchExecutorStopsAfterAWriteFailureAndRequiresRecovery() throws Exception {
        BatchFixture b = new BatchFixture();
        try {
            ConfirmedBatchExecutor.Result result = b.executor.execute(b.batchId, b.resolver(true, false), () -> false, null);
            assertFalse(result.cancelled); assertEquals(2, result.items.size());
            assertEquals(ConfirmedBatchExecutor.Status.COMMITTED, result.items.get(0).status);
            assertEquals(ConfirmedBatchExecutor.Status.NEEDS_RECOVERY, result.items.get(1).status);
            assertTrue(b.journals.hasEvidence(b.secondId));
            assertThrows(IOException.class, () -> b.executor.execute(b.batchId, b.resolver(false, false), () -> false, null));
            BackupPlanStore plans = new BackupPlanStore(b.root.resolve("plans")); VerifiedBackupStore backups = new VerifiedBackupStore(b.root.resolve("backups"));
            BackupCheckpointStore checkpoints = new BackupCheckpointStore(b.root.resolve("checkpoints"), new BackupPreparation(plans, backups));
            DraftReviewStore reviews = new DraftReviewStore(b.root.resolve("reviews"), b.root.resolve("stages"), plans, checkpoints);
            PhotoWriteRecovery recovery = new PhotoWriteRecovery(reviews, b.journals, backups);
            recovery.restore(b.secondId, b.two, recovery.inspect(b.secondId, b.two));
            assertArrayEquals(b.f.original, Files.readAllBytes(b.two.delegate.file));
        } finally { b.f.clean(); }
    }
    @Test public void batchConfirmationBindsOrderedDraftsAndRejectsChanges() throws Exception {
        Fixture f = new Fixture(false, true, false);
        try {
            Path root = f.root.resolve("batch-review");
            PrivateDraftWorkflow workflow = new PrivateDraftWorkflow(root);
            CaptureTimePlan time = CaptureTimePlan.create("2026:02:24 00:00:05", "123", 10, "Asia/Singapore", true, null);
            PreparedDraftReview first = workflow.prepare(f.plan, new Source(f.original), time, null, "珊瑚", "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb", PrivateDraftWorkflow.requiredBytes(f.original.length));
            String secondId = "fedcba9876543210fedcba9876543210", duplicateId = "11111111111111111111111111111111";
            String secondUri = "content://example/second";
            BackupPlanStore.Plan secondPlan = new BackupPlanStore.Plan(secondId, secondUri, "second.jpg", f.original.length, 42, f.plan.sha256);
            Source secondSource = new Source(f.original) { public String uri() { return secondUri; } public String name() { return "second.jpg"; } };
            PreparedDraftReview second = workflow.prepare(secondPlan, secondSource, time, null, "珊瑚", "cccccccccccccccccccccccccccccccc", PrivateDraftWorkflow.requiredBytes(f.original.length));
            BackupPlanStore.Plan duplicatePlan = new BackupPlanStore.Plan(duplicateId, URI, "synthetic.jpg", f.original.length, 42, f.plan.sha256);
            workflow.prepare(duplicatePlan, new Source(f.original), time, null, "珊瑚", "dddddddddddddddddddddddddddddddd", PrivateDraftWorkflow.requiredBytes(f.original.length));
            BackupPlanStore sourcePlans = new BackupPlanStore(root.resolve("plans")); VerifiedBackupStore backups = new VerifiedBackupStore(root.resolve("backups"));
            BackupCheckpointStore checkpoints = new BackupCheckpointStore(root.resolve("checkpoints"), new BackupPreparation(sourcePlans, backups));
            DraftReviewStore reviews = new DraftReviewStore(root.resolve("reviews"), root.resolve("stages"), sourcePlans, checkpoints);
            EditJournalStore journals = new EditJournalStore(root.resolve("journals"));
            Path batches = root.resolve("batch-plans"); ConfirmedBatchPlanStore store = new ConfirmedBatchPlanStore(batches, reviews, journals);
            String batch = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa", duplicateBatch = "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb";
            assertThrows(IllegalArgumentException.class, () -> store.create(duplicateBatch, java.util.Collections.nCopies(257, ID)));
            String interruptedBatch = "eeeeeeeeeeeeeeeeeeeeeeeeeeeeeeee";
            Path interrupted = batches.resolve(interruptedBatch + ".batch.33333333333333333333333333333333.partial");
            Files.write(interrupted, new byte[]{1, 2, 3});
            assertThrows(IOException.class, () -> store.create(interruptedBatch, java.util.Collections.singletonList(ID)));
            assertThrows(IOException.class, () -> store.readConfirmed(interruptedBatch));
            assertArrayEquals(new byte[]{1, 2, 3}, Files.readAllBytes(interrupted));
            assertThrows(IllegalArgumentException.class, () -> store.create(duplicateBatch, java.util.Arrays.asList(ID, ID)));
            assertThrows(IOException.class, () -> store.create(duplicateBatch, java.util.Arrays.asList(ID, duplicateId)));
            assertFalse(Files.exists(batches.resolve(duplicateBatch + ".batch")));
            ConfirmedBatchPlanStore.Plan plan = store.create(batch, java.util.Arrays.asList(secondId, ID));
            assertEquals(2, plan.entries.size()); assertEquals(secondId, plan.entries.get(0).reviewId); assertEquals(ID, plan.entries.get(1).reviewId);
            assertEquals(SafePhotoWriter.confirmationToken(second), plan.entries.get(0).reviewToken);
            assertEquals(SafePhotoWriter.confirmationToken(first), plan.entries.get(1).reviewToken);
            assertThrows(IOException.class, () -> store.readConfirmed(batch));
            Path partial = batches.resolve(batch + ".confirmed.22222222222222222222222222222222.partial");
            Files.write(partial, new byte[]{1, 2, 3});
            assertThrows(IOException.class, () -> store.readConfirmed(batch));
            assertThrows(IOException.class, () -> store.confirm(batch, "0".repeat(64)));
            Path secondDraft = root.resolve("stages").resolve(secondId + ".description.jpg");
            byte[] draft = Files.readAllBytes(secondDraft), damaged = draft.clone(); damaged[damaged.length - 1] ^= 1; Files.write(secondDraft, damaged);
            assertThrows(IOException.class, () -> store.confirm(batch, plan.token));
            assertFalse(Files.exists(batches.resolve(batch + ".confirmed"))); Files.write(secondDraft, draft);
            store.confirm(batch, plan.token);
            assertEquals(plan.token, store.readConfirmed(batch).token);
            assertThrows(java.nio.file.FileAlreadyExistsException.class, () -> store.confirm(batch, plan.token));
            Path savedPlan = batches.resolve(batch + ".batch"), savedConfirm = batches.resolve(batch + ".confirmed");
            byte[] planBytes = Files.readAllBytes(savedPlan); Files.delete(savedPlan);
            assertThrows(IOException.class, () -> store.create(batch, java.util.Arrays.asList(secondId, ID)));
            Files.write(savedPlan, planBytes);
            byte[] confirmation = Files.readAllBytes(savedConfirm), badConfirmation = confirmation.clone(); badConfirmation[badConfirmation.length - 1] ^= 1;
            Files.write(savedConfirm, badConfirmation); assertThrows(IOException.class, () -> store.readConfirmed(batch)); Files.write(savedConfirm, confirmation);
            byte[] badPlan = planBytes.clone(); badPlan[badPlan.length - 1] ^= 1; Files.write(savedPlan, badPlan);
            assertThrows(IOException.class, () -> store.readConfirmed(batch)); Files.write(savedPlan, planBytes);
            String busyBatch = "cccccccccccccccccccccccccccccccc";
            try (EditJournalStore.Guard guard = journals.acquire(secondId)) {
                assertThrows(IOException.class, () -> store.create(busyBatch, java.util.Arrays.asList(ID, secondId)));
            }
            assertFalse(Files.exists(batches.resolve(busyBatch + ".batch")));
            ConfirmedBatchPlanStore.Plan pending = store.create(busyBatch, java.util.Arrays.asList(ID, secondId));
            try (EditJournalStore.Guard guard = journals.acquire(secondId)) { journals.append(guard, second, EditJournalStore.State.PREPARED); }
            assertThrows(IOException.class, () -> store.confirm(busyBatch, pending.token));
            assertFalse(Files.exists(batches.resolve(busyBatch + ".confirmed")));
            assertArrayEquals(f.original, Files.readAllBytes(f.root.resolve("synthetic.jpg")));
        } finally { f.clean(); }
    }
    @Test public void committedBackupCleanupRequiresVerifiedEditedPhoto() throws Exception {
        Fixture f = new Fixture(false, true, false);
        try {
            Path root = f.root.resolve("committed-cleanup"); PrivateDraftWorkflow workflow = new PrivateDraftWorkflow(root);
            FileSource source = new FileSource(f.root.resolve("synthetic.jpg"), false);
            CaptureTimePlan time = CaptureTimePlan.create("2026:02:24 00:00:05", "123", 10, "Asia/Singapore", true, null);
            PreparedDraftReview review = workflow.prepare(f.plan, source, time, null, "珊瑚", "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb", PrivateDraftWorkflow.requiredBytes(f.original.length));
            BackupPlanStore plans = new BackupPlanStore(root.resolve("plans")); VerifiedBackupStore backups = new VerifiedBackupStore(root.resolve("backups"));
            BackupCheckpointStore checkpoints = new BackupCheckpointStore(root.resolve("checkpoints"), new BackupPreparation(plans, backups));
            DraftReviewStore reviews = new DraftReviewStore(root.resolve("reviews"), root.resolve("stages"), plans, checkpoints);
            EditJournalStore journals = new EditJournalStore(root.resolve("journals")); PhotoWriteRecovery recovery = new PhotoWriteRecovery(reviews, journals, backups);
            assertEquals(SafePhotoWriter.Result.COMMITTED, new SafePhotoWriter(root.resolve("stages"), reviews, journals).apply(ID, source, SafePhotoWriter.confirmationToken(review)));
            PhotoWriteRecovery.Observation checked = recovery.inspect(ID, source);
            byte[] edited = Files.readAllBytes(source.file), changed = edited.clone(); changed[changed.length - 1] ^= 1; Files.write(source.file, changed);
            assertThrows(IOException.class, () -> workflow.cleanupCommitted(ID, source, checked)); assertTrue(backups.hasData(ID));
            Files.write(source.file, edited);
            Path backup = root.resolve("backups").resolve(ID + ".data"); byte[] savedBackup = Files.readAllBytes(backup);
            Files.write(backup, new byte[]{1, 2, 3});
            assertThrows(IOException.class, () -> workflow.cleanupCommitted(ID, source, checked)); assertTrue(backups.hasData(ID)); Files.write(backup, savedBackup);
            PhotoWriteRecovery.Observation stale = new PhotoWriteRecovery.Observation(EditJournalStore.State.COMMITTED, checked.size, "0".repeat(64));
            assertThrows(IOException.class, () -> workflow.cleanupCommitted(ID, source, stale)); assertTrue(backups.hasData(ID));
            workflow.cleanupCommitted(ID, source, checked);
            assertFalse(backups.hasData(ID)); assertFalse(backups.hasRecord(ID));
            assertArrayEquals(edited, Files.readAllBytes(source.file));
            assertEquals(EditJournalStore.State.COMMITTED_CLEANED, recovery.inspect(ID, source).state);
            assertThrows(IOException.class, () -> recovery.restore(ID, source, recovery.inspect(ID, source)));
            assertTrue(Files.exists(root.resolve("plans").resolve(ID + ".plan")));
            assertTrue(Files.exists(root.resolve("reviews").resolve(ID + ".review")));
        } finally { f.clean(); }
    }
    @Test public void committedCleanupResumesOnlyWhenEditedBytesStillMatch() throws Exception {
        Fixture f = new Fixture(false, true, false);
        try {
            Path root = f.root.resolve("committed-cleanup-interrupted"); PrivateDraftWorkflow workflow = new PrivateDraftWorkflow(root);
            FileSource source = new FileSource(f.root.resolve("synthetic.jpg"), false);
            CaptureTimePlan time = CaptureTimePlan.create("2026:02:24 00:00:05", "123", 10, "Asia/Singapore", true, null);
            PreparedDraftReview review = workflow.prepare(f.plan, source, time, null, "珊瑚", "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb", PrivateDraftWorkflow.requiredBytes(f.original.length));
            BackupPlanStore plans = new BackupPlanStore(root.resolve("plans")); VerifiedBackupStore backups = new VerifiedBackupStore(root.resolve("backups"));
            BackupCheckpointStore checkpoints = new BackupCheckpointStore(root.resolve("checkpoints"), new BackupPreparation(plans, backups));
            DraftReviewStore reviews = new DraftReviewStore(root.resolve("reviews"), root.resolve("stages"), plans, checkpoints);
            EditJournalStore journals = new EditJournalStore(root.resolve("journals")); PhotoWriteRecovery recovery = new PhotoWriteRecovery(reviews, journals, backups);
            assertEquals(SafePhotoWriter.Result.COMMITTED, new SafePhotoWriter(root.resolve("stages"), reviews, journals).apply(ID, source, SafePhotoWriter.confirmationToken(review)));
            byte[] edited = Files.readAllBytes(source.file);
            try (EditJournalStore.OperationGuard operation = journals.acquireOperation();
                 EditJournalStore.Guard guard = journals.acquire(ID)) {
                new CommittedHistoryStore(root, reviews, journals, backups).record(operation, guard, review);
                journals.append(guard, review, EditJournalStore.State.COMMITTED_CLEANUP_STARTED);
                PrivateDraftInventory.discardResolvedCopies(root, ID, operation, guard);
            }
            assertFalse(backups.hasData(ID));
            PhotoWriteRecovery.Observation interrupted = recovery.inspect(ID, source);
            assertEquals(EditJournalStore.State.COMMITTED_CLEANUP_STARTED, interrupted.state);
            byte[] changed = edited.clone(); changed[changed.length - 1] ^= 1; Files.write(source.file, changed);
            assertThrows(IOException.class, () -> workflow.cleanupCommitted(ID, source, interrupted));
            assertEquals(EditJournalStore.State.COMMITTED_CLEANUP_STARTED, recovery.inspect(ID, source).state);
            Files.write(source.file, edited); workflow.cleanupCommitted(ID, source, recovery.inspect(ID, source));
            assertEquals(EditJournalStore.State.COMMITTED_CLEANED, recovery.inspect(ID, source).state);
            assertArrayEquals(edited, Files.readAllBytes(source.file));
        } finally { f.clean(); }
    }
    @Test public void restoredBackupCleanupRequiresTheOriginalAndRetainsARecord() throws Exception {
        Fixture f = new Fixture(false, true, false);
        try {
            Path root = f.root.resolve("resolved-cleanup");
            PrivateDraftWorkflow workflow = new PrivateDraftWorkflow(root);
            FileSource source = new FileSource(f.root.resolve("synthetic.jpg"), false);
            CaptureTimePlan time = CaptureTimePlan.create("2026:02:24 00:00:05", "123", 10, "Asia/Singapore", true, null);
            PreparedDraftReview review = workflow.prepare(f.plan, source, time, null, "珊瑚", "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb", PrivateDraftWorkflow.requiredBytes(f.original.length));
            BackupPlanStore plans = new BackupPlanStore(root.resolve("plans"));
            VerifiedBackupStore backups = new VerifiedBackupStore(root.resolve("backups"));
            BackupCheckpointStore checkpoints = new BackupCheckpointStore(root.resolve("checkpoints"), new BackupPreparation(plans, backups));
            DraftReviewStore reviews = new DraftReviewStore(root.resolve("reviews"), root.resolve("stages"), plans, checkpoints);
            EditJournalStore journals = new EditJournalStore(root.resolve("journals"));
            PhotoWriteRecovery recovery = new PhotoWriteRecovery(reviews, journals, backups);
            assertEquals(SafePhotoWriter.Result.COMMITTED, new SafePhotoWriter(root.resolve("stages"), reviews, journals).apply(ID, source, SafePhotoWriter.confirmationToken(review)));
            assertThrows(IOException.class, () -> workflow.cleanupResolved(ID, source, recovery.inspect(ID, source)));
            assertTrue(backups.hasData(ID));
            recovery.restore(ID, source, recovery.inspect(ID, source));
            PhotoWriteRecovery.Observation checked = recovery.inspect(ID, source);
            Path backup = root.resolve("backups").resolve(ID + ".data");
            byte[] savedBackup = Files.readAllBytes(backup); Files.write(backup, new byte[]{5, 6, 7});
            assertThrows(IOException.class, () -> workflow.cleanupResolved(ID, source, checked));
            assertTrue(backups.hasData(ID)); Files.write(backup, savedBackup);
            byte[] changed = f.original.clone(); changed[changed.length - 1] ^= 1; Files.write(source.file, changed);
            assertThrows(IOException.class, () -> workflow.cleanupResolved(ID, source, checked));
            assertTrue(backups.hasData(ID));
            Files.write(source.file, f.original);
            String neighbor = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa";
            Path other = root.resolve("backups").resolve(neighbor + ".data"); Files.write(other, new byte[]{7, 8, 9});
            OriginalBackupPreparer.Source changedHint = new OriginalBackupPreparer.Source() {
                public String uri() { return source.uri(); }
                public String name() { return source.name(); }
                public OriginalBackupPreparer.Hints hints() throws Exception { return new OriginalBackupPreparer.Hints(Files.size(source.file), 999); }
                public OriginalBackupPreparer.Opened openOriginal() throws Exception { return source.openOriginal(); }
            };
            workflow.cleanupResolved(ID, changedHint, recovery.inspect(ID, source));
            assertFalse(backups.hasData(ID)); assertFalse(backups.hasRecord(ID));
            assertFalse(Files.exists(root.resolve("stages").resolve(ID + ".description.jpg")));
            assertArrayEquals(new byte[]{7, 8, 9}, Files.readAllBytes(other));
            assertTrue(Files.exists(root.resolve("plans").resolve(ID + ".plan")));
            assertTrue(Files.exists(root.resolve("reviews").resolve(ID + ".review")));
            assertEquals(EditJournalStore.State.CLEANED, recovery.inspect(ID, source).state);
            assertArrayEquals(f.original, Files.readAllBytes(source.file));
            assertThrows(IOException.class, () -> recovery.restore(ID, source, recovery.inspect(ID, source)));
        } finally { f.clean(); }
    }
    @Test public void interruptedCleanupResumesOnlyAfterOriginalIsRechecked() throws Exception {
        Fixture f = new Fixture(false, true, false);
        try {
            Path root = f.root.resolve("resume-cleanup");
            PrivateDraftWorkflow workflow = new PrivateDraftWorkflow(root);
            FileSource source = new FileSource(f.root.resolve("synthetic.jpg"), false);
            CaptureTimePlan time = CaptureTimePlan.create("2026:02:24 00:00:05", "123", 10, "Asia/Singapore", true, null);
            PreparedDraftReview review = workflow.prepare(f.plan, source, time, null, "珊瑚", "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb", PrivateDraftWorkflow.requiredBytes(f.original.length));
            BackupPlanStore plans = new BackupPlanStore(root.resolve("plans")); VerifiedBackupStore backups = new VerifiedBackupStore(root.resolve("backups"));
            BackupCheckpointStore checkpoints = new BackupCheckpointStore(root.resolve("checkpoints"), new BackupPreparation(plans, backups));
            DraftReviewStore reviews = new DraftReviewStore(root.resolve("reviews"), root.resolve("stages"), plans, checkpoints);
            EditJournalStore journals = new EditJournalStore(root.resolve("journals"));
            PhotoWriteRecovery recovery = new PhotoWriteRecovery(reviews, journals, backups);
            try (EditJournalStore.Guard guard = journals.acquire(ID)) {
                journals.append(guard, review, EditJournalStore.State.PREPARED);
                journals.append(guard, review, EditJournalStore.State.ABORTED);
                journals.append(guard, review, EditJournalStore.State.CLEANUP_STARTED);
            }
            Files.delete(root.resolve("backups").resolve(ID + ".data"));
            PhotoWriteRecovery.Observation checked = recovery.inspect(ID, source);
            assertEquals(EditJournalStore.State.CLEANUP_STARTED, checked.state);
            byte[] changed = f.original.clone(); changed[changed.length - 1] ^= 1; Files.write(source.file, changed);
            assertThrows(IOException.class, () -> workflow.cleanupResolved(ID, source, checked));
            assertTrue(backups.hasRecord(ID));
            Files.write(source.file, f.original);
            workflow.cleanupResolved(ID, source, recovery.inspect(ID, source));
            assertEquals(EditJournalStore.State.CLEANED, recovery.inspect(ID, source).state);
            assertFalse(backups.hasRecord(ID));
            assertArrayEquals(f.original, Files.readAllBytes(source.file));
        } finally { f.clean(); }
    }
    @Test public void failedWriteRetainsBackupAndRecoverableJournal() throws Exception {
        Fixture f = new Fixture(false, true, false);
        try {
            Path root = f.root.resolve("writer");
            PrivateDraftWorkflow workflow = new PrivateDraftWorkflow(root);
            FileSource source = new FileSource(f.root.resolve("synthetic.jpg"), true);
            CaptureTimePlan time = CaptureTimePlan.create("2026:02:24 00:00:05", "123", 10, "Asia/Singapore", true, null);
            PreparedDraftReview review = workflow.prepare(f.plan, source, time, null, "珊瑚",
                "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb", PrivateDraftWorkflow.requiredBytes(f.original.length));
            BackupPlanStore plans = new BackupPlanStore(root.resolve("plans"));
            BackupPreparation prep = new BackupPreparation(plans, new VerifiedBackupStore(root.resolve("backups")));
            BackupCheckpointStore checkpoints = new BackupCheckpointStore(root.resolve("checkpoints"), prep);
            DraftReviewStore reviews = new DraftReviewStore(root.resolve("reviews"), root.resolve("stages"), plans, checkpoints);
            EditJournalStore journal = new EditJournalStore(root.resolve("journals"));
            SafePhotoWriter writer = new SafePhotoWriter(root.resolve("stages"), reviews, journal);
            assertThrows(IOException.class, () -> writer.apply(ID, source, SafePhotoWriter.confirmationToken(review)));
            try (EditJournalStore.Guard guard = journal.acquire(ID)) {
                assertEquals(EditJournalStore.State.WRITE_STARTED, journal.read(guard, review).last());
            }
            assertArrayEquals(f.original, Files.readAllBytes(root.resolve("backups").resolve(ID + ".data")));
            assertThrows(IOException.class, () -> workflow.discard(ID, source));
            PhotoWriteRecovery recovery = new PhotoWriteRecovery(reviews, journal, new VerifiedBackupStore(root.resolve("backups")));
            Files.delete(root.resolve("stages").resolve(ID + ".description.jpg"));
            assertThrows(IOException.class, () -> reviews.read(ID));
            Path backup = root.resolve("backups").resolve(ID + ".data");
            Files.write(backup, new byte[]{7, 8, 9});
            assertThrows(IOException.class, () -> recovery.inspect(ID, source));
            Files.write(backup, f.original);
            PhotoWriteRecovery.Observation first = recovery.inspect(ID, source);
            assertEquals(EditJournalStore.State.WRITE_STARTED, first.state);
            byte[] changed = new byte[]{4, 5, 6};
            Files.write(source.file, changed);
            FileSource working = new FileSource(source.file, false);
            assertThrows(IOException.class, () -> recovery.restore(ID, working, first));
            assertArrayEquals(changed, Files.readAllBytes(source.file));
            PhotoWriteRecovery.Observation next = recovery.inspect(ID, working);
            assertThrows(IOException.class, () -> recovery.restore(ID, source, next));
            PhotoWriteRecovery.Observation interrupted = recovery.inspect(ID, working);
            assertEquals(EditJournalStore.State.RESTORE_STARTED, interrupted.state);
            recovery.restore(ID, working, interrupted);
            assertArrayEquals(f.original, Files.readAllBytes(source.file));
            assertEquals(EditJournalStore.State.RESTORED, recovery.inspect(ID, working).state);
        } finally { f.clean(); }
    }
}
