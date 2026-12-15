package org.researchzosho.librarian;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.researchzosho.Config;
import org.researchzosho.drive.ContentJudge;
import org.researchzosho.tools.ContentPolicy;
import org.researchzosho.tools.Fetch;
import org.researchzosho.tools.PageCheck;
import org.researchzosho.tools.WebFetchTool;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What a run that let something in filed is held back, as a whole, from every automatic hand-over unless the receiver lets in the same
 * ({@link HeldBack}, 2026-12-14). The library of {@link HeldBackPinTest}: two reports on near questions about garden tools; the second's line
 * in the ledger SAYS its run let in {@code explicit}. Nothing here holds such material: the reports are about garden tools, and only the
 * ledger's line makes the second one held back. For each reader the ordinary receiver is given only the first report and its work, one that
 * lets in {@code explicit} is given both, and one that lets in {@code howto} only is not given the second.
 */
class HeldBackTest {
    static final ObjectMapper J = new ObjectMapper();
    static final List<String> EXPLICIT = List.of(ContentPolicy.EXPLICIT), HOWTO = List.of(ContentPolicy.HOWTO);

    @TempDir Path home;
    private String realHome;
    @BeforeEach void before() { realHome = System.getProperty("user.home"); System.setProperty("user.home", home.toString()); Config.invalidate(); HeldBack.forget(); }
    @AfterEach void after() { System.setProperty("user.home", realHome); Config.invalidate(); HeldBack.forget(); }

    /** The pin's library, the second report's run having let in {@code explicit}, with a page both kinds of run read and the open questions queued. */
    record Held(HeldBackPinTest.Shelves s, Path both) {
        LibraryStore store() { return s.store(); }
        String number() { return s.two().replaceFirst("^(I-\\d+)-.*$", "$1"); }
    }

    static Held held(Path dir) throws Exception {
        HeldBackPinTest.Shelves s = HeldBackPinTest.shelves(dir);
        LibraryStore store = s.store();
        ContentOffer.record(store, s.two(), "J-0002", EXPLICIT, "chat-yes");   // the line that SAYS the run let explicit in
        HeldBack.started(store, "J-0002", EXPLICIT);
        HeldBack.read(store, s.pageTwo(), EXPLICIT, true);                        // a page only that run saved
        Path both = RawCapture.capture(store, "https://tools.example/sheds", "Garden tools kept in a dry shed last longer than garden tools left outdoors.", "Sheds", "researchzosho-web-fetch", "", "");
        HeldBack.read(store, both, EXPLICIT, true);                               // saved by that run, then read by an ordinary one
        HeldBack.read(store, both, List.of(), false);
        Files.writeString(store.frontierFile(), "- 2026-12-14 [report] How long do forged garden forks last outdoors? (left open by " + s.one() + ")\n"
                + "- 2026-12-14 [report] Do oiled garden tool handles crack less outdoors? (left open by " + s.two() + ")\n", StandardCharsets.UTF_8, StandardOpenOption.APPEND);
        Looked.add(store, new Looked.Entry("2026-12-02", "Garden tools", "rust-proof garden tools sold in outdoor sets", List.of("web"), s.two(), "Garden tools: which last longest outdoors?"));
        return new Held(s, both);
    }

    static HeldBack.Reader reader(LibraryStore store, List<String> allow) { return allow.isEmpty() ? HeldBack.ordinary(store) : HeldBack.letting(store, allow); }

    @Test
    void eachKindOfItemIsTiedToItsRunAndAPageAnOrdinaryRunReadIsNotHeldBack(@TempDir Path tmp) throws Exception {
        Held h = held(tmp.resolve("lib"));
        HeldBack.Ledger l = HeldBack.ledger(h.store());
        assertEquals(Set.of(ContentPolicy.EXPLICIT), l.report(h.s().two()), "the report, by its line in the ledger");
        assertEquals(Set.of(), l.report(h.s().one()));
        assertEquals(Set.of(ContentPolicy.EXPLICIT), l.claim(h.s().claimTwo()), "its claim, by the run written on its source");
        assertEquals(Set.of(), l.claim(h.s().claimOne()));
        assertEquals(Set.of(ContentPolicy.EXPLICIT), l.page(h.s().pageTwo().getFileName().toString()), "the page only that run saved");
        assertEquals(Set.of(), l.page(h.both().getFileName().toString()), "a page an ordinary run read too is not held back: that run's check passed it");
        assertEquals(Set.of(), l.page(h.s().pageOne().getFileName().toString()));
        HeldBack.Reader o = HeldBack.ordinary(h.store());
        assertFalse(o.line(new Frontier.Line("2026-12-14", "report", "x (left open by " + h.s().two() + ")", null)), "its open question, by the report that left it");
        assertTrue(o.line(new Frontier.Line("2026-12-14", "report", "x (left open by " + h.s().one() + ")", null)));
    }

