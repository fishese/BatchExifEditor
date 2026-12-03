package cc.fishese.photometadataeditor;

import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.graphics.Bitmap;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.os.ParcelFileDescriptor;
import android.provider.DocumentsContract;
import android.provider.MediaStore;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructStat;
import android.system.StructTimespec;
import android.util.Log;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import static org.junit.Assert.*;
import static org.junit.Assume.assumeTrue;

@RunWith(AndroidJUnit4.class)
public class JpegModificationTimeInstrumentedTest {
    private static final CaptureTimePlan TIME = CaptureTimePlan.create(
        "2024:11:03 01:30:14", "456", 0, "America/New_York", true, -300);
    private static final long OLD_TIME = 1_600_000_000_000L;

    @Before public void requirePrototype() {
        assumeTrue(BuildConfig.MTIME_PROTOTYPE && Build.VERSION.SDK_INT >= 29);
    }

    @Test public void updatesAndReadsBackExactTimeWithoutChangingBytesOrCompanion() throws Exception {
        try (Fixture fixture = new Fixture();
                ParcelFileDescriptor fd = ParcelFileDescriptor.open(fixture.jpeg.toFile(), ParcelFileDescriptor.MODE_READ_WRITE)) {
            byte[] companion = {1, 2, 3};
            Files.write(fixture.companion, companion);
            Files.setLastModifiedTime(fixture.companion, FileTime.fromMillis(OLD_TIME));
            DocumentPhotoSource.FileIdentity identity = identity(fd);

            // 01:30 at the selected UTC-05:00 overlap offset is 06:30 UTC.
            assertEquals(1_730_615_414_456L, TIME.epochMillis);
            Os.lseek(fd.getFileDescriptor(), 1, OsConstants.SEEK_SET);
            assertEquals(JpegModificationTime.Result.UPDATED, fixture.apply(fd, identity, TIME));
            assertEquals(1L, Os.lseek(fd.getFileDescriptor(), 0, OsConstants.SEEK_CUR));
            assertEquals(JpegModificationTime.Result.UNCHANGED, fixture.apply(fd, identity, TIME));

            try (ParcelFileDescriptor independent = ParcelFileDescriptor.open(fixture.jpeg.toFile(), ParcelFileDescriptor.MODE_READ_ONLY)) {
                assertTrue(identity.matches(identity(independent)));
                assertTimestamp(independent, TIME.epochMillis);
            }
            assertArrayEquals(fixture.bytes, Files.readAllBytes(fixture.jpeg));
            assertArrayEquals(companion, Files.readAllBytes(fixture.companion));
            assertEquals(OLD_TIME, Files.getLastModifiedTime(fixture.companion).toMillis());
        }
    }

    @Test public void heldDescriptorCannotChangeAReplacementAtTheOriginalName() throws Exception {
        try (Fixture fixture = new Fixture();
                ParcelFileDescriptor fd = ParcelFileDescriptor.open(fixture.jpeg.toFile(), ParcelFileDescriptor.MODE_READ_WRITE)) {
            DocumentPhotoSource.FileIdentity identity = identity(fd);
            Files.move(fixture.jpeg, fixture.moved);
            Files.write(fixture.jpeg, fixture.bytes);
            Files.setLastModifiedTime(fixture.jpeg, FileTime.fromMillis(OLD_TIME));

            assertEquals(JpegModificationTime.Result.UPDATED, fixture.apply(fd, identity, TIME));
            assertEquals(TIME.epochMillis, Files.getLastModifiedTime(fixture.moved).toMillis());
            assertEquals(OLD_TIME, Files.getLastModifiedTime(fixture.jpeg).toMillis());
            assertArrayEquals(fixture.bytes, Files.readAllBytes(fixture.jpeg));
        }
    }

    @Test public void rejectsReadOnlyOrChangedDescriptorAndUnverifiedBytes() throws Exception {
        try (Fixture fixture = new Fixture();
                ParcelFileDescriptor readOnly = ParcelFileDescriptor.open(fixture.jpeg.toFile(), ParcelFileDescriptor.MODE_READ_ONLY);
                ParcelFileDescriptor writable = ParcelFileDescriptor.open(fixture.jpeg.toFile(), ParcelFileDescriptor.MODE_READ_WRITE)) {
            DocumentPhotoSource.FileIdentity identity = identity(writable);
            assertThrows(IOException.class, () -> fixture.apply(readOnly, identity, TIME));
            assertThrows(IOException.class, () -> fixture.apply(writable,
                new DocumentPhotoSource.FileIdentity(identity.device, identity.inode + 1), TIME));
            assertThrows(IOException.class, () -> JpegModificationTime.apply(
                writable, identity, fixture.bytes.length, "0".repeat(64), TIME));
            assertTimestamp(writable, OLD_TIME);
        }
    }

    @Test public void rejectsUnlinkedAndNonFileDescriptors() throws Exception {
        try (Fixture fixture = new Fixture();
                ParcelFileDescriptor fd = ParcelFileDescriptor.open(fixture.jpeg.toFile(), ParcelFileDescriptor.MODE_READ_WRITE)) {
            DocumentPhotoSource.FileIdentity identity = identity(fd);
            Files.delete(fixture.jpeg);
            assertThrows(IOException.class, () -> fixture.apply(fd, identity, TIME));
            assertTimestamp(fd, OLD_TIME);

            ParcelFileDescriptor[] pipe = ParcelFileDescriptor.createPipe();
            try (ParcelFileDescriptor reader = pipe[0]; ParcelFileDescriptor writer = pipe[1]) {
                assertThrows(IOException.class, () -> fixture.apply(reader, identity(reader), TIME));
            }
        }
    }

    @Test public void rejectsDatesOutsideTheSupportedRangeBeforeMutation() throws Exception {
        try (Fixture fixture = new Fixture();
                ParcelFileDescriptor fd = ParcelFileDescriptor.open(fixture.jpeg.toFile(), ParcelFileDescriptor.MODE_READ_WRITE)) {
            DocumentPhotoSource.FileIdentity identity = identity(fd);
            for (String date : new String[]{"1969:12:31 23:59:59", "2038:01:19 03:14:08"}) {
                CaptureTimePlan outside = CaptureTimePlan.create(date, null, 0, "UTC", true, null);
                assertThrows(IllegalArgumentException.class, () -> fixture.apply(fd, identity, outside));
            }
            assertTimestamp(fd, OLD_TIME);
        }
    }

