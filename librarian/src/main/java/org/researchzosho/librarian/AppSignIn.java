package org.researchzosho.librarian;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import org.researchzosho.Config;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.URI;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.LongSupplier;
import java.util.regex.Pattern;

import static org.researchzosho.librarian.Pages.esc;
import static org.researchzosho.librarian.Pages.t;

/**
 * Sign-in from an assistant's own app (2026-12-05): the account service as its own OAuth authorization server and as the resource server of
 * its two MCP addresses, {@code /mcp} and {@code /rpc} (the MCP specification 2026-07-28, "Authorization"; OAuth 2.1 with PKCE, RFC 8414,
 * 9728, 8707, 9207, 7591, 7009, 6750). An app finds the service through the discovery documents, opens the authorization in the person's
 * browser, where the person signs in as ever and approves it on a page that names the app and the site it returns to, and gets a one-time
 * code it turns in, with the secret it began with, for an access token (an hour) and a refresh token. A connection is what a key is: one
 * library, read or read and write, never more than its person may do at that moment; it renews itself, and ends after
 * {@code accounts_oauth_idle_days} without use, or when the person removes it under "Connected apps" on their account page. A token is a
 * credential at the MCP address it was issued for and nowhere else.
 *
 * <p>It is on when accounts are on, {@code accounts_address} is an https address with no path, and {@code accounts_oauth} is not off. The
 * authorization's own endpoints answer only a request that a trusted router ({@code trusted_proxy}) says came over https. A library of one's
 * own (accounts off) has none of it. Every secret is kept as its SHA-256 and never written to a log or the audit log.
 */
final class AppSignIn {
    private AppSignIn() { }

    private static final Logger LOG = LoggerFactory.getLogger(AppSignIn.class);

    /** The settings: on or off, the days a connection lasts unused (0: for ever), the sites apps may send a person back to, registration by request. */
    static final String SETTING = "RESEARCHZOSHO_ACCOUNTS_OAUTH", IDLE_DAYS = "RESEARCHZOSHO_ACCOUNTS_OAUTH_IDLE_DAYS", SITES = "RESEARCHZOSHO_ACCOUNTS_OAUTH_SITES",
            REGISTER = "RESEARCHZOSHO_ACCOUNTS_OAUTH_REGISTER";
    static final int IDLE_DAYS_UNSET = 14;

    /** The addresses. */
    static final String AUTHORIZE = "/oauth/authorize", TOKEN = "/oauth/token", REVOKE = "/oauth/revoke", REGISTRATION = "/oauth/register",
            RESOURCE_DOC = "/.well-known/oauth-protected-resource", SERVER_DOC = "/.well-known/oauth-authorization-server";
    private static final Set<String> OWN = Set.of(AUTHORIZE, TOKEN, REVOKE, REGISTRATION, SERVER_DOC, RESOURCE_DOC, RESOURCE_DOC + AgentTools.PATH, RESOURCE_DOC + AgentTools.EVERY);

    /** What a token begins with: an access token, a refresh token. Neither is a key ({@link ApiKeys#PREFIX}). */
    static final String ACCESS = "rzo_", REFRESH = "rzr_";
    /** The cookie that carries an authorization begun before the person signed in, for ten minutes. */
    static final String COOKIE = "rz_app";
    /** How the audit log says an app acted. */
    static final String VIA = "app";

    /**
     * The mark a library under the service puts on an answer at an MCP address, which the service reads and never passes on
     * ({@link AccountService}'s NOT_PASSED): {@link #SIGN_IN}, a caller with no account was refused for want of one; {@link #WRITE}, a
     * key or a connection that reads only asked for a tool that writes.
     */
    static final String MARK = "X-RZ-Refused", SIGN_IN = "sign-in", WRITE = "write";

    /** How long a code, an access token, and an authorization being looked at stand; the most connections an account keeps. */
    static final long CODE_MS = 60_000L, ACCESS_MS = 3_600_000L, REQUEST_MS = 10 * 60_000L;
    static final int MOST = 50;

    /** The clock: the store's own rows of sign-in are written with it. Private, set only through {@link #clock} (package access: a test's). */
    private static volatile LongSupplier CLOCK = System::currentTimeMillis;
    static long now() { return CLOCK.getAsLong(); }

    /** A test's clock set (null: the real one again); this program sets it nowhere, and says so in its log if it ever is. */
    static void clock(LongSupplier c) {
        if (c != null) LOG.warn("A clock of its own is set for sign-in from apps: a test's, never this program's.");
        CLOCK = c == null ? System::currentTimeMillis : c;
    }

    /** The longest authorization request taken, in characters of its query; a longer one is refused before anything is kept (M1). */
    static final int MOST_QUERY = 8192;
    /** The query of the authorization request a browser comes back to after its person signed in, or proved it is them again. */
    static final String RESUME = "resume", PROVED = "proved";

    // ---- on or off ----

    /** The service's public address when it is an https address with no path (the issuer and the base of every address here); null otherwise. */
    static String base() {
        String a = Config.get(AccountService.ADDRESS);
        if (a == null || a.isBlank()) return null;
        String s = a.strip().replaceAll("/+$", "");
        URI u = AppClients.uri(s);
        if (u == null || !"https".equals(u.getScheme()) || u.getHost() == null || u.getRawUserInfo() != null || u.getRawQuery() != null || u.getRawFragment() != null) return null;
        return u.getRawPath() == null || u.getRawPath().isEmpty() ? s : null;
    }

    /** Whether apps sign in here: accounts_oauth not off, and the address an https one with no path (accounts are on wherever this runs). */
    static boolean on() {
        String v = Config.live(SETTING);
        if (v != null && v.strip().equalsIgnoreCase("off")) return false;
        return base() != null;
    }

    /** The days a connection lasts unused: the setting, 14 unless set; 0 for ever. */
    static int idleDays() {
        String v = Config.live(IDLE_DAYS);
        if (v == null || !v.strip().matches("\\d{1,5}")) return IDLE_DAYS_UNSET;
        return Integer.parseInt(v.strip());
    }

    /** Whether an app may register by request: unless accounts_oauth_register is off. */
    static boolean registers() { String v = Config.live(REGISTER); return v == null || !v.strip().equalsIgnoreCase("off"); }

    static boolean own(String path) { return OWN.contains(path); }
    static boolean mcp(String path) { return AgentTools.PATH.equals(path) || AgentTools.EVERY.equals(path); }

    /**
     * status's and serve's line: whether apps sign in, and at which address, or why not; "" where nothing was asked of it (no https address,
     * and accounts_oauth unset), whose lines are as they were.
     */
    static String statusLine() {
        String v = Config.live(SETTING);
        if (v != null && v.strip().equalsIgnoreCase("off")) return "Apps: an assistant's own app does not sign in here (accounts_oauth is off); a program uses a key.";
        String b = base();
        if (b == null) return v == null || v.isBlank() ? "" : "Apps: an assistant's own app does not sign in here, because accounts_address is not an https address with no path; a program uses a key.";
        int days = idleDays();
        return "Apps: an assistant's own app signs in at " + b + AgentTools.PATH + " (and " + b + AgentTools.EVERY + "), through a router named in trusted_proxy that says it came over https"
                + (days == 0 ? "; a connection lasts until its person removes it" : "; a connection unused for " + days + (days == 1 ? " day" : " days") + " ends")
                + (registers() ? "" : "; registration by request is off") + (AppClients.sites() == null ? "." : "; only to " + String.join(", ", AppClients.sites()) + ".");
    }

    // ---- what a person reads, and the page an app is refused on ----

