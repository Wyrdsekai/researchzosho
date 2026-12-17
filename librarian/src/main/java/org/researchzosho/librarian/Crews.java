package org.researchzosho.librarian;

import org.researchzosho.tools.Outbound;
import org.researchzosho.drive.Gated;

import static org.researchzosho.librarian.Researcher.forExplorer;

import org.researchzosho.tools.PodcastIndexLocal;
import org.researchzosho.tools.Podcasts;
import org.researchzosho.tools.Recalls;
import org.researchzosho.librarian.Researcher.CannotCheck;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.researchzosho.Stopping;
import com.fasterxml.jackson.databind.node.ArrayNode;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.LinkedHashMap;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpConnectTimeoutException;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.time.LocalDate;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.function.Supplier;
import org.researchzosho.Config;
import org.researchzosho.drive.ContentJudge;
import org.researchzosho.drive.DriveClient;
import org.researchzosho.drive.Judge;
import org.researchzosho.librarian.dna.Dna;
import org.researchzosho.librarian.dna.Labels;
import org.researchzosho.librarian.dna.PodcastDna;
import org.researchzosho.librarian.dna.Pool;
import org.researchzosho.librarian.dna.RecordFill;
import org.researchzosho.librarian.dna.ShelfDna;
import org.researchzosho.drive.anthropic.Anthropic;
import org.researchzosho.drive.openai.OpenAI;
import org.researchzosho.drive.aws.Bedrock;
import org.slf4j.LoggerFactory;
import org.researchzosho.drive.Declined;
/**
 * The background crews — what librarians do when the desk is closed. Owned by the daemon
 * (the operator, 2026-09-03: "daemon owns the crews — a lot of the asks may need overnight runs"),
 * run nightly at a set hour or on demand, one step after another, each logged to
 * {@code catalog/crews.log} with its outcome and duration. A step that fails is logged and
 * the next step still runs: a dead drive must not stop the serials check.
 *
 * <p>Steps, in order: serials (living shelves, overdue reviews) · review-hash migration ·
 * explorer (the demand loop: research the open [demand]/[gap] questions, a few per night) ·
 * review (the librarian's pass over draft investigations — extractions from auto-promoting
 * source tiers become findings; syntheses stay drafts for the person; added after the first
 * overnight ask landed as an investigation with no findings, 2026-09-03) · inventory (shelf
 * reading: a few accepted findings re-read against their own captured sources) · abstracts (shelf
 * articles whose findings changed — the shelf hash decides) · enrichment (generated contexts
 * for raw chunks that have none) · heat (fold usage into the ranking table) · [weekly: duplicates
 * report · orphans report] · refresh (incremental re-index of what changed; a FULL rebuild on the
 * 1st of the month, re-embedding everything) · backup (a dated zip, a week kept). The model steps
 * need a drive and are skipped, logged, when none answers. Three cadences after kiroku-memory.
 */
public final class Crews {

    private Crews() { }

    public record Step(String name, String outcome, long ms) { }

    /** What a step a cap or the provider's credit stopped begins with, in its outcome. */
    /** A step a refusal stopped (0.8.5): "not done (cap): …", its kind ({@link Gated.Refused#kind}) and its sentence. */
    static final String NOT_DONE = "not done (";

    /** What a step a refusal stopped writes as its outcome: the kind of the no, then its sentence. */
    static String notDone(Gated.Refused r) { return NOT_DONE + r.kind + "): " + r.getMessage(); }

    /** The night's word on a cap that stopped part of it (0.8.5): kept beside the crews log until a night completes. */
    static Path cappedFile(LibraryStore store) { return store.root().resolve("catalog").resolve("crews-capped.json"); }

    static final String NIGHT_CAPPED = "The nightly work of {0} was not all done: {1} stopped at a cap. {2}";
    static final String NIGHT_CREDIT = "The nightly work of {0} was not all done: {1} stopped because the model's provider has no credit left. {2}";
    static final String NIGHT_STORE = "The nightly work of {0} was not all done: {1} stopped because the library could not check its spending caps. {2}";
    static final String NIGHT_WAITED = "The nightly work of {0} was not all done: {1} waited for room under a cap and was not made. {2}";
    static final String NIGHT_GATE = "The nightly work of {0} was not all done: the service refused {1}. {2}";
    static final String NIGHT_OTHER = "The nightly work of {0} was not all done: {1} was not done. {2}";

    /** The night's sentence for one kind of no. */
    static String nightSaid(String kind, String day, String steps, String said) {
        return (switch (kind) {
            case Gated.Refused.CAP -> Pages.t(NIGHT_CAPPED, day, steps, said);
            case Gated.Refused.CREDIT -> Pages.t(NIGHT_CREDIT, day, steps, said);
            case Gated.Refused.STORE -> Pages.t(NIGHT_STORE, day, steps, said);
            case Gated.Refused.WAITED -> Pages.t(NIGHT_WAITED, day, steps, said);
            case Gated.Refused.GATE -> Pages.t(NIGHT_GATE, day, steps, said);
            default -> Pages.t(NIGHT_OTHER, day, steps, said);
        }).strip();
    }

