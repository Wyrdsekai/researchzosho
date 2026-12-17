package org.researchzosho.librarian;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.researchzosho.Config;
import org.slf4j.LoggerFactory;

import java.net.URI;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The whole service's settings in its store (0.8.11): the list holds no secret and nothing of one machine; a change made through one
 * process's store holds in another within seconds, its rate limits included; of two processes starting together the first one's values
 * stand; settings set, settings and status agree, at the command line, with what the store keeps; what a machine's file says otherwise is
 * named; a key and a password never reach the store, the log or the audit log; an earlier version rewriting service_settings changes
 * nothing; the operator's page changes them for whoever runs the service and nobody else, after the same proof as its other acts; a store
 * gone leaves the last values; and the single-person program is as it was. On PostgreSQL too where RESEARCHZOSHO_TEST_POSTGRES names a
 * database.
 */
class ServiceChoicesTest {
    static final String API = RateLimits.Limit.API.setting(), JOIN = RateLimits.Limit.JOIN.setting(), SIGNUP = AccountService.SIGNUP;
    /** What this class may have set in the fork's settings file, cleared before and after each test. */
    static final List<String> SET_HERE = List.of(API, JOIN, SIGNUP, AccountService.SETTING, AccountService.ROOT, AccountService.STORE, "RESEARCHZOSHO_LIBRARY",
            PluginSpending.SETTING, "RESEARCHZOSHO_BRAVE_KEY", Settings.DRIVE, LogWords.SETTING, ModelEntries.key("hosted", "DRIVE"), ModelEntries.key("hosted", "MODEL"), ModelEntries.key("hosted", "PRICES"),
            ModelEntries.key("hosted", "PRICED"), ModelEntries.key("hosted", "SEES"), FreeCalls.TOOLS);

    @BeforeEach @AfterEach void clean() throws Exception {
        Config.route(null);
        Config.choose(Map.of());
        Config.provide(Map.of());
        for (String k : SET_HERE) Config.set(k, "");
        for (String k : ServiceChoices.NAMES) if (Config.stored(k) != null) Config.set(k, "");   // what a start takes in is this class's alone
        AccountPages.PROVEN_MS = 5 * 60_000L;
    }

    // ---- the list ----

    @Test
    void theListIsTheServicesAndHoldsNoSecretNorAnythingOfOneMachine() {
        for (String k : ServiceChoices.NAMES) {
            Settings.Setting s = Settings.named(k);
            assertTrue(s != null || k.equals(ModelEntries.SEES), "every name of the list is a setting (or whether the default model entry sees pictures): " + k);
            assertTrue(s == null || s.kind() != Settings.Kind.secret, k);
            assertTrue(ServiceChoices.is(k), k);
        }
        for (String k : ServiceSettings.NAMED) assertTrue(ServiceChoices.is(k), "what the service handed its nodes before is the whole service's: " + k);
        for (String k : ServiceChoices.ON_THE_PAGE) assertTrue(ServiceChoices.NAMES.contains(k), "the page changes only the service's: " + k);
        for (RateLimits.Limit l : RateLimits.Limit.values()) assertTrue(ServiceChoices.is(l.setting()), "every limit: " + l);
        for (String k : List.of(ModelEntries.key("hosted", "PRICES"), ModelEntries.key("hosted", "DRIVE"), ModelEntries.key("hosted", "CALLS"), ModelEntries.key("hosted", "KEPT"), Settings.SEARCH_PRICE + "BRAVE"))
            assertTrue(ServiceChoices.is(k), "an entry's field and a search place's price: " + k);
        // the machine's own: its folders, addresses, ports, the store's address, its key files, sockets, memory, processors, its proxy, its log
        for (String k : List.of(AccountService.SETTING, AccountService.STORE, AccountService.ROOT, AccountService.SERVICE, AccountService.FIRST_PORT, Node.OWN, ChildLibraries.HOST, Node.PORT,
                ChildLibraries.HEAP, ContainerLibraries.CPUS, ContainerLibraries.SOCKETS, ContainerLibraries.SOCKETS_HOST, ContainerLibraries.IMAGE, LibraryRunner.FORM, LibraryPlaces.COPIES,
                LibraryKeys.MASTER, OwnKeys.FILE, Proxy.SETTING, Logs.SETTING, BedrockGate.ENDPOINT, Oidc.ISSUER, Oidc.CLIENT_ID, Oidc.NAME, ModelEntries.key("hosted", "KEY")))
            assertFalse(ServiceChoices.is(k), "this machine's own: " + k);
        for (Settings.Setting s : Settings.known()) if (s.kind() == Settings.Kind.secret) assertFalse(ServiceChoices.is(s.key()), "a secret is never the store's: " + s.key());
    }

