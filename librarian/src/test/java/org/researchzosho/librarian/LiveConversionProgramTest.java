package org.researchzosho.librarian;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.researchzosho.files.Layer;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.SplittableRandom;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * Stage 4b through the shipped program alone (its own classes, none of the tests'), as a person runs it, in a scratch home, with stand-ins
 * first on PATH for every program of the machine it could call. A single person: the first step with no terminal (nothing encrypted, the
 * keys made), the second only from a terminal (a real one, given by script), status, and off again. A service: a library made under off,
 * the setting changed to required, the library found pending and converted by the service's node while it is asleep, the service killed
 * in the middle of it and started again, the conversion finished from where it stood. Starts programs: gates-only.
 */
class LiveConversionProgramTest {
    @TempDir Path tmp;
    final List<Process> started = new ArrayList<>();
    /** The files where a stand-in systemctl notes the servers it started (each stopped by its number at the end). */
    final List<Path> pidLists = new ArrayList<>();
    StandInModel model;

    @AfterEach void stop() throws Exception {
        for (Path list : pidLists) {
            if (!Files.exists(list)) continue;
            for (String line : Files.readAllLines(list)) if (!line.isBlank()) ProcessHandle.of(Long.parseLong(line.strip())).ifPresent(h -> { h.destroy(); try { h.onExit().get(30, TimeUnit.SECONDS); } catch (Exception e) { h.destroyForcibly(); } });
        }
        for (Process p : started) { p.destroy(); p.waitFor(); }
        if (model != null) model.close();
        for (Process p : started) assertTrue(p.descendants().noneMatch(ProcessHandle::isAlive), "nothing of a process of the test is left");
    }

    Path stubs() throws IOException {
        Path d = Files.createDirectories(tmp.resolve("stubs"));
        // every outside tool stood in, the model servers' and the helpers' setup among them (python, pip, uv, git, npm): a started service sets up no helper
        for (String n : List.of("docker", "podman", "tailscale", "cloudflared", "systemctl", "loginctl", "journalctl", "launchctl", "nvidia-smi", "rocm-smi", "lspci", "vulkaninfo", "sudo", "curl", "wget", "ip", "lsof", "schtasks",
                "python", "python3", "pip", "pip3", "uv", "git", "npm", "npx", "ollama", "llama-server")) {
            Path s = d.resolve(n);
            if (Files.exists(s)) continue;   // a stand-in a test wrote itself (a systemctl that restarts the service)
            Files.writeString(s, "#!/bin/sh\necho \"$0 $*\" >> \"" + tmp.resolve("stub-calls.log") + "\"\nexit 1\n");
            Files.setPosixFilePermissions(s, PosixFilePermissions.fromString("rwx------"));
        }
        return d;
    }

    List<String> command(Path home, String... args) throws IOException {
        List<String> cmd = new ArrayList<>(List.of(ProcessHandle.current().info().command().orElse("java"), "--add-opens", "java.base/java.lang=ALL-UNNAMED", "--enable-native-access=ALL-UNNAMED",
                "-Duser.home=" + home, "-Djava.io.tmpdir=" + Files.createDirectories(home.resolve("tmp")), "-Dresearchzosho.helpers.find=off", "-Dresearchzosho.searxng=http://localhost:2",
                "-cp", LiveKeysProgramTest.alone(), "org.researchzosho.Main"));
        cmd.addAll(List.of(args));
        return cmd;
    }

    ProcessBuilder program(Path home, Map<String, String> more, List<String> cmd) throws IOException {
        ProcessBuilder pb = new ProcessBuilder(cmd);
        Map<String, String> env = pb.environment();
        env.put("PATH", stubs() + File.pathSeparator + env.getOrDefault("PATH", ""));
        env.put("RESEARCHZOSHO_UPDATE", "off");
        env.put("RESEARCHZOSHO_DRIVE", model.url());
        env.put("RESEARCHZOSHO_MODEL", "stand-in");
        env.put(Scheduler.NIGHTS, "off");
        env.put("RESEARCHZOSHO_LOCAL_HELPERS", "off");   // no helper set up from the network
        env.remove("RESEARCHZOSHO_HOME");
        env.putAll(more);
        return pb;
    }

    /**
     * Whether a file is there, looked at by java.io. The test writes and reads the libraries as they lie on the disk ({@link Layer#asItLies}
     * and java.io): they are the programs' own, made plain and encrypted by the children, and the tests' switch ({@code -Player=encrypted})
     * would otherwise encrypt them with a key of this process's, or ask for a key it does not have.
     */
    static boolean there(Path p) { return new File(p.toString()).exists(); }

    /** The files under {@code dir} that hold {@code word} as they lie on the disk, walked by java.io (as {@link #there}). */
    static List<String> holding(Path dir, String word) throws IOException {
        List<String> found = new ArrayList<>();
        Deque<File> left = new ArrayDeque<>(List.of(new File(dir.toString())));
        while (!left.isEmpty()) {
            File f = left.pop();
            File[] in = f.listFiles();
            if (in != null) { left.addAll(List.of(in)); continue; }
            if (f.isFile() && read(f.toPath()).contains(word)) found.add(f.getPath());
        }
        return found;
    }

    /** A file's text, read by java.io (as {@link #there}). */
    static String read(Path p) throws IOException { try (InputStream in = new FileInputStream(p.toString())) { return new String(in.readAllBytes(), StandardCharsets.UTF_8); } }

    record Ran(int code, String out) { }

    Ran run(Path home, Map<String, String> env, String... args) throws Exception {
        Process p = program(home, env, command(home, args)).redirectErrorStream(true).start();
        p.getOutputStream().close();   // no terminal: what an agent's shell gives
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        return new Ran(p.waitFor(), out);
    }

    /** The same command in a terminal (a pseudo-terminal script gives it), the person typing {@code typed}. */
    Ran terminal(Path home, Map<String, String> env, String typed, String... args) throws Exception {
        List<String> cmd;
        if (System.getProperty("os.name", "").toLowerCase().contains("mac")) { cmd = new ArrayList<>(List.of("script", "-q", "/dev/null")); cmd.addAll(command(home, args)); }   // BSD's script: the command after its file
        else cmd = List.of("script", "-q", "-e", "-c", command(home, args).stream().map(a -> "'" + a.replace("'", "'\\''") + "'").collect(Collectors.joining(" ")), "/dev/null");   // util-linux's
        Process p = program(home, env, cmd).redirectErrorStream(true).start();
        OutputStream in = p.getOutputStream();
        in.write(typed.getBytes(StandardCharsets.UTF_8));
        in.flush();   // left open until the program has ended: BSD's script hands the end of its input to the terminal as one more key
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        int code = p.waitFor();
        in.close();
        return new Ran(code, out);
    }

    Ran ok(Path home, Map<String, String> env, String... args) throws Exception { Ran r = run(home, env, args); assertEquals(0, r.code(), String.join(" ", args) + ":\n" + r.out()); return r; }

    static void until(String what, long ms, BooleanSupplier is) throws InterruptedException { until(what, ms, is, () -> ""); }

    /** Waits for {@code is}; a wait that gives up says {@code last}, what it read last (the store's row, the folder's marks). */
    static void until(String what, long ms, BooleanSupplier is, Supplier<String> last) throws InterruptedException {
        long end = System.currentTimeMillis() + ms;
        while (!is.getAsBoolean()) { if (System.currentTimeMillis() >= end) fail("within " + ms + " ms: " + what + "; last read: " + last.get()); Thread.sleep(20); }
    }

    @Test
    void aPersonTurnsItOnInTwoStepsTheSecondAtATerminalAndOffAgain() throws Exception {
        Assumptions.assumeTrue(File.separatorChar == '/' && Files.isExecutable(Path.of("/usr/bin/script")), "a terminal given by script (util-linux)");
        LiveKeysProgramTest.premise();
        model = new StandInModel();
        Path home = Files.createDirectories(tmp.resolve("person")), library = tmp.resolve("person-library"), keys = home.resolve(".researchzosho").resolve("keys");
        Map<String, String> env = Map.of("RESEARCHZOSHO_LIBRARY", library.toString());
        ok(home, env, "init");
        Files.createDirectories(Layer.asItLies(library.resolve("raw")));
        Files.writeString(Layer.asItLies(library.resolve("raw").resolve("lamp.md")), "the lighthouse of the harbour");
        // no terminal: the first step alone
        Ran first = ok(home, env, "settings", "set", "encryption", "on");
        assertTrue(first.out().contains("Before the library is encrypted, copy its keys.\nIts keys were made in " + keys + ":\n"), first.out());
        assertTrue(first.out().contains("When you have copied it, confirm in a terminal with: researchzosho settings set encryption on, or on the settings page: /settings"), first.out());   // no service has written down its address yet: the page's path, no port
        assertFalse(there(library.resolve("researchzosho-encrypted")), "nothing encrypted");
        assertTrue(there(keys.resolve("home.key")), "the keys made");
        // a terminal, the person's yes
        Ran yes = terminal(home, env, "yes\n", "settings", "set", "encryption", "on");
        assertEquals(0, yes.code(), yes.out());
        assertTrue(yes.out().contains("Have you copied the folder " + keys + "? Type yes to encrypt the library now:"), yes.out());
        assertTrue(yes.out().contains("The library is encrypted: "), yes.out());
        assertTrue(there(library.resolve("researchzosho-encrypted")));
        assertEquals(List.of(), holding(library, "lighthouse"), "no word of it in the clear");
        Ran status = ok(home, env, "status");
        assertTrue(status.out().contains("  encryption: on, the library and your own content are encrypted (keys in " + keys + ")"), status.out());
        // off: refused with no terminal; with the person's yes, opened, the keys left
        Ran refused = run(home, env, "settings", "set", "encryption", "off");
        assertEquals(1, refused.code(), refused.out());
        assertTrue(refused.out().contains(Pages.t(EncryptionWords.AGENT_OFF, "/settings")), refused.out());
        Ran off = terminal(home, env, "yes\n", "settings", "set", "encryption", "off");
        assertTrue(off.out().contains("The library is no longer encrypted: "), off.out());
        assertFalse(there(library.resolve("researchzosho-encrypted")));
        assertEquals("the lighthouse of the harbour", read(library.resolve("raw").resolve("lamp.md")));
        assertTrue(there(keys.resolve("home.key")), "the keys stay");
    }

    /** A library's state and its conversion's row in the store, read by the test as a program reads a file: "state|files_done|files". */
    static String row(Path db, String name) throws Exception {
        try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + db); var st = c.createStatement();
             ResultSet r = st.executeQuery("SELECT l.state, COALESCE(c.files_done, -1), COALESCE(c.files, -1) FROM libraries l LEFT JOIN conversions c ON c.library_id = l.id WHERE l.name = '" + name + "'")) {
            return r.next() ? r.getString(1) + "|" + r.getLong(2) + "|" + r.getLong(3) : "";
        }
    }

    /** What a wait of the service's conversion read last: the store's row, the marks in the folder, the end of the service's log. */
    static String said(Path db, String name, Path library, Path log) {
        String r;
        try { r = row(db, name); } catch (Exception e) { r = e.toString(); }
        String tail;
        try { List<String> lines = Files.readAllLines(log); tail = String.join("\n", lines.subList(Math.max(0, lines.size() - 8), lines.size())); } catch (IOException e) { tail = e.toString(); }
        return "row " + r + ", mark " + there(library.resolve("researchzosho-converting")) + ", record " + there(library.resolve("researchzosho-encrypted")) + ", the service's log ends:\n" + tail;
    }

    @Test
    void requiredConvertsALibraryMadeBeforeOnItsNodeKilledInTheMiddleAndFinishedAfter() throws Exception {
        Assumptions.assumeTrue(File.separatorChar == '/' && System.getProperty("os.name", "").toLowerCase().startsWith("linux"), "the account service runs on Linux");
        LiveKeysProgramTest.premise();
        model = new StandInModel();
        Path home = Files.createDirectories(tmp.resolve("operator")), settings = home.resolve(".researchzosho"), root = settings.resolve("accounts"), db = root.resolve("accounts.db");
        Map<String, String> none = Map.of();
        ok(home, none, "settings", "set", "accounts", "on");
        ok(home, none, "accounts", "add", "reading room");   // under off: plain
        Path folder;
        try (Stream<Path> s = Files.list(root.resolve("libraries"))) { folder = s.findFirst().orElseThrow(); }
        Path library = folder.resolve("library");
        Files.createDirectories(Layer.asItLies(library.resolve("raw")));
        SplittableRandom r = new SplittableRandom(4);
        for (int i = 0; i < 6000; i++) {   // enough files that a kill lands in the middle
            byte[] b = new byte[200 + r.nextInt(3000)];
            for (int j = 0; j < b.length; j++) b[j] = (byte) ('a' + r.nextInt(26));
            Files.write(Layer.asItLies(library.resolve("raw").resolve("page-" + i + ".md")), b);
        }
        Files.writeString(Layer.asItLies(library.resolve("raw").resolve("lamp.md")), "the lighthouse of the harbour");
        ok(home, none, "settings", "set", "accounts_encryption", "required");
        ok(home, none, "accounts", "master-key", "new");
        String name = folder.getFileName().toString();
        assertTrue(ok(home, none, "accounts", "list").out().contains(EncryptionWords.WORD_PENDING), "pending, and what happens next");
        // the service starts; its node finds the library asleep and pending, and converts it; killed once it has begun
        Path log = tmp.resolve("serve-0.log");
        Process serve = program(home, none, command(home, "serve", "--port", "0")).redirectErrorStream(true).redirectOutput(log.toFile()).start();
        started.add(serve);
        until("the conversion began", 180_000, () -> there(library.resolve("researchzosho-converting")) || !serve.isAlive(), () -> said(db, name, library, log));
        Thread.sleep(r.nextInt(2500));   // somewhere in its first seconds
        serve.destroyForcibly();   // SIGKILL: no chance to tidy
        assertTrue(serve.waitFor(30, TimeUnit.SECONDS));
        String mid = row(db, name);
        System.out.println("the kill landed at (state|files done|files): " + mid);
        assertTrue(mid.startsWith("converting|") || mid.startsWith("active|-1"), "out of service while half done, or done before the kill: " + mid + "\n" + Files.readString(log));
        if (mid.startsWith("converting|")) {
            String listed = ok(home, none, "accounts", "list").out();
            assertTrue(listed.contains("being encrypted: "), listed);
        }
        // started again: finished from where it stood
        Path log2 = tmp.resolve("serve-1.log");
        Process again = program(home, none, command(home, "serve", "--port", "0")).redirectErrorStream(true).redirectOutput(log2.toFile()).start();
        started.add(again);
        until("the conversion finished", 300_000, () -> { try { return row(db, name).equals("active|-1|-1") && there(library.resolve("researchzosho-encrypted")) && !there(library.resolve("researchzosho-converting")); } catch (Exception e) { return false; } },
                () -> said(db, name, library, log2));
        assertTrue(ok(home, none, "accounts", "list").out().contains("  encrypted"), "encrypted");
        assertEquals(List.of(), holding(library, "lighthouse"), "no word of it in the clear in its folder");
        assertTrue(LiveKeysProgramTest.keyRows(db).size() == 1, "its key wrapped in the store");
    }

    // ---- a person's service, restarted as systemd restarts it ----

    static final Pattern AT = Pattern.compile("The Librarian is at http://127\\.0\\.0\\.1:(\\d+)");

    static int portOf(Path log, long ms) throws InterruptedException {
        until("the service is up (" + log + ")", ms, () -> { try { return AT.matcher(read(log)).find() || read(log).contains("Exception in thread \"main\""); } catch (IOException e) { return false; } });
        try { Matcher m = AT.matcher(read(log)); assertTrue(m.find(), read(log)); return Integer.parseInt(m.group(1)); } catch (IOException e) { throw new AssertionError(e); }
    }

    /**
     * A stand-in systemctl that restarts the person's service as systemd does: stops the recorded server by its number, starts it again
     * (its log serve-restart-N.log), and notes its number; and the service's definition, as `service install` leaves it, so the program
     * finds a service installed to restart.
     */
    void serviceOf(Path home, Path logs, Path pids, Map<String, String> env) throws IOException {
        Path d = Files.createDirectories(tmp.resolve("stubs"));
        Path pidFile = home.resolve(".researchzosho").resolve("researchzosho.pid"), counter = logs.resolve("restarts");
        StringBuilder exports = new StringBuilder();
        for (Map.Entry<String, String> e : env.entrySet()) exports.append("export ").append(e.getKey()).append("='").append(e.getValue().replace("'", "'\\''")).append("'\n");
        String serve = command(home, "serve", "--port", "0").stream().map(a -> "'" + a.replace("'", "'\\''") + "'").collect(Collectors.joining(" "));
        Path s = d.resolve("systemctl");
        Files.writeString(s, "#!/bin/sh\necho \"systemctl $*\" >> \"" + tmp.resolve("stub-calls.log") + "\"\n" + exports
                + "case \"$*\" in *restart*)\n"
                + "  old=$(cat \"" + pidFile + "\" 2>/dev/null)\n"
                + "  if [ -n \"$old\" ]; then kill \"$old\" 2>/dev/null; i=0; while kill -0 \"$old\" 2>/dev/null && [ $i -lt 300 ]; do sleep 0.1; i=$((i+1)); done; fi\n"
                + "  n=$(cat \"" + counter + "\" 2>/dev/null || echo 0); n=$((n+1)); echo $n > \"" + counter + "\"\n"
                + "  nohup " + serve + " > \"" + logs + "/serve-restart-$n.log\" 2>&1 < /dev/null &\n"
                + "  echo $! >> \"" + pids + "\"\n"
                + "  exit 0;;\nesac\nexit 1\n");
        Files.setPosixFilePermissions(s, PosixFilePermissions.fromString("rwx------"));
        Path definition = Service.plan(Service.Os.linux, "researchzosho", LibrarianDaemon.DEFAULT_PORT, 3, home).definition();
        Files.createDirectories(definition.getParent());
        Files.writeString(definition, "[Service]\nExecStart=researchzosho serve\n");
    }

    /** An MCP client over stdio, as an agent host keeps the program's MCP server open all day. */
    static final class Mcp {
        final Process p; final OutputStream in; final BlockingQueue<JsonNode> said = new LinkedBlockingQueue<>(); final AtomicInteger ids = new AtomicInteger(1);
        Mcp(Process p) {
            this.p = p; this.in = p.getOutputStream();
            Thread t = new Thread(() -> {
                try (BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
                    for (String l; (l = r.readLine()) != null; ) { try { said.add(new ObjectMapper().readTree(l)); } catch (IOException notJson) { /* a line of its own */ } }
                } catch (IOException ended) { /* the server ended */ }
            }, "mcp-reader");
            t.setDaemon(true);
            t.start();
        }
        synchronized JsonNode call(String method, String params) throws Exception {
            int id = ids.incrementAndGet();
            in.write(("{\"jsonrpc\":\"2.0\",\"id\":" + id + ",\"method\":\"" + method + "\",\"params\":" + params + "}\n").getBytes(StandardCharsets.UTF_8));
            in.flush();
            long end = System.currentTimeMillis() + 60_000;
            while (System.currentTimeMillis() < end) { JsonNode m = said.poll(500, TimeUnit.MILLISECONDS); if (m != null && m.path("id").asInt(-1) == id) return m; }
            throw new AssertionError("no answer to " + method);
        }
        /** A tool's answer that is the door's: the library is being converted. */
        static boolean door(JsonNode m) { return m.path("result").path("isError").asBoolean(false) && m.path("result").path("structuredContent").path("error").path("code").asText().equals("converting"); }
    }

    /**
     * B-H1, the reader's case: with the person's service running (restarted as systemd restarts it) and an agent host's MCP server open on
     * the library, the person's yes at the command line encrypts the library, and the command says so. The MCP server lets go of the library
     * meanwhile, answers its calls at the door (converting, how far), and reads the library again after, in its new form.
     */
    @Test
    void withTheServiceRunningTheCommandsYesEncryptsTheLibraryAndAnOpenMcpServerStepsAside() throws Exception {
        Assumptions.assumeTrue(File.separatorChar == '/' && System.getProperty("os.name", "").toLowerCase().startsWith("linux") && Files.isExecutable(Path.of("/usr/bin/script")), "a terminal given by script (util-linux); systemd's restart stood in");
        LiveKeysProgramTest.premise();
        model = new StandInModel();
        Path home = Files.createDirectories(tmp.resolve("person")), logs = Files.createDirectories(tmp.resolve("logs")), pids = logs.resolve("pids"), library = home.resolve("researchzosho-library");
        pidLists.add(pids);
        Map<String, String> env = Map.of("RESEARCHZOSHO_SERVICE", "1");
        serviceOf(home, logs, pids, env);
        ok(home, env, "init");
        Files.createDirectories(Layer.asItLies(library.resolve("raw")));
        for (int i = 0; i < 3000; i++) Files.writeString(Layer.asItLies(library.resolve("raw").resolve("page-" + i + ".md")), "a page of the harbour, number " + i + " ".repeat(4000));
        Files.writeString(Layer.asItLies(library.resolve("raw").resolve("lamp.md")), "the lighthouse of the harbour");
        Process serve = program(home, env, command(home, "serve", "--port", "0")).redirectErrorStream(true).redirectOutput(logs.resolve("serve-0.log").toFile()).start();
        started.add(serve);
        portOf(logs.resolve("serve-0.log"), 120_000);
        Process mcpProcess = program(home, env, command(home, "mcp")).redirectError(logs.resolve("mcp.log").toFile()).start();
        started.add(mcpProcess);
        Mcp mcp = new Mcp(mcpProcess);
        mcp.call("initialize", "{\"protocolVersion\":\"2025-06-18\",\"capabilities\":{},\"clientInfo\":{\"name\":\"the test\",\"version\":\"1\"}}");
        assertFalse(Mcp.door(mcp.call("tools/call", "{\"name\":\"library_status\",\"arguments\":{}}")), "the MCP server reads the plain library");
        // a real process's entry among the holders says what it is (the program itself started, not a stand-in that says its own name)
        String[] entry = Files.readString(home.resolve(".researchzosho").resolve(UseLock.HOLDERS).resolve(Long.toString(mcpProcess.pid()))).strip().split(" ", 3);
        assertEquals("mcp", entry.length > 2 ? entry[2] : "", "the MCP server's own entry names it, so a conversion it stood in the way of would say what it is");
        // the agent host asks now and then while the person gives the yes
        List<JsonNode> heard = new CopyOnWriteArrayList<>();
        AtomicBoolean asking = new AtomicBoolean(true);
        Thread agent = new Thread(() -> { while (asking.get()) { try { heard.add(mcp.call("tools/call", "{\"name\":\"library_status\",\"arguments\":{}}")); Thread.sleep(300); } catch (Exception e) { return; } } }, "agent");
        agent.start();
        Ran yes;
        try { yes = terminal(home, env, "yes\n", "settings", "set", "encryption", "on"); }
        finally { asking.set(false); agent.join(70_000); }
        assertEquals(0, yes.code(), yes.out());
        assertTrue(yes.out().contains(Pages.t(EncryptionWords.FOLLOWING)), yes.out());
        assertTrue(yes.out().contains("The library is encrypted: "), "the command says it ended: " + yes.out());
        assertTrue(there(library.resolve("researchzosho-encrypted")), "the library IS encrypted");
        assertEquals(List.of(), holding(library, "lighthouse"), "no word of it in the clear");
        assertTrue(heard.stream().anyMatch(Mcp::door), "the MCP server answered at the door while it was converted: " + heard.size() + " answers");
        List<String> doors = heard.stream().filter(Mcp::door).map(m -> m.path("result").path("content").path(0).path("text").asText()).toList();
        assertTrue(doors.stream().anyMatch(t -> t.matches("The library is being encrypted: [1-9][0-9]* of [1-9][0-9]* files done\\..*")), "and how far it has come: " + doors);
        JsonNode after = mcp.call("tools/call", "{\"name\":\"library_status\",\"arguments\":{}}");
        assertFalse(Mcp.door(after) || after.path("result").path("isError").asBoolean(false), "and reads the library again after, encrypted: " + after);
        mcpProcess.getOutputStream().close();
    }

    /**
     * B-H1: a process that holds the library and does not step aside (a long command of the program's): after a minute the conversion names
     * it in the person's own words on the command, the page and status, nothing is changed, and off takes the wish back.
     */
    @Test
    void aHolderThatDoesNotStepAsideIsNamedOnEverySurfaceAndOffTakesTheWishBack() throws Exception {
        Assumptions.assumeTrue(File.separatorChar == '/' && System.getProperty("os.name", "").toLowerCase().startsWith("linux") && Files.isExecutable(Path.of("/usr/bin/script")), "a terminal given by script (util-linux); systemd's restart stood in");
        LiveKeysProgramTest.premise();
        model = new StandInModel();
        Path home = Files.createDirectories(tmp.resolve("person")), logs = Files.createDirectories(tmp.resolve("logs")), pids = logs.resolve("pids"), library = home.resolve("researchzosho-library");
        pidLists.add(pids);
        Map<String, String> env = Map.of("RESEARCHZOSHO_SERVICE", "1");
        serviceOf(home, logs, pids, env);
        ok(home, env, "init");
        Files.createDirectories(Layer.asItLies(library.resolve("raw")));
        Files.writeString(Layer.asItLies(library.resolve("raw").resolve("lamp.md")), "the lighthouse of the harbour");
        Process serve = program(home, env, command(home, "serve", "--port", "0")).redirectErrorStream(true).redirectOutput(logs.resolve("serve-0.log").toFile()).start();
        started.add(serve);
        portOf(logs.resolve("serve-0.log"), 120_000);
        // a command of the program's that holds the library and does not let go (the test's own stand-in for a long one)
        List<String> hold = new ArrayList<>(List.of(ProcessHandle.current().info().command().orElse("java"), "-Duser.home=" + home, "-cp", System.getProperty("java.class.path"), UseLockChild.class.getName(), "hold", library.toString()));
        Process holder = new ProcessBuilder(hold).redirectErrorStream(true).start();
        started.add(holder);
        assertEquals("holding", new BufferedReader(new InputStreamReader(holder.getInputStream(), StandardCharsets.UTF_8)).readLine());
        String named = Pages.t(EncryptionWords.HELD_BY, Pages.t(EncryptionWords.HOLDER_COMMAND, holder.pid(), "search"));
        Ran yes = terminal(home, env, "yes\n", "settings", "set", "encryption", "on");
        assertEquals(1, yes.code(), yes.out());
        assertTrue(yes.out().contains(named), "the command names what holds it: " + yes.out());
        assertFalse(there(library.resolve("researchzosho-encrypted")), "nothing changed");
        Ran status = run(home, env, "status");
        assertTrue(status.out().contains(EncryptionWords.STATUS_WANTED_ON) && status.out().contains(named), "status: " + status.out());
        int port = portOf(logs.resolve("serve-restart-1.log"), 120_000);
        String page = HttpClient.newHttpClient().send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/settings")).GET().build(), HttpResponse.BodyHandlers.ofString()).body();
        assertTrue(page.contains(Pages.esc(Pages.t(EncryptionPage.STATE_WANTED))) && page.contains(Pages.esc(named)) && page.contains(Pages.esc(Pages.t(EncryptionPage.PAGE_TAKE_BACK))), "the page: " + page.substring(Math.max(0, page.indexOf("id=\"encryption\"")), Math.min(page.length(), page.indexOf("id=\"encryption\"") + 1500)));
        Ran off = terminal(home, env, "", "settings", "set", "encryption", "off");
        assertEquals(0, off.code(), off.out());
        assertTrue(off.out().contains(Pages.t(EncryptionWords.TAKEN_BACK, home.resolve(".researchzosho").resolve("keys"))), off.out());
        assertTrue(run(home, env, "status").out().contains("encryption: off"));
        holder.getOutputStream().close();
    }

}
