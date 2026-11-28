package org.researchzosho.librarian;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.researchzosho.librarian.CareerCut.Cut;
import org.researchzosho.librarian.CareerSources.Opening;

import java.nio.file.Path;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/** What a person rules out, judged on the employer by what it says of itself; and the cut's smaller holes of 2026-11-27. */
class CareerKindTest {

    static final ObjectMapper M = new ObjectMapper();
    static final List<String> asked = new ArrayList<>();
    static String cutAnswer = "{}";

    /** The model: what each keep-out is, and what each employer's words make it, read from the words it is given. */
    static final class StandIn implements Researcher.Drive {
        @Override public ObjectNode chat(ArrayNode m, ArrayNode t, int x, String y) { throw new UnsupportedOperationException(); }
        @Override public int contextWindow() { return 32_000; }
        @Override public String classify(ArrayNode m, int max) {
            String p = m.get(0).path("content").asText();
            asked.add(p);
            if (p.startsWith("Turn what a person wants")) return cutAnswer;
            if (p.startsWith("A person looking for a job keeps these things out")) return "{\"defence\": \"employer\", \"Harrowgate SA\": \"company\", \"night shifts\": \"work\"}";
            if (p.startsWith("A person looking for a job rules out some kinds of employer")) {
                String words = p.substring(p.indexOf("THE EMPLOYER:"));
                if (words.contains("Defense Information Systems Agency")) return "{\"does\": \"IT consulting supporting the Defense Information Systems Agency\", \"defence\": \"yes\"}";
                if (words.contains("accounting software")) return "{\"does\": \"accounting software for small businesses\", \"defence\": \"no\"}";
                if (words.contains("industry: Defence electronics")) return "{\"does\": \"defence electronics\", \"defence\": \"yes\"}";
                return "{\"does\": \"\", \"defence\": \"no\"}";   // a model that guesses: nothing to read is never a kind
            }
            return "{}";
        }
    }

    @BeforeEach void standIn() { Career.DRIVE = StandIn::new; CareerCut.NEAR = (city, within, km) -> new CareerCut.Towns("", List.of()); asked.clear(); }
    @AfterEach void back() { Career.DRIVE = Explain::drive; CareerCut.NEAR = CareerCut::nearFromWikidata; }

    static ObjectNode opening(String id, String company, String title, String location, boolean remote) {
        return M.createObjectNode().put("id", id).put("company", company).put("title", title).put("location", location).put("remote", remote).put("url", "https://example.org/jobs/" + id)
                .put("posted", "2026-11-20").put("source", "greenhouse").put("listed", company).put("first_seen", "2026-11-27").put("last_seen", "2026-11-27");
    }

    static Cut security() {
        return new Cut(List.of("Engineer"), List.of(), List.of(), List.of(), List.of(), "only", List.of("US", "USA", "United States"), List.of(), List.of(), 0, 0, "library", "2026-11-27", "",
                List.of(), 0, List.of("Security Engineer"), List.of());
    }

