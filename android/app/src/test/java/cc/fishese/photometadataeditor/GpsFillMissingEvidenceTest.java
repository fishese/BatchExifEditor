package cc.fishese.photometadataeditor;

import static cc.fishese.photometadataeditor.GpsFillMissingEvidence.State.ABSENT;
import static cc.fishese.photometadataeditor.GpsFillMissingEvidence.State.PRESENT;
import static cc.fishese.photometadataeditor.GpsFillMissingEvidence.State.UNKNOWN;
import static org.junit.Assert.assertEquals;

import org.junit.Test;

public class GpsFillMissingEvidenceTest {
    private static final String ORIGINAL = "a".repeat(64);

    @Test public void absenceRequiresCompleteInspectionOfTheVerifiedOriginal() {
        assertEquals(ABSENT, GpsFillMissingEvidence.assess(ORIGINAL, ORIGINAL, ABSENT, ABSENT, ABSENT, ABSENT));
        assertEquals(UNKNOWN, GpsFillMissingEvidence.assess(null, ORIGINAL, ABSENT, ABSENT, ABSENT, ABSENT));
        assertEquals(UNKNOWN, GpsFillMissingEvidence.assess(ORIGINAL, null, ABSENT, ABSENT, ABSENT, ABSENT));
        assertEquals(UNKNOWN, GpsFillMissingEvidence.assess("a", "a", ABSENT, ABSENT, ABSENT, ABSENT));
        assertEquals(UNKNOWN, GpsFillMissingEvidence.assess(ORIGINAL, "b".repeat(64), ABSENT, ABSENT, ABSENT, ABSENT));
    }

    @Test public void anyUninspectedOrInconclusiveScopePreventsAnAbsenceFinding() {
        assertEquals(UNKNOWN, GpsFillMissingEvidence.assess(ORIGINAL, ORIGINAL, UNKNOWN, ABSENT, ABSENT, ABSENT));
        assertEquals(UNKNOWN, GpsFillMissingEvidence.assess(ORIGINAL, ORIGINAL, ABSENT, UNKNOWN, ABSENT, ABSENT));
        assertEquals(UNKNOWN, GpsFillMissingEvidence.assess(ORIGINAL, ORIGINAL, ABSENT, ABSENT, UNKNOWN, ABSENT));
        assertEquals(UNKNOWN, GpsFillMissingEvidence.assess(ORIGINAL, ORIGINAL, ABSENT, ABSENT, ABSENT, UNKNOWN));
        assertEquals(UNKNOWN, GpsFillMissingEvidence.assess(ORIGINAL, ORIGINAL, ABSENT, ABSENT, ABSENT, null));
    }

    @Test public void identifiesASingleExistingLocationAndLeavesMultipleSourcesForReview() {
        assertEquals(PRESENT, GpsFillMissingEvidence.assess(ORIGINAL, ORIGINAL, PRESENT, ABSENT, ABSENT, ABSENT));
        assertEquals(PRESENT, GpsFillMissingEvidence.assess(ORIGINAL, ORIGINAL, ABSENT, PRESENT, ABSENT, ABSENT));
        assertEquals(PRESENT, GpsFillMissingEvidence.assess(ORIGINAL, ORIGINAL, ABSENT, ABSENT, PRESENT, ABSENT));
        assertEquals(PRESENT, GpsFillMissingEvidence.assess(ORIGINAL, ORIGINAL, ABSENT, ABSENT, ABSENT, PRESENT));
        assertEquals(UNKNOWN, GpsFillMissingEvidence.assess(ORIGINAL, ORIGINAL, PRESENT, PRESENT, ABSENT, ABSENT));
        assertEquals(UNKNOWN, GpsFillMissingEvidence.assess(ORIGINAL, ORIGINAL, PRESENT, UNKNOWN, ABSENT, ABSENT));
    }
}
