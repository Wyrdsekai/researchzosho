package org.researchzosho.librarian;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.researchzosho.files.SwitchHooks;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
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
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.BooleanSupplier;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Stage 4a through the shipped program's own surfaces, with no hook of the tests anywhere: every process here is the program alone (its own
 * classes and libraries, none of the tests'), started as a person starts it, in a scratch home, with stand-ins first on PATH for every
 * program of the machine it could call, and a stand-in model on this machine's loopback. A service with accounts_encryption required and a
 * master key made by its command; an account made over the operator's API, its library encrypted from its birth; a research run, a search,
 * its copy, a move (out of service and woken by the next request), its archive taken home plain, a copy of its folder unreadable after the
 * account is removed; a rotation while the service runs; a library released with its key file and opened by a person, and the sentence
 * without it; default, optional and off; a node that does not start without the master key, and starts under off as before.
 */
class LiveKeysProgramTest {
    @TempDir Path tmp;
    final HttpClient http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();
    final List<Process> started = new ArrayList<>();
    StandInModel model;

    @AfterEach void stop() throws Exception {
        for (Process p : started) { p.destroy(); p.waitFor(); }   // each by its own process: serve and node stop their libraries as they end
        if (model != null) model.close();
        for (Process p : started) assertTrue(p.descendants().noneMatch(ProcessHandle::isAlive), "nothing of a process of the test is left");
    }

    /**
     * The test's own premise: the children's class path holds no test folder, and not the folder or jar the tests' hooks (their service file
     * among them) come from. Checked before anything is started.
     */
    static void premise() throws Exception {
        String hooks = Path.of(SwitchHooks.class.getProtectionDomain().getCodeSource().getLocation().toURI()).toString();
        for (String e : alone().split(File.pathSeparator)) {
            String n = e.replace('\\', '/').replaceAll("/{2,}", "/");   // Gradle gives a Windows test JVM its class path with doubled separators
            assertFalse(n.contains("/classes/java/test") || n.contains("/resources/test"), "a test folder on the program's class path: " + e);
            assertFalse(Path.of(e).toString().equals(hooks), "the tests' hooks on the program's class path: " + e);
            if (Files.isDirectory(Path.of(e))) assertFalse(Files.exists(Path.of(e).resolve("META-INF/services/org.researchzosho.files.LayerHooks")), "the hooks' service file on the program's class path: " + e);
        }
    }

    /** The program's own class path: this one without the tests' folders (NoSwitchInTheProgramTest's rule). */
    static String alone() {
        List<String> out = new ArrayList<>();
        for (String e : System.getProperty("java.class.path").split(File.pathSeparator)) {
            String n = e.replace('\\', '/').replaceAll("/{2,}", "/");   // Gradle gives a Windows test JVM its class path with doubled separators
            if (n.contains("/classes/java/test") || n.contains("/resources/test") || n.contains("/test-classes")) continue;
            out.add(e);
        }
        return String.join(File.pathSeparator, out);
    }

    /** The stand-ins of the machine's programs: each says it ran, and does nothing. */
    Path stubs() throws IOException {
        Path d = Files.createDirectories(tmp.resolve("stubs"));
        for (String n : List.of("docker", "podman", "tailscale", "cloudflared", "systemctl", "loginctl", "journalctl", "launchctl", "nvidia-smi", "rocm-smi", "lspci", "vulkaninfo", "sudo", "curl", "ip", "lsof", "schtasks")) {
            Path s = d.resolve(n);
            Files.writeString(s, "#!/bin/sh\necho \"$0 $*\" >> \"" + tmp.resolve("stub-calls.log") + "\"\nexit 1\n");
            Files.setPosixFilePermissions(s, PosixFilePermissions.fromString("rwx------"));
        }
        return d;
    }

    ProcessBuilder program(Path home, String... args) throws IOException { return program(home, Map.of(), args); }

    ProcessBuilder program(Path home, Map<String, String> more, String... args) throws IOException {
        List<String> cmd = new ArrayList<>(List.of(ProcessHandle.current().info().command().orElse("java"), "--add-opens", "java.base/java.lang=ALL-UNNAMED", "--enable-native-access=ALL-UNNAMED",
                "-Duser.home=" + home, "-Djava.io.tmpdir=" + Files.createDirectories(home.resolve("tmp")), "-Dresearchzosho.helpers.find=off", "-Dresearchzosho.searxng=http://localhost:2",
                "-cp", alone(), "org.researchzosho.Main"));
        cmd.addAll(List.of(args));
        ProcessBuilder pb = new ProcessBuilder(cmd);
        Map<String, String> env = pb.environment();
        env.put("PATH", stubs() + File.pathSeparator + env.getOrDefault("PATH", ""));
        env.put("RESEARCHZOSHO_UPDATE", "off");
        env.put("RESEARCHZOSHO_DRIVE", model.url());
        env.put("RESEARCHZOSHO_MODEL", "stand-in");
        env.put(Scheduler.NIGHTS, "off");
        env.remove("RESEARCHZOSHO_HOME");
        env.putAll(more);
        return pb;
    }

