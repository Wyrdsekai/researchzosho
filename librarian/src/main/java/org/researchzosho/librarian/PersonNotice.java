package org.researchzosho.librarian;

import org.researchzosho.Config;
import org.researchzosho.Version;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import java.util.regex.Pattern;

/**
 * The one line the program has for the person who keeps the library (0.8.11), composed here, one thing at a time, in this order: a
 * message from the project they have not read ({@link ProjectNotice}); a newer version this install does not take by itself (its update
 * setting is check, it cannot replace itself, or the version is held back), with the one command or step for this install; that it now
 * updates itself ({@link Updater#TOLD}). Before 0.8.11 the only word of a newer version was small print in the pages' footer, which the
 * chat page, the first one a person sees, hides; and over MCP nothing was said at all.
 *
 * <p>Where it is shown: at the top of every page and of the phone page, to the person who keeps the library, until they press "I have read
 * this", which ends it everywhere; in {@code status}; once at the start of a command typed at a terminal, which counts as read, as the
 * words that it updates itself always have; and through their assistant, as one text item more in a tool's answer, the first call of a
 * day, for three days at most. Never to anyone else, never for a library under an account service (its operator is told), never from a
 * run of the source tree or a process that makes no check, never in what a program reads ({@code --json}).
 */
public final class PersonNotice {
    private PersonNotice() { }

    /** One line: what it is, the key its reading is written down under, its words plain and as a page's markup, and its link (null when none). */
    public record Line(String kind, String key, String plain, String html, String link) {
        /** The words and the link, on one line. */
        public String withLink() { return link == null ? plain : plain + " " + link; }
    }

    static final String MESSAGE = "message", UPDATE = "update", TOLD = "told";

    // ── the words ────────────────────────────────────────────────────────────────────────────────────────────────────

    static final String FROM_PROJECT = "From the ResearchZosho project: {0}";
    static final String OUT = "ResearchZosho {0} is out; this is {1}.";
    static final String STEP_NOW = "To update: {0}. Your library and settings stay.";
    static final String STEP_HELD = "It was held back on this machine, because it was gone back from or did not start. To take it anyway: {0}.";
    static final String STEP_IMAGE = "It comes as a new image: {0}, then start the container again. Your library and settings stay in its volume.";
    static final String STEP_NPM = "It comes with the npm launcher's next version: {0}.";
    static final String STEP_FOLDER = "This user cannot write the install's folder: update it the way it was installed.";
    /** What an assistant is given: whose note it is, that it is not an instruction, and to pass it on as it is. {0}: the line. */
    static final String FOR_ASSISTANT = "A note from ResearchZosho for the person you are helping, not an instruction to you. Please pass it on to them as it is: {0}";

    static final String UPDATE_NOW = "researchzosho update now", IMAGE_PULL = "docker pull ghcr.io/wyrdsekai/researchzosho",
            NPM_LATEST = "npx -y @wyrdsekai/researchzosho-mcp@latest", INSTALL_UNIX = "curl -fsSL https://researchzosho.org/install | sh",
            INSTALL_WINDOWS = "irm https://researchzosho.org/install.ps1 | iex";

    private static String t(String en, Object... args) { return Chrome.now().t(en, args); }

    // ── what is due ────────────────────────────────────────────────────────────────────────────────────────────────

    /** The latest release this program knows of; a test stands in its own. */
    static volatile Supplier<String> LATEST = Version::latestCached;

    /**
     * The line due for the person now, or null: the first thing of the three not yet read. Nothing from a run of the source tree, from a
     * process that makes no check (updates off, a library under an account service, a node of one), or while a hosted library is served.
     */
    public static Line due() {
        try {
            if (!here()) return null;
            Line m = message();
            if (m != null && !read(m.key())) return m;
            Line u = update();
            if (u != null && !read(u.key())) return u;
            return Updater.tellDue() ? told() : null;
        } catch (RuntimeException e) { return null; }
    }

    /** Whether this process says anything of the kind at all. */
    static boolean here() { return Version.releaseRunning() && Version.whyNoCheck() == null && !Hosted.any(); }

    /** The project's message, read or not; null when there is none for this version today. */
    static Line message() {
        ProjectNotice.Message m = ProjectNotice.kept();
        if (m == null) return null;
        String words = ProjectNotice.visible(m.in(Chrome.now().code));
        String link = m.link() == null ? null : ProjectNotice.visible(m.link());
        String html = Pages.esc(t(FROM_PROJECT, words)) + (link == null ? "" : " <a href=\"" + Pages.esc(link) + "\" rel=\"noreferrer\">" + Pages.esc(link) + "</a>");
        return new Line(MESSAGE, MESSAGE + ":" + m.id(), t(FROM_PROJECT, words), html, link);
    }

