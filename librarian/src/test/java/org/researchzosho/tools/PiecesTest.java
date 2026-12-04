package org.researchzosho.tools;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.function.Predicate;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The pieces a text is matched by when its words are not set apart by spaces: two characters of Han, kana or Hangul, three letters of
 * Thai with their marks, a number with its grouping commas taken out, a word of a spaced script folded; what cuts no word; and what a
 * stretch is worth in words.
 */
class PiecesTest {

    static List<String> texts(String s) { return Pieces.of(Pieces.flat(s)).stream().map(Pieces.Piece::text).toList(); }

    @Test
    void anUnspacedStretchIsCutInPairsANumberIsOnePieceAndASpacedWordIsFolded() {
        assertEquals(List.of("明石", "石海", "海峡"), texts("明石海峡"));
        assertEquals(List.of("1991", "メー", "ート", "トル"), texts("1,991メートル"), "a number keeps its separators as one piece; katakana with its long-vowel mark");
        List<Pieces.Piece> date = Pieces.of(Pieces.flat("1998年に開通した"));
        assertEquals(List.of("1998", "年に", "に開", "開通", "通し", "した"), date.stream().map(Pieces.Piece::text).toList());
        assertEquals(List.of(true, true, true, true, true, false), date.stream().map(Pieces.Piece::content).toList(), "kana alone says nothing");
        assertEquals(Pieces.Kind.NUMBER, date.get(0).kind());
        assertEquals(List.of("대교", "교는"), texts("대교는"));
        assertEquals(List.of("ช่อง", "องแ", "งแค", "แคบ"), texts("ช่องแคบ"), "Thai in threes, a tone mark with its letter");
        assertEquals(List.of("zurich", "bridge"), texts("Zürich Bridge"));
        assertEquals(List.of("jr", "123"), texts("ＪＲ１２３"), "full-width letters and digits as their plain forms");
        assertEquals(List.of("мост", "открыт"), texts("Мост открыт"));
        assertEquals(List.of("3.5", "km"), texts("3.5 km"));
    }

    @Test
    void aCutPartsNoWordOfASpacedScriptAndAnyPlaceOfAnUnspacedOne() {
        String t = " ab cd 東京ab ";
        assertFalse(Pieces.cut(t, 2), "inside a word");
        assertTrue(Pieces.cut(t, 3));
        assertTrue(Pieces.cut(t, 8), "inside a stretch of Han");
        assertTrue(Pieces.cut(t, 9), "between Han and a word");
        assertFalse(Pieces.cut(t, 10), "inside the word after it");
        assertFalse(Pieces.cut(" ช่อง ", 2), "between a letter and its tone mark");
    }

    @Test
    void whatAStretchIsWorthInWords() {
        Predicate<String> says = w -> w.codePointCount(0, w.length()) >= 4;
        assertArrayEquals(new int[]{13, 9}, Pieces.worth(Pieces.flat("白鷺海峡大橋は2003年7月12日に開通した"), says));
        assertArrayEquals(new int[]{11, 10}, Pieces.worth(Pieces.flat("백로해협대교는 2003년 7월 12일에 개통되었다"), says));
        assertArrayEquals(new int[]{5, 5}, Pieces.worth(Pieces.flat("สะพานช่องแคบนกกระสา"), says));
        assertArrayEquals(new int[]{3, 2}, Pieces.worth(Pieces.flat("the central span"), says));
        assertArrayEquals(new int[]{2, 0}, Pieces.worth(Pieces.flat("した。には"), says));
    }

    @Test
    void theFoldedTextMapsEachPlaceToTheSources() {
        Pieces.Norm n = Pieces.Norm.of("1,991 m");
        assertEquals(" 1991 m ", n.text());
        assertEquals(0, n.source(1));
        assertEquals(2, n.source(2), "the comma is taken out, the next digit maps to its own place");
        assertTrue(Pieces.anyUnspaced("Tokyo 東京"));
        assertFalse(Pieces.anyUnspaced("Мост открыт"));
        assertTrue(Pieces.plainLetters("The bridge, 1,991 m long — opened 1998."));
        assertFalse(Pieces.plainLetters("Мост"));
    }
}
