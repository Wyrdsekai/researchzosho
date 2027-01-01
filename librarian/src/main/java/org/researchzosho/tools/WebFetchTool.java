package org.researchzosho.tools;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.ByteArrayInputStream;
import java.net.URI;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Locale;
import org.researchzosho.Stopping;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.GZIPInputStream;
import java.util.zip.InflaterInputStream;

import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.time.ZoneOffset;
import java.time.Instant;
import java.util.Collections;
import java.util.concurrent.atomic.AtomicInteger;
import org.researchzosho.librarian.Acquisitions;
import org.researchzosho.librarian.Fence;
import org.researchzosho.librarian.GivenAddresses;
import org.researchzosho.librarian.Untrusted;
import org.researchzosho.librarian.HeldBack;
import org.researchzosho.librarian.LibraryStore;
import org.researchzosho.librarian.RawCapture;
import org.researchzosho.librarian.Requests;
/**
 * Fetch a URL and return its readable text — the "read the source" half of research (web_search finds,
 * web_fetch reads). HTML is reduced to text (script/style stripped, tags removed, entities decoded) and
 * truncated, so a small model's context isn't blown by one page.
 */
public final class WebFetchTool implements Tool {

    /** Session-wide count of successful source fetches — the acquisitions gate's "did this run
     *  actually READ anything" evidence (a finding needs ≥1 fetched source; a claim without one
     *  is answered-from-memory, which the librarian refuses at intake). */
    public static final AtomicInteger FETCHES_OK =
            new AtomicInteger();

    // Page excerpts must stay SMALL: a 9B has a ~16K-token window shared with history. 12K-char pages filled
    // the context after a few fetches (out_budget collapsed 16384 -> 1909) leaving no room to WRITE the answer —
    // the loop could only keep making small tool calls and never concluded. Keep excerpts tight.
    public static final int MAX_CHARS = 2_500;
    // REPETITION GUARD (same lever as the ops RemediationLoop): a small model fixates — it re-fetches the same
    // URL instead of synthesizing. Serve each URL once; on a repeat, refuse and push it to move on/conclude.
    private final Set<String> fetched = new HashSet<>();

    @Override public String name() { return "web_fetch"; }

    @Override public boolean fromOutside(JsonNode args) { return true; }   // the page it fetched

    @Override public Set<String> addressArguments(JsonNode args) { return Set.of("url"); }

    @Override public String description() {
        return "Fetch a URL and return its readable text content. Use after web_search to actually READ a "
                + "promising source. Long pages are EXCERPTED, not truncated: pass `find` with the specific "
                + "thing you are looking for (e.g. 'sculpture 2009 height') to jump to matching passages, or "
                + "pass `offset` (character index) to read another slice of an already-captured page without re-fetching.";
    }

    @Override public ObjectNode parametersSchema(ObjectMapper j) {
        ObjectNode p = j.createObjectNode();
        p.put("type", "object");
        ObjectNode props = p.putObject("properties");
        props.putObject("url").put("type", "string");
        props.putObject("find").put("type", "string");
        props.putObject("offset").put("type", "integer");
        p.putArray("required").add("url");
        return p;
    }

    /**
     * The question this run is answering, used to CENTER the excerpt when the model doesn't say what it's
     * looking for. Without it a fetch returns the first {@value #MAX_CHARS} characters — for a Wikipedia
     * article, the lead section — so a fact in the body is never seen no matter how many times it is fetched
     * (measured: a run fetched the right page 11 times and still reported it could not find the answer).
     */
    private String focus = "";

    public WebFetchTool focus(String question) {
        this.focus = question == null ? "" : question;
        return this;
    }

    /**
     * The run's content policy: the lists an address is checked against before it is fetched, the page check after it ({@link PageCheck}),
     * and where the page is kept. Without a run's: nothing let in, the library's configured model checking, the configured library keeping.
     */
    private volatile ContentPolicy policy = ContentPolicy.defaults();

    public WebFetchTool policy(ContentPolicy p) { this.policy = p == null ? ContentPolicy.defaults() : p; return this; }

