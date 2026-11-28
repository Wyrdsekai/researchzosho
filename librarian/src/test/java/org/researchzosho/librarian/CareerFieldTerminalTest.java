package org.researchzosho.librarian;

import ch.qos.logback.classic.Logger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.researchzosho.drive.DriveClient;
import org.slf4j.LoggerFactory;

import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The field's research run in a person's terminal after a search made there keeps the model client's notes on each request out of it
 * (0.8.5): the terminal printed "drive → 13 msgs, 58215 req-chars, max_tokens=8192, tools=31 …" between the run's stages. The service,
 * which runs the same job when it is running, keeps them in its log. The logging is put back after each test (LogsStayPut).
 */
class CareerFieldTerminalTest {
    static final Logger CLIENT = (Logger) LoggerFactory.getLogger(DriveClient.class);

    @Test void theRunInTheTerminalTurnsTheModelClientsNotesDown(@TempDir Path tmp) throws Exception {
        LibraryStore store = new LibraryStore(tmp.resolve("lib")); store.init();
        assertTrue(CLIENT.isInfoEnabled(), "as a process starts, the client's notes are on");
        assertEquals("", CareerEmployers.runHere(store, "J-0404", line -> { }), "no such run waits: nothing runs");
        assertFalse(CLIENT.isInfoEnabled(), "here, in a person's terminal, they are not shown");
        assertTrue(CLIENT.isWarnEnabled(), "a warning still is");
    }

    @Test void theServiceKeepsThemInItsLog(@TempDir Path tmp) throws Exception {
        LibraryStore store = new LibraryStore(tmp.resolve("lib")); store.init();
        DriveClient.service = true;
        CareerEmployers.runHere(store, "J-0404", line -> { });
        assertTrue(CLIENT.isInfoEnabled());
    }
}
