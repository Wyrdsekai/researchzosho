package org.researchzosho.files;

import java.nio.file.FileSystemException;

/**
 * A file or a name of an encrypted library that does not check: it was changed, cut or put there by something other than the library, or
 * it belongs to another library. Never clear rubbish in its place.
 */
public final class ChangedOnDisk extends FileSystemException {
    ChangedOnDisk(String file, String why) { super(file, null, why); }

    @Override public String getMessage() { return getFile() + " cannot be read: " + getReason() + "."; }
}