    @Override public String execute(JsonNode args) throws Exception {
        String url = args.path("url").asText("");
        if (url.isBlank()) return "ERROR: empty url";
        // what the library holds (a file, a saved result by its own locator, a claim or a report by its id) is never sent to the web as https://file:… or as a host of one word
        if (GivenAddresses.internal(url) || GivenAddresses.entryId(url)) return "ERROR: " + url.strip() + " is something the library holds, not a web address: read it with read_pages.";
        if (!url.startsWith("http://") && !url.startsWith("https://")) url = "https://" + url;
        // The guard keys on url+find+offset: re-reading the SAME page for a DIFFERENT thing or slice is
        // legitimate (and served from the library's cached raw capture without hitting the network again) —
        // what we refuse is the identical fetch, which is fixation.
        String findArg = args.path("find").asText("").strip().toLowerCase();
        int offset = Math.max(0, args.path("offset").asInt(0));
        if (!fetched.add(url + "|" + findArg + "|" + offset))
            return "ALREADY FETCHED: you have already read " + url
                    + (findArg.isBlank() ? "" : " looking for \"" + findArg + "\"")
                    + (offset > 0 ? " at offset " + offset : "")
                    + " in this session — its content is above in your history. Do NOT repeat this fetch. "
                    + "Fetch a DIFFERENT source, or re-read this one with a different `find` or `offset` if you need "
                    + "another part of it, or write the answer now and call done.";
        String terms = args.path("find").asText("");
        if (terms.isBlank()) terms = focus;
        // If this worker already fetched this URL (or requests an offset slice of a cached capture)
        // and the URL is permitted by the run's fetch policy and SSRF checks, serve directly from
        // the library's cached raw capture rather than making another HTTP request.
        if (policy.fetchPolicy().leftOut(url) == null && safeForCache(url)) {
            String cachedSlice = cachedSlice(url, terms, offset);
            if (cachedSlice != null) return cachedSlice;
        }
        // a PubMed Central article or a PubMed record is read through NCBI's E-utilities, the way PubMed Central lets programs read it: the
        // article's full text with its sections, or the abstract; an address on one of the run's lists goes the ordinary way, which leaves it out
        if (PubMed.reads(url) && policy.fetchPolicy().leftOut(url) == null) {
            String via = throughPubMed(url, terms);
            if (via != null) return via;
        }
        PageCheck.Page page;
        try {
            // fetched under the run's lists, converted, and checked before anything of it is shown or saved
            page = PageCheck.fetch(url, Duration.ofSeconds(30), policy, terms);
        } catch (Fetch.LeftOut e) {
            // on a list the run checks: not fetched, not saved, and the address stays out of the notes
            return "ERROR: " + e.url() + " was left out of this research, because " + e.why() + ". Read another source.";
        } catch (IllegalArgumentException e) {
            return "ERROR: " + e.getMessage() + " — " + url + " is not a source this tool will read.";
        } catch (Stopping.Requested stop) {
            throw stop;
        } catch (Exception e) {
            // the site is gone or does not answer: an archived copy, when one exists, is the page (0.5.5)
            String copy = archivedCopy(url, terms, "no answer (" + e.getClass().getSimpleName() + ")");
            return copy != null ? copy : "ERROR: could not fetch " + url + " (" + e + ")";
        }
        Fetch.Result resp = page.fetched();
        String requestedUrl = url;
        url = resp.url();   // after redirects — what was actually read is what gets cited
        if (resp.status() >= 400) {
            boolean paywallStatus = resp.status() == 401 || resp.status() == 402 || resp.status() == 403 || resp.status() == 451;
            if (paywallStatus) {
                String bodyHead = resp.body() == null ? "" : new String(resp.body(), 0, Math.min(resp.body().length, 120_000), StandardCharsets.UTF_8);
                String oa = throughOpenAccess(requestedUrl, url, bodyHead, terms, "HTTP " + resp.status());
                if (oa != null) return oa;
            }
            boolean turnedAway = resp.status() == 401 || resp.status() == 403 || resp.status() == 406 || resp.status() == 429 || resp.status() >= 500;
            if (turnedAway) {   // a site that turns a plain fetch away may let a browser in
                String via = throughFirecrawl(url, terms, "HTTP " + resp.status());
                if (via != null) return via;
            }
            // WIKIPEDIA 404 → real titles. A model GUESSES plausible article titles and a near-miss 404s
            // (measured: "List of state constitutions of the United States" — the page exists as
            // "List of U.S. state constitutions"; three fetch attempts, task lost). Wikipedia's own
            // title-search API resolves the guess; enrich the error with the top real titles.
            String didYouMean = wikiTitleSuggestions(url);
            if (didYouMean.isEmpty()) { String copy = archivedCopy(url, terms, "HTTP " + resp.status()); if (copy != null) return copy; }
            return "ERROR: HTTP " + resp.status() + " for " + url + didYouMean + (turnedAway ? Firecrawl.usedUp() : "");
        }
        // Bytes → sniff → text: PDF, DOCX/PPTX/ODT/EPUB and HTML all arrive here as bytes and are
        // converted by what they ARE (DocText), never by what the URL or content-type claims.
        // Before 2026-09-01 a PDF body went through the HTML path and came out as "binary,
        // unreadable" — two JA academic papers lost that way on the keigo shelf.
        // left out by the page check: nothing of it is shown, saved or cited; the run's log and report name the category and the address
        if (!page.kept()) return "ERROR: " + url + " was left out of this research (" + page.leftOut() + "). Read another source.";
        byte[] bytes = resp.body();
        DocText.Doc doc = page.doc();
        if (doc.kind().startsWith("pdf-unreadable")) {
            return "ERROR: PDF at " + url + " could not be converted (" + doc.kind() + ")";
        }
        String text = doc.text();
        String wall = Fetch.wall(doc.title(), text);
        if (wall != null || resp.status() == 401 || resp.status() == 402 || resp.status() == 403 || resp.status() == 451) {
            // measured live (2026-09-07): "Error - Cookies Turned Off", "Making sure you're not a bot!" and a reCAPTCHA
            // page were numbered references in a report. A wall is not a source; it is a fetch that failed — and a
            // request to the person, who may hold the paper or the access.
            String what = wall != null ? wall : "HTTP " + resp.status();
            String htmlHead = "html".equals(doc.kind()) ? new String(bytes, 0, Math.min(bytes.length, 120_000), StandardCharsets.UTF_8) : "";
            String oa = throughOpenAccess(requestedUrl, url, htmlHead, terms, what);   // legal open-access copy (OpenAlex / Unpaywall / Europe PMC) before paid browser or archive
            if (oa != null) return oa;
            String via = throughFirecrawl(url, terms, what);   // Firecrawl's browser gets past most walls; the live page beats an old copy
            if (via != null) return via;
            String copy = archivedCopy(url, terms, what);   // an archive's copy, saved before the wall went up, is the page
            if (copy != null) return copy;
            request(url, what);
            return "ERROR: " + url + " answered with " + what + " instead of the page — recorded as a source request for the person. "
                    + "Try an open version (arXiv, a repository, the author's page) or another source." + Firecrawl.usedUp();
        }
        String previewNote = "";
        String htmlHead = "html".equals(doc.kind()) ? new String(bytes, 0, Math.min(bytes.length, 120_000), StandardCharsets.UTF_8) : "";
        String pageDoi = OpenAccess.extractDoi(requestedUrl, url, htmlHead);
        if (!pageDoi.isEmpty() && OpenAccess.isSubscriptionPreview(text)) {
            String oa = throughOpenAccess(requestedUrl, url, htmlHead, terms, "a subscription preview (abstract only)");
            if (oa != null) return oa;
            previewNote = "Note: the publisher returned a subscription preview / abstract rather than the full article, and no legal open-access copy was found.\n";
        }
        FetchSignals.Signals signals = "html".equals(doc.kind())
                ? FetchSignals.inspect(new String(bytes, 0, Math.min(bytes.length, FetchSignals.MAX_INSPECT_CHARS), StandardCharsets.UTF_8), bytes.length, text, url)
                : FetchSignals.NONE;
        if (signals.needsEscalation()) {
            String why = signals.reason(text.strip().length(), bytes.length);
            String via = throughFirecrawl(url, terms, why);   // a browser renders client-side shells
            if (via != null) return via;
            if (text.strip().length() < 200) {
                String copy = archivedCopy(url, terms, why);   // an archive may hold a pre-rendered copy
                if (copy != null) return copy;
            }
        }
        Map<String, String> pageMeta = pageDoi.isEmpty() ? Map.of() : Map.of("doi", pageDoi);
        return render(url, page, terms, previewNote, signals, offset, pageMeta);
    }

