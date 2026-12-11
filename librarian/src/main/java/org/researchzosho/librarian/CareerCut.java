package org.researchzosho.librarian;

import org.researchzosho.files.JsonFiles;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.researchzosho.librarian.CareerSources.Opening;

import java.io.IOException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.text.Normalizer;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The cut (docs/DESIGN_CAREER.md, step 3): which openings the career search keeps, by what the person decided. The model turns the
 * decided topics into the words postings use, once for each change in what the person wants; after that the cut is words matched
 * against titles and places, with no model, so thousands of openings are cut in a moment and the same openings always cut the same
 * way. A guess never cuts: the library's guesses only order what passes. The person can set the cut's words themselves; then it is
 * theirs, and a change in what they want does not make it again until they ask.
 */
public final class CareerCut {
    private CareerCut() { }

    private static final ObjectMapper M = new ObjectMapper();

    /**
     * {@code titles}: a title must contain one of these, [] for any title; {@code titlesAlso}: and one of these as well, when what the person
     * decided has two sides a title must both show (a founding role that is an engineering one); {@code titlesNot}: a title with one is out;
     * {@code areas}: the words of the area the person's roles name, which a title made of a rank word alone, VP, Director, Head of, must
     * carry, since a VP is a VP of something while a CTO is a role by itself; {@code maxPeople}, {@code minPeople}: the company size decided,
     * as numbers (0 when not decided), which cut a company the library knows to be far outside them; {@code places}: the
     * place must name one, [] for anywhere; {@code remote}: only, fine, no, or "" when not decided; {@code remoteWhere}: where a remote
     * opening may be based, [] for anywhere; {@code preferTitles}, {@code preferPlaces}: from the guesses, for the order only.
     * {@code by}: library or you; {@code at}: the day it was made; {@code basis}: what it was made from, to tell when it is out of date.
     * {@code nearby}: the towns within {@code nearKm} of each city the places name, from Wikidata, which the place also matches; a place
     * decided as a city means the city and what is near it, not the city's name alone. {@code searchTitles}: the whole titles the search
     * looks for on the hiring systems' pages, the person's own words for the role and the same title in the language of their place's
     * postings (0.8.4). {@code alsoTitles}: the other whole titles under which postings offer the same work, which the cut lets through and
     * the search does not look for. When the cut has whole titles, a posting's title has the role when it holds every word that tells one
     * kind of work from another of one of them, in any order, with other words between ({@link #holdsTitle}); the single words in
     * {@code titles} then serve the readers' searches, and a cut with no whole titles (one the person set in their own words) is judged by
     * them as before.
     */
    public record Cut(List<String> titles, List<String> titlesAlso, List<String> titlesNot, List<String> areas, List<String> places, String remote, List<String> remoteWhere,
                      List<String> preferTitles, List<String> preferPlaces, int maxPeople, int minPeople, String by, String at, String basis, List<String> nearby, int nearKm,
                      List<String> searchTitles, List<String> alsoTitles, String placeGuess, List<String> around, Map<String, TownAt> townsAt, String remoteHome) {
        /**
         * {@code remoteHome}: the person's own country, where their remote work is taken to be when they want remote work and named no
         * place for it (0.8.5): decided when the openings are judged ({@link #withRemoteHome}), never kept with the cut; "" when a remote
         * place is named, when remote work is not wanted, or when no country is known. A posting remote in another country only is then a
         * near miss that says so, never a fit.
         */
        public Cut(List<String> titles, List<String> titlesAlso, List<String> titlesNot, List<String> areas, List<String> places, String remote, List<String> remoteWhere,
                   List<String> preferTitles, List<String> preferPlaces, int maxPeople, int minPeople, String by, String at, String basis, List<String> nearby, int nearKm,
                   List<String> searchTitles, List<String> alsoTitles, String placeGuess, List<String> around, Map<String, TownAt> townsAt) {
            this(titles, titlesAlso, titlesNot, areas, places, remote, remoteWhere, preferTitles, preferPlaces, maxPeople, minPeople, by, at, basis, nearby, nearKm, searchTitles, alsoTitles, placeGuess, around, townsAt, "");
        }
        /** {@code townsAt}: each town the library looked up, by the place as the cut writes it: where it took it to be, and another of the name (0.8.5). */
        public Cut(List<String> titles, List<String> titlesAlso, List<String> titlesNot, List<String> areas, List<String> places, String remote, List<String> remoteWhere,
                   List<String> preferTitles, List<String> preferPlaces, int maxPeople, int minPeople, String by, String at, String basis, List<String> nearby, int nearKm,
                   List<String> searchTitles, List<String> alsoTitles, String placeGuess, List<String> around) {
            this(titles, titlesAlso, titlesNot, areas, places, remote, remoteWhere, preferTitles, preferPlaces, maxPeople, minPeople, by, at, basis, nearby, nearKm, searchTitles, alsoTitles, placeGuess, around, Map.of());
        }
        /**
         * {@code around}: the places of the cut that are only the state or the country of a town in it (0.8.5): "Texas" beside "Austin"
         * when the person said "Austin, Texas". They are no place of their own: an opening there and not in the town's area is a near miss.
         */
        public Cut(List<String> titles, List<String> titlesAlso, List<String> titlesNot, List<String> areas, List<String> places, String remote, List<String> remoteWhere,
                   List<String> preferTitles, List<String> preferPlaces, int maxPeople, int minPeople, String by, String at, String basis, List<String> nearby, int nearKm,
                   List<String> searchTitles, List<String> alsoTitles, String placeGuess) {
            this(titles, titlesAlso, titlesNot, areas, places, remote, remoteWhere, preferTitles, preferPlaces, maxPeople, minPeople, by, at, basis, nearby, nearKm, searchTitles, alsoTitles, placeGuess, List.of());
        }
        public Cut(List<String> titles, List<String> titlesAlso, List<String> titlesNot, List<String> areas, List<String> places, String remote, List<String> remoteWhere,
                   List<String> preferTitles, List<String> preferPlaces, int maxPeople, int minPeople, String by, String at, String basis, List<String> nearby, int nearKm,
                   List<String> searchTitles, List<String> alsoTitles) {
            this(titles, titlesAlso, titlesNot, areas, places, remote, remoteWhere, preferTitles, preferPlaces, maxPeople, minPeople, by, at, basis, nearby, nearKm, searchTitles, alsoTitles, "");
        }
        public Cut(List<String> titles, List<String> titlesAlso, List<String> titlesNot, List<String> areas, List<String> places, String remote, List<String> remoteWhere,
                   List<String> preferTitles, List<String> preferPlaces, int maxPeople, int minPeople, String by, String at, String basis, List<String> nearby, int nearKm,
                   List<String> searchTitles) {
            this(titles, titlesAlso, titlesNot, areas, places, remote, remoteWhere, preferTitles, preferPlaces, maxPeople, minPeople, by, at, basis, nearby, nearKm, searchTitles, List.of());
        }
        public Cut(List<String> titles, List<String> titlesAlso, List<String> titlesNot, List<String> areas, List<String> places, String remote, List<String> remoteWhere,
                   List<String> preferTitles, List<String> preferPlaces, int maxPeople, int minPeople, String by, String at, String basis, List<String> nearby, int nearKm) {
            this(titles, titlesAlso, titlesNot, areas, places, remote, remoteWhere, preferTitles, preferPlaces, maxPeople, minPeople, by, at, basis, nearby, nearKm, List.of(), List.of());
        }
        public Cut(List<String> titles, List<String> titlesAlso, List<String> titlesNot, List<String> areas, List<String> places, String remote, List<String> remoteWhere,
                   List<String> preferTitles, List<String> preferPlaces, int maxPeople, int minPeople, String by, String at, String basis) {
            this(titles, titlesAlso, titlesNot, areas, places, remote, remoteWhere, preferTitles, preferPlaces, maxPeople, minPeople, by, at, basis, List.of(), 0);
        }
        public static final Cut NONE = new Cut(List.of(), List.of(), List.of(), List.of(), List.of(), "", List.of(), List.of(), List.of(), 0, 0, "library", "", "");
        /** The same cut with the towns near its cities. */
        Cut near(List<String> towns, int km) { return new Cut(titles, titlesAlso, titlesNot, areas, places, remote, remoteWhere, preferTitles, preferPlaces, maxPeople, minPeople, by, at, basis, towns, km, searchTitles, alsoTitles, placeGuess, around, townsAt, remoteHome); }
        /** The same cut with other words kept out. */
        Cut keepingOut(List<String> not) { return new Cut(titles, titlesAlso, not, areas, places, remote, remoteWhere, preferTitles, preferPlaces, maxPeople, minPeople, by, at, basis, nearby, nearKm, searchTitles, alsoTitles, placeGuess, around, townsAt, remoteHome); }
        /** The same cut with where the library placed its towns. */
        Cut placing(Map<String, TownAt> at) { return new Cut(titles, titlesAlso, titlesNot, areas, places, remote, remoteWhere, preferTitles, preferPlaces, maxPeople, minPeople, by, this.at, basis, nearby, nearKm, searchTitles, alsoTitles, placeGuess, around, at, remoteHome); }
        /** The same cut with the states and countries that are only around its towns. */
        Cut aroundTowns(List<String> a) { return new Cut(titles, titlesAlso, titlesNot, areas, places, remote, remoteWhere, preferTitles, preferPlaces, maxPeople, minPeople, by, at, basis, nearby, nearKm, searchTitles, alsoTitles, placeGuess, a, townsAt, remoteHome); }
        /** The same cut with the country its remote work is taken to be in ("" for none). */
        Cut homeForRemote(String home) { return new Cut(titles, titlesAlso, titlesNot, areas, places, remote, remoteWhere, preferTitles, preferPlaces, maxPeople, minPeople, by, at, basis, nearby, nearKm, searchTitles, alsoTitles, placeGuess, around, townsAt, home == null ? "" : home); }
        /** The places that are places of their own: the cut's places but those only around its towns. */
        public List<String> ownPlaces() { return places.stream().filter(p -> around.stream().noneMatch(a -> a.equalsIgnoreCase(p))).toList(); }
        /**
         * The place the library guesses from the person's record while they have decided none (0.8.4): "" when a place is decided, when
         * the record gives none, or when remote only is decided. It cuts nothing; the openings there come first, as their own group.
         */
        public String guessedPlace() { return places.isEmpty() && !remote.equals("only") ? placeGuess : ""; }
        /** The whole titles that count as the role: those the search looks for, then the others for the same work. */
        public List<String> wholeTitles() { List<String> w = new ArrayList<>(searchTitles); for (String t : alsoTitles) if (w.stream().noneMatch(x -> x.equalsIgnoreCase(t))) w.add(t); return w; }
        /** Whether nothing about the role or the place cuts: every opening passes, and the guesses only order them. */
        public boolean cutsNothing() { return titles.isEmpty() && titlesAlso.isEmpty() && places.isEmpty() && remote.isEmpty(); }
    }

    static Path file(LibraryStore store, Career.Seeker s) { return CareerFind.dir(store, s).resolve("cut.json"); }

    /** The cut as kept; null when none was made. */
    public static Cut kept(LibraryStore store, Career.Seeker s) throws IOException {
        Path f = file(store, s);
        if (!Files.isRegularFile(f)) return null;
        JsonNode j = JsonFiles.read(M, f);
        String remote = j.path("remote").asText("");
        if (remote.equals("only") && j.path("places").size() > 0 && j.path("remote_where").size() == 0 && j.path("by").asText("library").equals("library")) remote = "fine";   // a place and remote both: remote counts beside the place; "only" is the person's to say
        Cut c = new Cut(list(j.path("titles")), list(j.path("titles_also")), list(j.path("titles_not")), list(j.path("areas")), list(j.path("places")), remote, list(j.path("remote_where")),
                list(j.path("prefer_titles")), list(j.path("prefer_places")), j.path("max_people").asInt(0), j.path("min_people").asInt(0), j.path("by").asText("library"), j.path("at").asText(""), j.path("basis").asText(""),
                list(j.path("nearby")), j.path("near_km").asInt(0), list(j.path("search_titles")), list(j.path("also_titles")), j.path("place_guess").asText(""), list(j.path("around")), townsAt(j));
        c = healed(store, s, c);   // a town placed in the larger of two countries by the rule before 0.8.5's question: placed in neither, and asked
        return c.by().equals("library") ? withoutContradictions(c) : c;   // one the model wrote before 0.8.4's check; the person's own stands as they set it, and is said
    }

    static void save(LibraryStore store, Career.Seeker s, Cut c) throws IOException {
        Files.createDirectories(file(store, s).getParent());
        JsonFiles.write(M.writerWithDefaultPrettyPrinter(), file(store, s), json(c));
    }

    /** The cut as it is kept: every field, so a run's record can carry its own. */
    public static ObjectNode json(Cut c) {
        ObjectNode o = M.createObjectNode();
        put(o, "titles", c.titles()); put(o, "titles_also", c.titlesAlso()); put(o, "titles_not", c.titlesNot()); put(o, "areas", c.areas()); put(o, "places", c.places()); o.put("remote", c.remote()); put(o, "remote_where", c.remoteWhere());
        put(o, "prefer_titles", c.preferTitles()); put(o, "prefer_places", c.preferPlaces()); o.put("max_people", c.maxPeople()).put("min_people", c.minPeople()).put("by", c.by()).put("at", c.at()).put("basis", c.basis());
        put(o, "nearby", c.nearby()); o.put("near_km", c.nearKm()).put("near_lookup", NEAR_LOOKUP);
        put(o, "search_titles", c.searchTitles());
        put(o, "also_titles", c.alsoTitles());
        o.put("place_guess", c.placeGuess());
        put(o, "around", c.around());
        ObjectNode at = o.putObject("towns_at");
        c.townsAt().forEach((town, t) -> {
            ObjectNode x = at.putObject(town).put("where", t.where()).put("namesake", t.namesake());
            if (!t.either().isEmpty()) put(x, "either", t.either());
            if (!t.other().isEmpty()) x.put("other", t.other());
            if (!t.assumed().isEmpty()) x.put("assumed", t.assumed());
            if (!t.later().isEmpty()) x.put("later", t.later());
        });
        return o;
    }

    /** Where the library placed each town of a cut as kept; none in a cut kept before 0.8.5. */
    static Map<String, TownAt> townsAt(JsonNode j) {
        Map<String, TownAt> out = new LinkedHashMap<>();
        j.path("towns_at").properties().forEach(e -> {
            JsonNode x = e.getValue();
            out.put(e.getKey(), new TownAt(x.path("where").asText(""), x.path("namesake").asText(""), list(x.path("either")), x.path("other").asText(""), x.path("assumed").asText(""), x.path("later").asText("")));
        });
        return out;
    }

    /** A cut read back as kept, with no healing: a run's own, as the run used it. */
    public static Cut fromJson(JsonNode j) {
        return new Cut(list(j.path("titles")), list(j.path("titles_also")), list(j.path("titles_not")), list(j.path("areas")), list(j.path("places")), j.path("remote").asText(""), list(j.path("remote_where")),
                list(j.path("prefer_titles")), list(j.path("prefer_places")), j.path("max_people").asInt(0), j.path("min_people").asInt(0), j.path("by").asText("library"), j.path("at").asText(""), j.path("basis").asText(""),
                list(j.path("nearby")), j.path("near_km").asInt(0), list(j.path("search_titles")), list(j.path("also_titles")), j.path("place_guess").asText(""), list(j.path("around")), townsAt(j));
    }

    /** What the cut is made from: the topics with their states and words, and what is kept out. A change in it makes the library's cut again. */
    static String basis(LibraryStore store, Career.Seeker s) throws IOException { return basis(store, s, MADE); }

    /**
     * How the library makes a cut: a change here makes every library-made cut again, once (3: with the whole titles the search looks for;
     * 4: the other titles of the same work, and a title judged whole, 0.8.4; 5: its places told apart as town, state or country, and an
     * answer cut short never kept; 6: a level or a seat that runs people kept out only on the person's own words, a seat for someone in
     * training only for a person whose record shows work held in the field, no level on a title unless the person asked for it alone, the
     * words of the executive's and the founder's cases only for a person in one, 0.8.5). A cut the person set is theirs and is never made
     * again by it.
     */
    static final int MADE = 6;

    /** The basis as the library's way of making a cut {@code made} would give it. */
    static String basis(LibraryStore store, Career.Seeker s, int made) throws IOException {
        StringBuilder b = new StringBuilder();
        for (JsonNode d : Career.wantsKept(store, s).path("dimensions")) b.append(d.path("dimension").asText()).append('|').append(d.path("state").asText()).append('|').append(d.path("want").asText()).append('\n');
        for (String k : CareerSearch.keepOut(store, s)) b.append("out|").append(k).append('\n');
        JsonNode iv = CareerInterview.state(store, s);
        for (CareerInterview.Question q : CareerInterview.questions(iv)) if (q.tag().equals(CareerInterview.LOOK_FOR)) b.append("asked|").append(CareerInterview.answerOf(iv, q.n())).append('\n');
        b.append("made|").append(made).append('\n');
        return CareerSources.id(b.toString());
    }

    /** The cut for a search: the person's own as it is; the library's when it is still made from what the person wants now; else made again. */
    public static Cut current(LibraryStore store, Career.Seeker s) throws IOException {
        FELL_BACK.remove();
        Cut c = kept(store, s);
        if (c != null && (c.by().equals("you") || c.basis().equals(basis(store, s)))) return nearAgain(store, s, c);
        try { return make(store, s); }
        catch (RuntimeException e) {   // the model down, out of time, cut short or answering no cut: the cut made before stands for this search (0.8.5)
            if (c == null) throw e;
            String why = e instanceof CutShort ? "the model's answer was cut short twice" : "the model did not answer";
            boolean role = false;   // a role decided and a filter without titles: one made of an answer cut short before 0.8.5, nothing to search with
            for (JsonNode d : Career.wantsKept(store, s).path("dimensions")) role |= d.path("dimension").asText("").equals("role") && d.path("state").asText("").equals("decided");
            if (role && c.titles().isEmpty() && c.wholeTitles().isEmpty() && c.titlesAlso().isEmpty())
                throw new IllegalStateException("The search did not run: " + why + " when the library made your filter again, and the filter made on " + c.at()
                        + " has no titles to search with. Check that the model server is running, then search again.", e);
            String said = "Your search used the filter made on " + c.at() + ", because " + why + "; it is made again at the next search.";
            Career.log(store, s, said);
            FELL_BACK.set(said);
            return nearAgain(store, s, c);
        }
    }

    /** What the last {@link #current} said when the model gave no new cut and the cut made before stood; "" when it made one (0.8.5). */
    static final ThreadLocal<String> FELL_BACK = ThreadLocal.withInitial(() -> "");

    /** How the prompt's kept-out words end, and how they end when the model is asked again after it ran on (0.8.5). */
    static final String TITLES_NOT_END = "keep out. [] when none.\n", TITLES_NOT_END_BOUNDED = "keep out. At most twelve, the most telling first. [] when none.\n";

    /** The model's answer for the cut ran out of room twice before it closed (0.8.5). */
    static final class CutShort extends IllegalStateException {
        CutShort() { super("The model's answer for the filter was cut short twice, so the search has no new filter to use. Type /career cut again to try once more."); }
    }

    /**
     * Whether a model's answer was cut short before its JSON object closed (0.8.5): its first brace never closes, strings aside. A cut
     * made from such an answer loses every field after the cut-off (a nurse's kept-out words ran on to the limit and left her search
     * no titles at all, the builders' tries of 2026-11-27).
     */
    static boolean cutShort(String said) {
        if (said == null) return false;
        int a = said.indexOf('{');
        if (a < 0) return false;
        int depth = 0;
        boolean inString = false, escaped = false;
        for (int i = a; i < said.length(); i++) {
            char ch = said.charAt(i);
            if (inString) { if (escaped) escaped = false; else if (ch == '\\') escaped = true; else if (ch == '"') inString = false; continue; }
            if (ch == '"') inString = true;
            else if (ch == '{') depth++;
            else if (ch == '}' && --depth == 0) return false;
        }
        return true;
    }

    /**
     * The person's own words (0.8.5): what they decided, what they asked the search to look for and what they keep out, as one text the
     * words are looked for in. A guess is the library's, never theirs: it cuts nothing.
     */
    static String theirWords(JsonNode wantsNode, String asked, List<String> keepOut) {
        StringBuilder b = new StringBuilder();
        for (JsonNode d : wantsNode.path("dimensions")) if (d.path("state").asText("").equals("decided")) b.append(d.path("want").asText("")).append('\n');
        b.append(asked == null ? "" : asked).append('\n');
        for (String k : keepOut) b.append(k).append('\n');
        return plainWords(b.toString());
    }

    /**
     * Whether a word the model's answer keeps out stands in the filter (0.8.5), by the person's own words and record: a word of the
     * founding or the executive case for a person in one ({@link #inItsCase}); a seat for someone in training ("Intern", "Apprentice",
     * "Graduate") for a person whose record shows work already held in the field ({@link #heldInField}), else as a level; a level ("Senior",
     * "Staff", "Junior") only when their words name it as one they do not want ({@link #namedUnwanted}); a seat that runs people ("Manager",
     * "Head of") only when their words rule out running people ({@link #runningRuledOut}). Any other word stands as the model wrote it.
     */
    static boolean stands(String word, JsonNode wantsNode, String asked, List<String> keepOut, List<String> held) {
        if (caseWord(word)) return inItsCase(word, wantedWords(wantsNode, asked), theirWords(wantsNode, asked, keepOut));
        if (training(word)) return heldInField(held, wantsNode, asked) || namedUnwanted(word, wantsNode, asked, keepOut);
        if (level(word)) return namedUnwanted(word, wantsNode, asked, keepOut);
        if (seat(word)) return runningRuledOut(wantsNode, asked, keepOut);
        return true;
    }

    /**
     * Whether the person's words name a level or a seat for someone in training as one they do not want (0.8.5): a keep-out of theirs holds
     * it ("junior roles" for Junior, "internships" for Intern), or a part of what they decided or asked, between two marks, holds a word of
     * refusal followed by it with only small words between ("no junior roles", "not a junior post", "pas de stagiaire"). "Senior carpenter"
     * and "nothing below senior" name no level they do not want.
     */
    static boolean namedUnwanted(String word, JsonNode wantsNode, String asked, List<String> keepOut) {
        String what = named(word);
        Pattern in = Pattern.compile("(?iu)(?<![\\p{L}\\p{N}])(" + what + ")(?![\\p{L}\\p{N}])"), refused = Pattern.compile("(?iu)" + REFUSAL + "(?:[\\s'’]+(?:" + FILLER + "))*[\\s'’]+(" + what + ")(?![\\p{L}\\p{N}])");
        for (String k : keepOut) if (in.matcher(k).find()) return true;
        for (String part : parts(wantedWords(wantsNode, asked))) if (refused.matcher(part).find()) return true;
        return false;
    }

    /**
     * The words that name a level or a seat for someone in training, as a pattern: a level with its short and accented forms; a seat for
     * someone in training with its plural and its -ship ("internships" names Intern, "graduates" Graduate Programme).
     */
    private static String named(String word) {
        if (training(word)) {
            String base = word.strip().replaceAll(SEAT_END, "").toLowerCase(Locale.ROOT).replaceAll("ships?$", "").replaceAll("(?<=\\p{L}{4})s$", "");
            return String.join("[\\s-]+", Arrays.stream(base.split("[\\s-]+")).map(Pattern::quote).toList()) + "(?:s|ship|ships)?";
        }
        return switch (levelKey(word)) {
            case "senior" -> "senior|sénior|sênior|sr\\.?|confirmée?";
            case "junior" -> "junior|júnior|jr\\.?|débutante?";
            default -> String.join("[\\s-]+", Arrays.stream(word.strip().split("[\\s-]+")).map(Pattern::quote).toList());
        };
    }

    /**
     * Whether the person's words rule out running people (0.8.5): a keep-out of theirs names such a seat or management ("Manager", "people
     * management"), or a part of what they decided or asked, between two marks, holds a word of refusal and after it words about running
     * people ("without a team to run", "no more managing people", "sans équipe à encadrer"). Words of refusal about something else ("not a
     * permanent post") rule out no seat; a guess of the library's is never theirs.
     */
    static boolean runningRuledOut(JsonNode wantsNode, String asked, List<String> keepOut) {
        for (String k : keepOut) if (SEAT.matcher(k).find() || MANAGEMENT.matcher(k).find()) return true;
        Pattern refused = Pattern.compile("(?iu)" + REFUSAL + "(?![\\p{L}]).*?(?<![\\p{L}])" + RUNS_PEOPLE.pattern().replace("(?iu)", ""));
        for (String part : parts(wantedWords(wantsNode, asked))) if (refused.matcher(part).find()) return true;
        return false;
    }

    /**
     * Whether the person's record shows work already held in the field they want (0.8.5): a role among the facts they handed over (the
     * record's roles, the title before " at "), itself no seat for someone in training, whose title shares a word naming the work with what
     * they decided as their role or asked the search to look for: a word of four letters or more that is no level, no seat, no word about
     * running people and no small word ("registered nurse" held, "Registered nurse" wanted). A headline or a course of study is no role held.
     */
    static boolean heldInField(List<String> held, JsonNode wantsNode, String asked) {
        Set<String> want = new HashSet<>(workWords(asked));
        for (JsonNode d : wantsNode.path("dimensions"))
            if (d.path("dimension").asText("").equals("role") && d.path("state").asText("").equals("decided")) want.addAll(workWords(d.path("want").asText("")));
        for (String h : held) if (!TRAINING_IN.matcher(h).find() && workWords(h).stream().anyMatch(want::contains)) return true;
        return false;
    }

    /** The words of a title or a want that name a kind of work: four letters or more, no level, no seat, no word about running people and no small word. */
    private static List<String> workWords(String t) {
        List<String> out = new ArrayList<>();
        for (String w : titleTokens(t))
            if (w.length() >= 4 && !LEVELS.contains(w) && !SMALL.contains(w) && !SEAT.matcher(w).matches() && !RUNS_PEOPLE.matcher(w).lookingAt()) out.add(w);
        return out;
    }

    /** The parts of a text between two marks, where a word of refusal reaches: "hands-on, without a team to run" is two. */
    private static List<String> parts(String t) { return List.of((t == null ? "" : t).split("[.,;:!?\\n]+")); }