    /**
     * The night's steps as they ended: when a refusal stopped any (a cap, the provider's credit, the caps' store, a wait for room, the
     * service), which, by the kind of no, with the first one's sentence, kept for {@code status} and the Runs page; when the night ran to
     * its end with none stopped, what an earlier night left is gone. A night that was itself stopped before its end leaves the word as it was.
     */
    static void nightEnded(LibraryStore store, List<Step> steps, boolean wholeNight) {
        Map<String, List<String>> names = new LinkedHashMap<>();
        Map<String, String> said = new LinkedHashMap<>();
        for (Step s : steps) {
            String o = s.outcome();
            if (!o.startsWith(NOT_DONE) || o.indexOf("): ") < 0) continue;
            String kind = o.substring(NOT_DONE.length(), o.indexOf("): "));
            names.computeIfAbsent(kind, k -> new ArrayList<>()).add(s.name());
            said.putIfAbsent(kind, o.substring(o.indexOf("): ") + 3));
        }
        try {
            Path f = cappedFile(store);
            if (!names.isEmpty()) {
                ObjectNode o = new ObjectMapper().createObjectNode().put("day", LocalDate.now().toString());
                ArrayNode parts = o.putArray("parts");
                for (Map.Entry<String, List<String>> e : names.entrySet()) parts.addObject().put("kind", e.getKey()).put("steps", String.join(", ", e.getValue())).put("said", said.get(e.getKey()));
                Files.writeString(f, o.toString(), StandardCharsets.UTF_8);
            } else if (wholeNight) Files.deleteIfExists(f);
        } catch (IOException | RuntimeException e) { /* a word for the person, never a reason to fail the night */ }
    }

    /** The sentences a person reads of a night a refusal stopped part of, one for each kind of no, in their language; "" when the last night ran whole. */
    static String cappedSaid(LibraryStore store) {
        try {
            Path f = cappedFile(store);
            if (!Files.isRegularFile(f)) return "";
            JsonNode o = new ObjectMapper().readTree(Files.readString(f, StandardCharsets.UTF_8));
            String day = Chrome.now().day(o.path("day").asText(""));
            List<String> out = new ArrayList<>();
            for (JsonNode p : o.path("parts")) out.add(nightSaid(p.path("kind").asText(""), day, p.path("steps").asText(""), p.path("said").asText("")));
            return String.join(" ", out);
        } catch (IOException | RuntimeException e) { return ""; }
    }

    /** How the explorer researches one open question, or a bundle of related ones: returns the investigation id, or null when refused. */
    public interface Researcher {
        String research(String question, String writer) throws Exception;
        /** A bundle: one run whose workers take {@code subQuestions} (the head question first); by default the head alone. */
        default String research(String question, List<String> subQuestions, String writer) throws Exception { return research(question, writer); }
        /** The same as a run of {@code field}, the field whose open questions these are ({@link Fields#ofLine}); "" for ordinary questions. */
        default String research(String question, List<String> subQuestions, String writer, String field) throws Exception { return research(question, subQuestions, writer); }
    }

    /** The real one: the library's own runner on the drive, submitted through the acquisitions gate. */
    public static Researcher driveResearcher(LibraryStore store, String driveUrl, String model, int maxTurns) {
        return new Researcher() {
            @Override public String research(String question, String writer) throws Exception { return research(question, List.of(), writer); }
            @Override public String research(String question, List<String> subQuestions, String writer) throws Exception { return research(question, subQuestions, writer, ""); }
            @Override public String research(String question, List<String> subQuestions, String writer, String field) throws Exception {
                return forExplorer(store, driveUrl, model, question, subQuestions, maxTurns, explorerMinutes(), field, writer, line -> log(store, "explorer", line, 0));
            }
        };
    }

    /** Open questions (bundles) researched per night, read when the run starts so a change applies tonight; 0 turns the explorer off. */
    public static int explorerPerNight() { return Config.getInt("RESEARCHZOSHO_EXPLORER_PER_NIGHT", 2); }
    /** A one-night override: {@code explorer.tonight} in the config file, used once and cleared. 0 = none. */
    public static int explorerTonight() { return Config.getInt("explorer.tonight", 0); }
    /** What the next run will take: the override when set, else the standing number. */
    public static int explorerBudget() { int t = explorerTonight(); return t > 0 ? t : explorerPerNight(); }
    static void clearTonight() { try { if (explorerTonight() > 0) Config.set("explorer.tonight", "0"); } catch (Exception ignored) { } }
    static final int EXPLORER_PER_NIGHT = explorerPerNight();
    static final int EXPLORER_TURNS = Config.getInt("RESEARCHZOSHO_EXPLORER_TURNS", 30);
    /** A wall-clock ceiling per explorer run in minutes; 0 = none. */
    public static int explorerMinutes() { return Config.getInt("RESEARCHZOSHO_EXPLORER_MINUTES", 0); }
    /** The most questions one bundle carries: the head and up to this many related ones (the runner takes 8 sub-questions). */
    static final int BUNDLE_MAX = 8;

    /** Run every crew once, now. Returns what each step did. */
    public static List<Step> runAll(LibraryStore store, String driveUrl, String model) {
        return runAll(store, driveUrl, model, driveResearcher(store, driveUrl, model, EXPLORER_TURNS), explorerBudget());
    }

    /** As above, with {@code stop} read by the long steps: a stopped crews job ends at its next chunk, not its next night. */
    public static List<Step> runAll(LibraryStore store, String driveUrl, String model, BooleanSupplier stop) {
        STOP.set(stop);
        try { return runAll(store, driveUrl, model); } finally { STOP.remove(); }
    }
    private static final ThreadLocal<BooleanSupplier> STOP = new ThreadLocal<>();
    static BooleanSupplier stop() { BooleanSupplier s = STOP.get(); return s == null ? () -> false : s; }

    /**
     * As above, keeping each task's outcome in {@code cp} the moment it ends ({@link Checkpoint}): a crews job a restart interrupted goes
     * on from the task it was on, and the tasks done before are not done again. The task in flight starts again; most of the tasks pick up
     * by themselves where they were, since each works only on what is not done yet. The explorer's research run in flight starts over.
     */
    public static List<Step> runAll(LibraryStore store, String driveUrl, String model, BooleanSupplier stop, Checkpoint cp) {
        return keeping(stop, cp, () -> runAll(store, driveUrl, model));
    }

