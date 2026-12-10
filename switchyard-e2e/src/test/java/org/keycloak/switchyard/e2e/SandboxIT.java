// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.e2e;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.io.PrintStream;
import java.io.UncheckedIOException;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Hashtable;
import java.util.List;
import java.util.Properties;
import java.util.concurrent.atomic.AtomicReference;
import javax.naming.Context;
import javax.naming.NamingException;
import javax.naming.directory.InitialDirContext;

import com.fasterxml.jackson.databind.JsonNode;
import com.github.dockerjava.api.DockerClient;
import org.junit.jupiter.api.Test;
import org.testcontainers.DockerClientFactory;

/**
 * Runs the developer sandbox without interaction: start, check the sandbox file, the fixed passwords, the scripts, the URLs, the
 * directory user's login, the rules file and its reload, and the console commands, stop, and check that its containers and network are gone
 * and the edited rules file stays (R-SBX-9, R-SBX-12, R-SBX-16, R-SBX-17, R-SBX-22, R-SBX-23).
 */
class SandboxIT {

    private static final Duration STARTUP = Duration.ofMinutes(5);

    @Test
    void sandboxStartsServesAndStopsWithoutLeftovers() throws Exception {
        SandboxAddress address = SandboxAddress.of("http://localhost:" + freePorts());
        Path envFile = Path.of("target", "sandbox", "sandbox.env").toAbsolutePath();
        Files.deleteIfExists(envFile);
        Path rulesDirectory = envFile.getParent().resolve("rules");
        Path rulesFile = rulesDirectory.resolve(SandboxMain.RULES_FILE_NAME);
        Files.deleteIfExists(rulesFile);
        PipedOutputStream console = new PipedOutputStream();
        BufferedReader input = new BufferedReader(new InputStreamReader(new PipedInputStream(console), StandardCharsets.UTF_8));
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        AtomicReference<SwitchyardEnvironment> environment = new AtomicReference<>();
        AtomicReference<Throwable> failure = new AtomicReference<>();
        Thread sandbox = Thread.ofPlatform().name("sandbox").start(() -> {
            try {
                SandboxMain.run(address, envFile, input, new PrintStream(output, true, StandardCharsets.UTF_8), environment::set);
            } catch (Throwable e) {
                failure.set(e);
            }
        });
        List<String> containers;
        String network;
        try {
            Await.until(STARTUP, "the sandbox file", () -> Files.exists(envFile) || !sandbox.isAlive());
            if (failure.get() != null) {
                throw new AssertionError("The sandbox failed to start", failure.get());
            }
            containers = environment.get().containerIds();
            network = environment.get().networkId();

            if (SandboxMain.POSIX) {
                assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(envFile)));
            }
            Properties values = read(envFile);
            assertEquals(address.publicUrl(), values.getProperty("PUBLIC_URL"));
            assertEquals(address.managementUrl(), values.getProperty("MANAGEMENT_URL"));
            assertEquals(address.ldapUrl(), values.getProperty("LDAP_URL"));
            for (String key : List.of("BLUE_ADMIN_URL", "GREEN_ADMIN_URL", "JAEGER_URL", "PROMETHEUS_URL", "GRAFANA_URL", "ADMIN_PASSWORD", "TEST_USERNAME",
                    "TEST_PASSWORD", "CLIENT_SECRET", "SWITCHYARD_SECRET", "LDAP_BIND_DN", "LDAP_BIND_PASSWORD", "LDAP_USERNAME", "LDAP_PASSWORD")) {
                assertFalse(values.getProperty(key, "").isEmpty(), key);
            }
            assertEquals(environment.get().secrets().encryptionKey(), values.getProperty("ENCRYPTION_KEY"), "the key that both clusters have");
            // on the loopback interface, the passwords typed in the browser are fixed, and the admin client keeps a generated secret
            assertEquals(Secrets.SANDBOX_ADMIN_PASSWORD, values.getProperty("ADMIN_PASSWORD"));
            assertEquals(Secrets.SANDBOX_USER_PASSWORD, values.getProperty("TEST_PASSWORD"));
            assertEquals(Secrets.SANDBOX_USER_PASSWORD, values.getProperty("LDAP_PASSWORD"));
            assertFalse(environment.get().secrets().adminClientSecret().equals(Secrets.SANDBOX_ADMIN_PASSWORD));

