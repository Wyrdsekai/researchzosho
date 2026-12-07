package org.researchzosho.librarian;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.researchzosho.Stopping;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * The quick answer and the draft check in the chat, on its three fronts: the terminal, the web app and the phone page (2026-12-03, the
 * owner: "user friendly and simple"). One way of asking: a line that begins with {@code /quick} or {@code /check}, or with the words of
 * the words files' {@code quick.ask} and {@code check.ask} ("quick: …", "check this draft: …"); the composer's Quick answer box and its
 * Check this draft button make the same line. The chat never starts one by itself, and its model is not given the two tools.
 *
 * <p>The library answers such a line itself: library_quick or library_verify as the conversation's person, on the conversation's model,
 * so a phone's rules and an account service's gates hold as for any call ({@link Metered}). Its reply keeps the result beside its words
 * ({@link #RECORD}); the pages show it from there, each statement with its mark and, on a tap, the passage of its page and the page. The
 * reply's words, which the model reads in later turns, are the statements and the sources' addresses, never the pages' passages: those
 * are text from the web. Under the latest such reply: "Research this in depth", which asks the question the chat asks before any research
 * run; and, when the time ran out, "Try again with more time", which gives it twice the time, at most {@link QuickAnswer#MOST_SECONDS}.
 */
final class QuickTurn {
    private QuickTurn() { }

    private static final ObjectMapper M = new ObjectMapper();

    /** What the library's reply keeps beside its words when it is a quick answer or a draft check. */
    static final String RECORD = "quick";
    /** The two kinds, as the record and the person's message say them. */
    static final String QUICK = "quick", CHECK = "check";
    /** What the place of the words files' asks takes: everything after the colon. */
    private static final Map<String, String> WHAT = Map.of("what", ".+");

    /** Stand-ins for a test's parts; null for the library's own. */
    static volatile QuickAnswer.PartsFor PARTS = null;
    static volatile Verify.PartsFor CHECK_PARTS = null;

    /** What a line asks for: its kind, and the question or the draft that follows the command (empty when nothing does). */
    record Asked(String kind, String words) { }

    /**
     * What the turn came to: the person's message and the library's reply as the conversation keeps them, and the lines a terminal prints;
     * or, for "Research this in depth", the person's message and the research call the latest quick answer offers ({@code deeper}).
     */
    record Turn(ObjectNode user, ObjectNode reply, String printed, JsonNode deeper) { }

    /** Whether a word is one of the two commands, in any width or case. */
    static boolean command(String word) {
        String w = ChatWords.fold(word);
        return w.equals("/quick") || w.equals("/check");
    }

    /** What the line asks for, by its explicit words alone; null when it asks for neither. */
    static Asked parse(String line) {
        String w = line == null ? "" : line.strip();
        if (w.isEmpty()) return null;
        String first = w.split("\\s+", 2)[0], rest = w.substring(first.length()).strip();
        String f = ChatWords.fold(first);
        if (f.equals("/quick")) return new Asked(QUICK, rest);
        if (f.equals("/check")) return new Asked(CHECK, rest);
        Map<String, String> q = ChatWords.ask("quick.ask", w, WHAT);
        if (q != null) return new Asked(QUICK, q.getOrDefault("what", "").strip());
        Map<String, String> c = ChatWords.ask("check.ask", w, WHAT);
        if (c != null) return new Asked(CHECK, c.getOrDefault("what", "").strip());
        return null;
    }

    /** Whether the words ask for a draft check: what the page reads an attached file as a draft for, rather than shelving it. */
    static boolean asksCheck(String words) { Asked a = parse(words); return a != null && a.kind().equals(CHECK); }

    /**
     * The library's own turn for these words, or null when they are not one: a quick answer, a draft check, or, right after one, the
     * research it offers or a second try with more time.
     */
    static Turn reply(LibraryStore store, Librarian.Session s, Patrons.Patron patron, String words) throws IOException {
        Asked a = parse(words);
        ObjectNode last = latest(s);
        if (a == null) {
            if (last == null) return null;
            ObjectNode rec = (ObjectNode) last.path(RECORD);
            boolean deeper = rec.path("kind").asText().equals(QUICK) && rec.path("result").path("deeper").isObject() && ChatWords.whole("quick.deeper", words);
            boolean again = !deeper && ChatWords.whole("quick.again", words) && ranOut(rec.path("result")) && nextSeconds(rec) > 0;
            if (!deeper && !again) return null;
            ObjectNode user = person(words, "");
            if (!Patrons.mayWrite(store, patron)) return said(user, Pages.t(WRITERS));
            if (deeper) return new Turn(user, null, null, rec.path("result").path("deeper"));
            String kind = rec.path("kind").asText();
            return kind.equals(CHECK) ? check(store, s, patron, user, rec.path("draft").asText(""), rec.path("name").asText(""), nextSeconds(rec))
                    : quick(store, s, patron, user, rec.path("asked").asText(""), nextSeconds(rec));
        }
        String draft = a.kind().equals(CHECK) && s.draft != null ? s.draft : null;   // a draft the page read from a file: never kept beyond this turn
        String name = draft == null || s.att == null ? "" : s.att.path("name").asText("");
        s.draft = null;
        ObjectNode user = person(a.words().isEmpty() ? name : a.words(), a.kind());
        if (!Patrons.mayWrite(store, patron)) return said(user, Pages.t(WRITERS));
        if (a.kind().equals(QUICK)) {
            if (a.words().isEmpty()) return said(user, Pages.t("Type /quick and your question, for example: /quick When did the ferry to the island stop running?"));
            return quick(store, s, patron, user, a.words(), 0);
        }
        String text = draft != null ? draft : a.words();
        if (draft != null && draft.isBlank()) return said(user, Pages.t("The draft {0} could not be read as text.", name));
        if (text.isBlank()) return said(user, Pages.t("Attach your draft and press Check this draft, or type /check and paste the draft after it."));
        return check(store, s, patron, user, text, name, 0);
    }

    /** What the conversation says of a quick answer or a draft check stopped by its person: the words a stopped turn of the chat says. */
    static final String STOPPED = "(Stopped by you before an answer came.)";

    /** What a person who may only read is told. */
    static final String WRITERS = "A quick answer and a draft check search the web and spend this library's model, so they are for those who may write to this library.";

    /** The person's message as the conversation keeps it: their words, and what they asked for ({@code kind}, "" for none). */
    private static ObjectNode person(String words, String kind) {
        ObjectNode u = M.createObjectNode(); u.put("role", "user"); u.put("content", words == null ? "" : words); u.put("at", System.currentTimeMillis());
        if (!kind.isEmpty()) u.put("ask", kind);
        return u;
    }

    /** A turn the library answers in one sentence, running nothing. */
    private static Turn said(ObjectNode user, String sentence) {
        ObjectNode r = M.createObjectNode(); r.put("role", "assistant"); r.put("content", sentence); r.put("at", System.currentTimeMillis()); r.put("by", "library");
        return new Turn(user, r, sentence, null);
    }

    /** A quick answer to {@code question}, given {@code seconds} (0: the library's own ceiling). */
    private static Turn quick(LibraryStore store, Librarian.Session s, Patrons.Patron patron, ObjectNode user, String question, int seconds) throws IOException {
        ObjectNode args = M.createObjectNode();
        args.put("question", question);
        return ran(store, s, patron, user, args, seconds, QUICK, rec -> rec.put("asked", question));
    }

    /** A check of the draft {@code text} ({@code name}: the file it came from, or ""), given {@code seconds} (0: the library's own ceiling). */
    private static Turn check(LibraryStore store, Librarian.Session s, Patrons.Patron patron, ObjectNode user, String text, String name, int seconds) throws IOException {
        ObjectNode args = M.createObjectNode();
        args.put("text", text);
        return ran(store, s, patron, user, args, seconds, CHECK, rec -> { rec.put("draft", text); if (!name.isEmpty()) rec.put("name", name); });   // kept with the reply, for a second try: the conversation's own, never the shelves
    }

    private interface Kept { void into(ObjectNode rec); }

    private static Turn ran(LibraryStore store, Librarian.Session s, Patrons.Patron patron, ObjectNode user, ObjectNode args, int seconds, String kind, Kept kept) throws IOException {
        if (!s.model().isEmpty()) args.put("model", s.model());   // the conversation's model, as its turns use
        if (seconds > 0) args.put("seconds", seconds);
        args.put("locale", Chrome.now().code);
        args.set("patron", LibrarianDaemon.patronNode(patron));
        ObjectNode r;
        try { r = run(store, patron, args, kind); }
        catch (ProtocolError e) { return said(user, e.getMessage()); }   // the library's own sentence: a limit passed, where to find help
        catch (Stopping.Requested e) { return said(user, Pages.t(STOPPED)); }   // the chat's stop (2026-12-04): the question kept, nothing of the call shown as an answer
        ObjectNode rec = M.createObjectNode();
        rec.put("kind", kind);
        kept.into(rec);
        if (seconds > 0) rec.put("seconds", seconds);
        ObjectNode result = rec.putObject("result");
        for (String k : List.of("answer", "claims", "sources", "open", "checked", "deeper", "spent", "took_ms", "said", "help")) if (r.has(k)) result.set(k, r.get(k));
        ObjectNode reply = M.createObjectNode(); reply.put("role", "assistant"); reply.put("content", text(rec, false)); reply.put("at", System.currentTimeMillis()); reply.put("by", "library");
        reply.set(RECORD, rec);
        ArrayNode found = reply.putArray(Librarian.FOUND);   // the pages read came from outside: the model may open them in a later turn
        for (JsonNode p : result.path("sources")) if (kind.equals(QUICK) || p.path("read").asBoolean(false)) found.add(p.path("url").asText(""));
        return new Turn(user, reply, text(rec, true), null);
    }

    private static ObjectNode run(LibraryStore store, Patrons.Patron patron, ObjectNode args, String kind) throws IOException {
        LibraryProtocol p = new LibraryProtocol(store);
        if (kind.equals(QUICK)) {
            QuickAnswer.PartsFor parts = PARTS;
            if (parts == null) return p.quick(args);   // the patron may write, checked there
            Patrons.check(store, patron, Patrons.Level.write);
            return p.quick(args, patron, parts);
        }
        Verify.PartsFor parts = CHECK_PARTS;
        if (parts == null) return p.verify(args);
        Patrons.check(store, patron, Patrons.Level.write);
        return p.verify(args, patron, parts);
    }

    // ---- what it came to ----

    /** The latest reply of the conversation the pages show, when it is a quick answer's or a draft check's; null otherwise. */
    static ObjectNode latest(Librarian.Session s) {
        List<ObjectNode> ms = s.messages();
        for (int i = ms.size() - 1; i >= 0; i--) {
            ObjectNode m = ms.get(i);
            if (!"assistant".equals(m.path("role").asText()) || m.has("tool_calls") || m.path("content").asText("").isBlank()) continue;
            return m.path(RECORD).isObject() ? m : null;
        }
        return null;
    }

    /** The statements the time ran out on before they were checked, and one more when it ran out before the answer was written. */
    static int notInTime(JsonNode result) {
        int n = 0;
        for (JsonNode c : result.path("claims")) if (c.path("check").asText().equals(ClaimCheck.NOT_CHECKED) && c.path("why").asText("").equals(ClaimCheck.TIME_RAN_OUT)) n++;
        return n;
    }

    /** Whether the time ran out on a quick answer or a draft check: before the answer was written, or before a statement was checked. */
    static boolean ranOut(JsonNode result) { return QuickAnswer.SAID_NOT_WRITTEN.equals(result.path("said").asText("")) || notInTime(result) > 0; }

    /**
     * The seconds a second try is given: twice what this one had, in tens of seconds, at most {@link QuickAnswer#MOST_SECONDS}; 0 when this
     * one had that already. What it had is the seconds it was given, else how long it took, which is its ceiling when the time ran out.
     */
    static int nextSeconds(JsonNode rec) {
        int given = rec.path("seconds").asInt(0);
        long had = given > 0 ? given : Math.round(rec.path("result").path("took_ms").path("total").asLong(0) / 1000.0);
        if (had >= QuickAnswer.MOST_SECONDS - 5) return 0;
        long next = Math.round(2.0 * Math.max(had, QuickAnswer.LEAST_SECONDS) / 10.0) * 10;
        return (int) Math.min(QuickAnswer.MOST_SECONDS, Math.max(QuickAnswer.LEAST_SECONDS, next));
    }

    /**
     * The ceiling a quick answer or a draft check of this conversation runs under, in seconds: the setting, else by its model's kind. A
     * conversation on best judgement can land on either kind: the longer, a model of one's own, is said then.
     */
    static int ceiling(LibraryStore store, Librarian.Session s, String kind) {
        String named = s == null ? "" : s.model();
        ModelEntries.Entry e = named.equalsIgnoreCase(Auto.NAME) ? null : named.isEmpty() ? (Auto.isDefault() ? null : ModelEntries.defaultEntry()) : ModelEntries.get(named);
        return QuickAnswer.configuredSeconds(kind.equals(CHECK) ? Verify.SECONDS : QuickAnswer.SECONDS, e != null && CiteCheck.hosted(e.drive()));
    }

    /** What a person is told while one works, with the most time it takes. */
    static String waiting(LibraryStore store, Librarian.Session s, String kind) { return waiting(kind, ceiling(store, s, kind)); }

    /** What a person is told while one of {@code kind} works, given at most {@code n} seconds. */
    static String waiting(String kind, int n) {
        return kind.equals(CHECK) ? Pages.t("Reading the pages your draft cites and checking each statement; up to {0} seconds.", n)
                : Pages.t("Searching the web and checking each statement; up to {0} seconds.", n);
    }

    /** The library's sentences of a quick answer that answered nothing, in the person's language; any other (a cap's) as it came. */
    static String saidOf(String said) {
        return switch (said) {
            case QuickAnswer.SAID_NO_RESULTS -> Pages.t(QuickAnswer.SAID_NO_RESULTS);
            case QuickAnswer.SAID_NO_PAGE -> Pages.t(QuickAnswer.SAID_NO_PAGE);
            case QuickAnswer.SAID_NOT_WRITTEN -> Pages.t(QuickAnswer.SAID_NOT_WRITTEN);
            case QuickAnswer.SAID_SILENT -> Pages.t(QuickAnswer.SAID_SILENT);
            default -> said;
        };
    }

    /** Whether a statement stood: its page's check holds it and a passage of its page shows it. */
    private static boolean stood(JsonNode c) { return c.path("check").asText().equals(ClaimCheck.SUPPORTED) && !c.path("quote").asText("").isEmpty(); }

    /** A statement that did not stand, in plain words: why it was left out. */
    private static String why(JsonNode c) {
        return switch (c.path("check").asText()) {
            case ClaimCheck.SUPPORTED -> Pages.t("Its page's check holds it, but no passage of the page could be shown for it.");
            case ClaimCheck.UNSUPPORTED -> Pages.t("Its page does not say this.");
            case ClaimCheck.CANNOT_TELL -> Pages.t("It could not be told from what was read of its page.");
            case ClaimCheck.UNCITED -> Pages.t("It names no page.");
            default -> c.path("why").asText("").equals(ClaimCheck.TIME_RAN_OUT) ? Pages.t("The time ran out before it was checked.") : Pages.t("Its page could not be read.");
        };
    }

    /** The source a statement's passage comes from, else the first it cites; null for none. */
    private static JsonNode sourceOf(JsonNode result, JsonNode c) {
        int n = c.has("quote_source") ? c.path("quote_source").asInt() : c.path("sources").path(0).asInt(0);
        for (JsonNode p : result.path("sources")) if (p.path("n").asInt() == n) return p;
        return null;
    }

    /** "5 pages read · 41 s · at no cost"; nothing of the cost when the result does not say it (under an account service that did not). */
    static String closing(JsonNode result) {
        int read = 0;
        for (JsonNode p : result.path("sources")) if (!p.has("read") || p.path("read").asBoolean()) read++;
        JsonNode usd = result.path("spent").path("usd");
        return Pages.n(read, "1 page read", "{0} pages read") + " · " + Pages.took(result.path("took_ms").path("total").asLong(0))
                + (!usd.isNumber() ? "" : " · " + (usd.asDouble() == 0 ? Pages.t("at no cost") : Spend.dollars(usd.asDouble())));
    }

    /** "Of 5 statements: 3 hold, 1 does not, 1 cites no page." */
    static String counts(JsonNode checked) {
        int all = checked.path("claims").asInt(0);
        if (all == 0) return Pages.t("The draft holds no statement to check.");
        List<String> parts = new ArrayList<>();
        int n;
        if ((n = checked.path(ClaimCheck.SUPPORTED).asInt(0)) > 0) parts.add(Pages.n(n, "1 holds", "{0} hold"));
        if ((n = checked.path(ClaimCheck.UNSUPPORTED).asInt(0)) > 0) parts.add(Pages.n(n, "1 does not", "{0} do not"));
        if ((n = checked.path(ClaimCheck.CANNOT_TELL).asInt(0)) > 0) parts.add(Pages.n(n, "1 could not be told", "{0} could not be told"));
        if ((n = checked.path(ClaimCheck.UNCITED).asInt(0)) > 0) parts.add(Pages.n(n, "1 cites no page", "{0} cite no page"));
        if ((n = checked.path(ClaimCheck.NOT_CHECKED).asInt(0)) > 0) parts.add(Pages.n(n, "1 was not checked", "{0} were not checked"));
        return Pages.t(all == 1 ? "Of 1 statement: {1}." : "Of {0} statements: {1}.", all, String.join(", ", parts));
    }

    /** A statement of a draft with its mark: "✓ …", "✗ Its page does not say this: …", "— No source: …". */
    private static String draftLine(JsonNode c) { return draftSign(c) + " " + draftText(c); }

    /** The sign of a draft's statement: ✓, ✗, ?, — or …. */
    private static String draftSign(JsonNode c) {
        return switch (c.path("check").asText()) {
            case ClaimCheck.SUPPORTED -> "✓";
            case ClaimCheck.UNSUPPORTED -> "✗";
            case ClaimCheck.CANNOT_TELL -> "?";
            case ClaimCheck.UNCITED -> "—";
            default -> "…";
        };
    }

    /** A draft's statement in plain words, after its sign: its own words, with what came of it before them when it did not hold. */
    private static String draftText(JsonNode c) {
        String text = plain(c.path("text").asText(""));
        return switch (c.path("check").asText()) {
            case ClaimCheck.SUPPORTED -> text;
            case ClaimCheck.UNSUPPORTED -> Pages.t("Its page does not say this: {0}", text);
            case ClaimCheck.CANNOT_TELL -> Pages.t("Could not be told from its page: {0}", text);
            case ClaimCheck.UNCITED -> Pages.t("No source: {0}", text);
            default -> Pages.t("Not checked: {0}", text);
        };
    }

    /** An address as a citation writes it: a balanced pair of round brackets inside it is its own (a page "Mercury_(planet)"). */
    private static final String URL = "<?https?://(?:[^\\s()<>]|\\([^\\s()<>]*\\))*>?";

    /**
     * A statement as a person reads it: its own words, without the markup of the citations a draft wrote into it, since the page it cites
     * is shown under it: a citation in round brackets that is only a link ("([Wikipedia](https://…))", whole or cut off before its
     * brackets close), a link inside the sentence (its words stay), an address in round brackets, an address alone. A source's number
     * ("[1]") stays: it is the number of the page listed.
     */
    static String plain(String text) {
        String s = text == null ? "" : text;
        s = s.replaceAll("\\s*[(（]\\s*\\[[^\\]]*\\]\\(\\s*" + URL + "\\s*\\)?\\s*[)）]?", "");
        s = s.replaceAll("\\[([^\\]]+)\\]\\(\\s*" + URL + "\\s*\\)?", "$1");
        s = s.replaceAll("\\s*[(（]\\s*" + URL + "\\s*[)）]?", "");
        s = s.replaceAll("\\s*<?https?://[^\\s<>]*?>?(?=[.,;:!?。、]*(?:\\s|$))", "");   // an address alone, the stop after it the sentence's
        return s.replaceAll("\\s+([.,;:!?。、])", "$1").replaceAll("[ \\t]{2,}", " ").strip();
    }

    /** What was said when the time ran out, in a sentence; "" when it did not. */
    private static String ranOutSaid(JsonNode result) {
        int n = notInTime(result);
        return n > 0 ? Pages.n(n, "The time ran out before 1 statement could be checked.", "The time ran out before {0} statements could be checked.") : "";
    }

    /** The statements that did not stand, as the line they are folded under: "1 more statement …", or with none standing, "2 statements …". */
    private static String unconfirmed(int n, boolean all) {
        return all ? Pages.n(n, "1 statement could not be confirmed", "{0} statements could not be confirmed")
                : Pages.n(n, "1 more statement could not be confirmed", "{0} more statements could not be confirmed");
    }

    /** The model's notes on what the pages leave open, in one line; "" for none. */
    private static String openSaid(JsonNode result) {
        List<String> open = new ArrayList<>();
        for (JsonNode o : result.path("open")) if (!o.asText("").isBlank()) open.add(o.asText().strip());
        return open.isEmpty() ? "" : Pages.t("Open (the model's note, not checked): {0}", String.join(" ", open));
    }

    /** A page as a line: "1 · Its title — host". */
    private static String pageSaid(JsonNode p) {
        String title = p.path("title").asText("").strip(), host = Pages.host(p.path("url").asText(""));
        return p.path("n").asInt() + " · " + (title.isEmpty() ? host : title + " — " + host);
    }

    /**
     * The reply as lines: for a terminal ({@code full}: each passage under its statement, the pages' addresses whole, and what to say next),
     * else the words the conversation keeps for the model, which hold no passage of a page.
     */
    static String text(JsonNode rec, boolean full) {
        JsonNode r = rec.path("result");
        boolean check = rec.path("kind").asText().equals(CHECK);
        StringBuilder b = new StringBuilder();
        if (r.has("help")) b.append(r.path("help").path("text").asText("")).append("\n\n");
        String said = r.path("said").asText("");
        if (!said.isEmpty()) b.append(saidOf(said)).append('\n');
        if (check) {
            if (said.isEmpty() || r.path("claims").size() > 0) b.append(counts(r.path("checked"))).append('\n');
            for (JsonNode c : r.path("claims")) {
                b.append(draftLine(c)).append('\n');
                if (full && stood(c)) { JsonNode p = sourceOf(r, c); b.append("    “").append(c.path("quote").asText()).append("”").append(p == null ? "" : " (" + p.path("n").asInt() + ")").append('\n'); }
            }
        } else {
            List<JsonNode> left = new ArrayList<>();
            int statements = r.path("claims").size();
            for (JsonNode c : r.path("claims")) {
                if (!stood(c)) { left.add(c); continue; }
                b.append("✓ ").append(plain(c.path("text").asText())).append('\n');
                if (full) { JsonNode p = sourceOf(r, c); b.append("    “").append(c.path("quote").asText()).append("”").append(p == null ? "" : " (" + p.path("n").asInt() + ")").append('\n'); }
            }
            if (!left.isEmpty()) {
                b.append("? ").append(unconfirmed(left.size(), left.size() == statements)).append(full ? ":" : ".").append('\n');
                if (full) for (JsonNode c : left) b.append("    ").append(plain(c.path("text").asText())).append(" — ").append(why(c)).append('\n');
            }
            if (statements == 0 && said.isEmpty()) b.append(Pages.t(QuickAnswer.SAID_SILENT)).append('\n');
        }
        String out = ranOutSaid(r);
        if (!out.isEmpty()) b.append(out).append('\n');
        String open = openSaid(r);
        if (!open.isEmpty()) b.append(open).append('\n');
        if (r.path("sources").size() > 0) {
            b.append(Pages.t("Pages:")).append('\n');
            for (JsonNode p : r.path("sources")) {
                b.append("  ").append(p.path("n").asInt()).append(". ").append(p.path("title").asText("").isBlank() ? "" : p.path("title").asText().strip() + " — ").append(p.path("url").asText(""));
                if (p.has("read") && !p.path("read").asBoolean()) b.append(" (").append(Pages.t("not read")).append(')');
                b.append('\n');
            }
        }
        if (r.has("took_ms")) b.append(closing(r)).append('\n');
        if (full) {
            int next = ranOut(r) ? nextSeconds(rec) : 0;
            boolean deeper = !check && r.path("deeper").isObject();
            if (next > 0 && deeper) b.append(Pages.t("Say “{0}” to give it {1} seconds, or “{2}”.", Pages.t("Try again with more time"), next, Pages.t("Research this in depth"))).append('\n');
            else if (next > 0) b.append(Pages.t("Say “{0}” to give it {1} seconds.", Pages.t("Try again with more time"), next)).append('\n');
            else if (deeper) b.append(Pages.t("For more, say “{0}”.", Pages.t("Research this in depth"))).append('\n');
        }
        return b.toString().strip();
    }

    /**
     * The reply as the web app and the phone page show it: each statement with its mark (a sign and words, never colour alone), opening on
     * a tap to the passage of its page and the page; what could not be confirmed folded under one line; what is open, the pages read, the
     * time and the cost; and under the latest reply ({@code latest}), to one who may act ({@code mayAct}), what to do next, as buttons that
     * say it in words ({@link Pages#PICK}).
     */
    static String html(JsonNode rec, String sessionId, boolean latest, boolean mayAct) {
        JsonNode r = rec.path("result");
        boolean check = rec.path("kind").asText().equals(CHECK);
        StringBuilder b = new StringBuilder("<div class=\"qa\">");
        if (r.has("help")) b.append("<p>").append(Pages.esc(r.path("help").path("text").asText(""))).append("</p>");
        String said = r.path("said").asText("");
        if (!said.isEmpty()) b.append("<p>").append(Pages.esc(saidOf(said))).append("</p>");
        if (check) {
            if (said.isEmpty() || r.path("claims").size() > 0) b.append("<p>").append(Pages.esc(counts(r.path("checked")))).append("</p>");
            for (JsonNode c : r.path("claims")) {
                String line = statement(draftSign(c), draftText(c), "");
                if (c.path("check").asText().equals(ClaimCheck.UNCITED)) { b.append("<p class=\"qa-st\">").append(line).append("</p>"); continue; }
                b.append("<details class=\"qa-st\"><summary>").append(line).append("</summary>");
                if (stood(c)) b.append("<blockquote>“").append(Pages.esc(c.path("quote").asText())).append("”</blockquote>");
                else b.append("<p class=\"k\">").append(Pages.esc(why(c))).append("</p>");
                b.append(link(sourceOf(r, c))).append("</details>");
            }
        } else {
            List<JsonNode> left = new ArrayList<>();
            int statements = r.path("claims").size();
            for (JsonNode c : r.path("claims")) {
                if (!stood(c)) { left.add(c); continue; }
                b.append("<details class=\"qa-st\"><summary>").append(statement("✓", plain(c.path("text").asText()), Pages.t("shown in its page's own words")))
                 .append("</summary><blockquote>“").append(Pages.esc(c.path("quote").asText())).append("”</blockquote>").append(link(sourceOf(r, c))).append("</details>");
            }
            if (!left.isEmpty()) {
                b.append("<details class=\"qa-more\"><summary>").append(statement("?", unconfirmed(left.size(), left.size() == statements), "")).append("</summary><ul>");
                for (JsonNode c : left) b.append("<li>").append(Pages.esc(plain(c.path("text").asText()))).append(" <span class=\"k\">— ").append(Pages.esc(why(c))).append("</span></li>");
                b.append("</ul></details>");
            }
            if (statements == 0 && said.isEmpty()) b.append("<p>").append(Pages.esc(Pages.t(QuickAnswer.SAID_SILENT))).append("</p>");
        }
        String out = ranOutSaid(r);
        if (!out.isEmpty()) b.append("<p>").append(Pages.esc(out)).append("</p>");
        String open = openSaid(r);
        if (!open.isEmpty()) b.append("<p class=\"k\">").append(Pages.esc(open)).append("</p>");
        if (check && r.path("sources").size() > 0) {
            List<String> pages = new ArrayList<>();
            for (JsonNode p : r.path("sources")) pages.add(p.path("read").asBoolean(false) ? link(p, false) : Pages.esc(pageSaid(p)) + " (" + Pages.esc(Pages.t("not read")) + ")");
            b.append("<p class=\"k\">").append(Pages.esc(Pages.t("Pages:"))).append(" ").append(String.join(" · ", pages)).append("</p>");
        }
        if (r.has("took_ms")) b.append("<p class=\"k\">").append(Pages.esc(closing(r))).append("</p>");
        if (latest && mayAct) {
            List<String> buttons = new ArrayList<>();
            // a second try is a quick answer or a draft check on its way: the page says so while it works, with the time it now has
            if (ranOut(r) && nextSeconds(rec) > 0) buttons.add(button(sessionId, Pages.t("Try again with more time"), waiting(check ? CHECK : QUICK, nextSeconds(rec))));
            if (!check && r.path("deeper").isObject()) buttons.add(button(sessionId, Pages.t("Research this in depth"), ""));
            if (!buttons.isEmpty()) b.append("<div class=\"qa-opts\">").append(String.join(" ", buttons)).append("</div>");
        }
        return b.append("</div>").toString();
    }

    /** A statement's line: its sign and its words apart, so the words wrap clear of the sign ({@code title}: what the sign says, or ""). */
    private static String statement(String sign, String words, String title) {
        return "<span class=\"qa-sign\"" + (title.isEmpty() ? "" : " title=\"" + Pages.esc(title) + "\"") + ">" + Pages.esc(sign) + "</span><span class=\"qa-text\">" + Pages.esc(words) + "</span>";
    }

    /** A page as a link under a statement; nothing for none. */
    private static String link(JsonNode p) { return p == null ? "" : "<p class=\"qa-src\">" + link(p, true) + "</p>"; }

    private static String link(JsonNode p, boolean whole) {
        String url = p.path("url").asText("");
        String said = Pages.esc(whole ? pageSaid(p) : p.path("n").asInt() + " · " + Pages.host(url));
        return url.matches("(?i)https?://\\S+") ? "<a href=\"" + Pages.esc(url) + "\" rel=\"noreferrer\" target=\"_blank\">" + said + "</a>" : said;
    }

    /**
     * A button that says its words as the person's answer, as the library's question's buttons do: never typed, so it gives no go-ahead.
     * {@code wait}: what the page says while what it asks for works ("" for the page's own line).
     */
    private static String button(String sessionId, String words, String wait) {
        return "<form class=\"inline page-say\" method=\"post\" action=\"/chat\"" + (wait.isEmpty() ? "" : " data-wait=\"" + Pages.esc(wait) + "\"")
                + "><input type=\"hidden\" name=\"session\" value=\"" + Pages.esc(sessionId) + "\"><input type=\"hidden\" name=\""
                + Pages.PICK + "\" value=\"1\"><input type=\"hidden\" name=\"say\" value=\"" + Pages.esc(words) + "\"><button class=\"btn quiet\">" + Pages.esc(words) + "</button></form>";
    }

    /**
     * The terminal commands' last line when the time ran out ({@code researchzosho quick} and {@code verify}): the command to type for more
     * time, whole, given twice the seconds it had (180 when it was given none, at most {@link QuickAnswer#MOST_SECONDS}); "" when the time
     * did not run out or it had the most already.
     */
    static String moreTimeCommand(JsonNode result, String command, int given) {
        if (!ranOut(result) || given >= QuickAnswer.MOST_SECONDS) return "";
        int next = given > 0 ? Math.min(QuickAnswer.MOST_SECONDS, 2 * given) : 180;
        return "To give it more time: " + command + " --seconds " + next + "\n";
    }
}
