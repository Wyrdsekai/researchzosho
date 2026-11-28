package org.researchzosho.tools;

import org.researchzosho.drive.Gated;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.LinkedHashMap;
import java.util.HashMap;
import java.util.Map;
import org.researchzosho.Config;
import org.researchzosho.Stopping;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.researchzosho.librarian.Fence;
import org.researchzosho.librarian.SearchLog;
import org.researchzosho.librarian.Searx;
import org.researchzosho.librarian.SourceRules;
import org.researchzosho.librarian.SourceTier;
import org.researchzosho.librarian.Untrusted;
/**
 * Web search via a self-hosted SearXNG meta-search instance (keyless, aggregates many engines — fits
 * CodeZaiku's self-hosted ethos: local model, local embeddings, local search). Returns a compact ranked list
 * of {title, url, snippet} for the research loop to triage before fetching.
 *
 * <p>Endpoint from {@code RESEARCHZOSHO_SEARXNG} (default {@code http://localhost:8888}); the instance must have
 * {@code json} in its {@code search.formats}.
 */
public final class WebSearchTool implements Tool {

    /** Session-wide count of degraded-backend events — the acquisitions gate diffs this around a
     *  run to judge the run's SUBSTRATE (a refused draft names infrastructure, not the model).
     *  Same pattern as DriveClient's SESSION_*_TOKENS. Shared across parallel fan workers on
     *  purpose: the gate judges the whole run's substrate, not one worker's. */
    public static final AtomicInteger DEGRADED_EVENTS =
            new AtomicInteger();

    private static final ObjectMapper M = new ObjectMapper();
    private static final HttpClient HTTP = Outbound.client(HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .followRedirects(HttpClient.Redirect.NORMAL).build());

    // Repetition guard (see WebFetchTool): don't let a fixating model re-run the identical query.
    private final Set<String> queried = new HashSet<>();
    private final SearchSteer steer = new SearchSteer();

    /** The steerer, for the loop's early-finish hook and the run summary. */
    public SearchSteer steer() { return steer; }

    /** The question, so the steerer can name the language axis. */
    public WebSearchTool focus(String question) {
        steer.focus(question);
        return this;
    }

    /** Which lists take results out before the model sees them: the run's, or {@link Fetch.Policy#DEFAULT}, both lists. */
    private volatile Fetch.Policy policy = Fetch.Policy.DEFAULT;

    /** The run's lists: a run whose person let in what the site list leaves out sees those results. */
    public WebSearchTool policy(Fetch.Policy p) { this.policy = p == null ? Fetch.Policy.DEFAULT : p; return this; }

    /** Whether this search asks only what costs nobody anything: SearXNG and the built-in fallback, never a paid place. */
    private volatile boolean keyless;

    /**
     * This search without the paid places, whatever keys the library holds: no Exa or Tavily first, no Serper, SerpApi or Brave; SearXNG
     * and then the built-in fallback answer. A bench searches this way, so that a measurement spends nobody's allowance.
     */
    public WebSearchTool keyless() { this.keyless = true; return this; }

    /** The most results one search of this tool gives: twenty, as a model reads them, unless a caller that reads them by machine raises it. */
    private volatile int most = 20;

    /**
     * This search with up to {@code rows} results where the place gives that many: SearXNG gathers forty or fifty from its engines and
     * the first twenty are the ones most engines agree on. A program that enumerates takes them all; the paid places give twenty at most.
     */
    public WebSearchTool upTo(int rows) { this.most = Math.max(1, Math.min(rows, 100)); return this; }

    /**
     * The lines that say how many results were left out and why: the person's refused-sources list, and the site list. Nothing of what
     * was left out is shown.
     */
    static String leftOutLines(int refused, int listed) {
        StringBuilder b = new StringBuilder();
        if (refused > 0) b.append("(").append(refused).append(" result(s) left out: on the person's refused-sources list)\n");
        if (listed > 0) b.append("(").append(listed).append(" result(s) left out: on ").append(Fetch.SITE_LIST_NAME).append(")\n");
        return b.toString();
    }

    /** Append the steerer's note (if any) to a formatted result; hosts parsed from its url lines. */
    private String steered(String query, String result) {
        var urls = new ArrayList<String>();
        for (String line : result.split("\n")) if (line.startsWith("   http")) urls.add(line.strip());
        return result + steer.observe(query, urls);
    }
    // One strategy note per run (sparse — over-injection dilutes a weak model's attention).
    private boolean sweepNoted = false;

    /** ≥4 distinct capitalized terms ≈ several entities crammed into one query — engines AND terms
     *  together, so these return homepages or nothing (measured: 6 consecutive useless mega-queries). */
    private static boolean looksBatched(String query) {
        Set<String> caps = new HashSet<>();
        for (String w : query.split("[^A-Za-z]+"))
            if (w.length() > 2 && Character.isUpperCase(w.charAt(0))) caps.add(w);
        return caps.size() >= 4;
    }

    /** Whether a paid web search is set: a first place (Exa or Tavily), a Google key (Serper, SerpApi) or a Brave key. */
    public static boolean paidSet() { return !firstPlace().isEmpty() || googleConfigured() || !blank(Config.get("RESEARCHZOSHO_BRAVE_KEY")); }

    /** How {@link #ANSWERED} names the built-in fallback. */
    public static final String FALLBACK_NAME = "the built-in fallback";

