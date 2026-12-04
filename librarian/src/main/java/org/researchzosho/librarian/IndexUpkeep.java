package org.researchzosho.librarian;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.time.Instant;
import java.util.Locale;
import java.util.Map;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * The search index brought to this version's shape, behind the library's own work (0.8.5): what an upgrade owes the index happens while
 * the library answers, with nothing for a person to run. The words are done at once (seconds for 300 reports), when the service starts and
 * again whenever a look finds a report in an older form (an older version wrote it since: two machines sharing a folder, a person who went
 * back a version); the vectors are made behind, and searches, the chat and research runs go on meanwhile.
 *
 * <p>When the vectors are made, so that a person's own search never goes by words because the pass is embedding:
 * <ul>
 * <li>beside a person's use, only with a FAST search model (a part within a second: a card), only once a person's search has woken it,
 * and standing back for {@link LibrarianIndex#QUIET_MS} after each search. While its calls stay fast the pass KEEPS the model awake
 * until the vectors are made, for at most {@link #KEEP_AWAKE_MS} after the person's last search (it writes its calls down as uses, so
 * the idle rule does not stop the model after five minutes, three of which a card's server can spend starting); at that bound the pass
 * stops, and the model stops by its idle rule (or its server's own) as before. A model never measured is first tried by sentences, never a part; one measured slow is left alone
 * by these looks for {@link LibrarianIndex#RECHECK_MS}, then measured again;</li>
 * <li>in the night's housekeeping, with any model: it may wake the model and works for at most {@link #NIGHT_MINUTES} minutes, newest
 * report first, so a library whose search model runs on a CPU is done over several nights and one on a card in its first minutes;</li>
 * <li>in {@code refresh} and {@code rebuild} run by a person, to the end, saying how far they are.</li>
 * </ul>
 * Libraries of one machine that share a search model take turns for it ({@link #turn}). Where a pass stands is written beside the index
 * ({@link #stateFile}), so the status of any process says what is really happening, and what a pass could not do is said once in the
 * library's log.
 */
final class IndexUpkeep {
    private IndexUpkeep() { }

    /** How long the night's housekeeping makes vectors, at most. */
    static final int NIGHT_MINUTES = 60;
    /** How often the service looks for work: reports in an older form, vectors that wait. */
    static volatile long LOOK_MS = 60_000;
    /** How long one look beside a person's use makes vectors before it looks again. */
    static volatile long SLICE_MS = 50_000;
    /** How soon the next look comes after one whose pass was still making vectors when its slice ended. */
    static volatile long AGAIN_MS = 1_000;
    /** How long the night waits for a model it woke to answer. */
    static volatile Duration WAKE_WAIT = Duration.ofMinutes(3);
    /**
     * How long after a person's last search (or after the looks found the model awake, when that is later) the pass keeps a fast search
     * model awake for the vectors that wait: 15 minutes. The model then stops by its idle rule, five minutes after the pass's last call,
     * so a card is held for this at most 20 minutes after the looks found it on for a person's search (a minute at most after it came on). At the slowest speed called fast (a part of 700 tokens a second) that
     * is at least 630,000 tokens; on the card measured on 2026-11-27 (about 19,300 tokens a second) 17 million, some 1,700 reports.
     */
    static volatile long KEEP_AWAKE_MS = 15 * 60_000L;
    /** A pass that wrote down that it is making vectors is taken as running for this long after its last word. */
    static final long RUNNING_MS = 90_000;

    /** When the looks found the search model awake, in the stretch of looks that found it so; 0 while it is not. */
    static volatile long awakeSince = 0;

    /** Told where the upkeep's thread stands: "begins" as it comes to run, "looks" before each look at the index. For a test. */
    static volatile Consumer<String> AT = where -> { };

    /** Whether the library's folder is no longer there (removed, or moved away): nothing of it is opened, which would put it back. */
    static boolean gone(LibraryStore store) { return !Files.isDirectory(store.root()); }

    /** The service's background work, on a thread of its own: started with the service, ended with it. Nights on. */
    static Thread start(LibraryStore store) { return start(store, true); }

    /** The same; {@code nights} whether this service runs the night's housekeeping, which the status needs to say what will happen. */
    static Thread start(LibraryStore store, boolean nights) {
        try { if (!givenUp(store) && Files.isDirectory(store.luceneDir())) State.nights(store, nights); } catch (RuntimeException ignored) { }
        Thread t = new Thread(() -> {
            AT.accept("begins");
            // a service ended before this thread came to run (a busy machine), or a library whose folder is gone: nothing is looked at.
            // Opening the index of a folder that was removed puts the folder back (seen 2026-11-28: 62 of 400 libraries deleted right
            // after their service stopped had an .index folder again)
            if (Thread.currentThread().isInterrupted() || gone(store)) return;
            AT.accept("looks");
            try { if (shapeNow(store).wordsWait()) convert(store, Embeddings.configured(false), line -> { }); } catch (Exception e) { if (!givenUp(store)) Crews.log(store, "upgrade", "the search index could not be brought to this version's shape: " + e.getMessage() + ". researchzosho refresh tries again", 0); }
            long wait = LOOK_MS;
            while (!Thread.currentThread().isInterrupted()) {
                try { LibrarianIndex.CLOCK.sleep(wait); } catch (InterruptedException e) { return; }
                if (Thread.currentThread().isInterrupted() || givenUp(store) || gone(store)) return;   // the library is ending: a look that slept through a freeze does not run
                AT.accept("looks");
                try { wait = look(store) ? AGAIN_MS : LOOK_MS; } catch (Exception ignored) { wait = LOOK_MS; /* the next look tries again */ }
            }
        }, "index-upkeep");
        t.setDaemon(true);
        t.start();
        return t;
    }

    /**
     * The words: every report of an older form brought to this one, with no call to the search model. {@code model} is the search model
     * set: nothing is asked of it here, but the vectors it is to make are marked as due and the older entry's vector is carried, so a
     * library with search by meaning keeps it through the change. Said once in the library's log when it did anything.
     */
    static int convert(LibraryStore store, Embeddings.Embedder model, Consumer<String> say) throws IOException {
        if (givenUp(store) || !Files.isDirectory(store.luceneDir())) return 0;
        long t0 = System.currentTimeMillis();
        LibrarianIndex index = new LibrarianIndex(store, model);
        int waitedBefore = waiting(index);
        int n = index.convertOld(say);
        long t1 = System.currentTimeMillis();
        int waitedAfter = n > 0 ? waiting(index) : waitedBefore;
        // the reports' line says what happened to their vectors: kept (a report already by question and section is brought to the word
        // fields with every vector it had), or due and made next; the time is the reports' own (2026-11-27: the line said "made next" of
        // a library whose every vector was kept, and its time held the claims' and pages' conversion after it)
        if (n > 0) Crews.log(store, "upgrade", reportsLine(n, t1 - t0, "none".equals(model.modelId()), waitedBefore, waitedAfter), 0);
        Map<String, Integer> others = index.convertWordsByKind(say);   // claims, summaries and saved pages into the English fields (0.8.5), their vectors carried
        long t2 = System.currentTimeMillis();
        if (others.values().stream().mapToInt(Integer::intValue).sum() > 0) Crews.log(store, "upgrade", wordsLine(others, t2 - t1), 0);
        Map<String, Integer> languages = index.convertLanguages(say);   // the entries in the English fields looked at for their language (0.8.5)
        if (languages.values().stream().mapToInt(Integer::intValue).sum() > 0) Crews.log(store, "upgrade", languagesLine(languages, System.currentTimeMillis() - t2), 0);
        return n;
    }

    /** The vectors that wait (a report's question, its parts), off the index. */
    private static int waiting(LibrarianIndex index) {
        try { LibrarianIndex.Shape s = index.shape(); return s.questionsWaiting() + s.partsWaiting(); } catch (IOException e) { return 0; }
    }

    /**
     * The library log's line after the reports were brought to this version: how many, in how long, and what of their vectors: every one kept
     * when nothing waits that did not wait before, else how many are due and that they are made next.
     */
    static String reportsLine(int reports, long ms, boolean noModel, int waitedBefore, int waitedAfter) {
        String head = "search index: " + reports + " report(s) indexed by their question and their sections, in " + took(ms) + "; ";
        if (noModel) return head + "with no search model set, they are searched by words";
        if (waitedAfter <= waitedBefore) return head + "no search model asked, every vector kept" + (waitedAfter > 0 ? " (" + waitedAfter + " that waited before still wait)" : "");
        return head + "their search by meaning is made next (" + (waitedAfter - waitedBefore) + " vectors), while the library answers (researchzosho status says how far it is)";
    }

    private static String took(long ms) { long sec = Math.round(ms / 1000.0); return sec < 60 ? sec + " s" : sec / 60 + " min " + sec % 60 + " s"; }

    /** The library log's line at the end of the look at the entries' languages (0.8.5): how many in each language written again, how many only looked at. */
    static String languagesLine(Map<String, Integer> byLang, long ms) {
        int all = 0; StringBuilder in = new StringBuilder();
        for (var e : byLang.entrySet()) { all += e.getValue(); if (!e.getKey().isEmpty() && !e.getKey().equals("en") && e.getValue() > 0) in.append(in.length() == 0 ? "" : ", ").append(e.getValue()).append(' ').append(Languages.NAMES.getOrDefault(e.getKey(), e.getKey())); }
        return String.format(Locale.ROOT, "search index: %,d entries looked at for the language they are written in, in %s; %s; no search model asked, every vector kept",
                all, took(ms), in.length() == 0 ? "none is in a language with fields of its own" : "written again in their language's fields: " + in);
    }

    /** The library log's line at the end of a conversion by words: how many of each kind, and how long it took. */
    static String wordsLine(Map<String, Integer> byKind, long ms) {
        long sec = Math.round(ms / 1000.0);
        String took = sec < 60 ? sec + " s" : sec / 60 + " min " + sec % 60 + " s";
        return String.format(Locale.ROOT, "search index: %,d claim(s), %,d summary(ies) and %,d saved page(s) indexed by every form of their words, in %s; no search model asked, every vector kept",
                byKind.getOrDefault("finding", 0), byKind.getOrDefault("article", 0), byKind.getOrDefault("raw", 0), took);
    }

    /** One look of the service: the words of any report in an older form; then, with a fast model awake for a person's searches, vectors for a slice of time. Whether to look again at once. */
    static boolean look(LibraryStore store) throws IOException {
        if (givenUp(store)) return false;
        LibrarianIndex.Shape s = shapeNow(store);
        if (!s.wordsWait() && !s.vectorsWait()) return false;   // nothing to do: the search model's setting is not even read (with none set, reading it asks the model's machine whether it serves helpers)
        return look(store, MODEL.get(), IndexUpkeep::awake);   // a look's client: a call writes no use down by itself, and starts no container
    }

    /** The search model a look of the service uses: the one set, as a look asks it (no use written down by a call, no container started); a test sets its own. */
    static volatile Supplier<Embeddings.Embedder> MODEL = () -> Embeddings.configured(false);

    /** Where the change stands, read off the index alone. */
    static LibrarianIndex.Shape shapeNow(LibraryStore store) throws IOException { return new LibrarianIndex(store, Embeddings.none()).shape(); }

    /** The same with this model, awake while {@code awake} says so. Whether to look again at once: the pass was still making vectors when its slice ended. */
    static boolean look(LibraryStore store, Embeddings.Embedder model, BooleanSupplier awake) throws IOException {
        if (givenUp(store)) return false;   // another process holds the library now: nothing is written into it and nothing asked of a model for it
        convert(store, model, line -> { });
        if ("none".equals(model.modelId())) return false;
        LibrarianIndex index = new LibrarianIndex(store, model);
        if (!index.shape().vectorsWait()) return false;
        LibrarianIndex.Speed speed = index.speed(model.modelId());
        if (speed != null && speed.slowForNow()) return false;   // slow by a measure under an hour old: the night and a person's commands
        if (!awake.getAsBoolean()) { awakeSince = 0; return false; }
        long now = LibrarianIndex.CLOCK.millis();
        if (awakeSince == 0) awakeSince = now;
        long until = keepUntil();
        if (now >= until) return false;   // past its bound: the model is let go, by its idle rule or its server's, and the rest wait for the next search or the night
        try (Turn turn = turn(model.modelId())) {
            if (turn == null) return false;   // another library of this machine is using the model for its vectors: its turn
            Recorder rec = new Recorder(store, model.modelId());
            LibrarianIndex.Filled f = index.fillVectors(model, new LibrarianIndex.Fill(Math.min(now + SLICE_MS, until), true, () -> awake.getAsBoolean() && !givenUp(store), true, line -> { }, p -> {
                if (p.fast() && LibrarianIndex.CLOCK.millis() < keepUntil()) model.keepAwake();   // a fast model kept awake for what waits, within its bound
                rec.progress(p);
            }));
            rec.done(f, index);
            return "its time was up".equals(f.stopped());   // still at work when its slice ended (a slice spent on the probe's sentences included): the next look at once
        }
    }

    /** Until when the pass keeps a fast model awake: {@link #KEEP_AWAKE_MS} after a person's last search, or after the looks found it awake. */
    static long keepUntil() { return Math.max(LibrarianIndex.lastQueryMs, awakeSince) + KEEP_AWAKE_MS; }

    /**
     * Whether this process gave the library up (another process holds its lease, or its start under an account service lost it): the
     * upkeep then writes nothing into its index and asks no model anything for it. Asked before each look and between a pass's calls.
     */
    static boolean givenUp(LibraryStore store) { return NotHolder.why(store.luceneDir()) != null; }

    /** Whether the search model is awake for a person's searches: the last look found it answering (a look never wakes it). */
    static volatile BooleanSupplier awake = () -> "on".equals(SearchByMeaning.standing().state());
    static boolean awake() { return awake.getAsBoolean(); }

    /** The night's housekeeping: the words, then vectors for at most {@link #NIGHT_MINUTES} minutes, waking the model if it sleeps. What it did, in a line. */
    static String night(LibraryStore store) throws IOException {
        Embeddings.Embedder model = Embeddings.configured();   // the library's own work: a container of this machine stopped while unused is started
        int converted = convert(store, model, line -> { });
        if ("none".equals(model.modelId())) return converted > 0 ? converted + " report(s) indexed by question and section" : "nothing to do: no search model is set";
        LibrarianIndex index = new LibrarianIndex(store, model);
        LibrarianIndex.Shape before = index.shape();
        if (!before.vectorsWait()) return (converted > 0 ? converted + " report(s) indexed by question and section; " : "") + "every report has its vectors";
        long until = LibrarianIndex.CLOCK.millis() + NIGHT_MINUTES * 60_000L;
        if (!wake(model)) return "the search model did not answer; the " + before.reportsWaiting() + " report(s) whose sections wait are tried again tomorrow night";
        try (Turn turn = turnWaiting(model.modelId(), until)) {
            if (turn == null) return "another library of this machine used the search model all night; tried again tomorrow night";
            Recorder rec = new Recorder(store, model.modelId());
            LibrarianIndex.Filled f = index.fillVectors(model, new LibrarianIndex.Fill(until, true, () -> !givenUp(store), false, line -> { }, rec::progress));
            rec.done(f, index);
            LibrarianIndex.Shape after = index.shape();
            return f.made() + " vector(s) made in " + String.format(Locale.ROOT, "%.0f", f.seconds()) + " s" + (f.largestBatch() > 1 ? " (up to " + f.largestBatch() + " a call)" : "")
                    + (after.vectorsWait() ? "; " + after.reportsWaiting() + " report(s) still wait for theirs" + (f.stopped().isEmpty() ? "" : " (" + f.stopped() + ")") : "; every report has its vectors");
        }
    }

    /** A person's command (refresh, rebuild): every vector that waits, to the end, saying how far it is and what it found. */
    static LibrarianIndex.Filled toTheEnd(LibraryStore store, Consumer<String> say) throws IOException {
        Embeddings.Embedder model = Embeddings.configured();
        LibrarianIndex index = new LibrarianIndex(store, model);
        if ("none".equals(model.modelId()) || !index.shape().vectorsWait()) return new LibrarianIndex.Filled(0, 0, 0, 0, 0, "");
        if (!wake(model)) return new LibrarianIndex.Filled(0, 0, 0, 0, 0, "the search model did not answer");
        try (Turn turn = turnWaiting(model.modelId(), Long.MAX_VALUE)) {
            Recorder rec = new Recorder(store, model.modelId());
            LibrarianIndex.Filled f = index.fillVectors(model, LibrarianIndex.Fill.toTheEnd(say, rec::progress));
            for (String n : f.notes()) say.accept("search by meaning: " + n);
            rec.done(f, index);
            return f;
        }
    }

    /** Whether the model gives a vector, waiting up to {@link #WAKE_WAIT} for one that is being started. */
    private static boolean wake(Embeddings.Embedder model) {
        long end = System.currentTimeMillis() + WAKE_WAIT.toMillis();
        while (true) {
            float[] v = model.embed("ready");
            if (v != null && v.length > 0) return true;
            if (System.currentTimeMillis() >= end) return false;
            try { Thread.sleep(5000); } catch (InterruptedException e) { Thread.currentThread().interrupt(); return false; }
        }
    }

    // ---- where a pass stands, written beside the index for the status of any process, and what it says in the library's log ----

    /** The file beside the index that says where the vectors' pass stands, and whether the service that keeps the library has nights. */
    static Path stateFile(LibraryStore store) { return store.luceneDir().resolve("vector-pass"); }

    private static final ObjectMapper M = new ObjectMapper();

    /** The state file read and written; a missing or broken one reads as empty. */
    static final class State {
        private State() { }

        static ObjectNode read(LibraryStore store) {
            try {
                Path f = stateFile(store);
                if (!Files.exists(f)) return M.createObjectNode();
                JsonNode j = M.readTree(Files.readString(f, StandardCharsets.UTF_8));
                return j instanceof ObjectNode o ? o : M.createObjectNode();
            } catch (IOException | RuntimeException e) { return M.createObjectNode(); }
        }

        static synchronized void write(LibraryStore store, Consumer<ObjectNode> change) {
            try {
                if (givenUp(store)) return;
                ObjectNode o = read(store);
                change.accept(o);
                Files.createDirectories(store.luceneDir());
                Path tmp = stateFile(store).resolveSibling("vector-pass.tmp");
                Files.writeString(tmp, M.writeValueAsString(o), StandardCharsets.UTF_8);
                Files.move(tmp, stateFile(store), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (IOException | RuntimeException e) { /* the status says what it knows without it */ }
        }

        /** The service's start says whether it runs the night's housekeeping. */
        static void nights(LibraryStore store, boolean on) { write(store, o -> o.put("nights", on ? "on" : "off")); }

        /** Whether the library has nights: as the service that keeps it said; without that word, as the housekeeping's hour is set. */
        static boolean nights(LibraryStore store) {
            JsonNode n = read(store).path("nights");
            return n.isTextual() ? n.asText().equals("on") : Tonight.hour() >= 0;
        }
    }

    /** One pass's word to the state file (at most every few seconds while it works) and, at its end, to the library's log. */
    static final class Recorder {
        private final LibraryStore store;
        private final String modelId;
        private long lastWrite = 0;
        Recorder(LibraryStore store, String modelId) { this.store = store; this.modelId = modelId; }

        void progress(LibrarianIndex.Progress p) {
            long now = LibrarianIndex.CLOCK.millis();
            if (now - lastWrite < 5_000) return;
            lastWrite = now;
            State.write(store, o -> {
                o.put("model", modelId).put("state", "making").put("at", Instant.ofEpochMilli(LibrarianIndex.CLOCK.millis()).toString()).put("made", p.made()).put("total", p.total())
                        .put("tokens_left", p.tokensLeft()).put("seconds_per_token", p.secondsPerToken()).put("fast", p.fast()).put("blocked", false).put("why", "");
            });
        }

        /**
         * The pass's end: written down, and said in the library's log when it is worth a line: what it noted (a call refused, a model that
         * moved), why it could not go on when that stops the next pass too or the model is slow, and the end of the work. Each such line
         * once, not at every look.
         */
        void done(LibrarianIndex.Filled f, LibrarianIndex index) {
            boolean waits;
            try { waits = index.shape().vectorsWait(); } catch (IOException e) { waits = true; }
            boolean finished = !waits;
            ObjectNode before = State.read(store);
            int run = before.path("run_made").asInt(0) + f.made();
            String said = before.path("said").asText("");
            StringBuilder log = new StringBuilder(), saidNow = new StringBuilder(said);
            for (String n : f.notes()) if (!said.contains(gist(n))) { log.append(log.length() == 0 ? "" : "; ").append(n); saidNow.append('\n').append(gist(n)); }
            boolean slow = f.stopped().startsWith("the search model is slow");
            String why = f.blocked() || slow ? f.stopped() : "";
            if (!why.isEmpty() && !said.contains(gist(why))) {
                log.append(log.length() == 0 ? "" : "; ").append(why).append(slow ? (State.nights(store) ? "; its vectors are made at night, or by researchzosho refresh" : "; the night's housekeeping is off, so researchzosho refresh makes them") : "");
                saidNow.append('\n').append(gist(why));
            }
            if (finished && run > 0) log.append(log.length() == 0 ? "" : "; ").append("every report's question and sections have their vectors now (" + run + " made)");
            String line = log.toString();
            if (!line.isEmpty()) Crews.log(store, "search by meaning", line, Math.round(f.seconds() * 1000));
            State.write(store, o -> {
                o.put("model", modelId).put("state", finished ? "done" : "stopped").put("at", Instant.ofEpochMilli(LibrarianIndex.CLOCK.millis()).toString()).put("made", f.made())
                        .put("tokens_left", finished ? 0 : f.tokensLeft()).put("seconds_per_token", f.secondsPerToken()).put("blocked", f.blocked()).put("why", f.stopped())
                        .put("run_made", finished ? 0 : run).put("said", finished ? "" : saidNow.toString());
            });
        }

        /** A line as it is compared with those said before: its numbers out, so a measure that moves a little is not said again. */
        static String gist(String line) { return line.replaceAll("[0-9][0-9.,]*", "#"); }
    }

    // ---- the libraries of one machine take turns for a search model ----

    /** One library's turn with a search model; closing it ends the turn. */
    static final class Turn implements AutoCloseable {
        private final FileChannel ch; private final FileLock lock;
        Turn(FileChannel ch, FileLock lock) { this.ch = ch; this.lock = lock; }
        @Override public void close() { try { lock.release(); } catch (IOException ignored) { } try { ch.close(); } catch (IOException ignored) { } }
    }

    /** Where the turn files are: the machine's temporary folder, which its libraries share; a test sets its own. */
    static volatile Path TURNS = Path.of(System.getProperty("java.io.tmpdir"));

    /** The turn file of a search model: one per model and address. */
    static Path turnFile(String modelId) {
        return TURNS.resolve("researchzosho-vectors-" + ReportSections.hash(modelId) + ".lock");
    }

    /** This library's turn now, or null while another library of the machine has it. */
    static Turn turn(String modelId) {
        try {
            FileChannel ch = FileChannel.open(turnFile(modelId), StandardOpenOption.CREATE, StandardOpenOption.WRITE);
            FileLock l;
            try { l = ch.tryLock(); } catch (OverlappingFileLockException inThisProcess) { l = null; }
            if (l == null) { ch.close(); return null; }
            return new Turn(ch, l);
        } catch (IOException e) { return null; }
    }

    /** This library's turn, waited for until {@code untilMillis}; null when it did not come. */
    static Turn turnWaiting(String modelId, long untilMillis) {
        while (true) {
            Turn t = turn(modelId);
            if (t != null || System.currentTimeMillis() >= untilMillis) return t;
            try { Thread.sleep(10_000); } catch (InterruptedException e) { Thread.currentThread().interrupt(); return null; }
        }
    }

    // ---- what a person is told ----

    /** How the rest of the vectors follow, as a program is told it ({@code rest_follow}). */
    static final String NOW = "now", NEXT_ON = "when the search model is on", NOT_MEASURED = "not measured yet", AT_NIGHT = "at night", BY_REFRESH = "by refresh", BLOCKED = "blocked";

    /**
     * Where the change stands, for the status: the reports in the index, those still of an older form, those whose sections' vectors are
     * all made; and, with a search model set, how the rest follow ({@link #NOW} … {@link #BLOCKED}), about how many minutes they take at
     * the model's measured speed (0 when it is not known), why they wait when a pass could not make them, and whether the library has nights.
     */
    record Standing(LibrarianIndex.Shape shape, boolean model, String follow, int minutes, String why, boolean nights, int wordMinutes) {
        int withMeaning() { return Math.max(0, shape.reports() - shape.reportsWaiting()); }
        /** Whether there is anything to tell a person: a report still of an older form, a claim, summary or saved page not yet found by every form of its words, or vectors that wait. */
        boolean tells() { return shape.oldForm() > 0 || shape.othersOld() > 0 || shape.languagesOld() > 0 || model && shape.vectorsWait(); }

        /** The sentence a person reads; "" when there is nothing to tell. */
        String sentence(Chrome c) {
            if (shape.oldForm() > 0)
                return c.t("The search index is being brought up to this version while the library answers: {0} of {1} reports are searched by their question and their sections, the others as before.", c.number(shape.reports() - shape.oldForm()), c.number(shape.reports()));
            if (shape.othersOld() > 0) {   // claims, summaries and saved pages brought to every form of their words (0.8.5): what is done, how far, about how long
                String done = c.number(shape.othersDone()), all = c.number(shape.others());
                return wordMinutes <= 0
                        ? c.t("The search index is being brought up to this version while the library answers: {0} of {1} claims, summaries and saved pages are found by every form of their words (a plural, an accent), the others as before.", done, all)
                        : c.t("The search index is being brought up to this version while the library answers: {0} of {1} claims, summaries and saved pages are found by every form of their words (a plural, an accent), about {2} left; the others are found as before.", done, all, c.n(wordMinutes, "{0} minute", "{0} minutes"));
            }
            if (shape.languagesOld() > 0) {   // the entries looked at for their language (0.8.5): those in one with fields of its own are then found by its word forms
                String done = c.number(shape.languagesDone()), all = c.number(shape.languages());
                return wordMinutes <= 0
                        ? c.t("The search index is being brought up to this version while the library answers: {0} of {1} reports, claims, summaries and saved pages have been looked at for the language they are written in; one in German, French, Spanish, Italian, Portuguese or Russian is then found by every form of its words in that language.", done, all)
                        : c.t("The search index is being brought up to this version while the library answers: {0} of {1} reports, claims, summaries and saved pages have been looked at for the language they are written in, about {2} left; one in German, French, Spanish, Italian, Portuguese or Russian is then found by every form of its words in that language.", done, all, c.n(wordMinutes, "{0} minute", "{0} minutes"));
            }
            if (!tells()) return "";
            String lead = c.t("Every report is searched by its question and its sections. Search by meaning reaches the sections of {0} of {1} reports.", c.number(withMeaning()), c.number(shape.reports()));
            String took = minutes <= 0 ? "" : minutes < 120 ? c.n(minutes, "{0} minute", "{0} minutes") : c.n(Math.round(minutes / 60.0), "{0} hour", "{0} hours");
            String rest = switch (follow) {
                case NOW -> took.isEmpty() ? c.t("The rest are being made now, and searches answer meanwhile.") : c.t("The rest are being made now, about {0} left, and searches answer meanwhile.", took);
                case NEXT_ON -> c.t("The rest are made the next time the search model is on (a search starts it), and searches answer meanwhile.");
                case AT_NIGHT -> c.t("The rest are made at night, and searches answer meanwhile; `researchzosho refresh` makes them now, in about {0}.", took.isEmpty() ? "?" : took);
                case BY_REFRESH -> c.t("The search model is too slow to make the rest beside your searches, and the nightly housekeeping is off: run `researchzosho refresh` to make them now; it takes about {0}.", took.isEmpty() ? "?" : took);
                case BLOCKED -> c.t("The rest wait, because {0}.", why);
                default -> nights ? c.t("The rest are made the next time the search model is on (a search starts it) if it is fast enough, and otherwise at night; searches answer meanwhile.")
                        : c.t("The rest are made the next time the search model is on (a search starts it) if it is fast enough; if it is not, `researchzosho refresh` makes them. Searches answer meanwhile.");
            };
            return lead + " " + rest;
        }
    }

    /** Where the change stands now; null when the index cannot be read. */
    static Standing standing(LibraryStore store) { return standing(store, null); }

    /** The same for this search model; null: the one set (read only when there is something to tell). */
    static Standing standing(LibraryStore store, Embeddings.Embedder set) {
        try {
            LibrarianIndex.Shape shape = shapeNow(store);
            int wordMinutes = wordMinutes(store, shape);
            if (shape.oldForm() == 0 && !shape.vectorsWait()) return new Standing(shape, false, "", 0, "", true, wordMinutes);   // nothing to tell of the vectors: the search model's setting is not read
            Embeddings.Embedder model = set != null ? set : Embeddings.configured(false);
            if ("none".equals(model.modelId())) return new Standing(shape, false, "", 0, "", true, wordMinutes);
            LibrarianIndex index = new LibrarianIndex(store, model);
            ObjectNode st = State.read(store);
            boolean nights = State.nights(store);
            boolean ours = model.modelId().equals(st.path("model").asText(""));   // what the state says is of this model
            LibrarianIndex.Speed speed = index.speed(model.modelId());
            double spt = speed == null ? -1 : speed.secondsPerToken();
            long tokens = ours && st.has("tokens_left") && st.path("tokens_left").asLong() > 0 ? st.path("tokens_left").asLong()
                    : (long) shape.questionsWaiting() * LibrarianIndex.QUESTION_TOKENS + (long) shape.partsWaiting() * LibrarianIndex.PART_TOKENS;
            String follow, why = "";
            long said = 0;
            try { said = Instant.parse(st.path("at").asText("")).toEpochMilli(); } catch (RuntimeException e) { /* never written */ }
            if (ours && "making".equals(st.path("state").asText()) && LibrarianIndex.CLOCK.millis() - said < RUNNING_MS) {
                follow = NOW;
                if (st.path("seconds_per_token").asDouble(-1) > 0) spt = st.path("seconds_per_token").asDouble();
            } else if (ours && st.path("blocked").asBoolean(false)) { follow = BLOCKED; why = st.path("why").asText(""); }
            else if (speed == null) follow = NOT_MEASURED;
            else if (speed.fast()) follow = NEXT_ON;
            else follow = nights ? AT_NIGHT : BY_REFRESH;
            int minutes = spt > 0 && tokens > 0 ? (int) Math.max(1, Math.ceil(tokens * spt / 60.0)) : 0;
            return new Standing(shape, true, follow, minutes, why, nights, wordMinutes);
        } catch (IOException | RuntimeException e) { return null; }
    }

    /**
     * About how many minutes the conversion by words still takes, from its own pace in this process so far (0.8.5): 0 when none is under way
     * here (another process, or none yet) or it has done nothing yet to measure by.
     */
    static int wordMinutes(LibraryStore store, LibrarianIndex.Shape shape) {
        boolean words = shape.othersOld() > 0;   // the entries brought to the word fields; once they are, the look at their languages
        long[] p = words ? LibrarianIndex.converting(store) : LibrarianIndex.looking(store);
        int left = words ? shape.othersOld() : shape.languagesOld();
        if (p == null || p[1] <= 0 || left <= 0) return 0;
        long ms = LibrarianIndex.CLOCK.millis() - p[0];
        return ms <= 0 ? 0 : (int) Math.max(1, Math.ceil(left * (double) ms / p[1] / 60_000.0));
    }
}
