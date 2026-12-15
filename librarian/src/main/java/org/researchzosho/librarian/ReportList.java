package org.researchzosho.librarian;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The library's reports as a list (0.8.5): every research run's write-up, newest first, narrowed by words (then best match first), by the
 * day it was written and by subject, so that any report of the library, the oldest among them, can be found again by a person or a model.
 * Before, the runs list showed only the newest runs of every kind and a search by words returned reports among the saved pages they were
 * written from. A report is one file, whatever languages it is read in: a translation the library keeps is matched by its words and the
 * report is listed once.
 */
final class ReportList {
    private ReportList() { }

    private static final ObjectMapper M = new ObjectMapper();

    /**
     * One report on the list: the report, how well it matched the words (0 without words), whether its question holds them (every telling
     * word: the report is ABOUT them; for a report the index holds in an older form, half of them or more, as before), whether it holds
     * every telling word ({@link LibrarianIndex#holdingEvery}; true without words), and whether only a kept translation held them; and,
     * from the index (0.8.5), where they are ({@code question}, or {@code section}: the report MENTIONS them there; "" when the index
     * cannot say) with that section's heading and passage ("" when none).
     */
    record Row(Investigation report, double score, boolean inQuestion, boolean holdsEvery, boolean byTranslation, String matchedIn, String section, LibrarianIndex.Match where, boolean allButOne) {
        Row(Investigation report, double score, boolean inQuestion, boolean holdsEvery, boolean byTranslation) { this(report, score, inQuestion, holdsEvery, byTranslation, "", "", null, false); }
        /** The passage of the section that holds the words, worked out when the row is shown; "" when no section holds them. */
        String passage() { return where == null || !"section".equals(where.in()) ? "" : where.passage(); }
    }

    /** What narrows the list: words, the first day and the day before which it ends (null for none), a subject ("" for any). */
    record Narrow(String words, LocalDate since, LocalDate before, String subject) {
        Narrow { words = words == null ? "" : words.strip(); subject = subject == null ? "" : subject.strip(); }
        boolean byWords() { return !words.isEmpty(); }
    }

    /**
     * Every report of the library a list shows, newest first (by the time it was written, then by its number): the reports a run that let
     * in what the library leaves out by default filed are not among them ({@link HeldBack}); {@link #held} counts them, for the line that
     * says so, and each opens by its id as before.
     */
    static List<Investigation> all(LibraryStore store) throws IOException {
        List<Investigation> out = new ArrayList<>();
        Path dir = store.investigationsDir();
        if (!Files.isDirectory(dir)) return out;
        List<Path> files;
        HeldBack.Ledger held = HeldBack.ledger(store);
        try (var l = Files.list(dir)) { files = l.filter(p -> p.getFileName().toString().matches("I-\\d+-.+\\.md") && held.report(p.getFileName().toString().replaceFirst("\\.md$", "")).isEmpty()).toList(); }
        for (Path p : files) {
            try { out.add(Investigation.parse(Files.readString(p, StandardCharsets.UTF_8))); }
            catch (IOException | RuntimeException unreadable) { /* the scan's problem list says so; not a report to list */ }
        }
        out.sort(Comparator.comparing(Investigation::recordedAt, Comparator.reverseOrder()).thenComparing(Investigation::id, Comparator.reverseOrder()));
        return out;
    }

    /** The reports a list leaves out because they are held back, whose files are there: how many, and what their runs let in. */
    record Held(int reports, Set<String> letIn) { }
    static Held held(LibraryStore store) {
        HeldBack.Ledger l = HeldBack.ledger(store);
        int n = 0; Set<String> cats = new TreeSet<>();
        for (String id : l.reports()) { Path f = LibraryStore.under(store.investigationsDir(), id + ".md"); if (f != null && Files.exists(f)) { n++; cats.addAll(l.report(id)); } }
        return new Held(n, cats);
    }

    /** The day a report was written, where the library is. */
    static LocalDate day(Investigation inv) {
        String at = inv.recordedAt() == null ? "" : inv.recordedAt().strip();
        try { return LocalDate.ofInstant(Instant.parse(at), ZoneId.systemDefault()); }
        catch (DateTimeParseException notAnInstant) {
            try { return LocalDate.parse(at.length() >= 10 ? at.substring(0, 10) : at); } catch (DateTimeParseException none) { return null; }
        }
    }

