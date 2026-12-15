package org.researchzosho.librarian;

import java.io.BufferedReader;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.researchzosho.tools.ContentPolicy;

/**
 * What a run that let in what the library leaves out by default filed, held back from every automatic hand-over (2026-12-14). A person
 * can let a category in ({@link ContentPolicy#EXPLICIT}, {@link ContentPolicy#HOWTO}) for one question's run, "for that run alone"
 * ({@link ContentOffer}). The run keeps that promise while it runs; this keeps it afterwards. Everything such a run filed (its report, the
 * claims filed from it, the pages only such runs saved, its lines in the search log and the looked-and-found-nothing record, the open
 * questions it left, its pictures, and their entries in the search index) is not handed to a model, another program or out of the library
 * unless the receiver lets in every category that run let in. The person opens it directly as before. There is no switch.
 *
 * <p>This is the one place that decides: {@link #gives} is the rule, a {@link Reader} applies it to the items of one library for one
 * receiver, and every reader of reports, claims, saved pages, the search log, the open questions and the index goes through one
 * ({@code HeldBackReadersTest} reads the sources and fails on a reader that does not, or is not on its reviewed list with its reason).
 *
 * <p>How each kind is tied to its run, from what the library already records:
 * <ul>
 *   <li>a report: its line in {@code catalog/run-content.tsv} ({@link ContentOffer#record}), written before the report;</li>
 *   <li>a claim: the run that made it, which the review writes on its sources as "cited by I-…" ({@link Cataloger#origin}); a claim with
 *       no such source is the run's when a held report lists it among its claims and no ordinary run made it;</li>
 *   <li>a saved page or a kept picture: {@code catalog/run-pages.tsv} (new), one line each time a run that lets something in saves a page
 *       or keeps a picture that was not there before, and each time any run reads one that is on the list; a page is held back for the
 *       categories every run that read it let in (one ordinary reading releases it: that run's page check passed it). Pages saved before
 *       this list was kept are tied by time: those a held run's own job saved while it ran, by the job ledger's start and end, or, when
 *       the job ledger has lost the job, those of the report's date that the report cites;</li>
 *   <li>a line of the search log ({@link SearchLog}) or of the looked-and-found-nothing record ({@link Looked}): the report it names;</li>
 *   <li>an open question: the report that left it ({@link Frontier.Line#origin});</li>
 *   <li>an entry of the search index: its own id, or for a page's parts and a report's sections the id of the entry they belong to.</li>
 * </ul>
 *
 * <p>Read once per library and kept current: the ledgers and the folders they depend on are looked at (size and time) at each ask, and
 * read again only when one changed. A library whose ledgers are empty is not read further at all, and every reader gives what it gave
 * before, request for request.
 */
public final class HeldBack {
    private HeldBack() { }

    private static final ObjectMapper J = new ObjectMapper();

    /** The categories whose letting in holds a run's filings back; {@link ContentPolicy#SELF_HARM} is a yes to research, not material let in. */
    static final List<String> CATEGORIES = List.of(ContentPolicy.EXPLICIT, ContentPolicy.HOWTO);

    // ---- the rule ----

    /** Whether a receiver that lets in {@code allow} may be given what a run that let in {@code letIn} filed: it lets in every one of them. */
    public static boolean gives(Collection<String> allow, Collection<String> letIn) {
        if (letIn == null || letIn.isEmpty()) return true;
        Set<String> a = categories(allow);
        for (String c : letIn) if (!a.contains(c)) return false;
        return true;
    }

    /** The categories among {@code names} that hold filings back, in their order, lower case. */
    static Set<String> categories(Collection<String> names) {
        Set<String> out = new LinkedHashSet<>();
        if (names != null) for (String n : names) { if (n == null) continue; String c = n.strip().toLowerCase(Locale.ROOT); if (CATEGORIES.contains(c)) out.add(c); }
        return out;
    }

    // ---- the record of pages: catalog/run-pages.tsv ----

    static Path pagesFile(LibraryStore store) { return store.root().resolve("catalog").resolve("run-pages.tsv"); }

    /** The mark of a line that says a run's pages are recorded as it reads them, so none of its pages is tied to it by time. */
    static final String RUN = "(run)";

    /**
     * A run that lets {@code allow} in starts as job {@code job}: written once, so that its pages are tied to it by this record alone, and
     * pages another run saved while it ran are not taken for its own. Nothing for a run that lets nothing in.
     */
    public static void started(LibraryStore store, String job, Collection<String> allow) {
        Set<String> c = categories(allow);
        if (store == null || c.isEmpty() || job == null || job.isBlank()) return;
        append(store, RUN + "\t" + clean(job) + "\t" + String.join(",", c) + "\t" + LocalDate.now() + "\n");
    }

