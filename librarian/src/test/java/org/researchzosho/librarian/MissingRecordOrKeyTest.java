package org.researchzosho.librarian;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.researchzosho.Config;
import org.researchzosho.files.KeyFile;
import org.researchzosho.files.KeyProblem;
import org.researchzosho.files.Keys;
import org.researchzosho.files.Layer;
import org.researchzosho.files.MasterKey;
import org.researchzosho.files.OnDisk;
import org.researchzosho.files.RootRecord;
import org.researchzosho.files.SwitchHooks;
import org.researchzosho.librarian.dna.Prefs;
import org.researchzosho.tools.Recalls;

import java.io.FileOutputStream;
import java.io.FileInputStream;
import java.io.File;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A folder whose record or key is missing is never read as empty and never written in the clear (stage 3, after both reviews): an
 * encrypted library or part of a home whose record was deleted is refused in a sentence that names the file to put back, and opens again
 * once it is back; a part of the home whose key is missing says the key's sentence wherever it is read, the person's spellings among them.
 */
class MissingRecordOrKeyTest {
    @TempDir Path tmp;
    String homeWas;

    @BeforeEach void keys() throws IOException {
        LiveKeys.on(tmp);
        homeWas = System.getProperty("user.home");
        System.setProperty("user.home", tmp.resolve("home").toString());   // a home of this test's own: its parts are made encrypted here
        Config.invalidate();
        NameSpellings.forget();
    }

    @AfterEach void back() {
        System.setProperty("user.home", homeWas);
        Config.invalidate();
        try { LiveKeys.off(); } catch (IOException e) { throw new UncheckedIOException(e); }   // in the settings of the home the keys were set in
        NameSpellings.forget();
        Keys.noHome();
        LibraryKeys.forget();
    }

    static List<String> onDisk(Path dir) {
        List<String> out = new ArrayList<>();
        LibraryKeysTest.rawNames(OnDisk.file(dir), out);
        return out;
    }

    interface Look { void run() throws Exception; }

    static String refused(Look l) {
        try { l.run(); } catch (IOException | UncheckedIOException e) { return e.getMessage(); } catch (Exception e) { throw new AssertionError(e); }
        throw new AssertionError("it was opened");
    }

    /** The start of the sentence of a folder whose record is gone, for the folder {@code at}. */
    static String lost(Path at) { return "The folder at " + Layer.asItLies(at).toAbsolutePath().normalize() + " holds files encrypted by the library's file layer (such as "; }

    /** The file a refusal names (between "such as " and ")"), from its folder. */
    static String named(String said) { int i = said.indexOf("(such as ") + 9; return said.substring(i, said.indexOf(')', i)); }

    @Test
    void aPersonsLibraryWhoseRecordWasDeletedIsRefusedNeverReadAsEmptyNorWrittenInTheClear() throws Exception {
        Path lib = Files.createDirectories(tmp.resolve("own-library"));
        String id = LibraryStore.newId();
        LiveKeys.own(lib, id);
        LibraryStore ls = new LibraryStore(lib); ls.mint(id); ls.init(); ls.setName("Harbour notes");
        Files.writeString(ls.rawDir().resolve("harbour.md"), "The harbour was built in stages.\n");
        Keys.letGo(Keys.recordOf(lib).keyIdHex());
        File record = new File(OnDisk.file(lib), RootRecord.NAME);   // on the disk, by java.io: no layer between
        byte[] kept;
        try (FileInputStream in = new FileInputStream(record)) { kept = in.readAllBytes(); }
        assertTrue(record.delete());   // a person tidying the folder removes the odd file at its top
        Path again = tmp.resolve("own-library-opened-again");
        assertTrue(OnDisk.file(lib).renameTo(new File(again.toString())));   // a fresh root, as a new process sees it
        List<String> before = onDisk(again);
        String said = refused(() -> new LibraryStore(again).init());
        assertTrue(said.startsWith(lost(again)), said);
        assertTrue(said.endsWith("and not the file " + RootRecord.NAME + ", which says which key opens them, so nothing in it was read or written. Put that file back from a copy of the folder; with it, the folder opens again."), said);
        // a library's top holds folders (catalog, raw, frontier, reports, ...) and a few files of its own: the file named is a file the
        // layer wrote, found inside a folder when the first name met is one
        File evidence = new File(OnDisk.file(again), named(said));
        assertTrue(evidence.isFile(), "the sentence names a file on the disk: " + named(said));
        assertTrue(refused(() -> Files.writeString(new LibraryStore(again).rawDir().resolve("lighthouse.md"), "words")).startsWith(lost(again)));
        assertEquals(before, onDisk(again), "nothing written into it");
        assertFalse(new File(OnDisk.file(again), "catalog").exists(), "no clear catalog");
        // the record put back: it opens again in the same process
        try (FileOutputStream out = new FileOutputStream(new File(OnDisk.file(again), RootRecord.NAME))) { out.write(kept); }
        assertEquals("The harbour was built in stages.\n", Files.readString(new LibraryStore(again).rawDir().resolve("harbour.md")));
    }