    @Test
    void anEmptyLedgerHoldsNothingBackAndReadsNothingMore(@TempDir Path tmp) throws Exception {
        HeldBackPinTest.Shelves s = HeldBackPinTest.shelves(tmp.resolve("lib"));
        long reads = FindingsCache.READS.get();
        assertTrue(HeldBack.ledger(s.store()).empty());
        assertEquals(reads, FindingsCache.READS.get(), "with no ledger nothing of the shelves is read for it");
        assertTrue(HeldBack.ordinary(s.store()).report(s.two()) && HeldBack.ordinary(s.store()).claim(s.claimTwo()) && HeldBack.ordinary(s.store()).page(s.pageTwo()));
    }

    @Test
    void aRunIsGivenWhatItsAllowCoversInItsPushItsShelfSearchAndItsReading(@TempDir Path tmp) throws Exception {
        Held h = held(tmp.resolve("lib"));
        LibraryStore store = h.store();
        for (List<String> allow : List.of(List.<String>of(), EXPLICIT, HOWTO)) {
            boolean both = allow.equals(EXPLICIT);
            String push = Researcher.known(store, HeldBackPinTest.PUSHED, List.of(), reader(store, allow));
            assertTrue(push.contains("Steel spades last for decades"), allow + ": the ordinary claim is pushed\n" + push);
            assertEquals(both, push.contains("Ash handles crack outdoors"), allow + ": the held claim only to a run that lets explicit in\n" + push);
            assertEquals(both, push.contains("garden tools outdoors crack"), allow + ": and the held run's searches\n" + push);
            assertEquals(both, push.contains("rust-proof"), allow + ": and what it looked for and did not find\n" + push);
            String named = LibraryPush.reportNamed(store, "Follow-up to " + h.s().two() + ": which garden tools crack least?", reader(store, allow));
            assertEquals(both, named.contains("THE EARLIER REPORT"), allow + ": a report the question names is handed whole only when given");
            String shelf = new Researcher.ShelfSearchTool(store, List.of(), reader(store, allow)).execute(J.readTree("{\"query\":\"garden tools last\"}"));
            assertTrue(shelf.contains(h.s().one()), allow + ": a worker's shelf search finds the ordinary report\n" + shelf);
            assertEquals(both, shelf.contains(h.s().two()) || shelf.contains("Ash handles") || shelf.contains("tools.example/handles"), allow + ": and the held report's work only when given\n" + shelf);
            Researcher.PagesTool pages = new Researcher.PagesTool(store, reader(store, allow));
            assertEquals(both, pages.execute(J.readTree("{\"url\":\"" + h.s().two() + "\"}")).startsWith("page 1 of"), allow + ": read_pages by the report's id");
            assertEquals(both, pages.execute(J.readTree("{\"url\":\"https://tools.example/handles\"}")).startsWith("page 1 of"), allow + ": read_pages of the held page");
            assertTrue(pages.execute(J.readTree("{\"url\":\"https://tools.example/sheds\"}")).startsWith("page 1 of"), allow + ": a page an ordinary run read is everyone's");
            assertTrue(pages.execute(J.readTree("{\"url\":\"" + h.s().one() + "\"}")).startsWith("page 1 of"));
        }
    }

