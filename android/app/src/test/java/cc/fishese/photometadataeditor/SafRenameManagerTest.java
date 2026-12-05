package cc.fishese.photometadataeditor;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import static org.junit.Assert.*;

public final class SafRenameManagerTest {
    private static final String FOLDER_URI = "content://com.android.externalstorage.documents/tree/primary%3Atestexif";
    private Path tempDir;
    private FakeFolderOps ops;
    private SafRenameManager manager;

    private static final class FakeFolderOps implements SafRenameManager.FolderOps {
        final Map<String, String> uriToName = new HashMap<>();
        final Map<String, String> uriToContents = new HashMap<>();
        final Set<String> scanned = new HashSet<>();
        String forceAutoSuffixFor = null;
        String failRenameFor = null;
        String failQueryFor = null;

        String add(String name) {
            String uri = FOLDER_URI + "/document/primary%3Atestexif%2F" + name;
            uriToName.put(uri, name);
            uriToContents.put(uri, "original:" + name);
            return uri;
        }

        @Override public Map<String, List<SafRenameManager.DocEntry>> listChildrenByLowerName(String folderUri) {
            Map<String, List<SafRenameManager.DocEntry>> map = new HashMap<>();
            for (Map.Entry<String, String> entry : uriToName.entrySet()) {
                String key = entry.getValue().toLowerCase(Locale.ROOT);
                map.computeIfAbsent(key, ignored -> new ArrayList<>())
                    .add(new SafRenameManager.DocEntry(entry.getValue(), entry.getKey()));
            }
            return map;
        }

        @Override public String renameDocument(String docUri, String targetDisplayName) throws Exception {
            String current = uriToName.get(docUri);
            if (current == null) throw new IOException("Missing document");
            if (current.equals(failRenameFor)) throw new IOException("Simulated rename failure");
            String assigned = current.equals(forceAutoSuffixFor)
                ? targetDisplayName.replace(".JPG", " (1).JPG")
                : targetDisplayName;
            uriToName.remove(docUri);
            String contents = uriToContents.remove(docUri);
            String nextUri = FOLDER_URI + "/document/primary%3Atestexif%2F" + assigned;
            uriToName.put(nextUri, assigned);
            uriToContents.put(nextUri, contents);
            return nextUri;
        }

        @Override public String queryDisplayName(String docUri) throws Exception {
            String name = uriToName.get(docUri);
            if (name == null) throw new IOException("Missing renamed document");
            if (name.equals(failQueryFor)) throw new IOException("Simulated post-rename query failure");
            return name;
        }

        @Override public void scanFile(String docUri) {
            scanned.add(docUri);
        }
        @Override public String digest(String docUri) throws Exception {
            String contents = uriToContents.get(docUri);
            if (contents == null) throw new IOException("Missing file");
            return contents;
        }
    }

    @Before public void setUp() throws Exception {
        tempDir = Files.createTempDirectory("saf-rename-test-");
        ops = new FakeFolderOps();
        manager = new SafRenameManager(tempDir, ops);
    }

    @After public void tearDown() throws Exception {
        if (tempDir == null) return;
        try (Stream<Path> paths = Files.walk(tempDir)) {
            for (Path p : (Iterable<Path>) paths.sorted(Comparator.reverseOrder())::iterator) Files.deleteIfExists(p);
        }
    }