    @Test
    void aPartOfAnEncryptedHomeWhoseRecordWasDeletedIsRefusedAndNotWrittenInTheClear() throws Exception {
        LiveKeys.home();
        Path settings = Files.createDirectories(tmp.resolve("settings"));
        Path recalls = Layer.part(settings.resolve("recalls"), "recalls");
        Files.createDirectories(recalls);
        Files.writeString(recalls.resolve("feed.jsonl"), "{\"title\":\"a kettle that overheats\"}\n");
        assertTrue(Layer.encrypted(recalls));
        assertTrue(new File(OnDisk.file(recalls), RootRecord.NAME).delete());
        Path other = Files.createDirectories(tmp.resolve("settings-later"));
        Path moved = other.resolve("recalls");
        assertTrue(OnDisk.file(recalls).renameTo(new File(moved.toString())));   // the same part, as the next process opens it
        Path later = Layer.part(moved, "recalls");
        List<String> before = onDisk(moved);
        assertTrue(refused(() -> Files.writeString(later.resolve("feed2.jsonl"), "{\"title\":\"a ladder that folds\"}\n")).startsWith(lost(moved)));
        String listed = refused(() -> { try (var s = Files.list(later)) { s.count(); } });
        assertTrue(listed.startsWith(lost(moved)), "never listed as empty: " + listed);
        assertEquals(before, onDisk(moved));
        assertFalse(new File(OnDisk.file(moved), "feed2.jsonl").exists(), "not written in the clear");
    }

    @Test
    void aPartOfTheHomeWithItsKeyMissingSaysTheKeysSentenceWhereverItIsRead() throws Exception {
        LiveKeys.home();
        Path spellings = Layer.part(Config.home().resolve("spellings"), "spellings");
        Files.createDirectories(spellings);
        Files.writeString(spellings.resolve("xq.txt"), "name: Harbour speech\nfold ae: e\n");
        assertTrue(NameSpellings.all().stream().anyMatch(l -> l.code().equals("xq")), "the person's own spellings are read");
        Files.createDirectories(Prefs.dir());
        Files.writeString(Prefs.dir().resolve("books.json"), "{}");
        Files.createDirectories(Recalls.dir());
        Files.writeString(Recalls.dir().resolve("cpsc.jsonl"), "{\"title\":\"a kettle that overheats\"}\n");
        Path home = KeyFile.of(LibraryKeys.personFolder(), "home");
        Files.move(home, tmp.resolve("home-aside.key"));
        Keys.letGo(Keys.recordOf(spellings).keyIdHex());
        Keys.noHome();
        NameSpellings.forget();
        String sentence = "The folder at " + Layer.asItLies(spellings).toAbsolutePath().normalize() + " holds your own content and is encrypted, and its key is not on this computer: it belongs at " + home + ".";
        String all = refused(NameSpellings::all);
        assertTrue(all.startsWith(sentence), "the person's spellings are never left out without a word: " + all);
        assertTrue(refused(() -> Prefs.load("book")).contains("holds your own content and is encrypted, and its key is not on this computer"));
        assertTrue(refused(() -> Recalls.count("cpsc")).contains("holds your own content and is encrypted, and its key is not on this computer"));
        Files.move(tmp.resolve("home-aside.key"), home);
        assertTrue(NameSpellings.all().stream().anyMatch(l -> l.code().equals("xq")), "found again with its key back");
    }

    /**
     * The captions' part with its key missing: a kept track is not taken for one never kept but says the key's sentence, and so does the
     * count in the video helper's status; a track the tool wrote meanwhile cannot go in, and is removed from the temporary folder all the
     * same, never left there in the clear.
     */
    @Test
    void theCaptionsWithTheirKeyMissingSayTheKeysSentenceAndNoTrackIsLeftInTheClear() throws Exception {
        LiveKeys.home();
        Video.keepCaption("lanternwalk", "en", "{\"events\":[{\"tStartMs\":12000,\"segs\":[{\"utf8\":\"the harbour lantern\"}]}]}");
        Path captions = Video.captionsDir();
        assertTrue(Layer.encrypted(captions) && Video.keptCaption("lanternwalk", "en") != null);
        Path home = KeyFile.of(LibraryKeys.personFolder(), "home");
        Files.move(home, tmp.resolve("home-aside.key"));
        Keys.letGo(Keys.recordOf(captions).keyIdHex());
        Keys.noHome();
        String sentence = "The folder at " + Layer.asItLies(captions).toAbsolutePath().normalize() + " holds your own content and is encrypted, and its key is not on this computer: it belongs at " + home + ".";
        String kept = refused(() -> Video.keptCaption("lanternwalk", "en"));
        assertTrue(kept.startsWith(sentence), "never taken for a track not kept: " + kept);
        Path track = Path.of(Video.tracksOut().replace("%(id)s", "lanternwalk") + ".de.json3");   // as the tool writes one, by its text
        Files.writeString(track, "{\"events\":[{\"tStartMs\":12000,\"segs\":[{\"utf8\":\"die Laterne am Hafen\"}]}]}");
        String taken = refused(() -> Video.takeTracks());
        assertTrue(taken.startsWith(sentence), taken);
        assertFalse(Files.exists(track), "the track that could not go in is not left in the temporary folder");
        BooleanSupplier installedWas = Video.installedProbe;
        Video.Runner runnerWas = Video.runner;
        Video.installedProbe = () -> true;
        Video.runner = (cmd, t) -> new Video.Result(1, "no docker in this test");
        try {
            String status = Video.status();
            assertTrue(status.contains("  captions kept: " + sentence), status);
        } finally { Video.installedProbe = installedWas; Video.runner = runnerWas; }
        Files.move(tmp.resolve("home-aside.key"), home);
        assertTrue(Files.readString(Video.keptCaption("lanternwalk", "en")).contains("the harbour lantern"), "found again with its key back");
    }

