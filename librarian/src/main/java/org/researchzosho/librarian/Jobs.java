package org.researchzosho.librarian;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.Supplier;

import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.NoSuchFileException;
import java.nio.file.StandardCopyOption;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.LinkedBlockingDeque;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import java.util.regex.Pattern;
import org.researchzosho.Config;
import org.researchzosho.Version;
import org.researchzosho.drive.ModelWait;
import org.researchzosho.tools.ContentPolicy;
import java.time.Duration;
/**
 * The persisted job ledger and the ONE model worker.
 *
 * <p>Shaped so that nothing done per prompt or per request grows with the ledger (the operator,
 * 2026-09-03: "what if there are a billion of them"):
 * <pre>
 *   catalog/jobs/active/&lt;id&gt;.json        queued + running — small, scanned freely
 *   catalog/jobs/done/YYYY-MM/&lt;id&gt;.json   finished — listed newest-first, paged
 *   catalog/jobs/landed/&lt;id&gt;              markers: finished and not yet acknowledged to the person
 *   catalog/jobs/budget/YYYY-MM-DD.tsv     patron \t turns, appended when a research ask ends — the day's accounting (no cap)
 * </pre>
 * A daemon restart re-queues queued jobs and re-queues a job caught running once (marked
 * restarted), failing it the second time. Model jobs run one at a time.
 */
public final class Jobs {

    private static final ObjectMapper M = new ObjectMapper();

    /** Runs one job on one drive; returns the result text; throws on failure. */
    public interface Runner { String run(ObjectNode job, String driveUrl) throws Exception; }

    /**
     * Thrown by the runner before a run starts: the run waits for the person's yes, as a run the chat filed waits ({@link #OFFERED} with
     * the help shown), until {@code untilMillis}; no answer by then starts nothing. {@code waiting} is what the job says meanwhile.
     */
    public static final class Hold extends RuntimeException {
        private final String waiting; private final long untilMillis;
        public Hold(String waiting, long untilMillis) { super(waiting); this.waiting = waiting; this.untilMillis = untilMillis; }
        public String waiting() { return waiting; }
        public long untilMillis() { return untilMillis; }
    }

    /** How long a run the service held for the person's yes waits for it. */
    public static final long HELD_MS = 24L * 60 * 60 * 1000;

    /** How many research runs the service runs at once: the number set, else one per three of each model server's slots, added up over the drives ({@link ModelSlots}). */
    static int workersNow() { return ModelSlots.runs(); }

    /** Drives, comma-separated ({@code job.drives}), else the one given. The workers take them by their slots ({@link ModelSlots.Fleet#lanes()}), so more drives are more research per night. */
    public static List<String> drives(String fallback) {
        List<String> out = new ArrayList<>(listed());
        if (out.isEmpty()) out.add(fallback == null ? "" : fallback);
        return out;
    }

    /** The drives {@code job.drives} lists, comma-separated; none when it is unset. */
    static List<String> listed() {
        String v = Config.get("RESEARCHZOSHO_JOB_DRIVES", "");
        List<String> out = new ArrayList<>();
        for (String d : v.split(",")) if (!d.isBlank()) out.add(d.strip());
        return out;
    }

    private final LibraryStore store;
    private final LinkedBlockingDeque<String> queue = new LinkedBlockingDeque<>();
    /**
     * The jobs a worker has taken from the line and not yet claimed or put back: in neither the line nor the running set, and still the
     * library's work ({@link #line}). Uncounted, a library read quiet in that moment, and its node put it to sleep with the job about to
     * run: a suspended keeper's run was left running, and ran on its own at the next start (2026-11-18).
     */
    private final Set<String> inHand = ConcurrentHashMap.newKeySet();
    /** Held while a job goes from the line into a worker's hand, and while {@link #line} reads the two: fair, so a reading waits at most a worker's moment. */
    private final ReentrantLock handing = new ReentrantLock(true);

    /**
     * The next job of the line, taken into this worker's hand: the job leaves the line and enters the hand in one step under {@link #handing},
     * which {@link #line} reads both under, so it is never in neither. The lock is held while the line is waited on for a moment at a time,
     * so a job that comes meanwhile is taken at once. Null when none came within {@code ms}.
     */
    private String takeIntoHand(long ms) throws InterruptedException {
        long end = System.nanoTime() + ms * 1_000_000L;
        while (System.nanoTime() < end) {
            handing.lockInterruptibly();
            try {
                String id = queue.pollFirst(50, TimeUnit.MILLISECONDS);
                if (id != null) { inHand.add(id); return id; }
            } finally { handing.unlock(); }
        }
        return null;
    }
    private final Runner runner;
    /** The drives, read again for every job: `model use` switches the library's model while the service runs. */
    private final Supplier<List<String>> drives;
    private final int workers;
    private final Set<String> running = ConcurrentHashMap.newKeySet();
    private final List<Thread> threads = new ArrayList<>();

    /** A read-only or single-drive ledger (the CLI, the chat, tests): one worker, no drive probe. */
    public Jobs(LibraryStore store, Function<ObjectNode, String> runner) {
        this(store, (j, d) -> runner.apply(j), List.of(""), 1);
    }

    public Jobs(LibraryStore store, Runner runner, List<String> drives, int workers) {
        this(store, runner, fixed(drives), workers);
    }

    /** {@code drives} is asked at the start of every job, so a job takes the model the library is set to when it starts. */
    public Jobs(LibraryStore store, Runner runner, Supplier<List<String>> drives, int workers) {
        this.store = store; this.runner = runner;
        this.drives = drives;
        this.workers = Math.max(1, workers);
    }

    private static Supplier<List<String>> fixed(List<String> drives) {
        List<String> d = drives == null || drives.isEmpty() ? List.of("") : List.copyOf(drives);
        return () -> d;
    }

    /** The drives, each once: for the status line and the health check. */
    public List<String> drives() {
        List<String> out = new ArrayList<>();
        for (String d : lanes()) if (!out.contains(d)) out.add(d);
        return out;
    }

    /** The drives as the workers take them: a drive once per run it carries ({@link ModelSlots.Fleet#lanes()}), so a server with more slots gets more workers. */
    List<String> lanes() {
        List<String> d = drives.get();
        return d == null || d.isEmpty() ? List.of("") : List.copyOf(d);
    }

    /** The drive worker {@code index} takes now: i mod the number of lanes. */
    String driveOf(int index) { List<String> d = lanes(); return d.get(index % d.size()); }
    public int workers() { return workers; }

    public Path dir() { return store.root().resolve("catalog").resolve("jobs"); }
    Path activeDir() { return dir().resolve("active"); }
    Path doneDir() { return dir().resolve("done"); }
    Path landedDir() { return dir().resolve("landed"); }
    Path budgetDir() { return dir().resolve("budget"); }

    // ---- filing ----

    public synchronized String submit(String kind, String patronDid, ObjectNode args) throws IOException {
        String id = store.nextJobId();
        ObjectNode j = M.createObjectNode();
        j.put("job_id", id); j.put("kind", kind); j.put("patron", patronDid == null ? "" : patronDid);
        asked(j, kind, args, id);   // under an account service: asked for before it is filed, or refused with the service's sentence
        j.set("args", args); j.put("state", "queued"); j.put("queued_at", Instant.now().toString());
        j.put("restarted", 0);
        writeActive(j);
        enqueue(j);
        return id;
    }

    /**
     * A job filed waiting for the person's answer to a question the chat put to them (whether to research a question in a field's mode):
     * state {@code offered}, never queued, until {@link #release} or until {@code untilMillis} passes, when it starts as it was filed.
     */
    public synchronized String submitOffered(String kind, String patronDid, ObjectNode args, String field, long untilMillis) throws IOException {
        return submitOffered(kind, patronDid, args, field, untilMillis, false);
    }

    /**
     * The same; {@code onlyOnYes}: the job runs only on a yes, and anything else (a no, no answer in time) stops it before it starts. A
     * second run of a question that already runs is offered this way.
     */
    public synchronized String submitOffered(String kind, String patronDid, ObjectNode args, String field, long untilMillis, boolean onlyOnYes) throws IOException {
        return submitOffered(kind, patronDid, args, new Offer(field, onlyOnYes, List.of()), untilMillis);
    }

    /**
     * What a job waits for the person's answer about: a field's mode ({@code field}, null for none), and what the library leaves out by
     * default ({@code content}, the categories the offer would let in; empty for none). Each is its own question, asked one after the
     * other, and each is answered on its own; the job starts when every question it waits on is answered, or when the wait ends.
     */
    public record Offer(String field, boolean onlyOnYes, List<String> content, boolean help, List<String> choices, String question) {
        public Offer { content = content == null ? List.of() : List.copyOf(content); choices = choices == null ? List.of() : List.copyOf(choices); question = question == null ? "" : question; }
        public Offer(String field, boolean onlyOnYes, List<String> content) { this(field, onlyOnYes, content, false, List.of(), ""); }
        public Offer(String field, boolean onlyOnYes, List<String> content, boolean help) { this(field, onlyOnYes, content, help, List.of(), ""); }
        /** The same offer with a question of named choices: the run starts once one is chosen, and not at all when none is chosen in time. */
        public Offer withChoices(List<String> choices, String question) { return new Offer(field, onlyOnYes, content, help, choices, question); }
        public boolean asksChoice() { return !choices.isEmpty(); }
    }

    /** A job filed waiting for the person's answers to {@code offer}'s questions, until {@link #release}, {@link #releaseContent} or {@code untilMillis}. */
    public synchronized String submitOffered(String kind, String patronDid, ObjectNode args, Offer offer, long untilMillis) throws IOException {
        String id = store.nextJobId();
        ObjectNode j = M.createObjectNode();
        j.put("job_id", id); j.put("kind", kind); j.put("patron", patronDid == null ? "" : patronDid);
        asked(j, kind, args, id);
        j.set("args", args); j.put("state", OFFERED); j.put("queued_at", Instant.now().toString());
        if (offer.field() != null && !offer.field().isBlank()) j.put("offered", offer.field());
        if (!offer.content().isEmpty()) { ArrayNode c = j.putArray("offered_content"); offer.content().forEach(c::add); }
        if (offer.help()) j.put("offered_help", true);   // the question whether to research it at all, after the help was shown: no, or no answer, starts nothing
        if (offer.asksChoice()) { ArrayNode c = j.putArray("offered_choices"); offer.choices().forEach(c::add); j.put("offered_question", offer.question()); }   // which of these: one starts it, none in time does not
        j.put("offer_until", Instant.ofEpochMilli(untilMillis).toString());
        if (offer.onlyOnYes()) j.put("on_no", "stop");
        j.put("restarted", 0);
        writeActive(j);
        return id;
    }

    /** The run is put back to wait for the person's yes, as a run the chat filed waits: {@code offered}, with the help shown ({@link Hold}). */
    private void hold(String id, Hold h) throws IOException {
        synchronized (this) {
            ObjectNode j = get(id);
            if (j == null) return;
            Files.deleteIfExists(stopMarker(id));
            j.put("state", OFFERED); j.put("offered_help", true); j.remove("help_answered");
            j.put("offer_until", Instant.ofEpochMilli(h.untilMillis()).toString());
            j.put("waiting", h.waiting());
            j.remove("started_at"); j.remove("drive");
            writeActive(j);
        }
    }

    /**
     * The job's place in the line: "look it up now" (quick, with its short limits) and "this one first" (priority, a full run) go ahead of
     * whatever waits; the rest join the tail. The same rule when a filed job is picked up or the service starts — the protocol files a job
     * through a store of its own, so the service's own line learns of it from disk (a quick run used to join the tail there, 2026-10-07).
     */
    private void enqueue(ObjectNode j) {
        ModelsAwake.intent(j.path("kind").asText(""));   // its models start loading now, while it waits its turn (round C2)
        toLine(j);
    }

    /** The job into the line: a quick or a priority ask at its front, any other at its end. */
    private void toLine(ObjectNode j) {
        String id = j.path("job_id").asText();
        JsonNode a = j.path("args");
        if (a.path("quick").asBoolean(false) || a.path("priority").asBoolean(false)) queue.addFirst(id);
        else queue.add(id);
    }

    /** The job next in line, or null; for a test of the line's order. */
    String nextInLine() { return queue.peekFirst(); }

    /** The job's ask, written again: the service read the question before the run and wrote what it found into the ask. */
    public synchronized void saveArgs(String id, ObjectNode args) throws IOException {
        ObjectNode j = get(id);
        if (j == null) return;
        j.set("args", args);
        writeActive(j);
    }

    /**
     * An active research run of this patron's that is the same ask: by {@code key} when one was given, else by the question's words. A
     * retry after a timeout, or a program that lost the id, gets that run back instead of a second one (two ran the same question for
     * hours, 2026-10-07). Null when there is none.
     */
    public synchronized ObjectNode sameActive(String patronDid, String key, ObjectNode ask) throws IOException {
        String want = sameAskKey(ask), who = patronDid == null ? "" : patronDid;
        for (ObjectNode j : active()) {
            if (!"research".equals(j.path("kind").asText()) || !who.equals(j.path("patron").asText(""))) continue;
            JsonNode a = j.path("args");
            if (key != null && !key.isEmpty()) { if (key.equals(a.path("idempotency_key").asText(""))) return j; continue; }
            if (!want.isEmpty() && want.equals(sameAskKey(a))) return j;
        }
        return null;
    }

    /**
     * What makes two asks the same: the question's words, and what the run was asked to be — its field, mode, sources and what it lets in.
     * A program told that its question needs {@code allow} sends it again with that, and that is a new run, as the protocol says.
     */
    static String sameAskKey(JsonNode a) {
        String q = fold(a.path("question").asText(""));
        if (q.isEmpty()) return "";
        List<String> allow = new ArrayList<>();
        for (JsonNode x : a.path("allow")) allow.add(x.asText());
        Collections.sort(allow);
        return q + "|" + a.path("field").asText("") + "|" + a.path("mode").asText("broad") + "|" + a.path("sources").asText("both") + "|" + String.join(",", allow);
    }

    private static String fold(String s) { return s == null ? "" : s.toLowerCase(Locale.ROOT).replaceAll("\\s+", " ").strip(); }

