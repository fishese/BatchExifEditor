package cc.fishese.photometadataeditor;

import android.graphics.Bitmap;
import androidx.exifinterface.media.ExifInterface;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.Map;
import org.junit.Test;
import org.junit.runner.RunWith;
import static org.junit.Assert.*;

/** App-private synthetic JPEGs; no content resolver or shared source is opened. */
@RunWith(AndroidJUnit4.class)
public class GpsReplacementPolicyInstrumentedTest {
    private static final String ID = "0123456789abcdef0123456789abcdef";
    private static final GpsDraft REPLACEMENT = new GpsDraft(-12.5, 130.25);

    @Test public void replacesAnExistingZeroFixAndPreservesAltitudeAndFixTime() throws Exception {
        try (Fixture fixture = new Fixture(true, true)) {
            assertArrayEquals(new double[]{0, 0}, new ExifInterface(fixture.source.toString()).getLatLong(), 0);
            ExifTagInventory.Inventory before = inventory(fixture.source);
            StagedDescriptionVerifier.Result result = fixture.staging.prepare(fixture.plan, "caption", null, REPLACEMENT);
            assertEquals(result.reason, StagedDescriptionVerifier.Status.MATCHES_DRAFT, result.status);
            assertTrue(REPLACEMENT.matches(new ExifInterface(fixture.staged().toString())));
            ExifTagInventory.Inventory after = inventory(fixture.staged());
            for (String key : new String[]{"GPS:0005", "GPS:0006", "GPS:0007", "GPS:001d"}) {
                assertNotNull(key, before.tags.get(key));
                assertTrue(key, before.tags.get(key).same(after.tags.get(key)));
            }
            assertArrayEquals(fixture.original, Files.readAllBytes(fixture.source));
        }
    }

    @Test public void gpsKeepPreservesExtraFixDetailsDuringDescriptionEditing() throws Exception {
        try (Fixture fixture = new Fixture(true, true)) {
            ExifTagInventory.Inventory before = inventory(fixture.source);
            StagedDescriptionVerifier.Result result = fixture.staging.prepare(fixture.plan, "caption", null, null);
            assertEquals(result.reason, StagedDescriptionVerifier.Status.MATCHES_DRAFT, result.status);
            ExifTagInventory.Inventory after = inventory(fixture.staged());
            for (Map.Entry<String, ExifTagInventory.Tag> entry : before.tags.entrySet())
                if (entry.getKey().startsWith("GPS:"))
                    assertTrue(entry.getKey(), entry.getValue().same(after.tags.get(entry.getKey())));
            assertArrayEquals(fixture.original, Files.readAllBytes(fixture.source));
        }
    }

    @Test public void replacementPreservesCameraDirectionAndVersion() throws Exception {
        try (Fixture fixture = new Fixture(false, false)) {
            ExifTagInventory.Inventory before = inventory(fixture.source);
            StagedDescriptionVerifier.Result result = fixture.staging.prepare(fixture.plan, null, null, REPLACEMENT);
            assertEquals(result.reason, StagedDescriptionVerifier.Status.MATCHES_DRAFT, result.status);
            assertTrue(REPLACEMENT.matches(new ExifInterface(fixture.staged().toString())));
            ExifTagInventory.Inventory after = inventory(fixture.staged());
            for (String key : new String[]{"GPS:0000", "GPS:0010", "GPS:0011"}) {
                assertNotNull(key, before.tags.get(key));
                assertTrue(key, before.tags.get(key).same(after.tags.get(key)));
            }
            assertArrayEquals(fixture.original, Files.readAllBytes(fixture.source));
        }
    }

    @Test public void independentVerifierRejectsChangesOutsideTheCoordinateFields() throws Exception {
        try (Fixture fixture = new Fixture(true, true)) {
            Files.createDirectories(fixture.stages);
            Path before = Files.write(fixture.stages.resolve("original.jpg"), fixture.original);
            Path after = Files.write(fixture.stages.resolve("changed.jpg"), fixture.original);
            ExifInterface editor = new ExifInterface(after.toString());
            editor.setLatLong(REPLACEMENT.latitude, REPLACEMENT.longitude);
            editor.setAltitude(50);
            editor.saveAttributes();
            StagedDescriptionVerifier.Result result = StagedDescriptionVerifier.verify(fixture.stages, before, after,
                null, null, REPLACEMENT);
            assertEquals(StagedDescriptionVerifier.Status.REQUIRES_REVIEW, result.status);
            assertTrue(result.reason, result.reason.contains("GPS:0006"));
            assertArrayEquals(fixture.original, Files.readAllBytes(fixture.source));
        }
    }

