package org.researchzosho.librarian;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.researchzosho.Config;
import org.researchzosho.tools.Addresses;
import org.researchzosho.tools.Outbound;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Which apps may sign in (2026-12-05, {@link AppSignIn}): an app is known by the address of its client metadata document, which is fetched
 * and checked here, or by the id this service gave it when it registered by request ({@code POST /oauth/register}). Its redirect addresses
 * are https, or a program on the person's own computer (http on the loopback, whatever its port); the operator's
 * {@code accounts_oauth_sites} may hold the sites it sends a person back to to a list.
 *
 * <p>A metadata document is asked for through {@link Outbound}'s client, at an https address with a path whose host is on the open
 * internet and nowhere else (this machine, a private network, the cloud's metadata service: refused before anything is sent); no redirect
 * is followed; at most {@link #MOST_BYTES} bytes in {@link #TIME} are read; it must be a JSON object whose {@code client_id} is its own
 * address exactly, with a name and its redirect addresses. It is kept for as long as its {@code Cache-Control} says, within five minutes
 * and a day (an hour when it says nothing), in this process alone. A name that resolves to the open internet when it is checked and
 * elsewhere a moment later (DNS rebinding) reaches an https server that must show a certificate for that name.
 */
final class AppClients {
    private AppClients() { }

    private static final Logger LOG = LoggerFactory.getLogger(AppClients.class);

    /** An app as the authorization asks for it: its id, the name it gave (null: none), its redirect addresses, and how it is known. */
    record Client(String id, String name, List<String> redirects, String kind) { }

    /** How an app is known: by its client metadata document, or by its registration here. */
    static final String DOCUMENT = "document", REGISTERED = "registered";
    /** The ids this service gives an app that registers. */
    static final String PREFIX = "rzc_";

    /** An app this service does not take, with the reason for the log (never a secret); the person is told a sentence of their own. */
    static class Refused extends IOException {
        final Why why;
        Refused(Why why, String detail) { super(detail); this.why = why; }
    }

    /** Why an app is refused, which decides the sentence the person reads; LIMIT carries the limit's own sentence and wait. */
    enum Why { UNKNOWN, DOCUMENT, LIMIT }

    /** A refusal by the address's limit on new apps: the sentence and the seconds to wait. */
    static final class Limited extends Refused {
        final RateLimits.Refused refused;
        Limited(RateLimits.Refused r) { super(Why.LIMIT, r.said()); this.refused = r; }
    }

    /** What is asked before a document the service has not got is fetched: the asking address's limit on new apps (L1), counted. */
    interface Fetching { void allowed() throws Refused; }

    // ---- the rules every redirect address meets ----

    /** The loopback hosts a program on the person's own computer listens on. */
    static boolean loopbackHost(String host) {
        if (host == null) return false;
        String h = host.toLowerCase(Locale.ROOT);
        return h.equals("127.0.0.1") || h.equals("[::1]") || h.equals("localhost");
    }

    /**
     * A redirect address an app may give: https to a host, or http to this computer's loopback; never with a fragment or a password, and
     * never this service's own host, where a code would land on a page of the service's own site.
     */
    static boolean allowed(String redirect) {
        URI u = uri(redirect);
        if (u == null || u.getRawFragment() != null || u.getRawUserInfo() != null || u.getHost() == null || redirect.length() > 2000) return false;
        URI own = uri(AppSignIn.base());
        if (own != null && own.getHost() != null && own.getHost().equalsIgnoreCase(u.getHost())) return false;
        String scheme = u.getScheme() == null ? "" : u.getScheme();
        if (scheme.equals("https")) return true;
        return scheme.equals("http") && loopbackHost(u.getHost());
    }

    /** Whether a redirect address is a program on this computer. */
    static boolean loopback(String redirect) { URI u = uri(redirect); return u != null && "http".equals(u.getScheme()) && loopbackHost(u.getHost()); }

    /**
     * Whether a request's redirect address is one the app gave: the same, character for character; for a program on this computer, the
     * same host, path and query at whatever port (RFC 8252, 7.3). Nothing else is loose.
     */
    static boolean matches(List<String> given, String asked) {
        if (asked == null || asked.isEmpty()) return false;
        for (String g : given) {
            if (g.equals(asked)) return true;
            if (loopback(g) && loopback(asked)) {
                URI a = uri(g), b = uri(asked);
                if (a.getHost().equalsIgnoreCase(b.getHost()) && same(a.getRawPath(), b.getRawPath()) && same(a.getRawQuery(), b.getRawQuery()) && b.getRawFragment() == null && b.getRawUserInfo() == null) return true;
            }
        }
        return false;
    }

    private static boolean same(String a, String b) { return (a == null ? "" : a).equals(b == null ? "" : b); }

    static URI uri(String s) {
        if (s == null) return null;
        try { return new URI(s); } catch (URISyntaxException e) { return null; }
    }

    /** The site a person is sent back to, as the approval page names it: the host (with its port when it is not https's own); "" for a program on this computer. */
    static String site(String redirect) {
        if (loopback(redirect)) return "";
        URI u = uri(redirect);
        String h = u.getHost().toLowerCase(Locale.ROOT);
        return u.getPort() < 0 || u.getPort() == 443 ? h : h + ":" + u.getPort();
    }

    // ---- the operator's list of sites ----

    /** The sites apps may send a person back to: {@code accounts_oauth_sites}, hosts with commas or spaces, and the word localhost for a program on the person's computer; null when unset (any). */
    static List<String> sites() {
        String v = Config.live(AppSignIn.SITES);
        if (v == null || v.isBlank()) return null;
        List<String> out = new ArrayList<>();
        for (String w : v.strip().toLowerCase(Locale.ROOT).split("[\\s,]+")) if (!w.isEmpty() && !out.contains(w)) out.add(w);
        return out;
    }

    /** Whether the list lets an app send a person back to this redirect address. */
    static boolean siteAllowed(String redirect) {
        List<String> list = sites();
        if (list == null) return true;
        if (loopback(redirect)) return list.contains("localhost");
        URI u = uri(redirect);
        return u != null && u.getHost() != null && list.contains(u.getHost().toLowerCase(Locale.ROOT));
    }

    /** Whether the list lets a connection go on whose site is {@code site} as it was kept (its host, a port after it; "" for a program on the person's computer). */
    static boolean siteStillAllowed(String site) {
        List<String> list = sites();
        if (list == null) return true;
        if (site == null || site.isEmpty()) return list.contains("localhost");
        return list.contains(site.replaceFirst(":\\d+$", "").toLowerCase(Locale.ROOT));
    }

    /** Why a value cannot be accounts_oauth_sites', in a sentence; "" when it can. */
    static String refuseSites(String shortName, String v) {
        if (v == null || v.isBlank()) return "";
        for (String w : v.strip().toLowerCase(Locale.ROOT).split("[\\s,]+")) {
            if (w.isEmpty()) continue;
            if (!w.matches("[a-z0-9]([a-z0-9-]*[a-z0-9])?(\\.[a-z0-9]([a-z0-9-]*[a-z0-9])?)*")) return shortName + " names the sites an app may send a person back to: hosts with commas between, such as assistant.example, and the word localhost for a program on the person's own computer. " + w + " is not a host.";
        }
        return "";
    }

    // ---- an app, by its id ----

    /** The app an authorization names: its document, kept or fetched (a fetch asked of {@code fetching} first) and checked, or its registration here; refused otherwise. */
    static Client resolve(AccountStore store, String id, Fetching fetching) throws IOException {
        if (id == null || id.isBlank()) throw new Refused(Why.UNKNOWN, "no client_id");
        if (id.startsWith("https://") || id.startsWith("http://") || id.contains("://")) return document(id, fetching);
        if (!id.startsWith(PREFIX)) throw new Refused(Why.UNKNOWN, "not an id this service gave");
        AccountStore.AppClient c = store.appClient(id);
        if (c == null) throw new Refused(Why.UNKNOWN, "no such registration");
        List<String> r = new ArrayList<>();
        for (JsonNode n : Statement.M.readTree(c.redirectUris())) r.add(n.asText());
        return new Client(c.id(), c.name().isEmpty() ? null : c.name(), r, REGISTERED);
    }

    // ---- client metadata documents ----

    /** The most bytes a document may have, and the longest its fetch may take, start to end. A test shortens the time. */
    static final int MOST_BYTES = 5 * 1024;
    static volatile Duration TIME = Duration.ofSeconds(5);
    /** How long a document is kept: as its Cache-Control says, within these bounds; an hour when it says nothing. */
    static final long KEEP_LEAST_MS = 5 * 60_000L, KEEP_MOST_MS = 86_400_000L, KEEP_UNSAID_MS = 3_600_000L;
    /** How many documents this process keeps at once. */
    static final int KEPT_MOST = 500;

    /**
     * A test's stand-in for the open internet: the address a document is really asked for at (a server of the test's on the loopback),
     * for a client id it names; null for every other. Private, set only through {@link #standIn} (package access: this program sets it
     * nowhere, and says so in its log if it ever is); an id it does not name meets every rule.
     */
    private static volatile Function<String, String> STAND_IN;

    /** A test's stand-in set (null: none). */
    static void standIn(Function<String, String> f) {
        if (f != null) LOG.warn("A stand-in for the open internet is set for client metadata documents: a test's, never this program's.");
        STAND_IN = f;
    }

    /** A document kept: the app it describes, or (client null) why it failed, until a moment. */
    private record Kept(Client client, String failed, long until) { }
    /** How long a document that could not be fetched or read is not asked for again: a flood of authorizations naming it asks its site once a minute. */
    static final long FAILED_MS = 60_000L;
    private static final Map<String, Kept> KEPT = new LinkedHashMap<>();

    private static final ExecutorService FETCHES = Executors.newVirtualThreadPerTaskExecutor();
    private static final HttpClient HTTP = Outbound.client(HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).followRedirects(HttpClient.Redirect.NEVER)
            .connectTimeout(Duration.ofSeconds(3)).executor(Executors.newVirtualThreadPerTaskExecutor()).build());

    /** Why a client id cannot be a document's address, in words for the log; null when it can. */
    static String badAddress(String id) {
        if (id.length() > 1000) return "longer than 1000 characters";
        URI u = uri(id);
        if (u == null) return "not an address";
        if (!"https".equals(u.getScheme())) return "not https";
        if (u.getPort() != -1 && u.getPort() != 443) return "at a port other than 443";
        if (u.getHost() == null || u.getRawUserInfo() != null) return "no host, or a password in it";
        if (u.getRawFragment() != null || u.getRawQuery() != null) return "a query or a fragment";
        String path = u.getRawPath() == null ? "" : u.getRawPath();
        if (path.isEmpty() || path.equals("/")) return "no path";
        if (path.matches(".*/\\.{1,2}(/.*)?")) return "a dot segment in its path";
        return null;
    }

    /** Why a host may not be asked: one of its addresses is not on the open internet (this machine, a private network, link-local, unusable). */
    static String badHost(String host) {
        String h = host.startsWith("[") && host.endsWith("]") ? host.substring(1, host.length() - 1) : host;
        InetAddress[] all;
        try { all = InetAddress.getAllByName(h); } catch (IOException | RuntimeException e) { return "cannot be resolved"; }
        if (all.length == 0) return "cannot be resolved";
        for (InetAddress a : all) { Addresses.Kind k = Addresses.kind(a); if (k != null) return "resolves to " + k.name().toLowerCase(Locale.ROOT).replace('_', '-') + " " + a.getHostAddress(); }
        return null;
    }

    /** An app by its document: kept, or fetched and checked now. */
    static Client document(String id) throws Refused { return document(id, () -> { }); }

    /** The same, a fetch asked of {@code fetching} first: a document not kept counts against the asking address (L1). */
    static Client document(String id, Fetching fetching) throws Refused {
        long now = AppSignIn.now();
        synchronized (KEPT) {
            Kept k = KEPT.get(id);
            if (k != null && k.until() > now) { if (k.client() != null) return k.client(); throw new Refused(Why.DOCUMENT, k.failed() + " (a moment ago)"); }
        }
        String bad = badAddress(id);
        if (bad != null) throw new Refused(Why.DOCUMENT, "the client id " + shown(id) + " is " + bad);
        Function<String, String> standIn = STAND_IN;
        String at = standIn == null ? null : standIn.apply(id);
        if (at == null) { bad = badHost(uri(id).getHost()); if (bad != null) throw new Refused(Why.DOCUMENT, "the host of " + shown(id) + " " + bad); }
        fetching.allowed();   // over the asking address's limit: refused, and nothing is fetched or kept
        Client c;
        long keep;
        try {
            Fetched f = fetch(at == null ? id : at);
            c = read(id, f.body());
            keep = keepFor(f.cacheControl());
        } catch (Refused e) { keep(id, new Kept(null, e.getMessage(), now + FAILED_MS)); throw e; }
        keep(id, new Kept(c, null, now + keep));
        return c;
    }

    private static void keep(String id, Kept k) {
        synchronized (KEPT) {
            KEPT.remove(id);
            KEPT.put(id, k);
            while (KEPT.size() > KEPT_MOST) KEPT.remove(KEPT.keySet().iterator().next());
        }
    }

    /** An id as the log shows it: printable, and at most 200 characters. */
    static String shown(String id) { String s = id.replaceAll("[^\\x21-\\x7e]", "?"); return s.length() > 200 ? s.substring(0, 200) + "…" : s; }

    /** What is kept forgotten (a test's, and a document that changed). */
    static void forget() { synchronized (KEPT) { KEPT.clear(); } }

    private record Fetched(byte[] body, String cacheControl) { }

    /**
     * The body of a fetch and its time-out, met in either order: whichever comes second closes the body, so a body that opens after the
     * time-out ran out is closed at once and no thread is left reading a server that trickles (L6).
     */
    static final class Opened {
        private InputStream in;
        private boolean over;
        /** The body opened; false (and the body closed) when the time ran out first. */
        synchronized boolean opened(InputStream body) {
            if (over) { try { body.close(); } catch (IOException ignored) { } return false; }
            in = body;
            return true;
        }
        /** The time ran out: the body, if it opened, closed. */
        synchronized void timedOut() {
            over = true;
            if (in != null) try { in.close(); } catch (IOException ignored) { }
        }
    }

    /** A document asked for once: no redirect followed, at most MOST_BYTES bytes, all of it within TIME. */
    private static Fetched fetch(String address) throws Refused {
        Opened open = new Opened();
        CompletableFuture<Fetched> work = CompletableFuture.supplyAsync(() -> {
            try {
                HttpResponse<InputStream> r = HTTP.send(HttpRequest.newBuilder(URI.create(address)).timeout(TIME).header("Accept", "application/json").GET().build(), HttpResponse.BodyHandlers.ofInputStream());
                try (InputStream in = r.body()) {
                    if (!open.opened(in)) throw new Refused(Why.DOCUMENT, "it did not come within " + TIME.toMillis() + " ms");
                    if (r.statusCode() >= 300 && r.statusCode() < 400) throw new Refused(Why.DOCUMENT, "it sends the request on (" + r.statusCode() + "); no redirect is followed");
                    if (r.statusCode() != 200) throw new Refused(Why.DOCUMENT, "it answered " + r.statusCode());
                    byte[] b = in.readNBytes(MOST_BYTES + 1);
                    if (b.length > MOST_BYTES) throw new Refused(Why.DOCUMENT, "it is larger than " + MOST_BYTES + " bytes");
                    return new Fetched(b, r.headers().firstValue("Cache-Control").orElse(""));
                }
            } catch (Refused e) { throw new IllegalStateException(e); }
            // the request's own time limit is the same time: whichever of the two limits is met first, the same is said of it
            catch (HttpTimeoutException e) { throw new IllegalStateException(new Refused(Why.DOCUMENT, "it did not come within " + TIME.toMillis() + " ms")); }
            catch (IOException e) { throw new IllegalStateException(new Refused(Why.DOCUMENT, "it could not be read: " + e.getClass().getSimpleName())); }
            catch (InterruptedException e) { Thread.currentThread().interrupt(); throw new IllegalStateException(new Refused(Why.DOCUMENT, "interrupted")); }
        }, FETCHES);
        try { return work.get(TIME.toMillis(), TimeUnit.MILLISECONDS); }
        catch (TimeoutException e) {
            work.cancel(true);
            open.timedOut();
            throw new Refused(Why.DOCUMENT, "it did not come within " + TIME.toMillis() + " ms");
        } catch (ExecutionException e) {
            Throwable c = e.getCause() instanceof IllegalStateException i && i.getCause() != null ? i.getCause() : e.getCause();
            throw c instanceof Refused r ? r : new Refused(Why.DOCUMENT, "it could not be read");
        } catch (InterruptedException e) { Thread.currentThread().interrupt(); throw new Refused(Why.DOCUMENT, "interrupted"); }
    }

    /** A fetched document checked: a JSON object, its client_id its own address exactly, a name, its redirect addresses, an app that signs in with no secret. */
    static Client read(String id, byte[] body) throws Refused {
        JsonNode j;
        try { j = Statement.M.readTree(body); } catch (IOException | RuntimeException e) { throw new Refused(Why.DOCUMENT, "it is not JSON"); }
        if (j == null || !j.isObject()) throw new Refused(Why.DOCUMENT, "it is not a JSON object");
        if (!j.path("client_id").isTextual() || !j.path("client_id").asText().equals(id)) throw new Refused(Why.DOCUMENT, "its client_id is not its own address");
        String name = j.path("client_name").isTextual() ? cleanName(j.path("client_name").asText()) : "";
        if (name.isEmpty()) throw new Refused(Why.DOCUMENT, "it gives no client_name");
        if (!j.path("redirect_uris").isArray() || j.path("redirect_uris").isEmpty()) throw new Refused(Why.DOCUMENT, "it gives no redirect_uris");
        List<String> r = new ArrayList<>();
        for (JsonNode n : j.path("redirect_uris")) {
            if (!n.isTextual() || !allowed(n.asText())) throw new Refused(Why.DOCUMENT, "a redirect address is neither https nor this computer's loopback, or is this service's own host");
            r.add(n.asText());
        }
        if (!signsInWithNoSecret(j)) throw new Refused(Why.DOCUMENT, "it signs in with a secret of its own, which this service does not take");
        return new Client(id, name, r, DOCUMENT);
    }

    /**
     * An app's name as it is shown: its own words, at most 100 characters, without control characters or the marks that turn the
     * direction of text, which could make a name read as another on the approval page or move the cursor in the operator's terminal.
     */
    static String cleanName(String name) {
        String s = (name == null ? "" : name).replaceAll("[\\p{Cc}\\u061C\\u200B-\\u200F\\u2028-\\u202E\\u2060-\\u2069\\uFEFF]", "").strip();
        return s.length() > 100 ? s.substring(0, 100) : s;
    }

    /** Whether an app says it signs in with no secret: token_endpoint_auth_method none or unsaid, or none among the methods it lists. */
    static boolean signsInWithNoSecret(JsonNode j) {
        JsonNode one = j.get("token_endpoint_auth_method"), many = j.get("token_endpoint_auth_methods_supported");
        if (many != null && many.isArray()) { for (JsonNode m : many) if ("none".equals(m.asText())) return true; return false; }
        return one == null || one.isNull() || "none".equals(one.asText());
    }

    private static final Pattern MAX_AGE = Pattern.compile("(?i)(?:^|[,\\s])max-age\\s*=\\s*\"?(\\d{1,10})");

    /** How long a document is kept for its Cache-Control: max-age within the bounds; the least for no-store, no-cache or max-age 0; an hour when unsaid. */
    static long keepFor(String cacheControl) {
        String c = cacheControl == null ? "" : cacheControl.toLowerCase(Locale.ROOT);
        if (c.contains("no-store") || c.contains("no-cache")) return KEEP_LEAST_MS;
        Matcher m = MAX_AGE.matcher(c);
        if (!m.find()) return KEEP_UNSAID_MS;
        long ms = Long.parseLong(m.group(1)) * 1000L;
        return Math.max(KEEP_LEAST_MS, Math.min(KEEP_MOST_MS, ms));
    }

    // ---- registration by request (RFC 7591) ----

    /**
     * How many registrations nobody has asked with are kept at most, from every address and from one; and for how long. Twenty from one
     * address: a program registers once for each connection it sets up and its person asks with it within minutes, so twenty waiting at
     * once is more than any one machine needs, and a flood from one address gives up its own; a hosted assistant registering for many
     * people from one address is asked with within seconds of each registration, and an asked one is never given up.
     */
    static final int UNUSED_MOST = 500, PER_ADDRESS = 20;
    static final long UNUSED_MS = 86_400_000L;
    /** How long a registration that was used is kept after its last connection ended and none was made with it. */
    static final long FORGOTTEN_MS = 90 * 86_400_000L;

    /** A registration asked for, refused: the error RFC 7591 names and its description. */
    static final class Invalid extends IOException {
        final String error;
        Invalid(String error, String description) { super(description); this.error = error; }
    }

    /** The registration a request asks for, checked; the answer's body once it is kept. */
    static ObjectNode register(AccountStore store, JsonNode j, long now, String address) throws IOException {
        if (j == null || !j.isObject()) throw new Invalid("invalid_client_metadata", "The body is a JSON object of client metadata.");
        JsonNode method = j.get("token_endpoint_auth_method");
        if (method != null && !method.isNull() && !"none".equals(method.asText())) throw new Invalid("invalid_client_metadata", "Only apps that sign in with no secret register here: token_endpoint_auth_method none.");
        if (!j.path("redirect_uris").isArray() || j.path("redirect_uris").isEmpty() || j.path("redirect_uris").size() > 10) throw new Invalid("invalid_redirect_uri", "redirect_uris is a list of one to ten addresses.");
        List<String> r = new ArrayList<>();
        for (JsonNode n : j.path("redirect_uris")) {
            if (!n.isTextual() || !allowed(n.asText())) throw new Invalid("invalid_redirect_uri", "Each redirect address is https, or http on this computer's loopback (127.0.0.1, [::1] or localhost), and not this service's own host.");
            if (!r.contains(n.asText())) r.add(n.asText());
        }
        for (JsonNode g : j.path("grant_types")) if (!g.asText().equals("authorization_code") && !g.asText().equals("refresh_token")) throw new Invalid("invalid_client_metadata", "grant_types are authorization_code and refresh_token here.");
        for (JsonNode g : j.path("response_types")) if (!g.asText().equals("code")) throw new Invalid("invalid_client_metadata", "response_types is code here.");
        String type = j.path("application_type").asText("web");
        if (!type.equals("web") && !type.equals("native")) throw new Invalid("invalid_client_metadata", "application_type is web or native.");
        String name = j.path("client_name").isTextual() ? cleanName(j.path("client_name").asText()) : "";
        String id = PREFIX + AccountStore.secret(24);
        ArrayNode uris = Statement.M.createArrayNode();
        r.forEach(uris::add);
        store.appClientAdd(id, name, Statement.M.writeValueAsString(uris), type, address, now, UNUSED_MOST, PER_ADDRESS, UNUSED_MS);
        ObjectNode o = Statement.M.createObjectNode();
        o.put("client_id", id);
        o.put("client_id_issued_at", now / 1000);
        if (!name.isEmpty()) o.put("client_name", name);
        o.set("redirect_uris", uris);
        o.putArray("grant_types").add("authorization_code").add("refresh_token");
        o.putArray("response_types").add("code");
        o.put("token_endpoint_auth_method", "none");
        o.put("application_type", type);
        LOG.info("An app registered: {} ({} redirect address{})", id.substring(0, PREFIX.length() + 6) + "…", r.size(), r.size() == 1 ? "" : "es");
        return o;
    }
}
