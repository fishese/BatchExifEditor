package cc.fishese.pme.spike;

import androidx.exifinterface.media.ExifInterface;
import java.io.File;
import java.io.StringReader;
import java.io.StringWriter;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.TimeZone;
import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.transform.OutputKeys;
import javax.xml.transform.TransformerFactory;
import javax.xml.transform.dom.DOMSource;
import javax.xml.transform.stream.StreamResult;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.xml.sax.InputSource;

/** Test copies only; this is not a production metadata writer. */
final class RerunSpike {
  private static final String PME = "https://fishese.cc/ns/photo-metadata-editor/1.0/";
  private static final String RDF = "http://www.w3.org/1999/02/22-rdf-syntax-ns#";
  private static final String EMPTY = "<x:xmpmeta xmlns:x=\"adobe:ns:meta/\"><rdf:RDF xmlns:rdf=\"" + RDF + "\"><rdf:Description rdf:about=\"\"/></rdf:RDF></x:xmpmeta>";
  private static SimpleDateFormat format() {
    SimpleDateFormat f = new SimpleDateFormat("yyyy:MM:dd HH:mm:ss", Locale.US);
    f.setTimeZone(TimeZone.getTimeZone("UTC")); f.setLenient(false); return f;
  }
  private static Document parse(String text) throws Exception {
    // XML's DOCTYPE keyword is case-sensitive. Reject it before the Android
    // parser sees it; Android does not expose Xerces' disallow-doctype feature.
    if (text.contains("<!DOCTYPE")) throw new Exception("DTD is not supported");
    DocumentBuilderFactory f = DocumentBuilderFactory.newInstance(); f.setNamespaceAware(true);
    f.setExpandEntityReferences(false);
    javax.xml.parsers.DocumentBuilder builder = f.newDocumentBuilder();
    builder.setEntityResolver((publicId, systemId) -> { throw new org.xml.sax.SAXException("External entities are forbidden"); });
    return builder.parse(new InputSource(new StringReader(text)));
  }
  private static String serialize(Document doc) throws Exception {
    TransformerFactory f = TransformerFactory.newInstance(); f.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
    StringWriter out = new StringWriter();
    javax.xml.transform.Transformer t = f.newTransformer(); t.setOutputProperty(OutputKeys.OMIT_XML_DECLARATION, "yes");
    t.transform(new DOMSource(doc), new StreamResult(out)); return out.toString();
  }
  private static void put(Element e, String name, String value) { e.setAttributeNS(PME, "pme:" + name, value); }
  private static void edit(File file, int seconds) throws Exception {
    ExifInterface exif = new ExifInterface(file.getAbsolutePath());
    String packet = exif.getAttribute(ExifInterface.TAG_XMP);
    Document doc = parse(packet == null ? EMPTY : packet);
    if (doc.getElementsByTagNameNS(RDF, "Description").getLength() != 1 || doc.getElementsByTagNameNS(PME, "originalCaptureTime").getLength() != 0) throw new Exception("Unsupported XMP layout");
    Element e = (Element) doc.getElementsByTagNameNS(RDF, "Description").item(0);
    String baseline = e.getAttributeNS(PME, "originalCaptureTime");
    if (baseline.isEmpty()) {
      if (e.hasAttributeNS(PME, "provenanceVersion")) throw new Exception("Incomplete provenance");
      baseline = exif.getAttribute(ExifInterface.TAG_DATETIME_ORIGINAL);
      if (baseline == null) throw new Exception("Missing capture time");
      e.setAttributeNS("http://www.w3.org/2000/xmlns/", "xmlns:pme", PME);
      put(e, "provenanceVersion", "1"); put(e, "originalCaptureTime", baseline);
      put(e, "originalCaptureTimeStatus", "present"); put(e, "originalFileName", "input.jpg"); put(e, "initialJobId", "spike-first");
    } else if (!"1".equals(e.getAttributeNS(PME, "provenanceVersion"))) throw new Exception("Unsupported provenance");
    Date original = format().parse(baseline);
    String target = format().format(new Date(original.getTime() - seconds * 1000L));
    if (target.equals(exif.getAttribute(ExifInterface.TAG_DATETIME_ORIGINAL)) && !e.getAttributeNS(PME, "lastAppliedJobId").isEmpty()) return;
    put(e, "lastAppliedJobId", "spike-" + seconds);
    exif.setAttribute(ExifInterface.TAG_DATETIME_ORIGINAL, target);
    exif.setAttribute(ExifInterface.TAG_XMP, serialize(doc)); exif.saveAttributes();
  }
  static String run(File directory) throws Exception {
    File input = new File(directory, "input.jpg"), first = new File(directory, "first.jpg"), repeat = new File(directory, "repeat.jpg"), redo = new File(directory, "redo.jpg");
    Files.copy(input.toPath(), first.toPath(), StandardCopyOption.REPLACE_EXISTING); edit(first, 60);
    Files.copy(first.toPath(), repeat.toPath(), StandardCopyOption.REPLACE_EXISTING); edit(repeat, 60);
    Files.copy(repeat.toPath(), redo.toPath(), StandardCopyOption.REPLACE_EXISTING); edit(redo, 120);
    String original = new ExifInterface(input.getAbsolutePath()).getAttribute(ExifInterface.TAG_DATETIME_ORIGINAL);
    String last = new ExifInterface(redo.getAbsolutePath()).getAttribute(ExifInterface.TAG_DATETIME_ORIGINAL);
    boolean redoOk = format().format(new Date(format().parse(original).getTime() - 120000L)).equals(last);
    boolean noOp = java.util.Arrays.equals(Files.readAllBytes(first.toPath()), Files.readAllBytes(repeat.toPath()));
    return "noOp=" + noOp + " redo=" + redoOk;
  }
}
