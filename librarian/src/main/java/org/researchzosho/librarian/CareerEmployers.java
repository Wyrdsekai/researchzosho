package org.researchzosho.librarian;

import org.researchzosho.files.JsonFiles;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.researchzosho.Config;
import org.researchzosho.tools.SearchTally;
import org.researchzosho.tools.WebSearchTool;
import org.researchzosho.drive.ContentJudge;
import org.researchzosho.drive.DriveClient;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * The employers in the field the person decided, in or near their place, found the way the library answers any question: a research run
 * on the configured drive, bounded, its report filed on the shelves with its sources. The organisations the answer names are read out
 * of it by the model and handed to the search as companies to look at, each checked by its hiring page before an opening of its is read.
 * The answer serves again for a month for the same field, role and place. Nothing about any field is in the code.
 *
 * <p>Since 0.8.5 the research is a job of its own ({@link #JOB_KIND}), and a search does not wait for it. It was the long part of a
 * first search (5 to 15 minutes of 12 to 14, one model call of 8.4 minutes) and what it gave the list was weak: in the two measurements
 * of 2026-11-26 it put 332 employers on the lists, 60 with a board the library could read, and of the 80 of their openings shown the
 * measurer read none as fitting and one as near; most of them have no hiring system (local studios, research centres, agencies), and
 * those that have one hire other professions. So a search files the research and goes on; its employers join the list when it ends,
 * after the search's own sources, in the room those leave: at the end of that search when it is still open, else at the next search
 * or the night's watch.
 */
public final class CareerEmployers {
    private CareerEmployers() { }
    private static final ObjectMapper M = new ObjectMapper();

    /** The research's job on the library's runs: the person sees it there, with its progress, beside the search. */
    public static final String JOB_KIND = "career-field";

    /** How long the run may take, in minutes; its turns; how long its answer serves; the most employers taken from it. */
    public static final int MINUTES = Config.getInt("RESEARCHZOSHO_CAREER_EMPLOYERS_MINUTES", 8), TURNS = 12, DAYS = 30, MOST = 40;

    /**
     * The most paid searches the research makes (0.8.4): it made 0 to 10 in each of the twelve career searches measured on 2026-11-26.
     * Past them its searches go to the free engine, as at a paid place's month's limit; and it asks the free engine first.
     */
    public static final int PAID_MOST = 10;

    /**
     * The most one reply of the research may write, in tokens (0.8.5), the cap a research worker's turn has: its report writer once wrote
     * 12,692 tokens in one 8.4-minute turn (half the model's window was its budget) for an answer of which the search reads 12,000
     * characters, at most forty employers.
     */
    public static final int REPLY_MOST = 8_192;

    /** How long the research takes, as the person is told: measured 5 to 15 minutes on a model shared with the search (2026-11-26). */
    public static final String TAKES = "5 to 15 minutes";

    /** An employer the research named: its name as written, its website when given, where it is, and the answer's reason. */
    public record Named(String name, String site, String where, String why) { }

    /**
     * The research as the library runs it: the answer's text for an ask; a test puts a stand-in here. {@code steps}: where the run
     * stands, as a research run says it (its phase, its parts read), for the job's record; null when nothing follows it.
     */
    public interface Research { String answer(LibraryStore store, Researcher.Ask ask, String title, Consumer<ObjectNode> steps, BooleanSupplier stop); }
    static volatile Research RESEARCH = CareerEmployers::research;

    static Path file(LibraryStore store, Career.Seeker s) { return CareerFind.dir(store, s).resolve("employers-research.json"); }

    static String key(String field, String role, String place) { return (field + "|" + role + "|" + place).toLowerCase(Locale.ROOT); }

    static String where(String place) { return place == null || place.isEmpty() ? "" : " near " + place; }

    /** The employers of the month's answer for this field, role and place; null when no answer serves. */
    public static List<Named> fresh(LibraryStore store, Career.Seeker s, String field, String role, String place) throws IOException {
        Path f = file(store, s);
        if (!Files.isRegularFile(f)) return null;
        JsonNode j = JsonFiles.read(M, f);
        if (!j.path("key").asText("").equals(key(field, role, place))) return null;
        try { if (!LocalDate.parse(j.path("at").asText("2000-01-01")).plusDays(DAYS).isAfter(LocalDate.now())) return null; } catch (Exception e) { return null; }
        return read(j.path("named"));
    }

    /**
     * Where a search stands with its field's research: its employers, when the month's answer serves; else the job that researches it,
     * running or waiting its turn, with its id; else nothing. {@code filed}: the job was filed by this search.
     */
    public record Field(String field, String role, String place, List<Named> named, String jobId, String state, boolean filed) {
        public boolean ready() { return named != null; }
    }

    /** The research's job for this person and this field, waiting or running; null when there is none. */
    static ObjectNode active(LibraryStore store, Career.Seeker s, String key) throws IOException {
        for (ObjectNode j : new Jobs(store, x -> { throw new IllegalStateException("read only"); }).active())
            if (j.path("kind").asText("").equals(JOB_KIND) && j.path("args").path("seeker").asText("").equals(s.slug()) && j.path("args").path("key").asText("").equals(key)) return j;
        return null;
    }

    /**
     * The field's research as a search finds it: the month's answer, or its job; with {@code file}, a search a person asked for files the
     * job when there is none, and goes on without it. The log says which.
     */
    public static Field ask(LibraryStore store, Career.Seeker s, String field, String role, String place, String patronDid, boolean file) throws IOException {
        List<Named> named = fresh(store, s, field, role, place);
        if (named != null) return new Field(field, role, place, named, "", "", false);
        String key = key(field, role, place);
        ObjectNode j = active(store, s, key);
        if (j != null) return new Field(field, role, place, null, j.path("job_id").asText(""), j.path("state").asText(""), false);
        if (!file) return new Field(field, role, place, null, "", "", false);
        ObjectNode args = M.createObjectNode().put("seeker", s.slug()).put("field", field).put("role", role).put("place", place).put("key", key);   // named on the runs page in the person's language (Pages.runName)
        String id = new Jobs(store, x -> { throw new IllegalStateException("filed only"); }).submit(JOB_KIND, patronDid == null || patronDid.isBlank() ? "person" : patronDid, args);
        Career.log(store, s, "The research of the employers in the field of " + field + where(place) + " is filed as " + id + ", a run of its own (" + TAKES
                + "): the search does not wait for it, and its employers join your list when it ends.");
        return new Field(field, role, place, null, id, "queued", true);
    }

    /**
     * The research's job, as the library's runs run it, or a terminal after a search made there: the research, its employers kept for
     * a month, and then those employers join the person's list and their openings are read; when a search of the person's is running,
     * after it ends (that search takes in at its end what it can). A sentence for the person. A research that could not be made fails
     * the job, and the next search files it again.
     */
    public static String runJob(LibraryStore store, ObjectNode job, Consumer<ObjectNode> progress, BooleanSupplier stop) throws IOException {
        JsonNode a = job.path("args");
        Career.Seeker s = Career.seeker(store, a.path("seeker").asText(""));
        if (s == null) throw new IllegalArgumentException("The person this research was for is no longer in the library.");
        CareerFind.Progress p = sentence -> progress.accept(M.createObjectNode().put("phase", sentence).put("at", Instant.now().toString()));
        String field = a.path("field").asText(""), role = a.path("role").asText(""), place = a.path("place").asText("");
        List<Named> named = researched(store, s, field, role, place, p, progress, stop);   // the research run's own progress on the job's record, as a research run's
        if (stop.getAsBoolean()) return "The research of the employers in the field of " + field + where(place) + " was stopped.";
        if (fresh(store, s, field, role, place) == null) throw new IllegalStateException("The library could not research the employers in the field of " + field + where(place) + " this time; the next search files it again.");
        if (named.isEmpty()) return "The research of the employers in the field of " + field + where(place) + " named no employer.";
        long until = System.currentTimeMillis() + SEARCH_WAIT_MS;   // a search of theirs still running takes the employers in at its end; this waits for it, then joins those it did not
        while (searchRunning(store, s) && System.currentTimeMillis() < until && !stop.getAsBoolean()) {
            p.at("Waiting for the search that is running to end, to put the research's employers on the list after it");
            try { Thread.sleep(WAIT_STEP_MS); } catch (InterruptedException e) { Thread.currentThread().interrupt(); break; }
        }
        return CareerFind.joinField(store, s, named, field, p, stop);
    }

    /** How long the research's job waits for a running search of the person's to end before it puts its employers on the list itself; and how often it looks. A test shortens them. */
    static volatile long SEARCH_WAIT_MS = 60 * 60_000L, WAIT_STEP_MS = 10_000L;

    /** Whether a search of this person (or more of its readings) is running on the library's runs. */
    static boolean searchRunning(LibraryStore store, Career.Seeker s) throws IOException {
        for (ObjectNode j : new Jobs(store, x -> { throw new IllegalStateException("read only"); }).active())
            if (j.path("kind").asText("").startsWith("career-") && !j.path("kind").asText("").equals(JOB_KIND) && j.path("args").path("seeker").asText("").equals(s.slug()) && j.path("state").asText("").equals("running")) return true;
        return false;
    }

    /** The research's job of this person that waits to start, its id; "" when none waits. */
    public static String waiting(LibraryStore store, Career.Seeker s) throws IOException {
        for (ObjectNode j : new Jobs(store, x -> { throw new IllegalStateException("read only"); }).active())
            if (j.path("kind").asText("").equals(JOB_KIND) && j.path("args").path("seeker").asText("").equals(s.slug()) && j.path("state").asText("").equals("queued")) return j.path("job_id").asText("");
        return "";
    }

    /**
     * The research's job run here, in this process, when no service runs the library's jobs (the terminal, after a search made there). Its
     * sentence; "" when the job was not waiting. The terminal shows the run's stages; the model client's notes on each request ("drive →
     * 13 msgs, 58215 req-chars …") are for the service's log, which keeps them when the service runs the job, so here they are turned
     * down to warnings, as the chat turns them down (0.8.5).
     */
    public static String runHere(LibraryStore store, String jobId, CareerFind.Progress progress) throws IOException {
        if (!DriveClient.service) try { Logs.warnOnly(DriveClient.class.getPackageName()); } catch (Throwable notLogback) { /* another log: as it is */ }
        String said = new Jobs(store, x -> { throw new IllegalStateException("run here"); }).runHere(jobId, j -> {
            String[] shown = {""};   // each new stage printed once: the research run says where it stands every 20 seconds
            try { return runJob(store, j, ph -> { String st = RunProgress.stage(ph); if (!st.isEmpty() && !st.equals(shown[0])) { shown[0] = st; progress.at(st); } }, () -> false); } catch (IOException e) { throw new UncheckedIOException(e); }
        });
        return said == null ? "" : said;
    }

    /** The employers for the field, role and place: the month's answer when there is one, else researched now, here. For a caller that waits for it. */
    public static List<Named> find(LibraryStore store, Career.Seeker s, String field, String role, String place, CareerFind.Progress progress, BooleanSupplier stop) throws IOException {
        List<Named> kept = fresh(store, s, field, role, place);
        return kept != null ? kept : researched(store, s, field, role, place, progress, stop);
    }

    /** The research made now: the run, the names read out of its answer, kept a month; the log says what was named. */
    static List<Named> researched(LibraryStore store, Career.Seeker s, String field, String role, String place, CareerFind.Progress progress, BooleanSupplier stop) throws IOException {
        return researched(store, s, field, role, place, progress, null, stop);
    }

    /** The sentence the research starts with, in the terminal and on the job's record; the Career page's notice says it in its own words. */
    static String startSaid(String field, String place) { return "Researching the employers in the field of " + field + where(place) + ", " + TAKES + ", as a run of its own"; }

    /** The research made now, {@code steps} taking the research run's own progress (null: none). */
    static List<Named> researched(LibraryStore store, Career.Seeker s, String field, String role, String place, CareerFind.Progress progress, Consumer<ObjectNode> steps, BooleanSupplier stop) throws IOException {
        Path f = file(store, s);
        String where = where(place);
        progress.at(startSaid(field, place));
        Researcher.Ask ask = new Researcher.Ask(question(field, role, place), "broad", TURNS, subQuestions(field, role, place), "web", List.of(), MINUTES, List.of(), List.of());
        String answer;
        try {   // within its own most of paid searches, the free engine first, on its own threads too
            answer = SearchTally.during(SearchTally.within("this research of the employers in the field", PAID_MOST),
                    () -> WebSearchTool.freeFirst(() -> RESEARCH.answer(store, ask, "Employers in the field of " + field + where, steps, stop)));
        }
        catch (RuntimeException e) {
            if (stop.getAsBoolean()) return List.of();   // stopped, or parked for its model: the job says so, the person's log does not take it for a failure
            Career.log(store, s, "The library could not research the employers in your field this time: " + e.getMessage()); return List.of();
        }
        List<Named> named = answer == null || answer.isBlank() ? List.of() : extract(answer, field, place);
        ObjectNode o = M.createObjectNode().put("key", key(field, role, place)).put("field", field).put("role", role).put("place", place).put("at", LocalDate.now().toString());
        ArrayNode a = o.putArray("named");
        for (Named n : named) a.addObject().put("name", n.name()).put("site", n.site()).put("where", n.where()).put("why", n.why());
        Files.createDirectories(f.getParent());
        JsonFiles.write(M.writerWithDefaultPrettyPrinter(), f, o);
        if (named.isEmpty()) Career.log(store, s, "The library's research named no employer in the field of " + field + where + ". Name the ones you know with career company and a name, and the search keeps them first.");
        else {
            List<String> names = new ArrayList<>(); for (Named n : named) names.add(n.name());
            Career.log(store, s, "Employers in the field of " + field + where + ", by the library's research: " + String.join(", ", names.subList(0, Math.min(names.size(), 20))) + (names.size() > 20 ? " and " + (names.size() - 20) + " more" : "")
                    + ". Each is checked by its hiring page before its openings are read.");
        }
        return named;
    }

    static List<Named> read(JsonNode a) {
        List<Named> out = new ArrayList<>();
        for (JsonNode n : a) out.add(new Named(n.path("name").asText(""), n.path("site").asText(""), n.path("where").asText(""), n.path("why").asText("")));
        return out;
    }

    static String question(String field, String role, String place) {
        return "Which employers in the field of " + field + (place.isEmpty() ? "" : ", in or near " + place) + ", employ people" + (role.isEmpty() ? "" : " as " + role)
                + "? Name the organisations themselves: companies, clinics, non-profits, public bodies, research groups, large and small, the local ones a directory would list as well "
                + "as the known names. For each: where it is, what it does, and whether it employs such people, with a source.";
    }

    static List<String> subQuestions(String field, String role, String place) {
        String where = place.isEmpty() ? "" : " in or near " + place;
        return List.of("Which companies in the field of " + field + " have their headquarters or an office" + where + "?",
                "Which organisations in the field of " + field + where + " have posted openings" + (role.isEmpty() ? "" : " for " + role) + " lately?",
                "Which non-profits, clinics, institutions or public bodies in the field of " + field + where + " employ people" + (role.isEmpty() ? "" : " as " + role) + "?");
    }

    /** The organisations the answer names, read out of it by the model; the answer is the library's own writing, fenced all the same. */
    static List<Named> extract(String answer, String field, String place) {
        ArrayNode msgs = M.createArrayNode();
        msgs.addObject().put("role", "user").put("content",
                "From the library's research answer below, list the organisations it names as employers in the field of " + field + (place.isEmpty() ? "" : " in or near " + place)
                + ": each once, by its own name as the answer writes it, with its website when the answer gives one, where it is, and the answer's reason in a few words. Leave out "
                + "organisations the answer says are elsewhere or are not employers. Answer with a JSON array and nothing else: [{\"name\": \"…\", \"website\": \"…\", \"where\": \"…\", \"why\": \"…\"}]\n\n"
                + Fence.rule("the answer") + "\n" + Fence.wrap("ANSWER", CareerSources.clip(answer, 12_000)));
        String said;
        try { said = Career.DRIVE.get().classify(msgs, 2500); } catch (RuntimeException e) { said = null; }
        List<Named> out = new ArrayList<>();
        for (JsonNode j : Career.parseArray(said)) {
            String name = j.path("name").asText("").strip();
            if (name.isEmpty() || name.length() > 80 || out.stream().anyMatch(x -> CareerSearch.key(x.name()).equals(CareerSearch.key(name)))) continue;
            out.add(new Named(name, j.path("website").asText("").strip(), j.path("where").asText("").strip(), j.path("why").asText("").strip()));
            if (out.size() >= MOST) break;
        }
        return out;
    }

    /**
     * The job's kept work, while the research of a decided field runs as one of the library's jobs (0.8.5): its research keeps its turns
     * there and goes on from them after a restart, a long wait for its model, or a person's taking it up again, and its report is filed once.
     */
    static final ThreadLocal<Checkpoint> KEPT = new ThreadLocal<>();

    /** {@code work} with {@code cp} as the job's kept work. */
    static <T> T keptIn(Checkpoint cp, Supplier<T> work) {
        Checkpoint had = KEPT.get();
        KEPT.set(cp);
        try { return work.get(); } finally { if (had == null) KEPT.remove(); else KEPT.set(had); }
    }

    /** The run as the library runs every research question: on the configured drive, both seats watched, the pages it fetches checked by its model, the report filed on the shelves. */
    static String research(LibraryStore store, Researcher.Ask ask, String title, Consumer<ObjectNode> steps, BooleanSupplier stop) {
        Checkpoint cp = KEPT.get();
        if (cp != null && cp.get("answer") != null) return cp.get("answer").asText();   // filed before the job was interrupted: not filed twice
        String drive = Config.get("RESEARCHZOSHO_DRIVE", "http://localhost:8200"), model = Config.get("RESEARCHZOSHO_MODEL", "local-model");
        Researcher.Drive workers = Researcher.watched(drive, model, "workers", null), judge = Researcher.watchedJudge(drive, model, null);
        Researcher r = new Researcher(workers, judge, Researcher.webTools(), line -> Crews.log(store, "research", line, 0), store).onDrive(drive).replyMost(REPLY_MOST);
        r.contentJudge(ContentJudge.pages(drive, model));
        r.title(title);
        r.stopWhen(stop);
        if (steps != null) r.onProgress(steps);
        if (cp != null) r.checkpoint(cp);
        try {
            Researcher.Filed filed = Researcher.file(store, r, ask, "patron:career", "", "asked");
            String answer = filed.result() == null ? "" : filed.result().answer();
            if (cp != null) cp.put("answer", M.getNodeFactory().textNode(answer));
            return answer;
        } catch (IOException e) { throw new RuntimeException(e.getMessage(), e); }
    }
}
