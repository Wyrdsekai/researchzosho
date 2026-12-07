package org.researchzosho.librarian;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.researchzosho.Config;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Login linger, which only the model server's install turns on (when it was off, and it keeps a record that it did), is turned off again by
 * whichever of this program's three uninstalls removes the last of its services: `model uninstall`, `service uninstall` (the library's own
 * service) or `helpers uninstall`. Until 2026-12-04 only `model uninstall` read the record, so when the library's service or the helpers went
 * last, linger stayed on. Linger the person had on before (no record) is never turned off. The service's and the helpers' installs only
 * print a hint about linger; they never turn it on. Systemd, loginctl and the helpers' machine are stand-ins; the home is a scratch one.
 */
class LingerBackTest {
    final ModelServer.Os realOs = ModelServer.os;
    final ModelServer.Runner realRunner = ModelServer.runner;
    final Service.Exec realExec = Service.EXEC;
    final HelpersInstall.Machine realMachine = HelpersInstall.MACHINE;
    final String realHome = System.getProperty("user.home");

    @TempDir Path home;
    /** The person's login linger as loginctl would report it. */
    String linger = "yes";
    final List<List<String>> ran = new ArrayList<>();

    static final String SAID = "Login linger, which the model server's install turned on, is off again: no service of this program's is left that needs it.";
    static final List<List<String>> ORDERS = List.of(
            List.of("model", "service", "helpers"), List.of("model", "helpers", "service"), List.of("service", "model", "helpers"),
            List.of("service", "helpers", "model"), List.of("helpers", "model", "service"), List.of("helpers", "service", "model"));

    ModelServer.Result run(List<String> cmd) {
        ran.add(cmd);
        if (cmd.get(0).equals("loginctl") && cmd.get(1).equals("disable-linger")) linger = "no";
        if (cmd.get(0).equals("loginctl") && cmd.get(1).equals("enable-linger")) linger = "yes";
        return new ModelServer.Result(0, cmd.get(0).equals("loginctl") && cmd.get(1).equals("show-user") ? linger + "\n" : "");
    }

    @BeforeEach void standIn() {
        System.setProperty("user.home", home.toString());
        Config.invalidate();
        ModelServer.os = ModelServer.Os.linux;
        ModelServer.runner = this::run;
        Service.EXEC = (cmd, out) -> run(cmd).code();
        HelpersInstall.MACHINE = new HelpersInstallTest.Stand();
    }

    @AfterEach void restore() {
        ModelServer.os = realOs; ModelServer.runner = realRunner; Service.EXEC = realExec; HelpersInstall.MACHINE = realMachine;
        System.setProperty("user.home", realHome);
        Config.invalidate();
    }

    Path units() { return home.resolve(".config").resolve("systemd").resolve("user"); }

    /** The three services set up for this person, linger on, and the record that the model server's install turned it on ({@code recorded}) or not. */
    void threeServices(boolean recorded) throws IOException {
        if (Files.isDirectory(units())) try (Stream<Path> s = Files.walk(units())) { for (Path p : s.sorted(Comparator.reverseOrder()).toList()) Files.delete(p); }
        Files.deleteIfExists(ModelServer.lingerKept());
        Files.createDirectories(units());
        Files.writeString(units().resolve(ModelServer.UNIT + ".service"), "[Service]\nExecStart=" + home + "/.researchzosho/model/llama-swap --config " + home + "/.researchzosho/model/config.yaml --listen 127.0.0.1:8211\n");
        Files.writeString(units().resolve(Service.NAME + ".service"), "[Service]\nExecStart=/bin/sh -c 'exec \"$0\" \"$@\"' researchzosho serve --port 4649\n");
        Files.writeString(units().resolve(HelpersCli.UNIT + ".service"), "[Service]\nExecStart=/bin/sh -c 'exec \"$0\" \"$@\"' researchzosho helpers serve --port 8217\n");
        if (recorded) {
            Files.createDirectories(ModelServer.lingerKept().getParent());
            Files.writeString(ModelServer.lingerKept(), "# ResearchZosho: `researchzosho model install` turned login linger on for user; it was off.\n");
        }
        linger = "yes";
        ran.clear();
    }