    // ---- two processes on one store ----

    @Test
    void aChangeInOneProcessHoldsInTheOtherWithinSecondsOnSqlite(@TempDir Path tmp) throws Exception {
        String file = tmp.resolve("accounts.db").toString();
        try (AccountStore a = AccountStore.open(file); AccountStore b = AccountStore.open(file)) { twoProcesses(a, b, API, true); }
    }

    @Test
    void aChangeInOneProcessHoldsInTheOtherWithinSecondsOnPostgres() throws Exception {
        String where = System.getenv("RESEARCHZOSHO_TEST_POSTGRES");
        Assumptions.assumeTrue(where != null && !where.isBlank(), "no test database is named (RESEARCHZOSHO_TEST_POSTGRES)");
        try (AccountStore a = AccountStore.open(where); AccountStore b = AccountStore.open(where)) {
            assertFalse(a.sqlite());
            String was = a.choices().containsKey(API) ? a.choices().get(API).value() : null;
            try { twoProcesses(a, b, API, false); }   // the limits' shares count every process that uses this database: not counted here
            finally { if (was != null) a.choose(API, was, "the test, putting it back"); }
        }
    }

    /**
     * Process b watches; process a changes the store as settings set there does, never this process's own settings. Each look of b's watch
     * is taken here, where its thread takes one every few seconds (ServiceChoicesWatchTest runs the thread itself).
     */
    static void twoProcesses(AccountStore a, AccountStore b, String limit, boolean counted) throws Exception {
        a.choose(limit, "", "the test");   // the default, whatever a test before left
        ServiceChoices.read(b);
        ServiceChoices.Watch watch = new ServiceChoices.Watch(b);
        RateLimits limitsB = counted ? new RateLimits(b) : null;
        try {
            String x = "acct|x-" + tail(), y = "acct|y-" + tail();
            if (counted) for (int i = 0; i < 8; i++) assertNull(limitsB.take(RateLimits.Limit.API, x), "the default, 120 per minute, burst 30");
            assertFalse(watch.look(), "nothing changed: the look reads one number and nothing more");
            long before = a.choicesVersion();
            a.choose(limit, "3 per minute", "the command line");
            assertTrue(a.choicesVersion() > before, "the number moved");
            assertNull(Config.get(limit), "not yet read in b");
            assertTrue(watch.look(), "b's next look reads the settings again");
            assertEquals("3 per minute", Config.get(limit), "and b goes by the change");
            assertFalse(watch.look(), "once");
            if (counted) {
                for (int i = 0; i < 3; i++) assertNull(limitsB.take(RateLimits.Limit.API, y), "three a minute");
                assertNotNull(limitsB.take(RateLimits.Limit.API, y), "and the fourth waits");
                int refused = 0;
                for (int i = 0; i < 5; i++) if (limitsB.take(RateLimits.Limit.API, x) != null) refused++;
                assertTrue(refused >= 2, "an account counted under the old limit is held to the new one at once: " + refused);
            }
            // unset in the store: the default holds, whatever this machine's file says
            Config.set(limit, "1 per hour");
            a.choose(limit, "", "the command line");
            assertTrue(watch.look());
            assertNull(Config.get(limit), "an unset in the store is the default here");
            assertEquals(RateLimits.parse(RateLimits.Limit.API.standard), RateLimits.rule(RateLimits.Limit.API), "the default, not the file's 1 per hour");
        } finally { if (limitsB != null) limitsB.stop(); Config.set(limit, ""); }
    }

