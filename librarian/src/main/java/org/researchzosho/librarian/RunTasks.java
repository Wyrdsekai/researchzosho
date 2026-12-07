package org.researchzosho.librarian;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.regex.Pattern;

/**
 * A run filed over MCP as a task of the extension {@code io.modelcontextprotocol/tasks} (2026-12-05). An assistant whose app declares the
 * extension is answered, for a tool that files a job ({@link #TOOLS}: library_research), with a task instead of the job's id; its app then
 * asks {@code tasks/get} until the task is done and hands the result (the report) to the assistant. The task IS the job: nothing of it
 * is kept but a part of its id, made with the secure random source and kept in the job's arguments when the job is filed, and every answer
 * is read from the job's own record. A task's id is the job's id and that part; it opens only for a caller who may read the library (the
 * checks library_job makes) and whose id's part matches, compared in constant time. Every other task id (unknown, wrong part, not this
 * caller's, past its time) is answered alike, so nobody learns of a run that is not theirs.
 *
 * <p>A call is answered with a task only when the task carries everything its answer would say: the job, its state and the cost. An answer
 * that says more to the person at once (the help shown for a question that may be a person asking about harming themselves, a field or
 * material the library suggests, a note) is given at once as before, and so is one whose run waits for a choice when the request's client
 * cannot ask its person; the run is followed with library_job as before.
 *
 * <p>A run's states as a task's: queued and running are {@code working} (the status message the run's own progress line, or its wait for
 * its model, or in line); a run that waits for the person's answer to its question (whether to research a question that reads as a person
 * asking about harming themselves; which of the named choices) is {@code input_required} with that question as an elicitation, to a
 * client that declared it can ask its person, and {@code working} saying what it waits for to one that did not; a run stopped by its cap
 * is {@code working}, its status the cap's sentence; done is {@code completed} with the report; failed is {@code completed} with
 * {@code isError} and the run's own sentence of why (a tool's error is a result, never the task's {@code failed}); stopped is
 * {@code cancelled}. A run taken up again after it failed or was stopped stays the task it became then: a task that ended does not change.
 */
public final class RunTasks {
    private RunTasks() { }

    private static final ObjectMapper M = new ObjectMapper();
    private static final SecureRandom RANDOM = new SecureRandom();

    /** The extension's identifier. */
    public static final String EXTENSION = "io.modelcontextprotocol/tasks";
    /** The key of a job's arguments that holds its task's own part. */
    static final String PART = "task";

    /** What a task id that opens nothing is told: one sentence for every reason. */
    public static final String NO_SUCH_TASK = "No task has that id.";

    /** The tools that file a job, and so may be answered with a task: each with what its finished job is as a tool's result. */
    interface Finished { ObjectNode result(LibraryProtocol p, ObjectNode job, ObjectNode patron) throws IOException; }
    static final Map<String, Finished> TOOLS = Map.of("library_research", RunTasks::report);

    /** Whether {@code tool} may be answered with a task. */
    public static boolean files(String tool) { return TOOLS.containsKey(tool); }

    /** A task id that opens nothing: the same answer for every reason. */
    public static final class NoSuchTask extends RuntimeException {
        NoSuchTask() { super(NO_SUCH_TASK); }
    }

    // ---- filing ----

    /** The part a job filed on this thread gets, while a call files it as a task. */
    private static final ThreadLocal<String> FILING = new ThreadLocal<>();

    /** The part this thread files its job with, or null: read by {@link LibraryProtocol#research}. */
    static String filingPart() { return FILING.get(); }

    /** {@code work} filing its job as a task: the job keeps a fresh part, made with the secure random source. */
    public static <T> T filing(Callable<T> work) throws Exception {
        byte[] b = new byte[24];
        RANDOM.nextBytes(b);
        FILING.set(Base64.getUrlEncoder().withoutPadding().encodeToString(b));
        try { return work.call(); } finally { FILING.remove(); }
    }

