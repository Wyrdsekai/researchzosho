package org.researchzosho.librarian;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import org.researchzosho.Config;
import org.researchzosho.drive.DriveClient;
import org.researchzosho.drive.DeclineJudge;
import org.researchzosho.tools.Parts;
/**
 * The per-run trace: every model call a research run makes, with the EXACT request messages, the tools
 * offered, the reply's shape, the server's usage and the latency, one JSON line each, plus the runner's own
 * events (a compaction: what was fitted and how much was cut). One file per run under
 * {@code catalog/traces/<job>.jsonl}; the newest {@link #KEEP} are kept.
 *
 * <p>It is the instrument. "The writer never saw lanes four and five" (0.1.6) was found by a reader of the
 * write-up; with this file it is one grep. {@code RESEARCHZOSHO_TRACE=off} turns it off.
 *
 * <p>Every call's {@code seat} is the STAGE of the run it was made in ({@link #stage}): plan, workers, critic, write-up, topic-check,
 * analysis, cite-check, revise; a call made outside a named stage keeps the name of the drive it went to (workers, judge). {@code drive}
 * says which of the two drives took it, whatever the stage. The first chat call of each stage (each worker's first, the writer's first,
 * a second write-up's first) keeps the model's reasoning text, when the server returns it, and what it answered in words, each up to
 * {@link #REASONING_CHARS} characters: a write-up whose first visible act was a fetch on another subject had spent 1,600 tokens on
 * reasoning the trace did not hold, so its cause could not be read back (2026-11-05).
 *
 * <p><b>Which step waited for which (2026-12-01).</b> Every line has an {@code id}, a number unique in the run in the order the lines are
 * written, and a {@code lane}: the unit of work it belongs to ({@code plan}, {@code worker:1.3}, {@code critic}, {@code writer},
 * {@code check:41}, {@code revise}, {@code recheck:3}…), whose steps follow one another. A step (a model call, a tool action) also has
 * {@code began} (epoch milliseconds) beside its {@code latency_ms} or {@code ms}, and {@code stage}. What a step needs is said so:
 * <ul>
 *   <li>by default, the step before it in its lane;</li>
 *   <li>{@code after}: the ids of more steps it could not begin before (a lane's first step names what it waited for: a worker's first
 *       turn the plan, the critic every worker's last step);</li>
 *   <li>{@code free}: true when it ran after the step before it in its lane only because of how the loop is written, and read nothing
 *       that step computed; its needs are then {@code after} alone.</li>
 * </ul>
 * So a step needs {@code after}, plus the step before it in its lane unless {@code free}. A line written while another step runs on
 * the same thread (a page check inside a fetch, a decline check inside the call whose reply it reads) is inside that step: its lane is
 * the step's lane with a part after a slash, and the step's line lists it in {@code inner}; its time is within the step's.
 *
 * <p>Beside the calls through the two drives ({@link #wrap}), the trace holds each question of the library's own judges (the page check,
 * the decline check: {@code kind: judge}) and every other send to a model server made on a run's threads that no line covers
 * ({@code kind: send}: the pictures' eyes, a tool's own model), and one {@code capture: tool} line per tool action of a reader's or the
 * writer's turn: its name, its time, and what it did in a few numbers, never text. None of these new lines is counted in {@link #totals},
 * which says what it said before. A judge's line names the model that answered it ({@code model}, when its sends said one), and a page
 * check asked of the page check's own server says so ({@code drive: page-check}), so a what-if can put those questions on a server of their own.
 * A guard model's question about a page is a judge's line of its own ({@code seat} and {@code drive}: page-guard), with what it decided
 * ({@code decided}: let through, or asked on) and how its answer read ({@code by}), never the page's text.
 */
public final class RunTrace implements AutoCloseable, Declines.Notes, DriveClient.Watch, Parts.Sink {
    private static final ObjectMapper M = new ObjectMapper();
    static final int KEEP = Config.getInt("RESEARCHZOSHO_TRACE_KEEP", 50);
    static boolean enabled() { return !"off".equalsIgnoreCase(Config.get("RESEARCHZOSHO_TRACE", "on")); }

    private final Path file;
    private final String runId;
    final AtomicInteger calls = new AtomicInteger();
    final AtomicLong promptTokens = new AtomicLong(), completionTokens = new AtomicLong(), latencyMs = new AtomicLong();
    final AtomicInteger compactions = new AtomicInteger();
    /** The last id written; ids rise in the order lines are written (guarded by this trace). */
    private long lastId = 0;

    private RunTrace(Path file, String runId) { this.file = file; this.runId = runId; }

    /** Whether this trace writes: a run whose trace is off pays for none of what follows. */
    public boolean on() { return file != null; }

