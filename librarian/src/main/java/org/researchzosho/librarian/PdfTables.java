package org.researchzosho.librarian;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Geometric layout of numeric PDF tables as Markdown, preserving empty cells.
 *
 * <p>Plain text or column-gutter extraction either drops empty cells (so {@code 2022 | | 25 | 29} collapses to
 * {@code 2022 25 29} and shifts numbers under the wrong column header) or splits columns into separate vertical
 * blocks read top-to-bottom. Using the exact glyph coordinates {@link PdfLayout} already holds, this detects
 * aligned numeric tables on horizontal pages and emits Markdown tables while leaving prose untouched.
 *
 * <p>PDFs are untrusted: work is bounded per page and table, and a detected table is accepted only when every value
 * column has a header label and the Markdown table contains the exact same words as the source rows.
 */
public final class PdfTables {
    private PdfTables() { }

    static final int MAX_PAGE_CHARS = 20_000;
    static final int MAX_TABLE_CELLS = 5_000;
    static final int MIN_COLUMNS = 3;
    static final int MAX_COLUMNS = 50;
    static final int MAX_HEADER_LINES = 3;
    static final double GAP = 0.6;
    static final int MAX_HEADER_CHARS = 70;
    static final int MAX_NUMBER_CHARS = 30;

    private static final Pattern NUMBER = Pattern.compile("[(\\[\\uFF08]?[-+\u2212]?[$€£¥]?[(]?\\d[\\d.,/]*[%a-zA-Z]{0,2}[)\\]\\uFF09†*]*");
    private static final Pattern YEAR = Pattern.compile("(?:19|20)\\d\\d");
    private static final Pattern CAPTION = Pattern.compile("(?i)^(?:table|tab\\.|figure|fig\\.)\\s+\\d+.*");

    /** One word with its horizontal span in page points. */
    record Word(String text, double left, double right) { }

    /** One full horizontal row on the page (prior to column-gutter splitting). */
    record Row(String text, double x0, double y0, double x1, double y1, double size, List<Word> words) {
        double height() { return Math.max(size, y1 - y0); }

        boolean overlapsX(Row other) {
            double shared = Math.min(x1, other.x1) - Math.max(x0, other.x0);
            double minW = Math.min(x1 - x0, other.x1 - other.x0);
            return minW > 0 && shared > 0.3 * minW;
        }

        boolean isNumeric() {
            if (words.size() < 2) return false;
            int nums = 0;
            for (Word w : words) if (isNumber(w.text)) nums++;
            return nums >= 2 && nums * 2 >= words.size();
        }

        /** A sparse table row whose other cells are empty: a label, a wide gap, and a numeric value. */
        boolean hasOneValue() {
            if (words.size() < 2 || !isNumber(words.get(words.size() - 1).text)) return false;
            return words.get(words.size() - 1).left - words.get(words.size() - 2).right >= GAP * height();
        }
    }

    /** A verified Markdown table extracted from a region of horizontal rows. */
    public record Table(String markdown, PdfLayout.Box box, double size, int rows) { }

    static boolean isNumber(String token) {
        return token != null && !token.isEmpty() && token.length() <= MAX_NUMBER_CHARS && NUMBER.matcher(token).matches();
    }

