package cc.fishese.photometadataeditor;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import org.junit.Test;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;

/** Standalone synthetic host checks: no Android, provider, filesystem writes or timestamp syscall. */
public final class JpegMtimeEvidenceTest {
    private static final byte[] JPEG = {(byte) 0xff, (byte) 0xd8, 1, 2, (byte) 0xff, (byte) 0xd9};
    private static final long DEVICE = 0x123456789abcdefL, INODE = 0x7123456789abcdefL;
    private static String hash;
    private static int checks;
    private static JpegMtimeEvidence.State state(long device, long inode, long size, long mn,
            long cn, boolean regular, boolean link, boolean fs, int access) {
        return new JpegMtimeEvidence.State(device, inode, size, 1700000000L, mn,
            1700000001L, cn, regular, link, fs, access);
    }
    private static JpegMtimeEvidence.State good(int mode) {
        return state(DEVICE, INODE, JPEG.length, 123000000, 456000000, true, true, true, mode);
    }
    private static final class Handle implements JpegMtimeEvidence.Handle {
        JpegMtimeEvidence.State current;
        byte[] bytes = JPEG.clone();
        Runnable duringRead = () -> {};
        int reads, stats;
        Handle(int mode) { current = good(mode); }
        @Override public JpegMtimeEvidence.State state() { stats++; return current; }
        @Override public String fullHash(long size) throws Exception {
            reads++;
            duringRead.run();
            return OriginalStreamDigest.read(new ByteArrayInputStream(bytes), size);
        }
    }
    private static void check(Handle direct, Handle original, Handle update) throws Exception {
        JpegMtimeEvidence.check(good(0), JPEG.length, hash, direct, original, update);
    }
    private interface Action { void run() throws Exception; }
    private static void rejects(Action action) throws Exception {
        try { action.run(); throw new AssertionError("Expected rejection"); }
        catch (IOException expected) { checks++; }
    }
    @Test public void syntheticEvidenceChecks() throws Exception {
        main(new String[0]);
    }

    @Test public void readOnlyObservationHashesBothPairsAndPreservesExactFacts() throws Exception {
        Handle direct = readOnlyHandle(), original = readOnlyHandle();
        Handle reopenedDirect = readOnlyHandle(), reopenedOriginal = readOnlyHandle();
        JpegMtimeEvidence.State found = observe(direct, original, reopenedDirect, reopenedOriginal);

        assertEquals(DEVICE, found.device);
        assertEquals(INODE, found.inode);
        assertEquals(123456789, found.modifiedNanos);
        assertEquals(987654321, found.changedNanos);
        for (Handle handle : new Handle[]{direct, original, reopenedDirect, reopenedOriginal}) {
            assertEquals(1, handle.reads);
        }
    }

    @Test public void readOnlyObservationRejectsWritableOrChangedReopenedDescriptors() throws Exception {
        Handle writable = readOnlyHandle();
        writable.current = state(DEVICE, INODE, JPEG.length, 123456789, 987654321, true, true, false, 2);
        assertThrows(IOException.class, () -> observe(readOnlyHandle(), readOnlyHandle(), readOnlyHandle(), writable));
        assertEquals(0, writable.reads);

        Handle replacement = readOnlyHandle();
        replacement.current = state(DEVICE, INODE ^ (1L << 40), JPEG.length, 123456789, 987654321,
            true, true, false, 0);
        assertThrows(IOException.class, () -> observe(readOnlyHandle(), readOnlyHandle(), replacement, readOnlyHandle()));

        Handle changedBytes = readOnlyHandle();
        changedBytes.bytes[2] ^= 1;
        assertThrows(IOException.class, () -> observe(readOnlyHandle(), readOnlyHandle(), readOnlyHandle(), changedBytes));
    }

    @Test public void readOnlyObservationRejectsRacesAcrossPairsAndAtTheNamedPath() throws Exception {
        Handle heldOriginal = readOnlyHandle(), reopenedOriginal = readOnlyHandle();
        reopenedOriginal.duringRead = () -> heldOriginal.current = state(DEVICE, INODE, JPEG.length,
            123456789, 987654322, true, true, false, 0);
        assertThrows(IOException.class, () -> observe(readOnlyHandle(), heldOriginal, readOnlyHandle(), reopenedOriginal));

        JpegMtimeEvidence.State observed = observe(readOnlyHandle(), readOnlyHandle(), readOnlyHandle(), readOnlyHandle());
        JpegMtimeEvidence.requireSameNamedSource(observed, readOnlyHandle().current);
        JpegMtimeEvidence.State replacedPath = state(DEVICE, INODE ^ (1L << 40), JPEG.length,
            123456789, 987654321, true, true, false, 0);
        assertThrows(IOException.class, () -> JpegMtimeEvidence.requireSameNamedSource(observed, replacedPath));
    }

