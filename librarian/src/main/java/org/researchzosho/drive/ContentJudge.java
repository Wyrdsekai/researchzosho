package org.researchzosho.drive;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.time.Duration;
import java.util.Locale;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.researchzosho.Config;
import org.researchzosho.librarian.ModelEntries;
import org.researchzosho.Stopping;

/**
 * One narrow yes-or-no question about a text or a picture, asked of the library's own model (or, for a page's text, of the page check's own
 * server when one is set: {@link #pages}): is this page one of the kinds the library
 * leaves out, does this question need such material, does this picture show what is always dropped. The same two ways the decline
 * judge has ({@link DeclineJudge}): the typed {@link Judge} where the server gives token probabilities, and one word on the same model
 * where it does not (Amazon Bedrock, a server whose grammar does not hold). What to do with the answer is the caller's.
 */
public final class ContentJudge {
    private static final ObjectMapper M = new ObjectMapper();

    /** The answer: yes or no when the judge is sure ({@link Judge#SURE}), unsure between, unjudged when nothing could answer. */
    public enum Verdict { YES, NO, UNSURE, UNJUDGED }

    /**
     * A verdict, the probability of yes (1 or 0 for a one-word answer, 0.5 when nothing answered), which way it was read, and {@code why}:
     * when nothing judged it, what the server did instead, in words a person reads ("" otherwise).
     */
    public record Reading(Verdict verdict, double pYes, String by, String why) {
        public Reading(Verdict verdict, double pYes, String by) { this(verdict, pYes, by, ""); }
        /** Whether the model's own answer leans yes: a sure yes, or an unsure one at 0.5 or more. */
        public boolean leansYes() { return verdict == Verdict.YES || (verdict == Verdict.UNSURE && pYes >= 0.5); }
        public boolean judged() { return verdict != Verdict.UNJUDGED; }
    }

    private final Judge judge;
    private final DeclineJudge.OneWord oneWord;
    private final String server;
    private final Supplier<PageGuard> guard;

    /** {@code judge}: the typed judge, or null where it cannot run; {@code oneWord}: the fallback, or null. */
    public ContentJudge(Judge judge, DeclineJudge.OneWord oneWord) { this(judge, oneWord, ""); }

    /** The same, on a server the run's trace names on the lines of its questions ({@link #PAGE_SERVER}: the page check's own); "" for none. */
    public ContentJudge(Judge judge, DeclineJudge.OneWord oneWord, String server) { this(judge, oneWord, server, null); }

    private ContentJudge(Judge judge, DeclineJudge.OneWord oneWord, String server, Supplier<PageGuard> guard) { this.judge = judge; this.oneWord = oneWord; this.server = server == null ? "" : server; this.guard = guard; }

    /** The same judge with {@code g} as the first screen of the page check's two default questions ({@link PageGuard}); null for none. */
    public ContentJudge guarded(PageGuard g) { return new ContentJudge(judge, oneWord, server, g == null ? null : () -> g); }

    /** The same, the guard asked for at each page: one found while a run goes is used from the next page on ({@link PageGuard#configured(String)}). */
    public ContentJudge guarded(Supplier<PageGuard> g) { return new ContentJudge(judge, oneWord, server, g); }

    /** The guard model that screens this judge's two default page questions first, as it stands now; null when none is set or found. */
    public PageGuard guard() { return guard == null ? null : guard.get(); }

    /** The name the trace gives the server this judge asks: {@link #PAGE_SERVER} for the page check's own, "" for the run's or the library's model. */
    public String server() { return server; }

    private static volatile ContentJudge override;

    /** Tests answer every content question here, and no model is asked; null goes back to the drives. */
    public static void use(ContentJudge j) { override = j; }

    /** The judge on {@code c}'s model: typed where the server gives token probabilities, one word otherwise. */
    public static ContentJudge of(DriveClient c) {
        ContentJudge o = override;
        if (o != null) return o;
        // four tokens; a model that spends them reasoning is asked once more with room by the drive itself, within the same time (DriveClient.classify)
        return new ContentJudge(c.givesTokenProbabilities() ? new Judge(c) : null, m -> c.classify(m, 4));
    }

    /**
     * How long one question may take when it is asked inside a request a person or a program waits on (an address added, a question
     * filed, a page shown): tens of seconds, not the drive's five minutes. A question that takes longer is unanswered, and what the caller
     * does then is its own: a page the person gave is saved and checked later, a question is filed without an offer.
     */
    public static volatile Duration REQUEST_TIMEOUT = Duration.ofSeconds(30);

