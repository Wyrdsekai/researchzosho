package org.researchzosho.librarian;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.researchzosho.Config;
import org.researchzosho.drive.ContentJudge;
import org.researchzosho.tools.ContentPolicy;
import org.researchzosho.tools.Fetch;
import org.researchzosho.tools.ImageText;
import org.researchzosho.tools.PageCheck;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.time.Duration;
import java.util.Base64;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The house rules of an account service ({@link HouseRules}): what whoever runs it lets the people with an account bring into it. A
 * category it closed is let in by nobody and by no door, and what a person adds themselves (a page, a picture, a text) is checked for
 * it; the files a person sends are any, plain text alone, or none, as the service says, while text typed or pasted is always taken. A
 * library of one's own goes by none of it, whatever its settings file says. The pages and texts here carry a marker word where a real
 * one would carry the material, and a stand-in judge answers by the marker.
 */
class HouseRulesTest {
    static final ObjectMapper M = new ObjectMapper();
    static final String SERVICE = "http://accounts.test", OWN = "ResearchZosho on your own computer", FREE = "It is free: https://researchzosho.org";
    static final String CLEAN = "https://pages.example/ferry", MARKED = "https://pages.example/marked";
    static final Map<String, String> PAGES = Map.of(CLEAN, "<html><head><title>Ferry hours</title></head><body><p>" + "The ferry ran from 1911 to 1968. ".repeat(10) + "</p></body></html>",
            MARKED, "<html><head><title>A page</title></head><body><p>" + "MARKER-EXPLICIT stands here for what the category names. ".repeat(10) + "</p></body></html>");

    @TempDir Path tmp;
    LibraryStore store; LibrarianDaemon d; HttpClient c; String base, keeper;
    /** Whether the stand-in judge answers at all: off, no model answers the check. */
    volatile boolean answers = true;

    /** A judge that says yes to a category's question when the text it reads carries that category's marker. */
    ContentJudge markers() {
        return new ContentJudge(null, messages -> {
            if (!answers) throw new IllegalStateException("no model answers");
            String all = messages.get(messages.size() - 1).path("content").asText();
            String q = all.substring(all.indexOf("QUESTION: ") + 10), state = all.substring(0, all.indexOf("QUESTION: "));
            return (q.startsWith(PageCheck.Category.EXPLICIT.question()) && state.contains("MARKER-EXPLICIT")) || (q.startsWith(PageCheck.Category.HOWTO.question()) && state.contains("MARKER-HOWTO")) ? "yes" : "no";
        });
    }

    /** A library under an account service, with the service's two rules as given ("" for unset), as a node hands them to it. */
    void hosted(String letIn, String uploads) throws Exception {
        Config.set(HouseRules.LET_IN, letIn); Config.set(HouseRules.UPLOADS, uploads);
        store = new LibraryStore(tmp.resolve("lib")); store.init();
        KeyPair service = Statement.newKey();
        d = LibrarianDaemon.start(store, "127.0.0.1", 0, "http://127.0.0.1:1", "none", -1, -1, new Vouching(SERVICE, kid -> service.getPublic()));
        c = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();
        base = "http://127.0.0.1:" + d.port();
        keeper = Statement.sign(service.getPrivate(), "k1", Statement.Claims.now(SERVICE, store.identity().id(), "a1", "Ann", Statement.KEEPER, Statement.SESSION));
        ContentJudge.use(markers());
        PageCheck.useGetter((url, timeout, lists) -> {
            String html = PAGES.get(url);
            return html == null ? new Fetch.Result(url, 404, new byte[0], "text/html") : new Fetch.Result(url, 200, html.getBytes(StandardCharsets.UTF_8), "text/html");
        });
        assertTrue(Hosted.on(store) && Hosted.any());
    }

    @AfterEach void back() throws Exception {
        if (d != null) d.stop();
        ContentJudge.use(null); PageCheck.useGetter(null); ImageText.useChecker(null);
        Config.set(HouseRules.LET_IN, ""); Config.set(HouseRules.UPLOADS, "");
    }

    HttpResponse<String> post(String route, String body) throws Exception {
        return c.send(HttpRequest.newBuilder(URI.create(base + route)).header(Statement.HEADER, keeper).header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString());
    }

