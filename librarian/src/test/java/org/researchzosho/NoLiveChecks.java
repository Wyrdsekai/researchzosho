package org.researchzosho;

import org.junit.jupiter.api.extension.BeforeEachCallback;
import org.junit.jupiter.api.extension.ExtensionContext;
import org.researchzosho.drive.ContentJudge;
import org.researchzosho.drive.DriveClient;
import org.researchzosho.librarian.CareerCut;
import org.researchzosho.tools.ImageText;
import org.researchzosho.tools.Outbound;
import org.researchzosho.tools.PageCheck;
import org.researchzosho.tools.SiteList;

import java.util.List;

/**
 * Before every test in the suite (registered for all of them in META-INF/services, with autodetection on in
 * junit-platform.properties): the content checks use nothing live. The site list is the one bundled with the program, never a
 * download and never the ResearchZosho folder of the machine the suite runs on; every content question is answered no by a stub, so
 * no model is asked; the page check fetches as it always does; the latest release is not asked of GitHub. A test that checks one of
 * these sets its own.
 */
public final class NoLiveChecks implements BeforeEachCallback {

    /** The stub every content question gets unless a test sets its own: no, for every question. */
    public static final ContentJudge NO = new ContentJudge(null, messages -> "no");

    /**
     * A stub that answers nothing, as a model server that is down or that cannot run the check: what the library does then is not hidden
     * by {@link #NO}, and the tests that set this one show it (UncheckedPagesTest, the page check's tests).
     */
    public static final ContentJudge NOTHING = new ContentJudge(null, messages -> "");

    @Override public void beforeEach(ExtensionContext context) {
        SiteList.use(SiteList.bundled());
        Version.refreshes = false;   // no test asks GitHub which release is the latest, whatever home it makes for itself
        Version.stopOnItsOwn();   // nor does the daily check of a stdio MCP server or a service an earlier test started in this program
        ContentJudge.use(NO);
        CareerCut.NEAR = (city, within, km) -> new CareerCut.Towns("", List.of());   // no test asks Wikidata for the towns near a city, the record's own among them, unless it sets its own
        CareerCut.noSettlementLookUps();   // nor for the town of a remote posting (0.8.5)
        ImageText.useChecker(null);
        PageCheck.useGetter(null);
        // the hosts an earlier test said were the owner's, and its stand-ins, kept by host and port: a stub server of this test that the
        // system gave the same port is not the owner's (an earlier test's stub on that port let through a hop OutboundTest refuses)
        Outbound.forgetSaid();
        // the drives an earlier test's stand-in model was seen thinking on, kept by address: a stand-in of this test on the same port is another model
        DriveClient.forgetQuickEffort();
    }
}
