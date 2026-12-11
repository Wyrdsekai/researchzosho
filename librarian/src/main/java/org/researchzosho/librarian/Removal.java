package org.researchzosho.librarian;

import org.researchzosho.files.DiskNames;
import org.researchzosho.files.PlainCopies;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.apache.lucene.store.LockObtainFailedException;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AccessDeniedException;
import java.nio.file.FileSystemException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.Locale;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipFile;

/**
 * Taking a report or a claim out of the library for good. Retiring keeps a claim on disk and out of
 * the push; removing deletes the file, drops it from the index, and writes a "removed" line to the
 * changes log so a patron who cited the id can learn it is gone.
 *
 * <p>A report's claims are the ones its head lists and the ones whose sources say they came from it.
 * A claim another report also cites is not this report's alone: it stays, and the plan says so. What
 * a run fetched from the web stays on the shelves in every case — a page is source material, not the
 * report's property, and another claim may rest on it.
 *
 * <p>A kept picture is the one entry of the shelves that can be taken out (2026-12-06): a picture is the library's own copy with the
 * verdict it was kept by, and a page is evidence a claim may rest on; so a picture goes, and a page stays. How it goes depends on
 * whether anything still shows it (the owner: "a remove will show a 'image removed' image"). When nothing shows it and the library is
 * sure (every place read, no run still going names it, not kept or handed out in the last minute: {@link #look}), everything goes: its
 * row in the search index, its file when no other entry uses it, its entry. Otherwise the picture is REPLACED and its address kept: the
 * file is the "Image removed" tile of the same format ({@link RemovedTile}), the entry a short note of the removal, the index row gone;
 * the library never keeps those bytes again ({@link Images#removed}). The index row goes first, then the file, and the entry last
 * ({@link #applyPicture}): a part that fails leaves the entry, by which the same call finds the picture again and finishes it, and the
 * change log says what was done and what was not.
 */
public final class Removal {

    /** What to remove of a report: the report and its claims, the report alone, or the claims alone. */
    public enum What { all, report, claims }

    /** What a removal would do, before it does it. */
    /** {@code notFromARun}: of the claims that stay, those no run made (added by hand, absorbed, read from a file), which the run only confirmed or met again. {@code picture}: a kept picture's plan, null for a report or a claim. */
    public record Plan(String id, String kind, String title, What what, boolean reportGoes, List<String> claimsGo, List<String> claimsStay, List<String> titles, List<String> notFromARun, KeptPicture picture) {
        public Plan(String id, String kind, String title, What what, boolean reportGoes, List<String> claimsGo, List<String> claimsStay, List<String> titles, List<String> notFromARun) {
            this(id, kind, title, what, reportGoes, claimsGo, claimsStay, titles, notFromARun, null);
        }
        public Plan(String id, String kind, String title, What what, boolean reportGoes, List<String> claimsGo, List<String> claimsStay, List<String> titles) {
            this(id, kind, title, what, reportGoes, claimsGo, claimsStay, titles, List.of(), null);
        }
        public int count() { return claimsGo.size() + (reportGoes ? 1 : 0) + (picture != null ? 1 : 0); }
    }

    /**
     * A kept picture's part of a plan: its entry on the shelves, the SHA-256 of the entry's bytes and its stamp ({@link PictureStamps})
     * as the plan read them, and the moment the plan began; its file, as {@code catalog/images/<name>}, whether it is there, and whether
     * it already holds the tile (a replacement stopped part-way); the other picture entries that use the same file; the places that show
     * the picture (a run still going among them), those that could not be read and so may show it, and whether it was kept or handed out
     * less than a minute ago ({@code fresh}). Any of the last three, and the picture is replaced, not deleted. Besides (2026-12-06): the
     * SHA-256 of its bytes as its entry gives it (or the first sixteen hex digits its file's name gives); what the removal cannot take
     * away, one sentence each ({@link #remains}); for a picture only collections hold, the gallery address it was named by; and the
     * conversations' lists of pictures found that name it, whose row is written again without its title and address.
     */
    public record KeptPicture(Path raw, String entryHash, long stamp, long plannedAt, String file, boolean fileThere, boolean fileIsTile, List<String> sharedWith,
                              List<Shown> shownIn, List<Shown> unreadable, boolean fresh, String sha, List<String> remains, String gallery, List<Shown> lists, boolean begun) {
        KeptPicture(Path raw, String entryHash, long stamp, long plannedAt, String file, boolean fileThere, boolean fileIsTile, List<String> sharedWith,
                    List<Shown> shownIn, List<Shown> unreadable, boolean fresh) {
            this(raw, entryHash, stamp, plannedAt, file, fileThere, fileIsTile, sharedWith, shownIn, unreadable, fresh, "", List.of(), "", List.of(), false);
        }
        /** The collections among the places that show it. */
        public List<String> collections() { return shownIn.stream().filter(x -> x.kind().equals("collection")).map(Shown::id).toList(); }
        /**
         * Whether nothing shows it and the library is sure: then everything goes; else its address keeps the "Image removed" tile. A
         * replacement begun and not finished (its file is already the tile), a removal begun and not finished whose program is gone
         * ({@code begun}: its row left the index, 2026-12-07), and a picture only a collection holds are always replaced.
         */
        public boolean clean() { return shownIn.isEmpty() && unreadable.isEmpty() && !fresh && !fileIsTile && !begun && raw != null; }
        /** A picture no entry holds, only a collection's small copies (removed by its gallery address). */
        public boolean collectionOnly() { return raw == null; }
        /** The first sixteen hex digits of the bytes' SHA-256: the name its file and its collections' copies have. */
        public String sha16() { return sha.length() >= 16 ? sha.substring(0, 16) : name().replaceFirst("\\..*$", ""); }
        /** Whether the file is deleted: a clean removal, no other entry using the file, the file there. */
        public boolean fileGoes() { return clean() && sharedWith.isEmpty() && fileThere; }
        /** The file's name under catalog/images/. */
        public String name() { return file.substring(file.lastIndexOf('/') + 1); }
    }

    /**
     * A place of the library: its kind (report, claim, conversation, entry, translation, run, folder, file), its id or its path in the
     * library, how a sentence names it, and, for one that could not be read, why in words ("" for one that shows the picture).
     */
    public record Shown(String kind, String id, String said, String why) {
        Shown(String kind, String id, String said) { this(kind, id, said, ""); }
    }

    /** Why an id is no entry this removes: a page or another capture of the shelves, which stays. */
    public static final class NotRemovable extends IOException { NotRemovable(String message) { super(message); } }

    /** There is no entry by the id given. */
    public static final class NoEntry extends IOException { NoEntry(String message) { super(message); } }

    /** The entry, or what it would be found by, could not be read: the message is the sentence, and nothing was deleted. */
    public static final class Unreadable extends IOException { Unreadable(String message) { super(message); } }

    /**
     * Why a kept picture's removal did nothing when it was let go ahead: the search index was being written by another program, or
     * refused for another reason; another removal was running; it was removed already; its entry could not be read again; the removals'
     * lock could not be taken; another program was writing a removed picture's words out of the index's files ({@code index_rewriting},
     * 2026-12-07: never waited for). {@code none}: it went ahead.
     */
    public enum Stop { none, index_busy, index_rewriting, index_refused, removal_running, already_removed, finished_elsewhere, not_read, not_locked }

    /**
     * The state of a removed picture's words in the search index's own files, once its row is out of the index (2026-12-06): written out
     * of them inside the call ({@code gone}), or being written out in the background, its record owed ({@code being_rewritten},
     * {@link IndexRewrites}).
     */
    public static final String WORDS_GONE = "gone", WORDS_BEING_REWRITTEN = "being_rewritten";

    /**
     * What a removal did: the entries removed; for a kept picture besides, the parts done and those not done, in words; whether it was
     * replaced rather than deleted, and when it was, whether the look-again turned a clean removal into a replacement ({@code switched},
     * with what it found); whether its file went, or stays for another entry ({@code fileStays}, with why); whether the change line was
     * written; and why nothing was done when nothing was ({@code stop}, with {@code why} in words).
     */
    public record Done(Plan plan, List<String> removed, List<String> done, List<String> notDone, boolean replaced, String switched, boolean fileRemoved,
                       String fileStays, boolean recorded, Stop stop, String why, List<String> collections, boolean noFile, List<String> remains, String indexWords) {
        public Done(Plan plan, List<String> removed) { this(plan, removed, List.of(), List.of(), false, "", false, "", true, Stop.none, "", List.of(), false, List.of(), ""); }
        public Done(Plan plan, List<String> removed, List<String> done, List<String> notDone, boolean replaced, String switched, boolean fileRemoved,
                    String fileStays, boolean recorded, Stop stop, String why) {
            this(plan, removed, done, notDone, replaced, switched, fileRemoved, fileStays, recorded, stop, why, List.of(), false, List.of(), "");
        }
        /** Whether nothing is left to do: every part done, or it was removed already. */
        public boolean finished() { return (stop == Stop.none || stop == Stop.already_removed || stop == Stop.finished_elsewhere) && notDone.isEmpty(); }
    }

    private Removal() { }

    /**
     * The plan for an id: an investigation (I-…) with {@code what}, one claim (F-…), or a kept picture ({@link #keptPicture}). Throws
     * {@link NotRemovable} for another entry of the shelves, {@link NoEntry} only when there is no such entry, and {@link Unreadable},
     * whose message is the sentence, when what the plan needs could not be read.
     */
    public static Plan plan(LibraryStore store, String id, What what) throws IOException {
        try { return planOf(store, id, what); }
        catch (NotRemovable | NoEntry | Unreadable e) { throw e; }
        catch (IOException e) { throw new Unreadable("What the removal of " + printable(id) + " needs could not be read (" + reason(e) + "). Nothing was done."); }
        catch (UncheckedIOException e) { throw new Unreadable("What the removal of " + printable(id) + " needs could not be read (" + reason(e.getCause()) + "). Nothing was done."); }
    }

    private static Plan planOf(LibraryStore store, String id, What what) throws IOException {
        if (id != null && id.strip().startsWith("/images/collections/")) return collectionPlan(store, id.strip());
        Path picture = keptPicture(store, id);
        if (picture != null) return picturePlan(store, picture);
        if (!LibraryStore.safeName(id)) throw new NoEntry("no entry " + printable(id));
        Investigation inv = store.investigation(id);
        if (inv != null) {
            Set<String> mine = new LinkedHashSet<>(inv.findings());
            List<Finding> all = store.scanFindings().findings();
            for (Finding f : all) if (citesRun(f, inv.id())) mine.add(f.id());
            List<String> go = new ArrayList<>(), stay = new ArrayList<>(), titles = new ArrayList<>(), notFromARun = new ArrayList<>();
            for (String fid : mine) {
                Finding f = store.finding(fid);
                if (f == null) continue;
                // a report lists the claims it confirmed or met again as well as the ones it made: a claim no run made (added by hand,
                // absorbed, read from a file) was in the library on its own and never goes with a report
                if (what != What.report && !madeByARun(f)) { stay.add(fid); notFromARun.add(fid); }
                else if (what == What.report || citedByAnother(store, f, inv.id())) stay.add(fid);
                else { go.add(fid); titles.add(f.title()); }
            }
            return new Plan(inv.id(), "investigation", inv.title(), what, what != What.claims, go, stay, titles, notFromARun);
        }
        Finding f = store.finding(id);
        if (f != null) return new Plan(f.id(), "finding", f.title(), What.all, false, List.of(f.id()), List.of(), List.of(f.title()));
        String name = id.endsWith(".md") ? id : id + ".md";   // the shelves show an entry with ".md" and without it
        Path raw = LibraryStore.safeName(name) ? LibraryStore.under(store.rawDir(), name) : null;
        if (raw != null && Files.isRegularFile(raw)) {
            String kind;
            try { kind = head(raw).getOrDefault("kind", ""); } catch (IOException e) { kind = ""; }
            if (Images.REMOVED_KIND.equals(kind))
                throw new NotRemovable(printable(id) + " is a picture removed already: its address shows an \"Image removed\" picture, and its entry is a note of the removal.");
            throw new NotRemovable(printable(id) + " is a page or a document kept on the shelves, not a kept picture. remove takes a report (I-…), a claim (F-…) or a kept picture; what the shelves hold from the web or from a file stays, since a claim may rest on it.");
        }
        throw new NoEntry("no report or claim " + printable(id));
    }