    @Test public void renamesPairedJpegAndOrfRecordsHistoryAndRevertsCleanly() throws Exception {
        String jpgUri = ops.add("P4170211.JPG");
        String orfUri = ops.add("P4170211.ORF");
        String soloUri = ops.add("P4170212.JPG");

        SafRenameManager.BatchRecord record = manager.applyBatch(FOLDER_URI, Arrays.asList(
            new SafRenameManager.RenameRequest("rev1", jpgUri, "P4170211.JPG", "IMG_20251203_100000_001.JPG",
                orfUri, "P4170211.ORF", "IMG_20251203_100000_001.ORF"),
            new SafRenameManager.RenameRequest("rev2", soloUri, "P4170212.JPG", "20251203_100005_P4170212.JPG",
                null, null, null)
        ));

        assertEquals("APPLIED", record.status);
        assertEquals(2, record.items.size());
        assertEquals("RENAMED", record.items.get(0).status);
        assertEquals("IMG_20251203_100000_001.JPG", record.items.get(0).actualJpegName);
        assertEquals("IMG_20251203_100000_001.ORF", record.items.get(0).actualOrfName);
        assertEquals("RENAMED", record.items.get(1).status);
        assertTrue(ops.uriToName.containsValue("IMG_20251203_100000_001.JPG"));
        assertTrue(ops.uriToName.containsValue("IMG_20251203_100000_001.ORF"));
        assertTrue(ops.uriToName.containsValue("20251203_100005_P4170212.JPG"));
        assertFalse(ops.uriToName.containsValue("P4170211.JPG"));

        List<SafRenameManager.BatchRecord> history = manager.listHistory();
        assertEquals(1, history.size());
        assertEquals(record.renameId, history.get(0).renameId);

        SafRenameManager.BatchRecord reverted = manager.revertBatch(record.renameId);
        assertEquals("REVERTED", reverted.status);
        assertTrue(reverted.items.get(0).reverted);
        assertTrue(reverted.items.get(1).reverted);
        assertTrue(ops.uriToName.containsValue("P4170211.JPG"));
        assertTrue(ops.uriToName.containsValue("P4170211.ORF"));
        assertTrue(ops.uriToName.containsValue("P4170212.JPG"));
    }

    @Test public void detectsCollisionsAutoSuffixAndPartialOrfFailureSafely() throws Exception {
        String existingUri = ops.add("IMG_20251203_100000_001.JPG");
        String collideUri = ops.add("P1.JPG");
        String autoUri = ops.add("P2.JPG");
        String autoOrf = ops.add("P2.ORF");
        String partialUri = ops.add("P3.JPG");
        String partialOrf = ops.add("P3.ORF");
        ops.forceAutoSuffixFor = "P2.JPG";

        SafRenameManager.BatchRecord record = manager.applyBatch(FOLDER_URI, Arrays.asList(
            new SafRenameManager.RenameRequest("r0", existingUri, "IMG_20251203_100000_001.JPG", "IMG_20251203_100000_001.JPG", null, null, null),
            new SafRenameManager.RenameRequest("r1", collideUri, "P1.JPG", "IMG_20251203_100000_001.JPG", null, null, null),
            new SafRenameManager.RenameRequest("r2", autoUri, "P2.JPG", "IMG_20251203_100001_001.JPG", autoOrf, "P2.ORF", "IMG_20251203_100001_001.ORF"),
            new SafRenameManager.RenameRequest("r3", partialUri, "P3.JPG", "IMG_20251203_100002_001.JPG", partialOrf, "P3.ORF", "IMG_20251203_100002_001.ORF")
        ));

        assertEquals("UNCHANGED", record.items.get(0).status);
        assertEquals("SKIPPED", record.items.get(1).status);
        assertEquals("AUTO_SUFFIXED", record.items.get(2).status);
        assertEquals("IMG_20251203_100001_001 (1).JPG", record.items.get(2).actualJpegName);
        assertTrue(ops.uriToName.containsValue("P2.ORF"));
        assertEquals("RENAMED", record.items.get(3).status);

        // Reverting restores both the auto-suffixed JPEG and the partial JPEG cleanly.
        ops.forceAutoSuffixFor = null;
        ops.failRenameFor = null;
        SafRenameManager.BatchRecord reverted = manager.revertBatch(record.renameId);
        assertEquals("REVERTED", reverted.status);
        assertTrue(ops.uriToName.containsValue("P2.JPG"));
        assertTrue(ops.uriToName.containsValue("P2.ORF"));
        assertTrue(ops.uriToName.containsValue("P3.JPG"));
        assertTrue(ops.uriToName.containsValue("P3.ORF"));
    }

