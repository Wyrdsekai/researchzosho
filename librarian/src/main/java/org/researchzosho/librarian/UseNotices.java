package org.researchzosho.librarian;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.researchzosho.Config;
import org.researchzosho.tools.Outbound;

import java.io.IOException;
import java.net.http.HttpClient;
import java.time.Duration;

/**
 * A notice when a use ends (2026-12-09): whoever runs the service names one address of a program of their own ({@code accounts_notices}),
 * and after each use of a library has ended the service tells it there, {@code POST <address>/use-ended}: the account (its id, and its ref
 * when it has one), the library, the kind, the job where there is one, how it ended, when, and what it came to; no words of the question.
 * Signed and delivered as the spending plug-in's calls are (the same key, a type of its own, the outbox and its retries), in a line of the
 * outbox of its own, so a receiver that does not answer holds back nothing the plug-in is owed, nor the other way round. Unlike the plug-in
 * it decides nothing: a service with the built-in caps names it alone. docs/public/SPENDING_PLUGIN.md, "The use-ended notice".
 */
final class UseNotices {
    private UseNotices() { }

    /** The setting that names the address; unset, or off, no notice is written. */
    static final String SETTING = "RESEARCHZOSHO_ACCOUNTS_NOTICES";
    /** The outbox's line the notices wait in, the call's path and its kind, and the type its JWT carries. */
    static final String DEST = "notices", PATH = "/use-ended", KIND = "use_ended", TYP = "rz-notice+jwt";

    private static volatile Sender sender;

    /** The address, without a slash at its end; null when the setting names none. */
    static String url() { return address(Config.get(SETTING)); }

    /**
     * The address a use's end is told to, for a process that closes uses: its own setting, else the one the service shares through the
     * store ({@link ServiceSettings#NAMED}). The command line's {@code accounts remove} closes the open uses of an account it removes in
     * a process of its own, which reads no shared settings: there the service's address is the store's.
     */
    static String url(AccountStore store) throws IOException {
        String own = url(), set = Config.explicit(SETTING);
        return own != null || store == null || set != null && !set.isBlank() ? own : address(store.serviceSettings().get(SETTING));   // its own "off" holds
    }

    private static String address(String v) { return v == null || v.isBlank() || v.strip().equalsIgnoreCase("off") ? null : v.strip().replaceAll("/+$", ""); }

    /**
     * What a notice's id begins with: a notice's {@code jti} is never a {@code spent}'s, which is the use's id, so one program at both
     * addresses keeps one table of the ids it has taken (the review of 2026-12-09, M1). {@code use.id} is what joins the two.
     */
    static final String ID = "end_";

    /** A notice's id: {@link #ID} and the use's id for its end; with "~" and the millionths it came to for a whole told again. */
    static String id(String use, Spending.Actual actual, boolean again) { return ID + use + (again ? "~" + actual.micros() : ""); }

    /**
     * A use's end written at the end of the notices' line, in the transaction that closes the use, or ({@code again}) in the one that
     * writes what came later under it; nothing when no address is named. Its id ({@link #id}) is the same on every try.
     */
    static void ended(AccountStore store, AccountStore.Use u, Spending.Actual actual, boolean again) throws IOException {
        if (url(store) == null) return;
        String id = id(u.id(), actual, again);
        ObjectNode o = Statement.M.createObjectNode();
        ObjectNode use = o.putObject("use");
        use.put("id", u.id()); use.put("account", u.account());
        String ref = store.accountRef(u.account());
        if (!ref.isEmpty()) use.put("account_ref", ref);   // the reference the program that made the account gave it (OperatorApi), only when it has one
        use.put("library", u.library()); use.put("kind", u.kind()); use.put("job", u.job()); use.put("payer", u.payer());
        PluginSpending.ended(o, actual);
        o.set("actual", PluginSpending.actualJson(store, u.id(), actual));
        store.outboxAdd(DEST, id, o.toString());
        Sender s = sender;
        if (s != null) s.wake();
    }

    /**
     * The sender of the notices' line, started with the service when an address is named; one process of the service sends at a time.
     * With none named nothing is sent, and what waits is kept: it is sent once an address is named again (a process that started without
     * the setting never removes what another sends).
     */
    static Sender start(AccountStore store, String issuer, String holder) {
        String url = url();
        if (url == null) return null;
        Sender s = new Sender(store, holder, url, issuer);
        sender = s;
        s.start();
        return s;
    }

    /** The sender stopped, and forgotten when it is the one notices wake. */
    static void stop(Sender s) {
        if (s == null) return;
        s.stop();
        if (sender == s) sender = null;
    }

    private static final HttpClient HTTP = Outbound.client(HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).connectTimeout(Duration.ofSeconds(5)).build());

    /** The notices' line: each use's end at {@code <address>/use-ended}. */
    static final class Sender extends OutboxSender {
        private final String url, issuer;

        Sender(AccountStore store, String holder, String url, String issuer) {
            super(store, holder, DEST, "outbox-notices", url, TYP, "the receiver of use notices", "notices-outbox", HTTP);
            this.url = url; this.issuer = issuer;
        }

        @Override Call call(AccountStore.Outgoing o, JsonNode body) {
            ObjectNode c = claims(issuer, url, KIND, o.id());
            body.fields().forEachRemaining(f -> c.set(f.getKey(), f.getValue()));
            return new Call(PATH, c, false, o.id().split("~", 2)[0]);
        }
    }
}