    record Ran(int code, String out) { }

    /** A command of the program, run to its end: its exit code, and what it said (both streams). */
    Ran run(Path home, String... args) throws Exception { return run(home, Map.of(), args); }

    Ran run(Path home, Map<String, String> env, String... args) throws Exception {
        Process p = program(home, env, args).redirectErrorStream(true).start();
        p.getOutputStream().close();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        return new Ran(p.waitFor(), out);
    }

    Ran ok(Path home, String... args) throws Exception { Ran r = run(home, args); assertEquals(0, r.code(), String.join(" ", args) + ":\n" + r.out()); return r; }

    /** serve started in the background: its address, when it writes one. */
    String serve(Path home, Path root) throws Exception {
        Path address = root.resolve("address");
        Files.deleteIfExists(address);
        Process p = program(home, "serve", "--port", "0").redirectErrorStream(true).redirectOutput(tmp.resolve("serve-" + started.size() + ".log").toFile()).start();
        started.add(p);
        until("serve wrote its address", 120_000, () -> Files.exists(address) || !p.isAlive());
        assertTrue(p.isAlive(), "serve ended:\n" + read(tmp.resolve("serve-" + (started.size() - 1) + ".log")));
        return Files.readString(address).strip();
    }

    static String read(Path f) { try { return Files.readString(f); } catch (IOException e) { return ""; } }

    static void until(String what, long ms, BooleanSupplier is) throws InterruptedException {
        long end = System.currentTimeMillis() + ms;
        while (!is.getAsBoolean()) { assertTrue(System.currentTimeMillis() < end, "within " + ms + " ms: " + what); Thread.sleep(100); }
    }

