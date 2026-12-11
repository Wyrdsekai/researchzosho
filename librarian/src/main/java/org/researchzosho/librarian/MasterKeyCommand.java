package org.researchzosho.librarian;

import org.researchzosho.files.Conversion;
import org.researchzosho.files.KeyProblem;
import org.researchzosho.files.MasterKey;

import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * {@code researchzosho accounts master-key [new | rotate]}: the service's master key, which every encrypted library's key is kept under
 * (stage 4a). Bare, it says what the service keeps and changes nothing. {@code new} makes it. {@code rotate} brings in a new one while the
 * service runs, a step each time it is run: it makes the new one beside the old ({@code .new}); then, once every machine of the service has
 * a copy, it switches the service to it and wraps every library's key again under it, until none is left under the old one; then it puts the
 * files of this machine in place ({@code .old} the old one, the new one at the master key's own name), which the same command does on each
 * other machine. Every process of the service reads both meanwhile, each row by the id of the master key it names.
 */
final class MasterKeyCommand {
    private MasterKeyCommand() { }

    /** How long a node may have been silent and still be asked whether it has the new master key. */
    static final long LIVE_MS = 15 * 60_000L;

    static int run(AccountStore store, List<String> words, PrintStream out, PrintStream err) throws IOException {
        String what = words.isEmpty() ? "" : words.get(0);
        try {
            Encryption.check();   // a value of accounts_encryption that is none of the four: said, never taken for off
            return switch (what) {
                case "" -> status(store, out);
                case "new" -> make(store, out, err, words.contains("--replace-unused"));
                case "rotate" -> rotate(store, out, err, words.contains("--begin"));
                default -> { err.print(AccountsCli.USAGE); yield 2; }
            };
        } catch (KeyProblem p) { err.println(p.getMessage()); return 1; }
    }

    // ---- the status form: reads only ----

    static int status(AccountStore store, PrintStream out) throws IOException {
        Path f = LibraryKeys.masterFile(), next = LibraryKeys.nextFile(), old = LibraryKeys.oldFile();
        Map<String, Integer> under = store.keysByMaster();
        String value = Encryption.value(), current = store.master("current"), coming = store.master("next"), leaving = store.master("old");
        boolean files = Files.exists(f, LinkOption.NOFOLLOW_LINKS) || Files.exists(next, LinkOption.NOFOLLOW_LINKS) || Files.exists(old, LinkOption.NOFOLLOW_LINKS);
        if (value.equals(Encryption.OFF) && under.isEmpty() && current == null && coming == null && !files) {
            out.println("This service encrypts no library (accounts_encryption is off), so it has no master key and needs none.");
            return 0;
        }
        Map<String, MasterKey> ring;
        String problem = null;
        try { ring = LibraryKeys.ring(); } catch (KeyProblem p) { ring = Map.of(); problem = p.getMessage(); }
        String mine = null;
        try { mine = idIn(f); } catch (IOException unreadable) { /* said as the problem */ }
        if (problem != null) out.println(problem);
        else if (mine != null) out.println("The service's master key is at " + f + ", id " + mine + ".");
        else out.println("No master key is at " + f + ".");
        for (Path other : List.of(next, old)) {   // a rotation's file that is there and cannot be used: why
            try { idIn(other); } catch (KeyProblem p) { out.println("  The file at " + other + " cannot be used: " + p.getMessage()); }
        }
        if (current != null) out.println("  New libraries' keys are kept under the master key " + current + ", which keeps " + count(under.getOrDefault(current, 0)) + " now.");
        out.println("  accounts_encryption is " + value + ": " + (Encryption.forService() ? "every library the service makes is encrypted from its birth." : "the service makes new libraries plain."));
        if (Encryption.needsMaster(store) && (current == null ? ring.isEmpty() : !ring.containsKey(current)))
            out.println("  The service does not start without it: " + (under.isEmpty() ? "researchzosho accounts master-key new makes it." : "put back the copy you keep of it."));
        if (coming != null) {
            out.println("  A new master key is being brought in (begun " + day(store, coming) + "): id " + coming + " at " + next + ". Libraries' keys under the old one (" + current + "): "
                    + under.getOrDefault(current, 0) + "; under the new one: " + under.getOrDefault(coming, 0) + ".");
            for (String n : lacking(store, coming)) out.println("  The machine " + n + " does not have the new master key yet" + (readsNone(store, n) ? ": it reads no master key at all (a version that does not encrypt, or no copy of the service's)." : "."));
            if (!ring.containsKey(coming)) out.println("  This machine does not have it either: it belongs at " + next + ".");
            out.println("  Next: copy " + next + " to the same place on every machine of the service, then run: researchzosho accounts master-key rotate");
        }
        if (leaving != null && under.getOrDefault(leaving, 0) > 0)
            out.println("  A rotation is under way: " + count(under.get(leaving)) + " still kept under the old master key " + leaving + ". Run again: researchzosho accounts master-key rotate");
        for (Map.Entry<String, Integer> e : under.entrySet())
            if (!ring.containsKey(e.getKey())) out.println("  " + count(e.getValue()) + " kept under a master key this machine does not have (id " + e.getKey() + ").");
        try {
            String gone = idIn(old);
            if (gone != null && under.getOrDefault(gone, 0) == 0 && !gone.equals(current) && !gone.equals(coming))
                out.println("  An old master key is at " + old + " (id " + gone + "), and no library's key is kept under it: destroy it and every copy of it once you no longer need a copy of the store made before its rotation.");
        } catch (IOException unreadable) { /* not one this program reads */ }
        List<String> owed = store.keysOwed();
        if (!owed.isEmpty()) out.println("  The store's log still holds the deleted keys of " + owed.size() + (owed.size() == 1 ? " removed library" : " removed libraries") + "; the service's next sweep clears them.");
        return 0;
    }

    private static String count(int n) { return n == 0 ? "no library's key" : n == 1 ? "one library's key" : n + " libraries' keys"; }

    /** The id of the master key in {@code f}; null when no file is there. */
    private static String idIn(Path f) throws IOException {
        try { return MasterKey.read(f).idHex(); } catch (NoSuchFileException none) { return null; }
    }

    private static String day(AccountStore store, String id) throws IOException {
        for (AccountStore.MasterRow r : store.masterKeys()) if (r.id().equals(id)) return Instant.ofEpochMilli(r.at()).atZone(ZoneId.systemDefault()).toLocalDate().toString();
        return "?";
    }

    /**
     * The machines of the service that answered in the last {@link #LIVE_MS} and do not read the master key {@code id}, as each said with its
     * last heartbeat. This machine's own node is not asked: the command reads this machine's files itself.
     */
    static List<String> lacking(AccountStore store, String id) throws IOException {
        long clock = store.clock();
        Map<String, String> said = store.nodeMasters();
        String here = Node.at(store, AccountService.root());
        List<String> out = new ArrayList<>();
        Set<String> keeping = new HashSet<>();   // the machines whose disks hold an encrypted library
        for (String lib : store.keysByLibrary()) keeping.add(store.libraryHome(lib));
        for (AccountStore.NodeRow n : store.nodes()) {
            if (clock - n.seenAt() > LIVE_MS || n.id().equals(here)) continue;
            String ids = said.getOrDefault(n.id(), "");
            if (ids.isBlank() && !keeping.contains(n.id())) continue;   // runs no encrypted library and can run none: not asked
            if (!List.of(ids.split(",")).contains(id)) out.add(n.id());
        }
        return out;
    }

    // ---- new ----

    static int make(AccountStore store, PrintStream out, PrintStream err, boolean replaceUnused) throws IOException {
        Path f = LibraryKeys.masterFile();
        if (Files.exists(f, LinkOption.NOFOLLOW_LINKS)) {
            String id = idIn(f);
            err.println("There is a master key at " + f + " already (id " + id + "); it was left as it is. researchzosho accounts master-key says what it keeps.");
            return 1;
        }
        Map<String, Integer> under = store.keysByMaster();
        if (!under.isEmpty()) {
            err.println("This service's libraries' keys are kept under the master key " + String.join(", ", under.keySet()) + ", which is not at " + f + ". Put back the copy you keep of it there; a new one would open none of them. Nothing was made.");
            return 1;
        }
        String current = store.master("current");
        if (current != null && !replaceUnused) {   // the service has one: another machine's (or this one's, its file lost): its copy belongs here
            err.println("This service has a master key already (id " + current + "), made on another machine or before its file here was lost. Copy that file here, to " + f + ". Nothing was made."
                    + " (A master key lost before any library's key was kept under it is made again with: researchzosho accounts master-key new --replace-unused)");
            return 1;
        }
        Path root = AccountService.root().toAbsolutePath().normalize();
        if (f.startsWith(root)) { err.println("The master key's file must lie outside the accounts' folder (" + root + "), where a copy of the libraries would carry it; set accounts_master_key_file to a place outside it. Nothing was made."); return 1; }
        String id = MasterKey.make(f);
        store.masterNew(id);
        out.println("The service's master key is made: " + f + " (id " + id + ").");
        out.println("  Every library this service encrypts has its key kept under it: losing this file loses every encrypted library.");
        out.println("  Every machine that runs this service's libraries needs a copy of it, at the place its accounts_master_key_file names (unset: accounts-master.key in its settings folder).");
        out.println("  Keep one more copy away from this machine, where only you can read it.");
        return 0;
    }

    // ---- rotate ----

    /** The command that begins a rotation: only this form begins one; {@code rotate} alone goes on with one the store records. */
    static final String BEGIN = "researchzosho accounts master-key rotate --begin";

    /**
     * {@code rotate}: goes on with the rotation the store records (its switch and pass, or this machine's files after it); with none, says
     * so and changes nothing. {@code begin} ({@code rotate --begin}): begins one, the new master key made beside the old.
     */
    static int rotate(AccountStore store, PrintStream out, PrintStream err, boolean begin) throws IOException {
        Path f = LibraryKeys.masterFile(), next = LibraryKeys.nextFile(), old = LibraryKeys.oldFile();
        Map<String, MasterKey> ring = LibraryKeys.ring();
        String current = store.master("current");
        if (current == null) {
            String mine = idIn(f);
            if (mine == null) { err.println("No master key is at " + f + ", so there is nothing to rotate. researchzosho accounts master-key new makes one."); return 1; }
            current = store.masterFirst(mine);
        }
        String leaving = store.master("old");
        String coming = store.master("next");
        if (begin && (leaving != null || coming != null) && !(coming != null && !ring.containsKey(coming) && idIn(next) == null && !store.keysByMaster().containsKey(coming))) {
            err.println("A rotation is under way already (its new master key: " + (coming != null ? coming : current) + "): go on with it with researchzosho accounts master-key rotate. Nothing was changed.");
            return 1;
        }
        if (leaving != null) return pass(store, leaving, current, out, err);   // switched before: the pass goes on
        if (coming != null && !ring.containsKey(coming) && idIn(next) == null && !store.keysByMaster().containsKey(coming)) {   // its file lost before the switch
            if (!begin) {
                err.println("The new master key of this rotation (id " + coming + ") is not at " + next + " any more, and no library's key is kept under it. To make a new one in its place: " + BEGIN + ". Nothing was changed.");
                return 1;
            }
            String again = MasterKey.make(next);
            if (!store.masterNextAgain(coming, again)) { err.println("The rotation's new master key (id " + coming + ") changed meanwhile; run this again. Nothing was changed."); return 1; }
            out.println("The new master key of this rotation (id " + coming + ") is not at " + next + " any more, and no library's key is kept under it: a new one is made in its place (id " + again + ").");
            sayBegun(out, f, next, again, current);
            return 0;
        }
        if (coming == null) {
            String waiting = idIn(next);
            if (waiting != null && waiting.equals(current)) {
                if (current.equals(idIn(f))) { out.println("The master key at " + f + " and the one at " + next + " are the same key (id " + current + "), the service's: there is nothing to rotate or to put in place. Nothing was changed."); return 0; }
                return tidy(store, current, out, err);   // this machine's files, after the rotation
            }
            if (!ring.containsKey(current)) { err.println("The service's master key (id " + current + ") is not on this machine, at " + f + ". Put it back, then run this again. Nothing was changed."); return 1; }
            if (!begin) {   // nothing to go on with: said, and nothing begins by this word
                out.println("No rotation is under way, and this machine's master key is the current one (id " + current + "). To begin one: " + BEGIN);
                return 0;
            }
            String before = idIn(old);
            if (waiting == null && before != null && !before.equals(current))
                { err.println("The master key a rotation left is still at " + old + " (id " + before + "): destroy it, or move it away, before a new rotation begins. Nothing was changed."); return 1; }
            if (waiting == null) waiting = MasterKey.make(next);   // whole or not at all; one made before whose row was not written is used as it is
            store.masterNext(waiting);
            sayBegun(out, f, next, waiting, current);
            return 0;
        }
        // the switch: every machine that answers reads the new master key, then one transaction makes it the one new keys are wrapped under
        if (!ring.containsKey(coming)) {
            String there = idIn(next);
            err.println(there == null ? "This machine does not have the new master key " + coming + ": it belongs at " + next + ". Nothing was changed."
                    : "The file at " + next + " holds the master key " + there + ", not " + coming + ", the one the rotation brings in. Nothing was changed.");
            return 1;
        }
        List<String> lack = lacking(store, coming);
        if (!lack.isEmpty()) {
            List<String> none = lack.stream().filter(n -> { try { return readsNone(store, n); } catch (IOException e) { return false; } }).toList(), copy = lack.stream().filter(n -> !none.contains(n)).toList();
            if (!copy.isEmpty()) err.println((copy.size() == 1 ? "The machine " + copy.get(0) + " does not" : "The machines " + String.join(", ", copy) + " do not") + " have the new master key " + coming + " yet: copy " + next + " to the same place there, then run this again. Nothing was changed.");
            if (!none.isEmpty()) err.println((none.size() == 1 ? "The machine " + none.get(0) + " keeps" : "The machines " + String.join(", ", none) + " keep") + " encrypted libraries and reads no master key: update it to this version and copy the service's master key and " + next + " there, then run this again. Nothing was changed.");
            return 1;
        }
        store.masterSwitch(current, coming);
        return pass(store, current, coming, out, err);
    }

    /** Every key under {@code from} wrapped again under {@code to}; when none is left, the old one forgotten and this machine's files put in place. */
    private static int pass(AccountStore store, String from, String to, PrintStream out, PrintStream err) throws IOException {
        Map<String, MasterKey> ring = LibraryKeys.ring();
        for (String[] k : new String[][]{{from, "old"}, {to, "new"}})
            if (!ring.containsKey(k[0])) { err.println("This machine does not have the " + k[1] + " master key " + k[0] + " (at " + LibraryKeys.masterFile() + ", or beside it with .new or .old), which the rotation needs: put it back, then run this again. Both keep working meanwhile."); return 1; }
        MasterKey a = ring.get(from), b = ring.get(to);
        int[] done = {0};
        List<String> failed = LibraryKeys.rotate(store, a, b, done);
        if (!failed.isEmpty()) {
            List<String> named = new ArrayList<>();
            for (String id : failed) { AccountStore.Library l = store.library(id); named.add(l == null ? id : l.name()); }
            err.println(failed.size() + (failed.size() == 1 ? " library's key" : " libraries' keys") + " could not be wrapped again (" + String.join(", ", named) + "): they stay under the old master key " + from + ", so keep it. The service's log says why for each; run this again once they are put right.");
            return 1;
        }
        // the old one leaves the store only in a transaction that counted no key under it: else a key was written under it meanwhile
        if (!store.masterGone(from)) {
            int left = store.keysByMaster().getOrDefault(from, 0);
            err.println(done[0] + " wrapped again; " + count(left) + " still kept under the old master key " + from + ", written meanwhile. Run this again: researchzosho accounts master-key rotate. Keep the old master key until it says the rotation has ended.");
            return 1;
        }
        String moved = files(to, err);
        Path f = LibraryKeys.masterFile(), old = LibraryKeys.oldFile();
        out.println("Every library's key is kept under the new master key " + to + " now (" + done[0] + " wrapped again). The rotation has ended.");
        out.println("  On every other machine of the service run researchzosho accounts master-key rotate too: it moves its files the same way.");
        out.println("  Put a copy of the new master key (" + f + ") where you keep the copy away from this machine, if it is not there already.");
        if (from.equals(moved)) out.println("  " + DESTROY.replace("{0}", old.toString()));
        else out.println("  The old master key (" + from + ") is not at " + old + " on this machine. " + DESTROY.replace("Destroy {0} and every other copy of it", "Destroy every copy of it"));
        return moved == null && Files.exists(LibraryKeys.nextFile(), LinkOption.NOFOLLOW_LINKS) ? 1 : 0;
    }

    /** What may be done with the old master key once a rotation ends ({0}: its file). */
    static final String DESTROY = "The old master key may be destroyed now: no library's key is kept under it. Destroy {0} and every other copy of it (the service's other machines, your backups) once you no longer need a copy of the store made before now. After that, no copy of the store made before now opens any library's key: a library removed before today cannot be read again from an old backup and a copy of its folder.";

    /** This machine's files after a rotation: the old one's at {@code .old}, the new one at the master key's own name. */
    private static int tidy(AccountStore store, String current, PrintStream out, PrintStream err) throws IOException {
        String moved = files(current, err);
        if (moved == null && Files.exists(LibraryKeys.nextFile(), LinkOption.NOFOLLOW_LINKS)) return 1;
        out.println("The master key files of this machine are in place: the service's master key (" + current + ") at " + LibraryKeys.masterFile() + (moved == null ? "." : ", the old one at " + LibraryKeys.oldFile() + "."));
        // the old one may go only when the store says its rotation has ended: no row of the store names it any more
        boolean ended = moved != null && !moved.equals(current) && store.masterKeys().stream().noneMatch(r -> r.id().equals(moved));
        if (ended) out.println("  " + DESTROY.replace("{0}", LibraryKeys.oldFile().toString()));
        else if (moved != null) out.println("  The rotation that brought it in has not ended (the store still names " + moved + "): keep the old one, and run researchzosho accounts master-key rotate on the machine that runs it.");
        return 0;
    }

    /**
     * The two renames, the only change the program makes to a master key's file: the master key's file to {@code .old} and {@code .new} to the
     * master key's own name, when {@code .new} holds the current one ({@code current}). Every process reads by id under all three names, so a
     * process that reads meanwhile finds each key under one of them; a stop between the two leaves both found, and the next run ends it.
     */
    private static String files(String current, PrintStream err) throws IOException {
        Path f = LibraryKeys.masterFile(), next = LibraryKeys.nextFile(), old = LibraryKeys.oldFile();
        if (!current.equals(idIn(next))) return null;   // in place already
        String there = idIn(f);
        if (there != null && there.equals(current)) return null;   // the same key at both names: nothing to move
        if (there != null) {
            if (!move(f, old)) { err.println("There is an older master key at " + old + ": destroy it or move it away, then run this again to put the new one at " + f + ". Both keep working meanwhile."); return null; }
        }
        if (!move(next, f)) { err.println("There is a file at " + f + " now: move it away, then run this again. Both keys keep working meanwhile."); return null; }
        LibraryKeys.forget();
        return there == null ? current : there;
    }

    /**
     * A master key's file given another name, never over a file that is there (a master key file is never rewritten): linked to the new
     * name, which fails when the name is taken, then its old name removed; with no links, moved where nothing is. Whether it was.
     */
    private static boolean move(Path from, Path to) throws IOException {
        try { Files.createLink(to, from); }
        catch (FileAlreadyExistsException taken) { return false; }
        catch (UnsupportedOperationException | IOException noLinks) {
            if (Files.exists(to, LinkOption.NOFOLLOW_LINKS)) return false;
            try { Files.move(from, to); return true; } catch (FileAlreadyExistsException taken) { return false; }
        }
        Files.delete(from);
        return true;
    }

    /** What the first step of a rotation says. */
    private static void sayBegun(PrintStream out, Path f, Path next, String id, String current) {
        out.println("A new master key is made at " + next + " (id " + id + "). Nothing has changed for the libraries yet: every key is still kept under the master key " + current + ".");
        out.println("  Copy " + next + " to the same place on every machine of the service, this machine's own service included when it runs elsewhere (beside its " + f.getFileName() + "), then run: researchzosho accounts master-key rotate");
        out.println("  Put a copy of the new master key away from this machine now, beside the copy you keep of the old one, and keep that old copy too until the rotation has ended.");
    }

    /** Whether the machine {@code node} said with its last heartbeat that it reads no master key at all. */
    static boolean readsNone(AccountStore store, String node) throws IOException { return store.nodeMasters().getOrDefault(node, "").isBlank(); }

    // ---- at a start ----

    /**
     * Why the service ({@code node} false) or a node of it does not start on this machine for its master key: null when it may start
     * (accounts_encryption off and no library's key in the store, or its master key here).
     */
    static String startRefused(AccountStore store, boolean node) throws IOException {
        try { Encryption.check(); } catch (KeyProblem p) { return p.getMessage(); }
        if (!Encryption.needsMaster(store)) return null;
        Map<String, MasterKey> ring;
        try { ring = LibraryKeys.ring(); } catch (KeyProblem p) { return p.getMessage(); }
        Path f = LibraryKeys.masterFile();
        String current = store.master("current"), value = Encryption.value();
        boolean kept = !store.keysByMaster().isEmpty();
        String says = value.equals(Encryption.OFF) ? "This service keeps encrypted libraries"
                : value.equals(Encryption.OPTIONAL) ? "This service makes its libraries plain and keeps the keys of encrypted ones under its master key (accounts_encryption is optional)"
                : "This service encrypts its libraries (accounts_encryption is " + value + ")";
        String copy = " Copy it from the service's machine to " + f + ", readable by its owner alone, then start the node again.";
        if (ring.isEmpty()) {
            if (current != null && kept) return "This service's libraries' keys are kept under the master key " + current + ", which is not at " + f + " on this machine. " + (node ? copy.strip() : "Put back the copy you keep of it there; a new one would open none of them.");
            if (node) return says + ", and the service's master key is not at " + f + " on this machine." + copy;
            return says + ", and its master key is not at " + f + ". Make it with: researchzosho accounts master-key new";
        }
        if (current != null && !ring.containsKey(current))
            return "The master key at " + f + " has the id " + String.join(", ", ring.keySet()) + "; this service's libraries' keys are kept under " + current + ". Put back the master key with the id " + current + ".";
        return null;
    }

    /** The line serve adds when the service encrypts, or keeps encrypted libraries ("" when it does neither). */
    static String startedLine(AccountStore store) throws IOException {
        if (!Encryption.shown(store)) return "";
        int encrypted = 0, pending = 0, plain = 0;
        for (AccountStore.Library l : store.libraries()) {
            if (!l.active() && !l.state().equals("converting") || store.isGuestLibrary(l.id())) continue;
            if (store.libraryKey(l.id()) != null) encrypted++;
            else if (ServiceEncryption.target(store, l) == Conversion.Way.ENCRYPT) pending++;   // to be encrypted at its next idle time (stage 4b)
            else plain++;
        }
        String value = Encryption.value();
        boolean converts = value.equals(Encryption.REQUIRED) || value.equals(Encryption.DEFAULT);
        return "  Encryption: " + (Encryption.forService() ? "every library made from now on is encrypted" : "new libraries are made plain") + " (accounts_encryption is " + value + "); "
                + encrypted + " " + Encryption.ENCRYPTED
                + (converts || pending > 0 ? ", " + pending + " " + EncryptionWords.WORD_PENDING : "")
                + (!converts || plain > 0 ? ", " + plain + " " + Encryption.PLAIN : "") + ". The master key is at " + LibraryKeys.masterFile() + ".";
    }
}
