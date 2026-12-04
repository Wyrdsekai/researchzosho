package org.researchzosho.librarian;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.researchzosho.Config;
import org.researchzosho.drive.DriveClient;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.OutputStream;
import java.io.PrintStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The quick answer and the draft check in the chat (2026-12-03, the owner: "quick and draft looks ok - do it"), on the three fronts: the
 * terminal's turn, the web app's chat and the phone page, each through the daemon on the loopback with stand-in parts for the search, the
 * pages and the model; the pages read as text, since no browser runs here. Each test pins one mechanism: the explicit words alone are
 * claimed; what a person sees, from what the reply keeps beside its words; the quoted passages kept out of what the model reads; the
 * composer's box and button, for those who may write; a draft attached and never shelved; "Research this in depth" asked as every
 * research run is; "Try again with more time" doubled; the buttons under the latest reply only; the phone's own rules; the waiting line
 * with the limit; no raw text streamed into the page; and the terminal commands' line for more time.
 */
class QuickTurnTest {

    static final ObjectMapper M = new ObjectMapper();
    static final String Q = "When was the Brooklyn Bridge opened?";
    static final String BRIDGE = QuickAnswerTest.BRIDGE;
    /** What the page holds beyond the statement: in the passage the person reads, never in what the model reads. */
    static final String BEYOND = "after fourteen years of work";

    @TempDir Path tmp;
    String home;
    LibraryStore store;
    final QuickAnswerTest.Model model = new QuickAnswerTest.Model();
    /** The stage timers of the calls: one set a call, a test makes another for the next (a ceiling that came stays come). */
    volatile QuickAnswerTest.Timers timers = new QuickAnswerTest.Timers();
    final QuickAnswerTest.Searches search = new QuickAnswerTest.Searches();
    final AtomicLong clock = new AtomicLong(1_000);
    /** The ceiling each quick answer's parts were made for, in milliseconds. */
    final List<Long> ceilings = new CopyOnWriteArrayList<>();

    @BeforeEach void setUp() throws Exception {
        home = System.getProperty("user.home");
        System.setProperty("user.home", tmp.resolve("home").toString());
        Files.createDirectories(tmp.resolve("home"));
        QuietHome.quiet(tmp.resolve("home"));
        Config.invalidate();
        store = new LibraryStore(tmp.resolve("lib")); store.init();
        model.answer = "The Brooklyn Bridge opened on May 24, 1883 [1].";
        QuickTurn.PARTS = (e, q, l) -> { ceilings.add(l.ceilingMs()); return parts(); };
        QuickTurn.CHECK_PARTS = (e, l) -> new Verify.Parts(model, QuickAnswerTest.pages(), page -> null, timers, () -> clock.addAndGet(5), new Semaphore(2));
    }

    @AfterEach void tearDown() {
        QuickTurn.PARTS = null; QuickTurn.CHECK_PARTS = null;
        System.setProperty("user.home", home); Config.invalidate(); Chrome.clear();
    }

    QuickAnswer.Parts parts() {
        return new QuickAnswer.Parts(model, search, QuickAnswerTest.pages(), page -> null, timers, () -> clock.addAndGet(5), new Semaphore(2), q -> ContentOffer.Harm.NONE);
    }

    /** The chat's model: it answers every line in words, and keeps what it was sent. */
    static final class Answering implements Researcher.Drive {
        final List<String> sent = new CopyOnWriteArrayList<>();
        @Override public ObjectNode chat(ArrayNode messages, ArrayNode tools, int maxTokens, String toolChoice) { sent.add(messages.toString()); return M.createObjectNode().put("role", "assistant").put("content", "the model's own answer"); }
        @Override public String classify(ArrayNode messages, int maxTokens) { return ""; }
        @Override public int contextWindow() { return 16384; }
    }

    static ObjectNode lastReply(Librarian.Session s) {
        List<ObjectNode> ms = s.messages();
        for (int i = ms.size() - 1; i >= 0; i--) if ("assistant".equals(ms.get(i).path("role").asText()) && !ms.get(i).has("tool_calls")) return ms.get(i);
        throw new AssertionError("no reply");
    }

    // ---- the words: the explicit forms, and nothing else ----

