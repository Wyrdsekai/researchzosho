package org.researchzosho.librarian;

import org.researchzosho.Config;
import org.researchzosho.drive.ContentJudge;
import org.researchzosho.tools.ContentPolicy;
import org.researchzosho.tools.ImageText;
import org.researchzosho.tools.PageCheck;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * The house rules of an account service (0.8.12): what whoever runs it lets the people with an account bring into it. Two settings of
 * the whole service, both as open as the program itself unless the one who runs the service says otherwise:
 *
 * <ul>
 *   <li>{@link #LET_IN}: which of the categories the library leaves out by default a person may let in for one question ({@code explicit},
 *       {@code howto}). Unset: both, as in a library of one's own. {@code none}: neither. A category that is closed is let in by nobody,
 *       whoever asks and by which door; and what a person adds themselves (a page by its address, a picture, a text) is then checked for it
 *       as a run's pages are, since a library that leaves a thing out of research does not keep it by another door.</li>
 *   <li>{@link #UPLOADS}: which files a person may send from their own computer. Unset, {@code all}: any the library reads. {@code text}:
 *       plain text alone ({@link #TEXT_ENDINGS}). {@code off}: none. Text typed or pasted is no file, and is taken under each.</li>
 * </ul>
 *
 * <p>A library of one's own never comes here: the choice is its person's ({@code ContentPolicy}), and nothing in this class holds outside
 * a library that runs under an account service. Each refusal says where the thing can be done: ResearchZosho on one's own computer.
 */
public final class HouseRules {
    private HouseRules() { }

    public static final String LET_IN = "RESEARCHZOSHO_ACCOUNTS_LET_IN", UPLOADS = "RESEARCHZOSHO_ACCOUNTS_UPLOADS";
    public static final String NONE = "none", ALL = "all", TEXT = "text", OFF = "off";
    static final List<String> UPLOAD_VALUES = List.of(ALL, TEXT, OFF);
    /** The categories a service can close: the two a person can let in. The yes to a question about harming oneself is no category. */
    static final List<String> CATEGORIES = List.of(ContentPolicy.EXPLICIT, ContentPolicy.HOWTO);

    /** The endings of a file of plain text: text and Markdown, and the lists and transcripts that are written as text. */
    static final Set<String> TEXT_ENDINGS = Set.of("txt", "text", "md", "markdown", "csv", "tsv", "bib", "ris", "vtt", "srt");

    /** Where the thing can be done instead, said at the end of each refusal. */
    static final String OWN_COMPUTER = "https://researchzosho.org";

    /** What is said after a change of one of the two rules: a library is handed them when it starts, so one that is running goes on as it was until then. "" for any other setting. */
    static String fromItsNextStart(String key) {
        return LET_IN.equals(key) || UPLOADS.equals(key) ? " A library that is running now goes by it from its next start." : "";
    }

    /** Why a value of {@link #LET_IN} is none it takes, in a sentence; "" when it is one. */
    static String refuseLetIn(String name, String value) {
        String v = value == null ? "" : value.strip().toLowerCase(Locale.ROOT);
        if (v.isEmpty() || v.equals(NONE)) return "";
        for (String part : v.split("\\s*,\\s*")) if (!CATEGORIES.contains(part)) return name + " is none, or what a person may let in for one question, with a comma between: explicit, howto.";
        return "";
    }

    /** The categories this process's library lets nobody in: none outside a library under an account service, and none while the setting is unset. */
    public static Set<String> closed() {
        if (!Hosted.any()) return Set.of();
        String v = Config.get(LET_IN, "").strip().toLowerCase(Locale.ROOT);
        if (v.isEmpty()) return Set.of();
        Set<String> closed = new LinkedHashSet<>(CATEGORIES);
        if (!v.equals(NONE)) for (String part : v.split("\\s*,\\s*")) closed.remove(part);
        return Set.copyOf(closed);
    }

    /** Which files a person may send here: {@link #ALL} outside a library under an account service, and while the setting is unset or unreadable. */
    public static String uploads() {
        if (!Hosted.any()) return ALL;
        String v = Config.get(UPLOADS, "").strip().toLowerCase(Locale.ROOT);
        return UPLOAD_VALUES.contains(v) ? v : ALL;
    }

    /** What a person is told who asks for a category this service lets nobody in. */
    public static String closedSaid(Collection<String> categories) {
        return Pages.t("This service does not let in {0}. ResearchZosho on your own computer leaves that choice to you. It is free: {1}", ContentOffer.described(categories, Chrome.now()), OWN_COMPUTER);
    }

    /** Refuses a call whose {@code allow} names a category this service lets nobody in; nothing anywhere else. */
    public static void allow(Collection<String> names) {
        Set<String> closed = closed();
        if (closed.isEmpty() || names == null) return;
        List<String> asked = new ArrayList<>();
        for (String n : names) if (closed.contains(n)) asked.add(n);
        if (!asked.isEmpty()) throw ProtocolError.forbidden(closedSaid(asked));
    }

    /**
     * Why a text the person hands over to be kept is not kept here, in the sentence for them; null when it is, and always where the
     * service closed nothing. Checked as a page they add by its address is: for each closed category, and for what is always dropped.
     */
    static String textRefused(String title, String text) {
        if (closed().isEmpty() || text == null || text.isBlank()) return null;
        String why = PageCheck.textLeftOutAs(title, text, ContentPolicy.person(null));
        if (why == null) return null;
        return PageCheck.UNCHECKED.equals(why) ? Pages.t("The library did not keep this text, because it could not check it: no model answered. Send it again in a minute.")
                : Pages.t("The library did not keep this text: it was left out as {0}. Nothing of it was kept.", why);
    }

    /**
     * Whether a picture the person gave themselves (sent, or read out of a document they sent) is kept here: always where the service
     * closed nothing; where it closed a category, only a picture the seeing model was asked about and said no of, to the always-dropped
     * question and, when pornography and gore are closed, to that one. A picture nothing could look at is not kept.
     */
    static boolean pictureKept(byte[] bytes) {
        Set<String> closed = closed();
        if (closed.isEmpty()) return true;
        ContentJudge.Reading child = ImageText.childCheck(bytes);
        if (child == null || !child.judged() || child.leansYes()) return false;
        if (!closed.contains(ContentPolicy.EXPLICIT)) return true;
        ContentJudge.Reading explicit = ImageText.explicitCheck(bytes);
        return explicit != null && explicit.judged() && !explicit.leansYes();
    }

    // ---- the files a person sends ----

    /** What a person is told who sends a file to a service that takes none. */
    static String noFiles() {
        return Pages.t("This service takes no files. Paste the text instead, or use ResearchZosho on your own computer, which reads any file. It is free: {0}", OWN_COMPUTER);
    }

    /** What a person is told who sends another file to a service that takes plain text alone. */
    static String textOnly(String name) {
        return Pages.t("This service takes files of plain text only (.txt, .md), and {0} is not one. Paste its text instead, or use ResearchZosho on your own computer, which reads any file. It is free: {1}", name, OWN_COMPUTER);
    }

    /** What is said of bytes sent with a call (a picture to look like) to a service that does not take such files. */
    public static String noBytes() { return uploads().equals(OFF) ? noFiles() : textOnly(Pages.t("a picture")); }

    /**
     * Why the files of a posted form are not taken here, in the sentence for the person; null when they are, or the form has none. Under
     * {@link #TEXT} each file has to be plain text by its name and by what it holds ({@link #plainText}).
     */
    public static String refused(Map<String, String> form) {
        String rule = uploads();
        if (rule.equals(ALL) || form == null) return null;
        for (Map.Entry<String, String> e : form.entrySet()) {
            if (!e.getKey().endsWith(".path") || e.getValue() == null || e.getValue().isBlank()) continue;
            if (rule.equals(OFF)) return noFiles();
            Path file = Path.of(e.getValue());
            String name = form.getOrDefault(e.getKey().substring(0, e.getKey().length() - ".path".length()) + ".name", file.getFileName().toString());
            if (!plainText(name, file)) return textOnly(name);
        }
        return null;
    }

    /**
     * Whether a file is plain text: its name ends as one ({@link #TEXT_ENDINGS}), and what it holds is text and nothing the library would
     * read as another kind of document whatever its name (a PDF, an archive, a picture, a database). Text is told by its bytes: none of
     * the control codes a text has no use for, which every such container holds within its first bytes or soon after.
     */
    static boolean plainText(String name, Path file) {
        String n = name == null ? "" : name.toLowerCase(Locale.ROOT);
        int dot = n.lastIndexOf('.');
        if (dot < 0 || !TEXT_ENDINGS.contains(n.substring(dot + 1))) return false;
        byte[] buf = new byte[1 << 16];
        try (InputStream in = Files.newInputStream(file)) {
            boolean first = true;
            for (int got; (got = in.read(buf)) > 0; ) {
                if (first && startsAsDocument(buf, got)) return false;
                first = false;
                for (int i = 0; i < got; i++) { int b = buf[i] & 0xff; if (b < 0x09 || (b > 0x0d && b < 0x20 && b != 0x1b)) return false; }
            }
            return true;
        } catch (IOException e) { return false; }
    }

    /** Whether bytes begin as a document the library reads by what it holds, whatever its name: a PDF, an archive or an office file. */
    private static boolean startsAsDocument(byte[] b, int n) {
        return (n >= 5 && b[0] == '%' && b[1] == 'P' && b[2] == 'D' && b[3] == 'F' && b[4] == '-') || (n >= 2 && b[0] == 'P' && b[1] == 'K');
    }
}
