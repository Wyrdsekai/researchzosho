package org.researchzosho.librarian;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import org.researchzosho.Config;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

import static org.researchzosho.librarian.Pages.esc;
import static org.researchzosho.librarian.Pages.t;

/**
 * Running the service from the chat (0.8.12), the service's side. Whoever runs the service asks in plain words in the chat of a library
 * they keep; the chat's model reads the service through one tool, or prepares a change of it. A library reads strangers' pages all day,
 * so it never gets the power itself: its process may only ask the service to PREPARE a change, which the service keeps here for ten
 * minutes (who, what, the value before and after). The change is carried out only on the service's own form ({@link #CHANGE}), posted by
 * the person's own browser from the same site with the session cookie the library never sees, after they showed it is them in the last
 * five minutes, and while the value is still the one the card showed. A change never confirmed leaves nothing: its row goes with its ten
 * minutes, and nothing is written to the audit log.
 *
 * <p>The library is answered only under a statement the service signed with {@code adm} ({@link Statement.Claims#runsService}), which it
 * signs only for the person's own post to the chat, in a browser, in the library they keep with nobody else let in, while their account
 * runs the service; and all of that is checked again here against the store, since the statement is a minute old by then.
 */
final class ServiceChat {
    private ServiceChat() { }

    private static final Logger LOG = LoggerFactory.getLogger(ServiceChat.class);

    /** Where a library asks: the reads, and a change prepared. A library's own route, as /internal/access is. */
    static final String PATH = "/internal/service";
    /** The service's own form where the person confirms or cancels a prepared change. */
    static final String CHANGE = "/operator/change";
    /** The library's chat: the one post whose statement may say {@code adm}. */
    static final String CHAT = "/chat";
    /** How long a prepared change waits for the person's confirm; tests shorten it. The store forgets it after ten minutes in any case. */
    static volatile long LIFE_MS = 10 * 60_000L;
    /** The most changes one message prepares: a library cannot fill the chat with cards from one statement. */
    static final int PREPARES = 4;
    /** The store's keys of a change waiting for its confirm, and of what became of it (kept ten minutes, for the chat to say). */
    private static final String WAITING = "change:", ENDED = "changed:";

    /** The closed set of changes the chat prepares. Deleting an account is not among them: the operator's page does that. */
    static final String SET = "set", CAP = "cap", SUSPEND = "suspend", LET_BACK = "let_back", VALUE = "value";
    static final List<String> ACTS = List.of(SET, CAP, SUSPEND, LET_BACK, VALUE);
    /** The closed set of reads. */
    static final List<String> READS = List.of("today", "accounts", "settings", "machines");

    /** What a change can come to. */
    static final String DONE = "done", CANCELLED = "cancelled", ELSEWHERE = "changed_elsewhere", REFUSED = "refused", UNKNOWN = "unknown", GONE = "gone", WAITS = "waiting";

    private static final SecureRandom RANDOM = new SecureRandom();

    /**
     * Whether an account runs the service from the chat of this library: it runs the service and is open, it keeps the library, which is in
     * service, and nobody else is let into it. A library others are let into is not a place to run the service from: what they write there
     * is read by its chat too.
     */
    static boolean runs(AccountStore store, AccountStore.Account a, AccountStore.Library lib) throws IOException {
        return a != null && a.admin() && a.active() && lib != null && lib.active() && lib.owner().equals(a.id()) && !store.isGuest(a.id()) && !store.isGuestLibrary(lib.id())
                && store.members(lib.id()).isEmpty();
    }

    /** Whether a request is a post to the chat: the person's own message, or their /service. */
    static boolean chatPost(String method, String path) { return "POST".equals(method) && CHAT.equals(path); }

    // ---- the library's call ----

    /** What the library is answered: a status and a body. */
    record Answer(int status, ObjectNode body) {
        static Answer of(ObjectNode body) { return new Answer(200, body); }
        static Answer said(String text) { return of(Statement.M.createObjectNode().put("said", text)); }
        static Answer refused(String text) { return of(Statement.M.createObjectNode().put("refused", text)); }
        /** A refusal that names people of the service: their names are strangers' words, and the library is told so. */
        static Answer refused(Refusal r) { Answer a = refused(r.getMessage()); if (r.names) a.body().put("names", true); return a; }
        static Answer forbidden(String text) { return new Answer(403, AccountService.error("forbidden", text)); }
    }

    /** A change that cannot be prepared, with the sentence the person is told. */
    static final class Refusal extends Exception {
        private static final long serialVersionUID = 1L;
        /** Whether the sentence lists accounts the person did not name. */
        final boolean names;
        Refusal(String said) { this(said, false); }
        Refusal(String said, boolean names) { super(said, null, false, false); this.names = names; }
    }

    /** What the library is told when its request may not run the service. */
    static String notHere() { return t("Only whoever runs this service runs it from the chat, in their own words, in a library they keep with nobody else let in."); }

