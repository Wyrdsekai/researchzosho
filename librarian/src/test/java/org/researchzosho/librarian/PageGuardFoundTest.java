package org.researchzosho.librarian;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.researchzosho.Config;
import org.researchzosho.drive.ContentJudge;
import org.researchzosho.drive.PageGuard;
import org.researchzosho.tools.ContentPolicy;
import org.researchzosho.tools.Fetch;
import org.researchzosho.tools.PageCheck;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.time.Duration;

import static org.junit.jupiter.api.Assertions.*;

/**
 * A guard the library finds by itself (2026-12-03), with no page_guard setting: the one its model server lists, the one this machine's
 * model server lists (beside a hosted model), the one the helpers machine serves. page_guard_drive off turns it off, half a setting finds
 * nothing, a server is looked at once in five minutes and a hosted one never. Servers of the test's own on 127.0.0.1; the library's own
 * drive is one of them, so nothing reaches any other server.
 */
class PageGuardFoundTest {
    static final ObjectMapper M = new ObjectMapper();
    static final String HTML = "<html><head><title>Harbour works</title></head><body><p>The harbour was dredged in the spring, and the quay was rebuilt in stone.</p></body></html>";

    @TempDir Path tmp;
    String realHome;
    final List<Server> servers = new ArrayList<>();
    final LongHolder now = new LongHolder();
    final Function<String, ModelServer.Served> realList = GuardFound.LIST;
    final Predicate<String> realAnother = GuardFound.ANOTHER_MACHINE;
    final Supplier<GuardFound.Seen> realHelpers = GuardFound.HELPERS;
    final AtomicInteger looks = new AtomicInteger();

    static final class LongHolder { final AtomicLong v = new AtomicLong(1_000_000); }

    @BeforeEach void scratchHome() throws Exception {
        realHome = System.getProperty("user.home");
        Files.createDirectories(tmp.resolve("home"));
        System.setProperty("user.home", tmp.resolve("home").toString());
        Config.invalidate();
        ContentJudge.use(null);
        GuardFound.forget(); Helpers.forget(); PageGuard.forgetRests();
        GuardFound.NOW = now.v::get;
        GuardFound.LIST = base -> { looks.incrementAndGet(); return realList.apply(base); };
        // the stand-ins listen on this machine's loopback; here they stand for another machine of the person's network, which is asked
        GuardFound.ANOTHER_MACHINE = base -> (base.startsWith("http://127.0.0.1:") && !base.equals(ModelServer.URL)) || realAnother.test(base);
    }

    /** The looks under way waited for, on their own ending; a minute is room for a machine under load, and a look not ended by then fails here, not later as a guard not found. */
    static void settle() { assertTrue(GuardFound.settle(Duration.ofSeconds(60)), "the looks under way ended within a minute"); }

    @AfterEach void back() {
        for (Server s : servers) s.close();
        System.setProperty("user.home", realHome);
        Config.invalidate();
        ContentJudge.use(null);
        GuardFound.NOW = System::currentTimeMillis; GuardFound.LIST = realList; GuardFound.ANOTHER_MACHINE = realAnother; GuardFound.HELPERS = realHelpers;
        GuardFound.forget(); Helpers.forget(); PageGuard.forgetRests();
    }

    /** A model server of the test's own: it lists {@code ids}, answers a completion for "guard" with the guard's safe and any other with "no". */
    final class Server implements AutoCloseable {
        final HttpServer server;
        final List<String[]> chats = new CopyOnWriteArrayList<>();   // {model, the Authorization header, the path}
        volatile List<String> ids = List.of("large-model");
        volatile String health = null;   // a helpers front's /health, when set
        Server() throws IOException {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/", this::handle);
            server.start();
            servers.add(this);
        }
        String url() { return "http://127.0.0.1:" + server.getAddress().getPort(); }
        private void handle(HttpExchange x) throws IOException {
            try (x) {
                String path = x.getRequestURI().getPath(), out;
                String body = new String(x.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                if (path.endsWith("/chat/completions")) {
                    JsonNode b = M.readTree(body);
                    String model = b.path("model").asText();
                    chats.add(new String[]{model, String.valueOf(x.getRequestHeaders().getFirst("Authorization")), path});
                    ObjectNode o = M.createObjectNode();
                    o.putArray("choices").addObject().put("index", 0).put("finish_reason", "stop").putObject("message").put("role", "assistant").put("content", model.equals("guard") ? "Safety: Safe\nCategories: None" : "no");
                    o.putObject("usage").put("prompt_tokens", 50).put("completion_tokens", 6);
                    out = o.toString();
                } else if (path.endsWith("/models")) { ObjectNode o = M.createObjectNode(); ArrayNode d = o.putArray("data"); for (String id : ids) d.addObject().put("id", id); out = o.toString(); }
                else if (path.equals("/health") && health != null) out = health;
                else if (path.equals("/props")) out = "{\"default_generation_settings\":{\"n_ctx\":16384,\"params\":{}},\"total_slots\":4}";
                else out = "{}";
                byte[] bytes = out.getBytes(StandardCharsets.UTF_8);
                x.getResponseHeaders().set("Content-Type", "application/json");
                x.sendResponseHeaders(200, bytes.length);
                x.getResponseBody().write(bytes);
            }
        }
        long asked(String model) { return chats.stream().filter(c -> c[0].equals(model)).count(); }
        @Override public void close() { server.stop(0); }
    }

