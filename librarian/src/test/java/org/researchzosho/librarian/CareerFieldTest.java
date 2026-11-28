package org.researchzosho.librarian;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.researchzosho.librarian.CareerCut.Cut;
import org.researchzosho.librarian.CareerSources.Hit;
import org.researchzosho.tools.SearchTally;
import org.researchzosho.tools.WebSearchTool;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The research of a decided field as a run of its own (0.8.5): its employers join a search that is still open when it ends, in the room
 * the list leaves; it holds to its own most of paid searches; its report writer to a most for one reply; and a job a terminal ran and
 * did not finish goes back in line.
 */
class CareerFieldTest {
    static final ObjectMapper M = new ObjectMapper();
    final Map<String, String> pages = new HashMap<>();
    final Map<String, List<Hit>> searches = new HashMap<>();
    @TempDir Path tmp;
    LibraryStore store;

    @BeforeEach void standIns() throws Exception {
        CareerSources.reset(); CareerSources.POLITE_MS = 0;
        CareerSources.RAW = pages::get;
        CareerSources.SEARCH = q -> searches.getOrDefault(q, List.of());
        SearchTally.override = tmp.resolve("tally.json");
        store = new LibraryStore(tmp.resolve("lib")); store.init();
        Career.DRIVE = CareerEmployersTest.StandIn::new;   // before the seeker: nothing here reaches for a model of the box's
    }

    @AfterEach void back() {
        CareerSources.RAW = CareerSources::fetch; CareerSources.SEARCH = CareerSources::search; CareerSources.POLITE_MS = 1000; CareerSources.reset();
        CareerFind.FIELD.remove(); CareerEmployers.RESEARCH = CareerEmployers::research; SearchTally.override = null; Career.DRIVE = Explain::drive;
    }

    static Cut cut() { return new Cut(List.of("Engineer"), List.of(), List.of(), List.of(), List.of(), "", List.of(), List.of(), List.of(), 0, 0, "library", "", ""); }

    @Test void aResearchThatEndedWhileTheSearchRanJoinsAtItsEndInTheRoomTheListLeaves() throws Exception {
        Career.Seeker s = CareerInterviewTest.seeker(store, tmp);
        searches.put("Gearworks careers jobs", List.of(new Hit("Gearworks - Jobs", "https://jobs.lever.co/gearworks")));
        pages.put("https://api.lever.co/v0/postings/gearworks?mode=json", "[{\"text\": \"Hardware Engineer\", \"categories\": {\"location\": \"Boston, MA\"}, \"createdAt\": "
                + LocalDate.now().minusDays(2).toEpochDay() * 86_400_000L + ", \"hostedUrl\": \"https://jobs.lever.co/gearworks/1\", \"descriptionPlain\": \"Gearworks builds gears.\"}]");
        CareerFind.FIELD.set(new CareerEmployers.Field("hardware", "engineer", "Boston, MA", null, "J-0001", "running", true));   // filed by this search, not ended when the list was made
        List<ObjectNode> list = new ArrayList<>(List.of(M.createObjectNode().put("name", "Acme").put("by", "you")));
        Map<String, ObjectNode> all = new HashMap<>();
        assertTrue(CareerFind.fieldAtEnd(store, s, list, cut(), all, new HashMap<>(), x -> { }, () -> false).startsWith("The research of the employers in the field of hardware near Boston, MA runs as a run of its own (J-0001)"),
                "not ended yet: said, nothing joins");
        assertEquals(1, list.size());
        Files.createDirectories(CareerFind.dir(store, s));   // the job ends meanwhile: its answer is kept for the month
        Files.writeString(CareerEmployers.file(store, s), M.createObjectNode().put("key", CareerEmployers.key("hardware", "engineer", "Boston, MA")).put("at", LocalDate.now().toString())
                .set("named", M.readTree("[{\"name\": \"Gearworks\", \"site\": \"\", \"where\": \"Boston\", \"why\": \"gears\"}, {\"name\": \"Acme\", \"site\": \"\", \"where\": \"\", \"why\": \"on the list already\"}]")).toString());
        String said = CareerFind.fieldAtEnd(store, s, list, cut(), all, new HashMap<>(), x -> { }, () -> false);
        assertEquals("The research of the employers in the field of hardware near Boston, MA ended during this search: 1 of its 2 employers joined the list, 1 of them with a board the library could read.", said);
        assertEquals(List.of("Acme", "Gearworks"), list.stream().map(c -> c.path("name").asText()).toList(), "after the list's own, the one on it already once");
        assertEquals("research", list.get(1).path("from").asText());
        assertTrue(all.values().stream().anyMatch(o -> o.path("title").asText().equals("Hardware Engineer")), "its openings read with the rest");
        // the room the list leaves is all it takes
        List<ObjectNode> out = new ArrayList<>();
        assertEquals(1, CareerFind.researchedOnto(List.of(new CareerEmployers.Named("One", "", "", ""), new CareerEmployers.Named("Two", "", "", ""), new CareerEmployers.Named("Kept Out Co", "", "", "")),
                "hardware", 1, new HashSet<>(), List.of("Kept Out Co"), new HashMap<>(), out));
        assertEquals("One", out.get(0).path("name").asText());
    }