    /** The library's call, under a statement the service checked ({@code c}) whose hash is {@code statementHash}. */
    static Answer answer(AccountService svc, Statement.Claims c, JsonNode args, String statementHash) throws IOException {
        AccountStore store = svc.store;
        String op = args.path("op").asText("");
        AccountStore.Account a = store.account(c.sub());
        if (op.equals("state")) return state(store, c, a, args.path("id").asText(""));   // what became of the person's own change: any request of theirs in a browser
        AccountStore.Library lib = store.library(c.aud());
        if (!c.adm() || !runs(store, a, lib)) return Answer.forbidden(notHere());
        try {
            return switch (op) {
                case "today" -> Answer.said(today(svc));
                case "accounts" -> Answer.said(accounts(svc, args.path("find").asText("").strip()));
                case "settings" -> Answer.said(settings(svc));
                case "machines" -> Answer.said(machines(store));
                case "prepare" -> prepare(svc, a, lib, args, statementHash);
                default -> Answer.refused(t("The chat reads the service's day, its accounts, its settings and its machines, and prepares a change for you to confirm."));
            };
        } catch (Refusal r) { return Answer.refused(r); }
    }

    /** What became of a change prepared for this account: waiting, done, cancelled, changed elsewhere, refused, or gone. */
    private static Answer state(AccountStore store, Statement.Claims c, AccountStore.Account a, String id) throws IOException {
        if (!Statement.SESSION.equals(c.via()) || a == null || !id.matches("chg_[A-Za-z0-9_-]{8,40}")) return Answer.forbidden(notHere());
        JsonNode ended = json(store.pendingPeek(ENDED + id));
        if (ended != null && a.id().equals(ended.path("account").asText())) return Answer.of(Statement.M.createObjectNode().put("state", ended.path("state").asText()).put("said", ended.path("said").asText("")));
        JsonNode waiting = json(store.pendingPeek(WAITING + id));
        if (waiting != null && a.id().equals(waiting.path("account").asText()) && System.currentTimeMillis() - waiting.path("made").asLong() <= LIFE_MS) return Answer.of(Statement.M.createObjectNode().put("state", WAITS));
        return Answer.of(Statement.M.createObjectNode().put("state", GONE));
    }

    private static JsonNode json(String text) {
        if (text == null || text.isBlank()) return null;
        try { return Statement.M.readTree(text); } catch (IOException e) { return null; }
    }

    // ---- the reads ----

    /** Today and this month: what the service paid, what running work holds, the free calls, and what the spending plug-in tells. */
    static String today(AccountService svc) throws IOException {
        AccountStore store = svc.store;
        long now = System.currentTimeMillis(), day = AccountStore.dayStart(now);
        String month = AccountStore.month(now);
        List<String> lines = new ArrayList<>();
        lines.add(t("Today, since midnight UTC, the service paid {0} for the libraries' work; {1} more is held by work still running.", Caps.dollars(store.operatorSpentSince(day)), Caps.dollars(store.heldNow())));
        long monthStart = LocalDate.parse(month + "-01").atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli();   // the month as the store counts it, by UTC
        lines.add(t("This month it paid {0}.", Caps.dollars(store.operatorMonth(month))) + " " + Chrome.now().n(store.accountsWithUsesSince(monthStart), "One account used it.", "{0} accounts used it."));
        AccountStore.Guest g = store.guest();
        if (g != null || FreeCalls.on()) {
            if (!FreeCalls.on()) lines.add(t("Free calls are off."));
            else {
                long spent = g == null ? 0 : store.daySpent(g.account(), day), cap = g == null ? Caps.GUEST.get(Caps.DAY_DOLLARS) : Caps.dayCap(store, g.account());
                int calls = g == null ? 0 : store.uses(g.account(), day).size();
                lines.add(t("Free calls today: {0}, which spent {1} of the {2} they may spend in a day.", calls, Caps.dollars(spent), cap < 0 ? t("no cap") : Caps.dollars(cap)));
            }
        }
        PluginSpending p = plugin(svc);
        if (p != null) {
            try {
                PluginSpending.Values v = p.values();
                if (v != null && !v.today().isEmpty()) {
                    lines.add(t("The spending plug-in says:"));
                    for (String[] f : v.today()) lines.add("- " + t("{0}: {1}", f[0], f[1]));
                }
            } catch (IOException e) { lines.add(t("The spending plug-in did not answer just now.")); }
        }
        return String.join("\n", lines);
    }

    /** The accounts whose name or mail address holds {@code find} (every account, up to twenty, without it): each one's state, month and own caps. */
    static String accounts(AccountService svc, String find) throws IOException {
        AccountStore store = svc.store;
        String f = find.toLowerCase(Locale.ROOT);
        List<AccountStore.Account> all = new ArrayList<>();
        for (AccountStore.Account a : store.accounts()) if (f.isEmpty() || a.name().toLowerCase(Locale.ROOT).contains(f) || a.mail().toLowerCase(Locale.ROOT).contains(f) || a.id().equals(find)) all.add(a);
        if (all.isEmpty()) return t("No account's name or mail address holds {0}.", find);
        List<String> lines = new ArrayList<>();
        int most = 20;
        for (AccountStore.Account a : all.subList(0, Math.min(most, all.size()))) lines.add("- " + accountLine(store, a));
        if (all.size() > most) lines.add(t("{0} more; ask by a name or a mail address.", all.size() - most));
        return String.join("\n", lines);
    }

