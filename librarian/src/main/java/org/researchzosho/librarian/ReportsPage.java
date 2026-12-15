package org.researchzosho.librarian;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * /reports (0.8.5): the library's reports, newest first, from the menu. A box narrows them by words (then the best match comes first, each
 * report with the passage that holds the words, under its section, and a link that opens the report at those passages), and two days
 * narrow them to a span. Forty a page, with the link to the next forty, so the oldest report is reachable. The list is library_reports.
 */
final class ReportsPage {
    private ReportsPage() { }

    static final String PATH = "/reports";
    static final int PAGE = 40;
    private static final ObjectMapper M = new ObjectMapper();

    static String body(LibraryStore store, Patrons.Patron patron, Map<String, String> q) throws IOException {
        Patrons.check(store, patron, Patrons.Level.read);
        String words = q.getOrDefault("q", "").strip(), since = q.getOrDefault("since", "").strip(), before = q.getOrDefault("before", "").strip(), subject = q.getOrDefault("subject", "").strip();
        StringBuilder b = new StringBuilder();
        b.append("<form class=\"big\" method=\"get\" action=\"").append(PATH).append("\"><input name=\"q\" value=\"").append(Pages.esc(words)).append("\" placeholder=\"").append(Pages.esc(Pages.t("Words the report holds…"))).append("\" aria-label=\"").append(Pages.esc(Pages.t("Words the report holds…"))).append("\">")
         .append(" <label class=\"k\">").append(Pages.t("since the day")).append(" <input type=\"date\" name=\"since\" value=\"").append(Pages.esc(since)).append("\"></label>")
         .append(" <label class=\"k\">").append(Pages.t("before the day")).append(" <input type=\"date\" name=\"before\" value=\"").append(Pages.esc(before)).append("\"></label>");
        if (!subject.isEmpty()) b.append("<input type=\"hidden\" name=\"subject\" value=\"").append(Pages.esc(subject)).append("\">");
        b.append(" <button>").append(Pages.t("Narrow")).append("</button></form>");
        if ("1".equals(q.get("held")) && HeldBack.direct(patron)) return b.append(heldList(store)).toString();   // what is held back, as the person asked to see it
        ObjectNode a = M.createObjectNode();
        a.putObject("patron").put("did", patron.did()).put("name", patron.name()).put("runtime", patron.runtime());
        if (!words.isEmpty()) a.put("words", words);
        if (!since.isEmpty()) a.put("since", since);
        if (!before.isEmpty()) a.put("before", before);
        if (!subject.isEmpty()) a.put("subject", subject);
        if (q.containsKey("cursor")) a.put("cursor", q.get("cursor"));
        a.put("k", PAGE);
        ObjectNode r;
        try { r = new LibraryProtocol(store).reports(a); }
        catch (ProtocolError e) { return b.append("<p class=\"k\">").append(Pages.esc(e.getMessage())).append("</p>").toString(); }
        int total = r.path("total").asInt(), shown = r.path("reports").size(), from = a.path("cursor").asInt(0), partly = r.path("partly_total").asInt(0);
        if (!r.path("note").asText("").isEmpty()) b.append("<p class=\"k\">").append(Pages.esc(r.path("note").asText())).append("</p>");   // went by words this time: search by meaning is starting
        if (!r.path("instead_said").asText("").isEmpty()) b.append("<p class=\"k\">").append(Pages.esc(r.path("instead_said").asText())).append("</p>");   // a word no entry holds: the one it searched for instead
        b.append(Pages.offeredHtml(r, PATH + "?q=", words, subject.isEmpty() ? "" : "&subject=" + Pages.enc(subject)));   // a word only offered: one click lists by it
        b.append(heldLine(r, patron));
        boolean narrowed = !words.isEmpty() || !since.isEmpty() || !before.isEmpty() || !subject.isEmpty();
        if (total == 0 && partly > 0) {   // none holds every word: say so, then the ones that hold some of them, apart
            b.append("<p>").append(Pages.t("No report holds every one of these words.")).append(" <a href=\"/search?q=").append(Pages.enc(words)).append("\">").append(Pages.t("Search everything the library holds")).append("</a></p>");
            return b.append(partlyHtml(r, words)).toString();
        }
        if (total == 0) {
            if (!narrowed && r.path("held_back").path("reports").asInt(0) > 0) return b.toString();   // every report is held back: the line above says so
            if (!narrowed) return b.append("<p class=\"k\">").append(Pages.t("No reports yet. Say “Find out …” in the chat, and the report it files is the first row here.")).append("</p>").toString();
            b.append("<p>").append(Pages.t("No report holds these words or falls on those days.")).append(" <a href=\"").append(PATH).append("\">").append(Pages.t("All of them")).append("</a>");
            if (!words.isEmpty()) b.append(" · <a href=\"/search?q=").append(Pages.enc(words)).append("\">").append(Pages.t("Search everything the library holds")).append("</a>");
            return b.append("</p>").toString();
        }
        b.append("<p class=\"k\">").append(words.isEmpty() ? Chrome.now().n(total, "1 report, newest first.", "{0} reports, newest first.") : aboutAndMentions(r.path("about_total").asInt(total), r.path("mentions_total").asInt(0), Pages.esc(words)));
        if (!subject.isEmpty()) b.append(" ").append(Pages.t("in the subject {0}", "<b>" + Pages.esc(subject) + "</b>"));
        if (shown < total) b.append(" ").append(Pages.t("{0} to {1} shown.", from + 1, from + shown));
        if (narrowed) b.append(" <a href=\"").append(PATH).append("\">").append(Pages.t("All of them")).append("</a>");
        b.append("</p><ol class=\"hits\" start=\"").append(from + 1).append("\">");
        for (JsonNode o : r.path("reports")) b.append("<li>").append(row(o, words)).append("</li>");
        b.append("</ol>");
        if (r.hasNonNull("next_cursor")) {
            StringBuilder more = new StringBuilder(PATH + "?cursor=" + Pages.enc(r.get("next_cursor").asText()));
            if (!words.isEmpty()) more.append("&q=").append(Pages.enc(words));
            if (!since.isEmpty()) more.append("&since=").append(Pages.enc(since));
            if (!before.isEmpty()) more.append("&before=").append(Pages.enc(before));
            if (!subject.isEmpty()) more.append("&subject=").append(Pages.enc(subject));
            b.append("<p><a href=\"").append(Pages.esc(more.toString())).append("\">").append(Pages.t("Older reports")).append("</a></p>");
        }
        if (partly > 0) b.append(partlyHtml(r, words));
        return b.toString();
    }