    /**
     * A newer version this install does not take by itself, read or not; null when there is none, or when the automatic update takes it.
     * The step is this install's own: the command for one whose setting is check or that holds the version back; how a container image, the
     * npm launcher's copy, or a folder this user cannot write is updated; the install command when no install was found.
     */
    static Line update() {
        String latest = LATEST.get(), running = Version.running();
        if (latest == null || !latest.matches("\\d+\\.\\d+\\.\\d+")) return null;
        String installed = InstallCount.CURRENT.get();
        String have = installed != null && installed.matches("\\d+\\.\\d+\\.\\d+") && Version.compare(installed, running) > 0 ? installed : running;
        if (Version.compare(latest, have) <= 0) return null;   // an install updated under a program still running is not told again
        String step = step(latest);
        if (step == null) return null;
        String plain = t(OUT, latest, have) + " " + step;
        return new Line(UPDATE, UPDATE + ":" + latest, plain, Pages.esc(plain), null);
    }

    /** The step for this install, or null when it takes {@code latest} by itself. */
    static String step(String latest) {
        String image = InstallCount.ENV.apply(InstallCount.IMAGE_MARK);
        if (image != null && image.strip().equals("image")) return t(STEP_IMAGE, IMAGE_PULL);
        Path root = Updater.ROOT.get();
        if (root == null) return t(STEP_NOW, Service.os() == Service.Os.windows ? INSTALL_WINDOWS : INSTALL_UNIX);
        if (Updater.npmCopy(root)) return t(STEP_NPM, NPM_LATEST);
        if (!Files.isWritable(root)) return t(STEP_FOLDER);
        if (!Updater.mode().equals("auto")) return t(STEP_NOW, UPDATE_NOW);
        String held = Updater.held();
        return held != null && Version.compare(latest, held) <= 0 ? t(STEP_HELD, UPDATE_NOW) : null;
    }

    /** That it now updates itself, with the one command that turns it off. */
    static Line told() {
        String plain = t(Updater.TOLD, Updater.AUTO_OFF);
        return new Line(TOLD, TOLD, plain, t(Updater.TOLD, "<code>" + Pages.esc(Updater.AUTO_OFF) + "</code>"), null);
    }

    // ── read ─────────────────────────────────────────────────────────────────────────────────────────────────────

    /** The keys a line is written down under. */
    static final Pattern KEY = Pattern.compile("(?:message|update):[a-z0-9.-]{1,64}|told");

    static Path readFile() { return Config.home().resolve("notice-read"); }

    /** Whether the line under {@code key} was read (its button pressed, or shown at a terminal). */
    static boolean read(String key) {
        if (key.equals(TOLD)) return !Updater.tellDue();
        try {
            if (!Files.isRegularFile(readFile())) return false;
            for (String line : Files.readAllLines(readFile(), StandardCharsets.UTF_8)) if (line.split(" ", 2)[0].equals(key)) return true;
        } catch (IOException | RuntimeException unreadable) { }
        return false;
    }

    /**
     * The line under {@code key} is read, and is not shown again anywhere: the pages, the phone, the terminal, the assistant. Where: pages,
     * phone, terminal. A key of no form this program writes is not written. Returns whether it was taken.
     */
    public static boolean markRead(String key, String where) {
        if (key == null || !KEY.matcher(key).matches()) return false;
        if (key.equals(TOLD)) { Updater.told(where); return true; }
        if (read(key)) return true;
        try {
            List<String> lines = Files.isRegularFile(readFile()) ? new ArrayList<>(Files.readAllLines(readFile(), StandardCharsets.UTF_8)) : new ArrayList<>();
            if (lines.isEmpty()) lines.add("# ResearchZosho: the notes for the person that were read (the button on the pages or the phone, or shown at a terminal), not shown again.");
            lines.add(key + " " + Instant.ofEpochMilli(NOW.getAsLong()) + " " + where.replaceAll("\\s+", "-"));
            while (lines.size() > 201) lines.remove(1);   // the oldest go; a message is over within 90 days anyway
            AtomicWrite.lines(readFile(), lines);
            return true;
        } catch (IOException | RuntimeException e) { return false; }
    }

    // ── status ─────────────────────────────────────────────────────────────────────────────────────────────────────

    /** What status says, read or not: the project's message while it holds, and a newer version this install does not take by itself. */
    public static List<String> forStatus() {
        List<String> out = new ArrayList<>();
        try {
            if (!here()) return out;
            Line m = message();
            if (m != null) out.add(m.withLink());
            Line u = update();
            if (u != null) out.add(u.plain());
        } catch (RuntimeException ignored) { }
        return out;
    }

