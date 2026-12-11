package org.researchzosho.librarian;

import org.researchzosho.files.Conversion;
import org.researchzosho.files.RootRecord;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystemException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
import java.util.function.BooleanSupplier;

/**
 * {@code researchzosho settings set encryption on|off} at the command line (stage 4b): the first step's words, then, in a terminal, the
 * person's typed yes; with no terminal the second step is not taken. The conversion runs in the command when no service of the program
 * runs, else at the service's start, which the command asks for and follows, saying how far it has come and how it ended. A conversion
 * that was asked for and has not begun is taken back by the other word.
 */
final class EncryptionCommand {
    private EncryptionCommand() { }

    /**
     * The settings page as the sentences name it: at the address the library's service answered on when it last started (it writes that
     * down in the library), else the page's path alone, with no port the program cannot know.
     */
    static String settingsPage(LibraryStore store) {
        try {
            Path f = store == null ? null : ChatShown.addressFile(store);
            if (f != null && Files.isRegularFile(f)) {
                String a = Files.readString(f, StandardCharsets.UTF_8).strip();
                if (a.matches("https?://[^\\s]+")) return a.replaceAll("/+$", "") + "/settings";
            }
        } catch (IOException | RuntimeException unknown) { /* not written down, or not readable now: the path alone */ }
        return "/settings";
    }

    /** How long the command follows the service with no change in what it says before it says so and ends. */
    static long QUIET_MS = 5 * 60_000L;

    /** The command, with the person's terminal ({@code in}; null: no terminal) and whether a service of the program runs ({@code service}). */
    static int set(LibraryStore store, String value, PrintStream out, BufferedReader in, BooleanSupplier service) {
        String v = value == null ? "" : value.strip().toLowerCase(Locale.ROOT);
        if (!v.equals("on") && !v.equals("off") && !v.isEmpty()) { out.println(EncryptionWords.terminal("encryption is one of on, off. Nothing was changed.")); return 1; }
        Path library = PersonEncryption.folder(store);
        String page = settingsPage(store);
        try {
            return v.equals("on") ? on(library, page, out, in, service) : off(library, page, out, in, service);
        } catch (IOException | RuntimeException e) {   // a refusal (a marked root, a key not here) is said, never a stack trace
            out.println(e instanceof FileSystemException f && f.getReason() == null ? EncryptionWords.error(f) : e.getMessage());   // a file the disk refused, named alone by Java: said in a sentence
            return 1;
        }
    }

    private static int on(Path library, String page, PrintStream out, BufferedReader in, BooleanSupplier service) throws IOException {
        Conversion.Way marked = Conversion.marked(library);
        PersonEncryption.Owed owed = PersonEncryption.owed();
        boolean ours = owed != null && owed.library().equals(library);
        if (ours && owed.way() == Conversion.Way.OPEN && marked == null && PersonEncryption.wantedNotBegun(library)) {   // an opening asked for that has not begun: taken back
            if (in == null) { out.println(EncryptionWords.terminal(EncryptionWords.NOT_A_TERMINAL, page)); return 0; }
            out.println(PersonEncryption.takeBack(library));
            return 0;
        }
        if (marked == Conversion.Way.OPEN || ours && owed.way() == Conversion.Way.OPEN) { out.println(Pages.t(EncryptionWords.OTHER_WAY_OPENING)); return 1; }
        boolean resume = marked == Conversion.Way.ENCRYPT || ours;   // confirmed before: finished now
        if (!resume && RootRecord.in(library)) { out.println(Pages.t(EncryptionWords.ALREADY_ON)); return 0; }
        if (!resume) {
            PersonEncryption.Keyed k = PersonEncryption.keys(library);
            PersonEncryption.Said s = PersonEncryption.look(library, Conversion.Way.ENCRYPT);
            for (String line : PersonEncryption.firstStep(k, s)) out.println(line);
            if (!s.clear()) return 1;
            if (in == null) { out.println(EncryptionWords.terminal(EncryptionWords.NOT_A_TERMINAL, page)); return 0; }
            String job = PersonEncryption.runningJob(new LibraryStore(library));
            if (job != null) { out.println(Pages.t(EncryptionWords.JOB_RUNNING, job)); return 1; }
            out.print(EncryptionWords.terminal(EncryptionWords.ASK_TERMINAL, k.folder()) + " ");
            out.flush();
            String answer = in.readLine();
            if (answer == null || !answer.strip().equalsIgnoreCase("yes")) { out.println(Pages.t(EncryptionWords.NOT_YES, k.folder())); return 0; }
        }
        return go(library, Conversion.Way.ENCRYPT, out, service);
    }

