package org.researchzosho.librarian;

import org.jline.reader.EndOfFileException;
import org.jline.reader.LineReader;
import org.jline.reader.LineReaderBuilder;
import org.jline.reader.UserInterruptException;
import org.jline.reader.impl.history.DefaultHistory;
import org.jline.terminal.Terminal;
import org.jline.terminal.TerminalBuilder;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Instant;

import java.nio.file.Files;
/**
 * The terminal chat's input and output. On a real terminal: line editing, a history the up and down
 * arrows walk through (kept in the library, so it survives the program), Ctrl-R to search it, and
 * notices printed above the prompt without disturbing what is being typed. When input is a pipe or a
 * file: a plain reader, so scripts work as before.
 */
public interface ChatIo extends AutoCloseable {

    /** One line from the person; null when input has ended (Ctrl-D, or the pipe closed). */
    String readLine(String prompt);

    /** A line from another thread while the person may be typing: it appears above the prompt. */
    void notifyLine(String s);

    /**
     * Words as a terminal may be sent them: the line ends and tabs kept, every other control character left out. A model's reply is
     * printed as it came, and a terminal reads an escape character as the start of a command of its own (a link drawn over other words,
     * the window's title set, the screen cleared, on some a file asked for); the words of a model, or of a page it read, are never one
     * (0.8.1).
     */
    static String plain(String s) { return s == null ? "" : s.replaceAll("[\\p{Cc}&&[^\\n\\t]]", ""); }

    @Override void close();

    /**
     * The history kept from now on in {@code file}, read again from there; null: none kept (the library is being encrypted or opened, and the
     * chat writes nothing into it meanwhile, stage 4b).
     */
    default void historyAt(Path file) { }

    /** Where the history is kept: in the library, beside the conversations. */
    static Path historyFile(LibraryStore store) { return store.root().resolve("catalog").resolve("chat").resolve("history"); }

    /** A line editor when there is a terminal, a plain reader otherwise. The check comes first so that a pipe never makes the terminal library complain. */
    static ChatIo open(LibraryStore store) {
        if (System.console() == null) return new Plain();
        try {
            Terminal t = TerminalBuilder.builder().system(true).build();
            if (t.getType() != null && t.getType().startsWith(Terminal.TYPE_DUMB)) { t.close(); return new Plain(); }
            return new Editor(t, historyFile(store));
        } catch (IOException | RuntimeException e) {
            return new Plain();
        }
    }

    /** A pipe, a file, or a terminal the editor cannot drive. */
    final class Plain implements ChatIo {
        private final BufferedReader in = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8));
        @Override public String readLine(String prompt) {
            synchronized (System.out) { System.out.print(prompt); System.out.flush(); }
            try { return in.readLine(); } catch (IOException e) { return null; }
        }
        @Override public void notifyLine(String s) { synchronized (System.out) { System.out.println("\n" + ChatIo.plain(s)); System.out.print("> "); System.out.flush(); } }
        @Override public void close() { }
    }

    /** A real terminal: editing, history, notices above the prompt. */
    final class Editor implements ChatIo {
        private final Terminal terminal;
        private final LineReader reader;

        Editor(Terminal terminal, Path history) {
            this.terminal = terminal;
            try { Files.createDirectories(history.getParent()); } catch (IOException ignored) { }
            this.reader = LineReaderBuilder.builder().terminal(terminal)
                    .history(new DefaultHistory() {
                        @Override public void add(Instant time, String line) {
                            super.add(time, line == null ? null : ChatCommands.redact(ModelsTurn.redact(line)));
                        }
                    })
                    .variable(LineReader.HISTORY_FILE, history)
                    .variable(LineReader.HISTORY_SIZE, 2000)
                    .option(LineReader.Option.HISTORY_IGNORE_DUPS, true)
                    .option(LineReader.Option.DISABLE_EVENT_EXPANSION, true)   // "!" in a question is a "!", not a history command
                    .build();
        }

        @Override public String readLine(String prompt) {
            try { return reader.readLine(prompt); }
            catch (UserInterruptException e) { return ""; }     // Ctrl-C clears the line and stays in the conversation
            catch (EndOfFileException e) { return null; }       // Ctrl-D leaves
        }

        @Override public void notifyLine(String s) {
            String shown = ChatIo.plain(s);
            try { reader.printAbove(shown); }
            catch (RuntimeException e) { terminal.writer().println(shown); terminal.writer().flush(); }
        }

        @Override public void historyAt(Path file) {
            if (file == null) { reader.setVariable(LineReader.DISABLE_HISTORY, true); return; }
            reader.setVariable(LineReader.HISTORY_FILE, file);
            try { reader.getHistory().attach(reader); } catch (RuntimeException ignored) { }
            reader.setVariable(LineReader.DISABLE_HISTORY, false);
        }

        @Override public void close() {
            if (Boolean.TRUE.equals(reader.getVariable(LineReader.DISABLE_HISTORY))) { try { terminal.close(); } catch (IOException ignored) { } return; }   // stepped aside: nothing written into the library
            try { reader.getHistory().save(); } catch (IOException | RuntimeException ignored) { }
            try { terminal.close(); } catch (IOException ignored) { }
        }
    }
}
