package cc.fishese.photometadataeditor;

import java.io.IOException;
import org.junit.Test;
import static org.junit.Assert.*;

public final class JpegMtimeRestartDiagnosticsTest {
    private static final String KEY = "1".repeat(64);
    private static final String FIXTURE = "synthetic-fixture";
    private static final String BOOT = "synthetic-boot";
    private static final String DIRECT_MOUNT = "synthetic-direct";
    private static final String ORIGINAL_MOUNT = "synthetic-original";

    @Test public void comparesBootAndEachMountIndependentlyAcrossProcesses() throws Exception {
        JpegMtimeRestartDiagnostics.Sample captured = sample(100, BOOT, DIRECT_MOUNT, ORIGINAL_MOUNT);
        String receipt = captured.encode();
        assertTrue(receipt.matches("[0-9a-f]{64}(\n[0-9a-f]{64}){4}"));
        assertFalse(receipt.contains(KEY));
        JpegMtimeRestartDiagnostics.Sample stored = JpegMtimeRestartDiagnostics.decode(receipt);

        assertEquals("processChanged=true bootAvailableInBoth=true bootMatches=true directMountAvailableInBoth=true"
            + " directLegacyNumberMatches=false originalMountAvailableInBoth=true originalLegacyNumberMatches=true",
            JpegMtimeRestartDiagnostics.compare(stored, sample(101, BOOT, "reopened-direct", ORIGINAL_MOUNT)));
        assertEquals("processChanged=true bootAvailableInBoth=true bootMatches=false directMountAvailableInBoth=true"
            + " directLegacyNumberMatches=true originalMountAvailableInBoth=true originalLegacyNumberMatches=true",
            JpegMtimeRestartDiagnostics.compare(stored, sample(101, "new-boot", DIRECT_MOUNT, ORIGINAL_MOUNT)));
    }

    @Test public void rejectsStaleProcessWrongKeyAndDifferentFixture() throws Exception {
        JpegMtimeRestartDiagnostics.Sample captured = sample(100, BOOT, DIRECT_MOUNT, ORIGINAL_MOUNT);
        assertThrows(IOException.class, () -> JpegMtimeRestartDiagnostics.compare(captured, sample(100, BOOT, DIRECT_MOUNT, ORIGINAL_MOUNT)));
        assertThrows(IOException.class, () -> JpegMtimeRestartDiagnostics.compare(captured,
            JpegMtimeRestartDiagnostics.sample("2".repeat(64), FIXTURE, 101, BOOT, DIRECT_MOUNT, ORIGINAL_MOUNT)));
        assertThrows(IOException.class, () -> JpegMtimeRestartDiagnostics.compare(captured,
            JpegMtimeRestartDiagnostics.sample(KEY, "different-fixture", 101, BOOT, DIRECT_MOUNT, ORIGINAL_MOUNT)));
    }

    @Test public void missingEvidenceNeverMatches() throws Exception {
        JpegMtimeRestartDiagnostics.Sample missing = sample(100, null, null, null);
        assertEquals("processChanged=true bootAvailableInBoth=false bootMatches=false directMountAvailableInBoth=false"
            + " directLegacyNumberMatches=false originalMountAvailableInBoth=false originalLegacyNumberMatches=false",
            JpegMtimeRestartDiagnostics.compare(missing, sample(101, null, null, null)));
    }

    @Test public void malformedOrOversizedReceiptsAreRejected() throws Exception {
        assertThrows(IOException.class, () -> JpegMtimeRestartDiagnostics.decode(null));
        assertThrows(IOException.class, () -> JpegMtimeRestartDiagnostics.decode("-\n-\n-\n-\n-"));
        String receipt = sample(100, BOOT, DIRECT_MOUNT, ORIGINAL_MOUNT).encode();
        assertThrows(IOException.class, () -> JpegMtimeRestartDiagnostics.decode(receipt + "0"));
        assertThrows(IOException.class, () -> JpegMtimeRestartDiagnostics.decode(receipt.replaceFirst("[0-9a-f]", "z")));
    }

    private static JpegMtimeRestartDiagnostics.Sample sample(int pid, String boot, String direct, String original)
            throws Exception {
        return JpegMtimeRestartDiagnostics.sample(KEY, FIXTURE, pid, boot, direct, original);
    }
}
