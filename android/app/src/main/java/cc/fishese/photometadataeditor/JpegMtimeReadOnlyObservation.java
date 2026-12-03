package cc.fishese.photometadataeditor;

import android.content.ContentResolver;
import android.content.Context;
import android.net.Uri;
import android.os.Environment;
import android.os.ParcelFileDescriptor;
import android.provider.MediaStore;
import android.system.Os;
import android.system.OsConstants;
import androidx.annotation.RequiresApi;
import java.io.File;
import java.io.FileDescriptor;
import java.io.IOException;

/** Diagnostic facts from one read-only observation. No boot/mount evidence, handles or write grants. */
@RequiresApi(31)
final class JpegMtimeReadOnlyObservation {
    final String sourceUri, primaryRoot, sourcePath, sha256;
    final long device, inode, size, modifiedSeconds, modifiedNanos, changedSeconds, changedNanos;

    private JpegMtimeReadOnlyObservation(BackupPlanStore.Plan review, File root, File path,
            JpegMtimeEvidence.State observed) {
        sourceUri = review.sourceUri;
        primaryRoot = root.getPath();
        sourcePath = path.getPath();
        sha256 = review.sha256;
        device = observed.device;
        inode = observed.inode;
        size = observed.size;
        modifiedSeconds = observed.modifiedSeconds;
        modifiedNanos = observed.modifiedNanos;
        changedSeconds = observed.changedSeconds;
        changedNanos = observed.changedNanos;
    }

    /** Keeps both pairs open while comparing complete bytes and exact stats. Returns no restart identity. */
    static JpegMtimeReadOnlyObservation observe(Context context, BackupPlanStore.Plan review,
            File reviewedPath) throws Exception {
        TimestampTransactionInspector.requireAvailable();
        if (context == null || review == null || reviewedPath == null || !reviewedPath.isAbsolute()) {
            throw new IOException("Missing reviewed primary JPEG path");
        }
        if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
        Uri media = JpegMtimeCapability.primaryImageUri(review.sourceUri);
        Uri originalUri = MediaStore.setRequireOriginal(media);
        ContentResolver resolver = context.getContentResolver();
        File root = Environment.getExternalStorageDirectory().getCanonicalFile();

        requireReviewedPath(context, resolver, media, review, root, reviewedPath);
        FileDescriptor direct = JpegMtimeCapability.openReadOnly(reviewedPath);
        try (ParcelFileDescriptor original = resolver.openFileDescriptor(originalUri, "r")) {
            FileDescriptor originalFd = JpegMtimeCapability.requireDescriptor(original);
            requireReviewedPath(context, resolver, media, review, root, reviewedPath);
            FileDescriptor reopenedDirect = JpegMtimeCapability.openReadOnly(reviewedPath);
            try (ParcelFileDescriptor reopenedOriginal = resolver.openFileDescriptor(originalUri, "r")) {
                JpegMtimeEvidence.State observed = JpegMtimeEvidence.observeReadOnly(review.size, review.modified / 1000,
                    review.sha256, handle(direct), handle(originalFd), handle(reopenedDirect),
                    handle(JpegMtimeCapability.requireDescriptor(reopenedOriginal)));
                requireReviewedPath(context, resolver, media, review, root, reviewedPath);
                JpegMtimeEvidence.requireSameNamedSource(observed,
                    JpegMtimeCapability.state(Os.lstat(reviewedPath.getPath()), -1, false));
                if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
                return new JpegMtimeReadOnlyObservation(review, root, reviewedPath, observed);
            } finally {
                Os.close(reopenedDirect);
            }
        } finally {
            Os.close(direct);
        }
    }

    private static void requireReviewedPath(Context context, ContentResolver resolver, Uri media,
            BackupPlanStore.Plan review, File root, File reviewedPath) throws IOException {
        JpegMtimeCapability.requireReadAccess(context, media);
        if (!reviewedPath.equals(JpegMtimeCapability.currentPath(resolver, media, review, root))) {
            throw new IOException("MediaStore photo no longer matches the reviewed path");
        }
    }

    private static JpegMtimeEvidence.Handle handle(FileDescriptor descriptor) {
        return new JpegMtimeEvidence.Handle() {
            @Override public JpegMtimeEvidence.State state() throws Exception {
                int flags = Os.fcntlInt(descriptor, OsConstants.F_GETFL, 0);
                return JpegMtimeCapability.state(Os.fstat(descriptor), flags & OsConstants.O_ACCMODE, false);
            }

            @Override public String fullHash(long size) throws Exception {
                return JpegMtimeCapability.hash(descriptor, size);
            }
        };
    }
}