    /** The clock the trace reads its times from; a test sets one of its own, so that no test reads or waits on real time. */
    public interface Clock { long nanos(); long millis(); }
    static final Clock SYSTEM = new Clock() {
        @Override public long nanos() { return System.nanoTime(); }
        @Override public long millis() { return System.currentTimeMillis(); }
    };
    private volatile Clock clock = SYSTEM;
    /** Tests: the clock this trace reads. */
    void clock(Clock c) { clock = c == null ? SYSTEM : c; }

    /** The stages of a run, as the trace names them in {@code seat}. */
    public static final String PLAN = "plan", WORKERS = "workers", CRITIC = "critic", WRITE_UP = "write-up", TOPIC_CHECK = "topic-check",
            ANALYSIS = "analysis", CITE_CHECK = "cite-check", REVISE = "revise";

    /** How much of the reasoning, and of the words, of a stage's first call the trace keeps; 0 keeps none (RESEARCHZOSHO_TRACE_REASONING). */
    static final int REASONING_CHARS = 8_000;
    static int reasoningChars() { return Math.max(0, Config.getInt("RESEARCHZOSHO_TRACE_REASONING", REASONING_CHARS)); }

    /** One stage as it runs on one thread: its name, and whether its first chat call has been written. */
    private static final class Stage {
        final String name;
        final AtomicBoolean first = new AtomicBoolean(true);
        Stage(String name) { this.name = name; }
    }

    private static final ThreadLocal<Stage> STAGE = new ThreadLocal<>();

    /** Closes a {@link #stage}: the stage named before it is the stage again. */
    public interface Scope extends AutoCloseable { @Override void close(); }

    /** A scope that does nothing: what every lane call gives where no trace is on. */
    public static final Scope NOTHING = () -> { };

    /**
     * Until the returned scope closes, the model calls on this thread belong to the stage {@code name}: the trace writes it as their
     * seat, and keeps the reasoning of the first of them. Opening a stage again (a second write-up, another worker) starts a new one
     * with a first call of its own. It costs nothing where no trace is open.
     */
    public static Scope stage(String name) {
        Stage outer = STAGE.get();
        STAGE.set(new Stage(name == null || name.isBlank() ? "" : name.strip()));
        return () -> { if (outer == null) STAGE.remove(); else STAGE.set(outer); };
    }

    /** The stage named on this thread; "" when none is. */
    static String stageNow() { Stage s = STAGE.get(); return s == null ? "" : s.name; }

    // ---- lanes: which step waited for which ----

    private static final long[] NO_IDS = new long[0];

    /**
     * A unit of work whose steps follow one another because each needs the one before: its name, what its first step waited for
     * ({@code first}), its last step, and the marks the next step written in it takes. A group's lanes (the clauses of the cite-check)
     * are beside one another inside it, named as given.
     */
    public static final class Lane {
        final String name;
        final long[] first;
        final boolean group;
        volatile long last;          // its last step's id; 0 before its first
        volatile long[] after;       // what its next step waits for beside the step before it
        volatile boolean free;       // its next step does not need the step before it
        int tools;                   // its tool actions so far: they name the lanes of what they ask a model by themselves
        final List<Lane> parts = new CopyOnWriteArrayList<>();

        Lane(String name, long[] first, boolean group) { this.name = name; this.first = first == null ? NO_IDS : first; this.group = group; }

        public String name() { return name; }
        public long last() { return last; }

        /**
         * What a step after this lane waits for: its last step and what a next step of it was marked to wait for (the other actions of its
         * last turn), and the ends of the lanes inside it; when it wrote nothing, what its first step would have waited for.
         */
        public long[] end() {
            TreeSet<Long> out = new TreeSet<>();
            long l = last; long[] a = after;
            if (l > 0) { out.add(l); if (a != null) for (long x : a) out.add(x); }
            for (Lane p : parts) for (long x : p.end()) out.add(x);
            if (out.isEmpty()) { for (long x : first) out.add(x); if (a != null) for (long x : a) out.add(x); }
            return ids(out);
        }

        /** Its next step waits for these too ({@code free} says it does not need the step before it). */
        synchronized void mark(boolean free, long[] ids) { this.after = union(this.after, ids); this.free = free; }
    }

    /** The lane of nothing: what a lane is where no trace is on. */
    public static final Lane NONE = new Lane("", NO_IDS, false);

    /** Where a line written on no lane goes: a direct call through a wrapped drive, an event outside a run's threads. */
    private final Lane outside = new Lane("outside", NO_IDS, false);