    /** Session-wide count of searches that found NO backend at all (SearXNG down, no Brave key, fallback off): the report says so. */
    public static final AtomicInteger UNREACHABLE = new AtomicInteger();
    /** Which backend answered, session-wide: the report says which one a run searched through. */
    public static final AtomicInteger BRAVE_USED = new AtomicInteger(),
            SEARXNG_USED = new AtomicInteger(), FALLBACK_USED = new AtomicInteger(), SERPER_USED = new AtomicInteger(), SERPAPI_USED = new AtomicInteger();
    /** The Google rungs' addresses; a test points them at its own server. */
    public static final Map<String, String> GOOGLE = new HashMap<>();
    static { GOOGLE.put("serper", "https://google.serper.dev/search"); GOOGLE.put("serper_resolve", "https://google.serper.dev/resolve"); GOOGLE.put("serpapi", "https://serpapi.com/search.json"); }
    public static final String SERPER_KEY = "RESEARCHZOSHO_SERPER_KEY", SERPAPI_KEY = "RESEARCHZOSHO_SERPAPI_KEY";
    /** The names the tally and the monthly limits count the paid rungs under. */
    public static final String SERPER = "Serper", SERPAPI = "SerpApi", BRAVE = "Brave";
    /** The settings that hold their monthly limits; there is none unless one is set. */
    public static final String SERPER_LIMIT = "RESEARCHZOSHO_SERPER_MONTHLY_LIMIT", SERPAPI_LIMIT = "RESEARCHZOSHO_SERPAPI_MONTHLY_LIMIT", BRAVE_LIMIT = "RESEARCHZOSHO_BRAVE_MONTHLY_LIMIT";
    /** Brave's address; a test points it at its own server. */
    public static final Map<String, String> BRAVE_API = new HashMap<>();
    static { BRAVE_API.put("search", "https://api.search.brave.com/res/v1/web/search"); BRAVE_API.put("images", "https://api.search.brave.com/res/v1/images/search"); }
    /** The paid rungs this tool has said are at their month's limit: each is said once, at the end of the first answer that went past it. */
    private final Set<String> limitSaid = ConcurrentHashMap.newKeySet();

    /**
     * A paid rung's call may go: true, reserved until it is settled; false when the month's limit is reached, and then the sentence that
     * says so joins {@code said} the first time this tool goes past it, and the ladder carries on.
     */
    private boolean reserve(String service, List<String> said) {
        if (SearchTally.reserve(service)) return true;
        if (limitSaid.add(service)) said.add(SearchTally.usedUp(service, service));
        return false;
    }
    /** Exa or Tavily first in every web search, when the keeper sets it (exa, tavily); unset or off, they answer only as places of their own. */
    public static final String WEB_FIRST = "RESEARCHZOSHO_WEB_FIRST";
    /** Searches the first rung answered, session-wide: the report counts them with the other keyed rungs. */
    public static final AtomicInteger FIRST_USED = new AtomicInteger();

    /** The paid place the keeper put first in the web search, "exa" or "tavily", when its key is set; "" otherwise. */
    public static String firstPlace() {
        String v = Config.get(WEB_FIRST);
        String w = v == null ? "" : v.strip().toLowerCase(Locale.ROOT);
        if (w.equals("exa") && ExaSearchTool.keySet()) return "exa";
        if (w.equals("tavily") && TavilySearchTool.keySet()) return "tavily";
        return "";
    }

    /**
     * The first rung: Exa or Tavily, when the keeper chose one and its month's limit allows; null to carry on down the ladder, which is
     * also what any failure of it does, so a search never dies with a paid service's billing.
     */
    private String firstRung(String query, int limit) {
        String which = firstPlace();
        if (which.isEmpty()) return null;
        if (which.equals("exa")) {
            ExaSearchTool.Answer a = ExaSearchTool.search(query, limit, safeSearch());
            if (!a.answered() || a.hits().isEmpty()) return null;
            FIRST_USED.incrementAndGet();
            return PlaceRows.render(query, " (Exa, the web by meaning, first in this library's web search)", a.hits(), limit, policy);
        }
        TavilySearchTool.Answer a = TavilySearchTool.search(query, limit, safeSearch());
        if (!a.answered() || a.hits().isEmpty()) return null;
        FIRST_USED.incrementAndGet();
        return PlaceRows.render(query, " (Tavily, first in this library's web search)", a.hits(), limit, policy);
    }
    /** Whether a Google rung is set: a Serper key or a SerpApi key. */
    public static boolean googleConfigured() { return !blank(Config.get(SERPER_KEY)) || !blank(Config.get(SERPAPI_KEY)); }
    static boolean blank(String s) { return s == null || s.isBlank(); }
    /** When SearXNG last failed to answer at all; for a minute after that the fallback is tried first, so a firewalled address does not cost 30 s per search. */
    private static volatile long searxDownAt;

    /** Whether this library is set to a SearXNG of its own (RESEARCHZOSHO_SEARXNG), rather than the default address. */
    public static boolean searxConfigured() { String e = Config.get("RESEARCHZOSHO_SEARXNG"); return e != null && !e.isBlank(); }
    /** Whether SearXNG failed to answer within the last hour. */
    public static boolean searxDownLately() { return searxDownAt > 0 && System.currentTimeMillis() - searxDownAt < 3_600_000L; }
    /** Forgets that SearXNG failed; for tests, so one that stops it leaves the next its own start. */
    static void searxUp() { searxDownAt = 0; }

    /** The built-in fallback (Wikipedia's search, no key, no install) is on unless RESEARCHZOSHO_FALLBACK_SEARCH=off. */
    public static boolean fallbackOn() { return fallbackOn(Config.get("RESEARCHZOSHO_FALLBACK_SEARCH")); }

    /** The same, of the setting's value: on when nothing is set. */
    static boolean fallbackOn(String v) { return v == null || !(v.equalsIgnoreCase("off") || v.equalsIgnoreCase("false") || v.equals("0")); }

