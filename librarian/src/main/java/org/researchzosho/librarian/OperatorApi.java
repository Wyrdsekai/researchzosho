package org.researchzosho.librarian;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The account service's acts for a program of whoever runs it (2026-12-09): an account made with its library, read, listed; a key made for
 * it, listed, revoked; the account suspended, let back, removed at once or after its days of grace, kept; its library taken out as its
 * archive; its caps read and set; its month read; the uses its person sees read (AccountUses). Each is the act the command line or the operator's page does, through the same code:
 * this class reads the request, finds the account, and writes the answer. JSON in and out at {@code /v1/operator/…}, with an operator key
 * as the bearer ({@code researchzosho accounts operator-key new}).
 *
 * <p>An operator key uses no library at a library's own routes. It sees and acts on the accounts that do not run the service, never on
 * the callers with no account, and makes only such accounts; it makes keys only for libraries an account keeps, and takes out, whole, only
 * a library an account keeps. Its requests count against a limit of its own, {@code limit.operator}, by the key
 * and not by the address it calls from; a request with no good operator key counts against its address, as a key that is no good does
 * everywhere at the service. What it changes, and each archive it takes, is written to the audit log with its label; what it reads is not.
 */
final class OperatorApi {
    private OperatorApi() { }

    /** What an operator key begins with. No other token of the service begins so: a key's {@code rz_}, an app's {@code rzc_}, {@code rzo_}, {@code rzr_}. */
    static final String PREFIX = "rzop_";
    /** Where its routes are. */
    static final String ROOT = "/v1/operator/";
    /** The longest reference a program may give an account; and the longest name, which a reference stands for when no name is sent. */
    static final int REF_MOST = 200, NAME_MOST = 120;
    /** The most accounts one page of the list holds, and how many it holds unless asked. */
    static final int PAGE_MOST = 200, PAGE = 50;

    private static final Logger LOG = LoggerFactory.getLogger(OperatorApi.class);

    /** What a program is told when its account could not be made; what failed is in the service's log, never in the answer. */
    static final String NOT_MADE = "The account could not be made just now, and nothing of it was kept. Ask again in a moment.";

    /** What a library's route, and the service's routes for an account, say to an operator key. */
    static final String OPENS_NO_LIBRARY = "An operator key opens no library. It makes and runs accounts at " + ROOT + "accounts; a program opens an account's library with a key made for that account.";

    static boolean own(String path) { return path.equals("/v1/operator") || path.startsWith(ROOT); }

    /**
     * A request at the routes: its operator key looked up, counted against the key's limit, and the act done. {@code says}: whether the
     * request carried anything that says who it is; one that carried nothing was counted against its address already.
     */
    static void handle(AccountService svc, HttpExchange x, String path, String method, boolean says) throws IOException {
        String bearer = bearer(x);
        AccountStore.OperatorKey key = bearer.startsWith(PREFIX) ? svc.store.resolveOperatorKey(bearer) : null;
        if (key == null) {
            x.getRequestBody().close();
            RateLimits.Refused over = says ? svc.limits.take(RateLimits.Limit.ADDRESS, RateLimits.ofAddress(x)) : null;
            if (over != null) { svc.tooMany(x, null, path, method, over); return; }
            AccountService.json(x, 403, AccountService.error("forbidden", bearer.isEmpty()
                    ? "Send an operator key: Authorization: Bearer " + PREFIX + "…. Whoever runs the service makes one with: researchzosho accounts operator-key new \"<what it is for>\""
                    : "That operator key does not match any this service made, or it was revoked."));
            return;
        }
        RateLimits.Refused over = svc.limits.take(RateLimits.Limit.OPERATOR, RateLimits.ofOperatorKey(key.id()));
        if (over != null) { x.getRequestBody().close(); svc.tooMany(x, null, path, method, over); return; }
        route(svc, x, path, method, AccountActs.By.operator(key, x));
    }

    private static String bearer(HttpExchange x) {
        String auth = x.getRequestHeaders().getFirst("Authorization");
        return auth != null && auth.regionMatches(true, 0, "Bearer ", 0, 7) ? auth.substring(7).strip() : "";
    }

    // ---- the routes ----

