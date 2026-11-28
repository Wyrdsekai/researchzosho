package org.researchzosho.librarian;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * A report as the search index keeps it (0.8.5): its QUESTION, and its SECTIONS, each a "## " heading of its body with the text under
 * it, cut as {@code library_get section=} and {@link Passages} cut it. Before, the index held a report as one text with one vector of its
 * first 6,000 characters, so a search could not tell a report about a subject from one that mentions it, could not say which section says
 * a thing, and matched a long report whose words lie far apart.
 *
 * <p>The question is the title and the "## Question" section. A section is searched by words whole, with its report's question beside it,
 * since a section of a report about a subject seldom names the subject; for search by meaning it is cut into PARTS within what the search
 * model takes, each embedded as the question, the heading and the part. The sections are of four kinds: the write-up's own, the prose the
 * run adds (the workers' findings, what was found and left out, how each point was checked), the evidence table and the lists of where the
 * run looked. The last two are searched by words alone: the table quotes the saved pages, which have vectors of their own, and a list of
 * addresses has no meaning to embed. On 23 reports of real research runs (2026-11-27) a report averaged 12,650 tokens: the workers'
 * findings 38 %, the write-up 26 %, the lists 15 %, the evidence table 14 %, the other prose the run adds 5 %, the question 1 %.
 */
final class ReportSections {
    private ReportSections() { }

    /** The kinds of section, by what wrote them; their weight in the search's ranking, and whether their parts get vectors. */
    enum Kind {
        OWN("own", 1.0, true), PROSE("prose", 0.92, true), EVIDENCE("evidence", 0.92, false), LIST("list", 0.85, false);
        final String word; final double weight; final boolean vectors;
        Kind(String word, double weight, boolean vectors) { this.word = word; this.weight = weight; this.vectors = vectors; }
        static Kind of(String word) { for (Kind k : values()) if (k.word.equals(word)) return k; return OWN; }
    }

    /** One section: its number in the report (from 1), its heading ("" for text before the first), its kind, its text. */
    record Section(int number, String heading, Kind kind, String text) { }

    /** One part of a section, for its vector: the section's number, the part's number in it (from 1), and its text. */
    record Part(Section section, int number, String text) { }

    /** A report cut: its title, its question (the first paragraph of its "## Question" section: the question as asked) and its sections. */
    record Cut(String title, String question, List<Section> sections) {
        /** What a section is searched by words with: the report's title and question, then the heading and the section's text. */
        String words(Section s) { return title + "\n" + question + "\n" + s.heading() + "\n" + s.text(); }
        /** The question as the search model reads it: the question asked (cut at {@link #QUESTION_CHARS}), or the title when the report records none. */
        String asked() { String a = question.isBlank() ? title : question; return a.length() > QUESTION_CHARS ? a.substring(0, QUESTION_CHARS) : a; }
        /** What a part is embedded as: the question, the heading, the part. Never longer than the search model's cut. */
        String embedded(Part p) { return context(this) + "\n" + p.section().heading() + "\n" + p.text(); }
        /** The parts of every section whose kind has vectors, each within {@link LibrarianIndex#CHUNK_TOKENS} and the model's cut. */
        List<Part> parts() {
            List<Part> out = new ArrayList<>();
            for (Section s : sections) {
                if (!s.kind().vectors) continue;
                int room = Embeddings.MAX_CHARS - context(this).length() - s.heading().length() - 2;
                int n = 0;
                for (String t : cut(s.text(), LibrarianIndex.CHUNK_TOKENS, room)) { n++; if (t.length() >= MIN_PART_CHARS) out.add(new Part(s, n, t)); }
            }
            return out;
        }
    }

    /**
     * The shortest part that gets a vector of its own: a heading and a line, a mark, is near every question by meaning, so it is searched
     * by its words alone (its section's words entry holds it) and its report by meaning through its question. On 23 reports of real runs
     * 3 of 364 parts were shorter (one line each); the shortest text sent for a vector, the question in front, was 125 characters.
     */
    static final int MIN_PART_CHARS = 80;

    /** The most of the question a part carries beside it: a question with a long note under it is cut there. */
    static final int QUESTION_CHARS = 1200;

    static String context(Cut c) { return c.asked().strip(); }

    private static final Pattern HEADING = Pattern.compile("(?m)^(?=## )");

    /** The report cut into its question and sections. A section with no words is left out. */
    static Cut of(Investigation inv) {
        String title = inv.title() == null ? "" : inv.title().strip();
        String body = inv.body() == null ? "" : inv.body();
        String question = "";
        List<Section> sections = new ArrayList<>();
        int n = 0;
        for (String part : HEADING.split(body)) {
            String heading = "", text = part;
            if (part.startsWith("## ")) {
                int nl = part.indexOf('\n');
                heading = (nl < 0 ? part : part.substring(0, nl)).substring(3).strip();
                text = nl < 0 ? "" : part.substring(nl + 1);
            }
            text = text.strip();
            String h = heading.toLowerCase(Locale.ROOT);
            if (h.equals("question")) { if (question.isEmpty()) question = text.split("\\n\\s*\\n", 2)[0].strip(); continue; }   // the question as asked: the lines a run adds under it (its model and tokens, the limits asked for) are no part of it
            if (text.isEmpty()) continue;
            sections.add(new Section(++n, heading, kindOf(h), text));
        }
        return new Cut(title, question, sections);
    }

    /** A heading's kind (lower case), as {@link Passages} reads headings. */
    static Kind kindOf(String h) {
        if (h.equals("evidence") || h.startsWith("evidence ") || h.startsWith("evidence (")) return Kind.EVIDENCE;
        if (Passages.isList(h)) return Kind.LIST;
        if (Passages.addedByTheRun(h)) return Kind.PROSE;
        return Kind.OWN;
    }

    /**
     * A text cut into parts of at most {@code maxTokens} (estimated as the index estimates them) and {@code maxChars}: paragraphs together
     * while they fit; a longer paragraph cut at its sentence ends, a table or a list at its lines, and what is still too long at a fixed
     * length, at a space where there is one. So no part is ever longer than the search model's cut, which would embed its head alone.
     */
    static List<String> cut(String text, int maxTokens, int maxChars) {
        List<String> out = new ArrayList<>();
        if (text == null || text.isBlank()) return out;
        int chars = Math.max(200, maxChars);
        List<String> units = new ArrayList<>();
        for (String para : text.split("\\n\\s*\\n")) {
            String p = para.strip();
            if (p.isEmpty()) continue;
            if (fits(p, maxTokens, chars)) { units.add(p); continue; }
            for (String piece : rowsOrSentences(p)) {
                if (fits(piece, maxTokens, chars)) units.add(piece);
                else units.addAll(fixed(piece, maxTokens, chars));
            }
        }
        StringBuilder cur = new StringBuilder();
        for (String u : units) {
            String sep = cur.length() == 0 ? "" : u.startsWith("|") || u.matches("^([-*+]|\\d+[.)]) .*") ? "\n" : "\n\n";
            if (cur.length() > 0 && !fits(cur + sep + u, maxTokens, chars)) { out.add(cur.toString()); cur.setLength(0); sep = ""; }
            cur.append(sep).append(u);
        }
        if (cur.length() > 0) out.add(cur.toString());
        return out;
    }

    private static boolean fits(String s, int maxTokens, int maxChars) { return s.length() <= maxChars && LibrarianIndex.estTokens(s) <= maxTokens; }

    private static final Pattern SENTENCE = Pattern.compile("[^.!?。！？]+[.!?。！？]+[\"')\\]]*\\s*|[^.!?。！？]+$");

    /** A paragraph's lines when it is a table or a list (or has lines at all), else its sentences. */
    private static List<String> rowsOrSentences(String p) {
        List<String> out = new ArrayList<>();
        String[] lines = p.split("\\n");
        if (lines.length > 1) { for (String l : lines) if (!l.isBlank()) out.add(l.strip()); return out; }
        Matcher m = SENTENCE.matcher(p);
        while (m.find()) { String s = m.group().strip(); if (!s.isEmpty()) out.add(s); }
        return out.isEmpty() ? List.of(p) : out;
    }

    /** The last resort: a fixed length, cut at a space in its last fifth where there is one. */
    private static List<String> fixed(String s, int maxTokens, int maxChars) {
        List<String> out = new ArrayList<>();
        String rest = s;
        while (!rest.isEmpty()) {
            if (fits(rest, maxTokens, maxChars)) { out.add(rest); break; }
            int end = Math.min(rest.length(), maxChars);
            while (end > 1 && LibrarianIndex.estTokens(rest.substring(0, end)) > maxTokens) end -= Math.max(1, end / 10);
            int sp = rest.lastIndexOf(' ', end);
            if (sp > end * 4 / 5) end = sp;
            out.add(rest.substring(0, end).strip());
            rest = rest.substring(end).strip();
        }
        return out;
    }

    /** A short hash of a text: what tells a vector made before for the same text, so it is not made again. */
    static String hash(String text) {
        try {
            byte[] d = MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(d, 0, 12);
        } catch (NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
    }
}
