package org.researchzosho.librarian;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.BooleanSupplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * What a person rules out, judged on the employer as well as the title. "Not defence" kept out titles that say Defence and showed a
 * security seeker three openings of a defence contractor and a UX seeker a defence boat maker (the measurement of 2026-11-27). A
 * keep-out that names a kind of employer (an industry, a sector, a kind of organisation) is now read against what the employer says
 * of itself in its own postings: the model reads those words once per employer and the answer is kept with the library's other facts
 * of the employer, with its day. An employer whose words do not say what it does is shown, said as not known, never kept out.
 */
final class CareerKind {

    private CareerKind() { }

    private static final ObjectMapper M = new ObjectMapper();

    /** The most employers one search asks the model about: each is one short request, kept for the library. */
    static final int ASK_MAX = 30;
    /** How long the model's reading of an employer stands before it is asked again: in days. */
    static final int KEEP_DAYS = 180;
    /** How much of an employer's own words the model reads: in characters. */
    static final int WORDS_MAX = 2400;

    /** What a keep-out is: a kind of employer, one company, a kind of work, or a word in a title. */
    static final List<String> ABOUT = List.of("employer", "company", "work", "title");

    /** The word a keep-out is kept under: "Not defence" and "defence" are one. */
    static String word(String keepOut) {
        String w = keepOut == null ? "" : keepOut.strip().toLowerCase(Locale.ROOT);
        w = w.replaceFirst("^(not|no|non|nothing in|nothing from|never)[\\s-]+", "").strip();
        return w.replaceAll("[.!]+$", "").strip();
    }

    /**
     * The keep-outs that name a kind of employer, by their word, as read before (no model here): those the model has not read yet count
     * as none until the next search reads them.
     */
    static List<String> kinds(LibraryStore store, Career.Seeker s) throws IOException {
        List<String> out = new ArrayList<>();
        for (JsonNode k : CareerSearch.profile(store, s).path("keep_out"))
            if (k.path("about").asText("").equals("employer")) { String w = word(k.path("text").asText("")); if (!w.isEmpty() && !out.contains(w)) out.add(w); }
        return out;
    }

    /** Has the model read the keep-outs not read yet, in one request: what each is. Returns the kinds of employer among all of them. */
    static List<String> readKeepOuts(LibraryStore store, Career.Seeker s) throws IOException {
        ObjectNode p = CareerSearch.profile(store, s);
        List<String> unread = new ArrayList<>();
        for (JsonNode k : p.path("keep_out")) if (!ABOUT.contains(k.path("about").asText(""))) unread.add(k.path("text").asText(""));
        if (!unread.isEmpty()) {
            Map<String, String> said = about(unread);
            if (!said.isEmpty()) {
                for (JsonNode k : p.path("keep_out")) { String a = said.get(k.path("text").asText("")); if (a != null && !k.has("about")) ((ObjectNode) k).put("about", a); }
                CareerSearch.save(store, s, p);
            }
        }
        return kinds(store, s);
    }

    /** What each of these keep-outs is, as the model reads them; an answer it did not give is left out. */
    static Map<String, String> about(List<String> keepOut) {
        Map<String, String> out = new LinkedHashMap<>();
        ArrayNode msgs = M.createArrayNode();
        StringBuilder list = new StringBuilder();
        for (String k : keepOut) list.append("- ").append(k).append('\n');
        msgs.addObject().put("role", "user").put("content",
                "A person looking for a job keeps these things out of the search. Say what each one is:\n"
                + "- \"employer\": a kind of employer, by what it does or who it works for: an industry, a sector, a kind of organisation "
                + "(\"defence\", \"tobacco\", \"gambling\", \"recruitment agencies\", \"startups\", \"consultancies\", \"oil and gas\").\n"
                + "- \"company\": one particular company or organisation, by its name.\n"
                + "- \"work\": a kind of work, a schedule, a condition or a kind of contract (\"night shifts\", \"on-call\", \"travel\", "
                + "\"not a permanent post\", \"unpaid trial work\").\n"
                + "- \"title\": a word of a job title (\"Sales\", \"Intern\").\n\n"
                + "Answer with one JSON object and nothing else, each thing as written below with what it is: {\"<the thing>\": \"employer\", ...}\n\n"
                + "THE THINGS KEPT OUT\n" + list);
        try {
            JsonNode j = CareerInterview.parseObject(Career.DRIVE.get().classify(msgs, 400));
            if (j != null) for (String k : keepOut) { String a = j.path(k).asText("").strip().toLowerCase(Locale.ROOT); if (ABOUT.contains(a)) out.put(k, a); }
        } catch (RuntimeException e) { /* not read this time: the next search asks again */ }
        return out;
    }