    /** What an answer that filed a run may say to the person at once and a task cannot carry: the help, a suggestion, a note. */
    static final List<String> SAID_AT_ONCE = List.of("help", "suggestion", "content_suggestion", "note");

    /**
     * The task a call that filed a job is answered with, from the call's own result ({@code job_id}, {@code cost}); {@code asks}: the
     * request's client can ask its person. Null, and the call is answered as before, when the answer says more than a task carries
     * ({@link #SAID_AT_ONCE}, or a choice the client cannot put to its person), when its job holds no part (a run filed before by a call
     * that was no task, which a running run cannot be given safely), and when the run's task has ended (the same ask again, of a run taken
     * up after it failed or was stopped). The status message carries what the call says before a run: its cost, the sentence for the person.
     */
    public static ObjectNode created(LibraryStore store, ObjectNode filed, boolean asks) throws IOException {
        for (String said : SAID_AT_ONCE) if (filed.has(said)) return null;
        if (filed.path("offered_choices").isArray() && !asks) return null;
        String id = filed.path("job_id").asText("");
        ObjectNode job = id.isEmpty() ? null : new Jobs(store, j -> { throw new IllegalStateException("read only"); }).get(id);
        String part = job == null ? "" : job.path("args").path(PART).asText("");
        if (part.isEmpty()) return null;
        ObjectNode seen = task(job, false);
        String status = seen.path("status").asText("working");
        if (!status.equals("working") && !status.equals("input_required")) return null;
        ObjectNode t = M.createObjectNode();
        t.put("resultType", "task");
        t.put("taskId", id + "." + part);
        t.put("status", "working");   // a question the run waits on is put by tasks/get, which carries it: a task's first answer has no place for one
        String cost = filed.path("cost").path("said").asText("");
        String message = seen.path("statusMessage").asText("");
        String kept = Jobs.view(job).path("cost_said").asText("");
        if (!cost.isEmpty() && !kept.isEmpty() && message.endsWith(kept)) message = message.substring(0, message.length() - kept.length()).strip();   // the caller's own sentence instead
        if (!cost.isEmpty()) message = message.isEmpty() ? cost : message + " " + cost;
        if (filed.path("already_filed").asBoolean(false)) message = Pages.t("This ask is already a run: {0}.", id) + " " + message;
        if (!message.isBlank()) t.put("statusMessage", message.strip());
        t.put("createdAt", seen.path("createdAt").asText());
        t.put("lastUpdatedAt", seen.path("lastUpdatedAt").asText());
        t.putNull("ttlMs");   // the run's record is kept with no limit, and the task with it
        if (seen.has("pollIntervalMs")) t.put("pollIntervalMs", seen.path("pollIntervalMs").asInt());
        t.putObject("_meta").put("org.researchzosho/job_id", id);
        return t;
    }

    // ---- the three methods ----

    private static final Pattern TASK_ID = Pattern.compile("(J-\\d{1,12})\\.([A-Za-z0-9_-]{16,64})");

    /** The job a task id opens for this caller: the library's own read check, then the id's part in constant time. Anything else: {@link NoSuchTask}. */
    static ObjectNode open(LibraryProtocol p, String taskId, ObjectNode patron) throws IOException {
        var m = TASK_ID.matcher(taskId == null ? "" : taskId);
        if (!m.matches()) throw new NoSuchTask();
        Patrons.Patron who = Patrons.Patron.from(M.createObjectNode().set("patron", patron));
        try { Patrons.check(p.store(), who, Patrons.Level.read); }
        catch (ProtocolError refused) { throw new NoSuchTask(); }   // not allowed: as unknown. A library that cannot be read at all fails every id alike, as itself
        ObjectNode job;
        try { job = new Jobs(p.store(), j -> { throw new IllegalStateException("read only"); }).get(m.group(1)); }
        catch (IOException | RuntimeException unreadable) { throw new NoSuchTask(); }   // a record that cannot be read: as unknown, which tells nobody it is there
        String part = job == null ? "" : job.path("args").path(PART).asText("");
        if (part.isEmpty() || !MessageDigest.isEqual(part.getBytes(StandardCharsets.US_ASCII), m.group(2).getBytes(StandardCharsets.US_ASCII)) || !Jobs.visibleTo(who, job)) throw new NoSuchTask();
        return job;
    }

