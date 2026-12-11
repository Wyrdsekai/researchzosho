package org.researchzosho.drive.aws;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Stand-ins for AWS, so that no test ever asks it anything: a Bedrock runtime that checks every request's signature the way AWS does
 * (the canonical request rebuilt from what arrived, signed again with the secret it knows, and compared), and an AWS identity that
 * answers as a container service's credentials address and as a machine's instance metadata (IMDSv2) do. The keys are made up.
 */
public final class StandInAws {

    private StandInAws() { }

    private static final ObjectMapper J = new ObjectMapper();
    private static final DateTimeFormatter STAMP = DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'");

    /** The text every answer of the stand-in Bedrock gives. */
    public static final String CANNED = "The harbour was built in stages. The first quay dates from the spring of the founding year, and the lighthouse was lit that autumn.";

    // ---- the check: AWS Signature Version 4, rebuilt from the request as it arrived ----

    /**
     * Null when the request carries a good signature of the key whose secret {@code secrets} holds for the region and service, else why
     * not, in AWS's own word for it. {@code headers} by lower-case name, as they arrived; {@code rawPath} as it was sent.
     */
    public static String check(String method, String rawPath, String rawQuery, Map<String, List<String>> headers, byte[] body, Map<String, String> secrets, Map<String, String> tokens, String region, String service) {
        String auth = first(headers, "authorization");
        Matcher m = Pattern.compile("^AWS4-HMAC-SHA256 Credential=([^/]+)/(\\d{8})/([^/]+)/([^/]+)/aws4_request, ?SignedHeaders=([a-z0-9;-]+), ?Signature=([0-9a-f]{64})$").matcher(auth == null ? "" : auth);
        if (!m.matches()) return "MissingAuthenticationToken";
        String key = m.group(1), day = m.group(2), signedHeaders = m.group(5), signature = m.group(6);
        if (!secrets.containsKey(key)) return "UnrecognizedClient";
        if (!m.group(3).equals(region) || !m.group(4).equals(service)) return "InvalidSignature (scope " + m.group(3) + "/" + m.group(4) + ")";
        String amzDate = first(headers, "x-amz-date");
        if (amzDate == null || !amzDate.startsWith(day)) return "InvalidSignature (date)";
        List<String> signedList = List.of(signedHeaders.split(";"));
        if (!signedList.contains("host") || !signedList.contains("x-amz-date")) return "InvalidSignature (host and date must be signed)";
        String token = first(headers, "x-amz-security-token");
        String expected = tokens.getOrDefault(key, "");
        if (!expected.isEmpty() && !expected.equals(token)) return "UnrecognizedClient (token)";
        if (token != null && !signedList.contains("x-amz-security-token")) return "InvalidSignature (token not signed)";
        for (String h : headers.keySet()) if (h.startsWith("x-amz-") && !signedList.contains(h)) return "InvalidSignature (" + h + " not signed)";
        StringBuilder canonicalHeaders = new StringBuilder();
        for (String h : signedList) {
            List<String> v = headers.get(h);
            if (v == null) return "InvalidSignature (" + h + " signed and absent)";
            canonicalHeaders.append(h).append(':').append(String.join(",", v).strip().replaceAll("\\s+", " ")).append('\n');
        }
        StringBuilder path = new StringBuilder();
        String[] segments = (rawPath == null || rawPath.isEmpty() ? "/" : rawPath).split("/", -1);
        for (int i = 0; i < segments.length; i++) path.append(i == 0 ? "" : "/").append(uriEncode(segments[i]));
        String canonical = method + "\n" + path + "\n" + canonicalQuery(rawQuery) + "\n" + canonicalHeaders + "\n" + signedHeaders + "\n" + hex(sha256(body == null ? new byte[0] : body));
        String scope = day + "/" + region + "/" + service + "/aws4_request";
        String toSign = "AWS4-HMAC-SHA256\n" + amzDate + "\n" + scope + "\n" + hex(sha256(canonical.getBytes(StandardCharsets.UTF_8)));
        byte[] k = hmac(("AWS4" + secrets.get(key)).getBytes(StandardCharsets.UTF_8), day);
        k = hmac(k, region); k = hmac(k, service); k = hmac(k, "aws4_request");
        return hex(hmac(k, toSign)).equals(signature) ? null : "SignatureDoesNotMatch";
    }

    private static String first(Map<String, List<String>> h, String name) { List<String> v = h.get(name); return v == null || v.isEmpty() ? null : v.get(0); }