    private static final Pattern AGO = Pattern.compile("(\\d{1,4})\\s*(d|days?|w|weeks?|m|months?)(\\s+ago)?");

    /**
     * A day as a person or a model gives it: 2026-11-20, 2026-11 (its first day), or a time ago (7 days, 2 weeks, 3 months, 7d); null when
     * nothing was given. {@code what} names the argument for the sentence that refuses anything else.
     */
    static LocalDate parseDay(String given, String what, LocalDate today) {
        String s = given == null ? "" : given.strip().toLowerCase(Locale.ROOT);
        if (s.isEmpty()) return null;
        try {
            if (s.matches("\\d{4}-\\d{2}-\\d{2}")) return LocalDate.parse(s);
            if (s.matches("\\d{4}-\\d{2}")) return LocalDate.parse(s + "-01");
            if (s.matches("\\d{4}-\\d{2}-\\d{2}t.*")) return LocalDate.ofInstant(Instant.parse(s.toUpperCase(Locale.ROOT)), ZoneId.systemDefault());
        } catch (DateTimeParseException e) { /* refused below */ }
        Matcher m = AGO.matcher(s);
        if (m.matches()) {
            int n = Integer.parseInt(m.group(1));
            return switch (m.group(2).charAt(0)) { case 'w' -> today.minusWeeks(n); case 'm' -> today.minusMonths(n); default -> today.minusDays(n); };
        }
        throw ProtocolError.invalidArgs(what + " is a day, such as 2026-11-20 or 2026-11, or a time ago, such as 7 days, 2 weeks or 3 months. \"" + given.strip() + "\" is none of them.");
    }

    /**
     * The reports that pass, in the list's order: without words newest first; with words the ones whose text holds them by the search's own
     * floor (the share of the words a long text must hold), best match first, then those only a kept translation holds them in.
     */
    static List<Row> list(LibraryStore store, Narrow n) throws IOException {
        return list(store, n, new LibrarianIndex(store).reranker(Reranker.none()));
    }

    /**
     * The same through {@code index}, which the caller then asks whether the list went by words although search by meaning is set
     * ({@link LibrarianIndex#byWordsSaid}). With words the reports match as a search kept to reports matches them ({@link LibrarianIndex#found}):
     * by words, and by meaning when a search model answers, which costs one vector of the words; without words the index is not asked.
     */
    static List<Row> list(LibraryStore store, Narrow n, LibrarianIndex index) throws IOException {
        List<Investigation> all = all(store);
        Map<String, Investigation> byId = new LinkedHashMap<>();
        for (Investigation inv : all) byId.put(inv.id(), inv);
        List<Row> rows = new ArrayList<>();
        if (!n.byWords()) for (Investigation inv : all) rows.add(new Row(inv, 0, false, true, false));
        else {
            // matched as a search kept to reports matches them (0.8.5): by words, and by meaning when the search model answers
            Set<String> seen = new HashSet<>();
            List<String> terms = Passages.terms(n.words());
            LibrarianIndex.Found found = index.found(n.words(), Math.max(LibraryProtocol.POOL, all.size()), null, Set.of("investigation"));
            List<LibrarianIndex.Hit> hits = found.hits();
            Map<String, LibrarianIndex.Match> every = found.matches();
            for (LibrarianIndex.Hit h : hits) {
                Investigation inv = byId.get(h.id());
                if (inv == null || !seen.add(inv.id())) continue;
                LibrarianIndex.Match m = every.get(inv.id());
                boolean byForm = m != null && !"text".equals(m.in());   // the index says where: the question, or one section
                rows.add(new Row(inv, h.score(), byForm ? m.about() : inQuestion(inv, terms), m != null, false,
                        byForm ? m.in() : "", byForm ? m.section() : "", byForm ? m : null, m == null && found.allButOne().contains(inv.id())));
            }
            // the reports that hold every word first, among them the ones whose own question holds the words; then those that hold all but one
            // of three words or more; each group in the search's order
            rows.sort(Comparator.comparing((Row r) -> !r.holdsEvery()).thenComparing(r -> !r.allButOne()).thenComparing(r -> !r.inQuestion()));
            Set<String> translated = translatedIds(store);
            List<Row> byTranslation = new ArrayList<>();
            for (Investigation inv : all) {   // every word in a translation the library keeps: the report once, after the ones its own text holds them in
                if (seen.contains(inv.id()) || !translated.contains(inv.id())) continue;
                double best = 0;
                for (String text : translations(store, inv.id()).values()) best = Math.max(best, Passages.share(text, terms));
                if (best >= 1.0 && seen.add(inv.id())) byTranslation.add(new Row(inv, 0, false, true, true));
            }
            int firstPartial = 0; while (firstPartial < rows.size() && rows.get(firstPartial).holdsEvery()) firstPartial++;
            rows.addAll(firstPartial, byTranslation);
        }
        List<Row> out = new ArrayList<>();
        Map<String, Set<String>> subjects = n.subject().isEmpty() ? Map.of() : subjectsOfReports(store, all);
        for (Row r : rows) {
            LocalDate d = day(r.report());
            if (n.since() != null && (d == null || d.isBefore(n.since()))) continue;
            if (n.before() != null && (d == null || !d.isBefore(n.before()))) continue;
            if (!n.subject().isEmpty() && !subjects.getOrDefault(r.report().id(), Set.of()).contains(n.subject())) continue;
            out.add(r);
        }
        return out;
    }