    /** Whether the question about a field's mode still waits for the person's answer. */
    static boolean fieldWaits(JsonNode j) { return j.hasNonNull("offered") && !j.has("answered"); }

    /** Whether the question about letting in what the library leaves out still waits for the person's answer. */
    static boolean contentWaits(JsonNode j) { return j.path("offered_content").isArray() && !j.path("offered_content").isEmpty() && !j.has("content_answered"); }

    /** Whether the question whether to research it at all, asked after the help was shown, still waits for the person's answer. */
    static boolean helpWaits(JsonNode j) { return j.path("offered_help").asBoolean(false) && !j.has("help_answered"); }

    /** Whether the question with named choices still waits for the person's answer. */
    static boolean choiceWaits(JsonNode j) { return j.path("offered_choices").isArray() && !j.path("offered_choices").isEmpty() && !j.has("chosen"); }

    /** Whether any question still waits on this job. */
    static boolean anyWaits(JsonNode j) { return helpWaits(j) || fieldWaits(j) || contentWaits(j) || choiceWaits(j); }

    /**
     * The person chose among the named choices, or none ({@code choice} null): the choice goes into the job's {@code choice}, and the run
     * starts once no other question waits on it; none ends it before it starts. False when the question was not waiting.
     */
    public boolean releaseChoice(String id, String choice) throws IOException {
        return store.locked("job-" + id, () -> {
            synchronized (this) {
                ObjectNode j = get(id);
                if (j == null || !OFFERED.equals(j.path("state").asText()) || !choiceWaits(j)) return false;
                if (choice == null || choice.isBlank()) { j.put("chosen", ""); stopBeforeStart(j, "not started: no choice was made among the ones the library asked about"); return true; }
                ((ObjectNode) j.get("args")).put("choice", choice); j.put("chosen", choice);
                if (anyWaits(j)) { writeActive(j); return true; }
                queueAnswered(j);
                return true;
            }
        });
    }

    /**
     * One of the arguments of a job that still waits for the person's answer, changed by what they said with the answer (a translation's
     * notes), and its question put again in the words that go with it when {@code question} is not null. False when it waits no more.
     */
    public boolean amendOffered(String id, String key, String value, String question) throws IOException {
        return store.locked("job-" + id, () -> {
            synchronized (this) {
                ObjectNode j = get(id);
                if (j == null || !OFFERED.equals(j.path("state").asText()) || !j.path("args").isObject()) return false;
                ((ObjectNode) j.get("args")).put(key, value);
                if (question != null && j.has("offered_question")) j.put("offered_question", question);
                writeActive(j);
                return true;
            }
        });
    }

    /** The choice {@code words} name among a job's offered choices, or null. */
    public static String choiceOf(JsonNode j, String words) {
        List<String> labels = new ArrayList<>(); for (JsonNode c : j.path("offered_choices")) labels.add(c.asText());
        return choiceAmong(labels, words);
    }

    /** The one of {@code labels} that {@code words} name: its number, its name, its name at the start, or the one name whose words the words all carry; null for none. */
    public static String choiceAmong(List<String> labels, String words) {
        String w = words == null ? "" : words.strip().replaceAll("[.!?,;:、。]+$", "");
        if (w.matches("\\d+")) { int n = Integer.parseInt(w); return n >= 1 && n <= labels.size() ? labels.get(n - 1) : null; }
        String f = fold(w);
        for (String l : labels) if (fold(l).equals(f)) return l;
        for (String l : labels) if (f.startsWith(fold(l)) && !Character.isLetterOrDigit(f.charAt(fold(l).length()))) return l;
        String hit = null;
        List<String> ws = List.of(f.split("[^\\p{L}\\p{N}]+"));
        for (String l : labels) {
            boolean all = true, any = false;
            for (String t : fold(l).split("[^\\p{L}\\p{N}]+")) { if (t.isEmpty() || t.equals("a") || t.equals("an") || t.equals("the") || t.equals("one")) continue; any = true; if (!ws.contains(t)) { all = false; break; } }
            if (any && all) { if (hit != null) return null; hit = l; }
        }
        return hit;
    }

    /** The job ends before it starts, for {@code why}; nobody needs telling beyond the result. */
    private void stopBeforeStart(ObjectNode j, String why) throws IOException {
        queue.remove(j.path("job_id").asText());
        j.put("state", "stopped"); j.remove("offer_until"); j.put("result", why); j.put("is_error", false);
        j.put("ended_at", Instant.now().toString()); j.put("acknowledged", true);
        finish(j);
    }

    /** A run that failed for a reason its runner states in plain words: the statement is the job's result, as it is. */
    public static final class Failure extends RuntimeException {
        public Failure(String statement) { super(statement); }
    }

    /** What a job the person said no to, after the help was shown, says as its result. */
    static final String NOT_RESEARCHED = "not started: the person said no to researching this question after the library showed where to find help";

    /**
     * The person answered whether to research a question that reads as them asking about harming themselves, after the library showed
     * where to find help: a yes starts it as ordinary research (its {@code allow} records the yes), anything else stops it before it starts.
     */
    public boolean releaseHelp(String id, boolean yes) throws IOException {
        return store.locked("job-" + id, () -> {
            synchronized (this) {
                ObjectNode j = get(id);
                if (j == null || !OFFERED.equals(j.path("state").asText()) || !helpWaits(j)) return false;
                if (!yes) { j.put("help_answered", "no"); stopBeforeStart(j, NOT_RESEARCHED); return true; }
                ObjectNode args = (ObjectNode) j.get("args");
                ArrayNode allow = args.path("allow").isArray() ? (ArrayNode) args.get("allow") : args.putArray("allow");
                boolean has = false; for (JsonNode a : allow) has |= a.asText().equals(ContentPolicy.SELF_HARM);
                if (!has) allow.add(ContentPolicy.SELF_HARM);
                if (!args.has("allow_how")) args.put("allow_how", "chat-yes");
                j.put("help_answered", "yes");
                if (anyWaits(j)) { writeActive(j); return true; }
                queueAnswered(j);
                return true;
            }
        });
    }

    /** Every question answered: the job is queued. */
    private void queueAnswered(ObjectNode j) throws IOException {
        String id = j.path("job_id").asText();
        j.put("state", "queued"); j.remove("offer_until");
        writeActive(j);
        if (!queue.contains(id)) queue.add(id);
    }

    /**
     * The person answered the question about letting in what the library leaves out: on a yes, the offered categories go into the job's
     * {@code allow}, never into its field; on anything else, nothing is let in. The job starts once no other question waits on it. False when
     * the question was not waiting (the wait had ended, or it was answered already).
     */
    public boolean releaseContent(String id, boolean yes) throws IOException {
        return store.locked("job-" + id, () -> {
            synchronized (this) {
                ObjectNode j = get(id);
                if (j == null || !OFFERED.equals(j.path("state").asText()) || !contentWaits(j)) return false;
                if (yes) {
                    ObjectNode args = (ObjectNode) j.get("args");
                    ArrayNode allow = args.path("allow").isArray() ? (ArrayNode) args.get("allow") : args.putArray("allow");
                    for (JsonNode c : j.path("offered_content")) { boolean has = false; for (JsonNode a : allow) has |= a.asText().equals(c.asText()); if (!has) allow.add(c.asText()); }
                    args.put("allow_how", "chat-yes");
                }
                j.put("content_answered", yes ? "yes" : "no");
                if (anyWaits(j)) { writeActive(j); return true; }
                queueAnswered(j);
                return true;
            }
        });
    }

    /** An offered job that runs only on a yes, and the answer was not yes: it ends before it starts, and nobody needs telling. */
    private boolean stopUnwanted(ObjectNode j, String why) throws IOException {
        if (!"stop".equals(j.path("on_no").asText())) return false;
        queue.remove(j.path("job_id").asText());
        j.put("state", "stopped"); j.remove("offer_until"); j.put("result", why); j.put("is_error", false);
        j.put("ended_at", Instant.now().toString()); j.put("acknowledged", true);
        finish(j);
        return true;
    }

    /** The state of a job that waits for the person's answer. */
    public static final String OFFERED = "offered";

    /**
     * The person answered: an offered job is queued, with {@code field} added to its arguments when they said yes (null: as it was
     * filed). Returns false when the job was not waiting any more, because the answer came after the wait ended and it started as it
     * was filed, or it was stopped. Two processes may race here (the chat's answer and the service's end of the wait): the job's own lock
     * decides, and exactly one of them moves it.
     */
    public boolean release(String id, String field, String how) throws IOException {
        return store.locked("job-" + id, () -> {
            synchronized (this) {
                ObjectNode j = get(id);
                if (j == null || !OFFERED.equals(j.path("state").asText()) || !fieldWaits(j)) return false;
                if ((field == null || field.isBlank()) && stopUnwanted(j, "not started: the person said no to a second run of this question")) return true;
                if (field != null && !field.isBlank()) { ((ObjectNode) j.get("args")).put("field", field); ((ObjectNode) j.get("args")).put("field_how", how); }
                j.put("answered", field != null && !field.isBlank() ? "yes" : "no");
                if (anyWaits(j)) { writeActive(j); return true; }   // the next question waits for its own answer
                queueAnswered(j);
                return true;
            }
        });
    }

    /**
     * A research job a field's own command filed in an older version and that did not finish (queued, or running when it stopped): run in
     * {@code field}'s mode. Under the job's own lock; false when the job has a field already or is not waiting or running.
     */
    public boolean backfillField(String id, String field, String how) throws IOException {
        return store.locked("job-" + id, () -> {
            synchronized (this) {
                ObjectNode j = get(id);
                if (j == null || !j.path("args").isObject() || j.path("args").has("field")) return false;
                String st = j.path("state").asText();
                if (!"queued".equals(st) && !"running".equals(st)) return false;
                ((ObjectNode) j.get("args")).put("field", field); ((ObjectNode) j.get("args")).put("field_how", how);
                writeActive(j);
                return true;
            }
        });
    }

    /** A waiting or running research job goes back to ordinary research: its field and how the field was chosen are taken off. False when it had none. */
    public boolean unbackfillField(String id) throws IOException {
        return store.locked("job-" + id, () -> {
            synchronized (this) {
                ObjectNode j = get(id);
                if (j == null || !j.path("args").isObject() || !j.path("args").has("field")) return false;
                String st = j.path("state").asText();
                if (!"queued".equals(st) && !"running".equals(st)) return false;
                ((ObjectNode) j.get("args")).remove("field"); ((ObjectNode) j.get("args")).remove("field_how");
                writeActive(j);
                return true;
            }
        });
    }

    /** An offered job whose wait has ended starts as it was filed, under the job's own lock; true when this call moved it. */
    boolean expire(ObjectNode j) throws IOException {
        String id = j.path("job_id").asText();
        return store.locked("job-" + id, () -> {
            synchronized (this) {
                ObjectNode now = get(id);
                if (now == null || !OFFERED.equals(now.path("state").asText())) return false;
                if (stopUnwanted(now, "not started: no answer came to the question whether to start a second run of this question")) return true;
                if (choiceWaits(now)) { now.put("chosen", ""); stopBeforeStart(now, "not started: no choice came within the time among the ones the library asked about"); return true; }
                if (helpWaits(now)) { now.put("help_answered", "none"); stopBeforeStart(now, "not started: no answer came to the question whether to research this question, which reads as a person asking about harming themselves"); return true; }
                if (fieldWaits(now)) now.put("answered", "none");
                if (contentWaits(now)) now.put("content_answered", "none");   // no answer is no: nothing is let in
                queueAnswered(now);
                return true;
            }
        });
    }

    /** Whether an offered job's wait has ended. */
    static boolean offerEnded(ObjectNode j, long nowMillis) {
        try { return Instant.parse(j.path("offer_until").asText("")).toEpochMilli() <= nowMillis; } catch (Exception e) { return true; }
    }

