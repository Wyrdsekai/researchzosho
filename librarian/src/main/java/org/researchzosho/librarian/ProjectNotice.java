package org.researchzosho.librarian;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.json.JsonMapper;
import org.researchzosho.Config;
import org.researchzosho.Version;
import org.researchzosho.tools.Outbound;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyFactory;
import java.security.PublicKey;
import java.security.Signature;
import java.security.spec.X509EncodedKeySpec;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.LongSupplier;
import java.util.regex.Pattern;

/**
 * A short message from the project (0.8.11): a small static file on the site, {@code /v1/notice}, read right after the site answered the
 * day's check (and after a check by hand) by one GET that sends nothing about the install. It is text and nothing else: nothing in it is
 * ever run, opened or followed. It is signed with the project's Ed25519 key, whose public half is in the program; a file without a good
 * signature is no message. So whoever breaks into the website can take a message down, and can put no words before a person or their
 * assistant.
 *
 * <p>The file, UTF-8, at most 8 KB: {@code {"message":"<base64 of the message's exact bytes>","signature":"<base64, 64 bytes>"}}. The
 * signature is over the ASCII text {@code "notice-v1\n"}, the program's name and a line break, then the message's bytes: a message signed
 * for CodeZaiku, which reads the same form from its own site, is refused here. The message is a JSON object: {@code id} (1 to 64 of a-z,
 * 0-9, dot and hyphen), {@code until} (a day, YYYY-MM-DD, at most 90 days after the day it is read; shown up to and with that day, in
 * UTC), {@code text} (language code to words, {@code en} required, each at most 400 characters), and optionally {@code from} and {@code
 * to} (the versions it is for, both included, compared as numbers) and {@code link} (an address on researchzosho.org). A field it does not
 * know is ignored; anything else amiss, and there is no message. It is checked before it is kept, and again each time it is read.
 * {@code scripts/site/write-notice} writes and signs it.
 */
public final class ProjectNotice {
    private ProjectNotice() { }

    /** The program's name in the signed bytes: a message for another program of the project's is refused. */
    public static final String PROGRAM = "researchzosho";
    /** What every signed message begins with: the form's own name, so a signature made for anything else never passes for one. */
    static final String SIGNED_FORM = "notice-v1\n";
    /** Where a link may point: the project's own site, and nowhere else. */
    public static final String LINK_BEGINS = "https://researchzosho.org/";

    /**
     * The project's public key: the base64 of the 44 bytes of its X.509 form. The ONE place it is written. Until the owner makes the key
     * pair ({@code scripts/site/write-notice key}, which writes it here), it is the placeholder, every message is refused, and the
     * release build refuses to build a release.
     */
    static final String PUBLIC_KEY = "MCowBQYDK2VwAyEAoRzKQozHzSYuZDTZCGklb3h51H7XGSGpSjKzAilu0c0=";
    /** The key the program checks with; a test signs with a key of its own and stands its public half in here. */
    static volatile String KEY = PUBLIC_KEY;

    static final int MOST_BYTES = 8 * 1024, MOST_CHARS = 400, MOST_DAYS = 90, MOST_LINK = 200;
    private static final Pattern ID = Pattern.compile("[a-z0-9.-]{1,64}"), DAY = Pattern.compile("\\d{4}-\\d{2}-\\d{2}"),
            VERSION = Pattern.compile("\\d+\\.\\d+\\.\\d+"), LANGUAGE = Pattern.compile("[a-z]{2,3}(?:-[A-Za-z0-9]{2,8})?"),
            LINK_CHARS = Pattern.compile("[A-Za-z0-9._~:/?#@!$&'()*+,;=%-]*");

    /** The clock the dates are read by; a test moves it. */
    static volatile LongSupplier NOW = System::currentTimeMillis;

