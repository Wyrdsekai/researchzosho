package org.researchzosho.librarian;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.researchzosho.Config;

import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.function.Function;

/**
 * The labelled searches: searches whose right answer is written down beforehand, run through the program's own search
 * ({@code library_search}, {@code library_reports}) and judged from its answer. {@link SearchLabelsTest} runs the rows of
 * {@code search/labels.tsv} on the made-up library beside it; {@link #main} runs a labels file of the same form on a copy of a real
 * library, for measuring on a person's own library. The form of the file is written at its head.
 *
 * <p>Run on a library (it is copied first; nothing is written where it is, and no model is asked), from the repository's root:
 * {@code ./gradlew -q :librarian:testClasses && CP="$(./gradlew -q :librarian:printCp | tail -1)"}, then
 * {@code java -cp "librarian/build/classes/java/test:$CP" org.researchzosho.librarian.SearchLabels <library folder> <labels file> [all] [as-is]}.
 * It prints the odd rows only, the half that changes are chosen on; {@code all} prints the even rows too. The index is made again by
 * words in the copy, as the code being measured makes it; {@code as-is} keeps the copy's own index.
 */
final class SearchLabels {
    private SearchLabels() { }

    private static final ObjectMapper M = new ObjectMapper();

    /** How many hits a row asks for: library_search's own default, the first page a program or a model is given. */
    static final int K = 10;

    static final Set<String> KINDS = Set.of("must", "must-not", "ranked");
    static final Set<String> TESTS = Set.of("finds", "first", "above", "apart", "offers");
    static final Set<String> WAYS = Set.of("search", "search:report", "search:claim", "search:page", "reports");

    /** One labelled search; {@code place} is its place among the rows, from 1, which makes it odd or even. */
    record Row(int place, String id, String kind, int step, String in, String search, String test, List<String> entries, String why) {
        boolean odd() { return place % 2 == 1; }
        /** A row reported and never required (step "r" in the file): what is wanted, kept in sight, where a measurement decided otherwise. */
        boolean reported() { return step == REPORTED; }
    }

    /** The step of a row that is reported and never required. */
    static final int REPORTED = -1;

    /** A labels file: the steps built, the floor for the ranked rows by step, the rows. */
    record Labels(Set<Integer> built, Map<Integer, Integer> floors, List<Row> rows) {
        /** The highest floor of the steps built (0 when none has one): the steps need not be built in their order, and a floor only rises. */
        int floor() {
            int floor = 0;
            for (var e : floors.entrySet()) if (built.contains(e.getKey())) floor = Math.max(floor, e.getValue());
            return floor;
        }
        boolean builtFor(Row r) { return built.contains(r.step()); }
    }

    static Labels read(Path file) throws IOException { return read(Files.readAllLines(file, StandardCharsets.UTF_8)); }