    @Test void theResearchHoldsToItsOwnMostOfPaidSearches() throws Exception {
        {
            Career.Seeker s = CareerInterviewTest.seeker(store, tmp);
            int[] granted = {0};
            CareerEmployers.RESEARCH = (st, ask, title, steps, stop) -> {
                for (int i = 0; i < CareerEmployers.PAID_MOST + 2; i++) if (SearchTally.reserve(WebSearchTool.BRAVE)) { granted[0]++; SearchTally.settle(WebSearchTool.BRAVE, true, 0, 0); }
                return "Embark Veterinary (embarkvet.com), in Boston, makes dog DNA tests [1].";
            };
            CareerEmployers.researched(store, s, "pets or animals", "senior engineer", "Boston, MA", x -> { }, () -> false);
            assertEquals(CareerEmployers.PAID_MOST, granted[0], "past its most, a paid place is left off for it");
            assertTrue(SearchTally.reserve(WebSearchTool.BRAVE), "and that most is its own: nothing else is held to it");
            SearchTally.settle(WebSearchTool.BRAVE, false, 0, 0);
        }
    }

    @Test void aResearchThatCannotBeMadeFailsItsJobAndTheNextSearchFilesItAgain() throws Exception {
        Career.Seeker s = CareerInterviewTest.seeker(store, tmp);
        CareerEmployers.RESEARCH = (st, ask, title, steps, stop) -> { throw new IllegalStateException("no model answers"); };
        CareerEmployers.Field f = CareerEmployers.ask(store, s, "hardware", "engineer", "Boston, MA", "person", true);
        CareerEmployers.runHere(store, f.jobId(), x -> { });
        ObjectNode job = new Jobs(store, j -> "").get(f.jobId());
        assertEquals("failed", job.path("state").asText());
        assertEquals("The library could not research the employers in the field of hardware near Boston, MA this time; the next search files it again.", job.path("result").asText());
        CareerEmployers.Field again = CareerEmployers.ask(store, s, "hardware", "engineer", "Boston, MA", "person", true);
        assertTrue(again.filed() && !again.jobId().equals(f.jobId()), "filed again");
    }

