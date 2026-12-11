package org.researchzosho.librarian;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.researchzosho.Config;
import org.researchzosho.drive.aws.Bedrock;

import java.io.IOException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Set;
import java.util.Arrays;
import java.nio.channels.SeekableByteChannel;
import java.nio.ByteBuffer;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Clock;
import java.time.Instant;
import java.time.YearMonth;
import java.time.ZoneId;
import java.util.LinkedHashMap;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * What the library's model calls cost (0.6.2): one line per run in {@code catalog/spend.jsonl} — when, which job and report, which named
 * model, host and model id, the tokens and the dollars at the entry's prices — so a person sees what a month on a host came to, and a cap
 * on an entry can refuse a run before it starts. The figures are the library's arithmetic on the servers' usage counts at list prices,
 * not the host's bill.
 *
 * <p>Since 0.7.5 the calls outside those runs are on it too ({@link SpendPurse}): a chat turn, the nightly work, the steps of a job around
 * its run, one line a piece of work and a model, kind {@code calls}; and every new line says what it was for ({@code for}: chat, nightly,
 * research, translation, picture, other). A line written before says it by its kind ({@link #purposeOf}).
 */
public final class Spend {

    private Spend() { }

    private static final ObjectMapper M = new ObjectMapper();

    static Path file(LibraryStore store) { return store.root().resolve("catalog").resolve("spend.jsonl"); }

    /** One run's line. */
    public static synchronized void record(LibraryStore store, String jobId, String reportId, ModelEntries.Entry entry, long[] usage, double cost) throws IOException { record(store, jobId, reportId, entry, usage, cost, 0, null, null); }

    /** As above, with how long the run took, how it ended and its kind (research, quick, chat), which best judgement reads back. */
    public static synchronized void record(LibraryStore store, String jobId, String reportId, ModelEntries.Entry entry, long[] usage, double cost, long secs, String status, String kind) throws IOException {
        ObjectNode o = M.createObjectNode();
        if (secs > 0) o.put("secs", secs);
        if (status != null && !status.isBlank()) o.put("status", status);
        o.put("kind", kind == null || kind.isBlank() ? "research" : kind);
        o.put("for", purposeOf(o));
        o.put("t", Instant.now(CLOCK).toString()); o.put("job", jobId == null ? "" : jobId); o.put("report", reportId == null ? "" : LogWords.id(store, reportId));   // a report's id goes on with its title's words (LogWords)
        o.put("entry", entry.name()); o.put("host", entry.host()); o.put("model", entry.model());
        o.put("prompt", usage[0]); o.put("cached", usage[1]); o.put("completion", usage[2]);
        o.put("cost", Math.round(cost * 10000) / 10000.0); o.put("priced", entry.prices() != null);
        append(store, o);
    }

    /** The kinds whose lines are one run's parts: a research run's (research, quick), else the kind itself (translate, pictures). */
    static String kindGroup(String kind) { String k = kind == null || kind.isBlank() ? "research" : kind; return k.equals("quick") ? "research" : k; }

    /**
     * What a job's earlier lines on the ledger came to, of one kind of run, whatever model each was on (best judgement may choose another
     * at a resume): what a run taken up again had spent before (0.8.5). {@code entryName} null: every entry; else that entry's alone.
     */
    public static double jobCost(LibraryStore store, String jobId, String entryName, String kind) {
        if (jobId == null || jobId.isBlank()) return 0;
        double c = 0;
        for (JsonNode l : lines(store))
            if (jobId.equals(l.path("job").asText("")) && (entryName == null || entryName.equals(l.path("entry").asText(""))) && kindGroup(l.path("kind").asText("research")).equals(kindGroup(kind))) c += l.path("cost").asDouble(0);
        return c;
    }

    // ---- the person's month (0.8.5): one month for the ledger and the caps, by the machine's zone ----

    /**
     * The clock and zone the months are read by; a test sets its own. A named gap: the zone is the machine's as this process read it when
     * it started, so a service started before the machine's zone was changed, and a command started after, count the sends near a
     * month's turn in two months until the service starts again.
     */
    static volatile Clock CLOCK = Clock.systemDefaultZone();

    /** This month, the person's own ("2026-11"), by the machine's zone. */
    static String month() { return YearMonth.now(CLOCK).toString(); }

    /** The person's month a line counts in: its moment ("t", an instant) in the machine's zone; "" when it has none to read. */
    static String monthOf(JsonNode l) {
        String t = l.path("t").asText("");
        try { return YearMonth.from(Instant.parse(t).atZone(CLOCK.getZone())).toString(); } catch (RuntimeException unread) { return t.length() >= 7 ? t.substring(0, 7) : ""; }
    }

    /** The kind of the lines that hold the calls of a piece of work outside a run's own (a chat turn, the nightly work, a job's other steps). */
    static final String CALLS = "calls";

    /**
     * What a line's calls were for: its {@code for}; a line written before that field by its kind: research and quick are research,
     * translate is translation, pictures is picture, chat is chat, a quick answer's is a quick answer, a draft check's is a draft check.
     */
    static String purposeOf(JsonNode l) {
        String f = l.path("for").asText("");
        if (!f.isEmpty()) return f;
        return switch (l.path("kind").asText("research")) {
            case "translate" -> SpendPurse.TRANSLATION;
            case "pictures" -> SpendPurse.PICTURE;
            case "chat" -> SpendPurse.CHAT;
            case SpendPurse.ANSWER -> SpendPurse.ANSWER;
            case SpendPurse.VERIFY -> SpendPurse.VERIFY;
            default -> SpendPurse.RESEARCH;
        };
    }

    /**
     * The calls of one piece of work on one model: {@code u} is {prompt, cached, completion, calls}. Written only when they cost money: on a
     * hosted service, or on a named model with prices; the named model is the one with this server and model, else the host alone. Never
     * throws: the ledger is a record, not a gate.
     */
    static void calls(LibraryStore store, String purpose, String jobId, String drive, String model, long[] u) {
        try {
            if (u[0] + u[2] == 0) return;
            ModelEntries.Entry e = entryOf(drive, model);
            boolean hosted = e != null ? e.hosted() : new ModelEntries.Entry("", drive, model, null, "", 0, "").hosted();
            // a model on the library's own machine with no prices costs nothing; a phone's work on a model it pays for (a key kept for its
            // host, an address outside the house) is written all the same, so the phone's month can say what it could not count
            boolean phonePaid = PHONE.get() != null && PhoneRules.paid(e != null ? e : new ModelEntries.Entry("", drive, model, null, "", 0, ""));
            if (!hosted && !phonePaid && (e == null || e.prices() == null)) return;
            if (e == null) e = new ModelEntries.Entry("", drive, model, null, "", 0, "");
            ObjectNode o = M.createObjectNode();
            o.put("kind", CALLS); o.put("for", purpose);
            o.put("t", Instant.now(CLOCK).toString()); o.put("job", jobId == null ? "" : jobId); o.put("report", "");
            o.put("entry", e.name()); o.put("host", e.host()); o.put("model", e.model());
            o.put("prompt", u[0]); o.put("cached", u[1]); o.put("completion", u[2]); o.put("calls", u.length > 3 ? u[3] : 1);
            o.put("cost", Math.round(e.cost(u[0], u[1], u[2]) * 10000) / 10000.0); o.put("priced", e.prices() != null);
            append(store, o);
        } catch (IOException | RuntimeException ignored) { /* a record, never a reason to lose the work */ }
    }

    /** A drive as entries are matched by it: its base address; Amazon Bedrock's word and its runtime's address as one (a node's gate knows only the address). */
    static String sameDrive(String drive) {
        String aws = Bedrock.address(drive, Config::get, System.getenv());
        return Config.driveBase(aws != null ? aws : drive);
    }

    /** The named model for a server and a model: one with prices first, then any other, the default entry last; null when none. */
    static ModelEntries.Entry entryOf(String drive, String model) {
        String d = sameDrive(drive == null ? "" : drive);
        ModelEntries.Entry found = null;
        for (ModelEntries.Entry e : ModelEntries.all().values()) {
            if (!sameDrive(e.drive()).equals(d) || !e.model().equals(model)) continue;
            if (found == null || (found.prices() == null && e.prices() != null) || (found.name().equals(ModelEntries.DEFAULT) && found.prices() == null)) found = e;
            if (e.prices() != null && !e.name().equals(ModelEntries.DEFAULT)) return e;
        }
        return found;
    }

    /**
     * The paired phone the work on this thread is for (a run filed from it, a chat turn it sent): every line written on this thread
     * meanwhile carries it ({@code phone}), so the phone's month is counted apart ({@link #phoneMonth}); null for work of no phone. A
     * thread of its own, not inherited: a pool made during the work would carry the mark into other work for its life. A run's lines are
     * written on its own thread (its count at the end, its steps' purse at the close), and a chat turn's on the turn's.
     */
    static final ThreadLocal<String> PHONE = new ThreadLocal<>();

    /** Dollars this calendar month that a paired phone's runs and chat turns spent on models: every line that carries its id. */
    public static double phoneMonth(LibraryStore store, String phoneId) { return phoneMonth(store, phoneId, month()); }

    /** The same for the person's month {@code month} ("2026-11"). */
    public static double phoneMonth(LibraryStore store, String phoneId, String month) {
        if (phoneId == null || phoneId.isBlank()) return 0;
        return monthSums(store).of(month).byPhone().getOrDefault(phoneId, 0.0);
    }

    /** Calls this calendar month of a paired phone's work on paid models whose prices are unknown: what no dollar figure holds. */
    public static long phoneUnpriced(LibraryStore store, String phoneId) {
        if (phoneId == null || phoneId.isBlank()) return 0;
        String ym = month();
        long n = 0;
        for (JsonNode l : lines(store)) if (monthOf(l).equals(ym) && phoneId.equals(l.path("phone").asText("")) && !l.path("priced").asBoolean(true)) n += Math.max(1, l.path("calls").asLong(1));
        return n;
    }

    private static synchronized void append(LibraryStore store, ObjectNode o) throws IOException {
        String phone = PHONE.get();
        if (phone != null && !phone.isBlank() && !o.has("phone")) o.put("phone", phone);
        NotHolder.check(file(store));
        Files.createDirectories(file(store).getParent());
        Files.writeString(file(store), o.toString() + "\n", StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
    }

    /** Every line, oldest first; none when nothing was recorded. */
    public static List<JsonNode> lines(LibraryStore store) {
        Path f = file(store);
        if (!Files.isReadable(f)) return List.of();
        try {
            return Files.readAllLines(f, StandardCharsets.UTF_8).stream().filter(l -> !l.isBlank()).map(l -> { try { return (JsonNode) M.readTree(l); } catch (Exception e) { return null; } }).filter(n -> n != null).toList();
        } catch (IOException e) { return List.of(); }
    }

    /**
     * The run a line is part of, for counting runs: a job's lines of one kind of run on one model are one run, a stop and its resume
     * together (0.8.5: each writes its own line); a line of no job is a run of its own.
     */
    static String runOf(JsonNode l, int i) {
        String job = l.path("job").asText("");
        return job.isEmpty() ? "#" + i : job + "\n" + kindGroup(l.path("kind").asText("research")) + "\n" + l.path("model").asText("");
    }

    /**
     * What a model took and cost here for jobs of a kind: {minutes, dollars, jobs}, or null before three such jobs with their times are on
     * record. A job's lines count as one job (a stop and its resume): its time is its longest line's (the line it filed with says the time
     * of every process of it), its cost all its lines'.
     */
    public static synchronized double[] average(LibraryStore store, String model, String kind) {
        // read from the sums kept of the ledger (each line read once, at the first look after it was written), never the whole file at
        // every paid filing: measured 2026-11-28 on a 150,000-line ledger, 88 to 308 ms a filing read whole, 0.04 to 0.25 ms from the
        // kept sums after their first read in a process (370 ms, once)
        MonthSums m = monthSums(store);
        double secs = 0, dollars = 0; int n = 0;
        for (Run r : m.runs().values()) {
            if (!r.model.equals(model) || r.secs <= 0 || !kind.equals(r.kind)) continue;
            secs += r.secs; dollars += r.cost; n++;
        }
        return n >= 3 ? new double[]{secs / n / 60.0, dollars / n, n} : null;
    }

    /** One run as the ledger's lines of it add up (a stop and its resume together): its model, its longest line's time and kind, all its lines' cost. */
    static final class Run { final String model; double secs, cost; String kind = ""; Run(String model) { this.model = model; } }

    /** Dollars spent this calendar month on an entry (by name) or on a host (by host name); the two names never collide in practice, both are summed. */
    public static double monthTotal(LibraryStore store, String entryOrHost) { return monthTotal(store, entryOrHost, month()); }

    /** The same for the person's month {@code month} ("2026-11"). */
    public static double monthTotal(LibraryStore store, String entryOrHost, String month) {
        return entryOrHost == null ? 0 : monthSums(store).of(month).byName().getOrDefault(entryOrHost.toLowerCase(Locale.ROOT), 0.0);
    }

    /**
     * The ledger's sums by the person's month ({@link #monthOf}), and in each by entry or host name (lower case: a line counts once for its
     * entry and once more for its host when that is another name) and by phone; what {@link #monthTotal} and {@link #phoneMonth} read. Kept:
     * the ledger is only ever added to, and each read takes in what was added since the last (to its last whole line), and reads it all
     * again when the file is shorter than before, its first line is another, or the zone changed. Measured on 2026-11-28: a ledger of 20,000
     * lines (4.4 MB) took 30 ms to sum each time before; a read with nothing new is a look at the file's size and first line.
     */
    record Sums(Map<String, Double> byName, Map<String, Double> byPhone) { }
    record MonthSums(String zone, long read, String head, Map<String, Sums> months, Map<String, Run> runs, long lines) {
        Sums of(String month) { Sums m = months.get(month); return m != null ? m : new Sums(Map.of(), Map.of()); }
    }

    private static final Map<Path, MonthSums> SUMS = new ConcurrentHashMap<>();

    /**
     * Whether the ledger is there and cannot be read (its rights, a disk that fails): the caps then do not begin a month's count from it,
     * which would begin it at nothing ({@link Holds}).
     */
    static boolean unread(LibraryStore store) {
        Path f = file(store);
        if (!Files.exists(f)) return false;
        if (!Files.isReadable(f)) return true;
        try (InputStream in = Files.newInputStream(f)) { in.read(); return false; } catch (IOException e) { return true; }
    }

    static synchronized MonthSums monthSums(LibraryStore store) {
        Path f = file(store).toAbsolutePath();
        String zone = CLOCK.getZone().getId();
        MonthSums was = SUMS.get(f);
        try {
            if (!Files.isReadable(f)) { MonthSums none = new MonthSums(zone, 0, "", new HashMap<>(), new HashMap<>(), 0); SUMS.put(f, none); return none; }
            long size = Files.size(f);
            String head = head(f);
            boolean again = was == null || !was.zone().equals(zone) || size < was.read() || !head.equals(was.head()) && was.read() > 0;
            MonthSums now = again ? new MonthSums(zone, 0, head, new HashMap<>(), new HashMap<>(), 0) : was;
            if (size == now.read()) { SUMS.put(f, now); return now; }
            byte[] tail;
            try (SeekableByteChannel ch = Files.newByteChannel(f)) {
                ch.position(now.read());
                ByteBuffer b = ByteBuffer.allocate((int) Math.min(Integer.MAX_VALUE - 8, size - now.read()));
                while (b.hasRemaining() && ch.read(b) > 0) { }
                tail = Arrays.copyOf(b.array(), b.position());
            }
            int end = tail.length;
            while (end > 0 && tail[end - 1] != '\n') end--;   // to the last whole line: a line half written is read at the next look
            Map<String, Sums> months = new HashMap<>();
            for (Map.Entry<String, Sums> m : now.months().entrySet()) months.put(m.getKey(), new Sums(new HashMap<>(m.getValue().byName()), new HashMap<>(m.getValue().byPhone())));
            long lineNo = now.lines();
            Map<String, Run> runs = now.runs();   // added to in place, under this lock, as average reads it
            for (String line : new String(tail, 0, end, StandardCharsets.UTF_8).split("\n")) {
                if (line.isBlank()) continue;
                JsonNode l;
                try { l = M.readTree(line); } catch (IOException | RuntimeException unread) { continue; }
                lineNo++;
                if (!CALLS.equals(l.path("kind").asText(""))) {   // a run's line: into its run (a job's lines of one kind on one model are one)
                    String model = l.path("model").asText("");
                    Run r = runs.computeIfAbsent(model + "\n" + runOf(l, (int) lineNo), k -> new Run(model));
                    r.cost += l.path("cost").asDouble(0);
                    if (l.path("secs").asLong(0) > r.secs) { r.secs = l.path("secs").asLong(0); r.kind = l.path("kind").asText("research"); }
                }
                Sums m = months.computeIfAbsent(monthOf(l), k -> new Sums(new HashMap<>(), new HashMap<>()));
                double cost = l.path("cost").asDouble(0);
                String entry = l.path("entry").asText("").toLowerCase(Locale.ROOT), host = l.path("host").asText("").toLowerCase(Locale.ROOT);
                if (!entry.isEmpty()) m.byName().merge(entry, cost, Double::sum);
                if (!host.isEmpty() && !host.equals(entry)) m.byName().merge(host, cost, Double::sum);
                String phone = l.path("phone").asText("");
                if (!phone.isEmpty()) m.byPhone().merge(phone, cost, Double::sum);
            }
            MonthSums next = new MonthSums(zone, now.read() + end, head, months, runs, lineNo);
            SUMS.put(f, next);
            return next;
        } catch (IOException e) { return was != null ? was : new MonthSums(zone, 0, "", new HashMap<>(), new HashMap<>(), 0); }
    }

    /** The ledger's first line, which tells a file written anew from the one read before. */
    private static String head(Path f) throws IOException {
        try (InputStream in = Files.newInputStream(f)) { byte[] b = in.readNBytes(256); int n = 0; while (n < b.length && b[n] != '\n') n++; return new String(b, 0, n, StandardCharsets.UTF_8); }
    }

    /**
     * This month and all time, per host, per entry and per use (what the calls were for): for the settings page and the spend command. A
     * host's or an entry's dollars are every line's; its runs are the runs' lines alone, and what the calls outside a run cost is said
     * apart ({@code calls_month}, {@code calls_all}).
     */
    public static ObjectNode summary(LibraryStore store) {
        String ym = month();
        // {this month, all time, runs this month, runs all time, then of those the runs at prices the entry did not state: this month, all time,
        // and the tokens their servers counted this month, sent and written; then the calls outside a run: dollars this month, all time, lines
        // at prices, lines without them this month, and their tokens this month, sent and written}: a run with no prices costs no dollars anyone can add up
        Map<String, double[]> byHost = new LinkedHashMap<>(), byEntry = new LinkedHashMap<>(), byUse = new LinkedHashMap<>();
        for (String u : List.of(SpendPurse.CHAT, SpendPurse.NIGHTLY, SpendPurse.RESEARCH, SpendPurse.ANSWER, SpendPurse.VERIFY, SpendPurse.TRANSLATION, SpendPurse.PICTURE, SpendPurse.OTHER)) byUse.put(u, null);
        // a job's lines of one run (a stop and its resume) are one run in the counts (0.8.5); a run counts in each month it has a line in
        Set<String> counted = new HashSet<>();
        List<JsonNode> all = lines(store);
        for (int i = 0; i < all.size(); i++) {
            JsonNode l = all.get(i);
            boolean thisMonth = monthOf(l).equals(ym), priced = l.path("priced").asBoolean(true), calls = CALLS.equals(l.path("kind").asText(""));
            double cost = l.path("cost").asDouble(0);
            List<Map.Entry<Map<String, double[]>, String>> parts = new ArrayList<>(List.of(Map.entry(byHost, l.path("host").asText(""))));
            if (!l.path("entry").asText("").isEmpty()) parts.add(Map.entry(byEntry, l.path("entry").asText("")));
            for (Map.Entry<Map<String, double[]>, String> e : parts) {
                double[] v = e.getKey().get(e.getValue());
                if (v == null) e.getKey().put(e.getValue(), v = new double[15]);
                v[1] += cost; if (thisMonth) v[0] += cost;
                if (calls) {
                    v[9] += cost; if (thisMonth) v[8] += cost;
                    if (priced) v[10] += 1;
                    else { v[14] += 1; if (thisMonth) { v[11] += 1; v[12] += l.path("prompt").asLong(0); v[13] += l.path("completion").asLong(0); } }
                    continue;
                }
                String run = e.getKey() == byHost ? "h" : "e";
                run += "\n" + e.getValue() + "\n" + runOf(l, i);
                boolean firstAll = counted.add(run), firstMonth = thisMonth && counted.add(run + "\n" + ym);
                if (firstAll) v[3] += 1;
                if (firstMonth) v[2] += 1;
                if (!priced) { if (firstAll) v[5] += 1; if (thisMonth) { if (firstMonth) v[4] += 1; v[6] += l.path("prompt").asLong(0); v[7] += l.path("completion").asLong(0); } }
            }
            // {this month, all time, lines this month, lines all time, lines at prices all time, tokens at no prices this month, sent and written}
            double[] u = byUse.get(purposeOf(l));
            if (u == null) byUse.put(purposeOf(l), u = new double[7]);
            u[1] += cost; u[3] += 1; if (thisMonth) { u[0] += cost; u[2] += 1; }
            if (priced) u[4] += 1; else if (thisMonth) { u[5] += l.path("prompt").asLong(0); u[6] += l.path("completion").asLong(0); }
        }
        // an entry with a cap whose month the caps' store holds and no line does yet (work still running on it): listed all the same (0.8.5)
        for (Map.Entry<String, ModelEntries.Entry> en : ModelEntries.all().entrySet()) {
            if (en.getValue() == null || byEntry.containsKey(en.getKey()) || Holds.entryCap(en.getValue()) < 0) continue;
            if (Holds.spentForEntry(store, en.getKey()) > 0) byEntry.put(en.getKey(), new double[15]);
        }
        ObjectNode out = M.createObjectNode();
        out.put("month", ym);
        for (Map.Entry<String, Map<String, double[]>> part : List.of(Map.entry("hosts", byHost), Map.entry("entries", byEntry))) {
            ArrayNode a = out.putArray(part.getKey());
            for (Map.Entry<String, double[]> e : part.getValue().entrySet()) {
                ObjectNode o = a.addObject(); o.put("name", e.getKey());
                o.put("month", Math.round(e.getValue()[0] * 100) / 100.0); o.put("all", Math.round(e.getValue()[1] * 100) / 100.0);
                o.put("runs_month", (int) e.getValue()[2]); o.put("runs_all", (int) e.getValue()[3]);
                if (e.getValue()[5] > 0) {   // runs at prices the entry did not state: counted apart, in tokens, never added into the dollars as nothing
                    o.put("unpriced_runs_month", (int) e.getValue()[4]); o.put("unpriced_runs_all", (int) e.getValue()[5]);
                    o.put("unpriced_sent_month", (long) e.getValue()[6]); o.put("unpriced_written_month", (long) e.getValue()[7]);
                }
                if (e.getValue()[9] > 0 || e.getValue()[10] > 0) { o.put("calls_month", Math.round(e.getValue()[8] * 100) / 100.0); o.put("calls_all", Math.round(e.getValue()[9] * 100) / 100.0); }
                if (e.getValue()[14] > 0) {   // calls outside a run at prices the entry did not state: in tokens, as such runs are
                    o.put("unpriced_calls_month", (int) e.getValue()[11]); o.put("unpriced_calls_all", (int) e.getValue()[14]);
                    o.put("unpriced_calls_sent_month", (long) e.getValue()[12]); o.put("unpriced_calls_written_month", (long) e.getValue()[13]);
                }
                ModelEntries.Entry en = part.getKey().equals("entries") ? ModelEntries.get(e.getKey()) : null;
                if (en != null && en.cap() > 0) { o.put("cap", en.cap()); if (!ModelEntries.capCounts(en)) o.put("cap_counts", false); }
                // an entry with a cap: beside the cap, what the cap counts against it this month (the caps' store, 0.8.5), rounded up as the
                // cap's sentences round it; the month's column stays the lines', and what they do not hold of the cap's figure (work still
                // running, work stopped before it finished) is said apart
                if (en != null && Holds.entryCap(en) >= 0) {
                    long spent = Holds.spentForEntry(store, en.name());
                    double capCounted = Math.ceil(spent / 10_000.0) / 100.0;
                    long unlisted = spent - Math.round(e.getValue()[0] * 1_000_000);   // in millionths: said from a cent, never from two roundings
                    o.put("cap_counted", capCounted);
                    if (unlisted >= 10_000) o.put("unlisted_month", Math.round(unlisted / 10_000.0) / 100.0);
                }
            }
        }
        // what the calls were for: the chat, the nightly work, research, quick answers, draft checks, translation, pictures, other work; a use with no line is left out
        ArrayNode uses = out.putArray("uses");
        for (Map.Entry<String, double[]> e : byUse.entrySet()) {
            if (e.getValue() == null) continue;
            double[] u = e.getValue();
            ObjectNode o = uses.addObject(); o.put("for", e.getKey());
            o.put("month", Math.round(u[0] * 100) / 100.0); o.put("all", Math.round(u[1] * 100) / 100.0);
            o.put("lines_month", (int) u[2]); o.put("lines_all", (int) u[3]);
            if (u[4] < u[3]) { o.put("unpriced_sent_month", (long) u[5]); o.put("unpriced_written_month", (long) u[6]); }
            if (u[4] == 0) o.put("priced", false);   // every line at prices no entry states: its dollars are not a sum anyone can use
        }
        return out;
    }

    /**
     * One row of the summary in words: the dollars and runs at list prices; the runs at prices the entry did not state, apart, with the
     * tokens counted this month; the cap, and that it counts nothing when the entry has no prices. "kimi: runs at prices the entry does not
     * state: 1 this month (695 tokens sent, 21 written), 1 in all; cap $0.05 a month, which counts nothing until the entry has prices".
     */
    /** Under a capped entry's month (the cap's own figure): what of it the ledger's lines do not hold yet (0.8.5). {0}: dollars. */
    static final String UNLISTED = "{0} of this month is not in the runs and calls counted here yet: work still running, or work that was stopped before it finished";
    /** Beside a capped entry's cap: what the cap counts against it this month (0.8.5). {0}: the cap, {1}: what it counts. */
    static final String CAP_COUNTED = "cap {0} a month, {1} counted against it";

    public static String rowSaid(JsonNode r, Chrome c) {
        int runsMonth = r.path("runs_month").asInt(), runsAll = r.path("runs_all").asInt(), freeMonth = r.path("unpriced_runs_month").asInt(), freeAll = r.path("unpriced_runs_all").asInt();
        boolean pricedCalls = r.has("calls_all"); int freeCallsAll = r.path("unpriced_calls_all").asInt();
        List<String> parts = new ArrayList<>();
        if (runsAll - freeAll > 0 || pricedCalls || (freeAll == 0 && freeCallsAll == 0)) parts.add(c.t(runsMonth - freeMonth == 1 ? "{0} this month ({1} run), {2} in all ({3})" : "{0} this month ({1} runs), {2} in all ({3})", dollars(r.path("month").asDouble()), runsMonth - freeMonth, dollars(r.path("all").asDouble()), runsAll - freeAll));
        if (pricedCalls) parts.add(c.t("of which outside a run: {0}", c.t("{0} this month, {1} in all", dollars(r.path("calls_month").asDouble()), dollars(r.path("calls_all").asDouble()))));
        if (freeAll > 0) parts.add(c.t("runs at prices the entry does not state: {0} this month ({1} tokens sent, {2} written), {3} in all", freeMonth, c.number(r.path("unpriced_sent_month").asLong()), c.number(r.path("unpriced_written_month").asLong()), freeAll));
        if (freeCallsAll > 0) parts.add(c.t("outside a run, at prices the entry does not state: {0} tokens sent, {1} written this month", c.number(r.path("unpriced_calls_sent_month").asLong()), c.number(r.path("unpriced_calls_written_month").asLong())));
        if (r.has("unlisted_month")) parts.add(c.t(UNLISTED, dollars(r.path("unlisted_month").asDouble())));
        String cap = !r.has("cap") ? "" : ", " + (r.has("cap_counted") ? c.t(CAP_COUNTED, dollars(r.path("cap").asDouble()), dollars(r.path("cap_counted").asDouble())) : c.t("cap {0} a month", dollars(r.path("cap").asDouble())))
                + (r.path("cap_counts").asBoolean(true) ? "" : c.t(", which counts nothing until the entry has prices"));
        return r.path("name").asText() + ": " + String.join("; ", parts) + cap;
    }

    /** What a use is called: the chat, the nightly work, research, quick answers, draft checks, translation, pictures, other work. */
    static String useSaid(String purpose, Chrome c) {
        return switch (purpose) {
            case SpendPurse.CHAT -> c.t("the chat");
            case SpendPurse.NIGHTLY -> c.t("the nightly work");
            case SpendPurse.RESEARCH -> c.t("research");
            case SpendPurse.ANSWER -> c.t("quick answers");
            case SpendPurse.VERIFY -> c.t("draft checks");
            case SpendPurse.TRANSLATION -> c.t("translation");
            case SpendPurse.PICTURE -> c.t("pictures");
            default -> c.t("other work");
        };
    }

    /** One use in words: "the chat: $0.30 this month, $0.60 in all"; the tokens at prices no entry states, apart. */
    public static String useRowSaid(JsonNode u, Chrome c) {
        List<String> parts = new ArrayList<>();
        if (u.path("priced").asBoolean(true)) parts.add(c.t("{0} this month, {1} in all", dollars(u.path("month").asDouble()), dollars(u.path("all").asDouble())));
        if (u.has("unpriced_sent_month")) parts.add(c.t("at prices the entry does not state: {0} tokens sent, {1} written this month", c.number(u.path("unpriced_sent_month").asLong()), c.number(u.path("unpriced_written_month").asLong())));
        return useSaid(u.path("for").asText(), c) + ": " + String.join("; ", parts);
    }

    /** "$0.13" or "13 cents"-free plain dollars with two places. */
    public static String dollars(double d) { return String.format(Locale.ROOT, "$%.2f", d); }
}