    /** {@code run} with each task's outcome kept in {@code cp} and {@code stop} read by the long tasks. */
    static List<Step> keeping(BooleanSupplier stop, Checkpoint cp, Supplier<List<Step>> run) {
        STOP.set(stop); KEPT.set(cp == null ? Checkpoint.NONE : cp); DONE.set(new int[1]);
        try { return run.get(); } finally { STOP.remove(); KEPT.remove(); DONE.remove(); }
    }
    private static final ThreadLocal<Checkpoint> KEPT = new ThreadLocal<>();
    private static final ThreadLocal<int[]> DONE = new ThreadLocal<>();
    private static Checkpoint kept() { Checkpoint c = KEPT.get(); return c == null ? Checkpoint.NONE : c; }

    /** Which extra cadences tonight carries: weekly on {@code RESEARCHZOSHO_CREWS_WEEKLY_DAY} (7 = Sunday), monthly on day 1. */
    public record Cadence(boolean weekly, boolean monthly) {
        public static Cadence tonight(LocalDate d) {
            int weeklyDay = Config.getInt("RESEARCHZOSHO_CREWS_WEEKLY_DAY", 7);
            return new Cadence(d.getDayOfWeek().getValue() == weeklyDay, d.getDayOfMonth() == 1);
        }
    }

    public static List<Step> runAll(LibraryStore store, String driveUrl, String model, Researcher researcher, int explorePerNight) {
        return runAll(store, driveUrl, model, researcher, explorePerNight, keptCadence(Cadence.tonight(LocalDate.now())));
    }

    /** The night's cadences as they were when the job began: a job that resumes after midnight keeps the night it was. */
    static Cadence keptCadence(Cadence tonight) {
        Checkpoint cp = kept();
        JsonNode k = cp.get("cadence");
        if (k != null && k.isObject()) return new Cadence(k.path("weekly").asBoolean(false), k.path("monthly").asBoolean(false));
        cp.put("cadence", new ObjectMapper().createObjectNode().put("weekly", tonight.weekly()).put("monthly", tonight.monthly()));
        return tonight;
    }