    /**
     * The fallback: Wikipedia's own search API in the language of the query, plus the scholarly literature from
     * Crossref and OpenAlex. No key and no install, so it works on a fresh machine, and all three answer reliably.
     * Narrower than a web engine: encyclopedia pages, whose references a run can follow, and papers by DOI.
     * Measured 2026-09-09 before choosing it: DuckDuckGo's HTML page, the usual scraping fallback, answers the
     * second query from a home box with a CAPTCHA. Used only when Brave is not configured and SearXNG did not
     * answer. Returns null when nothing answers.
     */
    String fallbackSearch(String query, int limit) {
        if (!fallbackOn() || endpointOverride != null) return null;
        List<String[]> rows = new ArrayList<>();
        try {
            String lang = languageOf(query);
            String wiki = lang == null ? "en" : switch (lang) { case "ja", "zh", "ko", "ru", "ar", "th", "he", "el" -> lang; default -> "en"; };
            HttpResponse<String> resp = Stopping.send(HTTP, HttpRequest.newBuilder(URI.create("https://" + wiki + ".wikipedia.org/w/api.php?action=query&list=search&format=json&srlimit="
                            + Math.min(limit, 20) + "&srsearch=" + URLEncoder.encode(query, StandardCharsets.UTF_8)))
                    .timeout(Duration.ofSeconds(20))
                    .header("User-Agent", ScholarSearch.UA)
                    .header("Accept", "application/json").GET().build(), HttpResponse.BodyHandlers.ofString(), Duration.ofSeconds(20), "Wikipedia's search");
            if (resp.statusCode() == 200) rows.addAll(parseFallback(resp.body(), wiki));
        } catch (Stopping.Requested stop) { throw stop; }
        catch (Exception ignored) { }
        int half = Math.max(2, limit / 2);
        if (rows.size() > half) rows = new ArrayList<>(rows.subList(0, half));   // leave room for the papers
        for (ScholarSearch.Row r : ScholarSearch.merged(query, limit)) rows.add(new String[]{r.title(), r.url(), r.snippet()});
        if (rows.isEmpty()) return null;
        StringBuilder sb = new StringBuilder("results for \"" + query + "\" (built-in fallback: Wikipedia, then papers from Crossref and OpenAlex: follow the pages' references for primary sources):\n" + Fence.open("SEARCH RESULTS") + "\n");
        int shown = 0, refused = 0, listed = 0;
        var rules = SourceRules.live();
        for (String[] r : rows) {
            if (shown >= limit) break;
            if (policy.refused(r[1])) { refused++; continue; }
            if (policy.onSiteList(r[1])) { listed++; continue; }
            shown++;
            sb.append(shown).append(". ").append(Untrusted.line(r[0], 160)).append('\n')
              .append("   ").append(r[1]).append("  [").append(SourceTier.of(r[1])).append(rules.trusted(r[1]) ? ", trusted by the person" : "").append("]\n");
            if (!r[2].isEmpty()) sb.append("   ").append(Untrusted.line(r[2], 241)).append('\n');
        }
        sb.append(leftOutLines(refused, listed));
        sb.append(Fence.close("SEARCH RESULTS")).append('\n').append(Fence.rule("SEARCH RESULTS")).append('\n');
        FALLBACK_USED.incrementAndGet();
        SearchTally.count("the built-in fallback", 0);
        return sb.toString();
    }

    /** {title, url, snippet} rows from Wikipedia's search JSON. */
    static List<String[]> parseFallback(String json, String wiki) {
        List<String[]> out = new ArrayList<>();
        try {
            for (JsonNode h : M.readTree(json).path("query").path("search")) {
                String title = h.path("title").asText("");
                if (title.isEmpty()) continue;
                String url = "https://" + wiki + ".wikipedia.org/wiki/" + URLEncoder.encode(title.replace(' ', '_'), StandardCharsets.UTF_8).replace("+", "%20").replace("%2F", "/").replace("%3A", ":").replace("%28", "(").replace("%29", ")").replace("%2C", ",");
                String snippet = untag(h.path("snippet").asText(""));
                if (snippet.length() > 240) snippet = snippet.substring(0, 240) + "…";
                out.add(new String[]{title, url, snippet});
            }
        } catch (Exception ignored) { }
        return out;
    }

    private static String untag(String s) {
        String t = s.replaceAll("<[^>]+>", "");
        StringBuilder sb = new StringBuilder();
        var m = Pattern.compile("&(#x[0-9a-fA-F]+|#[0-9]+|amp|lt|gt|quot|apos|nbsp);").matcher(t);
        while (m.find()) {
            String e = m.group(1); String rep;
            try {
                rep = switch (e) { case "amp" -> "&"; case "lt" -> "<"; case "gt" -> ">"; case "quot" -> "\""; case "apos" -> "'"; case "nbsp" -> " ";
                    default -> new String(Character.toChars(e.startsWith("#x") ? Integer.parseInt(e.substring(2), 16) : Integer.parseInt(e.substring(1)))); };
            } catch (Exception ex) { rep = m.group(0); }
            m.appendReplacement(sb, Matcher.quoteReplacement(rep));
        }
        m.appendTail(sb);
        return sb.toString().replaceAll("\\s+", " ").strip();
    }

    /** A test points the tool at a local server; production leaves this null. */
    static volatile String endpointOverride = null;

    public static String endpoint() {
        if (endpointOverride != null) return endpointOverride;
        String e = Config.get("RESEARCHZOSHO_SEARXNG");
        return (e == null || e.isBlank()) ? defaultEndpoint() : e.replaceAll("/+$", "");
    }

    /**
     * Where the tool searches when no SearXNG is set: this machine's own, at its usual port. The suite names a closed port instead
     * (the property researchzosho.searxng), as it does for the drive: a test that sets no search server of its own would otherwise
     * search the live web through whatever answers at the build machine's default address.
     */
    public static String defaultEndpoint() { return System.getProperty("researchzosho.searxng", "http://localhost:8888"); }

