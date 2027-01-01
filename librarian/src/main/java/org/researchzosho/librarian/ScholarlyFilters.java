package org.researchzosho.librarian;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.researchzosho.tools.OpenAccess;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Scholarly metadata filtering for library search without Lucene schema migration:
 * filters entries by {@code doi}, {@code venue}, {@code retraction} ({@code retracted} |
 * {@code not-retracted} | {@code unchecked}), and {@code oa_version} ({@code submittedVersion} |
 * {@code acceptedVersion} | {@code publishedVersion}).
 *
 * <p>Keeps {@code unchecked} strictly distinct from {@code not-retracted}: only DOIs explicitly
 * checked and recorded clean in {@code catalog/retractions.tsv} classify as {@code not-retracted}.
 */
public final class ScholarlyFilters {

    private ScholarlyFilters() { }

    public static final String RETRACTED = "retracted";
    public static final String NOT_RETRACTED = "not-retracted";
    public static final String UNCHECKED = "unchecked";
    public static final Set<String> RETRACTION_VALUES = Set.of(RETRACTED, NOT_RETRACTED, UNCHECKED);
    public static final Set<String> OA_VERSION_VALUES = Set.of(OpenAccess.SUBMITTED, OpenAccess.ACCEPTED, OpenAccess.PUBLISHED);

    /** Parsed scholarly filter criteria. Empty strings mean "unfiltered". */
    public record Filter(String doi, String venue, String retraction, String oaVersion) {
        public boolean active() {
            return !doi.isEmpty() || !venue.isEmpty() || !retraction.isEmpty() || !oaVersion.isEmpty();
        }
    }

    /** Scholarly metadata extracted for one library entry. */
    public record Meta(List<String> dois, String venue, String retraction, String oaVersion) {
        public void writeTo(ObjectNode out) {
            if (!dois.isEmpty()) out.put("doi", dois.get(0));
            if (!venue.isEmpty()) out.put("venue", venue);
            if (!retraction.isEmpty() && (!dois.isEmpty() || RETRACTED.equals(retraction))) out.put("retraction", retraction);
            if (!oaVersion.isEmpty()) out.put("oa_version", oaVersion);
        }
    }

    /** Parse and validate scholarly filter parameters from a protocol/MCP/HTTP args object. */
    public static Filter parse(JsonNode args) {
        if (args == null || args.isMissingNode()) return new Filter("", "", "", "");
        String rawDoi = args.path("doi").asText("").strip();
        String doi = rawDoi.isEmpty() ? "" : normalizeDoiFilter(rawDoi);
        String venue = args.path("venue").asText("").strip();
        String retraction = parseRetraction(args.path("retraction").asText("").strip());
        String oaVersion = parseOaVersion(args.path("oa_version").asText("").strip());
        return new Filter(doi, venue, retraction, oaVersion);
    }

    static String normalizeDoiFilter(String raw) {
        String s = OpenAccess.normalizeDoi(raw);
        if (!s.isEmpty()) return s.toLowerCase(Locale.ROOT);
        // Allow partial DOI prefix filters (e.g. "10.1038/") cleanly
        String stripped = raw.strip().replaceFirst("(?i)^https?://(?:dx\\.)?doi\\.org/", "").replaceFirst("(?i)^doi:\\s*", "");
        return stripped.toLowerCase(Locale.ROOT);
    }

    public static String parseRetraction(String raw) {
        if (raw == null || raw.isBlank()) return "";
        String norm = raw.strip().toLowerCase(Locale.ROOT).replace('_', '-');
        if (!RETRACTION_VALUES.contains(norm)) {
            throw ProtocolError.invalidArgs("retraction must be retracted, not-retracted, or unchecked.");
        }
        return norm;
    }

    public static String parseOaVersion(String raw) {
        if (raw == null || raw.isBlank()) return "";
        String norm = OpenAccess.normalizeVersion(raw);
        if (norm.isEmpty()) {
            throw ProtocolError.invalidArgs("oa_version must be submittedVersion, acceptedVersion, or publishedVersion.");
        }
        return norm;
    }

