package cc.fishese.photometadataeditor;

import android.content.Context;
import android.database.Cursor;
import android.media.MediaScannerConnection;
import android.net.Uri;
import android.os.Environment;
import android.provider.DocumentsContract;
import android.provider.OpenableColumns;
import android.system.Os;
import android.system.OsConstants;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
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
import java.util.UUID;

/**
 * Practical Android SAF folder-mode JPEG (+ matching ORF companion) renaming with
 * live folder pre-checks, post-rename exact-name verification, and durable revert logs.
 */
final class SafRenameManager {
    private static final int MAGIC = 0x504d524e, VERSION = 2, MAX_RECORD_BYTES = 1024 * 1024;
    private static final int MAX_ITEMS = 256;
    private static final int MAX_NAME_LENGTH = 200;
    private static final int MAX_HISTORY_FILES = 100;

    static final class DocEntry {
        final String name;
        final String uri;
        DocEntry(String name, String uri) {
            this.name = name;
            this.uri = uri;
        }
    }

    interface FolderOps {
        Map<String, List<DocEntry>> listChildrenByLowerName(String folderUri) throws Exception;
        String renameDocument(String docUri, String targetDisplayName) throws Exception;
        String queryDisplayName(String docUri) throws Exception;
        void scanFile(String docUri);
        String digest(String docUri) throws Exception;
        default void syncHistory(Path directory) throws Exception { }
    }

    static final class RenameRequest {
        final String reviewId;
        final String jpegUri;
        final String originalJpegName;
        final String targetJpegName;
        final String companionUri;
        final String originalOrfName;
        final String targetOrfName;
        final String expectedJpegDigest;

        RenameRequest(String reviewId, String jpegUri, String originalJpegName, String targetJpegName,
                      String companionUri, String originalOrfName, String targetOrfName) {
            this(reviewId, jpegUri, originalJpegName, targetJpegName, companionUri, originalOrfName, targetOrfName, null);
        }
        RenameRequest(String reviewId, String jpegUri, String originalJpegName, String targetJpegName,
                      String companionUri, String originalOrfName, String targetOrfName, String expectedJpegDigest) {
            this.reviewId = reviewId;
            this.jpegUri = jpegUri;
            this.originalJpegName = originalJpegName;
            this.targetJpegName = targetJpegName;
            this.companionUri = companionUri;
            this.originalOrfName = originalOrfName;
            this.targetOrfName = targetOrfName;
            this.expectedJpegDigest = expectedJpegDigest;
        }
    }

    static final class RecordItem {
        final String reviewId;
        final String originalJpegName;
        final String targetJpegName;
        final String actualJpegName;
        final String originalJpegUri;
        final String newJpegUri;
        final String originalOrfName;
        final String targetOrfName;
        final String actualOrfName;
        final String originalOrfUri;
        final String newOrfUri;
        final String status;
        final String reason;
        final boolean reverted;
        final String revertNote;
        String jpegDigest, orfDigest;

        RecordItem(String reviewId, String originalJpegName, String targetJpegName, String actualJpegName,
                   String originalJpegUri, String newJpegUri, String originalOrfName, String targetOrfName,
                   String actualOrfName, String originalOrfUri, String newOrfUri, String status,
                   String reason, boolean reverted, String revertNote) {
            this.reviewId = reviewId;
            this.originalJpegName = originalJpegName;
            this.targetJpegName = targetJpegName;
            this.actualJpegName = actualJpegName;
            this.originalJpegUri = originalJpegUri;
            this.newJpegUri = newJpegUri;
            this.originalOrfName = originalOrfName;
            this.targetOrfName = targetOrfName;
            this.actualOrfName = actualOrfName;
            this.originalOrfUri = originalOrfUri;
            this.newOrfUri = newOrfUri;
            this.status = status;
            this.reason = reason;
            this.reverted = reverted;
            this.revertNote = revertNote;
        }

        boolean wasRenamed() {
            return (actualJpegName != null && !actualJpegName.equals(originalJpegName))
                || (actualOrfName != null && originalOrfName != null && !actualOrfName.equals(originalOrfName));
        }

        private void writeTo(DataOutputStream out) throws IOException {
            writeNullable(out, reviewId);
            out.writeUTF(originalJpegName);
            out.writeUTF(targetJpegName);
            writeNullable(out, actualJpegName);
            writeNullable(out, originalJpegUri);
            writeNullable(out, newJpegUri);
            writeNullable(out, originalOrfName);
            writeNullable(out, targetOrfName);
            writeNullable(out, actualOrfName);
            writeNullable(out, originalOrfUri);
            writeNullable(out, newOrfUri);
            out.writeUTF(status);
            writeNullable(out, reason);
            out.writeBoolean(reverted);
            writeNullable(out, revertNote);
            writeNullable(out, jpegDigest);
            writeNullable(out, orfDigest);
        }

