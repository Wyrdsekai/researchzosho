package org.researchzosho.librarian;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.format.DateTimeParseException;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.researchzosho.librarian.Pages.esc;
import static org.researchzosho.librarian.Pages.t;

/**
 * The uses of a person's libraries, readable (2026-12-09). A person sees every use of a library they keep, whoever made it, and every use
 * charged to their own account in a library they do not keep: when it began and ended, its kind, who made it (they in a browser, a key of
 * theirs by its label, an app by its name, the service itself, a caller with no account, or one of the library's people by their name),
 * the job's number where there is one, what it came to (as {@code spent} says it) and how it ended. Never the words of a question, a
 * title or an address: the job's number is the handle, and the person opens their library to see what a job was. On the account page
 * under the recent activity, at {@link #ROUTE} for the account's own key or browser, and for an operator key at
 * {@code /v1/operator/accounts/{id}/uses}. Kept as long as the audit log is ({@code accounts_audit_days}).
 */
final class AccountUses {
    private AccountUses() { }

    /** Where the account's own key or browser reads them, beside its month ({@link AccountService#USAGE}). */
    static final String ROUTE = "/v1/account/uses";
    /** How many one answer holds unless asked, and the most; how many the account page shows at a time. */
    static final int PAGE = 50, PAGE_MOST = 200, ON_PAGE = 30;

    private static final Pattern CURSOR = Pattern.compile("(\\d+)\\.([A-Za-z0-9_-]+)");

    /** One page for a program: {@code since} (an ISO 8601 moment, or a day, from its start in UTC), {@code limit}, {@code cursor} (the last page's next_cursor). */
    static ObjectNode page(AccountStore store, AccountStore.Account viewer, Map<String, String> q) throws IOException { return page(store, viewer, q, false); }

    /**
     * The same, read for an operator key when {@code operator}: the account's person's list, but one of its libraries' people who runs the
     * service is named by neither id nor name, as an operator key sees no such account (the review of 2026-12-09, L2).
     */
    static ObjectNode page(AccountStore store, AccountStore.Account viewer, Map<String, String> q, boolean operator) throws IOException {
        int limit = PAGE;
        if (q.containsKey("limit")) {
            try { limit = Integer.parseInt(q.get("limit").strip()); } catch (NumberFormatException e) { limit = 0; }
            if (limit < 1 || limit > PAGE_MOST) throw ProtocolError.invalidArgs("limit is a number from 1 to " + PAGE_MOST + ".");
        }
        long since = since(q.getOrDefault("since", ""));
        long[] at = {Long.MAX_VALUE};
        String[] id = {""};
        cursor(q.getOrDefault("cursor", ""), at, id);
        List<AccountStore.SeenUse> rows = store.usesSeen(viewer.id(), since, at[0], id[0], limit);
        ObjectNode o = Statement.M.createObjectNode();
        ArrayNode all = o.putArray("uses");
        for (AccountStore.SeenUse s : rows) all.add(json(store, viewer, s, operator));
        if (rows.size() == limit) o.put("next_cursor", next(rows.get(rows.size() - 1).use()));
        else o.putNull("next_cursor");
        return o;
    }

    /** {@code since} as a moment in milliseconds: "" for the beginning; an ISO 8601 moment; or a day, from its start in UTC. */
    static long since(String s) {
        String v = s == null ? "" : s.strip();
        if (v.isEmpty()) return 0;
        try { return v.length() == 10 ? LocalDate.parse(v).atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli() : Instant.parse(v).toEpochMilli(); }
        catch (DateTimeParseException e) { throw ProtocolError.invalidArgs("since is a moment, 2026-12-01T09:00:00Z, or a day, 2026-12-01."); }
    }

