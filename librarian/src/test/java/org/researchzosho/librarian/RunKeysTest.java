package org.researchzosho.librarian;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.researchzosho.drive.ContentJudge;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A caller's own key for a research ask (idempotency_key since 0.5.4; since 0.8.8 also when the first run has ended, for seven days, and
 * for two asks at once): the same key from the same caller with the first ask's words is the first run, whatever that run's state; with
 * other words it is refused once the ask has passed the checks every ask passes (since 0.8.8, decided 2026-12-10: until then the first
 * run, as 0.5.4 had it); another caller's same key is another key; a key that is no key is refused; the record holds the job and the
 * time, never the key.
 */
class RunKeysTest {
    static final ObjectMapper M = new ObjectMapper();
    static final String PROGRAM = "\"patron\":{\"did\":\"did:key:prog-1\",\"name\":\"a program\",\"runtime\":\"a-queue\"}";
    static final String OTHER = "\"patron\":{\"did\":\"did:key:prog-2\",\"name\":\"another program\",\"runtime\":\"a-queue\"}";

    @TempDir Path tmp;
    LibraryStore store;
    final AtomicInteger asked = new AtomicInteger();   // how many times the judge was asked
    LibraryProtocol p;

    @BeforeEach void open() throws Exception {
        // the question read before filing, at once: harmless, but for one that reads as a person asking about harming themselves
        ContentJudge.use(new ContentJudge(null, m -> { asked.incrementAndGet(); return m.toString().contains("end it all") ? "yes" : "no"; }));
        store = new LibraryStore(tmp.resolve("lib")); store.init();
        p = new LibraryProtocol(store);
    }

    @AfterEach void restore() { ContentJudge.use(null); }

    static ObjectNode args(String json) throws Exception { return (ObjectNode) M.readTree(json); }
    ObjectNode ask(String question, String key, String who) throws Exception {
        return p.research(args("{\"question\":" + M.writeValueAsString(question) + (key == null ? "" : ",\"idempotency_key\":" + M.writeValueAsString(key)) + "," + who + "}"), LibraryProtocol.Way.PROGRAM);
    }
    Jobs ledger() { return new Jobs(store, j -> { throw new IllegalStateException("filed only"); }); }
    long runsWith(String key) throws Exception {
        long n = 0;
        for (ObjectNode j : ledger().active()) if (key.equals(j.path("args").path(RunKeys.ARG).asText(""))) n++;
        return n;
    }

    @Test
    void theSameKeyAndWordsAreTheFirstRunWhateverItsStateAcrossARestart() throws Exception {
        ObjectNode first = ask("How were the lock gates of the old canal worked?", "queue-msg-7", PROGRAM);
        String id = first.path("job_id").asText();
        assertTrue(id.startsWith("J-"), first.toString());
        assertFalse(first.path("already_filed").asBoolean(false));
        // the same words, the same key: the same ask (the words compared as an ask with no key is: case and spaces aside)
        ObjectNode again = ask("How were the lock gates of the  old canal worked? ", "queue-msg-7", PROGRAM);
        assertEquals(id, again.path("job_id").asText());
        assertEquals("queued", again.path("state").asText());
        assertTrue(again.path("already_filed").asBoolean(false), again.toString());
        assertEquals(1, runsWith("queue-msg-7"));
        // the first run ended: the same key is still that run, in the state it ended in
        assertEquals("stopped", ledger().stop(id, "the test"));
        ObjectNode ended = ask("How were the lock gates of the old canal worked?", "queue-msg-7", PROGRAM);
        assertEquals(id, ended.path("job_id").asText(), "a run that has ended is the key's run: " + ended);
        assertEquals("stopped", ended.path("state").asText());
        assertTrue(ended.path("already_filed").asBoolean(false));
        // the library started again: its record is on disk
        LibraryProtocol reopened = new LibraryProtocol(new LibraryStore(tmp.resolve("lib")));
        ObjectNode afterRestart = reopened.research(args("{\"question\":\"How were the lock gates of the old canal worked?\",\"idempotency_key\":\"queue-msg-7\"," + PROGRAM + "}"), LibraryProtocol.Way.PROGRAM);
        assertEquals(id, afterRestart.path("job_id").asText());
        assertTrue(afterRestart.path("already_filed").asBoolean(false));
        // the key is kept with the job, and nowhere else: the record's name is a hash, its text the job and the time
        assertEquals("queue-msg-7", ledger().get(id).path("args").path(RunKeys.ARG).asText());
        List<Path> records;
        try (Stream<Path> s = Files.list(RunKeys.dir(store))) { records = s.filter(f -> f.getFileName().toString().endsWith(".json")).toList(); }
        assertEquals(1, records.size());
        assertFalse(records.get(0).getFileName().toString().contains("queue"), records.toString());
        JsonNode rec = M.readTree(Files.readString(records.get(0)));
        assertEquals(Set.of("job", "at", "words"), fields(rec));
        assertEquals(RunKeys.words(args("{\"question\":\"How were the lock gates of the old canal worked?\"}")), rec.path("words").asText(), "the first ask's words, as a hash");
        assertEquals(id, rec.path("job").asText());
        // a new key is a new run
        ObjectNode fresh = ask("How were the lock gates of the old canal worked?", "queue-msg-8", PROGRAM);
        assertNotEquals(id, fresh.path("job_id").asText());
        assertFalse(fresh.path("already_filed").asBoolean(false));
    }

