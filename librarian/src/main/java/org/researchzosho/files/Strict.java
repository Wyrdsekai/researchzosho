package org.researchzosho.files;

import java.io.IOException;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.CodeSource;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Strict mode, for the tests: every library's root goes through the file layer, and every step out of it is loud. On when the system
 * property {@link #PROPERTY} names a folder, where what was found is written, one file a process (a library process a test starts is
 * given the same property, so what it finds lands there too).
 *
 * <ul>
 *   <li>A wrapped path given to the old file API ({@code toFile()}), or memory-mapped, throws {@link LayerEscape}.</li>
 *   <li>A wrapped path compared with a plain one ({@code equals}, {@code startsWith}, {@code endsWith}, {@code relativize},
 *   {@code compareTo}, {@code isSameFile}, an absolute plain path resolved onto a wrapped one) throws, from either side: with
 *   {@link StrictDefaultProvider} the plain paths of the process are this layer's too, so the comparison a plain path would answer
 *   {@code false} to without a word is seen.</li>
 *   <li>A plain path used inside a library's root by the program's own code (not a test's) throws: that is the path a text turned back
 *   into, a record's absolute path read back, a setting. Not when the path was given to an act on a folder as it lies
 *   ({@link Layer#asItLies}: a copy, a move, a measure, a removal, a listing, and what the listing gives) or named as an exit
 *   ({@link Layer#exit}); a name looked up inside a library from an act's folder is neither.</li>
 * </ul>
 *
 * <p>A path turned into text and opened by text (java.io, a program, a database) is not seen here at run time; LayerSourceTest counts
 * every such form in the sources against layer-outside.txt instead.
 */
public final class Strict {
    private Strict() { }

    /** The system property that turns strict mode on, naming the folder where what it finds is written. */
    public static final String PROPERTY = "researchzosho.layer.strict";

    public static boolean on() { String v = System.getProperty(PROPERTY); return v != null && !v.isBlank(); }

    private static Path folder() { String v = System.getProperty(PROPERTY); return v == null || v.isBlank() ? null : Path.of(v.strip()); }

    // ---- the roots wrapped in this process ----

    private static final Set<Path> ROOTS = ConcurrentHashMap.newKeySet();

    /** A library's root (a path of the platform, absolute and normalized), wrapped in this process. */
    static void root(Path platform) { ROOTS.add(platform); }

    /** Whether a path of the platform lies strictly inside a wrapped root (a name inside a library, not the root itself). */
    static boolean insideARoot(Path platform) {
        if (ROOTS.isEmpty() || !on()) return false;
        if (!platform.isAbsolute()) return false;
        Path p = platform.normalize(), r = rootOf(p);
        return r != null && !r.equals(p);
    }

    /** The wrapped root {@code platform} lies inside (or is), null when none. */
    static Path rootOf(Path platform) {
        if (ROOTS.isEmpty()) return null;
        Path p = platform.isAbsolute() ? platform.normalize() : platform.toAbsolutePath().normalize();
        for (Path a = p; a != null; a = a.getParent()) if (ROOTS.contains(a)) return a;
        return null;
    }

    // ---- the three kinds of step ----

    /** A plain path used for {@code op} by the program: refused when it lies in a wrapped root and the code is not a test's and does not say it handles the files as they lie. */
    static void plainUse(Path path, String op) {
        if (ROOTS.isEmpty() || !on()) return;
        if (path instanceof LayerPath l && (l.asItLies || l.exit || l.testMade)) return;   // an act's or an exit's, or a test's
        Path platform = path instanceof LayerPath l ? l.d : path;
        Path root = rootOf(platform);
        if (root == null) return;
        Class<?> c = caller();
        if (c == null || test(c)) return;
        escape(op + " through a plain path inside the library at " + root + ": " + platform);
    }

    /** A wrapped path met a plain one in {@code op}: refused in strict mode; otherwise the caller answers as a foreign path would be answered. */
    static void mixed(String op, Path a, Object b) {
        if (on()) escape("a path of the layer and a plain path met in " + op + ": " + text(a) + " and " + text(b));
    }

    /** The old file API or a mapping asked of a wrapped path: refused in strict mode. */
    static void refused(String what, Path p) {
        if (on()) escape(what + " of a path of the layer: " + text(p));
    }

    private static String text(Object p) { return p instanceof LayerPath l ? (l.fs.plain ? "(plain) " : "(layer) ") + l.d : p instanceof Path q ? "(plain) " + q : String.valueOf(p); }

    /**
     * Whether a plain path made now is a test's own: made by a test's code, or by the test framework for a test (a {@code @TempDir}). A
     * test's paths, and what is resolved from them, may be used inside a library's root by any code: a fixture written, a folder handed to
     * the program. What is refused is a plain path the program made itself (from a text, a setting, a record) and used there.
     */
    static boolean madeByATest() {
        if (!on()) return false;
        Class<?> c = caller();
        return c == null || test(c);
    }

    // ---- what is written down ----

    private static final List<String> FOUND = new ArrayList<>();

    /** How many steps out this process has met; a test's extension compares it before and after each test. */
    public static synchronized int found() { return FOUND.size(); }

    /** The steps out met since the {@code from}-th. */
    public static synchronized List<String> foundSince(int from) { return new ArrayList<>(FOUND.subList(Math.min(from, FOUND.size()), FOUND.size())); }

    private static final ThreadLocal<Boolean> PROVOKED = ThreadLocal.withInitial(() -> false);

    /**
     * What {@code r} does when it steps out of the layer on purpose (a test of this mode): the {@link LayerEscape} it threw, not written
     * down; null when it stepped out nowhere.
     */
    public static LayerEscape provoked(Runnable r) {
        boolean was = PROVOKED.get();
        PROVOKED.set(true);
        try { r.run(); return null; }
        catch (LayerEscape e) { return e; }
        finally { PROVOKED.set(was); }
    }

    static void escape(String what) {
        String where = frames(12);
        if (PROVOKED.get()) throw new LayerEscape(what + " (at " + where.split(" < ")[0] + ")");
        String line = what + "\tat " + where;
        synchronized (Strict.class) { FOUND.add(line); }
        Path f = folder();
        if (f != null) {
            try {
                Files.createDirectories(f);
                Files.writeString(f.resolve("escapes-" + ProcessHandle.current().pid() + ".tsv"), line.replace('\n', ' ') + "\n", StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
            } catch (IOException | RuntimeException e) { /* written in this process's list all the same */ }
        }
        throw new LayerEscape(what + " (at " + where.split(" < ")[0] + ")");
    }

    // ---- whose code it is ----

    private static final StackWalker WALKER = StackWalker.getInstance(StackWalker.Option.RETAIN_CLASS_REFERENCE);

    private static boolean passing(String c) {
        return c.startsWith("java.") || c.startsWith("jdk.") || c.startsWith("sun.") || c.startsWith("com.sun.") || c.startsWith("org.researchzosho.files.")
                || c.startsWith("org.apache.lucene.") || c.startsWith("com.fasterxml.") || c.startsWith("org.junit.") || c.startsWith("org.opentest4j.")
                || c.startsWith("org.gradle.") || c.startsWith("worker.") || c.startsWith("org.slf4j.") || c.startsWith("ch.qos.");
    }

    /** The first class on the stack that is neither the platform's, nor this layer's, nor a library's the program uses. */
    static Class<?> caller() {
        return WALKER.walk(s -> s.map(StackWalker.StackFrame::getDeclaringClass).filter(c -> !passing(c.getName())).findFirst().orElse(null));
    }

    /** The first frame on the stack that is neither the platform's, nor this layer's, nor a library's the program uses; null when none. */
    static StackWalker.StackFrame callerFrame() {
        return WALKER.walk(s -> s.filter(f -> !passing(f.getClassName())).findFirst().orElse(null));
    }

    private static String frames(int n) {
        return WALKER.walk(s -> {
            StringBuilder b = new StringBuilder();
            s.filter(f -> !passing(f.getClassName())).limit(n).forEach(f -> b.append(b.length() == 0 ? "" : " < ").append(f.getClassName()).append('.').append(f.getMethodName()).append(':').append(f.getLineNumber()));
            return b.toString();
        });
    }

    private static final Map<Class<?>, Boolean> TESTS = new ConcurrentHashMap<>();

    /** Whether a class is a test's: compiled from the test sources (its classes folder is a test one). */
    static boolean test(Class<?> c) {
        return TESTS.computeIfAbsent(c, k -> {
            try {
                CodeSource s = k.getProtectionDomain().getCodeSource();
                URL u = s == null ? null : s.getLocation();
                String at = u == null ? "" : u.getPath();
                return at.contains("/classes/java/test") || at.contains("/test-classes") || at.contains("/classes/test");
            } catch (SecurityException e) { return false; }
        });
    }
}
