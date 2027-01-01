package org.researchzosho.librarian;

import org.researchzosho.tools.Outbound;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.researchzosho.Config;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The spending plug-in (0.8.0, stage 3, step 4): a service run for pay answers whether an account may start a use from somewhere of
 * its own, a URL its operator names ({@code accounts_spending}), and is told what each use came to. The protocol is
 * docs/public/SPENDING_PLUGIN.md; in short: two calls, {@code POST <url>/may-start} and {@code POST <url>/spent}, each body a JWT
 * signed ES256 with the service's key (the one its statements are signed with, published at {@code /.well-known/jwks.json}).
 * An answer to may-start that does not come within five seconds, or is not a 200 with a yes or a no, is a no. What was spent waits
 * in the store's outbox, in the order it was written, and is sent again until the plug-in answers 2xx; the next one waits for it.
 */
final class PluginSpending implements Spending {
    private static final Logger LOG = LoggerFactory.getLogger(PluginSpending.class);
    /** The setting that names the plug-in's address; unset, the built-in caps answer. */
    static final String SETTING = "RESEARCHZOSHO_ACCOUNTS_SPENDING";
    static final String MAY_START = "/may-start", SPENT = "/spent", ACCOUNT_DELETED = "/account-deleted";
    /** A spent the plug-in refuses this many times with a 4xx (it will never take it) is set aside for the operator, so the rest go on (BILL 12). */
    static final int PARK_AFTER = 5;
    /** What a use on the person's own key may cost the operator inside it when the plug-in sets no ceiling (BILL 13); "off" for none. */
    static final String OWN_CEILING = "RESEARCHZOSHO_ACCOUNTS_OWN_USE_CEILING";

    /** The ceiling of the operator's dollars in a use whose model the person's own key pays: the setting, $1 unless set, -1 when off. */
    static long ownCeilingMicros() {
        String v = Config.get(OWN_CEILING);
        if (v != null && v.strip().equalsIgnoreCase("off")) return -1;
        try { return v == null || v.isBlank() ? 1_000_000 : Math.round(Double.parseDouble(v.strip().replace(',', '.').replace("$", "")) * 1_000_000); } catch (NumberFormatException e) { return 1_000_000; }
    }
    /** How long the plug-in has to answer may-start. */
    static volatile long ANSWER_MS = 5_000;
    /** The first wait after a spent that was not taken; it doubles each time, up to {@link #BACKOFF_MOST_MS}. Tests shorten both. */
    static volatile long BACKOFF_MS = 5_000, BACKOFF_MOST_MS = 10 * 60_000L;
    /** How long a signed call is good for. */
    static final long VALID_S = 300;

