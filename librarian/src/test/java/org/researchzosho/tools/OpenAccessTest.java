package org.researchzosho.tools;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.researchzosho.Config;
import org.researchzosho.drive.ContentJudge;
import org.researchzosho.librarian.LibraryStore;
import org.researchzosho.librarian.RawCapture;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Keyless open-access paywall rescue: DOI/venue extraction, OpenAlex -> Unpaywall -> Europe PMC ->
 * optional CORE fallback order, manuscript version disclosure, full PageCheck/SSRF routing, and
 * raw-capture frontmatter metadata stamping.
 */
class OpenAccessTest {
    private static final ObjectMapper M = new ObjectMapper();
    private String realHome;

    @BeforeEach void setup(@TempDir Path tmp) {
        realHome = System.getProperty("user.home");
        System.setProperty("user.home", tmp.toString());
        Config.invalidate();
    }

    @AfterEach void teardown() {
        OpenAccess.reader = null;
        PageCheck.useGetter(null);
        System.setProperty("user.home", realHome);
        Config.invalidate();
    }

    @Test
    void extractsDoiFromUrlAndHtmlMetaTagsAndNormalizes() {
        assertEquals("10.1038/s41586-024-00001-x", OpenAccess.extractDoi("https://doi.org/10.1038/s41586-024-00001-x.", ""));
        assertEquals("10.1126/science.abc1234", OpenAccess.extractDoi("https://publisher.example/article",
                "<html><head><meta name=\"citation_doi\" content=\"doi:10.1126/science.abc1234\"></head></html>"));
        assertEquals("10.1016/j.cell.2025.01.001", OpenAccess.extractDoi("https://publisher.example/p",
                "<div data-doi=\"https://dx.doi.org/10.1016/j.cell.2025.01.001\"></div>"));
        assertEquals("Nature Physics", OpenAccess.extractVenue(
                "<head><meta name=\"citation_journal_title\" content=\"Nature Physics\"></head>"));

        assertEquals(OpenAccess.PUBLISHED, OpenAccess.normalizeVersion("publishedVersion"));
        assertEquals(OpenAccess.ACCEPTED, OpenAccess.normalizeVersion("acceptedVersion"));
        assertEquals(OpenAccess.SUBMITTED, OpenAccess.normalizeVersion("submittedVersion"));
        assertEquals(OpenAccess.SUBMITTED, OpenAccess.normalizeVersion("preprint"));
        assertEquals("", OpenAccess.normalizeVersion("unknown"));
    }

    @Test
    void queriesOpenAlexThenUnpaywallThenEuropePmcThenOptionalCore() throws Exception {
        List<String> asked = new ArrayList<>();
        OpenAccess.reader = url -> {
            asked.add(url);
            if (url.contains("api.openalex.org")) return "{\"best_oa_location\": null}";
            if (url.contains("api.unpaywall.org")) return "{\"is_oa\": false, \"best_oa_location\": null}";
            if (url.contains("www.ebi.ac.uk")) {
                return "{\"resultList\":{\"result\":[{\"pmcid\":\"PMC999111\",\"isOpenAccess\":\"Y\","
                        + "\"journalInfo\":{\"journal\":{\"title\":\"PLOS Demo\"}},"
                        + "\"fullTextUrlList\":{\"fullTextUrl\":[{\"availabilityCode\":\"OA\",\"documentStyle\":\"pdf\",\"url\":\"https://europepmc.org/articles/PMC999111?pdf=render\"}]}}]}}";
            }
            return null;
        };

        OpenAccess.Copy copy = OpenAccess.findByDoi("10.1234/test.epmc");
        assertNotNull(copy);
        assertEquals("Europe PMC", copy.source());
        assertEquals("https://europepmc.org/articles/PMC999111?pdf=render", copy.url());
        assertEquals(OpenAccess.PUBLISHED, copy.version());
        assertEquals("PLOS Demo", copy.venue());
        assertEquals(3, asked.size(), "must check OpenAlex -> Unpaywall -> Europe PMC in order: " + asked);
        assertTrue(asked.get(0).contains("api.openalex.org"));
        assertTrue(asked.get(1).contains("api.unpaywall.org"));
        assertTrue(asked.get(2).contains("www.ebi.ac.uk"));
        assertFalse(asked.stream().anyMatch(u -> u.contains("api.core.ac.uk")), "CORE is skipped without API key");

        // When CORE key is set and earlier resolvers miss, CORE is queried
        asked.clear();
        Config.set(OpenAccess.CORE_KEY, "test-core-key");
        OpenAccess.reader = url -> {
            asked.add(url);
            if (url.contains("api.core.ac.uk")) {
                return "{\"results\":[{\"downloadUrl\":\"https://repo.example.org/paper.pdf\",\"journals\":[{\"title\":\"Core Journal\"}]}]}";
            }
            return "{}";
        };
        OpenAccess.Copy coreCopy = OpenAccess.findByDoi("10.1234/test.core");
        assertNotNull(coreCopy);
        assertEquals("CORE", coreCopy.source());
        assertEquals("https://repo.example.org/paper.pdf", coreCopy.url());
        assertEquals("Core Journal", coreCopy.venue());
    }