    /** A page of the authorization: never framed, never cached, the referrer kept. */
    static void page(HttpExchange x, int status, String html) throws IOException {
        byte[] bytes = html.getBytes(StandardCharsets.UTF_8);
        x.getResponseHeaders().set("Content-Type", "text/html; charset=utf-8");
        x.getResponseHeaders().set("Cache-Control", "no-store");
        x.getResponseHeaders().set("Content-Security-Policy", Pages.POLICY);
        x.getResponseHeaders().set("X-Frame-Options", "DENY");
        x.getResponseHeaders().set("Referrer-Policy", "no-referrer");
        x.sendResponseHeaders(status, bytes.length);
        try (OutputStream os = x.getResponseBody()) { os.write(bytes); }
    }

    private static void refusedPage(AccountService svc, HttpExchange x, AccountService.Who who, int status, String said) throws IOException {
        page(x, status, AccountPages.shell(svc, who != null && who.browser() ? who : null, t("This app cannot connect"), "<p class=\"err\">" + esc(said) + "</p>"));
    }

    /** The site a person is sent back to as they read it: its host, or a program on this computer. */
    static String siteSaid(String site) { return site.isEmpty() ? t("a program on this computer") : site; }

    // ---- the challenges ----

    /** The address of the protected resource document of an MCP address. */
    static String resourceDoc(String path) { return base() + RESOURCE_DOC + path; }

    /** A 401's challenge at an MCP address: where its document is, the scopes; and invalid_token when a token was shown and is no good. */
    static String challenge(String path, boolean invalid) {
        return "Bearer " + (invalid ? "error=\"invalid_token\", " : "") + "resource_metadata=\"" + resourceDoc(path) + "\", scope=\"read write\"";
    }

    /** The answer to a token that is no good at an MCP address: 401, never a caller with no account. */
    static void unauthorized(HttpExchange x, String path) throws IOException {
        x.getRequestBody().close();
        x.getResponseHeaders().set("WWW-Authenticate", challenge(path, true));
        AccountService.json(x, 401, AccountService.error("unauthorized", "This app's sign-in is no good here: it ran out, was ended, or is for another address. The app signs in again."));
    }

    /** A token that is no good: a 401 at the MCP address it was shown at. */
    static final class Unauthorized extends IOException { Unauthorized() { super("no good"); } }

    /**
     * The status an answer of a library goes back with, by the mark it carries: a caller with no account refused for want of one, 401 with
     * the challenge; a connection that reads only, asking for what writes, 403 with insufficient_scope. A mark on any other answer changes
     * nothing: only these two callers' answers are read for it, and the mark itself never leaves the service.
     */
    static int marked(HttpExchange x, AccountService.Who who, String mark, int status, String path) {
        if (status != 200 || !mcp(path) || !on()) return status;
        if (SIGN_IN.equals(mark) && who == null) { x.getResponseHeaders().set("WWW-Authenticate", challenge(path, false)); return 401; }
        if (WRITE.equals(mark) && who != null && who.app() != null) {
            x.getResponseHeaders().set("WWW-Authenticate", "Bearer error=\"insufficient_scope\", scope=\"write\", resource_metadata=\"" + resourceDoc(path) + "\", error_description=\"This connection reads only; writing needs it approved to read and write.\"");
            return 403;
        }
        return status;
    }

    /**
     * The mark a library puts on an MCP answer (in the library, under an account service): {@link #SIGN_IN} for a caller with no account
     * refused because the call needs one (the free door's sentence, or a free call whose count is used up: the result's own sign_in);
     * {@link #WRITE} for a key that reads only refused a tool that writes; null for every other answer.
     */
    static String mark(ObjectNode env, Vouching.Free free, Patrons.Patron patron) {
        if (env == null) return null;
        JsonNode e = env.path("error");
        if (free != null) {
            if (e.isObject() && e.path("message").asText("").equals(FreeCalls.needsAccount(free.signIn(), free.tools()))) return SIGN_IN;
            if (env.path("result").path("structuredContent").path("sign_in").isTextual()) return SIGN_IN;   // the count used up: Metered.signIn puts it at the top of the result
            return null;
        }
        if (patron != null && Patrons.KEY_READ.equals(patron.runtime()) && e.isObject() && e.path("message").asText("").startsWith(READS_ONLY)) return WRITE;
        return null;
    }

    /** How every refusal of a key that reads only begins (Patrons.check, McpSetup, AccountPages.access). */
    static final String READS_ONLY = "This key reads only.";

    // ---- the token as a credential ----

    static String hash(String secret) { return Patrons.sha256(secret.strip()); }

    /**
     * The caller an access token is, at the MCP address it was issued for: the account, as a key of the connection's library and level
     * that changes none of the library's people or keys ({@link Statement#APP} or {@link Statement#APP_READ}). A token that is not known, ran out, was ended, belongs to a connection unused
     * for too long, or was issued for the other address is {@link Unauthorized}; an account suspended or being deleted is refused as its
     * keys are.
     */
    static AccountService.Who who(AccountService svc, HttpExchange x, String bearer) throws IOException {
        long now = now();
        AccountStore store = svc.store;
        housekeep(svc, now);
        AccountStore.AppToken tk = bearer.startsWith(ACCESS) ? store.appToken(hash(bearer)) : null;
        if (tk == null || !tk.kind().equals("access") || !tk.state().equals("live") || tk.expiresAt() <= now) throw new Unauthorized();
        AccountStore.AppConnection c = store.appConnection(tk.connection());
        if (c == null || ended(svc, c, now)) throw new Unauthorized();
        if (!c.resource().equals(base() + x.getRequestURI().getPath())) throw new Unauthorized();   // issued for the other address
        AccountStore.Account a = store.account(c.account());
        if (a != null && (a.state().equals("suspended") || a.state().equals("deleting"))) throw ProtocolError.forbidden(AccountActs.notActiveSaid(store, a));
        if (a == null || !a.active() || store.isGuest(a.id())) throw new Unauthorized();
        store.appUsed(c.id(), now);
        AccountStore.Key k = new AccountStore.Key(c.id(), "", a.id(), c.library(), c.level(), c.name(), c.madeAt(), "");
        return new AccountService.Who(a, c.level().equals(Statement.READ) ? Statement.APP_READ : Statement.APP, k, null, c.id());
    }

    /** Whether a connection has gone unused for longer than the setting lets it: then it is ended now, and the audit log says so. */
    static boolean ended(AccountService svc, AccountStore.AppConnection c, long now) throws IOException {
        int days = idleDays();
        if (days <= 0 || c.usedAt() >= now - days * 86_400_000L) return false;
        if (svc.store.appEnd(c.id()) != null) AccountActs.audit(svc.store, AccountActs.By.service(), "app_idle_ended", c.account(), c.library(), AccountActs.detail().put("app", c.name()));
        return true;
    }

    private static volatile long kept;

    /** Once an hour: the connections unused for too long ended, and the registrations nobody uses forgotten. */
    static void housekeep(AccountService svc, long now) {
        if (now - kept < 3_600_000L && now >= kept) return;
        kept = now;
        try {
            int days = idleDays();
            if (days > 0) for (AccountStore.AppConnection c : svc.store.appIdle(now - days * 86_400_000L)) ended(svc, c, now);
            svc.store.appClientsPrune(now, AppClients.UNUSED_MS, AppClients.FORGOTTEN_MS);
        } catch (IOException e) { LOG.warn("The apps' connections could not be swept: {}", e.getMessage()); }
    }

    // ---- the requests ----