    public static List<Step> runAll(LibraryStore store, String driveUrl, String model, Researcher researcher, int explorePerNight, Cadence cadence) {
        List<Step> steps = new ArrayList<>();
        boolean drive = driveAnswers(driveUrl);
        steps.add(step(store, "collections", () -> Corpus.rescan(store)));
        steps.add(step(store, "serials", () -> { Serials.check(store); return "checked"; }));
        steps.add(step(store, "podcasts", () -> Podcasts.transcribeFollowed(store)));
        steps.add(step(store, "recalls", () -> Recalls.nightly(store)));
        steps.add(step(store, "shelf", () -> ShelfAuthors.nightly(120_000)));   // the catalogues of the authors rated well, two minutes a night
        steps.add(step(store, "podcast index", () -> PodcastIndexLocal.refreshDue() ? PodcastIndexLocal.download(null) : (PodcastIndexLocal.present() ? "the file is this week's" : "no file on this machine")));
        steps.add(step(store, "preprints", () -> {
            var o = Preprints.check(store, Preprints.live(), Preprints.PER_NIGHT, LocalDate.now());
            return o.checked() + " checked, " + o.revised() + " revised" + (o.notes().isEmpty() ? "" : " (" + String.join("; ", o.notes()) + ")");
        }));
        steps.add(step(store, "retractions", () -> {
            var o = Retractions.check(store, Retractions.live(), Retractions.PER_NIGHT, LocalDate.now());
            return o.checked() + " DOI(s) checked, " + o.retracted() + " retracted, " + o.concerns() + " concern(s)" + (o.notes().isEmpty() ? "" : " (" + String.join("; ", o.notes()) + ")");
        }));
        steps.add(step(store, "migrate-review-hashes", () -> store.migrateReviewHashes() + " carried"));
        steps.add(step(store, "career", () -> CareerWatch.nightly(store, drive, stop())));
        if (drive) steps.add(step(store, "career cards", () -> CareerCompany.nightly(store)));   // the company cards due: bounded research runs, filed to run after the housekeeping   // the companies of each person who watches, read again; the new openings that pass read by the model when it answers
        if (drive) {
            // the pages the person gave that were saved before a model could check them: checked now, and removed when the check finds them
            steps.add(step(store, "page-checks", () -> {
                var o = UncheckedPages.recheck(store, ContentJudge.pages(driveUrl, model), 500);
                return o.checked() + " saved page(s) checked, " + o.removed().size() + " removed, " + o.waiting() + " still waiting" + (o.sentence().isEmpty() ? "" : ". " + o.sentence());
            }));
            steps.add(step(store, "dna", () -> ShelfDna.nightly(driveUrl, model, stop())));   // the shelf's books read for their DNA, the person's picks first, within the setting's minutes
            steps.add(step(store, "dna podcasts", () -> PodcastDna.nightly(store, Config.getInt(ShelfDna.MINUTES_KEY, ShelfDna.MINUTES) * 15_000L, ShelfDna.named(Labels.drive(new DriveClient(driveUrl, model)), model), stop())));   // the transcripts held, a quarter of the minutes
            steps.add(step(store, "explorer", () -> explore(store, researcher, explorePerNight)));
            steps.add(step(store, "suggestions", () -> {   // the shelves' events as suggestions, each classed now/next/hold by the typed judge
                int before = Suggestions.all(store).size();
                List<Suggestions.Entry> open = Suggestions.refresh(store, new Judge(new DriveClient(driveUrl, model)));
                long now = open.stream().filter(e -> e.klass().equals("now")).count();
                return (Suggestions.all(store).size() - before) + " new, " + open.size() + " open, " + now + " for now";
            }));
            steps.add(step(store, "review", () -> reviewDrafts(store, new LibrarianReview(store, new LibrarianIndex(store),
                    LibrarianReview.driveJudge(new DriveClient(driveUrl, model)), "librarian:" + model).searcher(LibrarianReview.liveSearcher()))));
            steps.add(step(store, "catalog", () -> {
                var o = Cataloger.run(store, Cataloger.driveJudge(new DriveClient(driveUrl, model)), false, null, Cataloger.PER_NIGHT);
                return o.grounded() + " claim(s) filed under subjects, " + o.proposals() + " new subject(s) proposed" + (o.problems().isEmpty() ? "" : "; " + o.problems().size() + " problem(s)");
            }));
            steps.add(step(store, "triples", () -> {
                var o = Triples.fill(store, Triples.driveExtractor(new DriveClient(driveUrl, model)), Triples.PER_NIGHT);
                return o.asked() + " asked, " + o.filled() + " filled";
            }));
            steps.add(step(store, "concepts", () -> {
                var o = Concepts.fill(store, Concepts.driveExtractor(new DriveClient(driveUrl, model)), Concepts.PER_NIGHT);
                return o.asked() + " asked, " + o.filled() + " filled";
            }));
            steps.add(step(store, "inventory", () -> {
                var checks = Inventory.run(store, Inventory.driveChecker(new DriveClient(driveUrl, model)), Inventory.PER_NIGHT);
                StringBuilder sb = new StringBuilder(checks.size() + " checked:");
                for (var c : checks) sb.append(' ').append(c.id()).append('=').append(c.verdict());
                return sb.toString();
            }));
            steps.add(step(store, "abstracts", () -> {
                var o = Abstracts.run(store, Abstracts.driveWriter(new DriveClient(driveUrl, model)), List.of());
                return o.written() + " written, " + o.unchanged() + " unchanged" + (o.problems().isEmpty() ? "" : "; problems: " + String.join(" | ", o.problems()));
            }));
            steps.add(step(store, "enrich", () -> {
                var o = Enrichment.run(store, Enrichment.driveContextualizer(new DriveClient(driveUrl, model)), Enrichment.PER_NIGHT, stop());
                return o.chunksGenerated() + " context(s) across " + o.files() + " file(s) (up to " + Enrichment.PER_NIGHT + " a night)" + (o.problems().stream().anyMatch(x -> x.startsWith("stopped")) ? "; stopped" : "");
            }));
        } else {
            String why = "skipped — no drive answers at " + (driveUrl == null ? "(unset)" : driveUrl);
            for (String name : new String[]{"page-checks", "dna", "dna podcasts", "explorer", "review", "catalog", "triples", "inventory", "abstracts", "enrich"}) {
                steps.add(new Step(name, why, 0));
                log(store, name, why, 0);
            }
        }
        steps.add(step(store, "dna records", () -> Shelf.path() == null ? "no Calibre library is set" : RecordFill.nightly(120_000, stop())));   // the catalogue's record for the shelf's documents, the labelled first, two minutes a night, keyless
        steps.add(step(store, "dna pack", () -> Pool.nightly(Dna.BOOK) + "; " + Pool.nightly(Dna.PODCAST)));   // with sharing on, the weekly pack to the outbox
        steps.add(step(store, "graph", () -> Graph.propose(store)));
        if (drive) steps.add(step(store, "bridges", () -> Bridges.nightly(store, driveUrl, model)));
        steps.add(step(store, "vault", () -> Vault.refresh(store)));
        steps.add(step(store, "heat", () -> Heat.fold(store, Heat.DAYS) + " entr(ies) with uses in the last " + Heat.DAYS + " days"));
        if (cadence.weekly()) {
            steps.add(step(store, "keys", () -> Pages.keysChecked(OutsideServices.check(store))));   // every key asked whether it is accepted; a refused one is said on the Keep page until the next check
            steps.add(step(store, "duplicates", () -> Reports.duplicates(store)));
            steps.add(step(store, "orphans", () -> Reports.orphans(store)));
        }
        steps.add(step(store, cadence.monthly() ? "rebuild" : "refresh", () -> {
            String blocker = LibrarianIndex.rebuildBlocker(Embeddings.configured());
            if (blocker != null) return "skipped — " + blocker;
            LibrarianIndex idx = new LibrarianIndex(store);
            // monthly: everything re-embedded; nightly: only what changed since the last stamp
            int n = cadence.monthly() ? idx.rebuild() : idx.refresh();
            store.regenerateIndex();
            return n + (cadence.monthly() ? " entries indexed (full, monthly)" : idx.said().contains("indexed again") ? " entries indexed (full). " + idx.said() : " changed entr(ies) re-indexed (incremental)" + (idx.said().isEmpty() ? "" : ". " + idx.said()));
        }));
        // the vectors of the reports' questions and sections that wait: at most an hour a night, newest report first, waking the search model
        steps.add(step(store, "search by meaning", () -> IndexUpkeep.night(store)));
        steps.add(step(store, "backup", () -> "wrote " + Backup.run(store, Backup.dir(store), Backup.KEEP) + " (keeping " + Backup.KEEP + ")"));
        return steps;
    }