    /** Build full horizontal rows from raw horizontal glyphs (bounded; returns empty on huge pages). */
    static List<Row> buildRows(List<PdfLayout.Glyph> rawGlyphs) {
        if (rawGlyphs == null || rawGlyphs.isEmpty()) return List.of();
        int totalChars = 0;
        List<PdfLayout.Glyph> gs = new ArrayList<>();
        for (PdfLayout.Glyph g : rawGlyphs) {
            if (g.axis() != PdfLayout.Axis.H || g.size() <= 0 || PdfLayout.blank(g.text())) continue;
            totalChars += g.text().length();
            if (totalChars > MAX_PAGE_CHARS) return List.of();
            gs.add(g);
        }
        if (gs.isEmpty()) return List.of();
        gs = PdfLayout.dedupe(gs, PdfLayout.Axis.H);
        gs.sort(Comparator.comparingDouble((PdfLayout.Glyph g) -> PdfLayout.key(g, PdfLayout.Axis.H))
                .thenComparingDouble(PdfLayout.Glyph::x0));

        List<List<PdfLayout.Glyph>> grouped = new ArrayList<>();
        List<double[]> rowMeta = new ArrayList<>(); // [baseline, maxSize]
        for (PdfLayout.Glyph g : gs) {
            double k = PdfLayout.key(g, PdfLayout.Axis.H);
            int found = -1;
            for (int r = grouped.size() - 1; r >= 0; r--) {
                double rk = rowMeta.get(r)[0], rs = rowMeta.get(r)[1];
                if (rk < k - 1.5 * Math.max(rs, g.size())) break;
                if (Math.abs(k - rk) <= 0.3 * Math.min(rs, g.size())
                        && Math.max(rs, g.size()) <= 1.3 * Math.min(rs, g.size())) {
                    found = r;
                    break;
                }
            }
            if (found < 0) {
                grouped.add(new ArrayList<>());
                rowMeta.add(new double[]{k, g.size()});
                found = grouped.size() - 1;
            }
            grouped.get(found).add(g);
            rowMeta.get(found)[1] = Math.max(rowMeta.get(found)[1], g.size());
        }

        List<Row> rows = new ArrayList<>();
        for (int r = 0; r < grouped.size(); r++) {
            List<PdfLayout.Glyph> line = grouped.get(r);
            line.sort(Comparator.comparingDouble(PdfLayout.Glyph::x0));
            double size = rowMeta.get(r)[1];
            double x0 = Double.MAX_VALUE, y0 = Double.MAX_VALUE, x1 = -Double.MAX_VALUE, y1 = -Double.MAX_VALUE;
            List<Word> words = new ArrayList<>();
            StringBuilder cur = new StringBuilder();
            double wx0 = 0, wx1 = 0;
            for (PdfLayout.Glyph g : line) {
                x0 = Math.min(x0, g.x0());
                y0 = Math.min(y0, g.y0());
                x1 = Math.max(x1, g.x1());
                y1 = Math.max(y1, g.y1());
                String t = PdfLayout.normal(g.text()).strip();
                if (t.isEmpty()) continue;
                // Split into words when a glyph has internal spaces or sits after a word-space gap.
                String[] parts = t.split("\\s+");
                if (parts.length > 1) {
                    if (cur.length() > 0) { words.add(new Word(cur.toString(), wx0, wx1)); cur.setLength(0); }
                    double step = (g.x1() - g.x0()) / Math.max(1, t.length());
                    int off = 0;
                    for (String p : parts) {
                        int at = t.indexOf(p, off);
                        double px0 = g.x0() + at * step;
                        double px1 = g.x0() + (at + p.length()) * step;
                        words.add(new Word(p, px0, px1));
                        off = at + p.length();
                    }
                    continue;
                }
                if (cur.length() > 0 && g.x0() - wx1 > 0.15 * Math.min(g.size(), size)) {
                    words.add(new Word(cur.toString(), wx0, wx1));
                    cur.setLength(0);
                }
                if (cur.length() == 0) { wx0 = g.x0(); wx1 = g.x1(); }
                else wx1 = Math.max(wx1, g.x1());
                cur.append(parts[0]);
            }
            if (cur.length() > 0) words.add(new Word(cur.toString(), wx0, wx1));
            if (words.isEmpty()) continue;
            StringBuilder text = new StringBuilder();
            for (int i = 0; i < words.size(); i++) {
                if (i > 0) text.append(' ');
                text.append(words.get(i).text);
            }
            rows.add(new Row(text.toString(), x0, y0, x1, y1, size, words));
        }
        rows.sort(Comparator.comparingDouble((Row r) -> r.y0).thenComparingDouble(r -> r.x0));
        return rows;
    }

