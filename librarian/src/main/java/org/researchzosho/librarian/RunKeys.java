package org.researchzosho.librarian;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Stream;

/**
 * A caller's own key for an ask that starts a run: the argument {@code idempotency_key}, or the HTTP header {@code Idempotency-Key} on
 * {@code POST /v1/research}. For seven days after the first run was filed, a second ask from the same caller with the key and the first
 * ask's words starts nothing and is answered at once with that run as it stands now, whatever its state. A second ask with the key and
 * other words is checked first as any ask is, so a question that needs help gets the help, and is then refused ({@link #OTHER_ASK}):
 * nothing is filed (since 0.8.8; before, it got the first run while that run waited or ran). The key is the caller's own, not the
 * library's: another caller's same key is another key. A program behind a queue that delivers a job twice, or one that asks again after
 * a time-out without knowing whether its first ask arrived, so starts (and spends on) one run.
 *
 * <p>Each key has a small record in {@code catalog/jobs/keys}, named by a hash of the caller and the key, which holds the job it filed,
 * when, and a hash of the ask's words; the key itself is kept only in the job's ask. A key is looked up again and its run filed under a
 * lock that holds between threads and between processes (the service and a program's own MCP process), so two asks with one key at once
 * file one run. Nothing about a key is written anywhere else. The record works for any kind of job; research is the one that takes it now.
 */
final class RunKeys {
    private RunKeys() { }

    private static final ObjectMapper M = new ObjectMapper();

    /** What an ask with other words under a key already used is told, refused with {@code invalid_args}. */
    static final String OTHER_ASK = "This key was used for another ask. Send a new key for a new ask.";

    /** The argument's name, as the protocol has had it since 0.5.4. */
    static final String ARG = "idempotency_key";
    /** The standard header's name, read on POST /v1/research. */
    static final String HEADER = "Idempotency-Key";
    /** How long a key holds after the run it filed was filed. */
    static final Duration KEPT = Duration.ofDays(7);
    /** The most characters a key may have. */
    static final int MOST = 255;

    static final String BAD_KEY = "An idempotency key is 1 to 255 characters on one line, with no control characters.";
    static final String TWO_KEYS = "The Idempotency-Key header and the idempotency_key argument name two different keys. Send the key once.";

    /**
     * The key an ask carries, checked: the header when one came (null: none came), else the argument; "" for none. An argument that is
     * empty is no key, as it always was; a header that came empty, a key longer than {@link #MOST} or with a control character, and a
     * header and an argument that differ are {@code invalid_args}. The header may come quoted, as the standard writes it.
     */
    static String of(JsonNode args, String header) {
        String arg = args == null ? "" : args.path(ARG).asText("").strip();
        if (header != null) {
            String h = header.strip();
            if (h.length() >= 2 && h.startsWith("\"") && h.endsWith("\"")) h = h.substring(1, h.length() - 1).strip();
            check(h);
            if (!arg.isEmpty() && !arg.equals(h)) throw ProtocolError.invalidArgs(TWO_KEYS);
            return h;
        }
        if (!arg.isEmpty()) check(arg);
        return arg;
    }

    /** A key of 1 to {@link #MOST} characters, none of them a control character or a line's end; anything else: {@code invalid_args}. */
    static void check(String key) {
        if (key == null || key.isEmpty() || key.codePointCount(0, key.length()) > MOST) throw ProtocolError.invalidArgs(BAD_KEY);
        if (key.codePoints().anyMatch(c -> Character.getType(c) == Character.CONTROL || Character.getType(c) == Character.LINE_SEPARATOR || Character.getType(c) == Character.PARAGRAPH_SEPARATOR))
            throw ProtocolError.invalidArgs(BAD_KEY);
    }

    static Path dir(LibraryStore store) { return store.root().resolve("catalog").resolve("jobs").resolve("keys"); }

    /** The record's name: a hash of the caller and the key, so neither is in a file's name. */
    private static String name(String caller, String key) { return Patrons.sha256((caller == null ? "" : caller) + "\n" + key); }

    /** The guard a key's lookup and filing run under: one of sixteen, by the record's name, so asks with other keys seldom wait on it. */
    private static Path guard(LibraryStore store, String name) { return dir(store).resolve("lock-" + name.charAt(0)); }

    /**
     * The run this caller's key filed within {@link #KEPT} of {@code now}, as it stands now; null when there is none: no record, one past
     * its time, or a job that is no longer in the ledger.
     */
    static ObjectNode filed(LibraryStore store, String caller, String key, long now) throws IOException {
        Kept k = kept(store, caller, key, now);
        return k == null ? null : k.job();
    }

    /** A key's record as it stands: the run it filed, and the words of the ask that filed it ({@link #words}; "" in none). */
    record Kept(ObjectNode job, String words) { }