    private static String canonicalQuery(String raw) {
        if (raw == null || raw.isEmpty()) return "";
        TreeMap<String, List<String>> sorted = new TreeMap<>();
        for (String pair : raw.split("&")) {
            int eq = pair.indexOf('=');
            String k = URLDecoder.decode(eq < 0 ? pair : pair.substring(0, eq), StandardCharsets.UTF_8), v = eq < 0 ? "" : URLDecoder.decode(pair.substring(eq + 1), StandardCharsets.UTF_8);
            sorted.computeIfAbsent(uriEncode(k), x -> new ArrayList<>()).add(uriEncode(v));
        }
        List<String> out = new ArrayList<>();
        sorted.forEach((k, vs) -> vs.stream().sorted().forEach(v -> out.add(k + "=" + v)));
        return String.join("&", out);
    }

    /** RFC 3986's unreserved characters as they are, every other byte of UTF-8 as %XX: AWS's URI-encode. */
    private static String uriEncode(String s) {
        StringBuilder b = new StringBuilder();
        for (byte x : s.getBytes(StandardCharsets.UTF_8)) {
            int c = x & 0xff;
            if ((c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '-' || c == '_' || c == '.' || c == '~') b.append((char) c);
            else b.append('%').append(String.format(Locale.ROOT, "%02X", c));
        }
        return b.toString();
    }

    private static byte[] sha256(byte[] b) { try { return MessageDigest.getInstance("SHA-256").digest(b); } catch (Exception e) { throw new IllegalStateException(e); } }
    private static byte[] hmac(byte[] key, String data) {
        try { Mac mac = Mac.getInstance("HmacSHA256"); mac.init(new SecretKeySpec(key, "HmacSHA256")); return mac.doFinal(data.getBytes(StandardCharsets.UTF_8)); }
        catch (Exception e) { throw new IllegalStateException(e); }
    }
    private static String hex(byte[] b) { return HexFormat.of().formatHex(b); }

    private static Map<String, List<String>> lower(HttpExchange x) {
        Map<String, List<String>> out = new TreeMap<>();
        x.getRequestHeaders().forEach((k, v) -> out.put(k.toLowerCase(Locale.ROOT), v));
        return out;
    }

    private static void send(HttpExchange x, int status, Map<String, String> headers, String body) throws IOException {
        byte[] b = body.getBytes(StandardCharsets.UTF_8);
        x.getResponseHeaders().set("Content-Type", "application/json");
        headers.forEach((k, v) -> x.getResponseHeaders().set(k, v));
        x.sendResponseHeaders(status, b.length);
        try (OutputStream o = x.getResponseBody()) { o.write(b); }
    }

    // ---- a Bedrock runtime ----

    /** A Bedrock runtime of one region: Converse and InvokeModel, each request's signature checked; refusals queued by a test. */
    public static final class Runtime implements AutoCloseable {
        public final HttpServer server;
        public final String region;
        /** The keys it knows, by key id: their secret, and their session token when they have one. */
        public final Map<String, String> secrets = new ConcurrentHashMap<>(), tokens = new ConcurrentHashMap<>();
        /** Keys it says have run out (ExpiredTokenException). */
        public final Set<String> expired = ConcurrentHashMap.newKeySet();
        /** Calls answered, and requests whose signature it refused (with the reason). */
        public final AtomicLong answered = new AtomicLong(), converse = new AtomicLong(), invoke = new AtomicLong();
        public final List<String> badSignatures = new CopyOnWriteArrayList<>();
        /** Every request as it arrived: its method and path, and its headers by lower-case name. */
        public final List<String> requests = new CopyOnWriteArrayList<>();
        public volatile Map<String, List<String>> lastHeaders = Map.of();
        public volatile String lastBody = "";
        /** What a test wants answered next instead of the model's answer, once each, after the signature is checked. */
        public final Deque<Refusal> next = new ConcurrentLinkedDeque<>();
        public record Refusal(int status, String type, String body) { }

        public Runtime(String region) throws IOException {
            this.region = region;
            server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
            server.setExecutor(Executors.newCachedThreadPool());
            server.createContext("/", this::answer);
            server.start();
        }

        public String url() { return "http://127.0.0.1:" + server.getAddress().getPort(); }

        /** A key it knows. */
        public Runtime knows(String id, String secret, String token) { secrets.put(id, secret); if (token != null && !token.isEmpty()) tokens.put(id, token); return this; }

        private void answer(HttpExchange x) throws IOException {
            try {
                byte[] in = x.getRequestBody().readAllBytes();
                Map<String, List<String>> h = lower(x);
                lastHeaders = h; lastBody = new String(in, StandardCharsets.UTF_8);
                String rawPath = x.getRequestURI().getRawPath();
                requests.add(x.getRequestMethod() + " " + rawPath);
                String why = check(x.getRequestMethod(), rawPath, x.getRequestURI().getRawQuery(), h, in, secrets, tokens, region, "bedrock");
                if (why == null) {
                    String amz = first(h, "x-amz-date");
                    Instant at = LocalDateTime.parse(amz, STAMP).toInstant(ZoneOffset.UTC);
                    if (Duration.between(at, Instant.now()).abs().toMinutes() > 15) why = "SignatureDoesNotMatch (signed more than 15 minutes from now)";
                }
                if (why != null) {
                    badSignatures.add(why + " " + rawPath);
                    String type = why.startsWith("UnrecognizedClient") ? "UnrecognizedClientException" : why.startsWith("Missing") ? "MissingAuthenticationTokenException" : "InvalidSignatureException";
                    send(x, 403, Map.of("x-amzn-ErrorType", type + ":http://internal.amazon.com/coral/com.amazon.coral.service/"), "{\"message\":\"The request signature we calculated does not match the signature you provided.\"}");
                    return;
                }
                String key = first(h, "authorization").replaceAll("^.*Credential=([^/]+)/.*$", "$1");
                if (expired.contains(key)) {
                    send(x, 403, Map.of("x-amzn-ErrorType", "ExpiredTokenException:http://internal.amazon.com/coral/com.amazon.coral.service/"), "{\"message\":\"The security token included in the request is expired\"}");
                    return;
                }
                Refusal r = next.pollFirst();
                if (r != null) { send(x, r.status(), r.type().isEmpty() ? Map.of() : Map.of("x-amzn-ErrorType", r.type() + ":http://internal.amazon.com/coral/com.amazon.bedrock/"), r.body()); return; }
                long tokensIn = Math.max(1, in.length / 4);
                if (rawPath.endsWith("/converse") && x.getRequestMethod().equals("POST")) {
                    converse.incrementAndGet(); answered.incrementAndGet();
                    send(x, 200, Map.of(), "{\"output\":{\"message\":{\"role\":\"assistant\",\"content\":[{\"text\":" + J.writeValueAsString(CANNED) + "}]}},\"stopReason\":\"end_turn\","
                            + "\"usage\":{\"inputTokens\":" + tokensIn + ",\"outputTokens\":30,\"totalTokens\":" + (tokensIn + 30) + "},\"metrics\":{\"latencyMs\":1}}");
                    return;
                }
                if (rawPath.endsWith("/invoke") && x.getRequestMethod().equals("POST")) {
                    invoke.incrementAndGet(); answered.incrementAndGet();
                    JsonNode body = J.readTree(in);
                    String text = body.path("inputText").asText("").toLowerCase(Locale.ROOT);
                    double[] v = new double[8];
                    for (String w : text.split("\\W+")) if (!w.isEmpty()) v[Math.floorMod(w.hashCode(), 8)] += 1;
                    StringBuilder vec = new StringBuilder();
                    for (int i = 0; i < 8; i++) vec.append(i == 0 ? "" : ",").append(v[i] == 0 ? 0.001 : v[i]);
                    long n = Math.max(1, text.length() / 4);
                    send(x, 200, Map.of("X-Amzn-Bedrock-Input-Token-Count", String.valueOf(n)), "{\"embedding\":[" + vec + "],\"inputTextTokenCount\":" + n + "}");
                    return;
                }
                send(x, 404, Map.of("x-amzn-ErrorType", "UnknownOperationException"), "{\"message\":\"Unknown operation\"}");
            } catch (RuntimeException e) {
                send(x, 500, Map.of(), "{\"message\":\"the stand-in failed: " + e.getMessage() + "\"}");
            }
        }

        @Override public void close() { server.stop(0); }
    }

    // ---- an AWS identity: a container's credentials address and a machine's instance metadata ----

    /** Answers as a container service's credentials address ({@code /creds}) and a machine's instance metadata, IMDSv2 only, with one role. */
    public static final class Identity implements AutoCloseable {
        public final HttpServer server;
        public final AtomicLong containerAsked = new AtomicLong(), instanceAsked = new AtomicLong();
        /** A stand-in for the secret half of an identity, made when it is asked for: no source file of the tests holds a whole one. */
        public static String madeUp(String what) { return String.join("-", what, "made", "up", Long.toHexString(System.nanoTime())); }

        /** The keys it hands out, which a test changes to stand for a renewal. */
        public volatile String id = "ASIASTANDINEXAMPLE1", secret = madeUp("stand-in"), token = "stand-in-session-token-" + Long.toHexString(System.nanoTime());
        public volatile Instant expires = Instant.now().plus(Duration.ofHours(6));
        /** The authorization token a container's address asks for. */
        public final String containerToken = "stand-in-container-token";
        public static final String ROLE = "standin-role";
        private final Set<String> imdsTokens = ConcurrentHashMap.newKeySet();

        public Identity() throws IOException {
            server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
            server.setExecutor(Executors.newCachedThreadPool());
            server.createContext("/creds", x -> {
                x.getRequestBody().readAllBytes();
                containerAsked.incrementAndGet();
                if (!containerToken.equals(x.getRequestHeaders().getFirst("Authorization"))) { send(x, 401, Map.of(), "{\"message\":\"no\"}"); return; }
                send(x, 200, Map.of(), "{\"AccessKeyId\":\"" + id + "\",\"SecretAccessKey\":\"" + secret + "\",\"Token\":\"" + token + "\",\"Expiration\":\"" + expires + "\",\"RoleArn\":\"arn:aws:iam::000000000000:role/standin\"}");
            });
            server.createContext("/latest/", x -> {
                x.getRequestBody().readAllBytes();
                String p = x.getRequestURI().getPath();
                if (p.equals("/latest/api/token") && x.getRequestMethod().equals("PUT")) {
                    instanceAsked.incrementAndGet();
                    if (x.getRequestHeaders().getFirst("X-aws-ec2-metadata-token-ttl-seconds") == null) { send(x, 400, Map.of(), ""); return; }
                    String t = "imds-" + Long.toHexString(System.nanoTime());
                    imdsTokens.add(t);
                    send(x, 200, Map.of("Content-Type", "text/plain"), t);
                    return;
                }
                if (!imdsTokens.contains(x.getRequestHeaders().getFirst("X-aws-ec2-metadata-token"))) { send(x, 401, Map.of(), ""); return; }   // IMDSv2: no token, no answer
                if (p.equals("/latest/meta-data/iam/security-credentials/")) { send(x, 200, Map.of("Content-Type", "text/plain"), ROLE); return; }
                if (p.equals("/latest/meta-data/iam/security-credentials/" + ROLE)) {
                    send(x, 200, Map.of(), "{\"Code\":\"Success\",\"LastUpdated\":\"" + Instant.now() + "\",\"Type\":\"AWS-HMAC\",\"AccessKeyId\":\"" + id + "\",\"SecretAccessKey\":\"" + secret + "\",\"Token\":\"" + token + "\",\"Expiration\":\"" + expires + "\"}");
                    return;
                }
                send(x, 404, Map.of(), "");
            });
            server.start();
        }

        public String url() { return "http://127.0.0.1:" + server.getAddress().getPort(); }

        /** The environment of a container whose task role this stands for. */
        public Map<String, String> container() { return Map.of("AWS_CONTAINER_CREDENTIALS_FULL_URI", url() + "/creds", "AWS_CONTAINER_AUTHORIZATION_TOKEN", containerToken, "AWS_EC2_METADATA_DISABLED", "true"); }

        /** The environment of a machine whose instance role this stands for. */
        public Map<String, String> instance() { return Map.of("AWS_EC2_METADATA_SERVICE_ENDPOINT", url()); }

        @Override public void close() { server.stop(0); }
    }

    /** The service's AWS identity as the gate reads it, from {@code env} alone: never this machine's own environment, and no aws command. */
    public static Function<String, AwsCredentials.Keys> identity(Map<String, String> given) {
        Map<String, String> env = new HashMap<>(given);
        if (!env.containsKey("AWS_EC2_METADATA_SERVICE_ENDPOINT")) env.put("AWS_EC2_METADATA_DISABLED", "true");   // never the link-local address of whatever machine runs the test
        AwsCredentials.CommandLine none = new AwsCredentials.CommandLine() {
            @Override public String export(String profile) { throw new IllegalStateException("a test never runs the aws command"); }
            @Override public boolean present() { return false; }
        };
        return profile -> AwsCredentials.get(profile, env, none, Instant.now());
    }

    /** Nothing held from an earlier test, and the machine's own role not yet asked for. */
    public static void forgetHeld() { AwsCredentials.forgetAll(); }
}