    /**
     * A run that lets in {@code allow} read the page the library keeps as {@code raw}; {@code saved}: the run saved it just now, it was not
     * there before. Written when it decides anything: a run that lets something in saving a page, or any run reading a page that is on the
     * record (a reading that lets nothing in releases it). Never throws: the record is kept beside the page, and a page is never lost for it.
     */
    public static void read(LibraryStore store, Path raw, Collection<String> allow, boolean saved) {
        if (store == null || raw == null) return;
        try {
            Set<String> c = categories(allow);
            String name = raw.getFileName().toString();
            if (!(saved && !c.isEmpty()) && !ledger(store).pages.containsKey(name)) return;
            append(store, clean(name) + "\t\t" + String.join(",", c) + "\t" + LocalDate.now() + "\n");
        } catch (RuntimeException ignored) { }
    }

    /** The same for a picture a run kept: saved when its entry was written at or after {@code sinceMs}, the run's start. */
    public static void kept(LibraryStore store, Path raw, Collection<String> allow, long sinceMs) {
        if (store == null || raw == null) return;
        long at = fetchedAt(raw);
        read(store, raw, allow, at >= 0 && at >= sinceMs - 1000);
    }

    private static void append(LibraryStore store, String line) {
        try {
            store.locked("run-pages", () -> {
                Path f = pagesFile(store);
                Files.createDirectories(f.getParent());
                if (!Files.exists(f)) Files.writeString(f, "# saved page\tjob\tlet in\tdate — the pages runs that let something in saved, and every later reading of them; "
                        + RUN + " lines: a run whose pages are recorded here\n", StandardCharsets.UTF_8);
                Files.writeString(f, line, StandardCharsets.UTF_8, StandardOpenOption.APPEND);
                return null;
            });
        } catch (IOException | RuntimeException ignored) { }
    }

    private static String clean(String s) { return s == null ? "" : s.replaceAll("[\\t\\r\\n]+", " ").strip(); }

    // ---- the ledger, read once and kept current ----

    /** What one library holds back now: by report, by claim and by saved page, each with the categories its run let in. */
    public static final class Ledger {
        static final Ledger EMPTY = new Ledger(Map.of(), Map.of(), Map.of(), Map.of(), Map.of());
        /** report id → what its run let in. */
        final Map<String, Set<String>> reports;
        /** claim id → the report it is held back with. */
        final Map<String, String> claims;
        /** saved page (its file under raw/) → the categories it is held back for. */
        final Map<String, Set<String>> pages;
        /** job id → report id, for the lines that name a run by its job. */
        final Map<String, String> jobs;
        /** report id → its number as a person reads it ("I-0042"), which says nothing of its question. */
        final Map<String, String> numbers;

        Ledger(Map<String, Set<String>> reports, Map<String, String> claims, Map<String, Set<String>> pages, Map<String, String> jobs, Map<String, String> numbers) {
            this.reports = reports; this.claims = claims; this.pages = pages; this.jobs = jobs; this.numbers = numbers;
        }

        /** Whether nothing is held back: every reader gives what it gave before this existed. */
        public boolean empty() { return reports.isEmpty() && pages.isEmpty(); }
        /** What the run that filed this report let in; empty for an ordinary report. */
        public Set<String> report(String id) { return id == null ? Set.of() : reports.getOrDefault(id, Set.of()); }
        /** What the run a claim was filed from let in; empty for an ordinary claim. */
        public Set<String> claim(String id) { String r = id == null ? null : claims.get(id); return r == null ? Set.of() : report(r); }
        /** What a saved page is held back for; empty for one an ordinary run read, or that no run that let something in saved. */
        public Set<String> page(String name) { return name == null ? Set.of() : pages.getOrDefault(name, Set.of()); }
        /** The report ids held back, in the ledger's order. */
        public Set<String> reports() { return Collections.unmodifiableSet(reports.keySet()); }
        /** The report a claim is held back with; null for an ordinary claim. */
        String reportOfClaim(String id) { return id == null ? null : claims.get(id); }
        /** The held pages' names. */
        Set<String> pageNames() { return Collections.unmodifiableSet(pages.keySet()); }
    }

    private record Stamp(List<Long> values) { }
    private record Kept(Stamp stamp, Ledger ledger, long madeAt) { }
    private static final Map<String, Kept> CACHE = new ConcurrentHashMap<>();

    private static String key(Path root) { return root.toAbsolutePath().normalize().toString(); }

    /** How long after the newest change it depends on a reading must have been made for it to be kept. */
    static final long SETTLED_MS = 2_000;

    /** What {@code store} holds back now; {@link Ledger#EMPTY} when nothing, without reading anything but the two ledgers' sizes. */
    public static Ledger ledger(LibraryStore store) {
        if (store == null) return Ledger.EMPTY;
        Path content = ContentOffer.file(store), pages = pagesFile(store);
        if (!Files.exists(content) && !Files.exists(pages)) return Ledger.EMPTY;
        Stamp s = stamp(store);
        String k = key(store.root());
        Kept had = CACHE.get(k);
        if (had != null && had.stamp().equals(s) && had.madeAt() - newest(s) >= SETTLED_MS) return had.ledger();
        Ledger l = read(store);
        CACHE.put(k, new Kept(s, l, System.currentTimeMillis()));
        return l;
    }

