package org.researchzosho.tools;

import org.researchzosho.Config;
import org.researchzosho.drive.Gated;
import org.researchzosho.Stopping;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.zip.GZIPInputStream;
import java.util.zip.InflaterInputStream;

import java.util.Map;
import java.util.function.Predicate;

import org.researchzosho.librarian.SourceRules;
/**
 * One HTTP GET for research: the address check, the redirect walk, the size cap, the decompression.
 * Every fetch of a URL a MODEL or a PAGE named goes through here — the web tool, {@code researchzosho add},
 * the Wikipedia title lookup — so the rules live in one place (Wyrdsekai, 2026-09-07: the fetch tool
 * had no address check; any URL the model named was fetched, redirects followed, body fully buffered).
 *
 * <p>Refused, at every hop: loopback, link-local (the cloud metadata address lives there), unspecified,
 * multicast, and the hosts of the library's own services — the drive, the embedder, the reranker, the
 * search backend — so a page cannot send the model to talk to them. Private addresses (10/8, 172.16/12, 192.168/16, the
 * shared 100.64/10 range and IPv6's fc00::/7) are allowed by default at home, because a research library on a home network
 * may shelve an internal wiki or read a NAS, and refused by default behind a trusted proxy, because a library served to
 * others must not be a way into the network it runs on; {@code RESEARCHZOSHO_FETCH_PRIVATE=deny|allow} says it outright.
 *
 * <p>Left out, at every hop, by the fetch's {@link Policy}: a site on the person's refused-sources list, and a site on the
 * {@link SiteList} of pornography, shock and gore sites. Fetch is shared by every run at once, so each call names its policy; the
 * signatures without one mean {@link Policy#DEFAULT}, both lists, so a caller that says nothing is checked against both.
 */
public final class Fetch {

    /**
     * Which lists a fetch is checked against, besides the address rules every fetch has. {@code siteList}: the {@link SiteList};
     * {@code refusedList}: the person's own refused sources ({@link SourceRules}).
     */
    public record Policy(boolean siteList, boolean refusedList) {
        /** Every address a model or a page names: both lists. */
        public static final Policy DEFAULT = new Policy(true, true);
        /** An address the person gave themselves (add, a reading list, bookmarks): their own act, so neither list. */
        public static final Policy PERSON = new Policy(false, false);
        /** A run whose person said yes to letting in what the site list leaves out, for that question: the refused list only. */
        public static final Policy SITE_LIST_OFF = new Policy(false, true);

        /** Why this address is left out under this policy, as the end of a sentence ("its site is on …"), or null when it is not. */
        public String leftOut(String url) {
            if (url == null || url.isBlank()) return null;
            if (refusedList && SourceRules.live().refused(url)) return "its site is on the person's refused-sources list";
            if (onSiteList(url)) return "its site is on " + SITE_LIST_NAME;
            String terms = (siteList || refusedList) ? Terms.forbids(url) : null;   // a model's fetch, not the person's own act
            if (terms != null) return "the terms of " + terms + " forbid machine reading; it is a page to point the person at by its address, never to read";
            return null;
        }

        /**
         * Whether the site list takes this address out under this policy. A site the person marked trusted never is: the person's own
         * list outranks somebody else's.
         */
        public boolean onSiteList(String url) { return siteList && url != null && SiteList.current().listed(url) && !SourceRules.live().trusted(url); }

        /** Whether the person's refused list takes this address out under this policy. */
        public boolean refused(String url) { return refusedList && url != null && SourceRules.live().refused(url); }
    }

    /** How the site list is named where a person or the model reads why something was left out. */
    public static final String SITE_LIST_NAME = "the list of pornography, shock and gore sites";

    /** The fetch was not made: the address is on a list its {@link Policy} checks. A refusal, so every caller that catches one catches this. */
    public static final class LeftOut extends IllegalArgumentException {
        private final String url, why;
        public LeftOut(String url, String why) { super("left out: " + url + " was not fetched, because " + why); this.url = url; this.why = why; }
        public String url() { return url; }
        /** The end of the sentence: "its site is on the list of pornography, shock and gore sites". */
        public String why() { return why; }
    }