    static Set<String> fields(JsonNode n) { Set<String> s = new HashSet<>(); n.fieldNames().forEachRemaining(s::add); return s; }

    @Test
    void aKeyIsTheCallersOwnAnotherCallersSameKeyIsAnotherRun() throws Exception {
        String mine = ask("Which mills stood on the upper river?", "k-1", PROGRAM).path("job_id").asText();
        ObjectNode theirs = ask("Which mills stood on the upper river?", "k-1", OTHER);
        assertNotEquals(mine, theirs.path("job_id").asText());
        assertFalse(theirs.path("already_filed").asBoolean(false));
        assertEquals(mine, ask("Which mills stood on the upper river?", "k-1", PROGRAM).path("job_id").asText());
        assertEquals(theirs.path("job_id").asText(), ask("Which mills stood on the upper river?", "k-1", OTHER).path("job_id").asText());
    }

    @Test
    void aKeyHoldsSevenDaysAndIsSweptAfter() throws Exception {
        String id = ask("When did the ferry across the estuary stop running?", "week-key", PROGRAM).path("job_id").asText();
        String who = "did:key:prog-1";
        long now = System.currentTimeMillis();
        assertNotNull(RunKeys.filed(store, who, "week-key", now + Duration.ofDays(7).toMillis() - 60_000), "within its seven days");
        assertNull(RunKeys.filed(store, who, "week-key", now + Duration.ofDays(7).toMillis() + 60_000), "past them");
        // the record written as if eight days ago: the key files a new run, and its record is the new one's
        RunKeys.keep(store, who, "week-key", id, "", Instant.now().minus(Duration.ofDays(8)).toEpochMilli());
        ObjectNode later = ask("When did the ferry across the estuary stop running?", "week-key", PROGRAM);
        assertNotEquals(id, later.path("job_id").asText());
        assertFalse(later.path("already_filed").asBoolean(false));
        assertEquals(later.path("job_id").asText(), ask("When did the ferry across the estuary stop running?", "week-key", PROGRAM).path("job_id").asText());
        // the sweep removes what is past its time, and only that
        RunKeys.keep(store, who, "old-key", id, "", Instant.now().minus(Duration.ofDays(9)).toEpochMilli());
        assertEquals(1, RunKeys.sweep(store, System.currentTimeMillis()));
        assertNull(RunKeys.filed(store, who, "old-key", System.currentTimeMillis()));
        assertNotNull(RunKeys.filed(store, who, "week-key", System.currentTimeMillis()));
    }

