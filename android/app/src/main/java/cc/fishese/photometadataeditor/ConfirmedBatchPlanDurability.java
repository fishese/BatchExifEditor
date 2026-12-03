package cc.fishese.photometadataeditor;

import android.system.ErrnoException;
import java.io.IOException;
import java.nio.file.Path;

/** Stabilizes the two existing records that authorize an edit under the batch and operation locks. */
final class ConfirmedBatchPlanDurability {
    private ConfirmedBatchPlanDurability() {}

    static void sync(Path directory, String id, byte[] planBytes, byte[] approvalBytes,
                     PrivateDraftDurability.Fence operation, PrivateDraftDurability.BeforeSync beforeSync) throws Exception {
        Path suppliedBatches = directory.toAbsolutePath();
        Path suppliedRoot = suppliedBatches.getParent();
        Path suppliedFiles = suppliedRoot == null ? null : suppliedRoot.getParent();
        Path suppliedData = suppliedFiles == null ? null : suppliedFiles.getParent();
        if (suppliedData == null || suppliedData.getParent() == null || !suppliedBatches.equals(suppliedBatches.normalize()))
            throw new IOException("Invalid batch storage ancestry");
        operation.check();
        // Android provisions the app-data directory. Flush child entries through that boundary.
        Path appData = suppliedData.toRealPath();
        try (PrivateDraftDurability.Pin data = PrivateDraftDurability.Pin.directory(appData);
             PrivateDraftDurability.Pin files = PrivateDraftDurability.Pin.directory(appData.resolve(suppliedFiles.getFileName()));
             PrivateDraftDurability.Pin root = PrivateDraftDurability.Pin.directory(files.path.resolve(suppliedRoot.getFileName()));
             PrivateDraftDurability.Pin batches = PrivateDraftDurability.Pin.directory(root.path.resolve(suppliedBatches.getFileName()));
             PrivateDraftDurability.Pin plan = PrivateDraftDurability.Pin.record(batches.path.resolve(id + ".batch"));
             PrivateDraftDurability.Pin approval = PrivateDraftDurability.Pin.record(batches.path.resolve(id + ".confirmed"))) {
            PrivateDraftDurability.Fence held = () -> {
                if (Thread.currentThread().isInterrupted()) throw new InterruptedException("Batch record sync interrupted");
                operation.check();
                data.requireAlias(suppliedData);
                files.requireAlias(suppliedFiles);
                root.requireAlias(suppliedRoot);
                batches.requireAlias(suppliedBatches);
                plan.check();
                approval.check();
            };
            plan.requireRecord(planBytes, held);
            approval.requireRecord(approvalBytes, held);
            plan.sync(held, beforeSync);
            approval.sync(held, beforeSync);
            batches.sync(held, beforeSync);
            root.sync(held, beforeSync);
            files.sync(held, beforeSync);
            data.sync(held, beforeSync);
            plan.requireRecord(planBytes, held);
            approval.requireRecord(approvalBytes, held);
            held.check();
        } catch (ErrnoException | LinkageError unavailable) {
            throw new IOException("Cannot establish confirmed batch durability", unavailable);
        }
    }
}