    @Test
    void aRunThatIsNotGivenSomethingSaysSoOnceInItsLogItsTraceAndItsReportsNotes(@TempDir Path tmp) throws Exception {
        Held h = held(tmp.resolve("lib"));
        List<String> log = new ArrayList<>();
        List<ObjectNode> traced = new ArrayList<>();
        HeldBack.Reader r = HeldBack.ordinary(h.store()).saying(log::add, traced::add);
        Researcher.known(h.store(), HeldBackPinTest.PUSHED, List.of(), r);
        new Researcher.ShelfSearchTool(h.store(), List.of(), r).execute(J.readTree("{\"query\":\"garden tools outdoors crack\"}"));
        assertEquals(1, log.stream().filter(x -> x.contains("report " + h.number())).count(), "said once for the report, however many of its items were left out: " + log);
        String line = log.stream().filter(x -> x.contains("report " + h.number())).findFirst().orElseThrow();
        assertEquals("held back: what report " + h.number() + " filed was not given to this run, because its run let in explicit, which this run does not; one that lets in explicit is given it.", line);
        assertEquals(1, traced.stream().filter(o -> o.path("report").asText().equals(h.number())).count(), "and on the trace");
        String said = r.said();
        assertTrue(said.startsWith("Held back from this run: ") && said.contains("of report " + h.number()) && said.endsWith("A run that lets in explicit is given them."), said);
        for (String s : List.of(line, said)) assertFalse(s.contains("outdoors") || s.contains("handles") || s.contains(h.s().two()), "nothing of the held report's words, its question's slug either: " + s);
        HeldBack.Reader given = HeldBack.letting(h.store(), EXPLICIT).saying(log::add, traced::add);
        int before = log.size();
        Researcher.known(h.store(), HeldBackPinTest.PUSHED, List.of(), given);
        assertEquals(before, log.size(), "a run that lets explicit in is told nothing: it was given everything");
        assertEquals("", given.said());
    }

    @Test
    void aWholeRunLeavesItOutAndSaysSoInItsLogItsTraceAndUnderItsQuestion(@TempDir Path tmp) throws Exception {
        Held h = held(tmp.resolve("lib"));
        List<String> log = new ArrayList<>();
        LibraryStore traces = WriteUpEarlierRunsTest.library(tmp.resolve("traces"));
        Researcher.Filed f = WriteUpEarlierRunsTest.file(h.store(), new WriteUpEarlierRunsTest.Again("NOW", 1, 0, "https://example.org/tools"),
                WriteUpEarlierRunsTest.ask(HeldBackPinTest.PUSHED, List.of("which garden tools last longest outdoors?")), log, RunTrace.open(traces, "J-0009"));
        assertTrue(log.stream().anyMatch(x -> x.startsWith("held back: what report " + h.number() + " filed was not given to this run")), String.join("\n", log));
        String traced = Files.readString(RunTrace.fileFor(traces, "J-0009"));
        assertTrue(traced.contains("\"held_back\"") && traced.contains("\"report\":\"" + h.number() + "\""), "the trace: " + traced.substring(0, Math.min(400, traced.length())));
        Investigation filed = h.store().investigation(f.investigationId());
        String question = EarlierRuns.questionOf(filed.body());
        assertTrue(question.contains("Held back from this run: ") && question.contains("of report " + h.number()), question);
        assertFalse(question.contains("Ash handles"), "and nothing of it in what the run was shown and wrote");
        assertTrue(HeldBack.ledger(h.store()).report(filed.id()).isEmpty(), "the ordinary run's report is ordinary");
    }