    /**
     * Brave Search API, first choice when a key is configured. Measured reason (2026-08-29,
     * first probe of each backend, same query): SearXNG's surviving free engine put spam at
     * ranks 1-2 with brave/ddg/startpage rate-limited or CAPTCHA'd; the Brave API returned the
     * paper, the official site and the dataset as its top three. Falls back to SearXNG on ANY
     * failure — a search tool that dies with its billing dies at the worst moment.
     * Returns null when Brave is unconfigured or unusable, and the caller falls through.
     */
    private String braveSearch(String query, int limit, List<String> said) {
        String key = Config.get("RESEARCHZOSHO_BRAVE_KEY");
        if (key == null || key.isBlank()) return null;
        if (!reserve(BRAVE, said)) return null;   // the month's limit is reached: SearXNG carries on
        boolean made = false;
        try {
            HttpResponse<String> resp = Stopping.send(HTTP, Gated.request(braveUrl(query, limit, safeSearch()))
                    .timeout(Duration.ofSeconds(20))
                    .header("Accept", "application/json")
                    .header("X-Subscription-Token", key.strip())
                    .GET().build(), HttpResponse.BodyHandlers.ofString(), Duration.ofSeconds(20), "Brave's search");
            if (resp.statusCode() != 200) return null;   // 401/429/5xx → SearXNG carries on
            made = true;   // Brave answered: the call counts against the plan, results or none
            JsonNode rs = M.readTree(resp.body()).path("web").path("results");
            if (!rs.isArray() || rs.isEmpty()) { PAID_EMPTY.set(BRAVE); return null; }   // an answer with nothing: the next rung is asked, and the caller can tell it from a failure
            BRAVE_USED.incrementAndGet();
            StringBuilder sb = new StringBuilder("results for \"" + query + "\":\n" + Fence.open("SEARCH RESULTS") + "\n");
            int shown = 0, refused = 0, listed = 0;
            var rules = SourceRules.live();
            for (int i = 0; i < rs.size() && shown < limit; i++) {
                JsonNode r = rs.get(i);
                String url = r.path("url").asText("");
                if (policy.refused(url)) { refused++; continue; }   // the person's refused list: never shown, never cited
                if (policy.onSiteList(url)) { listed++; continue; }   // Brave's moderate safe search lets adult sites through in web results
                String desc = r.path("description").asText("").replaceAll("<[^>]+>", "")
                        .replaceAll("\\s+", " ").strip();
                if (desc.length() > 240) desc = desc.substring(0, 240) + "…";
                shown++;
                sb.append(shown).append(". ").append(Untrusted.line(r.path("title").asText(""), 160)).append('\n')
                  .append("   ").append(url).append("  [").append(SourceTier.of(url)).append(rules.trusted(url) ? ", trusted by the person" : "").append("]\n");
                if (!desc.isEmpty()) sb.append("   ").append(Untrusted.line(desc, 241)).append('\n');
            }
            sb.append(leftOutLines(refused, listed));
            sb.append(Fence.close("SEARCH RESULTS")).append('\n').append(Fence.rule("SEARCH RESULTS")).append('\n');
            return sb.toString();
        } catch (Stopping.Requested stop) {
            throw stop;
        } catch (Exception e) {
            return null;
        } finally {
            SearchTally.settle(BRAVE, made, 0, 0);
        }
    }

    /**
     * Google's results through Serper (serper.dev), first when the person set a key: paid per search after the free credits, so only
     * a key the person put there turns it on. Since 2026-10-30 Google gives a program only the top three links at once; the rest come
     * as google.com/goto redirects, which Serper's free resolve call turns into the real addresses, sometimes after a short wait. A
     * link still unresolved is shown as the redirect with the site's readable name. Returns null when unset or unusable, and the caller falls through.
     */
    private String serperSearch(String query, int limit, List<String> said) {
        String key = Config.get(SERPER_KEY);
        if (blank(key)) return null;
        if (!reserve(SERPER, said)) return null;   // the month's limit is reached: the next rung carries on
        boolean made = false;
        int credits = 0;
        try {
            var body = M.createObjectNode().put("q", query).put("num", Math.min(Math.max(limit, 1), 20));
            String lang = languageOf(query);
            if (lang != null) body.put("hl", lang);
            HttpResponse<String> resp = Stopping.send(HTTP, Gated.request(GOOGLE.get("serper"))
                    .timeout(Duration.ofSeconds(20)).header("Accept", "application/json").header("Content-Type", "application/json").header("X-API-KEY", key.strip())
                    .POST(HttpRequest.BodyPublishers.ofString(M.writeValueAsString(body))).build(), HttpResponse.BodyHandlers.ofString(), Duration.ofSeconds(20), "Serper's search");
            if (resp.statusCode() != 200) return null;   // 401/403/429/5xx: the next rung carries on
            JsonNode answer = M.readTree(resp.body());
            made = true; credits = answer.path("credits").asInt(1);   // Serper answered and charged, results or none
            JsonNode rs = answer.path("organic");
            if (!rs.isArray() || rs.isEmpty()) { PAID_EMPTY.set(SERPER); return null; }   // an answer with nothing: the next rung is asked, and the caller can tell it from a failure
            List<String> urls = new ArrayList<>();
            for (JsonNode r : rs) urls.add(r.path("link").asText(""));
            List<String> gotos = new ArrayList<>();
            for (String u : urls) if (isGoogleRedirect(u)) gotos.add(u);
            Map<String, String> resolved = gotos.isEmpty() ? Map.of() : serperResolve(key.strip(), gotos);
            SERPER_USED.incrementAndGet();
            StringBuilder sb = new StringBuilder("results for \"" + query + "\" (Google, through Serper):\n" + Fence.open("SEARCH RESULTS") + "\n");
            int shown = 0, refused = 0, listed = 0, unresolved = 0;
            var rules = SourceRules.live();
            for (int i = 0; i < rs.size() && shown < limit; i++) {
                JsonNode r = rs.get(i);
                String url = urls.get(i);
                boolean redirect = isGoogleRedirect(url);
                if (redirect && resolved.containsKey(url)) { url = resolved.get(url); redirect = false; }
                if (policy.refused(url)) { refused++; continue; }
                if (policy.onSiteList(url)) { listed++; continue; }
                String desc = r.path("snippet").asText("").replaceAll("\\s+", " ").strip();
                if (desc.length() > 240) desc = desc.substring(0, 240) + "…";
                shown++;
                if (redirect) unresolved++;
                sb.append(shown).append(". ").append(Untrusted.line(r.path("title").asText(""), 160)).append('\n')
                  .append("   ").append(url).append("  [").append(redirect ? "a Google redirect Google has not released yet, to " + r.path("displayedLink").asText("the page") + "; search for the page by that name to read it" : SourceTier.of(url) + (rules.trusted(url) ? ", trusted by the person" : "")).append("]\n");
                if (!desc.isEmpty()) sb.append("   ").append(Untrusted.line(desc, 241)).append('\n');
            }
            sb.append(leftOutLines(refused, listed));
            if (unresolved > 0) sb.append("(").append(unresolved).append(" address(es) are Google redirects Google has not released yet; the readable site name is given for each)\n");
            sb.append(Fence.close("SEARCH RESULTS")).append('\n').append(Fence.rule("SEARCH RESULTS")).append('\n');
            return sb.toString();
        } catch (Stopping.Requested stop) { throw stop; }
        catch (Exception e) { return null; }
        finally { SearchTally.settle(SERPER, made, credits, 0); }
    }