    @Test
    void ofTwoProcessesStartingTogetherTheFirstOnesValuesStand(@TempDir Path tmp) throws Exception {
        // one machine's file
        Config.set(SIGNUP, "anyone"); Config.set(API, "50 per minute");
        String file = tmp.resolve("accounts.db").toString();
        try (AccountStore a = AccountStore.open(file)) {
            assertEquals(List.of(SIGNUP, API), ServiceChoices.takeIn(a), "what its file sets, taken in");
            List<AccountStore.Audit> said = a.audits(null, 0, 10);
            assertEquals(2, said.size());
            for (AccountStore.Audit e : said) { assertEquals(ServiceChoices.ACT, e.act()); assertEquals("service", e.via()); assertTrue(e.detail().contains("\"taken_from\":\"file\""), e.detail()); }
        }
        // another machine's file says otherwise, and starts later
        Config.set(SIGNUP, "domain"); Config.set(API, ""); Config.set(JOIN, "9 per hour");
        try (AccountStore b = AccountStore.open(file)) {
            assertEquals(List.of(JOIN), ServiceChoices.takeIn(b), "only what the store had no word for");
            Map<String, AccountStore.Choice> c = b.choices();
            assertEquals("anyone", c.get(SIGNUP).value(), "the first one's value stands");
            assertEquals("50 per minute", c.get(API).value());
            assertEquals("9 per hour", c.get(JOIN).value());
            ServiceChoices.read(b);
            assertEquals("anyone", AccountService.signup(), "the second process goes by the store, not its file");
            assertEquals(List.of("accounts_signup: this machine's settings file says domain, and the whole service's setting, anyone, holds. researchzosho settings set accounts_signup changes it for the service."),
                    ServiceChoices.overruled(), "and says which of its file's settings the store overrules");
            assertEquals(List.of(), ServiceChoices.takeIn(b), "a restart takes in nothing again");
        }
        // two at the very same moment, many times: each key's value is one process's, and the keys both bring are the same one's
        for (int round = 0; round < 12; round++) {
            String f = tmp.resolve("race-" + round + ".db").toString();
            try (AccountStore a = AccountStore.open(f); AccountStore b = AccountStore.open(f)) { startTogether(a, b, SIGNUP, API, JOIN); }
        }
    }

    @Test
    void ofTwoProcessesStartingTogetherTheFirstOnesValuesStandOnPostgres() throws Exception {
        String where = System.getenv("RESEARCHZOSHO_TEST_POSTGRES");
        Assumptions.assumeTrue(where != null && !where.isBlank(), "no test database is named (RESEARCHZOSHO_TEST_POSTGRES)");
        try (AccountStore a = AccountStore.open(where); AccountStore b = AccountStore.open(where)) {
            for (int round = 0; round < 12; round++) {
                String entry = "race-" + tail();   // keys of this round's own, so the database's other rows are not touched
                String k1 = ModelEntries.key(entry, "MODEL"), k2 = ModelEntries.key(entry, "PRICES"), k3 = ModelEntries.key(entry, "NOTE");
                try { startTogether(a, b, k1, k2, k3); }
                finally { for (String k : List.of(k1, k2, k3)) a.choose(k, "", "the test, leaving it unset"); }
            }
        }
    }