    /** Whether a report's question holds the words: half of them or more, cut as the index cuts them. */
    static boolean inQuestion(Investigation inv, List<String> terms) { return !terms.isEmpty() && Passages.share(inv.title(), terms) >= 0.5; }

    /** The subjects of each report: those of the claims it filed. */
    static Map<String, Set<String>> subjectsOfReports(LibraryStore store, List<Investigation> reports) throws IOException {
        Map<String, Set<String>> byClaim = new LinkedHashMap<>();
        for (Finding f : store.scanFindings().findings()) byClaim.put(f.id(), new TreeSet<>(f.subjects()));
        Map<String, Set<String>> out = new LinkedHashMap<>();
        for (Investigation inv : reports) {
            Set<String> s = new TreeSet<>();
            for (String f : inv.findings()) s.addAll(byClaim.getOrDefault(f, Set.of()));
            out.put(inv.id(), s);
        }
        return out;
    }

    /** The reports the library keeps a translation of, by id, from one look at the folder. */
    static Set<String> translatedIds(LibraryStore store) {
        Set<String> out = new HashSet<>();
        Path dir = store.root().resolve("translations");
        if (!Files.isDirectory(dir)) return out;
        try (var l = Files.list(dir)) {
            for (Path p : l.toList()) { Matcher m = TRANSLATION.matcher(p.getFileName().toString()); if (m.matches()) out.add(m.group(1)); }
        } catch (IOException e) { /* none known */ }
        return out;
    }

    /** A report's translation's file name: the report's id, the language's code, json. */
    private static final Pattern TRANSLATION = Pattern.compile("(I-\\d+-[a-z0-9-]+)\\.([a-z]{2,3}(?:-[a-z0-9]{2,8})?)\\.json");

    /** The languages a report is kept in besides the one it was written in, as codes. */
    static List<String> keptIn(LibraryStore store, String id) { return new ArrayList<>(translations(store, id).keySet()); }

    /** The translations the library keeps of a report: each language's words, as one text. */
    static Map<String, String> translations(LibraryStore store, String id) {
        Map<String, String> out = new LinkedHashMap<>();
        Path dir = store.root().resolve("translations");
        if (!Files.isDirectory(dir)) return out;
        List<Path> files;
        try (var l = Files.list(dir)) { files = l.filter(p -> { String f = p.getFileName().toString(); return f.startsWith(id + ".") && f.endsWith(".json"); }).sorted().toList(); }
        catch (IOException e) { return out; }
        for (Path p : files) {
            String f = p.getFileName().toString();
            String lang = f.substring(id.length() + 1, f.length() - ".json".length());
            if (lang.isEmpty() || lang.contains(".")) continue;
            try {
                JsonNode j = M.readTree(Files.readString(p, StandardCharsets.UTF_8));
                StringBuilder b = new StringBuilder();
                for (JsonNode w : j.path("words")) b.append(w.asText("")).append("\n\n");
                out.put(lang, b.toString());
            } catch (IOException | RuntimeException unreadable) { /* not a translation to match */ }
        }
        return out;
    }
}
