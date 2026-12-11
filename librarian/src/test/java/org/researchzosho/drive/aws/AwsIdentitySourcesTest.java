package org.researchzosho.drive.aws;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.researchzosho.drive.Gated;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Where the service's AWS identity comes from, in the order AWS's own tools look (0.8.8): the environment, the container's credentials
 * address, the aws command when it is there, the machine's own role last; renewed before it runs out; and never read in a library under
 * an account service. Every source is a stand-in on this machine's loopback: no test reads this machine's own AWS anything.
 */
class AwsIdentitySourcesTest {

    StandInAws.Identity id;
    final AtomicInteger cliAsked = new AtomicInteger();
    final String before = AwsCredentials.containerHost;

    @BeforeEach void start() throws Exception { StandInAws.forgetHeld(); id = new StandInAws.Identity(); }
    @AfterEach void stop() { StandInAws.forgetHeld(); AwsCredentials.containerHost = before; if (id != null) id.close(); }

    /** An aws command that is installed, answers with its own keys, and counts how often it was asked. */
    AwsCredentials.CommandLine cli(boolean present, boolean works) {
        return new AwsCredentials.CommandLine() {
            @Override public String export(String profile) {
                cliAsked.incrementAndGet();
                if (!works) throw new AwsCredentials.Unavailable("The AWS command line could not give credentials: the SSO session has expired.");
                return "{\"AccessKeyId\":\"FROM-THE-COMMAND\",\"SecretAccessKey\":\"s\",\"SessionToken\":\"t\",\"Expiration\":\"2099-01-01T00:00:00Z\"}";
            }
            @Override public boolean present() { return present; }
        };
    }

    static Map<String, String> env(Map<String, String> a, Map<String, String> b) { Map<String, String> m = new HashMap<>(a); m.putAll(b); return m; }

    static final Map<String, String> ENV_KEYS = Map.of("AWS_ACCESS_KEY_ID", "FROM-THE-ENVIRONMENT", "AWS_SECRET_ACCESS_KEY", "s");

    @Test
    void theEnvironmentThenTheContainerThenTheCommandWhenItIsThereThenTheMachinesRoleLast() {
        Instant now = Instant.now();
        Map<String, String> all = env(env(ENV_KEYS, id.container()), id.instance());
        all.remove("AWS_EC2_METADATA_DISABLED");
        assertEquals("FROM-THE-ENVIRONMENT", AwsCredentials.get("", all, cli(true, true), now).accessKeyId(), "the environment first");
        assertEquals(0, id.containerAsked.get() + id.instanceAsked.get() + cliAsked.get(), "and nothing else asked");

        StandInAws.forgetHeld();
        Map<String, String> container = env(id.container(), id.instance());
        container.remove("AWS_EC2_METADATA_DISABLED");
        assertEquals(id.id, AwsCredentials.get("", container, cli(true, true), now).accessKeyId(), "then the container's address");
        assertEquals(1, id.containerAsked.get());
        assertEquals(0, id.instanceAsked.get() + cliAsked.get());

        StandInAws.forgetHeld();
        assertEquals("FROM-THE-COMMAND", AwsCredentials.get("", id.instance(), cli(true, true), now).accessKeyId(), "then the aws command, when it is there");
        assertEquals(1, cliAsked.get());
        assertEquals(0, id.instanceAsked.get(), "the machine's role is last");

        StandInAws.forgetHeld();
        AwsCredentials.Keys role = AwsCredentials.get("", id.instance(), cli(false, true), now);
        assertEquals(id.id, role.accessKeyId(), "no aws command: the machine's own role");
        assertEquals(id.token, role.sessionToken(), "its temporary token is the metadata's Token");
        assertEquals(id.expires, role.expires());
        assertEquals(1, id.instanceAsked.get());

        StandInAws.forgetHeld();
        assertEquals(id.id, AwsCredentials.get("", id.instance(), cli(true, false), now).accessKeyId(), "an aws command that gives nothing: the machine's role after it");
        assertEquals(2, cliAsked.get());

        StandInAws.forgetHeld();
        assertEquals("FROM-THE-COMMAND", AwsCredentials.get("team", env(ENV_KEYS, env(id.container(), id.instance())), cli(true, true), now).accessKeyId(),
                "a named profile is the aws command's, whatever else the machine has");
    }