    /** Two processes bring their values at one moment: the keys both bring come from one of them, never one of each; the key only one brings goes in. */
    static void startTogether(AccountStore a, AccountStore b, String k1, String k2, String k3) throws Exception {
        CyclicBarrier together = new CyclicBarrier(2);
        ExecutorService two = Executors.newFixedThreadPool(2);
        try {
            Future<List<String>> fa = two.submit(() -> { together.await(); return a.chooseWhereNone(Map.of(k1, "anyone", k2, "50 per minute"), "a"); });
            Future<List<String>> fb = two.submit(() -> { together.await(); return b.chooseWhereNone(Map.of(k1, "domain", k2, "60 per minute", k3, "9 per hour"), "b"); });
            List<String> ta = fa.get(), tb = fb.get();
            Map<String, AccountStore.Choice> c = a.choices();
            assertEquals(c.get(k1).changedBy(), c.get(k2).changedBy(), "both from one process, never one of each");
            assertEquals(c.get(k1).changedBy().equals("a") ? "anyone" : "domain", c.get(k1).value());
            assertEquals("9 per hour", c.get(k3).value());
            assertEquals(3, ta.size() + tb.size(), "each key written once: " + ta + " " + tb);
        } finally { two.shutdown(); }
    }

    /** A node brings nothing into the store, and says at its start which of the service's settings it goes by alone, and which the store overrules. */
    @Test
    void aNodeSaysWhatItGoesByAlone() throws Exception {
        Config.set(Node.SLEEP_AFTER, "5");
        String alone = "accounts_sleep_after: this machine's settings file says 5, and the whole service has no value of its own, so this machine goes by it. researchzosho settings set accounts_sleep_after on the service makes it the whole service's.";
        assertTrue(ServiceChoices.ownOnly().contains(alone), ServiceChoices.ownOnly().toString());
        assertTrue(ServiceChoices.overruled().isEmpty());
        Config.choose(Map.of(Node.SLEEP_AFTER, "20"));
        assertFalse(ServiceChoices.ownOnly().contains(alone));
        assertEquals(List.of("accounts_sleep_after: this machine's settings file says 5, and the whole service's setting, 20, holds. researchzosho settings set accounts_sleep_after changes it for the service."), ServiceChoices.overruled());
        assertEquals("20", Config.get(Node.SLEEP_AFTER), "and the node goes by the store");
    }

    // ---- the command line ----

