package cc.fishese.photometadataeditor;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;

/** Screens APP13 for competing caption or capture fields while preserving the full segment. */
final class IptcEditConflictGuard {
    private static final byte[] PHOTOSHOP = "Photoshop 3.0\0".getBytes(StandardCharsets.US_ASCII);
    private static final int RESOURCE_SIGNATURE = 0x3842494d; // 8BIM

    static void check(byte[] payload, boolean description, boolean captureTime) throws IOException {
        ByteBuffer resources = ByteBuffer.wrap(payload);
        require(resources, PHOTOSHOP.length);
        for (byte expected : PHOTOSHOP) {
            if (resources.get() != expected) throw unsupported();
        }
        while (resources.hasRemaining()) {
            require(resources, 7);
            if (resources.getInt() != RESOURCE_SIGNATURE) throw unsupported();
            int id = Short.toUnsignedInt(resources.getShort());
            int nameLength = Byte.toUnsignedInt(resources.get());
            advance(resources, nameLength + ((nameLength + 1) & 1));
            require(resources, 4);
            int dataLength = resources.getInt();
            require(resources, dataLength);
            if (id == 0x0404) {
                ByteBuffer data = resources.slice();
                data.limit(dataLength);
                checkIim(data, description, captureTime);
            } else if (description && id == 0x03f0) {
                throw new IOException("Photoshop caption requires review");
            } else if (id == 0x0422 || id == 0x0423 || id == 0x0424) {
                throw new IOException("Alternate Photoshop EXIF or XMP requires review");
            }
            advance(resources, dataLength);
            advance(resources, dataLength & 1);
        }
    }

    private static void checkIim(ByteBuffer data, boolean description, boolean captureTime) throws IOException {
        while (data.hasRemaining()) {
            require(data, 5);
            if (data.get() != 0x1c) throw unsupported();
            int record = Byte.toUnsignedInt(data.get()), dataset = Byte.toUnsignedInt(data.get());
            int size = Short.toUnsignedInt(data.getShort());
            long length = size;
            if ((size & 0x8000) != 0) {
                int octets = size & 0x7fff;
                if (octets < 1 || octets > 4) throw unsupported();
                require(data, octets);
                length = 0;
                for (int i = 0; i < octets; i++) length = (length << 8) | Byte.toUnsignedInt(data.get());
            }
            require(data, length);
            if (record == 2 && description && dataset == 120) throw new IOException("IPTC caption requires review");
            if (record == 2 && captureTime && (dataset == 55 || dataset == 60 || dataset == 62 || dataset == 63))
                throw new IOException("IPTC capture time requires review");
            advance(data, (int) length);
        }
    }

    private static void advance(ByteBuffer data, int length) throws IOException {
        require(data, length);
        data.position(data.position() + length);
    }

    private static void require(ByteBuffer data, long length) throws IOException {
        if (length < 0 || length > data.remaining()) throw unsupported();
    }

    private static IOException unsupported() {
        return new IOException("Unsupported Photoshop or IPTC metadata requires review");
    }
}
