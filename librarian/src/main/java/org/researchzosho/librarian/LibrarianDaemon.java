package org.researchzosho.librarian;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.nio.file.Files;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

import com.fasterxml.jackson.core.JacksonException;
import java.io.InputStream;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Function;
import org.researchzosho.tools.ContentPolicy;
import org.researchzosho.Config;
import org.researchzosho.Version;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.researchzosho.Stopping;
import org.researchzosho.drive.ContentJudge;
import org.researchzosho.drive.DriveClient;
import org.researchzosho.drive.ModelWait;
import org.researchzosho.drive.Gated;
import org.researchzosho.mcp.McpServer;
import org.researchzosho.mcp.Modern;
import org.researchzosho.drive.Declined;
import java.time.Duration;
import java.nio.file.Path;
import java.net.InetAddress;
import java.util.function.Predicate;
/**
 * The Librarian as a long-running process: the library protocol over HTTP (the transport the
 * SDKs speak), bearer tokens that PROVE a patron's did, overnight research jobs, and the crews.
 *
 * <p>Routes (JSON in, JSON out; see docs/LIBRARY_PROTOCOL.md §6, which a test pins to {@link #v1Routes}):
 * <pre>
 *   POST /v1/{name}      body = the tool's arguments, for every tool of §3 by its name without library_ ({@link #V1}: ask, search, reports, get,
 *                        read, established, submit, add, absorb, survey, repo, items, check, reading, questions, bookmarks, meeting,
 *                        holdings, who, db, remove, bridges, seeks, frontier, inbox, serials, subjects, status, help, changes, map,
 *                        perspectives, sharpen, explain, request_access, access, subscribe, unsubscribe, settings, models, mcp, share,
 *                        sources, owned, my_shelf, prefs, dna, follow, react, dossier, export, suggest, tell, video, look, candidates,
 *                        sift, patents, patent_abstracts, patent_claims, home, records, career, board, job, crews, spend)
 *   GET  /v1/status
 *   GET  /v1/resources?cursor=…   GET /v1/resources/templates   GET /v1/resource?uri=…
 *   POST /v1/research    the tool's arguments  →  {job_id, state: queued}  (write; a research run, the drive probed first)
 *   GET  /v1/jobs/{id}   GET /v1/jobs?limit=&cursor=&kind=                  (the ledger)
 *   POST /v1/jobs/{id}   {op: stop|pause|resume|choose|allow|decline, choice?}   (write; as library_job with that id)
 *   POST /v1/crews/run  →  {job_id}                                       (write; as library_crews op=run)
 *   GET  /healthz        no sign-in
 *   POST /rpc            MCP over Streamable HTTP (request/response subset): what `claude mcp add --transport http` speaks
 *   POST /mcp            the same, with only the tools made for assistants ({@link AgentTools}): the address an assistant is given
 * </pre>
 * Errors: HTTP status by code (not_found 404, forbidden 403, no_sources 422, invalid_args 400,
 * unavailable 503) with body {@code {"error": {"code", "message"}}}.
 *
 * <p>Identity: {@code Authorization: Bearer <token>} resolves to a listed patron. Without a token
 * the caller is anonymous, and a body that ASSERTS a did without proving it is refused —
 * explicit beats a silent downgrade. JDK {@code HttpServer}, no dependency; binds loopback
 * unless told otherwise.
 */
public final class LibrarianDaemon {

    private static final ObjectMapper M = new ObjectMapper();

    /** The port the service takes when none is named: 4649, unassigned, and 4-6-4-9 reads "yoroshiku" in Japanese number-play. */
    public static final int DEFAULT_PORT = 4649;

    private final LibraryStore store;
    private final HttpServer server;
    private final String driveUrl;
    private final String driveSetting;   // what the drive setting said when the daemon started, or null
    private final String model;
    private final Jobs jobs;
    private Thread crews;
    /** The search index's upkeep ({@link IndexUpkeep}): a report of an older form converted, the vectors that wait made. */
    private Thread indexUpkeep;
    Thread indexUpkeep() { return indexUpkeep; }
    /** The shared door: a second loopback listener that only a relay points at; null without one. */
    private HttpServer door;
    /** Request attributes: set on the door, so the pages know the cookie wants Secure and the identity headers may be read. */
    public static final String DOOR = "rz.door", IDENTITY_LOGIN = "rz.identity.login", IDENTITY_NAME = "rz.identity.name", BODY = "rz.body";

    private LibrarianDaemon(LibraryStore store, HttpServer server, String driveUrl, String model) {
        this.store = store; this.server = server; this.driveUrl = driveUrl; this.model = model;
        this.driveSetting = Config.get("RESEARCHZOSHO_DRIVE");
        this.jobs = new Jobs(store, this::runJob, () -> ModelSlots.lanes(driveNow()), Jobs.workersNow());
    }

    /**
     * The model server the library is set to now (`model use` changes it while the service runs); the one it started with until
     * the setting moves. The one it started with is the setting itself in the service, or an address given on the command line,
     * or a test's stub: none of them is to be swapped for whatever the config file held at the start.
     */
    String driveNow() {
        String d = Config.get("RESEARCHZOSHO_DRIVE");
        return d == null || d.isBlank() || d.equals(driveSetting) ? driveUrl : d;
    }

    /** The model a job asks for, fixed when the job starts so that one run never changes models halfway. */
    private static final ThreadLocal<String> JOB_MODEL = new ThreadLocal<>();

    /** The model: the job's own while one runs on this thread, else the one the library is set to now, else the one it started with. */
    String model() {
        String m = JOB_MODEL.get();
        if (m != null) return m;
        String c = Config.get("RESEARCHZOSHO_MODEL");
        return c == null || c.isBlank() ? model : c;
    }

    /**
     * A worker's dispatch, on its own drive: research asks and crews runs. A research run works under its stop ({@link Stopping}): when a
     * person asks for it, a request to the model(), a page fetch or a search in flight ends within a second, its connection closed. The
     * nightly tasks stop between their steps, as before: a step given up in the middle would write down the rest of its work as unanswered.
     */
    private String runJob(ObjectNode job, String drive) {
        String id = job.path("job_id").asText("");
        String kind = job.path("kind").asText();
        if ("crews".equals(kind) || ModelInstall.JOB_KIND.equals(kind) || CodeZaiku.JOB_KIND.equals(kind)) return dispatch(job, drive);   // none waits for a model server to be up first
        // the job's calls wait for its model when its server is away, and a kind that keeps its work leaves its worker after a while (0.8.5)
        ModelWait.Job waits = jobs.waitFor(job);
        if (!"research".equals(kind)) return ModelWait.within(waits, () -> dispatch(job, drive));
        BooleanSupplier stop = () -> !id.isEmpty() && jobs.stopRequested(id);
        runStops.put(id, stop);   // the run's threads are found by it, when the run shows no progress
        try { return Stopping.within(stop, () -> ModelWait.within(waits, () -> dispatch(job, drive))); }
        finally { runStops.remove(id); stallsSaid.remove(id); }
    }

    private static final Logger log = LoggerFactory.getLogger(LibrarianDaemon.class);

    /** Each running research run's stop, by job: the threads working under it are the run's. */
    private final Map<String, BooleanSupplier> runStops = new ConcurrentHashMap<>();
    /** The runs whose threads were written to the log, with the progress they had shown no progress since: once for each such time. */
    private final Map<String, String> stallsSaid = new ConcurrentHashMap<>();
    /** How often the service looks for a research run that shows no progress; a test shortens it. */
    static volatile long STALL_LOOK_MS = 60_000;
    /** Where the threads of a run that shows no progress are written: the service's log, unless a test reads them. */
    static volatile Consumer<String> stallLog = null;
    private Thread stallWatch;

    /**
     * A research run that has shown no progress for a quarter of an hour ({@link Jobs#STALL_MS}) has where each of its threads waits written
     * to the service's log, once, so that the next run that hangs shows where it hangs (the owner's run of 2026-09-24 sat six hours, and
     * nothing said on what). The crews log says it was written.
     */
    void lookForStalls(long now) throws IOException {
        for (ObjectNode j : jobs.active()) {
            String id = j.path("job_id").asText();
            String since = Jobs.noProgressSince(j, now);
            if (since == null || since.equals(stallsSaid.get(id))) continue;
            stallsSaid.put(id, since);
            List<Thread> threads = Stopping.threadsUnder(runStops.get(id));
            String text = "research " + id + " has shown no progress since " + since + ". Where each of its " + threads.size() + " thread(s) waits:\n" + Stopping.dump(threads);
            Consumer<String> out = stallLog;
            if (out != null) out.accept(text); else log.warn(text);
            Crews.log(store, "research " + id, "no progress since " + since + "; where each of the run's threads waits was written to the service's log", 0);
        }
    }

    /** What a run filed from a phone that is no longer paired is told when it would start. */
    static final String PHONE_GONE = "The phone this run was filed from is no longer paired, so the run is not started.";
    /** How often a phone's run is looked at against its phone's cap; a test shortens it. */
    static volatile long PHONE_CAP_LOOK_MS = 2_000;

    /** How often a hosted library asks the service whether its running jobs' uses have reached their caps. */
    static volatile long CAP_WATCH_MS = Long.getLong("researchzosho.accounts.cap_watch_ms", 5_000);

    /**
     * Under an account service: every few seconds, each running job's use is asked about at the service; one that has reached its cap
     * (its own ceiling, or its account's month) is stopped after the call it is making, its work kept to resume ({@link Jobs#capped}).
     * The gate's hard ceiling, a tenth above, stops a call that would go further meanwhile.
     */
    private void watchCaps() {
        Thread t = new Thread(() -> {
            while (!Thread.currentThread().isInterrupted()) {
                try { Thread.sleep(CAP_WATCH_MS); } catch (InterruptedException e) { return; }
                for (String id : jobs.running()) {
                    try {
                        ObjectNode j = jobs.get(id);
                        String use = j == null ? "" : j.path("use").asText("");
                        if (use.isEmpty() || jobs.isCapped(id)) continue;
                        long started = 0;   // a job's minutes count from when it started running, not from when it was filed (round F, money 10)
                        try { if (j.hasNonNull("started_at")) started = Instant.parse(j.get("started_at").asText()).toEpochMilli(); } catch (RuntimeException unread) { started = 0; }
                        String said = ServiceUses.over(use, started);
                        if (said != null) jobs.capped(use, said);
                    } catch (Exception ignored) { /* asked again at the next round */ }
                }
            }
        }, "cap-watch");
        t.setDaemon(true); t.start();
    }

    private void watchStalls() {
        Thread t = new Thread(() -> {
            while (!Thread.currentThread().isInterrupted()) {
                try { Thread.sleep(STALL_LOOK_MS); } catch (InterruptedException e) { return; }
                try { lookForStalls(System.currentTimeMillis()); } catch (Exception ignored) { }
                try { RunKeys.sweepWhenDue(store, System.currentTimeMillis()); } catch (Exception ignored) { /* swept at a later look */ }
            }
        }, "stall-watch");
        t.setDaemon(true); t.start();
        stallWatch = t;
    }

    /** The named model the job runs on (researchzosho models), looked up when the job starts; the default entry when none was named. */
    private static final ThreadLocal<ModelEntries.Entry> JOB_ENTRY = new ThreadLocal<>();
    /** Why best judgement chose the job's model, for the report; empty when the model was named. */
    private static final ThreadLocal<String> JOB_WHY = new ThreadLocal<>();

    /** One job, on the model the library is set to when it starts — or on the named model its ask chose: `model use` meanwhile changes the next job's, never this one's halfway. */
    private String dispatch(ObjectNode job, String drive) {
        JOB_MODEL.remove(); JOB_ENTRY.remove(); JOB_WHY.remove();
        String named = job.path("args").path("model_entry").asText("");
        ModelEntries.Entry entry;
        if (named.equalsIgnoreCase(Auto.NAME)) {
            // best judgement, made now: the keys, caps and history as they stand when the run starts
            Auto.Pick pick = Auto.choose(store, Auto.Job.research(job.path("args").path("quick").asBoolean(false)));
            entry = pick.entry();
            JOB_WHY.set(pick.why());
            ((ObjectNode) job.path("args")).put("model_why", pick.why());
            log.info("{}: {}", job.path("id").asText(""), pick.why());
        } else entry = named.isEmpty() ? null : ModelEntries.get(named);
        if (!named.isEmpty() && entry == null) throw new IllegalStateException("No model is named " + named + " any more. researchzosho models lists the names; ask again with one of them.");
        JOB_MODEL.set(entry == null ? model() : entry.model());
        JOB_ENTRY.set(entry == null ? ModelEntries.defaultEntry() : entry);
        // a job filed from a paired phone: every line it puts on the spending ledger carries the phone, whose month is counted apart
        String phone = PhoneRules.phoneOfJob(job.path("args"));
        if (!phone.isEmpty()) Spend.PHONE.set(phone);
        // the job's model calls outside its run's own count (the steps around it, a job with no run) go on the ledger, for what the job is for
        try (SpendPurse paid = SpendPurse.open(store, SpendPurse.purposeOfJob(job.path("kind").asText()), job.path("job_id").asText(job.path("id").asText("")), job.path("use").asText(""), Gated.BACKGROUND)) {
            return dispatchNow(job, entry == null ? drive : entry.drive());
        }
        finally { JOB_MODEL.remove(); JOB_ENTRY.remove(); JOB_WHY.remove(); Spend.PHONE.remove(); }
    }

