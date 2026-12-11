package org.researchzosho.librarian;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.researchzosho.Config;
import org.researchzosho.files.Conversion;
import org.researchzosho.files.KeyFile;
import org.researchzosho.files.Keys;
import org.researchzosho.files.Layer;
import org.researchzosho.files.LibraryKey;
import org.researchzosho.files.RootRecord;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryIteratorException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/**
 * A single person's library encrypted or opened again in place (stage 4b), with the setting {@code encryption} (on | off; off unless set).
 *
 * <p>Turning it on takes two steps. The first makes the key files in the settings folder's {@code keys} (the library's and the settings
 * folder's own content's, {@code home.key}), says where they are and what losing them means, and changes nothing else. The second, which
 * only the person gives where they see the first step's words (a terminal, the settings page, the chat's own question), starts the
 * conversion: of the settings folder's own content first, then of the library. Turning it off is one step, given where the person sees it;
 * the keys stay where they are.
 *
 * <p>The conversion runs where nothing else uses the library: in the command itself when no service of the program runs, else at the
 * service's next start, before it opens the library, every surface answering with how far it has come ({@link #atServeStart}). What is
 * owed is written in the settings folder ({@link #OWED}) before anything changes, so a stop at any moment is finished at the next start.
 */
final class PersonEncryption {
    private PersonEncryption() { }

    /** The setting: on or off; off unless set. */
    static final String SETTING = "RESEARCHZOSHO_ENCRYPTION";
    /** In the settings folder: the conversion owed, "encrypt <library>" or "open <library>", from the second step until it has finished. */
    static final String OWED = "encryption-owed";
    /** In the settings folder: how far the conversion has come, for the other surfaces (counts only, no name of a file). */
    static final String PROGRESS = "encryption-progress";
    /** The settings folder's own content parts, each a root encrypted with {@code keys/home.key}; the video ones lie under video ({@link #VIDEO_PARTS}). */
    static final List<String> PARTS = List.of("recalls", "prefs", "dna", "shelf", "spellings");
    /**
     * The parts of the same kind under the settings folder's {@code video}: the video recall's frames, the caption tracks of the videos read,
     * and the small pictures and storyboards of the videos looked at.
     */
    static final List<String> VIDEO_PARTS = List.of("frames", "captions", "thumbs", "storyboards");
    /** In the settings folder: the folders of libraries this install encrypted, one a line, from the second step until opened again (update back looks at each). */
    static final String ENCRYPTED = "encrypted-libraries";
    /** How long a conversion waits for the program's other processes to let go of the library (the long-lived ones step aside in seconds). */
    static volatile long WAIT_MS = 60_000;   // a test shortens it

    private static final ObjectMapper M = new ObjectMapper();

    /** Whether the person has turned encryption on (their own library's, not a service's). */
    static boolean on() { String v = Config.live(SETTING); return v != null && v.strip().equalsIgnoreCase("on"); }

    // ---- where things are ----

    static Path home() { return Config.home().toAbsolutePath().normalize(); }
    static Path keysFolder() { return LibraryKeys.personFolder(); }
    static Path owedFile() { return home().resolve(OWED); }
    static Path progressFile() { return home().resolve(PROGRESS); }

    /** The library's folder as it lies (the root a store was opened on). */
    static Path folder(LibraryStore store) { return Layer.asItLies(store.root()).toAbsolutePath().normalize(); }

    /** A part of the settings folder's own content: its name, and its folder as it lies. */
    record Part(String part, Path at) { }

    /** The settings folder's own content's parts, in the order they are converted: each a root of its own, named as it lies. */
    static List<Part> parts() {
        List<Part> out = new ArrayList<>();
        Path home = Layer.asItLies(home());
        for (String p : PARTS) out.add(new Part(p, home.resolve(p)));
        for (String p : VIDEO_PARTS) out.add(new Part(p, home.resolve("video").resolve(p)));
        return out;
    }

