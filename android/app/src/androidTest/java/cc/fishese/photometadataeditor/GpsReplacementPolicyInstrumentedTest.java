package cc.fishese.photometadataeditor;

import android.graphics.Bitmap;
import androidx.exifinterface.media.ExifInterface;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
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

    @Test public void rejectsAltitudeBeforeChangingAnyStagedBytes() throws Exception {
        try (Fixture fixture = new Fixture(true, false)) {
            assertTrue(inventory(fixture.source).tags.containsKey("GPS:0006"));
            IOException blocked = assertThrows(IOException.class,
                () -> fixture.staging.prepare(fixture.plan, "caption", null, REPLACEMENT));
            assertTrue(blocked.getMessage().contains("GPS:"));
            fixture.assertOriginalCopies();
        }
    }

    @Test public void rejectsGpsFixTimeBeforeChangingAnyStagedBytes() throws Exception {
        try (Fixture fixture = new Fixture(false, true)) {
            assertTrue(inventory(fixture.source).tags.containsKey("GPS:0007"));
            IOException blocked = assertThrows(IOException.class,
                () -> fixture.staging.prepare(fixture.plan, "caption", null, REPLACEMENT));
            assertTrue(blocked.getMessage().contains("GPS:"));
            fixture.assertOriginalCopies();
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

    @Test public void replacementPreservesAllowedCameraDirectionAndVersion() throws Exception {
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

    @Test public void independentVerifierRejectsOldFixDetailsEvenIfStagingWasBypassed() throws Exception {
        try (Fixture fixture = new Fixture(true, true)) {
            Files.createDirectories(fixture.stages);
            Path before = Files.write(fixture.stages.resolve("original.jpg"), fixture.original);
            Path after = Files.write(fixture.stages.resolve("changed.jpg"), fixture.original);
            ExifInterface editor = new ExifInterface(after.toString());
            editor.setLatLong(REPLACEMENT.latitude, REPLACEMENT.longitude);
            editor.saveAttributes();
            StagedDescriptionVerifier.Result result = StagedDescriptionVerifier.verify(fixture.stages, before, after,
                null, null, REPLACEMENT);
            assertEquals(StagedDescriptionVerifier.Status.REQUIRES_REVIEW, result.status);
            assertEquals("Could not verify GPS", result.reason);
            assertArrayEquals(fixture.original, Files.readAllBytes(fixture.source));
        }
    }

    @Test public void rejectsXmpFixDetailsBeforeEditingBothElementAndAttributeForms() throws Exception {
        for (boolean attribute : new boolean[]{false, true}) {
            String packet = xmp(attribute
                ? " e:GPSAltitude='25/1' e:GPSTimeStamp='2024-05-01T12:34:56Z'"
                : "", attribute ? "" : "<e:GPSAltitude>25/1</e:GPSAltitude><e:GPSTimeStamp>2024-05-01T12:34:56Z</e:GPSTimeStamp>");
            try (Fixture fixture = new Fixture(false, false, packet)) {
                IOException blocked = assertThrows(IOException.class,
                    () -> fixture.staging.prepare(fixture.plan, "caption", null, REPLACEMENT));
                assertEquals("Alternate location requires review", blocked.getMessage());
                fixture.assertOriginalCopies();
            }
        }
    }

    @Test public void rejectsIptcCoreCountryAndSublocationBeforeEditingBothForms() throws Exception {
        for (String name : new String[]{"CountryCode", "Location"}) {
            for (boolean attribute : new boolean[]{false, true}) {
                String packet = xmp(attribute ? " i:" + name + "='SGP'" : "",
                    attribute ? "" : "<i:" + name + ">SGP</i:" + name + ">");
                try (Fixture fixture = new Fixture(false, false, packet)) {
                    assertThrows(IOException.class, () -> fixture.staging.prepare(fixture.plan, "caption", null, REPLACEMENT));
                    fixture.assertOriginalCopies();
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

    private static String xmp(String attributes, String contents) {
        return "<x:xmpmeta xmlns:x='adobe:ns:meta/' xmlns:rdf='http://www.w3.org/1999/02/22-rdf-syntax-ns#'"
            + " xmlns:e='http://ns.adobe.com/exif/1.0/' xmlns:i='http://iptc.org/std/Iptc4xmpCore/1.0/xmlns/'>"
            + "<rdf:RDF><rdf:Description rdf:about=''" + attributes + ">" + contents
            + "</rdf:Description></rdf:RDF></x:xmpmeta>";
    }

    private static ExifTagInventory.Inventory inventory(Path photo) throws Exception {
        try (InputStream input = Files.newInputStream(photo)) { return ExifTagInventory.inspect(input); }
    }

    private static final class Fixture implements AutoCloseable {
        final Path root, source, stages;
        final byte[] original;
        final BackupPlanStore.Plan plan;
        final DescriptionStagePreparation staging;

        Fixture(boolean altitude, boolean fixTime) throws Exception { this(altitude, fixTime, null); }

        Fixture(boolean altitude, boolean fixTime, String xmp) throws Exception {
            root = Files.createTempDirectory(InstrumentationRegistry.getInstrumentation().getTargetContext()
                .getCacheDir().toPath(), "pme-gps-replacement-");
            source = root.resolve("synthetic.jpg"); stages = root.resolve("stages");
            Bitmap bitmap = Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888);
            ByteArrayOutputStream encoded = new ByteArrayOutputStream();
            assertTrue(bitmap.compress(Bitmap.CompressFormat.JPEG, 90, encoded)); bitmap.recycle();
            Files.write(source, encoded.toByteArray());
            ExifInterface editor = new ExifInterface(source.toString());
            editor.setLatLong(1.25, 103.75);
            editor.setAttribute(ExifInterface.TAG_GPS_VERSION_ID, "2.3.0.0");
            editor.setAttribute(ExifInterface.TAG_GPS_IMG_DIRECTION_REF, "T");
            editor.setAttribute(ExifInterface.TAG_GPS_IMG_DIRECTION, "90/1");
            if (xmp != null) editor.setAttribute(ExifInterface.TAG_XMP, xmp);
            if (altitude) editor.setAltitude(25);
            if (fixTime) {
                editor.setAttribute(ExifInterface.TAG_GPS_DATESTAMP, "2024:05:01");
                editor.setAttribute(ExifInterface.TAG_GPS_TIMESTAMP, "12:34:56");
            }
            editor.saveAttributes(); original = Files.readAllBytes(source);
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

        void assertOriginalCopies() throws Exception {
            assertArrayEquals(original, Files.readAllBytes(source));
            assertArrayEquals(original, Files.readAllBytes(stages.resolve(ID + ".reference.jpg")));
            assertArrayEquals(original, Files.readAllBytes(staged()));
            assertArrayEquals(original, Files.readAllBytes(root.resolve("backups").resolve(ID + ".data")));
        }

        @Override public void close() throws Exception {
            try (java.util.stream.Stream<Path> files = Files.walk(root)) {
                for (Path file : (Iterable<Path>) files.sorted(Comparator.reverseOrder())::iterator) Files.delete(file);
            }
        }
    }
}