    private String dispatchNow(ObjectNode job, String drive) {
        String kind = job.path("kind").asText();
        ObjectNode a = (ObjectNode) job.path("args");
        String d = drive == null || drive.isEmpty() ? driveNow() : drive;
        switch (kind) {
            case "research" -> {
                // a cap on the named model: a run that would start past it is refused with the figure, before any call is made
                ModelEntries.Entry entry = JOB_ENTRY.get();
                // a run filed from a phone: that phone still paired, and a paid model only with its prices known and within the phone's month,
                // for the entry it starts on now (named, the default, or best judgement's)
                String phoneId = PhoneRules.phoneOfJob(a);
                if (!phoneId.isEmpty()) {
                    Phones.Phone ph; try { ph = Phones.get(phoneId); } catch (IOException e) { ph = null; }
                    if (ph == null) throw new IllegalStateException(Pages.t(PHONE_GONE));
                    String why = PhoneRules.spend(store, PhoneRules.patron(ph), entry);
                    if (why != null) throw new IllegalStateException(PhoneRules.said(store, PhoneRules.patron(ph), why) + " " + Pages.t("The run is not started."));
                }
                String capped = Holds.capReached(store, entry, "The run is not started.");
                if (capped != null) throw new IllegalStateException(capped);
                boolean answers = entry != null && !entry.name().equals(ModelEntries.DEFAULT) ? Crews.driveState(d, entry.model(), Duration.ofSeconds(20)) == Crews.DriveState.ANSWERS : Crews.driveAnswers(d);
                if (!answers) throw new IllegalStateException("No model is answering at " + d + (entry != null && !entry.name().equals(ModelEntries.DEFAULT) ? " for " + entry.name() + " (" + entry.model() + ")" : "") + ". The question was saved but cannot run. Send it again when a model is up.");
                try { contentCheckBeforeRun(job, a); }
                catch (IOException e) { throw new IllegalStateException("The library could not be written: " + e.getMessage(), e); }
                String writer = job.path("patron").asText("").isEmpty() ? "patron:anonymous" : "patron:" + job.path("patron").asText();
                try {
                    return runResearch(job, a, d, writer);
                } catch (IOException e) {
                    throw new IllegalStateException("The library could not be written: " + e.getMessage(), e);
                }
            }
            case Seeks.KIND_MERGE -> {
                // seeks: one report from a group's seeks; the judge reads the claim pairs, the writer seat writes the answer
                String group = a.path("group").asText("");
                if (!Crews.driveAnswers(d)) throw new IllegalStateException("No model is answering at " + d + ". The merge needs one to read the seeks' claims.");
                String writer = job.path("patron").asText("").isEmpty() ? "patron:anonymous" : "patron:" + job.path("patron").asText();
                // the judge's readings of the claim pairs are kept in order: a restart gives back the ones read, and a merge filed before it is not filed again
                try (Checkpoint mcp = checkpoint(job, Checkpoint.basisOf(group)); var lane = Checkpoint.lane("main")) {
                    if (mcp.get("merged") != null) return mcp.get("merged").asText();
                    Researcher.Drive judge = mcp.seat(judgeFactory != null ? judgeFactory.apply(d) : Researcher.judgeDrive(d, model()));
                    // a seek that landed with its claims unsettled (a stop, an outage) is settled now, on its own shelves, so the merge has claims to read
                    ObjectNode g = Seeks.group(store, group);
                    for (String seekJob : Seeks.jobsOf(g)) {
                        Investigation inv = Seeks.read(store, group, seekJob);
                        LibraryStore sc = Seeks.scratchOf(store, group, seekJob);
                        if (inv != null && sc != null && inv.findings().isEmpty()) settle(sc, inv.id(), d, seekJob);
                    }
                    Seeks.Merged m = Seeks.merge(store, group, judge, writer);
                    Crews.log(store, "merge " + job.path("job_id").asText(""), "seeks " + group + " → " + m.investigationId() + " (" + m.agreed() + " agreed, " + m.disputed() + " disputed, " + m.lone() + " by one seek)", 0);
                    String result = "investigation " + m.investigationId() + "\n\nMerged from the seeks of " + group + ": " + m.agreed() + " claim" + (m.agreed() == 1 ? "" : "s") + " agreed, " + m.disputed() + " disputed, " + m.lone() + " found by one seek.";
                    mcp.put("merged", M.getNodeFactory().textNode(result));
                    return result;
                } catch (IOException e) { throw new IllegalStateException("The library could not be written: " + e.getMessage(), e); }
            }
            case ModelInstall.JOB_KIND -> {
                String jid = job.path("job_id").asText("");
                try { return ModelInstall.runJob(store, job, p -> { try { jobs.progress(jid, M.createObjectNode().put("phase", p).put("at", Instant.now().toString())); } catch (IOException ignored) { } }, () -> !jid.isEmpty() && jobs.stopRequested(jid)); }
                catch (IOException e) { throw new UncheckedIOException(e); }
            }
            case CodeZaiku.JOB_KIND -> {
                String jid = job.path("job_id").asText("");
                try { return CodeZaiku.runJob(store, job, p -> { try { jobs.progress(jid, M.createObjectNode().put("phase", p).put("at", Instant.now().toString())); } catch (IOException ignored) { } }, () -> !jid.isEmpty() && jobs.stopRequested(jid)); }
                catch (IOException e) { throw new UncheckedIOException(e); }
            }
            case "crews" -> {
                String crewId = job.path("job_id").asText("");
                List<Crews.Step> steps;
                try (Checkpoint cp = checkpoint(job, Checkpoint.basisOf(job.path("queued_at").asText("")))) {   // step by step: a restart goes on from the step it was on
                    steps = Crews.runAll(store, d, model(), () -> !crewId.isEmpty() && jobs.stopRequested(crewId), cp);
                }
                Crews.nightEnded(store, steps, crewId.isEmpty() || !jobs.stopRequested(crewId));   // a step a cap stopped: status and the Runs page say so until a night runs whole (0.8.5)
                StringBuilder sb = new StringBuilder();
                for (var s : steps) sb.append(s.name()).append(": ").append(s.outcome()).append(" (").append(s.ms()).append("ms)\n");
                return sb.toString();
            }
            case CareerEmployers.JOB_KIND -> {   // the research of the field a person decided, a run of its own beside their search (0.8.5)
                String jid = job.path("job_id").asText("");
                // its research keeps its turns, as any research run's: a restart, a long wait for the model or a person's resume goes on from them (0.8.5)
                try (Checkpoint cp = checkpoint(job, Checkpoint.basisOf(a.path("seeker").asText(""), a.path("field").asText(""), a.path("role").asText(""), a.path("place").asText("")))) {
                    return CareerEmployers.keptIn(cp, () -> { try { return CareerEmployers.runJob(store, job, p -> { try { jobs.progress(jid, p); } catch (IOException ignored) { } }, () -> !jid.isEmpty() && jobs.stopRequested(jid)); } catch (IOException e) { throw new UncheckedIOException(e); } });
                }
            }
            case "career-search", "career-read" -> {   // the career field's search, or more of its readings (docs/DESIGN_CAREER.md, step 3)
                String jid = job.path("job_id").asText("");
                beganAgain(job, "This kind of job begins again from the start; the openings the model already read keep their readings and are not read again.");
                try { return CareerFind.runJob(store, job, p -> { try { jobs.progress(jid, p); } catch (IOException ignored) { } }, () -> !jid.isEmpty() && jobs.stopRequested(jid)); }
                catch (IOException e) { throw new UncheckedIOException(e); }
            }
            case HomeFind.JOB_KIND -> {   // the home field's search: the listings from every source the library can read, the cut, the cards
                String jid = job.path("job_id").asText("");
                beganAgain(job, "This kind of job begins again from the start.");
                try { return HomeFind.runJob(store, job, p -> { try { jobs.progress(jid, p); } catch (IOException ignored) { } }, () -> !jid.isEmpty() && jobs.stopRequested(jid)); }
                catch (IOException e) { throw new UncheckedIOException(e); }
            }
            case VideoRecall.JOB_KIND -> {   // the picture in your head: the frames of the videos held, described and judged by the model that reads pictures
                String jid = job.path("job_id").asText("");
                beganAgain(job, "This kind of job begins again from the start; the videos the model already looked through keep what it saw and are not looked through again.");
                try { return VideoRecall.runJob(store, job, p -> { try { jobs.progress(jid, p); } catch (IOException ignored) { } }, () -> !jid.isEmpty() && jobs.stopRequested(jid)); }
                catch (IOException e) { throw new UncheckedIOException(e); }
            }
            case Collection.JOB_KIND -> {   // a collection of pictures: the model chooses each search, the program measures and keeps what passed (0.8.0)
                String jid = job.path("job_id").asText("");
                ModelEntries.Entry entry = JOB_ENTRY.get();
                try (Checkpoint cp = checkpoint(job, Checkpoint.basisOf(jid))) {   // its work is in its manifest; the checkpoint tells the service it goes forward
                    return Collection.runJob(store, job, d, entry != null ? entry.model() : model(), p -> { try { jobs.progress(jid, p); } catch (IOException ignored) { } }, () -> !jid.isEmpty() && jobs.stopRequested(jid), cp);
                } catch (IOException e) { throw new UncheckedIOException(e); }
            }
            case Translation.JOB_KIND -> {   // a document a person handed over, translated unit by unit and written out in a format, with its note; onto the shelves with the original
                String jid = job.path("job_id").asText("");
                try (Checkpoint cp = checkpoint(job, Translation.basis(store, job))) {   // unit by unit: a restart resumes it where it was
                    return Translation.runJob(store, job, d, model(), p -> { try { jobs.progress(jid, p); } catch (IOException ignored) { } }, () -> !jid.isEmpty() && jobs.stopRequested(jid), cp,
                            f -> { try { jobs.facts(jid, f); } catch (IOException ignored) { } });   // who did what, and what a hosted seat cost, on the job's record
                } catch (RuntimeException e) {   // failed or stopped: a job that does not end done keeps nothing on the record of the checks' thresholds
                    try { TranslationScores.withdraw(store, jid); } catch (IOException ignored) { }
                    throw e;
                }
            }
            case "translate" -> {   // a dossier or a report read in another language, made by the library's model and kept until it changes
                try (Checkpoint cp = checkpoint(job, Checkpoint.basisOf(a.path("report").asText(""), a.path("subject").asText(""), a.path("lang").asText("en")));
                     var lane = Checkpoint.lane("main")) {   // its calls in order: a restart gives back the parts translated
                    if (!a.path("report").asText("").isEmpty()) return Translate.reportIn(store, a.path("report").asText(), a.path("lang").asText("en"), cp.seat(Translate.DRIVE.get())).summary();
                    return Translate.dossierIn(store, a.path("subject").asText(""), a.path("lang").asText("en"), cp.seat(Translate.DRIVE.get())).summary();
                }
                catch (IOException e) { throw new UncheckedIOException(e); }
            }
            default -> throw new IllegalArgumentException("unknown job kind " + kind);
        }
    }

    /**
     * The job's kept work ({@link Checkpoint}), opened for its run. A job a restart or an update interrupted resumes from it, and the crews
     * log says where; when its kept work could not be used, its record says why it began again.
     */
    Checkpoint checkpoint(ObjectNode job, String basis) {
        String id = job.path("job_id").asText("");
        Checkpoint cp = Checkpoint.open(store, id, job.path("kind").asText(""), basis);
        if (job.path("interruptions").isArray()) {
            if (!cp.startedOver().isEmpty()) jobs.startedOver(id, cp.startedOver());
            JsonNode last = job.path("interruptions").get(job.path("interruptions").size() - 1);
            String after = last == null ? "after the restart" : switch (last.path("why").asText("")) {   // what it goes on after (0.8.5): a restart, or its model back
                case Jobs.MODEL -> "after its model answered again";
                case Jobs.RESUME -> "after it was taken up again";
                default -> "after the restart";
            };
            Crews.log(store, job.path("kind").asText("job") + " " + id, cp.resumed() ? "resumes " + after + (cp.saidBefore().isEmpty() ? "" : ", at " + cp.saidBefore()) + ", from the work it kept"
                    : cp.startedOver().isEmpty() ? "starts again " + after + "; it had kept nothing yet" : cp.startedOver(), 0);
        }
        return cp;
    }

    /** A job of a kind that keeps no work to resume from, interrupted: its record says it began again, in {@code sentence}. */
    void beganAgain(ObjectNode job, String sentence) {
        if (job.path("interruptions").isArray()) jobs.startedOver(job.path("job_id").asText(""), sentence);
    }

    /**
     * A research run, on the library's OWN runner ({@link Researcher}): plan from the brief's
     * sub-questions, parallel workers, the critic, the synthesis — then the acquisitions gate and the
     * shelf. The run's evidence goes into the investigation with the answer, so a cut-off synthesis
     * still leaves the work on record. Progress lines land in catalog/crews.log under the job id.
     */
    /**
     * What a program's submit left for the service to read, when the model gave no verdict in time ({@code content_check: pending}, 0.5.4):
     * what the library leaves out by default, whose suggestion goes onto the job for the caller to read; and whether the question reads as a
     * person asking about harming themselves — then the run is held for the person's yes ({@link Jobs.Hold}).
     */
    void contentCheckBeforeRun(ObjectNode job, ObjectNode a) throws IOException { contentCheckBeforeRun(store, jobs, job, a); }

    static void contentCheckBeforeRun(LibraryStore store, Jobs jobs, ObjectNode job, ObjectNode a) throws IOException {
        String check = a.path("content_check").asText("");
        if (check.isEmpty()) return;
        String jobId = job.path("job_id").asText("");
        List<String> allow = new ArrayList<>();
        for (JsonNode x : a.path("allow")) allow.add(x.asText());
        ContentOffer.Detected det = ContentOffer.detect(a.path("question").asText(""), null);
        List<String> needs = new ArrayList<>(det.needs());
        needs.removeAll(allow);
        a.remove("content_check");
        if (!needs.isEmpty()) a.set("content_suggestion", ContentOffer.suggestion(needs));
        jobs.saveArgs(jobId, a);
        if (det.harm() == ContentOffer.Harm.SURE && !allow.contains(ContentPolicy.SELF_HARM)) {
            Crews.log(store, "research " + jobId, "held for the person's yes: the question reads as a person asking about harming themselves", 0);
            throw new Jobs.Hold(ContentOffer.heldMessage(jobId), System.currentTimeMillis() + Jobs.HELD_MS);
        }
    }

    /** The question with what an earlier report answered, for a run asked for what is new since it ({@code delta_of}). */
    String withEarlier(String question, String earlierId) throws IOException { return withEarlierFor(store, question, earlierId); }

    static String withEarlierFor(LibraryStore store, String question, String earlierId) throws IOException {
        LibraryProtocol protocol = new LibraryProtocol(store);
        ObjectNode earlier = protocol.entry(earlierId, protocol.kindOf(earlierId), true);
        if (earlier == null) return question;
        String body = earlier.path("body").asText("");
        String said = LibraryProtocol.sectionOf(body, "answer");
        if (said == null || said.isBlank()) said = body;
        return question + "\n\nWHAT THE LIBRARY'S EARLIER REPORT " + earlierId + " (" + earlier.path("recorded_at").asText("").replaceAll("T.*", "")
                + ") ALREADY ANSWERED, for what is new since:\n" + Acquisitions.compress(said, 8_000)
                + "\n\nReport what is new, changed, or contradicts that report since it was written. Where nothing changed, say so in a "
                + "sentence and cite " + earlierId + " rather than repeating it.";
    }