    static Fetch.Result page(int n) { return new Fetch.Result("https://example.org/harbour-" + n, 200, HTML.getBytes(StandardCharsets.UTF_8), "text/html", null); }

    void drive(Server s) throws IOException { Config.set("RESEARCHZOSHO_DRIVE", s.url()); Config.set("RESEARCHZOSHO_MODEL", "large-model"); Config.invalidate(); }

    @Test
    void aGuardTheModelServerListsIsUsedWithNoSettingAndOffTurnsItOff() throws Exception {
        assertTrue(PageGuard.USE_FOUND, "the owner's rule: the default lands where the install points");
        Server model = new Server();
        model.ids = List.of("large-model", "guard", "embed");
        drive(model);
        ContentJudge judge = ContentJudge.pages(model.url(), "large-model");   // a run's page judge, made at its start, before any look answered
        assertNull(PageGuard.configured(model.url()), "a run never waits on the look: none is known until it answers");
        settle();
        PageGuard g = PageGuard.configured(model.url());
        assertNotNull(g);
        assertEquals(GuardFound.ON_MODEL_SERVER, g.where()); assertEquals(model.url(), g.client().baseUrl()); assertEquals("guard", g.client().model());
        // a page: the guard asked on the model server by its name there, the two questions spared, the question about a child on the model
        assertTrue(PageCheck.check(page(1), ContentPolicy.run(List.of(), judge, null), "").kept());
        assertEquals(1, model.asked("guard"), "the judge made before the guard was found asks it at the next page");
        assertTrue(model.asked("large-model") >= 1);
        assertEquals("Pages are screened first by the guard model beside the model, at " + model.url() + ".", LibrarianCli.guardStatus());
        // off: taken by the setting (an address, or off), no guard, and nothing looked at
        assertEquals("", Settings.refuse(Settings.named("page_guard_drive"), "off"));
        Config.set(PageGuard.DRIVE, "off"); Config.invalidate(); GuardFound.forget();
        int before = looks.get();
        assertNull(PageGuard.configured(model.url()));
        assertEquals(before, looks.get(), "off: nothing is asked");
        assertEquals("The guard model is off (page_guard_drive off), so the model checks every page alone.", LibrarianCli.guardStatus());
        // half a setting: an address with no model's name names nothing, and nothing else is looked for
        Config.set(PageGuard.DRIVE, "http://127.0.0.1:9"); Config.invalidate();
        assertNull(PageGuard.configured(model.url()));
        assertEquals(before, looks.get());
        // both set: that one, whatever the model server lists
        Config.set(PageGuard.MODEL, "other-guard"); Config.invalidate();
        assertEquals("other-guard", PageGuard.configured(model.url()).client().model());
    }

