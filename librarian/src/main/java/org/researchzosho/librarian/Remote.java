package org.researchzosho.librarian;

import org.researchzosho.tools.Outbound;
import org.researchzosho.Config;
import org.researchzosho.Stopping;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.PrintStream;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/**
 * The command line from elsewhere (0.6.1, docs/AFTER_0_6.md §5 item 4). {@code researchzosho connect <address> <token>} points this
 * machine's command at a library on another: the address and the token go in the config ({@code RESEARCHZOSHO_LIBRARY} takes an address
 * as well as a folder; {@code RESEARCHZOSHO_TOKEN}), and from then on the verbs that have a protocol call go over HTTP — ask, search, get,
 * read, established, research, jobs, status, changes, subjects, questions, map, perspectives, inbox — rendered in plain lines. The verbs
 * that touch the folder or the machine (setup, service, model, collection, vault, reader, share, settings, add…) refuse in a sentence that
 * names what to run on the library's computer. {@code researchzosho mcp} while connected relays stdio to the library's {@code /rpc} with
 * the token, so Claude Code or Codex on this machine get the library's tools without a service of their own. {@code connect off} returns
 * to the folder. The protocol contract is unchanged: this is a client of it.
 */
public final class Remote {
    private Remote() { }

    static final ObjectMapper M = new ObjectMapper();
    public static final String TOKEN = "RESEARCHZOSHO_TOKEN";
    static final HttpClient HTTP = Outbound.client(HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(20)).followRedirects(HttpClient.Redirect.NORMAL).build());
    public static final String VERBS = "ask, search, reports, get, read, established, submit, help, research, quick, verify, jobs, status, changes, subjects, questions, map, perspectives, inbox and mcp";

    public static boolean connected() { String l = Config.get("RESEARCHZOSHO_LIBRARY"); return l != null && (l.strip().startsWith("http://") || l.strip().startsWith("https://")); }
    public static String address() { String l = Config.get("RESEARCHZOSHO_LIBRARY"); return l == null ? "" : l.strip().replaceAll("/+$", ""); }

    /** What a library answered with when it would not: its code and its sentence. */
    public static final class Refused extends IOException { public final String code; Refused(String code, String message) { super(message); this.code = code; } }

    /** Where a verb's protocol call goes: over the wire to the library connected to, or into the library on this computer. */
    interface Caller {
        JsonNode post(String route, ObjectNode body) throws IOException;
        JsonNode get(String routeAndQuery) throws IOException;
    }

    /** The wire: the library connected to, as the token's reader. */
    static final Caller WIRE = new Caller() {
        @Override public JsonNode post(String route, ObjectNode body) throws IOException {
            // a quick answer or a draft check: Ctrl-C ends this process, and the connection it closes stops the call there (2026-12-05)
            return route.equals("quick") || route.equals("verify") ? Interruptible.far(() -> Remote.post(route, body)) : Remote.post(route, body);
        }
        @Override public JsonNode get(String routeAndQuery) throws IOException { return Remote.get(routeAndQuery); }
    };

    /**
     * The library on this computer, through the same protocol the wire speaks, as the person at the keyboard: the verbs search, get, read,
     * established, changes, submit and help answer in the same lines whether the library is here or elsewhere (until 2026-11-07 they
     * answered only when connected to a library elsewhere).
     */
    static Caller local(LibraryStore store) {
        LibraryProtocol p = new LibraryProtocol(store);
        return new Caller() {
            ObjectNode as(ObjectNode body) { ObjectNode b = body.deepCopy(); b.putObject("patron").put("did", "person").put("name", System.getProperty("user.name", "person")).put("runtime", "cli"); return b; }
            @Override public JsonNode post(String route, ObjectNode body) throws IOException {
                try {
                    return switch (route) {
                        case "ask" -> p.ask(as(body)); case "search" -> p.search(as(body)); case "reports" -> p.reports(as(body)); case "get" -> p.get(as(body), HeldBack.person(store)); case "read" -> p.read(as(body), HeldBack.person(store));   // the person at this computer opens an entry by its id (HeldBack)
                        case "established" -> p.established(as(body)); case "changes" -> p.changes(as(body)); case "submit" -> p.submit(as(body)); case "help" -> p.help(as(body));
                        case "research" -> p.research(as(body)); case "quick" -> Interruptible.run(() -> p.quick(as(body))); case "verify" -> Interruptible.run(() -> p.verify(as(body)));
                        case "subjects" -> p.subjects(as(body)); case "frontier" -> p.frontier(as(body)); case "map" -> p.map(as(body));
                        case "perspectives" -> p.perspectives(as(body)); case "inbox" -> p.inbox(as(body)); case "mcp" -> p.mcp(as(body));
                        default -> throw new Refused("not_found", "This command has no call named " + route + ".");
                    };
                } catch (ProtocolError e) { throw new Refused(e.code, e.getMessage()); }
            }
            @Override public JsonNode get(String routeAndQuery) throws IOException {
                try {
                    if (routeAndQuery.equals("status")) return p.status(as(M.createObjectNode()));
                    if (routeAndQuery.startsWith("jobs/")) return p.job(as(M.createObjectNode().put("job_id", URLDecoder.decode(routeAndQuery.substring(5), StandardCharsets.UTF_8)))).path("job");
                    throw new Refused("not_found", "This command has no call named " + routeAndQuery + ".");
                } catch (ProtocolError e) { throw new Refused(e.code, e.getMessage()); }
            }
        };
    }

    /**
     * A quick answer or a draft check this process asks of the library on this computer, which a person stops with Ctrl-C (2026-12-04): it
     * runs under a stop that the process's end sets, and the end waits for it, {@link #WAIT_MS} at most, so that what it spent is written
     * and its use ended, then says in a sentence that it was stopped. The command says nothing more.
     */
    static final class Interruptible {
        private Interruptible() { }

        /** How long the process's end waits for the call to end. */
        static final long WAIT_MS = 15_000;
        /** What the person reads when the call was stopped. */
        static final String STOPPED = "Stopped. Nothing more was searched, read or asked of the model.";
        /** The code of the refusal the command is given for a stopped call: it says nothing of it, the process's end has. */
        static final String CODE = "stopped";

        /** Where the hook is put and taken away, and where it says its sentence; a test stands in for each. */
        static volatile Consumer<Thread> ADD = Interruptible::addHook, REMOVE = Interruptible::removeHook;
        static volatile PrintStream ERR = System.err;
        /**
         * The model client's notes turned down to warnings as the stop begins: its note that a request was given up because the run was
         * stopped is for a service's log, and at a terminal it came out between the working line and the sentence. A test stands in for it.
         */
        static volatile Runnable QUIET = () -> Logs.warnOnly("org.researchzosho.drive.DriveClient");

        static void addHook(Thread t) { Runtime.getRuntime().addShutdownHook(t); }
        static void removeHook(Thread t) { try { Runtime.getRuntime().removeShutdownHook(t); } catch (IllegalStateException ending) { /* the process is ending: the hook runs */ } }

        interface Work { JsonNode call() throws IOException; }

        static JsonNode run(Work work) throws IOException {
            AtomicBoolean stop = new AtomicBoolean();
            CountDownLatch ended = new CountDownLatch(1);
            Thread hook = new Thread(() -> {
                if (ended.getCount() == 0) return;   // it had ended as the process ended: nothing to stop
                QUIET.run();
                stop.set(true);
                try { ended.await(WAIT_MS, TimeUnit.MILLISECONDS); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
                ERR.print("\r" + " ".repeat(80) + "\r");   // over the line that said it was working
                ERR.println(STOPPED);
                ERR.flush();
            }, "quick-stop");
            ADD.accept(hook);
            try {
                return Stopping.within(stop::get, () -> { try { return work.call(); } catch (IOException e) { throw new UncheckedIOException(e); } });
            } catch (UncheckedIOException e) { throw e.getCause(); }
            catch (Stopping.Requested e) { throw new Refused(CODE, STOPPED); }
            finally { ended.countDown(); REMOVE.accept(hook); }
        }

        /**
         * What the person reads when they stop a call to the library connected to: this process ends and its connection closes, and that
         * library stops the call when its next blank cannot be written (2026-12-05), which is a few seconds at most, a little longer through
         * an account service. Nothing on this computer can say what was spent there by then.
         */
        static final String STOPPED_FAR = "Stopped. The library you are connected to stops working on it within seconds.";

        /**
         * A quick answer or a draft check asked of the library connected to, which a person stops with Ctrl-C (2026-12-05): the process's end
         * says so in a sentence at once, as there is nothing on this computer to wait for, and the connection it closes stops the call
         * there. The command says nothing more.
         */
        static JsonNode far(Work work) throws IOException {
            CountDownLatch ended = new CountDownLatch(1);
            Thread hook = new Thread(() -> {
                if (ended.getCount() == 0) return;   // it had ended as the process ended: nothing was stopped
                ERR.print("\r" + " ".repeat(80) + "\r");   // over the line that said it was working
                ERR.println(STOPPED_FAR);
                ERR.flush();
            }, "quick-stop");
            ADD.accept(hook);
            try { return work.call(); }
            finally { ended.countDown(); REMOVE.accept(hook); }
        }
    }

    /**
     * How long a call to the library connected to is waited for: five minutes, and for a quick answer or a draft check five minutes more
     * than the most seconds one may ask for, so that one given all of them is not cut off as it answers.
     */
    static Duration waitFor(String route) {
        return route.equals("quick") || route.equals("verify") ? Duration.ofSeconds(QuickAnswer.MOST_SECONDS).plusMinutes(5) : Duration.ofMinutes(5);
    }

    static JsonNode post(String route, ObjectNode body) throws IOException {
        body.putObject("patron").put("runtime", "cli");   // the did comes from the token, never asserted here
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(address() + "/v1/" + route)).timeout(waitFor(route))
                .header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(M.writeValueAsString(body)));
        return send(b);
    }

    static JsonNode get(String routeAndQuery) throws IOException { return send(HttpRequest.newBuilder(URI.create(address() + "/v1/" + routeAndQuery)).timeout(Duration.ofMinutes(5)).GET()); }

    static JsonNode send(HttpRequest.Builder b) throws IOException {
        String token = Config.get(TOKEN, "");
        if (!token.isBlank()) b.header("Authorization", "Bearer " + token);
        HttpResponse<String> r;
        try { r = HTTP.send(b.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8)); }
        catch (InterruptedException e) { Thread.currentThread().interrupt(); throw new IOException("interrupted while waiting for " + address()); }
        catch (IOException e) { throw new IOException("The library at " + address() + " did not answer (" + e.getMessage() + "). Is it shared, on its computer (researchzosho share status there), and is this the address it printed?"); }
        JsonNode j;
        try { j = M.readTree(r.body()); } catch (IOException e) { throw new IOException("The library at " + address() + " answered with something that is not JSON (HTTP " + r.statusCode() + ")."); }
        if (r.statusCode() >= 400 || j.has("error")) throw new Refused(j.path("error").path("code").asText("unavailable"), j.path("error").path("message").asText("HTTP " + r.statusCode()));
        return j;
    }

    /** {@code connect <address> <token | --file path>} · {@code connect off} · {@code connect} (where the commands go now). */
    public static int connect(String[] args, PrintStream out, PrintStream err) throws IOException {
        if (args.length >= 3 && args[2].equals("off")) { Config.set("RESEARCHZOSHO_LIBRARY", ""); Config.set(TOKEN, ""); out.println("Back to the library on this computer."); return 0; }
        if (args.length < 3) {
            if (!connected()) { out.println("The commands use the library on this computer. researchzosho connect <address> <token> points them at a library elsewhere, as `researchzosho share` on its computer printed the address and `reader invite` or `reader token` made the token."); return 0; }
            try { JsonNode s = get("status"); out.println("Connected to " + s.path("library_name").asText("the library") + " at " + address() + " (" + counts(s) + "). researchzosho connect off returns to this computer's own."); return 0; }
            catch (IOException e) { out.println("Connected to " + address() + ", which did not answer: " + e.getMessage()); return 1; }
        }
        String addr = args[2].strip().replaceAll("/+$", ""), token = "";
        if (!addr.startsWith("http://") && !addr.startsWith("https://")) { err.println("The address starts with https:// (or http:// on your own network), as `researchzosho share` printed it on the library's computer."); return 2; }
        if (args.length > 3) {   // the token typed, or read from a file with --file <path> (0.8.4: before, the word --file was kept as the token)
            CommandValue.Given given = CommandValue.one(args, 3, "researchzosho connect");
            if (!given.ok()) { err.println(given.refused() + (given.usage() ? "\nusage: researchzosho connect <address> <token | --file path>\nNothing was changed." : "")); return given.usage() ? 2 : 1; }
            token = given.value().strip();
        }
        String was = Config.get("RESEARCHZOSHO_LIBRARY"), wasToken = Config.get(TOKEN);
        Config.set("RESEARCHZOSHO_LIBRARY", addr); Config.set(TOKEN, token);
        try {
            JsonNode s = get("status");
            out.println("Connected to " + s.path("library_name").asText("the library") + " at " + addr + ": " + counts(s) + ".");
            out.println("From now on " + VERBS + " go there" + (token.isEmpty() ? ", as a visitor (no token: what the library lets anyone do)" : ", as the token's reader") + ". The verbs that touch a library's folder or its computer run only there. researchzosho connect off returns to this computer's own library.");
            return 0;
        } catch (IOException e) {
            Config.set("RESEARCHZOSHO_LIBRARY", was == null ? "" : was); Config.set(TOKEN, wasToken == null ? "" : wasToken);
            err.println("Not connected: " + e.getMessage()); return 1;
        }
    }

    static String counts(JsonNode s) { JsonNode c = s.path("counts"); return c.path("finding").path("total").asInt() + " claims, " + c.path("investigation").asInt() + " reports, " + c.path("raw").asInt() + " saved pages"; }

    static String rest(String[] args, int from) { return args.length > from ? String.join(" ", Arrays.asList(args).subList(from, args.length)).strip() : ""; }

    /** The connected verbs; everything else is refused with what to run on the library's computer. */
    public static int run(String[] args, PrintStream out, PrintStream err) { return run(args, out, err, WIRE); }

    /** The verbs, each a protocol call through {@code c} and its answer in plain lines. */
    public static int run(String[] args, PrintStream out, PrintStream err, Caller c) {
        String verb = args.length > 1 ? args[1] : "";
        try {
            switch (verb) {
                case "status" -> {
                    JsonNode s = c.get("status");
                    out.println("library " + s.path("library_name").asText("") + " at " + address() + (s.path("version").asText("").isEmpty() ? "" : "  (ResearchZosho " + s.path("version").asText() + ")"));
                    out.println("  " + counts(s) + ", " + s.path("counts").path("subject").asInt() + " subjects" + (s.path("last_updated").asText("").isEmpty() ? "" : "; last updated " + s.path("last_updated").asText()));
                    return 0;
                }
                case "ask" -> {
                    String q = rest(args, 2);
                    if (q.isEmpty()) { err.println("usage: researchzosho ask <question…>"); return 2; }
                    JsonNode r = c.post("ask", M.createObjectNode().put("question", q).put("k", 6));
                    if (!r.path("note").asText("").isEmpty()) out.println(r.path("note").asText());   // went by words this time: search by meaning is starting
                    if (r.path("holds_nothing").asBoolean(false) || r.path("entries").isEmpty()) {
                        out.println("The library holds nothing on this yet." + (r.path("filed_as_demand").asBoolean(false) ? " The question is filed as an open question; researchzosho research ask \"" + q + "\" sends a run after it." : ""));
                        return 0;
                    }
                    for (JsonNode e : r.path("entries")) out.println(entryLine(e));
                    return 0;
                }
                case "search" -> { return search(args, out, err, c); }
                case "reports" -> { return reports(args, out, err, c); }
                case "get" -> {
                    List<String> idWords = new ArrayList<>(), findWords = new ArrayList<>();
                    boolean finding = false; String allow = "";
                    for (int i = 2; i < args.length; i++) { if (args[i].equals("--allow") && i + 1 < args.length) allow = args[++i]; else if (args[i].equals("--find")) finding = true; else (finding ? findWords : idWords).add(args[i]); }
                    String id = String.join(" ", idWords).strip(), find = String.join(" ", findWords).strip();
                    if (id.isEmpty() || finding && find.isEmpty()) { err.println(GET_USAGE); return 2; }
                    ObjectNode ask = M.createObjectNode().put("id", id);
                    if (!find.isEmpty()) ask.put("find", find);
                    allow(ask, allow);
                    JsonNode r = c.post("get", ask);
                    JsonNode e = r.path("entry").isObject() ? r.path("entry") : r;
                    out.println(e.path("title").asText("") + "  [" + e.path("id").asText(id) + "]" + (e.path("state").asText("").isEmpty() ? "" : "  " + e.path("state").asText() + (e.path("confidence").asText("").isEmpty() ? "" : ", " + e.path("confidence").asText())));
                    if (!find.isEmpty()) {   // words found inside it: each passage under its section, or a sentence that none holds them
                        if (e.path("passages").isEmpty()) { out.println("Nothing in it holds \"" + find + "\"."); return 0; }
                        out.println(e.path("found").asInt() + (e.path("found").asInt() == 1 ? " passage holds" : " passages hold") + " \"" + find + "\", in the order of the text:");
                        String last = null;
                        for (JsonNode pa : e.path("passages")) {
                            String sec = pa.path("section").asText("");
                            if (!sec.equals(last)) out.println("\n## " + (sec.isEmpty() ? "(before the first heading)" : sec));
                            out.println(pa.path("text").asText());
                            last = sec;
                        }
                        out.println("\nresearchzosho get " + shortId(e.path("id").asText(id)) + " opens it whole; the web app's page of it has the same find.");
                        return 0;
                    }
                    String text = e.path("text").asText(e.path("body").asText(""));
                    if (!text.isEmpty()) out.println(text);
                    for (JsonNode s : e.path("sources")) out.println("  source: " + (s.isTextual() ? s.asText() : s.path("locator").asText(s.path("url").asText(""))));
                    return 0;
                }
                case "read" -> {
                    List<String> words = new ArrayList<>(); String in = "", allow = "";
                    for (int i = 2; i < args.length; i++) { if (args[i].equals("--in") && i + 1 < args.length) in = args[++i]; else if (args[i].equals("--allow") && i + 1 < args.length) allow = args[++i]; else words.add(args[i]); }
                    String locator = String.join(" ", words).strip();
                    if (locator.isEmpty()) { err.println(READ_USAGE); return 2; }
                    if (!in.isEmpty()) {   // a report in another language: the translation the library keeps when current, else made now by its model
                        ObjectNode ask = M.createObjectNode().put("id", locator).put("in", in);
                        allow(ask, allow);
                        JsonNode r = c.post("get", ask);
                        JsonNode e = r.path("entry").isObject() ? r.path("entry") : r;
                        out.println(e.path("title").asText("") + "  [" + e.path("id").asText(locator) + "]" + (e.path("read_in").asText("").isEmpty() ? "" : "  read in " + ReadIn.name(e.path("read_in").asText()) + (e.path("written_in").asText("").isEmpty() || e.path("written_in").asText().equals(e.path("read_in").asText()) ? "" : ", written in " + ReadIn.name(e.path("written_in").asText()))));
                        out.println(e.path("body").asText(e.path("text").asText("")));
                        return 0;
                    }
                    ObjectNode ask = M.createObjectNode().put("locator", locator).put("max_chars", 20_000);
                    allow(ask, allow);
                    JsonNode r = c.post("read", ask);
                    out.println(r.path("title").asText("") + "  (" + r.path("locator").asText(locator) + (r.path("truncated").asBoolean(false) ? ", the first " + r.path("chars").asInt() + " characters" : "") + ")");
                    out.println(r.path("text").asText(""));
                    return 0;
                }
                case "submit" -> {
                    // a claim of the person's own, filed as a draft with its sources: it waits in the inbox like a run's claims
                    List<String> words = new ArrayList<>(), sources = new ArrayList<>(); String why = "";
                    for (int i = 2; i < args.length; i++) { if (args[i].equals("--source") && i + 1 < args.length) sources.add(args[++i]); else if (args[i].equals("--why") && i + 1 < args.length) why = args[++i]; else words.add(args[i]); }
                    String claim = String.join(" ", words).strip();
                    if (claim.isEmpty() || sources.isEmpty()) { err.println("usage: researchzosho submit \"<the claim, one to three sentences>\" --source <url or locator> [--source …] [--why <why the sources back it>]"); return 2; }
                    ObjectNode a = M.createObjectNode().put("claim", claim); ArrayNode ss = a.putArray("sources");
                    for (String src : sources) { if (why.isEmpty()) ss.add(src); else ss.addObject().put("locator", src).put("why", why); }
                    JsonNode r = c.post("submit", a);
                    out.println("Filed as a draft: [" + r.path("id").asText() + "]. It waits in the inbox for a decision; researchzosho inbox lists it.");
                    return 0;
                }
                case "help" -> {
                    // the program's own documentation and its live state, as the chat's library_help answers them
                    String q = rest(args, 2);
                    if (q.isEmpty()) { err.println("usage: researchzosho help <words…>   (looks them up in the program's own documentation)"); return 2; }
                    JsonNode r = c.post("help", M.createObjectNode().put("question", q));
                    out.println(r.path("summary").asText(""));
                    for (JsonNode s : r.path("sections")) { out.println(); out.println("From " + s.path("doc").asText() + ", " + s.path("heading").asText() + ":"); out.println(s.path("text").asText("")); }
                    return 0;
                }
                case "established" -> {
                    String claim = rest(args, 2);
                    if (claim.isEmpty()) { err.println("usage: researchzosho established <claim…>"); return 2; }
                    JsonNode r = c.post("established", M.createObjectNode().put("claim", claim).put("k", 6));
                    out.println("verdict: " + r.path("verdict").asText("") + "  (accepted " + r.path("accepted").size() + ", disputed " + r.path("disputes").size() + ", unreviewed " + r.path("unreviewed").size() + ")");
                    for (JsonNode e : r.path("accepted")) out.println("  " + entryLine(e));
                    return 0;
                }
                case "research" -> {
                    if (args.length < 4 || !args[2].equals("ask")) { err.println("usage: researchzosho research ask \"<question…>\" [--depth] [--quick|--priority] [--shelves|--web] [--max-turns N] [--max-minutes N]   (from elsewhere, the sending only; the run's settings are the library's own)"); return 2; }
                    ObjectNode a = M.createObjectNode(); List<String> words = new ArrayList<>(); String mode = "broad";
                    for (int i = 3; i < args.length; i++) {
                        switch (args[i]) {
                            case "--depth" -> mode = "depth";
                            case "--quick", "--now" -> a.put("quick", true);
                            case "--priority", "--first" -> a.put("priority", true);
                            case "--shelves" -> a.put("sources", "shelves");
                            case "--web" -> a.put("sources", "web");
                            case "--max-turns" -> { if (++i < args.length) a.put("max_turns", Integer.parseInt(args[i])); }
                            case "--max-minutes" -> { if (++i < args.length) a.put("max_minutes", Integer.parseInt(args[i])); }
                            default -> words.add(args[i]);
                        }
                    }
                    String q = String.join(" ", words).strip();
                    if (q.isEmpty()) { err.println("usage: researchzosho research ask \"<question…>\""); return 2; }
                    a.put("question", q); a.put("mode", mode);
                    JsonNode r = c.post("research", a);
                    out.println("Research run " + r.path("job_id").asText() + " is " + r.path("state").asText("queued") + (r.path("queued_ahead").asInt(0) > 0 ? ", behind " + r.path("queued_ahead").asInt() : "") + " at " + address() + ". researchzosho jobs " + r.path("job_id").asText() + " follows it; the report lands there.");
                    return 0;
                }
                case "quick" -> { return quick(args, out, err, c); }
                case "verify" -> { return verify(args, out, err, c, System.in); }
                case "jobs" -> {
                    JobsAsked asked = JobsAsked.of(args);
                    if (asked.usage() != null) { err.println(asked.usage()); return 2; }
                    String id = asked.id();
                    if (!id.isEmpty()) {
                        JsonNode j = c.get("jobs/" + URLEncoder.encode(id, StandardCharsets.UTF_8));
                        out.println(j.path("job_id").asText(id) + "  " + j.path("state").asText() + "  " + j.path("kind").asText());
                        if (j.hasNonNull("question")) out.println("  question: " + j.path("question").asText());
                        if (j.hasNonNull("investigation")) out.println("  report: " + j.path("investigation").asText());
                        if (j.hasNonNull("result") && !j.path("result").asText().isBlank()) out.println("  " + (j.path("is_error").asBoolean(false) ? "error: " : "result: ") + j.path("result").asText());
                        return 0;
                    }
                    JsonNode r = c.get("jobs?limit=" + asked.limit() + (asked.after().isEmpty() ? "" : "&cursor=" + URLEncoder.encode(asked.after(), StandardCharsets.UTF_8)) + (asked.kind().isEmpty() ? "" : "&kind=" + URLEncoder.encode(asked.kind(), StandardCharsets.UTF_8)));
                    out.println("research runs at " + address() + ": " + r.path("running_ids").size() + " running, " + r.path("queued").asInt(0) + " queued");
                    for (JsonNode j : r.path("active")) out.println("  " + jobRow(j));
                    if (r.path("finished").size() > 0) { out.println(asked.after().isEmpty() ? "finished (newest first):" : "finished, older than " + asked.after() + ":"); for (JsonNode j : r.path("finished")) out.println("  " + jobRow(j)); }
                    if (r.hasNonNull("next_cursor")) out.println(asked.olderSaid(r.path("next_cursor").asText()));
                    return 0;
                }
                case "changes" -> {
                    String since = "0"; int limit = 30;
                    for (int i = 2; i + 1 < args.length; i++) { if (args[i].equals("--since")) since = args[++i]; else if (args[i].equals("--limit")) limit = Integer.parseInt(args[++i]); }
                    JsonNode r = c.post("changes", M.createObjectNode().put("since", since).put("limit", limit));
                    if (r.path("changes").isEmpty()) { out.println("No changes" + (since.equals("0") ? " yet." : " since " + since + ".")); return 0; }
                    for (JsonNode ch : r.path("changes")) out.println(ch.path("seq").asText() + "  " + ch.path("at").asText() + "  " + ch.path("kind").asText() + " " + ch.path("id").asText() + "  " + ch.path("event").asText() + (ch.path("detail").asText("").isEmpty() ? "" : " — " + ch.path("detail").asText()));
                    if (r.path("more").asBoolean(false)) out.println("more: researchzosho changes --since " + r.path("next_cursor").asText());
                    return 0;
                }
                case "subjects" -> {
                    JsonNode r = c.post("subjects", M.createObjectNode());
                    if (r.path("subjects").isEmpty()) { out.println("No subjects yet."); return 0; }
                    for (JsonNode s : r.path("subjects")) out.println("- " + s.path("label").asText(s.path("id").asText()) + (s.path("count").asInt(0) > 0 ? " (" + s.path("count").asInt() + ")" : ""));
                    return 0;
                }
                case "questions" -> {
                    if (args.length > 3 && args[2].equals("add")) {
                        JsonNode r = c.post("frontier", M.createObjectNode().put("op", "add").put("question", rest(args, 3)));
                        out.println(r.path("already").asBoolean(false) ? "That question is already open there." : "Filed as an open question at " + address() + ".");
                        return 0;
                    }
                    JsonNode r = c.post("frontier", M.createObjectNode().put("op", "list"));
                    if (r.path("questions").isEmpty()) { out.println("No open questions."); return 0; }
                    int n = 0; for (JsonNode q : r.path("questions")) out.println((++n) + ". " + (q.isTextual() ? q.asText() : q.path("question").asText(q.path("text").asText())));
                    return 0;
                }
                case "map" -> {
                    String focus = rest(args, 2);
                    if (focus.isEmpty()) { err.println("usage: researchzosho map <name|id>"); return 2; }
                    JsonNode r = c.post("map", M.createObjectNode().put("focus", focus).put("depth", 1).put("k", 25));
                    if (r.path("holds_nothing").asBoolean(false)) { out.println("The map has nothing around \"" + focus + "\"."); for (JsonNode s : r.path("suggestions")) out.println("  perhaps: " + (s.isTextual() ? s.asText() : s.path("label").asText())); return 0; }
                    out.println("around " + r.path("focus").asText(focus) + ":");
                    for (JsonNode e : r.path("edges")) out.println("  " + e.path("from").asText() + " — " + e.path("predicate").asText() + " — " + e.path("to").asText() + (e.path("disputed").asBoolean(false) ? "  (disputed)" : ""));
                    if (r.path("edges").isEmpty()) for (JsonNode nd : r.path("nodes")) out.println("  " + nd.path("label").asText() + " (" + nd.path("kind").asText() + ")");
                    return 0;
                }
                case "perspectives" -> {
                    String q = rest(args, 2);
                    if (q.isEmpty()) { err.println("usage: researchzosho perspectives <question…>"); return 2; }
                    JsonNode r = c.post("perspectives", M.createObjectNode().put("question", q));
                    printAny(r, out);
                    return 0;
                }
                case "inbox" -> {
                    JsonNode r = c.post("inbox", M.createObjectNode().put("op", "list"));
                    if (r.path("items").isEmpty()) { out.println("No claims are waiting at " + address() + "."); return 0; }
                    for (JsonNode it : r.path("items")) out.println("- [" + it.path("id").asText() + "] " + it.path("title").asText() + "  (" + it.path("state").asText() + ")");
                    out.println("Decide them on the library's Inbox page, or on its computer.");
                    return 0;
                }
                case "access" -> { return access(args, out, err, c); }
                case "mcp" -> {
                    if (args.length > 2 && McpSetup.VERBS.contains(args[2].toLowerCase(Locale.ROOT))) return McpSetup.cli(args, a -> (ObjectNode) c.post("mcp", a), out, err);   // the keeper's MCP servers of the library connected to, as its key allows
                    proxyStdio(); return 0;
                }
                default -> {
                    err.println((verb.isEmpty() ? "Which command?" : "`researchzosho " + verb + "` works on the computer where the library lives (" + address() + "), not from here: run it there.")
                            + " From here: " + VERBS + ". researchzosho connect off returns to this computer's own library.");
                    return 2;
                }
            }
        } catch (Refused e) {
            err.println(address() + " says: " + e.getMessage() + (e.code.equals("forbidden") ? "  (the token: researchzosho connect <address> <token>)" : ""));
            return 1;
        } catch (IOException e) { err.println(e.getMessage()); return 1; }
        catch (NumberFormatException e) { err.println("a number was expected: " + e.getMessage()); return 2; }
    }

    static final String QUICK_USAGE = "usage: researchzosho quick \"<question…>\" [--sources N] [--seconds N] [--model <name>] [--json] [--allow self-harm]\n"
            + "  a quick answer from the web: up to three searches, up to N pages read (5 unless given, at most 8), every statement checked against the page it cites\n"
            + "  --seconds N gives this answer up to N seconds (5 to 300); without it, the setting quick.seconds, else 50 on a hosted model and 90 on any other\n"
            + "  --json prints the whole result, as library_quick gives it to a program";

    /**
     * The number after {@code --seconds} at {@code args[i]}, as written; null, with the sentence said, when there is none. The library says
     * when it is out of range, as it says it to a program.
     */
    static String secondsAfter(String[] args, int i, PrintStream err) {
        if (i + 1 < args.length && args[i + 1].matches("\\d{1,9}")) return args[i + 1];
        err.println("--seconds needs a number of seconds, " + QuickAnswer.LEAST_SECONDS + " to " + QuickAnswer.MOST_SECONDS + ", for example --seconds 120");
        return null;
    }

    /**
     * {@code quick "<question…>"}: a quick answer from the web, every statement checked against its page, nothing kept; the library's
     * {@code quick} call, here or at the library connected to. For a person: the answer, the pages, what was left out and the offer of a
     * research run; {@code --json}: the whole result.
     */
    static int quick(String[] args, PrintStream out, PrintStream err, Caller c) throws IOException {
        List<String> words = new ArrayList<>(), allow = new ArrayList<>();
        boolean json = false; int sources = 0; String model = ""; String seconds = null;
        for (int i = 2; i < args.length; i++) {
            switch (args[i]) {
                case "--json" -> json = true;
                case "--sources" -> {
                    if (i + 1 >= args.length || !args[i + 1].matches("-?\\d+")) { err.println("--sources needs a number of pages, 1 to 8, for example --sources 3"); return 2; }
                    sources = Integer.parseInt(args[++i]);
                }
                case "--seconds" -> { if ((seconds = secondsAfter(args, i++, err)) == null) return 2; }
                case "--model" -> { if (i + 1 >= args.length) { err.println("--model needs the name of a model, for example --model deepseek (researchzosho models lists them)"); return 2; } model = args[++i]; }
                case "--allow" -> { if (i + 1 >= args.length) { err.println("--allow needs what to let in: self-harm"); return 2; } for (String a : args[++i].split(",")) if (!a.isBlank()) allow.add(a.strip().toLowerCase(Locale.ROOT)); }
                default -> { if (args[i].startsWith("--")) { err.println("There is no option " + args[i] + " for quick.\n" + QUICK_USAGE); return 2; } words.add(args[i]); }
            }
        }
        String q = String.join(" ", words).strip();
        if (q.isEmpty()) { err.println(QUICK_USAGE); return 2; }
        ObjectNode a = M.createObjectNode();
        a.put("question", q);
        if (sources != 0) a.put("sources", sources);
        if (seconds != null) a.put("seconds", Integer.parseInt(seconds));
        if (!model.isEmpty()) a.put("model", model);
        if (!allow.isEmpty()) { ArrayNode al = a.putArray("allow"); allow.forEach(al::add); }
        if (!json) { err.print("  … searching the web, reading the pages and checking each statement"); err.flush(); }
        JsonNode r;
        try { r = c.post("quick", a); }
        catch (Refused e) {
            if (!json) err.print("\r" + " ".repeat(80) + "\r");
            if (ProtocolError.CONFIRM.equals(e.code)) {
                err.println(e.getMessage());   // where to find help, then how to ask it all the same
                err.println("\nNothing was searched. To ask it all the same, send it again with --allow self-harm.");
                return 1;
            }
            if (c == WIRE) throw e;   // the library connected to says it, in its own words
            if (!Interruptible.CODE.equals(e.code)) err.println(e.getMessage());   // a stop is said by the process's end
            return 1;
        }
        if (json) { out.println(M.writerWithDefaultPrettyPrinter().writeValueAsString(r)); return 0; }
        err.print("\r" + " ".repeat(80) + "\r");
        out.print(QuickAnswer.text(r));
        // the time ran out: the command that gives it more, whole, as it was typed with twice the seconds
        out.print(QuickTurn.moreTimeCommand(r, "researchzosho quick " + Fields.quoted(q) + (sources != 0 ? " --sources " + sources : "") + (model.isEmpty() ? "" : " --model " + model), seconds == null ? 0 : Integer.parseInt(seconds)));
        return 0;
    }

    static final String VERIFY_USAGE = "usage: researchzosho verify <file | -> [--seconds N] [--model <name>] [--json]\n"
            + "  checks a draft you wrote (text or markdown; - reads it from the standard input) against the pages it cites: [n] with a source list at its end,\n"
            + "  an address in round brackets, or a markdown link. Each statement comes back with whether its page says it. Nothing is searched or kept\n"
            + "  --seconds N gives this check up to N seconds (5 to 300); without it, the setting verify.seconds, else 50 on a hosted model and 90 on any other\n"
            + "  --json prints the whole result, as library_verify gives it to a program";

    /**
     * {@code verify <file | ->}: a draft of the person's own, read on this computer (a text or markdown file, or the standard input) and
     * checked against the pages it cites by the library's {@code verify} call, here or at the library connected to. For a person: each
     * statement with its verdict in plain words and the passage that shows it, the pages, the counts; {@code --json}: the whole result.
     */
    static int verify(String[] args, PrintStream out, PrintStream err, Caller c, InputStream stdin) throws IOException {
        String file = null, model = "", seconds = null; boolean json = false;
        for (int i = 2; i < args.length; i++) {
            switch (args[i]) {
                case "--json" -> json = true;
                case "--seconds" -> { if ((seconds = secondsAfter(args, i++, err)) == null) return 2; }
                case "--model" -> { if (i + 1 >= args.length) { err.println("--model needs the name of a model, for example --model deepseek (researchzosho models lists them)"); return 2; } model = args[++i]; }
                default -> {
                    if (args[i].startsWith("--")) { err.println("There is no option " + args[i] + " for verify.\n" + VERIFY_USAGE); return 2; }
                    if (file != null) { err.println("verify checks one draft at a time.\n" + VERIFY_USAGE); return 2; }
                    file = args[i];
                }
            }
        }
        if (file == null) { err.println(VERIFY_USAGE); return 2; }
        byte[] bytes;
        try { bytes = file.equals("-") ? stdin.readAllBytes() : Files.readAllBytes(Path.of(file)); }
        catch (IOException | InvalidPathException e) { err.println("The draft could not be read: " + (file.equals("-") ? "the standard input" : file) + " (" + e.getMessage() + ")."); return 1; }
        String text = new String(bytes, StandardCharsets.UTF_8);
        if (text.indexOf('\0') >= 0) { err.println("verify reads a draft written as text or markdown; " + file + " is not text."); return 1; }
        ObjectNode a = M.createObjectNode();
        a.put("text", text);
        if (seconds != null) a.put("seconds", Integer.parseInt(seconds));
        if (!model.isEmpty()) a.put("model", model);
        if (!json) { err.print("  … reading the pages the draft cites and checking each statement"); err.flush(); }
        JsonNode r;
        try { r = c.post("verify", a); }
        catch (Refused e) {
            if (!json) err.print("\r" + " ".repeat(80) + "\r");
            if (c == WIRE) throw e;   // the library connected to says it, in its own words
            if (!Interruptible.CODE.equals(e.code)) err.println(e.getMessage());   // a stop is said by the process's end
            return 1;
        }
        if (json) { out.println(M.writerWithDefaultPrettyPrinter().writeValueAsString(r)); return 0; }
        err.print("\r" + " ".repeat(80) + "\r");
        out.print(Verify.text(r));
        out.print(QuickTurn.moreTimeCommand(r, "researchzosho verify " + (file.equals("-") ? "-" : Fields.quoted(file)) + (model.isEmpty() ? "" : " --model " + model), seconds == null ? 0 : Integer.parseInt(seconds)));
        return 0;
    }

    static final String ACCESS_USAGE = "usage: researchzosho access                                   the people of the library you are connected to\n"
            + "       researchzosho access invite \"<name>\" [read|write]       let someone in: at once when they have an account, else with a link to send\n"
            + "       researchzosho access remove \"<name>\"\n"
            + "       researchzosho access keys                              your own keys for this library\n"
            + "       researchzosho access key new \"<label>\" [--read|--write] · access key revoke <id>";

    /**
     * {@code access} (0.8.0), connected to a library under an account service: the people of the library, for the person who keeps
     * it, and the caller's own keys for it. Each is the library's {@code access} call, which the account service answers; what it
     * says is printed in its own sentences.
     */
    static int access(String[] args, PrintStream out, PrintStream err, Caller c) throws IOException {
        String op = args.length > 2 ? args[2].toLowerCase(Locale.ROOT) : "list";
        List<String> words = new ArrayList<>(); String level = "read";
        for (int i = 3; i < args.length; i++) { String w = args[i]; if (w.equals("--write") || w.equalsIgnoreCase("write")) level = "write"; else if (w.equals("--read") || w.equalsIgnoreCase("read")) level = "read"; else words.add(w); }
        ObjectNode a = M.createObjectNode();
        switch (op) {
            case "list" -> a.put("op", "list");
            case "invite", "allow" -> { if (words.isEmpty()) { err.println(ACCESS_USAGE); return 2; } a.put("op", "invite").put("name", String.join(" ", words)).put("level", level); }
            case "remove" -> { if (words.isEmpty()) { err.println(ACCESS_USAGE); return 2; } a.put("op", "remove").put("name", String.join(" ", words)); }
            case "keys" -> a.put("op", "keys");
            case "key" -> {
                String what = words.isEmpty() ? "" : words.remove(0).toLowerCase(Locale.ROOT);
                if (what.equals("new")) a.put("op", "key_new").put("label", String.join(" ", words)).put("level", level);
                else if (what.equals("revoke") && !words.isEmpty()) a.put("op", "key_revoke").put("id", words.get(0));
                else { err.println(ACCESS_USAGE); return 2; }
            }
            default -> { err.println(ACCESS_USAGE); return 2; }
        }
        JsonNode r = c.post("access", a);
        switch (a.path("op").asText()) {
            case "list" -> {
                if (!r.has("people")) { printAny(r, out); return 0; }   // a library on its own answers in its own shape
                out.println(r.path("keeper").asText("Its keeper") + " keeps this library.");
                if (r.path("people").isEmpty()) out.println("Nobody else opens it.");
                for (JsonNode p : r.path("people")) out.println("  " + p.path("name").asText() + "  " + (p.path("level").asText().equals("write") ? "reads and writes" : "reads"));
            }
            case "keys" -> {
                if (r.path("keys").isEmpty()) { out.println("You have no keys for this library. Make one with: researchzosho access key new \"<what it is for>\" [--read|--write]"); return 0; }
                for (JsonNode k : r.path("keys")) out.println(k.path("id").asText() + "  " + k.path("prefix").asText() + "…  " + (k.path("level").asText().equals("read") ? "reads           " : "reads and writes") + "  " + (k.path("used").asText("").isEmpty() ? "never used" : "last used " + k.path("used").asText()) + "  " + k.path("label").asText());
            }
            case "key_new" -> {
                if (!r.has("key")) { printAny(r, out); return 0; }
                out.println("Your new key for " + r.path("label").asText() + ", which " + (r.path("level").asText().equals("read") ? "reads" : "reads and writes") + ". It is shown this once:");
                out.println(r.path("key").asText());
            }
            default -> {
                if (!r.has("note")) { printAny(r, out); return 0; }
                out.println(r.path("note").asText());
                if (r.hasNonNull("link")) out.println(r.path("link").asText());
            }
        }
        return 0;
    }

    /**
     * {@code search [--reports | --claims | --pages | --articles] <words…> [--more <cursor>]}: kept to one kind, one list; without one, the
     * reports that match, then the claims, the shelf articles and the saved pages, each under its heading with the command for more of it
     * (0.8.5: before, one list of every kind, where a report came below the pages it was written from).
     */
    static int search(String[] args, PrintStream out, PrintStream err, Caller c) throws IOException {
        List<String> words = new ArrayList<>(); String kind = "", more = "", doi = "", venue = "", retraction = "", oaVersion = "";
        for (int i = 2; i < args.length; i++) {
            switch (args[i]) {
                case "--reports", "--report" -> kind = "report";
                case "--claims", "--claim" -> kind = "claim";
                case "--pages", "--page" -> kind = "page";
                case "--articles", "--article" -> kind = "article";
                case "--kind" -> { if (i + 1 < args.length) kind = args[++i]; }
                case "--more" -> { if (i + 1 < args.length) more = args[++i]; }
                case "--doi" -> { if (i + 1 < args.length) doi = args[++i]; }
                case "--venue" -> { if (i + 1 < args.length) venue = args[++i]; }
                case "--retraction" -> { if (i + 1 < args.length) retraction = args[++i]; }
                case "--oa-version", "--oa_version" -> { if (i + 1 < args.length) oaVersion = args[++i]; }
                default -> words.add(args[i]);
            }
        }
        String q = String.join(" ", words).strip();
        boolean hasFilter = !doi.isEmpty() || !venue.isEmpty() || !retraction.isEmpty() || !oaVersion.isEmpty();
        if (q.isEmpty() && !hasFilter) {
            err.println("usage: researchzosho search [--reports | --claims | --pages | --articles] [--doi <doi>] [--venue <text>] [--retraction retracted|not-retracted|unchecked] [--oa-version submittedVersion|acceptedVersion|publishedVersion] [<words…>]");
            return 2;
        }
        StringBuilder filterFlags = new StringBuilder();
        if (!doi.isEmpty()) filterFlags.append(" --doi ").append(doi);
        if (!venue.isEmpty()) filterFlags.append(" --venue \"").append(venue.replace("\"", "")).append("\"");
        if (!retraction.isEmpty()) filterFlags.append(" --retraction ").append(retraction);
        if (!oaVersion.isEmpty()) filterFlags.append(" --oa-version ").append(oaVersion);
        if (!kind.isEmpty()) {
            ObjectNode ask = M.createObjectNode().put("k", 10).put("kind", kind);
            if (!q.isEmpty()) ask.put("query", q);
            if (!more.isEmpty()) ask.put("cursor", more);
            if (!doi.isEmpty()) ask.put("doi", doi);
            if (!venue.isEmpty()) ask.put("venue", venue);
            if (!retraction.isEmpty()) ask.put("retraction", retraction);
            if (!oaVersion.isEmpty()) ask.put("oa_version", oaVersion);
            JsonNode r = c.post("search", ask);
            if (!r.path("note").asText("").isEmpty()) out.println(r.path("note").asText());   // went by words this time: search by meaning is starting
            if (!r.path("instead_said").asText("").isEmpty()) out.println(r.path("instead_said").asText());   // a word no entry holds: the one it searched for instead
            if (!r.path("offered_said").asText("").isEmpty()) out.println(r.path("offered_said").asText() + " To search for it: researchzosho search --" + kind + "s " + LibraryProtocol.withOffered(q, r.path("offered")));
            if (r.path("hits").isEmpty()) { out.println("No " + KIND_WORDS.getOrDefault(kind, kind) + " in the library " + (more.isEmpty() ? "match" : "match beyond these") + (q.isEmpty() ? " those filters." : " \"" + q + "\".")); printSounds(out, List.of(r)); return 0; }
            boolean said = false, any = false;
            for (JsonNode h : r.path("hits")) {   // those that hold every word, then those that hold only some, under a line that says so
                boolean some = "partly".equals(h.path("match").asText(""));
                if (some && !said) { out.println((any ? "" : "No " + KIND_WORD.getOrDefault(kind, kind) + " holds every one of these words. ") + "These hold only some of them:"); said = true; }
                if (!some) any = true;
                out.println(hitLine(h));
            }
            if (r.hasNonNull("next_cursor")) out.println("more: researchzosho search --" + kind + "s" + filterFlags + (q.isEmpty() ? "" : " " + q) + " --more " + r.path("next_cursor").asText());
            printSounds(out, List.of(r));
            return 0;
        }
        boolean any = false, noted = false, insteadNoted = false, offerNoted = false;
        List<JsonNode> partly = new ArrayList<>();   // the reports and claims that hold only some of the words: three of each, after the pages
        List<JsonNode> answers = new ArrayList<>();   // each kind's answer, for the names that sound alike, given once after the hits
        for (String[] g : GROUPS) {
            ObjectNode ask = M.createObjectNode().put("k", Integer.parseInt(g[2])).put("kind", g[0]);
            if (!q.isEmpty()) ask.put("query", q);
            if (!doi.isEmpty()) ask.put("doi", doi);
            if (!venue.isEmpty()) ask.put("venue", venue);
            if (!retraction.isEmpty()) ask.put("retraction", retraction);
            if (!oaVersion.isEmpty()) ask.put("oa_version", oaVersion);
            JsonNode r = c.post("search", ask);
            answers.add(r);
            if (!noted && !r.path("note").asText("").isEmpty()) { out.println(r.path("note").asText()); noted = true; }
            if (!insteadNoted && !r.path("instead_said").asText("").isEmpty()) { out.println(r.path("instead_said").asText()); insteadNoted = true; }
            if (!offerNoted && !r.path("offered_said").asText("").isEmpty()) { out.println(r.path("offered_said").asText() + " To search for it: researchzosho search " + LibraryProtocol.withOffered(q, r.path("offered"))); offerNoted = true; }
            List<JsonNode> hits = new ArrayList<>();
            for (JsonNode h : r.path("hits")) {
                if (!g[3].contains("," + h.path("kind").asText() + ",")) continue;   // a library of before 0.8.5 answers every kind to each
                if (!"partly".equals(h.path("match").asText(""))) hits.add(h);   // a group holds what matches: every word, or near by meaning
                else if (("report".equals(g[0]) || "claim".equals(g[0])) && partly.stream().filter(x -> x.path("kind").asText().equals(h.path("kind").asText())).count() < 3) partly.add(h);
            }
            if (hits.isEmpty()) continue;
            any = true;
            out.println(g[1] + ":");
            for (JsonNode h : hits) out.println(hitLine(h));
            if (r.hasNonNull("next_cursor")) out.println("  more: researchzosho search --" + g[0] + "s" + filterFlags + (q.isEmpty() ? "" : " " + q));
        }
        if (!partly.isEmpty()) {
            out.println("These hold only some of the words:");
            for (JsonNode h : partly) out.println(hitLine(h));
            any = true;
        }
        if (!any) out.println("Nothing in the library matches" + (q.isEmpty() ? " those filters." : " \"" + q + "\"."));
        printSounds(out, answers);   // names that sound alike, apart from the hits (0.8.5)
        return 0;
    }

    /** The groups of a search without a kind: the kind, its heading, how many hits it shows, the index's kinds it answers with. */
    static final List<String[]> GROUPS = List.of(new String[]{"report", "Reports", "5", ",investigation,"}, new String[]{"claim", "Claims", "5", ",finding,"},
            new String[]{"article", "Summaries", "3", ",article,"}, new String[]{"page", "Saved pages", "8", ",raw,chunk,"});

    static final Map<String, String> KIND_WORDS = Map.of("report", "reports", "claim", "claims", "page", "saved pages", "article", "summaries");
    /** One of a kind, for "No report holds every one of these words." */
    static final Map<String, String> KIND_WORD = Map.of("report", "report", "claim", "claim", "page", "saved page", "article", "summary");

    /** One hit as a line: its id, title, kind and state; a report's day and the passage under the section it is in. */
    /** The names that sound like a name of the search (0.8.5), apart from the hits: for each, its sentence, then the entries that hold the names. */
    static void printSounds(PrintStream out, List<JsonNode> answers) {
        for (LibraryProtocol.Sounds s : LibraryProtocol.soundsLike(answers)) {
            out.println(s.said());
            for (var e : s.entries().entrySet()) {
                boolean report = "investigation".equals(e.getValue()[0]);
                out.println("- [" + (report ? shortId(e.getKey()) : e.getKey()) + "] " + e.getValue()[1] + " (" + (report ? "report" : e.getValue()[0]) + ")");
            }
        }
    }

    static String hitLine(JsonNode h) {
        String kind = h.path("kind").asText(), snippet = h.path("snippet").asText("").replace('\n', ' ');
        StringBuilder meta = new StringBuilder();
        if (!h.path("doi").asText("").isEmpty()) meta.append(" doi:").append(h.path("doi").asText());
        if (!h.path("retraction").asText("").isEmpty()) meta.append(" [").append(h.path("retraction").asText()).append(']');
        if (!h.path("oa_version").asText("").isEmpty()) meta.append(" [").append(h.path("oa_version").asText()).append(']');
        if (!h.path("venue").asText("").isEmpty()) meta.append(" (").append(Acquisitions.compress(h.path("venue").asText(), 50)).append(')');
        if ("investigation".equals(kind)) return "- [" + shortId(h.path("id").asText()) + "] " + h.path("title").asText() + " (report" + (h.path("day").asText("").isEmpty() ? "" : ", " + h.path("day").asText()) + ", " + h.path("state").asText() + ")" + meta
                + (snippet.isEmpty() ? "" : "\n    " + (h.path("section").asText("").isEmpty() ? "" : h.path("section").asText() + ": ") + snippet);
        return "- [" + h.path("id").asText() + "] " + h.path("title").asText() + " (" + kind + ", " + h.path("state").asText() + ")" + meta + (snippet.isEmpty() ? "" : ": " + snippet);
    }

    /** A report's or a claim's id as the program prints it to be typed: I-0012 for I-0012-why-the-ferry-closed. */
    static String shortId(String id) { return id.matches("[IFA]-\\d{4,}-.*") ? id.replaceFirst("^([IFA]-\\d{4,})-.*$", "$1") : id; }

    /**
     * {@code reports [words…] [--since <day>] [--before <day>] [--subject <slug>] [--limit N] [--more <cursor>]}: the library's reports,
     * newest first, or with words the ones that hold them, best match first, each with the passage under its section (0.8.5).
     */
    static int reports(String[] args, PrintStream out, PrintStream err, Caller c) throws IOException {
        List<String> words = new ArrayList<>();
        ObjectNode ask = M.createObjectNode();
        try {
            for (int i = 2; i < args.length; i++) {
                switch (args[i]) {
                    case "--since", "--before", "--subject", "--more", "--limit" -> {
                        if (i + 1 >= args.length) throw new IllegalArgumentException(args[i] + " needs a value");
                        String v = args[++i];
                        switch (args[i - 1]) { case "--more" -> ask.put("cursor", v); case "--limit" -> ask.put("k", Integer.parseInt(v)); default -> ask.put(args[i - 1].substring(2), v); }
                    }
                    default -> { if (args[i].startsWith("--")) throw new IllegalArgumentException("unknown option " + args[i]); words.add(args[i]); }
                }
            }
        } catch (IllegalArgumentException e) { err.println(e.getMessage() + "\n" + REPORTS_USAGE); return 2; }
        String w = String.join(" ", words).strip();
        if (!w.isEmpty()) ask.put("words", w);
        JsonNode r = c.post("reports", ask);
        for (String f : List.of("since", "before")) if (r.hasNonNull(f)) ask.put(f, r.path(f).asText());   // the day the library read the words as: 7 days is 2026-11-20
        if (!r.path("note").asText("").isEmpty()) out.println(r.path("note").asText());   // went by words this time: search by meaning is starting
        if (!r.path("instead_said").asText("").isEmpty()) out.println(r.path("instead_said").asText());   // a word no entry holds: the one it searched for instead
        if (!r.path("offered_said").asText("").isEmpty()) out.println(r.path("offered_said").asText() + " To list by it: researchzosho reports " + LibraryProtocol.withOffered(w, r.path("offered")));   // a word only offered
        int total = r.path("total").asInt(), shown = r.path("reports").size(), from = ask.path("cursor").asInt(0), partly = r.path("partly_total").asInt(0);
        if (total == 0 && partly == 0 && w.isEmpty() && !ask.has("since") && !ask.has("before") && !ask.has("subject") && r.path("held_back").path("reports").asInt(0) > 0) { heldLine(r, out); return 0; }   // every report is held back
        if (total == 0 && partly == 0) {
            out.println(w.isEmpty() && !ask.has("since") && !ask.has("before") && !ask.has("subject") ? "No reports yet. researchzosho research ask \"<question…>\" starts a research run, which writes one."
                    : "No report " + narrowedSaid(ask, w).strip() + ". researchzosho search " + (w.isEmpty() ? "<words…>" : w) + " looks through everything else the library holds.");
            heldLine(r, out);
            return 0;
        }
        if (total == 0) out.println("No report holds every one of the words \"" + w + "\"" + narrowedSaid(ask, "") + ".");
        else {
            out.println((w.isEmpty() ? (total == 1 ? "1 report" : total + " reports") : aboutAndMentions(r.path("about_total").asInt(total), r.path("mentions_total").asInt(0), w)) + narrowedSaid(ask, "") + (total == 1 ? "" : w.isEmpty() ? ", newest first" : ", best match first")
                    + (shown < total ? " (" + (from + 1) + " to " + (from + shown) + " shown)" : "") + ":");
            for (JsonNode o : r.path("reports")) out.println(reportLine(o));
            if (r.hasNonNull("next_cursor")) out.println("more: researchzosho reports" + (w.isEmpty() ? "" : " " + w) + flagsSaid(ask) + " --more " + r.path("next_cursor").asText());
        }
        if (partly > 0) {   // the reports that hold only some of the words: apart, under a line that says so, the best five
            out.println((partly == 1 ? "1 report holds" : partly + " reports hold") + " only some of these words" + (partly > 5 ? "; the five that match best" : "") + ":");
            int n = 0; for (JsonNode o : r.path("partly")) { if (n++ >= 5) break; out.println(reportLine(o)); }
        }
        out.println("researchzosho get <id> opens one; researchzosho get <id> --find <words> shows the passages of it that hold the words.");
        heldLine(r, out);
        return 0;
    }

    /** The line a list carries when it left held reports out ({@link HeldBack}): how many, what their runs let in, and how to see them. */
    static void heldLine(JsonNode r, PrintStream out) {
        JsonNode h = r.path("held_back");
        if (!h.isObject() || h.path("reports").asInt(0) <= 0) return;
        List<String> cats = new ArrayList<>(); for (JsonNode c : h.path("let_in")) cats.add(c.asText());
        Chrome c = Chrome.now();
        out.println(HeldBack.line(h.path("reports").asInt(), cats, c.t("{0} lists them; each opens by its id.", "researchzosho reports --held"), c));
    }

    /** "3 reports are about "w", 2 more mention it"; only the half there is when there is one kind. */
    static String aboutAndMentions(int about, int mentions, String w) {
        String q = "\"" + w + "\"";
        if (about == 0) return (mentions == 1 ? "1 report mentions " : mentions + " reports mention ") + q;
        String head = (about == 1 ? "1 report is about " : about + " reports are about ") + q;
        return mentions == 0 ? head : head + ", " + mentions + (mentions == 1 ? " more mentions it" : " more mention it");
    }

    static final String GET_USAGE = "usage: researchzosho get <id> [--find <words…>] [--allow explicit,howto]   (--find: the passages of the entry that hold the words, each under its section; "
            + "--allow: for a library on another machine, what a run let in that the library leaves out by default, as research ask takes it: send it only if the person said yes)";
    static final String READ_USAGE = "usage: researchzosho read <address or id> [--in <language>] [--allow explicit,howto]   (--in: a report read in that language, translated by the model and kept; "
            + "--allow: as researchzosho get takes it)";

    /** {@code --allow explicit,howto} on a reading call's body, as the library takes it: an array of names; nothing when none was given. */
    static void allow(ObjectNode ask, String names) {
        if (names == null || names.isBlank()) return;
        ArrayNode a = ask.putArray("allow");
        for (String n : names.split(",")) if (!n.isBlank()) a.add(n.strip().toLowerCase(Locale.ROOT));
    }

    static final String REPORTS_USAGE = "usage: researchzosho reports [words…] [--since <day>] [--before <day>] [--subject <slug>] [--limit N] [--more <n>] | --held\n"
            + "  a day is 2026-11-20 or 2026-11, or a time ago: \"7 days\", \"2 weeks\", \"3 months\"";

    /** One report as a line: its day, id, question, field, whether it is a draft and how many claims it filed; with words the passage under its section. */
    static String reportLine(JsonNode o) {
        StringBuilder b = new StringBuilder(o.path("day").asText()).append("  ").append(shortId(o.path("id").asText())).append("  ").append(Acquisitions.compress(o.path("title").asText(), 90));
        List<String> said = new ArrayList<>();
        if (o.hasNonNull("field")) said.add(o.path("field").asText() + " mode");
        if (o.path("draft").asBoolean(false)) said.add("draft");
        int n = o.path("claims").asInt();
        said.add(n == 1 ? "1 claim" : n + " claims");
        if (o.path("kept_in").size() > 0) { List<String> l = new ArrayList<>(); for (JsonNode x : o.path("kept_in")) l.add(ReadIn.name(x.asText())); said.add("also in " + String.join(", ", l)); }
        if ("all but one".equals(o.path("holds").asText())) said.add("holds all but one of the words");
        b.append("  · ").append(String.join(" · ", said));
        if (o.hasNonNull("passage")) b.append("\n      ").append(o.path("section").asText("").isEmpty() ? "" : o.path("section").asText() + ": ").append(o.path("passage").asText());
        else if ("translation".equals(o.path("matched_in").asText())) b.append("\n      (the words are in a translation the library keeps of it)");
        return b.toString();
    }

    private static String narrowedSaid(ObjectNode ask, String words) {
        List<String> parts = new ArrayList<>();
        if (!words.isEmpty()) parts.add("holds \"" + words + "\"");
        if (ask.has("since")) parts.add("since " + ask.path("since").asText());
        if (ask.has("before")) parts.add("before " + ask.path("before").asText());
        if (ask.has("subject")) parts.add("on the subject " + ask.path("subject").asText());
        return parts.isEmpty() ? "" : (words.isEmpty() ? " " : "") + String.join(", ", parts);
    }

    private static String flagsSaid(ObjectNode ask) {
        StringBuilder b = new StringBuilder();
        for (String f : List.of("since", "before", "subject")) if (ask.has(f)) b.append(" --").append(f).append(" ").append(ask.path(f).asText().contains(" ") ? "\"" + ask.path(f).asText() + "\"" : ask.path(f).asText());
        if (ask.has("k")) b.append(" --limit ").append(ask.path("k").asInt());
        return b.toString();
    }

    /** What {@code jobs} was asked: one run's id, or the list's kind, length and the run it goes on after (0.8.5). */
    record JobsAsked(String id, String kind, int limit, String after, String usage) {
        static final String USAGE = "usage: researchzosho jobs [<J-…>] [--kind <kind>] [--limit N] [--after <J-…>]\n  --kind: only runs of that kind (research, translation, collection, career-search…); --after: the finished runs older than that one";
        static JobsAsked of(String[] args) {
            String id = "", kind = "", after = ""; int limit = 10;
            for (int i = 2; i < args.length; i++) {
                switch (args[i]) {
                    case "--kind", "--after", "--limit" -> {
                        if (i + 1 >= args.length) return new JobsAsked("", "", 0, "", args[i] + " needs a value.\n" + USAGE);
                        String v = args[++i];
                        switch (args[i - 1]) {
                            case "--kind" -> kind = v.strip();
                            case "--after" -> after = v.strip();
                            default -> { try { limit = Math.min(200, Math.max(1, Integer.parseInt(v.strip()))); } catch (NumberFormatException e) { return new JobsAsked("", "", 0, "", "--limit takes a number.\n" + USAGE); } }
                        }
                    }
                    default -> {
                        if (args[i].startsWith("--")) return new JobsAsked("", "", 0, "", "unknown option " + args[i] + "\n" + USAGE);
                        if (!id.isEmpty()) return new JobsAsked("", "", 0, "", "One run at a time: researchzosho jobs " + id + "\n" + USAGE);
                        id = args[i].strip();
                    }
                }
            }
            return new JobsAsked(id, kind, limit, after, null);
        }
        String olderSaid(String cursor) { return "older: researchzosho jobs" + (kind.isEmpty() ? "" : " --kind " + kind) + (limit == 10 ? "" : " --limit " + limit) + " --after " + cursor; }
    }

    static String entryLine(JsonNode e) {
        return "- [" + e.path("id").asText() + "] " + e.path("title").asText("") + (e.path("state").asText("").isEmpty() ? "" : "  (" + e.path("state").asText() + (e.path("confidence").asText("").isEmpty() ? "" : ", " + e.path("confidence").asText()) + ")")
                + (e.path("claim").asText("").isEmpty() ? "" : "\n    " + e.path("claim").asText());
    }

    static String jobRow(JsonNode j) {
        return j.path("job_id").asText() + "  " + j.path("state").asText() + "  " + j.path("kind").asText() + (j.hasNonNull("question") ? "  " + Acquisitions.compress(j.path("question").asText(), 90) : "") + (j.hasNonNull("investigation") ? "  → " + j.path("investigation").asText() : "");
    }

    /** An answer whose shape this command does not know by heart, printed as its fields: lists one item a line, text as it is. */
    static void printAny(JsonNode r, PrintStream out) {
        for (Iterator<Map.Entry<String, JsonNode>> it = r.fields(); it.hasNext(); ) {
            Map.Entry<String, JsonNode> e = it.next();
            if (List.of("library_id", "library_name", "contract", "patron").contains(e.getKey())) continue;
            JsonNode v = e.getValue();
            if (v.isArray()) { out.println(e.getKey() + ":"); for (JsonNode x : v) out.println("  - " + (x.isTextual() ? x.asText() : line(x))); }
            else if (v.isObject()) out.println(e.getKey() + ": " + line(v));
            else out.println(e.getKey() + ": " + v.asText());
        }
    }

    static String line(JsonNode o) {
        StringBuilder b = new StringBuilder();
        for (Iterator<Map.Entry<String, JsonNode>> it = o.fields(); it.hasNext(); ) { Map.Entry<String, JsonNode> e = it.next(); if (e.getValue().isValueNode()) b.append(b.length() == 0 ? "" : "; ").append(e.getKey()).append(": ").append(e.getValue().asText()); }
        return b.toString();
    }

    /** `researchzosho mcp` while connected: each JSON-RPC line from stdin goes to the library's /rpc with the token, and the answer comes back on stdout; a notification gets no line. */
    public static void proxyStdio() throws IOException {
        PrintStream protocol = System.out;
        System.setOut(System.err);
        BufferedReader in = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8));
        System.err.println("[researchzosho-mcp] relaying to " + address() + "/rpc");
        String line;
        while ((line = in.readLine()) != null) {
            if (line.isBlank()) continue;
            String answer = rpc(line);
            if (answer != null) { protocol.println(answer); protocol.flush(); }
        }
    }

    /** One JSON-RPC line to the library, its envelope back; a refusal below the envelope becomes one; null for a notification. */
    static String rpc(String line) throws IOException {
        JsonNode req; try { req = M.readTree(line); } catch (IOException e) { return null; }
        JsonNode id = req.get("id");
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(address() + "/rpc")).timeout(Duration.ofMinutes(30)).header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(line));
        String token = Config.get(TOKEN, "");
        if (!token.isBlank()) b.header("Authorization", "Bearer " + token);
        String body; int status;
        try { HttpResponse<String> r = HTTP.send(b.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8)); body = r.body(); status = r.statusCode(); }
        catch (InterruptedException e) { Thread.currentThread().interrupt(); return null; }
        catch (IOException e) { body = ""; status = 0; if (id == null || id.isNull()) return null; return envelope(id, -32000, "The library at " + address() + " did not answer: " + e.getMessage()); }
        if (id == null || id.isNull()) return null;
        if (status == 202 || body.isBlank()) return null;
        try {
            JsonNode j = M.readTree(body);
            if (j.has("jsonrpc")) return body.stripLeading();   // the blanks a library writes while a quick answer works are not part of the line (2026-12-05)
            return envelope(id, status == 403 ? -32001 : -32000, j.path("error").path("message").asText("HTTP " + status));
        } catch (IOException e) { return envelope(id, -32000, "not JSON: HTTP " + status); }
    }

    static String envelope(JsonNode id, int code, String message) throws IOException {
        ObjectNode env = M.createObjectNode(); env.put("jsonrpc", "2.0"); env.set("id", id); env.putObject("error").put("code", code).put("message", message);
        return M.writeValueAsString(env);
    }
}