    /** The watch on a phone's run: every {@link #PHONE_CAP_LOOK_MS}, the phone still paired. Its cap is held call by call ({@link Holds}). */
    private Thread watchPhoneCap(String jobId, String phoneId, Researcher researcher) {
        Thread t = new Thread(() -> {
            while (!Thread.currentThread().isInterrupted()) {
                try { Thread.sleep(PHONE_CAP_LOOK_MS); } catch (InterruptedException e) { return; }
                try {
                    // the phone's cap is held call by call now (Holds, 0.8.5): a call that would pass it is not made, and the run stops at
                    // its cap with its work kept; here only a phone no longer paired stops its run
                    if (Phones.get(phoneId) != null) continue;
                    jobs.stop(jobId, "the phone is no longer paired");
                    return;
                } catch (Exception ignored) { /* looked at again at the next round */ }
            }
        }, "phone-cap-" + jobId);
        t.setDaemon(true); t.start();
        return t;
    }

    /**
     * What a run that filed nothing spent (stopped, stopped at a cap, failed, refused or declined), on the ledger as a line of its own (on
     * this thread, so a phone's run carries its phone's mark), its seeing entry's too; until 0.8.5 only a phone's run wrote one. The line
     * gives the calls this run made itself ({@link Researcher#fresh}): a run taken up again writes only its own calls in turn.
     */
    private void spentUnfiled(String jobId, Researcher researcher, String how) {
        researcher.pictures.tally(store, jobId, "", 0, how);
        if (researcher.entry == null) return;
        long[] u = researcher.fresh();
        if (u[0] + u[2] == 0) return;
        try { Spend.record(store, jobId, "", researcher.entry, u, researcher.freshCost(), 0, how, "research"); } catch (IOException ignored) { }
    }

    private String runResearch(ObjectNode job, ObjectNode a, String drive, String writer) throws IOException {
        String jobId = job.path("job_id").asText("job");
        // the run keeps its work as it goes: a restart or an update resumes it at the turn it was on
        try (Checkpoint cp = checkpoint(job, researchBasis(a))) { return runResearch(job, a, drive, writer, cp); }
    }

    /** What a research run's kept work is for: its question and what it was asked to be. Another of any of them is another run. */
    static String researchBasis(JsonNode a) {
        List<String> subs = new ArrayList<>(); for (JsonNode s : a.path("sub_questions")) subs.add(s.asText(""));
        return Checkpoint.basisOf(Jobs.sameAskKey(a), a.path("delta_of").asText(""), a.path("max_turns").asText(""), a.path("max_minutes").asText(""), String.join("\n", subs), a.path("seek").asText(""), a.path("title").asText(""));
    }

    private String runResearch(ObjectNode job, ObjectNode a, String drive, String writer, Checkpoint cp) throws IOException {
        String jobId = job.path("job_id").asText("job");
        // the report was filed before the restart: the job ends with it, and nothing is filed twice
        if (cp.get("filed") != null) {
            String id = cp.get("filed").asText();
            Crews.log(store, "research " + jobId, "the report " + id + " was filed before the restart; the job ends with it, and the nightly housekeeping reads its claims", 0);
            return "investigation " + id + "\n\nThe report was filed before the service restarted. The claims in it are read by the nightly housekeeping.";
        }
        String asked = a.path("question").asText();   // as it was asked: what the library puts after it below is not the asker's words
        String question = asked;
        if (a.hasNonNull("delta_of")) question = withEarlier(question, a.get("delta_of").asText());
        List<String> subs = new ArrayList<>();
        for (JsonNode s : a.path("sub_questions")) if (s.isTextual() && !s.asText().isBlank()) subs.add(s.asText());
        List<String> colls = new ArrayList<>();
        for (JsonNode c : a.path("collections")) if (c.isTextual()) colls.add(c.asText());
        var ask = new Researcher.Ask(question, a.path("mode").asText("broad"), a.path("max_turns").asInt(LibraryProtocol.DEFAULT_TURNS), subs, a.path("sources").asText("both"), colls, a.path("max_minutes").asInt(0), LibraryProtocol.fieldsOf(a), LibraryProtocol.allowOf(a), LibraryProtocol.goalsOf(a));
        // the question looked like a field's that joins only when asked, and nobody asked: the run is ordinary, and the log says what was suggested where it was filed
        if (a.path("suggested").isObject()) Crews.log(store, "research " + jobId, "suggestion: " + a.path("suggested").path("field").asText() + " — " + a.path("suggested").path("offer").asText() + " The run is ordinary research.", 0);
        long t0 = System.currentTimeMillis();
        RunTrace trace = RunTrace.open(store, jobId);
        if (cp.resumed()) { ObjectNode ev = M.createObjectNode(); ev.put("at", cp.saidBefore()); ev.put("worked_ms", cp.elapsedBeforeMs()); trace.event("resumed", ev); }
        Researcher researcher = researcher(drive, trace);
        researcher.checkpoint(cp);
        researcher.onFiled(id -> {
            cp.put("filed", M.getNodeFactory().textNode(id));
            ModelWait.Job waits = ModelWait.current(); if (waits != null) waits.over();   // the report is on the shelves: the settling after it waits for no model
        });
        researcher.entry(JOB_ENTRY.get() == null ? ModelEntries.defaultEntry() : JOB_ENTRY.get());   // the run's model, for its report and its cost
        // taken up again: what its earlier runs wrote on the ledger, so the report says the whole cost (its own line gives only its own calls)
        if (cp.resumed()) researcher.spentBefore(Spend.jobCost(store, jobId, null, "research"));   // on every model it ran on before: best judgement may choose another now
        researcher.why(JOB_WHY.get());
        researcher.waitedBefore(job.path("model_waited_ms").asLong(0));   // its waits for its model so far, for the report's line on how it was made (0.8.5)
        JsonNode lastStop = job.path("interruptions").path(job.path("interruptions").size() - 1);
        if (Jobs.RESUME.equals(lastStop.path("why").asText())) researcher.takenUp(Jobs.resumedSentence(job));   // taken up again by the person: the report says so
        researcher.paid(a.path("paid").asBoolean(true));   // the paid search places left off for this run when the ask said so
        // the addresses a run may open come from the person's own words: the words of their turn when the chat's model wrote the question;
        // the question as it was asked otherwise, never what the library put after it (an earlier report's answer, a model's words); and
        // none when the question itself is text the library stored (an open question run from the questions page)
        if (a.path("from_chat").asBoolean(false)) researcher.personWords(a.path("person_words").asText(""));
        else researcher.personWords(a.path(LibraryProtocol.STORED_QUESTION).asBoolean(false) ? "" : asked);
        if (a.hasNonNull("title")) researcher.title(a.get("title").asText());
        researcher.options(ReportOptions.forRun(a));   // the ask's length, citations and shape, and the library's defaults for the rest
        // a run has a model: the pages the person gave that wait for their check are checked first, a few at a time; on the run's trace a
        // lane of their own, which the run waits for (a page kept here is one its readers may find on the shelves)
        RunTrace.Lane waiting = trace.lane("pages-waiting");
        try (var lane = trace.enter(waiting)) {
            var later = UncheckedPages.recheck(store, ContentJudge.pages(drive, model()), UncheckedPages.PER_COMMAND);
            if (!later.sentence().isEmpty()) Crews.log(store, "research " + jobId, later.sentence(), 0);
        } catch (Exception ignored) { }
        researcher.traceAfter(waiting);
        String asker = job.path("patron").asText("");
        // a run filed from a phone reads no database of the owner's and uses no MCP server of the keeper's: both are the machine's, and its
        // report is read from the phone, which a stranger may hold (the phone door's design, 2026-11-25)
        String fromPhoneId = PhoneRules.phoneOfJob(a);
        boolean fromPhone = !fromPhoneId.isEmpty();
        researcher.phoneRun(fromPhone);   // a paid search place with no monthly limit set is left off for a phone's run
        researcher.allowDatabases(!fromPhone && (asker.equals("person") || (asker.equals("web") && !WebAccess.signInRequired())));   // the owner's databases are for the owner's questions
        researcher.mcpFor(fromPhone ? McpSources.NOBODY : McpSources.patronOf(asker));   // the keeper's MCP servers a run may use: a reader's only those the keeper marked for readers
        researcher.stopWhen(() -> jobs.stopRequested(jobId));
        researcher.beginFiling(() -> { try { return jobs.beginFiling(jobId); } catch (IOException e) { return !jobs.stopRequested(jobId); } });
        researcher.onProgress(p -> { try { jobs.progress(jobId, p); } catch (IOException ignored) { } });
        // a seek reads and writes its own copy of the shelves, under seeks/<group>/<job>; nothing it writes reaches the library until the merge keeps it
        String seek = a.path("seek").asText("");
        LibraryStore shelves = store;
        if (!seek.isEmpty()) {
            ModelEntries.Entry entry = JOB_ENTRY.get();
            shelves = Seeks.scratchFor(store, seek, jobId, question, entry == null || entry.name().equals(ModelEntries.DEFAULT) ? model() : entry.model(), ask.sources());
            Crews.log(store, "research " + jobId, "seek " + seek + ": this run reads and writes its own copy of the shelves (seeks/" + seek + "/" + jobId + ")", 0);
        }
        Researcher.Filed filed;
        // a phone's run is stopped when its phone is no longer paired; its phone's cap, as a model entry's, is held call by call (Holds): the
        // run's calls on every thread of it count for its job and its phone
        Thread capWatch = fromPhone ? watchPhoneCap(jobId, fromPhoneId, researcher) : null;
        Holds.runStarts(researcher.usage, jobId, fromPhoneId);
        try { filed = Researcher.file(shelves, researcher, ask, writer, jobId, a.path("field_how").asText("asked"), a.path("allow_how").asText("asked")); }
        catch (Researcher.CannotCheck c) {
            spentUnfiled(jobId, researcher, "failed");   // a run that files nothing writes its spending all the same: the caps count it
            // the page check cannot run on this server while its model answers: the run stops, and its result is the plain statement
            ObjectNode ev = new ObjectMapper().createObjectNode(); ev.put("by", "page check"); ev.put("statement", c.getMessage()); trace.event("stopped", ev);
            Crews.log(store, "research " + jobId, c.getMessage(), System.currentTimeMillis() - t0);
            throw new Jobs.Failure(c.getMessage());
        }
        catch (DriveClient.NotServed n) {
            spentUnfiled(jobId, researcher, "failed");
            // the router has no provider left for the run's model among those this library allows: the run stops, and its result is that sentence
            ObjectNode ev = new ObjectMapper().createObjectNode(); ev.put("by", "router"); ev.put("statement", n.getMessage()); trace.event("stopped", ev);
            Crews.log(store, "research " + jobId, n.getMessage(), System.currentTimeMillis() - t0);
            throw new Jobs.Failure(n.getMessage());
        }
        catch (Stopping.Requested s) {
            boolean capped = jobs.isCapped(jobId);
            spentUnfiled(jobId, researcher, capped ? Jobs.CAPPED : "stopped");
            if (capped) {   // a cap stopped it after its call: kept, to resume; the job's record says which cap and how to go on
                ObjectNode ev = new ObjectMapper().createObjectNode(); ev.put("by", "cap"); trace.event("stopped", ev);
                Crews.log(store, "research " + jobId, "stopped at its cap; its work is kept to resume", System.currentTimeMillis() - t0);
                return "stopped at its cap";
            }
            // stopped between two turns or in the middle of a call: the worker marks the job stopped from the marker
            ObjectNode ev = new ObjectMapper().createObjectNode(); ev.put("by", "person"); trace.event("stopped", ev);
            Crews.log(store, "research " + jobId, "stopped by the person; nothing from this run was filed", System.currentTimeMillis() - t0);
            return "nothing from this run was filed";
        }
        catch (RuntimeException other) { spentUnfiled(jobId, researcher, "failed"); throw other; }
        finally { if (capWatch != null) capWatch.interrupt(); Holds.runEnds(researcher.usage); }
        if (!filed.admitted()) spentUnfiled(jobId, researcher, filed.declined() ? "declined" : "refused");   // nothing filed: its spending is written all the same
        try { jobs.recordTurns(job.path("patron").asText(""), filed.result().turnsUsed()); } catch (IOException ignored) { }
        ObjectNode declined = filed.result().declinedView();
        if (declined != null) { try { jobs.declined(jobId, declined); } catch (IOException ignored) { } }
        // what the run's checks made of the report: on the job, and in the result's own words when the report waits for the keeper
        ObjectNode checks = filed.admitted() ? filed.result().checksView() : null;
        if (checks != null) { try { jobs.checks(jobId, checks); } catch (IOException ignored) { } }
        String held = filed.admitted() ? filed.result().heldStatement() : "";
        // the ledger row: what this run cost and produced, beside every earlier run's
        ObjectNode row = RunLedger.row(jobId, ask, filed.result(), filed.admitted() ? "filed " + filed.investigationId() : filed.declined() ? "declined by the model" : "refused: " + filed.reason(),
                System.currentTimeMillis() - t0, drive, model(), trace.totals());
        row.put("fetches_total", RunLedger.fetchCalls(store, jobId));
        RunLedger.record(store, row);
        if (cp.resumed()) Crews.log(store, "research " + jobId, cp.resumedLine(), 0);
        if (filed.admitted()) settle(shelves, filed.investigationId(), drive, jobId);   // a seek settles on its own shelves: its claims become findings there
        if (!seek.isEmpty()) Seeks.landed(store, seek, jobId, filed.admitted() ? filed.investigationId() : null, filed.result().summary());
        Crews.log(store, "research " + jobId, filed.result().summary() + (filed.admitted() ? " → " + filed.investigationId() + (held.isEmpty() ? "" : " (a draft that waits for the keeper: " + held + ")") : filed.declined() ? " → declined by the model" : " → refused: " + filed.reason()),
                System.currentTimeMillis() - t0);
        // the model declined the run: the statement is the result, not a refusal and not a failure of the machine
        if (filed.declined()) return filed.reason();
        return (seek.isEmpty() ? "" : "seek " + seek + ": ") + (filed.admitted() ? "investigation " + filed.investigationId()
                : "(not accepted — " + filed.reason() + "; see the open questions)") + "\n\n" + filed.result().summary()
                + (held.isEmpty() ? "" : "\n\n" + held + " To accept it as it stands: researchzosho accept " + filed.investigationId())
                + (declined == null ? "" : "\n\n" + declined.path("statement").asText());
    }

