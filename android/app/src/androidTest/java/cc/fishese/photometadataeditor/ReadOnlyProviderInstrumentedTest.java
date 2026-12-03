package cc.fishese.photometadataeditor;

import android.Manifest;
import android.content.ContentProvider;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.pm.PackageManager;
import android.content.pm.ProviderInfo;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.os.Build;
import android.os.ParcelFileDescriptor;
import android.provider.MediaStore;
import android.provider.OpenableColumns;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import static org.junit.Assert.*;
import static org.junit.Assume.assumeTrue;

/** Local wrapped provider only: no registration, external photos, grants or media rows. */
@RunWith(AndroidJUnit4.class)
public class ReadOnlyProviderInstrumentedTest {
    private static final Uri URI = Uri.parse("content://media/external_primary/images/media/1");
    private static final byte[] ORIGINAL = {(byte) 0xff, (byte) 0xd8, (byte) 0xff, (byte) 0xd9, 1, 2, 3};
    private Path root, photo;
    private FixtureProvider provider;
    private Context context;

    @Before public void setup() throws Exception {
        assumeTrue(Build.VERSION.SDK_INT >= 29);
        Context actual = InstrumentationRegistry.getInstrumentation().getTargetContext();
        root = Files.createTempDirectory(actual.getCacheDir().toPath(), "pme-readonly-provider-");
        photo = Files.write(root.resolve("fixture-photo.jpg"), ORIGINAL);
        provider = new FixtureProvider(photo);
        ProviderInfo info = new ProviderInfo(); info.authority = "media"; info.exported = false;
        provider.attachInfo(actual, info);
        ContentResolver resolver = ContentResolver.wrap(provider);
        context = new ContextWrapper(actual) {
            @Override public Context getApplicationContext() { return this; }
            @Override public ContentResolver getContentResolver() { return resolver; }
            @Override public int checkPermission(String permission, int pid, int uid) {
                // Only this in-process fixture claims exact-original permission.
                // The installed app's permission state remains unchanged.
                if (Manifest.permission.ACCESS_MEDIA_LOCATION.equals(permission)) return PackageManager.PERMISSION_GRANTED;
                return super.checkPermission(permission, pid, uid);
            }
        };
    }

    @After public void cleanup() throws Exception {
        if (root != null) {
            try (DirectoryStream<Path> files = Files.newDirectoryStream(root)) {
                for (Path file : files) Files.delete(file);
            }
            Files.delete(root);
        }
    }

    @Test public void explicitWriteRefusalStillAllowsOriginalRead() throws Exception {
        DocumentPhotoSource source = new DocumentPhotoSource(context, URI);
        provider.mode = Mode.DENY_SECURITY;
        assertThrows(SecurityException.class, source::writableIdentity);
        assertThrows(SecurityException.class, source::openForUpdate);
        assertReadableOriginal(source);
        provider.mode = Mode.DENY_NOT_FOUND;
        assertThrows(FileNotFoundException.class, source::writableIdentity);
        assertThrows(FileNotFoundException.class, source::openForUpdate);
        assertReadableOriginal(source);
        assertUnchanged();
    }

    @Test public void silentlyDowngradedReadOnlyDescriptorIsRefusedDuringIdentityPreflight() throws Exception {
        provider.mode = Mode.READ_ONLY;
        DocumentPhotoSource source = new DocumentPhotoSource(context, URI);
        assertThrows(IOException.class, source::writableIdentity);
        assertEquals(List.of("rw"), provider.requests);
        assertReadableOriginal(source);
        assertUnchanged();
    }

    @Test public void silentlyDowngradedReadOnlyDescriptorCannotOpenAnUpdateSession() throws Exception {
        provider.mode = Mode.READ_ONLY;
        assertThrows(IOException.class, () -> new DocumentPhotoSource(context, URI).openForUpdate());
        assertEquals(List.of("rw"), provider.requests);
        assertUnchanged();
    }

    @Test public void writeOnlyDescriptorCannotPassRequiredIndependentReadback() throws Exception {
        provider.mode = Mode.WRITE_ONLY;
        DocumentPhotoSource source = new DocumentPhotoSource(context, URI);
        assertThrows(IOException.class, source::writableIdentity);
        assertThrows(IOException.class, source::openForUpdate);
        assertUnchanged();
    }

    @Test public void nonRegularReadWriteDescriptorIsRefused() throws Exception {
        provider.mode = Mode.SOCKET;
        DocumentPhotoSource source = new DocumentPhotoSource(context, URI);
        assertThrows(IOException.class, source::writableIdentity);
        assertThrows(IOException.class, source::openForUpdate);
        assertEquals(2, provider.socketReturns);
        assertUnchanged();
    }

    @Test public void actualReadWriteDescriptorRemainsSupportedWithoutChangingBytes() throws Exception {
        provider.mode = Mode.READ_WRITE;
        DocumentPhotoSource source = new DocumentPhotoSource(context, URI);
        DocumentPhotoSource.FileIdentity identity = source.writableIdentity();
        assertTrue(identity.inode != 0);
        DocumentPhotoSource bound = new DocumentPhotoSource(context, URI, identity);
        try (MutablePhotoSource.UpdateSession update = bound.openForUpdate(); InputStream read = update.openRead()) {
            assertEquals(ORIGINAL.length, update.size());
            assertArrayEquals(ORIGINAL, read.readAllBytes());
            update.sync();
        }
        assertReadableOriginal(bound);
        assertUnchanged();
    }

