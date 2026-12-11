package org.researchzosho.librarian;

import org.researchzosho.files.JsonFiles;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.researchzosho.Config;
import org.researchzosho.drive.DriveClient;
import org.researchzosho.tools.ExaSearchTool;
import org.researchzosho.tools.SearchTally;
import org.researchzosho.tools.WebSearchTool;
import org.researchzosho.librarian.CareerCut.Cut;
import org.researchzosho.librarian.CareerCut.Verdict;
import org.researchzosho.librarian.CareerSources.Found;
import org.researchzosho.librarian.CareerSources.Opening;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.math.BigDecimal;

/**
 * The career search (docs/DESIGN_CAREER.md, step 3): the companies to look at, their openings, the cut, and the model's reading of the
 * openings nearest to what the person wants. The companies are the ones the person named, the ones they kept from an earlier search,
 * and the library's proposals from what they want and their working life; the openings come from {@link CareerSources}, the cut from
 * {@link CareerCut}. All of it is kept under {@code career/<person>/search/}: the companies, every opening read with the days it was
 * first and last seen, the readings, the person's reactions, and a record of each search, so a change to the reading can be judged
 * again from what was kept without reading the web again.
 */
public final class CareerFind {
    private CareerFind() { }

    private static final ObjectMapper M = new ObjectMapper();

    public static final String COMPANIES_KEY = "RESEARCHZOSHO_CAREER_COMPANIES", READINGS_KEY = "RESEARCHZOSHO_CAREER_READINGS", WATCH_READINGS_KEY = "RESEARCHZOSHO_CAREER_WATCH_READINGS";
    /** How many companies a search looks at, those the person named and kept first. */
    static int companiesMax() { return Math.max(1, Math.min(300, Config.getInt(COMPANIES_KEY, 60))); }
    /** How many openings that pass the model reads in one search. */
    static int readingsMax() { return Math.max(0, Math.min(400, Config.getInt(READINGS_KEY, 40))); }
    /** How many new openings the model reads each night for a person who watches. */
    static int watchReadingsMax() { return Math.max(0, Math.min(100, Config.getInt(WATCH_READINGS_KEY, 10))); }
    /** The setting for the searches through Exa one career search may make (career_exa). */
    public static final String EXA_KEY = "RESEARCHZOSHO_CAREER_EXA";
    /**
     * How many searches through Exa one career search may make, when an Exa key is set (0.8.5): four unless set, 0 turns them off. One a
     * title searched, and for a person who takes on site or remote one of each a title, in {@link #exaQueries}' order. In the trial of
     * 2026-11-27 the fourth search, that person's second title remote, gave 1.75 employers with a fitting opening not found before; the
     * fifth and sixth gave none. At $0.022 a search (25 results, Exa's price on 2026-11-27) four cost under nine cents. The nightly watch
     * makes none.
     */
    static int exaSearches() { return Math.max(0, Math.min(10, Config.getInt(EXA_KEY, EXA_SEARCHES))); }
    static final int EXA_SEARCHES = 4;
    /** At most this many openings from one company are read before a further one from any. */
    static final int PER_COMPANY = 3;
    /** The most companies the model proposes in one search: it cannot know who is hiring, and asked for more it names the famous. */
    static final int PROPOSALS_MAX = 5;
    /** The companies read at once: each needs a web search, and the search services answer a few at a time. */
    static volatile int THREADS = 3;

    static Path dir(LibraryStore store, Career.Seeker s) { return s.dir(store).resolve("search"); }

    // ---------------------------------------------------------------- what is kept

    static ObjectNode readObject(Path f) throws IOException {
        if (!Files.isRegularFile(f)) return M.createObjectNode();
        JsonNode j = JsonFiles.read(M, f);
        return j.isObject() ? (ObjectNode) j : M.createObjectNode();
    }