    @Test
    void theExplicitFormsAreClaimedInEveryLanguageAndNoBareCheck() {
        for (String line : List.of("/quick " + Q, "quick: " + Q, "Quick answer: " + Q, "クイック回答：明石海峡大橋はいつ開通しましたか", "快速回答：明石海峡大桥是什么时候通车的？",
                "빠른 답변: 아카시 해협 대교는 언제 개통했나요?", "Schnellantwort: Wann wurde die Brücke eröffnet?", "réponse rapide : Quand le pont a-t-il ouvert ?",
                "respuesta rápida: ¿Cuándo se abrió el puente?", "resposta rápida: Quando a ponte abriu?", "risposta rapida: Quando è stato aperto il ponte?", "быстрый ответ: когда открыли мост?")) {
            QuickTurn.Asked a = QuickTurn.parse(line);
            assertNotNull(a, line);
            assertEquals(QuickTurn.QUICK, a.kind(), line);
            assertFalse(a.words().isBlank(), line);
        }
        for (String line : List.of("/check It opened in 1883 [1].", "check this draft: It opened in 1883 [1].", "この下書きを確認：1883年に開通した[1]。", "核对草稿：1883年通车[1]。",
                "проверь этот черновик: Мост открыли в 1883 году [1].", "vérifie ce brouillon : Le pont a ouvert en 1883 [1].", "check this draft")) {
            QuickTurn.Asked a = QuickTurn.parse(line);
            assertNotNull(a, line);
            assertEquals(QuickTurn.CHECK, a.kind(), line);
        }
        // the owner's rule: no bare "check:", and a quick answer is never read from the shape of a line
        for (String line : List.of("check: is the ferry running today?", "a quick question: when did the ferry stop?", "Quickly, when did the ferry stop?", "can you check this draft for me later?",
                "Check the draft I sent yesterday", "クイックな質問です。フェリーはいつ止まりましたか", "Schnell eine Frage: wann fährt die Fähre?", "vérifie ce document : il est faux",
                "检查这份草稿：它错了", "быстрее бы ответ: когда паром?", "research this in depth", "try again with more time", "/quickly what is it")) assertNull(QuickTurn.parse(line), line);
        // every language's own phrases are read as what they mean, and the buttons' words in every language as the buttons
        for (var f : ChatWords.files().entrySet()) {
            for (String p : f.getValue().get("quick.ask")) assertEquals(QuickTurn.QUICK, QuickTurn.parse(p.replace("{what}", "x y")).kind(), f.getKey() + ": " + p);
            for (String p : f.getValue().get("check.ask")) assertEquals(QuickTurn.CHECK, QuickTurn.parse(p.replace("{what}", "x y")).kind(), f.getKey() + ": " + p);
        }
        for (String code : ChatWords.CODES) {
            Chrome c = Chrome.in(code);
            assertTrue(ChatWords.whole("quick.deeper", c.t("Research this in depth")), code + ": the button's own words are its words");
            assertTrue(ChatWords.whole("quick.again", c.t("Try again with more time")), code);
        }
    }

    @Test
    void aDraftsStatementIsShownInItsOwnWordsWithoutItsCitationsMarkup() {
        // seen on the real page (2026-12-03): "✓ The Brooklyn Bridge opened on May 24, 1883 ([Wikipedia](https://en.wikipedia.org/wiki/Brooklyn_Bridge)", cut mid-bracket
        assertEquals("The Brooklyn Bridge opened on May 24, 1883", QuickTurn.plain("The Brooklyn Bridge opened on May 24, 1883 ([Encyclopedia](https://encyclopedia.example/wiki/Brooklyn_Bridge)"));
        assertEquals("The Brooklyn Bridge opened on May 24, 1883.", QuickTurn.plain("The Brooklyn Bridge opened on May 24, 1883 ([Encyclopedia](https://encyclopedia.example/wiki/Brooklyn_Bridge))."));
        assertEquals("Mercury has no moons.", QuickTurn.plain("Mercury has no moons ([Encyclopedia](https://encyclopedia.example/wiki/Mercury_(planet)))."));
        assertEquals("The bridge crosses the East River.", QuickTurn.plain("The [bridge](https://encyclopedia.example/brooklyn-bridge) crosses the East River."));
        assertEquals("It opened in 1883.", QuickTurn.plain("It opened in 1883 (https://encyclopedia.example/brooklyn-bridge)."));
        assertEquals("It opened in 1883.", QuickTurn.plain("It opened in 1883 https://encyclopedia.example/brooklyn-bridge."), "an address alone");
        assertEquals("The Brooklyn Bridge opened on May 24, 1883 [1].", QuickTurn.plain("The Brooklyn Bridge opened on May 24, 1883 [1]."), "a source's number stays: it is the page listed");
        assertEquals("明石海峡大橋は1998年に開通した。", QuickTurn.plain("明石海峡大橋は1998年に開通した（[百科事典](https://encyclopedia.example/akashi)）。"));
    }

    // ---- the terminal: the turn, what it prints, what the model reads ----

    @Test
    void aQuickAnswerInTheTerminalIsTheLibrarysTurnAndTheModelNeverReadsThePagesPassages() throws Exception {
        Librarian.Session s = Librarian.Session.open(store);
        Answering chat = new Answering();
        Librarian lib = new Librarian(store, chat, Librarian.person(), s);
        assertNull(ChatCommands.reply(store, Librarian.person(), "terminal", "/quick " + Q, false, null), "the chat's commands let it through to the turn");
        String printed = lib.say("/quick " + Q, "/quick " + Q);
        assertTrue(printed.startsWith("✓ The Brooklyn Bridge opened on May 24, 1883 [1].\n    “The Brooklyn Bridge opened on May 24, 1883, " + BEYOND + "” (1)"), printed);
        assertTrue(printed.contains("\n3 pages read · ") && printed.contains(" · at no cost"), printed);
        assertTrue(printed.endsWith("For more, say “Research this in depth”."), printed);
        assertTrue(chat.sent.isEmpty(), "the chat's model was not asked");
        ObjectNode user = s.messages().get(0), reply = lastReply(s);
        assertEquals(Q, user.path("content").asText());
        assertEquals("quick", user.path("ask").asText());
        assertEquals("library", reply.path("by").asText());
        assertTrue(reply.path(QuickTurn.RECORD).path("result").path("claims").size() == 1, reply.toString());
        assertFalse(reply.path("content").asText().contains(BEYOND), "what the model reads holds no passage of a page: " + reply.path("content").asText());
        assertTrue(reply.path("content").asText().contains("https://encyclopedia.example/brooklyn-bridge"), "the page's address, which the model may open later");
        // the next turn goes to the model: what it is sent holds the statement and never the page's passage
        lib.say("thank you", "thank you");
        assertEquals(1, chat.sent.size());
        assertTrue(chat.sent.get(0).contains("The Brooklyn Bridge opened on May 24, 1883 [1]."), chat.sent.get(0));
        assertFalse(chat.sent.get(0).contains(BEYOND), chat.sent.get(0));
    }

