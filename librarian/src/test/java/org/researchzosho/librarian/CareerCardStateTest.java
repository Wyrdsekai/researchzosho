package org.researchzosho.librarian;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * A company's card says where its run stands by the run's own state (0.8.5): a card filed in a library used from the terminal with no
 * service only waits, and was said to be running ("The card is running (J-0003)" on every passing opening of a security engineer's
 * search, whose cards never started).
 */
class CareerCardStateTest {
    private static final ObjectMapper M = new ObjectMapper();

    private static ObjectNode company(String id, boolean full) {
        ObjectNode c = M.createObjectNode().put("name", "Quillfeather Labs");
        c.putObject("card").put("job_id", id).put("filed", "2026-11-27").put("full", full).put("built", "");
        return c;
    }

    @Test void theCardSaysWhetherItsRunWaitsRunsOrFailed(@TempDir Path tmp) throws Exception {
        LibraryStore store = new LibraryStore(tmp.resolve("lib")); store.init();
        Jobs jobs = new Jobs(store, j -> { throw new IllegalStateException("nothing runs here"); });
        String id = jobs.submit("research", "person", M.createObjectNode().put("question", "What is Quillfeather Labs?"));
        ObjectNode c = company(id, false);
        assertEquals("The card waits to start (" + id + ")", CareerCompany.needs(store, c), "filed, and no service has started it");
        String[] during = new String[1];
        jobs.runHere(id, j -> { during[0] = CareerCompany.needs(store, c); return "landed"; });
        assertEquals("The card is running (" + id + ")", during[0]);
        assertEquals("The card's run ended with nothing on the shelves (" + id + ")", CareerCompany.needs(store, c), "done, and nothing of the company on the shelves");

        String failing = jobs.submit("research", "person", M.createObjectNode().put("question", "Who is Quillfeather Labs?"));
        jobs.runHere(failing, j -> { throw new IllegalStateException("no model answered"); });
        assertEquals("The full dossier's run failed (" + failing + ")", CareerCompany.needs(store, company(failing, true)));
        assertEquals("The full dossier is filed (J-9999)", CareerCompany.needs(store, company("J-9999", true)), "no record of the run");
    }
}
