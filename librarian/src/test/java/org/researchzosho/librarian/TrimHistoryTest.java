package org.researchzosho.librarian;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.researchzosho.Config;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * A reader's history is cleared in rare steps (2026-12-02): once it passes 55 % of the window, its oldest tool answers are cleared down
 * to a lower mark, so that the turns after it only add to the end, which a model server's prompt cache keeps. Measured on two real runs
 * with the run's trace: a local model with a 32,768-token window kept its earlier prompt at the front on 1 to 4 of a reader's 13 turns,
 * because the old rule cleared just enough to get under the mark on every turn once the history was full. A simulated reader here, with
 * the sizes the real traces show, run through the program's own function; no model.
 */
class TrimHistoryTest {
    static final ObjectMapper J = new ObjectMapper();
    double scale;

    @BeforeEach void plainScale() { scale = Researcher.tokenScale; Researcher.tokenScale = 1.0; }
    @AfterEach void back() { Researcher.tokenScale = scale; Config.provide(Map.of()); }

    // ---- a simulated reader ----

    /** One turn of a reader: what the model wrote (its calls, with the size of their arguments) and the size of each answer. */
    record Turn(int[] args, int[] answers) { }

    static final int SEARCH = 2_600, PAGE = 6_256, NOTE = 90;   // a page's answer is cut at 6,000 characters, and the reader's note on it follows
    static Turn searches() { return new Turn(new int[]{60, 60, 60}, new int[]{2_500, 2_400, 2_300}); }
    static Turn page() { return new Turn(new int[]{90, 400, 400}, new int[]{PAGE, NOTE, NOTE}); }
    static Turn twoPages() { return new Turn(new int[]{90, 90, 400}, new int[]{PAGE, PAGE, NOTE}); }

    /** Thirteen turns, about 9,400 characters added a turn as the real readers' were: searches, pages, two pages at once. */
    static List<Turn> reader() {
        return List.of(searches(), page(), twoPages(), page(), searches(), page(), twoPages(), page(), searches(), twoPages(), page(), page(), twoPages());
    }

    static String filler(int n) { StringBuilder b = new StringBuilder(n); while (b.length() < n) b.append("words of a page "); return b.substring(0, n); }

    static ArrayNode start() {
        ArrayNode h = J.createArrayNode();
        h.addObject().put("role", "system").put("content", filler(7_000));
        h.addObject().put("role", "user").put("content", filler(1_100));
        return h;
    }

    static void add(ArrayNode h, Turn t, int n) {
        ObjectNode a = h.addObject(); a.put("role", "assistant"); a.putNull("content");
        ArrayNode calls = a.putArray("tool_calls");
        for (int k = 0; k < t.args().length; k++) {
            ObjectNode c = calls.addObject(); c.put("id", "t" + n + "c" + k); c.put("type", "function");
            c.putObject("function").put("name", t.answers()[k] == PAGE ? "web_fetch" : t.answers()[k] == NOTE ? "note" : "web_search").put("arguments", "{\"q\":\"" + filler(t.args()[k]) + "\"}");
        }
        for (int k = 0; k < t.answers().length; k++) h.addObject().put("role", "tool").put("tool_call_id", "t" + n + "c" + k).put("content", filler(t.answers()[k]));
    }

    interface Rule { void trim(ArrayNode history, int nctx); }

    /** The requests a reader sends: the first, and one after each turn, each trimmed by the rule as the loop trims it before its call. */
    static List<ArrayNode> requests(List<Turn> turns, int nctx, Rule rule) {
        ArrayNode h = start();
        List<ArrayNode> out = new ArrayList<>();
        for (int k = 0; k <= turns.size(); k++) {
            if (k > 0) add(h, turns.get(k - 1), k);
            rule.trim(h, nctx);
            out.add(h.deepCopy());
        }
        return out;
    }

    /** How many requests after the first left every earlier message as the request before sent it. */
    static int unchanged(List<ArrayNode> rs) {
        int n = 0;
        for (int k = 1; k < rs.size(); k++) if (firstChange(rs.get(k - 1), rs.get(k)) == rs.get(k - 1).size()) n++;
        return n;
    }

    static int firstChange(ArrayNode before, ArrayNode now) {
        int i = 0;
        while (i < before.size() && i < now.size() && before.get(i).equals(now.get(i))) i++;
        return i;
    }

    /** The tokens a server with a prefix cache reads afresh: each request from the first message that differs from the request before. */
    static int afresh(List<ArrayNode> rs) {
        int n = 0;
        for (int k = 0; k < rs.size(); k++) {
            int from = k == 0 ? 0 : firstChange(rs.get(k - 1), rs.get(k));
            for (int i = from; i < rs.get(k).size(); i++) { JsonNode m = rs.get(k).get(i); n += Researcher.estTokens(m.path("content").asText("")) + Researcher.estTokens(m.path("tool_calls").toString()) + 8; }
        }
        return n;
    }