    /**
     * The library's id: its record's, when it has one; else its mark's (a conversion stopped between the mark and the record, or between the
     * record's removal and the mark's: the library is not opened then); else its catalog's (a plain library).
     */
    static String libraryId(Path folder) throws IOException {
        RootRecord r = Keys.recordOf(folder);
        if (r != null) return r.id();
        Conversion.MarkSays m = Conversion.markOf(folder);
        if (m != null) return m.id();
        return new LibraryStore(folder).identity().id();
    }

    // ---- the first step ----

    /** The key files of the first step: where they are, and whether this step made them. */
    record Keyed(Path folder, String libraryId, Path libraryKey, Path homeKey, boolean made) { }

    /** The first step: the library's key file and the settings folder's own content's, made when they are not there; nothing else is changed. */
    static Keyed keys(Path library) throws IOException {
        String id = libraryId(library);
        Path keys = keysFolder();
        boolean made = false;
        for (String who : List.of(id, "home")) {
            if (Files.exists(KeyFile.of(keys, who), LinkOption.NOFOLLOW_LINKS)) continue;
            byte[] k = Keys.newKeyBytes();
            try { KeyFile.write(keys, who, k); made = true; } finally { Arrays.fill(k, (byte) 0); }
        }
        return new Keyed(keys, id, KeyFile.of(keys, id), KeyFile.of(keys, "home"), made);
    }

    /** The key files, read (both must be there for the second step: the person was told where they are). */
    private static LibraryKey key(String who) throws IOException {
        byte[] b;
        try { b = KeyFile.readIn(keysFolder(), who); }
        catch (NoSuchFileException gone) { throw new Refused(Pages.t(EncryptionWords.KEY_FILE_MISSING, KeyFile.of(keysFolder(), who))); }
        try { return new LibraryKey(b.clone()); } finally { Arrays.fill(b, (byte) 0); }
    }

    // ---- the roots and the look ----

    /** The roots of the conversion: the settings folder's own content's parts, then the library. */
    static List<Conversion.Root> roots(Path library, String id, Conversion.Way way) throws IOException {
        List<Conversion.Root> out = new ArrayList<>();
        LibraryKey home = way == Conversion.Way.ENCRYPT ? key("home") : null, lib = way == Conversion.Way.ENCRYPT ? key(id) : null;
        for (Part p : parts()) {
            if (!Files.isDirectory(p.at(), LinkOption.NOFOLLOW_LINKS)) continue;
            out.add(way == Conversion.Way.ENCRYPT ? new Conversion.Root(p.at(), p.part(), home, RootRecord.PERSON, "home") : Conversion.Root.toOpen(p.at(), p.part()));
        }
        out.add(way == Conversion.Way.ENCRYPT ? new Conversion.Root(library, Layer.LIBRARY, lib, RootRecord.PERSON, id) : Conversion.Root.toOpen(library, Layer.LIBRARY));
        return out;
    }

    /** What a look before the conversion found, in sentences: those that stop it, those said, and the sentence that says what it will do. */
    record Said(Conversion.Look look, List<String> stops, List<String> said, String summary) {
        boolean clear() { return stops.isEmpty(); }
    }