    /** tasks/get: the task as the job stands, with its result once it has ended; {@code asks}: the request's client can ask its person (elicitation). */
    public static ObjectNode get(LibraryProtocol p, String taskId, ObjectNode patron, boolean asks) throws IOException {
        ObjectNode job = open(p, taskId, patron);
        ObjectNode t = task(job, asks);
        t.put("taskId", taskId);
        String status = t.path("status").asText();
        if (status.equals("completed")) t.set("result", finished(p, job, patron));
        return t;
    }

    /**
     * tasks/update: the person's answers to the run's question, given to the run as library_job's allow, decline and choose give them, with
     * the checks those make. An answer to a question that is not outstanding is left aside; the acknowledgement is empty.
     */
    public static void update(LibraryProtocol p, String taskId, JsonNode responses, ObjectNode patron) throws IOException {
        ObjectNode job = open(p, taskId, patron);
        String id = job.path("job_id").asText();
        if (!Jobs.OFFERED.equals(job.path("state").asText()) || !responses.isObject()) return;
        JsonNode help = responses.path(HELP_KEY);
        if (help.isObject() && Jobs.helpWaits(job)) {
            String action = help.path("action").asText("");
            Boolean yes = action.equals("accept") ? help.path("content").path("research").isBoolean() ? help.path("content").path("research").asBoolean() : null : action.equals("decline") ? Boolean.FALSE : null;
            if (yes != null) p.job(args(id, yes ? "allow" : "decline", patron));   // a dismissal (cancel) leaves the question waiting, as no answer does
        }
        JsonNode choice = responses.path(CHOICE_KEY);
        if (choice.isObject() && Jobs.choiceWaits(job) && choice.path("action").asText("").equals("accept") && choice.path("content").path("choice").isTextual())
            p.job(args(id, "choose", patron).put("choice", choice.path("content").path("choice").asText()));
    }

    /** tasks/cancel: the run stops as library_job_stop stops it; a run that has ended is acknowledged and left as it is. */
    public static void cancel(LibraryProtocol p, String taskId, ObjectNode patron) throws IOException {
        ObjectNode job = open(p, taskId, patron);
        String st = job.path("state").asText();
        if (!"queued".equals(st) && !"running".equals(st) && !Jobs.OFFERED.equals(st)) return;   // ended, or held at a cap: nothing more to stop by a cancel
        try { p.job(args(job.path("job_id").asText(), "stop", patron)); }
        catch (ProtocolError e) { if (!"invalid_args".equals(e.code)) throw e; }   // it ended between the look and the stop
    }

    private static ObjectNode args(String jobId, String op, ObjectNode patron) {
        ObjectNode a = M.createObjectNode();
        a.put("job_id", jobId);
        a.put("op", op);
        a.set("patron", patron);
        return a;
    }

    // ---- a run as a task ----

    /** The keys of the questions a run asks through a task: once each over the task's life. */
    static final String HELP_KEY = "research-help", CHOICE_KEY = "research-choice";

    /** How often a client should ask, in milliseconds: the run's own poll_after, held between 10 and 30 seconds; none once it has ended. */
    static int pollMs(ObjectNode job) { return Math.max(10_000, Math.min(30_000, Jobs.pollAfter(job) * 1000)); }

