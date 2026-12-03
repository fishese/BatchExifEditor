package cc.fishese.photometadataeditor;

import java.io.IOException;
import java.io.StringReader;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilder;
import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.transform.OutputKeys;
import javax.xml.transform.Transformer;
import javax.xml.transform.TransformerFactory;
import javax.xml.transform.dom.DOMSource;
import javax.xml.transform.stream.StreamResult;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.NamedNodeMap;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;
import org.xml.sax.InputSource;

/** Unconnected XMP draft only. It does not read, write or authorize JPEGs. */
final class XmpDescriptionDraft {
    private static final String DC = "http://purl.org/dc/elements/1.1/", RDF = "http://www.w3.org/1999/02/22-rdf-syntax-ns#", XML = "http://www.w3.org/XML/1998/namespace", XMLNS = "http://www.w3.org/2000/xmlns/";
    private static final String PME = "https://fishese.cc/ns/photo-metadata-editor/1.0/";
    private static final String EMPTY = "<x:xmpmeta xmlns:x='adobe:ns:meta/' xmlns:rdf='" + RDF + "'><rdf:RDF><rdf:Description rdf:about=''/></rdf:RDF></x:xmpmeta>";
    static final class Result {
        final boolean unchanged; final String packet;
        Result(boolean unchanged, String packet) { this.unchanged = unchanged; this.packet = packet; }
    }
    private static void require(boolean condition, String message) throws IOException { if (!condition) throw new IOException(message); }
    private static Document parse(String packet) throws Exception {
        require(packet.length() <= 1_000_000 && !packet.contains("<!DOCTYPE"), "Unsupported XML");
        XmlScalarReferences.requireValid(packet);
        DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance(); factory.setNamespaceAware(true); factory.setExpandEntityReferences(false);
        DocumentBuilder builder = factory.newDocumentBuilder();
        builder.setEntityResolver((publicId, systemId) -> { throw new org.xml.sax.SAXException("External entities forbidden"); });
        return builder.parse(new InputSource(new StringReader(packet)));
    }
    static void requireNoAlternateDescription(String packet) throws Exception {
        if (packet == null || packet.isEmpty()) return;
        Document doc = parse(packet);
        String tiff = "http://ns.adobe.com/tiff/1.0/";
        require(doc.getElementsByTagNameNS(tiff, "ImageDescription").getLength() == 0, "Alternate XMP description requires review");
        NodeList elements = doc.getElementsByTagName("*");
        for (int i = 0; i < elements.getLength(); i++) {
            require(!((Element) elements.item(i)).hasAttributeNS(tiff, "ImageDescription"), "Alternate XMP description requires review");
        }
    }
    static void requireNoAlternateCaptureTime(String packet) throws Exception {
        requireNoAlternateCaptureTime(packet, false);
    }
    static void requireNoAlternateCaptureTime(String packet, boolean allowProvenance) throws Exception {
        if (packet == null || packet.isEmpty()) return;
        Document doc = parse(packet);
        String[] namespaces = {"http://ns.adobe.com/exif/1.0/", "http://ns.adobe.com/xap/1.0/",
            "http://ns.adobe.com/photoshop/1.0/", "http://ns.adobe.com/tiff/1.0/"};
        String[][] names = {{"DateTimeOriginal", "DateTimeDigitized"}, {"CreateDate"}, {"DateCreated"}, {"DateTime"}};
        NodeList elements = doc.getElementsByTagName("*");
        for (int i = 0; i < elements.getLength(); i++) {
            Element element = (Element) elements.item(i);
            require(allowProvenance || !PME.equals(element.getNamespaceURI()), "Existing provenance requires review");
            NamedNodeMap attributes = element.getAttributes();
            for (int j = 0; j < attributes.getLength(); j++)
                require(allowProvenance || !PME.equals(attributes.item(j).getNamespaceURI()), "Existing provenance requires review");
            for (int j = 0; j < namespaces.length; j++) for (String name : names[j])
                require(!tag(element, namespaces[j], name) && !element.hasAttributeNS(namespaces[j], name), "Alternate capture time requires review");
        }
    }
    static void requireNoAlternateLocation(String packet) throws Exception {
        if (packet == null || packet.isEmpty()) return;
        Document doc = parse(packet);
        NodeList elements = doc.getElementsByTagName("*");
        for (int i = 0; i < elements.getLength(); i++) {
            Element element = (Element) elements.item(i);
            require(!alternateLocation(element.getNamespaceURI(), element.getLocalName()), "Alternate location requires review");
            NamedNodeMap attributes = element.getAttributes();
            for (int j = 0; j < attributes.getLength(); j++) {
                Node attribute = attributes.item(j);
                require(!alternateLocation(attribute.getNamespaceURI(), attribute.getLocalName()), "Alternate location requires review");
            }
        }
    }
    private static boolean alternateLocation(String namespace, String name) {
        if ("http://ns.adobe.com/exif/1.0/".equals(namespace) && name != null && name.startsWith("GPS")) {
            // Old-fix altitude, time, datum, destination and quality fields cannot
            // be validated against replacement coordinates. Match expanded XML
            // names, including future GPS properties, rather than a prefix.
            // Version and recorded camera direction are deliberately preserved.
            return !name.equals("GPSVersionID") && !name.equals("GPSImgDirection") && !name.equals("GPSImgDirectionRef");
        }
        if ("http://iptc.org/std/Iptc4xmpCore/1.0/xmlns/".equals(namespace))
            return "Location".equals(name) || "CountryCode".equals(name);
        if ("http://iptc.org/std/Iptc4xmpExt/2008-02-29/".equals(namespace))
            return "LocationShown".equals(name) || "LocationCreated".equals(name);
        return "http://ns.adobe.com/photoshop/1.0/".equals(namespace)
            && ("City".equals(name) || "State".equals(name) || "Country".equals(name));
    }
    private static String serialize(Document doc) throws Exception {
        TransformerFactory factory = TransformerFactory.newInstance(); factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
        Transformer transformer = factory.newTransformer(); transformer.setOutputProperty(OutputKeys.OMIT_XML_DECLARATION, "yes"); transformer.setOutputProperty(OutputKeys.ENCODING, "US-ASCII");
        java.io.ByteArrayOutputStream result = new java.io.ByteArrayOutputStream(); transformer.transform(new DOMSource(doc), new StreamResult(result));
        byte[] encoded = result.toByteArray(); require(encoded.length <= 1_000_000, "Serialized XMP too large");
        for (byte value : encoded) require((value & 0x80) == 0, "Serializer did not produce ASCII");
        String packet = XmlScalarReferences.fromSerializer(new String(encoded, java.nio.charset.StandardCharsets.US_ASCII));
        XmlScalarReferences.requireValid(packet);
        return packet;
    }
    private static void noUnexpectedAttributes(Element element, boolean language) throws IOException {
        NamedNodeMap attrs = element.getAttributes(); int languages = 0;
        for (int i = 0; i < attrs.getLength(); i++) {
            Node attr = attrs.item(i); if (XMLNS.equals(attr.getNamespaceURI())) continue;
            if (language && XML.equals(attr.getNamespaceURI()) && "lang".equals(attr.getLocalName())) { languages++; continue; }
            throw new IOException("Unsupported XMP description attribute");
        }
        require(!language || languages == 1, "Missing language");
    }
    private static List<Element> elements(Element parent) throws IOException {
        List<Element> result = new ArrayList<>(); NodeList nodes = parent.getChildNodes();
        for (int i = 0; i < nodes.getLength(); i++) {
            Node child = nodes.item(i);
            if (child.getNodeType() == Node.ELEMENT_NODE) result.add((Element) child);
            else if (child.getNodeType() != Node.TEXT_NODE || !child.getNodeValue().trim().isEmpty()) throw new IOException("Unsupported XMP description structure");
        }
        return result;
    }
    private static boolean tag(Element e, String ns, String local) { return ns.equals(e.getNamespaceURI()) && local.equals(e.getLocalName()); }
    private static Map<String, String> values(Element description) throws IOException {
        Map<String, String> result = new LinkedHashMap<>();
        if (description == null) return result;
        noUnexpectedAttributes(description, false); List<Element> outer = elements(description);
        require(outer.size() == 1 && tag(outer.get(0), RDF, "Alt"), "Unsupported XMP description");
        Element alt = outer.get(0); noUnexpectedAttributes(alt, false);
        for (Element li : elements(alt)) {
            require(tag(li, RDF, "li"), "Unsupported language entry"); noUnexpectedAttributes(li, true);
            String lang = li.getAttributeNS(XML, "lang").toLowerCase(Locale.ROOT);
            require(lang.matches("[a-z0-9]{1,8}(?:-[a-z0-9]{1,8})*") && !result.containsKey(lang), "Duplicate or invalid language");
            NodeList children = li.getChildNodes(); StringBuilder text = new StringBuilder();
            for (int i = 0; i < children.getLength(); i++) {
                Node child = children.item(i); require(child.getNodeType() == Node.TEXT_NODE || child.getNodeType() == Node.CDATA_SECTION_NODE, "Structured description unsupported");
                text.append(child.getNodeValue()); require(text.length() <= 100_000, "Description too large");
            }
            result.put(lang, text.toString());
        }
        require(!result.isEmpty(), "Empty language alternatives"); return result;
    }
    private static Element rdfDescription(Document doc) throws IOException {
        NodeList descriptions = doc.getElementsByTagNameNS(RDF, "Description");
        require(descriptions.getLength() > 0, "Missing RDF description");
        Element result = (Element) descriptions.item(0); Node parent = result.getParentNode();
        require(parent instanceof Element && tag((Element) parent, RDF, "RDF"), "Unsupported RDF structure");
        // Multiple top-level descriptions are supported only when each names the
        // same empty RDF subject. Nested or differently identified subjects remain
        // ambiguous; the full packet is still compared after a draft is written.
        if (descriptions.getLength() > 1) {
            for (int i = 0; i < descriptions.getLength(); i++) {
                Element item = (Element) descriptions.item(i);
                require(item.getParentNode() == parent && item.hasAttributeNS(RDF, "about")
                    && item.getAttributeNS(RDF, "about").isEmpty()
                    && !item.hasAttributeNS(RDF, "ID") && !item.hasAttributeNS(RDF, "nodeID"), "Ambiguous RDF descriptions");
            }
        }
        NodeList matches = doc.getElementsByTagNameNS(DC, "description");
        require(matches.getLength() <= 1, "Multiple descriptions");
        if (matches.getLength() == 1) {
            Node owner = matches.item(0).getParentNode();
            require(owner instanceof Element && tag((Element) owner, RDF, "Description") && owner.getParentNode() == parent, "Nested description unsupported");
            result = (Element) owner;
        }
        NodeList all = doc.getElementsByTagName("*");
        for (int i = 0; i < all.getLength(); i++) {
            Element e = (Element) all.item(i); require(!e.hasAttributeNS(DC, "description"), "Attribute description unsupported");
            if (descriptions.getLength() > 1) require(!e.hasAttributeNS(XML, "base"), "RDF base requires review");
        }
        return result;
    }
    private static Element target(Document doc, Element rdf) throws IOException {
        NodeList matches = doc.getElementsByTagNameNS(DC, "description");
        require(matches.getLength() <= 1, "Multiple descriptions");
        if (matches.getLength() == 0) return null;
        Element description = (Element) matches.item(0); require(description.getParentNode() == rdf, "Nested description unsupported"); return description;
    }
    // Adobe permits the UTF-8 packet begin marker to be empty. AndroidX writes
    // XMP via ASCII, so remove only the standard wrapper's U+FEFF; never alter
    // arbitrary processing instructions or other wrapper attributes.
    private static void normalizePacketBegin(Document doc) throws IOException {
        NodeList children = doc.getChildNodes(); int normalized = 0;
        for (int i = 0; i < children.getLength(); i++) {
            Node node = children.item(i);
            if (node.getNodeType() != Node.PROCESSING_INSTRUCTION_NODE || !"xpacket".equals(node.getNodeName())) continue;
            String data = node.getNodeValue();
            if (data != null && data.indexOf('\ufeff') >= 0) {
                require(++normalized == 1 && data.matches("\\s*begin\\s*=\\s*(['\"])\\uFEFF\\1\\s+id\\s*=\\s*(['\"])W5M0MpCehiHzreSzNTczkc9d\\2\\s*"), "Unsupported XMP packet wrapper");
                int index = data.indexOf('\ufeff'); node.setNodeValue(data.substring(0, index) + data.substring(index + 1));
            }
        }
    }
    // Compare everything outside the deliberately edited description. Including
    // attributes, comments, text and processing instructions is conservative.
    private static void canonical(Node node, StringBuilder out, int depth, int[] count, boolean skipDescription, boolean skipDefault) throws IOException {
        require(depth <= 128 && ++count[0] <= 100_000, "XMP too complex");
        if (node.getNodeType() == Node.ELEMENT_NODE) {
            if (skipDescription && DC.equals(node.getNamespaceURI()) && "description".equals(node.getLocalName())) return;
            if (skipDefault && RDF.equals(node.getNamespaceURI()) && "li".equals(node.getLocalName()) && "x-default".equalsIgnoreCase(((Element) node).getAttributeNS(XML, "lang"))) return;
        }
        append(out, Short.toString(node.getNodeType())); append(out, node.getNodeName()); append(out, node.getNamespaceURI()); append(out, node.getNodeValue());
        NamedNodeMap attrs = node.getAttributes(); List<String> parts = new ArrayList<>();
        if (attrs != null) for (int i = 0; i < attrs.getLength(); i++) {
            Node attr = attrs.item(i); StringBuilder part = new StringBuilder(); append(part, attr.getNodeName()); append(part, attr.getNamespaceURI()); append(part, attr.getNodeValue()); parts.add(part.toString());
        }
        Collections.sort(parts); append(out, Integer.toString(parts.size())); for (String part : parts) append(out, part);
        NodeList children = node.getChildNodes(); for (int i = 0; i < children.getLength(); i++) canonical(children.item(i), out, depth + 1, count, skipDescription, skipDefault);
        append(out, "end");
    }
    private static void append(StringBuilder out, String value) { if (value == null) out.append("-1:"); else out.append(value.length()).append(':').append(value); }
    private static String canonical(Node node, boolean skipDescription, boolean skipDefault) throws IOException { StringBuilder out = new StringBuilder(); canonical(node, out, 0, new int[]{0}, skipDescription, skipDefault); return out.toString(); }
    static String addFirstProvenance(String packet, FirstEditProvenance provenance) throws Exception {
        require(provenance != null, "Missing provenance");
        requireNoAlternateCaptureTime(packet);
        Document doc = parse(packet == null || packet.isEmpty() ? EMPTY : packet);
        appendProvenance(doc, provenance);
        return serialize(doc);
    }
    static String updateProvenance(String packet, FirstEditProvenance previous, FirstEditProvenance next) throws Exception {
        require(packet != null && previous != null && next != null, "Missing prior provenance");
        Document doc = parse(packet);
        removeVerifiedProvenance(doc, previous);
        appendProvenance(doc, next);
        return serialize(doc);
    }
    private static void appendProvenance(Document doc, FirstEditProvenance provenance) throws Exception {
        Element owner = rdfDescription(doc);
        normalizePacketBegin(doc);
        for (Map.Entry<String, String> entry : provenance.values.entrySet()) {
            AsciiXmlText.encode(entry.getValue());
            Element field = doc.createElementNS(PME, "pme:" + entry.getKey());
            field.setAttributeNS(XMLNS, "xmlns:pme", PME);
            field.setTextContent(entry.getValue());
            owner.appendChild(field);
        }
    }
    private static Map<String, String> removeVerifiedProvenance(Document doc, FirstEditProvenance expected) throws Exception {
        Element owner = rdfDescription(doc);
        Map<String, String> found = new LinkedHashMap<>();
        NodeList all = doc.getElementsByTagName("*");
        List<Element> fields = new ArrayList<>();
        for (int i = 0; i < all.getLength(); i++) {
            Element element = (Element) all.item(i);
            NamedNodeMap attrs = element.getAttributes();
            for (int j = 0; j < attrs.getLength(); j++) require(!PME.equals(attrs.item(j).getNamespaceURI()), "Unsupported provenance attribute");
            if (!PME.equals(element.getNamespaceURI())) continue;
            require(element.getParentNode() == owner && !found.containsKey(element.getLocalName()), "Unexpected provenance layout");
            noUnexpectedAttributes(element, false);
            NodeList children = element.getChildNodes();
            for (int j = 0; j < children.getLength(); j++) require(children.item(j).getNodeType() == Node.TEXT_NODE, "Structured provenance unsupported");
            found.put(element.getLocalName(), element.getTextContent());
            fields.add(element);
        }
        if (expected != null) require(found.equals(expected.values), "Provenance readback differs");
        for (Element field : fields) owner.removeChild(field);
        return found;
    }
    static Map<String, String> readProvenance(String packet) throws Exception {
        if (packet == null || packet.isEmpty()) return Collections.emptyMap();
        return Collections.unmodifiableMap(removeVerifiedProvenance(parse(packet), null));
    }
    // Checks a staged packet independently of the draft's serialization. This
    // compares only supported XML semantics, not unknown binary photo data.
    static void verify(String original, String staged, boolean headerChecked, String desired) throws Exception {
        verify(original, staged, headerChecked, desired, null);
    }
    static void verify(String original, String staged, boolean headerChecked, String desired, FirstEditProvenance provenance) throws Exception {
        verify(original, staged, headerChecked, desired, null, provenance);
    }
    static void verify(String original, String staged, boolean headerChecked, String desired, FirstEditProvenance previous, FirstEditProvenance provenance) throws Exception {
        if (desired == null && provenance == null) {
            require(headerChecked && java.util.Objects.equals(original, staged), "XMP changed unexpectedly");
            return;
        }
        require(headerChecked && staged != null && !staged.isEmpty(), "XMP layout requires review");
        if (desired != null) { AsciiXmlText.encode(desired); require(desired.length() <= 100_000, "Description too large"); }
        Document beforeDoc = parse(original == null || original.isEmpty() ? EMPTY : original), afterDoc = parse(staged);
        if (provenance != null) {
            if (previous == null) requireNoAlternateCaptureTime(original);
            else {
                requireNoAlternateCaptureTime(original, true);
                removeVerifiedProvenance(beforeDoc, previous);
            }
            removeVerifiedProvenance(afterDoc, provenance);
        }
        Element beforeRdf = rdfDescription(beforeDoc), afterRdf = rdfDescription(afterDoc);
        Element beforeTarget = target(beforeDoc, beforeRdf), afterTarget = target(afterDoc, afterRdf);
        if (desired == null) {
            normalizePacketBegin(beforeDoc); normalizePacketBegin(afterDoc);
            require(canonical(beforeDoc, false, false).equals(canonical(afterDoc, false, false)), "XMP changed unexpectedly");
            return;
        }
        Map<String, String> before = values(beforeTarget), after = values(afterTarget);
        if (provenance == null && desired.equals(before.get("x-default"))) {
            require(original != null && original.equals(staged), "Unchanged description was rewritten");
            return;
        }
        normalizePacketBegin(beforeDoc); normalizePacketBegin(afterDoc);
        require(desired.equals(after.remove("x-default")), "Description readback differs");
        before.remove("x-default"); require(before.equals(after), "Other language entries changed");
        require(canonical(beforeDoc, true, false).equals(canonical(afterDoc, true, false)), "Unrelated XMP changed");
        if (beforeTarget != null) require(canonical(beforeTarget, false, true).equals(canonical(afterTarget, false, true)), "Other description structure changed");
    }
    static Result draft(String packet, boolean headerChecked, String desired) throws Exception {
        if (desired == null) { require(headerChecked, "XMP layout requires review"); return new Result(true, null); }
        require(headerChecked, "XMP layout requires review"); AsciiXmlText.encode(desired);
        require(desired.length() <= 100_000, "Description too large");
        Document doc = parse(packet == null || packet.isEmpty() ? EMPTY : packet);
        Element rdf = rdfDescription(doc), description = target(doc, rdf); Map<String, String> before = values(description);
        if (desired.equals(before.get("x-default"))) return new Result(true, null);
        normalizePacketBegin(doc);
        String unchanged = canonical(doc, true, false), otherDescription = description == null ? null : canonical(description, false, true);
        if (description == null) {
            description = doc.createElementNS(DC, "dc:description"); Element alt = doc.createElementNS(RDF, "rdf:Alt"); description.appendChild(alt); rdf.appendChild(description);
        }
        Element alt = elements(description).get(0), selected = null;
        for (Element li : elements(alt)) if ("x-default".equalsIgnoreCase(li.getAttributeNS(XML, "lang"))) selected = li;
        if (selected == null) { selected = doc.createElementNS(RDF, "rdf:li"); selected.setAttributeNS(XML, "xml:lang", "x-default"); alt.insertBefore(selected, alt.getFirstChild()); }
        selected.setTextContent(desired);
        String output = serialize(doc); Document reread = parse(output); Element rereadRdf = rdfDescription(reread), rereadTarget = target(reread, rereadRdf);
        Map<String, String> after = values(rereadTarget); require(desired.equals(after.remove("x-default")), "Description readback differs");
        before.remove("x-default"); require(before.equals(after), "Other language entries changed");
        require(unchanged.equals(canonical(reread, true, false)), "Unrelated XMP changed");
        if (otherDescription != null) require(otherDescription.equals(canonical(rereadTarget, false, true)), "Other description structure changed");
        return new Result(false, output);
    }
}
