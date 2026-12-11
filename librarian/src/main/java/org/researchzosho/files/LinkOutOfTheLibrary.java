package org.researchzosho.files;

import java.nio.file.FileSystemException;

/**
 * A path of an encrypted library whose way passes a link that points outside the library's root. An encrypted library does not follow
 * such a link: what lies beyond it is not read, written, made, listed or looked at through the library, and nothing of the library is
 * ever written there (it would lie outside it, sealed where nothing looks or clear where a person thinks it is kept). The link itself
 * stays a link: its own attributes, its target as text, its removal. {@code toRealPath} alone answers, with the plain path of the real
 * place, so a check of where a path lies says "outside" in its own words.
 */
public final class LinkOutOfTheLibrary extends FileSystemException {
    private static final long serialVersionUID = 1L;

    /** {@code link}: the clear path of the link; {@code asked}: the path the call was given, when it is another. */
    LinkOutOfTheLibrary(String link, String asked) {
        super(link, asked, "a link that leaves the encrypted library, which does not follow it");
    }
}
