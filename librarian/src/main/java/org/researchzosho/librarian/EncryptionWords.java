package org.researchzosho.librarian;

import org.researchzosho.files.Conversion;

import java.io.IOException;
import java.nio.file.AccessDeniedException;
import java.nio.file.FileSystemException;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.Locale;

/**
 * Every sentence a person reads of a library's encryption turned on or off (stage 4b), in one place: a change of wording is one edit here.
 * What a page, the chat or the protocol shows goes through the language files ({@link Pages#t}); what only a terminal prints does not.
 */
final class EncryptionWords {
    private EncryptionWords() { }

    // ---- a single person: the first step ----

    static final String KEYS_HEAD = "Before the library is encrypted, copy its keys.";
    static final String KEYS_MADE = "Its keys were made in {0}:";
    static final String KEYS_THERE = "Its keys are in {0}:";
    static final String KEY_LIBRARY = "{0} opens the library";
    static final String KEY_HOME = "{0} opens your own content (recalls, preferences, the shelf)";
    static final String KEYS_COPY = "Copy that folder to a place away from this computer, such as a USB stick or a password manager. Without these files nothing in the library can be read again, by you or anyone; there is no other way back.";
    static final String OLDER = "A version of this program older than this one, on another computer or an old copy, does not know an encrypted library and takes it for an empty one: open it only with this version or a newer one.";
    static final String NOTHING_YET = "Nothing has been encrypted yet.";
    static final String SUMMARY = "Encrypting {0} files ({1}) of the library at {2}, and your own content in {3} (recalls, preferences, the shelf): {4}. Nothing can use the library meanwhile.";
    static final String STAYS_PLAIN = "These stay unencrypted, outside what is encrypted: the settings file {0}, which holds the keys of paid services you set; the spending caps database {1}; and the program's own log in {2}.";
    static final String SUMMARY_OPEN = "Opening the library writes every file back unencrypted ({0} files, {1}, {2}); its content then lies on the disk in the clear. The keys stay in {3}: the encrypted backups made while it was encrypted need them.";

    // ---- what the look found ----

