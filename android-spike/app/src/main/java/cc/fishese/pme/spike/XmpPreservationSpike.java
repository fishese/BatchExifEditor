package cc.fishese.pme.spike;

import android.content.Context;
import java.io.File;
import java.nio.file.Files;
import org.json.JSONArray;
import org.json.JSONObject;

/** Test copies only: preservation probe, not an approved caption policy. */
final class XmpPreservationSpike {
  static String run(Context context) throws Exception {
    File input = new File(context.getFilesDir(), "input.jpg"), output = new File(context.getFilesDir(), "xmp-preserve.jpg");
    PerlSpike.checkLayout(input); Files.copy(input.toPath(), output.toPath());
    PerlSpike.RuntimeFiles runtime = PerlSpike.prepare(context);
    PerlSpike.rejectCopies(PerlSpike.metadata(context, runtime.base, runtime.config, output));
    // Deliberately test the engine's preservation on a private copy only.
    // This bypasses caption-conflict policy and cannot authorize a real edit.
    String desired = "珊瑚テスト 🐢 & coral";
    PerlSpike.invoke(context, runtime.base, runtime.config, "-overwrite_original", "-XMP-dc:Description-x-default=" + desired, "-tagsFromFile", "@", "-XMP-x:XMPToolkit>XMP-x:XMPToolkit", output.getAbsolutePath());
    PerlSpike.rejectCopies(PerlSpike.metadata(context, runtime.base, runtime.config, output));
    JSONObject value = new JSONArray(PerlSpike.invoke(context, runtime.base, runtime.config, "-json", "-e", "-G1", "-s", "-XMP-dc:Description", output.getAbsolutePath())).getJSONObject(0);
    if (!desired.equals(value.optString("XMP-dc:Description"))) throw new Exception("Unicode description readback failed");
    return "xmpPreservation=true";
  }
}
