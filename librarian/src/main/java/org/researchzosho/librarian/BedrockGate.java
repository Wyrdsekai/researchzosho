package org.researchzosho.librarian;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.core.StreamReadFeature;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.sun.net.httpserver.HttpExchange;
import org.researchzosho.Config;
import org.researchzosho.drive.Gated;
import org.researchzosho.drive.aws.AwsCredentials;
import org.researchzosho.drive.aws.Bedrock;
import org.researchzosho.drive.aws.Converse;
import org.researchzosho.drive.aws.SigV4;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URI;
import java.net.URLDecoder;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Amazon Bedrock behind a node's model gate (0.8.8). A model setting of the service that names Bedrock ({@code bedrock},
 * {@code bedrock:<region>}) is given to a library as the gate's address for the Bedrock runtime of that region, and the library's calls
 * come to the gate unsigned. The gate signs each with the service's own AWS identity ({@link AwsCredentials}: the environment, the
 * container's credentials address, the aws command, the machine's role), which no library holds, and sends it to AWS, or to the
 * endpoint the service's settings name ({@code bedrock.endpoint}: a VPC endpoint, a FIPS endpoint). Only the calls the program makes pass:
 * Converse for an answer and InvokeModel for embeddings, by POST; a library's looks (its models list, its health) are answered here, and
 * nothing goes to AWS for them. What AWS refuses is told to the person in the service's words, never AWS's, and its own text goes to the
 * service's log.
 */
final class BedrockGate {
    private static final Logger LOG = LoggerFactory.getLogger(BedrockGate.class);
    private static final ObjectMapper M = new ObjectMapper();

    /** The service's setting for where its signed calls to Bedrock go instead of AWS's own address; read in the node's process only. */
    static final String ENDPOINT = "RESEARCHZOSHO_BEDROCK_ENDPOINT";
    /** The service's AWS profile, when its identity is one of the aws command's profiles. */
    static final String PROFILE = "RESEARCHZOSHO_BEDROCK_PROFILE";

    /** The service's AWS identity, by its profile ("" for none); a test gives its stand-ins'. */
    static volatile Function<String, AwsCredentials.Keys> KEYS = AwsCredentials::get;

    /** What a person is told when AWS did not take the service's call, or the service has no AWS identity to sign with. */
    static final String UNUSABLE = "The service's model could not be used just now. Whoever runs the service can see why in the service's log.";

    private BedrockGate() { }

    /** Whether an address the gate passes to is AWS's Bedrock runtime: the calls to it are signed here. */
    static boolean is(String upstream) { return upstream != null && !Gated.gated(upstream) && Bedrock.address(upstream, k -> null, Map.of()) != null; }

    /** AWS's address of the Bedrock runtime a setting of the service names, or null for one that names none (or no region). */
    static String address(String setting) { return Bedrock.address(setting, Config::get, System.getenv()); }

    /** The two calls the program makes, by their whole path: Converse for an answer, InvokeModel for embeddings. */
    private static final Pattern CALL = Pattern.compile("^/model/([^/]+)/(converse|invoke)$");
    private static final Pattern REGION = Pattern.compile("(?i)^bedrock-runtime\\.([a-z0-9-]+)\\.amazonaws\\.com(\\.cn)?$");

    /** The model a call names in its path ({@code /model/<id>/converse}, {@code /model/<id>/invoke}), its id decoded; "" for none. */
    static String model(String rawPath) {
        Matcher m = CALL.matcher(rawPath == null ? "" : rawPath);
        return m.matches() ? URLDecoder.decode(m.group(1), StandardCharsets.UTF_8) : "";
    }

    /** What a person is told of a call to Bedrock that is not one the program makes, or is not made as it makes it. */
    static final String NOT_OURS = "The service passes on only the calls this program makes to a model server, and this is not one of them.";
    /** And of one for a model the service did not name for it. */
    static final String NOT_NAMED = "That model is not one this library's entries name.";

    /** Why a call is not signed: for a model the service did not name for it (else not one of the program's calls), and what it carried, for whoever runs the service. */
    record Refusal(boolean model, String why) { }

    /** What the check made of a call: its refusal, or the body that goes on, the checked one as this program writes it. */
    record Checked(Refusal refusal, byte[] body) { }

