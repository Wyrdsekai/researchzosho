package org.researchzosho.drive.aws;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.File;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import org.researchzosho.Config;
import org.researchzosho.drive.Gated;
import org.researchzosho.tools.Outbound;
/**
 * The AWS credentials of whoever runs this program, from where they already keep them, in the order AWS's own tools look. Nothing
 * of theirs is stored by us.
 * <ol>
 *   <li>The AWS_ACCESS_KEY_ID, AWS_SECRET_ACCESS_KEY and AWS_SESSION_TOKEN environment variables, when no profile is named.</li>
 *   <li>A container's credentials address, when no profile is named: the task role of a container service
 *       (AWS_CONTAINER_CREDENTIALS_RELATIVE_URI, or AWS_CONTAINER_CREDENTIALS_FULL_URI with its authorization token).</li>
 *   <li>The AWS command line, when it is installed: {@code aws configure export-credentials --format process}. Whatever works in
 *       their {@code aws} command works here: single sign-on, an assumed role, a chain of roles, keys in a file.</li>
 *   <li>The machine's own role (EC2's instance metadata, IMDSv2), last, when no profile is named: never when
 *       AWS_EC2_METADATA_DISABLED is true, with a connect time-out of one second, and not asked again in a process where it was not there.</li>
 * </ol>
 * Temporary credentials are asked for again five minutes before they run out, one fetch at a time. When AWS does not say when that is,
 * they are kept for an hour at most, which is AWS's own rule for such credentials, and {@link #forget} drops them at once when AWS
 * refuses them. A library under an account service reads none at all: its node's gate signs its calls to Amazon Bedrock.
 */
public final class AwsCredentials {

    private AwsCredentials() { }

    /** {@code expires} is null when AWS did not say. */
    public record Keys(String accessKeyId, String secretKey, String sessionToken, Instant expires, Instant fetched) {
        boolean fresh(Instant now) {
            if (expires != null) return now.isBefore(expires.minus(Duration.ofMinutes(5)));
            return sessionToken == null || sessionToken.isBlank() || now.isBefore(fetched.plus(Duration.ofHours(1)));
        }

        /** Nothing of the keys themselves: a record's own text would put them in any log line or message that names it. */
        @Override public String toString() { return "AWS keys" + (expires == null ? "" : " until " + expires); }
    }

    /** What could not be done, said so that the person can put it right. */
    public static final class Unavailable extends RuntimeException { public Unavailable(String message) { super(message); } }

