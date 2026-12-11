package org.researchzosho.files;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.lang.management.ManagementFactory;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.SplittableRandom;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A conversion killed for real: a process encrypting a folder of a couple of thousand files is killed (SIGKILL, no chance to tidy) at a
 * random moment after it has begun, again and again, each time started anew, until it finishes; then the same opening it. After every
 * kill a look at the folder says "converting", never "record lost", and every file is whole in one form or the other; at the end the tree is
 * the one it began as, byte for byte, with modes and times. Starts programs: gates-only.
 */
class ConversionKillTest {
    @TempDir Path tmp;

    static Process child(String... args) throws IOException { return program(ConversionChild.class, args); }

    /** The program {@code main} of the tests' own, started with this test's class path and Java. */
    static Process program(Class<?> main, String... args) throws IOException {
        List<String> cmd = new ArrayList<>();
        cmd.add(ProcessHandle.current().info().command().orElse("java"));
        for (String a : ManagementFactory.getRuntimeMXBean().getInputArguments()) if (!a.startsWith("-Xmx") && !a.startsWith("-javaagent") && !a.startsWith("-agentlib")) cmd.add(a);
        cmd.addAll(List.of("-Xmx256m", "-cp", System.getProperty("java.class.path"), main.getName()));
        cmd.addAll(List.of(args));
        return new ProcessBuilder(cmd).redirectErrorStream(true).start();
    }

    @Test
    void killedAgainAndAgainEachWayItEndsAsItBegan() throws Exception {
        long seed = new SplittableRandom().nextLong();
        SplittableRandom r = new SplittableRandom(seed);
        Path at = Files.createDirectory(tmp.resolve("lib")), keys = tmp.resolve("keys");   // made by the key's writing, its owner's alone (on Windows its access list)
        for (String d : List.of("raw", "catalog", "灯台の記録", "z".repeat(150))) {
            Path f = Files.createDirectories(at.resolve(d).resolve("inner"));
            for (int i = 0; i < 500; i++) {
                byte[] b = new byte[i % 97 == 0 ? 600_000 : 200 + r.nextInt(9000)];
                r.nextBytes(b);
                Files.write((i % 3 == 0 ? f : f.getParent()).resolve((i % 11 == 0 ? "y".repeat(150) : "page") + i + ".md"), b);
            }
        }
        Files.createSymbolicLink(at.resolve("raw/to-catalog"), Path.of("../catalog"));
        Map<String, String> before = ConversionTest.snapshot(at, false);
        KeyFile.write(keys, "lib_k", Keys.newKeyBytes());
        int kills = 0;
        for (Conversion.Way way : Conversion.Way.values()) {
            for (int round = 0; ; round++) {
                Process p = child(way.name(), at.toString(), keys.toString(), "lib_k");
                BufferedReader out = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8));
                String first = out.readLine();   // the child's own word that it has begun converting
                boolean killed = false;
                if (first != null && first.startsWith("done") && round < 6) {
                    int lines = r.nextInt(1500);
                    for (int i = 0; i < lines && out.readLine() != null; i++) { /* let it go on so far */ }
                    p.destroyForcibly();
                    killed = true;
                    kills++;
                }
                StringBuilder rest = new StringBuilder(first == null ? "" : first + "\n");
                if (!killed) for (String l; (l = out.readLine()) != null; ) rest.append(l).append('\n');   // a killed child's output is closed with it
                assertTrue(p.waitFor(60, TimeUnit.SECONDS), "the child ended");
                if (!killed) { assertEquals(0, p.exitValue(), rest.toString()); assertTrue(rest.toString().contains("finished"), rest.toString()); break; }
                Layer.Look look = Layer.look(Layer.platform(at));
                assertNull(look.lost(), "seed " + seed + ": a look after a kill says the record is lost");
                if (Files.exists(at.resolve(Conversion.MARK), LinkOption.NOFOLLOW_LINKS)) assertTrue(look.converting(), "seed " + seed + ": a look after a kill does not say converting");
            }
            assertNull(Conversion.marked(at), "no mark once " + way + " is through");
            if (way == Conversion.Way.ENCRYPT) {
                Path sealed = Layer.wrap(at, new Keys.RecordSource(Layer.LIBRARY, null));
                Keys.personFolder(() -> keys);
                try {
                    SealedRoot sr = ((SealedProvider) ((LayerPath) sealed).fs.provider).sealed;
                    assertEquals(List.of(), SealGuard.check(sr), "seed " + seed + ": nothing clear under the encrypted root");
                    ConversionTest.sameTree(before, ConversionTest.snapshot(sealed, false), "seed " + seed + ": the same tree through the layer");
                } finally { Keys.personFolder(null); Layer.letGoRoot(Layer.platform(at).toAbsolutePath().normalize(), null); }
            }
        }
        assertFalse(Files.exists(at.resolve(RootRecord.NAME)));
        ConversionTest.sameTree(before, ConversionTest.snapshot(at, false), "seed " + seed + ": the tree as it began");
        assertTrue(kills >= 2, "killed at least once each way (" + kills + ")");
    }
}