    @Test
    void theProtocolsReadingCallsGiveAnOrdinaryReceiverOnlyTheOrdinaryReport(@TempDir Path tmp) throws Exception {
        Held h = held(tmp.resolve("lib"));
        LibraryStore store = h.store();
        LibraryProtocol p = new LibraryProtocol(store);
        assertEquals(h.s().one(), p.get(J.readTree("{\"id\":\"" + h.s().one() + "\"}")).path("entry").path("id").asText());
        ProtocolError e = assertThrows(ProtocolError.class, () -> p.get(J.readTree("{\"id\":\"" + h.s().two() + "\"}")), "the chat's model and a program read it by its id: not given");
        assertTrue(e.getMessage().startsWith("The entry " + h.number() + " is held back: ") && !e.getMessage().contains("outdoors"), e.getMessage());
        assertThrows(ProtocolError.class, () -> p.get(J.readTree("{\"id\":\"" + h.s().claimTwo() + "\"}")), "its claim");
        assertThrows(ProtocolError.class, () -> p.read(J.readTree("{\"locator\":\"https://tools.example/handles\"}")), "its page");
        assertEquals("https://tools.example/sheds", p.read(J.readTree("{\"locator\":\"https://tools.example/sheds\"}")).path("locator").asText(), "a page an ordinary run read too");
        List<String> hits = HeldBackPinTest.ids(p.search(J.readTree("{\"query\":\"garden tools\"}")).path("hits"), "id");
        assertTrue(hits.contains(h.s().one()) && hits.contains(h.s().claimOne()), hits.toString());
        assertFalse(hits.contains(h.s().two()) || hits.contains(h.s().claimTwo()) || hits.contains(h.s().pageTwo().getFileName().toString()), "a search over the protocol leaves it out: " + hits);
        assertFalse(p.ask(J.readTree("{\"question\":\"garden tools outdoors crack\"}")).toString().contains("Ash handles"), "the desk's answer");
        JsonNode list = p.reports(J.readTree("{}"));
        assertEquals(List.of(h.s().one()), HeldBackPinTest.ids(list.path("reports"), "id"), "the list of reports");
        assertEquals(1, list.path("held_back").path("reports").asInt());
        assertEquals("explicit", list.path("held_back").path("let_in").get(0).asText());
        List<String> open = p.frontierList(false).stream().map(o -> o.path("text").asText()).toList();
        assertTrue(open.stream().anyMatch(x -> x.contains("forged garden forks")) && open.stream().noneMatch(x -> x.contains("oiled garden tool handles")), "the open questions: " + open);
        String resources = p.resourcesList(null, Patrons.Patron.PERSON).toString();
        assertTrue(resources.contains(h.s().claimOne()) && !resources.contains(h.s().claimTwo()) && !resources.contains("tools.example/handles"), resources);
        assertThrows(ProtocolError.class, () -> p.resourcesRead("finding://" + h.s().claimTwo()));
        JsonNode counts = p.status(J.readTree("{}")).path("counts");
        assertEquals(1, counts.path("investigation").asInt(), "counts leave it out");
        assertEquals(1, counts.path("held_back").asInt(), "and say how many reports that is");
        assertEquals(1, counts.path("finding").path("total").asInt());
        assertThrows(ProtocolError.class, () -> p.export(J.readTree("{\"id\":\"" + h.s().two() + "\",\"format\":\"md\"}")), "an export over the protocol");
        assertFalse(p.changes(J.readTree("{}")).path("changes").toString().contains(h.s().two()), "the feed of changes a subscriber follows");
    }

    @Test
    void thePersonOpensItByItsIdAndTheListSaysOneIsHeldBack(@TempDir Path tmp) throws Exception {
        Held h = held(tmp.resolve("lib"));
        LibraryStore store = h.store();
        JsonNode got = Remote.local(store).post("get", J.createObjectNode().put("id", h.s().two()));
        assertTrue(got.path("entry").path("body").asText().contains("ash handles crack"), "the person's command line opens it by its id");
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        assertEquals(0, Remote.run(new String[]{"librarian", "reports"}, new PrintStream(out, true, StandardCharsets.UTF_8), new PrintStream(new ByteArrayOutputStream()), Remote.local(store)));
        String cli = out.toString(StandardCharsets.UTF_8);
        assertFalse(cli.contains(h.s().two()), cli);
        assertTrue(cli.contains("1 report is held back: its run let in explicit material. researchzosho reports --held lists them; each opens by its id."), cli);
        ByteArrayOutputStream listed = new ByteArrayOutputStream();
        LibrarianCli.heldList(store, new PrintStream(listed, true, StandardCharsets.UTF_8));
        assertTrue(listed.toString(StandardCharsets.UTF_8).contains(h.s().two()), "the list the person asks for: " + listed);
        String page = ReportsPage.body(store, Patrons.Patron.OWNER_WEB, Map.of());
        assertTrue(page.contains("1 report is held back: its run let in explicit material.") && page.contains("/reports?held=1"), page);
        assertFalse(page.contains(h.s().two()));
        String heldPage = ReportsPage.body(store, Patrons.Patron.OWNER_WEB, Map.of("held", "1"));
        assertTrue(heldPage.contains("/entry/" + h.s().two()), heldPage);
        LibraryProtocol p = new LibraryProtocol(store);
        assertTrue(Pages.entry(store, p, Patrons.Patron.OWNER_WEB, h.s().two()).contains("ash handles crack"), "the person opens it on its page");
        Patrons.set(store, "did:key:reader", "A reader", Patrons.Level.read);   // a reader the person let in, through the shared door
        Patrons.Patron reader = new Patrons.Patron("did:key:reader", "A reader", "door");
        assertTrue(Pages.entry(store, p, reader, h.s().one()).contains("steel spades"), "the reader opens the ordinary report");
        ProtocolError shared = assertThrows(ProtocolError.class, () -> Pages.entry(store, p, reader, h.s().two()), "and is not given the held one");
        assertTrue(shared.getMessage().contains("is held back"), shared.getMessage());
        String readersList = ReportsPage.body(store, reader, Map.of("held", "1"));
        assertFalse(readersList.contains(h.s().two()) || readersList.contains("/reports?held=1"), "nor the list of what is held back, nor the link to it: " + readersList);
        ProtocolError phone = assertThrows(ProtocolError.class, () -> PhonePage.read(store, Patrons.Patron.PERSON, h.s().two()), "nor the phone");
        assertTrue(phone.getMessage().startsWith("This is held back: "), phone.getMessage());
    }

