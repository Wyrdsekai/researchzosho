package org.researchzosho.librarian;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.researchzosho.tools.Pieces;

import java.lang.reflect.Method;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.IntFunction;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The passage pickers and the passage rules in languages that do not space their words (Japanese, Chinese, Thai), in Korean, whose words
 * carry their endings, and in Russian and French (2026-12-03). A Japanese sentence was one "word" to them, found nowhere on its page: every
 * picker gave the page's head, no statement could be shown in its page's words, and a Japanese quick answer came back empty. Pages of the
 * test's own making, of a made-up bridge, each long, the fact asked for far from its head; stand-in judges; no model, no network.
 */
class UnspacedPassagesTest {

    /** A long page: its lead, {@code fill} paragraphs of other things, then {@code facts}, then a closing paragraph. */
    static String page(String lead, IntFunction<String> filler, int fill, String facts, String closing) {
        StringBuilder b = new StringBuilder(lead).append("\n\n");
        for (int i = 1; i <= fill; i++) b.append(filler.apply(i)).append("\n\n");
        return b.append(facts).append("\n\n").append(closing).toString();
    }

    static final String JA = page("白鷺海峡大橋（しらさぎかいきょうおおはし）は、架空の県にある白鷺海峡を渡る吊橋である。橋の両端には展望台があり、晴れた日には遠くの島々が見える。",
            i -> "第" + i + "区間の調査では、海底の地質と潮流の速さが記録された。潮流は最大で毎秒" + (3 + i % 4) + "メートルに達し、冬の朝には霧が出ることもある。調査船は" + (10 + i) + "回にわたって測深を行った。",
            60, "白鷺海峡大橋は2003年7月12日に開通した。全長は3,560メートル、中央支間長は1,870メートルである。",
            "開通後、島の漁港から本土の市場へ魚が朝のうちに届くようになった。");

    static final String ZH = page("白鹭海峡大桥是一座横跨白鹭海峡的悬索桥，连接西港与中岛。桥的两端设有观景台，晴天时可以远眺群岛。",
            i -> "第" + i + "段的勘测记录了海底地质和潮流速度。潮流最快可达每秒" + (3 + i % 4) + "米，冬季清晨常有雾。勘测船共进行了" + (10 + i) + "次测深。",
            100, "白鹭海峡大桥于2003年7月12日正式通车。大桥全长3,560米，主跨长1,870米。",
            "通车以后，岛上渔港的鲜鱼可以在早上运到本岛的市场。");

    static final String KO = page("백로해협대교는 서항과 중도를 잇는 현수교로, 백로해협을 가로지른다. 다리 양쪽 끝에는 전망대가 있어 맑은 날에는 먼 섬들이 보인다.",
            i -> "제" + i + "구간 조사에서는 해저 지질과 조류의 속도를 기록하였다. 조류는 초속 " + (3 + i % 4) + "미터에 이르며, 겨울 아침에는 안개가 끼기도 한다. 조사선은 " + (10 + i) + "차례 수심을 측정하였다.",
            60, "백로해협대교는 2003년 7월 12일에 개통되었다. 중앙 경간의 길이는 1,870미터이다.",
            "개통 이후 섬의 어항에서 잡은 생선이 아침 안에 본토 시장에 도착하게 되었다.");

    static final String TH = page("สะพานช่องแคบนกกระสาเป็นสะพานแขวนที่ข้ามช่องแคบนกกระสา ระหว่างท่าเรือฝั่งตะวันตกกับเกาะกลาง ปลายสะพานทั้งสองข้างมีจุดชมวิว",
            i -> "การสำรวจช่วงที่ " + i + " บันทึกสภาพพื้นทะเลและความเร็วของกระแสน้ำ กระแสน้ำแรงที่สุด " + (3 + i % 4) + " เมตรต่อวินาที และมีหมอกในตอนเช้าของฤดูหนาว เรือสำรวจวัดความลึก " + (10 + i) + " ครั้ง",
            45, "สะพานช่องแคบนกกระสาเปิดใช้งานเมื่อวันที่ 12 กรกฎาคม 2003 ช่วงกลางของสะพานยาว 1,870 เมตร",
            "หลังเปิดใช้งาน ปลาจากท่าเรือบนเกาะส่งถึงตลาดบนฝั่งได้ภายในเช้าวันเดียวกัน");

