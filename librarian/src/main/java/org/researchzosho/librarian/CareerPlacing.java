package org.researchzosho.librarian;

import org.researchzosho.files.JsonFiles;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.researchzosho.librarian.CareerCut.Candidate;
import org.researchzosho.librarian.CareerCut.Cut;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Predicate;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Where a remote opening's place is, when its place names a town and no country (0.8.5): placed once, when the opening is read, and kept on
 * it as {@code country} with {@code country_by}, so the judging reads a country ("Paris" is in France) instead of words that name none. A
 * remote-only person in France had seven fitting openings in "Paris" set aside as remote from a place they did not name, and a person in
 * Ohio had "Remote Cluj-Napoca" among the fits. In this order: the opening's own words for its remote work; the places the library has
 * placed already (the person's towns and the towns near them, in the career cache); then one look-up of the town on Wikidata, the one the
 * person's own towns get, kept for good. At most {@value #LOOKUPS_MOST} look-ups when openings are saved; a town over that, or one Wikidata
 * gives two countries for with nothing to settle it, stays unplaced and is judged as before. An opening read before this has no country
 * kept: it is placed when its employer's openings are saved again, at the next search or the night's watch.
 */
final class CareerPlacing {
    private CareerPlacing() { }

    private static final ObjectMapper M = new ObjectMapper();

    /** How many towns one saving of the openings may look up: the towns of a search's remote openings, measured on saved runs (0.8.5). */
    static final int LOOKUPS_MOST = 30;

    /** The words of a place that are no town: remote and its kind. */
    private static final Pattern NOT_TOWN = Pattern.compile("(?iu)\\b(remote|remotely|fully|hybrid|on-?site|office|work from home|wfh|flexible|anywhere)\\b");

    /** Each kept remote opening whose place names no country, placed where it can be; how many towns were looked up. */
    static int place(LibraryStore store, Career.Seeker s, Map<String, ObjectNode> all, int most) {
        Map<String, String> known = known(store, s);
        Map<String, String> hires = CareerFind.hiresIn(all.values());
        Predicate<String> wanted;   // the openings whose title passes are placed first: the look-ups go where a country decides something
        try { Cut cut = CareerCut.kept(store, s); wanted = cut == null ? t -> true : CareerFind.titleOk(cut, CareerSearch.keepOut(store, s)); } catch (IOException | RuntimeException e) { wanted = t -> true; }
        List<ObjectNode> order = new ArrayList<>(all.values());
        Predicate<String> first = wanted;
        order.sort(Comparator.comparing((ObjectNode o) -> first.test(o.path("title").asText("")) ? 0 : 1));
        int asked = 0;
        for (ObjectNode o : order) {
            String loc = o.path("location").asText("");
            boolean remote = o.path("remote").asBoolean(false) || CareerSources.remote(loc);
            boolean thread = o.path("source").asText("").startsWith("hn:");   // a comment's first line, not a board's place
            if (!remote || thread || !o.path("gone").asText("").isEmpty() || CareerCut.bareRemote(loc) || !CareerCut.namesNoCountry(loc) || CareerCut.openAnywhere(loc)) { o.remove("country"); o.remove("country_by"); continue; }
            List<String> own = new ArrayList<>();
            for (JsonNode c : o.path("remote_countries")) own.add(c.asText());
            if (own.size() == 1) { o.put("country", own.get(0)).put("country_by", "its words"); continue; }
            String listed = o.path("listed").asText(""), hint = hires.getOrDefault(CareerSearch.key(listed.isEmpty() ? o.path("company").asText("") : listed), "");
            Placed p = null;
            for (String town : towns(loc)) {
                String k = known.get(town.toLowerCase(Locale.ROOT));
                if (k != null) { p = new Placed(k, "the library's places"); break; }
                Kept kept = kept(store, town);
                if (kept == null && asked < most) { asked++; kept = lookUp(store, town); }
                if (kept == null) continue;
                String c = country(kept.candidates(), town, hint);
                if (!c.isEmpty()) { p = new Placed(c, c.equals(hint) && ambiguous(kept.candidates(), town) ? "its employer's openings" : "Wikidata"); break; }
            }
            if (p == null) { o.remove("country"); o.remove("country_by"); }
            else o.put("country", p.country()).put("country_by", p.by());
        }
        return asked;
    }

    record Placed(String country, String by) { }
    record Kept(List<Candidate> candidates) { }

    /** The towns a place names, in its order: its parts without the words of remote work; a code of two or three capitals is none. */
    static List<String> towns(String loc) {
        List<String> out = new ArrayList<>();
        for (String part : loc.split("\\s*[,;/()|:+]\\s*|\\s+[–-]\\s+")) {
            String t = AREA.matcher(NOT_TOWN.matcher(part).replaceAll(" ").replaceAll("\\s+", " ").strip()).replaceAll("").strip();
            if (t.length() < 3 || !TOWN.matcher(t).matches() || NO_PLACE.matcher(t).find() || out.stream().anyMatch(x -> x.equalsIgnoreCase(t))) continue;
            out.add(t);
        }
        return out;
    }

    /** A town's name as places write it: capitalised words, four at most, no digits ("Cluj-Napoca", "São Paulo", "St. Louis"). */
    private static final Pattern TOWN = Pattern.compile("\\p{Lu}[\\p{L}'’.]*(?:[ -][\\p{L}'’.]+){0,3}");
    /** The words of a place's part that name no town: "Multiple Locations", "Distributed", "Full Time". */
    private static final Pattern NO_PLACE = Pattern.compile("(?iu)\\b(locations?|multiple|various|distributed|time|full|part|position|job|jobs|headquarters|hq|campus|based|team|contract)\\b");
    /** The area around a town, which a look-up of settlements does not find: "Boston Area", "San Francisco Bay Area". */
    private static final Pattern AREA = Pattern.compile("(?iu)\\s+(bay area|area|metro area|metropolitan area|metro|region)$");

    /**
     * The towns the library has placed already, lower case, to their country: each kept look-up's town and the towns near it; none of a
     * look-up that found another country's town of the name and nothing to settle which (0.8.5): its town and its towns are a guess.
     */
    static Map<String, String> known(LibraryStore store, Career.Seeker s) {
        Map<String, String> out = new HashMap<>();
        Path dir = store.root().resolve("catalog").resolve("career-cache");
        if (!Files.isDirectory(dir)) return out;
        try (Stream<Path> fs = Files.list(dir)) {
            for (Path f : fs.filter(p -> p.getFileName().toString().startsWith("near3-")).toList()) {
                try {
                    JsonNode j = JsonFiles.read(M, f);
                    String c = countryAt(j.path("where").asText(""));
                    if (c.isEmpty() || CareerCut.unsettled(j)) continue;
                    out.putIfAbsent(j.path("city").asText("").toLowerCase(Locale.ROOT), c);
                    for (JsonNode t : j.path("towns")) out.putIfAbsent(t.asText("").toLowerCase(Locale.ROOT), c);
                } catch (IOException | RuntimeException unreadable) { /* the next */ }
            }
        } catch (IOException e) { return out; }
        return out;
    }

    /** The country of a look-up's "where" ("United States, Ohio, …, United States"): its last part that names one. */
    static String countryAt(String where) {
        String[] parts = where == null ? new String[0] : where.split("[,;]");
        for (int i = parts.length - 1; i >= 0; i--) { String x = CareerCut.countryNamed(parts[i].strip()); if (!x.isEmpty()) return x; }
        return "";
    }

    static Path file(LibraryStore store, String town) {
        return store.root().resolve("catalog").resolve("career-cache").resolve("place1-" + CareerSources.id(town.toLowerCase(Locale.ROOT)) + ".json");
    }

    /** A town's look-up as the library kept it, whatever its age (a town does not move); null when it was never looked up. */
    static Kept kept(LibraryStore store, String town) {
        Path f = file(store, town);
        if (!Files.isRegularFile(f)) return null;
        try {
            List<Candidate> cs = new ArrayList<>();
            for (JsonNode c : JsonFiles.read(M, f).path("candidates")) cs.add(new Candidate(c.path("item").asText(""), c.path("label").asText(""), c.path("people").asDouble(0), c.path("within").asText("")));
            return new Kept(cs);
        } catch (IOException | RuntimeException e) { return null; }
    }

    /** The town looked up on Wikidata, at the library's pace, and kept; null when Wikidata did not answer (asked again at a later saving). */
    static Kept lookUp(LibraryStore store, String town) {
        List<Candidate> cs;
        try { cs = CareerCut.SETTLEMENTS.apply(town); } catch (RuntimeException e) { cs = null; }
        if (cs == null) return null;
        try {
            Files.createDirectories(file(store, town).getParent());
            ObjectNode o = M.createObjectNode().put("town", town).put("at", LocalDate.now().toString());
            ArrayNode a = o.putArray("candidates");
            for (Candidate c : cs) a.addObject().put("item", c.item()).put("label", c.label()).put("people", c.people()).put("within", c.within());
            JsonFiles.write(M.writerWithDefaultPrettyPrinter(), file(store, town), o);
        } catch (IOException kept) { /* used now, asked again later */ }
        return new Kept(cs);
    }

    /**
     * The settlements of the very name, as Wikidata labels a city ("Madrid city", "City of Valencia" too), of at least
     * {@value CareerCut#NEAR_MIN_PEOPLE} people, most people first. A name's other matches are no town of a posting: Wikidata's search
     * for "Madrid" also gives a Madrid of 17,000 people in the Philippines, and for "Kosovo" or "England" a hamlet abroad.
     */
    private static List<Candidate> named(List<Candidate> cs, String town) {
        List<Candidate> out = new ArrayList<>();
        for (Candidate c : cs) {
            String l = c.label() == null ? "" : c.label().strip();
            boolean very = CareerCut.sameName(l, town) || CareerCut.sameName(l, town + " city") || CareerCut.sameName(l, "City of " + town);
            if (very && c.people() >= CareerCut.NEAR_MIN_PEOPLE) out.add(c);
        }
        out.sort(Comparator.comparingDouble((Candidate c) -> -c.people()));
        return out;
    }

    /** The country a settlement lies in: the last of what it lies within that names one. */
    static String countryOf(Candidate c) { return countryAt(c.within()); }

    /**
     * Whether a town's name is two countries' (the rule the person's own towns get, {@link CareerCut#namesake}): another settlement of the
     * name in another country with at least a third of the people of the most populous. Valencia is Venezuela's and Spain's; Paris is
     * France's, the one in Texas having a hundredth of its people.
     */
    static boolean ambiguous(List<Candidate> cs, String town) {
        List<Candidate> n = named(cs, town);
        if (n.isEmpty()) return false;
        String top = countryOf(n.get(0));
        for (Candidate c : n) if (!countryOf(c).equals(top) && c.people() * 3 >= n.get(0).people()) return true;
        return false;
    }

    /** The town's country: its most populous settlement's, or, when the name is two countries', the one where its employer hires if that is one of them; "" otherwise. */
    static String country(List<Candidate> cs, String town, String hint) {
        List<Candidate> n = named(cs, town);
        if (n.isEmpty()) return "";
        if (!ambiguous(cs, town)) return countryOf(n.get(0));
        for (Candidate c : n) if (!hint.isEmpty() && countryOf(c).equals(hint)) return hint;
        return "";
    }

    /** Placed openings are judged by their country: what the view adds to a place that names a town and no country, "Paris (France)". */
    static String withCountry(String loc, String country) { return country == null || country.isBlank() ? loc : loc.strip() + " (" + country + ")"; }
}
