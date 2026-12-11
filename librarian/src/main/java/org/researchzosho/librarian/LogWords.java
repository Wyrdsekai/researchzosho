package org.researchzosho.librarian;

import org.researchzosho.Config;
import org.researchzosho.files.Keys;
import org.researchzosho.files.Layer;

import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * What the operator's logs keep of a person's words: the setting {@code log_words}. {@code keep}: the circulation log, the research log
 * ({@code catalog/crews.log}) and the program's own log keep what they always did, a question's first words, a report's title, the
 * address of a page a run read. {@code none}: they keep none of it; where such a line was written, it keeps the job's or the report's id
 * it begins with, and who asked where the line has that as a value of its own, and nothing else. Unset: {@code keep} for a library of its
 * own, whose keeper is the one who reads its logs; {@code none} under an account service, whose operator is not the person whose words
 * they are, and in the service's own processes; and in the program's own log (a clear file) of a process that has an encrypted root open,
 * a library or a part of its home (stage 3): the logs inside an encrypted library are sealed with the rest of it, and keep what they always did. Whoever runs a service, or keeps an
 * encrypted library, may set {@code keep}.
 *
 * <p>The library's own records are not logs and are not touched: the job, the run's record, the report, the catalogue, the ledgers a
 * feature reads back. They are the person's library.
 */
public final class LogWords {
    private LogWords() { }

    public static final String SETTING = "RESEARCHZOSHO_LOG_WORDS";
    public static final String KEEP = "keep", NONE = "none";

    /** Whether this process's logs keep a person's words: a library under an account service keeps none unless the setting says keep. */
    public static boolean kept() { return kept(Hosted.any() || Keys.homeHeld() || Layer.anyEncryptedOpen()); }   // a process with an encrypted root open

    /** Whether the logs of the library {@code store} keep a person's words. */
    static boolean kept(LibraryStore store) { return kept(Hosted.on(store) || Hosted.any()); }   // a seek's own copy of the shelves is the hosted library's too; an encrypted library's own logs are sealed with it

    /** The same, for a process that is ({@code underService}) or is not part of an account service. */
    public static boolean kept(boolean underService) {
        String v = Config.get(SETTING, "").strip().toLowerCase(Locale.ROOT);
        if (v.equals(KEEP)) return true;
        if (v.equals(NONE)) return false;
        return !underService;
    }

    /**
     * A job's, a report's or a finding's number where a text begins: J-0012, I-0040, F-0007. A report's id goes on with its title's words
     * (I-0040-the-lighthouse-of-…), which are not part of the mark.
     */
    private static final Pattern LEADING_ID = Pattern.compile("^\\s*([JIF]-\\d{4,})(?![0-9])");

    /** The mark a line keeps of {@code detail} when its words are not kept: the number of the job or report it begins with, or nothing. */
    static String mark(String detail) {
        if (detail == null) return "";
        Matcher m = LEADING_ID.matcher(detail);
        return m.find() ? m.group(1) : "";
    }

    /** {@code detail} as the logs of the library {@code store} keep it: whole, or only its {@link #mark}. */
    static String of(LibraryStore store, String detail) { return kept(store) ? detail : mark(detail); }

    /** A report's or a job's id as the spending ledger of the library {@code store} keeps it: whole, or its number alone, without the title's words. */
    static String id(LibraryStore store, String id) { return id == null || kept(store) ? id : mark(id); }

    /** {@code address} (a page's, a file's, a host's) as this process's logs keep it: whole, or a word that says one was there. */
    public static String address(String address) { return kept() ? address : "(an address)"; }
}
