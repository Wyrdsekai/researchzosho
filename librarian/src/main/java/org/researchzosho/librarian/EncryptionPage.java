package org.researchzosho.librarian;

import com.sun.net.httpserver.HttpExchange;
import org.researchzosho.Config;
import org.researchzosho.files.Conversion;
import org.researchzosho.files.KeyFile;
import org.researchzosho.files.RootRecord;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The settings page's encryption, for a single person (stage 4b): what it is now, and the switch. Turning it on shows the first step's
 * words on a page of its own, with a box the person ticks once they have copied the keys folder and the button that starts it. Turning it
 * off shows what it does, and a button. Either way the service then starts again and converts the library before anything else, its every
 * page saying how far it has come; a program started by hand is asked to be started again. A conversion asked for that has not begun can be
 * taken back.
 *
 * <p>The second step, turning it off and taking a wish back are done only by the person who keeps the library, in their own browser: never
 * for a request that carries an API key or a token, never for a reader or a writer who was let in, never without the browser's own word that
 * the form came from this page (Sec-Fetch-Site: same-origin, or an Origin that is the library's own), and only with a token this page
 * handed to that browser when it drew the button, used once. A program that runs as the person on their own computer with a terminal of
 * its own cannot be told from them; that is said where it matters, and no sentence claims otherwise.
 */
final class EncryptionPage {
    private EncryptionPage() { }

    static final String STATE_ON = "This library and your own content are encrypted on the disk. Their keys are in {0}.";
    static final String STATE_OFF = "This library is not encrypted on the disk.";
    static final String STATE_BUSY = "This library is being encrypted or opened: {0} of {1} files.";
    static final String STATE_WANTED = "You asked for this library to be encrypted; it begins when the program next starts with nothing else using the library.";
    static final String STATE_WANTED_OFF = "You asked for this library to be opened; it begins when the program next starts with nothing else using the library.";
    static final String TAKE_BACK_ASK = "The conversion you asked for has not begun. Take it back? Nothing in the library changes.";
    static final String PAGE_TAKE_BACK = "Take it back";

    /** The cookie a browser is given with the page that draws the button: the token it carries is good for that browser only. */
    static final String COOKIE = "rz_encryption";
    /** How long a drawn button's token is good for. */
    static final long TOKEN_MS = 30 * 60_000L;

    private record Issued(String browser, String op, long until) { }
    private static final Map<String, Issued> ISSUED = new ConcurrentHashMap<>();
    private static final SecureRandom RANDOM = new SecureRandom();

    /** The ops that change the library or the wish: the person's own, in their own browser. */
    static boolean personsOwn(String op) { return op.equals("encryption_confirm") || op.equals("encryption_off_confirm") || op.equals("encryption_cancel"); }

    /**
     * Why the request may not take the step {@code op} (the sentence the person is shown), or null when it is the person who keeps the
     * library, in their own browser, on this page, with the token this page gave that browser.
     */
    static String refused(HttpExchange x, Patrons.Patron patron, Map<String, String> form) {
        String op = form.getOrDefault("op", "");
        if (!personsOwn(op)) return null;
        String why = Pages.t(EncryptionWords.PERSON_ONLY);
        if (!ownBrowser(x, patron)) return why;
        String token = form.getOrDefault("token", "");
        Issued i = ISSUED.get(token);
        String browser = Pages.cookie(x, COOKIE);
        if (i == null || browser == null || !i.browser().equals(browser) || !i.op().equals(op) || i.until() < System.currentTimeMillis()) return why;
        if (!ISSUED.remove(token, i)) return why;   // spent once, by this browser only
        return null;
    }

    /**
     * Whether a request comes from the person who keeps the library, in their own browser: no key or token of any level, the browser's word
     * that the form came from this page, and the person (signed in, or this computer's own browser as the pages take it), or, with the pages'
     * sign-in off, the browser on this computer itself (by its own name, through no door and no proxy). Never a reader or writer let in.
     */
    static boolean ownBrowser(HttpExchange x, Patrons.Patron patron) {
        if (patron == null || x.getRequestHeaders().getFirst("Authorization") != null || Pages.program(x, patron) || !sameOrigin(x)) return false;
        if (patron.person()) return !Patrons.KEY.equals(patron.runtime()) && !Patrons.KEY_READ.equals(patron.runtime());
        return patron.web() && !WebAccess.signInRequired() && thisComputer(x);
    }

    /** Whether a request came from this computer itself: from its own address, by its own name, through no door and no proxy. */
    static boolean thisComputer(HttpExchange x) {
        return !Pages.onDoor(x) && !Proxy.proxied(x) && x.getRemoteAddress() != null && x.getRemoteAddress().getAddress() != null
                && x.getRemoteAddress().getAddress().isLoopbackAddress() && LocalName.thisComputer(x.getRequestHeaders().getFirst("Host"));
    }

    /** The browser's own word that the form came from this page: Sec-Fetch-Site same-origin, else (an older browser) an Origin that is the library's own. Required here. */
    static boolean sameOrigin(HttpExchange x) {
        String site = x.getRequestHeaders().getFirst("Sec-Fetch-Site");
        if (site != null && !site.isBlank()) return site.strip().toLowerCase(Locale.ROOT).equals("same-origin");
        String origin = x.getRequestHeaders().getFirst("Origin");
        return origin != null && !origin.isBlank() && OwnPage.own(origin, x);
    }

    /** A token for the button of {@code op}, good for this browser only (its cookie set when it has none), once, for half an hour. */
    private static String token(HttpExchange x, String op) {
        String browser = x == null ? null : Pages.cookie(x, COOKIE);
        if (browser == null || browser.isBlank() || !browser.matches("[0-9a-f]{32}")) {
            browser = random();
            if (x != null) x.getResponseHeaders().add("Set-Cookie", COOKIE + "=" + browser + "; Path=/settings; HttpOnly; SameSite=Strict" + (Pages.secure(x) ? "; Secure" : ""));
        }
        long now = System.currentTimeMillis();
        ISSUED.values().removeIf(i -> i.until() < now);
        String t = random();
        ISSUED.put(t, new Issued(browser, op, now + TOKEN_MS));
        return t;
    }

    private static String random() { byte[] b = new byte[16]; RANDOM.nextBytes(b); return HexFormat.of().formatHex(b); }

    private static String tokenField(HttpExchange x, String op) { return "<input type=\"hidden\" name=\"token\" value=\"" + token(x, op) + "\">"; }

    /** The section of the settings page: the state, and the button that leads to the switch's own page. */
    static String section(LibraryStore store) {
        Path library = PersonEncryption.folder(store);
        StringBuilder b = new StringBuilder("<h2 id=\"encryption\">").append(Pages.t("Encryption")).append("</h2>\n<p>");
        if (PersonEncryption.busy(library)) {
            PersonEncryption.Progress p = PersonEncryption.progress();
            PersonEncryption.Owed o = PersonEncryption.owed();
            boolean wanted = PersonEncryption.wantedNotBegun(library);
            if (wanted) b.append(Pages.esc(o.way() == Conversion.Way.ENCRYPT ? Pages.t(STATE_WANTED) : Pages.t(STATE_WANTED_OFF)));
            else b.append(Pages.esc(Pages.t(STATE_BUSY, p == null ? 0 : p.filesDone(), p == null ? 0 : p.files())));
            if (p != null && p.stopped() != null && !p.stopped().isEmpty()) b.append(" ").append(Pages.esc(p.stopped()));
            b.append("</p>\n");
            if (wanted) b.append("<form method=\"post\" action=\"/settings\"><input type=\"hidden\" name=\"op\" value=\"").append(o.way() == Conversion.Way.ENCRYPT ? "encryption_off" : "encryption_on")
                    .append("\"><button>").append(Pages.esc(Pages.t(PAGE_TAKE_BACK))).append("</button></form>\n");
            return b.toString();
        }
        boolean on = RootRecord.in(library);
        b.append(Pages.esc(on ? Pages.t(STATE_ON, PersonEncryption.keysFolder()) : Pages.t(STATE_OFF))).append("</p>\n");
        b.append("<form method=\"post\" action=\"/settings\"><input type=\"hidden\" name=\"op\" value=\"").append(on ? "encryption_off" : "encryption_on").append("\"><button>")
         .append((on ? Pages.t(EncryptionWords.PAGE_TURN_OFF) : Pages.t(EncryptionWords.PAGE_TURN_ON))).append("</button></form>\n");
        return b.toString();
    }

    /** A POST of the switch, after {@link #refused} let it through: the page's body (op encryption_on, encryption_confirm, encryption_off, encryption_off_confirm, encryption_cancel). */
    static String post(HttpExchange x, LibraryStore store, Map<String, String> form) {
        String op = form.getOrDefault("op", "");
        Path library = PersonEncryption.folder(store);
        try {
            return switch (op) {
                case "encryption_on" -> PersonEncryption.wantedNotBegun(library) ? takeBackAsk(x) : first(x, library);
                case "encryption_confirm" -> confirm(store, library, form, Conversion.Way.ENCRYPT);
                case "encryption_off" -> PersonEncryption.wantedNotBegun(library) ? takeBackAsk(x) : off(x, library);
                case "encryption_off_confirm" -> confirm(store, library, form, Conversion.Way.OPEN);
                case "encryption_cancel" -> { String done = PersonEncryption.takeBack(library); yield p(done == null ? Pages.t("Nothing was changed.") : done); }
                default -> p(Pages.t("Nothing was changed."));
            };
        } catch (IOException | RuntimeException e) { return p(e.getMessage()); }
    }

    private static String takeBackAsk(HttpExchange x) {
        return p(Pages.t(TAKE_BACK_ASK)) + "<form method=\"post\" action=\"/settings\"><input type=\"hidden\" name=\"op\" value=\"encryption_cancel\">" + tokenField(x, "encryption_cancel")
                + "<p><button>" + Pages.esc(Pages.t(PAGE_TAKE_BACK)) + "</button></p></form>\n";
    }

    private static String first(HttpExchange x, Path library) throws IOException {
        if (RootRecord.in(library) && !PersonEncryption.busy(library)) return p(Pages.t(EncryptionWords.ALREADY_ON));
        PersonEncryption.Keyed k = PersonEncryption.keys(library);
        PersonEncryption.Said s = PersonEncryption.look(library, Conversion.Way.ENCRYPT);
        StringBuilder b = new StringBuilder();
        for (String line : PersonEncryption.firstStep(k, s)) b.append(p(line.strip()));
        if (!s.clear()) return b.toString();
        b.append("<form method=\"post\" action=\"/settings\"><input type=\"hidden\" name=\"op\" value=\"encryption_confirm\">").append(tokenField(x, "encryption_confirm"))
         .append("<p><label><input type=\"checkbox\" name=\"copied\" value=\"1\"> ").append(Pages.esc(Pages.t(EncryptionWords.PAGE_BOX, k.folder()))).append("</label></p>")
         .append("<p><button>").append(Pages.t(EncryptionWords.PAGE_BUTTON)).append("</button></p></form>\n");
        return b.toString();
    }

    private static String off(HttpExchange x, Path library) throws IOException {
        if (!RootRecord.in(library) && !PersonEncryption.busy(library)) return p(Pages.t(EncryptionWords.ALREADY_OFF));
        PersonEncryption.Said s = PersonEncryption.look(library, Conversion.Way.OPEN);
        StringBuilder b = new StringBuilder();
        for (String line : s.stops()) b.append(p(line));
        if (!s.clear()) return b.toString();
        b.append(p(s.summary()));
        for (String line : s.said()) b.append(p(line));
        b.append("<form method=\"post\" action=\"/settings\"><input type=\"hidden\" name=\"op\" value=\"encryption_off_confirm\">").append(tokenField(x, "encryption_off_confirm"))
         .append("<p><button>").append(Pages.t(EncryptionWords.PAGE_OFF_BUTTON)).append("</button></p></form>\n");
        return b.toString();
    }

    /** The second step (or turning it off), its token taken: what is owed written, then the service started again to carry it out. */
    private static String confirm(LibraryStore store, Path library, Map<String, String> form, Conversion.Way way) throws IOException {
        if (way == Conversion.Way.ENCRYPT) {
            if (!"1".equals(form.get("copied"))) return p(Pages.t(EncryptionWords.PAGE_BOX_MISSING));
            String id = PersonEncryption.libraryId(library);
            for (String who : List.of(id, "home"))   // the files the first step made, which the person was shown
                if (!Files.exists(KeyFile.of(PersonEncryption.keysFolder(), who), LinkOption.NOFOLLOW_LINKS)) return first(null, library);
        }
        String job = PersonEncryption.runningJob(store);
        if (job != null) return p((way == Conversion.Way.ENCRYPT ? Pages.t(EncryptionWords.JOB_RUNNING, job) : Pages.t(EncryptionWords.JOB_RUNNING_OFF, job)));
        PersonEncryption.owe(way, library);
        return p(restart(way));
    }

    /**
     * The service started again to convert the library at its start, the way {@code service restart} does it on every system; the sentence
     * the person is told. A program started by hand, or a service that is not installed, is asked to be started again by hand.
     */
    static String restart(Conversion.Way way) {
        if (!"1".equals(Config.env("RESEARCHZOSHO_SERVICE")) || !Service.installedForRestart()) return (way == Conversion.Way.ENCRYPT ? Pages.t(EncryptionWords.RESTART_BY_HAND) : Pages.t(EncryptionWords.RESTART_BY_HAND_OFF));
        Thread t = new Thread(() -> {
            try { Thread.sleep(1000); } catch (InterruptedException e) { return; }   // the answer is sent first
            Service.restartForConversion(System.out, true);   // what it did goes to the service's log
        }, "encryption-restart");
        t.setDaemon(true);
        t.start();
        return (way == Conversion.Way.ENCRYPT ? Pages.t(EncryptionWords.RESTARTING) : Pages.t(EncryptionWords.RESTARTING_OFF));
    }

    private static String p(String text) { return "<p>" + Pages.esc(text) + "</p>\n"; }
}