    @Test public void permitsAndPreservesXmpFixDetailsInElementAndAttributeForms() throws Exception {
        for (boolean attribute : new boolean[]{false, true}) {
            String packet = xmp(attribute
                ? " e:GPSLatitude='1,15N' e:GPSLongitude='103,45E' e:GPSAltitude='25/1'"
                : "", attribute ? "" : "<e:GPSLatitude>1,15N</e:GPSLatitude><e:GPSLongitude>103,45E</e:GPSLongitude><e:GPSAltitude>25/1</e:GPSAltitude>");
            try (Fixture fixture = new Fixture(false, false, packet)) {
                fixture.assertGpsReplacedWithPreservedXmp();
            }
        }
    }

    @Test public void permitsAndPreservesXmpIptcCountryAndSublocationInBothForms() throws Exception {
        for (String name : new String[]{"CountryCode", "Location"}) {
            for (boolean attribute : new boolean[]{false, true}) {
                String packet = xmp(attribute ? " i:" + name + "='SGP'" : "",
                    attribute ? "" : "<i:" + name + ">SGP</i:" + name + ">");
                try (Fixture fixture = new Fixture(false, false, packet)) {
                    fixture.assertGpsReplacedWithPreservedXmp();
                }
            }
        }
    }

    @Test public void gpsKeepPreservesXmpFixDetailsAndIptcCountryDuringDescriptionEdit() throws Exception {
        String packet = xmp(" e:GPSAltitude='25/1' e:GPSTimeStamp='2024-05-01T12:34:56Z' i:CountryCode='SGP'", "");
        try (Fixture fixture = new Fixture(false, false, packet)) {
            StagedDescriptionVerifier.Result result = fixture.staging.prepare(fixture.plan, "caption", null, null);
            assertEquals(result.reason, StagedDescriptionVerifier.Status.MATCHES_DRAFT, result.status);
            String before = XmpDescriptionReader.decode(new ExifInterface(fixture.source.toString()).getAttributeBytes(ExifInterface.TAG_XMP));
            String after = XmpDescriptionReader.decode(new ExifInterface(fixture.staged().toString()).getAttributeBytes(ExifInterface.TAG_XMP));
            XmpDescriptionDraft.verify(before, after, true, "caption");
            assertArrayEquals(fixture.original, Files.readAllBytes(fixture.source));
        }
    }

    @Test public void preservesXmpAndIptcLocationAndKeywordsDuringCombinedEdit() throws Exception {
        byte[] app13 = iptc(90, "Old city", 25, "keyword");
        String packet = xmp(" e:GPSLatitude='1,15N'", "<e:GPSLongitude>103,45E</e:GPSLongitude>");
        try (Fixture fixture = new Fixture(false, false, packet, app13)) {
            CaptureTimePlan time = CaptureTimePlan.create("2026:02:24 00:00:05", null, 10, "Asia/Singapore", true, null);
            StagedDescriptionVerifier.Result result = fixture.staging.prepare(fixture.plan, "caption", time, REPLACEMENT,
                "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb");
            assertEquals(result.reason, StagedDescriptionVerifier.Status.MATCHES_DRAFT, result.status);
            ExifInterface staged = new ExifInterface(fixture.staged().toString());
            assertTrue(REPLACEMENT.matches(staged));
            assertEquals(time.corrected, staged.getAttribute(ExifInterface.TAG_DATETIME_ORIGINAL));
            String stagedXmp = XmpDescriptionReader.decode(staged.getAttributeBytes(ExifInterface.TAG_XMP));
            assertEquals("caption", XmpDescriptionReader.inspect(stagedXmp, "header checked").value);
            assertTrue(stagedXmp.contains("e:GPSLatitude=\"1,15N\""));
            assertTrue(stagedXmp.contains("<e:GPSLongitude>103,45E</e:GPSLongitude>"));
            try (InputStream before = Files.newInputStream(fixture.source); InputStream after = Files.newInputStream(fixture.staged())) {
                java.util.List<String> parts = JpegSegmentInventory.inspect(before);
                assertTrue(parts.stream().anyMatch(segment -> segment.startsWith("237:")));
                assertEquals(parts, JpegSegmentInventory.inspect(after));
            }
            fixture.assertSourceAndBackupUnchanged();
        }
    }

    @Test public void gpsOverrideStillBlocksCompetingIptcCaptionAndTimeWhenEditingThoseFields() throws Exception {
        try (Fixture fixture = new Fixture(false, false, null, iptc(120, "old caption", 90, "Old city"))) {
            IOException blocked = assertThrows(IOException.class,
                () -> fixture.staging.prepare(fixture.plan, "caption", null, REPLACEMENT));
            assertEquals("IPTC caption requires review", blocked.getMessage());
            fixture.assertOriginalCopies();
        }
        try (Fixture fixture = new Fixture(false, false, null, iptc(55, "20240501", 90, "Old city"))) {
            CaptureTimePlan time = CaptureTimePlan.create("2026:02:24 00:00:05", null, 10, "Asia/Singapore", true, null);
            IOException blocked = assertThrows(IOException.class,
                () -> fixture.staging.prepare(fixture.plan, null, time, REPLACEMENT));
            assertEquals("IPTC capture time requires review", blocked.getMessage());
            fixture.assertOriginalCopies();
        }
    }