    /**
     * The explorer: research the oldest open [demand]/[gap] questions, at most {@code perNight},
     * and mark each explored with what it produced. Today's gap is tomorrow's shelf.
     */
    /** A bundle: the head question and the related open questions that ride along in the same run. */
    public record Bundle(Frontier.Line head, List<Frontier.Line> more, String field) {
        public Bundle(Frontier.Line head, List<Frontier.Line> more) { this(head, more, ""); }
        public List<Frontier.Line> all() { List<Frontier.Line> l = new ArrayList<>(); l.add(head); l.addAll(more); return l; }
        /** The run's question: the head, without the note a report appended. */
        public String question() { return Frontier.strip(head.text()); }
        public List<String> subQuestions() { List<String> s = new ArrayList<>(); for (Frontier.Line l : all()) s.add(Frontier.strip(l.text())); return s; }
    }

    /**
     * The explorer's plan for {@code perNight} runs: the queue in file order, each head gathering the related questions
     * behind it (the same report left them open, or their terms overlap), up to {@link #BUNDLE_MAX} in a run. Bundled
     * questions leave the queue with their head, so one run answers several instead of each getting a thin one.
     */
    public static List<Bundle> plan(List<Frontier.Line> open, int perNight) { return plan(open, perNight, l -> ""); }

    /** As above; {@code fieldOf} tells each question's field, and a bundle holds the questions of one field only. */
    public static List<Bundle> plan(List<Frontier.Line> open, int perNight, Function<Frontier.Line, String> fieldOf) {
        List<Bundle> out = new ArrayList<>();
        List<Frontier.Line> left = new ArrayList<>(open);
        while (!left.isEmpty() && out.size() < perNight) {
            Frontier.Line head = left.remove(0);
            String field = fieldOf.apply(head);
            List<Frontier.Line> more = new ArrayList<>();
            for (var it = left.iterator(); it.hasNext() && more.size() < BUNDLE_MAX - 1; ) {
                Frontier.Line l = it.next();
                if (Frontier.related(head, l) && fieldOf.apply(l).equals(field)) { more.add(l); it.remove(); }
            }
            out.add(new Bundle(head, more, field));
        }
        return out;
    }

    static String explore(LibraryStore store, Researcher researcher, int perNight) throws Exception {
        try {
            if (perNight <= 0) return "off (RESEARCHZOSHO_EXPLORER_PER_NIGHT=0)";
            List<Frontier.Line> open = new ArrayList<>();
            HeldBack.Reader reader = HeldBack.ordinary(store);   // the nightly research lets nothing in: a question a held report left is not its to take (HeldBack)
            for (Frontier.Line l : Frontier.read(store)) if (l.researchable() && reader.line(l)) open.add(l);
            if (open.isEmpty()) return "nothing open on the frontier";
            var runs = Fields.runs(store);
            List<Bundle> bundles = plan(open, perNight, l -> Fields.ofLine(l, runs));
            int done = 0, admitted = 0, questions = 0;
            StringBuilder sb = new StringBuilder();
            for (Bundle b : bundles) {
                String id;
                // a question a field filed is researched as that field's; an ordinary one that looks like a field's is ordinary, and the log says so
                if (b.field().isEmpty()) { Fields.Suggestion s = Fields.logged(store, b.question(), "explorer"); if (s != null) log(store, "explorer", "suggestion: " + s.field() + " — " + s.offer() + " The run is ordinary research, because the question was not filed by the " + s.field() + " command.", 0); }
                String fromSurvey = Surveys.runQuestionOf(store, b.head());   // a survey's direction runs as the survey's own run of it: it reads the surveyed thing
                String question = fromSurvey == null ? b.question() : fromSurvey;
                boolean declined = false, notTonight = false;
                try { id = b.field().isEmpty() && b.more().isEmpty() ? researcher.research(question, "crew:explorer") : researcher.research(question, b.more().isEmpty() ? List.of() : b.subQuestions(), "crew:explorer", b.field()); }
                catch (Declined d) { id = null; declined = true; sb.append(" [").append(Acquisitions.compress(b.question(), 40)).append(": ").append(d.statement()).append("]"); }
                catch (ContentOffer.NotStarted n) { id = null; notTonight = true; sb.append(" [a question was not researched: it reads as a person asking about harming themselves, and it is researched only when they ask for it]"); }
                catch (CannotCheck c) {
                    // the check cannot run on this server tonight: the question stays open, and so do the rest
                    sb.append(" [").append(c.getMessage()).append("]");
                    break;
                }
                catch (Exception e) { id = null; sb.append(" [").append(Acquisitions.compress(b.question(), 40)).append(": ").append(e.getMessage()).append("]"); }
                // a question the model declined is marked so, and the explorer does not take it again; so is one that is not researched at night
                for (Frontier.Line l : b.all()) Frontier.markExplored(store, l.text(), id != null ? id : declined ? "(declined by the model)" : notTonight ? "(not researched at night: it is researched only when the person asks for it)" : "(refused at intake)");
                done++; questions += b.all().size();
                if (id != null) { admitted++; sb.append(' ').append(id).append(b.more().isEmpty() ? "" : " (" + b.all().size() + " questions in one run)"); }
            }
            int stillOpen = open.size() - questions;
            return done + " run(s) for " + questions + " question(s), " + admitted + " admitted:" + sb + (stillOpen > 0 ? " (" + stillOpen + " still open)" : "");
        } finally {
            clearTonight();   // a one-night override is spent whether the run went well or not
        }
    }

    interface Work { String run() throws Exception; }