    @Test
    void aContainersAddressWithItsTokenFromTheVariableOrItsFileAndOnlyWhereAwsToolsAllowIt(@TempDir Path tmp) throws Exception {
        Instant now = Instant.now();
        assertEquals(id.secret, AwsCredentials.get("", id.container(), cli(false, false), now).secretKey());

        StandInAws.forgetHeld();
        Path tokenFile = Files.writeString(tmp.resolve("token"), id.containerToken + "\n");
        Map<String, String> fromFile = env(id.container(), Map.of("AWS_CONTAINER_AUTHORIZATION_TOKEN", "not-this-one", "AWS_CONTAINER_AUTHORIZATION_TOKEN_FILE", tokenFile.toString()));
        assertEquals(id.id, AwsCredentials.get("", fromFile, cli(false, false), now).accessKeyId(), "the token's file over its variable, as AWS's tools read it");

        StandInAws.forgetHeld();
        AwsCredentials.containerHost = id.url();   // a container service's own address, at the stand-in
        assertEquals(id.id, AwsCredentials.get("", Map.of("AWS_CONTAINER_CREDENTIALS_RELATIVE_URI", "/creds", "AWS_CONTAINER_AUTHORIZATION_TOKEN", id.containerToken, "AWS_EC2_METADATA_DISABLED", "true"), cli(false, false), now).accessKeyId(),
                "a relative address is the container service's own");

        StandInAws.forgetHeld();
        long asked = id.containerAsked.get();
        AwsCredentials.Unavailable wrong = assertThrows(AwsCredentials.Unavailable.class, () -> AwsCredentials.get("", env(id.container(), Map.of("AWS_CONTAINER_AUTHORIZATION_TOKEN", "wrong")), cli(true, true), now));
        assertTrue(wrong.getMessage().contains("HTTP 401"), wrong.getMessage());
        assertEquals(0, cliAsked.get(), "a container's address that is set and refuses is said, not passed over");
        assertEquals(asked + 1, id.containerAsked.get());

        StandInAws.forgetHeld();
        AwsCredentials.Unavailable far = assertThrows(AwsCredentials.Unavailable.class, () -> AwsCredentials.get("", Map.of("AWS_CONTAINER_CREDENTIALS_FULL_URI", "http://10.0.0.5/creds", "AWS_EC2_METADATA_DISABLED", "true"), cli(false, false), now));
        assertTrue(far.getMessage().contains("must be on this machine"), far.getMessage());
        for (String ok : new String[]{"http://127.0.0.1:9/x", "http://localhost/x", "http://169.254.170.2/v2/credentials/x", "http://169.254.170.23/v1/credentials", "http://[fd00:ec2::23]/v1/credentials", "https://creds.example/x"})
            assertTrue(AwsCredentials.containerHostAllowed(URI.create(ok)), ok);
        for (String no : new String[]{"http://10.0.0.5/x", "http://169.254.169.254/latest", "http://creds.example/x", "file:///etc/x"})
            assertFalse(AwsCredentials.containerHostAllowed(URI.create(no)), no);
    }

    @Test
    void theMachinesRoleIsAskedWithATokenNeverWhenSwitchedOffAndOnceInAProcessWhereItIsNotThere() throws Exception {
        Instant now = Instant.now();
        Map<String, String> off = env(id.instance(), Map.of("AWS_EC2_METADATA_DISABLED", "true"));
        AwsCredentials.Unavailable none = assertThrows(AwsCredentials.Unavailable.class, () -> AwsCredentials.get("", off, cli(false, false), now));
        assertTrue(none.getMessage().startsWith("No AWS sign-in was found on this machine."), none.getMessage());
        assertEquals(0, id.instanceAsked.get(), "switched off: never asked");

        HttpServer gone = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        int port = gone.getAddress().getPort();
        gone.stop(0);   // nothing answers there now
        assertThrows(AwsCredentials.Unavailable.class, () -> AwsCredentials.get("", Map.of("AWS_EC2_METADATA_SERVICE_ENDPOINT", "http://127.0.0.1:" + port), cli(false, false), now));
        assertThrows(AwsCredentials.Unavailable.class, () -> AwsCredentials.get("", id.instance(), cli(false, false), now));
        assertEquals(0, id.instanceAsked.get(), "not there once: not asked again in this process");

        StandInAws.forgetHeld();
        assertEquals(id.id, AwsCredentials.get("", id.instance(), cli(false, false), now).accessKeyId());
        assertEquals(1, id.instanceAsked.get(), "a token first (IMDSv2), then the role and its keys");
    }