        private static RecordItem readFrom(DataInputStream in, int version) throws IOException {
            RecordItem item = new RecordItem(
                readNullable(in), in.readUTF(), in.readUTF(), readNullable(in),
                readNullable(in), readNullable(in), readNullable(in), readNullable(in),
                readNullable(in), readNullable(in), readNullable(in), in.readUTF(),
                readNullable(in), in.readBoolean(), readNullable(in)
            );
            if (version >= 2) { item.jpegDigest = readNullable(in); item.orfDigest = readNullable(in); }
            return item;
        }
    }

    static final class BatchRecord {
        final String renameId;
        final long createdAt;
        final String folderUri;
        final String status;
        final List<RecordItem> items;

        BatchRecord(String renameId, long createdAt, String folderUri, String status, List<RecordItem> items) {
            this.renameId = renameId;
            this.createdAt = createdAt;
            this.folderUri = folderUri;
            this.status = status;
            this.items = Collections.unmodifiableList(new ArrayList<>(items));
        }

        byte[] encode() throws Exception {
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            try (DataOutputStream out = new DataOutputStream(bytes)) {
                out.writeInt(MAGIC);
                out.writeInt(VERSION);
                out.writeUTF(renameId);
                out.writeLong(createdAt);
                out.writeUTF(folderUri);
                out.writeUTF(status);
                out.writeInt(items.size());
                for (RecordItem item : items) item.writeTo(out);
            }
            byte[] body = bytes.toByteArray();
            if (body.length > MAX_RECORD_BYTES - 32) throw new IOException("Rename record too large");
            bytes.write(MessageDigest.getInstance("SHA-256").digest(body));
            return bytes.toByteArray();
        }

