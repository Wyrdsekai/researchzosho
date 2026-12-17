package org.researchzosho.librarian;

import org.researchzosho.drive.DriveClient;
import org.researchzosho.tools.Outbound;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import org.researchzosho.Config;
import org.researchzosho.tools.WebSearchTool;
import org.researchzosho.drive.anthropic.Anthropic;
import org.researchzosho.drive.openai.OpenAI;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.PrintStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.TreeSet;

import java.io.File;
import java.net.ConnectException;
import java.net.http.HttpTimeoutException;
import org.researchzosho.ModelChoice;
/**
 * {@code researchzosho setup}: the first ten minutes, one question at a time, each with a sensible
 * answer already filled in. Where the library goes; which model reads (found on the usual local
 * ports, or named, then proved with one real call); whether search works by meaning; whether it runs
 * as a service; which programs to connect (Claude Code when it is installed; the lines any other MCP program needs); then the first document and the first answer, so
 * the last thing setup does is show the library working.
 *
 * <p>Every answer lands in the config file, and setup can be run again to change one thing. {@code
 * --yes} takes every default without asking, for a script. The probing and the acts that touch the
 * machine are behind small interfaces so a test can drive the whole conversation.
 */
public final class Setup {

    private static final ObjectMapper M = new ObjectMapper();
    static final String[] LOCAL_PORTS = {"8080", "8000", "11434", "1234", "8200", "8210", "5000"};

    /** What setup asks the outside world. */
    /**
     * The hello test's reading of a 2xx reply: the words when there are any; a model that thought and ran out of room still
     * answered (gpt-oss through Ollama spent the whole budget in its reasoning field and the wizard steered the person away from
     * a working server, 2026-09-13); an empty reply with no thinking is reported as the server's, never as the address's.
     */
    static String helloReply(String responseBody) {
        try {
            JsonNode j = M.readTree(responseBody);
            JsonNode msg = j.path("choices").path(0).path("message");
            String text = msg.path("content").asText("").strip();
            if (!text.isEmpty()) return text;
            String thought = msg.path("reasoning_content").asText(msg.path("reasoning").asText("")).strip();
            if (!thought.isEmpty()) return "(it answered; it thinks before it speaks, and the test's room went to the thinking)";
            return "!the server answered but said nothing (the address works; the model may want a larger reply budget, or the model name is not one it serves)";
        } catch (Exception e) { return "!the server answered, but not with a chat completion"; }
    }

    public interface Probe {
        /** Model ids a server offers at {@code base}, or null when nothing answers there. */
        List<String> models(String base, String key);
        /** One short chat with {@code model}; the reply text, or a one-line reason it failed prefixed with "!". */
        String chat(String base, String model, String key);
        /** Whether {@code base} answers an embeddings request. */
        boolean embeds(String base, String key);
        /**
         * How many calls at once the server at {@code base} answers, for {@code model} (ModelSlots.probe). No default: asked of a server
         * that starts its model on demand, this starts the model, so a stand-in answers it itself and never passes it on to whatever
         * runs at that address on the machine the tests run on.
         */
        ModelSlots.Plan slots(String base, String model);
        /** Whether a SearXNG at {@code base} answers a JSON search (it needs json in search.formats). */
        default boolean searxng(String base) { return false; }
        /** Whether the Brave Search API accepts {@code key}. */
        default boolean brave(String key) { return false; }
    }

    /** What setup does to the machine. */
    public interface Acts {
        int installService(int port, PrintStream out) throws Exception;
        boolean haveClaude();
        String claudeMcpAdd(List<String> args) throws Exception;
        String launcher();
        /** Whether a command (claude, codex, gemini…) is on this machine. */
        default boolean have(String command) { return "claude".equals(command) && haveClaude(); }
        /** Run a host's own registration command; "connected" or its output, "!reason" on failure. */
        default String register(String command, List<String> args) throws Exception { return "claude".equals(command) ? claudeMcpAdd(args) : "!" + command + " is not available"; }
        /** Whether docker is on this machine. */
        default boolean haveDocker() { return false; }
        /** Start SearXNG through docker on {@code port}; the address, or "!reason". */
        default String startSearxng(int port) { return "!docker is not on this machine"; }
        /** Start the embeddings server through docker on {@code port}; the address, or "!reason". */
        default String startEmbed(int port) { return "!docker is not on this machine"; }
        /** Whether docker here can embed on a GPU (an NVIDIA card and its container runtime, or an AMD or Intel chip). */
        default boolean embedGpu() { return false; }
        /** One sentence on serving a model on this machine on demand, or null when it cannot (ModelServer.offer). */
        default String modelOffer() { return null; }
        /** Set the model server on demand up; the model's name, or "!reason". */
        default String modelServe(PrintStream out) { return "!not on this machine"; }
        /** Sets the heavy helpers up on {@code host} over ssh, as {@code helpers install --on <host> --yes} does; its exit code. */
        default int installHelpersOn(String host, PrintStream out) {
            try { return HelpersRemote.installOn(new HelpersRemote.Options(host, HelperServer.all(), false, true, null, false), null, out); }
            catch (IOException e) { out.println("  " + e.getMessage()); return 1; }
            catch (InterruptedException e) { Thread.currentThread().interrupt(); return 1; }
        }
        /** This machine's card's memory in GB, 0 for none; below 0 when it is not known, and the question of the heavy helpers is not asked. */
        default double cardGb() { return -1; }
        /** Whether setup offers the translation's scorers (LaBSE, MetricX-24) where they are missing. */
        default boolean offerScorers() { return true; }
        /** Set the missing scorers up, saying each step; "ready", or what stood in the way. */
        default String installScorers(PrintStream out) { return TranslationScores.ensureAll(line -> out.println("  " + line)); }
    }