            // the operator scripts need a POSIX shell; on Windows, which has none of its own, the rest of the test still runs
            if (SandboxMain.POSIX) {
                String statusOutput = runScript("status.sh", envFile);
                assertTrue(statusOutput.matches("(?s).*\"mode\": ?\"BLUE\".*"), statusOutput);
                String wakeOutput = runScript("wake.sh", envFile);
                assertTrue(wakeOutput.matches("(?s).*\"capture\": ?\"RECORDING\".*"), wakeOutput);
                String purgeOutput = runScript("purge.sh", envFile, "GREEN");
                assertTrue(purgeOutput.matches("(?s).*\"target\": ?\"GREEN\".*"), purgeOutput);
                String preflightOutput = runScript("preflight.sh", envFile);
                assertTrue(preflightOutput.matches("(?s).*\"checks\": ?\\[.*"), preflightOutput);
            }

            console.write("rebuild-green\n".getBytes(StandardCharsets.UTF_8));
            console.flush();
            Await.until(STARTUP, "GREEN to start", () -> output.toString(StandardCharsets.UTF_8).contains("GREEN is running."));
            Await.until(STARTUP, "every node to report peer reachability", () -> {
                JsonNode status = environment.get().proxy().status();
                return nodesReachPeer(status.path("targets").path("BLUE").path("nodes"))
                        && nodesReachPeer(status.path("targets").path("GREEN").path("nodes"));
            });
            Await.until(STARTUP, "both clusters to report the sandbox refresh interval", () -> {
                JsonNode targets = environment.get().proxy().status().path("targets");
                return targets.path("BLUE").path("capture").path("refreshIntervalMillis").asLong() == 10_000
                        && targets.path("GREEN").path("capture").path("refreshIntervalMillis").asLong() == 10_000;
            });
            if (SandboxMain.POSIX) {
                String directRouteOutput = runScript("route.sh", envFile, "direct");
                assertTrue(directRouteOutput.contains("\"route\":\"direct\""), directRouteOutput);
                assertEquals("direct", environment.get().proxy().status().path("route").asText());
                String proxyRouteOutput = runScript("route.sh", envFile, "proxy");
                assertTrue(proxyRouteOutput.contains("\"route\":\"proxy\""), proxyRouteOutput);
                assertEquals("proxy", environment.get().proxy().status().path("route").asText());
            }

            // the example rules file, which the proxy reads from the mounted directory, also after an editor replaced it (R-SBX-22, R-SBX-23)
            assertEquals(SandboxMain.EXAMPLE_RULES, Files.readString(rulesFile));
            assertEquals(0, environment.get().proxy().status().get("writes").get("rules").get("rules").size());
            if (SandboxMain.POSIX) {
                replace(rulesFile, EDITED_RULES);
                String reloadOutput = runScript("reload-rules.sh", envFile);
                assertTrue(reloadOutput.contains("\"added\":[\"POST /realms/{realm}/sandbox-test/**\"]"), reloadOutput);
                replace(rulesFile, "rules:\n  - path: /realms/{realm}/sandbox-test/**\n    category: maybe\n");
                String refusedOutput = runScript(22, "reload-rules.sh", envFile);
                assertTrue(refusedOutput.contains("RULES_INVALID") && refusedOutput.contains("rule 1"), refusedOutput);
            }
            replace(rulesFile, EDITED_RULES);