    @Test
    void settingsSetWritesTheStoreAndSettingsAndStatusSayWhatHolds(@TempDir Path tmp) throws Exception {
        Path none = tmp.resolve("no-library-here");
        Config.set("RESEARCHZOSHO_LIBRARY", none.toString());
        Config.set(AccountService.ROOT, tmp.resolve("accounts").toString());
        Config.set(AccountService.SETTING, "on");
        try (AccountStore s = AccountService.openStore()) { assertTrue(s.choices().isEmpty()); }   // as the service's first start made it
        Function<ModelEntries.Entry, Crews.DriveState> probe = LibraryProtocol.MODEL_PROBE;
        LibraryProtocol.MODEL_PROBE = e -> Crews.DriveState.DOWN;   // models add asks nothing of an address
        try {
            AccountsCliTest.Ran set = AccountsCliTest.cli("settings", "set", "limit.api", "60 per minute");
            assertEquals("limit_api is set. (60 per minute) This holds for the whole service: every process of it goes by it within seconds.\n", set.out());
            assertEquals(0, set.code());
            assertNull(Config.stored(API), "not this machine's file");
            assertTrue(Config.chosen().isEmpty(), "and the command's reading ends with it");
            try (AccountStore s = AccountService.openStore()) {
                assertEquals("60 per minute", s.choices().get(API).value());
                List<AccountStore.Audit> said = s.audits(null, 0, 10);
                assertEquals(1, said.size(), "one entry for one change");
                AccountStore.Audit e = said.get(0);
                assertEquals(ServiceChoices.ACT, e.act()); assertEquals("the command line", e.actor()); assertEquals("cli", e.via());
                JsonNode d = Statement.M.readTree(e.detail());
                assertEquals("limit_api", d.path("setting").asText()); assertEquals("", d.path("before").asText()); assertEquals("60 per minute", d.path("after").asText());
                assertEquals("limit_api from the default to 60 per minute", AccountPages.detailSaid(s, e.detail()));
            }
            assertTrue(AccountsCliTest.cli("settings").out().contains("\n  limit_api  = 60 per minute  (the whole service's)\n"), "settings reads it back from the store");
            assertEquals("limit_api is unset. This holds for the whole service: every process of it goes by it within seconds.\n", AccountsCliTest.cli("settings", "unset", "limit.api").out());
            String list = AccountsCliTest.cli("settings").out();
            assertTrue(list.contains("\n  limit_api  (not set)  (the whole service's)\n"), "unset for the whole service");
            assertTrue(list.contains("\n  accounts_store  (not set)\n"), "a machine's own setting is not marked");
            // this machine's file says otherwise: status and settings name it
            Config.set(API, "50 per minute");
            String overruled = "limit_api: this machine's settings file says 50 per minute, and the whole service's setting, unset, holds. researchzosho settings set limit_api changes it for the service.";
            assertTrue(AccountsCliTest.cli("status").out().contains("  " + overruled + "\n"), "status names it");
            assertTrue(AccountsCliTest.cli("settings").out().endsWith(overruled + "\n"), "and so does settings");
            Config.set(JOIN, "9 per hour");   // one the store has no word for yet: the service takes it in at its next start
            assertTrue(AccountsCliTest.cli("settings").out().contains("\n  limit_join  = 9 per hour  (the whole service's, from this machine's settings file for now)\n"));
            // the same checks as before
            AccountsCliTest.Ran wrong = AccountsCliTest.cli("settings", "set", "limit.api", "lots");
            assertEquals(1, wrong.code());
            assertEquals(RateLimits.refuse("limit_api", "lots") + "\n", wrong.err());
            // a key is this machine's own: its file, never the store, the log or the audit log
            AccountsCliTest.Ran key = AccountsCliTest.cli("settings", "set", "brave_key", "the-machines-own-brave-key");
            assertEquals("brave_key is set. (set (ends with …key))\n", key.out(), "said as before, with no word of the whole service");
            assertEquals("the-machines-own-brave-key", Config.stored("RESEARCHZOSHO_BRAVE_KEY"));
            // a model entry added on the service: its fields the whole service's, kept in the store
            AccountsCliTest.Ran added = AccountsCliTest.cli("models", "add", "hosted", "https://api.example.org/v1", "big-model", "--prices", "3/15");
            assertEquals(0, added.code(), added.err());
            assertTrue(added.out().endsWith(" This holds for the whole service: every process of it goes by it within seconds.\n"), added.out());
            assertNull(Config.stored(ModelEntries.key("hosted", "PRICES")), "not this machine's file");
            try (AccountStore s = AccountService.openStore()) {
                Map<String, AccountStore.Choice> c = s.choices();
                assertEquals("3/15", c.get(ModelEntries.key("hosted", "PRICES")).value());
                assertEquals("big-model", c.get(ModelEntries.key("hosted", "MODEL")).value());
                assertFalse(c.containsKey("RESEARCHZOSHO_BRAVE_KEY"));
                for (AccountStore.Choice ch : c.values()) assertFalse(ch.value().contains("the-machines-own-brave-key"));
                for (AccountStore.Audit e : s.audits(null, 0, 100)) assertFalse(e.detail().contains("the-machines-own-brave-key"));
            }
            assertTrue(AccountsCliTest.cli("models", "list").out().contains("hosted: big-model"), "and models lists it from there");
        } finally { LibraryProtocol.MODEL_PROBE = probe; }
    }