    private static Handle readOnlyHandle() {
        Handle handle = new Handle(0);
        handle.current = state(DEVICE, INODE, JPEG.length, 123456789, 987654321, true, true, false, 0);
        return handle;
    }

    private static JpegMtimeEvidence.State observe(Handle direct, Handle original, Handle reopenedDirect,
            Handle reopenedOriginal) throws Exception {
        String reviewedSha256 = OriginalStreamDigest.read(new ByteArrayInputStream(JPEG), JPEG.length);
        return JpegMtimeEvidence.observeReadOnly(JPEG.length, 1700000000L, reviewedSha256,
            direct, original, reopenedDirect, reopenedOriginal);
    }

    public static void main(String[] args) throws Exception {
        checks = 0;
        hash = OriginalStreamDigest.read(new ByteArrayInputStream(JPEG), JPEG.length);
        Handle direct = new Handle(0), original = new Handle(0), update = new Handle(2);
        check(direct, original, update);
        if (direct.reads != 1 || original.reads != 1 || update.reads != 1
                || direct.stats != 2 || original.stats != 2 || update.stats != 2) throw new AssertionError();
        checks++;
        // Each independent descriptor must match the entire dev_t/ino_t, not low bits or bytes alone.
        for (int which = 0; which < 3; which++) {
            Handle[] handles = {new Handle(0), new Handle(0), new Handle(2)};
            Handle changed = handles[which];
            changed.current = state(DEVICE ^ (1L << 40), INODE, JPEG.length, 123000000,
                456000000, true, true, true, which == 2 ? 2 : 0);
            rejects(() -> check(handles[0], handles[1], handles[2]));
        }
        Handle replacement = new Handle(2);
        replacement.current = state(DEVICE, INODE ^ (1L << 40), JPEG.length, 123000000,
            456000000, true, true, true, 2);
        rejects(() -> check(new Handle(0), new Handle(0), replacement));
        rejects(() -> check(new Handle(0), new Handle(0), new Handle(0)));
        rejects(() -> check(new Handle(2), new Handle(0), new Handle(2)));
        for (int issue = 0; issue < 6; issue++) {
            Handle bad = new Handle(2);
            bad.current = state(DEVICE, INODE, issue == 0 ? JPEG.length + 1 : JPEG.length,
                issue == 1 ? 123000001 : 123000000, issue == 2 ? 456000001 : 456000000,
                issue != 3, issue != 4, issue != 5, 2);
            rejects(() -> check(new Handle(0), new Handle(0), bad));
        }
        Handle changedBytes = new Handle(2);
        changedBytes.bytes[2] ^= 1;
        rejects(() -> check(new Handle(0), new Handle(0), changedBytes));
        Handle truncated = new Handle(0);
        truncated.bytes = new byte[]{(byte) 0xff, (byte) 0xd8};
        rejects(() -> check(truncated, new Handle(0), new Handle(2)));
        Handle longer = new Handle(0);
        longer.bytes = new byte[JPEG.length + 1];
        rejects(() -> check(longer, new Handle(0), new Handle(2)));
        Handle nonJpeg = new Handle(0);
        nonJpeg.bytes[0] = 0;
        rejects(() -> check(nonJpeg, new Handle(0), new Handle(2)));
        Handle raced = new Handle(0), racing = new Handle(2);
        racing.duringRead = () -> raced.current = state(DEVICE, INODE, JPEG.length,
            123000000, 456000001, true, true, true, 0);
        rejects(() -> check(raced, new Handle(0), racing));
        rejects(() -> JpegMtimeEvidence.check(good(0), JPEG.length, "bad", new Handle(0),
            new Handle(0), new Handle(2)));
        rejects(() -> JpegMtimeEvidence.check(null, JPEG.length, hash, new Handle(0),
            new Handle(0), new Handle(2)));
        Thread.currentThread().interrupt();
        try {
            check(new Handle(0), new Handle(0), new Handle(2));
            throw new AssertionError("Expected cancellation");
        } catch (InterruptedException expected) { checks++; }
        finally { Thread.interrupted(); }
        System.out.println("Passed " + checks + " synthetic read-only evidence checks");
    }
}