    private static void route(AccountService svc, HttpExchange x, String path, String method, AccountActs.By by) throws IOException {
        AccountStore store = svc.store;
        List<String> p = new ArrayList<>();
        for (String s : (path.length() > ROOT.length() ? path.substring(ROOT.length()) : "").split("/")) if (!s.isEmpty()) p.add(s);
        if (p.isEmpty() || !p.get(0).equals("accounts") || p.size() > 4) throw ProtocolError.notFound("route " + path);
        if (p.size() == 1) {
            if (method.equals("POST")) { make(svc, x, by); return; }
            takes(method, path, "GET", "POST");
            x.getRequestBody().close();
            list(store, x);
            return;
        }
        AccountStore.Account a = seen(store, p.get(1));
        if (p.size() == 2) { takes(method, path, "GET"); x.getRequestBody().close(); AccountService.json(x, 200, wrapped(store, a)); return; }
        String what = p.get(2);
        if (p.size() == 4 && !what.equals("keys")) throw ProtocolError.notFound("route " + path);
        switch (what) {
            case "keys" -> {
                if (p.size() == 4) { takes(method, path, "DELETE"); x.getRequestBody().close(); revokeKey(store, x, a, p.get(3), by); }
                else if (method.equals("POST")) makeKey(store, x, a, by);
                else { takes(method, path, "GET", "POST"); x.getRequestBody().close(); keys(store, x, a); }
            }
            case "suspend", "unsuspend", "keep" -> { takes(method, path, "POST"); x.getRequestBody().close(); state(store, x, a, what, by); }
            case "remove" -> { takes(method, path, "POST"); remove(store, x, a, by); }
            case "take" -> { takes(method, path, "POST"); take(store, x, a, by); }
            case "archive" -> { takes(method, path, "GET"); x.getRequestBody().close(); archive(svc, x, a, by); }
            case "caps" -> {
                if (method.equals("POST")) setCaps(store, x, a, by);
                else { takes(method, path, "GET", "POST"); x.getRequestBody().close(); AccountService.json(x, 200, caps(store, a)); }
            }
            case "usage" -> {
                takes(method, path, "GET");
                x.getRequestBody().close();
                Chrome.here(Chrome.choose(null, null, AccountService.query(x).get(Chrome.QUERY), Pages.cookie(x, Chrome.COOKIE), x.getRequestHeaders().getFirst("Accept-Language")));
                try { AccountService.json(x, 200, AccountPages.monthJson(store, a)); } finally { Chrome.clear(); }   // what the account's own usage call gives
            }
            case "uses" -> {   // the uses its person sees, as the account's own uses call gives them (2026-12-09)
                takes(method, path, "GET");
                x.getRequestBody().close();
                Map<String, String> q = AccountService.query(x);
                Chrome.here(Chrome.choose(null, null, q.get(Chrome.QUERY), Pages.cookie(x, Chrome.COOKIE), x.getRequestHeaders().getFirst("Accept-Language")));
                try { AccountService.json(x, 200, AccountUses.page(store, a, q, true)); } finally { Chrome.clear(); }   // no account that runs the service named
            }
            default -> throw ProtocolError.notFound("route " + path);
        }
    }

    private static void takes(String method, String path, String... methods) {
        for (String m : methods) if (m.equals(method)) return;
        throw ProtocolError.invalidArgs(path + " takes " + String.join(" or ", methods) + ", not " + method + ".");
    }

    /**
     * The account an id names, when an operator key may see it: one that does not run the service, is not the callers with no account and
     * is not removed. Any other is answered as if there were none.
     */
    static AccountStore.Account seen(AccountStore store, String id) throws IOException {
        AccountStore.Account a = store.account(id);
        if (a == null || a.state().equals("removed") || a.admin() || store.isGuest(a.id())) throw ProtocolError.notFound("No account has the id " + id + ".");
        return a;
    }

    // ---- accounts ----