    @Test
    void researchThisInDepthIsAskedAsEveryResearchRunAndItsYesFilesIt() throws Exception {
        Librarian.Session s = Librarian.Session.open(store);
        Answering chat = new Answering();
        Librarian lib = new Librarian(store, chat, Librarian.person(), s);
        assertEquals("the model's own answer", lib.say("Research this in depth", "Research this in depth"), "with no quick answer before it, the words are the model's");
        lib.say("/quick " + Q, "/quick " + Q);
        String asked = lib.say("Research this in depth", "Research this in depth");
        assertTrue(asked.startsWith("Research “" + Q + "” in depth? A research run reads many more sources and checks every figure;"), asked);
        assertTrue(asked.contains("Exactly: library_research question=\"" + Q + "\"") && asked.endsWith("Start it? (yes or no)"), asked);
        assertTrue(lib.waitingForAnswer(), "the question waits, as a run the model asks for does");
        int before = chat.sent.size();
        lib.say("what would it cost on a better model", "what would it cost on a better model");   // neither yes nor no: nothing is done, and the model is not told it proposed it
        assertTrue(chat.sent.size() > before);
        assertFalse(chat.sent.get(chat.sent.size() - 1).contains("what you proposed was not done"), "the library's own question was never the model's");
        assertTrue(new Jobs(store, j -> "").active().isEmpty(), "nothing filed");
        lib.say("/quick " + Q, "/quick " + Q);
        lib.say("Research this in depth", "Research this in depth");
        String yes = lib.say("yes", "yes");
        List<ObjectNode> runs = new Jobs(store, j -> "").active();
        assertEquals(1, runs.size(), yes);
        assertEquals(Q, runs.get(0).path("args").path("question").asText());
        assertTrue(yes.contains("J-"), "the run's id, as every run filed from the chat is said: " + yes);
    }

    // ---- the time ran out ----

    @Test
    void whenTheTimeRanOutTheLibrarySaysSoAndTryAgainGivesItTwiceTheTimeAtMostFiveMinutes() throws Exception {
        Librarian.Session s = Librarian.Session.open(store);
        Librarian lib = new Librarian(store, new Answering(), Librarian.person(), s);
        model.answer = "The bridge is admired by visitors from many countries [1].\nThe river below it is a tidal estuary [1].";
        CountDownLatch never = new CountDownLatch(1);
        AtomicBoolean once = new AtomicBoolean();
        model.beforeJudge = () -> {   // ninety seconds pass on the call's clock, and the ceiling comes while the judge reads
            if (once.compareAndSet(false, true)) clock.addAndGet(90_000);
            timers.of("ceiling").complete(null);
            try { never.await(QuickAnswerTest.BOUND_SECONDS, TimeUnit.SECONDS); } catch (InterruptedException e) { Thread.currentThread().interrupt(); throw new IllegalStateException("ended"); }
        };
        try {
            String printed = lib.say("/quick What is the Brooklyn Bridge?", "/quick What is the Brooklyn Bridge?");
            assertTrue(printed.contains("The time ran out before 2 statements could be checked."), printed + "\n" + lastReply(s));
            assertTrue(printed.endsWith("Say “Try again with more time” to give it 180 seconds, or “Research this in depth”."), printed);
            String page = Pages.transcript(store, s, 100, true);
            assertTrue(page.contains("<p>The time ran out before 2 statements could be checked.</p>"), page);
            assertTrue(page.contains("value=\"Try again with more time\"><button class=\"btn quiet\">Try again with more time</button>") && page.contains(">Research this in depth</button>"), page);
            // the second try is a quick answer on its way: the page says so while it works, with the time it now has; the research button keeps the page's own line
            assertTrue(page.contains("<form class=\"inline page-say\" method=\"post\" action=\"/chat\" data-wait=\"Searching the web and checking each statement; up to 180 seconds.\"><input type=\"hidden\" name=\"session\""), page);
            assertEquals(1, count(page, "data-wait=\""), "only Try again with more time carries a waiting line of its own: " + page);
        } finally { never.countDown(); }
        model.beforeJudge = () -> { };
        timers = new QuickAnswerTest.Timers();
        model.answer = "The Brooklyn Bridge opened on May 24, 1883 [1].";
        String again = lib.say("Try again with more time", null);   // the button's words: no go-ahead, and the same turn
        assertEquals(180_000L, ceilings.get(ceilings.size() - 1), "twice the ninety seconds it had");
        assertEquals(180, lastReply(s).path(QuickTurn.RECORD).path("seconds").asInt());
        assertTrue(again.startsWith("✓ The Brooklyn Bridge opened"), again);
        assertFalse(Pages.transcript(store, s, 100, true).contains(">Try again with more time</button>"), "it did not run out this time");
        // the doubling stops at five minutes, and a call that had them is offered no more
        ObjectNode rec = M.createObjectNode(); rec.put("seconds", 180); assertEquals(300, QuickTurn.nextSeconds(rec));
        rec.put("seconds", 300); assertEquals(0, QuickTurn.nextSeconds(rec));
        ObjectNode fifty = M.createObjectNode(); fifty.putObject("result").putObject("took_ms").put("total", 51_200); assertEquals(100, QuickTurn.nextSeconds(fifty), "fifty seconds had: a hundred");
    }

    // ---- the web app ----

    static HttpResponse<String> post(HttpClient c, String url, String form) throws Exception {
        return c.send(HttpRequest.newBuilder(URI.create(url)).header("Content-Type", "application/x-www-form-urlencoded").POST(HttpRequest.BodyPublishers.ofString(form)).build(), HttpResponse.BodyHandlers.ofString());
    }