    @Test public void gpsOnlyReplacementPreservesOpaqueApp13Bytes() throws Exception {
        byte[] opaque = new byte[]{0, 5, 2, 0x42, 0x17};
        try (Fixture fixture = new Fixture(false, false, null, opaque)) {
            StagedDescriptionVerifier.Result result = fixture.staging.prepare(fixture.plan, null, null, REPLACEMENT);
            assertEquals(result.reason, StagedDescriptionVerifier.Status.MATCHES_DRAFT, result.status);
            assertTrue(REPLACEMENT.matches(new ExifInterface(fixture.staged().toString())));
            try (InputStream before = Files.newInputStream(fixture.source); InputStream after = Files.newInputStream(fixture.staged())) {
                java.util.List<String> parts = JpegSegmentInventory.inspect(before);
                assertTrue(parts.stream().anyMatch(segment -> segment.startsWith("237:")));
                assertEquals(parts, JpegSegmentInventory.inspect(after));
            }
            fixture.assertSourceAndBackupUnchanged();
        }
    }

    @Test public void malformedXmpCannotPassTheGpsOnlyDraftGuard() throws Exception {
        try (Fixture fixture = new Fixture(false, false, "<invalid")) {
            assertThrows(Exception.class, () -> fixture.staging.prepare(fixture.plan, null, null, REPLACEMENT));
            fixture.assertOriginalCopies();
        }
    }

    private static String xmp(String attributes, String contents) {
        return "<x:xmpmeta xmlns:x='adobe:ns:meta/' xmlns:rdf='http://www.w3.org/1999/02/22-rdf-syntax-ns#'"
            + " xmlns:e='http://ns.adobe.com/exif/1.0/' xmlns:i='http://iptc.org/std/Iptc4xmpCore/1.0/xmlns/'>"
            + "<rdf:RDF><rdf:Description rdf:about=''" + attributes + ">" + contents
            + "</rdf:Description></rdf:RDF></x:xmpmeta>";
    }

    private static ExifTagInventory.Inventory inventory(Path photo) throws Exception {
        try (InputStream input = Files.newInputStream(photo)) { return ExifTagInventory.inspect(input); }
    }

    private static byte[] iptc(int firstId, String first, int secondId, String second) throws Exception {
        ByteArrayOutputStream datasets = new ByteArrayOutputStream();
        writeIptcDataset(datasets, firstId, first);
        writeIptcDataset(datasets, secondId, second);
        ByteArrayOutputStream app13 = new ByteArrayOutputStream();
        app13.write("Photoshop 3.0\0".getBytes(StandardCharsets.US_ASCII));
        app13.write(new byte[]{'8', 'B', 'I', 'M', 4, 4, 0, 0, 0, 0, 0, (byte) datasets.size()});
        datasets.writeTo(app13);
        if ((datasets.size() & 1) != 0) app13.write(0);
        return app13.toByteArray();
    }

    private static void writeIptcDataset(ByteArrayOutputStream out, int id, String value) throws Exception {
        byte[] bytes = value.getBytes(StandardCharsets.US_ASCII);
        out.write(new byte[]{0x1c, 2, (byte) id, 0, (byte) bytes.length});
        out.write(bytes);
    }

    private static final class Fixture implements AutoCloseable {
        final Path root, source, stages;
        final byte[] original;
        final BackupPlanStore.Plan plan;
        final DescriptionStagePreparation staging;

        Fixture(boolean altitude, boolean fixTime) throws Exception { this(altitude, fixTime, null); }

