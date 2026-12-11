package org.researchzosho.librarian;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.researchzosho.files.Layer;
import org.researchzosho.Stopping;
import org.researchzosho.drive.DriveClient;
import org.researchzosho.drive.Gated;
import org.researchzosho.drive.anthropic.Anthropic;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Duration;
import java.time.Instant;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.Comparator;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.Set;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.BiPredicate;

/**
 * The caps' hold (0.8.5). Before each send that costs, the most it may cost is put aside against every cap that applies to it, as a hotel
 * holds an amount on a card; when the send ends, what it cost takes the hold's place, and a send that never reached the server gives it
 * back. One rule ({@link AccountStore#reserve}): a send goes only when what was spent and its own most are within the cap; when they are,
 * but not with what other sends in flight hold too, it waits for those to end and asks again (the caller's wait,
 * {@link DriveClient#billed}). So nothing passes a cap, and a work is stopped no more than one send's most below it. One store: under an
 * account service the node's gate keeps it (an account's month, a use's ceiling); in a library of one's own the drive client asks it here
 * for the library's model entries' months and its paired phones' months, in a file beside the library's spending ledger, which every
 * process of the library (the service, a chat in a terminal, a command) opens.
 *
 * <p>In a library of one's own the store counts and the ledger records: what a cap has spent is the store's own sum for the month (the
 * ledger's total for that month and entry or phone when the store first counted it, its seed, and every call since), never the ledger
 * plus anything. Once a library has its store, every priced call settles a row there, capped or not, so a cap taken off and set again in
 * the month counts the days between. The ledger is written on its own; the two are not reconciled.
 *
 * <p>The lock rule: no lock of {@link Spend} is held while the store is called, and no monitor or step of the store is held while
 * {@code Spend}, the ledger file or the network is read. The ledger is read for a seed before the store is asked, never inside it; no
 * method of {@code Spend} that holds its lock calls the store (its summary asks the store for a capped entry's month holding none), and
 * the store never calls {@code Spend} ({@code CapsHoldTest} drives a ledger line and a capped call at once, both ways round).
 */
final class Holds {
    private Holds() { }

    private static final Logger LOG = LoggerFactory.getLogger(Holds.class);
    private static final ObjectMapper M = new ObjectMapper();

    // ---- the most a call may cost ----

    /**
     * A picture's tokens: one for every 750 of its pixels (Anthropic's own count, the most of the hosts': OpenAI's tiles count one for some
     * 1,500, Gemini's one for some 2,300, Qwen's one for 784), and a hundred for its framing. A named gap: a model that bills a picture by
     * another count (one that multiplies a picture's tokens, as gpt-4o-mini does, or bills a least a picture) can cost more than this holds.
     */
    static final double PIXELS_A_TOKEN = 750;
    static final int PICTURE_TOKENS_MORE = 100;

    /**
     * The most a call may write, as its body says as it is sent ({@code max_tokens}, {@code max_completion_tokens}, {@code max_output_tokens},
     * Bedrock's {@code inferenceConfig.maxTokens}), else {@link DriveClient#OUTPUT_UNSAID}. A model's thinking is inside that most on
     * Anthropic, OpenAI and OpenRouter's most providers, and on Gemini's own field, as their pages say (2026-11-28); a provider behind
     * OpenRouter that does not count it inside, and DeepSeek, whose page does not say, can write past it: a named gap.
     */
    static long mostWritten(JsonNode body) {
        if (body == null) return DriveClient.OUTPUT_UNSAID;
        for (String k : List.of("max_tokens", "max_completion_tokens", "max_output_tokens"))
            if (body.path(k).canConvertToLong() && body.path(k).asLong() > 0) return body.path(k).asLong();
        JsonNode bedrock = body.path("inferenceConfig").path("maxTokens");
        if (bedrock.canConvertToLong() && bedrock.asLong() > 0) return bedrock.asLong();
        return DriveClient.OUTPUT_UNSAID;
    }

    /**
     * The most tokens a call's body may be read as. Measured on 2026-11-28 with two tokenizers (Qwen 3.5's and Llama 3.2's) on the program's
     * own kinds of text: English reports read at 3.3 to 3.6 bytes a token (their addresses at 2.5 to 3.0), code at 3.8 to 4.0, Japanese,
     * Chinese and Korean at 3.5 to 4.8 bytes a token (a token or less a character), Russian at 5.3 to 6.0, and digits one a token. So: a
     * digit a token; any other character of plain ASCII a token for every 2.4; a character of two bytes a token; of three bytes (Japanese,
     * Chinese, Korean) a token and a half; of four, two. A picture sent in the body counts by its size ({@link #pictureTokens}), never by
     * the length of its base64. One token per four bytes, the count before, read English reports a fifth short and addresses by more.
     */
    static long mostRead(JsonNode body) {
        if (body == null) return 0;
        long[] pictures = {0};
        JsonNode text = withoutPictures(body.deepCopy(), pictures);
        return textTokens(text.toString()) + pictures[0];
    }

    /** The tokens text may be read as, by the kind of each character ({@link #mostRead}). */
    static long textTokens(String s) {
        long digits = 0, ascii = 0, halves = 0;
        for (int i = 0; i < s.length(); ) {
            int cp = s.codePointAt(i);
            i += Character.charCount(cp);
            if (cp >= '0' && cp <= '9') digits++;
            else if (cp < 0x80) ascii++;
            else if (cp < 0x800) halves += 2;
            else if (cp < 0x10000) halves += 3;
            else halves += 4;
        }
        return digits + (ascii * 5 + 11) / 12 + (halves + 1) / 2;
    }

    /** The body with each picture it carries (a {@code data:image/…} address) taken out, and the tokens they may be read as added to {@code tokens}. */
    private static JsonNode withoutPictures(JsonNode n, long[] tokens) {
        if (n.isObject()) {
            ObjectNode o = (ObjectNode) n;
            for (Iterator<Map.Entry<String, JsonNode>> it = o.fields(); it.hasNext(); ) {
                Map.Entry<String, JsonNode> f = it.next();
                if (f.getValue().isTextual() && f.getValue().asText().startsWith("data:image/")) { tokens[0] += pictureTokens(f.getValue().asText()); f.setValue(M.getNodeFactory().textNode("")); }
                else withoutPictures(f.getValue(), tokens);
            }
        } else if (n.isArray()) for (JsonNode e : n) withoutPictures(e, tokens);
        return n;
    }

    /**
     * The tokens a picture sent as a data address may be read as: by its width and height, read from its first bytes; a picture whose size
     * cannot be read, a token for every four characters of it. A model that bills pictures by another count (a multiplier, a least per
     * picture) can cost more than this: a named gap.
     */
    static long pictureTokens(String dataUrl) {
        int comma = dataUrl.indexOf(',');
        int[] wh = null;
        if (comma > 0 && dataUrl.substring(0, comma).contains(";base64")) {
            try {
                String b64 = dataUrl.substring(comma + 1, Math.min(dataUrl.length(), comma + 1 + 262_144)).replaceAll("[^A-Za-z0-9+/]", "");
                byte[] head = Base64.getDecoder().decode(b64.substring(0, b64.length() / 4 * 4));
                wh = size(head);
            } catch (IllegalArgumentException notBase64) { wh = null; }
        }
        if (wh == null || wh[0] <= 0 || wh[1] <= 0) return Math.max(1, dataUrl.length() / 4);
        return (long) Math.ceil((double) wh[0] * wh[1] / PIXELS_A_TOKEN) + PICTURE_TOKENS_MORE;
    }