    /** How often the service looks for changes the vault has not seen; a test shortens it. */
    static volatile long VAULT_FOLLOW_MS = Config.getInt("RESEARCHZOSHO_VAULT_FOLLOW_SECONDS", 10) * 1000L;

    /**
     * The vault follows the library within seconds, not at the housekeeping: once the person has made the folder (`researchzosho
     * vault`), the service refreshes it whenever anything in the record changes — a landed write-up, an accepted claim,
     * an added document. Only notes that changed are rewritten, so a refresh with nothing to do costs a walk.
     */
    private void followVault() {
        // what the vault has seen is read now, as the service starts, not when the thread first runs: a change made in between (a claim
        // filed at once, a loaded machine slow to start the thread) was counted as seen and never written (round G, the Mac mini's suite)
        long first = Vault.exists(store) ? Vault.newest(store) : 0;
        Thread t = new Thread(() -> {
            long seen = first;
            while (!Thread.currentThread().isInterrupted()) {
                try { Thread.sleep(VAULT_FOLLOW_MS); } catch (InterruptedException e) { return; }
                try {
                    long now = Vault.followUp(store, seen);
                    if (now != seen) { seen = now; }
                } catch (Exception ignored) { }
            }
        }, "vault-follow");
        t.setDaemon(true); t.start();
    }

    /**
     * A write-up that just landed is settled at once rather than at three in the morning: the librarian's review pass
     * turns its extractions into claims on the shelves, and the triples step gives those claims their place on the map.
     * (Measured: the Tokyo Vice write-ups sat a day with no claims, so `ask` and the map knew nothing about Tokyo.) {@code shelves} is the
     * store the write-up is on: the library, or a seek's own copy of it (0.6.6); the log is the library's either way.
     */
    private void settle(LibraryStore shelves, String investigationId, String drive, String jobId) {
        long t0 = System.currentTimeMillis();
        try {
            Investigation inv = shelves.investigation(investigationId);
            if (inv == null) return;
            var client = new DriveClient(drive, model());
            var idx = new LibrarianIndex(shelves);
            // each step is model calls of up to RESEARCHZOSHO_DRIVE_TIMEOUT each; a stop asked meanwhile gives up the call in flight and
            // ends the settling at the next step, and the nightly housekeeping does the rest (a stopped run once sat here for minutes, J-0024)
            var out = new LibrarianReview(shelves, idx, LibrarianReview.driveJudge(client), "librarian:" + model()).searcher(LibrarianReview.liveSearcher()).review(inv);
            if (settleStopped(jobId, investigationId, "review", t0)) return;
            // subjects from the list for this run's own claims only; the rest of the library is the nightly housekeeping's, a few at a time
            Investigation filed = shelves.investigation(investigationId);
            var cat = Cataloger.run(shelves, Cataloger.driveJudge(client), false, filed == null ? List.of() : filed.findings(), 0);
            if (settleStopped(jobId, investigationId, "subjects", t0)) return;
            var triples = Triples.fill(shelves, Triples.driveExtractor(client), 40);
            if (settleStopped(jobId, investigationId, "triples", t0)) return;
            var ret = Retractions.check(shelves, Retractions.live(), 40, LocalDate.now());   // a retracted source disputes the claim, no model involved
            if (settleStopped(jobId, investigationId, "retractions", t0)) return;
            var abs = Abstracts.run(shelves, Abstracts.driveWriter(client), null);   // only a subject whose shelf changed is rewritten (hash-guarded)
            Crews.log(store, "settle " + jobId, investigationId + ": " + out.accepted().size() + " claim(s) accepted, " + out.disputed().size() + " disputed, "
                    + out.keptDraft().size() + " kept as draft; subjects on " + cat.grounded() + " (" + cat.proposals() + " proposed); triples " + triples.filled() + "/" + triples.asked()
                    + "; retractions " + ret.retracted() + "/" + ret.checked() + " checked; summaries " + abs.written() + " rewritten"
                    + (out.problems().isEmpty() ? "" : "; review problems: " + out.problems().size() + " (see the review lines above)"), System.currentTimeMillis() - t0);
        } catch (Stopping.Requested stop) {
            Crews.log(store, "settle " + jobId, investigationId + ": stopped by the person in the middle of a step; nightly maintenance does the rest", System.currentTimeMillis() - t0);
        } catch (Exception e) {
            Crews.log(store, "settle " + jobId, investigationId + ": could not settle now (" + e.getMessage() + "); nightly maintenance will", System.currentTimeMillis() - t0);
        }
    }

    /** True, and logged, when a stop was asked for the job while it was settling: the steps done stay done, the rest waits for the housekeeping. */
    private boolean settleStopped(String jobId, String investigationId, String after, long t0) {
        if (!jobs.stopRequested(jobId)) return false;
        Crews.log(store, "settle " + jobId, investigationId + ": stopped by the person after " + after + "; nightly maintenance does the rest", System.currentTimeMillis() - t0);
        return true;
    }

    /** The kura, 64 px, for the tab: the mark's small form, bundled so the daemon needs no static files. */
    static byte[] favicon() {
        try (InputStream in = LibrarianDaemon.class.getResourceAsStream("favicon.png")) {
            return in == null ? new byte[0] : in.readAllBytes();
        } catch (IOException e) {
            return new byte[0];
        }
    }

    /** The runner for one drive. A test replaces this (package-private) to script the model. */
    Function<String, Researcher> researcherFactory;
    /** Tests: the judge a merge run reads claim pairs with, in place of the library's judgment seat. */
    Function<String, Researcher.Drive> judgeFactory;

    private Researcher researcher(String drive) { return researcher(drive, null); }

    /** The seat the Librarian talks from: the judge drive when one is set, else the workers' drive (with opt-in default fallbacks when configured). */
    Researcher.Drive chatDrive() {
        ModelEntries.Entry def = ModelEntries.defaultEntry();
        if (!def.fallbacks().isEmpty() && def.drive().equals(driveNow()) && def.model().equals(model())) {
            return Researcher.watchedChatEntry(def, store, sw -> Crews.log(store, "chat", sw.summary(), 0));
        }
        return Researcher.watchedChat(driveNow(), model());
    }

    /** The seat for one chat session: the named model the session chose with /model, else the library's. */
    Researcher.Drive chatDrive(Librarian.Session session) {
        String named = session == null ? "" : session.model();
        ModelEntries.Entry e = named.isEmpty() ? null : named.equalsIgnoreCase(Auto.NAME) ? Auto.choose(store, Auto.Job.chat()).entry() : ModelEntries.get(named);
        return e == null ? chatDrive() : Researcher.watchedChatEntry(e, store, sw -> Crews.log(store, "chat", sw.summary(), 0));
    }

    /** The runner for a job, its drives seen through the job's trace when there is one. */
    private Researcher researcher(String drive, RunTrace trace) {
        if (researcherFactory != null) { Researcher r = researcherFactory.apply(drive).onDrive(drive); if (trace != null) r.trace(trace); return r; }
        ModelEntries.Entry entry = JOB_ENTRY.get();
        if (entry == null) {
            ModelEntries.Entry def = ModelEntries.defaultEntry();
            if (def.drive().equals(drive) && def.model().equals(model())) entry = def;
        }
        // both seats watched for a model that declines: it is said, never worked around (see Declines); opt-in fallbacks wrap availability outages
        Consumer<FallbackDrive.Switch> onSwitch = sw -> Crews.log(store, "research", sw.summary(), 0);
        Researcher.Drive workers = entry != null && !entry.fallbacks().isEmpty()
                ? Researcher.watchedEntry(entry, store, "workers", trace, onSwitch)
                : Researcher.watched(drive, model(), "workers", trace);
        Researcher.Drive judge = Researcher.watchedJudge(drive, model(), trace);
        if (entry != null && !entry.fallbacks().isEmpty() && Config.get("RESEARCHZOSHO_JUDGE_DRIVE", "").isBlank()) {
            judge = Researcher.watchedEntry(entry, store, "judge", trace, onSwitch);
        }
        if (trace != null) { workers = trace.wrap(workers, "workers"); judge = trace.wrap(judge, "judge"); }
        Researcher r = new Researcher(workers, judge, Researcher.webTools(), line -> Crews.log(store, "research", line, 0), store).onDrive(drive);
        r.contentJudge(ContentJudge.pages(drive, model()));   // the run's own model checks the pages it fetches, or the page check's own server when one is set
        if (trace != null) r.trace(trace);
        return r;
    }

    /** Bind and start. {@code port} 0 = ephemeral (tests). {@code crewHour} < 0 = no nightly crews. */
    public static LibrarianDaemon start(LibraryStore store, String host, int port, String driveUrl, String model, int crewHour) throws IOException {
        return start(store, host, port, driveUrl, model, crewHour, -1);
    }

    /**
     * The same, with the shared door: {@code doorPort} 0 = ephemeral (tests), -1 = none. The door is a second listener on this machine's
     * loopback that only a relay (tailscale serve, a cloudflared tunnel) points at; the identity headers a relay adds are trusted there and
     * nowhere else, since on the main port any program on the machine could write them (docs/AFTER_0_6.md §5).
     */
    public static LibrarianDaemon start(LibraryStore store, String host, int port, String driveUrl, String model, int crewHour, int doorPort) throws IOException {
        return start(store, host, port, driveUrl, model, crewHour, doorPort, null);
    }

    /**
     * The same for a library that runs under an account service (0.8.0), when {@code vouching} names the service: every request but
     * {@code /healthz} is then answered by the statement the service signed for it and by nothing else ({@link Vouching}), the library's
     * own sign-in is never asked, the shared door stays shut, and the calls and settings that act on the machine are closed
     * ({@link Hosted}). Null: the library as it always was.
     */
    public static LibrarianDaemon start(LibraryStore store, String host, int port, String driveUrl, String model, int crewHour, int doorPort, Vouching vouching) throws IOException {
        return start(store, host, port, driveUrl, model, crewHour, doorPort, vouching, 0);
    }

    /** The same as one start of a library under an account service, the registry's {@code epoch}: an earlier start of it gives its folder's lease to this one at once. */
    public static LibrarianDaemon start(LibraryStore store, String host, int port, String driveUrl, String model, int crewHour, int doorPort, Vouching vouching, long epoch) throws IOException {
        if (vouching != null && doorPort >= 0) throw new IOException("A library under an account service has no shared door: it is reached through the service alone.");
        Lease lease = vouching != null && epoch > 0 ? Lease.acquire(store, epoch, vouching.service) : Lease.acquire(store);   // one daemon per library; refused with the holder's pid otherwise
        HttpServer s;
        try { s = HttpServers.create(new InetSocketAddress(host, port), 0); } catch (IOException e) { lease.close(); throw e; }
        // The Librarian's endpoint serves THE LIBRARY: a patron must not reach `fix` or `secure` through it
        // (seen 2026-09-03 — a Claude Code session registered against /rpc listed every codezaiku tool).
        McpServer.setToolFilter(vouching == null ? n -> n.startsWith("library_") : n -> n.startsWith("library_") && (!Hosted.any() || Hosted.offered(n)));   // a hosted library's list leaves the machine's tools out, while one runs in this process
        McpServer.trustProven(true);   // over /rpc and /mcp the patron is the one this daemon proved by a key or a session, the keeper included
        LibrarianDaemon d = new LibrarianDaemon(store, s, driveUrl, model);
        d.lease = lease;
        if (vouching != null) { d.vouching = vouching; Gated.CONTEXT = ServiceUses::context; Gated.CAPTURE = ServiceUses::capture; Gated.UNMARKED = ServiceUses::unmarked; Gated.WEB = ServiceUses::webUse; NodeGates.placesThrough(Config.get(NodeGates.SEARCH_GATE)); Hosted.begin(store); Config.writable(Hosted::ownSetting); ServiceAccess.service = vouching.at; ServiceUses.keepEndsIn(store.root().resolve("catalog")); }   // the ends of uses it kept before it stopped are told again   // from here this process changes only the library's own settings
        lease.whenTaken(d::anotherHolds);   // another process holds the library now: this one stops working on it, and ends
        SpendPurse.outsideWork(store);   // a model call answered at once, outside a chat turn or a job, goes on this library's ledger as other work
        // the caps' hold (0.8.5): every paid call of this library puts its most aside against its model entry's month and its phone's first;
        // a job's call a cap refuses stops the job after it, its work kept to resume
        Holds.serve(store); Holds.CAP_JOB = d.jobs::capJob; Checkpoint.CAPPED = d.jobs::isCapped;
        d.loopbackOnly = LocalName.loopbackOnly(s.getAddress());   // listening on the loopback only: it answers only to the loopback's names
        d.followVault();
        d.watchStalls();
        if (vouching != null) { Gated.CAPPED = d.jobs::capped; Checkpoint.CAPPED = d.jobs::isCapped; d.watchCaps(); }   // a cap stops a run after its call, kept to resume (stage 3)
        Runtime.getRuntime().addShutdownHook(new Thread(lease::close, "serve-lease-release"));   // systemd stops us with SIGTERM
        // the jobs it leaves running say why when they resume: an update, or a restart
        d.stopping = new Thread(() -> { String to = Updater.restartingTo(); d.jobs.stopping(to == null ? Jobs.RESTART : Jobs.UPDATE, to); }, "serve-stopping");
        Runtime.getRuntime().addShutdownHook(d.stopping);
        s.createContext("/", x -> d.handle(new PerRequest(x)));   // each request's marks are its own: the server's are shared by every request
        s.setExecutor(Executors.newCachedThreadPool(r -> { Thread t = new Thread(r, "librarian-http"); t.setDaemon(true); return t; }));
        s.start();
        ChatShown.recordAddress(store, d.url());   // where its pages are, for the full addresses the chat in a terminal prints
        if (doorPort >= 0) { try { d.openDoor(doorPort); } catch (IOException e) { d.stop(); throw e; } }
        // once per library, before any run: the runs of fields that act only when asked, from before runs were recorded, go into the ledger
        try { Fields.Migrated m = Fields.migrate(store); if (m != null) Crews.log(store, "upgrade", "fields ledger: " + m.fromLog() + " run(s) from the research log, " + m.byCommand() + " filed by a field's own command, " + m.fromQuestions() + " that researched a question a field's own command filed" + (m.notes().isEmpty() ? "" : ". " + String.join(" ", m.notes())), 0); }
        catch (IOException e) { Crews.log(store, "upgrade", "the fields ledger could not be written: " + e.getMessage() + ". researchzosho profile runs upgrade tries again", 0); }
        // once per library: what was made from runs that let something in before their filings were held back is made as if they always had been
        try { String said = HeldBack.repair(store); if (said != null) Crews.log(store, "upgrade", said, 0); }
        catch (IOException e) { Crews.log(store, "upgrade", "held back: the one-time repair did not finish (" + e.getMessage() + "); it runs again at the next start", 0); }
        d.jobs.start();   // re-queues what a previous daemon left behind
        d.indexUpkeep = IndexUpkeep.start(store, crewHour >= 0 || vouching != null && Scheduler.nightsOn());   // the search index brought to this version's shape behind the library's work: the words at once, the vectors as the search model allows
        IndexRewrites.resume(store);   // removed pictures' words an earlier process owed the index's files, written out of them in the background (2026-12-06)
        Help.prefetch();   // an installed release fetches its documentation now, off this thread, so the first question finds it kept
        // a SearXNG settings file an earlier version wrote, unchanged, is written again for this one (0.8.1 leaves out the engines based in an avoided place); an edited one is the person's
        Thread searx = new Thread(() -> { String did = Searx.upgrade(); if (!did.isEmpty()) Crews.log(store, "upgrade", did, 0); }, "searxng-settings");
        searx.setDaemon(true); searx.start();
        if (crewHour >= 0) {
            d.crews = Crews.nightly(store, crewHour, () -> {
                try { d.jobs.submit("crews", "", M.createObjectNode()); } catch (IOException e) { Crews.log(store, "nightly", "could not start the nightly tasks: " + e, 0); }
            });
            d.crews.start();
        }
        return d;
    }