    @Test
    void aStoreThatCannotBeReachedChangesNothingAndTheLastValuesHold(@TempDir Path tmp) throws Exception {
        // a command: refused, and never written to the file, where the store would overrule it later
        Config.set("RESEARCHZOSHO_LIBRARY", tmp.resolve("no-library-here").toString());
        Config.set(AccountService.SETTING, "on");
        Config.set(AccountService.STORE, "postgresql://127.0.0.1:1/nothing");
        AccountsCliTest.Ran set = AccountsCliTest.cli("settings", "set", "limit.api", "5 per minute");
        assertEquals(1, set.code());
        assertTrue(set.err().contains("The service's store could not be reached, so limit_api was not changed"), set.err());
        assertNull(Config.stored(API));
        Config.set(AccountService.STORE, "");
        // a process: the last values read hold while the store is gone, and its watch goes on
        AccountStore b = AccountStore.open(tmp.resolve("accounts.db").toString());
        b.choose(API, "3 per minute", "the test");
        ServiceChoices.read(b);
        ServiceChoices.Watch watch = new ServiceChoices.Watch(b);
        b.close();
        assertFalse(watch.look());
        assertFalse(watch.look(), "and again, said once in the log");
        assertEquals("3 per minute", Config.get(API), "the last value read holds");
    }

    // ---- secrets and passwords ----

    @Test
    void aSecretOrAPasswordNeverReachesTheStoreTheLogOrTheAuditLog(@TempDir Path tmp) throws Exception {
        Logger root = (Logger) LoggerFactory.getLogger("ROOT");
        Level was = root.getLevel();
        root.setLevel(Level.ALL);
        ListAppender<ILoggingEvent> logged = new ListAppender<>(); logged.start(); root.addAppender(logged);
        try (AccountStore s = AccountStore.open(tmp.resolve("accounts.db").toString())) {
            AccountActs.By by = AccountActs.By.cli();
            ServiceChoices.Change c = ServiceChoices.change(s, "accounts_spending", "https://ann:hunter2-pw@billing.example.org/rz", by);
            assertFalse(c.done());
            assertEquals("accounts_spending would carry a password, and a password never goes into the service's store: give the address without it.", c.said());
            c = ServiceChoices.change(s, "brave_key", "the-key-itself-123", by);
            assertFalse(c.done());
            assertEquals("brave_key is a key, and a key stays in each machine's own settings file: it never goes into the service's store.", c.said());
            c = ServiceChoices.change(s, "accounts_store", "postgresql://zosho:pw@db.example.org/zosho", by);
            assertFalse(c.done());
            assertEquals("accounts_store is a setting of each machine, kept in its own settings file: researchzosho settings set accounts_store <value> on that machine.", c.said());
            assertFalse(c.said().contains("pw@"));
            // the start brings neither a password in an address nor a key
            Config.set(PluginSpending.SETTING, "https://ann:hunter2-pw@billing.example.org/rz");
            Config.set("RESEARCHZOSHO_BRAVE_KEY", "the-key-itself-123");
            Config.set(LogWords.SETTING, "none");
            List<String> taken = ServiceChoices.takeIn(s);
            assertTrue(taken.contains(LogWords.SETTING) && !taken.contains(PluginSpending.SETTING) && !taken.contains("RESEARCHZOSHO_BRAVE_KEY"), taken.toString());
            assertTrue(s.choices().keySet().stream().noneMatch(k -> k.equals(PluginSpending.SETTING) || k.equals("RESEARCHZOSHO_BRAVE_KEY")));
            for (AccountStore.Choice ch : s.choices().values()) assertFalse(ch.value().contains("hunter2") || ch.value().contains("the-key-itself"));
            for (AccountStore.Audit e : s.audits(null, 0, 100)) assertFalse(e.detail().contains("hunter2") || e.detail().contains("the-key-itself"), e.detail());
            List<String> lines = new ArrayList<>();
            for (ILoggingEvent e : logged.list) lines.add(e.getFormattedMessage());
            assertTrue(lines.stream().anyMatch(l -> l.contains("accounts_spending") && l.contains("is not taken into the service's store")), "the one left out is said by name: " + lines);
            assertTrue(lines.stream().anyMatch(l -> l.contains("log_words") && l.contains("is now the whole service's")), "and the one taken in: " + lines);
            for (String l : lines) assertFalse(l.contains("hunter2") || l.contains("the-key-itself"), l);
        } finally { root.detachAppender(logged); root.setLevel(was); }
    }