    /** Every ledger forgotten (a test's). */
    static void forget() { CACHE.clear(); }

    private static long newest(Stamp s) { long n = 0; for (int i = 1; i < s.values().size(); i += 2) n = Math.max(n, s.values().get(i)); return n; }

    private static Stamp stamp(LibraryStore store) {
        List<Long> v = new ArrayList<>();
        for (Path p : List.of(ContentOffer.file(store), pagesFile(store), store.findingsDir(), store.investigationsDir(), store.rawDir())) {
            try { v.add(Files.isDirectory(p) ? -1L : Files.exists(p) ? Files.size(p) : -2L); v.add(Files.exists(p) ? Files.getLastModifiedTime(p).toMillis() : 0L); }
            catch (IOException e) { v.add(-3L); v.add(0L); }
        }
        // a held report's claims are listed in its own file, which a review writes again in place
        try {
            for (String[] row : ContentOffer.rows(store)) {
                if (row.length < 1 || row[0].isBlank()) continue;
                Path f = LibraryStore.under(store.investigationsDir(), row[0] + ".md");
                v.add(f == null || !Files.exists(f) ? 0L : Files.size(f));
                v.add(f == null || !Files.exists(f) ? 0L : Files.getLastModifiedTime(f).toMillis());
            }
        } catch (IOException e) { v.add(-4L); v.add(0L); }
        return new Stamp(v);
    }

    private static final Pattern NUMBER = Pattern.compile("^(I-\\d+)");

    /** The ledgers read whole: what each held report let in, its claims, its pages. */
    private static Ledger read(LibraryStore store) {
        Map<String, Set<String>> reports = new LinkedHashMap<>();
        Map<String, String> jobs = new LinkedHashMap<>(), numbers = new LinkedHashMap<>();
        Map<String, String> dates = new LinkedHashMap<>();
        try {
            for (String[] row : ContentOffer.rows(store)) {
                if (row.length < 3 || row[0].isBlank()) continue;
                Set<String> c = categories(List.of(row[2].split(",")));
                if (c.isEmpty()) continue;
                reports.computeIfAbsent(row[0], x -> new LinkedHashSet<>()).addAll(c);
                if (row.length > 1 && !row[1].isBlank()) jobs.put(row[1], row[0]);
                if (row.length > 4) dates.putIfAbsent(row[0], row[4]);
                Matcher m = NUMBER.matcher(row[0]);
                numbers.put(row[0], m.find() ? m.group(1) : row[0]);
            }
        } catch (IOException e) { /* an unreadable ledger holds nothing back: the record of pages below still does */ }
        Map<String, String> claims = claims(store, reports);
        Map<String, Set<String>> pages = pages(store, reports, jobs, dates);
        if (reports.isEmpty() && pages.isEmpty()) return Ledger.EMPTY;
        return new Ledger(freeze(reports), Map.copyOf(claims), freeze(pages), Map.copyOf(jobs), Map.copyOf(numbers));
    }

    private static Map<String, Set<String>> freeze(Map<String, Set<String>> m) {
        Map<String, Set<String>> out = new LinkedHashMap<>();
        for (var e : m.entrySet()) out.put(e.getKey(), Collections.unmodifiableSet(new LinkedHashSet<>(e.getValue())));
        return Collections.unmodifiableMap(out);
    }

    /** claim id → held report: the claims a held run made, and those a held report lists that no run is written on. */
    private static Map<String, String> claims(LibraryStore store, Map<String, Set<String>> reports) {
        Map<String, String> out = new HashMap<>();
        if (reports.isEmpty()) return out;
        Map<String, String> listedBy = new HashMap<>();
        for (String id : reports.keySet()) {
            try { Investigation inv = store.investigation(id); if (inv != null) for (String f : inv.findings()) listedBy.putIfAbsent(f, id); }
            catch (IOException | RuntimeException ignored) { }
        }
        for (Finding f : store.scanFindings().findings()) {
            String origin = Cataloger.origin(f);
            if (!origin.isEmpty()) { if (reports.containsKey(origin)) out.put(f.id(), origin); continue; }
            String by = listedBy.get(f.id());
            if (by != null) out.put(f.id(), by);
        }
        return out;
    }