            String issuer = address.publicUrl() + "/realms/" + SwitchyardEnvironment.REALM;
            HttpResponse<String> discovery = get(issuer + "/.well-known/openid-configuration");
            assertEquals(200, discovery.statusCode());
            assertTrue(discovery.body().contains("\"issuer\":\"" + issuer + "\""), discovery.body());
            HttpResponse<String> adminConsole = get(values.getProperty("BLUE_ADMIN_URL") + "master/console/");
            assertEquals(200, adminConsole.statusCode());
            assertTrue(adminConsole.body().contains("\"authServerUrl\": \"" + address.adminUrl("BLUE") + "\""), adminConsole.body());
            HttpResponse<String> account = get(address.publicUrl() + "/realms/" + SwitchyardEnvironment.REALM + "/account/");
            String resourceUrl = account.body().replaceAll("(?s).*\"resourceUrl\": \"([^\"]*)\".*", "$1");
            assertTrue(get(address.publicUrl() + resourceUrl + "/switchyard-cluster.svg").body().contains(">BLUE " + E2eSettings.load().blueVersion() + "</text>"), account.body());
            // the directory user logs in on BLUE through the component without import, and the directory answers on its host port
            JsonNode tokens = new Browser(address.publicUrl(), address.publicUrl()).realm(values.getProperty("LDAP_REALM"))
                    .login(values.getProperty("LDAP_USERNAME"), values.getProperty("LDAP_PASSWORD"), values.getProperty("CLIENT_SECRET"));
            assertTrue(Browser.claims(tokens.get("access_token").asText()).get("sub").asText().startsWith("f:" + SwitchyardEnvironment.LDAP_WITHOUT_IMPORT_ID + ":"));
            assertEquals(200, get(values.getProperty("LDAP_ACCOUNT_URL")).statusCode(), "the account console of the LDAP realm");
            bindToDirectory(values);
            // Prometheus and Grafana answer on their fixed ports, and Grafana lists the provisioned dashboard (R-SBX-24, R-SBX-25)
            assertEquals(address.publicPort() + 9, address.prometheusPort());
            assertEquals(address.publicPort() + 10, address.grafanaPort());
            assertEquals(200, get(address.prometheusUrl() + "/-/ready").statusCode());
            assertEquals(200, get(address.grafanaUrl() + "/api/health").statusCode());
            HttpResponse<String> dashboards = get(address.grafanaUrl() + "/api/search?type=dash-db", Secrets.SANDBOX_ADMIN_PASSWORD);
            assertEquals(200, dashboards.statusCode(), dashboards.body());
            assertTrue(dashboards.body().contains("\"uid\":\"switchyard\""), dashboards.body());
            // GREEN does not run, so its host name does not resolve while the proxy probes its readiness (R-PRX-16)
            String proxyLogs = environment.get().proxy().logs();
            assertFalse(proxyLogs.contains("Thread blocked"), proxyLogs);

            // an empty line, help and an unknown command list the commands and leave the sandbox running
            int listed = output.toString(StandardCharsets.UTF_8).split("rebuild-green  ", -1).length;
            console.write("\nhelp\nnonsense\n".getBytes(StandardCharsets.UTF_8));
            console.flush();
            Await.until(Duration.ofSeconds(10), "the command lists",
                    () -> output.toString(StandardCharsets.UTF_8).split("rebuild-green  ", -1).length == listed + 3);
            assertTrue(sandbox.isAlive(), "the sandbox stopped on an empty line");