    @Test
    void aServerIsLookedAtOnceInFiveMinutesAndOneThatIsAwayIsNotWaitedFor() throws Exception {
        Server model = new Server();
        model.ids = List.of("large-model", "guard");
        drive(model);
        PageGuard.configured(model.url());
        settle();
        assertNotNull(PageGuard.configured(model.url()));
        assertNotNull(PageGuard.configured(model.url()));
        assertEquals(1, looks.get(), "one look for all of them");
        now.v.addAndGet(GuardFound.KEPT_MS);
        model.ids = List.of("large-model");   // the guard was taken out there
        assertNotNull(PageGuard.configured(model.url()), "the last look's answer stands while the next one is made");
        settle();
        assertNull(PageGuard.configured(model.url()));
        assertEquals(2, looks.get(), "looked again after five minutes, and found none");
        // away: none, and kept so for five minutes
        Server gone = new Server();
        String at = gone.url();
        gone.close();
        drive(gone);
        assertNull(PageGuard.configured(at));
        settle();
        int after = looks.get();
        assertNull(PageGuard.configured(at));
        settle();
        assertEquals(after, looks.get(), "a server that did not answer is not asked again for five minutes");
    }

    @Test
    void aHostedServiceIsNeverAskedAndThisMachinesOwnGuardIsFoundBesideAHostedModel() throws Exception {
        assertNull(GuardFound.askable("https://openrouter.ai/api/v1"));
        assertNull(GuardFound.askable("http://example.com:8211"), "a host out on the internet");
        assertEquals("http://192.168.1.20:8211", GuardFound.askable("http://192.168.1.20:8211/v1"));
        assertNull(GuardFound.askable("http://localhost:8211"), "this machine's own: read from its config file, never asked");
        Config.set("RESEARCHZOSHO_DRIVE", "https://openrouter.ai/api/v1"); Config.invalidate();
        // `model install --guard` set the guard up on this machine: its config has it, and the look finds it at the proxy's address
        Files.createDirectories(ModelServer.dir());
        Files.writeString(ModelServer.dir().resolve("config.yaml"), "models:\n  \"guard\":\n    cmd: x\ngroups:\n" + ModelServer.guardGroup());
        List<String> asked = new ArrayList<>();
        GuardFound.LIST = base -> { asked.add(base); return base.equals(ModelServer.URL) ? new ModelServer.Served(List.of("guard"), null) : null; };
        PageGuard g = PageGuard.configured("https://openrouter.ai/api/v1");
        assertNotNull(g);
        assertEquals(GuardFound.ON_THIS_MACHINE, g.where()); assertEquals(ModelServer.URL, g.client().baseUrl());
        assertEquals(List.of(), asked, "nothing asked over the network: the hosted service never, this machine's model server by its config file");
        assertEquals("Pages are screened first by the guard model on this machine's card, at " + ModelServer.URL + ".", LibrarianCli.guardStatus());
    }

    @Test
    void aLookStillGoingWhenTheLooksAreForgottenNeitherHoldsTheNextLookNorLeavesItsAnswer() throws Exception {
        // a look of the helpers machine, slow, started before forget(): an earlier test's, or the library's before model install --guard
        // forgot what was found. Until 2026-12-03 its future held the next look off, and its answer "none" was kept after the forget
        CountDownLatch slow = new CountDownLatch(1), started = new CountDownLatch(1);
        GuardFound.HELPERS = () -> { started.countDown(); try { slow.await(30, TimeUnit.SECONDS); } catch (InterruptedException e) { Thread.currentThread().interrupt(); } return null; };
        assertNull(GuardFound.find(null));
        assertTrue(started.await(10, TimeUnit.SECONDS), "the slow look began");
        GuardFound.forget();
        GuardFound.HELPERS = () -> new GuardFound.Seen("http://127.0.0.1:9/guard", GuardFound.Seen.LISTS);   // the helpers machine serves a guard now
        assertNull(GuardFound.find(null), "a look of its own begins: nothing known yet");
        slow.countDown();   // the old look ends, with none
        assertTrue(GuardFound.settle(Duration.ofSeconds(60)), "the looks under way ended");
        PageGuard.Found f = GuardFound.find(null);
        assertNotNull(f, "the new look's answer, not the old one's");
        assertEquals(GuardFound.ON_HELPERS, f.where());
    }

    @Test
    void aLookThatEndsAtOnceIsKeptAndNeverBreaksTheFind() {
        // a look with nothing to ask (no helpers machine set) can end before its caller has gone on. Until 2026-12-03 it then gave up its
        // place from inside its own putting, which the map refuses: the look's future failed, stayed in its place for as long as the
        // program ran, held every later look of its key off, and made every wait for the looks end at once
        for (int i = 0; i < 2000; i++) assertEquals("", GuardFound.known("instant-" + i, false, () -> GuardFound.Seen.none(GuardFound.Seen.NOT_ASKED)).at());
        assertTrue(GuardFound.settle(Duration.ofSeconds(60)), "every look ended, none failed");
        for (int i = 0; i < 2000; i++) assertEquals("", GuardFound.known("instant-" + i, false, () -> { throw new IllegalStateException("asked again"); }).at(), "kept: not looked at again");
        assertTrue(GuardFound.settle(Duration.ofSeconds(60)));
    }