    static Labels read(List<String> lines) {
        Set<Integer> built = new TreeSet<>();
        Map<Integer, Integer> floors = new TreeMap<>();
        List<Row> rows = new ArrayList<>();
        Set<String> ids = new HashSet<>();
        int n = 0;
        for (String line : lines) {
            n++;
            if (line.isBlank() || line.startsWith("#")) continue;
            String[] c = line.split("\t", -1);
            try {
                if (c[0].equals("built")) { built.add(Integer.parseInt(c[1].strip())); continue; }
                if (c[0].equals("floor")) { floors.put(Integer.parseInt(c[1].strip()), Integer.parseInt(c[2].strip())); continue; }
                if (c.length < 7) throw new IllegalArgumentException("a row has seven columns or eight");
                String kind = c[1].strip(), in = c[3].strip(), test = c[5].strip();
                if (!KINDS.contains(kind)) throw new IllegalArgumentException("the kind is one of " + KINDS);
                if (!WAYS.contains(in)) throw new IllegalArgumentException("the way in is one of " + WAYS);
                if (!TESTS.contains(test)) throw new IllegalArgumentException("the test is one of " + TESTS);
                if (kind.equals("must-not") && !test.equals("finds")) throw new IllegalArgumentException("a must-not row tests finds");
                if (kind.equals("ranked") && !test.equals("first")) throw new IllegalArgumentException("a ranked row tests first");
                List<String> entries = List.of(c[6].strip().split("\\s+"));
                if (c[6].isBlank()) throw new IllegalArgumentException("a row names one entry or more");
                if (test.equals("above") && entries.size() < 2) throw new IllegalArgumentException("above names two entries or more");
                if (!ids.add(c[0].strip())) throw new IllegalArgumentException("the id is already used");
                int step = c[2].strip().equals("r") ? REPORTED : Integer.parseInt(c[2].strip());
                if (step == REPORTED && (c.length < 8 || c[7].isBlank())) throw new IllegalArgumentException("a row that is reported only says why");
                rows.add(new Row(rows.size() + 1, c[0].strip(), kind, step, in, c[4], test, entries, c.length > 7 ? c[7].strip() : ""));
            } catch (RuntimeException e) {
                throw new IllegalArgumentException("labels, line " + n + ": " + e.getMessage() + ": " + line, e);
            }
        }
        return new Labels(built, floors, rows);
    }

    /** One entry of an answer, in its order: whether the answer counts it as found, and its mark ("words", "partly"; "" for a page). */
    record Seen(String id, String kind, String title, boolean found, String match) { }

    /** An answer as a row reads it: its entries in order, and the ids it gives outside them (a group of its own). */
    record Answer(List<Seen> seen, Set<String> elsewhere, Set<String> offered) {
        Answer(List<Seen> seen, Set<String> elsewhere) { this(seen, elsewhere, Set.of()); }
    }

    /** The kinds a search without a kind marks as matches or not (LibraryProtocol.MATCHED). */
    private static final Set<String> MARKED = Set.of("investigation", "finding", "article");

    static Answer ask(LibraryProtocol p, Row r) throws IOException {
        List<Seen> seen = new ArrayList<>();
        ObjectNode args = M.createObjectNode();
        JsonNode answer;
        Set<String> main = Set.of("hits");
        if (r.in().equals("reports")) {
            args.put("words", r.search()).put("k", K);
            answer = p.reports(args);
            for (JsonNode o : answer.path("reports")) seen.add(new Seen(o.path("id").asText(), "investigation", o.path("title").asText(), true, "every word"));
            for (JsonNode o : answer.path("partly")) seen.add(new Seen(o.path("id").asText(), "investigation", o.path("title").asText(), false, "partly"));
            main = Set.of("reports", "partly");
        } else {
            args.put("query", r.search()).put("k", K);
            if (r.in().startsWith("search:")) args.put("kind", r.in().substring("search:".length()));
            answer = p.search(args);
            for (JsonNode h : answer.path("hits")) {
                String kind = h.path("kind").asText(), match = h.path("match").asText("");
                boolean found = !MARKED.contains(kind) || (!match.isEmpty() && !match.equals("partly"));
                seen.add(new Seen(h.path("id").asText(), kind, h.path("title").asText(), found, match));
            }
        }
        Set<String> elsewhere = new HashSet<>(), offered = new HashSet<>();
        for (Map.Entry<String, JsonNode> e : answer.properties()) if (!main.contains(e.getKey())) ids(e.getValue(), elsewhere);
        for (JsonNode o : answer.path("offered")) offered.add(o.path("offered").asText());   // the words offered for words no entry holds (0.8.5)
        return new Answer(seen, elsewhere, offered);
    }

    private static void ids(JsonNode n, Set<String> out) {
        if (n.isObject() && n.path("id").isTextual()) out.add(n.path("id").asText());
        for (JsonNode c : n) ids(c, out);
    }

