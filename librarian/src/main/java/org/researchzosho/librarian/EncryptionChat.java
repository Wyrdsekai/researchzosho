package org.researchzosho.librarian;

import com.fasterxml.jackson.databind.JsonNode;
import org.researchzosho.files.Conversion;
import org.researchzosho.files.KeyFile;
import org.researchzosho.files.RootRecord;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * The chat's encryption for a single person (stage 4b). The model asks to set encryption; the library holds that for the person's yes as it
 * holds every setting (no go-ahead reaches it). On their yes to "on", the first step's words are shown by the library itself, and the second
 * step is the library's OWN question. On their yes to "off", what opening does (what is written back unencrypted, that the keys stay, how
 * long it takes) is shown by the library itself, and opening is the library's own question too. A conversion asked for that has not begun
 * is offered to be taken back, as its own question. Each own question is shown alone, worded by the library, answered only by the person's
 * yes to it alone (never together with another act), and taken only from the person who keeps the library: in the chat of their own browser,
 * or in a terminal chat at a real terminal; never from a chat a key, a reader or piped input drives.
 */
final class EncryptionChat {
    private EncryptionChat() { }

    /** The library's own questions, kept as held acts under these names (never tools the model has): the second step, opening, taking a wish back. */
    static final String CONFIRM = "encryption_confirm", OFF_CONFIRM = "encryption_off_confirm", CANCEL = "encryption_cancel";
    static final Set<String> OWN = Set.of(CONFIRM, OFF_CONFIRM, CANCEL);

    /** Whether the request being answered now came from the person's own browser: no key or token, and the browser's word that it came from this page (set per request by the pages). */
    static final ThreadLocal<Boolean> BROWSER = new ThreadLocal<>();

    /** Whether a call of library_settings names the setting encryption. */
    static boolean isEncryption(JsonNode args) {
        if (args == null) return false;
        Settings.Setting s = Settings.named(args.path("name").asText(""));
        return s != null && s.key().equals(PersonEncryption.SETTING);
    }

    /** Whether the person who keeps the library answers now: in the chat of their own browser, or in a terminal chat at a real terminal. */
    static boolean personHere(Patrons.Patron p) {
        if (p == null || !p.person() && !p.web()) return false;
        if (p.person() && ("chat".equals(p.runtime()) || "local".equals(p.runtime()))) return Interaction.interactive();
        return Boolean.TRUE.equals(BROWSER.get());   // the pages' chat: set per request, from the request itself (EncryptionPage.ownBrowser)
    }

    /** What the library says, the question it asks after it (null: none), and that question's name (one of {@link #OWN}). */
    record Step(String said, String ask, String own) { }

    /** The person's yes to a held act of encryption ({@code name}: library_settings, or one of the library's own questions). */
    static Step answer(LibraryStore store, String name, JsonNode args, Patrons.Patron patron) {
        Path library = PersonEncryption.folder(store);
        try {
            if (OWN.contains(name)) {
                if (!personHere(patron)) return new Step(Pages.t(EncryptionWords.CHAT_PERSON_ONLY), null, null);
                if (name.equals(CANCEL)) { String done = PersonEncryption.takeBack(library); return new Step(done == null ? Pages.t("Nothing was changed.") : done, null, null); }
                if (name.equals(OFF_CONFIRM)) return go(store, library, Conversion.Way.OPEN);
                String id = PersonEncryption.libraryId(library);
                for (String who : List.of(id, "home"))
                    if (!Files.exists(KeyFile.of(PersonEncryption.keysFolder(), who), LinkOption.NOFOLLOW_LINKS)) return first(library);   // the files the person was shown are gone: shown again
                return go(store, library, Conversion.Way.ENCRYPT);
            }
            String v = args.path("op").asText("").equalsIgnoreCase("unset") ? "off" : args.path("value").asText("").strip().toLowerCase(Locale.ROOT);
            PersonEncryption.Owed o = PersonEncryption.owed();
            if (PersonEncryption.wantedNotBegun(library) && (v.equals("on") ? o.way() == Conversion.Way.OPEN : o.way() == Conversion.Way.ENCRYPT))
                return new Step("", Pages.t(EncryptionPage.TAKE_BACK_ASK), CANCEL);   // the other word while a wish has not begun: taking it back, the library's own question
            if (v.equals("on")) {
                if (RootRecord.in(library) && !PersonEncryption.busy(library)) return new Step(Pages.t(EncryptionWords.ALREADY_ON), null, null);
                return first(library);
            }
            if (!RootRecord.in(library) && !PersonEncryption.busy(library)) return new Step(Pages.t(EncryptionWords.ALREADY_OFF), null, null);
            PersonEncryption.Said s = PersonEncryption.look(library, Conversion.Way.OPEN);
            if (!s.clear()) return new Step(String.join("\n", s.stops()), null, null);
            return new Step(s.summary() + (s.said().isEmpty() ? "" : "\n" + String.join("\n", s.said())), Pages.t(EncryptionWords.CHAT_OFF_ASK), OFF_CONFIRM);   // shown before the yes, alone
        } catch (IOException | RuntimeException e) { return new Step(e.getMessage(), null, null); }
    }

    private static Step first(Path library) throws IOException {
        PersonEncryption.Keyed k = PersonEncryption.keys(library);
        PersonEncryption.Said s = PersonEncryption.look(library, Conversion.Way.ENCRYPT);
        String words = String.join("\n", PersonEncryption.firstStep(k, s));
        return new Step(words, s.clear() ? Pages.t(EncryptionWords.CHAT_ASK, k.folder()) : null, s.clear() ? CONFIRM : null);
    }

    private static Step go(LibraryStore store, Path library, Conversion.Way way) throws IOException {
        String job = PersonEncryption.runningJob(store);
        if (job != null) return new Step(way == Conversion.Way.ENCRYPT ? Pages.t(EncryptionWords.JOB_RUNNING, job) : Pages.t(EncryptionWords.JOB_RUNNING_OFF, job), null, null);
        PersonEncryption.owe(way, library);
        return new Step(EncryptionPage.restart(way), null, null);
    }
}