    /** An id as a sentence shows it: control characters (a NUL, a line break) taken out. Only for saying it: the id looked up is the one given. */
    public static String printable(String id) { return id == null ? "" : id.replaceAll("\\p{Cntrl}", ""); }

    /**
     * A kept picture's entry by the id the shelves and /images show it by ("2026-11-08-3f2a9c1e7b40.md", the ".md" may be left off), or by
     * its served address ("/images/9c41d07be2a35f18.png"); null when the id is none. Only a regular file is opened, and of an entry only
     * its head ({@link #head}); an entry that could not be read and may be the picture is said ({@link Unreadable}), never taken for none.
     */
    static Path keptPicture(LibraryStore store, String id) throws IOException {
        String s = id == null ? "" : id.strip();
        if (s.isEmpty()) return null;
        if (s.startsWith("/images/") || s.startsWith("catalog/images/")) {
            String file = s.substring(s.lastIndexOf('/') + 1);
            if (file.isEmpty()) return null;
            Scan scan = new Scan();
            for (Path p : rawEntries(store, scan)) {
                Map<String, String> h;
                try { h = head(p); } catch (NoSuchFileException gone) { continue; } catch (IOException e) { scan.unread("entry", p.getFileName().toString(), entrySaid(p), e); continue; }
                if (Images.KIND.equals(h.get("kind")) && lastPart(h.get("image")).equals(file)) return p;
            }
            if (!scan.unreadable.isEmpty())
                throw new Unreadable("No kept picture that can be read uses " + printable(s) + "; " + unreadSaid(scan.unreadable) + ", and " + (scan.unreadable.size() == 1 ? "it" : "one of them") + " may be that picture. Nothing was done.");
            return null;
        }
        String name = s.endsWith(".md") ? s : s + ".md";
        if (!LibraryStore.safeName(name)) return null;
        Path raw = LibraryStore.under(store.rawDir(), name);
        if (raw == null || !Files.isRegularFile(raw)) return null;   // only a regular file is opened: a pipe or a device by that name is no entry
        try { return Images.KIND.equals(head(raw).get("kind")) ? raw : null; }
        catch (NoSuchFileException gone) { return null; }
        catch (IOException e) { throw new Unreadable(cap(entrySaid(raw)) + " could not be read (" + reason(e) + "), so it cannot be told whether it is a kept picture. Nothing was done."); }
    }

    /** The shelves' entries that are regular files, newest first; a shelves' folder that cannot be read is put on the scan's list. */
    static List<Path> rawEntries(LibraryStore store, Scan scan) { return rawEntries(store, scan, 0); }

    /** The same, only those written at or after {@code since} (milliseconds; 0 for all). */
    static List<Path> rawEntries(LibraryStore store, Scan scan, long since) {
        List<Path> out = new ArrayList<>(files(store.rawDir(), ".md", false, scan, store.root(), f -> "the folder of the shelves", since));
        out.sort((a, b) -> b.getFileName().toString().compareTo(a.getFileName().toString()));
        return out;
    }

    /** How long after a picture was kept or handed out it is taken to be in use, whatever else shows it: one minute. */
    static final long FRESH_MS = 60_000;

    /**
     * A kept picture's plan: its entry, read for its head, the SHA-256 of its bytes and its stamp; its file by the name the entry's
     * {@code image} line ends in, which is all a removal ever touches ({@link Images#kept}: a file directly under catalog/images/),
     * whether it is there and whether it already holds the tile; the other picture entries whose file has that name; and where the
     * library shows the picture, or may ({@link #look}).
     */
    static Plan picturePlan(LibraryStore store, Path raw) throws IOException {
        long plannedAt = System.currentTimeMillis(), now = PictureStamps.CLOCK.getAsLong();   // the files' times are the wall clock's; a stamp is the stamps' clock
        String id = raw.getFileName().toString();
        Map<String, String> h = head(raw);
        String name = lastPart(h.get("image")), title = h.getOrDefault("title", "").strip(), hash = sha256(raw);
        long stamp = PictureStamps.stampOf(store, id);
        if (stamp > now) { PictureStamps.stamp(store, id); stamp = now; }   // a stamp from the future (a clock that was ahead) counts as written now
        Scan scan = new Scan();
        String locator = h.getOrDefault("url", "");
        look(store, raw, id, name, locator, scan, 0);
        Path f = RemovedTile.pictureName(name) ? Images.kept(store, name) : null;   // a file of no picture's name is never touched: "not there"
        boolean tile = f != null && RemovedTile.is(f);
        String sha = h.getOrDefault("hash", "");
        if (!sha.matches("[0-9a-f]{64}")) sha = name.matches("[0-9a-f]{16}\\..+") ? name.substring(0, 16) : "";
        if (sha.length() >= 16) for (String job : Collection.holding(store, sha.substring(0, 16))) scan.shown.add(new Shown("collection", job, "the collection " + job));
        List<String> inside = new ArrayList<>(List.of(rel(store.root(), raw)));
        if (!name.isEmpty()) inside.add("catalog/images/" + name);
        KeptPicture k = new KeptPicture(raw, hash, stamp, plannedAt, "catalog/images/" + name, f != null, tile, List.copyOf(scan.shared), List.copyOf(scan.shown),
                List.copyOf(scan.unreadable), stamp > 0 && now - stamp < FRESH_MS, sha,
                remains(store, inside, sha.length() >= 16 ? sha.substring(0, 16) : "", needles(id, name, locator), title, locator, scan.shown), "", foundLists(store, needles(id, name, locator)),
                IndexRewrites.cut(store, id));
        return new Plan(id, "picture", title, What.all, false, List.of(), List.of(), List.of(), List.of(), k);
    }

    /** The last part of a path written with slashes: a file's name. */
    static String lastPart(String path) { return path == null ? "" : path.substring(path.lastIndexOf('/') + 1).strip(); }

    /** A collection's small copy by its name: kept, a copy beside one, unverified; the first sixteen hex digits of the bytes' SHA-256. */
    private static final Pattern COPY = Pattern.compile("^(?:[cu]-)?([0-9a-f]{16})\\.jpg$");
    private static final Pattern GALLERY = Pattern.compile("^/images/collections/([^/]+)/([^/]+)$");

    /**
     * A picture by its address in a collection's gallery ({@code /images/collections/<job>/<file>}, 2026-12-06). When the shelves keep the
     * same bytes, it is that kept picture's plan. Otherwise it is a picture only collections hold (a collection keeps small copies and no
     * entry by default): its plan replaces it in every collection that holds it, and remembers the bytes as removed as a kept picture's
     * replacement does: their mark ({@link Images#markRemoved}), the tile at the name a kept picture of them would have, and a note on the
     * shelves. Such a plan has no entry ({@link KeptPicture#collectionOnly}) and is always a replacement.
     */
    static Plan collectionPlan(LibraryStore store, String address) throws IOException {
        Matcher g = GALLERY.matcher(address);
        Matcher c = g.matches() ? COPY.matcher(g.group(2)) : null;
        if (c == null || !c.matches() || Collection.manifest(store, g.group(1)) == null) throw new NoEntry("no picture of a collection at " + printable(address));
        String job = g.group(1), sha16 = c.group(1);
        // only a copy the collection holds, or one the library remembers removing: no other address names bytes it knows
        if (Collection.file(store, job, g.group(2)) == null && !Images.removedSha(store, sha16)) throw new NoEntry("no picture of a collection at " + printable(address));
        // the shelves keep the same bytes: the kept picture is removed, and its collections with it
        Scan scan = new Scan();
        for (Path p : rawEntries(store, scan)) {
            Map<String, String> h;
            try { h = head(p); } catch (NoSuchFileException gone) { continue; } catch (IOException e) { scan.unread("entry", p.getFileName().toString(), entrySaid(p), e); continue; }
            if (Images.KIND.equals(h.get("kind")) && lastPart(h.get("image")).startsWith(sha16 + ".")) return picturePlan(store, p);
        }
        if (!scan.unreadable.isEmpty())
            throw new Unreadable("The picture at " + printable(address) + " may be kept on the shelves too, and " + unreadSaid(scan.unreadable) + ". Nothing was done.");
        List<String> holding = Collection.holding(store, sha16);
        String ext = "jpg", title = "", web = "";
        for (String j : holding.isEmpty() ? List.of(job) : holding) {
            ObjectNode m = Collection.manifest(store, j);
            if (m == null) continue;
            for (String rows : Collection.ROWS) for (JsonNode r : m.path(rows)) {
                if (!r.path("sha").asText("").startsWith(sha16) || r.path("removed").asBoolean(false)) continue;
                if (title.isEmpty()) title = r.path("title").asText("").strip();
                if (web.isEmpty()) web = r.path("image").asText("").strip();
            }
        }
        String fromAddress = web.replaceFirst("[?#].*$", "");
        String guess = fromAddress.lastIndexOf('.') > fromAddress.lastIndexOf('/') ? fromAddress.substring(fromAddress.lastIndexOf('.') + 1).toLowerCase(Locale.ROOT) : "";
        if (RemovedTile.pictureName(sha16 + "." + guess)) ext = guess;
        String name = existingName(store, sha16, ext);
        Path f = Images.kept(store, name);
        boolean tile = f != null && RemovedTile.is(f);
        if (holding.isEmpty() && Images.removedSha(store, sha16) && tile && noteOf(store, sha16) != null)
            throw new NotRemovable(printable(address) + " is a picture removed already: its address shows an \"Image removed\" picture, and the library remembers its bytes as removed.");
        for (String j : holding) scan.shown.add(new Shown("collection", j, "the collection " + j));
        List<String> inside = List.of("catalog/images/" + name);
        KeptPicture k = new KeptPicture(null, "", 0, System.currentTimeMillis(), "catalog/images/" + name, f != null, tile, List.of(), List.copyOf(scan.shown), List.of(), false,
                sha16, remains(store, inside, sha16, needles("", "", web), title, web, List.of()), address, List.of(), false);
        return new Plan(address, "picture", title, What.all, false, List.of(), List.of(), List.of(), List.of(), k);
    }

    /** The name a kept picture of these bytes has, or would have: a file of the library's by that hash already there, else with {@code ext}. */
    static String existingName(LibraryStore store, String sha16, String ext) {
        for (String e : RemovedTile.FORMATS) if (Images.kept(store, sha16 + "." + e) != null) return sha16 + "." + e;
        return sha16 + "." + ext;
    }

    /** The note a picture only collections held was remembered with, by its mark; null when there is none on the shelves. */
    static Path noteOf(LibraryStore store, String sha16) {
        try {
            Path mark = Images.removedMarks(store).resolve(sha16);
            if (!Files.isRegularFile(mark)) return null;
            String[] w = Files.readString(mark, StandardCharsets.UTF_8).strip().split("\t");
            if (w.length < 2 || !LibraryStore.safeName(w[1]) || w[1].isEmpty()) return null;
            Path note = LibraryStore.under(store.rawDir(), w[1]);
            return note != null && Files.isRegularFile(note) && Images.REMOVED_KIND.equals(head(note).get("kind")) ? note : null;
        } catch (IOException e) { return null; }
    }

    /** What names a picture in a file: its entry's id, its address under /images/, and the web address it was kept from, whole. */
    static List<Needle> needles(String id, String name, String locator) {
        List<Needle> out = new ArrayList<>();
        if (id != null && !id.isEmpty()) out.add(Needle.of(id, false));
        if (name != null && !name.isEmpty()) out.add(Needle.of("/images/" + name, false));
        String web = locator == null ? "" : locator.strip();
        if (web.matches("(?i)^https?://\\S+$")) out.add(Needle.of(web, true));
        return out;
    }