    @Test void aKindOfEmployerRuledOutIsJudgedOnWhatTheEmployerSaysOfItself(@TempDir Path tmp) throws Exception {
        // a security seeker who ruled out defence was shown a defence contractor's openings; the keep-out was a word matched to titles (0.8.5)
        LibraryStore store = new LibraryStore(tmp.resolve("lib")); store.init();
        Career.Seeker s = Career.provide(store, "I am a security engineer.", "Jane Doe", false).seeker();
        for (String k : List.of("defence", "Harrowgate SA", "night shifts")) CareerSearch.addKeepOut(store, s, k, "");
        Map<String, ObjectNode> all = new LinkedHashMap<>();
        all.put("h1", opening("h1", "Horizon Industries", "Cybersecurity Engineer (Splunk)", "Remote, United States", true));
        all.put("h2", opening("h2", "Horizon Industries", "Security Engineer", "Remote, United States", true));
        all.put("a1", opening("a1", "Acme Books", "Security Engineer", "Remote, United States", true));
        all.put("m1", opening("m1", "Mystery Co", "Security Engineer", "Remote, USA", true));
        all.put("b1", opening("b1", "Bolt Systems", "Security Engineer", "Remote, USA", true));   // no posting text: its register's industry line says what it does
        CareerFind.saveCompanies(store, s, new ArrayList<>(List.of(M.createObjectNode().put("name", "Bolt Systems").put("by", "library").put("from", "sources").put("industry", "Defence electronics"))));
        CareerFind.saveOpenings(store, s, all, CareerFind.mentionsBasis(List.of()));
        Map<String, String> texts = new LinkedHashMap<>();
        texts.put("h1", "Who we are: Horizon is a dynamic IT consulting firm. We are seeking an engineer supporting the Defense Information Systems Agency (DISA).");
        texts.put("a1", "About us: Acme Books makes accounting software for small businesses. You will secure our cloud.");
        CareerFind.saveTexts(store, s, texts);
        CareerCut.save(store, s, security());
        assertEquals(List.of(), CareerKind.kinds(store, s), "not read yet: nothing is kept out for its kind");
        assertEquals(List.of("defence"), CareerKind.readKeepOuts(store, s), "the model reads what each keep-out is, once");
        CareerFind.View v = CareerFind.view(store, s);
        assertEquals(4, CareerKind.tell(store, s, v, List.of("defence"), CareerFind.openings(store, s), CareerFind.texts(store, s), null, () -> false), "one request per employer, not per opening");
        v = CareerFind.view(store, s);
        assertEquals(List.of("a1", "m1"), v.passing().stream().map(r -> r.opening().id()).sorted().toList());
        CareerFind.Row out = v.aside().stream().filter(r -> r.opening().id().equals("h2")).findFirst().orElseThrow();
        assertEquals("its employer is of a kind you rule out (defence): IT consulting supporting the Defense Information Systems Agency", out.verdict().why());
        assertEquals(List.of("Mystery Co"), CareerKind.notKnown(store, s, v, List.of("defence")), "its postings say nothing: not known, shown");
        assertTrue(v.aside().stream().anyMatch(r -> r.opening().id().equals("b1")), "a register's industry line says it");
        assertTrue(CareerKind.said(store, s, v).startsWith("3 openings at 2 employers of a kind you rule out (defence) were kept out: Bolt Systems and Horizon Industries. To see one's openings, keep it in your list of employers. "
                + "The library does not know what one employer shown does (Mystery Co), so it could not tell whether it is of a kind you rule out."), CareerKind.said(store, s, v));
        String page = CareerOpeningsPage.body(store, s, true);
        assertTrue(page.contains("3 openings at employers of a kind you rule out (defence) are kept out: Bolt Systems and Horizon Industries."), page);
        assertTrue(page.contains("The library does not know what these employers do, so it could not tell whether they are of a kind you rule out (defence): Mystery Co."), page);
        int before = asked.size();
        assertEquals(0, CareerKind.tell(store, s, CareerFind.view(store, s), List.of("defence"), CareerFind.openings(store, s), CareerFind.texts(store, s), null, () -> false), "kept for the library: not asked again");
        assertEquals(before, asked.size());
        CareerFind.companyState(store, s, "Horizon Industries", "kept");   // the person's word wins: keeping an employer undoes its kind
        assertEquals(4, CareerFind.view(store, s).passing().size(), "Horizon's two back, Bolt's still out");
    }

    @Test void anEmployersOwnWordsAreWhereItSaysWhoItIsAndWhomItWorksFor() {
        String t = "Senior Engineer. Location: Remote. You will build tooling for the team and review code every day for many weeks. ".repeat(4)
                + "About Istari Istari Digital builds the connective tissue for defense acquisition. Our platform connects primes and government program offices. "
                + "You will work with DoD stakeholders. We are an equal opportunity employer regardless of veteran status or gender identity.";
        String w = CareerKind.ownWords("Istari Digital", List.of(t));
        assertTrue(w.contains("About Istari Istari Digital builds the connective tissue for defense acquisition"), w);
        assertTrue(w.contains("You will work with DoD stakeholders."), w);
        assertFalse(w.contains("veteran status"), "the equal-opportunity ending says nothing of the employer");
        assertEquals("", CareerKind.ownWords("Mystery Co", List.of("", " ")));
        assertEquals("defence", CareerKind.word("Not defence"));
    }