    static final String RU = page("Мост через пролив Цапли — висячий мост, соединяющий Западный порт со Средним островом. На обоих концах моста устроены смотровые площадки.",
            i -> "Участок " + i + " обследования описывает морское дно, якорные основания и скорость течения. Течение достигает " + (3 + i % 4)
                    + " метров в секунду, а зимой по утрам бывает туман. Судно провело " + (10 + i) + " промеров глубины.",
            30, "Мост был открыт для движения 12 июля 2003 года. Длина центрального пролёта составляет 1870 метров.",
            "После открытия рыба из островного порта стала попадать на рынки материка в то же утро.");

    static final String FR = page("Le pont du détroit des Hérons est un pont suspendu qui relie le port de l'Ouest à l'île du Milieu. Des belvédères se trouvent à ses deux extrémités.",
            i -> "La section " + i + " de l'étude décrit le fond marin, les ancrages et la vitesse du courant. Le courant atteint " + (3 + i % 4)
                    + " mètres par seconde, et le brouillard couvre le détroit certains matins d'hiver. Le navire a effectué " + (10 + i) + " sondages.",
            30, "Le pont a été ouvert à la circulation le 12 juillet 2003. Sa travée centrale mesure 1 870 mètres.",
            "Depuis l'ouverture, le poisson du port de l'île arrive sur les marchés du continent dans la matinée.");

    // ---- the pickers ----

    @Test
    void thePickersExcerptHoldsTheFactAskedForFarFromTheHeadInEveryLanguage() {
        record Case(String name, String page, String question, String fact) { }
        for (Case c : List.of(
                new Case("Japanese", JA, "白鷺海峡大橋はいつ開通しましたか。中央支間長は何メートルですか。", "2003年7月12日に開通した"),
                new Case("Chinese", ZH, "白鹭海峡大桥是什么时候通车的？主跨有多长？", "2003年7月12日正式通车"),
                new Case("Korean", KO, "백로해협대교는 언제 개통되었습니까?", "2003년 7월 12일에 개통되었다"),
                new Case("Thai", TH, "สะพานช่องแคบนกกระสาเปิดใช้งานเมื่อใด", "เปิดใช้งานเมื่อวันที่ 12 กรกฎาคม 2003"),
                new Case("Russian", RU, "Когда открыли мост через пролив Цапли?", "открыт для движения 12 июля 2003 года"),
                new Case("French", FR, "Quand le pont du détroit des Hérons a-t-il été ouvert ?", "ouvert à la circulation le 12 juillet 2003"))) {
            assertTrue(c.page().length() > 4000 && c.page().indexOf(c.fact()) > 3000, c.name() + ": the fact stands far from the head of a long page");
            String ex = CiteCheck.excerpt(c.page(), c.question(), 3000);
            assertTrue(ex.contains(c.fact()), c.name() + ": the excerpt holds the fact: " + ex.length() + " chars");
            assertTrue(ex.length() < c.page().length() && ex.length() <= 3000 + 900 + 3, c.name() + ": an excerpt, not the page");
            assertTrue(ex.startsWith(c.page().substring(0, 800)), c.name() + ": the page's head first, as always");
            // the windows of the pieces never spend the budget on the head again; a sentence in Latin letters (French) is read as always
            if (Pieces.otherScript(c.question())) assertEquals(-1, ex.indexOf(c.page().substring(0, 120), 1), c.name() + ": the head once");
        }
    }

    @Test
    void aPieceThatStandsAllOverThePageCountsForLessThanARareOne() {
        // a question whose common pieces fill every paragraph of a survey, and whose rare ones stand in one sentence far down the page
        StringBuilder b = new StringBuilder("白鷺海峡大橋は架空の県にある吊橋である。\n\n");
        for (int i = 0; i < 200; i++) b.append("調査船は潮流と水温を測り、観測所に報告した。第").append(i + 1).append("回の航海であった。\n\n");
        for (int i = 0; i < 50; i++) b.append("港の倉庫には古い漁具と木箱が積まれていた。\n\n");   // far enough that no window holds both
        b.append("塗装は2010年に灰色から朱色へ変わった。\n\n");
        for (int i = 0; i < 10; i++) b.append("港の倉庫には古い漁具と木箱が積まれていた。\n\n");
        String page = b.toString();
        String ex = CiteCheck.excerpt(page, "潮流と水温の報告と、朱色へ", 2000);
        assertTrue(ex.contains("灰色から朱色へ変わった"), "the window of the rare pieces comes before the windows of the common ones: " + ex);
    }

