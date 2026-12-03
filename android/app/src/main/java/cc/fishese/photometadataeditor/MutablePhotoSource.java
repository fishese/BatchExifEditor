package cc.fishese.photometadataeditor;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;

/** A source whose update session opens without changing its bytes. */
interface MutablePhotoSource extends OriginalBackupPreparer.Source {
    UpdateSession openForUpdate() throws Exception;

    interface UpdateSession extends AutoCloseable {
        long size() throws Exception;
        InputStream openRead() throws Exception;
        // Called only after a durable WRITE_STARTED record has been verified.
        OutputStream openTruncated() throws Exception;
        void sync() throws Exception;
        @Override void close() throws IOException;
    }
}