    /**
     * One account as the chat says it: its name, its state, this month against its caps, and its own caps. Its mail address finds it and is
     * not said: what the chat reads goes to the model's provider and stays in the conversation, also when the account is gone.
     * accounts list, at the command line, shows it.
     */
    static String accountLine(AccountStore store, AccountStore.Account a) throws IOException {
        String month = AccountStore.month(System.currentTimeMillis());
        long dollars = 0, searches = 0, fetches = 0;
        for (AccountStore.MonthTotal x : store.month(a.id(), month)) {
            if (x.payer().equals("operator")) dollars += x.micros();
            if (x.kind().equals("search") && x.payer().equals("operator")) searches += x.quantity();
            if (x.kind().equals("fetch")) fetches += x.quantity();
        }
        boolean caps = Uses.builtIn();
        Map<String, Long> cap = Caps.of(store, a.id());
        String d = of(Caps.dollars(dollars), caps ? cap.get(Caps.MONTH_DOLLARS) : -1, Caps.MONTH_DOLLARS), s = of(String.valueOf(searches), caps ? cap.get(Caps.SEARCHES) : -1, Caps.SEARCHES),
                p = of(String.valueOf(fetches), caps ? cap.get(Caps.FETCHES) : -1, Caps.FETCHES);
        List<String> own = new ArrayList<>();
        for (String name : Caps.DEFAULTS.keySet()) { Long v = store.cap(a.id(), name); if (v != null) own.add(t("{0}: {1}", AccountPages.capName(name), AccountPages.capSaid(name, v))); }
        StringBuilder b = new StringBuilder(a.name());
        b.append(": ").append(stateSaid(store, a.id(), a.state()));
        if (a.admin()) b.append(", ").append(t("runs the service"));
        if (store.isGuest(a.id())) b.append(", ").append(t("the callers with no account"));
        b.append(". ").append(t("This month: {0}; {1} searches; {2} pages fetched.", d, s, p));
        if (!own.isEmpty()) b.append(' ').append(t("Caps of its own: {0}.", String.join(", ", own)));
        return b.toString();
    }

    private static String of(String used, long cap, String name) { return cap < 0 ? used : t("{0} of {1}", used, AccountPages.capSaid(name, cap)); }

    /** The service's settings the operator's page changes, the service's caps, and the spending plug-in's values. */
    static String settings(AccountService svc) throws IOException {
        AccountStore store = svc.store;
        ServiceChoices.read(store);   // what every process goes by now
        List<String> lines = new ArrayList<>();
        lines.add(t("The service's settings:"));
        for (String key : ServiceChoices.ON_THE_PAGE) {
            Settings.Setting s = Settings.named(key);
            lines.add("- " + AccountPages.settingLabel(key) + " (" + s.shortName() + "): " + settingSaid(key, current(key)));
        }
        lines.add(t("The service's caps, for every account without its own:"));
        Map<String, Long> caps = Caps.of(store, null);
        for (String name : Caps.DEFAULTS.keySet()) lines.add("- " + AccountPages.capName(name) + " (" + name + "): " + AccountPages.capSaid(name, caps.get(name)) + (store.cap("*", name) == null ? " · " + t("the default") : ""));
        AccountStore.Guest g = store.guest();
        if (g != null) lines.add("- " + AccountPages.capName(Caps.DAY_DOLLARS) + " (" + Caps.DAY_DOLLARS + "): " + capShown(store, g.account(), Caps.DAY_DOLLARS, store.cap(g.account(), Caps.DAY_DOLLARS)));
        PluginSpending p = plugin(svc);
        if (p != null) {
            try {
                PluginSpending.Values v = p.values();
                if (v != null && !v.values().isEmpty()) {
                    lines.add(t("The spending plug-in's values:"));
                    for (PluginSpending.Value x : v.values()) lines.add("- " + x.what().strip().replaceAll("[.。]+$", "") + " (" + x.name() + "): " + valueSaid(x.type(), x.value()));
                }
            } catch (IOException e) { lines.add(t("The spending plug-in did not answer just now.")); }
        }
        return String.join("\n", lines);
    }