    private static Kept kept(LibraryStore store, String caller, String key, long now) throws IOException {
        if (key == null || key.isEmpty()) return null;
        Path f = dir(store).resolve(name(caller, key) + ".json");
        if (!Files.isRegularFile(f)) return null;
        JsonNode r;
        try { r = M.readTree(Files.readString(f, StandardCharsets.UTF_8)); }
        catch (IOException | RuntimeException unreadable) { return null; }   // written whole by rename, so only a damaged disk leaves one unread: as none
        if (past(r, now)) return null;
        String id = r.path("job").asText("");
        ObjectNode job = id.isEmpty() ? null : new Jobs(store, j -> { throw new IllegalStateException("read only"); }).get(id);
        return job == null ? null : new Kept(job, r.path("words").asText(""));
    }

    /**
     * What an ask's words are, as the match of an ask with no key compares them ({@link Jobs#sameAskKey}: the question's words, the field,
     * the mode, the sources, what it lets in), as a hash: a key's record holds this, never the words.
     */
    static String words(JsonNode ask) { return Patrons.sha256(Jobs.sameAskKey(ask)); }

    /** A run this caller's key filed, and whether {@code ask}'s words are the words of the ask that filed it. */
    record Used(ObjectNode job, boolean sameWords) { }

    /**
     * The run this caller's key filed and still holds ({@link #filed}), with whether {@code ask} has its words; null when there is none.
     * A run filed with the key before keys had their records (0.8.7), or whose record could not be written, is found by the key in its
     * ask while it waits or runs, compared by its own ask's words, and its record written now, so the key holds once it has ended. Run
     * under the key's guard ({@link #under}).
     */
    static Used used(LibraryStore store, Jobs jobs, String caller, String key, JsonNode ask, long now) throws IOException {
        if (key == null || key.isEmpty()) return null;
        Kept k = kept(store, caller, key, now);
        if (k != null) return new Used(k.job(), k.words().equals(words(ask)));
        if (recorded(store, caller, key)) return null;   // a record past its time: the key is free again
        ObjectNode waiting = jobs.sameActive(caller, key, ask instanceof ObjectNode o ? o : M.createObjectNode());   // by the key alone: the ask's words are compared below
        if (waiting == null) return null;
        String theirs = words(waiting.path("args"));
        keep(store, caller, key, waiting.path("job_id").asText(), theirs, now);
        return new Used(waiting, theirs.equals(words(ask)));
    }

    /** Whether this caller's key has a record at all, in its time or past it. */
    static boolean recorded(LibraryStore store, String caller, String key) {
        return key != null && !key.isEmpty() && Files.exists(dir(store).resolve(name(caller, key) + ".json"));
    }

    /** {@code step} run holding the guard of this caller's key: between threads and between processes. */
    static <T> T under(LibraryStore store, String caller, String key, FileLocks.Step<T> step) throws IOException {
        return FileLocks.under(guard(store, name(caller, key)), step);
    }

    /** The record of the run {@code jobId} this caller's key filed at {@code now}: the job, the time and the hash of the ask's {@link #words}. */
    static void keep(LibraryStore store, String caller, String key, String jobId, String words, long now) throws IOException {
        Files.createDirectories(dir(store));
        AtomicWrite.text(dir(store).resolve(name(caller, key) + ".json"), M.createObjectNode().put("job", jobId).put("at", Instant.ofEpochMilli(now).toString()).put("words", words).toString());
    }

    private static boolean past(JsonNode r, long now) {
        try { return Instant.parse(r.path("at").asText("")).plus(KEPT).toEpochMilli() <= now; }
        catch (RuntimeException unread) { return true; }
    }

    /** The records past their time removed, each under its guard; how many. A key asked again after its time files a new run. */
    static int sweep(LibraryStore store, long now) throws IOException {
        Path d = dir(store);
        if (!Files.isDirectory(d)) return 0;
        NotHolder.check(d);
        int gone = 0;
        try (Stream<Path> s = Files.list(d)) {
            for (Path f : s.filter(p -> p.getFileName().toString().endsWith(".json")).toList()) {
                String n = f.getFileName().toString();
                boolean removed = FileLocks.under(guard(store, n), () -> {
                    JsonNode r;
                    try { r = M.readTree(Files.readString(f, StandardCharsets.UTF_8)); } catch (IOException | RuntimeException unread) { r = M.createObjectNode(); }
                    return past(r, now) && Files.deleteIfExists(f);
                });
                if (removed) gone++;
            }
        }
        return gone;
    }

    /** When each library's records were last swept in this process: once a day is enough, since a lookup reads a record's time itself. */
    private static final Map<Path, Long> SWEPT = new ConcurrentHashMap<>();

    /** {@link #sweep}, at most once a day for a library in this process. */
    static void sweepWhenDue(LibraryStore store, long now) throws IOException {
        Path at = store.root().toAbsolutePath().normalize();
        Long last = SWEPT.get(at);
        if (last != null && now - last < Duration.ofDays(1).toMillis()) return;
        SWEPT.put(at, now);
        sweep(store, now);
    }
}