            String printed = output.toString(StandardCharsets.UTF_8);
            assertTrue(printed.contains(envFile.toString()), printed);
            assertTrue(printed.matches("(?s).*\\[ *\\d+s] BLUE ready.*"), printed);
            assertTrue(printed.contains("Queue memory size: 256K"), printed);
            assertTrue(printed.contains("Unknown command 'nonsense'"), printed);
            for (String key : List.of("CLIENT_SECRET", "SWITCHYARD_SECRET", "LDAP_BIND_PASSWORD", "ENCRYPTION_KEY")) {
                assertFalse(printed.contains(values.getProperty(key)), key + " printed to the console");
            }
        } finally {
            console.write("quit\n".getBytes(StandardCharsets.UTF_8));
            console.flush();
            sandbox.join(Duration.ofMinutes(2));
        }
        assertFalse(sandbox.isAlive(), "the sandbox did not stop");
        if (failure.get() != null) {
            throw new AssertionError("The sandbox failed", failure.get());
        }

        DockerClient docker = DockerClientFactory.instance().client();
        assertTrue(docker.listContainersCmd().withShowAll(true).withIdFilter(containers).exec().isEmpty(), "containers left");
        assertTrue(docker.listNetworksCmd().withIdFilter(network).exec().isEmpty(), "network left");
        assertFalse(Files.exists(envFile), "the sandbox file outlived the sandbox");
        // the next start keeps the edited rules file
        SandboxMain.writeRulesFileIfMissing(rulesDirectory);
        assertEquals(EDITED_RULES, Files.readString(rulesFile));
    }

    private static final String EDITED_RULES = "rules:\n  - path: /realms/{realm}/sandbox-test/**\n    methods: [POST]\n    category: open\n";

    private static boolean nodesReachPeer(JsonNode nodes) {
        if (!nodes.isArray() || nodes.isEmpty()) {
            return false;
        }
        for (JsonNode node : nodes) {
            if (!node.path("peerReachable").asBoolean(false)) {
                return false;
            }
        }
        return true;
    }

    /** Replaces a file as editors that save atomically do, so the mount of the file's directory shows the new file. */
    private static void replace(Path file, String content) throws IOException {
        Path next = Files.writeString(file.resolveSibling(file.getFileName() + ".new"), content);
        if (SandboxMain.POSIX) {
            Files.setPosixFilePermissions(next, PosixFilePermissions.fromString("rw-r--r--"));
        }
        Files.move(next, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
    }

    private static String runScript(String script, Path envFile, String... args) throws IOException, InterruptedException {
        return runScript(0, script, envFile, args);
    }

    private static String runScript(int exitCode, String script, Path envFile, String... args) throws IOException, InterruptedException {
        List<String> command = new ArrayList<>(List.of(Path.of("..", "dev", script).toString()));
        command.addAll(List.of(args));
        ProcessBuilder builder = new ProcessBuilder(command).redirectErrorStream(true);
        builder.environment().put("SANDBOX_ENV_FILE", envFile.toString());
        Process process = builder.start();
        String out = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertEquals(exitCode, process.waitFor(), out);
        return out;
    }

    private static HttpResponse<String> get(String url) {
        return get(url, null);
    }

    /** A request with Basic authentication as {@code admin} when a password is given. */
    private static HttpResponse<String> get(String url, String adminPassword) {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(30));
        if (adminPassword != null) {
            request.header("Authorization", "Basic " + Base64.getEncoder().encodeToString(("admin:" + adminPassword).getBytes(StandardCharsets.UTF_8)));
        }
        try (HttpClient http = HttpClient.newHttpClient()) {
            return http.send(request.build(), HttpResponse.BodyHandlers.ofString());
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    /** Reads the shell {@code KEY='value'} file. */
    private static Properties read(Path file) throws IOException {
        Properties values = new Properties();
        for (String line : Files.readAllLines(file)) {
            int equals = line.indexOf('=');
            if (!line.startsWith("#") && equals > 0) {
                values.setProperty(line.substring(0, equals), line.substring(equals + 1).replaceAll("^'|'$", ""));
            }
        }
        return values;
    }

    // Binds as the directory's administrator through the sandbox's LDAP URL, as ldapsearch would.
    private static void bindToDirectory(Properties values) throws NamingException {
        Hashtable<String, String> environment = new Hashtable<>();
        environment.put(Context.INITIAL_CONTEXT_FACTORY, "com.sun.jndi.ldap.LdapCtxFactory");
        environment.put(Context.PROVIDER_URL, values.getProperty("LDAP_URL"));
        environment.put(Context.SECURITY_AUTHENTICATION, "simple");
        environment.put(Context.SECURITY_PRINCIPAL, values.getProperty("LDAP_BIND_DN"));
        environment.put(Context.SECURITY_CREDENTIALS, values.getProperty("LDAP_BIND_PASSWORD"));
        new InitialDirContext(environment).close();
    }

    /** A free port whose next ten ports are free as well, for the admin consoles, the Jaeger UI, the management interface, the directory,
     * the debug ports, Prometheus and Grafana. */
    private static int freePorts() throws IOException {
        for (int attempt = 0; attempt < 20; attempt++) {
            int port;
            try (ServerSocket socket = new ServerSocket(0)) {
                port = socket.getLocalPort();
            }
            if (port < 65520 && java.util.stream.IntStream.rangeClosed(1, 10).allMatch(offset -> free(port + offset))) {
                return port;
            }
        }
        throw new IllegalStateException("No eleven consecutive free ports");
    }

    private static boolean free(int port) {
        try (ServerSocket ignored = new ServerSocket(port)) {
            return true;
        } catch (IOException e) {
            return false;
        }
    }
}