    /** A word of refusal, in the program's languages: no, not, never, without; kein, ohne; pas, sans; sin, nunca; não, sem; non, senza; не, без. */
    private static final String REFUSAL = "(?<![\\p{L}])(no|not|never|without|nothing|none|avoid|except|rather than|instead of|kein|keine|keinen|keiner|nicht|ohne|nie|niemals|"
            + "pas|sans|aucun|aucune|jamais|ni|sin|ningún|ninguna|ninguno|nada|nunca|não|nao|sem|nenhum|nenhuma|non|senza|nessun|nessuna|nessuno|не|без|ни|никогда)";
    /** Small words between a word of refusal and what it refuses: "no more junior roles", "pas de stagiaire". */
    private static final String FILLER = "a|an|the|any|more|longer|other|again|de|d|du|des|le|la|les|un|une|plus|ein|eine|einen|mehr|el|los|las|una|más|mas|um|uma|mais|il|lo|uno|di|del|della|più";
    /** A keep-out about management: "people management", "management roles". */
    private static final Pattern MANAGEMENT = Pattern.compile("(?iu)(?<![\\p{L}])(management|managing|manage|encadrement|management d'équipe|führung|personalverantwortung|gestión de equipos|gestão de equipes|gestione)(?![\\p{L}])");

    /**
     * A seat for someone in training, in the program's languages, as a title or a want writes it: an internship, a traineeship, an
     * apprenticeship, a student's or a graduate's seat ("Intern", "Graduate Programme", "Stagiaire", "Werkstudent", "Becario").
     */
    static boolean training(String w) {
        String x = w == null ? "" : w.strip().replaceAll(SEAT_END, "");
        return Pattern.compile("(?iu)(" + TRAINING_WORDS + ")").matcher(x).matches();
    }
    /** The words after a seat for someone in training that name the seat: "Graduate Programme", "Intern roles". */
    private static final String SEAT_END = "(?iu)[\\s-]+(program|programme|programs|programmes|scheme|schemes|role|roles|position|positions|post|posts)$";
    private static final String TRAINING_WORDS = "interns?|internships?|trainees?|traineeships?|apprentices?|apprenticeships?|students?|graduates?|new[\\s-]+grads?|co-?ops?|"
            + "stagiaires?|alternant(?:e|es|s)?|alternance|apprenti(?:e|es|s)?|apprentissage|praktikant(?:in|en|innen)?|praktikum|werkstudent(?:in|en|innen)?|auszubildende[rn]?|azubis?|"
            + "becari[oa]s?|prácticas|practicas|pasantes?|pasantías?|estagiári[oa]s?|estágio|tirocinant[ei]|tirocinio|stagista|stagisti";
    /** A seat for someone in training anywhere in a title. */
    private static final Pattern TRAINING_IN = Pattern.compile("(?iu)(?<![\\p{L}])(" + TRAINING_WORDS + ")(?![\\p{L}])");

    /** A level of the work, by the words the library already reads as such: Senior, Sr., Lead, Staff, Principal, Junior, Entry Level, II. */
    static boolean level(String w) {
        List<String> ws = titleTokens(w == null ? "" : w.replaceAll("\\.$", ""));
        return !ws.isEmpty() && ws.stream().allMatch(k -> LEVELS.contains(k) || List.of("senior", "junior").contains(SHORT.getOrDefault(k, "")));
    }

    /** A seat that runs people, in a title's words: Manager, Head of, Director, VP, Chief, Team Lead, and as the program's languages write them. */
    static boolean seat(String w) { return w != null && !level(w) && !training(w) && SEAT.matcher(w).find(); }

    static final Pattern SEAT = Pattern.compile("(?iu)(?<![\\p{L}])(manager|managers|director|head|vp|svp|evp|vice president|chief|supervisor|team lead|gm|general manager|"
            + "leiter|leiterin|leitung|directeur|directrice|chef|responsable|jefe|jefa|gerente|director|diretor|diretora|direttore|direttrice|responsabile|"
            + "руководитель|начальник|директор|部長|課長|マネージャー|팀장|부장|经理|主管|总监)(?![\\p{L}])");

    /** What the person wants in their own words (0.8.5): what they decided and what they asked the search to look for; not what they keep out. */
    static String wantedWords(JsonNode wantsNode, String asked) {
        StringBuilder b = new StringBuilder();
        for (JsonNode d : wantsNode.path("dimensions")) if (d.path("state").asText("").equals("decided")) b.append(d.path("want").asText("")).append('\n');
        return b.append(asked == null ? "" : asked).toString();
    }

    /**
     * A word the prompt gives to keep out for one case only (0.8.5): a seat beside an executive's without its power ({@link #BESIDE}:
     * "Field", "Deputy", "Chief of Staff"), or the other work of a founding team ("Recruiter", "Customer Success").
     */
    static boolean caseWord(String word) {
        String w = word == null ? "" : word.strip();
        return BESIDE.matcher(w).matches() || FOUNDING_OTHER.matcher(w).matches();
    }

    /**
     * Whether a word of a case stands in the filter (0.8.5): when what the person decided or asked names an executive's seat or a founding
     * one (the prompt gives "Assistant" and "Chief of Staff" in the founding case, and the library reads them as seats beside an executive's),
     * or when the word is in their own words. Any other word stands.
     */
    static boolean inItsCase(String word, String wanted, String theirs) {
        String w = word == null ? "" : word.strip();
        if (!caseWord(w) || founded(w, theirs)) return true;
        return EXECUTIVE.matcher(wanted).find() || FOUNDING.matcher(wanted).find();
    }

    /** The other work of a founding team that the prompt names, as a word kept out: Recruiter, Customer Success. */
    static final Pattern FOUNDING_OTHER = Pattern.compile("(?iu)(recruiters?|customer success)");
    /** A founding seat, in the program's languages: Founding Engineer, co-founder, fondateur, Gründer. */
    static final Pattern FOUNDING = Pattern.compile("(?iu)(founding|founder|co-?founder|fondat(eur|rice|ore)|cofondat(eur|rice|ore)|gründer|mitgründer|fundador|fundadora|cofundador|основател|сооснова|創業|창업|创始)");
    /** An executive's seat, in the program's languages: CTO, Chief Executive, VP, President, Director, Head of, Geschäftsführer, PDG. */
    static final Pattern EXECUTIVE = Pattern.compile("(?iu)(?<![\\p{L}])(cto|ceo|coo|cfo|cpo|cio|ciso|cmo|cro|cso|cdo|chief|vp|svp|evp|vice president|president|director|head of|managing director|general manager|"
            + "directeur|directrice|pdg|président|présidente|geschäftsführer|geschäftsführerin|vorstand|direktor|direktorin|presidente|directora|consejero delegado|amministratore delegato|"
            + "direttore|direttrice|diretor|diretora|директор|президент)(?![\\p{L}])|社長|取締役|執行役員|대표이사|사장|임원|总裁|总经理|首席");

    /** Words about running people, in the program's languages: what rules out a seat that runs them. */
    static final Pattern RUNS_PEOPLE = Pattern.compile("(?iu)(team|people|staff|reports|manag|lead|supervis|run\\b|running|équipe|encadr|gérer|diriger|equipo|gestion|dirigir|"
            + "liderar|mitarbeiter|führ|leit|squadra|gestir|guidare|equipe|gerir|chefiar|команд|руковод|управл|подчин|チーム|部下|管理|팀|부하|관리|团队|带领|下属)");

    /** Whether words are the person's own: in their words, word for word, case and marks aside, with a word of three letters at least. */
    static boolean founded(String said, String theirs) {
        String w = plainWords(said);
        if (w.isBlank() || !Pattern.compile("\\p{L}{3}").matcher(w).find()) return false;
        return (" " + theirs + " ").contains(" " + w + " ");
    }

    /** A text as words alone: lower case, its letters' accents as written, every mark between words one space. */
    private static String plainWords(String t) {
        return Normalizer.normalize(t == null ? "" : t, Normalizer.Form.NFKC).toLowerCase(Locale.ROOT).replaceAll("[^\\p{L}\\p{N}]+", " ").strip();
    }

    /**
     * A level word of a title as postings write it in the program's languages (0.8.5), anywhere in it: Senior, Junior, Sr., Jr., their
     * accented forms, and the French "confirmé" and "débutant" ("Charpentier Senior", "Ingeniero Senior de Firmware").
     */
    static final Pattern LEVEL_WORD = Pattern.compile("(?iu)(?<![\\p{L}\\p{N}])(senior|sénior|sênior|sr\\.?|junior|júnior|jr\\.?|confirmée?|débutante?)(?![\\p{L}\\p{N}])");
    /** A level at the head of a title, where Lead, Staff and Principal are levels ("Lead Carpenter"; "Tech Lead" and "Chief of Staff" are seats). */
    static final Pattern LEVEL_HEAD = Pattern.compile("(?iu)^(lead|staff|principal|mid[- ]level|entry[- ]level|старший|младший|ведущий)(?![\\p{L}\\p{N}])|^(シニア|ジュニア|시니어|주니어|高级|资深|初级)");
    /** A grade at the end of a title: "Engineer II". */
    static final Pattern GRADE_END = Pattern.compile("(?iu)(?<![\\p{L}\\p{N}])(i|ii|iii|iv|v)$");
    /** Words that ask for one thing alone, in the program's languages: "senior roles only". */
    static final Pattern ONLY = Pattern.compile("(?iu)(?<![\\p{L}])(only|solely|exclusively|nur|ausschließlich|seulement|uniquement|exclusivement|solo|sólo|solamente|únicamente|somente|soltanto|esclusivamente|только)(?![\\p{L}])|のみ|だけ|만|只|仅");
    /** A level word in what a person says, anywhere: the title's level words, and Lead, Staff, Principal, mid-level and entry-level. */
    private static final Pattern SAID_LEVEL = Pattern.compile("(?iu)(?<![\\p{L}\\p{N}])(senior|sénior|sênior|sr\\.?|junior|júnior|jr\\.?|confirmée?|débutante?|lead|staff|principal|mid[- ]level|entry[- ]level)(?![\\p{L}\\p{N}])");

    /** A level word as one key: case, accents and a short form aside ("Sr." and "Sénior" are senior, "confirmé" senior, "débutant" junior). */
    static String levelKey(String w) {
        String k = Normalizer.normalize(w == null ? "" : w.strip(), Normalizer.Form.NFD).replaceAll("\\p{M}", "").toLowerCase(Locale.ROOT).replaceAll("[.\\s-]+$", "").replaceAll("[\\s-]+", " ");
        k = SHORT.getOrDefault(k, k);
        return switch (k) { case "confirme", "confirmee" -> "senior"; case "debutant", "debutante" -> "junior"; default -> k; };
    }

    /**
     * The levels the person asked for (0.8.5): a level their own words name together with a word that asks for it alone ("senior roles
     * only"), when nothing they decided or asked names another level. A level in the words for their role ("Senior carpenter") is the
     * level they are at, not one asked for alone: postings at the level beside it are the same work.
     */
    static Set<String> askedLevels(JsonNode wantsNode, String asked) {
        List<String> texts = new ArrayList<>();
        for (JsonNode d : wantsNode.path("dimensions")) if (d.path("state").asText("").equals("decided")) texts.add(d.path("want").asText(""));
        if (asked != null) texts.addAll(List.of(asked.split("\n")));
        Set<String> named = new HashSet<>(), alone = new HashSet<>();
        for (String t : texts) {
            Set<String> here = new HashSet<>();
            for (Matcher m = SAID_LEVEL.matcher(t); m.find(); ) here.add(levelKey(m.group()));
            named.addAll(here);
            if (ONLY.matcher(t).find()) alone.addAll(here);
        }
        return named.size() == 1 && alone.equals(named) ? alone : Set.of();
    }

    /**
     * A title of the model's without the level words the person did not ask for (0.8.5): "Senior Embedded Firmware Engineer" is "Embedded
     * Firmware Engineer", "Charpentier Senior" "Charpentier", "Engineer II" "Engineer"; a level the person asked for alone stays. Each
     * level word taken off is added to {@code took}. A title that is a level and nothing more is "".
     */
    static String withoutLevels(String title, Set<String> asked, List<String> took) {
        String t = title == null ? "" : title.strip();
        for (int pass = 0; pass < 3; pass++) {   // a level at the head, a grade at the end: again while the title gets shorter
            String before = t;
            Matcher h = LEVEL_HEAD.matcher(t);
            if (h.find() && !asked.contains(levelKey(h.group()))) { took.add(h.group()); t = t.substring(h.end()).strip(); }
            Matcher g = GRADE_END.matcher(t);
            if (g.find() && g.start() > 0) { took.add(g.group()); t = t.substring(0, g.start()).strip(); }
            if (t.equals(before)) break;
        }
        StringBuilder b = new StringBuilder();
        Matcher m = LEVEL_WORD.matcher(t);
        while (m.find()) { if (asked.contains(levelKey(m.group()))) continue; took.add(m.group()); m.appendReplacement(b, " "); }
        m.appendTail(b);
        String out = b.toString().replaceAll("\\s+", " ").replaceAll("^[\\s,;:/–—-]+|[\\s,;:/–—-]+$", "").replaceAll("\\s+([,;:])", "$1").strip();
        return telling(out).isEmpty() ? "" : out;
    }

    /** The model's titles without the level words the person did not ask for, each once, none that was a level alone. */
    static List<String> withoutLevels(List<String> titles, Set<String> asked, List<String> took) {
        List<String> out = new ArrayList<>();
        for (String t : titles) { String x = withoutLevels(t, asked, took); if (!x.isEmpty()) out.add(x); }
        return distinctTitles(out);
    }

    /**
     * How the towns near a city are looked up; a cut kept with towns looked up an older way looks them up again. 3: a town counts whatever
     * its size; 4: a town whose name is two countries' towns, which nothing the person said settles, is placed in neither (0.8.5).
     */
    static final int NEAR_LOOKUP = 4;

    /**
     * A kept cut whose towns near its cities were looked up an older way gets them again, from Wikidata and with no model, and is kept so:
     * the person's own cut too, whose towns the library looked up all the same; and so does a cut with a town the person has said which
     * of two it is since its towns were looked up (0.8.5). Nothing else in it changes.
     */
    static Cut nearAgain(LibraryStore store, Career.Seeker s, Cut c) throws IOException {
        if (c.places().isEmpty()) return c;
        boolean later = c.townsAt().values().stream().anyMatch(t -> !t.later().isEmpty());
        if (!later && JsonFiles.read(M, file(store, s)).path("near_lookup").asInt(0) >= NEAR_LOOKUP) return c;
        Cut again = withNearby(store, s, c.near(List.of(), 0), c.nearKm() > 0 ? c.nearKm() : radiusWanted(store, s), new LinkedHashMap<>(), c);
        save(store, s, again);
        return again;
    }

    /** Whether what the person wants changed since the library made the cut: the cut is the library's and was made from something else. */
    public static boolean stale(LibraryStore store, Career.Seeker s) throws IOException {
        Cut c = kept(store, s);
        return c != null && !c.by().equals("you") && !c.basis().equals(basis(store, s));
    }

    /** The model turns what the person decided into the words postings use; saved, logged, and its own answer kept beside it. */
    public static Cut make(LibraryStore store, Career.Seeker s) throws IOException { return make(store, s, Career.wantsKept(store, s), CareerSearch.keepOut(store, s), basis(store, s), true); }

    /**
     * As above, from the topics and the keep-outs given: the standing record, saved as the search's cut; or a run's own, from a change for
     * that search only, which is not saved as the standing cut and is kept with the run instead.
     */
    public static Cut make(LibraryStore store, Career.Seeker s, JsonNode wantsNode, List<String> keepOutGiven, String basis, boolean keep) throws IOException {
        StringBuilder wants = new StringBuilder();
        for (JsonNode d : wantsNode.path("dimensions")) {
            String st = d.path("state").asText("open");
            if (st.equals("open")) continue;
            wants.append("- ").append(d.path("dimension").asText()).append(", ").append(st.equals("decided") ? "DECIDED" : "A GUESS").append(": ").append(d.path("want").asText("")).append('\n');
        }
        List<String> out = keepOutGiven;
        StringBuilder asked = new StringBuilder();   // the person's own answer to what the search should look for: their plainest word on titles and places
        JsonNode iv = CareerInterview.state(store, s);
        for (CareerInterview.Question q : CareerInterview.questions(iv)) if (q.tag().equals(CareerInterview.LOOK_FOR) && !CareerInterview.answerOf(iv, q.n()).isBlank()) asked.append(CareerInterview.answerOf(iv, q.n()).strip()).append('\n');
        List<String> held = new ArrayList<>();   // the titles of the roles they have held, newest first: the areas their executive titles belong to
        List<JsonNode> roles = new ArrayList<>();
        for (JsonNode e : Career.evidence(store, s)) if (e.path("kind").asText().equals("role")) roles.add(e);
        roles.sort((a, b) -> b.path("start").asText("").compareTo(a.path("start").asText("")));
        for (JsonNode e : roles) { String title = e.path("text").asText("").split(" at ", 2)[0].strip(); if (!title.isEmpty() && held.stream().noneMatch(h -> h.equalsIgnoreCase(title)) && held.size() < 20) held.add(title); }
        if (wants.isEmpty() && out.isEmpty() && asked.isEmpty()) {
            Cut none = new Cut(List.of(), List.of(), List.of(), List.of(), List.of(), "", List.of(), List.of(), List.of(), 0, 0, "library", LocalDate.now().toString(), basis);
            if (keep) save(store, s, none);
            return none;
        }
        ArrayNode msgs = M.createArrayNode();
        msgs.addObject().put("role", "user").put("content",
                "Turn what a person wants from their next job into the words job postings use, for a search through openings. Today is " + LocalDate.now() + ".\n\n"
                + "From the DECIDED topics only, the person's own word:\n"
                + "- role_titles: the short words a job title carries for their decided role, their decided kind of work, and the roles they asked the search to look "
                + "for, such as \"VP\", "
                + "\"Head of\", \"Director\", \"Principal\", \"Staff\", \"Lead\", \"CTO\", \"Engineer\", \"Engineering\", \"Developer\", \"Architect\", "
                + "\"Designer\". A title shows the role when it holds any one of them, so give each word once, in its shortest form, at most twelve, "
                + "and never a combination of them. [] when neither topic is decided or names a role.\n"
                + "- ownership_titles: when their decided ownership is a founding one, the words a title carries for it: \"Founding\", \"Founder\", "
                + "\"Co-founder\", \"Cofounder\". [] when ownership is not decided or is not a founding one. Founding roles are titled \"Founding "
                + "Engineer\", \"Founding CTO\", \"Technical Co-founder\", \"Co-founder & CTO\", so when their work is technical, role_titles holds "
                + "\"CTO\" and \"Technical\" as well.\n"
                + "- areas: the words of the area the person works in, from the roles they have held and what they decided, as titles carry them "
                + "(\"Engineering\", \"Technology\", \"Software\", \"Platform\", \"Product\", \"Research\", \"R&D\", \"Data\", \"AI\"). A title made of a rank "
                + "word alone, VP, SVP, Director, Head of, Lead, must carry one of them, since a VP is a VP of something, while CTO, CEO or Founder is a "
                + "role by itself. [] only when their roles name no area.\n"
                + "A title must show each set that is given. When the person told the search which roles to look for, role_titles holds those roles' "
                + "words and ownership_titles is [] unless founding roles are among the roles they named: their decided ownership then goes to "
                + "prefer_titles, to put founding roles first, and cuts nothing. The company's size and stage, the culture, the pace, the pay and "
                + "the area give no title words: the reading judges them.\n"
                + "- titles_not: the words of other kinds of role whose titles carry the words above, so the cut leaves them out: a search for a "
                + "technical founding role also catches \"Founding Technical Recruiter\", \"Executive Assistant to the CTO\" and \"Founding Customer "
                + "Success\", so titles_not then holds \"Recruiter\", \"Assistant\", \"Chief of Staff\", \"Customer Success\"; a search for an executive "
                + "also catches the roles that sit beside one without its power, \"Field CTO\", \"Office of the CEO\", \"Analyst, CEO Office\", "
                + "\"Deputy CTO\", \"Account CTO\", \"Engineering Coach (VP+)\", so titles_not then holds \"Field\", \"Account\", \"Office\", \"Analyst\", \"Associate\", \"Deputy\", \"Coach\"; when every role they have held "
                + "is in one function, the other functions' words, \"Sales\", \"Marketing\", \"Finance\", \"Brand\", \"Communications\", \"Legal\", "
                + "\"People\", so a VP of Sales is not read for an engineer; for someone senior, \"Intern\" and \"Junior\"; and words from what they "
                + "keep out. [] when none.\n"
                + "- places: where the job may be, from their decided place, as postings write places: cities, states and their two-letter codes, "
                + "regions and countries (\"Boston\", \"Cambridge\", \"MA\", \"Massachusetts\"). [] when place is not decided, or is anywhere.\n"
                + "- remote: from their decided remote topic: \"only\" for remote only, \"fine\" for remote or in one of the places, \"no\" for not "
                + "remote. \"\" when remote is not decided.\n"
                + "- remote_where: where a remote opening may be based for them, as postings write it (\"US\", \"USA\", \"United States\", \"North "
                + "America\", \"Anywhere\"). [] when anywhere.\n"
                + "- max_people, min_people: the company size they decided, as numbers of people: \"not bigger than 200\" gives max_people 200; \"a "
                + "small company\" 50; \"small to medium\" 500; \"at least a thousand\" min_people 1000. 0 when size is not decided or gives no number.\n"
                + "- search_titles: the whole job titles a search for openings types for their decided role, as postings write them: the person's own "
                + "words for the role, cut to the title and without a level word such as Senior, Junior or Lead (\"senior hospital pharmacist or "
                + "clinical pharmacist, nights\" gives \"Hospital Pharmacist\" and \"Clinical Pharmacist\"); a rank with its area (\"VP of Engineering\"); "
                + "and, where job postings in their decided place are written in another language, the same title in that language as well. At most "
                + "four, the person's own words first. When the role is only a guess, the title the guess names. [] when no role is decided or guessed.\n"
                + "- also_titles: the other whole titles under which other employers post the same work as the role in search_titles, each a title a "
                + "person doing exactly that work would apply to (for the pharmacist above: \"Staff Pharmacist\", \"Inpatient Pharmacist\", "
                + "\"Pharmacist\"). Each holds the word that names this work, as Pharmacist does, so that a posting for other work sharing one of its "
                + "words does not count. The field they want to work in orders what passes through prefer_titles and makes no title here. At most "
                + "six. [] when search_titles is [].\n\n"
                + "From the GUESSES, the library's and not yet confirmed, the same as preferences, which order what passes and never cut:\n"
                + "- prefer_titles: the words of the area their past roles name, so that when they asked for a VP, a VP of Engineering comes before a VP "
                + "of Sales (\"Engineering\", \"Technology\", \"Product\", \"Research\"); prefer_places.\n\n"
                + "Answer with one JSON object and nothing else: {\"role_titles\": [...], \"ownership_titles\": [...], \"titles_not\": [...], \"areas\": [...], \"places\": [...], \"remote\": \"...\", "
                + "\"remote_where\": [...], \"max_people\": 0, \"min_people\": 0, \"search_titles\": [...], \"also_titles\": [...], \"prefer_titles\": [...], \"prefer_places\": [...]}\n\n"
                + "WHAT THE PERSON WANTS\n" + (wants.isEmpty() ? "(nothing decided or guessed yet)\n" : wants)
                + (asked.isEmpty() ? "" : "\nWHAT THEY ASKED THE SEARCH TO LOOK FOR, in their own words\n" + asked)
                + (held.isEmpty() ? "" : "\nTHE ROLES THEY HAVE HELD, newest first\n- " + String.join("\n- ", held) + "\n")
                + "\nWHAT THEY KEEP OUT\n" + (out.isEmpty() ? "(nothing)" : "- " + String.join("\n- ", out)));
        String said = Career.DRIVE.get().classify(msgs, 1200);
        if (cutShort(said)) {   // ran on past its room before it closed (a nurse's kept-out words, 8 tries of 10 on 2026-11-27): once more, with them bounded
            ArrayNode again = M.createArrayNode();
            again.addObject().put("role", "user").put("content", msgs.get(0).path("content").asText().replace(TITLES_NOT_END, TITLES_NOT_END_BOUNDED));
            said = Career.DRIVE.get().classify(again, 1200);
        }
        Files.createDirectories(CareerFind.dir(store, s));
        Files.writeString(CareerFind.dir(store, s).resolve(keep ? "cut-draft.txt" : "cut-draft-this-search.txt"), "# the model's cut, " + LocalDate.now() + "\n" + (said == null ? "" : said), StandardCharsets.UTF_8);
        if (cutShort(said)) throw new CutShort();   // never kept as if it were whole: an answer cut short drops every field after the cut-off
        JsonNode j = CareerInterview.parseObject(said);
        if (j == null || !j.isObject() || j.isEmpty()) throw new IllegalStateException("The model did not answer with the filter, so the search has none to use. Check that the model server is running, then ask again.");
        String remote = j.path("remote").asText("").strip().toLowerCase(Locale.ROOT);
        if (!List.of("only", "fine", "no").contains(remote)) remote = "";
        if (remote.equals("only") && j.path("places").size() > 0 && j.path("remote_where").size() == 0) {   // "remote or Boston" is not remote only: a place decided beside remote means remote counts, and so does the place
            remote = "fine";
            Career.log(store, s, "You decided a place and remote both, so remote openings count beside the ones in your place. Set remote only on the openings page if you mean remote and nothing else.");
        }
        List<String> role = words(j.has("role_titles") ? j.path("role_titles") : j.path("titles"), 12), owner = words(j.has("ownership_titles") ? j.path("ownership_titles") : j.path("titles_also"), 12);
        role = titleWords(role); owner = titleWords(owner);
        if (role.isEmpty()) { role = owner; owner = List.of(); }   // a founding role alone is the one set
        List<String> prefer = words(j.path("prefer_titles"), 12);
        if (!asked.isEmpty() && !owner.isEmpty() && !asked.toString().toLowerCase(Locale.ROOT).matches("(?s).*\\b(founding|founder|co-?founder|cofounder)\\b.*")) {
            // the person told the search which roles to look for and named no founding role: those roles pass on their own, and founding ones come first
            for (String w : owner) if (prefer.stream().noneMatch(x -> x.equalsIgnoreCase(w))) prefer.add(w);
            owner = List.of();
        }
        List<String> not = new ArrayList<>(), unfounded = new ArrayList<>();
        for (String w : words(j.path("titles_not"), 40)) {   // a level, a seat or a case's word stands only on the person's own words and record (0.8.5)
            if (stands(w, wantsNode, asked.toString(), out, held)) not.add(w);
            else if (unfounded.stream().noneMatch(x -> x.equalsIgnoreCase(w))) unfounded.add(w);
        }
        if (!unfounded.isEmpty())
            Career.log(store, s, "The model would have kept out " + and(unfounded) + ", but nothing you decided or keep out rules " + (unfounded.size() == 1 ? "it" : "them")
                    + " out, so the filter does not keep " + (unfounded.size() == 1 ? "it" : "them") + " out.");
        Set<String> levels = askedLevels(wantsNode, asked.toString());   // a title carries a level only when the person asked for it alone (0.8.5)
        List<String> took = new ArrayList<>(), roleWords = new ArrayList<>();
        for (String w : role) { if (LEVEL_WORD.matcher(w.strip()).matches() && !levels.contains(levelKey(w))) took.add(w); else roleWords.add(w); }
        List<String> search = withoutLevels(words(j.path("search_titles"), 4), levels, took);
        List<String> both = new ArrayList<>(search);
        both.addAll(withoutLevels(words(j.path("also_titles"), 6), levels, took));
        both = distinctTitles(both);   // an other title that is a title searched once its level is off is that title
        List<String> also = new ArrayList<>(both.subList(search.size(), both.size())), offTitles = new ArrayList<>();
        for (String l : took) if (offTitles.stream().noneMatch(x -> x.equalsIgnoreCase(l.strip()))) offTitles.add(l.strip());
        if (!offTitles.isEmpty())
            Career.log(store, s, "The model wrote " + and(offTitles) + " into the titles, and you did not ask for " + (offTitles.size() == 1 ? "that level" : "those levels")
                    + " alone: the library took " + (offTitles.size() == 1 ? "it" : "them") + " off, so the search finds the work at every level.");
        Cut c = new Cut(roleWords, owner, not, words(j.path("areas"), 20), words(j.path("places"), 40), remote, words(j.path("remote_where"), 40),
                prefer, words(j.path("prefer_places"), 40), Math.max(0, j.path("max_people").asInt(0)), Math.max(0, j.path("min_people").asInt(0)), "library", LocalDate.now().toString(), basis,
                List.of(), 0, search, naming(also, roleWords));
        Map<String, List<String>> bad = contradictions(c);
        if (!bad.isEmpty()) {   // a word the cut wants cannot be a word it keeps out (0.8.4)
            c = withoutContradictions(c);
            List<String> holding = heldBy(bad);
            Career.log(store, s, "The filter the model wrote kept out " + and(List.copyOf(bad.keySet())) + ", which is in the titles it wants (" + String.join(", ", holding)
                    + "): a word kept out keeps out every title that has it, so the library took " + (bad.size() == 1 ? "it" : "them") + " out of the words kept out.");
        }
        Map<String, String> where = new LinkedHashMap<>();
        Cut before;   // the cut kept before this one: where it had taken a town of two countries' name to be, said with the question
        try { before = kept(store, s); } catch (IOException | RuntimeException unreadable) { before = null; }
        c = withAnswers(c, answers(store, s));   // which of two towns of one name the person said they mean, as if they had written its country
        c = withNearby(store, s, c, radiusWanted(store, s), where, before);
        c = withAround(store, s, c, where);
        c = withGuessedPlace(store, s, c, radiusWanted(store, s));
        c = withRemoteCountry(store, s, c);
        if (keep) { save(store, s, c); Career.log(store, s, "The library made the search's filter from what you decided: " + summary(c) + "."); }
        else Career.log(store, s, "The library made this search's own filter from what you decided and what you said for this search: " + summary(c) + ". What you decided stands as it was.");
        return c;
    }

