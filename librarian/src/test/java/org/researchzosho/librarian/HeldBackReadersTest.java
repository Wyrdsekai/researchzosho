package org.researchzosho.librarian;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What keeps {@link HeldBack} the one check, in the manner of the check at the request ({@code OutboundTest}): the sources are read, and a
 * file that reads reports, claims, saved pages, the open questions, the search log, the looked-and-found-nothing record or the log of
 * changes goes through the check, or stands on the list below with the reason it gives nothing held back to anyone but the person. A reader
 * added later that does neither fails here until it is brought in. The person's own reader ({@link HeldBack#person}) is used only where the
 * person opens an item directly.
 */
class HeldBackReadersTest {

    static Path src() { return Files.exists(Path.of("src")) ? Path.of("src") : Path.of("librarian/src"); }

    static List<Path> javaSources() throws IOException {
        try (Stream<Path> s = Files.walk(src().resolve("main").resolve("java"))) { return s.filter(p -> p.toString().endsWith(".java")).sorted().toList(); }
    }

    static String name(Path p) { return src().resolve("main").resolve("java").relativize(p).toString().replace('\\', '/').replaceFirst("^org/researchzosho/", ""); }

    /** What reads the library's items: reports, claims, saved pages and pictures, the open questions, the search log, the looked record, the log of changes. */
    static final Pattern READS = Pattern.compile("investigationsDir\\(\\)|\\.investigation\\(|Investigation\\.parse\\(|scanFindings\\(\\)|findingsDir\\(\\)|\\.finding\\(|findingByCode\\("
            + "|Finding\\.parse\\(|rawDir\\(\\)|RawCapture\\.read\\(|RawCapture\\.find\\(|frontierFile\\(\\)|Frontier\\.read\\(|SearchLog\\.(?:all|about)\\(|Looked\\.(?:all|about)\\(|Changes\\.(?:since|tail)\\(");

    /** What going through the check is: the file asks {@link HeldBack}. */
    static final Pattern CHECKS = Pattern.compile("\\bHeldBack\\.");

    /** The files that read and hand nothing held back to a model, another program or out of the library, each with why. */
    static final Map<String, String> REVIEWED = Map.ofEntries(
            Map.entry("librarian/Bibliography.java", "the command line's references of the ids the person types: the person, directly"),
            Map.entry("librarian/Citations.java", "the record of a page a claim or a run already cites, to name its edition"),
            Map.entry("librarian/CiteCheck.java", "a run's cite-check reads the pages its own references cite"),
            Map.entry("librarian/CodeTool.java", "repositories cloned under raw/repos; what a run lets in does not change a clone"),
            Map.entry("librarian/CodeZaiku.java", "repositories cloned under raw/repos; what a run lets in does not change a clone"),
            Map.entry("librarian/CodeZaikuTools.java", "repositories cloned under raw/repos; what a run lets in does not change a clone"),
            Map.entry("librarian/Collection.java", "a picture collection's own entries, by the ids its job kept"),
            Map.entry("librarian/ComicTranslation.java", "the comic the person gave, by its own file"),
            Map.entry("librarian/Conversations.java", "compares the questions it files with the open ones, to file each once"),
            Map.entry("librarian/Drafts.java", "compares the questions it files with the open ones, to file each once"),
            Map.entry("librarian/Meetings.java", "compares the questions it files with the open ones, to file each once"),
            Map.entry("librarian/Items.java", "the list file of a list the person shelved"),
            Map.entry("librarian/Corpus.java", "the person's own documents: their copies, and the claims marked changed when a file changes"),
            Map.entry("librarian/dna/PodcastDna.java", "the transcripts of podcasts the person follows, which no content check lets anything into"),
            Map.entry("librarian/DocPictures.java", "a document's pictures, through Images.onShelves, which leaves held pictures out"),
            Map.entry("librarian/Editions.java", "the edition of a page a claim already cites"),
            Map.entry("librarian/Independence.java", "whether two sources of one claim are copies of one text: counted, nothing handed on"),
            Map.entry("librarian/OneSource.java", "the one source of a claim its caller already holds"),
            Map.entry("librarian/EncryptionWords.java", "a conversion's finding (the word only), not a claim of the library"),
            Map.entry("librarian/PersonEncryption.java", "a conversion's finding (the word only), not a claim of the library"),
            Map.entry("librarian/ServiceEncryption.java", "a conversion's finding (the word only), not a claim of the library"),
            Map.entry("librarian/Export.java", "a report by its id for the person (the download on its page, the command line); the protocol's export checks before it calls"),
            Map.entry("librarian/FamilyAccount.java", "genealogy's own intake: a family's account against the claims it writes"),
            Map.entry("librarian/FamilyNameHistory.java", "genealogy's own intake: a name's history against the claims it writes"),
            Map.entry("librarian/FamilyReset.java", "takes genealogy's own work back"),
            Map.entry("librarian/FamilyDoubts.java", "reads by id the claims of genealogy's view (FamilyPeople.view), which leaves held claims out"),
            Map.entry("librarian/FamilyFolder.java", "reads by id the claims of genealogy's view (FamilyPeople.view), which leaves held claims out"),
            Map.entry("librarian/FamilyHouses.java", "reads by id the claims of genealogy's view (FamilyPeople.view), which leaves held claims out"),
            Map.entry("librarian/FamilyKin.java", "a path of kin through the claims of genealogy's view (FamilyPeople.view), which leaves held claims out"),
            Map.entry("librarian/FamilyMentions.java", "reads by id the claims of genealogy's view (FamilyPeople.view), which leaves held claims out"),
            Map.entry("librarian/FamilyNamePages.java", "reads by id the claims of genealogy's view (FamilyPeople.view), which leaves held claims out"),
            Map.entry("librarian/FamilySummary.java", "reads by id the claims of genealogy's view (FamilyPeople.view), which leaves held claims out"),
            Map.entry("librarian/Fields.java", "the fields ledger: which runs were of a field"),
            Map.entry("librarian/FindingsCache.java", "the store's cache of the claims shelf"),
            Map.entry("librarian/Frontier.java", "the open questions' own file"),
            Map.entry("librarian/GoAhead.java", "whether a path lies under raw/"),
            Map.entry("librarian/IndexRewrites.java", "rewrites the search index's rows"),
            Map.entry("librarian/RawCapture.java", "the saved pages' own files"),
            Map.entry("librarian/Removal.java", "removes a report with its claims and pages: it must find every one"),
            Map.entry("librarian/Repairs.java", "finds saved pages kept as unreadable binary, to repair them"),
            Map.entry("librarian/ReportStanding.java", "the review's record of a report's standing"),
            Map.entry("librarian/Repos.java", "repositories cloned under raw/repos"),
            Map.entry("librarian/RetrievalBench.java", "a measurement the owner runs by hand on their own library"),
            Map.entry("librarian/Shelving.java", "a page the person adds by its address: their own act"),
            Map.entry("librarian/Translate.java", "a report by its id, for its page (the person) or for library_get, which checks first"),
            Map.entry("librarian/Translation.java", "a file the person gave, by its own file"),
            Map.entry("librarian/UncheckedPages.java", "the pages kept before the page check could run, for the check to read again"),
            Map.entry("tools/Podcasts.java", "a podcast's transcript saved by its address, which the content check does not change"));