    /** saved page → the categories it is held back for: the record of pages, and for runs before it the pages tied to them by time. */
    private static Map<String, Set<String>> pages(LibraryStore store, Map<String, Set<String>> reports, Map<String, String> jobs, Map<String, String> dates) {
        Map<String, List<Set<String>>> readings = new LinkedHashMap<>();
        Set<String> recorded = new HashSet<>();   // the jobs whose pages are on the record
        Path f = pagesFile(store);
        if (Files.exists(f)) {
            try {
                for (String l : Files.readAllLines(f, StandardCharsets.UTF_8)) {
                    if (l.isBlank() || l.startsWith("#")) continue;
                    String[] p = l.split("\t", -1);
                    if (p.length < 3) continue;
                    if (p[0].equals(RUN)) { recorded.add(p[1]); continue; }
                    readings.computeIfAbsent(p[0], x -> new ArrayList<>()).add(categories(List.of(p[2].split(","))));
                }
            } catch (IOException ignored) { }
        }
        // the runs before the record: their pages by the time their job ran
        Map<String, Set<String>> inferred = new LinkedHashMap<>();
        List<String> before = new ArrayList<>();
        for (var e : jobs.entrySet()) if (!recorded.contains(e.getKey())) before.add(e.getKey());
        Set<String> withJob = new HashSet<>(jobs.values());
        List<String> noJob = new ArrayList<>();
        for (String r : reports.keySet()) if (!withJob.contains(r)) noJob.add(r);
        if (!before.isEmpty() || !noJob.isEmpty()) inferred = byTime(store, reports, jobs, before, noJob, dates);
        Map<String, Set<String>> out = new LinkedHashMap<>();
        Set<String> names = new LinkedHashSet<>(inferred.keySet()); names.addAll(readings.keySet());
        for (String name : names) {
            Set<String> held = null;
            if (inferred.containsKey(name)) held = new LinkedHashSet<>(inferred.get(name));
            for (Set<String> r : readings.getOrDefault(name, List.of())) { if (held == null) held = new LinkedHashSet<>(r); else held.retainAll(r); }
            if (held != null && !held.isEmpty()) out.put(name, held);
        }
        return out;
    }

    /**
     * The pages the runs before the record saved: a web page or a picture saved while the run's job ran (the job ledger's start and end),
     * for the categories of every such run running then; when the job ledger has lost the job, the pages of the report's date that the report
     * cites. A page of an ordinary run that ran beside it at the same time is held back too: nothing records which of the two saved it.
     */
    private static Map<String, Set<String>> byTime(LibraryStore store, Map<String, Set<String>> reports, Map<String, String> jobs, List<String> before, List<String> noJob, Map<String, String> dates) {
        Map<String, Set<String>> out = new LinkedHashMap<>();
        Path raw = store.rawDir();
        if (!Files.isDirectory(raw)) return out;
        Map<String, long[]> times;
        try { times = Fields.researchTimes(store); } catch (IOException | RuntimeException e) { times = Map.of(); }
        record Window(long from, long to, Set<String> cats) { }
        List<Window> windows = new ArrayList<>();
        List<String> cited = new ArrayList<>(noJob);
        for (String job : before) {
            long[] t = times.get(job);
            String report = jobs.get(job);
            if (t == null) { cited.add(report); continue; }
            windows.add(new Window(t[0], t[1] == Long.MAX_VALUE ? System.currentTimeMillis() : t[1], reports.getOrDefault(report, Set.of())));
        }
        Map<String, Set<String>> citedBy = new LinkedHashMap<>();   // address → categories, for the reports tied by what they cite
        Set<String> citedDays = new HashSet<>();
        for (String report : cited) {
            try {
                Investigation inv = store.investigation(report);
                if (inv == null) continue;
                for (String u : Acquisitions.urls(inv.body())) citedBy.computeIfAbsent(u, x -> new LinkedHashSet<>()).addAll(reports.getOrDefault(report, Set.of()));
                String day = EarlierRuns.dateOf(inv.recordedAt());
                if (!day.isEmpty()) citedDays.add(day);
                long filedAt = instant(inv.recordedAt());
                if (filedAt >= 0) citedDays.add(day(filedAt).toString());   // the day where the library is, which names the page files
                String ledgerDay = dates.get(report);
                if (ledgerDay != null && !ledgerDay.isBlank()) citedDays.add(ledgerDay.strip());
            } catch (IOException | RuntimeException ignored) { }
        }
        if (windows.isEmpty() && citedBy.isEmpty()) return out;
        Set<String> days = new HashSet<>(citedDays);
        for (Window w : windows) for (LocalDate d = day(w.from()); !d.isAfter(day(w.to())); d = d.plusDays(1)) days.add(d.toString());
        List<Path> files;
        try (var s = Files.list(raw)) { files = s.filter(p -> { String n = p.getFileName().toString(); return n.endsWith(".md") && n.length() > 10 && days.contains(n.substring(0, 10)); }).toList(); }
        catch (IOException e) { return out; }
        for (Path p : files) {
            String[] head = head(p);   // url, fetched_at, fetched_by
            boolean web = head[2].equals("researchzosho-web-fetch") || head[2].equals(Images.BY);
            if (!web) continue;
            String name = p.getFileName().toString();
            long at = instant(head[1]);
            Set<String> cats = new LinkedHashSet<>();
            if (at >= 0) for (Window w : windows) if (at >= w.from() && at <= w.to()) cats.addAll(w.cats());
            Set<String> byCite = citedBy.get(head[0]);
            if (byCite != null && citedDays.contains(name.substring(0, 10))) cats.addAll(byCite);
            if (!cats.isEmpty()) out.put(name, cats);
        }
        return out;
    }