    @Test void theRunsReportWriterHoldsToItsMostForOneReply() {
        List<Integer> asked = new CopyOnWriteArrayList<>();
        ResearcherTest.ScriptedDrive drive = new ResearcherTest.ScriptedDrive() {
            @Override public ObjectNode chat(ArrayNode history, ArrayNode tools, int maxTokens, String toolChoice) {
                if (names(tools).contains("write_section")) asked.add(maxTokens);
                return super.chat(history, tools, maxTokens, toolChoice);
            }
        };
        drive.criticWantsMore = false;
        Researcher.Ask ask = new Researcher.Ask("How were the Antikythera gears cut?", "broad", 60, List.of("how were the gears cut?"));
        new Researcher(drive, new ResearcherTest.FakeTools(), null, 2).run(ask, "");
        assertTrue(asked.stream().anyMatch(n -> n > CareerEmployers.REPLY_MOST), "unbounded, a writer's turn gets half the window: " + asked);
        asked.clear();
        new Researcher(drive, new ResearcherTest.FakeTools(), null, 2).replyMost(CareerEmployers.REPLY_MOST).run(ask, "");
        assertTrue(!asked.isEmpty() && asked.stream().allMatch(n -> n <= CareerEmployers.REPLY_MOST), "with the run's most, none above it: " + asked);
    }

    @Test void aJobATerminalRanAndDidNotFinishGoesBackInLine() throws Exception {
        Jobs jobs = new Jobs(store, j -> "");
        String id = jobs.submit(CareerEmployers.JOB_KIND, "person", M.createObjectNode().put("seeker", "someone"));
        List<String> seen = new ArrayList<>();
        jobs.runHere(id, j -> {
            try {
                seen.add(jobs.get(id).path("state").asText());   // running, as a worker's
                jobs.putBackHere(id);   // the terminal closes here
                ObjectNode back = jobs.get(id);
                seen.add(back.path("state").asText() + " / " + back.path("interruptions").get(0).path("why").asText());
            } catch (Exception e) { throw new IllegalStateException(e); }
            return "";
        });
        assertEquals(List.of("running", "queued / the terminal that ran it was closed before it ended"), seen);
        assertEquals(null, jobs.runHere("J-9999", j -> "never"), "a job that is not waiting is not run");
    }

    @Test void theEmployersThatJoinAfterTheSearchAreJudgedAgainstTheKindsThePersonRulesOut() throws Exception {
        Career.Seeker s = CareerInterviewTest.seeker(store, tmp);
        Career.DRIVE = CareerKindTest.StandIn::new;   // reads what a keep-out is, and what an employer's own words make it
        CareerSearch.addKeepOut(store, s, "defence", "");
        assertEquals(List.of("defence"), CareerKind.readKeepOuts(store, s), "read by the search before");
        CareerCut.save(store, s, cut());
        searches.put("Gearworks careers jobs", List.of(new Hit("Gearworks - Jobs", "https://jobs.lever.co/gearworks")));
        pages.put("https://api.lever.co/v0/postings/gearworks?mode=json", "[{\"text\": \"Hardware Engineer\", \"categories\": {\"location\": \"Boston, MA\"}, \"createdAt\": "
                + LocalDate.now().minusDays(2).toEpochDay() * 86_400_000L + ", \"hostedUrl\": \"https://jobs.lever.co/gearworks/1\", "
                + "\"descriptionPlain\": \"Who we are: Gearworks is a contractor supporting the Defense Information Systems Agency.\"}]");
        String said = CareerFind.joinField(store, s, List.of(new CareerEmployers.Named("Gearworks", "", "Boston", "gears")), "hardware", x -> { }, () -> false);
        assertTrue(said.endsWith("1 joined your list; its board could be read, with 1 opening, none of which your filter lets through."), "what happened, not that its openings are on the page: " + said);
        CareerFind.View v = CareerFind.view(store, s);
        assertTrue(v.passing().stream().noneMatch(r -> CareerKind.employerOf(r).equals("Gearworks")), "a defence contractor's opening is not shown to a person who rules out defence");
        assertTrue(v.aside().stream().anyMatch(r -> CareerKind.employerOf(r).equals("Gearworks") && r.verdict().why().startsWith(CareerCut.KIND_OUT)), "kept out for its kind, and said so");
    }

