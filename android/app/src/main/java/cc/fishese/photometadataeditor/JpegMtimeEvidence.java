package cc.fishese.photometadataeditor;

import java.io.IOException;

/** Read-only evidence checks. Success expires when this call returns; it authorizes no write. */
final class JpegMtimeEvidence {
    static final class State {
        final long device, inode, size, modifiedSeconds, modifiedNanos, changedSeconds, changedNanos;
        final boolean regular, singleLink, supportedFilesystem;
        final int access; // 0 = O_RDONLY, 2 = O_RDWR, -1 = pathname stat without a descriptor.
        State(long device, long inode, long size, long ms, long mn, long cs, long cn,
                boolean regular, boolean singleLink, boolean supportedFilesystem, int access) {
            this.device = device; this.inode = inode; this.size = size;
            this.modifiedSeconds = ms; this.modifiedNanos = mn;
            this.changedSeconds = cs; this.changedNanos = cn;
            this.regular = regular; this.singleLink = singleLink;
            this.supportedFilesystem = supportedFilesystem; this.access = access;
        }
    }
    interface Handle {
        State state() throws Exception;
        String fullHash(long size) throws Exception;
    }
    private JpegMtimeEvidence() {}

    static void check(State reviewed, long size, String sha256, Handle direct, Handle original,
            Handle update) throws Exception {
        check(reviewed, size, sha256, new Handle[]{direct, original, update}, new int[]{0, 0, 2}, true);
    }

    static State observeReadOnly(long size, long reviewedModifiedSeconds, String sha256, Handle direct,
            Handle original, Handle reopenedDirect, Handle reopenedOriginal) throws Exception {
        if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
        if (direct == null) throw new IOException("Missing direct photo descriptor");
        State baseline = direct.state();
        if (baseline == null || baseline.modifiedSeconds != reviewedModifiedSeconds) {
            throw new IOException("JPEG descriptor time differs from the reviewed seconds");
        }
        check(baseline, size, sha256, new Handle[]{direct, original, reopenedDirect, reopenedOriginal},
            new int[]{0, 0, 0, 0}, false);
        return baseline;
    }

    static void requireSameNamedSource(State observed, State named) throws IOException {
        requireSameFacts(observed, named, false);
    }

    private static void check(State reviewed, long size, String sha256, Handle[] handles, int[] access,
            boolean requireSupportedFilesystem) throws Exception {
        if (reviewed == null || size < 2 || sha256 == null || !sha256.matches("[a-f0-9]{64}")) {
            throw new IOException("Complete reviewed JPEG evidence required");
        }
        requireValid(reviewed, size, requireSupportedFilesystem);
        for (int i = 0; i < handles.length; i++) {
            if (handles[i] == null) throw new IOException("Missing photo descriptor");
            requireSame(reviewed, handles[i].state(), access[i], requireSupportedFilesystem);
        }
        for (Handle handle : handles) {
            if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
            if (!sha256.equals(handle.fullHash(size))) throw new IOException("Original JPEG bytes differ");
        }
        // Check every handle after all reads, including changes on another handle during hashing.
        for (int i = 0; i < handles.length; i++) {
            requireSame(reviewed, handles[i].state(), access[i], requireSupportedFilesystem);
        }
        if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
    }

    private static void requireValid(State state, long size, boolean requireSupportedFilesystem) throws IOException {
        if (state == null || !state.regular || !state.singleLink || (requireSupportedFilesystem && !state.supportedFilesystem)
                || state.device == 0 || state.inode == 0 || state.size != size
                || state.modifiedSeconds < 0 || state.modifiedNanos < 0 || state.modifiedNanos >= 1_000_000_000
                || state.changedSeconds < 0 || state.changedNanos < 0 || state.changedNanos >= 1_000_000_000) {
            throw new IOException("Stable regular single-link JPEG evidence unavailable");
        }
    }
    private static void requireSame(State expected, State actual, int access, boolean requireSupportedFilesystem) throws IOException {
        requireSameFacts(expected, actual, requireSupportedFilesystem);
        if (actual.access != access) throw new IOException("JPEG descriptor access mode differs");
    }

    private static void requireSameFacts(State expected, State actual, boolean requireSupportedFilesystem) throws IOException {
        requireValid(actual, expected.size, requireSupportedFilesystem);
        if (actual.device != expected.device || actual.inode != expected.inode
                || actual.modifiedSeconds != expected.modifiedSeconds || actual.modifiedNanos != expected.modifiedNanos
                || actual.changedSeconds != expected.changedSeconds || actual.changedNanos != expected.changedNanos) {
            throw new IOException("JPEG identity or review state changed");
        }
    }
}