    /** A step running on a thread: what its line is written into, and what is written inside it. */
    public static final class Step {
        final Here here; final Step outer; final boolean covers, tool; final Lane lane;
        final String laneName, innerLane, name;
        final long t0, began;
        final List<Long> inner = new ArrayList<>();
        final Map<String, Long> parts = new LinkedHashMap<>(), said = new LinkedHashMap<>();
        String seat = "", model = "", server = ""; int chars;
        DriveClient.UsageNow before;
        boolean closed, judge;
        /** A judge question's tokens, from what its own sends' answers said: prompt, completion, cached (-1 while none said it); null before any said. */
        long[] answered;
        Step(Here here, Step outer, boolean covers, boolean tool, Lane lane, String laneName, String innerLane, String name, long t0, long began) {
            this.here = here; this.outer = outer; this.covers = covers; this.tool = tool; this.lane = lane; this.laneName = laneName; this.innerLane = innerLane; this.name = name; this.t0 = t0; this.began = began;
        }
    }

    /** What a thread of a run is in: the trace, its lane, the innermost step running on it. */
    private static final class Here {
        final RunTrace trace; final Lane lane; Step step;
        Here(RunTrace trace, Lane lane, Step step) { this.trace = trace; this.lane = lane; this.step = step; }
    }

    private static final ThreadLocal<Here> HERE = new ThreadLocal<>();

    private Here here() { Here h = HERE.get(); return h != null && h.trace == this ? h : null; }

    /** A lane of this run, not yet entered, after {@code after}; {@link #NONE} when this trace is off. */
    public Lane lane(String name, long... after) { return file == null ? NONE : new Lane(name, after, false); }

    /**
     * Until the returned scope closes, the lines written on this thread belong to {@code l}, and the run's sends and the parts of its
     * steps on this thread are watched. Nothing is done where this trace is off.
     */
    public Scope enter(Lane l) {
        if (file == null || l == null || l == NONE) return NOTHING;
        Here was = HERE.get();
        Here h = new Here(this, l, was != null && was.trace == this ? was.step : null);   // a lane entered inside a step is within it
        HERE.set(h);
        DriveClient.Watch w = DriveClient.watchSends(this);
        Parts.Sink p = Parts.use(this);
        return () -> { Parts.use(p); DriveClient.watchSends(w); if (was == null) HERE.remove(); else HERE.set(was); };
    }

    /** A lane after the steps before it in this thread's lane, not entered: a reader's, which its own thread enters. */
    public Lane from(String name) {
        if (file == null) return NONE;
        Here h = here();
        return new Lane(name, h == null ? NO_IDS : h.lane.end(), false);
    }

    /** A lane after the steps before it in this thread's lane, entered now; when it closes, the next step of this thread's lane waits for its end. */
    public Scope then(String name) { return then(name, false); }

    /** The same; {@code group}: the lanes opened {@link #beside} inside it are beside one another (the clauses of the cite-check). */
    public Scope then(String name, boolean group) {
        if (file == null) return NOTHING;
        Here h = here();
        if (h == null) return NOTHING;
        Lane l = new Lane(name, h.lane.end(), group);
        Lane back = h.lane;
        Scope s = enter(l);
        return () -> { s.close(); synchronized (back) { back.after = l.end(); back.free = false; } };
    }

    /** The next step of this thread's lane waits for the ends of these lanes (a round of readers), and for nothing it waited for before. */
    public void joined(List<Lane> lanes) {
        if (file == null) return;
        Here h = here();
        if (h == null) return;
        TreeSet<Long> out = new TreeSet<>();
        for (Lane l : lanes) for (long x : l.end()) out.add(x);
        synchronized (h.lane) { h.lane.after = ids(out); h.lane.free = false; }
    }

    /**
     * A lane beside the others inside this thread's lane, entered now, after what that lane's next step would wait for: a clause of the
     * cite-check, beside every other clause. Nothing where no trace is on this thread.
     */
    public static Scope beside(String name) {
        Place p = place();
        return p.enter(p.beside(name));
    }

    /**
     * This thread's lane, kept to make lanes beside one another inside it later and to enter them on other threads: the clauses of the
     * cite-check read side by side ({@code CiteCheck.Ahead}), each in a lane of its own entered on the thread that reads it. {@link #NOWHERE}
     * where no trace is on this thread.
     */
    public static Place place() { Here h = HERE.get(); return h == null ? NOWHERE : new Place(h.trace, h.lane); }

    /** The place of nothing: what {@link #place} is where no trace is on. */
    public static final Place NOWHERE = new Place(null, NONE);

    /** A lane of a run, to make lanes inside: the trace it is of, and the lane. */
    public static final class Place {
        private final RunTrace trace;
        private final Lane lane;
        private Place(RunTrace trace, Lane lane) { this.trace = trace; this.lane = lane; }

        /** A lane beside the others inside this one, after what its next step would wait for, as {@link RunTrace#beside} makes it; not entered. */
        public Lane beside(String name) {
            if (trace == null) return NONE;
            long last = lane.last;
            Lane l = new Lane(lane.group ? name : lane.name + "/" + name, last > 0 ? new long[]{last} : lane.first, false);
            lane.parts.add(l);
            return l;
        }

