package org.researchzosho.librarian;

import org.researchzosho.Config;
import org.researchzosho.files.KeyProblem;
import org.researchzosho.files.Keys;

import java.io.IOException;
import java.util.List;
import java.util.Locale;

/**
 * Whether a new library is made encrypted, in one place (stage 4a). Under an account service, the setting {@code accounts_encryption}:
 * {@code off} (unset) and {@code optional} make every new library plain, {@code default} and {@code required} make every library the
 * service makes encrypted from its birth (a new account's, {@code accounts library}, the operator's page and API, a node's make, an archive
 * it takes in). A library that exists is converted as the table of stage 4b says (ServiceEncryption). A single person's library is encrypted when
 * they turn their setting encryption on (PersonEncryption). The tests'
 * switch ({@code -Player=encrypted}) is one more input, which the program alone never has.
 *
 * <p>The words every surface shows for a library's state are here too, so the next stage changes them once.
 */
final class Encryption {
    private Encryption() { }

    /** The service's setting. */
    static final String SETTING = "RESEARCHZOSHO_ACCOUNTS_ENCRYPTION";
    static final String OFF = "off", OPTIONAL = "optional", DEFAULT = "default", REQUIRED = "required";
    static final List<String> VALUES = List.of(OFF, OPTIONAL, DEFAULT, REQUIRED);

    /** The setting's value now, as it is given (lower case); unset is {@code off}. A value that is none of the four is refused by {@link #check}. */
    static String value() {
        String v = Config.live(SETTING);   // read again when the settings file changed: a change reaches a running service's next look (stage 4b)
        v = v == null ? "" : v.strip().toLowerCase(Locale.ROOT);
        return v.isEmpty() ? OFF : v;
    }

    /**
     * A value that is none of the four, from the settings file or the environment, refused in a sentence that names them: a security
     * setting never falls back to off on a typo.
     */
    static void check() throws KeyProblem {
        String v = value();
        if (!VALUES.contains(v)) throw new KeyProblem("accounts_encryption is set to \"" + Config.get(SETTING).strip() + "\", which is not one of off, optional, default, required, so nothing was done. Set it to one of them: researchzosho settings set accounts_encryption <value> (or where the service's environment sets it).");
    }

    /** Whether a library an account service makes now is made encrypted from its birth. */
    static boolean forService() throws KeyProblem { check(); String v = value(); return v.equals(DEFAULT) || v.equals(REQUIRED) || Keys.switchEncryptsNew(); }

    /** Whether a library of a single person's own made now is encrypted: the person's setting encryption (stage 4b), or the tests' switch. */
    static boolean forPerson() { return Keys.switchEncryptsNew() || PersonEncryption.on() && UseLock.applies(); }

    /**
     * Whether the service, a node of it, needs the master key on this machine to start: any value but {@code off}, or a store that keeps a
     * library's key whatever the value (its libraries would not open without it), or the tests' switch.
     */
    static boolean needsMaster(AccountStore store) throws IOException { return !value().equals(OFF) || Keys.switchEncryptsNew() || !store.keysByMaster().isEmpty(); }

    /** Whether the surfaces say each library's state: any value but {@code off}, or a store that keeps a library's key. Off with none: as before. */
    static boolean shown(AccountStore store) throws IOException { return !value().equals(OFF) || !store.keysByMaster().isEmpty(); }

    // ---- the words, one place ----

    /** A library encrypted. */
    static final String ENCRYPTED = "encrypted";
    /** A library not encrypted, under any value but required. */
    static final String PLAIN = "not encrypted";
    /** A library not encrypted under required: made before, and not converted yet. */
    static final String NOT_YET = "not encrypted yet";

    /** The word {@code accounts} and the operator's page show for a library: encrypted, not encrypted, pending with what comes next, being converted with how far (stage 4b). */
    static String word(AccountStore store, AccountStore.Library l) throws IOException { return ServiceEncryption.word(store, l); }

    /** The value the operator's API gives for a library: {@code encrypted}, {@code plain}, {@code pending} (to be encrypted), or {@code converting}. */
    static String apiWord(AccountStore store, AccountStore.Library l) throws IOException { return ServiceEncryption.apiWord(store, l); }

    /** What a library taken in plain under required is told. */
    static final String TAKEN_NOT_YET = "It is not encrypted yet: it is encrypted once nobody has used it for ten minutes.";
}