    /** The day a moment falls on where the library is: a saved page's file is named by that day ({@link RawCapture#nameFor}). */
    private static LocalDate day(long ms) { return Instant.ofEpochMilli(ms).atZone(ZoneId.systemDefault()).toLocalDate(); }

    private static long instant(String s) { try { return Instant.parse(s.strip()).toEpochMilli(); } catch (RuntimeException e) { return -1; } }

    /** The address, the time and the writer a saved page's head records. */
    private static String[] head(Path raw) {
        String url = "", at = "", by = "";
        try (BufferedReader r = Files.newBufferedReader(raw, StandardCharsets.UTF_8)) {
            String l = r.readLine();
            if (l == null || !l.equals("---")) return new String[]{url, at, by};
            for (int n = 0; n < 64 && (l = r.readLine()) != null && !l.equals("---"); n++) {
                if (l.startsWith("url: ") && url.isEmpty()) url = l.substring(5).strip();
                else if (l.startsWith("fetched_at: ") && at.isEmpty()) at = l.substring(12).strip();
                else if (l.startsWith("fetched_by: ") && by.isEmpty()) by = l.substring(12).strip();
            }
        } catch (IOException | RuntimeException ignored) { }
        return new String[]{url, at, by};
    }

    private static long fetchedAt(Path raw) { return instant(head(raw)[1]); }

    // ---- a reader ----

    /** A receiver that lets nothing in: everything automatic, and every list a person reads. */
    public static Reader ordinary(LibraryStore store) { return new Reader(store, List.of()); }

    /**
     * The person, opening an item directly: by its own id, in the library's own pages or at its command line, or in the list of what is
     * held back that they asked for. Given everything, as before.
     */
    public static Reader person(LibraryStore store) { return new Reader(store, CATEGORIES); }

    /**
     * Whether a visitor of the library's own pages is the person who keeps it, opening an item directly: the person signed in, or someone at
     * the library's own computer while the pages are open; never a reader let in by the person, and never anyone through the shared door
     * who is not the person signed in.
     */
    public static boolean direct(Patrons.Patron p) { return p != null && (p.person() || (p.web() && !p.door())); }

    /** A receiver that lets {@code allow} in: a run, or a call that carries the run's {@code allow}. */
    public static Reader letting(LibraryStore store, Collection<String> allow) { return new Reader(store, allow); }

    /**
     * One receiver of one library's items: what it lets in, the check on each item, and what it was not given, counted by the report it is
     * held back with, for the line that says so ({@link #said}) and nothing of the content.
     */
    public static final class Reader {
        private final LibraryStore store;
        private final Set<String> allow;
        private final Map<String, Integer> notGiven = Collections.synchronizedMap(new LinkedHashMap<>());
        private final Map<String, Set<String>> pagesNotGiven = Collections.synchronizedMap(new LinkedHashMap<>());
        private final Set<String> told = ConcurrentHashMap.newKeySet();
        private volatile Consumer<String> say = l -> { };
        private volatile Consumer<ObjectNode> trace = o -> { };

        Reader(LibraryStore store, Collection<String> allow) { this.store = store; this.allow = Collections.unmodifiableSet(categories(allow)); }

        /** What this receiver lets in. */
        public Set<String> allow() { return allow; }
        public LibraryStore store() { return store; }
        /**
         * The library's ledger as it is now: looked at again at most once a second, so a list of a thousand items is checked against one
         * reading of it, and a run that goes on for hours sees what other runs file meanwhile.
         */
        public Ledger ledger() {
            long now = System.nanoTime();
            Ledger l = snapshot;
            if (l == null || now - snapshotAt > 1_000_000_000L) { l = HeldBack.ledger(store); snapshot = l; snapshotAt = now; }
            return l;
        }
        private volatile Ledger snapshot;
        private volatile long snapshotAt;

        /** Where the line is said the first time an item of a held report is not given: a run's log; and its trace. */
        public Reader saying(Consumer<String> log, Consumer<ObjectNode> traced) {
            this.say = log == null ? l -> { } : log;
            this.trace = traced == null ? o -> { } : traced;
            this.listening = true;
            return this;
        }
        private volatile boolean listening;

        /** Whether this reader says what it is not given ({@link #saying}): a search for it then counts what it left out. */
        public boolean listening() { return listening; }

        /** Whether this report may be given; counted when not. */
        public boolean report(String id) { return mayGive(id, ledger().report(id)); }

        /** Whether this claim may be given; counted with its report when not. */
        public boolean claim(String id) {
            Ledger l = ledger();
            String r = l.reportOfClaim(id);
            return r == null || mayGive(r, l.report(r));
        }
        public boolean claim(Finding f) { return f == null || claim(f.id()); }

