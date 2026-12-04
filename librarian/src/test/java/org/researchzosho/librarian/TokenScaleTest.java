package org.researchzosho.librarian;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The estimate of a prompt's tokens is corrected by what the servers say they counted: the process's correction, as before, and each
 * server's own, by its address and model, which a step that knows its server reads. One model's answers never move another's.
 */
class TokenScaleTest {

    @Test
    void aServersAnswersCorrectItsOwnEstimateAndNoOthers() {
        double was = Researcher.tokenScale;
        String a = "http://127.0.0.1:18110", b = "http://127.0.0.1:18111";
        try {
            assertEquals(1.0, Researcher.scaleOf(a, "stand-in"), "nothing taught yet");
            Researcher.calibrate(1_000, 100, Researcher.scaleKey(a, "stand-in"));   // a server that counts a tenth of the estimate: to the floor, by 3 % a call
            assertEquals(0.97, Researcher.scaleOf(a, "stand-in"), 1e-9);
            assertEquals(0.97, Researcher.scaleOf(a + "/v1", "stand-in"), 1e-9, "its address in any of its forms");
            assertEquals(1.0, Researcher.scaleOf(b, "stand-in"), "another server is not moved");
            assertEquals(1.0, Researcher.scaleOf(a, "another-model"), "nor another model at the same address");
            for (int i = 0; i < 20; i++) Researcher.calibrate(1_000, 100, Researcher.scaleKey(a, "stand-in"));
            assertEquals(0.8, Researcher.scaleOf(a, "stand-in"), 1e-9, "its floor");
            Researcher.calibrate(1_000, 2_000, Researcher.scaleKey(b, "stand-in"));   // one that counts twice the estimate: at once
            assertEquals(2.0 * 1.03, Researcher.scaleOf(b, "stand-in"), 1e-9);
            Researcher.calibrate(1_000, 100);   // a step that does not know its server: the process's correction alone, as before
            assertEquals(0.8, Researcher.scaleOf(a, "stand-in"), 1e-9);
        } finally { Researcher.tokenScale = was; }
    }
}