    @Test
    void onTheWebTheBoxAsksForAQuickAnswerAndTheAnswerShowsEachStatementWithItsPassageAndItsPage() throws Exception {
        LibrarianDaemon d = LibrarianDaemon.start(store, "127.0.0.1", 0, "http://127.0.0.1:1", "none", -1);
        try {
            HttpClient c = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build();
            String base = "http://127.0.0.1:" + d.port();
            String page = c.send(HttpRequest.newBuilder(URI.create(base + "/chat?new=1")).build(), HttpResponse.BodyHandlers.ofString()).body();
            // the composer: Check this draft (shown by the page's script with a file or a web address), and Quick answer, off unless ticked
            // together at the row's end, Send never alone, and the hint a line of its own under the row (2026-12-03, the real page)
            assertTrue(page.contains("<button class=\"btn quiet\" id=\"chat-check\" name=\"check\" value=\"1\" hidden>Check this draft</button><span class=\"go\"><label class=\"pick\"><input type=\"checkbox\" name=\"quick\" value=\"1\" id=\"chat-quick\"> Quick answer</label><button class=\"btn primary\">Send</button></span></div><p class=\"hint\">Say “Find out …”"), page);
            assertTrue(page.contains("data-wait-quick=\"Searching the web and checking each statement; up to 90 seconds.\""), "the waiting line, with the most time a model of one's own gives it: " + page);
            // the page's script: the button with a file or an address, and while it is there Quick answer is not, and unticked, so a box ticked
            // before the address came sends no quick answer by surprise; one row at every width: [@ Attach] [Check this draft] [Send] (2026-12-03)
            assertTrue(Pages.CHAT_PAGE_JS.contains("function checkShown(){if(!cb)return;var on=!!(picked.length||/https?:\\/\\//i.test(inp.value));cb.hidden=!on;if(qb){if(on)qb.checked=false;qb.parentNode.hidden=on}}"), Pages.CHAT_PAGE_JS);
            assertTrue(Pages.CSS.contains("#chat-check[hidden],form.composer label.pick[hidden]{display:none}"), "the label's own display gives way to hidden");
            assertTrue(Pages.CSS.contains("form.composer .row #chat-check:not([hidden])+.go{margin-left:0}") && PhonePage.CSS.contains(".row #check:not([hidden])+.go{margin-left:0}"), "Check this draft stands beside Send");
            // the button pressed posts its own name and value; a browser whose submit event does not say which (an iPhone before iOS 15.4)
            // is told by the click, remembered until the next submit
            assertTrue(Pages.CHAT_PAGE_JS.contains("var pressed=null;form.addEventListener('click',function(ev){var b=ev.target&&ev.target.closest?ev.target.closest('button'):null;if(b&&b.form===form&&b.type==='submit')pressed=b},true);")
                    && Pages.CHAT_PAGE_JS.contains("function send(ev){ev.preventDefault();var sub=ev.submitter||(ev.target===form?pressed:null);pressed=null;if(busy)return;")
                    && Pages.CHAT_PAGE_JS.contains("if(sub&&sub.name)fd0.set(sub.name,sub.value)"), Pages.CHAT_PAGE_JS);
            // a conversation with nothing said yet is marked, for the narrow page's hint; the page's script takes the mark off at the first Send
            assertTrue(page.contains("<section class=\"conv empty\">") && Pages.CHAT_PAGE_JS.contains("conv.classList.remove('empty')"), page);
            Librarian.Session s = Librarian.Session.open(store);
            model.answer = "The Brooklyn Bridge opened on May 24, 1883 [1].\nIt is the oldest bridge in the world [1].";
            model.verdict = (sentence, source) -> sentence.contains("oldest") ? "unsupported" : "cannot-tell";
            model.passage = (sentence, source) -> sentence.contains("oldest") ? "none" : "The Brooklyn Bridge opened on May 24, 1883, " + BEYOND;
            HttpResponse<String> r = post(c, base + "/chat", PhoneStandIns.form("page", "1", "session", s.id, "say", Q, "quick", "1"));
            assertEquals(200, r.statusCode(), r.body());
            String frag = r.body();
            assertTrue(frag.contains("<div class=\"who\">You · Quick answer</div><div class=\"say\"><p>" + Q + "</p>"), frag);
            String said = c.send(HttpRequest.newBuilder(URI.create(base + "/chat?session=" + s.id)).build(), HttpResponse.BodyHandlers.ofString()).body();
            assertTrue(said.contains("<section class=\"conv\">"), "a conversation with something said is not marked empty");
            assertTrue(frag.contains("<div class=\"mark quick\"><b>From the web, checked</b>"), frag);
            assertTrue(frag.contains("<details class=\"qa-st\"><summary><span class=\"qa-sign\" title=\"shown in its page's own words\">✓</span><span class=\"qa-text\">The Brooklyn Bridge opened on May 24, 1883 [1].</span></summary><blockquote>“The Brooklyn Bridge opened on May 24, 1883, " + BEYOND + "”</blockquote><p class=\"qa-src\"><a href=\"" + BRIDGE + "\" rel=\"noreferrer\" target=\"_blank\">1 · Title of encyclopedia.example/brooklyn-bridge — encyclopedia.example</a></p></details>"), frag);
            assertTrue(frag.contains("<details class=\"qa-more\"><summary><span class=\"qa-sign\">?</span><span class=\"qa-text\">1 more statement could not be confirmed</span></summary><ul><li>It is the oldest bridge in the world [1]. <span class=\"k\">— Its page does not say this.</span></li></ul></details>"), frag);
            assertTrue(frag.contains("<p class=\"k\">3 pages read · ") && frag.contains(" · at no cost</p>"), frag);
            assertTrue(frag.contains("<input type=\"hidden\" name=\"say\" value=\"Research this in depth\"><button class=\"btn quiet\">Research this in depth</button>"), frag);
            // /quick typed is the same turn
            HttpResponse<String> typed = post(c, base + "/chat", PhoneStandIns.form("page", "1", "session", s.id, "say", "/quick " + Q));
            assertEquals(2, count(typed.body(), "<div class=\"mark quick\">"), "two quick answers");
            assertEquals(1, count(typed.body(), ">Research this in depth</button>"), "the buttons under the latest reply only");
        } finally { d.stop(); }
    }

