package cc.fishese.photometadataeditor;

import android.util.Xml;
import java.io.StringReader;
import java.util.HashMap;
import java.util.Map;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.ResolverStyle;
import org.xmlpull.v1.XmlPullParser;

/** Detection only; even complete embedded fields still need reconciliation. */
final class ProvenanceReader {
    private static final String PME = "https://fishese.cc/ns/photo-metadata-editor/1.0/";
    static final class Result {
        final String state, baseline, subseconds, originalOffset, originalFileName, initialJobId, lastAppliedJobId, lastAppliedZone, lastAppliedOffset;
        Result(String state, String baseline) { this(state, baseline, null, null, null, null, null, null, null); }
        Result(String state, String baseline, String subseconds, String originalOffset, String originalFileName, String initialJobId, String lastAppliedJobId, String lastAppliedZone, String lastAppliedOffset) {
            this.state = state; this.baseline = baseline; this.subseconds = subseconds; this.originalOffset = originalOffset;
            this.originalFileName = originalFileName; this.initialJobId = initialJobId; this.lastAppliedJobId = lastAppliedJobId;
            this.lastAppliedZone = lastAppliedZone; this.lastAppliedOffset = lastAppliedOffset;
        }
    }
    private static void put(Map<String,String> values, String name, String value) throws Exception {
        if (values.containsKey(name)) throw new Exception("Duplicate property");
        values.put(name, value);
    }
    static Result inspect(String packet) {
        if (packet == null || packet.isEmpty()) return new Result("not found", null);
        if (packet.length() > 1_000_000 || packet.contains("<!DOCTYPE")) return new Result("invalid", null);
        try {
            XmlPullParser p = Xml.newPullParser();
            p.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, true);
            p.setInput(new StringReader(packet));
            Map<String,String> values = new HashMap<>();
            int event;
            while ((event = p.nextToken()) != XmlPullParser.END_DOCUMENT) {
                if (event == XmlPullParser.DOCDECL) throw new Exception("Unsupported XML declaration");
                if (event == XmlPullParser.ENTITY_REF) {
                    String entity = p.getName();
                    if (entity == null || !(entity.matches("amp|lt|gt|apos|quot") || entity.matches("#[0-9]+|#x[0-9A-Fa-f]+"))) throw new Exception("Unsupported entity");
                }
                if (event != XmlPullParser.START_TAG) continue;
                for (int i = 0; i < p.getAttributeCount(); i++) if (PME.equals(p.getAttributeNamespace(i))) put(values, p.getAttributeName(i), p.getAttributeValue(i));
                if (PME.equals(p.getNamespace())) { String key = p.getName(); put(values, key, p.nextText()); }
            }
            if (values.isEmpty()) return new Result("not found", null);
            String time = values.get("originalCaptureTime"), state = values.get("originalCaptureTimeStatus");
            String subseconds = values.get("originalSubseconds"), offset = values.get("originalOffsetTime");
            boolean timeValid = "missing".equals(state) ? time == null || time.isEmpty() : "present".equals(state) && validTime(time);
            if ((subseconds != null && !subseconds.matches("[0-9]{1,9}")) || (offset != null && !validOffset(offset))) return new Result("invalid", null);
            if ("missing".equals(state) && subseconds != null) return new Result("invalid", null);
            if ("present".equals(state) && timeValid && time.length() > 19 && subseconds != null && !time.substring(20).equals(subseconds)) return new Result("invalid", null);
            if (!"1".equals(values.get("provenanceVersion")) || !timeValid || empty(values.get("originalFileName")) || empty(values.get("initialJobId")) || empty(values.get("lastAppliedJobId"))) return new Result("invalid", null);
            String zone = values.get("lastAppliedZone"), appliedOffset = values.get("lastAppliedOffsetTime");
            String offsetStatus = values.get("originalOffsetTimeStatus"), subsecondsStatus = values.get("originalSubsecondsStatus");
            boolean extended = zone != null || appliedOffset != null || offsetStatus != null || subsecondsStatus != null;
            if (extended) {
                if (empty(zone) || appliedOffset == null || !validOffset(appliedOffset) || !("present".equals(offsetStatus) && offset != null || "missing".equals(offsetStatus) && offset == null) || !("present".equals(subsecondsStatus) && subseconds != null || "missing".equals(subsecondsStatus) && subseconds == null)) return new Result("invalid", null);
                try { java.time.ZoneId.of(zone); } catch (Exception e) { return new Result("invalid", null); }
            }
            return new Result("detected", time, subseconds, offset, values.get("originalFileName"), values.get("initialJobId"), values.get("lastAppliedJobId"), zone, appliedOffset);
        } catch (Exception e) { return new Result("invalid", null); }
    }
    private static boolean validTime(String time) {
        if (time == null || !time.matches("[0-9]{4}:[0-9]{2}:[0-9]{2} [0-9]{2}:[0-9]{2}:[0-9]{2}(\\.[0-9]{1,9})?")) return false;
        try { return LocalDateTime.parse(time.substring(0, 19), DateTimeFormatter.ofPattern("uuuu:MM:dd HH:mm:ss").withResolverStyle(ResolverStyle.STRICT)).getYear() > 0; }
        catch (Exception e) { return false; }
    }
    private static boolean validOffset(String offset) {
        if (!offset.matches("[+-][0-9]{2}:[0-9]{2}")) return false;
        int hours = Integer.parseInt(offset.substring(1, 3)), minutes = Integer.parseInt(offset.substring(4, 6));
        return hours <= 14 && minutes < 60 && (hours != 14 || minutes == 0);
    }
    private static boolean empty(String value) { return value == null || value.isEmpty(); }
}