    /** An account made with a library of its own, as {@code accounts add} makes one; with a ref that exists, that account as it is, and nothing made. */
    private static void make(AccountService svc, HttpExchange x, AccountActs.By by) throws IOException {
        AccountStore store = svc.store;
        JsonNode b = body(x);
        String ref = text(b, "ref"), name = text(b, "name").replaceAll("\\s+", " "), mail = text(b, "mail");
        if (ref.length() > REF_MOST) throw ProtocolError.invalidArgs("A ref is at most " + REF_MOST + " characters; this one has " + ref.length() + ".");
        if (ref.chars().anyMatch(Character::isISOControl)) throw ProtocolError.invalidArgs("A ref is one line of text, with no control characters.");
        if (name.isEmpty() && ref.isEmpty()) throw ProtocolError.invalidArgs("Send the account's name, or a ref to stand for it.");
        if (name.isEmpty() && ref.replaceAll("\\s+", " ").length() > NAME_MOST) throw ProtocolError.invalidArgs("With no name the ref is the account's name, and a name is at most " + NAME_MOST + " characters. Send a name, or a shorter ref.");
        AccountStore.Account had = store.accountByRef(ref);
        if (had != null) { existed(x, store, had, ref); return; }   // asked again: the account made the first time, as it is now
        String n = name.isEmpty() ? ref.replaceAll("\\s+", " ") : name;
        AccountService.Made m;
        try { m = AccountService.newAccount(store, AccountService.root(), n, mail, false, by.actor(), true, ref); }
        catch (AccountStore.RefTaken another) {   // made a moment ago by another request with the same ref: that account, once it is whole
            had = store.accountByRef(ref);
            if (had == null) throw ProtocolError.unavailable("The account with the ref " + ref + " could not be read. Ask again in a moment.");
            existed(x, store, had, ref);
            return;
        } catch (IOException e) {   // this request's own account could not be made, and is taken away again: nothing of it is left
            boolean asked = n.length() > NAME_MOST || store.accountByLogin(n) != null || !mail.isEmpty() && store.accountByMail(mail) != null;   // the name or the mail is another account's: the caller's to change
            if (asked) throw ProtocolError.invalidArgs(e.getMessage());
            LOG.warn("An account could not be made for an operator key's request: {}", e.toString());   // what failed, with its paths, stays in the service's log
            throw ProtocolError.unavailable(NOT_MADE);
        }
        AccountActs.audit(store, by, "account_made", m.account().id(), m.library().id(), null);
        made(x, 201, store, m.account(), false);
    }

    /**
     * An account another request made with this ref: answered as it is, {@code existed: true}. One with no library yet that was made less
     * than {@link AccountService#MAKE_MS} ago is still being made by that request, and is answered 503: ask again in a moment. An older one
     * with no library keeps none for good (it was handed over), and is answered as it is.
     */
    private static void existed(HttpExchange x, AccountStore store, AccountStore.Account had, String ref) throws IOException {
        if (store.librariesOwnedBy(had.id()).isEmpty() && System.currentTimeMillis() - had.madeAt() < AccountService.MAKE_MS) {
            x.getResponseHeaders().set("Retry-After", "2");
            throw ProtocolError.unavailable("The account with the ref " + ref + " is being made by another request now. Ask again in a moment.");
        }
        made(x, 200, store, had, true);
    }

    private static void made(HttpExchange x, int status, AccountStore store, AccountStore.Account a, boolean existed) throws IOException {
        ObjectNode o = Statement.M.createObjectNode();
        o.set("account", account(store, a));
        o.put("existed", existed);
        AccountService.json(x, status, o);
    }

    private static ObjectNode wrapped(AccountStore store, AccountStore.Account a) throws IOException {
        ObjectNode o = Statement.M.createObjectNode();
        o.set("account", account(store, a));
        return o;
    }

    /** An account as a program reads it: its name, mail and ref, its state (and the day it is removed on), its libraries, when it was made. */
    static ObjectNode account(AccountStore store, AccountStore.Account a) throws IOException {
        ObjectNode o = Statement.M.createObjectNode();
        o.put("id", a.id()); o.put("name", a.name()); o.put("mail", a.mail()); o.put("ref", store.accountRef(a.id()));
        o.put("state", a.state());   // active, suspended, or deleting until remove_at
        if (a.state().equals("deleting")) o.put("remove_at", Instant.ofEpochMilli(store.removeAt(a.id())).toString());
        o.put("made_at", Instant.ofEpochMilli(a.madeAt()).toString());
        ArrayNode libs = o.putArray("libraries");
        for (AccountStore.Library l : store.librariesOf(a.id()))   // always with its encryption: encrypted, plain, pending (to be encrypted), or converting with how far it has come (stage 4b)
            ServiceEncryption.conversionJson(store, l, libs.addObject().put("id", l.id()).put("name", l.name()).put("title", l.title()).put("level", store.level(l, a.id())).put("encryption", Encryption.apiWord(store, l)));
        return o;
    }

    private static final Pattern CURSOR = Pattern.compile("(\\d+)\\.([A-Za-z0-9_-]+)");

