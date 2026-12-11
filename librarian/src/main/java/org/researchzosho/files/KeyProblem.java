package org.researchzosho.files;

import java.io.IOException;
import java.io.UncheckedIOException;

/**
 * A key that is not there, not the right one, or not whole, said in a plain sentence for whoever reads it (a person, the service's log):
 * what is so and what to do. Never a key's bytes, never a wrapped key's.
 */
public final class KeyProblem extends IOException {
    public KeyProblem(String sentence) { super(sentence); }

    /** The sentence alone: what a wrapper made of it says (a listing's unchecked error takes its cause's string), never the class's name. */
    @Override public String toString() { return getMessage(); }

    /**
     * {@code e} said again, unchecked, when it is a key's problem or carries one: for a catch that reads its failures as "nothing there",
     * which a missing key must never be (the person's content would vanish without a word). Returns when it is not one.
     */
    public static void loud(Throwable e) {
        for (Throwable t = e; t != null; t = t.getCause()) if (t instanceof KeyProblem p) throw new UncheckedIOException(p.getMessage(), p);
    }

    /**
     * The sentence of a folder in the middle of being encrypted or opened in place ({0}: the folder): it holds the conversion's mark
     * ({@link Keys#CONVERTING}), and part of it is in one form and part in the other, so it is not opened either way.
     */
    public static final String CONVERTING = "The folder at {0} holds the file " + Keys.CONVERTING + ": it is in the middle of being encrypted or opened, and the conversion must finish before it can be used. Nothing in it was read or written. If nothing is converting it, that file is not one this program wrote: move it out of the folder.";

    /**
     * The sentence of a folder that holds files the layer wrote and whose record is gone ({0}: the folder, {1}: one such file, from the
     * folder). It is never taken for a plain folder: that would read it as empty and write the person's content into it in the clear.
     */
    public static final String RECORD_LOST = "The folder at {0} holds files encrypted by the library's file layer (such as {1}) and not the file " + RootRecord.NAME
            + ", which says which key opens them, so nothing in it was read or written. Put that file back from a copy of the folder; with it, the folder opens again.";
}