    /** One of the addresses of this class, while apps sign in here. */
    static void handle(AccountService svc, HttpExchange x, AccountService.Who who, String path, String method) throws IOException {
        housekeep(svc, now());
        if (path.startsWith(RESOURCE_DOC) || path.equals(SERVER_DOC)) { discovery(x, path, method); return; }
        if (!Proxy.https(x)) {   // the authorization's endpoints over https alone, as a router named in trusted_proxy says (MCP: "MUST be served over HTTPS")
            x.getRequestBody().close();
            if (path.equals(AUTHORIZE)) inLanguage(x, () -> refusedPage(svc, x, who, 403, t("Apps connect here only over https.")));
            else oauthJson(x, 400, oauthError("invalid_request", "This endpoint answers over https only."));
            return;
        }
        switch (path) {
            case AUTHORIZE -> inLanguage(x, () -> { if (method.equals("POST")) approve(svc, x, who); else if (method.equals("GET")) authorize(svc, x, who); else notAllowed(x, "GET, POST"); });
            case TOKEN -> { if (method.equals("POST")) token(svc, x); else notAllowed(x, "POST"); }
            case REVOKE -> { if (method.equals("POST")) revoke(svc, x); else notAllowed(x, "POST"); }
            case REGISTRATION -> { if (method.equals("POST")) register(svc, x); else notAllowed(x, "POST"); }
            default -> notAllowed(x, "GET");
        }
    }

    private interface Work { void run() throws IOException; }

    /** Work done in the person's language: the one they chose here, else their browser's. */
    private static void inLanguage(HttpExchange x, Work w) throws IOException {
        Chrome.here(Chrome.choose(null, null, AccountService.query(x).get(Chrome.QUERY), Pages.cookie(x, Chrome.COOKIE), x.getRequestHeaders().getFirst("Accept-Language")));
        try { w.run(); } finally { Chrome.clear(); }
    }

    private static void notAllowed(HttpExchange x, String allow) throws IOException {
        x.getRequestBody().close();
        x.getResponseHeaders().set("Allow", allow);
        x.sendResponseHeaders(405, -1);
    }

    // ---- discovery (RFC 9728, RFC 8414) ----

    /** The protected resource documents of /mcp and /rpc, and the authorization server's; every address built from accounts_address, never a request's Host. */
    static void discovery(HttpExchange x, String path, String method) throws IOException {
        x.getRequestBody().close();
        if (!method.equals("GET") && !method.equals("HEAD")) { notAllowed(x, "GET"); return; }
        String b = base();
        ObjectNode o = Statement.M.createObjectNode();
        if (path.equals(SERVER_DOC)) {
            o.put("issuer", b);
            o.put("authorization_endpoint", b + AUTHORIZE);
            o.put("token_endpoint", b + TOKEN);
            if (registers()) o.put("registration_endpoint", b + REGISTRATION);
            o.put("revocation_endpoint", b + REVOKE);
            o.putArray("scopes_supported").add("read").add("write").add("offline_access");
            o.putArray("response_types_supported").add("code");
            o.putArray("response_modes_supported").add("query");
            o.putArray("grant_types_supported").add("authorization_code").add("refresh_token");
            o.putArray("code_challenge_methods_supported").add("S256");
            o.putArray("token_endpoint_auth_methods_supported").add("none");
            o.putArray("revocation_endpoint_auth_methods_supported").add("none");
            o.put("client_id_metadata_document_supported", true);
            o.put("authorization_response_iss_parameter_supported", true);
            // the service's own terms and privacy policy, when whoever runs it set their addresses (RFC 8414; 0.8.12)
            String terms = AccountPages.paper(AccountPages.TERMS), privacy = AccountPages.paper(AccountPages.PRIVACY);
            if (!terms.isEmpty()) o.put("op_tos_uri", terms);
            if (!privacy.isEmpty()) o.put("op_policy_uri", privacy);
        } else {
            // the path form names its own address; the root form names the agents' address, the one people are given (an MCP client asks
            // the root only when a 401 did not say where to look, and every 401 here does)
            String resource = path.equals(RESOURCE_DOC + AgentTools.EVERY) ? AgentTools.EVERY : AgentTools.PATH;
            o.put("resource", b + resource);
            o.putArray("authorization_servers").add(b);
            o.putArray("scopes_supported").add("read").add("write");
            o.putArray("bearer_methods_supported").add("header");
            o.put("resource_name", "ResearchZosho");
        }
        byte[] bytes = Statement.M.writeValueAsBytes(o);
        x.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        x.getResponseHeaders().set("Cache-Control", "public, max-age=300");
        x.sendResponseHeaders(200, method.equals("HEAD") ? -1 : bytes.length);
        if (!method.equals("HEAD")) try (OutputStream os = x.getResponseBody()) { os.write(bytes); }
    }

    // ---- the authorization request, in the person's browser ----

    /** A request's parameters, each once; null when one is given twice (RFC 6749, 3.1: "MUST NOT be included more than once"). */
    static Map<String, String> params(String raw) {
        Map<String, String> m = new LinkedHashMap<>();
        if (raw == null || raw.isEmpty()) return m;
        for (String kv : raw.split("&")) {
            if (kv.isEmpty()) continue;
            int eq = kv.indexOf('=');
            String k, v;
            try { k = URLDecoder.decode(eq < 0 ? kv : kv.substring(0, eq), StandardCharsets.UTF_8); v = eq < 0 ? "" : URLDecoder.decode(kv.substring(eq + 1), StandardCharsets.UTF_8); }
            catch (IllegalArgumentException e) { return null; }
            if (m.put(k, v) != null) return null;
        }
        return m;
    }

    private static final Pattern CHALLENGE = Pattern.compile("[A-Za-z0-9_-]{43}"), VERIFIER = Pattern.compile("[A-Za-z0-9._~-]{43,128}");

    /** An authorization checked: the app, its redirect address, the challenge, the address it is for, the most it may be given, the state. */
    record Asked(AppClients.Client client, String redirect, String state, String challenge, String resource, String level) {
        ObjectNode json() {
            ObjectNode o = Statement.M.createObjectNode();
            o.put("client", client.id()); o.put("name", client.name() == null ? "" : client.name()); o.put("kind", client.kind());
            o.put("redirect", redirect); o.put("state", state == null ? "" : state); o.put("has_state", state != null); o.put("challenge", challenge); o.put("resource", resource); o.put("level", level);
            return o;
        }
        static Asked of(JsonNode o) {
            return new Asked(new AppClients.Client(o.path("client").asText(), o.path("name").asText("").isEmpty() ? null : o.path("name").asText(), List.of(o.path("redirect").asText()), o.path("kind").asText()),
                    o.path("redirect").asText(), o.path("has_state").asBoolean() ? o.path("state").asText() : null, o.path("challenge").asText(), o.path("resource").asText(), o.path("level").asText());
        }
    }

    /** Where an answer goes back to the app: its redirect address with the parameters, its state and this service's iss (RFC 9207). */
    static String back(String redirect, String state, String... kv) {
        StringBuilder b = new StringBuilder(redirect).append(redirect.contains("?") ? '&' : '?');
        for (int i = 0; i + 1 < kv.length; i += 2) b.append(kv[i]).append('=').append(enc(kv[i + 1])).append('&');
        if (state != null) b.append("state=").append(enc(state)).append('&');
        return b.append("iss=").append(enc(base())).toString();
    }

    static String enc(String s) { return URLEncoder.encode(s, StandardCharsets.UTF_8); }