    /** The programs that can be registered from the command line: their command, their name, and how they take an MCP server. */
    record Host(String command, String name) { }
    static final List<Host> HOSTS = List.of(new Host("claude", "Claude Code"), new Host("codex", "Codex"), new Host("gemini", "Gemini CLI"));

    private final BufferedReader in;
    private final PrintStream out;
    private final Probe probe;
    private final Acts acts;
    private final boolean yes;

    public Setup(BufferedReader in, PrintStream out, Probe probe, Acts acts, boolean yes) {
        this.in = in; this.out = out; this.probe = probe; this.acts = acts; this.yes = yes;
    }

    /** The default probe: HTTP, ten seconds, the key only to the server asked. */
    public static Probe liveProbe() {
        HttpClient http = Outbound.client(HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(4)).build());
        return new Probe() {
            @Override public ModelSlots.Plan slots(String base, String model) { return ModelSlots.probe(base, model); }
            @Override public List<String> models(String base, String key) {
                if (Anthropic.is(base)) {
                    try { List<String> ids = new ArrayList<>(); for (Anthropic.Model m : new Anthropic(Anthropic.base(base), key).models()) ids.add(m.id()); return ids; } catch (RuntimeException e) { return null; }
                }
                if (OpenAI.is(base)) {
                    try { return new OpenAI(OpenAI.base(base), key).models(); } catch (RuntimeException e) { return null; }
                }
                try {
                    var b = HttpRequest.newBuilder(URI.create(Config.v1(Config.driveBase(base)) + "/models")).timeout(Duration.ofSeconds(6)).GET();
                    if (key != null && !key.isBlank()) b.header("Authorization", "Bearer " + key);
                    HttpResponse<String> r = http.send(b.build(), HttpResponse.BodyHandlers.ofString());
                    if (r.statusCode() / 100 != 2) return null;
                    List<String> ids = new ArrayList<>();
                    for (JsonNode m : M.readTree(r.body()).path("data")) if (m.hasNonNull("id")) ids.add(m.get("id").asText());
                    return ids;
                } catch (Exception e) { return null; }
            }
            @Override public String chat(String base, String model, String key) {
                try {
                    var body = M.createObjectNode();
                    body.put("model", model); body.put("max_tokens", 400);   // a reasoning model spends its first tokens thinking; 12 left nothing for the word
                    ArrayNode msgs = body.putArray("messages");
                    msgs.addObject().put("role", "user").put("content", "Reply with the single word: ready");
                    DriveClient.routed(body, base);   // a router is told which providers to leave out, on this hello as on every completion (0.8.1: it went without)
                    // and when nobody is left to serve the model, the hello is not sent: the person reads which setting allows them, as the chat says it
                    String nobody = DriveClient.nobodyServes(base, model);
                    if (nobody != null) return "!" + nobody.replaceFirst("\\.$", "");
                    var b = HttpRequest.newBuilder(URI.create(Config.v1(Config.driveBase(base)) + "/chat/completions")).timeout(Duration.ofSeconds(60))
                            .header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(body.toString()));
                    if (key != null && !key.isBlank()) b.header("Authorization", "Bearer " + key);
                    HttpResponse<String> r = http.send(b.build(), HttpResponse.BodyHandlers.ofString());
                    if (r.statusCode() / 100 != 2) {
                        String refused = DriveClient.nobodyServes(base, model, r.statusCode(), r.body());   // the router's own word that nobody is left, said as this library says it
                        return refused != null ? "!" + refused.replaceFirst("\\.$", "") : "!the server answered " + r.statusCode() + (r.statusCode() == 401 ? " (it wants a key)" : "");
                    }
                    return helloReply(r.body());
                } catch (Exception e) { return "!" + plain(e); }
            }
            @Override public boolean searxng(String base) {
                try {
                    HttpResponse<String> r = http.send(HttpRequest.newBuilder(URI.create(base.replaceAll("/+$", "") + "/search?q=ready&format=json"))
                            .timeout(Duration.ofSeconds(15)).header("Accept", "application/json").GET().build(), HttpResponse.BodyHandlers.ofString());
                    return r.statusCode() == 200 && M.readTree(r.body()).has("results");
                } catch (Exception e) { return false; }
            }
            @Override public boolean brave(String key) {
                try {
                    HttpResponse<String> r = http.send(HttpRequest.newBuilder(URI.create("https://api.search.brave.com/res/v1/web/search?count=1&q=ready"))
                            .timeout(Duration.ofSeconds(15)).header("Accept", "application/json").header("X-Subscription-Token", key.strip()).GET().build(),
                            HttpResponse.BodyHandlers.ofString());
                    return r.statusCode() == 200;
                } catch (Exception e) { return false; }
            }
            @Override public boolean embeds(String base, String key) {
                try {
                    var body = M.createObjectNode(); body.put("input", "ready"); body.put("model", "embed");   // the name a proxy set up by `model install` routes; a bare server ignores it
                    var b = HttpRequest.newBuilder(URI.create(Config.driveBase(base) + "/v1/embeddings")).timeout(Duration.ofSeconds(15))
                            .header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(body.toString()));
                    if (key != null && !key.isBlank()) b.header("Authorization", "Bearer " + key);
                    HttpResponse<String> r = http.send(b.build(), HttpResponse.BodyHandlers.ofString());
                    return r.statusCode() / 100 == 2 && M.readTree(r.body()).path("data").path(0).path("embedding").isArray();
                } catch (Exception e) { return false; }
            }
        };
    }

    /** The default acts: the real service installer and the real `claude` command. */
    public static Acts liveActs() {
        return new Acts() {
            @Override public int installService(int port, PrintStream out) throws Exception {
                var plan = Service.plan(Service.os(), Service.resolveExec(null), port, 3, Path.of(System.getProperty("user.home")));
                return Service.run("install", plan, out);
            }
            @Override public boolean haveDocker() { return Searx.haveDocker(); }
            @Override public String startSearxng(int port) { return Searx.start(port); }
            @Override public String startEmbed(int port) { return Embed.start(port, false); }
            @Override public boolean embedGpu() { return Embed.gpu(); }
            @Override public double cardGb() { return Models.cardGb(); }
            @Override public String modelOffer() { return ModelServer.offer(); }
            @Override public String modelServe(PrintStream out) { return ModelServer.install(null, "all", ModelServer.DEFAULT_IDLE_MINUTES, false, out); }
            @Override public boolean haveClaude() { return have("claude"); }
            @Override public String claudeMcpAdd(List<String> args) throws Exception { return register("claude", args); }
            @Override public boolean have(String command) {
                String path = System.getenv("PATH");
                if (path == null) return false;
                for (String dir : path.split(File.pathSeparator)) {
                    if (Files.isRegularFile(Path.of(dir, command)) || Files.isRegularFile(Path.of(dir, command + ".exe")) || Files.isRegularFile(Path.of(dir, command + ".cmd"))) return true;
                }
                return false;
            }
            @Override public String register(String command, List<String> args) throws Exception {
                List<String> cmd = new ArrayList<>(); cmd.add(command); cmd.addAll(args);
                Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
                String o = new String(p.getInputStream().readAllBytes()).strip();
                int rc = p.waitFor();
                return rc == 0 ? (o.isEmpty() ? "connected" : o) : "!" + (o.isEmpty() ? command + " exited with " + rc : o);
            }
            @Override public String launcher() {
                try { return Service.resolveExec(null); } catch (Exception e) { return "researchzosho"; }
            }
        };
    }

    static String plain(Exception e) {
        String m = e.getMessage();
        if (e instanceof ConnectException || (m != null && m.contains("Connection refused"))) return "nothing is answering at that address";
        if (e instanceof HttpTimeoutException) return "it did not answer in time";
        return m == null || m.isBlank() ? e.getClass().getSimpleName() : m;
    }

    // ---- the conversation ----

    /** The last hello test's reply: the words, or a reason prefixed with "!". */
    private String lastHello = "";

    /**
     * Which of the server's models to use, settled by asking it to say hello. One server often holds several, and a
     * llama-swap or Ollama box lists its embedding model beside the chat model in alphabetical order, so "embed" came
     * first and used to be the default: Enter saved a model that cannot answer a question. The person is told what the
     * choice is, sees the models numbered with the ones that cannot chat marked, and gets the model already in the
     * settings as the default. A choice that does not answer is not kept while another is left to try. With one model,
     * or one this machine just started ({@code preset}), there is nothing to choose; a server that lists nothing is
     * asked about by name.
     */
    String settleModel(String base, String key, List<String> offeredIds, String preset) throws IOException {
        List<String> ids = offeredIds == null ? List.of() : offeredIds;
        String configured = Config.get("RESEARCHZOSHO_MODEL");
        if (preset != null || ids.size() <= 1) {
            String only = preset != null ? preset : ids.isEmpty()
                    ? ask("  Which model? (its name, as the provider writes it)", configured == null ? "" : configured)
                    : ids.get(0);
            out.print("  Asking it to say hello… "); out.flush();
            lastHello = probe.chat(base, only, key);
            out.println(lastHello.startsWith("!") ? "no: " + lastHello.substring(1) + "." : "it answered: \"" + lastHello + "\"");
            return only;
        }
        out.println("  This server has " + ids.size() + " models. Pick the one the library should think with. It has to be a chat model:");
        out.println("  one that answers questions, not one that only turns text into numbers for search.");
        int width = 0;
        for (String id : ids.subList(0, Math.min(20, ids.size()))) width = Math.max(width, id.length());
        for (int i = 0; i < Math.min(20, ids.size()); i++) {
            String id = ids.get(i);
            String note = ModelChoice.looksUnableToChat(id) ? "looks like an embedding or ranking model: it cannot chat" : id.equals(configured) ? "in your settings" : "";
            out.println(String.format("    %2d. %-" + width + "s%s", i + 1, id, note.isEmpty() ? "" : "   (" + note + ")"));
        }
        if (ids.size() > 20) out.println("    … and " + (ids.size() - 20) + " more; type a name to use one of them.");
        List<String> left = new ArrayList<>(ids);
        String firstChoice = null;
        int asked = 0;
        while (!left.isEmpty() && asked++ < ids.size() + 5) {      // the cap is for a person who keeps typing names the server does not have
            String dflt = ModelChoice.preferred(left, configured);
            String answer = ask("  Which one? (number or name)", dflt);
            String choice = answer;
            if (answer.matches("\\d{1,3}")) {
                int n = Integer.parseInt(answer);
                if (n < 1 || n > ids.size()) { out.println("  There is no number " + n + " in the list."); continue; }
                choice = ids.get(n - 1);
            }
            if (firstChoice == null) firstChoice = choice;
            out.print("  Asking " + choice + " to say hello… "); out.flush();
            lastHello = probe.chat(base, choice, key);
            if (!lastHello.startsWith("!")) { out.println("it answered: \"" + lastHello + "\""); return choice; }
            out.println("no: " + lastHello.substring(1) + ".");
            left.remove(choice);
            if (!left.isEmpty()) out.println("  " + choice + " did not answer a chat request, so it is not kept. Pick another.");
        }
        out.println("  None of them answered. Keeping " + firstChoice + " unchecked; if the model is still loading, run `researchzosho setup` again in a minute.");
        return firstChoice;
    }

    String ask(String question, String dflt) throws IOException {
        String shown = dflt == null || dflt.isEmpty() ? "" : " [" + dflt + "]";
        out.print(question + shown + " ");
        out.flush();
        if (yes) { out.println(dflt == null ? "" : dflt); return dflt == null ? "" : dflt; }
        String line = in.readLine();
        if (line == null) return dflt == null ? "" : dflt;
        line = line.strip();
        return line.isEmpty() ? (dflt == null ? "" : dflt) : line;
    }

    /** Below this much card memory, in GB, setup asks whether the heavy helpers run here: MetricX-24 alone wants about 5 GB of a card. */
    static final double CARD_WORTH_THE_NAME_GB = 6;

    /**
     * The heavy helpers on a machine with no card worth the name (0.7.4): whether they run here, on the processor, or not at all, and the
     * machine that serves them when there is one. Not asked where the answer is set already or the card is not known.
     */
    void helpersStep() throws IOException {
        double gb = acts.cardGb();
        if (gb < 0 || gb >= CARD_WORTH_THE_NAME_GB || !Config.get(Helpers.LOCAL, "").isBlank()) return;
        out.println("  This machine has " + (gb == 0 ? "no graphics card" : "a graphics card with " + Math.round(gb) + " GB") + ". The heavy helpers (MetricX-24 and LaBSE, which score a checked translation,");
        out.println("  the likeness helper, speech-to-text, an embeddings server) would run on its processor, which can take it for hours on a long translation.");
        // the machine that serves the model, asked first: a helpers server there is used without a question
        String cand = Helpers.candidate();
        Helpers.Look look = cand == null ? null : Helpers.found();
        if (look != null && look.state().equals(Helpers.Look.NEEDS_SECRET)) {
            out.println("  " + HelpersCli.needsSecretSaid(look.base()));
            String secret = ask("  Its secret? (or leave blank)", "");
            if (!secret.isBlank()) { Config.set(Helpers.SECRET_NAME, secret.strip()); Helpers.forget(); look = Helpers.found(); }
            if (look != null && look.state().equals(Helpers.Look.NEEDS_SECRET) && !secret.isBlank()) out.println("  It refuses that secret; researchzosho settings set helpers_secret <the secret> sets the right one later.");
        }
        if (look != null && look.state().equals(Helpers.Look.FOUND)) {
            Config.set(Helpers.LOCAL, "off");
            out.println("  The machine that serves your model serves the heavy helpers too (" + look.base() + "): they are used from there, and none runs here (local_helpers off).");
            out.println();
            return;
        }
        boolean here = yesNo("  Run them on this machine anyway?", false);
        Config.set(Helpers.LOCAL, here ? "on" : "off");
        if (here) { out.println("  They run here. researchzosho settings set local_helpers off stops that later."); out.println(); return; }
        // the model's machine has none: setting them up there is offered, over ssh with the person's keys, and done only on a yes
        if (look != null && look.state().equals(Helpers.Look.NOTHING)) {
            String host = Helpers.hostOf(cand);
            out.println("  (There: what is missing of MetricX-24, LaBSE and the likeness helper, about 15 GB at most, served with a secret on port " + Helpers.PORT + " by a user service; ResearchZosho itself first when it is not there.)");
            if (yesNo("  Your model is served from " + host + ". Set the heavy helpers up there too, over ssh?", false)) {
                int rc = acts.installHelpersOn(host, out);
                if (rc != 0) out.println("  They were not set up there. researchzosho helpers install --on " + host + " tries again; researchzosho settings set helpers <address> names another machine.");
                out.println();
                return;
            }
        }
        String at = ask("  A machine that serves them? (the address researchzosho helpers serve printed there, such as http://homebox:" + Helpers.PORT + "; or leave blank)", "");
        if (at.isBlank()) { out.println("  None of them runs here; the work says what it went without. researchzosho settings set helpers <address> names a machine later."); out.println(); return; }
        at = at.strip();
        if (!at.matches("(?i)https?://.+")) at = "http://" + at;   // typed as homebox:8217: the address it means
        Config.set(Helpers.HELPERS, at);
        String secret = ask("  Its secret (the one it serves with; or leave blank)", "");
        if (!secret.isBlank()) Config.set(Helpers.SECRET_NAME, secret.strip());
        Helpers.forget();
        var serves = Helpers.SERVES.apply(Helpers.base() == null ? at : Helpers.base());
        out.println(serves == null || serves.isEmpty() ? "  It does not answer now (or refused the secret); the work says so when it needs one. researchzosho helpers says how it stands."
                : "  It serves " + String.join(", ", new TreeSet<>(serves.keySet())) + "; none of them runs here.");
        out.println();
    }

    /** The fallback of the embeddings step: an address the person has, or words only. */
    private void askEmbedAddress(String key) throws IOException {
        String typed = ask("  An embeddings server lets search work by meaning, not just by words. Address? (or leave blank for words only)", "");
        if (!typed.isBlank() && probe.embeds(typed, key)) { Config.set("RESEARCHZOSHO_EMBED", typed); out.println("  Search by meaning is on."); }
        else { Config.set("RESEARCHZOSHO_EMBED", "off"); out.println("  Search is by words. `researchzosho embed start` starts a server with Docker later, or run setup again with an address."); }
    }

    boolean yesNo(String question, boolean dflt) throws IOException {
        String a = ask(question, dflt ? "Y/n" : "y/N");
        if (a.equals("Y/n")) return true;
        if (a.equals("y/N")) return false;
        a = a.toLowerCase(Locale.ROOT);
        return a.startsWith("y") || a.equals("yes") ? true : a.startsWith("n") ? false : dflt;
    }

    static boolean local(String base) {
        try { String h = URI.create(base).getHost(); return h == null || h.equals("localhost") || h.equals("127.0.0.1") || h.equals("::1") || h.endsWith(".local"); }
        catch (Exception e) { return false; }
    }

    /** Run the whole thing. Returns the exit code. */
    public int run(int port, boolean offerService, boolean offerClaude) throws Exception {
        out.println("ResearchZosho setup. A few questions; press Enter to take the answer in brackets.");
        out.println();

        // 1. the library folder
        String currentLib = Config.get("RESEARCHZOSHO_LIBRARY");
        String dfltLib = currentLib != null && !currentLib.isBlank() ? currentLib : Path.of(System.getProperty("user.home"), "researchzosho-library").toString();
        String lib = ask("Where should the library live?", dfltLib);
        Path libPath = Path.of(lib.replaceFirst("^~", System.getProperty("user.home"))).toAbsolutePath().normalize();
        Config.set("RESEARCHZOSHO_LIBRARY", libPath.toString());
        LibraryStore store = new LibraryStore(libPath);
        if (Files.isDirectory(store.root().resolve("catalog"))) {   // through the library's own root
            out.println("  Using the library already at " + libPath + ".");
        } else {
            store.init();
            out.println("  Made a new library at " + libPath + ".");
        }
        String currentName = store.identity().name();
        String name = ask("  What is this library called? (shown on its pages and to programs)", currentName);
        if (!name.strip().equals(currentName)) { store.setName(name); out.println("  Named " + name.strip() + "."); }
        out.println();

        // 2. the model
        String key = Config.get("RESEARCHZOSHO_API_KEY");
        String base = null, model = null;
        List<String> offered = null;       // the chosen server's models; which one is settled below, by asking it
        String configured = Config.get("RESEARCHZOSHO_DRIVE");
        List<String> tried = new ArrayList<>();
        if (configured != null && !configured.isBlank()) tried.add(configured);
        for (String p : LOCAL_PORTS) tried.add("http://localhost:" + p);
        for (String cand : tried) {
            List<String> ids = probe.models(cand, local(cand) ? null : key);
            if (ids == null) continue;
            out.println("  Found a model server at " + cand + (ids.isEmpty() ? "." : " offering " + String.join(", ", ids.subList(0, Math.min(5, ids.size()))) + (ids.size() > 5 ? ", …" : "") + "."));
            if (yesNo("  Use it?", true)) {
                base = cand;
                offered = ids;
            }
            break;
        }
        if (base == null) {
            out.println("  No model server was found on the usual local ports.");
            out.println("  A local server (llama.cpp, Ollama, LM Studio) or a hosted API that speaks the OpenAI chat API");
            out.println("  (OpenAI, DeepSeek, Gemini, OpenRouter…) both work. A hosted API needs its key.");
            for (String line : Models.describeThisMachine().split("\n")) out.println("  " + line);   // the measured choice for this card
            // this machine can serve it on demand: the model comes up when a run needs it and goes away after (ModelServer)
            String offer = acts.modelOffer();
            if (offer != null && yesNo("  " + offer + " Set it up?", true)) {
                String r = acts.modelServe(out);
                if (r.startsWith("!")) out.println("  not set up: " + r.substring(1));
                else { base = ModelServer.URL; model = r; }
            }
            String typed = base != null ? "" : ask("  Where is your model server? (an address such as http://localhost:11434; or type anthropic, openrouter, openai, gemini, nebius or huggingface for a hosted model; or leave blank)", "");
            if (typed.strip().equalsIgnoreCase("anthropic") || typed.strip().equalsIgnoreCase("claude")) { typed = Anthropic.BASE; out.println("  Claude through Anthropic's API (a key from platform.claude.com; a research run costs about $1.50 on Sonnet with caching)."); if (model == null || model.isBlank()) model = "claude-sonnet-5-5"; }
            else if (typed.strip().equalsIgnoreCase("openrouter")) { typed = "https://openrouter.ai/api/v1"; out.println("  OpenRouter (a key from openrouter.ai; one key, many models — pick a model id from openrouter.ai/models that supports tool calling)."); }
            else if (typed.strip().equalsIgnoreCase("openai")) { typed = OpenAI.BASE; out.println("  OpenAI through its Responses API (a key from platform.openai.com; a model such as gpt-6.1-sol, or gpt-6-luna for a cheap one)."); if (model == null || model.isBlank()) model = "gpt-6.1-sol"; }
            else if (typed.strip().equalsIgnoreCase("nebius")) { typed = "https://api.tokenfactory.nebius.com/v1"; out.println("  Nebius Token Factory (a key from tokenfactory.nebius.com; open models such as deepseek-ai/DeepSeek-V4.1-Flash, hosted in the EU)."); }
            else if (typed.strip().equalsIgnoreCase("huggingface") || typed.strip().equalsIgnoreCase("hf")) { typed = "https://router.huggingface.co/v1"; out.println("  Hugging Face Inference Providers (a fine-grained token with the Inference Providers permission; a model id such as deepseek-ai/DeepSeek-V4.1-Flash, with :cheapest or :fastest on the end to pick the provider)."); }
            else if (typed.strip().equalsIgnoreCase("gemini") || typed.strip().equalsIgnoreCase("google")) { typed = "https://generativelanguage.googleapis.com/v1beta/openai"; out.println("  Gemini through its OpenAI-style address (a key from AI Studio; a model such as gemini-3.8-flash)."); if (model == null || model.isBlank()) model = "gemini-3.8-flash"; }
            if (!typed.isBlank()) {
                base = typed;
                if (!local(base) && (key == null || key.isBlank())) {
                    String k = ask("  Does it need a key? (paste it, or leave blank)", "");
                    if (!k.isBlank()) key = k;
                }
                offered = probe.models(base, key);
            }
        }
        if (base != null) {
            model = settleModel(base, key, offered, model);
            for (int attempt = 1; lastHello.startsWith("!"); attempt++) {
                if (lastHello.startsWith("!the server answered")) { out.println("  (the address is right; keep it, and check the model name or the server's settings)"); break; }
                if (attempt == 3 || !yesNo("  Try a different address?", true)) break;
                base = ask("  Address:", base);
                if (!local(base) && (key == null || key.isBlank())) { String k = ask("  Key (or leave blank):", ""); if (!k.isBlank()) key = k; }
                List<String> there = probe.models(base, key);
                // a server that lists nothing keeps the model already named (the one this machine just set up, or the one typed)
                model = settleModel(base, key, there, there == null || there.isEmpty() ? model : null);
            }
            Config.set("RESEARCHZOSHO_DRIVE", base);
            ModelSlots.Plan plan = probe.slots(base, Config.get("RESEARCHZOSHO_MODEL", "local-model"));
            out.println("  Research: " + plan.describe() + ". The settings job.workers and research.workers change that.");
            if (model != null && !model.isBlank()) Config.set("RESEARCHZOSHO_MODEL", model);
            if (key != null && !key.isBlank()) Config.set("RESEARCHZOSHO_API_KEY", key);
        } else {
            out.println("  Fine. Asking what the library holds works without a model; research runs wait for one.");
            out.println("  When you have one: researchzosho setup, or put RESEARCHZOSHO_DRIVE in " + Config.userConfigPath());
        }
        out.println();

        // 3. web search, in the order that serves the person best: the Brave Search API (best results, a key,
        //    no install) first; then SearXNG (free, private: one already running, or started through Docker);
        //    then the built-in fallback, which needs nothing and is the weakest. A run never comes back
        //    empty for want of a search backend without the wizard having said so.
        if (WebSearchTool.googleConfigured()) out.println("  Web search: Google, through the " + (Config.get(WebSearchTool.SERPER_KEY) != null && !Config.get(WebSearchTool.SERPER_KEY).isBlank() ? "Serper" : "SerpApi") + " key you have; it is paid per search, so a Brave key or SearXNG is read when it stops answering.");
        String braveKey = Config.get("RESEARCHZOSHO_BRAVE_KEY");
        boolean haveBrave = braveKey != null && !braveKey.isBlank() && probe.brave(braveKey);
        if (haveBrave) out.println("  Web search: the Brave Search API key you have works.");
        else {
            out.println("  Research runs search the web. The Brave Search API gives the best results and has a free plan");
            out.println("  (https://brave.com/search/api/).");
            String typed = ask("  Paste a Brave API key, or press Enter to skip", "");
            if (!typed.isBlank()) {
                if (probe.brave(typed)) { Config.set("RESEARCHZOSHO_BRAVE_KEY", typed); haveBrave = true; out.println("  Web search: Brave."); }
                else out.println("  Brave did not accept that key.");
            }
        }
        // podcasts: Apple's search needs no key; the Podcast Index (the open directory, search by person) wants a free key and secret
        String piKey = Config.get("RESEARCHZOSHO_PODCASTINDEX_KEY"), piSecret = Config.get("RESEARCHZOSHO_PODCASTINDEX_SECRET");
        if (piKey != null && !piKey.isBlank() && piSecret != null && !piSecret.isBlank()) out.println("  Podcasts: the Podcast Index key is set.");
        else {
            out.println("  Podcasts are searched through Apple's directory with no key. The Podcast Index adds the open directory and search");
            out.println("  by person; its key is free: https://api.podcastindex.org/signup gives a key and a secret by email.");
            String k = ask("  Paste a Podcast Index key, or press Enter to skip", "");
            if (!k.isBlank()) {
                String sec = ask("  And its secret", "");
                if (sec.isBlank()) out.println("  Both are needed; researchzosho settings set podcastindex_secret … adds the secret later.");
                Config.set("RESEARCHZOSHO_PODCASTINDEX_KEY", k.strip());
                if (!sec.isBlank()) { Config.set("RESEARCHZOSHO_PODCASTINDEX_SECRET", sec.strip()); out.println("  Podcasts: the Podcast Index."); }
            }
        }
        // shopping research is for the country the person buys in: its shops, currency and recall notices
        String market = Config.get(Settings.MARKET);
        if (market == null || market.isBlank()) {
            String dflt = Locale.getDefault().getCountry(); if (dflt == null || !dflt.matches("^[A-Z]{2}$")) dflt = "US";
            out.println("  Shopping research uses the shops, the currency and the recall notices of the country you buy in.");
            String m = ask("  Which country? (two letters)", dflt);
            String chosen = m.isBlank() ? dflt : m.strip();
            if (Settings.refuse(Settings.named("market"), chosen).isEmpty()) { Settings.set(Settings.named("market"), chosen); out.println("  Shopping: " + chosen.toUpperCase(Locale.ROOT) + "."); }
            else out.println("  That is not a country code; researchzosho settings set market JP sets it later.");
        }
        String searx = Config.get("RESEARCHZOSHO_SEARXNG");
        String searxAt = searx != null && !searx.isBlank() ? searx : "http://localhost:" + Searx.DEFAULT_PORT;
        boolean haveSearx = probe.searxng(searxAt);
        if (haveSearx) { out.println("  SearXNG answers at " + searxAt + (haveBrave ? ": the fallback behind Brave." : ": web search goes through it.")); Config.set("RESEARCHZOSHO_SEARXNG", searxAt); }
        else if (acts.haveDocker() && yesNo(haveBrave ? "  Also start SearXNG with Docker, as the fallback? (free, and your searches stay on this machine)"
                                                    : "  Start SearXNG with Docker? (free, and your searches stay on this machine)", !haveBrave)) {
            out.print("  Starting SearXNG… "); out.flush();
            String r = acts.startSearxng(Searx.DEFAULT_PORT);
            if (r.startsWith("!")) out.println("no: " + r.substring(1));
            else { haveSearx = true; Config.set("RESEARCHZOSHO_SEARXNG", r); out.println("it answers at " + r + "."); }
        }
        if (!haveBrave && !haveSearx) {
            out.println("  Web search will use the built-in fallback: Wikipedia plus the papers in Crossref and OpenAlex, no key");
            out.println("  and no install. It finds reference pages and the literature, not the whole web; a Brave key or SearXNG");
            out.println("  does that. Run setup again when you have one. RESEARCHZOSHO_FALLBACK_SEARCH=off turns the fallback off.");
        }
        out.println();

        // 3b. the heavy helpers, asked on a machine with no card worth the name: a laptop runs none of them, and one that serves them is named
        helpersStep();

        // 4. embeddings
        String embed = Config.get("RESEARCHZOSHO_EMBED");
        String servedEmbed = Helpers.address(Helpers.Helper.EMBED);
        boolean haveEmbed = embed != null && !embed.isBlank() && !embed.equalsIgnoreCase("off") && probe.embeds(embed, key);
        if (!haveEmbed && base != null && probe.embeds(base, key)) { embed = base; haveEmbed = true; }
        if (!haveEmbed && servedEmbed != null) {
            out.println("  Search by meaning is on: embeddings from the machine that serves the helpers, " + servedEmbed + ".");
        } else if (!haveEmbed && !Helpers.localAllowed()) {
            askEmbedAddress(key);   // this machine starts none: an address the person has, or words only
        } else if (haveEmbed) {
            out.println("  Search by meaning is on: embeddings at " + embed + ".");
            Config.set("RESEARCHZOSHO_EMBED", embed);
        } else {
            // one already started this way answers on its port; else Docker can start one; else an address, or words only
            String own = Embed.address();
            if (probe.embeds(own, key)) {
                Config.set("RESEARCHZOSHO_EMBED", own); out.println("  Search by meaning is on: the embeddings server started with Docker answers at " + own + ".");
            } else if (acts.haveDocker() && acts.embedGpu() && yesNo("  Start an embeddings server with Docker on your GPU, so search works by meaning as well as by words? (the model downloads once, about 1.2 GB)", true)) {
                out.print("  Starting it… "); out.flush();
                String r = acts.startEmbed(Embed.DEFAULT_PORT);
                if (r.startsWith("!")) { out.println("no: " + r.substring(1)); askEmbedAddress(key); }
                else { Config.set("RESEARCHZOSHO_EMBED", r); out.println("it answers at " + r + ". Search by meaning is on."); }
            } else {
                askEmbedAddress(key);
            }
        }
        out.println();

        // 4b. the translation's scorers, both, where the disk allows; the sizes said first
        String missing = acts.offerScorers() && TranslationScores.setupAllowed() && Helpers.localAllowed() ? TranslationScores.missingSaid() : "";
        if (!missing.isEmpty()) {
            long free = TranslationScores.freeBytes();
            if (free >= 0 && free < TranslationScores.NEEDS_BYTES) {
                out.println("  A checked translation scores every line with LaBSE and MetricX-24; " + missing + " not set up: the disk has " + (free >> 30) + " GB free and they take about "
                        + (TranslationScores.NEEDS_BYTES >> 30) + " GB. researchzosho translate scorers install sets them up later; RESEARCHZOSHO_SCORERS=off leaves them out.");
            } else if (yesNo("  A checked translation scores every line with LaBSE and MetricX-24. Set up " + missing + " now?", true)) {
                out.println("  Setting them up; this takes minutes.");
                String r = acts.installScorers(out);
                out.println("  " + (r.equals("ready") ? "Both scorers are ready." : r + ". researchzosho translate scorers status says where they stand; researchzosho translate scorers install tries again."));
            } else {
                out.println("  Left for later: researchzosho translate scorers install, or RESEARCHZOSHO_SCORERS=off to leave them out. The daemon sets them up itself when it starts, unless that is off.");
            }
            out.println();
        }

        // 5. the service
        boolean serviceInstalled = false;
        if (offerService && yesNo("Run it as a service that starts when you log in? (needed for research runs and for other programs)", true)) {
            int rc = acts.installService(port, out);
            serviceInstalled = rc == 0;
            out.println(serviceInstalled ? "  The service is on, at http://127.0.0.1:" + port + "." : "  The service did not install (see above). You can try again with: researchzosho service install");
            out.println();
        }

        // 6. Programs that use the library. Claude Code, Codex and Gemini CLI can each be registered from the command
        //    line, so when one is installed the wizard offers to do that. Every other program gets the lines it needs, printed.
        boolean anyDone = false;
        if (offerClaude) for (Host h : HOSTS) {
            if (!acts.have(h.command()) || !yesNo(h.name() + " is installed. Connect it to the library?", true)) continue;
            String who = System.getProperty("user.name", "me");
            // one identity per machine, person and program — setup run three times listed one person's Claude Code three times
            // writers, each with a token (a second test box, 2026-09-11); the same line is rewritten, its token reissued
            String did = Patrons.localDid(h.command(), who);
            for (Patrons.Entry e : Patrons.load(store).listed()) if (e.name().equals(who + " (" + h.name() + ")") && e.did().startsWith("did:key:local-" + h.command() + "-")) { did = e.did(); break; }
            Patrons.set(store, did, who + " (" + h.name() + ")", Patrons.Level.write);
            List<String> args = new ArrayList<>();
            String url = "http://127.0.0.1:" + port + "/rpc";
            boolean http = serviceInstalled && !h.command().equals("codex");   // codex keeps its tokens in environment variables: stdio is simpler
            String token = http ? Patrons.issueToken(store, did) : null;
            switch (h.command()) {
                case "claude" -> { args.addAll(List.of("mcp", "add", "--scope", "user")); if (http) args.addAll(List.of("--transport", "http", "librarian", url, "--header", "Authorization: Bearer " + token)); else args.addAll(List.of("librarian", "--", acts.launcher(), "mcp")); }
                case "codex" -> args.addAll(List.of("mcp", "add", "librarian", "--", acts.launcher(), "mcp"));
                case "gemini" -> { args.addAll(List.of("mcp", "add", "-s", "user")); if (http) args.addAll(List.of("-t", "http", "librarian", url, "-H", "Authorization: Bearer " + token)); else args.addAll(List.of("librarian", acts.launcher(), "mcp")); }
                default -> { }
            }
            String r = acts.register(h.command(), args);
            out.println(r.startsWith("!") ? "  Could not connect " + h.name() + ": " + r.substring(1) : "  " + h.name() + " is connected: every session can use the library.");
            anyDone = true;
            out.println();
        }
        boolean claudeDone = anyDone;
        if (offerClaude) {
            out.println("  Other programs. Any program that speaks MCP can use the library" + (claudeDone ? " the same way" : "") + ":");
            out.println("    over stdio:  command \"" + acts.launcher() + "\" with the argument \"mcp\"");
            out.println("    as JSON:     {\"mcpServers\": {\"librarian\": {\"command\": \"" + acts.launcher().replace("\\", "\\\\") + "\", \"args\": [\"mcp\"]}}}");
            if (serviceInstalled) out.println("    over HTTP:   http://127.0.0.1:" + port + "/rpc with a token from: researchzosho reader token <did>");
            out.println("  The web pages need no program: http://127.0.0.1:" + port + "/ once the service runs. codezaiku chat connects to the service (codezaiku install researchzosho sets it up).");
            out.println();
        }

        // 7. the first document and the first answer
        String doc = ask("Add a document now? (a file path, or leave blank)", "");
        if (!doc.isBlank()) {
            Path d = Path.of(doc.replaceFirst("^~", System.getProperty("user.home")));
            if (!Files.exists(d)) out.println("  There is no file at " + d + ".");
            else {
                int rc = LibrarianCli.add(store, new String[]{"researchzosho", "add", d.toString()});
                if (rc == 0) {
                    out.println("  Shelved " + d.getFileName() + ".");
                    String q = ask("  Ask a question about it? (or leave blank)", "");
                    if (!q.isBlank()) {
                        out.println();
                        out.println(LibraryPush.answerPackage(q, 6).stripTrailing());
                    }
                }
            }
            out.println();
        }

        out.println("Done. Your settings are in " + Config.userConfigPath() + "; run setup again any time to change one.");
        out.println("Updates: " + Updater.modeLine() + ".");   // the default is auto (2026-12-16): said where the person sets things up
        if (Updater.tellDue()) Updater.told("setup");
        out.println("Next:  researchzosho ask \"…\"        what the library holds");
        out.println("       researchzosho add <file>      shelve a document, or a folder with --collection");
        out.println("       researchzosho status           what is there, and what is waiting for you");
        out.println("       researchzosho video install    read YouTube too (channels, what is said in a video and when); needs Docker");
        out.println("       researchzosho share            reach the library from outside your home (Tailscale, or a Cloudflare tunnel); it installs what it needs, asking first");
        return 0;
    }
}
