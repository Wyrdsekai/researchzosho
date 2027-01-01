package org.researchzosho.librarian;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * The chat's own commands, one path for both fronts, the terminal and the Chat page: a line that begins with "/" is read here before the
 * model sees anything, and a plain line is offered to the field that holds the conversation (an interview in progress). The reply is the
 * library's, never the model's. What differs between the fronts is behind {@link Front}: which conversation is open, how a fresh or an
 * earlier one is made the current one, and whether the front sits at the library's own computer, where {@code /share} may install a
 * program after asking. Until 2026-11-07 the terminal took {@code /new}, {@code /runs}, {@code /sessions}, {@code /resume} and {@code /share}
 * and the page did not; the page took {@code /sources} and every field's command ({@code /patents}, {@code /video}) and the terminal
 * refused them as "not a command".
 */
final class ChatCommands {
    private ChatCommands() { }

    private static final ObjectMapper M = new ObjectMapper();

    /** The library's own words, in the person's language ({@link Chrome}). */
    private static String t(String en, Object... args) { return Chrome.now().t(en, args); }

    /** What a front does that the shared path cannot. */
    interface Front {
        /** The conversation the line was said in. */
        Librarian.Session session();
        /** A fresh conversation opened and made the current one; what waited in the old one is left as the person left it. Its id. */
        String open() throws IOException;
        /** An earlier conversation made the current one; null when none of this person's has the id. */
        Librarian.Session resume(String id) throws IOException;
        /** The chat's model changed: {@code entry} the named one, or null for best judgement. The terminal swaps its drive; the page keeps the name with the conversation. */
        default void modelChanged(ModelEntries.Entry entry) { }
        /** Whether the front sits at the library's own computer, where {@code /share} may fetch and install after asking on the screen. */
        default boolean atTheTerminal() { return false; }
        /** A line or two the front adds to {@code /help}: the terminal's keys. */
        default String helpExtra() { return ""; }
    }

    /**
     * The answer to a line of the chat that the library answers itself, or null when the line is the model's. {@code chat} names the
     * conversation for the fields ("terminal", or "web:" and the page's session id); {@code waiting}: the library waits for the person's
     * answer to its own question, so a plain line is that answer, never a field's.
     */
    /**
     * A held-back entry /read showed the person this turn ({@link HeldBack}): its number, what its run let in, and the line the conversation
     * keeps in its place; null when the turn showed none. Taken once by whatever keeps the turn ({@link Pages#chatReplied}).
     */
    private static final ThreadLocal<ObjectNode> HELD = new ThreadLocal<>();
    static ObjectNode takeHeld() { ObjectNode h = HELD.get(); HELD.remove(); return h; }

    /**
     * {@code a} read as /read reads it: a call that lets nothing in, as before; an entry it is not given is shown to the person when they are
     * the one asking ({@link HeldBack#direct}), and noted for the conversation to keep one line in its place. Anyone else is refused as before.
     */
    private static ObjectNode readFor(LibraryStore store, LibraryProtocol p, Patrons.Patron patron, ObjectNode a, boolean page) throws IOException {
        try { return page ? p.read(a) : p.get(a); }
        catch (ProtocolError refused) {
            if (store == null || !HeldBack.direct(patron)) throw refused;
            ObjectNode r;
            try { r = page ? p.read(a, HeldBack.person(store)) : p.get(a, HeldBack.person(store)); } catch (ProtocolError none) { throw refused; }
            String id = page ? r.path("raw_id").asText(a.path("locator").asText("")) : (r.path("entry").isObject() ? r.path("entry") : r).path("id").asText(a.path("id").asText(""));
            String number = HeldBack.numberOf(id);
            ObjectNode held = M.createObjectNode().put("number", number);
            var cats = held.putArray("let_in"); for (String c : HeldBack.categoriesOf(store, List.of(id))) cats.add(c);
            List<String> said = new ArrayList<>(); for (var c : cats) said.add(c.asText());
            held.put("line", HeldBack.chatNote(number, said));
            HELD.set(held);
            return r;
        }
    }

    /** {@code shown} as /read gives it: a held-back entry under the line that says the chat's model does not see it; anything else as it is. */
    private static String heldFirst(String shown) { return HELD.get() == null ? shown : t(HELD_SHOWN) + "\n\n" + shown; }

    /** What the person reads above a held-back entry the chat shows them. */
    static final String HELD_SHOWN = "This is held back: you see it here, and the chat's model does not.";

    static String reply(LibraryStore store, Patrons.Patron patron, String chat, String line, boolean waiting, Front front) throws IOException {
        HELD.remove();   // what an earlier turn of this thread showed is not this one's
        String words = line == null ? "" : line.strip();
        if (words.isEmpty()) return null;
        String first = words.split("\\s+", 2)[0], rest = words.length() > first.length() ? words.substring(first.length()).strip() : "";
        if (QuickTurn.command(first)) return null;   // /quick and /check: the library's own turn in the conversation, kept there (QuickTurn)
        switch (first) {
            case "/help" -> { return rest.isEmpty() ? help(store, front) : Help.lookup(store, rest, Chrome.now()); }
            case "/new" -> { String id = front.open(); return t("A fresh conversation, {0}.", id); }
            case "/sessions" -> { return sessions(store, patron, front.session()); }
            case "/resume" -> {
                if (rest.isEmpty()) return t("Say which conversation: /resume and its id. /sessions lists them.");
                Librarian.Session s = front.resume(rest);
                return s == null ? t("No conversation of yours has the id {0}. /sessions lists them.", rest) : t("Continuing {0}: {1}", s.id, s.title());
            }
            case "/delete" -> { return delete(store, patron, rest, front); }
            case "/runs" -> { return runs(store, patron, front.session()); }
            case "/model" -> { return model(store, patron, front.session(), rest, front); }
            case "/share" -> { return share(store, patron, rest, front); }
            case "/interview" -> { return Interview.questions(store, rest); }
            case "/suggest" -> { return Suggestions.text(Suggestions.refresh(store, null), Suggestions.all(store)); }
            case "/sources" -> { return SourcesPage.chat(store, patron, words, "/sources"); }
            case "/go" -> { return rest.isEmpty() ? t(GO_USAGE) : null; }   // /go and a request is the model's turn, with the person's go-ahead (GoAhead); alone, how it is used
            default -> { }
        }
        if (words.startsWith("/")) { String r = more(store, patron, first, rest); if (r != null) return r; }
        // a field's own command (/family, /career, /home, /patents, /video), or a plain line for the field that holds this conversation
        boolean command = words.startsWith("/");
        if (command || !waiting) {
            for (Profile p : Fields.enabled(store)) {
                String r = p.chatReply(store, patron, chat, words);
                if (r != null) return ChatCapture.unindent(r);
            }
        }
        if (command) return t("That is not one of the chat's commands. /help lists them.");
        return null;
    }

