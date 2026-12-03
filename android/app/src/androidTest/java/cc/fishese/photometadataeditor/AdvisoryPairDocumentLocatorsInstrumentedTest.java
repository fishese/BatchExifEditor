package cc.fishese.photometadataeditor;

import android.database.MatrixCursor;
import android.net.Uri;
import android.os.Bundle;
import android.provider.DocumentsContract;
import android.provider.DocumentsContract.Document;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.junit.Test;
import org.junit.runner.RunWith;
import static org.junit.Assert.*;

@RunWith(AndroidJUnit4.class)
public class AdvisoryPairDocumentLocatorsInstrumentedTest {
    private static final String AUTHORITY = "com.android.externalstorage.documents";
    private static final String PARENT = "primary:Pictures/海 龜";
    private static final String JPEG = "相 機.JPEG", ORF = "相 機.oRf";
    private static final Uri TREE = tree(PARENT);
    private static final Uri FOLDER = document(TREE, PARENT);
    private static final Uri JPEG_URI = document(TREE, PARENT + "/" + JPEG);
    private static final Uri ORF_URI = document(TREE, PARENT + "/" + ORF);

    @Test public void queriesOnlyTheExactFolderAndNominatedDocuments() throws Exception {
        List<Uri> queried = new ArrayList<>();
        check((uri, projection) -> {
            queried.add(uri);
            MatrixCursor cursor = expectedRow(uri, projection);
            if (ORF_URI.equals(uri)) {
                Bundle extras = new Bundle();
                extras.putBoolean(DocumentsContract.EXTRA_LOADING, false);
                cursor.setExtras(extras);
            }
            return cursor;
        });
        assertEquals(Arrays.asList(FOLDER, JPEG_URI, ORF_URI), queried);
    }

    @Test public void rejectsForeignTreesNestedPathsAndEncodedAliasesBeforeQuerying() {
        AdvisoryPairDocumentLocators.DocumentQuery noQuery = (uri, projection) -> {
            fail("Invalid locators must not reach the provider");
            return null;
        };
        Uri otherTree = tree("primary:Pictures");
        for (Uri inconsistent : Arrays.asList(document(otherTree, PARENT + "/" + JPEG),
                document(TREE, PARENT + "/nested/" + JPEG), document(TREE, PARENT + "/../" + JPEG),
                document(TREE, PARENT + "/%2F" + JPEG), JPEG_URI.buildUpon().appendQueryParameter("x", "1").build(),
                Uri.parse(JPEG_URI.toString().replace("%3A", "%3a")),
                DocumentsContract.buildDocumentUri(AUTHORITY, PARENT + "/" + JPEG))) {
            assertThrows(IOException.class, () ->
                AdvisoryPairDocumentLocators.checkNominatedPair(TREE, inconsistent, JPEG, ORF_URI, ORF, noQuery));
        }
        for (Uri unsupported : Arrays.asList(tree("PRIMARY:Pictures"), tree("primary:"), tree("primary:Pictures/../Other"),
                tree("primary:Pictures//Other"), tree("primary:Pictures\\Other"), tree("primary:Pictures/Other/"),
                tree("9999-0001:Pictures"), DocumentsContract.buildTreeDocumentUri("media", PARENT),
                FOLDER, TREE.buildUpon().fragment("alternate").build(), tree("primary:" + repeated('a', 256)),
                tree("primary:" + repeated('界', 20000)))) {
            assertThrows(IOException.class, () ->
                AdvisoryPairDocumentLocators.checkNominatedPair(unsupported, JPEG_URI, JPEG, ORF_URI, ORF, noQuery));
        }
        assertThrows(IOException.class, () -> AdvisoryPairDocumentLocators.checkNominatedPair(TREE,
            JPEG_URI, JPEG, ORF_URI, "相 機 .oRf", noQuery));
    }