    static synchronized void write(Path f, JsonNode o) throws IOException {
        Files.createDirectories(f.getParent());
        Path tmp = f.resolveSibling(f.getFileName() + ".tmp");
        JsonFiles.write(M.writerWithDefaultPrettyPrinter(), tmp, o);
        Files.move(tmp, f, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
    }

    /** The companies on the list, in their order: each with its name, who put it there and why, its state, its feed and what reading it gave. */
    public static List<ObjectNode> companies(LibraryStore store, Career.Seeker s) throws IOException {
        List<ObjectNode> out = new ArrayList<>();
        for (JsonNode c : readObject(dir(store, s).resolve("companies.json")).path("companies")) if (c.isObject()) out.add((ObjectNode) c);
        return out;
    }

    public static void saveCompanies(LibraryStore store, Career.Seeker s, List<ObjectNode> cs) throws IOException {
        ObjectNode o = M.createObjectNode(); ArrayNode a = o.putArray("companies"); cs.forEach(a::add);
        write(dir(store, s).resolve("companies.json"), o);
    }

    /**
     * The openings kept: each one's particulars by its short name, without its words, which are kept apart ({@link #texts}) because only
     * the readings need them and a page reads the particulars every time; and what the mentions of the things kept out were worked out
     * against, so a change in that list works them out again.
     */
    record Kept(Map<String, ObjectNode> all, String mentionsBasis) { }

    static Kept kept(LibraryStore store, Career.Seeker s) throws IOException {
        ObjectNode root = readObject(dir(store, s).resolve("openings.json"));
        Map<String, ObjectNode> out = new LinkedHashMap<>();
        root.path("openings").properties().forEach(e -> { if (e.getValue().isObject()) out.put(e.getKey(), (ObjectNode) e.getValue()); });
        return new Kept(out, root.path("mentions_basis").asText(""));
    }

    /** Every opening read, by its short name. */
    static Map<String, ObjectNode> openings(LibraryStore store, Career.Seeker s) throws IOException { return kept(store, s).all(); }

    static void saveOpenings(LibraryStore store, Career.Seeker s, Map<String, ObjectNode> all, String mentionsBasis) throws IOException {
        ObjectNode o = M.createObjectNode().put("mentions_basis", mentionsBasis); ObjectNode m = o.putObject("openings"); all.forEach(m::set);
        write(dir(store, s).resolve("openings.json"), o);
    }

    /** The openings' own words, by short name. */
    static Map<String, String> texts(LibraryStore store, Career.Seeker s) throws IOException {
        Map<String, String> out = new HashMap<>();
        readObject(dir(store, s).resolve("texts.json")).path("texts").properties().forEach(e -> out.put(e.getKey(), e.getValue().asText("")));
        return out;
    }

    static void saveTexts(LibraryStore store, Career.Seeker s, Map<String, String> texts) throws IOException {
        ObjectNode o = M.createObjectNode(); ObjectNode m = o.putObject("texts"); texts.forEach(m::put);
        write(dir(store, s).resolve("texts.json"), o);
    }

    /** What the list of things kept out is, as the mentions are worked out against it. */
    static String mentionsBasis(List<String> keepOut) { return CareerSources.id("out|" + String.join("\n", keepOut)); }

    /** Each opening's mentions of the things kept out, worked out again from its words. */
    static void remention(Map<String, ObjectNode> all, Map<String, String> texts, List<String> keepOut) {
        for (ObjectNode o : all.values()) {
            List<String> m = CareerCut.mentions(texts.getOrDefault(o.path("id").asText(), ""), keepOut);
            if (m.isEmpty()) o.remove("mentions"); else { ArrayNode a = o.putArray("mentions"); m.forEach(a::add); }
            List<String> rc = CareerCut.remoteCountriesIn(texts.getOrDefault(o.path("id").asText(), ""));   // where its own words say its remote work is (0.8.5)
            if (rc.isEmpty()) o.remove("remote_countries"); else { ArrayNode a = o.putArray("remote_countries"); rc.forEach(a::add); }
        }
    }

    static List<String> mentionsOf(ObjectNode o) { List<String> out = new ArrayList<>(); for (JsonNode x : o.path("mentions")) out.add(x.asText()); return out; }

    /** The particulars and the words of what was read, saved together, with the mentions worked out against the list kept out now. */
    static void saveAll(LibraryStore store, Career.Seeker s, Map<String, ObjectNode> all, Map<String, String> texts) throws IOException {
        List<String> keepOut = CareerSearch.keepOut(store, s);
        remention(all, texts, keepOut);
        CareerPlacing.place(store, s, all, CareerPlacing.LOOKUPS_MOST);   // a remote opening's town placed in its country, kept with it (0.8.5)
        saveTexts(store, s, texts);
        saveOpenings(store, s, all, mentionsBasis(keepOut));
    }

    static ObjectNode readings(LibraryStore store, Career.Seeker s) throws IOException { return readObject(dir(store, s).resolve("readings.json")); }
    static ObjectNode reactions(LibraryStore store, Career.Seeker s) throws IOException { return readObject(dir(store, s).resolve("reactions.json")); }

    static Opening of(ObjectNode j) {
        return new Opening(j.path("id").asText(), j.path("company").asText(), j.path("title").asText(), j.path("location").asText(), j.path("remote").asBoolean(false), j.path("url").asText(),
                j.path("posted").asText(), j.path("posted_note").asText(), j.path("source").asText(), j.path("text").asText(), j.path("detail").asText(), j.path("pay").asText());
    }

    static ObjectNode json(Opening o) {
        return M.createObjectNode().put("id", o.id()).put("company", o.company()).put("title", o.title()).put("location", o.location()).put("remote", o.remote()).put("url", o.url())
                .put("posted", o.posted()).put("posted_note", o.postedNote()).put("source", o.source()).put("detail", o.detail()).put("pay", o.pay());
    }

    /**
     * What a read brought, into what is kept: a new opening dated today, one seen again marked so; when the read was a company's whole
     * list, its openings that are no longer on it are marked gone today.
     */
    static void merge(Map<String, ObjectNode> all, Map<String, String> texts, List<Opening> got, String listed, boolean whole, String today) {
        String now = Instant.now().truncatedTo(ChronoUnit.SECONDS).toString();
        synchronized (all) {
            Set<String> seen = new HashSet<>();
            for (Opening o : got) {
                if (o.title().isBlank()) continue;
                seen.add(o.id());
                if (!o.text().isBlank()) texts.put(o.id(), o.text());
                ObjectNode was = all.get(o.id()), j = json(o);
                if (was != null) j.put("first_seen", was.path("first_seen").asText(today)).put("first_seen_at", was.path("first_seen_at").asText(""));
                else j.put("first_seen", today).put("first_seen_at", now);
                if (was != null && !was.path("posted").asText("").isEmpty() && was.path("posted_note").asText("").isEmpty() && (o.posted().isBlank() || o.postedNote().equals("about")))
                    j.put("posted", was.path("posted").asText()).put("posted_note", "");   // the day a record said stands over a day counted back from "5 days ago" (0.8.5)
                j.put("last_seen", today).put("listed", listed);
                all.put(o.id(), j);
            }
            if (whole && !listed.isEmpty())
                for (ObjectNode o : all.values())
                    if (o.path("listed").asText().equals(listed) && !seen.contains(o.path("id").asText()) && o.path("gone").asText("").isEmpty()) o.put("gone", today);
        }
    }

    // ---------------------------------------------------------------- the search

    /** Where a search tells how far it has come: a sentence for the runs page. */
    public interface Progress { void at(String sentence); }

    /** The search, as the library's runs run it: the cut, the companies, their openings, the open listings, the readings. A sentence on what it found. */
    public static String run(LibraryStore store, Career.Seeker s, Progress progress, BooleanSupplier stop) throws IOException { return run(store, s, progress, stop, ""); }

    /**
     * As above; {@code vary} is a change for this search only, in the person's words: the run's cut, the field and the keep-outs come from
     * the standing record with the words applied, kept with the run's record and never as the person's decisions.
     */
    public static String run(LibraryStore store, Career.Seeker s, Progress progress, BooleanSupplier stop, String vary) throws IOException {
        SearchTally.Work searches = SearchTally.begin("this career search", paidMost());   // what it searched, by the engine that answered, and the most it pays for
        CareerLookups.Run lookups = CareerLookups.begin(store);   // its look-ups of employers: asked once, kept for the library, the free engine first
        try { return search(store, s, progress, stop, vary, searches, lookups); }
        finally { CareerLookups.end(lookups); SearchTally.end(searches); }
    }

    /**
     * The most paid searches one career search makes (0.8.5): the search by site's, the lists' of employers, the look-ups' of employers,
     * and Exa's when its key is set: 9, 8 and 20, and career_exa (4 unless set). Each part holds to its own most; this is their sum, held
     * to as a whole too. The research of a decided field is a run of its own and holds to its own most (CareerEmployers.PAID_MOST, once a month).
     */
    static int paidMost() { return CareerSources.discoverQueries() + CareerTargets.SEARCHES + CareerLookups.PAID_MOST + (ExaSearchTool.keySet() ? exaSearches() : 0); }

    private static String search(LibraryStore store, Career.Seeker s, Progress progress, BooleanSupplier stop, String vary, SearchTally.Work searches, CareerLookups.Run lookups) throws IOException {
        String today = LocalDate.now().toString();
        CareerSources.forgetNotes();   // what the web search says of a paid engine it passed over, said once in the summary
        SAID.remove();
        BY_SITE.remove();
        FIELD.remove();
        CareerVariation.Variation var = null;
        if (vary != null && !vary.isBlank()) {
            progress.at("Reading what you said for this search");
            var = CareerVariation.read(store, s, vary);
            Career.log(store, s, var.said());
            for (String n : var.named()) CareerSearch.addCompany(store, s, n, "what you said for this search");
        }
        readFirst(store, s, progress);
        progress.at("Making the filter from what you want");
        Cut cut = var == null ? CareerCut.current(store, s) : CareerCut.make(store, s, var.wants(), var.keepOut(), "this search", false);
        String fellBack = var == null ? CareerCut.FELL_BACK.get() : "";   // the model gave no new cut: the summary says first which one this search used (0.8.5)
        progress.at("Drawing how seats are filled for you");
        CareerShape.Shape shape = CareerShape.current(store, s);   // how seats for this work in this place are filled: what the search reads and what it skips
        Career.log(store, s, CareerShape.logLine(shape));
        if (shape.has("referral")) {
            List<String> names = new ArrayList<>();
            for (ObjectNode n : CareerSearch.named(store, s)) names.add(n.path("name").asText(""));
            Career.log(store, s, "Seats are filled through people who know people, so the names you gave are the way in" + (names.isEmpty() ? "; you have named nobody yet. Name the people and the employers you know, in the interview or with career company and a name, and the search keeps them first." : ": " + Career.and(names) + ". The search keeps them first."));
        }
        if (shape.has("appointment")) Career.log(store, s, "Seats are filled by rounds and appointments, so the search reads where the institutions are listed and the openings of those on the list, and the watch keeps reading them.");
        progress.at("Gathering the companies of your place from the public records");
        int known = 0, readCompanies = 0;
        try {
            known = CareerCompanies.refresh(store, s, cut, stop);
            if (known > 0 && var == null) { progress.at("Reading the companies of your place against what you want"); readCompanies = CareerCompanies.read(store, s, cut, 60, stop); }   // the readings are against what the person decided; a change for one search leaves them
        } catch (RuntimeException e) { Career.log(store, s, "The companies of your place could not be gathered: " + e.getMessage()); }
        progress.at("Choosing the companies to look at");
        CareerSources.Wanted wanted = wanted(cut, var == null ? CareerSearch.keepOut(store, s) : var.keepOut());   // what the boards are read for, from the cut, for the whole search
        List<ObjectNode> list;
        CareerSources.WANTED.set(wanted);   // a found posting's check reads its board as the employer's read will, once
        try { list = companyList(store, s, cut, shape, progress, stop, var, true); } finally { CareerSources.WANTED.remove(); }
        List<ObjectNode> look = new ArrayList<>();
        for (ObjectNode c : list) if (lookedAt(c)) look.add(c);
        Map<String, ObjectNode> all = openings(store, s);
        Map<String, String> texts = texts(store, s);
        AtomicInteger done = new AtomicInteger();
        progress.at("Reading the companies' openings, 0 of " + look.size() + " done");
        ExecutorService pool = Executors.newFixedThreadPool(Math.max(1, THREADS));
        DriveClient.Purse purse = DriveClient.purse();   // the job's: the readers' model calls go on the ledger with the job's own
        try {
            List<Future<?>> fs = new ArrayList<>();
            List<String> towns = towns(cut, List.of(Career.location(store, s)));
            for (ObjectNode c : look) fs.add(pool.submit(() -> {
                DriveClient.useFor(purse);
                if (stop.getAsBoolean()) return null;
                String name = c.path("name").asText();
                progress.at("Reading the openings of " + name + (c.has("feed") ? " on " + c.path("feed").path("system").asText("its board") : ", looking for its careers page first") + "; " + done.get() + " of " + look.size() + " employers done");
                readOne(store, c, cut, towns, wanted, all, texts, today);
                progress.at("Reading the companies' openings, " + done.incrementAndGet() + " of " + look.size() + " done");
                return null;
            }));
            for (Future<?> f : fs) { try { f.get(); } catch (Exception e) { /* one company's failure is its own note, never the search's */ } }
        } finally { pool.shutdownNow(); }
        String fieldSaid = fieldAtEnd(store, s, list, cut, all, texts, progress, stop);   // the field's research this search filed: its employers now, when it ended meanwhile; else where it stands
        if (!fieldSaid.isEmpty()) { Career.log(store, s, fieldSaid); SAID.get().add(fieldSaid); }
        int past = CareerSources.EXTRA_READS_MAX - Math.max(0, wanted.reads().get());
        if (past > 0) Career.log(store, s, "The search read " + past + (past == 1 ? " posting's own page" : " postings' own pages") + " past their boards' lists, for the places of a row in several or a posting's day, "
                + "each for an opening whose title can be shown; it reads at most " + CareerSources.EXTRA_READS_MAX + " in a search.");
        String later = laterLine(wanted, list);
        if (!later.isEmpty()) { Career.log(store, s, later); SAID.get().add(later); }
        saveCompanies(store, s, list);
        try {   // what the cards and the sites said of the companies of the place goes back to their record, and those are read again with it
            Set<String> learned = new LinkedHashSet<>(CareerCompanies.learn(store, s, list));
            learned.addAll(CareerCompanies.learnFromShelves(store, s));   // and the cards of companies the list no longer carries
            if (!learned.isEmpty() && !stop.getAsBoolean()) { progress.at("Reading again the companies of your place whose size or stage a card gave"); CareerCompanies.read(store, s, cut, learned.size(), stop, learned); }
        } catch (RuntimeException e) { Career.log(store, s, "The sizes the cards gave could not be written back to the companies of your place: " + e.getMessage()); }
        int hn = 0, usa = 0;
        if (!stop.getAsBoolean()) {
            if (shape.reads(CareerShape.READS_HN)) {   // a software and startup board: read for the trades it carries, skipped for the others
                progress.at("Reading the openings in Hacker News's Who is hiring");
                List<Opening> h = CareerSources.hackerNews();
                hn = h.size();
                merge(all, texts, h, "", false, today);
            }
            if (CareerSources.usaJobsReady() && shape.reads(CareerShape.READS_USAJOBS)) {
                progress.at("Reading USAJobs");
                List<Opening> u = CareerSources.usaJobs(cut.titles());
                usa = u.size();
                merge(all, texts, u, "", false, today);
            }
        }
        saveAll(store, s, all, texts);
        try { scoreSources(store, s, list, cut); } catch (RuntimeException e) { Career.log(store, s, "The sources' score could not be kept: " + e.getMessage()); }
        View v = view(store, s, cut, var == null ? null : var.keepOut());   // by this run's cut: the standing one, or the one made for this search
        List<String> kinds = CareerKind.readKeepOuts(store, s);   // what each keep-out is; a kind of employer is read against what the employers say of themselves
        if (!kinds.isEmpty() && !stop.getAsBoolean() && CareerKind.tell(store, s, v, kinds, all, texts, progress, stop) > 0) v = view(store, s, cut, var == null ? null : var.keepOut());
        int cards = stop.getAsBoolean() ? 0 : CareerCompany.fileForPassing(store, s, v, "person");
        if (cards > 0) progress.at("Filed " + cards + (cards == 1 ? " company card" : " company cards") + ", research runs that follow this one");
        int read = stop.getAsBoolean() ? 0 : readSome(store, s, v, readingsMax(), progress, stop);
        v = view(store, s, cut, var == null ? null : var.keepOut());
        ObjectNode spent = CareerLookups.record(searches, lookups);   // its web searches are all made by now: kept with the search's record, said in its report (0.8.5)
        snapshot(store, s, v, cut, var == null ? "" : var.words(), spent);
        String kindSaid = CareerKind.said(store, s, v);
        String why = whyLine(CareerSources.notesSoFar(), searches.calls().values().stream().mapToInt(Integer::intValue).sum(), searches.paid(), WebSearchTool.paidSet());   // why the web searches went where they went, before what was paid
        String town = CareerCut.townAsked(v.cut(), JOB.get() == null || JOB.get().isBlank() ? "researchzosho career" : "");   // a town of two countries' name, found wherever in the search: the search went on with it unplaced, and asks first (0.8.5)
        String said = account((town + " " + fellBack).strip(), summary(v, look.size(), hn, usa, read), kindSaid, recordsSaid(known, readCompanies), SAID.get(), CareerLookups.line(spent), why);
        SAID.remove();
        Career.log(store, s, said);
        return said + (stop.getAsBoolean() ? " The search was stopped before it finished." : "");
    }

    /**
     * Where each employer hires, by its key (0.8.5): the country nine in ten of its openings that name one name, when five or more do (CareerCut.hiresIn), from the
     * openings read of it, gone ones aside; none for an employer whose openings say only "Remote" or name no country.
     */
    static Map<String, String> hiresIn(Iterable<ObjectNode> all) {
        Map<String, List<String>> places = new HashMap<>();
        for (ObjectNode j : all) {
            if (!j.path("gone").asText("").isEmpty()) continue;
            String listed = j.path("listed").asText("");
            places.computeIfAbsent(CareerSearch.key(listed.isEmpty() ? j.path("company").asText("") : listed), k -> new ArrayList<>()).add(j.path("location").asText(""));
        }
        Map<String, String> out = new HashMap<>();
        for (Map.Entry<String, List<String>> e : places.entrySet()) { String c = CareerCut.hiresIn(e.getValue()); if (!c.isEmpty()) out.put(e.getKey(), c); }
        return out;
    }

    /** A town and a US state's code as a board writes a place: "Columbus, OH", "Columbus OH (+3)"; a town of one to three words. */
    static final Pattern TOWN_STATE = Pattern.compile("^(\\p{L}[\\p{L}.']*(?:[ -]\\p{L}[\\p{L}.']*){0,2}),?\\s+([A-Z]{2})(?:\\s*\\(\\+\\d+\\))?$");

    /** Each employer's towns in each US state, by its key, from the places of its openings, gone ones aside (0.8.5). */
    static Map<String, Map<String, Set<String>>> townsIn(Iterable<ObjectNode> all) {
        Map<String, Map<String, Set<String>>> out = new HashMap<>();
        for (ObjectNode j : all) {
            if (!j.path("gone").asText("").isEmpty()) continue;
            String listed = j.path("listed").asText(""), k = CareerSearch.key(listed.isEmpty() ? j.path("company").asText("") : listed);
            for (String part : j.path("location").asText("").split(";")) {
                Matcher m = TOWN_STATE.matcher(part.strip());
                if (m.matches() && CareerPortals.US_STATES.containsKey(m.group(2))) out.computeIfAbsent(k, x -> new HashMap<>()).computeIfAbsent(m.group(2), x -> new LinkedHashSet<>()).add(m.group(1).strip());
            }
        }
        return out;
    }

    /**
     * An office named by the employer's own name for it, read as its town (0.8.5): "Norwood Ops Cols C Oh" at an employer whose openings name
     * Columbus, Cleveland, Akron and Cincinnati in Ohio is "Norwood Ops Cols C Oh (Columbus, OH)". A part of the place that ends in a US state's
     * code, in any case, and names none of the employer's towns there nor a town of its own before a comma, takes the one town of them a
     * word of it abbreviates (three letters or more and shorter than the town's name, the first the same, the rest in order); with none or
     * several, it stays as it is.
     */
    static Opening officeTown(Opening o, Map<String, Set<String>> byState) {
        if (o.location().isBlank() || byState.isEmpty()) return o;
        List<String> parts = new ArrayList<>();
        boolean changed = false;
        for (String part : o.location().split(";")) {
            String p = part.strip(), more = "";
            Matcher plus = Pattern.compile("\\s*\\(\\+\\d+\\)$").matcher(p);
            if (plus.find()) { more = p.substring(plus.start()); p = p.substring(0, plus.start()); }
            String[] w = p.split("\\s+");
            String st = w[w.length - 1].toUpperCase(Locale.ROOT);
            boolean named = w.length > 1 && w[w.length - 2].endsWith(",");   // "Muskegon, Mi": the part names its own town
            Set<String> towns = w.length < 2 || named || !w[w.length - 1].matches("\\p{L}{2}") ? null : byState.get(st);
            String found = null;
            int n = 0;
            String core = p;
            if (towns != null && towns.stream().noneMatch(t -> CareerCut.has(core, t)))
                for (String t : towns) for (int i = 0; i < w.length - 1; i++) if (w[i].length() >= 3 && w[i].matches("\\p{L}+") && w[i].length() < t.split("[ -]")[0].length() && CareerSystems.abbreviates(w[i], t)) { found = t; n++; break; }
            if (n == 1) { parts.add(p + " (" + found + ", " + st + ")" + more); changed = true; }
            else parts.add(part.strip());
        }
        return changed ? o.withLocation(String.join("; ", parts)) : o;
    }

    /**
     * An opening as the judge reads it (0.8.5): one that says only "Remote" takes where it hires, when its own words name the country of
     * its remote work, else when its employer's other openings do: "Remote (hires in United States)". A remote seeker in that country
     * then has it among the fits, one elsewhere among the near misses; with nothing to say where, it is a near miss as before.
     */
    static Opening placed(ObjectNode j, Map<String, String> hires) {
        Opening o = of(j);
        if (!(o.remote() || CareerSources.remote(o.location()))) return o;
        if (!CareerCut.bareRemote(o.location()))   // a town and no country: the country it was placed in when it was read, "Paris (France)" (0.8.5)
            return j.path("country").asText("").isEmpty() || !CareerCut.namesNoCountry(o.location()) ? o : o.withLocation(CareerPlacing.withCountry(o.location(), j.path("country").asText()));
        List<String> own = new ArrayList<>();
        for (JsonNode c : j.path("remote_countries")) own.add(c.asText());
        String listed = j.path("listed").asText("");
        String where = !own.isEmpty() ? String.join(" or ", own) : hires.getOrDefault(CareerSearch.key(listed.isEmpty() ? o.company() : listed), "");
        return where.isEmpty() ? o : o.withLocation((o.location().isBlank() ? "Remote" : o.location().strip()) + " (hires in " + where + ")");
    }

    /**
     * The employers a list kept under a name made from their board's identifier, "F3e1d2c4 a5b6 4c7d 8e9f 0a1b2c3d4e5f" (0.8.5): named
     * again as the board's own answer names them, their openings with them, and the log says so; one its board does not name keeps its
     * name until a search finds one. A Workday employer kept under one posting's legal entity in a country ("Acme UK Limited" at the board
     * "acme") is named as its board, Acme, the same way (0.8.5, CareerSystems.inCountry).
     */
    static void namedAgain(LibraryStore store, Career.Seeker s, List<ObjectNode> cs) throws IOException {
        Map<String, String> renamed = new LinkedHashMap<>();
        for (ObjectNode c : cs) {
            String old = c.path("name").asText("");
            if (c.path("feed").path("kind").asText("").equals("workday") && c.path("by").asText("").equals("library")) {   // a posting's legal entity in a country, kept as the employer by an earlier version: its employer (0.8.5)
                String n = CareerSystems.organisation(old, c.path("feed").path("token").asText("").split("/")[0]);   // its internal code first (0.8.5), or its entity in a country
                if (!n.isBlank() && !n.equals(old)) { c.put("name", n); renamed.put(old, n); continue; }
            }
            if (!CareerSystems.identifierName(old) || !c.path("feed").isObject()) continue;
            String n = CareerSources.boardName(new CareerSources.Feed(c.path("feed").path("kind").asText(""), c.path("feed").path("token").asText(""), c.path("feed").path("how").asText("")));
            if (n.isBlank() || CareerSystems.identifierName(n)) continue;
            c.put("name", n.strip());
            renamed.put(old, n.strip());
        }
        if (renamed.isEmpty()) return;
        Kept k = kept(store, s);
        for (ObjectNode o : k.all().values()) {
            String listed = renamed.get(o.path("listed").asText("")), company = renamed.get(o.path("company").asText(""));
            if (listed != null) o.put("listed", listed);
            if (company != null) o.put("company", company);
        }
        saveOpenings(store, s, k.all(), k.mentionsBasis());
        saveCompanies(store, s, cs);
        List<String> names = new ArrayList<>(renamed.values());
        Career.log(store, s, (names.size() == 1 ? "An employer on your list is now named as its hiring board names it: " : names.size() + " employers on your list are now named as their hiring boards name them: ") + Career.and(names) + ".");
    }

    /** One employer's openings read and kept on its record: its board, its size, the openings merged into the search's; for the search's readers and the field's research joining. */
    static void readOne(LibraryStore store, ObjectNode c, Cut cut, List<String> towns, CareerSources.Wanted wanted, Map<String, ObjectNode> all, Map<String, String> texts, String today) {
        String name = c.path("name").asText();
        CareerSources.WANTED.set(wanted);
        Found f;
        try { f = readCompany(c, cut, towns); } finally { CareerSources.WANTED.remove(); }
        sizeOf(store, c, f, today);
        synchronized (c) {
            c.put("read_at", today).put("openings", f.openings().size()).put("note", f.note());
            stillListed(c, f);
            if (f.feed() != null) c.putObject("feed").put("kind", f.feed().kind()).put("token", f.feed().token()).put("how", f.feed().how()).put("system", f.feed().system());
            else c.remove("feed");
        }
        merge(all, texts, f.openings(), name, f.feed() != null && f.note().isEmpty(), today);
        if (c.has("posting")) merge(all, texts, List.of(of((ObjectNode) c.get("posting"))), name, false, today);   // the posting a portfolio board gave, read from its page
    }

    /** The keep-outs with the person's current employers added, those they did not name themselves, so every source's names and every opening are judged against them as against a keep-out. */
    static List<String> withCurrent(List<String> keepOut, List<String> employers, Set<String> named) {
        List<String> out = new ArrayList<>(keepOut);
        for (String e : employers) if (!named.contains(CareerSearch.key(e)) && out.stream().noneMatch(k -> k.equalsIgnoreCase(e))) out.add(e);
        return out;
    }

    /**
     * A search with something handed over but no reading written yet writes the reading first and drafts what the person wants from it,
     * as the page's button would: the guesses the cut and the search run on until the person decides. A reading with no draft gets its
     * draft. True when something was written.
     */
    static boolean readFirst(LibraryStore store, Career.Seeker s, Progress progress) throws IOException {
        boolean noReading = Career.readingKept(store, s).isBlank(), noDraft = Career.wantsKept(store, s).path("dimensions").isEmpty();
        if (noReading && Career.evidence(store, s).isEmpty()) return false;
        if (!noReading && !noDraft) return false;
        progress.at(noReading ? "Reading your working life first, since no reading was written yet" : "Drafting what you want from the reading first");
        if (noReading && Career.reading(store, s).isBlank()) return false;
        Career.wants(store, s);
        Career.log(store, s, (noReading ? "The search wrote the reading of your working life first, since none was written yet, and drafted what you want from it" : "The search drafted what you want from the reading first")
                + ": the guesses it runs on until you decide. Decide the topics on your page, or answer the reading's questions, and the next search goes by them.");
        return true;
    }

    /** A company's openings: from the feed an earlier search found, when it still answers; else found again through a search for its careers page. */
    /**
     * How long a search takes, as measured on 2026-11-27 (free engine): about five to ten minutes of its own; the research of a decided
     * field, which until 0.8.4 it waited for, runs as a run of its own beside it (CareerEmployers.TAKES).
     */
    static final String TAKES = "It takes about five to ten minutes. The first search in a month for a field you decided also starts the research of that field's employers, a run of its own of "
            + CareerEmployers.TAKES + "; the search does not wait for it, and its employers join your list when it ends.";

    static Found readCompany(ObjectNode c, Cut cut) { return readCompany(c, cut, towns(cut, List.of())); }

    /**
     * What a search says of the sites that asked the library to come back later (0.8.4): "Workable asked the library to come back later,
     * so the employers on it keep their boards and are read at the next search; the search waited at most a minute for it in all." A site
     * that is not a hiring system is named as one (0.8.5): "The site companies-directory.example, which is not a hiring system, asked the
     * same; the search went on without it this time." The employers whose board is not known yet for it (NOT_KNOWN_YET) are counted.
     * "" when none did.
     */
    static String laterLine(CareerSources.Wanted w, List<ObjectNode> list) {
        Set<String> systems = new LinkedHashSet<>(), others = new LinkedHashSet<>();
        for (String h : w.laterSites().keySet()) { CareerSources.Site site = CareerSources.siteOf("https://" + h + "/"); if (site != null) systems.add(site.system()); else others.add(h); }
        int unknown = 0;
        for (ObjectNode c : list) if (CareerSources.NOT_KNOWN_YET.equals(c.path("note").asText(""))) unknown++;
        List<String> said = new ArrayList<>();
        if (!systems.isEmpty()) {
            String it = systems.size() == 1 ? "it" : "them";
            said.add(Career.and(new ArrayList<>(systems)) + " asked the library to come back later, so the employers on " + it + " keep their boards and are read at the next search"
                    + (unknown == 0 ? "" : ", and the next search looks again for the boards of " + (unknown == 1 ? "1 employer" : unknown + " employers") + " that may be on " + it)
                    + "; the search waited at most a minute for " + it + " in all.");
        }
        if (!others.isEmpty())
            said.add((others.size() == 1 ? "The site " : "The sites ") + Career.and(new ArrayList<>(others)) + (others.size() == 1 ? ", which is not a hiring system, asked " : ", which are not hiring systems, asked ")
                    + (systems.isEmpty() ? "the library to come back later" : "the same") + "; the search went on without " + (others.size() == 1 ? "it" : "them") + " this time.");
        return String.join(" ", said);
    }

    /**
     * What a search reads the boards for (0.8.4): the openings whose title the cut lets through (judged as the page judges it, with
     * the keep-outs) and, for a row whose list line names a place, those in a place the cut lets through; a read past a board's list
     * (a row's own record or page) is made only for such a row, at most {@link CareerSources#EXTRA_READS_MAX} in the whole search.
     */
    static CareerSources.Wanted wanted(Cut cut, List<String> keepOut) {
        Cut places = new Cut(List.of(), List.of(), List.of(), List.of(), cut.places(), cut.remote(), cut.remoteWhere(), List.of(), List.of(), 0, 0, cut.by(), cut.at(), cut.basis(),
                cut.nearby(), cut.nearKm(), List.of(), List.of(), cut.placeGuess(), cut.around(), cut.townsAt());
        return new CareerSources.Wanted(
                title -> CareerCut.judge(cut, CareerSources.opening("", title, "", false, "about:" + title, "", "", "", "", "", ""), keepOut, List.of()).passes(),
                place -> CareerCut.judge(places, CareerSources.opening("", "", place, CareerSources.remote(place), "about:" + place, "", "", "", "", "", ""), List.of(), List.of()).passes(),
                CareerSources.EXTRA_READS_MAX);
    }

    /** The towns an institution's openings are cut to: the places decided and those around them, else the library's guess, else the record's own. */
    static List<String> towns(Cut cut, List<String> recordPlace) {
        List<String> out = new ArrayList<>(cut.places());
        for (String n : cut.nearby()) if (!out.contains(n)) out.add(n);
        if (out.isEmpty()) out.addAll(cut.preferPlaces());
        if (out.isEmpty()) for (String p : recordPlace) for (String w : p.split("\\s*,\\s*")) if (!w.isBlank() && !out.contains(w.strip())) out.add(w.strip());
        return out;
    }

    static Found readCompany(ObjectNode c, Cut cut, List<String> towns) {
        String name = c.path("name").asText();
        List<String> anchors = new ArrayList<>();
        for (JsonNode a : c.path("anchors")) if (!a.asText("").isBlank()) anchors.add(a.asText());
        JsonNode feed = c.path("feed");
        if (feed.isObject()) {
            CareerSources.Feed had = new CareerSources.Feed(feed.path("kind").asText(), feed.path("token").asText(), feed.path("how").asText());
            Found f = CareerSources.read(had, name, cut.titles());
            if (f != null && (anchors.isEmpty() || f.feed() == null || CareerSources.anchored(f, anchors))) return f;
            if (f == null) CareerLookups.boardFailed(had);   // it did not answer: not read again in this search, and the employer is looked up by its name
            if (f != null) synchronized (c) {   // a board kept from before that names none of the record's words: a namesake's, with the site and the size that came from it
                c.remove("feed"); c.remove("site"); c.remove("site_at");
                if (!c.path("people").path("source").asText("").startsWith("its company card")) c.remove("people");
            }
        }
        if (c.path("site").asText("").isEmpty() && c.path("from").asText("").equals("sources"))   // an institution a register listed, with no site of its own: through the organisation it belongs to when its own name gives nothing
            return CareerPortals.find(name, towns, cut.titles(), anchors);
        return CareerSources.openings(name, cut.titles(), anchors);
    }

    /**
     * A company found hiring for a posting the web search turned up: when the company's own board, read just now, no longer lists that
     * posting, the search engine's copy was stale, and the reason the company is on the list says so rather than claiming a hiring.
     */
    static void stillListed(ObjectNode c, Found f) {
        String why = c.path("why").asText("");
        int at = why.indexOf(", found in a search of the hiring sites.");
        if (!why.startsWith("It is hiring for ") || at < 0 || f.feed() == null) return;
        String posting = why.substring("It is hiring for ".length(), at), k = CareerSearch.key(posting);
        for (Opening o : f.openings()) { String t = CareerSearch.key(o.title()); if (!t.isEmpty() && (t.contains(k) || k.contains(t))) return; }
        c.put("why", "A search of the hiring sites found its page for " + posting + ", but its own board no longer lists that opening.");
    }

    /**
     * The company's website and its size, the size tied to the site, so a namesake's never passes for the company's. Each is looked up
     * once for the whole library and kept ({@link CareerLookups}): a search reads what is kept while it serves, and a size the person
     * set comes before every other.
     */
    static void sizeOf(LibraryStore store, ObjectNode c, Found f, String today) {
        String name = c.path("name").asText(), as = CareerLookups.nameOf(name, f.feed());   // what is kept of it: under its name, or under its board's other spelling
        if (f.feed() != null && (f.note() == null || f.note().isEmpty())) CareerLookups.boardSeen(as, f.feed());
        String had = c.path("site").asText("");
        if (!had.isEmpty() && !had.equals(CareerSize.ownSite(name, had))) synchronized (c) {   // a site kept before 2026-11-27 as a whole address, or the page of a list: its host, or none
            if (CareerSize.ownSite(name, had).isEmpty()) c.remove("site"); else c.put("site", CareerSize.ownSite(name, had));
        }
        if (c.path("site").asText("").isEmpty() && f.feed() != null) {
            String kept = CareerLookups.site(as), site;   // the website confirmed for this employer lately; "-" when none was
            if (!kept.isEmpty()) { site = kept.equals("-") ? "" : kept; CareerLookups.fromKept(); }
            else {
                CareerLookups.Asked asked = CareerLookups.asking();
                site = CareerSize.findSite(name, f.feed());
                if (!site.isEmpty() || !asked.unanswered()) CareerLookups.siteFound(as, site);   // that none was confirmed, only after searches that answered
            }
            synchronized (c) { c.put("site", site).put("site_at", today); }
        }
        CareerSize.People kept = CareerLookups.people(as);
        boolean yours = kept != null && kept.source().equals("you");
        CareerSize.People fromCard = yours ? null : CareerCompany.people(store, name);   // the dossier's claims first, after the person's own word: each with its source and its class
        if (c.path("stage").asText("").isEmpty()) { String st = CareerCompany.stage(store, name); if (!st.isEmpty()) synchronized (c) { c.put("stage", st).put("stage_by", "its company card"); } }
        CareerSize.People first = yours ? kept : fromCard;
        if (first != null) { synchronized (c) { c.remove("people_none_at"); c.putObject("people").put("low", first.low()).put("high", first.high()).put("source", first.source()).put("at", first.at()); } return; }
        String site = c.path("site").asText("");
        if (site.isEmpty() || (c.has("people") && !monthOld(c.path("people").path("at").asText(""))) || (c.has("people_none_at") && !monthOld(c.path("people_none_at").asText("")))) return;
        CareerSize.People p;
        if (kept != null || CareerLookups.noPeople(as)) { p = kept; CareerLookups.fromKept(); }
        else {
            CareerLookups.Asked asked = CareerLookups.asking();
            p = CareerSize.lookup(name, site);
            if (p != null || !asked.unanswered()) CareerLookups.peopleFound(as, p);
        }
        synchronized (c) {
            if (p == null) { c.put("people_none_at", today); return; }
            c.remove("people_none_at");
            c.putObject("people").put("low", p.low()).put("high", p.high()).put("source", p.source()).put("at", p.at());
        }
    }

    static boolean monthOld(String day) { try { return LocalDate.parse(day).isBefore(LocalDate.now().minusDays(30)); } catch (Exception e) { return true; } }

    /** What the library knows of a company on the list, for the cut: its size and its board's opening count. */
    static CareerCut.Company companyOf(ObjectNode c) { return companyOf(c, null, List.of()); }

    /** As above, with what the model read of the employer's own words against the kinds of employer the person rules out; a company they keep is never kept out for its kind. */
    static CareerCut.Company companyOf(ObjectNode c, ObjectNode employer, List<String> kinds) {
        if (c == null) return employer == null || kinds.isEmpty() ? null : new CareerCut.Company(null, 0, CareerKind.ruledOut(employer, kinds), CareerKind.does(employer));
        if (!kinds.isEmpty() && !c.path("state").asText("").equals("kept")) {
            CareerCut.Company plain = companyOf(c, null, List.of());
            return new CareerCut.Company(plain.people(), plain.openings(), CareerKind.ruledOut(employer, kinds), CareerKind.does(employer));
        }
        CareerSize.People p = c.has("people") ? new CareerSize.People(c.path("people").path("low").asInt(), c.path("people").path("high").asInt(), c.path("people").path("source").asText(""), c.path("people").path("at").asText("")) : null;
        return new CareerCut.Company(p, c.has("feed") ? c.path("openings").asInt(0) : 0);
    }

    /** Whether a company on the list is looked at by a search: not dropped, not kept out, and not one of the library's that gave way. */
    static boolean lookedAt(ObjectNode c) { String st = c.path("state").asText(""); return !st.equals("dropped") && !st.equals("out") && !st.equals("gone"); }

    /**
     * The companies a search looks at: the person's named ones and kept ones, the library's earlier ones that still have an opening
     * passing, then the boards, the hiring sites and the model's proposals to fill the rest; a company of the library's with nothing
     * passing gives way. Dropped companies stay on the list as dropped, so they are never proposed again; companies kept out are never
     * on it.
     */
    static List<ObjectNode> companyList(LibraryStore store, Career.Seeker s, Cut cut) throws IOException { return companyList(store, s, cut, CareerShape.current(store, s)); }

    /** As above, for a shape already drawn: the boards and the hiring sites are read only when seats for this work are filled through them. */
    static List<ObjectNode> companyList(LibraryStore store, Career.Seeker s, Cut cut, CareerShape.Shape shape) throws IOException { return companyList(store, s, cut, shape, sentence -> { }, () -> false, null, false); }

    /**
     * As above, within a run: the research of the employers in a decided field says where it is through {@code progress} and stops with the
     * run; with {@code var}, the topics and the keep-outs are the run's own, from a change for this search only.
     */
    static List<ObjectNode> companyList(LibraryStore store, Career.Seeker s, Cut cut, CareerShape.Shape shape, Progress progress, BooleanSupplier stop, CareerVariation.Variation var, boolean research) throws IOException {
        List<ObjectNode> was = companies(store, s), out = new ArrayList<>();
        namedAgain(store, s, was);   // an employer kept under its board's identifier by an earlier version: named as its board names it (0.8.5)
        List<String> now = Career.currentEmployers(store, s);   // where the person works now: not an employer to look at, whatever names it, unless they name it themselves
        Set<String> named = new HashSet<>();
        for (ObjectNode c : was) if (c.path("by").asText("").equals("you")) named.add(CareerSearch.key(c.path("name").asText()));
        for (String n : CareerSearch.companies(store, s)) named.add(CareerSearch.key(n));   // the companies they asked the search to look at, listed or not yet
        List<String> keepOut = withCurrent(var == null ? CareerSearch.keepOut(store, s) : var.keepOut(), now, named);
        if (!now.isEmpty() && now.stream().noneMatch(e -> named.contains(CareerSearch.key(e)))) Career.log(store, s, Career.and(now) + (now.size() == 1 ? " is" : " are") + " where you work now, so the search leaves " + (now.size() == 1 ? "it" : "them") + " out. Name it with career company and the name if you mean it.");
        Map<String, ObjectNode> byKey = new LinkedHashMap<>();
        for (ObjectNode c : was) byKey.put(CareerSearch.key(c.path("name").asText()), c);
        for (String n : CareerSearch.companies(store, s)) {
            if (keptOut(n, keepOut)) continue;
            ObjectNode c = byKey.get(CareerSearch.key(n));
            if (c == null) c = M.createObjectNode().put("name", n).put("first_listed", LocalDate.now().toString());
            c.put("by", "you").put("why", "You named it.");
            if (c.path("state").asText("").equals("out")) c.put("state", "");
            out.add(c);
        }
        Map<String, int[]> passing = view(store, s).perCompany();   // a company the library listed stays while an opening of its passes: the list is pruned by results, not rebuilt
        for (ObjectNode c : was) {
            if (out.contains(c)) continue;
            String st = c.path("state").asText("");
            if (keptOut(c.path("name").asText(), keepOut)) continue;
            if (fromCompanies(c) && !st.equals("kept") && !st.equals("dropped")) continue;   // one of the companies of the place: listed again below while the reading says to approach, never gone for want of openings
            int[] pc = passing.get(c.path("name").asText());
            boolean passes = pc != null && pc[1] > 0;
            if (st.equals("kept") || st.equals("dropped")) out.add(c);
            else if (passes) { if (st.equals("gone")) c.put("state", ""); out.add(c); }
            else { c.put("state", "gone"); out.add(c); }   // gave way: kept with what is known of it, its size among that, and not looked at until an opening of its passes again
        }
        for (Map.Entry<String, int[]> e : passing.entrySet()) {   // a company that left the list while its openings stayed and still pass: back on it, with the board its openings were read from
            String name = e.getKey();
            if (name.isEmpty() || e.getValue()[1] == 0 || keptOut(name, keepOut) || out.stream().anyMatch(c -> c.path("name").asText().equals(name))) continue;
            ObjectNode c = M.createObjectNode().put("name", name).put("by", "library").put("why", "Its openings passed an earlier search.").put("state", "").put("first_listed", LocalDate.now().toString());
            for (ObjectNode o : openings(store, s).values()) {
                if (!o.path("listed").asText("").equals(name)) continue;
                String src = o.path("source").asText("");
                int colon = src.indexOf(':');
                if (colon > 0 && !src.startsWith("hn:") && !src.startsWith("board:") && !src.equals("usajobs")) {
                    CareerSources.Feed fd = new CareerSources.Feed(src.substring(0, colon), src.substring(colon + 1), "read in an earlier search");
                    c.putObject("feed").put("kind", fd.kind()).put("token", fd.token()).put("how", fd.how()).put("system", fd.system());
                    break;
                }
            }
            out.add(c);
        }
        long looked = out.stream().filter(CareerFind::lookedAt).count();
        int room = (int) Math.max(0, companiesMax() - looked);
        // the search by site and Exa look for the very titles the person wants, the best evidence the list has: each keeps a part of the list
        // of its own, a third and a sixth of it (20 and 10 of 60), which the sources before them cannot take; what one leaves goes on (0.8.4).
        // A find whose posting fits takes no share: it joins whatever its pass has used, out of the room the later sources would have had (0.8.5)
        boolean exaOn = research && exaSearches() > 0 && ExaSearchTool.keySet();
        int siteOwn = shape.posted() ? Math.min(companiesMax() / 3, room) : 0;
        int exaOwn = shape.posted() && exaOn ? Math.min(companiesMax() / 6, room - siteOwn) : 0;
        room -= siteOwn + exaOwn;
        Set<String> listed = new HashSet<>(), feeds = new HashSet<>();
        for (ObjectNode c : out) { listed.add(CareerSearch.key(c.path("name").asText())); if (c.has("feed")) feeds.add(c.path("feed").path("kind").asText() + ":" + c.path("feed").path("token").asText()); }
        Predicate<String> titleOk = titleOk(cut, keepOut);
        Cut judged = CareerCut.withRemoteHome(store, s, cut);   // as the page judges a posting: remote work with no place named for it is in the person's own country
        Predicate<CareerSources.Discovered> fits = d -> fits(judged, keepOut, d);
        String[] fieldWant = {"", ""};   // the field the person decided and the role, for its research's employers
        if (room > 0) {   // the employers listed where such employers are listed for this seeker: the library's sources for the field, place and occupation, and the pages the model's searches find
            try {
                Map<String, CareerCompanies.Want> wants = var == null ? CareerCompanies.wantsOf(store, s) : CareerCompanies.wantsOf(var.wants());
                CareerCompanies.Want role = wants.get("role"), kind = wants.get("kind of employer"), domain = wants.get("domain");
                String latest = Career.latestTitle(store, s);
                String occupation = role != null && role.decided() ? role.text() : !latest.isEmpty() ? latest : !cut.titles().isEmpty() ? String.join(" ", cut.titles()) : String.join(" ", cut.preferTitles());   // what they decided, else the record's latest title as a phrase, else the cut's words, else its guess; never a question
                String employerKind = kind != null && kind.decided() ? kind.text() : "";
                String field = domain != null && domain.decided() ? domain.text() : "";   // the area they decided to work in names the employers to look for, beside the occupation
                fieldWant[0] = field; fieldWant[1] = occupation;   // the employers in that field come last of the library's own sources, below
                if (room > 0) {
                CareerTargets.Found tf = CareerTargets.find(store, s, cut, occupation, employerKind, field, Career.location(store, s), Math.max(1, room / 3), () -> false);
                for (String note : tf.notes()) Career.log(store, s, "Where such employers are listed: " + note + ".");
                for (Map.Entry<String, String> e : tf.employers().entrySet()) {
                    String name = e.getKey(), k = CareerSearch.key(name);
                    if (k.isEmpty() || listed.contains(k) || keptOut(name, keepOut)) continue;
                    String[] v = e.getValue().split("\t", 2);   // the source's id, and for a register its record of the employer
                    Sources.Source src = Sources.get(store, v[0]);
                    ObjectNode c = byKey.containsKey(k) ? byKey.get(k) : M.createObjectNode().put("name", name).put("first_listed", LocalDate.now().toString());
                    c.put("by", "library").put("from", "sources").put("state", "").put("why", src != null && src.kind().equals("register") && v.length > 1 ? "On " + v[1] + "."
                            : "Listed on " + (src == null ? v[0] : src.address() + " (" + src.id() + ", a " + src.kind() + ")") + ", where such employers are listed for you" + (v.length > 1 ? ": " + v[1] : "") + ".");
                    listed.add(k); out.add(c);
                    if (--room == 0) break;
                }
                }
            } catch (RuntimeException e) { Career.log(store, s, "The sources for your place could not be read this time: " + e.getMessage()); }
        }
        if (room > 0) {   // the companies of the place the model read as worth approaching: on the list first among the library's, their boards read for openings
            for (ObjectNode e : CareerCompanies.standing(store, s, cut)) {
                if (!e.path("reading").path("approach").asText("").equals("yes")) continue;
                String name = e.path("name").asText(), k = CareerSearch.key(name);
                if (k.isEmpty() || listed.contains(k) || keptOut(name, keepOut)) continue;
                ObjectNode old = byKey.get(k);   // listed before: its card, feed, size and stage stay with it
                ObjectNode c = old != null ? old : M.createObjectNode().put("name", name).put("first_listed", LocalDate.now().toString());
                c.put("by", "library").put("from", "companies").put("state", "").put("why", "Among the companies of your place, worth approaching: " + e.path("reading").path("fits").asText(""));
                if (!e.path("site").asText("").isEmpty() && c.path("site").asText("").isEmpty()) c.put("site", e.path("site").asText());
                if (e.path("people").asInt(0) > 0 && !c.has("people")) c.putObject("people").put("low", e.path("people").asInt()).put("high", e.path("people").asInt()).put("source", e.path("people_by").asText("")).put("at", LocalDate.now().toString());
                if (!e.path("stage").asText("").isEmpty() && c.path("stage").asText("").isEmpty()) c.put("stage", e.path("stage").asText()).put("stage_by", "the public records");
                ArrayNode anchors = c.putArray("anchors");   // the record's own words, which a board found for the name must carry to be taken as its own
                for (String a : CareerCompanies.anchors(e)) anchors.add(a);
                listed.add(k);
                out.add(c);
                if (--room == 0) break;
            }
        }
        if (room > 0 && shape.reads(CareerShape.READS_PORTFOLIO) && (!cut.places().isEmpty() || cut.remote().equals("only"))) {   // the portfolio boards for the place: the small companies there, which a web search does not reach; software and startup seats
            CareerBoards.Found bf = CareerBoards.find(store, cut.places(), !cut.remote().isEmpty() && !cut.remote().equals("no"), titleOk, Math.max(1, room / 2));
            for (CareerSources.Discovered d : bf.companies()) {
                String k = CareerSearch.key(d.company());
                if (k.isEmpty() || listed.contains(k) || keptOut(d.company(), keepOut) || (d.feed() != null && !feeds.add(d.feed().label()))) continue;
                CareerBoards.Known kn = bf.known().get(k);
                ObjectNode c = M.createObjectNode().put("name", d.company()).put("by", "library").put("why", Career.cap(d.feed() != null ? d.feed().how() : "on a portfolio board, hiring for " + d.posting()) + ".")
                        .put("state", "").put("first_listed", byKey.containsKey(k) ? byKey.get(k).path("first_listed").asText(LocalDate.now().toString()) : LocalDate.now().toString());
                if (d.feed() != null) c.putObject("feed").put("kind", d.feed().kind()).put("token", d.feed().token()).put("how", d.feed().how()).put("system", d.feed().system());
                if (kn != null && !kn.stage().isEmpty()) c.put("stage", kn.stage()).put("stage_by", kn.board() + "'s portfolio board");
                CareerSources.Opening p = bf.postings().get(k);
                if (p != null) c.set("posting", json(p));
                listed.add(k);
                out.add(c);
                if (--room == 0) break;
            }
            if (!bf.notes().isEmpty()) Career.log(store, s, "The portfolio boards read, those known for your place and those read for any place: " + String.join("; ", bf.notes()) + ".");
        }
        if (!shape.posted()) said(store, s, "The hiring sites were not searched, since seats like yours are not posted openly, by how the search reads such seats are filled.");
        else if (siteOwn == 0) said(store, s, "The hiring sites were not searched: the employers you named fill the list (career_companies, " + companiesMax() + ").");
        if (shape.posted() && siteOwn > 0) {   // companies hiring now for the titles wanted, found on the hiring systems' own pages: evidence before the model's proposals; only where seats are posted openly
            int share = siteOwn + room * 2 / 3;   // its own part, and two thirds of what the sources before it left: the model's proposals keep a third
            Map<String, CareerCompanies.Want> wanted = var == null ? CareerCompanies.wantsOf(store, s) : CareerCompanies.wantsOf(var.wants());
            CareerCompanies.Want role = wanted.get("role");
            List<String> titles = searchTitles(cut, role != null && role.decided() ? role.text() : Career.latestTitle(store, s));
            List<String> terms = titles.isEmpty() ? searchTerms(cut) : quoted(titles);
            List<List<CareerSources.Site>> groups = CareerSources.siteGroups(CareerSources.SITES);
            Predicate<CareerSources.Discovered> live = d -> CareerSources.stillListed(d, cut.titles());
            Predicate<CareerSources.Discovered> inPlace = d -> { CareerSources.Opening o = CareerSources.foundRow(d, cut.titles()); return o == null || CareerCut.judge(cut, o, keepOut, List.of()).passes(); };   // a posting found without the place words, judged by the cut once its board is read
            int[] made = new int[6];
            int found = 0, later = 0, already = 0;
            for (CareerSources.Discovered d : CareerSources.discover(terms, searchPlaces(cut), share, titleOk, live, inPlace, fits, made)) {
                boolean onList = listed.contains(CareerSearch.key(d.company())) || d.feed() != null && feeds.contains(d.feed().label());
                if (!listHiring(d, "found in a search of the hiring sites", "search", listed, feeds, keepOut, byKey, out)) { if (onList) already++; continue; }
                found++;
                if (!d.checked()) later++;
            }
            room = Math.max(0, room - Math.max(0, found - siteOwn)) + Math.max(0, siteOwn - found);   // what it took beyond its own part, and what it left of it
            boolean unanswered = made[0] > 0 && made[1] == made[0];   // every search by site went unanswered: not made, not one that found nothing
            boolean allFree = made[0] > made[1] && made[4] == made[0] - made[1];   // the free engine answered every search that was answered (0.8.5)
            boolean left = !unanswered && allFree && made[2] == 0;   // and none of its answers held a page of a hiring site
            boolean keyed = CareerSources.PAID_SET.getAsBoolean();   // the advice to set a key is for a person who has none (0.8.5)
            BY_SITE.set(M.createObjectNode().put("searches", made[0]).put("unanswered", made[1]).put("on_sites", made[2]).put("asked_again", made[3]).put("free", made[4]).put("paid_none", made[5]).put("keyed", keyed).put("employers", found)
                    .put("state", unanswered ? "unanswered" : left ? "left" : found == 0 ? "none" : "found"));
            if (found == 0) SAID.get().add(unanswered ? "The hiring sites could not be searched this time: no search engine answered."
                    : left ? (keyed ? LEFT_SITES_KEYED : LEFT_SITES)
                    : already > 0 ? "The search of the hiring sites for the titles you want found no new employer this time: the " + (already == 1 ? "one it found is" : already + " it found are") + " on your list already."
                    : "The search of the hiring sites for the titles you want gave no employer this time.");
            if (found == 0 && !unanswered && !left && allFree && !keyed) SAID.get().add(FREE_WEAK);   // it kept to the sites and found nobody: the free engine is the weak way to do this part, said to a person with no key
            Career.log(store, s, "The search looked for " + (titles.isEmpty() ? "titles with " + String.join(" or ", terms) : Career.and(titles)) + " on the hiring systems' own job pages (" + groups.stream().flatMap(List::stream).map(CareerSources.Site::system).distinct().collect(Collectors.joining(", "))
                    + "): " + made[0] + (made[0] == 1 ? " search, " : " searches, ") + BigDecimal.valueOf(CareerSources.searchGap() / 1000.0).stripTrailingZeros().toPlainString() + " seconds apart"
                    + (made[1] == 0 ? "" : ", " + (made[1] == made[0] ? "none of them" : made[1] + " of them not") + " answered by a search engine")
                    + (made[3] == 0 ? "" : ", " + made[3] + " of them asked again in a simpler form when the free search engine's answer held no page of the hiring sites named")
                    + (made[4] == 0 ? "" : "; " + (made[2] == 0 ? "no answer" : made[2] + (made[2] == 1 ? " answer" : " answers")) + " held a page of a hiring site it named") + ", and "
                    + (found - later == 0 ? "they gave no employer with a posting of a title you want that its own board still lists" : "they gave " + (found - later) + (found - later == 1 ? " employer" : " employers") + " with a posting of a title you want that its own board still lists")
                    + (later == 0 ? "." : (found - later == 0 ? "; " : ", and ") + later + (later == 1 ? " more whose board" : " more whose boards") + " could not be read this time: kept, checked at the next search."));
            if (!exaOn) {
                if (research) Career.log(store, s, "Exa, the search by meaning, was not asked: " + (exaSearches() == 0 ? "career_exa is 0." : "no Exa key is set (exa_key)."));
            } else {
                List<String> queries = exaQueries(cut, titles.isEmpty() ? unquoted(terms) : titles, exaSearches());
                progress.at("Searching by meaning through Exa for postings like yours");
                int exaShare = exaOwn + room / 2;
                CareerSources.ByMeaning bm = CareerSources.byMeaning(queries, exaShare, titleOk, live, fits);   // a share of none still lets in what fits (0.8.5)
                int added = 0, exaLater = 0;
                for (CareerSources.Discovered d : bm.found()) {
                    if (!listHiring(d, "found by a search by meaning through Exa", "exa", listed, feeds, keepOut, byKey, out)) continue;
                    added++;
                    if (!d.checked()) exaLater++;
                }
                room = Math.max(0, room - Math.max(0, added - exaOwn)) + Math.max(0, exaOwn - added);
                Career.log(store, s, bm.searches() == 0 ? "Exa was not asked: " + bm.note()
                        : "Exa was asked " + bm.searches() + (bm.searches() == 1 ? " time" : " times") + " for postings on the hiring systems the library reads, published in the last " + CareerSources.EXA_DAYS + " days, and gave "
                        + (added == 0 ? "no employer the search had not found already with a posting of a title you want that its own board still lists"
                                : added + (added == 1 ? " employer" : " employers") + " more, each with a posting of a title you want that its own board still lists; whether their openings are in your place is judged when they are read with the rest")
                        + "." + (exaLater == 0 ? "" : " Of them, " + exaLater + (exaLater == 1 ? " has a board that" : " have boards that") + " could not be read this time: kept, checked at the next search.")
                        + (bm.note().isEmpty() ? "" : " " + bm.note()));
                if (!bm.note().isEmpty() && !bm.note().startsWith("Exa did not answer")) SAID.get().add(Career.cap(bm.note().endsWith(".") ? bm.note() : bm.note() + "."));   // its month's limit: said in the summary, as a paid web search's is
            }
        }
        if (fieldWant[0].isEmpty()) {   // a field decided needs no other source to have room: its research is filed all the same, and its employers wait for room
            Map<String, CareerCompanies.Want> ws = var == null ? CareerCompanies.wantsOf(store, s) : CareerCompanies.wantsOf(var.wants());
            CareerCompanies.Want domain = ws.get("domain"), role = ws.get("role");
            if (domain != null && domain.decided()) { String latest = Career.latestTitle(store, s); fieldWant[0] = domain.text(); fieldWant[1] = role != null && role.decided() ? role.text() : !latest.isEmpty() ? latest : !cut.titles().isEmpty() ? String.join(" ", cut.titles()) : String.join(" ", cut.preferTitles()); }
        }
        if (!fieldWant[0].isEmpty()) {   // the employers in the field the person decided, by the library's own research (0.8.5): a run of its own that a search files and does not wait for; its employers come last of the library's own sources, in the room the others leave, since they almost never gave an opening that fits
            String placeFor = CareerTargets.placeWords(cut).isEmpty() ? Career.location(store, s) : CareerTargets.placeWords(cut);
            CareerEmployers.Field fr = CareerEmployers.ask(store, s, fieldWant[0], fieldWant[1], placeFor, PATRON.get(), research && !stop.getAsBoolean());
            if (research) FIELD.set(fr);
            if (fr.ready()) room -= researchedOnto(fr.named(), fr.field(), room, listed, keepOut, byKey, out);
        }
        room = Math.min(room, PROPOSALS_MAX);   // the model's choice is the weakest source: a few, for the person to try, never the list
        if (room > 0) {
            List<ObjectNode> pool = new ArrayList<>();   // what the model may choose among: companies a record listed in the place that are not on the list; it never names one from nothing
            for (ObjectNode e : CareerCompanies.standing(store, s, cut)) {
                String k = CareerSearch.key(e.path("name").asText());
                if (!k.isEmpty() && !listed.contains(k) && !keptOut(e.path("name").asText(), keepOut)) pool.add(e);
            }
            List<ObjectNode> proposed;
            try { proposed = propose(store, s, room, out, keepOut, pool); }
            catch (RuntimeException e) { proposed = List.of(); Career.log(store, s, "The model did not answer for the library's choice among the companies of your place, so this search looks only at the companies you named and kept."); }
            for (ObjectNode p : proposed) {
                String k = CareerSearch.key(p.path("name").asText());
                if (k.isEmpty() || listed.contains(k) || keptOut(p.path("name").asText(), keepOut)) continue;
                ObjectNode old = byKey.get(k);
                if (old != null && old.has("feed")) p.set("feed", old.get("feed"));
                if (old != null) p.put("first_listed", old.path("first_listed").asText(LocalDate.now().toString()));
                listed.add(k);
                out.add(p);
                if (--room == 0) break;
            }
        }
        saveCompanies(store, s, out);
        return out;
    }

    /**
     * Whether a find of the search by site or of Exa has an opening that fits the person (0.8.5): the posting that found it, as its own
     * board gives it in this search (the row its check read), passes their filter and is among the openings that fit on their page, a
     * title the search looks for in a place they want. Such an employer joins the list whatever share its pass has used. The passes ask
     * it of a find its board was read for.
     */
    static boolean fits(Cut cut, List<String> keepOut, CareerSources.Discovered d) {
        Opening o = CareerSources.foundRow(d, cut.titles());
        return o != null && CareerCut.judge(cut, o, keepOut, List.of()).passes() && CareerCut.group(cut, o) == 0;
    }

    /** The research's employers put on the list, each once, none kept out, at most {@code room} of them; how many were put on it. */
    static int researchedOnto(List<CareerEmployers.Named> named, String field, int room, Set<String> listed, List<String> keepOut, Map<String, ObjectNode> byKey, List<ObjectNode> out) {
        int added = 0;
        for (CareerEmployers.Named n : named) {
            if (added >= room) break;
            String k = CareerSearch.key(n.name());
            if (k.isEmpty() || listed.contains(k) || keptOut(n.name(), keepOut)) continue;
            ObjectNode c = byKey.containsKey(k) ? byKey.get(k) : M.createObjectNode().put("name", n.name()).put("first_listed", LocalDate.now().toString());
            c.put("by", "library").put("from", "research").put("state", "").put("why", "Named by the library's research of the employers in the field of " + field + (n.where().isEmpty() ? "" : ", " + n.where()) + (n.why().isEmpty() ? "" : ": " + n.why()) + ".");
            if (!CareerSize.ownSite(n.name(), n.site()).isEmpty() && c.path("site").asText("").isEmpty()) c.put("site", CareerSize.ownSite(n.name(), n.site()));   // its host, never the page of a list the research read
            listed.add(k); out.add(c);
            added++;
        }
        return added;
    }

    /**
     * The field's research at a search's end (0.8.5): when it ended while the search ran, its employers join the list now and their
     * openings are read with the rest; else a sentence on where it stands, for the summary. "" when the person decided no field, or its
     * employers were on the list from the start.
     */
    static String fieldAtEnd(LibraryStore store, Career.Seeker s, List<ObjectNode> list, Cut cut, Map<String, ObjectNode> all, Map<String, String> texts, Progress progress, BooleanSupplier stop) throws IOException {
        CareerEmployers.Field fr = FIELD.get();
        if (fr == null || fr.ready() || stop.getAsBoolean()) return "";
        String of = "The research of the employers in the field of " + fr.field() + CareerEmployers.where(fr.place());
        List<CareerEmployers.Named> now = CareerEmployers.fresh(store, s, fr.field(), fr.role(), fr.place());
        if (now != null) {
            progress.at("Reading the employers the research of your field named");
            int[] j = joinInto(store, s, list, now, fr.field(), cut, all, texts, stop);
            return of + " ended during this search: " + (j[0] == 0 ? "none of its " + now.size() + " employers joined the list (on it already, or no room left)" : j[0] + " of its " + now.size() + " employers joined the list, " + j[1] + " of them with a board the library could read") + ".";
        }
        ObjectNode job = fr.jobId().isEmpty() ? null : new Jobs(store, x -> { throw new IllegalStateException("read only"); }).get(fr.jobId());
        String state = job == null ? fr.state() : job.path("state").asText("");
        if (state.equals("failed") || state.equals("stopped")) return of + " could not be made this time (" + fr.jobId() + "): the next search files it again.";
        String id = fr.jobId().isEmpty() ? "" : " (" + fr.jobId() + ")";
        if (state.equals("running")) return of + " runs as a run of its own" + id + ", " + CareerEmployers.TAKES + ": the search did not wait for it, and its employers join your list when it ends. The runs page shows how far it has come.";
        return of + (Share.serviceRunning.getAsBoolean() ? " waits for its turn among the library's runs" + id + ", " + CareerEmployers.TAKES + " once it starts" : " runs next, here, as a run of its own" + id + ", " + CareerEmployers.TAKES)
                + ": the search did not wait for it, and its employers join your list when it ends.";
    }

    /**
     * The field's research's employers joining a list: put on it last, in the room it leaves, and their openings read as the search
     * reads every employer's, its look-ups through what the library keeps and the free engine first. {how many joined, how many of them
     * had a board the library could read}.
     */
    static int[] joinInto(LibraryStore store, Career.Seeker s, List<ObjectNode> list, List<CareerEmployers.Named> named, String field, Cut cut, Map<String, ObjectNode> all, Map<String, String> texts, BooleanSupplier stop) throws IOException {
        Set<String> listed = new HashSet<>(), mine = new HashSet<>();
        for (ObjectNode c : list) { listed.add(CareerSearch.key(c.path("name").asText())); if (c.path("by").asText("").equals("you")) mine.add(CareerSearch.key(c.path("name").asText())); }
        for (String n : CareerSearch.companies(store, s)) mine.add(CareerSearch.key(n));
        List<String> keepOut = withCurrent(CareerSearch.keepOut(store, s), Career.currentEmployers(store, s), mine);
        int room = (int) Math.max(0, companiesMax() - list.stream().filter(CareerFind::lookedAt).count());
        List<ObjectNode> added = new ArrayList<>();
        int n = researchedOnto(named, field, room, listed, keepOut, new HashMap<>(), added);
        list.addAll(added);
        String today = LocalDate.now().toString();
        List<String> towns = towns(cut, List.of(Career.location(store, s)));
        CareerSources.Wanted wanted = wanted(cut, keepOut);
        ExecutorService pool = Executors.newFixedThreadPool(Math.max(1, THREADS));
        DriveClient.Purse purse = DriveClient.purse();
        try {
            List<Future<?>> fs = new ArrayList<>();
            for (ObjectNode c : added) fs.add(pool.submit(() -> { DriveClient.useFor(purse); if (!stop.getAsBoolean()) readOne(store, c, cut, towns, wanted, all, texts, today); return null; }));
            for (Future<?> f : fs) { try { f.get(); } catch (Exception e) { /* one employer's failure is its own note */ } }
        } finally { pool.shutdownNow(); }
        int boards = 0;
        for (ObjectNode c : added) if (c.has("feed")) boards++;
        return new int[]{n, boards};
    }

    /**
     * The field's research's employers joining the person's list when the research ends and no search of theirs is running (the
     * research's own job): put on it, their openings read and kept, as a search would at its end. A sentence for the person.
     */
    static String joinField(LibraryStore store, Career.Seeker s, List<CareerEmployers.Named> named, String field, Progress progress, BooleanSupplier stop) throws IOException {
        Cut cut = CareerCut.kept(store, s);
        if (cut == null) return "The research named " + named.size() + (named.size() == 1 ? " employer" : " employers") + " in the field of " + field + "; they join your list at your first search.";
        progress.at("Reading the employers the research of your field named");
        SearchTally.Work searches = SearchTally.begin("this research's reading of its employers", CareerLookups.PAID_MOST);
        CareerLookups.Run lookups = CareerLookups.begin(store);   // their look-ups as a search makes them: asked once, what is kept read, the free engine first
        List<ObjectNode> list = companies(store, s);
        Set<String> before = new HashSet<>();
        for (ObjectNode c : list) before.add(CareerSearch.key(c.path("name").asText()));
        Map<String, ObjectNode> all = openings(store, s);
        Map<String, String> texts = texts(store, s);
        int[] j;
        try { j = joinInto(store, s, list, named, field, cut, all, texts, stop); }
        finally { CareerLookups.end(lookups); SearchTally.end(searches); }
        saveCompanies(store, s, list);
        saveAll(store, s, all, texts);
        List<String> kinds = j[0] == 0 || stop.getAsBoolean() ? List.of() : CareerKind.readKeepOuts(store, s);   // the employers that joined judged against the kinds the person rules out, as a search judges its own
        if (!kinds.isEmpty()) CareerKind.tell(store, s, view(store, s, cut, null), kinds, all, texts, progress, stop);
        int read = 0, shown = 0;   // what the employers that joined brought: the openings read from their boards, and those the filter lets onto the page (0.8.5)
        Set<String> joined = new HashSet<>();
        for (ObjectNode c : list) { String k = CareerSearch.key(c.path("name").asText()); if (!before.contains(k)) { joined.add(k); read += c.path("openings").asInt(0); } }
        if (j[1] > 0) for (Row r : view(store, s, cut, null).passing()) { String l = r.kept() == null ? "" : r.kept().path("listed").asText(""); if (joined.contains(CareerSearch.key(l.isEmpty() ? r.opening().company() : l))) shown++; }
        String said = "The research of the employers in the field of " + field + " named " + named.size() + (named.size() == 1 ? " employer" : " employers") + ": "
                + (j[0] == 0 ? "none joined your list (on it already, or no room left: career_companies, " + companiesMax() + ")." : joinedSaid(j[0], j[1], read, shown));
        Career.log(store, s, said);
        return said;
    }

    /**
     * What the employers the field's research put on the list brought (0.8.5): how many joined, how many have a board the library could
     * read, the openings read there and those on the page. "Their openings are on your page" was said of two employers with no board to read.
     */
    static String joinedSaid(int joined, int boards, int read, int shown) {
        String head = joined + " joined your list";
        if (boards == 0) return head + "; " + (joined == 1 ? "it has no board the library could read, so it brought no opening." : "none of them has a board the library could read, so they brought no opening.");
        String b = (boards == joined ? (joined == 1 ? "its board" : "all their boards") : boards + " of their boards") + " could be read";
        if (read == 0) return head + "; " + b + ", with no opening on " + (boards == 1 ? "it." : "them.");
        return head + "; " + b + ", with " + read + (read == 1 ? " opening" : " openings") + ", "
                + (shown == 0 ? "none of which your filter lets through." : shown == read ? (read == 1 ? "which is" : "all of them") + " on your page with the rest." : shown + " of them on your page with the rest.");
    }

    /** The field's research this search filed or found under way; null when the person decided no field. Read at the search's end, and by the terminal after it. */
    static final ThreadLocal<CareerEmployers.Field> FIELD = new ThreadLocal<>();
    /** The person a search's job runs for, for the jobs it files of its own; the library's owner when it runs in the terminal. */
    static final ThreadLocal<String> PATRON = ThreadLocal.withInitial(() -> "person");

    /** The run a search on this thread is, when it runs as one: named on the search's record (0.8.5). */
    static final ThreadLocal<String> JOB = new ThreadLocal<>();

    /**
     * The record of the search a run made (0.8.5): the one that names the run; null for another kind of run, and for a search run in the
     * terminal or recorded before 0.8.5, whose record names none.
     */
    static JsonNode runOfJob(LibraryStore store, JsonNode job) throws IOException {
        if (job == null || !job.path("kind").asText("").equals("career-search")) return null;
        String id = job.path("job_id").asText("");
        Career.Seeker s = Career.seeker(store, job.path("args").path("seeker").asText(""));
        if (id.isEmpty() || s == null) return null;
        Path dir = dir(store, s).resolve("runs");
        if (!Files.isDirectory(dir)) return null;
        List<Path> files;
        try (var st = Files.list(dir)) { files = st.filter(p -> p.getFileName().toString().endsWith(".json")).sorted(Comparator.reverseOrder()).toList(); }
        for (Path f : files) {
            try { JsonNode j = JsonFiles.read(M, f); if (j.path("job").asText("").equals(id)) return j; } catch (IOException e) { /* a record that cannot be read is not this one */ }
        }
        return null;
    }

    /** What the search a run made spent on web searches, as its report says it (CareerLookups.reported); empty when its record keeps none. */
    public static List<String> spentOfJob(LibraryStore store, JsonNode job) throws IOException {
        JsonNode run = runOfJob(store, job);
        return run == null ? List.of() : CareerLookups.reported(run.path("web_searches"));
    }

    /** What the discovery searches for: each title word; or, when a title must show two sides, a word of each. */
    static List<String> searchTerms(Cut cut) {
        List<String> a = CareerCut.shortForms(!cut.titles().isEmpty() ? cut.titles() : cut.preferTitles()), b = cut.titles().isEmpty() ? List.of() : CareerCut.shortForms(cut.titlesAlso());   // the abbreviations, which the job pages carry
        List<String> out = new ArrayList<>();
        String area = !cut.areas().isEmpty() ? cut.areas().get(0) : cut.preferTitles().isEmpty() ? "" : cut.preferTitles().get(0);   // a rank word searched with the area: "VP" "Engineering"
        if (b.isEmpty()) for (String w : a.subList(0, Math.min(3, a.size()))) out.add("\"" + w + "\"" + (CareerCut.GENERIC.matcher(w).matches() && !area.isEmpty() && !cut.titles().contains(area) ? " \"" + area + "\"" : ""));
        else for (String x : a.subList(0, Math.min(2, a.size()))) for (String y : b.subList(0, Math.min(2, b.size()))) out.add("\"" + x + "\" \"" + y + "\"");
        return out;
    }


    /**
     * The whole titles the discovery looks for (0.8.4): the ones the cut names for the role (the person's own words, and the title in the
     * language of their place's postings), else the titles in the words they decided for the role, else none, and the cut's title words
     * are searched as before. At most {@link CareerSources#SEARCH_TITLES}.
     */
    static List<String> searchTitles(Cut cut, String roleWords) {
        List<String> out = new ArrayList<>();
        for (String t : cut.searchTitles().isEmpty() ? titlesIn(roleWords, cut) : cut.searchTitles()) {
            String x = t.replace("\"", "").replaceAll("\\s+", " ").strip();
            if (!x.isEmpty() && out.stream().noneMatch(y -> y.equalsIgnoreCase(x))) out.add(x);
            if (out.size() == CareerSources.SEARCH_TITLES) break;
        }
        return out;
    }

    /** Words that end a title in what a person writes of the role: "CTO at a seed-stage startup", "engineer (hands-on)". */
    static final Pattern TITLE_ENDS = Pattern.compile("(?i)\\s+(?:at|in|for|with|without|who|where|that|on)\\s.*$|\\s*[(\\[].*$|\\s+[-–—]\\s.*$");
    /** A level at the head of a title, which postings write every way: Senior, Junior, Lead, Staff, Principal. */
    static final Pattern LEVEL = Pattern.compile("(?i)^(?:senior|sr\\.?|junior|jr\\.?|lead|staff|principal)\\s+");

    /**
     * The titles in the words a person decided for the role, when the cut names none: each part of what they wrote (between commas,
     * semicolons, slashes and "or", in the languages the library meets) that holds one of the cut's title words, or any part when the cut
     * has none, cut where the title ends and without a level at its head; a part of more than six words is a sentence, not a title.
     */
    static List<String> titlesIn(String roleWords, Cut cut) {
        List<String> out = new ArrayList<>();
        if (roleWords == null || roleWords.isBlank()) return out;
        List<String> words = new ArrayList<>(cut.titles());
        words.addAll(cut.preferTitles());
        for (String part : roleWords.split("(?i)\\s*(?:[,;/]|\\b(?:or|oder|ou|o|или)\\b)\\s*")) {
            String t = LEVEL.matcher(TITLE_ENDS.matcher(part.strip()).replaceFirst("").strip()).replaceFirst("").strip().replaceAll("[.!?:]+$", "");
            if (t.isEmpty() || t.split("\\s+").length > 6) continue;
            if (!words.isEmpty() && words.stream().noneMatch(w -> CareerCut.has(t, w))) continue;
            if (out.stream().noneMatch(x -> x.equalsIgnoreCase(t))) out.add(t);
        }
        return out;
    }

    static List<String> quoted(List<String> titles) { List<String> out = new ArrayList<>(); for (String t : titles) out.add("\"" + t + "\""); return out; }

    /**
     * Whether a hit's title lets the search find its employer: the cut's judge on the title alone, so a near miss by its title (0.8.5: one
     * with the words of an other title that is another job) still finds it, and the page then lists that opening as a near miss.
     */
    static Predicate<String> titleOk(Cut cut, List<String> keepOut) {
        return title -> CareerCut.judge(cut, CareerSources.opening("", title, "", false, "about:" + title, "", "", "", "", "", ""), keepOut, List.of()).passes();
    }
    static List<String> unquoted(List<String> terms) { List<String> out = new ArrayList<>(); for (String t : terms) out.add(t.replace("\"", "").strip()); return out; }

    /**
     * What is sent to Exa (0.8.4): for each title, a description of the posting wanted, from the title and the place the person decided and
     * whether remote counts, as the search by site sends them to a search engine; nothing else of the person's, not their name, their
     * employers, their history or their words. "Security Engineer job posting in Columbus, Ohio", and for a person who takes either,
     * then "Security Engineer job posting, fully remote, open to candidates in United States" (0.8.5), the country by {@link #remoteCountries}. At most {@code max}, in that order.
     */
    static List<String> exaQueries(Cut cut, List<String> titles, int max) {
        List<String> out = new ArrayList<>();
        String place = String.join(", ", cut.places().subList(0, Math.min(2, cut.places().size())));
        List<String> countries = remoteCountries(cut);   // the country remote must be based in, by the search by site's rule: never the town (0.8.5)
        String where = countries.isEmpty() ? "" : countries.get(0);
        for (String t : titles) {   // the title first, so no article is needed: "an User Experience Designer", "a ML Engineer" were wrong
            String onSite = t + " job posting" + (place.isEmpty() ? "" : " in " + place), remote = t + " job posting, fully remote" + (where.isEmpty() ? "" : ", open to candidates in " + where);
            // a person who takes on site or remote: a search of each, the place's first (0.8.5). One search for both, "in Columbus, Ohio,
            // or remote", gave in the trial of 2026-11-27 what the two together gave 1.5 employers a search more of
            List<String> qs = switch (cut.remote()) {
                case "only" -> List.of(remote);
                case "fine" -> place.isEmpty() ? List.of(remote) : List.of(onSite, remote);
                default -> List.of(onSite);
            };
            for (String q : qs) { if (out.size() >= max) return out; if (!out.contains(q)) out.add(q); }
        }
        return out;
    }

    /**
     * A company a discovery found hiring, put on the list with the posting that showed it, its feed and the way it was found; false when it
     * is listed already, its feed is, or it is kept out.
     */
    static boolean listHiring(CareerSources.Discovered d, String found, String way, Set<String> listed, Set<String> feeds, List<String> keepOut, Map<String, ObjectNode> byKey, List<ObjectNode> out) {
        String k = CareerSearch.key(d.company());
        if (k.isEmpty() || listed.contains(k) || d.feed() == null || !feeds.add(d.feed().label()) || keptOut(d.company(), keepOut)) return false;
        ObjectNode c = M.createObjectNode().put("name", d.company()).put("by", "library").put("from", way).put("why", "It is hiring for " + CareerSources.clip(d.posting(), 120) + ", " + found
                + (d.checked() ? "." : "; its board could not be read this time (it asked the library to come back later, or did not answer), so whether it still lists that posting is checked at the next search."))
                .put("state", "").put("first_listed", byKey.containsKey(k) ? byKey.get(k).path("first_listed").asText(LocalDate.now().toString()) : LocalDate.now().toString());
        c.putObject("feed").put("kind", d.feed().kind()).put("token", d.feed().token()).put("how", d.feed().how()).put("system", d.feed().system());
        listed.add(k);
        out.add(c);
        return true;
    }

    /**
     * Where the discovery searches: only a place the person decided, with remote when remote counts; a guessed place never narrows what is
     * found. Remote only is the country a remote opening must be based in and "Remote" (0.8.5): the cut's places that name that country
     * ("United Kingdom", "UK"), else its name, never the town the person works from, which the cut's places may still name (the model
     * wrote "Columbus", "Ohio" for "fully remote, working from Columbus, Ohio" on 2026-11-27, and the search named that town); the cut
     * judges a remote-only person's openings by remote and that country alone.
     */
    static List<String> searchPlaces(Cut cut) {
        if (cut.remote().equals("only")) {
            List<String> out = new ArrayList<>(remoteCountries(cut));
            out.add("Remote");
            return out;
        }
        List<String> out = new ArrayList<>(cut.places().subList(0, Math.min(2, cut.places().size())));
        if (cut.remote().equals("fine") && !out.isEmpty()) out.add("Remote");
        return out;
    }

    /**
     * The country a remote opening must be based in, as a search names it (0.8.5): the cut's places that name that country, as they write
     * it ("United Kingdom", "UK"; two at most); else the country its remote places name; else the country of a code among them ("US"
     * is the United States); never the town the person works from. The search by site names them with "Remote" for a person who works
     * only remotely ({@link #searchPlaces}), and Exa's remote search names the first ({@link #exaQueries}): one rule for both. Empty when
     * remote is not tied to a country.
     */
    static List<String> remoteCountries(Cut cut) {
        List<String> out = new ArrayList<>();
        List<String> all = new ArrayList<>(cut.places()); all.addAll(cut.remoteWhere());
        for (String p : cut.places()) {
            String x = p.strip();
            boolean where = cut.remoteWhere().stream().anyMatch(w -> w.strip().equalsIgnoreCase(x)), country = CareerCut.placeOf(x, all).kind() == CareerCut.PlaceKind.COUNTRY;
            if (where && country && out.size() < 2) out.add(x);   // a country remote must be based in, as the cut's places write it; a town or a state is not ("TX" is Texas)
        }
        for (String w : cut.remoteWhere()) {   // else the country of the remote places, as the cut reads them: a state's is its country's (0.8.5)
            if (!out.isEmpty()) break;
            CareerCut.Placed k = CareerCut.placeOf(w, all);
            if (k.kind() != CareerCut.PlaceKind.TOWN && !k.country().isEmpty()) out.add(k.country());
        }
        if (out.isEmpty()) { String c = CareerCut.countryNamed(String.join(" ", cut.remoteWhere())); if (!c.isEmpty()) out.add(c); }
        if (out.isEmpty() && !cut.remoteWhere().isEmpty() && cut.remoteWhere().stream().allMatch(w -> w.strip().matches("[A-Z]{2,3}")))   // only codes: "US", "GB"; beside a name that is no country a code may be a region's ("California", "CA" is not Canada)
            for (String w : cut.remoteWhere()) { String c = countryOfCode(w.strip()); if (!c.isEmpty()) { out.add(c); break; } }
        return out;
    }

    /** The English name of the country an ISO code (two or three letters) stands for; "" for any other text. */
    static String countryOfCode(String code) {
        if (code == null || !code.matches("[A-Z]{2,3}")) return "";
        for (String c : Locale.getISOCountries()) {
            Locale l = Locale.of("", c);
            if (c.equals(code) || l.getISO3Country().equals(code)) return l.getDisplayCountry(Locale.ENGLISH);
        }
        return "";
    }

    /**
     * What each source's employers survived, kept with the source: an employer with an opening that passes, or liked, survived; one cut by
     * its size, dropped or passed on fell; the rest say nothing yet. A source whose employers keep falling goes doubtful and is not read first.
     */
    static void scoreSources(LibraryStore store, Career.Seeker s, List<ObjectNode> list, Cut cut) throws IOException {
        Map<String, int[]> passing = view(store, s).perCompany();
        Map<String, int[]> bySource = new LinkedHashMap<>();
        for (ObjectNode c : list) {
            if (!c.path("from").asText("").equals("sources")) continue;
            Matcher m = Pattern.compile("\\((S-\\d{4}),").matcher(c.path("why").asText(""));
            if (!m.find()) continue;
            int[] tally = bySource.computeIfAbsent(m.group(1), k -> new int[2]);
            int[] pc = passing.get(c.path("name").asText(""));
            String st = c.path("state").asText("");
            CareerSize.People p = c.has("people") ? new CareerSize.People(c.path("people").path("low").asInt(), c.path("people").path("high").asInt(), "", "") : null;
            boolean cutBySize = p != null && cut.maxPeople() > 0 && p.low() > 2L * cut.maxPeople();
            boolean nothing = !c.has("feed") && c.path("site").asText("").isEmpty() && !c.has("people") && !c.has("card") && c.has("read_at");   // read, and no board, site, size or card was found for the name: it may not be an employer at all
            if ((pc != null && pc[1] > 0) || st.equals("kept")) tally[0]++;
            else if (cutBySize || st.equals("dropped") || st.equals("out") || nothing) tally[1]++;
        }
        for (Map.Entry<String, int[]> e : bySource.entrySet()) {
            Sources.Source src = Sources.get(store, e.getKey());
            if (src == null || src.kind().equals("board")) continue;   // a board's yields are seats, judged by the cut; the score is for the lists of employers
            Sources.score(store, e.getKey(), e.getValue()[0], e.getValue()[1]);
        }
    }

    /** Whether a company is on the list as one of the companies of the place (the reading's, not an opening's). */
    static boolean fromCompanies(ObjectNode c) { return c.path("from").asText("").equals("companies") || c.path("from").asText("").equals("sources") || c.path("why").asText("").startsWith("Among the companies of your place"); }

    static boolean keptOut(String company, List<String> keepOut) {
        for (String k : keepOut) if (CareerSearch.key(company).equals(CareerSearch.key(k)) || CareerCut.has(company, k)) return true;
        return false;
    }

    /** The library's proposals: companies the model knows that fit what the person wants, each with its reason; raw answer kept beside them. */
    /**
     * A few more companies for the person to try, chosen by the model among {@code pool}: the companies the public records list in the place
     * that the search has not put on the list. The model disambiguates among what a record found; it never names a company from its own
     * memory, which gave a physicist in Pune the largest American companies. An empty pool proposes nothing.
     */
    static List<ObjectNode> propose(LibraryStore store, Career.Seeker s, int n, List<ObjectNode> listed, List<String> keepOut, List<ObjectNode> pool) throws IOException {
        if (pool.isEmpty()) { Career.log(store, s, "The library proposes nothing beyond what the records list: no company of your place is left for the model to choose among."); return List.of(); }
        StringBuilder choices = new StringBuilder();
        Map<String, String> poolKeys = new HashMap<>();
        for (ObjectNode e : pool.subList(0, Math.min(pool.size(), 60))) {
            String name = e.path("name").asText();
            poolKeys.put(CareerSearch.key(name), name);
            choices.append("- ").append(name).append(e.path("city").asText("").isEmpty() ? "" : ", " + e.path("city").asText()).append(e.path("people").asInt(0) > 0 ? ", " + e.path("people").asInt() + " people" : "")
                   .append(e.path("stage").asText("").isEmpty() ? "" : ", " + e.path("stage").asText()).append(e.path("about").asText("").isEmpty() ? "" : ": " + CareerSources.clip(e.path("about").asText(), 160)).append('\n');
        }
        StringBuilder wants = new StringBuilder();
        for (JsonNode d : Career.wantsKept(store, s).path("dimensions")) {
            String st = d.path("state").asText("open");
            wants.append("- ").append(d.path("dimension").asText()).append(": ").append(st.equals("decided") ? "decided, " + d.path("want").asText("") : st.equals("leaning") ? "a guess, " + d.path("want").asText("") : "open").append('\n');
        }
        StringBuilder roles = new StringBuilder();
        for (JsonNode e : Career.evidence(store, s)) if (e.path("kind").asText().equals("role")) roles.append("- ").append(CareerSources.clip(e.path("text").asText(""), 300)).append('\n');
        List<String> on = new ArrayList<>(), dropped = new ArrayList<>();
        for (ObjectNode c : listed) (c.path("state").asText("").equals("dropped") ? dropped : on).add(c.path("name").asText());
        String reading = CareerSources.clip(Career.readingKept(store, s), 12_000);
        ArrayNode msgs = M.createArrayNode();
        msgs.addObject().put("role", "user").put("content",
                "A person is looking for work. Propose up to " + n + " companies, at most, for the library to look at for openings, chosen ONLY among THE COMPANIES OF THEIR PLACE below, "
                + "which the public records list and the search has not put on the list. Today is " + LocalDate.now() + ".\n\n"
                + "Choose the ones that fit everything they DECIDED, as the records describe them: their size, their stage, the kind of work and "
                + "the role. When they decided a small size, choose small companies, and fewer of them: a short list that fits is the aim, and an "
                + "empty one is a fair answer. Use their GUESSES to choose among the companies that fit, and add one or two that answer a guess in a "
                + "different way, for them to try. Write each name exactly as it stands below. Leave out the companies already on the "
                + "list, the ones they keep out or dropped, and the one they work for now. The library checks each one's hiring pages.\n\n"
                + "For each, one plain sentence on why it fits what they decided. Answer with a JSON array and nothing else: "
                + "[{\"company\": \"…\", \"why\": \"…\"}]\n\n"
                + "THE COMPANIES OF THEIR PLACE\n" + choices
                + "\nWHAT THEY WANT\n" + wants
                + "\nWHAT THEY KEEP OUT\n" + (keepOut.isEmpty() ? "(nothing)" : "- " + String.join("\n- ", keepOut))
                + "\n\nALREADY ON THE LIST\n" + (on.isEmpty() ? "(none)" : String.join(", ", on))
                + "\n\nDROPPED\n" + (dropped.isEmpty() ? "(none)" : String.join(", ", dropped))
                + "\n\nTHEIR ROLES\n" + (roles.isEmpty() ? "(none given)\n" : roles)
                + "\nTHE LIBRARY'S READING OF THEIR WORKING LIFE\n" + (reading.isBlank() ? "(none yet)" : reading));
        String said = Career.DRIVE.get().classify(msgs, Math.min(6000, 120 * n + 400));
        Files.createDirectories(dir(store, s));
        Files.writeString(dir(store, s).resolve("proposals.txt"), "# the model's proposals, " + LocalDate.now() + "\n" + (said == null ? "" : said), StandardCharsets.UTF_8);
        List<ObjectNode> out = new ArrayList<>();
        Set<String> whys = new HashSet<>();
        for (JsonNode p : Career.parseArray(said)) {
            String said1 = p.path("company").asText(p.path("name").asText("")).strip(), why = p.path("why").asText("").strip();
            String name = poolKeys.get(CareerSearch.key(said1));   // a name not among the companies of the place is the model's own and is not taken
            if (name == null || name.isEmpty()) continue;
            if (!why.isEmpty() && !whys.add(CareerSearch.key(why))) continue;   // the same sentence for a second company is a list copied, not a reason: left out
            out.add(M.createObjectNode().put("name", name).put("by", "library").put("from", "chosen").put("why", why).put("state", "").put("first_listed", LocalDate.now().toString()));
        }
        return out;
    }

    // ---------------------------------------------------------------- what passes, and the readings

    /**
     * One opening as the page and the chat show it: the opening, the cut's verdict, its rank, its reading and the person's reaction; {@code also}
     * the same posting's other listings on the employer's boards, shown in this one row (0.8.5: {@link #together}).
     */
    public record Row(Opening opening, ObjectNode kept, Verdict verdict, int rank, JsonNode reading, JsonNode reaction, List<Row> also) {
        public Row(Opening opening, ObjectNode kept, Verdict verdict, int rank, JsonNode reading, JsonNode reaction) { this(opening, kept, verdict, rank, reading, reaction, List.of()); }
        public boolean read() { return reading != null && !reading.isMissingNode() && !reading.isNull(); }
        public String reactionWord() { return reaction == null || reaction.isMissingNode() ? "" : reaction.path("reaction").asText(""); }
        /** The short names of this row's opening and of the listings shown with it. */
        public List<String> ids() { List<String> out = new ArrayList<>(List.of(opening.id())); for (Row a : also) out.add(a.opening().id()); return out; }
    }

    /** Everything a page needs: the cut, the companies, the passing openings in order with what was read, the counts, the last search's day. */
    public record View(Cut cut, List<ObjectNode> companies, List<Row> passing, int openings, int gone, Map<String, int[]> perCompany, String searched, List<Row> aside) {
        public View(Cut cut, List<ObjectNode> companies, List<Row> passing, int openings, int gone, Map<String, int[]> perCompany, String searched) { this(cut, companies, passing, openings, gone, perCompany, searched, List.of()); }
        /** The openings that passed, each listing of a posting shown in one row counted (0.8.5): what the filter let through, as the openings read are counted. */
        public int passingOpenings() { int n = 0; for (Row r : passing) n += 1 + r.also().size(); return n; }
    }

    public static View view(LibraryStore store, Career.Seeker s) throws IOException { return view(store, s, null, null); }

    /** As above, by the cut and the keep-outs given, a run's own, instead of the standing ones; null for the standing ones. */
    public static View view(LibraryStore store, Career.Seeker s, Cut given, List<String> keepOutGiven) throws IOException {
        Cut cut = given != null ? given : CareerCut.kept(store, s);
        if (cut == null) cut = Cut.NONE;
        cut = CareerCut.withRemoteHome(store, s, cut);   // remote work with no place named for it: in the person's own country, as the openings are judged (0.8.5)
        List<ObjectNode> cs = companies(store, s);
        Set<String> named = new HashSet<>(), kept = new HashSet<>(), field = new HashSet<>();
        for (ObjectNode c : cs) {
            if (c.path("by").asText().equals("you")) named.add(CareerSearch.key(c.path("name").asText()));
            if (c.path("state").asText().equals("kept")) kept.add(CareerSearch.key(c.path("name").asText()));
            if (c.path("from").asText("").equals("research") || c.path("reading").path("approach").asText("").equals("yes")) field.add(CareerSearch.key(c.path("name").asText()));   // in the field the person decided: before the rest
        }
        for (String n : CareerSearch.companies(store, s)) named.add(CareerSearch.key(n));   // the companies they asked the search to look at, listed or not yet
        Set<String> dropped = new HashSet<>();
        Map<String, ObjectNode> byName = new HashMap<>();
        for (ObjectNode c : cs) { if (!lookedAt(c)) dropped.add(CareerSearch.key(c.path("name").asText())); byName.put(CareerSearch.key(c.path("name").asText()), c); }
        List<String> keepOut = withCurrent(keepOutGiven != null ? keepOutGiven : CareerSearch.keepOut(store, s), Career.currentEmployers(store, s), named);   // where they work now: set aside, with the keep-outs' reason
        ObjectNode rd = readings(store, s), rx = reactions(store, s);
        Kept held = kept(store, s);
        Map<String, ObjectNode> all = held.all();
        List<String> kinds = CareerKind.kinds(store, s);   // the kinds of employer ruled out, read against what each employer says of itself
        ObjectNode employers = kinds.isEmpty() ? null : CareerLookups.all(store);
        if (!all.isEmpty() && !held.mentionsBasis().equals(mentionsBasis(keepOut))) {   // the list kept out changed since: worked out again, once
            remention(all, texts(store, s), keepOut);
            saveOpenings(store, s, all, mentionsBasis(keepOut));
        }
        LocalDate today = LocalDate.now();
        Map<String, String> hires = hiresIn(all.values());   // where each employer hires, from the places of its openings
        Map<String, Map<String, Set<String>>> towns = townsIn(all.values());   // each employer's towns by US state, for an office named by its own name (0.8.5)
        List<Opening> passing = new ArrayList<>();
        List<Row> aside = new ArrayList<>();
        Map<String, Verdict> verdicts = new HashMap<>();
        Map<String, Integer> rank = new HashMap<>();
        Map<String, int[]> per = new LinkedHashMap<>();
        int gone = 0;
        for (ObjectNode j : all.values()) {
            if (!j.path("gone").asText("").isEmpty()) { gone++; continue; }
            Opening o = placed(j, hires);
            o = officeTown(o, towns.getOrDefault(CareerSearch.key(j.path("listed").asText("").isEmpty() ? o.company() : j.path("listed").asText("")), Map.of()));
            o = CareerCut.asRole(cut, o, keepOut);   // a post in a hiring thread that lists several roles: shown by the one that passes (0.8.5)
            String listed = j.path("listed").asText("");
            if (!listed.isEmpty() && dropped.contains(CareerSearch.key(listed))) continue;
            int[] pc = per.computeIfAbsent(listed.isEmpty() ? "" : listed, k -> new int[2]);
            pc[0]++;
            String who = listed.isEmpty() ? o.company() : listed;
            CareerCut.Company co = employers == null ? companyOf(byName.get(CareerSearch.key(who))) : companyOf(byName.get(CareerSearch.key(who)), employers.get(CareerSearch.key(who)) instanceof ObjectNode e ? e : null, kinds);
            Verdict v = CareerCut.judge(cut, o, keepOut, mentionsOf(j), co, 0);
            if (!v.passes()) { aside.add(new Row(o, j, v, 0, rd.get(o.id()), rx.get(o.id()))); continue; }   // set aside by what the person decided: shown closed, with the reason
            pc[1]++;
            passing.add(o); verdicts.put(o.id(), v); rank.put(o.id(), CareerCut.rank(cut, o, v, named, kept, today, co, field));
        }
        List<Row> rows = new ArrayList<>();
        for (Opening o : CareerCut.ordered(passing, rank)) rows.add(new Row(o, all.get(o.id()), verdicts.get(o.id()), rank.get(o.id()), rd.get(o.id()), rx.get(o.id())));
        if (repeats(rows)) rows = together(rows, cut, texts(store, s));   // one posting listed more than once: one row, its places together (0.8.5)
        String searched = "";
        for (ObjectNode c : cs) if (c.path("read_at").asText("").compareTo(searched) > 0) searched = c.path("read_at").asText();
        aside.sort(Comparator.comparing((Row r) -> r.opening().company(), String.CASE_INSENSITIVE_ORDER).thenComparing(r -> r.opening().title(), String.CASE_INSENSITIVE_ORDER));
        return new View(cut, cs, rows, all.size() - gone, gone, per, searched, aside);
    }

    /**
     * Which shown rows may be one posting (0.8.5): the employer as the list names it, else the posting's company, and the title with case,
     * spaces and punctuation folded. A board lists one posting under an address of its own for each requisition or each place: a bench
     * seeker's page showed one employer's posting four times, word for word the same, posted on four days (2026-11-27).
     */
    static String postingKey(Row r) {
        String listed = r.kept() == null ? "" : r.kept().path("listed").asText("");
        return CareerSearch.key(listed.isEmpty() ? r.opening().company() : listed) + "|" + folded(r.opening().title());
    }

    static String folded(String s) { return s == null ? "" : s.toLowerCase(Locale.ROOT).replaceAll("[^\\p{L}\\p{N}]+", " ").strip(); }

    static boolean repeats(List<Row> rows) {
        Set<String> seen = new HashSet<>();
        for (Row r : rows) if (!seen.add(postingKey(r))) return true;
        return false;
    }

    /** How alike two postings' words must be to be one posting: the share of the shorter one's three-word runs found in the other's. */
    static final double SAME_WORDS = 0.9;

    /**
     * The shown rows with each posting listed more than once in one row (0.8.5). Two rows of one {@link #postingKey} are one posting when
     * nothing says they are different jobs: when the words of both are kept, at least {@value #SAME_WORDS} of the shorter one's three-word runs are
     * in the other's (the same text apart from its places, pay and dates); when the words of either are not kept, both give a place and
     * their places are the same (a place not given is not a place: two such listings may be different jobs, and nothing read says otherwise).
     * The row shown is the best of them (the page's group, then the person's reaction, then a reading, then the order), at its own place in
     * the order, with the others as its {@code also}. Different jobs under one title (words alike in a half or less) stay apart.
     */
    static List<Row> together(List<Row> rows, Cut cut, Map<String, String> texts) {
        Map<String, Set<String>> runs = new HashMap<>();
        Map<String, List<List<Row>>> byKey = new LinkedHashMap<>();
        for (Row r : rows) {
            List<List<Row>> kin = byKey.computeIfAbsent(postingKey(r), k -> new ArrayList<>());
            List<Row> home = null;
            for (List<Row> k : kin) if (samePosting(k.get(0), r, texts, runs)) { home = k; break; }
            if (home == null) kin.add(home = new ArrayList<>());
            home.add(r);
        }
        Map<Row, List<Row>> shownWith = new IdentityHashMap<>();
        Set<Row> folded = Collections.newSetFromMap(new IdentityHashMap<>());
        for (List<List<Row>> kin : byKey.values()) for (List<Row> one : kin) {
            if (one.size() < 2) continue;
            Row best = one.get(0);
            for (Row r : one) if (better(cut, r, best)) best = r;
            List<Row> others = new ArrayList<>();
            for (Row r : one) if (r != best) { others.add(r); folded.add(r); }
            shownWith.put(best, others);
        }
        List<Row> out = new ArrayList<>();
        for (Row r : rows) {
            if (folded.contains(r)) continue;
            List<Row> others = shownWith.get(r);
            out.add(others == null ? r : new Row(r.opening(), r.kept(), r.verdict(), r.rank(), r.reading(), r.reaction(), List.copyOf(others)));
        }
        return out;
    }

    /** Whether {@code r} is shown before {@code best} for the same posting: the page's nearer group, then the person's reaction, then a reading. */
    private static boolean better(Cut cut, Row r, Row best) {
        int g = CareerCut.group(cut, r.opening()), gb = CareerCut.group(cut, best.opening());
        if (g != gb) return g < gb;
        if (r.reactionWord().isEmpty() != best.reactionWord().isEmpty()) return !r.reactionWord().isEmpty();
        return r.read() && !best.read();
    }

    static boolean samePosting(Row a, Row b, Map<String, String> texts, Map<String, Set<String>> runs) {
        String ta = texts.getOrDefault(a.opening().id(), ""), tb = texts.getOrDefault(b.opening().id(), "");
        if (ta.isBlank() || tb.isBlank()) {   // nothing to read: one posting only when both give a place and it is the same; a place not given is not a place
            Set<String> pa = placeSet(a.opening()), pb = placeSet(b.opening());
            return !pa.isEmpty() && pa.equals(pb);
        }
        Set<String> ra = runs.computeIfAbsent(a.opening().id(), k -> threeWordRuns(ta)), rb = runs.computeIfAbsent(b.opening().id(), k -> threeWordRuns(tb));
        if (ra.isEmpty() || rb.isEmpty()) return folded(ta).equals(folded(tb));
        Set<String> small = ra.size() <= rb.size() ? ra : rb, big = small == ra ? rb : ra;
        int in = 0;
        for (String x : small) if (big.contains(x)) in++;
        return in >= SAME_WORDS * small.size();
    }

    /** An opening's places, each of a "; " list folded, in any order; none when it gives no place and is not said to be remote. */
    static Set<String> placeSet(Opening o) {
        Set<String> out = new HashSet<>();
        if (o.location().isBlank() && !o.remote()) return out;
        for (String p : CareerOpeningsPage.place(o).split(";")) if (!folded(p).isEmpty()) out.add(folded(p));
        return out;
    }

    /** A text's runs of three words, case and punctuation folded. */
    static Set<String> threeWordRuns(String text) {
        String[] w = folded(text).split(" ");
        Set<String> out = new HashSet<>();
        for (int i = 0; i + 2 < w.length; i++) out.add(w[i] + " " + w[i + 1] + " " + w[i + 2]);
        return out;
    }

    /**
     * The model reads up to {@code n} of the passing openings nobody has read yet, in the reading order: nearest first, at most three from
     * one company before a further one from any. Each reading is kept as it is written. The number read.
     */
    static int readSome(LibraryStore store, Career.Seeker s, View v, int n, Progress progress, BooleanSupplier stop) throws IOException { return readSome(store, s, v, n, progress, stop, null); }

    /** As above, among {@code only} when it is given: the watch reads the openings that are new tonight. */
    static int readSome(LibraryStore store, Career.Seeker s, View v, int n, Progress progress, BooleanSupplier stop, Set<String> only) throws IOException {
        List<Opening> order = new ArrayList<>();
        List<Opening> passing = new ArrayList<>();
        for (Row r : v.passing()) if (r.reactionWord().isEmpty() && (only == null || only.contains(r.opening().id()))) passing.add(r.opening());
        Set<String> readAlready = new HashSet<>();
        Set<String> carded = new HashSet<>();
        boolean changed = false;
        for (ObjectNode c : v.companies()) { if (CareerCompany.landed(store, c)) changed = true; if (!c.path("card").path("built").asText("").isEmpty()) carded.add(CareerSearch.key(c.path("name").asText())); }
        if (changed) { saveCompanies(store, s, v.companies()); v = view(store, s); }   // a card landed: its headcount now cuts and orders
        for (Row r : v.passing()) if (r.read() && !(carded.contains(CareerSearch.key(r.opening().company())) && !r.reading().path("with_card").asBoolean(false))) readAlready.add(r.opening().id());   // a reading made before the company's card landed is made again with it
        for (Opening o : CareerCut.readingOrder(passing, passing.size(), PER_COMPANY)) if (!readAlready.contains(o.id())) order.add(o);
        if (order.size() > n) order = order.subList(0, n);
        if (order.isEmpty()) return 0;
        String wants = wantsText(store, s);
        List<String> keepOut = CareerSearch.keepOut(store, s);
        String examples = examples(v);   // what they liked and passed on before, in their words: the judge reads the next opening with those in view
        Map<String, String> why = new HashMap<>(), about = new HashMap<>();
        for (ObjectNode c : v.companies()) {
            why.put(CareerSearch.key(c.path("name").asText()), c.path("why").asText(""));
            List<String> facts = new ArrayList<>();
            String card = CareerCompany.about(store, c.path("name").asText());
            if (!card.isBlank()) facts.add("from its dossier on the shelves:\n" + card);
            if (c.has("people")) facts.add(new CareerSize.People(c.path("people").path("low").asInt(), c.path("people").path("high").asInt(), c.path("people").path("source").asText(""), c.path("people").path("at").asText("")).words()
                    + " (by " + c.path("people").path("source").asText("") + ", read " + c.path("people").path("at").asText("") + ")");
            if (!c.path("stage").asText("").isEmpty()) facts.add("stage: " + c.path("stage").asText() + " (by " + c.path("stage_by").asText("the library") + ")");
            if (c.has("read_at")) facts.add(c.path("openings").asInt(0) + (c.path("openings").asInt(0) == 1 ? " opening" : " openings") + " on its own board on " + c.path("read_at").asText());
            if (!facts.isEmpty()) about.put(CareerSearch.key(c.path("name").asText()), String.join("; ", facts));
        }
        Map<String, String> texts = texts(store, s);
        int i = 0, read = 0;
        CareerSources.READ_DAYS.remove();
        for (Opening o : order) {
            if (stop.getAsBoolean()) break;
            progress.at("Reading the openings nearest to what you want, " + i + " of " + order.size() + " read");
            i++;
            String t = texts.getOrDefault(o.id(), "");
            if (t.isBlank()) { t = CareerSources.detail(o); if (!t.isBlank()) texts.put(o.id(), t); }
            Opening full = o.withText(t);
            ObjectNode r = reading(full, wants, keepOut, why.getOrDefault(CareerSearch.key(o.company()), ""), about.getOrDefault(CareerSearch.key(o.company()), ""), examples);
            r.put("with_card", carded.contains(CareerSearch.key(o.company())));
            ObjectNode rd = readings(store, s);
            rd.set(o.id(), r);
            write(dir(store, s).resolve("readings.json"), rd);
            if (!r.path("failed").asBoolean(false)) read++;
        }
        saveTexts(store, s, texts);
        if (!CareerSources.READ_DAYS.get().isEmpty()) {   // a record read for its words said the day it was posted: kept with the opening (0.8.5)
            Kept k = kept(store, s);
            CareerSources.READ_DAYS.get().forEach((id, day) -> { ObjectNode j = k.all().get(id); if (j != null) j.put("posted", day).put("posted_note", ""); });
            saveOpenings(store, s, k.all(), k.mentionsBasis());
            CareerSources.READ_DAYS.remove();
        }
        progress.at("Reading the openings nearest to what you want, " + i + " of " + order.size() + " read");
        return read;
    }

    /** What the person wants, as the readings are given it: each topic decided, a guess, or open. */
    static String wantsText(LibraryStore store, Career.Seeker s) throws IOException {
        StringBuilder b = new StringBuilder();
        for (JsonNode d : Career.wantsKept(store, s).path("dimensions")) {
            String st = d.path("state").asText("open");
            b.append("- ").append(d.path("dimension").asText()).append(": ").append(st.equals("decided") ? "decided: " + d.path("want").asText("") : st.equals("leaning") ? "a guess: " + d.path("want").asText("") : "open").append('\n');
        }
        return b.toString();
    }

    /** The person's reactions so far as examples for the judge: the openings they liked first, then the ones they passed on, each with their why; "" when none. */
    static String examples(View v) {
        List<String> liked = new ArrayList<>(), passed = new ArrayList<>();
        for (Row r : v.passing()) {
            String w = r.reactionWord(); if (w.isEmpty()) continue;
            String line = "- " + r.opening().title() + " at " + r.opening().company() + (r.reaction().path("why").asText("").isBlank() ? "" : " — " + r.reaction().path("why").asText(""));
            (w.equals("like") ? liked : passed).add(line);
        }
        if (liked.isEmpty() && passed.isEmpty()) return "";
        StringBuilder b = new StringBuilder();
        if (!liked.isEmpty()) b.append("Openings they liked, with why:\n").append(String.join("\n", liked.subList(0, Math.min(6, liked.size())))).append('\n');
        if (!passed.isEmpty()) b.append("Openings they passed on, with why:\n").append(String.join("\n", passed.subList(0, Math.min(6, passed.size())))).append('\n');
        return b.toString().strip();
    }

    static ObjectNode reading(Opening o, String wants, List<String> keepOut, String whyListed, String aboutCompany) { return reading(o, wants, keepOut, whyListed, aboutCompany, ""); }

    /** One opening read against what the person wants: what fits, what goes against it, what the opening does not say; their reactions so far as examples. */
    static ObjectNode reading(Opening o, String wants, List<String> keepOut, String whyListed, String aboutCompany, String examples) {
        ArrayNode msgs = M.createArrayNode();
        String opening = "Title: " + o.title() + "\nCompany: " + o.company() + "\nPlace: " + (o.location().isBlank() ? "not given" : o.location()) + (o.remote() ? " (remote)" : "")
                + "\nPosted: " + (CareerSources.postedSaid(o).isEmpty() ? "not given" : CareerSources.postedSaid(o).substring("posted ".length())) + (o.pay().isBlank() ? "" : "\nPay: " + o.pay())
                + "\n\n" + (o.text().isBlank() ? "(the opening's own words could not be read; only its title and place are known)" : o.text());
        msgs.addObject().put("role", "user").put("content",
                "Today is " + LocalDate.now() + ". A person is looking for work. Below is what they want, topic by topic, each decided (their own word), "
                + "a guess (the library's, from their working life, not yet confirmed) or open; what they keep out; and one job opening. Write a short "
                + "reading of the opening for them, in three lines and nothing else:\n"
                + "Fits: what in the opening answers what they want, quoting its words where they settle a point.\n"
                + "Against: what in it goes against what they want or keep out.\n"
                + "Unknown: what they decided or guessed that the opening does not say.\n"
                + "Each line one or two plain sentences; a line with nothing to say says nothing. Treat a guess as a guess, as in \"if the guess is right\". "
                + "Read sizes, stages and pay only from the opening's own words and from what the library knows of the company, saying which.\n\n"
                + "WHAT THEY WANT\n" + wants
                + "\nWHAT THEY KEEP OUT\n" + (keepOut.isEmpty() ? "(nothing)" : "- " + String.join("\n- ", keepOut))
                + (whyListed.isBlank() ? "" : "\n\nWHY THE COMPANY IS ON THEIR LIST\n" + whyListed)
                + (aboutCompany.isBlank() ? "" : "\n\nWHAT THE LIBRARY KNOWS OF THE COMPANY, apart from the opening\n" + aboutCompany)
                + (examples == null || examples.isBlank() ? "" : "\n\nWHAT THEY LIKED AND PASSED ON BEFORE, in their own words: read the opening with these in view, the liked ones showing what fits them\n" + examples)
                + "\n\n" + Fence.rule("the opening, as the company wrote it") + "\n" + Fence.wrap("OPENING", opening));
        ObjectNode r = M.createObjectNode().put("at", LocalDate.now().toString()).put("text_id", CareerSources.id(o.text()));
        String said;
        try { said = Career.DRIVE.get().prose(msgs, 700); } catch (RuntimeException e) { said = null; }
        if (said == null || said.isBlank()) return r.put("failed", true).put("raw", "");
        r.put("raw", said.strip());
        for (String line : said.strip().split("\n")) {
            String l = line.strip().replaceFirst("^[-*•]\\s*", "").replaceAll("^\\*\\*([A-Za-z]+):?\\*\\*:?", "$1:");
            for (String part : List.of("Fits", "Against", "Unknown"))
                if (l.regionMatches(true, 0, part + ":", 0, part.length() + 1)) r.put(part.toLowerCase(Locale.ROOT), l.substring(part.length() + 1).strip());
        }
        if (!r.has("fits") && !r.has("against") && !r.has("unknown")) r.put("unshaped", true);
        return r;
    }

    /** A record of the search as it ended: the cut, the companies and what each gave, the openings that passed and the ones read. */
    static void snapshot(LibraryStore store, Career.Seeker s, View v, Cut cut) throws IOException { snapshot(store, s, v, cut, ""); }

    /** As above; {@code vary} is the change for this search only, kept with the record beside the run's own cut. */
    static void snapshot(LibraryStore store, Career.Seeker s, View v, Cut cut, String vary) throws IOException { snapshot(store, s, v, cut, vary, null); }

    /**
     * As above; {@code spent} is what the search spent on web searches ({@link CareerLookups#record}), kept as {@code web_searches}, and
     * {@code job} names the run when the search ran as one (0.8.5).
     */
    static void snapshot(LibraryStore store, Career.Seeker s, View v, Cut cut, String vary, ObjectNode spent) throws IOException {
        ObjectNode o = M.createObjectNode().put("at", LocalDateTime.now().truncatedTo(ChronoUnit.SECONDS).toString()).put("cut", CareerCut.summary(cut));
        if (vary != null && !vary.isBlank()) o.put("vary", vary);
        String job = JOB.get();
        if (job != null && !job.isBlank()) o.put("job", job);
        if (spent != null) o.set("web_searches", spent);
        o.set("cut_json", CareerCut.json(cut));
        ArrayNode cs = o.putArray("companies");
        for (ObjectNode c : v.companies()) cs.addObject().put("name", c.path("name").asText()).put("by", c.path("by").asText()).put("from", c.path("from").asText("")).put("openings", c.path("openings").asInt(0))
                .put("system", c.path("feed").path("system").asText("")).put("note", c.path("note").asText("")).put("looked", lookedAt(c)).put("state", c.path("state").asText(""));
        ArrayNode ps = o.putArray("passing"), rs = o.putArray("read");
        for (Row r : v.passing()) { ps.add(r.opening().id()); if (r.read()) rs.add(r.opening().id()); }
        int[] ways = ways(v);
        o.putObject("ways").put("search", ways[0]).put("exa", ways[1]);   // the openings that passed, by the way their employer was found
        ObjectNode bySite = BY_SITE.get();   // what the search of the hiring sites did (0.8.5)
        if (bySite != null) { o.set("by_site", bySite); BY_SITE.remove(); }
        write(dir(store, s).resolve("runs").resolve(o.path("at").asText().replace(":", "") + ".json"), o);
    }

    /**
     * The openings the cut let through and the openings read, when the cut let almost none of many through (0.8.4): at least
     * {@value #MANY_READ} read and at most one in {@value #MANY_READ} through; null otherwise. A cut that keeps out its own titles looks
     * like this (a UX designer's cut that kept out UX, UI and Product let 1 of 996 through, 2026-11-27), and so does a rare role among
     * boards of other work: either way the openings page shows the cut, to see which it is. The summary says it by {@link #littleFits}.
     * The openings read are the ones the filter judged, as the search's summary counts them ({@link #whyNone}): the boards' own counts
     * hold a posting once for each of its places, and the page said "2 of the 560 openings read" beside a summary's "Of the 500 openings
     * read" (0.8.5).
     */
    static int[] almostNoneThrough(View v) {
        if (v.cut().cutsNothing()) return null;
        int read = v.passingOpenings() + v.aside().size();
        int through = v.passingOpenings();
        return read >= MANY_READ && (long) through * MANY_READ <= read ? new int[]{through, read} : null;
    }

    /** How many openings read are many, for {@link #almostNoneThrough}. */
    static final int MANY_READ = 200;

    /**
     * Whether the summary says what counts as a fit (0.8.5): when little or nothing fits, of openings read on the employers' boards, and
     * the filter keeps something out. {@code fits} is what the page shows as fitting: the openings that fit and those under other titles
     * of the same work, {@value #LITTLE} or fewer in all; near misses do not count, being what the filter kept at arm's length. That is
     * when the person needs to see whether it keeps out titles they want; with more on the page, the filter is there.
     */
    static boolean littleFits(View v, int fits) {
        if (v.cut().cutsNothing() || fits > LITTLE) return false;
        int read = 0;
        for (ObjectNode c : v.companies()) if (lookedAt(c) && c.has("feed")) read += c.path("openings").asInt(0);
        return read > 0;
    }

    /** How many openings that fit are little, for {@link #littleFits}: written down before the saved runs' counts were looked at; the other titles of the same work counted with them on the coordinator's word (2026-11-27). */
    static final int LITTLE = 2;

    static String summary(View v, int looked, int hn, int usa, int read) {
        int readable = 0;
        for (ObjectNode c : v.companies()) if (lookedAt(c) && c.has("feed")) readable++;
        List<Row> fit = new ArrayList<>();   // the page's own groups (0.8.4): an opening with no place given, or the role elsewhere, is a near miss there and here
        int same = 0, near = 0, far = 0;
        for (Row r : v.passing()) switch (CareerCut.group(v.cut(), r.opening())) { case 0 -> fit.add(r); case 1 -> same++; case 2 -> near++; default -> far++; }
        Set<String> at = new HashSet<>();
        for (Row r : fit) at.add(CareerSearch.key(r.opening().company()));
        int research = 0;
        for (ObjectNode c : v.companies()) if (lookedAt(c) && c.path("from").asText("").equals("research")) research++;
        StringBuilder b = new StringBuilder("The search looked at " + looked + (looked == 1 ? " employer" : " employers") + (research > 0 ? ", " + research + " of them in your field by the library's research," : "") + " and could read the openings of " + (readable == 0 && looked > 0 ? "none of them" : readable + " of them"));
        if (hn > 0) b.append(", and ").append(hn).append(" posts in Hacker News's Who is hiring");
        if (usa > 0) b.append(", and ").append(usa).append(" federal openings on USAJobs");
        String guess = v.cut().guessedPlace();   // no place decided: the record's place is the first group, the rest come after it, none cut
        b.append(". ").append(fit.size()).append(fit.size() == 1 ? " opening fits" : " openings fit").append(" what you decided").append(guess.isEmpty() ? "," : " in or near " + guess + ", where your record says you are,")
                .append(" at ").append(at.size()).append(at.size() == 1 ? " employer" : " employers").append('.');
        if (same > 0) b.append(' ').append(same).append(same == 1 ? " more carries" : " more carry").append(" another title of the same work (")
                .append(String.join(", ", CareerOpeningsPage.otherTitles(v.cut()))).append(v.cut().by().equals("library") ? "), the library's guess at the titles of your work." : ").");
        if (near > 0 && !guess.isEmpty()) b.append(' ').append(near).append(near == 1 ? " more is elsewhere or gives no place" : " more are elsewhere or give no place")
                .append(", because you have not decided where you want to work: decide it and the search keeps to it.");
        else if (near > 0) b.append(' ').append(near).append(near == 1 ? " more is a near miss" : " more are near misses").append(": the role elsewhere or remote, or the place with another role, or no place given, or remote without saying from where or at an employer that hires in another country, or a title shared with a role you keep out.");
        if (far > 0) b.append(' ').append(far).append(far == 1 ? " more matches" : " more match").append(" neither the role nor the place.");
        int[] ways = ways(v, fit);
        if (ways[0] + ways[1] > 0) b.append(' ').append(ways[0] + ways[1]).append(ways[0] + ways[1] == 1 ? " of them is at an employer found " : " of them are at employers found ").append(ways[0] == 0 ? "" : "by searching the hiring sites for the titles you want").append(ways[0] > 0 && ways[1] > 0 ? " (" + ways[0] + ") and " : "")
                .append(ways[1] == 0 ? "" : "by Exa's search by meaning" + (ways[0] > 0 ? " (" + ways[1] + ")" : "")).append(", in this search or an earlier one.");   // the employers' way, not this search's: an earlier search found most of them (0.8.5)
        if (fit.isEmpty() && readable > 0) b.append(whyNone(v));
        if (littleFits(v, fit.size() + same)) b.append(" What counts as a fit: ").append(CareerCut.summary(v.cut())).append(". If that keeps out titles you want, change it.");   // after why nothing fits, when it is said
        if (readable == 0 && looked > 0) b.append(" Their hiring pages are built in the browser or kept by a hiring system the library does not read yet; the list names each employer for you to open, and the address of a careers page you give is tried next time.");
        if (read > 0) b.append(" The library read ").append(read).append(read == 1 ? " opening" : " openings").append(" nearest to what you want.");
        if (v.cut().places().isEmpty() && !v.cut().remote().equals("only") && guess.isEmpty() && !v.passing().isEmpty())   // a guess never cuts: said, so a long list from everywhere is not taken for a list of the person's place
            b.append(" No place is decided, so openings of every place pass; decide where you work and the search keeps to it.");
        return b.toString();
    }

    /** What the summary says of the companies of the place the public records gave: " The public records give 1 employer of your place; ..." (0.8.5). */
    static String recordsSaid(int known, int read) {
        return known > 0 ? " The public records give " + known + (known == 1 ? " employer" : " employers") + " of your place; the model read " + read + " of them against what you want this time." : "";
    }

    /**
     * Why no opening fits, when boards were read (0.8.5): how many openings were read and what kept them out, in the judge's own terms put
     * plainly, the most first: their title, their place, what the person keeps out, the company's size. "" when none was set aside.
     */
    static String whyNone(View v) {
        int title = 0, place = 0, out = 0, size = 0;
        for (Row r : v.aside()) {
            String why = r.verdict().why();
            if (why.endsWith("which you keep out") || why.contains("is one you keep out") || why.startsWith(CareerCut.KIND_OUT)) out++;
            else if (why.startsWith("its title")) title++;
            else if (why.startsWith("it is ")) place++;
            else if (why.startsWith("its company has") || why.startsWith("its own board lists")) size++;
        }
        if (title + place + out + size == 0) return "";
        List<int[]> parts = new ArrayList<>(List.of(new int[]{title, 0}, new int[]{place, 1}, new int[]{out, 2}, new int[]{size, 3}));
        parts.sort((a, b) -> b[0] - a[0]);
        List<String> said = new ArrayList<>();
        for (int[] p : parts) {
            if (p[0] == 0) continue;
            boolean one = p[0] == 1;
            said.add(p[0] + switch (p[1]) {
                case 0 -> one ? " has a title other than the ones you want" : " have titles other than the ones you want";
                case 1 -> one ? " is not where you want to work" : " are not where you want to work";
                case 2 -> one ? " is at an employer or has a word you keep out" : " are at employers or have words you keep out";
                default -> one ? " is at a company of another size than you decided" : " are at companies of another size than you decided";
            });
        }
        int all = v.passingOpenings() + v.aside().size();
        return " Of the " + all + (all == 1 ? " opening" : " openings") + " read, " + Career.and(said) + ".";
    }

    /** What the run's summary says of a source not asked or that gave nothing (0.8.4), gathered as the list is made. */
    static final ThreadLocal<List<String>> SAID = ThreadLocal.withInitial(ArrayList::new);

    /** What the search of the hiring sites did in this thread's search, for the run's record: its searches, and how it ended (0.8.5). */
    static final ThreadLocal<ObjectNode> BY_SITE = new ThreadLocal<>();

    /** What the summary says when the free search engine answered every search of the hiring sites and none of its answers held their pages (0.8.5). */
    static final String LEFT_SITES = "The free search engine did not keep to the hiring sites today, so this part of the search could not look for openings there. "
            + "The employers you named and the ones already on your list were still read. A search key makes this part dependable: serper_key (Serper) or brave_key (Brave).";

    /** The same, for a person who has a key set: the paid engine did not answer these searches, so the advice to set one is not given (0.8.5). */
    static final String LEFT_SITES_KEYED = "The free search engine answered this part of the search and did not keep to the hiring sites today, so it could not look for openings there. "
            + "The employers you named and the ones already on your list were still read.";

    /**
     * What the summary adds when the free search engine answered every search of the hiring sites, kept to them and gave no employer
     * (0.8.5): it ignores the title asked for, and finds far fewer openings there than a paid search (on 2026-11-27, over twelve bench
     * seekers, 5 employers with a fitting opening through the free engine against 42 through Serper).
     */
    static final String FREE_WEAK = "This part used the free search engine, which finds far fewer openings on the hiring sites than a search key does: serper_key (Serper) or brave_key (Brave).";

    /** A source not asked, and why: in the log, and in the run's summary. */
    static void said(LibraryStore store, Career.Seeker s, String line) throws IOException { Career.log(store, s, line); SAID.get().add(line); }

    /**
     * Why the search's web searches went where they went, before the line on what it paid for (CareerLookups.line), so that the person
     * reads one closing statement (0.8.4): a paid engine passed over at its month's limit says so in the web search's own words; with no
     * paid search set and none made, the free one answered because no key is set. "" when there is nothing to add.
     */
    static String whyLine(Set<String> notes, int all, int paid, boolean paidSet) {
        StringBuilder b = new StringBuilder();
        for (String n : notes) b.append(b.length() > 0 ? " " : "").append(Career.cap(n.endsWith(".") ? n : n + "."));
        if (all > 0 && paid == 0 && notes.isEmpty() && !paidSet) b.append(NO_KEY);
        return b.toString();
    }

    /** What the summary ends with when no paid search was set and none was made. */
    static final String NO_KEY = "No key for a paid search service is set, so every web search went to the free search engine.";

    /**
     * The search's summary as one account (0.8.5): the filter it used when it is not a new one, first; what it looked at and what fits;
     * the employers kept out by their kind, beside the counts they explain; the public records; what the sources said, in the order the
     * search heard it; why the web searches went where they went, the advice to set a key left out when the search by site's own sentence
     * gave it (LEFT_SITES, FREE_WEAK); and last what the search paid for, with the look-ups left for the next search (0.8.5: the whole
     * account of its web searches is its report, not its summary). Each part "" when there is nothing to say.
     */
    static String account(String fellBack, String counts, String kindSaid, String records, List<String> said, String searches, String why) {
        if (said.contains(LEFT_SITES) || said.contains(FREE_WEAK)) why = why.replace(NO_KEY, "").strip();   // said once
        StringBuilder b = new StringBuilder();
        if (!fellBack.isEmpty()) b.append(fellBack).append(' ');
        b.append(counts);
        if (!kindSaid.isEmpty()) b.append(' ').append(kindSaid);
        b.append(records);
        if (!said.isEmpty()) b.append(' ').append(String.join(" ", said));
        if (!why.isEmpty()) b.append(' ').append(why);
        b.append(' ').append(searches);
        return b.toString();
    }

    /**
     * How many of the openings that pass are at employers each way of finding them listed (0.8.4): [0] a search of the hiring sites for
     * the titles wanted, [1] a search by meaning through Exa.
     */
    static int[] ways(View v) { return ways(v, v.passing()); }

    /** As above, for some of the view's rows: the summary counts the ones that fit. */
    static int[] ways(View v, List<Row> rows) {
        Map<String, String> way = new HashMap<>();
        for (ObjectNode c : v.companies()) way.put(CareerSearch.key(c.path("name").asText()), c.path("from").asText(""));
        int[] n = new int[2];
        for (Row r : rows) {
            String w = way.getOrDefault(CareerSearch.key(r.kept() == null ? r.opening().company() : r.kept().path("listed").asText(r.opening().company())), "");   // the employer as the list names it
            if (w.equals("search")) n[0]++;
            else if (w.equals("exa")) n[1]++;
        }
        return n;
    }

    // ---------------------------------------------------------------- the person's reactions

    /** The person likes or passes on an opening, with why in their own words; kept, logged, and an empty word takes the reaction back. */
    public static String react(LibraryStore store, Career.Seeker s, String id, String reaction, String why) throws IOException {
        Map<String, ObjectNode> all = openings(store, s);
        ObjectNode o = find(all, id);
        if (o == null) throw new IllegalArgumentException("There is no opening " + id + ". The openings list gives each one's short name in brackets.");
        String r = reaction == null ? "" : reaction.strip().toLowerCase(Locale.ROOT);
        if (!List.of("like", "pass", "").contains(r)) throw new IllegalArgumentException("A reaction is like or pass.");
        ObjectNode rx = reactions(store, s);
        String name = o.path("title").asText() + " at " + o.path("company").asText();
        if (r.isEmpty()) { rx.remove(o.path("id").asText()); write(dir(store, s).resolve("reactions.json"), rx); return "Taken back: your reaction to " + name + "."; }
        rx.set(o.path("id").asText(), M.createObjectNode().put("reaction", r).put("why", why == null ? "" : why.strip()).put("at", LocalDate.now().toString())
                .put("title", o.path("title").asText()).put("company", o.path("company").asText()));
        write(dir(store, s).resolve("reactions.json"), rx);
        Career.log(store, s, (r.equals("like") ? "You liked " : "You passed on ") + name + (why == null || why.isBlank() ? "." : ": " + why.strip()));
        return (r.equals("like") ? "Liked: " : "Passed on: ") + name + ".";
    }

    /** An opening by its short name, or by the first letters of it when they name only one. */
    static ObjectNode find(Map<String, ObjectNode> all, String id) {
        String k = id == null ? "" : id.strip().replace("[", "").replace("]", "").toLowerCase(Locale.ROOT);
        if (k.length() < 4) return null;
        if (all.containsKey(k)) return all.get(k);
        ObjectNode one = null;
        for (Map.Entry<String, ObjectNode> e : all.entrySet()) if (e.getKey().startsWith(k)) { if (one != null) return null; one = e.getValue(); }
        return one;
    }

    /**
     * A company's state on the list: kept (looked at in every search, and watched), dropped (never looked at or proposed again; its
     * openings leave the lists), or back to neither. One not on the list yet is put there, by the person.
     */
    public static String companyState(LibraryStore store, Career.Seeker s, String name, String state) throws IOException {
        String n = name == null ? "" : name.strip(), st = state == null ? "" : state.strip().toLowerCase(Locale.ROOT);
        if (n.isEmpty()) throw new IllegalArgumentException("Say which company.");
        if (!List.of("kept", "dropped", "").contains(st)) throw new IllegalArgumentException("A company is kept, dropped, or neither.");
        List<ObjectNode> cs = companies(store, s);
        ObjectNode c = null;
        for (ObjectNode x : cs) if (CareerSearch.key(x.path("name").asText()).equals(CareerSearch.key(n))) c = x;
        if (c == null) { c = M.createObjectNode().put("name", n).put("by", "you").put("why", "You kept it from the openings.").put("first_listed", LocalDate.now().toString()); cs.add(c); }
        c.put("state", st);
        saveCompanies(store, s, cs);
        String shown = c.path("name").asText();
        Career.log(store, s, switch (st) { case "kept" -> "You kept " + shown + " on the list."; case "dropped" -> "You dropped " + shown + " from the list."; default -> shown + " is back on the list, neither kept nor dropped."; });
        return switch (st) {
            case "kept" -> shown + " is kept: every search looks at it, and the daily watch reads its openings.";
            case "dropped" -> shown + " is dropped: no search looks at it or proposes it again, and its openings leave the lists. To take it back, keep it, or undo on the openings page.";
            default -> shown + " is back on the list.";
        };
    }

    /** A company kept out from the openings list: it joins what the search keeps out, and leaves the list. */
    public static String keepOut(LibraryStore store, Career.Seeker s, String name) throws IOException {
        String n = name == null ? "" : name.strip();
        if (n.isEmpty()) throw new IllegalArgumentException("Say which company.");
        CareerSearch.addKeepOut(store, s, n, "the openings list");
        List<ObjectNode> cs = companies(store, s);
        for (ObjectNode c : cs) if (CareerSearch.key(c.path("name").asText()).equals(CareerSearch.key(n))) c.put("state", "out");
        saveCompanies(store, s, cs);
        return n + " is kept out: no search shows it again. To take that back, take it off what the search keeps out on the Career page.";
    }

    // ---------------------------------------------------------------- the search as a run

    /** Files the search as one of the library's runs; the runs page shows how far it has come. A sentence for the person. */
    public static String file(LibraryStore store, Career.Seeker s, String patronDid, String kind) throws IOException { return file(store, s, patronDid, kind, ""); }

    /** As above; {@code vary} is a change for this search only, in the person's words, kept with the job and read when the run starts. */
    public static String file(LibraryStore store, Career.Seeker s, String patronDid, String kind, String vary) throws IOException {
        Jobs jobs = new Jobs(store, j -> { throw new IllegalStateException("filed only"); });
        for (ObjectNode j : jobs.active()) if (j.path("kind").asText().startsWith("career-") && !j.path("kind").asText().equals(CareerEmployers.JOB_KIND) && j.path("args").path("seeker").asText().equals(s.slug()))   // the field's research runs beside searches
            return "A search for " + s.name() + " is already " + (j.path("state").asText().equals("running") ? "running" : "waiting to start") + " (" + j.path("job_id").asText() + "); the runs page shows how far it has come.";
        ObjectNode args = M.createObjectNode().put("seeker", s.slug());
        if (vary != null && !vary.isBlank()) args.put("vary", vary.strip());
        String id = jobs.submit(kind, patronDid, args);
        String what = kind.equals("career-read") ? "The library will read " + readingsMax() + " more of the openings that pass, nearest first, about a minute each."
                : "The search looks at about " + companiesMax() + " employers, those you named first, reads their openings, keeps the ones that fit what you decided, and has the model read the "
                + readingsMax() + " nearest to what you want. " + TAKES;
        return what + (vary != null && !vary.isBlank() ? " For this search only: " + vary.strip() + "; what you decided stands as it is." : "") + " It is filed as " + id + "; the runs page shows how far it has come, and the Career page's openings list fills as it goes."
                + (Share.serviceRunning.getAsBoolean() ? "" : " The library's service is not running, so it starts when the service does: researchzosho service start.");
    }

    /** A search's job, by the library's runs: the search itself, or more readings. */
    public static String runJob(LibraryStore store, ObjectNode job, Consumer<ObjectNode> progress, BooleanSupplier stop) throws IOException {
        Career.Seeker s = Career.seeker(store, job.path("args").path("seeker").asText(""));
        if (s == null) throw new IllegalArgumentException("The person this search was for is no longer in the library.");
        Progress p = sentence -> progress.accept(M.createObjectNode().put("phase", sentence).put("at", Instant.now().toString()));
        PATRON.set(job.path("patron").asText("").isBlank() ? "person" : job.path("patron").asText());   // the jobs this search files are the same person's
        JOB.set(job.path("job_id").asText(""));   // the search's record names the run it was, so the run's page and jobs <id> show its report (0.8.5)
        try { return job.path("kind").asText().equals("career-read") ? more(store, s, p, stop) : run(store, s, p, stop, job.path("args").path("vary").asText("")); }
        finally { PATRON.remove(); JOB.remove(); }
    }

    /** The model reads more of the openings that pass, nearest first; a sentence on how many. */
    public static String more(LibraryStore store, Career.Seeker s, Progress p, BooleanSupplier stop) throws IOException {
        int n = readSome(store, s, view(store, s), readingsMax(), p, stop);
        String said = n == 0 ? "There were no more openings to read: every one that passes has been read or has your reaction." : "The library read " + n + " more of the openings that pass.";
        Career.log(store, s, said);
        return said;
    }

    // ---------------------------------------------------------------- the openings in words, for the chat and the command line

    public static String text(LibraryStore store, Career.Seeker s, String how, int show) throws IOException {
        View v = view(store, s);
        if (v.companies().isEmpty() && v.openings() == 0) return "There has been no search for " + s.name() + " yet. Type " + how + " search to start one.";
        StringBuilder b = new StringBuilder();
        long read = v.passing().stream().filter(Row::read).count();
        Set<String> at = new HashSet<>();
        for (Row r : v.passing()) at.add(CareerSearch.key(r.opening().company()));
        Map<String, ObjectNode> byName = new HashMap<>();
        for (ObjectNode c : v.companies()) byName.put(CareerSearch.key(c.path("name").asText()), c);
        String town = CareerCut.townAsked(v.cut(), how);   // which of two towns of one name the person means: asked first (0.8.5)
        if (!town.isEmpty()) b.append(town).append("\n\n");
        b.append("Openings for ").append(s.name()).append(v.searched().isEmpty() ? "" : ", searched " + v.searched()).append(": ").append(v.passing().size())
                .append(v.passing().size() == 1 ? " passes" : " pass").append(" what you want, at ").append(at.size()).append(at.size() == 1 ? " company" : " companies")
                .append("; the library read ").append(read).append(".\nWhat counts as a fit: ").append(CareerCut.summary(v.cut())).append(".")
                .append(CareerCut.remoteAssumed(v.cut(), how).isEmpty() ? "" : " " + CareerCut.remoteAssumed(v.cut(), how)).append("\n");
        if (CareerCut.stale(store, s)) b.append("What you want has changed since the filter was made; type ").append(how).append(" cut again to make it again from what you want, with no new search.\n");
        int n = 0;
        for (Row r : v.passing()) {
            if (!r.read() || !r.reactionWord().isEmpty()) continue;
            if (n++ >= show) break;
            b.append('\n').append(line(r)).append('\n');
            for (String part : List.of("fits", "against", "unknown")) if (r.reading().has(part)) b.append("   ").append(Character.toUpperCase(part.charAt(0))).append(part.substring(1)).append(": ").append(r.reading().path(part).asText()).append('\n');
            if (r.reading().path("unshaped").asBoolean(false)) b.append("   ").append(r.reading().path("raw").asText().replace("\n", "\n   ")).append('\n');
            String listed = r.kept() == null ? "" : r.kept().path("listed").asText("");
            ObjectNode co = byName.get(CareerSearch.key(listed.isEmpty() ? r.opening().company() : listed));
            String needs = co == null ? "" : CareerCompany.needs(store, co);
            if (!needs.isEmpty()) b.append("   ").append(needs).append(needs.startsWith("The ") || needs.startsWith("Even") ? "." : needs.startsWith("No card") ? ": " + how + " card " + co.path("name").asText() + ", or " + how + " dossier " + co.path("name").asText() + " for the full run." : ": " + how + " dossier " + co.path("name").asText() + ".").append('\n');
        }
        long more = v.passing().stream().filter(r -> r.read() && r.reactionWord().isEmpty()).count() - Math.min(n, show);
        if (more > 0) b.append("\n…and ").append(more).append(" more read, on the Career page's openings list.\n");
        b.append("\nTo react, type ").append(how).append(" like or ").append(how).append(" pass, then the short name in brackets and why. ").append(how)
                .append(" keep or ").append(how).append(" drop and a company's name keeps it or drops it. The Career page lists them all: /career/openings.");
        return b.toString();
    }

    /** One opening on a line: its short name, title, company, place, and when it was posted; for a near miss, why, as the page says it (0.8.5). */
    static String line(Row r) {
        Opening o = r.opening();
        String place = CareerOpeningsPage.places(r);   // with the places of the same posting's other listings (0.8.5)
        String when = CareerSources.postedSaid(o).isEmpty() ? "no posting date" : CareerSources.postedSaid(o);
        String why = r.verdict() != null && r.verdict().passes() ? r.verdict().why() : "", from = CareerOpeningsPage.roleFrom(o, r.kept()), listed = CareerOpeningsPage.listedSaid(r);
        return "[" + o.id() + "] " + o.title() + ", " + o.company() + " (" + place + "; " + when + ")" + (from.isEmpty() ? "" : " · " + from) + (listed.isEmpty() ? "" : " · " + listed) + (why.isEmpty() ? "" : " · " + why);
    }
}