    @Test void whatTheResearchsEmployersBroughtIsSaidAsItHappened() {   // 0.8.5: "their openings are on your page" was said of two employers with no board to read
        assertEquals("2 joined your list; none of them has a board the library could read, so they brought no opening.", CareerFind.joinedSaid(2, 0, 0, 0));
        assertEquals("1 joined your list; it has no board the library could read, so it brought no opening.", CareerFind.joinedSaid(1, 0, 0, 0));
        assertEquals("1 joined your list; its board could be read, with no opening on it.", CareerFind.joinedSaid(1, 1, 0, 0));
        assertEquals("3 joined your list; 2 of their boards could be read, with 12 openings, 3 of them on your page with the rest.", CareerFind.joinedSaid(3, 2, 12, 3));
        assertEquals("2 joined your list; all their boards could be read, with 5 openings, all of them on your page with the rest.", CareerFind.joinedSaid(2, 2, 5, 5));
    }

    @Test void whileItsResearchRunsTheCareerPageSaysItOnceThenHowFarTheRunHasCome() throws Exception {
        Career.Seeker s = CareerInterviewTest.seeker(store, tmp);
        CareerEmployers.Field f = CareerEmployers.ask(store, s, "hardware", "engineer", "Boston, MA", "person", true);
        String of = "The research of the employers in the field of hardware near Boston, MA";
        String after = "; the openings below need not wait for it, and its employers join your list when it ends.";
        assertEquals(of + " waits to start as a run of its own (" + f.jobId() + "), 5 to 15 minutes once it starts" + after, CareerOpeningsPage.fieldRunning(store, s));
        List<String> seen = new ArrayList<>();
        CareerEmployers.RESEARCH = (st, ask, title, steps, stop) -> {
            try {
                seen.add(CareerOpeningsPage.fieldRunning(store, s));   // as it starts: the notice alone
                steps.accept(M.createObjectNode().put("phase", "workers").put("round", 1).put("workers_done", 2).put("workers_total", 6).put("at", Instant.now().toString()));
                seen.add(CareerOpeningsPage.fieldRunning(store, s));   // the research run's own line after it
            } catch (IOException e) { throw new UncheckedIOException(e); }
            return "";
        };
        Jobs jobs = new Jobs(store, j -> "");
        jobs.runHere(f.jobId(), j -> {   // as the service runs it: its progress on the job's record
            try { return CareerEmployers.runJob(store, j, p -> { try { jobs.progress(f.jobId(), p); } catch (IOException e) { throw new UncheckedIOException(e); } }, () -> false); }
            catch (IOException e) { throw new UncheckedIOException(e); }
        });
        String running = of + " is running as a run of its own (" + f.jobId() + "), 5 to 15 minutes" + after;
        assertEquals(List.of(running, running + " Reading, 2 of 6 parts done."), seen);
    }

    @Test void theResearchOfAFieldIsFoundByItsKindOnTheRunsPageAndByTheJobsCommandUnderItsName() throws Exception {
        Jobs jobs = new Jobs(store, j -> "");
        String id = jobs.submit(CareerEmployers.JOB_KIND, "person", M.createObjectNode().put("seeker", "someone").put("field", "hardware").put("place", "Boston, MA"));
        jobs.submit("research", "person", M.createObjectNode().put("question", "How were the Antikythera gears cut?"));
        assertTrue(Pages.runsChoice(store, "").contains("<option value=\"career-field\">"), Pages.runsChoice(store, ""));
        String page = Pages.jobs(store, new LibraryProtocol(store), Patrons.Patron.PERSON, Map.of("kind", CareerEmployers.JOB_KIND));
        assertTrue(page.contains("Researching the employers in the field of hardware") && !page.contains("Antikythera"), page);
        PrintStream was = System.out;
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        System.setOut(new PrintStream(b, true, StandardCharsets.UTF_8));
        try { LibrarianCli.jobs(store, new String[]{"researchzosho", "jobs", "--kind", CareerEmployers.JOB_KIND}); } finally { System.setOut(was); }
        String lines = b.toString(StandardCharsets.UTF_8);
        assertTrue(lines.contains(id + " [queued] career-field") && !lines.contains("Antikythera"), lines);
    }
}