    // ---- an earlier version during an update ----

    @Test
    void anEarlierVersionRewritingServiceSettingsChangesNothing(@TempDir Path tmp) throws Exception {
        try (AccountStore s = AccountStore.open(tmp.resolve("accounts.db").toString())) {
            s.choose(Settings.DRIVE, "http://model.example:8080", "the command line");
            s.choose(PluginSpending.SETTING, "http://billing.example:8080", "the command line");
            // a process of the version before rewrites service_settings whole every minute from its own file
            s.serviceSettings(Map.of(Settings.DRIVE, "http://old-model.example:1", PluginSpending.SETTING, "http://old-billing.example:1"));
            // a node of this version reads both, and goes by the service's settings
            ServiceSettings.read(s);
            ServiceChoices.read(s);
            assertEquals("http://model.example:8080", Config.get(Settings.DRIVE));
            assertEquals("http://billing.example:8080", PluginSpending.url());
            // this version's service writes service_settings from them, so a node of the version before reads the same
            ServiceSettings.publish(s);
            assertEquals("http://model.example:8080", s.serviceSettings().get(Settings.DRIVE));
            assertEquals("http://billing.example:8080", s.serviceSettings().get(PluginSpending.SETTING));
        }
    }

    // ---- the operator's page ----

    @Test
    void theOperatorsPageChangesThemForWhoeverRunsTheServiceAfterTheSameProof(@TempDir Path tmp) throws Exception {
        Path root = tmp.resolve("accounts");
        AccountStore store = AccountStore.open(root.resolve("accounts.db").toString());
        AccountService svc = AccountService.start(store, "127.0.0.1", 0, self -> new ChildLibraries(store, self));
        HttpClient c = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();
        try {
            AccountService.Made olive = AccountService.newAccount(store, root, "Olive Operator", "", true, "the test"), ann = AccountService.newAccount(store, root, "Ann Example", "", false, "the test");
            String oliveCookie = store.newSession(olive.account().id(), "", "a test browser", 30), annCookie = store.newSession(ann.account().id(), "", "a test browser", 30);
            String page = send(c, svc, oliveCookie, null).body();
            for (String shown : List.of("<h2 id=\"settings\">The service's settings</h2>", "name=\"set.accounts_signup\"", "name=\"set.limit_api\"", "placeholder=\"120 per minute, burst 30\"",
                    "name=\"set.accounts_free\"", "name=\"set.accounts_free_tools\"", "name=\"set.accounts_oauth\"", "<a href=\"#settings\">The service's settings</a>"))
                assertTrue(page.contains(shown), "the page shows " + shown);
            String form = "op=service-settings&confirm=yes&set.accounts_signup=anyone&set.limit_api=" + enc("7 per minute") + "&set.limit_join=&set.accounts_free_tools=library_everything";
            // a person who does not run the service: refused, nothing changed
            assertEquals(403, send(c, svc, annCookie, form).statusCode());
            assertTrue(store.choices().isEmpty());
            // whoever runs it, whose last proof is older than it lasts: asked to show it is them first
            AccountPages.PROVEN_MS = 0;
            HttpResponse<String> asked = send(c, svc, oliveCookie, form);
            assertEquals(200, asked.statusCode());
            assertTrue(asked.body().contains("Before this, show it is you."), "the same proof as the page's other acts");
            assertTrue(store.choices().isEmpty());
            AccountPages.PROVEN_MS = 5 * 60_000L;
            HttpResponse<String> done = send(c, svc, oliveCookie, form);
            assertEquals(303, done.statusCode());
            String to = URLDecoder.decode(done.headers().firstValue("Location").orElse(""), StandardCharsets.UTF_8);
            assertTrue(to.contains(FreeCalls.refuseTools("accounts_free_tools", "library_everything")) && to.contains("2 of the service's settings are changed.") && to.endsWith("#settings"), to);
            Map<String, AccountStore.Choice> ch = store.choices();
            assertEquals("anyone", ch.get(SIGNUP).value());
            assertEquals("7 per minute", ch.get(API).value());
            assertFalse(ch.containsKey(JOIN), "a field left as it was changes nothing");
            assertFalse(ch.containsKey(FreeCalls.TOOLS), "a value refused changes nothing");
            List<AccountStore.Audit> said = store.audits(null, "setting_changed", 0, Long.MAX_VALUE, 10);
            assertEquals(2, said.size());
            for (AccountStore.Audit e : said) { assertEquals(olive.account().id(), e.actor()); assertEquals("session", e.via()); }
            assertTrue(send(c, svc, oliveCookie, null).body().contains("a setting of the whole service changed"), "and the audit log on the page says it");
            // a page opened before somebody else's change, then saved for another field: the other's change stays
            assertTrue(send(c, svc, oliveCookie, null).body().contains("name=\"was.limit_api\" value=\"7 per minute\""), "the page says what it showed");
            ServiceChoices.change(store, API, "9 per minute", AccountActs.By.cli());
            assertEquals(303, send(c, svc, oliveCookie, "op=service-settings&confirm=yes&was.limit_api=" + enc("7 per minute") + "&set.limit_api=" + enc("7 per minute") + "&was.limit_join=&set.limit_join=" + enc("3 per hour")).statusCode());
            assertEquals("9 per minute", store.choices().get(API).value());
            assertEquals("3 per hour", store.choices().get(JOIN).value());
        } finally { svc.stop(); store.close(); }
    }

