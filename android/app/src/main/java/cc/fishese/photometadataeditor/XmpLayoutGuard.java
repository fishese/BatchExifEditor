package cc.fishese.photometadataeditor;

import java.io.BufferedInputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

/** Header-only safety screen. It does not prove there is no metadata after SOS. */
final class XmpLayoutGuard {
    private static final byte[] EXIF = new byte[]{'E','x','i','f',0,0};
    private static final byte[] XMP = "http://ns.adobe.com/xap/1.0/\0".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] EXT = "http://ns.adobe.com/xmp/extension/\0".getBytes(StandardCharsets.US_ASCII);
    private static boolean starts(byte[] data, byte[] prefix) {
        if (data.length < prefix.length) return false;
        for (int i=0; i<prefix.length; i++) if (data[i] != prefix[i]) return false;
        return true;
    }
    private static long integer(byte[] data, int position, int length, boolean little) throws Exception {
        if (position < 0 || length < 0 || position + length > data.length) throw new Exception("Truncated TIFF");
        long value=0;
        for (int i=0; i<length; i++) { int at = little ? position + length - 1 - i : position + i; value=(value<<8) | (data[at] & 255); }
        return value;
    }
    private static boolean containsTag700(byte[] data) throws Exception {
        int base=6;
        if (data.length < base+8) throw new Exception("Truncated TIFF");
        boolean little = data[base] == 'I' && data[base+1] == 'I';
        boolean big = data[base] == 'M' && data[base+1] == 'M';
        if (!little && !big || integer(data,base+2,2,little) != 42) throw new Exception("Invalid TIFF");
        long offset = integer(data,base+4,4,little);
        if (offset > data.length-base-2L) throw new Exception("Invalid IFD offset");
        int position = base + (int)offset, count = (int)integer(data,position,2,little);
        if ((long)position+2L+12L*count+4L > data.length) throw new Exception("Truncated IFD");
        for (int i=0; i<count; i++) if (integer(data,position+2+12*i,2,little)==700) return true;
        return false;
    }
    static String inspect(InputStream source) {
        try {
            InputStream in = new BufferedInputStream(source, 8192);
            if (in.read()!=255 || in.read()!=216) return "needs review";
            int exifCount=0, xmpCount=0;
            while (true) {
                if (in.read()!=255) return "needs review";
                int marker; do { marker=in.read(); } while (marker==255);
                if (marker<0 || marker==0 || marker==216 || marker==217) return "needs review";
                if (marker==218) return "header checked";
                int hi=in.read(), lo=in.read(); if (hi<0 || lo<0) return "needs review";
                int length=(hi<<8)|lo; if (length<2) return "needs review";
                byte[] payload=new byte[length-2]; int read=0;
                while (read<payload.length) { int n=in.read(payload,read,payload.length-read); if (n<=0) return "needs review"; read+=n; }
                if (marker==225 && starts(payload, EXIF)) { if (++exifCount>1 || containsTag700(payload)) return "needs review"; }
                if (marker==225 && starts(payload, XMP)) {
                    if (++xmpCount>1) return "needs review";
                    // An APP1 XMP segment with no XML is not the same as no
                    // XMP segment. ExifInterface can expose an empty segment
                    // as absent, so reject it before the semantic comparison.
                    int begin = XMP.length, end = payload.length;
                    if (end - begin >= 3 && (payload[begin] & 255) == 0xef && (payload[begin+1] & 255) == 0xbb && (payload[begin+2] & 255) == 0xbf) begin += 3;
                    if (end > begin && payload[end-1] == 0) end--;
                    if (begin == end) return "needs review";
                }
                if (marker==225 && starts(payload, EXT)) return "needs review";
            }
        } catch (Exception e) { return "needs review"; }
    }
}