    @Test
    void temporaryKeysAreFetchedAnewFiveMinutesBeforeTheyRunOut() {
        Instant now = Instant.now();
        id.expires = now.plus(Duration.ofMinutes(10));
        Map<String, String> container = id.container();
        String first = AwsCredentials.get("", container, cli(false, false), now).accessKeyId();
        assertEquals(first, AwsCredentials.get("", container, cli(false, false), now.plus(Duration.ofMinutes(4))).accessKeyId());
        assertEquals(1, id.containerAsked.get(), "held while they last");
        id.id = "ASIASTANDINRENEWED2"; id.expires = now.plus(Duration.ofHours(1));
        assertEquals("ASIASTANDINRENEWED2", AwsCredentials.get("", container, cli(false, false), now.plus(Duration.ofMinutes(6))).accessKeyId(), "four minutes left: fetched anew");
        assertEquals(2, id.containerAsked.get());
        AwsCredentials.forget("");
        AwsCredentials.get("", container, cli(false, false), now.plus(Duration.ofMinutes(7)));
        assertEquals(3, id.containerAsked.get(), "and at once when AWS has refused them");
    }

    @Test
    void aLibraryUnderAnAccountServiceReadsNoAwsIdentityAtAll() {
        Map<String, String> library = env(env(ENV_KEYS, id.container()), env(id.instance(), Map.of(Gated.SEARCH_GATE, "http://127.0.0.1:1/lib/lib_x/search")));
        library.remove("AWS_EC2_METADATA_DISABLED");
        for (String profile : new String[]{"", "team"}) {
            AwsCredentials.Unavailable u = assertThrows(AwsCredentials.Unavailable.class, () -> AwsCredentials.get(profile, library, cli(true, true), Instant.now()));
            assertEquals(AwsCredentials.IN_A_LIBRARY, u.getMessage());
        }
        assertEquals(0, id.containerAsked.get() + id.instanceAsked.get() + cliAsked.get(), "no source was even asked");
    }

    @Test
    void theKeysAreInNoTextOfTheirOwnNorInAnyMessage(@TempDir Path tmp) throws Exception {
        AwsCredentials.Keys k = AwsCredentials.get("", id.container(), cli(false, false), Instant.now());
        assertFalse(k.toString().contains(id.secret) || k.toString().contains(id.token) || k.toString().contains(id.id), k.toString());
        AwsCredentials.Unavailable bad = assertThrows(AwsCredentials.Unavailable.class, () -> AwsCredentials.parse("{\"AccessKeyId\":\"AKIDEXAMPLE\",\"SecretAccessKey\":", Instant.now(), "The container's credentials address"));
        assertFalse(bad.getMessage().contains("AKIDEXAMPLE"), bad.getMessage());
        Path aws = Files.writeString(tmp.resolve("aws"), "#!/bin/sh\n");
        try { Files.setPosixFilePermissions(aws, PosixFilePermissions.fromString("rw-------")); } catch (UnsupportedOperationException notPosix) { return; }   // Windows marks no file a program by its mode
        assertFalse(AwsCredentials.onPath(aws.toString()), "a file that is not a program");
        Files.setPosixFilePermissions(aws, PosixFilePermissions.fromString("rwx------"));
        assertTrue(AwsCredentials.onPath(aws.toString()), "the aws command where a setting puts it");
        assertFalse(AwsCredentials.onPath(tmp.resolve("absent").toString()));
    }
}
