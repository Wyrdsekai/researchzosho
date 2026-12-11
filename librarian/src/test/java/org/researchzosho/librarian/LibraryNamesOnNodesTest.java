package org.researchzosho.librarian;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.researchzosho.Config;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A service whose libraries are made on its nodes (the independent reader's R15, 2026-12-09): four accounts at once whose names give one
 * library name, fifteen rounds. The name is taken in the store before any node is asked, so two makes never send one name, and no node is
 * left with a folder that no library row and no account stands behind. Nodes answer over their own ports, as HomeNodeTest's do.
 */
class LibraryNamesOnNodesTest {
    final List<String> set = new ArrayList<>();
    AccountStore store;
    final List<Node> nodes = new ArrayList<>();
    final List<NodeServer> servers = new ArrayList<>();
    ExecutorService pool;

    void setting(String key, String value) throws IOException { Config.set(key, value); set.add(key); }

    @AfterEach void stop() throws Exception {
        if (pool != null) pool.shutdownNow();
        for (Node n : nodes) n.stopAll();
        for (NodeServer s : servers) s.stop();
        if (store != null) store.close();
        for (String k : set) Config.set(k, "");
    }

    void node(String id, Path root, String issuer) throws Exception {
        Node n = new Node(store, issuer, new HomeNodeTest.Marked(id), id, root);
        servers.add(NodeServer.start(n, store, issuer, "127.0.0.1", 0));
        n.start();
        nodes.add(n);
    }

    @Test
    void makesAtOnceOnTwoNodesLeaveNoFolderOfNobodys(@TempDir Path tmp) throws Exception {
        String issuer = "http://127.0.0.1:1";
        setting(AccountService.ROOT, tmp.resolve("svc").toString());
        setting(AccountService.SETTING, "on");
        setting(AccountService.SERVICE, issuer);
        setting(Node.OWN, "off");
        store = AccountStore.open(tmp.resolve("svc").resolve("accounts.db").toString());
        Path ra = tmp.resolve("node-a"), rb = tmp.resolve("node-b");
        node("node_a", ra, issuer); node("node_b", rb, issuer);
        assertTrue(AccountService.onNodes(store)); assertEquals(2, Nodes.liveIn(store).size());
        pool = Executors.newFixedThreadPool(4);
        Map<String, Integer> outcomes = new HashMap<>();
        for (int n = 0; n < 15; n++) {
            CountDownLatch go = new CountDownLatch(1);
            List<Future<String>> all = new ArrayList<>();
            for (String name : List.of("w." + n, "w_" + n, "w-" + n, "W " + n)) all.add(pool.submit(() -> {
                go.await();
                try { AccountService.newAccount(store, AccountService.root(), name, "", false, "the test", true, "ref-" + name); return "made"; }
                catch (IOException e) { return "refused: " + e.getMessage(); }
            }));
            go.countDown();
            for (Future<String> f : all) outcomes.merge(f.get(), 1, Integer::sum);
        }
        assertEquals(Map.of("made", 60), outcomes, "every make made, none refused for a name another held");
        Set<String> rows = new HashSet<>();
        for (AccountStore.Library l : store.libraries()) rows.add(Path.of(l.folder()).toAbsolutePath().normalize().toString());
        List<String> nobodys = new ArrayList<>();
        for (Path root : List.of(ra, rb)) {
            Path libs = root.resolve("libraries");
            if (!Files.isDirectory(libs)) continue;
            try (Stream<Path> s = Files.list(libs)) { for (Path p : s.toList()) if (!rows.contains(p.toAbsolutePath().normalize().toString())) nobodys.add(root.getFileName() + "/" + p.getFileName()); }
        }
        assertEquals(List.of(), nobodys, "a folder on a node that no library row stands behind");
        for (AccountStore.Account a : store.accounts()) {
            List<AccountStore.Library> kept = store.librariesKeptBy(a.id());
            assertEquals(1, kept.size(), a.name());
            LibraryStore.Identity id = new LibraryStore(LibraryPlaces.library(LibraryPlaces.folder(kept.get(0)))).identity();
            assertEquals(kept.get(0).id(), id.id(), a.name()); assertEquals(a.name(), id.name(), a.name());
        }
        assertEquals(60, store.libraries().size());
    }
}