    private static final Map<String, Keys> HELD = new ConcurrentHashMap<>();
    private static final Object FETCHING = new Object();
    private static final ObjectMapper J = new ObjectMapper();
    /** For the container's and the machine's own addresses: on this machine or the link-local network, never through a proxy. */
    private static final HttpClient HTTP = Outbound.client(HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).proxy(HttpClient.Builder.NO_PROXY).connectTimeout(Duration.ofSeconds(1)).build());

    /** Where a container service answers a relative credentials address (ECS); a test points it at a stand-in. */
    static volatile String containerHost = "http://169.254.170.2";
    /** Where a machine's instance metadata answers, unless AWS_EC2_METADATA_SERVICE_ENDPOINT says otherwise. */
    static final String INSTANCE_METADATA = "http://169.254.169.254";
    /** Whether this process found a role of the machine's own: null until asked; false when it was not there, and is not asked again. */
    private static volatile Boolean instanceRole;

    static final String IN_A_LIBRARY = "A library under an account service reads no AWS sign-in of its own: the service's gate signs its calls to Amazon Bedrock.";

    /** {@code profile}: the name of a profile in their AWS configuration, or "" for their default. */
    public static Keys get(String profile) { return get(profile, System.getenv(), REAL, Instant.now()); }

    interface CommandLine {
        String export(String profile) throws Exception;
        /** Whether the command is installed here. */
        default boolean present() { return true; }
    }

    private static final CommandLine REAL = new CommandLine() {
        @Override public String export(String profile) throws Exception { return askTheCommandLine(profile); }
        @Override public boolean present() { return onPath(Config.get("RESEARCHZOSHO_AWS_CLI", "aws")); }
    };

    static Keys get(String profile, Map<String, String> env, CommandLine cli, Instant now) {
        // a library under an account service has the search gate's address in its environment, and no other process has it
        if (!env.getOrDefault(Gated.SEARCH_GATE, "").isBlank()) throw new Unavailable(IN_A_LIBRARY);
        String p = profile == null ? "" : profile.strip();
        Keys held = HELD.get(p);
        if (held != null && held.fresh(now)) return held;
        synchronized (FETCHING) {   // the calls that find the keys running out at one moment wait for one new set
            held = HELD.get(p);
            if (held != null && held.fresh(now)) return held;
            Keys keys = fetch(p, env, cli, now);
            HELD.put(p, keys);
            return keys;
        }
    }

    private static Keys fetch(String p, Map<String, String> env, CommandLine cli, Instant now) {
        if (p.isEmpty() && !env.getOrDefault("AWS_ACCESS_KEY_ID", "").isBlank() && !env.getOrDefault("AWS_SECRET_ACCESS_KEY", "").isBlank())
            return new Keys(env.get("AWS_ACCESS_KEY_ID").strip(), env.get("AWS_SECRET_ACCESS_KEY").strip(), env.getOrDefault("AWS_SESSION_TOKEN", "").strip(), null, now);
        if (p.isEmpty()) {
            String container = containerAddress(env);
            if (container != null) return fromContainer(container, env, now);
        }
        Unavailable cliSaid = null;
        if (cli.present()) {
            try { return parse(cli.export(p), now); }
            catch (Unavailable e) { cliSaid = e; }
            catch (Exception e) { cliSaid = new Unavailable("The AWS command line could not be run (" + e.getMessage() + "). Install it (https://aws.amazon.com/cli/), sign in with `aws configure sso` or `aws configure`, and try again."); }
        }
        if (p.isEmpty() && !"true".equalsIgnoreCase(env.getOrDefault("AWS_EC2_METADATA_DISABLED", "").strip()) && !Boolean.FALSE.equals(instanceRole)) {
            try { return fromInstance(env, now); }
            catch (Unavailable e) { if (cliSaid == null && Boolean.TRUE.equals(instanceRole)) throw e; }   // a role that was there and fails now is said; one never there is not
        }
        if (cliSaid != null) throw cliSaid;
        if (!p.isEmpty()) throw new Unavailable("The profile \"" + p + "\" is one of the AWS command line's, which is not installed here. Install it (https://aws.amazon.com/cli/), sign in with `aws configure sso` or `aws configure`, and try again.");
        throw new Unavailable("No AWS sign-in was found on this machine. Install the AWS command line (https://aws.amazon.com/cli/), sign in with `aws configure sso` or `aws configure`, and try again.");
    }

    /** AWS refused these credentials: the next request asks for new ones. */
    public static void forget(String profile) { HELD.remove(profile == null ? "" : profile.strip()); }

    /** Tests: nothing held, and the machine's own role not yet asked for. */
    static void forgetAll() { HELD.clear(); instanceRole = null; }

    /** The JSON that {@code export-credentials --format process} writes. Expiration is there only when the command line knows it. */
    static Keys parse(String json, Instant now) { return parse(json, now, CLI); }

    private static final String CLI = "The AWS command line";

    /** The same from {@code where}: the command line, a container's address or the machine's role (whose temporary token is {@code Token}). */
    static Keys parse(String json, Instant now, String where) {
        boolean cli = where.equals(CLI);
        try {
            JsonNode n = J.readTree(json);
            String id = n.path("AccessKeyId").asText(""), secret = n.path("SecretAccessKey").asText("");
            if (id.isBlank() || secret.isBlank()) throw new Unavailable(cli ? "The AWS command line gave no credentials. Sign in first: `aws sso login`, or `aws configure` for keys." : where + " gave no credentials.");
            Instant expires = null;
            String e = n.path("Expiration").asText("");
            if (!e.isBlank()) { try { expires = Instant.parse(e); } catch (DateTimeParseException ignored) { expires = OffsetDateTime.parse(e).toInstant(); } }
            String token = n.path("SessionToken").asText(n.path("Token").asText(""));
            return new Keys(id.strip(), secret.strip(), token.strip(), expires, now);
        } catch (Unavailable u) { throw u; }
        catch (Exception e) {   // never the answer itself in the message: it may hold a key
            throw new Unavailable(cli ? "The AWS command line answered something that is not credentials. Run `aws configure export-credentials --format process` yourself to see what it says."
                    : where + " answered something that is not credentials.");
        }
    }

    // ---- a container's credentials address ----

    /** The container's credentials address, or null when the environment names none. */
    static String containerAddress(Map<String, String> env) {
        String relative = env.getOrDefault("AWS_CONTAINER_CREDENTIALS_RELATIVE_URI", "").strip();
        if (!relative.isEmpty()) return containerHost + (relative.startsWith("/") ? "" : "/") + relative;
        String full = env.getOrDefault("AWS_CONTAINER_CREDENTIALS_FULL_URI", "").strip();
        return full.isEmpty() ? null : full;
    }

    /** The hosts a container's credentials address may be at over plain http, as AWS's own tools allow: this machine, ECS's and EKS's own addresses. */
    private static final Set<String> CONTAINER_HOSTS = Set.of("169.254.170.2", "169.254.170.23", "fd00:ec2::23", "localhost", "::1");

    static boolean containerHostAllowed(URI u) {
        String scheme = u.getScheme() == null ? "" : u.getScheme().toLowerCase(Locale.ROOT), host = u.getHost() == null ? "" : u.getHost().toLowerCase(Locale.ROOT).replace("[", "").replace("]", "");
        if (host.isEmpty()) return false;
        if (scheme.equals("https")) return true;
        return scheme.equals("http") && (CONTAINER_HOSTS.contains(host) || host.startsWith("127."));
    }

    private static Keys fromContainer(String address, Map<String, String> env, Instant now) {
        String where = "The container's credentials address";
        URI u;
        try { u = URI.create(address); } catch (IllegalArgumentException e) { throw new Unavailable(where + " is not an address."); }
        if (!containerHostAllowed(u)) throw new Unavailable(where + " must be on this machine, at the container service's own address (169.254.170.2 or 169.254.170.23), or https; " + u.getHost() + " is none of these.");
        String token = env.getOrDefault("AWS_CONTAINER_AUTHORIZATION_TOKEN", "").strip();
        String file = env.getOrDefault("AWS_CONTAINER_AUTHORIZATION_TOKEN_FILE", "").strip();
        if (!file.isEmpty()) {
            try { token = Files.readString(Path.of(file), StandardCharsets.UTF_8).strip(); }
            catch (IOException | RuntimeException e) { throw new Unavailable("The container's authorization token could not be read from " + file + "."); }
        }
        if (token.contains("\r") || token.contains("\n")) throw new Unavailable("The container's authorization token is not one line.");
        HttpRequest.Builder b = HttpRequest.newBuilder(u).timeout(Duration.ofSeconds(5)).GET();
        if (!token.isEmpty()) b.header("Authorization", token);
        HttpResponse<String> r;
        try { r = HTTP.send(b.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8)); }
        catch (IOException e) { throw new Unavailable(where + " (" + u.getHost() + ") did not answer."); }
        catch (InterruptedException e) { Thread.currentThread().interrupt(); throw new Unavailable(where + " was not waited for: the work stopped."); }
        if (r.statusCode() != 200) throw new Unavailable(where + " answered HTTP " + r.statusCode() + ": the container may have no task role, or its token is not accepted.");
        return parse(r.body(), now, where);
    }

    // ---- the machine's own role ----

    private static Keys fromInstance(Map<String, String> env, Instant now) {
        String where = "The machine's own role";
        String base = env.getOrDefault("AWS_EC2_METADATA_SERVICE_ENDPOINT", "").strip();
        if (base.isEmpty()) base = INSTANCE_METADATA;
        base = base.replaceAll("/+$", "");
        try {
            HttpResponse<String> t = HTTP.send(HttpRequest.newBuilder(URI.create(base + "/latest/api/token")).timeout(Duration.ofSeconds(2))
                    .header("X-aws-ec2-metadata-token-ttl-seconds", "21600").PUT(HttpRequest.BodyPublishers.noBody()).build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (t.statusCode() != 200 || t.body().isBlank()) throw new Unavailable(where + ": the instance metadata gave no token (HTTP " + t.statusCode() + ").");
            String token = t.body().strip();
            String list = base + "/latest/meta-data/iam/security-credentials/";
            HttpResponse<String> roles = HTTP.send(HttpRequest.newBuilder(URI.create(list)).timeout(Duration.ofSeconds(2)).header("X-aws-ec2-metadata-token", token).GET().build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            String role = roles.statusCode() == 200 ? roles.body().lines().map(String::strip).filter(s -> !s.isEmpty()).findFirst().orElse("") : "";
            if (!role.matches("[\\w+=,.@-]{1,128}")) throw new Unavailable(where + ": this machine has no role (an instance profile) attached.");
            HttpResponse<String> c = HTTP.send(HttpRequest.newBuilder(URI.create(list + role)).timeout(Duration.ofSeconds(2)).header("X-aws-ec2-metadata-token", token).GET().build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (c.statusCode() != 200) throw new Unavailable(where + " answered HTTP " + c.statusCode() + " for its credentials.");
            String code = "";
            try { code = J.readTree(c.body()).path("Code").asText(""); } catch (IOException notJson) { /* parse says so */ }
            if (!code.isEmpty() && !code.equals("Success")) throw new Unavailable(where + " could not give credentials (" + code + ").");
            Keys k = parse(c.body(), now, where);
            instanceRole = true;
            return k;
        } catch (Unavailable e) {
            if (instanceRole == null) instanceRole = false;
            throw e;
        } catch (IOException | IllegalArgumentException e) {
            if (instanceRole == null) instanceRole = false;
            throw new Unavailable(where + ": the instance metadata did not answer, so this is not a machine with a role of its own.");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new Unavailable(where + " was not waited for: the work stopped.");
        }
    }

    // ---- the AWS command line ----

    /** Whether {@code command} is a program on the PATH, or a path to one. */
    static boolean onPath(String command) {
        if (command == null || command.isBlank()) return false;
        if (command.contains("/") || command.contains("\\")) return Files.isExecutable(Path.of(command));
        String path = System.getenv("PATH");
        if (path == null) return false;
        for (String dir : path.split(File.pathSeparator)) {
            if (dir.isBlank()) continue;
            for (String ext : new String[]{"", ".exe", ".cmd", ".bat"}) {
                try { Path f = Path.of(dir, command + ext); if (Files.isExecutable(f) && !Files.isDirectory(f)) return true; }
                catch (RuntimeException badName) { /* a PATH entry that is not a folder's name */ }
            }
        }
        return false;
    }

    private static String askTheCommandLine(String profile) throws Exception {
        List<String> cmd = new ArrayList<>(List.of(Config.get("RESEARCHZOSHO_AWS_CLI", "aws"), "configure", "export-credentials", "--format", "process"));
        if (!profile.isEmpty()) { cmd.add("--profile"); cmd.add(profile); }
        Process proc = new ProcessBuilder(cmd).redirectErrorStream(false).start();
        proc.getOutputStream().close();
        String out = new String(proc.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        String err = new String(proc.getErrorStream().readAllBytes(), StandardCharsets.UTF_8).strip();
        if (!proc.waitFor(60, TimeUnit.SECONDS)) { proc.destroyForcibly(); throw new Unavailable("The AWS command line did not answer within a minute."); }
        if (proc.exitValue() != 0) throw new Unavailable("The AWS command line could not give credentials" + (profile.isEmpty() ? "" : " for the profile \"" + profile + "\"") + ": " + (err.isEmpty() ? "it ended with code " + proc.exitValue() : err.lines().reduce((a, b) -> b).orElse(err).replaceAll("[.\\s]+$", ""))
                + ". If you sign in through your organisation, run `aws sso login" + (profile.isEmpty() ? "" : " --profile " + profile) + "` and try again.");
        return out;
    }
}
