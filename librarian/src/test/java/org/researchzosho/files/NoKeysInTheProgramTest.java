package org.researchzosho.files;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.InputStream;
import java.io.PrintStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.Supplier;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * The program alone (its own classes, none of the tests') makes a library's key or a master key in these ways only, since stage 4b: a
 * library's key when an account service whose accounts_encryption is default or required makes a library (a new account's, accounts
 * library, the operator's page and API, a node's make, an archive the service takes in), and when a service converts a library that exists
 * as its setting and its keeper's choice say (ServiceEncryption); a person's key files at the first step of their own encryption, which they
 * ask for by the setting encryption, and a new library's key file while that setting is on (PersonEncryption); a master key by accounts
 * master-key new and accounts master-key rotate. Nothing else makes either: with the settings unset, off or optional, on a single person's
 * machine whose encryption is not asked for, under any system property (the switch's among them), any argument, or any file dropped in the
 * settings or keys folder, no master key, key file, record or key row is made. An encrypted folder whose key is here opens; without its key every look says its sentence and
 * nothing in it is read or written; a plain library is what it was.
 */
class NoKeysInTheProgramTest {
    @TempDir Path tmp;

    /** What {@code m} threw, run in the program alone. */
    static Throwable thrown(Method m, Object on, Object... args) throws Exception {
        try { m.invoke(on, args); return null; } catch (InvocationTargetException e) { return e.getCause(); }
    }

    /** What lies under {@code folder} on the disk, read by java.io (never through a layer, the tests' switch's either), with each file's size. */
    static List<String> onDisk(Path folder) throws IOException {
        File root = OnDisk.file(folder);
        List<String> out = new ArrayList<>();
        walk(root, "", out);
        Collections.sort(out);
        return out;
    }

    private static void walk(File f, String rel, List<String> out) {
        out.add(rel + (f.isFile() ? " " + f.length() : ""));
        File[] in = f.isDirectory() ? f.listFiles() : null;
        if (in != null) for (File x : in) walk(x, rel.isEmpty() ? x.getName() : rel + "/" + x.getName(), out);
    }

    /** What lies under {@code folder} that a key's making leaves: records, key files, master key files, by their names. */
    static List<String> keysUnder(Path folder) throws IOException {
        try (Stream<Path> s = Files.walk(folder)) {
            return s.filter(p -> { String n = p.getFileName().toString(); return n.equals(RootRecord.NAME) || n.endsWith(".key") || n.contains("master-key"); })
                    .map(p -> folder.relativize(p).toString().replace('\\', '/')).sorted().toList();
        }
    }

    /** The rows of the store's library_keys. */
    static int keyRows(Path db) throws Exception {
        if (!Files.exists(db)) return 0;
        try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + db); Statement st = c.createStatement(); ResultSet r = st.executeQuery("SELECT COUNT(*) FROM library_keys")) { return r.next() ? r.getInt(1) : 0; }
    }

    /** {@code accounts …} run in the program alone: its exit code, what it printed. */
    static String[] accounts(Class<?> cli, String... words) throws Exception {
        String[] args = new String[words.length + 2];
        args[0] = "librarian"; args[1] = "accounts";
        System.arraycopy(words, 0, args, 2, words.length);
        ByteArrayOutputStream o = new ByteArrayOutputStream(), e = new ByteArrayOutputStream();
        Object rc = cli.getMethod("run", String[].class, PrintStream.class, PrintStream.class).invoke(null, args, new PrintStream(o, true, StandardCharsets.UTF_8), new PrintStream(e, true, StandardCharsets.UTF_8));
        return new String[]{String.valueOf(rc), o.toString(StandardCharsets.UTF_8), e.toString(StandardCharsets.UTF_8)};
    }

    static final List<String> SETTINGS = List.of("RESEARCHZOSHO_ACCOUNTS", "RESEARCHZOSHO_ACCOUNTS_ROOT", "RESEARCHZOSHO_ACCOUNTS_ENCRYPTION", "RESEARCHZOSHO_ACCOUNTS_MASTER_KEY_FILE", "RESEARCHZOSHO_LIBRARY");

    @Test
    void theProgramAloneMakesAKeyOnlyWhereTheServiceSaysAndByItsCommands() throws Exception {
        String was = System.getProperty("researchzosho.layer.encrypted");
        System.setProperty("researchzosho.layer.encrypted", HexFormat.of().formatHex(new byte[32]).replace('0', '5'));   // the switch's own property: it reaches nothing
        try (URLClassLoader alone = NoSwitchInTheProgramTest.programAlone()) {
            Class.forName("org.sqlite.JDBC", true, alone);   // the program's own driver, registered from its own classes
            Class<?> config = alone.loadClass("org.researchzosho.Config"), cli = alone.loadClass("org.researchzosho.librarian.AccountsCli");
            Method set = config.getMethod("set", String.class, String.class);
            try {
                set.invoke(null, "RESEARCHZOSHO_ACCOUNTS", "on");
                for (String value : List.of("", "off", "optional", "default", "required")) {
                    Path at = Files.createDirectories(tmp.resolve("service-" + (value.isEmpty() ? "unset" : value)));
                    Path root = at.resolve("accounts"), master = at.resolve("service").resolve("accounts-master.key"), db = root.resolve("accounts.db");
                    set.invoke(null, "RESEARCHZOSHO_ACCOUNTS_ROOT", Layer.asItLies(root).toString());
                    set.invoke(null, "RESEARCHZOSHO_ACCOUNTS_ENCRYPTION", value);
                    set.invoke(null, "RESEARCHZOSHO_ACCOUNTS_MASTER_KEY_FILE", Layer.asItLies(master).toString());
                    boolean encrypts = value.equals("default") || value.equals("required");
                    if (encrypts) {
                        // no master key yet: nothing is made, and the sentence names the command that makes it
                        String[] none = accounts(cli, "add", "reading room");
                        assertEquals("1", none[0], value);
                        assertTrue(none[2].contains("its key is kept under this service's master key, which is not at " + Layer.asItLies(master) + ". Make it with: researchzosho accounts master-key new"), none[2]);
                        assertEquals(0, keyRows(db), value);
                        String[] made = accounts(cli, "master-key", "new");
                        assertEquals("0", made[0], made[2]);
                        assertTrue(made[1].startsWith("The service's master key is made: " + Layer.asItLies(master) + " (id "), made[1]);
                    } else {
                        String[] said = accounts(cli, "master-key");
                        assertEquals("0", said[0], said[2]);
                        if (!value.equals("optional")) assertEquals("This service encrypts no library (accounts_encryption is off), so it has no master key and needs none.", said[1].strip(), value);
                    }
                    String[] added = accounts(cli, "add", "map room");
                    assertEquals("0", added[0], added[2]);
                    String[] another = accounts(cli, "library", "map room", "old charts");
                    assertEquals("0", another[0], another[2]);
                    List<String> left = keysUnder(at);
                    if (encrypts) {
                        assertEquals(2, keyRows(db), value + ": a key for each library the service made");
                        assertEquals(3, left.size(), value + ": the master key and the two libraries' records, nothing else: " + left);
                        assertEquals(1, left.stream().filter(n -> n.endsWith("accounts-master.key")).count(), String.valueOf(left));
                        assertEquals(2, left.stream().filter(n -> n.endsWith(RootRecord.NAME)).count(), String.valueOf(left));
                    } else {
                        assertEquals(0, keyRows(db), value);
                        assertEquals(List.of(), left, value + ": no key of any kind");
                    }
                }
                // a single person's machine, whatever it is set to and whatever lies in its folders: its libraries are plain
                set.invoke(null, "RESEARCHZOSHO_ACCOUNTS_ROOT", "");
                set.invoke(null, "RESEARCHZOSHO_ACCOUNTS_MASTER_KEY_FILE", "");
                set.invoke(null, "RESEARCHZOSHO_ACCOUNTS_ENCRYPTION", "required");
                Path person = Files.createDirectories(tmp.resolve("person"));
                Path dropped = Files.createDirectories(person.resolve("keys"));
                Files.writeString(dropped.resolve("lib_0123456789abcdef.key"), "researchzosho-key 1 lib_0123456789abcdef AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA\n");
                Files.writeString(person.resolve("accounts-master.key"), "researchzosho-master-key 1 AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA\n");
                Class<?> keys = alone.loadClass("org.researchzosho.files.Keys");
                keys.getMethod("personFolder", Supplier.class).invoke(null, (Supplier<Path>) () -> Layer.asItLies(dropped));
                List<String> before = keysUnder(person);
                Class<?> store = alone.loadClass("org.researchzosho.librarian.LibraryStore"), layer = alone.loadClass("org.researchzosho.files.Layer");
                Object own = store.getConstructor(Path.class).newInstance(Layer.asItLies(person.resolve("library")));
                store.getMethod("init").invoke(own);
                store.getMethod("identity").invoke(own);
                Path part = (Path) layer.getMethod("part", Path.class, String.class).invoke(null, Layer.asItLies(Files.createDirectories(person.resolve("recalls"))), "recalls");
                Files.writeString(part.resolve("feed.jsonl"), "{\"title\":\"a kettle that overheats\"}\n");
                Method keyer = alone.loadClass("org.researchzosho.librarian.LibraryArchive").getDeclaredMethod("keyerFor", alone.loadClass("org.researchzosho.librarian.AccountStore"));
                keyer.setAccessible(true);
                assertNull(keyer.invoke(null, (Object) null), "a person's archive is unpacked plain");
                Method makeOwn = alone.loadClass("org.researchzosho.librarian.LibraryKeys").getDeclaredMethod("makeOwn", Path.class, String.class);
                makeOwn.setAccessible(true);
                assertEquals("A library of a person's own is made encrypted only while the setting encryption is on: the library at " + person.resolve("other") + " was not made encrypted.", thrown(makeOwn, null, person.resolve("other"), "lib_0123456789abcdef").getMessage());
                assertEquals(before, keysUnder(person), "nothing made: the dropped files are all there is");
                Path catalog = person.resolve("library").resolve("catalog").resolve("library.md");
                assertTrue(Files.isRegularFile(catalog) && Files.readString(catalog, StandardCharsets.UTF_8).contains("id: lib_"), "the person's library, in the clear: " + onDisk(person));
                assertEquals("{\"title\":\"a kettle that overheats\"}\n", Files.readString(person.resolve("recalls").resolve("feed.jsonl")), "a part of a home, in the clear");
                // a key handed over on the input for a library whose folder holds no record of it from a service: no key taken, nothing made
                Path served = person.resolve("library");
                set.invoke(null, "RESEARCHZOSHO_LIBRARY", Layer.asItLies(served).toString());
                List<String> beforeServe = keysUnder(person);
                PrintStream out = System.out, err = System.err;
                InputStream in = System.in;
                ByteArrayOutputStream e = new ByteArrayOutputStream();
                Object[] rc = new Object[1];
                try {
                    System.setIn(new ByteArrayInputStream(KeyFile.handOver(new byte[32])));
                    System.setOut(new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8)); System.setErr(new PrintStream(e, true, StandardCharsets.UTF_8));
                    Method serve = alone.loadClass("org.researchzosho.Main").getMethod("run", String[].class);
                    Thread t = new Thread(() -> { try { rc[0] = serve.invoke(null, (Object) new String[]{"serve", "--port", "1", "--library-id", "lib_0123456789abcdef", "--vouched-by", "the test", "--key", "stdin"}); } catch (Exception x) { rc[0] = x; } }, "serve-with-a-key");
                    t.setDaemon(true);
                    t.start();
                    t.join(60_000);
                    assertFalse(t.isAlive(), "it went on to serve");
                } finally { System.setIn(in); System.setOut(out); System.setErr(err); }
                assertEquals(2, rc[0], String.valueOf(rc[0]));
                assertTrue(e.toString(StandardCharsets.UTF_8).contains("A library is given its key by its account service only, for a library the service made encrypted: the folder at "), e.toString(StandardCharsets.UTF_8));
                assertEquals(beforeServe, keysUnder(person), "no record and no key file made by a handed-over key");
                keys.getMethod("personFolder", Supplier.class).invoke(null, (Supplier<Path>) null);
            } finally { for (String k : SETTINGS) set.invoke(null, k, ""); }
        } catch (InvocationTargetException e) { fail(e.getCause()); }
        finally { if (was == null) System.clearProperty("researchzosho.layer.encrypted"); else System.setProperty("researchzosho.layer.encrypted", was); }
    }

    /** The calls in the program's sources that make a new key, by the file they are in: the only ones there are. */
    @Test
    void theProgramsSourcesMakeANewKeyInTheListedPlacesAlone() throws Exception {
        Map<String, Integer> found = new TreeMap<>();
        Path base = LayerSourceTest.src().resolve("main").resolve("java");
        try (Stream<Path> s = Files.walk(base)) {
            for (Path f : s.filter(p -> p.toString().endsWith(".java")).toList()) {
                String text = Files.readString(f, StandardCharsets.UTF_8), name = f.getFileName().toString();
                for (String call : List.of("Keys.newKeyBytes(", "MasterKey.make(", "LibraryKeys.made(", "LibraryKeys.make(", "makeOwn(", "ownHome(")) {
                    int n = 0;
                    for (int i = text.indexOf(call); i >= 0; i = text.indexOf(call, i + 1)) n++;
                    if (n > 0) found.merge(name + " " + call, n, Integer::sum);
                }
            }
        }
        assertEquals(Map.ofEntries(
                Map.entry("LibraryKeys.java Keys.newKeyBytes(", 3),                // made (the service's decision), makeOwn and ownHome (a person's, when Encryption.forPerson() says so)
                Map.entry("MasterKeyCommand.java MasterKey.make(", 3),             // accounts master-key new, rotate's new one, and a new one lost before its switch made again
                Map.entry("AccountService.java LibraryKeys.make(", 1),             // a library the service makes, when Encryption.forService() says so
                Map.entry("Node.java LibraryKeys.make(", 1),                       // a node's make, as the service decided
                Map.entry("LibraryArchive.java LibraryKeys.made(", 1),             // an archive a service takes in, when Encryption.forService() says so
                Map.entry("LibraryArchive.java makeOwn(", 1),                      // a person's archive, when Encryption.forPerson() says so
                Map.entry("PersonEncryption.java Keys.newKeyBytes(", 1),           // the first step of a person's own encryption: their key files, before anything is encrypted (stage 4b)
                Map.entry("PersonEncryption.java makeOwn(", 1),                    // a person's new library while their encryption is on (stage 4b)
                Map.entry("ServiceEncryption.java Keys.newKeyBytes(", 1),          // a library a service converts to encrypted, as its setting and its keeper's choice say (stage 4b)
                Map.entry("LibraryKeys.java makeOwn(", 1), Map.entry("LibraryKeys.java ownHome(", 1)), found);   // their own declarations
    }

    @Test
    void theProgramAloneOpensAnEncryptedFolderWithItsKeyAndRefusesItInASentenceWithout() throws Exception {
        // a person's encrypted library, made by the tests' road: its key file in a key folder, its record in its folder
        Path keyFolder = tmp.resolve("keys"), enc = Files.createDirectories(tmp.resolve("encrypted"));
        byte[] k = Keys.newKeyBytes();
        KeyFile.write(keyFolder, "lib_0123456789abcdef", k);
        Keys.record(enc, new LibraryKey(k), RootRecord.PERSON, "lib_0123456789abcdef", Layer.LIBRARY);
        Files.writeString(Files.createDirectories(Layer.root(enc).resolve("raw")).resolve("harbour.md"), "The harbour was built in stages.\n");
        String keyId = Keys.recordOf(enc).keyIdHex();
        Keys.letGo(keyId);
        Path encLater = tmp.resolve("encrypted-later");
        assertTrue(OnDisk.file(enc).renameTo(new File(encLater.toString())), "moved by java.io: a folder this process never opened, as the next process meets it");
        // a folder whose record is gone; a plain library with a note of the record's name; a folder in the middle of a conversion
        Path gone = Files.createDirectories(tmp.resolve("record-gone"));
        Keys.record(gone, new LibraryKey(Keys.newKeyBytes()), RootRecord.PERSON, "lib_00000000000000aa", Layer.LIBRARY);
        Files.writeString(Files.createDirectories(Layer.root(gone).resolve("catalog")).resolve("notes.md"), "words of the library");
        assertTrue(new File(OnDisk.file(gone), RootRecord.NAME).delete());
        Path goneLater = tmp.resolve("record-gone-later");
        assertTrue(OnDisk.file(gone).renameTo(new File(goneLater.toString())), "moved by java.io: a folder this process never opened, as the next process meets it");
        Path stray = tmp.resolve("plain-with-a-note"), converting = tmp.resolve("converting");
        try (URLClassLoader alone = NoSwitchInTheProgramTest.programAlone()) {
            Class<?> store = alone.loadClass("org.researchzosho.librarian.LibraryStore"), keys = alone.loadClass("org.researchzosho.files.Keys");
            keys.getMethod("personFolder", Supplier.class).invoke(null, (Supplier<Path>) () -> Layer.asItLies(keyFolder));
            try {
                // with its key: it opens, and reads as it was written
                Object s = store.getConstructor(Path.class).newInstance(encLater);
                Path root = (Path) store.getMethod("root").invoke(s);
                assertEquals("The harbour was built in stages.\n", Files.readString(root.resolve("raw").resolve("harbour.md")));
                keys.getMethod("letGo", String.class).invoke(null, keyId);
                // without it: the sentence, nothing read or written
                Path f = KeyFile.of(keyFolder, "lib_0123456789abcdef");
                Files.move(f, tmp.resolve("put aside.key"));
                Path again = tmp.resolve("encrypted, moved");
                assertTrue(new File(encLater.toString()).renameTo(new File(again.toString())));
                List<String> before = onDisk(again);
                Object a = store.getConstructor(Path.class).newInstance(again);
                String missing = "The library at " + again.toAbsolutePath().normalize() + " is encrypted, and its key is not on this computer: it belongs at " + Layer.asItLies(f) + ". Put back that file (from the copy you keep of it); without it nothing in the folder can be read.";
                for (String m : List.of("identity", "init")) assertEquals(missing, thrown(store.getMethod(m), a).getMessage(), m);
                assertEquals(before, onDisk(again), "nothing in it was written, moved or removed");
                // its record gone: never taken for an empty library
                List<String> beforeGone = onDisk(goneLater);
                Object g = store.getConstructor(Path.class).newInstance(goneLater);
                String lost = "The folder at " + goneLater.toAbsolutePath().normalize() + " holds files encrypted by the library's file layer (such as ";
                Throwable t = thrown(store.getMethod("init"), g);
                assertTrue(t != null && t.getMessage().startsWith(lost) && t.getMessage().endsWith("Put that file back from a copy of the folder; with it, the folder opens again."), String.valueOf(t));
                assertEquals(beforeGone, onDisk(goneLater));
                // a note of the person's own named as the record: the sentence says what to do
                store.getMethod("init").invoke(store.getConstructor(Path.class).newInstance(Layer.asItLies(stray)));
                Files.writeString(stray.resolve(RootRecord.NAME), "a note of mine\n");
                String said = thrown(store.getMethod("identity"), store.getConstructor(Path.class).newInstance(Layer.asItLies(stray))).getMessage();
                assertTrue(said.endsWith("that file is not one this program wrote: move it out of the folder."), said);
                // sealed names and the conversion's mark together (a conversion stopped part way): the conversion is said, whatever the order
                Files.writeString(goneLater.resolve(Keys.CONVERTING), "");
                List<String> beforeBoth = onDisk(goneLater);
                assertEquals(KeyProblem.CONVERTING.replace("{0}", goneLater.toAbsolutePath().normalize().toString()), thrown(store.getMethod("identity"), store.getConstructor(Path.class).newInstance(goneLater)).getMessage());
                assertEquals(beforeBoth, onDisk(goneLater));
                // a folder in the middle of a conversion: neither plain nor encrypted
                store.getMethod("init").invoke(store.getConstructor(Path.class).newInstance(Layer.asItLies(converting)));
                Files.writeString(converting.resolve(Keys.CONVERTING), "");
                List<String> beforeConverting = onDisk(converting);
                Object c = store.getConstructor(Path.class).newInstance(Layer.asItLies(converting));
                assertEquals(KeyProblem.CONVERTING.replace("{0}", Layer.asItLies(converting).toAbsolutePath().normalize().toString()), thrown(store.getMethod("identity"), c).getMessage());
                assertEquals(beforeConverting, onDisk(converting));
            } finally { keys.getMethod("personFolder", Supplier.class).invoke(null, (Supplier<Path>) null); }
        } catch (InvocationTargetException e) { fail(e.getCause()); }
    }

    /**
     * A name in the layer's form is not evidence that a folder is encrypted: a plain library, or a plain part of a home, that holds a file
     * named with 32 lowercase letters, a folder named with 40 of them with plain files inside, a file of such a name that begins with the
     * layer's magic and no header of its, and a file under a clear name that begins with the magic, opens plain and works.
     */
    @Test
    void theProgramAloneOpensAPlainFolderWhoseNamesLookLikeTheLayersAsPlain() throws Exception {
        Path lib = Files.createDirectories(tmp.resolve("plain-library")), part = Files.createDirectories(tmp.resolve("settings").resolve("recalls"));
        String file32 = "harbour".repeat(5).substring(0, 32), folder40 = "lighthouse".repeat(4), magic30 = "keeper".repeat(5);
        byte[] magicThenText = "\u0089RZLthe rest is ordinary text".getBytes(StandardCharsets.ISO_8859_1);
        assertTrue(SealedRoot.form(file32) != SealedRoot.Form.FOREIGN && SealedRoot.form(folder40) != SealedRoot.Form.FOREIGN && SealedRoot.form(magic30) != SealedRoot.Form.FOREIGN, "the names are in the layer's form");
        for (Path dir : List.of(lib, part)) {
            Files.writeString(dir.resolve(file32), "a note about the harbour\n");
            Files.writeString(Files.createDirectories(dir.resolve(folder40)).resolve("notes.md"), "the lighthouse was lit in 1880\n");
            Files.writeString(dir.resolve(folder40).resolve("harbour.txt"), "the harbour\n");
            Files.write(dir.resolve(magic30), magicThenText);
            Files.write(dir.resolve("starts-like-a-sealed-file.bin"), magicThenText);
        }
        try (URLClassLoader alone = NoSwitchInTheProgramTest.programAlone()) {
            Class<?> store = alone.loadClass("org.researchzosho.librarian.LibraryStore"), layer = alone.loadClass("org.researchzosho.files.Layer");
            Class<?> sealedProvider = alone.loadClass("org.researchzosho.files.SealedProvider");
            Object st = store.getConstructor(Path.class).newInstance(Layer.asItLies(lib));
            store.getMethod("init").invoke(st);
            Object identity = store.getMethod("identity").invoke(st);
            assertTrue(identity != null && Files.readString(lib.resolve("catalog").resolve("library.md"), StandardCharsets.UTF_8).contains("id: lib_"), "a plain library, as ever");
            Path root = (Path) store.getMethod("root").invoke(st);
            assertFalse(sealedProvider.isInstance(root.getFileSystem().provider()));
            assertEquals("a note about the harbour\n", Files.readString(root.resolve(file32)));
            Path p = (Path) layer.getMethod("part", Path.class, String.class).invoke(null, Layer.asItLies(part), "recalls");
            assertFalse(sealedProvider.isInstance(p.getFileSystem().provider()), "a plain part of a home, as ever");
            Files.writeString(p.resolve("feed.jsonl"), "{\"title\":\"a kettle that overheats\"}\n");
            assertEquals("{\"title\":\"a kettle that overheats\"}\n", Files.readString(part.resolve("feed.jsonl")), "written in the clear, as a plain part is");
            assertEquals("the lighthouse was lit in 1880\n", Files.readString(p.resolve(folder40).resolve("notes.md")));
        } catch (InvocationTargetException e) { fail(e.getCause()); }
    }
}