        /** Until the returned scope closes, the lines written on this thread belong to {@code l}, a lane of this place's trace. */
        public Scope enter(Lane l) { return trace == null ? NOTHING : trace.enter(l); }

        /**
         * One line in {@code l} that says its steps were read ahead and their decision dropped ({@code dropped: true}): a clause of the
         * cite-check started beside the others whose decision was never applied (the check stopped before it), or decided again on the
         * check's thread ({@code again: true}); {@code turnsBack}, the turns it had taken, given back to the budget. Its lines stay, as
         * the reads were made; this line is no step.
         */
        public void dropped(Lane l, int turnsBack, boolean again) {
            if (trace == null || l == null || l == NONE) return;
            try (Scope s = trace.enter(l)) {
                ObjectNode o = M.createObjectNode();
                o.put("dropped", true); o.put("turns_back", turnsBack);
                if (again) o.put("again", true);
                trace.event("read-ahead", o);
            } catch (RuntimeException ignored) { }   // the trace never breaks a run
        }
    }

    /** The id of the last step of this thread's lane; 0 when none or no trace is on. */
    public long lastHere() { if (file == null) return 0; Here h = here(); return h == null ? 0 : h.lane.last; }

    /** The next step of this thread's lane waits for these steps too, and for the step before it. */
    public void next(long... ids) {
        if (file == null) return;
        try { Here h = here(); if (h != null) h.lane.mark(false, ids); } catch (RuntimeException ignored) { }   // the trace never breaks a run
    }

    /** A step begins on this thread: its frame, on top of the steps running here. */
    private Step open(Here h, boolean covers, boolean tool, String kind, String name) {
        Step outer = h.step;
        String laneName = outer == null ? h.lane.name : outer.innerLane;
        String inner;
        if (tool) { int n = ++h.lane.tools; inner = laneName + "/" + ("web_fetch".equals(name) ? "page" : name) + ":" + n; }
        else inner = laneName + "/" + kind;
        Clock c = clock;
        Step s = new Step(h, outer, covers, tool, h.lane, laneName, inner, name == null ? "" : name, c.nanos(), c.millis());
        h.step = s;
        return s;
    }

    /** A step ends: the steps it was running inside are the ones running again. */
    private static void close(Step s) {
        if (s == null || s.closed) return;
        s.closed = true;
        Here h = s.here;
        for (Step x = h.step; x != null; x = x.outer) if (x == s) { h.step = s.outer; break; }
    }

    /**
     * A step's line written in its place: its stage, when it began, what ran inside it; and, when it is a step of its lane and not inside
     * another, what it waited for (the lane's marks, which it takes) and its id as the lane's last.
     */
    private long placed(ObjectNode line, Here h, Step own, long began) {
        String stage = stageNow();
        if (!stage.isEmpty()) line.put("stage", stage);
        line.put("began", began);
        if (own != null && !own.inner.isEmpty()) { ArrayNode a = line.putArray("inner"); for (long i : own.inner) a.add(i); }
        Step outer = own != null ? own.outer : h == null ? null : h.step;
        if (outer != null) {   // inside another step: that step's line names it
            line.put("lane", outer.innerLane);
            long id = write(line);
            if (id > 0) outer.inner.add(id);
            return id;
        }
        Lane lane = own != null ? own.lane : h == null ? outside : h.lane;
        synchronized (lane) {
            line.put("lane", lane.name);
            long[] after; boolean free;
            if (lane.last == 0) { after = union(lane.first, lane.after); free = false; }   // a lane's first step names what it waited for
            else { after = lane.after == null ? NO_IDS : lane.after; free = lane.free; }
            lane.after = null; lane.free = false;
            if (after.length > 0) { ArrayNode a = line.putArray("after"); for (long x : after) a.add(x); }
            if (free) line.put("free", true);
            long id = write(line);
            if (id > 0) lane.last = id;
            return id;
        }
    }

    // ---- the tool actions of a turn ----

    /** A tool action begins on this thread: its step, which times it and holds what it asks a model by itself. Null where no trace is on. */
    public Step tool(String name) {
        if (file == null) return null;
        try { Here h = here(); return h == null ? null : open(h, false, true, "tool", name); }
        catch (RuntimeException e) { return null; }   // the trace never breaks a run
    }

