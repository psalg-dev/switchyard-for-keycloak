// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.e2e;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.PrintStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/**
 * The developer sandbox: the end-to-end environment in one foreground process (R-SBX-1 … R-SBX-7).
 * <p>
 * It starts the proxy and {@code BLUE}, writes URLs and credentials to the sandbox file, prints the URLs and the
 * file's path without secrets (C-11), and then reads commands from the console: {@code rebuild-green} rebuilds
 * {@code GREEN}'s image from the current extension JAR, clones the {@code BLUE} database and (re)starts {@code GREEN}
 * on the clone; {@code stop}, {@code exit}, {@code quit} or a signal stops the sandbox and removes its containers;
 * {@code help}, an empty line or an unknown command lists the commands (R-SBX-15, R-SBX-16).
 * <p>
 * Configuration, from environment variables: {@code SANDBOX_PUBLIC_URL} (default {@code http://localhost:8080}; the
 * admin consoles of {@code BLUE} and {@code GREEN} use the next two ports) and {@code SANDBOX_ENV_FILE} (default
 * {@code dev/.generated/sandbox.env}).
 */
public final class SandboxMain {

    public static final Path DEFAULT_ENV_FILE = Path.of("dev", ".generated", "sandbox.env");
    static final String RULES_FILE_NAME = "switchyard-rules.yaml";
    /** Whether the file system has POSIX permissions; Windows has not, and its files keep the permissions of their directory. */
    static final boolean POSIX = FileSystems.getDefault().supportedFileAttributeViews().contains("posix");

    /** The rules file that the sandbox writes when it is missing: a commented example with no active rules (R-SBX-22). */
    static final String EXAMPLE_RULES = """
            # The rules file of the sandbox's proxy (R-SBX-22): rules that classify writes to custom endpoints as open or frozen,
            # ahead of the built-in rules, while Switchyard records. The operations guide describes the format.
            # Edit this file in place and run dev/reload-rules.sh; the sandbox keeps it across restarts and writes it again only when it is missing.
            #
            # responses:
            #   my-refusal:
            #     status: 403
            #     mediaType: application/json
            #     body: '{"error":"paused","detail":"Settings are paused during the upgrade (reference {reference})"}'
            # rules:
            #   - path: /realms/{realm}/my-extension/**
            #     methods: [POST, PUT]
            #     category: open
            #   - path: /admin/realms/{realm}/my-extension/settings
            #     category: frozen
            #     response: my-refusal
            rules: []
            """;

    private SandboxMain() {
    }

    public static void main(String[] args) {
        System.setProperty("org.slf4j.simpleLogger.log.org.testcontainers", "warn");
        System.setProperty("org.slf4j.simpleLogger.log.tc", "warn");
        System.setProperty("org.slf4j.simpleLogger.log.com.github.dockerjava", "warn");
        String publicUrl = System.getenv().getOrDefault("SANDBOX_PUBLIC_URL", SandboxAddress.DEFAULT_PUBLIC_URL);
        Path envFile = Path.of(System.getenv().getOrDefault("SANDBOX_ENV_FILE", DEFAULT_ENV_FILE.toString()));
        run(SandboxAddress.of(publicUrl), envFile, new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8)), System.out);
    }

    /**
     * Runs the sandbox until the console asks it to stop; at the end of the input it waits for a signal instead, so the
     * sandbox can also run in the background.
     */
    public static void run(SandboxAddress address, Path envFile, BufferedReader console, PrintStream out) {
        run(address, envFile, console, out, environment -> {
        });
    }

    static void run(SandboxAddress address, Path envFile, BufferedReader console, PrintStream out, Consumer<SwitchyardEnvironment> started) {
        out.println("Starting the sandbox at " + address.publicUrl() + "; the first start downloads the images and takes a few minutes …");
        long start = System.nanoTime();
        // R-SBX-14: one line per component that is ready, also while GREEN starts later
        Path rules = writeRulesFileIfMissing(envFile.toAbsolutePath().getParent().resolve("rules"));
        SwitchyardEnvironment environment = SwitchyardEnvironment.startSandbox(address, rules, metricsDirectory(),
                line -> out.printf("[%4ds] %s%n", Duration.ofNanos(System.nanoTime() - start).toSeconds(), line));
        AtomicBoolean closed = new AtomicBoolean();
        CountDownLatch stopped = new CountDownLatch(1);
        Runnable stop = () -> {
            if (closed.compareAndSet(false, true)) {
                environment.close();
                deleteQuietly(envFile);
                out.println("Sandbox stopped.");
            }
            stopped.countDown();
        };
        Runtime.getRuntime().addShutdownHook(new Thread(stop, "sandbox-shutdown"));
        try {
            started.accept(environment);
            writeEnvFile(environment, address, envFile);
            out.println("Public URL:        " + address.publicUrl());
            out.println("Management URL:    " + address.managementUrl());
            out.println("BLUE admin console: " + address.adminUrl("BLUE") + "/admin/");
            out.println("GREEN admin console: " + address.adminUrl("GREEN") + "/admin/ (after 'rebuild-green')");
            out.println("Jaeger UI:         " + address.jaegerUrl());
            out.println("Prometheus:        " + address.prometheusUrl());
            out.println("Grafana:           " + address.grafanaUrl() + " (dashboard 'Switchyard')");
            out.println("Queue memory size: " + QUEUE_MEMORY_SIZE + " (switchyard.queue.memory-size; a few dozen logins on a stopped GREEN spill to disk)");
            out.println("Credentials:       " + envFile.toAbsolutePath());
            out.println("Rules file:        " + rules.resolve(RULES_FILE_NAME) + " (run dev/reload-rules.sh after an edit)");
            if (SwitchyardEnvironment.DEBUG) {
                out.println("Debug ports:       BLUE " + address.host() + ":" + address.debugPort("BLUE")
                        + ", GREEN " + address.host() + ":" + address.debugPort("GREEN") + " (after 'rebuild-green')"
                        + ", proxy " + address.host() + ":" + address.debugPort("proxy"));
            }
            if (address.loopback()) {
                out.println("Passwords:         admin '" + Secrets.SANDBOX_ADMIN_PASSWORD + "', all users '" + Secrets.SANDBOX_USER_PASSWORD + "'");
            }
            out.println(COMMANDS);
            if (commands(environment, console, out)) {
                stopped.await();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            stop.run();
        }
    }

    /** Small enough that a few dozen logins fill it, so the sandbox shows a spill (R-SBX-26). */
    static final String QUEUE_MEMORY_SIZE = "256K";

    private static final String COMMANDS = """
            Commands:
              rebuild-green     rebuild GREEN's image from switchyard-spi/target/, clone the BLUE database and (re)start GREEN
              stop, exit, quit  stop the sandbox and remove its containers
              help              list the commands""";

    /** The distribution's {@code examples/metrics} folder, found from the repository's root or from a module's directory (R-SBX-24). */
    static Path metricsDirectory() {
        for (Path candidate : new Path[] {Path.of("examples", "metrics"), Path.of("..", "examples", "metrics")}) {
            if (Files.isDirectory(candidate.resolve("prometheus"))) {
                return candidate;
            }
        }
        throw new IllegalStateException("No examples/metrics folder at " + Path.of("").toAbsolutePath() + "; run the sandbox from the repository's root");
    }

    private static void deleteQuietly(Path file) {
        try {
            Files.deleteIfExists(file);
        } catch (IOException e) {
            // the file holds the secrets of containers that no longer exist
        }
    }

    /** Returns {@code true} when the input ended without a stop command. */
    private static boolean commands(SwitchyardEnvironment environment, BufferedReader console, PrintStream out) {
        try {
            String line;
            while ((line = console.readLine()) != null) {
                switch (line.strip()) {
                    case "stop", "exit", "quit" -> {
                        return false;
                    }
                    case "rebuild-green" -> rebuildGreen(environment, out);
                    case "", "help" -> out.println(COMMANDS);
                    default -> out.println("Unknown command '" + line.strip() + "'.\n" + COMMANDS);
                }
            }
            out.println("Console closed; stop the sandbox with a signal (Ctrl+C).");
            return true;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static void rebuildGreen(SwitchyardEnvironment environment, PrintStream out) {
        String mode = environment.proxy().status().path("mode").asText();
        if (!"BLUE".equals(mode)) {
            out.println("The proxy is in mode " + mode + "; switch back to BLUE before replacing GREEN.");
            return;
        }
        try {
            if (environment.greenNode() != null) {
                out.println("Stopping GREEN …");
                environment.stopGreen();
            }
            out.println("Building GREEN's image from the current extension JAR …");
            if (!environment.rebuildGreenImage()) {
                out.println("The extension JAR is unchanged; GREEN keeps its image.");
            }
            out.println("Cloning the BLUE database and starting GREEN …");
            environment.cloneBlueDatabase();
            environment.startGreen();
            out.println("GREEN is running.");
        } catch (RuntimeException e) {
            out.println("Starting GREEN failed: " + e.getMessage());
        }
    }

    /**
     * Writes the example rules file into {@code directory} unless the file exists, so a contributor's edits survive a restart (R-SBX-22);
     * returns the directory. Both are readable by all, as the proxy's user in its container differs from the owner.
     */
    static Path writeRulesFileIfMissing(Path directory) {
        Path file = directory.resolve(RULES_FILE_NAME);
        try {
            if (POSIX) {
                Files.createDirectories(directory, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwxr-xr-x")));
            } else {
                Files.createDirectories(directory);
            }
            if (!Files.exists(file)) {
                Files.writeString(file, EXAMPLE_RULES);
                if (POSIX) {
                    Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-r--r--"));
                }
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return directory;
    }

    /** Writes the sandbox file in shell {@code KEY=value} format, readable by the owner only (R-SBX-3). */
    static void writeEnvFile(SwitchyardEnvironment environment, SandboxAddress address, Path file) {
        Secrets secrets = environment.secrets();
        Map<String, String> values = new LinkedHashMap<>();
        values.put("PUBLIC_URL", address.publicUrl());
        values.put("MANAGEMENT_URL", address.managementUrl());
        values.put("BLUE_ADMIN_URL", address.adminUrl("BLUE") + "/admin/");
        values.put("GREEN_ADMIN_URL", address.adminUrl("GREEN") + "/admin/");
        values.put("JAEGER_URL", address.jaegerUrl());
        values.put("PROMETHEUS_URL", address.prometheusUrl());
        values.put("GRAFANA_URL", address.grafanaUrl());
        values.put("ADMIN_USERNAME", "admin");
        values.put("ADMIN_PASSWORD", secrets.adminPassword());
        values.put("REALM", SwitchyardEnvironment.REALM);
        values.put("ACCOUNT_URL", address.publicUrl() + "/realms/" + SwitchyardEnvironment.REALM + "/account/");
        values.put("TEST_USERNAME", SwitchyardEnvironment.USERNAME);
        values.put("TEST_PASSWORD", secrets.userPassword());
        values.put("CLIENT_ID", SwitchyardEnvironment.CLIENT_ID);
        values.put("CLIENT_SECRET", secrets.clientSecret());
        values.put("SWITCHYARD_SECRET", secrets.switchyardSecret());
        // R-SBX-11: the key that both clusters encrypt and decrypt items with
        values.put("ENCRYPTION_KEY", secrets.encryptionKey());
        values.put("LDAP_URL", address.ldapUrl());
        values.put("LDAP_BIND_DN", SwitchyardEnvironment.LDAP_BIND_DN);
        values.put("LDAP_BIND_PASSWORD", secrets.ldapAdminPassword());
        values.put("LDAP_REALM", SwitchyardEnvironment.LDAP_REALM);
        values.put("LDAP_ACCOUNT_URL", address.publicUrl() + "/realms/" + SwitchyardEnvironment.LDAP_REALM + "/account/");
        values.put("LDAP_USERNAME", SwitchyardEnvironment.LDAP_SANDBOX_USER);
        values.put("LDAP_PASSWORD", secrets.userPassword());
        StringBuilder content = new StringBuilder("# Generated by the sandbox; contains secrets, do not commit (C-11).\n");
        values.forEach((key, value) -> content.append(key).append("='").append(value).append("'\n"));
        try {
            Files.createDirectories(file.toAbsolutePath().getParent());
            Files.deleteIfExists(file);
            if (POSIX) {
                Files.createFile(file, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
            } else {
                Files.createFile(file);
            }
            Files.writeString(file, content);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