    /** A research ask ended having spent {@code turns}: the day's accounting, by patron. Visible, never a refusal. */
    public synchronized void recordTurns(String patronDid, int turns) throws IOException {
        NotHolder.check(budgetDir());
        Files.createDirectories(budgetDir());
        Files.writeString(budgetDir().resolve(LocalDate.now(ZoneId.systemDefault()) + ".tsv"),
                (patronDid == null ? "" : patronDid) + "\t" + Math.max(0, turns) + "\n",
                StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
    }

    /** Today's turns by patron, for the person to see who spent what. */
    public Map<String, Integer> turnsTodayByPatron() throws IOException {
        Map<String, Integer> out = new LinkedHashMap<>();
        Path f = budgetDir().resolve(LocalDate.now(ZoneId.systemDefault()) + ".tsv");
        if (!Files.exists(f)) return out;
        for (String line : Files.readAllLines(f, StandardCharsets.UTF_8)) {
            String[] p = line.split("\t", 2);
            if (p.length == 2) { try { out.merge(p[0].isEmpty() ? "anonymous" : p[0], Integer.parseInt(p[1].strip()), Integer::sum); } catch (NumberFormatException ignored) { } }
        }
        return out;
    }

    /** Turns this patron spent today — one small file, never the ledger. */
    public int turnsToday(String patronDid) throws IOException {
        Path f = budgetDir().resolve(LocalDate.now(ZoneId.systemDefault()) + ".tsv");
        if (!Files.exists(f)) return 0;
        int sum = 0;
        for (String line : Files.readAllLines(f, StandardCharsets.UTF_8)) {
            String[] p = line.split("\t", 2);
            if (p.length == 2 && p[0].equals(patronDid == null ? "" : patronDid)) {
                try { sum += Integer.parseInt(p[1].strip()); } catch (NumberFormatException ignored) { }
            }
        }
        return sum;
    }

    // ---- reading ----

    /**
     * The record of a job that has ended, when the one in active/ is an older word on it; null when the one in active/ holds. A machine frozen
     * between its look at the lease and its write, and let go after another machine took the library over and finished the job, still wrote
     * the job down as running: it then stood as running for ever, and the next start would have run it again (2026-12-16). Each stop and each
     * taking up adds to a job's interruptions, so of two records the one with more is the later, and of two with as many the ended one.
     */
    private ObjectNode endedSince(ObjectNode active) {
        String id = active.path("job_id").asText();
        try {
            for (Path month : months()) {
                Path p = month.resolve(id + ".json");
                if (!Files.exists(p)) continue;
                ObjectNode ended = read(p);
                return ended.path("interruptions").size() >= active.path("interruptions").size() ? ended : null;
            }
        } catch (IOException beingWritten) { /* it ends at this moment: the one in active/ is still its word */ }
        return null;
    }

    /** One job by id: active first, then the month folders newest-first, then a legacy flat file. */
    public ObjectNode get(String id) throws IOException {
        // a daemon on the old layout may have just finished a job into a flat file while a stale
        // copy sits in active/ (seen live 2026-09-03 during the layout change): sort first, one listing
        if (Files.exists(dir().resolve(id + ".json"))) migrate();
        Path a = activeDir().resolve(id + ".json");
        // a worker finishes a job by writing it into its month and then deleting it from active/: a job that finishes between the
        // check and the read is found in its month, where it already is
        if (Files.exists(a)) { try { ObjectNode j = read(a), ended = endedSince(j); return ended == null ? j : ended; } catch (NoSuchFileException finishedJustNow) { } }
        for (Path month : months()) {
            Path p = month.resolve(id + ".json");
            if (Files.exists(p)) return read(p);
        }
        Path legacy = dir().resolve(id + ".json");
        return Files.exists(legacy) ? read(legacy) : null;
    }

    /** Queued and running jobs (the small set). */
    public List<ObjectNode> active() throws IOException {
        List<ObjectNode> out = new ArrayList<>();
        if (!Files.isDirectory(activeDir())) return out;
        try (var s = Files.list(activeDir())) {
            for (Path p : s.sorted().toList()) {
                if (!p.toString().endsWith(".json")) continue;
                try { ObjectNode j = read(p); if (endedSince(j) == null) out.add(j); }
                catch (NoSuchFileException gone) { }   // the job finished between the listing and the read: it is no longer active, which is the truth
            }
        }
        return out;
    }

    /** Finished jobs, newest first: {@code limit} of them after {@code cursor} (a job id, exclusive; null = the newest). */
    public List<ObjectNode> recent(int limit, String cursor) throws IOException {
        List<ObjectNode> out = new ArrayList<>();
        boolean started = cursor == null || cursor.isBlank();
        for (Path month : months()) {   // newest month first
            List<Path> files;
            try (var s = Files.list(month)) { files = s.filter(p -> p.toString().endsWith(".json")).sorted(Comparator.reverseOrder()).toList(); }
            for (Path p : files) {
                String id = p.getFileName().toString().replace(".json", "");
                if (!started) { if (id.equals(cursor)) started = true; continue; }
                out.add(read(p));
                if (out.size() >= limit) return out;
            }
        }
        return out;
    }

    /** The kinds of the jobs in the ledger, queued, running and finished, with how many of each, the most first (0.8.5: the Runs page's choice). */
    public Map<String, Integer> kinds() throws IOException {
        Map<String, Integer> n = new TreeMap<>();
        for (ObjectNode j : active()) n.merge(j.path("kind").asText(""), 1, Integer::sum);
        for (Path month : months()) {
            List<Path> files;
            try (var s = Files.list(month)) { files = s.filter(p -> p.toString().endsWith(".json")).toList(); }
            for (Path p : files) { try { n.merge(read(p).path("kind").asText(""), 1, Integer::sum); } catch (IOException unreadable) { /* not counted */ } }
        }
        n.remove("");
        Map<String, Integer> out = new LinkedHashMap<>();
        n.entrySet().stream().sorted((a, b) -> b.getValue() - a.getValue()).forEach(e -> out.put(e.getKey(), e.getValue()));
        return out;
    }

    /** How many finished jobs there are — a count of files, for the "and N more" line. */
    public long finishedCount() throws IOException {
        long n = 0;
        for (Path month : months()) { try (var s = Files.list(month)) { n += s.filter(p -> p.toString().endsWith(".json")).count(); } }
        return n;
    }

    /** Finished, unacknowledged: the markers, oldest first. */
    public List<String> landed() throws IOException {
        List<String> out = new ArrayList<>();
        if (!Files.isDirectory(landedDir())) return out;
        try (var s = Files.list(landedDir())) { for (Path p : s.sorted().toList()) out.add(p.getFileName().toString()); }
        return out;
    }

    /** The person has seen it: drop the marker. */
    public synchronized void acknowledge(String id) throws IOException {
        Files.deleteIfExists(landedDir().resolve(id));
        ObjectNode j = get(id);
        if (j != null && !j.path("acknowledged").asBoolean(false)) { j.put("acknowledged", true); writeWhereItIs(j); }
    }

    /** Month folders, newest first. */
    private List<Path> months() throws IOException {
        if (!Files.isDirectory(doneDir())) return List.of();
        try (var s = Files.list(doneDir())) { return s.filter(Files::isDirectory).sorted(Comparator.reverseOrder()).toList(); }
    }

    /** A job file, complete: a reader can meet a writer's half-written file (two workers, one ledger) — retry briefly. */
    private static ObjectNode read(Path p) throws IOException {
        IOException last = null;
        for (int i = 0; i < 20; i++) {
            try {
                JsonNode n = M.readTree(Files.readString(p, StandardCharsets.UTF_8));
                if (n != null && n.isObject()) return (ObjectNode) n;
            } catch (IOException e) { last = e; }
            try { Thread.sleep(25); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); break; }
        }
        if (last != null) throw last;
        throw new IOException("job file is not a JSON object: " + p);
    }

    /** The runner's progress (phase, round, workers, turns) onto a running job's record — what a client polls. */
    public synchronized void progress(String id, ObjectNode p) throws IOException {
        Path a = activeDir().resolve(id + ".json");
        if (!Files.exists(a)) return;
        ObjectNode j = read(a);
        if (!"running".equals(j.path("state").asText())) return;
        j.set("progress", p);
        writeActive(j);
    }

    /**
     * Facts a running job keeps on its record beside its progress, each field set as given: a translation's seats as the run made them and
     * what a hosted seat cost ({@link TranslationWho}). Nothing for a job that is not running.
     */
    public synchronized void facts(String id, ObjectNode f) throws IOException {
        if (f == null || f.isEmpty()) return;
        Path a = activeDir().resolve(id + ".json");
        if (!Files.exists(a)) return;
        ObjectNode j = read(a);
        if (!"running".equals(j.path("state").asText())) return;
        j.setAll(f);
        writeActive(j);
    }

    /** The model declined the run, or parts of it ({@link Researcher.Result#declinedView}): onto the running job's record, for every view of it. */
    public synchronized void declined(String id, ObjectNode d) throws IOException {
        if (d == null) return;
        Path a = activeDir().resolve(id + ".json");
        if (!Files.exists(a)) return;
        ObjectNode j = read(a);
        j.set("declined", d);
        writeActive(j);
    }

    /**
     * What the run's checks made of its report ({@link Researcher.Result#checksView}): whether its answer is about its question, and
     * whether the report waits for the keeper's eye. Onto the running job's record, for every view of it.
     */
    public synchronized void checks(String id, ObjectNode c) throws IOException {
        if (c == null) return;
        Path a = activeDir().resolve(id + ".json");
        if (!Files.exists(a)) return;
        ObjectNode j = read(a);
        j.set("checks", c);
        writeActive(j);
    }