    /** One account by its ref ({@code ?ref=}); else a page of them, in the order they were made, with the cursor of the next. */
    private static void list(AccountStore store, HttpExchange x) throws IOException {
        Map<String, String> q = AccountService.query(x);
        if (q.containsKey("ref")) {
            AccountStore.Account a = store.accountByRef(q.get("ref").strip());
            if (a == null || a.admin()) throw ProtocolError.notFound("No account has the ref " + q.get("ref").strip() + ".");
            AccountService.json(x, 200, wrapped(store, a));
            return;
        }
        int limit = PAGE;
        if (q.containsKey("limit")) {
            try { limit = Integer.parseInt(q.get("limit").strip()); } catch (NumberFormatException e) { limit = 0; }
            if (limit < 1 || limit > PAGE_MOST) throw ProtocolError.invalidArgs("limit is a number from 1 to " + PAGE_MOST + ".");
        }
        long after = -1; String afterId = "";
        String cursor = q.getOrDefault("cursor", "").strip();
        if (!cursor.isEmpty()) {
            Matcher m = CURSOR.matcher(cursor);
            if (!m.matches()) throw ProtocolError.invalidArgs("That cursor is not one this service gave.");
            try { after = Long.parseLong(m.group(1)); } catch (NumberFormatException e) { throw ProtocolError.invalidArgs("That cursor is not one this service gave."); }
            afterId = m.group(2);
        }
        List<AccountStore.Account> page = store.accountsAfter(after, afterId, limit);
        ObjectNode o = Statement.M.createObjectNode();
        ArrayNode all = o.putArray("accounts");
        for (AccountStore.Account a : page) all.add(account(store, a));
        if (page.size() == limit) { AccountStore.Account last = page.get(page.size() - 1); o.put("next_cursor", last.madeAt() + "." + last.id()); }
        else o.putNull("next_cursor");
        AccountService.json(x, 200, o);
    }

    /** Suspended, let back, or kept from its removal: the acts of {@code accounts suspend}, {@code unsuspend} and {@code keep}. */
    private static void state(AccountStore store, HttpExchange x, AccountStore.Account a, String what, AccountActs.By by) throws IOException {
        switch (what) {
            case "suspend" -> { if (!AccountActs.suspend(store, a, by)) throw ProtocolError.invalidArgs("The account of " + a.name() + " is not active, so it is not suspended now."); }
            case "unsuspend" -> { if (!AccountActs.unsuspend(store, a, by)) throw ProtocolError.invalidArgs("The account of " + a.name() + " is not suspended."); }
            default -> { if (!AccountActs.cancelDeletion(store, a, by)) throw ProtocolError.invalidArgs("The account of " + a.name() + " is not being deleted."); }
        }
        AccountService.json(x, 200, wrapped(store, store.account(a.id())));
    }

    /** Removed at once, or with {@code grace}: frozen now and removed after the days of grace; the act of {@code accounts remove [--grace]}. */
    /**
     * {@code POST /accounts/<id>/take} {"folder": "<the folder of a library this service set aside for the account, as the operator's page
     * shows it>"}: that library taken back in for the account (stage 4b). Over the web nothing else is taken: no other folder, and no key
     * file (a set-aside library opens with the service's own key); one sentence for every refusal, whatever is at the place named. Any other
     * folder, with a key file of its own, is taken in at the service's machine: researchzosho accounts take.
     */
    private static void take(AccountStore store, HttpExchange x, AccountStore.Account a, AccountActs.By by) throws IOException {
        JsonNode b = body(x);
        if (!b.path("key_file").asText("").isBlank()) throw ProtocolError.invalidArgs(AccountsCli.NO_KEY_FILE);
        if (!a.active()) throw ProtocolError.invalidArgs("That is not an active account of this service.");
        Path folder = AccountsCli.setAsideFor(store, b.path("folder").asText(""), a);
        if (folder == null) throw ProtocolError.invalidArgs(AccountsCli.NOT_SET_ASIDE);
        AccountsCli.TakenIn in;
        try { in = AccountsCli.takeIn(store, folder, a, by, AccountService.root(), null); }
        catch (IOException e) { throw ProtocolError.invalidArgs(AccountsCli.NOT_SET_ASIDE); }
        AccountStore.Library l = in.taken().library();
        ObjectNode o = Statement.M.createObjectNode();
        o.put("id", l.id()).put("title", l.title()).put("account", a.id()).put("encryption", Encryption.apiWord(store, l));
        AccountService.json(x, 200, o);
    }