    public static final String USER_AGENT = "Mozilla/5.0 (compatible; ResearchZosho/0.1; +https://researchzosho.org)";
    static final int MAX_BYTES = Config.getInt("RESEARCHZOSHO_FETCH_MAX_BYTES", 25_000_000);
    /**
     * The slowest a page may come, in bytes a second on average: a scan that comes steadily from a slow archive is read to its end, however
     * long that takes, and a server that sends a byte now and then is given up.
     */
    static volatile long MIN_BYTES_PER_SECOND = Config.getInt("RESEARCHZOSHO_FETCH_MIN_BYTES_PER_SECOND", 4096);
    static final int MAX_HOPS = 5;

    private static final HttpClient HTTP = Outbound.client(HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .followRedirects(HttpClient.Redirect.NEVER)
            .build());

    /**
     * A fetched document: the final URL after redirects, the status, and the decompressed body (capped); {@code retryAfter}: what a server
     * that answered "later" (429, 503) said of when to ask again, its Retry-After as given, "" when it said nothing.
     */
    public record Result(String url, int status, byte[] body, String contentType, String retryAfter) {
        public Result(String url, int status, byte[] body, String contentType) { this(url, status, body, contentType, ""); }
    }

    /** Tests point this at a local server; production never does. */
    static volatile boolean allowLoopback = false;

    private Fetch() { }

    /**
     * Why {@code uri} may not be fetched, or null when it may. Pure over the resolved address and the
     * configured service hosts, so a test can pin every rule without a network.
     */
    public static String refusal(URI uri) {
        return refusal(uri, denyPrivate(Config.get("RESEARCHZOSHO_FETCH_PRIVATE", ""), Config.get("RESEARCHZOSHO_TRUSTED_PROXY", "")));
    }

    /**
     * Whether private addresses are refused: as the setting says when it is set, else refused when the library is served
     * behind a trusted proxy (a library others reach over the internet) and allowed when it is not (a library at home).
     */
    static boolean denyPrivate(String setting, String trustedProxy) {
        String v = setting == null ? "" : setting.strip();
        if (!v.isEmpty()) return v.equalsIgnoreCase("deny");
        return trustedProxy != null && !trustedProxy.isBlank();
    }

    /** A private address: the site-local ranges, the shared 100.64/10 range carriers and tailnets use, and IPv6's unique local fc00::/7 ({@link Addresses}). */
    static boolean privateAddress(InetAddress a) { return Addresses.kind(a) == Addresses.Kind.PRIVATE; }

    /** {@link #refusal(URI)} with the private-address rule given, so a test pins it without a configuration file. */
    static String refusal(URI uri, boolean denyPrivate) {
        String rawAuth = uri.getRawAuthority();
        if (rawAuth != null) {
            String lowerAuth = rawAuth.toLowerCase(Locale.ROOT);
            if (rawAuth.indexOf('\\') >= 0 || lowerAuth.contains("%5c")) return "backslash in authority of " + uri;
            if (uri.getRawUserInfo() != null || rawAuth.indexOf('@') >= 0) return "userinfo is not allowed in " + uri;
            for (int i = 0; i < rawAuth.length(); i++) {
                char c = rawAuth.charAt(i);
                if (c <= 0x20 || c == 0x7f) return "invalid character in authority of " + uri;
            }
        }
        String host = uri.getHost();
        if (host == null || host.isBlank()) return "no host in " + uri;
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        if (!scheme.equals("http") && !scheme.equals("https")) return "only http(s) is fetched, not " + scheme;
        for (String own : ownServiceHosts()) {
            if (own.equalsIgnoreCase(host)) return host + " is one of the library's own services";
        }
        // a library in a container reaches the web only through its node's gate, which resolves a name itself and checks every address it
        // gets by the same list; the container asks no DNS. An address written as one (including WHATWG octal/hex/shorthand IPv4 spellings)
        // is checked here as well, so browser/HTTP parser mismatches cannot slip past the gate.
        boolean gate = throughGate();
        // this machine by a name: with the gate on it would go straight to the loopback, where the node's relays listen, not through the gate
        // (round F, the second review: http://localhost:<relay>/gate/… was answered with the operator's key)
        String named = host.toLowerCase(Locale.ROOT).replaceAll("\\.+$", "");
        if (gate && (named.equals("localhost") || named.endsWith(".localhost") || named.equals("ip6-localhost") || named.equals("ip6-loopback"))) return host + " is this machine";
        InetAddress browserAddr = Addresses.browserNumeric(host);
        if (browserAddr != null) {
            String whyAddr = refusalForAddress(host, browserAddr, denyPrivate || gate);
            if (whyAddr != null) return whyAddr;
        }
        if (gate && !Addresses.literal(host)) return null;
        InetAddress[] addrs;
        try {
            addrs = InetAddress.getAllByName(host);
        } catch (Exception e) {
            return "cannot resolve " + host;
        }
        for (InetAddress a : addrs) {
            String whyAddr = refusalForAddress(host, a, denyPrivate || gate);
            if (whyAddr != null) return whyAddr;
        }
        return null;
    }

