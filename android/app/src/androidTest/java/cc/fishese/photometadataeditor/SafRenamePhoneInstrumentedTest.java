package cc.fishese.photometadataeditor;

import android.content.Context;
import android.net.Uri;
import android.provider.DocumentsContract;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.UUID;
import org.junit.Test;
import org.junit.runner.RunWith;
import static org.junit.Assert.*;

/** Uses only uniquely named synthetic documents in the explicitly granted testexif folder. */
@RunWith(AndroidJUnit4.class)
public final class SafRenamePhoneInstrumentedTest {
    @Test public void modificationTimeAttemptSurvivesStoreRecreation() throws Exception {
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        String batch = UUID.randomUUID().toString().replace("-", "");
        String photo = UUID.randomUUID().toString().replace("-", "");
        MtimeOutcomeStore store = new MtimeOutcomeStore(context);
        store.request(batch, Collections.singletonList(new BatchHistory.Item(photo, "synthetic.jpg", BatchHistory.State.PENDING, null)));
        assertEquals("REQUESTED", new MtimeOutcomeStore(context).read(batch, photo));
        store.record(batch, photo, "STARTED");
        assertEquals("STARTED", new MtimeOutcomeStore(context).read(batch, photo));
        store.record(batch, photo, "UPDATED");
        assertEquals("UPDATED", new MtimeOutcomeStore(context).read(batch, photo));
    }

    @Test public void renamesAndRevertsSyntheticPairThroughPhoneProvider() throws Exception {
        assertEquals("true", InstrumentationRegistry.getArguments().getString("pmePhoneTest"));
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        Uri tree = PhoneTestFolderInstrumentedTest.tree(context);
        assertNotNull("Grant read/write access to the authorized testexif folder", tree);
        String id = UUID.randomUUID().toString().replace("-", "");
        String sourceStem = "pme-rename-phone-" + id;
        String targetStem = "pme-renamed-phone-" + id;
        Uri parent = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree));
        Uri jpeg = DocumentsContract.createDocument(context.getContentResolver(), parent, "image/jpeg", sourceStem + ".JPG");
        Uri raw = DocumentsContract.createDocument(context.getContentResolver(), parent, "application/octet-stream", sourceStem + ".ORF");
        assertNotNull(jpeg); assertNotNull(raw);
        assertEquals("primary:testexif/" + sourceStem + ".JPG", DocumentsContract.getDocumentId(jpeg));
        assertEquals("primary:testexif/" + sourceStem + ".ORF", DocumentsContract.getDocumentId(raw));
        try (OutputStream out = context.getContentResolver().openOutputStream(jpeg, "w")) {
            assertNotNull(out); out.write(new byte[]{(byte) 0xff, (byte) 0xd8, 1, 2, (byte) 0xff, (byte) 0xd9});
        }
        try (OutputStream out = context.getContentResolver().openOutputStream(raw, "w")) {
            assertNotNull(out); out.write(new byte[]{4, 3, 2, 1});
        }
        Path history = Files.createTempDirectory(context.getCacheDir().toPath(), "pme-rename-phone-");
        SafRenameManager.FolderOps ops = SafRenameManager.androidFolderOps(context);
        String jpegHash = ops.digest(jpeg.toString()), rawHash = ops.digest(raw.toString());
        SafRenameManager manager = new SafRenameManager(history, ops);
        SafRenameManager.BatchRecord applied = manager.applyBatch(tree.toString(), Collections.singletonList(
            new SafRenameManager.RenameRequest(id, jpeg.toString(), sourceStem + ".JPG", targetStem + ".JPG",
                raw.toString(), sourceStem + ".ORF", targetStem + ".ORF", jpegHash)));
        assertEquals("RENAMED", applied.items.get(0).status);
        assertEquals(jpegHash, ops.digest(applied.items.get(0).newJpegUri));
        assertEquals(rawHash, ops.digest(applied.items.get(0).newOrfUri));
        // Reopen the persisted record to exercise the on-device directory-sync and decode path.
        SafRenameManager.BatchRecord restored = new SafRenameManager(history, ops).revertBatch(applied.renameId);
        assertEquals("REVERTED", restored.status);
        assertEquals(jpegHash, ops.digest(jpeg.toString()));
        assertEquals(rawHash, ops.digest(raw.toString()));
        // Delete only the exact synthetic documents after both originals have been verified.
        assertTrue(DocumentsContract.deleteDocument(context.getContentResolver(), jpeg));
        assertTrue(DocumentsContract.deleteDocument(context.getContentResolver(), raw));
    }
}
