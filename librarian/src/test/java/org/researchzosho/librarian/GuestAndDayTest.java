package org.researchzosho.librarian;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.researchzosho.Config;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The guest (0.8.7) in the store: one, made once however many make it, the guest by its row and never by a name, and nobody signs in as
 * it or is let into its library. The free pool's day's dollars: the guest's alone, read by the UTC day, held where a use starts and in the
 * gates' reserve, and said to a caller with no account as the free calls given. A spending plug-in is told a free use's address, and an
 * account's use none; nothing writes it down. A question asked with no account leaves nothing of itself in the library's log.
 */
class GuestAndDayTest {
    AccountStore store;

    @AfterEach void close() { if (store != null) store.close(); Config.provide(Map.of()); Vouching.FREE.remove(); }

    AccountStore open(Path tmp) throws IOException { store = AccountStore.open(tmp.resolve("accounts.db").toString()); return store; }

    @Test
    void oneGuestTheGuestByItsRowAndNobodySignsInAsIt(@TempDir Path tmp) throws Exception {
        AccountStore s = open(tmp);
        AccountStore.Account guestNamed = s.createAccount("guest", "", false), likeIt = s.createAccount(FreeCalls.GUEST_NAME, "", false);
        AccountStore.Guest g = s.makeGuest(FreeCalls.GUEST_NAME), again = s.makeGuest(FreeCalls.GUEST_NAME);
        assertEquals(g.account(), again.account(), "made once");
        for (AccountStore.Account person : List.of(guestNamed, likeIt)) assertFalse(s.isGuest(person.id()), person.name() + " is a person's account");
        assertTrue(s.isGuest(g.account()));
        AccountStore.Account guest = s.account(g.account());
        assertFalse(guest.admin()); assertFalse(guest.hasPassword()); assertEquals("", guest.mail());
        assertEquals(likeIt.id(), s.accountByLogin(FreeCalls.GUEST_NAME).id(), "signing in by the guest's name finds the person of that name, never the guest");
        // its library: one, made once
        assertTrue(s.takeGuestLibrary()); assertFalse(s.takeGuestLibrary(), "one process makes it");
        s.addLibrary("lib_guest01", "guest-lib", FreeCalls.GUEST_NAME, g.account(), tmp.resolve("g").toString());
        s.guestLibrary("lib_guest01");
        assertTrue(s.isGuestLibrary("lib_guest01"));
        assertThrows(IOException.class, () -> s.addLibrary("lib_guest02", "guest-lib-2", "x", g.account(), tmp.resolve("g2").toString()), "a second library of the guest's");
        // nobody signs in as it, nor is anyone let into its library
        AccountStore.Account ann = s.createAccount("Ann Example", "", false);
        s.addLibrary("lib_ann0001", "ann", "Ann's", ann.id(), tmp.resolve("a").toString());
        for (Act a : List.<Act>of(() -> s.newSession(g.account(), "", "a browser", 30), () -> s.mintKey(g.account(), "lib_guest01", "read", "x"), () -> s.mintKey(ann.id(), "lib_guest01", "read", "x"),
                () -> s.newInvite(g.account(), "the test", 7), () -> s.setPassword(g.account(), "hash"), () -> s.setMember("lib_ann0001", g.account(), "read", "the test"), () -> s.setMember("lib_guest01", ann.id(), "read", "the test"),
                () -> s.bind("https://id.example", "sub-1", g.account(), "x@example.org"), () -> s.handOver("lib_ann0001", g.account()), () -> s.handOver("lib_guest01", ann.id()), () -> s.newInvitation("lib_guest01", "read", "x", ann.id(), 7))) {
            IOException e = assertThrows(IOException.class, a::run);
            assertEquals(AccountStore.NOBODY_AS_GUEST, e.getMessage());
        }
        assertTrue(s.people().stream().noneMatch(a -> a.id().equals(g.account())));
        assertTrue(s.people().stream().anyMatch(a -> a.id().equals(guestNamed.id())));
        // a person's acts are as they were
        assertNotNull(s.newSession(ann.id(), "lib_ann0001", "a browser", 30));
        // removed, the guest is gone with its row, and the next is another
        s.forgetAccount(g.account());
        assertNull(s.guestNow());
        assertFalse(s.isGuest(g.account()));
        assertFalse(s.makeGuest(FreeCalls.GUEST_NAME).account().equals(g.account()));
    }

