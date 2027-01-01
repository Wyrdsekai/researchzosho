package org.researchzosho.librarian;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Per-worker loop, oscillation, and stagnation detector: ping-pong A -> B -> A -> B cycles,
 * repeated consecutive tool errors, repeated unchanged outputs, and progress resets on note/fresh output.
 */
class LoopGuardTest {
    private static final ObjectMapper M = new ObjectMapper();

    private static ObjectNode arg(String k, String v) {
        return M.createObjectNode().put(k, v);
    }

    @Test
    void detectsPingPongOscillationAndIgnoresTerminalCalls() {
        LoopGuard g = new LoopGuard();
        ObjectNode a = arg("query", "alpha");
        ObjectNode b = arg("url", "https://example.org/beta");

        assertNull(g.beforeCall("web_search", a));
        assertEquals("", g.afterCall("web_search", a, "1. Beta — https://example.org/beta"));

        assertNull(g.beforeCall("web_fetch", b));
        assertEquals("", g.afterCall("web_fetch", b, "Beta page text"));

        assertNull(g.beforeCall("web_search", a));
        assertEquals("", g.afterCall("web_search", a, "1. Beta — https://example.org/beta"));

        String nudge = g.beforeCall("web_fetch", b);
        assertNotNull(nudge, "A -> B -> A -> B oscillation must trigger loop break");
        assertTrue(nudge.contains("Loop detected"), nudge);
        assertEquals(1, g.breaks());

        // Terminal / evidence calls are never treated as oscillation
        assertNull(g.beforeCall("note", arg("claim", "x")));
        assertNull(g.beforeCall("done", arg("summary", "y")));
    }

    @Test
    void detectsConsecutiveErrorStagnationAndResetsOnNote() {
        LoopGuard g = new LoopGuard();
        assertEquals("", g.afterCall("web_fetch", arg("url", "https://example.org/1"), "ERROR: HTTP 404 on https://example.org/1"));
        assertEquals("", g.afterCall("web_fetch", arg("url", "https://example.org/2"), "ERROR: HTTP 404 on https://example.org/2"));
        // Recording a note resets the error streak
        assertEquals("", g.afterCall("note", arg("claim", "recorded"), "noted #1"));
        assertEquals("", g.afterCall("web_fetch", arg("url", "https://example.org/3"), "ERROR: HTTP 404 on https://example.org/3"));
        assertEquals("", g.afterCall("web_fetch", arg("url", "https://example.org/4"), "ERROR: HTTP 404 on https://example.org/4"));
        String nudge = g.afterCall("web_fetch", arg("url", "https://example.org/5"), "ERROR: HTTP 404 on https://example.org/5");
        assertTrue(nudge.contains("Stagnation guard"), nudge);
        assertEquals(1, g.breaks());
    }

    @Test
    void detectsUnchangedOutputStagnationAndResetsOnFreshOutput() {
        LoopGuard g = new LoopGuard();
        assertEquals("", g.afterCall("web_search", arg("query", "q1"), "<<<SOURCE_111>>>\nFetched 2026-12-31T10:00Z\nNo results found."));
        assertEquals("", g.afterCall("web_search", arg("query", "q2"), "<<<SOURCE_222>>>\nFetched 2026-12-31T10:01Z\nNo results found."));
        // Fresh output breaks the streak
        assertEquals("", g.afterCall("web_search", arg("query", "q3"), "1. Real hit — https://example.org/hit"));
        assertEquals(0, g.breaks());

        assertEquals("", g.afterCall("web_search", arg("query", "q4"), "No results found."));
        assertEquals("", g.afterCall("web_search", arg("query", "q5"), "No results found."));
        String nudge = g.afterCall("web_search", arg("query", "q6"), "No results found.");
        assertTrue(nudge.contains("returned the same result 3 times"), nudge);
        assertEquals(1, g.breaks());
    }
}
