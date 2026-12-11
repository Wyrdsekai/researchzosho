package org.researchzosho.client;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * A client for the account service's operator routes ({@code /v1/operator/}): a program of whoever runs a ResearchZosho for other people
 * makes an account with its library, gives it a key, suspends it, removes it and takes its library out, with an operator key
 * ({@code researchzosho accounts operator-key new}). The key it makes for an account is an ordinary one: the program keeps it and opens
 * that account's library with a {@link LibrarianClient}. Every call returns the service's JSON; every refusal is a {@link LibraryException}
 * with the stable code ({@code forbidden}, {@code not_found}, {@code invalid_args}, {@code rate_limited} with {@code retry_after}).
 *
 * <pre>
 *   var op = new OperatorClient(URI.create("https://research.example"), operatorKey);
 *   JsonNode account = op.makeAccount(null, "ann@mail.example", "user-1042").get("account");
 *   String key = op.makeKey(account.get("id").asText(), "write", "the app", null).get("secret").asText();
 *   var lib = new LibrarianClient(URI.create("https://research.example"), key);
 * </pre>
 */
public final class OperatorClient {
    private static final ObjectMapper M = new ObjectMapper();

    private final URI base;
    private final String key;
    private final HttpClient http;
    private final Duration timeout;

    public OperatorClient(URI base, String operatorKey) { this(base, operatorKey, Duration.ofSeconds(60)); }

