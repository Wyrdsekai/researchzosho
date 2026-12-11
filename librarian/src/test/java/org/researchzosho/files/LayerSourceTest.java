package org.researchzosho.files;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What strict mode cannot see, counted in the sources, and where the program says it leaves the layer. The ways a file is opened or
 * named by its text, round any file layer: the old file API ({@code toFile()}, {@code new File(}, java.io's and java.util's own streams,
 * a zip or jar opened by its name, a temporary file), ImageIO, PDFBox, XML's sources and results, a program started (it opens what it is
 * given by its text), a database opened by its address, a file's URL. And the layer's own named ways out: an exit (a file of a library
 * found or written by its clear name, a lookup stage 3 will need the key for), a place beside a library taken from its plain root, an
 * act on a folder as it lies. Each place that holds one is named in {@code layer-outside.txt} with how many it holds and why; a new one
 * fails this test until it goes through the layer or is named there with its reason.
 *
 * <p>This is a list of the forms known today, and a count of source patterns can never be complete: an API not named here writes round
 * the layer unseen. The complete guard is stage 2's duty, once the layer encrypts: after the whole suite, EVERY file found on disk under
 * an encrypted root must be one the layer wrote (it carries the layer's header), so a file written round the layer by any API whatever
 * fails the run.
 */
class LayerSourceTest {
    static Path src() { return Files.exists(Path.of("src")) ? Path.of("src") : Path.of("librarian/src"); }

    private static final String IO = "(File|FileInputStream|FileOutputStream|FileReader|FileWriter|RandomAccessFile|ZipFile|JarFile)";
    private static final String STREAMS = "(PrintStream|PrintWriter|Scanner)";

    /** What is counted: a name for each, and how it is written in the sources (white space allowed where Java allows it). */
    static final Map<String, Pattern> KINDS = Map.ofEntries(
            Map.entry("toFile", Pattern.compile("\\.\\s*toFile\\s*\\(\\s*\\)|::\\s*toFile\\b")),
            Map.entry("java.io", Pattern.compile("new\\s+" + IO + "\\s*\\(|\\b" + IO + "\\s*::\\s*new\\b|\\bFile\\s*\\.\\s*createTempFile\\s*\\(")),
            Map.entry("stream", Pattern.compile("new\\s+" + STREAMS + "\\s*\\(|\\b" + STREAMS + "\\s*::\\s*new\\b")),   // a file's when given a File or a file's name
            Map.entry("image", Pattern.compile("ImageIO\\s*\\.\\s*(read|write|createImageInputStream|createImageOutputStream)\\s*\\(")),
            Map.entry("pdf", Pattern.compile("RandomAccessRead\\w*File\\s*\\(|Loader\\s*\\.\\s*loadPDF\\s*\\(|\\.\\s*save\\s*\\(")),   // in a file that uses PDFBox (ONLY_IN)
            Map.entry("xml", Pattern.compile("new\\s+Stream(Result|Source)\\s*\\(|new\\s+InputSource\\s*\\(|newDocumentBuilder\\s*\\(")),   // a builder can parse a file by its address
            Map.entry("program", Pattern.compile("new\\s+Process" + "Builder\\s*\\(|Process" + "Builder\\s*::\\s*new|\\.\\s*exec\\s*\\(")),   // written in two, so that TiersTest does not take this test for one that starts a program
            Map.entry("database", Pattern.compile("DriverManager\\s*\\.\\s*getConnection\\s*\\(|\"jdbc:")),
            Map.entry("url", Pattern.compile("\\.\\s*toURL\\s*\\(\\s*\\)|new\\s+URL\\s*\\(|\\bURL\\s*\\.\\s*of\\s*\\(")),
            Map.entry("exit", Pattern.compile("Layer\\s*\\.\\s*(exit|textExit|clearName)\\s*\\(")),
            Map.entry("beside", Pattern.compile("Layer\\s*\\.\\s*besideRoot\\s*\\(")),
            Map.entry("act", Pattern.compile("Layer\\s*\\.\\s*asItLies\\s*\\(")));

    /** A kind counted only in a file that uses the library named ({@code save(} is PDFBox's only where PDFBox is used). */
    static final Map<String, String> ONLY_IN = Map.of("pdf", "org.apache.pdfbox");

    @Test
    void everyWayOutOfTheLayerInTheSourcesIsNamedWithItsReason() throws IOException {
        Path base = src().resolve("main/java/org/researchzosho");
        Map<String, Integer> found = new TreeMap<>();
        try (Stream<Path> s = Files.walk(base)) {
            for (Path f : s.filter(p -> p.toString().endsWith(".java")).toList()) {
                String text = Files.readString(f, StandardCharsets.UTF_8), rel = base.relativize(f).toString().replace('\\', '/');
                for (Map.Entry<String, Pattern> k : KINDS.entrySet()) {
                    if (ONLY_IN.containsKey(k.getKey()) && !text.contains(ONLY_IN.get(k.getKey()))) continue;
                    int n = 0; Matcher m = k.getValue().matcher(text); while (m.find()) n++;
                    if (n > 0) found.put(k.getKey() + "\t" + rel, n);
                }
            }
        }
        Map<String, Integer> listed = new TreeMap<>();
        List<String> noReason = new ArrayList<>();
        for (String line : Files.readAllLines(src().toAbsolutePath().getParent().resolve("layer-outside.txt"), StandardCharsets.UTF_8)) {
            if (line.isBlank() || line.startsWith("#")) continue;
            String[] p = line.split("\t");
            if (p.length < 4 || p[3].isBlank()) noReason.add(line);
            listed.put(p[0] + "\t" + p[1], Integer.parseInt(p[2].strip()));
        }
        assertTrue(noReason.isEmpty(), "each line names the kind, the file, the count and the reason: " + noReason);
        List<String> more = new ArrayList<>(), fewer = new ArrayList<>();
        for (Map.Entry<String, Integer> e : found.entrySet()) if (e.getValue() > listed.getOrDefault(e.getKey(), 0)) more.add(e.getKey().replace('\t', ' ') + " has " + e.getValue() + ", the list says " + listed.getOrDefault(e.getKey(), 0));
        for (Map.Entry<String, Integer> e : listed.entrySet()) if (e.getValue() > found.getOrDefault(e.getKey(), 0)) fewer.add(e.getKey().replace('\t', ' ') + " has " + found.getOrDefault(e.getKey(), 0) + ", the list says " + e.getValue());
        assertEquals(List.of(), more, "a way out of the file layer that layer-outside.txt does not name: go through the layer (JsonFiles, ImageFiles, PlainCopies, ProgramOutput), or name it there with why it is no library's content, or, for an exit, what stage 3 needs there");
        assertEquals(List.of(), fewer, "layer-outside.txt names more than the sources hold: lower its count");
    }
}