    static boolean isGoogleRedirect(String url) { return url != null && url.matches("(?i)https?://(www\\.)?google\\.[a-z.]+/(goto|url)\\?.*"); }

    /**
     * Serper's free resolve call: the google.com/goto links a search gave, back as the real addresses in the order sent (measured
     * 2026-10-30: {"links": [...], "credits": 0}); when Google has not released a link yet the answer says {@code retryAfter} in seconds,
     * and one more try follows that wait. Read leniently: a list of addresses in order, or objects naming the link sent and the address
     * found. Nothing resolved on any failure.
     */
    static Map<String, String> serperResolve(String key, List<String> links) {
        Map<String, String> out = new LinkedHashMap<>();
        List<String> left = new ArrayList<>(links);
        for (int attempt = 0; attempt < 2 && !left.isEmpty(); attempt++) {
            try {
                var body = M.createObjectNode(); var arr = body.putArray("links"); for (String l : left) arr.add(l);
                HttpResponse<String> resp = Stopping.send(HTTP, Gated.request(GOOGLE.get("serper_resolve"))
                        .timeout(Duration.ofSeconds(40)).header("Accept", "application/json").header("Content-Type", "application/json").header("X-API-KEY", key)
                        .POST(HttpRequest.BodyPublishers.ofString(M.writeValueAsString(body))).build(), HttpResponse.BodyHandlers.ofString(), Duration.ofSeconds(40), "Serper's resolve");
                if (resp.statusCode() != 200) return out;
                JsonNode j = M.readTree(resp.body());
                JsonNode list = null;
                for (String k : List.of("links", "resolvedLinks", "resolved_links", "results", "data")) if (j.path(k).isArray()) { list = j.path(k); break; }
                if (list == null && j.isArray()) list = j;
                if (list != null) {
                    for (int i = 0; i < list.size(); i++) {
                        JsonNode e = list.get(i);
                        String from, to;
                        if (e.isTextual()) { from = i < left.size() ? left.get(i) : ""; to = e.asText(""); }
                        else {
                            from = first(e, "link", "url", "original", "goto", "input", "source");
                            to = first(e, "resolved", "resolvedLink", "resolved_link", "resolvedUrl", "resolved_url", "destination", "target", "finalUrl");
                            if (from.isEmpty() && i < left.size()) from = left.get(i);
                        }
                        if (!from.isEmpty() && !to.isEmpty() && !isGoogleRedirect(to)) out.put(from, to);
                    }
                }
                left.removeIf(out::containsKey);
                int retryAfter = j.path("retryAfter").asInt(j.path("retry_after").asInt(0));
                if (left.isEmpty() || retryAfter <= 0 || attempt == 1) break;
                Thread.sleep(Math.min(retryAfter, 8) * 1000L);
            } catch (Stopping.Requested stop) { throw stop; }
            catch (InterruptedException ie) { Thread.currentThread().interrupt(); return out; }
            catch (Exception e) { return out; }
        }
        return out;
    }

    static String first(JsonNode e, String... keys) { for (String k : keys) if (e.path(k).isTextual() && !e.path(k).asText().isBlank()) return e.path(k).asText(); return ""; }

    /**
     * Google's results through SerpApi (serpapi.com), before Brave when the person set a key and no Serper key: paid per search after
     * the free hundred a month, so only a key the person put there turns it on. Measured 2026-10-30: SerpApi's answer carries Google's
     * unreleased redirects for most results, as a relative "/goto?url=…" with the readable site name in displayed_link, so such a result
     * is shown as a redirect with that name, like Serper's unresolved ones. Returns null when unset or unusable, and the caller falls through.
     */
    private String serpApiSearch(String query, int limit, List<String> said) {
        String key = Config.get(SERPAPI_KEY);
        if (blank(key)) return null;
        if (!reserve(SERPAPI, said)) return null;   // the month's limit is reached: the next rung carries on
        boolean made = false;
        try {
            String lang = languageOf(query);
            String url = GOOGLE.get("serpapi") + "?engine=google&q=" + URLEncoder.encode(query, StandardCharsets.UTF_8) + "&num=" + Math.min(Math.max(limit, 1), 20) + (lang == null ? "" : "&hl=" + lang)
                    + (safeSearch() ? "&safe=active" : "") + "&api_key=" + URLEncoder.encode(key.strip(), StandardCharsets.UTF_8);
            HttpResponse<String> resp = Stopping.send(HTTP, Gated.request(url).timeout(Duration.ofSeconds(25)).header("Accept", "application/json").GET().build(),
                    HttpResponse.BodyHandlers.ofString(), Duration.ofSeconds(25), "SerpApi's search");
            if (resp.statusCode() != 200) return null;
            JsonNode j = M.readTree(resp.body());
            if (j.has("error")) return null;
            made = true;   // a search SerpApi made and counts, results or none
            JsonNode rs = j.path("organic_results");
            if (!rs.isArray() || rs.isEmpty()) { PAID_EMPTY.set(SERPAPI); return null; }   // an answer with nothing: the next rung is asked, and the caller can tell it from a failure
            SERPAPI_USED.incrementAndGet();
            StringBuilder sb = new StringBuilder("results for \"" + query + "\" (Google, through SerpApi):\n" + Fence.open("SEARCH RESULTS") + "\n");
            int shown = 0, refused = 0, listed = 0, unresolved = 0;
            var rules = SourceRules.live();
            for (int i = 0; i < rs.size() && shown < limit; i++) {
                JsonNode r = rs.get(i);
                String u = r.path("link").asText("");
                if (u.startsWith("/")) u = "https://www.google.com" + u;   // SerpApi writes Google's own redirects as relative paths
                boolean redirect = isGoogleRedirect(u);
                if (u.isEmpty() || policy.refused(u)) { if (!u.isEmpty()) refused++; continue; }
                if (policy.onSiteList(u)) { listed++; continue; }
                String desc = r.path("snippet").asText("").replaceAll("\\s+", " ").strip();
                if (desc.length() > 240) desc = desc.substring(0, 240) + "…";
                shown++;
                if (redirect) unresolved++;
                sb.append(shown).append(". ").append(Untrusted.line(r.path("title").asText(""), 160)).append('\n')
                  .append("   ").append(u).append("  [").append(redirect ? "a Google redirect Google has not released yet, to " + r.path("displayed_link").asText("the page") + "; search for the page by that name to read it" : SourceTier.of(u) + (rules.trusted(u) ? ", trusted by the person" : "")).append("]\n");
                if (!desc.isEmpty()) sb.append("   ").append(Untrusted.line(desc, 241)).append('\n');
            }
            sb.append(leftOutLines(refused, listed));
            if (unresolved > 0) sb.append("(").append(unresolved).append(" address(es) are Google redirects Google has not released yet; the readable site name is given for each)\n");
            sb.append(Fence.close("SEARCH RESULTS")).append('\n').append(Fence.rule("SEARCH RESULTS")).append('\n');
            return sb.toString();
        } catch (Stopping.Requested stop) { throw stop; }
        catch (Exception e) { return null; }
        finally { SearchTally.settle(SERPAPI, made, made ? 1 : 0, 0); }
    }

