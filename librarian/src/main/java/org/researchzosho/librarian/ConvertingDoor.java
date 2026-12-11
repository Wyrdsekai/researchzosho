package org.researchzosho.librarian;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.researchzosho.files.Conversion;
import org.researchzosho.files.Layer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicReference;

/**
 * A single person's service converting their library at its start (stage 4b): before the library is opened, the conversion that the second
 * step (or turning it off) left owed, or one a stop left half done, is carried out, and meanwhile the service's port answers every
 * request (a page, the API, MCP) with how far it has come, so every surface shows it. Then the service starts as ever.
 */
final class ConvertingDoor implements AutoCloseable {
    private static final Logger LOG = LoggerFactory.getLogger(ConvertingDoor.class);
    private static final ObjectMapper M = new ObjectMapper();

    private final HttpServer server;
    private final AtomicReference<String> said = new AtomicReference<>("");

    private ConvertingDoor(HttpServer server) { this.server = server; }

    /** The conversion owed by the library of {@code store} (its marks, or what the settings folder owes): which way, or null for none. */
    static Conversion.Way owed(Path library) {
        try {
            Conversion.Way w = Conversion.marked(library);
            if (w != null) return w;
            for (PersonEncryption.Part p : PersonEncryption.parts()) { w = Conversion.marked(p.at()); if (w != null) return w; }
        } catch (IOException notOurs) { return null; }   // a file of the mark's name that is no mark: the library says so when it is opened
        PersonEncryption.Owed o = PersonEncryption.owed();
        return o != null && o.library().equals(library) ? o.way() : null;
    }

    /**
     * At the start of a single person's service: the conversion owed, carried out behind the door on {@code host}:{@code port}; the library
     * opened afresh after it (its form has changed). When nothing is owed, {@code store} as it is. A conversion that cannot be done now (the
     * library still in use, a key not here, a marked root it cannot read) is said in the log and in what every surface shows
     * (PersonEncryption.Progress), and the service starts with the library as it stands: a refusal never stops the service's start.
     */
    static LibraryStore atServeStart(LibraryStore store, String host, int port) {
        Path library = PersonEncryption.folder(store);
        Conversion.Way way = owed(library);
        if (way == null) return store;
        try (ConvertingDoor door = open(host, port)) {
            door.say(EncryptionWords.door(way, 0, 0));
            PersonEncryption.Done d = PersonEncryption.convert(library, way, s -> {
                door.say(s);
                LOG.info("{}", s);
            });
            for (String s : d.said()) LOG.info("{}", s);
        } catch (PersonEncryption.Refused r) { LOG.warn("{}", r.outside()); }
        catch (IOException | RuntimeException e) { LOG.warn("{}", EncryptionWords.errorOutside(e instanceof IOException io ? io : new IOException(e.getClass().getSimpleName()))); }
        return new LibraryStore(Layer.asItLies(library));
    }

    /** The door, on the service's own address; null-safe when the port cannot be had (the conversion goes on all the same). */
    static ConvertingDoor open(String host, int port) {
        try {
            HttpServer s = HttpServer.create(new InetSocketAddress(host, port), 16);
            ConvertingDoor d = new ConvertingDoor(s);
            s.createContext("/", d::answer);
            s.start();
            return d;
        } catch (IOException taken) { LOG.warn("the service's port {} cannot be had while the library is converted: {}", port, taken.getMessage()); return new ConvertingDoor(null); }
    }

    void say(String sentence) { said.set(sentence); }

    /**
     * Whether a request comes from the person's own computer as the pages let them in without a sign-in: from this machine, by its own name,
     * through no relay or proxy. While the library is converted its readers list and its sessions cannot be read, so nobody else is known:
     * everyone else is told only that it is being converted, without its counts.
     */
    static boolean own(HttpExchange x) {
        var h = x.getRequestHeaders();
        for (String k : h.keySet()) { String l = k.toLowerCase(Locale.ROOT); if (l.startsWith("x-forwarded") || l.startsWith("tailscale-") || l.startsWith("cf-") || l.equals("forwarded")) return false; }
        return x.getRemoteAddress() != null && x.getRemoteAddress().getAddress() != null && x.getRemoteAddress().getAddress().isLoopbackAddress() && LocalName.thisComputer(h.getFirst("Host"));
    }

    private void answer(HttpExchange x) throws IOException {
        String path = x.getRequestURI().getPath(), now = own(x) ? said.get() : Pages.t(EncryptionWords.DOOR_BARE);
        byte[] body;
        String type;
        if (path.startsWith("/v1") || path.startsWith("/mcp") || path.startsWith("/healthz")) {
            ObjectNode e = M.createObjectNode();
            if (path.startsWith("/mcp")) { e.put("jsonrpc", "2.0").putNull("id"); e.putObject("error").put("code", -32603).put("message", now); }
            else e.putObject("error").put("code", "converting").put("message", now);
            body = M.writeValueAsBytes(e);
            type = "application/json";
        } else {
            body = ("<!doctype html><meta charset=\"utf-8\"><meta http-equiv=\"refresh\" content=\"5\"><title>" + Pages.esc(Pages.t("Settings")) + "</title><p>" + Pages.esc(now) + "</p>").getBytes(StandardCharsets.UTF_8);
            type = "text/html; charset=utf-8";
        }
        x.getResponseHeaders().set("Content-Type", type);
        x.getResponseHeaders().set("Retry-After", "30");
        x.getResponseHeaders().set("Cache-Control", "no-store");
        x.sendResponseHeaders(503, body.length);
        try (OutputStream o = x.getResponseBody()) { o.write(body); }
    }

    @Override public void close() { if (server != null) server.stop(0); }

    /** The words a door shows now (a test's look). */
    String shown() { return said.get(); }
}