    static final String LINK_OUT = "The library holds {0} links that point outside it, such as {1} → {2}. An encrypted library does not follow links out of itself, so what they point to would no longer be reached. Move what they point to into the library, or remove the links; then turn encryption on again.";
    static final String LINK_LONG_MISSING = "The library holds {0} links that point to a name that is not there, such as {1} → {2}. A link to a name that long (more than 143 bytes) cannot be kept through encryption while what it points to is missing. Nothing was changed. Remove those links, or make what they point to; then turn encryption on again.";
    static final String NAME_TOO_LONG = "The file {0} has a name of {1} bytes; an encrypted library holds names of up to 255. Give it a shorter name, then turn encryption on again.";
    static final String NAME_NOT_TEXT = "The file {0} has a name that is not whole text, and an encrypted library cannot hold it. Give it another name, then turn encryption on again.";
    static final String UNREADABLE = "The file {0} cannot be read ({1}), so nothing was encrypted. Make it readable or move it out of the library, then turn encryption on again.";
    static final String UNREADABLE_FOLDER = "The folder {0} cannot be read, so nothing was encrypted. Make it readable or move it out of the library, then turn encryption on again.";
    static final String SPECIAL = "{0} is not a file, a folder or a link, and an encrypted library cannot hold it. Move it out of the library, then turn encryption on again.";
    static final String ROOM = "Encrypting needs {0} free on the disk that holds {1}, and {2} is free: each file is written once more before its plain copy is removed (the largest is {3}), and the library grows by about 2 %. Make room, then turn encryption on again.";
    static final String ROOM_OPEN = "Opening needs {0} free on the disk that holds {1}, and {2} is free: each file is written once more before its encrypted copy is removed (the largest is {3}). Make room, then try again.";
    static final String DAMAGED = "The file {0} of the encrypted library is damaged ({1}), so nothing was opened.";
    static final String OTHER_WAY_ENCRYPTING = "The library is in the middle of being encrypted. It can be opened again once that has finished: turn encryption on to finish it first.";
    static final String OTHER_WAY_OPENING = "The library is in the middle of being opened. It can be encrypted again once that has finished: turn encryption off to finish it first.";
    static final String WRONG_KEY = "The library at {0} was being encrypted with another key than the one in the keys folder now: that folder is an older copy, or another computer's. Put back the keys folder the encryption began with, then try again. Nothing was changed.";
    static final String TWO_CLAIM = "Two files claim the name {0}: on the disk they are {1} and {2}. Nothing was changed. Move one of them out of the library, then try again.";
    static final String CHANGING = "A file in {0} kept changing while it was being converted, so the conversion stopped. Nothing is lost; close what writes there and try again.";
    static final String FOLDS = "On this computer two names that differ only by capital letters, or by how an accented letter is written, are the same file. In an encrypted library they are two different names. The program's own names are not affected; a file you put in the library by hand must be asked for by its exact name.";
    static final String TOP_FOLDER = "the library's own folder";
    static final String CASE_PAIR = "In {0}, {1} and another name differ only by capital letters (or by how an accented letter is written). On this computer's disk they cannot both exist, so {1} will be kept as {2}.";
    static final String HARD_LINKS = "{0} files of the library are hard links to one another (one file under more than one name). Each becomes a file of its own, with its content kept under every name.";
    static final String LINK_TARGET_LOST = "{0} links in the encrypted library point to something that is no longer there, under a name too long to be read back, such as {1}. Each is written back under its own name as a link that points at nothing, with that name written as the disk kept it: {1} → {2}.";
    static final String FOREIGN_KEPT = "{0} files in the encrypted library were not written by this program, such as {1}. They are kept as they are, in the same folders.";
    static final String VAULT = "Your library has a vault, a plain copy of it, at {0}. An encrypted library keeps none: once the encryption has finished, the vault's files that the library wrote are removed. Notes of your own in that folder are left. Copy the vault elsewhere first if you want to keep a plain copy.";
    static final String BACKUPS = "{0} backups made before now are in {1}. They are not encrypted, and they are left as they are: anyone who can read that folder can read them. The next {2} backups are encrypted and replace them one by one; delete them yourself sooner if you want.";
    static final String BACKUP_ONE = "A backup made before now is in {0}. It is not encrypted, and it is left as it is: anyone who can read that folder can read it. The next {1} backups are encrypted and replace it; delete it yourself sooner if you want.";
    static final String LOGS = "The program's own log at {0} keeps words of your questions from before. It is not encrypted and is left as it is; from now on it keeps none. You can delete that file.";
    static final String LOGS_KEPT = "The program's own log at {0} keeps words of your questions, and it goes on keeping them because the setting log_words says keep. It is not encrypted. Set log_words to none if it should keep none; you can delete that file.";
    static final String FREED = "Each file is written again encrypted and its plain copy removed. A disk marks the space of a removed file free but does not wipe it, so the plain bytes may stay readable with special tools until the space is used again. Encrypting the whole disk (FileVault, BitLocker, LUKS) covers that too.";

    // ---- a single person: the second step, at each surface ----

