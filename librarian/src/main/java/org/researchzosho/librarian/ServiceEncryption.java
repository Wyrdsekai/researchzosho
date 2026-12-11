package org.researchzosho.librarian;

import com.fasterxml.jackson.databind.node.ObjectNode;
import org.researchzosho.Config;
import org.researchzosho.files.Conversion;
import org.researchzosho.files.Keys;
import org.researchzosho.files.Layer;
import org.researchzosho.files.LibraryKey;
import org.researchzosho.files.MasterKey;
import org.researchzosho.files.RootRecord;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.Closeable;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.function.LongSupplier;
import java.util.function.Predicate;

/**
 * A library under an account service encrypted or opened again in place (stage 4b), as the service's setting accounts_encryption and the
 * keeper's own choice say:
 *
 * <pre>
 *   value     keeper turns it on            keeper turns it off            a plain library made before
 *   off       refused                       opened at its next idle time   stays plain
 *   optional  encrypted at next idle time   opened at its next idle time   stays plain
 *   default   (already the default)         opened at its next idle time   encrypted at its next idle time
 *   required  (already on)                  refused                        encrypted at its next idle time
 * </pre>
 *
 * A library is never opened again but on its keeper's word. A change of the setting is read at each look: what a library should be is
 * worked out from the value, the keeper's choice and what it is now. A conversion runs on the node whose disk holds the library, once it is
 * asleep (stopped, its copy brought up to date, its lease given back), one at a time, never while work of its is due; meanwhile the library
 * is out of service as {@code converting}, and every request for it is told how far it has come.
 */
final class ServiceEncryption {
    private ServiceEncryption() { }

    private static final Logger LOG = LoggerFactory.getLogger(ServiceEncryption.class);

    /** Said to a library's process its service starts: the service's accounts_encryption, so its keeper is told what the service allows. */
    static final String SERVICE_VALUE = "RESEARCHZOSHO_SERVICE_ENCRYPTION";

    /** In a library's process: its keeper's choice not yet carried to the service, sent with its next answer to its node (Held). */
    private static final AtomicReference<String> ASKED = new AtomicReference<>();
    /** In the library's own settings folder under the service: its keeper's choice written down, for its node to carry to the store even when the library's process has ended. */
    static final String ASKED_FILE = "encryption-asked";
    /** A keeper's earlier "off" the service set aside when it began to encrypt every library: the keeper's page says so. */
    static final String CLEARED = "cleared";
    /** A library nobody has used for this long is put to sleep and converted, whatever the sleep setting says (sleep turned off too). */
    static volatile long IDLE_MS = 10 * 60_000L;   // a test shortens it
    /** A conversion that stopped before it began, for something a person must put right, is tried again by itself this long after. */
    static final long RETRY_MS = 24 * 60 * 60_000L;
    /** The clock a stopped conversion's next try is told by (a test's own makes a day pass). */
    static volatile LongSupplier CLOCK = System::currentTimeMillis;

    /** The service's value as its library's process was told it; off when it was not. */
    static String serviceValue() {
        String v = Config.get(SERVICE_VALUE);
        return v == null || v.isBlank() ? Encryption.OFF : v.strip().toLowerCase(Locale.ROOT);
    }

    // ---- the table ----

    /**
     * Which way a library should be converted: encrypted, opened, or neither (null), by the service's {@code value}, its keeper's
     * {@code choice} ("" none, "on", "off") and whether it is {@code encrypted} now. Never opened but on its keeper's word.
     */
    static Conversion.Way target(String value, String choice, boolean encrypted) {
        if (CLEARED.equals(choice)) choice = "";
        boolean on = switch (value) {
            case Encryption.REQUIRED -> true;
            case Encryption.DEFAULT -> !"off".equals(choice);
            case Encryption.OPTIONAL -> "on".equals(choice) || encrypted && !"off".equals(choice);
            default -> encrypted && !"off".equals(choice);   // off: none encrypted from now on; one that is stays, unless its keeper opens it
        };
        if (on && !encrypted) return Conversion.Way.ENCRYPT;
        if (!on && encrypted) return Conversion.Way.OPEN;
        return null;
    }

    static Conversion.Way target(AccountStore store, AccountStore.Library l) throws IOException {
        return target(Encryption.value(), store.encryptionChoice(l.id()), store.libraryKey(l.id()) != null);
    }

