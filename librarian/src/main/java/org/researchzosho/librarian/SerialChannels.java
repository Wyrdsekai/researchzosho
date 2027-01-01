package org.researchzosho.librarian;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.researchzosho.Stopping;
import org.researchzosho.Version;
import org.researchzosho.tools.Fetch;
import org.researchzosho.tools.Outbound;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;

import javax.xml.parsers.DocumentBuilderFactory;
import java.io.ByteArrayInputStream;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.function.Function;
import java.util.regex.Pattern;

/**
 * Keyless live channels for living serial shelves ({@link Serials}): extends saved searches and
 * followed podcasts with direct RSS/Atom feeds ({@code rss <url>}), arXiv category feeds
 * ({@code arxiv <cat[,cat2] [+ keywords]>}), GitHub release Atom feeds ({@code github <owner/repo>}),
 * and Hacker News Algolia queries ({@code hn <query>}).
 *
 * <p>Every arbitrary feed URL ({@code rss}) goes through {@link Fetch#get} for full SSRF and
 * refused-source validation; XML is parsed with DOCTYPE/XXE disabled.
 */
public final class SerialChannels {

    private SerialChannels() { }

    public static final String RSS = "rss ";
    public static final String ARXIV = "arxiv ";
    public static final String GITHUB = "github ";
    public static final String HN = "hn ";

    private static final ObjectMapper M = new ObjectMapper();
    private static final HttpClient HTTP = Outbound.client(HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build());
    private static final String UA = "ResearchZosho/" + Version.string() + " (a research library; https://researchzosho.org)";

    private static final Pattern GITHUB_REPO = Pattern.compile("^[A-Za-z0-9_][A-Za-z0-9_.-]{0,99}/[A-Za-z0-9_][A-Za-z0-9_.-]{0,99}$");
    private static final Pattern ARXIV_CAT = Pattern.compile("^[a-zA-Z][a-zA-Z-]{1,20}(?:\\.[a-zA-Z0-9-]{1,20})?$");

    /** Test seam: intercepts HTTP reads when non-null. */
    static volatile Function<String, String> reader = null;

    public enum Kind {
        WEB("web", "serial", "pages"),
        PODCAST("podcast", "podcast", "episodes"),
        RSS("rss", "feed", "items"),
        ARXIV("arxiv", "feed", "preprints"),
        GITHUB("github", "feed", "releases"),
        HN("hn", "feed", "posts");

        public final String channel;
        public final String sourceKind;
        public final String yields;

        Kind(String channel, String sourceKind, String yields) {
            this.channel = channel;
            this.sourceKind = sourceKind;
            this.yields = yields;
        }

        public static Kind of(String query) {
            if (query == null) return WEB;
            String q = query.strip();
            String low = q.toLowerCase(Locale.ROOT);
            if (low.startsWith(Serials.PODCAST)) return PODCAST;
            if (low.startsWith(SerialChannels.RSS)) return RSS;
            if (low.startsWith(SerialChannels.ARXIV)) return ARXIV;
            if (low.startsWith(SerialChannels.GITHUB)) return GITHUB;
            if (low.startsWith(SerialChannels.HN)) return HN;
            return WEB;
        }
    }

    /** Strip the channel prefix (if any) and return the channel target. */
    public static String target(String query) {
        if (query == null) return "";
        String q = query.strip();
        return switch (Kind.of(q)) {
            case PODCAST -> q.substring(Serials.PODCAST.length()).strip();
            case RSS -> q.substring(RSS.length()).strip();
            case ARXIV -> q.substring(ARXIV.length()).strip();
            case GITHUB -> q.substring(GITHUB.length()).strip();
            case HN -> q.substring(HN.length()).strip();
            case WEB -> q;
        };
    }

    /**
     * Validate a living shelf query string. Returns null when valid, or a plain-language reason why
     * a channel spec is invalid.
     */
    public static String validate(String query) {
        if (query == null || query.isBlank()) return "A saved search needs a query.";
        Kind k = Kind.of(query);
        String t = target(query);
        return switch (k) {
            case WEB -> t.length() < 3 ? "A saved search needs a query of at least three characters." : null;
            case PODCAST, RSS -> {
                if (!t.matches("(?i)^https?://\\S+$")) yield "A " + k.channel + " shelf needs an http:// or https:// feed address.";
                try {
                    URI u = URI.create(t);
                    if (u.getHost() == null || u.getHost().isBlank()) yield "Feed address has no host.";
                    yield null;
                } catch (IllegalArgumentException e) {
                    yield "Invalid feed address: " + e.getMessage();
                }
            }
            case GITHUB -> {
                if (!GITHUB_REPO.matcher(t).matches() || t.contains("..")) {
                    yield "A github shelf takes owner/repo (for example: github owner/project).";
                }
                yield null;
            }
            case ARXIV -> {
                if (t.isEmpty()) yield "An arxiv shelf takes one or more arXiv categories (for example: arxiv cs.AI,cs.CL).";
                String catsPart = t.contains("+") ? t.substring(0, t.indexOf('+')).strip() : t;
                String[] cats = catsPart.split("[,\\s]+");
                boolean any = false;
                for (String c : cats) {
                    if (c.isBlank()) continue;
                    if (!ARXIV_CAT.matcher(c).matches()) yield "Unrecognized arXiv category: " + c + " (expected e.g. cs.AI, math.NT, stat.ML).";
                    any = true;
                }
                yield any ? null : "An arxiv shelf needs at least one category (for example: arxiv cs.AI).";
            }
            case HN -> t.length() < 2 ? "An hn shelf needs search words (for example: hn lucene bm25)." : null;
        };
    }