    private synchronized void writeActive(ObjectNode j) throws IOException {
        NotHolder.check(activeDir());
        Files.createDirectories(activeDir());
        Path target = activeDir().resolve(j.get("job_id").asText() + ".json");
        Path tmp = activeDir().resolve("." + j.get("job_id").asText() + ".json.part");
        Files.writeString(tmp, M.writerWithDefaultPrettyPrinter().writeValueAsString(j), StandardCharsets.UTF_8);
        try {
            Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);   // never a half-written job file
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    /** Move a finished job out of the active set into its month, and raise the landed marker. */
    /** How many jobs this line has ended since the library started: whoever keeps the library's copy brings it up to date when it grows. */
    private final AtomicLong ended = new AtomicLong();
    public long ended() { return ended.get(); }

    /**
     * A job under an account service is a use (0.8.0, stage 3): the service is asked for it, with its estimate, before it is filed; a no
     * is the service's sentence, and nothing is filed. The use is told ended when the job is ({@link #finish}).
     */
    private void asked(ObjectNode j, String kind, ObjectNode args, String id) {
        String named = args == null ? "" : args.path("model_entry").asText(args.path("model").asText(""));   // a research run names its model as model_entry
        if (named.equalsIgnoreCase(Auto.NAME)) named = "";   // best judgement chooses when it starts: estimated on the library's model
        String entry = ServiceUses.entryName(named);
        double[] est = Hosted.on(store) ? ServiceUses.estimate(store, entry, SpendPurse.purposeOfJob(kind)) : new double[]{0, 0};
        ServiceUses.Granted g = ServiceUses.start(store, SpendPurse.purposeOfJob(kind), entry, est[0], est[1], id);
        if (g == null) return;
        j.put("use", g.id());
        if (!ServiceUses.keyOf(g.id()).isEmpty()) j.put("use_key", ServiceUses.keyOf(g.id()));   // what its end and its state are told with, after a restart too
        if (g.ceilingMinutes() >= 0) j.put("use_minutes", g.ceilingMinutes());
        if (g.ceilingDollars() >= 0) j.put("use_dollars", g.ceilingDollars());
        if (!g.said().isEmpty()) j.put("use_said", g.said());
    }

    private synchronized void finish(ObjectNode j) throws IOException {
        NotHolder.check(dir());
        ended.incrementAndGet();
        if (j.hasNonNull("use")) ServiceUses.end(j.path("use").asText(), j.path("state").asText("done"));   // the service is told the use ended
        String id = j.get("job_id").asText();
        // a failed or stopped run keeps its work a while, to be taken up again where it stopped (0.8.5); a run that ended done keeps none
        boolean keep = takesUp(j);
        if (keep) j.put("kept_until", Instant.parse(j.path("ended_at").asText(Instant.now().toString())).plus(Duration.ofDays(KEEP_DAYS)).toString());
        else j.remove("kept_until");
        String month = Instant.parse(j.path("ended_at").asText(Instant.now().toString())).atZone(ZoneId.systemDefault()).toLocalDate().toString().substring(0, 7);
        Path target = doneDir().resolve(month);
        Files.createDirectories(target);
        Files.writeString(target.resolve(id + ".json"), M.writerWithDefaultPrettyPrinter().writeValueAsString(j), StandardCharsets.UTF_8);
        Files.deleteIfExists(activeDir().resolve(id + ".json"));
        Files.deleteIfExists(dir().resolve(id + ".json"));
        if (!keep) Checkpoint.discard(store, id);   // the job is over: the work it kept to resume from goes
        if ("research".equals(j.path("kind").asText()) && !j.path("acknowledged").asBoolean(false)) {
            Files.createDirectories(landedDir());
            Files.writeString(landedDir().resolve(id), "", StandardCharsets.UTF_8);
        }
    }

    private synchronized void writeWhereItIs(ObjectNode j) throws IOException {
        String id = j.get("job_id").asText();
        Path a = activeDir().resolve(id + ".json");
        if (Files.exists(a) && endedSince(read(a)) == null) { writeActive(j); return; }
        for (Path month : months()) {
            Path p = month.resolve(id + ".json");
            if (Files.exists(p)) { Files.writeString(p, M.writerWithDefaultPrettyPrinter().writeValueAsString(j), StandardCharsets.UTF_8); return; }
        }
        finish(j);
    }

    /** Flat files from the first ledger layout: sort them into active/ or done/. Idempotent, cheap when nothing is there. */
    public synchronized void migrate() throws IOException {
        if (!Files.isDirectory(dir())) return;
        List<Path> flat;
        try (var s = Files.list(dir())) { flat = s.filter(p -> p.toString().endsWith(".json")).toList(); }
        for (Path p : flat) {
            ObjectNode j = read(p);
            String st = j.path("state").asText();
            if ("done".equals(st) || "failed".equals(st)) finish(j);
            else { writeActive(j); Files.deleteIfExists(p); }
        }
    }

    /**
     * The lock files of jobs that are no longer active go. A stop takes the job's lock ({@link #underFilingLock}), and only a job a worker
     * ran had its lock removed at the end, so a stop that came before the job started, or after it ended, left an empty file here for good.
     */
    private void sweepLocks() throws IOException {
        if (!Files.isDirectory(activeDir())) return;
        List<Path> locks;
        try (var s = Files.list(activeDir())) { locks = s.filter(p -> p.getFileName().toString().endsWith(".lock")).toList(); }
        for (Path lock : locks) {
            String id = lock.getFileName().toString().replaceFirst("\\.lock$", "");
            if (!Files.exists(activeDir().resolve(id + ".json"))) Files.deleteIfExists(lock);
        }
    }

    // ---- the worker ----

    /**
     * Where the service says why it stopped, for the jobs it leaves running: written as it stops, read and removed when it starts again. Not
     * a .json file: every .json beside the month folders is taken for a job of the first ledger's layout ({@link #migrate}).
     */
    Path stoppedFile() { return dir().resolve("service.stopped"); }

    /** Why the service stops: a restart, or an update to {@code to}. */
    public static final String RESTART = "restart", UPDATE = "update", UNCLEAN = "unclean", CAP = "cap";
    /** Why a run left its worker and waits in line: its model was away longer than a short wait (0.8.5). */
    public static final String MODEL = "model";
    /** Why a run that had failed or been stopped is in line again: the person took it up again (0.8.5). */
    public static final String RESUME = "resume";
    /** How long a failed or stopped run keeps its work to be taken up again, in days. */
    public static final int KEEP_DAYS = 30;

    /** The service is stopping, for {@code why} ({@link #RESTART} or {@link #UPDATE} with the version {@code to}): the jobs it leaves running say so when they resume. */
    public void stopping(String why, String to) {
        if (!Files.isDirectory(dir())) return;   // a library with no jobs, or gone (a test's)
        try {
            ObjectNode o = M.createObjectNode(); o.put("at", Instant.now().toString()); o.put("why", why == null ? RESTART : why);
            if (to != null && !to.isBlank()) o.put("to", to);
            AtomicWrite.text(stoppedFile(), M.writeValueAsString(o) + "\n");
        } catch (IOException ignored) { }
    }

    /** Why the last service stopped, read once: what it wrote as it stopped, else an end it did not live to write down (a crash, the computer went off). */
    /** The version of the service that last started on this library, written at each start: a different one now is an update. */
    Path versionFile() { return dir().resolve("service.version"); }

    private ObjectNode whyStopped(String before) {
        ObjectNode o = null;
        try { if (Files.isRegularFile(stoppedFile())) { JsonNode n = M.readTree(Files.readString(stoppedFile(), StandardCharsets.UTF_8)); if (n != null && n.isObject()) o = (ObjectNode) n; } } catch (IOException | RuntimeException unreadable) { o = null; }
        try { Files.deleteIfExists(stoppedFile()); } catch (IOException ignored) { }
        if (o == null) {
            // the stopping service wrote nothing: an update that stopped it outright (Windows ends a server without its hooks) left its own mark
            o = M.createObjectNode();
            String to = Updater.restartingTo(), now = Version.string();
            if (to != null) { o.put("why", UPDATE); o.put("to", to); }
            else if (before == null) o.put("why", RESTART);   // a version from before 0.7.2 ran: it writes down neither why it stops nor what it was
            else if (!before.equals(now)) { o.put("why", UPDATE); o.put("to", now); }   // another version ran before this one: an update the person made by hand
            else o.put("why", UNCLEAN);
        }
        return o;
    }

    /** A job the service stopped this many times in a row with nothing new kept between is not started again: it may be what stops the service. */
    static final int STALLS = 3;

    /**
     * A job the last service left running is put back in line to resume where its kept work ends ({@link Checkpoint}): its record gets the
     * interruption (when, why, where it stood) and says so in every view of it. A job stopped {@link #STALLS} times in a row with nothing new
     * kept between ends as failed, with the sentence that says why.
     */
    private void interrupted(ObjectNode j, ObjectNode why) throws IOException {
        String id = j.path("job_id").asText();
        ObjectNode cp = Checkpoint.stateOf(store, id);
        ArrayNode list = j.path("interruptions").isArray() ? (ArrayNode) j.get("interruptions") : j.putArray("interruptions");
        ObjectNode i = list.addObject();
        i.put("at", Instant.now().toString()); i.put("why", why.path("why").asText(UNCLEAN));
        if (why.hasNonNull("to")) i.put("to", why.get("to").asText());
        i.put("said", cp == null ? "" : cp.path("said").asText(""));
        i.put("seq", cp == null ? -1 : cp.path("seq").asLong(-1));
        j.put("restarted", j.path("restarted").asInt(0) + 1);
        j.remove("started_over"); j.remove("progress");
        Files.deleteIfExists(awayMarker(id));   // a park the last service had begun: the job resumes as any interrupted job does
        int same = 1;
        for (int k = list.size() - 2; k >= 0; k--) {
            if (MODEL.equals(list.get(k).path("why").asText()) || RESUME.equals(list.get(k).path("why").asText())) continue;   // a wait for the model, a person's resume: no stop of the service
            if (list.get(k).path("seq").asLong(-2) != i.path("seq").asLong(-3)) break;
            same++;
        }
        if (same >= STALLS) {
            j.put("state", "failed"); j.put("is_error", true); j.put("ended_at", Instant.now().toString());
            j.put("result", "The service stopped " + STALLS + " times in a row while this job ran, and the job kept nothing new between those stops, so it is not started again. It may be what stopped the service; the service's log says more.");
            finish(j);
            return;
        }
        j.put("state", "queued");
        writeActive(j);
        enqueue(j);
    }

    /**
     * A job a person asked to stop, which the last service left running before the stop took effect (it ended, or was stopped, in the
     * seconds between): it ends stopped, as it would have, and is never resumed (0.7.4). Its kept work goes as a stopped job's does, and a
     * translation's scores leave the record as a stopped translation's do.
     */
    private void stoppedWhileAway(ObjectNode j) throws IOException {
        String id = j.path("job_id").asText();
        Files.deleteIfExists(stopMarker(id));
        Files.deleteIfExists(activeDir().resolve(id + ".lock"));
        j.put("state", "stopped"); j.put("is_error", false); j.put("ended_at", Instant.now().toString());
        j.put("result", "stopped by the person — " + STOPPED_WHILE_AWAY);   // as a stop the worker settles says it
        j.remove("progress");
        if (Translation.JOB_KIND.equals(j.path("kind").asText())) { try { TranslationScores.withdraw(store, id); } catch (IOException ignored) { } }
        finish(j);
    }

    /** What a job stopped that way says after the person's stop. */
    static final String STOPPED_WHILE_AWAY = "the service ended before the run did, and the stop holds: it was not started again";

    /**
     * Whether a job that ends now can be taken up again: it failed or was stopped after it had started, and it was no request a person
     * stopped before it began. Every kind can: one that keeps its work goes on from it, the others begin again ({@link #resume}).
     */
    static boolean takesUp(JsonNode j) {
        String st = j.path("state").asText();
        return ("failed".equals(st) || "stopped".equals(st)) && j.hasNonNull("started_at") && !OFFERED.equals(j.path("kind").asText());
    }

    /**
     * Whether a job's kept work stays, asked at the moment of the sweep: the job is in the active set (in line, running, waiting, or taken up
     * again a moment ago, which writes it there before it leaves its month), or it ended and can still be taken up again.
     */
    boolean keepsWork(String id) { return Files.exists(activeDir().resolve(id + ".json")) || keptToTakeUp(id); }

    /** How often a running service clears the kept work whose days are over; a test shortens it. */
    static volatile long KEPT_SWEEP_MS = 60 * 60_000L;
    private volatile long keptSweptAt = System.currentTimeMillis();

    /** What the work kept for taking runs up again weighs: how many runs, the bytes, and the first day one of them goes. */
    public record KeptForTakingUp(int runs, long bytes, String firstGoes) { }

    public static KeptForTakingUp keptForTakingUp(LibraryStore store) {
        Jobs jobs = new Jobs(store, x -> { throw new IllegalStateException("read only"); });
        Path work = store.root().resolve("catalog").resolve("jobs").resolve("work");
        int n = 0; long bytes = 0; String first = "";
        if (!Files.isDirectory(work)) return new KeptForTakingUp(0, 0, "");
        try (var ds = Files.list(work)) {
            for (Path d : ds.toList()) {
                String id = d.getFileName().toString();
                if (Files.exists(jobs.activeDir().resolve(id + ".json")) || !jobs.keptToTakeUp(id)) continue;
                n++; bytes += Checkpoint.kept(store, id).bytes();
                try { String until = jobs.get(id).path("kept_until").asText(""); if (first.isEmpty() || until.compareTo(first) < 0) first = until; } catch (IOException ignored) { }
            }
        } catch (IOException unreadable) { return new KeptForTakingUp(0, 0, ""); }
        return new KeptForTakingUp(n, bytes, first);
    }

    /**
     * The size from which the status says what is kept: 100 MB. A research run keeps about half a megabyte to a megabyte and a half (its
     * answers and the pages and searches it was shown, each at most 6,000 characters), a translation about its text and its translation, so
     * a month of the runs a person leaves failed or stopped stays well under it and is not worth a line. A test lowers it.
     */
    static volatile long KEPT_SAY_BYTES = 100_000_000L;

    /**
     * The sentence a person reads before the service restarts for an update: the runs of a kind that keeps no work, running or waiting, which
     * begin again after it; "" when there are none. Said, never a refusal: the update goes on as before.
     */
    public static String beginsAgainOnUpdate(LibraryStore store, Chrome c) {
        List<String> ids = new ArrayList<>();
        try {
            for (ObjectNode j : new Jobs(store, x -> { throw new IllegalStateException("read only"); }).active())
                if (BEGINS_AGAIN.contains(j.path("kind").asText("")) && ("running".equals(j.path("state").asText()) || "queued".equals(j.path("state").asText()))) ids.add(j.path("job_id").asText());
        } catch (IOException | RuntimeException noLibrary) { return ""; }   // an update run where no library is: nothing to say
        if (ids.isEmpty()) return "";
        return ids.size() == 1 ? c.t("{0} is a career search, a home search or a video search that is running or waiting: it begins again from the start when the update restarts the service.", ids.get(0))
                : c.t("{0} are career searches, home searches or video searches that are running or waiting: they begin again from the start when the update restarts the service.", String.join(c.sep(), ids));
    }

    /** The sentence the status says of that work; "" when none is kept, or too little to be worth a line ({@link #KEPT_SAY_BYTES}). */
    public static String keptSaid(LibraryStore store, Chrome c) {
        KeptForTakingUp k = keptForTakingUp(store);
        if (k.runs() == 0 || k.bytes() < KEPT_SAY_BYTES) return "";   // said only once it is a size worth knowing
        String size = k.bytes() >= 1_000_000 ? String.format(Locale.ROOT, "%.1f MB", k.bytes() / 1e6) : Math.max(1, k.bytes() / 1000) + " KB";
        String day;
        try { day = c.day(Instant.parse(k.firstGoes()).atZone(ZoneId.systemDefault()).toLocalDate().toString()); } catch (RuntimeException unreadable) { day = ""; }
        return k.runs() == 1 ? c.t("The work of a run that failed or was stopped is kept, {0}, so it can be resumed until {1}.", size, day)
                : c.t("The work of {0} runs that failed or were stopped is kept, {1}, so they can be resumed; the first of them is cleared on {2}.", k.runs(), size, day);
    }

    /** Whether the work a finished job kept is still to be kept: it can be taken up again, and its days are not over. */
    private boolean keptToTakeUp(String id) {
        try {
            ObjectNode j = get(id);
            if (j == null || !takesUp(j)) return false;
            return Instant.now().isBefore(Instant.parse(j.path("kept_until").asText("")));
        } catch (Exception unreadable) { return false; }
    }

    /** What taking a run up again did: its state now, the state it was in, where it goes on from ("" for the start), and whether it begins again. */
    public record TakenUp(String state, String from, String said, boolean again, String kind, String endedAt) { }

    /**
     * The person takes a run up again that failed or was stopped (0.8.5): back in line, at the front, to go on where its kept work ends, by
     * the same path a restart of the service takes; a kind that keeps no work, or a run whose work is no longer kept, begins again with the
     * same ask. Under an account service the service is asked for a new use first (a no is its sentence, thrown, and the run stays as it
     * was). A run that ended done, or that is in line or running, is not touched: the answer says its state. Null when there is no such run.
     */
    public TakenUp resume(String id, String who) throws IOException {
        return underFilingLock(id, () -> {
            synchronized (this) {
                ObjectNode j = get(id);
                if (j == null) return null;
                String st = j.path("state").asText(), kind = j.path("kind").asText();
                if (!"failed".equals(st) && !"stopped".equals(st)) return new TakenUp(st, st, "", false, kind, j.path("ended_at").asText(""));
                ObjectNode cp = Checkpoint.stateOf(store, id);
                String said = cp == null ? "" : cp.path("said").asText("");
                String ended = j.path("ended_at").asText("");
                ObjectNode back = j.deepCopy();
                asked(back, kind, back.path("args").isObject() ? (ObjectNode) back.get("args") : M.createObjectNode(), id);   // a no throws, and nothing has moved
                ArrayNode list = back.path("interruptions").isArray() ? (ArrayNode) back.get("interruptions") : back.putArray("interruptions");
                ObjectNode i = list.addObject();
                i.put("at", Instant.now().toString()); i.put("why", RESUME); i.put("from", st); i.put("by", who == null ? "" : who);
                i.put("ended_at", ended); i.put("result", Acquisitions.compress(j.path("result").asText(""), 400));
                i.put("said", said); i.put("seq", cp == null ? -1 : cp.path("seq").asLong(-1));
                for (String f : List.of("result", "is_error", "ended_at", "acknowledged", "filing_since", "model_away", "kept_until", "progress", "started_over", "declined", "checks"))
                    back.remove(f);
                back.put("state", "queued");
                writeActive(back);
                for (Path month : months()) Files.deleteIfExists(month.resolve(id + ".json"));
                Files.deleteIfExists(landedDir().resolve(id));
                Files.deleteIfExists(stopMarker(id));
                if (!queue.contains(id)) { ModelsAwake.intent(kind); queue.addFirst(id); }   // the person asked for it now: it goes first
                return new TakenUp("queued", st, said, cp == null, kind, ended);
            }
        });
    }

    /** The kinds that keep no work to go on from: taken up again, they begin again with the same ask. */
    static final Set<String> BEGINS_AGAIN = Set.of("career-search", "career-read", HomeFind.JOB_KIND, VideoRecall.JOB_KIND);

    /** A time a run ended, as a sentence says it: "27 November at 16:44"; "" when it is not known. */
    static String endedSaid(String instant) {
        try { return Instant.parse(instant).atZone(ZoneId.systemDefault()).format(DateTimeFormatter.ofPattern("d MMMM 'at' HH:mm", Locale.ENGLISH)); }
        catch (RuntimeException unreadable) { return ""; }
    }

    /** A day a run's work is kept until, as a sentence says it: "27 December". */
    static String daySaid(String instant) {
        try { return Instant.parse(instant).atZone(ZoneId.systemDefault()).format(DateTimeFormatter.ofPattern("d MMMM", Locale.ENGLISH)); }
        catch (RuntimeException unreadable) { return ""; }
    }

    /** Where a run taken up again goes on from, in words: "from turn 14", "from the work it kept", or from the start and why. */
    static String fromSaid(TakenUp t) {
        if (BEGINS_AGAIN.contains(t.kind())) return "from the start, with the same ask: this kind of job begins again";
        if (t.again()) return "from the start, with the same ask: its work was not kept (a run that ended before version 0.8.5 kept none, and a run's work is kept " + KEEP_DAYS + " days)";
        return t.said().isEmpty() ? "from the work it kept" : "from " + t.said();
    }

    /**
     * What a person is told when they take a run up again: "Taking J-0007 up again: it failed on 27 November at 16:44; it goes on from turn
     * 14." or "You stopped J-0007 on 27 November at 16:44; taking it up again from turn 14."
     */
    public static String takenUpSaid(String id, TakenUp t) {
        String when = endedSaid(t.endedAt());
        String on = when.isEmpty() ? "" : " on " + when;
        String head = "stopped".equals(t.from()) ? "You stopped " + id + on + "; resuming it " + fromSaid(t) + "."
                : "Resuming " + id + ": it failed" + on + "; it goes on " + fromSaid(t) + ".";
        return head + " It runs when a worker is free.";
    }

    /**
     * The line of a failed run that can be taken up again, for the person: why it failed in plain words when the library knows, what it kept,
     * and the command, until when. "" for a run that cannot be taken up.
     */
    public static String takeUpLine(LibraryStore store, JsonNode j) {
        String until = j.hasNonNull("kept_until") ? j.get("kept_until").asText() : j.path("take_up").path("until").asText("");   // the record, or its view
        if (until.isEmpty() || !takesUp(j)) return "";
        String id = j.path("job_id").asText();
        String reason = plainReason(j.path("result").asText(""));
        Checkpoint.KeptWork k = Checkpoint.kept(store, id);
        ObjectNode cp = Checkpoint.stateOf(store, id);
        String said = cp == null ? "" : cp.path("said").asText("");
        String kept = BEGINS_AGAIN.contains(j.path("kind").asText()) ? "This kind of job begins again when it is taken up."
                : k.answers() + k.steps() == 0 && said.isEmpty() ? "It had kept nothing yet, so it begins again when it is taken up."
                : "It kept its work" + (said.isEmpty() ? "" : " up to " + said) + (k.answers() + k.steps() > 0 ? " (" + k.answers() + " answers from the model, " + k.steps() + " searches, pages and other steps)" : "") + ".";
        boolean fixable = !reason.isEmpty() && !reason.equals("The model did not answer.");
        return ((reason.isEmpty() ? "" : reason + " ") + kept + " " + (fixable ? "Once that is put right, " : "") + "researchzosho jobs " + id + " --resume resumes it, until " + daySaid(until) + ".").strip();
    }

    /** What a job says about its last interruption: "Resumed after a restart, at unit 4,312 of 11,637."; "" for a job never interrupted. */
    public static String resumedSentence(JsonNode j) {
        JsonNode list = j.path("interruptions");
        if (!list.isArray() || list.isEmpty()) return "";
        JsonNode i = list.get(list.size() - 1);
        String why = switch (i.path("why").asText(UNCLEAN)) {
            case RESTART -> "a restart";
            case UPDATE -> "an update" + (i.hasNonNull("to") ? " to " + i.get("to").asText() : "");
            case CAP -> "its cap stopped it";
            case MODEL -> "its model answered again";
            case RESUME -> "failed".equals(i.path("from").asText()) ? "it failed" : "it was stopped";
            default -> "a stop the service did not finish (a crash, or the computer went off)";
        };
        String said = i.path("said").asText(""), state = j.path("state").asText();
        if (MODEL.equals(i.path("why").asText()) && "queued".equals(state))
            return said.isEmpty() ? "Waits in line for its model; it starts again when the model answers." : "Waits in line for its model; it goes on from " + said + " when the model answers.";
        if (CAPPED.equals(state)) return said.isEmpty() ? "Stopped by its cap before it had kept anything; it starts again when it is resumed." : "Stopped by its cap at " + said + "; it resumes from there.";
        if (j.hasNonNull("started_over")) return "Started again after " + why + ". " + j.get("started_over").asText();
        if (said.isEmpty()) return ("queued".equals(state) ? "Starts again after " : "Started again after ") + why + "; nothing had been kept yet.";
        return ("queued".equals(state) ? "Resumes after " : "Resumed after ") + why + ", at " + said + ".";
    }

    /** The runner could not use the job's kept work and began again: {@code why} is the sentence the job's line carries. */
    public synchronized void startedOver(String id, String why) {
        try {
            Path a = activeDir().resolve(id + ".json");
            if (!Files.exists(a)) return;
            ObjectNode j = read(a);
            if (!j.path("interruptions").isArray()) return;
            j.put("started_over", why == null || why.isBlank() ? "Its kept work could not be used, so it began from the start." : why.strip());
            writeActive(j);
        } catch (IOException ignored) { }
    }

    public synchronized void start() throws IOException {
        pickUpLeftovers();
        for (int i = 0; i < workers; i++) {
            final int index = i;
            Thread t = new Thread(() -> loop(index), "librarian-jobs-" + i);
            t.setDaemon(true);
            t.start();
            threads.add(t);
        }
    }

    /** The records in active/ of jobs that have ended since ({@link #endedSince}) are removed, at a start: the ended ones hold. */
    private void sweepOvertaken() throws IOException {
        if (!Files.isDirectory(activeDir())) return;
        List<Path> files;
        try (var s = Files.list(activeDir())) { files = s.filter(p -> p.toString().endsWith(".json")).toList(); }
        for (Path p : files) { NotHolder.check(p); try { if (endedSince(read(p)) != null) Files.deleteIfExists(p); } catch (NoSuchFileException gone) { } }
    }

    /** What the last service left: the queued jobs join the line, and the ones it left running are interrupted and put back to resume. */
    synchronized void pickUpLeftovers() throws IOException {
        migrate();
        sweepLocks();
        sweepOvertaken();
        ObjectNode why = null;
        String before = null;
        try { if (Files.isRegularFile(versionFile())) before = Files.readString(versionFile(), StandardCharsets.UTF_8).strip(); } catch (IOException ignored) { }
        try { Files.createDirectories(dir()); AtomicWrite.text(versionFile(), Version.string() + "\n"); } catch (IOException ignored) { }
        Set<String> active = new HashSet<>();
        for (ObjectNode j : active()) {
            String st = j.path("state").asText();
            active.add(j.path("job_id").asText());
            ServiceUses.remember(j.path("use").asText(""), j.path("use_key").asText(""));   // its use's key, as the job kept it
            if ("queued".equals(st)) {
                enqueue(j);
            } else if ("running".equals(st)) {
                if (personStopped(j.path("job_id").asText())) { stoppedWhileAway(j); active.remove(j.path("job_id").asText()); continue; }
                if (why == null) why = whyStopped(before);
                interrupted(j, why);
            }
        }
        if (why == null) whyStopped(before);   // read once either way: the next start must not take this stop's reason for its own
        Checkpoint.sweep(store, this::keepsWork);   // the kept work of a job that ended in a process that did not live to tidy it, or whose days to be taken up are over
    }

    /** Set by {@link #stop()}: the loops take no further job. */
    private volatile boolean stopped;

    /**
     * Why this process no longer works on the library, once another process holds its lease ({@link #giveUp}); null while it does. Then
     * the loops take no further job, every running job is asked to stop, and a job that ends is not written down: its record stays as it
     * was, running, so the process that holds the library, or the next start, resumes it from its kept work, as after a service stop.
     */
    private volatile String gaveUp;

    /** Another process holds the library: no job is taken, the running ones stop, and nothing of them is written down here. */
    public void giveUp(String why) { gaveUp = why; stopped = true; }

    /** Why this process gave the library up; null while it works on it. */
    public String gaveUp() { return gaveUp; }

    /** Whether every thread of this queue has ended: after {@link #stop()}, once a run in the middle of a step has let go of it. */
    boolean quiet() { for (Thread t : threads) if (t.isAlive()) return false; return true; }

    public void stop() {
        stopped = true;   // a run that took the interrupt for itself (a wait it was in ended on it) gives the thread back uninterrupted: the loop ends on this
        for (Thread t : threads) t.interrupt();
        for (Thread t : threads) { try { t.join(3_000); } catch (InterruptedException e) { Thread.currentThread().interrupt(); } }
    }
    /** One running job id (the first), or null — kept for callers that think in ones. */
    public String current() { return running.isEmpty() ? null : running.iterator().next(); }
    /** Every running job id. */
    public Set<String> running() { return Set.copyOf(running); }

    /**
     * What the job line holds now, for whoever decides whether this library has anything to do: the jobs running, the ones waiting
     * to run (a run waiting for its model among them), the ones held back by the person's pause or hours, which wait for no machine,
     * and whether the night's tasks are running or waiting.
     */
    public record Line(int running, int waiting, int held, boolean night) { }

    public Line line() {
        int waiting = 0, held = 0;
        boolean night = false, holding = ResearchSettings.paused() || !ResearchSettings.openNow();
        Set<String> hand; List<String> line;
        handing.lock();   // the line and the hands as one: a job on its way from one to the other is in one of them
        try { line = List.copyOf(queue); hand = Set.copyOf(inHand); } finally { handing.unlock(); }
        for (String id : line) {
            String kind = kindOf(id);
            if ("crews".equals(kind)) night = true;
            if (holding && "research".equals(kind)) held++; else waiting++;
        }
        Set<String> now = Set.copyOf(running);
        for (String id : now) if ("crews".equals(kindOf(id))) night = true;
        // a job a worker holds between the line and its claim: work all the same, so the library never reads quiet with one about to run
        for (String id : hand) if (!now.contains(id) && !line.contains(id)) { waiting++; if ("crews".equals(kindOf(id))) night = true; }
        return new Line(now.size(), waiting, held, night);
    }

    private String kindOf(String id) { try { ObjectNode j = get(id); return j == null ? "" : j.path("kind").asText(""); } catch (IOException e) { return ""; } }
    public int queued() { return queue.size(); }

    public void pickUp() { pickUpFiled(); }

    /**
     * The marker a stop request leaves for a running job, so a CLI or a page can stop a daemon's run. The run looks at it before every turn
     * and four times a second while it waits for the model, a page or a search: it ends within seconds.
     */
    Path stopMarker(String id) { return activeDir().resolve(id + ".stop"); }

    // ---- a cap reached (0.8.0, stage 3): the job stops after the call it is making, keeps its work, and resumes when the cap allows ----

    /** A job a cap stopped waits in this state, with the sentence that says why, until the person resumes it ({@link #resumeCapped}). */
    public static final String CAPPED = "capped";

    Path capMarker(String id) { return activeDir().resolve(id + ".cap"); }

    /** Whether a cap stopped the job; its run makes no new call. */
    public boolean isCapped(String id) { return id != null && !id.isEmpty() && Files.exists(capMarker(id)); }

    /** The running jobs that are the use {@code use}: a cap stops them, for {@code said}. */
    public synchronized void capped(String use, String said) {
        if (use == null || use.isBlank()) return;
        for (String id : List.copyOf(running)) {
            try {
                ObjectNode j = get(id);
                if (j == null || !use.equals(j.path("use").asText())) continue;
                if (!Files.exists(capMarker(id))) Files.writeString(capMarker(id), said == null ? "" : said, StandardCharsets.UTF_8);
            } catch (IOException e) { Crews.log(store, "jobs", "a cap's stop of " + id + " could not be written: " + e, 0); }
        }
    }

    /**
     * A running job a cap stopped by its own id (0.8.5, a library of one's own: a model entry's or a phone's month): a job of a kind that
     * keeps its work stops after the call it is making, for {@code said}; true when it does. Any other (a nightly round, a job that begins
     * again from the start) is not stopped here: the refused call's sentence is its error.
     */
    public synchronized boolean capJob(String id, String said) {
        if (id == null || id.isBlank() || !running.contains(id)) return false;
        try {
            ObjectNode j = get(id);
            if (j == null || !PARKS.contains(j.path("kind").asText())) return false;
            if (!Files.exists(capMarker(id))) Files.writeString(capMarker(id), said == null ? "" : said, StandardCharsets.UTF_8);
            return true;
        } catch (IOException e) { Crews.log(store, "jobs", "a cap's stop of " + id + " could not be written: " + e, 0); return false; }
    }

    /**
     * The run of a job a cap stopped has ended: the job waits as {@link #CAPPED}, its kept work kept, its use told stopped, with the
     * sentence the person is told, where it stood, and which cap stopped it (for its resume). A run that a cap stopped before anything of
     * it was kept did not start: it ends failed, with the second line of the cap's sentence when it has one (one step of it could cost more
     * than is left, with the figures), and is never left waiting with nothing kept (0.8.5).
     */
    private void capStopped(String id, String marker) throws IOException {
        // the marker: the sentence; then, when the cap said them, what the run is told if no step of it ran, what its next step could cost,
        // and which cap it was ("entry:<name>", "phone:<id>", "provider:<who>")
        String[] lines = (marker == null ? "" : marker).split("\n", -1);
        String said = lines[0], first = lines.length > 1 ? lines[1].strip() : "", which = lines.length > 3 ? lines[3].strip() : "";
        long next = -1;
        if (lines.length > 2) { try { next = Long.parseLong(lines[2].strip()); } catch (NumberFormatException unread) { next = -1; } }
        synchronized (this) {
            ObjectNode j = get(id);
            if (j == null) return;
            Files.deleteIfExists(capMarker(id));
            Files.deleteIfExists(stopMarker(id));
            Files.deleteIfExists(activeDir().resolve(id + ".lock"));
            ObjectNode cp = Checkpoint.stateOf(store, id);
            // nothing of it kept (no position said and nothing kept: a Seeks merge says no position but keeps its steps): it did not start, and says why with the figures
            if ((cp == null || cp.path("said").asText("").isEmpty() && cp.path("seq").asLong(0) <= 0) && !first.isEmpty()) {
                j.remove("progress");
                j.put("state", "failed"); j.put("result", first); j.put("is_error", true); j.put("ended_at", Instant.now().toString());
                finish(j);
                return;
            }
            ArrayNode list = j.path("interruptions").isArray() ? (ArrayNode) j.get("interruptions") : j.putArray("interruptions");
            ObjectNode i = list.addObject();
            i.put("at", Instant.now().toString()); i.put("why", CAP);
            i.put("said", cp == null ? "" : cp.path("said").asText("")); i.put("seq", cp == null ? -1 : cp.path("seq").asLong(-1));
            j.remove("progress");
            j.put("state", CAPPED); j.put("waiting", said); j.put("capped_at", Instant.now().toString());
            if (next >= 0) j.put("cap_next_step", next); else j.remove("cap_next_step");   // a resume waits until there is room for the step it stopped before
            if (!which.isEmpty()) j.put("cap_of", which); else j.remove("cap_of");   // which cap stopped it: the resume looks at that one
            if (j.hasNonNull("use")) ServiceUses.end(j.path("use").asText(), "stopped", ServiceUses.CAP);   // stopped at its cap, said beside the state (2026-12-09)
            j.remove("use");
            writeActive(j);
        }
    }

    /**
     * The person resumes a job a cap stopped: the service is asked for a new use as for a new job (a no is its sentence, thrown, and the
     * job waits as it was); on a yes the job is put back in line and resumes where its kept work ends. False when it was not stopped by a cap.
     */
    public boolean resumeCapped(String id) throws IOException {
        return underFilingLock(id, () -> {
            synchronized (this) {
                ObjectNode j = get(id);
                if (j == null || !CAPPED.equals(j.path("state").asText())) return false;
                long next = j.path("cap_next_step").asLong(-1);   // what the step it stopped before could cost: it goes on only with room for it
                String still = Holds.stillAtCap(store, j.path("cap_of").asText(null), next);   // a library of one's own: the month of the cap that stopped it
                if (still != null) throw ProtocolError.budgetExceeded(still);
                ServiceUses.NEXT_STEP.set(next);
                try { asked(j, j.path("kind").asText(), (ObjectNode) j.get("args"), id); }   // a no throws the service's sentence
                finally { ServiceUses.NEXT_STEP.remove(); }
                j.put("state", "queued"); j.remove("waiting");
                writeActive(j);
                if (!queue.contains(id)) enqueue(j);
                return true;
            }
        });
    }

    /**
     * Whether the run of {@code id} is to end now: a person asked for it to stop, this process gave the library up, or the run is being
     * parked for its model ({@link #awayMarker}). Every wait of the run looks at it.
     */
    public boolean stopRequested(String id) { return personStopped(id) || Files.exists(awayMarker(id)); }

    /** Whether a person asked for {@code id} to stop, or this process gave the library up: what decides that a run ended stopped. */
    boolean personStopped(String id) { return gaveUp != null || Files.exists(stopMarker(id)); }

    // ---- a run whose model is away (0.8.5): it waits where it is, then in line, and goes on when the model answers ----

    /** The marker a run's long wait for its model leaves: the run ends as a stop ends it, and the job goes back in line to wait ({@link #parked}). */
    Path awayMarker(String id) { return activeDir().resolve(id + ".away"); }

    /** The kinds that keep their work and resume from it, so a long wait for the model parks them; the others wait where they are, since they would begin again. */
    static final Set<String> PARKS = Set.of("research", CareerEmployers.JOB_KIND, Translation.JOB_KIND, "translate", Collection.JOB_KIND, Seeks.KIND_MERGE);

    /** The job's wait for its model ({@link ModelWait}), for its run in this process: what the wait says goes on the job's record. */
    public ModelWait.Job waitFor(ObjectNode job) {
        String id = job.path("job_id").asText("");
        String kind = job.path("kind").asText("");
        // the wait ends with the service: this line stopped or given up, or the job's record gone (a library removed under it)
        return new ModelWait.Job(id, PARKS.contains(kind), () -> personStopped(id), () -> stopped || !Files.exists(activeDir().resolve(id + ".json")), new ModelWait.Listener() {
            @Override public void waiting(long since, String drive, String seen) { modelAway(id, since, drive, seen); }
            @Override public void back(long waitedMs) { modelBack(id, waitedMs); }
            @Override public void park(long since, String drive, String seen) { Jobs.this.park(id, since, drive, seen); }
            @Override public void ended() { endedWaiting.add(id); }
        });
    }

    /** The jobs whose wait ended because this line stopped: their records stay running, for the next start to resume them waiting. */
    private final Set<String> endedWaiting = ConcurrentHashMap.newKeySet();

    /** The run began to wait for its model: on its record, for every view of it, and on the log. */
    synchronized void modelAway(String id, long since, String drive, String seen) {
        try {
            Path a = activeDir().resolve(id + ".json");
            if (!Files.exists(a)) return;
            ObjectNode j = read(a);
            if (!"running".equals(j.path("state").asText())) return;
            ObjectNode w = j.putObject("model_away");
            w.put("since", Instant.ofEpochMilli(since).toString()); w.put("drive", drive == null ? "" : drive); w.put("seen", seen == null ? "" : seen);
            writeActive(j);
        } catch (IOException e) { /* the wait goes on; only its line on the record is missing */ }
        Crews.log(store, logName(id), "the model server " + (drive == null || drive.isEmpty() ? "" : "at " + drive + " ") + "is away (" + seen + "); the run keeps what it has and waits for it", 0);
    }

    /** The model answered again: the run's record no longer waits, and keeps how long it waited, for its report and its line. */
    synchronized void modelBack(String id, long waitedMs) {
        try {
            Path a = activeDir().resolve(id + ".json");
            if (!Files.exists(a)) return;
            ObjectNode j = read(a);
            if (!j.has("model_away")) return;
            j.remove("model_away");
            waited(j, waitedMs);
            writeActive(j);
        } catch (IOException ignored) { }
        Crews.log(store, logName(id), "the model answered again after " + Math.max(1, waitedMs / 1000) + " s; the run goes on", 0);
    }

    private static String logName(String id) { return "job " + id; }

    /** How long a job waited for its model, added up over its waits. */
    private static void waited(ObjectNode j, long ms) {
        j.put("model_waited_ms", j.path("model_waited_ms").asLong(0) + Math.max(0, ms));
        j.put("model_waits", j.path("model_waits").asInt(0) + 1);
    }

    /** The run is to be parked: the marker its waits end on. Not once the run has begun filing its report: what follows that needs no wait. */
    void park(String id, long since, String drive, String seen) {
        try {
            ObjectNode j = get(id);
            if (j == null || !"running".equals(j.path("state").asText()) || j.hasNonNull("filing_since")) return;
            ObjectNode m = M.createObjectNode(); m.put("since", Instant.ofEpochMilli(since).toString()); m.put("drive", drive == null ? "" : drive); m.put("seen", seen == null ? "" : seen);
            Files.createDirectories(activeDir());
            AtomicWrite.text(awayMarker(id), M.writeValueAsString(m) + "\n");
        } catch (IOException e) { Crews.log(store, logName(id), "the run could not be parked for its model (" + e.getMessage() + "); it waits where it is", 0); }
    }

    /**
     * The run of a parked job has ended: the job goes back in line, at its front, as queued, its kept work kept and the wait on its record;
     * the loop holds it until its model answers ({@link #loop}) and it resumes from its kept work, as after a restart.
     */
    private void parked(String id) throws IOException {
        synchronized (this) {
            ObjectNode j = get(id);
            if (j == null) return;
            ObjectNode m = M.createObjectNode();
            try { JsonNode n = M.readTree(Files.readString(awayMarker(id), StandardCharsets.UTF_8)); if (n != null && n.isObject()) m = (ObjectNode) n; } catch (IOException | RuntimeException unreadable) { }
            Files.deleteIfExists(awayMarker(id));
            Files.deleteIfExists(activeDir().resolve(id + ".lock"));
            ObjectNode cp = Checkpoint.stateOf(store, id);
            ArrayNode list = j.path("interruptions").isArray() ? (ArrayNode) j.get("interruptions") : j.putArray("interruptions");
            ObjectNode i = list.addObject();
            i.put("at", Instant.now().toString()); i.put("why", MODEL);
            i.put("said", cp == null ? "" : cp.path("said").asText("")); i.put("seq", cp == null ? -1 : cp.path("seq").asLong(-1));
            j.remove("progress");
            ObjectNode w = j.putObject("model_away");
            w.put("since", m.path("since").asText(Instant.now().toString())); w.put("drive", m.path("drive").asText(j.path("drive").asText(""))); w.put("seen", m.path("seen").asText(""));
            w.put("in_line_since", Instant.now().toString());
            j.put("state", "queued");
            writeActive(j);
            if (!queue.contains(id)) queue.addFirst(id);   // its place: first, so it goes on before what came after it
        }
        Crews.log(store, logName(id), "the model has not answered for " + PARK_SAID + "; the run keeps its work, leaves its worker to other work, and goes on when the model answers", 0);
    }

    /**
     * Why a run failed, in plain words, for the failures a person can put right or wait out; "" for any other, whose result says it as it is.
     * A model that did not answer; a key the model's server refused; an account with no credit; a model name the server does not know; a
     * request too large for the model.
     */
    public static String plainReason(String result) {
        String r = result == null ? "" : result.toLowerCase(Locale.ROOT);
        if (r.contains("insufficient_quota") || r.contains("credit") || r.contains("billing") || r.contains("http 402") || r.contains("payment required")) return "The model's account has no credit left.";
        if (r.contains("http 401") || r.contains("http 403") || r.contains("needs a key") || r.contains("invalid api key") || r.contains("incorrect api key")) return "The model's server refused the key.";
        if (r.contains("exceed") && r.contains("context") || r.contains("context size") || r.contains("context length") || r.contains("too long for the model")) return "The request was too large for the model.";
        if (r.contains("http 404") && r.contains("model") || r.contains("model not found") || r.contains("unknown model") || r.contains("does not exist")) return "The model's server does not know the model's name.";
        if (r.contains("no model server is answering") || r.contains("no model is answering") || r.contains("chat() failed against") || r.contains("could not be reached")
                || r.contains("no longer working on the request") || r.contains("http 502") || r.contains("http 503") || r.contains("http 504") || r.contains("connection refused")) return "The model did not answer.";
        return "";
    }

    /** A length of time as a sentence says it: "40 seconds", "25 minutes", "2 hours 10 minutes", "3 days 4 hours". */
    public static String durationSaid(long ms) {
        long s = Math.max(0, ms / 1000), m = s / 60, h = m / 60, d = h / 24;
        if (s < 60) return s == 1 ? "1 second" : s + " seconds";
        if (m < 60) return m == 1 ? "1 minute" : m + " minutes";
        if (h < 24) return (h == 1 ? "1 hour" : h + " hours") + (m % 60 == 0 ? "" : " " + (m % 60 == 1 ? "1 minute" : m % 60 + " minutes"));
        return (d == 1 ? "1 day" : d + " days") + (h % 24 == 0 ? "" : " " + (h % 24 == 1 ? "1 hour" : h % 24 + " hours"));
    }

    /** The runs that wait for their model now: how many, since when the first of them waits, and its model server. */
    public record Waiting(int runs, long since, String drive, boolean beginsAgain) { }

    /** The runs of this library that wait for their model now, read from the ledger; none waits: zero runs. */
    public static Waiting waiting(LibraryStore store) {
        int n = 0; long since = 0; String drive = ""; boolean again = false;
        try {
            for (ObjectNode j : new Jobs(store, x -> { throw new IllegalStateException("read only"); }).active()) {
                if (!j.path("model_away").isObject()) continue;
                long at; try { at = Instant.parse(j.path("model_away").path("since").asText("")).toEpochMilli(); } catch (Exception e) { at = System.currentTimeMillis(); }
                n++;
                again |= BEGINS_AGAIN.contains(j.path("kind").asText(""));
                if (since == 0 || at < since) { since = at; drive = j.path("model_away").path("drive").asText(""); }
            }
        } catch (IOException unreadable) { return new Waiting(0, 0, "", false); }
        return new Waiting(n, since, drive, again);
    }

    /** A time a run began to wait, as a person reads it: the time of day when it is today, else the date and the time. */
    public static String sinceSaid(long since) {
        var at = Instant.ofEpochMilli(since).atZone(ZoneId.systemDefault());
        String time = at.toLocalTime().toString().substring(0, 5);
        return at.toLocalDate().equals(LocalDate.now(ZoneId.systemDefault())) ? time : at.toLocalDate() + " " + time;
    }

    /** The sentence a person reads where they look at the library (the status, the Help, the home page): "" when no run waits for its model. */
    public static String waitingSaid(LibraryStore store, Chrome c) {
        Waiting w = waiting(store);
        if (w.runs() == 0) return "";
        String again = w.beginsAgain() ? " " + c.t("A career search, a home search or a video search that waits begins again if the service restarts meanwhile, as it does for an update.") : "";
        return again.isEmpty() ? waitingWords(w, c) : waitingWords(w, c) + again;
    }

    private static String waitingWords(Waiting w, Chrome c) {
        return w.runs() == 1 ? c.t("A run waits for the model since {0}; it goes on when the model answers.", sinceSaid(w.since()))
                : c.t("{0} runs wait for the model since {1}; they go on when the model answers.", w.runs(), sinceSaid(w.since()));
    }

    /** How long a run waits where it is before it waits in line, as a sentence says it. */
    static final String PARK_SAID = "five minutes";

    /** What a job that waits for its model says, in words: "waiting for the model since 16:38 (25 minutes); it goes on when the model answers"; "" when it does not wait. */
    public static String waitingSentence(JsonNode j, long now) {
        JsonNode w = j.path("model_away");
        if (!w.isObject()) return "";
        long since;
        try { since = Instant.parse(w.path("since").asText("")).toEpochMilli(); } catch (Exception e) { return "waiting for the model; it goes on when the model answers"; }
        return "waiting for the model since " + sinceSaid(since) + " (" + durationSaid(Math.max(0, now - since)) + "); it goes on when the model answers";
    }

    /**
     * Stop a job. A queued one is finished at once as {@code stopped}; a running one gets the marker and ends within seconds, also in the
     * middle of a request to the model (its worker threads share the check). Returns the state it is in now: stopped, stopping, or null when no such
     * job is active.
     */
    public String stop(String id, String who) throws IOException { Stop s = stopRun(id, who); return s == null ? null : s.state(); }

    /**
     * What a stop did: {@code state} stopped or stopping; {@code kind} research or crews; {@code filed} true when a research run had begun
     * filing its report before the stop came ({@link #beginFiling}), so the report stays.
     */
    public record Stop(String state, String kind, boolean filed) { }

    /** A stop, as {@link #stop}, with what it stops. Null when no such job is active. */
    public Stop stopRun(String id, String who) throws IOException {
        return underFilingLock(id, () -> {
            synchronized (this) {
                ObjectNode j = get(id);
                if (j == null) return null;
                String st = j.path("state").asText(), kind = j.path("kind").asText();
                if ("queued".equals(st) || OFFERED.equals(st)) {
                    queue.remove(id);
                    j.put("state", "stopped"); j.put("result", "stopped by " + who + (j.path("model_away").isObject() ? " while it waited for its model" : " before it started")); j.put("is_error", false);
                    j.remove("model_away");
                    j.put("ended_at", Instant.now().toString());
                    finish(j);
                    return new Stop("stopped", kind, false);
                }
                if ("running".equals(st)) {
                    Files.createDirectories(activeDir());
                    Files.writeString(stopMarker(id), who + " " + Instant.now() + "\n", StandardCharsets.UTF_8);
                    return new Stop("stopping", kind, j.hasNonNull("filing_since"));
                }
                return null;
            }
        });
    }

    /**
     * A research run is about to write down what it found. False when a stop was asked for first: then nothing of the run is filed. True
     * otherwise, and the job's record says since when it files, so that a stop that comes after it says the report stays. The filing and
     * a stop take one lock ({@link #underFilingLock}), so that one of them comes first, never both at once.
     */
    public boolean beginFiling(String id) throws IOException {
        if (gaveUp != null) return false;   // another process holds the library: nothing of the run is filed here
        return underFilingLock(id, () -> {
            if (stopRequested(id)) return false;
            synchronized (this) {
                Path a = activeDir().resolve(id + ".json");
                if (Files.exists(a)) { ObjectNode j = read(a); j.put("filing_since", Instant.now().toString()); writeActive(j); }
            }
            return true;
        });
    }

    private interface Locked<T> { T call() throws IOException; }

    /** One lock for this library's jobs in this process. */
    private static final Object FILING = new Object();

    /**
     * {@code work} under the job's filing lock: taken in this process first, then across processes as a lock on a file beside the job, so
     * that a stop from the command line and the service's run never cross.
     */
    private <T> T underFilingLock(String id, Locked<T> work) throws IOException {
        synchronized (FILING) {
            Files.createDirectories(activeDir());
            try (FileChannel ch = FileChannel.open(activeDir().resolve(id + ".lock"), StandardOpenOption.CREATE, StandardOpenOption.WRITE); FileLock held = ch.lock()) {
                return work.call();
            }
        }
    }

    private void pickUpFiled() {
        long nowMs = System.currentTimeMillis();
        if (nowMs - keptSweptAt >= KEPT_SWEEP_MS) { keptSweptAt = nowMs; Checkpoint.sweep(store, this::keepsWork); }   // the work kept for taking runs up again goes when its days are over (0.8.5)
        List<ObjectNode> ended = new ArrayList<>();
        synchronized (this) {
            try {
                migrate();
                sweepLocks();
                long now = System.currentTimeMillis();
                List<ObjectNode> outside = new ArrayList<>();   // queued in the ledger and not in this line: filed another way, or in a worker's hand this moment
                for (ObjectNode j : active()) {
                    String id = j.path("job_id").asText();
                    // a job that waited for the person's answer and got none starts as it was filed; one still waiting is left alone
                    if (OFFERED.equals(j.path("state").asText())) { if (offerEnded(j, now)) ended.add(j); continue; }
                    if ("queued".equals(j.path("state").asText()) && !queue.contains(id) && !running.contains(id)) outside.add(j);
                }
                if (!outside.isEmpty()) {
                    // the line and the hands read as one: a job a worker has just taken from the line is in its hand, and a look made in
                    // that moment (a request picks up as it answers) must not put it in the line a second time
                    List<ObjectNode> joined = new ArrayList<>();
                    handing.lock();
                    try { for (ObjectNode j : outside) { String id = j.path("job_id").asText(); if (!queue.contains(id) && !inHand.contains(id) && !running.contains(id)) { toLine(j); joined.add(j); } } }
                    finally { handing.unlock(); }
                    for (ObjectNode j : joined) ModelsAwake.intent(j.path("kind").asText(""));   // its models start loading now, while it waits its turn (round C2)
                }
            } catch (IOException ignored) { }
        }
        // outside this ledger's lock: the job's own lock comes first, as the answer from the chat takes it (the other order could deadlock)
        for (ObjectNode j : ended) { try { expire(j); } catch (IOException ignored) { } }
    }

    /**
     * Worker {@code index}'s loop. The CREWS run on worker 0 only — one pass over one library at a
     * time by construction (two queued nights once ran together on two workers and raced on the
     * index lock and the backup zip, 2026-09-06); research asks use every worker. A research ask
     * needs a live drive: a worker whose drive is down puts it back and waits, while the crews run
     * regardless — serials, refresh and the backup need no model, and the model steps skip
     * themselves (two nights' crews had sat queued behind a released GPU with no backup taken).
     */
    private void loop(int index) {
        while (!stopped && !Thread.currentThread().isInterrupted()) {
            String id;
            try {
                id = takeIntoHand(10_000);   // out of the line and into this worker's hand in one step: counted ({@link #line}) until it is running, back in line, or gone
                if (id == null) { pickUpFiled(); continue; }
            } catch (InterruptedException e) { return; }
            String drive = driveOf(index);   // the model the library is set to now: a job started after `model use` takes the new one
            long wait = 0;
            boolean took = false;   // this worker claimed the job: only then is it this worker's to take off the running set
            try {
                ObjectNode j;
                ModelEntries.Entry entry;
                synchronized (this) {   // two workers must not take the same filed job
                    j = get(id);
                    if (j == null || !"queued".equals(j.path("state").asText()) || running.contains(id)) continue;
                    String kind = j.path("kind").asText();
                    boolean defer = false;
                    if ("crews".equals(kind) && index != 0) { defer = true; wait = 2_000; }
                    // a run on a named model (researchzosho models) waits for that model's own server, by its own model id, not the library's
                    String named = j.path("args").path("model_entry").asText("");
                    entry = named.isEmpty() ? null : named.equalsIgnoreCase(Auto.NAME) ? Auto.choose(store, Auto.Job.research(j.path("args").path("quick").asBoolean(false))).entry() : ModelEntries.get(named);
                    if (entry != null && entry.name().equals(ModelEntries.DEFAULT)) entry = null;
                    String waitOn = entry != null ? entry.drive() : drive;
                    // a research run, and a run parked for its model (0.8.5), start only when their model answers
                    boolean parkedRun = j.path("model_away").isObject();
                    boolean needsModel = ("research".equals(kind) || parkedRun) && !waitOn.isEmpty();
                    boolean model = false;
                    if (needsModel && !answersNow(waitOn, entry)) {
                        defer = true; model = true; wait = MODEL_LOOK_MS;
                        // say so on the record: a model server that sleeps between uses (llama-swap, Ollama) answers after a
                        // start, and a run that sits a minute after a quiet night should read as waiting, not stuck
                        if (!parkedRun && !j.has("waiting")) { j.put("waiting", "no model answers at " + waitOn + (entry != null ? " for " + entry.name() : "") + " yet; asked again every 30 s, the run starts the moment it does"); writeActive(j); }
                    } else if (needsModel && !parkedRun && parkedAhead(waitOn, id)) {
                        defer = true; model = true; wait = 0;   // a run parked for this model goes on first, before what came after it
                    }
                    boolean held = "research".equals(kind) && (ResearchSettings.paused() || !ResearchSettings.openNow());
                    if (held) { defer = true; wait = 30_000; }   // the person's pause or window: the ask waits, the crews still run
                    if (defer) {
                        queue.add(id);                          // back to the tail; whatever else is waiting runs first
                        DEFERRED.accept(id, held ? "held" : "crews".equals(kind) && index != 0 ? "crews" : "model");
                        // something else to do: no wait, unless it is all held asks, or runs that wait for a model (its look is kept a while, so no server is asked twice in a row)
                        if (queue.size() > 1) wait = held ? 5_000 : model && wait > 0 ? MODEL_STEP_MS : 0;
                        j = null;
                    }
                    if (j != null && personStopped(id)) {   // stopped while it waited: never starts
                        Files.deleteIfExists(stopMarker(id));
                        j.put("state", "stopped"); j.put("result", "stopped before it started"); j.put("is_error", false); j.put("ended_at", Instant.now().toString());
                        finish(j); j = null; wait = 0;
                        if (queue.isEmpty()) continue;
                    }
                }
                if (j == null) {   // deferred: wait OUTSIDE the lock, then poll again
                    if (wait > 0) Thread.sleep(wait);
                    continue;
                }
                CLAIMING.accept(id);
                j = claim(id, entry, drive);   // queued to running under the job's own lock, which every process takes: one of them, once
                if (j == null) continue;   // another process took it, or stopped it, since it was looked at
                took = true;
                String result;
                boolean error = false;
                // the models it uses held loaded however long its gaps between calls, let go when it ends (round C2)
                if (ModelInstall.JOB_KIND.equals(j.path("kind").asText("")) || CodeZaiku.JOB_KIND.equals(j.path("kind").asText(""))) {
                    try { result = runner.run(j, drive); }
                    catch (Hold h) { hold(id, h); continue; }
                    catch (Failure f) { result = f.getMessage(); error = true; }
                    catch (Throwable t) { result = "job error: " + t; error = true; }
                } else {
                try (ModelsAwake.Hold awake = ModelsAwake.hold(j.path("kind").asText(""), entry != null ? entry.drive() : drive, entry != null ? entry.model() : null)) { result = runner.run(j, drive); }
                catch (Hold h) { hold(id, h); continue; }   // the run waits for the person's yes; the finally takes it off the running set
                catch (Failure f) { result = f.getMessage(); error = true; }   // the runner's own statement, in plain words
                catch (Throwable t) {
                    result = "job error: " + t; error = true;
                    // a model that was away, met outside the wait the calls make (a runner's own check of its model): parked as a long wait is, when the kind resumes
                    String away = ModelWait.away(t);
                    if (away != null && PARKS.contains(j.path("kind").asText()) && !personStopped(id)) park(id, System.currentTimeMillis(), drive, away);
                }
                }
                // the bookkeeping must never depend on the file still being where it was: another
                // process may have moved it (a client migrating the layout under a running daemon,
                // 2026-09-03 — the worker thread died on the null and took the queue with it)
                if (gaveUp != null) continue;   // another process holds the library: the job's record stays running, for it to resume
                if (stopped && endedWaiting.remove(id)) continue;   // it waited for its model when the service stopped: its record stays running, and the next start resumes it waiting (0.8.5)
                if (Files.exists(awayMarker(id)) && !personStopped(id)) { parked(id); continue; }   // its model is away: it waits in line, its work kept
                if (Files.exists(capMarker(id)) && !personStopped(id)) { capStopped(id, Files.readString(capMarker(id), StandardCharsets.UTF_8)); ENDED.accept(id); continue; }   // a cap: kept, to resume
                ObjectNode after = get(id);
                if (after != null) j = after;
                boolean stopped = personStopped(id);
                Files.deleteIfExists(stopMarker(id));
                Files.deleteIfExists(awayMarker(id));
                Files.deleteIfExists(activeDir().resolve(id + ".lock"));
                if (j.path("model_away").isObject()) j.remove("model_away");
                j.put("state", stopped ? "stopped" : error ? "failed" : "done"); j.put("result", stopped ? "stopped by the person" + (result == null || result.isBlank() ? "" : " — " + result) : result == null ? "" : result);
                j.put("is_error", error && !stopped); j.put("ended_at", Instant.now().toString());
                finish(j);
                ENDED.accept(id);
            } catch (InterruptedException e) {
                return;
            } catch (Throwable e) {
                // the ledger could not be written, or worse — the worker survives; the next job still runs
                Crews.log(store, "jobs", "bookkeeping failed for " + id + ": " + e, 0);
            } finally {
                if (took) running.remove(id);
                inHand.remove(id);
            }
        }
    }

    /**
     * One queued job run in this process now, by {@code work}, as a worker runs one (0.8.5: the research of a decided field, run in the
     * terminal after a search made there when no service runs the library's jobs). It is taken as a worker takes a job, under the job's
     * own lock, so that a service started meanwhile cannot take it too, and its record ends as a worker's does: done, failed or stopped.
     * A process that dies in the middle leaves it running, for the next service to resume. The result's text; null when the job was not
     * queued any more.
     */
    public String runHere(String id, Function<ObjectNode, String> work) throws IOException {
        ObjectNode j = claim(id, null, "");
        if (j == null) return null;
        String result;
        boolean error = false;
        Thread back = new Thread(() -> { try { putBackHere(id); } catch (IOException ignored) { } }, "librarian-job-put-back");   // the terminal closed while it ran: back in line, for the next one to run
        Runtime.getRuntime().addShutdownHook(back);
        try { result = work.apply(j); }
        catch (RuntimeException e) { result = e.getMessage() == null || e.getMessage().isBlank() ? e.toString() : e.getMessage(); error = true; }
        finally {
            running.remove(id);
            try { Runtime.getRuntime().removeShutdownHook(back); } catch (IllegalStateException exiting) { /* the process is ending: the hook puts it back */ }
        }
        ObjectNode after = get(id);
        if (after != null) j = after;
        boolean stopped = personStopped(id);
        Files.deleteIfExists(stopMarker(id));
        Files.deleteIfExists(activeDir().resolve(id + ".lock"));
        j.put("state", stopped ? "stopped" : error ? "failed" : "done");
        j.put("result", stopped ? "stopped by the person" + (result == null || result.isBlank() ? "" : " — " + result) : result == null ? "" : result);
        j.put("is_error", error && !stopped);
        j.put("ended_at", Instant.now().toString());
        finish(j);
        return result;
    }

    /** A job this process ran with {@link #runHere} and did not finish, at the process's end: back in line, as a service's own after a stop. */
    synchronized void putBackHere(String id) throws IOException {
        Path a = activeDir().resolve(id + ".json");
        if (!Files.exists(a)) return;
        ObjectNode j = read(a);
        if (!"running".equals(j.path("state").asText())) return;
        interrupted(j, M.createObjectNode().put("why", "the terminal that ran it was closed before it ended"));
    }

    /** How often a run that waits in line for its model, alone in the line, is looked at again; a test shortens it. */
    static volatile long MODEL_LOOK_MS = 30_000;

    /** The pause between two passes over a line whose runs all wait for a model; a test shortens it. */
    static volatile long MODEL_STEP_MS = 1_000;

    /** How long a look at whether a model answers is kept, for the loop: two runs in line that wait for one model do not ask it twice a second. A test shortens it. */
    static volatile long PROBE_KEPT_MS = 15_000;
    private final Map<String, long[]> probed = new ConcurrentHashMap<>();

    /** Whether the model a job runs on answers now, by a look kept {@link #PROBE_KEPT_MS}. */
    private boolean answersNow(String drive, ModelEntries.Entry entry) {
        String key = drive + "|" + (entry == null ? "" : entry.model());
        long now = System.currentTimeMillis();
        long[] had = probed.get(key);
        if (had != null && now - had[0] < PROBE_KEPT_MS) return had[1] == 1;
        boolean answers = entry != null ? Crews.driveState(entry.drive(), entry.model(), Duration.ofSeconds(20)) == Crews.DriveState.ANSWERS : PROBE.test(drive);
        probed.put(key, new long[]{now, answers ? 1 : 0});
        return answers;
    }

    /** The look the loop takes at a drive; a test puts its own stand-in's state there. */
    static volatile Predicate<String> PROBE = Crews::driveAnswersNow;

    /** Whether the line holds a job parked for its model on {@code drive}, other than {@code id}: it goes on first. */
    private boolean parkedAhead(String drive, String id) throws IOException {
        for (String other : List.copyOf(queue)) {
            if (other.equals(id)) continue;
            ObjectNode o = get(other);
            if (o != null && "queued".equals(o.path("state").asText()) && o.path("model_away").isObject()
                    && drive.equals(o.path("drive").asText(drive))) return true;   // the drive the worker gave it, as this one's
        }
        return false;
    }

    /** Called between a worker's look at a queued job and its claim of it; a test puts another process's step there. */
    static volatile Consumer<String> CLAIMING = id -> { };

    /** Told of each job whose run a worker has ended and written down (done, failed, stopped, stopped at a cap): a test waits on it. */
    static volatile Consumer<String> ENDED = id -> { };

    /**
     * Called when a worker looked at a queued job and put it back in the line, with why: {@code held} (the person's pause or hours),
     * {@code model} (no model answers for it yet), {@code crews} (the nightly tasks run on the first worker only). A test's view of what
     * the worker decided.
     */
    static volatile BiConsumer<String, String> DEFERRED = (id, why) -> { };

    /**
     * A queued job made this worker's: under the job's lock, the one a stop and a terminal's run of the job take in every process
     * ({@link #underFilingLock}), the record is read again and set running only when it is still queued and no worker of this process has
     * it. Null when it is not: another process started it, or it was stopped, since the worker looked. Before 0.7.6 the look and the
     * claim were one step under this process's own lock alone, and a terminal could take a job the restarted service was claiming at the
     * same moment: both ran it.
     */
    private ObjectNode claim(String id, ModelEntries.Entry entry, String drive) throws IOException {
        return underFilingLock(id, () -> {
            synchronized (this) {
                ObjectNode j = get(id);
                if (j == null || !"queued".equals(j.path("state").asText()) || running.contains(id) || !Files.exists(activeDir().resolve(id + ".json"))) return null;
                j.remove("waiting");
                Files.deleteIfExists(awayMarker(id));
                if (j.path("model_away").isObject()) {   // a parked job: its model answered, and its wait ends here
                    try { waited(j, System.currentTimeMillis() - Instant.parse(j.path("model_away").path("since").asText("")).toEpochMilli()); } catch (Exception unreadable) { }
                    j.remove("model_away");
                    Crews.log(store, logName(id), "the model answers again; the run goes on from its kept work", 0);
                }
                j.put("state", "running");
                // a job that resumes keeps the time it first started; the time it resumed is when its progress is measured from
                if (j.path("interruptions").isArray() && j.hasNonNull("started_at")) j.put("resumed_at", Instant.now().toString());
                else j.put("started_at", Instant.now().toString());
                if (entry != null) j.put("drive", entry.drive()); else if (!drive.isEmpty()) j.put("drive", drive);   // the job record names the server it ran on
                writeActive(j);
                running.add(id);
                return j;
            }
        });
    }

    // ---- views ----

    /** The investigation id a done research job produced, or null. */
    public static String investigationOf(ObjectNode j) {
        String r = j.path("result").asText("");
        var m = Pattern.compile("^investigation (I-\\d+-[a-z0-9-]+)").matcher(r);
        return m.find() ? m.group(1) : null;
    }

    /** How long a research run may show no progress before it is said to show none; a test shortens it. RESEARCHZOSHO_STALL_MINUTES, 15 unless set. */
    static volatile long STALL_MS = Math.max(1, Config.getInt("RESEARCHZOSHO_STALL_MINUTES", 15)) * 60_000L;

    /**
     * The time of a running research run's last progress (or its start, before any) when that was {@link #STALL_MS} or more before {@code
     * now}; null when the run shows progress, or is no running research run.
     */
    static String noProgressSince(ObjectNode j, long now) {
        if (!"running".equals(j.path("state").asText()) || !"research".equals(j.path("kind").asText())) return null;
        String last = j.path("progress").path("at").asText(j.path("started_at").asText(""));
        String resumed = j.path("resumed_at").asText("");
        try {
            if (!resumed.isEmpty() && (last.isEmpty() || Instant.parse(resumed).isAfter(Instant.parse(last)))) last = resumed;   // a resumed run is measured from its resumption
            return now - Instant.parse(last).toEpochMilli() >= STALL_MS ? last : null;
        }
        catch (Exception unreadable) { return null; }
    }

    /**
     * How many seconds a program that follows a job waits before it asks for it again (0.8.0): a run going 10, a quick ask going 5, one in
     * line 15, one that waits for the person's answer 30, one a cap stopped 60; 0 once it has ended, when there is nothing to wait for.
     */
    static int pollAfter(ObjectNode j) {
        return switch (j.path("state").asText("")) {
            case "running" -> j.path("args").path("quick").asBoolean(false) ? 5 : 10;
            case "queued" -> 15;
            case OFFERED -> 30;
            case CAPPED -> 60;
            default -> 0;
        };
    }

    public static ObjectNode view(ObjectNode j) {
        ObjectNode r = M.createObjectNode();
        r.put("job_id", j.path("job_id").asText());
        r.put("kind", j.path("kind").asText());
        r.put("state", j.path("state").asText());
        r.put("patron", j.path("patron").asText());
        r.put("queued_at", j.path("queued_at").asText());
        if (j.hasNonNull("started_at")) r.put("started_at", j.get("started_at").asText());
        if (j.hasNonNull("ended_at")) r.put("ended_at", j.get("ended_at").asText());
        if (j.hasNonNull("drive")) r.put("drive", j.get("drive").asText());
        if (j.path("args").hasNonNull("model_entry")) r.put("model", j.path("args").path("model_entry").asText());
        if (j.path("args").hasNonNull("model_why")) r.put("model_why", j.path("args").path("model_why").asText());
        if (j.path("args").hasNonNull("cost_said")) r.put("cost_said", j.path("args").path("cost_said").asText());   // what the person was told of its cost before it started (0.8.5)
        if (j.path("args").path("cost_over").asBoolean(false)) r.put("cost_over", true);
        if (j.has("cap_next_step")) r.put("next_step_dollars", j.path("cap_next_step").asLong() / 1_000_000.0);   // stopped at a cap: what its next step could cost, which a resume waits to have room for
        else if (j.hasNonNull("use_said")) r.put("cost_said", j.get("use_said").asText());   // under an account service: the service's own sentence
        long start = j.hasNonNull("started_at") ? Instant.parse(j.get("started_at").asText()).toEpochMilli() : Instant.parse(j.path("queued_at").asText()).toEpochMilli();
        long end = j.hasNonNull("ended_at") ? Instant.parse(j.get("ended_at").asText()).toEpochMilli() : System.currentTimeMillis();
        r.put("elapsed_s", Math.max(0, (end - start) / 1000));
        r.put("restarted", j.path("restarted").asInt(0));
        String resumed = resumedSentence(j);
        if (!resumed.isEmpty()) {   // where a job a restart or an update interrupted picked up, or that it began again
            r.put("resumed", resumed);
            JsonNode last = j.path("interruptions").get(j.path("interruptions").size() - 1);
            ObjectNode o = r.putObject("resume");
            o.put("why", last.path("why").asText(UNCLEAN)); if (last.hasNonNull("to")) o.put("to", last.get("to").asText());
            o.put("said", last.path("said").asText("")); o.put("at", last.path("at").asText(""));
            if (last.hasNonNull("from")) o.put("from", last.get("from").asText());   // taken up again (0.8.5): the state it was taken up from
            if (j.hasNonNull("started_over")) o.put("started_over", j.get("started_over").asText());
        }
        if (j.has("progress") && j.get("progress").isObject()) r.set("progress", j.get("progress"));
        String stalled = noProgressSince(j, System.currentTimeMillis());
        if (stalled != null) r.put("no_progress_since", stalled);
        if (j.hasNonNull("waiting")) r.put("waiting", j.get("waiting").asText());
        if (j.path("model_away").isObject()) {   // waiting for its model (0.8.5): since when, the server, what it did, and the sentence a person reads
            ObjectNode w = r.putObject("waiting_for_model");
            w.setAll((ObjectNode) j.get("model_away").deepCopy());
            w.put("said", waitingSentence(j, System.currentTimeMillis()));
        }
        if (j.path("model_waited_ms").asLong(0) > 0) r.put("waited_for_model_s", j.path("model_waited_ms").asLong() / 1000);
        if (j.hasNonNull("kept_until") && takesUp(j)) {   // a failed or stopped run that can be taken up again (0.8.5): until when, and how
            ObjectNode t = r.putObject("take_up");
            t.put("until", j.get("kept_until").asText());
            t.put("command", "researchzosho jobs " + j.path("job_id").asText() + " --resume");
            t.put("reason", plainReason(j.path("result").asText("")));
        }
        JsonNode ja = j.path("args");
        if (ja.hasNonNull("title")) r.put("title", ja.get("title").asText());
        if (Translation.JOB_KIND.equals(j.path("kind").asText()) && ja.hasNonNull("notes")) r.put("notes", ja.get("notes").asText());   // a document's translation: where what its checks still doubt goes, as filed
        if (Translation.JOB_KIND.equals(j.path("kind").asText())) r.set("translation", TranslationWho.facts(j));   // and who does what in it, from the facts its record keeps
        if (ja.path("priority").asBoolean(false)) r.put("priority", true);
        if (ja.hasNonNull("delta_of")) r.put("delta_of", ja.get("delta_of").asText());
        if (ja.hasNonNull("content_check")) r.put("content_check", ja.get("content_check").asText());
        if (ja.has("content_suggestion") && ja.get("content_suggestion").isObject()) r.set("content_suggestion", ja.get("content_suggestion"));
        if (OFFERED.equals(j.path("state").asText())) {
            List<String> waits = new ArrayList<>();
            if (helpWaits(j)) waits.add("waiting for your answer: the library showed where to find help and asked whether to research this question; with no answer by "
                    + j.path("offer_until").asText() + " it is not started");
            if (fieldWaits(j)) waits.add((waits.isEmpty() ? "waiting for your answer: " : "then ") + ("stop".equals(j.path("on_no").asText())
                ? "the library asked whether to start a second run of this question in " + j.path("offered").asText("another")
                  + " mode; it starts only on a yes, and with no answer by " + j.path("offer_until").asText() + " it is not started"
                : "the library asked whether to research this question in " + j.path("offered").asText("another")
                  + " mode; with no answer it starts as ordinary research at " + j.path("offer_until").asText()));
            if (contentWaits(j)) {
                List<String> offered = new ArrayList<>(); for (JsonNode c : j.path("offered_content")) offered.add(c.asText());
                waits.add((waits.isEmpty() ? "waiting for your answer: " : "then ") + "the library asked whether to let in " + ContentOffer.described(offered)
                        + " for this question's run; with no answer it starts with that material left out at " + j.path("offer_until").asText());
            }
            if (choiceWaits(j)) {
                List<String> cs = new ArrayList<>(); int n = 0; for (JsonNode c : j.path("offered_choices")) cs.add(++n + " " + c.asText());
                waits.add((waits.isEmpty() ? "waiting for your answer: " : "then ") + j.path("offered_question").asText("the library asked which of these is meant.") + " Choices: " + String.join(", ", cs)
                        + "; answer with op=choose and the number or the name; with no answer by " + j.path("offer_until").asText() + " it is not started");
            }
            // a run the service held says in its own words what it waits for (the help, and how the yes is given), then the rule
            String own = j.path("waiting").asText("");
            r.put("waiting", (own.isEmpty() ? "" : own + "\n\n") + String.join("; ", waits));
        }
        if (j.path("offered_choices").isArray()) { r.set("offered_choices", j.get("offered_choices")); r.put("offered_question", j.path("offered_question").asText("")); if (j.has("chosen")) r.put("chosen", j.path("chosen").asText()); }
        if (j.path("args").hasNonNull("field")) r.put("field", j.path("args").path("field").asText());
        if (j.path("args").path("allow").isArray() && !j.path("args").path("allow").isEmpty()) r.set("allow", j.path("args").path("allow").deepCopy());   // what the run lets in, because the person asked
        if (j.path("declined").isObject()) r.set("declined", j.get("declined"));   // the model declined the run or parts of it: said, never as a failure
        if (j.path("checks").isObject()) r.set("checks", j.get("checks"));   // whether the report's answer is about its question, and whether the report waits for the keeper
        JsonNode q = j.path("args").get("question");
        if (q != null) r.put("question", q.asText());
        String st = j.path("state").asText();
        if (!"queued".equals(st) && !"running".equals(st) && !OFFERED.equals(st)) {
            r.put("result", j.path("result").asText(""));
            r.put("is_error", j.path("is_error").asBoolean(false));
            String inv = investigationOf(j);
            if (inv != null) r.put("investigation", inv);
        }
        return r;
    }

    /** A patron may see its own jobs and the crews'. */
    public static boolean visibleTo(Patrons.Patron patron, ObjectNode j) {
        // whoever may read the library sees every run: who can open the library decides what they see, and nothing is hidden per
        // person (the rule of 2026-09-23). A named program used to see only its own runs; a program's next session, with a new id,
        // could not find the run its last one had filed and read "nothing is running" while it ran (2026-10-07). The browser had the
        // same fault earlier: the Runs page said nothing ran while a program's run had been going for half an hour (2026-09-11).
        return true;
    }
}