    /** What {@code /go} alone answers. */
    static final String GO_USAGE = "Type /go and what you want done, for example: /go research why the ferry closed. What the model starts or saves for it is done without the library's question, and the reply says what was done and how to undo it.";

    /** {@code /help}: what the library answers itself, and each field's own commands; the front's own lines last. */
    static String help(LibraryStore store, Front front) {
        StringBuilder b = new StringBuilder(t("Ask anything about what the library holds; it answers from its shelves, with the sources. These commands the library answers itself:")).append("\n");
        b.append("- ").append(t("/help and some words, to look them up in the program's own documentation; the Help page does the same")).append("\n");
        b.append("- ").append(t("/new, a fresh conversation; /sessions, the earlier ones; /resume and an id, to continue one")).append("\n");
        b.append("- ").append(t("/delete, to delete this conversation, or /delete and an id for another of yours: it says first what goes, and the same with --yes deletes it")).append("\n");
        b.append("- ").append(t("/runs, the research runs this conversation follows")).append("\n");
        b.append("- ").append(t("/reports, every report, newest first; /reports and words, the reports that hold them, each with the passage that matches; --since and a day (2026-11-20, or 7 days) keeps the newer ones")).append("\n");
        b.append("- ").append(t("/quick and a question, for a quick answer from the web, each statement checked against the page it cites; the Quick answer box beside Send does the same")).append("\n");
        b.append("- ").append(t("/check with a draft attached or pasted after it, to check each of its statements against the page it cites; the Check this draft button beside Send does the same")).append("\n");
        b.append("- ").append(t("/go and a request, to have what the model starts or saves for it done without the library's question; \"just go\", \"execute now\" or \"no confirmation needed\" as the first or the last sentence of a message does the same, for that message only")).append("\n");
        b.append("- ").append(t("/model, to see the models this chat can talk to; /model <name> switches this chat; /model lookup [local|gguf|<host>|<url>] [query], /model use, /model add, /model key, /model test, /model remove, /model install, /model status, /model stop, /model uninstall, /model prune")).append("\n");
        b.append("- ").append(t("/interview and a name, to have the library ask you what it does not know about someone")).append("\n");
        b.append("- ").append(t("/suggest, for what the library suggests you do next")).append("\n");
        b.append("- ").append(t("\"translate this file into Japanese\" with a file attached, or naming a document on the shelves; \"checked\" in the words for the checked tier; \"using deepseek\" or \"translated by kimi\" names the translator and \"checked by kimi\" or \"have kimi k3 do a thorough check\" the reader, by an entry's name or its model; \"checked by the strongest other model\" lets the library choose; without a word the chat's /model translates; \"with the notes at the end\" numbers what the checks still doubt and lists it at the end of the document, \"no notes\" keeps it to the note beside the translation; \"always render Acme Corp as アクメ社 in Japanese\" for the glossary")).append("\n");
        b.append("- ").append(t("/sources, the places the library mines; /sources add, remove, restore or show one")).append("\n");
        b.append("- ").append(t("/share, the library reached from outside your home: status, off, --tailscale, --tailnet, --cloudflare")).append("\n");
        b.append("- ").append(t("/explain <id or a term> [--beginner|--familiar|--written]; /perspectives <question>; /established <claim>; /read <id or address> [--in <language>] [--find <words>]")).append("\n");
        b.append("- ").append(t("/subjects [proposed | accept <n…> | drop <n…>]; /serials [add|remove|park|unpark|every]; /export <id or subject> [--pdf|--docx|--md]; /remove <id> [--yes]")).append("\n");
        b.append("- ").append(t("/story <subject>; /forecasts [<subject>]; /forecast <P-…> happened|did-not|void; /dna; /prefs; /react like|dislike|seen|own <title>")).append("\n");
        b.append("- ").append(t("for the keeper: /mcp, /readers, /invite <name>, /keys, /crews tonight|now, /tonight, /spend, /update")).append("\n");
        for (Profile p : Fields.enabled(store)) if (!p.chatCommandHelp().isBlank()) b.append("- ").append(t(p.chatCommandHelp().strip())).append('\n');   // a field's own line, in the person's language
        b.append("- ").append(t("/quit leaves the terminal chat; the page is left by closing it")).append("\n");
        b.append(t("Say \"find out …\" to start a research run; \"yes\" accepts what the Librarian offers. When it asks a question ending in {0}, y or yes says yes; Enter or anything else says no.", ChatWords.hint(Chrome.now().code)));
        String extra = front == null ? "" : front.helpExtra();
        if (!extra.isBlank()) b.append('\n').append(extra.strip());
        return b.toString().strip();
    }

    /** {@code /sessions}: this person's conversations, newest first, the open one marked. */
    static String sessions(LibraryStore store, Patrons.Patron patron, Librarian.Session current) throws IOException {
        List<String> ids = Librarian.Session.list(store, patron);
        if (ids.isEmpty()) return t("No conversations yet.");
        StringBuilder b = new StringBuilder(t("Your conversations, newest first; /resume and an id continues one:"));
        int n = 0;
        for (String id : ids) {
            if (n++ >= 40) { b.append('\n').append(t("and {0} earlier", ids.size() - 40)); break; }
            Librarian.Session s = Librarian.Session.resume(store, id, patron);
            b.append('\n').append(id).append("  ").append(s == null ? "" : s.title()).append(current != null && id.equals(current.id) ? "  " + t("(this one)") : "");
        }
        return b.toString();
    }

    /**
     * {@code /delete [id] [--yes]}: one of this person's conversations, this one when no id is said, a unique start of an id as /resume takes
     * it. Without --yes it says what deleting means and the line that does it; with --yes it is deleted ({@link Librarian.Session#delete}).
     * When it is the one the person is in, a fresh one is opened, as /new opens one, and the front goes there.
     */
    static String delete(LibraryStore store, Patrons.Patron patron, String rest, Front front) throws IOException {
        List<String> words = wordsOf(rest);
        boolean yes = words.remove("--yes");
        Librarian.Session current = front.session();
        if (words.isEmpty() && (current == null || !Files.exists(current.file))) return t("This conversation has nothing in it yet, so there is nothing to delete.");
        String named = words.isEmpty() ? current.id : words.get(0);
        Librarian.Session s = Librarian.Session.resume(store, named, patron);
        if (s == null) return t("No conversation of yours has the id {0}, so nothing was deleted. /sessions lists them.", named);
        if (!yes) return t("Delete the conversation “{0}” ({1})?", s.named(), s.id) + " " + t(Librarian.DELETE_MEANS) + "\n" + t("To go ahead: {0}", "/delete " + s.id + " --yes");
        boolean here = current != null && s.id.equals(current.id);
        Librarian.Session.Deleted d = Librarian.Session.delete(store, s.id, patron);
        if (d.outcome() != Librarian.Session.Outcome.DELETED || !here) return d.said();
        return d.said() + "\n" + t("A fresh conversation, {0}.", front.open());
    }