    /** A cursor read into the place it stands for; nothing for "". */
    private static void cursor(String cursor, long[] at, String[] id) {
        String c = cursor == null ? "" : cursor.strip();
        if (c.isEmpty()) return;
        Matcher m = CURSOR.matcher(c);
        if (!m.matches()) throw ProtocolError.invalidArgs("That cursor is not one this service gave.");
        try { at[0] = Long.parseLong(m.group(1)); } catch (NumberFormatException e) { throw ProtocolError.invalidArgs("That cursor is not one this service gave."); }
        id[0] = m.group(2);
    }

    private static String next(AccountStore.Use last) { return last.openedAt() + "." + last.id(); }

    /** Who made a use, as the person who reads it is told: how, the key's, app's or account's id, and its label or name. */
    record By(String how, String id, String label) { }

    /** Who made {@code s.use()}, as {@code viewer} reads it. */
    static By by(AccountStore store, AccountStore.Account viewer, AccountStore.SeenUse s) throws IOException { return by(store, viewer, s, false); }

    /** The same; {@code operator}: read for an operator key, which sees no account that runs the service. */
    static By by(AccountStore store, AccountStore.Account viewer, AccountStore.SeenUse s, boolean operator) throws IOException {
        AccountStore.Use u = s.use();
        String via = s.by().via();
        if (via.equals(Statement.FREE) || store.isGuest(u.account())) return new By("no_account", "", "");
        if (via.equals(Statement.SERVICE)) return new By("service", "", "");
        if (!u.account().equals(viewer.id())) {   // one of the people of a library the viewer keeps, by their name as the account page names them
            AccountStore.Account a = store.account(u.account());
            if (operator && a != null && a.admin()) return new By("member", "", "");
            return new By("member", u.account(), a == null ? "" : a.name());
        }
        return switch (via) {
            case Statement.SESSION -> new By("browser", "", "");
            case Statement.KEY, Statement.KEY_READ -> new By("key", s.by().id(), s.by().label());
            case Statement.APP, Statement.APP_READ -> new By("app", s.by().id(), s.by().label());
            default -> new By("not_recorded", "", "");   // a use from before who made it was written down
        };
    }

    /** How a use ended, for a program: going while it is open, else as it was closed (done, failed, stopped, capped) or refused. */
    static String ended(AccountStore.Use u) { return u.open() ? "going" : u.state(); }

    /** One use as a program reads it: no words of a question, no title, no address. */
    static ObjectNode json(AccountStore store, AccountStore.Account viewer, AccountStore.SeenUse s, boolean operator) throws IOException {
        AccountStore.Use u = s.use();
        ObjectNode o = Statement.M.createObjectNode();
        o.put("id", u.id());
        AccountStore.Library l = store.library(u.library());
        o.putObject("library").put("id", u.library()).put("name", l == null ? "" : l.name());
        o.put("kind", u.kind()); o.put("what", kindSaid(u.kind()));
        o.put("began_at", Instant.ofEpochMilli(u.openedAt()).toString());
        if (u.closedAt() > 0) o.put("ended_at", Instant.ofEpochMilli(u.closedAt()).toString()); else o.putNull("ended_at");
        o.put("ended", ended(u));
        By b = by(store, viewer, s, operator);
        o.putObject("by").put("how", b.how()).put("id", b.id()).put("label", b.label());
        o.put("by_said", bySaid(b));
        o.put("job", u.job()); o.put("payer", u.payer());
        o.set("actual", PluginSpending.actualJson(store, u.id(), Uses.actual(store, u)));
        return o;
    }

    // ---- in words ----

    /** A use's kind as a person reads it, in the page's language. */
    static String kindSaid(String kind) {
        return switch (kind) {
            case SpendPurse.RESEARCH -> t("a research run");
            case SpendPurse.TRANSLATION -> t("a translation");
            case SpendPurse.PICTURE -> t("a picture");
            case SpendPurse.CHAT -> t("a chat turn");
            case SpendPurse.NIGHTLY -> t("the library's night");
            case CapsSpending.ADD -> t("a page added by its address");
            case CapsSpending.UPLOAD -> t("a document sent");
            case ServiceUses.REQUEST_KIND -> t("a page's own call");
            case SpendPurse.ANSWER -> t("a quick answer");
            case SpendPurse.VERIFY -> t("a draft check");
            default -> t("other work");
        };
    }