    static final String ASK_TERMINAL = "Have you copied the folder {0}? Type yes to encrypt the library now:";
    static final String NOT_A_TERMINAL = "When you have copied it, confirm in a terminal with: researchzosho settings set encryption on, or on the settings page: {0}";
    static final String PAGE_BOX = "I have copied the folder {0} to a place away from this computer";
    static final String PAGE_BUTTON = "Encrypt the library now";
    static final String PAGE_TURN_ON = "Turn encryption on";
    static final String PAGE_TURN_OFF = "Turn encryption off";
    static final String PAGE_OFF_BUTTON = "Open the library now";
    static final String PAGE_BOX_MISSING = "Tick the box once you have copied the folder. Nothing was encrypted.";
    static final String CHAT_ASK = "Have you copied the folder {0} to a place away from this computer? Type yes to encrypt the library now.";
    static final String AGENT_NOTE = "This step is not offered to an agent's tools, to an API key or to another site. The person confirms it at a terminal (researchzosho settings set encryption on), on the settings page ({0}) or in the chat, after copying the keys folder.";
    static final String AGENT_OFF = "Turning encryption off is not offered to an agent's tools, to an API key or to another site. The person turns it off at a terminal (researchzosho settings set encryption off), on the settings page ({0}) or in the chat.";
    static final String PERSON_ONLY = "This is done only by the person who keeps the library: in their own browser on this page, at a terminal (researchzosho settings set encryption on or off), or in the chat. It is not done for an API key, a reader or another program. Nothing was changed.";
    static final String CHAT_PERSON_ONLY = "This is answered only by the person who keeps the library, in the chat of their own browser or at a terminal; a program's or a reader's answer is not taken. Nothing was changed.";
    static final String CHAT_OFF_ASK = "Type yes to open the library now.";
    static final String OWN_ALONE = "The library's own question about encryption is answered alone, by typing yes to it; nothing was changed for it. It is asked again.";
    static final String NOT_YES = "Nothing was encrypted. The key files stay in {0}; turning encryption on again uses them.";
    static final String NOT_YES_OFF = "Nothing was changed: the library stays encrypted.";
    static final String OFF_ASK_TERMINAL = "Type yes to open the library now:";
    static final String JOB_RUNNING = "A research run is going now ({0}). Encrypt the library when it has finished: confirm again then.";
    static final String JOB_RUNNING_OFF = "A research run is going now ({0}). Open the library when it has finished: try again then.";
    static final String IN_USE = "Another command of this program is still using the library (one run in a terminal, or a program such as an AI assistant that runs researchzosho mcp). Close it, then try again. Nothing was changed.";
    static final String HELD_BY = "The library is still in use by {0}, so the conversion has not begun. Close it there; the conversion begins the next time the program starts with nothing else using the library. Nothing was changed.";
    static final String WAITING = "Waiting for {0} to let go of the library (at most a minute).";
    static final String HOLDER_MCP = "the MCP server an agent host started (process {0})";
    static final String HOLDER_CHAT = "a chat in a terminal (process {0})";
    static final String HOLDER_SERVE = "the program's service (process {0})";
    static final String HOLDER_COMMAND = "the command researchzosho {1} (process {0})";
    static final String HOLDER_UNKNOWN = "another process of this program (process {0})";
    static final String KEY_FILE_MISSING = "The key file {0} is not there, so nothing was converted. Put back that file (from the copy you keep of it), then try again.";
    static final String LOCK_UNUSABLE = "The program cannot hold its lock file {0} ({1}), so it cannot keep other commands out while the library is converted. Nothing was changed. Make the settings folder writable for you, then try again.";
    static final String TAKEN_BACK = "The encryption you asked for had not begun, so it is taken back: the library stays as it is. The key files stay in {0}.";
    static final String TAKEN_BACK_OFF = "The opening you asked for had not begun, so it is taken back: the library stays encrypted.";
    static final String FOLLOWING = "The service starts again and converts the library before anything else. This shows how far it has come; you can close this window, the conversion goes on.";
    static final String NOT_BEGUN = "The conversion has said nothing new for {0} minutes. researchzosho status, or the settings page, says how far it has come and, if it stopped, why.";
    static final String DOOR_BARE = "The library is being encrypted or opened. Ask again in a minute.";
    static final String IN_USE_BY_CONVERSION = "The library at {0} is being encrypted or opened by another command of this program; it can be used when that has finished.";
    static final String RESTARTING = "The program starts again now and encrypts the library before anything else. This page shows how far it has come.";
    static final String RESTARTING_OFF = "The program starts again now and opens the library before anything else. This page shows how far it has come.";
    static final String RESTART_BY_HAND = "Stop the program and start it again (researchzosho serve): it encrypts the library at its start.";
    static final String RESTART_BY_HAND_OFF = "Stop the program and start it again (researchzosho serve): it opens the library at its start.";
    static final String PROGRESS = "Encrypting: {0} of {1} files, {2} of {3}.";
    static final String PROGRESS_OFF = "Opening: {0} of {1} files, {2} of {3}.";
    static final String DOOR = "The library is being encrypted: {0} of {1} files done. Ask again in a minute.";
    static final String DOOR_OFF = "The library is being opened: {0} of {1} files done. Ask again in a minute.";
    static final String DONE = "The library is encrypted: {0} files, {1}, in {2}. Keep the copy of the keys folder: it is the only way in if this computer's copy is lost.";
    static final String DONE_OFF = "The library is no longer encrypted: {0} files, {1}, in {2}. The keys stay in {3}; the encrypted backups made meanwhile need them.";
    static final String VAULT_REMOVED = "The vault at {0} was removed ({1} files the library wrote).";
    static final String NOT_HERE = "{0} files and folders in this library have names that a plain folder on this computer cannot hold (one of them is stored on the disk as {1}). Nothing was changed: the library stays encrypted and whole. Turn encryption off on a system whose folders can hold such names, such as Linux or a Mac.";
    static final String ALREADY_ON = "The library is encrypted already.";
    static final String ALREADY_OFF = "The library is not encrypted.";
    static final String NEW_KEY = "A new key file was made: {0}. Copy it beside the others; without it this library cannot be read.";
    static final String STOPPED = "The conversion stopped at {0} of {1} files. Nothing is lost: it goes on from there the next time it is started.";
    static final String ERROR_OUTSIDE = "The conversion stopped on an error of the disk ({0}). Nothing is lost: it goes on from there the next time it is started.";
    static final String ERROR = "The conversion stopped at {0}: the disk said \"{1}\". Nothing is lost: it goes on from there the next time it is started.";
    static final String HELD_OPEN = "A program has {0} open, and Windows does not let the file be removed or moved while it is. Close that program, then start the conversion again: nothing is lost, and it goes on from there.";
    static final String NO_JOURNAL = "The disk that holds this library keeps no journal ({0}): if the power is cut while the work runs, the file being worked on can be lost. Keep a backup of the library until the work has ended.";

