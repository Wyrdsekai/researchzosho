package org.researchzosho.librarian;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Other names added to a term ({@link Vocabulary#alias}): one whose normalised form the slug or a name the term already has shares is left
 * out, those added earlier in the same call included; one that is kept is kept as written less its edge whitespace, and leads to the term.
 * Each name is normalised once instead of once for every name after it; the lists here are the ones the old way gave.
 */
class VocabularyAliasTest {

    @Test
    void eachNameIsComparedByItsNormalisedForm() {
        Vocabulary v = new Vocabulary();
        v.alias("alder-wren", "a made-up relation", List.of("Alder Wren", "alder wren.", " ALDER WREN ", "Wren", "wren!", "", "  ", "alder_wren",
                "Ｗｒｅｎ", " Finch ", "finch", "(Finch)"));
        assertEquals(List.of("Alder Wren", "Wren", "Finch"), v.get("alder-wren").also(),
                "a name already given in the same call, one that is the slug's, a blank one, and a full-width spelling are left out");

        v.alias("alder-wren", "", List.of("FINCH", "Rowan", " rowan ", "Alder-Wren", "Hazel.", "hazel"));
        Vocabulary.Term t = v.get("alder-wren");
        assertEquals(List.of("Alder Wren", "Wren", "Finch", "Rowan", "Hazel."), t.also(), "the names the term had count as much as the new ones");
        assertEquals("a made-up relation", t.description(), "an empty description keeps the one the term had");
        for (String asked : List.of("ALDER WREN", "finch!", "Rowan", "HAZEL", "alder_wren", "wren")) assertEquals("alder-wren", v.resolve(asked), asked);
    }
}
