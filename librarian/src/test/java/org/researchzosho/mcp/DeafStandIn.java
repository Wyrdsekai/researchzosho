package org.researchzosho.mcp;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;

/**
 * A server's program that a client may have to end in more ways than closing its input, run as a program of its own. It writes what
 * happens to it, a line each, into the file it is given: "started"; "input closed" when it read the end of its input; "told" when it is
 * told to end (its shutdown hook, which a forced end never runs); and the moment of the last two by its own clock ({@link #at}). Its
 * ways: {@code obedient} ends when its input closes; {@code deaf} sees its input close and goes on, and ends when told; {@code stubborn}
 * is deaf and goes on after it is told, until it is made to end; {@code
 * parent} is deaf and first starts a program of its own ({@code child}, which writes "child started" into the file beside it). Each
 * writes its process's number into a file of its own ({@link #pidFile}), so that a test watches the process and not the client.
 */
public final class DeafStandIn {
    private static volatile boolean ending;

    public static void main(String[] args) throws Exception {
        String way = args[0];
        Path said = Path.of(args[1]);
        write(pidFile(said), String.valueOf(ProcessHandle.current().pid()));
        if (way.equals("child")) { write(said, "child started"); Thread.sleep(600_000); return; }
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            if (ending) return;
            write(said, "told");
            write(timesFile(said), "told " + System.nanoTime() / 1_000_000);
            if (way.equals("stubborn")) { try { Thread.sleep(600_000); } catch (InterruptedException e) { Thread.currentThread().interrupt(); } }
        }));
        if (way.equals("parent")) new ProcessBuilder(command("child", childFile(said))).redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
        write(said, "started");
        if (!way.equals("obedient")) {   // deaf: the end of its input is seen and changes nothing
            Thread t = new Thread(() -> {
                try { while (System.in.read() >= 0) { /* not read */ } } catch (IOException e) { /* gone */ }
                write(said, "input closed");
                write(timesFile(said), "input closed " + System.nanoTime() / 1_000_000);
            });
            t.setDaemon(true);
            t.start();
        }
        if (way.equals("obedient")) {
            while (System.in.read() >= 0) { /* what it is sent is not read here */ }
            write(said, "input closed");
            ending = true;
            return;
        }
        Thread.sleep(600_000);
    }

    /** The command that starts this program in one of its ways, from the test classpath. */
    public static List<String> command(String way, Path said) {
        List<String> c = new ArrayList<>(StandInMcp.command());
        c.set(c.size() - 1, DeafStandIn.class.getName());
        c.add(way);
        c.add(said.toString());
        return c;
    }

    /** Where the {@code parent}'s own program writes. */
    public static Path childFile(Path said) { return said.resolveSibling(said.getFileName() + ".child"); }

    /** Where a way writes when its input closed and when it was told, in milliseconds of its own clock. */
    public static Path timesFile(Path said) { return said.resolveSibling(said.getFileName() + ".times"); }

    /** The moment, by the program's own clock, at which it wrote {@code what} into its times; -1 when it did not. */
    public static long at(Path said, String what) {
        for (String l : lines(timesFile(said))) if (l.startsWith(what + " ")) return Long.parseLong(l.substring(what.length() + 1).strip());
        return -1;
    }

    /** Where a way writes its process's number. */
    public static Path pidFile(Path said) { return said.resolveSibling(said.getFileName() + ".pid"); }

    /** The process that writes into {@code said}, once it has written its number. */
    public static ProcessHandle process(Path said) {
        List<String> n = lines(pidFile(said));
        return n.isEmpty() ? null : ProcessHandle.of(Long.parseLong(n.get(0).strip())).orElse(null);
    }

    /** The lines written so far; none when nothing is written yet. */
    public static List<String> lines(Path said) {
        try { return Files.exists(said) ? Files.readAllLines(said, StandardCharsets.UTF_8) : List.of(); } catch (IOException e) { return List.of(); }
    }

    private static synchronized void write(Path said, String line) {
        try { Files.writeString(said, line + "\n", StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.APPEND); }
        catch (IOException e) { System.err.println("could not write " + said + ": " + e); }
    }
}