    // ---- the keeper's switch, in the library's own process ----

    /**
     * The keeper's {@code on}, as the service's value allows: written down in the library's own settings folder, where its node finds it even
     * when this process ends before its next answer, and carried with that answer too; "set" only when it was written down. {@code off} is
     * never an agent's tool's or an API key's: it is the keeper's own, on their account page, and refused here with the sentence that says so.
     */
    static ObjectNode keeperSet(LibraryStore store, String v, ObjectNode r) throws IOException {
        String value = serviceValue();
        boolean encrypted = Layer.encrypted(store.root());
        if (v.equals("off")) throw ProtocolError.forbidden(Pages.t(EncryptionWords.KEEPER_OFF_WHERE));
        if (value.equals(Encryption.OFF)) throw ProtocolError.forbidden(Pages.t(EncryptionWords.KEEPER_SERVICE_OFF));
        try { writeAsked(Config.home(), v); }
        catch (IOException e) { r.put("set", false); r.put("value", v); r.put("note", Pages.t(EncryptionWords.KEEPER_NOT_RECORDED)); return r; }
        ASKED.set(v);
        r.put("set", true); r.put("value", v);
        long[] size = size(Layer.asItLies(store.root()));
        r.put("note", encrypted ? Pages.t(EncryptionWords.ALREADY_ON) : Pages.t(EncryptionWords.KEEPER_ON, EncryptionWords.estimate(size[0], size[1])));
        return r;
    }