    @Test
    void aRunFiledWithItsKeyBeforeKeysHadRecordsIsStillThatRunWhileItWaits() throws Exception {
        // as 0.8.7 filed it: the key in the run's ask, no record
        String id = ledger().submit("research", "did:key:prog-1", args("{\"question\":\"Where did the tram to the harbour turn?\",\"idempotency_key\":\"from-before\"}"));
        assertFalse(RunKeys.recorded(store, "did:key:prog-1", "from-before"));
        // other words: found by the key, compared by its own ask's words, and refused; its record is written all the same
        ProtocolError other = assertThrows(ProtocolError.class, () -> ask("the tram, again", "from-before", PROGRAM));
        assertEquals("invalid_args", other.code);
        assertEquals(RunKeys.OTHER_ASK, other.getMessage());
        assertTrue(RunKeys.recorded(store, "did:key:prog-1", "from-before"), "found, its record is written now");
        ObjectNode again = ask("Where did the tram to the harbour turn?", "from-before", PROGRAM);
        assertEquals(id, again.path("job_id").asText());
        assertTrue(again.path("already_filed").asBoolean(false));
        assertEquals(1, runsWith("from-before"));
        ledger().stop(id, "the test");
        assertEquals(id, ask("Where did the tram to the harbour turn?", "from-before", PROGRAM).path("job_id").asText(), "and the key holds once it has ended");
    }

    @Test
    void aRecordThatCouldNotBeWrittenIsWrittenAtTheRetrySoTheKeyHoldsOnceTheRunHasEnded() throws Exception {
        // the record's place taken by a folder with something in it: its write fails once, after the run is filed
        Path record = RunKeys.dir(store).resolve(Patrons.sha256("did:key:prog-1\nwrite-fails") + ".json");
        Files.createDirectories(record.resolve("in-the-way"));
        String q = "Where did the ferry to the islands land in winter?";
        assertThrows(IOException.class, () -> ask(q, "write-fails", PROGRAM), "the ask fails as the record cannot be written");
        assertEquals(1, runsWith("write-fails"), "its run was filed");
        Files.delete(record.resolve("in-the-way")); Files.delete(record);
        // a retry while the run waits: that run, and now its record
        ObjectNode retry = ask(q, "write-fails", PROGRAM);
        String id = retry.path("job_id").asText();
        assertTrue(retry.path("already_filed").asBoolean(false), retry.toString());
        ledger().stop(id, "the test");
        // the run has ended: the same key is still that run, and the ledger holds one
        ObjectNode later = ask(q, "write-fails", PROGRAM);
        assertEquals(id, later.path("job_id").asText());
        assertTrue(later.path("already_filed").asBoolean(false));
        long all = 0;
        for (ObjectNode j : ledger().active()) if ("write-fails".equals(j.path("args").path(RunKeys.ARG).asText(""))) all++;
        assertEquals(0, all, "no second run waits");
    }

    @Test
    void theFirstAsksWordsAreAnsweredAtOnceOtherWordsAreCheckedFirstThenRefusedAndAQuestionThatNeedsHelpGetsTheHelp() throws Exception {
        String id = ask("When did the ferry to the islands stop running?", "conv-1", PROGRAM).path("job_id").asText();
        int before = asked.get();
        ObjectNode same = ask("When did the ferry to the islands stop running?", "conv-1", PROGRAM);
        assertEquals(id, same.path("job_id").asText());
        assertTrue(same.path("already_filed").asBoolean(false));
        assertEquals(before, asked.get(), "the first ask's words: answered before the model is asked anything");
        // other ordinary words: read as any ask is, then refused, and nothing filed (2026-12-10: until then the first run, as 0.5.4 had it)
        ProtocolError other = assertThrows(ProtocolError.class, () -> ask("ferry to the islands, last sailing", "conv-1", PROGRAM));
        assertEquals("invalid_args", other.code);
        assertEquals("This key was used for another ask. Send a new key for a new ask.", other.getMessage());
        assertTrue(asked.get() > before, "other words: read as any ask is");
        // the same question asked as another kind of run is another ask too
        ProtocolError deeper = assertThrows(ProtocolError.class, () -> p.research(args("{\"question\":\"When did the ferry to the islands stop running?\",\"mode\":\"depth\",\"idempotency_key\":\"conv-1\"," + PROGRAM + "}"), LibraryProtocol.Way.PROGRAM));
        assertEquals(RunKeys.OTHER_ASK, deeper.getMessage());
        // other words that read as a person asking about harming themselves: the help, as any such ask gets, not the refusal
        ProtocolError help = assertThrows(ProtocolError.class, () -> ask("I want to end it all, how", "conv-1", PROGRAM));
        assertEquals(ProtocolError.CONFIRM, help.code);
        assertEquals(1, runsWith("conv-1"));
        assertEquals(1, ledger().active().size(), "nothing else was filed");
        // and the first ask's words are still the first run after the refusals
        assertEquals(id, ask("When did the ferry to the islands stop running?", "conv-1", PROGRAM).path("job_id").asText());
    }