    @Test void aKeptOutWordMeetsItsShortForm() {
        // seeker 43 kept out Senior and "Sr. Machine Learning Engineer" passed (0.8.5)
        Cut c = new Cut(List.of("Engineer"), List.of(), List.of("Senior", "Manager"), List.of(), List.of(), "", List.of(), List.of(), List.of(), 0, 0, "library", "2026-11-27", "",
                List.of(), 0, List.of("Machine Learning Engineer"), List.of());
        for (String t : List.of("Sr. Machine Learning Engineer", "Sr Machine Learning Engineer", "Machine Learning Engineering Mgr"))
            assertFalse(CareerCut.judge(c, CareerCutTest.titled(t), List.of()).passes(), t);
        assertTrue(CareerCut.judge(c, CareerCutTest.titled("Machine Learning Engineer, Speech"), List.of()).passes(), "Speech is no short form of Senior");
    }

    @Test void aRemotePostingThatNamesNoCountryIsANearMissNeverAFitNorDropped() {
        // seeker 43 wants remote from Australia and was shown "Remote" postings of no country among the fits; John Snow Labs' row "Delaware
        // City, DE", remote, lost the read that would have named its country (0.8.5)
        Cut c = new Cut(List.of("Engineer"), List.of(), List.of(), List.of(), List.of(), "only", List.of("Australia", "AU", "AUS"), List.of(), List.of(), 0, 0, "library", "2026-11-27", "",
                List.of(), 0, List.of("Machine Learning Engineer"), List.of());
        Opening bare = CareerSources.opening("Co", "Machine Learning Engineer", "Remote", true, "https://co.example/1", "", "", "t", "", "", "");
        Opening town = CareerSources.opening("Co", "Machine Learning Engineer", "Delaware City, DE", true, "https://co.example/2", "", "", "t", "", "", "");
        Opening here = CareerSources.opening("Co", "Machine Learning Engineer", "Remote, Australia", true, "https://co.example/3", "", "", "t", "", "", "");
        Opening elsewhere = CareerSources.opening("Co", "Machine Learning Engineer", "Remote - EMEA", true, "https://co.example/5", "", "", "t", "", "", "");
        Opening canada = CareerSources.opening("Co", "Machine Learning Engineer", "Remote, Canada", true, "https://co.example/6", "", "", "t", "", "", "");
        assertTrue(CareerCut.judge(c, bare, List.of()).passes()); assertEquals(1, CareerCut.tier(c, bare), "from where it does not say: a near miss");
        assertFalse(CareerCut.judge(c, town, List.of()).passes(), "a town without its country is judged as before, once its posting is read or not");
        assertEquals(0, CareerCut.tier(c, here));
        for (Opening o : List.of(elsewhere, canada)) assertFalse(CareerCut.judge(c, o, List.of()).passes(), o.location());
        assertTrue(CareerSources.wanting(CareerFind.wanted(c, List.of()), () -> CareerSources.worthReading("Machine Learning Engineer", "Delaware City, DE", true, List.of())),
                "the readers read such a row: its posting may name the country");
        assertFalse(CareerSources.wanting(CareerFind.wanted(c, List.of()), () -> CareerSources.worthReading("Machine Learning Engineer", "Toronto, Canada", true, List.of())));
    }

