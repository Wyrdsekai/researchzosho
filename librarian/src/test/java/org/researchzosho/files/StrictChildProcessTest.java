package org.researchzosho.files;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.lang.management.ManagementFactory;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * A program a test starts as the program's own code starts a library process (ChildLibraries: this process's command line, its class
 * path) runs in strict mode too: the switch is on the command line, not in a setting of this process alone. Starts a program: gates-only.
 */
class StrictChildProcessTest {

    @Test
    void aProgramATestStartsRunsOnTheStrictLayerToo(@TempDir Path tmp) throws Exception {
        assumeTrue(Strict.on(), "strict mode (the suite's)");
        List<String> cmd = new ArrayList<>();
        cmd.add(ProcessHandle.current().info().command().orElse("java"));
        for (String a : ManagementFactory.getRuntimeMXBean().getInputArguments()) if (!a.startsWith("-Xmx") && !a.startsWith("-javaagent") && !a.startsWith("-agentlib")) cmd.add(a);
        cmd.addAll(List.of("-Xmx128m", "-cp", System.getProperty("java.class.path"), StrictChild.class.getName(), tmp.toString()));
        Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertTrue(p.waitFor(60, TimeUnit.SECONDS), "the program ended");
        assertEquals(0, p.exitValue(), out);
        assertTrue(out.contains("provider=" + StrictDefaultProvider.class.getName()), "it runs on the layer's plain world: " + out);
        assertTrue(out.contains("strict=true"), out);
        assertTrue(out.contains("escape=refused"), "and a step out is refused there: " + out);
    }
}