    // ---- status (a terminal) ----

    static final String STATUS_ON = "encryption: on, the library and your own content are encrypted (keys in {0})";
    static final String STATUS_OFF = "encryption: off";
    static final String STATUS_TURNING_ON = "encryption: being turned on, {0} of {1} files";
    static final String STATUS_TURNING_OFF = "encryption: being turned off, {0} of {1} files";
    static final String STATUS_WANTED_ON = "encryption: asked to be turned on; it begins when the service next starts with nothing else using the library";
    static final String STATUS_WANTED_OFF = "encryption: asked to be turned off; it begins when the service next starts with nothing else using the library";
    static final String STATUS_KEYS = "encryption: keys made in {0}, waiting for you to confirm you copied them";
    static final String STATUS_ON_NOT_THIS = "encryption: on, and the library at {0} is not encrypted: researchzosho settings set encryption on encrypts it";
    static final String UPDATE_BACK = "Going back to {0} was refused: that version cannot read an encrypted library, and a library here is encrypted or being converted. Turn encryption off first (researchzosho settings set encryption off), then go back.";

    // ---- under a service ----

    static final String KEEPER_ON = "Your library will be encrypted once nobody has used it for ten minutes. It takes {0}; nothing else changes for you: the service keeps its key.";
    static final String KEEPER_OFF = "Your library will be opened (its files written back unencrypted) once nobody has used it for ten minutes. It takes {0}.";
    static final String KEEPER_OFF_WHERE = "Encryption is turned off by the library's keeper on their account page of this service, not by an agent's tool or an API key. Nothing was changed.";
    static final String KEEPER_NOT_RECORDED = "Your choice could not be written down, so nothing will change. Try again, or use your account page of this service.";
    static final String REQUIRED_CLEARED = "This service now encrypts every library, so your earlier choice to keep this one unencrypted no longer applies and was cleared.";
    static final String KEEPER_SERVICE_OFF = "This service does not encrypt libraries; whoever runs it decides that.";
    static final String KEEPER_REQUIRED = "This service encrypts every library; encryption cannot be turned off here.";
    static final String SERVICE_BUSY = "The library {0} is being encrypted ({1} of {2} files). Ask again in a minute.";
    static final String SERVICE_BUSY_OFF = "The library {0} is being opened ({1} of {2} files). Ask again in a minute.";
    static final String SERVICE_WAITS = "The library {0} is being encrypted or opened ({1} of {2} files). That waits until it has finished.";
    static final String WORD_PENDING = "not encrypted yet: encrypted once nobody has used it for ten minutes";
    static final String WORD_PENDING_NODE = "not encrypted yet: waits for node {0}, which has no copy of the master key";
    static final String WORD_OPEN_NEXT = "encrypted: opened once nobody has used it for ten minutes";
    static final String WORD_ENCRYPTING = "being encrypted: {0} of {1} files";
    static final String WORD_HELD_UP = "It stopped: {0} It is tried again within a minute.";
    static final String WORD_TRIED_AGAIN = "It is tried again on {0}.";
    static final String WORD_OPENING = "being opened: {0} of {1} files";
    static final String KEY_FILE_FIELD = "Key file (for an encrypted library)";