        Fixture(boolean altitude, boolean fixTime, String xmp) throws Exception { this(altitude, fixTime, xmp, null); }
        Fixture(boolean altitude, boolean fixTime, String xmp, byte[] app13) throws Exception {
            root = Files.createTempDirectory(InstrumentationRegistry.getInstrumentation().getTargetContext()
                .getCacheDir().toPath(), "pme-gps-replacement-");
            source = root.resolve("synthetic.jpg"); stages = root.resolve("stages");
            Bitmap bitmap = Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888);
            ByteArrayOutputStream encoded = new ByteArrayOutputStream();
            assertTrue(bitmap.compress(Bitmap.CompressFormat.JPEG, 90, encoded)); bitmap.recycle();
            Files.write(source, encoded.toByteArray());
            ExifInterface editor = new ExifInterface(source.toString());
            editor.setLatLong(0, 0);
            editor.setAttribute(ExifInterface.TAG_DATETIME_ORIGINAL, "2026:02:24 00:00:05");
            editor.setAttribute(ExifInterface.TAG_GPS_VERSION_ID, "2.3.0.0");
            editor.setAttribute(ExifInterface.TAG_GPS_IMG_DIRECTION_REF, "T");
            editor.setAttribute(ExifInterface.TAG_GPS_IMG_DIRECTION, "90/1");
            if (xmp != null) editor.setAttribute(ExifInterface.TAG_XMP, xmp);
            if (altitude) editor.setAltitude(25);
            if (fixTime) {
                editor.setAttribute(ExifInterface.TAG_GPS_DATESTAMP, "2024:05:01");
                editor.setAttribute(ExifInterface.TAG_GPS_TIMESTAMP, "12:34:56");
            }
            editor.saveAttributes();
            if (app13 != null) {
                byte[] jpeg = Files.readAllBytes(source);
                ByteArrayOutputStream withIptc = new ByteArrayOutputStream();
                withIptc.write(jpeg, 0, 2);
                int length = app13.length + 2;
                withIptc.write(new byte[]{(byte) 0xff, (byte) 0xed, (byte) (length >> 8), (byte) length});
                withIptc.write(app13);
                withIptc.write(jpeg, 2, jpeg.length - 2);
                Files.write(source, withIptc.toByteArray());
            }
            original = Files.readAllBytes(source);
            String sha = OriginalStreamDigest.read(new ByteArrayInputStream(original), original.length);
            plan = new BackupPlanStore.Plan(ID, "content://synthetic/gps-policy", "synthetic.jpg", original.length, 42, sha);
            BackupPlanStore plans = new BackupPlanStore(root.resolve("plans"));
            VerifiedBackupStore backups = new VerifiedBackupStore(root.resolve("backups"));
            BackupPreparation preparation = new BackupPreparation(plans, backups);
            BackupCheckpointStore checkpoints = new BackupCheckpointStore(root.resolve("checkpoints"), preparation);
            OriginalBackupPreparer.Source originalSource = new OriginalBackupPreparer.Source() {
                public String uri() { return plan.sourceUri; }
                public String name() { return plan.sourceName; }
                public OriginalBackupPreparer.Hints hints() { return new OriginalBackupPreparer.Hints(original.length, 42); }
                public OriginalBackupPreparer.Opened openOriginal() {
                    InputStream input = new ByteArrayInputStream(original);
                    return new OriginalBackupPreparer.Opened() {
                        public long size() { return original.length; }
                        public InputStream stream() { return input; }
                        public void close() throws IOException { input.close(); }
                    };
                }
            };
            new BackupWorkflow(new OriginalBackupPreparer(preparation), checkpoints).prepare(plan, originalSource);
            staging = new DescriptionStagePreparation(stages, backups, checkpoints);
        }

        Path staged() { return stages.resolve(ID + ".description.jpg"); }

        void assertGpsReplacedWithPreservedXmp() throws Exception {
            StagedDescriptionVerifier.Result result = staging.prepare(plan, "caption", null, REPLACEMENT);
            assertEquals(result.reason, StagedDescriptionVerifier.Status.MATCHES_DRAFT, result.status);
            ExifInterface stagedExif = new ExifInterface(staged().toString());
            assertTrue(REPLACEMENT.matches(stagedExif));
            String before = XmpDescriptionReader.decode(new ExifInterface(source.toString()).getAttributeBytes(ExifInterface.TAG_XMP));
            String after = XmpDescriptionReader.decode(stagedExif.getAttributeBytes(ExifInterface.TAG_XMP));
            XmpDescriptionDraft.verify(before, after, true, "caption");
            assertSourceAndBackupUnchanged();
        }

        void assertSourceAndBackupUnchanged() throws Exception {
            assertArrayEquals(original, Files.readAllBytes(source));
            assertArrayEquals(original, Files.readAllBytes(stages.resolve(ID + ".reference.jpg")));
            assertArrayEquals(original, Files.readAllBytes(root.resolve("backups").resolve(ID + ".data")));
        }

        void assertOriginalCopies() throws Exception {
            assertSourceAndBackupUnchanged();
            assertArrayEquals(original, Files.readAllBytes(staged()));
        }

        @Override public void close() throws Exception {
            try (java.util.stream.Stream<Path> files = Files.walk(root)) {
                for (Path file : (Iterable<Path>) files.sorted(Comparator.reverseOrder())::iterator) Files.delete(file);
            }
        }
    }
}