        /** Whether this saved page (its file's name under raw/, or its path) may be given; counted when not. */
        public boolean page(String name) {
            if (name == null) return true;
            String n = name.startsWith("raw/") ? name.substring(4) : name;
            int slash = Math.max(n.lastIndexOf('/'), n.lastIndexOf('\\'));
            if (slash >= 0) n = n.substring(slash + 1);
            Set<String> held = ledger().page(n);
            if (gives(allow, held)) return true;
            pagesNotGiven.computeIfAbsent(n, x -> new LinkedHashSet<>()).addAll(held);
            sayOnce("page:" + String.join(",", held), held, null);
            return false;
        }
        public boolean page(Path raw) { return raw == null || page(raw.getFileName().toString()); }

        /** Whether an open question may be given: the report that left it. */
        public boolean line(Frontier.Line l) { return l == null || l.origin() == null || report(l.origin()); }

        /** Whether a line of the open questions as the file writes it may be given. */
        public boolean line(String raw) {
            Matcher m = Frontier.ORIGIN.matcher(raw == null ? "" : raw);
            return !m.find() || report(m.group(1));
        }

        /** Whether an entry of any kind may be given, by its id: a report (I-…), a claim (F-…), a run's job (J-…), or a saved page's file. */
        public boolean entry(String id) {
            if (id == null || id.isBlank()) return true;
            if (id.startsWith("I-")) return report(id);
            if (id.startsWith("F-")) return claim(id);
            if (id.startsWith("J-")) { String r = ledger().jobs.get(id); return r == null || report(r); }
            return page(id);
        }

        /** The items of {@code items} this receiver may be given, in their order; those not given are counted. */
        public <T> List<T> keep(Collection<T> items, Function<T, String> id) {
            List<T> out = new ArrayList<>();
            if (items == null) return out;
            if (ledger().empty()) { out.addAll(items); return out; }
            for (T t : items) if (entry(id.apply(t))) out.add(t);
            return out;
        }

        /** The claims of {@code claims} this receiver may be given. */
        public List<Finding> claims(Collection<Finding> claims) { return keep(claims, Finding::id); }

        /** The ids this receiver may not be given: held reports, their claims and held pages, for the search index to leave out. */
        public Set<String> notGivenIds() {
            Ledger l = ledger();
            if (l.empty()) return Set.of();
            Set<String> out = new HashSet<>();
            for (var e : l.reports.entrySet()) if (!gives(allow, e.getValue())) out.add(e.getKey());
            for (var e : l.claims.entrySet()) if (!gives(allow, l.report(e.getValue()))) out.add(e.getKey());
            for (var e : l.pages.entrySet()) if (!gives(allow, e.getValue())) out.add(e.getKey());
            return out;
        }

        /** Count one item of a report the index left out: the index leaves them out before they are read, so it says how many afterwards. */
        public void notGiven(String id) { entry(id); }

        private boolean mayGive(String report, Set<String> letIn) {
            if (gives(allow, letIn)) return true;
            notGiven.merge(report, 1, Integer::sum);
            sayOnce(report, letIn, report);
            return false;
        }

        private void sayOnce(String key, Set<String> letIn, String report) {
            if (!told.add(key)) return;
            String line = report == null
                    ? "held back: a page that only runs letting in " + String.join(" and ", letIn) + " saved was not given to " + who() + ", because " + who()
                            + " does not let " + (letIn.size() == 1 ? "it" : "them") + " in; one that lets in " + String.join(" and ", letIn) + " is given it."
                    : "held back: what report " + number(report) + " filed was not given to " + who() + ", because its run let in " + String.join(" and ", letIn)
                            + ", which " + who() + " does not; one that lets in " + String.join(" and ", letIn) + " is given it.";
            try { say.accept(line); } catch (RuntimeException ignored) { }
            try {
                ObjectNode o = J.createObjectNode();
                o.put("line", line);
                if (report != null) o.put("report", number(report));
                var a = o.putArray("let_in"); for (String c : letIn) a.add(c);
                trace.accept(o);
            } catch (RuntimeException ignored) { }
        }

        private String who() { return allow.isEmpty() ? "this run" : "this run, which lets in " + String.join(" and ", allow); }

        /** A report as the lines name it: its number, never its question's words. */
        String number(String report) { return ledger().numbers.getOrDefault(report, report); }

        /** How many items were not given, all told. */
        public int notGivenCount() { int n; synchronized (notGiven) { n = notGiven.values().stream().mapToInt(Integer::intValue).sum(); } return n + pagesNotGiven.size(); }

        /** The reports whose items were not given, each with how many, in the order they were met. */
        public Map<String, Integer> notGivenByReport() { synchronized (notGiven) { return new LinkedHashMap<>(notGiven); } }