        static BatchRecord decode(byte[] data) throws Exception {
            if (data == null || data.length < 44 || data.length > MAX_RECORD_BYTES) throw new IOException("Invalid rename record");
            byte[] body = Arrays.copyOf(data, data.length - 32);
            byte[] checksum = Arrays.copyOfRange(data, data.length - 32, data.length);
            if (!MessageDigest.isEqual(checksum, MessageDigest.getInstance("SHA-256").digest(body))) {
                throw new IOException("Rename record checksum mismatch");
            }
            try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(body))) {
                if (in.readInt() != MAGIC) throw new IOException("Unsupported rename record version");
                int version = in.readInt();
                if (version < 1 || version > VERSION) throw new IOException("Unsupported rename record version");
                String id = in.readUTF();
                if (!id.matches("[a-f0-9]{32}")) throw new IOException("Invalid rename record ID");
                long createdAt = in.readLong();
                String folderUri = in.readUTF();
                String status = in.readUTF();
                int count = in.readInt();
                if (count < 0 || count > MAX_ITEMS) throw new IOException("Invalid rename item count");
                List<RecordItem> items = new ArrayList<>(count);
                for (int i = 0; i < count; i++) items.add(RecordItem.readFrom(in, version));
                if (in.available() != 0) throw new IOException("Unexpected trailing rename record data");
                return new BatchRecord(id, createdAt, folderUri, status, items);
            }
        }
    }

    private final Path historyDirectory;
    private final FolderOps ops;

    SafRenameManager(Path historyDirectory, FolderOps ops) throws IOException {
        if (historyDirectory == null || ops == null) throw new IllegalArgumentException("Missing rename storage or folder operations");
        Files.createDirectories(historyDirectory);
        if (!Files.isDirectory(historyDirectory, LinkOption.NOFOLLOW_LINKS)) throw new IOException("Invalid rename history directory");
        this.historyDirectory = historyDirectory;
        this.ops = ops;
    }

    static FolderOps androidFolderOps(Context context) {
        Context app = context.getApplicationContext();
        return new FolderOps() {
            @Override public String digest(String docUri) throws Exception {
                MessageDigest digest = MessageDigest.getInstance("SHA-256");
                try (java.io.InputStream in = app.getContentResolver().openInputStream(Uri.parse(docUri))) {
                    if (in == null) throw new IOException("Cannot read file for rename verification");
                    byte[] buffer = new byte[65536];
                    int n;
                    while ((n = in.read(buffer)) != -1) {
                        if (Thread.currentThread().isInterrupted()) throw new InterruptedException("Rename verification interrupted");
                        digest.update(buffer, 0, n);
                    }
                }
                StringBuilder hex = new StringBuilder(64);
                for (byte b : digest.digest()) hex.append(String.format(Locale.ROOT, "%02x", b & 0xff));
                return hex.toString();
            }
            @Override public void syncHistory(Path directory) throws Exception {
                java.io.FileDescriptor fd = Os.open(directory.toString(), OsConstants.O_RDONLY | OsConstants.O_CLOEXEC | OsConstants.O_NOFOLLOW, 0);
                try { Os.fsync(fd); } finally { Os.close(fd); }
            }
            @Override public Map<String, List<DocEntry>> listChildrenByLowerName(String folderUri) throws Exception {
                Uri tree = Uri.parse(folderUri);
                String treeId = DocumentsContract.getTreeDocumentId(tree);
                if (treeId == null || !treeId.toLowerCase(Locale.ROOT).startsWith("primary:")) {
                    throw new IOException("Renaming is only supported on internal shared storage folders");
                }
                Uri children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, treeId);
                String[] cols = { DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME };
                Map<String, List<DocEntry>> map = new HashMap<>();
                try (Cursor cursor = app.getContentResolver().query(children, cols, null, null, null)) {
                    if (cursor == null) throw new IOException("Could not read folder contents");
                    while (cursor.moveToNext()) {
                        String id = cursor.getString(0);
                        String name = cursor.getString(1);
                        if (id == null || name == null) continue;
                        Uri docUri = DocumentsContract.buildDocumentUriUsingTree(tree, id);
                        String key = name.toLowerCase(Locale.ROOT);
                        map.computeIfAbsent(key, ignored -> new ArrayList<>()).add(new DocEntry(name, docUri.toString()));
                    }
                }
                return map;
            }

            @Override public String renameDocument(String docUri, String targetDisplayName) throws Exception {
                Uri renamed = DocumentsContract.renameDocument(app.getContentResolver(), Uri.parse(docUri), targetDisplayName);
                if (renamed == null) throw new IOException("Storage provider did not return renamed document");
                return renamed.toString();
            }

            @Override public String queryDisplayName(String docUri) throws Exception {
                try (Cursor cursor = app.getContentResolver().query(Uri.parse(docUri), new String[]{ OpenableColumns.DISPLAY_NAME }, null, null, null)) {
                    if (cursor != null && cursor.moveToFirst() && !cursor.isNull(0)) return cursor.getString(0);
                }
                throw new IOException("Could not read renamed file name");
            }

            @Override public void scanFile(String docUri) {
                try {
                    Uri parsed = Uri.parse(docUri);
                    if (!"com.android.externalstorage.documents".equals(parsed.getAuthority())) return;
                    String docId = DocumentsContract.getDocumentId(parsed);
                    if (docId == null || !docId.startsWith("primary:")) return;
                    String relative = docId.substring("primary:".length());
                    if (relative.isEmpty()) return;
                    File base = Environment.getExternalStorageDirectory().getCanonicalFile();
                    File file = new File(base, relative).getCanonicalFile();
                    if (!file.toPath().startsWith(base.toPath()) || file.equals(base)) return;
                    MediaScannerConnection.scanFile(app, new String[]{ file.getPath() }, null, null);
                } catch (Exception ignored) { /* Best-effort gallery refresh. */ }
            }
        };
    }

    static boolean isValidTargetName(String name, boolean raw) {
        if (name == null || name.isEmpty() || name.length() > MAX_NAME_LENGTH) return false;
        if (name.startsWith(".") || name.endsWith(".") || name.startsWith(" ") || name.endsWith(" ")) return false;
        if (name.contains("..")) return false;
        for (int i = 0; i < name.length(); i++) {
            char c = name.charAt(i);
            if (c < 0x20 || c == 0x7f || c == '/' || c == '\\' || c == ':' || c == '*'
                || c == '?' || c == '"' || c == '<' || c == '>' || c == '|') return false;
        }
        String lower = name.toLowerCase(Locale.ROOT);
        if (raw) return lower.endsWith(".orf") && lower.length() > 4;
        return (lower.endsWith(".jpg") && lower.length() > 4) || (lower.endsWith(".jpeg") && lower.length() > 5);
    }

    private static String stemLower(String filename) {
        int dot = filename.lastIndexOf('.');
        return dot <= 0 ? "" : filename.substring(0, dot).toLowerCase(Locale.ROOT);
    }

    private static boolean hasStemCollision(Set<String> occupied, String targetStemLower, Set<String> ownLower) {
        for (String ext : new String[]{ ".jpg", ".jpeg", ".orf" }) {
            String candidate = targetStemLower + ext;
            if (occupied.contains(candidate) && !ownLower.contains(candidate)) return true;
        }
        return false;
    }

    BatchRecord applyBatch(String folderUri, List<RenameRequest> requests) throws Exception {
        if (folderUri == null || !folderUri.startsWith("content://")) {
            throw new IllegalArgumentException("A selected internal folder is required for renaming");
        }
        if (requests == null || requests.isEmpty() || requests.size() > MAX_ITEMS) {
            throw new IllegalArgumentException("Choose between 1 and " + MAX_ITEMS + " photos to rename");
        }
        Map<String, List<DocEntry>> live = ops.listChildrenByLowerName(folderUri);
        Set<String> occupied = new HashSet<>(live.keySet());
        List<RecordItem> results = new ArrayList<>();
        int renamedAny = 0;
        String renameId = UUID.randomUUID().toString().replace("-", "");
        long createdAt = System.currentTimeMillis();

        for (RenameRequest req : requests) {
            if (Thread.currentThread().isInterrupted()) throw new InterruptedException("Rename batch interrupted");
            live = ops.listChildrenByLowerName(folderUri);
            occupied = new HashSet<>(live.keySet());
            if (req == null || req.originalJpegName == null || req.targetJpegName == null || req.jpegUri == null) {
                results.add(failedItem(req, "SKIPPED", "Missing filename details"));
                continue;
            }
            if (!isValidTargetName(req.targetJpegName, false)) {
                results.add(failedItem(req, "SKIPPED", "Target JPEG filename is invalid"));
                continue;
            }
            boolean hasOrf = req.originalOrfName != null && !req.originalOrfName.isEmpty();
            if (hasOrf) {
                if (req.targetOrfName == null || !isValidTargetName(req.targetOrfName, true)) {
                    results.add(failedItem(req, "SKIPPED", "Target ORF filename is invalid"));
                    continue;
                }
                if (!stemLower(req.targetJpegName).equals(stemLower(req.targetOrfName))) {
                    results.add(failedItem(req, "SKIPPED", "Target JPEG and ORF names do not match"));
                    continue;
                }
            }

            String origJpegKey = req.originalJpegName.toLowerCase(Locale.ROOT);
            List<DocEntry> jpegMatches = live.get(origJpegKey);
            if (jpegMatches == null || jpegMatches.size() != 1 || !req.jpegUri.equals(jpegMatches.get(0).uri)) {
                results.add(failedItem(req, "SKIPPED", "JPEG file changed or could not be found in this folder"));
                continue;
            }
            DocEntry jpegEntry = jpegMatches.get(0);

            DocEntry orfEntry = null;
            String origOrfKey = null;
            if (hasOrf) {
                origOrfKey = req.originalOrfName.toLowerCase(Locale.ROOT);
                List<DocEntry> orfMatches = live.get(origOrfKey);
                if (orfMatches == null || orfMatches.size() != 1) {
                    results.add(failedItem(req, "SKIPPED", "Matching ORF companion is missing or ambiguous"));
                    continue;
                }
                if (req.companionUri != null && !req.companionUri.isEmpty() && !req.companionUri.equals(orfMatches.get(0).uri)) {
                    results.add(failedItem(req, "SKIPPED", "Matching ORF companion identity changed"));
                    continue;
                }
                orfEntry = orfMatches.get(0);
            }

            boolean jpegSame = req.originalJpegName.equals(req.targetJpegName);
            boolean orfSame = !hasOrf || req.originalOrfName.equals(req.targetOrfName);
            if (jpegSame && orfSame) {
                results.add(new RecordItem(req.reviewId, req.originalJpegName, req.targetJpegName, req.originalJpegName,
                    jpegEntry.uri, jpegEntry.uri, req.originalOrfName, req.targetOrfName, req.originalOrfName,
                    orfEntry == null ? null : orfEntry.uri, orfEntry == null ? null : orfEntry.uri,
                    "UNCHANGED", null, false, null));
                continue;
            }

            Set<String> own = new HashSet<>();
            own.add(origJpegKey);
            if (origOrfKey != null) own.add(origOrfKey);
            String targetStem = stemLower(req.targetJpegName);
            if (hasStemCollision(occupied, targetStem, own)) {
                results.add(failedItem(req, "SKIPPED", "Target filename is already in use in this folder"));
                continue;
            }

            String newJpegUri = jpegEntry.uri;
            String actualJpegName = req.originalJpegName;
            int pendingIndex = results.size();
            results.add(new RecordItem(req.reviewId, req.originalJpegName, req.targetJpegName, actualJpegName,
                jpegEntry.uri, newJpegUri, req.originalOrfName, req.targetOrfName, req.originalOrfName,
                orfEntry == null ? null : orfEntry.uri, orfEntry == null ? null : orfEntry.uri,
                "JPEG_RENAME_PENDING", "Rename was interrupted or its outcome is uncertain; inspect the folder", false, null));
            saveRecord(new BatchRecord(renameId, createdAt, folderUri, "IN_PROGRESS", results));
            try {
                if (req.expectedJpegDigest != null && !req.expectedJpegDigest.equals(results.get(pendingIndex).jpegDigest))
                    throw new IOException("JPEG no longer matches its reviewed edit");
                if (!jpegSame) {
                    Map<String, List<DocEntry>> fresh = ops.listChildrenByLowerName(folderUri);
                    List<DocEntry> current = fresh.get(origJpegKey);
                    if (current == null || current.size() != 1 || !jpegEntry.uri.equals(current.get(0).uri)
                        || hasStemCollision(fresh.keySet(), targetStem, own)
                        || !results.get(pendingIndex).jpegDigest.equals(ops.digest(jpegEntry.uri)))
                        throw new IOException("JPEG or destination changed before rename");
                    newJpegUri = ops.renameDocument(jpegEntry.uri, req.targetJpegName);
                    actualJpegName = ops.queryDisplayName(newJpegUri);
                    if (!results.get(pendingIndex).jpegDigest.equals(ops.digest(newJpegUri))) throw new IOException("Renamed JPEG bytes changed");
                    occupied.remove(origJpegKey);
                    occupied.add(actualJpegName.toLowerCase(Locale.ROOT));
                    ops.scanFile(jpegEntry.uri);
                    ops.scanFile(newJpegUri);
                }
            } catch (Exception failed) {
                // A provider may have changed the name before throwing or before the query failed.
                // Preserve the pre-operation record and stop rather than claim it was unchanged.
                throw new IOException("JPEG rename outcome is uncertain; check rename history and the folder", failed);
            }

            results.remove(pendingIndex);
            results.add(new RecordItem(req.reviewId, req.originalJpegName, req.targetJpegName, actualJpegName,
                jpegEntry.uri, newJpegUri, req.originalOrfName, req.targetOrfName, req.originalOrfName,
                orfEntry == null ? null : orfEntry.uri, orfEntry == null ? null : orfEntry.uri,
                "JPEG_RENAMED", "JPEG rename recorded; ORF rename may still be pending", false, null));
            saveRecord(new BatchRecord(renameId, createdAt, folderUri, "IN_PROGRESS", results));
            results.remove(pendingIndex);

            if (!req.targetJpegName.equals(actualJpegName)) {
                renamedAny++;
                results.add(new RecordItem(req.reviewId, req.originalJpegName, req.targetJpegName, actualJpegName,
                    jpegEntry.uri, newJpegUri, req.originalOrfName, req.targetOrfName, null,
                    orfEntry == null ? null : orfEntry.uri, null,
                    "AUTO_SUFFIXED", "Storage assigned a different filename (" + actualJpegName + "); ORF not renamed", false, null));
                continue;
            }

            if (!hasOrf || orfSame) {
                renamedAny++;
                results.add(new RecordItem(req.reviewId, req.originalJpegName, req.targetJpegName, actualJpegName,
                    jpegEntry.uri, newJpegUri, req.originalOrfName, req.targetOrfName, req.originalOrfName,
                    orfEntry == null ? null : orfEntry.uri, orfEntry == null ? null : orfEntry.uri,
                    "RENAMED", null, false, null));
                continue;
            }

            try {
                results.add(new RecordItem(req.reviewId, req.originalJpegName, req.targetJpegName, actualJpegName,
                    jpegEntry.uri, newJpegUri, req.originalOrfName, req.targetOrfName, req.originalOrfName,
                    orfEntry.uri, orfEntry.uri, "ORF_RENAME_PENDING",
                    "ORF rename was interrupted or its outcome is uncertain; inspect the folder", false, null));
                saveRecord(new BatchRecord(renameId, createdAt, folderUri, "IN_PROGRESS", results));
                Map<String, List<DocEntry>> fresh = ops.listChildrenByLowerName(folderUri);
                List<DocEntry> current = fresh.get(origOrfKey);
                if (current == null || current.size() != 1 || !orfEntry.uri.equals(current.get(0).uri)
                    || !results.get(pendingIndex).orfDigest.equals(ops.digest(orfEntry.uri)))
                    throw new IOException("ORF changed before rename");
                Set<String> pairNames = new HashSet<>();
                pairNames.add(origOrfKey);
                pairNames.add(actualJpegName.toLowerCase(Locale.ROOT));
                if (hasStemCollision(fresh.keySet(), targetStem, pairNames)) throw new IOException("Destination changed before ORF rename");
                String newOrfUri = ops.renameDocument(orfEntry.uri, req.targetOrfName);
                String actualOrfName = ops.queryDisplayName(newOrfUri);
                if (!results.get(pendingIndex).orfDigest.equals(ops.digest(newOrfUri))) throw new IOException("Renamed ORF bytes changed");
                occupied.remove(origOrfKey);
                occupied.add(actualOrfName.toLowerCase(Locale.ROOT));
                ops.scanFile(orfEntry.uri);
                ops.scanFile(newOrfUri);
                renamedAny++;
                results.remove(pendingIndex);
                if (!req.targetOrfName.equals(actualOrfName)) {
                    results.add(new RecordItem(req.reviewId, req.originalJpegName, req.targetJpegName, actualJpegName,
                        jpegEntry.uri, newJpegUri, req.originalOrfName, req.targetOrfName, actualOrfName,
                        orfEntry.uri, newOrfUri,
                        "ORF_AUTO_SUFFIXED", "ORF received a different filename (" + actualOrfName + ")", false, null));
                } else {
                    results.add(new RecordItem(req.reviewId, req.originalJpegName, req.targetJpegName, actualJpegName,
                        jpegEntry.uri, newJpegUri, req.originalOrfName, req.targetOrfName, actualOrfName,
                        orfEntry.uri, newOrfUri,
                        "RENAMED", null, false, null));
                }
            } catch (Exception failed) {
                throw new IOException("ORF rename outcome is uncertain; check rename history and the folder", failed);
            }
            saveRecord(new BatchRecord(renameId, createdAt, folderUri, "IN_PROGRESS", results));
        }

        String batchStatus = renamedAny > 0 ? "APPLIED" : "NO_CHANGES";
        BatchRecord record = new BatchRecord(renameId, createdAt, folderUri, batchStatus, results);
        if (renamedAny > 0 || Files.exists(historyDirectory.resolve(renameId + ".rename"))) saveRecord(record);
        return record;
    }

    List<BatchRecord> listHistory() throws Exception {
        List<BatchRecord> list = new ArrayList<>();
        try (DirectoryStream<Path> files = Files.newDirectoryStream(historyDirectory, "*.rename")) {
            for (Path file : files) {
                if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) continue;
                String name = file.getFileName().toString();
                if (!name.matches("[a-f0-9]{32}\\.rename")) continue;
                try {
                    list.add(BatchRecord.decode(Files.readAllBytes(file)));
                } catch (Exception ignored) { /* Skip malformed record safely. */ }
            }
        }
        list.sort(Comparator.comparingLong((BatchRecord r) -> r.createdAt).reversed());
        if (list.size() > MAX_HISTORY_FILES) return list.subList(0, MAX_HISTORY_FILES);
        return list;
    }

    BatchRecord revertBatch(String renameId) throws Exception {
        if (renameId == null || !renameId.matches("[a-f0-9]{32}")) throw new IllegalArgumentException("Invalid rename record ID");
        Path file = historyDirectory.resolve(renameId + ".rename");
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) throw new IOException("Rename record not found");
        BatchRecord original = BatchRecord.decode(Files.readAllBytes(file));
        Map<String, List<DocEntry>> live = ops.listChildrenByLowerName(original.folderUri);
        Set<String> occupied = new HashSet<>(live.keySet());

        RecordItem[] updated = original.items.toArray(new RecordItem[0]);
        int revertable = 0, revertedCount = 0;

        for (int i = original.items.size() - 1; i >= 0; i--) {
            RecordItem item = original.items.get(i);
            if (item.status.endsWith("_PENDING")) {
                RecordItem resolved = reconcilePending(item, live);
                if (resolved == null) {
                    updated[i] = withRevert(item, false, "Rename outcome is uncertain; inspect both filenames before making changes");
                    continue;
                }
                item = resolved;
                updated[i] = item;
                saveRecord(new BatchRecord(original.renameId, original.createdAt, original.folderUri,
                    "PARTIAL_REVERT", Arrays.asList(updated)));
            }
            if (item.reverted || !item.wasRenamed()) {
                updated[i] = item;
                continue;
            }
            revertable++;

            boolean needOrfRevert = item.actualOrfName != null && item.originalOrfName != null && !item.actualOrfName.equals(item.originalOrfName);
            boolean needJpegRevert = item.actualJpegName != null && !item.actualJpegName.equals(item.originalJpegName);

            DocEntry liveOrf = null;
            if (needOrfRevert) {
                List<DocEntry> found = live.get(item.actualOrfName.toLowerCase(Locale.ROOT));
                if (found == null || found.size() != 1 || item.newOrfUri == null || !item.newOrfUri.equals(found.get(0).uri)) {
                    updated[i] = withRevert(item, false, "Renamed ORF is missing or ambiguous in folder");
                    continue;
                }
                if (item.orfDigest == null || !item.orfDigest.equals(ops.digest(found.get(0).uri))) {
                    updated[i] = withRevert(item, false, "ORF contents cannot be verified against the rename record");
                    continue;
                }
                if (occupied.contains(item.originalOrfName.toLowerCase(Locale.ROOT))
                    && !item.originalOrfName.equalsIgnoreCase(item.actualOrfName)) {
                    updated[i] = withRevert(item, false, "Original ORF filename is now occupied");
                    continue;
                }
                liveOrf = found.get(0);
            }

            DocEntry liveJpeg = null;
            if (needJpegRevert) {
                List<DocEntry> found = live.get(item.actualJpegName.toLowerCase(Locale.ROOT));
                if (found == null || found.size() != 1 || item.newJpegUri == null || !item.newJpegUri.equals(found.get(0).uri)) {
                    updated[i] = withRevert(item, false, "Renamed JPEG is missing or ambiguous in folder");
                    continue;
                }
                if (item.jpegDigest == null || !item.jpegDigest.equals(ops.digest(found.get(0).uri))) {
                    updated[i] = withRevert(item, false, "JPEG contents cannot be verified against the rename record");
                    continue;
                }
                if (occupied.contains(item.originalJpegName.toLowerCase(Locale.ROOT))
                    && !item.originalJpegName.equalsIgnoreCase(item.actualJpegName)) {
                    updated[i] = withRevert(item, false, "Original JPEG filename is now occupied");
                    continue;
                }
                liveJpeg = found.get(0);
            }

            try {
                if (needOrfRevert) {
                    updated[i] = withStatus(item, "ORF_REVERT_PENDING");
                    saveRecord(new BatchRecord(original.renameId, original.createdAt, original.folderUri,
                        "IN_PROGRESS", Arrays.asList(updated)));
                    String restoredOrfUri = ops.renameDocument(liveOrf.uri, item.originalOrfName);
                    String actual = ops.queryDisplayName(restoredOrfUri);
                    if (!item.originalOrfName.equals(actual) || !item.orfDigest.equals(ops.digest(restoredOrfUri))) {
                        updated[i] = withRevert(updated[i], false, "ORF revert could not be verified (" + actual + ")");
                        continue;
                    }
                    occupied.remove(item.actualOrfName.toLowerCase(Locale.ROOT));
                    occupied.add(item.originalOrfName.toLowerCase(Locale.ROOT));
                    ops.scanFile(liveOrf.uri);
                    ops.scanFile(restoredOrfUri);
                    // Preserve each successfully reversed half independently, so a later
                    // JPEG failure can be retried without requiring the old ORF name.
                    item = new RecordItem(item.reviewId, item.originalJpegName, item.targetJpegName, item.actualJpegName,
                        item.originalJpegUri, item.newJpegUri, item.originalOrfName, item.targetOrfName,
                        item.originalOrfName, item.originalOrfUri, restoredOrfUri, item.status, item.reason,
                        false, "ORF reverted; JPEG still needs reverting");
                    updated[i] = item;
                    saveRecord(new BatchRecord(original.renameId, original.createdAt, original.folderUri,
                        "PARTIAL_REVERT", Arrays.asList(updated)));
                }
                if (needJpegRevert) {
                    updated[i] = withStatus(item, "JPEG_REVERT_PENDING");
                    saveRecord(new BatchRecord(original.renameId, original.createdAt, original.folderUri,
                        "IN_PROGRESS", Arrays.asList(updated)));
                    String restoredJpegUri = ops.renameDocument(liveJpeg.uri, item.originalJpegName);
                    String actual = ops.queryDisplayName(restoredJpegUri);
                    if (!item.originalJpegName.equals(actual) || !item.jpegDigest.equals(ops.digest(restoredJpegUri))) {
                        updated[i] = withRevert(updated[i], false, "JPEG revert could not be verified (" + actual + ")");
                        continue;
                    }
                    occupied.remove(item.actualJpegName.toLowerCase(Locale.ROOT));
                    occupied.add(item.originalJpegName.toLowerCase(Locale.ROOT));
                    ops.scanFile(liveJpeg.uri);
                    ops.scanFile(restoredJpegUri);
                }
                revertedCount++;
                updated[i] = withRevert(item, true, null);
            } catch (Exception failed) {
                if (!updated[i].status.endsWith("_PENDING")) updated[i] = withRevert(item, false, "Could not revert filename");
            }
        }

        List<RecordItem> nextItems = new ArrayList<>();
        Collections.addAll(nextItems, updated);
        boolean allReverted = true;
        for (RecordItem item : nextItems) {
            if ((item.wasRenamed() || item.status.endsWith("_PENDING")) && !item.reverted) { allReverted = false; break; }
        }
        String nextStatus = allReverted ? "REVERTED" : (revertedCount > 0 ? "PARTIAL_REVERT" : original.status);
        BatchRecord saved = new BatchRecord(original.renameId, original.createdAt, original.folderUri, nextStatus, nextItems);
        saveRecord(saved);
        return saved;
    }

    private void saveRecord(BatchRecord record) throws Exception {
        Path target = historyDirectory.resolve(record.renameId + ".rename");
        BatchRecord previous = Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS)
            ? BatchRecord.decode(Files.readAllBytes(target)) : null;
        for (int i = 0; i < record.items.size(); i++) {
            RecordItem item = record.items.get(i);
            if (previous != null && i < previous.items.size()) {
                RecordItem old = previous.items.get(i);
                if (java.util.Objects.equals(item.originalJpegUri, old.originalJpegUri)
                    && java.util.Objects.equals(item.originalJpegName, old.originalJpegName)) {
                    item.jpegDigest = old.jpegDigest;
                    item.orfDigest = old.orfDigest;
                }
            }
            if (item.status.equals("JPEG_RENAME_PENDING") && item.jpegDigest == null) {
                item.jpegDigest = ops.digest(item.originalJpegUri);
                if (item.originalOrfUri != null) item.orfDigest = ops.digest(item.originalOrfUri);
            }
        }
        byte[] bytes = record.encode();
        Path temp = historyDirectory.resolve(record.renameId + "." + UUID.randomUUID().toString().replace("-", "") + ".partial");
        try (FileChannel out = FileChannel.open(temp, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)) {
            ByteBuffer buffer = ByteBuffer.wrap(bytes);
            while (buffer.hasRemaining()) out.write(buffer);
            out.force(true);
        }
        try {
            Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException atomicUnsupported) {
            Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING);
        }
        ops.syncHistory(historyDirectory);
    }

    private static void writeNullable(DataOutputStream out, String value) throws IOException {
        out.writeBoolean(value != null);
        if (value != null) out.writeUTF(value);
    }

    private static String readNullable(DataInputStream in) throws IOException {
        return in.readBoolean() ? in.readUTF() : null;
    }

    private static RecordItem failedItem(RenameRequest req, String status, String reason) {
        return new RecordItem(
            req == null ? null : req.reviewId,
            req == null || req.originalJpegName == null ? "" : req.originalJpegName,
            req == null || req.targetJpegName == null ? "" : req.targetJpegName,
            null,
            req == null ? null : req.jpegUri,
            null,
            req == null ? null : req.originalOrfName,
            req == null ? null : req.targetOrfName,
            null,
            req == null ? null : req.companionUri,
            null,
            status,
            reason,
            false,
            null
        );
    }

    private static RecordItem withRevert(RecordItem item, boolean reverted, String note) {
        return new RecordItem(
            item.reviewId, item.originalJpegName, item.targetJpegName, item.actualJpegName,
            item.originalJpegUri, item.newJpegUri, item.originalOrfName, item.targetOrfName,
            item.actualOrfName, item.originalOrfUri, item.newOrfUri, item.status, item.reason,
            reverted, note
        );
    }

    private static RecordItem withStatus(RecordItem item, String status) {
        return new RecordItem(item.reviewId, item.originalJpegName, item.targetJpegName, item.actualJpegName,
            item.originalJpegUri, item.newJpegUri, item.originalOrfName, item.targetOrfName,
            item.actualOrfName, item.originalOrfUri, item.newOrfUri, status, item.reason, false, item.revertNote);
    }

    private RecordItem reconcilePending(RecordItem item, Map<String, List<DocEntry>> live) throws Exception {
        boolean jpeg = item.status.startsWith("JPEG_");
        boolean reverse = item.status.endsWith("REVERT_PENDING");
        String original = jpeg ? item.originalJpegName : item.originalOrfName;
        String renamed = reverse ? (jpeg ? item.actualJpegName : item.actualOrfName)
            : (jpeg ? item.targetJpegName : item.targetOrfName);
        String hash = jpeg ? item.jpegDigest : item.orfDigest;
        if (original == null || renamed == null || hash == null || original.equalsIgnoreCase(renamed)) return null;
        List<DocEntry> originals = live.get(original.toLowerCase(Locale.ROOT));
        List<DocEntry> renamedFiles = live.get(renamed.toLowerCase(Locale.ROOT));
        if (originals != null && !originals.isEmpty() && renamedFiles != null && !renamedFiles.isEmpty()) return null;
        List<DocEntry> found = originals != null && !originals.isEmpty() ? originals : renamedFiles;
        if (found == null || found.size() != 1 || !hash.equals(ops.digest(found.get(0).uri))) return null;
        DocEntry entry = found.get(0);
        RecordItem result = new RecordItem(item.reviewId, item.originalJpegName, item.targetJpegName,
            jpeg ? entry.name : item.actualJpegName, item.originalJpegUri, jpeg ? entry.uri : item.newJpegUri,
            item.originalOrfName, item.targetOrfName, jpeg ? item.actualOrfName : entry.name,
            item.originalOrfUri, jpeg ? item.newOrfUri : entry.uri, "RENAMED", item.reason, false,
            "Interrupted rename checked against saved content");
        result.jpegDigest = item.jpegDigest;
        result.orfDigest = item.orfDigest;
        return result;
    }
}