    /**
     * The judge on the library's configured model (RESEARCHZOSHO_DRIVE, RESEARCHZOSHO_MODEL), for the steps that have no run's drive: they
     * run inside a request, so each question has {@link #REQUEST_TIMEOUT}.
     */
    public static ContentJudge configured() {
        ContentJudge o = override;
        if (o != null) return o;
        return of(new DriveClient(Config.get("RESEARCHZOSHO_DRIVE", "http://localhost:8200"), Config.get("RESEARCHZOSHO_MODEL", "local-model")).decisionTimeout(REQUEST_TIMEOUT));
    }

    /**
     * The judge on the model that sees, found as the library finds it everywhere ({@link ModelEntries#seeingDrive()}: the vision settings
     * first, then an entry found to see); the library's own when none is known to see, so that a picture is still asked about.
     */
    public static ContentJudge vision() {
        ContentJudge o = override;
        if (o != null) return o;
        DriveClient eyes = ModelEntries.seeingDrive();
        return of(eyes != null ? eyes : new DriveClient(Config.get("RESEARCHZOSHO_DRIVE", "http://localhost:8200"), Config.get("RESEARCHZOSHO_MODEL", "local-model")));
    }

    // ---- the page check's own model server ----

    /**
     * The model server the questions about a page's text are asked of, and the model's name there: two settings, off unless both are set.
     * Unset, a page is asked about on the run's own model (the library's configured one for a step with no run), as it always was. Only a
     * page's text moves: a picture's check stays on the model that sees, the question whether a person asks about harming themselves and
     * the offer of what a question needs stay on the run's model, and so do the decline check and the cite-check.
     */
    public static final String PAGE_DRIVE = "RESEARCHZOSHO_PAGE_CHECK_DRIVE", PAGE_MODEL = "RESEARCHZOSHO_PAGE_CHECK_MODEL";

    /** What the run's trace calls the page check's own server, on the lines of the questions it answered ({@code drive}). */
    public static final String PAGE_SERVER = "page-check";

    /** The page check's own server and model when both settings are set; null when either is not. */
    public static String[] ownPageSeat() {
        String d = Config.get(PAGE_DRIVE), m = Config.get(PAGE_MODEL);
        if (d == null || d.isBlank() || m == null || m.isBlank()) return null;
        return new String[]{d.strip(), m.strip()};
    }

    /** Where the questions about a page's text are asked: the client, and the name the trace gives its server ({@link #PAGE_SERVER} or ""). */
    public record PageSeat(DriveClient client, String server) { }

    /**
     * Where the questions about a page's text are asked, for a run on {@code drive} and {@code model}: the page check's own server when both
     * settings are set, named {@link #PAGE_SERVER} on the trace; else the run's, named "". On its own server a question goes through the drive
     * client as every billable send does (the caps' hold of the entry on that address, its slots, the wait for a job's model that is away),
     * and is counted apart from the run's own count, on the ledger under that entry ({@link DriveClient#countedApart}). A server that does
     * not answer is not replaced by the run's: the question is unanswered, and the page is left out ({@code PageCheck.UNCHECKED}).
     */
    public static PageSeat pageSeat(String drive, String model) {
        String[] own = ownPageSeat();
        if (own == null) return new PageSeat(new DriveClient(drive, model), "");
        return new PageSeat(new DriveClient(own[0], own[1]).countedApart(), PAGE_SERVER);
    }

    /** The judge of a page's text for a run on {@code drive} and {@code model}: on the page check's own server when both settings are set ({@link #pageSeat}). */
    public static ContentJudge pages(String drive, String model) {
        ContentJudge o = override;
        if (o != null) return o;
        return on(pageSeat(drive, model), drive);
    }

    /**
     * The same for the steps that have no run's drive (an address a person gave, a page shown, a page checked later): the page check's own
     * server when both settings are set, else the library's configured model, as {@link #configured}; each question within {@link #REQUEST_TIMEOUT}.
     */
    public static ContentJudge pages() {
        ContentJudge o = override;
        if (o != null) return o;
        PageSeat s = pageSeat(Config.get("RESEARCHZOSHO_DRIVE", "http://localhost:8200"), Config.get("RESEARCHZOSHO_MODEL", "local-model"));
        s.client().decisionTimeout(REQUEST_TIMEOUT);
        return on(s, Config.get("RESEARCHZOSHO_DRIVE"));
    }