    @Test public void acceptedIdentityDoesNotAuthorizeAReadOnlyReopen() throws Exception {
        provider.mode = Mode.READ_WRITE;
        DocumentPhotoSource source = new DocumentPhotoSource(context, URI);
        DocumentPhotoSource.FileIdentity identity = source.writableIdentity();
        provider.mode = Mode.READ_ONLY;
        DocumentPhotoSource bound = new DocumentPhotoSource(context, URI, identity);
        assertThrows(IOException.class, bound::openForUpdate);
        assertUnchanged();
    }

    @Test public void batchResolverRefusesReadOnlyProviderBeforeReturningAWriteSource() throws Exception {
        provider.mode = Mode.READ_ONLY;
        BackupPlanStore.Plan plan = plan();
        assertThrows(IOException.class, () -> new AndroidBatchSourceResolver(context).resolve(plan));
        assertEquals(List.of("rw"), provider.requests);
        assertUnchanged();
    }

    @Test public void batchResolverStillAcceptsSupportedReadWriteFileIdentity() throws Exception {
        provider.mode = Mode.READ_WRITE;
        ConfirmedBatchExecutor.Resolved resolved = new AndroidBatchSourceResolver(context).resolve(plan());
        assertNotNull(resolved);
        assertEquals(List.of("rw"), provider.requests);
        assertUnchanged();
    }

    private BackupPlanStore.Plan plan() throws Exception {
        String sha;
        try (InputStream input = Files.newInputStream(photo)) { sha = OriginalStreamDigest.read(input, ORIGINAL.length); }
        return new BackupPlanStore.Plan("0123456789abcdef0123456789abcdef", URI.toString(), "fixture-photo.jpg",
            ORIGINAL.length, Files.getLastModifiedTime(photo).toMillis() / 1000 * 1000, sha);
    }

    private void assertReadableOriginal(DocumentPhotoSource source) throws Exception {
        try (OriginalBackupPreparer.Opened original = source.openOriginal()) {
            assertEquals(ORIGINAL.length, original.size());
            assertArrayEquals(ORIGINAL, original.stream().readAllBytes());
        }
    }

    private void assertUnchanged() throws Exception {
        assertArrayEquals(ORIGINAL, Files.readAllBytes(photo));
        assertEquals(0, provider.mutations);
        assertTrue(provider.requests.stream().allMatch(mode -> mode.equals("r") || mode.equals("rw")));
    }

    private enum Mode { DENY_SECURITY, DENY_NOT_FOUND, READ_ONLY, WRITE_ONLY, SOCKET, READ_WRITE }

    private static final class FixtureProvider extends ContentProvider {
        final Path file;
        final List<String> requests = new ArrayList<>();
        Mode mode = Mode.READ_ONLY;
        int mutations, socketReturns;
        FixtureProvider(Path file) { this.file = file; }
        @Override public boolean onCreate() { return true; }
        @Override public String getType(Uri uri) { return "image/jpeg"; }
        @Override public Cursor query(Uri uri, String[] projection, String selection, String[] args, String order) {
            String[] columns = projection == null ? new String[]{OpenableColumns.DISPLAY_NAME} : projection;
            MatrixCursor result = new MatrixCursor(columns);
            Object[] row = new Object[columns.length];
            for (int index = 0; index < columns.length; index++) {
                if (OpenableColumns.DISPLAY_NAME.equals(columns[index])) row[index] = "fixture-photo.jpg";
                else if (MediaStore.MediaColumns.SIZE.equals(columns[index])) row[index] = ORIGINAL.length;
                else if (MediaStore.MediaColumns.DATE_MODIFIED.equals(columns[index])) row[index] = file.toFile().lastModified() / 1000;
                else if (MediaStore.MediaColumns.VOLUME_NAME.equals(columns[index])) row[index] = MediaStore.VOLUME_EXTERNAL_PRIMARY;
            }
            result.addRow(row);
            return result;
        }
        @Override public ParcelFileDescriptor openFile(Uri uri, String requested) throws FileNotFoundException {
            requests.add(requested);
            if (requested.equals("r")) return ParcelFileDescriptor.open(file.toFile(), ParcelFileDescriptor.MODE_READ_ONLY);
            if (!requested.equals("rw")) throw new FileNotFoundException("Unexpected mutation mode");
            switch (mode) {
                case DENY_SECURITY: throw new SecurityException("Synthetic provider denies writes");
                case DENY_NOT_FOUND: throw new FileNotFoundException("Synthetic read-only document");
                case READ_ONLY: return ParcelFileDescriptor.open(file.toFile(), ParcelFileDescriptor.MODE_READ_ONLY);
                case WRITE_ONLY: return ParcelFileDescriptor.open(file.toFile(), ParcelFileDescriptor.MODE_WRITE_ONLY);
                case READ_WRITE: return ParcelFileDescriptor.open(file.toFile(), ParcelFileDescriptor.MODE_READ_WRITE);
                default:
                    try {
                        ParcelFileDescriptor[] pair = ParcelFileDescriptor.createSocketPair();
                        pair[1].close();
                        socketReturns++;
                        return pair[0];
                    } catch (IOException failed) {
                        FileNotFoundException error = new FileNotFoundException("Synthetic socket unavailable");
                        error.initCause(failed); throw error;
                    }
            }
        }
        @Override public Uri insert(Uri uri, ContentValues values) { mutations++; throw new UnsupportedOperationException(); }
        @Override public int delete(Uri uri, String selection, String[] args) { mutations++; throw new UnsupportedOperationException(); }
        @Override public int update(Uri uri, ContentValues values, String selection, String[] args) { mutations++; throw new UnsupportedOperationException(); }
    }
}
