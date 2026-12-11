package org.researchzosho.files;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * The ORDER of a conversion's forces and removals, both ways (A-M3): every source is removed only after its other form, that form's long
 * name's record when it has one, and the folder that holds it were forced to the disk. A power cut cannot be made here (it needs a machine
 * this test does not have: a device that drops what was not forced); a kill keeps the page cache, so neither a kill nor a stopped step can
 * see a missing force. This test stands in for a power cut: it hears every force and every removal as the conversion makes them (the
 * events come from the forces themselves), and fails if any removal comes before what it needs. Each force taken out once fails it.
 *
 * <p>The tree: a short name, a long name (over 143 bytes, so it has a record beside it), an empty file, a folder, a folder with a long
 * name, a file inside each, and a link.
 *
 * <p>On Windows nothing stands in for a folder's force (Java cannot open a folder there): the conversion forces each copy's bytes before
 * the copy gets its name and relies on the order in which NTFS writes its changes. There this test asserts every removal after its
 * copy's force and move (and a long name's record forced), and that no folder force is claimed.
 */
class OrderOfForcesTest {
    @TempDir Path tmp;

    @AfterEach void off() { SwitchHooks.events = null; }

    record Event(String what, Path p, Path q) { }

    private static Path n(Path p) { return p == null ? null : p.toAbsolutePath().normalize(); }

    @Test
    void everySourceGoesOnlyAfterItsOtherFormItsRecordAndItsFolderWereForcedBothWays() throws Exception {
        Path at = Files.createDirectory(tmp.resolve("lib"));
        String longName = "a page with a very long title ".repeat(6) + ".md", longFolder = "a folder with a very long name ".repeat(5).strip();   // no space at a name's end: Windows's paths refuse one
        Files.writeString(at.resolve("short.md"), "a short one");
        Files.writeString(at.resolve(longName), "the long page's words");
        Files.writeString(at.resolve("empty.md"), "");
        Files.createDirectories(at.resolve("deep"));
        Files.writeString(at.resolve("deep").resolve("inside.md"), "inside");
        Files.createDirectories(at.resolve(longFolder));
        Files.writeString(at.resolve(longFolder).resolve("in the long one.md"), "in the long one");
        Files.createSymbolicLink(at.resolve("to-short"), Path.of("short.md"));
        Conversion.Root root = new Conversion.Root(at, Layer.LIBRARY, new LibraryKey(Keys.newKeyBytes()), RootRecord.PERSON, "lib_order");
        Path disk = n(Layer.platform(at));

        Map<Path, String> kinds = kinds(disk);
        List<Event> heard = Collections.synchronizedList(new ArrayList<>());
        SwitchHooks.events = (w, p, q) -> heard.add(new Event(w, n(p), n(q)));
        Conversion.run(List.of(root), Conversion.Way.ENCRYPT, null);
        SwitchHooks.events = null;
        check(heard, kinds, "encrypting", 8);

        Layer.letGoRoot(disk, null);
        kinds = kinds(disk);
        heard.clear();
        SwitchHooks.events = (w, p, q) -> heard.add(new Event(w, n(p), n(q)));
        Conversion.run(List.of(Conversion.Root.toOpen(at, Layer.LIBRARY)), Conversion.Way.OPEN, null);
        SwitchHooks.events = null;
        check(heard, kinds, "opening", 8);
        assertEquals("the long page's words", Files.readString(at.resolve(longName)));
    }

    /** What each entry on the disk is before a run: file, folder or link (the record and the mark left out). */
    private static Map<Path, String> kinds(Path root) throws IOException {
        Map<Path, String> out = new HashMap<>();
        try (Stream<Path> s = Files.walk(root)) {
            for (Path p : s.toList()) {
                if (p.equals(root)) continue;
                BasicFileAttributes a = Files.readAttributes(p, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                out.put(n(p), a.isSymbolicLink() ? "link" : a.isDirectory() ? "folder" : "file");
            }
        }
        return out;
    }

    private static int first(List<Event> heard, int from, int to, String what, Path p) {
        for (int i = from; i < to; i++) { Event e = heard.get(i); if (e.what().equals(what) && p.equals(e.p())) return i; }
        return -1;
    }

    /** Every removal checked against what it needs before it; {@code sources} how many removals at the least. */
    private static void check(List<Event> heard, Map<Path, String> kinds, String way, int sources) {
        List<String> wrong = new ArrayList<>();
        int removals = 0;
        for (int i = 0; i < heard.size(); i++) {
            Event r = heard.get(i);
            if (!r.what().equals("removed")) continue;
            Path s = r.p();
            String kind = kinds.get(s);
            if (kind == null) continue;   // not a source of this run (a leftover of the job's own)
            removals++;
            int c = -1;
            for (int k = i - 1; k >= 0; k--) { Event e = heard.get(k); if (e.what().equals("copy") && s.equals(e.p())) { c = k; break; } }
            if (c < 0) { wrong.add(way + ": " + s.getFileName() + " removed with no other form made for it"); continue; }
            Path t = heard.get(c).q(), folder = t.getParent();
            String name = t.getFileName().toString();
            if (kind.equals("file") || kind.equals("link")) {
                int m = -1;
                for (int k = c; k >= 0; k--) { Event e = heard.get(k); if (e.what().equals("moved") && t.equals(e.q())) { m = k; break; } }
                if (m < 0) { wrong.add(way + ": " + s.getFileName() + ": its copy was never moved to its own name"); continue; }
                if (kind.equals("file") && first(heard, 0, m, "forced", heard.get(m).p()) < 0) wrong.add(way + ": " + s.getFileName() + ": its copy was moved to its own name before it was forced");
                if (!Seal.WINDOWS && first(heard, m, i, "forced folder", folder) < 0) wrong.add(way + ": " + s.getFileName() + ": removed before the folder that holds its copy was forced");
            } else if (!Seal.WINDOWS) {
                if (first(heard, c, i, "forced folder", folder) < 0) wrong.add(way + ": the folder " + s.getFileName() + ": removed before the folder that holds its twin was forced");
                if (first(heard, c, i, "forced folder", t) < 0) wrong.add(way + ": the folder " + s.getFileName() + ": removed before its twin's own entries were forced");
            }
            if (name.length() == 53 && name.startsWith("8")) {   // a long name: its record must be on the disk before the folder that names it is forced
                Path record = folder.resolve("9" + name.substring(1));
                int f = first(heard, c, i, "forced folder", folder);
                if (first(heard, 0, f < 0 ? i : f, "record forced", record) < 0) wrong.add(way + ": " + s.getFileName() + ": its long name's record was not forced before its folder");
            }
        }
        if (removals < sources) wrong.add(way + ": only " + removals + " sources removed");
        if (Seal.WINDOWS && heard.stream().anyMatch(e -> e.what().equals("forced folder"))) wrong.add(way + ": a folder force claimed on Windows, where none is made");
        if (!wrong.isEmpty()) fail(String.join("\n", wrong) + "\nheard: " + heard.size() + " events");
        assertTrue(removals >= sources);
    }
}