    /** Fetch up to {@code limit} {@code [title, url]} items from a channel query ({@code rss}, {@code arxiv}, {@code github}, {@code hn}). */
    public static List<String[]> fetch(String query, int limit) {
        int cap = Math.max(1, Math.min(50, limit));
        Kind k = Kind.of(query);
        String t = target(query);
        return switch (k) {
            case RSS -> fetchRss(t, cap);
            case ARXIV -> fetchArxiv(t, cap);
            case GITHUB -> fetchGithub(t, cap);
            case HN -> fetchHn(t, cap);
            default -> List.of();
        };
    }

    static List<String[]> fetchRss(String feedUrl, int limit) {
        if (feedUrl.isEmpty()) return List.of();
        try {
            String xml = readFeed(feedUrl, true);
            return xml == null ? List.of() : parseFeedXml(xml, limit);
        } catch (Stopping.Requested stop) { throw stop; }
        catch (Exception e) { return List.of(); }
    }

    static String arxivUrl(String spec, int limit) {
        String catsPart = spec;
        String extraTerms = "";
        int plus = spec.indexOf('+');
        if (plus >= 0) {
            catsPart = spec.substring(0, plus).strip();
            extraTerms = spec.substring(plus + 1).strip();
        }
        List<String> catExprs = new ArrayList<>();
        for (String c : catsPart.split("[,\\s]+")) {
            if (!c.isBlank() && ARXIV_CAT.matcher(c).matches()) catExprs.add("cat:" + c.strip());
        }
        if (catExprs.isEmpty()) return "";
        String queryExpr = catExprs.size() == 1 ? catExprs.get(0) : "(" + String.join(" OR ", catExprs) + ")";
        if (!extraTerms.isEmpty()) {
            queryExpr = queryExpr + " AND all:\"" + extraTerms.replace("\"", "") + "\"";
        }
        return "https://export.arxiv.org/api/query?search_query=" + URLEncoder.encode(queryExpr, StandardCharsets.UTF_8)
                + "&sortBy=submittedDate&sortOrder=descending&max_results=" + limit;
    }

    static List<String[]> fetchArxiv(String spec, int limit) {
        String url = arxivUrl(spec, limit);
        if (url.isEmpty()) return List.of();
        try {
            String xml = readFeed(url, false);
            return xml == null ? List.of() : parseFeedXml(xml, limit);
        } catch (Stopping.Requested stop) { throw stop; }
        catch (Exception e) { return List.of(); }
    }

    static List<String[]> fetchGithub(String repo, int limit) {
        if (!GITHUB_REPO.matcher(repo).matches() || repo.contains("..")) return List.of();
        String url = "https://github.com/" + repo + "/releases.atom";
        try {
            String xml = readFeed(url, false);
            return xml == null ? List.of() : parseFeedXml(xml, limit);
        } catch (Stopping.Requested stop) { throw stop; }
        catch (Exception e) { return List.of(); }
    }

    static List<String[]> fetchHn(String query, int limit) {
        if (query.isBlank()) return List.of();
        String url = "https://hn.algolia.com/api/v1/search_by_date?query=" + URLEncoder.encode(query, StandardCharsets.UTF_8)
                + "&tags=story&restrictSearchableAttributes=title,url&typoTolerance=false&hitsPerPage=" + limit;
        try {
            String json = readFeed(url, false);
            return json == null ? List.of() : parseHnJson(json, limit);
        } catch (Stopping.Requested stop) { throw stop; }
        catch (Exception e) { return List.of(); }
    }