    /** Whether an entry of an answer is the one a label names: its id, its id's number (I-0012), a saved page's file name with or without ".md", or its address. */
    static boolean is(String key, String id, String title) {
        return id.equals(key) || id.startsWith(key + "-") || id.equals(key + ".md") || (title != null && title.endsWith(" — " + key));
    }

    private static int place(List<Seen> seen, String key) {
        for (int i = 0; i < seen.size(); i++) if (is(key, seen.get(i).id(), seen.get(i).title())) return i;
        return -1;
    }

    /** What a row came to: whether it holds, what the answer did, and for a ranked row the right entry's place (1 = first, 0 = absent). */
    record Outcome(Row row, boolean holds, String said, int rank) { }

    /** A row judged from its answer; {@code key} turns a label's entry into what the answer names it by (the fixture's keys into ids). */
    static Outcome judge(Row r, Answer a, Function<String, String> key) {
        List<Seen> seen = a.seen();
        List<String> keys = new ArrayList<>();
        for (String e : r.entries()) keys.add(key.apply(e));
        StringBuilder said = new StringBuilder();
        switch (r.test()) {
            case "finds" -> {
                boolean all = true, none = true;
                for (int i = 0; i < keys.size(); i++) {
                    int at = place(seen, keys.get(i));
                    boolean found = at >= 0 && seen.get(at).found();
                    all &= found; none &= !found;
                    if (r.kind().equals("must") != found) {
                        said.append(said.isEmpty() ? "" : "; ").append(r.entries().get(i))
                                .append(at < 0 ? " not among the hits" : found ? " found at " + (at + 1) + mark(seen.get(at)) : " at " + (at + 1) + " but not a match" + mark(seen.get(at)));
                    }
                }
                boolean holds = r.kind().equals("must") ? all : none;
                return new Outcome(r, holds, holds ? "" : said.toString(), 0);
            }
            case "first" -> {
                int best = -1;
                for (String k : keys) { int at = place(seen, k); if (at >= 0 && (best < 0 || at < best)) best = at; }
                boolean holds = best == 0;
                String first = seen.isEmpty() ? "no hits" : "first: " + seen.get(0).id() + mark(seen.get(0));
                return new Outcome(r, holds, holds ? "" : first + (best < 0 ? "; the right entry not among the hits" : "; the right entry at " + (best + 1)), best + 1);
            }
            case "above" -> {
                int top = place(seen, keys.get(0));
                boolean holds = top >= 0;
                said.append(r.entries().get(0)).append(top < 0 ? " not among the hits" : " at " + (top + 1));
                for (int i = 1; i < keys.size(); i++) {
                    int at = place(seen, keys.get(i));
                    if (at >= 0 && at < top) holds = false;
                    said.append(", ").append(r.entries().get(i)).append(at < 0 ? " not among the hits" : " at " + (at + 1));
                }
                return new Outcome(r, holds, holds ? "" : said.toString(), 0);
            }
            case "apart" -> {
                boolean holds = true;
                for (int i = 0; i < keys.size(); i++) {
                    String k = keys.get(i);
                    int at = place(seen, k);
                    boolean apart = a.elsewhere().stream().anyMatch(id -> is(k, id, null));
                    if (!apart || (at >= 0 && seen.get(at).found())) {
                        holds = false;
                        said.append(said.isEmpty() ? "" : "; ").append(r.entries().get(i)).append(apart ? " given apart but also found among the hits" : " not given apart");
                    }
                }
                return new Outcome(r, holds, said.toString(), 0);
            }
            case "offers" -> {   // the row's entries are words: each is offered for a word of the search no entry holds (0.8.5)
                List<String> missing = new ArrayList<>();
                for (String w : r.entries()) if (!a.offered().contains(w)) missing.add(w);
                return new Outcome(r, missing.isEmpty(), missing.isEmpty() ? "" : "not offered: " + String.join(", ", missing) + (a.offered().isEmpty() ? "" : "; offered " + a.offered()), 0);
            }
            default -> throw new IllegalArgumentException(r.test());
        }
    }