    /** One of the three uninstalls, as its command runs it; what it said. */
    String uninstall(String which) throws Exception {
        var out = new ByteArrayOutputStream();
        PrintStream to = new PrintStream(out, true, StandardCharsets.UTF_8);
        switch (which) {
            case "model" -> { String r = ModelServer.uninstall(true); assertFalse(r.startsWith("!"), r); to.println("  " + r); }
            case "service" -> assertEquals(0, Service.run("uninstall", Service.plan(Service.Os.linux, "researchzosho", 4649, 3, home), to));
            case "helpers" -> assertEquals(0, HelpersInstall.uninstall(null, to));
            default -> fail(which);
        }
        return out.toString(StandardCharsets.UTF_8);
    }

    @Test
    void lingerTheModelServersInstallTurnedOnGoesWithTheLastServiceInEveryOrder() throws Exception {
        for (List<String> order : ORDERS) {
            threeServices(true);
            for (int i = 0; i < order.size(); i++) {
                String said = uninstall(order.get(i));
                boolean last = i == order.size() - 1;
                assertEquals(last ? "no" : "yes", linger, order + ": after " + order.get(i) + " uninstall\n" + said);
                assertEquals(!last, Files.isRegularFile(ModelServer.lingerKept()), order + ": the record goes with linger, after " + order.get(i));
                assertEquals(last, said.contains(SAID), order + ": the one sentence, said by the last uninstall only:\n" + said);
            }
            assertEquals(1, ran.stream().filter(c -> c.contains("disable-linger")).count(), order + ": " + ran);
        }
    }

    @Test
    void lingerThePersonHadOnStaysInEveryOrder() throws Exception {
        for (List<String> order : ORDERS) {
            threeServices(false);
            String said = "";
            for (String which : order) said += uninstall(which);
            assertEquals("yes", linger, order + "\n" + said);
            assertFalse(said.contains("linger") || said.contains("Linger"), order + ": nothing is said of it\n" + said);
            assertFalse(ran.stream().anyMatch(c -> c.get(0).equals("loginctl")), order + ": loginctl is not even asked: " + ran);
        }
    }

    @Test
    void eachUninstallSaysItTheWayItSaysTheRest() throws Exception {
        threeServices(true);
        uninstall("model"); uninstall("helpers");
        String service = uninstall("service");
        assertTrue(service.endsWith("\n  " + SAID + "\n"), "under the line that says the service was removed:\n" + service);
        threeServices(true);
        uninstall("model"); uninstall("service");
        String helpers = uninstall("helpers");
        assertTrue(helpers.contains("\n" + SAID + "\nThe models stay as they are"), "before the line that says what stays:\n" + helpers);
        threeServices(true);
        uninstall("service"); uninstall("helpers");
        String model = uninstall("model");
        assertTrue(model.strip().startsWith("removed the service and the proxy; the model files in ") && model.strip().endsWith(" stay. " + SAID), model);
        // a service of this program's that is still there keeps linger on, whichever it is; one on another card of the helpers too
        threeServices(true);
        Files.writeString(units().resolve(HelpersCli.UNIT + "-gpu2.service"), "[Service]\nExecStart=/bin/sh -c 'exec \"$0\" \"$@\"' researchzosho helpers serve --port 8218 --gpu 2\n");
        uninstall("model"); uninstall("service");
        var out = new ByteArrayOutputStream();
        assertEquals(0, HelpersInstall.uninstall("cpu", new PrintStream(out, true)));   // no set on the processor: nothing removed
        assertEquals("yes", linger);
        assertEquals(0, HelpersInstall.uninstall(null, new PrintStream(out, true)));   // both sets
        assertEquals("no", linger, out.toString());
    }
}