    /**
     * The tool action ended: its line, with {@code did} (a few numbers of what it did: never text), its parts (the fetch, the conversion,
     * the page check), and what it needs: {@code free} when not the step before it in its lane, and {@code after}. Its id.
     */
    public long tool(Step s, ObjectNode did, boolean free, long... after) {
        if (s == null || file == null) return 0;
        try {
            close(s);
            long ms = (clock.nanos() - s.t0) / 1_000_000;
            ObjectNode line = M.createObjectNode();
            line.put("capture", "tool"); line.put("kind", "tool"); line.put("name", s.name);
            line.put("ms", ms);
            if (!s.parts.isEmpty()) { ObjectNode p = line.putObject("parts"); for (var e : s.parts.entrySet()) p.put(e.getKey() + "_ms", e.getValue() / 1_000_000); }
            ObjectNode d = line.putObject("did");
            for (var e : s.said.entrySet()) d.put(e.getKey(), e.getValue());
            if (did != null) d.setAll(did);
            if (s.outer == null) s.lane.mark(free, after);
            return placed(line, s.here, s, s.began);
        } catch (RuntimeException e) { return 0; }   // the trace never breaks a run
    }

    // ---- the run's other model calls, as they pass (DriveClient.Watch) ----

    /** A send inside a judge's question: its answer's tokens are the question's (the typed judge's answer says them, and leaves no reading behind). */
    private record Covered(Step judge) { }

    /**
     * A send no line covers begins: a step of its own (seat: the tool it is inside, else its lane's kind). Inside a call through a drive the
     * trace sees: nothing, that call's line is its line. Inside a judge's question: its tokens go to the question's line.
     */
    @Override public Object sending(String drive, String model, String sent) {
        try {
            Here h = here();
            if (h != null && h.step != null && h.step.covers) {
                if (!h.step.judge) return null;
                if (model != null && !model.isBlank()) h.step.model = model;   // the model that answered the question: on its line
                return new Covered(h.step);
            }
            if (h == null) return null;
            String seat = h.step != null && h.step.tool ? h.step.name : kindOf(h.lane.name);
            Step s = open(h, true, false, "send", "");
            s.seat = seat; s.model = model == null ? "" : model; s.chars = sent == null ? 0 : sent.length();
            return s;
        } catch (RuntimeException e) { return null; }
    }

    @Override public void sent(Object mark, DriveClient.Sent answer, Throwable failed) {
        if (mark instanceof Covered c) {
            long[] u = answer == null ? null : usageIn(answer.body());
            if (u != null) {
                long[] t = c.judge().answered == null ? new long[]{0, 0, -1} : c.judge().answered;
                t[0] += u[0]; t[1] += u[1]; if (u[2] >= 0) t[2] = Math.max(0, t[2]) + u[2];
                c.judge().answered = t;
            }
            return;
        }
        if (!(mark instanceof Step s)) return;
        try {
            close(s);
            ObjectNode line = M.createObjectNode();
            line.put("capture", "llm_call"); line.put("seat", s.seat); line.put("kind", "send"); line.put("model", s.model);
            line.put("prompt_chars", s.chars);
            line.put("latency_ms", (clock.nanos() - s.t0) / 1_000_000);
            if (answer != null) { line.put("status", answer.status()); usageOf(answer.body(), line); }
            if (failed != null) line.put("error", failed.getClass().getSimpleName());   // the kind only: a server's words may carry what was sent
            placed(line, s.here, s, s.began);
        } catch (RuntimeException ignored) { }
    }

    /** A question of the library's own judge (page-check, picture-check, decline-check) begins: a line of its own; its sends are its. */
    @Override public Object asking(String seat, int chars) { return asking(seat, chars, ""); }

    /** The same; {@code server}: the server it is asked of where that is not the run's own model ("page-check"), written on its line as its {@code drive}. */
    @Override public Object asking(String seat, int chars, String server) {
        try {
            Here h = here();
            if (h == null) return null;
            Step s = open(h, true, false, seat, "");
            s.seat = seat == null ? "" : seat; s.chars = chars; s.judge = true; s.server = server == null ? "" : server;
            s.before = DriveClient.usageNow();
            return s;
        } catch (RuntimeException e) { return null; }
    }

    @Override public void asked(Object mark, String by, Throwable failed) { asked(mark, by, failed, ""); }

