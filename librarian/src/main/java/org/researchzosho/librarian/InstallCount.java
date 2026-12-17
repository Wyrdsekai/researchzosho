package org.researchzosho.librarian;

import org.researchzosho.Config;
import org.researchzosho.Version;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.Console;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.SecureRandom;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

/**
 * The install count (0.8.8): the check for a newer version carries a random id made for this install, on three occasions only: the first
 * check after the program was installed (from its very first check: the purpose is to count the installs, those used only through an agent
 * host too), the first after its version changed (made by the update itself as soon as the new version is in place, {@link
 * Version#afterUpdate}), and the first 30 days or more after the site last accepted one (a 2xx). Until the site has accepted it, it is
 * owed, and it is tried again at most once in 24 hours. Never to GitHub, never with a check asked by hand; never with the setting
 * {@code install_count} off, nor once any process of the install has seen {@code DO_NOT_TRACK} (kept in the install's own record until
 * {@code settings set install_count on}); never from a process that makes no check ({@link Version#whyNoCheck}); and never unless the mark
 * that it is being tried was written and read back. The notice says all this wherever it can be shown (the installers, once at a terminal,
 * once as the band on the pages, the container image's start lines), and holds nothing back: "told" only keeps it from being shown twice.
 * The id is derived from nothing; deleting its file makes a new one, sent as a new install's, at a later check.
 */
public final class InstallCount {
    private InstallCount() { }

    private static final Logger LOG = LoggerFactory.getLogger(InstallCount.class);

    public static final String SETTING = "RESEARCHZOSHO_INSTALL_COUNT";
    /** Set by the container image, whose documents say the notice and whose start lines print it, once. */
    public static final String IMAGE_MARK = "RESEARCHZOSHO_NOTICE";
    static final long DAY_MS = 24L * 3600 * 1000, MONTH_MS = 30 * DAY_MS;
    /** How the notice names the two ways to turn the count off, the places {0} and {1} of {@link #NOTICE}. */
    public static final String OFF_COMMAND = "researchzosho settings set install_count off", OFF_ENV = "DO_NOT_TRACK=1";
    /**
     * The notice, as the terminal, the pages' band, the installers, the npm launcher and the privacy page say it: everything the check
     * sends, when, and the reason.
     */
    public static final String NOTICE = "ResearchZosho checks researchzosho.org for a newer version once a day (sooner only to try again after a check "
            + "that failed), and when you run researchzosho update. The check sends the version you run and your system (such as Linux on x64). When "
            + "the site does not answer, and once a week, GitHub is asked for the latest release as well. When ResearchZosho is installed, when it "
            + "updates, and once a month after that, the check to researchzosho.org also sends a random id made for this install, at most once a day. "
            + "The site notes the country the request came from and keeps it with the id. It does not keep your IP address: the web server's log holds a shortened address, enough for the country, for 14 days. We count "
            + "installs in use by version, system and country to know which versions and systems to keep supporting, how fast a fix reaches people, "
            + "and which languages and countries' sources to work on. Nothing from your library is sent. To turn the count off: {0} (or set {1}).";
    /** The page that says what is kept, and for how long. */
    public static final String PRIVACY = "https://researchzosho.org/privacy.html";

    /** The environment, whether a person is at a terminal, where the terminal's words go, and the clock; a test stands them in. */
    static volatile Function<String, String> ENV = System::getenv;
    /** The version the install runs now, as its pointer names it; null where that cannot be read (a run from the source tree). */
    static volatile Supplier<String> CURRENT = InstallCount::installedNow;
    static volatile BooleanSupplier TERMINAL = Interaction::interactive;
    static volatile Consumer<String> SAY = InstallCount::onTheTerminal;
    static volatile LongSupplier NOW = System::currentTimeMillis;
    private static final SecureRandom RANDOM = new SecureRandom();
    /** What this process has seen: told, DO_NOT_TRACK written down, the id tried (a floor in memory, whatever the disk says). */
    private static volatile boolean toldSeen, offMarked;
    private static volatile long triedHere;
    private static final AtomicBoolean SAID_WRITE = new AtomicBoolean();

