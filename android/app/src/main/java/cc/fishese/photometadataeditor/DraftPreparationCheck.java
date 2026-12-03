package cc.fishese.photometadataeditor;

import java.io.IOException;

/** Rechecks live ownership before source access and private artifact publication. */
@FunctionalInterface
interface DraftPreparationCheck {
    DraftPreparationCheck NONE = () -> {};
    void check() throws IOException;
}
