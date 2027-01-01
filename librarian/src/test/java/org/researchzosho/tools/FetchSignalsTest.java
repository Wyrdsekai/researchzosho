package org.researchzosho.tools;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** Zero-cost HTML dynamic/SPA/iframe escalation signals on already-downloaded markup. */
class FetchSignalsTest {

    @Test
    void detectsEmptySpaRootAndJsRequiredNotice() {
        String html = """
                <html><head><title>Dashboard</title></head>
                <body>
                <noscript>You need to enable JavaScript to run this app.</noscript>
                <div id="root"></div>
                <script type="module" src="/assets/app-bundle.js"></script>
                </body></html>
                """;
        FetchSignals.Signals s = FetchSignals.inspect(html, "Dashboard", "https://app.example/dashboard");
        assertTrue(s.jsRequiredShell(), "noscript JS-required phrase detected");
        assertTrue(s.spaEmptyRoot(), "empty #root with executable module script detected");
        assertTrue(s.needsEscalation());
        assertTrue(s.note().contains("client-rendered shell"), s.note());
    }

    @Test
    void populatedStaticArticleWithJsonLdAndTrackersHasNoFalsePositives() {
        String body = "A thorough article about historical clocks and marine chronometers. ".repeat(30);
        String jsonLd = "{\"@context\":\"https://schema.org\",\"description\":\"" + "x".repeat(20_000) + "\"}";
        String html = "<html><head><script type=\"application/ld+json\">" + jsonLd + "</script>"
                + "<script src=\"https://www.googletagmanager.com/gtag/js\"></script></head>"
                + "<body><div id=\"__next\"><article>" + body + "</article></div>"
                + "<template><iframe src=\"https://embed.example/unused\"></iframe><canvas></canvas></template>"
                + "</body></html>";
        FetchSignals.Signals s = FetchSignals.inspect(html, body, "https://museum.example/clocks");
        assertFalse(s.any(), "static article with JSON-LD, tracker script, and inert template should have zero signals: " + s);
        assertEquals("", s.note());
    }

    @Test
    void detectsSubstantiveIframesWhileFilteringAdsHiddenAndSrcdoc() {
        String html = """
                <html><body>
                <p>Summary of the quarterly report.</p>
                <iframe src="https://doubleclick.net/ad/123" width="300" height="250"></iframe>
                <iframe src="https://data.example/hidden" style="display: none" width="800" height="600"></iframe>
                <iframe src="https://data.example/pixel" width="1" height="1"></iframe>
                <iframe src="https://data.example/fallback" srcdoc=""></iframe>
                <iframe src="/embed/table-2026" width="800" height="600"></iframe>
                <iframe src="https://charts.example/panel?id=7"></iframe>
                <iframe src="http://bad host [invalid"></iframe>
                </body></html>
                """;
        FetchSignals.Signals s = FetchSignals.inspect(html, "Summary of the quarterly report.", "https://reports.example/q3");
        assertEquals(List.of("https://reports.example/embed/table-2026", "https://charts.example/panel?id=7"), s.embeddedIframes());
        assertFalse(s.needsEscalation());
        assertTrue(s.note().contains("https://reports.example/embed/table-2026"), s.note());
    }

    @Test
    void detectsInteractiveChartAndCanvasWithoutTrippingOnLookalikeScriptNames() {
        String benign = "<html><body><p>Short note.</p><script src=\"/js/photographer.js?ref=tableau\"></script></body></html>";
        assertFalse(FetchSignals.inspect(benign, "Short note.", "https://site.example/").interactiveChartOrCanvas(),
                "photographer.js and query ?ref=tableau must not trigger chart detection");

        String chart = "<html><body><p>Revenue chart</p><script src=\"https://cdn.example/plotly/bundle.js\"></script><canvas width=\"600\" height=\"400\"></canvas></body></html>";
        FetchSignals.Signals s = FetchSignals.inspect(chart, "Revenue chart", "https://site.example/rev");
        assertTrue(s.interactiveChartOrCanvas());
        assertTrue(s.note().contains("canvas or interactive chart"), s.note());
    }

    @Test
    void detectsLowTextHeavyScriptOnlyWhenExecutableScriptsPresent() {
        String heavy = "<html><body><p>Loading...</p><script>" + "var a=1;".repeat(2500) + "</script></body></html>";
        FetchSignals.Signals s = FetchSignals.inspect(heavy, "Loading...", "https://spa.example/");
        assertTrue(s.lowTextHeavyScript());
        assertTrue(s.needsEscalation());
    }
}