    // ---------------------------------------------------------------- the towns near a city

    /** How far from a named city still counts, when the person does not say: in kilometres. */
    public static final int NEAR_KM = 30;
    /** Smaller places than this are not worth a line: in people. */
    static final int NEAR_MIN_PEOPLE = 5000;
    /** The towns within the kilometres of a city: where the city was taken to be, and the towns. */
    /**
     * {@code namesake}: another town of the name in another country with at least a third of the people, said as where it lies
     * ("Valencian Community, Spain"), "" when none is known; {@code settled}: the words the look-up was given placed the city it took, so
     * the namesake is not the one meant (0.8.5). A look-up kept before 0.8.5 named a namesake only when nothing settled it.
     */
    public record Towns(String where, List<String> towns, double lat, double lon, String namesake, boolean settled) {
        public Towns(String where, List<String> towns) { this(where, towns, 0, 0, ""); }
        public Towns(String where, List<String> towns, double lat, double lon) { this(where, towns, lat, lon, ""); }
        public Towns(String where, List<String> towns, double lat, double lon, String namesake) { this(where, towns, lat, lon, namesake, false); }
    }

    /**
     * Where the library took a town to be (0.8.5): Wikidata's divisions it lies in, its country last, as the look-up gave them, "" when it
     * placed it nowhere. {@code namesake}: kept only in a cut made before the town was asked about, another town of the name in another
     * country with at least a third of the people, which nothing the person said ruled out (the town was then taken to be the larger).
     * {@code either}: a town whose name is the name of two countries' towns, which nothing the person said or their record says settles:
     * the two, each said as where it lies ("Carabobo, Venezuela", "Valencian Community, Spain"), the larger first; the town is then
     * placed in neither, the search goes by its name alone, and the person is asked which they mean. {@code other}: the other town of the
     * name, when what the person said or their answer settled it: an opening there is not in the place. {@code assumed}: where a cut made
     * before had taken it to be, said with the question. {@code later}: the country the person answered, while the towns near it wait for
     * the next search; the answer can then be changed where it was given.
     */
    public record TownAt(String where, String namesake, List<String> either, String other, String assumed, String later) {
        public TownAt {
            where = where == null ? "" : where; namesake = namesake == null ? "" : namesake; either = either == null ? List.of() : List.copyOf(either);
            other = other == null ? "" : other; assumed = assumed == null ? "" : assumed; later = later == null ? "" : later;
        }
        public TownAt(String where, String namesake) { this(where, namesake, List.of(), "", "", ""); }
        /** Placed in neither of two countries until the person says which. */
        public boolean unplaced() { return either.size() >= 2; }
        /** The country it is taken to be in; "" when it is placed in neither, or nowhere. */
        public String country() { return unplaced() ? "" : countryIn(where); }
    }

    /** The country a place said with its divisions names: its last part that is a country ("Carabobo, Venezuela, Venezuela" is Venezuela); "" when none. */
    static String countryIn(String where) {
        String[] parts = where == null ? new String[0] : where.split("\\s*[;,]\\s*");
        for (int i = parts.length - 1; i >= 0; i--) { String x = countryNamed(parts[i].strip()); if (!x.isEmpty()) return x; }
        return "";
    }

    /** Which of two towns of one name each person said they mean, by the name as written, folded: the country, in English (0.8.5). */
    static Path answersFile(LibraryStore store, Career.Seeker s) { return CareerFind.dir(store, s).resolve("towns.json"); }

    /** The person's answers, by the town's folded name; none when they gave none, or the file cannot be read. */
    static Map<String, String> answers(LibraryStore store, Career.Seeker s) {
        Map<String, String> out = new LinkedHashMap<>();
        try {
            Path f = answersFile(store, s);
            if (!Files.isRegularFile(f)) return out;
            JsonFiles.read(M, f).path("towns").properties().forEach(e -> { String c = e.getValue().path("country").asText(""); if (!c.isBlank()) out.put(fold(e.getKey()), c); });
        } catch (IOException | RuntimeException unreadable) { /* none */ }
        return out;
    }

    /** A town's name as answers are kept by: case and accents aside. */
    static String fold(String town) { return Normalizer.normalize(town == null ? "" : town, Normalizer.Form.NFD).replaceAll("\\p{M}", "").toLowerCase(Locale.ROOT).strip(); }

    /**
     * The cut with the country the person said for each of its towns of two countries' name, as if they had written it beside the town
     * (0.8.5): added to its places, after the town, unless a place of the cut already names a country for it; the person's own places
     * written since then come first, so a country they wrote themselves wins.
     */
    static Cut withAnswers(Cut c, Map<String, String> answers) {
        if (answers.isEmpty() || c.places().isEmpty()) return c;
        List<String> places = new ArrayList<>(c.places()), around = new ArrayList<>(c.around());
        boolean changed = false;
        for (String p : c.places()) {
            String country = answers.get(fold(p));
            if (country == null || placeOf(p, c.places()).kind() != PlaceKind.TOWN) continue;
            if (places.stream().anyMatch(x -> placeOf(x, places).kind() != PlaceKind.TOWN && !placeOf(x, places).country().isEmpty())) continue;   // a state or a country written: theirs
            places.add(places.indexOf(p) + 1, country);
            if (around.stream().noneMatch(x -> x.equalsIgnoreCase(country))) around.add(country);   // only the town's country, as written beside it: elsewhere in it is a near miss
            changed = true;
        }
        if (!changed) return c;
        return new Cut(c.titles(), c.titlesAlso(), c.titlesNot(), c.areas(), places, c.remote(), c.remoteWhere(), c.preferTitles(), c.preferPlaces(), c.maxPeople(), c.minPeople(), c.by(), c.at(), c.basis(),
                c.nearby(), c.nearKm(), c.searchTitles(), c.alsoTitles(), c.placeGuess(), around, c.townsAt(), c.remoteHome());
    }

    /** A city named for a lookup, with the words that say which one: the other places the person named, and where their record puts them. */
    public interface Near { Towns apply(String city, List<String> within, int km); }
    /** The towns within the kilometres of the city, from Wikidata; a test puts its own here. */
    public static volatile Near NEAR = CareerCut::nearFromWikidata;

    /** The distance the person named with their place ("within 30 km of Lyon", "20 miles from Boston"), in kilometres; the default when they named none. */
    static int radiusWanted(LibraryStore store, Career.Seeker s) throws IOException {
        for (JsonNode d : Career.wantsKept(store, s).path("dimensions")) {
            if (!d.path("dimension").asText("").equals("place")) continue;
            Matcher m = Pattern.compile("(?i)(\\d{1,3})\\s*(km|kilomet\\w*|mi\\b|miles?)").matcher(d.path("want").asText(""));
            if (m.find()) { int n = Integer.parseInt(m.group(1)); return Math.max(5, Math.min(200, m.group(2).toLowerCase(Locale.ROOT).startsWith("mi") ? (int) Math.round(n * 1.609) : n)); }
        }
        return NEAR_KM;
    }

    /**
     * The cut with the towns near each city its places name: the first three places that could be a city's name are looked up, and the
     * towns found count as the place too. The log says which towns count. A place that is no city (a state, a code, a country) gives
     * nothing, so it adds nothing.
     */
    static Cut withNearby(LibraryStore store, Career.Seeker s, Cut c, int km) throws IOException { return withNearby(store, s, c, km, new LinkedHashMap<>(), null); }

    /** As above, keeping where each town's look-up placed it ("" when it placed none), by the town as the cut writes it. */
    static Cut withNearby(LibraryStore store, Career.Seeker s, Cut c, int km, Map<String, String> where) throws IOException { return withNearby(store, s, c, km, where, null); }

    /**
     * As above; {@code before} is the cut kept before this one (null when none), whose placing of a town of two countries' name the
     * question says. A town whose name is two countries' towns is placed by what the person said and their record ({@link #placing}), or
     * in neither: then no towns near it are added, and the cut keeps the two for the question.
     */
    static Cut withNearby(LibraryStore store, Career.Seeker s, Cut c, int km, Map<String, String> where, Cut before) throws IOException {
        List<String> towns = new ArrayList<>();
        Map<String, TownAt> at = new LinkedHashMap<>();
        List<String> said = theirWords(store, s, c);
        int looked = 0;
        for (String place : c.places()) {
            if (looked >= 3) break;
            String p = place.strip();
            if (p.length() <= 3 || p.equals(p.toUpperCase(Locale.ROOT)) || c.places().stream().anyMatch(x -> !x.equals(place) && x.contains(p + ","))) continue;   // a code, or the start of a longer place
            if (placeOf(p, c.places()).kind() != PlaceKind.TOWN) continue;   // a state or a country is no town to look up: "Ontario" is not Ontario, Oregon (0.8.5)
            looked++;
            List<String> decided = new ArrayList<>(), record = new ArrayList<>();   // which city of that name: the other places the person decided, then where their record puts them
            for (String x : c.places()) if (!x.strip().equalsIgnoreCase(p)) decided.add(x.strip());
            for (String x : Career.location(store, s).split(",")) if (!x.strip().isEmpty() && !x.strip().equalsIgnoreCase(p)) record.add(x.strip());
            Placing put = placing(store, p, decided, record, km, said, before == null ? null : before.townsAt().get(p), before == null ? List.of() : before.nearby());
            Towns found = put.towns();
            TownAt placed = put.at();
            where.put(p, placed.where());
            at.put(p, placed);
            if (placed.unplaced()) {
                Career.log(store, s, "There is a " + p + " in " + countryIn(placed.either().get(0)) + " (" + placed.either().get(0) + ") and one in " + countryIn(placed.either().get(1)) + " (" + placed.either().get(1)
                        + "), and nothing you decided or your record says which you mean, so the search goes by the name " + p + " alone, with no towns near it, until you say which.");
                continue;
            }
            List<String> added = new ArrayList<>();
            for (String t : found.towns()) if (towns.stream().noneMatch(x -> x.equalsIgnoreCase(t)) && c.places().stream().noneMatch(x -> x.equalsIgnoreCase(t))) { towns.add(t); added.add(t); }
            if (!added.isEmpty()) Career.log(store, s, "Near " + p + (found.where().isEmpty() ? "" : " (" + found.where() + ")") + ", within " + km + " km, these count as the place too: " + String.join(", ", added.subList(0, Math.min(added.size(), 40))) + (added.size() > 40 ? " and " + (added.size() - 40) + " more" : "") + " (from Wikidata).");
        }
        return c.near(towns, towns.isEmpty() ? 0 : km).placing(at);
    }

    /** How the library placed one town: where, and the look-up whose towns near it count ({@code towns} has none for a town placed in neither). */
    record Placing(TownAt at, Towns towns) { }

    /**
     * Where a town is (0.8.5). The look-up takes the settlement of the name that the other places of the cut or the record name, else the
     * most populous. When another country has a town of the name with at least a third of the people, the town is settled, with no
     * question, in this order: the other places of the cut and the person's decided words, which name a country, a region or a state of
     * one of the two; the record's own places; the country they named for remote work ({@link #theirWords}). When they name the other
     * one, it is looked up again with its country. When nothing settles it, it is placed in neither country: the cut keeps the two, the
     * search goes by its name alone with no towns near it, and the person is asked which they mean. {@code before} is where the cut kept
     * before had placed it (null when it did not), {@code beforeNearby} that cut's towns near its places: a cut of 0.8.4, which kept no
     * places, had taken the larger when its towns are the larger's.
     */
    static Placing placing(LibraryStore store, String town, List<String> decided, List<String> record, int km, List<String> said, TownAt before, List<String> beforeNearby) {
        Towns found = near(store, town, decided, record, km);
        String rival = found.namesake();
        if (rival.isBlank()) return new Placing(new TownAt(found.where(), ""), found);   // one country's town of the name: as before
        List<String> sources = new ArrayList<>();
        sources.add(placesNamed(decided));
        sources.addAll(said);
        int says = found.settled() ? 1 : settles(town, found.where(), rival, sources);
        if (says == 1) return new Placing(new TownAt(found.where(), "", List.of(), rival, "", ""), found);
        if (says == 2) {   // the other one: looked up with its country, as if the person had written it beside the town
            String country = countryIn(rival);
            List<String> with = new ArrayList<>(decided); with.add(country);
            Towns again = near(store, town, with, record, km);
            if (countryIn(again.where()).equalsIgnoreCase(country)) return new Placing(new TownAt(again.where(), "", List.of(), placedAt(town, found.where()), "", ""), again);
        }
        String assumed = before == null ? "" : !before.assumed().isEmpty() ? before.assumed() : before.either().isEmpty() && before.other().isEmpty() && !before.namesake().isEmpty() ? placedAt(town, before.where()) : "";
        if (before == null && beforeNearby != null && !beforeNearby.isEmpty() && found.towns().stream().anyMatch(t -> beforeNearby.stream().anyMatch(x -> x.equalsIgnoreCase(t))))
            assumed = placedAt(town, found.where());   // a cut that kept no places had the larger's towns near it
        return new Placing(new TownAt("", "", List.of(placedAt(town, found.where()), rival), "", assumed, ""), new Towns("", List.of()));
    }

    /** The places of a cut as one text a country is looked for in, each state or country with its country's English name beside it ("ES" is Spain). */
    static String placesNamed(List<String> places) {
        StringBuilder b = new StringBuilder();
        for (String x : places) { b.append(x).append(" \n "); Placed k = placeOf(x, places); if (k.kind() != PlaceKind.TOWN && !k.country().isEmpty()) b.append(k.country()).append(" \n "); }
        return b.toString();
    }

    /**
     * The person's words that may say which of two towns of one name they mean (0.8.5), in the order they settle it: what they decided
     * (every decided topic's words); the place their record gives; the places they named for remote work, when they are theirs (a cut
     * they set, or words their decided words hold).
     */
    static List<String> theirWords(LibraryStore store, Career.Seeker s, Cut c) {
        List<String> out = new ArrayList<>();
        StringBuilder decided = new StringBuilder();
        try { for (JsonNode d : Career.wantsKept(store, s).path("dimensions")) if (d.path("state").asText("").equals("decided")) decided.append(d.path("want").asText("")).append(" \n "); } catch (IOException | RuntimeException unreadable) { /* none */ }
        out.add(decided.toString());
        String record = "";
        try { record = Career.location(store, s); } catch (IOException | RuntimeException unreadable) { /* none */ }
        List<String> parts = new ArrayList<>();
        for (String x : record.split(",")) if (!x.isBlank()) parts.add(x.strip());
        out.add(placesNamed(parts));
        List<String> remote = new ArrayList<>();
        for (String w : c.remoteWhere()) if (c.by().equals("you") || has(decided.toString(), w)) remote.add(w);
        out.add(placesNamed(remote));
        return out;
    }

    /**
     * Which of two towns of one name a person's words mean (0.8.5): 1 the first, the look-up's, 2 the other, 0 when no text settles it.
     * Each text in turn: one that names the country, or the region or state, of one of them and not of the other settles it; one that
     * names both or neither leaves it to the next. A country counts by its name in English or another of the program's languages.
     */
    static int settles(String town, String first, String other, List<String> texts) {
        String a = countryIn(first), b = countryIn(other);
        if (a.isEmpty() || b.isEmpty() || a.equalsIgnoreCase(b)) return 0;
        String ra = regionOf(town, first), rb = regionOf(town, other);
        for (String text : texts) {
            boolean na = names(text, a, ra), nb = names(text, b, rb);
            if (na != nb) return na ? 1 : 2;
        }
        return 0;
    }

    /** The region or state a town lies in, as {@link #placedAt} says it, without the country: "Carabobo"; "" when it gives none. */
    static String regionOf(String town, String where) {
        String at = placedAt(town, where), country = countryOfWhere(at);
        return at.equals(country) ? "" : at.substring(0, Math.max(0, at.length() - country.length())).replaceAll("[,\\s]+$", "").strip();
    }

    /** Whether a text names a country, by its name in English or in another of the program's languages ("España"), or a region of it. */
    static boolean names(String text, String country, String region) {
        if (text == null || text.isBlank()) return false;
        for (String form : countryNames(country)) if (has(text, form)) return true;
        return region != null && region.length() >= 3 && has(text, region);
    }

    /** A country's names in English and in the program's languages, none shorter than three letters; the name itself for one the platform does not know. */
    static List<String> countryNames(String country) {
        List<String> out = new ArrayList<>(List.of(country));
        for (String iso : Locale.getISOCountries()) {
            Locale l = Locale.of("", iso);
            if (!l.getDisplayCountry(Locale.ENGLISH).equalsIgnoreCase(country)) continue;
            for (String lang : NAME_LANGUAGES) { String n = l.getDisplayCountry(Locale.of(lang)); if (n.length() >= 3 && out.stream().noneMatch(x -> x.equalsIgnoreCase(n))) out.add(n); }
        }
        return out;
    }

    /**
     * A cut kept before 0.8.5's question, read as it is judged now (0.8.5): a town it placed in the larger of two countries' towns of one
     * name, with nothing the person said to settle it, is placed in neither, its towns near it go, and the question says where the cut had
     * taken it to be; a town their words settle is placed by them. Nothing is looked up and nothing is written: the next search places
     * the towns again and keeps them. A cut of any earlier shape reads as it did.
     */
    static Cut healed(LibraryStore store, Career.Seeker s, Cut c) {
        try {
            if (c.townsAt().values().stream().noneMatch(t -> !t.namesake().isEmpty() && t.either().isEmpty() && t.other().isEmpty())) return c;
            List<String> said = theirWords(store, s, c);
            Map<String, TownAt> at = new LinkedHashMap<>(c.townsAt());
            List<String> nearby = new ArrayList<>(c.nearby()), remoteWhere = new ArrayList<>(c.remoteWhere());
            for (Map.Entry<String, TownAt> e : c.townsAt().entrySet()) {
                TownAt t = e.getValue();
                String town = e.getKey();
                if (t.namesake().isEmpty() || !t.either().isEmpty() || !t.other().isEmpty() || t.where().isBlank()) continue;   // placed nowhere: nothing was taken
                List<String> sources = new ArrayList<>();
                List<String> others = c.places().stream().filter(x -> !x.strip().equalsIgnoreCase(town)).toList();
                sources.add(placesNamed(others));
                sources.addAll(said);
                int says = settles(town, t.where(), t.namesake(), sources);
                if (says == 1) { at.put(town, new TownAt(t.where(), "", List.of(), t.namesake(), "", "")); continue; }
                List<String> its = keptTowns(store, town, c.nearKm());   // the towns near the larger one: not near the town meant
                if (c.townsAt().size() == 1) nearby.clear();   // its towns are all the cut's towns near
                else nearby.removeIf(x -> its.stream().anyMatch(y -> y.equalsIgnoreCase(x)));
                String larger = countryIn(t.where());
                if (!larger.isEmpty() && !names(said.get(0), larger, "")) remoteWhere.removeAll(countryForms(larger));   // remote work was taken to be in the larger's country
                at.put(town, says == 2 ? new TownAt(t.namesake(), "", List.of(), placedAt(town, t.where()), "", "")
                        : new TownAt("", "", List.of(placedAt(town, t.where()), t.namesake()), "", placedAt(town, t.where()), ""));
            }
            return new Cut(c.titles(), c.titlesAlso(), c.titlesNot(), c.areas(), c.places(), c.remote(), remoteWhere, c.preferTitles(), c.preferPlaces(), c.maxPeople(), c.minPeople(), c.by(), c.at(), c.basis(),
                    nearby, nearby.isEmpty() ? 0 : c.nearKm(), c.searchTitles(), c.alsoTitles(), c.placeGuess(), c.around(), at, c.remoteHome());
        } catch (RuntimeException e) { return c; }   // read as it was
    }

    /** The towns a kept look-up of a city found near it, at the distance given; none when it was never looked up. Never a look-up. */
    static List<String> keptTowns(LibraryStore store, String city, int km) {
        if (km <= 0) return List.of();
        Path f = store.root().resolve("catalog").resolve("career-cache").resolve("near3-" + CareerSources.id(city.toLowerCase(Locale.ROOT) + "|" + km) + ".json");
        try { return Files.isRegularFile(f) ? list(JsonFiles.read(M, f).path("towns")) : List.of(); } catch (IOException | RuntimeException unreadable) { return List.of(); }
    }

    /**
     * While no place is decided, the place the person's record gives (0.8.4): its city first in the order, and the towns near it with it,
     * so the openings there are a group of their own on the page and in the summary. It never cuts; the library knows it without the model
     * having to name it. Unchanged when a place is decided, when remote only is, or when the record gives no place.
     */
    static Cut withGuessedPlace(LibraryStore store, Career.Seeker s, Cut c, int km) throws IOException {
        if (!c.places().isEmpty() || c.remote().equals("only")) return c;
        String where = Career.location(store, s).strip();
        if (where.isEmpty()) return c;
        String[] parts = where.split(",");
        String city = parts[0].strip();
        if (city.isEmpty()) return c;
        List<String> rest = new ArrayList<>();
        for (int i = 1; i < parts.length; i++) if (!parts[i].isBlank()) rest.add(parts[i].strip());
        List<String> prefer = new ArrayList<>(c.preferPlaces());
        if (prefer.stream().noneMatch(x -> x.equalsIgnoreCase(city))) prefer.add(0, city);
        List<String> towns = new ArrayList<>(c.nearby());
        Towns found = city.length() <= 3 || city.equals(city.toUpperCase(Locale.ROOT)) ? new Towns("", List.of())
                : placing(store, city, List.of(), rest, km, theirWords(store, s, c), null, List.of()).towns();   // a town of two countries' name that nothing settles adds no towns (0.8.5)
        for (String t : found.towns()) if (!t.equalsIgnoreCase(city) && towns.stream().noneMatch(x -> x.equalsIgnoreCase(t))) towns.add(t);
        Career.log(store, s, "You have not decided where you want to work, so the openings in or near " + where + ", where your record says you are, come first"
                + (found.towns().isEmpty() ? "" : " (with " + found.towns().size() + " towns within " + km + " km)") + "; the others are listed after them, none set aside.");
        return new Cut(c.titles(), c.titlesAlso(), c.titlesNot(), c.areas(), c.places(), c.remote(), c.remoteWhere(), c.preferTitles(), prefer, c.maxPeople(), c.minPeople(), c.by(), c.at(), c.basis(),
                towns, towns.isEmpty() ? c.nearKm() : km, c.searchTitles(), c.alsoTitles(), where, c.around(), c.townsAt());
    }