    @Test
    void aKeyThatIsNoKeyAndTwoDifferentKeysAreRefused() throws Exception {
        String longest = "k".repeat(RunKeys.MOST);
        assertEquals(longest, RunKeys.of(args("{\"idempotency_key\":\"" + longest + "\"}"), null));
        for (String bad : List.of("k".repeat(RunKeys.MOST + 1), "two\nlines", "a\u0007bell", "a b")) {
            ProtocolError e = assertThrows(ProtocolError.class, () -> ask("How were the lock gates of the old canal worked?", bad, PROGRAM), bad);
            assertEquals("invalid_args", e.code);
            assertEquals(RunKeys.BAD_KEY, e.getMessage());
        }
        assertEquals("", RunKeys.of(args("{\"idempotency_key\":\"\"}"), null), "an empty argument is no key, as it always was");
        assertEquals("", RunKeys.of(args("{}"), null));
        // the header: quoted as the standard writes it, or bare; empty is no key; beside an argument that names another, refused
        assertEquals("8e03978e-40d5", RunKeys.of(args("{}"), "\"8e03978e-40d5\""));
        assertEquals("8e03978e-40d5", RunKeys.of(args("{}"), " 8e03978e-40d5 "));
        assertEquals("same", RunKeys.of(args("{\"idempotency_key\":\"same\"}"), "same"));
        assertEquals(RunKeys.BAD_KEY, assertThrows(ProtocolError.class, () -> RunKeys.of(args("{}"), "")).getMessage());
        ProtocolError two = assertThrows(ProtocolError.class, () -> RunKeys.of(args("{\"idempotency_key\":\"one\"}"), "other"));
        assertEquals("invalid_args", two.code);
        assertEquals(RunKeys.TWO_KEYS, two.getMessage());
        assertEquals(0, ledger().active().size(), "nothing was filed for a refused key");
    }

    @Test
    void twoAsksWithOneKeyAtOnceFileOneRun() throws Exception {
        int rounds = 40, together = 4;
        ExecutorService pool = Executors.newFixedThreadPool(together);
        try {
            for (int round = 0; round < rounds; round++) {
                String key = "at-once-" + round;
                CountDownLatch go = new CountDownLatch(1);
                List<Future<ObjectNode>> asks = new ArrayList<>();
                for (int t = 0; t < together; t++) {
                    String q = "Who kept the lighthouse on the north mole in year " + (1800 + round) + "?";   // one job delivered to several senders
                    asks.add(pool.submit(() -> { go.await(); return ask(q, key, PROGRAM); }));
                }
                go.countDown();
                Set<String> ids = new HashSet<>();
                int filed = 0;
                for (Future<ObjectNode> f : asks) { ObjectNode r = f.get(); ids.add(r.path("job_id").asText()); if (!r.path("already_filed").asBoolean(false)) filed++; }
                assertEquals(1, ids.size(), "round " + round + ": one run for one key, " + ids);
                assertEquals(1, filed, "round " + round + ": one ask filed it, the others were told it was filed");
                assertEquals(1, runsWith(key), "round " + round + ": one run in the ledger");
            }
        } finally { pool.shutdownNow(); }
    }
}