    HttpResponse<String> upload(String name, byte[] bytes) throws Exception { return uploadTo("/add", name, bytes); }

    /** A page's form with one file, as a browser sends it. */
    HttpResponse<String> uploadTo(String page, String name, byte[] bytes) throws Exception {
        String boundary = "----rzHouse" + System.nanoTime();
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        body.write(("--" + boundary + "\r\nContent-Disposition: form-data; name=\"file\"; filename=\"" + name + "\"\r\nContent-Type: application/octet-stream\r\n\r\n").getBytes(StandardCharsets.UTF_8));
        body.write(bytes);
        body.write(("\r\n--" + boundary + "--\r\n").getBytes(StandardCharsets.UTF_8));
        return c.send(HttpRequest.newBuilder(URI.create(base + page)).header(Statement.HEADER, keeper).header("Content-Type", "multipart/form-data; boundary=" + boundary)
                .POST(HttpRequest.BodyPublishers.ofByteArray(body.toByteArray())).build(), HttpResponse.BodyHandlers.ofString());
    }

    static byte[] png() throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ImageIO.write(new BufferedImage(8, 8, BufferedImage.TYPE_INT_RGB), "png", out);
        return out.toByteArray();
    }

    /** Another picture than {@link #png}: other bytes, so it is no picture the library holds already. */
    static byte[] other() throws Exception {
        BufferedImage img = new BufferedImage(8, 8, BufferedImage.TYPE_INT_RGB);
        img.setRGB(3, 3, 0xffffff);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ImageIO.write(img, "png", out);
        return out.toByteArray();
    }

    static final byte[] TEXT = "The ferry ran from 1911 to 1968, by the harbour board's own minutes.\n".repeat(12).getBytes(StandardCharsets.UTF_8);
    static final byte[] PDF = ("%PDF-1.4\n1 0 obj\n<< /Type /Catalog >>\nendobj\n" + "The ferry ran from 1911 to 1968.\n".repeat(12)).getBytes(StandardCharsets.UTF_8);

    @Test
    void aLibraryOfOnesOwnGoesByNoneOfIt() throws Exception {
        Config.set(HouseRules.LET_IN, "none"); Config.set(HouseRules.UPLOADS, "off");   // in the settings file of a person's own program
        assertFalse(Hosted.any());
        assertEquals(Set.of(), HouseRules.closed());
        assertEquals(HouseRules.ALL, HouseRules.uploads());
        ContentPolicy run = ContentPolicy.run(List.of("explicit", "howto"), null, null);
        assertTrue(run.lets("explicit") && run.lets("howto"), "the choice is the person's");
        assertEquals(List.of(PageCheck.Category.CHILD), ContentPolicy.person(null).categories(), "their own address is asked the one question, as before");
        assertEquals(Fetch.Policy.PERSON, ContentPolicy.person(null).fetchPolicy());
        assertTrue(ContentPolicy.person(null).keepsUnchecked());
        assertFalse(Pages.allowChoice(List.of(), false).isEmpty(), "the box is on the page");
        assertTrue(Pages.addPage().contains("a PDF, a Word file") && Pages.addPage().contains("webkitdirectory"), "and the Add page takes every file, as ever");
        assertEquals("", Pages.fileRule());
        HouseRules.allow(List.of("explicit"));   // refuses nothing
        ImageText.useChecker((png, q) -> { throw new IllegalStateException("a picture the person gave is not asked anything in a library of their own"); });
        assertTrue(HouseRules.pictureKept(png()));
        assertNull(HouseRules.textRefused("a text", "MARKER-EXPLICIT"));
        Path up = Uploads.newFolder();
        Map<String, String> form = Map.of("file.path", Files.write(up.resolve("a.pdf"), PDF).toString(), "file.name", "a.pdf");
        try { assertNull(HouseRules.refused(form)); } finally { Uploads.drop(form); }
    }

    @Test
    void aCategoryTheServiceClosedIsLetInByNobody() throws Exception {
        hosted("none", "");
        assertEquals(Set.of("explicit", "howto"), HouseRules.closed());
        // a program, an assistant, a page: the run is refused, and the person told where the choice is theirs
        for (String allow : List.of("[\"explicit\"]", "[\"howto\"]", "[\"explicit\",\"howto\"]")) {
            HttpResponse<String> r = post("/v1/research", "{\"question\":\"When did the ferry run?\",\"allow\":" + allow + "}");
            assertEquals(403, r.statusCode(), allow + ": " + r.body());
            assertTrue(r.body().contains("This service does not let in ") && r.body().contains(OWN + " leaves that choice to you. " + FREE), r.body());
        }
        assertTrue(post("/v1/research", "{\"question\":\"When did the ferry run?\",\"allow\":[\"explicit\"]}").body().contains("pornography, and gore"), "what was asked for is named");
        assertEquals(List.of(), new Jobs(store, j -> "").active(), "nothing was filed");
        // the last wall: a run's policy lets in nothing the service closed, whatever a door let through
        ContentPolicy run = ContentPolicy.run(List.of("explicit", "howto"), markers(), store);
        assertFalse(run.lets("explicit") || run.lets("howto"));
        assertEquals(List.of(PageCheck.Category.EXPLICIT, PageCheck.Category.HOWTO, PageCheck.Category.CHILD), run.categories());
        assertEquals(Fetch.Policy.DEFAULT, run.fetchPolicy(), "the site list holds");
        // nobody is offered what nobody could say yes to
        ContentJudge yes = new ContentJudge(null, m -> m.get(m.size() - 1).path("content").asText().contains(ContentOffer.HARM) ? "no" : "yes");
        assertEquals(List.of(), ContentOffer.detect("a question that would need it", yes).needs());
        assertEquals("", Pages.allowChoice(List.of("explicit"), false), "and the page has no box for it");
        HouseRules.allow(List.of("self-harm"));   // the yes to a question about harming oneself is no category, and is not the service's to close
    }

    @Test
    void oneCategoryClosedLeavesTheOtherThePersons() throws Exception {
        hosted("howto", "");
        assertEquals(Set.of("explicit"), HouseRules.closed());
        ContentPolicy run = ContentPolicy.run(List.of("explicit", "howto"), markers(), store);
        assertTrue(run.lets("howto")); assertFalse(run.lets("explicit"));
        assertEquals(403, post("/v1/research", "{\"question\":\"When did the ferry run?\",\"allow\":[\"explicit\"]}").statusCode());
        HouseRules.allow(List.of("howto"));   // refuses nothing
        ContentJudge yes = new ContentJudge(null, m -> m.get(m.size() - 1).path("content").asText().contains(ContentOffer.HARM) ? "no" : "yes");
        assertEquals(List.of("howto"), ContentOffer.detect("a question that would need both", yes).needs());
    }

    @Test
    void whatAPersonAddsIsCheckedForWhatTheServiceClosed() throws Exception {
        hosted("none", "");
        // a page by its address
        assertTrue(PageCheck.fetch(CLEAN, Duration.ofSeconds(5), ContentPolicy.person(null), "").kept());
        PageCheck.Page marked = PageCheck.fetch(MARKED, Duration.ofSeconds(5), ContentPolicy.person(null), "");
        assertFalse(marked.kept());
        assertEquals(PageCheck.Category.EXPLICIT.said(), marked.leftOut());
        assertEquals("The library did not save " + MARKED + ": it was left out as " + PageCheck.Category.EXPLICIT.said() + ". Nothing of it was kept.", PageCheck.notSaved(MARKED, marked.leftOut()));
        ContentPolicy own = ContentPolicy.person(null);
        assertEquals(List.of(PageCheck.Category.EXPLICIT, PageCheck.Category.HOWTO, PageCheck.Category.CHILD), own.categories());
        assertEquals(Fetch.Policy.DEFAULT, own.fetchPolicy(), "their own address meets the site list here");
        // a picture by its address: asked the picture's own question for it
        ImageText.useChecker((png, q) -> new ContentJudge.Reading(q.equals(ImageText.EXPLICIT_QUESTION) ? ContentJudge.Verdict.YES : ContentJudge.Verdict.NO, q.equals(ImageText.EXPLICIT_QUESTION) ? 1 : 0, "the test"));
        PageCheck.Page picture = PageCheck.check(new Fetch.Result("https://pages.example/p.png", 200, png(), "image/png"), ContentPolicy.person(null), "");
        assertFalse(picture.kept()); assertEquals(PageCheck.Category.EXPLICIT.said(), picture.leftOut());
        ImageText.useChecker((png, q) -> new ContentJudge.Reading(ContentJudge.Verdict.NO, 0, "the test"));
        assertTrue(PageCheck.check(new Fetch.Result("https://pages.example/q.png", 200, png(), "image/png"), ContentPolicy.person(null), "").kept(), "a picture that is neither is kept");
        // a picture the person sends, or one inside a document they send: asked too, and kept only on a no
        assertTrue(Images.keepBytes(store, png(), "image/png", "a picture", "", "given:one", "", "", Map.of()) != null);
        ImageText.useChecker((png, q) -> new ContentJudge.Reading(q.equals(ImageText.EXPLICIT_QUESTION) ? ContentJudge.Verdict.YES : ContentJudge.Verdict.NO, q.equals(ImageText.EXPLICIT_QUESTION) ? 1 : 0, "the test"));
        assertNull(Images.keepBytes(store, other(), "image/png", "another picture", "", "given:two", "", "", Map.of()));
        ImageText.useChecker((png, q) -> new ContentJudge.Reading(ContentJudge.Verdict.UNJUDGED, 0.5, "the test"));
        assertNull(Images.keepBytes(store, other(), "image/png", "another picture", "", "given:two", "", "", Map.of()), "one nothing could look at is not kept");
        // a text pasted in to be kept
        assertNull(HouseRules.textRefused("a draft", "The ferry ran from 1911 to 1968. ".repeat(8)));
        String no = HouseRules.textRefused("a draft", "MARKER-EXPLICIT stands here for what the category names. ".repeat(8));
        assertEquals("The library did not keep this text: it was left out as " + PageCheck.Category.EXPLICIT.said() + ". Nothing of it was kept.", no);
        assertNull(RawCapture.capture(store, "pasted", "MARKER-EXPLICIT stands here for what the category names. ".repeat(8), "a draft", "draft:pasted", "drafts"), "it is not kept, by whichever door it came");
        assertEquals(no, RawCapture.refused());
        assertNull(RawCapture.capture(store, "file:///tmp/x/notes.txt", "MARKER-HOWTO stands here. ".repeat(8), "notes", "researchzosho-add", ""), "nor a file of text");
        assertTrue(RawCapture.capture(store, "https://pages.example/fetched", "MARKER-EXPLICIT in a page a run fetched and its own check passed. ".repeat(4), "a page", "researchzosho-web-fetch", "") != null,
                "a page the library fetched was checked by its fetch, under its run's policy, and is not asked again here");
        // nothing answers the check: not kept until it could be checked, where a library of one's own keeps the person's page to check later
        answers = false;
        assertFalse(ContentPolicy.person(null).keepsUnchecked());
        PageCheck.Page unchecked = PageCheck.fetch(CLEAN, Duration.ofSeconds(5), ContentPolicy.person(null), "");
        assertFalse(unchecked.kept() || unchecked.unchecked(), "left out, not kept to be checked later");
        assertEquals(PageCheck.UNCHECKED, unchecked.leftOut());
        assertEquals("The library did not keep this text, because it could not check it: no model answered. Send it again in a minute.", HouseRules.textRefused("a draft", "The ferry ran. ".repeat(8)));
    }

    @Test
    void theServiceTakesPlainTextFilesAlone() throws Exception {
        hosted("", "text");
        int known = Uploads.known();
        assertEquals(HouseRules.TEXT, HouseRules.uploads());
        assertEquals(Set.of(), HouseRules.closed(), "the two rules are apart");
        HttpResponse<String> pdf = upload("minutes.pdf", PDF);
        assertEquals(403, pdf.statusCode(), pdf.body());
        assertTrue(pdf.body().contains("This service takes files of plain text only (.txt, .md), and minutes.pdf is not one.") && pdf.body().contains(OWN + ", which reads any file. " + FREE), pdf.body());
        HttpResponse<String> posing = upload("minutes.txt", PDF);
        assertEquals(403, posing.statusCode(), "a PDF named as text is told by what it holds: " + posing.body());
        HttpResponse<String> zip = upload("notes.md", new byte[]{'P', 'K', 3, 4, 20, 0, 0, 0});
        assertEquals(403, zip.statusCode());
        assertEquals(403, upload("photo.png", png()).statusCode());
        assertEquals(known, Uploads.known(), "what was sent is dropped");
        // a file of plain text is taken, in any script; so is a form with no file in it, whose text is typed or pasted
        for (Map.Entry<String, byte[]> ok : Map.of("minutes.txt", TEXT, "minutes.md", ("# Minutes\n\n" + new String(TEXT, StandardCharsets.UTF_8)).getBytes(StandardCharsets.UTF_8),
                "日本語のメモ.txt", "渡し船は1911年から1968年まで運航していた。\n".repeat(12).getBytes(StandardCharsets.UTF_8)).entrySet()) {
            Path up = Uploads.newFolder();
            Map<String, String> form = Map.of("file.path", Files.write(up.resolve("f"), ok.getValue()).toString(), "file.name", ok.getKey(), "collection", "notes");
            try { assertNull(HouseRules.refused(form), ok.getKey()); } finally { Uploads.drop(form); }
        }
        assertNull(HouseRules.refused(Map.of("say", "The ferry ran from 1911 to 1968.", "text", "a whole document, pasted")));
        // a picture sent with a call is a file of the person's too
        HttpResponse<String> like = post("/v1/images", "{\"op\":\"like\",\"bytes\":\"" + Base64.getEncoder().encodeToString(png()) + "\"}");
        assertEquals(403, like.statusCode(), like.body());
        assertTrue(like.body().contains("plain text only") && like.body().contains(FREE), like.body());
        assertTrue(Pages.fileRule().contains("accept=\"") && Pages.fileRule().contains(".txt") && Pages.fileRule().contains(".md"), Pages.fileRule());
        // the refusal is a page of the library's own for a form the browser posted, and a sentence the chat's own script shows
        assertTrue(pdf.headers().firstValue("Content-Type").orElse("").startsWith("text/html") && pdf.body().contains("<a href=\"/add\">Back</a>"), pdf.headers().map() + pdf.body());
        HttpResponse<String> inChat = uploadTo("/chat", "minutes.pdf", PDF);
        assertEquals(403, inChat.statusCode());
        assertTrue(inChat.body().startsWith("{\"error\":{\"code\":\"forbidden\",\"message\":\"This service takes files of plain text only"), inChat.body());
        // and the Add page says what it takes here
        String add = Pages.addPage();
        assertTrue(add.contains("a file of plain text (.txt, .md), or a page by its address. This service takes no other files.") && add.contains("ResearchZosho on your own computer"), add);
        assertFalse(add.contains("a PDF, a Word file") || add.contains("webkitdirectory") || add.contains("An archive among them"), add);
    }

    @Test
    void theServiceTakesNoFilesAndStillTakesPastedText() throws Exception {
        hosted("", "off");
        int known = Uploads.known();
        HttpResponse<String> text = upload("minutes.txt", TEXT);
        assertEquals(403, text.statusCode(), text.body());
        assertTrue(text.body().contains("This service takes no files. Paste the text instead, or use " + OWN + ", which reads any file. " + FREE), text.body());
        assertEquals(known, Uploads.known());
        assertNull(HouseRules.refused(Map.of("say", "The ferry ran from 1911 to 1968.", "text", "a whole document, pasted")), "text typed or pasted is no file");
        assertEquals(" disabled", Pages.fileRule());
        String add = Pages.addPage();
        assertTrue(add.contains("This service takes no files: paste a text into the chat instead.") && add.contains("name=\"url\""), add);
        assertFalse(add.contains("type=\"file\""), "no file is asked for where none is taken: " + add);
        assertEquals(403, post("/v1/images", "{\"op\":\"like\",\"bytes\":\"" + Base64.getEncoder().encodeToString(png()) + "\"}").statusCode());
    }

    @Test
    void plainTextIsToldByItsNameAndByWhatItHolds(@TempDir Path dir) throws Exception {
        Map<String, byte[]> files = new LinkedHashMap<>();
        files.put("a.txt", TEXT); files.put("b.MD", TEXT); files.put("list.csv", "title,year\nFerries,1911\n".getBytes(StandardCharsets.UTF_8)); files.put("talk.vtt", "WEBVTT\n\n00:01.000 --> 00:02.000\nAnn: hello\n".getBytes(StandardCharsets.UTF_8));
        for (Map.Entry<String, byte[]> e : files.entrySet()) assertTrue(HouseRules.plainText(e.getKey(), Files.write(dir.resolve(e.getKey()), e.getValue())), e.getKey());
        Map<String, byte[]> not = new LinkedHashMap<>();
        not.put("a.pdf", TEXT); not.put("a.docx", TEXT); not.put("a.html", TEXT); not.put("a", TEXT); not.put("pdf.txt", PDF);
        not.put("zip.txt", new byte[]{'P', 'K', 3, 4}); not.put("nul.txt", new byte[]{'a', 0, 'b'}); not.put("png.md", png());
        for (Map.Entry<String, byte[]> e : not.entrySet()) assertFalse(HouseRules.plainText(e.getKey(), Files.write(dir.resolve("x-" + e.getKey()), e.getValue())), e.getKey());
        assertFalse(HouseRules.plainText("gone.txt", dir.resolve("gone.txt")), "a file that cannot be read is not taken for text");
    }

    @Test
    void theRulesAreTheWholeServicesAndEachLibraryIsHandedThem() throws Exception {
        assertTrue(ServiceChoices.is(HouseRules.LET_IN) && ServiceChoices.is(HouseRules.UPLOADS), "one change holds on every machine of the service");
        Settings.Setting letIn = Settings.named("accounts_let_in"), uploads = Settings.named("accounts_uploads");
        assertEquals(HouseRules.LET_IN, letIn.key()); assertEquals(HouseRules.UPLOADS, uploads.key());
        for (String ok : List.of("none", "explicit", "howto", "explicit, howto", "HOWTO,explicit", "")) assertEquals("", Settings.refuse(letIn, ok), ok);
        assertEquals("accounts_let_in is none, or what a person may let in for one question, with a comma between: explicit, howto.", Settings.refuse(letIn, "everything"));
        assertEquals("", Settings.refuse(uploads, "text"));
        assertEquals("accounts_uploads is one of all, text, off.", Settings.refuse(uploads, "some"));
        Config.set(HouseRules.LET_IN, "none"); Config.set(HouseRules.UPLOADS, "text");
        Map<String, String> env = new HashMap<>();
        ChildLibraries.handedDown(env, "/home/user/lib", "/home/user/home", "127.0.0.1", null);
        assertEquals("none", env.get(HouseRules.LET_IN)); assertEquals("text", env.get(HouseRules.UPLOADS));
        assertFalse(Hosted.ownSetting(HouseRules.LET_IN) || Hosted.ownSetting(HouseRules.UPLOADS), "a library's keeper changes neither");
        // whoever changes one is told when a library goes by it: it is handed its rules at its start
        assertTrue(ServiceChoices.said("accounts_uploads", "text").endsWith("every process of it goes by it within seconds. A library that is running now goes by it from its next start."), ServiceChoices.said("accounts_uploads", "text"));
        assertTrue(ServiceChoices.said("accounts_let_in", "none").endsWith("from its next start."));
        assertTrue(ServiceChoices.said("accounts_signup", "anyone").endsWith("within seconds."), "any other setting as before");
        Config.set(HouseRules.LET_IN, ""); Config.set(HouseRules.UPLOADS, "");
        Map<String, String> none = new HashMap<>();
        ChildLibraries.handedDown(none, "/home/user/lib", "/home/user/home", "127.0.0.1", null);
        assertFalse(none.containsKey(HouseRules.LET_IN) || none.containsKey(HouseRules.UPLOADS), "unset, nothing is said, and a library is as open as the program");
    }
}