    /** Detect verified Markdown tables among non-furniture rows on a page. */
    static List<Table> detect(List<Row> rows) {
        if (rows == null || rows.size() < 3) return List.of();
        List<List<Integer>> groups = new ArrayList<>();
        for (int i = 0; i < rows.size(); i++) {
            Row row = rows.get(i);
            if (row.words.isEmpty()) continue;
            boolean starts = row.isNumeric();
            if (!starts && !row.hasOneValue()) continue;
            Row above = groups.isEmpty() ? null : rows.get(groups.get(groups.size() - 1).get(groups.get(groups.size() - 1).size() - 1));
            if (above != null
                    && i - groups.get(groups.size() - 1).get(groups.get(groups.size() - 1).size() - 1) <= 3
                    && row.y0 > above.y0
                    && row.y0 - above.y1 < 3.5 * above.height()
                    && row.overlapsX(above)) {
                groups.get(groups.size() - 1).add(i);
            } else if (starts) {
                List<Integer> g = new ArrayList<>();
                g.add(i);
                groups.add(g);
            }
        }

        List<Table> tables = new ArrayList<>();
        int used = -1;
        for (List<Integer> numeric : groups) {
            if (numeric.size() < 2) continue;
            double ax0 = Double.MAX_VALUE, ax1 = -Double.MAX_VALUE, maxH = 0;
            for (int idx : numeric) {
                Row r = rows.get(idx);
                ax0 = Math.min(ax0, r.x0);
                ax1 = Math.max(ax1, r.x1);
                maxH = Math.max(maxH, r.height());
            }
            Row area = new Row("", ax0, 0, ax1, 0, maxH, List.of());
            int first = numeric.get(0);
            while (first - 1 > used
                    && numeric.get(0) - first < MAX_HEADER_LINES
                    && !rows.get(first - 1).words.isEmpty()
                    && rows.get(first - 1).text.length() <= MAX_HEADER_CHARS
                    && !CAPTION.matcher(rows.get(first - 1).text).matches()
                    && rows.get(first - 1).height() <= 2.5 * maxH
                    && rows.get(first).y0 >= rows.get(first - 1).y0
                    && rows.get(first).y0 - rows.get(first - 1).y1 <= 3.0 * maxH
                    && rows.get(first - 1).overlapsX(area)) {
                first--;
            }
            int last = numeric.get(numeric.size() - 1);
            Table t = toMarkdown(rows, first, last, numeric);
            if (t != null) {
                tables.add(t);
                used = last;
            }
        }
        return tables;
    }