    /**
     * What a removal cannot take away, one sentence each and only when it is so (2026-12-06): the library's nightly backups that hold
     * the picture, and until which day; the text of the reports, claims and translations that show it, where its title or its web address
     * stays as it was written; and the runs' traces that name it. {@code inside}: the picture's files as a backup names them.
     */
    static List<String> remains(LibraryStore store, List<String> inside, String sha16, List<Needle> names, String title, String locator, List<Shown> shown) {
        List<String> out = new ArrayList<>();
        String b = backups(store, inside, sha16);
        if (!b.isEmpty()) out.add(b);
        List<String> texts = new ArrayList<>();
        boolean anyTitle = false, anyWeb = false, allBoth = true;
        String web = locator == null ? "" : locator.strip();
        Path root = store.root();
        for (Shown x : shown) {
            Path p = switch (x.kind()) {
                case "report" -> store.investigationsDir().resolve(x.id() + ".md");
                case "claim" -> store.findingsDir().resolve(x.id() + ".md");
                case "translation" -> root.resolve("translations").resolve(x.id() + ".json");
                default -> null;
            };
            if (p == null) continue;
            try {
                boolean t = title != null && title.strip().length() >= 3 && holds(p, List.of(Needle.of(title.strip(), false)));
                boolean w = web.matches("(?i)^https?://\\S+$") && holds(p, List.of(Needle.of(web, true)));
                if (!t && !w) continue;
                anyTitle |= t; anyWeb |= w; allBoth &= t && w;
                texts.add(x.said());
            } catch (IOException e) { /* it is said among those that could not be read */ }
        }
        if (!texts.isEmpty()) {
            String what = anyTitle && anyWeb ? (allBoth ? "its title and its web address" : "its title or its web address") : anyTitle ? "its title" : "its web address";
            out.add("The text of " + listed(texts) + " still " + (texts.size() == 1 ? "names " : "name ") + what + "; " + (texts.size() == 1 ? "it goes" : "they go") + " when you edit or remove " + (texts.size() == 1 ? "it" : "those") + ".");
        }
        List<String> traces = new ArrayList<>();
        Scan none = new Scan();
        for (Path p : files(root.resolve("catalog").resolve("traces"), ".jsonl", false, none, root, f -> "the folder of the runs' traces", 0)) {
            try { if (!names.isEmpty() && holds(p, names)) traces.add(stem(p, ".jsonl")); } catch (IOException ignored) { }
        }
        if (!traces.isEmpty())
            out.add("The " + (traces.size() == 1 ? "trace of the run " : "traces of the runs ") + listed(traces) + " (in catalog/traces) still " + (traces.size() == 1 ? "names" : "name")
                    + " it, with what the run was told about it; the newest " + RunTrace.KEEP + " traces are kept, so " + (traces.size() == 1 ? "it goes" : "they go") + " as newer runs are traced, or when you delete " + (traces.size() == 1 ? "its file" : "their files") + ".");
        return out;
    }

    /**
     * The library's nightly backups that hold the picture, as a sentence: by the day each was made, the folder they are in, and the day
     * the newest of them goes ({@link Backup#KEEP} are kept, one a night). A backup that cannot be read is counted: it may hold it. "" for none.
     */
    static String backups(LibraryStore store, List<String> inside, String sha16) {
        Path dir = Backup.dir(store);
        if (!Files.isDirectory(dir)) return "";
        Path root = store.root().toAbsolutePath();
        String lib = root.getFileName() == null ? "library" : root.getFileName().toString();
        Pattern dated = Pattern.compile("^" + Pattern.quote(lib) + "-(\\d{4}-\\d{2}-\\d{2})\\.zip$");
        Set<String> copies = sha16 == null || sha16.isEmpty() ? Set.of() : Set.copyOf(Collection.copyNames(sha16));
        // an encrypted library's backups hold its files as they lie (Backup): the picture's files are looked for by their names on disk,
        // sealed under the library's key (a name is the same in every folder of a library)
        List<String> named = new ArrayList<>(inside);
        Set<String> copyNames = copies;
        String collections = "catalog/images/collections/";
        try {
            DiskNames d = DiskNames.of(store.root());
            if (d.sealed()) {
                named.clear(); for (String i : inside) named.add(d.disk(i));
                Set<String> c = new HashSet<>(); for (String n : copies) c.add(d.disk(n));
                copyNames = c;
                collections = d.disk("catalog/images/collections") + "/";
            }
        } catch (IOException noKey) { return ""; }
        List<String> days = new ArrayList<>();
        String inCollections = collections;
        Set<String> theCopies = copyNames;
        try (var s = Files.list(dir)) {
            for (Path z : s.sorted().toList()) {
                Matcher m = dated.matcher(z.getFileName().toString());
                if (!m.matches() || !Files.isRegularFile(z)) continue;
                try (PlainCopies plain = PlainCopies.open(); ZipFile zip = new ZipFile(plain.in(z).toFile())) {
                    boolean has = named.stream().anyMatch(i -> zip.getEntry(i) != null);
                    if (!has && !theCopies.isEmpty()) has = zip.stream().anyMatch(e -> e.getName().startsWith(inCollections) && theCopies.contains(lastPart(e.getName())));
                    if (has) days.add(m.group(1));
                } catch (IOException e) { days.add(m.group(1)); }
            }
        } catch (IOException e) { return ""; }
        if (days.isEmpty()) return "";
        String newest = days.get(days.size() - 1), until;
        try { until = LocalDate.parse(newest).plusDays(Backup.KEEP).toString(); } catch (RuntimeException e) { until = ""; }
        return (days.size() == 1 ? "The library's nightly backup of " + newest + " still holds the picture" : "The library's nightly backups of " + listed(days) + " still hold the picture")
                + " (in " + dir + "); " + Backup.KEEP + " backups are kept, one a night, so " + (days.size() == 1 ? "it goes" : "the last of them goes")
                + (until.isEmpty() ? " as newer ones are made" : " on " + until) + ", or now if you delete " + (days.size() == 1 ? "that file" : "those files")
                + "; a library restored from " + (days.size() == 1 ? "it" : "one of them") + " has the picture again.";
    }

    /**
     * The conversations' lists of pictures found ({@code <conversation>.jsonl.images}, what "keep them" refers to) that name the picture:
     * its row there is written again without its title and address when the picture is removed. Only small lists are read (a list holds
     * at most {@link Images#MOST} candidates).
     */
    static List<Shown> foundLists(LibraryStore store, List<Needle> names) {
        List<Shown> out = new ArrayList<>();
        if (names.isEmpty()) return out;
        Path chat = Librarian.Session.dir(store);
        Scan none = new Scan();
        for (Path p : files(chat, ".jsonl.images", true, none, store.root(), f -> "a folder of conversations", 0)) {
            try { if (Files.size(p) <= 1 << 20 && holds(p, names)) { String s = stem(p, ".jsonl.images"); out.add(new Shown("list", rel(store.root(), p), "the list of pictures found in " + conversationSaid(chat, p, s))); } }
            catch (IOException ignored) { }
        }
        return out;
    }

    /** A list of pictures found, its rows naming the picture written without its title, address, page or the engine's words; whether one was. */
    static boolean rewriteList(Path list, String id, String name, String locator) throws IOException {
        JsonNode all = JSON.readTree(Files.readString(list, StandardCharsets.UTF_8));
        if (!(all instanceof ArrayNode rows)) return false;
        String web = locator == null ? "" : locator.strip();
        boolean any = false;
        for (JsonNode r : rows) {
            if (!(r instanceof ObjectNode o)) continue;
            String image = o.path("image").asText("");
            boolean it = (!name.isEmpty() && image.equals("/images/" + name)) || (!id.isEmpty() && image.equals(id)) || (!web.isEmpty() && image.equals(web));
            if (!it) continue;
            for (String k : List.of("page", "title", "thumbnail", "caption", "said", "why", "criteria")) o.remove(k);
            o.put("image", "");
            o.put("removed", true);
            any = true;
        }
        if (any) AtomicWrite.bytes(list, JSON.writeValueAsBytes(rows));
        return any;
    }
    private static final ObjectMapper JSON = new ObjectMapper();

    /**
     * What a plan read of the library: the places that show the picture; those that could not be read, and so may (such a place is
     * never skipped, since the picture may be shown there); and the other picture entries that use its file.
     */
    static final class Scan {
        final List<Shown> shown = new ArrayList<>(), unreadable = new ArrayList<>();
        final List<String> shared = new ArrayList<>();
        void unread(String kind, String id, String said, IOException e) { unreadable.add(new Shown(kind, id, said, reason(e))); }
        /** Whether a file shows the picture: a file gone meanwhile shows nothing; one that cannot be read is put on the list. */
        void look(Path p, List<Needle> needles, String kind, String id, String said) {
            try { if (holds(p, needles)) shown.add(new Shown(kind, id, said)); }
            catch (NoSuchFileException gone) { /* deleted while the scan ran: it shows nothing now */ }
            catch (IOException e) { unread(kind, id, said, e); }
        }
    }

    /**
     * Where the library shows a kept picture, each place by its id and never by its words: a report or a claim whose text holds the
     * entry's id, its address under /images/, or the web address the picture was kept from, whole (a claim's source is that address;
     * {@link #endsHere}); a conversation, the owner's, a paired phone's or a reader's, where a picture placed under a reply is saved as
     * its /images/ line and "(kept as …)"; another entry of the shelves, where a document read in shows the pictures read out of it; a
     * report's translation, which carries the report's picture lines; and a run still going whose own record names the picture: a job
     * in the job list (its record, its trace, its collection's manifest), or a run that is no job, by its hold ({@link PictureStamps}). A
     * collection shows its own small copies and an export carries the picture's bytes: neither is a place it is shown from. Only regular
     * files are opened, each read as a stream in bounded memory ({@link #holds}); a file or a folder that cannot be read is put on the
     * scan's list. The same pass finds the other picture entries that use the file. With {@code since} (milliseconds, 0 for all), only
     * the files written at or after it are read: the look again just before a removal acts, for a place written since its plan.
     */
    static void look(LibraryStore store, Path raw, String id, String name, String locator, Scan scan, long since) {
        List<Needle> shows = new ArrayList<>(List.of(Needle.of(id, false)));
        if (!name.isEmpty()) shows.add(Needle.of("/images/" + name, false));
        List<Needle> cites = new ArrayList<>(shows);
        String web = locator == null ? "" : locator.strip();
        if (web.matches("(?i)^https?://\\S+$")) cites.add(Needle.of(web, true));
        Path root = store.root();
        for (Path p : files(store.investigationsDir(), ".md", false, scan, root, f -> "the folder of reports", since)) { String s = stem(p, ".md"); scan.look(p, cites, "report", s, "the report " + s); }
        for (Path p : files(store.findingsDir(), ".md", false, scan, root, f -> "the folder of claims", since)) { String s = stem(p, ".md"); scan.look(p, cites, "claim", s, "the claim " + s); }
        Path chat = Librarian.Session.dir(store);
        for (Path p : files(chat, ".jsonl", true, scan, root, f -> conversationsSaid(chat, f), since)) { String s = stem(p, ".jsonl"); scan.look(p, shows, "conversation", s, conversationSaid(chat, p, s)); }
        for (Path p : rawEntries(store, scan, since)) {
            if (p.equals(raw)) continue;
            String n = p.getFileName().toString();
            Map<String, String> h;
            try { h = head(p); } catch (NoSuchFileException gone) { continue; } catch (IOException e) { scan.unread("entry", n, entrySaid(p), e); continue; }
            if (Images.KIND.equals(h.get("kind"))) { if (!name.isEmpty() && lastPart(h.get("image")).equals(name)) scan.shared.add(n); }
            else if (!Images.REMOVED_KIND.equals(h.get("kind"))) scan.look(p, shows, "entry", n, entrySaid(p));
        }
        for (Path p : files(root.resolve("translations"), ".json", false, scan, root, f -> "the folder of translations", since)) {
            String s = stem(p, ".json"); int dot = s.lastIndexOf('.');
            scan.look(p, shows, "translation", s, dot > 0 ? "the translation of " + s.substring(0, dot) + " (" + s.substring(dot + 1) + ")" : "the translation " + s);
        }
        stillGoing(store, shows, scan);
    }