    @Test public void rejectsMisleadingIdsNamesTypesAndFlags() {
        rejectJpegRow(PARENT + "/other.JPEG", JPEG, "image/jpeg", 0);
        rejectJpegRow(PARENT + "/" + JPEG, "other.JPEG", "image/jpeg", 0);
        rejectJpegRow(PARENT + "/" + JPEG, JPEG, Document.MIME_TYPE_DIR, 0);
        rejectJpegRow(PARENT + "/" + JPEG, JPEG, "image/jpeg", Document.FLAG_VIRTUAL_DOCUMENT);
        rejectJpegRow(PARENT + "/" + JPEG, JPEG, "image/jpeg", Document.FLAG_PARTIAL);
        assertThrows(IOException.class, () -> check((uri, projection) -> FOLDER.equals(uri)
            ? row(projection, PARENT, "misleading folder name", Document.MIME_TYPE_DIR, 0) : expectedRow(uri, projection)));
    }

    @Test public void rejectsMissingDuplicateAndNonFinalMetadataRows() {
        assertThrows(IOException.class, () -> check((uri, projection) -> null));
        assertThrows(IOException.class, () -> check((uri, projection) -> new MatrixCursor(projection)));
        assertThrows(IOException.class, () -> check((uri, projection) -> {
            MatrixCursor cursor = new MatrixCursor(new String[]{"misleading"});
            cursor.addRow(new Object[]{PARENT});
            return cursor;
        }));
        assertThrows(IOException.class, () -> check((uri, projection) -> {
            MatrixCursor cursor = new MatrixCursor(projection);
            cursor.addRow(new Object[]{PARENT, "海 龜", Document.MIME_TYPE_DIR, "0"});
            return cursor;
        }));
        assertThrows(IOException.class, () -> check((uri, projection) -> {
            MatrixCursor cursor = expectedRow(uri, projection);
            cursor.addRow(new Object[]{PARENT, "海 龜", Document.MIME_TYPE_DIR, 0});
            return cursor;
        }));
        for (String warning : Arrays.asList(DocumentsContract.EXTRA_LOADING, DocumentsContract.EXTRA_ERROR,
                DocumentsContract.EXTRA_INFO, "nextPage")) {
            assertThrows(IOException.class, () -> check((uri, projection) -> {
                MatrixCursor cursor = expectedRow(uri, projection);
                Bundle extras = new Bundle();
                if (DocumentsContract.EXTRA_LOADING.equals(warning)) extras.putBoolean(warning, true);
                else extras.putString(warning, "incomplete");
                cursor.setExtras(extras);
                return cursor;
            }));
        }
    }

    private static void check(AdvisoryPairDocumentLocators.DocumentQuery query) throws IOException {
        AdvisoryPairDocumentLocators.checkNominatedPair(TREE, JPEG_URI, JPEG, ORF_URI, ORF, query);
    }

    private static void rejectJpegRow(String id, String name, String mime, int flags) {
        assertThrows(IOException.class, () -> check((uri, projection) -> JPEG_URI.equals(uri)
            ? row(projection, id, name, mime, flags) : expectedRow(uri, projection)));
    }

    private static MatrixCursor expectedRow(Uri uri, String[] projection) {
        if (FOLDER.equals(uri)) return row(projection, PARENT, "海 龜", Document.MIME_TYPE_DIR, 0);
        if (JPEG_URI.equals(uri)) return row(projection, PARENT + "/" + JPEG, JPEG, "image/jpeg", 0);
        assertEquals(ORF_URI, uri);
        return row(projection, PARENT + "/" + ORF, ORF, "application/octet-stream", 0);
    }

    private static MatrixCursor row(String[] columns, String id, String name, String mime, int flags) {
        MatrixCursor cursor = new MatrixCursor(columns);
        cursor.addRow(new Object[]{id, name, mime, flags});
        return cursor;
    }

    private static Uri tree(String id) { return DocumentsContract.buildTreeDocumentUri(AUTHORITY, id); }
    private static Uri document(Uri tree, String id) { return DocumentsContract.buildDocumentUriUsingTree(tree, id); }

    private static String repeated(char value, int count) {
        char[] characters = new char[count];
        Arrays.fill(characters, value);
        return new String(characters);
    }
}
