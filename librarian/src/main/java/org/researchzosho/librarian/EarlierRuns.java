package org.researchzosho.librarian;

import java.io.BufferedReader;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The earlier research of a library on a run's own question, whose workers' reports the run's write-up reads beside its own (2026-12-14).
 * One run states 20 to 29 of a 50-fact key, a different set each time, and a second run on the same question went after what the first
 * lacked and dropped what the first had, its report being written from its own workers' reports alone; written from both runs' reports
 * together, in parts, the answer stated 29 and 36 of the facts.
 *
 * <p>An earlier run is a report of the library ({@code investigations/}) whose question is the run's question, the same words once case and
 * runs of white space are set aside ({@link #sameQuestion}); whose run was of the same fields ({@link Fields#ofRun}); whose run let in
 * nothing that this run does not ({@link HeldBack#gives}, the one check); and that holds its workers' reports ({@link #reportsIn}). A report in any
 * state counts: one held as a draft or cut off in its write-up still holds its research. The newest {@link #AT_MOST} are read, the newest
 * first.
 */
final class EarlierRuns {
    private EarlierRuns() { }

    /** The most earlier runs a write-up reads beside its own. */
    static final int AT_MOST = 2;

    /** The heading of a report's workers' reports, as the filing writes it ({@link Acquisitions#admit}). */
    static final String WORKERS_HEADING = "## Worker findings (fan sub-investigations, verbatim)";

    /** The line an earlier run's report carries, under its SUB-QUESTION line, in what the writer is shown. */
    static final String FROM = "FROM AN EARLIER RUN ON THIS QUESTION: ";

    /**
     * What a writer is told when the reports of an earlier run are among its evidence: where the reports give different figures or rules
     * for one thing, each is written with its source. Two runs that read different editions of one rulebook were made into one figure
     * (2026-12-14, both of the facts a two-run write-up stated wrongly).
     */
    static final String RULE = "\n\nTHE REPORTS OF MORE THAN ONE RUN. Some of the workers' reports come from an earlier run on this question, each with a line "
            + "under its sub-question that starts " + FROM.strip().replaceAll(":$", "") + " and names its report and the date it was filed; the two runs may have read "
            + "different editions, dates or places. Where two "
            + "reports give different figures or rules for one thing, write each figure or rule with its own source number and say which source is "
            + "the newer or the official one, so that the report keeps the two apart.";

    /** The sentence under a report's question that names the earlier research it was written from, as a person reads it and a program reads it back ({@link #readBack}). */
    static final String SENTENCE = "This report was written from this run's research and from earlier research on the same question: ";

    /** One earlier run: its report's id, the date its report was filed, and its workers' reports as its report keeps them. */
    record Run(String id, String date, List<String> reports) {
        /** The report's number in the library, which grows with each report filed. */
        int number() { Matcher m = Pattern.compile("^I-(\\d+)").matcher(id); return m.find() ? Integer.parseInt(m.group(1)) : 0; }
        /** Its reports as a writer is shown them: each its SUB-QUESTION line, then the line that names this report and its date, then the rest. */
        List<String> marked() {
            List<String> out = new ArrayList<>();
            for (String r : reports) { int nl = r.indexOf('\n'); out.add(nl < 0 ? r + "\n" + line() : r.substring(0, nl) + "\n" + line() + r.substring(nl)); }
            return out;
        }
        String line() { return FROM + "report " + id + ", filed " + date + "."; }
        /** "report I-0012-… of 2026-12-10", as the sentence and the log name it. */
        String named() { return "report " + id + " of " + date; }
    }

    /** An earlier run on the question that is not read, and why, in words a person reads. */
    record Left(Run run, String why) { }

    /** What the library holds: the runs a write-up may read, the newest first, and the ones on the question it may not, each with why. */
    record Found(List<Run> runs, List<Left> left) {
        static final Found NONE = new Found(List.of(), List.of());
    }

    /**
     * The earlier runs on {@code ask}'s question in {@code store}: at most {@link #AT_MOST}, the newest first. A run that let in what this
     * one does not is left out, and said. Nothing for no library, and nothing when the library cannot be read.
     */
    static Found find(LibraryStore store, Researcher.Ask ask) {
        if (store == null || ask == null || normal(ask.question()).isEmpty()) return Found.NONE;
        Path dir = store.investigationsDir();
        if (!Files.isDirectory(dir)) return Found.NONE;
        try {
            Set<String> kind = kindOf(ask);
            Map<String, Set<String>> fieldsOf = Fields.runs(store);
            Set<String> allowed = HeldBack.categories(ask.allow());
            HeldBack.Ledger held = HeldBack.ledger(store);   // the one check: what the run that filed a report let in (HeldBack)
            List<Run> runs = new ArrayList<>();
            List<Left> left = new ArrayList<>();
            List<Path> files;
            try (var list = Files.list(dir)) { files = list.filter(p -> p.getFileName().toString().endsWith(".md")).toList(); }
            for (Path p : files) {
                if (!sameQuestion(questionOf(head(p)), ask.question())) continue;   // most reports: read no further than their question
                Investigation inv;
                try { inv = Investigation.parse(Files.readString(p, StandardCharsets.UTF_8)); } catch (IOException | RuntimeException e) { continue; }
                if (!sameQuestion(questionOf(inv.body()), ask.question())) continue;
                Set<String> theirs = new LinkedHashSet<>(); for (String f : fieldsOf.getOrDefault(inv.id(), Set.of())) theirs.add(f.toLowerCase(Locale.ROOT));
                if (!theirs.equals(kind)) continue;   // a run of other fields is another kind of run
                List<String> reports = reportsIn(inv.body());
                if (reports.isEmpty()) continue;
                Run run = new Run(inv.id(), dateOf(inv.recordedAt()), reports);
                Set<String> letIn = held.report(inv.id());
                if (!HeldBack.gives(allowed, letIn)) {
                    List<String> more = letIn.stream().filter(a -> !allowed.contains(a)).toList();
                    left.add(new Left(run, "that run let in " + ContentOffer.described(more) + ", which this run does not")); continue;
                }
                runs.add(run);
            }
            runs.sort(Comparator.comparingInt(Run::number).reversed());
            left.sort(Comparator.comparingInt((Left l) -> l.run().number()).reversed());
            return new Found(List.copyOf(runs.subList(0, Math.min(AT_MOST, runs.size()))), List.copyOf(left));
        } catch (IOException | RuntimeException e) {
            return Found.NONE;   // an unreadable library is one with no earlier research, never a run that fails
        }
    }

    /** The kind of run: the fields its ask named, as the filing records them ({@link Fields#record}). */
    static Set<String> kindOf(Researcher.Ask ask) {
        Set<String> out = new LinkedHashSet<>();
        for (String f : ask.fields()) { Profile p = Profiles.named(f); if (p != null) out.add(p.name().toLowerCase(Locale.ROOT)); }
        return out;
    }

    /** The beginning of a report's file, enough to hold its question: a report is read whole only when its question is the run's. */
    static String head(Path p) {
        char[] buf = new char[HEAD_CHARS];
        try (BufferedReader r = Files.newBufferedReader(p, StandardCharsets.UTF_8)) {
            int n = 0, got;
            while (n < buf.length && (got = r.read(buf, n, buf.length - n)) > 0) n += got;
            return new String(buf, 0, n);
        } catch (IOException | RuntimeException e) { return ""; }
    }
    static final int HEAD_CHARS = 32_768;

    /**
     * The "## Question" section of a report's body, as the filing writes it: the question, and under it the lines the library adds (what
     * the run let in, who researched it, the limits it ran under), each a paragraph. "" when there is none.
     */
    static String questionOf(String body) {
        if (body == null) return "";
        int at = body.indexOf("## Question\n");
        if (at < 0) return "";
        String rest = body.substring(at + "## Question\n".length());
        int next = rest.indexOf("\n## ");
        return (next < 0 ? rest : rest.substring(0, next)).strip();
    }

    /**
     * Whether a report's "## Question" section holds {@code question}: its first paragraphs, as many as it takes, are the same words once case
     * and runs of white space are set aside. A question of several paragraphs is matched whole; nothing looser.
     */
    static boolean sameQuestion(String section, String question) {
        String want = normal(question);
        if (want.isEmpty() || section == null || section.isBlank()) return false;
        String[] paras = section.strip().split("\\n\\s*\\n");
        StringBuilder b = new StringBuilder();
        for (String para : paras) {
            b.append(b.isEmpty() ? "" : " ").append(para);
            String got = normal(b.toString());
            if (got.equals(want)) return true;
            if (got.length() > want.length()) return false;
        }
        return false;
    }

    /** A question's words, lower case, every run of white space one space. */
    static String normal(String s) { return s == null ? "" : s.strip().replaceAll("\\s+", " ").toLowerCase(Locale.ROOT); }

    /** The date of a report's {@code recorded_at}, YYYY-MM-DD; the whole of it when it is no instant. */
    static String dateOf(String recordedAt) { return recordedAt != null && recordedAt.matches("\\d{4}-\\d{2}-\\d{2}.*") ? recordedAt.substring(0, 10) : recordedAt == null ? "" : recordedAt.strip(); }

    /** The pieces of evidence the picture steps write in the workers' shape: the run's own, not a worker's report ({@link RunPictures#PICTURE_PIECES}). */
    static final Pattern PICTURE_PIECE = Pattern.compile("^SUB-QUESTION: pictures (?:of|kept|for) ");

    /**
     * The workers' reports a report keeps: its "Worker findings" section, cut at the lines that start {@code SUB-QUESTION: } as the
     * cite-check cuts the evidence ({@link Researcher#assemble}). What comes before the first is the run's own blocks, and the picture steps'
     * pieces are the run's own too: neither is a worker's report.
     */
    static List<String> reportsIn(String body) {
        if (body == null) return List.of();
        int at = body.indexOf("\n" + WORKERS_HEADING);
        if (at < 0) return List.of();
        String rest = body.substring(at + 1 + WORKERS_HEADING.length());
        int next = rest.indexOf("\n## ");
        String section = next < 0 ? rest : rest.substring(0, next);
        List<String> out = new ArrayList<>();
        for (String piece : section.split("(?m)^(?=SUB-QUESTION: )")) {
            String p = piece.strip();
            if (!p.startsWith("SUB-QUESTION: ") || PICTURE_PIECE.matcher(p).find() || p.contains("\n" + FROM)) continue;
            out.add(p);
        }
        return out;
    }

    private static final Pattern FROM_LINE = Pattern.compile("(?m)^" + Pattern.quote(FROM) + "report (I-\\d+-[a-z0-9-]+), filed (\\S+?)\\.$");

    /** "report I-… of 2026-12-10" for a piece of evidence that is an earlier run's report as a writer is shown it ({@link Run#marked}); "" for any other. */
    static String reportOf(String piece) {
        Matcher m = FROM_LINE.matcher(piece == null ? "" : piece);
        return m.find() ? "report " + m.group(1) + " of " + m.group(2) : "";
    }

    /** The sentence under a report's question: {@link #SENTENCE}, each run named with its date; "" for none. */
    static String sentence(List<Run> runs) {
        if (runs == null || runs.isEmpty()) return "";
        List<String> named = runs.stream().map(Run::named).toList();
        return SENTENCE + String.join(" and ", named) + ". Their own findings are kept in those reports.";
    }

    private static final Pattern NAMED = Pattern.compile("report (I-\\d+-[a-z0-9-]+) of (\\d{4}-\\d{2}-\\d{2})");

    /** The earlier reports a report says it was written from ({@link #sentence}), by id, in the order named; empty for none. */
    static List<String> readBack(String body) {
        List<String> out = new ArrayList<>();
        String section = questionOf(body);
        for (String para : section.split("\\n\\s*\\n")) {
            String p = para.strip();
            if (!p.startsWith(SENTENCE)) continue;
            Matcher m = NAMED.matcher(p.substring(SENTENCE.length()));
            while (m.find()) out.add(m.group(1));
        }
        return out;
    }

    /** For a log line: "the 5 workers' reports of report I-… of 2026-12-10 and the 3 of report I-… of 2026-12-08". */
    static String counted(List<Run> runs, List<Integer> counts) {
        List<String> parts = new ArrayList<>();
        for (int i = 0; i < runs.size(); i++) parts.add(i == 0 ? "the " + counts.get(i) + " workers' report" + (counts.get(i) == 1 ? "" : "s") + " of " + runs.get(i).named() : "the " + counts.get(i) + " of " + runs.get(i).named());
        return String.join(" and ", parts);
    }
}