    // ---- put together ----

    /** The size of {@code bytes} in plain words: 812 KB, 608 MB, 1.1 GB. */
    static String size(long bytes) {
        if (bytes < 1_000_000) return Math.max(1, Math.round(bytes / 1000.0)) + " KB";
        if (bytes < 1_000_000_000) return Math.round(bytes / 1_000_000.0) + " MB";
        return String.format(Locale.ROOT, "%.1f GB", bytes / 1e9);
    }

    /** About how long a conversion of {@code files} files and {@code bytes} bytes takes, measured: a millisecond and a half a file, and 100 MB a second. */
    static String estimate(long files, long bytes) { return took(Math.round(files * 1.5 / 1000 + bytes / 100e6)); }

    /** {@code seconds} as a person says it: less than a minute, about a minute, about 12 minutes, about 2 hours. */
    static String took(long seconds) {
        if (seconds < 50) return Pages.t("less than a minute");
        if (seconds < 90) return Pages.t("about a minute");
        if (seconds < 90 * 60) return Pages.t("about {0} minutes", Math.round(seconds / 60.0));
        return Pages.t("about {0} hours", Math.round(seconds / 3600.0));
    }

    /** How long it took, said at the end: 1 second, 26 seconds, 3 minutes. */
    static String lasted(long seconds) {
        if (seconds < 90) return Pages.n(Math.max(1, seconds), "1 second", "{0} seconds");
        return Pages.t("{0} minutes", Math.round(seconds / 60.0));
    }

    /** What the look found, in a sentence (the way it looked: encrypting or opening). */
    static String finding(Conversion.Finding f, Conversion.Way way) {
        return switch (f.what()) {
            case LINK_OUT -> Pages.t(LINK_OUT, f.n(), f.path(), f.other());
            case LINK_LONG_MISSING -> Pages.t(LINK_LONG_MISSING, f.n(), f.path(), f.other());
            case NAME_TOO_LONG -> Pages.t(NAME_TOO_LONG, f.path(), f.n());
            case NAME_NOT_TEXT -> Pages.t(NAME_NOT_TEXT, f.path());
            case UNREADABLE -> "folder".equals(f.third()) ? Pages.t(UNREADABLE_FOLDER, f.path()) : Pages.t(UNREADABLE, f.path(), f.other());
            case SPECIAL -> Pages.t(SPECIAL, f.path());
            case ROOM -> way == Conversion.Way.ENCRYPT ? Pages.t(ROOM, size(f.n()), f.path(), size(f.m()), size(Long.parseLong(f.other()))) : Pages.t(ROOM_OPEN, size(f.n()), f.path(), size(f.m()), size(Long.parseLong(f.other())));
            case DAMAGED -> Pages.t(DAMAGED, f.path(), f.other());
            case OTHER_WAY -> "encrypt".equals(f.other()) ? Pages.t(OTHER_WAY_ENCRYPTING) : Pages.t(OTHER_WAY_OPENING);
            case WRONG_KEY -> Pages.t(WRONG_KEY, f.path());
            case TWO_CLAIM -> Pages.t(TWO_CLAIM, f.path(), f.other(), f.third());
            case CHANGING -> Pages.t(CHANGING, f.path());
            case STOPPED -> Pages.t(STOPPED, f.n(), f.m());
            case NOT_HERE -> Pages.t(NOT_HERE, f.n(), f.path());
            case FOLDS -> Pages.t(FOLDS);
            case CASE_PAIR -> Pages.t(CASE_PAIR, ".".equals(f.path()) ? Pages.t(TOP_FOLDER) : f.path(), f.other(), f.third());
            case FOREIGN_KEPT -> Pages.t(FOREIGN_KEPT, f.n(), f.path());
            case HARD_LINKS -> Pages.t(HARD_LINKS, f.n());
            case LINK_TARGET_LOST -> Pages.t(LINK_TARGET_LOST, f.n(), f.path(), f.other());
            case NO_JOURNAL -> Pages.t(NO_JOURNAL, f.path());
            case IN_USE -> Pages.t(HELD_OPEN, f.path());
        };
    }

