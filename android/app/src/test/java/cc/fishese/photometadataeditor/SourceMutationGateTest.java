package cc.fishese.photometadataeditor;

import org.junit.Test;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import static org.junit.Assert.*;

public final class SourceMutationGateTest {
    @Test public void idleObservationRevokesDelayedDispatchAndLeavesNewReservationAlone() {
        SourceMutationGate gate = new SourceMutationGate();
        String expired = gate.reserve();
        assertTrue(gate.abandonIfIdle(expired));
        assertFalse(gate.claim(expired));

        String next = gate.reserve();
        assertNotEquals(expired, next);
        assertTrue(gate.abandonIfIdle(expired));
        assertFalse(gate.claim(expired));
        assertTrue(gate.claim(next));
        assertFalse(gate.abandonIfIdle(next));
        gate.finish(expired);
        assertFalse(gate.abandonIfIdle(next));
        gate.finish(next);
        assertTrue(gate.abandonIfIdle(next));
    }

    @Test public void reservationOrphanedBeforePersistenceCanBeReplaced() {
        SourceMutationGate gate = new SourceMutationGate();
        String orphan = gate.reserve();
        String next = gate.reserve();
        assertFalse(gate.claim(orphan));
        assertTrue(gate.claim(next));
        gate.finish(next);
        assertTrue(gate.abandonIfIdle(next));
    }

    @Test public void activeOldRestoreRemainsVisibleToReplacementBridgeUntilNativeWorkerFinishes() throws Exception {
        SourceMutationGate processGate = new SourceMutationGate();
        String restoredByOldBridge = processGate.reserve();
        CompletableFuture<Void> started = new CompletableFuture<>(), release = new CompletableFuture<>();
        CompletableFuture<Void> worker = CompletableFuture.runAsync(() -> {
            if (!processGate.claim(restoredByOldBridge)) {
                started.completeExceptionally(new IllegalStateException("Could not claim the test restore"));
                return;
            }
            started.complete(null);
            try { release.join(); }
            finally { processGate.finish(restoredByOldBridge); }
        });
        try {
            started.get(5, TimeUnit.SECONDS);
            // A replacement bridge consults the same gate while the old worker
            // is active, even though there is no foreground batch service.
            assertFalse(processGate.abandonIfIdle(restoredByOldBridge));
            assertFalse(processGate.abandonIfIdle(null));
            assertThrows(IllegalStateException.class, processGate::reserve);
        } finally {
            release.complete(null);
            worker.get(5, TimeUnit.SECONDS);
        }
        assertTrue(processGate.abandonIfIdle(restoredByOldBridge));
    }

    @Test public void coldProcessCannotReplayAnOldReservationAndCanSettleItsMarker() {
        String old = new SourceMutationGate().reserve();
        SourceMutationGate restarted = new SourceMutationGate();
        assertTrue(restarted.abandonIfIdle(old));
        assertFalse(restarted.claim(old));
        assertTrue(restarted.abandonIfIdle(null));
    }

    @Test public void damagedMarkerWithoutIdCannotCertifyAnUnclaimedLaunchIsIdle() {
        SourceMutationGate gate = new SourceMutationGate();
        String pending = gate.reserve();
        assertFalse(gate.abandonIfIdle(null));
        assertTrue(gate.abandonIfIdle(pending));
        assertTrue(gate.abandonIfIdle(null));
    }
}
