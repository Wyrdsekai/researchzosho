package org.researchzosho.tools;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.researchzosho.Config;
import org.researchzosho.Stopping;
import org.researchzosho.Version;
import org.researchzosho.librarian.Citations;

import java.net.URI;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Legal open-access paywall rescue for scholarly papers: when a publisher URL answers with a
 * paywall or access error (401/402/403/451 or login wall) and a DOI is known from the URL or
 * HTML metadata, look up a legal open-access copy via keyless public resolvers in order:
 * OpenAlex ({@code best_oa_location}), Unpaywall, Europe PMC, and optionally CORE when
 * {@code RESEARCHZOSHO_CORE_API_KEY} is configured.
 *
 * <p>Resolvers only locate candidate URLs; every returned OA URL is fetched through
 * {@link PageCheck#fetch} so full SSRF checks, refused-source rules, site lists, and content
 * checks apply identically to ordinary web fetches. The manuscript version
 * ({@code publishedVersion}, {@code acceptedVersion}, {@code submittedVersion}) is always
 * preserved and disclosed.
 */
public final class OpenAccess {

    private OpenAccess() { }

    private static final ObjectMapper M = new ObjectMapper();
    private static final HttpClient HTTP = Outbound.client(HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(8)).build());
    private static final String UA = "ResearchZosho/" + Version.string() + " (a research library; https://researchzosho.org; mailto:support@researchzosho.org)";
    public static final String CORE_KEY = "RESEARCHZOSHO_CORE_API_KEY";
    public static final AtomicInteger RESCUES_FOUND = new AtomicInteger();

    /** Standard OA version vocabulary. */
    public static final String PUBLISHED = "publishedVersion";
    public static final String ACCEPTED = "acceptedVersion";
    public static final String SUBMITTED = "submittedVersion";

    /** Test seam: replaces outbound HTTP GETs when non-null. */
    static volatile Function<String, String> reader = null;

    /** One legal open-access copy located for a DOI. */
    public record Copy(String url, String source, String version, String doi, String venue, String license) {
        /** Plain-language disclosure of the OA source and manuscript version. */
        public String disclosure() {
            String verNote = switch (version == null ? "" : version) {
                case PUBLISHED -> "publishedVersion — publisher version of record";
                case ACCEPTED -> "acceptedVersion — author accepted manuscript, not the publisher's typeset version";
                case SUBMITTED -> "submittedVersion — preprint prior to peer review";
                default -> "manuscript version unspecified";
            };
            StringBuilder sb = new StringBuilder("open-access copy via ").append(source)
                    .append(" (").append(verNote).append(')');
            if (doi != null && !doi.isBlank()) sb.append(", doi:").append(doi);
            if (license != null && !license.isBlank()) sb.append(", license ").append(license);
            return sb.toString();
        }

        /** Frontmatter key/value metadata stamped onto the captured raw file for scholarly filtering. */
        public Map<String, String> rawMetadata() {
            Map<String, String> m = new LinkedHashMap<>();
            if (doi != null && !doi.isBlank()) m.put("doi", doi);
            if (version != null && !version.isBlank()) m.put("oa_version", version);
            if (source != null && !source.isBlank()) m.put("oa_source", source);
            if (venue != null && !venue.isBlank()) m.put("venue", venue);
            if (url != null && !url.isBlank()) m.put("oa_url", url);
            return m;
        }
    }

    private static final Pattern[] META_DOI = {
        Pattern.compile("(?is)<meta[^>]+(?:name|property)=[\"'](?:citation_doi|dc\\.identifier|dcterms\\.identifier|prism\\.doi|bepress_citation_doi|scheme\\.doi)[\"'][^>]+content=[\"']([^\"']{6,160})[\"']"),
        Pattern.compile("(?is)<meta[^>]+content=[\"']([^\"']{6,160})[\"'][^>]+(?:name|property)=[\"'](?:citation_doi|dc\\.identifier|dcterms\\.identifier|prism\\.doi|bepress_citation_doi)[\"']"),
        Pattern.compile("(?is)\\bdata-doi=[\"']([^\"']{6,160})[\"']"),
        Pattern.compile("(?is)\"(?:doi|DOI|sameAs)\"\\s*:\\s*\"((?:https?://(?:dx\\.)?doi\\.org/|doi:\\s*)?10\\.\\d{4,9}/[^\"\\s]{2,140})\"")
    };

    private static final Pattern[] URL_DOI = {
        Pattern.compile("(?i)/doi/(?:(?:abs|full|pdf|epdf|pdfdirect|citedby|references|suppl|metrics|book)/)?(10\\.\\d{4,9}/[^\\s?#\"'<>]+)"),
        Pattern.compile("(?i)/articles?/(10\\.\\d{4,9}/[^\\s?#\"'<>]+)"),
        Pattern.compile("(?i)[?&]doi=(10\\.\\d{4,9}/[^&#\\s\"'<>]+)")
    };

    private static final Pattern URL_DOI_TRAILING_VIEW = Pattern.compile("(?i)/(?:full|abstract|abs|pdf|epdf|pdfdirect|references|citedby|metrics|meta|download)$");

    private static final Pattern[] PREVIEW_MARKERS = {
        Pattern.compile("(?i)this is a preview of subscription content"),
        Pattern.compile("(?i)you (?:currently )?do not have access to this (?:content|article|full[- ]?text|paper|chapter)"),
        Pattern.compile("(?i)get full access to this article"),
        Pattern.compile("(?i)get access to the full version of this (?:article|paper|chapter)"),
        Pattern.compile("(?i)rent or buy this article"),
        Pattern.compile("(?i)purchase (?:instant )?access to (?:this article|the full)"),
        Pattern.compile("(?i)(?:sign|log) ?in to (?:read|view|access) the full (?:text|article)"),
        Pattern.compile("(?i)subscribe to read the full (?:article|text|paper)")
    };
    private static final Pattern INSTITUTION_ACCESS = Pattern.compile("(?i)access (?:via|through) your institution");
    private static final Pattern PURCHASE_OPTIONS = Pattern.compile("(?i)\\b(?:buy article pdf|access options|purchase pdf|buy this article|subscribe to)\\b");

    private static final Pattern[] META_VENUE = {
        Pattern.compile("(?is)<meta[^>]+(?:name|property)=[\"'](?:citation_journal_title|citation_conference_title|citation_book_title|prism\\.publicationName)[\"'][^>]+content=[\"']([^\"']{2,200})[\"']"),
        Pattern.compile("(?is)<meta[^>]+content=[\"']([^\"']{2,200})[\"'][^>]+(?:name|property)=[\"'](?:citation_journal_title|citation_conference_title|citation_book_title|prism\\.publicationName)[\"']")
    };

    private static final Pattern BARE_DOI = Pattern.compile("(10\\.\\d{4,9}/[^\\s\"'<>)\\]]+)");

    /** Normalize a DOI string (strip resolver URL or {@code doi:} prefix and trailing punctuation), or "" when invalid. */
    public static String normalizeDoi(String raw) {
        if (raw == null || raw.isBlank()) return "";
        String s = Entities.decode(raw).strip();
        s = s.replaceFirst("(?i)^https?://(?:dx\\.)?doi\\.org/", "");
        s = s.replaceFirst("(?i)^doi:\\s*", "");
        Matcher m = BARE_DOI.matcher(s);
        if (!m.find()) return "";
        String d = m.group(1).replaceAll("[.,;:\\])>]+$", "");
        int slash = d.indexOf('/');
        return slash > 4 && slash < d.length() - 1 ? d : "";
    }

    /** Extract a normalized DOI from a resolver or publisher URL path (e.g. {@code /doi/10.xxxx/...}, {@code /article/10.xxxx/...}), or "" when absent. */
    public static String extractDoiFromUrl(String url) {
        if (url == null || url.isBlank()) return "";
        String id = Citations.identify(url);
        if (id != null && id.startsWith("doi:")) {
            String n = normalizeDoi(id.substring(4));
            if (!n.isEmpty()) return n;
        }
        String candidate = url;
        if (candidate.contains("%2F") || candidate.contains("%2f")) {
            try { candidate = URLDecoder.decode(candidate, StandardCharsets.UTF_8); } catch (Exception ignored) { }
        }
        for (Pattern p : URL_DOI) {
            Matcher m = p.matcher(candidate);
            if (m.find()) {
                String raw = m.group(1);
                String stripped = URL_DOI_TRAILING_VIEW.matcher(raw).replaceFirst("");
                String n = normalizeDoi(stripped.indexOf('/') > 4 && stripped.indexOf('/') < stripped.length() - 1 ? stripped : raw);
                if (!n.isEmpty()) return n;
            }
        }
        return "";
    }

    /** Extract a normalized DOI from {@code url} or scholarly meta tags in {@code html}, or "" when absent. */
    public static String extractDoi(String url, String html) {
        return extractDoi(url, "", html);
    }

    /** Extract a normalized DOI from {@code requestedUrl} (before redirects), {@code finalUrl} (after redirects), or scholarly meta tags in {@code html}. */
    public static String extractDoi(String requestedUrl, String finalUrl, String html) {
        String n = extractDoiFromUrl(requestedUrl);
        if (!n.isEmpty()) return n;
        n = extractDoiFromUrl(finalUrl);
        if (!n.isEmpty()) return n;
        if (html == null || html.isBlank()) return "";
        String head = html.length() > 120_000 ? html.substring(0, 120_000) : html;
        for (Pattern p : META_DOI) {
            Matcher m = p.matcher(head);
            while (m.find()) {
                String found = normalizeDoi(m.group(1));
                if (!found.isEmpty()) return found;
            }
        }
        return "";
    }

    /**
     * Whether extracted text from an HTTP 200 scholarly publisher page is an abstract-only subscription preview
     * rather than the full article. Only consulted when a DOI is already known for the page.
     */
    public static boolean isSubscriptionPreview(String text) {
        if (text == null || text.isBlank()) return false;
        String head = text.length() > 10_000 ? text.substring(0, 10_000) : text;
        for (Pattern p : PREVIEW_MARKERS) {
            if (p.matcher(head).find()) return true;
        }
        return INSTITUTION_ACCESS.matcher(head).find() && PURCHASE_OPTIONS.matcher(head).find();
    }

    /** Extract journal/conference venue from scholarly HTML meta tags, or "" when absent. */
    public static String extractVenue(String html) {
        if (html == null || html.isBlank()) return "";
        String head = html.length() > 120_000 ? html.substring(0, 120_000) : html;
        for (Pattern p : META_VENUE) {
            Matcher m = p.matcher(head);
            if (m.find()) {
                String v = Entities.decode(m.group(1)).replaceAll("\\s+", " ").strip();
                if (!v.isEmpty()) return v.length() > 180 ? v.substring(0, 180) : v;
            }
        }
        return "";
    }

    /** Normalize an OA manuscript version string to the standard vocabulary, or "" when unknown. */
    public static String normalizeVersion(String raw) {
        if (raw == null || raw.isBlank()) return "";
        String s = raw.strip().toLowerCase(Locale.ROOT).replaceAll("[\\s_-]+", "");
        if (s.equals("publishedversion") || s.equals("published") || s.equals("vor") || s.equals("versionofrecord")) return PUBLISHED;
        if (s.equals("acceptedversion") || s.equals("accepted") || s.equals("aam") || s.equals("acceptedmanuscript")) return ACCEPTED;
        if (s.equals("submittedversion") || s.equals("submitted") || s.equals("preprint") || s.equals("authororiginal")) return SUBMITTED;
        return "";
    }

    /** Look up a legal open-access copy for {@code url} (extracting DOI from URL or HTML). Returns null when none found. */
    public static Copy find(String url, String html) {
        String doi = extractDoi(url, html);
        if (doi.isEmpty()) return null;
        return findByDoi(doi);
    }

    /** Look up a legal open-access copy for a normalized DOI across OpenAlex, Unpaywall, Europe PMC, and optional CORE. */
    public static Copy findByDoi(String rawDoi) {
        String doi = normalizeDoi(rawDoi);
        if (doi.isEmpty()) return null;
        Copy c = fromOpenAlex(doi);
        if (c != null) return c;
        c = fromUnpaywall(doi);
        if (c != null) return c;
        c = fromEuropePmc(doi);
        if (c != null) return c;
        return fromCore(doi);
    }

    /** Look up all candidate legal open-access copies for a requested/final URL and HTML, ordered best-first and deduplicated by URL. */
    public static List<Copy> findAll(String requestedUrl, String finalUrl, String html) {
        String doi = extractDoi(requestedUrl, finalUrl, html);
        if (doi.isEmpty()) return List.of();
        return findAllByDoi(doi);
    }

    /** Look up ordered, URL-deduplicated legal open-access copies for a DOI across OpenAlex, Unpaywall, Europe PMC, and optional CORE. */
    public static List<Copy> findAllByDoi(String rawDoi) {
        String doi = normalizeDoi(rawDoi);
        if (doi.isEmpty()) return List.of();
        List<Copy> out = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        addAllUnique(out, seen, doi, fromOpenAlexAll(doi));
        if (distinctHosts(out) < 2) addAllUnique(out, seen, doi, fromUnpaywallAll(doi));
        if (distinctHosts(out) < 2) addAllUnique(out, seen, doi, fromEuropePmcAll(doi));
        if (out.isEmpty()) {
            Copy c = fromCore(doi);
            if (c != null) addAllUnique(out, seen, doi, List.of(c));
        }
        return out;
    }

    private static void addAllUnique(List<Copy> out, Set<String> seen, String doi, List<Copy> more) {
        for (Copy c : more) {
            if (c == null || !isHttpUrl(c.url())) continue;
            if (isSelfDoiResolver(c.url(), doi)) continue;
            if (seen.add(c.url().strip().toLowerCase(Locale.ROOT))) out.add(c);
        }
    }

    private static boolean isSelfDoiResolver(String url, String doi) {
        try {
            String host = URI.create(url.strip()).getHost();
            if (host == null) return false;
            String h = host.toLowerCase(Locale.ROOT);
            if (!h.equals("doi.org") && !h.endsWith(".doi.org")) return false;
            return doi.equalsIgnoreCase(normalizeDoi(url));
        } catch (Exception e) { return false; }
    }

    private static int distinctHosts(List<Copy> copies) {
        Set<String> hosts = new LinkedHashSet<>();
        for (Copy c : copies) {
            try {
                String h = URI.create(c.url()).getHost();
                if (h != null && !h.isBlank()) hosts.add(h.toLowerCase(Locale.ROOT));
            } catch (Exception ignored) { }
        }
        return hosts.size();
    }

    static Copy fromOpenAlex(String doi) {
        List<Copy> all = fromOpenAlexAll(doi);
        return all.isEmpty() ? null : all.get(0);
    }

    static List<Copy> fromOpenAlexAll(String doi) {
        try {
            String url = "https://api.openalex.org/works/https://doi.org/" + URLEncoder.encode(doi, StandardCharsets.UTF_8)
                    + "?mailto=support@researchzosho.org";
            String body = get(url, null);
            return body == null ? List.of() : parseOpenAlexAll(body, doi);
        } catch (Stopping.Requested stop) { throw stop; }
        catch (Exception e) { return List.of(); }
    }

    static Copy parseOpenAlex(String json, String doi) {
        List<Copy> all = parseOpenAlexAll(json, doi);
        return all.isEmpty() ? null : all.get(0);
    }

    static List<Copy> parseOpenAlexAll(String json, String doi) {
        List<Copy> out = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        try {
            JsonNode root = M.readTree(json);
            String primaryVenue = root.path("primary_location").path("source").path("display_name").asText("").strip();
            addOpenAlexLocation(out, seen, root.path("best_oa_location"), doi, primaryVenue, true);
            JsonNode locs = root.path("locations");
            if (locs.isArray()) {
                for (JsonNode loc : locs) {
                    if (loc.path("is_oa").asBoolean(false)) {
                        addOpenAlexLocation(out, seen, loc, doi, primaryVenue, false);
                    }
                }
            }
        } catch (Exception ignored) { }
        return out;
    }

    private static void addOpenAlexLocation(List<Copy> out, Set<String> seen, JsonNode loc, String doi, String primaryVenue, boolean includeLandingAfterPdf) {
        if (loc == null || loc.isMissingNode() || loc.isNull()) return;
        String version = normalizeVersion(loc.path("version").asText(""));
        String venue = !primaryVenue.isEmpty() ? primaryVenue : loc.path("source").path("display_name").asText("").strip();
        String license = loc.path("license").asText("").strip();
        String pdf = loc.path("pdf_url").asText("").strip();
        String landing = loc.path("landing_page_url").asText("").strip();
        if (isHttpUrl(pdf) && seen.add(pdf.toLowerCase(Locale.ROOT))) {
            out.add(new Copy(pdf, "OpenAlex", version, doi, venue, license));
        }
        if ((includeLandingAfterPdf || !isHttpUrl(pdf)) && isHttpUrl(landing) && seen.add(landing.toLowerCase(Locale.ROOT))) {
            out.add(new Copy(landing, "OpenAlex", version, doi, venue, license));
        }
    }

    static Copy fromUnpaywall(String doi) {
        List<Copy> all = fromUnpaywallAll(doi);
        return all.isEmpty() ? null : all.get(0);
    }

    static List<Copy> fromUnpaywallAll(String doi) {
        try {
            String url = "https://api.unpaywall.org/v2/" + URLEncoder.encode(doi, StandardCharsets.UTF_8)
                    + "?email=support@researchzosho.org";
            String body = get(url, null);
            return body == null ? List.of() : parseUnpaywallAll(body, doi);
        } catch (Stopping.Requested stop) { throw stop; }
        catch (Exception e) { return List.of(); }
    }

    static Copy parseUnpaywall(String json, String doi) {
        List<Copy> all = parseUnpaywallAll(json, doi);
        return all.isEmpty() ? null : all.get(0);
    }

    static List<Copy> parseUnpaywallAll(String json, String doi) {
        List<Copy> out = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        try {
            JsonNode root = M.readTree(json);
            if (!root.path("is_oa").asBoolean(false) && root.path("best_oa_location").isMissingNode()) return out;
            String venue = root.path("journal_name").asText("").strip();
            addUnpaywallLocation(out, seen, root.path("best_oa_location"), doi, venue, true);
            JsonNode locs = root.path("oa_locations");
            if (locs.isArray()) {
                for (JsonNode loc : locs) addUnpaywallLocation(out, seen, loc, doi, venue, false);
            }
        } catch (Exception ignored) { }
        return out;
    }

    private static void addUnpaywallLocation(List<Copy> out, Set<String> seen, JsonNode loc, String doi, String venue, boolean includeLandingAfterPdf) {
        if (loc == null || loc.isMissingNode() || loc.isNull()) return;
        String version = normalizeVersion(loc.path("version").asText(""));
        String license = loc.path("license").asText("").strip();
        String pdf = loc.path("url_for_pdf").asText("").strip();
        String landing = loc.path("url_for_landing_page").asText("").strip();
        if (landing.isEmpty()) landing = loc.path("url").asText("").strip();
        if (isHttpUrl(pdf) && seen.add(pdf.toLowerCase(Locale.ROOT))) {
            out.add(new Copy(pdf, "Unpaywall", version, doi, venue, license));
        }
        if ((includeLandingAfterPdf || !isHttpUrl(pdf)) && isHttpUrl(landing) && seen.add(landing.toLowerCase(Locale.ROOT))) {
            out.add(new Copy(landing, "Unpaywall", version, doi, venue, license));
        }
    }

    static Copy fromEuropePmc(String doi) {
        List<Copy> all = fromEuropePmcAll(doi);
        return all.isEmpty() ? null : all.get(0);
    }

    static List<Copy> fromEuropePmcAll(String doi) {
        try {
            String q = URLEncoder.encode("DOI:\"" + doi + "\"", StandardCharsets.UTF_8);
            String url = "https://www.ebi.ac.uk/europepmc/webservices/rest/search?query=" + q + "&format=json&resultType=core&pageSize=1";
            String body = get(url, null);
            return body == null ? List.of() : parseEuropePmcAll(body, doi);
        } catch (Stopping.Requested stop) { throw stop; }
        catch (Exception e) { return List.of(); }
    }

    static Copy parseEuropePmc(String json, String doi) {
        List<Copy> all = parseEuropePmcAll(json, doi);
        return all.isEmpty() ? null : all.get(0);
    }

    static List<Copy> parseEuropePmcAll(String json, String doi) {
        List<Copy> out = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        try {
            JsonNode results = M.readTree(json).path("resultList").path("result");
            if (!results.isArray() || results.isEmpty()) return out;
            JsonNode item = results.get(0);
            String venue = item.path("journalInfo").path("journal").path("title").asText("").strip();
            String version = "PPR".equalsIgnoreCase(item.path("source").asText("")) ? SUBMITTED : PUBLISHED;
            List<String> pdfs = new ArrayList<>(), htmls = new ArrayList<>();
            for (JsonNode ft : item.path("fullTextUrlList").path("fullTextUrl")) {
                String avail = ft.path("availabilityCode").asText("");
                String docStyle = ft.path("documentStyle").asText("").toLowerCase(Locale.ROOT);
                String u = ft.path("url").asText("").strip();
                if (!isHttpUrl(u)) continue;
                boolean open = "OA".equalsIgnoreCase(avail) || "F".equalsIgnoreCase(avail)
                        || "Open access".equalsIgnoreCase(ft.path("availability").asText(""));
                if (!open) continue;
                if ("pdf".equals(docStyle)) pdfs.add(u);
                else htmls.add(u);
            }
            for (String u : pdfs) if (seen.add(u.toLowerCase(Locale.ROOT))) out.add(new Copy(u, "Europe PMC", version, doi, venue, ""));
            for (String u : htmls) if (seen.add(u.toLowerCase(Locale.ROOT))) out.add(new Copy(u, "Europe PMC", version, doi, venue, ""));
            String pmcid = item.path("pmcid").asText("").strip();
            if (!pmcid.isEmpty() && ("Y".equalsIgnoreCase(item.path("isOpenAccess").asText("")) || "Y".equalsIgnoreCase(item.path("inPMC").asText("")))) {
                String u = "https://europepmc.org/articles/" + pmcid;
                if (seen.add(u.toLowerCase(Locale.ROOT))) out.add(new Copy(u, "Europe PMC", version, doi, venue, ""));
            }
        } catch (Exception ignored) { }
        return out;
    }

    static Copy fromCore(String doi) {
        String key = Config.get(CORE_KEY, "");
        if (key == null || key.isBlank()) return null;
        try {
            String q = URLEncoder.encode("doi:\"" + doi + "\"", StandardCharsets.UTF_8);
            String url = "https://api.core.ac.uk/v3/search/works?q=" + q + "&limit=1";
            String body = get(url, "Bearer " + key.strip());
            return body == null ? null : parseCore(body, doi);
        } catch (Stopping.Requested stop) { throw stop; }
        catch (Exception e) { return null; }
    }

    static Copy parseCore(String json, String doi) {
        try {
            JsonNode results = M.readTree(json).path("results");
            if (!results.isArray() || results.isEmpty()) return null;
            JsonNode item = results.get(0);
            String oaUrl = item.path("downloadUrl").asText("").strip();
            if (!isHttpUrl(oaUrl)) {
                for (JsonNode u : item.path("sourceFulltextUrls")) {
                    String s = u.asText("").strip();
                    if (isHttpUrl(s)) { oaUrl = s; break; }
                }
            }
            if (!isHttpUrl(oaUrl)) return null;
            String venue = "";
            JsonNode journals = item.path("journals");
            if (journals.isArray() && !journals.isEmpty()) venue = journals.get(0).path("title").asText("").strip();
            return new Copy(oaUrl, "CORE", "", doi, venue, "");
        } catch (Exception e) { return null; }
    }

    private static boolean isHttpUrl(String url) {
        if (url == null || url.isBlank()) return false;
        String lower = url.toLowerCase(Locale.ROOT);
        return lower.startsWith("http://") || lower.startsWith("https://");
    }

    private static String get(String url, String authHeader) throws Exception {
        Function<String, String> test = reader;
        if (test != null) return test.apply(url);
        HttpRequest.Builder req = HttpRequest.newBuilder(URI.create(url))
                .timeout(Duration.ofSeconds(15))
                .header("User-Agent", UA)
                .header("Accept", "application/json");
        if (authHeader != null && !authHeader.isBlank()) req.header("Authorization", authHeader);
        HttpResponse<String> r = Stopping.send(HTTP, req.GET().build(), HttpResponse.BodyHandlers.ofString(),
                Duration.ofSeconds(15), "the open-access index at " + URI.create(url).getHost());
        return r.statusCode() == 200 ? r.body() : null;
    }
}
