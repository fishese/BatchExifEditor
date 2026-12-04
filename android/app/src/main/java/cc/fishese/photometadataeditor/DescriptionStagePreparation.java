package cc.fishese.photometadataeditor;

import androidx.exifinterface.media.ExifInterface;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;

/** Unconnected private description experiment. It never opens a source URI. */
final class DescriptionStagePreparation {
    private final Path directory;
    private final VerifiedBackupStore backups;
    private final BackupCheckpointStore checkpoints;

    DescriptionStagePreparation(Path directory, VerifiedBackupStore backups, BackupCheckpointStore checkpoints) throws IOException {
        if (directory == null || backups == null || checkpoints == null) throw new IllegalArgumentException("Missing stage components");
        Files.createDirectories(directory);
        if (!Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)) throw new IOException("Invalid stage directory");
        this.directory = directory; this.backups = backups; this.checkpoints = checkpoints;
    }

    private Path path(String id, String suffix) {
        if (id == null || !id.matches("[a-f0-9]{32}")) throw new IllegalArgumentException("Invalid stage ID");
        return directory.resolve(id + suffix);
    }
    boolean usesDirectory(Path candidate) throws IOException {
        return candidate != null && directory.toRealPath(LinkOption.NOFOLLOW_LINKS).equals(candidate.toRealPath(LinkOption.NOFOLLOW_LINKS));
    }

    private void copyBackup(BackupPlanStore.Plan plan, Path destination, DraftPreparationCheck held) throws Exception {
        long count = 0;
        held.check();
        try (InputStream in = backups.openData(plan.id); FileChannel out = FileChannel.open(destination, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)) {
            byte[] buffer = new byte[64 * 1024]; int n;
            while (true) {
                if (Thread.currentThread().isInterrupted()) throw new InterruptedException("Stage preparation cancelled");
                n = in.read(buffer); if (n < 0) break; if (n == 0) continue;
                if (count > plan.size - n) throw new IOException("Backup length changed");
                count += n; ByteBuffer chunk = ByteBuffer.wrap(buffer, 0, n);
                while (chunk.hasRemaining()) { if (Thread.currentThread().isInterrupted()) throw new InterruptedException("Stage preparation cancelled"); out.write(chunk); }
            }
            if (count != plan.size) throw new IOException("Backup length changed");
            out.force(true);
        }
        if (!VerifiedBackupStore.digest(destination, plan.size).equals(plan.sha256)) throw new IOException("Stage copy does not match backup");
    }

    // Existing or incomplete copies are never overwritten or deleted. Even a
    // matching result does not authorize replacing the original photo.
    StagedDescriptionVerifier.Result prepare(BackupPlanStore.Plan plan, String desired) throws Exception {
        return prepare(plan, desired, null);
    }

    StagedDescriptionVerifier.Result prepare(BackupPlanStore.Plan plan, String desired, CaptureTimePlan captureTime) throws Exception {
        return prepare(plan, desired, captureTime, null);
    }

    StagedDescriptionVerifier.Result prepare(BackupPlanStore.Plan plan, String desired, CaptureTimePlan captureTime, GpsDraft gps) throws Exception {
        return prepare(plan, desired, captureTime, gps, null);
    }

    StagedDescriptionVerifier.Result prepare(BackupPlanStore.Plan plan, String desired, CaptureTimePlan captureTime, GpsDraft gps, String jobId) throws Exception {
        return prepare(plan, desired, captureTime, gps, jobId, DraftPreparationCheck.NONE);
    }
    StagedDescriptionVerifier.Result prepare(BackupPlanStore.Plan plan, String desired, CaptureTimePlan captureTime,
                                             GpsDraft gps, String jobId, DraftPreparationCheck held) throws Exception {
        return prepare(plan, desired, captureTime, gps, jobId, held, false);
    }
    StagedDescriptionVerifier.Result prepare(BackupPlanStore.Plan plan, String desired, CaptureTimePlan captureTime,
                                             GpsDraft gps, String jobId, DraftPreparationCheck held, boolean allowMissingExif) throws Exception {
        if (plan == null) throw new IllegalArgumentException("Missing stage input");
        if (jobId != null && (captureTime == null || !jobId.matches("[a-f0-9]{32}"))) throw new IllegalArgumentException("Provenance needs a capture plan and valid job ID");
        if (checkpoints.inspect(plan) != BackupCheckpointStore.Inspection.MATCHING_CHECKPOINT) throw new IOException("Backup requires review");
        Path reference = backups.dataPath(plan.id), staged = path(plan.id, ".description.jpg");
        copyBackup(plan, staged, held);
        if (checkpoints.inspect(plan) != BackupCheckpointStore.Inspection.MATCHING_CHECKPOINT) throw new IOException("Backup changed during staging");
        try (InputStream input = Files.newInputStream(staged, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
            if (!"header checked".equals(XmpLayoutGuard.inspect(input))) throw new IOException("XMP layout requires review");
        }
        ExifInterface editor = new ExifInterface(staged.toString());
        ExifTagInventory.Inventory originalTags;
        try (InputStream input = Files.newInputStream(staged, LinkOption.NOFOLLOW_LINKS)) {
            originalTags = ExifTagInventory.inspect(input);
        }
        String packet = XmpDescriptionReader.decode(editor.getAttributeBytes(ExifInterface.TAG_XMP));
        DescriptionConflictGuard.check(staged, packet, desired != null, captureTime != null, gps != null);
        boolean digitized = false;
        PriorEditProvenance prior = null;
        if (captureTime != null) {
            if (!allowMissingExif && !originalTags.tags.containsKey("EXIF:9003")) throw new IOException("Original capture tag is missing");
            if (jobId != null && !XmpDescriptionDraft.readProvenance(packet).isEmpty()) {
                prior = PriorEditProvenance.inspect(editor, originalTags, packet, captureTime);
                digitized = prior.digitized;
            } else digitized = CaptureTimeDraft.checkOriginal(editor, originalTags, packet, captureTime, allowMissingExif);
        }
        XmpDescriptionDraft.Result draft = XmpDescriptionDraft.draft(packet, true, desired);
        boolean timeChanged = captureTime != null && (!captureTime.corrected.equals(editor.getAttribute(ExifInterface.TAG_DATETIME_ORIGINAL))
            || !captureTime.offset.equals(editor.getAttribute(ExifInterface.TAG_OFFSET_TIME_ORIGINAL))
            || digitized && (!captureTime.corrected.equals(editor.getAttribute(ExifInterface.TAG_DATETIME_DIGITIZED))
                || !captureTime.offset.equals(editor.getAttribute(ExifInterface.TAG_OFFSET_TIME_DIGITIZED))));
        boolean gpsChanged = gps != null && !gps.matches(editor);
        FirstEditProvenance provenance = prior == null ? null : prior.previous;
        if (!draft.unchanged || timeChanged || gpsChanged) {
            String proposedPacket = draft.unchanged ? packet : draft.packet;
            if (jobId != null) {
                if (prior == null) {
                    provenance = new FirstEditProvenance(plan, captureTime, jobId, editor, originalTags);
                    proposedPacket = XmpDescriptionDraft.addFirstProvenance(proposedPacket, provenance);
                } else {
                    provenance = prior.next(captureTime, jobId);
                    proposedPacket = XmpDescriptionDraft.updateProvenance(proposedPacket, prior.previous, provenance);
                }
            }
            if (!draft.unchanged || provenance != null) editor.setAttribute(ExifInterface.TAG_XMP, proposedPacket);
            if (timeChanged) {
                editor.setAttribute(ExifInterface.TAG_DATETIME_ORIGINAL, captureTime.corrected);
                editor.setAttribute(ExifInterface.TAG_OFFSET_TIME_ORIGINAL, captureTime.offset);
                if (digitized) {
                    editor.setAttribute(ExifInterface.TAG_DATETIME_DIGITIZED, captureTime.corrected);
                    editor.setAttribute(ExifInterface.TAG_OFFSET_TIME_DIGITIZED, captureTime.offset);
                }
            }
            if (gpsChanged) editor.setLatLong(gps.latitude, gps.longitude);
            if (!originalTags.tags.containsKey("IFD0:0132")) editor.setAttribute(ExifInterface.TAG_DATETIME, null);
            // AndroidX may synthesize unknown-valued defaults while reading.
            // Do not introduce them into files where the fields were absent.
            if (!originalTags.tags.containsKey("IFD0:0112")) editor.setAttribute(ExifInterface.TAG_ORIENTATION, null);
            if (!originalTags.tags.containsKey("EXIF:9208")) editor.setAttribute(ExifInterface.TAG_LIGHT_SOURCE, null);
            held.check();
            editor.saveAttributes();
            try (FileChannel output = FileChannel.open(staged, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)) { output.force(true); }
        }
        if (!VerifiedBackupStore.digest(reference, plan.size).equals(plan.sha256)) throw new IOException("Reference copy changed");
        FirstEditProvenance previous = prior == null ? null : prior.previous;
        StagedDescriptionVerifier.Result result = StagedDescriptionVerifier.verify(directory, reference, staged, desired, captureTime, gps, previous, provenance, allowMissingExif);
        // Dimension normalization and a missing interoperability pointer can
        // appear as unexpected changes. Verify the preservation candidate before publication.
        if (result.status == StagedDescriptionVerifier.Status.MATCHES_DRAFT_WITH_WARNINGS
            || result.status == StagedDescriptionVerifier.Status.REQUIRES_REVIEW
                && result.reason != null && result.reason.startsWith("EXIF metadata changed unexpectedly:")) {
            Path candidate = null;
            held.check();
            try { candidate = OptionalExifPreserver.createCandidate(directory, reference, staged, plan.id); }
            catch (java.nio.file.FileAlreadyExistsException collision) { throw collision; }
            catch (IOException unsupported) { /* Keep the verified draft and its explicit warnings. */ }
            if (candidate != null) {
                StagedDescriptionVerifier.Result preserved = StagedDescriptionVerifier.verify(directory, reference, candidate, desired, captureTime, gps, previous, provenance, allowMissingExif);
                boolean improved = (preserved.status == StagedDescriptionVerifier.Status.MATCHES_DRAFT || preserved.status == StagedDescriptionVerifier.Status.MATCHES_DRAFT_WITH_WARNINGS)
                    && result.warnings.containsAll(preserved.warnings)
                    && (result.status == StagedDescriptionVerifier.Status.REQUIRES_REVIEW || preserved.warnings.size() < result.warnings.size());
                held.check();
                if (improved) {
                    Files.move(candidate, staged, java.nio.file.StandardCopyOption.ATOMIC_MOVE, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                    result = StagedDescriptionVerifier.verify(directory, reference, staged, desired, captureTime, gps, previous, provenance, allowMissingExif);
                    if (!java.util.Objects.equals(result.verifiedSha256, preserved.verifiedSha256) || result.verifiedSize != preserved.verifiedSize)
                        throw new IOException("Preserved draft changed during publication");
                } else Files.delete(candidate);
            }
        }
        if (!VerifiedBackupStore.digest(reference, plan.size).equals(plan.sha256) || checkpoints.inspect(plan) != BackupCheckpointStore.Inspection.MATCHING_CHECKPOINT) throw new IOException("Backup or reference changed during verification");
        return result;
    }
}
