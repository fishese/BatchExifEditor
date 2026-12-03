package cc.fishese.photometadataeditor;

import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.Test;
import org.junit.runner.RunWith;
import static org.junit.Assume.assumeTrue;

/** Explicit app-private copies only; never writes either input. */
@RunWith(AndroidJUnit4.class)
public class ExternalDescriptionVerificationInstrumentedTest {
    @Test public void verifyPrivateCopies() throws Exception {
        String id = InstrumentationRegistry.getArguments().getString("pmeExternalVerifyId");
        assumeTrue(id != null && id.matches("[a-f0-9]{32}"));
        Path cache = InstrumentationRegistry.getInstrumentation().getTargetContext().getCacheDir().toPath();
        Path before = cache.resolve("pme-external-before-" + id + ".jpg"), after = cache.resolve("pme-external-after-" + id + ".jpg"), result = cache.resolve("pme-external-result-" + id + ".txt");
        StagedDescriptionVerifier.Result verified = StagedDescriptionVerifier.verify(cache, before, after, "珊瑚テスト 🐢 & coral");
        String detail = "";
        if ("Could not verify XMP descriptions".equals(verified.reason)) {
            try {
                String a = XmpDescriptionReader.decode(new androidx.exifinterface.media.ExifInterface(before.toString()).getAttributeBytes(androidx.exifinterface.media.ExifInterface.TAG_XMP));
                String b = XmpDescriptionReader.decode(new androidx.exifinterface.media.ExifInterface(after.toString()).getAttributeBytes(androidx.exifinterface.media.ExifInterface.TAG_XMP));
                XmpDescriptionDraft.verify(a, b, true, "珊瑚テスト 🐢 & coral");
            } catch (Exception invalid) { detail = invalid.getClass().getSimpleName() + ": " + invalid.getMessage(); }
        }
        Files.write(result, (verified.status + "\n" + (verified.reason == null ? "" : verified.reason) + "\n" + detail).getBytes(StandardCharsets.UTF_8));
    }
}