    /**
     * The same, as every place outside the library keeps it (a log, the store, the settings folder's progress file, the operator's page):
     * an entry named by its path on the disk, never by a clear name of an encrypted library.
     */
    static String findingOutside(Conversion.Finding f, Conversion.Way way) { return finding(f.outside(), way); }

    /** A stop on an error that is no finding, as a place outside the library keeps it: what kind of error, never its message (which may name a file). */
    /** A stop on an error that is no finding, on the person's own screen: where, and what the disk said; else what kind of error. */
    static String error(IOException e) {
        if (e instanceof Conversion.Stopped s) return finding(s.finding(), Conversion.Way.ENCRYPT);
        if (e instanceof FileSystemException f && f.getFile() != null)
            return Pages.t(ERROR, f.getFile(), f.getReason() != null ? f.getReason() : f instanceof AccessDeniedException ? "access denied" : f instanceof NoSuchFileException ? "no such file" : e.getClass().getSimpleName());
        return Pages.t(ERROR_OUTSIDE, e.getClass().getSimpleName());
    }

    static String errorOutside(IOException e) { return e instanceof Conversion.Stopped s ? findingOutside(s.finding(), Conversion.Way.ENCRYPT) : Pages.t(ERROR_OUTSIDE, e.getClass().getSimpleName()); }

    /** Who holds the library, in the person's own words. */
    static String holder(UseLock.Holder h) {
        return switch (h.verb()) {
            case "mcp" -> Pages.t(HOLDER_MCP, h.pid());
            case "chat" -> Pages.t(HOLDER_CHAT, h.pid());
            case "serve" -> Pages.t(HOLDER_SERVE, h.pid());
            case "" -> Pages.t(HOLDER_UNKNOWN, h.pid());
            default -> Pages.t(HOLDER_COMMAND, h.pid(), h.verb());
        };
    }

    // ---- the sentences with their values, for the classes that show them ----

    static String inUseByConversion(Path library) { return Pages.t(IN_USE_BY_CONVERSION, library); }
    static String inUse() { return Pages.t(IN_USE); }
    static String progress(Conversion.Way way, long fd, long f, long bd, long b) { return way == Conversion.Way.ENCRYPT ? Pages.t(PROGRESS, fd, f, size(bd), size(b)) : Pages.t(PROGRESS_OFF, fd, f, size(bd), size(b)); }
    static String door(Conversion.Way way, long fd, long f) { return way == Conversion.Way.ENCRYPT ? Pages.t(DOOR, fd, f) : Pages.t(DOOR_OFF, fd, f); }

    /** A terminal's own line, not through the language files: {0}, {1}… filled in. */
    static String terminal(String sentence, Object... values) {
        String out = sentence;
        for (int i = 0; i < values.length; i++) out = out.replace("{" + i + "}", String.valueOf(values[i]));
        return out;
    }
}