        /**
         * The sentence a run's report carries under its question when something was not given to it: how many items, of which reports,
         * what those runs let in, and that letting the same in would include them; "" when everything was given. Nothing of the content.
         */
        public String said() {
            Map<String, Integer> by = notGivenByReport();
            int pages = pagesNotGiven.size();
            if (by.isEmpty() && pages == 0) return "";
            Ledger l = ledger();
            Set<String> cats = new TreeSet<>();
            List<String> parts = new ArrayList<>();
            for (var e : by.entrySet()) {
                cats.addAll(l.report(e.getKey()));
                parts.add(e.getValue() + " item" + (e.getValue() == 1 ? "" : "s") + " of report " + number(e.getKey()));
            }
            synchronized (pagesNotGiven) { for (Set<String> s : pagesNotGiven.values()) cats.addAll(s); }
            if (pages > 0) parts.add(pages + " saved page" + (pages == 1 ? "" : "s") + " that only such runs read");
            List<String> missing = new ArrayList<>(); for (String c : cats) if (!allow.contains(c)) missing.add(c);
            return "Held back from this run: " + String.join(", ", parts) + ", because the runs that filed them let in " + String.join(" and ", cats)
                    + ", which this run did not. A run that lets in " + String.join(" and ", missing) + " is given them.";
        }
    }

    // ---- the one-time repair: what was made before the rule, made as if it had always held ----

    /** Where the repair records that it ran: once it is there, it never runs again. */
    static Path repairMarker(LibraryStore store) { return store.root().resolve("catalog").resolve("migrations").resolve("held-back.txt"); }

    /**
     * Run once per library, at the service's start: what was made from the filings of runs that let something in, before those filings were
     * held back (2026-12-14), is put as it would have been had they always been held back. An ordinary claim loses the sources and the notes
     * it gained from such a run and nothing else (a review that approved it as it stood is set to its content as it stands now); a summary
     * article that cites a held claim is dropped, for the nightly summaries to write again from what an ordinary reader is given; the
     * catalog's index file is written again without them. Nothing for a library whose ledgers are empty, which is not looked at further;
     * nothing once {@link #repairMarker} is there. Safe to run twice and to stop halfway: every step leaves a thing as it would be after it,
     * and the marker is written last. The line it says, with counts and nothing of the content; null when it did nothing.
     */
    public static String repair(LibraryStore store) throws IOException {
        if (store == null || Files.exists(repairMarker(store))) return null;
        Ledger l = ledger(store);
        if (l.empty()) return null;
        Set<String> held = new HashSet<>(l.reports.keySet()); held.addAll(l.claims.keySet());
        int claims = 0, sources = 0, notes = 0, articles = 0;
        LibrarianIndex index = new LibrarianIndex(store);
        for (Finding f : store.scanFindings().findings()) {
            if (!l.claim(f.id()).isEmpty()) continue;   // a held claim is its run's: held back whole, as it is
            List<Finding.Source> kept = new ArrayList<>(); int lost = 0;
            for (Finding.Source s : f.sources()) { if (names(s.whyItMatters(), held)) lost++; else kept.add(s); }
            List<Finding.Note> keptNotes = new ArrayList<>(); int lostNotes = 0;
            for (Finding.Note n : f.notes()) { if (names(n.text(), held)) lostNotes++; else keptNotes.add(n); }
            if (lost == 0 && lostNotes == 0) continue;
            boolean approved = f.review() != null && !f.reviewStale();
            Finding cleaned = new Finding(f.id(), f.title(), f.subjects(), f.state(), f.claimType(), f.confidence(), f.writer(), f.recordedAt(), f.validAsOf(), f.volatility(),
                    f.reviewBy(), kept, f.supersedes(), f.review(), f.body(), f.triple(), keptNotes);
            if (approved) { Finding.Review r = f.review(); cleaned = new Finding(cleaned.id(), cleaned.title(), cleaned.subjects(), cleaned.state(), cleaned.claimType(), cleaned.confidence(), cleaned.writer(),
                    cleaned.recordedAt(), cleaned.validAsOf(), cleaned.volatility(), cleaned.reviewBy(), cleaned.sources(), cleaned.supersedes(),
                    new Finding.Review(r.round(), r.reviewer(), r.decision(), cleaned.contentHash(), r.at()), cleaned.body(), cleaned.triple(), cleaned.notes()); }
            store.write(cleaned);
            try { index.upsert(cleaned); } catch (IOException | RuntimeException ignored) { /* the index is rebuildable; the claim is what must be right */ }
            claims++; sources += lost; notes += lostNotes;
        }
        if (Files.isDirectory(store.articlesDir())) {
            List<Path> files; try (var s = Files.list(store.articlesDir())) { files = s.filter(p -> p.getFileName().toString().endsWith(".md")).toList(); }
            for (Path a : files) {
                String text; try { text = Files.readString(a, StandardCharsets.UTF_8); } catch (IOException e) { continue; }
                if (!names(text, l.claims.keySet())) continue;
                Files.deleteIfExists(a);
                try { index.remove(a.getFileName().toString().replaceFirst("\\.md$", "")); } catch (IOException | RuntimeException ignored) { }
                articles++;
            }
        }
        store.regenerateIndex();
        Files.createDirectories(repairMarker(store).getParent());
        String said = "held back: " + claims + " ordinary claim" + (claims == 1 ? "" : "s") + " lost the " + sources + " source" + (sources == 1 ? "" : "s") + " and " + notes + " note"
                + (notes == 1 ? "" : "s") + " they had gained from runs that let in what the library leaves out by default; " + articles + " summar" + (articles == 1 ? "y" : "ies")
                + " that cited such runs' claims dropped, to be written again by the nightly summaries; the catalog's index file written again without them";
        Files.writeString(repairMarker(store), LocalDate.now() + "\t" + said + "\n", StandardCharsets.UTF_8);
        return said;
    }

