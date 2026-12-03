package cc.fishese.photometadataeditor;

import android.content.Context;
import android.graphics.Bitmap;
import android.media.MediaScannerConnection;
import android.net.Uri;
import android.provider.DocumentsContract;
import android.provider.MediaStore;
import androidx.exifinterface.media.ExifInterface;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import androidx.test.core.app.ActivityScenario;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.Test;
import org.junit.runner.RunWith;
import static org.junit.Assert.*;
import static org.junit.Assume.assumeTrue;

/** Process-interruption tests limited to a unique synthetic file in testexif. */
@RunWith(AndroidJUnit4.class)
public class PhoneProviderRestartInstrumentedTest {
    private static final String EXTERNAL_DOCUMENTS = "com.android.externalstorage.documents";
    private static final String MEDIA_DOCUMENTS = "com.android.providers.media.documents";
    private static final String PHONE_TEST_PATH = "/storage/emulated/0/testexif/";
    private Context context() { return InstrumentationRegistry.getInstrumentation().getTargetContext(); }
    private String id() {
        assumeTrue("true".equals(InstrumentationRegistry.getArguments().getString("pmePhoneTest")));
        String id = InstrumentationRegistry.getArguments().getString("pmeFixtureId");
        assertTrue("Unique fixture ID required", id != null && id.matches("[a-f0-9]{32}")); return id;
    }
    private Path root(String id) { return context().getCacheDir().toPath().resolve("pme-phone-process-" + id); }
    private String name(String id) { return "pme-phone-process-" + id + ".jpg"; }
    private Uri sourceUri(String id) throws Exception {
        Uri uri = Uri.parse(new String(Files.readAllBytes(root(id).resolve("uri.txt")), StandardCharsets.UTF_8));
        assertEquals("com.android.externalstorage.documents", uri.getAuthority());
        assertEquals("primary:testexif/" + name(id), DocumentsContract.getDocumentId(uri));
        return uri;
    }
    private static final class Stores {
        final BackupPlanStore plans; final VerifiedBackupStore backups; final DraftReviewStore reviews; final EditJournalStore journals;
        Stores(Path work) throws Exception {
            plans = new BackupPlanStore(work.resolve("plans")); backups = new VerifiedBackupStore(work.resolve("backups"));
            BackupCheckpointStore checkpoints = new BackupCheckpointStore(work.resolve("checkpoints"), new BackupPreparation(plans, backups));
            reviews = new DraftReviewStore(work.resolve("reviews"), work.resolve("stages"), plans, checkpoints);
            journals = new EditJournalStore(work.resolve("journals"));
        }
    }
    private static MutablePhotoSource killOnWrite(DocumentPhotoSource source) {
        return new MutablePhotoSource() {
            public String uri() { return source.uri(); }
            public String name() throws Exception { return source.name(); }
            public OriginalBackupPreparer.Hints hints() throws Exception { return source.hints(); }
            public OriginalBackupPreparer.Opened openOriginal() throws Exception { return source.openOriginal(); }
            public UpdateSession openForUpdate() throws Exception {
                UpdateSession delegate = source.openForUpdate();
                return new UpdateSession() {
                    public long size() throws Exception { return delegate.size(); }
                    public InputStream openRead() throws Exception { return delegate.openRead(); }
                    public OutputStream openTruncated() throws Exception {
                        return new java.io.FilterOutputStream(delegate.openTruncated()) {
                            @Override public void write(byte[] bytes, int offset, int length) throws IOException {
                                out.write(bytes, offset, Math.min(32, length)); out.flush();
                                android.os.Process.killProcess(android.os.Process.myPid());
                                throw new IOException("Expected synthetic process interruption");
                            }
                        };
                    }
                    public void sync() throws Exception { delegate.sync(); }
                    public void close() throws IOException { delegate.close(); }
                };
            }
        };
    }
    @Test public void prepare() throws Exception {
        String id = id(); Context context = context(); Uri tree = PhoneTestFolderInstrumentedTest.tree(context);
        assertNotNull("testexif grant required", tree);
        Path root = root(id); Files.createDirectory(root); Uri document = null; boolean ready = false;
        try {
            Uri parent = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree));
            document = DocumentsContract.createDocument(context.getContentResolver(), parent, "image/jpeg", name(id));
            assertNotNull(document); assertEquals("primary:testexif/" + name(id), DocumentsContract.getDocumentId(document));
            Files.write(root.resolve("uri.txt"), document.toString().getBytes(StandardCharsets.UTF_8));
            byte[] original = createSyntheticOriginal(root);
            try (OutputStream out = context.getContentResolver().openOutputStream(document, "w")) { assertNotNull(out); out.write(original); }
            java.util.concurrent.CountDownLatch scanned = new java.util.concurrent.CountDownLatch(1);
            MediaScannerConnection.scanFile(context, new String[]{"/storage/emulated/0/testexif/" + name(id)}, new String[]{"image/jpeg"}, (path, uri) -> scanned.countDown());
            assertTrue("Synthetic photo scan timed out", scanned.await(30, java.util.concurrent.TimeUnit.SECONDS));
            DocumentPhotoSource source = new DocumentPhotoSource(context, document);
            OriginalBackupPreparer.Hints hints = source.hints(); assertNotNull(hints);
            String sha = OriginalStreamDigest.read(new ByteArrayInputStream(original), original.length);
            try (OriginalBackupPreparer.Opened read = source.openOriginal()) { assertEquals(sha, OriginalStreamDigest.read(read.stream(), read.size())); }
            BackupPlanStore.Plan plan = new BackupPlanStore.Plan(id, document.toString(), name(id), hints.size, hints.modified, sha);
            CaptureTimePlan time = CaptureTimePlan.create("2026:02:24 00:00:05", "123", 10, "Asia/Singapore", true, null);
            new PrivateDraftWorkflow(root.resolve("workflow")).prepare(plan, source, time, new GpsDraft(-12.345678, -45.123456), "Synthetic phone process test",
                "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb", PrivateDraftWorkflow.requiredBytes(original.length));
            ready = true;
        } finally {
            if (!ready) {
                if (document != null) DocumentsContract.deleteDocument(context.getContentResolver(), document);
                if (Files.exists(root)) try (java.util.stream.Stream<Path> paths = Files.walk(root)) {
                    for (Path path : (Iterable<Path>) paths.sorted(java.util.Comparator.reverseOrder())::iterator) Files.delete(path);
                }
            }
        }
    }
    private static byte[] createSyntheticOriginal(Path root) throws Exception {
        return createSyntheticOriginal(root, null);
    }

    private static byte[] createSyntheticOriginal(Path root, String groupedId) throws Exception {
        Bitmap bitmap = Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888);
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        try { assertTrue(bitmap.compress(Bitmap.CompressFormat.JPEG, 90, output)); }
        finally { bitmap.recycle(); }
        Path fixture = root.resolve("original.jpg");
        Files.write(fixture, output.toByteArray(), java.nio.file.StandardOpenOption.CREATE_NEW);
        ExifInterface exif = new ExifInterface(fixture.toString());
        exif.setAttribute(ExifInterface.TAG_DATETIME_ORIGINAL, "2026:02:24 00:00:05");
        exif.setAttribute(ExifInterface.TAG_SUBSEC_TIME_ORIGINAL, "123");
        if (groupedId != null) exif.setAttribute(ExifInterface.TAG_MODEL, "Synthetic fixture " + groupedId);
        exif.saveAttributes();
        return Files.readAllBytes(fixture);
    }

    private String groupedId() {
        String id = id();
        assertEquals("Authorize only testexif", "testexif", InstrumentationRegistry.getArguments().getString("pmePhoneTestFolder"));
        assertEquals("Use the isolated phone acceptance app", "cc.fishese.photometadataeditor.phoneacceptance", context().getPackageName());
        assertTrue("An opt-in acceptance build is required", BuildConfig.DEBUG && BuildConfig.WRITE_ACCEPTANCE);
        return id;
    }

    private Path groupedRunMarker() { return context().getFilesDir().toPath().resolve("grouped-picker-run.txt"); }

    @Test public void beginGroupedPickerRun() throws Exception {
        java.util.List<String> ids = groupedIds();
        Files.write(groupedRunMarker(), ids, StandardCharsets.US_ASCII, java.nio.file.StandardOpenOption.CREATE_NEW);
    }

    private java.util.List<String> requireGroupedRun() throws Exception {
        java.util.List<String> ids = groupedIds();
        assertEquals("The fixture IDs must match this isolated run", ids, Files.readAllLines(groupedRunMarker(), StandardCharsets.US_ASCII));
        return ids;
    }

    private String groupedItemId() throws Exception {
        java.util.List<String> ids = requireGroupedRun();
        String item = InstrumentationRegistry.getArguments().getString("pmeItemId");
        assertTrue("Only a fixture belonging to this run is allowed", ids.contains(item));
        return item;
    }

    private Uri requireGroupedTree() {
        Uri tree = PhoneTestFolderInstrumentedTest.tree(context());
        assertNotNull("testexif grant required", tree);
        assertEquals("content", tree.getScheme());
        assertEquals(EXTERNAL_DOCUMENTS, tree.getAuthority());
        assertEquals(java.util.Arrays.asList("tree", "primary:testexif"), tree.getPathSegments());
        assertEquals("primary:testexif", DocumentsContract.getTreeDocumentId(tree));
        assertNull(tree.getQuery()); assertNull(tree.getFragment());
        return tree;
    }

    private void assertGroupedNameAvailable(Uri tree, String id) {
        Uri children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, "primary:testexif");
        String column = DocumentsContract.Document.COLUMN_DISPLAY_NAME;
        try (android.database.Cursor cursor = context().getContentResolver().query(children, new String[]{column}, null, null, null)) {
            assertNotNull("Could not verify fixture name availability", cursor);
            android.os.Bundle extras = cursor.getExtras();
            assertFalse("The folder listing is incomplete", extras.getBoolean(DocumentsContract.EXTRA_LOADING));
            assertFalse("The folder provider reported an error", extras.containsKey(DocumentsContract.EXTRA_ERROR));
            int nameColumn = cursor.getColumnIndexOrThrow(column);
            String expectedName = name(id);
            while (cursor.moveToNext()) {
                String displayName = cursor.getString(nameColumn);
                assertTrue("Folder entry has no display name", displayName != null && !displayName.isEmpty());
                assertFalse("Synthetic filename already exists", expectedName.equals(displayName));
            }
        }
    }

    @Test public void resumeEmptyGroupedPickerRun() throws Exception {
        java.util.List<String> ids = requireGroupedRun();
        Uri tree = requireGroupedTree();
        assertEquals("Original-photo permission required", android.content.pm.PackageManager.PERMISSION_GRANTED,
            context().checkSelfPermission(android.Manifest.permission.ACCESS_MEDIA_LOCATION));
        for (String id : ids) {
            assertTrue("Private fixture state already exists or is unavailable", Files.notExists(root(id), java.nio.file.LinkOption.NOFOLLOW_LINKS));
            assertGroupedNameAvailable(tree, id);
        }
    }

    private Uri groupedTreeDocument(String id) throws Exception {
        Uri uri = sourceUri(id);
        assertEquals("content", uri.getScheme());
        assertEquals("primary:testexif", DocumentsContract.getTreeDocumentId(uri));
        assertNull(uri.getQuery()); assertNull(uri.getFragment());
        return uri;
    }

    private long requireFixtureMediaRow(String id, Uri uri) {
        assertNotNull("Indexed fixture not available", uri);
        assertEquals("content", uri.getScheme()); assertEquals("media", uri.getAuthority());
        String[] columns = {MediaStore.MediaColumns._ID, MediaStore.MediaColumns.DISPLAY_NAME,
            MediaStore.MediaColumns.VOLUME_NAME, MediaStore.MediaColumns.DATA};
        try (android.database.Cursor cursor = context().getContentResolver().query(uri, columns, null, null, null)) {
            assertNotNull(cursor); assertTrue("Synthetic MediaStore row missing", cursor.moveToFirst());
            long mediaId = cursor.getLong(0);
            assertEquals(android.content.ContentUris.parseId(uri), mediaId);
            assertEquals(name(id), cursor.getString(1));
            assertEquals(MediaStore.VOLUME_EXTERNAL_PRIMARY, cursor.getString(2));
            assertEquals(PHONE_TEST_PATH + name(id), cursor.getString(3));
            assertFalse("Expected exactly one fixture row", cursor.moveToNext());
            return mediaId;
        }
    }

    @Test public void createGroupedPickerFixture() throws Exception {
        String id = groupedItemId(); Path root = root(id);
        Uri tree = requireGroupedTree();
        android.content.ContentResolver resolver = context().getContentResolver();
        String documentId = "primary:testexif/" + name(id);
        Uri candidate = DocumentsContract.buildDocumentUriUsingTree(tree, documentId);
        assertGroupedNameAvailable(tree, id);
        Files.createDirectory(root);
        byte[] original = createSyntheticOriginal(root, id);
        // Leave all private and shared evidence available if provisioning or verification fails.
        Uri parent = DocumentsContract.buildDocumentUriUsingTree(tree, "primary:testexif");
        Uri document = DocumentsContract.createDocument(resolver, parent, "image/jpeg", name(id));
        assertNotNull(document);
        Files.write(root.resolve("uri.txt"), document.toString().getBytes(StandardCharsets.UTF_8), java.nio.file.StandardOpenOption.CREATE_NEW);
        assertEquals(candidate, groupedTreeDocument(id));
        try (OutputStream out = resolver.openOutputStream(candidate, "w")) { assertNotNull(out); out.write(original); }
        java.util.concurrent.CompletableFuture<Uri> scanned = new java.util.concurrent.CompletableFuture<>();
        String path = PHONE_TEST_PATH + name(id);
        MediaScannerConnection.scanFile(context(), new String[]{path}, new String[]{"image/jpeg"},
            (observedPath, uri) -> scanned.complete(path.equals(observedPath) ? uri : null));
        Uri media = scanned.get(30, java.util.concurrent.TimeUnit.SECONDS);
        long mediaId = requireFixtureMediaRow(id, media);
        Files.write(root.resolve("media-uri.txt"), media.toString().getBytes(StandardCharsets.UTF_8), java.nio.file.StandardOpenOption.CREATE_NEW);
        DocumentPhotoSource source = new DocumentPhotoSource(context(), candidate);
        assertGroupedBytes(source, original.length, originalHash(original));
        Files.write(root.resolve("identity.txt"), source.writableIdentity().key().getBytes(StandardCharsets.US_ASCII), java.nio.file.StandardOpenOption.CREATE_NEW);
        android.os.Bundle status = new android.os.Bundle();
        status.putString("fixtureName", name(id));
        status.putString("fixtureMediaId", Long.toString(mediaId));
        InstrumentationRegistry.getInstrumentation().sendStatus(0, status);
    }

    private DocumentPhotoSource groupedPickedSource(String id, Uri selected) throws Exception {
        Uri treeDocument = groupedTreeDocument(id);
        assertEquals("content", selected.getScheme()); assertNull(selected.getQuery()); assertNull(selected.getFragment());
        DocumentPhotoSource source = new DocumentPhotoSource(context(), selected);
        if (groupedIds().size() == 3) {
            Uri tree = requireGroupedTree();
            assertEquals(DocumentsContract.buildDocumentUriUsingTree(tree, "primary:testexif/" + name(id)), selected);
            assertEquals(treeDocument, selected);
            assertGroupedIdentity(id, source);
            return source;
        }
        assertEquals("Expected an individual document URI", 2, selected.getPathSegments().size());
        assertEquals("document", selected.getPathSegments().get(0));
        Uri recordedMedia = Uri.parse(new String(Files.readAllBytes(root(id).resolve("media-uri.txt")), StandardCharsets.UTF_8));
        long mediaId = requireFixtureMediaRow(id, recordedMedia);
        if (EXTERNAL_DOCUMENTS.equals(selected.getAuthority())) {
            assertEquals("primary:testexif/" + name(id), DocumentsContract.getDocumentId(selected));
        } else {
            assertEquals(MEDIA_DOCUMENTS, selected.getAuthority());
            assertEquals("image:" + mediaId, DocumentsContract.getDocumentId(selected));
        }
        boolean granted = context().getContentResolver().getPersistedUriPermissions().stream().anyMatch(permission ->
            selected.equals(permission.getUri()) && permission.isReadPermission() && permission.isWritePermission());
        assertTrue("Fixture needs a persisted individual read/write grant", granted);
        assertEquals(mediaId, requireFixtureMediaRow(id, MediaStore.getMediaUri(context(), selected)));
        assertGroupedIdentity(id, new DocumentPhotoSource(context(), treeDocument));
        assertGroupedIdentity(id, source);
        return source;
    }

    private void assertGroupedIdentity(String id, DocumentPhotoSource source) throws Exception {
        assertEquals(name(id), source.name());
        String identity = new String(Files.readAllBytes(root(id).resolve("identity.txt")), StandardCharsets.US_ASCII);
        assertEquals(identity, source.writableIdentity().key());
    }

    private static String originalHash(byte[] original) throws Exception {
        return OriginalStreamDigest.read(new ByteArrayInputStream(original), original.length);
    }

    private static void assertGroupedBytes(DocumentPhotoSource source, long size, String sha) throws Exception {
        try (OriginalBackupPreparer.Opened original = source.openOriginal()) {
            assertEquals(size, original.size());
            assertEquals(sha, OriginalStreamDigest.read(original.stream(), size));
        }
    }

    private Path groupedDraftRoot() { return context().getFilesDir().toPath().resolve("private-draft-reviews"); }

    @Test public void prepareGroupedPickerDraft() throws Exception {
        String id = groupedItemId(); Path root = root(id);
        assertTrue("Only the two edit fixtures may be drafted", groupedIds().subList(0, 2).contains(id));
        String selectedUri = InstrumentationRegistry.getArguments().getString("pmeSelectedUri");
        assertNotNull("Pass the selected fixture URI", selectedUri);
        DocumentPhotoSource source = groupedPickedSource(id, Uri.parse(selectedUri));
        byte[] original = Files.readAllBytes(root.resolve("original.jpg")); String sha = originalHash(original);
        assertGroupedBytes(source, original.length, sha);
        OriginalBackupPreparer.Hints hints = source.hints(); assertNotNull(hints); assertEquals(original.length, hints.size);
        BackupPlanStore.Plan plan = new BackupPlanStore.Plan(id, source.uri(), name(id), hints.size, hints.modified, sha);
        CaptureTimePlan time = CaptureTimePlan.create("2026:02:24 00:00:05", "123", 10, "Asia/Singapore", true, null);
        Files.write(root.resolve("selected-uri.txt"), source.uri().getBytes(StandardCharsets.UTF_8), java.nio.file.StandardOpenOption.CREATE_NEW);
        new PrivateDraftWorkflow(groupedDraftRoot()).prepare(plan, source, time, new GpsDraft(-12.345678, -45.123456), "Synthetic phone UI test",
            "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb", PrivateDraftWorkflow.requiredBytes(original.length));
    }
    private java.util.List<String> groupedIds() {
        String first = groupedId(), second = InstrumentationRegistry.getArguments().getString("pmeSecondId");
        assertTrue("Two distinct synthetic fixtures are required", second != null && second.matches("[a-f0-9]{32}") && !first.equals(second));
        String unassigned = InstrumentationRegistry.getArguments().getString("pmeUnassignedId");
        if (unassigned == null) return java.util.Arrays.asList(first, second);
        assertTrue("The unassigned fixture needs a third distinct ID",
            unassigned.matches("[a-f0-9]{32}") && !unassigned.equals(first) && !unassigned.equals(second));
        return java.util.Arrays.asList(first, second, unassigned);
    }

    private DocumentPhotoSource savedGroupedPickedSource(String id, PreparedDraftReview review) throws Exception {
        Uri selected = Uri.parse(new String(Files.readAllBytes(root(id).resolve("selected-uri.txt")), StandardCharsets.UTF_8));
        assertEquals(selected.toString(), review.source.sourceUri);
        return groupedPickedSource(id, selected);
    }

    @Test public void verifyGroupedPickerEdits() throws Exception {
        java.util.List<String> ids = requireGroupedRun().subList(0, 2);
        Path drafts = groupedDraftRoot(); Stores stores = new Stores(drafts);
        ConfirmedBatchPlanStore batches = new ConfirmedBatchPlanStore(drafts.resolve("batches"), stores.reviews, stores.journals);
        BatchOutcomeStore outcomes = new BatchOutcomeStore(drafts.resolve("outcomes"));
        java.util.List<String> confirmed = batches.confirmedIds();
        assertEquals("Expected exactly one confirmed test batch", 1, confirmed.size());
        ConfirmedBatchPlanStore.Plan paired = batches.readConfirmed(confirmed.get(0));
        assertEquals("Only the two edit fixtures may be in the confirmed batch", new java.util.HashSet<>(ids),
            paired.entries.stream().map(entry -> entry.reviewId).collect(java.util.stream.Collectors.toSet()));
        assertEquals(2, paired.entries.size());
        assertEquals(BatchAttemptStore.State.FINISHED, outcomes.attempts().read(paired).state);
        android.os.Bundle hashes = new android.os.Bundle();
        for (ConfirmedBatchPlanStore.Entry entry : paired.entries) {
            assertEquals(BatchOutcomeStore.Status.COMMITTED, outcomes.read(paired, entry));
            String id = entry.reviewId; PreparedDraftReview review = stores.reviews.read(id);
            DocumentPhotoSource picked = savedGroupedPickedSource(id, review);
            PhotoWriteRecovery recovery = new PhotoWriteRecovery(stores.reviews, stores.journals, stores.backups);
            assertEquals(EditJournalStore.State.COMMITTED, recovery.inspect(id, picked).state);
            assertNotEquals(review.source.sha256, review.stagedSha256);
            assertGroupedBytes(picked, review.stagedSize, review.stagedSha256);
            DocumentPhotoSource tree = new DocumentPhotoSource(context(), groupedTreeDocument(id));
            assertGroupedBytes(tree, review.stagedSize, review.stagedSha256);
            try (OriginalBackupPreparer.Opened current = tree.openOriginal()) {
                ExifInterface exif = new ExifInterface(current.stream());
                assertEquals("2026:02:23 23:59:55", exif.getAttribute(ExifInterface.TAG_DATETIME_ORIGINAL));
                assertEquals("123", exif.getAttribute(ExifInterface.TAG_SUBSEC_TIME_ORIGINAL));
                assertEquals("+08:00", exif.getAttribute(ExifInterface.TAG_OFFSET_TIME_ORIGINAL));
                assertEquals("Synthetic fixture " + id, exif.getAttribute(ExifInterface.TAG_MODEL));
                assertArrayEquals(new double[]{-12.345678, -45.123456}, exif.getLatLong(), 0.000001);
                String xmp = exif.getAttribute(ExifInterface.TAG_XMP);
                assertNotNull(xmp); assertTrue(xmp.contains("Synthetic phone UI test"));
            }
            hashes.putString("fixtureEditedSha256_" + id, review.stagedSha256);
        }
        InstrumentationRegistry.getInstrumentation().sendStatus(0, hashes);
    }

    private static final class UiDraftEvidence {
        final java.util.List<String> ids, hashes;
        final java.util.List<DocumentPhotoSource> sources = new java.util.ArrayList<>();
        final java.util.List<Long> sizes = new java.util.ArrayList<>();
        final java.util.Map<Integer, PreparedDraftReview> reviews = new java.util.HashMap<>();
        UiDraftEvidence(java.util.List<String> ids, java.util.List<String> hashes) { this.ids = ids; this.hashes = hashes; }
    }

    /** Discover random UI review IDs only through this run's exact source URI/name/original hash. */
    private UiDraftEvidence requireUiDraftEvidence(EditJournalStore.State expected) throws Exception {
        java.util.List<String> ids = requireGroupedRun();
        assertEquals("true", InstrumentationRegistry.getArguments().getString("pmeUiPrepared"));
        assertEquals("Two assigned fixtures and one unassigned fixture required", 3, ids.size());
        android.os.Bundle args = InstrumentationRegistry.getArguments();
        UiDraftEvidence evidence = new UiDraftEvidence(ids, java.util.Arrays.asList(args.getString("pmeFirstOriginalHash"),
            args.getString("pmeSecondOriginalHash"), args.getString("pmeUnassignedOriginalHash")));
        assertTrue(evidence.hashes.stream().allMatch(sha -> sha != null && sha.matches("[a-f0-9]{64}")));
        assertEquals(3, new java.util.HashSet<>(evidence.hashes).size());
        for (int index = 0; index < 3; index++) {
            String fixtureId = ids.get(index);
            byte[] original = Files.readAllBytes(root(fixtureId).resolve("original.jpg"));
            assertEquals(evidence.hashes.get(index), originalHash(original));
            DocumentPhotoSource source = new DocumentPhotoSource(context(), groupedTreeDocument(fixtureId));
            assertGroupedIdentity(fixtureId, source);
            evidence.sources.add(source); evidence.sizes.add((long) original.length);
            if (index == 2 || expected != EditJournalStore.State.COMMITTED)
                assertGroupedBytes(source, original.length, evidence.hashes.get(index));
        }
        Stores stores = new Stores(groupedDraftRoot());
        java.util.List<PrivateDraftInventory.Entry> entries = new PrivateDraftWorkflow(groupedDraftRoot()).list();
        assertEquals("Exactly two complete UI drafts, with no unrelated or unassigned draft", 2, entries.size());
        PhotoWriteRecovery recovery = new PhotoWriteRecovery(stores.reviews, stores.journals, stores.backups);
        for (PrivateDraftInventory.Entry entry : entries) {
            assertTrue(entry.hasReview && entry.hasBackupFile && !entry.suspicious);
            assertEquals("Journal evidence must match the continuation phase", expected != null, entry.journalEvidence);
            int index = -1;
            for (int candidate = 0; candidate < 2; candidate++)
                if (evidence.sources.get(candidate).uri().equals(entry.uri) && name(ids.get(candidate)).equals(entry.name)) index = candidate;
            assertTrue("Unrelated or unassigned source in draft inventory", index >= 0);
            PreparedDraftReview review = stores.reviews.read(entry.id); // Verifies backup and staged bytes as well as the review checksum.
            assertEquals(entry.uri, review.source.sourceUri); assertEquals(entry.name, review.source.sourceName);
            assertEquals(evidence.hashes.get(index), review.source.sha256);
            assertEquals(evidence.sizes.get(index).longValue(), review.source.size);
            assertEquals("2026:02:24 00:00:05", review.time.original);
            assertEquals("2026:02:23 23:59:55", review.time.corrected);
            assertEquals("123", review.time.subseconds); assertEquals(10, review.time.cameraErrorSeconds);
            assertEquals("Asia/Singapore", review.time.zone); assertEquals("+08:00", review.time.offset);
            assertEquals("Synthetic phone UI test", review.description); assertNotNull(review.gps);
            assertArrayEquals(new double[]{-12.345678, -45.123456}, new double[]{review.gps.latitude, review.gps.longitude}, 0.000001);
            assertNotEquals(review.source.sha256, review.stagedSha256);
            try (InputStream staged = Files.newInputStream(groupedDraftRoot().resolve("stages").resolve(entry.id + ".description.jpg"))) {
                assertUiEditedMetadata(new ExifInterface(staged), ids.get(index));
            }
            assertNull("Duplicate draft source", evidence.reviews.put(index, review));
            if (expected != null) {
                PhotoWriteRecovery.Observation observation = recovery.inspect(entry.id, evidence.sources.get(index));
                assertEquals(expected, observation.state);
                if (expected == EditJournalStore.State.COMMITTED) {
                    assertGroupedBytes(evidence.sources.get(index), review.stagedSize, review.stagedSha256);
                    try (OriginalBackupPreparer.Opened current = evidence.sources.get(index).openOriginal()) {
                        assertUiEditedMetadata(new ExifInterface(current.stream()), ids.get(index));
                    }
                }
            }
        }
        assertEquals(2, evidence.reviews.size());
        ConfirmedBatchPlanStore batches = new ConfirmedBatchPlanStore(groupedDraftRoot().resolve("batches"), stores.reviews, stores.journals);
        java.util.List<String> confirmed = batches.confirmedIds();
        if (expected == null) assertTrue("Prepared-only run must have no confirmed batch", confirmed.isEmpty());
        else {
            assertEquals("Exactly one confirmed two-photo batch", 1, confirmed.size());
            ConfirmedBatchPlanStore.Plan plan = batches.readConfirmed(confirmed.get(0));
            assertEquals(2, plan.entries.size());
            java.util.Set<String> reviewIds = evidence.reviews.values().stream().map(review -> review.source.id).collect(java.util.stream.Collectors.toSet());
            assertEquals(reviewIds, plan.entries.stream().map(entry -> entry.reviewId).collect(java.util.stream.Collectors.toSet()));
            BatchOutcomeStore outcomes = new BatchOutcomeStore(groupedDraftRoot().resolve("outcomes"));
            assertEquals(BatchAttemptStore.State.FINISHED, outcomes.attempts().read(plan).state);
            for (ConfirmedBatchPlanStore.Entry entry : plan.entries) assertEquals(BatchOutcomeStore.Status.COMMITTED, outcomes.read(plan, entry));
        }
        android.os.Bundle status = new android.os.Bundle();
        for (int index = 0; index < 2; index++) {
            status.putString("fixtureEditedSha256_" + ids.get(index), evidence.reviews.get(index).stagedSha256);
            status.putString("fixtureReviewId_" + ids.get(index), evidence.reviews.get(index).source.id);
        }
        InstrumentationRegistry.getInstrumentation().sendStatus(0, status);
        return evidence;
    }

    private static void assertUiEditedMetadata(ExifInterface exif, String fixtureId) throws Exception {
        assertEquals("2026:02:23 23:59:55", exif.getAttribute(ExifInterface.TAG_DATETIME_ORIGINAL));
        assertEquals("123", exif.getAttribute(ExifInterface.TAG_SUBSEC_TIME_ORIGINAL));
        assertEquals("+08:00", exif.getAttribute(ExifInterface.TAG_OFFSET_TIME_ORIGINAL));
        assertEquals("Synthetic fixture " + fixtureId, exif.getAttribute(ExifInterface.TAG_MODEL));
        assertArrayEquals(new double[]{-12.345678, -45.123456}, exif.getLatLong(), 0.000001);
        String xmp = exif.getAttribute(ExifInterface.TAG_XMP); assertNotNull(xmp); assertTrue(xmp.contains("Synthetic phone UI test"));
    }

    @Test public void verifyUiPreparedDrafts() throws Exception { requireUiDraftEvidence(null); }
    @Test public void verifyUiPreparedEdits() throws Exception { requireUiDraftEvidence(EditJournalStore.State.COMMITTED); }
    @Test public void verifyUiRestoredDrafts() throws Exception { requireUiDraftEvidence(EditJournalStore.State.RESTORED); }

    @Test public void verifyAndRemoveUiRestoredFixtures() throws Exception {
        UiDraftEvidence evidence = requireUiDraftEvidence(EditJournalStore.State.RESTORED);
        // Keep private backups/reviews/journals until the host removes the isolated app after success.
        // No deletion begins before both RESTORED journals and all three original hashes are checked.
        for (int index = 0; index < 3; index++) {
            assertGroupedIdentity(evidence.ids.get(index), evidence.sources.get(index));
            assertGroupedBytes(evidence.sources.get(index), evidence.sizes.get(index), evidence.hashes.get(index));
            assertTrue(DocumentsContract.deleteDocument(context().getContentResolver(), groupedTreeDocument(evidence.ids.get(index))));
        }
    }

    /** Cleanup for real-UI preparation, whose review IDs are generated by the app. No source writes. */
    @Test public void verifyAndRemoveUiPreparedFixtures() throws Exception {
        java.util.List<String> ids = requireGroupedRun();
        assertEquals("This cleanup requires the opt-in real UI preparation run", "true",
            InstrumentationRegistry.getArguments().getString("pmeUiPrepared"));
        assertEquals("Require two edit fixtures and one unassigned fixture", 3, ids.size());
        android.os.Bundle args = InstrumentationRegistry.getArguments();
        java.util.List<String> independentHashes = java.util.Arrays.asList(args.getString("pmeFirstOriginalHash"),
            args.getString("pmeSecondOriginalHash"), args.getString("pmeUnassignedOriginalHash"));
        assertTrue("Require independently checked original hashes",
            independentHashes.stream().allMatch(sha -> sha != null && sha.matches("[a-f0-9]{64}")));
        assertEquals(3, new java.util.HashSet<>(independentHashes).size());
        java.util.List<DocumentPhotoSource> sources = new java.util.ArrayList<>();
        java.util.List<Long> sizes = new java.util.ArrayList<>();
        // Complete every identity and hash check before removing any private or shared evidence.
        for (int index = 0; index < ids.size(); index++) {
            String id = ids.get(index);
            byte[] original = Files.readAllBytes(root(id).resolve("original.jpg"));
            assertEquals(independentHashes.get(index), originalHash(original));
            DocumentPhotoSource source = new DocumentPhotoSource(context(), groupedTreeDocument(id));
            assertGroupedIdentity(id, source);
            assertGroupedBytes(source, original.length, independentHashes.get(index));
            sources.add(source); sizes.add((long) original.length);
        }
        PrivateDraftWorkflow workflow = new PrivateDraftWorkflow(groupedDraftRoot());
        java.util.List<PrivateDraftInventory.Entry> entries = workflow.list();
        assertEquals("Only the two UI-prepared drafts may exist", 2, entries.size());
        Stores stores = new Stores(groupedDraftRoot());
        java.util.Map<Integer, String> reviews = new java.util.HashMap<>();
        for (PrivateDraftInventory.Entry entry : entries) {
            assertTrue("Require a complete unjournaled draft", entry.hasReview && entry.hasBackupFile && !entry.suspicious && !entry.journalEvidence);
            int index = -1;
            for (int candidate = 0; candidate < 2; candidate++)
                if (sources.get(candidate).uri().equals(entry.uri) && name(ids.get(candidate)).equals(entry.name)) index = candidate;
            assertTrue("An unrelated or unassigned draft must never be removed", index >= 0);
            assertNull("Duplicate fixture draft", reviews.put(index, entry.id));
            PreparedDraftReview review = stores.reviews.read(entry.id);
            assertEquals(entry.uri, review.source.sourceUri);
            assertEquals(entry.name, review.source.sourceName);
            assertEquals(independentHashes.get(index), review.source.sha256);
            assertEquals(sizes.get(index).longValue(), review.source.size);
        }
        assertEquals(2, reviews.size());
        for (int index = 0; index < 2; index++) {
            assertGroupedIdentity(ids.get(index), sources.get(index));
            assertGroupedBytes(sources.get(index), sizes.get(index), independentHashes.get(index));
            // The app workflow verifies original bytes again and refuses journal/timestamp evidence.
            workflow.discard(reviews.get(index), sources.get(index));
        }
        assertTrue("Private cleanup must finish before deleting synthetic originals", workflow.list().isEmpty());
        // Recheck all three after private cleanup, then each exact document immediately before deletion.
        for (int index = 0; index < 3; index++) {
            assertGroupedIdentity(ids.get(index), sources.get(index));
            assertGroupedBytes(sources.get(index), sizes.get(index), independentHashes.get(index));
        }
        for (int index = 0; index < 3; index++) {
            assertGroupedIdentity(ids.get(index), sources.get(index));
            assertGroupedBytes(sources.get(index), sizes.get(index), independentHashes.get(index));
            assertTrue(DocumentsContract.deleteDocument(context().getContentResolver(), groupedTreeDocument(ids.get(index))));
        }
    }

    @Test public void verifyAndRemoveGroupedPickerFixtures() throws Exception {
        java.util.List<String> ids = requireGroupedRun(); Stores stores = new Stores(groupedDraftRoot());
        PhotoWriteRecovery recovery = new PhotoWriteRecovery(stores.reviews, stores.journals, stores.backups);
        java.util.List<Uri> verifiedDocuments = new java.util.ArrayList<>();
        android.os.Bundle args = InstrumentationRegistry.getArguments();
        java.util.List<String> independentHashes = new java.util.ArrayList<>(java.util.Arrays.asList(
            args.getString("pmeFirstOriginalHash"), args.getString("pmeSecondOriginalHash")));
        if (ids.size() == 3) independentHashes.add(args.getString("pmeUnassignedOriginalHash"));
        assertTrue("Each fixture requires a valid independent original hash",
            independentHashes.stream().allMatch(sha -> sha != null && sha.matches("[a-f0-9]{64}")));
        assertEquals("Require distinct independently verified originals", ids.size(), new java.util.HashSet<>(independentHashes).size());
        for (int index = 0; index < ids.size(); index++) {
            String id = ids.get(index);
            byte[] original = Files.readAllBytes(root(id).resolve("original.jpg")); String sha = originalHash(original);
            assertEquals("Independently verified host hash differs", sha, independentHashes.get(index));
            if (index < 2) {
                PreparedDraftReview review = stores.reviews.read(id);
                DocumentPhotoSource picked = savedGroupedPickedSource(id, review);
                assertEquals(EditJournalStore.State.RESTORED, recovery.inspect(id, picked).state);
                assertEquals(review.source.sha256, sha);
                assertGroupedBytes(picked, original.length, sha);
            }
            Uri document = groupedTreeDocument(id);
            DocumentPhotoSource treeSource = new DocumentPhotoSource(context(), document);
            assertGroupedIdentity(id, treeSource);
            assertGroupedBytes(treeSource, original.length, sha);
            verifiedDocuments.add(document);
        }
        // Do not remove either shared fixture until both originals have been independently checked.
        // Keep the private originals and journals until the temporary app is removed after success.
        for (Uri document : verifiedDocuments) assertTrue(DocumentsContract.deleteDocument(context().getContentResolver(), document));
    }
    @Test public void killDuringWrite() throws Exception {
        String id = id(); Path root = root(id); Stores stores = new Stores(root.resolve("workflow")); PreparedDraftReview review = stores.reviews.read(id);
        new SafePhotoWriter(root.resolve("workflow/stages"), stores.reviews, stores.journals)
            .apply(id, killOnWrite(new DocumentPhotoSource(context(), sourceUri(id))), SafePhotoWriter.confirmationToken(review));
        fail("Expected synthetic process termination");
    }
    @Test public void prepareUiRecovery() throws Exception {
        prepare();
        String id = id(); Path root = root(id); Uri uri = sourceUri(id);
        DocumentPhotoSource source = new DocumentPhotoSource(context(), uri);
        byte[] original = Files.readAllBytes(root.resolve("original.jpg"));
        String sha = OriginalStreamDigest.read(new ByteArrayInputStream(original), original.length);
        OriginalBackupPreparer.Hints hints = source.hints(); assertNotNull(hints);
        Path appRoot = context().getFilesDir().toPath().resolve("private-draft-reviews");
        BackupPlanStore.Plan plan = new BackupPlanStore.Plan(id, uri.toString(), name(id), hints.size, hints.modified, sha);
        CaptureTimePlan time = CaptureTimePlan.create("2026:02:24 00:00:05", "123", 10, "Asia/Singapore", true, null);
        PreparedDraftReview review = new PrivateDraftWorkflow(appRoot).prepare(plan, source, time, null, "Synthetic phone UI test",
            "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb", PrivateDraftWorkflow.requiredBytes(original.length));
        BackupPlanStore plans = new BackupPlanStore(appRoot.resolve("plans"));
        VerifiedBackupStore backups = new VerifiedBackupStore(appRoot.resolve("backups"));
        BackupCheckpointStore checkpoints = new BackupCheckpointStore(appRoot.resolve("checkpoints"), new BackupPreparation(plans, backups));
        DraftReviewStore reviews = new DraftReviewStore(appRoot.resolve("reviews"), appRoot.resolve("stages"), plans, checkpoints);
        assertEquals(SafePhotoWriter.Result.COMMITTED, new SafePhotoWriter(appRoot.resolve("stages"), reviews, new EditJournalStore(appRoot.resolve("journals")))
            .apply(id, source, SafePhotoWriter.confirmationToken(review)));
    }
    @Test public void prepareUiDraft() throws Exception {
        prepare();
        String id = id(); Path root = root(id); Uri uri = sourceUri(id);
        DocumentPhotoSource source = new DocumentPhotoSource(context(), uri);
        byte[] original = Files.readAllBytes(root.resolve("original.jpg"));
        String sha = OriginalStreamDigest.read(new ByteArrayInputStream(original), original.length);
        OriginalBackupPreparer.Hints hints = source.hints(); assertNotNull(hints);
        Path appRoot = context().getFilesDir().toPath().resolve("private-draft-reviews");
        BackupPlanStore.Plan plan = new BackupPlanStore.Plan(id, uri.toString(), name(id), hints.size, hints.modified, sha);
        CaptureTimePlan time = CaptureTimePlan.create("2026:02:24 00:00:05", "123", 10, "Asia/Singapore", true, null);
        new PrivateDraftWorkflow(appRoot).prepare(plan, source, time, null, "Synthetic UI recovery",
            "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb", PrivateDraftWorkflow.requiredBytes(original.length));
    }
    @Test public void removeUiDraft() throws Exception {
        String id = id(); Path root = root(id); Uri uri = sourceUri(id); DocumentPhotoSource source = new DocumentPhotoSource(context(), uri);
        byte[] original = Files.readAllBytes(root.resolve("original.jpg"));
        try (OriginalBackupPreparer.Opened current = source.openOriginal()) {
            assertEquals(OriginalStreamDigest.read(new ByteArrayInputStream(original), original.length), OriginalStreamDigest.read(current.stream(), current.size()));
        }
        Path appRoot = context().getFilesDir().toPath().resolve("private-draft-reviews");
        BackupPlanStore plans = new BackupPlanStore(appRoot.resolve("plans")); VerifiedBackupStore backups = new VerifiedBackupStore(appRoot.resolve("backups"));
        BackupCheckpointStore checkpoints = new BackupCheckpointStore(appRoot.resolve("checkpoints"), new BackupPreparation(plans, backups));
        DraftReviewStore reviews = new DraftReviewStore(appRoot.resolve("reviews"), appRoot.resolve("stages"), plans, checkpoints);
        EditJournalStore journals = new EditJournalStore(appRoot.resolve("journals"));
        Path directory = appRoot.resolve("batches"); ConfirmedBatchPlanStore batches = new ConfirmedBatchPlanStore(directory, reviews, journals);
        try (java.nio.file.DirectoryStream<Path> paths = Files.newDirectoryStream(directory, "*.batch")) {
            for (Path path : paths) {
                String name = path.getFileName().toString(); if (!name.matches("[a-f0-9]{32}\\.batch")) continue;
                String batch = name.substring(0, 32); ConfirmedBatchPlanStore.Plan plan;
                try { plan = batches.read(batch); } catch (Exception ignored) { continue; }
                if (plan.entries.size() != 1 || !id.equals(plan.entries.get(0).reviewId)) continue;
                assertFalse(Files.exists(directory.resolve(batch + ".confirmed")));
                Files.delete(path); Files.deleteIfExists(directory.resolve(batch + ".lock"));
            }
        }
        new PrivateDraftWorkflow(appRoot).discard(id, source);
        assertTrue(DocumentsContract.deleteDocument(context().getContentResolver(), uri));
        try (java.util.stream.Stream<Path> paths = Files.walk(root)) {
            for (Path path : (Iterable<Path>) paths.sorted(java.util.Comparator.reverseOrder())::iterator) Files.delete(path);
        }
    }
    @Test public void selectSyntheticPhoto() throws Exception {
        String id = id();
        try (ActivityScenario<MainActivity> scenario = ActivityScenario.launch(MainActivity.class)) {
            PhoneTestFolderInstrumentedTest.Call call = new PhoneTestFolderInstrumentedTest.Call("choosePhotos");
            scenario.onActivity(activity -> ((PhotoBrowserPlugin) activity.getBridge().getPlugin("PhotoBrowser").getInstance()).choosePhotos(call));
            assertTrue("Photo selection timed out", call.done.await(120, java.util.concurrent.TimeUnit.SECONDS));
            assertNull(call.error, call.error); assertNotNull(call.result);
            org.json.JSONArray photos = call.result.getJSONArray("photos");
            assertEquals("Only the synthetic photo may be selected", 1, photos.length());
            org.json.JSONObject photo = photos.getJSONObject(0); assertEquals(name(id), photo.getString("name"));
            Uri selected = Uri.parse(photo.getString("uri"));
            assertEquals("com.android.externalstorage.documents", selected.getAuthority());
            assertEquals("primary:testexif/" + name(id), DocumentsContract.getDocumentId(selected));
            boolean granted = false;
            for (android.content.UriPermission permission : context().getContentResolver().getPersistedUriPermissions()) {
                if (permission.getUri().equals(selected)) granted = permission.isReadPermission() && permission.isWritePermission();
            }
            assertTrue("Synthetic photo needs persistent read and write access", granted);
            Files.write(root(id).resolve("selected-uri.txt"), selected.toString().getBytes(StandardCharsets.UTF_8));
        }
    }
    @Test public void writeAndRestoreIndividuallySelectedPhoto() throws Exception {
        String id = id(); Path root = root(id);
        Uri selected = Uri.parse(new String(Files.readAllBytes(root.resolve("selected-uri.txt")), StandardCharsets.UTF_8));
        assertEquals("com.android.externalstorage.documents", selected.getAuthority());
        assertEquals("primary:testexif/" + name(id), DocumentsContract.getDocumentId(selected));
        DocumentPhotoSource source = new DocumentPhotoSource(context(), selected);
        byte[] original = Files.readAllBytes(root.resolve("original.jpg"));
        String sha = OriginalStreamDigest.read(new ByteArrayInputStream(original), original.length);
        OriginalBackupPreparer.Hints hints = source.hints(); assertNotNull(hints);
        Path work = root.resolve("individual-workflow");
        BackupPlanStore.Plan plan = new BackupPlanStore.Plan(id, selected.toString(), name(id), hints.size, hints.modified, sha);
        CaptureTimePlan time = CaptureTimePlan.create("2026:02:24 00:00:05", "123", 10, "Asia/Singapore", true, null);
        PreparedDraftReview review = new PrivateDraftWorkflow(work).prepare(plan, source, time, new GpsDraft(-12.345678, -45.123456), "Synthetic phone selection test",
            "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb", PrivateDraftWorkflow.requiredBytes(original.length));
        BackupPlanStore plans = new BackupPlanStore(work.resolve("plans")); VerifiedBackupStore backups = new VerifiedBackupStore(work.resolve("backups"));
        BackupCheckpointStore checkpoints = new BackupCheckpointStore(work.resolve("checkpoints"), new BackupPreparation(plans, backups));
        DraftReviewStore reviews = new DraftReviewStore(work.resolve("reviews"), work.resolve("stages"), plans, checkpoints);
        EditJournalStore journals = new EditJournalStore(work.resolve("journals"));
        PhotoWriteRecovery recovery = new PhotoWriteRecovery(reviews, journals, backups);
        try {
            assertEquals(SafePhotoWriter.Result.COMMITTED, new SafePhotoWriter(work.resolve("stages"), reviews, journals).apply(id, source, SafePhotoWriter.confirmationToken(review)));
            try (OriginalBackupPreparer.Opened changed = source.openOriginal()) { assertEquals(review.stagedSha256, OriginalStreamDigest.read(changed.stream(), changed.size())); }
        } finally {
            PhotoWriteRecovery.Observation state = recovery.inspect(id, source);
            if (state.state == EditJournalStore.State.PREPARED) recovery.abortPrepared(id, source, state); else recovery.restore(id, source, state);
        }
        try (OriginalBackupPreparer.Opened read = source.openOriginal()) { assertEquals(sha, OriginalStreamDigest.read(read.stream(), read.size())); }
        context().getContentResolver().releasePersistableUriPermission(selected, android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION | android.content.Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
        assertTrue(DocumentsContract.deleteDocument(context().getContentResolver(), sourceUri(id)));
        try (java.util.stream.Stream<Path> paths = Files.walk(root)) {
            for (Path path : (Iterable<Path>) paths.sorted(java.util.Comparator.reverseOrder())::iterator) Files.delete(path);
        }
    }
    @Test public void killDuringRestore() throws Exception {
        String id = id(); Stores stores = new Stores(root(id).resolve("workflow")); DocumentPhotoSource source = new DocumentPhotoSource(context(), sourceUri(id));
        PhotoWriteRecovery recovery = new PhotoWriteRecovery(stores.reviews, stores.journals, stores.backups);
        recovery.restore(id, killOnWrite(source), recovery.inspect(id, source));
        fail("Expected synthetic process termination");
    }
    @Test public void recoverAndRemove() throws Exception {
        String id = id(); Path root = root(id); Stores stores = new Stores(root.resolve("workflow")); Uri uri = sourceUri(id);
        DocumentPhotoSource source = new DocumentPhotoSource(context(), uri);
        PhotoWriteRecovery recovery = new PhotoWriteRecovery(stores.reviews, stores.journals, stores.backups);
        PhotoWriteRecovery.Observation observation = recovery.inspect(id, source);
        assertTrue(observation.state == EditJournalStore.State.WRITE_STARTED || observation.state == EditJournalStore.State.RESTORE_STARTED);
        recovery.restore(id, source, observation);
        assertEquals(EditJournalStore.State.RESTORED, recovery.inspect(id, source).state);
        byte[] original = Files.readAllBytes(root.resolve("original.jpg"));
        try (OriginalBackupPreparer.Opened read = source.openOriginal()) {
            assertEquals(original.length, read.size());
            assertEquals(OriginalStreamDigest.read(new ByteArrayInputStream(original), original.length), OriginalStreamDigest.read(read.stream(), read.size()));
        }
        assertTrue("Could not remove synthetic photo", DocumentsContract.deleteDocument(context().getContentResolver(), uri));
        try (java.util.stream.Stream<Path> paths = Files.walk(root)) {
            for (Path path : (Iterable<Path>) paths.sorted(java.util.Comparator.reverseOrder())::iterator) Files.delete(path);
        }
    }
    @Test public void recoverUiFixtureAndRemove() throws Exception {
        String id = id(); Path appRoot = context().getFilesDir().toPath().resolve("private-draft-reviews");
        DocumentPhotoSource source = new DocumentPhotoSource(context(), sourceUri(id));
        BackupPlanStore plans = new BackupPlanStore(appRoot.resolve("plans"));
        VerifiedBackupStore backups = new VerifiedBackupStore(appRoot.resolve("backups"));
        BackupCheckpointStore checkpoints = new BackupCheckpointStore(appRoot.resolve("checkpoints"), new BackupPreparation(plans, backups));
        DraftReviewStore reviews = new DraftReviewStore(appRoot.resolve("reviews"), appRoot.resolve("stages"), plans, checkpoints);
        EditJournalStore journals = new EditJournalStore(appRoot.resolve("journals"));
        PhotoWriteRecovery recovery = new PhotoWriteRecovery(reviews, journals, backups);
        PhotoWriteRecovery.Observation state = recovery.inspect(id, source);
        if (state.state == EditJournalStore.State.PREPARED) recovery.abortPrepared(id, source, state);
        else if (state.state == EditJournalStore.State.WRITE_STARTED || state.state == EditJournalStore.State.OUTPUT_VERIFIED
            || state.state == EditJournalStore.State.COMMITTED || state.state == EditJournalStore.State.RESTORE_STARTED) recovery.restore(id, source, state);
        state = recovery.inspect(id, source);
        if (state.state != EditJournalStore.State.CLEANED) new PrivateDraftWorkflow(appRoot).cleanupResolved(id, source, state);
        verifyUiRecoveryAndRemove();
    }
    @Test public void restoreAndRemoveResumedPhoneBatch() throws Exception {
        String first = id(), second = InstrumentationRegistry.getArguments().getString("pmeSecondId");
        assertTrue(second != null && second.matches("[a-f0-9]{32}") && !second.equals(first));
        Path marker = context().getCacheDir().toPath().resolve("pme-resume-" + first + ".txt");
        String[] saved = new String(Files.readAllBytes(marker), StandardCharsets.US_ASCII).split("\\n");
        assertEquals(2, saved.length); assertEquals(second, saved[0]); String batch = saved[1]; assertTrue(batch.matches("[a-f0-9]{32}"));
        Path appRoot = context().getFilesDir().toPath().resolve("private-draft-reviews");
        BackupPlanStore plans = new BackupPlanStore(appRoot.resolve("plans")); VerifiedBackupStore backups = new VerifiedBackupStore(appRoot.resolve("backups"));
        BackupCheckpointStore checkpoints = new BackupCheckpointStore(appRoot.resolve("checkpoints"), new BackupPreparation(plans, backups));
        DraftReviewStore reviews = new DraftReviewStore(appRoot.resolve("reviews"), appRoot.resolve("stages"), plans, checkpoints);
        EditJournalStore journals = new EditJournalStore(appRoot.resolve("journals"));
        ConfirmedBatchPlanStore batches = new ConfirmedBatchPlanStore(appRoot.resolve("batches"), reviews, journals);
        ConfirmedBatchPlanStore.Plan plan = batches.readConfirmed(batch);
        assertEquals(2, plan.entries.size()); assertEquals(first, plan.entries.get(0).reviewId); assertEquals(second, plan.entries.get(1).reviewId);
        PhotoWriteRecovery recovery = new PhotoWriteRecovery(reviews, journals, backups);
        for (String item : new String[]{first, second}) {
            DocumentPhotoSource source = new DocumentPhotoSource(context(), sourceUri(item));
            PhotoWriteRecovery.Observation state = recovery.inspect(item, source);
            assertEquals(EditJournalStore.State.COMMITTED, state.state); recovery.restore(item, source, state);
            byte[] original = Files.readAllBytes(root(item).resolve("original.jpg"));
            try (OriginalBackupPreparer.Opened read = source.openOriginal()) {
                assertEquals(original.length, read.size());
                assertEquals(OriginalStreamDigest.read(new ByteArrayInputStream(original), original.length), OriginalStreamDigest.read(read.stream(), read.size()));
            }
        }
        for (String item : new String[]{first, second}) Files.deleteIfExists(appRoot.resolve("outcomes").resolve(batch + "." + item + ".outcome"));
        Files.deleteIfExists(appRoot.resolve("batches").resolve(batch + ".confirmed")); Files.delete(appRoot.resolve("batches").resolve(batch + ".batch"));
        Files.deleteIfExists(appRoot.resolve("batches").resolve(batch + ".lock")); Files.deleteIfExists(appRoot.resolve("attempts").resolve(batch + ".attempt"));
        verifyUiRecoveryAndRemove(first); verifyUiRecoveryAndRemove(second); Files.delete(marker);
    }
    @Test public void verifyUiRecoveryAndRemove() throws Exception { verifyUiRecoveryAndRemove(id()); }
    private void verifyUiRecoveryAndRemove(String id) throws Exception {
        Path root = root(id); Uri uri = sourceUri(id); DocumentPhotoSource source = new DocumentPhotoSource(context(), uri);
        byte[] original = Files.readAllBytes(root.resolve("original.jpg"));
        try (OriginalBackupPreparer.Opened read = source.openOriginal()) {
            assertEquals(original.length, read.size());
            assertEquals(OriginalStreamDigest.read(new ByteArrayInputStream(original), original.length), OriginalStreamDigest.read(read.stream(), read.size()));
        }
        Path appRoot = context().getFilesDir().toPath().resolve("private-draft-reviews");
        BackupPlanStore plans = new BackupPlanStore(appRoot.resolve("plans"));
        VerifiedBackupStore backups = new VerifiedBackupStore(appRoot.resolve("backups"));
        BackupCheckpointStore checkpoints = new BackupCheckpointStore(appRoot.resolve("checkpoints"), new BackupPreparation(plans, backups));
        DraftReviewStore reviews = new DraftReviewStore(appRoot.resolve("reviews"), appRoot.resolve("stages"), plans, checkpoints);
        EditJournalStore journals = new EditJournalStore(appRoot.resolve("journals"));
        boolean cleaned = "true".equals(InstrumentationRegistry.getArguments().getString("pmeUiExpectCleaned"));
        assertEquals(cleaned ? EditJournalStore.State.CLEANED : EditJournalStore.State.RESTORED,
            new PhotoWriteRecovery(reviews, journals, backups).inspect(id, source).state);
        if (cleaned) { assertFalse(backups.hasData(id)); assertFalse(backups.hasRecord(id)); }
        try (EditJournalStore.OperationGuard operation = journals.acquireOperation()) {
            try (EditJournalStore.Guard guard = journals.acquire(id)) {
                PrivateDraftInventory.discard(appRoot, id, operation, guard);
            }
            try (java.nio.file.DirectoryStream<Path> files = Files.newDirectoryStream(appRoot.resolve("journals"), id + ".*")) {
                for (Path file : files) Files.delete(file);
            }
            Files.deleteIfExists(appRoot.resolve("committed-history").resolve(id + ".history"));
        }
        assertTrue(DocumentsContract.deleteDocument(context().getContentResolver(), uri));
        try (java.util.stream.Stream<Path> paths = Files.walk(root)) {
            for (Path path : (Iterable<Path>) paths.sorted(java.util.Comparator.reverseOrder())::iterator) Files.delete(path);
        }
    }
}
