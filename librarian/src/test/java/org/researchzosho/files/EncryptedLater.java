package org.researchzosho.files;

import org.junit.jupiter.api.extension.ConditionEvaluationResult;
import org.junit.jupiter.api.extension.ExecutionCondition;
import org.junit.jupiter.api.extension.ExtensionContext;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * The tests the encrypted run does not run ({@code librarian/encrypted-later.txt}: the test, the stage of the encryption work that lifts
 * it, why), and the condition that leaves them out of a run with every root encrypted: each is reported skipped, with its stage and its
 * reason. {@link EncryptedLaterTest} keeps the list honest; the test task checks at the end of an encrypted run that it skipped nothing
 * else the strict run does not skip too ({@link SkipRecord}).
 */
public final class EncryptedLater implements ExecutionCondition {
    /** One line of the list. */
    record Entry(String test, String stage, String reason) {
        String className() { return test.substring(0, test.lastIndexOf('.')); }
        String method() { return test.substring(test.lastIndexOf('.') + 1); }
    }

    /** Set while {@link EncryptedLaterTest} runs the list's tests itself, to see whether any passes now. */
    static volatile boolean letThrough;

    private static volatile List<Entry> entries;

    static Path file() {
        String given = System.getProperty("researchzosho.encrypted.later");
        return given != null && !given.isBlank() ? Path.of(given) : Path.of("encrypted-later.txt");
    }

    static List<Entry> entries() {
        List<Entry> e = entries;
        if (e != null) return e;
        List<Entry> out = new ArrayList<>();
        try {
            for (String line : Files.readAllLines(file(), StandardCharsets.UTF_8)) {
                String l = line.strip();
                if (l.isEmpty() || l.startsWith("#")) continue;
                String[] f = l.split("\\|", 3);
                if (f.length != 3) throw new IllegalStateException("encrypted-later.txt: not \"test | stage | reason\": " + l);
                out.add(new Entry(f[0].strip(), f[1].strip(), f[2].strip()));
            }
        } catch (IOException x) { throw new UncheckedIOException(x); }
        return entries = List.copyOf(out);
    }

    static Optional<Entry> of(String className, String method) {
        String t = className + "." + method;
        return entries().stream().filter(e -> e.test().equals(t)).findFirst();
    }

    @Override public ConditionEvaluationResult evaluateExecutionCondition(ExtensionContext c) {
        if (!SealSwitch.on() || letThrough) return ConditionEvaluationResult.enabled("");
        Optional<Method> m = c.getTestMethod();
        if (m.isEmpty()) return ConditionEvaluationResult.enabled("");
        return of(m.get().getDeclaringClass().getName(), m.get().getName())
                .map(e -> ConditionEvaluationResult.disabled("encrypted-later.txt, stage " + e.stage() + ": " + e.reason()))
                .orElse(ConditionEvaluationResult.enabled(""));
    }
}