    private final AccountStore store;
    private final String url, issuer;
    private final HttpClient http = Outbound.client(HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).connectTimeout(Duration.ofSeconds(5)).build());
    private volatile Sender sender;

    PluginSpending(AccountStore store, String url, String issuer) { this.store = store; this.url = url; this.issuer = issuer; }

    /** The plug-in's address, without a slash at its end; null when the setting names none. */
    static String url() { return address(Config.get(SETTING)); }

    /**
     * The plug-in's address for a process that closes uses or tells an account's removal: its own setting, else the one the service shares
     * through the store ({@link ServiceSettings#NAMED}), as {@link UseNotices#url(AccountStore)} takes its own (2026-12-10). The command
     * line's {@code accounts remove} closes the open uses of an account it removes in a process of its own, which reads no shared settings.
     */
    static String url(AccountStore store) throws IOException {
        String own = url(), set = Config.explicit(SETTING);
        return own != null || store == null || set != null && !set.isBlank() ? own : address(store.serviceSettings().get(SETTING));   // its own "off" holds
    }

    private static String address(String v) { return v == null || v.isBlank() || v.strip().equalsIgnoreCase("off") ? null : v.strip().replaceAll("/+$", ""); }

    /** A call to the plug-in with its whole answer, the connection included, within {@code ms} ({@link OutboxSender#within}). */
    private HttpResponse<String> within(HttpRequest req, long ms) throws IOException, InterruptedException { return OutboxSender.within(http, req, ms); }

    /** How many times the plug-in refused an entry, as its last word on it carries the count. */
    static int refusals(String last) {
        Matcher m = Pattern.compile("; refused (\\d+)").matcher(last == null ? "" : last);
        return m.find() ? Integer.parseInt(m.group(1)) : 0;
    }

    /** The claims every call carries: who signs, for whom, when, how long, and its own id. */
    private ObjectNode claims(String kind, String jti) { return OutboxSender.claims(issuer, url, kind, jti); }

    ObjectNode useJson(Spending.Use u) throws IOException {
        ObjectNode o = Statement.M.createObjectNode();
        AccountStore.Account a = store.account(u.account());
        o.put("id", u.id()); o.put("account", u.account()); o.put("account_name", a == null ? "" : a.name()); o.put("library", u.library()); o.put("kind", u.kind()); o.put("entry", u.entry()); o.put("payer", u.payer());
        o.put("estimate_dollars", u.estimateMicros() / 1_000_000.0); o.put("estimate_minutes", u.estimateMinutes()); o.put("job", u.job());
        String ref = a == null ? "" : store.accountRef(a.id());
        if (!ref.isEmpty()) o.put("account_ref", ref);   // the reference the program that made the account gave it (OperatorApi), only when it has one
        return o;
    }

    private static void totals(ArrayNode into, Iterable<AccountStore.MonthTotal> ts) {
        for (AccountStore.MonthTotal t : ts) into.addObject().put("kind", t.kind()).put("payer", t.payer()).put("quantity", t.quantity()).put("tokens", t.tokens()).put("bytes", t.bytes())
                .put("dollars", t.micros() / 1_000_000.0).put("estimated", t.estimated());
    }

    @Override public Answer mayStart(Use use) throws IOException { return mayStart(use, null); }

    /** The same; for a caller with no account the claims carry its address as the service counts it ({@code address}), which nothing writes down. */
    @Override public Answer mayStart(Use use, FreeCalls.Asked free) throws IOException {
        ObjectNode c = claims("may_start", use.id());
        c.set("use", useJson(use));
        if (free != null) c.put("address", free.address());
        c.put("lang", Chrome.now().code);
        c.put("month", AccountStore.month(System.currentTimeMillis()));
        totals(c.putArray("month_totals"), store.month(use.account(), AccountStore.month(System.currentTimeMillis())));
        AccountStore.Signing s = store.signing();
        String token = Statement.signJson(s.key(), s.kid(), c, Statement.SPEND_TYP);
        HttpResponse<String> r;
        try {
            r = within(HttpRequest.newBuilder(URI.create(url + MAY_START)).timeout(Duration.ofMillis(ANSWER_MS)).header("Content-Type", "application/jwt")
                    .POST(HttpRequest.BodyPublishers.ofString(token, StandardCharsets.US_ASCII)).build(), ANSWER_MS);
        } catch (IOException e) {
            LOG.warn("The spending plug-in did not answer whether {} may start a {} ({}); it is not started.", use.account(), use.kind(), e.toString());
            return Answer.no(ServiceUses.couldNotAsk());
        } catch (InterruptedException e) { Thread.currentThread().interrupt(); return Answer.no(ServiceUses.couldNotAsk()); }
        JsonNode a;
        try { a = r.statusCode() == 200 ? Statement.M.readTree(r.body()) : null; } catch (IOException notJson) { a = null; }
        if (a == null || !a.path("yes").isBoolean()) {
            LOG.warn("The spending plug-in answered {} to whether {} may start a {}, which is not an answer; it is not started.", r.statusCode(), use.account(), use.kind());
            return Answer.no(ServiceUses.couldNotAsk());
        }
        String said = a.path("said").asText("").strip();
        if (!a.path("yes").asBoolean()) return Answer.no(said.isEmpty() ? Pages.t("Whoever runs this service does not let this start now.") : said);
        double dollars = a.path("ceiling_dollars").asDouble(-1);
        long minutes = a.path("ceiling_minutes").asLong(-1);
        long ceiling = dollars < 0 ? -1 : Math.round(dollars * 1_000_000);
        // on the person's own key, what the operator still pays inside the use (searches without their key, helpers) keeps a ceiling (BILL 13)
        if (ceiling < 0 && "own".equals(use.payer())) ceiling = ownCeilingMicros();
        return new Answer(true, said, ceiling, minutes < 0 ? -1 : minutes);
    }

    /** What the use came to, written at the end of the outbox; the sender takes it on from there. */
    @Override public void spent(Use use, Actual actual) throws IOException { told(use.id(), use, actual); }

    /**
     * What the use came to, told again with its whole when more was counted under it after it ended: a {@code spent} of its own, whose
     * {@code jti} is the use's id and the dollars it came to now, so each change is told once and replaces the one before.
     */
    @Override public void spentAgain(Use use, Actual actual) throws IOException { told(use.id() + "~" + actual.micros(), use, actual); }

    private void told(String jti, Use use, Actual actual) throws IOException {
        ObjectNode o = Statement.M.createObjectNode();
        o.set("use", useJson(use));
        o.set("actual", actualJson(store, use.id(), actual));
        if (!actual.ended().isEmpty()) ended(o, actual);   // how and when it ended (2026-12-09)
        store.outboxAdd(jti, Statement.M.writeValueAsString(o));
        Sender s = sender;
        if (s != null) s.wake();
    }

    /** What a use came to, as {@code spent}, the use notice and the uses read back all say it: dollars, the counts, and the totals by kind and payer. */
    static ObjectNode actualJson(AccountStore store, String useId, Actual actual) throws IOException {
        ObjectNode ac = Statement.M.createObjectNode();
        ac.put("dollars", actual.micros() / 1_000_000.0); ac.put("model_tokens", actual.modelTokens()); ac.put("searches", actual.searches()); ac.put("fetches", actual.fetches()); ac.put("estimated", actual.estimated());
        totals(ac.putArray("totals"), store.useTotals(useId));
        return ac;
    }

    /** How a use ended and when it began and ended, as {@code spent} and the use notice carry them: {@code ended}, {@code began_at}, {@code ended_at} (ISO 8601). */
    static void ended(ObjectNode into, Actual actual) {
        into.put("ended", actual.ended());
        into.put("began_at", Instant.ofEpochMilli(actual.beganAt()).toString());
        into.put("ended_at", Instant.ofEpochMilli(actual.endedAt()).toString());
    }

    // ---- the plug-in's own values (0.8.12, SPENDING_PLUGIN.md, "The plug-in's own values") ----

    static final String VALUES = "/values", CHANGE_VALUE = "/change-value";
    /** The longest value a plug-in may hand over, in characters: a longer one is left out, never cut, since a change is made only while the value is still the one shown. */
    static final int VALUE_MOST = 4_000;
    /** The kinds of value a plug-in may say; anything else is shown as text. */
    static final Set<String> TYPES = Set.of("dollars", "number", "choice", "text");

    /** One of the plug-in's values, as it said it: its name, what it is in the person's language, the value now, its kind, its choices. */
    record Value(String name, String what, String value, String type, List<String> choices) { }

    /** The plug-in's values and its facts of today ({what, value} each). */
    record Values(List<Value> values, List<String[]> today) { }

    /** What a change of one value would do, or did: the value before and after, whether it was made, or the plug-in's refusal (null when none). */
    record ValueChange(String name, String before, String after, boolean changed, String refused) { }

    /**
     * The plug-in's values, in the language of this thread ({@link Chrome}); null when the plug-in has none (it answered 404 or 405). An
     * exception when it did not answer as the protocol says, within the five seconds a may-start has.
     */
    Values values() throws IOException {
        ObjectNode c = claims("values", "val_" + UUID.randomUUID());
        c.put("lang", Chrome.now().code);
        HttpResponse<String> r = post(VALUES, c);
        if (r.statusCode() == 404 || r.statusCode() == 405) return null;
        JsonNode a;
        try { a = r.statusCode() == 200 ? Statement.M.readTree(r.body()) : null; } catch (IOException notJson) { a = null; }
        if (a == null || !a.path("values").isArray()) throw new IOException("The spending plug-in answered " + r.statusCode() + " to values, which is not its values.");
        List<Value> values = new ArrayList<>();
        for (JsonNode v : a.path("values")) {
            String name = v.path("name").asText("");
            if (!name.matches("[A-Za-z0-9_]{1,64}") || !v.path("value").isValueNode() || v.path("value").asText("").length() > VALUE_MOST) continue;   // a value with no good name, none, or too long a one is left out, not guessed at
            String type = TYPES.contains(v.path("type").asText("")) ? v.path("type").asText() : "text";
            List<String> choices = new ArrayList<>();
            for (JsonNode ch : v.path("choices")) if (ch.isValueNode()) choices.add(cut(ch.asText(""), 64));
            values.add(new Value(name, cut(v.path("what").asText(""), 300), v.path("value").asText(""), type, List.copyOf(choices)));
        }
        List<String[]> today = new ArrayList<>();
        for (JsonNode f : a.path("today")) {
            if (today.size() >= 20) break;
            if (f.path("what").isValueNode() && f.path("value").isValueNode()) today.add(new String[]{cut(f.path("what").asText(""), 200), cut(f.path("value").asText(""), 100)});
        }
        return new Values(List.copyOf(values), List.copyOf(today));
    }

    /**
     * A change of one of the plug-in's values: without {@code confirm}, what it would do and nothing changed; with it, made only while the
     * value is still {@code before}. {@code who}: the sign-in name of the account that asks. An exception when the plug-in did not answer
     * as the protocol says: with {@code confirm} it is then not known whether it made the change.
     */
    ValueChange changeValue(String name, String value, String who, boolean confirm, String before) throws IOException {
        ObjectNode c = claims("change_value", "chv_" + UUID.randomUUID());
        c.put("lang", Chrome.now().code);
        c.put("name", name); c.put("value", value == null ? "" : value); c.put("who", who == null ? "" : who); c.put("confirm", confirm);
        if (confirm) c.put("before", before == null ? "" : before);
        HttpResponse<String> r = post(CHANGE_VALUE, c);
        JsonNode a;
        try { a = Statement.M.readTree(r.body()); } catch (IOException notJson) { a = null; }
        if (a != null && a.path("refused").isTextual() && (r.statusCode() == 200 || r.statusCode() == 400)) return new ValueChange(name, "", "", false, cut(a.path("refused").asText(), 400));
        if (r.statusCode() != 200 || a == null || !a.path("changed").isBoolean() || !a.path("before").isValueNode() || !a.path("after").isValueNode()
                || a.path("before").asText("").length() > VALUE_MOST || a.path("after").asText("").length() > VALUE_MOST)
            throw new IOException("The spending plug-in answered " + r.statusCode() + " to change-value, which is not an answer.");
        boolean changed = a.path("changed").asBoolean();
        if (changed && !confirm) throw new IOException("The spending plug-in said it changed a value it was only asked about.");
        return new ValueChange(name, a.path("before").asText(""), a.path("after").asText(""), changed, null);
    }

    /** A signed call to the plug-in, with its whole answer within the time a may-start has. */
    private HttpResponse<String> post(String path, ObjectNode claims) throws IOException {
        AccountStore.Signing s = store.signing();
        String token = Statement.signJson(s.key(), s.kid(), claims, Statement.SPEND_TYP);
        try {
            return within(HttpRequest.newBuilder(URI.create(url + path)).timeout(Duration.ofMillis(ANSWER_MS)).header("Content-Type", "application/jwt")
                    .POST(HttpRequest.BodyPublishers.ofString(token, StandardCharsets.US_ASCII)).build(), ANSWER_MS);
        } catch (InterruptedException e) { Thread.currentThread().interrupt(); throw new IOException("interrupted"); }
    }

    private static String cut(String s, int most) { return s == null ? "" : s.length() <= most ? s : s.substring(0, most); }

    /** The sender of the spending plug-in's line of the outbox, on a thread of its own, started with the service; one process of the service sends at a time. */
    Sender sender(String holder) { Sender s = new Sender(holder); sender = s; s.start(); return s; }

    /** The spending plug-in's line: each use's {@code spent}, and an account's removal ({@code account_deleted}), at the plug-in's address. */
    final class Sender extends OutboxSender {
        Sender(String holder) { super(PluginSpending.this.store, holder, "", "outbox", PluginSpending.this.url, Statement.SPEND_TYP, "the spending plug-in", "spending-outbox", PluginSpending.this.http); }

        @Override Call call(AccountStore.Outgoing o, JsonNode body) {
            boolean notice = body.has("notice");   // an account removed (BILL 12), told by its id
            ObjectNode c = PluginSpending.this.claims(notice ? body.path("notice").asText() : "spent", o.id());
            if (notice) { c.put("account", body.path("account").asText("")); if (!body.path("account_ref").asText("").isEmpty()) c.put("account_ref", body.path("account_ref").asText()); }
            else body.fields().forEachRemaining(f -> c.set(f.getKey(), f.getValue()));
            return new Call(notice ? ACCOUNT_DELETED : SPENT, c, notice, notice ? "" : o.id().split("~", 2)[0]);
        }
    }
}