    /** {@code /runs}: the research runs this conversation follows, each with its stage line. */
    static String runs(LibraryStore store, Patrons.Patron patron, Librarian.Session s) {
        List<String> watched = s == null ? List.of() : s.watched();
        if (watched.isEmpty()) return t("No research run is being followed in this conversation.");
        LibraryProtocol lp = new LibraryProtocol(store);
        ObjectNode patronNode = M.createObjectNode().put("did", patron.did()).put("name", patron.name()).put("runtime", patron.runtime());
        StringBuilder b = new StringBuilder();
        for (String jobId : watched) {
            ObjectNode a = M.createObjectNode().put("job_id", jobId); a.set("patron", patronNode.deepCopy());
            try { b.append(b.isEmpty() ? "" : "\n").append(RunProgress.line(RunProgress.of(lp.job(a).path("job"), System.currentTimeMillis(), RunProgress.typicalSeconds(lp, patronNode)))); }
            catch (Exception e) { b.append(b.isEmpty() ? "" : "\n").append(jobId).append(": ").append(e.getMessage()); }
        }
        return b.toString();
    }

    /** Redact any raw API key in a {@code /model key <host> <value>} command before saving it to a conversation log. */
    static String redact(String words) {
        if (words == null) return "";
        String w = words.strip();
        String[] parts = w.split("\\s+", 4);
        if (parts.length == 4 && parts[0].equalsIgnoreCase("/model") && parts[1].equalsIgnoreCase("key")) {
            String v = parts[3].strip();
            if (!v.isEmpty() && !v.equalsIgnoreCase("clear") && !v.equalsIgnoreCase("none")) {
                String end = Settings.end(v);
                return parts[0] + " " + parts[1] + " " + parts[2] + " " + (end.isEmpty() ? "***" : end);
            }
        }
        return words;
    }

    /** {@code /model}: list entries, switch this conversation ({@code /model <name|auto>}), or manage/lookup/install models (single-user keeper). */
    static String model(LibraryStore store, Patrons.Patron patron, Librarian.Session s, String rest, Front front) throws IOException {
        if (rest.isEmpty()) {
            StringBuilder b = new StringBuilder(s == null || s.model().isEmpty() ? t("The models this library can talk to:") : t("The models this library can talk to (this chat uses {0}):", s.model()));
            for (ModelEntries.Entry e : ModelEntries.all().values()) b.append("\n").append(e.line(Chrome.now()));
            return b.append("\n").append(t("/model <name> switches this chat; /model lookup shows available models; /model use changes the default; /model key <host> <key> stores a key directly; /model install sets up a local model.")).toString();
        }
        List<String> ws = wordsOf(rest);
        String sub = ws.get(0).toLowerCase(Locale.ROOT);
        boolean isSub = Set.of("lookup", "use", "add", "remove", "key", "test", "install", "status", "stop", "uninstall", "prune").contains(sub)
                && (ws.size() > 1 || ModelEntries.get(sub) == null);
        if (isSub) return modelManage(store, patron, s, sub, ws.subList(1, ws.size()), front);
        if (rest.equalsIgnoreCase(Auto.NAME)) {
            Auto.Pick pick = Auto.choose(store, Auto.Job.chat());
            if (s != null) s.model(Auto.NAME);
            front.modelChanged(null);
            return pick.why() + " — " + t("this chat uses best judgement from now on.");
        }
        ModelEntries.Entry e = ModelEntries.get(rest);
        if (e == null) e = ModelEntries.resolve(rest);   // "Kimi K3" is kimi
        if (e == null) return ModelEntries.noMatch(rest, Chrome.now());
        if (s != null) s.model(e.name());
        front.modelChanged(e);
        return t("This chat now uses {0}.", e.line(Chrome.now()));
    }

    /** Subcommands of {@code /model}: lookup, use, add, remove, key, test, install, status, stop, uninstall, prune. Runs directly without an LLM. */
    private static String modelManage(LibraryStore store, Patrons.Patron patron, Librarian.Session s, String sub, List<String> ws, Front front) throws IOException {
        if (Hosted.on(store)) return t(Hosted.MACHINE);
        LibraryProtocol p = new LibraryProtocol(store);
        ObjectNode a = args(patron);
        try {
            return switch (sub) {
                case "status" -> ModelServer.status().strip();
                case "lookup" -> {
                    a.put("op", "lookup");
                    if (!ws.isEmpty()) a.put("drive", ws.get(0));
                    if (ws.size() > 1) a.put("query", String.join(" ", ws.subList(1, ws.size())));
                    yield ModelLookup.format(p.models(a));
                }
                case "use" -> {
                    if (ws.isEmpty()) yield t("Usage: /model use <entry name>  OR  /model use <address | host | bedrock:region> [<model>] [--save <name>]");
                    a.put("op", "use");
                    String target = ws.get(0), modelArg = "", saveAs = "";
                    for (int i = 1; i < ws.size(); i++) {
                        if (ws.get(i).equals("--save") && i + 1 < ws.size()) saveAs = ws.get(++i);
                        else if (modelArg.isEmpty()) modelArg = ws.get(i);
                    }
                    boolean isDrive = target.matches("(?i)^https?://.*") || target.toLowerCase(Locale.ROOT).startsWith("bedrock") || ModelEntries.knownHost(target) != null;
                    if (isDrive) a.put("drive", target); else a.put("name", target);
                    if (!modelArg.isEmpty()) a.put("model", modelArg);
                    if (!saveAs.isEmpty()) a.put("name", saveAs);
                    ObjectNode r = p.models(a);
                    if (r.path("changed").asBoolean(false) && (s == null || s.model().isEmpty() || s.model().equals(ModelEntries.DEFAULT)))
                        front.modelChanged(ModelEntries.defaultEntry());
                    yield r.path("note").asText();
                }
                case "add" -> {
                    if (ws.size() < 3) yield t("Usage: /model add <name> <host or address> <model-id> [in/out/cache]");
                    a.put("op", "add").put("name", ws.get(0)).put("drive", ws.get(1)).put("model", ws.get(2));
                    if (ws.size() > 3) a.put("prices", ws.get(3));
                    yield p.models(a).path("note").asText();
                }
                case "remove" -> {
                    if (ws.isEmpty()) yield t("Usage: /model remove <name>");
                    yield p.models(a.put("op", "remove").put("name", ws.get(0))).path("note").asText();
                }
                case "test" -> {
                    if (ws.isEmpty()) yield t("Usage: /model test <name>");
                    yield p.models(a.put("op", "test").put("name", ws.get(0))).path("note").asText();
                }
                case "key" -> {
                    if (ws.size() < 2) yield t("Usage: /model key <host> <key>   (or /model key <host> clear to forget it; handled directly without sending the key to any model)");
                    String v = ws.get(1).equalsIgnoreCase("clear") || ws.get(1).equalsIgnoreCase("none") ? "" : ws.get(1);
                    yield p.models(a.put("op", "key").put("host", ws.get(0)).put("value", v)).path("note").asText();
                }
                case "install" -> {
                    List<String> copy = new ArrayList<>(ws);
                    boolean yes = copy.remove("--yes");
                    String file = flag(copy, "--file"), gpu = flag(copy, "--gpu"), idle = flag(copy, "--idle-minutes");
                    boolean share = copy.remove("--share");
                    a.put("op", "install");
                    if (file != null) a.put("file", file);
                    else if (copy.size() >= 2 && copy.get(0).contains("/")) { a.put("hf_repo", copy.get(0)); a.put("hf_file", copy.get(1)); }
                    else if (!copy.isEmpty()) a.put("model", copy.get(0));
                    if (gpu != null) a.put("gpu", gpu);
                    if (idle != null && idle.matches("\\d+")) a.put("idle_minutes", Integer.parseInt(idle));
                    if (share) a.put("share", true);
                    if (!yes) {
                        ModelInstall.Plan plan = ModelInstall.plan(store, a);
                        yield plan.summary() + "\n" + t("To go ahead: /model install {0} --yes", String.join(" ", ws).strip()).replaceAll("\\s+--yes", " --yes");
                    }
                    ObjectNode r = p.models(a);
                    String jid = r.path("job_id").asText("");
                    if (s != null && !jid.isEmpty()) s.watch(jid);
                    yield r.path("note").asText();
                }
                case "stop" -> p.models(a.put("op", "stop")).path("note").asText();
                case "uninstall" -> p.models(a.put("op", "uninstall").put("force", ws.contains("--force"))).path("note").asText();
                case "prune" -> p.models(a.put("op", "prune").put("yes", ws.contains("--yes"))).path("note").asText();
                default -> t("Unknown /model command.");
            };
        } catch (ProtocolError | IllegalArgumentException e) {
            return e.getMessage();
        }
    }