    private static int off(Path library, String page, PrintStream out, BufferedReader in, BooleanSupplier service) throws IOException {
        Conversion.Way marked = Conversion.marked(library);
        PersonEncryption.Owed owed = PersonEncryption.owed();
        boolean ours = owed != null && owed.library().equals(library);
        if (ours && owed.way() == Conversion.Way.ENCRYPT && marked == null && PersonEncryption.wantedNotBegun(library)) {   // an encryption asked for that has not begun: taken back
            if (in == null) { out.println(Pages.t(EncryptionWords.AGENT_OFF, page)); return 1; }
            out.println(PersonEncryption.takeBack(library));
            return 0;
        }
        if (marked == Conversion.Way.ENCRYPT || ours && owed.way() == Conversion.Way.ENCRYPT) { out.println(Pages.t(EncryptionWords.OTHER_WAY_ENCRYPTING)); return 1; }
        boolean resume = marked == Conversion.Way.OPEN || ours;
        if (!resume && !RootRecord.in(library)) { out.println(Pages.t(EncryptionWords.ALREADY_OFF)); return 0; }
        if (!resume) {
            PersonEncryption.Said s = PersonEncryption.look(library, Conversion.Way.OPEN);
            for (String line : s.stops()) out.println(line);
            if (!s.clear()) return 1;
            out.println(s.summary());
            for (String line : s.said()) out.println(line);
            if (in == null) { out.println(Pages.t(EncryptionWords.AGENT_OFF, page)); return 1; }
            String job = PersonEncryption.runningJob(new LibraryStore(library));
            if (job != null) { out.println(Pages.t(EncryptionWords.JOB_RUNNING_OFF, job)); return 1; }
            out.print(EncryptionWords.terminal(EncryptionWords.OFF_ASK_TERMINAL) + " ");
            out.flush();
            String answer = in.readLine();
            if (answer == null || !answer.strip().equalsIgnoreCase("yes")) { out.println(Pages.t(EncryptionWords.NOT_YES_OFF)); return 0; }
        }
        return go(library, Conversion.Way.OPEN, out, service);
    }

    /**
     * The second step given: what is owed written; then the conversion here, or at the service's start. This command lets go of the library
     * first (its own use lock), so it never keeps out the conversion it asked for, then asks for the restart and follows it.
     */
    private static int go(Path library, Conversion.Way way, PrintStream out, BooleanSupplier service) throws IOException {
        PersonEncryption.owe(way, library);
        if (service.getAsBoolean()) {
            UseLock.release();
            if (Service.restartForConversion(out, false) != 0) { out.println((way == Conversion.Way.ENCRYPT ? Pages.t(EncryptionWords.RESTART_BY_HAND) : Pages.t(EncryptionWords.RESTART_BY_HAND_OFF))); return 0; }
            return follow(way, out);
        }
        try {
            PersonEncryption.Done d = PersonEncryption.convert(library, way, out::println);
            for (String line : d.said()) out.println(line);
            return 0;
        } catch (PersonEncryption.Refused r) { out.println(r.getMessage()); return 1; }
    }

    /**
     * The service converts at its start: its progress, as it keeps it in the settings folder, said as it changes, until it has ended or
     * stopped (and why); when nothing changes for {@link #QUIET_MS} the command says so and ends (the service goes on).
     */
    private static int follow(Conversion.Way way, PrintStream out) {
        out.println(Pages.t(EncryptionWords.FOLLOWING));
        String last = "";
        long changed = System.currentTimeMillis();
        while (true) {
            PersonEncryption.Progress p = PersonEncryption.progress();
            if (p != null && p.way() == way) {
                if (p.stopped() != null && !p.stopped().isEmpty()) { out.println(p.stopped()); return 1; }
                if (p.finished() && PersonEncryption.owed() == null) { out.println(p.ended()); return 0; }
                String now = EncryptionWords.progress(way, p.filesDone(), p.files(), p.bytesDone(), p.bytes());
                if (!now.equals(last)) { out.println(now); last = now; changed = System.currentTimeMillis(); }
            }
            if (System.currentTimeMillis() - changed > QUIET_MS) { out.println(Pages.t(EncryptionWords.NOT_BEGUN, QUIET_MS / 60_000)); return 1; }
            try { Thread.sleep(500); } catch (InterruptedException e) { Thread.currentThread().interrupt(); return 1; }
        }
    }
}
