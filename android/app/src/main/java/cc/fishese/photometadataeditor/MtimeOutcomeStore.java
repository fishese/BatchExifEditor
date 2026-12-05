package cc.fishese.photometadataeditor;

import android.content.Context;
import android.content.SharedPreferences;
import java.io.IOException;
import java.util.List;

/** Last requested modification-time attempt, separate from the authoritative edit journal. */
final class MtimeOutcomeStore {
    private final SharedPreferences preferences;

    MtimeOutcomeStore(Context context) {
        this(context.getApplicationContext().getSharedPreferences("mtime-outcomes-v1", Context.MODE_PRIVATE));
    }

    MtimeOutcomeStore(SharedPreferences preferences) { this.preferences = java.util.Objects.requireNonNull(preferences); }

    private static String key(String batch, String photo) {
        if (batch == null || photo == null || !batch.matches("[a-f0-9]{32}") || !photo.matches("[a-f0-9]{32}"))
            throw new IllegalArgumentException("Invalid modification-time outcome identity");
        return batch + "." + photo;
    }

    void request(String batch, List<BatchHistory.Item> photos) throws IOException {
        SharedPreferences.Editor edit = preferences.edit();
        for (BatchHistory.Item photo : photos) edit.putString(key(batch, photo.id), "REQUESTED");
        if (!edit.commit()) throw new IOException("Could not save modification-time request");
    }

    void record(String batch, String photo, String status) throws IOException {
        if (!status.matches("STARTED|UPDATED|UNCHANGED|UNVERIFIED")) throw new IllegalArgumentException("Invalid modification-time status");
        if (!preferences.edit().putString(key(batch, photo), status).commit())
            throw new IOException("Could not save modification-time outcome");
    }

    String read(String batch, String photo) {
        String status;
        try { status = preferences.getString(key(batch, photo), null); }
        catch (ClassCastException invalid) { return "UNVERIFIED"; }
        if (status == null) return null;
        return status.matches("REQUESTED|STARTED|UPDATED|UNCHANGED|UNVERIFIED") ? status : "UNVERIFIED";
    }
}
