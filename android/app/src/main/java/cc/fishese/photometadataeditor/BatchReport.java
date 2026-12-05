package cc.fishese.photometadataeditor;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import org.json.JSONArray;
import org.json.JSONObject;

/** A user-requested local snapshot, not proof of current shared-photo contents. */
final class BatchReport {
    static final int MAX_BYTES = 2 * 1024 * 1024;
    private BatchReport() {}

    static String create(BatchHistory.Batch batch, String generatedAt) throws Exception {
        if (batch == null || batch.id == null || !batch.id.matches("[a-f0-9]{32}") || batch.items == null
                || batch.items.isEmpty() || batch.items.size() > 256 || generatedAt == null) throw new IllegalArgumentException("Invalid batch report");
        java.time.Instant.parse(generatedAt);
        JSONObject report = new JSONObject();
        report.put("format", "photo-metadata-editor-batch-report"); report.put("version", 1);
        report.put("generatedAt", generatedAt); report.put("batchId", batch.id);
        report.put("scope", "Recorded results and planned edits; not a full original metadata inventory or proof of current photo contents.");
        if (batch.timestampEvidence == LegacyTimestampQuarantine.Kind.TIMESTAMP_EVIDENCE)
            report.put("timestampEvidenceStatus", "TIMESTAMP_EVIDENCE_REQUIRES_REVIEW");
        else if (batch.timestampEvidence == LegacyTimestampQuarantine.Kind.UNTRUSTED_STORAGE)
            report.put("timestampEvidenceStatus", "STORAGE_UNTRUSTED");
        if (batch.attemptUnavailable) report.put("attemptRecordStatus", BatchHistory.ATTEMPT_UNAVAILABLE);
        else if (batch.attempt != null) {
            JSONObject attempt = new JSONObject(); attempt.put("state", batch.attempt.state.name());
            if (batch.attempt.reason != null) attempt.put("reason", batch.attempt.reason.name());
            if (batch.attempt.reviewId != null) { attempt.put("reviewId", batch.attempt.reviewId); attempt.put("phase", batch.attempt.phase.name()); }
            report.put("lastAttempt", attempt);
        }
        JSONArray photos = new JSONArray(); int total = report.toString().getBytes(StandardCharsets.UTF_8).length;
        for (BatchHistory.Item item : batch.items) {
            if (Thread.currentThread().isInterrupted()) throw new InterruptedException("Batch report cancelled");
            if (item == null || item.id == null || !item.id.matches("[a-f0-9]{32}") || item.state == null) throw new IOException("Invalid batch photo");
            JSONObject photo = new JSONObject(); photo.put("reviewId", item.id); photo.put("recordedState", item.state.name());
            if (item.mtimeStatus != null) photo.put("lastModificationTimeAttempt", item.mtimeStatus);
            if (item.name != null) photo.put("fileName", item.name);
            PreparedDraftReview review = item.review;
            if (review == null) photo.put("planAvailable", false);
            else {
                if (!item.id.equals(review.source.id)) throw new IOException("Batch photo and review differ");
                photo.put("planAvailable", true); photo.put("originalByteCount", review.source.size); photo.put("originalSha256", review.source.sha256);
                photo.put("preparedByteCount", review.stagedSize); photo.put("preparedSha256", review.stagedSha256);
                JSONObject time = new JSONObject(); time.put("originalCameraTime", review.time.original); time.put("correctedCaptureTime", review.time.corrected);
                if (review.time.subseconds != null) time.put("subseconds", review.time.subseconds);
                time.put("timezone", review.time.zone); time.put("offset", review.time.offset); time.put("cameraErrorSeconds", review.time.cameraErrorSeconds);
                photo.put("plannedTime", time);
                JSONObject fileName = new JSONObject();
                fileName.put("action", "notRecorded");
                photo.put("plannedFileName", fileName);
                JSONObject fileModificationTime = new JSONObject();
                fileModificationTime.put("action", item.mtimeStatus == null ? "notRecorded" : "updateRequested");
                fileModificationTime.put("mayChangeOnWrite", true);
                photo.put("plannedFileModificationTime", fileModificationTime);
                JSONObject gps = new JSONObject(); gps.put("action", review.gps == null ? "keep" : "replace");
                if (review.gps != null) { gps.put("latitude", review.gps.latitude); gps.put("longitude", review.gps.longitude); }
                photo.put("plannedLocation", gps);
                JSONObject description = new JSONObject(); description.put("action", review.description == null ? "keep" : "replace");
                if (review.description != null) description.put("value", review.description);
                photo.put("plannedDescription", description);
                JSONArray warnings = new JSONArray(); for (String warning : review.warnings) warnings.put(warning); photo.put("warnings", warnings);
            }
            String encoded = photo.toString();
            if (encoded == null) throw new IOException("Batch report unavailable");
            int length = encoded.getBytes(StandardCharsets.UTF_8).length;
            if (length > MAX_BYTES - total - 2) throw new IOException("Batch report is too large");
            total += length + 1; photos.put(photo);
        }
        report.put("photos", photos); String result = report.toString(2);
        if (result == null || result.getBytes(StandardCharsets.UTF_8).length >= MAX_BYTES) throw new IOException("Batch report is too large");
        return result + "\n";
    }
    /** Writes only a document explicitly returned by Android's create-document picker. */
    static boolean writeSelected(android.content.ContentResolver resolver, android.net.Uri uri, String report) throws Exception {
        if (resolver == null || uri == null || !"content".equals(uri.getScheme()) || report == null) throw new IllegalArgumentException("Selected report document required");
        byte[] bytes = report.getBytes(StandardCharsets.UTF_8);
        if (bytes.length == 0 || bytes.length > MAX_BYTES) throw new IOException("Batch report is too large or empty");
        try (java.io.OutputStream out = resolver.openOutputStream(uri, "wt")) {
            if (out == null) throw new IOException("Selected report document is unavailable");
            out.write(bytes); out.flush();
        }
        // Some document providers grant write but not read access. Report that as unverified.
        try (java.io.InputStream in = resolver.openInputStream(uri)) {
            if (in == null) return false;
            byte[] buffer = new byte[8192]; int position = 0, n;
            while ((n = in.read(buffer)) != -1) {
                if (Thread.currentThread().isInterrupted()) throw new InterruptedException("Report verification interrupted");
                if (n == 0) {
                    int next = in.read();
                    if (next < 0) return position == bytes.length;
                    if (position >= bytes.length || next != (bytes[position] & 0xff)) return false;
                    position++; continue;
                }
                if (n > bytes.length - position) return false;
                for (int i = 0; i < n; i++) if (buffer[i] != bytes[position + i]) return false;
                position += n;
            }
            return position == bytes.length;
        } catch (IOException | SecurityException unavailable) { return false; }
    }
}
