package cc.fishese.photometadataeditor;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;

public final class OriginalPhotoEditingTest {
    @Test public void writeAcceptanceStillRequiresAndroid10() {
        String reason = "Editing original photos requires Android 10 or later";
        assertEquals(reason, OriginalPhotoEditing.unavailableReason(28, true));
        assertEquals(reason, assertThrows(IllegalStateException.class,
            () -> OriginalPhotoEditing.requireAvailable(28, true)).getMessage());

        assertNull(OriginalPhotoEditing.unavailableReason(29, true));
        OriginalPhotoEditing.requireAvailable(29, true);
    }

    @Test public void supportedAndroidVersionStillRequiresWriteAcceptance() {
        String reason = "Editing is not enabled in this build";
        assertEquals(reason, OriginalPhotoEditing.unavailableReason(29, false));
        assertEquals(reason, assertThrows(IllegalStateException.class,
            () -> OriginalPhotoEditing.requireAvailable(29, false)).getMessage());
    }

    @Test public void unsupportedAndroidVersionReportsThePlatformRequirementInBothBuilds() {
        assertEquals("Editing original photos requires Android 10 or later",
            OriginalPhotoEditing.unavailableReason(28, false));
    }

    @Test public void restoreRequiresOriginalMediaSupportButNotAWriteEnabledBuild() {
        assertEquals("Restoring original photos requires Android 10 or later",
            OriginalPhotoEditing.restoreUnavailableReason(28));
        assertNull(OriginalPhotoEditing.restoreUnavailableReason(29));
        assertEquals("Editing is not enabled in this build", OriginalPhotoEditing.unavailableReason(29, false));
    }
}