    /** Snapshot of {@code catalog/retractions.tsv} plus raw-capture metadata index for one search call. */
    public static final class Context {
        private final LibraryStore store;
        private final Map<String, String> retractions;      // lowercase doi -> latest notice type ("" = checked clean)
        private final Map<String, Path> rawByLocator;       // normalized url -> raw file
        private final Map<String, Meta> cache = new HashMap<>();

        Context(LibraryStore store, Map<String, String> retractions, Map<String, Path> rawByLocator) {
            this.store = store;
            this.retractions = retractions;
            this.rawByLocator = rawByLocator;
        }

        public static Context load(LibraryStore store) {
            Map<String, String> retr = new HashMap<>();
            Path rf = Retractions.file(store);
            if (Files.isRegularFile(rf)) {
                try {
                    for (String line : Files.readAllLines(rf, StandardCharsets.UTF_8)) {
                        String[] p = line.split("\t", -1);
                        if (p.length >= 2 && !p[0].isBlank()) {
                            String d = OpenAccess.normalizeDoi(p[0]);
                            if (!d.isEmpty()) retr.put(d.toLowerCase(Locale.ROOT), p.length > 2 ? p[2].strip() : "");
                        }
                    }
                } catch (IOException ignored) { }
            }
            Map<String, Path> byLoc = new HashMap<>();
            try {
                if (Files.isDirectory(store.rawDir())) {
                    try (var s = Files.list(store.rawDir())) {
                        for (Path p : s.toList()) {
                            if (!p.toString().endsWith(".md")) continue;
                            String u = RawCapture.field(p, "url");
                            if (!u.isEmpty()) byLoc.putIfAbsent(normLocator(u), p);
                        }
                    }
                }
            } catch (IOException ignored) { }
            return new Context(store, retr, byLoc);
        }

        /** Compute scholarly metadata for one hit ({@code kind} = finding | raw | investigation | article). */
        public Meta metaOf(String kind, String id) {
            return cache.computeIfAbsent(kind + ":" + id, k -> computeMeta(kind, id));
        }

        /** Whether {@code hit} satisfies every active criterion in {@code filter}. */
        public boolean matches(String kind, String id, Filter filter) {
            if (!filter.active()) return true;
            Meta m = metaOf(kind, id);
            if (!filter.doi().isEmpty()) {
                boolean hit = false;
                for (String d : m.dois()) {
                    String low = d.toLowerCase(Locale.ROOT);
                    if (low.equals(filter.doi()) || low.startsWith(filter.doi())) { hit = true; break; }
                }
                if (!hit) return false;
            }
            if (!filter.venue().isEmpty()) {
                if (m.venue().isEmpty() || !m.venue().toLowerCase(Locale.ROOT).contains(filter.venue().toLowerCase(Locale.ROOT))) {
                    return false;
                }
            }
            if (!filter.retraction().isEmpty()) {
                if (!filter.retraction().equals(m.retraction())) return false;
            }
            if (!filter.oaVersion().isEmpty()) {
                if (!filter.oaVersion().equals(m.oaVersion())) return false;
            }
            return true;
        }

        private Meta computeMeta(String kind, String id) {
            return switch (kind == null ? "" : kind) {
                case "raw" -> metaForRaw(store.rawDir().resolve(id));
                case "finding" -> metaForFinding(id);
                case "investigation" -> metaForInvestigation(id);
                default -> new Meta(List.of(), "", UNCHECKED, "");
            };
        }

        private Meta metaForRaw(Path p) {
            if (p == null || !Files.isRegularFile(p)) return new Meta(List.of(), "", UNCHECKED, "");
            Set<String> dois = new LinkedHashSet<>();
            String fieldDoi = OpenAccess.normalizeDoi(RawCapture.field(p, "doi"));
            if (!fieldDoi.isEmpty()) dois.add(fieldDoi);
            String url = RawCapture.field(p, "url");
            String urlId = Citations.identify(url);
            if (urlId != null && urlId.startsWith("doi:")) {
                String n = OpenAccess.normalizeDoi(urlId.substring(4));
                if (!n.isEmpty()) dois.add(n);
            }
            String venue = RawCapture.field(p, "venue");
            String oaVer = OpenAccess.normalizeVersion(RawCapture.field(p, "oa_version"));
            return new Meta(List.copyOf(dois), venue, retractionFor(dois, false), oaVer);
        }