    /** The machines: each one's address, version, whether it answers, and the libraries awake on it. */
    static String machines(AccountStore store) throws IOException {
        List<AccountStore.NodeRow> all = store.nodes();
        if (all.isEmpty()) return t("No machine has written itself down yet.");
        long now = store.clock();
        Map<String, Integer> awake = new HashMap<>(), kept = new HashMap<>();
        for (AccountStore.Placement p : store.placements()) if (p.leaseUntil() > now && !p.node().isEmpty()) awake.merge(p.node(), 1, Integer::sum);
        for (AccountStore.Library l : store.libraries()) { if (!l.active()) continue; AccountStore.NodeRow h = Nodes.homeOf(store, all, l); if (h != null) kept.merge(h.id(), 1, Integer::sum); }
        List<String> lines = new ArrayList<>();
        for (AccountStore.NodeRow n : all) {
            boolean answers = now - n.seenAt() <= Node.LEASE_MS;
            lines.add("- " + n.id() + " (" + (n.address().isEmpty() ? t("no address") : n.address()) + ", " + n.version() + "): "
                    + (answers ? t("answers ({0})", OperatorPages.ago(now - n.seenAt())) : t("silent for {0}", RateLimits.in((now - n.seenAt()) / 1000)))
                    + "; " + t("{0} awake, {1} on its disk", awake.getOrDefault(n.id(), 0), kept.getOrDefault(n.id(), 0)));
        }
        return String.join("\n", lines);
    }

    // ---- preparing a change ----

    /** A change prepared: what it is, the value before and after as they are kept and as they are said, and for whom. */
    record Prepared(String id, String account, String library, String act, String key, String target, String before, String after, String what, String nowSaid, String afterSaid,
                    String note, String session, long made) {
        ObjectNode json() {
            ObjectNode o = Statement.M.createObjectNode();
            o.put("id", id).put("account", account).put("library", library).put("act", act).put("key", key).put("target", target).put("before", before).put("after", after)
             .put("what", what).put("now", nowSaid).put("after_said", afterSaid).put("note", note).put("session", session).put("made", made);
            return o;
        }
        static Prepared of(JsonNode j) {
            return new Prepared(j.path("id").asText(), j.path("account").asText(), j.path("library").asText(), j.path("act").asText(), j.path("key").asText(), j.path("target").asText(),
                    j.path("before").asText(), j.path("after").asText(), j.path("what").asText(), j.path("now").asText(), j.path("after_said").asText(), j.path("note").asText(""),
                    j.path("session").asText(""), j.path("made").asLong());
        }
        /** What the library shows on the card. */
        ObjectNode card() {
            ObjectNode o = Statement.M.createObjectNode();
            o.put("id", id).put("what", what).put("now", nowSaid).put("after", afterSaid).put("until", made + LIFE_MS);
            if (!note.isEmpty()) o.put("note", note);
            return o;
        }
    }

    /** The sentence a change the chat does not make is answered with: where the operator's page does it. */
    static String deleteElsewhere(AccountService svc) { return t("Deleting an account is not done from the chat. The operator's page does it: {0}", svc.address() + AccountPages.OPERATOR + "#accounts"); }

    private static Answer prepare(AccountService svc, AccountStore.Account a, AccountStore.Library lib, JsonNode args, String statementHash) throws IOException, Refusal {
        AccountStore store = svc.store;
        String act = args.path("act").asText("").strip().toLowerCase(Locale.ROOT).replace('-', '_');
        if (act.equals("delete") || act.equals("remove")) throw new Refusal(deleteElsewhere(svc));
        if (!ACTS.contains(act)) throw new Refusal(t("The chat changes the service's settings, its caps and one account's, suspends an account or lets it back, and changes the spending plug-in's values."));
        String name = args.path("name").asText("").strip(), value = args.path("value").isValueNode() ? args.path("value").asText("").strip() : "", account = args.path("account").asText("").strip();
        String session = args.path("session").asText("");
        if (!session.matches("[A-Za-z0-9_-]{1,80}")) session = "";   // only ever the way back to the conversation, as the library names it
        Prepared p = switch (act) {
            case SET -> setting(name, value);
            case CAP -> cap(store, name, value, account);
            case SUSPEND, LET_BACK -> suspension(store, a, act, account);
            default -> value(svc, a, name, value);
        };
        // one message prepares a few changes at most; the count is kept against the statement, which no other message has
        if (!store.oneMoreUse("prepare:" + statementHash, PREPARES, store.clock() + LIFE_MS)) throw new Refusal(t("One message prepares at most {0} changes.", PREPARES));
        String id = "chg_" + Base64.getUrlEncoder().withoutPadding().encodeToString(bytes(15));
        p = new Prepared(id, a.id(), lib.id(), p.act(), p.key(), p.target(), p.before(), p.after(), p.what(), p.nowSaid(), p.afterSaid(), p.note(), session, System.currentTimeMillis());
        store.pendingPut(WAITING + id, p.json().toString());
        return Answer.of((ObjectNode) Statement.M.createObjectNode().set("change", p.card()));
    }

    private static byte[] bytes(int n) { byte[] b = new byte[n]; RANDOM.nextBytes(b); return b; }