    static boolean cleared(JsonNode m) { return "tool".equals(m.path("role").asText()) && m.path("content").asText("").startsWith("[older observation"); }
    static boolean whole(JsonNode m) { return "tool".equals(m.path("role").asText()) && m.path("content").asText("").length() > 200 && !cleared(m); }

    /** At which request each tool answer was first cleared, by its place in the history; absent when never. */
    static Map<Integer, Integer> clearedAt(List<ArrayNode> rs) {
        Map<Integer, Integer> at = new HashMap<>();
        for (int k = 0; k < rs.size(); k++) for (int i = 0; i < rs.get(k).size(); i++) if (cleared(rs.get(k).get(i))) at.putIfAbsent(i, k);
        return at;
    }

    static final int SMALL = 32_768, LARGE = 131_072;
    static final Rule OLD_RULE = (h, n) -> oldTrim(h, n, Researcher.CLEAR_AT), NEW_RULE = Researcher::trimHistory;

    /** The loop as it was until 2026-12-02, kept here to compare with. */
    static int oldTrim(ArrayNode history, int nctx, double share) {
        int ctx = Math.max(nctx, 8000);
        int limit = (int) (ctx * share);
        int trimmed = 0;
        for (int i = 0; i < history.size(); i++) {
            int total = 0;
            for (JsonNode m : history) total += Researcher.estTokens(m.path("content").asText("")) + Researcher.estTokens(m.path("tool_calls").toString()) + 8;
            if (total <= limit) break;
            JsonNode m = history.get(i);
            if ("tool".equals(m.path("role").asText()) && m.path("content").asText("").length() > 200) {
                String call = "";
                if (i > 0) { JsonNode prev = history.get(i - 1); for (JsonNode c : prev.path("tool_calls")) if (c.path("id").asText("").equals(m.path("tool_call_id").asText("-"))) call = c.path("function").path("name").asText("") + " " + Acquisitions.compress(c.path("function").path("arguments").asText(""), 80); }
                ((ObjectNode) m).put("content", "[older observation" + (call.isEmpty() ? "" : " of " + call) + " cleared to fit the context — its facts are in your notes]");
                trimmed++;
            }
        }
        return trimmed;
    }

    // ---- the tests ----

    @Test
    void onASmallWindowMostTurnsOnlyAddToTheEnd() {
        List<ArrayNode> old = requests(reader(), SMALL, OLD_RULE), now = requests(reader(), SMALL, NEW_RULE);
        assertEquals(6, unchanged(old), "the old rule: every turn after the history filled changed it near its front");
        assertEquals(10, unchanged(now), "the new rule: of 13 turns, the clearing changes 3");
        assertTrue(afresh(now) < afresh(old) * 0.75, "read afresh: " + afresh(now) + " against " + afresh(old));
        // what the reader can still look back at: the answers of its last two turns are always whole
        for (ArrayNode r : now) {
            int answers = 0, whole = 0;
            for (int i = r.size() - 1, s = 0; i >= 0 && s < 2; i--) {
                if ("assistant".equals(r.get(i).path("role").asText())) s++;
                else if ("tool".equals(r.get(i).path("role").asText()) && (r.get(i).path("content").asText("").length() > 200 || cleared(r.get(i)))) { answers++; if (whole(r.get(i))) whole++; }
            }
            assertEquals(answers, whole, "the last two turns' answers are whole");
        }
        // cleared at most three turns before the old rule cleared it; five answers the old rule still held at the last turn are cleared
        Map<Integer, Integer> wasAt = clearedAt(old), nowAt = clearedAt(now);
        int onlyNow = 0;
        for (var e : nowAt.entrySet()) {
            if (!wasAt.containsKey(e.getKey())) { onlyNow++; continue; }
            assertTrue(wasAt.get(e.getKey()) - e.getValue() <= 3, "message " + e.getKey() + " cleared at request " + e.getValue() + ", by the old rule at " + wasAt.get(e.getKey()));
        }
        assertEquals(5, onlyNow);
        assertEquals(14, wasAt.size()); assertEquals(19, nowAt.size());
    }

    @Test
    void theLowerMarkAtTheUpperMarkIsTheOldRuleExactly() {
        Rule same = (h, n) -> Researcher.trimHistory(h, n, Researcher.CLEAR_AT, Researcher.CLEAR_AT, Researcher.KEPT_TURNS);
        for (int window : new int[]{16_384, SMALL, 65_536}) {
            List<ArrayNode> old = requests(reader(), window, OLD_RULE), now = requests(reader(), window, same);
            assertEquals(old, now, "every request as the old loop made it, at a window of " + window);
        }
        // and the setting at 55 is the same rule
        Config.provide(Map.of(Researcher.CLEAR_TO, "55"));
        assertEquals(requests(reader(), SMALL, OLD_RULE), requests(reader(), SMALL, NEW_RULE));
        // as is the recovery after a request refused as too long, which clears just under two fifths
        ArrayNode a = start(), b = start();
        for (int k = 1; k <= 8; k++) { add(a, reader().get(k - 1), k); add(b, reader().get(k - 1), k); }
        assertEquals(oldTrim(a, SMALL, 0.40), Researcher.trimHistory(b, SMALL, 0.40));
        assertEquals(a, b);
    }