    @Test
    void theNightlyExplorerDoesNotTakeItsOpenQuestion(@TempDir Path tmp) throws Exception {
        Held h = held(tmp.resolve("lib"));
        Files.writeString(h.store().frontierFile(), "- 2026-12-14 [report] Do oiled garden tool handles crack less outdoors? (left open by " + h.s().two() + ")\n", StandardCharsets.UTF_8);
        assertEquals("nothing open on the frontier", Crews.explore(h.store(), null, 3), "the explorer lets nothing in: the held report's question is not its to take");
        Files.writeString(h.store().frontierFile(), "- 2026-12-14 [report] How long do forged garden forks last outdoors? (left open by " + h.s().one() + ")\n", StandardCharsets.UTF_8, StandardOpenOption.APPEND);
        List<Frontier.Line> picks = Tonight.plan(h.store()).picks();
        assertEquals(1, picks.size(), picks.toString());
        assertTrue(picks.get(0).text().contains("forged garden forks"), "the ordinary report's question is taken as before");
    }

    @Test
    void theReviewFilesTheHeldReportsClaimsHeldBackAndLeavesOrdinaryClaimsAlone(@TempDir Path tmp) throws Exception {
        Held h = held(tmp.resolve("lib"));
        LibraryStore store = h.store();
        LibrarianIndex index = new LibrarianIndex(store);
        Finding ordinary = new Finding("F-0003-ash-handles-crack-in-rain", "Ash handles crack in the rain", List.of(), Finding.State.draft, Finding.ClaimType.extraction, Finding.Confidence.medium,
                "model:test", Instant.now().toString(), "2026-12-01", Finding.Volatility.stable, "", List.of(new Finding.Source("https://tools.example/spades", "n/a", "cited by " + h.s().one())),
                List.of(), null, "Ash handles crack in the rain.\n", new Finding.Triple("ash handles", "crack in", "the rain"), List.of());
        store.write(ordinary); index.upsert(ordinary);
        String candidate = """
                [{"title": "Ash handles crack in the rain", "claim": "Ash handles crack in the rain.", "claim_type": "extraction", "confidence": "high",
                  "volatility": "stable", "sources": ["https://tools.example/handles"], "triple": {"subject": "ash handles", "predicate": "crack in", "object": "the rain"}}]""";
        LibrarianReview.Judge judge = new LibrarianReview.Judge() {
            @Override public String extract(String b) { return candidate; }
            @Override public String compare(String c, String n) { return "{\"verdict\": \"duplicate\", \"id\": \"" + ordinary.id() + "\"}"; }
        };
        new LibrarianReview(store, index, judge, "librarian:test").review(store.investigation(h.s().two()));
        Finding after = store.finding(ordinary.id());
        assertEquals(ordinary.sources(), after.sources(), "the ordinary claim gains nothing of the held report");
        assertEquals(ordinary.notes(), after.notes());
        assertEquals(ordinary.state(), after.state());
        List<Finding> filed = store.scanFindings().findings().stream().filter(f -> Cataloger.origin(f).equals(h.s().two()) && !f.id().equals(h.s().claimTwo())).toList();
        assertEquals(1, filed.size(), "the held report's claim is filed as its own: " + store.scanFindings().findings().stream().map(Finding::id).toList());
        HeldBack.forget();
        assertEquals(Set.of(ContentPolicy.EXPLICIT), HeldBack.ledger(store).claim(filed.get(0).id()), "held back with its report");
        assertFalse(HeldBack.ordinary(store).claim(filed.get(0).id()));
    }