    private static Table toMarkdown(List<Row> rows, int first, int last, List<Integer> numeric) {
        double maxH = 0;
        for (int i : numeric) maxH = Math.max(maxH, rows.get(i).height());
        double gap = GAP * maxH;

        List<Word> numericWords = new ArrayList<>();
        for (int i : numeric) numericWords.addAll(rows.get(i).words);
        numericWords.sort(Comparator.comparingDouble(w -> w.left));

        List<double[]> spans = new ArrayList<>();
        for (Word w : numericWords) {
            if (!spans.isEmpty() && w.left - spans.get(spans.size() - 1)[1] < gap) {
                spans.get(spans.size() - 1)[1] = Math.max(spans.get(spans.size() - 1)[1], w.right);
            } else {
                spans.add(new double[]{w.left, w.right});
            }
        }
        if (spans.size() < MIN_COLUMNS || spans.size() > MAX_COLUMNS) return null;
        if (spans.size() * (last - first + 1) > MAX_TABLE_CELLS) return null;

        int header = numeric.get(0);
        boolean allYears = rows.get(header).words.size() > 1;
        for (int wi = 1; allYears && wi < rows.get(header).words.size(); wi++) {
            if (!YEAR.matcher(rows.get(header).words.get(wi).text).matches()) allYears = false;
        }
        if (!allYears) {
            header--;
            if (header < first) return null;
        }

        List<Word> headerPhrases = phrases(rows.get(header).words, gap);
        Set<Integer> headerCols = new HashSet<>();
        for (Word p : headerPhrases) {
            int col = bestColumn(p, spans);
            if (!headerCols.add(col)) return null; // duplicate header column mapping
        }
        // Header must name every value column (1..spans.size()-1); column 0 (label) may be unnamed.
        for (int c = 1; c < spans.size(); c++) if (!headerCols.contains(c)) return null;
        // A row with a non-year numeric value is data, not a header.
        if (header < numeric.get(0)) {
            for (Word p : headerPhrases) {
                if (isNumber(p.text) && !YEAR.matcher(p.text).matches()) return null;
            }
        }

        List<String> mdLines = new ArrayList<>();
        StringBuilder plainSource = new StringBuilder();
        double x0 = Double.MAX_VALUE, y0 = Double.MAX_VALUE, x1 = -Double.MAX_VALUE, y1 = -Double.MAX_VALUE;
        for (int i = header; i <= last; i++) {
            Row r = rows.get(i);
            x0 = Math.min(x0, r.x0);
            y0 = Math.min(y0, r.y0);
            x1 = Math.max(x1, r.x1);
            y1 = Math.max(y1, r.y1);
            if (plainSource.length() > 0) plainSource.append('\n');
            plainSource.append(r.text);

            List<List<String>> cells = new ArrayList<>(spans.size());
            for (int c = 0; c < spans.size(); c++) cells.add(new ArrayList<>());
            List<Word> rowWords = i == header ? headerPhrases : r.words;
            for (Word w : rowWords) cells.get(bestColumn(w, spans)).add(w.text);
            StringBuilder line = new StringBuilder("|");
            for (List<String> cell : cells) {
                String joined = String.join(" ", cell).replace("|", "\\|");
                line.append(' ').append(joined).append(" |");
            }
            mdLines.add(line.toString());
            if (i == header) {
                StringBuilder sep = new StringBuilder("|");
                for (int c = 0; c < spans.size(); c++) sep.append(" --- |");
                mdLines.add(sep.toString());
            }
        }

        String markdown = String.join("\n", mdLines);
        // Exact-same-words invariant: if layout dropped, split, or duplicated any word, fall back to plain text.
        if (!sortedWords(markdown).equals(sortedWords(plainSource.toString()))) return null;
        return new Table(markdown, new PdfLayout.Box(x0, y0, x1, y1), rows.get(numeric.get(0)).size, last - header + 1);
    }

    private static List<Word> phrases(List<Word> words, double gap) {
        List<Word> out = new ArrayList<>();
        for (Word w : words) {
            if (!out.isEmpty() && w.left - out.get(out.size() - 1).right < gap) {
                Word prev = out.get(out.size() - 1);
                out.set(out.size() - 1, new Word(prev.text + " " + w.text, prev.left, Math.max(prev.right, w.right)));
            } else {
                out.add(w);
            }
        }
        return out;
    }

    private static int bestColumn(Word w, List<double[]> spans) {
        int best = 0;
        double bestScore = -Double.MAX_VALUE;
        for (int k = 0; k < spans.size(); k++) {
            double score = Math.min(w.right, spans.get(k)[1]) - Math.max(w.left, spans.get(k)[0]);
            if (score > bestScore) { bestScore = score; best = k; }
        }
        return best;
    }

    private static List<String> sortedWords(String text) {
        String cleaned = text.replace("\\|", " ").replace("|", " ");
        List<String> out = new ArrayList<>();
        for (String w : cleaned.split("\\s+")) {
            if (!w.isEmpty() && !w.equals("---")) out.add(w);
        }
        Collections.sort(out);
        return out;
    }
}