    @Test
    void atAPhonesWidthThePageScrollsTheConversationAndTheComposerIsTheBoxAndOneRowAtTheScreensFoot() {
        // the band never shrinks under its least height, so it never paints over the composer (2026-12-03, WebKit at 390 x 664)
        assertTrue(Pages.CSS.contains(".chat-view{flex:1;min-height:6em;display:flex;flex-direction:column}.turns{flex:1;min-height:0;overflow:auto;"), Pages.CSS);
        // at a phone's width the page scrolls as a whole, with no :has, for a phone too old to know it; a short window does where the
        // browser knows :has; the composer keeps to the screen's foot, the hint shows only in an empty conversation while the box is empty,
        // and the composer's own New conversation gives way to the one in the conversation's head
        assertTrue(Pages.CSS.contains("@media (max-width:700px){body.fill{height:auto;min-height:100vh;min-height:100dvh;overflow:visible}body.fill>main{display:block}" + Pages.NARROW_CHAT + "}"), Pages.CSS);
        assertTrue(Pages.CSS.contains("@supports selector(:has(a)){@media (max-height:540px){body.fill:has(.shell.beside form.composer){height:auto;min-height:100vh;min-height:100dvh;overflow:visible}body.fill:has(.shell.beside form.composer)>main{display:block}" + Pages.NARROW_CHAT + "}}"), Pages.CSS);
        assertTrue(Pages.NARROW_CHAT.contains(".shell.beside .chat-view .turns{overflow:visible;min-height:0;max-height:none}"), Pages.NARROW_CHAT);
        assertTrue(Pages.NARROW_CHAT.contains("form.composer{position:-webkit-sticky;position:sticky;bottom:0;z-index:5;"), Pages.NARROW_CHAT);
        assertTrue(Pages.NARROW_CHAT.endsWith("form.composer .row #chat-new{display:none}form.composer p.hint{display:none}.conv.empty form.composer textarea:placeholder-shown~p.hint{display:block}"), Pages.NARROW_CHAT);
        // the echo of what was sent keeps its lines; when the page scrolls as a whole, Send brings the end of the conversation above the composer
        assertTrue(Pages.CSS.contains(".turn.you.echo .say p{white-space:pre-wrap}") && Pages.CHAT_PAGE_JS.contains("w.className='turn you echo'"), Pages.CSS);
        assertTrue(Pages.CHAT_PAGE_JS.contains("if(getComputedStyle(s).overflowY==='visible')window.scrollBy(0,s.getBoundingClientRect().bottom-(innerHeight-form.offsetHeight))"), Pages.CHAT_PAGE_JS);
        // a button with a waiting line of its own (Try again with more time) has it shown
        assertTrue(Pages.CHAT_PAGE_JS.contains("else if(f.getAttribute('data-wait'))th.textContent=f.getAttribute('data-wait');"), Pages.CHAT_PAGE_JS);
    }

    @Test
    void onATouchScreenTheReplyIsReadWithTheKeyboardDownAndFromItsStart() {
        // after a reply the cursor goes back to the box only where a mouse points: on a touch screen it brought the keyboard up over the
        // reply (Chrome on Android, 2026-12-03); then, where the page scrolls as a whole, a reply taller than the screen shows from its start
        assertTrue(Pages.CHAT_PAGE_JS.contains("end();replyInView();poll(true);if((had===document.body||(had&&had.form===form))&&!matchMedia('(pointer:coarse)').matches)inp.focus()})"), Pages.CHAT_PAGE_JS);
        assertTrue(Pages.CHAT_PAGE_JS.contains("function replyInView(){var s=box();if(!s||getComputedStyle(s).overflowY!=='visible')return;var t=s.querySelectorAll('.turn.lib');t=t[t.length-1];if(!t)return;var r=t.getBoundingClientRect();if(r.top<0)window.scrollBy(0,r.top-8)}"), Pages.CHAT_PAGE_JS);
        // the phone's page: while the keyboard is up (what shows shorter than the page by more than the browser's bars) the tab bar is out
        // of sight, not its top edge above the keyboard; with the keyboard down it is there, whether or not the box has the cursor
        assertTrue(PhonePage.CSS.contains(":root.kb #tabs{visibility:hidden}") && !PhonePage.CSS.contains(":focus) #tabs"), PhonePage.CSS);
        assertTrue(PhonePage.JS.contains("var vv=window.visualViewport;if(vv){var kb=function(){document.documentElement.classList.toggle('kb',innerHeight-vv.height*vv.scale>120)};vv.addEventListener('resize',kb);addEventListener('resize',kb);kb()}"), PhonePage.JS);
    }

    static int count(String s, String what) { int n = 0, i = 0; while ((i = s.indexOf(what, i)) >= 0) { n++; i += what.length(); } return n; }