    /** The canonical form of a resource asked for (scheme and host in small letters, https's own port left out); null when it cannot be one. */
    static String canonical(String resource) {
        URI u = AppClients.uri(resource);
        if (u == null || u.getScheme() == null || u.getHost() == null || u.getRawQuery() != null || u.getRawFragment() != null || u.getRawUserInfo() != null) return null;
        String scheme = u.getScheme().toLowerCase(Locale.ROOT);
        int port = u.getPort() == 443 && scheme.equals("https") ? -1 : u.getPort();
        return scheme + "://" + u.getHost().toLowerCase(Locale.ROOT) + (port < 0 ? "" : ":" + port) + (u.getRawPath() == null ? "" : u.getRawPath());
    }

    /** The MCP address of this service a resource is, as tokens are bound to it; null when it is none of this service's. */
    static String ours(String resource) {
        String c = resource == null ? null : canonical(resource);
        if (c == null) return null;
        for (String p : List.of(AgentTools.PATH, AgentTools.EVERY)) if (c.equals(canonical(base() + p))) return base() + p;
        return null;
    }

    /** The checks the request itself makes before anything is shown or sent anywhere: the app and its redirect address first; then the rest, an error back to the app. */
    private static Asked asked(AccountService svc, HttpExchange x, AccountService.Who who, String raw) throws IOException {
        Map<String, String> q = raw != null && raw.length() > MOST_QUERY ? null : params(raw);
        if (q == null) { refusedPage(svc, x, who, 400, t("This request is not one this service takes. Start again from the app.")); return null; }
        AppClients.Client client = client(svc, x, who, q.get("client_id"));
        if (client == null) return null;
        String redirect = q.get("redirect_uri");
        if (redirect == null || !AppClients.allowed(redirect) || !AppClients.matches(client.redirects(), redirect)) {
            refusedPage(svc, x, who, 400, t("The app asked to send you back to an address it did not give as its own, so nothing was sent there.")); return null;
        }
        if (!AppClients.siteAllowed(redirect)) { refusedPage(svc, x, who, 403, sitesSaid(redirect)); return null; }
        String state = q.get("state");
        if (state != null && state.length() > 2000) { redirectBack(x, redirect, null, "invalid_request"); return null; }
        if (!"code".equals(q.get("response_type"))) { redirectBack(x, redirect, state, "unsupported_response_type"); return null; }
        String challenge = q.get("code_challenge");
        if (challenge == null || !"S256".equals(q.get("code_challenge_method")) || !CHALLENGE.matcher(challenge).matches()) { redirectBack(x, redirect, state, "invalid_request"); return null; }
        String resource = ours(q.get("resource"));
        if (resource == null) { redirectBack(x, redirect, state, "invalid_target"); return null; }
        String level = levelAsked(q.get("scope"));
        if (level == null) { redirectBack(x, redirect, state, "invalid_scope"); return null; }
        return new Asked(client, redirect, state, challenge, resource, level);
    }

    /** What a person is told when the operator's list of sites does not hold where the app would send them back. */
    static String sitesSaid(String redirect) {
        String site = AppClients.site(redirect);
        return site.isEmpty() ? t("Whoever runs this service does not let programs on your own computer connect.") : t("Whoever runs this service lets apps connect from some sites only, and {0} is not one of them.", site);
    }

    /**
     * The app a request names, or null when it was refused with its page: a document the service has not got is fetched only within the
     * asking address's limit on new apps (L1); a registration by request is marked as asked with, and the cap never gives it up (M2).
     */
    private static AppClients.Client client(AccountService svc, HttpExchange x, AccountService.Who who, String id) throws IOException {
        String from = RateLimits.ofAddress(x);
        AppClients.Fetching fetching = () -> {
            RateLimits.Refused over = svc.limits.full(RateLimits.Limit.REGISTER, from);
            if (over != null) throw new AppClients.Limited(over);
            svc.limits.mark(RateLimits.Limit.REGISTER, from);
        };
        try {
            AppClients.Client c = AppClients.resolve(svc.store, id, fetching);
            if (c.kind().equals(AppClients.REGISTERED)) svc.store.appClientAsked(c.id(), now());
            return c;
        } catch (AppClients.Limited e) {
            RateLimits.retryAfter(x, e.refused);
            refusedPage(svc, x, who, 429, e.refused.said());
            return null;
        } catch (AppClients.Refused e) {
            LOG.info("An app was refused: {}", e.getMessage().replaceAll("[^\\x20-\\x7e]", "?"));
            refusedPage(svc, x, who, 400, e.why == AppClients.Why.DOCUMENT ? t("The app's description at {0} could not be read, or it does not describe the app as it should. Start again from the app, or ask whoever made it.", hostOf(id))
                    : t("The app did not say who it is, or this service does not know it. Start again from the app."));
            return null;
        }
    }

    private static String hostOf(String id) { URI u = AppClients.uri(id); return u == null || u.getHost() == null ? "?" : u.getHost(); }

    /** The most a request's scope lets a connection be: write unless it names read alone; null when it names a scope this service has not. */
    static String levelAsked(String scope) {
        if (scope == null || scope.isBlank()) return Statement.WRITE;
        boolean read = false, write = false;
        for (String s : scope.strip().split(" +")) {
            switch (s) { case "read" -> read = true; case "write" -> write = true; case "offline_access" -> { } default -> { return null; } }
        }
        return read && !write ? Statement.READ : Statement.WRITE;
    }

    private static void redirectBack(HttpExchange x, String redirect, String state, String error) throws IOException {
        x.getRequestBody().close();
        Pages.redirect(x, back(redirect, state, "error", error));
    }

    /** GET /oauth/authorize: the request checked; a person not signed in signs in and comes back to it; one signed in is shown the approval. */
    private static void authorize(AccountService svc, HttpExchange x, AccountService.Who who) throws IOException {
        x.getRequestBody().close();
        String raw = x.getRequestURI().getRawQuery();
        if (PROVED.equals(raw)) { proved(svc, x, who); return; }
        Asked a = RESUME.equals(raw) ? resumed(svc, x, who) : asked(svc, x, who, raw);
        if (a == null) return;
        if (who == null || !who.browser()) {   // signed in first, and back here after: the request as it was checked kept here, the cookie naming it (M1)
            String handle = AccountStore.secret(24);
            svc.store.pendingPut("app:" + hash(handle), Statement.M.writeValueAsString(a.json()));
            x.getResponseHeaders().add("Set-Cookie", COOKIE + "=" + handle + "; Path=/; HttpOnly; SameSite=Lax" + (Pages.secure(x) ? "; Secure" : "") + "; Max-Age=600");
            Pages.redirect(x, "/login");
            return;
        }
        show(svc, x, who, a);
    }

    /** The approval shown to a signed-in browser for a request checked: kept bound to its session, under a handle the page carries. */
    private static void show(AccountService svc, HttpExchange x, AccountService.Who who, Asked a) throws IOException {
        AccountStore.Account me = who.account();
        if (!me.active()) { refusedPage(svc, x, who, 403, AccountActs.notActiveSaid(svc.store, me)); return; }
        List<String[]> grants = grants(svc, me, a.level());
        if (grants.isEmpty()) { refusedPage(svc, x, who, 403, t("You have no library to connect an app to.")); return; }
        if (standing(svc.store, me.id()).size() >= MOST) { refusedPage(svc, x, who, 403, t("You have {0} connected apps already. Remove one on your account page first.", MOST)); return; }
        String handle = AccountStore.secret(24);
        svc.store.appRequestPut(hash(handle), hash(who.session()), Statement.M.writeValueAsString(a.json()), now(), REQUEST_MS);
        page(x, 200, approvalPage(svc, who, a, handle, grants));
    }

