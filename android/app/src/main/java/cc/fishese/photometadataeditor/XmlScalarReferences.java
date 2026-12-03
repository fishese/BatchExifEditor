package cc.fishese.photometadataeditor;

import java.io.IOException;

/** XML 1.0 numeric-reference guard, independent of permissive Android XML readers. */
final class XmlScalarReferences {
    private static final class Reference {
        final int value, end;
        Reference(int value, int end) { this.value = value; this.end = end; }
    }
    private static boolean scalar(int value) {
        return value == 9 || value == 10 || value == 13 || value >= 0x20 && value <= 0xd7ff
            || value >= 0xe000 && value <= 0xfffd || value >= 0x10000 && value <= 0x10ffff;
    }
    private static Reference reference(String xml, int start) throws IOException {
        if (!xml.startsWith("&#", start)) throw new IOException("Missing XML numeric reference");
        int position = start + 2, radix = 10;
        if (position < xml.length() && xml.charAt(position) == 'x') { radix = 16; position++; }
        int value = 0, digits = 0;
        while (position < xml.length() && xml.charAt(position) != ';') {
            char c = xml.charAt(position++);
            int digit = c >= '0' && c <= '9' ? c - '0' : radix == 16 && c >= 'a' && c <= 'f' ? c - 'a' + 10
                : radix == 16 && c >= 'A' && c <= 'F' ? c - 'A' + 10 : -1;
            if (digit < 0 || digit >= radix || value > (0x10ffff - digit) / radix)
                throw new IOException("Invalid XML numeric reference");
            value = value * radix + digit; digits++;
        }
        if (digits == 0 || position >= xml.length()) throw new IOException("Unterminated XML numeric reference");
        return new Reference(value, position + 1);
    }
    static void requireValid(String xml) throws IOException { scan(xml, false); }

    // Android's ASCII Transformer can emit one numeric reference per UTF-16 code
    // unit. Repair only its adjacent high/low pair in actual reference context.
    // Input XML is never repaired: even a paired surrogate reference is invalid.
    static String fromSerializer(String xml) throws IOException { return scan(xml, true); }

    private static String scan(String xml, boolean repairSerializer) throws IOException {
        StringBuilder result = new StringBuilder(xml.length());
        for (int position = 0; position < xml.length();) {
            String terminator = xml.startsWith("<!--", position) ? "-->" : xml.startsWith("<![CDATA[", position) ? "]]>"
                : xml.startsWith("<?", position) ? "?>" : null;
            if (terminator != null) {
                int end = xml.indexOf(terminator, position + (terminator.equals("-->") ? 4 : terminator.equals("]]>") ? 9 : 2));
                if (end < 0) throw new IOException("Unterminated XML literal section");
                end += terminator.length();
                // References are literal in comments, CDATA and PIs. Preserve
                // them exactly, including text resembling an invalid reference.
                while (position < end) {
                    int code = xml.codePointAt(position);
                    if (!scalar(code)) throw new IOException("Invalid XML scalar character");
                    result.appendCodePoint(code); position += Character.charCount(code);
                }
            } else if (xml.startsWith("&#", position)) {
                Reference first = reference(xml, position);
                if (first.value >= 0xd800 && first.value <= 0xdbff && repairSerializer) {
                    Reference second = reference(xml, first.end);
                    if (second.value < 0xdc00 || second.value > 0xdfff) throw new IOException("Unpaired XML surrogate reference");
                    int code = Character.toCodePoint((char) first.value, (char) second.value);
                    result.append("&#").append(code).append(';'); position = second.end;
                } else {
                    if (!scalar(first.value)) throw new IOException("Invalid XML scalar reference");
                    result.append(xml, position, first.end); position = first.end;
                }
            } else {
                int code = xml.codePointAt(position);
                if (!scalar(code)) throw new IOException("Invalid XML scalar character");
                result.appendCodePoint(code); position += Character.charCount(code);
            }
        }
        return result.toString();
    }
}
