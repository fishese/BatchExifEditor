package cc.fishese.photometadataeditor;

/** Escapes one XML text value to ASCII; not an XMP merger or writer. */
final class AsciiXmlText {
    static String encode(String text) {
        if (text == null) throw new IllegalArgumentException("Missing XML text");
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < text.length();) {
            int code = text.codePointAt(i); i += Character.charCount(code);
            if (!(code == 9 || code == 10 || code == 13 || code >= 0x20 && code <= 0xd7ff || code >= 0xe000 && code <= 0xfffd || code >= 0x10000 && code <= 0x10ffff)) throw new IllegalArgumentException("Text contains a character forbidden in XML");
            if (code == '&') out.append("&amp;");
            else if (code == '<') out.append("&lt;");
            else if (code == '>') out.append("&gt;");
            else if (code == '"') out.append("&quot;");
            else if (code == '\'') out.append("&apos;");
            else if (code == 13 || code > 0x7e) out.append("&#x").append(Integer.toHexString(code).toUpperCase(java.util.Locale.ROOT)).append(';');
            else out.append((char) code);
        }
        return out.toString();
    }
}