    /**
     * Where a remote opening may be based, from the person (0.8.4): the model's words are kept when the person wrote them, when they name
     * the person's country, or when they are its initials ("UK" beside "United Kingdom"); the country is the one the person named, else
     * that of the place they decided, else that of the place their record gives, written as its name and its ISO codes. A country the
     * model brought from nowhere ("US" for a person in Perth who named none) is dropped. With no country known, remote counts wherever the
     * posting says it is open, and the log says why.
     */
    static Cut withRemoteCountry(LibraryStore store, Career.Seeker s, Cut c) throws IOException {
        if (!c.remote().equals("fine") && !c.remote().equals("only") || c.remoteWhere().isEmpty()) return c;   // remote not decided, or no place named for it: taken as the person's own country when the openings are judged (withRemoteHome)
        if (anywhere(c.remoteWhere())) return c;   // "anywhere", "worldwide": the person's or the model's word that remote may be anywhere, never turned into a country (0.8.5)
        StringBuilder said = new StringBuilder();
        for (JsonNode d : Career.wantsKept(store, s).path("dimensions"))
            if (d.path("state").asText("").equals("decided") && List.of("remote", "place").contains(d.path("dimension").asText(""))) said.append(d.path("want").asText("")).append(" \n ");
        String country = "";
        for (String p : c.places()) { Placed k = placeOf(p, c.places()); if (k.kind() != PlaceKind.TOWN && !k.country().isEmpty()) { country = k.country(); break; } }   // a state or a country decided says it (0.8.5)
        if (country.isEmpty()) {   // the decided place's city, else the record's: the country Wikidata puts it in
            List<String> cities = new ArrayList<>();
            for (String p : c.places()) if (p.strip().length() > 3 && !p.strip().equals(p.strip().toUpperCase(Locale.ROOT)) && placeOf(p, c.places()).kind() == PlaceKind.TOWN) cities.add(p.strip());
            String rec = Career.location(store, s).split(",")[0].strip();
            if (cities.isEmpty() && !rec.isEmpty()) cities.add(rec);
            for (String city : cities.subList(0, Math.min(1, cities.size()))) {
                TownAt placed = c.townsAt().get(city);
                List<String> other = new ArrayList<>();
                for (String x : c.places()) if (!x.strip().equalsIgnoreCase(city)) other.add(x.strip());
                for (String x : Career.location(store, s).split(",")) if (!x.strip().isEmpty() && !x.strip().equalsIgnoreCase(city)) other.add(x.strip());
                Towns t = placed != null ? new Towns(placed.where(), List.of()) : placing(   // a town placed in neither of two countries has no place, so gives no country (0.8.5)
                        store, city, List.of(), other, NEAR_KM, theirWords(store, s, c), null, List.of()).towns();
                country = countryNamed(t.where().split(",")[0]);
                if (country.isEmpty() && placed != null && !(placed.other() + placed.later()).isEmpty()) country = placed.country();   // one of two towns of the name, as settled: its country
            }
        }
        boolean fromWords = false;
        if (country.isEmpty()) { country = countryNamed(said.toString()); fromWords = !country.isEmpty(); }   // no place known: a country the person wrote
        List<String> forms = countryForms(country);
        List<String> out = new ArrayList<>();
        for (String w : c.remoteWhere()) {
            Predicate<String> named = x -> has(said.toString(), x) || forms.stream().anyMatch(f -> f.equalsIgnoreCase(x));   // the person's own word, or a form of their country
            boolean grounded = named.test(w) || c.remoteWhere().stream().filter(x -> !x.equalsIgnoreCase(w) && named.test(x))
                    .anyMatch(x -> initialsOf(x).equalsIgnoreCase(w) || initialsOf(w).equalsIgnoreCase(x));   // or the initials of one, or the name whose initials one is: UK, United States
            if (grounded && out.stream().noneMatch(x -> x.equalsIgnoreCase(w))) out.add(w);
        }
        for (String f : forms) if (out.stream().noneMatch(x -> x.equalsIgnoreCase(f))) out.add(f);
        if (out.equals(c.remoteWhere())) return c;
        List<String> dropped = c.remoteWhere().stream().filter(w -> out.stream().noneMatch(x -> x.equalsIgnoreCase(w))).toList();
        Career.log(store, s, out.isEmpty() ? "No country is known for you: neither what you decided nor your record names one, so remote openings count wherever they say they are open."
                : "Remote openings count when based in " + or(out) + ", from " + (fromWords || forms.isEmpty() ? "what you said" : c.places().isEmpty() ? "the place your record gives" : "the place you decided")
                + (dropped.isEmpty() ? "" : "; " + or(dropped) + (dropped.size() == 1 ? " is" : " are") + " left out, as nothing you said or your record names it") + ".");
        return new Cut(c.titles(), c.titlesAlso(), c.titlesNot(), c.areas(), c.places(), c.remote(), out, c.preferTitles(), c.preferPlaces(), c.maxPeople(), c.minPeople(), c.by(), c.at(), c.basis(),
                c.nearby(), c.nearKm(), c.searchTitles(), c.alsoTitles(), c.placeGuess(), c.around(), c.townsAt());
    }

    /** The English name of a country a text names, by the names the platform knows (no list of our own): the longest it holds; "" when none. */
    static String countryNamed(String text) {
        if (text == null || text.isBlank()) return "";
        String best = "";
        for (String code : Locale.getISOCountries()) {
            String name = Locale.of("", code).getDisplayCountry(Locale.ENGLISH);
            if (name.length() > 3 && name.length() > best.length() && has(text, name)) best = name;
        }
        return best;
    }

    /** A country as remote postings write it: its English name and its ISO codes (United States, US, USA); [] for "". */
    static List<String> countryForms(String name) {
        if (name == null || name.isEmpty()) return List.of();
        for (String code : Locale.getISOCountries()) {
            Locale l = Locale.of("", code);
            if (l.getDisplayCountry(Locale.ENGLISH).equalsIgnoreCase(name)) return List.of(l.getDisplayCountry(Locale.ENGLISH), code, l.getISO3Country());
        }
        return List.of(name);
    }

    /**
     * The words that say remote work may be anywhere, as a remote place of the cut (0.8.5): the person's or the model's, in the program's
     * languages. A cut with one judges remote work wherever the posting says it is open; no country is added to it or taken for it.
     */
    static final Pattern ANYWHERE = Pattern.compile("(?iu)\\s*(anywhere|anywhere in the world|worldwide|world-wide|world wide|global|globally|any country|any location|everywhere|all countries"
            + "|überall|weltweit|partout|n['’]importe où|dans le monde entier|en cualquier lugar|cualquier lugar|en todo el mundo|todo el mundo|cualquier país|ovunque|in tutto il mondo"
            + "|qualquer lugar|em qualquer lugar|no mundo todo|qualquer país|どこでも|全世界|世界中|어디서나|어디든|전 세계|전세계|где угодно|по всему миру|любая страна|任何地方|全球)\\s*[.!]?\\s*");

    /** Whether the remote places of a cut say anywhere. */
    static boolean anywhere(List<String> remoteWhere) { return remoteWhere.stream().anyMatch(w -> w != null && ANYWHERE.matcher(w).matches()); }

    /**
     * The cut as the openings are judged (0.8.5): when the person wants remote work and named no place for it, their remote work is taken
     * to be in their own country, found as {@link #withRemoteCountry} finds it when they name one: that of a state or a country they
     * decided, else that of the town they decided as the library placed it, else that of the place their record gives; else a country
     * their decided words name. Nothing is looked up and nothing is kept, so a filter made by an earlier version is judged so at once, as
     * it is; the search's own words are not made from it. Unchanged when a remote place is named ("anywhere" too), when remote work is not
     * wanted, or when no country is known.
     */
    public static Cut withRemoteHome(LibraryStore store, Career.Seeker s, Cut c) {
        if (c == null || !c.remoteHome().isEmpty() || !c.remote().equals("fine") && !c.remote().equals("only") || !c.remoteWhere().isEmpty()) return c;
        try {
            StringBuilder said = new StringBuilder();
            for (JsonNode d : Career.wantsKept(store, s).path("dimensions"))
                if (d.path("state").asText("").equals("decided") && List.of("remote", "place").contains(d.path("dimension").asText(""))) said.append(d.path("want").asText("")).append(" \n ");
            int km = radiusWanted(store, s);
            return c.homeForRemote(remoteHome(c, Career.location(store, s), city -> keptWhere(store, city, c.nearKm(), NEAR_KM, km), said.toString()));
        } catch (IOException | RuntimeException e) { return c; }   // nothing known: remote counts wherever the posting says it is open, as before
    }

    /**
     * As above, without the library: the country, by its English name, from the cut, the place the record gives, where the library placed a
     * town when it looked it up ("" when it has not), and the person's decided words; "" when none says.
     */
    static String remoteHome(Cut c, String record, Function<String, String> placed, String said) {
        for (String p : c.places()) { Placed k = placeOf(p, c.places()); if (k.kind() != PlaceKind.TOWN && !k.country().isEmpty()) return k.country(); }   // a state or a country decided says it
        List<String> cities = new ArrayList<>();
        for (String p : c.places()) if (p.strip().length() > 3 && !p.strip().equals(p.strip().toUpperCase(Locale.ROOT)) && placeOf(p, c.places()).kind() == PlaceKind.TOWN) cities.add(p.strip());
        String rec = record == null ? "" : record.strip();
        boolean fromRecord = cities.isEmpty() && !rec.isEmpty();
        if (fromRecord) cities.add(rec.split(",")[0].strip());
        if (!cities.isEmpty()) {   // the first town, as the library placed it: Wikidata's divisions it lies in, its country last
            TownAt t = c.townsAt().get(cities.get(0));
            String where = t != null && t.unplaced() ? "" : t != null && !t.where().isBlank() ? t.where() : cities.get(0).isEmpty() ? "" : placed.apply(cities.get(0));   // a town placed in neither of two countries gives none (0.8.5)
            String[] parts = where == null ? new String[0] : where.split(",");
            for (int i = parts.length - 1; i >= 0; i--) { String x = countryNamed(parts[i].strip()); if (!x.isEmpty()) return x; }
        }
        if (fromRecord) {   // the record's own words: "Austin, Texas", "Lyon, France"
            List<String> parts = new ArrayList<>();
            for (String x : rec.split(",")) if (!x.isBlank()) parts.add(x.strip());
            for (String x : parts) { Placed k = placeOf(x, parts); if (k.kind() != PlaceKind.TOWN && !k.country().isEmpty()) return k.country(); }
            String x = countryOf(rec);
            if (!x.isEmpty()) return x;
        }
        return countryNamed(said);
    }

    /**
     * Where a kept look-up of a city placed it, whatever its age, by the first of the distances it was looked up at; "" when the library
     * never looked it up, or when it found another country's town of the name that nothing settled (0.8.5). Never a look-up.
     */
    static String keptWhere(LibraryStore store, String city, int... kms) {
        Path dir = store.root().resolve("catalog").resolve("career-cache");
        for (int km : kms) {
            if (km <= 0) continue;
            Path f = dir.resolve("near3-" + CareerSources.id(city.toLowerCase(Locale.ROOT) + "|" + km) + ".json");
            try {
                if (!Files.isRegularFile(f)) continue;
                JsonNode j = JsonFiles.read(M, f);
                if (unsettled(j)) return "";
                String w = j.path("where").asText("");
                if (!w.isBlank()) return w;
            } catch (IOException | RuntimeException unreadable) { /* the next */ }
        }
        return "";
    }

    /** Whether a kept look-up found another country's town of the name and nothing settled which (0.8.5): the town it took is a guess. */
    static boolean unsettled(JsonNode kept) { return !kept.path("namesake").asText("").isBlank() && !kept.path("settled").asBoolean(false); }

    /**
     * Where a remote posting's place says its remote work is, when it names places and none is the person's own country {@code home} or
     * a region that holds it (0.8.5): "Poland", "Mexico", "Europe"; [] when it names the country or such a region, when it names no place
     * at all, or when the country is not known. A country counts by its name in English or in another of the program's languages
     * ("Schweiz"), by its codes, or by one of its states ("Campbell, CA"); a region by its name ("EMEA"). What the library adds to a bare
     * "Remote" from the posting's own words or its employer's other openings, "(hires in Poland)", counts as its place.
     */
    static List<String> abroad(String loc, String home) {
        if (home == null || home.isEmpty() || loc == null || loc.isBlank()) return List.of();
        List<String> forms = countryForms(home);
        for (String w : loc.split("[^\\p{L}]+")) if (w.length() >= 2 && w.equals(w.toUpperCase(Locale.ROOT)) && forms.subList(1, forms.size()).contains(w)) return List.of();   // its codes: "USA", "Remote, CA" in Canada
        List<String> named = new ArrayList<>(countriesNamed(loc));
        String one = countryOf(loc);   // a state's code after a comma, and a territory of the United States as the United States
        if (!one.isEmpty()) named.add(one);
        for (String part : loc.split("\\s*[,;/()|:–-]+\\s*")) {   // a country by its name in another of the program's languages, "Schweiz"; a nation of the United Kingdom
            String low = part.strip().toLowerCase(Locale.ROOT), x = UK_NATIONS.contains(low) ? "United Kingdom" : COUNTRY_NAMES.get(low);
            if (x != null) named.add(x);
        }
        if (named.contains(home) || home.equals("United States") && named.contains("Georgia")) return List.of();   // beside the United States, Georgia is the state
        List<String> out = new ArrayList<>();
        for (String x : named) if (!out.contains(x)) out.add(x);
        Matcher r = REGIONS.matcher(loc);
        while (r.find()) { if (regionHolds(r.group(1), forms.size() > 1 ? forms.get(1) : "")) return List.of(); if (!out.contains(r.group(1))) out.add(r.group(1)); }
        return out;
    }

    /** The words of a posting's place that open its remote work to every country: "Global", "Remote - Worldwide", "work from anywhere". */
    static final Pattern ANYWHERE_IN = Pattern.compile("(?iu)(?<![\\p{L}])(anywhere|worldwide|world-wide|global|globally|any country|any location|all countries|everywhere|weltweit|partout|ovunque|どこでも|全球)(?![\\p{L}])");

    /** Whether a posting's place opens its remote work to every country (0.8.5): an anywhere word and no country or region beside it ("Remote (Anywhere in the U.S.)" is the United States). */
    static boolean openAnywhere(String loc) { return loc != null && ANYWHERE_IN.matcher(loc).find() && namesNoCountry(loc.replaceAll("(?iu)\\b(anywhere|worldwide|world-wide|global|globally|everywhere)\\b", " ")); }

    /**
     * Whether a place names no country, region or code of one (0.8.5): "Paris", "Remote Cluj-Napoca", "Sydney, remote"; not "Lyon, France",
     * "Austin, TX", "Remote - EMEA" or "USA". Such a place is placed in its country when the opening is read ({@link CareerPlacing}).
     */
    static boolean namesNoCountry(String loc) {
        if (loc == null || loc.isBlank()) return true;
        if (!countriesNamed(loc).isEmpty() || !countryOf(loc).isEmpty() || countryCode(loc) || REGIONS.matcher(loc).find()) return false;
        for (String part : loc.split("\\s*[,;/()|:–-]+\\s*")) { String low = part.strip().toLowerCase(Locale.ROOT); if (UK_NATIONS.contains(low) || COUNTRY_NAMES.containsKey(low)) return false; }
        return true;
    }

    /** The nations of the United Kingdom, which postings name as a country of their own ("London, England"), lower case. */
    private static final Set<String> UK_NATIONS = Set.of("england", "scotland", "wales", "northern ireland");

    /** The regions remote postings name for where their work is open, the longer names first ("Asia-Pacific" before "Asia"). */
    static final Pattern REGIONS = Pattern.compile("(?i)(?<![\\p{L}])(asia-pacific|asia pacific|apac|emea|europe|european|eu|uk&i|dach|benelux|nordics|middle east|mena|africa|asia|oceania"
            + "|latin america|latam|south america|north america|americas)(?![\\p{L}])");

    /**
     * The countries of each continent, by their two-letter codes (0.8.5): what a region a remote posting names holds. A country on two
     * (Turkey, the Caucasus, Egypt) is on both, so a region near it never makes a posting another country's.
     */
    private static final String EUROPE = "AD AL AT AX BA BE BG BY CH CY CZ DE DK EE ES FI FO FR GB GG GI GR HR HU IE IM IS IT JE LI LT LU LV MC MD ME MK MT NL NO PL PT RO RS RU SE SI SJ SK SM UA VA XK TR GE AM AZ",
            MIDDLE_EAST = "AE BH CY EG IL IQ IR JO KW LB OM PS QA SA SY TR YE",
            NORTH_AFRICA = "DZ EG LY MA SD TN EH",
            AFRICA = "AO BF BI BJ BW CD CF CG CI CM CV DJ DZ EG EH ER ET GA GH GM GN GQ GW KE KM LR LS LY MA MG ML MR MU MW MZ NA NE NG RE RW SC SD SH SL SN SO SS ST SZ TD TG TN TZ UG YT ZA ZM ZW",
            ASIA = "AE AF AM AZ BD BH BN BT CN CY GE HK ID IL IN IO IQ IR JO JP KG KH KP KR KW KZ LA LB LK MM MN MO MV MY NP OM PH PK PS QA RU SA SG SY TH TJ TL TM TR TW UZ VN YE",
            OCEANIA = "AS AU CK FJ FM GU KI MH MP NC NF NR NU NZ PF PG PN PW SB TK TO TV UM VU WF WS",
            NORTH_AMERICA = "AG AI AW BB BL BM BQ BS BZ CA CR CU CW DM DO GD GL GP GT HN HT JM KN KY LC MF MQ MS MX NI PA PM PR SV SX TC TT US VC VG VI",
            SOUTH_AMERICA = "AR BO BR CL CO EC FK GF GY PE PY SR UY VE",
            LATIN_AMERICA = "MX GT BZ SV HN NI CR PA CU DO PR HT " + SOUTH_AMERICA;
    private static final Map<String, Set<String>> REGION_HOLDS = regionHolds();
    private static Map<String, Set<String>> regionHolds() {
        Map<String, String> m = new HashMap<>();
        for (String r : List.of("europe", "european", "eu")) m.put(r, EUROPE);
        m.put("emea", EUROPE + " " + MIDDLE_EAST + " " + AFRICA);
        for (String r : List.of("apac", "asia-pacific", "asia pacific")) m.put(r, ASIA + " " + OCEANIA);
        m.put("asia", ASIA); m.put("oceania", OCEANIA); m.put("africa", AFRICA);
        m.put("middle east", MIDDLE_EAST); m.put("mena", MIDDLE_EAST + " " + NORTH_AFRICA);
        m.put("latin america", LATIN_AMERICA); m.put("latam", LATIN_AMERICA); m.put("south america", SOUTH_AMERICA);
        m.put("north america", NORTH_AMERICA); m.put("americas", NORTH_AMERICA + " " + SOUTH_AMERICA);
        m.put("nordics", "DK FI IS NO SE FO AX GL"); m.put("dach", "DE AT CH LI"); m.put("benelux", "BE NL LU"); m.put("uk&i", "GB IE IM JE GG");
        Map<String, Set<String>> out = new HashMap<>();
        m.forEach((k, v) -> out.put(k, Set.copyOf(List.of(v.split(" +")))));
        return out;
    }

    /** Whether a region a posting names holds the country of this two-letter code; a country none of the continents lists is held by every region, so nothing is said of it. */
    static boolean regionHolds(String region, String code) {
        Set<String> in = REGION_HOLDS.get(region.toLowerCase(Locale.ROOT));
        if (in == null || code.isEmpty()) return true;
        boolean known = REGION_HOLDS.values().stream().anyMatch(x -> x.contains(code));
        return !known || in.contains(code);
    }

    /** The initials of a name of several words, capitals: "UK" for "United Kingdom"; "" for one word. */
    private static String initialsOf(String name) {
        List<String> ws = titleTokens(name);
        if (ws.size() < 2) return "";
        StringBuilder b = new StringBuilder();
        for (String w : ws) b.appendCodePoint(Character.toUpperCase(w.codePointAt(0)));
        return b.toString();
    }

    /** The towns near a city, kept with the library for a month; nothing when the name is no city's. */
    /**
     * The towns near a city, kept with the library for a month under the city's name: the kept answer serves again while the places the
     * person decided still name the city it was taken to be, or name nothing; a decided place that names another one of the name looks it
     * up again. An answer kept before the library said which city it took is looked up again, and so is one kept before it said whether
     * another country has a town of the name (0.8.5).
     */
    static Towns near(LibraryStore store, String city, List<String> decided, List<String> record, int km) {
        Path dir = store.root().resolve("catalog").resolve("career-cache"), f = dir.resolve("near3-" + CareerSources.id(city.toLowerCase(Locale.ROOT) + "|" + km) + ".json");   // near3: the answers kept before a town larger than twice the city counted (Boston for Cambridge) are not served again
        try {
            if (Files.isRegularFile(f)) {
                JsonNode j = JsonFiles.read(M, f);
                if (j.has("where") && j.has("namesake") && LocalDate.parse(j.path("at").asText("2000-01-01")).plusDays(31).isAfter(LocalDate.now()) && sameCity(j.path("where").asText(""), decided))
                    return new Towns(j.path("where").asText(""), list(j.path("towns")), j.path("lat").asDouble(0), j.path("lon").asDouble(0), j.path("namesake").asText(""),
                            j.path("settled").asBoolean(false) && (namesCity(j.path("where").asText(""), decided) || namesCity(j.path("where").asText(""), record)));   // settled by the words given now, not those of the look-up
            }
        } catch (Exception stale) { /* read again */ }
        List<String> within = new ArrayList<>(decided); within.addAll(record);
        Towns towns;
        try { towns = NEAR.apply(city, within, km); } catch (RuntimeException e) { towns = new Towns("", List.of()); }
        if (towns == null) towns = new Towns("", List.of());
        try {
            Files.createDirectories(dir);
            ObjectNode o = M.createObjectNode().put("city", city).put("km", km).put("at", LocalDate.now().toString()).put("where", towns.where()).put("lat", towns.lat()).put("lon", towns.lon()).put("namesake", towns.namesake()).put("settled", towns.settled());
            put(o, "decided", decided); put(o, "towns", towns.towns());
            JsonFiles.write(M.writerWithDefaultPrettyPrinter(), f, o);
        } catch (IOException ignored) { }
        return towns;
    }

    /** Whether one of the words names the city a look-up took, by where it lies (0.8.5). */
    static boolean namesCity(String where, List<String> words) {
        for (String w : words) { String word = COUNTRY_SHORT.getOrDefault(w.strip().toLowerCase(Locale.ROOT), w.strip()); if (word.length() >= 3 && has(where, word)) return true; }
        return false;
    }

    /** Whether the places decided beside the city still name the one it was taken to be: they name it, or they name nothing a label could show. */
    static boolean sameCity(String where, List<String> decided) {
        boolean anyWord = false;
        for (String w : decided) {
            String word = COUNTRY_SHORT.getOrDefault(w.strip().toLowerCase(Locale.ROOT), w.strip());
            if (word.length() < 3) continue;
            anyWord = true;
            if (has(where, word)) return true;
        }
        return !anyWord;
    }

    /** A settlement of the name, as Wikidata lists it: its item, its label, its population, and the labels of what it lies within, its country last. */
    record Candidate(String item, String label, double people, String within) {
        Candidate(String item, double people, String within) { this(item, "", people, within); }
    }

    /** A name as a person writes it against a label as Wikidata writes it: case and accents aside. */
    static boolean sameName(String a, String b) {
        if (a == null || b == null) return false;
        String x = Normalizer.normalize(a, Normalizer.Form.NFD).replaceAll("\\p{M}", "").toLowerCase(Locale.ROOT).strip(), y = Normalizer.normalize(b, Normalizer.Form.NFD).replaceAll("\\p{M}", "").toLowerCase(Locale.ROOT).strip();
        return x.equals(y);
    }

    /** Short forms a person writes for a country, and the label Wikidata gives it. */
    static final Map<String, String> COUNTRY_SHORT = Map.of("us", "United States", "usa", "United States", "u.s.", "United States", "uk", "United Kingdom", "gb", "United Kingdom", "fr", "France", "de", "Germany", "jp", "Japan", "ca", "Canada", "au", "Australia");

    /**
     * Which settlement of the name the person means: the most populous whose region or country one of the {@code within} words names (the
     * other places they decided, and where their record puts them); the most populous of all when none says. Cambridge with Massachusetts
     * is the one in Middlesex County, not the one in Ontario, which has more people.
     */
    static Candidate choose(List<Candidate> candidates, List<String> within) { return choose(candidates, "", within); }

    /**
     * As above, for the name asked: the name search matches by prefix, so "San Jose" brings the San Francisco Bay Area and San Jose de
     * Buenavista too; a settlement whose label is the name itself comes before one whose label only begins with it, whatever the people.
     */
    static Candidate choose(List<Candidate> candidates, String name, List<String> within) {
        List<Candidate> cs = new ArrayList<>(candidates);
        cs.sort(Comparator.comparingDouble((Candidate x) -> -x.people()));
        if (!name.isBlank()) {
            List<Candidate> exact = new ArrayList<>();
            for (Candidate x : cs) if (sameName(x.label(), name)) exact.add(x);
            if (!exact.isEmpty()) cs = exact;
        }
        for (String w : within) {   // the words in the order given: the places the person decided before where their record puts them
            String word = COUNTRY_SHORT.getOrDefault(w.strip().toLowerCase(Locale.ROOT), w.strip());
            if (word.length() < 3) continue;
            for (Candidate x : cs) if (has(x.within(), word)) return x;
        }
        if (!name.isBlank())   // no settlement of the very name lies where they said: one whose label holds it does ("City of Valencia", Spain) (0.8.5)
            for (String w : within) {
                String word = COUNTRY_SHORT.getOrDefault(w.strip().toLowerCase(Locale.ROOT), w.strip());
                if (word.length() < 3) continue;
                List<Candidate> all = new ArrayList<>(candidates);
                all.sort(Comparator.comparingDouble((Candidate x) -> -x.people()));
                for (Candidate x : all) if (has(x.label(), name) && has(x.within(), word)) return x;
            }
        return cs.isEmpty() ? null : cs.get(0);
    }

    /** An administrative division's label, which names no town an opening is in: a canton, an arrondissement, a county, a diocese. */
    static final Pattern DIVISION = Pattern.compile("(?iu)\\b(canton|arrondissement|district|county|diocese|archdiocese|eparchy|archeparchy|deanery|region|department|departmental|urban area|metropolitan|metropolis|agglomeration|communauté|métropole|intercommunal|prefecture)\\b");

    /** What Wikidata calls a city or a town, as the classes its places are instances of: a region, a county or a metropolitan area is neither. */
    static final String CITY_OR_TOWN = "wd:Q515 wd:Q3957";