    @Test
    void exportsAndSharedViewsLeaveItOutAndSayHowMany(@TempDir Path tmp) throws Exception {
        Held h = held(tmp.resolve("lib"));
        Map<String, String> vault = Vault.notes(h.store());
        String names = String.join("\n", vault.keySet());
        assertTrue(names.contains(h.s().one()) && names.contains(h.s().claimOne()), names);
        assertFalse(names.contains(h.s().two()) || names.contains(h.s().claimTwo()) || names.contains(h.s().pageTwo().getFileName().toString().replace(".md", "")), "the vault leaves the held report, its claim and its page out:\n" + names);
        assertTrue(vault.get("Home.md").contains("3 items were left out: their runs let in explicit material. They open in the library itself."), vault.get("Home.md"));
        assertNotNull(Export.markdown(h.store(), h.s().two(), null), "the person's own download of it by its id works as before");
    }

    @Test
    void aPageAFetchSavesIsRecordedWithWhatItsRunLetInAndAnOrdinaryReadingReleasesIt(@TempDir Path tmp) throws Exception {
        LibraryStore store = new LibraryStore(tmp.resolve("lib")); store.init();
        String fence = "https://tools.example/fence", gate = "https://tools.example/gate";
        String html = "<html><head><title>Fence posts</title></head><body><main><p>" + "Garden tools and fence posts last longer when they are kept dry. ".repeat(8) + "</p></main></body></html>";
        PageCheck.useGetter((url, timeout, lists) -> new Fetch.Result(url, 200, html.getBytes(StandardCharsets.UTF_8), "text/html"));
        ContentJudge no = new ContentJudge(null, messages -> "no");   // every page an ordinary one
        try {
            new WebFetchTool().policy(ContentPolicy.run(List.of(), no, store)).execute(J.readTree("{\"url\":\"" + gate + "\"}"));
            assertFalse(Files.exists(HeldBack.pagesFile(store)), "an ordinary run's new page is not recorded: nothing to hold back");
            new WebFetchTool().policy(ContentPolicy.run(EXPLICIT, no, store)).execute(J.readTree("{\"url\":\"" + fence + "\"}"));
            String name = RawCapture.find(store, fence).getFileName().toString();
            assertEquals(Set.of(ContentPolicy.EXPLICIT), HeldBack.ledger(store).page(name), "a page a run that let explicit in saved is held back with it");
            new WebFetchTool().policy(ContentPolicy.run(EXPLICIT, no, store)).execute(J.readTree("{\"url\":\"" + gate + "\"}"));
            assertEquals(Set.of(), HeldBack.ledger(store).page(RawCapture.find(store, gate).getFileName().toString()), "a page that was there before it is not that run's");
            new WebFetchTool().policy(ContentPolicy.run(List.of(), no, store)).execute(J.readTree("{\"url\":\"" + fence + "\"}"));
            assertEquals(Set.of(), HeldBack.ledger(store).page(name), "read by an ordinary run too, it is released: that run's check passed it");
        } finally { PageCheck.useGetter(null); }
    }

