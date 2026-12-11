package org.researchzosho.files;

import org.junit.platform.engine.TestExecutionResult;
import org.junit.platform.engine.TestSource;
import org.junit.platform.engine.support.descriptor.ClassSource;
import org.junit.platform.engine.support.descriptor.MethodSource;
import org.junit.platform.launcher.TestExecutionListener;
import org.junit.platform.launcher.TestIdentifier;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;

/**
 * What a whole run of the suite skips (a test or a class turned off, or one that stopped on an assumption), one line each into the folder
 * the test task names ({@code researchzosho.test.skips}), in a file of the run's kind: strict, or encrypted. The test task compares the
 * two at the end of an encrypted run: a test skipped with every root encrypted must be on encrypted-later.txt or be skipped by the strict
 * run as well. Nothing is written when the task names no folder (a run of some classes alone, a JVM the test task did not start).
 */
public final class SkipRecord implements TestExecutionListener {
    @Override public void executionSkipped(TestIdentifier id, String reason) { note(id, reason); }

    @Override public void executionFinished(TestIdentifier id, TestExecutionResult result) {
        if (result.getStatus() == TestExecutionResult.Status.ABORTED) note(id, result.getThrowable().map(Throwable::getMessage).orElse("aborted"));
    }

    private static void note(TestIdentifier id, String reason) {
        String dir = System.getProperty("researchzosho.test.skips");
        if (dir == null || dir.isBlank()) return;
        TestSource s = id.getSource().orElse(null);
        String name = s instanceof MethodSource m ? m.getClassName() + "." + m.getMethodName() : s instanceof ClassSource c ? c.getClassName() : null;
        if (name == null) return;
        String kind = SealSwitch.on() ? "encrypted" : "strict";
        Path f = LayerPath.bare(Path.of(dir, kind + "-" + ProcessHandle.current().pid() + ".txt"));
        try { Files.writeString(f, name + "\t" + String.valueOf(reason).replace('\n', ' ') + "\n", StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.APPEND); }
        catch (IOException ignored) { /* the record is the test task's check; a failed line shows as a skip it cannot explain */ }
    }
}