        private Meta metaForFinding(String id) {
            try {
                Finding f = store.finding(id);
                if (f == null) return new Meta(List.of(), "", UNCHECKED, "");
                Set<String> dois = new LinkedHashSet<>();
                StringBuilder venues = new StringBuilder();
                String oaVer = "";
                for (Finding.Source s : f.sources()) {
                    String ident = Citations.identify(s.locator());
                    if (ident != null && ident.startsWith("doi:")) {
                        String n = OpenAccess.normalizeDoi(ident.substring(4));
                        if (!n.isEmpty()) dois.add(n);
                    }
                    if (s.edition() != null && !s.edition().isBlank()) {
                        appendVenue(venues, s.edition());
                    }
                    Path raw = rawByLocator.get(normLocator(s.locator()));
                    if (raw != null) {
                        Meta rm = metaForRaw(raw);
                        dois.addAll(rm.dois());
                        appendVenue(venues, rm.venue());
                        if (oaVer.isEmpty()) oaVer = rm.oaVersion();
                    }
                }
                boolean retractedNote = f.notes().stream().anyMatch(n -> RETRACTED.equalsIgnoreCase(n.kind()));
                return new Meta(List.copyOf(dois), venues.toString(), retractionFor(dois, retractedNote), oaVer);
            } catch (IOException e) {
                return new Meta(List.of(), "", UNCHECKED, "");
            }
        }

        private Meta metaForInvestigation(String id) {
            try {
                Investigation inv = store.investigation(id);
                if (inv == null) return new Meta(List.of(), "", UNCHECKED, "");
                Set<String> dois = new LinkedHashSet<>();
                StringBuilder venues = new StringBuilder();
                String oaVer = "";
                for (String u : Acquisitions.urls(inv.body())) {
                    String ident = Citations.identify(u);
                    if (ident != null && ident.startsWith("doi:")) {
                        String n = OpenAccess.normalizeDoi(ident.substring(4));
                        if (!n.isEmpty()) dois.add(n);
                    }
                    Path raw = rawByLocator.get(normLocator(u));
                    if (raw != null) {
                        Meta rm = metaForRaw(raw);
                        dois.addAll(rm.dois());
                        appendVenue(venues, rm.venue());
                        if (oaVer.isEmpty()) oaVer = rm.oaVersion();
                    }
                }
                return new Meta(List.copyOf(dois), venues.toString(), retractionFor(dois, false), oaVer);
            } catch (IOException e) {
                return new Meta(List.of(), "", UNCHECKED, "");
            }
        }

        private String retractionFor(Set<String> dois, boolean retractedNote) {
            if (retractedNote) return RETRACTED;
            if (dois.isEmpty()) return UNCHECKED;
            boolean anyCheckedClean = false;
            boolean anyUnchecked = false;
            for (String d : dois) {
                String key = d.toLowerCase(Locale.ROOT);
                if (!retractions.containsKey(key)) {
                    anyUnchecked = true;
                } else {
                    String type = retractions.get(key);
                    if (Retractions.retracts(type)) return RETRACTED;
                    anyCheckedClean = true;
                }
            }
            // Only classify as not-retracted when every known DOI on the entry was checked and found clean.
            if (anyCheckedClean && !anyUnchecked) return NOT_RETRACTED;
            return UNCHECKED;
        }

        private static void appendVenue(StringBuilder sb, String v) {
            if (v == null || v.isBlank()) return;
            String clean = v.strip();
            if (sb.indexOf(clean) >= 0) return;
            if (!sb.isEmpty()) sb.append("; ");
            sb.append(clean);
        }

