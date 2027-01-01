package org.researchzosho.librarian;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** Geometric numeric PDF table detection in {@link PdfTables} and {@link PdfLayout}. */
class PdfTablesTest {

    private static void addWord(List<PdfLayout.Glyph> out, String word, double x, double baseline, double size) {
        double step = size * 0.55;
        for (int i = 0; i < word.length(); i++) {
            out.add(PdfLayout.Glyph.h(String.valueOf(word.charAt(i)), x + i * step, baseline, size, step));
        }
    }

    @Test
    void preservesEmptyCellsInNumericTableAndKeepsSurroundingProse() {
        List<PdfLayout.Glyph> gs = new ArrayList<>();
        double s = 10;
        // Intro paragraph above the table
        addWord(gs, "Annual", 50, 80, s);
        addWord(gs, "output", 90, 80, s);
        addWord(gs, "summary.", 130, 80, s);

        // Header row: Year | North | South | West
        addWord(gs, "Year", 50, 120, s);
        addWord(gs, "North", 150, 120, s);
        addWord(gs, "South", 250, 120, s);
        addWord(gs, "West", 350, 120, s);

        // Data row 1: 2022 | (empty) | 25 | 29
        addWord(gs, "2022", 50, 140, s);
        addWord(gs, "25", 250, 140, s);
        addWord(gs, "29", 350, 140, s);

        // Data row 2: 2023 | 14 | (empty) | 31
        addWord(gs, "2023", 50, 160, s);
        addWord(gs, "14", 150, 160, s);
        addWord(gs, "31", 350, 160, s);

        // Data row 3: 2024 | 18 | 27 | 35
        addWord(gs, "2024", 50, 180, s);
        addWord(gs, "18", 150, 180, s);
        addWord(gs, "27", 250, 180, s);
        addWord(gs, "35", 350, 180, s);

        // Closing paragraph below the table
        addWord(gs, "Totals", 50, 230, s);
        addWord(gs, "exclude", 90, 230, s);
        addWord(gs, "exports.", 135, 230, s);

        PdfLayout.Page page = PdfLayout.page(new PdfLayout.PageIn(1, 600, 800, gs, List.of()));
        PdfLayout.Block table = page.blocks().stream().filter(b -> PdfLayout.TABLE.equals(b.kind())).findFirst().orElse(null);
        assertNotNull(table, "expected a TABLE block, got: " + page.blocks());
        String md = table.text();
        assertTrue(md.contains("| Year | North | South | West |"), md);
        assertTrue(md.contains("| 2022 |  | 25 | 29 |"), "empty North cell preserved: " + md);
        assertTrue(md.contains("| 2023 | 14 |  | 31 |"), "empty South cell preserved: " + md);
        assertTrue(md.contains("| 2024 | 18 | 27 | 35 |"), md);

        String full = page.text();
        assertTrue(full.indexOf("Annual output summary.") < full.indexOf("| Year |"), "intro stays above table: " + full);
        assertTrue(full.indexOf("| 2024 |") < full.indexOf("Totals exclude exports."), "closing stays below table: " + full);

        // DocUnits converts TABLE blocks into structured cell units cleanly
        PdfReading.Preflight pre = new PdfReading.Preflight(1, List.of(new PdfReading.Check(1, PdfReading.Way.TEXT, "", page.stats(), "ltr", 0)), List.of(), "en");
        DocUnits.Doc doc = DocUnits.pdf(new PdfReading.Read(pre, List.of(page), List.of(), "", Map.of(), 0, 0, ""), "report.pdf");
        long cells = doc.chapters().get(0).units().stream().filter(u -> DocUnits.CELL.equals(u.kind())).count();
        assertEquals(16, cells, "4 rows x 4 columns = 16 table cells");
    }

    @Test
    void leavesPlainTwoColumnProseUntouched() {
        List<PdfLayout.Glyph> gs = new ArrayList<>();
        double s = 10;
        for (int row = 0; row < 4; row++) {
            double y = 100 + row * 16;
            addWord(gs, "The", 50, y, s);
            addWord(gs, "harbour", 75, y, s);
            addWord(gs, "keeps", 120, y, s);
            addWord(gs, "quiet.", 155, y, s);

            addWord(gs, "Boats", 300, y, s);
            addWord(gs, "return", 335, y, s);
            addWord(gs, "before", 375, y, s);
            addWord(gs, "dusk.", 415, y, s);
        }
        PdfLayout.Page page = PdfLayout.page(new PdfLayout.PageIn(1, 600, 800, gs, List.of()));
        assertTrue(page.blocks().stream().noneMatch(b -> PdfLayout.TABLE.equals(b.kind())),
                "ordinary two-column prose must never become a table: " + page.blocks());
    }
}
