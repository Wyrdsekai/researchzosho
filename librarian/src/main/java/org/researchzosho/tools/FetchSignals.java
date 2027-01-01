package org.researchzosho.tools;

import java.net.URI;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Zero-cost HTML inspection for dynamic-page blind spots: runs in a few milliseconds on raw HTML already downloaded
 * by {@link Fetch}, without launching a browser. Tells a research worker (and escalation paths like Firecrawl or web
 * archives) when an empty or sparse page is a client-rendered JavaScript shell, a heavy-script stub, a canvas/chart
 * app, or a wrapper around substantive embedded iframes.
 *
 * <p>HTML is untrusted: every scan is linear and bounded, malformed URLs never throw, and the rendered note contains
 * only fixed factual phrasing (plus valid resolved HTTP(S) iframe addresses, never raw page text).
 */
public final class FetchSignals {
    private FetchSignals() { }

    static final int MAX_INSPECT_CHARS = 300_000;
    static final int JS_SHELL_MAX_TEXT = 600;
    static final int LOW_TEXT_MAX_CHARS = 400;
    static final int LOW_TEXT_MIN_HTML_BYTES = 15_000;
    static final int SPA_ROOT_MAX_TEXT = 80;
    static final int CANVAS_MAX_TEXT = 800;
    static final int MAX_IFRAMES = 5;

    private static final Pattern COMMENTS = Pattern.compile("(?s)<!--.*?-->");
    private static final Pattern TEMPLATE = Pattern.compile("(?is)<template\\b[^>]*>.*?</template>");
    private static final Pattern NOSCRIPT = Pattern.compile("(?is)<noscript\\b[^>]*>(.*?)</noscript>");
    private static final Pattern SCRIPT_TAG = Pattern.compile("(?is)<script\\b([^>]*)>(.*?)</script>");
    private static final Pattern IFRAME_TAG = Pattern.compile("(?is)<iframe\\b([^>]*)>");
    private static final Pattern CANVAS_TAG = Pattern.compile("(?is)<canvas\\b([^>]*)>");
    private static final Pattern ATTR = Pattern.compile("(?is)\\b([a-z][a-z0-9_-]*)\\s*(?:=\\s*(?:\"([^\"]*)\"|'([^']*)'|([^\\s\"'=<>`]+)))?");
    private static final Pattern TAGS = Pattern.compile("(?s)<[^>]*>");
    private static final Pattern SPA_ROOT = Pattern.compile(
            "(?is)<(div|main|section|app-root)\\b([^>]*(?:\\bid\\s*=\\s*[\"'](?:root|app|__next|__nuxt|svelte|gatsby-focus-wrapper|ember-application)[\"']|\\bdata-reactroot\\b|\\bng-app\\b)[^>]*)>");

    private static final List<String> JS_REQUIRED_PHRASES = List.of(
            "enable javascript", "requires javascript", "javascript is disabled", "javascript is required",
            "turn on javascript", "please enable js", "browser does not support javascript",
            "you need to enable javascript", "must have javascript enabled", "activate javascript");

    private static final Set<String> EXECUTABLE_SCRIPT_TYPES = Set.of(
            "", "text/javascript", "application/javascript", "application/ecmascript",
            "text/ecmascript", "module", "text/babel", "application/x-javascript");

    private static final Set<String> NOISE_HOSTS = Set.of(
            "googletagmanager.com", "google-analytics.com", "doubleclick.net", "googlesyndication.com",
            "googleadservices.com", "adservice.google.com", "connect.facebook.net", "facebook.com",
            "hotjar.com", "segment.com", "mixpanel.com", "amplitude.com", "clarity.ms",
            "fullstory.com", "newrelic.com", "nr-data.net", "sentry.io", "cookielaw.org",
            "onetrust.com", "quantserve.com", "scorecardresearch.com", "criteo.com", "taboola.com",
            "outbrain.com", "amazon-adsystem.com", "recaptcha.net", "hcaptcha.com", "challenges.cloudflare.com",
            "platform.twitter.com", "platform.linkedin.com", "staticxx.facebook.com", "snap.licdn.com");

    private static final Set<String> CHART_TOKENS = Set.of(
            "tableau", "powerbi", "datawrapper", "flourish", "highcharts", "echarts", "plotly", "chartjs", "d3js", "lookerstudio");

