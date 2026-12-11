package org.researchzosho.files;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.platform.launcher.Launcher;
import org.junit.platform.launcher.LauncherDiscoveryRequest;
import org.junit.platform.launcher.core.LauncherDiscoveryRequestBuilder;
import org.junit.platform.launcher.core.LauncherFactory;
import org.junit.platform.launcher.listeners.SummaryGeneratingListener;
import org.junit.platform.launcher.listeners.TestExecutionSummary;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.junit.platform.engine.discovery.DiscoverySelectors.selectMethod;

/**
 * encrypted-later.txt kept honest: each entry is one test of this tree with a stage and a reason, and, with every root encrypted, each
 * entry a stage lifts is run here and must still fail (one that passes is taken off: its stage did its work). What the encrypted run
 * skips beyond the list is the test task's check at the end of that run (a test cannot see what the other forks skipped).
 */
class EncryptedLaterTest {
    @Test
    void everyEntryIsOneTestOfThisTreeWithItsStageAndItsReason() throws Exception {
        List<EncryptedLater.Entry> all = EncryptedLater.entries();
        assertFalse(all.isEmpty(), "the list is read from " + EncryptedLater.file());
        Set<String> seen = new HashSet<>();
        for (EncryptedLater.Entry e : all) {
            assertTrue(seen.add(e.test()), "twice on the list: " + e.test());
            Class<?> c = Class.forName(e.className(), false, getClass().getClassLoader());
            List<Method> named = Arrays.stream(c.getDeclaredMethods()).filter(m -> m.getName().equals(e.method()) && m.isAnnotationPresent(Test.class)).toList();
            assertEquals(1, named.size(), "one test of that name in " + c.getSimpleName() + ": " + e.test());
            assertTrue(e.stage().equals("3") || e.stage().equals("none"), "a stage that lifts it (3), or none: " + e.test());
            assertTrue(e.reason().length() > 40, "a reason: " + e.test());
        }
    }

    @Test
    @Timeout(value = 30, unit = TimeUnit.MINUTES)
    void eachEntryAStageLiftsStillFailsWithEveryRootEncrypted() throws Exception {
        assumeTrue(SealSwitch.on(), "the entries are run with every root encrypted (-Player=encrypted)");
        Launcher launcher = LauncherFactory.create();
        List<String> passing = new ArrayList<>();
        for (EncryptedLater.Entry e : EncryptedLater.entries()) {
            if (e.stage().equals("none")) continue;   // never run encrypted, by its reason
            Class<?> c = Class.forName(e.className(), false, getClass().getClassLoader());
            Method m = Arrays.stream(c.getDeclaredMethods()).filter(x -> x.getName().equals(e.method()) && x.isAnnotationPresent(Test.class)).findFirst().orElseThrow();
            LauncherDiscoveryRequest r = LauncherDiscoveryRequestBuilder.request().selectors(selectMethod(c, m)).build();
            SummaryGeneratingListener l = new SummaryGeneratingListener();
            EncryptedLater.letThrough = true;
            try { launcher.execute(r, l); } finally { EncryptedLater.letThrough = false; }
            TestExecutionSummary s = l.getSummary();
            assertEquals(1, s.getTestsStartedCount(), "it ran: " + e.test());
            if (s.getTestsSucceededCount() == 1) passing.add(e.test());
            else s.getFailures().forEach(f -> System.out.println("still fails encrypted, " + e.test() + ": " + String.valueOf(f.getException().getMessage()).lines().findFirst().orElse("")));
        }
        assertTrue(passing.isEmpty(), "passes with every root encrypted, so take it off encrypted-later.txt: " + passing);
    }
}