    /** What the model read of an employer against the kinds a person rules out: what it does, and for each kind yes, no or unknown. */
    record Told(String does, Map<String, String> kinds) { }

    /**
     * The employer's own words, as its postings give them: where it says who it is ("About us", "About Istari", "Who we are", "Horizon
     * Industries is a ..."), the sentences that say who its work is for (its clients, customers, contracts, whom it supports), and the
     * start and the end of a posting, where employers write of themselves; from at most three postings, at most {@value #WORDS_MAX}
     * characters in all. "" when the postings say nothing.
     */
    static String ownWords(String name, List<String> texts) {
        StringBuilder b = new StringBuilder();
        String first = name == null ? "" : name.strip().split("[\\s,(]+")[0];
        Pattern self = Pattern.compile("(?i)(\\babout (us|the company|the team|" + (first.isEmpty() ? "x" : Pattern.quote(first)) + ")\\b|\\bwho we are\\b|\\bour (company|mission|story)\\b|\\bcompany (description|overview)\\b|\\bwe are an?\\b|\\bfounded in\\b"
                + (first.length() < 3 ? "" : "|\\b" + Pattern.quote(first) + "\\b[^.]{0,40}?\\b(is|are|was|builds|develops|provides|helps|makes|designs|delivers|offers|creates|serves)\\b") + ")");
        Pattern whom = Pattern.compile("(?i)\\b(clients?|customers?|contracts?|contractor|stakeholders|in support of|supporting the|on behalf of|we serve|serving)\\b");
        int used = 0;
        for (String t : texts) {
            if (t == null || t.isBlank() || used >= 3) continue;
            String text = t.replaceAll("\\s+", " ").strip();
            List<String> parts = new ArrayList<>();
            parts.add(text.substring(0, Math.min(text.length(), 300)));
            Matcher m = self.matcher(text);
            if (m.find() && m.start() > 250) {
                String self0 = text.substring(m.start(), Math.min(text.length(), m.start() + 500));
                Matcher eo = BOILERPLATE.matcher(self0);
                parts.add(eo.find() ? self0.substring(0, eo.start()) : self0);   // up to the equal-opportunity text, which says nothing of it
            }
            for (String sentence : text.split("(?<=[.!?])\\s+")) if (whom.matcher(sentence).find() && sentence.length() < 400 && parts.stream().noneMatch(x -> x.contains(sentence))) { parts.add(sentence); if (parts.size() >= 5) break; }
            String end = text.length() > 600 ? text.substring(text.length() - 300) : "";
            if (!end.isEmpty() && !BOILERPLATE.matcher(end).find()) parts.add(end);   // the end, where employers write of themselves, unless it is the equal-opportunity text every posting ends with
            for (String part : parts) {
                if (b.length() + part.length() + 5 > WORDS_MAX) { part = part.substring(0, Math.max(0, WORDS_MAX - b.length() - 5)); }
                if (part.isBlank()) break;
                b.append(b.length() == 0 ? "" : "\n…\n").append(part);
            }
            used++;
            if (b.length() >= WORDS_MAX) break;
        }
        return b.toString();
    }

    /** The texts of an employer's openings, at most three: the ones the person would be shown first, then those where it says who it is. */
    static List<String> textsOf(String name, Map<String, ObjectNode> all, Map<String, String> texts, List<String> shownIds) {
        List<String> first = new ArrayList<>(), said = new ArrayList<>(), rest = new ArrayList<>();
        for (String id : shownIds) { String t = texts.getOrDefault(id, ""); if (!t.isBlank() && first.size() < 2) first.add(t); }
        String k = CareerSearch.key(name);
        for (ObjectNode o : all.values()) {
            if (shownIds.contains(o.path("id").asText(""))) continue;
            String listed = o.path("listed").asText("");
            if (!CareerSearch.key(listed.isEmpty() ? o.path("company").asText("") : listed).equals(k)) continue;
            String t = texts.getOrDefault(o.path("id").asText(""), "");
            if (t.isBlank()) continue;
            (SELF_HINT.matcher(t).find() ? said : rest).add(t);
            if (said.size() >= 3) break;
        }
        first.addAll(said); first.addAll(rest);
        return first.size() > 3 ? first.subList(0, 3) : first;
    }
    private static final Pattern BOILERPLATE = Pattern.compile("(?i)\\b(equal opportunity|veteran status|gender identity|sexual orientation|reasonable accommodations?|national origin)\\b");
    private static final Pattern SELF_HINT = Pattern.compile("(?i)\\b(about us|who we are|our company|company (description|overview)|our mission)\\b|^\\s*about\\s");