    @Test
    void aWindowThatEndsInASentenceOfItsPiecesTakesTheWholeSentence() {
        // the common pieces stand close before the rare ones: the best window starts at the last of them and ends inside the fact's sentence
        StringBuilder b = new StringBuilder("白鷺海峡大橋は架空の県にある吊橋である。\n\n");
        for (int i = 0; i < 200; i++) b.append("調査船は潮流と水温を測り、観測所に報告した。第").append(i + 1).append("回の航海であった。\n\n");
        for (int i = 0; i < 10; i++) b.append("港の倉庫には古い漁具と木箱が積まれていた。\n\n");
        b.append("塗装は2010年に灰色から朱色へ変わった。\n\n");
        for (int i = 0; i < 10; i++) b.append("港の倉庫には古い漁具と木箱が積まれていた。\n\n");
        String ex = CiteCheck.excerpt(b.toString(), "潮流と水温の報告と、朱色へ", 2000);
        assertTrue(ex.contains("塗装は2010年に灰色から朱色へ変わった。"), "the fact's sentence whole: " + ex.substring(Math.max(0, ex.length() - 200)));
    }

    @Test
    void theReadersFetchWindowForAJapaneseAndARussianFocusHoldsTheFact() throws Exception {
        Method web = Class.forName("org.researchzosho.tools.WebFetchTool").getDeclaredMethod("excerpt", String.class, String.class);
        web.setAccessible(true);
        String ja = JA + "\n\n" + JA, ru = RU + "\n\n" + RU + "\n\n" + RU;   // longer than what a fetch shows whole
        String jaShown = (String) web.invoke(null, ja, "白鷺海峡大橋 開通 中央支間長");
        assertTrue(jaShown.contains("2003年7月12日に開通した") && jaShown.contains("中央支間長は1,870メートル"), jaShown.substring(Math.max(0, jaShown.length() - 400)));
        assertTrue(jaShown.contains("[excerpted:"), "the passages matching the focus, not the head cut off");
        String ruShown = (String) web.invoke(null, ru, "открытие моста через пролив Цапли");
        assertTrue(ruShown.contains("Мост был открыт для движения 12 июля 2003 года"), ruShown.substring(Math.max(0, ruShown.length() - 400)));
        // an accented word is one word, its accent aside
        String fr = FR + "\n\n" + FR + "\n\n" + FR;
        String frShown = (String) web.invoke(null, fr, "ouverture du pont, travée centrale");
        assertTrue(frShown.contains("Sa travée centrale mesure 1 870 mètres."), frShown.substring(Math.max(0, frShown.length() - 400)));
    }

    @Test
    void theFetchCountsAPieceInEveryParagraphForLessThanARareOne() throws Exception {
        Method web = Class.forName("org.researchzosho.tools.WebFetchTool").getDeclaredMethod("excerpt", String.class, String.class);
        web.setAccessible(true);
        StringBuilder b = new StringBuilder("白鷺海峡大橋は架空の県にある吊橋である。橋の両端には展望台があり、晴れた日には遠くの島々が見える。\n\n");
        for (int i = 1; i <= 40; i++) b.append("第").append(i).append("回の調査では、潮流の速さと水温と塩分の濃さを海峡の三つの地点で測り、その結果を観測所の記録簿に書き写して、翌朝の会議で報告した。\n\n");
        b.append("塗装は2010年に灰色から朱色へ塗り替えられた。\n\n");
        String shown = (String) web.invoke(null, b.toString(), "潮流 水温 朱色 塗装");
        assertTrue(shown.contains("灰色から朱色へ塗り替えられた"), "the paragraph of the rare pieces is shown before the budget is spent on the others");
    }

    // ---- the passage rules ----

    /** A judge that says yes, and copies {@code copy} when it is asked for the passage. */
    static final class Judge implements Researcher.Drive {
        final AtomicInteger calls = new AtomicInteger();
        final String copy;
        Judge(String copy) { this.copy = copy; }
        @Override public String classify(ArrayNode messages, int maxTokens) {
            calls.incrementAndGet();
            return messages.get(0).path("content").asText().contains("\"quote\"") ? "{\"quote\": \"" + copy + "\"}" : "{\"verdict\": \"supported\"}";
        }
        @Override public ObjectNode chat(ArrayNode m, ArrayNode t, int x, String c) { throw new UnsupportedOperationException(); }
        @Override public int contextWindow() { return 32768; }
    }