    public int port() { return server.getAddress().getPort(); }
    /** The shared door's port, or -1 without one. */
    public int doorPort() { HttpServer d = door; return d == null ? -1 : d.getAddress().getPort(); }

    /** Opens the shared door at a port on this machine's loopback (0 = any free one); nothing when it is open. The service's watcher calls this when `share` is on. */
    public synchronized void openDoor(int port) throws IOException {
        if (door != null) return;
        HttpServer d2 = HttpServers.create(new InetSocketAddress("127.0.0.1", port), 0);
        d2.createContext("/", x -> { HttpExchange own = new PerRequest(x); own.setAttribute(DOOR, Boolean.TRUE); handle(own); });
        d2.setExecutor(Executors.newCachedThreadPool(r -> { Thread t = new Thread(r, "librarian-door"); t.setDaemon(true); return t; }));
        d2.start();
        door = d2;
    }

    /** The phone door: a third listener on the loopback, which only a relay points at and which serves the phone page alone ({@link PhoneDoor}); null while closed. */
    private volatile PhoneDoor phoneDoor;

    /** Opens the phone door at a port on this machine's loopback (0 = any free one); nothing when it is open. A library under an account service has none. */
    public synchronized void openPhoneDoor(int port) throws IOException {
        if (phoneDoor != null) return;
        if (vouching != null) throw new IOException("A library under an account service has no phone door: it is reached through the service alone.");
        phoneDoor = PhoneDoor.open(this, store, port);
    }

    /** Closes the phone door; nothing when it is closed. The pairings stay. */
    public synchronized void closePhoneDoor() { PhoneDoor p = phoneDoor; if (p == null) return; phoneDoor = null; p.close(); }

    /** The phone door's port, or -1 while it is closed. */
    public int phoneDoorPort() { PhoneDoor p = phoneDoor; return p == null ? -1 : p.port(); }

    /** The phone door itself, for a test that reads its counts; null while closed. */
    PhoneDoor phoneDoor() { return phoneDoor; }

    /** Closes the shared door; nothing when it is closed. */
    public synchronized void closeDoor() { HttpServer d = door; if (d == null) return; door = null; d.stop(0); }
    /** Whether the shared door is open: the library is reached from outside, and its agent card is served ({@link A2a}). */
    public boolean doorOpen() { return door != null; }

    private volatile A2a a2a;
    A2a a2a() { A2a a = a2a; if (a == null) a2a = a = new A2a(this, store); return a; }

    /** The library as an agent (A2A): its card by GET, its calls by POST, both only while the door is open. A token the library refuses is said by the status. */
    private void a2a(HttpExchange x, String path, String method, String bodyText) throws IOException {
        if (A2a.CARD.equals(path)) {
            if (!"GET".equals(method)) { x.getResponseHeaders().set("Allow", "GET"); x.sendResponseHeaders(405, -1); x.close(); return; }
            A2a.Out o = a2a().card(); reply(x, o.status(), o.body()); return;
        }
        if (!"POST".equals(method)) { x.getResponseHeaders().set("Allow", "POST"); x.sendResponseHeaders(405, -1); x.close(); return; }
        JsonNode req;
        try { req = bodyText.isBlank() ? M.createObjectNode() : M.readTree(bodyText); }
        catch (JacksonException e) { A2a.Out o = A2a.parseError(); reply(x, o.status(), o.body()); return; }
        Patrons.Patron patron;
        try { patron = patron(x, M.createObjectNode()); }
        catch (ProtocolError e) { A2a.Out o = A2a.forbidden(e.getMessage()); reply(x, o.status(), o.body()); return; }
        A2a.Out o = a2a().rpc(req, patron); reply(x, o.status(), o.body());
    }
    public String url() { return "http://" + server.getAddress().getHostString() + ":" + port(); }
    private Lease lease;
    /** The hook that writes why the service stopped, for the jobs it leaves running; a daemon stopped in the program (a test) takes it away. */
    private Thread stopping;
    /**
     * Stops the daemon; each piece once, however many times it is asked. A daemon that gave the library up to another process writes nothing
     * as it stops: no reason for its jobs (the service's stop marker), no lease file of its own to remove.
     */
    public void stop() { if (!stopped.compareAndSet(false, true)) return; try { stopNow(); } finally { ended.countDown(); } }

    private final AtomicBoolean stopped = new AtomicBoolean();
    /** Released when the daemon has stopped, by {@link #stop()} or because another process holds the library. */
    private final CountDownLatch ended = new CountDownLatch(1);

    /** How long a stopping service waits for its index's upkeep to end. */
    static volatile long UPKEEP_END_MS = 5_000;