    static List<String[]> parseHnJson(String json, int limit) {
        List<String[]> out = new ArrayList<>();
        try {
            for (JsonNode hit : M.readTree(json).path("hits")) {
                if (out.size() >= limit) break;
                String title = hit.path("title").asText("").replaceAll("\\s+", " ").strip();
                String url = hit.path("url").asText("").strip();
                String oid = hit.path("objectID").asText("").strip();
                if (url.isEmpty() && !oid.isEmpty()) url = "https://news.ycombinator.com/item?id=" + oid;
                if (url.isEmpty()) continue;
                out.add(new String[]{title, url});
            }
        } catch (Exception ignored) { }
        return out;
    }

    /** Parse RSS 2.0 ({@code <item>}) or Atom 1.0 ({@code <entry>}) XML safely with XXE disabled. */
    public static List<String[]> parseFeedXml(String xml, int limit) {
        List<String[]> out = new ArrayList<>();
        if (xml == null || xml.isBlank()) return out;
        try {
            DocumentBuilderFactory f = DocumentBuilderFactory.newInstance();
            f.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            f.setXIncludeAware(false);
            f.setExpandEntityReferences(false);
            f.setNamespaceAware(true);
            Document doc = f.newDocumentBuilder().parse(new ByteArrayInputStream(xml.getBytes(StandardCharsets.UTF_8)));

            // RSS 2.0 <item>
            NodeList items = doc.getElementsByTagName("item");
            for (int i = 0; i < items.getLength() && out.size() < limit; i++) {
                Element it = (Element) items.item(i);
                String title = clean(childText(it, "title"));
                String link = clean(childText(it, "link"));
                if (link.isEmpty()) link = clean(childText(it, "guid"));
                if (isHttp(link)) out.add(new String[]{title, link});
            }
            if (!out.isEmpty()) return out;

            // Atom 1.0 <entry> (used by Atom feeds, arXiv API, and GitHub Releases)
            NodeList entries = doc.getElementsByTagNameNS("*", "entry");
            if (entries.getLength() == 0) entries = doc.getElementsByTagName("entry");
            for (int i = 0; i < entries.getLength() && out.size() < limit; i++) {
                Element en = (Element) entries.item(i);
                String title = clean(childText(en, "title"));
                String link = atomLink(en);
                if (link.isEmpty()) link = clean(childText(en, "id"));
                if (isHttp(link)) out.add(new String[]{title, link});
            }
        } catch (Exception ignored) { }
        return out;
    }

    private static String atomLink(Element entry) {
        String fallback = "";
        NodeList kids = entry.getChildNodes();
        for (int i = 0; i < kids.getLength(); i++) {
            if (!(kids.item(i) instanceof Element el)) continue;
            String local = el.getLocalName() != null ? el.getLocalName() : el.getTagName();
            if (!"link".equals(local)) continue;
            String href = el.getAttribute("href").strip();
            if (href.isEmpty()) href = el.getTextContent().strip();
            if (!isHttp(href)) continue;
            String rel = el.getAttribute("rel").strip();
            if (rel.isEmpty() || "alternate".equalsIgnoreCase(rel)) return href;
            if (fallback.isEmpty()) fallback = href;
        }
        return fallback;
    }

    private static String childText(Element parent, String localName) {
        NodeList kids = parent.getChildNodes();
        for (int i = 0; i < kids.getLength(); i++) {
            if (!(kids.item(i) instanceof Element el)) continue;
            String local = el.getLocalName() != null ? el.getLocalName() : el.getTagName();
            if (localName.equals(local)) return el.getTextContent();
        }
        return "";
    }

    private static String clean(String s) {
        return s == null ? "" : s.replaceAll("\\s+", " ").strip();
    }

    private static boolean isHttp(String url) {
        if (url == null || url.isBlank()) return false;
        String low = url.toLowerCase(Locale.ROOT);
        return low.startsWith("http://") || low.startsWith("https://");
    }

    private static String readFeed(String url, boolean userSuppliedUrl) throws Exception {
        Function<String, String> test = reader;
        if (test != null) return test.apply(url);
        if (userSuppliedUrl) {
            Fetch.Result r = Fetch.get(url, Duration.ofSeconds(30), Fetch.Policy.DEFAULT);
            return r != null && r.status() >= 200 && r.status() < 300
                    ? new String(r.body(), StandardCharsets.UTF_8) : null;
        }
        HttpRequest req = HttpRequest.newBuilder(URI.create(url))
                .timeout(Duration.ofSeconds(20))
                .header("User-Agent", UA)
                .header("Accept", "application/atom+xml, application/rss+xml, application/xml, application/json")
                .GET().build();
        HttpResponse<String> r = Stopping.send(HTTP, req, HttpResponse.BodyHandlers.ofString(),
                Duration.ofSeconds(20), "the channel feed at " + URI.create(url).getHost());
        return r.statusCode() == 200 ? r.body() : null;
    }
}