    private static void remove(AccountStore store, HttpExchange x, AccountStore.Account a, AccountActs.By by) throws IOException {
        JsonNode b = body(x);
        int days = b.path("grace").asBoolean(false) ? AccountActs.deleteDays() : 0;
        long at;
        try { at = AccountActs.delete(store, a, days, by); }
        catch (IOException e) { throw ProtocolError.unavailable(e.getMessage()); }
        ObjectNode o = Statement.M.createObjectNode();
        o.put("id", a.id());
        o.put("removed", days == 0);
        if (days > 0) { o.put("remove_at", Instant.ofEpochMilli(at).toString()); o.set("account", account(store, store.account(a.id()))); }
        AccountService.json(x, 200, o);
    }

    // ---- keys ----

    /** An ordinary key of the account's for one of its libraries, as {@code accounts key} makes it: shown this once. */
    private static void makeKey(AccountStore store, HttpExchange x, AccountStore.Account a, AccountActs.By by) throws IOException {
        JsonNode b = body(x);
        String level = text(b, "level").toLowerCase(Locale.ROOT), library = text(b, "library"), label = text(b, "label");
        if (level.isEmpty()) level = Statement.READ;
        if (!level.equals(Statement.READ) && !level.equals(Statement.WRITE)) throw ProtocolError.invalidArgs("level is read or write.");
        // an operator key makes keys for the libraries an account keeps, never for one it is only let into (2026-12-09, the owner's ruling)
        AccountStore.Library l = library.isEmpty() ? store.librariesKeptBy(a.id()).stream().findFirst().orElse(null) : libraryNamed(store, library);
        if (l == null && library.isEmpty()) throw ProtocolError.forbidden(a.name() + " keeps no library, so an operator key makes no key for them.");
        if (l == null || !l.active() || !l.owner().equals(a.id())) throw ProtocolError.forbidden("An operator key makes keys only for a library the account keeps, and " + a.name() + " does not keep a library named " + library + ".");
        AccountStore.Minted m;
        try { m = store.mintKey(a.id(), l.id(), level, label); } catch (IOException e) { throw ProtocolError.invalidArgs(e.getMessage()); }
        AccountActs.audit(store, by, "key_made", a.id(), l.id(), AccountActs.detail().put("level", level));
        ObjectNode o = Statement.M.createObjectNode();
        o.put("secret", m.secret());
        o.set("key", key(m.key()));
        AccountService.json(x, 201, o);
    }

    private static AccountStore.Library libraryNamed(AccountStore store, String idOrName) throws IOException {
        AccountStore.Library l = store.library(idOrName);
        return l != null ? l : store.libraryByName(idOrName);
    }

    /** A key as a program reads it: never its secret. */
    static ObjectNode key(AccountStore.Key k) {
        ObjectNode o = Statement.M.createObjectNode();
        o.put("id", k.id()); o.put("label", k.label()); o.put("level", k.level()); o.put("library", k.library()); o.put("made_at", Instant.ofEpochMilli(k.madeAt()).toString());
        if (k.usedDay() == null || k.usedDay().isEmpty()) o.putNull("used_day"); else o.put("used_day", k.usedDay());
        return o;
    }

    private static void keys(AccountStore store, HttpExchange x, AccountStore.Account a) throws IOException {
        ObjectNode o = Statement.M.createObjectNode();
        ArrayNode all = o.putArray("keys");
        for (AccountStore.Key k : store.keys(a.id())) all.add(key(k));
        AccountService.json(x, 200, o);
    }

    /** A key of the account's revoked by its id, as the account page revokes one. */
    private static void revokeKey(AccountStore store, HttpExchange x, AccountStore.Account a, String id, AccountActs.By by) throws IOException {
        AccountStore.Key k = store.keys(a.id()).stream().filter(q -> q.id().equals(id)).findFirst().orElse(null);
        if (k == null || !store.revokeKey(a.id(), k.id())) throw ProtocolError.notFound(a.name() + " has no key with the id " + id + ".");
        AccountActs.audit(store, by, "key_revoked", a.id(), k.library(), null);
        ObjectNode o = Statement.M.createObjectNode();
        o.put("revoked", k.id());
        AccountService.json(x, 200, o);
    }

    // ---- the library taken out ----

