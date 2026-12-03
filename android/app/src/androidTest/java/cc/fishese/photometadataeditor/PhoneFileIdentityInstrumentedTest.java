package cc.fishese.photometadataeditor;

import android.content.Context;
import android.graphics.Bitmap;
import android.media.MediaScannerConnection;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.provider.DocumentsContract;
import android.provider.MediaStore;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructStat;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import java.io.ByteArrayOutputStream;
import java.io.OutputStream;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.Test;
import org.junit.runner.RunWith;
import static org.junit.Assert.*;
import static org.junit.Assume.assumeTrue;

/** Tests only two uniquely named, disposable files in the authorized phone folder. */
@RunWith(AndroidJUnit4.class)
public class PhoneFileIdentityInstrumentedTest {
    private static String identity(Context context, Uri uri) throws Exception {
        try (ParcelFileDescriptor fd = context.getContentResolver().openFileDescriptor(uri, "rw")) {
            assertNotNull(fd);
            StructStat stat = Os.fstat(fd.getFileDescriptor());
            assertTrue(OsConstants.S_ISREG(stat.st_mode));
            return stat.st_dev + ":" + stat.st_ino;
        }
    }
    @Test public void confirmedBatchWritesAndRestoresTwoSyntheticPhotos() throws Exception {
        assumeTrue("true".equals(InstrumentationRegistry.getArguments().getString("pmePhoneTest")));
        String fixture = InstrumentationRegistry.getArguments().getString("pmeFixtureId");
        assertTrue(fixture != null && fixture.matches("[a-f0-9]{32}"));
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        Uri tree = PhoneTestFolderInstrumentedTest.tree(context); assertNotNull(tree);
        Uri parent = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree));
        java.nio.file.Path root = java.nio.file.Files.createTempDirectory(context.getCacheDir().toPath(), "pme-phone-batch-" + fixture + "-");
        Uri[] docs = new Uri[2]; String[] ids = new String[2]; byte[] original = null; boolean safe = true;
        BackupPlanStore plans = null; VerifiedBackupStore backups = null; DraftReviewStore reviews = null; EditJournalStore journals = null;
        try {
            Bitmap bitmap = Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888);
            ByteArrayOutputStream encoded = new ByteArrayOutputStream(); assertTrue(bitmap.compress(Bitmap.CompressFormat.JPEG, 90, encoded)); bitmap.recycle();
            java.nio.file.Path input = root.resolve("original.jpg"); java.nio.file.Files.write(input, encoded.toByteArray());
            androidx.exifinterface.media.ExifInterface exif = new androidx.exifinterface.media.ExifInterface(input.toString());
            exif.setAttribute(androidx.exifinterface.media.ExifInterface.TAG_DATETIME_ORIGINAL, "2026:02:24 00:00:05"); exif.saveAttributes();
            original = java.nio.file.Files.readAllBytes(input);
            String hash = OriginalStreamDigest.read(new java.io.ByteArrayInputStream(original), original.length);
            PrivateDraftWorkflow workflow = new PrivateDraftWorkflow(root.resolve("workflow"));
            CaptureTimePlan time = CaptureTimePlan.create("2026:02:24 00:00:05", null, 10, "Asia/Singapore", true, null);
            for (int i = 0; i < 2; i++) {
                String name = "pme-phone-batch-" + fixture + "-" + i + ".jpg";
                docs[i] = DocumentsContract.createDocument(context.getContentResolver(), parent, "image/jpeg", name); assertNotNull(docs[i]);
                assertEquals("primary:testexif/" + name, DocumentsContract.getDocumentId(docs[i]));
                try (OutputStream out = context.getContentResolver().openOutputStream(docs[i], "w")) { assertNotNull(out); out.write(original); }
                CountDownLatch scanned = new CountDownLatch(1);
                MediaScannerConnection.scanFile(context, new String[]{"/storage/emulated/0/testexif/" + name}, new String[]{"image/jpeg"}, (path, uri) -> scanned.countDown());
                assertTrue(scanned.await(30, TimeUnit.SECONDS));
                DocumentPhotoSource source = new DocumentPhotoSource(context, docs[i]); OriginalBackupPreparer.Hints hints = source.hints(); assertNotNull(hints);
                ids[i] = java.util.UUID.randomUUID().toString().replace("-", "");
                BackupPlanStore.Plan plan = new BackupPlanStore.Plan(ids[i], docs[i].toString(), name, hints.size, hints.modified, hash);
                workflow.prepare(plan, source, time, null, "Synthetic batch test", "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb", PrivateDraftWorkflow.requiredBytes(original.length));
            }
            java.nio.file.Path work = root.resolve("workflow");
            plans = new BackupPlanStore(work.resolve("plans")); backups = new VerifiedBackupStore(work.resolve("backups"));
            BackupCheckpointStore checkpoints = new BackupCheckpointStore(work.resolve("checkpoints"), new BackupPreparation(plans, backups));
            reviews = new DraftReviewStore(work.resolve("reviews"), work.resolve("stages"), plans, checkpoints); journals = new EditJournalStore(work.resolve("journals"));
            ConfirmedBatchPlanStore batches = new ConfirmedBatchPlanStore(work.resolve("batches"), reviews, journals);
            AndroidBatchWorkflow batchWorkflow = new AndroidBatchWorkflow(context, work);
            String batch = java.util.UUID.randomUUID().toString().replace("-", "");
            AndroidBatchWorkflow.Preview preview = batchWorkflow.prepare(batch, java.util.Arrays.asList(ids));
            assertEquals(2, preview.reviews.size()); assertEquals(ids[0], preview.reviews.get(0).source.id);
            assertThrows(java.io.IOException.class, () -> batchWorkflow.execute(batch, () -> false, null));
            batchWorkflow.confirm(batch, preview.plan.token);
            ConfirmedBatchExecutor.Result result = batchWorkflow.execute(batch, () -> false, null);
            assertFalse(result.cancelled); assertEquals(2, result.items.size());
            for (ConfirmedBatchExecutor.Item item : result.items) assertEquals(ConfirmedBatchExecutor.Status.COMMITTED, item.status);
            BatchOutcomeStore saved = new BatchOutcomeStore(work.resolve("outcomes"));
            ConfirmedBatchPlanStore.Plan reopened = batches.readConfirmed(batch);
            for (ConfirmedBatchPlanStore.Entry entry : reopened.entries) assertEquals(BatchOutcomeStore.Status.COMMITTED, saved.read(reopened, entry));
        } finally {
            for (int i = 0; i < 2; i++) if (docs[i] != null && original != null) {
                try {
                    DocumentPhotoSource source = new DocumentPhotoSource(context, docs[i]);
                    if (journals != null && ids[i] != null && journals.hasEvidence(ids[i])) {
                        PhotoWriteRecovery recovery = new PhotoWriteRecovery(reviews, journals, backups);
                        PhotoWriteRecovery.Observation state = recovery.inspect(ids[i], source);
                        if (state.state == EditJournalStore.State.PREPARED) recovery.abortPrepared(ids[i], source, state);
                        else if (state.state != EditJournalStore.State.RESTORED && state.state != EditJournalStore.State.ABORTED) recovery.restore(ids[i], source, state);
                    }
                    try (java.io.InputStream in = context.getContentResolver().openInputStream(docs[i])) {
                        assertNotNull(in); assertEquals(OriginalStreamDigest.read(new java.io.ByteArrayInputStream(original), original.length), OriginalStreamDigest.read(in, original.length));
                    }
                    assertTrue(DocumentsContract.deleteDocument(context.getContentResolver(), docs[i]));
                } catch (Throwable failure) { safe = false; android.util.Log.e("PMEBatchTest", "Retained synthetic fixture and backup", failure); }
            }
            if (safe) try (java.util.stream.Stream<java.nio.file.Path> files = java.nio.file.Files.walk(root)) {
                for (java.nio.file.Path file : (Iterable<java.nio.file.Path>) files.sorted(java.util.Comparator.reverseOrder())::iterator) java.nio.file.Files.delete(file);
            }
            assertTrue("Synthetic fixture retained because restoration could not be verified", safe);
        }
    }
    @Test public void comparesDocumentAndMediaAliases() throws Exception {
        assumeTrue("true".equals(InstrumentationRegistry.getArguments().getString("pmePhoneTest")));
        String id = InstrumentationRegistry.getArguments().getString("pmeFixtureId");
        assertTrue(id != null && id.matches("[a-f0-9]{32}"));
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        Uri tree = PhoneTestFolderInstrumentedTest.tree(context); assertNotNull(tree);
        Uri parent = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree));
        Uri[] documents = new Uri[2];
        try {
            Bitmap bitmap = Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888);
            ByteArrayOutputStream bytes = new ByteArrayOutputStream(); assertTrue(bitmap.compress(Bitmap.CompressFormat.JPEG, 90, bytes)); bitmap.recycle();
            for (int i = 0; i < 2; i++) {
                String name = "pme-phone-identity-" + id + "-" + i + ".jpg";
                documents[i] = DocumentsContract.createDocument(context.getContentResolver(), parent, "image/jpeg", name);
                assertNotNull(documents[i]);
                assertEquals("primary:testexif/" + name, DocumentsContract.getDocumentId(documents[i]));
                try (OutputStream output = context.getContentResolver().openOutputStream(documents[i], "w")) { assertNotNull(output); output.write(bytes.toByteArray()); }
                CountDownLatch scanned = new CountDownLatch(1);
                MediaScannerConnection.scanFile(context, new String[]{"/storage/emulated/0/testexif/" + name}, new String[]{"image/jpeg"}, (path, uri) -> scanned.countDown());
                assertTrue(scanned.await(30, TimeUnit.SECONDS));
            }
            String first = identity(context, documents[0]);
            assertEquals(first, identity(context, documents[0]));
            assertNotEquals(first, identity(context, documents[1]));
            Uri media = MediaStore.getMediaUri(context, documents[0]); assertNotNull(media);
            assertEquals("Document and MediaStore aliases must identify the same physical file", first, identity(context, media));
            AndroidBatchSourceResolver resolver = new AndroidBatchSourceResolver(context);
            BackupPlanStore.Plan documentPlan = new BackupPlanStore.Plan(id, documents[0].toString(), "synthetic.jpg", bytes.size(), 0, "0".repeat(64));
            BackupPlanStore.Plan mediaPlan = new BackupPlanStore.Plan(id, media.toString(), "synthetic.jpg", bytes.size(), 0, "0".repeat(64));
            ConfirmedBatchExecutor.Resolved doc = resolver.resolve(documentPlan), alias = resolver.resolve(mediaPlan);
            assertEquals(doc.physicalIdentity, alias.physicalIdentity);
            try (MutablePhotoSource.UpdateSession ignored = doc.source.openForUpdate()) { assertEquals(bytes.size(), ignored.size()); }
            DocumentPhotoSource wrong = new DocumentPhotoSource(context, documents[0], new DocumentPhotoSource.FileIdentity(Long.MIN_VALUE, Long.MIN_VALUE));
            assertThrows(java.io.IOException.class, () -> wrong.openForUpdate());
            BackupPlanStore.Plan unsupported = new BackupPlanStore.Plan(id, "content://example/photo", "synthetic.jpg", bytes.size(), 0, "0".repeat(64));
            assertThrows(java.io.IOException.class, () -> resolver.resolve(unsupported));
            try (ParcelFileDescriptor verify = context.getContentResolver().openFileDescriptor(documents[0], "r")) { assertNotNull(verify); assertEquals(bytes.size(), verify.getStatSize()); }
        } finally {
            for (Uri document : documents) if (document != null) assertTrue(DocumentsContract.deleteDocument(context.getContentResolver(), document));
        }
    }
}