    /** What was detected in a fetched HTML document. */
    public record Signals(
            boolean jsRequiredShell,
            boolean spaEmptyRoot,
            boolean lowTextHeavyScript,
            boolean interactiveChartOrCanvas,
            List<String> embeddedIframes) {

        public boolean any() {
            return jsRequiredShell || spaEmptyRoot || lowTextHeavyScript || interactiveChartOrCanvas || !embeddedIframes.isEmpty();
        }

        /** Whether plain HTTP extraction likely missed the page's real body and browser/archive escalation is warranted. */
        public boolean needsEscalation() {
            return jsRequiredShell || spaEmptyRoot || lowTextHeavyScript;
        }

        /** Short reason phrase for escalation notices (Firecrawl / archives). */
        public String reason(int textChars, int htmlBytes) {
            List<String> parts = new ArrayList<>();
            if (jsRequiredShell) parts.add("a JavaScript-required shell");
            if (spaEmptyRoot) parts.add("an empty client-rendered app root");
            if (lowTextHeavyScript) parts.add("a script-heavy page (" + textChars + " chars of text in " + htmlBytes + " bytes)");
            if (parts.isEmpty() && interactiveChartOrCanvas) parts.add("an interactive canvas or chart view");
            return parts.isEmpty() ? "dynamic page markup" : String.join(", ", parts);
        }

        /** Factual note outside the source fence, or "" when nothing unusual was found. */
        public String note() {
            if (!any()) return "";
            List<String> lines = new ArrayList<>();
            if (needsEscalation()) {
                List<String> why = new ArrayList<>();
                if (jsRequiredShell) why.add("JavaScript-required notice");
                if (spaEmptyRoot) why.add("empty client-side app container");
                if (lowTextHeavyScript) why.add("mostly script markup with little static text");
                lines.add("Note: this page looks like a client-rendered shell (" + String.join("; ", why)
                        + "). Plain HTTP fetch cannot execute page scripts; try an archived copy, a PDF/API link, or another source rather than treating it as empty.");
            }
            if (interactiveChartOrCanvas) {
                lines.add("Note: this page relies on a canvas or interactive chart library whose rendered values are not in the static HTML.");
            }
            if (!embeddedIframes.isEmpty()) {
                lines.add("Note: this page embeds substantive content in iframe(s): " + String.join(", ", embeddedIframes)
                        + ". Fetch an iframe address directly if the main page text is missing the data.");
            }
            return String.join("\n", lines);
        }
    }

    public static final Signals NONE = new Signals(false, false, false, false, List.of());

    /** Inspect raw HTML alongside its extracted text and final URL. Pure and bounded; never throws. */
    public static Signals inspect(String rawHtml, String extractedText, String pageUrl) {
        return inspect(rawHtml, rawHtml == null ? 0 : rawHtml.length(), extractedText, pageUrl);
    }

