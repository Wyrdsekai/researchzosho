package org.researchzosho.librarian;

import com.fasterxml.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * Per-worker loop, oscillation, and stagnation detector.
 *
 * <p>Complements the exact-repeat spin guard: catches {@code A -> B -> A -> B} ping-pong cycles,
 * repeated consecutive tool errors (even with slightly varied arguments), and repeated non-error
 * search/fetch calls that return identical normalized outputs. Resets stagnation streaks whenever
 * fresh evidence arrives or a note is recorded.
 */
final class LoopGuard {

    static final int ERROR_STAGNATION = 3;
    static final int UNCHANGED_STAGNATION = 3;
    private static final int MAX_HISTORY = 16;

    private static final Pattern DIGITS_AND_URLS = Pattern.compile("https?://\\S+|\\d+");

    private final List<String> recentSigs = new ArrayList<>();
    private final List<String> recentTools = new ArrayList<>();
    private String lastErrorKey = "";
    private int consecutiveErrors = 0;
    private String lastOutputKey = "";
    private int consecutiveSameOutput = 0;
    private int breaks = 0;

    int breaks() { return breaks; }

    /**
     * Check a proposed non-terminal tool call before execution. Returns a loop-break nudge string
     * when the worker is oscillating in an {@code A -> B -> A -> B} cycle, or null to proceed.
     */
    String beforeCall(String name, JsonNode args) {
        if (ignored(name)) return null;
        String sig = signature(name, args);
        int n = recentSigs.size();
        // Detect A -> B -> A -> B oscillation (last 3 recorded calls were A, B, A and next is B)
        if (n >= 3
                && recentSigs.get(n - 3).equals(recentSigs.get(n - 1))
                && recentSigs.get(n - 2).equals(sig)
                && !recentSigs.get(n - 1).equals(sig)) {
            breaks++;
            return "Loop detected: you are alternating repeatedly between `" + recentTools.get(n - 1)
                    + "` and `" + name + "` with the same arguments. Change strategy, try a different source or query, "
                    + "or note what you have established and call done.";
        }
        return null;
    }

    /**
     * Record a completed tool call and its observation. Returns a stagnation nudge to append to the
     * observation when consecutive failures or identical outputs indicate the worker is stuck, or "".
     */
    String afterCall(String name, JsonNode args, String observation) {
        if ("note".equals(name)) {
            // Recording evidence is real progress; reset stagnation counters.
            consecutiveErrors = 0;
            lastErrorKey = "";
            consecutiveSameOutput = 0;
            lastOutputKey = "";
            return "";
        }
        if (ignored(name)) return "";

        String sig = signature(name, args);
        recentSigs.add(sig);
        recentTools.add(name);
        if (recentSigs.size() > MAX_HISTORY) {
            recentSigs.remove(0);
            recentTools.remove(0);
        }

        String obs = observation == null ? "" : observation.strip();
        if (obs.startsWith("ERROR:") || obs.startsWith("ALREADY FETCHED:")) {
            consecutiveSameOutput = 0;
            lastOutputKey = "";
            String errKey = name + "|" + normalizeError(obs);
            if (errKey.equals(lastErrorKey) || consecutiveErrors > 0 && name.equals(recentTools.size() >= 2 ? recentTools.get(recentTools.size() - 2) : "")) {
                consecutiveErrors++;
            } else {
                consecutiveErrors = 1;
                lastErrorKey = errKey;
            }
            if (consecutiveErrors >= ERROR_STAGNATION) {
                breaks++;
                consecutiveErrors = 0;
                return "\n\n(Stagnation guard: `" + name + "` has failed " + ERROR_STAGNATION
                        + " times in a row without progress. Try a different tool, a different source, or conclude with what you have.)";
            }
            return "";
        }

        // Non-error observation: reset error streak, check for unchanged output stagnation.
        consecutiveErrors = 0;
        lastErrorKey = "";
        String outKey = name + "|" + Integer.toHexString(normalizeOutput(obs).hashCode());
        if (outKey.equals(lastOutputKey)) {
            consecutiveSameOutput++;
            if (consecutiveSameOutput >= UNCHANGED_STAGNATION) {
                breaks++;
                consecutiveSameOutput = 0;
                return "\n\n(Stagnation guard: `" + name + "` returned the same result " + UNCHANGED_STAGNATION
                        + " times in a row. Broaden or change your approach, or note what you have and call done.)";
            }
        } else {
            lastOutputKey = outKey;
            consecutiveSameOutput = 1;
        }
        return "";
    }

    private static boolean ignored(String name) {
        return name == null || "done".equals(name) || "note".equals(name) || "write_section".equals(name);
    }

    static String signature(String name, JsonNode args) {
        String a = args == null ? "{}" : args.toString().strip().toLowerCase(Locale.ROOT).replaceAll("\\s+", " ");
        return name + " " + a;
    }

    private static String normalizeError(String err) {
        String cut = err.length() > 240 ? err.substring(0, 240) : err;
        return DIGITS_AND_URLS.matcher(cut.toLowerCase(Locale.ROOT)).replaceAll("#").replaceAll("\\s+", " ").strip();
    }

    private static String normalizeOutput(String obs) {
        // Strip dynamic timestamps/fences so identical search/fetch results hash identically.
        String cut = obs.length() > 1200 ? obs.substring(0, 1200) : obs;
        return cut.toLowerCase(Locale.ROOT)
                .replaceAll("fetched \\d{4}-\\d{2}-\\d{2}t\\d{2}:\\d{2}z", "fetched #")
                .replaceAll("<<<[^>]+>>>", "")
                .replaceAll("\\s+", " ")
                .strip();
    }
}
