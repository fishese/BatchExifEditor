package cc.fishese.pme.spike;

import android.content.ContentResolver;
import android.database.Cursor;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.provider.DocumentsContract;
import java.io.ByteArrayOutputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.UUID;

/** Explicit test folder and synthetic files only; this is not an editing backend. */
final class StorageProbe {
  private static String name(ContentResolver resolver, Uri uri) throws Exception {
    try (Cursor c = resolver.query(uri, new String[]{DocumentsContract.Document.COLUMN_DISPLAY_NAME}, null, null, null)) {
      if (c == null || !c.moveToFirst()) throw new Exception("Cannot identify test file");
      return c.getString(0);
    }
  }
  private static void write(ContentResolver resolver, Uri uri, byte[] bytes) throws Exception {
    try (ParcelFileDescriptor fd = resolver.openFileDescriptor(uri, "rwt")) {
      if (fd == null) throw new Exception("Test file cannot be opened for writing");
      FileOutputStream out = new FileOutputStream(fd.getFileDescriptor());
      out.write(bytes); out.flush(); fd.getFileDescriptor().sync();
    }
  }
  private static byte[] read(ContentResolver resolver, Uri uri) throws Exception {
    try (InputStream in = resolver.openInputStream(uri); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
      if (in == null) throw new Exception("Test file cannot be reopened");
      byte[] buf = new byte[512]; int n, total = 0;
      while ((n = in.read(buf)) != -1) { total += n; if (total > 4096) throw new Exception("Unexpected test file length"); out.write(buf, 0, n); }
      return out.toByteArray();
    }
  }
  static String run(ContentResolver resolver, Uri tree) throws Exception {
    if (tree == null || !"com.android.externalstorage.documents".equals(tree.getAuthority()) || !"primary:testexif".equals(DocumentsContract.getTreeDocumentId(tree))) throw new Exception("Only the authorized internal testexif folder is permitted");
    Uri parent = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree));
    String prefix = "pme-storage-probe-" + UUID.randomUUID(), initial = prefix + ".tmp", renamed = prefix + "-renamed.tmp";
    Uri document = null; boolean removed = false;
    try {
      document = DocumentsContract.createDocument(resolver, parent, "application/octet-stream", initial);
      if (document == null || !initial.equals(name(resolver, document))) throw new Exception("Unexpected created file name");
      byte[] first = "synthetic source for storage probe".getBytes(StandardCharsets.UTF_8), second = "updated".getBytes(StandardCharsets.UTF_8);
      write(resolver, document, first);
      if (!Arrays.equals(first, read(resolver, document))) throw new Exception("Initial readback differs");
      write(resolver, document, second);
      if (!Arrays.equals(second, read(resolver, document))) throw new Exception("Replacement readback differs");
      Uri changed = DocumentsContract.renameDocument(resolver, document, renamed);
      if (changed == null) throw new Exception("Provider did not return renamed file");
      document = changed;
      if (!renamed.equals(name(resolver, document)) || !Arrays.equals(second, read(resolver, document))) throw new Exception("Renamed readback differs");
      removed = DocumentsContract.deleteDocument(resolver, document);
      if (!removed) throw new Exception("Cannot remove synthetic test file");
      return "storageProbe=create,reopen,replace,rename,remove";
    } finally {
      if (!removed && document != null) {
        try { if (name(resolver, document).startsWith(prefix)) DocumentsContract.deleteDocument(resolver, document); } catch (Exception ignored) {}
      }
    }
  }
}