    /** The same; {@code decided}: what the question decided, written on its line when it says ("let through" or "asked on": the guard model's). */
    @Override public void asked(Object mark, String by, Throwable failed, String decided) {
        if (!(mark instanceof Step s)) return;
        try {
            close(s);
            ObjectNode line = M.createObjectNode();
            line.put("capture", "llm_call"); line.put("seat", s.seat); line.put("kind", "judge"); line.put("by", by == null ? "" : by);
            if (decided != null && !decided.isEmpty()) line.put("decided", decided);   // the guard model's: the page let through the two questions, or asked on
            if (!s.server.isEmpty()) line.put("drive", s.server);   // the page check's own server, or the guard's, which a what-if puts on a server of its own
            if (!s.model.isEmpty()) line.put("model", s.model);
            line.put("reads_chars", s.chars);
            line.put("latency_ms", (clock.nanos() - s.t0) / 1_000_000);
            DriveClient.UsageNow now = DriveClient.usageNow();   // else the judge's own when its call said one: the reading changed
            if (s.answered != null) usage(line, new long[]{s.answered[0], s.answered[1]}, s.answered[2]);   // what the answers to its sends said
            else if (now.usage() != null && (s.before == null || !Arrays.equals(now.usage(), s.before.usage()) || now.cached() != s.before.cached())) usage(line, now.usage(), now.cached());
            if (failed != null) line.put("error", failed.getClass().getSimpleName());   // the kind only: a server's words may carry what was sent
            placed(line, s.here, s, s.began);
        } catch (RuntimeException ignored) { }
    }

    // ---- the parts of a step (Parts.Sink) ----

    @Override public long nanos() { return clock.nanos(); }

    @Override public long took(String part, long since) {
        long now = clock.nanos();
        Step s = toolStep();
        if (s != null) s.parts.merge(part, Math.max(0, now - since), Long::sum);
        return now;
    }

    @Override public void said(String what, long n) { Step s = toolStep(); if (s != null) s.said.put(what, n); }

    private Step toolStep() { Here h = here(); for (Step s = h == null ? null : h.step; s != null; s = s.outer) if (s.tool) return s; return null; }

    // ----

    /** The trace for a run, or a silent one when tracing is off or the directory cannot be made. */
    public static RunTrace open(LibraryStore store, String runId) {
        if (store == null || !enabled()) return new RunTrace(null, runId);
        try {
            Path dir = store.root().resolve("catalog").resolve("traces");
            Files.createDirectories(dir);
            prune(dir, KEEP - 1);
            return new RunTrace(dir.resolve(runId.replaceAll("[^A-Za-z0-9._-]", "_") + ".jsonl"), runId);
        } catch (IOException e) { return new RunTrace(null, runId); }
    }

    public static Path fileFor(LibraryStore store, String runId) {
        return store.root().resolve("catalog").resolve("traces").resolve(runId.replaceAll("[^A-Za-z0-9._-]", "_") + ".jsonl");
    }

    /** Keep the newest {@code keep} trace files; the rest go. */
    static void prune(Path dir, int keep) throws IOException {
        List<Path> files = new ArrayList<>();
        try (var s = Files.list(dir)) { s.filter(p -> p.getFileName().toString().endsWith(".jsonl")).forEach(files::add); }
        files.sort((a, b) -> { try { return Files.getLastModifiedTime(b).compareTo(Files.getLastModifiedTime(a)); } catch (IOException e) { return 0; } });
        for (int i = Math.max(0, keep); i < files.size(); i++) Files.deleteIfExists(files.get(i));
    }

    /** One line, with its id; never throws — the trace never breaks a run. The id, 0 when nothing is written. */
    public synchronized long write(ObjectNode line) {
        if (file == null) return 0;
        long id = ++lastId;
        line.put("id", id);
        line.put("t", Instant.now().toString());
        line.put("run", runId);
        try { NotHolder.check(file); Files.writeString(file, line.toString() + "\n", StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.APPEND); }
        catch (IOException ignored) { }   // also a library another process holds now: its trace is not this one's to write
        return id;
    }

    /** A runner event: {@code compaction} (pieces, chars before, chars after), and anything else worth a line. */
    /** A reply the decline judge was not sure of, as a {@code decline_unsure} line. */
    @Override public void unsure(ObjectNode note) { event("decline_unsure", note); }
    /** A decline as it passed a watched seat, as a {@code declined} line. */
    @Override public void declined(ObjectNode note) { event("declined", note); }

    public void event(String type, ObjectNode data) {
        if ("compaction".equals(type)) compactions.incrementAndGet();
        ObjectNode o = M.createObjectNode(); o.put("capture", type); o.setAll(data);
        if (file != null) { Here h = here(); o.put("lane", h == null ? outside.name : h.step != null ? h.step.innerLane : h.lane.name); }   // an event is no step: it takes no lane's marks
        write(o);
    }

    /** The counters a ledger row takes. */
    public ObjectNode totals() {
        ObjectNode o = M.createObjectNode();
        o.put("calls", calls.get()); o.put("prompt_tokens", promptTokens.get()); o.put("completion_tokens", completionTokens.get());
        o.put("latency_ms", latencyMs.get()); o.put("compactions", compactions.get());
        return o;
    }

    @Override public void close() { }