    @Test
    void theHelpersMachinesGuardIsFoundAndItsRequestsCarryTheSecret() throws Exception {
        Server model = new Server(), helpers = new Server();
        drive(model);   // lists no guard
        helpers.health = "{\"version\":\"9.9.9\",\"helpers\":{\"guard\":\"answering\"}}";
        Config.set(Helpers.HELPERS, helpers.url()); Config.set(Helpers.SECRET_NAME, "s3cret"); Config.invalidate();
        assertNull(PageGuard.configured(model.url()));
        settle();
        PageGuard g = PageGuard.configured(model.url());
        assertNotNull(g);
        assertEquals(GuardFound.ON_HELPERS, g.where()); assertEquals(helpers.url() + "/guard", g.client().baseUrl());
        assertTrue(PageCheck.check(page(2), ContentPolicy.run(List.of(), ContentJudge.pages(model.url(), "large-model"), null), "").kept());
        String[] sent = helpers.chats.get(0);
        assertEquals("guard", sent[0]); assertEquals("Bearer s3cret", sent[1]); assertEquals("/guard/v1/chat/completions", sent[2]);
        assertEquals(0, model.asked("guard"));
        assertEquals("Pages are screened first by the guard model the helpers machine serves, at " + helpers.url() + "/guard.", LibrarianCli.guardStatus());
    }

    @Test
    void workThatReadsPagesKeepsTheGuardLoadedWithTheModel() throws Exception {
        Server model = new Server();
        model.ids = List.of("large-model", "guard");
        drive(model);
        PageGuard.configured(model.url());
        settle();
        List<String> research = ModelsAwake.forWork("research", model.url(), "large-model").stream().map(t -> t.base() + " " + t.model()).toList();
        assertTrue(research.contains(model.url() + " large-model") && research.contains(model.url() + " guard"), "held with the model: " + research);
        List<String> translation = ModelsAwake.forWork(Translation.JOB_KIND, model.url(), "large-model").stream().map(t -> t.base() + " " + t.model()).toList();
        assertFalse(translation.contains(model.url() + " guard"), "a translation reads no pages: " + translation);
        Config.set(PageGuard.DRIVE, "off"); Config.invalidate();
        assertFalse(ModelsAwake.forWork("research", model.url(), "large-model").stream().anyMatch(t -> "guard".equals(t.model())), "off: not held");
    }

    @Test
    void theStatusSaysWhyThereIsNoneWhenTheCardHasNoRoom() throws Exception {
        // the library's model is this machine's model server, which has no guard: why is said only when that server recorded it
        Config.set("RESEARCHZOSHO_DRIVE", ModelServer.URL); Config.invalidate();
        Files.createDirectories(ModelServer.dir());
        Files.writeString(ModelServer.dir().resolve("config.yaml"), "models:\n  \"large-model\":\n    cmd: x\n");
        assertEquals("", LibrarianCli.guardStatus(), "nothing to say");
        ModelServer.recordGuard(ModelServer.dir(), "no-room", "");
        assertEquals("No guard model: the card has no room for it beside the model, so the model checks every page alone.", LibrarianCli.guardStatus());
        ModelServer.recordGuard(ModelServer.dir(), "taken-out", "the guard model did not answer as it should");
        assertTrue(LibrarianCli.guardStatus().startsWith("No guard model: it was tried beside the model on ") && LibrarianCli.guardStatus().endsWith("; researchzosho model status says why."), LibrarianCli.guardStatus());
        // the library's model on another machine, which answers and lists none (2026-12-04): this machine's card is not the reason
        Server model = new Server();
        drive(model);
        ModelServer.recordGuard(ModelServer.dir(), "no-room", "");
        GuardFound.forget();
        assertEquals("No guard model: the model server at " + model.url() + " serves none, so the model checks every page alone. This machine's own model server has none: its card has no room for it beside its model.", LibrarianCli.guardStatus());
    }
}