    static ClaimCheck.Verdict check(String page, String claim, String copy) {
        return ClaimCheck.check(claim, List.of(new ClaimCheck.Source(1, "https://encyclopedia.example/bridge", "bridge", page)), new Judge(copy), () -> true);
    }

    @Test
    void aJapaneseStatementItsPageSaysGetsItsPassageAndOneItDoesNotSayOrThatSharesTheTopicGetsNone() {
        // the model's copy word for word: given as it is
        ClaimCheck.Verdict v = check(JA, "白鷺海峡大橋は2003年7月12日に開通した。", "白鷺海峡大橋は2003年7月12日に開通した");
        assertEquals(ClaimCheck.SUPPORTED, v.check());
        assertEquals("白鷺海峡大橋は2003年7月12日に開通した", v.quote());
        // no copy: the page's own sentence, found by the program, word for word in the page
        assertEquals("白鷺海峡大橋は2003年7月12日に開通した。", CiteCheck.pageOwn(JA, null, "白鷺海峡大橋は2003年7月12日に開通した"));
        assertEquals("白鷺海峡大橋は2003年7月12日に開通した。", CiteCheck.pageOwn(JA, "none", "白鷺海峡大橋の開通は2003年7月12日である"), "in other words, with the date and the bridge");
        String span = CiteCheck.pageOwn(JA, null, "中央支間長は1,870メートルである");
        assertTrue(JA.contains(span) && span.contains("1,870メートル"), span);
        // a copy that leaves out a mark: the page's sentence
        assertEquals("全長は3,560メートル、中央支間長は1,870メートルである。", CiteCheck.pageOwn(JA, "全長は3,560メートル中央支間長は1,870メートルである", "全長は3,560メートル"));
        // what the page does not say: no passage, and the model's yes is not shown
        assertEquals("", CiteCheck.pageOwn(JA, null, "白鷺海峡大橋は1999年3月1日に開通した"));
        ClaimCheck.Verdict wrong = check(JA, "白鷺海峡大橋は1999年3月1日に開通した。", "none");
        assertEquals("", wrong.quote());
        // a statement that shares only the topic: none
        assertEquals("", CiteCheck.pageOwn(JA, null, "白鷺海峡大橋は架空の県にある有名な観光地である"));
        assertEquals("", CiteCheck.pageOwn(JA, null, "白鷺海峡大橋は世界で最も美しい吊橋の一つとして知られている"));
        // a copy that is not in the page: not given
        assertFalse(CiteCheck.wordForWord("白鷺海峡大橋は2004年に開通した", JA));
        assertTrue(CiteCheck.wordForWord("中央支間長は1,870メートル", JA));
        assertFalse(CiteCheck.wordForWord("開通した", JA), "a stretch worth fewer than three words is not a passage");
    }

    @Test
    void aChineseAKoreanAndAThaiStatementItsPageSaysGetItsPassage() {
        assertEquals("白鹭海峡大桥于2003年7月12日正式通车。", CiteCheck.pageOwn(ZH, null, "白鹭海峡大桥于2003年7月12日正式通车"));
        assertEquals("", CiteCheck.pageOwn(ZH, null, "白鹭海峡大桥是世界上最美的悬索桥之一"), "the topic only");
        assertEquals("백로해협대교는 2003년 7월 12일에 개통되었다.", CiteCheck.pageOwn(KO, null, "백로해협대교는 2003년 7월 12일에 개통되었다"));
        // Korean: another ending on the bridge's name, the rest as the page has it
        assertEquals("백로해협대교는 2003년 7월 12일에 개통되었다.", CiteCheck.pageOwn(KO, null, "백로해협대교가 2003년 7월 12일에 개통되었다"));
        assertEquals("", CiteCheck.pageOwn(KO, null, "백로해협대교는 세계에서 가장 아름다운 다리이다"), "the topic only");
        String th = CiteCheck.pageOwn(TH, null, "สะพานช่องแคบนกกระสาเปิดใช้งานเมื่อวันที่ 12 กรกฎาคม 2003");
        assertTrue(th.contains("เปิดใช้งานเมื่อวันที่ 12 กรกฎาคม 2003") && TH.contains(th), th);
        assertEquals("", CiteCheck.pageOwn(TH, null, "สะพานช่องแคบนกกระสาได้รับรางวัลการออกแบบระดับนานาชาติในปี 2010 จากสมาคมวิศวกร"), "the topic only");
    }

