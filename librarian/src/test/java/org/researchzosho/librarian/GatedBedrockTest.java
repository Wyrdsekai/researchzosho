package org.researchzosho.librarian;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.researchzosho.Config;
import org.researchzosho.drive.aws.AwsCredentials;
import org.researchzosho.drive.aws.StandInAws;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A research run of a library of the account service, a process of its own, on the service's Amazon Bedrock (0.8.8), with stand-ins for
 * AWS: every call the library makes goes through the node's gate unsigned, carries its use, and reaches the stand-in signed with the
 * service's identity (a container's task role), which checks each signature as AWS does; every call answered is counted, and the run
 * came to what its calls cost. The library's process never reads an AWS identity.
 */
class GatedBedrockTest {
    static final ObjectMapper M = new ObjectMapper();
    static final String MODEL = "anthropic.claude-example-v1:0";
    static final List<String> SETTINGS = List.of("RESEARCHZOSHO_DRIVE", "RESEARCHZOSHO_MODEL", ModelEntries.key(ModelEntries.DEFAULT, "PRICES"), Scheduler.NIGHTS, BedrockGate.ENDPOINT);
    final HttpClient c = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();
    StandInAws.Runtime aws; StandInAws.Identity id; AccountStore store; AccountService svc;

    @AfterEach void stop() throws Exception {
        try { if (svc != null) svc.stop(); if (store != null) store.close(); if (aws != null) aws.close(); if (id != null) id.close(); }
        finally { for (String k : SETTINGS) Config.set(k, ""); Config.provide(Map.of()); BedrockGate.KEYS = AwsCredentials::get; StandInAws.forgetHeld(); }
    }

    static void until(String what, long ms, BooleanSupplier is) throws InterruptedException {
        long end = System.currentTimeMillis() + ms;
        while (!is.getAsBoolean()) { assertTrue(System.currentTimeMillis() < end, "within " + ms + " ms: " + what); Thread.sleep(100); }
    }

    @Test
    void aResearchRunOfALibraryUnderTheServiceRunsOnItsBedrockSignedAtTheGateAndCounted(@TempDir Path tmp) throws Exception {
        StandInAws.forgetHeld();
        id = new StandInAws.Identity();
        aws = new StandInAws.Runtime("eu-west-1").knows(id.id, id.secret, id.token);
        Config.set("RESEARCHZOSHO_DRIVE", "bedrock:eu-west-1"); Config.set("RESEARCHZOSHO_MODEL", MODEL);
        Config.set(ModelEntries.key(ModelEntries.DEFAULT, "PRICES"), "3/15/0.3");
        Config.set(Scheduler.NIGHTS, "off");
        Config.set(BedrockGate.ENDPOINT, aws.url());
        Config.provide(Map.of("RESEARCHZOSHO_EMBED", "bedrock:eu-west-1"));   // its embeddings on Bedrock too (provided: the suite's environment pins embed off)
        BedrockGate.KEYS = StandInAws.identity(id.container());
        Path root = tmp.resolve("accounts");
        store = AccountStore.open(root.resolve("accounts.db").toString());
        store.setCap("*", Caps.JOBS_AT_ONCE, -1);
        svc = AccountService.start(store, "127.0.0.1", 0, self -> new ChildLibraries(store, self));
        NodeGates gates = NodeGates.of(store);
        AccountService.Made ann = AccountService.newAccount(store, root, "Ann Example", "", false, "the test");
        String key = store.mintKey(ann.account().id(), ann.library().id(), "write", "the test").secret(), acct = ann.account().id();

        HttpResponse<String> r = c.send(HttpRequest.newBuilder(URI.create(svc.url() + "/v1/research")).header("Authorization", "Bearer " + key).header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString("{\"question\":\"When was the lighthouse of the harbour first lit?\"}")).build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(200, r.statusCode(), r.body());
        String job = M.readTree(r.body()).path("job_id").asText();
        AccountStore.Use run = store.uses(acct, 0).stream().filter(u -> u.job().equals(job)).findFirst().orElseThrow();
        Path log = LibraryPlaces.log(Path.of(store.library(ann.library().id()).folder()));
        try { until("the run ended and its use closed", 180_000, () -> { try { return !store.use(run.id()).open(); } catch (IOException e) { return false; } }); }
        finally { if (Files.exists(log)) for (String line : Files.readAllLines(log)) if (line.contains("Bedrock") || line.contains("AWS")) System.out.println("[bedrock] library: " + line); }

        AccountStore.Use ran = store.use(run.id());
        long counted = store.month(acct, AccountStore.month(System.currentTimeMillis())).stream().filter(t -> t.kind().equals("model")).mapToLong(AccountStore.MonthTotal::quantity).sum();
        System.out.println("[bedrock] the run: " + aws.converse.get() + " answers and " + aws.invoke.get() + " embeddings, signed and checked; " + aws.badSignatures.size() + " bad signatures; "
                + gates.passed.get() + " passed by the gate, " + gates.refusedNoUse.get() + " refused for no use; " + counted + " counted; it came to " + Caps.dollars(ran.actualMicros()));
        assertEquals(List.of(), aws.badSignatures, "every request reached AWS's stand-in signed, and its signature checked as AWS checks it");
        assertTrue(aws.converse.get() > 3, "the run asked the model through the gate: " + aws.converse.get());
        assertEquals(0, gates.refusedNoUse.get(), "every call carried its use");
        assertEquals(aws.answered.get(), counted, "every call the stand-in answered is a row of the account's month");
        assertTrue(ran.actualMicros() > 0, "what its calls cost is what it came to");
        assertTrue(id.containerAsked.get() >= 1, "signed with the service's identity, from its container's address");
        String said = Files.exists(log) ? Files.readString(log) : "";
        assertTrue(!said.contains(AwsCredentials.class.getSimpleName()) && !said.contains("reads no AWS sign-in"), "the library's process never reached for an AWS identity");
    }
}