    /**
     * Brave's address for a query. {@code safesearch=moderate} leaves out explicit pictures and videos; Brave's moderate setting still
     * lets adult sites through in web results, and the site list ({@code SiteList}) takes those out of the results afterwards.
     */
    static String braveUrl(String query, int limit) { return braveUrl(query, limit, true); }

    /**
     * Brave's {@code search_lang} for the script of the query, or "" for none. Brave names Japanese {@code jp} and Chinese {@code zh-hans};
     * sent {@code ja} or {@code zh} it answers 422, so every Japanese query went past Brave to SearXNG or the fallback on a box with a key
     * (measured 2026-10-07: an English query answered by Brave, a Japanese one by SearXNG).
     */
    public static String braveLang(String lang) {
        if (lang == null) return "";
        String code = switch (lang) { case "ja" -> "jp"; case "zh" -> "zh-hans"; default -> lang; };
        return "&search_lang=" + code;
    }

    /** {@code safe} false: a run whose person let in pornography and gore for that question, for which safe search is off ({@code off}). */
    static String braveUrl(String query, int limit, boolean safe) {
        return BRAVE_API.get("search") + "?count=" + Math.min(limit, 20) + "&q=" + URLEncoder.encode(query, StandardCharsets.UTF_8)
                + braveLang(languageOf(query)) + "&safesearch=" + (safe ? "moderate" : "off");
    }

    /** SearXNG's address for a query: {@code safesearch=1} is moderate, for the engines that have the setting. */
    static String searxUrl(String query) { return searxUrl(query, true); }

    /** {@code safe} false: {@code safesearch=0}, for a run whose person let in pornography and gore for that question. */
    static String searxUrl(String query, boolean safe) {
        String lang = languageOf(query);
        // a query in a non-Latin script tells the engine its language, or it answers with whatever matches the bytes
        // (measured: a Japanese query with no language came back as Brazilian news and a Microsoft forum)
        // the words as words: nothing in them picks an engine, a language or a time limit (Searx.plain, 0.8.1)
        return endpoint() + "/search?format=json&q=" + URLEncoder.encode(Searx.plain(query), StandardCharsets.UTF_8) + (lang == null ? "" : "&language=" + lang) + "&safesearch=" + (safe ? "1" : "0");
    }

    /** Safe search is moderate unless this run's person let in what the site list leaves out, for this question: then it is off. */
    private boolean safeSearch() { return policy.siteList(); }

    @Override public String name() { return "web_search"; }

    @Override public boolean fromOutside(JsonNode args) { return true; }   // the search engines' answer

    @Override public String description() {
        return "Search the web (returns ranked title/url/snippet results). Use to FIND sources; then use "
                + "web_fetch to read the promising ones.";
    }

    @Override public ObjectNode parametersSchema(ObjectMapper j) {
        ObjectNode p = j.createObjectNode();
        p.put("type", "object");
        ObjectNode props = p.putObject("properties");
        props.putObject("query").put("type", "string");
        props.putObject("limit").put("type", "integer");
        p.putArray("required").add("query");
        return p;
    }

    /** "brave: too many requests, duckduckgo: timeout" — SearXNG reports which upstreams are down. */
    private static String degradedEngines(JsonNode body) {
        JsonNode ue = body.path("unresponsive_engines");
        if (!ue.isArray() || ue.isEmpty()) return "";
        StringBuilder sb = new StringBuilder();
        for (JsonNode e : ue) {
            if (sb.length() > 0) sb.append(", ");
            sb.append(e.path(0).asText("?"));
            String why = e.path(1).asText("");
            if (!why.isBlank()) sb.append(": ").append(why);
        }
        return sb.toString();
    }

    /** The language a query's script gives away: ja, zh, ko, ru, ar, el, he, hi, th — or null for Latin script, which tells nothing. */
    public static String languageOf(String q) {
        if (q == null) return null;
        boolean kana = q.codePoints().anyMatch(c -> c >= 0x3040 && c <= 0x30ff);
        if (kana) return "ja";
        if (q.codePoints().anyMatch(c -> (c >= 0x4e00 && c <= 0x9fff) || (c >= 0x3400 && c <= 0x4dbf))) return "zh";
        if (q.codePoints().anyMatch(c -> c >= 0xac00 && c <= 0xd7af)) return "ko";
        if (q.codePoints().anyMatch(c -> c >= 0x0400 && c <= 0x04ff)) return "ru";
        if (q.codePoints().anyMatch(c -> c >= 0x0600 && c <= 0x06ff)) return "ar";
        if (q.codePoints().anyMatch(c -> c >= 0x0370 && c <= 0x03ff)) return "el";
        if (q.codePoints().anyMatch(c -> c >= 0x0590 && c <= 0x05ff)) return "he";
        if (q.codePoints().anyMatch(c -> c >= 0x0900 && c <= 0x097f)) return "hi";
        if (q.codePoints().anyMatch(c -> c >= 0x0e00 && c <= 0x0e7f)) return "th";
        return null;
    }

