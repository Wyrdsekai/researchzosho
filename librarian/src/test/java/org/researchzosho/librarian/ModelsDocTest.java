package org.researchzosho.librarian;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The public MODELS.md carries every measured row the `models` verb carries: the doc and the code say the same list. */
class ModelsDocTest {
    @Test
    void everyMeasuredChoiceAndInstallRowIsInTheDoc() throws Exception {
        Path doc = null;
        for (String c : new String[]{"../docs/public/MODELS.md", "../docs/MODELS.md", "docs/public/MODELS.md", "docs/MODELS.md"}) if (Files.exists(Path.of(c))) { doc = Path.of(c); break; }
        assertTrue(doc != null, "MODELS.md not found from " + Path.of("").toAbsolutePath());
        String text = Files.readString(doc, StandardCharsets.UTF_8);
        for (Models.Tier t : Models.TIERS) {
            assertTrue(text.contains("**" + t.card() + "**"), "tier heading missing: " + t.card());
            for (Models.Choice c : t.choices()) assertTrue(text.contains("`" + c.file() + "`"), "measured choice missing from MODELS.md: " + c.file());
        }
        for (ModelServer.Row r : ModelServer.ROWS) assertTrue(text.contains("`" + r.file() + "`"), "install row missing from MODELS.md: " + r.file());
    }

    /**
     * What the guide and the site's models page say each model needs, and from what card it is set up, is what the program works out from
     * its measured sizes, word for word: a size in the doc that the program does not say fails here.
     */
    @Test
    void theDocAndTheSiteSayWhatTheProgramSaysEachModelNeeds() throws Exception {
        Path doc = null, site = null;
        // the guide is where the other test finds it (the public tree keeps it in docs/); the site's page is in the tree the site is kept
        // in and not in the public one, so it is read where it is there (2026-12-04: this test failed in the public tree for want of it)
        for (String c : new String[]{"../docs/public/MODELS.md", "../docs/MODELS.md", "docs/public/MODELS.md", "docs/MODELS.md"}) if (Files.exists(Path.of(c))) { doc = Path.of(c); break; }
        for (String c : new String[]{"../site/models/index.html", "site/models/index.html"}) if (Files.exists(Path.of(c))) { site = Path.of(c); break; }
        assertTrue(doc != null, "MODELS.md not found from " + Path.of("").toAbsolutePath());
        String text = Files.readString(doc, StandardCharsets.UTF_8), page = site == null ? null : Files.readString(site, StandardCharsets.UTF_8);
        for (ModelServer.Row r : ModelServer.ROWS) {
            String needs = Models.needs(r), card = Models.card(r);
            assertTrue(text.contains(needs), "MODELS.md does not say what the program says " + r.name() + " needs: " + needs);
            if (page == null) continue;
            assertTrue(page.contains(needs), "the site's models page does not say what the program says " + r.name() + " needs: " + needs);
            assertTrue(page.contains("<h2>" + card + "</h2>"), "the site's heading for " + r.name() + ": " + card);
        }
        for (String stale : new String[]{"GB of VRAM or more", "top row of that tier", "two thirds of that", "twenty idle minutes", "which is all a 2 GB card holds"}) {
            assertFalse(text.contains(stale), "MODELS.md: " + stale);
            if (page != null) assertFalse(page.contains(stale), "the site's models page: " + stale);
        }
    }
}
