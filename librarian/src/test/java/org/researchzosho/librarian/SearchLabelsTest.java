package org.researchzosho.librarian;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The labelled searches, kept with the code and run on every change to the search (2026-11-27): a search for "ferries" did not find
 * "ferry", and nothing would have said so. The made-up library {@code search/library.txt} is built in a temporary home and its index made
 * by words only (no search model, as in the rest of the suite: the rows are about the words, and a model's vectors would move the order
 * by what a stand-in happens to compute); every row of {@code search/labels.tsv} is run through {@code library_search} or
 * {@code library_reports} and judged from the answer. A row of a step that is built must hold; a row of a step to come is reported and
 * does not fail; the ranked rows must reach the floor of the steps built. A step's change says it is built in the labels file, and so
 * moves its rows into what must hold.
 */
class SearchLabelsTest {

    private static final String DIR = "/org/researchzosho/librarian/search/";

    @Test
    void theLabelledSearchesHoldForEveryStepBuilt(@TempDir Path tmp) throws Exception {
        LibraryStore store = new LibraryStore(tmp.resolve("lib")); store.init();
        Map<String, String> ids = build(store, lines("library.txt"));
        new LibrarianIndex(store, Embeddings.none()).rebuild();

        SearchLabels.Labels labels = SearchLabels.read(lines("labels.tsv"));
        List<String> unknown = new ArrayList<>();
        for (SearchLabels.Row r : labels.rows()) if (!r.test().equals("offers")) for (String e : r.entries()) if (!ids.containsKey(e)) unknown.add(r.id() + ": " + e);   // an "offers" row names words
        assertEquals(List.of(), unknown, "every entry a row names is in the library");
        assertFalse(labels.built().isEmpty(), "the labels say which steps are built");

        List<SearchLabels.Outcome> outcomes = SearchLabels.run(new LibraryProtocol(store), labels, ids::get);
        List<String> broken = new ArrayList<>(), toCome = new ArrayList<>(), notFirst = new ArrayList<>();
        for (SearchLabels.Outcome o : outcomes) {
            String line = SearchLabels.line(o, labels);
            if (o.row().kind().equals("ranked")) { if (o.rank() != 1) notFirst.add(line); }
            else if (!labels.builtFor(o.row())) toCome.add(line);
            else if (!o.holds()) broken.add(line);
        }
        String summary = SearchLabels.summary(outcomes, labels);
        System.out.println(summary);   // what holds, in one line; then the rows to come and the ranked rows whose entry is not first
        toCome.forEach(System.out::println);
        notFirst.forEach(System.out::println);
        assertEquals(List.of(), broken, summary);
        assertTrue(SearchLabels.ranked(outcomes).first() >= labels.floor(), summary + "\n" + String.join("\n", notFirst));
    }

    private static List<String> lines(String name) throws IOException {
        try (InputStream in = SearchLabelsTest.class.getResourceAsStream(DIR + name)) {
            assertNotNull(in, DIR + name);
            return Arrays.asList(new String(in.readAllBytes(), StandardCharsets.UTF_8).split("\n", -1));
        }
    }

    /**
     * The library of {@code library.txt} written into {@code store}: its reports, claims and saved pages, as the program writes them. Returns
     * each block's key with the id the library gave it (a saved page's is its file's name).
     */
    static Map<String, String> build(LibraryStore store, List<String> lines) throws IOException, NoSuchAlgorithmException {
        Map<String, String> ids = new LinkedHashMap<>();
        String kind = null, key = null;
        Map<String, String> head = new LinkedHashMap<>();
        StringBuilder body = new StringBuilder();
        boolean inBody = false;
        List<String> all = new ArrayList<>(lines);
        all.add("=== end");
        for (String line : all) {
            if (line.startsWith("=== ")) {
                if (kind != null) ids.put(key, write(store, kind, key, head, body.toString().strip()));
                String[] w = line.substring(4).strip().split("\\s+");
                kind = w[0]; key = w.length > 1 ? w[1] : "";
                if (kind.equals("end")) break;
                if (ids.containsKey(key)) throw new IllegalArgumentException("library.txt: the key " + key + " is used twice");
                head = new LinkedHashMap<>(); body.setLength(0); inBody = false;
                continue;
            }
            if (line.equals("#") || line.startsWith("# ")) continue;   // a comment; a report's headings start "## "
            if (kind == null) continue;
            if (!inBody) {
                if (line.equals("---")) { inBody = true; continue; }
                int colon = line.indexOf(": ");
                if (colon > 0) head.put(line.substring(0, colon).strip(), line.substring(colon + 2).strip());
            } else body.append(line).append('\n');
        }
        return ids;
    }

    private static String write(LibraryStore store, String kind, String key, Map<String, String> head, String body) throws IOException, NoSuchAlgorithmException {
        String at = head.getOrDefault("at", "2026-10-01T10:00:00Z");
        switch (kind) {
            case "report" -> {
                store.write(new Investigation(head.get("id"), head.get("title"), Finding.State.draft, "model:test", at, List.of(), List.of(), body + "\n", head.getOrDefault("language", "")));
                return head.get("id");
            }
            case "claim" -> {
                List<String> subjects = head.containsKey("subjects") ? List.of(head.get("subjects").split("\\s*,\\s*")) : List.of();
                store.write(new Finding(head.get("id"), head.get("title"), subjects, Finding.State.draft, Finding.ClaimType.extraction, Finding.Confidence.medium,
                        "model:test", at, at.substring(0, 10), Finding.Volatility.stable, "", List.of(new Finding.Source("https://example.org/sources/" + key, "n/a", "a page")),
                        List.of(), null, body + "\n"));
                return head.get("id");
            }
            case "page" -> {   // as a capture writes it (its head, its name), without the capture's own write to the index: the index is made once after
                String url = head.get("url");
                String name = "2026-10-01-" + HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(url.getBytes(StandardCharsets.UTF_8)), 0, 6) + ".md";
                Path p = store.rawDir().resolve(name);
                Files.createDirectories(p.getParent());
                Files.writeString(p, "---\nurl: " + url + "\ntitle: " + head.get("title") + "\nfetched_at: " + at + "\nfetched_by: test\n---\n" + body + "\n", StandardCharsets.UTF_8);
                assertEquals(url, RawCapture.read(p)[0], "the page " + key + " reads back");
                return name;
            }
            default -> throw new IllegalArgumentException("library.txt: " + kind + " is not report, claim or page");
        }
    }
}
