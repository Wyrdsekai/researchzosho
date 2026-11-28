package org.researchzosho.librarian;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.researchzosho.librarian.CareerSources.Feed;
import org.researchzosho.librarian.CareerSources.Hit;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * How many people work at a company (docs/DESIGN_CAREER.md, the company's state): a want such as "not bigger than 200" is answered by
 * the company's record, never by the posting's words. A number is taken only when it is tied to the company's own website, since by name
 * alone a search finds namesakes: Wikidata, when the website it records is the same, and the company's own pages, the one checked
 * against the other ({@link #agreed}, since 2026-11-27); then the LinkedIn page for it, which a search result shows with the website
 * it names. Wikidata comes before the search since 0.8.4: both are tied to the site, and Wikidata costs no search. Each number keeps
 * its source and the day it was read.
 */
public final class CareerSize {
    private CareerSize() { }

    private static final ObjectMapper M = new ObjectMapper();

    /** A company's size: the fewest and the most people it may have, where the number came from, and the day it was read. */
    public record People(int low, int high, String source, String at) {
        /** "about 51 to 200 people", "about 2,400 people". */
        public String words() { return low == high ? "about " + String.format("%,d", low) + " people" : "about " + String.format("%,d", low) + " to " + String.format("%,d", high) + " people"; }
    }

    static final Pattern RANGE = Pattern.compile("(?i)(\\d{1,3}(?:,\\d{3})+|\\d+)\\s*(?:-|–|to)\\s*(\\d{1,3}(?:,\\d{3})+|\\d+)\\s*(?:\\+\\s*)?(?:employees|people|staff)");
    /**
     * A count of the whole company's people in its own words (2026-11-27): "employs over 47,000 people", "a team of 40 people", "more than
     * 16,000 employees", "200 people strong". A number before "people", "team members" or "engineers" alone is not one: the saved runs read
     * "helped more than 125,000 people refinance" (customers), "over 300 people joined" (volunteers), "over 50 team members ... came
     * together" (one patient's carers) and "Team of 3 engineers" (a résumé on a job board) as the company's size.
     */
    static final Pattern COUNT = Pattern.compile("(?i)(?:\\b(?:employs|employing|a (?:team|staff|workforce) of|team of|company of|staff of|workforce of|headcount(?: of)?|employees:)\\s*(?:over|more than|about|approximately|around|nearly|almost|some|~)?\\s*(\\d{1,3}(?:,\\d{3})+|\\d+)\\s*\\+?\\s*(?:full[- ]time\\s+)?(?:employees|people|staff|team members|colleagues)\\b"
            + "|\\b(?:over|more than|about|approximately|around|nearly|almost|our|its|with|has|have)\\s+(\\d{1,3}(?:,\\d{3})+|\\d+)\\s*\\+?\\s*(?:full[- ]time\\s+)?employees\\b"
            + "|(\\d{1,3}(?:,\\d{3})+|\\d+)\\s*\\+?\\s*(?:people|employees|staff)\\s+strong\\b)");
    static final Pattern BARE = Pattern.compile("(?i)(\\d{1,3}(?:,\\d{3})+|\\d+)\\s*\\+?\\s*(?:employees|team members)");

    /** A count the site's own pages give is not believed below a tenth or above ten times what Wikidata records for the same site. */
    static final int DISAGREE = 10;

    /**
     * What is kept of the site's own count and Wikidata's (2026-11-27): either alone when the other gave none; Wikidata's alone when the site's
     * is more than {@value #DISAGREE} times off it (a large company's site that says "3 people" somewhere, or a model maker's "155,000"); the
     * site's when the two overlap; else the range between them, its source naming both, so the page says where each number came from.
     */
    static People agreed(People own, People wd) {
        if (own == null) return wd;
        if (wd == null) return own;
        if ((long) own.high() * DISAGREE < wd.low() || (long) own.low() > (long) wd.high() * DISAGREE) return wd;
        if (own.low() <= wd.high() && wd.low() <= own.high()) return own;
        return new People(Math.min(own.low(), wd.low()), Math.max(own.high(), wd.high()), own.source() + " (" + String.format("%,d", own.low() == own.high() ? own.low() : own.high()) + ") and " + wd.source() + " (" + String.format("%,d", wd.low()) + ")", own.at());
    }

    /**
     * The company's website's host, its www dropped, from a whole address or from a host written alone ("https://www.acme.example/about" and
     * "acme.example" are both acme.example); "" when the company's site is not known. A site is kept and asked as this, never as a whole address:
     * a site kept as "https://acme.example/" was asked as "https://https://acme.example//about", which no site answers.
     */
    public static String site(String url) {
        String u = url == null ? "" : url.strip();
        if (u.isEmpty()) return "";
        String h = CareerSources.host(u.contains("://") ? u : "https://" + u);
        if (h.startsWith("www.")) h = h.substring(4);
        return h.contains(".") ? h : "";   // "LinkedIn" or "own website snippet" is no site
    }

    /**
     * The site to keep for an employer from an address someone else gave (the field's research names a website, and often gives the page it
     * read instead: a list of the town's data centres, an article): its host, when the address is a host alone or the host carries the
     * employer's name ({@link CareerPortals#carriesName}); "" otherwise, so the list's site never passes for the employer's own.
     */
    public static String ownSite(String company, String address) {
        String a = address == null ? "" : address.strip(), host = site(a);
        if (host.isEmpty()) return "";
        boolean bare = !a.contains("://") && !a.contains("/");
        return bare || CareerPortals.carriesName(host, company) ? host : "";
    }

    /** A host's registered domain, a two-part suffix kept whole: careers.acme.example is acme.example, and under com.au or co.uk the name before it is kept. */
    static String domain(String host) {
        String[] p = (host == null ? "" : host).split("\\.");
        if (p.length < 2) return host == null ? "" : host;
        String last2 = p[p.length - 2] + "." + p[p.length - 1];
        if (SourceClass.SECOND.contains(last2) && p.length >= 3) return p[p.length - 3] + "." + last2;
        return last2;
    }

    /**
     * The company's website, from where its openings were read when that was its own careers page, else found by a search for its name
     * and confirmed by the page linking the same hiring board; "" when nothing confirms a site. The search for its careers page comes
     * first, and the search for the name alone only when that one confirmed nothing (0.8.4: in the twelve searches measured on
     * 2026-11-26 the first held 70 of the 72 sites confirmed, the second 2 of 59 it was asked for).
     */
    public static String findSite(String company, Feed feed) {
        if (feed == null) return "";
        if (feed.kind().equals("jobposting") || feed.kind().equals("links")) return domain(site(feed.token()));
        Matcher m = Pattern.compile("careers page, (https?://\\S+)").matcher(feed.how());
        if (m.find()) return domain(site(m.group(1)));
        int[] tried = {0};
        String found = confirmed(company, CareerLookups.search(company + " careers jobs"), feed, tried);   // its careers page links its board; its front page seldom does
        if (found.isEmpty() && tried[0] < 4) found = confirmed(company, CareerLookups.search(company), feed, tried);
        return found;
    }

    /**
     * The site of the first page among the hits that links the same board, at most four pages read in all; "" when none does. A job board's
     * page about the company links its board too (2026-11-27: a remote-jobs board was kept as an employer's website, and its size read from
     * the job board's own pages): a page on a host that does not carry the company's name and shows a job board's marks
     * ({@link CareerPortals#jobBoard}) is not its site.
     */
    private static String confirmed(String company, List<Hit> hits, Feed feed, int[] tried) {
        for (Hit h : hits) {
            if (CareerSources.aggregator(h.url()) || CareerSources.host(h.url()).matches(".*(wikipedia|linkedin|crunchbase|pitchbook|zoominfo|x\\.com|twitter|facebook|youtube|github|glassdoor|indeed)\\..*") || tried[0] >= 4) continue;
            if (!CareerSources.boardsIn(h.url(), "").isEmpty()) continue;
            tried[0]++;
            String page = CareerSources.get(h.url());
            if (page == null) continue;
            boolean links = false;
            for (Feed f : CareerSources.boardsIn(page, "")) if (f.label().equals(feed.label())) { links = true; break; }
            if (!links) continue;
            if (!CareerPortals.carriesName(site(h.url()), company) && !CareerPortals.jobBoard(h.url(), page, company).isEmpty()) continue;   // a job board's page about it
            return domain(site(h.url()));   // the page links the same board: the company's own
        }
        return "";
    }

    /** The company's size, tied to its website {@code site} (a host, or a whole address reduced to its host); null when no source gives one. */
    public static People lookup(String company, String siteGiven) {
        String site = site(siteGiven);
        if (site.isEmpty()) return null;
        String today = LocalDate.now().toString();
        People wd = fromWikidata(company, site, today);   // free, tied to the site, and dated: asked first since 2026-11-27, as the check on what the site's own pages say
        People own = null;
        for (String path : List.of("/", "/about", "/company", "/about-us")) {   // the company's own pages: the job data for search engines, or the words
            String page = CareerSources.get("https://" + site + path);
            if (page == null) continue;
            own = fromOrganizationData(page, site, today);
            if (own == null) own = fromWords(CareerSources.plain(page.replaceAll("(?is)<(script|style)[^>]*>.*?</\\1>", "")), "its own site, " + site, today, true);
            if (own != null) break;
        }
        People both = agreed(own, wd);
        if (both != null) return both;
        for (Hit h : CareerLookups.search(company + " employees")) {   // the LinkedIn page for it, which a result shows with the website it names
            String host = CareerSources.host(h.url());
            if (host.endsWith("linkedin.com") && h.url().contains("/company/") && h.snippet().toLowerCase(Locale.ROOT).contains(site.toLowerCase(Locale.ROOT))) {
                People p = fromWords(h.snippet(), "its LinkedIn page", today, false);
                if (p != null) return p;
            }
            if (host.equals(site) || host.endsWith("." + site)) { People p = fromWords(h.snippet(), "its own site, " + site, today, false); if (p != null) return p; }
        }
        return null;
    }

    /** schema.org Organization data on a page: numberOfEmployees as a number or a range. */
    static People fromOrganizationData(String html, String site, String today) {
        Matcher m = Pattern.compile("(?is)<script[^>]+application/ld\\+json[^>]*>(.*?)</script>").matcher(html);
        while (m.find()) {
            try {
                JsonNode n = M.readTree(m.group(1).strip());
                JsonNode org = n.path("@type").asText("").equalsIgnoreCase("Organization") ? n : n.path("@graph").isArray() ? first(n.path("@graph")) : null;
                if (org == null || !org.has("numberOfEmployees")) continue;
                JsonNode e = org.get("numberOfEmployees");
                if (e.isNumber() || e.isTextual()) { int v = number(e.asText()); if (v > 0) return new People(v, v, "its own site, " + site, today); }
                int lo = number(e.path("minValue").asText("")), hi = number(e.path("maxValue").asText("")), v = number(e.path("value").asText(""));
                if (lo > 0 && hi >= lo) return new People(lo, hi, "its own site, " + site, today);
                if (v > 0) return new People(v, v, "its own site, " + site, today);
            } catch (Exception ignored) { }
        }
        return null;
    }

    private static JsonNode first(JsonNode graph) { for (JsonNode x : graph) if (x.path("@type").asText("").equalsIgnoreCase("Organization")) return x; return null; }

    /** A size in a page's or a snippet's words: a range "51-200 employees", or a count of the whole company ({@link #COUNT}); on a whole page only a phrase that says it. */
    static People fromWords(String text, String source, String today, boolean wholePage) {
        if (text == null) return null;
        Matcher r = RANGE.matcher(text);
        if (r.find()) { int lo = number(r.group(1)), hi = number(r.group(2)); if (lo > 0 && hi >= lo && hi < 10_000_000) return new People(lo, hi, source, today); }
        Matcher c = COUNT.matcher(text);
        if (c.find()) {
            String n = c.group(1) != null ? c.group(1) : c.group(2) != null ? c.group(2) : c.group(3);
            int v = number(n);
            if (v > 0 && v < 10_000_000) return new People(v, v, source, today);
        }
        if (!wholePage) { Matcher b = BARE.matcher(text); if (b.find()) { int v = number(b.group(1)); if (v > 0 && v < 10_000_000) return new People(v, v, source, today); } }
        return null;
    }

    /** Wikidata's count of employees (P1128) for the item whose official website (P856) is the company's site. */
    static People fromWikidata(String company, String site, String today) {
        try {
            String s = CareerSources.get("https://www.wikidata.org/w/api.php?action=wbsearchentities&format=json&language=en&type=item&limit=5&search=" + URLEncoder.encode(company, StandardCharsets.UTF_8));
            if (s == null) return null;
            for (JsonNode hit : M.readTree(s).path("search")) {
                String id = hit.path("id").asText("");
                if (id.isEmpty()) continue;
                String claims = CareerSources.get("https://www.wikidata.org/w/api.php?action=wbgetclaims&format=json&entity=" + id + "&property=P856");
                if (claims == null) continue;
                boolean same = false;
                for (JsonNode c : M.readTree(claims).path("claims").path("P856")) if (site(c.path("mainsnak").path("datavalue").path("value").asText("")).equalsIgnoreCase(site)) same = true;
                if (!same) continue;
                String counts = CareerSources.get("https://www.wikidata.org/w/api.php?action=wbgetclaims&format=json&entity=" + id + "&property=P1128");
                if (counts == null) return null;
                int best = 0; String when = "";
                for (JsonNode c : M.readTree(counts).path("claims").path("P1128")) {
                    int v = number(c.path("mainsnak").path("datavalue").path("value").path("amount").asText("").replace("+", ""));
                    String t = c.path("qualifiers").path("P585").path(0).path("datavalue").path("value").path("time").asText("");
                    if (v > 0 && t.compareTo(when) >= 0) { best = v; when = t; }
                }
                if (best > 0) return new People(best, best, "Wikidata" + (when.length() >= 5 ? ", as of " + when.substring(1, 5) : ""), today);
                return null;
            }
        } catch (Exception ignored) { }
        return null;
    }

    static int number(String s) { try { return Integer.parseInt((s == null ? "" : s).replace(",", "").replaceAll("\\..*$", "").strip()); } catch (NumberFormatException e) { return 0; } }
}
