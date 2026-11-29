package org.researchzosho.mcp;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.*;

/** The MCP client against the stand-in server: the handshake, the tools page by page, a call, an error, a timeout, over stdio and over Streamable HTTP. Nothing reaches the network. */
class McpClientTest {
    static final ObjectMapper M = new ObjectMapper();
    static final Duration T = Duration.ofSeconds(20);

    @Test
    void overStdioTheHandshakeListsEveryPageCallsAndKeepsStderrInTheLog(@TempDir Path tmp) throws Exception {
        Path log = tmp.resolve("logs").resolve("notes.log");
        try (McpClient c = McpClient.stdio(StandInMcp.command(), Map.of("NOTES_GREETING", "hello"), log)) {
            c.initialize(T);
            assertEquals("2025-06-18", c.protocol(), "the client offered its newest version, the server answered one it speaks, and the client took it");
            assertEquals("notes-stand-in", c.serverName());
            List<McpClient.Tool> tools = c.tools(T);
            assertEquals(List.of("search_notes", "get_note", "create_note", "notes_digest", "slow_lookup", "broken_lookup", "get_greeting", "bad name!"), tools.stream().map(McpClient.Tool::name).toList(), "three pages followed by their cursor");
            assertEquals("query", tools.get(0).inputSchema().path("required").get(0).asText());

            McpClient.Result r = c.call("search_notes", M.readTree("{\"query\": \"canvas tote\"}"), T);
            assertFalse(r.error());
            assertTrue(r.text().contains("Canvas tote bags are sewn from 12 oz duck canvas"), r.text());
            assertTrue(r.links().containsAll(List.of("https://notes.example.org/handles", "https://notes.example.org/tote-canvas")), "the result's own addresses: " + r.links());

            McpClient.Result broken = c.call("broken_lookup", M.readTree("{}"), T);
            assertTrue(broken.error() && broken.text().equals("The other index is offline."), "a tool that answered that it failed is a result marked as an error");

            McpClient.Failure unknown = assertThrows(McpClient.Failure.class, () -> c.call("no_such_tool", M.readTree("{}"), T));
            assertEquals(McpClient.Failure.Kind.ERROR, unknown.kind);
            assertEquals(-32602, unknown.code);
            assertEquals("Unknown tool: no_such_tool", unknown.said, "the server's own words, apart from the sentence");
            assertTrue(unknown.getMessage().startsWith("The server answered the call with an error (code -32602)"), unknown.getMessage());

            McpClient.Result env = c.call("get_greeting", M.readTree("{}"), T);
            assertEquals("greeting=hello library-setting=none", env.text(), "the environment named is given, the library's own settings are not");

            McpClient.Failure slow = assertThrows(McpClient.Failure.class, () -> c.call("slow_lookup", M.readTree("{\"word\": \"x\"}"), Duration.ofSeconds(1)));
            assertEquals(McpClient.Failure.Kind.TIMEOUT, slow.kind);
            assertEquals("The server gave no answer within 1 second.", slow.getMessage());
        }
        String kept = Files.readString(log);
        assertTrue(kept.contains(StandInMcp.STDERR_LINE) && kept.contains("started: "), "what the program said on stderr is in the log: " + kept);
    }

    @Test
    void aStopEndsTheWaitAtOnceOverStdioAndOverHttp(@TempDir Path tmp) throws Exception {
        try (McpClient c = McpClient.stdio(StandInMcp.command(), Map.of(), tmp.resolve("x.log"))) {
            c.initialize(T);
            long t0 = System.currentTimeMillis();
            McpClient.Failure f = assertThrows(McpClient.Failure.class, () -> c.call("slow_lookup", M.readTree("{\"word\": \"x\"}"), Duration.ofSeconds(30), () -> System.currentTimeMillis() - t0 > 300));
            assertEquals(McpClient.Failure.Kind.STOPPED, f.kind);
            assertEquals("The call was stopped before the server answered.", f.getMessage());
            assertTrue(System.currentTimeMillis() - t0 < 2500, "a person who stops a run is not kept waiting on the other program: " + (System.currentTimeMillis() - t0) + " ms");
        }
        try (StandInHttp s = new StandInHttp(null, null, null); McpClient c = McpClient.http(s.url(), Map.of())) {
            c.initialize(T);
            long t0 = System.currentTimeMillis();
            McpClient.Failure f = assertThrows(McpClient.Failure.class, () -> c.call("slow_lookup", M.readTree("{\"word\": \"x\"}"), Duration.ofSeconds(30), () -> System.currentTimeMillis() - t0 > 300));
            assertEquals(McpClient.Failure.Kind.STOPPED, f.kind);
            assertTrue(System.currentTimeMillis() - t0 < 2500, (System.currentTimeMillis() - t0) + " ms");
        }
    }