    /** The keeper's choice written whole into a library's settings folder (beside it, forced, renamed into place). */
    static void writeAsked(Path home, String choice) throws IOException {
        Files.createDirectories(home);
        Path f = home.resolve(ASKED_FILE), tmp = home.resolve(ASKED_FILE + ".t");
        try (FileChannel ch = FileChannel.open(tmp, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE)) {
            ch.write(ByteBuffer.wrap((choice + "\n").getBytes(StandardCharsets.US_ASCII)));
            ch.force(true);
        }
        Files.move(tmp, f, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
    }

    /** A keeper's choice a library's process wrote down, carried to the store by its node, then removed. */
    static void pickUpAsked(AccountStore store, AccountStore.Library l) {
        Path f = LibraryPlaces.home(LibraryPlaces.folder(l)).resolve(ASKED_FILE);
        try {
            if (!Files.isRegularFile(f, LinkOption.NOFOLLOW_LINKS)) return;
            String choice = Files.readString(f, StandardCharsets.US_ASCII).strip();
            if (choice.equals("on") || choice.equals("off")) { store.encryptionChoice(l.id(), choice); store.conversionForget(l.id()); }
            Files.deleteIfExists(f);
        } catch (IOException e) { LOG.warn("The keeper's choice for the library {} was not read: {}", l.id(), e.getMessage()); }
    }

    /** The keeper's choice not yet sent, taken (sent now with the library's answer to its node). */
    static String takeAsked() { return ASKED.getAndSet(null); }

    /** The keeper's choice the library's process sent, written down by its node. */
    static void asked(AccountStore store, String libraryId, String choice) {
        if (!choice.equals("on") && !choice.equals("off")) return;
        try { store.encryptionChoice(libraryId, choice); store.conversionForget(libraryId); }
        catch (IOException e) { LOG.warn("The keeper's choice for the library {} was not written down: {}", libraryId, e.getMessage()); }
    }

    /** The keeper's choice from the account's page: as the service's value allows, written down; the sentence the keeper is told. */
    static String keeperPage(AccountStore store, AccountStore.Library l, String v) throws IOException {
        String value = Encryption.value();
        if (v.equals("on") && value.equals(Encryption.OFF)) return Pages.t(EncryptionWords.KEEPER_SERVICE_OFF);
        if (v.equals("off") && value.equals(Encryption.REQUIRED)) return Pages.t(EncryptionWords.KEEPER_REQUIRED);
        store.encryptionChoice(l.id(), v);
        store.conversionForget(l.id());
        boolean encrypted = store.libraryKey(l.id()) != null;
        long[] size = size(LibraryPlaces.library(l));
        String takes = EncryptionWords.estimate(size[0], size[1]);
        if (v.equals("on")) return encrypted ? Pages.t(EncryptionWords.ALREADY_ON) : Pages.t(EncryptionWords.KEEPER_ON, takes);
        return encrypted ? Pages.t(EncryptionWords.KEEPER_OFF, takes) : Pages.t(EncryptionWords.ALREADY_OFF);
    }

    /** Whether the account's page offers its keeper to turn it on ("on"), off ("off"), or neither (""), as the service's value allows. */
    static String offered(AccountStore store, AccountStore.Library l) throws IOException {
        String value = Encryption.value();
        boolean encrypted = store.libraryKey(l.id()) != null;
        Conversion.Way t = target(store, l);
        boolean willBeOn = t == Conversion.Way.ENCRYPT || encrypted && t == null;
        if (willBeOn) return value.equals(Encryption.REQUIRED) ? "" : "off";
        return value.equals(Encryption.OFF) ? "" : "on";
    }

    /** How many files the folder holds and their bytes, as they lie (an estimate's ground). */
    static long[] size(Path folder) {
        long[] n = new long[2];
        try {
            Files.walkFileTree(folder, new SimpleFileVisitor<>() {
                @Override public FileVisitResult visitFile(Path f, BasicFileAttributes a) { if (a.isRegularFile()) { n[0]++; n[1] += a.size(); } return FileVisitResult.CONTINUE; }
                @Override public FileVisitResult visitFileFailed(Path f, IOException e) { return FileVisitResult.CONTINUE; }
            });
        } catch (IOException ignored) { }
        return n;
    }

    // ---- what every surface shows ----

    /** The words {@code accounts} and the operator's page show for a library (Encryption.word). */
    static String word(AccountStore store, AccountStore.Library l) throws IOException {
        AccountStore.Conversion c = store.conversion(l.id());
        boolean began = c != null && converting(store, l);
        if (c != null && (c.stopped().isEmpty() || began)) {
            String w = c.direction().equals("open") ? Pages.t(EncryptionWords.WORD_OPENING, c.filesDone(), c.files()) : Pages.t(EncryptionWords.WORD_ENCRYPTING, c.filesDone(), c.files());
            return c.stopped().isEmpty() ? w : w + ". " + Pages.t(EncryptionWords.WORD_HELD_UP, c.stopped());   // it began and stopped: why, and that it goes on
        }
        boolean encrypted = store.libraryKey(l.id()) != null;
        Conversion.Way t = target(store, l);
        if (encrypted) return t == Conversion.Way.OPEN ? Pages.t(EncryptionWords.WORD_OPEN_NEXT) : Encryption.ENCRYPTED;
        if (t != Conversion.Way.ENCRYPT) return Encryption.PLAIN;
        if (c != null) return Encryption.NOT_YET + ": " + c.stopped() + " " + Pages.t(EncryptionWords.WORD_TRIED_AGAIN, moment(nextTry(store, l, c)));   // it stopped before it began: why, and when it is tried again
        String lacking = nodeLacking(store, l);
        return lacking != null ? Pages.t(EncryptionWords.WORD_PENDING_NODE, lacking) : Pages.t(EncryptionWords.WORD_PENDING);
    }

    /** The value the operator's API gives: encrypted, plain, pending, or converting. */
    static String apiWord(AccountStore store, AccountStore.Library l) throws IOException {
        AccountStore.Conversion c = store.conversion(l.id());
        if (c != null && (c.stopped().isEmpty() || converting(store, l))) return "converting";
        if (store.libraryKey(l.id()) != null) return "encrypted";
        return target(store, l) == Conversion.Way.ENCRYPT ? "pending" : "plain";
    }

    /** A conversion under way, for the operator's API: its way, its counts, since when, on which node; why it stopped, when it did. */
    static ObjectNode conversionJson(AccountStore store, AccountStore.Library l, ObjectNode into) throws IOException {
        AccountStore.Conversion c = store.conversion(l.id());
        if (c == null) return into;
        ObjectNode o = into.putObject("conversion");
        o.put("to", c.direction().equals("open") ? "plain" : "encrypted").put("files_done", c.filesDone()).put("files", c.files()).put("bytes_done", c.bytesDone()).put("bytes", c.bytes())
                .put("since", c.beganAt()).put("node", c.node());
        if (!c.stopped().isEmpty()) o.put("stopped", c.stopped()).put("next_try", nextTry(store, l, c));
        return into;
    }

    /** Whether the library is out of service as converting: its conversion began, whether or not its last try stopped. */
    private static boolean converting(AccountStore store, AccountStore.Library l) throws IOException {
        AccountStore.Library now = store.library(l.id());
        return now != null && now.state().equals("converting");
    }

    /** When a stopped conversion is tried again: one that began at its node's next look, within a minute; one that stopped before it began a day after it stopped. */
    static long nextTry(AccountStore store, AccountStore.Library l, AccountStore.Conversion c) throws IOException {
        return c.updatedAt() + (converting(store, l) ? Node.CONVERT_LOOK_MS : RETRY_MS);
    }

    /** Whether a conversion that stopped before it began is due to be tried again by itself. */
    static boolean retryDue(AccountStore.Conversion c) { return CLOCK.getAsLong() - c.updatedAt() >= RETRY_MS; }

    /** A moment as every surface says it, whatever the machine's zone: 2026-12-12 10:40 UTC. */
    static String moment(long ms) { return DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm 'UTC'").withZone(ZoneOffset.UTC).format(Instant.ofEpochMilli(ms)); }

    /** What a request for a library being converted is told. */
    static String busySaid(AccountStore store, AccountStore.Library l) {
        try {
            AccountStore.Conversion c = store.conversion(l.id());
            long fd = c == null ? 0 : c.filesDone(), f = c == null ? 0 : c.files();
            return c != null && c.direction().equals("open") ? Pages.t(EncryptionWords.SERVICE_BUSY_OFF, l.title(), fd, f) : Pages.t(EncryptionWords.SERVICE_BUSY, l.title(), fd, f);
        } catch (IOException e) { return Pages.t(EncryptionWords.SERVICE_BUSY, l.title(), 0, 0); }
    }

    /** What an act on a library being converted (a move, a hand-over, a removal) is told: it waits. */
    static String waitsSaid(AccountStore store, AccountStore.Library l) {
        try {
            AccountStore.Conversion c = store.conversion(l.id());
            return Pages.t(EncryptionWords.SERVICE_WAITS, l.title(), c == null ? 0 : c.filesDone(), c == null ? 0 : c.files());
        } catch (IOException e) { return Pages.t(EncryptionWords.SERVICE_WAITS, l.title(), 0, 0); }
    }

    /** The node that holds the library and has no copy of the service's current master key (it cannot encrypt it); null when none lacks it. */
    static String nodeLacking(AccountStore store, AccountStore.Library l) throws IOException {
        String home = store.libraryHome(l.id());
        if (home.isEmpty()) return null;
        String current = store.master("current");
        if (current == null) return null;
        String has = store.nodeMasters().get(home);
        return has == null || Arrays.asList(has.split(",")).contains(current) ? null : home;
    }

    // ---- the conversion, on the node that holds the library ----

    /**
     * One library this node holds that its setting and its keeper's choice say to convert, converted, when there is one: asleep (nobody
     * holds its lease, {@code asleepHere} says this node has it neither awake nor in hand), its folder on this node's disk, no conversion of
     * it stopped for a reason a person must put right, no work of its due within the sleep rule's ten minutes; or one this node began and a
     * stop left half done. True when one was converted (or tried). {@code stopping}: the node is stopping.
     */
    static boolean convertOne(AccountStore store, String nodeId, Predicate<String> asleepHere, BooleanSupplier stopping) { return convertOne(store, nodeId, asleepHere, stopping, id -> new Object()); }

    /**
     * The same; {@code lockOf}: the library's own lock on its node, under which every whole-library work begins (a wake, a sleep, an
     * archive): the conversion begins under it too, after asking once more that the library is asleep and nothing is packing it.
     */
    static boolean convertOne(AccountStore store, String nodeId, Predicate<String> asleepHere, BooleanSupplier stopping, Function<String, Object> lockOf) {
        try {
            Map<String, String> masters = store.nodeMasters();
            String current = store.master("current");
            boolean canEncrypt = current == null || masters.getOrDefault(nodeId, "").contains(current) || LibraryKeys.ring().containsKey(current);
            long now = store.clock();
            for (AccountStore.Library l : store.libraries()) {
                if (stopping.getAsBoolean()) return false;
                if (!l.state().equals("active") && !l.state().equals("converting")) continue;
                pickUpAsked(store, l);
                if (Encryption.value().equals(Encryption.REQUIRED) && "off".equals(store.encryptionChoice(l.id()))) store.encryptionChoice(l.id(), CLEARED);   // an old "off" never opens a library later
                AccountStore.Conversion c = store.conversion(l.id());
                Conversion.Way way;
                if (l.state().equals("converting")) {   // one a stop left half done: this node's, gone on with
                    if (c == null || !c.node().equals(nodeId)) continue;
                    way = c.direction().equals("open") ? Conversion.Way.OPEN : Conversion.Way.ENCRYPT;
                } else {
                    if (c != null && !c.stopped().isEmpty() && !retryDue(c)) continue;   // it stopped for a reason a person puts right first (said where its state is shown): tried again a day later
                    way = target(store, l);
                    if (way == null) continue;
                    if (way == Conversion.Way.ENCRYPT && !canEncrypt) continue;
                    AccountStore.Placement p = store.placement(l.id());
                    if (p == null || p.leaseUntil() >= now || !asleepHere.test(l.id())) continue;
                    if (p.dueAt() > 0 && p.dueAt() - System.currentTimeMillis() < Node.DUE_SOON_MS) continue;
                }
                String home = store.libraryHome(l.id());
                Path folder = LibraryPlaces.folder(l);
                if (!home.isEmpty() ? !home.equals(nodeId) : !Files.isDirectory(folder, LinkOption.NOFOLLOW_LINKS)) continue;   // the node whose disk holds it converts it
                synchronized (lockOf.apply(l.id())) {
                    if (!l.state().equals("converting") && !asleepHere.test(l.id())) continue;   // woken, or being packed, since it was looked at
                    if (!begin(store, l, way, nodeId)) continue;
                }
                convert(store, l, way, nodeId, stopping);
                return true;
            }
        } catch (IOException e) { LOG.warn("No library could be looked at for its encryption: {}", e.getMessage()); }
        return false;
    }

    /** The library taken out of service as converting (it must be asleep, or this node's half-done one): false when someone else took it first. */
    static boolean begin(AccountStore store, AccountStore.Library l, Conversion.Way way, String nodeId) throws IOException { return store.conversionBegin(l.id(), way.word(), nodeId); }

    /** Whether a library should be converted now by its setting and its keeper's choice, and nothing a person must put right stopped it before. */
    static boolean wanted(AccountStore store, String libraryId) {
        try {
            AccountStore.Library l = store.library(libraryId);
            if (l == null) return false;
            AccountStore.Conversion c = store.conversion(libraryId);
            if (c != null && !c.stopped().isEmpty() && !retryDue(c)) return false;
            return target(store, l) != null;
        } catch (IOException e) { return false; }
    }

    /** One library converted the way {@code way}, out of service meanwhile ({@link #begin} first); a stop before it began is written down and said, and it is served again as it was. */
    static void convert(AccountStore store, AccountStore.Library l, Conversion.Way way, String nodeId, BooleanSupplier stopping) throws IOException {
        if (!store.conversionBegin(l.id(), way.word(), nodeId)) return;
        LOG.info("The library {} is being {}.", l.id(), way == Conversion.Way.ENCRYPT ? "encrypted" : "opened again");
        try (Closeable copy = LibraryPlaces.holdCopy(l.id())) {
            LibraryKey key = null;
            if (way == Conversion.Way.ENCRYPT) {
                key = keyFor(store, l);
                store.libraryKeyOpened(l.id(), 0);   // the row says encrypted from here: a stop leaves the library out of service until it is gone on with
            }
            long[] said = {0};
            Conversion.run(roots(l, key, way), way, new Conversion.Watch() {
                @Override public void progress(long fd, long f, long bd, long b) {
                    long now = System.nanoTime();
                    if (now - said[0] < 2_000_000_000L && fd != f) return;
                    said[0] = now;
                    try { store.conversionProgress(l.id(), fd, f, bd, b); } catch (IOException e) { /* written at the next */ }
                }
                @Override public boolean stop() {
                    if (stopping.getAsBoolean()) return true;
                    try { AccountStore.Library now = store.library(l.id()); return now == null || !now.state().equals("converting"); } catch (IOException e) { return false; }
                }
            });
            if (way == Conversion.Way.OPEN) { store.libraryKeyOpened(l.id(), System.currentTimeMillis()); Keys.letGoOf(l.id()); }
            store.conversionEnd(l.id());
            LOG.info("The library {} is {}.", l.id(), way == Conversion.Way.ENCRYPT ? "encrypted" : "opened again");
        } catch (Conversion.Stopped s) {
            String why = EncryptionWords.findingOutside(s.finding(), way);   // the store, the log, the operator's page: paths on the disk only
            if (s.finding().what() == Conversion.What.STOPPED) { LOG.info("The conversion of the library {} stopped; it goes on later.", l.id()); return; }
            if (began(l)) { heldUp(store, l, why); LOG.warn("The conversion of the library {} stopped: {}; it goes on later.", l.id(), why); return; }
            if (way == Conversion.Way.ENCRYPT && store.libraryKey(l.id()) != null && !began(l)) store.libraryKeyOpened(l.id(), System.currentTimeMillis());   // nothing was encrypted: the row is a kept one again
            store.conversionStopped(l.id(), why);
            LOG.warn("The library {} was not {}: {}", l.id(), way == Conversion.Way.ENCRYPT ? "encrypted" : "opened again", why);
        } catch (IOException e) {
            String why = EncryptionWords.errorOutside(e);
            heldUp(store, l, why);
            LOG.warn("The conversion of the library {} stopped: {}; it goes on at the next look.", l.id(), why);
        }
    }

    /** Why a conversion that is out of service stopped, written where whoever runs the service reads its state; it goes on at the next look. */
    private static void heldUp(AccountStore store, AccountStore.Library l, String why) {
        try { store.conversionHeldUp(l.id(), why); } catch (IOException e) { LOG.warn("Why the conversion of the library {} stopped was not written down: {}", l.id(), e.getMessage()); }
    }

    /** Whether any root of the library holds the conversion's mark (it began; a stop leaves it out of service until it is gone on with). */
    private static boolean began(AccountStore.Library l) {
        for (Conversion.Root r : rootsOf(l)) { try { if (Conversion.marked(r.folder()) != null) return true; } catch (IOException e) { return true; } }
        return false;
    }

    /** The library's key: the one kept when it was opened before, else a new one wrapped under the master key and written down first. */
    private static LibraryKey keyFor(AccountStore store, AccountStore.Library l) throws IOException {
        AccountStore.WrappedKey kept = store.libraryKeyKept(l.id());
        if (kept == null) {
            byte[] lk = Keys.newKeyBytes();
            try { LibraryKeys.keep(store, l.id(), l.title(), "made", lk); } finally { Arrays.fill(lk, (byte) 0); }
            kept = store.libraryKeyKept(l.id());
        }
        String under = MasterKey.masterIdOf(kept.wrapped());
        byte[] lk = LibraryKeys.master(l.title(), under == null ? kept.master() : under).unwrap(l.id(), kept.wrapped());
        try { LibraryKey k = new LibraryKey(lk.clone()); Keys.hold(k); return k; } finally { Arrays.fill(lk, (byte) 0); }
    }

    /** The library's roots: its home's parts first, then the library ({@code key}: to encrypt; null: to open). */
    static List<Conversion.Root> roots(AccountStore.Library l, LibraryKey key, Conversion.Way way) {
        List<Conversion.Root> out = new ArrayList<>();
        for (Conversion.Root r : rootsOf(l)) {
            if (!Files.isDirectory(r.folder(), LinkOption.NOFOLLOW_LINKS)) continue;
            out.add(way == Conversion.Way.ENCRYPT ? new Conversion.Root(r.folder(), r.part(), key, RootRecord.SERVICE, l.id()) : r);
        }
        return out;
    }

    private static List<Conversion.Root> rootsOf(AccountStore.Library l) {
        Path folder = LibraryPlaces.folder(l), home = LibraryPlaces.home(folder);
        List<Conversion.Root> out = new ArrayList<>();
        for (String part : PersonEncryption.PARTS) out.add(Conversion.Root.toOpen(home.resolve(part), part));
        for (String part : PersonEncryption.VIDEO_PARTS) out.add(Conversion.Root.toOpen(home.resolve("video").resolve(part), part));
        out.add(Conversion.Root.toOpen(LibraryPlaces.library(folder), Layer.LIBRARY));
        return out;
    }

    /** Whether a library's folder is in the middle of a conversion (a mark at any of its roots): a copy, a move, a backup of it waits. */
    static boolean marked(Path libraryFolder) {
        try { return Conversion.marked(libraryFolder) != null; } catch (IOException notOurs) { return true; }
    }
}