    /** Check raw URL syntax before serving from cached raw capture (no live DNS needed for already-captured files). */
    private static boolean safeForCache(String url) {
        try {
            Fetch.checkRawUrl(url);
            URI u = URI.create(url);
            String scheme = u.getScheme() == null ? "" : u.getScheme().toLowerCase(Locale.ROOT);
            return ("http".equals(scheme) || "https".equals(scheme)) && u.getHost() != null && !u.getHost().isBlank();
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    /** Serve an explicit {@code offset} slice from an already-captured raw file in this library without re-fetching. */
    private String cachedSlice(String url, String terms, int offset) {
        if (offset <= 0) return null;
        try {
            LibraryStore into = policy.store();
            LibraryStore lib = into != null ? into : Acquisitions.libraryExists() ? LibraryStore.open() : null;
            if (lib == null) return null;
            Path p = RawCapture.find(lib, url);
            if (p == null) return null;
            String[] r = RawCapture.read(p);
            String full = r[2] == null ? "" : r[2];
            if (full.isEmpty()) return null;
            String title = Untrusted.line(r[1] == null ? "" : r[1], 120);
            String shown = sliceOrExcerpt(full, terms, offset);
            String rangeNote = sliceHint(full.length(), offset, shown.length());
            String head = "source: " + url + (title.isEmpty() ? "" : " — " + title) + " — cached copy\n";
            return head + Fence.wrap("SOURCE TEXT", shown) + "\n" + Fence.rule("SOURCE TEXT") + rangeNote;
        } catch (Exception e) {
            return null;
        }
    }

    /** Slice {@code text} from {@code offset} when positive, otherwise return full text or {@link #excerpt(String, String)}. */
    public static String sliceOrExcerpt(String text, String terms, int offset) {
        if (text == null) return "";
        if (offset > 0) {
            if (offset >= text.length()) return "(offset " + offset + " is past the end of the " + text.length() + "-character document)";
            int end = Math.min(text.length(), offset + MAX_CHARS);
            return text.substring(offset, end) + (end < text.length() ? "\n\n…[characters " + offset + "–" + end + " of " + text.length() + "]" : "");
        }
        return text.length() <= MAX_CHARS ? text : excerpt(text, terms);
    }

    /** Short hint outside the fence when a captured page exceeds one excerpt window. */
    public static String sliceHint(int totalChars, int offset, int shownChars) {
        if (totalChars <= MAX_CHARS) return "";
        int nextOffset = offset > 0 ? Math.min(totalChars, offset + MAX_CHARS) : MAX_CHARS;
        if (offset > 0 && offset + MAX_CHARS >= totalChars) {
            return "\n(End of captured page: " + totalChars + " total characters.)";
        }
        return "\n(Full captured page is " + totalChars + " characters; to read more from the cached copy without re-fetching, "
                + "call web_fetch with this url and a specific `find` term or `offset: " + nextOffset + "`.)";
    }

    /** How many pages one tool (one worker) reads through Firecrawl: each costs a credit, so a run reads a few this way, not a site. */
    static final int MOST_FIRECRAWL = 20;
    private final AtomicInteger firecrawls = new AtomicInteger();

    /**
     * The page through Firecrawl's browser, when the person set a key and this worker has credits left: checked like any fetch, rendered
     * under a first line that says why. Null when there is no key, the quota is spent, Firecrawl could not read it either, or what came
     * back is a wall too.
     */
    private String throughFirecrawl(String url, String terms, String why) throws Exception {
        if (!Firecrawl.on() || firecrawls.incrementAndGet() > MOST_FIRECRAWL) return null;
        Fetch.Result r = Firecrawl.scrape(url, Duration.ofSeconds(45));
        if (r == null) return null;
        PageCheck.Page p = PageCheck.check(r, policy, terms, url);
        if (!p.kept()) return "ERROR: " + url + " was left out of this research (" + p.leftOut() + "). Read another source.";
        String t = p.doc() == null ? "" : p.doc().text();
        if (t == null || t.isBlank() || Fetch.wall(p.doc().title(), t) != null) return null;
        return render(url, p, terms, "Read through Firecrawl's browser, because a plain fetch got " + why + ". ");
    }

    /**
     * A PubMed Central article (its full text with its section headings) or a PubMed record (its abstract, or the article's full text when
     * PubMed Central has it), read through NCBI's E-utilities and checked like any page before it is shown or kept, under a first line that
     * says what it is. Null when NCBI did not answer, and the address is fetched as a page.
     */
    private String throughPubMed(String url, String terms) throws Exception {
        PubMed.Read read;
        try { read = PubMed.read(url); } catch (Stopping.Requested stop) { throw stop; } catch (RuntimeException e) { return null; }
        if (read == null) return null;
        Fetch.Result r = new Fetch.Result(read.address(), 200, read.text().getBytes(StandardCharsets.UTF_8), "text/plain; charset=utf-8");
        PageCheck.Page p = PageCheck.check(r, policy, terms, url);
        if (!p.kept()) return "ERROR: " + url + " was left out of this research (" + p.leftOut() + "). Read another source.";
        if (p.doc() == null || p.doc().text() == null || p.doc().text().isBlank()) return null;
        PageCheck.Page titled = new PageCheck.Page(p.fetched(), new DocText.Doc(p.doc().text(), read.title(), read.full() ? "full text from PubMed Central" : "abstract from PubMed"), null, p.unchecked());
        return render(read.address(), titled, terms, read.firstLine());
    }

    /** How many archived copies one tool (one worker) looks up: a dead site with many dead pages must not cost a lookup each. */
    static final int MOST_ARCHIVE_LOOKUPS = 8;
    private final AtomicInteger archiveLookups = new AtomicInteger();

    /**
     * The archived copy of a page that is gone, does not answer or answers with a wall (0.5.5): the Wayback Machine's or archive.today's
     * nearest copy, fetched and checked like any page, shown under a first line that says what it is and when it was saved. Null when
     * there is none, when the copy fails the page check, or when this worker has made its lookups.
     */
    private String archivedCopy(String url, String terms, String why) {
        if (archiveLookups.incrementAndGet() > MOST_ARCHIVE_LOOKUPS) return null;
        Archives.Copy c;
        try { c = Archives.nearest(url, ""); } catch (Stopping.Requested stop) { throw stop; } catch (RuntimeException e) { return null; }
        if (c == null) return null;
        PageCheck.Page page;
        try { page = PageCheck.fetch(c.copyUrl(), Duration.ofSeconds(30), policy, terms); } catch (Stopping.Requested stop) { throw stop; } catch (Exception e) { return null; }
        if (page.fetched().status() >= 400 || !page.kept() || page.doc().kind().startsWith("pdf-unreadable")) return null;
        String text = page.doc().text();
        if (text.isBlank() || Fetch.wall(page.doc().title(), text) != null) return null;
        Archives.COPIES_FOUND.incrementAndGet();
        fetched.add(c.copyUrl() + "|" + terms.strip().toLowerCase());
        try {
            return render(c.copyUrl(), page, terms, "archived copy of " + url + ", saved on " + c.date() + " by the " + c.archive() + " — the live page answered " + why
                    + ". Cite it as a copy of the page, with that date.\n");
        } catch (Exception e) { return null; }
    }

    /** How many open-access paywall lookups one worker performs per session. */
    static final int MOST_OA_LOOKUPS = 10;
    /** How many candidate OA URLs to try per blocked article before giving up. */
    static final int MOST_OA_CANDIDATES = 4;
    private final AtomicInteger oaLookups = new AtomicInteger();

    /**
     * When a scholarly URL or publisher page hits a paywall, 401/402/403/451 block, or HTTP 200
     * subscription preview, look up legal open-access copies via keyless resolvers (OpenAlex,
     * Unpaywall, Europe PMC, optional CORE), try up to {@link #MOST_OA_CANDIDATES} distinct OA URLs
     * through {@link PageCheck#fetch} (preserving full SSRF and content checks), and disclose the OA
     * source and manuscript version ({@code publishedVersion} / {@code acceptedVersion} /
     * {@code submittedVersion}). Returns null when no DOI or usable full-text OA copy is found.
     */
    private String throughOpenAccess(String requestedUrl, String finalUrl, String html, String terms, String why) {
        if (oaLookups.incrementAndGet() > MOST_OA_LOOKUPS) return null;
        List<OpenAccess.Copy> copies;
        try { copies = OpenAccess.findAll(requestedUrl, finalUrl, html); }
        catch (Stopping.Requested stop) { throw stop; }
        catch (RuntimeException e) { return null; }
        if (copies == null || copies.isEmpty()) return null;
        int tried = 0;
        for (OpenAccess.Copy copy : copies) {
            if (copy == null || copy.url().isBlank()) continue;
            if (copy.url().equalsIgnoreCase(requestedUrl) || copy.url().equalsIgnoreCase(finalUrl)) continue;
            if (++tried > MOST_OA_CANDIDATES) break;
            PageCheck.Page page;
            try { page = PageCheck.fetch(copy.url(), Duration.ofSeconds(30), policy, terms); }
            catch (Stopping.Requested stop) { throw stop; }
            catch (Exception e) { continue; }
            if (page.fetched().status() >= 400 || !page.kept() || page.doc() == null || page.doc().kind().startsWith("pdf-unreadable")) continue;
            String text = page.doc().text();
            if (text == null || text.isBlank() || Fetch.wall(page.doc().title(), text) != null) continue;
            if (OpenAccess.isSubscriptionPreview(text)) continue;
            OpenAccess.RESCUES_FOUND.incrementAndGet();
            fetched.add(copy.url() + "|" + (terms == null ? "" : terms.strip().toLowerCase()) + "|0");
            try {
                String origin = (finalUrl != null && !finalUrl.isBlank()) ? finalUrl : requestedUrl;
                String note = "open-access copy for " + origin + " (" + copy.disclosure() + ") — the publisher page answered " + why
                        + ". Cite the DOI and note the manuscript version.\n";
                return render(copy.url(), page, terms, note, FetchSignals.NONE, 0, copy.rawMetadata());
            } catch (Exception ignored) { }
        }
        return null;
    }

    /** A fetched page as the model sees it: the source line, the text within its fence, the pictures; the library keeps the full text. */
    private String render(String url, PageCheck.Page page, String terms, String firstLine) throws Exception {
        return render(url, page, terms, firstLine, FetchSignals.NONE, 0, Map.of());
    }

    private String render(String url, PageCheck.Page page, String terms, String firstLine, FetchSignals.Signals signals) throws Exception {
        return render(url, page, terms, firstLine, signals, 0, Map.of());
    }

    private String render(String url, PageCheck.Page page, String terms, String firstLine, FetchSignals.Signals signals, int offset) throws Exception {
        return render(url, page, terms, firstLine, signals, offset, Map.of());
    }

    private String render(String url, PageCheck.Page page, String terms, String firstLine, FetchSignals.Signals signals, int offset, Map<String, String> extraMeta) throws Exception {
        Fetch.Result resp = page.fetched();
        byte[] bytes = resp.body();
        DocText.Doc doc = page.doc();
        String text = doc.text();
        FETCHES_OK.incrementAndGet();
        // Raw tier: the FULL text is preserved with provenance at capture time (the model sees
        // the excerpt below; the library keeps the source). No library → no-op.
        String rawHead = new String(bytes, 0, Math.min(bytes.length, 200_000), StandardCharsets.UTF_8);
        String published = publishedDate(rawHead);
        Map<String, String> more = new LinkedHashMap<>(RawCapture.eyeHead(doc));
        if (extraMeta != null) more.putAll(extraMeta);
        if (!more.containsKey("doi")) {
            String d = OpenAccess.extractDoi(url, "html".equals(doc.kind()) ? rawHead : "");
            if (!d.isEmpty()) more.put("doi", d);
        }
        if (!more.containsKey("venue") && "html".equals(doc.kind())) {
            String v = OpenAccess.extractVenue(rawHead);
            if (!v.isEmpty()) more.put("venue", v);
        }
        LibraryStore into = policy.store();
        // a picture's writing, or a PDF's pages read by eye, are the seeing model's words: the copy says so (RawCapture.eyeHead)
        LibraryStore lib = into != null ? into : Acquisitions.libraryExists() ? LibraryStore.open() : null;
        if (lib != null) {
            boolean had = Files.exists(lib.rawDir().resolve(RawCapture.nameFor(url)));
            Path kept = RawCapture.capture(lib, url, text, doc.title(), "researchzosho-web-fetch", "", published, more);
            // a page a run that let something in saved, and every later reading of it, on the record that holds it back with what that run filed
            if (kept != null && !policy.person()) HeldBack.read(lib, kept, policy.allow(), !had);
        }
        // The document's own title rides on the source line: the person watching the turn sees
        // WHAT was read, not just that a read happened, and the model cites by name, not URL.
        String title = Untrusted.line(doc.title(), 120);   // a document's own title stands outside the fence: one short line, its markers and instructions set aside (round F, S18)
        String kindNote = "html".equals(doc.kind()) || "text".equals(doc.kind()) ? "" : " [" + doc.kind() + "]";
        String head = "source: " + url + (title.isEmpty() ? "" : " — " + title) + kindNote + " — fetched " + DateTimeFormatter.ISO_INSTANT.format(Instant.now().atZone(ZoneOffset.UTC).withSecond(0).withNano(0))
                + (published == null || published.isBlank() ? "" : "; the page says it was published " + published) + "\n";   // the model has no clock: a price or a claim read here carries the time it was seen
        String shown = sliceOrExcerpt(text, terms, offset);
        String rangeNote = sliceHint(text.length(), offset, shown.length());
        // the page's pictures, with their alt text, caption and address, so that the model can have one read by the model that reads pictures
        List<Picture> pics = "html".equals(doc.kind()) ? pictures(new String(bytes, 0, Math.min(bytes.length, 2_000_000), StandardCharsets.UTF_8), url) : List.of();
        if (!pics.isEmpty()) shown = shown + "\n\n" + pictureList(pics);
        // the page's links, each address beside its words: the model follows a link by its address, which the library opens since the page gave
        // it; with the words alone it guessed addresses on the host, which are refused (2026-11-18)
        String links = "html".equals(doc.kind()) ? linkList(new String(bytes, 0, Math.min(bytes.length, 2_000_000), StandardCharsets.UTF_8), url, terms) : "";
        if (!links.isEmpty()) shown = shown + "\n\n" + links;
        // The page's text is FENCED with a per-process nonce: it is quoted evidence, and a page cannot
        // forge the closing marker to speak in the harness's voice (Wyrdsekai, 2026-09-07).
        String signalNote = signals == null || !signals.any() ? "" : "\n" + signals.note();
        return firstLine + head + Fence.wrap("SOURCE TEXT", shown) + "\n" + Fence.rule("SOURCE TEXT")
                + rangeNote
                + signalNote
                + (pics.isEmpty() ? "" : "\nThe page has " + pics.size() + " picture(s), listed at the end of its text. To have one read, call web_fetch with its address.");
    }

    /** The most links a page's text lists: the ones whose words share the search's terms first, then in the page's order. */
    static final int MOST_LINKS = 30;
    private static final Pattern LINK = Pattern.compile("(?is)<a\\b[^>]*?\\bhref\\s*=\\s*(?:\"([^\"]*)\"|'([^']*)'|([^\\s>]+))[^>]*>(.*?)</a>");

    /**
     * "Links on the page:" with each link's words and its address, resolved against the page's own; a link to another place on the same page,
     * a script or a mail address is left out, as is one with no words. "" when there is none.
     */
    static String linkList(String html, String pageUrl, String terms) {
        URI base;
        try { base = URI.create(pageUrl); } catch (IllegalArgumentException e) { return ""; }
        Map<String, String> found = new LinkedHashMap<>();
        Matcher m = LINK.matcher(html);
        while (m.find() && found.size() < 400) {
            String href = m.group(1) != null ? m.group(1) : m.group(2) != null ? m.group(2) : m.group(3);
            String words = Entities.decode(m.group(4).replaceAll("(?s)<[^>]*>", " ")).replaceAll("\\s+", " ").strip();
            if (href == null || words.isEmpty() || href.startsWith("#")) continue;
            try {
                URI u = base.resolve(Entities.decode(href).strip().replace(" ", "%20"));
                String scheme = u.getScheme() == null ? "" : u.getScheme().toLowerCase(Locale.ROOT);
                if (!scheme.equals("http") && !scheme.equals("https")) continue;
                String address = u.toString();
                int hash = address.indexOf('#');
                if (hash >= 0 && address.substring(0, hash).equals(pageUrl)) continue;   // another place on the same page
                found.putIfAbsent(address, words.length() > 80 ? words.substring(0, 80) + "…" : words);
            } catch (IllegalArgumentException wrong) { /* a link the page wrote wrong */ }
        }
        if (found.isEmpty()) return "";
        Set<String> want = new HashSet<>();
        for (String t : (terms == null ? "" : terms).toLowerCase(Locale.ROOT).split("\\W+")) if (t.length() > 2) want.add(t);
        List<Map.Entry<String, String>> all = new ArrayList<>(found.entrySet());
        all.sort(Comparator.comparing(e -> !matches(e.getValue(), want)));   // the links whose words share the terms first, the page's order kept within each
        StringBuilder b = new StringBuilder("Links on the page:");
        for (Map.Entry<String, String> e : all.subList(0, Math.min(MOST_LINKS, all.size()))) b.append("\n- ").append(e.getValue()).append(" — ").append(e.getKey());
        if (all.size() > MOST_LINKS) b.append("\n(").append(all.size() - MOST_LINKS).append(" more links)");
        return b.toString();
    }

    private static boolean matches(String words, Set<String> want) {
        if (want.isEmpty()) return false;
        for (String w : words.toLowerCase(Locale.ROOT).split("\\W+")) if (want.contains(w)) return true;
        return false;
    }

    /** A wall becomes a request to the person, when there is a library to record it in. */
    private void request(String url, String what) {
        try {
            if (Acquisitions.libraryExists()) {
                Requests.note(LibraryStore.open(), url, what, focus);
            }
        } catch (Exception ignored) {
            // the request is a courtesy; the fetch already failed
        }
        WALLS.add(url + " — " + what);
    }

    /** The walls hit in this process, for an investigation's "Source requests" section. */
    public static final Set<String> WALLS = Collections.synchronizedSet(new LinkedHashSet<>());

    private static final Pattern[] PUBLISHED = {
        Pattern.compile("(?is)<meta[^>]+(?:property|name)=[\"'](?:article:published_time|og:article:published_time|datePublished|date|dc\\.date|dcterms\\.(?:created|issued)|pubdate|publish[_-]?date|sailthru\\.date|citation_publication_date|citation_date)[\"'][^>]+content=[\"']([^\"']{8,40})[\"']"),
        Pattern.compile("(?is)<meta[^>]+content=[\"']([^\"']{8,40})[\"'][^>]+(?:property|name)=[\"'](?:article:published_time|datePublished|date|dc\\.date|pubdate|citation_publication_date)[\"']"),
        Pattern.compile("(?is)\"datePublished\"\\s*:\\s*\"([^\"]{8,40})\""),
        Pattern.compile("(?is)<time[^>]+datetime=[\"']([^\"']{8,40})[\"']"),
    };

    /** The date a page says it was published, as YYYY-MM-DD, or "" — from its meta tags, its JSON-LD, or a dated time element. */
    public static String publishedDate(String html) {
        if (html == null) return "";
        for (var p : PUBLISHED) {
            var m = p.matcher(html);
            while (m.find()) {
                var d = Pattern.compile("(\\d{4})[-/.](\\d{1,2})[-/.](\\d{1,2})").matcher(m.group(1));
                if (d.find()) {
                    try {
                        var date = LocalDate.of(Integer.parseInt(d.group(1)), Integer.parseInt(d.group(2)), Integer.parseInt(d.group(3)));
                        if (date.getYear() >= 1990 && !date.isAfter(LocalDate.now().plusDays(1))) return date.toString();
                    } catch (Exception ignored) { }
                }
            }
        }
        return "";
    }

    /** The page's <title>, entity-decoded and trimmed, or "". Read from the RAW body — readable()
     *  strips the head, so this must run before it. */
    public static String pageTitle(String html) {
        if (html == null) return "";
        var m = Pattern.compile("(?is)<title[^>]*>(.*?)</title>").matcher(html);
        if (!m.find()) return "";
        String t = Entities.decode(m.group(1)).replaceAll("\\s+", " ").strip();
        return t.length() > 120 ? t.substring(0, 117) + "..." : t;
    }

    /** On a wikipedia.org/wiki/<title> 404, ask Wikipedia's title-search API for the real titles and
     *  return a "did you mean" block (empty for non-wiki URLs or when the lookup itself fails). */
    private static String wikiTitleSuggestions(String url) {
        Matcher m = Pattern
                .compile("https?://([a-z]{2,3})\\.(?:m\\.)?wikipedia\\.org/wiki/([^?#]+)").matcher(url);
        if (!m.matches()) return "";
        String lang = m.group(1), title = URLDecoder.decode(m.group(2), StandardCharsets.UTF_8);
        try {
            String api = "https://" + lang + ".wikipedia.org/w/rest.php/v1/search/page?limit=5&q="
                    + URLEncoder.encode(title.replace('_', ' '), StandardCharsets.UTF_8);
            Fetch.Result r = Fetch.get(api, Duration.ofSeconds(15));
            if (r.status() != 200) return "";
            var pages = new ObjectMapper().readTree(new String(r.body(), StandardCharsets.UTF_8)).path("pages");
            if (!pages.isArray() || pages.isEmpty()) return "";
            StringBuilder sb = new StringBuilder("\nThat exact article title does not exist. Real articles matching it:\n");
            for (JsonNode p : pages) {
                sb.append("- ").append(p.path("title").asText("")).append(" → https://").append(lang)
                  .append(".wikipedia.org/wiki/").append(p.path("key").asText("")).append('\n');
            }
            return sb.append("Fetch one of THESE URLs instead of guessing further titles.").toString();
        } catch (Exception e) {
            return "";
        }
    }

    private static final int LEAD_CHARS = 600;   // always keep the opening — it says what the page IS
    private static final Set<String> STOP = Set.of(
            "the", "a", "an", "of", "in", "on", "at", "to", "for", "and", "or", "is", "was", "were", "are",
            "what", "which", "who", "whom", "whose", "when", "where", "why", "how", "did", "does", "do",
            "that", "this", "it", "its", "his", "her", "their", "he", "she", "they", "by", "with", "from",
            "as", "be", "been", "has", "have", "had", "name", "named", "called", "many", "much", "first");

    /**
     * A query-RELEVANT window instead of the first N characters. Paragraphs are scored by how many of the
     * question's distinctive terms they contain; the best-scoring ones are returned in document order,
     * under the same character budget. The lead is always kept so the model can tell what the page is.
     * With no terms to go on this degrades to the old head-of-page behaviour.
     */
    static String excerpt(String text, String terms) {
        boolean plain = Pieces.plainLetters(terms);
        Set<String> want = new LinkedHashSet<>();
        if (plain) {
            for (String w : terms.toLowerCase().split("[^a-z0-9]+"))
                if (w.length() > 2 && !STOP.contains(w)) want.add(w);
        } else want.addAll(wanted(terms));
        String lead = text.substring(0, Math.min(LEAD_CHARS, text.length()));
        if (want.isEmpty()) return text.substring(0, MAX_CHARS) + "\n\n…[truncated]";

        String[] paras = text.substring(lead.length()).split("\n+");
        record Scored(int idx, double hits, String body) { }
        List<Scored> scored = new ArrayList<>();
        // terms of other letters than English ones: each counts by how rare it is among the page's paragraphs, as a short piece of a
        // sentence that does not space its words ("した", "大橋") stands in many of them
        Map<String, Double> weight = plain ? Map.of() : rarity(paras, want);
        for (int i = 0; i < paras.length; i++) {
            String p = paras[i].strip();
            if (plain ? p.length() < 40 : brief(p)) continue;
            double hits = 0;
            if (plain) {
                String low = p.toLowerCase();
                for (String w : want) if (low.contains(w)) hits++;
            } else {
                String flat = " " + Pieces.flat(p) + " ";
                for (String w : want) if (flat.contains(w)) hits += weight.getOrDefault(w, 0.0);
            }
            // Data rows outrank prose ABOUT the data: a page's table usually IS what a data-seeking fetch
            // came for, but its rows echo few of the question's words — prose paragraphs out-scored the
            // rows and ate the whole budget (measured: the state-constitutions table survived readable()
            // and still never reached the model).
            if (hits > 0 && p.contains(" | ")) hits += 2;
            if (hits > 0) scored.add(new Scored(i, hits, p));
        }
        if (scored.isEmpty()) return text.substring(0, MAX_CHARS) + "\n\n…[truncated]";
        scored.sort((x, y) -> Double.compare(y.hits(), x.hits()));   // best matches first, then restore document order

        List<Scored> keep = new ArrayList<>();
        Set<Integer> kept = new HashSet<>();
        int budget = MAX_CHARS - lead.length();
        for (Scored s : scored) {
            if (budget - s.body().length() < 0) continue;
            keep.add(s);
            kept.add(s.idx());
            budget -= s.body().length() + 2;
            // TABLE PULL-THROUGH: a matched line with ` | ` cells is a table header/row — the rows AFTER
            // it hold the data but rarely contain the question's words (a row says "Alabama | 1901 | 402",
            // not "constitution effective date"). Extend through the contiguous table block.
            if (s.body().contains(" | ")) {
                for (int i = s.idx() + 1; i < paras.length && budget > 80; i++) {
                    String p = paras[i].strip();
                    if (!p.contains(" | ")) break;
                    if (p.length() > budget || !kept.add(i)) break;
                    keep.add(new Scored(i, 0, p));
                    budget -= p.length() + 1;
                }
            }
            if (budget <= 80) break;
        }
        keep.sort((x, y) -> x.idx() - y.idx());
        StringBuilder sb = new StringBuilder(lead);
        int prev = -1;
        for (Scored s : keep) {
            sb.append(s.idx() == prev + 1 ? "\n" : "\n\n…\n\n").append(s.body());
            prev = s.idx();
        }
        sb.append("\n\n…[excerpted: the passages of this page matching your question, not the whole page. "
                + "Re-fetch with a different `find` to look for something else.]");
        return sb.toString();
    }

    /**
     * What a focus in other letters than plain English ones looks for in a page ({@link Pieces}): the pieces of a stretch of writing that
     * does not space its words that hold more than kana; a number of two digits or more; a word of three letters or more, English stop words
     * aside, a word of five letters or more by its stem (its last letter left off; of seven or more, its last two), so that a Russian or
     * French word is found in its other forms ("открыли" by "откры", which "открыт" holds). Each as it is looked for in a folded paragraph:
     * a word with a space before it.
     */
    static List<String> wanted(String terms) {
        List<String> out = new ArrayList<>();
        for (Pieces.Piece p : Pieces.of(Pieces.flat(terms))) {
            String w = p.text();
            String key = switch (p.kind()) {
                case GRAM -> p.content() ? w : null;
                case NUMBER -> w.replace(".", "").length() >= 2 ? w : null;
                case WORD -> {
                    int n = w.codePointCount(0, w.length());
                    if (n <= 2 || STOP.contains(w)) yield null;
                    yield " " + (n >= 7 ? w.substring(0, w.offsetByCodePoints(0, n - 2)) : n >= 5 ? w.substring(0, w.offsetByCodePoints(0, n - 1)) : w);
                }
            };
            if (key != null && !out.contains(key)) out.add(key);
        }
        return out;
    }

    /**
     * Whether a paragraph is too short to be one a focus is looking for (a heading, a caption), in words' worth ({@link Pieces#worth}):
     * fewer than seven, what the forty characters below which an English paragraph is passed over hold. A Japanese sentence of
     * twenty-four characters says a whole fact.
     */
    static boolean brief(String p) { return Pieces.worth(Pieces.flat(p), w -> true)[0] < 7; }

    /** How much each term counts: log(1 + paragraphs / paragraphs that hold it), a term in every paragraph counting least. */
    static Map<String, Double> rarity(String[] paras, Set<String> want) {
        Map<String, Integer> df = new HashMap<>();
        int n = 0;
        for (String raw : paras) {
            String p = raw.strip();
            if (brief(p)) continue;
            n++;
            String flat = " " + Pieces.flat(p) + " ";
            for (String w : want) if (flat.contains(w)) df.merge(w, 1, Integer::sum);
        }
        Map<String, Double> out = new HashMap<>();
        for (Map.Entry<String, Integer> e : df.entrySet()) out.put(e.getKey(), Math.log(1 + (double) Math.max(1, n) / e.getValue()));
        return out;
    }

    /** The page's own part of its HTML: script, style and comments gone; its main content when it marks it; no navigation or footer. */
    static String contentHtml(String body) {
        String s = body;
        s = s.replaceAll("(?is)<(script|style|noscript|svg|head)[^>]*>.*?</\\1>", " ");
        s = s.replaceAll("(?is)<!--.*?-->", " ");
        // the page's own content when it marks it: what is outside <main> is the site's menus, and so is a nav, a header or a footer inside it
        Matcher main = Pattern.compile("(?is)<main\\b[^>]*>(.*)</main>").matcher(s);
        if (main.find() && main.group(1).replaceAll("(?s)<[^>]+>", "").strip().length() > 200) {
            // the notes of the text stand outside <main> on some pages: kept after it
            StringBuilder notes = new StringBuilder();
            String outside = s.substring(0, main.start()) + " " + s.substring(main.end());
            Matcher n = NOTES_START.matcher(outside);
            while (n.find()) { String el = element(outside, n.start(), n.group(1)); notes.append(' ').append(el); }
            s = main.group(1) + notes;
        }
        // a nav or a footer is the site's, except one that holds the text's notes (a footer of footnotes, an endnotes list)
        Matcher f = Pattern.compile("(?is)<(nav|footer)\\b[^>]*>.*?</\\1>").matcher(s);
        StringBuilder out = new StringBuilder();
        while (f.find()) f.appendReplacement(out, Matcher.quoteReplacement(NOTES_START.matcher(f.group()).find() ? f.group() : " "));
        f.appendTail(out);
        return out.toString();
    }

    /** The start of an element that holds a text's notes: epub:type, role or class naming footnotes or endnotes. */
    static final Pattern NOTES_START = Pattern.compile("(?is)<(section|aside|div|ol|ul|footer|nav)\\b[^>]*\\b(?:epub:type|role|class)\\s*=\\s*[\"'][^\"']*(?:footnote|endnote|rearnote|doc-notes)[^\"']*[\"'][^>]*>");

    /** The element that starts at {@code start}, to its own closing tag (elements of the same name inside it counted). */
    static String element(String html, int start, String tag) {
        Matcher m = Pattern.compile("(?is)<(/?)" + Pattern.quote(tag) + "\\b[^>]*>").matcher(html);
        int depth = 0;
        m.region(start, html.length());
        while (m.find()) {
            if (m.group(1).isEmpty()) depth++; else depth--;
            if (depth == 0) return html.substring(start, m.end());
        }
        return html.substring(start);
    }

    // ---- the pictures in a page ----

    /** A picture of the page's own content: its address, its alt text and the caption of the figure it sits in ("" for none). */
    public record Picture(String url, String alt, String caption) { }

    /** A picture drawn smaller than this, by its own width or height, is an icon or a tracking pixel. */
    static final int SMALLEST_SIDE = 48;
    /** A picture drawn at least this large on both sides is the page's content, whatever its file or its class is named. */
    static final int CONTENT_SIDE = 150;
    /** At most this many pictures are listed for the model, each alt text and caption cut to {@value #PICTURE_TEXT} characters. */
    static final int PICTURES = 6, PICTURE_TEXT = 120;

    /**
     * The words a site's furniture is named with, in a picture's class, id or file name: its logo, icons, avatars, badges, the ads and
     * banners, tracking pixels, spacers, share buttons. These are defaults of one rule: a picture that is part of the site rather than of
     * what the page says is not the page's content. They are the weaker signal: they decide only for a picture that the stronger ones
     * (how large it is drawn, its role, a caption) leave open, and only whether it is listed; its alt text is kept in the page's text
     * whatever it is named (a newspaper's advertisement of 1890 in a file named {@code ad-1890.jpg} is content).
     */
    static final Pattern FURNITURE = Pattern.compile("(?i)(?:^|[^a-z])(logos?|icons?|favicon|avatars?|sprites?|badges?|emoji|emoticons?|banners?|adverts?|advertisement|ads?|sponsor(?:ed)?|tracking|tracker|pixel|spacer|blank|spinner|loader|button|social|share)(?:[^a-z]|$)");

    private static String attr(String tag, String name) {
        Matcher m = Pattern.compile("(?is)[\\s<]" + name + "\\s*=\\s*(?:\"([^\"]*)\"|'([^']*)'|([^\\s>]+))").matcher(tag);
        if (!m.find()) return null;
        String v = m.group(1) != null ? m.group(1) : m.group(2) != null ? m.group(2) : m.group(3);
        return Entities.decode(v).replaceAll("\\s+", " ").strip();
    }

    /** The address a picture tag loads: src, else the lazy loaders' data-src, else the first of its srcset; null for none. */
    private static String source(String tag) {
        String src = attr(tag, "src");
        if (src == null || src.isBlank() || src.startsWith("data:")) src = attr(tag, "data-src");
        if ((src == null || src.isBlank()) && attr(tag, "srcset") != null) src = attr(tag, "srcset").split("[\\s,]+")[0];
        return src == null || src.isBlank() ? null : src;
    }

    /**
     * Whether a picture tag is the site's furniture rather than the page's content, for the list of the page's pictures. The main signals:
     * hidden from readers (role presentation, aria-hidden), marked decorative by an empty alt text, drawn smaller than
     * {@value #SMALLEST_SIDE} pixels a side, or inline data. A picture drawn at least {@value #CONTENT_SIDE} pixels on both sides, or one
     * in a figure with a caption ({@code captioned}), is content. Only for the rest do the names decide: furniture words
     * ({@link #FURNITURE}) in its class, id or file name.
     */
    static boolean furniture(String tag) { return furniture(tag, false); }

    static boolean furniture(String tag, boolean captioned) {
        String role = attr(tag, "role");
        if (role != null && (role.equalsIgnoreCase("presentation") || role.equalsIgnoreCase("none"))) return true;
        if ("true".equalsIgnoreCase(attr(tag, "aria-hidden"))) return true;
        String alt = attr(tag, "alt");
        if (alt != null && alt.isBlank()) return true;   // an empty alt text is how a page marks a picture as decoration
        int w = side(tag, "width"), h = side(tag, "height");
        if ((w >= 0 && w < SMALLEST_SIDE) || (h >= 0 && h < SMALLEST_SIDE)) return true;
        String src = source(tag);
        if (src == null || src.startsWith("data:")) return true;
        if (captioned || (w >= CONTENT_SIDE && h >= CONTENT_SIDE)) return false;   // drawn large, or captioned: the page's content, whatever it is named
        for (String name : new String[]{"class", "id"}) { String v = attr(tag, name); if (v != null && FURNITURE.matcher(v).find()) return true; }
        String file = src.replaceAll("[?#].*$", "");
        file = file.substring(file.lastIndexOf('/') + 1);
        return FURNITURE.matcher(file).find() || file.matches("(?i).*\\b1x1\\b.*");
    }

    /** A side a picture tag draws it at, in pixels; -1 when it does not say, or says it in another unit. */
    private static int side(String tag, String name) {
        String v = attr(tag, name);
        if (v == null || !v.matches("\\d{1,6}(?:px)?")) return -1;
        return Integer.parseInt(v.replace("px", ""));
    }

    private static final Pattern IMG = Pattern.compile("(?is)<img\\b[^>\"']*(?:(?:\"[^\"]*\"|'[^']*')[^>\"']*)*>");

    /**
     * The pictures of a page's own content, for the model to have one read ({@code web_fetch} on its address, the same path a person's own
     * pictures take): each with its alt text and the caption of its figure. The site's furniture is skipped ({@link #furniture}), and so is
     * a picture this build cannot read (SVG, WebP). At most {@value #PICTURES}, in the page's order.
     */
    public static List<Picture> pictures(String html, String pageUrl) {
        List<Picture> out = new ArrayList<>();
        if (html == null || !html.contains("<")) return out;
        String s = contentHtml(html);
        Map<Integer, String> captionAt = new HashMap<>();
        Matcher fig = Pattern.compile("(?is)<figure\\b[^>]*>(.*?)</figure>").matcher(s);
        while (fig.find()) {
            Matcher cap = Pattern.compile("(?is)<figcaption\\b[^>]*>(.*?)</figcaption>").matcher(fig.group(1));
            String caption = cap.find() ? Entities.decode(cap.group(1).replaceAll("(?s)<[^>]+>", " ")).replaceAll("\\s+", " ").strip() : "";
            Matcher in = IMG.matcher(fig.group(1));
            while (in.find()) captionAt.put(fig.start(1) + in.start(), caption);
        }
        Set<String> seen = new HashSet<>();
        Matcher m = IMG.matcher(s);
        while (m.find() && out.size() < PICTURES) {
            String tag = m.group();
            String caption = captionAt.getOrDefault(m.start(), "");
            if (furniture(tag, !caption.isBlank())) continue;
            String src = source(tag);
            String url;
            try { url = pageUrl == null ? src : URI.create(pageUrl).resolve(src.replace(" ", "%20")).toString(); } catch (Exception e) { continue; }
            if (!url.startsWith("http://") && !url.startsWith("https://")) continue;
            if (url.replaceAll("[?#].*$", "").matches("(?i).*\\.(svg|webp)$")) continue;   // this build cannot read these
            if (!seen.add(url)) continue;
            String alt = attr(tag, "alt");
            out.add(new Picture(url, cut(alt == null ? "" : alt), cut(caption)));
        }
        return out;
    }

    private static String cut(String t) { return t.length() <= PICTURE_TEXT ? t : t.substring(0, PICTURE_TEXT - 1).strip() + "…"; }

    /** The pictures as the model reads them at the end of the page's text: alt text, caption and address, one per line. */
    static String pictureList(List<Picture> pics) {
        StringBuilder b = new StringBuilder("PICTURES IN THIS PAGE:");
        int i = 1;
        for (Picture p : pics) {
            b.append('\n').append(i++).append(". ");
            if (!p.alt().isEmpty()) b.append("alt text: ").append(p.alt()).append("; ");
            if (!p.caption().isEmpty()) b.append("caption: ").append(p.caption()).append("; ");
            b.append("address: ").append(p.url());
        }
        return b.toString();
    }

    /** Crude but effective HTML → text: drop script/style/head-noise, strip tags, decode common entities. A content picture's alt text stays, as [picture: …]. */
    static String readable(String body) {
        if (body == null) return "";
        String s = body;
        if (s.contains("<")) {
            s = contentHtml(s);
            // every picture keeps its alt text in the text, where it stands: what a picture is named never takes its words away
            Matcher img = IMG.matcher(s);
            StringBuilder kept = new StringBuilder();
            while (img.find()) {
                String alt = attr(img.group(), "alt");
                img.appendReplacement(kept, Matcher.quoteReplacement(alt == null || alt.isBlank() ? " " : " [picture: " + alt.replace("<", "‹").replace(">", "›") + "] "));
            }
            img.appendTail(kept);
            s = kept.toString();
            // Keep table STRUCTURE: cells become ` | `-separated, rows become lines. Without this a wiki
            // table collapses into undifferentiated prose — the row for "Alabama" no longer looks like a
            // data row, the relevance excerpt can't match it, and the model reports a page that holds the
            // entire gold table as "does not contain the data" (measured: ws_en_064 fetched the right
            // list page three times and never saw a row).
            s = s.replaceAll("(?i)</t[dh]>", " | ");
            s = s.replaceAll("(?i)<(br|/p|/div|/li|/h[1-6]|/tr)[^>]*>", "\n");
            // a tag ends at the first > outside its quoted attributes: a page that keeps its source in an attribute has > inside one
            // the tag's body as runs of plain characters with the quoted attributes between them: the engine recurses once per quoted attribute, where a loop of alternatives
            // recursed once per character and overflowed the stack on a tag that carries kilobytes of data in an attribute (a county's map page did)
            s = s.replaceAll("(?s)<[a-zA-Z/!?][^>\"']*(?:(?:\"[^\"]*\"|'[^']*')[^>\"']*)*>", " ");
        }
        s = Entities.decode(s);
        s = s.replaceAll("[ \\t\\x0B\\f\\r]+", " ").replaceAll("\\n\\s*\\n\\s*\\n+", "\n\n");
        return s.strip();
    }
}