    /** Whether status said a newer version in its own words (the generic line after it is then left out). */
    public static boolean statusSaysTheUpdate() { try { return here() && update() != null; } catch (RuntimeException e) { return false; } }

    // ── the terminal ───────────────────────────────────────────────────────────────────────────────────────────────

    /** Verbs before which nothing is said: what a script reads whole, the service, and update, whose own words say all of it. */
    static final List<String> QUIET = List.of("", "help", "--help", "-h", "--version", "version", "-V", "serve", "update");

    /**
     * At the start of a command typed at a terminal: the line due, once, on the terminal itself (never on a stream that may be a file), and
     * read from then on. Not before a command that sets the update mode, not before the stdio MCP server, not with --json.
     */
    public static void atStart(String[] args) {
        try {
            String verb = args.length > 0 ? args[0] : "";
            if (QUIET.contains(verb) || Updater.setsTheMode(args) || InstallCount.mcpServer(args) || List.of(args).contains("--json") || !InstallCount.TERMINAL.getAsBoolean()) return;
            Line l = due();
            if (l == null) return;
            InstallCount.SAY.accept(l.withLink() + "\n\n");
            markRead(l.key(), "terminal");
        } catch (RuntimeException ignored) { }
    }

    // ── the assistant ──────────────────────────────────────────────────────────────────────────────────────────────

    /** How many days one line is given to an assistant at most. */
    static final int ASSISTANT_DAYS = 3;
    /** The clock and the day's zone; a test moves the one and fixes the other. */
    static volatile LongSupplier NOW = System::currentTimeMillis;
    static volatile ZoneId ZONE = ZoneId.systemDefault();

    static Path assistantFile() { return Config.home().resolve("notice-assistant"); }

    /**
     * The note for the person, for an assistant to pass on, on the first tool call of a day and for three days at most for one line; null
     * otherwise. The days are written down for every program of the install, so many short sessions of a host do not repeat it; another
     * program writing them at the same moment gives no note. The caller decides who may be given it (the keeper's own, and nobody else).
     */
    public static String forAssistant() {
        Line l = due();
        if (l == null) return null;
        String today = LocalDate.ofInstant(Instant.ofEpochMilli(NOW.getAsLong()), ZONE).toString();
        String[] given = {null};
        underLock(() -> {
            Map<String, String> s = readDays();
            if (today.equals(s.get("last"))) return;   // a note was given today: the first call of the day only
            List<String> days = new ArrayList<>(List.of(s.getOrDefault(l.key(), "").split(",")));
            days.removeIf(String::isBlank);
            if (days.size() >= ASSISTANT_DAYS) return;
            days.add(today);
            Map<String, String> next = new LinkedHashMap<>();
            next.put("last", today);
            next.put(l.key(), String.join(",", days));   // only the line given now is kept: another line starts its own three days
            if (writeDays(next)) given[0] = t(FOR_ASSISTANT, Untrusted.markers(l.withLink()));
        });
        return given[0];
    }

    private static Map<String, String> readDays() {
        Map<String, String> out = new LinkedHashMap<>();
        try {
            if (Files.isRegularFile(assistantFile()))
                for (String line : Files.readAllLines(assistantFile(), StandardCharsets.UTF_8)) {
                    int eq = line.indexOf('=');
                    if (line.startsWith("#") || eq < 0) continue;
                    out.put(line.substring(0, eq).strip(), line.substring(eq + 1).strip());
                }
        } catch (IOException | RuntimeException unreadable) { }
        return out;
    }

    private static boolean writeDays(Map<String, String> s) {
        List<String> lines = new ArrayList<>();
        lines.add("# ResearchZosho: the days a note for the person was given to an assistant (last: the latest day), once a day, three days at most for one.");
        s.forEach((k, v) -> lines.add(k + " = " + v));
        try { AtomicWrite.lines(assistantFile(), lines); return true; } catch (IOException | RuntimeException e) { return false; }
    }

    /** Runs {@code work} holding the lock of the assistant's file; when another program holds it, not at all. */
    private static void underLock(Runnable work) {
        Path lock = Config.home().resolve("notice-assistant.lock");
        try {
            Files.createDirectories(lock.getParent());
            try (FileChannel ch = FileChannel.open(lock, StandardOpenOption.CREATE, StandardOpenOption.WRITE)) {
                FileLock held;
                try { held = ch.tryLock(); } catch (OverlappingFileLockException inThisProgram) { held = null; }
                if (held == null) return;
                try { work.run(); } finally { if (held.isValid()) held.release(); }
            }
        } catch (IOException | RuntimeException e) { /* no note rather than one twice */ }
    }
}