    @Test public void checksAnAppOwnedPrimaryMediaStoreJpegOnTheEmulator() throws Exception {
        requireEmulatorFixture("pmeMtimeSharedFixture");
        ContentResolver resolver = context().getContentResolver();
        byte[] bytes = jpegBytes();
        String name = "pme-mtime-" + java.util.UUID.randomUUID() + ".jpg";
        ContentValues item = new ContentValues();
        item.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
        item.put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/testexif/");
        item.put(MediaStore.MediaColumns.MIME_TYPE, "image/jpeg");
        item.put(MediaStore.MediaColumns.IS_PENDING, 1);
        Uri media = resolver.insert(MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), item);
        assertNotNull(media);
        try {
            writeSyntheticJpeg(resolver, media, bytes);
            ContentValues published = new ContentValues();
            published.put(MediaStore.MediaColumns.IS_PENDING, 0);
            assertEquals(1, resolver.update(media, published, null, null));
            String sha256 = digest(bytes);
            DocumentPhotoSource.FileIdentity identity;
            StructTimespec observed;
            try (ParcelFileDescriptor fd = resolver.openFileDescriptor(media, "rw")) {
                assertNotNull(fd);
                identity = identity(fd);
                logDescriptor(fd, "MediaStore rw");
                observed = tryTimestamp(fd, identity, bytes.length, sha256, TIME, "MediaStore");
            }
            try (ParcelFileDescriptor fd = resolver.openFileDescriptor(media, "r")) {
                assertReadback(fd, identity, bytes.length, sha256, observed);
            }

            // This exact app-owned synthetic path is opened to another held descriptor.
            java.io.File path = new java.io.File(
                Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES), "testexif/" + name);
            try (android.database.Cursor row = resolver.query(media,
                    new String[]{MediaStore.MediaColumns.DATA}, null, null, null)) {
                assertNotNull(row);
                assertTrue(row.moveToFirst());
                assertEquals(path.getCanonicalFile(), new java.io.File(row.getString(0)).getCanonicalFile());
                assertFalse(row.moveToNext());
            }
            DocumentPhotoSource.FileIdentity directIdentity;
            try (ParcelFileDescriptor direct = ParcelFileDescriptor.open(path, ParcelFileDescriptor.MODE_READ_WRITE)) {
                directIdentity = identity(direct);
                logDescriptor(direct, "app-owned direct rw");
                if (!identity.matches(directIdentity)) {
                    Log.i("PMEMtimeTest", "Direct descriptor and MediaStore expose different mount identities");
                }
                assertReadback(direct, directIdentity, bytes.length, sha256, observed);
                CaptureTimePlan later = CaptureTimePlan.create(
                    "2024:11:03 01:30:15", "456", 0, "America/New_York", true, -300);
                observed = tryTimestamp(direct, directIdentity, bytes.length, sha256, later, "app-owned direct descriptor");
            }
            try (ParcelFileDescriptor direct = ParcelFileDescriptor.open(path, ParcelFileDescriptor.MODE_READ_ONLY);
                    ParcelFileDescriptor provider = resolver.openFileDescriptor(media, "r")) {
                assertReadback(direct, directIdentity, bytes.length, sha256, observed);
                logDescriptor(direct, "app-owned direct reopen");
                assertAliasReadback(provider, identity, bytes.length, sha256, observed, "MediaStore read alias");
            }
            try (ParcelFileDescriptor provider = resolver.openFileDescriptor(media, "rw")) {
                assertAliasReadback(provider, identity, bytes.length, sha256, observed, "MediaStore rw reopen");
            }
        } finally {
            assertEquals(1, resolver.delete(media, null, null));
        }
    }

    @Test public void checksAnExternalStorageDocumentWithARealPersistedTreeGrant() throws Exception {
        requireEmulatorFixture("pmeMtimeTreeFixture");
        ContentResolver resolver = context().getContentResolver();
        Uri tree = PhoneTestFolderInstrumentedTest.tree(context());
        assertNotNull("Select the emulator's testexif folder through the system picker first", tree);
        Uri parent = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree));
        String name = "pme-mtime-tree-" + java.util.UUID.randomUUID() + ".jpg";
        Uri document = DocumentsContract.createDocument(resolver, parent, "image/jpeg", name);
        assertNotNull(document);
        try {
            assertEquals("primary:testexif/" + name, DocumentsContract.getDocumentId(document));
            byte[] bytes = jpegBytes();
            writeSyntheticJpeg(resolver, document, bytes);
            String sha256 = digest(bytes);
            DocumentPhotoSource.FileIdentity identity;
            StructTimespec observed;
            try (ParcelFileDescriptor fd = resolver.openFileDescriptor(document, "rw")) {
                assertNotNull(fd);
                identity = identity(fd);
                logDescriptor(fd, "DocumentsProvider rw");
                observed = tryTimestamp(fd, identity, bytes.length, sha256, TIME, "persisted DocumentsProvider tree");
            }
            try (ParcelFileDescriptor independent = resolver.openFileDescriptor(document, "rw")) {
                assertReadback(independent, identity, bytes.length, sha256, observed);
                logDescriptor(independent, "DocumentsProvider rw reopen");
            }
            try (ParcelFileDescriptor independent = resolver.openFileDescriptor(document, "r")) {
                assertAliasReadback(independent, identity, bytes.length, sha256, observed, "DocumentsProvider read alias");
            }
            if ("true".equals(InstrumentationRegistry.getArguments().getString("pmeMtimeAllFilesFixture"))) {
                java.io.File path = new java.io.File(Environment.getExternalStorageDirectory(), "testexif/" + name);
                DocumentPhotoSource.FileIdentity directIdentity;
                try (ParcelFileDescriptor direct = ParcelFileDescriptor.open(path, ParcelFileDescriptor.MODE_READ_WRITE)) {
                    directIdentity = identity(direct);
                    assertReadback(direct, directIdentity, bytes.length, sha256, observed);
                    CaptureTimePlan later = CaptureTimePlan.create(
                        "2024:11:03 01:30:15", "456", 0, "America/New_York", true, -300);
                    observed = tryTimestamp(direct, directIdentity, bytes.length, sha256, later, "all-files exact tree path descriptor");
                }
                try (ParcelFileDescriptor direct = ParcelFileDescriptor.open(path, ParcelFileDescriptor.MODE_READ_ONLY);
                        ParcelFileDescriptor independent = resolver.openFileDescriptor(document, "rw")) {
                    assertReadback(direct, directIdentity, bytes.length, sha256, observed);
                    assertAliasReadback(independent, identity, bytes.length, sha256, observed, "DocumentsProvider write alias");
                }
            }
            try (android.database.Cursor row = resolver.query(document,
                    new String[]{DocumentsContract.Document.COLUMN_LAST_MODIFIED}, null, null, null)) {
                assertNotNull(row);
                assertTrue(row.moveToFirst());
                assertEquals(observed.tv_sec * 1000 + observed.tv_nsec / 1_000_000, row.getLong(0));
                assertFalse(row.moveToNext());
            }
        } finally {
            assertTrue(DocumentsContract.deleteDocument(resolver, document));
        }
    }


    @Test public void comparesAccessToAnEmulatorShellOwnedJpeg() throws Exception {
        requireEmulatorFixture("pmeMtimeShellFixture");
        ContentResolver resolver = context().getContentResolver();
        Uri tree = PhoneTestFolderInstrumentedTest.tree(context());
        assertNotNull(tree);
        String folder = "testexif/pme-mtime-shell-" + java.util.UUID.randomUUID();
        String name = folder + "/fixture.jpg";
        byte[] bytes = jpegBytes();
        String sha = digest(bytes);
        assumeTrue(Build.VERSION.SDK_INT >= 31);
        String directory = "/sdcard/" + folder;
        String shellPath = "/sdcard/" + name;
        runFixtureShell("mkdir " + directory);
        try {
            writeShellFixture(shellPath, bytes, sha);
            Uri document = DocumentsContract.buildDocumentUriUsingTree(tree, "primary:" + name);
            StructTimespec observed;
            DocumentPhotoSource.FileIdentity identity;
            try (ParcelFileDescriptor provider = resolver.openFileDescriptor(document, "rw")) {
                assertNotNull(provider);
                identity = identity(provider);
                logDescriptor(provider, "shell-owned JPEG DocumentsProvider rw");
                observed = tryTimestamp(provider, identity, bytes.length, sha, TIME, "shell-owned JPEG DocumentsProvider");
            }
            java.io.File path = new java.io.File(Environment.getExternalStorageDirectory(), name);
            DocumentPhotoSource.FileIdentity directIdentity = null;
            try (ParcelFileDescriptor direct = ParcelFileDescriptor.open(path, ParcelFileDescriptor.MODE_READ_WRITE)) {
                directIdentity = identity(direct);
                logDescriptor(direct, "shell-owned JPEG exact direct rw");
                assertReadback(direct, directIdentity, bytes.length, sha, observed);
                CaptureTimePlan later = CaptureTimePlan.create(
                    "2024:11:03 01:30:15", "456", 0, "America/New_York", true, -300);
                observed = tryTimestamp(direct, directIdentity, bytes.length, sha, later, "shell-owned JPEG direct descriptor");
            } catch (java.io.FileNotFoundException | SecurityException inaccessible) {
                assertNull("Direct descriptor failed after it opened", directIdentity);
                Log.i("PMEMtimeTest", "shell-owned JPEG direct open refused: " + inaccessible.getMessage());
            }
            try (ParcelFileDescriptor provider = resolver.openFileDescriptor(document, "rw")) {
                assertReadback(provider, identity, bytes.length, sha, observed);
            }
            if (directIdentity != null) {
                try (ParcelFileDescriptor direct = ParcelFileDescriptor.open(path, ParcelFileDescriptor.MODE_READ_ONLY)) {
                    assertReadback(direct, directIdentity, bytes.length, sha, observed);
                }
            }
            assertTrue(runFixtureShell("sha256sum " + shellPath).startsWith(sha + " "));
            assertEquals(observed.tv_sec, Long.parseLong(runFixtureShell("stat -c %Y " + shellPath)));
        } finally {
            runFixtureShell("rm " + shellPath);
            runFixtureShell("rmdir " + directory);
            assertNull(runFixtureShell("stat -c %Y " + directory));
        }
    }

    @Test public void comparesShellOwnedJpegAfterNarrowMediaStoreWriteApproval() throws Exception {
        requireEmulatorFixture("pmeMtimeWriteRequest");
        assumeTrue(Build.VERSION.SDK_INT >= 31);
        byte[] bytes = jpegBytes();
        String sha = digest(bytes);
        String folder = Environment.DIRECTORY_PICTURES + "/pme-mtime-write-" + java.util.UUID.randomUUID();
        String directory = "/sdcard/" + folder;
        String shellPath = directory + "/fixture.jpg";
        java.io.File path = new java.io.File(Environment.getExternalStorageDirectory(), folder + "/fixture.jpg");
        Context context = context();
        ContentResolver resolver = context.getContentResolver();
        runFixtureShell("mkdir " + directory);
        try {
            writeShellFixture(shellPath, bytes, sha);
            assertTrue(runFixtureShell("sha256sum " + shellPath).startsWith(sha + " "));
            long shellInode = Long.parseLong(runFixtureShell("stat -c %i " + shellPath));
            String shellOriginalTime = runFixtureShell("stat -c %y " + shellPath);
            java.util.concurrent.CountDownLatch scanFinished = new java.util.concurrent.CountDownLatch(1);
            java.util.concurrent.atomic.AtomicReference<Uri> scanned = new java.util.concurrent.atomic.AtomicReference<>();
            android.media.MediaScannerConnection.scanFile(context, new String[]{path.getAbsolutePath()},
                new String[]{"image/jpeg"}, (name, uri) -> {
                    scanned.set(uri);
                    scanFinished.countDown();
                });
            assertTrue("Synthetic fixture scan did not finish", scanFinished.await(15, java.util.concurrent.TimeUnit.SECONDS));
            Uri media = scanned.get();
            assertNotNull("Synthetic fixture has no MediaStore row", media);
            assertEquals("media", media.getAuthority());
            assertEquals(MediaStore.VOLUME_EXTERNAL_PRIMARY, MediaStore.getVolumeName(media));
            assertTrue(android.content.ContentUris.parseId(media) > 0);
            int write = android.content.Intent.FLAG_GRANT_WRITE_URI_PERMISSION;
            assertEquals(android.content.pm.PackageManager.PERMISSION_DENIED,
                context.checkUriPermission(media, android.os.Process.myPid(), android.os.Process.myUid(), write));
            try (ParcelFileDescriptor before = resolver.openFileDescriptor(media, "rw")) {
                fail("Shell-owned JPEG was provider-writable before requesting approval");
            } catch (java.io.FileNotFoundException | SecurityException expected) {
                Log.i("PMEMtimeTest", "MediaStore before per-photo approval refused rw");
            }
            try (ParcelFileDescriptor before = ParcelFileDescriptor.open(path, ParcelFileDescriptor.MODE_READ_WRITE)) {
                fail("Shell-owned JPEG was directly writable before requesting approval");
            } catch (java.io.FileNotFoundException | SecurityException expected) {
                Log.i("PMEMtimeTest", "Direct open before per-photo approval refused rw");
            }

            try (androidx.test.core.app.ActivityScenario<MainActivity> scenario =
                    androidx.test.core.app.ActivityScenario.launch(MainActivity.class)) {
                android.app.PendingIntent request = MediaStore.createWriteRequest(resolver, java.util.Collections.singletonList(media));
                java.util.concurrent.CountDownLatch returned = new java.util.concurrent.CountDownLatch(1);
                java.util.concurrent.atomic.AtomicInteger result = new java.util.concurrent.atomic.AtomicInteger();
                scenario.onActivity(activity -> {
                    androidx.activity.result.ActivityResultLauncher<androidx.activity.result.IntentSenderRequest> launcher =
                        activity.getActivityResultRegistry().register("pme-mtime-write-request",
                            new androidx.activity.result.contract.ActivityResultContracts.StartIntentSenderForResult(), response -> {
                                result.set(response.getResultCode());
                                returned.countDown();
                            });
                    launcher.launch(new androidx.activity.result.IntentSenderRequest.Builder(request.getIntentSender()).build());
                });
                assertTrue("Timed out waiting for the emulator's one-photo approval",
                    returned.await(105, java.util.concurrent.TimeUnit.SECONDS));
                assertEquals(android.app.Activity.RESULT_OK, result.get());
                assertEquals(android.content.pm.PackageManager.PERMISSION_GRANTED,
                    context.checkUriPermission(media, android.os.Process.myPid(), android.os.Process.myUid(), write));
                try (android.database.Cursor row = resolver.query(media,
                        new String[]{MediaStore.MediaColumns.DATA}, null, null, null)) {
                    assertNotNull(row);
                    assertTrue(row.moveToFirst());
                    assertEquals(path.getCanonicalFile(), new java.io.File(row.getString(0)).getCanonicalFile());
                    assertFalse(row.moveToNext());
                }
                if ("true".equals(InstrumentationRegistry.getArguments().getString("pmeMtimeProviderBound"))) {
                    verifyProviderBoundTimestamp(resolver, media, path, shellPath, shellInode, shellOriginalTime, bytes.length, sha);
                    return;
                }
                DocumentPhotoSource.FileIdentity providerIdentity;
                StructTimespec original;
                StructTimespec observed;
                try (ParcelFileDescriptor provider = resolver.openFileDescriptor(media, "rw")) {
                    assertNotNull(provider);
                    providerIdentity = identity(provider);
                    assertEquals(shellInode, providerIdentity.inode);
                    logDescriptor(provider, "approved MediaStore rw");
                    original = Os.fstat(provider.getFileDescriptor()).st_mtim;
                    try (ParcelFileDescriptor independent = resolver.openFileDescriptor(media, "rw")) {
                        assertReadback(independent, providerIdentity, bytes.length, sha, original);
                    }
                    observed = tryTimestamp(provider, providerIdentity, bytes.length, sha, TIME, "approved MediaStore");
                }

                DocumentPhotoSource.FileIdentity directIdentity = null;
                try (ParcelFileDescriptor direct = ParcelFileDescriptor.open(path, ParcelFileDescriptor.MODE_READ_WRITE)) {
                    directIdentity = identity(direct);
                    assertEquals(shellInode, directIdentity.inode);
                    logDescriptor(direct, "approved exact path rw");
                    try (ParcelFileDescriptor independent = ParcelFileDescriptor.open(path, ParcelFileDescriptor.MODE_READ_WRITE)) {
                        assertReadback(independent, directIdentity, bytes.length, sha, observed);
                    }
                    CaptureTimePlan later = CaptureTimePlan.create(
                        "2024:11:03 01:30:15", "456", 0, "America/New_York", true, -300);
                    observed = tryTimestamp(direct, directIdentity, bytes.length, sha, later, "approved exact path");
                } catch (java.io.FileNotFoundException | SecurityException inaccessible) {
                    assertNull("Direct descriptor could not reopen", directIdentity);
                    Log.i("PMEMtimeTest", "Direct open after per-photo approval refused rw: " + inaccessible.getMessage());
                }
                try (ParcelFileDescriptor provider = resolver.openFileDescriptor(media, "rw")) {
                    logDescriptor(provider, "approved MediaStore rw reopen");
                    assertReadback(provider, providerIdentity, bytes.length, sha, observed);
                }
                if (directIdentity != null) {
                    try (ParcelFileDescriptor direct = ParcelFileDescriptor.open(path, ParcelFileDescriptor.MODE_READ_WRITE)) {
                        logDescriptor(direct, "approved exact path rw reopen");
                        assertReadback(direct, directIdentity, bytes.length, sha, observed);
                    }
                }
                assertEquals(shellInode, Long.parseLong(runFixtureShell("stat -c %i " + shellPath)));
                assertEquals(observed.tv_sec, Long.parseLong(runFixtureShell("stat -c %Y " + shellPath)));
                if (observed.equals(original)) assertEquals(shellOriginalTime, runFixtureShell("stat -c %y " + shellPath));
                assertTrue(runFixtureShell("sha256sum " + shellPath).startsWith(sha + " "));
            }
        } finally {
            runFixtureShell("rm " + shellPath);
            runFixtureShell("rmdir " + directory);
            assertNull(runFixtureShell("stat -c %Y " + directory));
        }
    }


    /** Full adapter check, separately opt-in; this test never invokes the timestamp setter. */
    @Test public void checksFullCapabilityAfterOnePhotoApprovalWithoutChangingTheFixture() throws Throwable {
        requireEmulatorFixture("pmeMtimeCapabilityFixture");
        assertTrue("Explicit capability fixture requires API 31+", Build.VERSION.SDK_INT >= 31);
        assertFalse("Do not use all-files access for the narrow capability fixture",
            Environment.isExternalStorageManager());
        Context context = context();
        ContentResolver resolver = context.getContentResolver();
        int write = android.content.Intent.FLAG_GRANT_WRITE_URI_PERMISSION;
        int granted = android.content.pm.PackageManager.PERMISSION_GRANTED;
        assertEquals(granted, context.checkSelfPermission(android.Manifest.permission.ACCESS_MEDIA_LOCATION));
        assertEquals(granted, context.checkSelfPermission(Build.VERSION.SDK_INT >= 33
            ? android.Manifest.permission.READ_MEDIA_IMAGES : android.Manifest.permission.READ_EXTERNAL_STORAGE));
        byte[] bytes = jpegBytes();
        String sha = digest(bytes);
        String folder = Environment.DIRECTORY_PICTURES + "/pme-mtime-capability-" + java.util.UUID.randomUUID();
        String directory = "/sdcard/" + folder;
        String shellPath = directory + "/fixture.jpg";
        java.io.File path = new java.io.File(Environment.getExternalStorageDirectory(), folder + "/fixture.jpg");
        Uri media = null;
        runFixtureShell("mkdir " + directory);
        Throwable primaryFailure = null;
        try {
            writeShellFixture(shellPath, bytes, sha);
            java.util.concurrent.CountDownLatch scanFinished = new java.util.concurrent.CountDownLatch(1);
            java.util.concurrent.atomic.AtomicReference<Uri> scanned = new java.util.concurrent.atomic.AtomicReference<>();
            android.media.MediaScannerConnection.scanFile(context, new String[]{path.getAbsolutePath()},
                new String[]{"image/jpeg"}, (name, uri) -> {
                    scanned.set(uri);
                    scanFinished.countDown();
                });
            assertTrue("Synthetic scan timed out", scanFinished.await(15, java.util.concurrent.TimeUnit.SECONDS));
            media = scanned.get();
            assertNotNull("Synthetic shell-owned photo has no row", media);
            // Require canonical primary item syntax, rather than silently accepting a URI alias.
            assertEquals(media, JpegMtimeCapability.primaryImageUri(media.toString()));
            final Uri approvedMedia = media;
            assertEquals(android.content.pm.PackageManager.PERMISSION_DENIED,
                context.checkUriPermission(media, android.os.Process.myPid(), android.os.Process.myUid(), write));
            String beforeShellState = runFixtureShell("stat -c '%i|%s|%y|%z' " + shellPath);
            assertNotNull(beforeShellState);
            assertTrue(runFixtureShell("sha256sum " + shellPath).startsWith(sha + " "));
            try (ParcelFileDescriptor reviewedHandle = ParcelFileDescriptor.open(path, ParcelFileDescriptor.MODE_READ_ONLY)) {
                StructStat reviewed = Os.fstat(reviewedHandle.getFileDescriptor());
                assertReadback(reviewedHandle, identity(reviewedHandle), bytes.length, sha, reviewed.st_mtim);
                long modified;
                try (android.database.Cursor row = resolver.query(media, new String[]{
                        MediaStore.MediaColumns.DATA, MediaStore.MediaColumns.DISPLAY_NAME,
                        MediaStore.MediaColumns.SIZE, MediaStore.MediaColumns.DATE_MODIFIED}, null, null, null)) {
                    assertNotNull(row);
                    assertTrue(row.moveToFirst());
                    assertEquals(path.getCanonicalFile(), new java.io.File(row.getString(0)).getCanonicalFile());
                    assertEquals("fixture.jpg", row.getString(1));
                    assertEquals(bytes.length, row.getLong(2));
                    modified = row.getLong(3) * 1000;
                    assertEquals(reviewed.st_mtim.tv_sec, modified / 1000);
                    assertFalse(row.moveToNext());
                }
                BackupPlanStore.Plan plan = capabilityPlan(media.toString(), "fixture.jpg", bytes.length, modified, sha);
                assertThrows(IOException.class, () -> JpegMtimeCapability.check(context, plan, reviewed));
                try (androidx.test.core.app.ActivityScenario<MainActivity> scenario =
                        androidx.test.core.app.ActivityScenario.launch(MainActivity.class)) {
                    android.app.PendingIntent request = MediaStore.createWriteRequest(resolver,
                        java.util.Collections.singletonList(approvedMedia));
                    java.util.concurrent.CountDownLatch returned = new java.util.concurrent.CountDownLatch(1);
                    java.util.concurrent.atomic.AtomicInteger result = new java.util.concurrent.atomic.AtomicInteger();
                    scenario.onActivity(activity -> {
                        androidx.activity.result.ActivityResultLauncher<androidx.activity.result.IntentSenderRequest> launcher =
                            activity.getActivityResultRegistry().register("pme-mtime-capability-request",
                                new androidx.activity.result.contract.ActivityResultContracts.StartIntentSenderForResult(), response -> {
                                    result.set(response.getResultCode());
                                    returned.countDown();
                                });
                        launcher.launch(new androidx.activity.result.IntentSenderRequest.Builder(request.getIntentSender()).build());
                    });
                    assertTrue("Timed out waiting for one-photo emulator approval",
                        returned.await(105, java.util.concurrent.TimeUnit.SECONDS));
                    assertEquals(android.app.Activity.RESULT_OK, result.get());
                    assertEquals(granted, context.checkUriPermission(approvedMedia,
                        android.os.Process.myPid(), android.os.Process.myUid(), write));
                    // No catch/assumption fallback: unsupported descriptor routes fail this opted-in test.
                    JpegMtimeCapability.check(context, plan, reviewed);
                    Log.i("PMEMtimeTest", "Full read-only capability adapter succeeded for the exact synthetic fixture");
                    for (BackupPlanStore.Plan rejected : new BackupPlanStore.Plan[]{
                        capabilityPlan(media.toString(), "wrong.jpg", bytes.length, modified, sha),
                        capabilityPlan(media.toString(), "fixture.jpg", bytes.length + 1, modified, sha),
                        capabilityPlan(media.toString(), "fixture.jpg", bytes.length, modified + 1000, sha),
                        capabilityPlan(media.toString(), "fixture.jpg", bytes.length, modified, "0".repeat(64)),
                        capabilityPlan(media.toString().replace("external_primary", "external"),
                            "fixture.jpg", bytes.length, modified, sha)
                    }) {
                        assertThrows(IOException.class, () -> JpegMtimeCapability.check(context, rejected, reviewed));
                    }
                    StructStat substituted = new StructStat(reviewed.st_dev, reviewed.st_ino + 1,
                        reviewed.st_mode, reviewed.st_nlink, reviewed.st_uid, reviewed.st_gid, reviewed.st_rdev,
                        reviewed.st_size, reviewed.st_atim, reviewed.st_mtim, reviewed.st_ctim,
                        reviewed.st_blksize, reviewed.st_blocks);
                    assertThrows(IOException.class, () -> JpegMtimeCapability.check(context, plan, substituted));
                    // Each full call owns and closes all its handles; independent reopening is still stable.
                    JpegMtimeCapability.check(context, plan, reviewed);
                    try (ParcelFileDescriptor independent = ParcelFileDescriptor.open(path, ParcelFileDescriptor.MODE_READ_ONLY)) {
                        StructStat after = Os.fstat(independent.getFileDescriptor());
                        assertEquals(reviewed.st_dev, after.st_dev);
                        assertEquals(reviewed.st_ino, after.st_ino);
                        assertEquals(reviewed.st_size, after.st_size);
                        assertEquals(reviewed.st_mtim, after.st_mtim);
                        assertEquals(reviewed.st_ctim, after.st_ctim);
                        assertReadback(independent, identity(reviewedHandle), bytes.length, sha, reviewed.st_mtim);
                    }
                    assertEquals(beforeShellState, runFixtureShell("stat -c '%i|%s|%y|%z' " + shellPath));
                    assertTrue(runFixtureShell("sha256sum " + shellPath).startsWith(sha + " "));
                }
            }
        } catch (Throwable failure) {
            primaryFailure = failure;
            throw failure;
        } finally {
            AssertionError cleanupFailure = cleanupCapabilityFixture(context, resolver, media, shellPath, directory);
            if (cleanupFailure != null) {
                if (primaryFailure != null) primaryFailure.addSuppressed(cleanupFailure);
                else throw cleanupFailure;
            }
        }
    }

    private interface CapabilityCleanupStep { void run() throws Exception; }

    private static void capabilityCleanupStep(java.util.List<Throwable> failures, String name,
                                               CapabilityCleanupStep step) {
        try { step.run(); }
        catch (Throwable failure) {
            failures.add(new AssertionError(name, failure));
        }
    }

    private static AssertionError cleanupCapabilityFixture(Context context, ContentResolver resolver,
                                                            Uri media, String shellPath, String directory) {
        java.util.List<Throwable> failures = new java.util.ArrayList<>();
        // Commands are best-effort actions. Empty stdout says nothing about their outcome.
        // Verify the row, exact file, directory and grant independently, even if another check fails.
        if (media != null) {
            capabilityCleanupStep(failures, "Exact MediaStore deletion command failed",
                () -> logCapabilityCleanupCommand("content delete --uri " + media));
        }
        capabilityCleanupStep(failures, "Exact fixture removal command failed",
            () -> logCapabilityCleanupCommand("rm -f " + shellPath));
        capabilityCleanupStep(failures, "Exact fixture directory removal command failed",
            () -> logCapabilityCleanupCommand("rmdir " + directory));
        capabilityCleanupStep(failures, "Exact synthetic JPEG still exists or absence is unverified",
            () -> assertCapabilityPathAbsent(shellPath));
        capabilityCleanupStep(failures, "Exact synthetic directory still exists or absence is unverified",
            () -> assertCapabilityPathAbsent(directory));
        if (media != null) {
            capabilityCleanupStep(failures, "Exact MediaStore row remains or absence is unverified", () -> {
                try (android.database.Cursor row = resolver.query(media,
                        new String[]{MediaStore.MediaColumns._ID}, null, null, null)) {
                    assertNotNull("Null cursor cannot establish deletion", row);
                    assertFalse("Exact synthetic MediaStore row remained", row.moveToFirst());
                }
            });
            capabilityCleanupStep(failures, "Exact synthetic write grant remains or state is unverified", () ->
                assertEquals(android.content.pm.PackageManager.PERMISSION_DENIED,
                    context.checkUriPermission(media, android.os.Process.myPid(), android.os.Process.myUid(),
                        android.content.Intent.FLAG_GRANT_WRITE_URI_PERMISSION)));
        }
        if (failures.isEmpty()) {
            Log.i("PMEMtimeTest", "Exact capability fixture, row and write grant independently confirmed cleaned");
            return null;
        }
        AssertionError combined = new AssertionError("Capability fixture cleanup failed: " + failures.size()
            + " action/state check(s); inspect suppressed failures and cleanup command diagnostics");
        for (Throwable failure : failures) combined.addSuppressed(failure);
        return combined;
    }

    private static void assertCapabilityPathAbsent(String path) throws Exception {
        try {
            Os.lstat(path);
            fail("Exact fixture path remained: " + path);
        } catch (ErrnoException missing) {
            if (missing.errno != OsConstants.ENOENT) throw missing;
        }
    }

    private static void logCapabilityCleanupCommand(String command) throws IOException {
        // Merge stderr into stdout using the API available on every supported fixture version.
        // Independent path, row and grant checks establish cleanup, not command output.
        ParcelFileDescriptor[] pipes = InstrumentationRegistry.getInstrumentation().getUiAutomation()
            .executeShellCommandRw(command + " 2>&1");
        try (ParcelFileDescriptor output = pipes[0]; ParcelFileDescriptor input = pipes[1]) {
            input.close();
            String diagnostics = readCapabilityCommandOutput(output);
            Log.i("PMEMtimeTest", "Capability cleanup command: " + command + " output=" + diagnostics);
        }
    }

    private static String readCapabilityCommandOutput(ParcelFileDescriptor descriptor) throws IOException {
        StringBuilder text = new StringBuilder();
        try (java.io.BufferedReader reader = new java.io.BufferedReader(new java.io.InputStreamReader(
                new ParcelFileDescriptor.AutoCloseInputStream(descriptor.dup()), java.nio.charset.StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (text.length() > 0) text.append('\n');
                text.append(line);
            }
        }
        return text.toString();
    }

    private static BackupPlanStore.Plan capabilityPlan(String uri, String name, long size, long modified, String hash) {
        return new BackupPlanStore.Plan("5".repeat(32), uri, name, size, modified, hash);
    }

    private static void verifyProviderBoundTimestamp(ContentResolver resolver, Uri media, java.io.File path,
                                                     String shellPath, long shellInode, String shellOriginalTime,
                                                     long size, String sha) throws Exception {
        try (ParcelFileDescriptor readOnly = ParcelFileDescriptor.open(path, ParcelFileDescriptor.MODE_READ_ONLY)) {
            DocumentPhotoSource.FileIdentity directIdentity = identity(readOnly);
            assertEquals(shellInode, directIdentity.inode);
            StructTimespec original = Os.fstat(readOnly.getFileDescriptor()).st_mtim;
            assertReadback(readOnly, directIdentity, size, sha, original);
            logDescriptor(readOnly, "held read-only direct descriptor");
            logMount(readOnly, "held read-only direct descriptor");

            DocumentPhotoSource.FileIdentity providerIdentity;
            StructTimespec observed = original;
            try (ParcelFileDescriptor provider = resolver.openFileDescriptor(media, "rw")) {
                assertNotNull(provider);
                providerIdentity = identity(provider);
                assertEquals(shellInode, providerIdentity.inode);
                assertReadback(provider, providerIdentity, size, sha, original);
                logDescriptor(provider, "provider rw while direct read-only is held");
                logMount(provider, "provider rw while direct read-only is held");
                if (directIdentity.matches(providerIdentity)) {
                    try (ParcelFileDescriptor independent = resolver.openFileDescriptor(media, "rw")) {
                        assertReadback(independent, providerIdentity, size, sha, original);
                    }
                    observed = tryTimestamp(provider, providerIdentity, size, sha, TIME, "matched provider-bound descriptor");
                } else {
                    Log.i("PMEMtimeTest", "Held read-only direct descriptor did not establish a same-mount provider route");
                }
            }
            try (ParcelFileDescriptor independent = resolver.openFileDescriptor(media, "rw");
                    ParcelFileDescriptor reopenedDirect = ParcelFileDescriptor.open(path, ParcelFileDescriptor.MODE_READ_ONLY)) {
                assertReadback(independent, providerIdentity, size, sha, observed);
                assertReadback(reopenedDirect, directIdentity, size, sha, observed);
            }
            assertEquals(shellInode, Long.parseLong(runFixtureShell("stat -c %i " + shellPath)));
            assertEquals(observed.tv_sec, Long.parseLong(runFixtureShell("stat -c %Y " + shellPath)));
            if (observed.equals(original)) {
                assertEquals(shellOriginalTime, runFixtureShell("stat -c %y " + shellPath));
            } else {
                String shellTimestamp = runFixtureShell("stat -c %y " + shellPath);
                String expectedFraction = String.format(java.util.Locale.ROOT, ".%09d", observed.tv_nsec);
                assertTrue("Shell timestamp must confirm subsecond precision",
                    shellTimestamp != null && shellTimestamp.contains(expectedFraction));
            }
            assertTrue(runFixtureShell("sha256sum " + shellPath).startsWith(sha + " "));
        }
    }

    private static void logMount(ParcelFileDescriptor descriptor, String description) {
        try {
            String id;
            try (java.util.stream.Stream<String> info = Files.lines(java.nio.file.Paths.get(
                    "/proc/self/fdinfo/" + descriptor.getFd()))) {
                id = info.filter(line -> line.startsWith("mnt_id:")).findFirst()
                    .orElseThrow(() -> new IOException("Descriptor mount ID unavailable")).substring(7).trim();
            }
            try (java.util.stream.Stream<String> mounts = Files.lines(java.nio.file.Paths.get("/proc/self/mountinfo"))) {
                String result = mounts.filter(line -> line.startsWith(id + " ")).findFirst()
                    .orElse("descriptor mount is outside the app mount table");
                Log.i("PMEMtimeTest", description + " mount " + id + " " + result);
            }
        } catch (IOException | SecurityException unavailable) {
            Log.i("PMEMtimeTest", description + " has unavailable mount details: " + unavailable.getClass().getSimpleName());
        }
    }

    private static void writeShellFixture(String path, byte[] bytes, String sha) throws Exception {
        ParcelFileDescriptor[] shell = InstrumentationRegistry.getInstrumentation().getUiAutomation()
            .executeShellCommandRw("tee " + path);
        try (ParcelFileDescriptor.AutoCloseInputStream captured = new ParcelFileDescriptor.AutoCloseInputStream(shell[0])) {
            try (ParcelFileDescriptor.AutoCloseOutputStream input = new ParcelFileDescriptor.AutoCloseOutputStream(shell[1])) {
                input.write(bytes);
            }
            assertEquals(sha, OriginalStreamDigest.read(captured, bytes.length));
        }
    }

    private static String runFixtureShell(String command) throws IOException {
        ParcelFileDescriptor shell = InstrumentationRegistry.getInstrumentation().getUiAutomation().executeShellCommand(command);
        try (java.io.BufferedReader output = new java.io.BufferedReader(new java.io.InputStreamReader(
                new ParcelFileDescriptor.AutoCloseInputStream(shell), java.nio.charset.StandardCharsets.UTF_8))) {
            return output.readLine();
        }
    }

    @Test public void checksResolverWithAPersistedReadOnlyTreeGrant() throws Exception {
        requireEmulatorFixture("pmeMtimeReadOnlyFixture");
        String id = InstrumentationRegistry.getArguments().getString("pmeMtimeFixtureId");
        assertTrue(id != null && id.matches("[a-f0-9]{32}"));
        ContentResolver resolver = context().getContentResolver();
        String name = "pme-mtime-readonly-" + id + ".jpg";
        String docId = "primary:testexif/" + name;
        byte[] bytes = jpegBytes();
        String sha = digest(bytes);
        if ("prepare".equals(InstrumentationRegistry.getArguments().getString("pmeMtimeReadOnlyPhase"))) {
            assumeTrue(Build.VERSION.SDK_INT >= 31);
            Uri writableTree = PhoneTestFolderInstrumentedTest.tree(context());
            if (writableTree != null) {
                resolver.releasePersistableUriPermission(writableTree, android.content.Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
            }
            writeShellFixture("/sdcard/testexif/" + name, bytes, sha);
            return;
        }

        // Start a fresh instrumentation process after force-stopping the app to clear temporary grants.
        Uri tree = null;
        for (android.content.UriPermission grant : resolver.getPersistedUriPermissions()) {
            if ("com.android.externalstorage.documents".equals(grant.getUri().getAuthority())
                    && "primary:testexif".equals(DocumentsContract.getTreeDocumentId(grant.getUri()))) {
                assertTrue(grant.isReadPermission());
                assertFalse(grant.isWritePermission());
                tree = grant.getUri();
            }
        }
        assertNotNull("Persistent read-only testexif grant unavailable", tree);
        Uri document = DocumentsContract.buildDocumentUriUsingTree(tree, docId);
        int effectiveWrite = context().checkUriPermission(document, android.os.Process.myPid(),
            android.os.Process.myUid(), android.content.Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
        if (effectiveWrite != android.content.pm.PackageManager.PERMISSION_DENIED) {
            Log.i("PMEMtimeTest", "Effective URI write grant survived despite read-only persisted flags");
        }
        assumeTrue("The fixture still has an effective URI write grant",
            effectiveWrite == android.content.pm.PackageManager.PERMISSION_DENIED);
        DocumentPhotoSource.FileIdentity identity;
        StructTimespec timestamp;
        try (ParcelFileDescriptor fd = resolver.openFileDescriptor(document, "r")) {
            assertNotNull(fd);
            identity = identity(fd);
            timestamp = Os.fstat(fd.getFileDescriptor()).st_mtim;
            assertReadback(fd, identity, bytes.length, sha, timestamp);
        }
        BackupPlanStore.Plan plan = new BackupPlanStore.Plan(
            id, document.toString(), name, bytes.length, timestamp.tv_sec * 1000 + timestamp.tv_nsec / 1_000_000, sha);
        assertThrows(SecurityException.class, () -> new AndroidBatchSourceResolver(context()).resolve(plan));
        try (ParcelFileDescriptor independent = resolver.openFileDescriptor(document, "r")) {
            assertReadback(independent, identity, bytes.length, sha, timestamp);
        }
    }

    private static void requireEmulatorFixture(String argument) {
        assumeTrue("ranchu".equals(Build.HARDWARE) || "goldfish".equals(Build.HARDWARE));
        assumeTrue("true".equals(InstrumentationRegistry.getArguments().getString(argument)));
        if ("true".equals(InstrumentationRegistry.getArguments().getString("pmeMtimeAllFilesFixture"))) {
            assertTrue("Temporary emulator storage appop is required", Environment.isExternalStorageManager());
        }
    }

    private static void writeSyntheticJpeg(ContentResolver resolver, Uri uri, byte[] bytes) throws IOException {
        try (OutputStream out = resolver.openOutputStream(uri, "w")) {
            assertNotNull(out);
            out.write(bytes);
        }
    }

    private static StructTimespec tryTimestamp(ParcelFileDescriptor descriptor, DocumentPhotoSource.FileIdentity identity,
                                               long size, String sha256, CaptureTimePlan time, String route) throws Exception {
        StructTimespec original = Os.fstat(descriptor.getFileDescriptor()).st_mtim;
        StructTimespec target = new StructTimespec(time.epochMillis / 1000, time.epochMillis % 1000 * 1_000_000);
        assertNotEquals(target, original);
        try {
            assertEquals(JpegModificationTime.Result.UPDATED,
                JpegModificationTime.apply(descriptor, identity, size, sha256, time));
            Log.i("PMEMtimeTest", route + " accepted the timestamp");
            return target;
        } catch (JpegModificationTime.Unverified failure) {
            if (!(failure.getCause() instanceof ErrnoException)) throw failure;
            ErrnoException reason = (ErrnoException) failure.getCause();
            if ((reason.errno != OsConstants.EPERM && reason.errno != OsConstants.EACCES)
                    || !reason.getMessage().startsWith("futimens failed:")) throw failure;
            Log.i("PMEMtimeTest", route + ": " + reason.getMessage());
            return original;
        }
    }

    private static void logDescriptor(ParcelFileDescriptor descriptor, String route) throws Exception {
        String path;
        try {
            path = Os.readlink("/proc/self/fd/" + descriptor.getFd());
        } catch (ErrnoException inaccessible) {
            path = inaccessible.getMessage();
        }
        Log.i("PMEMtimeTest", route + " " + identity(descriptor).key() + " " + path);
    }

    private static void assertAliasReadback(ParcelFileDescriptor descriptor, DocumentPhotoSource.FileIdentity priorIdentity,
                                            long size, String sha256, StructTimespec timestamp, String route) throws Exception {
        assertNotNull(descriptor);
        DocumentPhotoSource.FileIdentity readIdentity = identity(descriptor);
        logDescriptor(descriptor, route);
        if (!priorIdentity.matches(readIdentity)) {
            Log.i("PMEMtimeTest", route + " exposed a different mount identity");
        }
        assertReadback(descriptor, readIdentity, size, sha256, timestamp);
    }

    private static void assertReadback(ParcelFileDescriptor descriptor, DocumentPhotoSource.FileIdentity identity,
                                       long size, String sha256, StructTimespec timestamp) throws Exception {
        assertNotNull(descriptor);
        assertTrue("Reopened descriptor must identify the same file", identity.matches(identity(descriptor)));
        assertEquals(timestamp, Os.fstat(descriptor.getFileDescriptor()).st_mtim);
        try (ParcelFileDescriptor.AutoCloseInputStream in = new ParcelFileDescriptor.AutoCloseInputStream(descriptor.dup())) {
            assertEquals(sha256, OriginalStreamDigest.read(in, size));
        }
    }

    private static Context context() {
        return InstrumentationRegistry.getInstrumentation().getTargetContext();
    }

    private static byte[] jpegBytes() {
        Bitmap bitmap = Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888);
        try {
            ByteArrayOutputStream stream = new ByteArrayOutputStream();
            assertTrue(bitmap.compress(Bitmap.CompressFormat.JPEG, 90, stream));
            return stream.toByteArray();
        } finally {
            bitmap.recycle();
        }
    }

    private static String digest(byte[] bytes) throws Exception {
        return OriginalStreamDigest.read(new ByteArrayInputStream(bytes), bytes.length);
    }

    private static DocumentPhotoSource.FileIdentity identity(ParcelFileDescriptor descriptor) throws Exception {
        StructStat stat = Os.fstat(descriptor.getFileDescriptor());
        return new DocumentPhotoSource.FileIdentity(stat.st_dev, stat.st_ino);
    }

    private static void assertTimestamp(ParcelFileDescriptor descriptor, long millis) throws Exception {
        StructStat stat = Os.fstat(descriptor.getFileDescriptor());
        assertEquals(millis / 1000, stat.st_mtim.tv_sec);
        assertEquals(millis % 1000 * 1_000_000, stat.st_mtim.tv_nsec);
    }

    private static final class Fixture implements AutoCloseable {
        final Path root, jpeg, moved, companion;
        final byte[] bytes = jpegBytes();
        final String sha256 = digest(bytes);

        Fixture() throws Exception {
            root = Files.createTempDirectory(context().getCacheDir().toPath(), "pme-mtime-");
            jpeg = root.resolve("original.jpg");
            moved = root.resolve("moved.jpg");
            companion = root.resolve("original.orf");
            Files.write(jpeg, bytes);
            Files.setLastModifiedTime(jpeg, FileTime.fromMillis(OLD_TIME));
        }

        JpegModificationTime.Result apply(ParcelFileDescriptor fd, DocumentPhotoSource.FileIdentity identity,
                                          CaptureTimePlan time) throws Exception {
            return JpegModificationTime.apply(fd, identity, bytes.length, sha256, time);
        }

        @Override public void close() throws IOException {
            Files.deleteIfExists(jpeg);
            Files.deleteIfExists(moved);
            Files.deleteIfExists(companion);
            Files.deleteIfExists(root);
        }
    }
}
