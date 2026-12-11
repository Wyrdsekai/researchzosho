package org.researchzosho.librarian;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.classic.spi.ThrowableProxyUtil;
import ch.qos.logback.core.read.ListAppender;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.researchzosho.Config;
import org.researchzosho.drive.Gated;
import org.researchzosho.drive.aws.AwsCredentials;
import org.researchzosho.drive.aws.StandInAws;
import org.researchzosho.tools.Addresses;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Amazon Bedrock for the libraries of an account service (0.8.8), against stand-ins only: a Bedrock runtime that checks each request's
 * signature as AWS does, and the service's AWS identity from a container's credentials address and a machine's instance metadata.
 * The gate signs a library's call with the service's identity, which no library holds; counts it from Converse's own usage, or InvokeModel's
 * counts, at the model entry's prices; signs nothing for a call of no use, past its cap or for a model no entry names; and tells the person
 * the service's words for anything AWS refused, with no AWS resource or account number in them.
 */
class BedrockGateTest {
    static final ObjectMapper M = new ObjectMapper();
    static final String MODEL = "anthropic.claude-example-v1:0", TITAN = "amazon.titan-embed-text-v2:0";
    final HttpClient c = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();
    final List<String> set = new ArrayList<>();
    StandInAws.Runtime aws; StandInAws.Identity id; AccountStore store; NodeGates gates;

    void start(Path tmp) throws Exception {
        StandInAws.forgetHeld();
        id = new StandInAws.Identity();
        aws = new StandInAws.Runtime("eu-west-1").knows(id.id, id.secret, id.token);
        set("RESEARCHZOSHO_DRIVE", "bedrock:eu-west-1"); set("RESEARCHZOSHO_MODEL", MODEL);
        set(ModelEntries.key(ModelEntries.DEFAULT, "PRICES"), "3/15/0.3");   // dollars a million: three millionths of a dollar a token read
        set(BedrockGate.ENDPOINT, aws.url());   // the service's own endpoint, where its signed calls go in place of AWS's
        BedrockGate.KEYS = StandInAws.identity(id.container());   // the service's identity: its container's task role
        BedrockGate.SAID.clear();   // what an earlier test had logged is said again
        store = AccountStore.open(tmp.resolve("accounts.db").toString());
        gates = NodeGates.of(store);
    }

    void set(String key, String value) throws IOException { Config.set(key, value); set.add(key); }

    @AfterEach void stop() throws Exception {
        for (String k : set) Config.set(k, "");
        Config.provide(Map.of());
        BedrockGate.KEYS = AwsCredentials::get;
        StandInAws.forgetHeld();
        if (gates != null) gates.close();
        if (store != null) store.close();
        if (aws != null) aws.close();
        if (id != null) id.close();
    }

    AccountStore.Use use(String account, long ceiling) throws IOException {
        AccountStore.Use u = new AccountStore.Use(AccountStore.id("use_"), account, "lib_" + account, SpendPurse.RESEARCH, "", "operator", "", 0, 0, ceiling, -1, "open", "", System.currentTimeMillis(), 0, 0);
        store.addUse(u);
        return u;
    }

    /** The address the library of {@code library} is given for the service's Bedrock. */
    String given(String library) {
        Map<String, String> env = new HashMap<>(Map.of("RESEARCHZOSHO_DRIVE", "bedrock:eu-west-1"));
        gates.rewrite(env, library);
        return env.get("RESEARCHZOSHO_DRIVE");
    }

