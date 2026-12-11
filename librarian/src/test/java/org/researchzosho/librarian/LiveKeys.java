package org.researchzosho.librarian;

import org.researchzosho.Config;
import org.researchzosho.files.KeyFile;
import org.researchzosho.files.Keys;
import org.researchzosho.files.Layer;
import org.researchzosho.files.LibraryKey;
import org.researchzosho.files.MasterKey;
import org.researchzosho.files.RootRecord;
import org.researchzosho.files.SwitchHooks;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.Arrays;

/**
 * A test's service that encrypts its new libraries, by the program's own roads (stage 4a): the setting accounts_encryption, a master key
 * made as the command makes it at the place the setting accounts_master_key_file names, and a person's key folder named to the program.
 * The switch's guard is told of both, as it is of the run's own.
 */
final class LiveKeys {
    private LiveKeys() { }

    /** {@code accounts_encryption} at {@code value}, a master key made under {@code tmp/service}, a person's key folder under {@code tmp/person}. */
    static void on(Path tmp, String value) throws IOException {
        Config.set(Encryption.SETTING, value);
        Path m = tmp.resolve("service").resolve("accounts-master.key");
        Config.set(LibraryKeys.MASTER, m.toString());
        MasterKey.make(m);
        SwitchHooks.seenMaster(m);
        Path k = tmp.resolve("person").resolve("keys");
        Keys.personFolder(() -> k);
        SwitchHooks.seen(k);
        LibraryKeys.forget();
    }

    /** The same with {@code required}. */
    static void on(Path tmp) throws IOException { on(tmp, Encryption.REQUIRED); }

    /**
     * A library of a person's own made encrypted, as a library released from a service lies (its key file in the person's key folder, its
     * record in its folder): the program makes none in this version, a person's switch being the next stage's.
     */
    static LibraryKey own(Path library, String id) throws IOException {
        byte[] lk = Keys.newKeyBytes();
        try {
            KeyFile.write(LibraryKeys.personFolder(), id, lk);
            LibraryKey k = new LibraryKey(lk.clone());
            Keys.record(library, k, RootRecord.PERSON, id, Layer.LIBRARY);
            return k;
        } finally { Arrays.fill(lk, (byte) 0); }
    }

    /** The key of a person's own settings folder's content held as this process's home's key, its file made when there is none. */
    static LibraryKey home() throws IOException {
        Path f = KeyFile.of(LibraryKeys.personFolder(), "home");
        byte[] lk;
        if (Files.exists(f, LinkOption.NOFOLLOW_LINKS)) lk = KeyFile.readIn(LibraryKeys.personFolder(), "home");
        else { lk = Keys.newKeyBytes(); KeyFile.write(LibraryKeys.personFolder(), "home", lk); }
        LibraryKey k = new LibraryKey(lk);
        Keys.home(k, RootRecord.PERSON, "home");
        return k;
    }

    /** All of it put back: the settings unset, the person's key folder the program's own. */
    static void off() throws IOException {
        Config.set(Encryption.SETTING, "");
        Config.set(LibraryKeys.MASTER, "");
        Keys.personFolder(null);
        LibraryKeys.forget();
    }
}
