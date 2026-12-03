package cc.fishese.photometadataeditor;

/** Platform and build requirements for launching a confirmed original-photo edit. */
final class OriginalPhotoEditing {
    private static final int MINIMUM_ANDROID_API = 29;

    private OriginalPhotoEditing() {}

    static String unavailableReason(int sdkInt, boolean writeAcceptance) {
        if (sdkInt < MINIMUM_ANDROID_API) return "Editing original photos requires Android 10 or later";
        if (!writeAcceptance) return "Editing is not enabled in this build";
        return null;
    }

    static void requireAvailable(int sdkInt, boolean writeAcceptance) {
        String reason = unavailableReason(sdkInt, writeAcceptance);
        if (reason != null) throw new IllegalStateException(reason);
    }

    /** Recovery remains available in write-gated builds, but needs original-media support. */
    static String restoreUnavailableReason(int sdkInt) {
        return sdkInt < MINIMUM_ANDROID_API ? "Restoring original photos requires Android 10 or later" : null;
    }
}