    /**
     * The task of a job, without its id and its result: status, status message, times, lifetime and polling. {@code asks}: the client can
     * ask its person, so a question the run waits on is put to it.
     */
    static ObjectNode task(ObjectNode job, boolean asks) {
        ObjectNode t = M.createObjectNode();
        t.put("resultType", "complete");
        String st = job.path("state").asText("");
        // a run taken up again after it failed or was stopped stays the task it became then: a task that ended does not change
        JsonNode ended = null;
        for (JsonNode i : job.path("interruptions")) if (Jobs.RESUME.equals(i.path("why").asText()) && ("failed".equals(i.path("from").asText()) || "stopped".equals(i.path("from").asText()))) { ended = i; break; }
        String status, message;
        if (ended != null) {
            status = "failed".equals(ended.path("from").asText()) ? "completed" : "cancelled";
            message = "failed".equals(ended.path("from").asText()) ? Pages.t("The run failed.") : Pages.t("The run was stopped. What it had read is kept in the library.");
        } else switch (st) {
            case "queued" -> { status = "working"; message = Pages.t("Waiting to start.") + costOf(job); }
            case "running" -> {
                status = "working";
                message = (job.path("model_away").isObject() ? Pages.t("Waiting for its model; it goes on when the model answers.")
                        : job.path("progress").isObject() ? RunProgress.stage(job.path("progress")) + "." : Pages.t("Starting.")) + costOf(job);
            }
            case Jobs.CAPPED -> { status = "working"; message = job.path("waiting").asText("").isEmpty() ? Pages.t("Stopped by its cap; it goes on when it is resumed (library_job op=resume).") : job.path("waiting").asText(); }
            case Jobs.OFFERED -> {
                ObjectNode questions = questions(job);
                if (asks && !questions.isEmpty()) { status = "input_required"; t.set("inputRequests", questions); message = Pages.t("Waiting for your answer.") + costOf(job); }
                else {   // what it waits for and where it is answered, in the run's own words
                    status = "working";
                    String w = Jobs.view(job).path("waiting").asText("");
                    message = w.isEmpty() ? Pages.t("Waiting for an answer.") : Character.toUpperCase(w.charAt(0)) + w.substring(1);
                }
            }
            case "done" -> { status = "completed"; message = null; }
            case "failed" -> { status = "completed"; message = Pages.t("The run failed."); }   // a tool's error is a result: the task completed, its result says why
            case "stopped" -> {
                status = "cancelled";
                if (!job.hasNonNull("started_at")) message = Pages.t("The run was not started.");
                else if (Jobs.takesUp(job) && job.hasNonNull("kept_until")) message = Pages.t("The run was stopped. What it had read is kept in the library, and library_job op=take_up resumes it until {0}.", job.get("kept_until").asText());
                else message = Pages.t("The run was stopped. What it had read is kept in the library.");
            }
            default -> { status = "failed"; message = Pages.t("The run is in a state the task does not know: {0}.", st); }
        }
        t.put("status", status);
        if (message != null && !message.isBlank()) t.put("statusMessage", message);
        if (status.equals("failed")) { ObjectNode e = t.putObject("error"); e.put("code", -32603); e.put("message", message); }   // ours: a record the task cannot read as any of the run's states
        t.put("createdAt", job.path("queued_at").asText(Instant.now().toString()));
        t.put("lastUpdatedAt", lastUpdated(job, ended));
        t.putNull("ttlMs");
        if (status.equals("working") || status.equals("input_required")) t.put("pollIntervalMs", pollMs(job));
        return t;
    }

    /** The cost the person was told before the run, as a sentence after the status while it has not ended; "" when none. */
    private static String costOf(ObjectNode job) {
        String said = Jobs.view(job).path("cost_said").asText("");
        return said.isEmpty() ? "" : " " + said;
    }

    /** When the job last changed as a task sees it: its end, its last progress, its start, its filing. */
    static String lastUpdated(ObjectNode job, JsonNode ended) {
        if (ended != null) return ended.path("ended_at").asText(ended.path("at").asText());
        if (job.hasNonNull("ended_at")) return job.get("ended_at").asText();
        String latest = job.path("queued_at").asText("");
        for (String at : new String[]{job.path("started_at").asText(""), job.path("progress").path("at").asText(""), job.path("resumed_at").asText(""), job.path("capped_at").asText("")})
            if (!at.isEmpty() && (latest.isEmpty() || at.compareTo(latest) > 0)) latest = at;
        return latest;
    }