    /** Who made a use as a person reads it, in the page's language. */
    static String bySaid(By b) {
        return switch (b.how()) {
            case "browser" -> t("signed in, in a browser");
            case "key" -> b.label().isEmpty() ? t("a key") : t("the key {0}", b.label());
            case "app" -> b.label().isEmpty() ? t("an app that gave no name") : t("the app {0}", b.label());
            case "service" -> t("the service itself");
            case "no_account" -> t("a caller with no account");
            case "member" -> b.label().isEmpty() ? t("one of its people") : t("{0}, one of its people", b.label());
            default -> t("not recorded");
        };
    }

    /** How a use ended as a person reads it, in the page's language. */
    static String endedSaid(String ended) {
        return switch (ended) {
            case "going" -> t("going");
            case "done" -> t("done");
            case "failed" -> t("failed");
            case "capped" -> t("stopped at a cap");
            case "refused" -> t("refused");
            default -> t("stopped");
        };
    }

    // ---- the account page ----

    /**
     * The fold under the recent activity: the latest {@link #ON_PAGE} uses, before the place {@code before} (a cursor, "" for the newest),
     * when, what and in which library with the job's number, who, what it came to, how it ended; and the link to older ones.
     */
    static void fold(StringBuilder b, AccountStore store, AccountStore.Account me, String before) throws IOException {
        long[] at = {Long.MAX_VALUE};
        String[] id = {""};
        try { cursor(before, at, id); } catch (ProtocolError notOurs) { at[0] = Long.MAX_VALUE; id[0] = ""; }   // an address someone typed: the newest
        List<AccountStore.SeenUse> rows = store.usesSeen(me.id(), 0, at[0], id[0], ON_PAGE);
        boolean paged = at[0] != Long.MAX_VALUE;
        b.append("<details class=\"fold\" id=\"uses\"").append(paged ? " open" : "").append("><summary><h2>").append(t("Uses of your libraries")).append("</h2></summary><p class=\"k\">")
         .append(t("Each use of the libraries you keep, whoever made it, and your own uses of other libraries, the latest first. A job's number finds the job in its library.")).append("</p>");
        if (rows.isEmpty()) b.append("<p class=\"k\">").append(t("Nothing yet.")).append("</p>");
        else {
            b.append("<table class=\"stack\"><tbody>\n");
            for (AccountStore.SeenUse s : rows) {
                AccountStore.Use u = s.use();
                AccountStore.Library l = store.library(u.library());
                String title = l == null ? "" : l.title().isEmpty() ? l.name() : l.title();
                b.append("<tr><td>").append(esc(Chrome.now().dayTime(Instant.ofEpochMilli(u.openedAt()).toString()))).append("</td><td>").append(esc(kindSaid(u.kind())))
                 .append(title.isEmpty() ? "" : " · " + esc(title)).append(u.job().isEmpty() ? "" : " · " + esc(t("job {0}", u.job()))).append("</td><td>").append(esc(bySaid(by(store, me, s))))
                 .append("</td><td>").append(esc(Caps.dollars(u.open() ? store.useSpent(u.id()) : u.actualMicros()))).append("</td><td>").append(esc(endedSaid(ended(u)))).append("</td></tr>\n");
            }
            b.append("</tbody></table>\n");
            if (rows.size() == ON_PAGE) b.append("<p><a href=\"/account?uses_before=").append(URLEncoder.encode(next(rows.get(rows.size() - 1).use()), StandardCharsets.UTF_8)).append("#uses\">").append(t("Older uses")).append("</a></p>");
        }
        b.append("</details>");
    }
}