    private static String mark(Seen s) { return s.match().isEmpty() ? "" : " (" + s.match() + ")"; }

    /** How many rows are asked at once. Each row is its own search of an index nobody writes to meanwhile, so the outcomes are the same as one at a time, and they come back in the rows' order. */
    static final int THREADS = 2;

    static List<Outcome> run(LibraryProtocol p, Labels labels, Function<String, String> key) throws IOException {
        ExecutorService pool = Executors.newFixedThreadPool(THREADS);
        try {
            List<Future<Outcome>> each = new ArrayList<>();
            for (Row r : labels.rows()) each.add(pool.submit(() -> judge(r, ask(p, r), key)));
            List<Outcome> out = new ArrayList<>();
            for (Future<Outcome> f : each) out.add(f.get());
            return out;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("the labelled searches were interrupted", e);
        } catch (ExecutionException e) {
            if (e.getCause() instanceof IOException io) throw io;
            if (e.getCause() instanceof RuntimeException re) throw re;
            throw new IOException(e.getCause());
        } finally {
            pool.shutdownNow();
        }
    }

    /** One line per row: its id, kind, step, whether it holds, the search, and what the answer did when it does not hold. */
    static String line(Outcome o, Labels labels) {
        Row r = o.row();
        String state = r.kind().equals("ranked") ? (o.rank() == 1 ? "first" : o.rank() == 0 ? "not in the first " + K : "at " + o.rank())
                : r.reported() ? (o.holds() ? "reported: holds" : "reported: does not")
                : o.holds() ? (labels.builtFor(r) ? "holds" : "holds before its step") : (labels.builtFor(r) ? "BROKEN" : "to come");
        return String.format("%-5s %-8s step %s  %-21s %-14s %s %s%s", r.id(), r.kind(), r.reported() ? "r" : String.valueOf(r.step()), state, r.in(), quoted(r.search()), r.test() + " " + String.join(" ", r.entries()),
                o.said().isEmpty() ? "" : "  -- " + o.said());
    }

    private static String quoted(String s) { return s.startsWith("\"") ? s : "\"" + s + "\""; }

    /** The ranked rows: how many have the right entry first, of how many, and the mean of 1/place (0 for absent). */
    record Ranked(int first, int of, double mrr) { }

    static Ranked ranked(List<Outcome> outcomes) {
        int first = 0, of = 0; double sum = 0;
        for (Outcome o : outcomes) {
            if (!o.row().kind().equals("ranked")) continue;
            of++;
            if (o.rank() == 1) first++;
            if (o.rank() > 0) sum += 1.0 / o.rank();
        }
        return new Ranked(first, of, of == 0 ? 0 : sum / of);
    }

    /** The one line that says what holds: the rows of the steps built, the ranked rows against their floor, and what is to come by step. */
    static String summary(List<Outcome> outcomes, Labels labels) {
        int builtRows = 0, holding = 0;
        Map<Integer, int[]> toCome = new TreeMap<>();   // step -> rows, of them holding already
        int reported = 0, reportedHolding = 0;
        for (Outcome o : outcomes) {
            Row r = o.row();
            if (r.kind().equals("ranked")) continue;
            if (r.reported()) { reported++; if (o.holds()) reportedHolding++; continue; }
            if (labels.builtFor(r)) { builtRows++; if (o.holds()) holding++; }
            else { int[] c = toCome.computeIfAbsent(r.step(), s -> new int[2]); c[0]++; if (o.holds()) c[1]++; }
        }
        Ranked rk = ranked(outcomes);
        StringBuilder s = new StringBuilder("Labelled searches, steps built " + labels.built() + ": " + holding + " of " + builtRows + " rows hold; ranked: the right entry first in "
                + rk.first() + " of " + rk.of() + " (floor " + labels.floor() + "), mean reciprocal rank " + String.format("%.3f", rk.mrr()) + ". To come:");
        if (toCome.isEmpty()) s.append(" nothing");
        boolean firstStep = true;
        for (var e : toCome.entrySet()) {
            s.append(firstStep ? " " : ", ").append("step ").append(e.getKey()).append(" ").append(e.getValue()[0]).append(" rows");
            if (e.getValue()[1] > 0) s.append(" (").append(e.getValue()[1]).append(" hold already)");
            firstStep = false;
        }
        if (reported > 0) s.append(". Reported, not required: ").append(reported).append(reported == 1 ? " row" : " rows").append(" (").append(reportedHolding).append(" holding)");
        return s.append('.').toString();
    }