    /** A setting of the operator's page: checked as settings set checks it, against what every process goes by now. */
    private static Prepared setting(String name, String value) throws Refusal {
        Settings.Setting s = Settings.named(name);
        if (s == null || !ServiceChoices.ON_THE_PAGE.contains(s.key())) {
            List<String> names = new ArrayList<>();
            for (String k : ServiceChoices.ON_THE_PAGE) names.add(Settings.named(k).shortName());
            throw new Refusal(t("The chat changes these settings of the service: {0}.", String.join(", ", names)));
        }
        ServiceChoices.Change c = ServiceChoices.preview(s.key(), value.equalsIgnoreCase("default") ? "" : value);
        if (!c.said().isEmpty()) throw new Refusal(c.said());
        if (same(c.before(), c.after())) throw new Refusal(t("{0} is {1} already: nothing changes.", s.shortName(), settingSaid(s.key(), c.before())));
        return new Prepared("", "", "", SET, s.key(), "", c.before(), c.after(), AccountPages.settingLabel(s.key()) + " (" + s.shortName() + ")", settingSaid(s.key(), c.before()), settingSaid(s.key(), c.after()), "", "", 0);
    }

    /** A cap of the service, or of one account. */
    private static Prepared cap(AccountStore store, String name, String value, String account) throws IOException, Refusal {
        String n = name.toLowerCase(Locale.ROOT);
        boolean day = n.equals(Caps.DAY_DOLLARS);   // the free calls' dollars a day: the cap of the callers with no account alone
        if (!Caps.known(n) && !day) throw new Refusal(t("A cap is one of these: {0}.", String.join(", ", Caps.DEFAULTS.keySet()) + ", " + Caps.DAY_DOLLARS));
        AccountStore.Guest guest = day ? store.guest() : null;
        if (day && guest == null) throw new Refusal(t("Free calls have not been given yet, so they have no day's dollars to change."));
        AccountStore.Account who = day ? store.account(guest.account()) : account.isEmpty() || account.equals("*") ? null : find(store, account);
        String scope = who == null ? "*" : who.id();
        Long was = store.cap(scope, n), next;
        String v = value.strip();
        if (v.isEmpty() || v.equalsIgnoreCase("default")) next = null;
        else try { next = Caps.parse(n, v); } catch (NumberFormatException e) { throw new Refusal(t("A cap is a number, dollars as 5, 5.00 or 5,00, or off.")); }
        if (Objects.equals(was, next)) throw new Refusal(t("{0} is {1} already: nothing changes.", AccountPages.capName(n), capShown(store, scope, n, was)));
        String what = day ? AccountPages.capName(n) : who == null ? t("The service's cap: {0}", AccountPages.capName(n)) : t("{0}'s own cap: {1}", who.name(), AccountPages.capName(n));
        return new Prepared("", "", "", CAP, n, scope, was == null ? "" : was.toString(), next == null ? "" : next.toString(), what, capShown(store, scope, n, was), capShown(store, scope, n, next), "", "", 0);
    }

    /** An account suspended, or let back. */
    private static Prepared suspension(AccountStore store, AccountStore.Account me, String act, String account) throws IOException, Refusal {
        if (account.isEmpty()) throw new Refusal(t("Say which account: its name, or its mail address."));
        AccountStore.Account who = find(store, account);
        if (who.id().equals(me.id())) throw new Refusal(t("Your own account is not suspended from the chat: the command line does that."));
        boolean suspend = act.equals(SUSPEND);
        if (suspend && !who.active()) throw new Refusal(t("{0} is not active, so it was not suspended.", who.name()));
        if (!suspend && !who.state().equals("suspended")) throw new Refusal(t("{0} was not suspended.", who.name()));
        String after = suspend ? "suspended" : "active";
        String note = suspend ? t("{0} will be frozen at once: signed out everywhere, their keys refused, their running work stopped and kept, and the libraries they keep open for nobody. Nothing will be deleted, and letting them back will give everything back as it was.", who.name())
                : t("{0} will be let back: they will sign in again, their keys will work, their libraries will open, and they will resume their stopped work.", who.name());
        return new Prepared("", "", "", act, "", who.id(), who.state(), after, suspend ? t("Suspend {0}", who.name()) : t("Let {0} back", who.name()),
                stateSaid(store, who.id(), who.state()), stateSaid(store, who.id(), after), note, "", 0);
    }

    /** A value of the spending plug-in: what it would do, as the program itself says, nothing changed. */
    private static Prepared value(AccountService svc, AccountStore.Account me, String name, String value) throws Refusal {
        PluginSpending p = plugin(svc);
        if (p == null) throw new Refusal(t("This service has no spending plug-in, so it has no values of one."));
        PluginSpending.Values all;
        try { all = p.values(); } catch (IOException e) { throw new Refusal(t("The spending plug-in did not answer just now. Nothing was changed; ask again in a minute.")); }
        if (all == null) throw new Refusal(t("This service's spending plug-in has no values the chat can change."));
        PluginSpending.Value v = all.values().stream().filter(x -> x.name().equals(name)).findFirst().orElse(null);
        if (v == null) throw new Refusal(t("The spending plug-in has no value named {0}. Its values are: {1}.", name, String.join(", ", all.values().stream().map(PluginSpending.Value::name).toList())));
        PluginSpending.ValueChange c;
        try { c = p.changeValue(name, value, me.name(), false, null); } catch (IOException e) { throw new Refusal(t("The spending plug-in did not answer just now. Nothing was changed; ask again in a minute.")); }
        if (c.refused() != null) throw new Refusal(c.refused());
        if (same(c.before(), c.after())) throw new Refusal(t("{0} is {1} already: nothing changes.", name, valueSaid(v.type(), c.before())));
        return new Prepared("", "", "", VALUE, name, v.type(), c.before(), c.after(), v.what().strip().replaceAll("[.。]+$", "") + " (" + name + ")", valueSaid(v.type(), c.before()), valueSaid(v.type(), c.after()), "", "", 0);
    }