    @Test
    void overStdioACommandThatCannotStartIsSaidInASentence(@TempDir Path tmp) {
        McpClient.Failure f = assertThrows(McpClient.Failure.class, () -> McpClient.stdio(List.of(tmp.resolve("no-such-program").toString()), Map.of(), tmp.resolve("x.log")));
        assertEquals(McpClient.Failure.Kind.UNREACHABLE, f.kind);
        assertTrue(f.getMessage().startsWith("The command " + tmp.resolve("no-such-program") + " could not be started"), f.getMessage());
    }

    @Test
    void overHttpTheSessionAndTheVersionRideOnEveryRequestAndACallComesAsAStream() throws Exception {
        try (StandInHttp s = new StandInHttp("k-123", "Authorization", null)) {
            try (McpClient c = McpClient.http(s.url(), Map.of("Authorization", "Bearer k-123"))) {
                c.initialize(T);
                assertEquals("2025-06-18", c.protocol());
                assertEquals(8, c.tools(T).size());
                McpClient.Result r = c.call("search_notes", M.readTree("{\"query\": \"canvas\"}"), T);
                assertTrue(r.text().contains("Canvas tote bags") && !r.error(), "the answer read off the event stream, after a progress note and a ping: " + r.text());
            }
            for (StandInHttp.Seen seen : s.seen) {
                if (seen.rpcMethod().equals("initialize")) { assertNull(seen.session()); continue; }
                assertEquals("session-1", seen.session(), "every request after the handshake names the session: " + seen);
                assertEquals("2025-06-18", seen.version(), "and the version agreed: " + seen);
                assertEquals("Bearer k-123", seen.auth());
            }
            assertEquals(1, s.of("notifications/initialized").size());
            Thread.sleep(300);
            assertEquals(1, s.of("(answer)").size(), "the ping the server sent in the stream was answered: " + s.counts());
            assertTrue(s.seen.stream().anyMatch(x -> x.httpMethod().equals("DELETE")), "the session is ended when the client closes: " + s.counts());
        }
    }

    @Test
    void overHttpAMissingKeyAWrongVersionAndAForgottenSessionAreEachHandled() throws Exception {
        try (StandInHttp s = new StandInHttp("k-123", "x-api-key", null)) {
            try (McpClient c = McpClient.http(s.url(), Map.of())) {
                McpClient.Failure f = assertThrows(McpClient.Failure.class, () -> c.initialize(T));
                assertEquals(McpClient.Failure.Kind.REFUSED, f.kind);
                assertEquals("The server refused the call (HTTP 401): it may want a key, and none is set.", f.getMessage());
            }
            try (McpClient c = McpClient.http(s.url(), Map.of("x-api-key", "k-123"))) {
                c.initialize(T);
                s.forgetAfter = 0;
                McpClient.Result r = c.call("get_note", M.readTree("{\"id\": \"n-7\"}"), T);
                assertEquals("The note n-7 in full.", r.text(), "a server that forgot the session is greeted again and the call made once more");
                assertEquals(2, s.of("initialize").stream().filter(x -> "k-123".equals(x.apiKey())).count(), "greeted twice with the key: " + s.counts());
            }
        }
        try (StandInHttp old = new StandInHttp(null, null, "1999-01-01"); McpClient c = McpClient.http(old.url(), Map.of())) {
            McpClient.Failure f = assertThrows(McpClient.Failure.class, () -> c.initialize(T));
            assertEquals(McpClient.Failure.Kind.PROTOCOL, f.kind);
            assertTrue(f.getMessage().startsWith("The server speaks MCP version 1999-01-01, and this library speaks 2025-11-25, 2025-06-18"), f.getMessage());
        }
    }

    @Test
    void overHttpATimeoutIsSaidAndNothingAnswersIsSaid() throws Exception {
        try (StandInHttp s = new StandInHttp(null, null, null); McpClient c = McpClient.http(s.url(), Map.of())) {
            c.initialize(T);
            McpClient.Failure f = assertThrows(McpClient.Failure.class, () -> c.call("slow_lookup", M.readTree("{\"word\": \"x\"}"), Duration.ofSeconds(1)));
            assertEquals(McpClient.Failure.Kind.TIMEOUT, f.kind);
        }
        try (McpClient c = McpClient.http("http://127.0.0.1:1/mcp", Map.of())) {
            McpClient.Failure f = assertThrows(McpClient.Failure.class, () -> c.initialize(Duration.ofSeconds(5)));
            assertEquals(McpClient.Failure.Kind.UNREACHABLE, f.kind);
            assertEquals("Nothing answers at 127.0.0.1:1.", f.getMessage());
        }
    }

