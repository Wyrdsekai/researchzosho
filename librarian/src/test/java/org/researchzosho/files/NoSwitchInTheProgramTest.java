package org.researchzosho.files;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * The program alone (its own classes and the libraries it ships with, none of the tests') has no road to an encrypted root and none to
 * fixed nonces: the tests' switch, their routing and their seams live in the test sources and are found through LayerHooks on the test
 * class path only. With the switch's own property set, the layer the program makes is the pass-through one; every way into the
 * encrypting one by reflection is refused; the nonces come from the system.
 */
class NoSwitchInTheProgramTest {
    /** The program's classes and its libraries, as the shipped program has them: this class path without the tests' own folders. */
    static URLClassLoader programAlone() throws Exception {
        List<URL> urls = new ArrayList<>();
        for (String e : System.getProperty("java.class.path").split(File.pathSeparator)) {
            String n = e.replace('\\', '/').replaceAll("/{2,}", "/");   // Gradle gives a Windows test JVM its class path with doubled separators
            if (n.contains("/classes/java/test") || n.contains("/resources/test") || n.contains("/test-classes")) continue;
            urls.add(Path.of(e).toUri().toURL());
        }
        return new URLClassLoader(urls.toArray(new URL[0]), ClassLoader.getPlatformClassLoader());
    }

    @Test
    void theProgramAloneHasNoRoadToAnEncryptedRootNorToFixedNonces(@TempDir Path tmp) throws Exception {
        assertNotNull(Layer.HOOKS, "the tests find their hooks: the comparison below is of a real difference");
        String was = System.getProperty("researchzosho.layer.encrypted");
        System.setProperty("researchzosho.layer.encrypted", HexFormat.of().formatHex(new byte[32]).replace('0', '7'));
        try (URLClassLoader alone = programAlone()) {
            Class<?> layer = alone.loadClass("org.researchzosho.files.Layer");
            Field found = layer.getDeclaredField("HOOKS");
            found.setAccessible(true);
            assertNull(found.get(null), "the layer finds no hooks among the program's own classes");
            Class<?> sealedProvider = alone.loadClass("org.researchzosho.files.SealedProvider");
            for (String road : List.of("root", "wrap", "exit")) {
                Object p = layer.getMethod(road, Path.class).invoke(null, tmp.resolve("lib-" + road));
                assertFalse(sealedProvider.isInstance(((Path) p).getFileSystem().provider()), road + " gives no encrypted root, with the switch's property set");
            }
            // every road of Layer's that takes a key source, by reflection: refused
            Class<?> keySource = alone.loadClass("org.researchzosho.files.SealedRoot$KeySource");
            Object keys = Proxy.newProxyInstance(alone, new Class<?>[]{keySource}, (proxy, m, args) -> m.isDefault() ? null : null);
            int roads = 0;
            for (Method m : layer.getDeclaredMethods()) {
                if (!Arrays.asList(m.getParameterTypes()).contains(keySource)) continue;
                roads++;
                m.setAccessible(true);
                Object[] args = new Object[m.getParameterCount()];
                for (int i = 0; i < args.length; i++) args[i] = m.getParameterTypes()[i] == keySource ? keys : m.getParameterTypes()[i] == Path.class ? tmp.resolve("by-reflection") : null;
                try { m.invoke(null, args); fail(m + " made a root with a key source of its caller's"); }
                catch (InvocationTargetException e) { assertInstanceOf(IllegalStateException.class, e.getCause(), String.valueOf(e.getCause())); }
            }
            assertTrue(roads >= 1, "the one road there is was tried");
            Class<?> sealedRoot = alone.loadClass("org.researchzosho.files.SealedRoot");
            Constructor<?> c = sealedRoot.getDeclaredConstructor(Path.class, keySource);
            c.setAccessible(true);
            try { c.newInstance(tmp.resolve("by-reflection"), keys); fail("an encrypted root made by reflection"); }
            catch (InvocationTargetException e) { assertInstanceOf(IllegalStateException.class, e.getCause()); }
            // nonces: no way to give the format a source of one's own, and two drawn are not the same
            Class<?> seal = alone.loadClass("org.researchzosho.files.Seal");
            Class<?> randomness = alone.loadClass("org.researchzosho.files.Seal$Randomness");
            for (Method m : seal.getDeclaredMethods()) assertFalse(Arrays.asList(m.getParameterTypes()).contains(randomness), "a way to set the nonces' source: " + m);
            Method fill = seal.getDeclaredMethod("fill", byte[].class, int.class, int.class);
            fill.setAccessible(true);
            byte[] a = new byte[12], b = new byte[12];
            fill.invoke(null, a, 0, 12);
            fill.invoke(null, b, 0, 12);
            assertFalse(Arrays.equals(a, b), "the system's randomness");
        } finally {
            if (was == null) System.clearProperty("researchzosho.layer.encrypted"); else System.setProperty("researchzosho.layer.encrypted", was);
        }
    }
}