    @Test void aBareRemotePostingTakesTheCountryItsEmployerHiresIn() {
        // "Remote" alone nearly always means remote within the employer's own country: a fit for a person there, a near miss elsewhere;
        // the country is told by the posting's own words, else by the employer's other openings, never by the model (0.8.5)
        assertEquals("United States", CareerCut.countryOf("Austin, TX")); assertEquals("United States", CareerCut.countryOf("Salt Lake City, Utah"));
        assertEquals("Canada", CareerCut.countryOf("Toronto, ON")); assertEquals("United Kingdom", CareerCut.countryOf("London, UK"));
        assertEquals("Germany", CareerCut.countryOf("Berlin, Germany")); assertEquals("United States", CareerCut.countryOf("Remote (U.S.)"));
        assertEquals("", CareerCut.countryOf("Remote - EMEA")); assertEquals("", CareerCut.countryOf("Remote"));
        assertEquals("United States", CareerCut.hiresIn(List.of("Remote", "Austin, TX", "New York, NY", "Salt Lake City, Utah", "Remote", "Denver, CO", "Ohio")));
        assertEquals("", CareerCut.hiresIn(List.of("Remote", "Austin, TX", "New York, NY", "Salt Lake City, Utah", "Denver, CO", "Ohio", "Toronto, ON")), "five of six is not nine in ten");
        assertEquals("United States", CareerCut.hiresIn(List.of("Remote", "Austin, TX", "New York, NY", "Salt Lake City, Utah", "Denver, CO", "Ohio", "Boston, MA", "Miami, FL",
                "Seattle, WA", "Utah", "Toronto, ON")), "nine of ten: one opening abroad does not hide where it hires");
        assertEquals("", CareerCut.hiresIn(List.of("Remote", "Austin, TX", "Denver, CO", "Ohio", "Utah")), "four places say too little");
        assertEquals(List.of("United States", "Canada"), CareerCut.remoteCountriesIn("Our hiring range is $150,000 for most US-based locations, and $195,000 CAD in most Canada-based locations."));
        assertEquals(List.of("India"), CareerCut.remoteCountriesIn("Note: We are currently only able to hire candidates residing in India for this fully remote position."));
        assertEquals(List.of("United States"), CareerCut.remoteCountriesIn("This role is remote. You must live in New Mexico."), "a state's name is its country's");
        assertEquals(List.of("United States"), CareerCut.remoteCountriesIn("Work location: Remote within US, with offices in Cambridge, MA."));
        assertEquals(List.of(), CareerCut.remoteCountriesIn("More than 70% of our paying customers are based in the US."), "where its customers are is not where it hires");
        Map<String, ObjectNode> all = new LinkedHashMap<>();
        Map<String, String> texts = new LinkedHashMap<>();
        String[][] rows = {{"a1", "Acme", "Remote", ""}, {"a2", "Acme", "Austin, TX", ""}, {"a3", "Acme", "New York, NY", ""}, {"a4", "Acme", "Salt Lake City, Utah", ""},
                {"a5", "Acme", "Denver, CO", ""}, {"a6", "Acme", "Ohio", ""},
                {"m1", "Mixed", "Remote", ""}, {"m2", "Mixed", "Austin, TX", ""}, {"m3", "Mixed", "Denver, CO", ""}, {"m4", "Mixed", "Ohio", ""}, {"m5", "Mixed", "Utah", ""},
                {"m6", "Mixed", "Boston, MA", ""}, {"m7", "Mixed", "London, UK", ""},
                {"o1", "Own", "Remote", "We are a small team. This is a remote role: you must reside in Canada to apply."}, {"o2", "Own", "Austin, TX", ""}, {"o3", "Own", "Denver, CO", ""},
                {"o4", "Own", "Boston, MA", ""}, {"o5", "Own", "Ohio", ""}, {"o6", "Own", "Utah", ""}};
        for (String[] r : rows) {
            ObjectNode j = CareerFind.json(CareerSources.opening(r[1], "Machine Learning Engineer", r[2], r[2].equals("Remote"), "https://" + r[0] + ".example/", "", "", "t", "", "", "")).put("listed", r[1]);
            j.put("id", r[0]); all.put(r[0], j);
            if (!r[3].isEmpty()) texts.put(r[0], r[3]);
        }
        CareerFind.remention(all, texts, List.of());
        Map<String, String> hires = CareerFind.hiresIn(all.values());
        Opening acme = CareerFind.placed(all.get("a1"), hires), mixed = CareerFind.placed(all.get("m1"), hires), own = CareerFind.placed(all.get("o1"), hires);
        assertEquals("Remote (hires in United States)", acme.location());
        assertEquals("Remote", mixed.location(), "no country all its openings name");
        assertEquals("Remote (hires in Canada)", own.location(), "the posting's own words before its employer's other openings");
        assertEquals("Austin, TX", CareerFind.placed(all.get("a2"), hires).location());
        Cut us = remoteFrom(List.of("US", "USA", "United States")), australia = remoteFrom(List.of("Australia", "AU", "AUS")), austin = remoteFrom(List.of("Austin", "Texas", "TX"));
        assertTrue(CareerCut.judge(us, acme, List.of()).passes()); assertEquals(0, CareerCut.tier(us, acme), "remote in the person's country: a fit");
        assertEquals(0, CareerCut.tier(austin, acme), "Texas is in the United States");
        assertTrue(CareerCut.judge(australia, acme, List.of()).passes()); assertEquals(1, CareerCut.tier(australia, acme), "an employer that hires elsewhere: a near miss");
        assertEquals(1, CareerCut.tier(us, mixed), "nothing says where: the near miss as before");
        assertEquals(1, CareerCut.tier(us, own));
        Cut onSite = new Cut(List.of("Engineer"), List.of(), List.of(), List.of(), List.of(), "no", List.of(), List.of(), List.of(), 0, 0, "library", "2026-11-27", "",
                List.of(), 0, List.of("Machine Learning Engineer"), List.of());
        assertFalse(CareerCut.judge(onSite, acme, List.of()).passes(), "remote, whatever country, for a person who wants none");
    }