    /** The drive seen through the trace: every call is written before its reply is returned. {@code seat} names which drive (workers, judge). */
    public Researcher.Drive wrap(Researcher.Drive delegate, String seat) {
        if (file == null) return delegate;
        RunTrace trace = this;
        return new Researcher.Drive() {
            @Override public ObjectNode chat(ArrayNode messages, ArrayNode tools, int maxTokens, String toolChoice) { return traced(false, messages, tools, maxTokens, toolChoice); }
            /** The decision turn goes to the drive's own (thinking off, sampling cold), not to its chat: seen through the trace it was a chat turn with the thinking on. */
            @Override public ObjectNode decide(ArrayNode messages, ArrayNode tools, int maxTokens, String toolChoice) { return traced(true, messages, tools, maxTokens, toolChoice); }
            /** The model's name is the drive's: the brain reads its tier off it, and seen through the trace every model was nameless, so every one was taken for a large one. */
            @Override public String model() { return delegate.model(); }
            private ObjectNode traced(boolean decide, ArrayNode messages, ArrayNode tools, int maxTokens, String toolChoice) {
                Here h = trace.here();
                Clock c = trace.clock;
                long t0 = c.nanos(), began = c.millis();
                Step own = h == null ? null : trace.open(h, true, false, "decline-check", "");   // the call's sends are this line's; a decline check of its reply is inside it
                ObjectNode line = M.createObjectNode();
                Stage stage = STAGE.get();
                line.put("capture", "llm_call"); seated(line, seat); line.put("kind", "chat");
                if (decide) line.put("decide", true);
                if (stage != null && !stage.name.isEmpty() && stage.first.compareAndSet(true, false)) line.put("first_of_stage", true);
                line.put("max_tokens", maxTokens); line.put("tool_choice", toolChoice == null ? "" : toolChoice);
                ArrayNode names = line.putArray("tools");
                if (tools != null) for (JsonNode t : tools) names.add(t.path("function").path("name").asText(t.path("name").asText("")));
                line.set("messages", messages == null ? M.createArrayNode() : messages.deepCopy());
                ObjectNode reply = null; String error = null;
                DriveClient.forgetUsage();
                try { reply = decide ? delegate.decide(messages, tools, maxTokens, toolChoice) : delegate.chat(messages, tools, maxTokens, toolChoice); return reply; }
                catch (RuntimeException e) { error = e.getMessage(); throw e; }
                finally { close(own); finish(line, t0, began, h, own, reply, error); }
            }
            @Override public String classify(ArrayNode messages, int maxTokens) {
                Here h = trace.here();
                Clock c = trace.clock;
                long t0 = c.nanos(), began = c.millis();
                Step own = h == null ? null : trace.open(h, true, false, "decline-check", "");
                ObjectNode line = M.createObjectNode();
                line.put("capture", "llm_call"); seated(line, seat); line.put("kind", "classify"); line.put("max_tokens", maxTokens);
                line.set("messages", messages == null ? M.createArrayNode() : messages.deepCopy());
                String out = ""; String error = null;
                DriveClient.forgetUsage();
                try { out = delegate.classify(messages, maxTokens); return out; }
                catch (RuntimeException e) { error = e.getMessage(); throw e; }   // a decline among them: the line says what the model declined
                finally { close(own); ObjectNode r = M.createObjectNode(); r.put("content_chars", out == null ? 0 : out.length()); r.put("head", head(out)); finish(line, t0, began, h, own, r, error); }
            }
            @Override public String prose(ArrayNode messages, int maxTokens) {
                Here h = trace.here();
                Clock c = trace.clock;
                long t0 = c.nanos(), began = c.millis();
                Step own = h == null ? null : trace.open(h, true, false, "decline-check", "");
                ObjectNode line = M.createObjectNode();
                line.put("capture", "llm_call"); seated(line, seat); line.put("kind", "prose"); line.put("max_tokens", maxTokens);
                line.set("messages", messages == null ? M.createArrayNode() : messages.deepCopy());
                String out = ""; String error = null;
                DriveClient.forgetUsage();
                try { out = delegate.prose(messages, maxTokens); return out; }
                catch (RuntimeException e) { error = e.getMessage(); throw e; }
                finally { close(own); ObjectNode r = M.createObjectNode(); r.put("content_chars", out == null ? 0 : out.length()); r.put("head", head(out)); finish(line, t0, began, h, own, r, error); }
            }
            @Override public int contextWindow() { return delegate.contextWindow(); }
            @Override public DeclineJudge declineJudge() { return delegate.declineJudge(); }
            /** The seat is the stage the call was made in, else the drive's own name; the drive is named beside it either way. */
            private void seated(ObjectNode line, String drive) {
                String stage = stageNow();
                line.put("seat", stage.isEmpty() ? drive : stage); line.put("drive", drive);
            }
            /** The start of a decision's reply, so a plan read as one sub-question can be read back (MiniMax M3 through OpenRouter, 2026-10-16: 4,000 characters the planner could not read, and only their count in the trace). */
            private static String head(String s) { return s == null ? "" : s.length() > 400 ? s.substring(0, 400) : s; }
            private void finish(ObjectNode line, long t0, long began, Here h, Step own, ObjectNode reply, String error) {
                long ms = (trace.clock.nanos() - t0) / 1_000_000;
                line.put("latency_ms", ms);
                trace.calls.incrementAndGet(); trace.latencyMs.addAndGet(ms);
                long[] u = DriveClient.lastUsage();
                if (u != null) { usage(line, u, DriveClient.lastCached()); trace.promptTokens.addAndGet(u[0]); trace.completionTokens.addAndGet(u[1]); }
                if (reply != null) {
                    ObjectNode r = line.putObject("reply");
                    if (reply.has("content_chars")) { r.put("content_chars", reply.get("content_chars").asInt()); if (reply.has("head")) r.put("head", reply.get("head").asText()); }
                    else {
                        String content = reply.path("content").asText(""), reasoning = reply.path("reasoning_content").asText(reply.path("reasoning").asText(""));   // OpenRouter's name for it is reasoning
                        r.put("content_chars", content.length());
                        if (!reasoning.isEmpty()) r.put("reasoning_chars", reasoning.length());
                        // the first call of a stage: what the model thought and what it said in words, so a stage that began on another subject can be read back
                        int keep = line.path("first_of_stage").asBoolean(false) ? reasoningChars() : 0;
                        if (keep > 0 && !reasoning.isEmpty()) r.put("reasoning", reasoning.length() > keep ? reasoning.substring(0, keep) : reasoning);
                        if (keep > 0 && !content.isEmpty()) r.put("content", content.length() > keep ? content.substring(0, keep) : content);
                        ArrayNode calls = r.putArray("tool_calls");
                        for (JsonNode c : reply.path("tool_calls")) {
                            ObjectNode tc = calls.addObject();
                            tc.put("name", c.path("function").path("name").asText(""));
                            tc.put("arguments", c.path("function").path("arguments").asText(""));
                        }
                    }
                }
                if (error != null) line.put("error", error);
                try { trace.placed(line, h, own, began); } catch (RuntimeException ignored) { }   // the trace never breaks a run
            }
        };
    }

