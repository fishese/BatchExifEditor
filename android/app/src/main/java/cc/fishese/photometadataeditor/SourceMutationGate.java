package cc.fishese.photometadataeditor;

import java.util.UUID;

/** One in-memory launch reservation shared by every bridge in the Android process. */
final class SourceMutationGate {
    private String pending;
    private String running;

    synchronized String reserve() {
        if (running != null) throw new IllegalStateException("An edit or restore is already running");
        // An abandoned reservation without a persisted marker is replaceable.
        // Only this method creates IDs, so a revoked reservation cannot reappear.
        pending = UUID.randomUUID().toString();
        return pending;
    }

    synchronized boolean claim(String id) {
        if (id == null || !id.equals(pending)) return false;
        pending = null;
        running = id;
        return true;
    }

    synchronized void finish(String id) {
        if (id != null && id.equals(running)) running = null;
    }

    synchronized boolean abandonIfIdle(String id) {
        if (running != null) return false;
        if (id != null && id.equals(pending)) pending = null;
        // A damaged marker has no ID to revoke. It can only be settled when
        // no reservation remains, including after a cold process restart.
        return id != null || pending == null;
    }
}