    interface Act { void run() throws IOException; }

    @Test
    void theDayIsTheGuestsAloneReadByTheUtcDayAndHeldAtTheStartAndInTheReserve(@TempDir Path tmp) throws Exception {
        AccountStore s = open(tmp);
        AccountStore.Account ann = s.createAccount("Ann Example", "", false);
        AccountStore.Guest g = s.makeGuest(FreeCalls.GUEST_NAME);
        // a person's caps are as they were: no day among them
        assertEquals(Caps.DEFAULTS, Caps.of(s, ann.id()));
        assertEquals(-1, Caps.dayCap(s, ann.id()));
        // the guest's: its own defaults, whatever the service's caps say of the month
        s.setCap("*", Caps.MONTH_DOLLARS, 9_000_000);
        Map<String, Long> caps = Caps.of(s, g.account());
        assertEquals(-1L, caps.get(Caps.MONTH_DOLLARS)); assertEquals(1_000_000L, caps.get(Caps.DAY_DOLLARS)); assertEquals(-1L, caps.get(Caps.SEARCHES));
        assertEquals(-1L, caps.get(Caps.FETCHES)); assertEquals(-1L, caps.get(Caps.JOBS_AT_ONCE)); assertEquals(1L, caps.get(Caps.LIBRARIES));
        assertEquals(Caps.DEFAULTS.get(Caps.JOB_DOLLARS), caps.get(Caps.JOB_DOLLARS));
        assertEquals(9_000_000L, Caps.of(s, ann.id()).get(Caps.MONTH_DOLLARS));
        // spent yesterday is not today's; spent today is
        long now = System.currentTimeMillis(), today = AccountStore.dayStart(now);
        s.addUsage(List.of(new AccountStore.Usage(today - 1, g.account(), "lib", "", "model", "operator", "default", 0, 0, 0, 1, 0, 900_000, false),
                new AccountStore.Usage(today + 1, g.account(), "lib", "", "model", "operator", "default", 0, 0, 0, 1, 0, 300_000, false),
                new AccountStore.Usage(today + 1, g.account(), "lib", "", "model", "own", "default", 0, 0, 0, 1, 0, 5_000_000, false)));
        assertEquals(300_000, s.daySpent(g.account(), today));
        // at the start of a use: never more than is left of the day, and refused at it, said as the free calls given
        CapsSpending caps2 = new CapsSpending(s);
        FreeCalls.Asked asked = new FreeCalls.Asked("198.51.100.7", "https://zosho.example/login", () -> null);
        Spending.Answer yes = caps2.mayStart(new Spending.Use("use_1", g.account(), "lib", SpendPurse.RESEARCH, "default", "operator", 0, 0, ""), asked);
        assertTrue(yes.yes()); assertEquals(700_000, yes.ceilingMicros(), "the day's dollars left, under a job's $1.50");
        s.setCap(g.account(), Caps.DAY_DOLLARS, 300_000);
        Spending.Answer no = caps2.mayStart(new Spending.Use("use_2", g.account(), "lib", SpendPurse.RESEARCH, "default", "operator", 0, 0, ""), asked);
        assertFalse(no.yes());
        assertEquals(FreeCalls.poolSaid("https://zosho.example/login", FreeCalls.toNextDay(System.currentTimeMillis())), no.said());
        // what is left of the day must hold the call: one expected to cost more than is left does not start (and so takes nothing from its
        // caller's count), one that fits does
        s.setCap(g.account(), Caps.DAY_DOLLARS, 320_000);   // 20,000 left of the day
        Spending.Answer short20 = caps2.mayStart(new Spending.Use("use_2b", g.account(), "lib", SpendPurse.RESEARCH, "default", "operator", 30_000, 0, ""), asked);
        assertFalse(short20.yes(), "20,000 left, 30,000 expected");
        assertEquals(FreeCalls.poolSaid("https://zosho.example/login", FreeCalls.toNextDay(System.currentTimeMillis())), short20.said());
        Spending.Answer fits = caps2.mayStart(new Spending.Use("use_2c", g.account(), "lib", SpendPurse.RESEARCH, "default", "operator", 20_000, 0, ""), asked);
        assertTrue(fits.yes(), "20,000 left, 20,000 expected"); assertEquals(20_000, fits.ceilingMicros());
        // and a person's account, which has no day, is asked nothing of the kind: an estimate past what is left of its month still starts
        s.setCap(ann.id(), Caps.MONTH_DOLLARS, 10_000);
        assertTrue(caps2.mayStart(new Spending.Use("use_2d", ann.id(), "lib", SpendPurse.RESEARCH, "default", "operator", 30_000, 0, "")).yes());
        s.unsetCap(ann.id(), Caps.MONTH_DOLLARS);
        // any other cap of the guest's that refuses is said the same way: the jobs going at once, when one is set
        s.setCap(g.account(), Caps.DAY_DOLLARS, 5_000_000);
        s.setCap(g.account(), Caps.JOBS_AT_ONCE, 0);
        assertEquals(FreeCalls.poolSaid("https://zosho.example/login", FreeCalls.BUSY_S), caps2.mayStart(new Spending.Use("use_3", g.account(), "lib", SpendPurse.RESEARCH, "default", "operator", 0, 0, ""), asked).said());
        s.unsetCap(g.account(), Caps.JOBS_AT_ONCE);
        // and a person's refusal is said as it was
        s.setCap(ann.id(), Caps.JOBS_AT_ONCE, 0);
        assertTrue(caps2.mayStart(new Spending.Use("use_4", ann.id(), "lib", SpendPurse.RESEARCH, "default", "operator", 0, 0, "")).said().startsWith("This account already has as many jobs going"));
        // in the gates' reserve: within the day; another call's hold leaves no room now; past it, stopped
        s.setCap(g.account(), Caps.DAY_DOLLARS, 1_000_000);
        String month = AccountStore.month(now);
        String first = s.reserve(g.account(), "use_1", 500_000, -1, -1, month, 0, 1_000_000, today);
        assertFalse(first.startsWith("!") || first.startsWith("~"), first);
        assertEquals("~day", s.reserve(g.account(), "use_1", 400_000, -1, -1, month, 0, 1_000_000, today));
        assertEquals("!day", s.reserve(g.account(), "use_1", 800_000, -1, -1, month, 0, 1_000_000, today));
        s.unreserve(first);
        String second = s.reserve(g.account(), "use_1", 400_000, -1, -1, month, 0, 1_000_000, today);
        assertFalse(second.startsWith("!") || second.startsWith("~"), second);
        s.unreserve(second);
        // a person's reserve has no day: the same call that the guest's day stops goes for them
        assertFalse(s.reserve(ann.id(), "use_4", 800_000, -1, -1, month, 0).startsWith("!"));
        // the gates' watch: the guest at its day's dollars is stopped, said as the free calls given
        AccountStore.Use use = new AccountStore.Use("use_5", g.account(), "lib", SpendPurse.RESEARCH, "default", "operator", "", 0, 0, -1, -1, "open", "", now, 0, 0);
        s.addUse(use);
        assertNull(NodeGates.reached(s, use));
        s.setCap(g.account(), Caps.DAY_DOLLARS, 300_000);
        String reached = NodeGates.reached(s, use);
        assertNotNull(reached);
        assertTrue(reached.startsWith("This service has given all its free calls for now."), reached);
    }

