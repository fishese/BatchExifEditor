package cc.fishese.photometadataeditor;

import android.system.ErrnoException;
import android.system.OsConstants;
import java.io.IOException;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Set;

/** Bounded description of why a confirmed batch stopped at a photo. */
enum BatchStopReason {
    UNSUPPORTED_SOURCE(1),
    SOURCE_ACCESS_UNAVAILABLE(2),
    SOURCE_UNVERIFIED(3),
    DUPLICATE_SOURCE(4),
    DRAFT_UNVERIFIED(5),
    WRITE_RECORD_REVIEW(6),
    RESULT_RECORD_UNVERIFIED(7),
    CHECK_FAILED(8),
    PROCESSING_FAILED(9),
    INSUFFICIENT_STORAGE(10);

    // Persisted values. Keep these stable when adding new reasons.
    final int code;

    BatchStopReason(int code) {
        this.code = code;
    }

    static BatchStopReason withStorageCause(Throwable failure, BatchStopReason fallback) {
        // A secondary cleanup failure or provider error text does not identify the original cause.
        Set<Throwable> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        for (Throwable cause = failure; cause != null && seen.add(cause); cause = cause.getCause()) {
            if (cause instanceof ErrnoException && ((ErrnoException) cause).errno == OsConstants.ENOSPC)
                return INSUFFICIENT_STORAGE;
        }
        return fallback;
    }

    static BatchStopReason fromCode(int code) throws IOException {
        for (BatchStopReason reason : values()) {
            if (reason.code == code) return reason;
        }
        throw new IOException("Invalid batch attempt reason");
    }
}