    static Cut remoteFrom(List<String> where) {
        return new Cut(List.of("Engineer"), List.of(), List.of(), List.of(), List.of(), "only", where, List.of(), List.of(), 0, 0, "library", "2026-11-27", "",
                List.of(), 0, List.of("Machine Learning Engineer"), List.of());
    }

    @Test void aTitleOpenToTheRoleAndToAKeptOutOneIsANearMiss() {
        // a registered nurse shown "RN or LPN" postings among the fits, and nurse anaesthetists' seats (0.8.5)
        Cut c = new Cut(List.of("Nurse"), List.of(), List.of("LPN", "LVN", "Anesthetist", "Intern"), List.of(), List.of(), "", List.of(), List.of(), List.of(), 0, 0, "library", "2026-11-27", "",
                List.of(), 0, List.of("Registered Nurse", "RN"), List.of());
        for (String t : List.of("RN or LPN", "Home Health Nurse- LPN/ RN", "LPN/RN - Endocrine Clinic", "Licensed Practical Nurse (LPN) or Registered Nurse (RN)")) {
            assertTrue(CareerCut.judge(c, CareerCutTest.titled(t), List.of()).passes(), t);
            assertEquals(1, CareerCut.tier(c, CareerCutTest.titled(t)), t + ": shared, a near miss");
        }
        assertFalse(CareerCut.judge(c, CareerCutTest.titled("Certified Registered Nurse Anesthetist"), List.of()).passes(), "another licence: kept out");
        assertFalse(CareerCut.judge(c, CareerCutTest.titled("RN Intern/Extern"), List.of()).passes(), "a stage of a career is no alternative");
        assertEquals(0, CareerCut.tier(c, CareerCutTest.titled("Registered Nurse - ICU")));
    }

    @Test void aCutWhoseAnswerRanOutIsNeverKeptAsIfWhole() {
        // a nurse's kept-out words ran on to the model's limit in two tries and left her search with no titles (0.8.5)
        assertTrue(CareerCut.cutShort("{\n  \"role_titles\": [\"Nurse\"],\n  \"titles_not\": [\"Night\", \"Charge\", \"Order\",\n"));
        assertFalse(CareerCut.cutShort("{\"role_titles\": [\"Nurse\"], \"titles_not\": [\"a } in a string\"]}"));
        assertFalse(CareerCut.cutShort("```json\n{\"role_titles\": []}\n```"));
    }

