package cc.fishese.photometadataeditor;

import java.io.IOException;
import org.junit.Test;
import static org.junit.Assert.*;

public final class PhotoMtimeUpdaterTest {
    private static final String URI = "content://com.android.externalstorage.documents/tree/primary%3Atestexif/document/primary%3Atestexif%2Fp.jpg";
    private static final String SHA = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";
    private static final long TARGET_MS = 1_764_756_000_000L;

    @Test public void returnsSourceDescriptorSuccessWithoutFallingBack() {
        int[] calls = {0, 0, 0};
        PhotoMtimeUpdater.Ops ops = new PhotoMtimeUpdater.Ops() {
            @Override public PhotoMtimeUpdater.Result trySourceDescriptor(String u, long s, String h, long t) {
                calls[0]++; return PhotoMtimeUpdater.Result.UPDATED;
            }
            @Override public PhotoMtimeUpdater.Result tryMediaStoreDescriptor(String u, long s, String h, long t) {
                calls[1]++; return PhotoMtimeUpdater.Result.UPDATED;
            }
            @Override public PhotoMtimeUpdater.Result tryPrimaryPath(String u, String n, long s, String h, long t) {
                calls[2]++; return PhotoMtimeUpdater.Result.UPDATED;
            }
        };
        assertEquals(PhotoMtimeUpdater.Result.UPDATED, PhotoMtimeUpdater.updateWithOps(ops, URI, "p.jpg", 1024, SHA, TARGET_MS));
        assertArrayEquals(new int[]{1, 0, 0}, calls);
    }

    @Test public void fallsBackToMediaStoreThenPrimaryPathOnProviderDenial() {
        int[] calls = {0, 0, 0};
        PhotoMtimeUpdater.Ops mediaFallback = new PhotoMtimeUpdater.Ops() {
            @Override public PhotoMtimeUpdater.Result trySourceDescriptor(String u, long s, String h, long t) throws Exception {
                calls[0]++; throw new IOException("EPERM");
            }
            @Override public PhotoMtimeUpdater.Result tryMediaStoreDescriptor(String u, long s, String h, long t) {
                calls[1]++; return PhotoMtimeUpdater.Result.UNCHANGED;
            }
            @Override public PhotoMtimeUpdater.Result tryPrimaryPath(String u, String n, long s, String h, long t) {
                calls[2]++; return PhotoMtimeUpdater.Result.UPDATED;
            }
        };
        assertEquals(PhotoMtimeUpdater.Result.UNCHANGED, PhotoMtimeUpdater.updateWithOps(mediaFallback, URI, "p.jpg", 1024, SHA, TARGET_MS));
        assertArrayEquals(new int[]{1, 1, 0}, calls);

        int[] pathCalls = {0, 0, 0};
        PhotoMtimeUpdater.Ops pathFallback = new PhotoMtimeUpdater.Ops() {
            @Override public PhotoMtimeUpdater.Result trySourceDescriptor(String u, long s, String h, long t) {
                pathCalls[0]++; return PhotoMtimeUpdater.Result.UNAVAILABLE;
            }
            @Override public PhotoMtimeUpdater.Result tryMediaStoreDescriptor(String u, long s, String h, long t) throws Exception {
                pathCalls[1]++; throw new SecurityException("Denied");
            }
            @Override public PhotoMtimeUpdater.Result tryPrimaryPath(String u, String n, long s, String h, long t) {
                pathCalls[2]++; return PhotoMtimeUpdater.Result.UPDATED;
            }
        };
        assertEquals(PhotoMtimeUpdater.Result.UPDATED, PhotoMtimeUpdater.updateWithOps(pathFallback, URI, "p.jpg", 1024, SHA, TARGET_MS));
        assertArrayEquals(new int[]{1, 1, 1}, pathCalls);
    }

    @Test public void returnsUnavailableSafelyWhenAllRoutesFailOrInputsInvalid() {
        PhotoMtimeUpdater.Ops alwaysFail = new PhotoMtimeUpdater.Ops() {
            @Override public PhotoMtimeUpdater.Result trySourceDescriptor(String u, long s, String h, long t) throws Exception { throw new IOException("EPERM"); }
            @Override public PhotoMtimeUpdater.Result tryMediaStoreDescriptor(String u, long s, String h, long t) throws Exception { throw new IOException("EPERM"); }
            @Override public PhotoMtimeUpdater.Result tryPrimaryPath(String u, String n, long s, String h, long t) throws Exception { throw new IOException("EACCES"); }
        };
        assertEquals(PhotoMtimeUpdater.Result.UNAVAILABLE, PhotoMtimeUpdater.updateWithOps(alwaysFail, URI, "p.jpg", 1024, SHA, TARGET_MS));
        assertEquals(PhotoMtimeUpdater.Result.UNAVAILABLE, PhotoMtimeUpdater.updateWithOps(alwaysFail, "file:///bad", "p.jpg", 1024, SHA, TARGET_MS));
        assertEquals(PhotoMtimeUpdater.Result.UNAVAILABLE, PhotoMtimeUpdater.updateWithOps(alwaysFail, URI, "p.jpg", 1024, SHA, -1L));
        assertEquals(PhotoMtimeUpdater.Result.UNAVAILABLE, PhotoMtimeUpdater.updateWithOps(alwaysFail, URI, "p.jpg", 1024, "not-a-hash", TARGET_MS));
    }
}