    @Test public void uncertainProviderFailureKeepsIntentInHistory() throws Exception {
        String jpg = ops.add("P4.JPG");
        String raw = ops.add("P4.ORF");
        ops.failQueryFor = "NEW.ORF";
        try {
            manager.applyBatch(FOLDER_URI, Collections.singletonList(
                new SafRenameManager.RenameRequest("r4", jpg, "P4.JPG", "NEW.JPG", raw, "P4.ORF", "NEW.ORF")));
            fail("Expected uncertain provider result");
        } catch (IOException expected) { assertTrue(expected.getMessage().contains("uncertain")); }
        SafRenameManager.BatchRecord saved = manager.listHistory().get(0);
        assertEquals("IN_PROGRESS", saved.status);
        assertEquals("ORF_RENAME_PENDING", saved.items.get(0).status);
        assertTrue(ops.uriToName.containsValue("NEW.JPG"));
        assertTrue(ops.uriToName.containsValue("NEW.ORF"));
        ops.add("P4.ORF"); // A conflicting original name makes the interrupted result ambiguous.
        SafRenameManager.BatchRecord checked = manager.revertBatch(saved.renameId);
        assertFalse(checked.items.get(0).reverted);
        assertNotEquals("REVERTED", checked.status);
    }

    @Test public void partialRevertCanRetryTheRemainingJpeg() throws Exception {
        String jpg = ops.add("P5.JPG");
        String raw = ops.add("P5.ORF");
        SafRenameManager.BatchRecord applied = manager.applyBatch(FOLDER_URI, Collections.singletonList(
            new SafRenameManager.RenameRequest("r5", jpg, "P5.JPG", "NEW5.JPG", raw, "P5.ORF", "NEW5.ORF")));
        ops.failRenameFor = "NEW5.JPG";
        SafRenameManager.BatchRecord partial = manager.revertBatch(applied.renameId);
        assertFalse(partial.items.get(0).reverted);
        assertEquals("P5.ORF", partial.items.get(0).actualOrfName);
        assertTrue(ops.uriToName.containsValue("P5.ORF"));
        ops.failRenameFor = null;
        SafRenameManager.BatchRecord retry = manager.revertBatch(applied.renameId);
        assertEquals("REVERTED", retry.status);
        assertTrue(ops.uriToName.containsValue("P5.JPG"));
        assertTrue(ops.uriToName.containsValue("P5.ORF"));
    }

    @Test public void revertRejectsReplacementAtSameDocumentUri() throws Exception {
        String jpg = ops.add("P6.JPG");
        SafRenameManager.BatchRecord applied = manager.applyBatch(FOLDER_URI, Collections.singletonList(
            new SafRenameManager.RenameRequest("r6", jpg, "P6.JPG", "NEW6.JPG", null, null, null)));
        String renamed = applied.items.get(0).newJpegUri;
        ops.uriToContents.put(renamed, "different replacement");
        SafRenameManager.BatchRecord checked = manager.revertBatch(applied.renameId);
        assertFalse(checked.items.get(0).reverted);
        assertTrue(ops.uriToName.containsValue("NEW6.JPG"));
        assertFalse(ops.uriToName.containsValue("P6.JPG"));
    }

    @Test public void renameRejectsBytesThatDifferFromCommittedReview() throws Exception {
        String jpg = ops.add("P7.JPG");
        try {
            manager.applyBatch(FOLDER_URI, Collections.singletonList(
                new SafRenameManager.RenameRequest("r7", jpg, "P7.JPG", "NEW7.JPG", null, null, null, "different reviewed bytes")));
            fail("Expected changed bytes to stop rename");
        } catch (IOException expected) { assertTrue(expected.getMessage().contains("uncertain")); }
        assertTrue(ops.uriToName.containsValue("P7.JPG"));
        assertFalse(ops.uriToName.containsValue("NEW7.JPG"));
    }

    @Test public void rejectsInvalidFilenamesAndPathTraversal() throws Exception {
        String uri = ops.add("P1.JPG");
        SafRenameManager.BatchRecord record = manager.applyBatch(FOLDER_URI, Collections.singletonList(
            new SafRenameManager.RenameRequest("r1", uri, "P1.JPG", "../evil.JPG", null, null, null)
        ));
        assertEquals("NO_CHANGES", record.status);
        assertEquals("SKIPPED", record.items.get(0).status);
        assertTrue(ops.uriToName.containsValue("P1.JPG"));
    }
}