    /** The questions a run waits on, each as an elicitation of a form: whether to research a question about harming oneself; which of the choices. */
    static ObjectNode questions(ObjectNode job) {
        ObjectNode q = M.createObjectNode();
        if (Jobs.helpWaits(job)) {
            ObjectNode p = q.putObject(HELP_KEY).put("method", "elicitation/create").putObject("params");
            p.put("mode", "form");
            p.put("message", CrisisHelp.text(Chrome.now()) + "\n\n" + Pages.t("This question reads as a person asking about harming themselves, so the library starts no research on it until you say yes. Research it?"));
            ObjectNode s = p.putObject("requestedSchema");
            s.put("type", "object");
            s.putObject("properties").putObject("research").put("type", "boolean").put("title", Pages.t("Research this question"));
            s.putArray("required").add("research");
        }
        if (Jobs.choiceWaits(job)) {
            ObjectNode p = q.putObject(CHOICE_KEY).put("method", "elicitation/create").putObject("params");
            p.put("mode", "form");
            String asked = job.path("offered_question").asText("");
            p.put("message", (asked.isBlank() ? Pages.t("Which of these is meant?") : asked) + " " + Pages.t("The run starts on your answer; with none by {0} it is not started.", job.path("offer_until").asText()));
            ObjectNode s = p.putObject("requestedSchema");
            s.put("type", "object");
            ObjectNode c = s.putObject("properties").putObject("choice");
            c.put("type", "string").put("title", Pages.t("Choice"));
            ArrayNode e = c.putArray("enum");
            for (JsonNode x : job.path("offered_choices")) e.add(x.asText());
            s.putArray("required").add("choice");
        }
        return q;
    }

    /** What a finished job is as a tool's result: the tool's own reader (the report, for a research run), or the run's sentence of why it failed. */
    static ObjectNode finished(LibraryProtocol p, ObjectNode job, ObjectNode patron) throws IOException {
        boolean failed = "failed".equals(job.path("state").asText());
        JsonNode endedFrom = null;
        for (JsonNode i : job.path("interruptions")) if (Jobs.RESUME.equals(i.path("why").asText()) && "failed".equals(i.path("from").asText())) { endedFrom = i; break; }
        if (failed || endedFrom != null) {
            String result = endedFrom != null ? endedFrom.path("result").asText("") : job.path("result").asText("");
            String plain = Jobs.plainReason(result);
            ObjectNode s = M.createObjectNode();
            s.put("job_id", job.path("job_id").asText());
            s.put("state", "failed");
            s.put("said", plain.isEmpty() ? "The run failed: " + result : plain);
            s.put("result", result);
            return toolResult(s, true);
        }
        Finished reader = TOOLS.get("library_research");
        return reader.result(p, job, patron);
    }

    /**
     * The most a result's text holds, in characters of English ({@link #weight} says what a character of another script counts): under what
     * an assistant's app takes of one tool result. Claude's own pages give two limits: about 150,000 characters in its apps on the web and
     * the desktop, 25,000 tokens by default in Claude Code, where tasks run too; this stays under the smaller.
     */
    static int MOST = 75_000;

    /** Room kept in {@link #MOST} for the sentence that says where the rest of a long report is read. */
    static final int ROOM = 400;

    /**
     * How much of {@link #MOST} a text takes. An assistant's app counts tokens, not characters: a character of Japanese, Chinese or Korean
     * is about a token where four of English are, and the other alphabets fall between. So a character of ASCII counts 1, one of another
     * alphabet 2, and any other 4: a report in any of the languages the library writes in stays under what one result carries.
     */
    static int weight(String s) {
        int w = 0;
        for (int i = 0; i < s.length(); i++) { char c = s.charAt(i); w += c < 0x80 ? 1 : c < 0x2E80 ? 2 : 4; }
        return w;
    }