    /**
     * Runs a labels file on a copy of a library and prints the odd rows ({@code all}: every row). The settings are read from the copy's
     * own folder, never a person's, and the search model and the reranker are off: what is measured is the search by words.
     */
    public static void main(String[] args) throws Exception {
        PrintStream out = new PrintStream(System.out, true, StandardCharsets.UTF_8);
        if (args.length < 2) {
            out.println("SearchLabels <library folder> <labels file> [all] [as-is]: the labelled searches on a copy of the library; the odd rows unless all.");
            System.exit(2);
        }
        for (String v : new String[]{"RESEARCHZOSHO_HOME", "RESEARCHZOSHO_CONFIG", "RESEARCHZOSHO_LIBRARY"}) {
            if (System.getenv(v) != null && !System.getenv(v).isBlank()) {
                out.println(v + " is set: unset it, so that no settings but the copy's own are read.");
                System.exit(2);
            }
        }
        Path library = Path.of(args[0]).toAbsolutePath().normalize();
        Labels labels = read(Path.of(args[1]));
        Set<String> flags = new HashSet<>(List.of(args));
        boolean all = flags.contains("all"), asIs = flags.contains("as-is");
        if (!Files.isDirectory(library.resolve("investigations")) && !Files.isDirectory(library.resolve("raw")) && !Files.isDirectory(library.resolve("findings"))) {
            out.println(library + " is not a library: it has no investigations, findings or raw folder.");
            System.exit(2);
        }
        Path work = Files.createTempDirectory("search-labels-");
        System.setProperty("user.home", work.toString());   // before anything reads the settings: the copy's folder has none
        Config.provide(Map.of("RESEARCHZOSHO_EMBED", "off", "RESEARCHZOSHO_RERANK", "off"));
        try {
            Path copy = work.resolve("library");
            copy(library, copy);
            LibraryStore store = new LibraryStore(copy);
            long t0 = System.nanoTime();
            if (!asIs) new LibrarianIndex(store, Embeddings.none()).rebuild();
            long t1 = System.nanoTime();
            List<Outcome> outcomes = run(new LibraryProtocol(store), labels, k -> k);
            long t2 = System.nanoTime();
            out.println("Library " + library + " (a copy in " + copy + "), labels " + args[1] + ": " + (asIs ? "its own index" : "index made again by words in "
                    + (t1 - t0) / 1_000_000 + " ms") + "; " + labels.rows().size() + " searches in " + (t2 - t1) / 1_000_000 + " ms. " + (all ? "Every row." : "The odd rows only (all: the even ones too)."));
            List<Outcome> shown = new ArrayList<>();
            for (Outcome o : outcomes) if (all || o.row().odd()) { shown.add(o); out.println(line(o, labels)); }
            out.println(summary(shown, labels));
        } finally {
            try (var walk = Files.walk(work)) { walk.sorted(Comparator.reverseOrder()).forEach(q -> q.toFile().delete()); }
        }
    }

    private static void copy(Path from, Path to) throws IOException {
        try (var walk = Files.walk(from)) {
            for (Path p : walk.toList()) {
                Path target = to.resolve(from.relativize(p).toString());
                if (Files.isDirectory(p)) Files.createDirectories(target);
                else if (Files.isRegularFile(p)) Files.copy(p, target, StandardCopyOption.COPY_ATTRIBUTES);
            }
        }
    }
}