    /** A browser's multipart body: the fields, then one file. */
    static byte[] multipart(String boundary, Map<String, String> fields, String fileName, String text) {
        StringBuilder s = new StringBuilder();
        for (var f : fields.entrySet()) s.append("--").append(boundary).append("\r\nContent-Disposition: form-data; name=\"").append(f.getKey()).append("\"\r\n\r\n").append(f.getValue()).append("\r\n");
        s.append("--").append(boundary).append("\r\nContent-Disposition: form-data; name=\"file\"; filename=\"").append(fileName).append("\"\r\nContent-Type: text/markdown\r\n\r\n").append(text).append("\r\n--").append(boundary).append("--\r\n");
        return s.toString().getBytes(StandardCharsets.UTF_8);
    }

    static long rawFiles(LibraryStore store) throws Exception {
        if (!Files.isDirectory(store.rawDir())) return 0;
        try (Stream<Path> all = Files.walk(store.rawDir())) { return all.filter(Files::isRegularFile).count(); }
    }

    @Test
    void aDraftAttachedOnTheWebIsCheckedAndNeverPutOnTheShelvesAndThePageSaysSo() throws Exception {
        LibrarianDaemon d = LibrarianDaemon.start(store, "127.0.0.1", 0, "http://127.0.0.1:1", "none", -1);
        try {
            HttpClient c = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build();
            String base = "http://127.0.0.1:" + d.port();
            Librarian.Session s = Librarian.Session.open(store);
            long shelved = rawFiles(store);
            String draft = "The Brooklyn Bridge opened on May 24, 1883 [1].\nIt is loved by everyone.\n\n[1] " + BRIDGE + "\n";
            byte[] body = multipart("----rzq", Map.of("page", "1", "session", s.id, "say", "", "check", "1"), "draft.md", draft);
            HttpResponse<String> r = c.send(HttpRequest.newBuilder(URI.create(base + "/chat")).header("Content-Type", "multipart/form-data; boundary=----rzq").POST(HttpRequest.BodyPublishers.ofByteArray(body)).build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(200, r.statusCode(), r.body());
            String frag = r.body();
            assertEquals(shelved, rawFiles(store), "nothing went onto the shelves");
            assertTrue(frag.contains("<div class=\"who\">You · Check this draft</div>") && frag.contains("<p class=\"att\"><b>@draft.md</b> checked here, not put on the shelves</p>"), frag);
            assertTrue(frag.contains("<div class=\"mark check\"><b>Your draft, checked</b>"), frag);
            assertTrue(frag.contains("<p>Of 2 statements: 1 holds, 1 cites no page.</p>"), frag);
            assertTrue(frag.contains("<summary><span class=\"qa-sign\">✓</span><span class=\"qa-text\">The Brooklyn Bridge opened on May 24, 1883 [1].</span></summary><blockquote>“"), frag);
            assertTrue(frag.contains("<p class=\"qa-st\"><span class=\"qa-sign\">—</span><span class=\"qa-text\">No source: It is loved by everyone.</span></p>"), frag);
            assertFalse(frag.contains("Research this in depth"), "a draft's check offers no research of its own");
            ObjectNode user = Librarian.Session.resume(store, s.id).messages().get(0);
            assertEquals("draft.md", user.path("content").asText(), "the person's message names the file; its text was never the words");
            // pasted after /check, the same check
            HttpResponse<String> pasted = post(c, base + "/chat", PhoneStandIns.form("page", "1", "session", s.id, "say", "/check " + draft));
            assertEquals(2, count(pasted.body(), "<div class=\"mark check\">"), pasted.body());
        } finally { d.stop(); }
    }

    @Test
    void aMemberWhoMayOnlyReadSeesNoControlAndIsToldWhyInASentence() throws Exception {
        Patrons.set(store, "did:key:reader", "A reader", Patrons.Level.read);
        Patrons.Patron reader = new Patrons.Patron("did:key:reader", "A reader", "http");
        Librarian.Session s = Librarian.Session.open(store, reader);
        String conv = Pages.conv(store, new LibraryProtocol(store), reader, s, false);
        assertFalse(conv.contains("name=\"quick\"") || conv.contains("chat-check") || conv.contains("data-wait-quick"), conv);
        String owner = Pages.conv(store, new LibraryProtocol(store), Librarian.person(), Librarian.Session.open(store), false);
        assertTrue(owner.contains("name=\"quick\"") && owner.contains("chat-check"), "the control: the same page for one who may write");
        String said = new Librarian(store, new Answering(), reader, s).say("/quick " + Q, "/quick " + Q);
        assertEquals(QuickTurn.WRITERS, said);
        assertTrue(ceilings.isEmpty(), "nothing was searched or spent");
    }

    // ---- the phone page ----

    @Test
    void onThePhoneTheBoxAndTheCommandAskTheSameAndThePhonesMonthIsHeld(@TempDir Path phoneTmp) throws Exception {
        try (PhoneStandIns s = new PhoneStandIns(phoneTmp)) {
            String cookie = s.pair("pixel");
            String html = s.get(s.door(), "/m", cookie).body();
            assertTrue(html.contains("<button class=\"quiet\" id=\"check\" name=\"check\" value=\"1\" hidden></button><span class=\"go\"><label class=\"pick\"><input type=\"checkbox\" name=\"quick\" value=\"1\"> <span id=\"quick-word\"></span></label><button class=\"primary\" id=\"send\"></button></span></div>"), html);
            assertTrue(html.contains("&quot;quick&quot;:&quot;Quick answer&quot;") && html.contains("&quot;check&quot;:&quot;Check this draft&quot;"), "the words, from the page's data: " + html);
            // the same on the phone: [Picture] [Check this draft] [Send] while the box holds a web address, Quick answer unticked
            assertTrue(PhonePage.JS.contains("function checkShown(){var on=/https?:\\/\\//i.test(ta.value),q=$('say').querySelector('[name=quick]');$('check').hidden=!on;if(on)q.checked=false;q.parentNode.hidden=on}"), PhonePage.JS);
            // the button pressed posts its own name and value, told by the click where the submit event does not say it (before iOS 15.4)
            assertTrue(PhonePage.JS.contains("if(b&&b.type==='submit')pressed=b},true);")
                    && PhonePage.JS.contains("$('say').addEventListener('submit',function(ev){ev.preventDefault();var sub=ev.submitter||pressed;pressed=null;var fd=new FormData($('say'));if(sub&&sub.name)fd.set(sub.name,sub.value);"), PhonePage.JS);
            // the box is emptied on Send, once, and what is typed while the answer is on its way stays when it comes; a message not taken is put back
            assertEquals(1, count(PhonePage.JS, "$('say').reset()"), PhonePage.JS);
            assertTrue(PhonePage.JS.contains("c.appendChild(me);c.appendChild(th);if(fromBox){$('say').reset();$('pics').textContent='';checkShown()}window.scrollTo(0,document.documentElement.scrollHeight);"), PhonePage.JS);
            assertTrue(PhonePage.JS.indexOf("if(fromBox){$('say').reset();") < PhonePage.JS.indexOf("post('/m/ask',fd)"), "emptied before it is sent");
            assertTrue(PhonePage.JS.contains(".then(function(j){clearInterval(lt);busy=false;checkShown();put(j);runs(false)})"), "the reply leaves the box as it is");
            assertTrue(PhonePage.JS.contains("if(fromBox&&!ta.value.trim()){ta.value=shown||'';checkShown()}"), PhonePage.JS);
            // after Send the page shows the words sent, in their own lines, and the waiting line at the foot of the screen; a button's own waiting line is used
            assertTrue(PhonePage.JS.contains("window.scrollTo(0,document.documentElement.scrollHeight);") && PhonePage.JS.contains("me.className='turn you echo'") && PhonePage.CSS.contains(".turn.you.echo{white-space:pre-wrap}"), PhonePage.JS);
            assertTrue(PhonePage.JS.contains("send(new FormData(f),f.querySelector('[name=say]').value,f.getAttribute('data-wait')||'',false)") && PhonePage.JS.contains("waits.quick?waits.quick:wait||W.thinking"), PhonePage.JS);
            JsonNode j = s.ask(cookie, null, Q);
            String session = j.path("session").asText();
            assertEquals("Done.", s.lastReply(cookie, session), "an ordinary message: the chat as before");
            HttpResponse<String> r = s.post(s.door(), "/m/ask", cookie, PhoneStandIns.form("session", session, "say", Q, "quick", "1"));
            assertEquals(200, r.statusCode(), r.body());
            JsonNode conv = M.readTree(r.body());
            assertTrue(conv.path("html").asText().contains("<div class=\"mark quick\"><b>From the web, checked</b>"), conv.path("html").asText());
            assertTrue(conv.path("html").asText().contains("action=\"/m/ask\"") && conv.path("html").asText().contains(">Research this in depth</button>"), "the button posts to the phone's own call");
            assertEquals("Searching the web and checking each statement; up to 90 seconds.", conv.path("waits").path("quick").asText());
            JsonNode typed = s.ask(cookie, session, "/quick " + Q);
            assertEquals(2, count(typed.path("html").asText(), "<div class=\"mark quick\">"), "/quick from the phone is no refused command");
            // the phone's month: a paid model at a cap of nothing is said in the phone's own sentence, and nothing is searched
            ModelEntries.Entry paid = PhoneCapTest.paid(s, "sonnet", "3/15");
            ModelEntries.put(ModelEntries.DEFAULT, paid.drive(), paid.model(), "3/15", null, null, null);
            Phones.cap("pixel", 0);
            int asked = ceilings.size();
            String other = s.ask(cookie, null, "/quick " + Q).path("session").asText();
            assertTrue(s.lastReply(cookie, other).contains("This phone may not use a paid model"), s.lastReply(cookie, other));
            assertEquals(asked, ceilings.size(), "no quick answer was started");
        }
    }

    // ---- what streams while it works ----

    @Test
    void theQuickAnswersOwnModelCallsStreamNothingIntoThePagesLiveBox() throws Exception {
        List<Boolean> streamed = new CopyOnWriteArrayList<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", x -> {
            byte[] in = x.getRequestBody().readAllBytes();
            String out = "{}";
            if (x.getRequestURI().getPath().endsWith("/chat/completions")) {
                streamed.add(M.readTree(in).path("stream").asBoolean(false));
                out = "{\"choices\":[{\"index\":0,\"finish_reason\":\"stop\",\"message\":{\"role\":\"assistant\",\"content\":\"The Brooklyn Bridge opened on May 24, 1883 [1].\"}}],\"usage\":{\"prompt_tokens\":10,\"completion_tokens\":5}}";
            }
            byte[] b = out.getBytes(StandardCharsets.UTF_8);
            x.getResponseHeaders().set("Content-Type", "application/json");
            x.sendResponseHeaders(200, b.length);
            try (OutputStream o = x.getResponseBody()) { o.write(b); }
        });
        server.start();
        LibrarianDaemon d = LibrarianDaemon.start(store, "127.0.0.1", 0, "http://127.0.0.1:1", "none", -1);
        try {
            Researcher.Drive real = Researcher.drive(new DriveClient("http://127.0.0.1:" + server.getAddress().getPort(), "stand-in"));
            QuickTurn.PARTS = (e, q, l) -> new QuickAnswer.Parts(real, search, QuickAnswerTest.pages(), page -> null, timers, () -> clock.addAndGet(5), new Semaphore(2), x -> ContentOffer.Harm.NONE);
            Librarian.Session s = Librarian.Session.open(store);
            Pages.liveTurn(d, store, Librarian.person(), new HashMap<>(Map.of("session", s.id, "say", Q, "quick", "1")));
            assertFalse(streamed.isEmpty(), "the quick answer asked the model");
            assertFalse(streamed.contains(true), "every call it made asked for no stream: " + streamed);
            JsonNode live = Pages.chatLive(store, Librarian.person(), s.id);
            assertEquals("", live.path("text").asText(), "nothing of the model's raw text reached the page's live box");
            assertFalse(live.path("streamed").asBoolean());
            assertTrue(lastReply(Librarian.Session.resume(store, s.id)).path(QuickTurn.RECORD).isObject());
        } finally { d.stop(); server.stop(0); }
    }

    // ---- the waiting line, and the terminal commands ----

    @Test
    void theWaitingLineSaysTheMostTimeTheConversationsModelGivesIt() throws Exception {
        Librarian.Session s = Librarian.Session.open(store);
        assertEquals("Searching the web and checking each statement; up to 90 seconds.", QuickTurn.waiting(store, s, QuickTurn.QUICK));
        Config.set("RESEARCHZOSHO_DRIVE", "https://openrouter.ai/api/v1");
        assertEquals("Reading the pages your draft cites and checking each statement; up to 50 seconds.", QuickTurn.waiting(store, s, QuickTurn.CHECK));
        Config.set(QuickAnswer.SECONDS, "40");
        assertEquals("Searching the web and checking each statement; up to 40 seconds.", QuickTurn.waiting(store, s, QuickTurn.QUICK));
        Chrome.here("ja");
        assertEquals("ウェブを検索し、一文ずつ確認しています。最長 40 秒です。", QuickTurn.waiting(store, s, QuickTurn.QUICK));
    }

    @Test
    void theTerminalCommandsSayTheWholeCommandForMoreTimeWhenTheTimeRanOut() throws Exception {
        ObjectNode ran = M.createObjectNode();
        ran.put("shape", 1).put("question", Q).put("answer", "").put("said", QuickAnswer.SAID_NOT_WRITTEN);
        ran.putArray("claims"); ran.putArray("sources"); ran.putArray("open"); ran.putObject("checked").put("claims", 0);
        ran.putObject("deeper").put("tool", "library_research").put("said", QuickAnswer.DEEPER_SAID).putObject("arguments").put("question", Q);
        Remote.Caller caller = new Remote.Caller() {
            @Override public JsonNode post(String route, ObjectNode body) { return ran; }
            @Override public JsonNode get(String routeAndQuery) { throw new UnsupportedOperationException(); }
        };
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        PrintStream out = new PrintStream(o, true, StandardCharsets.UTF_8), err = new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8);
        Remote.quick(new String[]{"researchzosho", "quick", Q}, out, err, caller);
        assertTrue(o.toString(StandardCharsets.UTF_8).endsWith("To give it more time: researchzosho quick '" + Q + "' --seconds 180\n"), o.toString(StandardCharsets.UTF_8));
        o.reset();
        Remote.quick(new String[]{"researchzosho", "quick", Q, "--seconds", "120", "--model", "kimi"}, out, err, caller);
        assertTrue(o.toString(StandardCharsets.UTF_8).endsWith("To give it more time: researchzosho quick '" + Q + "' --model kimi --seconds 240\n"), o.toString(StandardCharsets.UTF_8));
        o.reset();
        Remote.quick(new String[]{"researchzosho", "quick", Q, "--seconds", "300"}, out, err, caller);
        assertFalse(o.toString(StandardCharsets.UTF_8).contains("To give it more time"), "it had the most already: the research run is the next step");
        // a draft's check that ran out on one statement
        ObjectNode checked = M.createObjectNode();
        checked.put("shape", 1);
        ObjectNode c = checked.putArray("claims").addObject(); c.put("text", "It opened in 1883 [1]."); c.putArray("sources").add(1); c.put("check", "not_checked").put("why", ClaimCheck.TIME_RAN_OUT);
        checked.putArray("sources").addObject().put("n", 1).put("url", BRIDGE).put("read", true);
        checked.putObject("checked").put("claims", 1).put("not_checked", 1);
        Remote.Caller checks = new Remote.Caller() {
            @Override public JsonNode post(String route, ObjectNode body) { return checked; }
            @Override public JsonNode get(String routeAndQuery) { throw new UnsupportedOperationException(); }
        };
        Path draft = tmp.resolve("draft.md"); Files.writeString(draft, "It opened in 1883 [1].\n\n[1] " + BRIDGE + "\n");
        o.reset();
        Remote.verify(new String[]{"researchzosho", "verify", draft.toString()}, out, err, checks, new ByteArrayInputStream(new byte[0]));
        assertTrue(o.toString(StandardCharsets.UTF_8).endsWith("To give it more time: researchzosho verify '" + draft + "' --seconds 180\n"), o.toString(StandardCharsets.UTF_8));
    }

    @Test
    void theChatsHelpNamesBoth() {
        String help = ChatCommands.help(store, null);
        assertTrue(help.contains("/quick and a question, for a quick answer from the web") && help.contains("/check with a draft attached or pasted after it"), help);
    }
}