        /**
         * Metadata-only browse when {@code query} is omitted and at least one scholarly filter is active.
         * Respects {@link HeldBack#ordinary(LibraryStore)}, {@code kinds}, and {@code subject}.
         */
        public List<LibrarianIndex.Hit> browse(Filter filter, Set<String> kinds, String subject, int limit) throws IOException {
            List<LibrarianIndex.Hit> out = new ArrayList<>();
            HeldBack.Reader held = HeldBack.ordinary(store);
            boolean wantFindings = kinds == null || kinds.contains("finding");
            boolean wantInvestigations = kinds == null || kinds.contains("investigation");
            boolean wantRaw = kinds == null || kinds.contains("raw");

            if (wantInvestigations && Files.isDirectory(store.investigationsDir())) {
                try (var s = Files.list(store.investigationsDir())) {
                    List<Path> invs = s.filter(p -> p.toString().endsWith(".md"))
                            .sorted((a, b) -> b.getFileName().toString().compareTo(a.getFileName().toString())).toList();
                    for (Path p : invs) {
                        if (out.size() >= limit) break;
                        Investigation inv;
                        try { inv = Investigation.parse(Files.readString(p, StandardCharsets.UTF_8)); }
                        catch (Exception ignored) { continue; }
                        if (!held.report(inv.id())) continue;
                        if (!matches("investigation", inv.id(), filter)) continue;
                        if (subject != null && !subject.isBlank() && !matchesSubject(inv.id(), "investigation", subject)) continue;
                        out.add(new LibrarianIndex.Hit(inv.id(), "investigation", inv.state().name(), inv.title(), 1.0f, Acquisitions.compress(inv.body(), 240)));
                    }
                }
            }
            if (wantFindings) {
                for (Finding f : held.claims(store.scanFindings().findings())) {
                    if (out.size() >= limit) break;
                    if (!matches("finding", f.id(), filter)) continue;
                    if (subject != null && !subject.isBlank() && !matchesSubject(f.id(), "finding", subject)) continue;
                    out.add(new LibrarianIndex.Hit(f.id(), "finding", f.state().name(), f.title(), 1.0f, Acquisitions.compress(f.body(), 240)));
                }
            }
            if (wantRaw && Files.isDirectory(store.rawDir())) {
                try (var s = Files.list(store.rawDir())) {
                    List<Path> raws = s.filter(p -> p.toString().endsWith(".md")).sorted((a, b) -> b.getFileName().toString().compareTo(a.getFileName().toString())).toList();
                    for (Path p : raws) {
                        if (out.size() >= limit) break;
                        String name = p.getFileName().toString();
                        if (!held.page(name)) continue;
                        if (!matches("raw", name, filter)) continue;
                        if (subject != null && !subject.isBlank()) continue;
                        String title = RawCapture.field(p, "title");
                        String url = RawCapture.field(p, "url");
                        out.add(new LibrarianIndex.Hit(name, "raw", "captured", title.isEmpty() ? url : title, 1.0f, url));
                    }
                }
            }
            return out;
        }

        private boolean matchesSubject(String id, String kind, String subject) {
            try {
                if ("finding".equals(kind)) {
                    Finding f = store.finding(id);
                    if (f == null) return false;
                    for (String sub : f.subjects()) if (sub.equals(subject) || sub.startsWith(subject + "--")) return true;
                } else if ("investigation".equals(kind)) {
                    Investigation inv = store.investigation(id);
                    if (inv == null) return false;
                    for (String fid : inv.findings()) {
                        Finding f = store.finding(fid);
                        if (f != null) for (String sub : f.subjects()) if (sub.equals(subject) || sub.startsWith(subject + "--")) return true;
                    }
                }
            } catch (IOException ignored) { }
            return false;
        }

        private static String normLocator(String u) {
            return u == null ? "" : u.strip().replaceFirst("^http://", "https://").replaceAll("/+$", "").toLowerCase(Locale.ROOT);
        }
    }
}