    /**
     * The archive of a library the account keeps ({@code ?library=}, its id or name; else the first it keeps), the file its keeper takes home:
     * while the account is active, suspended or to be removed, as long as the library is in service.
     */
    private static void archive(AccountService svc, HttpExchange x, AccountStore.Account a, AccountActs.By by) throws IOException {
        AccountStore store = svc.store;
        String named = AccountService.query(x).getOrDefault("library", "").strip();
        AccountStore.Library l = named.isEmpty() ? store.librariesKeptBy(a.id()).stream().findFirst().orElse(null) : libraryNamed(store, named);
        if (l == null || !l.active() || !l.owner().equals(a.id())) throw ProtocolError.notFound(named.isEmpty() ? a.name() + " keeps no library in service." : a.name() + " keeps no library in service named " + named + ".");
        Chrome.here(Chrome.choose(null, null, AccountService.query(x).get(Chrome.QUERY), Pages.cookie(x, Chrome.COOKIE), x.getRequestHeaders().getFirst("Accept-Language")));
        try { svc.sendArchive(x, l, by); } finally { Chrome.clear(); }
    }

    // ---- caps ----

    /** The account's caps as they are written ("5.00", "200", "off"), and which are its own rather than the service's. */
    static ObjectNode caps(AccountStore store, AccountStore.Account a) throws IOException {
        ObjectNode o = Statement.M.createObjectNode();
        ObjectNode caps = o.putObject("caps");
        ArrayNode own = o.putArray("own");
        for (Map.Entry<String, Long> e : Caps.of(store, a.id()).entrySet()) {
            caps.put(e.getKey(), AccountPages.capWritten(e.getKey(), e.getValue()));
            if (store.cap(a.id(), e.getKey()) != null) own.add(e.getKey());
        }
        return o;
    }

    /** Caps set, each as {@code accounts caps "<name>" <cap> <value>|default} sets one: all read first, so one that is no value sets none. */
    private static void setCaps(AccountStore store, HttpExchange x, AccountStore.Account a, AccountActs.By by) throws IOException {
        JsonNode b = body(x);
        if (!b.isObject() || b.isEmpty()) throw ProtocolError.invalidArgs("Send the caps to set as an object, for example {\"month_dollars\": \"5.00\", \"searches\": \"off\", \"fetches\": \"default\"}.");
        Map<String, Long> set = new LinkedHashMap<>();   // null: back to the service's
        for (Map.Entry<String, JsonNode> f : b.properties()) {
            String name = f.getKey(), v = f.getValue().asText("").strip();
            if (name.equals(Caps.DAY_DOLLARS)) throw ProtocolError.invalidArgs("day_dollars is the free pool's cap: no person's account has one.");
            if (!Caps.known(name)) throw ProtocolError.invalidArgs(name + " is not a cap. The caps are " + String.join(", ", Caps.DEFAULTS.keySet()) + ".");
            if (v.equalsIgnoreCase("default")) { set.put(name, null); continue; }
            try { set.put(name, Caps.parse(name, v)); }
            catch (NumberFormatException e) { throw ProtocolError.invalidArgs(v + " is not a value for " + name + ": a number, dollars as 5.00, off for no cap, or default."); }
        }
        for (Map.Entry<String, Long> e : set.entrySet()) {
            if (e.getValue() == null) { store.unsetCap(a.id(), e.getKey()); AccountActs.audit(store, by, "cap_changed", a.id(), "", AccountActs.detail().put("name", e.getKey()).put("value", "default")); }
            else { store.setCap(a.id(), e.getKey(), e.getValue()); AccountActs.audit(store, by, "cap_changed", a.id(), "", AccountActs.detail().put("name", e.getKey()).put("value", e.getValue())); }
        }
        AccountService.json(x, 200, caps(store, a));
    }

    // ---- plumbing ----

    /** The request's JSON body; an empty body is an empty object. */
    private static JsonNode body(HttpExchange x) throws IOException {
        byte[] b = x.getRequestBody().readAllBytes();
        if (b.length == 0) return Statement.M.createObjectNode();
        JsonNode n;
        try { n = Statement.M.readTree(b); }
        catch (JsonProcessingException e) { throw ProtocolError.invalidArgs("The body is not JSON: " + e.getOriginalMessage()); }
        if (n == null || n.isMissingNode()) return Statement.M.createObjectNode();
        if (!n.isObject()) throw ProtocolError.invalidArgs("The body is a JSON object: {…}.");
        return n;
    }

    /** A field that is text, stripped; "" when it is not sent. A field sent as anything but text is refused, never read as not sent. */
    private static String text(JsonNode b, String field) {
        JsonNode v = b.path(field);
        if (v.isMissingNode() || v.isNull()) return "";
        if (!v.isTextual()) throw ProtocolError.invalidArgs(field + " is text, in quotes.");
        return v.asText().strip();
    }
}
