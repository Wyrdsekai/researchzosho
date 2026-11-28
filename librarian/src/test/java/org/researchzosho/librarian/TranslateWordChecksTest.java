package org.researchzosho.librarian;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * The two checks that tell a sentence's first word from a name ({@link Translate#lowercaseElsewhere}, {@link Translate#onlyAtSentenceStarts})
 * look for the word itself and read the text before each occurrence from its end, instead of compiling a pattern for the word on every call
 * and matching the whole text before each occurrence. Each answer here is the one the patterns gave.
 */
class TranslateWordChecksTest {

    @Test
    void aWordOpensASentenceALineOrAHeading() {
        String[][] opens = {
                {"Wren went home.", "the text's start"}, {"It rained. Wren went home.", "after a full stop and a space"}, {"It rained.Wren went.", "after a full stop alone"},
                {"Stop! Wren went.", "after !"}, {"Why? Wren went.", "after ?"}, {"And then… Wren went.", "after an ellipsis"}, {"雨。Wren went.", "after 。"},
                {"It rained\nWren went.", "at a line's start"}, {"It rained\n   Wren went.", "at a line's start after spaces"},
                {"Notes\n## Wren\nmore", "in a heading"}, {"Notes\n  ##\tWren", "in a heading after spaces"}, {"Notes#\nWren", "after a line that ended with #"},
                {"He said “Wren went.”", "after an opening quote"}, {"He said „ Wren", "after a low opening quote and a space"}, {"(Wren went)", "after a bracket"},
                {"[ Wren ]", "after a square bracket and a space"}, {"He said \"Wren\"", "after a straight quote"},
        };
        for (String[] c : opens) assertEquals(true, Translate.onlyAtSentenceStarts(c[0], "Wren"), c[1]);
        String[][] inside = {
                {"Then Wren went.", "after a word"}, {"Notes # Wren", "after # with no line before it"}, {"Notes\r# Wren", "after # on a line that a lone carriage return began"},
                {"It rained, Wren went.", "after a comma"}, {"It rained. Wren went, and Wren came.", "once inside a sentence"}, {"It rained.  Wren", "after a no-break space"},
        };
        for (String[] c : inside) assertEquals(false, Translate.onlyAtSentenceStarts(c[0], "Wren"), c[1]);
        assertEquals(false, Translate.onlyAtSentenceStarts("Nothing here.", "Wren"), "a word that is not there");
    }

    @Test
    void aWordStandsAloneOrNotAtAll() {
        assertEquals(true, Translate.onlyAtSentenceStarts("Then Wrenfield. Wren went.", "Wren"), "inside another word it is no occurrence");
        assertEquals(true, Translate.onlyAtSentenceStarts(". Wren-Wren-Wren", "Wren-Wren"), "an occurrence is looked for after the one before it ends");
        assertEquals(true, Translate.lowercaseElsewhere("Alder grew. An alder fell.", "Alder"));
        assertEquals(false, Translate.lowercaseElsewhere("Alder grew. An Aldermoor stood.", "Alder"));
        assertEquals(false, Translate.lowercaseElsewhere("Alder grew. Old xalder.", "Alder"), "a letter just before");
        assertEquals(false, Translate.lowercaseElsewhere("Alder grew. Old alderé.", "Alder"), "a letter just after");
        assertEquals(false, Translate.lowercaseElsewhere("Alder grew. Old alder𠀀.", "Alder"), "a letter outside the first plane just after");
        assertEquals(true, Translate.lowercaseElsewhere("Alder grew. Old 𠀀alder.", "Alder"), "half of a letter outside the first plane just before is no letter, as the pattern read it");
        assertEquals(true, Translate.lowercaseElsewhere("İz said. i̇z said.", "İz"), "a lower case two characters long");
        assertEquals(false, Translate.lowercaseElsewhere("alder grew.", "alder"), "a word already in lower case");
        assertEquals(true, Translate.onlyAtSentenceStarts("𝐀bc went. 𝐀bc came.", "𝐀bc"), "a word with a letter outside the first plane");
        assertEquals(false, Translate.onlyAtSentenceStarts("Then 𝐀bc went.", "𝐀bc"));
    }
}