    /**
     * The runs still going that name the picture (2026-12-06: a run handed the picture writes no report until it ends): every job in the
     * job list's active folder, by its record, its trace ({@code catalog/traces/<job>.jsonl}, written as the run goes) and its
     * collection's manifest; and every hold of a run that is no job, while the process that holds it lives. Read whole each time: there
     * are few, and a place written since the plan began may be one of them.
     */
    static void stillGoing(LibraryStore store, List<Needle> shows, Scan scan) {
        Path root = store.root(), active = root.resolve("catalog").resolve("jobs").resolve("active");
        // a job is going while the service that runs the library's jobs lives, by the library's own test of it (its lease: Lease.Holder.live);
        // a job left in the list with no live service is taken up again when the service next starts, so it may still be going
        boolean serviceLives;
        try { Lease.Holder holder = Lease.holder(store); serviceLives = holder != null && holder.live(); } catch (IOException e) { serviceLives = false; }
        for (Path rec : files(active, ".json", false, scan, root, f -> "the folder of the runs going now", 0)) {
            String job = stem(rec, ".json");
            String said = serviceLives ? "the run " + job + ", which is still going" : "the run " + job + ", which may still be going: it is taken up again when the library's service next starts";
            List<Path> records = new ArrayList<>(List.of(rec));
            Path trace = RunTrace.fileFor(store, job), manifest = root.resolve("catalog").resolve("images").resolve("collections").resolve(job).resolve("manifest.json");
            if (Files.isRegularFile(trace)) records.add(trace);
            if (Files.isRegularFile(manifest)) records.add(manifest);
            for (Path p : records) {
                int before = scan.shown.size() + scan.unreadable.size();
                scan.look(p, shows, "run", job, said);
                if (scan.shown.size() + scan.unreadable.size() > before) break;   // once for a run, by whichever of its records said it
            }
        }
        for (Path f : files(PictureStamps.holdsDir(store), ".txt", false, scan, root, x -> "the folder of the runs' holds", 0)) {
            try {
                if (Files.size(f) > 1 << 20) { scan.unreadable.add(new Shown("run", stem(f, ".txt"), "a run's hold " + f.getFileName(), "it is larger than a hold can be")); continue; }
                PictureStamps.Holder h = PictureStamps.read(f);
                if (!h.alive()) continue;   // its process is gone, or it gives no real start: the run ended, or holds nothing
                for (Needle n : shows) {
                    String needle = new String(n.bytes(), StandardCharsets.UTF_8);
                    if (h.entries().stream().anyMatch(e -> e.equals(needle) || ("/images/" + e).equals(needle))) {
                        scan.shown.add(new Shown("run", stem(f, ".txt"), h.here() ? "a run that is still going (started " + when(f) + ")"
                                : "a run on " + h.host() + " that may still be going (started " + when(f) + ")"));
                        break;
                    }
                }
            } catch (NoSuchFileException gone) { /* the run ended while it was read */ }
            catch (IOException e) { scan.unread("run", stem(f, ".txt"), "a run's hold " + f.getFileName(), e); }
        }
    }

    /** When a hold was made, from its name: the date and the time of day, in this machine's zone. */
    static String when(Path hold) {
        Matcher m = Pattern.compile("^run-\\d+-(\\d{10,})-\\d+\\.txt$").matcher(hold.getFileName().toString());
        if (!m.find()) return "at a moment its hold does not say";
        return DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm").withZone(ZoneId.systemDefault()).format(Instant.ofEpochMilli(Long.parseLong(m.group(1))));
    }

    /** The other picture entries whose file has this name, read again just before the file goes; an entry that cannot be read is put on the scan's list. */
    static List<String> sharers(LibraryStore store, Path raw, String name, Scan scan) {
        List<String> out = new ArrayList<>();
        if (name.isEmpty()) return out;
        for (Path p : rawEntries(store, scan)) {
            if (p.equals(raw)) continue;
            try { Map<String, String> h = head(p); if (Images.KIND.equals(h.get("kind")) && lastPart(h.get("image")).equals(name)) out.add(p.getFileName().toString()); }
            catch (NoSuchFileException gone) { /* gone meanwhile */ }
            catch (IOException e) { scan.unread("entry", p.getFileName().toString(), entrySaid(p), e); }
        }
        return out;
    }

    /** An entry of the shelves as a sentence names it. */
    static String entrySaid(Path p) { return "the entry " + p.getFileName() + " on the shelves"; }

    /** A folder of conversations as a sentence names it: whose, never what is in it. */
    static String conversationsSaid(Path chat, Path f) {
        String rel = chat.relativize(f).toString().replace('\\', '/');
        if (rel.isEmpty()) return "the folder of conversations";
        if (rel.equals("phone")) return "the folder of paired phones' conversations";
        if (rel.equals("readers")) return "the folder of readers' conversations";
        if (rel.startsWith("phone/")) return "a paired phone's folder of conversations (" + "catalog/chat/" + rel + ")";
        if (rel.startsWith("readers/")) return "a reader's folder of conversations (" + "catalog/chat/" + rel + ")";
        return "a folder of conversations";
    }

    /**
     * A conversation as a sentence names it: whose, its id and the day it began, never its words; a reader's or a paired phone's with
     * the folder it is in, where the owner finds its file.
     */
    static String conversationSaid(Path chat, Path p, String id) {
        String rel = chat.relativize(p).toString().replace('\\', '/');
        Matcher m = BEGUN.matcher(id);
        String begun = m.find() ? " (begun " + m.group(1) + ")" : "";
        if (rel.startsWith("phone/") || rel.startsWith("readers/"))
            return (rel.startsWith("phone/") ? "a paired phone's conversation " : "a reader's conversation ") + id + begun + ", in catalog/chat/" + rel.substring(0, rel.lastIndexOf('/'));
        return "the conversation " + id + begun;
    }
    private static final Pattern BEGUN = Pattern.compile("^C-(\\d{4}-\\d{2}-\\d{2})");

    /**
     * The regular files of a folder whose names end in {@code end}, in name order, with {@code deep} those of its folders too; a link to a
     * regular file counts, a pipe, a device, a socket or a link to a folder never. With {@code since} (milliseconds), only those written at
     * or after it. A folder that cannot be read is put on the scan's list as {@code said} names it, by its path in the library; none when
     * the folder is not there.
     */
    static List<Path> files(Path dir, String end, boolean deep, Scan scan, Path root, Function<Path, String> said, long since) {
        if (!Files.isDirectory(dir)) return List.of();
        List<Path> out = new ArrayList<>();
        try {
            Files.walkFileTree(dir, Set.of(), deep ? Integer.MAX_VALUE : 1, new SimpleFileVisitor<>() {
                @Override public FileVisitResult visitFile(Path f, BasicFileAttributes a) {
                    if (!f.getFileName().toString().endsWith(end) || !(a.isRegularFile() || (a.isSymbolicLink() && Files.isRegularFile(f)))) return FileVisitResult.CONTINUE;
                    if (since > 0) { try { if (Files.getLastModifiedTime(f).toMillis() < since) return FileVisitResult.CONTINUE; } catch (IOException e) { /* read below, where it is said */ } }
                    out.add(f);
                    return FileVisitResult.CONTINUE;
                }
                @Override public FileVisitResult visitFileFailed(Path f, IOException e) {
                    if (e instanceof NoSuchFileException) return FileVisitResult.CONTINUE;   // gone meanwhile
                    if (Files.isDirectory(f, LinkOption.NOFOLLOW_LINKS)) scan.unread("folder", rel(root, f), said.apply(f), e);
                    else if (f.getFileName().toString().endsWith(end)) scan.unread("file", rel(root, f), "the file " + rel(root, f), e);
                    return FileVisitResult.CONTINUE;
                }
            });
        } catch (IOException e) { scan.unread("folder", rel(root, dir), said.apply(dir), e); }
        out.sort(null);
        return out;
    }

    static String rel(Path root, Path p) { try { return root.relativize(p).toString().replace('\\', '/'); } catch (IllegalArgumentException e) { return p.getFileName().toString(); } }

    /** One string a scan looks for, as UTF-8 bytes; {@code whole}: an address, found only where it ends ({@link #endsHere}). */
    record Needle(byte[] bytes, boolean whole) {
        static Needle of(String s, boolean whole) { return new Needle(s.getBytes(StandardCharsets.UTF_8), whole); }
        /** The needle as a string of one char a byte, as {@link #holds} searches a chunk. */
        String latin1() { return new String(bytes, StandardCharsets.ISO_8859_1); }
    }

    /** How much of a file a scan holds at once, besides the few bytes carried over from the chunk before. */
    static final int CHUNK = 1 << 16;

    /**
     * Whether a file holds any of the needles, read as a stream a chunk at a time, so memory stays bounded whatever its size. Each chunk is
     * searched whole, as a string of one char a byte, by the platform's own search (2026-12-06: a byte at a time was four or five times
     * slower than reading the file). The last bytes of each chunk (the longest needle and two more) are carried into the next, so a needle
     * across a chunk's edge is found, and an address's end is read with what follows it.
     */
    static boolean holds(Path p, List<Needle> needles) throws IOException {
        int longest = 0;
        for (Needle n : needles) longest = Math.max(longest, n.bytes().length);
        int carry = longest + 2;
        byte[] buf = new byte[CHUNK + carry];
        String[] as = new String[needles.size()];
        for (int i = 0; i < as.length; i++) as[i] = needles.get(i).latin1();
        int have = 0;
        try (InputStream in = Files.newInputStream(p)) {
            while (true) {
                int r = in.readNBytes(buf, have, buf.length - have);
                boolean end = have + r < buf.length;
                have += r;
                int limit = end ? have : have - carry;   // a match that starts past it is read again in the next chunk, with what follows it
                String window = new String(buf, 0, have, StandardCharsets.ISO_8859_1);
                for (int i = 0; i < as.length; i++) if (found(window, buf, have, limit, as[i], needles.get(i).whole())) return true;
                if (end) return false;
                System.arraycopy(buf, have - carry, buf, 0, carry);
                have = carry;
            }
        }
    }

    /** Whether a needle starts before {@code limit} in the window, an address only where it ends. */
    static boolean found(String window, byte[] b, int have, int limit, String needle, boolean whole) {
        for (int from = 0; ; ) {
            int i = window.indexOf(needle, from);
            if (i < 0 || i >= limit) return false;
            if (!whole || endsHere(b, i + needle.length(), have)) return true;
            from = i + 1;
        }
    }

    /**
     * Whether an address ends at {@code at} (2026-12-06, the owner's rule): it goes on only into an ASCII letter or digit or one of
     * {@code -_~%}, or into a {@code /} or a {@code .} that is itself followed by one of those; anything else ends it, and it is this
     * address (the safe side: the picture is taken to be shown there). So {@code …/1} is not {@code …/10/report.html} nor
     * {@code …/1.html}, and it is the {@code …/1} of {@code **…/1**}, {@code …/1;}, {@code …/1#top}, {@code …/1?w=200}, {@code …/1/},
     * {@code （…/1）} and {@code …/1。}.
     */
    static boolean endsHere(byte[] b, int at, int have) {
        if (at >= have) return true;
        int c = b[at] & 0xff;
        if (goesOn(c)) return false;
        if (c != '/' && c != '.') return true;
        return at + 1 >= have || !goesOn(b[at + 1] & 0xff);
    }

