package org.researchzosho.files;

import org.junit.jupiter.api.extension.AfterEachCallback;
import org.junit.jupiter.api.extension.BeforeEachCallback;
import org.junit.jupiter.api.extension.ExtensionContext;

import java.util.List;

/**
 * Every test, in strict mode: a step out of the file layer during it fails it, even when the code that met the {@link LayerEscape} caught
 * it (a {@code catch (Throwable)}, a thread of its own). Registered for the whole suite (META-INF/services). A step out in a process a
 * test started is read by the test task at the end of the run. With the encryption switch on ({@code -Player=encrypted}), also the
 * complete guard ({@link SealGuard}), before the test's folders are removed.
 */
public final class LayerEscapes implements BeforeEachCallback, AfterEachCallback {
    private static final ExtensionContext.Namespace NS = ExtensionContext.Namespace.create(LayerEscapes.class);

    @Override public void beforeEach(ExtensionContext c) { SealGuard.guardedHere = true; c.getStore(NS).put("from", Strict.found()); }

    @Override public void afterEach(ExtensionContext c) {
        Integer from = c.getStore(NS).get("from", Integer.class);
        if (from == null) return;
        List<String> found = Strict.foundSince(from);
        if (!found.isEmpty()) throw new AssertionError("The file layer was stepped out of during this test:\n  " + String.join("\n  ", found));
        if (!SealSwitch.on()) return;
        // the complete guard (stage 2): every file on disk under an encrypted root is one the layer wrote, every name decrypts
        List<String> wrong = SealGuard.problems();
        if (!wrong.isEmpty()) throw new AssertionError("A file was written round the encrypting file layer during this test, or one of its files does not check:\n  " + String.join("\n  ", wrong.subList(0, Math.min(40, wrong.size()))));
    }
}