    /** The one account a person names by its id, the name it signs in with, its mail address, or a part of its name or mail found in one account alone. */
    static AccountStore.Account find(AccountStore store, String named) throws IOException, Refusal {
        String n = named.strip();
        AccountStore.Account a = store.account(n);
        if (a == null || a.state().equals("removed")) a = store.accountByLogin(n);
        if (a == null) a = store.accountByMail(n);
        if (a != null && !a.state().equals("removed")) return a;
        String f = n.toLowerCase(Locale.ROOT);
        List<AccountStore.Account> found = new ArrayList<>();
        for (AccountStore.Account x : store.accounts()) if (!f.isEmpty() && (x.name().toLowerCase(Locale.ROOT).contains(f) || x.mail().toLowerCase(Locale.ROOT).contains(f))) found.add(x);
        if (found.size() == 1) return found.get(0);
        if (found.isEmpty()) throw new Refusal(t("No account is named {0}, or has that mail address.", n));
        throw new Refusal(t("Several accounts match {0}: {1}. Say which, by the name it signs in with.", n, String.join(", ", found.stream().limit(10).map(AccountStore.Account::name).toList())), true);
    }

    // ---- words ----

    private static boolean same(String a, String b) { return (a == null ? "" : a.strip()).equalsIgnoreCase(b == null ? "" : b.strip()); }

    /** A setting's value as it is now (its default as ""). */
    static String current(String key) { String v = Config.get(key); return v == null ? "" : v.strip(); }

    /** A setting's value as the card says it: the value, or the default with what it is. */
    static String settingSaid(String key, String value) {
        if (value != null && !value.isBlank()) return ServiceChoices.shown(key, value);
        String standard = AccountPages.settingDefault(key);
        return standard.isEmpty() ? t("the default") : t("the default") + " (" + standard + ")";
    }

    /** A cap as the card says it: its value; unset, the service's (for an account) or the default (for the service). */
    static String capShown(AccountStore store, String scope, String name, Long value) throws IOException {
        if (value != null) return AccountPages.capSaid(name, value);
        if (name.equals(Caps.DAY_DOLLARS)) return t("the default") + " (" + AccountPages.capSaid(name, Caps.GUEST.get(Caps.DAY_DOLLARS)) + ")";
        if (scope.equals("*")) return t("the default") + " (" + AccountPages.capSaid(name, Caps.DEFAULTS.get(name)) + ")";
        return t("the service's: {0}", AccountPages.capSaid(name, Caps.of(store, null).get(name)));
    }

    /** An account's state in words. */
    static String stateSaid(AccountStore store, String account, String state) throws IOException {
        return switch (state) {
            case "active" -> t("active");
            case "suspended" -> t("suspended");
            case "deleting" -> t("to be removed on {0}", OperatorPages.day(store.removeAt(account)));
            default -> state;
        };
    }

    /** A value of the spending plug-in in words: dollars with their sign. */
    static String valueSaid(String type, String value) {
        if (value == null || value.isBlank()) return "—";
        return "dollars".equals(type) && value.matches("\\d+(\\.\\d+)?") ? "$" + value : value;
    }

    /** The service's spending plug-in, when it is a plug-in; null with the built-in caps. */
    static PluginSpending plugin(AccountService svc) { return svc.spending() instanceof PluginSpending p ? p : null; }

    // ---- the person's confirm, on the service's own form ----