    /**
     * Closing a client over stdio asks the program to end by closing its input; one that does not end then is told to (SIGTERM), and one
     * that does not end when told is made to; the programs it started go with it. The client's wait after each word is shortened here
     * (McpClient.END_WAIT_MS), so that what is waited for is each program's own way of ending, never two seconds.
     */
    @Test
    @DisabledOnOs(value = OS.WINDOWS, disabledReason = "on Windows Process.destroy is a forced end: a program there is never told before it is made to end")
    void aProgramThatIgnoresItsClosedInputIsToldToEndAndOneThatIgnoresThatIsMadeToWithWhatItStarted(@TempDir Path tmp) throws Exception {
        long was = McpClient.END_WAIT_MS;
        McpClient.END_WAIT_MS = 200;
        // each wait of the client begins only once the program has said it noticed the step before it (its own line in its file), so no
        // program is told, or made to end, before it had the time to say so: on a loaded machine a program can need longer than the
        // client's shortened wait to answer a closed input or a signal (the public CI, 2026-11-28: the stubborn one was made to end
        // before its hook had written "told")
        Map<Long, Path> files = new ConcurrentHashMap<>();
        List<String> steps = new CopyOnWriteArrayList<>();
        McpClient.END_STEP = (step, program) -> {
            Path file = files.get(program.pid());
            if (file == null) return;
            steps.add(step + " " + file.getFileName());
            try { until("the program said \"" + step + "\"", () -> DeafStandIn.lines(file).contains(step) || !program.isAlive()); }
            catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        };
        try {
            // the three programs are started together, so that their starts overlap: obedient, deaf with a program of its own, stubborn
            Path obedient = tmp.resolve("obedient.txt"), deaf = tmp.resolve("deaf.txt"), stubborn = tmp.resolve("stubborn.txt");
            McpClient a = McpClient.stdio(DeafStandIn.command("obedient", obedient), Map.of(), tmp.resolve("obedient.log"));
            McpClient b = McpClient.stdio(DeafStandIn.command("parent", deaf), Map.of(), tmp.resolve("deaf.log"));
            McpClient c = McpClient.stdio(DeafStandIn.command("stubborn", stubborn), Map.of(), tmp.resolve("stubborn.log"));
            until("the three programs and the deaf one's own started", () -> DeafStandIn.lines(obedient).contains("started") && DeafStandIn.lines(deaf).contains("started")
                    && DeafStandIn.lines(DeafStandIn.childFile(deaf)).contains("child started") && DeafStandIn.lines(stubborn).contains("started"));
            ProcessHandle first = DeafStandIn.process(obedient), second = DeafStandIn.process(deaf), child = DeafStandIn.process(DeafStandIn.childFile(deaf)),
                    third = DeafStandIn.process(stubborn);
            assertTrue(first.isAlive() && second.isAlive() && child.isAlive() && third.isAlive(), "the instrument: the four programs run");
            files.put(first.pid(), obedient); files.put(second.pid(), deaf); files.put(third.pid(), stubborn);

            // the control: a program that ends when its input closes is never told. It is given a long wait to end in, which it does
            // not use: the client goes on the moment the program has ended
            McpClient.END_WAIT_MS = 20_000;
            a.close();
            McpClient.END_WAIT_MS = 200;
            until("the obedient program ended", () -> !first.isAlive());
            assertEquals(List.of("started", "input closed"), DeafStandIn.lines(obedient), "it ended by itself when its input closed, untold");

            // a program that sees its input close and goes on: told, after the client gave it its wait; the program it started goes with it
            b.close();
            until("the deaf program ended", () -> !second.isAlive());
            assertEquals(List.of("started", "input closed", "told"), DeafStandIn.lines(deaf), "told to end once its closed input had not ended it");
            long gave = DeafStandIn.at(deaf, "told") - DeafStandIn.at(deaf, "input closed");   // by the program's own clock
            assertTrue(gave >= McpClient.END_WAIT_MS * 9 / 10, "its input closed, it was given the client's wait before it was told: " + gave + " ms");
            until("the program it started ended with it", () -> !child.isAlive());

            // a program that goes on when told: made to end
            c.close();
            until("the stubborn program was made to end", () -> !third.isAlive());
            assertEquals(List.of("started", "input closed", "told"), DeafStandIn.lines(stubborn), "told first, then made to end: its hook was still waiting");
            assertEquals(List.of("input closed obedient.txt", "input closed deaf.txt", "told deaf.txt", "input closed stubborn.txt", "told stubborn.txt"), steps,
                    "the instrument: the client's steps were seen for these three programs, and the obedient one was never told");
        } finally {
            McpClient.END_WAIT_MS = was;
            McpClient.END_STEP = (step, program) -> { };
            for (String n : List.of("obedient.txt", "deaf.txt", "deaf.txt.child", "stubborn.txt")) {   // only what this test started, by its numbers
                ProcessHandle h = DeafStandIn.process(tmp.resolve(n));
                if (h != null && h.isAlive()) h.destroyForcibly();
            }
        }
    }

    /** Waits until {@code what} holds, looking every 20 ms, for at most twenty seconds. */
    static void until(String what, BooleanSupplier is) throws InterruptedException {
        long end = System.nanoTime() + 20_000_000_000L;
        while (!is.getAsBoolean()) { assertTrue(System.nanoTime() < end, "within 20 s: " + what); Thread.sleep(20); }
    }
}
