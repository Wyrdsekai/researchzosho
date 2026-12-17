package org.researchzosho.librarian;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.researchzosho.Config;

import java.nio.file.Path;
import java.util.Map;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * The watch on its own thread, as a running service has it (0.8.11): a change written to the store by another process holds in a
 * running account service within seconds, with no restart, and a store that stops answering leaves the last values. It waits on real
 * time, so it runs at the release gates (gates-only-tests.txt); ServiceChoicesTest takes each look by hand.
 */
class ServiceChoicesWatchTest {
    @BeforeEach @AfterEach void clean() throws Exception {
        Config.choose(Map.of());
        Config.set(AccountService.SIGNUP, "");
        ServiceChoices.EVERY_MS = 2_000;
    }

    @Test
    void aChangeMadeElsewhereHoldsInARunningServiceWithinSeconds(@TempDir Path tmp) throws Exception {
        ServiceChoices.EVERY_MS = 100;
        String file = tmp.resolve("accounts.db").toString();
        try (AccountStore elsewhere = AccountStore.open(file); AccountStore here = AccountStore.open(file)) {
            AccountService svc = AccountService.start(here, "127.0.0.1", 0, self -> new ChildLibraries(here, self));
            try {
                assertEquals("invited", AccountService.signup());
                elsewhere.choose(AccountService.SIGNUP, "anyone", "the command line");   // settings set on another machine of the service
                waitFor(() -> AccountService.signup().equals("anyone"), "the running service goes by it");
                elsewhere.choose(AccountService.SIGNUP, "", "the command line");
                waitFor(() -> AccountService.signup().equals("invited"), "and by its unset");
                elsewhere.choose(AccountService.SIGNUP, "domain", "the command line");
                waitFor(() -> AccountService.signup().equals("domain"), "and by the next change");
                here.close();   // the store gone for this process
                Thread.sleep(400);
                assertEquals("domain", AccountService.signup(), "the last value read holds");
            } finally { svc.stop(); }
        }
    }

    static void waitFor(BooleanSupplier ok, String what) throws InterruptedException {
        long until = System.currentTimeMillis() + 10_000;
        while (!ok.getAsBoolean()) {
            if (System.currentTimeMillis() > until) throw new AssertionError("not within ten seconds: " + what);
            Thread.sleep(20);
        }
    }
}