    static Step step(LibraryStore store, String name, Work work) {
        Checkpoint cp = kept();
        int[] done = DONE.get();
        JsonNode was = cp.get("step|" + name);
        if (was != null) {   // done before the restart: what it did then, not done again
            if (done != null) done[0]++;
            return new Step(name, was.path("o").asText("") + " (done before the restart)", was.path("ms").asLong(0));
        }
        long t0 = System.currentTimeMillis();
        String outcome;
        try { outcome = work.run(); }
        catch (Gated.Refused no) { outcome = notDone(no); }   // a cap, the provider's credit, the caps' store, a wait, a gate stopped the step's call (0.8.5): said as what it was, and the night says so after it
        catch (Exception e) { outcome = "FAILED: " + e; }
        long ms = System.currentTimeMillis() - t0;
        log(store, name, outcome, ms);
        if (cp.keeps()) {
            cp.put("step|" + name, new ObjectMapper().createObjectNode().put("o", outcome).put("ms", ms));
            if (done != null) done[0]++;
            cp.position(new ObjectMapper().createObjectNode().put("tasks_done", done == null ? 0 : done[0]).put("last", name), "the task after " + name + " (" + (done == null ? 0 : done[0]) + " done)");
        }
        return new Step(name, outcome, ms);
    }

    /** The nightly review of every draft report, what it did in a line. A draft the model declined to review, unchanged since, is left. */
    static String reviewDrafts(LibraryStore store, LibrarianReview review) throws Exception {
        int reviewed = 0, accepted = 0, disputed = 0, leftDeclined = 0, waiting = 0, failed = 0;
        try (var files = Files.list(store.investigationsDir())) {
            for (var p : files.sorted().toList()) {
                if (!p.toString().endsWith(".md")) continue;
                Investigation inv = Investigation.parse(Files.readString(p, StandardCharsets.UTF_8));
                if (inv.state() != Finding.State.draft) continue;
                if (inv.title().startsWith("The story of ")) continue;   // a story is written from the claims; reviewing it would file them again, sourced by themselves (2026-10-26)
                // the model declined to review this report before, and the report has not changed: it is not sent again
                if (Declines.declinedBefore(store, "review", inv.id(), Conversations.hash8(inv.body()))) { leftDeclined++; continue; }
                // the report waits for the keeper's eye, its claims are read out already, and it has not changed: it is not read again
                if (ReportStanding.reviewedWhileHeld(store, inv)) { waiting++; continue; }
                // one report whose review fails is said with its id and stays a draft, which the next night's review takes again; the
                // reports after it are reviewed. A stop, or a cap or gate that refused the model's call, ends the review as before
                LibrarianReview.Outcome out;
                try { out = review.review(inv); }
                catch (Stopping.Requested | Gated.Refused | InterruptedException stop) { throw stop; }
                catch (Exception e) {
                    failed++;
                    log(store, "review", inv.id() + ": FAILED: " + e + "; it stays a draft for the next review, and the review goes on with the next report", 0);
                    continue;
                }
                reviewed++; accepted += out.accepted().size(); disputed += out.disputed().size();
            }
        }
        return reviewed + " draft investigation(s) reviewed: " + accepted + " finding(s) accepted, " + disputed + " disputed"
                + (failed == 0 ? "" : "; " + failed + (failed == 1 ? " failed and stays a draft" : " failed and stay drafts") + " (the review lines above say why)")
                + (leftDeclined == 0 ? "" : "; " + leftDeclined + " left as drafts because " + Declines.notAskedAgain("to review them"))
                + (waiting == 0 ? "" : "; " + waiting + " left as " + (waiting == 1 ? "a draft that waits" : "drafts that wait") + " for the keeper's eye (researchzosho inbox lists " + (waiting == 1 ? "it" : "them") + ")");
    }