    /**
     * The small pictures' and the storyboards' parts with their key missing: a kept small picture, first sheet or storyboard is not taken for
     * one never kept (which would fetch it again and fail to keep it) but says the key's sentence, and nothing is fetched; with the key back
     * each is found again.
     */
    @Test
    void theSmallPicturesAndStoryboardsWithTheirKeyMissingSayTheKeysSentence() throws Exception {
        LiveKeys.home();
        byte[] small = VideoRecallTest.sheet(VideoRecallTest.RED, VideoRecallTest.RED, VideoRecallTest.BLUE, VideoRecallTest.BLUE);
        Sift.Pictures picturesWas = Sift.PICTURES;
        long paceWas = Sift.paceMs;
        Video.Runner runnerWas = Video.runner;
        List<String> asked = new ArrayList<>();
        Sift.PICTURES = url -> { asked.add(url); return small; };
        Sift.paceMs = 0;
        Video.runner = (cmd, t) -> { asked.add(String.join(" ", cmd)); return new Video.Result(1, "not asked in this test"); };
        try {
            assertTrue(Arrays.equals(small, Sift.thumbnail("lanternwalk")));
            Sift.keepFirstSheet("lanternwalk", new Sift.FirstSheet(2, 2, 5, 30, VideoRecallTest.webp(small)));
            Path board = Storyboards.dir(VideoRecall.work(), "harbourlamp");
            Files.createDirectories(board);
            Files.write(board.resolve("sheet-000.png"), small);
            Files.writeString(board.resolve("sheets.json"), "{\"rows\":2,\"columns\":2,\"fps\":0.2,\"duration\":20.0,\"sheets\":1}\n");
            assertTrue(Storyboards.kept("harbourlamp", VideoRecall.work()) != null && Sift.keptFirstSheet("lanternwalk") != null);
            Path thumbs = Sift.thumbFile("lanternwalk").getParent(), storyboards = board.getParent();
            assertTrue(Layer.encrypted(thumbs) && Layer.encrypted(storyboards));
            Path home = KeyFile.of(LibraryKeys.personFolder(), "home");
            Files.move(home, tmp.resolve("home-aside.key"));
            Keys.letGo(Keys.recordOf(thumbs).keyIdHex());
            Keys.noHome();
            asked.clear();
            String toThumbs = "The folder at " + Layer.asItLies(thumbs).toAbsolutePath().normalize() + " holds your own content and is encrypted, and its key is not on this computer: it belongs at " + home + ".";
            String toBoards = "The folder at " + Layer.asItLies(storyboards).toAbsolutePath().normalize() + " holds your own content and is encrypted, and its key is not on this computer: it belongs at " + home + ".";
            String said = refused(() -> Sift.thumbnail("lanternwalk"));
            assertTrue(said.startsWith(toThumbs), "never taken for a picture not kept: " + said);
            for (Look look : List.<Look>of(() -> Sift.keptFirstSheet("lanternwalk"), () -> Sift.gridOf("lanternwalk"), () -> Storyboards.kept("harbourlamp", VideoRecall.work()), () -> Storyboards.fetch("harbourlamp", VideoRecall.work(), VideoRecall.FFMPEG))) {
                said = refused(look);
                assertTrue(said.startsWith(toBoards), "never taken for a storyboard not kept: " + said);
            }
            assertEquals(List.of(), asked, "nothing fetched again");
            Files.move(tmp.resolve("home-aside.key"), home);
            assertTrue(Arrays.equals(small, Sift.thumbnail("lanternwalk")), "found again with its key back");
            assertTrue(Storyboards.kept("harbourlamp", VideoRecall.work()) != null && Sift.keptFirstSheet("lanternwalk") != null && asked.isEmpty());
        } finally { Sift.PICTURES = picturesWas; Sift.paceMs = paceWas; Video.runner = runnerWas; }
    }
}
