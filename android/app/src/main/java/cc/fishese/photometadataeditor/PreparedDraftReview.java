package cc.fishese.photometadataeditor;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Immutable review data for a verified private draft. A matching review is not
 * a committed transaction or permission to replace a shared-storage source.
 */
final class PreparedDraftReview {
    final BackupPlanStore.Plan source;
    final CaptureTimePlan time;
    final GpsDraft gps;
    final String description, jobId, stagedSha256;
    final long stagedSize;
    final StagedDescriptionVerifier.Status status;
    final List<String> warnings;
    private final Path directory;
    private final BackupCheckpointStore checkpoints;

    private PreparedDraftReview(BackupPlanStore.Plan source, CaptureTimePlan time, GpsDraft gps,
                                String description, String jobId, long stagedSize, String stagedSha256,
                                StagedDescriptionVerifier.Result result, Path directory, BackupCheckpointStore checkpoints) {
        this.source = source;
        this.time = time;
        this.gps = gps;
        this.description = description;
        this.jobId = jobId;
        this.stagedSize = stagedSize;
        this.stagedSha256 = stagedSha256;
        this.status = result.status;
        this.warnings = Collections.unmodifiableList(new ArrayList<>(result.warnings));
        this.directory = directory;
        this.checkpoints = checkpoints;
    }

    static PreparedDraftReview restore(BackupPlanStore.Plan source, CaptureTimePlan time, GpsDraft gps,
                                       String description, String jobId, long stagedSize, String stagedSha256,
                                       StagedDescriptionVerifier.Status status, List<String> warnings,
                                       Path directory, BackupCheckpointStore checkpoints) throws IOException {
        if (source == null || time == null || jobId == null || !jobId.matches("[a-f0-9]{32}")
            || stagedSize < 2 || stagedSha256 == null || !stagedSha256.matches("[a-f0-9]{64}")
            || status == null || status == StagedDescriptionVerifier.Status.REQUIRES_REVIEW || warnings == null
            || directory == null || checkpoints == null)
            throw new IOException("Invalid saved draft review");
        if ((status == StagedDescriptionVerifier.Status.MATCHES_DRAFT_WITH_WARNINGS) != !warnings.isEmpty())
            throw new IOException("Saved warning status differs");
        StagedDescriptionVerifier.Result result = new StagedDescriptionVerifier.Result(status, null, warnings, stagedSize, stagedSha256);
        return new PreparedDraftReview(source, time, gps, description, jobId, stagedSize, stagedSha256, result, directory, checkpoints);
    }

    static PreparedDraftReview prepare(DescriptionStagePreparation staging, BackupCheckpointStore checkpoints,
                                       Path directory, BackupPlanStore.Plan source, CaptureTimePlan time,
                                       GpsDraft gps, String description, String jobId) throws Exception {
        return prepare(staging, checkpoints, directory, source, time, gps, description, jobId, DraftPreparationCheck.NONE);
    }
    static PreparedDraftReview prepare(DescriptionStagePreparation staging, BackupCheckpointStore checkpoints,
                                       Path directory, BackupPlanStore.Plan source, CaptureTimePlan time,
                                       GpsDraft gps, String description, String jobId, DraftPreparationCheck held) throws Exception {
        return prepare(staging, checkpoints, directory, source, time, gps, description, jobId, held, false);
    }
    static PreparedDraftReview prepare(DescriptionStagePreparation staging, BackupCheckpointStore checkpoints,
                                       Path directory, BackupPlanStore.Plan source, CaptureTimePlan time,
                                       GpsDraft gps, String description, String jobId, DraftPreparationCheck held, boolean allowMissingExif) throws Exception {
        if (staging == null || checkpoints == null || directory == null || source == null || time == null || jobId == null)
            throw new IllegalArgumentException("Missing review inputs");
        if (!staging.usesDirectory(directory)) throw new IllegalArgumentException("Review directory does not match staging");
        StagedDescriptionVerifier.Result result = staging.prepare(source, description, time, gps, jobId, held, allowMissingExif);
        if (result.status == StagedDescriptionVerifier.Status.REQUIRES_REVIEW || result.verifiedSha256 == null) throw new IOException("Draft requires review: " + result.reason);
        Path staged = directory.resolve(source.id + ".description.jpg");
        if (!Files.isRegularFile(staged, LinkOption.NOFOLLOW_LINKS)) throw new IOException("Staged draft unavailable");
        PreparedDraftReview review = new PreparedDraftReview(source, time, gps, description, jobId, result.verifiedSize, result.verifiedSha256, result, directory, checkpoints);
        if (!review.matchesPrivateCopies()) throw new IOException("Draft changed during review preparation");
        return review;
    }

    boolean matchesBackup() throws Exception {
        return checkpoints.inspect(source) == BackupCheckpointStore.Inspection.MATCHING_CHECKPOINT;
    }

    boolean matchesPrivateCopies() throws Exception {
        if (!matchesBackup()) return false;
        try {
            Path reference = directory.resolve(source.id + ".reference.jpg");
            if (Files.exists(reference, LinkOption.NOFOLLOW_LINKS)
                && !source.sha256.equals(VerifiedBackupStore.digest(reference, source.size))) return false;
            Path staged = directory.resolve(source.id + ".description.jpg");
            return stagedSha256.equals(VerifiedBackupStore.digest(staged, stagedSize))
                && matchesBackup();
        } catch (IOException invalid) {
            return false;
        }
    }
}