    /** A byte an address goes on into: an ASCII letter or digit, or one of -_~%. */
    static boolean goesOn(int c) { return (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9') || c == '-' || c == '_' || c == '~' || c == '%'; }

    /** The most of an entry's head read: its lines up to the closing ---, at most 64 of them, in at most 64 KB. */
    static final int HEAD_MOST = 1 << 16;

    /** An entry's head, read as far as its closing --- and no further: each line's name and value, the first of a name kept. */
    static Map<String, String> head(Path p) throws IOException {
        ByteArrayOutputStream got = new ByteArrayOutputStream();
        try (InputStream in = Files.newInputStream(p)) {
            byte[] b = new byte[4096];
            while (got.size() < HEAD_MOST) {
                int r = in.read(b, 0, Math.min(b.length, HEAD_MOST - got.size()));
                if (r < 0) break;
                got.write(b, 0, r);
                if (closed(got.toString(StandardCharsets.UTF_8))) break;
            }
        }
        Map<String, String> out = new LinkedHashMap<>();
        String[] lines = got.toString(StandardCharsets.UTF_8).split("\n", 65);
        for (int n = 0; n < Math.min(lines.length, 64); n++) {
            String l = lines[n];
            if (n > 0 && l.equals("---")) break;
            int c = l.indexOf(": ");
            if (c > 0) out.putIfAbsent(l.substring(0, c), l.substring(c + 2).strip());
        }
        return out;
    }

    /** Whether the text read so far holds a head's closing line, or 64 lines. */
    private static boolean closed(String s) { return s.indexOf("\n---\n", 3) >= 0 || s.chars().filter(ch -> ch == '\n').count() >= 64; }

    /** The SHA-256 of a regular file's bytes, read as a stream; a file of another kind is not opened. */
    static String sha256(Path p) throws IOException {
        if (!Files.isRegularFile(p)) throw new FileSystemException(p.getFileName().toString(), null, "it is not a regular file");
        MessageDigest d;
        try { d = MessageDigest.getInstance("SHA-256"); } catch (NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
        try (InputStream in = Files.newInputStream(p)) {
            byte[] b = new byte[CHUNK];
            for (int r; (r = in.read(b)) > 0; ) d.update(b, 0, r);
        }
        return HexFormat.of().formatHex(d.digest());
    }

    static String stem(Path p, String end) { String n = p.getFileName().toString(); return n.endsWith(end) ? n.substring(0, n.length() - end.length()) : n; }

    /** Parts as a sentence lists them: "a", "a and b", "a, b and c"; past six, the first five and how many more. */
    static String listed(List<String> parts) {
        List<String> l = parts.size() > 6 ? new ArrayList<>(parts.subList(0, 5)) : new ArrayList<>(parts);
        if (parts.size() > 6) l.add((parts.size() - 5) + " more");
        return l.size() <= 1 ? String.join("", l) : String.join(", ", l.subList(0, l.size() - 1)) + " and " + l.get(l.size() - 1);
    }

    /**
     * Why a kept picture is replaced rather than deleted, as a sentence says it, without the last full stop: where it is shown (a run still
     * going among them), what could not be read and may show it, and that it was kept or handed out a moment ago. Empty for a clean removal.
     */
    public static String whyReplaced(KeptPicture k) {
        List<String> parts = new ArrayList<>();
        if (k.fileIsTile() && !k.collectionOnly()) parts.add("its replacement by an \"Image removed\" picture was begun and not finished");
        if (k.begun() && !k.fileIsTile()) parts.add("a removal of it was begun and is not finished, its row already out of the search index");
        if (!k.shownIn().isEmpty()) parts.add("it is shown in " + listed(k.shownIn().stream().map(Shown::said).toList()));
        if (!k.unreadable().isEmpty()) parts.add(unreadSaid(k.unreadable()) + ", and " + (k.unreadable().size() == 1 ? "it" : "they") + " may show the picture");
        if (k.fresh()) parts.add("it was kept or handed out less than a minute ago, and something may be using it");
        return String.join("; ", parts);
    }

    /** Places that could not be read, as a sentence says them: "the claim F-1 could not be read (permission was refused)". */
    static String unreadSaid(List<Shown> u) {
        if (u.size() == 1) return u.get(0).said() + " could not be read (" + u.get(0).why() + ")";
        return listed(u.stream().map(x -> x.said() + " (" + x.why() + ")").toList()) + " could not be read";
    }

    static String cap(String s) { return s.isEmpty() ? s : Character.toUpperCase(s.charAt(0)) + s.substring(1); }

    /** Why a part could not be done, in words, never an exception's name. */
    static String reason(IOException e) {
        if (e instanceof AccessDeniedException) return "permission was refused";
        if (e instanceof LockObtainFailedException) return "another program is writing to it";
        if (e instanceof FileSystemException fs && fs.getReason() != null && !fs.getReason().isBlank()) return fs.getReason();
        return "the system refused it";
    }

    /** Whether a run made the claim: a source says "cited by I-…", which the review writes when a run files a new claim. A run that
     *  confirmed a claim already held writes "corroborates, from I-…", and one that met it again "met again in"/"said again in". */
    static boolean madeByARun(Finding f) {
        for (Finding.Source s : f.sources()) if (s.whyItMatters() != null && Cataloger.MADE_BY.matcher(s.whyItMatters()).find()) return true;
        return false;
    }

    /** Whether a claim's sources name the run at all: made, confirmed or met again by it. */
    static boolean citesRun(Finding f, String invId) {
        for (Finding.Source s : f.sources()) { Matcher m = Cataloger.FROM_RUN.matcher(s.whyItMatters()); while (m.find()) if (m.group(1).equals(invId)) return true; }
        return false;
    }

    /** Whether some other report lists the claim or the claim's sources name some other run. */
    static boolean citedByAnother(LibraryStore store, Finding f, String invId) throws IOException {
        for (Finding.Source s : f.sources()) { Matcher m = Cataloger.FROM_RUN.matcher(s.whyItMatters()); while (m.find()) if (!m.group(1).equals(invId) && store.investigation(m.group(1)) != null) return true; }
        if (Files.isDirectory(store.investigationsDir())) {
            try (var files = Files.list(store.investigationsDir())) {
                for (Path p : (Iterable<Path>) files::iterator) {
                    String other = p.getFileName().toString().replaceFirst("\\.md$", "");
                    if (other.equals(invId)) continue;
                    Investigation o = store.investigation(other);
                    if (o != null && o.findings().contains(f.id())) return true;
                }
            }
        }
        return false;
    }

    /** Carry the plan out: files deleted, the index told, the changes log written, the report's list of claims pruned when it stays. */
    public static Done apply(LibraryStore store, Plan plan, String who) throws IOException {
        if (plan.picture() != null) return applyPicture(store, plan, who);
        List<String> removed = new ArrayList<>();
        LibrarianIndex index = new LibrarianIndex(store);
        for (String fid : plan.claimsGo()) {
            Path p = LibraryStore.under(store.findingsDir(), fid + ".md");
            if (p == null || !Files.exists(p)) continue;
            Files.delete(p);
            try { index.remove(fid); } catch (IOException ignored) { }
            Changes.append(store, "finding", fid, "removed", "by " + who + (plan.kind().equals("investigation") ? ", with " + plan.id() : ""));
            removed.add(fid);
        }
        if (plan.reportGoes()) {
            Path p = LibraryStore.under(store.investigationsDir(), plan.id() + ".md");
            if (p != null && Files.exists(p)) {
                Files.delete(p);
                try { index.remove(plan.id()); } catch (IOException ignored) { }
                Changes.append(store, "investigation", plan.id(), "removed", "by " + who + (plan.claimsGo().isEmpty() ? "" : ", with " + plan.claimsGo().size() + " claim(s)"));
                removed.add(plan.id());
                Files.deleteIfExists(ReportStanding.setAsideFile(store, plan.id()));   // a write-up that was set aside for it goes with the report
            }
        } else if (plan.kind().equals("investigation") && !plan.claimsGo().isEmpty()) {
            Investigation inv = store.investigation(plan.id());
            if (inv != null) {
                List<String> left = new ArrayList<>(inv.findings()); left.removeAll(plan.claimsGo());
                store.write(inv.withFindings(left));
            }
        }
        store.circulate("remove", who + " :: " + plan.id() + " (" + plan.what() + ") — " + removed.size() + " gone" + (plan.claimsStay().isEmpty() ? "" : ", " + plan.claimsStay().size() + " claim(s) kept: cited elsewhere"));
        return new Done(plan, removed);
    }

    /**
     * How long a picture's removal waits for another writer of the search index, and for another removal: five seconds, its own
     * (2026-12-06). A writer's own wait is a quarter of an hour, which a person at the command line would sit through with nothing said;
     * a rebuild holds the index for minutes, and then nothing is done and the person is told to come back.
     */
    static final long INDEX_WAIT_MS = 5_000, LOCK_WAIT_MS = 5_000;

    /** For a test: run between the plan and the act, as a run that keeps the same picture again, or a second removal, would. */
    static volatile Runnable betweenPlanAndAct;

    /** For a test: run inside the removals' lock, before anything is looked at again. */
    static volatile Runnable insideTheLock;

    /** For a test: run outside the removals' lock just before the index row is asked for (its own five seconds' wait). */
    static volatile Runnable beforeTheIndex;

    /** For a test: run after the index row went, just before the file is looked at once more. */
    static volatile Runnable beforeTheFile;

    /** The in-process half of the removals' lock, by the library's catalog folder's real path: one library under two spellings is one lock. */
    private static final Map<String, ReentrantLock> LOCKS = new ConcurrentHashMap<>();

    /**
     * A kept picture's removal ({@link Act}): the picture looked at again under the removals' lock, waited for {@link #LOCK_WAIT_MS} at
     * most (then nothing is done and the sentence says another removal is running); then, outside the lock, the index row, with {@link
     * #INDEX_WAIT_MS} (nothing that waits for the index's writer is done inside the lock); then under it again the picture looked at once
     * more just before its file is deleted or replaced, and the entry last; then, outside it, its collections' entries in the index. A
     * clean plan that a look again finds changed (kept or handed out since, newly shown, a run that names it) is carried out as a
     * replacement, the safe one of the two. A part that fails is said, the entry stays, and the same call finishes it. The change line
     * says what was done and what was not, and none is written when nothing was done. Nothing here throws to the caller: every outcome is
     * in the {@link Done}.
     */
    static Done applyPicture(LibraryStore store, Plan plan, String who) { return applyPicture(store, plan, who, null); }

    /**
     * The same; {@code waiting} is told once when another program is writing a removed picture's words out of the index's files and this
     * removal waits for it before its act (2026-12-06): one program writes the index at a time, and the act takes the index's lock for a
     * moment. The rewrite this act owes is begun once the removals' lock is let go ({@link IndexRewrites#kick}).
     */
    static Done applyPicture(LibraryStore store, Plan plan, String who, Runnable waiting) { return applyPicture(store, plan, who, false); }

    /**
     * The same; {@code force}: carried out as a replacement whatever the plan says (a removal stopped part-way, finished by the service's
     * start, {@link #finishCut}). Another program's rewrite of the index's files is never waited for: the removal's own wait for the
     * index is its five seconds, and then it does nothing and says so (2026-12-07, the sixth review).
     */
    static Done applyPicture(LibraryStore store, Plan plan, String who, boolean force) {
        Runnable hook = betweenPlanAndAct;
        if (hook != null) hook.run();
        // this removal's marker first, kept fresh while it acts: no other program begins a rewrite of the index's files meanwhile
        Path marker = IndexRewrites.acting(store);
        try {
            Act act = new Act(store, plan, who, marker, force);
            Done d = underTheLock(store, plan, act::first);   // looked at again
            if (d != GO) return d;
            if (!plan.picture().collectionOnly()) {
                d = act.index();   // the row out of the index, outside the lock: nothing waits for the index's writer inside it
                if (d != GO) return d;
                d = underTheLock(store, plan, act::rest);   // looked at once more, then the files and the entry
                if (d.stop() != Stop.none && d.stop() != Stop.already_removed && d.stop() != Stop.finished_elsewhere) d = act.cut(d);   // the row is out already: the rest is a part not done
            } else d = underTheLock(store, plan, act::collectionOnly);
            return act.entries(d);   // its collections' entries in the index, outside the lock
        } finally {
            IndexRewrites.doneActing(marker);
            IndexRewrites.kick(store);
        }
    }

    /**
     * A removal whose program ended after its row left the index and before its own work was done: finished by the service's start as a
     * replacement, the safe one of the two, with its change line ({@link IndexRewrites}, 2026-12-07).
     */
    static Done finishCut(LibraryStore store, Plan plan) { return applyPicture(store, plan, "the library's service, finishing a removal that stopped part-way", true); }

    /** A part-way removal's why: its row out, the rest not had (the lock); the same call and the next start finish it. */
    static final String CUT = "cut";

    /** The sentinel between a removal's phases: nothing to stop for, the act goes on. */
    private static final Done GO = new Done(null, List.of());

    /** {@code work} under the removals' lock, or a stop when it cannot be had in time or at all. */
    static Done underTheLock(LibraryStore store, Plan plan, Supplier<Done> work) {
        Held held;
        try { held = take(store, LOCK_WAIT_MS, A_REMOVAL); }
        catch (IOException e) { return stopped(plan, Stop.not_locked, reason(e)); }
        catch (UncheckedIOException e) { return stopped(plan, Stop.not_locked, reason(e.getCause())); }
        if (held == null) return stopped(plan, Stop.removal_running, "");
        try (held) { return work.get(); }
        catch (UncheckedIOException e) { return stopped(plan, Stop.not_locked, reason(e.getCause())); }
    }

    /** The removals' lock as one holder has it: the in-process lock, and the file's lock when this is the thread's outermost hold. */
    static final class Held implements AutoCloseable {
        private final ReentrantLock jvm;
        private final FileChannel channel;
        private final FileLock file;
        private final String key;
        Held(ReentrantLock jvm, FileChannel channel, FileLock file, String key) { this.jvm = jvm; this.channel = channel; this.file = file; this.key = key; }
        @Override public void close() {
            if (key != null) HOLDERS.remove(key);
            try { if (file != null) file.release(); } catch (IOException ignored) { }
            try { if (channel != null) channel.close(); } catch (IOException ignored) { }
            jvm.unlock();
        }
    }

    /**
     * The removals' lock (2026-12-06: a removal's act, and every keep and hand-out of a kept picture, hold it): the in-process lock by the
     * library's catalog folder's real path, then the lock on {@code catalog/.lock-remove-picture} that keeps two programs apart, waited for
     * {@code waitMs} together. A thread that holds it already has it again at once. Null when it could not be had in time; throws when the
     * lock's file could not be made or opened.
     */
    static Held take(LibraryStore store, long waitMs) throws IOException { return take(store, waitMs, "something of this program"); }

    /** Who holds the removals' lock in this process, by the library's catalog folder: a removal, a keep or a hand-out, a rewrite's start. */
    private static final Map<String, String> HOLDERS = new ConcurrentHashMap<>();

    /** Who held the removals' lock when this thread's last take could not have it in time, as a sentence names it; "" when it had it. */
    private static final ThreadLocal<String> HELD_BY = ThreadLocal.withInitial(() -> "");

    /** The same, {@code what} naming the taker for one that waits on it meanwhile ("a removal", "a keep or a hand-out of a picture"). */
    static Held take(LibraryStore store, long waitMs, String what) throws IOException {
        Path catalog = store.root().resolve("catalog");
        Files.createDirectories(catalog);
        String key = catalog.toRealPath().toString();
        ReentrantLock jvm = LOCKS.computeIfAbsent(key, k -> new ReentrantLock());
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(waitMs);
        HELD_BY.set("");
        try { if (!jvm.tryLock(waitMs, TimeUnit.MILLISECONDS)) { HELD_BY.set(HOLDERS.getOrDefault(key, "")); return null; } }
        catch (InterruptedException e) { Thread.currentThread().interrupt(); return null; }
        if (jvm.getHoldCount() > 1) return new Held(jvm, null, null, null);   // this thread holds it already, and the file's lock with it
        FileChannel ch = null;
        try {
            NotHolder.check(store.root());
            ch = FileChannel.open(catalog.resolve(".lock-remove-picture"), StandardOpenOption.CREATE, StandardOpenOption.WRITE);
            while (true) {
                FileLock got;
                try { got = ch.tryLock(); } catch (OverlappingFileLockException inThisProcess) { got = null; }   // held here under another spelling: waited for as another's
                if (got != null) { HOLDERS.put(key, what); return new Held(jvm, ch, got, key); }
                if (System.nanoTime() > deadline) { HELD_BY.set("another program"); break; }
                try { Thread.sleep(100); } catch (InterruptedException e) { Thread.currentThread().interrupt(); break; }
            }
        } catch (IOException | RuntimeException e) {
            if (ch != null) try { ch.close(); } catch (IOException ignored) { }
            jvm.unlock();
            throw e;
        }
        try { ch.close(); } catch (IOException ignored) { }
        jvm.unlock();
        return null;
    }

    /** What takes the removals' lock, as a sentence names it to one that waits on it. */
    static final String A_REMOVAL = "a removal", KEEP_OR_HAND_OUT = "a keep or a hand-out of a picture", A_REWRITE = "the start of a rewrite of the search index's files";

    /** A piece of work that may fail with a reason in words. */
    @FunctionalInterface public interface Work<T> { T run() throws IOException; }

    /** Why this thread's last keep or hand-out went on without the removals' lock; "" when it had it. */
    private static final ThreadLocal<String> UNLOCKED = ThreadLocal.withInitial(() -> "");

    /** Why this thread's keeps since the last call went on without the removals' lock ("" when they had it), and forgets it: for a run's trace. */
    public static String keptWithoutTheLock() { String s = UNLOCKED.get(); UNLOCKED.remove(); return s; }

    /**
     * {@code work}, a keep or a hand-out of a kept picture, under the removals' lock (2026-12-06): its check, its stamp and what it hands
     * back fall either before a removal's last look, which then sees the stamp, or after the removal's act, where it meets no file or the
     * tile. The lock is waited for {@link #LOCK_WAIT_MS}; when it cannot be had the work goes on as it did before the lock was there, and
     * {@link #keptWithoutTheLock} says so.
     */
    public static <T> T withoutARemoval(LibraryStore store, Work<T> work) throws IOException {
        if (store == null) return work.run();
        Held held;
        try { held = take(store, LOCK_WAIT_MS, KEEP_OR_HAND_OUT); }
        catch (IOException e) { UNLOCKED.set("the removals' lock could not be taken (" + reason(e) + ")"); return work.run(); }
        catch (UncheckedIOException e) { UNLOCKED.set("the removals' lock could not be taken (" + reason(e.getCause()) + ")"); return work.run(); }
        if (held == null) {   // who held it, only when this program knows: one of its own, by what it was taking it for, or another program
            String by = HELD_BY.get();
            UNLOCKED.set((by.isEmpty() ? "the removals' lock was held" : by + " held the removals' lock") + " for " + LOCK_WAIT_MS / 1000 + " seconds");
            return work.run();
        }
        try (held) { return work.run(); }
    }

    private static Done stopped(Plan plan, Stop stop, String why) { return new Done(plan, List.of(), List.of(), List.of(), false, "", false, "", false, stop, why); }

    /** What the look again found changed since the plan, as a sentence says it; null when nothing did. */
    static String changedSince(LibraryStore store, KeptPicture k, String id) throws IOException {
        long stamp = PictureStamps.stampOf(store, id);
        if (stamp != k.stamp()) return "it was kept or handed out again while the removal ran";
        if (!sha256(k.raw()).equals(k.entryHash())) return "its entry was written again while the removal ran";
        Path f = RemovedTile.pictureName(k.name()) ? Images.kept(store, k.name()) : null;
        if (f != null && RemovedTile.is(f)) return "its replacement by an \"Image removed\" picture was begun meanwhile";
        if (k.sha().length() >= 16) {
            List<String> held = Collection.holding(store, k.sha16());
            if (!held.isEmpty()) return "since the removal began, " + (held.size() == 1 ? "the collection " : "the collections ") + listed(held) + (held.size() == 1 ? " holds" : " hold") + " it";
        }
        Scan since = new Scan();
        Map<String, String> h = head(k.raw());
        look(store, k.raw(), id, k.name(), h.getOrDefault("url", ""), since, k.plannedAt() - 2_000);   // a file system's times are coarse: two seconds of margin
        if (!since.shown.isEmpty()) return "since the removal began, it is shown in " + listed(since.shown.stream().map(Shown::said).toList());
        if (!since.unreadable.isEmpty()) return "since the removal began, " + unreadSaid(since.unreadable) + ", and it may show the picture";
        return null;
    }

    /**
     * A kept picture's removal, in phases (2026-12-06, the fifth review: nothing that waits for the index's writer is done inside the
     * removals' lock): {@link #first} under the lock, the picture looked at again; {@link #index} outside it, the record of the rewrite
     * owed and the row out of the index; {@link #rest} under the lock, looked at once more, then the file, the collections' copies and
     * rows, the lists of pictures found, the entry and the change line; {@link #entries} outside it, the collections' entries' rows in
     * the index.
     */
    private static final class Act {
        final LibraryStore store; final Plan plan; final String who; final KeptPicture k; final String id; final Path marker;
        boolean replace; String switched = "", words = "";
        IndexRewrites.Rec before;
        final List<String> removed = new ArrayList<>(), done = new ArrayList<>(), notDone = new ArrayList<>(), collections = new ArrayList<>(), entries = new ArrayList<>();
        Act(LibraryStore store, Plan plan, String who, Path marker, boolean force) {
            this.store = store; this.plan = plan; this.who = who; this.k = plan.picture(); this.id = plan.id(); this.marker = marker; this.replace = force || !k.clean();
        }

        /** Under the lock: a second removal may have done it, a run may have kept it again. GO, or the stop. */
        Done first() {
            Runnable inside = insideTheLock;
            if (inside != null) inside.run();
            if (k.collectionOnly()) return GO;
            try {
                if (!Files.exists(k.raw(), LinkOption.NOFOLLOW_LINKS) || Images.REMOVED_KIND.equals(head(k.raw()).get("kind"))) return stopped(plan, Stop.already_removed, "");
                if (!replace) { String c = changedSince(store, k, id); if (c != null) { replace = true; switched = c; } }
            } catch (NoSuchFileException gone) { return stopped(plan, Stop.already_removed, ""); }
            catch (IOException e) { return stopped(plan, Stop.not_read, reason(e)); }
            return GO;
        }

        /**
         * Outside the lock: the index row, with a short wait of this call's own: while another program writes the index nothing is done,
         * rather than the file gone and the entry left for as long as a writer waits. The rewrite of the index's files that still hold its
         * words is owed first, its record written before the row goes, so whatever stops this process the service's next start finishes
         * it; the row then goes at once, committed, so no search finds it; and the files are written again here only when the segments
         * that hold it are small, else in the background after the answer (2026-12-06: 75 seconds for a picture in the owner's large
         * segment). GO, or the stop.
         */
        Done index() {
            before = IndexRewrites.read(store, id);
            // the record names this removal until its own work has ended: if its program ends first, the service's start finishes it
            try { IndexRewrites.removalBegins(store, id, marker, k.name()); }
            catch (IOException e) { return stopped(plan, Stop.index_refused, "the record of the rewrite of its words could not be written: " + reason(e)); }
            // until deleteNow returns the row is in the index (once it is out deleteNow returns, or throws Unmerged): whatever is thrown
            // before that, the record as it was and nothing done (2026-12-07)
            try {
                Runnable hook = beforeTheIndex;
                if (hook != null) hook.run();
                words = new LibrarianIndex(store).deleteNow(List.of(id), INDEX_WAIT_MS) ? WORDS_GONE : WORDS_BEING_REWRITTEN;
            }
            catch (LockObtainFailedException e) {   // another program holds the index: never waited for past five seconds; said why, when this library knows
                forgetOwed(store, id, before);
                return stopped(plan, IndexRewrites.runningElsewhere(store) ? Stop.index_rewriting : Stop.index_busy, "");
            }
            catch (LibrarianIndex.Unmerged e) { words = WORDS_BEING_REWRITTEN; }   // the row is out and the rewrite here failed: owed, in the background
            catch (IOException e) { forgetOwed(store, id, before); return stopped(plan, Stop.index_refused, reason(e)); }
            catch (RuntimeException | Error e) {
                forgetOwed(store, id, before);
                return stopped(plan, Stop.index_refused, e.getMessage() == null || e.getMessage().isBlank() ? "the system refused it" : e.getMessage());
            }
            // the row is out from here: whatever follows, the removal stays named until its own work has ended
            if (words.equals(WORDS_GONE)) { try { IndexRewrites.settled(store, id); } catch (IOException e) { words = WORDS_BEING_REWRITTEN; } }
            done.add(words.equals(WORDS_GONE) ? "its row and its words in the search index" : "its row in the search index");
            return GO;
        }

        /** The row is out of the index, and the rest could not be done (the lock not had): a part not done, which the same call finishes. */
        Done cut(Done stop) {
            String why = stop.stop() == Stop.removal_running ? "another removal was running in this library, or a picture was being kept" : stop.why();
            notDone.add("its file and its entry on the shelves (" + why + ")");
            boolean recorded = Changes.appended(store, "picture", id, "partly removed", "by " + who + "; done: " + listed(done) + "; not done: " + String.join("; ", notDone));
            return new Done(plan, removed, done, notDone, replace, switched, false, "", recorded, Stop.none, CUT, List.of(), false, k.remains(), words);
        }

        /**
         * Under the lock: looked at once more, then the file, the collections, the lists, the entry and the change line; the removal named
         * no more once this has ended. One that never ends (its program killed, or something thrown) stays named: the service's start
         * finishes it.
         */
        Done rest() {
            Done d = finishing();
            IndexRewrites.actEnded(store, id, marker);
            return d;
        }

        private Done finishing() {
            Runnable file = beforeTheFile;
            if (file != null) file.run();
            // a second removal may have done it while this one's row went, outside the lock; or, this one held past half a minute, the
            // library took it for stopped and finished it as a replacement (2026-12-07): said as that
            try {
                if (!Files.exists(k.raw(), LinkOption.NOFOLLOW_LINKS) || Images.REMOVED_KIND.equals(head(k.raw()).get("kind")))
                    return stopped(plan, IndexRewrites.taken(marker) ? Stop.finished_elsewhere : Stop.already_removed, "");
            }
            catch (NoSuchFileException gone) { return stopped(plan, Stop.already_removed, ""); }
            catch (IOException e) { return stopped(plan, Stop.not_read, reason(e)); }
            // looked at once more, just before the file: a clean removal that something changed in the meantime becomes a replacement
            if (!replace) {
                try { String c = changedSince(store, k, id); if (c != null) { replace = true; switched = c; } }
                catch (NoSuchFileException gone) { return stopped(plan, Stop.already_removed, ""); }
                catch (IOException e) { replace = true; switched = "its entry could not be read again just before the removal (" + reason(e) + ")"; }
            }
            // the file, when no other picture entry uses it: deleted, or replaced by the tile; then the entry last: deleted, or made a note
            boolean fileRemoved = false, noFile = false;
            String fileStays = "", fileNote = "";
            Scan last = new Scan();
            List<String> sharing = sharers(store, k.raw(), k.name(), last);
            boolean named = RemovedTile.pictureName(k.name());   // a tile is written, and a file deleted, only at a name of the form the library gives a picture
            if (!sharing.isEmpty()) { fileStays = "since another entry uses it"; fileNote = "its file " + k.file() + " stays: " + String.join(", ", sharing) + " uses it"; }
            else if (!last.unreadable.isEmpty()) { fileStays = "since " + unreadSaid(last.unreadable) + ", and it may use it"; fileNote = "its file " + k.file() + " stays: " + unreadSaid(last.unreadable) + ", and may use it"; }
            else if (k.name().isEmpty()) { fileNote = "it names no file"; noFile = true; }
            else if (!named) { fileNote = "its file " + k.file() + " was not there"; noFile = true; }
            else if (replace) {
                String sha16 = k.name().substring(0, 16);
                // the bytes remembered as removed first: from here on no keep and no collection takes them; then every collection's copy
                try { Images.markRemoved(store, sha16, k.name(), id); done.add("its bytes remembered as removed"); }
                catch (IOException e) { notDone.add("its bytes, to be remembered as removed (" + reason(e) + ")"); }
                for (String job : Collection.holding(store, sha16)) {
                    try { String entry = Collection.scrub(store, job, sha16); if (!entry.isEmpty()) entries.add(entry); collections.add(job); done.add("its small copy and its row in the collection " + job); }
                    catch (IOException e) { notDone.add("its small copy and its row in the collection " + job + " (" + reason(e) + ")"); }
                }
                Path f = Images.imagesDir(store).resolve(k.name());
                try {
                    if (Images.kept(store, k.name()) != null && RemovedTile.is(f)) fileNote = "its file " + k.file() + " already showed \"Image removed\"";
                    else { Files.createDirectories(f.getParent()); AtomicWrite.bytes(f, RemovedTile.forName(k.name())); done.add("its file " + k.file() + " replaced by an \"Image removed\" picture"); }
                } catch (IOException e) { notDone.add("its file " + k.file() + ", to be replaced by an \"Image removed\" picture (" + reason(e) + ")"); }
            } else {
                Path f = Images.kept(store, k.name());
                try { if (f != null && Files.deleteIfExists(f)) { fileRemoved = true; done.add("its file " + k.file()); } else fileNote = "its file " + k.file() + " was not there"; }
                catch (IOException e) { notDone.add("its file " + k.file() + " (" + reason(e) + ")"); }
            }
            String locator;
            try { locator = head(k.raw()).getOrDefault("url", ""); } catch (IOException e) { locator = ""; }
            List<String> left = k.remains();
            if (!switched.isEmpty()) {   // the look again found what the plan did not: what the removal cannot reach is read again, from the entry as it still is
                Scan now = new Scan();
                look(store, k.raw(), id, k.name(), locator, now, 0);
                List<String> files = new ArrayList<>(List.of(rel(store.root(), k.raw())));
                if (!k.name().isEmpty()) files.add("catalog/images/" + k.name());
                left = remains(store, files, k.sha().length() >= 16 ? k.sha16() : "", needles(id, k.name(), locator), plan.title(), locator, now.shown);
            }
            lists(store, k, id, locator, done, notDone);
            if (!notDone.isEmpty()) notDone.add("its entry on the shelves, kept so that the same call can finish the rest");
            else if (replace) {
                try { AtomicWrite.bytes(k.raw(), note(k.name(), fileStays.isEmpty() && named).getBytes(StandardCharsets.UTF_8)); done.add("its entry, now a note of the removal"); removed.add(id); }
                catch (IOException e) { notDone.add("its entry on the shelves, to be made a note of the removal (" + reason(e) + ")"); }
            } else {
                try { if (Files.deleteIfExists(k.raw())) { removed.add(id); done.add("its entry on the shelves"); } }
                catch (IOException e) { notDone.add("its entry on the shelves (" + reason(e) + ")"); }
            }
            if (notDone.isEmpty()) PictureStamps.forget(store, id);
            String where = replace ? (switched.isEmpty() ? whyReplaced(k) : switched) : "";
            String detail = "by " + who + (replace && notDone.isEmpty() && !noFile && fileStays.isEmpty() ? ", its address now shows 'Image removed'" : "") + (where.isEmpty() ? "" : "; " + where)
                    + (done.isEmpty() ? "" : "; done: " + listed(done)) + (notDone.isEmpty() ? "" : "; not done: " + String.join("; ", notDone)) + (fileNote.isEmpty() ? "" : "; " + fileNote);
            boolean recorded = Changes.appended(store, "picture", id, notDone.isEmpty() ? "removed" : "partly removed", detail);
            store.circulate("remove", who + " :: " + id + " (a kept picture) — " + (notDone.isEmpty() ? (replace ? "replaced" : "removed") : "partly removed"));
            return new Done(plan, removed, done, notDone, replace, switched, fileRemoved, fileStays, recorded, Stop.none, "", List.copyOf(collections), noFile, List.copyOf(left), words);
    
        }

        /** A picture only collections hold, under the lock: its bytes remembered, its collections' copies and rows, its tile, its note. */
        Done collectionOnly() { return actOnCollections(store, plan, who, entries); }

        /**
         * Outside the lock: each collection's entry on the shelves that was written again, its row in the index written again from its
         * file and its old words written out of the index's files when they are small; else left to the background, its record owed.
         * The removal's answer, with where its words are.
         */
        Done entries(Done d) {
            if (d.stop() != Stop.none || entries.isEmpty()) return d;
            String w = d.indexWords().isEmpty() ? WORDS_GONE : d.indexWords();
            for (String e : entries) if (!IndexRewrites.reindexNow(store, e)) w = WORDS_BEING_REWRITTEN;
            return new Done(d.plan(), d.removed(), d.done(), d.notDone(), d.replaced(), d.switched(), d.fileRemoved(), d.fileStays(), d.recorded(), d.stop(), d.why(), d.collections(), d.noFile(), d.remains(), w);
        }
    }

    private static final String ROW_IN = "its row in ", WITHOUT = " written again without its title and address";

    /** The record of a removal that did nothing taken back: as it was before this call (an earlier part-way removal's stays). */
    private static void forgetOwed(LibraryStore store, String id, IndexRewrites.Rec before) {
        try { IndexRewrites.forget(store, id, before); } catch (IOException ignored) { /* a rewrite of a row that is still there changes nothing */ }
    }

    /** The conversations' lists of pictures found that name the picture, each row of it written without its title and address: parts like the others. */
    private static void lists(LibraryStore store, KeptPicture k, String id, String locator, List<String> done, List<String> notDone) {
        for (Shown l : foundLists(store, needles(id == null ? "" : id, k.name(), locator))) {
            Path p = store.root().resolve(l.id());
            try { if (rewriteList(p, id == null ? "" : id, k.name(), locator)) done.add(ROW_IN + l.said() + WITHOUT); }
            catch (NoSuchFileException gone) { /* the list went meanwhile */ }
            catch (IOException e) { notDone.add("its row in " + l.said() + ", to be written without its title and address (" + reason(e) + ")"); }
        }
    }

    /**
     * The act for a picture only collections hold (2026-12-06), under the same lock and in parts like a kept picture's: its bytes
     * remembered as removed first, so that no keep and no collection takes them from then on; every collection's copy made the tile and
     * its row a removed one; the tile at the name a kept picture of the bytes would have; and a note on the shelves, which the mark names.
     * Whatever was done already is not done again, so the same call finishes a removal stopped part-way.
     */
    private static Done actOnCollections(LibraryStore store, Plan plan, String who, List<String> entries) {
        KeptPicture k = plan.picture();
        String sha16 = k.sha16(), name = k.name(), address = plan.id();
        List<String> done = new ArrayList<>(), notDone = new ArrayList<>(), collections = new ArrayList<>();
        Path note = noteOf(store, sha16);
        // the note's name is the shelves' own form, a day and twelve hex digits, from the bytes' name: a later call finds it by the mark
        String noteId = note != null ? note.getFileName().toString() : LocalDate.now() + "-" + Images.sha256(("removed-picture:" + sha16).getBytes(StandardCharsets.UTF_8)).substring(0, 12) + ".md";
        if (!Images.removedSha(store, sha16) || note == null) {   // a mark that names no note on the shelves is written again, naming the one written below
            try { Images.markRemoved(store, sha16, name, noteId); done.add("its bytes remembered as removed"); }
            catch (IOException e) { notDone.add("its bytes, to be remembered as removed (" + reason(e) + ")"); }
        }
        String words = WORDS_GONE;   // no row of its own in the index: its collections' entries are written again after the lock ({@link Act#entries})
        for (String job : Collection.holding(store, sha16)) {
            try { String entry = Collection.scrub(store, job, sha16); if (!entry.isEmpty()) entries.add(entry); collections.add(job); done.add("its small copy and its row in the collection " + job); }
            catch (IOException e) { notDone.add("its small copy and its row in the collection " + job + " (" + reason(e) + ")"); }
        }
        Path f = Images.imagesDir(store).resolve(name);
        try {
            if (!(Files.isRegularFile(f) && RemovedTile.is(f))) { Files.createDirectories(f.getParent()); AtomicWrite.bytes(f, RemovedTile.forName(name)); done.add("an \"Image removed\" picture at catalog/images/" + name + ", the name a kept picture of its bytes has"); }
        } catch (IOException e) { notDone.add("an \"Image removed\" picture at catalog/images/" + name + " (" + reason(e) + ")"); }
        if (note == null) {
            Path n = store.rawDir().resolve(noteId);
            try { Files.createDirectories(n.getParent()); AtomicWrite.bytes(n, note(name, true).getBytes(StandardCharsets.UTF_8)); done.add("a note of the removal on the shelves, " + noteId); }
            catch (IOException e) { notDone.add("a note of the removal on the shelves (" + reason(e) + ")"); }
        }
        if (done.isEmpty() && notDone.isEmpty()) return stopped(plan, Stop.already_removed, "");
        String detail = "by " + who + ", a picture only collections held" + (done.isEmpty() ? "" : "; done: " + listed(done)) + (notDone.isEmpty() ? "" : "; not done: " + String.join("; ", notDone));
        boolean recorded = Changes.appended(store, "picture", address, notDone.isEmpty() ? "removed" : "partly removed", detail);
        store.circulate("remove", who + " :: " + address + " (a picture of a collection) — " + (notDone.isEmpty() ? "replaced" : "partly removed"));
        return new Done(plan, List.of(address), done, notDone, true, "", false, "", recorded, Stop.none, "", List.copyOf(collections), false, k.remains(), words);
    }

    /**
     * A removed picture's entry: a short note of the removal and its address, which shows the tile. The original's title, web address,
     * page, description and judgment are not in it; {@code kind} is {@link Images#REMOVED_KIND}, so it is no kept picture, and the index
     * does not hold it.
     */
    static String note(String name, boolean tile) {
        String day = LocalDate.now().toString();
        boolean shows = tile && !name.isEmpty();   // when other entries keep the file, its address still shows their picture: the note names no address
        return "---\nurl: removed\ntitle: A removed picture\nfetched_at: " + Instant.now() + "\nfetched_by: " + Images.BY + "\nkind: " + Images.REMOVED_KIND
                + (shows ? "\nimage: catalog/images/" + name : "") + "\nremoved: " + day + "\n---\n"
                + "A kept picture, removed on " + day + "." + (shows ? " Its address shows an \"Image removed\" picture.\n\n![Image removed](/images/" + name + ")" : "") + "\n";
    }

    /** What a kept picture's removal did, in the sentence the person reads. */
    public static String summary(Plan plan, Done d) {
        String id = plan.id();
        KeptPicture k = plan.picture();
        boolean only = k != null && k.collectionOnly();
        String it = (only ? "The picture " : "The kept picture ") + id;
        String recorded = d.recorded() ? " This is recorded in the change log." : " The change log could not be written, so this is not recorded there.";
        String after = k == null ? "" : afterwards(k, d), words = wordsSaid(d);
        return switch (d.stop()) {
            case index_busy -> it + " was not removed: the search index is being written by another program (a rebuild takes minutes), and nothing was done. Run the same call again later.";
            case index_rewriting -> it + " was not removed: the library is writing a removed picture's words out of its search index, which can take a minute or two, and nothing was done. Run the same call again then.";
            case index_refused -> it + " was not removed: its row in the search index could not be removed (" + d.why() + "), and nothing was done. Run the same call again once that is put right.";
            case removal_running -> it + " was not removed: another removal is running in this library, or a picture is being kept, and nothing was done. Run the same call again in a moment.";
            case already_removed -> it + " was already removed; nothing was left to do.";
            case finished_elsewhere -> it + " was replaced by an \"Image removed\" picture while this call was held: held more than half a minute, this removal was taken for one that had stopped, and the library finished it as a replacement. Nothing was left to do.";
            case not_read -> it + " was not removed: the shelves could not be read again just before the removal (" + d.why() + "), and nothing was done.";
            case not_locked -> it + " was not removed: the lock that keeps two removals apart could not be taken (" + d.why() + "), and nothing was done.";
            case none -> !d.notDone().isEmpty()
                    ? it + " was not fully " + (d.replaced() ? "replaced" : "removed") + "." + (d.done().isEmpty() ? "" : " Done: " + listed(d.done()) + ".") + " Not done: " + String.join("; ", d.notDone()) + "."
                      + (CUT.equals(d.why()) ? " The same call finishes it, and so does the library's next start, as a replacement by an \"Image removed\" picture." : " Run the same call again once that is put right.") + words + recorded + after
                    : only
                    ? "Replaced the picture " + id + " with an \"Image removed\" picture" + (d.collections().isEmpty() ? "" : " in " + (d.collections().size() == 1 ? "the collection " : "the collections ") + listed(d.collections())
                            + ": there its small copy shows \"Image removed\", and its row no longer holds its title, address, page or judgment") + ". Its bytes are remembered as removed, so no run and no collection keeps them again." + words + recorded + after
                    : d.replaced() && d.noFile()
                    ? "Replaced the kept picture " + id + ": its entry is a note of the removal, and its file was not there." + words + collectionsSaid(d.collections())
                      + (d.switched().isEmpty() ? "" : " It was replaced rather than deleted because " + d.switched() + ".") + recorded + after
                    : d.replaced()
                    ? "Replaced the kept picture " + id + (d.fileStays().isEmpty()
                            ? " with an \"Image removed\" picture: its address now shows \"Image removed\", and its entry is a note of the removal."
                            : ": its entry is a note of the removal, and its file stays as it is, " + d.fileStays() + ".")
                      + words + collectionsSaid(d.collections())
                      + (d.switched().isEmpty() ? "" : " It was replaced rather than deleted because " + d.switched() + ".") + recorded + after
                    : "Deleted the kept picture " + id + (d.fileRemoved() ? " and its file." : !d.fileStays().isEmpty() ? "; its file stays, " + d.fileStays() + "." : "; its file was not there.") + words + recorded + after;
        };
    }

    /**
     * Where the picture's words are, after a removal that took its row out of the index, as one sentence (2026-12-06): searches no longer
     * find it, and its words are gone from the index's own files, or are being written out of them now in the background. "" when the
     * removal did not reach the index.
     */
    static String wordsSaid(Done d) {
        if (WORDS_GONE.equals(d.indexWords())) return " Searches no longer find it, and its words are gone from the search index's files.";
        if (WORDS_BEING_REWRITTEN.equals(d.indexWords())) return " " + WORDS_BEING_WRITTEN_OUT;
        return "";
    }

    /** The sentence of a picture whose words are being written out of the index's files: the reply's, the summary's and the command line's. */
    static final String WORDS_BEING_WRITTEN_OUT = "Searches no longer find it, and its words are being written out of the search index's own files now, which can take a minute or two on a large library.";

    /** The collections whose copy a removal made the tile, as a sentence; "" for none. */
    static String collectionsSaid(List<String> jobs) {
        if (jobs.isEmpty()) return "";
        return " In " + (jobs.size() == 1 ? "the collection " : "the collections ") + listed(jobs) + " its small copy shows \"Image removed\" too, and its row there no longer holds its title, address, page or judgment.";
    }

    /** What a removal that was let go ahead leaves, said after it: the lists of pictures found it rewrote, and what it cannot take away. */
    static String afterwards(KeptPicture k, Done d) {
        if (d.stop() != Stop.none) return "";
        StringBuilder sb = new StringBuilder();
        List<String> rows = d.notDone().isEmpty() ? d.done().stream().filter(x -> x.startsWith(ROW_IN) && x.endsWith(WITHOUT)).map(x -> x.substring(ROW_IN.length(), x.length() - WITHOUT.length())).toList() : List.of();
        if (!rows.isEmpty()) sb.append(" Its row in ").append(listed(rows)).append(rows.size() == 1 ? " was" : " were").append(" written again without its title and address.");
        for (String r : d.remains()) sb.append(' ').append(r);
        return sb.toString();
    }

    /** The plan's own sentences after what it does: the lists of pictures found it rewrites, then what it cannot take away. */
    static String planTail(KeptPicture k) {
        StringBuilder sb = new StringBuilder();
        if (!k.lists().isEmpty()) sb.append(' ').append(cap(listed(k.lists().stream().map(x -> "its row in " + x.said()).toList()))).append(k.lists().size() == 1 ? " is" : " are").append(" written again without its title and address.");
        for (String r : k.remains()) sb.append(' ').append(r);
        return sb.toString();
    }

    /** The next step after a kept picture's removal, in words. */
    public static String next(Done d) {
        return switch (d.stop()) {
            case index_busy -> "Run the same call again later.";
            case index_rewriting -> "Run the same call again in a minute or two.";
            case removal_running -> "Run the same call again in a moment.";
            case none, already_removed, finished_elsewhere -> d.notDone().isEmpty() ? "This cannot be undone. library_changes lists what was removed." : "Run the same call again to finish it.";
            default -> "Run the same call again once that is put right.";
        };
    }

    /** The plan in plain words, for the terminal and the page. */
    public static String describe(Plan p) {
        StringBuilder sb = new StringBuilder();
        if (p.picture() != null) {
            KeptPicture k = p.picture();
            String tail = planTail(k);
            if (k.collectionOnly()) {
                List<String> cols = k.collections();
                String named = "the picture " + p.id() + (p.title().isEmpty() ? "" : " (" + Acquisitions.compress(p.title(), 90) + ")");
                if (cols.isEmpty())
                    return "Finish the removal of " + named + ": its bytes are remembered as removed, with an \"Image removed\" picture at " + k.file() + " and a note of the removal on the shelves." + tail;
                return "Replace " + named + ", which only " + (cols.size() == 1 ? "the collection " : "the collections ") + listed(cols) + (cols.size() == 1 ? " holds" : " hold")
                        + ", with an \"Image removed\" picture: there its small copy shows \"Image removed\" from now on, and its row loses its title, address, page and judgment."
                        + " Its bytes are remembered as removed, so no run and no collection keeps them again: an \"Image removed\" picture is written at " + k.file() + ", the name a kept picture of them has, and a note of the removal on the shelves." + tail;
            }
            String named = "the kept picture " + p.id() + (p.title().isEmpty() ? "" : " (" + Acquisitions.compress(p.title(), 90) + ")");
            if (!k.clean()) {
                String why = whyReplaced(k);
                return "Replace " + named + " with an \"Image removed\" picture: " + why + (k.shownIn().isEmpty() ? "" : "; there it will show an \"Image removed\" picture from now on")
                        + ". Its entry becomes a note of the removal, and its row and its words go from the search index."
                        + (k.collections().isEmpty() ? "" : " In " + (k.collections().size() == 1 ? "the collection " : "the collections ") + listed(k.collections()) + " its row loses its title, address, page and judgment.")
                        + (k.sharedWith().isEmpty() ? "" : " Its file " + k.file() + " stays as it is: " + String.join(", ", k.sharedWith()) + " uses it too, and its address shows the picture until the last entry that uses the file is removed.") + tail;
            }
            if (k.fileGoes()) return "Delete " + named + ": its entry on the shelves, its row and its words in the search index, and its file " + k.file() + "." + tail;
            return "Delete " + named + ": its entry on the shelves and its row and its words in the search index. Its file " + k.file()
                    + (!k.sharedWith().isEmpty() ? " stays: " + String.join(", ", k.sharedWith()) + " uses it too." : " is not there any more.") + tail;
        }
        if (p.kind().equals("finding")) return "Delete the claim " + p.id() + " (" + p.title() + "). To keep the record but stop using it, retire it instead.";
        if (p.reportGoes()) sb.append("Delete the report ").append(p.id()).append(" (").append(Acquisitions.compress(p.title(), 90)).append(").\n");
        else sb.append("Keep the report ").append(p.id()).append(" (").append(Acquisitions.compress(p.title(), 90)).append(").\n");
        if (p.what() == What.report) sb.append("Keep its ").append(p.claimsStay().size()).append(" claim(s).\n");
        else {
            sb.append("Delete ").append(p.claimsGo().size()).append(" claim(s):\n");
            for (int i = 0; i < p.claimsGo().size(); i++) sb.append("  ").append(p.claimsGo().get(i)).append("  ").append(Acquisitions.compress(p.titles().get(i), 80)).append('\n');
            List<String> cited = p.claimsStay().stream().filter(c -> !p.notFromARun().contains(c)).toList();
            if (!cited.isEmpty()) sb.append("Keep ").append(cited.size()).append(" claim(s) that another report also cites: ").append(String.join(", ", cited)).append('\n');
            if (!p.notFromARun().isEmpty()) sb.append("Keep ").append(p.notFromARun().size()).append(" claim(s) that were in the library before this run, which only confirmed them: ").append(String.join(", ", p.notFromARun())).append('\n');
        }
        sb.append("Pages saved from the web during the run are kept.");
        return sb.toString();
    }
}