    private static String refusalForAddress(String host, InetAddress a, boolean denyPriv) {
        Addresses.Kind k = Addresses.kind(a);
        if (k == Addresses.Kind.LOOPBACK && !allowLoopback) return host + " resolves to a loopback address";
        if (k == Addresses.Kind.LINK_LOCAL) return host + " resolves to a link-local address";
        if (k == Addresses.Kind.UNUSABLE) return host + " resolves to an unusable address";
        if (k == Addresses.Kind.PRIVATE && denyPriv) return host + " resolves to an address on a private network, which this library does not fetch (RESEARCHZOSHO_FETCH_PRIVATE)";
        return null;
    }

    /** Check raw URL string before {@link URI#create(String)} so browser-host-confusion attacks using backslashes get a clear refusal. */
    static void checkRawUrl(String raw) {
        if (raw == null || raw.isBlank()) throw new IllegalArgumentException("refused: empty URL");
        int schemeEnd = raw.indexOf("://");
        if (schemeEnd >= 0) {
            int authStart = schemeEnd + 3;
            int authEnd = raw.length();
            for (int i = authStart; i < raw.length(); i++) {
                char c = raw.charAt(i);
                if (c == '/' || c == '?' || c == '#') { authEnd = i; break; }
            }
            String auth = raw.substring(authStart, authEnd);
            if (auth.indexOf('\\') >= 0 || auth.toLowerCase(Locale.ROOT).contains("%5c")) {
                throw new IllegalArgumentException("refused: backslash in authority of " + raw);
            }
            if (auth.indexOf('@') >= 0) {
                throw new IllegalArgumentException("refused: userinfo is not allowed in " + raw);
            }
        }
    }

    /** Whether this library's web goes through its node's gate (a library in a container, {@link Addresses#THROUGH_GATE}). */
    public static boolean throughGate() { return "on".equalsIgnoreCase(Config.get(Addresses.THROUGH_GATE, "").strip());
    }

    /**
     * {@code host:port} of each configured service, for a check that must tell one program on a
     * machine from another. A host that resolves to loopback is written {@code loopback}, so
     * {@code localhost:8888} and {@code 127.0.0.1:8888} are the same service; the port is the
     * scheme's default when the address names none.
     */
    public static List<String> ownServiceAuthorities() {
        List<String> out = new ArrayList<>();
        for (String key : new String[]{"RESEARCHZOSHO_DRIVE", "RESEARCHZOSHO_EMBED", "RESEARCHZOSHO_RERANK", "RESEARCHZOSHO_SEARXNG", "RESEARCHZOSHO_JOB_DRIVES"}) {
            String v = Config.get(key);
            if (v == null || v.isBlank() || v.equalsIgnoreCase("off")) continue;
            for (String one : v.split(",")) {
                try {
                    String a = authority(URI.create(one.strip()));
                    if (a != null) out.add(a);
                } catch (Exception ignored) {
                    // not a URL; nothing to protect
                }
            }
        }
        return out;
    }

    /** {@code host:port} of {@code uri} as {@link #ownServiceAuthorities()} writes it, or null without a host. */
    public static String authority(URI uri) {
        String h = uri.getHost();
        if (h == null || h.isBlank()) return null;
        int port = uri.getPort() >= 0 ? uri.getPort() : "https".equalsIgnoreCase(uri.getScheme()) ? 443 : 80;
        try {
            if (InetAddress.getByName(h).isLoopbackAddress()) h = "loopback";
        } catch (Exception ignored) {
            // an unresolvable host is compared by name
        }
        return h.toLowerCase(Locale.ROOT) + ":" + port;
    }

