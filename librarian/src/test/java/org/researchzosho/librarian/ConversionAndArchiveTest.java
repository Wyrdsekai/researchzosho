package org.researchzosho.librarian;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.researchzosho.Config;
import org.researchzosho.files.RootRecord;
import org.researchzosho.files.SwitchHooks;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * A take-home archive and a conversion of the same library, the two at once (A-M4): while the archive is being packed no conversion
 * begins (it keeps the same exclusions every other whole-library work keeps: the library's own lock, and the packing it is in), and
 * while a conversion is under way an archive waits, said in a sentence; neither ever reads the library half one form.
 */
class ConversionAndArchiveTest {
    @TempDir Path tmp;
    AccountStore store;
    Node node;
    long look;

    @AfterEach void stop() throws Exception {
        SwitchHooks.converting = null;
        Node.CONVERT_LOOK_MS = look;
        if (store != null) store.close();
        LiveKeys.off();
        Config.set(AccountService.ROOT, ""); Config.set(AccountService.SERVICE, "");
    }

    static void until(String what, long ms, BooleanSupplier is) throws InterruptedException {
        long end = System.currentTimeMillis() + ms;
        while (!is.getAsBoolean()) { if (System.currentTimeMillis() > end) fail("within " + ms + " ms: " + what); Thread.sleep(50); }
    }

    @Test
    void anArchiveBeingPackedKeepsTheConversionOutAndAConversionUnderWayKeepsTheArchiveOut() throws Exception {
        look = Node.CONVERT_LOOK_MS;
        Node.CONVERT_LOOK_MS = 0;   // the node looks at each round
        Config.set(AccountService.ROOT, tmp.resolve("service-root").toString());
        Config.set(AccountService.SERVICE, "http://127.0.0.1:1");
        LiveKeys.on(tmp, Encryption.OPTIONAL);
        store = AccountStore.open(tmp.resolve("accounts.db").toString());
        node = new Node(store, "http://127.0.0.1:1", new LeaseFenceTest.Standing("http://127.0.0.1:1"), "node_second", tmp.resolve("node-root"));
        AccountStore.Account a = store.createAccount("Ann Example", "", false);
        Node.Made m = node.make("ann", "Ann Example", false);
        store.addLibrary(m.id(), "ann", "Ann Example", a.id(), m.folder());
        store.libraryHome(m.id(), node.id());
        Path library = LibraryPlaces.library(Path.of(m.folder()));
        Files.writeString(library.resolve("raw").resolve("a.md"), "a page\n");
        AccountStore.Library lib = store.library(m.id());
        store.encryptionChoice(lib.id(), "on");   // its keeper asked for it: a conversion is wanted

        // the archive packs, held at its first write
        CountDownLatch writing = new CountDownLatch(1), let = new CountDownLatch(1);
        OutputStream slow = new OutputStream() {
            final AtomicBoolean first = new AtomicBoolean(true);
            @Override public void write(int b) throws IOException { hold(); }
            @Override public void write(byte[] b, int off, int len) throws IOException { hold(); }
            private void hold() throws IOException {
                if (!first.getAndSet(false)) return;
                writing.countDown();
                try { if (!let.await(60, TimeUnit.SECONDS)) throw new IOException("not let go"); } catch (InterruptedException e) { throw new IOException(e); }
            }
        };
        AtomicReference<Throwable> archived = new AtomicReference<>();
        Thread packing = new Thread(() -> { try { node.archive(lib, slow, "the test"); } catch (Throwable t) { archived.set(t); } }, "packing");
        packing.start();
        assertTrue(writing.await(30, TimeUnit.SECONDS), "the archive is being packed");
        for (int i = 0; i < 5; i++) { node.tick(); Thread.sleep(200); }   // the node's rounds look for a library to convert meanwhile
        assertEquals("active", store.library(lib.id()).state(), "no conversion began while it was packed");
        assertNull(store.conversion(lib.id()));
        assertFalse(RootRecord.in(library));
        let.countDown();
        packing.join(30_000);
        assertNull(archived.get(), "the archive was packed whole");
        until("converted once the packing ended", 30_000, () -> { node.tick(); try { return RootRecord.in(library) && store.library(lib.id()).state().equals("active") && store.conversion(lib.id()) == null; } catch (IOException e) { return false; } });

        // the other way: a conversion under way (held at its first write), and an archive asked for meanwhile waits. The hook stands before
        // the opening is asked for: a convert task the wait above queued may run the opening as soon as it is asked for, before any tick here
        CountDownLatch converting = new CountDownLatch(1), go = new CountDownLatch(1);
        AtomicBoolean once = new AtomicBoolean(true);
        SwitchHooks.converting = s -> { if (s.equals("write") && once.getAndSet(false)) { converting.countDown(); try { go.await(60, TimeUnit.SECONDS); } catch (InterruptedException e) { Thread.currentThread().interrupt(); } } };
        ServiceEncryption.keeperPage(store, store.library(lib.id()), "off");
        node.tick();
        assertTrue(converting.await(30, TimeUnit.SECONDS), "the conversion is under way");
        assertEquals("converting", store.library(lib.id()).state());
        Node.Packing refused = assertThrows(Node.Packing.class, () -> node.archive(store.library(lib.id()), OutputStream.nullOutputStream(), "the test"));
        assertTrue(refused.getMessage().contains("That waits until it has finished"), refused.getMessage());
        go.countDown();
        until("opened again", 30_000, () -> { try { return !RootRecord.in(library) && store.library(lib.id()).state().equals("active") && store.conversion(lib.id()) == null; } catch (IOException e) { return false; } });
        assertEquals("a page\n", Files.readString(library.resolve("raw").resolve("a.md")));
    }
}