    static Path idFile() { return Config.home().resolve("install-id"); }
    static Path recordFile() { return Config.home().resolve("install-count"); }

    /** The notice with the two ways to turn it off in their places. */
    public static String notice() { return NOTICE.replace("{0}", OFF_COMMAND).replace("{1}", OFF_ENV); }

    /** The words written on the terminal itself, never on a stream that may be a file; nothing when there is no terminal. */
    static void onTheTerminal(String text) {
        Console c = System.console();
        if (c == null) return;
        c.writer().print(text);
        c.writer().flush();
    }

    /** The threads that check in the background of a program whose output is read (an update, the stdio MCP server): they say nothing. */
    private static final ThreadLocal<Boolean> SILENT = ThreadLocal.withInitial(() -> false);

    /** This thread says nothing, not even in the program's log. */
    public static void quiet() { SILENT.set(true); }

    /** A file of the settings folder that could not be written: said once per process in the program's log, never on the terminal. */
    public static void writeFailed(Path file, Exception e) {
        if (SILENT.get()) return;
        if (SAID_WRITE.compareAndSet(false, true))
            LOG.warn("The settings folder could not be written ({}: {}). The check for a newer version keeps to its wait in memory, and no install id is sent until it can be written.", file, e.toString());
    }

    // ── the switch: the setting, and DO_NOT_TRACK, for the whole install ─────────────────────────────────────────────────

    /**
     * Why no id is made or sent; null when the count is on. DO_NOT_TRACK seen by any process of the install is written down in the install's
     * record, so every other process (the service, which does not have the person's shell) keeps to it too, until the setting is set on.
     */
    public static String whyOff() {
        String dnt = ENV.apply("DO_NOT_TRACK");
        if (dnt != null && !dnt.isBlank() && !dnt.strip().equals("0")) { markOff(); return "DO_NOT_TRACK is set"; }
        String s = Config.get(SETTING);
        if (s != null && s.strip().equalsIgnoreCase("off")) return "install_count is off";
        Record r = read();
        if (r.off() != null) return "DO_NOT_TRACK was set";
        return null;
    }

    private static void markOff() {
        if (offMarked) return;
        try {
            Record r = read();
            if (r.off() == null) write(r.with("off", Instant.ofEpochMilli(NOW.getAsLong()).toString() + " DO_NOT_TRACK"));
            offMarked = true;
        } catch (IOException e) { writeFailed(recordFile(), e); }
    }

    /** The setting was set (by the command line, the settings page or the chat): on takes back what DO_NOT_TRACK wrote down. */
    static void settingSet(String value) {
        if (value == null || !value.strip().equalsIgnoreCase("on")) return;
        try {
            Record r = read();
            if (r.off() != null) write(r.with("off", null));
            offMarked = false;
        } catch (IOException e) { writeFailed(recordFile(), e); }
    }

    /** Whether this process counts: it makes the check, and the count is on. */
    public static boolean counts() { return Version.whyNoCheck() == null && whyOff() == null; }

    // ── the install's record ────────────────────────────────────────────────────────────────────────────────────────────

    /** The count's file: when the notice was shown and where, what the site last accepted, when an id was last tried, and DO_NOT_TRACK. */
    record Record(String told, String id, String version, long sent, String why, long tried, String off) {
        boolean wasTold() { return told != null && !told.isBlank(); }
        Record with(String key, Object v) {
            return new Record(key.equals("told") ? (String) v : told, key.equals("id") ? (String) v : id, key.equals("version") ? (String) v : version,
                    key.equals("sent") ? (Long) v : sent, key.equals("why") ? (String) v : why, key.equals("tried") ? (Long) v : tried, key.equals("off") ? (String) v : off);
        }
    }

