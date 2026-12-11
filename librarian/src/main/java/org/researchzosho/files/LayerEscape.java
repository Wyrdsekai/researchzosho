package org.researchzosho.files;

/**
 * A step out of the file layer, in strict mode (a test run): a wrapped path handed to the old file API, compared with a plain one, or a
 * plain path used inside a library's root by the program's own code. An error and not an exception, so that a {@code catch (IOException e)}
 * or a {@code catch (Exception e)} on the way does not turn it into a quiet change of behaviour; it is also written down ({@link Strict}),
 * so the test that caused it fails even when something catches every throwable.
 */
public final class LayerEscape extends Error {
    public LayerEscape(String what) { super(what); }
}
