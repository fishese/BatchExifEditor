package cc.fishese.photometadataeditor;

import org.junit.Test;
import static org.junit.Assert.*;

public class XmpGpsReplacementGuardTest {
    private static final String EXIF = "http://ns.adobe.com/exif/1.0/";
    private static final String CORE = "http://iptc.org/std/Iptc4xmpCore/1.0/xmlns/";
    private static final String HEAD = "<x:xmpmeta xmlns:x='adobe:ns:meta/' xmlns:rdf='http://www.w3.org/1999/02/22-rdf-syntax-ns#'><rdf:RDF>";
    private static final String TAIL = "</rdf:RDF></x:xmpmeta>";

    private static String property(String namespace, String name, String value, boolean attribute) {
        String binding = " xmlns:renamed='" + namespace + "'";
        return HEAD + (attribute
            ? "<rdf:Description rdf:about=''" + binding + " renamed:" + name + "='" + value + "'/>"
            : "<rdf:Description rdf:about=''><renamed:" + name + binding + ">" + value + "</renamed:" + name + "></rdf:Description>") + TAIL;
    }

    @Test public void rejectsOldFixPropertiesInBothElementAndAttributeFormsRegardlessOfPrefix() {
        for (String name : new String[]{"GPSLatitude", "GPSLongitude", "GPSAltitude", "GPSAltitudeRef", "GPSTimeStamp",
                "GPSMapDatum", "GPSDestLatitude", "GPSDestLongitude", "GPSProcessingMethod", "GPSAreaInformation",
                "GPSHPositioningError", "GPSFutureLocationField"}) {
            for (boolean attribute : new boolean[]{false, true}) {
                String packet = property(EXIF, name, "1", attribute);
                assertThrows(name, Exception.class, () -> XmpDescriptionDraft.requireNoAlternateLocation(packet));
            }
        }
    }

    @Test public void rejectsIptcCoreCountryCodeAndSublocationInBothForms() {
        for (String name : new String[]{"CountryCode", "Location"}) {
            for (boolean attribute : new boolean[]{false, true}) {
                String packet = property(CORE, name, "SGP", attribute);
                assertThrows(name, Exception.class, () -> XmpDescriptionDraft.requireNoAlternateLocation(packet));
            }
        }
    }

    @Test public void preservesVersionAndRecordedCameraDirectionInBothForms() throws Exception {
        for (String name : new String[]{"GPSVersionID", "GPSImgDirection", "GPSImgDirectionRef"}) {
            for (boolean attribute : new boolean[]{false, true})
                XmpDescriptionDraft.requireNoAlternateLocation(property(EXIF, name, "1", attribute));
        }
    }

    @Test public void namespaceAliasesDoNotHideConflictsAndVendorNamesDoNotCreateFalseConflicts() throws Exception {
        String defaultNamespace = HEAD + "<rdf:Description rdf:about=''><GPSAltitude xmlns='" + EXIF + "'>25/1</GPSAltitude></rdf:Description>" + TAIL;
        assertThrows(Exception.class, () -> XmpDescriptionDraft.requireNoAlternateLocation(defaultNamespace));
        XmpDescriptionDraft.requireNoAlternateLocation(property("urn:vendor", "GPSAltitude", "25/1", false));
        XmpDescriptionDraft.requireNoAlternateLocation(property("urn:vendor", "CountryCode", "SGP", true));
        XmpDescriptionDraft.requireNoAlternateLocation(property(CORE, "CiAdrCtry", "Singapore", true));
        XmpDescriptionDraft.requireNoAlternateLocation(property(CORE, "CiAdrCity", "Singapore", false));
    }

    @Test public void gpsKeepPreservationPathLeavesOldFixXmpAndCountryCodeUntouched() throws Exception {
        // GPS keep does not invoke the replacement-only conflict guard. The
        // description merger must preserve all these existing properties.
        String packet = HEAD + "<rdf:Description rdf:about='' xmlns:e='" + EXIF + "' xmlns:i='" + CORE
            + "' e:GPSAltitude='25/1' e:GPSTimeStamp='2024-05-01T12:34:56Z' i:CountryCode='SGP'/>" + TAIL;
        XmpDescriptionDraft.Result draft = XmpDescriptionDraft.draft(packet, true, "caption");
        assertFalse(draft.unchanged);
        XmpDescriptionDraft.verify(packet, draft.packet, true, "caption");
        assertTrue(draft.packet.contains("GPSAltitude"));
        assertTrue(draft.packet.contains("GPSTimeStamp"));
        assertTrue(draft.packet.contains("CountryCode"));
    }
}