    /**
     * The search index's upkeep is told to end and waited for, a few seconds at most: once a service has stopped, nothing of it opens
     * the library's index any more. Told and not waited for, the upkeep could come to run after the stop and open the index of a folder
     * that had been removed meanwhile, which put the folder back (2026-11-28). A library given up to another process does not wait.
     */
    private void endUpkeep() {
        if (indexUpkeep == null) return;
        indexUpkeep.interrupt();
        if (Thread.currentThread() == indexUpkeep) return;
        try { indexUpkeep.join(UPKEEP_END_MS); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
    }

    private void stopNow() { if (stopping != null) { try { Runtime.getRuntime().removeShutdownHook(stopping); } catch (IllegalStateException exiting) { } } if (crews != null) crews.interrupt(); if (stallWatch != null) stallWatch.interrupt(); jobs.stop(); endUpkeep(); if (held != null) { DriveClient.GATE = null; NotHolder.unfence(store.root()); } server.stop(0); if (door != null) door.stop(0); closePhoneDoor(); McpConnections.closeFor(store); SpendPurse.outsideWorkEnds(store); Holds.close(store); if (vouching != null) { Hosted.end(store); if (!Hosted.any()) Config.writable(null); } if (lease != null) lease.close(); }
    public Jobs jobs() { return jobs; }
    public String describeWorkers() {
        return ModelSlots.describe() + "; on " + String.join(", ", jobs.drives().stream().map(d -> d.isEmpty() ? driveNow() : d).toList());
    }
    /** Waits until the daemon has stopped: for a service, until another process holds the library (or for ever, until the process is ended). */
    public void join() throws InterruptedException { ended.await(); }

    /** Whether the daemon stopped within {@code ms}. */
    boolean endedWithin(long ms) throws InterruptedException { return ended.await(ms, TimeUnit.MILLISECONDS); }

    // ---- another process holds the library ----

    /** The sentence said from the moment another live process is found holding the library's lease; null while this process holds it. */
    private volatile String notHolder;
    /** The one line the serve command ends with when it stopped because another process holds the library; null otherwise. */
    private volatile String gaveUpLine;
    /** How long the daemon gives its running jobs to end once another process holds the library, before it ends anyway; a test shortens it. */
    static volatile long GIVE_UP_WAIT_MS = 30_000;
    /** How long it answers reads at least before it ends, so the request that found the loss gets its answer; a test lengthens it. */
    static volatile long GIVE_UP_LEAST_MS = 1_000;

    /**
     * Why this process does not hold the library's lease now, in the sentence {@code /healthz} and a refused write say; null when it holds
     * it. The lease is looked at first: one that only ran out with nobody else holding it (a laptop that slept) is taken again here.
     */
    String notHolderWhy() {
        if (notHolder != null) return notHolder;
        if (lease == null) return null;
        try { lease.check(); } catch (IOException ignored) { /* said below as the file that cannot be read */ }
        if (notHolder != null) return notHolder;
        String lost = lease.lost();
        return lost == null ? null : "This process does not hold the library's lease: " + lost + ".";
    }

    /**
     * Another live process holds the library's lease (this one was paused past it, or a second service took it after the lapse). From now
     * this process writes nothing into the library ({@link NotHolder}): it takes no new job, asks its running ones to stop and does not
     * write their end down, so their records stay running for that process or the next start to resume from their kept work, as after a
     * service stop; it refuses every request that would write, with this sentence; and once its jobs have ended, within
     * {@link #GIVE_UP_WAIT_MS}, it stops, and the serve command ends with {@link #gaveUpLine()} and a code that is not zero.
     */
    void anotherHolds(Lease.Holder h) {
        giveUp("This process does not hold the library's lease: pid " + h.pid() + " on " + h.host() + " holds it (until " + h.expires() + ").",
                "Stopped: another process holds this library's lease (pid " + h.pid() + " on " + h.host() + ", until " + h.expires() + "), and the jobs this one was running resume there or at the next start.");
    }

    /**
     * A library under an account service has lost the lease the service's registry keeps (0.8.0): its node has not said "still yours"
     * for the length of a lease, or a statement of a later start reached it. It does what a library does when another process holds
     * its folder: no new job, the running ones left for the next start, every write refused, and it ends. It never takes the lease back.
     */
    void lostToService(String why) {
        giveUp("This start of the library no longer holds it: " + why + ".", "Stopped: " + why + ". The jobs this start was running resume at the library's next start.");
    }

    private void giveUp(String why, String endLine) {
        synchronized (this) {
            if (notHolder != null) return;
            notHolder = why;
        }
        NotHolder.giveUp(store.root(), notHolder);
        jobs.giveUp(notHolder);
        log.warn("{} It takes no new job, stops its running ones for that process or the next start to resume, refuses every write and ends.", notHolder);
        if (crews != null) crews.interrupt();
        if (stallWatch != null) stallWatch.interrupt();
        if (indexUpkeep != null) indexUpkeep.interrupt();   // the search index's upkeep: told to end, never waited for (it also does nothing for a library given up)
        gaveUpLine = endLine;
        Thread t = new Thread(() -> {
            long now = System.currentTimeMillis(), until = now + GIVE_UP_WAIT_MS, earliest = now + GIVE_UP_LEAST_MS;
            while ((!jobs.running().isEmpty() && System.currentTimeMillis() < until) || System.currentTimeMillis() < earliest) { try { Thread.sleep(50); } catch (InterruptedException e) { break; } }
            stop();
        }, "serve-gave-up");
        t.setDaemon(true);
        t.start();
    }

    /** The line the serve command ends with when another process holds the library; null when this daemon was not stopped for that. */
    public String gaveUpLine() { return notHolder == null ? null : gaveUpLine; }

    // ---- dispatch ----

    /** One POST /v1 route: the protocol's method for the tool of that name, on the request's body (the patron already set). */
    private interface Route { ObjectNode apply(LibraryProtocol p, ObjectNode body) throws IOException; }

    /** A POST /v1/{name} call's answer, as the route serves it, without the socket (a test's). */
    static ObjectNode v1(LibraryProtocol p, String name, ObjectNode body) throws IOException {
        Route r = V1.get(name);
        if (r == null) throw ProtocolError.notFound("route /v1/" + name);
        return r.apply(p, body);
    }

    /** A tool that stands for a protocol operation: the route puts the op in, as the MCP tool does. */
    private static Route op(String op, Route under) { return (p, b) -> { ObjectNode a = b.deepCopy(); a.put("op", op); return under.apply(p, a); }; }

    /**
     * The POST /v1/{name} routes: every tool of the protocol by its name without its library_ prefix, served by the protocol's method of
     * the same name; a tool that stands for one operation of a wider call (look, candidates, sift; patents and its readings; records;
     * board) is that call with its op put in. research is the daemon's own route (the drive is probed first), and so are jobs/{id} and
     * crews/run; GET routes are theirs. A test pins this map, the tool list and the protocol document to each other.
     */
    private static final Map<String, Route> V1 = new LinkedHashMap<>();
    static {
        V1.put("ask", LibraryProtocol::ask); V1.put("search", LibraryProtocol::search); V1.put("reports", LibraryProtocol::reports); V1.put("get", LibraryProtocol::get); V1.put("read", LibraryProtocol::read);
        V1.put("established", LibraryProtocol::established); V1.put("submit", LibraryProtocol::submit); V1.put("add", LibraryProtocol::add); V1.put("translate", LibraryProtocol::translate); V1.put("absorb", LibraryProtocol::absorb);
        V1.put("survey", LibraryProtocol::survey); V1.put("repo", LibraryProtocol::repo); V1.put("items", LibraryProtocol::items); V1.put("check", LibraryProtocol::check);
        V1.put("reading", LibraryProtocol::reading); V1.put("questions", LibraryProtocol::questions); V1.put("bookmarks", LibraryProtocol::bookmarks); V1.put("meeting", LibraryProtocol::meeting);
        V1.put("holdings", LibraryProtocol::holdings); V1.put("who", LibraryProtocol::who); V1.put("db", LibraryProtocol::db); V1.put("remove", LibraryProtocol::remove);
        V1.put("bridges", LibraryProtocol::bridges); V1.put("seeks", LibraryProtocol::seeks); V1.put("frontier", LibraryProtocol::frontier); V1.put("inbox", LibraryProtocol::inbox);
        V1.put("serials", LibraryProtocol::serials); V1.put("subjects", LibraryProtocol::subjects); V1.put("status", LibraryProtocol::status); V1.put("help", LibraryProtocol::help);
        V1.put("changes", LibraryProtocol::changes); V1.put("map", LibraryProtocol::map); V1.put("perspectives", LibraryProtocol::perspectives); V1.put("sharpen", LibraryProtocol::sharpen);
        V1.put("explain", LibraryProtocol::explain); V1.put("request_access", LibraryProtocol::requestAccess); V1.put("access", LibraryProtocol::access);
        V1.put("subscribe", LibraryProtocol::subscribe); V1.put("unsubscribe", LibraryProtocol::unsubscribe);
        V1.put("settings", LibraryProtocol::settings); V1.put("models", LibraryProtocol::models); V1.put("mcp", LibraryProtocol::mcp); V1.put("share", LibraryProtocol::share);
        V1.put("sources", LibraryProtocol::sources); V1.put("owned", LibraryProtocol::owned); V1.put("my_shelf", LibraryProtocol::myShelf); V1.put("prefs", LibraryProtocol::prefs);
        V1.put("dna", LibraryProtocol::dna); V1.put("follow", LibraryProtocol::follow); V1.put("react", LibraryProtocol::react); V1.put("dossier", LibraryProtocol::dossier);
        V1.put("export", LibraryProtocol::export); V1.put("suggest", LibraryProtocol::suggest); V1.put("tell", LibraryProtocol::tell);
        V1.put("video", LibraryProtocol::video); V1.put("look", op("look", LibraryProtocol::video)); V1.put("candidates", op("candidates", LibraryProtocol::video)); V1.put("sift", op("sift", LibraryProtocol::video));
        V1.put("patents", LibraryProtocol::patents); V1.put("patent_abstracts", op("abstracts", LibraryProtocol::patents)); V1.put("patent_claims", op("claims", LibraryProtocol::patents));
        V1.put("home", LibraryProtocol::home); V1.put("records", op("records", LibraryProtocol::home));
        V1.put("career", LibraryProtocol::career); V1.put("board", op("board", LibraryProtocol::career));
        V1.put("job", LibraryProtocol::job); V1.put("job_stop", op("stop", LibraryProtocol::job)); V1.put("crews", LibraryProtocol::crews); V1.put("spend", LibraryProtocol::spend);
        V1.put("images", LibraryProtocol::images); V1.put("quick", LibraryProtocol::quick); V1.put("verify", LibraryProtocol::verify);
    }

    /** Every POST /v1 route this daemon serves, as the protocol document lists them: the map's names, then its own three. */
    public static Set<String> v1Routes() {
        Set<String> all = new LinkedHashSet<>(V1.keySet());
        all.add("research"); all.add("jobs/{id}"); all.add("crews/run");
        return Collections.unmodifiableSet(all);
    }

    /** Whether the main port listens on the loopback only. */
    private volatile boolean loopbackOnly;

    private void handle(HttpExchange x) throws IOException {
        x.getResponseHeaders().set("X-Content-Type-Options", "nosniff");   // nothing this program serves is read as another type than it says: only its own script files are scripts
        String path = x.getRequestURI().getPath();
        String method = x.getRequestMethod();
        if (ModelNetworks.refused(x)) return;   // a model server's network with no way out asks nothing of the library, at any door (ModelNetworks)
        if (Proxy.behindTrusted(x)) x.setAttribute(Proxy.PROXIED, Boolean.TRUE);   // from a proxy the setting names: its forwarded headers are believed
        // on the loopback only, a request under another name came from a page elsewhere that pointed its own name here (LocalName)
        if (loopbackOnly && !Boolean.TRUE.equals(x.getAttribute(DOOR)) && !Proxy.proxied(x) && !LocalName.servedHere(x.getRequestHeaders().getFirst("Host"))) { LocalName.refuse(x); return; }
        if ("/healthz".equals(path)) { health(x, method); return; }   // a proxy's or a platform's check: no sign-in, no body
        if (vouching != null) {   // a library under an account service: the statement the service signed for this request, or nothing
            if (path.startsWith(Held.INTERNAL)) {   // the service's own calls: what they start (the night) is asked for under the service's statement
                Vouching.CURRENT.set(x.getRequestHeaders().getFirst(Statement.HEADER));
                try { internal(x, path, method); } finally { Vouching.CURRENT.remove(); }
                return;
            }
            if (!vouched(x, path)) return;
            // a caller with no account (0.8.7): the free tools' routes and the MCP address go on, and nothing else, whatever it is (a page, a
            // file, a run, a resource, a route added later): one refusal by default, before the surfaces are told apart
            Vouching.Free free = (Vouching.Free) x.getAttribute(FREE_SEEN);
            if (free != null && !free.opens(method, path)) { x.getRequestBody().close(); reply(x, 403, needsAccount(free)); return; }
            Held h = Held.quiet(path) ? null : held;   // what a page asks by itself is not use: it keeps no library awake
            if (h != null) { h.open.incrementAndGet(); h.used(); }
            Vouching.CURRENT.set(x.getRequestHeaders().getFirst(Statement.HEADER));
            if (free != null) Vouching.FREE.set(free);
            if (Boolean.TRUE.equals(x.getAttribute(RUNS_SEEN))) Vouching.RUNS.set(Boolean.TRUE);
            ServiceUses.RequestUse asked = new ServiceUses.RequestUse(store);   // a call that costs outside any run is this request's use (stage 3)
            ServiceUses.REQUEST.set(asked);
            try { served(x, path, method); } finally { ServiceUses.REQUEST.remove(); asked.end(); Vouching.CURRENT.remove(); Vouching.FREE.remove(); Vouching.RUNS.remove(); if (h != null) { h.open.decrementAndGet(); h.used(); } }
            return;
        }
        served(x, path, method);
    }

    /** The service this library runs under; null for a library on its own. */
    private Vouching vouching;
    /** Request attribute: who the request's statement says it is. */
    static final String VOUCHED = "rz.vouched";
    /** Request attribute: the service said this request may run it from the chat (0.8.12). */
    static final String RUNS_SEEN = "rz.runs";
    /** Request attribute: what a caller with no account may use, when its statement is one (0.8.7). */
    static final String FREE_SEEN = "rz.free";

    /** What a caller with no account is told of anything but its free tools: the sentence, and where to sign in beside it. */
    static ObjectNode needsAccount(Vouching.Free free) {
        ObjectNode e = error("forbidden", FreeCalls.needsAccount(free.signIn(), free.tools()));
        ((ObjectNode) e.get("error")).put("sign_in", free.signIn());
        return e;
    }
    /** The library's own sign-in pages, which a hosted library does not have: the account service answers at these addresses. */
    private static final Set<String> OWN_SIGN_IN = Set.of("/login", "/login/code", "/login/oidc", "/login/oidc/callback", "/login/passkey", "/login/passkey/options", "/logout", "/join", "/account", "/account/passkey", "/account/passkey/options");

    /** Whether the request carries a statement that checks; when not, it is answered 403 with the sentence and nothing of it is read. */
    /** This start's side of the lease the account service keeps; null for a library started with no epoch (a test's, in its own process). */
    private volatile Held held;

    /**
     * The library is this start of it, the registry's {@code epoch}: statements of another start are not answered, and a watch ends
     * the library when its node has been silent for the length of a lease.
     */
    void heldAs(long epoch) {
        Held h = new Held(epoch);
        held = h;
        // from the moment the service has been silent for a lease, this start asks no model and writes nothing more, whatever thread
        // tries first: a process frozen and let go must not race another start of the library before its watch has looked
        String lost = "This start of the library no longer holds it: the account service has not said for a lease's time that it does.";
        DriveClient.GATE = () -> h.silent() ? lost : null;
        NotHolder.fence(store.root(), () -> h.silent() ? lost : null);
        Thread t = new Thread(() -> {
            while (!stopped.get() && notHolder == null) {
                try { Thread.sleep(Math.max(50, Held.LEASE_MS / 20)); } catch (InterruptedException e) { return; }
                if (h.silent()) { lostToService("the account service has not said for " + Held.LEASE_MS / 1000 + " seconds that the library is still this start's"); return; }
            }
        }, "library-held");
        t.setDaemon(true);
        t.start();
    }

    /** The statement's epoch against this start's: a later start has the library now, and an earlier one's statement is not answered. */
    private void sameStart(Statement.Claims c) throws IOException {
        Held h = held;
        if (h == null || c.epo() == h.epoch) return;
        if (c.epo() > h.epoch) {
            lostToService("the account service has started this library again (start " + c.epo() + "; this is start " + h.epoch + ")");
            throw new IOException("This start of the library has been replaced by a later one. Ask again.");
        }
        throw new IOException("The statement was made for an earlier start of this library.");
    }

    /**
     * The account service's own calls, under its own statement: "still yours", answered with what the library is doing, and the
     * night's tasks, which the service starts for a hosted library at the library's minute.
     */
    private void internal(HttpExchange x, String path, String method) throws IOException {
        try {
            Statement.Claims c = vouching.claims(x, store);
            if (!c.via().equals(Statement.SERVICE)) throw new IOException("This call is the account service's own.");
            sameStart(c);
            byte[] said = x.getRequestBody().readAllBytes();
            if (!"POST".equals(method)) { reply(x, 405, error("invalid_args", "POST")); return; }
            if (path.equals(Held.STILL_YOURS)) {
                // the service's word on who may open this library now: anyone it no longer names is forgotten here, their webhook with them (S15)
                if (said.length > 0) { JsonNode p = M.readTree(said); if (p.path("members").isObject()) Hosted.keepOnly(store, p.path("members")); }
                Held h = held;
                if (h != null) h.heard();
                Jobs.Line line = jobs.line();
                ObjectNode o = M.createObjectNode();
                o.put("epoch", h == null ? 0 : h.epoch); o.put("version", Version.string());
                o.put("open", h == null ? 0 : h.open.get()); o.put("idle_ms", h == null ? 0 : h.idleMs());
                o.put("jobs_running", line.running()); o.put("jobs_waiting", line.waiting()); o.put("jobs_held", line.held()); o.put("night", line.night()); o.put("jobs_ended", jobs.ended());
                o.put("chat_live", Pages.turnInProgress());
                o.put("due_at", line.held() > 0 ? ResearchSettings.nextOpen() : 0);
                String asked = ServiceEncryption.takeAsked();   // its keeper's choice of encryption, carried to the service once (stage 4b)
                if (asked != null) o.put("encryption_asked", asked);
                reply(x, 200, o);
            } else if (path.equals(Held.NIGHT)) {
                if (notHolder != null) { reply(x, 503, error("unavailable", notHolder)); return; }
                Jobs.Line line = jobs.line();
                String id = line.night() ? "" : jobs.submit("crews", "", M.createObjectNode());   // one night at a time: a second word while one runs starts nothing
                reply(x, 200, M.createObjectNode().put("job_id", id).put("state", line.night() ? "running" : "queued"));
            } else reply(x, 404, error("not_found", "No such call."));
        } catch (IOException | RuntimeException e) {
            try { x.getRequestBody().close(); } catch (IOException ignored) { }
            reply(x, 403, error("forbidden", e.getMessage() == null ? "The statement cannot be read." : e.getMessage()));
        }
    }

    private boolean vouched(HttpExchange x, String path) throws IOException {
        try {
            Statement.Claims c = vouching.claims(x, store);
            x.setAttribute(VOUCHED, vouching.patron(store, c));
            if (c.free()) x.setAttribute(FREE_SEEN, new Vouching.Free(c.tools(), c.signin(), c.addr(), c.all()));   // the address the service vouched for: whose calls a cancel may name
            if (c.adm()) x.setAttribute(RUNS_SEEN, Boolean.TRUE);   // the service's word that this post may run it from the chat (0.8.12)
            sameStart(c);
            if (!c.free() && OWN_SIGN_IN.contains(path)) { reply(x, 404, error("not_found", "Signing in and accounts are at the account service this library runs under (" + vouching.service + ").")); return false; }
            return true;
        } catch (IOException | RuntimeException e) {
            x.getRequestBody().close();
            reply(x, 403, error("forbidden", e.getMessage() == null ? "The statement cannot be read." : e.getMessage()));
            return false;
        }
    }

    private void served(HttpExchange x, String path, String method) throws IOException {
        boolean reads = "GET".equals(method) || "HEAD".equals(method);
        if (!reads && notHolder == null && lease != null) { try { lease.check(); } catch (IOException ignored) { } }   // a request that may write: is the library still this process's?
        if (!reads && notHolder != null && Pages.isPage(path)) { refuse(x, notHolder); return; }   // a form writes: refused; the pages themselves are still read
        try {
            String contentType = x.getRequestHeaders().getFirst("Content-Type");
            boolean multipart = contentType != null && contentType.toLowerCase(Locale.ROOT).startsWith("multipart/form-data");
            // a form with files posted to a page is read as it arrives, its files written straight to disk (Uploads.multipart); everything else is small and read whole
            byte[] bodyBytes = multipart && Pages.isPage(path) ? new byte[0] : x.getRequestBody().readAllBytes();
            String bodyText = multipart ? "" : new String(bodyBytes, StandardCharsets.UTF_8);
            if (A2a.CARD.equals(path) || A2a.PATH.equals(path)) { a2a(x, path, method, bodyText); return; }   // the library as an agent for other agents
            if (path.startsWith("/static/") && "GET".equals(method)) { Pages.staticFile(x, path.substring("/static/".length())); return; }   // a file the program ships for its pages: no sign-in, as the icon
            if (Pages.isPage(path)) {
                // a form posted from a page of another site is refused before it is read, whoever the browser is here (OwnPage)
                if (!OwnPage.allowed(x)) { OwnPage.refuse(x); return; }
                // the library in a browser: HTML in, form fields (not JSON) in, the reader proved by the cookie; a file posted with a form is written to a folder of its own
                Map<String, String> form;
                String refused = null, notTakenHere = null;
                if (multipart) {
                    // the Translate form takes a comic's volume, several hundred megabytes (one setting says how much); every other page what it took before
                    boolean translate = path.equals("/translate");
                    long limit = translate ? Uploads.translateLimit() : Uploads.MAX;
                    String over = translate ? Uploads.translateOverSaid() : "The file is larger than the page takes, 64 MB. Add it at the command line on this machine instead.";
                    try {
                        if (Uploads.declared(x.getRequestHeaders().getFirst("Content-Length")) > limit) { Uploads.drain(x.getRequestBody()); throw ProtocolError.invalidArgs(over); }   // said by the post itself: refused before a byte is kept
                        form = Uploads.posted(x.getRequestBody(), contentType, limit, over);
                        // under an account service that takes no files, or files of plain text alone: what came is dropped, and the person told where they can
                        String notTaken = HouseRules.refused(form);
                        if (notTaken != null) {
                            Uploads.drop(form);
                            // the Translate page says it above its form, and the chat's own script shows the sentence of the answer; any other page
                            // is a plain form the browser posted, and is answered with a page that says it
                            if (translate || path.equals("/chat")) throw ProtocolError.forbidden(notTaken);
                            form = new LinkedHashMap<>(); notTakenHere = notTaken;
                        }
                    } catch (ProtocolError e) {
                        if (!translate) throw e;   // every other page answers as it did
                        form = new LinkedHashMap<>(); refused = e.getMessage();   // the Translate page says it above its form, as it says its other refusals
                    }
                } else form = Pages.form(bodyText, contentType);
                if (form.containsKey(Uploads.REFUSED)) { form = new LinkedHashMap<>(form); form.remove(Uploads.REFUSED); }   // only this server says a post was refused
                if (refused != null) form.put(Uploads.REFUSED, refused);
                x.setAttribute(BODY, bodyText);   // the passkey calls post JSON, not a form
                Patrons.Patron who;
                try { who = patron(x, M.createObjectNode()); }
                catch (ProtocolError e) {
                    // the browser's cookie carries a token the library refuses now (removed since): forget it and go on as a visitor,
                    // instead of refusing every page until the person finds the sign-out link (a browser stayed "Not allowed", 2026-10-09)
                    String c = Pages.cookie(x, Pages.COOKIE);
                    if (!"forbidden".equals(e.code) || c == null || c.isBlank() || x.getRequestHeaders().getFirst("Authorization") != null) throw e;
                    Pages.clearCookie(x);
                    who = Patrons.Patron.ANONYMOUS;
                }
                if (who.anonymous()) who = Boolean.TRUE.equals(x.getAttribute(DOOR)) ? Patrons.Patron.DOOR_WEB : Patrons.Patron.WEB;   // someone in the browser who has not signed in; Patrons.check decides what that may do
                // a visitor who asked to be let in: once the owner has let them in, their next load signs them in and loads again as them
                if (who.web()) { String ask = Pages.cookie(x, Pages.ASK); if (ask != null && !ask.isBlank() && Pages.collectAsk(x, store, ask)) { Pages.redirectTo(x, x.getRequestURI().toString()); return; } }
                if (notTakenHere != null) { Pages.notTaken(x, store, who, path, notTakenHere); return; }
                Pages.handle(x, this, store, who, query(x), form);
                if (!reads) jobs.pickUp();   // a run a page's form filed through a ledger of its own (a translation, a picture collection, a run) starts now, not at the workers' next look
                return;
            }
            // either MCP address: a request a page of another site sent (its Origin is not this library's own address as the browser sees it)
            // is refused before it is read, as the MCP specification requires against DNS rebinding; one with no Origin (a program's) goes on (2026-12-05)
            if (("/rpc".equals(path) || AgentTools.PATH.equals(path)) && foreignOrigin(x)) { reply(x, 403, originRefused()); return; }
            JsonNode parsed = bodyText.isBlank() ? M.createObjectNode() : M.readTree(bodyText);
            if (!parsed.isObject()) throw ProtocolError.invalidArgs("The request body must be a JSON object.");
            ObjectNode body = (ObjectNode) parsed;
            Map<String, String> q = query(x);
            Patrons.Patron patron = patron(x, body);
            body.set("patron", patronNode(patron));
            LibraryProtocol p = new LibraryProtocol(store);
            JsonNode out;
            if ("/rpc".equals(path) || AgentTools.PATH.equals(path)) {
                // MCP over Streamable HTTP, the request/response subset: POST a JSON-RPC message, get JSON back;
                // a notification is accepted with 202 and no body; the server-push stream (GET) is not offered (405).
                // /mcp is the same, with the tools made for assistants alone (2026-12-05): one handler, one filter more
                if (!"POST".equals(method)) { x.getResponseHeaders().set("Allow", "POST"); x.sendResponseHeaders(405, -1); x.close(); return; }
                JsonNode req = M.readTree(bodyText);
                if (req.path("params").path("arguments").isObject()) ((ObjectNode) req.path("params").path("arguments")).set("patron", provenNode(patron));
                // resources and a task's methods carry no arguments: the proven caller rides in the params, over whatever the request named there
                if (req.isObject() && (req.path("method").asText("").startsWith("resources/") || req.path("method").asText("").startsWith("tasks/"))) {
                    if (!req.path("params").isObject()) ((ObjectNode) req).putObject("params");
                    ((ObjectNode) req.get("params")).set("patron", provenNode(patron));
                }
                Vouching.Free free = Vouching.free();
                McpServer.Shortlist agents = AgentTools.PATH.equals(path) ? AgentTools.shortlist() : null;   // null at /rpc: every tool, as before
                // a caller with no account: its own door; where apps sign in at the service, its list is every tool here, and a call the door refuses is the 401 that starts an app's sign-in (2026-12-05)
                Predicate<String> only = free == null ? null : free.listsAll() && "tools/list".equals(req.path("method").asText("")) ? name -> true : free.tools()::contains;
                String refusal = free == null ? null : FreeCalls.needsAccount(free.signIn(), free.tools());
                ObjectNode extra = free == null ? null : M.createObjectNode().put("sign_in", free.signIn());
                // the revision of 2026-07-28 when the request names it, by its own rules; every other request as it always was (2026-12-05)
                boolean modern = Modern.asks(req, x.getRequestHeaders().getFirst(Modern.HEADER_VERSION));
                Hangup.Work<McpServer.Answer> call = modern ? () -> McpServer.modernFor(req, store, only, refusal, extra, agents, x.getRequestHeaders()::getFirst)
                        : () -> { ObjectNode e = McpServer.envelopeFor(req, store, only, refusal, extra, agents); return new McpServer.Answer(e, e == null ? 202 : 200); };
                String watched = Hangup.ofRpc(req);
                String caller = mcpCaller(x, patron, free);
                // a client of a revision before 2026-07-28 cancels a call with a message of its own: the same caller's call under way stops; any
                // other is left as it is. Under the revision of 2026-07-28 a hang-up is the cancel, and such a message does nothing (2026-12-05)
                if (!modern && req.path("method").asText("").equals("notifications/cancelled") && (req.get("id") == null || req.get("id").isNull()))
                    Hangup.cancel(caller, req.path("params").get("requestId"));
                // a call with a progress token, from a client that accepts an event stream, is answered as one: its stages, then its response
                JsonNode token = req.path("params").path("_meta").get("progressToken");
                boolean stream = watched != null && token != null && (token.isTextual() || token.isIntegralNumber()) && acceptsStream(x);
                McpServer.Answer a = watched == null ? call.call() : Hangup.watch(x, watched, stream ? token : null, caller, req.get("id"), call);   // a quick answer or a draft check stops when its caller hangs up (2026-12-05)
                if (req.path("method").asText("").equals("tools/call") || req.path("method").asText("").equals("tasks/update")) jobs.pickUp();   // a run or a translation the tool filed (or an answer released) through a ledger of its own starts now, not at the workers' next look
                ObjectNode env = a.envelope();
                if (env == null) { x.sendResponseHeaders(202, -1); x.close(); return; }
                if (vouching != null && !Hangup.headSent(x)) { String mark = AppSignIn.mark(env, free, patron); if (mark != null) x.getResponseHeaders().set(AppSignIn.MARK, mark); }   // for the account service alone, which never passes it on; never once the head is out (2026-12-05)
                String gaveUp = notHolder;   // a tool that would write, refused because another process holds the library: 503, as over the other routes
                reply(x, gaveUp != null && env.path("error").path("message").asText("").contains(gaveUp) ? 503 : a.status(), env);
                return;
            }
            if (("/favicon.ico".equals(path) || "/favicon.png".equals(path)) && "GET".equals(method)) {
                byte[] icon = favicon();
                x.getResponseHeaders().set("Content-Type", "image/png");
                x.getResponseHeaders().set("Cache-Control", "public, max-age=86400");
                x.sendResponseHeaders(200, icon.length);
                try (OutputStream os = x.getResponseBody()) { os.write(icon); }
                return;
            }
            if (path.startsWith("/v1/jobs/") && "POST".equals(method)) {
                // job control by route: the op and the id go to library_job; the daemon then picks up a run the answer queued
                String id = path.substring("/v1/jobs/".length()).strip();
                if (id.isEmpty()) { Patrons.check(store, patron, Patrons.Level.read); throw ProtocolError.notFound("A run is controlled by its id, such as POST /v1/jobs/J-0001 with op stop, pause, resume, choose, allow or decline, or take_up to resume a run that failed or was stopped."); }
                if (body.path("op").asText("").isBlank()) throw ProtocolError.invalidArgs("Say what to do with the run: op is stop, pause, resume, choose, allow or decline, or take_up to resume a run that failed or was stopped.");
                body.put("job_id", id);
                out = p.job(body);
                jobs.pickUp();
            } else if (path.startsWith("/v1/jobs/") && "GET".equals(method)) {
                // as library_job: read access
                String id = path.substring("/v1/jobs/".length()).strip();
                if (id.isEmpty()) {
                    Patrons.check(store, patron, Patrons.Level.read);
                    throw ProtocolError.notFound("A research run is asked for by its id, such as GET /v1/jobs/J-0001. GET /v1/jobs lists the runs.");
                }
                ObjectNode a = M.createObjectNode();
                a.put("job_id", id);
                a.set("patron", patronNode(patron));
                out = p.job(a).path("job");
            } else if ("/v1/jobs".equals(path) && "GET".equals(method)) {
                ObjectNode a = M.createObjectNode();
                if (q.get("limit") != null) a.put("limit", Integer.parseInt(q.get("limit")));
                if (q.get("cursor") != null) a.put("cursor", q.get("cursor"));
                if (q.get("kind") != null) a.put("kind", q.get("kind"));
                a.set("patron", patronNode(patron));
                ObjectNode r = p.job(a);
                r.put("running", jobs.current() == null ? "" : jobs.current());
                var runningArr = r.putArray("running_ids");
                for (String id : jobs.running()) runningArr.add(id);
                r.put("queued", jobs.queued());
                r.put("workers", jobs.workers());
                out = r;
            } else if ("/v1/research".equals(path) && "POST".equals(method)) {
                // the standard header carries the caller's key as the argument does (RunKeys); read here alone, every other route leaves it
                String key = RunKeys.of(body, x.getRequestHeaders().getFirst(RunKeys.HEADER));
                if (!key.isEmpty()) body.put(RunKeys.ARG, key);
                out = research(body, patron);
            } else if ("/v1/crews/run".equals(path) && "POST".equals(method)) {
                Patrons.check(store, patron, Patrons.Level.write);
                String id = jobs.submit("crews", patron.did(), M.createObjectNode());
                out = M.createObjectNode().put("job_id", id).put("state", "queued");
            } else if ("/v1/resources".equals(path) && "GET".equals(method)) {
                out = p.resourcesList(q.get("cursor"), patron);
            } else if ("/v1/resources/templates".equals(path) && "GET".equals(method)) {
                out = p.resourceTemplates();
            } else if ("/v1/resource".equals(path) && "GET".equals(method)) {
                out = p.resourcesRead(q.get("uri"), patron);
            } else if ("/v1/status".equals(path) && "GET".equals(method)) {
                out = p.status(body);
            } else if (path.startsWith("/v1/") && "POST".equals(method)) {
                String name = path.substring(4);
                Hosted.call(store, name);   // a call of the machine's, in a library under an account service: refused whole
                Route route = V1.get(name);
                if (route == null) throw ProtocolError.notFound("route " + path);
                String watched = Hangup.ofRoute(name);
                out = watched == null ? route.apply(p, body) : Hangup.watch(x, watched, () -> route.apply(p, body));   // a quick answer or a draft check stops when its caller hangs up (2026-12-05)
                jobs.pickUp();   // a job the call filed or released through a ledger of its own (a translation, a run, a merge) is taken up now, not at the workers' next look
            } else {
                throw ProtocolError.notFound("route " + method + " " + path);
            }
            reply(x, 200, out);
        } catch (ProtocolError e) {
            ObjectNode body = error(e.code, e.getMessage());
            if (e.extra != null) ((ObjectNode) body.get("error")).setAll(e.extra.deepCopy());   // a confirm's helplines, beside the message
            if (e.code.equals(ProtocolError.RATE_LIMITED) && e.extra != null) x.getResponseHeaders().set("Retry-After", e.extra.path("retry_after").asText("60"));   // the account service's limit, as its own answers say it
            reply(x, status(e.code), body);
        } catch (NotHolder.Refused e) {
            reply(x, 503, error("unavailable", e.getMessage()));   // a write into a library another process holds now
        } catch (JacksonException e) {
            reply(x, 400, error("invalid_args", "The request body is not JSON."));
        } catch (Declined d) {
            reply(x, status("declined"), error("declined", d.statement()));   // the model declined: its own code, never an outage a client retries
        } catch (Exception e) {
            reply(x, 503, error("unavailable", "The library could not answer: " + e.getMessage()));
        }
    }

    ObjectNode research(ObjectNode body, Patrons.Patron patron) throws IOException { return research(body, patron, LibraryProtocol.Way.PROGRAM); }

    /** {@code way}: where the ask came in (the web page, a program), for the field it names and what it is told. */
    ObjectNode research(ObjectNode body, Patrons.Patron patron, LibraryProtocol.Way way) throws IOException {
        // the protocol files the job; over HTTP we can also say NOW whether a drive answers
        Patrons.check(store, patron, Patrons.Level.write);
        // a key this caller sent before is that run, answered before the model is asked anything: a retry is not refused because the
        // model is away now, and spends nothing
        ObjectNode again = new LibraryProtocol(store).repeated(body);
        if (again != null) return lined(again);
        LibraryProtocol.helpBeforeTooShort(body, way);   // a short question about harming oneself gets the help, not "too short"
        LibraryProtocol.validateResearch(body);
        // a run on a named model is asked of that model's own server, by its own model id; otherwise of the library's drives
        String named = body.path("model").asText("").strip();
        if (named.isEmpty() && Auto.isDefault()) named = Auto.NAME;   // nothing named, and there is a choice: best judgement
        // auto: the model best judgement would pick now is the one probed; the pick itself is made again when the run starts
        ModelEntries.Entry entry = named.isEmpty() || named.equalsIgnoreCase(ModelEntries.DEFAULT) ? null : named.equalsIgnoreCase(Auto.NAME) ? Auto.choose(store, Auto.Job.research(body.path("quick").asBoolean(false))).entry() : ModelEntries.get(named);
        if (entry != null && entry.name().equals(ModelEntries.DEFAULT)) entry = null;
        if (!named.isEmpty() && !named.equalsIgnoreCase(ModelEntries.DEFAULT) && !named.equalsIgnoreCase(Auto.NAME) && entry == null) throw ProtocolError.invalidArgs("No model is named " + named + ". The names are: " + String.join(", ", ModelEntries.names()) + " (researchzosho models adds one).");
        if (entry != null) {
            if (Crews.driveState(entry.drive(), entry.model(), Duration.ofSeconds(20)) != Crews.DriveState.ANSWERS) throw ProtocolError.unavailable(Hosted.on(store) ? Pages.t(Hosted.NO_MODEL) + " " + Pages.t("Research needs it.") : "No model answers at " + entry.drive() + " for " + entry.name() + " (" + entry.model() + ")." + (entry.hosted() && DriveClient.hostKey(entry.host()) == null ? " No key is kept for " + entry.host() + ": researchzosho models key " + entry.host() + " <key>." : " Research needs one."));
        } else {
            boolean any = false;
            for (String d : jobs.drives()) if (Crews.driveAnswers(d.isEmpty() ? driveNow() : d)) { any = true; break; }
            if (!any) throw ProtocolError.unavailable(Hosted.on(store) ? Pages.t(Hosted.NO_MODEL) + " " + Pages.t("Research needs it.") : "No model is answering (" + String.join(", ", jobs.drives()) + "). Research needs one.");
        }
        ObjectNode r = new LibraryProtocol(store).research(body, way);
        jobs.pickUp();
        return lined(r);
    }

    /** A research ask's answer with the line it joined: how many runs are ahead of it, and how many workers there are. */
    private ObjectNode lined(ObjectNode r) {
        r.put("queued_ahead", Math.max(0, jobs.queued() - 1) + jobs.running().size());
        r.put("workers", jobs.workers());
        return r;
    }

    /**
     * GET /healthz: 200 with the version and the library's id and name when the library opens and this daemon holds its lease, 503 with
     * the reason when the library cannot be read or the lease is another process's, or lapsed (this one was paused past it and another
     * took the library). No sign-in: a proxy or a platform asks it to know whether to send people here.
     */
    private void health(HttpExchange x, String method) throws IOException {
        if (!"GET".equals(method)) { x.getResponseHeaders().set("Allow", "GET"); x.sendResponseHeaders(405, -1); x.close(); return; }
        ObjectNode o = M.createObjectNode();
        o.put("version", Version.string());
        try {
            LibraryStore.Identity id = store.identity();
            String why = notHolderWhy();
            if (why != null) {   // a node that does not hold the library's lease does not take people
                o.put("ok", false); o.put("library_id", id.id()); o.put("why", why);
                reply(x, 503, o);
                return;
            }
            o.put("ok", true); o.put("library_id", id.id()); o.put("library_name", id.name());
            Held h = held;
            if (h != null) o.put("epoch", h.epoch);   // which start of the library answers: the account service takes back only the one it started
            reply(x, 200, o);
        } catch (IOException | RuntimeException e) {
            o.put("ok", false); o.put("why", "The library could not be read: " + e.getMessage());
            reply(x, 503, o);
        }
    }

    // ---- identity ----

    private Patrons.Patron patron(HttpExchange x, ObjectNode body) throws IOException {
        if (vouching != null) return (Patrons.Patron) x.getAttribute(VOUCHED);   // a hosted library: the statement was read before anything else, and nothing else says who this is
        String auth = x.getRequestHeaders().getFirst("Authorization");
        if (auth == null) { String c = Pages.cookie(x, Pages.COOKIE); if (c != null && !c.isBlank()) auth = "Bearer " + c; }   // a browser signed in on /login
        JsonNode claimed = body.get("patron");
        // over /rpc (and /mcp) the client's patron rides inside the JSON-RPC envelope, in params.arguments; read it from there
        // too, or the runtime it names is lost and the circulation log says "via http" (Wyrdsekai, 2026-09-08)
        if ((claimed == null || !claimed.isObject()) && body.path("params").path("arguments").path("patron").isObject()) {
            claimed = body.path("params").path("arguments").path("patron");
        }
        String runtime = claimed != null && claimed.isObject() ? claimed.path("runtime").asText("") : "";
        if (auth != null && auth.regionMatches(true, 0, "Bearer ", 0, 7) && auth.substring(7).strip().startsWith(ApiKeys.PREFIX)) {
            // a key a signed-in person made for a program of theirs: it acts as that person, a read key reading only, whatever the client claims
            ApiKeys.Key k = ApiKeys.resolve(store, auth.substring(7).strip());
            if (k == null) throw ProtocolError.forbidden("That key does not match any the library made, or it was revoked. The person it belonged to makes a new one on the Keep page or with researchzosho keys new.");
            String name;
            if (Accounts.OWNER.equals(k.did())) { Accounts.Account a = Accounts.owner(store); name = a == null ? "the person" : a.name(); }
            else {
                Patrons.Entry listed = Patrons.byDid(store, k.did());
                if (listed == null || listed.level() == Patrons.Level.deny) throw ProtocolError.forbidden("The person this key belongs to is no longer a reader of this library. Ask the person who keeps it.");
                name = listed.name();
            }
            return new Patrons.Patron(k.did(), name, k.reads() ? Patrons.KEY_READ : Patrons.KEY);
        }
        if (auth != null && auth.regionMatches(true, 0, "Bearer ", 0, 7)) {
            Patrons.Entry e = Patrons.resolve(store, auth.substring(7));
            if (e == null) {
                // not a program's token: a browser signed in to an account (the cookie holds the session's secret)
                Accounts.Account a = Accounts.bySession(store, auth.substring(7));
                if (a != null) {
                    if (!a.owner()) {
                        Patrons.Entry listed = Patrons.byDid(store, a.did());
                        if (listed == null || listed.level() == Patrons.Level.deny) throw ProtocolError.forbidden("This account is no longer a reader of this library. Ask the person who keeps it.");
                    }
                    return new Patrons.Patron(a.did(), a.name(), runtime.isEmpty() ? (Boolean.TRUE.equals(x.getAttribute(DOOR)) ? "door" : Proxy.proxied(x) ? "proxy" : "web") : runtime);
                }
                throw ProtocolError.forbidden("That token does not match any user. The library owner makes tokens with `researchzosho reader token <did>`.");
            }
            if (claimed != null && claimed.isObject() && !claimed.path("did").asText("").isBlank()
                    && !claimed.path("did").asText().equals(e.did())) {
                throw ProtocolError.forbidden("The token belongs to " + e.did() + ", not to the did in the request.");
            }
            return new Patrons.Patron(e.did(), e.name(), runtime.isEmpty() ? "http" : runtime);
        }
        if (Boolean.TRUE.equals(x.getAttribute(DOOR)) || Proxy.proxied(x)) {
            // through the shared door a relay says who the caller is: tailscale serve adds the tailnet login and name, a cloudflared quick
            // tunnel with a mail list the address Cloudflare Access checked. A listed reader with that login is signed in; anyone else is a
            // visitor, who may ask to be let in with their name filled in. On the main port these headers mean nothing, unless the request
            // came from a proxy RESEARCHZOSHO_TRUSTED_PROXY names, which is the door's place in the cloud.
            String login = x.getRequestHeaders().getFirst("Tailscale-User-Login"), name = x.getRequestHeaders().getFirst("Tailscale-User-Name");
            if (login == null || login.isBlank()) { login = x.getRequestHeaders().getFirst("Cf-Access-Authenticated-User-Email"); name = null; }
            if (login != null && !login.isBlank()) {
                x.setAttribute(IDENTITY_LOGIN, login.strip()); x.setAttribute(IDENTITY_NAME, name == null || name.isBlank() ? login.strip() : name.strip());
                Patrons.Entry e = Patrons.byDid(store, Patrons.loginDid(login));
                if (e != null && e.level() != Patrons.Level.deny) return new Patrons.Patron(e.did(), e.name().isEmpty() ? login.strip() : e.name(), runtime.isEmpty() ? (Boolean.TRUE.equals(x.getAttribute(DOOR)) ? "door" : "proxy") : runtime);
            }
        }
        if (claimed != null && claimed.isObject() && !claimed.path("did").asText("").isBlank()) {
            throw ProtocolError.forbidden("A did sent over http needs a bearer token (Authorization: Bearer …). Leave out the patron to call anonymously.");
        }
        // a browser on the library's own computer, on the main port, by one of this computer's names, is the person who keeps it (the setting
        // web.local; never through the door, and never through a proxy: a proxy on this machine connects from this machine for everyone it forwards)
        if (!Boolean.TRUE.equals(x.getAttribute(DOOR)) && !Proxy.proxied(x) && Pages.isPage(x.getRequestURI().getPath()) && WebAccess.signInRequired() && WebAccess.localOwner()
                && LocalName.thisComputer(x.getRequestHeaders().getFirst("Host"))   // asked by this computer's own name, never one a page elsewhere pointed here
                && x.getRemoteAddress() != null && x.getRemoteAddress().getAddress() != null && x.getRemoteAddress().getAddress().isLoopbackAddress()) return Patrons.Patron.OWNER_WEB;
        return Boolean.TRUE.equals(x.getAttribute(DOOR)) ? Patrons.Patron.DOOR_ANONYMOUS : Patrons.Patron.ANONYMOUS;
    }

    /** The same, marked as proved by this daemon (a key, a session, a reader's token), which lets the keeper's own did through the MCP route. */
    static ObjectNode provenNode(Patrons.Patron p) { ObjectNode o = patronNode(p); if (!p.anonymous()) o.put(McpServer.PROVEN, true); return o; }

    static ObjectNode patronNode(Patrons.Patron p) {
        ObjectNode o = M.createObjectNode();
        if (p.anonymous()) { if (p.door()) o.put("runtime", "door"); return o; }   // the door's mark rides along: nobody unlisted gets in there
        o.put("did", p.did()); o.put("name", p.name()); o.put("runtime", p.runtime());
        return o;
    }

    // ---- plumbing ----

    static int status(String code) {
        return switch (code) {
            case "not_found" -> 404;
            case "forbidden" -> 403;
            case "no_sources", "declined", "confirm" -> 422;   // declined: the model's answer, which a retry would only ask for again; confirm: the person's yes, which a retry does not give
            case "invalid_args" -> 400;
            case "budget_exceeded", ProtocolError.RATE_LIMITED -> 429;
            default -> 503;
        };
    }

    /** A request that would write, refused because another process holds the library: 503 and the sentence, in plain text. */
    private static void refuse(HttpExchange x, String why) throws IOException {
        byte[] b = (why + "\n").getBytes(StandardCharsets.UTF_8);
        x.getResponseHeaders().set("Content-Type", "text/plain; charset=utf-8");
        x.sendResponseHeaders(503, b.length);
        try (OutputStream os = x.getResponseBody()) { os.write(b); }
    }

    private static ObjectNode error(String code, String message) {
        ObjectNode e = M.createObjectNode();
        ObjectNode inner = e.putObject("error");
        inner.put("code", code);
        inner.put("message", message);
        return e;
    }

    private static Map<String, String> query(HttpExchange x) {
        Map<String, String> m = new HashMap<>();
        String q = x.getRequestURI().getRawQuery();
        if (q == null) return m;
        for (String kv : q.split("&")) {
            int eq = kv.indexOf('=');
            String k = URLDecoder.decode(eq < 0 ? kv : kv.substring(0, eq), StandardCharsets.UTF_8);
            String v = eq < 0 ? "" : URLDecoder.decode(kv.substring(eq + 1), StandardCharsets.UTF_8);
            m.put(k, v);
        }
        return m;
    }

    /**
     * Who asks at an MCP address, as this daemon proved it, for the calls a cancel message may name: the library, and the patron's id (a key
     * or a session's person, a reader's token, the account the service's statement names); for a caller with no account the address the
     * service vouched for; for an anonymous caller the address it calls from.
     */
    String mcpCaller(HttpExchange x, Patrons.Patron patron, Vouching.Free free) { return mcpCaller(store.root(), patron, free, Proxy.client(x)); }

    /** The same, from what it is made of: the library's folder, the patron, the free door's statement, the address the request came from. */
    static String mcpCaller(Path library, Patrons.Patron patron, Vouching.Free free, InetAddress from) {
        String who;
        if (free != null) who = "free@" + free.address();
        else if (patron == null || patron.anonymous()) who = "anonymous@" + (from == null ? "" : from.getHostAddress());
        else who = patron.did();
        return library.toAbsolutePath() + "|" + who;
    }

    /** Whether a request's client accepts an answer as an event stream. */
    static boolean acceptsStream(HttpExchange x) {
        for (String a : x.getRequestHeaders().getOrDefault("Accept", List.of())) if (a.toLowerCase(Locale.ROOT).contains("text/event-stream")) return true;
        return false;
    }

    /** What a request a page of another site sent to an MCP address is told. */
    static final String ORIGIN_REFUSED = "This request came from a page of another site (its Origin is not this library's own address), so it was not carried out.";

    /** Whether a request names, in Origin, a site that is not this library's own address as the browser sees it ({@link OwnPage#own}). No Origin: no. */
    static boolean foreignOrigin(HttpExchange x) {
        String origin = x.getRequestHeaders().getFirst("Origin");
        return origin != null && !origin.isBlank() && !OwnPage.own(origin, x);
    }

    /** The answer to such a request: a JSON-RPC error, as every answer at an MCP address is, under the 403 the specification gives. */
    static ObjectNode originRefused() {
        ObjectNode env = M.createObjectNode();
        env.put("jsonrpc", "2.0");
        env.putNull("id");
        env.putObject("error").put("code", -32003).put("message", ORIGIN_REFUSED).putObject("data").put("code", "forbidden");
        return env;
    }

    private static void reply(HttpExchange x, int status, JsonNode body) throws IOException {
        byte[] bytes = Hosted.any() ? Hosted.shown(M.writeValueAsString(body)).getBytes(StandardCharsets.UTF_8) : M.writeValueAsBytes(body);   // a hosted library shows its people no path of the service's machine
        if (Hangup.answered(x, status, body, bytes)) return;   // a quick answer or a draft check whose blanks went out: its answer after them, or none
        x.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        x.sendResponseHeaders(status, bytes.length);
        try (OutputStream os = x.getResponseBody()) { os.write(bytes); }
    }
}
