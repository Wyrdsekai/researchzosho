package org.researchzosho.librarian;

import com.fasterxml.jackson.databind.node.ObjectNode;
import org.researchzosho.Stopping;
import org.researchzosho.drive.DriveClient;
import org.researchzosho.drive.Gated;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Function;

/**
 * What a call an agent makes on the model is held to and leaves behind, the same for a quick answer and a draft check, as for a research
 * run: who may spend what before anything is asked (a phone's rules and cap, the model's own cap); under an account service, the use of
 * the account's that it is; the calls of every thread it starts, counted; and one line on the spending ledger however it ends, of the
 * call's own kind, which the result's {@code spent} gives (dollars, model calls, tokens in and out).
 */
final class Metered {
    private Metered() { }

    /** What the work came to: its result (with a {@code spent} object to fill), the refusal that stopped it, how long it took, its model calls. */
    record Done(ObjectNode result, Gated.Refused refused, long tookMs, int modelCalls) { }

    /**
     * The work itself, run once the call may spend; {@code mostMs} is the most time it may take under an account service (the minutes a
     * spending plug-in gave the use; the built-in caps give such a call none, as it is no job), 0 for no such limit. Nothing else stops
     * such a call at those minutes: the service's watch reads jobs.
     */
    interface Work { Done run(long mostMs) throws IOException; }

    /**
     * {@code work} for {@code patron} on the model entry {@code entry}: refused before anything is asked with the library's sentence, which
     * {@code refused} makes into the result; else run, and its line put on the ledger as {@code kind} with the status {@code status} (or
     * capped, or not started). A {@link ProtocolError} the work throws (a question that starts nothing without the person's yes) ends it as
     * stopped.
     */
    static ObjectNode run(LibraryStore store, Patrons.Patron patron, ModelEntries.Entry entry, String kind, String status, Function<String, ObjectNode> refused, Work work) throws IOException {
        String refusedBefore = refusedBefore(store, patron, entry);
        if (refusedBefore != null) return signIn(refused.apply(refusedBefore));
        // under an account service the call is a use of the account's, asked for first under the call's own kind (answer, verify: no job,
        // held to the month and the fetches as a research run is, 2026-12-04), at the size of a chat turn, which is what such a call comes
        // to; the service's own sentence when it says no
        ServiceUses.Granted use;
        try {
            double[] est = Hosted.on(store) ? ServiceUses.estimate(store, entry.name(), SpendPurse.CHAT) : new double[]{0, 0};
            use = ServiceUses.start(store, kind, entry.name(), est[0], est[1], "");
        } catch (ProtocolError e) {
            if (!"budget_exceeded".equals(e.code)) throw e;
            return signIn(refused.apply(e.getMessage()));
        }
        Tally tally = new Tally(use == null ? null : use.id());
        DriveClient.Purse was = DriveClient.useFor(tally);
        String wasPhone = Spend.PHONE.get();
        String phone = PhoneRules.phoneId(patron);
        if (!phone.isEmpty()) Spend.PHONE.set(phone);   // a phone's call: its line counts against that phone's month
        long began = System.currentTimeMillis();
        String ended = "failed";
        Done d = null;
        boolean stopped = false;
        try {
            d = work.run(use != null && use.ceilingMinutes() > 0 ? use.ceilingMinutes() * 60_000L : 0);
            ended = d.refused() != null ? "stopped" : "done";
        } catch (ProtocolError e) {
            ended = "stopped";
            throw e;
        } catch (Stopping.Requested e) {   // whoever waited on it stopped it (2026-12-04): its line and its use's end as for any other end, then the stop
            ended = "stopped";
            stopped = true;
            throw e;
        } finally {
            DriveClient.useFor(was);
            // the call's one line on the ledger: what its calls on the entry's model cost at the entry's prices, written however it ended; the
            // calls to another server (the page check's own) each on a line of their own, at the prices of the entry on that server's address
            long[] u = tally.usage();
            Map<String, long[]> apart = tally.apart();
            long[] own = u.clone();
            double cost = 0;
            for (Map.Entry<String, long[]> b : apart.entrySet()) {
                long[] v = b.getValue();
                for (int i = 0; i < 3; i++) own[i] -= v[i];
                String[] dm = b.getKey().split("\n", 2);
                ModelEntries.Entry other = Spend.entryOf(dm[0], dm[1]);
                if (other != null) cost += other.cost(v[0], v[1], v[2]);
                Spend.calls(store, kind, "", dm[0], dm[1], v);
            }
            cost += entry.cost(own[0], own[1], own[2]);
            long ms = d != null ? d.tookMs() : System.currentTimeMillis() - began;
            try { Spend.record(store, "", "", entry, new long[]{own[0], own[1], own[2]}, entry.cost(own[0], own[1], own[2]), Math.max(1, Math.round(ms / 1000.0)), d == null ? (stopped ? "stopped" : "not started") : d.refused() != null ? Jobs.CAPPED : status, kind); }
            catch (IOException e) { /* a record, never a reason to lose the answer */ }
            // under an account service the use is ended now, and what the call cost is what the service counted for it (2026-12-04): a
            // library there is given no prices, so its own sum is no figure; when the service does not say, nothing is said of it, never a 0
            // a call a cap refused is stopped at its cap, and the service is told why beside the state (2026-12-09)
            String why = d != null && d.refused() != null && Gated.Refused.CAP.equals(d.refused().kind) ? ServiceUses.CAP : "";
            Double counted = use == null ? null : d == null ? endLater(use.id(), ended) : ServiceUses.endNow(use.id(), ended, why);
            if (d != null) {
                ObjectNode spent = (ObjectNode) d.result().path("spent");
                if (use == null) spent.put("usd", Math.round(cost * 10000) / 10000.0);
                else if (counted != null) spent.put("usd", Math.round(counted * 10000) / 10000.0);
                else spent.remove("usd");
                spent.put("model_calls", Math.max(d.modelCalls(), tally.calls()));   // every call the drive client counted, the page checks among them
                spent.put("tokens_in", u[0]); spent.put("tokens_out", u[2]);   // the tokens of every model call of the call, as its line holds them
            }
            if (wasPhone == null) Spend.PHONE.remove(); else Spend.PHONE.set(wasPhone);
        }
        return d.refused() != null ? signIn(d.result()) : d.result();
    }

