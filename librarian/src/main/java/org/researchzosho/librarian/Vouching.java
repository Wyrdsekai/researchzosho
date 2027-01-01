package org.researchzosho.librarian;

import org.researchzosho.tools.Outbound;
import com.fasterxml.jackson.databind.JsonNode;
import com.sun.net.httpserver.HttpExchange;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.security.PublicKey;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * A library's side of the account service (0.8.0): the service it answers to, the service's public keys, and the reading of the
 * statement each request carries. A library started with {@code serve --vouched-by <address>} has one of these, and then a request is
 * who its statement says and nobody else: no cookie, no key of the library's own, no token, no header a proxy added, and no browser on
 * this computer is believed.
 */
public final class Vouching {
    /** The service's address, which is also the name its statements are made in. */
    final String service;
    /** Where this library reaches the service: its address, or for a library in a container the way to it that the node opened. */
    final String at;
    private final Statement.Keys keys;
    /** The statement of the request this thread is serving, for the calls the library makes back to the service in the caller's name. */
    static final ThreadLocal<String> CURRENT = new ThreadLocal<>();

    /**
     * What a caller with no account may use (0.8.7): the tools its checked statement names, and where it signs in. Set at the library's
     * door from that statement alone, for the request's own thread (never inherited by a thread the call starts), taken off where
     * {@link #CURRENT} is; never read from a request's arguments.
     */
    record Free(List<String> tools, String signIn, String address, boolean listsAll) {
        /** The same, the caller's address not said (a test's). */
        Free(List<String> tools, String signIn) { this(tools, signIn, ""); }
        /** The same, apps not signing in at the service: the list of tools is the free ones (2026-12-05). */
        Free(List<String> tools, String signIn, String address) { this(tools, signIn, address, false); }
        /** Whether the request goes on: a free tool's route, or the MCP address, whose own door holds it to these tools. */
        boolean opens(String method, String path) { return FreeCalls.opens(tools, method, path); }
    }

    /**
     * Whether the request this thread serves is one the service said may run it from the chat (0.8.12, {@link Statement.Claims#runsService}):
     * set at the door from the checked statement alone, for the request's own thread, never inherited by a thread the request starts, and
     * taken off where {@link #CURRENT} is. A research run or any other job never has it.
     */
    static final ThreadLocal<Boolean> RUNS = new ThreadLocal<>();

    /** Whether the request this thread serves may run the service from the chat, as its statement said. */
    static boolean runsService() { return Boolean.TRUE.equals(RUNS.get()); }

    /** The request this thread serves, when it is a caller with no account's; null otherwise. */
    static final ThreadLocal<Free> FREE = new ThreadLocal<>();

    /** What the caller with no account this thread serves may use; null when the request is not such a caller's. */
    static Free free() { return FREE.get(); }

    /** Whether the request this thread serves is a caller with no account's, and may use this tool. */
    static boolean freeFor(String tool) { Free f = FREE.get(); return f != null && f.tools().contains(tool); }

    /** A library under the service at this address; its keys are read from the service's own key file. */
    public Vouching(String service) { this(service, service); }

    /** The same, the service reached at {@code at} (0.8.0: a library in a container reaches it through the node), its statements still made in its own name; null: at its own address. */
    public Vouching(String service, String at) { this(service, at == null || at.isBlank() ? service : at, new Published(at == null || at.isBlank() ? service : at)); }

    /** The same with the keys given (a test's). */
    public Vouching(String service, Statement.Keys keys) { this(service, service, keys); }

    /** The service reached at {@code at}, with the keys given (a test's). */
    Vouching(String service, String at, Statement.Keys keys) {
        this.service = service.strip().replaceAll("/+$", ""); this.at = (at == null || at.isBlank() ? service : at).strip().replaceAll("/+$", ""); this.keys = keys;
    }

    /**
     * Who a request is, from its statement alone; an exception says in a sentence why the request is refused. What the statement said
     * of the account is noted for the library ({@link Hosted#note}).
     */
    Patrons.Patron patron(HttpExchange x, LibraryStore store) throws IOException { return patron(store, claims(x, store)); }

    /** What the request's statement says, checked: signed by the service, made for this library, in its minute. */
    Statement.Claims claims(HttpExchange x, LibraryStore store) throws IOException {
        return Statement.verify(x.getRequestHeaders().getFirst(Statement.HEADER), keys, service, store.identity().id());
    }

    /** The person a checked statement vouches for. The service's own statement vouches for no person. */
    Patrons.Patron patron(LibraryStore store, Statement.Claims c) throws IOException {
        if (c.via().equals(Statement.SERVICE)) throw new IOException("The account service's own statement opens only its own calls.");
        if (c.free()) {   // a caller with no account: noted nowhere, so no level of this library is its; the tools that keep nothing, and those alone
            for (String t : c.tools()) if (!FreeCalls.KEEP_NOTHING.contains(t)) throw new IOException("The statement of a caller with no account names a tool that keeps something.");
            return new Patrons.Patron(FreeCalls.DID, FreeCalls.NAME, FreeCalls.RUNTIME);
        }
        String did = Hosted.DID + c.sub();
        boolean keeper = c.lvl().equals(Statement.KEEPER);
        Patrons.Level level = c.lvl().equals(Statement.READ) ? Patrons.Level.read : Patrons.Level.write;
        Hosted.note(store, did, new Hosted.Vouch(level, keeper, c.sub(), c.name()));
        // an assistant's app (2026-12-05) is a key here: its read-only connection reads only, as a read key does
        String runtime = c.via().equals(Statement.KEY_READ) || c.via().equals(Statement.APP_READ) ? Patrons.KEY_READ : c.via().equals(Statement.KEY) || c.via().equals(Statement.APP) ? Patrons.KEY : "proxy";
        return new Patrons.Patron(did, c.name(), runtime);
    }

    /** The service's published keys, read once and again when a statement names a key not yet seen (at most every five seconds). */
    static final class Published implements Statement.Keys {
        private final String service;
        private final Map<String, PublicKey> known = new ConcurrentHashMap<>();
        private volatile long read;
        private static final HttpClient HTTP = Outbound.client(HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).connectTimeout(Duration.ofSeconds(5)).build());

        Published(String service) { this.service = service.strip().replaceAll("/+$", ""); }

        @Override public PublicKey key(String kid) throws IOException {
            PublicKey k = known.get(kid);
            if (k != null) return k;
            synchronized (this) {
                k = known.get(kid);
                if (k != null || System.currentTimeMillis() - read < 5_000) return k;
                read = System.currentTimeMillis();
                try {
                    HttpResponse<String> r = HTTP.send(HttpRequest.newBuilder(URI.create(service + AccountService.KEYS_PATH)).timeout(Duration.ofSeconds(10)).GET().build(), HttpResponse.BodyHandlers.ofString());
                    if (r.statusCode() != 200) throw new IOException("The account service at " + service + " did not give its keys (" + r.statusCode() + ").");
                    for (JsonNode j : Statement.M.readTree(r.body()).path("keys")) known.put(j.path("kid").asText(""), Statement.fromJwk(j));
                } catch (InterruptedException e) { Thread.currentThread().interrupt(); throw new IOException("interrupted"); }
                return known.get(kid);
            }
        }
    }
}