    public OperatorClient(URI base, String operatorKey, Duration timeout) {
        String b = base.toString();
        this.base = URI.create(b.endsWith("/") ? b.substring(0, b.length() - 1) : b);
        this.key = operatorKey;
        this.timeout = timeout;
        this.http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).connectTimeout(Duration.ofSeconds(10)).build();
        String host = this.base.getHost() == null ? "" : this.base.getHost();
        boolean loopback = host.equals("localhost") || host.equals("127.0.0.1") || host.equals("::1") || host.equals("[::1]");
        if ("http".equalsIgnoreCase(this.base.getScheme()) && !loopback && WARNED.compareAndSet(false, true)) {
            System.err.println("researchzosho client: sending the operator key over plain http to " + host + " — use https: the key makes accounts and their keys");
        }
    }

    private static final AtomicBoolean WARNED = new AtomicBoolean();

    // ---- accounts ----

    /**
     * An account with a library of its own: {@code {account, existed}}. {@code name} may be null when {@code ref} is given: the ref is then its
     * name. With a ref the service has already, that account as it is ({@code existed: true}), and nothing is made or changed.
     */
    public JsonNode makeAccount(String name, String mail, String ref) {
        ObjectNode a = M.createObjectNode();
        if (name != null) a.put("name", name);
        if (mail != null) a.put("mail", mail);
        if (ref != null) a.put("ref", ref);
        return send("POST", "accounts", a);
    }

    /** One account by its id. */
    public JsonNode account(String id) { return send("GET", "accounts/" + seg(id), null).get("account"); }

    /** One account by the ref it was made with. */
    public JsonNode accountByRef(String ref) { return send("GET", "accounts?ref=" + enc(ref), null).get("account"); }

    /** A page of the accounts, in the order they were made: {@code {accounts[], next_cursor}}; {@code cursor} null for the first. */
    public JsonNode accounts(int limit, String cursor) { return send("GET", "accounts?limit=" + limit + (cursor == null ? "" : "&cursor=" + enc(cursor)), null); }

    /** Every account, page after page. */
    public List<JsonNode> allAccounts() {
        List<JsonNode> out = new ArrayList<>();
        String cursor = null;
        do {
            JsonNode page = accounts(200, cursor);
            page.get("accounts").forEach(out::add);
            cursor = page.path("next_cursor").isTextual() ? page.get("next_cursor").asText() : null;
        } while (cursor != null);
        return out;
    }

    /** Frozen: its keys refused, its work stopped and kept, nothing deleted. The account as it is now. */
    public JsonNode suspend(String account) { return send("POST", "accounts/" + seg(account) + "/suspend", null).get("account"); }

    /** Let back as it was. */
    public JsonNode unsuspend(String account) { return send("POST", "accounts/" + seg(account) + "/unsuspend", null).get("account"); }

    /** Its removal called off within its days of grace. */
    public JsonNode keep(String account) { return send("POST", "accounts/" + seg(account) + "/keep", null).get("account"); }

    /** Removed at once with its libraries, or with {@code grace}: frozen now and removed after the service's days of grace. {@code {id, removed, remove_at?, account?}}. */
    public JsonNode remove(String account, boolean grace) { return send("POST", "accounts/" + seg(account) + "/remove", M.createObjectNode().put("grace", grace)); }

    // ---- keys ----

    /**
     * An ordinary key of the account's: {@code level} read or write, {@code library} the id or name of a library the account keeps (null: the
     * first it keeps; a library it is only let into is refused). {@code {secret, key}}; the secret is shown this once.
     */
    public JsonNode makeKey(String account, String level, String label, String library) {
        ObjectNode a = M.createObjectNode();
        if (level != null) a.put("level", level);
        if (label != null) a.put("label", label);
        if (library != null) a.put("library", library);
        return send("POST", "accounts/" + seg(account) + "/keys", a);
    }

    /** The account's keys: ids, labels, levels, libraries; never a secret. */
    public JsonNode keys(String account) { return send("GET", "accounts/" + seg(account) + "/keys", null).get("keys"); }

    /** One of the account's keys revoked, by its id. */
    public void revokeKey(String account, String keyId) { send("DELETE", "accounts/" + seg(account) + "/keys/" + seg(keyId), null); }

    // ---- caps and use ----

    /** Its caps as they are written ("5.00", "200", "off") under {@code caps}, and which are its own under {@code own}. */
    public JsonNode caps(String account) { return send("GET", "accounts/" + seg(account) + "/caps", null); }

    /** Caps set, each to a value as it is written, "off", or "default" (the service's again); the caps as they are now. */
    public JsonNode setCaps(String account, Map<String, String> caps) {
        ObjectNode a = M.createObjectNode();
        caps.forEach(a::put);
        return send("POST", "accounts/" + seg(account) + "/caps", a);
    }

    /** This month's use, as the account's own usage call gives it. */
    public JsonNode usage(String account) { return send("GET", "accounts/" + seg(account) + "/usage", null); }

    /**
     * A page of the uses the account's person sees, the newest first: {@code {uses[], next_cursor}}. {@code since}: an ISO 8601 moment or a
     * day, null for all that is kept; {@code cursor} null for the first page.
     */
    public JsonNode uses(String account, String since, int limit, String cursor) {
        return send("GET", "accounts/" + seg(account) + "/uses?limit=" + limit + (since == null ? "" : "&since=" + enc(since)) + (cursor == null ? "" : "&cursor=" + enc(cursor)), null);
    }

    /** Every use the account's person sees since {@code since} (null: all that is kept), page after page, the newest first. */
    public List<JsonNode> allUses(String account, String since) {
        List<JsonNode> out = new ArrayList<>();
        String cursor = null;
        do {
            JsonNode page = uses(account, since, 200, cursor);
            page.get("uses").forEach(out::add);
            cursor = page.path("next_cursor").isTextual() ? page.get("next_cursor").asText() : null;
        } while (cursor != null);
        return out;
    }

    // ---- the library taken out ----

    /**
     * The archive of a library the account keeps ({@code library}: its id or name, null for its first), the {@code .rzlib.zip} its keeper
     * takes home, written to {@code to} as it comes; how many bytes.
     */
    public long archive(String account, String library, OutputStream to) {
        HttpRequest.Builder b = request("accounts/" + seg(account) + "/archive" + (library == null ? "" : "?library=" + enc(library))).timeout(Duration.ofHours(6)).GET();
        HttpResponse<InputStream> res;
        try { res = http.send(b.build(), HttpResponse.BodyHandlers.ofInputStream()); }
        catch (IOException e) { throw new LibraryException("unavailable", 0, "The service did not answer at " + base + ": " + e.getMessage()); }
        catch (InterruptedException e) { Thread.currentThread().interrupt(); throw new LibraryException("unavailable", 0, "Interrupted while waiting for " + base); }
        try (InputStream in = res.body()) {
            if (res.statusCode() >= 400) { refused(res.statusCode(), new String(in.readAllBytes(), StandardCharsets.UTF_8)); }
            return in.transferTo(to);
        } catch (IOException e) { throw new LibraryException("unavailable", res.statusCode(), "The archive ended short: " + e.getMessage()); }
    }

    // ---- plumbing ----

    private static String enc(String s) { return URLEncoder.encode(s, StandardCharsets.UTF_8); }
    private static String seg(String s) { return enc(s).replace("+", "%20"); }

    private HttpRequest.Builder request(String route) {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(base + "/v1/operator/" + route)).timeout(timeout);
        if (key != null && !key.isBlank()) b.header("Authorization", "Bearer " + key);
        return b;
    }

    private JsonNode send(String method, String route, ObjectNode body) {
        HttpRequest.Builder b = request(route);
        try {
            if (body != null || method.equals("POST")) b.header("Content-Type", "application/json").method(method, HttpRequest.BodyPublishers.ofString(M.writeValueAsString(body == null ? M.createObjectNode() : body)));
            else b.method(method, HttpRequest.BodyPublishers.noBody());
        } catch (IOException e) { throw new LibraryException("unavailable", 0, "The request could not be encoded: " + e.getMessage()); }
        HttpResponse<String> res;
        try { res = http.send(b.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8)); }
        catch (IOException e) { throw new LibraryException("unavailable", 0, "The service did not answer at " + base + ": " + e.getMessage()); }
        catch (InterruptedException e) { Thread.currentThread().interrupt(); throw new LibraryException("unavailable", 0, "Interrupted while waiting for " + base); }
        if (res.statusCode() >= 400) refused(res.statusCode(), res.body());
        try { return M.readTree(res.body()); }
        catch (IOException e) { throw new LibraryException("unavailable", res.statusCode(), "The service answered with something that is not JSON."); }
    }

    /** A refusal as its code, status, sentence and data ({@code retry_after} for {@code rate_limited}). */
    private static void refused(int status, String body) {
        JsonNode err;
        try { err = M.readTree(body).path("error"); } catch (IOException e) { err = M.missingNode(); }
        throw new LibraryException(err.path("code").asText("unavailable"), status, err.path("message").asText("HTTP " + status), err.isMissingNode() ? null : err);
    }
}