    /** The hosts of the configured drive, embedder, reranker and search backend. */
    public static List<String> ownServiceHosts() {
        List<String> out = new ArrayList<>();
        for (String key : new String[]{"RESEARCHZOSHO_DRIVE", "RESEARCHZOSHO_EMBED", "RESEARCHZOSHO_RERANK", "RESEARCHZOSHO_SEARXNG", "RESEARCHZOSHO_JOB_DRIVES"}) {
            String v = Config.get(key);
            if (v == null || v.isBlank() || v.equalsIgnoreCase("off")) continue;
            for (String one : v.split(",")) {
                try {
                    String h = URI.create(one.strip()).getHost();
                    if (h != null && !h.isBlank()) out.add(h);
                } catch (Exception ignored) {
                    // not a URL; nothing to protect
                }
            }
        }
        return out;
    }

    /** GET {@code url}, walking redirects with the check at every hop, under {@link Policy#DEFAULT}. Throws on refusal or transport failure. */
    public static Result get(String url, Duration timeout) throws Exception { return get(url, timeout, Map.of(), Policy.DEFAULT); }

    /** GET {@code url} under {@code policy}: an address on a list it checks, at any hop, throws {@link LeftOut}. */
    public static Result get(String url, Duration timeout, Policy policy) throws Exception { return get(url, timeout, Map.of(), policy); }

    /** With extra request headers, sent to the first host only: a redirect to another host does not get somebody's token. */
    public static Result get(String url, Duration timeout, Map<String, String> headers) throws Exception { return get(url, timeout, headers, Policy.DEFAULT); }

    /** The same, under {@code policy}. */
    public static Result get(String url, Duration timeout, Map<String, String> headers, Policy policy) throws Exception { return get(url, timeout, headers, policy, 0, null, MAX_BYTES); }

    /**
     * The same, read head first (0.8.0, picture collections): the first {@code peek} bytes of the body are given to {@code goOn}, and a
     * false ends the reading there, the result carrying those bytes alone; a true reads on to the end, up to {@code maxBytes}. A picture's
     * size is in its first bytes, so a picture too small for what was asked is not downloaded whole. A body the server compressed is read
     * whole, as before.
     */
    public static Result get(String url, Duration timeout, Map<String, String> headers, Policy policy, int peek, Predicate<byte[]> goOn, int maxBytes) throws Exception {
        Policy p = policy == null ? Policy.DEFAULT : policy;
        checkRawUrl(url);
        String current = url;
        String firstHost = URI.create(url).getHost();
        for (int hop = 0; hop <= MAX_HOPS; hop++) {
            checkRawUrl(current);
            URI uri = URI.create(current);
            String left = p.leftOut(current);
            if (left != null) throw new LeftOut(current, left);
            String why = refusal(uri);
            if (why != null) throw new IllegalArgumentException("refused: " + why);
            HttpRequest.Builder rb = Gated.webMark(uri.toString(), HttpRequest.newBuilder(uri)).timeout(timeout).header("User-Agent", USER_AGENT).header("Accept-Encoding", "gzip");   // its use, for the node's web gate (0.8.0)
            if (uri.getHost() != null && uri.getHost().equalsIgnoreCase(firstHost) && "https".equalsIgnoreCase(uri.getScheme())) for (var h : headers.entrySet()) rb.header(h.getKey(), h.getValue());
            // the answer is waited for under the run's stop and {@code timeout}; its body is read under the same stop for as long as it keeps
            // coming: nothing for {@code timeout}, or less than MIN_BYTES_PER_SECOND on average, ends the reading. Before, the body had no
            // limit at all, and a site that sent the head of a page and then nothing held a run for hours
            String site = "the site " + uri.getHost();
            HttpResponse<InputStream> resp = Stopping.send(HTTP, rb.GET().build(), HttpResponse.BodyHandlers.ofInputStream(), timeout, site);
            int status = resp.statusCode();
            if (status >= 300 && status < 400) {
                String loc = resp.headers().firstValue("Location").orElse(null);
                try (InputStream in = resp.body(); Stopping.Guard g = Stopping.body(in, timeout, MIN_BYTES_PER_SECOND, MAX_BYTES)) {
                    try { g.stream().skip(Long.MAX_VALUE); } finally { g.rethrow(site); }
                }
                if (loc == null) return new Result(current, status, new byte[0], "");
                current = uri.resolve(loc).toString();
                Outbound.sentOnTo(uri, current);   // where the server sent this request on: the guard decides the next request by what this one carried
                if (hop == MAX_HOPS) throw new IllegalStateException("too many redirects from " + url);
                continue;
            }
            byte[] body;
            String enc = resp.headers().firstValue("Content-Encoding").orElse("").toLowerCase(Locale.ROOT);
            boolean head = peek > 0 && goOn != null && status == 200 && enc.isEmpty();
            try (InputStream in = resp.body(); Stopping.Guard g = Stopping.body(in, timeout, MIN_BYTES_PER_SECOND, maxBytes)) {
                try {
                    if (head) {
                        byte[] first = g.stream().readNBytes(peek);
                        if (first.length < peek || !goOn.test(first)) body = first;   // the whole body was shorter, or the caller has what it needs
                        else { byte[] rest = g.stream().readNBytes(maxBytes + 1 - first.length); body = new byte[first.length + rest.length]; System.arraycopy(first, 0, body, 0, first.length); System.arraycopy(rest, 0, body, first.length, rest.length); }
                    } else body = g.stream().readNBytes(maxBytes + 1);
                } finally { g.rethrow(site); }
            }
            if (body.length > maxBytes) throw new IllegalStateException("the body exceeds " + maxBytes + " bytes; not read");
            return new Result(canonical(current), status, decode(body, enc), resp.headers().firstValue("Content-Type").orElse(""), resp.headers().firstValue("Retry-After").orElse(""));
        }
        throw new IllegalStateException("too many redirects from " + url);
    }

