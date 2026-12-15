package org.researchzosho.librarian;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The workers' wind-down in a run's budget, on the test's clock: every place the time a run keeps is reckoned counts it, the same way; its
 * bound; and how it is reckoned from the run's own turns.
 */
class WindDownBudgetTest {

    static final long MIN = 60_000L;
    private final AtomicLong clock = new AtomicLong(0);

    @BeforeEach void before() { Researcher.Budget.NOW = clock::get; Researcher.TURN_MS = () -> MIN; }
    @AfterEach void after() { Researcher.Budget.NOW = System::currentTimeMillis; Researcher.TURN_MS = null; }

    static Researcher.Budget.WindDown wind(long reckoned, long typical) { return new Researcher.Budget.WindDown(reckoned, typical); }

    /**
     * An hour, the write-up's eight minutes and a wind-down of five: the workers' time is up at 47, and the picture step's margin with it;
     * the minutes left for workers, the readers' shares and the parts' time all leave the five out; the critic reckons a round not yet
     * started at its own wind-down; and the parts give way to the wind-down where the two would pass the write-up's share.
     */
    @Test
    void everyPlaceTheKeptTimeIsReckonedCountsTheWindDown() {
        Researcher.Budget b = new Researcher.Budget(0, 60);
        b.wrapUp(8 * MIN);
        b.windDownBy(() -> wind(5 * MIN, 2 * MIN));
        assertEquals(5 * MIN, b.windDownMs());
        clock.set(46 * MIN);
        assertFalse(b.workersTimeUp(), "46 + 8 + 5 < 60"); assertFalse(b.writeUpTimeUp()); assertFalse(b.windDownBinds());
        clock.set(47 * MIN);
        assertTrue(b.workersTimeUp(), "47 + 8 + 5 = 60"); assertTrue(b.writeUpTimeUp(), "a worker's picture step does not eat its wind-down either");
        assertTrue(b.windDownBinds(), "no parts kept: the wind-down's own line"); assertFalse(b.keptBinds());
        clock.set(40 * MIN);
        assertEquals(7.0, b.minutesLeftForWorkers(), 1e-9, "60 - 8 - 5 - 40");
        assertEquals(10.0, b.minutesLeftForWorkers(2 * MIN), 1e-9, "a round not yet started, at its own wind-down of two");
        assertEquals(Math.round(3.5 * MIN), b.readerShareMs(1, 2), "two waves share the 7 minutes before the write-up and the wind-down");

        b.keepForParts(14 * MIN, 8 * MIN, 3 * MIN, 2);
        assertEquals(6 * MIN, b.partsMs(), "fourteen minutes in parts, within the share of 24 less the wind-down's five");
        clock.set(41 * MIN);
        assertTrue(b.workersTimeUp(), "41 + 8 + 6 + 5 = 60"); assertTrue(b.keptBinds()); assertFalse(b.windDownBinds(), "the parts' line says it");

        clock.set(0);   // a budget's clock starts at its making
        Researcher.Budget share = new Researcher.Budget(0, 60);
        share.wrapUp(8 * MIN);
        share.keepForParts(22 * MIN, 8 * MIN, 3 * MIN, 3);   // made with no worker running: no wind-down beside it
        assertEquals(14 * MIN, share.partsMs()); assertEquals(3, share.partsKept());
        assertEquals(14 * MIN, share.partsBeside(2 * MIN), "22 + 2 is within the share of 24");
        assertEquals(11 * MIN, share.partsBeside(5 * MIN), "24 - 5 - 8: the parts give way to the wind-down"); assertEquals(3, share.partsKeptBeside(5 * MIN), "(8 + 11 - 8) / 3");
        assertEquals(6 * MIN, share.partsBeside(10 * MIN)); assertEquals(2, share.partsKeptBeside(10 * MIN));
        clock.set(30 * MIN);
        assertEquals(60 - 8 - 11 - 5 - 30, share.minutesLeftForWorkers(5 * MIN), 1e-9, "the critic's round at its wind-down of five, the parts beside it");
        share.windDownBy(() -> wind(5 * MIN, 2 * MIN));
        share.keepForParts(22 * MIN, 8 * MIN, 3 * MIN, 3);   // made while the workers run: their wind-down beside it
        assertEquals(11 * MIN, share.partsMs()); assertEquals(3, share.partsKept());

        Researcher.Budget untimed = new Researcher.Budget(0, 0);
        untimed.wrapUp(8 * MIN); untimed.windDownBy(() -> wind(5 * MIN, 2 * MIN));
        assertEquals(0, untimed.windDownMs()); assertFalse(untimed.workersTimeUp()); assertFalse(untimed.windDownBinds());
        assertEquals(1e9, untimed.minutesLeftForWorkers(), 1e-3);
    }

