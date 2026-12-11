package org.researchzosho.files;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.nio.file.AccessDeniedException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.FileSystemException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A copy onto a long name racing a removal of that name, and racing a move of it away (the file-system review's point E, its own test
 * made this one's). A long name's entry ('8…') and its record ('9…') are two files with no lock between them; each round starts the two
 * acts together and, once both have ended, every long-named entry on the disk must have its record, or no other process could list the
 * folder again. The rounds: 2,000 a kind, or the environment's {@code RZ_RACE_ROUNDS} (20,000 for the review's proof). Which of the two
 * acts went first is said as a plain folder of the system says it (theOtherWentFirst); every other error fails the test.
 */
class LongNameRaceTest {
    @TempDir Path tmp;

    interface Step { void run() throws Exception; }

    /**
     * Whether {@code e} is what a plain folder of this system answers an act whose name another thread got to first: no such file, or one
     * there already; on Windows also the refusal of a name another thread is removing (AccessDeniedException: for that moment Windows
     * refuses every open of it, a rename onto it and a second removal) and of a file another thread's copy holds open ("being used by
     * another process"), as plain NTFS answers in these very races (2,000 rounds there: a copy onto a name being removed, 288 refusals; a move
     * of it away, 1,928). Never ChangedOnDisk, never a sentence of the layer's.
     */
    static boolean theOtherWentFirst(Throwable e) {
        if (e instanceof NoSuchFileException || e instanceof FileAlreadyExistsException) return true;
        if (!Seal.WINDOWS) return false;
        return e instanceof AccessDeniedException
                || e.getClass() == FileSystemException.class && String.valueOf(((FileSystemException) e).getReason()).contains("being used by another process");
    }

    /** The long-named entries on the disk with no record beside them. */
    static List<String> withoutRecord(File dir) {
        List<String> out = new ArrayList<>();
        String[] names = dir.list();
        if (names == null) return out;
        List<String> all = List.of(names);
        for (String n : all) if (SealedRoot.form(n) == SealedRoot.Form.LONG && !all.contains(SealedRoot.nameFileOf(n))) out.add(n);
        return out;
    }

    static int race(Path shelf, File onDisk, String longA, String longB, Step other, int rounds) throws Exception {
        CyclicBarrier go = new CyclicBarrier(2);
        Queue<Exception> wrong = new ConcurrentLinkedQueue<>();
        int broken = 0;
        for (int round = 0; round < rounds; round++) {
            Files.writeString(shelf.resolve(longB), "the old words");
            Thread t = new Thread(() -> {
                try { go.await(60, TimeUnit.SECONDS); other.run(); } catch (Exception e) { if (!theOtherWentFirst(e)) wrong.add(e); }
            });
            t.start();
            go.await(60, TimeUnit.SECONDS);
            try { Files.copy(shelf.resolve(longA), shelf.resolve(longB), StandardCopyOption.REPLACE_EXISTING); } catch (Exception e) { if (!theOtherWentFirst(e)) wrong.add(e); }
            t.join();
            if (!withoutRecord(onDisk).isEmpty()) broken++;   // counted, never mended here: a broken one stays for the next round to meet
        }
        if (!wrong.isEmpty()) throw new AssertionError("an act refused otherwise than a plain folder refuses it: " + wrong.peek(), wrong.peek());
        return broken;
    }

    @Test
    void aCopyOntoALongNameRacingItsRemovalOrItsMoveAwayLeavesEveryEntryWithItsRecord() throws Exception {
        String asked = System.getenv("RZ_RACE_ROUNDS");
        int rounds = asked != null && asked.matches("\\d+") ? Integer.parseInt(asked) : 2000;
        Path disk = tmp.resolve("lib"), root = SwitchHooks.seal(disk, SealedLayerTest.key(51));
        Path shelf = Files.createDirectories(root.resolve("shelf"));
        String longA = "the first long name of a note kept on a shelf ".repeat(4) + "a.md", longB = "the second long name of a note kept on a shelf ".repeat(4) + "b.md";
        Files.writeString(shelf.resolve(longA), "the new words");
        File onDisk = new File(new SealedRoot(LayerPath.bare(disk), SealedRoot.fixed(SealedLayerTest.key(51), 1)).disk(Layer.platform(shelf)).toString());
        int removed = race(shelf, onDisk, longA, longB, () -> Files.deleteIfExists(shelf.resolve(longB)), rounds);
        int moved = race(shelf, onDisk, longA, longB, () -> Files.move(shelf.resolve(longB), root.resolve("moved-away"), StandardCopyOption.REPLACE_EXISTING), rounds);
        System.out.println("[long-name race] " + rounds + " rounds a kind: left without its record after a removal " + removed + ", after a move away " + moved);
        assertEquals(0, removed + moved, "no long-named entry is left without its record");
        // and a fresh view of the root, as another process sees it, lists the folder and reads the name
        SealedRoot fresh = new SealedRoot(LayerPath.bare(disk), SealedRoot.fixed(SealedLayerTest.key(51), 1));
        for (String n : List.of(onDisk.list())) if (SealedRoot.form(n) == SealedRoot.Form.LONG) assertTrue(fresh.clearName(onDisk.toPath(), n) != null);
    }
}