    @Test
    void theMechanicalPassAndTheOverruleCountAJapaneseClauseInWordsWorth() {
        // verbatim numeric sentence on the page settles it; paraphrased or wrong figure goes to the judge
        assertEquals("supported", CiteCheck.mechanical("全長は3,560メートル、中央支間長は1,870メートルである", JA));
        assertEquals("", CiteCheck.mechanical("白鷺海峡大橋の中央支間長は1,870メートルである", JA));
        assertEquals("", CiteCheck.mechanical("白鷺海峡大橋の中央支間長は1,990メートルである", JA));
        // no number: a stretch worth eight words, as it stands in the page
        assertTrue(CiteCheck.overlapInSource("橋の両端には展望台があり、晴れた日には遠くの島々が見える", JA, 8));
        assertFalse(CiteCheck.overlapInSource("橋の両端には売店があり、雨の日には誰もいない", JA, 8));
        assertEquals("supported", CiteCheck.mechanical("橋の両端には展望台があり、晴れた日には遠くの島々が見える", JA));
        int[] worth = CiteCheck.worth("白鷺海峡大橋は2003年7月12日に開通した");
        assertTrue(worth[0] >= 10 && worth[1] >= 7, worth[0] + " words, " + worth[1] + " saying something");
        assertEquals(2, CiteCheck.worth("した。には")[0]);
        assertEquals(0, CiteCheck.worth("した。には")[1], "kana alone says nothing");
    }

    // ---- statements, markers, the writer's lines ----

    @Test
    void japaneseSentencesSplitAtTheirFullStopsWithTheirMarksAndFullWidthBracketsAreCitations() {
        List<String> s = CiteCheck.sentences("白鷺海峡大橋は2003年に開通した[1]。中央支間長は1,870メートルである。[2]全長は3,560メートル（「日本一」とも呼ばれる。）である［1］。");
        assertEquals(List.of("白鷺海峡大橋は2003年に開通した[1]。", "中央支間長は1,870メートルである。[2]", "全長は3,560メートル（「日本一」とも呼ばれる。）である［1］。"), s);
        List<CiteCheck.Ref> refs = List.of(new CiteCheck.Ref(1, "https://a.example/bridge", ""), new CiteCheck.Ref(2, "https://b.example/bridge", ""));
        CiteCheck.Split sp = CiteCheck.split(s.get(2), refs);
        assertTrue(sp.mapped());
        assertEquals(1, sp.clauses().size());
        assertEquals(1, sp.clauses().get(0).refs().get(0).n(), "［1］ cites source 1");
        assertEquals("全長は3,560メートル（「日本一」とも呼ばれる。）である。", CiteCheck.withoutCitations(s.get(2), refs));
        CiteCheck.Split full = CiteCheck.split("中央支間長は1,870メートルである【１】【２】。", refs);
        assertEquals(2, full.clauses().get(0).refs().size(), "full-width digits in full-width brackets, stacked: both sources");
        assertEquals(s.get(2).length(), sp.clauses().get(0).markAt(), "the mark goes after the full stop, as an English one does");
        CiteCheck.Split paren = CiteCheck.split("中央支間長は1,870メートルである（https://a.example/bridge）。", refs);
        assertEquals(1, paren.clauses().get(0).refs().get(0).n(), "a full-width parenthetical with an address");
        assertEquals(List.of("中央支間長は1,870メートルである[2]。"), CiteCheck.statements("## 答え\n\n中央支間長は1,870メートルである[2]。\n\n## Sources\n\n[2] https://b.example/bridge"));
    }