    /**
     * The reader of the check: a field named twice, anywhere, or anything after the one JSON value, is no body of this program's. What
     * AWS reads of such a body (the first of two fields, or the second value) is not what was checked here.
     */
    private static final ObjectMapper STRICT = JsonMapper.builder().enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION).enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).build();

    /**
     * {@link #refused}, and what goes on when it passes: the checked body written out again by this program, never the library's own
     * bytes, so that what is held, counted, signed and sent is what was checked.
     */
    static Checked check(String method, URI up, String drive, String model, byte[] body) {
        if (!"POST".equals(method)) return new Checked(new Refusal(false, "the method " + method), null);
        Refusal no = refused(up, drive, model, body);
        if (no != null) return new Checked(no, null);
        try { return new Checked(null, M.writeValueAsBytes(STRICT.readTree(body))); }
        catch (IOException | RuntimeException e) { return new Checked(new Refusal(false, "a body that could not be written out again"), null); }
    }

    /**
     * The one check before a library's call to Bedrock is signed or counted; null when it passes. It passes only as one of the two calls
     * the program makes, in the shape the program makes it: Converse ({@code POST /model/<id>/converse}, no query) for a model a chat
     * entry of the service names, its body made only of what {@link Converse#request} writes; InvokeModel ({@code /model/<id>/invoke})
     * for the embedding model the service's {@code embed} setting names at this address, its body only what {@link Bedrock#embed} writes.
     * Whatever else Bedrock takes (a document read from S3, a guardrail, a service tier, a model's own fields) is not signed with the
     * service's identity.
     */
    static Refusal refused(URI up, String drive, String model, byte[] body) {
        Matcher m = CALL.matcher(up.getRawPath() == null ? "" : up.getRawPath());
        if (!m.matches() || up.getRawQuery() != null) return new Refusal(false, "the path " + up.getRawPath() + (up.getRawQuery() == null ? "" : "?" + up.getRawQuery()));
        boolean converse = m.group(2).equals("converse");
        if (converse ? Spend.entryOf(drive, model) == null : !embeddings(drive, model)) return new Refusal(true, "the model " + model + ", which the service names for no " + (converse ? "chat" : "embeddings"));
        JsonNode j;
        try { j = STRICT.readTree(body); } catch (IOException | RuntimeException notJson) { j = null; }
        if (j == null || !j.isObject()) return new Refusal(false, "a body that is not one JSON object with each field once");
        String odd = converse ? Converse.notOurs(j) : Bedrock.notOursToEmbed(j);
        return odd == null ? null : new Refusal(false, odd);
    }

    /** Whether {@code model} at the runtime {@code drive} is the embedding model the service names: its {@code embed} setting this runtime, {@code embed.model} this model. */
    static boolean embeddings(String drive, String model) {
        String embed = address(Config.get("RESEARCHZOSHO_EMBED", ""));
        return embed != null && Spend.sameDrive(embed).equals(Spend.sameDrive(drive)) && model.equals(Embeddings.bedrockModel(Config.get("RESEARCHZOSHO_EMBED_MODEL")));
    }

    /** The region of a runtime's address. */
    static String region(URI up) {
        Matcher m = REGION.matcher(up.getHost() == null ? "" : up.getHost());
        return m.matches() ? m.group(1).toLowerCase(Locale.ROOT) : "";
    }

    /** Where the call goes: the service's endpoint in place of AWS's own host when its settings name one, with the call's own path. */
    static URI target(URI up) {
        String e = Config.get(ENDPOINT, "");
        if (e == null || e.isBlank()) return up;
        URI base = URI.create(e.strip().replaceAll("/+$", ""));
        return URI.create(base.getScheme() + "://" + base.getRawAuthority() + (base.getRawPath() == null ? "" : base.getRawPath()) + up.getRawPath() + (up.getRawQuery() == null ? "" : "?" + up.getRawQuery()));
    }

    /** What came back: the answer to pass on, or what AWS refused (read whole, its status, type and message), or no identity to sign with. */
    record Sent(HttpResponse<InputStream> answer, int status, String type, String message) {
        boolean ok() { return answer != null; }
    }

    /**
     * The call signed with the service's AWS identity and sent: {@code body} exactly as the library sent it, signed as it goes. Credentials
     * AWS says have run out (or does not know) are fetched anew once and the call signed again.
     */
    static Sent send(HttpClient http, URI up, String method, byte[] body) throws IOException, InterruptedException {
        URI to = target(up);
        String region = region(up), profile = Config.get(PROFILE, "").strip();
        for (int attempt = 0; ; attempt++) {
            AwsCredentials.Keys keys;
            try { keys = KEYS.apply(profile); }
            catch (RuntimeException e) { return new Sent(null, 0, "NoCredentials", String.valueOf(e.getMessage())); }
            HttpRequest.Builder b = HttpRequest.newBuilder(to).timeout(Duration.ofMinutes(30)).header("content-type", "application/json")
                    .method(method, HttpRequest.BodyPublishers.ofByteArray(body));
            SigV4.sign(method, to, "application/json", body, region, "bedrock", keys, Instant.now()).forEach(b::header);
            HttpResponse<InputStream> r = http.send(b.build(), HttpResponse.BodyHandlers.ofInputStream());
            if (r.statusCode() / 100 == 2) return new Sent(r, r.statusCode(), "", "");
            String text;
            try (InputStream in = r.body()) { text = new String(in.readNBytes(64 * 1024), StandardCharsets.UTF_8); }
            String type = type(r.headers(), text), message = without(message(text), keys);   // AWS may quote what it was sent: the token
            boolean stale = r.statusCode() == 403 && (type.equals("ExpiredTokenException") || type.equals("UnrecognizedClientException"));
            if (stale && attempt == 0) { AwsCredentials.forget(profile); continue; }
            return new Sent(null, r.statusCode(), type, message);
        }
    }

    /** {@code text} with the identity's own values (its key id, secret and token) taken out: what of AWS's answer is kept, logged or passed on. */
    static String without(String text, AwsCredentials.Keys keys) {
        String t = text == null ? "" : text;
        for (String v : new String[]{keys.secretKey(), keys.sessionToken(), keys.accessKeyId()})
            if (v != null && v.length() >= 4) t = t.replace(v, "(the service's AWS credentials)");
        return t;
    }

    /** AWS's name for the error: the x-amzn-ErrorType header, else the body's {@code __type}; "" when neither says. */
    static String type(HttpHeaders h, String body) {
        String t = h.firstValue("x-amzn-ErrorType").orElse("");
        if (t.isBlank()) { try { t = M.readTree(body).path("__type").asText(""); } catch (IOException | RuntimeException notJson) { t = ""; } }
        t = t.contains(":") ? t.substring(0, t.indexOf(':')) : t;
        return t.contains("#") ? t.substring(t.lastIndexOf('#') + 1) : t.strip();
    }

    private static String message(String body) {
        try { JsonNode n = M.readTree(body); String m = n.path("message").asText(n.path("Message").asText("")); if (!m.isBlank()) return m; }
        catch (IOException | RuntimeException notJson) { /* the body as it is */ }
        return body.length() > 300 ? body.substring(0, 300) : body;
    }

    /** What the library is answered for what AWS refused: a status, whether it is the gate's own marked no, and its text. */
    record Said(int status, boolean marked, String text) { }

    /**
     * What the library is answered. A request AWS found wrong (400) goes back with AWS's message, every AWS resource and account number
     * taken out of it: the library acts on it (a tool choice the model does not take, its output limit) and tells the person its own
     * sentence. Busy (429, 503) goes back as busy, and the library waits and asks again. Everything about the service's AWS account or its
     * identity (401, 403, 404, no credentials) is the gate's own no, in the service's words. Anything else did not answer (502).
     */
    static Said said(Sent s) {
        if (s.status() == 400) return new Said(400, false, scrub(s.message()));
        if (s.status() == 429 || s.status() == 503) return new Said(s.status(), false, "The service's model is busy.");
        if (s.status() == 0 || s.status() == 401 || s.status() == 403 || s.status() == 404) return new Said(403, true, Pages.t(UNUSABLE));
        return new Said(502, false, "The service's model did not answer.");
    }

    private static final Pattern ARN = Pattern.compile("arn:aws[a-z-]*:[^\\s\"',;)]*"), ACCOUNT = Pattern.compile("(?<!\\d)\\d{12}(?!\\d)");

    /** Text with no AWS resource and no account number in it. */
    static String scrub(String s) {
        if (s == null) return "";
        return ACCOUNT.matcher(ARN.matcher(s).replaceAll("(an AWS resource)")).replaceAll("(an AWS account)");
    }

    /** When each kind of refusal was last logged, by model, status and type. */
    static final Map<String, Long> SAID = new ConcurrentHashMap<>();
    private static final long SAID_MS = 10 * 60_000L;

    /** For whoever runs the service: what AWS answered and what usually puts it right, once a kind of refusal for a model every ten minutes. */
    static void logged(Sent s, String library, String model) {
        String key = model + " " + s.status() + " " + s.type();
        long now = System.currentTimeMillis();
        Long last = SAID.get(key);
        if (last != null && now - last < SAID_MS) return;
        SAID.put(key, now);
        if (s.status() == 0) LOG.warn("A call of the library {} to Amazon Bedrock for the model {} was not made: the service has no AWS identity to sign it with. {}", library, model, s.message());
        else LOG.warn("Amazon Bedrock refused a call of the library {} for the model {}: HTTP {} {}: {} {}", library, model, s.status(), s.type(), s.message(), advice(s));
    }

    /** What usually puts a refusal right, in the service's AWS account. */
    static String advice(Sent s) {
        String t = s.type().toLowerCase(Locale.ROOT), m = s.message().toLowerCase(Locale.ROOT);
        if (t.startsWith("expiredtoken") || t.startsWith("unrecognizedclient") || t.startsWith("invalidsignature"))
            return "The service's AWS credentials were not accepted: renew them (its role, or its keys), and check this machine's clock.";
        if (m.contains("use case")) return "Anthropic's models need the use case form submitted once for the AWS account (the model catalog in the Bedrock console).";
        if (t.startsWith("accessdenied") || s.status() == 403)
            return "The service's role (or its keys) must allow bedrock:InvokeModel on this model, and the model must be available to the account in this region; see BEDROCK.md, \"For a service\".";
        if (t.startsWith("resourcenotfound") || s.status() == 404 || m.contains("model identifier"))
            return "Bedrock does not know this model in this region: check the model entry's id; some models are called only through an inference profile (us., eu.).";
        if (m.contains("on-demand throughput")) return "This model is called through an inference profile: give the model entry the profile's id (us., eu.).";
        if (s.status() == 429 || t.startsWith("throttl") || t.startsWith("servicequota")) return "The account's Bedrock quota for this model was reached (Service Quotas).";
        return "";
    }

    // ---- what costs nothing ----

    /** A library's look at the server (its models, its health), answered here: the models the service's entries name at this address. */
    static void look(HttpExchange x, URI up, String drive, String library) throws IOException {
        String path = up.getRawPath() == null ? "" : up.getRawPath();
        int status;
        String body;
        AwsCredentials.Keys keys = null;
        String why = null;
        try { keys = KEYS.apply(Config.get(PROFILE, "").strip()); } catch (RuntimeException e) { why = e.getMessage(); }
        if (keys == null) {
            logged(new Sent(null, 0, "NoCredentials", why == null ? "" : why), library, "(a look)");
            status = 502; body = "{\"message\":" + M.writeValueAsString(Pages.t(UNUSABLE)) + "}";
        } else if (path.endsWith("/models")) {
            StringBuilder data = new StringBuilder();
            String d = Spend.sameDrive(drive);
            for (ModelEntries.Entry e : ModelEntries.all().values())
                if (Spend.sameDrive(e.drive()).equals(d) && !e.model().isBlank() && data.indexOf(M.writeValueAsString(e.model())) < 0)
                    data.append(data.isEmpty() ? "" : ",").append("{\"id\":").append(M.writeValueAsString(e.model())).append(",\"object\":\"model\"}");
            status = 200; body = "{\"object\":\"list\",\"data\":[" + data + "]}";
        } else if (path.endsWith("/health")) { status = 200; body = "{\"status\":\"ok\"}"; }
        else { status = 404; body = "{\"message\":\"Not here.\"}"; }
        byte[] b = body.getBytes(StandardCharsets.UTF_8);
        x.getResponseHeaders().set("Content-Type", "application/json");
        x.sendResponseHeaders(status, b.length);
        try (OutputStream o = x.getResponseBody()) { o.write(b); }
    }

    /** The tokens InvokeModel's answer says it read and wrote, in its headers; null when it says nothing. Same shape as {@link NodeGates#usage}. */
    static long[] tokens(HttpHeaders h) {
        long in = h.firstValue("x-amzn-bedrock-input-token-count").map(BedrockGate::number).orElse(-1L), out = h.firstValue("x-amzn-bedrock-output-token-count").map(BedrockGate::number).orElse(-1L);
        if (in <= 0 && out <= 0) return null;
        return new long[]{Math.max(0, in), 0, Math.max(0, out), 0};
    }

    private static long number(String s) { try { return Long.parseLong(s.strip()); } catch (RuntimeException e) { return -1; } }
}