    @Test
    void aPlugInIsToldTheAddressOfAFreeUseAndNothingWritesItDown(@TempDir Path tmp) throws Exception {
        AccountStore s = open(tmp);
        AccountStore.Account ann = s.createAccount("Ann Example", "", false);
        AccountStore.Guest g = s.makeGuest(FreeCalls.GUEST_NAME);
        List<String> asked = new CopyOnWriteArrayList<>();
        HttpServer plugin = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        plugin.createContext("/rz/may-start", x -> {
            try (x) {
                asked.add(new String(x.getRequestBody().readAllBytes(), StandardCharsets.US_ASCII));
                byte[] b = "{\"yes\":true,\"ceiling_dollars\":0.5}".getBytes(StandardCharsets.UTF_8);
                x.getResponseHeaders().set("Content-Type", "application/json");
                x.sendResponseHeaders(200, b.length);
                x.getResponseBody().write(b);
            }
        });
        plugin.start();
        try {
            PluginSpending p = new PluginSpending(s, "http://127.0.0.1:" + plugin.getAddress().getPort() + "/rz", "http://service.test");
            assertTrue(p.mayStart(new Spending.Use("use_f", g.account(), "lib", SpendPurse.RESEARCH, "default", "operator", 0, 0, ""), new FreeCalls.Asked("203.0.113.9", "https://zosho.example/login", () -> null)).yes());
            assertTrue(p.mayStart(new Spending.Use("use_a", ann.id(), "lib", SpendPurse.RESEARCH, "default", "operator", 0, 0, "")).yes());
            JsonNode free = claims(asked.get(0)), account = claims(asked.get(1));
            assertEquals("203.0.113.9", free.path("address").asText());
            assertFalse(account.has("address"), account.toString());
            assertFalse(free.path("use").has("address"), "the address is beside the use, never part of it");
            // what was spent waits in the outbox with no address in it, and the store holds none
            p.spent(new Spending.Use("use_f", g.account(), "lib", SpendPurse.RESEARCH, "default", "operator", 0, 0, ""), new Spending.Actual(0, 0, 0, 0, false));
            AccountStore.Outgoing o = s.outboxHead();
            assertNotNull(o);
            assertFalse(o.body().contains("203.0.113"), o.body());
            for (String f : List.of("accounts.db", "accounts.db-wal")) if (Files.exists(tmp.resolve(f))) assertFalse(Files.readString(tmp.resolve(f), StandardCharsets.ISO_8859_1).contains("203.0.113.9"), "the store's files hold no caller's address: " + f);
        } finally { plugin.stop(0); }
    }