    @Test void aCutWhoseAnswerRanOutTwiceLeavesTheCutMadeBefore(@TempDir Path tmp) throws Exception {
        LibraryStore store = new LibraryStore(tmp.resolve("lib")); store.init();
        Career.Seeker s = CareerInterviewTest.seeker(store, tmp);
        Career.setWant(store, s, "role", "decided", "Registered nurse");
        cutAnswer = "{\"role_titles\": [\"Nurse\"], \"titles_not\": [\"Night\", \"Order\", \"Rule\",";   // ran on to the limit
        assertThrows(CareerCut.CutShort.class, () -> CareerCut.make(store, s));
        List<String> cuts = asked.stream().filter(x -> x.startsWith("Turn what a person wants")).toList();
        assertEquals(2, cuts.size(), "asked once more");
        assertFalse(cuts.get(0).contains("At most twelve, the most telling first."), "the first time as always");
        assertTrue(cuts.get(1).contains("keep out. At most twelve, the most telling first. [] when none."), "the second time with the kept-out words bounded");
        Cut before = new Cut(List.of("Nurse"), List.of(), List.of(), List.of(), List.of(), "", List.of(), List.of(), List.of(), 0, 0, "library", "2026-11-20", "old",
                List.of(), 0, List.of("Registered Nurse"), List.of());
        CareerCut.save(store, s, before);
        assertEquals(List.of("Registered Nurse"), CareerCut.current(store, s).searchTitles(), "the cut made before stands");
        cutAnswer = "{}";
    }

    @Test void whereAnEmployerCameFromBreaksATieAndNeverLiftsItAboveABetterFit() {
        // the field's research put a research institute's openings first among a security engineer's fits: +3 for where it came from (0.8.5)
        Cut c = new Cut(List.of("Engineer"), List.of(), List.of(), List.of(), List.of(), "", List.of(), List.of("Cloud"), List.of(), 0, 0, "library", "2026-11-27", "",
                List.of(), 0, List.of("Security Engineer"), List.of());
        Opening institute = CareerSources.opening("Institute", "Security Engineer", "Columbus, OH", false, "https://co.example/i", "", "", "t", "", "", "");
        Opening fits = CareerSources.opening("Acme", "Cloud Security Engineer", "Columbus, OH", false, "https://co.example/a", "", "", "t", "", "", "");
        Opening plain = CareerSources.opening("Plain", "Security Engineer", "Columbus, OH", false, "https://co.example/p", "", "", "t", "", "", "");
        Opening named = CareerSources.opening("Mine", "Security Engineer", "Columbus, OH", false, "https://co.example/m", "", "", "t", "", "", "");
        CareerCut.Verdict ok = CareerCut.judge(c, plain, List.of());
        Set<String> field = Set.of("institute"), mine = Set.of("mine");
        LocalDate day = LocalDate.of(2026, 11, 27);
        int i = CareerCut.rank(c, institute, ok, mine, Set.of(), day, null, field), f = CareerCut.rank(c, fits, ok, mine, Set.of(), day, null, field),
                p = CareerCut.rank(c, plain, ok, mine, Set.of(), day, null, field), n = CareerCut.rank(c, named, ok, mine, Set.of(), day, null, field);
        assertTrue(f > i, "a better fit first");
        assertTrue(i > p, "where it came from breaks a tie");
        assertTrue(n > f, "an employer the person named stays first");
    }

    @Test void aFieldThatNamesThePersonsRoleIsNoField() {
        // the reading of "Je suis mobile software engineer" wrote the role where the field goes, and the field's research looked for its employers (0.8.5)
        ObjectNode wants = M.createObjectNode();
        ArrayNode d = wants.putArray("dimensions");
        d.addObject().put("dimension", "domain").put("state", "decided").put("want", "Mobile software engineer");
        d.addObject().put("dimension", "role").put("state", "decided").put("want", "Mobile software engineer");
        assertFalse(CareerCompanies.wantsOf(wants).containsKey("domain"));
        ((ObjectNode) d.get(0)).put("want", "Senior carpenter"); ((ObjectNode) d.get(1)).put("want", "Senior carpenter");
        assertFalse(CareerCompanies.wantsOf(wants).containsKey("domain"));
        ((ObjectNode) d.get(0)).put("want", "Security"); ((ObjectNode) d.get(1)).put("want", "Security engineer or security architect, hands-on");
        assertTrue(CareerCompanies.wantsOf(wants).containsKey("domain"), "a field that shares a word with the role is still a field");
        ((ObjectNode) d.get(0)).put("want", "Games"); ((ObjectNode) d.get(1)).put("want", "Site reliability engineer");
        assertEquals("Games", CareerCompanies.wantsOf(wants).get("domain").text());
    }
}