    /** Whether {@code text} names one of {@code ids} as a whole id. */
    private static boolean names(String text, Set<String> ids) {
        if (text == null || text.isEmpty() || ids.isEmpty()) return false;
        Matcher m = Pattern.compile("\\b([IF]-\\d+-[a-z0-9-]+)").matcher(text);
        while (m.find()) if (ids.contains(m.group(1))) return true;
        return false;
    }

    // ---- the chat: shown to the person, kept from the model ----

    /**
     * The field of a chat message that holds what the person was shown of a held-back entry, beside the one line its {@code content} keeps
     * for the conversation the chat's model reads ({@link #chatNote}). The page and the terminal show it; the model is never sent it.
     */
    public static final String SHOWN = "held_shown";

    /** The line the chat's model reads in place of a held-back entry shown to the person: its number and what its run let in, nothing of it. */
    static String chatNote(String number, Collection<String> letIn) {
        return "The library showed " + number + " to the person. It is held back from this conversation, because the run that filed it let in "
                + String.join(" and ", letIn) + "; nothing of it is here.";
    }

    /** An entry's number as the chat says it: I-0002, F-0012; a saved page's file name as it is (its date and a hash). */
    static String numberOf(String id) {
        if (id == null) return "";
        Matcher m = Pattern.compile("^([IFA]-\\d+)-").matcher(id);
        return m.find() ? m.group(1) : id;
    }

    // ---- what a person reads ----

    /** What the library holds back, for the list a person asks for: each held report with what its run let in, newest first. */
    public record Held(String id, String number, Set<String> letIn) { }

    /** The held reports, the newest first. */
    public static List<Held> reports(LibraryStore store) {
        Ledger l = ledger(store);
        List<Held> out = new ArrayList<>();
        for (var e : l.reports.entrySet()) out.add(new Held(e.getKey(), l.numbers.getOrDefault(e.getKey(), e.getKey()), e.getValue()));
        Collections.reverse(out);
        return out;
    }

    /** The categories in a person's words: "explicit material", "step-by-step instructions", joined. */
    public static String words(Collection<String> cats, Chrome c) {
        List<String> w = new ArrayList<>();
        for (String x : cats) w.add(ContentPolicy.EXPLICIT.equals(x) ? c.t("explicit material") : ContentPolicy.HOWTO.equals(x) ? c.t("step-by-step instructions") : x);
        return String.join(c.t(" and "), w);
    }

    /**
     * The line a list a person reads carries when it left held reports out: how many, what their runs let in, and {@code how} to see them;
     * "" when it left none out.
     */
    public static String line(int reports, Collection<String> cats, String how, Chrome c) {
        if (reports <= 0) return "";
        String w = words(cats, c);
        return reports == 1 ? c.t("1 report is held back: its run let in {0}. {1}", w, how).strip() : c.t("{0} reports are held back: their runs let in {1}. {2}", reports, w, how).strip();
    }

    /** The line an export or a shared view carries when it left items out: how many, and what their runs let in; "" when none. */
    public static String leftOut(int items, Collection<String> cats, Chrome c) {
        if (items <= 0) return "";
        String w = words(cats, c);
        return items == 1 ? c.t("1 item was left out: its run let in {0}.", w) : c.t("{0} items were left out: their runs let in {1}.", items, w);
    }

    /** Every category the library holds something back for, for a line that does not name items. */
    public static Set<String> heldCategories(LibraryStore store) {
        Ledger l = ledger(store);
        Set<String> out = new TreeSet<>();
        for (Set<String> c : l.reports.values()) out.addAll(c);
        for (Set<String> c : l.pages.values()) out.addAll(c);
        return out;
    }

    /** The categories of the reports among {@code ids}, for a line. */
    public static Set<String> categoriesOf(LibraryStore store, Collection<String> ids) {
        Ledger l = ledger(store);
        Set<String> out = new TreeSet<>();
        for (String id : ids) { out.addAll(l.report(id)); out.addAll(l.claim(id)); out.addAll(l.page(id)); }
        return out;
    }
}
