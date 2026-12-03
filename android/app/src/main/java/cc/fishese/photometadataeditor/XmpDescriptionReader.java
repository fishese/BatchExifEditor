package cc.fishese.photometadataeditor;

import android.util.Xml;
import java.io.StringReader;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import org.xmlpull.v1.XmlPullParser;

/** Read-only, conservative XMP description preview; not a metadata inventory. */
final class XmpDescriptionReader {
    private static final String DC = "http://purl.org/dc/elements/1.1/";
    private static final String RDF = "http://www.w3.org/1999/02/22-rdf-syntax-ns#";
    private static final String XML = "http://www.w3.org/XML/1998/namespace";
    static final class Result {
        final String state, value; final int alternatives;
        Result(String state, String value, int alternatives) { this.state = state; this.value = value; this.alternatives = alternatives; }
    }
    private static Result review() { return new Result("needs review", null, 0); }
    // ExifInterface's String conversion may replace non-ASCII packet bytes.
    // Decode the raw UTF-8 packet strictly; unsupported encodings need review.
    static String decode(byte[] bytes) throws IOException {
        if (bytes == null) return null;
        if (bytes.length > 4_000_000) throw new IOException("XMP packet too large");
        int offset = bytes.length >= 3 && (bytes[0] & 255) == 0xef && (bytes[1] & 255) == 0xbb && (bytes[2] & 255) == 0xbf ? 3 : 0;
        // Some cameras terminate the XMP packet with a single C-string NUL.
        // It is outside the XML document; interior or repeated NULs remain
        // invalid and are rejected by the XML scalar guard before parsing.
        int end = bytes.length > offset && bytes[bytes.length - 1] == 0 ? bytes.length - 1 : bytes.length;
        if (end == offset) throw new IOException("Empty XMP packet requires review");
        try { return StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes, offset, end - offset)).toString(); }
        catch (java.nio.charset.CharacterCodingException invalid) { throw new IOException("Unsupported XMP encoding", invalid); }
    }
    static Result inspect(String packet, String layout) {
        if (!"header checked".equals(layout)) return review();
        if (packet == null || packet.isEmpty()) return new Result("not found", null, 0);
        if (packet.length() > 1_000_000 || packet.contains("<!DOCTYPE")) return review();
        try {
            XmlScalarReferences.requireValid(packet);
            XmlPullParser parser = Xml.newPullParser();
            parser.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, true);
            parser.setInput(new StringReader(packet));
            boolean seen = false, alt = false; int descriptionDepth = -1, altDepth = -1, itemDepth = -1;
            String language = null, defaultText = null; StringBuilder content = null;
            Set<String> languages = new HashSet<>();
            String[] namespaces = new String[129], names = new String[129];
            int event;
            while ((event = parser.nextToken()) != XmlPullParser.END_DOCUMENT) {
                if (event == XmlPullParser.DOCDECL) return review();
                if (event == XmlPullParser.ENTITY_REF) {
                    String entity = parser.getName();
                    if (entity == null || !(entity.matches("amp|lt|gt|apos|quot") || entity.matches("#[0-9]+|#x[0-9A-Fa-f]+"))) return review();
                }
                if (event == XmlPullParser.START_TAG) {
                    for (int i = 0; i < parser.getAttributeCount(); i++) if (DC.equals(parser.getAttributeNamespace(i)) && "description".equals(parser.getAttributeName(i))) return review();
                    int depth = parser.getDepth(); if (depth > 128) return review();
                    String ns = parser.getNamespace(), tag = parser.getName();
                    namespaces[depth] = ns; names[depth] = tag;
                    if (descriptionDepth < 0 && DC.equals(ns) && "description".equals(tag)) {
                        if (seen || parser.getAttributeCount() != 0 || depth < 3 || !RDF.equals(namespaces[depth - 1]) || !"Description".equals(names[depth - 1]) || !RDF.equals(namespaces[depth - 2]) || !"RDF".equals(names[depth - 2])) return review();
                        seen = true; descriptionDepth = depth;
                    } else if (descriptionDepth >= 0) {
                        if (depth == descriptionDepth + 1 && RDF.equals(ns) && "Alt".equals(tag) && !alt && parser.getAttributeCount() == 0) {
                            alt = true; altDepth = depth;
                        } else if (altDepth >= 0 && depth == altDepth + 1 && RDF.equals(ns) && "li".equals(tag) && parser.getAttributeCount() == 1 && XML.equals(parser.getAttributeNamespace(0)) && "lang".equals(parser.getAttributeName(0))) {
                            language = parser.getAttributeValue(0).toLowerCase(Locale.ROOT);
                            if (!language.matches("[a-z0-9]{1,8}(?:-[a-z0-9]{1,8})*") || !languages.add(language)) return review();
                            itemDepth = depth; content = new StringBuilder();
                        } else return review();
                    }
                } else if (event == XmlPullParser.END_TAG) {
                    int depth = parser.getDepth();
                    if (itemDepth == depth) { if ("x-default".equals(language)) defaultText = content.toString(); itemDepth = -1; content = null; language = null; }
                    else if (altDepth == depth) altDepth = -1;
                    else if (descriptionDepth == depth) descriptionDepth = -1;
                } else if (descriptionDepth >= 0 && (event == XmlPullParser.TEXT || event == XmlPullParser.CDSECT || event == XmlPullParser.IGNORABLE_WHITESPACE || event == XmlPullParser.ENTITY_REF)) {
                    String value = parser.getText(); if (value == null) return review();
                    if (itemDepth >= 0) { if (value.length() > 100_000 - content.length()) return review(); content.append(value); }
                    else if (!value.trim().isEmpty()) return review();
                }
            }
            if (!seen) return new Result("not found", null, 0);
            if (descriptionDepth >= 0 || !alt || languages.isEmpty()) return review();
            return defaultText == null ? new Result("no default text", null, languages.size()) : new Result("reported", defaultText, languages.size());
        } catch (Exception invalid) { return review(); }
    }
}