    static JsonNode claims(String token) { try { return Statement.M.readTree(Base64.getUrlDecoder().decode(token.split("\\.")[1])); } catch (Exception e) { throw new IllegalStateException(e); } }

    @Test
    void aQuestionAskedWithNoAccountLeavesNothingOfItselfInTheLog(@TempDir Path tmp) throws Exception {
        LibraryStore lib = new LibraryStore(tmp.resolve("lib")); lib.init();
        String homeWas = System.getProperty("user.home");
        System.setProperty("user.home", tmp.resolve("home").toString());
        try {
            QuickAnswerTest.Model model = new QuickAnswerTest.Model();
            model.answer = "The Brooklyn Bridge opened on May 24, 1883 [1].";
            AtomicLong clock = new AtomicLong(1_000);
            QuickAnswer.Parts parts = new QuickAnswer.Parts(model, new QuickAnswerTest.Searches(), QuickAnswerTest.pages(), page -> null, new QuickAnswerTest.Timers(), () -> clock.addAndGet(5), new Semaphore(2), q -> ContentOffer.Harm.NONE);
            ObjectNode a = Statement.M.createObjectNode().put("question", "When was the Brooklyn Bridge opened?");
            new LibraryProtocol(lib).quick(a, new Patrons.Patron("did:key:zTester", "A tester", "test"), (e, q, l) -> parts);
            Vouching.FREE.set(new Vouching.Free(List.of("library_quick"), "https://zosho.example/login"));
            ObjectNode b = Statement.M.createObjectNode().put("question", "How long is the Golden Gate?");
            JsonNode r = new LibraryProtocol(lib).quick(b, new Patrons.Patron(FreeCalls.DID, FreeCalls.NAME, FreeCalls.RUNTIME), (e, q, l) -> parts);
            Vouching.FREE.remove();
            assertTrue(r.path("deeper").path("needs_account").asBoolean());
            String log = Files.readString(lib.circulationFile());
            assertTrue(log.contains("When was the Brooklyn Bridge opened?"), "a signed-in question is written as it was: " + log);
            assertTrue(log.contains("quick-answer\t" + FreeCalls.DID), log);
            assertFalse(log.contains("Golden Gate"), "nothing of a free caller's question: " + log);
        } finally { System.setProperty("user.home", homeWas); Vouching.FREE.remove(); }
    }
}
