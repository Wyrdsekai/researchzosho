package org.researchzosho.drive;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The paces a piece of work's own calls show: the reading pace over the time the calls were under way, three side by side counting as the
 * server's reading while they ran; the writing pace over the time the writing calls took less the reading of their prompts.
 */
class ReadsTest {
    static final long S = 1_000_000_000L;

    @Test
    void threeCallsSideBySideReadAtTheServersPaceNotAThirdOfIt() {
        DriveClient.Reads r = new DriveClient.Reads();
        r.add(1_000, 0, S, 1);
        assertEquals(0, r.perSecond(), "one call is too little to say");
        r.add(1_000, 0, S, 2);
        r.add(1_000, 0, S, 4);
        assertEquals(3_000, r.perSecond(), 1e-6, "3,000 tokens in the one second the three were under way together");
        r.add(2_000, 3 * S, 4 * S, 1);   // one more, alone, after a second with none under way
        assertEquals(2_500, r.perSecond(), 1e-6, "5,000 tokens over the two seconds something was being read");
        r.add(5_000, 5 * S, 6 * S, 200);   // a call that wrote two hundred tokens is no reading's time
        r.add(150, 7 * S, 8 * S, 1);       // nor one that read a hundred and fifty
        assertEquals(2_500, r.perSecond(), 1e-6);
    }

    @Test
    void theWritingPaceIsWhatTheWritingCallsWroteLessTheirReading() {
        DriveClient.Reads r = new DriveClient.Reads();
        assertEquals(0, r.writesPerSecond(1_000));
        r.add(300, 0, S + S / 10, 30);   // 300 tokens read at 3,000 a second take 0.1 s; the 30 written took the second left
        assertEquals(30, r.writesPerSecond(3_000), 1e-6);
        assertEquals(0, r.writesPerSecond(0), "no reading pace, nothing to take off");
        r.add(300, 0, S, 4);   // a call that wrote four tokens is no writing's time
        assertEquals(30, r.writesPerSecond(3_000), 1e-6);
    }
}