    /**
     * The request this browser began before its person signed in, taken once, by the handle its cookie carries (never by anything in the
     * address), and checked again: the app still known, its redirect address still one it gave, its site still allowed.
     */
    private static Asked resumed(AccountService svc, HttpExchange x, AccountService.Who who) throws IOException {
        String handle = Pages.cookie(x, COOKIE);
        String kept = handle == null || handle.isBlank() ? null : svc.store.pendingTake("app:" + hash(handle));
        x.getResponseHeaders().add("Set-Cookie", COOKIE + "=; Path=/; HttpOnly; SameSite=Lax" + (Pages.secure(x) ? "; Secure" : "") + "; Max-Age=0");
        if (kept == null) { refusedPage(svc, x, who, 403, t("This request was used already, or it ran out. Start again from the app.")); return null; }
        Asked a = Asked.of(Statement.M.readTree(kept));
        AppClients.Client client = client(svc, x, who, a.client().id());
        if (client == null) return null;
        if (!AppClients.allowed(a.redirect()) || !AppClients.matches(client.redirects(), a.redirect())) {
            refusedPage(svc, x, who, 400, t("The app asked to send you back to an address it did not give as its own, so nothing was sent there.")); return null;
        }
        if (!AppClients.siteAllowed(a.redirect())) { refusedPage(svc, x, who, 403, sitesSaid(a.redirect())); return null; }
        return new Asked(client, a.redirect(), a.state(), a.challenge(), a.resource(), a.level());
    }

    /** Where a proof of a provider's sign-in begun from an approval comes back to: that approval, kept for this session (L9). */
    private static final String AGAIN = "again-app:";

    /** The approval this browser asked to prove itself for, shown again once it has: the request it was looking at, as kept for its session. */
    private static void proved(AccountService svc, HttpExchange x, AccountService.Who who) throws IOException {
        if (who == null || !who.browser()) { refusedPage(svc, x, null, 403, t("Sign in, and start again from the app.")); return; }
        String session = hash(who.session());
        String handle = svc.store.pendingTake(AGAIN + session);
        String body = handle == null ? null : svc.store.appRequest(hash(handle), session, now(), REQUEST_MS);
        if (body == null) { refusedPage(svc, x, who, 403, t("This request was used already, or it ran out. Start again from the app.")); return; }
        Asked a = Asked.of(Statement.M.readTree(body));
        List<String[]> grants = grants(svc, who.account(), a.level());
        if (grants.isEmpty()) { refusedPage(svc, x, who, 403, t("You have no library to connect an app to.")); return; }
        page(x, 200, approvalPage(svc, who, a, handle, grants));
    }

    /** Where a provider's proof goes on to: back to the approval it was begun from, when it was (L9); null otherwise. */
    static String backAfterProof(AccountService svc, AccountService.Who who) throws IOException {
        if (who == null || who.session() == null || !on()) return null;
        String session = hash(who.session());
        String handle = svc.store.pendingTake(AGAIN + session);
        if (handle == null) return null;
        svc.store.pendingPut(AGAIN + session, handle);   // read, and kept for the page it leads to
        return AUTHORIZE + "?" + PROVED;
    }

    /** What a person may give a connection, as the page lists it: each library they may open, read and write where they may write and the app asked for it, then read. */
    static List<String[]> grants(AccountService svc, AccountStore.Account me, String most) throws IOException {
        List<String[]> out = new ArrayList<>();
        for (AccountStore.Library l : svc.store.librariesOf(me.id())) {
            if (!l.active() || !AccountActs.keeperOpen(svc.store, l) || svc.store.isGuestLibrary(l.id())) continue;
            String level = svc.store.level(l, me.id());
            if (level == null) continue;
            if (!level.equals(Statement.READ) && most.equals(Statement.WRITE)) out.add(new String[]{l.id() + ":" + Statement.WRITE, t("{0}: read and write", l.title())});
            out.add(new String[]{l.id() + ":" + Statement.READ, t("{0}: read only", l.title())});
        }
        return out;
    }

    static String approvalPage(AccountService svc, AccountService.Who who, Asked a, String handle, List<String[]> grants) {
        String site = AppClients.site(a.redirect());
        StringBuilder b = new StringBuilder();
        b.append("<p>").append(a.client().name() == null ? t("An app that gives no name asks to connect to a library of yours.") : t("An app that calls itself {0} asks to connect to a library of yours.", "<q>" + esc(a.client().name()) + "</q>")).append("</p>");
        b.append("<p>").append(site.isEmpty() ? t("When you approve, you are sent back to a program on this computer. Approve only if you started it yourself, on this computer, just now.")
                : t("When you approve, you are sent back to {0}.", "<b>" + esc(site) + "</b>")).append("</p>");
        b.append("<form method=\"post\" action=\"").append(AUTHORIZE).append("\" class=\"stack\"><input type=\"hidden\" name=\"request\" value=\"").append(esc(handle)).append("\">");
        b.append("<label>").append(t("What it may open")).append("<br><select name=\"grant\">");
        for (String[] g : grants) b.append("<option value=\"").append(esc(g[0])).append("\">").append(esc(g[1])).append("</option>");
        b.append("</select></label>");
        int days = idleDays();
        b.append("<p class=\"k\">").append(t("It can read that library, or read and write it, as you choose here. It cannot let anyone in, take anyone out, or make or revoke keys.")).append(' ')
         .append(days == 0 ? t("It stays connected until you remove it under Connected apps on your account page.") : t("It stays connected until you remove it under Connected apps on your account page, or after {0} days without use.", days)).append("</p>");
        b.append("<p><button name=\"op\" value=\"approve\">").append(t("Approve")).append("</button> <button name=\"op\" value=\"cancel\" class=\"quiet\">").append(t("Cancel")).append("</button></p></form>");
        return AccountPages.shell(svc, who, t("Connect an app"), b.toString());
    }