    @Test
    void theWritersJapaneseLinesAreStatementsAndADraftsJapaneseSentencesAreRead() {
        QuickAnswer.Written w = QuickAnswer.parse("白鷺海峡大橋は2003年7月12日に開通した[1]。\n中央支間長は1,870メートルである［1］［2］。\n全長は3,560メートルである［１、２］。\n情報源：\nOpen: 建設費は書かれていない [1]", 2);
        assertEquals(3, w.statements().size(), String.valueOf(w));
        assertEquals(List.of(1, 2), w.statements().get(2).sources(), "full-width digits and a full-width comma");
        assertEquals("白鷺海峡大橋は2003年7月12日に開通した。", w.statements().get(0).claim());
        assertEquals(List.of(1), w.statements().get(0).sources());
        assertEquals(List.of(1, 2), w.statements().get(1).sources());
        assertEquals(1, w.open().size());
        assertEquals(List.of("白鷺海峡大橋 開通日", "白鷺海峡大橋の開通日"), QuickAnswer.proposals("白鷺海峡大橋 開通日\n白鷺海峡大橋の開通日\n橋", "白鷺海峡大橋はいつ開通しましたか"));
        Verify.Draft d = Verify.read("白鷺海峡大橋は2003年7月12日に開通した[1]。中央支間長は1,870メートルである[1]。\n短い。\n\n[1] https://a.example/bridge", null);
        assertEquals(2, d.statements().size(), String.valueOf(d));
        assertEquals(List.of(1), d.statements().get(1).sources());
        // a numbered line with an address that is a long statement, not a source: worth more than 25 words
        Verify.Draft numbered = Verify.read("1. 白鷺海峡大橋は架空の県にある白鷺海峡を渡る吊橋であり、2003年7月12日に開通し、全長は3,560メートル、中央支間長は1,870メートルで、両端には展望台がある https://a.example/bridge\n", null);
        assertEquals(1, numbered.statements().size(), String.valueOf(numbered));
    }

    @Test
    void aJapaneseClaimWithItsNumbersOnThePageStandsAndAnAttributedOneIsChecked() {
        assertNull(ClaimCheck.unbacked("中央支間長は1,870メートルである。", List.of(new ClaimCheck.Source(1, "https://a.example/bridge", "bridge", JA))));
        ClaimCheck.Verdict v = check(JA, "中央支間長は1,870メートルである。", "中央支間長は1,870メートルである");
        assertEquals(ClaimCheck.SUPPORTED, v.check());
        assertEquals("中央支間長は1,870メートルである", v.quote());
        List<CiteCheck.Ref> refs = List.of(new CiteCheck.Ref(1, "https://a.example/bridge", ""));
        assertEquals("白鷺海峡大橋は2003年に開通した", CiteCheck.said("According to the museum (a.example), 白鷺海峡大橋は2003年に開通した", refs), "what follows the attribution is worth more than four words");
    }

    @Test
    void aJudgesNoStandsWhenTheCopyItGaveSharesOnlyTheBridgesNameWithThePage() {
        Researcher.Drive no = new Researcher.Drive() {
            @Override public String classify(ArrayNode messages, int maxTokens) {
                return messages.get(0).path("content").asText().contains("\"quote\"") ? "{\"quote\": \"白鷺海峡大橋の開通は昨年の春だった\"}" : "{\"verdict\": \"unsupported\"}";
            }
            @Override public ObjectNode chat(ArrayNode m, ArrayNode t, int x, String c) { throw new UnsupportedOperationException(); }
            @Override public int contextWindow() { return 32768; }
        };
        ClaimCheck.Verdict v = ClaimCheck.check("白鷺海峡大橋は昨年の春に開通した", List.of(new ClaimCheck.Source(1, "https://a.example/bridge", "bridge", JA)), no, () -> true);
        assertEquals(ClaimCheck.UNSUPPORTED, v.check(), "a copy whose only run on the page is the name, worth three words, overrules nothing: " + v);
    }

    // ---- across languages, as before ----

    @Test
    void anEnglishStatementAgainstAJapanesePageAndTheOtherWayRoundFindNothingAsBefore() {
        assertEquals("", CiteCheck.pageOwn(JA, null, "The Shirasagi Strait Bridge opened on 12 July 2003"));
        assertEquals("", CiteCheck.pageOwn(PassagesEnglishPinTest.BRIDGE, null, "白鷺海峡大橋は2003年7月12日に開通した"));
        assertTrue(Pieces.plainLetters("The bridge opened on 12 July 2003 [1]."));
        assertFalse(Pieces.plainLetters("Zürich"));
    }
}
