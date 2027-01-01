package org.researchzosho.librarian;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.researchzosho.Stopping;
import org.researchzosho.drive.DeclineJudge;
import org.researchzosho.drive.Declined;
import org.researchzosho.drive.DriveClient;
import org.researchzosho.drive.Gated;

import java.io.IOException;
import java.net.ConnectException;
import java.net.http.HttpTimeoutException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * Opt-in provider-availability fallback chain around {@link Researcher.Drive}.
 *
 * <p>When a named model entry explicitly configures {@code fallbacks}, calls run on the primary entry
 * first and switch stickily (within this single run/chat instance) to the next usable configured
 * fallback only on provider-availability failures (HTTP 5xx, rate-limit exhaustion 429, connection/
 * timeout errors, or {@link DriveClient.NotServed}). Deterministic failures — model declines, stop
 * requests, spending caps, auth (401/403), invalid requests (400), and context-length overflows —
 * never trigger failover so real errors are not masked.
 *
 * <p>Once switched, {@link #contextWindow()} and {@link #model()} reflect the active fallback model
 * so callers immediately enforce the fallback's own context budget.
 */
public final class FallbackDrive implements Researcher.Drive {

    /** One ordered entry in the failover chain. */
    public record Seat(ModelEntries.Entry entry, Supplier<Researcher.Drive> factory) { }

    /** Record of an actual failover switch during this run. */
    public record Switch(String fromName, String fromModel, String toName, String toModel, String reason, String at) {
        public String summary() {
            return "switched model from " + fromName + " (" + fromModel + ") to fallback " + toName + " (" + toModel + ") after availability error: " + reason;
        }
    }

    private final List<Seat> chain;
    private final LibraryStore store;
    private final Consumer<Switch> onSwitch;
    private final List<Switch> switches = new CopyOnWriteArrayList<>();
    private final Object lock = new Object();
    private volatile int activeIdx = 0;
    private volatile Researcher.Drive activeDrive;

    public FallbackDrive(List<Seat> chain, LibraryStore store, Consumer<Switch> onSwitch) {
        if (chain == null || chain.isEmpty()) throw new IllegalArgumentException("fallback chain must not be empty");
        this.chain = List.copyOf(chain);
        this.store = store;
        this.onSwitch = onSwitch == null ? s -> { } : onSwitch;
        this.activeDrive = chain.get(0).factory().get();
    }

    /**
     * Build a failover drive for {@code primary} if it explicitly lists opt-in {@code fallbacks};
     * otherwise returns {@code factory.apply(primary)} directly with zero overhead.
     */
    public static Researcher.Drive wrap(ModelEntries.Entry primary, LibraryStore store,
                                        Function<ModelEntries.Entry, Researcher.Drive> factory,
                                        Consumer<Switch> onSwitch) {
        if (primary == null || primary.fallbacks().isEmpty()) return factory.apply(primary);
        List<Seat> seats = resolveChain(primary, store, factory);
        if (seats.size() <= 1) return factory.apply(primary);
        return new FallbackDrive(seats, store, onSwitch);
    }

    /** Resolve the ordered, cycle-free chain of usable entries starting with {@code primary}. */
    static List<Seat> resolveChain(ModelEntries.Entry primary, LibraryStore store,
                                   Function<ModelEntries.Entry, Researcher.Drive> factory) {
        List<Seat> seats = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        seats.add(new Seat(primary, () -> factory.apply(primary)));
        seen.add(primary.name().toLowerCase(Locale.ROOT));
        for (String fbName : primary.fallbacks()) {
            String key = fbName == null ? "" : fbName.strip().toLowerCase(Locale.ROOT);
            if (key.isEmpty() || !seen.add(key)) continue;
            ModelEntries.Entry fb = ModelEntries.get(key);
            if (fb == null) continue;
            if (!usableFallback(fb, store)) continue;
            seats.add(new Seat(fb, () -> factory.apply(fb)));
        }
        return seats;
    }

    private static boolean usableFallback(ModelEntries.Entry e, LibraryStore store) {
        if (e == null || e.drive() == null || e.drive().isBlank()) return false;
        if (e.hosted() && !ModelEntries.keyKept(e)) return false;
        if (e.cap() > 0 && store != null && Holds.spentForEntry(store, e.name()) >= Holds.micros(e.cap())) return false;
        return true;
    }

    public ModelEntries.Entry activeEntry() { return chain.get(activeIdx).entry(); }

    public List<Switch> switches() { return List.copyOf(switches); }

    @Override
    public ObjectNode chat(ArrayNode messages, ArrayNode tools, int maxTokens, String toolChoice) {
        return invoke(d -> d.chat(messages, tools, Math.min(maxTokens, Math.max(256, d.contextWindow() / 2)), toolChoice));
    }

    @Override
    public ObjectNode decide(ArrayNode messages, ArrayNode tools, int maxTokens, String toolChoice) {
        return invoke(d -> d.decide(messages, tools, Math.min(maxTokens, Math.max(256, d.contextWindow() / 2)), toolChoice));
    }

    @Override
    public String classify(ArrayNode messages, int maxTokens) {
        return invokeClassify(d -> d.classify(messages, maxTokens));
    }

    @Override
    public String prose(ArrayNode messages, int maxTokens) {
        return invokeClassify(d -> d.prose(messages, maxTokens));
    }

    @Override
    public int contextWindow() { return activeDrive.contextWindow(); }

    @Override
    public DeclineJudge declineJudge() { return activeDrive.declineJudge(); }

    @Override
    public String model() {
        String m = activeDrive.model();
        return m != null && !m.isBlank() ? m : activeEntry().model();
    }

    private <T> T invoke(Function<Researcher.Drive, T> call) {
        while (true) {
            int idx = activeIdx;
            Researcher.Drive current = activeDrive;
            try {
                return call.apply(current);
            } catch (RuntimeException e) {
                if (!isAvailabilityFailure(e)) throw e;
                if (!advanceFrom(idx, reasonOf(e))) throw e;
            }
        }
    }

    private String invokeClassify(Function<Researcher.Drive, String> call) {
        while (true) {
            int idx = activeIdx;
            Researcher.Drive current = activeDrive;
            DriveClient.forgetClassify();
            try {
                String out = call.apply(current);
                if (out != null && !out.isEmpty()) return out;
                IOException err = DriveClient.lastClassifyUnanswered();
                if (err != null && isAvailabilityFailure(err) && advanceFrom(idx, reasonOf(err))) continue;
                return out == null ? "" : out;
            } catch (RuntimeException e) {
                if (!isAvailabilityFailure(e)) throw e;
                if (!advanceFrom(idx, reasonOf(e))) throw e;
            }
        }
    }

    private boolean advanceFrom(int failedIdx, String reason) {
        synchronized (lock) {
            if (activeIdx != failedIdx) return true; // another thread already switched cleanly
            ModelEntries.Entry from = chain.get(activeIdx).entry();
            for (int next = activeIdx + 1; next < chain.size(); next++) {
                Seat candidate = chain.get(next);
                if (!usableFallback(candidate.entry(), store)) continue;
                Researcher.Drive nextDrive = candidate.factory().get();
                activeIdx = next;
                activeDrive = nextDrive;
                Switch sw = new Switch(from.name(), from.model(), candidate.entry().name(), candidate.entry().model(), reason, Instant.now().toString());
                switches.add(sw);
                onSwitch.accept(sw);
                return true;
            }
            return false;
        }
    }

    /**
     * Whether {@code t} is a provider-availability failure eligible for failover. Never matches
     * declines, user stops, spending caps, auth (401/403), bad requests (400), or context overflow.
     */
    public static boolean isAvailabilityFailure(Throwable t) {
        if (t == null) return false;
        for (Throwable c = t; c != null; c = c.getCause()) {
            if (c instanceof DriveClient.NotServed) return true;
            if (c instanceof Declined || c instanceof Stopping.Requested || c instanceof Gated.Refused) return false;
            if (c instanceof DriveClient.ErrorStatus es) {
                return es.status == 429 || es.status == 408 || es.status >= 500;
            }
            if (c instanceof ConnectException || c instanceof HttpTimeoutException) return true;
            if (c instanceof IOException io) {
                String msg = io.getMessage() == null ? "" : io.getMessage().toLowerCase(Locale.ROOT);
                if (Researcher.tooLong(msg)) return false;
                if (msg.contains("401") || msg.contains("403") || msg.contains("400") || msg.contains("unauthorized") || msg.contains("invalid_api_key")) return false;
                return true;
            }
            String msg = c.getMessage() == null ? "" : c.getMessage().toLowerCase(Locale.ROOT);
            if (Researcher.tooLong(msg)) return false;
            if (msg.contains("http 500") || msg.contains("http 502") || msg.contains("http 503") || msg.contains("http 504")
                    || msg.contains("http 429") || msg.contains("connection refused") || msg.contains("timed out")
                    || msg.contains("service unavailable") || msg.contains("bad gateway")) {
                return true;
            }
        }
        return false;
    }

    private static String reasonOf(Throwable t) {
        String msg = t.getMessage();
        if (msg == null || msg.isBlank()) msg = t.getClass().getSimpleName();
        return msg.length() > 160 ? msg.substring(0, 157) + "..." : msg;
    }
}