    static Record read() {
        Map<String, String> m = new LinkedHashMap<>();
        try {
            if (Files.isRegularFile(recordFile()))
                for (String line : Files.readAllLines(recordFile(), StandardCharsets.UTF_8)) {
                    int eq = line.indexOf('=');
                    if (line.startsWith("#") || eq < 0) continue;
                    String v = line.substring(eq + 1).strip();
                    if (!v.isEmpty()) m.put(line.substring(0, eq).strip(), v);
                }
        } catch (IOException | RuntimeException unreadable) { }
        return new Record(m.get("told"), m.get("id"), m.get("version"), millis(m.get("sent")), m.get("why"), millis(m.get("tried")), m.get("off"));
    }

    static long millis(String iso) { try { return iso == null ? 0 : Instant.parse(iso).toEpochMilli(); } catch (RuntimeException e) { return 0; } }

    static String iso(long ms) { return ms <= 0 ? "" : Instant.ofEpochMilli(ms).toString(); }

    /** Written whole beside it and moved over it, owner-only, as install-id is. */
    static void write(Record r) throws IOException {
        String b = "# ResearchZosho's install count: when the notice was shown, what researchzosho.org last accepted, when an id was last tried,\n"
                + "# and whether DO_NOT_TRACK was seen. researchzosho settings set install_count off turns the count off.\n"
                + "told = " + (r.told() == null ? "" : r.told()) + "\n"
                + "id = " + (r.id() == null ? "" : r.id()) + "\n"
                + "version = " + (r.version() == null ? "" : r.version()) + "\n"
                + "sent = " + iso(r.sent()) + "\n"
                + "why = " + (r.why() == null ? "" : r.why()) + "\n"
                + "tried = " + iso(r.tried()) + "\n"
                + "off = " + (r.off() == null ? "" : r.off()) + "\n";
        Path f = recordFile(), tmp = f.resolveSibling(f.getFileName() + ".tmp");
        try {
            Files.createDirectories(f.getParent());
            Files.writeString(tmp, b, StandardCharsets.UTF_8);
            ownerOnly(tmp);
            Files.move(tmp, f, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException | RuntimeException e) {
            writeFailed(f, e);
            throw e instanceof IOException io ? io : new IOException(e);
        }
    }

    static void ownerOnly(Path p) { try { Files.setPosixFilePermissions(p, PosixFilePermissions.fromString("rw-------")); } catch (UnsupportedOperationException | IOException notPosix) { } }

    /** Whether the notice has been shown on this install (so it is not shown again); it holds nothing back. */
    public static boolean told() {
        if (toldSeen) return true;
        boolean t = read().wasTold();
        if (t) toldSeen = true;
        return t;
    }

    /** Writes down that the notice was shown now, and where (terminal, pages, container); the first time only. */
    static void told(String where) {
        try {
            Record r = read();
            if (!r.wasTold()) write(r.with("told", Instant.ofEpochMilli(NOW.getAsLong()).toString() + " " + where));
            toldSeen = true;
        } catch (IOException ignored) { }
    }

    /** Forgets what this process saw; for a test that swaps the home, or plays another process. */
    static void forget() { toldSeen = false; offMarked = false; triedHere = 0; }

    /**
     * The stdio MCP server, which lives as long as the host that started it: it makes the day's check itself, in the background, with the
     * id on its occasions, so an install used only through an agent host learns of a release and is counted. Its output is a protocol a
     * program reads, so it says no notice, and the check writes nothing on stdout or stderr.
     */
    public static void servesMcp() { Version.checksOnItsOwn(0, Updater::autoTurn); }

    // ── the id ──────────────────────────────────────────────────────────────────────────────────────────────────────────

    /** The id of this install as its file holds it; null when there is none, or it is not one this program made. */
    static String id() {
        try {
            if (!Files.isRegularFile(idFile())) return null;
            String v = Files.readString(idFile(), StandardCharsets.UTF_8).strip();
            return v.matches("[0-9a-f]{32}") ? v : null;
        } catch (IOException | RuntimeException e) { return null; }
    }

    /** The id, made now when there is none: 128 random bits, from nothing of the machine, the person or a library. Read back, or it throws. */
    static String idOrNew() throws IOException {
        String have = id();
        if (have != null) return have;
        byte[] b = new byte[16];
        RANDOM.nextBytes(b);
        String made = HexFormat.of().formatHex(b);
        Path f = idFile(), tmp = f.resolveSibling(f.getFileName() + ".tmp");
        try {
            Files.createDirectories(f.getParent());
            Files.writeString(tmp, made + "\n", StandardCharsets.UTF_8);
            ownerOnly(tmp);
            Files.move(tmp, f, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException | RuntimeException e) { writeFailed(f, e); throw e instanceof IOException io ? io : new IOException(e); }
        String back = id();
        if (back == null) throw new IOException("the id file could not be read back");
        return back;
    }

    /**
     * Why an id is owed now: install, update or month; null when none is. {@code id}: the id file's, null when there is none. A time sent
     * that lies ahead of the clock (a clock that was wrong) counts as not sent.
     */
    static String owed(Record r, String id, String running, long now) {
        if (r.id() == null || id == null || !r.id().equals(id)) return "install";
        if (!running.equals(r.version())) return "update";
        if (r.sent() <= 0 || r.sent() > now || now - r.sent() >= MONTH_MS) return "month";
        return null;
    }

    /** What rides a check: the id and why. */
    public record Sending(String id, String why) { }

    /** The version the install's pointer names now; null when this program does not run from an install. */
    static String installedNow() {
        Path root = Updater.root();
        return root == null ? null : Updater.installedVersion(root);
    }

    /**
     * The id and why when one is owed now and may go: the count on, {@code running} the version the install runs now, no id tried in the
     * last 24 hours (on the disk or in this process), and the mark that it is tried now written and read back. Null otherwise, and then no
     * id is made. A program of an older version that still runs after an update (an MCP server its host keeps, a service told not to
     * restart) sends none: its version is not the install's any more, and its id would say the install went back, then forward again.
     */
    public static Sending toSend(String running, long now) {
        try {
            if (whyOff() != null) return null;   // an id file that exists is left alone and not read
            String current = CURRENT.get();
            if (current != null && !current.equals(running)) return null;
            Record r = read();
            if (r.tried() > 0 && r.tried() <= now && now - r.tried() < DAY_MS) return null;   // an owed id is tried at most once in 24 hours
            long here = triedHere;
            if (here > 0 && here <= now && now - here < DAY_MS) return null;
            String why = owed(r, id(), running, now);
            if (why == null) return null;
            String id = idOrNew();
            write(r.with("tried", now));
            if (read().tried() != now) return null;   // no mark, no id
            triedHere = now;
            return new Sending(id, why);
        } catch (IOException | RuntimeException e) { return null; }
    }

    /** The site accepted the id (a 2xx): what was sent is written down, and the next is owed at an update or in 30 days. */
    public static void accepted(Sending s, String running, long now) {
        try { write(read().with("id", s.id()).with("version", running).with("sent", now).with("why", s.why())); } catch (IOException ignored) { }
    }

    // ── the notice: where a person reads it ───────────────────────────────────────────────────────────────────────────────

    /** Verbs whose output a script reads whole: the notice waits for another command. */
    private static final List<String> QUIET = List.of("", "help", "--help", "-h", "--version", "version", "-V");

    /** Whether the command sets the count itself: then nothing is said before it, and its own words say what it did. */
    static boolean setsTheCount(String[] args) {
        if (args.length < 3 || !args[0].equals("settings") || !(args[1].equals("set") || args[1].equals("unset"))) return false;
        Settings.Setting s = Settings.named(args[2]);
        return s != null && s.key().equals(SETTING);
    }

    /** The stdio MCP server ({@code mcp} alone), whose output is a protocol and whose reader is a program: it says no notice. */
    static boolean mcpServer(String[] args) {
        return args.length > 0 && args[0].equals("mcp") && (args.length == 1 || !McpSetup.VERBS.contains(args[1].toLowerCase(Locale.ROOT)));
    }

    /**
     * At the start of a command typed at a terminal: the notice, once per install, written on the terminal itself (never on a stream that may
     * be a file), and written down as read. Not before a command that sets the count, and never with the count off.
     */
    public static void atStart(String[] args) {
        try {
            String verb = args.length > 0 ? args[0] : "";
            if (QUIET.contains(verb) || setsTheCount(args) || mcpServer(args) || !TERMINAL.getAsBoolean() || !counts() || told()) return;
            SAY.accept(notice() + "\nWhat is kept, and for how long: " + PRIVACY + "\n\n");
            told("terminal");
        } catch (RuntimeException ignored) { }
    }

    /** As above for the verb alone; {@code err} is not used: the notice goes to the terminal itself. */
    public static void atStart(String verb, PrintStream err) { atStart(new String[]{verb}); }

    /** Whether the pages show the band with the notice now: the count is on here and the notice has not been shown on this install. */
    public static boolean bandDue() {
        try { return !told() && counts(); } catch (RuntimeException e) { return false; }
    }

    /** The person who keeps the library pressed the band's button: the band is put away, and the notice is not shown again. */
    public static void bandRead() { told("pages"); }

    /**
     * A service's start lines: one line on the count; and in the container image, whose documents say the notice, the notice itself the
     * first time, written down as shown. A service elsewhere says the line only.
     */
    public static void atServiceStart(PrintStream out) {
        try {
            String mark = ENV.apply(IMAGE_MARK);
            if (mark != null && mark.strip().equals("image") && counts() && !told()) {
                out.println("  " + notice());
                out.println("  What is kept, and for how long: " + PRIVACY);
                told("container");
            }
            out.println("  " + statusLine());
        } catch (RuntimeException ignored) { }
    }

    static String day(long ms) { return LocalDate.ofInstant(Instant.ofEpochMilli(ms), ZoneOffset.UTC).toString(); }

    /** One line for status and a service's start: whether the count is on, why, and when the id was last sent. The same from every process. */
    public static String statusLine() {
        String noCheck = Version.whyNoCheck();
        if (noCheck != null) return "install count: none from here: " + noCheck + ". No check for a newer version is made from here.";
        String off = whyOff();
        Record r = read();
        if (off != null && off.startsWith("DO_NOT_TRACK")) {
            long since = r.off() == null ? NOW.getAsLong() : millis(r.off().split("\\s+")[0]);
            return "install count: off since " + day(since > 0 ? since : NOW.getAsLong()) + ": DO_NOT_TRACK was set. To turn it on: researchzosho settings set install_count on.";
        }
        if (off != null) return "install count: off (" + off + "). The daily check for a newer version goes on, with no id.";
        String how = " To turn it off: " + OFF_COMMAND + ".";
        long now = NOW.getAsLong();
        String sentId = r.id(), id = id();
        boolean sent = r.sent() > 0 && sentId != null && sentId.equals(id);
        String tried = r.tried() > 0 && r.tried() <= now && now - r.tried() < DAY_MS && (r.tried() > r.sent()) ? " It was tried on " + day(r.tried()) + " and the site did not take it; it is tried again a day later." : "";
        if (!sent) return "install count: on. The id made for this install has not been sent yet; it goes with the next check." + tried + how;
        String owedNow = owed(r, id, Version.running(), now);
        String next = owedNow != null ? " Another is due and goes with the next check." + tried
                : " The next goes with the first check after an update, or after " + day(r.sent() + MONTH_MS) + ".";
        return "install count: on. The id made for this install was last sent on " + day(r.sent()) + ", with " + r.version() + "." + next + how;
    }
}