    /** POST /oauth/authorize: the person's answer, from this service's own page, by the browser it was shown to, once. */
    private static void approve(AccountService svc, HttpExchange x, AccountService.Who who) throws IOException {
        if (!OwnPage.allowed(x)) { OwnPage.refuse(x); return; }   // a form from another site is not carried out
        Map<String, String> form = Pages.form(new String(x.getRequestBody().readNBytes(64 * 1024), StandardCharsets.UTF_8), x.getRequestHeaders().getFirst("Content-Type"));
        if (who == null || !who.browser()) { refusedPage(svc, x, null, 403, t("Sign in, and start again from the app.")); return; }
        String handle = form.getOrDefault("request", ""), session = hash(who.session());
        String body = svc.store.appRequest(hash(handle), session, now(), REQUEST_MS);
        if (body == null) { refusedPage(svc, x, who, 403, t("This request was used already, or it ran out. Start again from the app.")); return; }
        Asked a = Asked.of(Statement.M.readTree(body));
        if (!AppClients.siteAllowed(a.redirect())) { svc.store.appRequestTake(hash(handle), session, now(), REQUEST_MS); refusedPage(svc, x, who, 403, sitesSaid(a.redirect())); return; }   // the list changed since the page was shown
        if ("cancel".equals(form.get("op"))) {
            if (svc.store.appRequestTake(hash(handle), session, now(), REQUEST_MS) == null) { refusedPage(svc, x, who, 403, t("This request was used already, or it ran out. Start again from the app.")); return; }
            onwards(svc, x, a.redirect(), back(a.redirect(), a.state(), "error", "access_denied"));
            return;
        }
        AccountStore.Account me = who.account();
        if (!me.active()) { refusedPage(svc, x, who, 403, AccountActs.notActiveSaid(svc.store, me)); return; }
        // it makes what a key is: the person shows it is them again when the last proof is older than five minutes, as for a key (SEC 7)
        if (!AccountPages.proven(svc, who)) {
            String typed = form.get("prove_password");
            if (typed == null) {
                svc.store.pendingPut(AGAIN + session, handle);   // a proof at the provider comes back to this approval (L9)
                page(x, 200, AccountPages.provePage(svc, who, form, null, AUTHORIZE));
                return;
            }
            RateLimits.Refused over = svc.limits.take(RateLimits.Limit.CHANGES, RateLimits.ofAccount(me.id()));
            if (over != null) { svc.limits.noted(me, AccountActs.By.of(who, x), over.limit()); RateLimits.retryAfter(x, over); page(x, 429, AccountPages.provePage(svc, who, form, over.said(), AUTHORIZE)); return; }
            if (!me.hasPassword() || !Passwords.check(me.passwordHash(), typed)) { page(x, 200, AccountPages.provePage(svc, who, form, t("That is not your password."), AUTHORIZE)); return; }
            svc.store.sessionProven(who.session());
        }
        String[] grant = form.getOrDefault("grant", "").split(":", 2);
        boolean given = false;
        if (grant.length == 2) for (String[] g : grants(svc, me, a.level())) if (g[0].equals(grant[0] + ":" + grant[1])) { given = true; break; }
        if (!given) { refusedPage(svc, x, who, 403, t("That library is not one you can open.")); return; }
        if (standing(svc.store, me.id()).size() >= MOST) { refusedPage(svc, x, who, 403, t("You have {0} connected apps already. Remove one on your account page first.", MOST)); return; }
        if (svc.store.appRequestTake(hash(handle), session, now(), REQUEST_MS) == null) { refusedPage(svc, x, who, 403, t("This request was used already, or it ran out. Start again from the app.")); return; }
        String code = AccountStore.secret(32);
        ObjectNode c = a.json();
        c.remove("state"); c.remove("has_state");
        c.put("account", me.id()); c.put("library", grant[0]); c.put("level", grant[1]); c.put("site", AppClients.site(a.redirect()));
        svc.store.appCodePut(hash(code), Statement.M.writeValueAsString(c), now());
        onwards(svc, x, a.redirect(), back(a.redirect(), a.state(), "code", code));
    }

    /** The browser sent back to the app: a page that goes on by itself (a form's answer may not redirect to another site: form-action 'self'). */
    private static void onwards(AccountService svc, HttpExchange x, String redirect, String to) throws IOException {
        String site = siteSaid(AppClients.site(redirect));
        page(x, 200, AccountPages.onwards(svc, t("Back to the app"), t("You are taken back to {0}.", site), to, esc(t("Go back to {0}", site))));
    }

    /**
     * Where a sign-in goes on to when this browser began an app's authorization before it signed in (the cookie, ten minutes): back to it,
     * where the request kept for that cookie is taken; null otherwise. Nothing of the request rides in the address.
     */
    static String backAfterSignIn(AccountService svc, HttpExchange x) throws IOException {
        String handle = Pages.cookie(x, COOKIE);
        return handle == null || handle.isBlank() || !on() ? null : AUTHORIZE + "?" + RESUME;
    }

    // ---- the token endpoint (OAuth 2.1, 4.1.3 and 4.3) ----

    static ObjectNode oauthError(String error, String description) {
        ObjectNode o = Statement.M.createObjectNode();
        o.put("error", error);
        if (description != null) o.put("error_description", description);
        return o;
    }

    static void oauthJson(HttpExchange x, int status, ObjectNode body) throws IOException {
        byte[] b = Statement.M.writeValueAsBytes(body);
        x.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        x.getResponseHeaders().set("Cache-Control", "no-store");
        x.getResponseHeaders().set("Pragma", "no-cache");
        x.sendResponseHeaders(status, b.length);
        try (OutputStream os = x.getResponseBody()) { os.write(b); }
    }

    /** A form-encoded body, each parameter once; null when it is not one. */
    private static Map<String, String> formBody(HttpExchange x) throws IOException {
        String type = x.getRequestHeaders().getFirst("Content-Type");
        byte[] b = x.getRequestBody().readNBytes(16 * 1024 + 1);
        x.getRequestBody().close();
        if (type == null || !type.toLowerCase(Locale.ROOT).startsWith("application/x-www-form-urlencoded") || b.length > 16 * 1024) return null;
        return params(new String(b, StandardCharsets.UTF_8));
    }