    /** A use ended whose figure nobody reads (the call ended in an error): told on the library's own thread, as every end is. */
    private static Double endLater(String use, String state) { ServiceUses.end(use, state); return null; }

    /** A result a refusal stopped, for a caller with no account: where it signs in, beside the sentence (0.8.7). Any other caller's as it is. */
    static ObjectNode signIn(ObjectNode r) {
        Vouching.Free free = Vouching.free();
        if (free != null && r != null) r.put("sign_in", free.signIn());
        return r;
    }

    /** Why the call may not spend on {@code e}, in the library's own sentence; null when it may. */
    static String refusedBefore(LibraryStore store, Patrons.Patron patron, ModelEntries.Entry e) {
        if (PhoneRules.isPhone(patron)) {
            String why = PhoneRules.spend(store, patron, e);
            if (why != null) return PhoneRules.said(store, patron, why);
        }
        return Holds.capReached(store, e, "Nothing was started.");
    }

    /**
     * The calls of one call, from every thread it starts: their tokens, for its line on the ledger, and how many there were; and apart, by
     * server and model, the calls counted apart from the call's own model (the page check on a server of its own).
     */
    static final class Tally implements DriveClient.Purse {
        private final String use;
        private final long[] u = new long[3];
        private int calls;
        private final Map<String, long[]> apart = new LinkedHashMap<>();   // server \n model → prompt, cached, completion, calls
        Tally(String use) { this.use = use; }
        @Override public synchronized void add(String drive, String model, long prompt, long cached, long completion) { u[0] += prompt; u[1] += cached; u[2] += completion; calls++; }
        @Override public synchronized void addApart(String drive, String model, long prompt, long cached, long completion) {
            add(drive, model, prompt, cached, completion);
            long[] m = apart.computeIfAbsent((drive == null ? "" : drive) + "\n" + (model == null ? "" : model), k -> new long[4]);
            m[0] += prompt; m[1] += cached; m[2] += completion; m[3]++;
        }
        /** The calls counted apart, by server and model. */
        synchronized Map<String, long[]> apart() {
            Map<String, long[]> out = new LinkedHashMap<>();
            for (Map.Entry<String, long[]> m : apart.entrySet()) out.put(m.getKey(), m.getValue().clone());
            return out;
        }
        @Override public String use() { return use; }
        @Override public String lane() { return Gated.WAITING; }
        synchronized long[] usage() { return u.clone(); }
        synchronized int calls() { return calls; }
    }
}