    @Test
    void whatTheModelHasNotReadIsClearedOnlyToGetUnderTheMark() {
        // three turns, each one page: the oldest is cleared, and the history is then under the mark but over the lower one
        int window = 12_000;   // 55 %: 6,600 tokens; 35 %: 4,200 (a lower mark of its own here, under the default)
        ArrayNode h = start();
        for (int k = 1; k <= 3; k++) add(h, new Turn(new int[]{90}, new int[]{7_000}), k);
        int cleared = Researcher.trimHistory(h, window, Researcher.CLEAR_AT, 0.35, Researcher.KEPT_TURNS);
        assertEquals(1, cleared);
        assertTrue(cleared(h.get(3)), "the oldest page is cleared");
        assertTrue(whole(h.get(5)) && whole(h.get(7)), "the page read on the turn before and the page not read yet stay");
        assertTrue(Researcher.historyTokens(h) > (int) (window * 0.35), "still over the lower mark: for it, nothing newer is cleared");
        // over the mark with nothing older left: the turn before goes, then the latest, as the old rule had it
        ArrayNode big = start();
        for (int k = 1; k <= 2; k++) add(big, new Turn(new int[]{90}, new int[]{20_000}), k);   // 5,000 tokens each: with the older cleared, still over
        assertEquals(2, Researcher.trimHistory(big, window, Researcher.CLEAR_AT, 0.35, Researcher.KEPT_TURNS));
        assertTrue(cleared(big.get(3)) && cleared(big.get(5)));
        // a history over the lower mark and under the upper one is left as it is (about 9,100 tokens: 35 % of 20,000 is 7,000, 55 % 11,000)
        ArrayNode under = start();
        add(under, new Turn(new int[]{90}, new int[]{12_000}), 1);
        add(under, new Turn(new int[]{90}, new int[]{12_000}), 2);
        add(under, new Turn(new int[]{90}, new int[]{4_000}), 3);
        int size = Researcher.historyTokens(under);
        assertTrue(size > 7_000 && size < 11_000, String.valueOf(size));
        ArrayNode before = under.deepCopy();
        assertEquals(0, Researcher.trimHistory(under, 20_000, Researcher.CLEAR_AT, 0.35, Researcher.KEPT_TURNS));
        assertEquals(before, under);
    }

    @Test
    void aClearedAnswerIsClearedWholeAndNamesItsCall() {
        ArrayNode h = start();
        for (int k = 1; k <= 13; k++) add(h, reader().get(k - 1), k);
        ArrayNode before = h.deepCopy();
        Researcher.trimHistory(h, SMALL);
        int seen = 0, named = 0;
        for (int i = 0; i < h.size(); i++) {
            JsonNode m = h.get(i);
            if (!cleared(m)) { assertEquals(before.get(i), m, "a message not cleared is as it was"); continue; }
            seen++;
            // the stub the old rule wrote: the call named when the message before the answer holds it (the first answer of a turn; the
            // others' stubs name none, as they did)
            JsonNode call = null;
            for (JsonNode c : h.get(i - 1).path("tool_calls")) if (c.path("id").asText().equals(m.path("tool_call_id").asText())) call = c;
            String stub = "[older observation" + (call == null ? "" : " of " + call.path("function").path("name").asText() + " " + Acquisitions.compress(call.path("function").path("arguments").asText(""), 80)) + " cleared to fit the context — its facts are in your notes]";
            assertEquals(stub, m.path("content").asText(), "the stub the old rule wrote");
            if (call != null) named++;
        }
        assertTrue(seen > 0 && named > 0, seen + " cleared, " + named + " naming their call");
    }

    @Test
    void onALargeWindowTheReaderIsNeverCleared() {
        for (Rule rule : List.of(OLD_RULE, NEW_RULE)) {
            List<ArrayNode> rs = requests(reader(), LARGE, rule);
            assertTrue(clearedAt(rs).isEmpty());
            assertEquals(13, unchanged(rs));
        }
        assertEquals(requests(reader(), LARGE, OLD_RULE), requests(reader(), LARGE, NEW_RULE));
    }

    @Test
    void theSettingItsDefaultTheOldRuleAndOutOfRange() {
        assertEquals(0.40, Researcher.clearTo(), 1e-9, "unset: 40 % of the window");
        for (String[] v : new String[][]{{"55", "0.55"}, {"35", "0.35"}, {"80", "0.55"}, {"3", "0.10"}, {"-5", "0.10"}, {"a third", "0.40"}}) {
            Config.provide(Map.of(Researcher.CLEAR_TO, v[0]));
            assertEquals(Double.parseDouble(v[1]), Researcher.clearTo(), 1e-9, v[0]);
        }
        assertTrue(Settings.known().stream().anyMatch(s -> s.key().equals(Researcher.CLEAR_TO) && s.kind() == Settings.Kind.number && s.example().equals("40")), "listed with the settings");
    }
}