    /**
     * Wikidata, in two queries: the city is the most populous settlement of that name (its entity search, then the settlements among the
     * matches); the towns are every place with a population of {@link #NEAR_MIN_PEOPLE} or more whose coordinates lie within the
     * kilometres, largest first, each counted by where its centre is, whatever its size: Boston, across the river from Cambridge,
     * Massachusetts, and five times its people, is near it. What the size rule of before kept out still stays out: a place more than twice
     * as populous as the city that Wikidata does not call a city or a town is a region, a county or a metropolitan area around it (Greater
     * Boston, Auvergne-Rhône-Alpes), and so is a label of a division at any size; and the city itself.
     */
    static Towns nearFromWikidata(String city, List<String> within, int km) {
        String name = city.replace("\"", "").strip();
        String body = CareerSources.get("https://query.wikidata.org/sparql?format=json&query=" + URLEncoder.encode(settlementsQuery(name), StandardCharsets.UTF_8));
        if (body == null) return new Towns("", List.of());
        List<Candidate> candidates = new ArrayList<>();
        Map<String, double[]> at = new HashMap<>();   // where each candidate is: "Point(lon lat)"
        try { candidates = settlements(body, at); } catch (IOException e) { return new Towns("", List.of()); }
        Candidate chosen = choose(candidates, name, within);
        if (chosen == null) return new Towns("", List.of());
        String other = namesake(candidates, chosen, name, List.of());   // another country's town of the name, whatever the words say (0.8.5)
        boolean settled = !other.isEmpty() && namesake(candidates, chosen, name, within).isEmpty();   // and whether the words placed the one taken
        double[] centre = at.getOrDefault(chosen.item(), new double[]{0, 0});
        long twice = Math.round(2 * chosen.people());   // only a place larger than this is asked whether it is a city or a town: one class walk for a few places, not for two hundred
        String q = "SELECT DISTINCT ?t ?tLabel ?pop ?town WHERE { wd:" + chosen.item() + " wdt:P625 ?loc . SERVICE wikibase:around { ?t wdt:P625 ?tloc . bd:serviceParam wikibase:center ?loc . bd:serviceParam wikibase:radius \"" + Math.max(1, km) + "\" . } "
                + "?t wdt:P1082 ?pop . FILTER(?pop >= " + NEAR_MIN_PEOPLE + ") FILTER(?t != wd:" + chosen.item() + ") "
                + (twice > 0 ? "BIND(IF(?pop > " + twice + ", EXISTS { ?t wdt:P31/wdt:P279* ?k . VALUES ?k { " + CITY_OR_TOWN + " } }, true) AS ?town) " : "")
                + "SERVICE wikibase:label { bd:serviceParam wikibase:language \"en,fr,de,es,pt,it,ja,nl\". } } ORDER BY DESC(?pop) LIMIT 200";
        body = CareerSources.get("https://query.wikidata.org/sparql?format=json&query=" + URLEncoder.encode(q, StandardCharsets.UTF_8));
        List<String> out = new ArrayList<>();
        if (body == null) return new Towns(chosen.within(), out, centre[0], centre[1], other, settled);
        try {
            for (JsonNode r : M.readTree(body).path("results").path("bindings")) {
                String label = r.path("tLabel").path("value").asText("").strip();
                double pop = r.path("pop").path("value").asDouble(0);
                boolean town = r.path("town").path("value").asText("").equals("true");   // a city or a town by Wikidata's classes; an answer without it keeps a larger place out, as before
                if (label.isEmpty() || label.matches("Q\\d+") || label.equalsIgnoreCase(name) || (chosen.people() > 0 && pop > 2 * chosen.people() && !town) || DIVISION.matcher(label).find()) continue;
                if (out.stream().noneMatch(x -> x.equalsIgnoreCase(label))) out.add(label);
                if (out.size() >= 100) break;
            }
        } catch (IOException ignored) { }
        // what the city lies within, for the log: the nearest division first, the country last, as Wikidata gave them
        return new Towns(chosen.within().replace("; ", ", "), out, centre[0], centre[1], other, settled);
    }

    /** Wikidata's settlements of a name, by its entity search: each with its people and the labels of what it lies within, its country last. */
    static String settlementsQuery(String name) {
        return "SELECT ?c ?cLabel ?cpop (GROUP_CONCAT(DISTINCT ?aLabel; separator=\"; \") AS ?within) ?countryLabel (SAMPLE(?loc) AS ?at) WHERE { SERVICE wikibase:mwapi { bd:serviceParam wikibase:endpoint \"www.wikidata.org\"; "
                + "wikibase:api \"EntitySearch\"; mwapi:search \"" + name.replace("\"", "").strip() + "\"; mwapi:language \"en\" . ?c wikibase:apiOutputItem mwapi:item . } ?c wdt:P1082 ?cpop . ?c wdt:P625 ?loc . ?c wdt:P31/wdt:P279* wd:Q486972 . "
                + "OPTIONAL { ?c wdt:P17 ?country } OPTIONAL { ?c wdt:P131+ ?a . ?a rdfs:label ?aLabel FILTER(lang(?aLabel) = \"en\") } SERVICE wikibase:label { bd:serviceParam wikibase:language \"en\". } } "
                + "GROUP BY ?c ?cLabel ?cpop ?countryLabel ORDER BY DESC(?cpop) LIMIT 8";
    }

    /** The settlements in an answer to {@link #settlementsQuery}; where each one is goes into {@code at} by its item ("Point(lon lat)" as lat, lon). */
    static List<Candidate> settlements(String body, Map<String, double[]> at) throws IOException {
        List<Candidate> candidates = new ArrayList<>();
        for (JsonNode r : M.readTree(body).path("results").path("bindings")) {
            String item = r.path("c").path("value").asText("").replaceFirst(".*/", ""), country = r.path("countryLabel").path("value").asText("").strip(), in = r.path("within").path("value").asText("").strip();
            if (item.matches("Q\\d+")) candidates.add(new Candidate(item, r.path("cLabel").path("value").asText(""), r.path("cpop").path("value").asDouble(0), in + (country.isEmpty() ? "" : "; " + country)));
            Matcher pt = Pattern.compile("Point\\(([-\\d.]+) ([-\\d.]+)\\)").matcher(r.path("at").path("value").asText(""));
            if (pt.find()) try { at.put(item, new double[]{Double.parseDouble(pt.group(2)), Double.parseDouble(pt.group(1))}); } catch (NumberFormatException ignored) { }
        }
        return candidates;
    }

    /** No town of a posting is looked up: what every test starts with (NoLiveChecks), unless it sets its own. */
    public static void noSettlementLookUps() { SETTLEMENTS = name -> List.of(); }

    /** The settlements Wikidata knows by a name ({@link #settlementsQuery}); null when it did not answer. A test puts its own here. */
    static volatile Function<String, List<Candidate>> SETTLEMENTS = name -> {
        String body = CareerSources.get("https://query.wikidata.org/sparql?format=json&query=" + URLEncoder.encode(settlementsQuery(name), StandardCharsets.UTF_8));
        if (body == null) return null;
        try { return settlements(body, new HashMap<>()); } catch (IOException e) { return null; }
    };

    /**
     * Another town of the name the person may have meant (0.8.5): of the look-up's candidates, the most populous other one whose label is the
     * name or holds it, in another country, with at least a third of the chosen town's people; "" when there is none, or when something
     * the person named placed the chosen one. Said as where it lies: "Valencian Community, Spain".
     */
    static String namesake(List<Candidate> candidates, Candidate chosen, String name, List<String> within) {
        for (String w : within) {   // the person's words placed it: nothing to ask
            String word = COUNTRY_SHORT.getOrDefault(w.strip().toLowerCase(Locale.ROOT), w.strip());
            if (word.length() >= 3 && has(chosen.within(), word)) return "";
        }
        String country = countryOfWhere(chosen.within());
        List<Candidate> cs = new ArrayList<>(candidates);
        cs.sort(Comparator.comparingDouble((Candidate x) -> -x.people()));
        for (Candidate x : cs) {
            if (x.item().equals(chosen.item()) || !(sameName(x.label(), name) || has(x.label(), name))) continue;
            String c = countryOfWhere(x.within());
            if (!c.isEmpty() && !c.equalsIgnoreCase(country) && x.people() * 3 >= chosen.people()) return placedAt(name, x.within());
        }
        return "";
    }

    /** The country a look-up's "where" ends with. */
    static String countryOfWhere(String where) {
        String[] parts = where == null ? new String[0] : where.split("\\s*[;,]\\s*");
        return parts.length == 0 ? "" : parts[parts.length - 1].strip();
    }

    /**
     * Where a town lies, said short (0.8.5): its state or province when the library knows it, else the first division Wikidata gave that is
     * no county, district or metropolitan area and does not hold the town's own name; then its country. "Carabobo, Venezuela",
     * "Texas, United States", "Auvergne-Rhône-Alpes, France"; "" when the look-up placed it nowhere.
     */
    static String placedAt(String town, String where) {
        String country = countryOfWhere(where);
        if (country.isEmpty()) return "";
        List<String> divisions = new ArrayList<>();
        for (String part : where.split("\\s*[;,]\\s*")) {
            String d = part.strip();
            if (d.isEmpty() || d.equalsIgnoreCase(country) || has(d, town) || DIVISION.matcher(d).find() || divisions.contains(d)) continue;
            divisions.add(d);
        }
        String region = divisions.stream().filter(d -> REGIONS_OF.containsKey(d.toLowerCase(Locale.ROOT)) || STATES_BY_NAME.containsKey(d.toLowerCase(Locale.ROOT))).findFirst()
                .orElse(divisions.isEmpty() ? "" : divisions.get(0));
        return region.isEmpty() ? country : region + ", " + country;
    }

    /** A place of the cut as the summary says it: a town the library looked up, with where it took it to be, or the two it may be (0.8.5). */
    static String shown(Cut c, String place) {
        TownAt t = c.townsAt().get(place);
        if (t != null && t.unplaced()) return place + " (by the name alone, " + countryIn(t.either().get(0)) + "'s or " + countryIn(t.either().get(1)) + "'s)";
        String at = t == null ? "" : placedAt(place, t.where());
        return at.isEmpty() ? place : place + " (" + at + ")";
    }

    /**
     * A town of the cut placed in neither of two countries, as the question asks about it (0.8.5): its name, where each of the two lies
     * ("Carabobo, Venezuela"), the larger first, and where a cut made before had taken it to be ("" when it had not).
     */
    public record Asked(String town, String first, String second, String assumed) {
        public String firstCountry() { return countryIn(first); }
        public String secondCountry() { return countryIn(second); }
    }

    /** The towns of the cut the person is asked about; none for a cut with none, or no cut. */
    public static List<Asked> asked(Cut c) {
        List<Asked> out = new ArrayList<>();
        if (c == null) return out;
        c.townsAt().forEach((town, t) -> {
            if (t.unplaced() && !countryIn(t.either().get(0)).isEmpty() && !countryIn(t.either().get(1)).isEmpty()) out.add(new Asked(town, t.either().get(0), t.either().get(1), t.assumed()));
        });
        return out;
    }

    /** The question about one town, without the step that answers it: where a cut made before had taken it, which of two, and what the search does meanwhile. */
    public static String question(Asked a) {
        Chrome ch = Chrome.now();
        String q = ch.t("There is a {0} in {1} and one in {2}. Which do you mean?", a.town(), countrySaid(a.firstCountry()), countrySaid(a.secondCountry())) + " "
                + ch.t("Until you say, the search goes by the name alone and adds no towns near it.");
        return a.assumed().isEmpty() ? q : ch.t("Your filter had taken {0} to be the one in {1}, the larger of the two.", a.town(), countrySaid(countryIn(a.assumed()))) + " " + q;
    }

    /** A country, by its English name, as the person's language names it ("España" on a Spanish page); the answer is read in any of them. */
    public static String countrySaid(String country) {
        Locale l = Chrome.now().locale();
        if (l.getLanguage().equals("en")) return country;
        for (String iso : Locale.getISOCountries()) { Locale x = Locale.of("", iso); if (x.getDisplayCountry(Locale.ENGLISH).equalsIgnoreCase(country)) return x.getDisplayCountry(l); }
        return country;
    }

    /**
     * What a door says of the cut's towns of two countries' name (0.8.5): for each one asked about, the question and the one step that
     * answers it, by {@code how}: "researchzosho career" at the terminal gives the command, "/career" in the chat the word to type, and ""
     * (a run's summary, read on the runs page) the buttons at the top of the openings page; for each one the person answered whose towns
     * near it wait for the next search, that sentence and the one step that changes the answer. "" when there is nothing to say.
     */
    public static String townAsked(Cut c, String how) {
        List<String> out = new ArrayList<>();
        Chrome ch = Chrome.now();
        for (Asked a : asked(c)) {
            String one = countrySaid(a.firstCountry()), two = countrySaid(a.secondCountry());
            out.add(question(a));
            out.add(how == null || how.isBlank() ? ch.t("To answer, use the buttons at the top of the openings page.")
                    : how.startsWith("/") ? ch.t("To answer, type {0} or {1}.", one, two)
                    : ch.t("To answer, type {0} or {1}.", how + " town " + one, how + " town " + two));
        }
        if (c != null) c.townsAt().forEach((town, t) -> { if (!t.later().isEmpty()) out.add((townLater(town, t.later()) + " " + changeStep(how, town, countryIn(t.other()))).strip()); });
        return String.join(" ", out);
    }

    /** What an answer does at once and what waits for the next search. */
    static String townLater(String town, String country) {
        return Chrome.now().t("{0} is taken as the one in {1}. The openings already found are sorted with it now. From your next search, the towns near it count too, and the search looks for openings in {0}, {1}.", town, countrySaid(country));
    }

    /** The one step that changes an answer the person gave, for a door where they type: the command with the town and the other country; "" for a page, whose button says it. */
    static String changeStep(String how, String town, String other) {
        return how == null || how.isBlank() || other.isEmpty() ? "" : Chrome.now().t("To change it, type {0}.", how + " town " + town + ", " + countrySaid(other));
    }

    public static String answerTown(LibraryStore store, Career.Seeker s, String town, String country) throws IOException { return answerTown(store, s, town, country, ""); }

    /**
     * The person says which of two towns of one name they mean (0.8.5): {@code country} in their words ("Spain", "España", "the one in
     * Spain"), {@code town} the town's name, or "" for whichever town asked about has that country; {@code how} the door's command, for the
     * step that changes it ("" on a page). Kept with their answers, so it is never asked again; the cut takes the country beside the town
     * at once, as if they had written it there, so the openings already found are judged with it when they are next shown, with no new
     * search; the towns near it and the search's own words follow at the next search. With the town named, a town the person answered
     * before takes the other country the same way: a wrong answer is changed where it was given. A town their own words or record placed
     * is changed in their places. Says so in a sentence; throws IllegalArgumentException, said for the person, when there is nothing to
     * say which of or the words name neither.
     */
    public static String answerTown(LibraryStore store, Career.Seeker s, String town, String country, String how) throws IOException {
        Cut c = kept(store, s);
        List<Asked> asked = asked(c);
        String word = country == null ? "" : country.strip();
        boolean named = town != null && !town.isBlank();
        Asked unsaid = null;
        for (Asked a : asked) {
            if (named && !fold(a.town()).equals(fold(town))) continue;
            String one = a.firstCountry(), two = a.secondCountry();
            boolean first = names(word, one, ""), second = names(word, two, "");
            if (first == second) { if (unsaid == null) unsaid = a; continue; }
            String meant = first ? one : two, where = first ? a.first() : a.second(), other = first ? a.second() : a.first();
            keepAnswer(store, s, a.town(), meant);
            Map<String, TownAt> at = new LinkedHashMap<>(c.townsAt());
            at.put(a.town(), new TownAt(where, "", List.of(), other, "", meant));
            save(store, s, withAnswers(c.placing(at), Map.of(fold(a.town()), meant)));
            Career.log(store, s, "You said " + a.town() + " is the one in " + meant + ": the filter holds it so from now on, the openings are judged with it, and the towns near it are looked up at your next search.");
            return (townLater(a.town(), meant) + " " + changeStep(how, a.town(), countryIn(other))).strip();
        }
        if (unsaid != null) throw new IllegalArgumentException(Chrome.now().t("Say {0} or {1}.", countrySaid(unsaid.firstCountry()), countrySaid(unsaid.secondCountry())));
        Map<String, String> answers = answers(store, s);
        if (named && c != null) for (Map.Entry<String, TownAt> e : c.townsAt().entrySet()) {   // a town the person answered before: the other one now
            TownAt t = e.getValue();
            if (!fold(e.getKey()).equals(fold(town)) || !answers.containsKey(fold(town)) || t.other().isEmpty() || t.country().isEmpty()) continue;
            String now = t.country(), then = countryIn(t.other());
            boolean other = names(word, then, ""), same = names(word, now, "");
            if (same && !other) return Chrome.now().t("{0} is the one in {1} already.", e.getKey(), countrySaid(now));
            if (!other || same) throw new IllegalArgumentException(Chrome.now().t("Say {0} or {1}.", countrySaid(now), countrySaid(then)));
            return answerAgain(store, s, c, e.getKey(), t, then, how);
        }
        throw new IllegalArgumentException(Chrome.now().t("There is no town to say which of: the filter has placed every town it holds."));
    }

    /**
     * An answer the person gave, changed to the other town of the name (0.8.5): kept so, the country beside the town in the cut's places
     * changed, the towns near the one before and remote work in its country let go, and the cut judged with it at once, as for a first answer.
     */
    static String answerAgain(LibraryStore store, Career.Seeker s, Cut c, String town, TownAt t, String meant, String how) throws IOException {
        String was = t.country();
        keepAnswer(store, s, town, meant);
        List<String> places = new ArrayList<>(), around = new ArrayList<>();
        for (String x : c.places()) places.add(placeOf(x, c.places()).kind() == PlaceKind.COUNTRY && placeOf(x, c.places()).country().equalsIgnoreCase(was) ? meant : x);
        for (String x : c.around()) around.add(placeOf(x, c.places()).kind() == PlaceKind.COUNTRY && placeOf(x, c.places()).country().equalsIgnoreCase(was) ? meant : x);
        List<String> nearby = new ArrayList<>(c.nearby()), its = keptTowns(store, town, c.nearKm());
        if (c.townsAt().size() == 1) nearby.clear(); else nearby.removeIf(x -> its.stream().anyMatch(y -> y.equalsIgnoreCase(x)));   // the towns near the one before
        List<String> remoteWhere = new ArrayList<>(c.remoteWhere());
        if (!names(theirWords(store, s, c).get(0), was, "")) remoteWhere.removeAll(countryForms(was));   // remote work had been taken to be in its country
        Map<String, TownAt> at = new LinkedHashMap<>(c.townsAt());
        at.put(town, new TownAt(t.other(), "", List.of(), placedAt(town, t.where()), "", meant));
        Cut again = new Cut(c.titles(), c.titlesAlso(), c.titlesNot(), c.areas(), places, c.remote(), remoteWhere, c.preferTitles(), c.preferPlaces(), c.maxPeople(), c.minPeople(), c.by(), c.at(), c.basis(),
                nearby, nearby.isEmpty() ? 0 : c.nearKm(), c.searchTitles(), c.alsoTitles(), c.placeGuess(), around, at, c.remoteHome());
        save(store, s, withAnswers(again, Map.of(fold(town), meant)));
        Career.log(store, s, "You changed your answer: " + town + " is the one in " + meant + ", not the one in " + was + ". The openings are judged with it now, and the towns near it are looked up at your next search.");
        return (townLater(town, meant) + " " + changeStep(how, town, was)).strip();
    }

    /** The answer kept, by the town's name: the country and the day. */
    static void keepAnswer(LibraryStore store, Career.Seeker s, String town, String country) throws IOException {
        Path f = answersFile(store, s);
        ObjectNode o = Files.isRegularFile(f) && JsonFiles.read(M, f) instanceof ObjectNode kept ? kept : M.createObjectNode();
        ObjectNode towns = o.path("towns") instanceof ObjectNode t ? t : o.putObject("towns");
        towns.putObject(town).put("country", country).put("at", LocalDate.now().toString());
        Files.createDirectories(f.getParent());
        JsonFiles.write(M.writerWithDefaultPrettyPrinter(), f, o);
    }

    /**
     * A plain line of a chat that is the answer to a question about a town and nothing else (0.8.5): case and its end's punctuation aside,
     * the name of one of the two countries asked between, in English or another of the program's languages ("Spain", "España"), or the
     * words of its button in the chat's language ("The one in Spain"), for the one person with such a question; null for any other line,
     * "wine from Spain" among them, which the chat then takes as it would.
     */
    public static String answerByWord(LibraryStore store, String line) {
        String w = line == null ? "" : line.strip().replaceAll("[.!?。！？]+$", "").strip();
        if (w.isEmpty() || w.startsWith("/")) return null;
        try {
            Career.Seeker who = null; Asked which = null; String meant = ""; int found = 0;
            for (Career.Seeker s : Career.seekers(store)) {
                Cut c = kept(store, s);
                for (Asked a : asked(c)) {
                    boolean first = isAnswer(w, a.firstCountry()), second = isAnswer(w, a.secondCountry());
                    if (first != second) { who = s; which = a; meant = first ? a.firstCountry() : a.secondCountry(); found++; }
                }
            }
            return found == 1 ? answerTown(store, who, which.town(), meant, "/career") : null;
        } catch (IOException | RuntimeException e) { return null; }
    }

    /** Whether a line, its end's punctuation off, is a country's name in one of the program's languages or its button's words, case aside. */
    static boolean isAnswer(String line, String country) {
        for (String n : countryNames(country)) if (n.equalsIgnoreCase(line)) return true;
        return Chrome.now().t("The one in {0}", countrySaid(country)).equalsIgnoreCase(line);
    }

    /** What the library took remote work to mean when the person named no place for it (0.8.5): "Remote: taken to mean in your own country (United States), since you named no place for it."; "" when it took nothing. */
    public static String remoteTaken(Cut c) {
        return c == null || c.remoteHome().isEmpty() ? "" : Chrome.now().t("Remote: taken to mean in your own country ({0}), since you named no place for it.", c.remoteHome());
    }

    /**
     * As above, with the one step that changes it, for a door where the person types (0.8.5): {@code how} is the command's start,
     * "researchzosho career" at the terminal, "/career" in the chat. Said once where the filter is shown; "" when nothing was taken.
     */
    public static String remoteAssumed(Cut c, String how) {
        String taken = remoteTaken(c);
        return taken.isEmpty() ? "" : taken + " " + Chrome.now().t("To see remote jobs anywhere: {0}", how + " cut remote-where anywhere");
    }

    /** The long form of each executive abbreviation and back, so "CTO" finds "Chief Technology Officer" and the other way round. */
    static final Map<String, String> LONG = Map.ofEntries(Map.entry("cto", "Chief Technology Officer"), Map.entry("ceo", "Chief Executive Officer"), Map.entry("coo", "Chief Operating Officer"),
            Map.entry("cfo", "Chief Financial Officer"), Map.entry("cpo", "Chief Product Officer"), Map.entry("cio", "Chief Information Officer"), Map.entry("ciso", "Chief Information Security Officer"),
            Map.entry("cmo", "Chief Marketing Officer"), Map.entry("cro", "Chief Revenue Officer"), Map.entry("cso", "Chief Strategy Officer"), Map.entry("cdo", "Chief Data Officer"),
            Map.entry("vp", "Vice President"), Map.entry("svp", "Senior Vice President"), Map.entry("evp", "Executive Vice President"), Map.entry("gm", "General Manager"));
    /** Words that are no role on their own: "Executive" is in Account Executive, "Officer" in every C-level title, "Chief" in Chief of Staff. */
    static final Set<String> NOT_A_ROLE = Set.of("executive", "officer", "chief", "senior", "staff", "level");

    /**
     * The model's other titles of the same work that name it: one whose every telling word is a level or one of the cut's own single
     * words ("Senior Designer", "Design Lead" beside the word Designer) names no work of its own and would let every such title through,
     * so it is left out; "UI Designer", "Product Designer" and "Joiner" stay.
     */
    static List<String> naming(List<String> also, List<String> roleWords) {
        List<String> out = new ArrayList<>();
        for (String t : also) {
            List<String> tell = telling(t);
            boolean generic = tell.stream().allMatch(w -> roleWords.stream().map(r -> r.toLowerCase(Locale.ROOT)).anyMatch(r -> r.startsWith(w) || w.startsWith(r)));
            if (!tell.isEmpty() && !generic) out.add(t);
        }
        return out;
    }

    /** The model's title words, with each abbreviation's long form beside it and the words that are no role on their own left out. */
    static List<String> titleWords(List<String> words) {
        List<String> out = new ArrayList<>();
        for (String w : words) {
            String k = w.toLowerCase(Locale.ROOT).strip();
            if (NOT_A_ROLE.contains(k)) continue;
            if (out.stream().noneMatch(x -> x.equalsIgnoreCase(w))) out.add(w);
            String lng = LONG.get(k);
            if (lng != null && out.stream().noneMatch(x -> x.equalsIgnoreCase(lng))) out.add(lng);
            for (Map.Entry<String, String> e : LONG.entrySet()) if (e.getValue().equalsIgnoreCase(k) && out.stream().noneMatch(x -> x.equalsIgnoreCase(e.getKey()))) out.add(e.getKey().toUpperCase(Locale.ROOT));
        }
        return out;
    }

    /** The person sets the cut's words themselves: each field a list in their words, separated by commas; the cut is theirs from then on. */
    public static Cut set(LibraryStore store, Career.Seeker s, Map<String, String> f) throws IOException { return setting(store, s, f).cut(); }

    /** A cut the person set, and what the answer says of it beside the cut's sentence: "" or the contradiction in their words and what the cut does. */
    public record Setting(Cut cut, String said) { }