    /**
     * {@code /share}: the library reached from outside the house. At the terminal the command runs as {@code researchzosho share} does, asking
     * on the screen before it installs anything; from a page, status and off run, and turning the relay on is said as the command to run
     * on the library's computer, because installing a program there is the person's own step.
     */
    static String share(LibraryStore store, Patrons.Patron patron, String rest, Front front) throws IOException {
        List<String> args = rest.isEmpty() ? List.of() : Arrays.asList(rest.split("\\s+"));
        if (!front.atTheTerminal() && !Patrons.mayWrite(store, patron)) return t("Only the person who keeps this library shares it.");
        if (front.atTheTerminal()) return Share.share(store, args, System.out).text();
        if (args.isEmpty() || !(args.contains("status") || args.contains("off"))) {
            ByteArrayOutputStream quiet = new ByteArrayOutputStream();
            String status = Share.share(store, List.of("status"), new PrintStream(quiet, true, StandardCharsets.UTF_8)).text();
            return status + "\n" + t("Turning the relay on may install a program, which is a step for the library's own computer: there, say /share in the terminal chat, or run {0}.", "researchzosho share" + (rest.isEmpty() ? "" : " " + rest));
        }
        ByteArrayOutputStream steps = new ByteArrayOutputStream();
        return Share.share(store, args, new PrintStream(steps, true, StandardCharsets.UTF_8)).text();
    }

    /** The words of a command line after its first word, split on spaces; "" when there are none. */
    static List<String> wordsOf(String rest) {
        List<String> out = new ArrayList<>();
        for (String w : rest.split("\\s+")) if (!w.isBlank()) out.add(w);
        return out;
    }
    // ---- the keeper's actions and the reading actions, as slash commands: each a thin wrapper over the protocol, in sentences ----

    /** Whether the patron is the person who keeps the library: at the terminal, or on the pages while they are open to everyone. The keys, the readers and the MCP servers are theirs alone. */
    static boolean keeper(LibraryStore store, Patrons.Patron patron) { return patron.person() || (patron.web() && !WebAccess.signInRequired()); }

    static ObjectNode args(Patrons.Patron patron) { ObjectNode a = M.createObjectNode(); a.putObject("patron").put("did", patron.did()).put("name", patron.name()).put("runtime", patron.runtime()); return a; }

    /** A flag's value taken out of the words ({@code --in ja}); null when the flag is not there. */
    static String flag(List<String> words, String flag) {
        int at = words.indexOf(flag);
        if (at < 0 || at + 1 >= words.size()) { if (at >= 0) words.remove(at); return null; }
        String v = words.get(at + 1); words.remove(at + 1); words.remove(at); return v;
    }

    /**
     * {@code /reports [words] [--since <day>] [--before <day>] [--more <n>]} (0.8.5): the library's reports, newest first, or with words the
     * ones that hold them, best match first, each with the passage under its section; the command for more of them when there are more.
     */
    static String reports(LibraryProtocol p, Patrons.Patron patron, List<String> words) throws IOException {
        ObjectNode a = args(patron);
        String since = flag(words, "--since"), before = flag(words, "--before"), more = flag(words, "--more");
        if (since != null) a.put("since", since);
        if (before != null) a.put("before", before);
        if (more != null) a.put("cursor", more);
        String w = String.join(" ", words).strip();
        if (!w.isEmpty()) a.put("words", w);
        a.put("k", 15);
        ObjectNode r = p.reports(a);
        int total = r.path("total").asInt(), partly = r.path("partly_total").asInt(0);
        String note = r.path("note").asText("");   // went by words this time: search by meaning is starting
        String held = heldLine(r);   // the reports the list left out because they are held back (HeldBack)
        if (total == 0 && partly == 0 && !held.isEmpty() && w.isEmpty() && since == null && before == null) return (note.isEmpty() ? "" : note + "\n") + held;
        if (total == 0 && partly == 0) return (note.isEmpty() ? "" : note + "\n") + (w.isEmpty() && since == null && before == null ? t("No reports yet. Say “find out” and a question, and the research run writes one.") : t("No report holds these words or falls on those days."));
        StringBuilder b = new StringBuilder(total == 0 ? t("No report holds every one of these words.") : w.isEmpty() ? Chrome.now().n(total, "1 report, newest first.", "{0} reports, newest first.")
                : ReportsPage.aboutAndMentions(r.path("about_total").asInt(total), r.path("mentions_total").asInt(0), w));
        if (!r.path("offered_said").asText("").isEmpty()) b.insert(0, r.path("offered_said").asText() + "\n");   // a word only offered (0.8.5)
        if (!r.path("instead_said").asText("").isEmpty()) b.insert(0, r.path("instead_said").asText() + "\n");   // a word no entry holds: the one it searched for instead
        if (!note.isEmpty()) b.insert(0, note + "\n");
        for (JsonNode o : r.path("reports")) b.append(reportLine(o));
        if (partly > 0) {   // the reports that hold only some of the words, apart, under a line that says so
            b.append("\n").append(t("These hold only some of the words:"));
            int n = 0; for (JsonNode o : r.path("partly")) { if (n++ >= 5) break; b.append(reportLine(o)); }
        }
        if (r.hasNonNull("next_cursor")) b.append("\n").append(t("More: {0}", "/reports" + (w.isEmpty() ? "" : " " + w) + (since == null ? "" : " --since " + since) + (before == null ? "" : " --before " + before) + " --more " + r.path("next_cursor").asText()));
        b.append("\n").append(t("/read and an id opens a report; /read, the id, --find and words shows the passages of it that hold them."));
        if (!held.isEmpty()) b.append("\n").append(held);
        return b.toString();
    }