    HttpResponse<String> call(String url, String use, String body, Map<String, String> headers) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(url)).header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(body));
        if (use != null) b.header(Gated.USE, use);
        headers.forEach(b::header);
        return c.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    static String converse(String words) { return "{\"messages\":[{\"role\":\"user\",\"content\":[{\"text\":\"" + words + "\"}]}],\"inferenceConfig\":{\"maxTokens\":100}}"; }
    static String path(String model, String op) { return "/model/" + model.replace(":", "%3A") + "/" + op; }

    List<AccountStore.MonthTotal> month(String account) throws IOException { return store.month(account, AccountStore.month(System.currentTimeMillis())); }

    // ---- the instrument ----

    @Test
    void theStandInsCheckIsAwssOwnSignatureMadeByAwssOwnSigner() {
        // SigV4Test's first case: botocore's SigV4Auth signed it with AWS's example key at a fixed time
        Map<String, List<String>> h = new HashMap<>(Map.of("content-type", List.of("application/json"), "host", List.of("bedrock-runtime.us-east-1.amazonaws.com"), "x-amz-date", List.of("20260102T030405Z"),
                "x-amz-security-token", List.of("TOKENEXAMPLE+/="), "authorization", List.of("AWS4-HMAC-SHA256 Credential=AKIDEXAMPLE/20260102/us-east-1/bedrock/aws4_request, SignedHeaders=content-type;host;x-amz-date;x-amz-security-token, Signature=4af23517bfb7dca74e975015113d78ec39b177ace450aa93327b339979cbbf93")));
        byte[] body = "{\"messages\":[{\"role\":\"user\",\"content\":[{\"text\":\"hi\"}]}]}".getBytes(StandardCharsets.UTF_8);
        Map<String, String> secrets = Map.of("AKIDEXAMPLE", "wJalrXUtnFEMI/K7MDENG+bPxRfiCYEXAMPLEKEY"), tokens = Map.of("AKIDEXAMPLE", "TOKENEXAMPLE+/=");
        String path = "/model/anthropic.claude-sonnet-4-20250514-v1%3A0/converse";
        assertNull(StandInAws.check("POST", path, null, h, body, secrets, tokens, "us-east-1", "bedrock"), "AWS's own signer's signature passes the stand-in's check");
        assertEquals("SignatureDoesNotMatch", StandInAws.check("POST", path, null, h, "{}".getBytes(StandardCharsets.UTF_8), secrets, tokens, "us-east-1", "bedrock"), "another body");
        assertEquals("SignatureDoesNotMatch", StandInAws.check("POST", path, null, h, body, Map.of("AKIDEXAMPLE", "another secret"), tokens, "us-east-1", "bedrock"), "another secret");
        assertEquals("SignatureDoesNotMatch", StandInAws.check("POST", path.replace("%3A", ":"), null, h, body, secrets, tokens, "us-east-1", "bedrock"), "the path as signed, encoded once more");
        assertNotNull(StandInAws.check("POST", path, null, h, body, secrets, tokens, "eu-west-1", "bedrock"), "another region");
        Map<String, List<String>> unsigned = new HashMap<>(h); unsigned.remove("authorization");
        assertEquals("MissingAuthenticationToken", StandInAws.check("POST", path, null, unsigned, body, secrets, tokens, "us-east-1", "bedrock"));
    }

    // ---- what a library is given ----

    @Test
    void aServicesBedrockIsGivenToALibraryAsItsGatesAddressAndNothingOfAwsComesDown(@TempDir Path tmp) throws Exception {
        start(tmp);
        set("RESEARCHZOSHO_BEDROCK_REGION", "eu-west-1"); set("RESEARCHZOSHO_BEDROCK_PROFILE", "service");
        Map<String, String> env = new HashMap<>(Map.of("RESEARCHZOSHO_DRIVE", "bedrock:eu-west-1", "RESEARCHZOSHO_EMBED", "bedrock", "RESEARCHZOSHO_JOB_DRIVES", "bedrock:us-east-1,https://api.example/v1"));
        gates.rewrite(env, "lib_acct_g");
        String at = gates.base() + Gated.LIB + "lib_acct_g" + Gated.PATH + "https/";
        assertEquals(at + "bedrock-runtime.eu-west-1.amazonaws.com", env.get("RESEARCHZOSHO_DRIVE"));
        assertEquals(at + "bedrock-runtime.eu-west-1.amazonaws.com", env.get("RESEARCHZOSHO_EMBED"), "the word with the service's region");
        assertEquals(at + "bedrock-runtime.us-east-1.amazonaws.com," + at + "api.example/v1", env.get("RESEARCHZOSHO_JOB_DRIVES"), "each setting's own region");

        // what comes down to a library's process: no AWS variable, none of the service's Bedrock settings, and the mark of a library under a service
        Map<String, String> down = new HashMap<>(Map.of("AWS_ACCESS_KEY_ID", "AKIDEXAMPLE", "AWS_SECRET_ACCESS_KEY", "s", "AWS_SESSION_TOKEN", "t", "AWS_PROFILE", "service",
                "AWS_CONTAINER_CREDENTIALS_RELATIVE_URI", "/v2/credentials/x", "AWS_CONTAINER_CREDENTIALS_FULL_URI", "http://169.254.170.23/v1/credentials", "AWS_CONTAINER_AUTHORIZATION_TOKEN", "x",
                "AWS_EC2_METADATA_SERVICE_ENDPOINT", "http://169.254.169.254", "AWS_SHARED_CREDENTIALS_FILE", "/home/user/.aws/credentials", "PATH", "/usr/bin"));
        down.put(BedrockGate.ENDPOINT, "https://vpce.example"); down.put(BedrockGate.PROFILE, "service"); down.put("RESEARCHZOSHO_BEDROCK_REGION", "eu-west-1");
        ChildLibraries.handedDown(down, "/home/user/lib", "/home/user/home", "127.0.0.1", gates, "lib_acct_g");
        for (String k : down.keySet()) assertFalse(k.startsWith("AWS_") || k.startsWith("RESEARCHZOSHO_BEDROCK_"), k + " came down to a library");
        assertTrue(down.get("RESEARCHZOSHO_DRIVE").startsWith(at + "bedrock-runtime.eu-west-1"), down.get("RESEARCHZOSHO_DRIVE"));
        assertFalse(down.get(Gated.SEARCH_GATE).isBlank(), "the mark AwsCredentials reads: a library under a service reads no AWS identity");
        assertEquals("/usr/bin", down.get("PATH"));
    }

    @Test
    void theAddressesOfTheContainersAndTheMachinesCredentialsAreRefusedToALibrarysWeb() {
        Map<String, String> where = Map.of("ecs.example", "169.254.170.2", "eks.example", "169.254.170.23", "imds.example", "169.254.169.254", "imds6.example", "fd00:ec2::254", "eks6.example", "fd00:ec2::23");
        WebGate g = new WebGate("lib_x", Set.of(), h -> { try { return new InetAddress[]{InetAddress.getByName(where.getOrDefault(h, h))}; } catch (UnknownHostException e) { return new InetAddress[0]; } }, Addresses::kind);
        for (Map.Entry<String, String> e : where.entrySet()) {
            for (String host : new String[]{e.getKey(), e.getValue()}) {
                WebGate.Decision d = g.check(host, 80);
                assertNull(d.to(), host + " is reached by a library");
                assertTrue(d.why().contains("which a library of this service does not reach"), d.why());
            }
        }
    }

    // ---- a call ----

    @Test
    void aConverseCallIsSignedWithTheServicesIdentityAndCountedFromItsOwnUsageAtTheEntrysPrices(@TempDir Path tmp) throws Exception {
        start(tmp);
        AccountStore.Use u = use("acct_a", -1);
        String body = converse("When was the lighthouse lit?");
        // the library's own credentials, if it had any, and headers that would move the call: none of them goes on
        HttpResponse<String> r = call(given(u.library()) + path(MODEL, "converse"), u.id(), body, Map.of("Authorization", "Bearer the-librarys-own", "X-Amz-Security-Token", "the-librarys-token", "X-Amz-Date", "20200101T000000Z", "X-Forwarded-Host", "elsewhere.example"));
        assertEquals(200, r.statusCode(), r.body());
        assertTrue(r.body().contains("lighthouse"), "the answer passed on as it came");
        assertEquals(List.of(), aws.badSignatures, "every request's signature checked as AWS checks it");
        assertEquals(1, aws.converse.get());
        assertEquals(List.of("POST " + path(MODEL, "converse")), aws.requests);
        assertTrue(aws.lastHeaders.get("authorization").get(0).startsWith("AWS4-HMAC-SHA256 Credential=" + id.id + "/"), "signed with the service's identity");
        assertEquals(List.of(id.token), aws.lastHeaders.get("x-amz-security-token"), "its token, not the library's");
        assertNull(aws.lastHeaders.get("x-forwarded-host"));
        assertEquals(body, aws.lastBody, "the body as the library sent it");
        List<AccountStore.MonthTotal> m = month("acct_a");
        assertEquals(1, m.size());
        AccountStore.MonthTotal t = m.get(0);
        long in = Math.max(1, body.length() / 4);
        assertEquals("model", t.kind()); assertEquals(1, t.quantity()); assertEquals(0, t.estimated(), "Converse's own usage");
        assertEquals(in + 30, t.tokens());
        assertEquals(in * 3 + 30 * 15, t.micros(), "at the entry's prices: $3 and $15 a million");
        assertEquals(t.micros(), store.useSpent(u.id()));
        assertEquals(1, id.containerAsked.get(), "the identity fetched once and held");
        call(given(u.library()) + path(MODEL, "converse"), u.id(), body, Map.of());
        assertEquals(1, id.containerAsked.get());
        assertEquals(List.of(), aws.badSignatures);
        // Converse's cache, read and written, counted as Anthropic's is: within what was read, the reads as cached, the writes as written
        assertArrayEquals(new long[]{170, 50, 30, 20}, NodeGates.usage("{\"usage\":{\"inputTokens\":100,\"cacheReadInputTokens\":50,\"cacheWriteInputTokens\":20,\"outputTokens\":30,\"totalTokens\":200}}".getBytes(StandardCharsets.UTF_8), "application/json"));
    }

    @Test
    void anEmbeddingIsSignedAndCountedFromInvokeModelsOwnCounts(@TempDir Path tmp) throws Exception {
        start(tmp);
        Config.provide(Map.of("RESEARCHZOSHO_EMBED", "bedrock:eu-west-1"));   // provided: the suite's environment pins embed off, and outranks a setting
        set(ModelEntries.key("titan", "DRIVE"), "bedrock:eu-west-1"); set(ModelEntries.key("titan", "MODEL"), TITAN); set(ModelEntries.key("titan", "PRICES"), "0.02/0");
        AccountStore.Use u = use("acct_e", -1);
        String text = "the lighthouse of the harbour ".repeat(200);
        HttpResponse<String> r = call(given(u.library()) + path(TITAN, "invoke"), u.id(), "{\"inputText\":\"" + text + "\",\"dimensions\":256,\"normalize\":true}", Map.of());
        assertEquals(200, r.statusCode(), r.body());
        assertTrue(M.readTree(r.body()).path("embedding").isArray());
        assertEquals(List.of(), aws.badSignatures);
        AccountStore.MonthTotal t = month("acct_e").get(0);
        long counted = text.length() / 4;
        assertEquals(counted, t.tokens(), "the count InvokeModel's answer gives in its headers");
        assertEquals(0, t.estimated());
        assertEquals(Math.round(counted * 0.02), t.micros(), "at the titan entry's price");
        // InvokeModel only for the embedding model the service's embed setting names at this address: Titan Text Embeddings V2 by default
        set(ModelEntries.key("titan", "DRIVE"), ""); set(ModelEntries.key("titan", "MODEL"), "");
        assertTrue(BedrockGate.embeddings("https://bedrock-runtime.eu-west-1.amazonaws.com", TITAN));
        assertFalse(BedrockGate.embeddings("https://bedrock-runtime.eu-west-1.amazonaws.com", "cohere.embed-english-v3"), "another model");
        assertFalse(BedrockGate.embeddings("https://bedrock-runtime.us-east-1.amazonaws.com", TITAN), "another region than the embed setting's");
        Config.provide(Map.of("RESEARCHZOSHO_EMBED", "http://127.0.0.1:2"));
        assertFalse(BedrockGate.embeddings("https://bedrock-runtime.eu-west-1.amazonaws.com", TITAN), "embeddings not on Bedrock: no InvokeModel at all");
    }

    // ---- only the calls the program makes, as it makes them ----

    /** The reader's case (review of 2026-12-09): a body naming an S3 object and a guardrail was signed and sent as it was. */
    @Test
    void aBodyNamingAnS3ObjectAndAGuardrailIsRefusedAndNothingIsSentOrCounted(@TempDir Path tmp) throws Exception {
        start(tmp);
        AccountStore.Use u = use("acct_s3", -1);
        Logger gateLog = (Logger) LoggerFactory.getLogger(NodeGates.class);
        ListAppender<ILoggingEvent> logged = new ListAppender<>(); logged.start(); gateLog.addAppender(logged);
        String body = "{\"messages\":[{\"role\":\"user\",\"content\":[{\"text\":\"read this\"},{\"document\":{\"format\":\"txt\",\"name\":\"notes\",\"source\":{\"s3Location\":{\"uri\":\"s3://some-private-bucket/backup/accounts.db\",\"bucketOwner\":\"111122223333\"}}}}]}],"
                + "\"guardrailConfig\":{\"guardrailIdentifier\":\"arn:aws:bedrock:eu-west-1:444455556666:guardrail/abc\",\"guardrailVersion\":\"1\"},\"inferenceConfig\":{\"maxTokens\":50}}";
        HttpResponse<String> r;
        try { r = call(given(u.library()) + path(MODEL, "converse"), u.id(), body, Map.of()); }
        finally { gateLog.detachAppender(logged); }
        assertEquals(403, r.statusCode(), r.body());
        assertEquals(BedrockGate.NOT_OURS, M.readTree(r.body()).path("error").path("message").asText());
        assertEquals(List.of(), aws.requests, "nothing reached AWS's stand-in");
        assertTrue(month("acct_s3").isEmpty(), "nothing counted");
        assertTrue(logged.list.stream().anyMatch(e -> e.getFormattedMessage().contains("carries the field s3Location")), "whoever runs the service reads what it carried");
    }

    @Test
    void everyFieldTheProgramNeverWritesIsRefusedAtTheGateAndWhatItWritesPasses(@TempDir Path tmp) throws Exception {
        start(tmp);
        Config.provide(Map.of("RESEARCHZOSHO_EMBED", "bedrock:eu-west-1"));   // provided: the suite's environment pins embed off, and outranks a setting
        AccountStore.Use u = use("acct_shape", -1);
        String at = given(u.library());
        String msg = "{\"role\":\"user\",\"content\":[{\"text\":\"hi\"}]}";
        Map<String, String> refused = new LinkedHashMap<>();
        refused.put("s3Location in a picture", "{\"messages\":[{\"role\":\"user\",\"content\":[{\"image\":{\"format\":\"png\",\"source\":{\"s3Location\":{\"uri\":\"s3://b/k.png\"}}}}]}]}");
        refused.put("bucketOwner anywhere", "{\"messages\":[" + msg + "],\"inferenceConfig\":{\"maxTokens\":5,\"bucketOwner\":\"111122223333\"}}");
        refused.put("a document, even as bytes", "{\"messages\":[{\"role\":\"user\",\"content\":[{\"document\":{\"format\":\"txt\",\"name\":\"n\",\"source\":{\"bytes\":\"aGk=\"}}}]}]}");
        refused.put("guardrailConfig", "{\"messages\":[" + msg + "],\"guardrailConfig\":{\"guardrailIdentifier\":\"g\",\"guardrailVersion\":\"1\"}}");
        refused.put("performanceConfig", "{\"messages\":[" + msg + "],\"performanceConfig\":{\"latency\":\"optimized\"}}");
        refused.put("serviceTier", "{\"messages\":[" + msg + "],\"serviceTier\":{\"type\":\"priority\"}}");
        refused.put("promptVariables", "{\"messages\":[" + msg + "],\"promptVariables\":{\"x\":{\"text\":\"y\"}}}");
        refused.put("additionalModelRequestFields", "{\"messages\":[" + msg + "],\"additionalModelRequestFields\":{\"anthropic_beta\":[\"context-1m-2025-08-07\"]}}");
        refused.put("a cache point", "{\"messages\":[{\"role\":\"user\",\"content\":[{\"text\":\"hi\"},{\"cachePoint\":{\"type\":\"default\"}}]}]}");
        refused.put("topK, which the program does not write in inferenceConfig", "{\"messages\":[" + msg + "],\"inferenceConfig\":{\"maxTokens\":5,\"topK\":3}}");
        refused.put("a picture given by its address", "{\"messages\":[{\"role\":\"user\",\"content\":[{\"image\":{\"format\":\"png\",\"source\":{\"bytes\":\"aGk=\",\"uri\":\"https://x.example/p.png\"}}}]}]}");
        refused.put("a system block that is not text", "{\"system\":[{\"guardContent\":{\"text\":{\"text\":\"x\"}}}],\"messages\":[" + msg + "]}");
        refused.put("a tool choice of auto", "{\"messages\":[" + msg + "],\"toolConfig\":{\"tools\":[{\"toolSpec\":{\"name\":\"t\",\"description\":\"t\",\"inputSchema\":{\"json\":{}}}}],\"toolChoice\":{\"auto\":{}}}}");
        for (Map.Entry<String, String> e : refused.entrySet()) {
            HttpResponse<String> r = call(at + path(MODEL, "converse"), u.id(), e.getValue(), Map.of());
            assertEquals(403, r.statusCode(), e.getKey() + ": " + r.body());
            assertEquals(BedrockGate.NOT_OURS, M.readTree(r.body()).path("error").path("message").asText(), e.getKey());
        }
        // the embedding request the same way: only Titan's or Cohere's fields as the program writes them; InvokeModel only for that model
        HttpResponse<String> extra = call(at + path(TITAN, "invoke"), u.id(), "{\"inputText\":\"hi\",\"embeddingTypes\":[\"binary\"]}", Map.of());
        assertEquals(403, extra.statusCode(), extra.body());
        HttpResponse<String> chatByInvoke = call(at + path(MODEL, "invoke"), u.id(), "{\"anthropic_version\":\"bedrock-2023-05-31\",\"max_tokens\":5,\"messages\":[]}", Map.of());
        assertEquals(403, chatByInvoke.statusCode(), "InvokeModel for a chat model: " + chatByInvoke.body());
        assertEquals(BedrockGate.NOT_NAMED, M.readTree(chatByInvoke.body()).path("error").path("message").asText());
        // the path whole, with no query: a path that ends as the program's does is not one of them
        for (String p : new String[]{"/guardrail/g/version/1/apply/.." + path(MODEL, "converse"), path(MODEL, "converse") + "?Action=ListFoundationModels"}) {
            HttpResponse<String> r = call(at + p, u.id(), converse("hi"), Map.of());
            assertEquals(403, r.statusCode(), p + ": " + r.body());
        }
        assertEquals(List.of(), aws.requests, "not one of them reached AWS's stand-in");
        assertTrue(month("acct_shape").isEmpty(), "nor was counted");
        // and what the program writes passes: a Converse request with every kind it writes, and both embedding requests
        String ours = "{\"system\":[{\"text\":\"be brief\"}],\"messages\":[{\"role\":\"user\",\"content\":[{\"text\":\"look\"},{\"image\":{\"format\":\"jpeg\",\"source\":{\"bytes\":\"aGk=\"}}}]},"
                + "{\"role\":\"assistant\",\"content\":[{\"text\":\"a call\"},{\"toolUse\":{\"toolUseId\":\"t1\",\"name\":\"search\",\"input\":{\"q\":\"x\"}}}]},"
                + "{\"role\":\"user\",\"content\":[{\"toolResult\":{\"toolUseId\":\"t1\",\"content\":[{\"text\":\"found\"}]}}]}],"
                + "\"inferenceConfig\":{\"maxTokens\":50,\"temperature\":0.2,\"topP\":0.9,\"stopSequences\":[\"END\"]},"
                + "\"toolConfig\":{\"tools\":[{\"toolSpec\":{\"name\":\"search\",\"description\":\"search\",\"inputSchema\":{\"json\":{\"type\":\"object\"}}}}],\"toolChoice\":{\"tool\":{\"name\":\"search\"}}}}";
        assertEquals(200, call(at + path(MODEL, "converse"), u.id(), ours, Map.of()).statusCode());
        assertEquals(200, call(at + path(TITAN, "invoke"), u.id(), "{\"inputText\":\"hi\",\"dimensions\":256,\"normalize\":true}", Map.of()).statusCode());
        assertEquals(List.of(), aws.badSignatures);
        assertEquals(2, aws.answered.get());
    }

    /**
     * What is checked is what is sent: a body read strictly (a field twice, anything after the one object, is not the program's), and
     * when it passes, the checked body as this program writes it goes on, never the library's own bytes, which another reader could read
     * otherwise (the first of two fields, the second object).
     */
    @Test
    void whatIsCheckedIsWhatIsSignedAndSentReadStrictly(@TempDir Path tmp) throws Exception {
        start(tmp);
        AccountStore.Use u = use("acct_strict", -1);
        String at = given(u.library());
        String s3 = "{\"role\":\"user\",\"content\":[{\"image\":{\"format\":\"png\",\"source\":{\"s3Location\":{\"uri\":\"s3://b/k.png\",\"bucketOwner\":\"111122223333\"}}}}]}",
                plain = "{\"role\":\"user\",\"content\":[{\"text\":\"hi\"}]}";
        Map<String, String> refused = new LinkedHashMap<>();
        refused.put("two lists of messages, s3Location in the first", "{\"messages\":[" + s3 + "],\"messages\":[" + plain + "]}");
        refused.put("two lists of messages, s3Location in the second", "{\"messages\":[" + plain + "],\"messages\":[" + s3 + "]}");
        refused.put("a field twice inside a block", "{\"messages\":[{\"role\":\"user\",\"content\":[{\"text\":\"hi\",\"text\":\"there\"}]}]}");
        refused.put("a second object after the first", "{\"messages\":[" + plain + "]}{\"messages\":[" + s3 + "]}");
        for (Map.Entry<String, String> e : refused.entrySet()) {
            HttpResponse<String> r = call(at + path(MODEL, "converse"), u.id(), e.getValue(), Map.of());
            assertEquals(403, r.statusCode(), e.getKey() + ": " + r.body());
            assertEquals(BedrockGate.NOT_OURS, M.readTree(r.body()).path("error").path("message").asText(), e.getKey());
        }
        HttpResponse<String> get = c.send(HttpRequest.newBuilder(URI.create(at + path(MODEL, "converse"))).header(Gated.USE, u.id()).GET().build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(403, get.statusCode(), "a GET: " + get.body());
        assertEquals(List.of(), aws.requests, "not one of them reached AWS's stand-in");
        assertTrue(month("acct_strict").isEmpty(), "nor was counted");
        assertEquals("the method GET", BedrockGate.check("GET", URI.create("https://bedrock-runtime.eu-west-1.amazonaws.com" + path(MODEL, "converse")), "https://bedrock-runtime.eu-west-1.amazonaws.com", MODEL, converse("hi").getBytes(StandardCharsets.UTF_8)).refusal().why());
        // a body that passes, sent with odd spacing and an escaped letter: it arrives as this program writes it, signed as it arrives
        String odd = "{ \"messages\" : [ { \"role\" : \"user\" ,\n \"content\" : [ { \"text\" : \"caf\\u00e9 \\u00e9t\\u00e9\" } ] } ] ,\t\"inferenceConfig\" : { \"maxTokens\" : 5 } }";
        HttpResponse<String> ok = call(at + path(MODEL, "converse"), u.id(), odd, Map.of());
        assertEquals(200, ok.statusCode(), ok.body());
        assertEquals(M.writeValueAsString(M.readTree(odd)), aws.lastBody, "the checked body as the program writes it");
        assertEquals("{\"messages\":[{\"role\":\"user\",\"content\":[{\"text\":\"caf\u00e9 \u00e9t\u00e9\"}]}],\"inferenceConfig\":{\"maxTokens\":5}}", aws.lastBody);
        assertEquals(List.of(), aws.badSignatures, "and its signature checks");
        assertEquals(1, month("acct_strict").get(0).quantity());
    }

    /** AWS's answer to a request it could not verify may quote what it was sent, the session token among it: none of the identity's values is logged or passed on. */
    @Test
    void awsTextThatQuotesTheIdentitysValuesIsLoggedAndPassedOnWithoutThem(@TempDir Path tmp) throws Exception {
        start(tmp);
        AccountStore.Use u = use("acct_q", -1);
        String at = given(u.library());
        Logger gateLog = (Logger) LoggerFactory.getLogger(BedrockGate.class);
        Level was = gateLog.getLevel();
        ListAppender<ILoggingEvent> logged = new ListAppender<>(); logged.start(); gateLog.addAppender(logged); gateLog.setLevel(Level.ALL);
        String quoted = "The request signature we calculated does not match the signature you provided. The canonical string for this request should have been 'POST\\n/model/x/converse\\n\\nx-amz-security-token:" + id.token
                + "\\n' and the key " + id.id + " with " + id.secret;
        try {
            aws.next.add(new StandInAws.Runtime.Refusal(403, "InvalidSignatureException", "{\"message\":" + M.writeValueAsString(quoted) + "}"));
            HttpResponse<String> r = call(at + path(MODEL, "converse"), u.id(), converse("hi"), Map.of());
            assertEquals(403, r.statusCode());
            aws.next.add(new StandInAws.Runtime.Refusal(400, "ValidationException", "{\"message\":" + M.writeValueAsString(quoted) + "}"));
            HttpResponse<String> passed = call(at + path(MODEL, "converse"), u.id(), converse("hi"), Map.of());
            assertEquals(400, passed.statusCode());
            for (String v : new String[]{id.token, id.id, id.secret}) assertFalse(r.body().contains(v) || passed.body().contains(v), "a value of the identity passed on to the library");
            assertTrue(passed.body().contains("The request signature we calculated"), "the rest of AWS's words: " + passed.body());
        } finally { gateLog.detachAppender(logged); gateLog.setLevel(was); }
        String log = String.join("\n", logged.list.stream().map(ILoggingEvent::getFormattedMessage).toList());
        assertTrue(log.contains("InvalidSignatureException") && log.contains("canonical string"), "the instrument: AWS's text was logged:\n" + log);
        for (String v : new String[]{id.token, id.id, id.secret}) assertFalse(log.contains(v), "a value of the identity in the log:\n" + log);
    }

    @Test
    void nothingIsSignedForACallOfNoUseOrPastItsCapOrForAModelNoEntryNamesAndTheLooksAreAnsweredHere(@TempDir Path tmp) throws Exception {
        start(tmp);
        AccountStore.Use u = use("acct_n", -1);
        String at = given(u.library());
        assertEquals(403, call(at + path(MODEL, "converse"), null, converse("hi"), Map.of()).statusCode(), "no use");
        HttpResponse<String> unnamed = call(at + path("meta.llama-example-v1:0", "converse"), u.id(), converse("hi"), Map.of());
        assertEquals(403, unnamed.statusCode());
        assertTrue(unnamed.body().contains("That model is not one this library's entries name."), unnamed.body());
        assertEquals(403, call(at + path(MODEL, "converse-stream"), u.id(), converse("hi"), Map.of()).statusCode(), "the program does not stream from Bedrock: not passed");
        AccountStore.Use capped = use("acct_n2", 1);   // a millionth of a dollar: no call's most fits
        HttpResponse<String> over = call(given(capped.library()) + path(MODEL, "converse"), capped.id(), converse("hi"), Map.of());
        assertEquals(402, over.statusCode(), over.body());
        // a look costs nothing and goes nowhere: the models the service's entries name at this address
        HttpResponse<String> look = c.send(HttpRequest.newBuilder(URI.create(at + "/v1/models")).GET().build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(200, look.statusCode(), look.body());
        assertEquals(MODEL, M.readTree(look.body()).path("data").path(0).path("id").asText());
        assertEquals(200, c.send(HttpRequest.newBuilder(URI.create(at + "/health")).GET().build(), HttpResponse.BodyHandlers.ofString()).statusCode());
        assertEquals(List.of(), aws.requests, "not one request reached AWS");
        assertTrue(month("acct_n").isEmpty() && month("acct_n2").isEmpty());
    }

    @Test
    void keysAwsSaysHaveRunOutAreFetchedAnewOnceAndTheCallSignedAgain(@TempDir Path tmp) throws Exception {
        start(tmp);
        AccountStore.Use u = use("acct_r", -1);
        BedrockGate.KEYS.apply("");   // held: the keys of the container's role as they were
        aws.expired.add(id.id);
        id.id = "ASIASTANDINRENEWED9"; id.secret = StandInAws.Identity.madeUp("renewed"); id.token = "renewed-token";
        aws.knows(id.id, id.secret, id.token);
        HttpResponse<String> r = call(given(u.library()) + path(MODEL, "converse"), u.id(), converse("hi"), Map.of());
        assertEquals(200, r.statusCode(), r.body());
        assertEquals(2, id.containerAsked.get(), "fetched anew once AWS said they had run out");
        assertEquals(2, aws.requests.size(), "and the call signed again");
        assertEquals(1, month("acct_r").get(0).quantity(), "counted once");
        aws.expired.add(id.id);   // AWS refuses the new ones too: no third try, and the person is told the service's words
        HttpResponse<String> again = call(given(u.library()) + path(MODEL, "converse"), u.id(), converse("hi"), Map.of());
        assertEquals(403, again.statusCode());
        assertEquals(4, aws.requests.size());
        assertEquals(Gated.MARK, M.readTree(again.body()).fieldNames().next());
    }

    // ---- what a person is told ----

    @Test
    void everyRefusalReachesTheLibraryWithNoAwsResourceAndNoAccountNumberAndTheOperatorsLogHasAwssText(@TempDir Path tmp) throws Exception {
        start(tmp);
        AccountStore.Use u = use("acct_f", -1);
        String at = given(u.library()), awsText = "User: arn:aws:sts::123456789012:assumed-role/service-role/i-0abc is not authorized to perform: bedrock:InvokeModel on resource: arn:aws:bedrock:eu-west-1::foundation-model/x in account 123456789012";
        Logger gateLog = (Logger) LoggerFactory.getLogger(BedrockGate.class);
        ListAppender<ILoggingEvent> logged = new ListAppender<>(); logged.start(); gateLog.addAppender(logged);
        try {
            record Case(int status, String type, int answered, boolean marked) { }
            for (Case p : List.of(new Case(400, "ValidationException", 400, false), new Case(401, "UnrecognizedClientException", 403, true), new Case(403, "AccessDeniedException", 403, true),
                    new Case(404, "ResourceNotFoundException", 403, true), new Case(429, "ThrottlingException", 429, false), new Case(503, "ServiceUnavailableException", 503, false),
                    new Case(500, "InternalServerException", 502, false), new Case(424, "ModelErrorException", 502, false), new Case(408, "ModelTimeoutException", 502, false))) {
                aws.next.add(new StandInAws.Runtime.Refusal(p.status(), p.type(), "{\"message\":" + M.writeValueAsString(awsText) + "}"));
                HttpResponse<String> r = call(at + path(MODEL, "converse"), u.id(), converse("hi"), Map.of());
                String all = r.body() + " " + r.headers().map();
                assertEquals(p.answered(), r.statusCode(), p + " " + r.body());
                assertFalse(all.contains("arn:") || all.contains("123456789012"), p + ": " + all);
                assertEquals(p.marked(), r.body().contains(Gated.MARK), p + ": " + r.body());
                if (p.marked()) assertEquals(BedrockGate.UNUSABLE, M.readTree(r.body()).path("error").path("message").asText(), p.toString());
                if (p.status() == 400) assertTrue(r.body().contains("is not authorized to perform: bedrock:InvokeModel"), "the rest of AWS's words, which the library acts on: " + r.body());
            }
            // no identity to sign with: the same no, and nothing went out
            int before = aws.requests.size();
            BedrockGate.KEYS = p -> { throw new AwsCredentials.Unavailable("The container's credentials address answered HTTP 403: arn:aws:iam::123456789012:role/x"); };
            HttpResponse<String> none = call(at + path(MODEL, "converse"), u.id(), converse("hi"), Map.of());
            assertEquals(403, none.statusCode());
            assertFalse(none.body().contains("arn:") || none.body().contains("123456789012"), none.body());
            assertEquals(before, aws.requests.size());
            HttpResponse<String> look = c.send(HttpRequest.newBuilder(URI.create(at + "/v1/models")).GET().build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(502, look.statusCode(), "a look with no identity: the model does not answer");
            assertFalse(look.body().contains("arn:") || look.body().contains("123456789012"), look.body());
        } finally { gateLog.detachAppender(logged); }
        assertTrue(month("acct_f").isEmpty(), "nothing AWS refused is counted");
        String log = String.join("\n", logged.list.stream().map(ILoggingEvent::getFormattedMessage).toList());
        assertTrue(log.contains("AccessDeniedException") && log.contains("arn:aws:sts::123456789012") && log.contains("bedrock:InvokeModel on this model"), "whoever runs the service reads AWS's own text and what puts it right:\n" + log);
    }

    @Test
    void aLibraryCannotMoveWhereTheGateSendsASignedRequest(@TempDir Path tmp) throws Exception {
        start(tmp);
        try (StandInAws.Runtime elsewhere = new StandInAws.Runtime("eu-west-1")) {
            elsewhere.knows(id.id, id.secret, id.token);
            AccountStore.Use u = use("acct_m", -1);
            String lib = gates.base() + Gated.LIB + u.library() + Gated.PATH;
            // another region's runtime, or another server altogether: not a server of this service
            for (String other : new String[]{lib + "https/bedrock-runtime.us-west-2.amazonaws.com", lib + "http/127.0.0.1:" + elsewhere.server.getAddress().getPort()}) {
                HttpResponse<String> r = call(other + path(MODEL, "converse"), u.id(), converse("hi"), Map.of());
                assertEquals(403, r.statusCode(), other + " " + r.body());
            }
            // a library's own settings name another endpoint: what it is given, and where the gate sends, do not change
            Map<String, String> own = new HashMap<>(Map.of("RESEARCHZOSHO_DRIVE", elsewhere.url(), BedrockGate.ENDPOINT, elsewhere.url()));
            ChildLibraries.handedDown(own, "/home/user/lib", "/home/user/home", "127.0.0.1", gates, u.library());
            assertNull(own.get(BedrockGate.ENDPOINT), "the endpoint is the service's setting, never a library's");
            assertEquals(given(u.library()), own.get("RESEARCHZOSHO_DRIVE"), "the service's Bedrock, whatever the library's own settings said");
            assertEquals(200, call(own.get("RESEARCHZOSHO_DRIVE") + path(MODEL, "converse"), u.id(), converse("hi"), Map.of("X-Forwarded-Host", "127.0.0.1:" + elsewhere.server.getAddress().getPort())).statusCode());
            assertEquals(1, aws.converse.get(), "the service's endpoint answered");
            assertEquals(List.of(), elsewhere.requests, "and nothing reached the other one");
            assertFalse(Hosted.ownSetting(BedrockGate.ENDPOINT), "no person's setting in a library under a service");
            assertEquals(Hosted.Reach.MACHINE, Hosted.reach("models"), "and no model entry of a person's own: the models call is the machine's");
        }
    }

    // ---- the keys in no log ----

    @Test
    void theFetchedKeysAreInNoLogLineAtAnyLevel(@TempDir Path tmp) throws Exception {
        Logger root = (Logger) LoggerFactory.getLogger("ROOT");
        Level was = root.getLevel();
        ListAppender<ILoggingEvent> logged = new ListAppender<>(); logged.start(); root.addAppender(logged);
        root.setLevel(Level.ALL);
        List<String> secrets = new ArrayList<>();
        try {
            start(tmp);
            AccountStore.Use u = use("acct_k", -1);
            String at = given(u.library());
            secrets.addAll(List.of(id.secret, id.token, id.id));
            assertEquals(200, call(at + path(MODEL, "converse"), u.id(), converse("hi"), Map.of()).statusCode());   // through the container's address
            aws.next.add(new StandInAws.Runtime.Refusal(403, "AccessDeniedException", "{\"message\":\"denied\"}"));
            call(at + path(MODEL, "converse"), u.id(), converse("hi"), Map.of());
            aws.expired.add(id.id);   // run out: fetched anew through the machine's own role
            id.id = "ASIASTANDINRENEWED7"; id.secret = StandInAws.Identity.madeUp("renewed"); id.token = "renewed-token-" + System.nanoTime();
            secrets.addAll(List.of(id.secret, id.token, id.id));
            aws.knows(id.id, id.secret, id.token);
            BedrockGate.KEYS = StandInAws.identity(id.instance());
            assertEquals(200, call(at + path(MODEL, "converse"), u.id(), converse("hi"), Map.of()).statusCode());
            assertEquals(1, id.instanceAsked.get());
            BedrockGate.KEYS = p -> { throw new AwsCredentials.Unavailable("No AWS sign-in was found on this machine."); };
            call(at + path(MODEL, "converse"), u.id(), converse("hi"), Map.of());
        } finally { root.setLevel(was); root.detachAppender(logged); }
        assertTrue(logged.list.size() > 3, "the instrument: the log was read (" + logged.list.size() + " lines)");
        for (ILoggingEvent e : logged.list) {
            String line = e.getLevel() + " " + e.getLoggerName() + " " + e.getFormattedMessage() + " " + e.getMDCPropertyMap() + (e.getThrowableProxy() == null ? "" : ThrowableProxyUtil.asString(e.getThrowableProxy()));
            for (String s : secrets) assertFalse(line.contains(s), "a key in the log: " + line);
        }
    }
}