    HttpResponse<String> call(String url, String key, String method, String body) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(url)).header("Authorization", "Bearer " + key);
        if (body != null) b.header("Content-Type", "application/json").method(method, HttpRequest.BodyPublishers.ofString(body)); else b.method(method, HttpRequest.BodyPublishers.noBody());
        return http.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    JsonNode json(HttpResponse<String> r, int status) throws Exception { assertEquals(status, r.statusCode(), r.body()); return Statement.M.readTree(r.body()); }

    /** The rows of the store's library_keys, by the library's id, with the master id each is under. */
    static Map<String, String> keyRows(Path db) throws Exception {
        Map<String, String> out = new TreeMap<>();
        try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + db); var st = c.createStatement(); ResultSet r = st.executeQuery("SELECT library_id, master_id FROM library_keys")) { while (r.next()) out.put(r.getString(1), r.getString(2)); }
        return out;
    }

    /** The files under {@code dir} whose bytes on the disk hold {@code word}, read by java.io. */
    static List<String> holding(Path dir, String word) throws IOException {
        List<String> found = new ArrayList<>();
        if (!Files.exists(dir)) return found;
        try (Stream<Path> s = Files.walk(dir)) {
            for (Path p : s.toList()) {
                if (!Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS)) continue;
                try (InputStream in = new FileInputStream(p.toFile())) { if (new String(in.readAllBytes(), StandardCharsets.ISO_8859_1).contains(word)) found.add(dir.relativize(p).toString()); }
            }
        }
        return found;
    }

    static void copyTree(Path from, Path to) throws IOException {
        try (Stream<Path> s = Files.walk(from)) {
            for (Path p : s.toList()) {
                Path t = to.resolve(from.relativize(p).toString());
                if (Files.isDirectory(p, LinkOption.NOFOLLOW_LINKS)) Files.createDirectories(t); else if (Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS)) Files.copy(p, t);
            }
        }
    }

    @Test
    void requiredFromItsBirthThroughTheShippedProgramsSurfaces() throws Exception {
        Assumptions.assumeTrue(File.separatorChar == '/' && System.getProperty("os.name", "").toLowerCase().startsWith("linux"), "the account service runs on Linux");
        premise();
        model = new StandInModel();
        Path home = Files.createDirectories(tmp.resolve("operator")), settings = home.resolve(".researchzosho"), root = settings.resolve("accounts"), db = root.resolve("accounts.db");
        Path master = settings.resolve("accounts-master.key"), copies = tmp.resolve("copies");
        ok(home, "settings", "set", "accounts", "on");
        ok(home, "settings", "set", "accounts_encryption", "required");
        ok(home, "settings", "set", "accounts_copies", copies.toString());
        // the run's state is asked ten times a second, as a program on a public service may not: the account's limit (120 a minute, 30 at
        // once) was spent after some four seconds of a run, and the look after the wait was refused. The limits are RateLimitsTest's
        ok(home, "settings", "set", "limit.api", "off");
        // no master key: serve does not start, and says which command makes it
        Ran refused = run(home, "serve", "--port", "0");
        assertEquals(1, refused.code(), refused.out());
        assertTrue(refused.out().contains("This service encrypts its libraries (accounts_encryption is required), and its master key is not at " + master + ". Make it with: researchzosho accounts master-key new"), refused.out());
        Ran made = ok(home, "accounts", "master-key", "new");
        assertTrue(made.out().contains("The service's master key is made: " + master + " (id "), made.out());
        assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(master)));
        String url = serve(home, root);
        String op = ok(home, "accounts", "operator-key", "new", "the live test").out().lines().filter(l -> l.startsWith(OperatorApi.PREFIX)).findFirst().orElseThrow();
        // an account over the operator's API: its library encrypted from its birth
        JsonNode account = json(call(url + OperatorApi.ROOT + "accounts", op, "POST", "{\"name\":\"map room\"}"), 201).path("account");
        String id = account.path("libraries").get(0).path("id").asText();
        assertEquals("encrypted", account.path("libraries").get(0).path("encryption").asText());
        assertTrue(keyRows(db).containsKey(id), "its key wrapped in the store");
        Path folder;
        try (Stream<Path> s = Files.list(root.resolve("libraries"))) { folder = s.filter(p -> Files.exists(p.resolve("library").resolve("researchzosho-encrypted"))).findFirst().orElseThrow(); }
        String key = json(call(url + OperatorApi.ROOT + "accounts/" + account.path("id").asText() + "/keys", op, "POST", "{\"level\":\"write\",\"label\":\"the live test\"}"), 201).path("secret").asText();
        // a research run on the stand-in model, then a search through its encrypted index
        String job = json(call(url + "/v1/research", key, "POST", "{\"question\":\"When was the lighthouse of the harbour first lit?\"}"), 200).path("job_id").asText();
        String[] runEnded = {""};   // the state the wait ended on: the run's end is read once, by the wait
        until("the run finished", 300_000, () -> { try { runEnded[0] = json(call(url + "/v1/job", key, "POST", "{\"job_id\":\"" + job + "\"}"), 200).path("job").path("state").asText(); return runEnded[0].equals("done") || runEnded[0].equals("failed"); } catch (Exception e) { return false; } });
        assertEquals("done", runEnded[0]);
        assertTrue(call(url + "/v1/frontier", key, "POST", "{}").body().contains("lighthouse"), "read back whole through the service");
        assertEquals(200, call(url + "/v1/search", key, "POST", "{\"query\":\"lighthouse harbour\"}").statusCode());
        assertEquals(List.of(), holding(folder.resolve("library"), "lighthouse"), "no word of it in the clear in its folder");
        // its copy, brought up to date after the job: sealed as it lies
        until("its copy was made", 120_000, () -> Files.isDirectory(copies.resolve(id)));
        assertEquals(List.of(), holding(copies, "lighthouse"), "no word of it in the clear in its copy");
        // a move: out of service, its folder moved under another root, woken by the next request
        String name = account.path("libraries").get(0).path("name").asText();
        ok(home, "accounts", "move", name, tmp.resolve("other-root").toString());
        assertTrue(call(url + "/v1/frontier", key, "POST", "{}").body().contains("lighthouse"), "woken where it is now");
        // its archive, taken home by a person: plain
        HttpResponse<byte[]> archive = http.send(HttpRequest.newBuilder(URI.create(url + OperatorApi.ROOT + "accounts/" + account.path("id").asText() + "/archive")).header("Authorization", "Bearer " + op).GET().build(), HttpResponse.BodyHandlers.ofByteArray());
        assertEquals(200, archive.statusCode());
        Path zip = Files.write(tmp.resolve("map-room.rzlib.zip"), archive.body());
        Path person = Files.createDirectories(tmp.resolve("person")), taken = tmp.resolve("taken-home");
        ok(person, "take", zip.toString(), taken.toString());
        assertFalse(holding(taken, "lighthouse").isEmpty(), "taken home plain: its words in the clear");
        assertFalse(Files.exists(taken.resolve("researchzosho-encrypted")));
        // a copy of its folder as it lies, then the account removed: the copy reads for nobody
        Path now;
        try (Stream<Path> s = Files.walk(tmp.resolve("other-root"))) { now = s.filter(p -> p.getFileName().toString().equals("researchzosho-encrypted")).findFirst().orElseThrow().getParent(); }
        Path stolen = tmp.resolve("a copy of its folder");
        copyTree(now, stolen);
        json(call(url + OperatorApi.ROOT + "accounts/" + account.path("id").asText() + "/remove", op, "POST", "{}"), 200);
        assertFalse(keyRows(db).containsKey(id), "its key deleted from the store");
        Path thief = Files.createDirectories(tmp.resolve("someone else"));
        Ran nobody = run(thief, Map.of("RESEARCHZOSHO_LIBRARY", stolen.toString()), "status");
        assertTrue(nobody.out().contains("is encrypted, and no account service here keeps its key"), nobody.out());
        assertEquals(List.of(), holding(stolen, "lighthouse"));
        // a rotation while serve runs: a library made between its steps, every library read throughout
        JsonNode second = json(call(url + OperatorApi.ROOT + "accounts", op, "POST", "{\"name\":\"chart room\"}"), 201).path("account");
        String key2 = json(call(url + OperatorApi.ROOT + "accounts/" + second.path("id").asText() + "/keys", op, "POST", "{\"level\":\"write\",\"label\":\"the live test\"}"), 201).path("secret").asText();
        assertEquals(200, call(url + "/v1/status", key2, "POST", "{}").statusCode());
        assertTrue(ok(home, "accounts", "master-key", "rotate").out().startsWith("No rotation is under way, and this machine's master key is the current one (id "), "rotate alone begins none");
        assertTrue(ok(home, "accounts", "master-key", "rotate", "--begin").out().startsWith("A new master key is made at " + master + ".new (id "));
        JsonNode third = json(call(url + OperatorApi.ROOT + "accounts", op, "POST", "{\"name\":\"tide room\"}"), 201).path("account");
        Ran ended = ok(home, "accounts", "master-key", "rotate");
        assertTrue(ended.out().startsWith("Every library's key is kept under the new master key ") && ended.out().contains("(2 wrapped again)"), ended.out());
        assertTrue(Files.exists(Path.of(master + ".old")) && !Files.exists(Path.of(master + ".new")));
        String key3 = json(call(url + OperatorApi.ROOT + "accounts/" + third.path("id").asText() + "/keys", op, "POST", "{\"level\":\"write\",\"label\":\"the live test\"}"), 201).path("secret").asText();
        for (String k : List.of(key2, key3)) assertEquals(200, call(url + "/v1/status", k, "POST", "{}").statusCode(), "served through the rotation");
        // the old master key destroyed as the sentence invites, and the service started again: every library opens with the new key alone
        Files.delete(Path.of(master + ".old"));
        Process before = started.remove(0);
        before.destroy();
        before.waitFor();
        String again = serve(home, root);
        for (String k : List.of(key2, key3)) assertEquals(200, call(again + "/v1/status", k, "POST", "{}").statusCode(), "opened again with the old key gone");
        JsonNode fourth = json(call(again + OperatorApi.ROOT + "accounts", op, "POST", "{\"name\":\"bell room\"}"), 201).path("account");
        assertEquals("encrypted", fourth.path("libraries").get(0).path("encryption").asText(), "and a new one made");
        // a library released with its key file: a person opens it with the file, and is told plainly without it
        String chart = second.path("libraries").get(0).path("name").asText(), chartId = second.path("libraries").get(0).path("id").asText();
        Path released = tmp.resolve("released chart room");
        Ran let = ok(home, "accounts", "release", chart, released.toString());
        Path keyFile = settings.resolve("keys").resolve(chartId + ".key");
        assertTrue(let.out().contains("It is encrypted, and stays so. Its key is in " + keyFile), let.out());
        Path reader = Files.createDirectories(tmp.resolve("reader").resolve(".researchzosho").resolve("keys"));
        Files.setPosixFilePermissions(reader, PosixFilePermissions.fromString("rwx------"));
        Files.copy(keyFile, reader.resolve(chartId + ".key"));
        Path readerHome = tmp.resolve("reader");
        Ran opened = run(readerHome, Map.of("RESEARCHZOSHO_LIBRARY", released.toString()), "status");
        assertEquals(0, opened.code(), opened.out());
        Files.delete(reader.resolve(chartId + ".key"));
        Ran without = run(readerHome, Map.of("RESEARCHZOSHO_LIBRARY", released.toString()), "status");
        assertTrue(without.out().contains("is encrypted, and its key is not on this computer: it belongs at " + reader.resolve(chartId + ".key") + ". Put back that file (from the copy you keep of it); without it nothing in the folder can be read."), without.out());
    }

    @Test
    void defaultOptionalOffAndANodeAtItsStart() throws Exception {
        Assumptions.assumeTrue(File.separatorChar == '/' && System.getProperty("os.name", "").toLowerCase().startsWith("linux"), "the account service runs on Linux");
        model = new StandInModel();
        for (String value : List.of("default", "optional", "off")) {
            Path home = Files.createDirectories(tmp.resolve(value)), root = home.resolve(".researchzosho").resolve("accounts");
            ok(home, "settings", "set", "accounts", "on");
            ok(home, "settings", "set", "accounts_encryption", value);
            if (!value.equals("off")) {
                assertEquals(1, run(home, "serve", "--port", "0").code(), value + ": not without its master key");
                ok(home, "accounts", "master-key", "new");
            }
            ok(home, "accounts", "add", "map room");
            boolean encrypted;
            try (Stream<Path> s = Files.walk(root.resolve("libraries"))) { encrypted = s.anyMatch(p -> p.getFileName().toString().equals("researchzosho-encrypted")); }
            assertEquals(value.equals("default"), encrypted, value);
            if (value.equals("off")) {
                // off: the program as before, its words and its start
                assertEquals("This service encrypts no library (accounts_encryption is off), so it has no master key and needs none.", run(home, "accounts", "master-key").out().lines().filter(l -> !l.startsWith("Note:")).findFirst().orElse(""));
                assertFalse(ok(home, "accounts").out().contains("encrypted"), "the list as before");
                String url = serve(home, root);
                Path serveLog = tmp.resolve("serve-" + (started.size() - 1) + ".log");
                // its first words come after its address is written: waited for up to the line of its copies, which comes after where encryption's would be
                until("serve said where its copies are", 60_000, () -> read(serveLog).contains("  Copies: in ") || read(serveLog).contains("  missing: No folder for the libraries' copies"));
                String log = read(serveLog);
                assertTrue(log.contains("The account service is at " + url + ". People sign in there, and each account has a library of its own.") && !log.contains("Encryption:"), log);
                // a node of it, on a machine of its own, starts as before
                Path near = Files.createDirectories(tmp.resolve("near machine"));
                ok(near, "settings", "set", "accounts_store", root.resolve("accounts.db").toString());
                ok(near, "settings", "set", "accounts_service", url);
                ok(near, "settings", "set", "accounts_root", near.resolve("libraries").toString());
                Process node = program(near, "node", "--port", "0").redirectErrorStream(true).redirectOutput(tmp.resolve("node.log").toFile()).start();
                started.add(node);
                until("the node said where it answers", 60_000, () -> read(tmp.resolve("node.log")).contains("  This address and the service's belong on a private network between the service and its machines.") || !node.isAlive());
                // its two lines, as before stage 4a (AccountsCli.node): which node, where it answers, where its libraries are, where they reach the service
                String said = read(tmp.resolve("node.log"));
                String first = said.lines().filter(l -> l.startsWith("The node ")).findFirst().orElse("");
                assertTrue(first.matches("The node node_\\w+ answers the service's calls at http://127\\.0\\.0\\.1:\\d+; its libraries are kept under " + Pattern.quote(near.resolve("libraries").toString()) + " and reach the service at " + Pattern.quote(url) + "\\."), said);
                assertEquals("  This address and the service's belong on a private network between the service and its machines.", said.lines().dropWhile(l -> !l.startsWith("The node ")).skip(1).findFirst().orElse(""));
                assertFalse(said.contains("ncrypt") || said.contains("master key"), "nothing of encryption: " + said);
            } else if (value.equals("default")) {
                // a node of this service on a machine with no copy of the master key: it does not start
                Path far = Files.createDirectories(tmp.resolve("far machine"));
                ok(far, "settings", "set", "accounts_store", root.resolve("accounts.db").toString());
                ok(far, "settings", "set", "accounts_service", "http://127.0.0.1:1");
                ok(far, "settings", "set", "accounts_encryption", value);
                Ran no = run(far, "node", "--port", "0");
                assertEquals(1, no.code(), no.out());
                assertTrue(no.out().contains("This service's libraries' keys are kept under the master key ") && no.out().contains(", which is not at " + far.resolve(".researchzosho").resolve("accounts-master.key") + " on this machine. Copy it from the service's machine to "), no.out());
            }
        }
    }
}
