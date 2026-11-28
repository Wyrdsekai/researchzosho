package org.researchzosho.librarian;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * The normalised form every name is matched on ({@link Vocabulary#norm}): NFKC, lower case, whitespace collapsed, punctuation and
 * whitespace at the edges dropped, '_' read as '-'. Its two patterns are compiled once instead of on every call; each answer here is the one
 * the method gave when it compiled them on every call.
 */
class VocabularyNormTest {

    @Test
    void namesNormaliseAsTheyAlwaysHave() {
        String[][] cases = {
                {"  Ｗｒｅｎ　Ａｌｄｅｒ  ", "wren alder"},   // full-width letters and an ideographic space
                {"ﬁnch", "finch"},                                   // a ligature
                {"Alder\t\n  Wren", "alder wren"},                        // a run of mixed whitespace inside
                {"--Alder, Wren!!", "alder, wren"},                       // punctuation at the edges goes, inside it stays
                {". \t Alder \t .", "alder"},                             // punctuation and whitespace mixed at both edges
                {"_alder_wren_", "alder-wren"},                           // '_' at an edge is punctuation; inside it is '-'
                {"A_B-C", "a-b-c"},
                {"Alder - Wren", "alder - wren"},
                {"Wren Alder", "wren alder"},                        // a no-break space becomes a space
                {"Alder…", "alder"},                                 // an ellipsis becomes three dots, which are punctuation
                {"Ａｌｄｅｒ．", "alder"},       // a full-width full stop
                {"«Wren»", "«wren»"},                 // only ASCII punctuation counts as punctuation
                {"\u000BAlder\u001C", "alder"},
                {"Alder\u0085", "alder\u0085"},                           // NEL is not whitespace here
                {"​Wren", "​wren"},                             // nor is a zero-width space
                {"İ", "i̇"},                                    // lower case in the root locale
                {"ΣΟΦΙΑΣ", "σοφιας"},   // a final sigma
                {"O'Wren", "o'wren"}, {"x.y", "x.y"}, {"Ⅻ", "xii"},
                {"", ""}, {"   ", ""}, {"...", ""}, {"--", ""},
        };
        for (String[] c : cases) assertEquals(c[1], Vocabulary.norm(c[0]), "norm of " + c[0]);
        assertEquals("", Vocabulary.norm(null));
    }

    /** The patterns are shared by every thread that normalises a name (a daemon builds graphs on several at once): each call matches on its own. */
    @Test
    void threadsNormaliseAtOnce() throws Exception {
        String[][] pairs = {{"  Alder   Wren. ", "alder wren"}, {"(WREN\tFINCH)", "wren finch"}, {"_rowan_wren_", "rowan-wren"}, {"Hazel", "hazel"}};
        List<Callable<Integer>> work = new ArrayList<>();
        for (int t = 0; t < 4; t++) {
            int start = t;
            work.add(() -> {
                int wrong = 0;
                for (int i = 0; i < 20_000; i++) { String[] p = pairs[(start + i) % pairs.length]; if (!p[1].equals(Vocabulary.norm(p[0]))) wrong++; }
                return wrong;
            });
        }
        ExecutorService pool = Executors.newFixedThreadPool(4);
        try {
            int wrong = 0;
            for (Future<Integer> f : pool.invokeAll(work)) wrong += f.get();
            assertEquals(0, wrong, "answers that came out wrong when four threads normalised at once");
        } finally { pool.shutdownNow(); }
    }
}