    /** The line /reports adds when reports are held back: how many, what their runs let in, and where the person opens them; "" when none. */
    static String heldLine(JsonNode r) {
        JsonNode h = r.path("held_back");
        if (!h.isObject() || h.path("reports").asInt(0) <= 0) return "";
        List<String> cats = new ArrayList<>(); for (JsonNode c : h.path("let_in")) cats.add(c.asText());
        return HeldBack.line(h.path("reports").asInt(), cats, t("{0} lists them; each opens by its id.", "researchzosho reports --held"), Chrome.now());
    }

    /** One report as a line of /reports: its day, id, question, mode, state and claims; with words the passage under its section. */
    private static String reportLine(JsonNode o) {
        StringBuilder b = new StringBuilder();
        b.append("\n- ").append(o.path("day").asText()).append(" · [").append(o.path("id").asText()).append("] ").append(Acquisitions.compress(o.path("title").asText(), 100));
        if (o.hasNonNull("field")) b.append(" · ").append(t("{0} mode", o.path("field").asText()));
        if (o.path("draft").asBoolean(false)) b.append(" · ").append(t("draft"));
        b.append(" · ").append(Chrome.now().n(o.path("claims").asInt(), "1 claim", "{0} claims"));
        if ("all but one".equals(o.path("holds").asText())) b.append(" · ").append(t("holds all but one of the words"));
        if (o.hasNonNull("passage")) b.append("\n  ").append(o.path("section").asText("").isEmpty() ? "" : o.path("section").asText() + ": ").append(o.path("passage").asText());
        return b.toString();
    }

