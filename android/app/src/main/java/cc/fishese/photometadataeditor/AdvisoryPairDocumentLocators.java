package cc.fishese.photometadataeditor;

import android.content.ContentResolver;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.DocumentsContract;
import android.provider.DocumentsContract.Document;
import java.io.IOException;
import java.nio.charset.StandardCharsets;

/** Read-only metadata checks for a nominated pair in an explicitly confirmed primary tree. */
final class AdvisoryPairDocumentLocators {
    private static final String AUTHORITY = "com.android.externalstorage.documents";
    private static final String PRIMARY_PREFIX = "primary:";
    private static final int MAX_ENCODED_URI_CHARS = 16384;
    private static final int MAX_DOCUMENT_ID_BYTES = 4096;
    private static final int MAX_COMPONENT_BYTES = 255;
    private static final int UNSUPPORTED_FLAGS = Document.FLAG_VIRTUAL_DOCUMENT | Document.FLAG_PARTIAL;
    private static final String[] PROJECTION = { Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME,
        Document.COLUMN_MIME_TYPE, Document.COLUMN_FLAGS };

    private AdvisoryPairDocumentLocators() {}

    // SAF can hide direct children even when the provider reports no cursor error.
    // These exact document queries establish neither directory completeness nor byte identity.
    static void checkNominatedPair(ContentResolver resolver, Uri confirmedTree, Uri jpeg, String jpegName,
                                  Uri orf, String orfName) throws IOException {
        if (resolver == null || Build.VERSION.SDK_INT < 29) throw new IOException("Primary tree queries unavailable");
        checkNominatedPair(confirmedTree, jpeg, jpegName, orf, orfName,
            (uri, projection) -> resolver.query(uri, projection, null, null, null));
    }

    interface DocumentQuery { Cursor query(Uri uri, String[] projection); }

    static void checkNominatedPair(Uri confirmedTree, Uri jpeg, String jpegName, Uri orf, String orfName,
                                   DocumentQuery query) throws IOException {
        String parentId = exactPrimaryTreeId(confirmedTree);
        if (!PairRenamePreflight.exactOriginalPairNames(jpegName, orfName))
            throw new IOException("Nominated files do not have an exact JPEG/ORF stem");
        String jpegId = requireDirectChild(confirmedTree, parentId, jpeg, jpegName);
        String orfId = requireDirectChild(confirmedTree, parentId, orf, orfName);
        checkDocument(query, DocumentsContract.buildDocumentUriUsingTree(confirmedTree, parentId), parentId,
            parentId.substring(Math.max(PRIMARY_PREFIX.length(), parentId.lastIndexOf('/') + 1)), true);
        checkDocument(query, jpeg, jpegId, jpegName, false);
        checkDocument(query, orf, orfId, orfName, false);
    }

    private static String exactPrimaryTreeId(Uri tree) throws IOException {
        if (!boundedUri(tree) || !"content".equals(tree.getScheme()) || !AUTHORITY.equals(tree.getAuthority()))
            throw new IOException("Expected a confirmed primary storage tree");
        String id;
        try { id = DocumentsContract.getTreeDocumentId(tree); }
        catch (IllegalArgumentException badUri) { throw new IOException("Expected a confirmed primary storage tree", badUri); }
        if (id == null || !id.startsWith(PRIMARY_PREFIX) || !fitsUtf8(id, MAX_DOCUMENT_ID_BYTES)
                || !tree.equals(DocumentsContract.buildTreeDocumentUri(AUTHORITY, id)))
            throw new IOException("Expected an exact primary tree locator");
        for (String component : id.substring(PRIMARY_PREFIX.length()).split("/", -1)) {
            if (!validComponent(component)) throw new IOException("Invalid primary tree path component");
        }
        return id;
    }

    private static String requireDirectChild(Uri tree, String parentId, Uri child, String name) throws IOException {
        String id = parentId + "/" + name;
        if (!validComponent(name) || !fitsUtf8(id, MAX_DOCUMENT_ID_BYTES) || !boundedUri(child)
                || !child.equals(DocumentsContract.buildDocumentUriUsingTree(tree, id)))
            throw new IOException("Nominated document is outside the exact reviewed tree or name");
        return id;
    }

    private static boolean boundedUri(Uri uri) {
        return uri != null && uri.toString().length() <= MAX_ENCODED_URI_CHARS;
    }

    private static boolean validComponent(String name) {
        return !name.isEmpty() && !name.equals(".") && !name.equals("..") && !name.contains("/")
            && !name.contains("\\") && !name.contains(":") && name.codePoints().noneMatch(Character::isISOControl)
            && fitsUtf8(name, MAX_COMPONENT_BYTES);
    }

    private static boolean fitsUtf8(String value, int maxBytes) {
        return value.length() <= maxBytes && StandardCharsets.UTF_8.newEncoder().canEncode(value)
            && value.getBytes(StandardCharsets.UTF_8).length <= maxBytes;
    }

    private static void checkDocument(DocumentQuery query, Uri uri, String id, String name, boolean directory) throws IOException {
        try (Cursor row = query.query(uri, PROJECTION.clone())) {
            if (row == null || !plainMetadata(row.getExtras()) || !row.moveToFirst())
                throw new IOException("Reviewed document metadata is unavailable");
            int idColumn = row.getColumnIndexOrThrow(Document.COLUMN_DOCUMENT_ID);
            int nameColumn = row.getColumnIndexOrThrow(Document.COLUMN_DISPLAY_NAME);
            int mimeColumn = row.getColumnIndexOrThrow(Document.COLUMN_MIME_TYPE);
            int flagsColumn = row.getColumnIndexOrThrow(Document.COLUMN_FLAGS);
            if (row.getType(idColumn) != Cursor.FIELD_TYPE_STRING || row.getType(nameColumn) != Cursor.FIELD_TYPE_STRING
                    || row.getType(mimeColumn) != Cursor.FIELD_TYPE_STRING || row.getType(flagsColumn) != Cursor.FIELD_TYPE_INTEGER)
                throw new IOException("Reviewed document metadata has invalid field types");
            String mime = row.getString(mimeColumn);
            long flags = row.getLong(flagsColumn);
            if (!id.equals(row.getString(idColumn)) || !name.equals(row.getString(nameColumn))
                    || mime == null || mime.length() > MAX_COMPONENT_BYTES || !mime.contains("/")
                    || directory != Document.MIME_TYPE_DIR.equals(mime)
                    || flags < 0 || flags > Integer.MAX_VALUE || (flags & UNSUPPORTED_FLAGS) != 0
                    || row.moveToNext() || !plainMetadata(row.getExtras()))
                throw new IOException("Reviewed document metadata did not identify one exact document");
        } catch (RuntimeException unavailable) {
            throw new IOException("Reviewed document metadata could not be read", unavailable);
        }
    }

    private static boolean plainMetadata(Bundle extras) {
        return extras != null && (extras.isEmpty() || (extras.size() == 1
            && !extras.getBoolean(DocumentsContract.EXTRA_LOADING, true)));
    }
}