    /**
     * As {@link #set}, saying a contradiction in the person's own words (0.8.4): their latest word wins. Words kept out given now that
     * titles they want hold stay, and the answer says which titles they now hide; titles given now that hold a word kept out before take
     * that word out of the words kept out, and the answer says so.
     */
    public static Setting setting(LibraryStore store, Career.Seeker s, Map<String, String> f) throws IOException {
        Cut was = kept(store, s);
        if (was == null) was = Cut.NONE;
        String remote = f.containsKey("remote") ? f.get("remote").strip().toLowerCase(Locale.ROOT) : was.remote();
        if (!List.of("only", "fine", "no", "").contains(remote)) throw new IllegalArgumentException("Remote is one of only, fine, no, or empty for not decided.");
        // title words of the person's own: they decide what passes and what is searched, so the library's whole titles go unless given with them
        boolean mine = f.containsKey("titles") && !f.containsKey("search_titles") && !f.containsKey("also_titles");
        Cut c = new Cut(field(f, "titles", was.titles()), field(f, "titles_also", was.titlesAlso()), field(f, "titles_not", was.titlesNot()), field(f, "areas", was.areas()), field(f, "places", was.places()), remote, field(f, "remote_where", was.remoteWhere()),
                field(f, "prefer_titles", was.preferTitles()), field(f, "prefer_places", was.preferPlaces()), count(f, "max_people", was.maxPeople()), count(f, "min_people", was.minPeople()), "you", LocalDate.now().toString(), basis(store, s),
                was.nearby(), was.nearKm(), field(f, "search_titles", mine ? List.of() : was.searchTitles()), field(f, "also_titles", mine ? List.of() : was.alsoTitles()), was.placeGuess(),
                f.containsKey("places") ? List.of() : was.around(), f.containsKey("places") ? Map.of() : was.townsAt());   // places the person writes are all places of their own
        if (f.containsKey("places")) c = withNearby(store, s, withAnswers(c.near(List.of(), 0), answers(store, s)), f.containsKey("near_km") ? count(f, "near_km", NEAR_KM) : radiusWanted(store, s), new LinkedHashMap<>(), was);   // a town answered before keeps its answer (0.8.5)
        Map<String, List<String>> bad = contradictions(c);
        String said = "";
        if (!bad.isEmpty() && !f.containsKey("titles_not")) {   // the titles are their latest word: what was kept out before gives way
            c = withoutContradictions(c);
            said = Chrome.now().t("The filter kept out {0}, which is in the titles you want ({1}): your latest word wins, so the filter no longer keeps out {0}.", and(List.copyOf(bad.keySet())), String.join(", ", heldBy(bad)));
        } else if (!bad.isEmpty()) said = hides(bad);
        save(store, s, c);
        Career.log(store, s, "You set the search's filter: " + summary(c) + "." + (said.isEmpty() ? "" : " " + said));
        return new Setting(c, said);
    }

    /** What a person's own contradiction hides, for every door that shows their cut: "" when it has none. */
    public static String hides(Cut c) { return c == null || c.by().equals("library") ? "" : hides(contradictions(c)); }

    private static String hides(Map<String, List<String>> bad) {
        if (bad.isEmpty()) return "";
        return Chrome.now().t("You keep out {0}, which is in the titles you want ({1}): the filter keeps your latest word, so openings with those titles do not pass. Take one of the two out to change it.",
                and(List.copyOf(bad.keySet())), String.join(", ", heldBy(bad)));
    }

    /**
     * The words the cut keeps out that a title or word it wants holds, each with the wanted ones that hold it (0.8.4). A word kept out
     * cuts every title that has it, so such a word keeps out the very titles the cut wants: "UX", "UI" and "Product" kept out beside "UX
     * Designer", "UI Designer" and "Product Designer" (the 27B on 2026-11-27, in two setups of three of one seeker's decisions). Initials
     * count as the judge reads them: "UX" kept out is in "User Experience Designer", "User Experience" in "UX Designer". A kept-out phrase
     * that holds a wanted title and more ("Junior UX Designer" beside "UX Designer", "Field CTO" beside "CTO") names other work: it stays.
     */
    static Map<String, List<String>> contradictions(Cut c) {
        Map<String, List<String>> out = new LinkedHashMap<>();
        List<String> wanted = new ArrayList<>(c.wholeTitles());
        for (List<String> ws : List.of(c.titles(), c.titlesAlso(), c.areas())) for (String w : ws) if (wanted.stream().noneMatch(x -> x.equalsIgnoreCase(w))) wanted.add(w);
        for (String k : c.titlesNot()) for (String t : wanted) if (wantedHolds(t, k)) out.computeIfAbsent(k, x -> new ArrayList<>()).add(t);
        return out;
    }

    /** Whether a title or word the cut wants has a word it keeps out: as words, or as the initials of its words, or spelled out from its initials. */
    static boolean wantedHolds(String wanted, String kept) {
        if (has(wanted, kept)) return true;
        List<String> tw = titleTokens(wanted), kw = titleTokens(kept);
        if (kw.size() == 1 && !capitals(kept).isEmpty())   // initials kept out, "UX": in a title of the words they stand for
            for (int i = 0; i < tw.size(); i++) for (int j = i + 2; j <= tw.size(); j++) if (initials(kw.get(0), tw.subList(i, j))) return true;
        if (kw.size() >= 2) for (String x : capitals(wanted)) if (initials(x, kw)) return true;   // words kept out, "User Experience": in a title of their initials
        return false;
    }

    /** The cut without the words it keeps out that a title or word it wants holds. */
    static Cut withoutContradictions(Cut c) {
        Map<String, List<String>> bad = contradictions(c);
        if (bad.isEmpty()) return c;
        return c.keepingOut(c.titlesNot().stream().filter(k -> !bad.containsKey(k)).toList());
    }

    /** The wanted titles and words that hold the contradicting words, once each, in order. */
    private static List<String> heldBy(Map<String, List<String>> bad) {
        List<String> out = new ArrayList<>();
        for (List<String> ts : bad.values()) for (String t : ts) if (out.stream().noneMatch(x -> x.equalsIgnoreCase(t))) out.add(t);
        return out;
    }

    // ---------------------------------------------------------------- applying the cut

    /**
     * Whether an opening passes, and why not when it does not (or, when it passes as a near miss by its title, why); whether its place is
     * unknown; what it mentions of the things kept out.
     */
    public record Verdict(boolean passes, String why, boolean placeUnknown, List<String> mentions) { }

    public static Verdict judge(Cut c, Opening o, List<String> keepOut) { return judge(c, o, keepOut, null); }

    /** As above, with what the opening's words mention of the things kept out, as kept with it; null reads them from its words. */
    public static Verdict judge(Cut c, Opening o, List<String> keepOut, List<String> mentioned) { return judge(c, o, keepOut, mentioned, null, 0); }

    /** The company's size as the library knows it, and how many openings its own board carries; null and 0 when not known. */
    public record Company(CareerSize.People people, int openings, List<String> kindsOut, String does) {
        public Company(CareerSize.People people, int openings) { this(people, openings, List.of(), ""); }
    }

    /** How the reason begins for an opening whose employer is of a kind the person rules out. */
    static final String KIND_OUT = "its employer is of a kind you rule out";

    /** As above, with what the library knows of the company: a decided size cuts a company known to be far outside it. */
    public static Verdict judge(Cut c, Opening o, List<String> keepOut, List<String> mentioned, Company company, int unused) {
        for (String k : keepOut) {
            if (has(o.company(), k) || CareerSearch.key(o.company()).equals(CareerSearch.key(k))) return new Verdict(false, "the company, " + o.company() + ", is one you keep out, or where you work now", false, List.of());
            if (keptInAnyForm(o.title(), k)) return new Verdict(false, "its title has " + k + ", which you keep out", false, List.of());
        }
        if (company != null && !company.kindsOut().isEmpty())   // what it says of itself makes it a kind of employer the person rules out
            return new Verdict(false, KIND_OUT + " (" + String.join(", ", company.kindsOut()) + ")" + (company.does().isBlank() ? "" : ": " + company.does()), false, List.of());
        List<String> open = openRoles(c, o);
        if (open.isEmpty()) { for (String w : c.titlesNot()) if (keeps(c, o.title(), w)) return new Verdict(false, "its title has " + w, false, List.of()); }
        List<String> whole = c.wholeTitles();
        Held h = whole.isEmpty() ? Held.NONE : held(c, o);
        if (!whole.isEmpty()) {   // the role as whole titles: every word that tells this work from another, of one of them (0.8.4)
            if (h == Held.NONE) return new Verdict(false, "its title is none of the titles you want (" + String.join(", ", whole) + ")", false, List.of());
        } else {   // a cut the person set in their own words: any of its words, as before
            if (!c.titles().isEmpty() && c.titles().stream().noneMatch(w -> has(o.title(), w))) return new Verdict(false, "its title has none of the words you want", false, List.of());
            if (!c.areas().isEmpty() && !c.titles().isEmpty() && c.titles().stream().filter(w -> has(o.title(), w)).allMatch(w -> GENERIC.matcher(w).matches())
                    && c.areas().stream().noneMatch(a -> has(o.title(), a))) return new Verdict(false, "its title gives a rank without the area you work in", false, List.of());
        }
        if (!c.titlesAlso().isEmpty() && c.titlesAlso().stream().noneMatch(w -> has(o.title(), w))) return new Verdict(false, "its title has none of the second words you want", false, List.of());
        String loc = o.location();
        boolean remote = o.remote() || CareerSources.remote(loc);   // a reader that read remote in English only: the place's own words, in the program's languages
        boolean unknown = loc.isBlank() && !remote;
        List<String> own = c.ownPlaces();
        boolean inPlace = own.stream().anyMatch(p -> namesTown(c, loc, p)) || c.nearby().stream().anyMatch(t -> has(loc, t));
        boolean around = !inPlace && c.around().stream().anyMatch(p -> has(loc, p));   // elsewhere in the state or the country of the person's town: a near miss (0.8.5)
        List<String> abroad = remote && !inPlace ? abroad(loc, c.remoteHome()) : List.of();   // remote in another country only, for a person whose remote work is taken to be in their own: a near miss that says where (0.8.5)
        boolean remoteHere = remote && abroad.isEmpty() && remoteFrom(c, loc);
        boolean whereUnknown = remote && !remoteHere && abroad.isEmpty() && (bareRemote(loc) || HIRES_IN.matcher(loc).find());   // "Remote" and nothing more, or at an employer that hires elsewhere: a near miss (0.8.5)
        if (!unknown) {
            switch (c.remote()) {
                case "only" -> { if (!remoteHere && !whereUnknown && abroad.isEmpty()) return new Verdict(false, remote ? "it is remote from a place you did not name" : "it is not remote", false, List.of()); }
                case "no" -> { if (!c.places().isEmpty() && !inPlace && !around) return new Verdict(false, "it is not in a place you want", false, List.of()); if (c.places().isEmpty() && remote && (bareRemote(loc) || HIRES_IN.matcher(loc).find())) return new Verdict(false, "it is remote", false, List.of()); }
                default -> { if (!c.places().isEmpty() && !inPlace && !around && !(c.remote().equals("fine") && (remoteHere || whereUnknown || !abroad.isEmpty()))) return new Verdict(false, "it is not in a place you want", false, List.of()); }
            }
        }
        if (company != null) {
            CareerSize.People p = company.people();
            if (c.maxPeople() > 0 && p != null && p.low() > 2L * c.maxPeople()) return new Verdict(false, "its company has " + p.words() + " (" + p.source() + "), more than twice the " + String.format("%,d", c.maxPeople()) + " you decided", false, List.of());
            if (c.maxPeople() > 0 && c.maxPeople() <= 200 && company.openings() >= 100) return new Verdict(false, "its own board lists " + company.openings() + " openings, more than a company of under " + String.format("%,d", c.maxPeople() + 1) + " people has", false, List.of());
            if (c.minPeople() > 0 && p != null && p.high() * 2L < c.minPeople()) return new Verdict(false, "its company has " + p.words() + " (" + p.source() + "), fewer than half the " + String.format("%,d", c.minPeople()) + " you decided", false, List.of());
        }
        String why = h == Held.ANOTHER ? anotherJobSaid(anotherJobThan(c, o)) : "";
        if (!abroad.isEmpty()) why = (why.isEmpty() ? "" : why + "; ") + Chrome.now().t("remote, but in {0}", or(abroad));
        return new Verdict(true, why, unknown || whereUnknown && !inPlace, mentioned != null ? mentioned : mentions(o.text(), keepOut));   // a near miss says why (0.8.5)
    }

    /** What a place of the cut is (0.8.5): a town, a state or province, or a country. */
    enum PlaceKind { TOWN, STATE, COUNTRY }

    /** A place of the cut as the library reads it: what it is, and the country it is in or is ("" when not known). */
    record Placed(PlaceKind kind, String country) { }

    /** The states and provinces the library knows by name beyond those of the United States and Canada: Australia's (not Victoria, a city too). */
    private static final Map<String, String> STATES_BY_NAME = Map.of("new south wales", "Australia", "queensland", "Australia", "western australia", "Australia",
            "south australia", "Australia", "tasmania", "Australia", "northern territory", "Australia", "australian capital territory", "Australia");

    /** The languages whose names of countries a person may write ("Deutschland", "España"): the program's. */
    private static final List<String> NAME_LANGUAGES = List.of("en", "de", "es", "fr", "it", "ja", "ko", "pt", "ru", "zh");

    /** Every name of a country the library reads, lower case, to its English name: in the program's languages, its codes, US, USA, UK. */
    private static final Map<String, String> COUNTRY_NAMES = countryNames();
    private static Map<String, String> countryNames() {
        Map<String, String> m = new HashMap<>();
        for (String iso : Locale.getISOCountries()) {
            Locale l = Locale.of("", iso);
            String en = l.getDisplayCountry(Locale.ENGLISH);
            for (String lang : NAME_LANGUAGES) m.putIfAbsent(l.getDisplayCountry(Locale.of(lang)).toLowerCase(Locale.ROOT), en);
            try { m.putIfAbsent(l.getISO3Country().toLowerCase(Locale.ROOT), en); } catch (Exception ignored) { }
        }
        for (Map.Entry<String, String> e : COUNTRY_SHORT.entrySet()) if (e.getKey().length() > 2) m.putIfAbsent(e.getKey(), e.getValue());
        m.put("us", "United States"); m.put("usa", "United States"); m.put("u.s.", "United States"); m.put("u.s.a.", "United States"); m.put("uk", "United Kingdom");
        return m;
    }

    /**
     * What a place of the cut is, without the model (0.8.5), among the cut's other places: a country by any of its names or codes; a
     * state or province by its name or its code ("Texas", "TX", "Ontario", "ON"); else a town. A two-letter code that is both a state's
     * and a country's ("CA", "DE", "IN") is the state beside that state's name or its country, and the country otherwise; Georgia is the
     * state beside the United States or another of its states.
     */
    static Placed placeOf(String place, List<String> others) {
        String p = place == null ? "" : place.strip(), low = p.toLowerCase(Locale.ROOT);
        if (p.isEmpty()) return new Placed(PlaceKind.TOWN, "");
        if (low.equals("us") || low.equals("uk")) return new Placed(PlaceKind.COUNTRY, COUNTRY_NAMES.get(low));
        for (String x : others)   // a code that is the initials of another place of the cut is that place's: "WA" beside "Western Australia"
            if (p.matches("[A-Z]{2,3}") && !x.strip().equals(p) && x.strip().contains(" ") && initialsOf(x.strip()).equals(p)) return placeOf(x.strip(), List.of());
        if (p.matches("[A-Z]{2}")) {
            String state = REGIONS_OF.get(p), country = CareerFind.countryOfCode(p);
            List<String> rest = others.stream().map(String::strip).filter(x -> !x.equals(p)).map(x -> x.toLowerCase(Locale.ROOT)).toList();
            boolean besideState = state != null && rest.stream().anyMatch(x -> p.equals(STATE_CODE.get(x)) || state.equals(COUNTRY_NAMES.get(x)));
            boolean besideCountry = !country.isEmpty() && rest.stream().anyMatch(x -> country.equals(COUNTRY_NAMES.get(x)));
            if (besideState || state != null && country.isEmpty()) return new Placed(PlaceKind.STATE, state);
            if (besideCountry || state == null && !country.isEmpty()) return new Placed(PlaceKind.COUNTRY, country);
            return new Placed(PlaceKind.STATE, "");   // "CA" alone: California or Canada, the library does not say which
        }
        if (low.equals("georgia") && others.stream().anyMatch(x -> !x.strip().equalsIgnoreCase("georgia") && "United States".equals(placeOf(x, List.of()).country())))
            return new Placed(PlaceKind.STATE, "United States");
        if (low.length() > 2 && REGIONS_OF.containsKey(low)) return new Placed(PlaceKind.STATE, REGIONS_OF.get(low));
        if (STATES_BY_NAME.containsKey(low)) return new Placed(PlaceKind.STATE, STATES_BY_NAME.get(low));
        String country = COUNTRY_NAMES.get(low);
        if (country != null) return new Placed(PlaceKind.COUNTRY, country);
        return new Placed(PlaceKind.TOWN, "");
    }

    /**
     * The states and countries of the cut that are only around a town in it (0.8.5): beside a town, in it as the town's look-up places it
     * (or not placed at all), and not named by the person apart from a town ("Austin, Texas" names Texas as Austin's state; "Austin or
     * anywhere in Texas" names it as a place). A code goes with its state's name. They stay in the places, so the searches and the
     * look-ups read them as before; the judge reads them as no place of their own.
     */
    static Cut withAround(LibraryStore store, Career.Seeker s, Cut c, Map<String, String> where) throws IOException {
        if (c.places().size() < 2) return c;
        StringBuilder said = new StringBuilder();
        for (JsonNode d : Career.wantsKept(store, s).path("dimensions"))
            if (d.path("state").asText("").equals("decided") && List.of("remote", "place").contains(d.path("dimension").asText(""))) said.append(d.path("want").asText("")).append(" \n ");
        List<String> around = around(c.places(), where, said.toString());
        if (around.isEmpty()) return c;
        List<String> named = around.stream().filter(x -> !x.matches("[A-Z]{2,3}")).toList();
        List<String> towns = c.places().stream().map(String::strip).filter(x -> placeOf(x, c.places()).kind() == PlaceKind.TOWN).toList();
        if (!named.isEmpty()) Career.log(store, s, and(named) + (named.size() == 1 ? " is" : " are") + " where " + and(towns) + (towns.size() == 1 ? " is" : " are")
                + ", not a place of " + (named.size() == 1 ? "its" : "their") + " own: an opening elsewhere there is a near miss. Decide the place as \"" + towns.get(0)
                + ", or anywhere in " + named.get(0) + "\" to count it all.");
        return c.aroundTowns(around);
    }

    /** As above, without the library: the places, where each town's look-up placed it ("" or none when it placed none), and the person's decided words. */
    static List<String> around(List<String> places, Map<String, String> where, String said) {
        List<String> towns = places.stream().map(String::strip).filter(x -> placeOf(x, places).kind() == PlaceKind.TOWN).toList();
        if (towns.isEmpty()) return List.of();
        List<String> out = new ArrayList<>();
        for (String p : places) {
            String x = p.strip();
            Placed k = placeOf(x, places);
            if (k.kind() == PlaceKind.TOWN) continue;
            String name = x.matches("[A-Z]{2,3}") ? places.stream().map(String::strip).filter(y -> y.contains(" ") && initialsOf(y).equals(x)).findFirst().orElse(REGION_NAMES.getOrDefault(x, x)) : x;   // a code reads as its state's name
            boolean inTown = towns.stream().map(t -> where.getOrDefault(t, "")).anyMatch(w -> w.isBlank() || has(w, name) || has(w, x) || !k.country().isEmpty() && has(w, k.country()));
            if (!inTown) continue;
            String apart = said;   // the person's words with every "town, state" and "town (state)" taken out
            for (String t : towns)
                apart = Pattern.compile("(?iu)(?<![\\p{L}])" + Pattern.quote(t) + "\\s*[,(]?\\s*(" + Pattern.quote(x) + "|" + Pattern.quote(name) + ")(?![\\p{L}])\\)?").matcher(apart).replaceAll(t);
            boolean own = x.matches("[A-Z]{2,3}") ? has(apart, name) || Pattern.compile("(?<![\\p{L}])" + x + "(?![\\p{L}])").matcher(apart).find() : has(apart, x);
            if (!own) out.add(x);
        }
        return out;
    }

    /** Each code of a state or province to its name, lower case: "TX" to "texas". */
    private static final Map<String, String> REGION_NAMES = regionNames();
    private static Map<String, String> regionNames() {
        Map<String, String> m = new HashMap<>();
        String all = "AL alabama,AK alaska,AZ arizona,AR arkansas,CA california,CO colorado,CT connecticut,DE delaware,DC district of columbia,FL florida,GA georgia,HI hawaii,"
                + "ID idaho,IL illinois,IN indiana,IA iowa,KS kansas,KY kentucky,LA louisiana,ME maine,MD maryland,MA massachusetts,MI michigan,MN minnesota,MS mississippi,"
                + "MO missouri,MT montana,NE nebraska,NV nevada,NH new hampshire,NJ new jersey,NM new mexico,NY new york,NC north carolina,ND north dakota,OH ohio,OK oklahoma,"
                + "OR oregon,PA pennsylvania,RI rhode island,SC south carolina,SD south dakota,TN tennessee,TX texas,UT utah,VT vermont,VA virginia,WA washington,WV west virginia,"
                + "WI wisconsin,WY wyoming,AB alberta,BC british columbia,MB manitoba,NB new brunswick,NL newfoundland and labrador,NS nova scotia,NT northwest territories,NU nunavut,"
                + "ON ontario,PE prince edward island,QC quebec,SK saskatchewan,YT yukon";
        for (String e : all.split(",")) m.put(e.substring(0, 2), e.substring(3));
        return m;
    }

    /** Each state's and province's name, lower case, to its code. */
    private static final Map<String, String> STATE_CODE = stateCodes();
    private static Map<String, String> stateCodes() { Map<String, String> m = new HashMap<>(); REGION_NAMES.forEach((code, name) -> m.put(name, code)); return m; }

    /** Titles told the same whatever their case, hyphens and spaces ("HR-Managerin", "HR Managerin"): the first of each (0.8.5). */
    static List<String> distinctTitles(List<String> titles) {
        List<String> out = new ArrayList<>(); Set<String> seen = new HashSet<>();
        for (String t : titles) if (seen.add(t.toLowerCase(Locale.ROOT).replaceAll("[\\s\\-‐‑–—_]+", " ").strip())) out.add(t);
        return out;
    }

    /**
     * What the library adds to a posting that says only "Remote" when where it hires is known (0.8.5): "Remote (hires in United States)".
     * It is the country the posting's own words name for its remote work, else the one nearly all its employer's other openings name.
     */
    static final Pattern HIRES_IN = Pattern.compile("\\(hires in ([^)]+)\\)$");

    /**
     * Whether remote work at this place is open from where the person wants to work remotely: no such place named, or the place names
     * one of them, or the library found where the employer hires and it is the country of one of them ("Texas" and "TX" are in the
     * United States).
     */
    static boolean remoteFrom(Cut c, String loc) {
        if (c.remoteWhere().isEmpty() || anywhere(c.remoteWhere()) || c.remoteWhere().stream().anyMatch(w -> has(loc, w)) || openAnywhere(loc)) return true;
        Matcher hi = HIRES_IN.matcher(loc);
        if (!hi.find()) return false;
        List<String> hires = List.of(hi.group(1).split(" or "));
        return c.remoteWhere().stream().map(CareerCut::countryOf).anyMatch(hires::contains);
    }

    /**
     * The share of an employer's openings that name a country which must name the same one for it to be where the employer hires, and how
     * many must name one (0.8.5): nine in ten, and five. Chosen on saved runs: at four in five, a graphic designer's seat at an employer
     * with 38 of 43 openings in the United States was a fit for a person who cannot take it; nine in ten scored as all did, and one opening
     * abroad does not make an employer that plainly hires in one country "not known".
     */
    static final double HIRES_SHARE = 0.9;
    static final int HIRES_MIN = 5;

    /** The states of the United States and the provinces and territories of Canada, by their codes and names: places name them without the country. */
    static final Map<String, String> REGIONS_OF = regionsOf();
    private static Map<String, String> regionsOf() {
        Map<String, String> m = new HashMap<>();
        String us = "AL Alabama,AK Alaska,AZ Arizona,AR Arkansas,CA California,CO Colorado,CT Connecticut,DE Delaware,DC District of Columbia,FL Florida,GA Georgia,HI Hawaii,"
                + "ID Idaho,IL Illinois,IN Indiana,IA Iowa,KS Kansas,KY Kentucky,LA Louisiana,ME Maine,MD Maryland,MA Massachusetts,MI Michigan,MN Minnesota,MS Mississippi,"
                + "MO Missouri,MT Montana,NE Nebraska,NV Nevada,NH New Hampshire,NJ New Jersey,NM New Mexico,NY New York,NC North Carolina,ND North Dakota,OH Ohio,OK Oklahoma,"
                + "OR Oregon,PA Pennsylvania,RI Rhode Island,SC South Carolina,SD South Dakota,TN Tennessee,TX Texas,UT Utah,VT Vermont,VA Virginia,WA Washington,WV West Virginia,"
                + "WI Wisconsin,WY Wyoming";
        String ca = "AB Alberta,BC British Columbia,MB Manitoba,NB New Brunswick,NL Newfoundland and Labrador,NS Nova Scotia,NT Northwest Territories,NU Nunavut,ON Ontario,"
                + "PE Prince Edward Island,QC Quebec,SK Saskatchewan,YT Yukon";
        for (String[] cc : new String[][]{{us, "United States"}, {ca, "Canada"}})
            for (String e : cc[0].split(",")) { String code = e.substring(0, 2), name = e.substring(3); m.put(code, cc[1]); if (!name.equals("Georgia")) m.put(name.toLowerCase(Locale.ROOT), cc[1]); }
        return m;
    }

    /**
     * The country a place names (0.8.5): by a state's or a province's code after a comma ("Austin, TX", "Toronto, ON") or its name
     * ("Utah"), by the country's name or its three-letter code, by "US", "U.S." or "UK"; "" when it names none. Georgia the state is
     * Georgia the country by name, so only its code counts.
     */
    static String countryOf(String place) {
        if (place == null || place.isBlank()) return "";
        Matcher code = Pattern.compile(",\\s*([A-Z]{2})\\b|^([A-Z]{2})-\\p{L}").matcher(place);   // "Austin, TX"; "WI-Wausau 2nd Avenue"
        while (code.find()) { String c = REGIONS_OF.get(code.group(1) != null ? code.group(1) : code.group(2)); if (c != null) return c; }
        if (Pattern.compile("(?i)\\bwashington,?\\s*d\\.?c\\.?(?![\\p{L}])").matcher(place).find()) return "United States";
        for (String w : place.split("\\s*[,;/()|–-]+\\s*")) { String c = REGIONS_OF.get(w.strip().toLowerCase(Locale.ROOT)); if (c != null && w.strip().length() > 2) return c; }
        String named = countryNamed(place);
        if (US_TERRITORIES.contains(named)) return "United States";
        if (!named.isEmpty()) return named;
        for (String w : titleTokens(place))
            if (w.length() == 3 && ISO3.contains(w.toUpperCase(Locale.ROOT))) { String c = CareerFind.countryOfCode(w.toUpperCase(Locale.ROOT)); if (!c.isEmpty()) return c; }
        if (US.matcher(place).find()) return "United States";
        if (UK.matcher(place).find()) return "United Kingdom";
        List<String> inside = countriesNamed(place);   // a state's name inside a longer place: "New York City"
        return inside.size() == 1 ? inside.get(0) : "";
    }
    /** The territories of the United States, which the platform lists as countries of their own: an opening there is in the United States. */
    static final Set<String> US_TERRITORIES = Set.of("Puerto Rico", "Guam", "U.S. Virgin Islands", "American Samoa", "Northern Mariana Islands");
    private static final Pattern US = Pattern.compile("(?<![\\p{L}])(US|U\\.S\\.?)(?![\\p{L}])"), UK = Pattern.compile("(?<![\\p{L}])UK(?![\\p{L}])");