    static HttpResponse<String> send(HttpClient c, AccountService svc, String cookie, String form) throws Exception {
        HttpRequest.Builder r = HttpRequest.newBuilder(URI.create(svc.url() + AccountPages.OPERATOR)).header("Cookie", AccountService.COOKIE + "=" + cookie).header("Accept", "text/html");
        if (form == null) return c.send(r.GET().build(), HttpResponse.BodyHandlers.ofString());
        return c.send(r.header("Sec-Fetch-Site", "same-origin").header("Content-Type", "application/x-www-form-urlencoded").POST(HttpRequest.BodyPublishers.ofString(form)).build(), HttpResponse.BodyHandlers.ofString());
    }

    // ---- the single-person program ----

    @Test
    void theSinglePersonProgramIsAsItWas(@TempDir Path tmp) throws Exception {
        LibraryStore lib = new LibraryStore(tmp.resolve("lib")); lib.init();
        Config.set("RESEARCHZOSHO_LIBRARY", lib.root().toString());
        Config.set(AccountService.ROOT, tmp.resolve("accounts").toString());
        AccountsCliTest.Ran set = AccountsCliTest.cli("settings", "set", "limit.api", "60 per minute");
        assertEquals("limit_api is set. (60 per minute)\n", set.out(), "the sentence as it was");
        assertEquals("60 per minute", Config.stored(API), "in the settings file, as it was");
        assertEquals("log_words is set. (none)\n", AccountsCliTest.cli("settings", "set", "log_words", "none").out());
        String list = AccountsCliTest.cli("settings").out();
        assertFalse(list.contains("the whole service"), "no word of a service");
        assertTrue(list.contains("\n  limit_api  = 60 per minute\n"));
        assertFalse(AccountsCliTest.cli("status").out().contains("the whole service"));
        assertFalse(Files.exists(tmp.resolve("accounts")), "no store made, no file of the service's anywhere");
        assertTrue(Config.chosen().isEmpty());
        assertFalse(ServiceChoices.held());
    }

    // ---- small things ----

    static String tail() { byte[] r = new byte[6]; new SecureRandom().nextBytes(r); return HexFormat.of().formatHex(r); }

    static String enc(String s) { return URLEncoder.encode(s, StandardCharsets.UTF_8); }
}