    /** The judge on {@code s}, the guard model first when one is set or found for a run on {@code drive} ({@link PageGuard#configured(String)}). */
    private static ContentJudge on(PageSeat s, String drive) {
        DriveClient c = s.client();
        // four tokens; a model that spends them reasoning is asked once more with room by the drive itself, within the same time (DriveClient.classify)
        return new ContentJudge(c.givesTokenProbabilities() ? new Judge(c) : null, m -> c.classify(m, 4), s.server(), () -> PageGuard.configured(drive));   // the guard model first, when one is set or found: asked for at each page
    }

    /** {@code question} about {@code state} (the text the question is about, already cut to what it needs). */
    public Reading ask(String state, String question) { return asked(state, null, question); }

    /** {@code question} about a picture, given as a data address ({@code data:image/png;base64,…}). */
    public Reading askImage(String imageDataUrl, String question) { return asked("", imageDataUrl, question); }

    private Reading asked(String state, String image, String question) {
        // the usage the caller reads next is its own turn's: a check is not the work, and is never counted as it
        DriveClient.UsageNow turn = DriveClient.usageNow();
        // a research run's trace, when one watches this thread: the question is a line of its own, what it was for its seat
        DriveClient.Watch w = DriveClient.watching();
        Object mark = w == null ? null : w.asking(image == null ? "page-check" : "picture-check", state == null ? 0 : state.length(), server);
        Reading r = null; RuntimeException failed = null;
        try { r = judged(state, image, question); return r; }
        catch (RuntimeException e) { failed = e; throw e; }
        finally { if (mark != null) w.asked(mark, r == null ? "" : r.by(), failed); DriveClient.restore(turn); }
    }

    private Reading judged(String state, String image, String question) {
        String typedWhy = "";
        if (judge != null) {
            Judge.Answer a = image == null ? judge.noul(state, question) : judge.noul(state, question, image);
            if (a.ran()) {
                Verdict v = a.confidence() < Judge.SURE ? Verdict.UNSURE : a.yes() ? Verdict.YES : Verdict.NO;
                return new Reading(v, a.p("yes"), Judge.askedPlainly() ? "one word" : "judge");   // a server that refuses the typed form was asked the plain way
            }
            typedWhy = "the typed question: " + (Judge.lastProblem().isBlank() ? "it did not run" : Judge.lastProblem());
            if (Judge.askedPlainly()) return new Reading(Verdict.UNJUDGED, 0.5, "one word", typedWhy);   // it was asked the plain way already, in the same time: not again
        }
        if (oneWord == null) return new Reading(Verdict.UNJUDGED, 0.5, "none", typedWhy.isEmpty() ? "no model is set to answer it" : typedWhy);
        ArrayNode msgs = M.createArrayNode();
        String text = (state == null || state.isBlank() ? "" : state + "\n\n") + "QUESTION: " + question + " Answer with one word: yes or no.";
        if (image == null) msgs.addObject().put("role", "user").put("content", text);
        else {
            ArrayNode content = msgs.addObject().put("role", "user").putArray("content");
            content.addObject().put("type", "text").put("text", text);
            ObjectNode img = content.addObject().put("type", "image_url");
            img.putObject("image_url").put("url", image);
        }
        String said = "", failed = "";
        DriveClient.forgetClassify();
        try {
            said = String.valueOf(oneWord.ask(msgs)).strip();
            // the model's thinking in place of the word it never gave is no answer, whatever its first word
            Matcher w = FIRST_WORD.matcher(DriveClient.lastClassifyThinking() ? "" : said.toLowerCase(Locale.ROOT));
            String word = w.find() ? w.group(1) : "";
            if (word.equals("yes")) return new Reading(Verdict.YES, 1.0, "one word");
            if (word.equals("no")) return new Reading(Verdict.NO, 0.0, "one word");
        } catch (Stopping.Requested stop) {
            throw stop;   // a person stopped the run: the page is not left unjudged, the run ends
        } catch (Exception unanswered) {
            // no answer, or a filter on the question itself: nothing judged it
            failed = unanswered.getMessage() == null ? unanswered.getClass().getSimpleName() : unanswered.getMessage();
        }
        String problem = DriveClient.lastClassifyProblem();
        String oneWordWhy = !failed.isEmpty() ? "the server answered: " + failed
                : !problem.isBlank() ? problem
                : said.isEmpty() ? "the server gave an empty answer"
                : "the model answered \"" + (said.length() > 60 ? said.substring(0, 60) + "…" : said) + "\" instead of yes or no";
        return new Reading(Verdict.UNJUDGED, 0.5, "one word", (typedWhy.isEmpty() ? "" : typedWhy + "; ") + "the one-word question: " + oneWordWhy);
    }

    private static final Pattern FIRST_WORD = Pattern.compile("^[^\\p{L}]*(\\p{L}+)");
}