    /**
     * A research run's finished job as library_research would have answered had it been answered at once: its report as library_get gives it
     * to an assistant, with the job's id beside the report's. A report longer than one result carries is given to {@link #MOST} characters,
     * and a sentence says where the rest is read.
     */
    static ObjectNode report(LibraryProtocol p, ObjectNode job, ObjectNode patron) throws IOException {
        String jobId = job.path("job_id").asText();
        String inv = Jobs.investigationOf(job);
        if (inv == null || inv.isEmpty()) {   // ended done with no report (the model declined, a merge): its own sentence
            ObjectNode s = M.createObjectNode();
            s.put("job_id", jobId);
            s.put("state", "done");
            s.put("result", job.path("result").asText(""));
            if (job.path("declined").isObject()) s.set("declined", job.get("declined"));
            return toolResult(s, false);
        }
        int fits = MOST - ROOM, window = fits;
        ObjectNode got = null;
        for (int tries = 0; tries < 4; tries++) {
            ObjectNode a = M.createObjectNode();
            a.put("id", inv);
            a.put("max_chars", window);
            a.set("patron", patron);
            try { got = p.get(a); }
            catch (ProtocolError e) {   // the report is gone from the library since (removed): said, with the ids, as a tool's error
                ObjectNode s = M.createObjectNode();
                s.put("job_id", jobId); s.put("state", "done"); s.put("investigation", inv); s.put("said", e.getMessage());
                return toolResult(s, true);
            }
            int length = weight(M.writeValueAsString(got)) + jobId.length() + 12;
            if (length <= fits || window <= 1_000) break;
            window = Math.max(1_000, (int) ((long) window * fits / length) - 1_000);   // by its share: the text's escapes, the entry's other fields and a script that weighs more take their room too
        }
        // the job's id first, and where the rest is read before the report itself: an app that cuts a long result still shows both
        ObjectNode out = M.createObjectNode();
        out.put("job_id", jobId);
        if (got.path("entry").path("truncated").asBoolean(false)) {   // library_get says it of the entry it gives
            int all = got.path("entry").path("chars").asInt();
            out.put("rest", "This report is longer than one answer carries: here are its first " + window + " of " + all + " characters. The rest is read with library_get, id " + inv + ", offset " + window + ".");
        }
        out.setAll(got);
        return toolResult(out, slim(out), false);
    }

    /** The lists and the text of an entry that {@link #slim} leaves to the result's text. */
    static final List<String> CARRIED_ONCE = List.of("body", "sources", "sections", "claims", "findings", "open_questions");

    /**
     * What a report's result says as data beside its text: the job, the report's id, its title and its size, without the body and its
     * lists. An assistant's app counts a result's text and its structured content together, so a report given in both was carried twice:
     * a report that filled the text's limit made a result of twice that (seen on a real run, 2026-12-05: 74,101 characters of text in a
     * result of 151,040). The text holds all of it.
     */
    static ObjectNode slim(ObjectNode whole) {
        ObjectNode s = whole.deepCopy();
        if (s.path("entry").isObject()) {
            ObjectNode e = (ObjectNode) s.get("entry");
            int sources = e.path("sources").size();
            for (String once : CARRIED_ONCE) e.remove(once);
            e.put("sources_count", sources);
        }
        return s;
    }

    /** A tool's result: the JSON as its text block and as its structured content, complete. */
    static ObjectNode toolResult(ObjectNode content, boolean error) throws IOException { return toolResult(content, content, error); }

    /** A tool's result whose text holds {@code content} and whose structured content is {@code data} (the same, or less of it). */
    static ObjectNode toolResult(ObjectNode content, ObjectNode data, boolean error) throws IOException {
        Untrusted.markersIn(content);
        if (data != content) Untrusted.markersIn(data);
        ObjectNode r = M.createObjectNode();
        r.putArray("content").addObject().put("type", "text").put("text", M.writeValueAsString(content));
        r.set("structuredContent", data);
        r.put("isError", error);
        r.put("resultType", "complete");
        return r;
    }
}