    /** Whether a verifier is the one a challenge was made from: S256, BASE64URL(SHA256(verifier)) (RFC 7636, 4.6). */
    static boolean verifies(String verifier, String challenge) {
        if (verifier == null || !VERIFIER.matcher(verifier).matches()) return false;
        try {
            byte[] d = MessageDigest.getInstance("SHA-256").digest(verifier.getBytes(StandardCharsets.US_ASCII));
            return MessageDigest.isEqual(Base64.getUrlEncoder().withoutPadding().encodeToString(d).getBytes(StandardCharsets.US_ASCII), challenge.getBytes(StandardCharsets.US_ASCII));
        } catch (NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
    }

    /** The scope a connection is said to have. */
    static String scopeOf(String level) { return level.equals(Statement.READ) ? "read" : "read write"; }

    private static void token(AccountService svc, HttpExchange x) throws IOException {
        Map<String, String> p = formBody(x);
        if (p == null) { oauthJson(x, 400, oauthError("invalid_request", "The body is form-encoded, each parameter once.")); return; }
        String grant = p.getOrDefault("grant_type", "");
        if (grant.equals("authorization_code")) code(svc, x, p);
        else if (grant.equals("refresh_token")) refresh(svc, x, p);
        else oauthJson(x, 400, oauthError(grant.isEmpty() ? "invalid_request" : "unsupported_grant_type", "grant_type is authorization_code or refresh_token."));
    }

    /** Whether an account may still open a library at a level now: active, the library in service, its keeper open, the account let in at least that far. */
    private static boolean mayNow(AccountStore store, String account, String library, String level) throws IOException {
        AccountStore.Account a = store.account(account);
        AccountStore.Library l = store.library(library);
        if (a == null || !a.active() || l == null || !l.active() || !AccountActs.keeperOpen(store, l)) return false;
        String has = store.level(l, account);
        return has != null && (level.equals(Statement.READ) || !has.equals(Statement.READ));
    }

    private static void code(AccountService svc, HttpExchange x, Map<String, String> p) throws IOException {
        long now = now();
        AccountStore store = svc.store;
        String code = p.get("code"), client = p.get("client_id");
        if (code == null || code.isBlank() || client == null || client.isBlank() || p.get("redirect_uri") == null || p.get("code_verifier") == null) { oauthJson(x, 400, oauthError("invalid_request", "code, client_id, redirect_uri and code_verifier are each given.")); return; }
        AccountStore.AppCode c = store.appCode(hash(code));
        if (c == null) { oauthJson(x, 400, oauthError("invalid_grant", "The code is not one this service gave.")); return; }
        if (c.usedAt() != 0) {   // a code turned in twice: what the first made is ended (RFC 6749, 4.1.2)
            AccountStore.AppConnection made = c.connection().isEmpty() ? null : store.appEnd(c.connection());
            if (made != null) AccountActs.audit(store, new AccountActs.By(made.account(), VIA, address(x)), "app_reuse_ended", made.account(), made.library(), AccountActs.detail().put("app", made.name()));
            oauthJson(x, 400, oauthError("invalid_grant", "The code was used already."));
            return;
        }
        JsonNode b = Statement.M.readTree(c.body());
        if (c.madeAt() + CODE_MS <= now) { oauthJson(x, 400, oauthError("invalid_grant", "The code ran out.")); return; }
        if (!b.path("client").asText().equals(client)) { oauthJson(x, 400, oauthError("invalid_grant", "The code was given to another app.")); return; }
        if (!b.path("redirect").asText().equals(p.get("redirect_uri"))) { oauthJson(x, 400, oauthError("invalid_grant", "redirect_uri is not the one the code was asked with.")); return; }
        if (!verifies(p.get("code_verifier"), b.path("challenge").asText())) { oauthJson(x, 400, oauthError("invalid_grant", "code_verifier does not match the code_challenge.")); return; }
        if (p.get("resource") != null && !b.path("resource").asText().equals(ours(p.get("resource")))) { oauthJson(x, 400, oauthError("invalid_target", "resource is not the address the code was asked for.")); return; }
        String account = b.path("account").asText(), library = b.path("library").asText(), level = b.path("level").asText();
        if (!mayNow(store, account, library, level)) { oauthJson(x, 400, oauthError("invalid_grant", "The person may no longer open that library so.")); return; }
        if (standing(store, account).size() >= MOST) { oauthJson(x, 400, oauthError("invalid_grant", "The person has " + MOST + " connected apps already.")); return; }   // approved several before turning one in (L9)
        AccountStore.AppConnection made = new AccountStore.AppConnection("C-" + AccountStore.id("").substring(0, 12), account, library, level, client, b.path("name").asText(""), b.path("site").asText(""), b.path("resource").asText(), now, now);
        String access = ACCESS + AccountStore.secret(32), refresh = REFRESH + AccountStore.secret(32);
        if (!store.appCodeRedeem(hash(code), made, hash(access), now + ACCESS_MS, hash(refresh), now)) {   // another turned it in a moment before: both end
            AccountStore.AppCode again = store.appCode(hash(code));
            AccountStore.AppConnection first = again == null || again.connection().isEmpty() ? null : store.appEnd(again.connection());
            if (first != null) AccountActs.audit(store, new AccountActs.By(first.account(), VIA, address(x)), "app_reuse_ended", first.account(), first.library(), AccountActs.detail().put("app", first.name()));
            oauthJson(x, 400, oauthError("invalid_grant", "The code was used already."));
            return;
        }
        AccountActs.audit(store, new AccountActs.By(account, VIA, address(x)), "app_connected", account, library, AccountActs.detail().put("level", level).put("app", made.name()));
        tokens(x, access, refresh, level);
    }

    private static void tokens(HttpExchange x, String access, String refresh, String level) throws IOException {
        ObjectNode o = Statement.M.createObjectNode();
        o.put("access_token", access);
        o.put("token_type", "Bearer");
        o.put("expires_in", ACCESS_MS / 1000);
        o.put("refresh_token", refresh);
        o.put("scope", scopeOf(level));
        oauthJson(x, 200, o);
    }

    private static String address(HttpExchange x) { InetAddress a = Proxy.client(x); return a == null ? "" : a.getHostAddress(); }

    private static void refresh(AccountService svc, HttpExchange x, Map<String, String> p) throws IOException {
        long now = now();
        AccountStore store = svc.store;
        String token = p.get("refresh_token"), client = p.get("client_id");
        if (token == null || token.isBlank() || client == null || client.isBlank()) { oauthJson(x, 400, oauthError("invalid_request", "refresh_token and client_id are each given.")); return; }
        AccountStore.AppToken tk = token.startsWith(REFRESH) ? store.appToken(hash(token)) : null;
        AccountStore.AppConnection c = tk == null || !tk.kind().equals("refresh") ? null : store.appConnection(tk.connection());
        if (c == null) { oauthJson(x, 400, oauthError("invalid_grant", "The refresh token is not one this service gave, or its connection ended.")); return; }
        if (!c.client().equals(client)) { oauthJson(x, 400, oauthError("invalid_grant", "The refresh token was given to another app.")); return; }
        if (tk.state().equals("used")) { endCopied(svc, x, c); return; }   // turned in before: it was copied, and the connection ends
        if (ended(svc, c, now)) { oauthJson(x, 400, oauthError("invalid_grant", "The connection ended: it was not used for " + idleDays() + " days.")); return; }
        if (!AppClients.siteStillAllowed(c.site())) {   // the operator's list no longer holds the site it sends its person back to: it ends at its next renewal (L4)
            if (store.appEnd(c.id()) != null) AccountActs.audit(store, AccountActs.By.service(), "app_site_ended", c.account(), c.library(), AccountActs.detail().put("app", c.name()));
            oauthJson(x, 400, oauthError("invalid_grant", "The connection ended: whoever runs this service no longer lets apps of its site connect."));
            return;
        }
        if (p.get("resource") != null && !c.resource().equals(ours(p.get("resource")))) { oauthJson(x, 400, oauthError("invalid_target", "resource is not the address the connection is for.")); return; }
        String scope = p.get("scope");   // a refresh asks for no more than the connection was given (RFC 6749, 6)
        if (scope != null && (levelAsked(scope) == null || c.level().equals(Statement.READ) && List.of(scope.strip().split(" +")).contains("write"))) { oauthJson(x, 400, oauthError("invalid_scope", "The scope asks for more than the connection was given.")); return; }
        // the person may not open the library now (suspended, the library closed): refused, and the connection kept, as a key is kept
        if (!mayNow(store, c.account(), c.library(), Statement.READ)) { oauthJson(x, 400, oauthError("invalid_grant", "The person may not open that library now.")); return; }
        String access = ACCESS + AccountStore.secret(32), refresh = REFRESH + AccountStore.secret(32);
        if (!store.appRotate(tk.hash(), c.id(), hash(access), now + ACCESS_MS, hash(refresh), now, keepUsedMs())) { endCopied(svc, x, c); return; }
        tokens(x, access, refresh, c.level());
    }

    /** How long a refresh token turned in is kept, to see it shown again (L2): the days a connection lasts unused, 14 when they are for ever. */
    static long keepUsedMs() { int d = idleDays(); return (d <= 0 ? IDLE_DAYS_UNSET : d) * 86_400_000L; }

    /** Every connection of an account ended, each written to the audit log with {@code act}: its password changed (L5). */
    static void endAll(AccountStore store, String account, AccountActs.By by, String act) throws IOException {
        for (AccountStore.AppConnection c : store.appConnections(account)) if (store.appEnd(c.id()) != null) AccountActs.audit(store, by, act, c.account(), c.library(), AccountActs.detail().put("app", c.name()));
    }

    /** A refresh token shown again after it was turned in: copied, so the whole connection ends, and the audit log says so. */
    private static void endCopied(AccountService svc, HttpExchange x, AccountStore.AppConnection c) throws IOException {
        if (svc.store.appEnd(c.id()) != null) AccountActs.audit(svc.store, new AccountActs.By(c.account(), VIA, address(x)), "app_reuse_ended", c.account(), c.library(), AccountActs.detail().put("app", c.name()));
        oauthJson(x, 400, oauthError("invalid_grant", "The refresh token was used already; the connection is ended."));
    }

    // ---- revocation (RFC 7009) and registration (RFC 7591) ----

    /** POST /oauth/revoke: the connection a token of the app's belongs to, ended; 200 whatever the token was (RFC 7009, 2.2). */
    private static void revoke(AccountService svc, HttpExchange x) throws IOException {
        Map<String, String> p = formBody(x);
        if (p == null || p.get("token") == null) { oauthJson(x, 400, oauthError("invalid_request", "token is given, form-encoded.")); return; }
        String token = p.get("token");
        AccountStore.AppToken tk = token.startsWith(ACCESS) || token.startsWith(REFRESH) ? svc.store.appToken(hash(token)) : null;
        AccountStore.AppConnection c = tk == null ? null : svc.store.appConnection(tk.connection());
        if (c != null && c.client().equals(p.getOrDefault("client_id", "")) && svc.store.appEnd(c.id()) != null)
            AccountActs.audit(svc.store, new AccountActs.By(c.account(), VIA, address(x)), "app_removed", c.account(), c.library(), AccountActs.detail().put("app", c.name()));
        oauthJson(x, 200, Statement.M.createObjectNode());
    }

    /** POST /oauth/register: an app that signs in with no secret registered, within the limit for its address; off when accounts_oauth_register is. */
    private static void register(AccountService svc, HttpExchange x) throws IOException {
        if (!registers()) { x.getRequestBody().close(); oauthJson(x, 404, oauthError("invalid_request", "Apps do not register by request here; this service reads an app's client metadata document.")); return; }
        String from = RateLimits.ofAddress(x);
        RateLimits.Refused over = svc.limits.full(RateLimits.Limit.REGISTER, from);
        if (over != null) { x.getRequestBody().close(); RateLimits.retryAfter(x, over); oauthJson(x, 429, oauthError("invalid_request", over.said())); return; }
        String type = x.getRequestHeaders().getFirst("Content-Type");
        byte[] b = x.getRequestBody().readNBytes(16 * 1024 + 1);
        x.getRequestBody().close();
        if (type == null || !type.toLowerCase(Locale.ROOT).startsWith("application/json") || b.length > 16 * 1024) { oauthJson(x, 400, oauthError("invalid_client_metadata", "The body is JSON, at most 16 KB.")); return; }
        JsonNode j;
        try { j = Statement.M.readTree(b); } catch (IOException e) { oauthJson(x, 400, oauthError("invalid_client_metadata", "The body is not JSON.")); return; }
        try {
            ObjectNode made = AppClients.register(svc.store, j, now(), svc.addressMark(RateLimits.address(x)));
            svc.limits.mark(RateLimits.Limit.REGISTER, from);
            oauthJson(x, 201, made);
        } catch (AppClients.Invalid e) { oauthJson(x, 400, oauthError(e.error, e.getMessage())); }
    }

    // ---- the account page, the command line ----

    /**
     * A person's connections that stand: every one but those to a library that is out of service. An app connected to a library
     * that was let go opens nothing; before 0.8.12 it was still listed on the person's account page as connected, and counted
     * against the most they may have. It is kept, and stands again if whoever runs the service brings the library back.
     */
    static List<AccountStore.AppConnection> standing(AccountStore store, String account) throws IOException {
        List<AccountStore.AppConnection> out = new ArrayList<>();
        for (AccountStore.AppConnection c : store.appConnections(account)) { AccountStore.Library l = store.library(c.library()); if (l == null || !l.gone()) out.add(c); }
        return out;
    }

    /** "Connected apps" on the account page: each connection, with Remove; shown while apps sign in here, or while the person has one. */
    static void section(StringBuilder b, AccountService svc, AccountStore.Account me) throws IOException {
        List<AccountStore.AppConnection> all = standing(svc.store, me.id());
        if (all.isEmpty() && !on()) return;
        int days = idleDays();
        b.append("<h2>").append(t("Connected apps")).append("</h2><p class=\"k\">");
        if (on()) b.append(t("An assistant's own app (Claude, ChatGPT or another) can connect to one of your libraries by itself: add {0} to it with no key, and approve it on the page it opens here.", "<code>" + esc(base() + AgentTools.PATH) + "</code>")).append(' ');
        b.append(t("Each one reads its library, or reads and writes it, as you chose; none can let anyone in or make keys.")).append(' ')
         .append(days == 0 ? t("A connection ends when you remove it.") : t("A connection ends when you remove it, or after {0} days without use.", days)).append(' ')
         .append(t("Changing your password disconnects them all.")).append("</p>");
        if (all.isEmpty()) { b.append("<p class=\"k\">").append(t("No app is connected.")).append("</p>"); return; }
        b.append("<table class=\"stack\"><thead><tr><th>").append(t("app")).append("</th><th>").append(t("site")).append("</th><th>").append(t("library")).append("</th><th>").append(t("made")).append("</th><th>").append(t("last used")).append("</th><th></th></tr></thead><tbody>\n");
        for (AccountStore.AppConnection c : all) {
            AccountStore.Library l = svc.store.library(c.library());
            b.append("<tr><td data-l=\"").append(esc(t("app"))).append("\">").append(c.name().isEmpty() ? t("an app that gave no name") : "<q>" + esc(c.name()) + "</q>").append(' ').append(c.level().equals(Statement.READ) ? t("reads") : t("reads and writes"))
             .append("</td><td data-l=\"").append(esc(t("site"))).append("\">").append(esc(siteSaid(c.site())))
             .append("</td><td data-l=\"").append(esc(t("library"))).append("\">").append(esc(l == null ? "" : l.title()))
             .append("</td><td data-l=\"").append(esc(t("made"))).append("\">").append(esc(Chrome.now().day(Instant.ofEpochMilli(c.madeAt()).atZone(ZoneId.systemDefault()).toLocalDate().toString())))
             .append("</td><td data-l=\"").append(esc(t("last used"))).append("\">").append(esc(Chrome.now().day(Instant.ofEpochMilli(c.usedAt()).atZone(ZoneId.systemDefault()).toLocalDate().toString())))
             .append("</td><td><form class=\"inline\" method=\"post\" action=\"/account\"><input type=\"hidden\" name=\"op\" value=\"app-remove\"><input type=\"hidden\" name=\"id\" value=\"").append(esc(c.id())).append("\"><button class=\"quiet\">").append(t("remove")).append("</button></form></td></tr>\n");
        }
        b.append("</tbody></table>\n");
    }

    /** The account page's Remove: the connection ended at once, if it is this person's. */
    static AccountPages.Done remove(AccountService svc, AccountService.Who who, HttpExchange x, String id) throws IOException {
        AccountStore.AppConnection c = svc.store.appConnection(id);
        if (c == null || !c.account().equals(who.account().id())) return AccountPages.Done.note(t("There is no such app of yours."));
        svc.store.appEnd(c.id());
        AccountActs.audit(svc.store, AccountActs.By.of(who, x), "app_removed", c.account(), c.library(), AccountActs.detail().put("app", c.name()));
        return AccountPages.Done.note(c.name().isEmpty() ? t("The app is disconnected; its next request is refused.") : t("{0} is disconnected; its next request is refused.", c.name()));
    }

    /** The operator's list: each connection of an account, a line each. */
    static List<String> lines(AccountStore store, String account) throws IOException {
        List<String> out = new ArrayList<>();
        for (AccountStore.AppConnection c : store.appConnections(account)) {
            AccountStore.Library l = store.library(c.library());
            out.add("app \"" + (c.name().isEmpty() ? "(no name)" : c.name()) + "\" (" + (c.site().isEmpty() ? "a program on their computer" : c.site()) + "), " + (l == null ? c.library() : l.name() + (l.gone() ? " (out of service)" : "")) + ", "
                    + (c.level().equals(Statement.READ) ? "reads" : "reads and writes") + ", connected " + Instant.ofEpochMilli(c.madeAt()).atZone(ZoneId.systemDefault()).toLocalDate() + ", last used " + Instant.ofEpochMilli(c.usedAt()).atZone(ZoneId.systemDefault()).toLocalDate());
        }
        return out;
    }
}