    /** The reply to one of these commands, or null when {@code first} is none of them. */
    static String more(LibraryStore store, Patrons.Patron patron, String first, String rest) throws IOException {
        LibraryProtocol p = new LibraryProtocol(store);
        List<String> words = wordsOf(rest);
        try {
            switch (first) {
                case "/explain" -> {
                    if (words.isEmpty()) return t("Type /explain and an entry's id, or a term in quotes with --in and the id of the entry it appears in; --beginner, --familiar or --written picks the reading level.");
                    ObjectNode a = args(patron);
                    String rung = words.remove("--beginner") ? "beginner" : words.remove("--familiar") ? "familiar" : words.remove("--written") ? "written" : "beginner";
                    String in = flag(words, "--in"); boolean fresh = words.remove("--fresh");
                    String what = String.join(" ", words).replaceAll("^\"|\"$", "");
                    if (what.matches("[FIA]-\\d{4}-[a-z0-9-]+")) a.put("id", what); else { a.put("term", what); if (in != null) a.put("in", in); }
                    a.put("rung", rung); if (fresh) a.put("fresh", true);
                    ObjectNode r = p.explain(a);
                    StringBuilder b = new StringBuilder(r.path("text").asText("").strip());
                    if (b.isEmpty()) b.append(t("Nothing to show."));
                    b.append("\n\n").append(t("Based on the library: {0}.", "shelves".equals(r.path("grounding").asText()) ? t("fully") : "thin".equals(r.path("grounding").asText()) ? t("partly") : r.path("grounding").asText("")));
                    if (r.path("terms").size() > 0) { b.append(' ').append(t("Words you may meet next:")); for (JsonNode x : r.path("terms")) b.append("\n- ").append(x.path("term").asText()).append(" — ").append(x.path("gloss").asText()); }
                    return b.toString();
                }
                case "/perspectives" -> {
                    if (rest.length() < 12) return t("Type /perspectives and a question of twelve characters or more: who studies it and what each would ask.");
                    ObjectNode r = p.perspectives(args(patron).put("question", rest));
                    if (r.path("perspectives").isEmpty()) return t("No perspectives were found for that question.");
                    StringBuilder b = new StringBuilder();
                    for (JsonNode x : r.path("perspectives")) { b.append(b.isEmpty() ? "" : "\n").append(x.path("perspective").asText()).append(" — ").append(x.path("why").asText()); for (JsonNode q : x.path("questions")) b.append("\n  - ").append(q.asText()); }
                    return b.toString();
                }
                case "/established" -> {
                    if (rest.isEmpty()) return t("Type /established and a claim: whether the shelves establish it, from the entries' own states.");
                    ObjectNode r = p.established(args(patron).put("claim", rest));
                    String verdict = r.path("verdict").asText();
                    StringBuilder b = new StringBuilder(verdict.equals("established") ? t("Established: an accepted claim on the shelves bears on it.") : verdict.equals("disputed") ? t("Disputed: a claim on the shelves that bears on it is disputed.") : t("Not established: nothing accepted on the shelves bears on it."));
                    for (String k : List.of("accepted", "disputes", "unreviewed")) for (JsonNode e : r.path(k)) b.append("\n- [").append(e.path("id").asText()).append("] ").append(e.path("title").asText("")).append(" (").append(t(k.equals("disputes") ? "disputed" : k.equals("unreviewed") ? "draft" : "accepted")).append(")");
                    return b.toString();
                }
                case "/reports" -> { return reports(p, patron, words); }
                case "/read" -> {
                    if (words.isEmpty()) return t("Type /read and an entry's id or a saved page's address; --in and a language reads a report in that language.");
                    int findAt = words.indexOf("--find");   // the words after --find: the passages of the entry that hold them, each under its section (0.8.5)
                    String find = findAt < 0 ? "" : String.join(" ", words.subList(findAt + 1, words.size())).strip();
                    if (findAt >= 0) words = new ArrayList<>(words.subList(0, findAt));
                    String in = flag(words, "--in"); String what = String.join(" ", words);
                    if (!find.isEmpty()) {
                        ObjectNode got = readFor(store, p, patron, args(patron).put("id", what).put("find", find), false);
                        JsonNode r = got.path("entry");
                        if (r.path("passages").isEmpty()) return "[" + r.path("id").asText(what) + "] " + t("Nothing in this report holds “{0}”.", find);
                        int found = r.path("passages").size();
                        StringBuilder b = new StringBuilder("[" + r.path("id").asText(what) + "] " + (found == 1 ? t("1 passage holds “{0}”, in the order of the report:", find) : t("{0} passages hold “{1}”, in the order of the report:", found, find)));
                        String last = null;
                        for (JsonNode pa : r.path("passages")) {
                            String sec = pa.path("section").asText("");
                            if (!sec.equals(last)) b.append("\n\n").append(sec.isEmpty() ? t("Before the first heading") : sec).append(":");
                            b.append("\n- ").append(pa.path("text").asText());
                            last = sec;
                        }
                        return heldFirst(b.toString());
                    }
                    if (in != null || what.matches("[FIA]-\\d{4}-[a-z0-9-]+") || what.matches("[FIA]-\\d{4,}")) {   // a full id, or its number alone as the chat says a held one's
                        ObjectNode a = args(patron).put("id", what); if (in != null) a.put("in", in);
                        ObjectNode got = readFor(store, p, patron, a, false);
                        JsonNode r = got.path("entry").isObject() ? got.path("entry") : got;   // the entry rides under entry, as the command line's get reads it
                        String body = r.path("body").asText(r.path("text").asText("")); if (body.length() > 6000) body = body.substring(0, 6000) + " …";
                        String head = r.path("title").asText("") + "  [" + r.path("id").asText(what) + "]" + (r.path("read_in").asText("").isEmpty() ? "" : "  " + t("read in {0}", Chrome.now().languageName(r.path("read_in").asText())));
                        return heldFirst(head + "\n\n" + body);
                    }
                    ObjectNode r = readFor(store, p, patron, args(patron).put("locator", what).put("max_chars", 6000), true);
                    return heldFirst(r.path("title").asText("") + "  (" + r.path("locator").asText(what) + (r.path("truncated").asBoolean(false) ? ", " + t("the first {0} characters", 6000) : "") + ")\n\n" + r.path("text").asText(""));
                }
                case "/remove" -> {
                    if (!Patrons.mayWrite(store, patron)) return t("Removing an entry is for those who may write to this library.");
                    if (words.isEmpty()) return t("Type /remove and the id of a report or a claim: what would go is shown first; /remove, the id and --yes removes it. --report-only keeps the claims, --claims-only keeps the report.");
                    boolean yes = words.remove("--yes"); String what = words.remove("--report-only") ? "report" : words.remove("--claims-only") ? "claims" : "all";
                    ObjectNode r = p.remove(args(patron).put("id", words.get(0)).put("what", what).put("dry", !yes));
                    return r.path("plan").asText("") + (r.path("plan").asText("").isEmpty() ? "" : "\n") + r.path("summary").asText("") + (yes ? "" : "\n" + t("To go ahead: /remove {0} --yes", words.get(0) + (what.equals("all") ? "" : " --" + what + "-only")));
                }
                case "/serials" -> {
                    ObjectNode a = args(patron);
                    String op = words.isEmpty() ? "list" : words.get(0);
                    switch (op) {
                        case "list" -> {
                            ObjectNode r = p.serials(a.put("op", "list"));
                            if (r.path("searches").isEmpty()) return t("No saved search yet. /serials add <name> <the search words> [days] keeps one; the housekeeping runs it again.");
                            StringBuilder b = new StringBuilder(t("The saved searches the housekeeping runs again:"));
                            for (JsonNode s : r.path("searches")) b.append("\n- ").append(s.path("name").asText()).append(": ").append(s.path("query").asText()).append(" · ").append(Chrome.now().n(s.path("every_days").asInt(), "every day", "every {0} days")).append(s.path("parked").asBoolean() ? " · " + t("parked") : "").append(s.path("due").asBoolean() ? " · " + t("due") : "");
                            return b.toString();
                        }
                        case "add" -> {
                            if (words.size() < 3) return t("Type /serials add, a short name, the search words, and the days between runs if not seven.");
                            int every = words.get(words.size() - 1).matches("\\d+") ? Integer.parseInt(words.remove(words.size() - 1)) : 7;
                            ObjectNode r = p.serials(a.put("op", "add").put("name", words.get(1)).put("query", String.join(" ", words.subList(2, words.size()))).put("every_days", every));
                            return t("Kept: {0} searches for \"{1}\" every {2} days; what it finds lands in the inbox.", r.path("name").asText(), r.path("query").asText(), r.path("every_days").asInt());
                        }
                        case "remove", "park", "unpark" -> {
                            if (words.size() < 2) return t("Say which saved search, by its name.");
                            p.serials(a.put("op", op).put("name", words.get(1)));
                            return op.equals("remove") ? t("The saved search {0} is removed.", words.get(1)) : op.equals("park") ? t("The saved search {0} is parked: it does not run until you unpark it.", words.get(1)) : t("The saved search {0} runs again.", words.get(1));
                        }
                        case "every" -> {
                            if (words.size() < 3 || !words.get(2).matches("\\d+")) return t("Type /serials every, the search's name, and the days between runs.");
                            p.serials(a.put("op", "every").put("name", words.get(1)).put("every_days", Integer.parseInt(words.get(2))));
                            return t("The saved search {0} runs every {1} days now.", words.get(1), words.get(2));
                        }
                        default -> { return t("/serials lists the saved searches; /serials add <name> <words> [days], remove <name>, park <name>, unpark <name>, every <name> <days>."); }
                    }
                }
                case "/subjects" -> {
                    String op = words.isEmpty() ? "" : words.get(0);
                    if (op.isEmpty()) {
                        Map<String, Integer> counts = Related.counts(store);
                        if (counts.isEmpty()) return t("No subjects yet. They appear as claims are added.");
                        StringBuilder b = new StringBuilder(t("The subjects, with how many claims each holds:"));
                        int n = 0; for (var e : counts.entrySet()) { if (n++ >= 60) { b.append("\n").append(t("and {0} more on the Subjects page", counts.size() - 60)); break; } b.append("\n- ").append(e.getKey()).append(" (").append(e.getValue()).append(")"); }
                        List<ProposedSubjects.Proposal> proposed = ProposedSubjects.list(store);
                        if (!proposed.isEmpty()) b.append("\n").append(t("{0} proposed: /subjects proposed lists them.", proposed.size()));
                        return b.toString();
                    }
                    if (op.equals("proposed") || op.equals("list")) {
                        List<ProposedSubjects.Proposal> proposed = ProposedSubjects.list(store);
                        return proposed.isEmpty() ? t("No subjects are proposed.") : t("The proposed subjects; /subjects accept or drop with numbers, slugs or all:") + "\n" + ProposedSubjects.text(proposed);
                    }
                    if (op.equals("accept") || op.equals("drop")) {
                        if (!Patrons.mayWrite(store, patron)) return t("Deciding the proposed subjects is for those who may write to this library.");
                        return ProposedSubjects.decide(store, op, words.subList(1, words.size())).text();
                    }
                    return t("/subjects lists the subjects; /subjects proposed, the proposals; /subjects accept or drop with numbers, slugs or all.");
                }
                case "/export" -> {
                    if (words.isEmpty()) return t("Type /export and a report's id, or a dossier's subject in quotes; --pdf (the default), --docx or --md says the file; --in and a language, when the library keeps that translation.");
                    String format = words.remove("--docx") || words.remove("--word") ? "docx" : words.remove("--md") ? "md" : "pdf"; words.remove("--pdf");
                    String in = flag(words, "--in"); String what = String.join(" ", words).replaceAll("^\"|\"$", "");
                    if (!what.matches("I-\\d{4}-[a-z0-9-]+") && what.matches("[FA]-\\d{4}-[a-z0-9-]+")) {   // a claim or a summary: Markdown only, as researchzosho export writes it; a report or a dossier goes through library_export
                        if (!format.equals("md")) return t("A claim or a summary is saved as a Markdown file (--md); a report or a dossier as a PDF or a Word file.");
                        Export.File f = Export.markdown(store, what, null, false);
                        Path saved = Export.save(store, f);
                        return t("The entry is saved as a Markdown file at {0}. The web pages serve it at /exports/{1}.", saved, f.name());
                    }
                    ObjectNode a = args(patron).put("format", format);   // pdf, docx or md, as library_export takes them
                    if (what.matches("[FIA]-\\d{4}-[a-z0-9-]+")) a.put("id", what); else a.put("subject", what);
                    if (in != null) a.put("in", in);
                    return p.export(a).path("summary").asText();
                }
                case "/mcp" -> {
                    if (!keeper(store, patron)) return t("The other MCP servers are set up by the person who keeps this library, at the terminal of its computer or on its Keep page.");
                    List<String> argv = new ArrayList<>(List.of("researchzosho", "mcp")); argv.addAll(words);
                    ByteArrayOutputStream out = new ByteArrayOutputStream(), err = new ByteArrayOutputStream();
                    McpSetup.cli(argv.toArray(new String[0]), a -> { a.set("patron", args(patron).get("patron")); return p.mcp(a); }, new PrintStream(out, true, StandardCharsets.UTF_8), new PrintStream(err, true, StandardCharsets.UTF_8));
                    String said = (out.toString(StandardCharsets.UTF_8) + err.toString(StandardCharsets.UTF_8)).strip();
                    return said.isEmpty() ? t("Done.") : said;
                }
                case "/dna" -> {
                    ObjectNode a = args(patron).put("op", words.isEmpty() ? "status" : words.get(0));
                    if (words.size() > 1 && (words.get(0).equals("records"))) { String m = flag(words, "--minutes"); if (m != null && m.matches("\\d+")) a.put("minutes", Integer.parseInt(m)); }
                    ObjectNode r = p.dna(a);
                    return r.path("summary").asText(r.path("text").asText(""));
                }
                case "/prefs" -> {
                    String op = words.isEmpty() ? "show" : words.get(0);
                    ObjectNode a = args(patron).put("op", op);
                    if (op.equals("set")) { if (words.size() < 3) return t("Type /prefs set, the name and the value (names: weight.subject, roam, popularity, words, exclude.author, prefer.mood, avoid.kind …)."); a.put("name", words.get(1)).put("value", String.join(" ", words.subList(2, words.size()))); }
                    else if (op.equals("unset")) { if (words.size() < 2) return t("Type /prefs unset and the name."); a.put("name", words.get(1)); if (words.size() > 2) a.put("value", String.join(" ", words.subList(2, words.size()))); }
                    else if (!List.of("show", "draft", "learn").contains(op)) return t("/prefs shows your preferences file; /prefs draft, set <name> <value>, unset <name>, learn.");
                    ObjectNode r = p.prefs(a);
                    return r.path("summary").asText() + (List.of("show", "draft", "learn").contains(op) && !r.path("text").asText("").isBlank() ? "\n" + r.path("text").asText().stripTrailing() : "");
                }
                case "/react" -> {
                    if (words.size() < 2) return t("Type /react like, dislike, seen or own, and the book's title; --by and the author when it helps.");
                    String by = flag(words, "--by"), about = flag(words, "--about");
                    ObjectNode a = args(patron).put("reaction", words.get(0)).put("title", String.join(" ", words.subList(1, words.size())));
                    if (by != null) a.put("author", by); if (about != null) a.put("about", about);
                    return p.react(a).path("summary").asText();
                }
                case "/story" -> {
                    if (rest.isEmpty()) return t("Type /story and the person or the organisation: the story is written from the claims the library holds, a decade a chapter.");
                    if (!Patrons.mayWrite(store, patron)) return t("Writing a story is for those who may write to this library.");
                    ObjectNode r = p.dossier(args(patron).put("op", "story").put("subject", rest.replaceAll("^\"|\"$", "")));
                    return t("The story of {0} is written as [{1}]: {2} chapters from {3} claims. The dossier page links it.", r.path("subject").asText(rest), r.path("id").asText(), r.path("chapters").asInt(), r.path("claims").asInt());
                }
                case "/forecasts" -> { return p.dossier(args(patron).put("op", "forecasts").put("subject", rest.replaceAll("^\"|\"$", ""))).path("summary").asText(); }
                case "/forecast" -> {
                    if (words.size() < 2) return t("Type /forecast, the forecast's id (P-…) and happened, did-not or void, then a note if you like.");
                    if (!Patrons.mayWrite(store, patron)) return t("Scoring a forecast is for those who may write to this library.");
                    ObjectNode r = p.dossier(args(patron).put("op", "score").put("id", words.get(0)).put("outcome", words.get(1)).put("note", String.join(" ", words.subList(2, words.size()))));
                    return r.path("summary").asText() + (r.has("brier") ? " " + t("Brier score over the scored forecasts on {0}: {1} (0 is perfect, 0.25 is coin-tossing).", r.path("subject").asText(), Chrome.now().decimal(r.path("brier").asDouble(), 3)) : "");
                }
                case "/tonight" -> { return Tonight.text(Tonight.plan(store)).strip(); }
                case "/crews" -> {
                    if (words.isEmpty() || words.get(0).equals("tonight")) return Tonight.text(Tonight.plan(store)).strip();
                    if (!words.get(0).equals("now")) return t("/crews tonight says what the nightly housekeeping will do at its next run; /crews now runs it now.");
                    if (!Patrons.mayWrite(store, patron)) return t("Running the housekeeping is for those who may write to this library.");
                    String id = new Jobs(store, j -> { throw new IllegalStateException("filed only"); }).submit("crews", patron.did(), M.createObjectNode());
                    return t("The housekeeping runs now, as {0}: source re-checks, nightly research, review, inventory, summaries. The Runs page follows it.", id);
                }
                case "/readers", "/invite" -> {
                    if (!keeper(store, patron)) return t("The readers are the business of the person who keeps this library.");
                    if (first.equals("/invite")) { words.add(0, "invite"); }
                    return readers(store, words);
                }
                case "/keys" -> {
                    if (!keeper(store, patron)) return t("The keys are the business of the person who keeps this library.");
                    String op = words.isEmpty() ? "list" : words.get(0);
                    switch (op) {
                        case "list" -> {
                            List<ApiKeys.Key> keys = ApiKeys.list(store, Accounts.OWNER);
                            if (keys.isEmpty()) return t("You have no keys. /keys new and what the key is for makes one; --write lets it write.");
                            StringBuilder b = new StringBuilder(t("Your keys; a program sends one as Authorization: Bearer <key>:"));
                            for (ApiKeys.Key k : keys) b.append("\n- ").append(k.id()).append("  ").append(k.prefix()).append("…  ").append(k.reads() ? t("reads") : t("reads and writes")).append("  ").append(t("made {0}", k.made())).append("  ").append(k.used().isEmpty() ? t("never used") : t("last used {0}", k.used()));
                            return b.toString();
                        }
                        case "new" -> {
                            Patrons.Level level = words.remove("--write") ? Patrons.Level.write : Patrons.Level.read; words.remove("--read");
                            ApiKeys.Minted m = ApiKeys.mint(store, Accounts.OWNER, String.join(" ", words.subList(1, words.size())).replaceAll("^\"|\"$", ""), level);
                            return t("Your new key for {0}, which {1}. It is shown this once; the library keeps only its hash:", m.key().label(), m.key().reads() ? t("reads") : t("reads and writes")) + "\n" + m.secret();
                        }
                        case "revoke" -> {
                            if (words.size() < 2) return t("Say which key: its id or the start of it. /keys lists them.");
                            return ApiKeys.revoke(store, Accounts.OWNER, words.get(1)) ? t("The key is revoked; a program that used it is refused from now on.") : t("There is no key of yours named {0}. /keys lists them.", words.get(1));
                        }
                        default -> { return t("/keys lists your keys; /keys new <what it is for> [--write]; /keys revoke <id>."); }
                    }
                }
                case "/spend" -> {
                    ObjectNode sum = Spend.summary(store);
                    StringBuilder b = new StringBuilder(t("What the model calls cost, at each model's list prices (the library's arithmetic on the servers' usage counts, not a bill). This month is {0}.", sum.path("month").asText()));
                    for (String part : new String[]{"hosts", "entries"}) {
                        if (sum.path(part).isEmpty()) continue;
                        b.append("\n").append(part.equals("hosts") ? t("By host:") : t("By named model:"));
                        for (JsonNode r : sum.path(part)) b.append("\n- ").append(Spend.rowSaid(r, Chrome.now()));
                    }
                    if (!sum.path("uses").isEmpty()) {
                        b.append("\n").append(t("By use:"));
                        for (JsonNode u : sum.path("uses")) b.append("\n- ").append(Spend.useRowSaid(u, Chrome.now()));
                    }
                    if (sum.path("hosts").isEmpty()) b.append("\n").append(t("Nothing has been recorded yet. A call to a model with prices, or to a paid service, is counted when its work ends: a chat turn when it is answered, a run when it files its report."));
                    return b.toString();
                }
                case "/update" -> {
                    String status = Updater.status().strip();
                    return status + "\n" + t("The update itself: researchzosho update now, at the terminal. With the update setting on auto, the default, a new release is installed by itself within a day of coming out; researchzosho update auto off turns that off.");
                }
                default -> { return null; }
            }
        } catch (ProtocolError e) { return e.getMessage(); }
        catch (IllegalArgumentException e) { return e.getMessage(); }
    }

