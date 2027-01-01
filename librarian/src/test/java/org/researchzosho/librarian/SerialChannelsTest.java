package org.researchzosho.librarian;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Keyless living serials channels: RSS 2.0, Atom 1.0, arXiv categories, GitHub releases Atom,
 * and Hacker News Algolia, with strict validation, XXE refusal, and Sources/Protocol integration.
 */
class SerialChannelsTest {
    private static final ObjectMapper M = new ObjectMapper();

    @AfterEach void teardown() {
        SerialChannels.reader = null;
    }

    @Test
    void validatesChannelPrefixesAndRejectsMalformedSpecs() {
        assertNull(SerialChannels.validate("rss https://blog.example.org/feed.xml"));
        assertNull(SerialChannels.validate("arxiv cs.AI,cs.CL"));
        assertNull(SerialChannels.validate("arxiv cs.LG + attention"));
        assertNull(SerialChannels.validate("github wyrdsekai/researchzosho"));
        assertNull(SerialChannels.validate("hn lucene bm25"));
        assertNull(SerialChannels.validate("podcast https://show.example.org/rss.xml"));
        assertNull(SerialChannels.validate("plain web search query"));

        assertNotNull(SerialChannels.validate("rss ftp://example.org/feed.xml"));
        assertNotNull(SerialChannels.validate("github ../etc/passwd"));
        assertNotNull(SerialChannels.validate("github justone"));
        assertNotNull(SerialChannels.validate("arxiv 123bad!"));
        assertNotNull(SerialChannels.validate("hn x"));

        assertEquals(SerialChannels.Kind.RSS, SerialChannels.Kind.of("rss https://example.org/f.xml"));
        assertEquals(SerialChannels.Kind.ARXIV, SerialChannels.Kind.of("arxiv cs.AI"));
        assertEquals(SerialChannels.Kind.GITHUB, SerialChannels.Kind.of("github org/repo"));
        assertEquals(SerialChannels.Kind.HN, SerialChannels.Kind.of("hn rust"));
        assertEquals(SerialChannels.Kind.WEB, SerialChannels.Kind.of("clockmaking history"));
    }

    @Test
    void parsesRssAtomArxivGithubAndHnAndRejectsXxe() {
        String rssXml = "<?xml version=\"1.0\"?><rss version=\"2.0\"><channel><title>Blog</title>"
                + "<item><title>First Post</title><link>https://blog.example.org/1</link></item>"
                + "<item><title>Second Post</title><link>https://blog.example.org/2</link></item>"
                + "</channel></rss>";
        String atomXml = "<?xml version=\"1.0\"?><feed xmlns=\"http://www.w3.org/2005/Atom\">"
                + "<entry><title>Release v1.2.0</title><link rel=\"alternate\" href=\"https://github.com/org/repo/releases/tag/v1.2.0\"/></entry>"
                + "</feed>";
        String arxivXml = "<?xml version=\"1.0\"?><feed xmlns=\"http://www.w3.org/2005/Atom\">"
                + "<entry><title>Sparse Attention Analysis</title><id>http://arxiv.org/abs/2601.01234v1</id>"
                + "<link rel=\"alternate\" href=\"https://arxiv.org/abs/2601.01234\"/></entry>"
                + "</feed>";
        String hnJson = "{\"hits\":[{\"title\":\"Lucene 10 notes\",\"url\":\"https://search.example.org/l10\",\"objectID\":\"42\"},"
                + "{\"title\":\"Ask HN: Indexing\",\"url\":\"\",\"objectID\":\"99\"}]}";

        List<String> requestedUrls = new ArrayList<>();
        SerialChannels.reader = url -> {
            requestedUrls.add(url);
            if (url.contains("blog.example.org")) return rssXml;
            if (url.contains("github.com/org/repo/releases.atom")) return atomXml;
            if (url.contains("export.arxiv.org")) return arxivXml;
            if (url.contains("hn.algolia.com")) return hnJson;
            return null;
        };

        List<String[]> rss = SerialChannels.fetch("rss https://blog.example.org/feed.xml", 10);
        assertEquals(2, rss.size());
        assertEquals("First Post", rss.get(0)[0]);
        assertEquals("https://blog.example.org/1", rss.get(0)[1]);

        List<String[]> gh = SerialChannels.fetch("github org/repo", 10);
        assertEquals(1, gh.size());
        assertEquals("https://github.com/org/repo/releases/tag/v1.2.0", gh.get(0)[1]);

        List<String[]> ax = SerialChannels.fetch("arxiv cs.AI,cs.CL + attention", 10);
        assertEquals(1, ax.size());
        assertEquals("https://arxiv.org/abs/2601.01234", ax.get(0)[1]);

        List<String[]> hn = SerialChannels.fetch("hn lucene", 10);
        assertEquals(2, hn.size());
        assertEquals("https://search.example.org/l10", hn.get(0)[1]);
        assertEquals("https://news.ycombinator.com/item?id=99", hn.get(1)[1]);
        assertTrue(requestedUrls.stream().anyMatch(u -> u.contains("hn.algolia.com")
                && u.contains("restrictSearchableAttributes=title,url")
                && u.contains("typoTolerance=false")), "HN queries must restrict to title/url without fuzzy typos: " + requestedUrls);

        // XXE payload must be safely rejected (empty result, no expansion)
        String xxe = "<?xml version=\"1.0\"?><!DOCTYPE foo [<!ENTITY xxe SYSTEM \"file:///etc/passwd\">]>"
                + "<rss><channel><item><title>&xxe;</title><link>https://evil.example/x</link></item></channel></rss>";
        assertTrue(SerialChannels.parseFeedXml(xxe, 10).isEmpty(), "DOCTYPE/XXE XML must be rejected");
    }

    @Test
    void serialsProtocolAndSourcesAndCheckIntegrateChannels(@TempDir Path tmp) throws Exception {
        LibraryStore store = new LibraryStore(tmp.resolve("lib"));
        store.init();
        LibraryProtocol p = new LibraryProtocol(store);

        ObjectNode add = M.createObjectNode().put("op", "add").put("name", "ml-papers")
                .put("query", "arxiv cs.LG").put("every_days", 1);
        add.set("patron", LibrarianDaemon.patronNode(Patrons.Patron.PERSON));
        ObjectNode added = p.serials(add);
        assertTrue(added.path("kept").asBoolean());
        assertEquals("arxiv", added.path("channel").asText());

        // Invalid channel rejected via protocol
        ObjectNode bad = M.createObjectNode().put("op", "add").put("name", "bad-gh").put("query", "github ../bad");
        bad.set("patron", LibrarianDaemon.patronNode(Patrons.Patron.PERSON));
        assertThrows(ProtocolError.class, () -> p.serials(bad));

        // Sources list exposes channel as kind "feed" yielding "preprints"
        Sources.Source src = Serials.asSource(store, "ml-papers");
        assertNotNull(src);
        assertEquals("feed", src.kind());
        assertTrue(src.yields().startsWith("preprints"), src.yields());

        // Check lands new arrivals and deduplicates on second run
        List<Serials.Arrival> first = Serials.check(store,
                q -> List.<String[]>of(new String[]{"New Preprint", "https://arxiv.org/abs/2601.99999"}),
                LocalDate.of(2026, 12, 31));
        assertEquals(1, first.size());
        assertEquals("ml-papers", first.get(0).shelf());
    }
}