    /**
     * The line a list of reports carries when it left held reports out ({@link HeldBack}): how many and what their runs let in, and for the
     * person a link to the list of them; "" when none is held back.
     */
    static String heldLine(JsonNode r, Patrons.Patron patron) {
        JsonNode h = r.path("held_back");
        if (!h.isObject() || h.path("reports").asInt(0) <= 0) return "";
        List<String> cats = new ArrayList<>(); for (JsonNode c : h.path("let_in")) cats.add(c.asText());
        String how = HeldBack.direct(patron) ? "<a href=\"" + PATH + "?held=1\">" + Pages.t("See what is held back") + "</a>" : "";
        return "<p class=\"notice\">" + HeldBack.line(h.path("reports").asInt(), cats, how, Chrome.now()) + "</p>";
    }

    /** The held reports, each with what its run let in, newest first; each opens on its own page. */
    static String heldList(LibraryStore store) throws IOException {
        Chrome c = Chrome.now();
        List<HeldBack.Held> held = HeldBack.reports(store);
        StringBuilder b = new StringBuilder("<h2>").append(Pages.t("Held back")).append("</h2>");
        if (held.isEmpty()) return b.append("<p class=\"k\">").append(Pages.t("Nothing is held back: no research run let in what the library leaves out by default.")).append("</p>").toString();
        b.append("<p class=\"k\">").append(Pages.t("Held back: what these runs filed is not handed to a later run, the chat, another program, the nightly work, an export or a shared view; a run that lets in the same is given it. Each opens by its id:")).append("</p><ol class=\"hits\">");
        for (HeldBack.Held h : held) {
            Investigation inv = store.investigation(h.id());
            if (inv == null) continue;
            b.append("<li><a href=\"/entry/").append(Pages.enc(h.id())).append("\">").append(Pages.esc(Acquisitions.compress(inv.title(), 140))).append("</a> <span class=\"k\">")
             .append(Pages.esc(EarlierRuns.dateOf(inv.recordedAt()))).append(" · ").append(Pages.esc(HeldBack.words(h.letIn(), c))).append("</span></li>");
        }
        return b.append("</ol>").toString();
    }