    /** Has the model read an employer's own words against the kinds ruled out; null when it gave no answer. */
    static Told ask(String name, String site, String words, List<String> kinds) {
        ArrayNode msgs = M.createArrayNode();
        StringBuilder ks = new StringBuilder();
        for (String k : kinds) ks.append("- ").append(k).append('\n');
        msgs.addObject().put("role", "user").put("content",
                "A person looking for a job rules out some kinds of employer. Below is what one employer says of itself in its job postings. "
                + "For each kind ruled out, answer \"yes\" when these words show the employer is of that kind or that its work is for that "
                + "kind of customer (a contractor for the armed forces is defence, and so is a job whose work they say is for the armed "
                + "forces), \"no\" when they say what the employer does and for whom and it is not of that kind, and \"unknown\" when they say "
                + "neither. Read only these words. Say in \"does\", in a few words taken from them, what the employer does and for whom; \"\" "
                + "when they do not say.\n\n"
                + "Answer with one JSON object and nothing else: {\"does\": \"...\", " + String.join(", ", kinds.stream().map(k -> "\"" + k.replace("\"", "") + "\": \"yes|no|unknown\"").toList()) + "}\n\n"
                + "THE KINDS RULED OUT\n" + ks + "\n"
                + "THE EMPLOYER: " + name + (site == null || site.isBlank() ? "" : " (" + site + ")") + "\n\n"
                + Fence.rule("the employer's postings") + "\n" + Fence.wrap("POSTINGS", words.isBlank() ? "(its postings say nothing of what it does)" : words));
        try {
            JsonNode j = CareerInterview.parseObject(Career.DRIVE.get().classify(msgs, 300));
            if (j == null) return null;
            Map<String, String> said = new LinkedHashMap<>();
            for (String k : kinds) { String a = j.path(k).asText("").strip().toLowerCase(Locale.ROOT); said.put(k, a.equals("yes") || a.equals("no") ? a : "unknown"); }
            if (words.isBlank()) said.replaceAll((k, v) -> "unknown");   // nothing to read: never a kind from the name alone
            return new Told(j.path("does").asText("").strip(), said);
        } catch (RuntimeException e) { return null; }
    }

    /** What is kept of an employer's kinds: for each kind word its answer, when it is fresh. */
    static Map<String, String> kept(ObjectNode employer) {
        Map<String, String> out = new LinkedHashMap<>();
        if (employer == null) return out;
        JsonNode k = employer.path("kinds");
        if (!CareerLookups.fresh(k.path("at").asText(""), KEEP_DAYS)) return out;
        for (Map.Entry<String, JsonNode> e : k.path("said").properties()) out.put(e.getKey(), e.getValue().asText(""));
        return out;
    }

    /** What the employer does, as its own words said it to the model; "" when not known. */
    static String does(ObjectNode employer) { return employer == null ? "" : employer.path("kinds").path("does").asText(""); }

    /** The kinds of those ruled out that an employer is: those the model answered yes. */
    static List<String> ruledOut(ObjectNode employer, List<String> kinds) {
        Map<String, String> k = kept(employer);
        List<String> out = new ArrayList<>();
        for (String w : kinds) if ("yes".equals(k.get(w))) out.add(w);
        return out;
    }

    /** Whether it is not known if an employer is of a kind ruled out: never read, or its words did not say. */
    static boolean unknown(ObjectNode employer, List<String> kinds) {
        if (kinds.isEmpty()) return false;
        Map<String, String> k = kept(employer);
        return kinds.stream().anyMatch(w -> !"no".equals(k.get(w)) && !"yes".equals(k.get(w)));
    }

    /** The employers whose openings were kept out for their kind, each with how many openings, in the view's order. */
    static Map<String, Integer> keptOut(CareerFind.View v) {
        Map<String, Integer> out = new LinkedHashMap<>();
        for (CareerFind.Row r : v.aside()) if (r.verdict().why().startsWith(CareerCut.KIND_OUT)) out.merge(employerOf(r), 1, Integer::sum);
        return out;
    }

    /** The employers whose openings are shown and whose kind is not known, against the kinds the person rules out. */
    static List<String> notKnown(LibraryStore store, Career.Seeker s, CareerFind.View v, List<String> kinds) {
        List<String> out = new ArrayList<>();
        if (kinds.isEmpty()) return out;
        ObjectNode all = CareerLookups.all(store);
        for (CareerFind.Row r : v.passing()) {
            String name = employerOf(r);
            if (out.contains(name)) continue;
            JsonNode e = all.get(CareerSearch.key(name));
            if (unknown(e instanceof ObjectNode o ? o : null, kinds)) out.add(name);
        }
        return out;
    }