    /** Same, passing the original byte length so large pages clipped to {@value #MAX_INSPECT_CHARS} keep accurate sizing. */
    public static Signals inspect(String rawHtml, int htmlBytes, String extractedText, String pageUrl) {
        if (rawHtml == null || rawHtml.isBlank()) return NONE;
        String html = rawHtml.length() > MAX_INSPECT_CHARS ? rawHtml.substring(0, MAX_INSPECT_CHARS) : rawHtml;
        String text = extractedText == null ? "" : extractedText.strip();
        int textLen = text.length();

        // Strip comments and inert <template> subtrees before analyzing live markup.
        String live = TEMPLATE.matcher(COMMENTS.matcher(html).replaceAll("")).replaceAll("");

        // 1. Evaluate <noscript> before stripping scripts.
        StringBuilder noscriptText = new StringBuilder();
        Matcher nm = NOSCRIPT.matcher(live);
        while (nm.find()) {
            String inner = Entities.decode(TAGS.matcher(nm.group(1)).replaceAll(" ")).replaceAll("\\s+", " ").strip();
            if (!inner.isEmpty()) noscriptText.append(' ').append(inner);
        }
        String withoutNoscript = NOSCRIPT.matcher(live).replaceAll("");

        boolean jsRequired = textLen < JS_SHELL_MAX_TEXT
                && (containsJsPhrase(noscriptText.toString()) || containsJsPhrase(text));

        // 2. Analyze <script> tags (only executable scripts count; ignore inert JSON-LD/templates and known trackers).
        int execScripts = 0;
        int execScriptChars = 0;
        boolean chartLibrary = false;
        Matcher sm = SCRIPT_TAG.matcher(withoutNoscript);
        while (sm.find()) {
            String attrs = sm.group(1);
            String body = sm.group(2);
            String type = attr(attrs, "type").toLowerCase(Locale.ROOT);
            int semi = type.indexOf(';');
            if (semi >= 0) type = type.substring(0, semi).strip();
            if (!EXECUTABLE_SCRIPT_TYPES.contains(type)) continue;
            String src = attr(attrs, "src");
            if (!src.isEmpty() && isNoiseHost(resolveHost(pageUrl, src))) continue;
            execScripts++;
            execScriptChars += body.length() + src.length();
            if (!src.isEmpty() && hasChartToken(src)) chartLibrary = true;
        }

        // Remove scripts/styles before checking visible root text, canvases, and iframes.
        String noScripts = SCRIPT_TAG.matcher(withoutNoscript).replaceAll("");

        // 3. Detect empty SPA mount root containers (evaluated individually so a populated wrapper doesn't hide an empty island).
        boolean spaEmpty = execScripts > 0 && textLen < JS_SHELL_MAX_TEXT && hasEmptySpaRoot(noScripts);

        // 4. Low-text, heavy-script heuristic (avoids false positives on static pages with large JSON-LD).
        boolean lowTextHeavyScript = textLen < LOW_TEXT_MAX_CHARS
                && htmlBytes >= LOW_TEXT_MIN_HTML_BYTES
                && execScripts >= 1
                && (execScriptChars >= 2_000 || execScripts >= 3);

        // 5. Interactive canvas or chart library on a sparse page.
        boolean hasCanvas = false;
        Matcher cm = CANVAS_TAG.matcher(noScripts);
        while (cm.find()) {
            if (!isHiddenElement(cm.group(1))) { hasCanvas = true; break; }
        }
        boolean chartOrCanvas = textLen < CANVAS_MAX_TEXT && (hasCanvas || chartLibrary);

        // 6. Substantive embedded iframes (filtering ads/trackers/hidden/blank srcdoc).
        List<String> iframes = extractIframes(noScripts, pageUrl);

        return new Signals(jsRequired, spaEmpty, lowTextHeavyScript, chartOrCanvas, iframes);
    }

    private static boolean containsJsPhrase(String s) {
        if (s == null || s.isEmpty()) return false;
        String lower = s.toLowerCase(Locale.ROOT);
        for (String phrase : JS_REQUIRED_PHRASES) if (lower.contains(phrase)) return true;
        return false;
    }

    private static boolean hasEmptySpaRoot(String html) {
        Matcher m = SPA_ROOT.matcher(html);
        while (m.find()) {
            String tag = m.group(1).toLowerCase(Locale.ROOT);
            int start = m.end();
            String inner = extractElementInner(html, tag, start);
            String visible = Entities.decode(TAGS.matcher(inner).replaceAll(" ")).replaceAll("\\s+", " ").strip();
            if (visible.length() < SPA_ROOT_MAX_TEXT) return true;
        }
        return false;
    }

    /** Extract text inside a matched opening tag up to its balanced closing tag (bounded). */
    private static String extractElementInner(String html, String tag, int from) {
        int limit = Math.min(html.length(), from + 40_000);
        Pattern p = Pattern.compile("(?is)<(/?)" + Pattern.quote(tag) + "\\b[^>]*>");
        Matcher m = p.matcher(html).region(from, limit);
        int depth = 1;
        while (m.find()) {
            if ("/".equals(m.group(1))) {
                depth--;
                if (depth == 0) return html.substring(from, m.start());
            } else if (!m.group().endsWith("/>")) {
                depth++;
            }
        }
        return html.substring(from, Math.min(limit, from + 2_000));
    }

