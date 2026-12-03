package cc.fishese.photometadataeditor;

import android.content.ContentValues;
import android.content.Context;
import android.graphics.Bitmap;
import android.net.Uri;
import android.provider.MediaStore;
import androidx.exifinterface.media.ExifInterface;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import java.io.ByteArrayOutputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.Test;
import org.junit.runner.RunWith;
import static org.junit.Assert.*;
import static org.junit.Assume.assumeTrue;

/** Disposable synthetic photo, created only on an explicitly targeted emulator. */
@RunWith(AndroidJUnit4.class)
public class DraftUiFixtureInstrumentedTest {
    private String id() {
        String value = InstrumentationRegistry.getArguments().getString("pmeUiId");
        assumeTrue(value != null && value.matches("[a-f0-9]{32}")); return value;
    }
    private Path marker(Context context, String id) { return context.getCacheDir().toPath().resolve("pme-ui-fixture-" + id + ".txt"); }
    @Test public void create() throws Exception {
        String id = id(); Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        Bitmap bitmap = Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888); ByteArrayOutputStream image = new ByteArrayOutputStream();
        assertTrue(bitmap.compress(Bitmap.CompressFormat.JPEG, 90, image)); bitmap.recycle();
        Path temporary = Files.createTempFile(context.getCacheDir().toPath(), "pme-ui-image-", ".jpg");
        try {
            Files.write(temporary, image.toByteArray());
            ExifInterface exif = new ExifInterface(temporary.toString());
            exif.setAttribute(ExifInterface.TAG_DATETIME_ORIGINAL, "2025:04:13 09:00:00");
            exif.setAttribute(ExifInterface.TAG_SUBSEC_TIME_ORIGINAL, "123");
            exif.saveAttributes();
            ContentValues values = new ContentValues();
            values.put(MediaStore.Images.Media.DISPLAY_NAME, "pme-ui-" + id + ".jpg");
            values.put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg");
            values.put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/PME-Original-Access");
            values.put(MediaStore.Images.Media.IS_PENDING, 1);
            Uri photo = context.getContentResolver().insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values);
            assertNotNull(photo);
            Files.write(marker(context, id), photo.toString().getBytes(StandardCharsets.UTF_8));
            try (OutputStream out = context.getContentResolver().openOutputStream(photo, "w")) {
                assertNotNull(out); out.write(Files.readAllBytes(temporary));
            }
            ContentValues ready = new ContentValues(); ready.put(MediaStore.Images.Media.IS_PENDING, 0);
            assertEquals(1, context.getContentResolver().update(photo, ready, null, null));
        } finally { Files.deleteIfExists(temporary); }
    }
    @Test public void remove() throws Exception {
        String id = id(); Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        Path marker = marker(context, id);
        try {
            Uri photo = Uri.parse(new String(Files.readAllBytes(marker), StandardCharsets.UTF_8));
            context.getContentResolver().delete(photo, null, null);
        } finally { Files.deleteIfExists(marker); }
    }
    @Test public void verifyUnchanged() throws Exception {
        String id = id(); Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        String expected = InstrumentationRegistry.getArguments().getString("pmeExpectedSha");
        assumeTrue(expected != null && expected.matches("[a-f0-9]{64}"));
        Uri photo = Uri.parse(new String(Files.readAllBytes(marker(context, id)), StandardCharsets.UTF_8));
        MediaStoreOriginalSource source = new MediaStoreOriginalSource(context, photo);
        OriginalBackupPreparer.Hints hints = source.hints();
        assertNotNull(hints);
        try (OriginalBackupPreparer.Opened original = source.openOriginal()) {
            assertEquals(expected, OriginalStreamDigest.read(original.stream(), hints.size));
        }
    }
    private Uri fixtureSourceUri(Context context, Uri mediaUri) {
        String raw = InstrumentationRegistry.getArguments().getString("pmeSelectedUri");
        if (raw == null) return mediaUri;
        Uri selected = Uri.parse(raw);
        assertEquals("content", selected.getScheme());
        assertEquals("com.android.providers.media.documents", selected.getAuthority());
        Uri mapped = MediaStore.getMediaUri(context, selected); assertNotNull(mapped);
        assertEquals(android.content.ContentUris.parseId(mediaUri), android.content.ContentUris.parseId(mapped));
        boolean persisted = false;
        for (android.content.UriPermission permission : context.getContentResolver().getPersistedUriPermissions()) {
            if (selected.equals(permission.getUri())) persisted = permission.isReadPermission() && permission.isWritePermission();
        }
        assertTrue("Synthetic selection needs persistent read and write access", persisted);
        return selected;
    }
    @Test public void prepareCommittedRecovery() throws Exception {
        String id = id(); Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        Uri uri = Uri.parse(new String(Files.readAllBytes(marker(context, id)), StandardCharsets.UTF_8));
        DocumentPhotoSource source = new DocumentPhotoSource(context, fixtureSourceUri(context, uri));
        assertEquals("pme-ui-" + id + ".jpg", source.name());
        OriginalBackupPreparer.Hints hints = source.hints(); assertNotNull(hints);
        String hash; try (OriginalBackupPreparer.Opened original = source.openOriginal()) { hash = OriginalStreamDigest.read(original.stream(), original.size()); }
        Files.write(context.getCacheDir().toPath().resolve("pme-ui-original-" + id + ".sha"), hash.getBytes(StandardCharsets.US_ASCII));
        Path root = context.getFilesDir().toPath().resolve("private-draft-reviews");
        PrivateDraftWorkflow workflow = new PrivateDraftWorkflow(root);
        BackupPlanStore.Plan plan = new BackupPlanStore.Plan(id, source.uri(), source.name(), hints.size, hints.modified, hash);
        CaptureTimePlan time = CaptureTimePlan.create("2025:04:13 09:00:00", "123", 10, "Asia/Singapore", true, null);
        PreparedDraftReview review = workflow.prepare(plan, source, time, null, "Synthetic UI recovery", "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb", PrivateDraftWorkflow.requiredBytes(hints.size));
        if ("true".equals(InstrumentationRegistry.getArguments().getString("pmeDraftOnly"))) return;
        BackupPlanStore plans = new BackupPlanStore(root.resolve("plans"));
        VerifiedBackupStore backups = new VerifiedBackupStore(root.resolve("backups"));
        BackupCheckpointStore checkpoints = new BackupCheckpointStore(root.resolve("checkpoints"), new BackupPreparation(plans, backups));
        DraftReviewStore reviews = new DraftReviewStore(root.resolve("reviews"), root.resolve("stages"), plans, checkpoints);
        assertEquals(SafePhotoWriter.Result.COMMITTED, new SafePhotoWriter(root.resolve("stages"), reviews, new EditJournalStore(root.resolve("journals")))
            .apply(id, source, SafePhotoWriter.confirmationToken(review)));
    }
    @Test public void verifyPickedMediaDocumentIdentity() throws Exception {
        String fixture = id(); Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        String selectedRaw = InstrumentationRegistry.getArguments().getString("pmeSelectedUri");
        assumeTrue(selectedRaw != null);
        Uri selected = Uri.parse(selectedRaw);
        assertEquals("com.android.providers.media.documents", selected.getAuthority());
        Uri media = MediaStore.getMediaUri(context, selected); assertNotNull(media);
        Uri expected = Uri.parse(new String(Files.readAllBytes(marker(context, fixture)), StandardCharsets.UTF_8));
        assertEquals(android.content.ContentUris.parseId(expected), android.content.ContentUris.parseId(media));
        boolean persisted = false;
        for (android.content.UriPermission permission : context.getContentResolver().getPersistedUriPermissions()) {
            if (selected.equals(permission.getUri())) persisted = permission.isReadPermission() && permission.isWritePermission();
        }
        assertTrue("Synthetic selection needs persistent read and write access", persisted);
        DocumentPhotoSource picked = new DocumentPhotoSource(context, selected), mapped = new DocumentPhotoSource(context, media);
        assertEquals("pme-ui-" + fixture + ".jpg", picked.name()); assertEquals(picked.name(), mapped.name());
        assertEquals("Picked and mapped file identities differ", picked.writableIdentity().key(), mapped.writableIdentity().key());
        assertEquals("Picked and original-media file identities differ", picked.writableIdentity().key(), mapped.originalIdentity().key());
        try (OriginalBackupPreparer.Opened first = picked.openOriginal(); OriginalBackupPreparer.Opened second = mapped.openOriginal()) {
            assertEquals(first.size(), second.size());
            assertEquals(OriginalStreamDigest.read(first.stream(), first.size()), OriginalStreamDigest.read(second.stream(), second.size()));
        }
    }
    @Test public void verifyPickedMediaDocumentEdit() throws Exception {
        String fixture = id(); Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        assertNotNull("Pass the original picker document URI", InstrumentationRegistry.getArguments().getString("pmeSelectedUri"));
        Uri media = Uri.parse(new String(Files.readAllBytes(marker(context, fixture)), StandardCharsets.UTF_8));
        DocumentPhotoSource source = new DocumentPhotoSource(context, fixtureSourceUri(context, media));
        Path root = context.getFilesDir().toPath().resolve("private-draft-reviews");
        BackupPlanStore plans = new BackupPlanStore(root.resolve("plans")); VerifiedBackupStore backups = new VerifiedBackupStore(root.resolve("backups"));
        BackupCheckpointStore checkpoints = new BackupCheckpointStore(root.resolve("checkpoints"), new BackupPreparation(plans, backups));
        DraftReviewStore reviews = new DraftReviewStore(root.resolve("reviews"), root.resolve("stages"), plans, checkpoints);
        EditJournalStore journals = new EditJournalStore(root.resolve("journals")); PreparedDraftReview review = reviews.read(fixture);
        assertEquals("pme-ui-" + fixture + ".jpg", source.name());
        assertEquals(source.uri(), review.source.sourceUri);
        assertEquals(EditJournalStore.State.COMMITTED, new PhotoWriteRecovery(reviews, journals, backups).inspect(fixture, source).state);
        assertNotEquals(review.source.sha256, review.stagedSha256);
        for (DocumentPhotoSource observed : new DocumentPhotoSource[]{source, new DocumentPhotoSource(context, media)}) {
            try (OriginalBackupPreparer.Opened current = observed.openOriginal()) {
                assertEquals(review.stagedSize, current.size());
                assertEquals(review.stagedSha256, OriginalStreamDigest.read(current.stream(), current.size()));
            }
            try (OriginalBackupPreparer.Opened current = observed.openOriginal()) {
                ExifInterface exif = new ExifInterface(current.stream());
                assertEquals("2025:04:13 08:59:50", exif.getAttribute(ExifInterface.TAG_DATETIME_ORIGINAL));
                assertEquals("123", exif.getAttribute(ExifInterface.TAG_SUBSEC_TIME_ORIGINAL));
                assertEquals("+08:00", exif.getAttribute(ExifInterface.TAG_OFFSET_TIME_ORIGINAL));
                String xmp = exif.getAttribute(ExifInterface.TAG_XMP);
                assertNotNull(xmp);
                assertTrue(xmp.contains("Synthetic UI recovery"));
            }
        }
    }
    @Test public void writeAndRestorePickedMediaDocument() throws Exception {
        String fixture = id(); Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        String selectedRaw = InstrumentationRegistry.getArguments().getString("pmeSelectedUri"); assumeTrue(selectedRaw != null);
        Uri selected = Uri.parse(selectedRaw); assertEquals("com.android.providers.media.documents", selected.getAuthority());
        Uri expected = Uri.parse(new String(Files.readAllBytes(marker(context, fixture)), StandardCharsets.UTF_8));
        Uri mapped = MediaStore.getMediaUri(context, selected); assertNotNull(mapped);
        assertEquals(android.content.ContentUris.parseId(expected), android.content.ContentUris.parseId(mapped));
        DocumentPhotoSource source = new DocumentPhotoSource(context, selected), mediaSource = new DocumentPhotoSource(context, mapped);
        assertEquals("pme-ui-" + fixture + ".jpg", source.name());
        OriginalBackupPreparer.Hints hints = source.hints(); assertNotNull(hints);
        String originalHash;
        try (OriginalBackupPreparer.Opened original = source.openOriginal()) { originalHash = OriginalStreamDigest.read(original.stream(), original.size()); }
        Path root = Files.createTempDirectory(context.getCacheDir().toPath(), "pme-picker-writer-"); boolean safe = false;
        BackupPlanStore.Plan plan = new BackupPlanStore.Plan(fixture, selectedRaw, source.name(), hints.size, hints.modified, originalHash);
        BackupPlanStore plans = new BackupPlanStore(root.resolve("plans")); VerifiedBackupStore backups = new VerifiedBackupStore(root.resolve("backups"));
        BackupCheckpointStore checkpoints = new BackupCheckpointStore(root.resolve("checkpoints"), new BackupPreparation(plans, backups));
        DraftReviewStore reviews = new DraftReviewStore(root.resolve("reviews"), root.resolve("stages"), plans, checkpoints);
        EditJournalStore journals = new EditJournalStore(root.resolve("journals")); PhotoWriteRecovery recovery = new PhotoWriteRecovery(reviews, journals, backups);
        try {
            ConfirmedBatchExecutor.Resolved resolved = new AndroidBatchSourceResolver(context).resolve(plan);
            assertEquals(source.writableIdentity().key(), resolved.physicalIdentity);
            CaptureTimePlan time = CaptureTimePlan.create("2025:04:13 09:00:00", "123", 10, "Asia/Singapore", true, null);
            PreparedDraftReview review = new PrivateDraftWorkflow(root).prepare(plan, source, time, null, "Synthetic picker test",
                "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb", PrivateDraftWorkflow.requiredBytes(hints.size));
            AndroidBatchWorkflow batch = new AndroidBatchWorkflow(context, root);
            String aliasId = java.util.UUID.randomUUID().toString().replace("-", "");
            OriginalBackupPreparer.Hints mediaHints = mediaSource.hints(); assertNotNull(mediaHints);
            BackupPlanStore.Plan aliasPlan = new BackupPlanStore.Plan(aliasId, mapped.toString(), mediaSource.name(), mediaHints.size, mediaHints.modified, originalHash);
            new PrivateDraftWorkflow(root).prepare(aliasPlan, mediaSource, time, null, "Synthetic picker test",
                "cccccccccccccccccccccccccccccccc", PrivateDraftWorkflow.requiredBytes(mediaHints.size));
            String duplicateBatch = java.util.UUID.randomUUID().toString().replace("-", "");
            assertThrows(java.io.IOException.class, () -> batch.prepare(duplicateBatch, java.util.Arrays.asList(fixture, aliasId)));
            assertFalse(journals.hasEvidence(fixture)); assertFalse(journals.hasEvidence(aliasId));
            BackupPlanStore.Plan wrongType = new BackupPlanStore.Plan(aliasId, "content://com.android.providers.media.documents/document/video%3A24", source.name(), hints.size, hints.modified, originalHash);
            assertThrows(java.io.IOException.class, () -> new AndroidBatchSourceResolver(context).resolve(wrongType));
            String batchId = java.util.UUID.randomUUID().toString().replace("-", "");
            AndroidBatchWorkflow.Preview preview = batch.prepare(batchId, java.util.Collections.singletonList(fixture));
            batch.confirm(batchId, preview.plan.token);
            ConfirmedBatchExecutor.Result applied = batch.execute(batchId, () -> false, null);
            assertEquals(ConfirmedBatchExecutor.Status.COMMITTED, applied.items.get(0).status);
            for (DocumentPhotoSource observed : new DocumentPhotoSource[]{source, mediaSource}) try (OriginalBackupPreparer.Opened current = observed.openOriginal()) {
                assertEquals(review.stagedSha256, OriginalStreamDigest.read(current.stream(), current.size()));
            }
            assertEquals(GalleryRefresher.Result.SCANNED, batch.refreshRecordedPhoto(fixture, plan.sourceUri, EditJournalStore.State.COMMITTED));
        } finally {
            if (journals.hasEvidence(fixture)) {
                PhotoWriteRecovery.Observation state = recovery.inspect(fixture, source);
                if (state.state == EditJournalStore.State.PREPARED) recovery.abortPrepared(fixture, source, state);
                else if (state.state != EditJournalStore.State.RESTORED && state.state != EditJournalStore.State.ABORTED) recovery.restore(fixture, source, state);
            }
            for (DocumentPhotoSource observed : new DocumentPhotoSource[]{source, mediaSource}) try (OriginalBackupPreparer.Opened current = observed.openOriginal()) {
                assertEquals(originalHash, OriginalStreamDigest.read(current.stream(), current.size()));
            }
            safe = true;
            if (safe) try (java.util.stream.Stream<Path> paths = Files.walk(root)) {
                for (Path path : (Iterable<Path>) paths.sorted(java.util.Comparator.reverseOrder())::iterator) Files.delete(path);
            }
        }
    }
    @Test public void releasePickedMediaDocument() throws Exception {
        String fixture = id(); Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        String selectedRaw = InstrumentationRegistry.getArguments().getString("pmeSelectedUri"); assumeTrue(selectedRaw != null);
        Uri selected = Uri.parse(selectedRaw), expected = Uri.parse(new String(Files.readAllBytes(marker(context, fixture)), StandardCharsets.UTF_8));
        assertEquals("com.android.providers.media.documents", selected.getAuthority());
        Uri media = MediaStore.getMediaUri(context, selected); assertNotNull(media);
        assertEquals(android.content.ContentUris.parseId(expected), android.content.ContentUris.parseId(media));
        for (android.content.UriPermission permission : context.getContentResolver().getPersistedUriPermissions()) {
            if (!selected.equals(permission.getUri())) continue;
            int flags = (permission.isReadPermission() ? android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION : 0)
                | (permission.isWritePermission() ? android.content.Intent.FLAG_GRANT_WRITE_URI_PERMISSION : 0);
            if (flags != 0) context.getContentResolver().releasePersistableUriPermission(selected, flags);
        }
    }
    @Test public void prepareFailedPreflightBatch() throws Exception {
        String first = id(), second = InstrumentationRegistry.getArguments().getString("pmeSecondId");
        assertTrue(second != null && second.matches("[a-f0-9]{32}") && !second.equals(first));
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        Path root = context.getFilesDir().toPath().resolve("private-draft-reviews");
        for (String item : new String[]{first, second}) {
            Uri uri = Uri.parse(new String(Files.readAllBytes(marker(context, item)), StandardCharsets.UTF_8));
            assertEquals("pme-ui-" + item + ".jpg", new DocumentPhotoSource(context, uri).name());
        }
        BackupPlanStore plans = new BackupPlanStore(root.resolve("plans")); VerifiedBackupStore backups = new VerifiedBackupStore(root.resolve("backups"));
        BackupCheckpointStore checkpoints = new BackupCheckpointStore(root.resolve("checkpoints"), new BackupPreparation(plans, backups));
        DraftReviewStore reviews = new DraftReviewStore(root.resolve("reviews"), root.resolve("stages"), plans, checkpoints);
        EditJournalStore journals = new EditJournalStore(root.resolve("journals"));
        ConfirmedBatchPlanStore batches = new ConfirmedBatchPlanStore(root.resolve("batches"), reviews, journals);
        String batch = java.util.UUID.randomUUID().toString().replace("-", "");
        ConfirmedBatchPlanStore.Plan plan = batches.create(batch, java.util.Arrays.asList(first, second)); batches.confirm(batch, plan.token);
        AndroidBatchSourceResolver resolver = new AndroidBatchSourceResolver(context);
        BatchOutcomeStore outcomes = new BatchOutcomeStore(root.resolve("outcomes"));
        ConfirmedBatchExecutor executor = new ConfirmedBatchExecutor(batches, reviews, journals,
            new SafePhotoWriter(root.resolve("stages"), reviews, journals), outcomes, new CommittedHistoryStore(root, reviews, journals, backups));
        ConfirmedBatchExecutor.PreflightStopped stopped = assertThrows(ConfirmedBatchExecutor.PreflightStopped.class,
            () -> executor.execute(batch, source -> {
                if (source.id.equals(second)) throw new SecurityException("Synthetic permission refusal");
                return resolver.resolve(source);
            }, () -> false, null));
        assertEquals(second, stopped.reviewId);
        assertEquals(BatchStopReason.SOURCE_ACCESS_UNAVAILABLE, stopped.reason);
        assertFalse(journals.hasEvidence(first)); assertFalse(journals.hasEvidence(second));
        assertFailedPreflightAttempt(outcomes.attempts().read(plan), second);
    }
    private static void assertFailedPreflightAttempt(BatchAttemptStore.Attempt attempt, String reviewId) {
        assertNotNull(attempt);
        assertEquals(BatchAttemptStore.State.NEEDS_REVIEW, attempt.state);
        assertEquals(BatchAttemptStore.Phase.PREFLIGHT, attempt.phase);
        assertEquals(reviewId, attempt.reviewId);
        assertEquals(BatchStopReason.SOURCE_ACCESS_UNAVAILABLE, attempt.reason);
    }
    @Test public void removeFailedPreflightBatch() throws Exception {
        String first = id(), second = InstrumentationRegistry.getArguments().getString("pmeSecondId");
        assertTrue(second != null && second.matches("[a-f0-9]{32}") && !second.equals(first));
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        Path root = context.getFilesDir().toPath().resolve("private-draft-reviews");
        BackupPlanStore plans = new BackupPlanStore(root.resolve("plans")); VerifiedBackupStore backups = new VerifiedBackupStore(root.resolve("backups"));
        BackupCheckpointStore checkpoints = new BackupCheckpointStore(root.resolve("checkpoints"), new BackupPreparation(plans, backups));
        DraftReviewStore reviews = new DraftReviewStore(root.resolve("reviews"), root.resolve("stages"), plans, checkpoints);
        EditJournalStore journals = new EditJournalStore(root.resolve("journals"));
        Path directory = root.resolve("batches");
        ConfirmedBatchPlanStore batches = new ConfirmedBatchPlanStore(directory, reviews, journals);
        BatchOutcomeStore outcomes = new BatchOutcomeStore(root.resolve("outcomes"));
        java.util.List<String> fixtureBatches = new java.util.ArrayList<>();
        // A prior setup may have saved its stopped attempt before failing an assertion.
        for (String batch : batches.confirmedIds()) {
            ConfirmedBatchPlanStore.Plan plan = batches.read(batch);
            if (plan.entries.size() != 2 || !first.equals(plan.entries.get(0).reviewId) || !second.equals(plan.entries.get(1).reviewId)) continue;
            plan = batches.readConfirmed(batch);
            assertFailedPreflightAttempt(outcomes.attempts().read(plan), second);
            for (ConfirmedBatchPlanStore.Entry entry : plan.entries) assertNull(outcomes.read(plan, entry));
            fixtureBatches.add(batch);
        }
        assertFalse("Expected a stopped synthetic preflight batch", fixtureBatches.isEmpty());
        assertFalse(journals.hasEvidence(first)); assertFalse(journals.hasEvidence(second));
        for (String item : new String[]{first, second}) {
            Uri uri = Uri.parse(new String(Files.readAllBytes(marker(context, item)), StandardCharsets.UTF_8));
            DocumentPhotoSource source = new DocumentPhotoSource(context, uri); assertEquals("pme-ui-" + item + ".jpg", source.name());
            String hash = new String(Files.readAllBytes(context.getCacheDir().toPath().resolve("pme-ui-original-" + item + ".sha")), StandardCharsets.US_ASCII);
            try (OriginalBackupPreparer.Opened read = source.openOriginal()) { assertEquals(hash, OriginalStreamDigest.read(read.stream(), read.size())); }
        }
        for (String batch : fixtureBatches) {
            Files.delete(directory.resolve(batch + ".confirmed")); Files.delete(directory.resolve(batch + ".batch"));
            Files.deleteIfExists(directory.resolve(batch + ".lock")); Files.delete(root.resolve("attempts").resolve(batch + ".attempt"));
        }
        verifyDraftAndRemove(first); verifyDraftAndRemove(second);
        Files.deleteIfExists(context.getCacheDir().toPath().resolve("pme-failed-" + first + ".txt"));
    }
    @Test public void preparePartiallyCompletedBatch() throws Exception {
        String first = id(), second = InstrumentationRegistry.getArguments().getString("pmeSecondId");
        assertTrue(second != null && second.matches("[a-f0-9]{32}") && !second.equals(first));
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        Path root = context.getFilesDir().toPath().resolve("private-draft-reviews");
        AndroidBatchWorkflow workflow = new AndroidBatchWorkflow(context, root);
        String batch = java.util.UUID.randomUUID().toString().replace("-", "");
        AndroidBatchWorkflow.Preview preview = workflow.prepare(batch, java.util.Arrays.asList(first, second));
        workflow.confirm(batch, preview.plan.token);
        java.util.concurrent.atomic.AtomicBoolean stop = new java.util.concurrent.atomic.AtomicBoolean();
        ConfirmedBatchExecutor.Result result = workflow.execute(batch, stop::get, (operation, item) -> stop.set(true));
        assertTrue(result.cancelled); assertEquals(1, result.items.size()); assertEquals(ConfirmedBatchExecutor.Status.COMMITTED, result.items.get(0).status);
        BatchHistory.Batch saved = workflow.history().inspect(batch);
        assertEquals(BatchHistory.State.COMMITTED, saved.items.get(0).state); assertEquals(BatchHistory.State.PENDING, saved.items.get(1).state);
        Files.write(context.getCacheDir().toPath().resolve("pme-resume-" + first + ".txt"), (second + "\n" + batch).getBytes(StandardCharsets.US_ASCII));
    }
    @Test public void restoreAndRemoveResumedBatch() throws Exception {
        String first = id(), second = InstrumentationRegistry.getArguments().getString("pmeSecondId");
        assertTrue(second != null && second.matches("[a-f0-9]{32}") && !second.equals(first));
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        Path marker = context.getCacheDir().toPath().resolve("pme-resume-" + first + ".txt");
        String[] saved = new String(Files.readAllBytes(marker), StandardCharsets.US_ASCII).split("\\n");
        assertEquals(2, saved.length); assertEquals(second, saved[0]); String batch = saved[1]; assertTrue(batch.matches("[a-f0-9]{32}"));
        Path root = context.getFilesDir().toPath().resolve("private-draft-reviews");
        BackupPlanStore plans = new BackupPlanStore(root.resolve("plans")); VerifiedBackupStore backups = new VerifiedBackupStore(root.resolve("backups"));
        BackupCheckpointStore checkpoints = new BackupCheckpointStore(root.resolve("checkpoints"), new BackupPreparation(plans, backups));
        DraftReviewStore reviews = new DraftReviewStore(root.resolve("reviews"), root.resolve("stages"), plans, checkpoints);
        EditJournalStore journals = new EditJournalStore(root.resolve("journals")); PhotoWriteRecovery recovery = new PhotoWriteRecovery(reviews, journals, backups);
        String[] ids = {first, second};
        for (String item : ids) {
            Uri uri = Uri.parse(new String(Files.readAllBytes(marker(context, item)), StandardCharsets.UTF_8));
            DocumentPhotoSource source = new DocumentPhotoSource(context, uri);
            PhotoWriteRecovery.Observation observation = recovery.inspect(item, source); assertEquals(EditJournalStore.State.COMMITTED, observation.state);
            recovery.restore(item, source, observation);
            String expected = new String(Files.readAllBytes(context.getCacheDir().toPath().resolve("pme-ui-original-" + item + ".sha")), StandardCharsets.US_ASCII);
            try (OriginalBackupPreparer.Opened original = source.openOriginal()) { assertEquals(expected, OriginalStreamDigest.read(original.stream(), original.size())); }
        }
        for (String item : ids) Files.deleteIfExists(root.resolve("outcomes").resolve(batch + "." + item + ".outcome"));
        Files.deleteIfExists(root.resolve("batches").resolve(batch + ".confirmed")); Files.deleteIfExists(root.resolve("batches").resolve(batch + ".batch"));
        Files.deleteIfExists(root.resolve("batches").resolve(batch + ".lock")); Files.deleteIfExists(root.resolve("attempts").resolve(batch + ".attempt"));
        for (String item : ids) {
            Uri uri = Uri.parse(new String(Files.readAllBytes(marker(context, item)), StandardCharsets.UTF_8));
            discardFixtureDraft(root, item, journals);
            assertEquals(1, context.getContentResolver().delete(uri, null, null)); Files.delete(marker(context, item));
            Files.delete(context.getCacheDir().toPath().resolve("pme-ui-original-" + item + ".sha"));
        }
        Files.delete(marker);
    }
    @Test public void verifyBatchReview() throws Exception {
        String fixture = id(); Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        Path root = context.getFilesDir().toPath().resolve("private-draft-reviews");
        String batch = java.util.UUID.randomUUID().toString().replace("-", "");
        try {
            AndroidBatchWorkflow.Preview preview = new AndroidBatchWorkflow(context, root).prepare(batch, java.util.Collections.singletonList(fixture));
            assertEquals(1, preview.reviews.size()); assertEquals(fixture, preview.reviews.get(0).source.id);
        } finally {
            Files.deleteIfExists(root.resolve("batches").resolve(batch + ".batch"));
            Files.deleteIfExists(root.resolve("batches").resolve(batch + ".lock"));
        }
    }
    @Test public void removeFixtureBatchPlans() throws Exception {
        String fixture = id(); Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        Path root = context.getFilesDir().toPath().resolve("private-draft-reviews");
        BackupPlanStore plans = new BackupPlanStore(root.resolve("plans")); VerifiedBackupStore backups = new VerifiedBackupStore(root.resolve("backups"));
        BackupCheckpointStore checkpoints = new BackupCheckpointStore(root.resolve("checkpoints"), new BackupPreparation(plans, backups));
        DraftReviewStore reviews = new DraftReviewStore(root.resolve("reviews"), root.resolve("stages"), plans, checkpoints);
        EditJournalStore journals = new EditJournalStore(root.resolve("journals"));
        Path directory = root.resolve("batches"); ConfirmedBatchPlanStore batches = new ConfirmedBatchPlanStore(directory, reviews, journals);
        try (java.nio.file.DirectoryStream<Path> paths = Files.newDirectoryStream(directory, "*.batch")) {
            for (Path path : paths) {
                String name = path.getFileName().toString();
                if (!name.matches("[a-f0-9]{32}\\.batch")) continue;
                String batch = name.substring(0, 32); ConfirmedBatchPlanStore.Plan plan = batches.read(batch);
                if (plan.entries.size() != 1 || !fixture.equals(plan.entries.get(0).reviewId)) continue;
                assertFalse("Confirmed batches are retained", Files.exists(directory.resolve(batch + ".confirmed")));
                Files.delete(path); Files.deleteIfExists(directory.resolve(batch + ".lock"));
            }
        }
    }
    @Test public void removeFixtureCompletedBatchPlans() throws Exception {
        String fixture = id(); Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        String second = InstrumentationRegistry.getArguments().getString("pmeSecondId");
        assertTrue(second == null || (second.matches("[a-f0-9]{32}") && !fixture.equals(second)));
        java.util.List<String> fixtures = second == null ? java.util.Collections.singletonList(fixture) : java.util.Arrays.asList(fixture, second);
        Path root = context.getFilesDir().toPath().resolve("private-draft-reviews");
        BackupPlanStore plans = new BackupPlanStore(root.resolve("plans")); VerifiedBackupStore backups = new VerifiedBackupStore(root.resolve("backups"));
        BackupCheckpointStore checkpoints = new BackupCheckpointStore(root.resolve("checkpoints"), new BackupPreparation(plans, backups));
        DraftReviewStore reviews = new DraftReviewStore(root.resolve("reviews"), root.resolve("stages"), plans, checkpoints);
        EditJournalStore journals = new EditJournalStore(root.resolve("journals"));
        for (String item : fixtures) {
            PreparedDraftReview review = reviews.readForCleanup(item);
            try (EditJournalStore.Guard guard = journals.acquire(item)) {
                EditJournalStore.State state = journals.read(guard, review).last();
                assertTrue(state == EditJournalStore.State.RESTORED || state == EditJournalStore.State.COMMITTED_CLEANED);
            }
        }
        Path directory = root.resolve("batches"); ConfirmedBatchPlanStore batches = new ConfirmedBatchPlanStore(directory, reviews, journals);
        try (java.nio.file.DirectoryStream<Path> paths = Files.newDirectoryStream(directory, "*.batch")) {
            for (Path path : paths) {
                String name = path.getFileName().toString(); if (!name.matches("[a-f0-9]{32}\\.batch")) continue;
                String batch = name.substring(0, 32); ConfirmedBatchPlanStore.Plan plan = batches.read(batch);
                if (plan.entries.size() != fixtures.size() || !plan.entries.stream().allMatch(entry -> fixtures.contains(entry.reviewId))) continue;
                for (String item : fixtures) Files.deleteIfExists(root.resolve("outcomes").resolve(batch + "." + item + ".outcome"));
                Files.deleteIfExists(root.resolve("attempts").resolve(batch + ".attempt"));
                Files.deleteIfExists(directory.resolve(batch + ".confirmed")); Files.delete(path);
                Files.deleteIfExists(directory.resolve(batch + ".lock"));
            }
        }
    }
    @Test public void verifyDraftAndRemove() throws Exception { verifyDraftAndRemove(id()); }
    private void verifyDraftAndRemove(String id) throws Exception {
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        Uri uri = Uri.parse(new String(Files.readAllBytes(marker(context, id)), StandardCharsets.UTF_8));
        String hash = new String(Files.readAllBytes(context.getCacheDir().toPath().resolve("pme-ui-original-" + id + ".sha")), StandardCharsets.US_ASCII);
        DocumentPhotoSource source = new DocumentPhotoSource(context, fixtureSourceUri(context, uri));
        assertEquals("pme-ui-" + id + ".jpg", source.name());
        try (OriginalBackupPreparer.Opened original = source.openOriginal()) { assertEquals(hash, OriginalStreamDigest.read(original.stream(), original.size())); }
        new PrivateDraftWorkflow(context.getFilesDir().toPath().resolve("private-draft-reviews")).discard(id, source);
        assertEquals(1, context.getContentResolver().delete(uri, null, null));
        Files.delete(marker(context, id));
        Files.delete(context.getCacheDir().toPath().resolve("pme-ui-original-" + id + ".sha"));
    }
    private static void discardFixtureDraft(Path root, String id, EditJournalStore journals) throws Exception {
        try (EditJournalStore.OperationGuard operation = journals.acquireOperation()) {
            try (EditJournalStore.Guard guard = journals.acquire(id)) {
                PrivateDraftInventory.discard(root, id, operation, guard);
            }
            try (java.nio.file.DirectoryStream<Path> files = Files.newDirectoryStream(root.resolve("journals"), id + ".*")) {
                for (Path file : files) Files.delete(file);
            }
            Files.deleteIfExists(root.resolve("committed-history").resolve(id + ".history"));
        }
    }

    @Test public void verifyCommittedCleanedAndRemove() throws Exception {
        String id = id(); Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        Uri uri = Uri.parse(new String(Files.readAllBytes(marker(context, id)), StandardCharsets.UTF_8));
        DocumentPhotoSource source = new DocumentPhotoSource(context, uri);
        Path root = context.getFilesDir().toPath().resolve("private-draft-reviews");
        BackupPlanStore plans = new BackupPlanStore(root.resolve("plans")); VerifiedBackupStore backups = new VerifiedBackupStore(root.resolve("backups"));
        BackupCheckpointStore checkpoints = new BackupCheckpointStore(root.resolve("checkpoints"), new BackupPreparation(plans, backups));
        DraftReviewStore reviews = new DraftReviewStore(root.resolve("reviews"), root.resolve("stages"), plans, checkpoints);
        EditJournalStore journals = new EditJournalStore(root.resolve("journals")); PreparedDraftReview review = reviews.readForCleanup(id);
        assertEquals(EditJournalStore.State.COMMITTED_CLEANED, new PhotoWriteRecovery(reviews, journals, backups).inspect(id, source).state);
        assertFalse(backups.hasData(id)); assertFalse(backups.hasRecord(id));
        try (OriginalBackupPreparer.Opened current = source.openOriginal()) {
            assertEquals(review.stagedSize, current.size()); assertEquals(review.stagedSha256, OriginalStreamDigest.read(current.stream(), current.size()));
        }
        discardFixtureDraft(root, id, journals);
        assertEquals(1, context.getContentResolver().delete(uri, null, null));
        Files.delete(marker(context, id)); Files.delete(context.getCacheDir().toPath().resolve("pme-ui-original-" + id + ".sha"));
    }
    @Test public void verifyRecoveredAndRemove() throws Exception {
        String id = id(); Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        Uri uri = Uri.parse(new String(Files.readAllBytes(marker(context, id)), StandardCharsets.UTF_8));
        String hash = new String(Files.readAllBytes(context.getCacheDir().toPath().resolve("pme-ui-original-" + id + ".sha")), StandardCharsets.US_ASCII);
        DocumentPhotoSource source = new DocumentPhotoSource(context, fixtureSourceUri(context, uri));
        assertEquals("pme-ui-" + id + ".jpg", source.name());
        try (OriginalBackupPreparer.Opened original = source.openOriginal()) { assertEquals(hash, OriginalStreamDigest.read(original.stream(), original.size())); }
        Path root = context.getFilesDir().toPath().resolve("private-draft-reviews");
        BackupPlanStore plans = new BackupPlanStore(root.resolve("plans"));
        VerifiedBackupStore backups = new VerifiedBackupStore(root.resolve("backups"));
        BackupCheckpointStore checkpoints = new BackupCheckpointStore(root.resolve("checkpoints"), new BackupPreparation(plans, backups));
        DraftReviewStore reviews = new DraftReviewStore(root.resolve("reviews"), root.resolve("stages"), plans, checkpoints);
        EditJournalStore journals = new EditJournalStore(root.resolve("journals"));
        boolean cleaned = "true".equals(InstrumentationRegistry.getArguments().getString("pmeUiExpectCleaned"));
        assertEquals(cleaned ? EditJournalStore.State.CLEANED : EditJournalStore.State.RESTORED,
            new PhotoWriteRecovery(reviews, journals, backups).inspect(id, source).state);
        if (cleaned) { assertFalse(backups.hasData(id)); assertFalse(backups.hasRecord(id)); }
        discardFixtureDraft(root, id, journals);
        assertEquals(1, context.getContentResolver().delete(uri, null, null));
        Files.delete(marker(context, id));
        Files.delete(context.getCacheDir().toPath().resolve("pme-ui-original-" + id + ".sha"));
    }
}