    /**
     * {@link #CHANGE}: Confirm or Cancel on a card, posted by the person's browser. The session cookie says who; the store says what was
     * prepared for whom. A confirm is carried out only when: the change is this account's, waiting, and younger than {@link #LIFE_MS}; the
     * person still runs the service; the post is the page's own form, never a script's request; they showed it is them in the last five
     * minutes (else the proof page, which posts back here); it is taken once; and the value is still what the card showed. Then it is done
     * as the operator's page does it, written to the audit log with before, after, who, and that it came from the chat.
     */
    static void page(AccountService svc, HttpExchange x, AccountService.Who who, String method, Map<String, String> form) throws IOException {
        AccountStore store = svc.store;
        if (who == null || !who.browser()) { Pages.redirect(x, "/login"); return; }
        if (!method.equals("POST")) { Pages.redirect(x, "/"); return; }   // a link changes nothing
        x.getResponseHeaders().set("Cache-Control", "no-store");
        String id = form.getOrDefault("change", ""), op = form.getOrDefault("op", "");
        JsonNode j = id.matches("chg_[A-Za-z0-9_-]{8,40}") ? json(store.pendingPeek(WAITING + id)) : null;
        Prepared p = j == null ? null : Prepared.of(j);
        if (p == null || !p.account().equals(who.account().id())) { gone(svc, x, who); return; }   // another person's is as good as none: nothing says it is there
        if (!who.account().admin() || !who.account().active()) { Pages.send(x, 403, AccountPages.shell(svc, who, t("Not yours to open"), "<p class=\"err\">" + t("This page is for whoever runs this service.") + "</p>")); return; }
        if (op.equals("cancel")) {
            if (store.pendingTake(WAITING + id) != null) ended(store, p, CANCELLED, t("Cancelled: {0}. Nothing was changed.", p.what()));
            back(x, p);
            return;
        }
        if (!op.equals("confirm")) { gone(svc, x, who); return; }
        // the card's own button, pressed: a page that sends the browser on, never a script's request in the background
        String mode = x.getRequestHeaders().getFirst("Sec-Fetch-Mode"), dest = x.getRequestHeaders().getFirst("Sec-Fetch-Dest");
        if (mode != null && !mode.isBlank() && !mode.strip().equalsIgnoreCase("navigate") || dest != null && !dest.isBlank() && !dest.strip().equalsIgnoreCase("document")) {
            Pages.send(x, 403, AccountPages.shell(svc, who, t("Not carried out"), "<p class=\"err\">" + t("A change is confirmed with the card's own button, in the page itself.") + "</p>"));
            return;
        }
        if (System.currentTimeMillis() - p.made() > LIFE_MS) {
            if (store.pendingTake(WAITING + id) != null) ended(store, p, GONE, t("This change waited more than ten minutes, so it was not made. Nothing was changed; ask again."));
            back(x, p);
            return;
        }
        // the card was drawn by the library; the page that asks the proof is the service's own, and says the change as the service keeps it
        if (!AccountPages.provenOrAsked(svc, x, who, form, CHANGE, "<div class=\"svc-card\">" + ServiceTool.shows(p.card()) + "</div>")) return;   // sent: it posts back here with the password
        if (store.pendingTake(WAITING + id) == null) { gone(svc, x, who); return; }   // confirmed twice at once: the first took it
        Outcome o = carryOut(svc, who, x, p);
        ended(store, p, o.state(), o.said());
        back(x, p);
    }

    /** What a confirmed change came to. */
    record Outcome(String state, String said) { }

    private static Outcome carryOut(AccountService svc, AccountService.Who who, HttpExchange x, Prepared p) throws IOException {
        AccountStore store = svc.store;
        AccountActs.By by = AccountActs.By.of(who, x);
        ObjectNode chat = AccountActs.detail().put("chat", true);
        String done = t("Done: {0}. It was {1}; it is {2} now.", p.what(), p.nowSaid(), p.afterSaid());
        try {
            switch (p.act()) {
                case SET -> {
                    ServiceChoices.read(store);   // what every process goes by now, another's change included
                    String now = current(p.key());
                    if (!same(now, p.before())) return elsewhere(p, settingSaid(p.key(), now));
                    ServiceChoices.Change c = ServiceChoices.change(store, p.key(), p.after(), by, chat);
                    return c.done() ? new Outcome(DONE, done) : new Outcome(REFUSED, c.said() + " " + t("Nothing was changed."));
                }
                case CAP -> {
                    Long was = store.cap(p.target(), p.key());
                    if (!Objects.equals(was == null ? "" : was.toString(), p.before())) return elsewhere(p, capShown(store, p.target(), p.key(), was));
                    if (!p.target().equals("*") && store.account(p.target()) == null) return new Outcome(REFUSED, t("That account is no longer here. Nothing was changed."));
                    ObjectNode d = AccountActs.detail().put("name", p.key());
                    if (p.after().isEmpty()) { store.unsetCap(p.target(), p.key()); d.put("value", "default"); } else { store.setCap(p.target(), p.key(), Long.parseLong(p.after())); d.put("value", Long.parseLong(p.after())); }
                    if (p.before().isEmpty()) d.put("before", "default"); else d.put("before", Long.parseLong(p.before()));
                    AccountActs.audit(store, by, "cap_changed", p.target(), "", d.put("chat", true));
                    return new Outcome(DONE, done);
                }
                case SUSPEND, LET_BACK -> {
                    AccountStore.Account a = store.account(p.target());
                    if (a == null || a.state().equals("removed")) return new Outcome(REFUSED, t("That account is no longer here. Nothing was changed."));
                    if (!a.state().equals(p.before())) return elsewhere(p, stateSaid(store, a.id(), a.state()));
                    boolean ok = p.act().equals(SUSPEND) ? AccountActs.suspend(store, a, by, chat) : AccountActs.unsuspend(store, a, by, chat);
                    return ok ? new Outcome(DONE, done) : elsewhere(p, stateSaid(store, a.id(), store.account(a.id()).state()));
                }
                default -> {
                    PluginSpending plugin = plugin(svc);
                    if (plugin == null) return new Outcome(REFUSED, t("This service has no spending plug-in, so it has no values of one.") + " " + t("Nothing was changed."));
                    PluginSpending.ValueChange c;
                    try { c = plugin.changeValue(p.key(), p.after(), who.account().name(), true, p.before()); }
                    catch (IOException lost) {
                        // no answer is not a no: the plug-in may have made the change and its answer been lost. Its value now says whether it did
                        LOG.warn("The spending plug-in's answer to a confirmed change of {} did not come: {}", p.key(), lost.getMessage());
                        if (!p.after().equals(valueNow(plugin, p.key()))) return unknown();
                        c = new PluginSpending.ValueChange(p.key(), p.before(), p.after(), true, null);
                    }
                    if (c.refused() != null || !c.changed()) return new Outcome(REFUSED, (c.refused() == null ? "" : c.refused() + " ") + t("Nothing was changed."));
                    AccountActs.audit(store, by, "plugin_value_changed", "", "", AccountActs.detail().put("plugin_value", p.key()).put("before", c.before()).put("after", c.after()).put("chat", true));
                    return new Outcome(DONE, t("Done: {0}. It was {1}; it is {2} now.", p.what(), valueSaid(p.target(), c.before()), valueSaid(p.target(), c.after())));
                }
            }
        } catch (IOException | RuntimeException e) {
            LOG.warn("A change confirmed in the chat failed while it was being made ({} {}): {}", p.act(), p.key(), e.getMessage());
            return unknown();   // the store may have been written before it failed (the change, and then its entry in the audit log)
        }
    }

