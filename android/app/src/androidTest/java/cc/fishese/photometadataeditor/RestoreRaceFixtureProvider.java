package cc.fishese.photometadataeditor;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.os.Binder;
import android.os.Bundle;
import android.os.ParcelFileDescriptor;
import android.provider.DocumentsContract;
import android.provider.OpenableColumns;
import androidx.test.runner.AndroidJUnitRunner;
import java.io.File;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.StandardOpenOption;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/** Separate instrumentation APK process. Only the target app can access the synthetic fixture. */
public final class RestoreRaceFixtureProvider extends ContentProvider {
    static final int ACCESS = Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION;
    static final long MODIFIED = 42;
    private final ConcurrentHashMap<String, Block> blocks = new ConcurrentHashMap<>();
    private Uri control;
    private String targetPackage;

    private static final class Block {
        final CountDownLatch entered = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
    }

    static Uri controlUri(Context testContext) {
        return new Uri.Builder().scheme("content").authority(testContext.getPackageName() + ".restore-race").build();
    }

    private Uri photo(String id) { return control.buildUpon().appendPath(id).build(); }
    static String name(String id) { return "pme-restore-race-" + id + ".jpg"; }

    @Override public boolean onCreate() {
        Context context = getContext();
        control = controlUri(context);
        ComponentName runner = new ComponentName(context, AndroidJUnitRunner.class);
        try { targetPackage = context.getPackageManager().getInstrumentationInfo(runner, 0).targetPackage; }
        catch (PackageManager.NameNotFoundException missing) { throw new IllegalStateException("Fixture runner is unavailable", missing); }
        return true;
    }

    private void authorize() {
        if (!targetPackage.equals(getCallingPackage())) throw new SecurityException("The fixture is reserved for its target app");
    }

    private File file(String id) {
        if (id == null || !id.matches("[a-f0-9]{32}")) throw new IllegalArgumentException("Invalid fixture ID");
        return new File(getContext().getFilesDir(), name(id));
    }

    @Override public Bundle call(String method, String id, Bundle extras) {
        authorize();
        File image = file(id);
        Bundle result = new Bundle();
        try {
            switch (method) {
                case "create":
                    byte[] bytes = extras == null ? null : extras.getByteArray("jpeg");
                    if (bytes == null || bytes.length < 4 || bytes.length > 65536) throw new IllegalArgumentException("Invalid fixture image");
                    Files.write(image.toPath(), bytes, StandardOpenOption.CREATE_NEW);
                    long identity = Binder.clearCallingIdentity();
                    try {
                        getContext().grantUriPermission(targetPackage, photo(id), ACCESS | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
                    } finally { Binder.restoreCallingIdentity(identity); }
                    break;
                case "arm":
                    if (!image.isFile() || blocks.putIfAbsent(id, new Block()) != null)
                        throw new IllegalStateException("Could not arm the fixture");
                    break;
                case "awaitEntered":
                    Block blocking = blocks.get(id);
                    result.putBoolean("entered", blocking != null && blocking.entered.await(30, TimeUnit.SECONDS));
                    break;
                case "release":
                    Block released = blocks.remove(id);
                    if (released != null) released.release.countDown();
                    break;
                case "remove":
                    if (blocks.containsKey(id)) throw new IllegalStateException("Release the fixture before removing it");
                    long owner = Binder.clearCallingIdentity();
                    try { getContext().revokeUriPermission(photo(id), ACCESS); }
                    finally { Binder.restoreCallingIdentity(owner); }
                    Files.deleteIfExists(image.toPath());
                    break;
                default:
                    throw new IllegalArgumentException("Invalid fixture action");
            }
            return result;
        } catch (IOException failure) {
            throw new IllegalStateException("Fixture I/O failed", failure);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Fixture control interrupted", interrupted);
        }
    }

    @Override public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
        authorize();
        String id = uri.getLastPathSegment();
        File image = file(id);
        if (!photo(id).equals(uri) || !image.isFile()) throw new FileNotFoundException("No such fixture");
        if ("r".equals(mode)) return ParcelFileDescriptor.open(image, ParcelFileDescriptor.MODE_READ_ONLY);
        if (!"rw".equals(mode)) throw new FileNotFoundException("Unsupported fixture access");
        Block block = blocks.get(id);
        if (block != null) {
            block.entered.countDown();
            try {
                if (!block.release.await(90, TimeUnit.SECONDS)) throw new FileNotFoundException("Timed out waiting for fixture release");
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new FileNotFoundException("Fixture provider interrupted");
            }
        }
        return ParcelFileDescriptor.open(image, ParcelFileDescriptor.MODE_READ_WRITE);
    }

    @Override public Cursor query(Uri uri, String[] projection, String selection, String[] selectionArgs, String sortOrder) {
        authorize();
        String id = uri.getLastPathSegment();
        File image = file(id);
        String[] columns = projection == null
            ? new String[] { OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE, DocumentsContract.Document.COLUMN_LAST_MODIFIED }
            : projection;
        MatrixCursor rows = new MatrixCursor(columns, 1);
        if (photo(id).equals(uri) && image.isFile()) {
            MatrixCursor.RowBuilder row = rows.newRow();
            for (String column : columns) {
                if (OpenableColumns.DISPLAY_NAME.equals(column)) row.add(name(id));
                else if (OpenableColumns.SIZE.equals(column)) row.add(image.length());
                else if (DocumentsContract.Document.COLUMN_LAST_MODIFIED.equals(column)) row.add(MODIFIED);
                else row.add(null);
            }
        }
        return rows;
    }

    @Override public String getType(Uri uri) { return "image/jpeg"; }
    @Override public Uri insert(Uri uri, ContentValues values) { throw new UnsupportedOperationException(); }
    @Override public int update(Uri uri, ContentValues values, String selection, String[] selectionArgs) { throw new UnsupportedOperationException(); }
    @Override public int delete(Uri uri, String selection, String[] selectionArgs) { throw new UnsupportedOperationException(); }
}