    @Test
    void webFetchRescuesPaywalledDoiThroughPageCheckAndStampsMetadata(@TempDir Path tmp) throws Exception {
        LibraryStore store = new LibraryStore(tmp.resolve("lib"));
        store.init();
        String paywalled = "https://publisher.example/articles/gear-study";
        String oaRepo = "https://repository.example/manuscripts/gear-study.html";
        String wallHtml = "<html><head><title>Subscribe to read</title>"
                + "<meta name=\"citation_doi\" content=\"10.1234/gears.2026\">"
                + "</head><body><p>Please sign in or purchase access to read this article.</p></body></html>";
        String oaHtml = "<html><head><title>Precision Gear Cutting in 1740</title></head>"
                + "<body><main><p>Our accepted manuscript measures 48 brass teeth across three surviving regulators.</p></main></body></html>";

        OpenAccess.reader = url -> {
            if (url.contains("api.openalex.org") && url.contains("10.1234")) {
                return "{\"best_oa_location\":{\"landing_page_url\":\"" + oaRepo + "\",\"version\":\"acceptedVersion\",\"license\":\"cc-by\"},"
                        + "\"primary_location\":{\"source\":{\"display_name\":\"Journal of Horology\"}}}";
            }
            return null;
        };

        PageCheck.useGetter((url, timeout, lists) -> {
            if (url.equals(paywalled)) return new Fetch.Result(url, 403, wallHtml.getBytes(StandardCharsets.UTF_8), "text/html");
            if (url.equals(oaRepo)) return new Fetch.Result(url, 200, oaHtml.getBytes(StandardCharsets.UTF_8), "text/html");
            return new Fetch.Result(url, 404, new byte[0], "text/plain");
        });

        AtomicInteger judged = new AtomicInteger();
        ContentJudge judge = new ContentJudge(null, msgs -> { judged.incrementAndGet(); return "no"; });
        WebFetchTool fetch = new WebFetchTool().policy(ContentPolicy.run(List.of(), judge, store));

        String out = fetch.execute(M.createObjectNode().put("url", paywalled));
        assertTrue(out.contains("open-access copy"), out);
        assertTrue(out.contains("acceptedVersion"), out);
        assertTrue(out.contains("48 brass teeth"), out);
        assertTrue(judged.get() > 0, "OA URL must go through PageCheck content inspection");

        Path captured = RawCapture.find(store, oaRepo);
        assertNotNull(captured, "OA copy should be captured into raw/");
        assertEquals("10.1234/gears.2026", RawCapture.field(captured, "doi"));
        assertEquals("acceptedVersion", RawCapture.field(captured, "oa_version"));
        assertEquals("OpenAlex", RawCapture.field(captured, "oa_source"));
        assertEquals("Journal of Horology", RawCapture.field(captured, "venue"));
    }