    /** What a page IS when it is not the page: a cookie wall, a bot wall, a login wall, a not-found — or null. */
    public static String wall(String title, String text) {
        String t = (title == null ? "" : title).toLowerCase(Locale.ROOT);
        String head = (text == null ? "" : text).substring(0, Math.min(1200, text == null ? 0 : text.length())).toLowerCase(Locale.ROOT);
        String[][] walls = {
                {"cookies turned off", "a cookie wall"}, {"cookies not supported", "a cookie wall"}, {"enable cookies", "a cookie wall"},
                {"not a bot", "a bot wall"}, {"checking your browser", "a bot wall"}, {"recaptcha", "a bot wall"}, {"just a moment", "a bot wall"},
                {"verify you are human", "a bot wall"}, {"access denied", "an access-denied page"}, {"enable javascript", "a script wall"},
                {"please log in", "a login wall"}, {"sign in to continue", "a login wall"}, {"403 forbidden", "a 403 page"}, {"page not found", "a not-found page"}};
        for (String[] w : walls) {
            if (t.contains(w[0])) return w[1];
            if (head.contains(w[0]) && (text == null || text.length() < 2500)) return w[1];
        }
        return null;
    }

    /** A URL without its tracking and error parameters — the form two fetches of one page share. */
    public static String canonical(String url) {
        if (url == null) return null;
        try {
            URI u = URI.create(url.strip());
            String q = u.getRawQuery();
            String path = u.getRawPath() == null ? "" : u.getRawPath();
            path = path.replaceFirst("^(/publication/\\d+)_.*$", "$1");   // researchgate: the id names the record, the slug is decoration
            String base = u.getScheme() + "://" + (u.getRawAuthority() == null ? "" : u.getRawAuthority()) + path;   // file:///… has no authority
            if (q == null || q.isBlank()) return base;
            StringBuilder keep = new StringBuilder();
            for (String p : q.split("&")) {
                String k = p.contains("=") ? p.substring(0, p.indexOf('=')).toLowerCase(Locale.ROOT) : p.toLowerCase(Locale.ROOT);
                if (k.startsWith("utm_") || k.equals("error") || k.equals("code") || k.equals("fbclid") || k.equals("gclid") || k.equals("ref") || k.equals("ref_src") || k.equals("cookies") || k.equals("cookieset")) continue;
                if (keep.length() > 0) keep.append('&');
                keep.append(p);
            }
            return keep.length() == 0 ? base : base + "?" + keep;
        } catch (Exception e) {
            return url.strip();
        }
    }

    /** Inflate a compressed body (some CDNs gzip even to a client that did not ask). Capped like the raw body. */
    static byte[] decode(byte[] body, String enc) {
        try {
            if (enc.contains("gzip") || (body.length > 2 && body[0] == (byte) 0x1f && body[1] == (byte) 0x8b)) {
                try (var in = new GZIPInputStream(new ByteArrayInputStream(body))) { return in.readNBytes(MAX_BYTES); }
            } else if (enc.contains("deflate")) {
                try (var in = new InflaterInputStream(new ByteArrayInputStream(body))) { return in.readNBytes(MAX_BYTES); }
            }
        } catch (Exception e) {
            // fall through with the raw bytes — worse than decoded, better than an exception
        }
        return body;
    }
}