    /** The reports that hold only some of the words, under a line that says so: the best of them, apart from the list. */
    static String partlyHtml(JsonNode r, String words) {
        StringBuilder b = new StringBuilder("<h2>").append(Pages.t("These hold only some of the words:")).append("</h2><ol class=\"hits\">");
        for (JsonNode o : r.path("partly")) b.append("<li>").append(row(o, words)).append("</li>");
        return b.append("</ol>").toString();
    }

    /** One report: its question as the link, its day, id, mode, state and claims; with words the passage that holds them under its section. */
    /**
     * The list's first line with words (0.8.5): how many reports are about them (their question), then how many more mention them (a
     * section), or only the half there is: "3 reports are about “heat pumps”; 2 more mention it." {@code w} as it is to be shown.
     */
    static String aboutAndMentions(int about, int mentions, String w) {
        if (about == 0) return mentions == 1 ? Pages.t("1 report mentions “{0}”.", w) : Pages.t("{0} reports mention “{1}”.", mentions, w);
        if (mentions == 0) return about == 1 ? Pages.t("1 report is about “{0}”.", w) : Pages.t("{0} reports are about “{1}”.", about, w);
        if (about == 1) return mentions == 1 ? Pages.t("1 report is about “{0}”; 1 more mentions it.", w) : Pages.t("1 report is about “{0}”; {1} more mention it.", w, mentions);
        return mentions == 1 ? Pages.t("{0} reports are about “{1}”; 1 more mentions it.", about, w) : Pages.t("{0} reports are about “{1}”; {2} more mention it.", about, w, mentions);
    }

    static String row(JsonNode o, String words) {
        String id = o.path("id").asText();
        StringBuilder b = new StringBuilder(Pages.idLink(id, o.path("title").asText()));
        b.append(" <span class=\"k\">").append(Pages.esc(Chrome.now().day(o.path("day").asText()))).append(" · ").append(Pages.esc(Remote.shortId(id)));
        if (o.hasNonNull("field")) b.append(" · ").append(Pages.esc(Pages.t("{0} mode", o.path("field").asText())));
        if (o.path("draft").asBoolean(false)) b.append(" · ").append(Pages.badge("draft"));
        b.append(" · ").append(Pages.esc(Chrome.now().n(o.path("claims").asInt(), "1 claim", "{0} claims")));
        if (o.path("kept_in").size() > 0) {
            StringBuilder l = new StringBuilder();
            for (JsonNode x : o.path("kept_in")) l.append(l.isEmpty() ? "" : ", ").append(Chrome.now().languageName(x.asText()));
            b.append(" · ").append(Pages.esc(Pages.t("also in {0}", l.toString())));
        }
        if ("all but one".equals(o.path("holds").asText())) b.append(" <span class=\"k\">· ").append(Pages.esc(Pages.t("holds all but one of the words"))).append("</span>");
        b.append("</span>");
        if (o.hasNonNull("passage")) {
            b.append("<br><span class=\"snip\">").append(o.path("section").asText("").isEmpty() ? "" : "<b>" + Pages.esc(o.path("section").asText()) + ":</b> ").append(Pages.esc(o.path("passage").asText())).append("</span>")
             .append(" <a class=\"k\" href=\"/entry/").append(Pages.enc(id)).append("?find=").append(Pages.enc(words)).append("\">").append(Pages.t("every passage that holds the words")).append("</a>");
        } else if ("translation".equals(o.path("matched_in").asText())) b.append("<br><span class=\"k\">").append(Pages.t("The words are in a translation the library keeps of it.")).append("</span>");
        return b.toString();
    }
}