    // ---- small helpers ----

    /** A line's usage: the prompt and completion tokens the server said, and its cached prompt tokens only where it said them ({@code cached} &lt; 0: it did not). */
    private static void usage(ObjectNode line, long[] u, long cached) {
        ObjectNode o = line.putObject("usage").put("prompt_tokens", u[0]).put("completion_tokens", u.length > 1 ? u[1] : 0);
        if (cached >= 0) o.put("cached_tokens", cached);
    }

    /** The usage a send's answer states, when it is one JSON object that has one: OpenAI's names, else Anthropic's; the cache only where stated. */
    private static void usageOf(String body, ObjectNode line) {
        long[] u = usageIn(body);
        if (u != null) usage(line, new long[]{u[0], u[1]}, u[2]);
    }

    /** {prompt, completion, cached (-1: not said)} from a send's answer, the cache as the model client reads it for the run's count; null when none said. */
    private static long[] usageIn(String body) {
        if (body == null || body.length() > 4_000_000) return null;
        String b = body.strip();
        if (!b.startsWith("{")) return null;
        try {
            JsonNode u = M.readTree(b).path("usage");
            if (!u.isObject()) return null;
            long prompt = u.has("prompt_tokens") ? u.path("prompt_tokens").asLong(0) : u.path("input_tokens").asLong(0);
            long out = u.has("completion_tokens") ? u.path("completion_tokens").asLong(0) : u.path("output_tokens").asLong(0);
            return new long[]{prompt, out, DriveClient.cachedSaid(u)};
        } catch (IOException | RuntimeException notJson) { return null; }   // a stream's text, or no usage: none said
    }

    /** A lane's kind: its name before the first colon or slash ("worker:1.3" is a worker's, "pictures" is the pictures'). */
    static String kindOf(String lane) {
        if (lane == null) return "";
        int a = lane.indexOf(':'), b = lane.indexOf('/');
        int at = a < 0 ? b : b < 0 ? a : Math.min(a, b);
        return at < 0 ? lane : lane.substring(0, at);
    }

    static long[] union(long[] a, long[] b) {
        if ((a == null || a.length == 0) && (b == null || b.length == 0)) return NO_IDS;
        TreeSet<Long> out = new TreeSet<>();
        if (a != null) for (long x : a) out.add(x);
        if (b != null) for (long x : b) out.add(x);
        return ids(out);
    }

    private static long[] ids(TreeSet<Long> s) { long[] out = new long[s.size()]; int i = 0; for (long x : s) out[i++] = x; return out; }
}