    /**
     * Which engine answered this thread's last search, in words a person reads ("Brave", "SearXNG", "Google, through Serper", "the
     * built-in fallback"); "" when none did. A caller that counts its searches by engine (the career search) reads it after each one.
     */
    public static final ThreadLocal<String> ANSWERED = ThreadLocal.withInitial(() -> "");

    /**
     * The paid engine that answered this thread's last search with no result at all ("Serper", "SerpApi", "Brave"), "" when none did
     * (0.8.5): an answer that nothing matches, not a failure of the engine, though the ladder goes on to the next rung for it as it does
     * for a failure. The career search's search by site reads it after each search.
     */
    public static final ThreadLocal<String> PAID_EMPTY = ThreadLocal.withInitial(() -> "");

    @Override public String execute(JsonNode args) throws Exception {
        ANSWERED.set("");
        PAID_EMPTY.set("");
        List<String> said = new ArrayList<>();
        String out;
        try { out = ladder(args, said); } finally { SearchTally.searchDone(); }
        return said.isEmpty() ? out : out + (out.endsWith("\n") ? "" : "\n") + "(" + String.join(" ", said) + ")\n";
    }

    /** One search down the ladder; a paid rung passed over at its month's limit says so in {@code said}. */
    private String ladder(JsonNode args, List<String> said) throws Exception {
        String query = args.path("query").asText("");
        if (query.isBlank()) return "ERROR: empty query";
        int limit = Math.min(Math.max(args.path("limit").asInt(8), 1), most);
        if (!queried.add(query.strip().toLowerCase()))
            return SearchLog.ALREADY + ": you already ran this exact query; its results are above in your history. "
                    + "Use a DIFFERENT query, web_fetch one of the results you have not read yet, or write your "
                    + "answer and call task_done.";
        boolean paid = endpointOverride == null && !keyless;   // a test's local server and a keyless search never reach the paid rungs
        boolean freeAsked = paid && (lookingUp() || freeFirstOn());
        if (freeAsked) {   // a look-up, or work that asks the free engine first: the paid places only for what it leaves empty
            String free = searxFirst(query, limit);
            if (free != null) return steered(query, free);
        }
        String brave = paid ? firstRung(query, limit) : null;   // the paid place the keeper put first (web_first), else Google
        String by = brave == null ? "" : firstPlace().equals("exa") ? "Exa" : "Tavily";
        if (brave == null && paid) { brave = serperSearch(query, limit, said); by = "Google, through Serper"; }   // Google first, through the key the person set: Serper, else SerpApi
        if (brave == null && paid) { brave = serpApiSearch(query, limit, said); by = "Google, through SerpApi"; }
        if (brave == null && paid) { brave = braveSearch(query, limit, said); by = "Brave"; }
        if (brave == null && !PAID_EMPTY.get().isEmpty()) SearchTally.sameSearch();   // a paid engine answered with nothing: what answers it now is the same search, counted once (0.8.5)
        if (brave != null) {
            ANSWERED.set(by);
            if (!sweepNoted && looksBatched(query)) {
                sweepNoted = true;
                brave += "\nNOTE: this query names several distinct items at once: engines require ALL "
                        + "terms, so batched queries surface homepages, not data. Search for ONE page "
                        + "listing all the items (\"list of …\" / \"comparison of …\"), or query ONE "
                        + "item at a time.";
            }
            return steered(query, brave);
        }
        if (freeAsked) {   // SearXNG was asked above and no paid place answered: nothing. Never the fallback for a look-up: Wikipedia and the papers hold no employer's careers page, and their answer would be taken for a search that found none
            if (!lookingUp()) { String fb = fallbackSearch(query, limit); if (fb != null) { ANSWERED.set(FALLBACK_NAME); return steered(query, fb); } }   // other free-first work reads them as any search does
            queried.remove(query.strip().toLowerCase());
            return "no results for: " + query;
        }
        if (endpointOverride == null && System.currentTimeMillis() - searxDownAt < 60_000) {
            String fb = fallbackSearch(query, limit);
            if (fb != null) { ANSWERED.set(FALLBACK_NAME); return steered(query, fb); }
        }
        String url = searxUrl(query, safeSearch());
        JsonNode body = null;
        // The free upstream engines rate-limit under sustained load, and SearXNG then SUSPENDS them —
        // every engine down comes back as an empty result list, which reads exactly like "the web does not
        // know this". Retry once through the backoff before believing an empty answer.
        for (int attempt = 1; attempt <= 2 && body == null; attempt++) {
            HttpResponse<String> resp;
            try {
                resp = Stopping.send(HTTP, HttpRequest.newBuilder(URI.create(url))
                        .timeout(Duration.ofSeconds(30)).header("Accept", "application/json").GET().build(),
                        HttpResponse.BodyHandlers.ofString(), Duration.ofSeconds(30), "the search service at " + endpoint());
            } catch (Stopping.Requested stop) {
                queried.remove(query.strip().toLowerCase());   // a stopped search was not made
                throw stop;
            } catch (Exception e) {
                searxDownAt = System.currentTimeMillis();
                String fb = fallbackSearch(query, limit);
                if (fb != null) { ANSWERED.set(FALLBACK_NAME); return steered(query, fb); }
                queried.remove(query.strip().toLowerCase());   // a failed search must stay retryable
                UNREACHABLE.incrementAndGet();
                return "ERROR: search backend unreachable at " + endpoint() + " (" + e + "). Is the SearXNG "
                        + "container running (docker start searxng)?";
            }
            if (resp.statusCode() != 200) {
                queried.remove(query.strip().toLowerCase());
                return "ERROR: search returned HTTP " + resp.statusCode();
            }
            JsonNode parsed = M.readTree(resp.body());
            boolean empty = !parsed.path("results").isArray() || parsed.path("results").isEmpty();
            if (empty && attempt == 1 && parsed.path("unresponsive_engines").size() > 0) {
                try { Thread.sleep(4000); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); }
                continue;   // engines were suspended a moment ago; give the cooldown a chance
            }
            body = parsed;
        }
        JsonNode results = body.path("results");
        if (!results.isArray() || results.isEmpty()) {
            String fb = fallbackSearch(query, limit);
            if (fb != null) { ANSWERED.set(FALLBACK_NAME); return steered(query, fb); }
            // A failed search must not burn its slot in the repetition guard — the query was never answered.
            queried.remove(query.strip().toLowerCase());
            String down = degradedEngines(body);
            if (!down.isEmpty()) {
                DEGRADED_EVENTS.incrementAndGet();
                return SearchLog.DEGRADED + ": no results came back because the upstream engines are "
                        + "currently rate-limited or blocked (" + down + "). This is a TRANSIENT infrastructure "
                        + "problem, not evidence that the information does not exist: do NOT conclude the answer "
                        + "is unavailable and do NOT answer from memory. Try a different phrasing, or fetch a "
                        + "likely source URL directly with web_fetch (e.g. the relevant Wikipedia page).";
            }
            return "no results for: " + query;
        }
        return steered(query, searxAnswer(query, results, limit));
    }

    /** SearXNG's results as the tool gives them, counted as answered by it. */
    private String searxAnswer(String query, JsonNode results, int limit) {
        SEARXNG_USED.incrementAndGet();
        ANSWERED.set("SearXNG");
        SearchTally.count("SearXNG", 0);
        StringBuilder sb = new StringBuilder("results for \"" + query + "\":\n" + Fence.open("SEARCH RESULTS") + "\n");
        int shown = 0, refused = 0, listed = 0;
        var rules = SourceRules.live();
        for (int i = 0; i < results.size() && shown < limit; i++) {
            JsonNode r = results.get(i);
            String ru = r.path("url").asText("");
            if (policy.refused(ru)) { refused++; continue; }   // the person's refused list: never shown, never cited
            if (policy.onSiteList(ru)) { listed++; continue; }
            String content = r.path("content").asText("").replaceAll("\\s+", " ").strip();
            if (content.length() > 240) content = content.substring(0, 240) + "…";
            shown++;
            sb.append(shown).append(". ").append(Untrusted.line(r.path("title").asText(""), 160)).append('\n')
              .append("   ").append(ru).append("  [").append(SourceTier.of(ru)).append(rules.trusted(ru) ? ", trusted by the person" : "").append("]\n");
            if (!content.isEmpty()) sb.append("   ").append(Untrusted.line(content, 241)).append('\n');
        }
        sb.append(leftOutLines(refused, listed));
        if (!sweepNoted && looksBatched(query)) {
            sweepNoted = true;
            sb.append("\nNOTE: this query names several distinct items at once: engines require ALL terms, "
                    + "so batched queries surface homepages, not data. Search for ONE page listing all the "
                    + "items (\"list of …\" / \"comparison of …\"), or query ONE item at a time.");
        }
        sb.append(Fence.close("SEARCH RESULTS")).append('\n').append(Fence.rule("SEARCH RESULTS")).append('\n');
        return sb.toString();
    }

    // ---------------------------------------------------------------- a look-up (0.8.4)

    /**
     * Whether the searches on this thread are look-ups: a known name's careers page, website or size, which the career search asks of
     * every employer it reads. A free engine answers those as well as a paid one (the career search measured on 2026-11-26: of 190
     * employers looked up both ways, 180 came out the same, and SearXNG's answer was never empty), so a look-up asks SearXNG first and a
     * paid place only when SearXNG gives nothing; never the built-in fallback, whose encyclopedia pages and papers hold no careers page.
     * Where SearXNG is not running it asks the paid places as any search does, within the most its work may make.
     */
    private static final ThreadLocal<Boolean> LOOKUP = new ThreadLocal<>();

    /** {@code search} run as a look-up: its web searches ask the free engine first. */
    public static <T> T lookup(Supplier<T> search) {
        Boolean was = LOOKUP.get();
        LOOKUP.set(Boolean.TRUE);
        try { return search.get(); } finally { if (was == null) LOOKUP.remove(); else LOOKUP.set(was); }
    }

    static boolean lookingUp() { return Boolean.TRUE.equals(LOOKUP.get()); }

    /**
     * Whether the work on this thread, and on the threads it starts, asks the free engine first in every web search, as a look-up does,
     * with the built-in fallback last (0.8.5): the research of a career search's decided field, which made up to ten of a search's paid
     * searches for questions a free engine answers as well (the employers in a field near a place). Its workers run on threads the
     * run starts, so they carry it; a thread started by anything else does not.
     */
    private static final InheritableThreadLocal<Boolean> FREE_FIRST = new InheritableThreadLocal<>();

    /** {@code work} run asking the free engine first, on this thread and the threads it starts. */
    public static <T> T freeFirst(Supplier<T> work) {
        Boolean was = FREE_FIRST.get();
        FREE_FIRST.set(Boolean.TRUE);
        try { return work.get(); } finally { if (was == null) FREE_FIRST.remove(); else FREE_FIRST.set(was); }
    }

    static boolean freeFirstOn() { return Boolean.TRUE.equals(FREE_FIRST.get()); }

    /** SearXNG's answer to a look-up, its results as the tool gives them; null when it is down, refuses, or gives nothing. Never the fallback. */
    private String searxFirst(String query, int limit) {
        if (System.currentTimeMillis() - searxDownAt < 60_000) return null;   // it failed a moment ago: the paid places answer, as for any search
        try {
            for (int attempt = 1; attempt <= 2; attempt++) {
                HttpResponse<String> resp = Stopping.send(HTTP, HttpRequest.newBuilder(URI.create(searxUrl(query, safeSearch())))
                        .timeout(Duration.ofSeconds(30)).header("Accept", "application/json").GET().build(),
                        HttpResponse.BodyHandlers.ofString(), Duration.ofSeconds(30), "the search service at " + endpoint());
                if (resp.statusCode() != 200) return null;
                JsonNode parsed = M.readTree(resp.body());
                JsonNode results = parsed.path("results");
                if (results.isArray() && !results.isEmpty()) return searxAnswer(query, results, limit);
                if (attempt == 2 || parsed.path("unresponsive_engines").size() == 0) return null;
                Thread.sleep(4000);   // engines were suspended a moment ago; give the cooldown a chance, as any search does
            }
        } catch (Stopping.Requested stop) {
            throw stop;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Exception e) {
            searxDownAt = System.currentTimeMillis();
        }
        return null;
    }
}