    /**
     * One line of the research log: the step's name, how long it took, and its outcome. Where the setting log_words keeps no words
     * ({@link LogWords}), the outcome is only the number of the job or report it begins with, or nothing: a run's lines quote its
     * sub-questions, the searches it made and its report's summary.
     */
    static void log(LibraryStore store, String name, String outcome, long ms) {
        try {
            var f = store.root().resolve("catalog").resolve("crews.log");
            NotHolder.check(f);   // another process holds the library: its log is not this one's to write
            Files.createDirectories(f.getParent());
            Files.writeString(f, Instant.now() + "\t" + name + "\t" + ms + "ms\t" + LogWords.of(store, outcome).replaceAll("\\s+", " ") + "\n",
                    StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (IOException ignored) {
            // the log is telemetry; it never breaks a crew
        }
    }

    /** The probe's client, one for the process: a client per probe leaked a selector thread every 30 s. */
    private static final HttpClient PROBE_HTTP = Outbound.client(HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).connectTimeout(Duration.ofSeconds(3)).build());

    /** What a probe of a drive found: it answered a completion; it is reachable but still loading; or nothing is there. */
    public enum DriveState { ANSWERS, STARTING, DOWN }

    /** A functional probe, never a port check: llama.cpp answers 503 while loading. */
    /**
     * Whether the drive answers. A server found loading its model (STARTING: reachable, a 503 or a body that outlasts the probe) is
     * asked again, because the probe itself is what makes a server that sleeps between uses (llama-swap, Ollama) load its model, and
     * it answers when the load ends — a 27B from a fast disk in half a minute, longer from a slow one. The waits add up to about a
     * minute; a server that is down is refused at once. {@link #driveAnswersNow} is the single probe, for a loop that asks again on
     * its own.
     */
    public static boolean driveAnswers(String driveUrl) {
        DriveState s = driveState(driveUrl);
        for (long wait : startingWaitsMs) {
            if (s != DriveState.STARTING) break;
            try { Thread.sleep(wait); } catch (InterruptedException e) { Thread.currentThread().interrupt(); return false; }
            s = driveState(driveUrl);
        }
        return s == DriveState.ANSWERS;
    }

    /** One probe, no waiting: for a loop that asks again on its own, such as the job scheduler. */
    public static boolean driveAnswersNow(String driveUrl) { return driveState(driveUrl) == DriveState.ANSWERS; }

    /** The waits between probes of a server that is loading its model, in milliseconds; a test seam. */
    static volatile long[] startingWaitsMs = {5_000, 10_000, 20_000, 30_000};

    /**
     * The probe names the model: a bare llama-server ignores the field, but a router (llama-swap, Ollama)
     * routes by it and answers 404 to a request that names none — which read as "does not answer" until 0.1.8.
     * {@code local-model} is the alias {@code model install} writes, so an install that set no model still routes.
     * A connection that succeeds but times out on the body, or a 503, is a server loading its model: STARTING.
     */
    static DriveState driveState(String driveUrl) {
        return driveState(driveUrl, Config.get("RESEARCHZOSHO_MODEL", "local-model"), Duration.ofSeconds(20));
    }

    static DriveState driveState(String driveUrl, String model, Duration timeout) {
        if (driveUrl == null || driveUrl.isBlank()) return DriveState.DOWN;
        if (Gated.gated(driveUrl)) return gatedState(driveUrl, timeout);   // through the node's gate: asked what costs nothing
        if (Bedrock.is(driveUrl)) return bedrockState(driveUrl, model, timeout);
        if (Anthropic.is(driveUrl)) return anthropicState(driveUrl, model);
        if (OpenAI.is(driveUrl)) return openaiState(driveUrl, model);
        try {
            var client = PROBE_HTTP;
            var body = new ObjectMapper().createObjectNode();
            body.put("model", model == null || model.isBlank() ? "local-model" : model);
            body.putArray("messages").addObject().put("role", "user").put("content", "hi");
            // a hosted reasoning model cannot answer in one token: it is asked as a quick decision (no reasoning, or little) under a budget
            // it will not reach — OpenAI's API answers 400 "could not finish the message" to a one-token budget (2026-10-15)
            if (DriveClient.hostedApi(driveUrl)) { body.put("max_tokens", 1024); body.putObject("chat_template_kwargs").put("enable_thinking", false); }
            else body.put("max_tokens", 1);
            body = DriveClient.hostedShape(body, driveUrl);   // the fields this API takes
            var rb = Gated.request(Config.v1(driveUrl) + "/chat/completions")
                    .timeout(timeout)
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(body.toString()));
            // a hosted API wants the key on the probe too (OpenRouter, OpenAI, Gemini answered 401 to a probe without it, 2026-10-15)
            String key = DriveClient.keyFor(driveUrl);
            if (key != null) rb.header("Authorization", "Bearer " + key);
            // a hosted API's probe costs: held and settled as every paid send is (0.8.5); a local one costs nothing and holds nothing
            String sent = body.toString(), probed = model == null || model.isBlank() ? "local-model" : model;
            HttpRequest req = rb.build();
            boolean was = Holds.PROBING.get();
            Holds.PROBING.set(true);   // a cap that refuses the probe does not stop the job: its first real step does
            HttpResponse<String> res;
            try {
                res = DriveClient.billed(driveUrl, probed, sent, timeout, () -> Stopping.send(client, req, HttpResponse.BodyHandlers.ofString(), timeout, "the probe of " + driveUrl),
                        r -> new DriveClient.Sent(r == null ? 0 : r.statusCode(), r == null ? "" : r.body(), r == null ? "" : r.headers().firstValue("content-type").orElse("")));
            } finally { Holds.PROBING.set(was); }
            if (res.statusCode() == 200 && res.body().contains("\"choices\"")) return DriveState.ANSWERS;
            if (gateSaid(res.statusCode(), res.body())) return DriveState.ANSWERS;   // a node's gate's own no (a cap): the server answers, and the run says the cap
            return res.statusCode() == 503 ? DriveState.STARTING : DriveState.DOWN;
        } catch (Gated.Refused capped) {
            return DriveState.ANSWERS;   // the caps did not let the probe go (a cap reached, the store not to be asked): the run starts and stops with that sentence
        } catch (HttpTimeoutException e) {
            return e instanceof HttpConnectTimeoutException ? DriveState.DOWN : DriveState.STARTING;
        } catch (Exception e) {
            return DriveState.DOWN;
        }
    }

    /**
     * Whether an answer is a node's gate's own no (a cap reached, the room full, a call that is no use's: 402, 403, 409 with its mark): the
     * server behind it answers, and the run starts and stops as the gate says (0.8.5), never "No model is answering".
     */
    static boolean gateSaid(int status, String body) { return (status == 402 || status == 403 || status == 409) && body != null && body.contains(Gated.MARK); }

    /**
     * A model server behind the node's gate (a library under an account service, 0.8.0): asked for its models list, which costs nothing
     * and needs no use, where elsewhere it is asked for a word. llama.cpp answers that list 503 while it loads its model, as it answers a
     * completion; a hosted API answers it when the gate's key opens it.
     */
    private static DriveState gatedState(String driveUrl, Duration timeout) {
        try {
            String base = Config.v1(driveUrl);
            if (Anthropic.is(driveUrl)) base = Anthropic.base(driveUrl) + "/v1";
            if (OpenAI.is(driveUrl)) base = OpenAI.base(driveUrl) + "/v1";
            var res = PROBE_HTTP.send(Gated.request(base + "/models").timeout(timeout).GET().build(), HttpResponse.BodyHandlers.ofString());
            if (res.statusCode() == 200 || gateSaid(res.statusCode(), res.body())) return DriveState.ANSWERS;
            return res.statusCode() == 503 ? DriveState.STARTING : DriveState.DOWN;
        } catch (HttpTimeoutException e) {
            return e instanceof HttpConnectTimeoutException ? DriveState.DOWN : DriveState.STARTING;
        } catch (Exception e) { return DriveState.DOWN; }
    }