    /** A picture's width and height from its first bytes: PNG, GIF, JPEG and WebP; null when it is none of them or does not say. */
    static int[] size(byte[] b) {
        if (b.length >= 24 && (b[0] & 0xff) == 0x89 && b[1] == 'P' && b[2] == 'N' && b[3] == 'G') return new int[]{ByteBuffer.wrap(b, 16, 4).getInt(), ByteBuffer.wrap(b, 20, 4).getInt()};
        if (b.length >= 10 && b[0] == 'G' && b[1] == 'I' && b[2] == 'F') return new int[]{(b[6] & 0xff) | (b[7] & 0xff) << 8, (b[8] & 0xff) | (b[9] & 0xff) << 8};
        if (b.length >= 30 && b[0] == 'R' && b[1] == 'I' && b[2] == 'F' && b[3] == 'F' && b[8] == 'W' && b[9] == 'E' && b[10] == 'B' && b[11] == 'P') {
            String kind = new String(b, 12, 4, StandardCharsets.US_ASCII);
            ByteBuffer le = ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN);
            if (kind.equals("VP8X")) return new int[]{1 + ((b[24] & 0xff) | (b[25] & 0xff) << 8 | (b[26] & 0xff) << 16), 1 + ((b[27] & 0xff) | (b[28] & 0xff) << 8 | (b[29] & 0xff) << 16)};
            if (kind.equals("VP8 ")) return new int[]{le.getShort(26) & 0x3fff, le.getShort(28) & 0x3fff};
            if (kind.equals("VP8L") && b.length >= 25) { int v = le.getInt(21); return new int[]{(v & 0x3fff) + 1, ((v >> 14) & 0x3fff) + 1}; }
            return null;
        }
        if (b.length >= 4 && (b[0] & 0xff) == 0xff && (b[1] & 0xff) == 0xd8) {
            int i = 2;
            while (i + 9 < b.length) {
                if ((b[i] & 0xff) != 0xff) { i++; continue; }
                int marker = b[i + 1] & 0xff;
                if (marker == 0xd8 || marker == 0x01 || (marker >= 0xd0 && marker <= 0xd7)) { i += 2; continue; }
                int len = (b[i + 2] & 0xff) << 8 | (b[i + 3] & 0xff);
                if (marker >= 0xc0 && marker <= 0xcf && marker != 0xc4 && marker != 0xc8 && marker != 0xcc)
                    return new int[]{(b[i + 7] & 0xff) << 8 | (b[i + 8] & 0xff), (b[i + 5] & 0xff) << 8 | (b[i + 6] & 0xff)};
                i += 2 + len;
            }
        }
        return null;
    }

    /**
     * The most a call may cost, in millionths of a dollar, at the prices of the entry {@code e} for its server and model: what it may read
     * at the dearest price a token read may cost (Anthropic's cache writes a quarter more than reading, or the entry's fourth price), and
     * what it may write. A model with no prices at an API that charges ({@code chargesUnpriced}) at {@code unpriced}, dollars a million
     * tokens read and written; one that costs nothing, 0.
     */
    static long mostMicros(ModelEntries.Entry e, String drive, boolean chargesUnpriced, double[] unpriced, long in, long out) {
        if ((e == null || e.prices() == null) && chargesUnpriced) return Math.round(in * unpriced[0] + out * unpriced[1]);
        if (e == null || e.prices() == null) return 0;
        double[] p = e.prices();
        double read = p[0];
        if (p.length > 3) read = Math.max(read, p[3]);
        else if (Anthropic.is(drive)) read = read * 1.25;
        return Math.round(in * read + out * p[1]);
    }

    /** The most a call with {@code body} to {@code drive} may cost at its entry's prices; 0 for a model that costs nothing. */
    static long mostMicros(String drive, JsonNode body, boolean chargesUnpriced, double[] unpriced) {
        String model = body == null ? "" : body.path("model").asText("");
        return mostMicros(Spend.entryOf(drive, model), drive, chargesUnpriced, unpriced, mostRead(body), mostWritten(body));
    }

    // ---- in a library of one's own: the store beside the ledger ----

    /** The file beside the library's spending ledger that counts its capped months and holds its sends in flight ({@link CapsStore}). */
    static final String FILE = "spend-caps.db";

    /** The library this process serves (its service, or the command that opened it), whose sends the hold counts. */
    static volatile LibraryStore library;

    /** A store open in this process, and the file it was opened on (its identity: a file set aside and made again is another). */
    private record Open(CapsStore store, Object identity) { }
    private static final Map<Path, Open> STORES = new ConcurrentHashMap<>();

    static Path fileOf(LibraryStore lib) { return Layer.textExit(Spend.file(lib).resolveSibling(FILE)); }   // exit, stage 3: SQLite opens it by its text, so every look at it is on that side too

    private static Object identity(Path f) {
        try { BasicFileAttributes a = Files.readAttributes(f, BasicFileAttributes.class); return a.fileKey() != null ? a.fileKey() : a.creationTime(); }
        catch (IOException e) { return null; }
    }

    /**
     * The longest a send under a cap tries the store again while another process writes it, before it is refused (two seconds); a send
     * with no cap on it, and the settling of any send, try once and never wait: what cannot be written at once is kept ({@link #keep}).
     */
    static volatile long BUSY_MS = 2_000;
    /** The pause between two tries of a busy store: outside every monitor of the store, so the process's other sends go on meanwhile. */
    static final long BUSY_PAUSE_MS = 20;

    /**
     * The library's store, opened the first time a send needs it; one this process opened whose file another process set aside since (its
     * identity changed) is opened again on the new file. A file that is not a store fails here ({@link #ask} sets it aside).
     */
    static CapsStore storeOf(LibraryStore lib) throws IOException {
        Path f = fileOf(lib);
        Open o = STORES.get(f);
        if (o != null && Objects.equals(o.identity(), identity(f))) return o.store();
        synchronized (STORES) {
            o = STORES.get(f);
            if (o != null && Objects.equals(o.identity(), identity(f))) return o.store();
            if (o != null) { STORES.remove(f); o.store().close(); forgetSeeds(f); dropKept(lib, "another process set the caps' store aside and made it again"); }
            CapsStore s = CapsStore.open(f);
            STORES.put(f, new Open(s, identity(f)));
            return s;
        }
    }

    /** One step of the store. */
    interface Step<T> { T run(CapsStore s) throws IOException; }

    /**
     * One step of the library's store, the settles this process keeps written first ({@link #flush}); tried again while another process
     * writes the file, for up to {@code boundMs} (0: once), each pause outside every monitor. A file that cannot be read as a store is set
     * aside once and made again. What still fails is thrown: the caller decides (a capped send is refused, an uncapped one goes on).
     */
    static <T> T ask(LibraryStore lib, long boundMs, Step<T> step) throws IOException {
        long end = DriveClient.CLOCK.now() + Math.max(0, boundMs);   // the waits' clock: a test's own moves as it says
        boolean aside = false;
        while (true) {
            try {
                CapsStore s = storeOf(lib);
                try { flush(lib, s); } catch (IOException notNow) { if (unreadable(notNow)) throw notNow; }   // kept as they were: the step goes on
                return step.run(s);
            } catch (IOException e) {
                if (unreadable(e) && !aside) { setAside(lib, e); aside = true; continue; }
                if (!busy(e) || DriveClient.CLOCK.now() >= end) throw e;
            }
            try { DriveClient.CLOCK.sleep(BUSY_PAUSE_MS); } catch (InterruptedException i) { Thread.currentThread().interrupt(); throw new Stopping.Requested(); }
        }
    }

    /** Whether a store's error says another process is writing the file (SQLite's SQLITE_BUSY, "database is locked"): tried again, never set aside. */
    static boolean busy(Throwable e) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            String m = String.valueOf(t.getMessage()).toLowerCase(Locale.ROOT);
            if (m.contains("sqlite_busy") || m.contains("database is locked") || m.contains("sqlite_locked")) return true;
        }
        return false;
    }

    /**
     * Whether a store's error says its file is not a store, or a damaged one (SQLite's "file is not a database", "database disk image is
     * malformed": garbage bytes, a copy torn in the middle of a write): it is set aside and made again. A store that is busy (another
     * process writes it), a disk that is full (SQLITE_FULL) or a file this user may not open (SQLITE_CANTOPEN, SQLITE_READONLY) is not
     * damaged: a capped send is refused for now, an uncapped one goes on, and it heals by itself.
     */
    static boolean unreadable(Throwable e) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            String m = String.valueOf(t.getMessage()).toLowerCase(Locale.ROOT);
            if (m.contains("sqlite_busy") || m.contains("database is locked") || m.contains("sqlite_locked") || m.contains("sqlite_full") || m.contains("sqlite_cantopen") || m.contains("sqlite_readonly")) return false;
            if (m.contains("sqlite_notadb") || m.contains("not a database") || m.contains("sqlite_corrupt") || m.contains("malformed")) return true;
        }
        return false;
    }

    /**
     * Why the store could not be asked, as the log says it: another user of this machine's file (a command once run as them made it), a
     * process writing it, a full disk, or SQLite's own words; the file is named by the caller.
     */
    static String cause(LibraryStore lib, Throwable e) {
        Path f = fileOf(lib);
        try {
            if (Files.exists(f) && (!Files.isReadable(f) || !Files.isWritable(f))) {
                String owner = Files.getOwner(f).getName(), me = System.getProperty("user.name", "");
                return owner.equals(me) ? "this user may not read or write it" : "it belongs to another user of this machine (" + owner + ")";
            }
        } catch (IOException | RuntimeException unseen) { /* SQLite's words below */ }
        if (busy(e)) return "another process is writing it";
        String m = String.valueOf(e.getMessage());
        if (m.toLowerCase(Locale.ROOT).contains("sqlite_full")) return "the disk is full";
        return m;
    }

    /** What the log has said once in this process (one line for each file and cause): a store that cannot be asked is not said at every send. */
    private static final Set<String> SAID = ConcurrentHashMap.newKeySet();

    static void sayOnce(LibraryStore lib, String what, Throwable e) {
        String why = cause(lib, e);
        if (SAID.add(fileOf(lib) + "\n" + what + "\n" + why)) LOG.warn("The caps' store {} could not be asked ({}): {}.", fileOf(lib), why, what);
    }

    /**
     * A store that cannot be read as one is set aside under a dated name (with its -wal and -shm beside it), so a new one is made in its
     * place and seeded from the ledger at its first send; said in the log, once a file, with what that means: what this month's sends had
     * spent that the ledger does not hold yet (work still running) is no longer counted against the caps.
     */
    static void setAside(LibraryStore lib, Throwable why) {
        Path f = fileOf(lib);
        Open open = STORES.remove(f);
        if (open != null) open.store().close();
        forgetSeeds(f);
        dropKept(lib, "the caps' store was set aside and made again");
        String stamp = Instant.now().toString().replace(':', '-');
        for (String end : List.of("", "-wal", "-shm")) {
            Path p = f.resolveSibling(f.getFileName() + end);   // the file beside, in the same world as the store's own
            try { if (Files.exists(p)) Files.move(p, f.resolveSibling(FILE + ".unreadable-" + stamp + end)); } catch (IOException e) { try { Files.deleteIfExists(p); } catch (IOException gone) { /* the open after says */ } }
        }
        LOG.warn("The caps' store {} could not be read as a store ({}); it is set aside as {}.unreadable-{} and made again from the spending ledger. What this month's work still running had spent and the ledger does not hold yet is no longer counted against the caps.", f, why.getMessage(), FILE, stamp);
    }

    /** The library no longer served in this process: what it keeps unwritten is written if it can be (else the log says it is not counted), and its store is closed. */
    static void close(LibraryStore lib) {
        if (lib == null) return;
        Path f = fileOf(lib);
        flushAtEnd(lib, BUSY_MS);
        synchronized (PENDING) { PENDING.remove(f); PENDING_LIB.remove(f); }
        Open o = STORES.remove(f);
        if (o != null) o.store().close();
        forgetSeeds(f);
        if (library == lib) library = null;
    }

    // ---- what could not be written at once: kept in this process, written at its next store call, on a retry, at its end ----

    /**
     * The settles this process could not write at once (the store busy, the disk full), by library: written at the process's next step
     * of the store, every {@link #RETRY_MS} by a retry, and when the process ends in the ordinary way. A send's hold stays out until its
     * settle is written, so the room it holds is at least what it spent. A named gap: a process killed with settles still kept loses them
     * (its holds are freed as an ended holder's, and what those sends cost is never added).
     */
    private static final Map<Path, List<CapsStore.Settle>> PENDING = new HashMap<>();
    private static final Map<Path, LibraryStore> PENDING_LIB = new HashMap<>();
    static volatile long RETRY_MS = 5_000;
    private static ScheduledExecutorService retry;

    /** A settle kept for later; one of a send that held nothing is added to the one before it of the same month, entry and phone. */
    static void keep(LibraryStore lib, CapsStore.Settle st) {
        Path f = fileOf(lib);
        synchronized (PENDING) {
            List<CapsStore.Settle> l = PENDING.computeIfAbsent(f, k -> new ArrayList<>());
            PENDING_LIB.put(f, lib);
            if (st.holdId() == null) {
                for (int i = 0; i < l.size(); i++) {
                    CapsStore.Settle o = l.get(i);
                    if (o.holdId() == null && o.entry().equals(st.entry()) && o.phone().equals(st.phone()) && o.month().equals(st.month())) {
                        l.set(i, new CapsStore.Settle(null, o.entry(), o.phone(), o.month(), o.micros() + st.micros(), Math.max(o.most(), st.most())));
                        return;
                    }
                }
            }
            l.add(st);
        }
        retryLater();
    }

    static int pendingCount(LibraryStore lib) { synchronized (PENDING) { List<CapsStore.Settle> l = PENDING.get(fileOf(lib)); return l == null ? 0 : l.size(); } }

    /** What the kept settles add to a month of an entry ({@code kind} entry) or a phone. */
    private static long pendingMicros(LibraryStore lib, String kind, String name, String month) {
        long n = 0;
        synchronized (PENDING) {
            for (CapsStore.Settle st : PENDING.getOrDefault(fileOf(lib), List.of()))
                if (st.month().equals(month) && name.equals(kind.equals(CapsStore.PHONE) ? st.phone() : st.entry())) n += st.micros();
        }
        return n;
    }

    /**
     * The settles kept for a store that was set aside and made again, dropped (0.8.5): never added to the new file, whose month begins from
     * the ledger, which holds what of their work it holds; one line in the log says how many.
     */
    private static void dropKept(LibraryStore lib, String why) {
        List<CapsStore.Settle> gone;
        synchronized (PENDING) { gone = PENDING.remove(fileOf(lib)); }
        if (gone != null && !gone.isEmpty()) LOG.warn("{}: what {} sends kept in this process cost is not added to the new store {}; its month begins from the spending ledger.", why, gone.size(), fileOf(lib));
    }

    /** The kept settles of the library written in one step, when the store takes them; else they are kept as they were. */
    private static void flush(LibraryStore lib, CapsStore s) throws IOException {
        Path f = fileOf(lib);
        List<CapsStore.Settle> mine;
        synchronized (PENDING) { mine = PENDING.remove(f); }
        if (mine == null || mine.isEmpty()) return;
        try { s.settle(mine); }
        catch (IOException e) { synchronized (PENDING) { PENDING.computeIfAbsent(f, k -> new ArrayList<>()).addAll(0, mine); } throw e; }
    }

    /**
     * The last try at the kept settles, when the library is closed or the process ends in the ordinary way: tried again while another
     * process writes the store, for up to {@code boundMs}; whether nothing is kept any more. {@link #ask} goes on with its step when the
     * kept settles cannot be written, so it cannot be this try: what is still kept here is lost, and the log says how many sends' cost is
     * not counted against the caps, never nothing.
     */
    static boolean flushAtEnd(LibraryStore lib, long boundMs) {
        long end = DriveClient.CLOCK.now() + Math.max(0, boundMs);
        while (pendingCount(lib) > 0) {
            try { flush(lib, storeOf(lib)); }
            catch (IOException | RuntimeException e) {
                boolean again = busy(e) && DriveClient.CLOCK.now() < end;
                if (again) { try { DriveClient.CLOCK.sleep(BUSY_PAUSE_MS); } catch (InterruptedException i) { Thread.currentThread().interrupt(); again = false; } }
                if (!again) { sayOnce(lib, "what " + pendingCount(lib) + " sends cost is not counted against the caps", e); return false; }
            }
        }
        return true;
    }

    /** The retry of the kept settles, every {@link #RETRY_MS}, and the last try when the process ends in the ordinary way. */
    private static synchronized void retryLater() {
        if (retry != null) return;
        retry = Executors.newSingleThreadScheduledExecutor(r -> { Thread t = new Thread(r, "caps-retry"); t.setDaemon(true); return t; });
        retry.scheduleWithFixedDelay(Holds::retryAll, RETRY_MS, RETRY_MS, TimeUnit.MILLISECONDS);
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            for (LibraryStore lib : pendingLibraries()) flushAtEnd(lib, BUSY_MS);
        }, "caps-at-end"));
    }

    private static List<LibraryStore> pendingLibraries() { synchronized (PENDING) { List<LibraryStore> l = new ArrayList<>(); for (Path f : PENDING.keySet()) if (PENDING_LIB.get(f) != null) l.add(PENDING_LIB.get(f)); return l; } }

    /** One try of every library's kept settles, never waiting (the retry's, and a test's). */
    static void retryAll() {
        for (LibraryStore lib : pendingLibraries()) { try { ask(lib, 0, s -> null); } catch (IOException | RuntimeException stillKept) { /* the next try */ } }
    }

    /** The library {@code lib}'s sends are held from now in this process. */
    static void serve(LibraryStore lib) {
        library = lib;
        DriveClient.HOLD = HOLD;
        DriveClient.WAITED_FOR = Holds::waitedFor;   // how long a wait on a node's gate lasted, in the person's words
    }

    /** The person's month now, as the ledger and the store count it: by the machine's zone ({@link Spend#month}). */
    static String month() { return Spend.month(); }

    /** The first day of the person's next month, as a sentence names it ("wait until 1 Dec"): the day the caps of a library of one's own start again. */
    static String nextMonth() { return Chrome.now().dayTime(YearMonth.now(Spend.CLOCK).plusMonths(1).atDay(1).toString()); }

    // ---- whose a send is: only to stop a job ----

    /** The job a send is part of, and the phone its work came from ("" for none of either): only for stopping the job at a cap; never part of the count. */
    record Work(String job, String phone) { }

    /** The research runs going in this process, by their count: what job each is and what phone it came from, for every thread of the run. */
    private static final Map<long[], Work> RUNS = Collections.synchronizedMap(new IdentityHashMap<>());

    /** A job's research run starts counting into {@code count}: its sends, on every thread of it, are the job's. */
    static void runStarts(long[] count, String job, String phone) { if (count != null) RUNS.put(count, new Work(job == null ? "" : job, phone == null ? "" : phone)); }

    static void runEnds(long[] count) { if (count != null) RUNS.remove(count); }

    /** Whose this thread's send is: a job's research run (on any of its threads), or the work this thread does (its purse). */
    static Work here() {
        long[] acc = DriveClient.counting();
        String phone = Spend.PHONE.get() == null ? "" : Spend.PHONE.get();
        if (acc != null) { Work w = RUNS.get(acc); if (w != null) return w; }
        DriveClient.Purse p = DriveClient.purse();
        return new Work(p instanceof SpendPurse sp ? sp.jobId() : "", phone);
    }

    /**
     * Told of a send a cap refused that is part of a job: a job of a kind that keeps its work and is running stops after it, its work kept,
     * for that sentence, and the answer is yes; no for any other (a nightly round, a job that begins again). The service sets it.
     */
    static volatile BiPredicate<String, String> CAP_JOB = (job, said) -> false;

    /** What is written for the hold, so a test can see it: which cap, the figures, the sentence. */
    record Refusal(String cap, String name, long capMicros, long spentMicros, long mostMicros, String said) { }

    /** The caps' hold of a library of one's own, set when a library is served or opened by a command. */
    static final DriveClient.Hold HOLD = new DriveClient.Hold() {
        @Override public DriveClient.Room before(String drive, String model, String sent, Duration limit) { return Holds.before(library, drive, model, sent, limit); }
        @Override public String creditOut(String drive, String model) { return Holds.creditOut(drive, model); }
    };

    /** A model entry's cap in millionths, -1 when it has none or counts nothing (no prices). */
    static long entryCap(ModelEntries.Entry e) { return e != null && e.cap() > 0 && e.prices() != null ? Math.round(e.cap() * 1_000_000) : -1; }

    /** A phone's cap on paid models in millionths for a send on {@code e}, -1 when none holds (no limit, a model of the person's own). */
    static long phoneCap(Phones.Phone ph, ModelEntries.Entry e) { return ph != null && ph.cap() >= 0 && e != null && PhoneRules.paid(e) ? Math.round(ph.cap() * 1_000_000) : -1; }

    static long micros(double dollars) { return Math.round(dollars * 1_000_000); }

    /** The ledger a month's count would begin from cannot be read: a capped send is not made; one with no cap goes on, uncounted. */
    static final class LedgerUnread extends IOException { LedgerUnread(Path f) { super("the spending ledger " + f + " cannot be read"); } }

    /** The (file, month, entry or phone) this process knows are seeded: a send of a month already begun reads no seed again. */
    private static final Set<String> SEEDED = ConcurrentHashMap.newKeySet();

    private static String seedKey(LibraryStore lib, String kind, String name, String month) { return fileOf(lib) + "\n" + month + "\n" + kind + "\n" + name; }

    private static void forgetSeeds(Path f) { SEEDED.removeIf(k -> k.startsWith(f + "\n")); }

    private static boolean known(LibraryStore lib, String kind, String name, String month) { return name.isEmpty() || SEEDED.contains(seedKey(lib, kind, name, month)); }

    /** Whether the month of an entry or a phone is seeded, as this process knows it or the store says. */
    private static boolean seeded(LibraryStore lib, CapsStore s, String kind, String name, String month) throws IOException {
        if (name.isEmpty() || SEEDED.contains(seedKey(lib, kind, name, month))) return true;
        if (!s.month(kind, name, month).seeded()) return false;
        SEEDED.add(seedKey(lib, kind, name, month));
        return true;
    }

    /**
     * The month's seeds for the entry and the phone a send counts against, when the store has none for this month yet: what the ledger held
     * of each, read here, before the store's step and outside any step of it (the lock rule), and written once.
     */
    private static void seed(LibraryStore lib, CapsStore s, String entry, String phone, String month) throws IOException {
        for (String[] k : new String[][]{{CapsStore.ENTRY, entry}, {CapsStore.PHONE, phone}}) {
            if (seeded(lib, s, k[0], k[1], month)) continue;
            if (Spend.unread(lib)) throw new LedgerUnread(Spend.file(lib));   // never a month begun at nothing
            long ledger = micros(k[0].equals(CapsStore.ENTRY) ? Spend.monthTotal(lib, k[1], month) : Spend.phoneMonth(lib, k[1], month));
            s.seed(k[0], k[1], month, ledger);
            SEEDED.add(seedKey(lib, k[0], k[1], month));
        }
    }

    /** The seeds of a month an uncapped send found unbegun, read and written away from any send (the retry's thread). */
    private static void seedLater(LibraryStore lib, String entry, String phone, String month) {
        retryLater();
        retry.execute(() -> { try { ask(lib, 0, s -> { seed(lib, s, entry, phone, month); return null; }); } catch (IOException | RuntimeException e) { sayOnce(lib, "a month's count could not begin", e); } });
    }

    static final String STORE_REFUSED = "The library could not check its spending caps just now, so the call was not made. Ask again in a minute.";

    /**
     * The room for one send of a library of one's own: the most it may cost put aside against the month of its model entry and of the phone
     * its work came from, in the library's store; nothing held for a model that costs nothing, nor when no cap applies and the library has no
     * store. Throws the sentence the person reads when its most would pass a cap, having told the job it stops ({@link #CAP_JOB}). Under an
     * account service nothing is held here: the node's gate holds every send.
     *
     * <p>A send with no cap on it is never refused and never held up by the store: it asks the store once and never waits, and whatever
     * fails, it goes on. Its cost is added when its month is seeded; in a month whose count has not begun, the count is begun away from
     * the send (from the ledger, which then holds this send once its line is written) and this send is not added to it. A send under a cap
     * that cannot be checked within {@link #BUSY_MS} is refused, and the log names the file and why.
     */
    static DriveClient.Room before(LibraryStore lib, String drive, String model, String sent, Duration limit) {
        if (lib == null || Hosted.on(lib)) return DriveClient.NO_ROOM_NEEDED;
        ModelEntries.Entry e = Spend.entryOf(drive, model == null ? "" : model);
        if (e == null || e.prices() == null) return DriveClient.NO_ROOM_NEEDED;   // a model with no prices costs nothing the caps count
        Work w = here();
        Phones.Phone ph = null;
        if (!w.phone().isEmpty()) { try { ph = Phones.get(w.phone()); } catch (IOException unread) { ph = null; } }
        long eCap = entryCap(e), pCap = phoneCap(ph, e);
        boolean capped = eCap >= 0 || pCap >= 0;
        if (!capped && !Files.exists(fileOf(lib))) return DriveClient.NO_ROOM_NEEDED;   // no cap, and never one: nothing kept
        JsonNode body;
        try { body = M.readTree(sent == null ? "" : sent); } catch (IOException | RuntimeException notJson) { body = M.createObjectNode(); }
        long most = mostMicros(e, drive, false, null, mostRead(body), mostWritten(body));
        String entry = e.name(), phone = ph != null && PhoneRules.paid(e) ? ph.id() : "", month = month();
        long until = System.currentTimeMillis() + (limit == null ? 0 : limit.toMillis());   // a moment on the wall, read by other processes when they free holds
        if (!capped) {
            boolean begun = known(lib, CapsStore.ENTRY, entry, month) && known(lib, CapsStore.PHONE, phone, month);   // a month this process knows begun: no store call before the send
            try { if (!begun) begun = ask(lib, 0, s -> seeded(lib, s, CapsStore.ENTRY, entry, month) && seeded(lib, s, CapsStore.PHONE, phone, month)); }
            catch (IOException | RuntimeException ex) { sayOnce(lib, "a send with no cap on it went on, and is not counted", ex); return DriveClient.NO_ROOM_NEEDED; }
            if (!begun) { seedLater(lib, entry, phone, month); return DriveClient.NO_ROOM_NEEDED; }
            return new Settles(lib, null, e, drive, entry, phone, month, most, body);
        }
        String r;
        try { r = ask(lib, BUSY_MS, s -> { seed(lib, s, entry, phone, month); return s.reserve(entry, eCap, phone, pCap, most, month, until); }); }
        catch (IOException ex) {
            sayOnce(lib, "a send under a cap is not made while it cannot be checked", ex);
            throw new Gated.Refused(Pages.t(STORE_REFUSED), null, Gated.Refused.STORE);
        }
        if (r.startsWith("!")) {
            Refusal no = refusal(lib, r, e, ph, w, most, false);
            if (!w.job().isEmpty() && !PROBING.get()) {
                Refusal run = refusal(lib, r, e, ph, w, most, true);
                // the job's run stops after this send, its work kept, and the sentence says how to go on; a run none of whose steps ran yet
                // does not start, and says why with the two figures; which cap stopped it is kept for its resume (Jobs.capStopped)
                if (CAP_JOB.test(w.job(), run.said() + "\n" + notStarted(no, phone(r)) + "\n" + most + "\n" + (phone(r) ? "phone:" + phone : "entry:" + entry))) no = run;
            }
            LAST.set(no);
            throw new Gated.Refused(no.said(), null, Gated.Refused.CAP);
        }
        if (r.startsWith("~")) {
            boolean onPhone = phone(r);
            String name = onPhone ? Pages.t("the phone {0}", ph.name()) : entry;
            long cap = onPhone ? pCap : eCap, spent = onPhone ? spentForPhone(lib, ph.id()) : spentForEntry(lib, entry);
            return new DriveClient.Room() {
                @Override public boolean now() { return false; }
                @Override public String waitedSaid(long waitedMs) { return Pages.t(WAITED, waitedFor(waitedMs), name, Caps.dollarsUp(spent), Caps.dollars(cap)); }
                @Override public String personSaid() { return Pages.t(PERSON_WAITED, name); }
                @Override public void settle(int status, String received, String type, boolean reached) { }
            };
        }
        return new Settles(lib, r, e, drive, entry, phone, month, most, body);
    }

    /**
     * A send's room that settles it: its hold (null when it took none) given back in the same step as what it cost is added to its month.
     * The step is tried once and never waited for: when the store cannot take it now, it is kept ({@link #keep}) and the answer goes back
     * at once. A send that never left the machine ({@code reached} false: a stop asked before it went, the library's gate shut, a slot wait
     * ended) gives its hold back at nothing.
     */
    private record Settles(LibraryStore lib, String holdId, ModelEntries.Entry e, String drive, String entry, String phone, String month, long most, JsonNode sent) implements DriveClient.Room {
        @Override public boolean now() { return true; }
        @Override public void settle(int status, String received, String type, boolean reached) {
            long cost = !reached || status >= 400 ? 0 : costOf(e, drive, sent, received, type);
            CapsStore.Settle st = new CapsStore.Settle(holdId, entry, phone, month, cost, most);
            try { ask(lib, 0, s -> { s.settle(List.of(st)); return null; }); }
            catch (IOException | RuntimeException ex) { keep(lib, st); sayOnce(lib, "what a send cost is kept in this process until the store takes it", ex); }
            finally { DriveClient.givenBack(); }
        }
    }

    /**
     * What one send cost at its entry's prices: by the usage its answer says (OpenAI's, Anthropic's, the Responses API's, Bedrock's, a
     * stream's last piece), else worked out from what was sent ({@link #mostRead}) and what came back ({@link #textTokens} of it): a send
     * that reached the server is never counted at nothing. What an answer that says nothing really cost is a named gap.
     */
    static long costOf(ModelEntries.Entry e, String drive, JsonNode sent, String received, String type) {
        byte[] r = received == null ? new byte[0] : received.getBytes(StandardCharsets.UTF_8);
        long[] t = NodeGates.usage(r, type == null ? "" : type);
        if (t == null) t = bedrockUsage(received);
        // no usage said (a stream that broke, a host that reports none): what was sent at its most read, and what came back by its text (a
        // stream's pieces: the words in them; any piece that cannot be read, as it came). A named gap: what such a send really cost
        if (t == null) t = new long[]{mostRead(sent), 0, textTokens(textOf(received == null ? "" : received, type == null ? "" : type)), 0};
        double[] p = e.prices();
        return p == null ? 0 : Math.round(e.cost(t[0], t[1], t[2], t.length > 3 ? t[3] : 0) * 1_000_000);
    }

    /** The text an answer brought: a stream's pieces (their words, thinking and tool calls' arguments), else the answer as it came. */
    static String textOf(String received, String type) {
        if (!type.contains("event-stream") && !received.startsWith("data:")) return received;
        StringBuilder b = new StringBuilder();
        for (String line : received.split("\n")) {
            if (!line.startsWith("data:")) continue;
            String d = line.substring(5).strip();
            if (d.isEmpty() || d.equals("[DONE]")) continue;
            try {
                JsonNode delta = M.readTree(d).path("choices").path(0).path("delta");
                b.append(delta.path("content").asText("")).append(delta.path("reasoning_content").asText("")).append(delta.path("reasoning").asText(""));
                for (JsonNode c : delta.path("tool_calls")) b.append(c.path("function").path("name").asText("")).append(c.path("function").path("arguments").asText(""));
            } catch (IOException | RuntimeException halfALine) { b.append(d); }
        }
        return b.toString();
    }

    /** Bedrock's usage ({@code usage.inputTokens}, {@code outputTokens}); null when the answer is not of that shape. */
    static long[] bedrockUsage(String received) {
        try {
            JsonNode u = M.readTree(received == null ? "" : received).path("usage");
            if (!u.path("inputTokens").canConvertToLong() && !u.path("outputTokens").canConvertToLong()) return null;
            return new long[]{u.path("inputTokens").asLong(0), u.path("cacheReadInputTokens").asLong(0), u.path("outputTokens").asLong(0), u.path("cacheWriteInputTokens").asLong(0)};
        } catch (IOException | RuntimeException e) { return null; }
    }

    /** A month of the store as it stands, what this process keeps unwritten added; null when the library has no store or it cannot be read now. */
    private static CapsStore.Month storeMonth(LibraryStore lib, String kind, String name) {
        if (!Files.exists(fileOf(lib))) return null;
        String month = month();
        try {
            CapsStore.Month m = ask(lib, 0, s -> s.month(kind, name, month));
            return new CapsStore.Month(m.seeded(), m.spent() + pendingMicros(lib, kind, name, month), m.holding(), m.largestMost());
        } catch (IOException | RuntimeException e) { return null; }
    }

    /** What was spent this month against a model entry's cap, as the cap counts it: the store's figure; the ledger's when the library has no store or it cannot be read. */
    static long spentForEntry(LibraryStore lib, String entry) {
        CapsStore.Month m = storeMonth(lib, CapsStore.ENTRY, entry);
        return m != null && m.seeded() ? m.spent() : micros(Spend.monthTotal(lib, entry));
    }

    /** The same for a phone. */
    static long spentForPhone(LibraryStore lib, String phone) {
        CapsStore.Month m = storeMonth(lib, CapsStore.PHONE, phone);
        return m != null && m.seeded() ? m.spent() : micros(Spend.phoneMonth(lib, phone));
    }

    /**
     * What a phone spent this month, in dollars, as a person is told it: with a cap, the cap's own figure (the store's, rounded up to the
     * cent, as every cap sentence rounds what was spent); with no limit, the ledger's, as before 0.8.5.
     */
    static double phoneMonthSaid(LibraryStore lib, Phones.Phone p) {
        if (p.cap() < 0) return Spend.phoneMonth(lib, p.id());
        return Math.ceil(spentForPhone(lib, p.id()) / 10_000.0) / 100.0;
    }

    /** The largest most a send on the entry held this month: what one step of a run on it may cost, as the store saw it (0 when none). */
    static long largestMost(LibraryStore lib, String entry) {
        CapsStore.Month m = storeMonth(lib, CapsStore.ENTRY, entry);
        return m == null ? 0 : m.largestMost();
    }

    static final String CREDIT_RUN = "Stopped: {0} says the account has no credit left. It kept its work. To go on, top up the account, then resume it: researchzosho jobs {1} --resume.";
    static final String CREDIT_CALL = "{0} says the account has no credit left, so this step was not made. Top up the account and ask again.";
    static final String CREDIT_NOT_STARTED = "Not started: {0} says the account has no credit left. Top up the account, then ask again.";

    /**
     * The provider of {@code drive} says its account has no credit left, in the middle of a run (0.8.5): a job's run stops as at a cap, its
     * work kept, and resumes after a top-up; a chat turn or another call is told so. Under an account service too: it is the provider's.
     */
    static String creditOut(String drive, String model) {
        ModelEntries.Entry e = Spend.entryOf(drive, model == null ? "" : model);
        String who = e != null ? ProviderLeft.name(e) : DriveClient.openRouter(drive) ? "OpenRouter" : DriveClient.hostOf(drive);
        Work w = here();
        if (!w.job().isEmpty()) {
            String run = Pages.t(CREDIT_RUN, who, w.job());
            if (CAP_JOB.test(w.job(), run + "\n" + Pages.t(CREDIT_NOT_STARTED, who) + "\n-1\nprovider:" + who)) return run;
        }
        return Pages.t(CREDIT_CALL, who);
    }

    // ---- what the person reads ----

    static final String RUN_AT_ENTRY_CAP = "Stopped at the monthly cap of {0}: {1} spent of {2}, and its next step could cost up to {3}. It kept its work. To go on, raise the cap (researchzosho models set {0} --cap <dollars>) or wait until {4}, then resume it: researchzosho jobs {5} --resume.";
    static final String RUN_AT_PHONE_CAP = "Stopped at the monthly cap of the phone {0}: {1} spent of {2} on paid models, and its next step could cost up to {3}. It kept its work. To go on, raise the phone's cap (researchzosho phone cap {0} <dollars>) or wait until {4}, then resume it: researchzosho jobs {5} --resume.";
    static final String CALL_AT_ENTRY_CAP = "{0} has reached its monthly cap: {1} spent of {2}, and this step could cost up to {3}. Raise the cap (researchzosho models set {0} --cap <dollars>), wait until {4}, or ask with another model.";
    static final String CALL_AT_PHONE_CAP = "The phone {0} has reached its monthly cap: {1} spent of {2} on paid models, and this step could cost up to {3}. It starts again on {4}, or sooner if the cap is raised.";
    static final String WAITED = "This step waited {0} for other steps of the same work to finish, so that together they stay within the cap of {1} ({2} spent of {3}), and was not made.";
    static final String PERSON_WAITED = "Other work of this library is using what is left under the cap of {0} just now, so this answer was not made. Ask again in a minute.";

    /** How long a send waited for room, as a person reads it: "40 seconds", "10 minutes". */
    static String waitedFor(long ms) {
        long sec = Math.max(1, Math.round(ms / 1000.0));
        return sec < 120 ? Pages.n(sec, "{0} second", "{0} seconds") : Pages.n(Math.round(sec / 60.0), "{0} minute", "{0} minutes");
    }

    static final String NOT_STARTED_ENTRY = "Not started: one step of this run could cost up to {0}, and {1} has {2} left of its {3} cap this month. To run it, raise the cap (researchzosho models set {1} --cap <dollars>) or ask with another model.";
    static final String NOT_STARTED_PHONE = "Not started: one step of this run could cost up to {0}, and the phone {1} has {2} left of its {3} cap this month on paid models. To run it, raise the phone's cap (researchzosho phone cap {1} <dollars>) or ask with a model of your own.";

    private static boolean phone(String answer) { return answer.endsWith("phone"); }

    /** What a run none of whose steps ran is told when a cap stops its first: it does not start, with what one step could cost and what is left. */
    static String notStarted(Refusal no, boolean phone) {
        String most = Caps.dollarsUp(no.mostMicros()), left = Caps.dollarsDown(Math.max(0, no.capMicros() - no.spentMicros())), cap = Caps.dollars(no.capMicros());
        return phone ? Pages.t(NOT_STARTED_PHONE, most, no.name(), left, cap) : Pages.t(NOT_STARTED_ENTRY, most, no.name(), left, cap);
    }

    /**
     * Whether this thread's send is the pre-run probe ({@code Crews.driveState}): a cap that refuses it says no to the probe alone, and the
     * job is not stopped; the run's first real step is what stops it, with its own figures.
     */
    static final ThreadLocal<Boolean> PROBING = ThreadLocal.withInitial(() -> false);

    /** The last refusal on this thread: a test reads its figures. */
    static final ThreadLocal<Refusal> LAST = new ThreadLocal<>();

    /**
     * The sentence and the figures for a call the store refused: a cap its most would pass; {@code run}: the call is a job's that stops at
     * it, its work kept, and resumes.
     */
    static Refusal refusal(LibraryStore lib, String answer, ModelEntries.Entry e, Phones.Phone ph, Work w, long most, boolean run) {
        boolean phone = answer.endsWith("phone");
        String name = phone ? ph.name() : e.name();
        long cap = phone ? phoneCap(ph, e) : entryCap(e);
        long spent = phone ? spentForPhone(lib, ph.id()) : spentForEntry(lib, e.name());
        String when = nextMonth(), job = w.job();
        String said;
        // what was spent is rounded up to the cent, and what is left down: the figures never read as room that is not there
        if (run && phone) said = Pages.t(RUN_AT_PHONE_CAP, name, Caps.dollarsUp(spent), Caps.dollars(cap), Caps.dollarsUp(most), when, job);
        else if (run) said = Pages.t(RUN_AT_ENTRY_CAP, name, Caps.dollarsUp(spent), Caps.dollars(cap), Caps.dollarsUp(most), when, job);
        else if (phone) said = Pages.t(CALL_AT_PHONE_CAP, name, Caps.dollarsUp(spent), Caps.dollars(cap), Caps.dollarsUp(most), when);
        else said = Pages.t(CALL_AT_ENTRY_CAP, name, Caps.dollarsUp(spent), Caps.dollars(cap), Caps.dollarsUp(most), when);
        return new Refusal(phone ? "phone" : "entry", name, cap, spent, most, said);
    }

    static final String RESUME_AT_ENTRY_CAP = "{0} has spent {1} of its {2} cap this month, and the run's next step could cost up to {3}, so it cannot go on yet. Raise the cap (researchzosho models set {0} --cap <dollars>) or wait until {4}, then resume it.";
    static final String RESUME_AT_PHONE_CAP = "The phone {0} has spent {1} of its {2} cap this month on paid models, and the run's next step could cost up to {3}, so it cannot go on yet. Raise the phone's cap (researchzosho phone cap {0} <dollars>) or wait until {4}, then resume it.";

    /**
     * Why a run a cap stopped cannot be resumed yet, in a library of one's own: the cap that stopped it ({@code cap}, kept on the job when
     * it stopped: "entry:<name>" or "phone:<id>"; the provider's or none known: nothing of ours to wait for) has no room left this month for
     * the step it stopped before ({@code next}, what that step could cost; -1 when it is not known: then no room means the cap spent); null
     * when it may go on. The resume is refused with it, and the run waits as it was.
     */
    static String stillAtCap(LibraryStore lib, String cap, long next) {
        if (lib == null || Hosted.on(lib) || cap == null) return null;
        long need = Math.max(0, next);
        if (cap.startsWith("entry:")) {
            ModelEntries.Entry e = ModelEntries.get(cap.substring(6));
            long c = entryCap(e);
            if (c < 0) return null;
            long spent = spentForEntry(lib, e.name());
            return spent + need > c || spent >= c ? Pages.t(RESUME_AT_ENTRY_CAP, e.name(), Caps.dollarsUp(spent), Caps.dollars(c), Caps.dollarsUp(need), nextMonth()) : null;
        }
        if (cap.startsWith("phone:")) {
            Phones.Phone ph;
            try { ph = Phones.get(cap.substring(6)); } catch (IOException unread) { ph = null; }
            if (ph == null || ph.cap() < 0) return null;
            long c = Math.round(ph.cap() * 1_000_000), spent = spentForPhone(lib, ph.id());
            return spent + need > c || spent >= c ? Pages.t(RESUME_AT_PHONE_CAP, ph.name(), Caps.dollarsUp(spent), Caps.dollars(c), Caps.dollarsUp(need), nextMonth()) : null;
        }
        return null;
    }

    /**
     * The sentence for work that does not start because its named model {@code e} has reached its monthly cap: what it has spent (the cap's
     * own figure, rounded up as every cap sentence rounds what was spent), the cap, {@code notStarted}, and what to do. Null when it has
     * no cap or is under it.
     */
    static String capReached(LibraryStore lib, ModelEntries.Entry e, String notStarted) {
        if (e == null || e.cap() <= 0) return null;
        long spent = spentForEntry(lib, e.name());
        if (spent < micros(e.cap())) return null;
        return "The model " + e.name() + " has spent " + Caps.dollarsUp(spent) + " this month against its cap of " + Spend.dollars(e.cap()) + ". " + notStarted
                + " Raise the cap (researchzosho models set " + e.name() + " --cap <dollars>) or ask again with another model.";
    }

    // ---- what a person is told before a run starts ----

    static final String BEFORE_EXPECT = "This run is expected to cost about {0} on {1}.";
    static final String BEFORE_LEFT = "Left this month under the cap of {0}: {1} of {2}.";
    static final String BEFORE_LEFT_PHONE = "Left this month under the cap of the phone {0}: {1} of {2}.";
    static final String BEFORE_NO_START = "One step of it can cost up to {0}, and {1} is left under the cap of {2}: it will not start until the cap is raised or the month turns.";
    static final String BEFORE_FIRST_STEP = "One step of it can cost up to {0}, and {1} is left under the cap of {2}: it may stop at its first paid step.";

    /**
     * The least one step of a research run on {@code e} costs at most: its fixed instructions (some 2,000 tokens) read and the least room a
     * turn gives its answer (256 tokens) written, at the entry's prices. A floor, never more than a real step's most.
     */
    static long stepFloor(ModelEntries.Entry e) { return mostMicros(e, e.drive(), false, null, 2_000, 256); }
    static final String BEFORE_OVER = "That is more than is left: the run stops when the cap is reached, keeps its work, and can be resumed once the cap is raised or the month turns.";

    static final String BEFORE_PROVIDER = "{0} says {1} is left on this key, of its limit of {2}.";
    static final String BEFORE_PROVIDER_OVER = "That is more than is left on the key: the run stops when the account runs out, keeps its work, and can be resumed after a top-up.";

    /** One limit a run's cost meets: what is left under it, the line that says so, what is said when the run is expected to cost more, its name in a sentence, and whether it is ours (a cap) or the provider's. */
    record Limit(long left, String line, String over, String name, boolean ours) { }

    /**
     * What a person is told before a research run on {@code entryName} (a named model, {@link Auto#NAME}, or "" for the library's model)
     * starts, in a library of one's own: what it is expected to cost ({@link Auto#candidate}: this library's own average for that model, else
     * a typical run at the entry's prices); what is left this month under each cap that applies (the model entry's, the phone's it comes
     * from) and on the key at the provider when the provider says ({@link ProviderLeft}), the smallest first; and, when the expectation is
     * more than the smallest, what happens at that limit: the run stops there, keeps its work and can be resumed. One sentence after
     * another, never two paragraphs. Null for a model that costs nothing: a run on it says nothing of money. Information, not a question:
     * the run is filed as it would be. {@code owner}: the library's owner asks, who alone is told the provider's figure (and only then is
     * the provider asked); "said" is the owner's sentence, "kept" the one without it, which the job keeps and anyone else is shown.
     */
    static ObjectNode beforeRun(LibraryStore lib, String entryName, boolean quick, String phoneId) { return beforeRun(lib, entryName, quick, phoneId, false); }

    static ObjectNode beforeRun(LibraryStore lib, String entryName, boolean quick, String phoneId, boolean owner) {
        if (lib == null || Hosted.on(lib)) return null;
        ModelEntries.Entry e;
        boolean auto = Auto.NAME.equalsIgnoreCase(entryName == null ? "" : entryName);
        try { e = auto ? Auto.choose(lib, Auto.Job.research(quick)).entry() : entryName == null || entryName.isBlank() || entryName.equals(ModelEntries.DEFAULT) ? ModelEntries.defaultEntry() : ModelEntries.get(entryName); }
        catch (RuntimeException ex) { return null; }
        if (e == null) return null;
        Auto.Candidate c = Auto.candidate(lib, e, Auto.Job.research(quick));
        if (c.free() || c.dollars() <= 0) return null;
        long expected = micros(c.dollars());
        ObjectNode o = M.createObjectNode();
        o.put("model", e.name()); o.put("expected_dollars", Math.round(c.dollars() * 100) / 100.0); o.put("best_judgement", auto);
        ArrayNode caps = o.putArray("caps");
        List<Limit> limits = new ArrayList<>();
        long cap = entryCap(e);
        if (cap >= 0) {
            long spent = spentForEntry(lib, e.name()), left = Math.max(0, cap - spent);
            caps.addObject().put("cap", "model").put("name", e.name()).put("cap_dollars", cap / 1e6).put("spent_dollars", spent / 1e6).put("left_dollars", left / 1e6);
            limits.add(new Limit(left, Pages.t(BEFORE_LEFT, e.name(), Caps.dollarsDown(left), Caps.dollars(cap)), Pages.t(BEFORE_OVER), e.name(), true));
        }
        Phones.Phone ph = null;
        if (phoneId != null && !phoneId.isEmpty()) { try { ph = Phones.get(phoneId); } catch (IOException unread) { ph = null; } }
        long pcap = phoneCap(ph, e);
        if (pcap >= 0) {
            long spent = spentForPhone(lib, ph.id()), left = Math.max(0, pcap - spent);
            caps.addObject().put("cap", "phone").put("name", ph.name()).put("cap_dollars", pcap / 1e6).put("spent_dollars", spent / 1e6).put("left_dollars", left / 1e6);
            limits.add(new Limit(left, Pages.t(BEFORE_LEFT_PHONE, ph.name(), Caps.dollarsDown(left), Caps.dollars(pcap)), Pages.t(BEFORE_OVER), Pages.t("the phone {0}", ph.name()), true));
        }
        ProviderLeft.Left provider = owner ? ProviderLeft.of(e) : null;   // what the provider says is left on the key, when it says (OpenRouter's key address): the owner's alone
        if (provider != null) {
            caps.addObject().put("cap", "provider").put("name", ProviderLeft.name(e)).put("cap_dollars", provider.limit() / 1e6).put("left_dollars", provider.remaining() / 1e6);
            limits.add(new Limit(provider.remaining(), Pages.t(BEFORE_PROVIDER, ProviderLeft.name(e), Caps.dollarsDown(provider.remaining()), Caps.dollars(provider.limit())), Pages.t(BEFORE_PROVIDER_OVER), ProviderLeft.name(e), false));
        }
        limits.sort(Comparator.comparingLong(Limit::left));   // the nearest limit first
        // one step's most against what is left under the nearest cap of ours: the floor (certain) or the largest a step held this month
        long floor = stepFloor(e), step = Math.max(floor, largestMost(lib, e.name()));
        o.put("step_most_dollars", step / 1e6);
        String said = sentence(limits, expected, e, floor, step, true), kept = sentence(limits, expected, e, floor, step, false);
        o.put("more_than_left", !limits.isEmpty() && expected > limits.get(0).left());
        o.put("said", said);   // the owner's, in the answer to the start: with the provider's word on the key
        o.put("kept", kept);   // what the job keeps and a phone or another reader is shown: without it
        return o;
    }

    /**
     * Whether who asks may change the library's settings (its keys among them), the one who is told the provider's word on the key: the
     * person at the terminal; a program on the machine, the web page where no sign-in is asked, and a reader the library lists with write,
     * as the settings let them; never a phone, nor a reader who may only read, nor under a service anyone but the library's keeper.
     */
    static boolean ownerAsks(LibraryStore lib, Patrons.Patron patron, boolean phone) {
        if (phone || patron == null || !PhoneRules.phoneId(patron).isEmpty()) return false;
        try { Patrons.check(lib, patron, Patrons.Level.write); } catch (IOException | RuntimeException mayNot) { return false; }
        return !Hosted.on(lib) || Hosted.keeper(lib, patron);
    }

    /** The told-beforehand figures as anyone but the owner sees them and the job keeps them: without the provider's word on the key. */
    static ObjectNode forReaders(ObjectNode cost) {
        if (cost == null) return null;
        ObjectNode o = cost.deepCopy();
        o.put("said", cost.path("kept").asText(""));
        o.remove("kept");
        ArrayNode caps = o.putArray("caps");
        for (JsonNode c : cost.path("caps")) if (!"provider".equals(c.path("cap").asText())) caps.add(c);
        return o;
    }

    /** The told-beforehand sentence: what the run is expected to cost, each limit's line the nearest first, and what happens at the nearest. */
    private static String sentence(List<Limit> all, long expected, ModelEntries.Entry e, long floor, long step, boolean provider) {
        List<Limit> limits = all.stream().filter(l -> provider || l.ours()).toList();
        List<String> lines = new ArrayList<>();
        lines.add(Pages.t(BEFORE_EXPECT, Caps.dollars(expected), e.name()));
        for (Limit l : limits) lines.add(l.line());
        Limit ours = limits.stream().filter(Limit::ours).findFirst().orElse(null);
        if (ours != null && ours.left() < floor) lines.add(Pages.t(BEFORE_NO_START, Caps.dollarsUp(floor), Caps.dollarsDown(ours.left()), ours.name()));
        else if (ours != null && ours.left() < step) lines.add(Pages.t(BEFORE_FIRST_STEP, Caps.dollarsUp(step), Caps.dollarsDown(ours.left()), ours.name()));
        else if (!limits.isEmpty() && expected > limits.get(0).left()) lines.add(limits.get(0).over());
        return String.join(" ", lines);
    }

}
