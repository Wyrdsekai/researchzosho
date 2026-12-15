package org.researchzosho.librarian;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.researchzosho.Config;
import org.researchzosho.Stopping;
import org.researchzosho.drive.Declined;
import org.researchzosho.drive.DriveClient;
import org.researchzosho.tools.Tool;

import java.io.IOException;
import java.nio.file.Path;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Collection;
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
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Pictures inside a research run (0.7.0, the second increment of pictures). Two tools on every worker's table when the run goes to the
 * web: {@code image_search}, the words the worker builds from what the run knows (an event's name, a person's name, a place) to the
 * engines of {@link Images#find}, each candidate said with its page, its engine and its size; and {@code image_judge}, the worker's
 * criteria and the candidates' addresses to the model that sees ({@link ModelEntries#seeing()}), one typed verdict each. A candidate the
 * seeing model says yes to is kept on the shelves ({@link Images#keep}) with the verdict in its head and becomes evidence of the run: the
 * worker notes it as it notes a page, by the picture's address, and the references number it like a page, saying it is a picture, where
 * it was kept, the page it stands on and the verdict. The writer is handed the one line that shows it, {@code ![title](/images/<file>)},
 * and may put it under the paragraph that cites it, at most {@link #SHOW_AT_MOST} in a report ({@link #shown}).
 *
 * <p>The chain, in two parts: right after the plan, before any worker draws a turn, the question's own subjects ({@link #first}: the names
 * it carries, or the event it says by a year and an event word), each searched once by its name with the question's subject beside it, the
 * candidates judged in the ask's own connection, the yeses kept as evidence, one held turn each; and after the workers the full names the
 * findings raise ({@link #later}), on the turns and the time left. The log and the trace say what was searched and why, and with the
 * numbers when the second part cannot run. "Uses that to find other images of said person" by likeness is the
 * next increment: a kept picture judged to show a person is its seed ({@link #seeds}); {@link Images.Likeness} is the seam.
 *
 * <p>Bounds: {@link #SEARCHES_PER_SUB} searches a sub-question, {@link #JUDGE_AT_MOST} candidates a judge call, the picture tools' turns
 * the worker's own; a hosted seeing entry's tokens go on the run's tally ({@link #tally}) as the translator's do. When no model sees,
 * {@code image_judge} answers with {@link ModelEntries#noEyes()} and the run goes on without pictures; {@code RESEARCHZOSHO_PICTURES=off}
 * leaves the tools and the chain out of every run.
 */
final class RunPictures {
    private static final ObjectMapper J = new ObjectMapper();

    /** The setting that leaves pictures out of research runs. */
    static final String SETTING = "RESEARCHZOSHO_PICTURES";
    static boolean on() { return !"off".equalsIgnoreCase(Config.get(SETTING, "on")); }

    /** The most searches a worker makes on one sub-question, candidates a judge call takes, candidates a search gives. */
    static final int SEARCHES_PER_SUB = 3, JUDGE_AT_MOST = 8, FIND_COUNT = 8;
    /** The chain's bounds: entities looked for, candidates a search gives, pictures kept of one entity. */
    static final int CHAIN_ENTITIES = 3, CHAIN_COUNT = 6, CHAIN_KEEP = 2;
    /** The most pictures a report shows; the ones the writer asked for come first when more are placed. */
    static final int SHOW_AT_MOST = 5;
    /** The writer's asks for pictures ({@link #FOR}): at most this many a report, one a section, this many candidates each. */
    static final int FOR_AT_MOST = 5, FOR_COUNT = 6;

    static final String SEARCH = "image_search", JUDGE = "image_judge", FOR = "picture_for";
    /** The kinds of picture the writer may name; any other word is "any". */
    static final Set<String> KINDS = Set.of("diagram", "map", "photo", "chart", "any");

    /** A picture kept this run: the kept entry, the verdict it was kept by, which sub-question (or the chain's entity) asked for it, and why. */
    record Picture(Images.Kept kept, Images.Judged judged, String sub, String why, String section) {
        Picture(Images.Kept kept, Images.Judged judged, String sub, String why) { this(kept, judged, sub, why, ""); }
        /** The address a note names as the source: the picture's own. */
        String locator() { return kept.found().image(); }
        /** The Markdown line that shows it. */
        String line() { return "![" + title().replace("]", ")").replace("\n", " ") + "](" + kept.url() + ")"; }
        String title() { return kept.found().title() == null || kept.found().title().isBlank() ? kept.file().substring(kept.file().lastIndexOf('/') + 1) : kept.found().title().strip(); }
        /** The note a worker would have written: the claim, the picture as the source, the verdict's sentence as the quote. */
        String note() {
            return "- A picture judged to show " + judged.criteria().strip().replaceAll("[.?!]+$", "") + ": \"" + title() + "\"" + (kept.found().host().isEmpty() ? "" : ", from " + kept.found().host())
                    + " — source: " + locator() + (judged.why().isBlank() ? "" : " — quote: \"" + judged.why().replace("\"", "'") + "\"");
        }
    }

    private final LibraryStore store;
    private final Consumer<String> log;
    private final BiConsumer<String, ObjectNode> event;
    /** The model that sees pictures this run, chosen once; null when none does. */
    private final ModelEntries.Entry eyes;
    final List<Picture> kept = new CopyOnWriteArrayList<>();
    /** The served addresses of the pictures asked for a section, the library's ({@link #sections}) and the writer's ({@link #FOR}), so the report shows them before the others ({@link #shown}). */
    final Set<String> forSections = ConcurrentHashMap.newKeySet();
    /** The words searched this run, lower-cased, so the chain does not repeat a worker's search. */
    private final Set<String> searched = ConcurrentHashMap.newKeySet();
    private final AtomicInteger searches = new AtomicInteger(), judgedCount = new AtomicInteger();
    /** The seeing entry's tokens this run: prompt, cached, completion, in the tally's order. */
    private final long[] usage = new long[3];

    /** What the run lets in and when it started: a picture it keeps that was not there before is recorded as its own ({@link HeldBack#kept}). */
    private volatile Collection<String> letIn = List.of();
    private volatile long since;
    void letIn(Collection<String> allow, long startedMs) { this.letIn = allow == null ? List.of() : List.copyOf(allow); this.since = startedMs; }

    RunPictures(LibraryStore store, Consumer<String> log, BiConsumer<String, ObjectNode> event) {
        this.store = store; this.log = log == null ? s -> { } : log; this.event = event == null ? (t, o) -> { } : event;
        ModelEntries.Entry e = null;
        if (store != null && on()) { try { e = ModelEntries.seeing(); } catch (RuntimeException x) { e = null; } }
        this.eyes = e;
    }

    /** Whether this run's workers get the picture tools: the setting on, a library to keep pictures in, and the web open. */
    boolean offered(Researcher.Ask ask) { return on() && store != null && ask.web(); }

    /**
     * Whether the chain runs for this ask: it is about a person, an organisation, a place or an event — the question names one, or
     * says an event by a year and an event word ({@link #eventPhrase}), or the run's fields are a dossier's.
     */
    boolean chainFor(Researcher.Ask ask, List<String> fieldNames) {
        if (!offered(ask)) return false;
        boolean dossier = fieldNames != null && (fieldNames.contains("person") || fieldNames.contains("organization"));
        return dossier || !questionNamesOf(ask.question()).isEmpty() || !eventPhrase(ask.question()).isEmpty();
    }

    /**
     * How many turns the picture step needs kept back before the workers draw: one an entity the question names (or one for the subject
     * the findings will name, on a dossier's run), at most {@link #CHAIN_ENTITIES}, and never more than a sixth of what the workers would
     * have; 0 when the chain does not run for this ask, when no model sees, or when the budget has no ceiling. The entities are the names the
     * run's model chose at the plan when it chose ({@link #questionNames}).
     */
    int turnsToReserve(Researcher.Ask ask, Researcher.Budget budget, List<Profile> fields) {
        List<String> names = fields == null ? List.of() : fields.stream().map(Profile::name).toList();
        if (eyes == null || budget.unbounded() || !chainFor(ask, names)) return 0;
        int entities = Math.max(1, Math.min(CHAIN_ENTITIES, lookedOrAsBefore(ask).size()));
        int share = Math.max(1, (budget.left() - budget.reserve()) / 6);
        return Math.min(entities, share);
    }

    /** The log's line when turns were kept back: how many, and for what — the question's subjects (those chosen), the sections' pictures, or both. */
    String reservedLine(Researcher.Ask ask, int forEntities, int forSections) {
        int hold = forEntities + forSections;
        List<String> names = lookedOrAsBefore(ask);
        String of = forEntities == 0 ? "" : "pictures of " + (names.isEmpty() ? "what the findings name" : String.join(", ", names.subList(0, Math.min(names.size(), forEntities))));
        String sections = forSections == 0 ? "" : "the sections on " + forSections + " sub-question" + (forSections == 1 ? "" : "s");
        return "pictures: " + hold + (hold == 1 ? " turn" : " turns") + " kept back from the workers for " + of + (of.isEmpty() || sections.isEmpty() ? "" : " and for ") + sections + ", so the step after them has its turn" + (hold == 1 ? "" : "s");
    }

    ModelEntries.Entry eyes() { return eyes; }
    int searches() { return searches.get(); }
    int judged() { return judgedCount.get(); }

    // ---- what an initialism stands for (2026-12-06) ----

    /**
     * An initialism the steps ask the meaning of: two to six characters, capital letters and digits only, beginning with a letter and
     * holding two letters or more ("MCP", "NASA", "MP3"); not a code with a hyphen ("SEP-2663"), not a word in lower case.
     */
    static final Pattern INITIALISM = Pattern.compile("^(?=(?:[0-9]*[A-Z]){2})[A-Z][A-Z0-9]{1,5}$");
    static boolean isInitialism(String name) { return name != null && INITIALISM.matcher(name.strip()).matches(); }

    /** The most the run's model may write for a meaning: a name of eight words at most. */
    static final int MEANING_TOKENS = 60;

    /** The run's question, which a meaning is asked against; the ask itself, a classify call to the run's model (null: nothing is asked). */
    private volatile String question = "";
    private volatile Function<ArrayNode, String> asker = null;
    /** The plan's sub-questions without their perspectives' labels, which the ask is given beside the question. */
    private volatile List<String> plan = List.of();
    /** The names of this run's perspectives, as they stand in brackets at the ends of the plan's sub-questions ({@link Perspectives#unlabelled}). */
    private volatile List<String> labels = List.of();
    /** Whether the plan's sub-questions were given to the run from outside, where no perspective's names are known ({@link #asRead}). */
    private volatile boolean given = false;

    /** This run's perspectives' names: the labels the picture steps take off the sub-questions before they read them. */
    void labels(Collection<String> names) { labels(names, false); }

    /** The same; {@code given}: the sub-questions came with the ask, from outside, and may carry labels whose names this run does not know. */
    void labels(Collection<String> names, boolean given) { labels = names == null ? List.of() : List.copyOf(names); this.given = given; }

    /** A bracket at the very end of a sub-question, whatever it holds. */
    static final Pattern END_BRACKET = Pattern.compile("\\s*\\[[^\\[\\]]*\\]\\s*$");

    /**
     * A sub-question as the picture steps read it: without its perspective's label when it ends with one of {@code labels}, this run's
     * perspectives' names; and when the sub-questions were {@code given} from outside, where no names are known, without whatever bracket
     * stands at its very end ("… [MCP Server Developer]", "… [in USD]"): an aside at the end of a sub-question is nothing a picture is asked
     * for. Any other sub-question as it is.
     */
    static String asRead(String sub, Collection<String> labels, boolean given) {
        if (sub == null) return "";
        if (labels != null && !labels.isEmpty()) return Perspectives.unlabelled(sub, labels);
        return given ? END_BRACKET.matcher(sub).replaceFirst("") : sub;
    }
    /** What each initialism stands for in this run's question, asked once a run: "" when the model could not tell or its answer was no name. */
    private final Map<String, String> meanings = new LinkedHashMap<>();

    /**
     * The run's question and the way to ask the run's model what an initialism in it stands for (a classify call, thinking off). Without it
     * nothing is asked and the steps search and judge by the letters alone.
     */
    void meaningsBy(String question, Function<ArrayNode, String> asker) { this.question = question == null ? "" : question; this.asker = asker; }

    /**
     * What {@code name} stands for in this run's question, when it is an initialism: the run's model is asked once a run, from the question's
     * own words, the plan's sub-questions and, where the step has them, the lines of the findings that say it; the answer kept for the run,
     * traced ({@code picture_meaning}, with the answer as it came) and said in the log in a sentence. "" for a name that is no initialism,
     * when nothing can be asked, when the model declined the ask, and when its answer is not taken ({@link #notAMeaning}).
     */
    String meaningOf(String name, String findings) {
        if (!isInitialism(name)) return "";
        String key = name.strip();
        synchronized (meanings) {
            String known = meanings.get(key);
            if (known != null) return known;
            Function<ArrayNode, String> ask = asker;
            if (ask == null || question.isBlank()) return "";
            String lines = linesSaying(key, findings, labels, given);
            ArrayNode msgs = J.createArrayNode();
            msgs.addObject().put("role", "user").put("content", meaningAsk(key, question, plan, lines));
            String reply; boolean declined = false;
            try { reply = ask.apply(msgs); }
            catch (Stopping.Requested stop) { throw stop; }
            catch (Declined d) { reply = ""; declined = true; }   // a decline of this one short ask is "unknown": no declined part of the run
            catch (RuntimeException e) { reply = ""; }
            String meaning = meaningFrom(key, reply);
            meanings.put(key, meaning);
            String came = reply == null ? "" : reply.strip();
            String why = !meaning.isEmpty() ? "" : declined ? "the run's model declined to say" : notAMeaning(key, came);
            log.accept(!meaning.isEmpty()
                    ? "pictures: \"" + key + "\" in this question was taken to mean " + meaning + ", as the run's model read it; its pictures are searched and judged with that meaning beside the letters"
                    : "pictures: what \"" + key + "\" stands for in this question was not taken (" + why + (came.isEmpty() || why.equals(COULD_NOT_TELL) ? "" : ": \"" + Acquisitions.compress(came.replaceAll("\\s+", " "), 120) + "\"") + "); its pictures are searched and judged by the letters alone");
            ObjectNode o = J.createObjectNode();
            o.put("initialism", key); o.put("meaning", meaning); o.put("answer", reply == null ? "" : reply); o.put("from", lines.isEmpty() ? (plan.isEmpty() ? "the question" : "the question and the plan") : "the question, the plan and the findings");
            if (!why.isEmpty()) o.put("not_taken", why);
            event.accept("picture_meaning", o);
            return meaning;
        }
    }

    // ---- which of the names found a picture is looked for (2026-12-06) ----

    /** The most names the run's model is shown to choose from in one step; more than a step searches, so a real name behind words is reached. */
    static final int CANDIDATES_AT_MOST = 20;
    /**
     * The longest a name the findings raise may be to be put to the run's model: six words and sixty characters; a longer run of
     * capitalised words on a page is a sentence, not a name. The question's own names are put to it as the person wrote them.
     */
    static final int CANDIDATE_WORDS = 6, CANDIDATE_CHARS = 60;
    /** The most the run's model may write for its choice: the numbers of a list of twenty, with room for an answer laid out over lines. */
    static final int NAMES_TOKENS = 120;
    /** The ask that chooses among the names found, a classify call to the run's model (null: nothing is asked, every name found is looked for). */
    private volatile Function<ArrayNode, String> chooser = null;
    /** The question's names the run's model chose in the first part, as {@link #named} writes them; null until it chose ({@link #subject}). */
    private volatile List<String> chosenOfQuestion = null;
    /** The question's names the first part looks for, settled once a run at the plan ({@link #questionNames}); null until then. */
    private volatile List<String> questionLooked = null;
    /** For each name the run's model chose, lower-cased, whether it said the name is a person's ({@link #personOf}). */
    private final Map<String, Boolean> peopleSaid = new ConcurrentHashMap<>();
    /** The names a choice left out this run, and those of a choice the model did not make, lower-cased: not put to the model again by a later step. */
    private final Set<String> notTaken = ConcurrentHashMap.newKeySet();

    /** The way to ask the run's model which of the names found are things a picture can show (a classify call, thinking off). */
    void namesBy(Function<ArrayNode, String> chooser) { this.chooser = chooser; }

    /** Whether a name the findings raise can be put to the run's model: at most {@link #CANDIDATE_WORDS} words and {@link #CANDIDATE_CHARS} characters. */
    static boolean candidate(String name) { return name != null && name.strip().length() <= CANDIDATE_CHARS && name.strip().split("\\s+").length <= CANDIDATE_WORDS; }

    /** Whether {@code name} stands as a word of its own in the question ("MCP" in "Which MCP clients …"), not inside another word. */
    static boolean inQuestion(String name, String question) {
        return name != null && !name.isBlank() && question != null && Pattern.compile("(?<![\\p{L}\\p{N}])" + Pattern.quote(name.strip()) + "(?![\\p{L}\\p{N}])").matcher(question).find();
    }

    /** The sub-questions as the picture steps read them, without their perspectives' labels; kept as the plan a meaning is asked beside. */
    private List<String> partsOf(List<String> subs) {
        List<String> parts = new ArrayList<>(); if (subs != null) for (String sub : subs) parts.add(asRead(sub, labels, given).strip());
        plan = List.copyOf(parts);
        return parts;
    }

    /**
     * At the plan, before the sections are asked: the question's names the first part looks for, settled once a run. When the question
     * names names and the run can take a turn, the run's model chooses among them ({@link #choose}, at most {@link #CANDIDATES_AT_MOST},
     * as the person wrote them, however long: a question typed in capitals is one long "name", and the model drops it), so the sections'
     * ask that follows, the turns held and the log's line about them all go by the names chosen; otherwise the names as before ({@link
     * #entities}). None when the chain does not run or no model sees. {@code subs}: the plan's sub-questions, which a meaning is asked beside.
     */
    List<String> questionNames(List<String> subs, Researcher.Ask ask, Researcher.Budget budget, List<String> fieldNames) {
        if (subs != null) partsOf(subs);
        return questionNames(ask, budget, fieldNames);
    }

    /** The same, the plan as it was kept; the names settled already when they were. */
    List<String> questionNames(Researcher.Ask ask, Researcher.Budget budget, List<String> fieldNames) {
        List<String> settled = questionLooked;
        if (settled != null) return settled;
        List<String> looked;
        if (!chainFor(ask, fieldNames) || eyes == null) looked = List.of();
        else {
            List<String> ranked = ranked(ask.question(), "");
            // an event said by a year and an event word is no name the reading took, and is looked for as before
            boolean names = questionNamesOf(ask.question()).stream().anyMatch(n -> !named(n).isEmpty());
            List<String> candidates = ranked.subList(0, Math.min(CANDIDATES_AT_MOST, ranked.size()));
            looked = names && canTakeTurn(budget) ? choose(ask, candidates, "", CHAIN_ENTITIES, List.of(), true) : distinct(ranked, CHAIN_ENTITIES, List.of());
        }
        questionLooked = List.copyOf(looked);
        return questionLooked;
    }

    /** The question's names the first part looks for, when they are settled; else the names as before ({@link #entities}). */
    private List<String> lookedOrAsBefore(Researcher.Ask ask) { List<String> settled = questionLooked; return settled != null ? settled : entities(ask.question(), ""); }

    /**
     * The run's subject. Where the run's model is asked to choose (a run, {@link #namesBy}), only ever the longest of the question's names
     * it chose ({@link #subjectAmong}): none when no choice was made, for any reason (no name to choose from, no turn, an answer that could
     * not be read, a failed or declined call), or when it chose none. With no model to ask (a direct caller, a test), the longest of all
     * the question's names ({@link #subjectOf}).
     */
    String subject(Researcher.Ask ask) {
        List<String> chosen = chosenOfQuestion;
        if (chosen != null) return subjectAmong(ask.question(), chosen);
        return chooser != null ? "" : subjectOf(ask.question());
    }

    /** Whether a step can take a turn now ({@link Researcher.Budget#takeHeld}'s own test), so a choice made for it rides on its turn and takes none. */
    static boolean canTakeTurn(Researcher.Budget budget) { return !budget.writeUpTimeUp() && (budget.unbounded() || budget.left() > budget.reserve()); }

    /**
     * The names a step looks for: {@code candidates} put to the run's model in one classify call, as a numbered list in their order inside
     * the fence page text gets ({@link #namesAsk}); an initialism the question says is shown with its meaning beside it (asked first, {@link
     * #meaningOf}), one only the findings raise bare, its meaning asked when its search is made, as it always was. The model answers with the
     * numbers in a JSON object and chooses among them, never adding a name ({@link #chosenNumbers}); an answer that cannot be read is asked
     * for once more ({@link #asked}). The chosen, in the list's order, a name inside one taken or one of {@code already} left out ({@link
     * #distinct}), at most {@code limit}. When the answer still cannot be read, or the call fails or is declined, NO name is looked for, and
     * the log says so: the candidates are the words this step exists to stop; a decline is no declined part of the run. When no model can
     * be asked, every candidate, as before. Traced ({@code picture_names}) and said in the log in a sentence that names what was left out.
     * {@code question}: the candidates are the question's own names, and the subject is taken from the chosen ({@link #subject}): none when
     * nothing was chosen.
     */
    List<String> choose(Researcher.Ask ask, List<String> candidates, String findings, int limit, Collection<String> already, boolean question) {
        if (candidates.isEmpty()) return List.of();
        Function<ArrayNode, String> pick = chooser;
        if (pick == null) return distinct(candidates, limit, already);
        for (String c : candidates) if (inQuestion(c, ask.question())) meaningOf(c, findings);
        List<String> shown = new ArrayList<>(); for (String c : candidates) shown.add(withAsides(asSaid(c)));
        Reply<Choice> got = asked(pick, namesAsk(ask.question(), shown), r -> choiceIn(r, candidates.size()));
        List<Integer> numbers = got.read() == null ? null : got.read().lookFor();
        ObjectNode o = J.createObjectNode();
        o.put("step", question ? "the question's names" : "the names the findings raise");
        o.putArray("candidates").addAll(shown.stream().map(J.getNodeFactory()::textNode).toList());
        o.put("answer", got.answer());
        if (got.again() != null) o.put("answer_again", got.again());
        if (numbers == null) {
            if (question) chosenOfQuestion = List.of();
            for (String c : candidates) notTaken.add(c.toLowerCase(Locale.ROOT));   // put to the model once: a later step does not put them again
            log.accept("pictures: the run's model did not choose among the names found (" + got.why() + "), so none of them is looked for: " + listed(candidates));
            o.put("not_chosen", got.why()); o.putArray("chosen");
            event.accept("picture_names", o);
            return List.of();
        }
        List<String> chosen = new ArrayList<>(), left = new ArrayList<>(), people = new ArrayList<>();
        for (int i = 0; i < candidates.size(); i++) (numbers.contains(i + 1) ? chosen : left).add(candidates.get(i));
        for (int i = 0; i < candidates.size(); i++) if (numbers.contains(i + 1)) {
            boolean person = got.read().people().contains(i + 1);
            peopleSaid.put(candidates.get(i).strip().toLowerCase(Locale.ROOT), person);   // who is a person is the model's to say, for the names it chose
            if (person) people.add(candidates.get(i));
        }
        for (String l : left) notTaken.add(l.toLowerCase(Locale.ROOT));
        if (question) chosenOfQuestion = List.copyOf(chosen);
        List<String> looked = distinct(chosen, limit, already);
        List<String> lookedSaid = new ArrayList<>(); for (String n : looked) lookedSaid.add(people.contains(n) ? n + " (a person)" : n);
        log.accept("pictures: " + (left.isEmpty() ? "the run's model took every name found for a thing a picture can show" : "of the names found, " + listed(left) + (left.size() == 1 ? " was" : " were") + " not taken for things a picture can show")
                + (looked.isEmpty() ? "; none is looked for" : "; looked for: " + listed(lookedSaid)));
        o.putArray("chosen").addAll(looked.stream().map(J.getNodeFactory()::textNode).toList());
        o.putArray("people").addAll(people.stream().map(J.getNodeFactory()::textNode).toList());
        o.putArray("not_taken").addAll(left.stream().map(J.getNodeFactory()::textNode).toList());
        event.accept("picture_names", o);
        return looked;
    }

    /** Names as a sentence lists them: "A", "A and B", "A, B and C". */
    static String listed(List<String> names) {
        if (names.size() <= 1) return names.isEmpty() ? "" : names.get(0);
        return String.join(", ", names.subList(0, names.size() - 1)) + " and " + names.get(names.size() - 1);
    }

    /**
     * The ask, as it was measured on the run's model over the saved runs' own lists (2026-12-06: valid JSON in 13 of 13 answers, 23 of 23
     * words marked as no name dropped, 32 of 36 names kept; with "people", over fifteen: valid JSON in 15 of 15, the one actress the only
     * person marked, the junk still dropped, 41 names kept): the question whole and the names numbered, each initialism the question says
     * shown with its meaning ("MCP (the Model Context Protocol)"; shown bare, it was dropped). The list is inside the fence page text gets,
     * with its rule sentence ({@link Fence}): the findings' names are a page's words.
     */
    static String namesAsk(String question, List<String> shown) {
        StringBuilder list = new StringBuilder();
        for (int i = 0; i < shown.size(); i++) list.append(i + 1).append(". ").append(shown.get(i)).append('\n');
        return "A research report is being written for the question below. The program found these names in the findings and may look for a picture of each. "
                + "Say which of them name something a picture, a diagram or a map can show and that belongs to this question: a person, a place, an organisation, a product, an object, or a system or standard whose diagram a reader would want. "
                + "A word that only opens a sentence, a word written in capitals for emphasis, a code, an amount, a heading or a phrase is not such a name.\n\nQUESTION:\n" + (question == null ? "" : question.strip())
                + "\n\nNAMES:\n" + Fence.wrap(NAMES_FENCE, list.toString().stripTrailing()) + "\n" + Fence.rule(NAMES_FENCE)
                + "\n\nAnswer with JSON only, in this form: {\"look_for\": [2, 5], \"people\": [5]} with the numbers of the names to look for, and among those the numbers that name a person; {\"look_for\": [], \"people\": []} when there is none.";
    }

    /** The label of the fence the names ask's list stands in. */
    static final String NAMES_FENCE = "NAMES";

    /**
     * The numbers of the list an answer chose, in the list's order, each once: read from the JSON object the ask asks for ({"look_for": [2,
     * 5]}), the last one in the answer, and nothing else, wherever it stands ({@link #objectWith}); a number that is no number of the list left out; an
     * empty list for {"look_for": []}. Null when the answer holds no such object, or its list holds anything but whole numbers: no readable
     * answer.
     */
    static List<Integer> chosenNumbers(String reply, int size) { Choice c = choiceIn(reply, size); return c == null ? null : c.lookFor(); }

    /** What an answer chose: the numbers of the names to look for, and among them those that name a person. */
    record Choice(List<Integer> lookFor, Set<Integer> people) { }

    /**
     * The choice an answer made, read from the last JSON object that holds "look_for" ({@link #chosenNumbers}): its "people" read as
     * "look_for" is (whole numbers of the list, each once), a number that is not among "look_for" left out. An answer without "people", or
     * with one that is no list of whole numbers ("people": ["Orla Venning"], names for numbers), says that no name chosen is a person, and
     * its "look_for" is read all the same. Null when the object is not there, or "look_for" holds anything but whole numbers.
     */
    static Choice choiceIn(String reply, int size) {
        JsonNode o = objectWith(reply, "look_for");
        if (o == null) return null;
        List<Integer> look = numbersIn(o.get("look_for"), size);
        if (look == null) return null;
        List<Integer> said = numbersIn(o.get("people"), size);   // null: missing, null, or no list of whole numbers — no person
        Set<Integer> people = new TreeSet<>();
        if (said != null) for (Integer n : said) if (look.contains(n)) people.add(n);
        return new Choice(look, people);
    }

    /** The numbers of a list of {@code size} a JSON array holds, in order, each once, those outside the list left out; null when it is no array of whole numbers. */
    static List<Integer> numbersIn(JsonNode list, int size) {
        if (list == null || !list.isArray()) return null;
        Set<Integer> got = new TreeSet<>();
        for (JsonNode n : list) { Integer v = wholeNumber(n); if (v == null) return null; if (v >= 1 && v <= size) got.add(v); }
        return new ArrayList<>(got);
    }

    /**
     * The last JSON object in a model's answer that holds {@code key}, each read where it begins, so words or a code fence around it are no
     * matter; null when the answer holds none. The last, not the first: an answer that says the form over again before it answers
     * ("The form is {"look_for": [2, 5]}; my answer: {"look_for": [1]}") is read by its answer, not by the form's example.
     */
    static JsonNode objectWith(String reply, String key) {
        if (reply == null) return null;
        JsonNode last = null;
        for (int at = reply.indexOf('{'); at >= 0; at = reply.indexOf('{', at + 1)) {
            try (JsonParser p = J.getFactory().createParser(reply.substring(at))) {
                JsonNode n = J.readTree(p);
                if (n != null && n.isObject() && n.has(key)) last = n;
            } catch (IOException | RuntimeException e) { /* no object begins here: the next brace */ }
        }
        return last;
    }

    /** A whole number as an answer wrote it, a number or a string of digits ("2"); null for anything else. */
    static Integer wholeNumber(JsonNode n) {
        if (n == null) return null;
        if (n.isNumber()) { double d = n.asDouble(); return d == Math.rint(d) && Math.abs(d) < 1_000_000 ? (int) d : null; }
        if (n.isTextual() && n.asText().strip().matches("\\d{1,6}")) return Integer.parseInt(n.asText().strip());
        return null;
    }

    /** What a short ask of the run's model came back with: what was read from it (null: nothing readable), its answer, its second answer when it was asked again (else null), and why nothing was read. */
    record Reply<T>(T read, String answer, String again, String why) { }

    /** The sentence a short ask is given when its first answer could not be read, and it is asked once more. */
    static final String AGAIN = "\n\nAnswer with the JSON alone, with no words before or after it.";

    /**
     * One short ask of the run's model, read by {@code read} (null: not readable); an answer that cannot be read is asked for once more, the
     * same ask with one sentence more ({@link #AGAIN}). A failed call or a decline is not asked again; a stop or a park goes through.
     */
    static <T> Reply<T> asked(Function<ArrayNode, String> say, String ask, Function<String, T> read) {
        String first;
        try { first = call(say, ask); }
        catch (Stopping.Requested stop) { throw stop; }
        catch (Declined d) { return new Reply<>(null, "", null, DECLINED); }   // a decline of this one short ask is no declined part of the run
        catch (RuntimeException e) { return new Reply<>(null, "", null, FAILED); }
        T got = read.apply(first);
        if (got != null) return new Reply<>(got, first, null, null);
        String again;
        try { again = call(say, ask + AGAIN); }
        catch (Stopping.Requested stop) { throw stop; }
        catch (Declined d) { return new Reply<>(null, first, "", DECLINED); }
        catch (RuntimeException e) { return new Reply<>(null, first, "", FAILED); }
        got = read.apply(again);
        if (got != null) return new Reply<>(got, first, again, null);
        return new Reply<>(null, first, again, first.isBlank() && again.isBlank() ? "it gave no answer, asked twice" : "it answered twice, neither time in the form asked for");
    }

    /** Why nothing was read when the run's model declined the ask, and when the call failed. */
    static final String DECLINED = "it declined to", FAILED = "the call to it failed";

    /** One call: {@code content} as the one user message; "" for no answer. */
    private static String call(Function<ArrayNode, String> say, String content) {
        ArrayNode msgs = J.createArrayNode();
        msgs.addObject().put("role", "user").put("content", content);
        String reply = say.apply(msgs);
        return reply == null ? "" : reply;
    }

    /**
     * The name where it stands whole in the words or the criteria (the entity searched, the subject after "in connection with"): "MCP
     * (the Model Context Protocol)" once its meaning is known, else the name as it is.
     */
    String asSaid(String name) {
        String m; synchronized (meanings) { m = name == null ? null : meanings.get(name.strip()); }
        return m == null || m.isEmpty() ? name : name + " (" + m + ")";
    }

    /**
     * Words or criteria the steps built, with the meaning of each initialism that stands inside a longer name or word in them ("MCP
     * Inspector", "MCP's parts", "the MCP-based server", "how MCPs connect", "the mcp server": the letters at the start of a word in any
     * case, with a plural, a possessive or a hyphenated tail) appended once at the end, "… (MCP: the Model Context Protocol)", the words
     * left as written; the form the real seeing model read rightly (2026-12-06). Not the letters inside another word ("AMCP"). Unchanged
     * where the meaning stands beside the letters already ({@link #asSaid}) or the words carry it, and when no meaning is known.
     */
    String withAsides(String text) {
        if (text == null || text.isEmpty()) return text == null ? "" : text;
        Map<String, String> known; synchronized (meanings) { known = new LinkedHashMap<>(meanings); }
        StringBuilder out = new StringBuilder(text);
        for (Map.Entry<String, String> e : known.entrySet()) {
            String letters = e.getKey(), meaning = e.getValue();
            if (meaning.isEmpty() || text.contains(letters + " (" + meaning + ")") || text.toLowerCase(Locale.ROOT).contains(meaning.replaceFirst("^(?i)the\\s+", "").toLowerCase(Locale.ROOT))) continue;
            if (Pattern.compile("(?i)(?<![A-Za-z0-9])" + Pattern.quote(letters) + "(?:s|['’]s|s['’])?(?![A-Za-z0-9])").matcher(text).find()) out.append(" (").append(letters).append(": ").append(meaning).append(')');
        }
        return out.toString();
    }

    /**
     * The ask: the letters, the question whole, the plan's sub-questions without their perspectives' labels, the lines of the findings that
     * say the letters when the step has them; worded so that a model that sees an address like "io.modelcontextprotocol/tasks" beside "MCP"
     * can say "the Model Context Protocol" (it did, on the real model, 2026-12-06).
     */
    static String meaningAsk(String initialism, String question, List<String> plan, String findingLines) {
        StringBuilder b = new StringBuilder("A research question uses the letters \"").append(initialism).append("\" as a short name. Read the whole question as someone who knows its field reads it: ")
                .append("its words, the names beside the letters, and every web address, package name or identifier in it, which often spells the full name out with its words run together. ")
                .append("Then write the full name that \"").append(initialism).append("\" stands for in this question.\n\nQUESTION:\n").append(question.strip());
        if (plan != null && !plan.isEmpty()) { b.append("\n\nTHE PARTS THE RESEARCH WAS SPLIT INTO:"); for (String s : plan) b.append("\n- ").append(s.strip()); }
        if (findingLines != null && !findingLines.isBlank()) b.append("\n\nWHAT THE RESEARCH FOUND, WHERE IT SAYS ").append(initialism).append(":\n").append(Fence.wrap("FINDINGS", findingLines)).append('\n').append(Fence.rule("FINDINGS"));
        return b.append("\n\nWrite the full name alone, on one line, as a sentence would name it, with \"the\" before it where English puts one. When nothing in these words points to a meaning, write: unknown").toString();
    }

    /** The lines of the findings that say the initialism as a word, at most twelve, each cut to 300 characters; "" for none. */
    static String linesSaying(String initialism, String findings, Collection<String> labels, boolean given) {
        if (findings == null || findings.isBlank()) return "";
        Pattern word = Pattern.compile("(?<![A-Za-z0-9])" + Pattern.quote(initialism) + "(?![A-Za-z0-9])");
        List<String> out = new ArrayList<>();
        for (String l : withoutLabels(PICTURE_PIECES.matcher(findings).replaceAll(""), labels, given).split("\n")) {
            if (out.size() >= 12) break;
            if (!l.isBlank() && word.matcher(l).find() && !l.startsWith("SUB-QUESTION: pictures")) out.add(Acquisitions.compress(l.strip(), 300));
        }
        return String.join("\n", out);
    }

    /** Why an answer was not taken when it said there is no meaning. */
    static final String COULD_NOT_TELL = "the run's model could not tell";
    /** Answers that say there is no meaning, whole, in lower case. */
    static final Set<String> NO_ANSWER = Set.of("none", "n/a", "na", "unknown", "unclear", "unsure", "uncertain", "not applicable", "not known", "not sure", "not clear", "not available",
            "no idea", "no answer", "no meaning", "nothing", "null", "nil", "undefined", "unspecified", "cannot tell", "can't tell", "cannot say", "can't say", "don't know", "i don't know", "i do not know");
    /** Words that say there is no meaning, wherever they stand in an answer. */
    static final Set<String> NO_ANSWER_WORDS = Set.of("none", "unknown", "unclear", "unsure", "uncertain", "undefined", "unspecified", "null", "nil");
    /** Verbs and hedges that make an answer a sentence about the letters, not the name they stand for. */
    static final Pattern SENTENCE_WORDS = Pattern.compile("(?i)\\b(?:is|are|was|were|stands?|refers?|means?|meant|probably|likely|perhaps|possibly)\\b");
    /** A word of a name: letters of any script, digits, hyphens, apostrophes and ampersands; or an abbreviation with its full stops ("U.S.", "St."). */
    static final Pattern NAME_WORD = Pattern.compile("[\\p{L}\\p{M}\\p{N}'’&-]+|(?:\\p{L}\\.)+\\p{L}?|\\p{L}{1,4}\\.");

    /** The marks a model may put around its whole answer, each as its opening and its closing. */
    static final List<String[]> WRAPPERS = List.of(new String[]{"**", "**"}, new String[]{"__", "__"}, new String[]{"\"", "\""}, new String[]{"“", "”"}, new String[]{"'", "'"},
            new String[]{"‘", "’"}, new String[]{"`", "`"}, new String[]{"*", "*"}, new String[]{"_", "_"});
    /** A last word whose full stop is an abbreviation's, not the answer's: initials ("U.S.") or a short form a name ends with ("Inc.", "Corp.", "Jr."). */
    static final Pattern ABBREVIATION = Pattern.compile("(?:\\p{L}\\.)+|(?i:inc|corp|ltd|co|plc|llc|jr|sr|st|dr|mt|bros|no|dept|univ|assn)\\.");

    /** What ends the name on an answer's line and begins an explanation of it: a spaced hyphen or dash, a comma, a colon, an opening bracket. */
    static final Pattern EXPLANATION = Pattern.compile("\\s[-–—]\\s|[,:(\\[（［]");

    /**
     * The answer as it is read: its first line, without a label ("Answer:"), a pair of quotes or marks around it, a closing full stop, or an
     * explanation after the name ("Model Context Protocol - an open standard" is "Model Context Protocol").
     */
    static String cleaned(String reply) {
        if (reply == null) return "";
        String s = "";
        for (String l : reply.strip().split("\\R")) if (!l.isBlank()) { s = l.strip(); break; }
        s = s.replaceFirst("^(?i)(?:answer|full name|meaning)\\s*:\\s*", "").strip();
        s = unwrapped(withoutClosingStop(s));
        Matcher e = EXPLANATION.matcher(s);
        if (e.find()) s = s.substring(0, e.start()).strip();
        return withoutClosingStop(unwrapped(withoutClosingStop(s)));
    }

    /** The answer without a pair of quotes or marks around the whole of it. */
    static String unwrapped(String s) {
        for (String[] w : WRAPPERS) if (s.length() > w[0].length() + w[1].length() && s.startsWith(w[0]) && s.endsWith(w[1])) return s.substring(w[0].length(), s.length() - w[1].length()).strip();
        return s;
    }

    /** A full stop at the end taken off, unless it closes an abbreviation. */
    static String withoutClosingStop(String s) {
        return s.endsWith(".") && !ABBREVIATION.matcher(s.substring(s.lastIndexOf(' ') + 1)).matches() ? s.substring(0, s.length() - 1).strip() : s;
    }

    /** The small words a name holds between the words its letters begin: "the Americans with Disabilities Act". */
    static final Set<String> SMALL_WORDS = Set.of("the", "a", "an", "of", "and", "&", "for", "with", "in", "on", "at", "to", "by", "from", "de", "du", "des", "la", "le", "les", "del", "della", "der", "den", "van", "von", "y", "e", "et", "und");
    /** Words of no answer or of refusal: an answer that holds one is taken only when its letters begin its words. */
    static final Set<String> REFUSAL_WORDS = Set.of("no", "not", "none", "cannot", "can't", "unknown", "unclear", "unsure", "uncertain", "provided", "given", "meaning", "question", "undefined", "unspecified", "null", "nil");

    /**
     * Whether the initialism's letters begin words of the answer, in their order, with only small words between ({@link #SMALL_WORDS}):
     * "the Model Context Protocol", "the Americans with Disabilities Act", "Department of Defense", "the U.S. Navy" (each letter of an
     * abbreviation begins a word). Words before the first and after the last are no matter.
     */
    static boolean lettersBeginWords(String initialism, String answer) {
        String letters = initialism.replaceAll("[^A-Za-z]", "").toLowerCase(Locale.ROOT);
        if (letters.isEmpty()) return false;
        List<String> words = new ArrayList<>();
        for (String w : Normalizer.normalize(answer, Normalizer.Form.NFD).replaceAll("\\p{M}+", "").toLowerCase(Locale.ROOT).split("[\\s\\-–—/]+")) {
            if (w.isEmpty()) continue;
            if (w.matches("(?:\\p{L}\\.)+\\p{L}?")) { for (String part : w.split("\\.")) if (!part.isEmpty()) words.add(part); }
            else words.add(w);
        }
        for (int start = 0; start < words.size(); start++) {
            int k = 0, i = start;
            while (k < letters.length() && i < words.size()) {
                String w = words.get(i);
                if (w.charAt(0) == letters.charAt(k)) { k++; i++; }
                else if (k > 0 && SMALL_WORDS.contains(w)) i++;
                else break;
            }
            if (k == letters.length()) return true;
        }
        return false;
    }

    /**
     * Why an answer is not taken as the letters' meaning, "" when it is. The name is what stands before an explanation on the answer's first
     * line ({@link #cleaned}). Taken only when all hold: no word or phrase that says there is none ("unknown", "none", "n/a", "not
     * applicable"); one meaning (no "or", no slash); words of letters of any script, digits, hyphens, apostrophes and ampersands (a full
     * stop only in an abbreviation); one to eight words; not the letters themselves in any case ("mcp", "the HMS Erebus" for HMS); not a
     * sentence about the letters ("It stands for …"); and the letters beginning its words in their order ({@link #lettersBeginWords}) — or,
     * where they do not, at most three words, none a word of no answer or of refusal ({@link #REFUSAL_WORDS}), with the letters standing
     * in its letters in their order: "the metacarpophalangeal joint" is taken (M, C, P), "Not provided in the question" and "every picture
     * shown" are not. An answer wholly in another script than the letters' is not taken: a
     * Latin initialism's name written in kanji, say, has nothing the letters can be read against.
     */
    static String notAMeaning(String initialism, String reply) {
        String s = cleaned(reply);
        if (s.isEmpty()) return "the run's model gave no answer";
        String lower = s.toLowerCase(Locale.ROOT);
        String[] words = s.split("\\s+");
        for (String w : words) if (NO_ANSWER_WORDS.contains(w.toLowerCase(Locale.ROOT).replaceAll("[.'’]+$", ""))) return COULD_NOT_TELL;
        if (NO_ANSWER.contains(lower.replaceAll("[.!]+$", ""))) return COULD_NOT_TELL;
        if (s.contains("/") || Pattern.compile("(?i)(?<![\\p{L}])or(?![\\p{L}])").matcher(s).find()) return "the answer gives more than one meaning";
        for (String w : words) if (!NAME_WORD.matcher(w).matches()) return "the answer holds more than a name's letters";
        if (words.length > 8) return "the answer is more than eight words";
        if (Pattern.compile("(?i)(?<![A-Za-z0-9])" + Pattern.quote(initialism) + "(?![A-Za-z0-9])").matcher(s).find()) return "the answer holds the letters themselves";
        if (SENTENCE_WORDS.matcher(s).find()) return "the answer is a sentence, not a name";
        if (initialism.matches(".*[A-Za-z].*") && !s.matches(".*[A-Za-z].*")) return "the answer is in another script than the letters";
        if (lettersBeginWords(initialism, s)) return "";
        if (words.length > 3) return "the letters do not begin the answer's words";
        for (String w : words) if (REFUSAL_WORDS.contains(w.toLowerCase(Locale.ROOT).replaceAll("[.'’]+$", ""))) return "the letters do not begin the answer's words";
        String letters = initialism.replaceAll("[^A-Za-z]", "").toLowerCase(Locale.ROOT), in = Normalizer.normalize(lower, Normalizer.Form.NFD).replaceAll("[^a-z]", "");
        int at = 0; for (char c : letters.toCharArray()) { at = in.indexOf(c, at); if (at < 0) return "the letters do not begin the answer's words, nor stand in it in their order"; at++; }
        return "";
    }

    /** The meaning in the run's model's answer, as {@link #cleaned} reads it, when {@link #notAMeaning} takes it; "" otherwise. */
    static String meaningFrom(String initialism, String reply) { return notAMeaning(initialism, reply).isEmpty() ? cleaned(reply) : ""; }

    /** The worker's paragraph about the two tools. */
    static String register() {
        return "PICTURES: image_search finds pictures on the web for words you build from what the run knows — an event's name, a person's name, a place — each with the page it stands on. "
                + "image_judge has the model that sees pictures say whether each shows what you name (yes, no or unsure, with one sentence why); a picture it says yes to is kept on the shelves and is evidence: "
                + "note it as you note a page — claim: what it shows, source: the picture's address as image_judge printed it, quote: the verdict's sentence. "
                + "At most " + SEARCHES_PER_SUB + " searches on your sub-question and " + JUDGE_AT_MOST + " pictures a judge call; a picture is worth the turn when the question is about a person, a place or an event. "
                + "image_judge takes an optional reference, a kept picture's entry id or /images/ address that shows the person: the candidates are then judged beside it, for the same one.\n\n";
    }

    /** The two tools for one worker, sharing what its searches found so a judge can name a candidate by its address. */
    List<Tool> toolsFor(String sub) {
        Map<String, Images.Found> found = new LinkedHashMap<>();
        AtomicInteger here = new AtomicInteger();
        return List.of(new SearchTool(sub, found, here), new JudgeTool(sub, found));
    }

    /** image_search: the worker's words to the engines; the candidates numbered with their pages and addresses. */
    private final class SearchTool implements Tool {
        private final String sub; private final Map<String, Images.Found> found; private final AtomicInteger here;
        SearchTool(String sub, Map<String, Images.Found> found, AtomicInteger here) { this.sub = sub; this.found = found; this.here = here; }
        @Override public String name() { return SEARCH; }
        @Override public String description() {
            return "Find pictures on the web for words: an event's name, a person's name, a place, a thing. Each candidate comes with the page it stands on, its size and the engine that found it; "
                    + "the pictures the library already keeps come first. Nothing is kept by a search. At most " + SEARCHES_PER_SUB + " calls on this sub-question.";
        }
        @Override public ObjectNode parametersSchema(ObjectMapper j) {
            ObjectNode p = j.createObjectNode(); p.put("type", "object");
            ObjectNode props = p.putObject("properties");
            props.putObject("query").put("type", "string").put("description", "the words, as a person would type them into an image search");
            props.putObject("count").put("type", "integer").put("description", "how many candidates, at most " + FIND_COUNT);
            p.putArray("required").add("query");
            return p;
        }
        @Override public String execute(JsonNode args) {
            String words = args.path("query").asText("").strip();
            if (words.isEmpty()) return "ERROR: query is needed: the words to find pictures for.";
            if (here.get() >= SEARCHES_PER_SUB) return "ERROR: image_search has been called " + SEARCHES_PER_SUB + " times on this sub-question, its most. Judge what it found with image_judge, or go on without pictures.";
            here.incrementAndGet(); searches.incrementAndGet(); searched.add(words.toLowerCase(Locale.ROOT));
            int count = Math.min(Math.max(args.path("count").asInt(FIND_COUNT), 1), FIND_COUNT);
            Images.Result r = Images.find(store, words, count);
            StringBuilder b = new StringBuilder(r.said(words));
            if (r.found().isEmpty()) return b.append(r.answered().isEmpty() ? " No picture search answered; go on without pictures." : " Try other words.").toString();
            int i = 0;
            for (Images.Found f : r.found()) {
                i++; found.put(f.image(), f);
                b.append('\n').append(i).append(". ").append(f.said()).append("\n   page: ").append(f.page() == null || f.page().isBlank() ? "(none given)" : f.page()).append("\n   picture: ").append(f.image());
                if (Images.SHELVES.equals(f.source())) { String web = Images.locatorOf(store, f.image()); if (web != null) b.append(" (on the shelves already; its address on the web, to note it by: ").append(web).append(')'); }
            }
            b.append("\n\nTo use any as evidence, call image_judge with criteria (what the picture should show, in words) and images (the picture addresses above, at most ").append(JUDGE_AT_MOST)
             .append("). A picture judged yes is kept on the shelves and becomes a source you note.");
            ObjectNode o = J.createObjectNode(); o.put("sub", sub); o.put("words", words); o.put("found", r.found().size()); o.put("engines", String.join(", ", r.answered()));
            event.accept("picture_search", o);
            return b.toString();
        }
    }

    /** image_judge: the criteria and the candidates to the seeing model; a yes kept and said as a source. */
    private final class JudgeTool implements Tool {
        private final String sub; private final Map<String, Images.Found> found;
        JudgeTool(String sub, Map<String, Images.Found> found) { this.sub = sub; this.found = found; }
        @Override public String name() { return JUDGE; }
        @Override public String description() {
            return "Have the model that sees pictures judge candidates from image_search against your criteria: does each show what you name? Yes, no or unsure, with one sentence why. "
                    + "A picture judged yes is kept on the shelves with its page and its verdict and becomes a source of this research: note it by the address printed. At most " + JUDGE_AT_MOST + " pictures a call.";
        }
        @Override public ObjectNode parametersSchema(ObjectMapper j) {
            ObjectNode p = j.createObjectNode(); p.put("type", "object");
            ObjectNode props = p.putObject("properties");
            props.putObject("criteria").put("type", "string").put("description", "what the picture should show, in words: a person by name, an event, a place, a thing");
            ObjectNode imgs = props.putObject("images"); imgs.put("type", "array").put("description", "the picture addresses image_search listed, at most " + JUDGE_AT_MOST); imgs.putObject("items").put("type", "string");
            props.putObject("reference").put("type", "string").put("description", "optional: a kept picture (its entry id or /images/ address) that shows the person or thing; each candidate is then judged beside it, for the same one");
            p.putArray("required").add("criteria").add("images");
            return p;
        }
        @Override public String execute(JsonNode args) {
            String criteria = args.path("criteria").asText("").strip();
            if (criteria.isEmpty()) return "ERROR: criteria is needed: what the pictures should show, in words.";
            List<Images.Found> pick = new ArrayList<>();
            JsonNode imgs = args.path("images");
            if (imgs.isTextual()) { for (String s : imgs.asText().split("[\\s,]+")) if (!s.isBlank()) pick.add(candidate(s)); }
            else for (JsonNode n : imgs) { String s = n.isTextual() ? n.asText() : n.path("image").asText(""); if (!s.isBlank()) pick.add(candidate(s)); }
            pick.removeIf(f -> f == null);
            if (pick.isEmpty()) return "ERROR: images is needed: the picture addresses image_search listed.";
            if (pick.size() > JUDGE_AT_MOST) pick = new ArrayList<>(pick.subList(0, JUDGE_AT_MOST));
            if (eyes == null) return ModelEntries.noEyes() + " This run goes on without pictures: note what the pages say instead.";
            // a reference the worker names, else the portrait this run confirmed for the person the criteria name: the candidates are judged beside it
            Pass pass = new Pass(entityOf(criteria));
            String named = args.path("reference").asText("").strip();
            if (!named.isEmpty()) { try { pass.reference(referenceFor(named)); } catch (IOException e) { return "ERROR: the reference " + named + " is not a kept picture: " + e.getMessage(); } }
            else { Picture known = personReference.get(pass.entity().toLowerCase(Locale.ROOT)); if (known != null) { try { pass.reference(referenceFor(known)); } catch (IOException e) { /* the portrait's file is gone: the candidates are judged by the words */ } } }
            int[] yes = {0}, judgedHere = {0}, same = {0}; StringBuilder b = new StringBuilder(); int[] i = {0};
            judgeAll(criteria, pick, pass, l -> {
                i[0]++;
                if (l.skipped() != null) { b.append('\n').append(i[0]).append(". ").append(l.title()).append(": skipped, ").append(l.skipped()).append('.'); return; }
                if (l.sameAs() != null) { same[0]++; b.append('\n').append(i[0]).append(". ").append(l.title()).append(": the same picture as ").append(l.sameAs()).append('.'); return; }
                Images.Judged j = l.judged();
                judgedHere[0]++;
                b.append('\n').append(i[0]).append(". ").append(j.said());
                if (!j.yes()) return;
                yes[0]++;
                Picture p = keep(l, sub, "the worker asked for pictures of " + criteria);
                if (p == null) b.append(" Not kept: ").append(lastKeepProblem.get());
                else { b.append(" KEPT as ").append(p.kept().id()).append("; note it with source: ").append(p.locator()).append(j.found().page() == null || j.found().page().isBlank() ? "" : " (its page: " + j.found().page() + ")").append('.'); seed(pass, p); }
            });
            String head = "Judged against \"" + criteria + "\" by " + eyes.name() + " (" + eyes.model() + ")" + pass.said() + ": " + yes[0] + " of " + judgedHere[0] + (yes[0] == 1 ? " shows" : " show") + " it."
                    + (same[0] == 0 ? "" : " " + same[0] + (same[0] == 1 ? " candidate was" : " candidates were") + " the same picture as one already judged.");
            String tail = yes[0] == 0 ? "" : "\n\nNote each kept picture now: note(claim: what it shows, source: the picture address printed above, quote: the verdict's sentence).";
            return head + b + tail;
        }
        private Images.Found candidate(String address) {
            String a = address.strip();
            Images.Found f = found.get(a);
            if (f != null) return f;
            if (a.startsWith("/images/")) { Images.Shelved s = Images.entryFor(store, a); return s == null ? null : s.asFound(); }
            return a.matches("(?i)^https?://.+") ? new Images.Found(a, "", "", "the worker", 0, 0, "") : null;
        }
    }

    private final ThreadLocal<String> lastKeepProblem = ThreadLocal.withInitial(() -> "");

    /**
     * One candidate as a judge pass saw it: its bytes when they came, the verdict when it was judged, or {@code sameAs} — a few words naming
     * the picture it is the same as (the same address a query string apart, the same bytes under another address, one kept this run), so
     * it is said and not judged again.
     */
    record Looked(Images.Found found, Images.Fetched got, Images.Judged judged, String sameAs, String skipped, String namedBy, String beside, LikenessHelper.Measure measure) {
        Looked(Images.Found found, Images.Fetched got, Images.Judged judged, String sameAs) { this(found, got, judged, sameAs, null, Images.BY_NONE, "", null); }
        Looked(Images.Found found, Images.Fetched got, Images.Judged judged, String sameAs, String skipped) { this(found, got, judged, sameAs, skipped, Images.BY_NONE, "", null); }
        Looked(Images.Found found, Images.Fetched got, Images.Judged judged, String sameAs, String skipped, String namedBy, String beside) { this(found, got, judged, sameAs, skipped, namedBy, beside, null); }
        String title() { return found.title() == null || found.title().isBlank() ? found.image() : "\"" + found.title() + "\""; }
    }

    /**
     * One judge pass's state: the entity the criteria name, and the reference the candidates are judged beside once there is one — a picture
     * the worker named, the portrait this run confirmed earlier for the person, or the first yes of this very pass when the entity is a person
     * ("that person's image is found and it uses that to find other images of said person"). {@code against} counts the candidates judged beside it.
     */
    final class Pass {
        private final String entity;
        private Images.Reference reference; private String referenceId = "";
        int against = 0;
        /** Set by a caller that wants one picture: {@link #judgeAll} judges no further candidate once it is. */
        volatile boolean enough = false;
        Pass(String entity) { this.entity = entity == null ? "" : entity; }
        String entity() { return entity; }
        Images.Reference reference() { return reference; }
        void reference(Images.Reference r) { reference = r; referenceId = r == null ? "" : r.id(); }
        /** " (N of them beside the picture kept as <id>)" for the log and the tool's answer; "" when none was. */
        String said() { return against == 0 ? "" : " (" + against + " of them beside the picture kept as " + referenceId + (Vision.seesTwo(eyes) ? "" : ", by its description, since the model takes one picture at a time") + ")"; }
    }

    /** The entity a criteria names: the words before ", in connection with" and before a bracket. */
    static String entityOf(String criteria) { return criteria == null ? "" : criteria.replaceFirst(",\\s*in connection with .*$", "").replaceFirst("\\s*\\(.*$", "").strip(); }

    /**
     * Whether a name reads as a person's by its shape: two or three capitalised words, none an organisation's word or an event's, no digit.
     * Where the run's model chose a name it says whether it is a person ({@link #personOf}); this reading still decides for a name no choice
     * was made for (a worker's own criteria, a run with no model to ask) and for what a kept entry of another run shows ({@link
     * #keptAsAThing}). The judge's own words decide whether a kept picture of the person is a likeness ({@link #seed}).
     */
    static boolean isPersonName(String name) {
        if (name == null) return false;
        String[] w = name.strip().split("\\s+");
        if (w.length < 2 || w.length > 3) return false;
        for (String x : w) { if (!x.matches("^[A-Z][\\p{L}'’.-]+$") && !x.matches("^(?:de|van|von|da|di|del|la|le|bin|ibn|al)$")) return false; if (CrossLinks.ORG_WORDS.contains(x) || EVENT_WORDS.matcher(x).matches() || DEMONYMS.contains(x)) return false; }
        return !name.matches(".*\\d.*");
    }

    /** What the judge's sentence must say for a kept yes to be the person's likeness: a face or likeness compared, or a label, caption or title naming them. */
    static final Pattern LIKENESS_WHY = Pattern.compile("(?i)\\b(face|faces|facial|likeness|portrait|resembl\\w*|features|moustache|beard|label|labelled|labeled|caption|captioned|titled|title|named|names|name)\\b");

    /**
     * Whether a name is a person's: for a name the run's model chose, what it said ("people", 2026-12-06: "New Zealand" and "Streamable HTTP"
     * were judged as "the same person" on two capitalised words); for any other name, the reading by its shape ({@link #isPersonName}).
     */
    boolean personOf(String name) {
        Boolean said = name == null ? null : peopleSaid.get(name.strip().toLowerCase(Locale.ROOT));
        return said != null ? said : isPersonName(name);
    }

    /** A kept yes for a person whose verdict rested on a likeness or a label becomes the reference for the rest of the pass and for the run's later searches for that person. */
    void seed(Pass pass, Picture p) {
        if (pass.reference() != null || !personOf(pass.entity()) || !p.judged().yes() || !LIKENESS_WHY.matcher(p.judged().why()).find()) return;
        try { pass.reference(referenceFor(p)); personReference.putIfAbsent(pass.entity().toLowerCase(Locale.ROOT), p); } catch (IOException e) { /* the picture stays evidence; nothing is judged beside it */ }
    }

    /** The reference a kept picture of this run is: its bytes from the library's copy, no description (the judge sees it), its entry. */
    Images.Reference referenceFor(Picture p) throws IOException {
        Images.Fetched got = Images.bytesOf(store, p.kept().url(), false);
        return new Images.Reference(got.bytes(), got.contentType(), "", "", p.kept());
    }

    /**
     * The reference a worker names: a kept picture's entry id or /images/ address. Read, stamped and handed out under the removals' lock
     * (2026-12-06), so a removal either sees the stamp or has acted before the bytes are read.
     */
    Images.Reference referenceFor(String named) throws IOException {
        return Removal.withoutARemoval(store, () -> {
            Images.Fetched got = Images.bytesOf(store, named, false);
            if (RemovedTile.is(got.bytes())) throw new Images.Removed(Images.REMOVED_SAID);   // a removed picture's address: no reference
            Images.Shelved s = Images.byHash(store, Images.sha256(got.bytes()));
            if (s != null) { PictureStamps.stamp(store, s.id()); held(s.id()); }   // handed out to this run: a removal now replaces it, never deletes it
            return new Images.Reference(got.bytes(), got.contentType(), "", "", s == null ? null : new Images.Kept(s.raw(), s.id(), s.file(), s.url(), s.cited(null)));
        });
    }

    /**
     * The hold this run has on the pictures it keeps or is handed, when it is a run with no record of its own on the shelves (no trace):
     * a removal reads it while the run's process lives ({@link PictureStamps}); null for a run whose trace names its pictures.
     */
    private volatile PictureStamps.Hold hold;
    void holdIn(PictureStamps.Hold h) { this.hold = h; }
    void held(String entryId) { PictureStamps.Hold h = hold; if (h != null) h.hold(entryId); }
    /** The run ended: it holds nothing any more. */
    void release() { PictureStamps.Hold h = hold; if (h != null) h.release(); }

    /** The kept portraits of this run, by the person's name in lower case: the references for the run's later searches for them. */
    private final Map<String, Picture> personReference = new ConcurrentHashMap<>();

    /**
     * Every candidate to the seeing model, one call each, the tokens of each call added to the run's tally — each PICTURE once: the same
     * address a query string apart, the same bytes under another address (a coin came through two engines and was judged and kept twice,
     * 2026-11-08) and a picture kept this run are said as the same and not judged again. Asked as a run asks ({@link Images#SHOWS_RULE});
     * beside the pass's reference, when it has one, for the same person or thing ({@link Images#judgeAgainst}, or by the reference's
     * description for a model that takes one picture at a time). {@code onJudged} sees each candidate as it is judged, so a caller can keep a
     * yes before the next candidate and make it the reference.
     */
    List<Looked> judgeAll(String criteria, List<Images.Found> pick, Pass pass, Consumer<Looked> onJudged) {
        List<Looked> out = new ArrayList<>();
        Map<String, Looked> bySha = new HashMap<>(); Set<String> addresses = new HashSet<>();
        // with a reference and the likeness helper up, every candidate is fetched and measured first, and the model sees the best-measured first (0.7.0)
        Map<Images.Found, Images.Fetched> fetched = new HashMap<>(); Map<Images.Found, LikenessHelper.Measure> measures = new HashMap<>();
        List<Images.Found> order = pick;
        if (pass != null && pass.reference() != null && LikenessHelper.scorer() != null) {
            List<Images.Scored> scored = new ArrayList<>();
            for (Images.Found f : pick) {
                Images.Fetched got = null;
                try { got = Images.fetch(store, f); } catch (Stopping.Requested stop) { throw stop; } catch (Exception e) { /* fetched again below, where the problem is said */ }
                if (got != null) fetched.put(f, got);
                LikenessHelper.Measure m = got != null && Images.looksAtable(got) ? Images.measure(pass.reference(), got.bytes(), got.contentType()) : null;
                if (m != null) measures.put(f, m);
                scored.add(new Images.Scored(f, got, m));
            }
            order = new ArrayList<>(); for (Images.Scored s : Images.inMeasuredOrder(scored)) order.add(s.found());
        }
        for (Images.Found f : order) {
            if (pass != null && pass.enough) break;   // the caller has the one picture it wanted: the rest are not judged
            Looked l;
            if (!addresses.add(Images.imageKey(f.image()))) l = new Looked(f, null, null, "one judged already in this call, the same address a query string apart");
            else {
                Images.Fetched got = fetched.get(f); String problem = null;
                try { if (got == null) got = Images.fetch(store, f); }
                catch (Stopping.Requested stop) { throw stop; }
                catch (Exception e) { problem = e.getMessage() == null ? "the picture could not be fetched" : e.getMessage().startsWith("the picture") ? e.getMessage() : "the picture could not be fetched: " + e.getMessage(); }
                if (problem != null) l = new Looked(f, null, new Images.Judged(f, Images.Verdict.UNJUDGED, problem, eyes.model(), criteria), null);
                else if (!Images.looksAtable(got)) l = new Looked(f, got, null, null, Images.notLookable(got));   // an SVG, a PDF: nothing goes to the model
                else if (RemovedTile.is(got.bytes())) l = new Looked(f, got, null, null, Images.TILE_SAID);   // the library's own tile, fetched back from a page that showed it: never kept
                else if (Images.begun(store, got)) l = new Looked(f, got, null, null, IndexRewrites.BEGUN_SAID);   // a picture whose removal is not finished: passed over, said as that
                else if (Images.removed(store, got)) l = new Looked(f, got, null, null, Images.REMOVED_SAID);   // a picture the owner removed: passed over, on the trace, before any call
                else if (pass.reference() != null && personOf(pass.entity()) && f.image().startsWith("/images/") && keptAsAThing(f, pass.entity()) != null)   // a kept picture of a thing or a place is no candidate for a person (two calls answering "a person vs an artefact", J-0009)
                    l = new Looked(f, got, null, null, "kept as a picture of " + keptAsAThing(f, pass.entity()) + ", not a person; not judged for " + pass.entity());
                else {
                    String sha = Images.sha256(got.bytes());
                    Picture held = keptThisRun(sha);
                    Looked earlier = bySha.get(sha);
                    if (held != null) l = new Looked(f, got, null, "\"" + held.title() + "\", kept as " + held.kept().id());
                    else if (earlier != null) l = new Looked(f, got, null, earlier.title() + ", judged already in this call");
                    else if (pass.reference() != null && Images.sha256(pass.reference().bytes()).equals(sha)) l = new Looked(f, got, null, "the reference itself, kept as " + pass.reference().id());
                    else {
                        DriveClient.forgetUsage();
                        boolean own = eyes != null && eyes.hosted();   // a hosted seeing entry's calls go on the run's tally as pictures (tally), not into the research run's count too
                        if (own) DriveClient.meteredByCaller(true);
                        Images.Judged j; String by = Images.BY_NONE, beside = "";
                        try {
                            if (pass.reference() != null) {
                                boolean person = personOf(pass.entity());
                                String what = person ? "person (" + pass.entity() + ")" : pass.entity().isEmpty() ? "thing" : pass.entity();
                                String name = person ? pass.entity() : null;   // the machine-read naming (a title, an address) outranks the model's face reading
                                j = Vision.seesTwo(eyes) ? Images.judgeAgainst(eyes, pass.reference(), Images.SAME, what, name, f, got.bytes(), got.contentType()) : Images.judgeByWords(eyes, pass.reference(), Images.SAME, what, name, f, got.bytes(), got.contentType());
                                pass.against++; by = Images.namedBy(f, name); beside = pass.reference().id();
                                j = Images.measured(j, measures.get(f), Images.SAME, person, name);   // the helper's number first: a face score outranks the model's reading either way, unless the picture's own words name the person
                            } else j = Images.judge(eyes, criteria, f, got.bytes(), got.contentType(), true);
                        } finally { if (own) DriveClient.meteredByCaller(false); }
                        long[] u = DriveClient.lastUsage();
                        if (u != null) synchronized (usage) { usage[0] += u[0]; usage[2] += u.length > 1 ? u[1] : 0; }
                        judgedCount.incrementAndGet();
                        l = new Looked(f, got, j, null, null, by, beside, measures.get(f));
                        bySha.put(sha, l);
                        // every judged candidate on the trace — a plain no is the most common outcome, and the only way to read a run afterwards (J-0008: why a photograph was not kept could not be told); a yes that is kept writes its own line with kept
                        if (!j.yes()) event.accept("picture", traced(l, pass.entity(), criteria, "", ""));
                    }
                }
            }
            if (l.skipped() != null) { ObjectNode o = traced(l, pass.entity(), criteria, "", ""); o.put("skipped", l.skipped()); event.accept("picture", o); }   // a skip is on the trace too, with its reason (a kept thing in a person pass, an SVG)
            out.add(l);
            if (onJudged != null) onJudged.accept(l);
        }
        return out;
    }

    /**
     * What a shelf candidate's own entry says it shows, when that is a thing or a place and not the person: the entity of the criteria it was
     * judged yes against ("Antikythera" from "Antikythera, in connection with Valerios Stais"), when that entity is no person's name and not
     * the person asked for; null when the entry says nothing of the kind, or says a person.
     */
    String keptAsAThing(Images.Found f, String person) {
        Images.Shelved s = Images.entryFor(store, f.image());
        if (s == null || s.verdict() != Images.Verdict.YES || s.criteria() == null || s.criteria().isBlank()) return null;
        String shows = entityOf(s.criteria()).replaceFirst("^the same ", "");
        if (shows.isEmpty() || isPersonName(shows) || shows.equalsIgnoreCase(person) || shows.toLowerCase(Locale.ROOT).contains(person.toLowerCase(Locale.ROOT))) return null;
        return shows;
    }

    /** The picture kept this run whose bytes have this hash; null for none. A kept file is named by the hash's first sixteen hex digits. */
    Picture keptThisRun(String sha) {
        String name = "/" + sha.substring(0, 16) + ".";
        for (Picture p : kept) if (p.kept().file().contains(name)) return p;
        return null;
    }

    /** One judged candidate's trace line: the sub-question or entity, the criteria, the picture, its verdict and why, where its text names the person, the reference it was judged beside, and kept or not. */
    static ObjectNode traced(Looked l, String sub, String criteria, String kept, String notKept) {
        Images.Judged j = l.judged();
        ObjectNode o = J.createObjectNode();
        o.put("sub", sub); o.put("criteria", j == null ? criteria : j.criteria()); o.put("image", l.found().image()); o.put("page", l.found().page()); o.put("title", l.found().title()); o.put("source", l.found().source());
        if (j != null) { o.put("verdict", j.verdict().word()); o.put("why", j.why()); o.put("model", j.model()); }
        o.put("named_by", l.namedBy() == null ? Images.BY_NONE : l.namedBy()); o.put("beside", l.beside() == null || l.beside().isBlank() ? "none" : l.beside());
        if (l.measure() != null) o.put("likeness", l.measure().said());
        o.put("kept", kept == null ? "" : kept); if (notKept != null && !notKept.isBlank()) o.put("not_kept", notKept);
        return o;
    }

    /** A yes kept on the shelves on the bytes it was judged by, with its verdict, filed as the run's evidence and written to the trace; null when it could not be kept (the reason in {@link #lastKeepProblem}). */
    Picture keep(Images.Judged j, Images.Fetched got, String sub, String why) { return keep(new Looked(j.found(), got, j, null), sub, why); }

    /** The same, from the candidate as the pass saw it, so the trace line carries where its text names the person and what it was judged beside. */
    Picture keep(Looked l, String sub, String why) { return keep(l, sub, why, ""); }

    /** The same, for a picture asked for a section of the report: {@code section} is the sub-question or the heading it belongs to. */
    Picture keep(Looked l, String sub, String why, String section) {
        Images.Judged j = l.judged(); Images.Fetched got = l.got();
        ObjectNode o = traced(l, sub, j.criteria(), "", "");
        o.put("why_searched", why); o.put("verdict_why", j.why()); if (section != null && !section.isEmpty()) o.put("section", section);
        Removal.keptWithoutTheLock();   // what an earlier keep of this thread left is not this one's
        try {
            Images.Kept k = Images.keep(store, j.found(), got, j.why(), "", j);
            HeldBack.kept(store, k.raw(), letIn, since);   // a run that let something in: the picture is held back with what it filed
            held(k.id());
            Picture p = new Picture(k, j, sub, why, section == null ? "" : section);
            kept.add(p);
            o.put("kept", k.id()); o.put("file", k.file()); o.put("url", k.url());
            unlocked(o);
            event.accept("picture", o);
            return p;
        } catch (IOException e) {
            lastKeepProblem.set(e.getMessage());
            o.put("kept", ""); o.put("not_kept", e.getMessage());
            unlocked(o);
            event.accept("picture", o);
            return null;
        }
    }

    /** A keep that went on without the removals' lock (it could not be had in five seconds) says so on its trace line: {@code removals_lock}. */
    static void unlocked(ObjectNode o) {
        String why = Removal.keptWithoutTheLock();
        if (!why.isEmpty()) o.put("removals_lock", "kept without the removals' lock: " + why);
    }

    // ---- the writer's ask ----

    /** The writer's paragraph about {@link #FOR}: where a picture earns its place, and what to do with the answer. */
    static String writerRegister() {
        return " PICTURES FOR THE REPORT: picture_for brings a picture a section needs — the thing the section describes: a mechanism's diagram, a map of the place, the object itself, the person, a chart that exists. "
                + "Ask for one where the reader needs to see the thing, one a section and at most " + FOR_AT_MOST + " in the report, before you write that section; put the line it answers on a line of its own under the paragraph it belongs to, "
                + "and cite it by the number it gives. A section of argument stands on its words.";
    }

    static final String LIBRARY = "the library", WRITER = "the writer";

    /** What one ask came to: the words searched and the criteria judged, the counts, the picture kept (null for none), and the sentence that says it. */
    record Asked(String words, String criteria, int found, int judged, Picture picture, String said) { }

    /**
     * One ask for a picture a section needs, the library's ({@link #sections}) or the writer's ({@link PictureForTool}): the question's
     * subject joins the words unless they carry it, a kind the words do not say joins the search and not the criteria; the candidates are
     * judged in the ask's connection under the run's own rule ({@link Images#SHOWS_RULE}: a diagram must show this mechanism's gearing, not
     * any gears), the first yes is kept with the section it belongs to and no further candidate goes to the model; the trace carries the ask
     * ({@code picture_for}, with who asked).
     */
    Asked askFor(String by, String section, String what, String kind, String subject) {
        String subj = subject == null ? "" : subject.strip();
        boolean carries = subj.isEmpty() || what.toLowerCase(Locale.ROOT).contains(subj.toLowerCase(Locale.ROOT));
        String kindWord = kind.equals("any") || kind.equals("photo") || what.toLowerCase(Locale.ROOT).contains(kind) ? "" : " " + kind;
        String bareWords = (carries ? what : what + " " + subj) + kindWord;
        String bareCriteria = carries ? what : what + ", in connection with " + subj;
        // a subject that is an initialism is given its meaning, in the words searched and in the criteria judged (2026-12-06): beside the
        // letters where they stand whole, appended at the end where they stand inside a longer name or word ("the MCP-based server")
        meaningOf(subj, "");
        String subjSaid = asSaid(subj);
        String words = withAsides((carries ? what : what + " " + subjSaid) + kindWord), criteria = withAsides(carries ? what : what + ", in connection with " + subjSaid);
        Images.Result r = Images.find(store, words, FOR_COUNT);
        searches.incrementAndGet(); searched.add(bareWords.toLowerCase(Locale.ROOT));
        Pass pass = new Pass(entityOf(bareCriteria));
        Picture[] got = {null}; int[] judgedHere = {0};
        String named = WRITER.equals(by) ? "'" + section + "'" : "on \"" + section + "\"";
        String why = by + " asked for " + what + " for the section " + named;
        judgeAll(criteria, r.found(), pass, l -> {
            if (l.judged() == null) return;
            judgedHere[0]++;
            if (!l.judged().yes()) return;
            Picture p = keep(l, "a picture for the section " + named, why, section);
            if (p != null) { got[0] = p; pass.enough = true; forSections.add(p.kept().url()); }
        });
        String said = r.found().isEmpty() ? r.said(words) : r.found().size() + " found for \"" + words + "\"" + (r.answered().isEmpty() ? "" : " through " + String.join(" and ", r.answered())) + ", " + judgedHere[0] + " judged against \"" + criteria + "\"";
        tracedAsk(by, section, what, kind, words, criteria, judgedHere[0], got[0] == null ? "" : got[0].kept().id(), got[0] == null ? "none" : "kept as " + got[0].kept().id());
        return new Asked(words, criteria, r.found().size(), judgedHere[0], got[0], said);
    }

    /** The trace's line for one ask, whatever came of it: who asked, the section, what, the words and criteria, the counts, the outcome. */
    void tracedAsk(String by, String section, String what, String kind, String words, String criteria, int judged, String kept, String outcome) {
        ObjectNode o = J.createObjectNode();
        o.put("by", by); o.put("section", section); o.put("what", what); o.put("kind", kind); o.put("words", words); o.put("criteria", criteria); o.put("judged", judged); o.put("kept", kept); o.put("outcome", outcome);
        event.accept("picture_for", o);
    }

    /**
     * The tool for the writer: {@code subject} is the question's own subject, which joins the search words and the judge's criteria;
     * {@code register} makes a kept picture a source of the run and answers the number the writer cites it by.
     */
    PictureForTool pictureFor(String subject, Researcher.Budget budget, Function<Picture, String> register) { return new PictureForTool(subject, budget, register); }

    /**
     * picture_for: the writer names the section and what the picture should show, and {@link #askFor} runs; the answer is the line to place
     * under the paragraph and the number to cite. One ask a section, {@link #FOR_AT_MOST} a report counting the pictures the library kept
     * for the sections already; each ask that runs takes one turn of the write-up's reserve ({@link Researcher.Budget#takeSynthesis}), and
     * none runs once the write-up's own time is up ({@link Researcher.Budget#writeUpTimeUp}). The library asks first ({@link #sections});
     * this tool stays for a writer that asks for more.
     */
    final class PictureForTool implements Tool {
        private final String subject; private final Researcher.Budget budget; private final Function<Picture, String> register;
        /** The sections asked for already, lower-cased. */
        private final Set<String> sections = new HashSet<>();
        /** Asks that ran, pictures they found, asks refused for a bound. */
        int calls = 0, found = 0, refused = 0;
        PictureForTool(String subject, Researcher.Budget budget, Function<Picture, String> register) { this.subject = subject == null ? "" : subject.strip(); this.budget = budget; this.register = register; }
        @Override public String name() { return FOR; }
        @Override public String description() {
            return "Bring a picture a section needs: the thing the section describes — a mechanism's diagram, a map of a place, an object, a person, a chart that exists. The library searches, has the model that sees judge the candidates "
                    + "against what you name (the picture must show the thing itself), keeps the first yes and answers the line to place under the paragraph and the number to cite it by. One call a section, at most " + FOR_AT_MOST + " a report.";
        }
        @Override public ObjectNode parametersSchema(ObjectMapper j) {
            ObjectNode p = j.createObjectNode(); p.put("type", "object");
            ObjectNode props = p.putObject("properties");
            props.putObject("section").put("type", "string").put("description", "the heading of the section the picture is for");
            props.putObject("what").put("type", "string").put("description", "what the picture should show, in words, as a caption would say it: \"a diagram of the gear train of the Antikythera mechanism\"");
            props.putObject("kind").put("type", "string").put("description", "diagram, map, photo, chart or any");
            p.putArray("required").add("section").add("what");
            return p;
        }
        @Override public String execute(JsonNode args) {
            String section = args.path("section").asText("").strip(), what = args.path("what").asText("").strip().replaceAll("[.?!]+$", "");
            String kind = args.path("kind").asText("any").strip().toLowerCase(Locale.ROOT); if (!KINDS.contains(kind)) kind = "any";
            if (what.isEmpty()) return "ERROR: what is needed: what the picture should show, in words.";
            if (section.isEmpty()) return "ERROR: section is needed: the heading of the section the picture is for.";
            if (eyes == null) return ModelEntries.noEyes() + " The report goes on without the picture.";
            if (calls + keptForSections >= FOR_AT_MOST) { refused++; tracedAsk(WRITER, section, what, kind, "", "", 0, "", "refused: " + FOR_AT_MOST + " asked for already"); return "No more pictures for this report: " + FOR_AT_MOST + " were asked for already, its most. Go on with the sections."; }
            if (!sections.add(section.toLowerCase(Locale.ROOT))) { refused++; tracedAsk(WRITER, section, what, kind, "", "", 0, "", "refused: the section has its ask"); return "A picture was asked for the section '" + section + "' already, and a section has one at most. Go on with the section."; }
            if (budget.writeUpTimeUp()) { refused++; tracedAsk(WRITER, section, what, kind, "", "", 0, "", "refused: no time"); return "No time left for a picture of " + what + ": " + minutes(budget.deadlineMs() - System.currentTimeMillis()) + " min left, the write-up's own estimate is " + minutes(budget.wrapUpMs()) + " min. Go on with the section."; }
            if (!budget.takeSynthesis()) { refused++; tracedAsk(WRITER, section, what, kind, "", "", 0, "", "refused: no turn"); return "No turn left for a picture of " + what + ": " + budget.used() + " of " + budget.ceiling() + " turns used, the rest is the cite-check's. Go on with the section."; }
            calls++;
            Asked a = askFor(WRITER, section, what, kind, subject);
            if (a.picture() == null) {
                log.accept("write-up: a picture for the section '" + section + "' (" + what + "): " + a.said() + ", none kept");
                return (a.found() == 0 ? a.said() : "No picture of " + what + " was found that the model that sees says shows it: " + a.said() + ".") + " The section stands on its words.";
            }
            found++;
            String number = register == null ? "" : register.apply(a.picture());
            log.accept("write-up: a picture for the section '" + section + "' (" + what + "): " + a.said() + ", kept as " + a.picture().kept().id() + (number.isEmpty() ? "" : ", cited as " + number));
            Images.Judged j = a.picture().judged();
            return "A picture for the section '" + section + "': \"" + a.picture().title() + "\"" + (j.found().host().isEmpty() ? "" : ", from " + j.found().host()) + ", judged by " + eyes.name() + " (" + eyes.model() + "): yes" + (j.why().isBlank() ? "" : " — " + j.why())
                    + ". Put this line on a line of its own under the paragraph it belongs to:\n" + a.picture().line() + (number.isEmpty() ? "" : "\nCite it as " + number + " after that paragraph; the library writes its reference.");
        }
    }

    // ---- the sections' pictures ----

    /**
     * One picture the library asks for on the writer's behalf: the sub-question it is for, what the picture should show as a caption would
     * say it, its kind; or, with {@code skipped} set, why the sub-question gets none. The word lists that read these from the words alone
     * are gone (2026-12-06): the run's model says what each part needs ({@link #planSections}), and the chat's model what a reply needs
     * ({@link ChatPicture}).
     */
    record SectionAsk(String sub, String what, String kind, String skipped) { }

    /** The plan's asks, kept for the step after the workers; and how many pictures that step kept. */
    private final List<SectionAsk> planned = new ArrayList<>();
    private volatile int keptForSections = 0;

    // ---- what picture each planned part needs, said by the run's model (2026-12-06) ----

    /** The most the run's model may write for the parts' pictures: a line a part. */
    static final int SECTIONS_TOKENS = 500;
    /** The most of a part the ask shows. */
    static final int PART_CHARS = 400;
    /** The ask that says what picture each part needs, a classify call to the run's model (null: nothing is asked, and no part gets a picture). */
    private volatile Function<ArrayNode, String> sectioner = null;

    /** The way to ask the run's model what picture each planned part needs (a classify call, thinking off). */
    void sectionsBy(Function<ArrayNode, String> sectioner) { this.sectioner = sectioner; }

    /** The four kinds a part's picture is, as the ask names them, and the kind the search and the judge take each as. */
    static final Map<String, String> KIND_OF = Map.of("map", "map", "diagram", "diagram", "portrait", "photo", "photograph", "photo");
    /** The Japanese word each kind is said with after the thing, so a Japanese part searches in Japanese: 地図, 図, 肖像, 写真. */
    static final Map<String, String> KIND_JA = Map.of("map", "の地図", "diagram", "の図", "portrait", "の肖像", "photograph", "の写真");
    /** The kind said again at the start of the thing ("a map of the Strait of Hormuz" as the thing of a map): taken off. */
    static final Pattern KIND_FIRST = Pattern.compile("^(?i)(?:(?:an?|the)\\s+)?(map|diagram|portrait|photograph)s?\\s+of\\s+");
    /** A kind said in the thing: "the polling mechanism and a map of the servers" is two pictures, and neither is taken. */
    static final Pattern KIND_AGAIN = Pattern.compile("(?i)\\b(?:map|diagram|portrait|photograph)\\s+of\\b");
    /** The small words of a name, which need not stand in the part: the thing's other words must. */
    static final Set<String> THING_SMALL = Set.of("the", "a", "an", "of", "and", "&", "in", "on", "at", "for", "to", "with", "by", "from", "its", "their", "his", "her", "this", "that", "these", "those",
            "de", "du", "des", "la", "le", "les", "del", "der", "die", "das", "van", "von", "y", "e", "et", "und");
    /** A run of Japanese or Chinese characters: a thing that holds one is searched with its kind's Japanese word after it ({@link #whatOf}). */
    static final Pattern CJK_RUN = Pattern.compile("[\\p{IsHiragana}\\p{IsKatakana}\\p{IsHan}ー]+");
    /** A word of a thing or of the text it is held to: letters and digits, with an apostrophe or a hyphen inside it kept ("O'Hare", "Xi'an", "Sensō-ji"). */
    static final Pattern THING_WORD = Pattern.compile("[\\p{L}\\p{M}\\p{N}]+(?:['’\\-‐‑][\\p{L}\\p{M}\\p{N}]+)*");

    /** One part as the run's model answered for it: what it said for the part as it came ("" for nothing), and the picture taken from it, or why none was. */
    record PartAnswer(String said, String kind, String thing, String notTaken) { boolean taken() { return notTaken == null; } }

    /**
     * At the plan, before the workers and after the question's names are chosen ({@link #questionNames}): the run's model says, in one
     * classify call a run, what picture each planned part needs, and most need none ({@link #sectionsAsk}). It answers in JSON; a picture is
     * taken only when it is one of the four kinds, its thing is held to the part or the question, and a portrait or a map names someone or
     * somewhere ({@link #partAnswers}); anything else is none for that part, traced with what was said as it came. Then, as before: a thing
     * the run looks for already (the question's names the first part looks for, those chosen) gets no second ask, the same picture is asked
     * once, at most {@link #FOR_AT_MOST}. An answer that cannot be read is asked for once more ({@link #asked}); when it still cannot be read,
     * or the call fails or is declined, no part gets an ask, and the log says so; a decline is no declined part of the run. The call takes no
     * turn of its own: it is made at the plan, once, when the run can still take a turn ({@link #canTakeTurn}), and the asks it gives are
     * each held a turn ({@link #sectionTurnsToReserve}); when it says none for every part, none is held. Nothing when the run has no
     * pictures or no model sees. Returns the count, so the turns can be held.
     */
    int planSections(List<String> subs, Researcher.Ask ask) { return planSections(subs, ask, new Researcher.Budget(0)); }

    /** The same, the call made only while {@code budget} can still take a turn. */
    int planSections(List<String> subs, Researcher.Ask ask, Researcher.Budget budget) {
        planned.clear();
        // the parts as the picture steps read them: without the perspective's label; the meaning of an initialism is asked with them too
        List<String> parts = partsOf(subs);
        if (!offered(ask) || eyes == null || subs == null || subs.isEmpty()) return 0;
        Function<ArrayNode, String> say = sectioner;
        if (say == null) return 0;
        if (!canTakeTurn(budget)) { log.accept("pictures: no turn left to ask which parts of the report need a picture, so none gets one"); return 0; }
        Reply<List<PartAnswer>> got = asked(say, sectionsAsk(ask.question(), parts), r -> partAnswers(r, parts, ask.question()));
        List<PartAnswer> answers = got.read();
        ObjectNode o = J.createObjectNode();
        o.put("answer", got.answer());
        if (got.again() != null) o.put("answer_again", got.again());
        if (answers == null) {
            log.accept("pictures: the run's model did not say which parts of the report need a picture (" + got.why() + "), so none gets one");
            o.put("not_said", got.why()); event.accept("picture_sections", o);
            for (String sub : subs) tracedAsk(LIBRARY, sub, "", "", "", "", 0, "", "skipped: the run's model did not say");
            return 0;
        }
        // the names the first part looks for, as the run's model chose them at the plan: a part asked for one of them is left to the chain
        Set<String> chain = new HashSet<>(); for (String e : lookedOrAsBefore(ask)) chain.add(e.toLowerCase(Locale.ROOT));
        Set<String> whats = new HashSet<>(); List<String> said = new ArrayList<>(); int notTakenLines = 0;
        ArrayNode traced = o.putArray("parts");
        for (int i = 0; i < subs.size(); i++) {
            String sub = subs.get(i); PartAnswer a = answers.get(i);
            ObjectNode t = traced.addObject(); t.put("part", parts.get(i)); t.put("said", a.said());
            String skipped;
            if (!a.taken()) { skipped = a.notTaken(); if (!a.said().isEmpty() && !a.notTaken().equals(NONE_ASKED)) notTakenLines++; }
            else {
                String what = whatOf(a.kind(), a.thing()), bare = a.thing().replaceFirst("^(?i)(?:the|an?)\\s+", "").toLowerCase(Locale.ROOT);
                if (chain.contains(bare)) skipped = "the run looks for pictures of " + bare + " already";
                else if (!whats.add(what.toLowerCase(Locale.ROOT))) skipped = "the same picture is asked for another sub-question already";
                else if (planned.size() >= FOR_AT_MOST) skipped = FOR_AT_MOST + " pictures for the sections are asked for already, the most for a report";
                else { skipped = null; planned.add(new SectionAsk(sub, what, KIND_OF.get(a.kind()), null)); said.add("\"" + what + "\" for \"" + Acquisitions.compress(sub, 80) + "\""); t.put("taken", what); }
            }
            if (skipped != null) { t.put("not_taken", skipped); tracedAsk(LIBRARY, sub, "", "", "", "", 0, "", "skipped: " + skipped); }
        }
        event.accept("picture_sections", o);
        String refused = notTakenLines + (notTakenLines == 1 ? " picture" : " pictures");
        if (!planned.isEmpty()) log.accept("pictures: the run's model asked for a picture for " + planned.size() + " of the " + subs.size() + " parts of the report: " + String.join("; ", said) + ", before the write-up"
                + (notTakenLines == 0 ? "" : "; " + notTakenLines + " more it asked for " + (notTakenLines == 1 ? "was" : "were") + " not taken (the trace says why for each)"));
        else if (notTakenLines > 0) log.accept("pictures: none of the " + subs.size() + " parts of the report gets a picture of its own: " + refused + " the run's model asked for " + (notTakenLines == 1 ? "was" : "were") + " not taken (the trace says why for each)");
        else log.accept("pictures: the run's model asked for no picture for any of the " + subs.size() + " parts of the report, so the sections get none of their own");
        return planned.size();
    }

    /** Why a part gets no picture when the model said none for it, or nothing. */
    static final String NONE_ASKED = "the run's model asked for no picture for it";

    /**
     * The ask, as it was measured on the run's model (2026-12-06, temperature 0): over the saved runs' own sub-questions valid JSON in 13 of
     * 13 answers, none for the runs about a protocol, payments and research services, one diagram for a run about agentic coding; over
     * Japanese and German parts the things copied in the parts' own letters, where the ask without the sentence that says so had them
     * written in English; and over Korean, Russian, Arabic, Chinese and Japanese plans the things in the parts' own letters with this
     * example as with one written in Japanese, so the one example serves every language. The question whole and the parts numbered, each
     * cut to {@link #PART_CHARS}.
     */
    static String sectionsAsk(String question, List<String> parts) {
        StringBuilder b = new StringBuilder("A research report is being written for the question below, in the parts listed. For each part, say whether a reader would want to SEE something there, and what: ")
                .append("a map of a named place, a diagram of a named system or process, a portrait of a named person, or a photograph of a named object. ")
                .append("Use only names that stand in the part or in the question, and name the thing itself. Most parts of a report are argument, comparison or method and need no picture: leave those out. ")
                .append("Copy the thing from the part, in the part's own language and letters, untranslated.\n\nQUESTION:\n")
                .append(question == null ? "" : question.strip()).append("\n\nPARTS:\n");
        for (int i = 0; i < parts.size(); i++) { String p = parts.get(i); b.append(i + 1).append(". ").append(p.length() > PART_CHARS ? p.substring(0, PART_CHARS) : p).append('\n'); }
        return b.append("\nAnswer with JSON only, in this form: {\"pictures\": [{\"part\": 2, \"kind\": \"map\", \"thing\": \"the Strait of Hormuz\"}]} where kind is one of map, diagram, portrait, photograph; {\"pictures\": []} when no part needs one.").toString();
    }

    /** A letter of a script that has no capitals: a Japanese, Chinese, Korean, Arabic, Hebrew or Thai letter, say. */
    static boolean caseless(int c) { return Character.getType(c) == Character.OTHER_LETTER && Character.UnicodeScript.of(c) != Character.UnicodeScript.LATIN; }

    /**
     * Each part's answer, in the plan's order, read from the JSON object the ask asks for ({"pictures": [{"part": 2, "kind": "map", "thing":
     * "…"}]}) and nothing else, wherever it stands in the answer ({@link #objectWith}); null when the answer holds no such object, or a
     * picture in it is no object with a part's number: no readable answer. A picture whose number is no part's is ignored; of two for one
     * part the first is read. A part with no picture, or a picture of "none", is none. A picture is taken when its kind is one of the four,
     * it is one picture ({@link #KIND_AGAIN}), its thing is held to the part or the question ({@link #notHeld}), and a portrait's or a map's
     * thing holds a name ({@link #holdsAName}); else it is none for that part, with why.
     */
    static List<PartAnswer> partAnswers(String reply, List<String> parts, String question) {
        JsonNode o = objectWith(reply, "pictures");
        if (o == null || !o.get("pictures").isArray()) return null;
        Map<Integer, JsonNode> said = new LinkedHashMap<>();
        for (JsonNode p : o.get("pictures")) {
            Integer n = p.isObject() ? wholeNumber(p.get("part")) : null;
            if (n == null) return null;
            if (n >= 1 && n <= parts.size()) said.putIfAbsent(n, p);
        }
        List<PartAnswer> out = new ArrayList<>();
        for (int i = 0; i < parts.size(); i++) {
            JsonNode p = said.get(i + 1);
            out.add(p == null ? new PartAnswer("", "", "", NONE_ASKED) : pictureOf(p, parts.get(i), question));
        }
        return out;
    }

    /**
     * One picture as a model said it ({"kind": "map", "thing": "…"}), read against the words it must come from ({@code text}, and
     * {@code question} beside it; the chat's picture has the person's words alone): taken when its kind is one of the four, it is one
     * picture ({@link #KIND_AGAIN}), its thing is held to the words ({@link #notHeld}), and a portrait's or a map's thing holds a name
     * ({@link #holdsAName}); a thing of "none" is none ({@link #NONE_ASKED}); anything else is none, with why.
     */
    static PartAnswer pictureOf(JsonNode p, String text, String question) {
        String as = p.toString();
        String kind = p.path("kind").asText("").strip().toLowerCase(Locale.ROOT).replaceFirst("^(?:an?|the)\\s+", "").replaceFirst("s$", "");
        String thing = p.path("thing").asText("").strip().replaceAll("[.。]+$", "").strip();
        if (thing.isEmpty() || kind.equals("none") || thing.toLowerCase(Locale.ROOT).replaceAll("[^a-z]", "").equals("none") && !thing.codePoints().anyMatch(RunPictures::caseless)) return new PartAnswer(as, "", "", NONE_ASKED);
        if (!KIND_OF.containsKey(kind)) return new PartAnswer(as, "", "", "its kind is none of the four: a map, a diagram, a portrait or a photograph");
        Matcher first = KIND_FIRST.matcher(thing);
        if (first.find() && first.group(1).equalsIgnoreCase(kind)) thing = thing.substring(first.end()).strip();
        if (KIND_AGAIN.matcher(thing).find()) return new PartAnswer(as, "", "", "it asks for two pictures");
        String why = notHeld(thing, text, question);
        if (why != null) return new PartAnswer(as, "", "", why);
        if ((kind.equals("portrait") || kind.equals("map")) && !holdsAName(thing))
            return new PartAnswer(as, "", "", "a " + kind + " is of a named " + (kind.equals("map") ? "place" : "person") + ", and \"" + thing + "\" names none");
        return new PartAnswer(as, kind, thing, null);
    }

    /**
     * Why a thing is not held to the text, null when it is. A thing that holds letters of a script other than the Latin ({@link
     * #otherLetters}: "서울", "القاهرة", "富岡製糸場", a Russian phrase) stands in the part or in the question as it is written, after the folding,
     * whatever the part writes around it ("서울" in "서울의 지도는?", "القاهرة" in "بالقاهرة"). In a Latin-script thing every word that is no
     * small word ({@link #smallWord}) stands in the part or in the question as a word of the text (a plural "s" or a possessive aside), and
     * each run of capitalised words stands in the part or in the question as that run: "Zatkin Bay" where the part says "Zatkin Labs" here
     * and "Hollow Bay" there is not held. Accents, width and case are folded on both sides ({@link #folded}: "Senso-ji" stands in
     * "Sensō-ji"), and an apostrophe or a hyphen inside a word keeps the word whole ("Xi'an" is one word, which must stand). The model copies
     * a name; it does not bring one from elsewhere, nor glue one from two places.
     */
    static String notHeld(String thing, String part, String question) {
        String p = part == null ? "" : part, q = question == null ? "" : question;
        if (otherLetters(thing)) {
            String as = spaced(folded(thing));
            return spaced(folded(p)).contains(as) || spaced(folded(q)).contains(as) ? null : "\"" + thing + "\" does not stand as it is written in the part or in the question";
        }
        String text = folded(p + "\n" + q);
        Set<String> words = new HashSet<>();
        Matcher w = THING_WORD.matcher(text);
        while (w.find()) { words.add(stem(w.group())); for (String piece : w.group().split("['\\-‐‑]")) if (!piece.isEmpty()) words.add(stem(piece)); }
        List<List<String>> runs = new ArrayList<>(); List<String> run = new ArrayList<>(); int end = 0;
        Matcher t = THING_WORD.matcher(thing);
        while (t.find()) {
            String word = t.group();
            int c = word.codePointAt(0);
            boolean small = THING_SMALL.contains(word.toLowerCase(Locale.ROOT)), capital = (Character.isUpperCase(c) || Character.isTitleCase(c)) && !small;
            // a run of capitalised words ends at a word that is none, and at anything but spaces between two words
            if (!run.isEmpty() && (!capital || !thing.substring(end, t.start()).isBlank())) { runs.add(run); run = new ArrayList<>(); }
            if (capital) run.add(word);
            end = t.end();
            if (!smallWord(word) && !words.contains(stem(folded(word)))) return "\"" + word + "\" stands neither in the part nor in the question";
        }
        if (!run.isEmpty()) runs.add(run);
        for (List<String> r : runs) if (r.size() > 1 && !standsAsRun(r, p) && !standsAsRun(r, q)) return "\"" + String.join(" ", r) + "\" does not stand as one name in the part or in the question";
        return null;
    }

    /** Whether the words of {@code run} stand in {@code text} one after another, with nothing but spaces between them; folded as {@link #notHeld} folds. */
    static boolean standsAsRun(List<String> run, String text) {
        String f = folded(text);
        List<String> seq = new ArrayList<>(); int end = -1;
        Matcher m = THING_WORD.matcher(f);
        while (m.find()) { if (end >= 0 && !f.substring(end, m.start()).isBlank()) seq.add(""); seq.add(stem(m.group())); end = m.end(); }
        List<String> want = new ArrayList<>(); for (String w : run) want.add(stem(folded(w)));
        for (int i = 0; i + want.size() <= seq.size(); i++) if (want.equals(seq.subList(i, i + want.size()))) return true;
        return false;
    }

    /** Text as a thing is held to it: width folded, the accents of Latin letters taken off ("Sensō-ji" is "senso-ji"), a curly apostrophe made straight, in lower case. */
    static String folded(String s) {
        String n = Normalizer.normalize(s == null ? "" : s, Normalizer.Form.NFKC).replace('’', '\'').replace('‘', '\'');
        n = Normalizer.normalize(n, Normalizer.Form.NFD).replaceAll("(?<=\\p{IsLatin})\\p{M}+", "");
        return Normalizer.normalize(n, Normalizer.Form.NFC).toLowerCase(Locale.ROOT);
    }

    /**
     * A word of a Latin-script thing that need not stand in the text: one of {@link #THING_SMALL}, or any word of three letters or fewer
     * that is not written in capitals ("den" where the part says "der", "of", "Rio"). A short word in capitals is an initialism or a code,
     * a name that must stand ("SSE", "MCP", "B-52").
     */
    static boolean smallWord(String word) {
        if (THING_SMALL.contains(word.toLowerCase(Locale.ROOT))) return true;
        return word.codePoints().filter(Character::isLetterOrDigit).count() <= 3 && word.codePoints().anyMatch(Character::isLowerCase);
    }

    /** Whether a thing holds a letter of a script other than the Latin. */
    static boolean otherLetters(String thing) {
        return thing != null && thing.codePoints().anyMatch(c -> { if (!Character.isLetter(c)) return false; Character.UnicodeScript sc = Character.UnicodeScript.of(c); return sc != Character.UnicodeScript.LATIN && sc != Character.UnicodeScript.COMMON && sc != Character.UnicodeScript.INHERITED; });
    }

    /** Text with each run of white space one space. */
    static String spaced(String s) { return s.replaceAll("\\s+", " ").strip(); }

    /** A folded word as it is compared: a possessive and a plural "s" taken off ("zatkin's", "labs"). */
    static String stem(String word) { return word.replaceAll("'s$|'$", "").replaceAll("s$", ""); }

    /**
     * Whether a thing holds a name: a word that begins with a capital and is no small word ("Hollow Bay"; not "the offices", "who is"), or
     * a letter of a script that has no capitals ({@link #caseless}). A portrait is of a named person and a map of a named place. In a
     * language whose nouns are all capitalised (German), or a script with no capitals, any word passes: the run's model decides there.
     */
    static boolean holdsAName(String thing) {
        Matcher t = THING_WORD.matcher(thing == null ? "" : thing);
        while (t.find()) { String w = t.group(); int c = w.codePointAt(0); if ((Character.isUpperCase(c) || Character.isTitleCase(c)) && !THING_SMALL.contains(w.toLowerCase(Locale.ROOT))) return true; }
        return thing != null && thing.codePoints().anyMatch(RunPictures::caseless);
    }

    /** What a part's picture is called, for the search and the judge: "a map of the Strait of Hormuz"; a thing in Japanese with its kind's Japanese word after it ("ピンとスロット機構の図"), so it searches in Japanese. */
    static String whatOf(String kind, String thing) {
        if (CJK_RUN.matcher(thing).find()) return thing.replaceFirst("(?:の)?(?:地図|図|肖像|写真)$", "") + KIND_JA.get(kind);
        return "a " + kind + " of " + thing;
    }

    List<SectionAsk> planned() { return List.copyOf(planned); }
    int keptForSections() { return keptForSections; }

    /** Turns kept back at the plan for the sections' pictures: one an ask, never more than a sixth of what the workers would have; 0 without a ceiling. */
    int sectionTurnsToReserve(Researcher.Budget budget) {
        if (planned.isEmpty() || budget.unbounded()) return 0;
        return Math.min(planned.size(), Math.max(1, (budget.left() - budget.reserve()) / 6));
    }

    /**
     * After the workers and before the write-up: the plan's asks, on the held turns, one picture a sub-question, only while the write-up
     * still fits — when it does not, the log says so with the numbers, as the chain's line does. The kept pictures come back as a piece of
     * evidence in the workers' shape, each saying the section it belongs to, so the SOURCES list hands the writer the lines with their
     * sections ({@link #writerNote}). "" when nothing was kept.
     */
    String sections(Researcher.Ask ask, Researcher.Budget budget) {
        if (planned.isEmpty() || eyes == null) return "";
        String subject = subject(ask);   // the longest of the question's names the run's model chose (2026-12-06)
        StringBuilder notes = new StringBuilder();
        for (int i = 0; i < planned.size(); i++) {
            SectionAsk a = planned.get(i);
            List<SectionAsk> rest = planned.subList(i, planned.size());
            List<String> names = new ArrayList<>(); for (SectionAsk b : rest) names.add("\"" + Acquisitions.compress(b.sub(), 60) + "\"");
            String stop = budget.writeUpTimeUp() ? "no time left for pictures for the sections on " + String.join(", ", names) + ": " + minutes(budget.deadlineMs() - System.currentTimeMillis()) + " min left, the write-up's estimate is " + minutes(budget.wrapUpMs()) + " min"
                    : !budget.takeHeld() ? "no turn left for pictures for the sections on " + String.join(", ", names) + ": " + budget.used() + " of " + budget.ceiling() + " turns used, " + budget.reserve() + " kept for the write-up" : null;
            if (stop != null) { log.accept("pictures: " + stop); for (SectionAsk b : rest) tracedAsk(LIBRARY, b.sub(), b.what(), b.kind(), "", "", 0, "", stop.startsWith("no time") ? "refused: no time" : "refused: no turn"); break; }
            for (String w : a.what().split("[^\\p{L}\\p{N}]+")) meaningOf(w, "");   // an initialism in the thing: its meaning, asked once a run, on this held turn
            Asked got = askFor(LIBRARY, a.sub(), a.what(), a.kind(), subject);
            log.accept("pictures: a picture for \"" + a.sub() + "\" (" + a.what() + "): " + got.said() + (got.picture() == null ? ", none kept" : ", kept as " + got.picture().kept().id()));
            if (got.picture() != null) { keptForSections++; notes.append(got.picture().note()).append('\n'); }
        }
        if (notes.isEmpty()) return "";
        return "SUB-QUESTION: pictures for the report's sections\nSUMMARY: The library looked for a picture for each part the run's model said a reader would want to see, and had the model that sees pictures ("
                + eyes.model() + ") judge the candidates against what the section describes; the ones it said yes to are kept on the shelves, listed below as sources, and each belongs to the section named.\nEVIDENCE:\n" + notes.toString().strip();
    }

    // ---- the chain ----

    /**
     * The entities the question and the findings name, the question's own first, then the findings' by how often they are named: at most
     * {@link #CHAIN_ENTITIES}. People, organisations and places as {@link CrossLinks#names} reads them.
     */
    static List<String> entities(String question, String evidence) { return entities(question, evidence, CHAIN_ENTITIES); }

    /** The same, at most {@code most}. */
    static List<String> entities(String question, String evidence, int most) { return distinct(ranked(question, evidence), most, List.of()); }

    /**
     * The names the question and the findings carry, the question's own first, then the findings' by how often they are said; or, when the
     * question names none, the event it says by a year and an event word. Not cut, and no name taken out for standing inside another
     * ({@link #distinct} does that): the list the run's model chooses from ({@link #choose}). The library's own entry ids are never among them.
     */
    static List<String> ranked(String question, String evidence) {
        Map<String, Integer> score = new LinkedHashMap<>();
        String q = question == null ? "" : question;
        Set<String> asked = new LinkedHashSet<>();
        for (String n : questionNamesOf(q)) { String name = named(n); if (!name.isEmpty()) asked.add(name); }   // the run's question, a question whatever its end mark
        if (asked.isEmpty()) { String event = eventPhrase(q); if (!event.isEmpty()) asked.add(event); }   // "the eruption of 79 AD": the event, said in the question's own words
        for (String n : asked) score.merge(n, 1_000_000, Integer::sum);
        // the evidence without its own labels (SUB-QUESTION, SUMMARY, EVIDENCE, a tool's TEXT), which read as acronyms; an acronym counts only when the question carries it
        String ev = EVIDENCE_LABELS.matcher(evidence == null ? "" : evidence).replaceAll(" ");
        for (String raw : CrossLinks.names(ev, q)) {
            String n = named(raw);
            if (n.isEmpty() || isLibraryId(n)) continue;
            // a name the question does not carry is chased only when it is a full name of two or more words — a person, an organisation, an
            // artefact, an event; a single word, a passing place (the museum's city, Athens, chosen by count on a live run, 2026-11-08), a
            // surname alone or an acronym is not a picture subject for this ask; nor is a phrase of titles, periods and peoples alone
            // ("Ephor General", "Hellenistic Greek": ten judge calls for nothing on J-0009)
            if (!asked.contains(n) && (!n.contains(" ") || onlyRolesPeriodsOrPeoples(n))) continue;
            int count = 0; Matcher m = Pattern.compile(Pattern.quote(n)).matcher(ev); while (m.find()) count++;
            score.merge(n, count, Integer::sum);
        }
        List<String> out = new ArrayList<>(score.keySet());
        out.sort((a, b) -> Integer.compare(score.get(b), score.get(a)));
        return out;
    }

    /** The first {@code most} of {@code names}, a name that is part of a longer one taken already, or of one of {@code already}, left out: they name the same thing. */
    static List<String> distinct(List<String> names, int most, Collection<String> already) {
        List<String> picked = new ArrayList<>();
        for (String n : names) {
            boolean inside = false;
            for (String p : picked) if (p.toLowerCase(Locale.ROOT).contains(n.toLowerCase(Locale.ROOT)) || n.toLowerCase(Locale.ROOT).contains(p.toLowerCase(Locale.ROOT))) { inside = true; break; }
            for (String p : already) if (!inside && (p.toLowerCase(Locale.ROOT).contains(n.toLowerCase(Locale.ROOT)) || n.toLowerCase(Locale.ROOT).contains(p.toLowerCase(Locale.ROOT)))) inside = true;
            if (!inside) picked.add(n);
            if (picked.size() >= most) break;
        }
        return picked;
    }

    /** The letters the library's own entry ids begin with: an investigation, a finding, a job, an article. */
    static final String LIBRARY_LETTERS = "IFJA";

    /**
     * Whether a name is one of the library's own entry ids, which are never a name a picture is looked for: an entry as the library's own
     * tools read one ({@link GivenAddresses#entryId}: "I-0272", "F-1338-…", "J-0335"), of the library's own letters ({@link
     * #LIBRARY_LETTERS}) and with the four digits at least that its serials are issued with ({@link LibraryStore#nextInvestigationId}): a
     * short code such as "F-16", and a name such as "T-1000" or "B-1900", stays a name.
     */
    static boolean isLibraryId(String name) {
        if (name == null || !GivenAddresses.entryId(name)) return false;
        String s = name.strip(); int digits = 0;
        if (LIBRARY_LETTERS.indexOf(s.charAt(0)) < 0) return false;
        for (int i = 2; i < s.length() && Character.isDigit(s.charAt(i)); i++) digits++;
        return digits >= 4;
    }

    /** The names of the run's question ({@link CrossLinks#questionNames}), the library's own entry ids left out. */
    static List<String> questionNamesOf(String question) {
        List<String> out = new ArrayList<>();
        for (String n : CrossLinks.questionNames(question)) if (!isLibraryId(n)) out.add(n);
        return out;
    }

    /** A title or a role, which names an office and not a person: "Ephor General" (J-0009). */
    static final Set<String> ROLE_WORDS = Set.of("Ephor", "General", "Director", "Professor", "Doctor", "Dr", "Minister", "President", "King", "Queen", "Prince", "Princess", "Emperor", "Empress", "Saint", "St",
            "Captain", "Admiral", "Colonel", "Major", "Bishop", "Archbishop", "Pope", "Lord", "Lady", "Sir", "Dame", "Chief", "Curator", "Keeper", "Secretary", "Ambassador", "Governor", "Mayor", "Senator",
            "Judge", "Reverend", "Father", "Brother", "Sister", "Mr", "Mrs", "Ms", "Madame", "Monsieur", "Herr", "Frau", "Count", "Countess", "Duke", "Duchess", "Baron", "Baroness", "Earl", "Marquis",
            "Chancellor", "Prime", "Deputy", "Vice", "Chairman", "Chairwoman", "Chair", "Officer", "Inspector", "Sergeant", "Lieutenant", "Commander", "Archaeologist", "Historian", "Ephorate", "Excavator", "Founder");
    /** A period, a culture, a style or a field of study, which names a time or a subject and not a thing a picture shows: "Hellenistic Greek", "Classical Archaeology". */
    static final Set<String> PERIOD_WORDS = Set.of("Hellenistic", "Classical", "Archaic", "Geometric", "Mycenaean", "Minoan", "Byzantine", "Roman", "Ottoman", "Medieval", "Mediaeval", "Renaissance", "Baroque", "Rococo",
            "Gothic", "Victorian", "Edwardian", "Georgian", "Regency", "Modern", "Modernist", "Contemporary", "Ancient", "Antique", "Bronze", "Iron", "Stone", "Age", "Neolithic", "Palaeolithic", "Paleolithic",
            "Mesolithic", "Prehistoric", "Imperial", "Republican", "Colonial", "Industrial", "Enlightenment", "Antiquity", "Late", "Early", "Middle", "High", "Golden", "Period", "Era", "Epoch", "Century",
            "Archaeology", "Archeology", "History", "Philology", "Numismatics", "Epigraphy", "Anthropology", "Astronomy", "Mathematics", "Studies", "Literature", "Philosophy", "Science", "Sciences", "Art", "Arts",
            "Architecture", "Sculpture", "Painting", "Pottery", "Culture", "Civilisation", "Civilization", "Style", "School", "Tradition", "Dynasty");
    static final Set<String> JOINERS = Set.of("of", "and", "the", "&", "de", "van", "von", "da", "di", "del", "la", "le");

    /** Whether every real word of a phrase is a title or role, a period, culture, style or field word, or a people's adjective: then it names no person, thing or place, and is not chased. */
    static boolean onlyRolesPeriodsOrPeoples(String name) {
        int real = 0;
        for (String w : name.strip().split("\\s+")) {
            String x = w.replaceAll("[.,;:'’]+$", "");
            if (x.isEmpty() || JOINERS.contains(x.toLowerCase(Locale.ROOT))) continue;
            real++;
            if (!ROLE_WORDS.contains(x) && !PERIOD_WORDS.contains(x) && !DEMONYMS.contains(x)) return false;
        }
        return real > 0;
    }

    /** Words that pass for a name by their capital and are none: a people's or a period's adjective ("Greek" was read as a name on a live run, 2026-11-08). */
    static final Set<String> DEMONYMS = Set.of("Greek", "Greeks", "Roman", "Romans", "British", "French", "German", "Germans", "English", "American", "Americans", "Japanese", "Chinese", "Italian", "Italians", "Spanish", "Russian", "Russians", "Egyptian", "Egyptians", "Byzantine", "Ottoman", "European", "Europeans", "Asian", "African", "Indian", "Persian", "Arab", "Arabic", "Hebrew", "Latin", "Christian", "Christians", "Muslim", "Muslims", "Jewish", "Western", "Eastern", "Northern", "Southern", "Medieval", "Victorian", "Ancient", "Modern", "Dutch", "Danish", "Swedish", "Norwegian", "Polish", "Turkish", "Korean", "Mexican", "Canadian", "Australian", "Irish", "Scottish", "Welsh", "Hellenistic", "Classical", "Renaissance");

    /** A name as the chain takes it: the article a sentence's start gave it taken off ("The Greek" is "Greek"); "" for a people's or a period's adjective, which is no name. */
    static String named(String n) {
        String name = n == null ? "" : n.strip().replaceFirst("^(?:The|A|An)\\s+", "").replaceFirst("\\s+(?:and|of|the|&|de)$", "").strip();   // "Athens and" is Athens
        return name.isEmpty() || DEMONYMS.contains(name) ? "" : name;
    }

    /** The words that say an event without a name: with a year beside them, the question is about an event. */
    static final Pattern EVENT_WORDS = Pattern.compile("(?i)\\b(battle|war|siege|eruption|earthquake|tsunami|flood|fire|storm|hurricane|typhoon|famine|plague|epidemic|pandemic|election|coronation|revolution|uprising|riot|massacre|treaty|summit|conference|expedition|voyage|shipwreck|wreck|salvage|excavation|discovery|launch|landing|crash|disaster|explosion|strike|festival|games|olympics|exhibition|fair|trial|assassination|coup|invasion|liberation|independence|founding|opening|collapse)s?\\b");
    static final Pattern YEAR = Pattern.compile("\\b(?:1[0-9]{3}|20[0-9]{2}|[1-9][0-9]{1,2}\\s*(?:AD|BC|BCE|CE))\\b");
    static final Set<String> QUESTION_WORDS = Set.of("what", "who", "whom", "whose", "when", "where", "which", "why", "how", "did", "does", "do", "was", "were", "is", "are", "the", "a", "an", "of", "in", "at", "on", "to", "for", "and", "or", "from", "by", "with", "about", "happened", "happen", "find", "found", "tell", "me", "please", "exactly", "really", "there", "that", "this", "it", "its");

    /** The event a question says without naming anyone, in the question's own words: an event word with a year beside it, the question words taken off; "" when it says none. */
    static String eventPhrase(String question) {
        String q = question == null ? "" : question;
        if (!EVENT_WORDS.matcher(q).find() || !YEAR.matcher(q).find()) return "";
        List<String> words = new ArrayList<>();
        for (String w : q.replaceAll("[^\\p{L}\\p{N}\\s]", " ").split("\\s+")) if (!w.isBlank() && !QUESTION_WORDS.contains(w.toLowerCase(Locale.ROOT))) words.add(w);
        if (words.isEmpty()) return "";
        return String.join(" ", words.size() > 8 ? words.subList(0, 8) : words);
    }

    /** The words the evidence is laid out with, which are not names. */
    static final Pattern EVIDENCE_LABELS = Pattern.compile("(?m)^(?:SUB-QUESTION|SUMMARY|EVIDENCE|TEXT of|ERROR):?|\\b(?:SUB-QUESTION|SUMMARY|EVIDENCE|SOURCES|COVERAGE)\\b");

    /**
     * The question's own subject: the longest name it carries, "" when it names none; but an identifier that stands only inside parentheses
     * or square brackets, one token that holds a digit ("SEP-2663", "RFC-9110"), is an aside and does not outrank a name outside them:
     * "Which MCP client applications support the MCP tasks extension (io.modelcontextprotocol/tasks, SEP-2663) …" is about MCP, not
     * SEP-2663, the longer name (2026-12-06). A person, a place or a long form in brackets is a name like any other ("ZRI (Zatkin Robotics
     * International)" is about the long form, as it always was), and a bracket left open makes nothing an aside. The question is read as
     * a question, whatever its end mark ({@link CrossLinks#questionNames}).
     */
    static String subjectOf(String question) { return subjectAmong(question, null); }

    /**
     * The same, among the question's names that {@code chosen} holds (as {@link #named} writes them: the names the run's model chose, {@link
     * #choose}); every name when {@code chosen} is null. When the model chose none, there is no subject.
     */
    static String subjectAmong(String question, Collection<String> chosen) {
        String q = question == null ? "" : question, outside = outsideBrackets(q);
        String best = "", bestAside = "";
        for (String n : questionNamesOf(q)) {
            if (chosen != null && !chosen.contains(named(n))) continue;
            boolean aside = isIdentifier(n) && q.contains(n) && !outside.contains(n);
            if (!aside) { if (n.length() > best.length()) best = n; }
            else if (n.length() > bestAside.length()) bestAside = n;
        }
        return best.isEmpty() ? bestAside : best;
    }

    /** An identifier: one token that holds a digit ("SEP-2663", "RFC-9110"), not a name of words. */
    static boolean isIdentifier(String name) { return name != null && !name.strip().contains(" ") && name.matches(".*\\d.*"); }

    /** The text with what stands inside parentheses and square brackets, the brackets with it, made blank; the text as it is when a bracket is left open. */
    static String outsideBrackets(String text) {
        StringBuilder b = new StringBuilder(text.length());
        int depth = 0;
        for (char c : text.toCharArray()) {
            if (c == '(' || c == '[' || c == '（' || c == '［') { depth++; b.append(' '); }
            else if ((c == ')' || c == ']' || c == '）' || c == '］') && depth > 0) { depth--; b.append(' '); }
            else b.append(depth > 0 ? ' ' : c);
        }
        return depth > 0 ? text : b.toString();   // ":(" opens no aside: nothing after it is one
    }

    /**
     * The first part, right after the plan and before any worker draws a turn: the question's own subjects — the names it carries that the
     * run's model chose at the plan ({@link #questionNames}), or the event it says by a year and an event word — searched, judged and kept
     * on the held turns. Nothing has been spent yet, so the write-up's
     * margin cannot refuse it: on two live runs a step that came after the workers lost the race to their turns and their time (2026-11-08).
     * Bounded as the chain is: at most {@link #CHAIN_ENTITIES} subjects, {@link #CHAIN_COUNT} candidates each, {@link #CHAIN_KEEP} kept, one
     * turn each. Returns a piece of evidence in the workers' shape, "" when nothing was kept.
     */
    String first(Researcher.Ask ask, Researcher.Budget budget, List<String> fieldNames) {
        if (!chainFor(ask, fieldNames)) return "";
        List<String> ranked = ranked(ask.question(), "");
        if (ranked.isEmpty()) return "";
        if (eyes == null) {
            log.accept("pictures: the question names " + String.join(", ", distinct(ranked, CHAIN_ENTITIES, List.of())) + "; no model sees pictures, so none were looked for (researchzosho models test <name> probes one)");
            return "";
        }
        // the question's own names the run's model chose at the plan, before the sections were asked ("Consider", "ONE", "Clients SHOULD"
        // were searched and judged on saved runs, 2026-12-06); chosen here when no plan settled them
        List<String> subjects = questionNames(ask, budget, fieldNames);
        if (subjects.isEmpty()) return "";
        return part(ask, subjects, budget, "the question names", "what the question names", "");
    }

    /**
     * The second part, after the workers: the full names the findings raise — the chaining from an event to a person the findings name to
     * that person's pictures — on whatever held turns remain, then the run's own, and only while the write-up still fits. When it cannot
     * run the log says so with the numbers, the minutes left against the write-up's estimate, or the turns used against the ceiling.
     */
    String later(Researcher.Ask ask, String evidence, Researcher.Budget budget, List<String> fieldNames) {
        if (!chainFor(ask, fieldNames) || eyes == null) return "";
        // the findings without the pictures' own pieces: a kept picture's title ("Alaska Red Fox") is not a name the findings raise; nor is the
        // perspective's label at the end of a piece's sub-question, which says who asked (2026-12-06)
        String findings = withoutLabels(PICTURE_PIECES.matcher(evidence == null ? "" : evidence).replaceAll(""), labels, given);
        // the names in today's order and without those inside another (as entities() has them), less those looked for already and those a
        // choice left out before, and those too long to be a name: up to CANDIDATES_AT_MOST, more than the step searches, so a name behind
        // words is reached
        List<String> candidates = new ArrayList<>();
        for (String n : distinct(ranked(ask.question(), findings), Integer.MAX_VALUE, List.of())) {
            if (candidates.size() >= CANDIDATES_AT_MOST) break;
            String low = n.toLowerCase(Locale.ROOT);
            if (searchedEntities.contains(n) || searched.contains(low) || notTaken.contains(low) || !candidate(n)) continue;
            candidates.add(n);
        }
        List<String> names = candidates.size() > CHAIN_ENTITIES ? new ArrayList<>(candidates.subList(0, CHAIN_ENTITIES)) : candidates;
        if (names.isEmpty()) return "";
        if (budget.writeUpTimeUp()) { log.accept(noTime(budget, String.join(", ", names))); return ""; }
        // the run's model chooses among them, once, on the step's turn, as the first part's names are chosen
        if (canTakeTurn(budget)) names = choose(ask, candidates, findings, CHAIN_ENTITIES, List.of(), false);
        if (names.isEmpty()) return "";
        return part(ask, names, budget, "the findings name", "the people, organisations and things the findings name", findings);
    }

    /** The SUB-QUESTION line of a piece of evidence, with the sub-question as the plan gave it. */
    static final Pattern SUB_LINE = Pattern.compile("(?m)^SUB-QUESTION: .*$");

    /** The evidence with each piece's sub-question read without its perspective's label, one of {@code labels} ({@link Perspectives#unlabelled}). */
    static String withoutLabels(String evidence, Collection<String> labels) { return withoutLabels(evidence, labels, false); }

    /** The same, each piece's sub-question read as {@link #asRead} reads it. */
    static String withoutLabels(String evidence, Collection<String> labels, boolean given) {
        if (evidence == null || evidence.indexOf('[') < 0) return evidence == null ? "" : evidence;
        return SUB_LINE.matcher(evidence).replaceAll(m -> Matcher.quoteReplacement(asRead(m.group(), labels, given)));
    }

    /** The pieces of evidence the picture steps wrote, and a picture's note wherever it stands: not findings for the second part to read names from. */
    static final Pattern PICTURE_PIECES = Pattern.compile("(?m)^(?:SUB-QUESTION: pictures (?:of|kept|for) .*|SUMMARY: (?:The library looked for pictures|The library looked for a picture|Pictures the model that sees judged) .*|- A picture judged to show .*)$");

    /** "no time left for pictures of …: 17.0 min left, the write-up's estimate is 17.7 min" — one line with the numbers, so a reader need not compute them from the trace. */
    static String noTime(Researcher.Budget budget, String names) {
        return "pictures: no time left for pictures of " + names + ": " + minutes(budget.deadlineMs() - System.currentTimeMillis()) + " min left, the write-up's estimate is " + minutes(budget.wrapUpMs()) + " min";
    }

    static String minutes(long ms) { return String.format(Locale.ROOT, "%.1f", Math.max(0, ms) / 60_000.0); }

    /** The entities a part searched, so the second part does not search the first part's again. */
    private final Set<String> searchedEntities = ConcurrentHashMap.newKeySet();

    /**
     * One part: each entity searched by its name with the question's subject beside it, the candidates judged in the ask's connection, the
     * yeses kept as evidence, one turn each. An entity or a subject that is an initialism is given its meaning first, once a run ({@link
     * #meaningOf}, with {@code findings} when the part has them), on the held turn its search takes: the ask is one short call, as each of
     * the judge calls the turn already covers is.
     */
    private String part(Researcher.Ask ask, List<String> entities, Researcher.Budget budget, String because, String of, String findings) {
        String subject = subject(ask);   // the longest of the question's names the run's model chose (2026-12-06)
        StringBuilder notes = new StringBuilder(); List<String> done = new ArrayList<>();
        for (String entity : entities) {
            String bareWords = subject.isEmpty() || entity.equalsIgnoreCase(subject) || entity.toLowerCase(Locale.ROOT).contains(subject.toLowerCase(Locale.ROOT)) || subject.toLowerCase(Locale.ROOT).contains(entity.toLowerCase(Locale.ROOT)) ? entity : entity + " " + subject;
            if (searched.contains(bareWords.toLowerCase(Locale.ROOT)) || searched.contains(entity.toLowerCase(Locale.ROOT))) { log.accept("pictures: \"" + bareWords + "\" was searched already; not again"); continue; }
            if (!budget.takeHeld()) {
                log.accept(budget.writeUpTimeUp() ? noTime(budget, entity) : "pictures: no turn left for pictures of " + entity + ": " + budget.used() + " of " + budget.ceiling() + " turns used, " + budget.reserve() + " kept for the write-up");
                break;
            }
            searchedEntities.add(entity);
            String why = because + " " + entity + (subject.isEmpty() || entity.equals(subject) ? "" : " beside " + subject);
            // the judge is asked for the entity in the ask's own connection, not a bare noun: "Athens" alone passed a coin from elsewhere (2026-11-08)
            String bareCriteria = bareWords.equals(entity) ? entity : entity + ", in connection with " + subject;
            // and an initialism with its meaning beside it: "in connection with Which MCP" kept a finger joint's diagram for a protocol (2026-12-06)
            meaningOf(subject, findings); meaningOf(entity, findings);
            String said = asSaid(subject), ent = asSaid(entity);
            String words = withAsides(bareWords.equals(entity) ? ent : ent + " " + said), criteria = withAsides(bareCriteria.equals(entity) ? ent : ent + ", in connection with " + said);
            Images.Result r = Images.find(store, words, CHAIN_COUNT);
            searches.incrementAndGet(); searched.add(bareWords.toLowerCase(Locale.ROOT));
            // a person's first confirmed likeness becomes the reference for the rest of the pass: the candidates after it are judged beside it
            Pass pass = new Pass(entity);
            Picture known = personReference.get(entity.toLowerCase(Locale.ROOT));
            if (known != null) { try { pass.reference(referenceFor(known)); } catch (IOException ignored) { } }
            int[] keptHere = {0}, judgedHere = {0};
            judgeAll(criteria, r.found(), pass, l -> {
                if (l.judged() == null) return;
                judgedHere[0]++;
                if (!l.judged().yes()) return;
                if (keptHere[0] >= CHAIN_KEEP) { event.accept("picture", traced(l, entity, criteria, "", "the " + CHAIN_KEEP + " allowed for this entity were kept already")); return; }
                Picture p = keep(l, "pictures of " + entity, why);
                if (p != null) { keptHere[0]++; notes.append(p.note()).append('\n'); seed(pass, p); }
            });
            if (keptHere[0] > 0) done.add(entity);
            log.accept("pictures: \"" + words + "\" searched because " + why + ": " + r.found().size() + " found" + (r.answered().isEmpty() ? " (no engine answered)" : " through " + String.join(" and ", r.answered())) + ", " + judgedHere[0] + " judged against \"" + criteria + "\"" + pass.said() + ", " + keptHere[0] + " kept");
            ObjectNode o = J.createObjectNode(); o.put("entity", entity); o.put("words", words); o.put("why", why); o.put("when", because.startsWith("the question") ? "before the workers" : "after the workers"); o.put("criteria", criteria); o.put("found", r.found().size()); o.put("judged", judgedHere[0]); o.put("kept", keptHere[0]); if (pass.against > 0) { o.put("beside", pass.against); o.put("reference", pass.referenceId); }
            event.accept("picture_chain", o);
        }
        if (notes.isEmpty()) return "";
        return "SUB-QUESTION: pictures of " + String.join(", ", done) + "\nSUMMARY: The library looked for pictures of " + of + " and had the model that sees pictures ("
                + eyes.model() + ") judge each against the name; the ones it said yes to are kept on the shelves and listed below as sources.\nEVIDENCE:\n" + notes.toString().strip();
    }

    /**
     * The pictures kept this run that no note names, as one piece of evidence in the workers' shape, so the references and the evidence
     * table carry every kept picture whether or not the worker noted it; "" when every kept picture is noted already.
     */
    String unnoted(String evidence) {
        StringBuilder b = new StringBuilder();
        for (Picture p : kept) if (evidence == null || !evidence.contains(p.locator())) b.append(p.note()).append('\n');
        if (b.isEmpty()) return "";
        return "SUB-QUESTION: pictures kept this run\nSUMMARY: Pictures the model that sees judged to show what a worker asked for, kept on the shelves with their verdicts and not noted by the worker; listed here so the report's references carry them.\nEVIDENCE:\n" + b.toString().strip();
    }

    /** The kept pictures judged to show a person, the seeds of a search by likeness in the next increment ({@link Images.Likeness}); every kept yes until a picture says what it shows. */
    List<Picture> seeds() { return List.copyOf(kept); }

    // ---- the report ----

    /** The line a Markdown picture is, on its own: its words and its address under this library. */
    static final Pattern IMAGE_LINE = Pattern.compile("(?m)^[ \\t]*!\\[([^\\]]*)\\]\\(([^)\\s]+)\\)[ \\t]*$");

    /**
     * The report's pictures as the writer placed them, checked: a line that shows a picture stays only when the picture is one the
     * library keeps ({@code /images/<file>} and the file is there), the first {@link #SHOW_AT_MOST} of them; the rest, and a picture of
     * the web the writer wrote on its own, are taken off, the log saying so.
     */
    static String shown(LibraryStore store, String text, Consumer<String> log) { return shown(store, text, log, Set.of()); }

    /** The same; the pictures at the served addresses in {@code first} — the writer's own asks — are shown before the others when more than {@link #SHOW_AT_MOST} are placed. */
    static String shown(LibraryStore store, String text, Consumer<String> log, Set<String> first) {
        if (text == null || text.indexOf("![") < 0) return text == null ? "" : text;
        Matcher m = IMAGE_LINE.matcher(text);
        List<String> srcs = new ArrayList<>(); List<Boolean> keptLine = new ArrayList<>();
        while (m.find()) { String src = m.group(2); srcs.add(src); keptLine.add(store != null && src.startsWith("/images/") && Images.kept(store, src.substring("/images/".length())) != null); }
        // which placed lines show: kept pictures only, the writer's own asks first, then the rest in the report's order, SHOW_AT_MOST in all
        Set<Integer> show = new HashSet<>();
        for (int pass = 0; pass < 2; pass++)
            for (int i = 0; i < srcs.size() && show.size() < SHOW_AT_MOST; i++)
                if (keptLine.get(i) && (pass == 0) == (first != null && first.contains(srcs.get(i)))) show.add(i);
        m.reset();
        StringBuilder out = new StringBuilder();
        int i = -1, dropped = 0;
        while (m.find()) { i++; if (show.contains(i)) continue; dropped++; m.appendReplacement(out, ""); }
        m.appendTail(out);
        int shown = show.size();
        if (dropped > 0 && log != null) log.accept("pictures: " + dropped + " picture line(s) the writer placed taken off the report (" + (shown >= SHOW_AT_MOST ? "more than " + SHOW_AT_MOST + ", or " : "") + "not a picture this library keeps); " + shown + " shown");
        return dropped == 0 ? text : out.toString().replaceAll("\n{3,}", "\n\n");
    }

    /** What the references say of a work that is a kept picture: "(a picture, kept as …, from the page …; judged "…": yes — …)"; "" for a work that is not one. */
    static String referenceNote(LibraryStore store, Path rp, List<Picture> runKept) {
        Images.Shelved s = pictureAt(store, rp);
        if (s == null) return "";
        StringBuilder b = new StringBuilder("  (a picture, kept as ").append(s.id());
        if (Images.DOCUMENT.equals(s.source())) b.append(", read out of the document ").append(s.page());
        else if (!s.page().isBlank()) b.append(", from the page ").append(s.page());
        Images.Judged now = judgedThisRun(s, runKept);   // an entry kept on an earlier run carries no verdict against this run's criteria: this run's stands
        if (now != null) b.append("; judged \"").append(now.criteria()).append("\": ").append(now.verdict().word()).append(now.why().isBlank() ? "" : " — " + now.why());
        else if (s.verdict() != Images.Verdict.UNJUDGED) b.append("; judged \"").append(s.criteria()).append("\": ").append(s.verdict().word()).append(s.why().isBlank() ? "" : " — " + s.why());
        return b.append(')').toString();
    }

    /** This run's judgement of the picture an entry is, when the run judged and kept it; null otherwise. */
    static Images.Judged judgedThisRun(Images.Shelved s, List<Picture> runKept) {
        if (runKept == null) return null;
        for (Picture p : runKept) if (p.kept().id().equals(s.id()) && p.judged() != null) return p.judged();
        return null;
    }

    /** The kept picture a work's capture is, by the capture's path as the references found it; null for a work that is not one. */
    static Images.Shelved pictureAt(LibraryStore store, Path rp) {
        if (store == null || rp == null || !Images.KIND.equals(RawCapture.field(rp, "kind"))) return null;
        return Images.shelved(store, rp);
    }

    /** What the writer is told beside a picture's line in the SOURCES list: the one line that shows it, to copy. */
    static String writerNote(LibraryStore store, Path rp, List<Picture> runKept) {
        Images.Shelved s = pictureAt(store, rp);
        if (s == null) return "";
        Images.Judged now = judgedThisRun(s, runKept);
        String judged = now != null ? ", judged \"" + now.criteria() + "\": " + now.verdict().word() : s.verdict() == Images.Verdict.UNJUDGED ? "" : ", judged \"" + s.criteria() + "\": " + s.verdict().word();
        String line = "![" + s.title().replace("]", ")") + "](" + s.url() + ")";
        Picture p = pictureThisRun(s, runKept);
        if (p != null && !p.section().isEmpty()) return "  — a picture" + judged + "; it belongs to the section on \"" + p.section() + "\": to show it, put this line on a line of its own under the paragraph of that section: " + line;
        return "  — a picture" + judged + "; to show it, put this line on a line of its own under the paragraph that cites it: " + line;
    }

    /** The picture of this run an entry is, when the run kept it; null otherwise. */
    static Picture pictureThisRun(Images.Shelved s, List<Picture> runKept) {
        if (runKept == null) return null;
        for (Picture p : runKept) if (p.kept().id().equals(s.id())) return p;
        return null;
    }

    /** A hosted seeing entry's tokens on the run's tally, as the translator's are; nothing for a local one or when no picture was judged. */
    void tally(LibraryStore store, String jobId, String reportId, long seconds) { tally(store, jobId, reportId, seconds, "filed"); }

    /** The same, with how the run ended ({@code status}): a run that files nothing writes its seeing entry's line all the same (0.8.5). */
    void tally(LibraryStore store, String jobId, String reportId, long seconds, String status) {
        if (eyes == null || !eyes.hosted() || store == null) return;
        long[] u; synchronized (usage) { u = usage.clone(); }
        if (u[0] + u[2] == 0) return;
        try { Spend.record(store, jobId, reportId, eyes, u, eyes.cost(u[0], u[1], u[2]), seconds, status, "pictures"); } catch (IOException ignored) { /* the tally is a record, not a gate */ }
    }

    /** The run's tokens on the seeing entry so far: prompt, cached, completion. */
    long[] usage() { synchronized (usage) { return usage.clone(); } }
}