    /** {@code /readers}: list; invite <name> [read|write]; allow <did> <read|write|deny> [name]; remove <did>; default <level>; token <did>. The keeper's. */
    static String readers(LibraryStore store, List<String> words) throws IOException {
        String op = words.isEmpty() ? "list" : words.get(0);
        switch (op) {
            case "list" -> {
                Patrons.Policy pol = Patrons.load(store);
                StringBuilder b = new StringBuilder(t("Anyone not listed may {0}.", t(String.valueOf(pol.dflt()))));
                for (Patrons.Entry e : pol.listed()) {
                    Accounts.Account acc = Accounts.byDid(store, e.did());
                    String ways = acc == null ? (e.tokenHash() == null ? t("nothing yet") : t("a token (a program)")) : acc.ways(Chrome.now());
                    b.append("\n- ").append(e.name().isEmpty() ? e.did() : e.name() + " (" + e.did() + ")").append(" — ").append(t("may {0}", t(String.valueOf(e.level())))).append(" — ").append(t("signs in with {0}", ways));
                }
                if (pol.listed().isEmpty()) b.append("\n").append(t("Nobody is listed yet. /invite <name> [read|write] invites a person; /readers allow <did> <read|write> lists a program's id."));
                return b.toString();
            }
            case "invite" -> {
                Patrons.Level lvl = Patrons.Level.read; List<String> name = new ArrayList<>();
                for (int i = 1; i < words.size(); i++) { Patrons.Level l = Patrons.levelOf(words.get(i)); if (l != null && l != Patrons.Level.deny && i > 1) lvl = l; else name.add(words.get(i)); }
                String n = String.join(" ", name).replaceAll("^\"|\"$", "").strip();
                if (n.isEmpty()) return t("Type /invite and the person's name, then read or write.");
                Invites.Invite inv = Invites.make(store, n, lvl);
                return t("{0} may {1}. Send them this link; it works once, for {2} days:", n, t(String.valueOf(lvl)), Invites.DAYS) + "\n" + inv.link() + "\n" + t("When they open it they choose a password. Their id is {0}.", inv.did());
            }
            case "allow", "add" -> {
                if (words.size() < 3) return t("Type /readers allow, the id, and deny, read or write, then a name if you like.");
                Patrons.Level lvl = null; List<String> name = new ArrayList<>();
                for (int i = 2; i < words.size(); i++) { Patrons.Level l = Patrons.levelOf(words.get(i)); if (l != null && lvl == null) lvl = l; else name.add(words.get(i)); }
                if (lvl == null) return t("Say what {0} may do: deny, read or write.", words.get(1));
                Patrons.set(store, words.get(1), String.join(" ", name).replaceAll("^\"|\"$", ""), lvl);
                return lvl == Patrons.Level.deny ? t("{0} is denied.", words.get(1)) : t("{0} may {1}. /readers token {0} makes a token for a program of theirs.", words.get(1), t(String.valueOf(lvl)));
            }
            case "remove" -> {
                if (words.size() < 2) return t("Say which reader, by id.");
                Patrons.remove(store, words.get(1)); Accounts.remove(store, words.get(1));
                return t("{0} removed.", words.get(1));
            }
            case "default" -> {
                Patrons.Level lvl = words.size() > 1 ? Patrons.levelOf(words.get(1)) : null;
                if (lvl == null) return t("Type /readers default and deny, read or write: what anyone not listed may do.");
                Patrons.setDefault(store, lvl);
                return t("Anyone not listed may {0}.", t(String.valueOf(lvl)));
            }
            case "token" -> {
                if (words.size() < 2) return t("Say which reader, by id; /readers lists them.");
                if (Patrons.byDid(store, words.get(1)) == null) return t("{0} is not on the readers list.", words.get(1));
                return t("A token for {0}, shown this once; a program sends it as Authorization: Bearer <token>:", words.get(1)) + "\n" + Patrons.issueToken(store, words.get(1));
            }
            default -> { return t("/readers lists who may read and write; /invite <name> [read|write]; /readers allow <did> <read|write|deny> [name]; /readers remove <did>; /readers default <level>; /readers token <did>."); }
        }
    }
}