    /** A duplicated key is a message read two ways, by two readers: amiss, as anything else that is. */
    private static final ObjectMapper JSON = JsonMapper.builder().enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).build();   // and anything after the object: what one reader takes and another refuses is amiss

    /** A message that passed every check: its id, its last day, the versions it is for, its words by language, and its link (null when none). */
    public record Message(String id, LocalDate until, String from, String to, Map<String, String> text, String link) {
        /** The words in {@code language}, else in English. */
        public String in(String language) { String w = language == null ? null : text.get(language); return w != null ? w : text.get("en"); }

        /** Whether the message is for {@code version}: between from and to, both included; every version when neither is given. */
        public boolean forVersion(String version) {
            if (version == null || !VERSION.matcher(version).matches()) return false;
            return (from == null || Version.compare(version, from) >= 0) && (to == null || Version.compare(version, to) <= 0);
        }
    }

    /** Today, in UTC, by the clock: the day the dates are read against. */
    static LocalDate today() { return Instant.ofEpochMilli(NOW.getAsLong()).atZone(ZoneOffset.UTC).toLocalDate(); }

    /**
     * The file as the site serves it, checked whole: its size, its form, the signature with {@code key} over the signed bytes, and the
     * message's own checks against {@code today}. Null when anything is amiss; never throws.
     */
    public static Message read(byte[] file, String key, LocalDate today) {
        try {
            if (file == null || file.length == 0 || file.length > MOST_BYTES) return null;
            JsonNode outer = JSON.readTree(file);
            if (outer == null || !outer.isObject() || !outer.path("message").isTextual() || !outer.path("signature").isTextual()) return null;
            byte[] message = Base64.getDecoder().decode(outer.get("message").asText());
            byte[] signature = Base64.getDecoder().decode(outer.get("signature").asText());
            if (signature.length != 64 || !signed(message, signature, key)) return null;
            return message(message, today);
        } catch (IOException | RuntimeException amiss) { return null; }
    }

    /** The bytes the signature is over: the form's name, the program's name, then the message's own bytes. */
    static byte[] signedBytes(String program, byte[] message) {
        byte[] head = (SIGNED_FORM + program + "\n").getBytes(StandardCharsets.US_ASCII);
        byte[] all = new byte[head.length + message.length];
        System.arraycopy(head, 0, all, 0, head.length);
        System.arraycopy(message, 0, all, head.length, message.length);
        return all;
    }

    /** Whether {@code signature} is the project's Ed25519 signature of {@code message} for this program, by the public key {@code key}. */
    static boolean signed(byte[] message, byte[] signature, String key) {
        try {
            PublicKey pub = publicKey(key);
            if (pub == null) return false;
            Signature v = Signature.getInstance("Ed25519");
            v.initVerify(pub);
            v.update(signedBytes(PROGRAM, message));
            return v.verify(signature);
        } catch (Exception wrong) { return false; }
    }

    /** The public key from its base64 X.509 form; null for the placeholder, or anything that is not a 44-byte Ed25519 key. */
    static PublicKey publicKey(String key) {
        try {
            if (key == null) return null;
            byte[] x509 = Base64.getDecoder().decode(key.strip());
            if (x509.length != 44) return null;
            return KeyFactory.getInstance("Ed25519").generatePublic(new X509EncodedKeySpec(x509));
        } catch (Exception notAKey) { return null; }
    }

    /** Whether the program carries the project's key, not the placeholder. */
    public static boolean hasKey() { return publicKey(KEY) != null; }

    /** The message's own checks (the signature checked already): null when anything is amiss. */
    static Message message(byte[] bytes, LocalDate today) {
        try {
            JsonNode m = JSON.readTree(bytes);
            if (m == null || !m.isObject()) return null;
            String id = text(m, "id"), until = text(m, "until");
            if (id == null || !ID.matcher(id).matches() || until == null || !DAY.matcher(until).matches()) return null;
            LocalDate last = LocalDate.parse(until);
            if (last.isBefore(today) || last.isAfter(today.plusDays(MOST_DAYS))) return null;   // over, or further ahead than a message may reach
            JsonNode words = m.get("text");
            if (words == null || !words.isObject() || !words.path("en").isTextual()) return null;
            Map<String, String> text = new LinkedHashMap<>();
            for (Map.Entry<String, JsonNode> e : words.properties()) {
                if (!LANGUAGE.matcher(e.getKey()).matches() || !e.getValue().isTextual()) return null;
                String w = e.getValue().asText();
                if (w.isBlank() || w.codePointCount(0, w.length()) > MOST_CHARS) return null;
                text.put(e.getKey(), w);
            }
            String from = optional(m, "from"), to = optional(m, "to");
            if (from != null && !VERSION.matcher(from).matches() || to != null && !VERSION.matcher(to).matches()) return null;
            if (from != null && to != null && Version.compare(from, to) > 0) return null;
            String link = optional(m, "link");
            if (link != null && !linkAllowed(link)) return null;
            return new Message(id, last, from, to, Map.copyOf(text), link);
        } catch (IOException | RuntimeException amiss) { return null; }   // a date that is no date among them
    }

    /** A link to the project's own site, short, with nothing in it but the characters of an address. */
    static boolean linkAllowed(String link) {
        return link.startsWith(LINK_BEGINS) && link.length() <= MOST_LINK && LINK_CHARS.matcher(link).matches();
    }

    private static String text(JsonNode m, String field) { JsonNode v = m.get(field); return v != null && v.isTextual() ? v.asText() : null; }

    /** A field that may be left out: null when it is; one that is there and not a string is amiss, and ends the reading. */
    private static String optional(JsonNode m, String field) {
        JsonNode v = m.get(field);
        if (v == null) return null;
        if (!v.isTextual()) throw new IllegalArgumentException(field + " is not a string");
        return v.asText();
    }

    // ── kept on disk ─────────────────────────────────────────────────────────────────────────────────────────────────

    /** The file as it was fetched, kept only when it passed every check. */
    static Path file() { return Config.home().resolve("notice"); }

    /** The kept message, checked again now (its signature, its days) and for the version that runs; null when there is none. */
    public static Message kept() {
        try {
            Path f = file();
            if (!Files.isRegularFile(f) || Files.size(f) > MOST_BYTES) return null;
            Message m = read(Files.readAllBytes(f), KEY, today());
            return m != null && m.forVersion(Version.running()) ? m : null;
        } catch (IOException | RuntimeException unreadable) { return null; }
    }

    /**
     * What the site answered at {@code /v1/notice}: a file that passes every check is kept, anything else (a 404, an error, too large,
     * a signature that fails, a message too old) leaves no message kept. Nothing is said about it anywhere, and nothing is tried again:
     * the next try is the next day's check.
     */
    static void answered(int status, byte[] body) {
        try {
            Message m = status == 200 ? read(body, KEY, today()) : null;
            if (m != null) AtomicWrite.bytes(file(), body);
            else Files.deleteIfExists(file());
        } catch (IOException | RuntimeException cannotWrite) { InstallCount.writeFailed(file(), cannotWrite instanceof IOException io ? io : new IOException(cannotWrite)); }
    }

    /** The site's own client for it, as the check's: HTTP/1.1, so the request is the few lines the documents show, and no redirect followed. */
    private static final HttpClient HTTP = Outbound.client(HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(Duration.ofSeconds(5)).followRedirects(HttpClient.Redirect.NEVER).build());
    /**
     * The User-Agent the request carries: the same words from every install. Java would send one of its own otherwise, naming its version,
     * which says something of the machine; this says nothing.
     */
    static final String AGENT = "ResearchZosho";
    /** The longest the whole request may take: an answer that comes a byte at a time is cut off here, and is no message. */
    static volatile long MOST_MS = 10_000;

    /**
     * The one GET of {@code address}, then what it found kept or dropped ({@link #answered}). No query, no cookie, no id, no version: the
     * request is its line, Host and the User-Agent above, nothing else (read on a raw socket from Java 21 and 25 alike). Never throws.
     */
    public static void fetch(String address) {
        int status = -1;
        byte[] body = null;
        try {
            HttpRequest q = HttpRequest.newBuilder(URI.create(address)).timeout(Duration.ofSeconds(5)).header("User-Agent", AGENT).GET().build();
            HttpResponse<InputStream> r = HTTP.send(q, HttpResponse.BodyHandlers.ofInputStream());
            status = r.statusCode();
            try (InputStream in = r.body()) {
                // a read that waits on a server sending a byte now and then cannot be interrupted; closing its stream ends it
                Thread cut = Thread.ofVirtual().start(() -> { try { Thread.sleep(MOST_MS); in.close(); } catch (InterruptedException | IOException done) { } });
                try { body = status == 200 ? readCapped(in) : null; } finally { cut.interrupt(); }
            }
        } catch (InterruptedException e) { Thread.currentThread().interrupt(); status = -1; body = null; }
        catch (Exception unanswered) { status = -1; body = null; }
        answered(status, body);
    }

    /** At most this much of the site's answer is read: anything longer is no message. */
    static byte[] readCapped(InputStream in) throws IOException {
        byte[] b = in.readNBytes(MOST_BYTES + 1);
        return b.length > MOST_BYTES ? null : b;
    }

    // ── showing the words ───────────────────────────────────────────────────────────────────────────────────────────

    /**
     * The words as they are written, with every character that is not shown as itself written as its code instead: control characters, the
     * invisible ones that change how text reads or hides it (direction marks, tag characters), line breaks and a lone half of a pair. On a
     * terminal none of them can move the cursor or recolour it; to an assistant none of them can carry words it would read and the person
     * would not see. A page escapes its markup besides.
     */
    public static String visible(String s) {
        if (s == null) return "";
        StringBuilder b = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); ) {
            int c = s.codePointAt(i);
            int n = Character.charCount(c);
            int type = Character.getType(c);
            boolean hidden = type == Character.CONTROL || type == Character.FORMAT || type == Character.LINE_SEPARATOR || type == Character.PARAGRAPH_SEPARATOR
                    || type == Character.SURROGATE;
            if (hidden) b.append(c > 0xFFFF ? String.format("\\u{%X}", c) : String.format("\\u%04X", c));
            else b.appendCodePoint(c);
            i += n;
        }
        return b.toString();
    }
}