    private static List<String> extractIframes(String html, String pageUrl) {
        URI base;
        try { base = pageUrl == null || pageUrl.isBlank() ? null : URI.create(pageUrl); }
        catch (IllegalArgumentException e) { base = null; }
        Set<String> found = new LinkedHashSet<>();
        Matcher m = IFRAME_TAG.matcher(html);
        while (m.find() && found.size() < MAX_IFRAMES) {
            String attrs = m.group(1);
            if (isHiddenElement(attrs)) continue;
            // Per HTML Living Standard: when srcdoc is present, it takes precedence; blank srcdoc is noise.
            if (hasAttr(attrs, "srcdoc")) continue;
            String src = Entities.decode(attr(attrs, "src")).strip();
            if (src.isEmpty() || src.equalsIgnoreCase("about:blank") || src.toLowerCase(Locale.ROOT).startsWith("javascript:")) continue;
            String resolved = resolveHttpUrl(base, src);
            if (resolved == null) continue;
            String host = resolveHost(pageUrl, resolved);
            if (isNoiseHost(host)) continue;
            if (pageUrl != null && resolved.equals(pageUrl)) continue;
            found.add(resolved);
        }
        return List.copyOf(found);
    }

    private static boolean isHiddenElement(String attrs) {
        if (hasAttr(attrs, "hidden")) return true;
        String ariaHidden = attr(attrs, "aria-hidden").toLowerCase(Locale.ROOT);
        if ("true".equals(ariaHidden)) return true;
        String style = attr(attrs, "style").toLowerCase(Locale.ROOT).replaceAll("\\s+", "");
        if (style.contains("display:none") || style.contains("visibility:hidden") || style.contains("opacity:0;")) return true;
        Integer w = parseDim(attr(attrs, "width"));
        Integer h = parseDim(attr(attrs, "height"));
        return (w != null && w <= 2) || (h != null && h <= 2);
    }

    private static Integer parseDim(String s) {
        if (s == null || s.isBlank()) return null;
        String d = s.strip().toLowerCase(Locale.ROOT);
        if (d.endsWith("px")) d = d.substring(0, d.length() - 2).strip();
        if (!d.matches("\\d{1,5}")) return null;
        try { return Integer.parseInt(d); } catch (NumberFormatException e) { return null; }
    }

    private static boolean hasAttr(String attrs, String name) {
        Matcher m = ATTR.matcher(attrs);
        while (m.find()) if (m.group(1).equalsIgnoreCase(name)) return true;
        return false;
    }

    private static String attr(String attrs, String name) {
        Matcher m = ATTR.matcher(attrs);
        while (m.find()) {
            if (!m.group(1).equalsIgnoreCase(name)) continue;
            if (m.group(2) != null) return m.group(2);
            if (m.group(3) != null) return m.group(3);
            if (m.group(4) != null) return m.group(4);
            return "";
        }
        return "";
    }

    private static String resolveHttpUrl(URI base, String raw) {
        try {
            String clean = raw.replace(" ", "%20");
            URI u = base != null ? base.resolve(clean) : URI.create(clean);
            String scheme = u.getScheme() == null ? "" : u.getScheme().toLowerCase(Locale.ROOT);
            if (!"http".equals(scheme) && !"https".equals(scheme)) return null;
            if (u.getHost() == null || u.getHost().isBlank()) return null;
            return u.toString();
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private static String resolveHost(String pageUrl, String raw) {
        try {
            URI base = pageUrl == null || pageUrl.isBlank() ? null : URI.create(pageUrl);
            URI u = base != null ? base.resolve(raw.replace(" ", "%20")) : URI.create(raw.replace(" ", "%20"));
            String h = u.getHost();
            return h == null ? "" : h.toLowerCase(Locale.ROOT).replaceAll("^www\\.|\\.+$", "");
        } catch (IllegalArgumentException e) {
            return "";
        }
    }

    private static boolean isNoiseHost(String host) {
        if (host == null || host.isEmpty()) return false;
        for (String noise : NOISE_HOSTS) {
            if (host.equals(noise) || host.endsWith("." + noise)) return true;
        }
        return false;
    }

    private static boolean hasChartToken(String url) {
        // Match on host/path delimiter boundaries only (ignore query/fragment).
        String cut = url;
        int q = cut.indexOf('?');
        if (q >= 0) cut = cut.substring(0, q);
        int h = cut.indexOf('#');
        if (h >= 0) cut = cut.substring(0, h);
        for (String tok : cut.toLowerCase(Locale.ROOT).split("[^a-z0-9]+")) {
            if (CHART_TOKENS.contains(tok)) return true;
        }
        return false;
    }
}