    /**
     * Where an employer hires, from the places its openings name (0.8.5): the country at least nine in ten of those that name one name,
     * when at least {@value #HIRES_MIN} do; "" otherwise. Never the model's word.
     */
    static String hiresIn(List<String> places) {
        Map<String, Integer> n = new HashMap<>();
        int placed = 0;
        for (String p : places) { String c = countryOf(p); if (c.isEmpty()) continue; placed++; n.merge(c, 1, Integer::sum); }
        if (n.containsKey("Georgia") && n.containsKey("United States")) n.merge("United States", n.remove("Georgia"), Integer::sum);   // beside the United States, Georgia is the state
        if (placed < HIRES_MIN) return "";
        for (Map.Entry<String, Integer> e : n.entrySet()) if (e.getValue() >= HIRES_SHARE * placed) return e.getKey();
        return "";
    }

    /**
     * The countries a posting's own words name for its remote work (0.8.5): every country named in a sentence about remote work, or in
     * one about where the person in the job is to live or be based ("Applicants need to be based in the U.S.", "US-based"); a sentence
     * about where the employer's customers are says nothing of it.
     */
    static List<String> remoteCountriesIn(String text) {
        List<String> out = new ArrayList<>();
        if (text == null || text.isBlank()) return out;
        for (String sentence : text.split("(?<=[.!?])\\s+|\\n+")) {
            if (sentence.length() > 400) continue;
            Matcher based = BASED.matcher(sentence);
            while (based.find()) { String c = countryOf(based.group(1)); if (!c.isEmpty() && !out.contains(c)) out.add(c); }
            if (!REMOTE_SENTENCE.matcher(sentence).find() && !(WHERE_SENTENCE.matcher(sentence).find() && WHO.matcher(sentence).find())) continue;
            for (String c : countriesNamed(sentence)) if (!out.contains(c)) out.add(c);
        }
        return out;
    }
    private static final Pattern REMOTE_SENTENCE = Pattern.compile("(?i)\\b(remote|remotely|work from home|telecommut\\w*)\\b"),
            WHERE_SENTENCE = Pattern.compile("(?i)\\b(reside|residing|resident|located in|based in|based out of|live in|living in)\\b"),
            WHO = Pattern.compile("(?i)\\b(you|your|candidates?|applicants?|employees?|this role|the role|this position|the position|this job|must|work location)\\b"),
            BASED = Pattern.compile("([\\p{L}.]+)-based\\b");

    /**
     * Every country a text names, by its English name, "US", "U.S.", "USA" or "UK", or by the name of one of its states or provinces
     * ("New Mexico" is the United States, never Mexico); a name inside a longer one named ("Guinea" in "Papua New Guinea") is not
     * another, and Georgia is the state when the text names the United States or another of its states.
     */
    static List<String> countriesNamed(String text) {
        List<String> found = new ArrayList<>();
        for (Map.Entry<String, String> r : REGIONS_OF.entrySet())
            if (r.getKey().length() > 2 && has(text, r.getKey())) {
                text = Pattern.compile("(?i)(?<![\\p{L}])" + Pattern.quote(r.getKey()) + "(?![\\p{L}])").matcher(text).replaceAll(" ");
                if (!found.contains(r.getValue())) found.add(r.getValue());
            }
        for (String code : Locale.getISOCountries()) {
            String name = Locale.of("", code).getDisplayCountry(Locale.ENGLISH);
            if (name.length() > 3 && has(text, name)) found.add(name);
        }
        if ((US.matcher(text).find() || Pattern.compile("(?<![\\p{L}])USA(?![\\p{L}])").matcher(text).find()) && !found.contains("United States")) found.add("United States");
        if (UK.matcher(text).find() && !found.contains("United Kingdom")) found.add("United Kingdom");
        if (found.contains("Georgia") && found.contains("United States")) found.remove("Georgia");
        List<String> out = new ArrayList<>();
        for (String n : found) if (found.stream().noneMatch(m -> !m.equals(n) && m.contains(n))) out.add(n);
        return out;
    }

    /** A region a remote posting names: it names where the work is open from, without a country. */
    static final Pattern REGION = Pattern.compile("(?i)\\b(europe|european|emea|apac|asia|asia-pacific|africa|latam|latin america|south america|north america|americas|middle east|mena|oceania|nordics|dach|benelux|eu|uk&i)\\b");

    /**
     * Whether a remote place says nothing of the country it is open from: "Remote", "Remote - Delaware City, DE", not "Remote, Canada"
     * or "Remote - EMEA" (0.8.5). A town without its country does not say it: its posting may, so the readers read such a row.
     */
    static boolean remoteFromNowhere(String loc) {
        if (loc == null) return true;
        return countryNamed(loc).isEmpty() && !REGION.matcher(loc).find() && !countryCode(loc);
    }

    /** Whether a place names a country by its three-letter code ("USA", "AUS", "GBR"), as remote postings write them. */
    static boolean countryCode(String loc) {
        for (String w : titleTokens(loc)) if (w.length() == 3 && ISO3.contains(w.toUpperCase(Locale.ROOT))) return true;
        return false;
    }
    private static final Set<String> ISO3 = iso3();
    private static Set<String> iso3() { Set<String> out = new HashSet<>(); for (String code : Locale.getISOCountries()) { try { out.add(Locale.of("", code).getISO3Country()); } catch (Exception ignored) { } } return out; }

    /** What an opening's words mention of the things kept out, in its first 3,000 letters, where a company says what it is. */
    public static List<String> mentions(String text, List<String> keepOut) {
        List<String> out = new ArrayList<>();
        String head = text == null ? "" : text.length() > 3000 ? text.substring(0, 3000) : text;
        for (String k : keepOut) if (has(head, k)) out.add(k);
        return out;
    }

    /** Whether a place says only that the work is remote: "Remote", "Remote (flexible)", not "Remote, EMEA". */
    static boolean bareRemote(String loc) {
        String rest = CareerSources.REMOTE_WORDS.matcher((loc == null ? "" : loc).toLowerCase(Locale.ROOT)).replaceAll("");
        for (String r : CareerSources.REMOTE_RUNS) rest = rest.replace(r, "");
        rest = rest.replaceAll("\\b(first|friendly|flexible|option|ok|fully|100%)\\b", "").replaceAll("[^\\p{L}\\p{N}]+", "");   // any language's word for remote, and the words beside it that name no place
        return rest.isEmpty();
    }

    /** Levels, which postings write every way and which say nothing of the kind of work: they are no word a title must hold. */
    static final Set<String> LEVELS = Set.of("senior", "sr", "junior", "jr", "lead", "staff", "principal", "i", "ii", "iii", "iv", "v", "entry", "level", "mid");
    /** The small words of a title in the languages the library meets: "VP of Engineering", "Ingénieur de recherche", "Leiter der Abteilung". */
    static final Set<String> SMALL = Set.of("of", "the", "and", "for", "in", "at", "a", "an", "to", "on", "with", "de", "du", "des", "la", "le", "les", "et", "en", "y", "el",
            "los", "las", "und", "der", "die", "das", "für", "e", "do", "da", "di", "del", "della", "il", "lo", "&");

    /** A title's words, lower case: letters and digits, with + and # kept (C++, C#). */
    static List<String> titleTokens(String t) {
        List<String> out = new ArrayList<>();
        Matcher m = TOKEN.matcher(t == null ? "" : t.toLowerCase(Locale.ROOT));
        while (m.find()) out.add(m.group());
        return out;
    }
    private static final Pattern TOKEN = Pattern.compile("[\\p{L}\\p{N}+#]+");

    /** The words of a whole title that tell one kind of work from another: every word but a level and a small word. */
    static List<String> telling(String title) {
        List<String> out = new ArrayList<>();
        for (String w : titleTokens(title)) if (!LEVELS.contains(w) && !SMALL.contains(w)) out.add(w);
        return out;
    }

    /**
     * Whether a posting's title holds a wanted whole title (0.8.4): every word of it that tells one kind of work from another, in any
     * order, with other words between. "Senior Security Software Engineer" and "Engineer, Cloud Security" hold "Security Engineer";
     * "Registered Nurse - ICU" holds "Registered Nurse" and "Registered Dietitian" does not. A word is held as it is, with an ending
     * ("Engineering" for "Engineer", "Nurses" for "Nurse"), or at the end of a longer word ("Cybersecurity" for "Security"); a run of two
     * or more words may stand as their initials and initials as their words ("RN", "UX", "SRE", "VP" either way).
     */
    static boolean holdsTitle(String title, String wanted) { return holdsTitle(title, wanted, false); }

    /**
     * As above, for one of the other titles of the same work when {@code other} (0.8.4): two capitals stand for the whole of it only as
     * the title's first word ("AD, Brand Campaigns" for Art Director). "PE" after "Traffic Engineer" is a Professional Engineer, "PA" a
     * state and "ID" a requisition's id, not "Platform Engineer", "Platform Architect" or "Interaction Designer" (the saved runs of
     * 2026-11-27: five such postings, none of that work). A title the search looks for keeps every way it is held: "RN - ICU".
     */
    static boolean holdsTitle(String title, String wanted, boolean other) {
        List<String> need = telling(wanted), tw = titleTokens(title);
        if (need.isEmpty() || tw.isEmpty()) return false;
        if (heldAll(tw, need)) return true;
        List<String> caps = capitals(title), wantedCaps = capitals(wanted);   // initials are written in capitals: RN, UX, SRE; "Ad" in "Ad Creative" is a word
        for (int i = 0; i < need.size(); i++)   // a run of the wanted words written as its initials in the posting
            for (int j = i + 2; j <= need.size(); j++) {
                List<String> run = need.subList(i, j);
                List<String> rest = new ArrayList<>(need.subList(0, i)); rest.addAll(need.subList(j, need.size()));
                if (!heldAll(tw, rest)) continue;
                for (String x : caps) {
                    if (!initials(x, run)) continue;
                    if (other && rest.isEmpty() && run.size() == 2 && !x.equals(tw.get(0))) continue;   // two capitals for a whole other title only at the title's head
                    return true;
                }
            }
        List<String> spelled = new ArrayList<>();   // initials among the wanted words, spelled out by a run of the posting's words
        for (String w : need) {
            String run = w.length() >= 2 && w.length() <= 4 && wantedCaps.contains(w) ? runFor(title, w) : null;
            spelled.add(run != null ? run : w);
        }
        return !spelled.equals(need) && heldAll(tw, spelled.stream().filter(w -> !w.contains(" ")).toList());
    }

    /**
     * A wanted title whose words are held by the posting's title and its employer's name together, one at least by the title: a firm whose
     * name is the specialty drops it from its titles, so "SecOps Engineer" at a firm named for security holds "Security Engineer" (on the
     * saved runs of 2026-11-26 this kept ten security seats at one such firm and let in no opening of other work).
     */
    static boolean heldWithEmployer(String title, String company, String wanted) {
        List<String> need = telling(wanted), tw = titleTokens(title), cw = titleTokens(company);
        if (need.size() < 2) return false;
        boolean inTitle = false;
        for (String w : need) {
            if (heldWord(tw, w)) inTitle = true;
            else if (!heldWord(cw, w)) return false;
        }
        return inTitle;
    }

    /**
     * The posting's run of words whose initials are {@code ini}, joined by spaces, so that it counts as held; null when there is none.
     * The words of the run stand together, nothing but spaces or points between them ("R.N."), and none is a small word (0.8.5): "Data
     * and Insights" and "Architecture, Integration" do not spell AI, "Engineer / Technical Lead" ETL, "Radiochemistry/Nuclear" RN (the
     * saved runs of 2026-11-27: nine such postings, none of that work).
     */
    private static String runFor(String title, String ini) {
        List<String> tw = new ArrayList<>();
        List<Integer> start = new ArrayList<>(), end = new ArrayList<>();
        String low = title == null ? "" : title.toLowerCase(Locale.ROOT);
        Matcher m = TOKEN.matcher(low);
        while (m.find()) { tw.add(m.group()); start.add(m.start()); end.add(m.end()); }
        int n = ini.codePointCount(0, ini.length());
        for (int i = 0; i + n <= tw.size(); i++) {
            if (n < 2 || !initials(ini, tw.subList(i, i + n))) continue;
            boolean together = true;
            for (int k = i; k < i + n && together; k++) {
                if (SMALL.contains(tw.get(k))) together = false;
                if (k > i && !low.substring(end.get(k - 1), start.get(k)).replace(".", "").isBlank()) together = false;
            }
            if (together) return String.join(" ", tw.subList(i, i + n));
        }
        return null;
    }

    /** The marks that part a title: a comma, a colon, a bar, brackets, a dash with a space beside it ("Engineer, Cloud Platform", "RN - ICU"). */
    private static final Pattern PARTS = Pattern.compile("\\s*[,;:|()\\[\\]]\\s*|\\s+[-–—]+\\s*|[-–—]+\\s+");
    /** The small words that tie a seat to its area: "Director of Engineering", "Jefe de electricistas", "Leiter der IT". */
    static final Set<String> LINKING = Set.of("of", "de", "du", "des", "di", "del", "della", "der", "für");
    /** What joins two areas of one seat: "Payroll & Benefits Specialist", "Math/Science Teacher", "Forschung und Entwicklung". */
    private static final Pattern JOINED = Pattern.compile("(?iu)[&/+]|(?<![\\p{L}])(and|und|et|y|e)(?![\\p{L}])");

    /**
     * Why a posting's title that holds every word of a wanted title is another job (0.8.5), or "" when it is that job. Read from the
     * shape of the title alone, in its first part that holds a wanted word (the parts split at a comma, a colon, a bracket or a spaced
     * dash): "of" when the wanted words all stand after a linking word and the seat before it holds none of them ("Director of Data
     * Platform & Engineering" for Platform Engineer); "department" when a wanted word is held only with "ing" after it ("AI Engineering
     * roles", "Engineering Manager, DevOps" for DevOps Engineer); "between" when the wanted words stand in their order with a word of
     * another speciality between them ("Cloud Security Engineer" for Cloud Engineer; "Payroll & Benefits Specialist" holds Payroll
     * Specialist); "split" when the wanted words are not all in that part and it holds a word of its own ("Software Engineer, Fleet
     * Platform" for Platform Engineer; "Engineer, Cloud Platform" is a Cloud Platform Engineer). The wanted words in another order
     * are the same job, and so is a title that holds them only as initials ("Senior ML Engineer" for Machine Learning Engineer): it is
     * judged as before. {@code mine} are the person's own titles (the search titles and the other titles): a word between the wanted
     * words that one of them holds beside a wanted word names the person's work, not another ("Android Software Engineer" for Android
     * Engineer when one of their titles holds Software Engineer). A later part that holds every wanted word in order, and is that job
     * by itself, holds it whatever the first part says ("Staff SW Engineer - .NET AI Engineer" for AI Engineer).
     */
    static String anotherJob(String title, String wanted, List<String> mine) {
        String shape = shape(title, wanted, mine);
        if (shape.isEmpty() || title == null) return shape;
        List<String> need = telling(wanted);
        boolean first = true;
        for (String p : PARTS.split(title)) {
            if (titleTokens(p).isEmpty()) continue;
            if (first) { first = false; continue; }
            List<Integer> at = positions(titleTokens(p), need);
            boolean inOrder = !at.contains(-1);
            for (int i = 1; i < at.size() && inOrder; i++) if (at.get(i) < at.get(i - 1)) inOrder = false;
            if (inOrder && shape(p, wanted, mine).isEmpty()) return "";
        }
        return shape;
    }

    /** Where each wanted word stands among a title's words, the first place not taken by another; -1 when it is not there. */
    private static List<Integer> positions(List<String> words, List<String> need) {
        List<Integer> pos = new ArrayList<>();
        for (String w : need) {
            int at = -1;
            for (int i = 0; i < words.size(); i++) if (!pos.contains(i) && heldWord(List.of(words.get(i)), w)) { at = i; break; }
            pos.add(at);
        }
        return pos;
    }

    /** The shape that makes a title another job than a wanted title, read from its first part that holds a wanted word (anotherJob). */
    static String shape(String title, String wanted, List<String> mine) {
        List<String> need = telling(wanted);
        if (need.isEmpty() || title == null) return "";
        List<String> all = titleTokens(title);
        if (!heldAll(all, need)) return "";   // held through initials or the employer's name: as before
        for (String w : need) {   // held only as the work's department: Engineering for Engineer
            List<String> by = all.stream().filter(x -> heldWord(List.of(x), w)).toList();
            if (!by.isEmpty() && by.stream().allMatch(x -> x.equals(w + "ing"))) return "department";
        }
        String main = null;
        for (String p : PARTS.split(title)) if (titleTokens(p).stream().anyMatch(x -> need.stream().anyMatch(w -> heldWord(List.of(x), w)))) { main = p; break; }
        if (main == null) return "";
        List<String> mt = new ArrayList<>();
        List<Integer> start = new ArrayList<>(), end = new ArrayList<>();
        String low = main.toLowerCase(Locale.ROOT);
        Matcher m = TOKEN.matcher(low);
        while (m.find()) { mt.add(m.group()); start.add(m.start()); end.add(m.end()); }
        if (titleTokens(wanted).stream().noneMatch(LINKING::contains)) {   // the seat before "of": Director of ..., Head of ...
            int k = -1;
            for (int i = 0; i < mt.size(); i++) if (LINKING.contains(mt.get(i))) { k = i; break; }
            if (k > 0) {
                List<String> seat = mt.subList(0, k), area = mt.subList(k + 1, mt.size());
                if (seat.stream().anyMatch(x -> !LEVELS.contains(x) && !SMALL.contains(x)) && need.stream().allMatch(w -> heldWord(area, w)) && need.stream().noneMatch(w -> heldWord(seat, w))) return "of";
            }
        }
        if (!need.stream().allMatch(w -> heldWord(mt, w)))   // the wanted words across parts: the part with its own word is another title
            return mt.stream().anyMatch(x -> !LEVELS.contains(x) && !SMALL.contains(x) && need.stream().noneMatch(w -> heldWord(List.of(x), w))) ? "split" : "";
        List<Integer> pos = positions(mt, need);
        for (int i = 1; i < pos.size(); i++) {
            int a = pos.get(i - 1), b = pos.get(i);
            if (b < a) return "";   // another order: the same job
            String before = need.get(i - 1), after = need.get(i);
            boolean other = false;
            for (int j = a + 1; j < b; j++) {
                String x = mt.get(j);
                if (LEVELS.contains(x) || SMALL.contains(x) || pos.contains(j)) continue;
                boolean theirs = mine.stream().map(CareerCut::titleTokens).anyMatch(t -> heldWord(t, x) && (heldWord(t, before) || heldWord(t, after)));   // a word of the person's own titles
                if (!theirs) other = true;
            }
            if (other && !JOINED.matcher(low.substring(end.get(a), start.get(b))).find()) return "between";
        }
        return "";
    }

    /** Whether a wanted title is held with the help of the employer's name: a word of it is in the name and not in the title (0.8.4). */
    static boolean byEmployerName(String title, String company, String wanted) {
        return heldWithEmployer(title, company, wanted) && !heldAll(titleTokens(title), telling(wanted));
    }

    /** The words of a title written in capitals, two letters or more (RN, UX, SRE, AI), lower case. */
    private static List<String> capitals(String title) {
        List<String> out = new ArrayList<>();
        Matcher m = TOKEN.matcher(title == null ? "" : title);
        while (m.find()) { String w = m.group(); if (w.codePointCount(0, w.length()) >= 2 && w.equals(w.toUpperCase(Locale.ROOT)) && !w.equals(w.toLowerCase(Locale.ROOT))) out.add(w.toLowerCase(Locale.ROOT)); }
        return out;
    }

    /** Whether {@code x} is the initials of {@code words}: each letter the first of its word, or an x for a word that begins ex, as UX is User eXperience. */
    private static boolean initials(String x, List<String> words) {
        if (x.codePointCount(0, x.length()) != words.size()) return false;
        int[] cps = x.codePoints().toArray();
        for (int k = 0; k < cps.length; k++) {
            String w = words.get(k);
            if (w.codePointAt(0) != cps[k] && !(cps[k] == 'x' && w.startsWith("ex"))) return false;
        }
        return true;
    }

    private static boolean heldAll(List<String> tw, List<String> need) {
        for (String w : need) if (!heldWord(tw, w)) return false;
        return true;
    }

    private static boolean heldWord(List<String> tw, String w) {
        boolean ideographic = w.codePoints().anyMatch(cp -> Character.isIdeographic(cp) || Character.UnicodeScript.of(cp) == Character.UnicodeScript.HIRAGANA || Character.UnicodeScript.of(cp) == Character.UnicodeScript.KATAKANA || Character.UnicodeScript.of(cp) == Character.UnicodeScript.HANGUL);
        for (String x : tw) {
            if (x.equals(w)) return true;
            if (ideographic && x.contains(w)) return true;   // a script with no spaces between its words: the word inside the run
            if (w.length() >= 3 && x.startsWith(w) && x.length() - w.length() <= 3) return true;   // an ending: Engineering, Nurses, Designers
            if (w.length() >= 4 && x.length() > w.length() && x.endsWith(w)) return true;   // the end of a longer word: Cybersecurity
        }
        return false;
    }

    /**
     * How an opening's title is held by the cut's whole titles: by one the search looks for, only by one of the other titles of the same
     * work, only by the words of an other title in a title that is another job (a near miss), or by none.
     */
    enum Held { SEARCHED, OTHER, ANOTHER, NONE }

    /**
     * How the roles of an opening's title that no word kept out cuts are held by the cut's whole titles (0.8.4). A title the search looks
     * for is the person's own word for the role; the other titles of the same work are the model's guess at it, and the page lists what
     * passes only by one of them as a group of its own, after the openings that fit. A title that has the words of an other title and is
     * another job than it (anotherJob) is a near miss, never in that group (0.8.5); it still passes, so an employer found by it is found.
     * A title the search looks for keeps every title that holds its words.
     */
    static Held held(Cut c, Opening o) {
        List<String> roles = openRoles(c, o);
        for (String t : roles) for (String w : c.searchTitles()) if (holdsTitle(t, w) || heldWithEmployer(t, o.company(), w)) return Held.SEARCHED;
        for (String t : roles) for (String w : c.alsoTitles()) if ((holdsTitle(t, w, true) && anotherJob(t, w, c.wholeTitles()).isEmpty()) || byEmployerName(t, o.company(), w)) return Held.OTHER;
        return anotherJobThan(c, o).isEmpty() ? Held.NONE : Held.ANOTHER;
    }

    /** The other title of the same work whose words an opening's title holds while it is another job, for the reason given; "" when none. */
    static String anotherJobThan(Cut c, Opening o) {
        for (String t : openRoles(c, o)) for (String w : c.alsoTitles()) if (holdsTitle(t, w, true) && !anotherJob(t, w, c.wholeTitles()).isEmpty()) return w;
        return "";
    }

    /** The reason a near miss gives when its title has the words of an other title of the same work and is another job. */
    static String anotherJobSaid(String than) { return "its title has the words of " + than + ", but it is another job"; }

    /** Whether an opening passes only by one of the other titles of the same work, not by a title the search looks for. */
    public static boolean byOtherTitleOnly(Cut c, Opening o) { return !c.wholeTitles().isEmpty() && held(c, o) == Held.OTHER; }

    /**
     * The roles an opening's title names that no word the cut keeps out cuts (0.8.4). A Hacker News "Who is hiring" post writes the roles
     * it hires for in one line, "Software Engineer & Data Scientist", "AI tech leads, Software and Platform engineers": each is a title of
     * its own, so the post passes on a role that fits and never on words taken from two of them. A list in brackets names kinds of the
     * role before it and stays with it, unless that role is a general word (0.8.5, {@link #roles}). Any other title is one role.
     */
    static List<String> openRoles(Cut c, Opening o) {
        List<String> out = new ArrayList<>();
        for (String t : roles(o)) if (c.titlesNot().stream().noneMatch(w -> keeps(c, t, w))) out.add(t);
        if (out.isEmpty()) { String rest = withoutAlternatives(c, o.title()); if (rest != null) out.add(rest); }
        return out;
    }

    /*
     * A title open to the person's role and to another one they keep out, named as its alternative (0.8.5): "RN or LPN", "LPN/RN",
     * "Home Health Nurse- LPN/ RN" for a registered nurse who keeps LPN out. Such a seat is shared: the role in it passes (openRoles), and
     * the page lists it as a near miss (tier), never a fit and never dropped. A kept-out word that is part of the role itself ("Certified
     * Registered Nurse Anesthetist" when Anesthetist is kept out) or a stage of a career ("Intern/Co-op", "Junior/Mid") is not an
     * alternative, and keeps the title out as before.
     */

    /**
     * The part of a title that is the person's role when the title names it beside a kept-out role as its alternative ("RN or LPN" is
     * "RN"; "Licensed Practical Nurse (LPN) or Registered Nurse (RN)" is "Registered Nurse (RN)"); null when no kept-out role is named
     * so, or what is left still has a kept-out word.
     */
    static String withoutAlternatives(Cut c, String title) {
        if (title == null || c.wholeTitles().isEmpty()) return null;
        List<String> roleWords = c.titlesNot().stream().filter(w -> !STAGES.matcher(w).matches() && !LEVELS.contains(w.toLowerCase(Locale.ROOT))).toList();
        if (roleWords.isEmpty()) return null;
        String t = title;   // a kept-out role written as the alternative of a word: "RN/LPN", "LPN or RN", "(LPN) or"
        boolean took = false;
        for (String w : roleWords) {
            Pattern alt = Pattern.compile("(?i)(\\s*(/|\\bor\\b)\\s*\\(?" + Pattern.quote(w) + "\\)?(?![\\p{L}\\p{N}])|(?<![\\p{L}\\p{N}])\\(?" + Pattern.quote(w) + "\\)?\\s*(/|\\bor\\b)\\s*)");
            Matcher m = alt.matcher(t);
            if (m.find()) { t = m.replaceAll(" "); took = true; }
        }
        final String rest = t;
        if (took && c.titlesNot().stream().noneMatch(w -> keeps(c, rest, w))) return rest.replaceAll("\\s+", " ").strip();
        String[] parts = title.split("(?i)\\s*/\\s*|\\s+or\\s+");   // or whole roles as alternatives
        if (parts.length < 2) return null;
        boolean otherRole = false;
        String mine = null;
        for (String part : parts) {
            boolean kept = c.titlesNot().stream().anyMatch(w -> keeps(c, part, w));
            if (kept) { if (roleWords.stream().anyMatch(w -> keeps(c, part, w))) otherRole = true; }
            else if (mine == null && c.wholeTitles().stream().anyMatch(x -> holdsTitle(part, x))) mine = part.strip();
        }
        return otherRole ? mine : null;
    }