    /** The files where the person opens an item directly, and may be given what is held back. */
    static final Set<String> PERSON = Set.of(
            "librarian/HeldBack.java",                // where it is made
            "librarian/Remote.java",                  // library_get and library_read at this computer's own command line
            "librarian/ChatCommands.java");           // /read, for the person (HeldBack.direct): shown to them, one line kept for the model

    /** The files that read the library's items and are neither checked nor listed; empty when every reader is accounted for. */
    static List<String> unaccounted(Map<String, String> sources, Map<String, String> reviewed) {
        List<String> out = new ArrayList<>();
        for (var e : sources.entrySet()) if (READS.matcher(e.getValue()).find() && !CHECKS.matcher(e.getValue()).find() && !reviewed.containsKey(e.getKey())) out.add(e.getKey());
        return out;
    }

    static Map<String, String> sources() throws IOException {
        Map<String, String> out = new TreeMap<>();
        for (Path p : javaSources()) out.put(name(p), Files.readString(p));
        return out;
    }

    @Test
    void everyReaderOfTheLibrarysItemsGoesThroughTheCheckOrIsListedWithItsReason() throws IOException {
        Map<String, String> src = sources();
        int readers = 0, checked = 0;
        for (String s : src.values()) if (READS.matcher(s).find()) { readers++; if (CHECKS.matcher(s).find()) checked++; }
        assertTrue(readers > 90 && checked > 50, "the sources were read: " + readers + " readers, " + checked + " through the check");
        assertEquals(List.of(), unaccounted(src, REVIEWED), "a file reads the library's items without asking HeldBack: bring it through the check, or list it here with why it hands nothing held back on");
        Set<String> stale = new TreeSet<>();
        for (String f : REVIEWED.keySet()) { String s = src.get(f); if (s == null || !READS.matcher(s).find() || CHECKS.matcher(s).find()) stale.add(f); }
        assertEquals(Set.of(), stale, "a listed file no longer reads, or now asks HeldBack: take it off the list");
    }

    @Test
    void aReaderAddedLaterThatSkipsTheCheckFails() {
        Map<String, String> src = Map.of("librarian/NewShelfPage.java", "class NewShelfPage { String all(LibraryStore store) { return store.scanFindings().findings().toString(); } }",
                "librarian/NewCheckedPage.java", "class NewCheckedPage { Object all(LibraryStore store) { return HeldBack.ordinary(store).claims(store.scanFindings().findings()); } }");
        assertEquals(List.of("librarian/NewShelfPage.java"), unaccounted(src, REVIEWED), "the reader that skips the check is caught, the one that asks it is not");
    }

    @Test
    void onlyThePersonsOwnSurfacesAreGivenEverything() throws IOException {
        Set<String> uses = new TreeSet<>();
        for (var e : sources().entrySet()) if (e.getValue().contains("HeldBack.person(") || e.getValue().contains(" person(LibraryStore")) uses.add(e.getKey());
        assertEquals(new TreeSet<>(PERSON), uses, "HeldBack.person gives everything held back: only where the person opens an item directly");
    }
}