    /** The look before a conversion of the library at {@code library} (reads, changes nothing), in sentences. */
    static Said look(Path library, Conversion.Way way) throws IOException {
        String id = libraryId(library);
        Conversion.Look look = Conversion.look(roots(library, id, way), way);
        List<String> stops = new ArrayList<>(), said = new ArrayList<>();
        for (Conversion.Finding f : look.stops()) stops.add(EncryptionWords.finding(f, way));
        for (Conversion.Finding f : look.said()) said.add(EncryptionWords.finding(f, way));
        String summary;
        if (way == Conversion.Way.ENCRYPT) {
            LibraryStore store = new LibraryStore(library);
            if (Vault.exists(store)) said.add(Pages.t(EncryptionWords.VAULT, Vault.dir(store)));
            int backups = backups(store);
            if (backups == 1) said.add(Pages.t(EncryptionWords.BACKUP_ONE, Backup.dir(store), Backup.KEEP));
            else if (backups > 1) said.add(Pages.t(EncryptionWords.BACKUPS, backups, Backup.dir(store), Backup.KEEP));
            boolean keeps = LogWords.KEEP.equalsIgnoreCase(Config.get(LogWords.SETTING, "").strip());
            for (Path log : logs()) said.add(keeps ? Pages.t(EncryptionWords.LOGS_KEPT, log) : Pages.t(EncryptionWords.LOGS, log));
            said.add(Pages.t(EncryptionWords.STAYS_PLAIN, Config.userConfigPath(), library.resolve("catalog").resolve("spend-caps.db"), home().resolve("logs")));
            said.add(Pages.t(EncryptionWords.FREED));
            summary = Pages.t(EncryptionWords.SUMMARY, look.allFiles(), EncryptionWords.size(look.allBytes()), library, home(), EncryptionWords.estimate(look.files(), look.bytes()));
        } else summary = Pages.t(EncryptionWords.SUMMARY_OPEN, look.allFiles(), EncryptionWords.size(look.allBytes()), EncryptionWords.estimate(look.files(), look.bytes()), keysFolder());
        return new Said(look, stops, said, summary);
    }

    /** The plain backups beside the library (zip files made before it was encrypted). */
    static int backups(LibraryStore store) {
        Path dir = Backup.dir(store);
        if (!Files.isDirectory(dir)) return 0;
        int n = 0;
        try (DirectoryStream<Path> d = Files.newDirectoryStream(dir, "*.zip")) { for (Path ignored : d) n++; } catch (IOException e) { return 0; }
        return n;
    }

    /** The program's own logs that hold words from before: the service's log and the one rotated beside it, when not empty. */
    static List<Path> logs() {
        List<Path> out = new ArrayList<>();
        for (String n : List.of("librarian-serve.log", "librarian-serve.log.1")) {
            Path f = home().resolve("logs").resolve(n);
            try { if (Files.isRegularFile(f) && Files.size(f) > 0) out.add(f); } catch (IOException ignored) { }
        }
        return out;
    }

    // ---- the first step's words, at every surface ----

    /** The first step's words: the keys, what losing them means, an older version, nothing done yet, and what the look found. */
    static List<String> firstStep(Keyed k, Said s) {
        List<String> out = new ArrayList<>();
        out.add(Pages.t(EncryptionWords.KEYS_HEAD));
        out.add((k.made() ? Pages.t(EncryptionWords.KEYS_MADE, k.folder()) : Pages.t(EncryptionWords.KEYS_THERE, k.folder())));
        out.add("  " + Pages.t(EncryptionWords.KEY_LIBRARY, k.libraryKey().getFileName()));
        out.add("  " + Pages.t(EncryptionWords.KEY_HOME, k.homeKey().getFileName()));
        out.add(Pages.t(EncryptionWords.KEYS_COPY));
        out.add(Pages.t(EncryptionWords.OLDER));
        out.add(Pages.t(EncryptionWords.NOTHING_YET));
        out.addAll(s.stops());
        if (s.clear()) out.add(s.summary());
        out.addAll(s.said());
        return out;
    }

    // ---- the second step: what is owed, and the conversion ----

    /** A conversion owed: which way, and the library's folder. */
    record Owed(Conversion.Way way, Path library) { }

    static Owed owed() {
        try {
            String line = Files.readString(owedFile(), StandardCharsets.UTF_8).strip();
            int sp = line.indexOf(' ');
            if (sp < 0) return null;
            Conversion.Way w = line.startsWith("encrypt ") ? Conversion.Way.ENCRYPT : line.startsWith("open ") ? Conversion.Way.OPEN : null;
            return w == null ? null : new Owed(w, Path.of(line.substring(sp + 1)));
        } catch (IOException none) { return null; }
    }