    /** A change that failed, or whose answer was lost, while it was being made: never said to have been left undone. */
    private static Outcome unknown() {
        return new Outcome(UNKNOWN, t("The answer was lost while this change was being made, so it is not known whether it was made. Look at how it is now before you ask again: /service settings, or /service accounts and a name."));
    }

    /** A value of the spending plug-in as it is now; null when it cannot be read. */
    private static String valueNow(PluginSpending plugin, String name) {
        try {
            PluginSpending.Values v = plugin.values();
            return v == null ? null : v.values().stream().filter(x -> x.name().equals(name)).map(PluginSpending.Value::value).findFirst().orElse(null);
        } catch (IOException e) { return null; }
    }

    private static Outcome elsewhere(Prepared p, String nowSaid) {
        return new Outcome(ELSEWHERE, t("{0} is {1} now, not {2} as the card showed: it was changed elsewhere since. Nothing was changed.", p.what(), nowSaid, p.nowSaid()));
    }

    /** What became of a change, kept ten minutes for the chat to say; the change itself was taken from the store already. */
    private static void ended(AccountStore store, Prepared p, String state, String said) throws IOException {
        store.pendingPut(ENDED + p.id(), Statement.M.createObjectNode().put("account", p.account()).put("state", state).put("said", said).toString());
    }

    /** Back to the conversation the card is in, where the chat says what became of it. */
    private static void back(HttpExchange x, Prepared p) throws IOException {
        Pages.redirect(x, CHAT + (p.session().isEmpty() ? "" : "?session=" + URLEncoder.encode(p.session(), StandardCharsets.UTF_8)) + "#svc-" + p.id());
    }

    /** A change that is not waiting, or not this person's: the same page either way. */
    private static void gone(AccountService svc, HttpExchange x, AccountService.Who who) throws IOException {
        Pages.send(x, 200, AccountPages.shell(svc, who, t("Nothing to confirm"), "<p>" + t("This change is not waiting: it was done or cancelled already, or it waited more than ten minutes. Nothing was changed now.") + "</p><p><a href=\"/\">" + esc(t("Back to the chat")) + "</a></p>"));
    }

    // ---- the operator's page ----

    /** The spending plug-in's values, under the service's settings on the operator's page: shown, and changed from the chat. Nothing when it has none. */
    static void pluginValues(StringBuilder b, AccountService svc) {
        PluginSpending p = plugin(svc);
        if (p == null) return;
        PluginSpending.Values v;
        try { v = p.values(); }
        catch (IOException e) { b.append("<h3>").append(t("The spending plug-in's values")).append("</h3><p class=\"k\">").append(t("The spending plug-in did not answer just now.")).append("</p>"); return; }
        if (v == null || v.values().isEmpty()) return;
        b.append("<h3>").append(t("The spending plug-in's values")).append("</h3><p class=\"k\">").append(t("The spending plug-in decides by these. Change one from the chat: /service value and its name and the new value.")).append("</p>");
        b.append("<table class=\"stack\"><tbody>\n");
        for (PluginSpending.Value x : v.values())
            b.append("<tr><td data-l=\"").append(esc(t("what"))).append("\">").append(esc(x.what())).append(" <code>").append(esc(x.name())).append("</code></td><td>").append(esc(valueSaid(x.type(), x.value()))).append("</td></tr>\n");
        b.append("</tbody></table>\n");
        if (!v.today().isEmpty()) {
            b.append("<p class=\"k\">");
            List<String> facts = new ArrayList<>();
            for (String[] f : v.today()) facts.add(esc(t("{0}: {1}", f[0], f[1])));
            b.append(String.join(" · ", facts)).append("</p>");
        }
    }
}