    /**
     * The bound: what the measured turns add beyond the closing turns at the typical turn is kept only within the write-up's share of the
     * run, two fifths, beside the write-up: so however slow or few the turns measured, the stop never comes before three fifths of the run
     * on their account; a run whose write-up alone takes the share keeps the closing turns at the typical turn, as before. A measured
     * wind-down shorter than that is kept as measured.
     */
    @Test
    void theWindDownTakesNoMoreThanTheWriteUpsShareLeaves() {
        Researcher.Budget hour = new Researcher.Budget(0, 60);
        hour.wrapUp(8 * MIN);
        assertEquals(5 * MIN, hour.windDownKept(wind(5 * MIN, 2 * MIN)));
        assertEquals(16 * MIN, hour.windDownKept(wind(40 * MIN, 2 * MIN)), "a slow measure: the share's 24 less the write-up's 8");
        assertEquals(MIN, hour.windDownKept(wind(MIN, 2 * MIN)), "a quick one, as measured");
        Researcher.Budget half = new Researcher.Budget(0, 30);
        half.wrapUp(12 * MIN);
        assertEquals(2 * MIN, half.windDownKept(wind(5 * MIN, 2 * MIN)), "the write-up takes the share: the closing turns at the typical turn, as before");
        Researcher.Budget brief = new Researcher.Budget(0, 20);
        brief.wrapUp(10 * MIN);
        assertEquals(2 * MIN, brief.windDownKept(wind(5 * MIN, 2 * MIN)), "the write-up is over the share: the same");
        assertEquals(0, new Researcher.Budget(0, 0).windDownKept(wind(5 * MIN, 2 * MIN)), "no time limit: none");
        assertEquals(0, hour.windDownKept(null));
        hour.windDownBy(() -> wind(40 * MIN, 2 * MIN));
        clock.set(36 * MIN);
        assertTrue(hour.workersTimeUp(), "36 + 8 + 16 = 60: three fifths of the hour");
        clock.set(36 * MIN - 1);
        assertFalse(hour.workersTimeUp(), "and not a moment sooner");
    }

    /**
     * The wind-down is reckoned from the run's own turns: the turn in flight at the median of the round's calls once there are three (fewer,
     * or one slow among three, do not decide it: the run's typical turn stands in, then the median), the summary at the 80th percentile of
     * the run's closing calls (before any, at the turn in flight); two closing turns for each reader, half at each. A call during which the
     * run waited for an absent server, or that took none of the run's clock, is not a measure.
     */
    @Test
    void theWindDownIsReckonedFromTheRunsOwnTurns() {
        Researcher r = new Researcher(new ResearcherTest.ScriptedDrive(), new ResearcherTest.FakeTools(), s -> { }, 1);
        assertEquals(MIN, r.turnInFlightMs(), "nothing measured: the typical turn");
        assertEquals(MIN, r.closingCallMs());
        assertEquals(new Researcher.Budget.WindDown(2 * MIN, 2 * MIN), r.windDownOf(2), "the closing turns at the typical turn, as the write-up's estimate held them");
        assertEquals(Researcher.Budget.WindDown.NONE, r.windDownOf(0), "no worker running: none");
        r.turnMeasured(new long[]{10 * MIN, 0}, false);
        r.turnMeasured(new long[]{9 * MIN, 0}, false);
        assertEquals(MIN, r.turnInFlightMs(), "two slow calls are few: the typical turn still");
        r.turnMeasured(new long[]{2 * MIN, 0}, false);
        assertEquals(9 * MIN, r.turnInFlightMs(), "three: their median");
        r.turnMeasured(new long[]{2 * MIN, 0}, false);
        r.turnMeasured(new long[]{2 * MIN, 0}, false);
        assertEquals(2 * MIN, r.turnInFlightMs(), "two slow among five do not decide it");
        assertEquals(2 * MIN, r.closingCallMs(), "no summary measured: the turn in flight");
        r.turnMeasured(new long[]{3 * MIN, 0}, true);
        assertEquals(3 * MIN, r.closingCallMs());
        for (int i = 0; i < 4; i++) r.turnMeasured(new long[]{MIN, 0}, true);
        assertEquals(3 * MIN, r.closingCallMs(), "the 80th percentile of five: the longest");
        r.turnMeasured(new long[]{MIN, 0}, true);
        assertEquals(MIN, r.closingCallMs(), "of six, the fifth: one minute");
        r.turnMeasured(new long[]{30 * MIN, 1}, true);
        r.turnMeasured(new long[]{0, 0}, true);
        assertEquals(MIN, r.closingCallMs(), "a call that waited for an absent server, or took none of the clock, is not kept");
        assertEquals(new Researcher.Budget.WindDown(Math.round(3 * (2 * MIN + MIN) / 2.0), 3 * MIN), r.windDownOf(3), "three closing turns, half at each");
    }
}