    /** What is owed written before anything changes (the setting too), whole, by a rename. */
    static void owe(Conversion.Way way, Path library) throws IOException {
        Config.set(SETTING, way == Conversion.Way.ENCRYPT ? "on" : "off");
        if (way == Conversion.Way.ENCRYPT) remember(library, true);
        Files.deleteIfExists(progressFile());   // the last conversion's count is not this one's
        Path f = owedFile(), tmp = f.resolveSibling(OWED + ".t");
        Files.createDirectories(f.getParent());
        Files.writeString(tmp, way.word() + " " + library + "\n", StandardCharsets.UTF_8);
        Files.move(tmp, f, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
    }

    /** A research run going in the library now (queued or running): its question, or null. */
    static String runningJob(LibraryStore store) {
        Path active = store.root().resolve("catalog").resolve("jobs").resolve("active");
        try (DirectoryStream<Path> d = Files.newDirectoryStream(active, "*.json")) {
            for (Path p : d) {
                try {
                    JsonNode j = M.readTree(Files.readString(p, StandardCharsets.UTF_8));
                    String state = j.path("state").asText("");
                    if (state.equals("running") || state.equals("queued")) return j.path("question").asText(j.path("id").asText(p.getFileName().toString()));
                } catch (IOException | RuntimeException unreadable) { /* not a run */ }
            }
        } catch (IOException | RuntimeException none) { /* no runs */ }
        return null;
    }

    /** Whether a conversion is wanted for {@code library} that has not begun: owed, and no root of it holds the mark yet. */
    static boolean wantedNotBegun(Path library) {
        Owed o = owed();
        if (o == null || !o.library().equals(library)) return false;
        try {
            if (Conversion.marked(library) != null) return false;
            for (Part p : parts()) if (Conversion.marked(p.at()) != null) return false;
        } catch (IOException notOurs) { return false; }
        return true;
    }

    /**
     * A conversion that was wanted and has not begun, taken back: nothing is owed, the setting is as it was, and nothing in the library was
     * changed. The sentence that says so; null when none was wanted, or one has begun (that one is finished first).
     */
    static String takeBack(Path library) throws IOException {
        if (!wantedNotBegun(library)) return null;
        Owed o = owed();
        Files.deleteIfExists(owedFile());
        Files.deleteIfExists(progressFile());
        if (o.way() == Conversion.Way.ENCRYPT) { Config.set(SETTING, "off"); if (!RootRecord.in(library)) remember(library, false); return Pages.t(EncryptionWords.TAKEN_BACK, keysFolder()); }
        Config.set(SETTING, "on");
        return Pages.t(EncryptionWords.TAKEN_BACK_OFF);
    }

    /** A conversion that cannot be done now, in a sentence; nothing was changed. */
    static final class Refused extends IOException {
        private final String outside;
        Refused(String sentence) { this(sentence, null); }
        /** With what a place outside the library keeps of it (a log), where that is not the sentence itself. */
        Refused(String sentence, String outside) { super(sentence); this.outside = outside; }
        String outside() { return outside != null ? outside : getMessage(); }
    }

    /** What a conversion did: which way, its files and bytes, how long it took, and the sentences said at its end. */
    record Done(Conversion.Way way, long files, long bytes, long seconds, List<String> said) { }

    /**
     * The conversion of the library at {@code library} the way {@code way}, with every other process of the program kept out (refused when
     * one uses the library); {@code say}: how far it has come, now and then. What is owed is let go at its end; a stop leaves it owed.
     */
    static Done convert(Path library, Conversion.Way way, Consumer<String> say) throws IOException {
        long began = System.nanoTime();
        String id = libraryId(library);   // read before the library is held: from here this process's own opener is refused too
        Path vault = way == Conversion.Way.ENCRYPT ? Vault.dir(new LibraryStore(library)) : null;
        UseLock.Exclusive first;
        try { first = UseLock.exclusive(library, 0); }
        catch (UseLock.Unusable u) { String why = Pages.t(EncryptionWords.LOCK_UNUSABLE, u.file, u.getMessage()); progressStopped(way, why); throw new Refused(why); }
        if (first == null && say != null) say.accept(Pages.t(EncryptionWords.WAITING, holdersSaid()));
        try (UseLock.Exclusive held = first != null ? first : UseLock.exclusive(library, WAIT_MS)) {
            if (held == null) { String why = Pages.t(EncryptionWords.HELD_BY, holdersSaid()); progressStopped(way, why); throw new Refused(why); }
            List<Conversion.Root> roots;
            try { roots = roots(library, id, way); }
            catch (Refused r) { progressStopped(way, r.getMessage()); throw r; }   // a key file not there: said where every surface reads it
            long[] lastSaid = {0};
            Conversion.Look look;
            try {
                look = Conversion.run(roots, way, (fd, f, bd, b) -> {
                    progress(way, fd, f, bd, b, null);
                    long now = System.nanoTime();
                    if (say != null && (now - lastSaid[0] > 2_000_000_000L || fd == f)) { lastSaid[0] = now; say.accept(EncryptionWords.progress(way, fd, f, bd, b)); }
                });
            } catch (Conversion.Stopped s) { progressStopped(way, EncryptionWords.findingOutside(s.finding(), way)); throw new Refused(EncryptionWords.finding(s.finding(), way)); }
            catch (IOException e) { String outside = EncryptionWords.errorOutside(e); progressStopped(way, outside); throw new Refused(EncryptionWords.error(e), outside); }   // a sentence on every surface, never the bare error
            catch (UncheckedIOException | DirectoryIteratorException e) { IOException io = (IOException) e.getCause(); String outside = EncryptionWords.errorOutside(io); progressStopped(way, outside); throw new Refused(EncryptionWords.error(io), outside); }
            List<String> said = new ArrayList<>();
            long seconds = Math.round((System.nanoTime() - began) / 1e9);
            if (way == Conversion.Way.ENCRYPT) {
                String gone = removeVault(vault);
                if (gone != null) said.add(gone);
                said.add(Pages.t(EncryptionWords.DONE, look.allFiles(), EncryptionWords.size(look.allBytes()), EncryptionWords.lasted(seconds)));
                holdHome();
            } else { said.add(Pages.t(EncryptionWords.DONE_OFF, look.allFiles(), EncryptionWords.size(look.allBytes()), EncryptionWords.lasted(seconds), keysFolder())); remember(library, false); Keys.noHome(); forget(); }
            Files.deleteIfExists(owedFile());
            progress(way, look.allFiles(), look.allFiles(), look.allBytes(), look.allBytes(), String.join("\n", said));
            return new Done(way, look.allFiles(), look.allBytes(), seconds, said);
        }
    }

    /** The vault's files the library wrote, removed once the library is encrypted (the owner's decision); notes of the person's own are left. */
    private static String removeVault(Path dir) {
        try {
            int n = Vault.removeOwn(dir);
            return n > 0 ? Pages.t(EncryptionWords.VAULT_REMOVED, dir, n) : null;
        } catch (IOException e) { return null; }
    }

    // ---- how far it has come, for the other surfaces ----

    /** How far a conversion has come, as the settings folder keeps it: which way, its counts, and its end's sentences or why it stopped. */
    record Progress(Conversion.Way way, long filesDone, long files, long bytesDone, long bytes, String ended, String stopped) {
        boolean finished() { return ended != null && !ended.isEmpty(); }
    }

    private static void progress(Conversion.Way way, long fd, long f, long bd, long b, String ended) {
        try {
            var j = M.createObjectNode().put("way", way.word()).put("files_done", fd).put("files", f).put("bytes_done", bd).put("bytes", b);
            if (ended != null) j.put("ended", ended);
            Path p = progressFile(), tmp = p.resolveSibling(PROGRESS + ".t");
            Files.writeString(tmp, M.writeValueAsString(j), StandardCharsets.UTF_8);
            Files.move(tmp, p, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException ignored) { /* the count is for showing; the conversion goes on */ }
    }

    /** Why the conversion stopped, written where every surface reads it (a fresh count when none was written yet): by paths on the disk only. */
    private static void progressStopped(Conversion.Way way, String why) {
        try {
            ObjectNode j;
            try { j = (ObjectNode) M.readTree(Files.readString(progressFile(), StandardCharsets.UTF_8)); }
            catch (IOException | RuntimeException none) { j = M.createObjectNode().put("way", way.word()).put("files_done", 0).put("files", 0).put("bytes_done", 0).put("bytes", 0); }
            j.put("stopped", why == null ? "" : why);
            Path p = progressFile(), tmp = p.resolveSibling(PROGRESS + ".t");
            Files.createDirectories(p.getParent());
            Files.writeString(tmp, M.writeValueAsString(j), StandardCharsets.UTF_8);
            Files.move(tmp, p, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException | RuntimeException ignored) { /* said where the conversion was asked for */ }
    }

    /** The processes that still hold the library, in the person's own words; "another command of this program" when none names itself. */
    static String holdersSaid() {
        List<String> who = new ArrayList<>();
        for (UseLock.Holder h : UseLock.holders()) who.add(EncryptionWords.holder(h));
        return who.isEmpty() ? Pages.t(EncryptionWords.HOLDER_UNKNOWN, "?") : String.join(", ", who);
    }

    // ---- the folders this install encrypted (update back) ----

    /** A library's folder written into, or taken off, the list of those this install encrypted. */
    static synchronized void remember(Path library, boolean encrypted) {
        try {
            Path f = home().resolve(ENCRYPTED), tmp = f.resolveSibling(ENCRYPTED + ".t");
            List<String> now = new ArrayList<>(Files.exists(f) ? Files.readAllLines(f, StandardCharsets.UTF_8) : List.of());
            String line = library.toAbsolutePath().normalize().toString();
            now.removeIf(l -> l.strip().equals(line) || l.isBlank());
            if (encrypted) now.add(line);
            Files.createDirectories(f.getParent());
            Files.writeString(tmp, now.isEmpty() ? "" : String.join("\n", now) + "\n", StandardCharsets.UTF_8);
            Files.move(tmp, f, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException ignored) { /* update back also looks at the library the settings name */ }
    }

    /** The folders this install encrypted and has not opened again. */
    static List<Path> encryptedFolders() {
        List<Path> out = new ArrayList<>();
        try { for (String l : Files.readAllLines(home().resolve(ENCRYPTED), StandardCharsets.UTF_8)) if (!l.isBlank()) out.add(Path.of(l.strip())); }
        catch (IOException | RuntimeException none) { /* none written */ }
        return out;
    }

    static Progress progress() {
        try {
            JsonNode j = M.readTree(Files.readString(progressFile(), StandardCharsets.UTF_8));
            Conversion.Way w = j.path("way").asText().equals("open") ? Conversion.Way.OPEN : Conversion.Way.ENCRYPT;
            return new Progress(w, j.path("files_done").asLong(), j.path("files").asLong(), j.path("bytes_done").asLong(), j.path("bytes").asLong(), j.path("ended").asText(null), j.path("stopped").asText(null));
        } catch (IOException | RuntimeException none) { return null; }
    }

    // ---- the settings folder's own content's key, held from the program's start ----

    private static final AtomicBoolean HELD = new AtomicBoolean();

    /** With encryption on, the key of the settings folder's own content held (from its file), so a new part of it is made encrypted. */
    static void holdHome() {
        if (!on() || !UseLock.applies()) return;
        try {
            if (!Files.exists(KeyFile.of(keysFolder(), "home"), LinkOption.NOFOLLOW_LINKS)) return;
            byte[] b = KeyFile.readIn(keysFolder(), "home");
            Keys.home(new LibraryKey(b), RootRecord.PERSON, "home");
            HELD.set(true);
        } catch (IOException e) { /* said when a part is opened */ }
    }

    /** Forgets that the home's key was held (a test's, between two settings folders of its own). */
    static void forget() { HELD.set(false); }

    /** Once per process, at the first library it opens: the home's key held when encryption is on. */
    static void atOpen() { if (!HELD.get() && on()) holdHome(); }

    // ---- a new library of a person's own while encryption is on (Q3) ----

    /**
     * A new library made at {@code folder} while encryption is on: its id, its key file and its record first, so it is encrypted from its
     * birth. The sentence that says where its key file is; null when nothing was made (encryption off, or a library already there).
     */
    static String newLibrary(Path folder, String id) throws IOException {
        if (!Encryption.forPerson()) return null;
        Path at = Layer.asItLies(folder);
        if (Files.isDirectory(at, LinkOption.NOFOLLOW_LINKS)) {
            try (DirectoryStream<Path> d = Files.newDirectoryStream(at)) { if (d.iterator().hasNext()) return null; }
        }
        LibraryKeys.makeOwn(at, id);
        return Pages.t(EncryptionWords.NEW_KEY, KeyFile.of(keysFolder(), id));
    }

    // ---- status ----

    /** The line {@code status} says of encryption for the library at {@code library}. */
    static String statusLine(Path library) {
        Progress p = progress();
        Owed o = owed();
        boolean encrypted = RootRecord.in(library);
        Conversion.Way marked;
        try { marked = Conversion.marked(library); } catch (IOException e) { marked = null; }
        if (marked != null || o != null && o.library().equals(library)) {
            Conversion.Way w = marked != null ? marked : o.way();
            long fd = p == null ? 0 : p.filesDone(), f = p == null ? 0 : p.files();
            String line = wantedNotBegun(library) ? (w == Conversion.Way.ENCRYPT ? EncryptionWords.STATUS_WANTED_ON : EncryptionWords.STATUS_WANTED_OFF)
                    : EncryptionWords.terminal(w == Conversion.Way.ENCRYPT ? EncryptionWords.STATUS_TURNING_ON : EncryptionWords.STATUS_TURNING_OFF, fd, f);
            if (p != null && p.stopped() != null && !p.stopped().isEmpty()) line = line + "\n  " + p.stopped();
            return line;
        }
        if (encrypted) return EncryptionWords.terminal(EncryptionWords.STATUS_ON, keysFolder());
        if (on()) return EncryptionWords.terminal(EncryptionWords.STATUS_ON_NOT_THIS, library);
        String set = Config.get(SETTING);
        if (set != null && !set.isBlank()) return EncryptionWords.STATUS_OFF;   // turned off: the keys stay where they are, on purpose
        try {
            String id = Keys.recordOf(library) == null ? new LibraryStore(library).identity().id() : null;
            if (id != null && Files.exists(KeyFile.of(keysFolder(), id), LinkOption.NOFOLLOW_LINKS)) return EncryptionWords.terminal(EncryptionWords.STATUS_KEYS, keysFolder());
        } catch (IOException | RuntimeException ignored) { }
        return EncryptionWords.STATUS_OFF;
    }

    /** Whether the library at {@code library} is encrypted (its record), being converted (its mark), or owes a conversion. */
    static boolean busy(Path library) {
        try { if (Conversion.marked(library) != null) return true; } catch (IOException e) { return true; }
        for (Part p : parts()) { try { if (Conversion.marked(p.at()) != null) return true; } catch (IOException e) { return true; } }
        Owed o = owed();
        return o != null && o.library().equals(library);
    }

    /** Whether any library of this person's (the one the settings name) or the settings folder's own content is encrypted or being converted. */
    static boolean anyEncrypted(Path library) {
        if (library != null && (RootRecord.in(library) || busy(library))) return true;
        for (Part p : parts()) if (RootRecord.in(p.at())) return true;
        return false;
    }
}