    /** Kept-out words that name a stage of a career, not another role: never an alternative to one's own. */
    private static final Pattern STAGES = Pattern.compile("(?i)(intern|internship|trainee|apprentice|student|graduate|new grad|co-?op)");

    /**
     * The roles a post in a hiring thread lists in its line (0.8.4; 0.8.5: a slash with spaces too, and a bracketed list after a general
     * word): "Software Engineer & Data Scientist" is two; "Software Engineers (SRE, ML, backend)" is "SRE Software Engineers", "ML Software
     * Engineers" and "backend Software Engineers"; "Multiple Roles (Security, Networking)" is "Security" and "Networking". A slash inside a
     * word stays ("AI/ML Engineer"), and so does a bracket after a role of its own ("AI Engineer (Agentic / GenAI)"). Any other title is one.
     */
    static List<String> roles(Opening o) {
        String t = o.title() == null ? "" : o.title();
        if (o.source() == null || !o.source().startsWith("hn:")) return List.of(t);
        List<String> out = new ArrayList<>();
        for (String part : split(t, ROLE_BREAK)) out.addAll(kinds(part));
        return out.size() > 1 ? out : List.of(t);
    }
    private static final List<String> ROLE_BREAK = List.of(", ", "; ", " & ", " + ", " and ", " / ");
    /** Where the items of a bracketed list part: the breaks between roles, and a slash. */
    private static final List<String> ITEM_BREAK = List.of(", ", "; ", " & ", " + ", " and ", " / ", "/");

    /** A text cut at the breaks given that stand outside brackets, each part stripped, the empty ones dropped. */
    private static List<String> split(String t, List<String> breaks) {
        List<String> out = new ArrayList<>();
        StringBuilder part = new StringBuilder();
        int depth = 0;
        for (int i = 0; i < t.length(); i++) {
            char ch = t.charAt(i);
            if (ch == '(' || ch == '[') depth++;
            if (ch == ')' || ch == ']') depth = Math.max(0, depth - 1);
            int cut = 0;
            if (depth == 0) for (String b : breaks) if (t.regionMatches(true, i, b, 0, b.length())) { cut = b.length(); break; }
            if (cut > 0) { if (!part.toString().isBlank()) out.add(part.toString().strip()); part.setLength(0); i += cut - 1; continue; }
            part.append(ch);
        }
        if (!part.toString().isBlank()) out.add(part.toString().strip());
        return out;
    }

    /**
     * The roles one part of a post's line names (0.8.5): a general word with a bracketed list after it is a role for each item, the item with
     * the general word, or alone when the word names no work ("Multiple Roles"); any other part is one role.
     */
    private static List<String> kinds(String part) {
        Matcher m = BRACKETED.matcher(part);
        if (!m.matches()) return List.of(part);
        String head = m.group(1).strip();
        List<String> items = split(m.group(2), ITEM_BREAK);
        if (items.size() < 2 || !GENERAL_ROLE.matcher(head).matches()) return List.of(part);
        String work = NO_WORK.matcher(head).replaceAll("").replaceAll("\\s+", " ").strip();
        List<String> out = new ArrayList<>();
        for (String item : items) out.add(work.isEmpty() ? item : item + " " + work);
        return out;
    }
    /** A part that ends in a bracketed list: the words before it and the list. */
    private static final Pattern BRACKETED = Pattern.compile("(?s)(.+?)\\s*[(\\[](.+)[)\\]]\\s*");
    /** A general word for roles: a role in the plural ("Software Engineers"), or roles, positions or openings ("Multiple Roles", "Engineering roles"). */
    private static final Pattern GENERAL_ROLE = Pattern.compile("(?iu)(?:[\\p{L}\\p{N}+#.'-]+\\s+){0,4}(engineers|developers|scientists|designers|analysts|architects|specialists|researchers|roles|positions|openings|jobs|hires)");
    /** The words of a general word that name no work: "Multiple Roles" names none, "Engineering roles" names engineering. */
    private static final Pattern NO_WORK = Pattern.compile("(?iu)\\b(multiple|various|several|many|open|all|new|our|roles|positions|openings|jobs|hires)\\b");

    /**
     * What a post in a hiring thread that lists several roles is shown as (0.8.5): the post with the role that passes the title rule a
     * posting's title gets (the post's employer, no place) as its title; a role the search looks for before an other title of the same work,
     * and that before one that is another job. The post as it is when it lists one role or none of them passes: it is then set aside by
     * its title, as before.
     */
    static Opening asRole(Cut c, Opening o, List<String> keepOut) {
        List<String> rs = roles(o);
        if (rs.size() < 2) return o;
        Opening best = null;
        int bestAt = Integer.MAX_VALUE;
        for (String r : rs) {
            Opening one = CareerSources.opening(o.company(), r, "", false, "about:" + r, "", "", "", "", "", "");
            if (!judge(c, one, keepOut, List.of()).passes()) continue;
            int at = c.wholeTitles().isEmpty() ? 0 : held(c, one).ordinal();
            if (at < bestAt) { best = o.withTitle(r); bestAt = at; }
        }
        return best == null ? o : best;
    }

    /**
     * The page's group of a passing opening (0.8.4): 0 the openings that fit (a title the search looks for, or the person's own words, and
     * the place), 1 those that pass only by one of the other titles of the same work, in the place, 2 the near misses, 3 the rest.
     */
    public static int group(Cut c, Opening o) {
        int tier = tier(c, o);
        return tier == 0 ? (byOtherTitleOnly(c, o) ? 1 : 0) : tier + 1;
    }

    /**
     * The short forms job titles write for the words they carry, as titles write them in English: "Sr." for Senior, "Mgr" for Manager. A
     * word kept out meets its short form ("Senior" kept out, "Sr. DevOps Engineer" stays out). The short forms with one reading only:
     * "Tech" is technology as often as technician, so it is not here.
     */
    static final Map<String, String> SHORT = Map.ofEntries(Map.entry("sr", "senior"), Map.entry("jr", "junior"), Map.entry("mgr", "manager"), Map.entry("dir", "director"),
            Map.entry("asst", "assistant"), Map.entry("assoc", "associate"), Map.entry("admin", "administrator"), Map.entry("coord", "coordinator"), Map.entry("exec", "executive"),
            Map.entry("supv", "supervisor"), Map.entry("mktg", "marketing"), Map.entry("mgmt", "management"), Map.entry("comms", "communications"));

    /** Whether a title has a word kept out, as it is or in its short form. */
    static boolean keptIn(String title, String word) {
        if (has(title, word)) return true;
        String w = word == null ? "" : word.strip().toLowerCase(Locale.ROOT);
        for (Map.Entry<String, String> e : SHORT.entrySet()) if (e.getValue().equals(w) && has(title, e.getKey())) return true;
        return false;
    }

    /**
     * As {@link #keptIn}, and in another of its forms ({@link #inAnyForm}): for the person's own words, what they keep out and a filter
     * they set themselves (0.8.5). A word the model keeps out matches as it is and in its short form: one it took out of a phrase of
     * theirs ("Service" from "uniformed services") would keep out "Corporate Services" in the plural, and "Sales" "Point of Sale".
     */
    static boolean keptInAnyForm(String title, String word) { return keptIn(title, word) || inAnyForm(title, word); }

    /** Whether a title has a word the cut keeps out: in its other forms too when the cut is the person's own (0.8.5). */
    static boolean keeps(Cut c, String title, String word) { return c.by().equals("you") ? keptInAnyForm(title, word) : keptIn(title, word); }

    /**
     * Whether a title holds a kept-out word or phrase in another of its forms (0.8.5): word for word, each the plural or the possessive of
     * the other, with only spaces or a hyphen between the words ("nights" kept out keeps out "RN - Night", "night shifts" keeps out "Night
     * Shift RN", "LPN" keeps out "LPNs"). The search's English way with words (LibrarianIndex.forms) is not used here: it keeps "nights"
     * apart from "night", and joins words a title tells apart ("Staffing" and "Staff", "Recruiting" and "Recruiter").
     */
    static boolean inAnyForm(String title, String kept) {
        if (title == null || kept == null) return false;
        List<String> k = new ArrayList<>();
        for (Matcher m = FORM_WORD.matcher(kept); m.find(); ) k.add(form(m.group()));
        if (k.isEmpty()) return false;
        List<String> t = new ArrayList<>();
        List<Integer> start = new ArrayList<>(), end = new ArrayList<>();
        for (Matcher m = FORM_WORD.matcher(title); m.find(); ) { t.add(form(m.group())); start.add(m.start()); end.add(m.end()); }
        for (int i = 0; i + k.size() <= t.size(); i++) {
            boolean all = true;
            for (int j = 0; j < k.size() && all; j++)
                all = t.get(i + j).equals(k.get(j)) && (j == 0 || title.substring(end.get(i + j - 1), start.get(i + j)).matches("[\\s-]+"));
            if (all) return true;
        }
        return false;
    }
    /** A word as a title writes it, with a possessive ending kept on it: "Night's", "Nurses". */
    private static final Pattern FORM_WORD = Pattern.compile("[\\p{L}\\p{N}]+(?:['’]s(?![\\p{L}\\p{N}]))?");

    /**
     * A word's one form (0.8.5): lower case, without the possessive, and without the plural (-ies is -y; a last s goes, but not from -ss,
     * -us, or -es after a vowel) when what is left has four letters at least, so "News" stays apart from "New" and "Gas" whole; a word in
     * capitals with a small s is the word in capitals ("RNs" is "RN").
     */
    static String form(String word) {
        String w = word.replaceAll("['’]s$", "");
        int n = w.length();
        if (n >= 3 && w.charAt(n - 1) == 's' && w.substring(0, n - 1).chars().allMatch(Character::isUpperCase)) return w.substring(0, n - 1).toLowerCase(Locale.ROOT);
        String l = w.toLowerCase(Locale.ROOT), s = l;
        n = l.length();
        if (n >= 4 && l.endsWith("s") && !l.endsWith("ss") && !l.endsWith("us")) {
            if (l.endsWith("ies") && "ae".indexOf(l.charAt(n - 4)) < 0) s = l.substring(0, n - 3) + "y";
            else if (!(l.endsWith("es") && "iaoe".indexOf(l.charAt(n - 3)) >= 0)) s = l.substring(0, n - 1);
        }
        return s.length() >= 4 ? s : l;
    }

    /** Whether {@code text} has {@code phrase} as words: "VP" in "VP, Engineering", not in "MVP"; case aside. */
    static boolean has(String text, String phrase) {
        if (text == null || phrase == null || phrase.isBlank()) return false;
        return PATTERNS.computeIfAbsent(phrase.strip().toLowerCase(Locale.ROOT), p -> Pattern.compile("(?<![\\p{L}\\p{N}])" + Pattern.quote(p) + "(?![\\p{L}\\p{N}])", Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE))
                .matcher(text).find();
    }
    private static final Map<String, Pattern> PATTERNS = new ConcurrentHashMap<>();
    /** Rank words that name no area, which every function has: a VP of anything. */
    static final Pattern GENERIC = Pattern.compile("(?i)(vp|svp|evp|vice president|senior vice president|executive vice president|director|head of|head|lead|manager|principal|staff|senior|gm|general manager)");

    /** Words of a role that sits beside an executive rather than holds the power: a field CTO, the office of the CEO, an associate, a deputy. */
    static final Pattern BESIDE = Pattern.compile("(?i)\\b(field|account|office of|office|associate|analyst|assistant|deputy|coach|chief of staff|advis[eo]r to)\\b");

    /**
     * How near an opening comes to what the person wants, for the order only, never shown: the companies they named and kept first, then
     * the titles and places their guesses lean to, then the fresher; something kept out that the opening mentions sends it down.
     */
    static int rank(Cut c, Opening o, Verdict v, Set<String> named, Set<String> kept, LocalDate today) { return rank(c, o, v, named, kept, today, null); }

    static int rank(Cut c, Opening o, Verdict v, Set<String> named, Set<String> kept, LocalDate today, Company company) { return rank(c, o, v, named, kept, today, company, Set.of()); }

    /**
     * As above; {@code field} is the employers in the field the person decided, by the library's research or read as worth approaching:
     * a tie-break only, after everything that says how well the opening fits (0.8.5). The research names who works in the field near the
     * place, not who hires for the role, and its +3 put a research institute's 25 openings and data-centre operators' first among a
     * security engineer's fits (80 such openings shown on the saved runs of 2026-11-26/27: 0 yes, 1 near). Employers the person named
     * or kept stay first.
     */
    static int rank(Cut c, Opening o, Verdict v, Set<String> named, Set<String> kept, LocalDate today, Company company, Set<String> field) {
        return 2 * fit(c, o, v, named, kept, today, company) + (field.contains(CareerSearch.key(o.company())) ? 1 : 0);
    }

    /** How well an opening fits, for the order: what the person named and kept, the guesses, what it mentions, its kind of seat, its age. */
    private static int fit(Cut c, Opening o, Verdict v, Set<String> named, Set<String> kept, LocalDate today, Company company) {
        int r = 0;
        if (company != null && company.people() != null && c.maxPeople() > 0 && company.people().high() > c.maxPeople()) r -= 3;   // may be over the size decided: after those within it
        String k = CareerSearch.key(o.company());
        if (named.contains(k)) r += 4;
        if (kept.contains(k)) r += 3;
        r += 2 * (int) Math.min(3, c.preferTitles().stream().filter(w -> has(o.title(), w)).count());
        if (c.preferPlaces().stream().anyMatch(p -> has(o.location(), p))) r += 1;
        if (!v.mentions().isEmpty()) r -= 5;
        if (BESIDE.matcher(o.title()).find()) r -= 4;   // a role beside an executive, without the power: read after the executives
        if (byOtherTitleOnly(c, o)) r -= 2;   // only by the model's guess at another title of the same work: after the person's own titles (0.8.4)
        if (!o.posted().isBlank()) {
            try {
                long age = today.toEpochDay() - LocalDate.parse(o.posted()).toEpochDay();
                if (age <= 30) r += 1; else if (age > 60) r -= 1;
            } catch (Exception ignored) { }
        } else if (!o.postedNote().isBlank()) r -= 1;
        return r;
    }

    /** The passing openings in order: nearest first, then the newest; ties by title. */
    /**
     * How closely an opening matches the role and the place, as the person decided them or, until they decide, as the library guesses them:
     * 0 when both match, 1 when one of the two does, 2 when neither. A side nothing is known about counts as matched. For the page's tiers only;
     * it never drops an opening.
     */
    public static int tier(Cut c, Opening o) {
        List<String> titleWords = new ArrayList<>(c.titles()); titleWords.addAll(c.titlesAlso()); titleWords.addAll(c.preferTitles());
        List<String> placeWords = new ArrayList<>(c.ownPlaces()); placeWords.addAll(c.nearby());
        for (String p : c.preferPlaces()) if (c.around().stream().noneMatch(a -> a.equalsIgnoreCase(p))) placeWords.add(p);   // a state or country around the town is no fit, preferred or not
        List<String> whole = c.wholeTitles();   // the role as whole titles (0.8.4): held as the judge holds them, a guessed word beside them
        Held h = whole.isEmpty() ? Held.NONE : held(c, o);   // another job with an other title's words: never the title side of a fit (0.8.5)
        boolean title = !whole.isEmpty() ? h != Held.ANOTHER && ((h != Held.NONE && withoutAlternatives(c, o.title()) == null) || c.preferTitles().stream().anyMatch(w -> has(o.title(), w)))
                : titleWords.isEmpty() || titleWords.stream().anyMatch(w -> has(o.title(), w));
        boolean remoteOk = (o.remote() || CareerSources.remote(o.location())) && (c.remote().equals("fine") || c.remote().equals("only"))
                && remoteFrom(c, o.location()) && abroad(o.location(), c.remoteHome()).isEmpty();   // "Remote" alone, from where it does not say: a near miss; and remote in another country, for a person whose remote work is taken to be in their own (0.8.5)
        boolean place = (placeWords.isEmpty() && c.remote().isEmpty()) || placeWords.stream().anyMatch(p -> namesTown(c, o.location(), p)) || remoteOk;
        return (title ? 0 : 1) + (place ? 0 : 1);
    }

    /**
     * Whether an opening's place names a place of the cut (0.8.5): its words, as before; for a town whose name another country's town
     * shares and which the person's words or answer placed, not when the place names another country only ("Valencia, Venezuela" for the
     * person whose Valencia is Spain's is the other town). A town placed in neither country goes by its name alone.
     */
    static boolean namesTown(Cut c, String loc, String place) {
        if (!has(loc, place)) return false;
        TownAt t = c.townsAt().get(place);
        if (t == null || t.other().isEmpty() || t.country().isEmpty()) return true;
        return abroad(loc, t.country()).isEmpty();
    }

    static List<Opening> ordered(List<Opening> passing, Map<String, Integer> rank) {
        List<Opening> xs = new ArrayList<>(passing);
        xs.sort(Comparator.<Opening>comparingInt(o -> -rank.getOrDefault(o.id(), 0)).thenComparing(Opening::posted, Comparator.reverseOrder()).thenComparing(Opening::title));
        return xs;
    }

    /** The openings the library reads first: in order, at most {@code perCompany} from one company before a further one from any. */
    static List<Opening> readingOrder(List<Opening> ordered, int n, int perCompany) {
        List<Opening> first = new ArrayList<>(), rest = new ArrayList<>();
        Map<String, Integer> per = new HashMap<>();
        for (Opening o : ordered) {
            int k = per.merge(CareerSearch.key(o.company()), 1, Integer::sum);
            (k <= perCompany ? first : rest).add(o);
        }
        first.addAll(rest);
        return first.subList(0, Math.min(n, first.size()));
    }

    /** The cut in a sentence's parts, for the log and the page. */
    public static String summary(Cut c) {
        List<String> parts = new ArrayList<>();
        if (!c.wholeTitles().isEmpty()) {   // the role as whole titles (0.8.4): what passes, said as the judge reads it
            List<String> others = c.alsoTitles().stream().filter(t -> c.searchTitles().stream().noneMatch(x -> x.equalsIgnoreCase(t))).toList();   // a title searched for is said once (0.8.5)
            parts.add("titles that hold every word of " + or(c.searchTitles().isEmpty() ? c.alsoTitles() : c.searchTitles())
                    + (c.searchTitles().isEmpty() || others.isEmpty() ? "" : ", or of " + or(others))
                    + ", in any order" + levelAside(c) + (c.titlesAlso().isEmpty() ? "" : ", and with " + or(shortForms(c.titlesAlso()))));
        } else if (!c.titles().isEmpty()) {
            List<String> ranks = new ArrayList<>(), roles = new ArrayList<>();
            for (String w : shortForms(c.titles())) (GENERIC.matcher(w).matches() && !c.areas().isEmpty() ? ranks : roles).add(w);
            String t = roles.isEmpty() ? "" : "titles with " + or(roles);
            if (!ranks.isEmpty()) t += (t.isEmpty() ? "titles with " : ", or ") + or(ranks) + " of " + or(c.areas());
            parts.add(t + (c.titlesAlso().isEmpty() ? "" : (ranks.isEmpty() ? " and with " : ", and with ") + or(shortForms(c.titlesAlso()))));
        }
        else if (!c.titlesAlso().isEmpty()) parts.add("titles with " + or(c.titlesAlso()));
        if (!c.titlesNot().isEmpty()) parts.add("titles without " + or(c.titlesNot()));
        if (!c.places().isEmpty()) parts.add("in " + or(c.places().stream().map(p -> shown(c, p)).toList()) + (c.nearby().isEmpty() ? "" : ", or one of " + c.nearby().size() + " towns within " + c.nearKm() + " km"));
        else if (!c.guessedPlace().isEmpty()) parts.add("every place, " + c.guessedPlace() + " and the towns near it first, as no place is decided");
        switch (c.remote()) {
            case "only" -> parts.add("remote only" + (!c.remoteHome().isEmpty() ? ", in " + c.remoteHome() + " (remote in another country is a near miss)"
                    : c.remoteWhere().isEmpty() || anywhere(c.remoteWhere()) ? ", wherever the posting says it is open" : ", open to people in " + or(remoteSaid(c.remoteWhere()))));
            case "fine" -> parts.add("remote counts" + (!c.remoteHome().isEmpty() ? " when in " + c.remoteHome() + " (remote in another country is a near miss)"
                    : c.remoteWhere().isEmpty() || anywhere(c.remoteWhere()) ? " wherever the posting says it is open" : " when open to people in " + or(remoteSaid(c.remoteWhere()))));
            case "no" -> parts.add("not remote");
            default -> { }
        }
        if (c.maxPeople() > 0) parts.add("at companies of up to " + String.format("%,d", c.maxPeople()) + " people, where the library knows the size");
        if (c.minPeople() > 0) parts.add("at companies of at least " + String.format("%,d", c.minPeople()) + " people, where the library knows the size");
        if (parts.isEmpty()) parts.add("every opening passes, since nothing about titles or places is decided yet");
        if (!c.preferTitles().isEmpty() || !c.preferPlaces().isEmpty())
            parts.add("first in the order: " + Career.and(new ArrayList<>(List.of(c.preferTitles().isEmpty() ? "" : "titles with " + or(c.preferTitles()), c.preferPlaces().isEmpty() ? "" : "places in " + or(c.preferPlaces())).stream().filter(x -> !x.isEmpty()).toList())));
        return String.join("; ", parts);
    }

    /**
     * Where remote work counts, as the sentence says it (0.8.5): the countries named, without their codes ("Lyon, France, FR, FRA" is
     * France: "remote only, based in Lyon, France, FR or FRA" was said of remote work); the words as they are when none names a country.
     */
    static List<String> remoteSaid(List<String> where) {
        List<String> countries = new ArrayList<>();
        for (String w : where) {
            String n = countryNamed(w), code = codeCountry(w);
            String country = !n.isEmpty() ? n : code;
            if (!country.isEmpty() && countries.stream().noneMatch(x -> x.equalsIgnoreCase(country))) countries.add(country);
        }
        return countries.isEmpty() ? where : countries;
    }

    /** The country a code of two or three capitals stands for ("FR", "FRA", "UK"); "" for any other word. */
    static String codeCountry(String w) {
        String x = w == null ? "" : w.strip();
        if (!x.matches("[A-Z]{2,3}")) return "";
        String s = COUNTRY_SHORT.get(x.toLowerCase(Locale.ROOT));
        if (s != null) return s;
        for (String code : Locale.getISOCountries()) {
            Locale l = Locale.of("", code);
            try { if (code.equals(x) || l.getISO3Country().equals(x)) return l.getDisplayCountry(Locale.ENGLISH); } catch (RuntimeException ignored) { }
        }
        return "";
    }

    /**
     * The summary's clause on levels: a level a title may add and still pass, one the cut does not keep out (0.8.5). "a level such as Senior
     * aside" beside "titles without … Senior" said two things at once; with every such level kept out, nothing is said.
     */
    static String levelAside(Cut c) {
        for (String l : List.of("Senior", "Junior", "Staff", "Lead"))
            if (c.titlesNot().stream().noneMatch(k -> k.equalsIgnoreCase(l) || SHORT.getOrDefault(k.toLowerCase(Locale.ROOT), "").equals(l.toLowerCase(Locale.ROOT)))) return ", a level such as " + l + " aside";
        return "";
    }

    /** The words as the person reads them: a long form whose abbreviation is also there is left out of the sentence. */
    static List<String> shortForms(List<String> xs) {
        List<String> out = new ArrayList<>();
        for (String x : xs) { boolean isLong = LONG.entrySet().stream().anyMatch(e -> e.getValue().equalsIgnoreCase(x) && xs.stream().anyMatch(y -> y.equalsIgnoreCase(e.getKey()))); if (!isLong) out.add(x); }
        return out;
    }

    static String and(List<String> xs) {
        if (xs.size() <= 1) return xs.isEmpty() ? "" : xs.get(0);
        return String.join(", ", xs.subList(0, xs.size() - 1)) + " and " + xs.get(xs.size() - 1);
    }

    static String or(List<String> xs) {
        if (xs.size() <= 1) return xs.isEmpty() ? "" : xs.get(0);
        return String.join(", ", xs.subList(0, xs.size() - 1)) + " or " + xs.get(xs.size() - 1);
    }

    private static List<String> list(JsonNode a) { List<String> out = new ArrayList<>(); for (JsonNode x : a) if (!x.asText("").isBlank()) out.add(x.asText().strip()); return out; }

    /** The model's words, kept as words: at most {@code max}, none blank, none twice, none longer than a short phrase. */
    private static List<String> words(JsonNode a, int max) {
        Map<String, String> out = new LinkedHashMap<>();
        if (a.isArray()) for (JsonNode x : a) { String w = x.asText("").strip(); if (!w.isEmpty() && w.length() <= 40 && out.size() < max) out.putIfAbsent(w.toLowerCase(Locale.ROOT), w); }
        return new ArrayList<>(out.values());
    }

    private static List<String> field(Map<String, String> f, String key, List<String> was) {
        if (!f.containsKey(key)) return was;
        List<String> out = new ArrayList<>();
        for (String w : f.get(key).split("[,\\n]")) if (!w.isBlank() && !out.contains(w.strip())) out.add(w.strip());
        return out;
    }

    private static int count(Map<String, String> f, String key, int was) {
        if (!f.containsKey(key)) return was;
        String v = f.get(key).replaceAll("[^0-9]", "");
        return v.isEmpty() ? 0 : Integer.parseInt(v.length() > 7 ? v.substring(0, 7) : v);
    }

    private static void put(ObjectNode o, String k, List<String> xs) { ArrayNode a = o.putArray(k); for (String x : xs) a.add(x); }
}