    /** Bedrock is asked for one token, and a yes is remembered for five minutes: each question there is on somebody's AWS bill. */
    private static volatile long bedrockAnsweredAt = 0;
    private static volatile String bedrockAnsweredFor = "";

    /** OpenAI's API answers when the key opens its models list; asked at most every five minutes. */
    private static DriveState openaiState(String driveUrl, String model) {
        String key = driveUrl + "\t" + model;
        if (key.equals(bedrockAnsweredFor) && System.currentTimeMillis() - bedrockAnsweredAt < 300_000) return DriveState.ANSWERS;
        OpenAI o = new OpenAI(OpenAI.base(driveUrl), DriveClient.keyFor(OpenAI.base(driveUrl)));
        if (o.reachable()) { bedrockAnsweredFor = key; bedrockAnsweredAt = System.currentTimeMillis(); return DriveState.ANSWERS; }
        LoggerFactory.getLogger(Crews.class).warn("openai does not answer: the key does not open the models list");
        return DriveState.DOWN;
    }

    /** Anthropic's API answers when the key opens its models list; asked at most every five minutes. */
    private static DriveState anthropicState(String driveUrl, String model) {
        String key = driveUrl + "\t" + model;
        if (key.equals(bedrockAnsweredFor) && System.currentTimeMillis() - bedrockAnsweredAt < 300_000) return DriveState.ANSWERS;
        Anthropic a = new Anthropic(Anthropic.base(driveUrl), DriveClient.keyFor(Anthropic.base(driveUrl)));
        if (a.reachable()) { bedrockAnsweredFor = key; bedrockAnsweredAt = System.currentTimeMillis(); return DriveState.ANSWERS; }
        LoggerFactory.getLogger(Crews.class).warn("anthropic does not answer: the key does not open the models list");
        return DriveState.DOWN;
    }

    private static DriveState bedrockState(String driveUrl, String model, Duration timeout) {
        String key = driveUrl + "\t" + model;
        if (key.equals(bedrockAnsweredFor) && System.currentTimeMillis() - bedrockAnsweredAt < 300_000) return DriveState.ANSWERS;
        try {
            var bedrock = new Bedrock(Bedrock.settings(driveUrl, Config::get, System.getenv()));
            var body = new ObjectMapper().createObjectNode();
            body.putArray("messages").addObject().put("role", "user").put("content", "hi");
            body.put("max_tokens", 1);
            bedrock.chat(model, body, timeout);
            bedrockAnsweredFor = key; bedrockAnsweredAt = System.currentTimeMillis();
            return DriveState.ANSWERS;
        } catch (RuntimeException e) {
            LoggerFactory.getLogger(Crews.class).warn("bedrock does not answer: {}", e.getMessage());
            return DriveState.DOWN;
        }
    }

    /** One phrase for the status line. */
    static String driveLine(String driveUrl) {
        return switch (driveState(driveUrl)) {
            case ANSWERS -> " answers";
            case STARTING -> " is starting (reachable, still loading its model) — research and the model crews start when it answers";
            case DOWN -> " does not answer — research and the model crews wait for it";
        };
    }

    /** Milliseconds until the next occurrence of {@code hour}:00 local time. */
    /** How long the scheduler waits after a failure before trying again, so nothing can spin. */
    static final long AFTER_FAILURE = 5L * 60 * 1000;

    static long millisUntil(int hour, ZonedDateTime now) {
        ZonedDateTime next = now.withHour(Math.floorMod(hour, 24)).withMinute(0).withSecond(0).withNano(0);   // 24 = midnight, not an exception
        if (!next.isAfter(now)) next = next.plusDays(1);
        return Duration.between(now, next).toMillis();
    }

    /**
     * The nightly scheduler thread; daemon, so it never keeps a JVM alive. {@code fire} runs (or enqueues) the crews; then, in auto mode,
     * a newer release is installed beside the running one and the service restarts at once, whatever runs: every job resumes from the
     * work it kept, the housekeeping just queued included.
     */
    public static Thread nightly(LibraryStore store, int hour, Runnable fire) {
        Thread t = new Thread(() -> {
            while (!Thread.currentThread().isInterrupted()) {
                try {
                    Thread.sleep(millisUntil(hour, ZonedDateTime.now()));
                    log(store, "nightly", "begin (" + LocalDateTime.now().withNano(0) + ")", 0);
                    Service.rotate(Config.home().resolve("logs").resolve("librarian-serve.log"), 20L * 1024 * 1024);
                    fire.run();
                    try { Updater.nightly(store); }   // the day's check for a newer version after a random wait, and in auto mode the update
                    catch (Throwable e) { log(store, "update", "FAILED: " + e, 0); }
                } catch (InterruptedException e) {
                    return;
                } catch (Throwable e) {
                    // never come straight back: a failure before the sleep (a bad hour once) turned this into a hot loop
                    // that wrote 58 GB to crews.log in half an hour (2026-09-15)
                    log(store, "nightly", "FAILED: " + e + "; the next try is in " + (AFTER_FAILURE / 60000) + " minutes", 0);
                    try { Thread.sleep(AFTER_FAILURE); } catch (InterruptedException ie) { return; }
                }
            }
        }, "librarian-crews");
        t.setDaemon(true);
        return t;
    }
}
