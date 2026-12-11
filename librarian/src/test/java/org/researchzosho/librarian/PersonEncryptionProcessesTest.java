package org.researchzosho.librarian;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.researchzosho.Config;
import org.researchzosho.files.Conversion;
import org.researchzosho.files.Keys;
import org.researchzosho.files.Layer;
import org.researchzosho.files.RootRecord;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.lang.management.ManagementFactory;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A single person's library and the other processes of the program (stage 4b): a command that holds the library (a research run at a
 * terminal, an assistant's MCP server) keeps the conversion out until it ends, and changes nothing meanwhile; a process that opens the
 * library while it is converted is refused in a sentence; the service's start converts what is owed, its port saying meanwhile how far
 * it has come, to a page, the API and MCP. Starts programs and opens a port: gates-only.
 */
class PersonEncryptionProcessesTest {
    static final ObjectMapper M = new ObjectMapper();
    @TempDir Path tmp;
    String realHome;
    Path lib, home;
    final List<Process> started = new ArrayList<>();

    @BeforeEach void scratch() throws IOException {
        realHome = System.getProperty("user.home");
        home = tmp.resolve("home");
        System.setProperty("user.home", home.toString());
        Config.invalidate();
        UseLock.forget(); Keys.noHome(); PersonEncryption.forget();
        lib = tmp.resolve("lib");
        LibraryStore s = new LibraryStore(Layer.asItLies(lib));
        s.init();
        s.identity();
        Files.createDirectories(s.rawDir());
        Files.writeString(s.rawDir().resolve("lamp.md"), "the harbour lamp", StandardCharsets.UTF_8);
    }

    @AfterEach void back() throws Exception {
        for (Process p : started) { p.getOutputStream().close(); p.destroy(); p.waitFor(); }
        if (realHome == null) return;
        Config.set(PersonEncryption.SETTING, "");
        UseLock.forget(); Keys.noHome(); PersonEncryption.forget();
        System.setProperty("user.home", realHome);
        Config.invalidate();
    }

    Process child(String... args) throws IOException {
        List<String> cmd = new ArrayList<>();
        cmd.add(ProcessHandle.current().info().command().orElse("java"));
        for (String a : ManagementFactory.getRuntimeMXBean().getInputArguments()) if (!a.startsWith("-Xmx") && !a.startsWith("-javaagent") && !a.startsWith("-agentlib") && !a.startsWith("-Duser.home")) cmd.add(a);
        cmd.addAll(List.of("-Xmx256m", "-Duser.home=" + home, "-cp", System.getProperty("java.class.path"), UseLockChild.class.getName()));
        cmd.addAll(List.of(args));
        Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
        started.add(p);
        return p;
    }

    @Test
    void anotherCommandHoldingTheLibraryKeepsTheConversionOutUntilItEnds() throws Exception {
        Process holder = child("hold", lib.toString());
        BufferedReader out = new BufferedReader(new InputStreamReader(holder.getInputStream(), StandardCharsets.UTF_8));
        assertEquals("holding", out.readLine(), "the other command opened the library");
        PersonEncryption.keys(lib);
        long was = PersonEncryption.WAIT_MS;
        PersonEncryption.WAIT_MS = 1_500;
        PersonEncryption.Refused r;
        try { r = assertThrows(PersonEncryption.Refused.class, () -> PersonEncryption.convert(lib, Conversion.Way.ENCRYPT, null)); }
        finally { PersonEncryption.WAIT_MS = was; }
        assertEquals(Pages.t(EncryptionWords.HELD_BY, Pages.t(EncryptionWords.HOLDER_COMMAND, holder.pid(), "search")), r.getMessage(), "the holder named, in the person's words");
        assertEquals(r.getMessage(), PersonEncryption.progress().stopped(), "and written where every surface reads it");
        assertFalse(RootRecord.in(lib), "nothing changed");
        assertEquals(null, Conversion.marked(lib));
        holder.getOutputStream().close();   // the other command ends
        assertTrue(holder.waitFor(30, TimeUnit.SECONDS));
        PersonEncryption.Done d = PersonEncryption.convert(lib, Conversion.Way.ENCRYPT, null);
        assertTrue(RootRecord.in(lib));
        assertTrue(d.said().get(d.said().size() - 1).startsWith("The library is encrypted: "), d.said().toString());
    }

    @Test
    void aProcessThatOpensTheLibraryWhileItIsConvertedIsRefusedInASentence() throws Exception {
        try (UseLock.Exclusive held = UseLock.exclusive(lib, 1000)) {
            assertNotNull(held);
            Process reader = child("read", lib.toString());
            String said = new String(reader.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            assertTrue(reader.waitFor(30, TimeUnit.SECONDS));
            assertTrue(said.contains("refused: " + Pages.t(EncryptionWords.IN_USE_BY_CONVERSION, lib)), said);
        }
        Process reader = child("read", lib.toString());
        String said = new String(reader.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertTrue(said.contains("read: the harbour lamp"), "let go: opened as ever\n" + said);
    }

    static int freePort() throws IOException { try (ServerSocket s = new ServerSocket(0)) { return s.getLocalPort(); } }

    @Test
    void theServicesStartConvertsWhatIsOwedAndItsDoorSaysHowFarItHasCome() throws Exception {
        int port = freePort();
        HttpClient http = HttpClient.newHttpClient();
        try (ConvertingDoor door = ConvertingDoor.open("127.0.0.1", port)) {
            door.say(EncryptionWords.door(Conversion.Way.ENCRYPT, 12, 40));
            HttpResponse<String> page = http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/chat")).GET().build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(503, page.statusCode());
            assertTrue(page.body().contains(Pages.esc(Pages.t(EncryptionWords.DOOR, 12, 40))), page.body());
            HttpResponse<String> api = http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/v1/search")).POST(HttpRequest.BodyPublishers.ofString("{}")).build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(503, api.statusCode());
            assertEquals(Pages.t(EncryptionWords.DOOR, 12, 40), M.readTree(api.body()).path("error").path("message").asText());
            HttpResponse<String> mcp = http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/mcp")).POST(HttpRequest.BodyPublishers.ofString("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/call\"}")).build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(Pages.t(EncryptionWords.DOOR, 12, 40), M.readTree(mcp.body()).path("error").path("message").asText());
            // through a relay or a proxy (anyone the person's own computer does not stand for): the bare sentence, no counts (B-L8)
            HttpResponse<String> relayed = http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/v1/search")).header("X-Forwarded-For", "203.0.113.9").POST(HttpRequest.BodyPublishers.ofString("{}")).build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(503, relayed.statusCode());
            assertEquals(Pages.t(EncryptionWords.DOOR_BARE), M.readTree(relayed.body()).path("error").path("message").asText());
        }
        // what the second step left owed, carried out at the start, behind the door, which is gone after it
        PersonEncryption.keys(lib);
        PersonEncryption.owe(Conversion.Way.ENCRYPT, lib.toAbsolutePath().normalize());
        LibraryStore after = ConvertingDoor.atServeStart(new LibraryStore(Layer.asItLies(lib)), "127.0.0.1", port);
        assertTrue(RootRecord.in(lib));
        assertEquals(null, PersonEncryption.owed());
        assertEquals("the harbour lamp", Files.readString(after.rawDir().resolve("lamp.md")), "the library opened afresh, through its key");
        try (ServerSocket again = new ServerSocket(port)) { assertEquals(port, again.getLocalPort(), "the door let go of the port"); }
    }
}
