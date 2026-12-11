package org.researchzosho.files;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.AccessDeniedException;
import java.nio.file.DirectoryIteratorException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A long name's record that the system refuses as one being removed. On Windows a name another thread or process is removing refuses, for
 * that moment, every open of it, a look at it, a second removal and a rename onto it (ERROR_ACCESS_DENIED, the status STATUS_DELETE_PENDING;
 * measured there: none in 120,000 calls with nobody removing, up to 8,858 in 20,000 with a thread removing). The layer takes such a refusal
 * of its own record as the record going away, and looks again after short pauses; a refusal that lasts is said as the system said it, and a
 * link refused for good is a record published by the rename.
 * Here the tests' hook refuses the record as Windows does, on every system.
 */
class RecordBeingRemovedTest {
    @TempDir Path tmp;

    @AfterEach void noHook() { SwitchHooks.recordStep = null; }

    static final String LONG = "a long name of a note kept on a shelf, long enough for the long form on disk ".repeat(3) + "notes.md";

    /** A hook that refuses each step on a record (a name starting "9") its first {@code refusals} times, and counts every step. */
    static AtomicInteger refuse(int refusals, List<String> steps) {
        AtomicInteger seen = new AtomicInteger();
        SwitchHooks.recordStep = record -> {
            if (!record.getFileName().toString().startsWith("9")) return;
            steps.add(record.getFileName().toString());
            if (seen.getAndIncrement() < refusals) throw new AccessDeniedException(record.toString());
        };
        return seen;
    }

    static List<String> names(Path dir) throws Exception {
        try (Stream<Path> s = Files.list(dir)) { return s.map(p -> p.getFileName().toString()).sorted().toList(); }
    }

    @Test
    void aListingThatMeetsARecordBeingRemovedLooksAgainAndReadsIt() throws Exception {
        Path disk = tmp.resolve("lib"), root = SwitchHooks.seal(disk, SealedLayerTest.key(81));
        Files.createDirectories(root);
        Files.writeString(root.resolve(LONG), "words", StandardCharsets.UTF_8);
        Path theirs = SealedLayerTest.anotherProcess(disk, SealedLayerTest.key(81));   // a view that has not read the record yet
        List<String> steps = new ArrayList<>();
        AtomicInteger seen = refuse(2, steps);
        assertEquals(List.of(LONG), names(theirs), "read once the removal it took it for has ended");
        assertEquals(3, seen.get(), "refused twice, read the third time: " + steps);
    }

    @Test
    void aRefusalThatLastsIsSaidAsTheSystemSaidItNeverAsAChange() throws Exception {
        Path disk = tmp.resolve("lib"), root = SwitchHooks.seal(disk, SealedLayerTest.key(82));
        Files.createDirectories(root);
        Files.writeString(root.resolve(LONG), "words", StandardCharsets.UTF_8);
        Path theirs = SealedLayerTest.anotherProcess(disk, SealedLayerTest.key(82));
        AtomicInteger seen = refuse(Integer.MAX_VALUE, new ArrayList<>());
        DirectoryIteratorException e = assertThrows(DirectoryIteratorException.class, () -> { try (DirectoryStream<Path> s = Files.newDirectoryStream(theirs)) { for (Path p : s) p.getFileName(); } });
        assertInstanceOf(AccessDeniedException.class, e.getCause(), "the system's refusal, not 'changed outside the library'");
        assertEquals(4, seen.get(), "the first look and three more after their pauses");
        SwitchHooks.recordStep = null;
        assertEquals(List.of(LONG), names(theirs), "and read when it is no longer refused");
    }

    @Test
    void aRemovalWhoseRecordAnotherRemovalHoldsEndsWithTheRecordGone() throws Exception {
        Path disk = tmp.resolve("lib"), root = SwitchHooks.seal(disk, SealedLayerTest.key(83));
        Files.createDirectories(root);
        Files.writeString(root.resolve(LONG), "words", StandardCharsets.UTF_8);
        assertEquals(2, names(disk).size(), "the entry and its record");
        List<String> steps = new ArrayList<>();
        AtomicInteger seen = refuse(2, steps);
        Files.delete(root.resolve(LONG));
        assertEquals(3, seen.get(), "its removal refused twice, done the third time: " + steps);
        SwitchHooks.recordStep = null;
        assertEquals(List.of(), names(disk), "no record left behind");
        assertEquals(List.of(), names(root));
    }

    @Test
    void aRecordPublishedOntoANameAnotherRemovalHoldsIsPublishedOnceItIsGone() throws Exception {
        Path disk = tmp.resolve("lib"), root = SwitchHooks.seal(disk, SealedLayerTest.key(84));
        Files.createDirectories(root);
        List<String> steps = new ArrayList<>();
        AtomicInteger seen = refuse(2, steps);
        Files.writeString(root.resolve(LONG), "words", StandardCharsets.UTF_8);
        assertEquals(3, seen.get(), "its publishing refused twice, done the third time: " + steps);
        SwitchHooks.recordStep = null;
        assertEquals(2, names(disk).size(), "the entry and its record");
        assertEquals("words", Files.readString(SealedLayerTest.anotherProcess(disk, SealedLayerTest.key(84)).resolve(LONG)));
        assertTrue(LongNameRaceTest.withoutRecord(disk.toFile()).isEmpty());
    }

    /**
     * A link to the record that the system refuses for good (a volume may answer a hard link with "access denied", as some network shares
     * do): after the pauses the record is published by the rename, as on a disk with no links, and the long name is written as it was before.
     */
    @Test
    void aLinkRefusedForGoodPublishesTheRecordByTheRename() throws Exception {
        Path disk = tmp.resolve("lib"), root = SwitchHooks.seal(disk, SealedLayerTest.key(85));
        Files.createDirectories(root);
        List<String> steps = new ArrayList<>();
        AtomicInteger seen = refuse(Integer.MAX_VALUE, steps);
        Files.writeString(root.resolve(LONG), "words", StandardCharsets.UTF_8);
        assertEquals(4, seen.get(), "the first look and three more after their pauses, then the rename: " + steps);
        SwitchHooks.recordStep = null;
        assertEquals(2, names(disk).size(), "the entry and its record, no temporary file: " + names(disk));
        assertEquals("words", Files.readString(SealedLayerTest.anotherProcess(disk, SealedLayerTest.key(85)).resolve(LONG)));
        assertTrue(LongNameRaceTest.withoutRecord(disk.toFile()).isEmpty());
    }
}