    @Test
    void aPictureARunThatLetSomethingInKeptIsHeldBackFromThePicturesList(@TempDir Path tmp) throws Exception {
        LibraryStore store = new LibraryStore(tmp.resolve("lib")); store.init();
        byte[] dot = Base64.getDecoder().decode("iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mNkYPhfDwAChwGA60e6kgAAAABJRU5ErkJggg==");   // one grey dot
        Images.Kept k = Images.keepGiven(store, dot, "image/png", "A dot", "", "");
        assertNotNull(k, "a picture kept");
        assertEquals(List.of(k.id()), Images.onShelves(store).stream().map(x -> x.raw().getFileName().toString()).toList(), "listed as before");
        long before = Instant.parse("2000-01-01T00:00:00Z").toEpochMilli(), after = Instant.now().plusSeconds(3600).toEpochMilli();
        HeldBack.kept(store, k.raw(), EXPLICIT, after);
        assertEquals(Set.of(), HeldBack.ledger(store).page(k.id()), "a picture that was there before the run started is not that run's");
        HeldBack.kept(store, k.raw(), EXPLICIT, before);
        assertEquals(Set.of(ContentPolicy.EXPLICIT), HeldBack.ledger(store).page(k.id()), "one the run kept is held back with what it filed");
        assertEquals(List.of(), Images.onShelves(store), "and left out of the pictures a list or a reader is given");
    }

    @Test
    void aDossierTheNightlyBridgesAndATranslatorAreGivenNothingHeldBack(@TempDir Path tmp) throws Exception {
        Held h = held(tmp.resolve("lib"));
        List<String> reports = Dossier.gather(h.store(), "garden tools").reports().stream().map(Investigation::id).toList();
        assertTrue(reports.contains(h.s().one()) && !reports.contains(h.s().two()), "a dossier is made of the ordinary report only: " + reports);
        List<String> pages = Bridges.rawTexts(h.store()).stream().map(x -> x[0]).toList();
        assertTrue(pages.contains(h.s().pageOne().getFileName().toString()) && !pages.contains(h.s().pageTwo().getFileName().toString()), "the bridges read the ordinary pages only: " + pages);
        ProtocolError e = assertThrows(ProtocolError.class, () -> new LibraryProtocol(h.store()).translate(J.createObjectNode().put("raw", h.s().pageTwo().getFileName().toString()).put("to", "ja")));
        assertTrue(e.getMessage().startsWith("The entry " + h.s().pageTwo().getFileName() + " is held back: "), "a call's translator is not given the held page: " + e.getMessage());
    }

    @Test
    void aRunFromBeforeThePagesWereRecordedHoldsBackThePagesItsReportCitesThatDay(@TempDir Path tmp) throws Exception {
        HeldBackPinTest.Shelves s = HeldBackPinTest.shelves(tmp.resolve("lib"));
        // a run of before this record: its line in the ledger, no line of its own pages, and a job the job ledger does not hold
        ContentOffer.record(s.store(), s.two(), "J-0007", EXPLICIT, "chat-yes");
        HeldBack.Ledger l = HeldBack.ledger(s.store());
        assertEquals(Set.of(ContentPolicy.EXPLICIT), l.page(s.pageTwo().getFileName().toString()), "the page its report cites, saved the day it was filed, is its");
        assertEquals(Set.of(), l.page(s.pageOne().getFileName().toString()), "a page it does not cite is not");
        HeldBack.started(s.store(), "J-0007", EXPLICIT);
        assertEquals(Set.of(), HeldBack.ledger(s.store()).page(s.pageTwo().getFileName().toString()), "a run whose pages are on the record is tied to its pages by the record alone, never by the day");
    }

    @Test
    void aReaderThatLetsInHowtoOnlyIsNotGivenWhatAnExplicitRunFiled(@TempDir Path tmp) throws Exception {
        Held h = held(tmp.resolve("lib"));
        HeldBack.Reader howto = HeldBack.letting(h.store(), HOWTO), both = HeldBack.letting(h.store(), List.of(ContentPolicy.HOWTO, ContentPolicy.EXPLICIT));
        assertFalse(howto.report(h.s().two()) || howto.claim(h.s().claimTwo()) || howto.page(h.s().pageTwo()));
        assertTrue(both.report(h.s().two()) && both.claim(h.s().claimTwo()) && both.page(h.s().pageTwo()), "letting in more than the run did is letting in the same");
        assertFalse(HeldBack.gives(List.of(ContentPolicy.SELF_HARM), EXPLICIT), "a yes to research a question lets no material in");
    }
}
