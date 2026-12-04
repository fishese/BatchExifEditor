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
        final Set<String> scanned = new HashSet<>();
        String forceAutoSuffixFor = null;
        String failRenameFor = null;

        String add(String name) {
            String uri = FOLDER_URI + "/document/primary%3Atestexif%2F" + name;
            uriToName.put(uri, name);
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
            String nextUri = FOLDER_URI + "/document/primary%3Atestexif%2F" + assigned;
            uriToName.put(nextUri, assigned);
            return nextUri;
        }

        @Override public String queryDisplayName(String docUri) throws Exception {
            String name = uriToName.get(docUri);
            if (name == null) throw new IOException("Missing renamed document");
            return name;
        }

        @Override public void scanFile(String docUri) {
            scanned.add(docUri);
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
        ops.failRenameFor = "P3.ORF";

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
        assertEquals("JPEG_ONLY_ORF_FAILED", record.items.get(3).status);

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