    static String employerOf(CareerFind.Row r) {
        String listed = r.kept() == null ? "" : r.kept().path("listed").asText("");
        return listed.isEmpty() ? r.opening().company() : listed;
    }

    /** What a search's summary says of the kinds of employer ruled out: what was kept out and at which employers, and what is not known. "" when nothing is ruled out by kind. */
    static String said(LibraryStore store, Career.Seeker s, CareerFind.View v) throws IOException {
        List<String> kinds = kinds(store, s);
        if (kinds.isEmpty()) return "";
        StringBuilder b = new StringBuilder();
        Map<String, Integer> out = keptOut(v);
        int n = out.values().stream().mapToInt(Integer::intValue).sum();
        if (n > 0) b.append(n).append(n == 1 ? " opening" : " openings").append(" at ").append(out.size()).append(out.size() == 1 ? " employer" : " employers")
                .append(" of a kind you rule out (").append(String.join(", ", kinds)).append(n == 1 ? ") was" : ") were").append(" kept out: ").append(names(new ArrayList<>(out.keySet()), 8))
                .append(". To see one's openings, keep it in your list of employers.");
        List<String> unknown = notKnown(store, s, v, kinds);
        if (!unknown.isEmpty()) b.append(b.length() == 0 ? "" : " ").append("The library does not know what ").append(unknown.size() == 1 ? "one employer shown does (" : unknown.size() + " employers shown do (")
                .append(names(unknown, 8)).append("), so it could not tell whether ").append(unknown.size() == 1 ? "it is" : "they are").append(" of a kind you rule out.");
        return b.toString();
    }

    static String names(List<String> xs, int most) {
        if (xs.size() <= most) return Career.and(xs);
        return String.join(", ", xs.subList(0, most)) + " and " + (xs.size() - most) + " more";
    }

    /**
     * Has the model read, once each, the employers whose openings the person would be shown, against the kinds of employer they rule out:
     * at most {@value #ASK_MAX} in one search, nearest first; what it said is kept for the library. Returns how many it read.
     */
    static int tell(LibraryStore store, Career.Seeker s, CareerFind.View v, List<String> kinds, Map<String, ObjectNode> all, Map<String, String> texts, CareerFind.Progress p, BooleanSupplier stop) {
        if (kinds.isEmpty()) return 0;
        Map<String, List<String>> shown = new LinkedHashMap<>(), byEmployer = new LinkedHashMap<>();
        for (CareerFind.Row r : v.passing()) shown.computeIfAbsent(employerOf(r), k -> new ArrayList<>()).add(r.opening().id());
        for (Map.Entry<String, List<String>> e : shown.entrySet()) byEmployer.put(e.getKey(), textsOf(e.getKey(), all, texts, e.getValue()));
        Map<String, ObjectNode> listedAs = new LinkedHashMap<>();   // what the library's list keeps of each employer: a register's industry line, its own words, its card's
        try { for (ObjectNode c : CareerFind.companies(store, s)) listedAs.put(CareerSearch.key(c.path("name").asText("")), c); } catch (IOException ignored) { }
        int asked = 0;
        for (Map.Entry<String, List<String>> e : byEmployer.entrySet()) {
            if (stop.getAsBoolean() || asked >= ASK_MAX) break;
            String name = e.getKey();
            ObjectNode kept = CareerLookups.of(store, name);
            Map<String, String> had = kept(kept);
            if (kinds.stream().allMatch(had::containsKey)) continue;
            if (asked == 0 && p != null) p.at("Reading what the employers say of themselves against what you rule out");
            asked++;
            ObjectNode entry = listedAs.get(CareerSearch.key(name));
            String facts = entry == null ? "" : CareerCompanies.domainFacts(entry), words = ownWords(name, e.getValue());
            Told t = ask(name, kept == null ? "" : kept.path("site").asText(""), facts.isEmpty() ? words : facts + (words.isEmpty() ? "" : "\n…\n" + words), kinds);
            if (t == null) continue;
            CareerLookups.change(store, name, x -> {
                ObjectNode k = x.path("kinds").isObject() && CareerLookups.fresh(x.path("kinds").path("at").asText(""), KEEP_DAYS) ? (ObjectNode) x.get("kinds") : x.putObject("kinds");
                k.put("at", LocalDate.now().toString());
                if (!t.does().isEmpty() || !k.has("does")) k.put("does", t.does());
                ObjectNode said = k.path("said").isObject() ? (ObjectNode) k.get("said") : k.putObject("said");
                for (Map.Entry<String, String> w : t.kinds().entrySet()) said.put(w.getKey(), w.getValue());
            });
        }
        return asked;
    }
}