    @Test
    void extractsPublisherPathDoisPreservesPreRedirectDoiAndRescuesMultiLocationAndPreviews(@TempDir Path tmp) throws Exception {
        // Publisher path DOIs (Science, ACS, Wiley, Springer, Taylor & Francis, query param)
        assertEquals("10.1126/science.aac4716", OpenAccess.extractDoiFromUrl("https://www.science.org/doi/10.1126/science.aac4716"));
        assertEquals("10.1021/acsnano.1c04864", OpenAccess.extractDoiFromUrl("https://pubs.acs.org/doi/abs/10.1021/acsnano.1c04864"));
        assertEquals("10.1002/aenm.202404790", OpenAccess.extractDoiFromUrl("https://advanced.onlinelibrary.wiley.com/doi/full/10.1002/aenm.202404790"));
        assertEquals("10.1007/s11581-024-05555-x", OpenAccess.extractDoiFromUrl("https://link.springer.com/article/10.1007/s11581-024-05555-x"));
        assertEquals("10.1080/00018732.2024.123456", OpenAccess.extractDoiFromUrl("https://www.tandfonline.com/doi/10.1080/00018732.2024.123456/full"));
        assertEquals("10.1016/j.cell.2025.01.001", OpenAccess.extractDoi("https://doi.org/10.1016/j.cell.2025.01.001",
                "https://www.sciencedirect.com/science/article/pii/S009286742500001X", ""));

        assertTrue(OpenAccess.isSubscriptionPreview("Abstract\nDeep learning...\nThis is a preview of subscription content, access via your institution\nAccess options"));
        assertFalse(OpenAccess.isSubscriptionPreview("Full Open Access Article\nMethods: we synthesized 24 cells and cycled them 1000 times at 1C."));

        // Multi-location fallback: doi.org redirects to publisher 403; OA location #1 returns 403, location #2 succeeds
        LibraryStore store = new LibraryStore(tmp.resolve("lib"));
        store.init();
        String doiUrl = "https://doi.org/10.1126/science.demo99";
        String publisherUrl = "https://www.science.org/doi/10.1126/science.demo99";
        String badRepo = "https://blocked-repo.example/paper.html";
        String goodRepo = "https://mirror-repo.example/paper.html";
        String fullPaper = "<html><head><title>Reproducibility Study</title></head><body><main><p>Across 100 replicated experiments, effect sizes averaged half the original magnitude.</p></main></body></html>";

        OpenAccess.reader = url -> {
            if (url.contains("api.openalex.org") && url.contains("science.demo99")) {
                return "{\"best_oa_location\":{\"landing_page_url\":\"" + badRepo + "\",\"version\":\"acceptedVersion\"},"
                        + "\"locations\":[{\"is_oa\":true,\"landing_page_url\":\"" + goodRepo + "\",\"version\":\"acceptedVersion\",\"license\":\"cc-by\"}],"
                        + "\"primary_location\":{\"source\":{\"display_name\":\"Science\"}}}";
            }
            if (url.contains("api.openalex.org") && url.contains("nature.preview1")) {
                return "{\"best_oa_location\":{\"landing_page_url\":\"https://hal.example/full-paper.html\",\"version\":\"submittedVersion\"},"
                        + "\"primary_location\":{\"source\":{\"display_name\":\"Nature\"}}}";
            }
            return null;
        };

        String naturePreviewUrl = "https://www.nature.com/articles/nature.preview1";
        String naturePreviewHtml = "<html><head><title>Deep Learning | Nature</title>"
                + "<meta name=\"citation_doi\" content=\"10.1038/nature.preview1\">"
                + "</head><body><p>Abstract: Neural networks learn representations.</p>"
                + "<p>This is a preview of subscription content, access via your institution. Access options.</p></body></html>";
        String halFullHtml = "<html><head><title>Deep Learning (Author Preprint)</title></head>"
                + "<body><main><p>Section 1: Convolutional layers extract hierarchical spatial features across image benchmarks.</p></main></body></html>";

        PageCheck.useGetter((url, timeout, lists) -> {
            if (url.equals(doiUrl)) return new Fetch.Result(publisherUrl, 403, "Forbidden".getBytes(StandardCharsets.UTF_8), "text/html");
            if (url.equals(badRepo)) return new Fetch.Result(badRepo, 403, "Blocked".getBytes(StandardCharsets.UTF_8), "text/html");
            if (url.equals(goodRepo)) return new Fetch.Result(goodRepo, 200, fullPaper.getBytes(StandardCharsets.UTF_8), "text/html");
            if (url.equals(naturePreviewUrl)) return new Fetch.Result(naturePreviewUrl, 200, naturePreviewHtml.getBytes(StandardCharsets.UTF_8), "text/html");
            if (url.equals("https://hal.example/full-paper.html")) return new Fetch.Result(url, 200, halFullHtml.getBytes(StandardCharsets.UTF_8), "text/html");
            return new Fetch.Result(url, 404, new byte[0], "text/plain");
        });

        ContentJudge judge = new ContentJudge(null, msgs -> "no");
        WebFetchTool fetch = new WebFetchTool().policy(ContentPolicy.run(List.of(), judge, store));

        String rescuedMulti = fetch.execute(M.createObjectNode().put("url", doiUrl));
        assertTrue(rescuedMulti.contains("open-access copy") && rescuedMulti.contains("100 replicated experiments"), rescuedMulti);

        String rescuedPreview = fetch.execute(M.createObjectNode().put("url", naturePreviewUrl));
        assertTrue(rescuedPreview.contains("open-access copy") && rescuedPreview.contains("subscription preview") && rescuedPreview.contains("Convolutional layers"), rescuedPreview);

        // Self-referential doi.org/<same-doi> candidates are dropped and single-host OpenAlex falls through to Unpaywall
        OpenAccess.reader = url -> {
            if (url.contains("api.openalex.org") && url.contains("10.1234")) {
                return "{\"best_oa_location\":{\"pdf_url\":\"https://single-host.example/a.pdf\",\"landing_page_url\":\"https://doi.org/10.1234/self.test\",\"version\":\"publishedVersion\"}}";
            }
            if (url.contains("api.unpaywall.org") && url.contains("10.1234")) {
                return "{\"is_oa\":true,\"best_oa_location\":{\"url_for_pdf\":\"https://second-host.example/b.pdf\",\"version\":\"acceptedVersion\"}}";
            }
            return "{}";
        };
        List<OpenAccess.Copy> all = OpenAccess.findAllByDoi("10.1234/self.test");
        assertTrue(all.stream().noneMatch(c -> c.url().contains("doi.org/10.1234/self.test")), "must skip self doi.org redirect: " + all);
        assertTrue(all.stream().anyMatch(c -> c.url().equals("https://second-host.example/b.pdf")), "must consult Unpaywall when OpenAlex has <2 distinct hosts: " + all);
    }
}
