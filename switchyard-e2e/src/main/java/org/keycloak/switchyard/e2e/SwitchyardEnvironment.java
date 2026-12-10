// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.e2e;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.function.Consumer;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.github.dockerjava.api.model.AccessMode;
import com.github.dockerjava.api.model.Bind;
import com.github.dockerjava.api.model.SELContext;
import com.github.dockerjava.api.model.Volume;
import org.slf4j.LoggerFactory;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.Container;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.Network;
import org.testcontainers.containers.output.Slf4jLogConsumer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.images.builder.ImageFromDockerfile;
import org.testcontainers.images.builder.Transferable;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;
import org.testcontainers.utility.MountableFile;

/**
 * The container environment shared by the end-to-end tests and the developer sandbox (D-3, D-12, R-SBX-1).
 * <p>
 * It starts the proxy, a PostgreSQL database, the shared LDAP directory of the tests and {@code BLUE} on a private network, clones the {@code BLUE} database on
 * request, and starts {@code GREEN} on the clone.
 */
public final class SwitchyardEnvironment implements AutoCloseable {

    public static final String REALM = "switchyard";
    public static final String USERNAME = "alice";
    public static final String CLIENT_ID = "switchyard-app";
    public static final String REDIRECT_URI = "https://app.example/callback";
    /** The component of the test federation in the test images, whose users have no import and the user password (D-118). */
    public static final String TEST_FEDERATION_ID = "5f1e0c2a-7d3b-4c8e-9a61-2b4d8e0f7a13";
    public static final List<String> TEST_FEDERATION_USERS = List.of("fred", "fiona", "felix", "flora", "frida", "frank", "fritz", "fanny", "flynn");
    /** The realm of the LDAP federation, with one component without import and one with import, both on the shared directory (D-120). */
    public static final String LDAP_REALM = "switchyard-ldap";
    public static final String LDAP_WITHOUT_IMPORT_ID = "3c9d6f2e-1a4b-4e8c-b7d5-6a0f2c8e9b41";
    public static final String LDAP_WITH_IMPORT_ID = "8e2a7b5c-4d1f-4a93-8c6e-0b3d9f1a2c57";
    /** The directory's users below the component without import and below the one with import; all have the user password. */
    public static final List<String> LDAP_WITHOUT_IMPORT_USERS = List.of("lara");
    public static final List<String> LDAP_WITH_IMPORT_USERS = List.of("ivan", "iris");
    /** The sandbox's only directory user, below the component without import (D-121). */
    public static final String LDAP_SANDBOX_USER = "lara";
    public static final String LDAP_BASE = "dc=switchyard,dc=test";
    /** The directory's administrator, whom both components bind as. */
    public static final String LDAP_BIND_DN = "cn=admin," + LDAP_BASE;

    private static final int LOG_TAIL_LINES = 60;
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String PROXY_ALIAS = "switchyard-proxy";
    private static final String JAEGER_ALIAS = "jaeger";
    private static final String OTLP_ENDPOINT = "http://" + JAEGER_ALIAS + ":4317";
    private static final int JAEGER_UI_PORT = 16686;
    private static final String PROMETHEUS_ALIAS = "prometheus";
    private static final int PROMETHEUS_PORT = 9090;
    private static final String GRAFANA_ALIAS = "grafana";
    private static final int GRAFANA_PORT = 3000;
    private static final int DEBUG_PORT = 8787;
    /** {@code -Dswitchyard.debug=true} opens a debug port in the proxy and in each Keycloak container. */
    static final boolean DEBUG = Boolean.getBoolean("switchyard.debug");
    private static final String STATE_FILE = "/home/build/data/switchyard-state.json";
    private static final String SANDBOX_RULES_DIRECTORY = "/home/build/rules";
    private static final String DATABASE = "keycloak";
    private static final String DUMP = "/tmp/keycloak.dump";
    private static final String SANDBOX_THEME = "switchyard";
    private static final String LDAP_ALIAS = "ldap";
    private static final String LDAP_SEED = "/seed/seed.ldif";
    private static final String CIBA_STUB_ALIAS = "ciba-stub";
    private static final String GREEN_RELAY_ALIAS = "kc-green-relay";
    private static final int TOXIPROXY_API_PORT = 8474;

    private final E2eSettings settings;
    private final Secrets secrets;
    private final SandboxAddress sandbox;
    /** The sandbox's directory of the rules file on the host, which the proxy mounts (R-SBX-22). */
    private Path sandboxRules;
    /** The distribution's {@code examples/metrics} folder on the host, which the sandbox's Prometheus and Grafana mount (R-SBX-24). */
    private Path sandboxMetrics;
    /** Where the sandbox reports each component that is ready (R-SBX-14); the tests report nothing. */
    private Consumer<String> progress = line -> {
    };
    private String publicUrl;
    private String proxyUrl;
    private String dispatchTimeout;
    private final Network network = Network.newNetwork();
    private final List<GenericContainer<?>> containers = new ArrayList<>();
    private final List<GenericContainer<?>> keycloakContainers = new ArrayList<>();

    private PostgreSQLContainer blueDatabase;
    private PostgreSQLContainer greenDatabase;
    private Future<String> greenImage;
    private long greenSpiJarModified;
    private int greenRebuilds;
    private String stoppedProxyLogs;
    private boolean cloned;
    private ImageFromDockerfile proxyImage;
    private GenericContainer<?> jaeger;
    private GenericContainer<?> ldap;
    private GenericContainer<?> cibaStub;
    private ProxyNode proxy;
    private JsonNode capturedBeforeWaking;
    private KeycloakNode blueNode;
    private KeycloakNode greenNode;
    private KeycloakNode secondBlueNode;
    private KeycloakNode secondGreenNode;
    private Future<String> statelessGreenImage;
    private Future<String> blueImage;
    /** The build options of both clusters' images on the latest version, or {@code null} for BLUE on the baseline version. */
    private String latestFeatures;
    /** Keycloak's relative path on both clusters, such as {@code /my-keycloak}, or empty for {@code /} (R-TST-6721). */
    private String relativePath = "";
    /** Options of the proxy beyond those of the shared environment. */
    private Map<String, String> proxyEnv = Map.of();
    /** The relay between the proxy and {@code GREEN}, or {@code null} when the proxy reaches {@code GREEN} directly. */
    private GenericContainer<?> greenRelay;

    private SwitchyardEnvironment(E2eSettings settings, Secrets secrets, SandboxAddress sandbox) {
        this.settings = settings;
        this.secrets = secrets;
        this.sandbox = sandbox;
    }

    /**
     * Starts the proxy in mode {@code BLUE}, the databases for both clusters, and {@code BLUE} with the test realm (D-10).
     * <p>
     * Both clusters use the proxy's public URL as seen from the test JVM as {@code --hostname}, and their SPI sends batches
     * to its management port on the private network. {@code GREEN} is not started.
     * <p>
     * The proxy, the databases and the Keycloak images start in parallel; the images are built with {@code kc.sh build},
     * so Keycloak starts with {@code --optimized} (D-12).
     * <p>
     * The SPI's dispatch timeout is {@code 2s} instead of the default, because the first dispatches to the freshly started
     * proxy are slower than that default, and the tests expect each batch to arrive before the login completes.
     */
    public static SwitchyardEnvironment startWithProxy() {
        E2eSettings settings = E2eSettings.load();
        return start(new SwitchyardEnvironment(settings, Secrets.generate(), null));
    }

    /**
     * Starts the same environment with Keycloak on a relative path, such as {@code /my-keycloak}, behind a shared ingress that passes the path on:
     * both images are built with {@code --http-relative-path}, a build option, both clusters read {@code X-Forwarded-*} and have the proxy's public URL
     * with the path as {@code --hostname}, and the proxy's cluster URLs carry the path (D-67305).
     */
    public static SwitchyardEnvironment startWithProxy(String relativePath) {
        SwitchyardEnvironment environment = new SwitchyardEnvironment(E2eSettings.load(), Secrets.generate(), null);
        environment.relativePath = relativePath;
        environment.proxyEnv = Map.of("SWITCHYARD_CLUSTERS_BLUE_URL", "http://kc-blue:8080" + relativePath, "SWITCHYARD_CLUSTERS_GREEN_URL",
                "http://kc-green:8080" + relativePath, "SWITCHYARD_PROXY_HEADERS", "xforwarded");
        return start(environment);
    }

    /**
     * Starts the same environment with both clusters on the latest Keycloak version and one image built with the given build options,
     * such as {@code --features=oid4vc-vci}, for a feature that the baseline version does not have (D-119).
     */
    public static SwitchyardEnvironment startWithProxyOnLatestVersion(String features) {
        SwitchyardEnvironment environment = new SwitchyardEnvironment(E2eSettings.load(), Secrets.generate(), null);
        environment.latestFeatures = features;
        return start(environment);
    }

    /**
     * Starts the same environment with a Toxiproxy relay between the proxy and {@code GREEN} and the proxy options in {@code proxyEnv}; the proxy
     * reaches {@code GREEN} only through the relay, which {@link #relayToGreen} cuts and restores while {@code GREEN} keeps running, accepts
     * writes past the proxy and sends its batches to the proxy (D-231).
     */
    public static SwitchyardEnvironment startWithRelayToGreen(Map<String, String> proxyEnv) {
        SwitchyardEnvironment environment = new SwitchyardEnvironment(E2eSettings.load(), Secrets.generate(), null);
        Map<String, String> env = new HashMap<>(proxyEnv);
        env.put("SWITCHYARD_CLUSTERS_GREEN_URL", "http://" + GREEN_RELAY_ALIAS + ":8080");
        environment.proxyEnv = Map.copyOf(env);
        environment.greenRelay = new GenericContainer<>(DockerImageName.parse(environment.settings.toxiproxyImage()))
                .withNetwork(environment.network)
                .withNetworkAliases(GREEN_RELAY_ALIAS)
                .withExposedPorts(TOXIPROXY_API_PORT)
                .waitingFor(Wait.forHttp("/version").forPort(TOXIPROXY_API_PORT).withStartupTimeout(Duration.ofMinutes(2)));
        try {
            environment.start(environment.greenRelay);
            environment.toxiproxy("POST", "/proxies",
                    "{\"name\":\"green\",\"listen\":\"0.0.0.0:8080\",\"upstream\":\"kc-green:8080\",\"enabled\":true}", 201);
        } catch (RuntimeException e) {
            environment.close();
            throw e;
        }
        return start(environment);
    }

    /**
     * Cuts the relay between the proxy and {@code GREEN}, which closes its open connections, or restores it; while it is cut, the proxy's
     * capture reports and deliveries to {@code GREEN} fail, so it counts {@code GREEN} as not ready.
     */
    public void relayToGreen(boolean enabled) {
        if (greenRelay == null) {
            throw new IllegalStateException("Start the environment with startWithRelayToGreen");
        }
        toxiproxy("POST", "/proxies/green", "{\"enabled\":" + enabled + "}", 200);
    }

    private void toxiproxy(String method, String path, String body, int expected) {
        HttpRequest request = HttpRequest.newBuilder(URI.create("http://" + greenRelay.getHost() + ":" + greenRelay.getMappedPort(TOXIPROXY_API_PORT) + path))
                .timeout(Duration.ofSeconds(10))
                .header("Content-Type", "application/json")
                .method(method, HttpRequest.BodyPublishers.ofString(body))
                .build();
        try (HttpClient http = HttpClient.newHttpClient()) {
            HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() != expected) {
                throw new IllegalStateException("Toxiproxy " + method + " " + path + " returned " + response.statusCode() + ": " + response.body());
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    /**
     * Starts a proxy that sends and reads {@code X-Forwarded-*} headers and trusts every peer, in front of one node of {@code BLUE} on the baseline
     * version, started with {@code start-dev --proxy-headers=xforwarded}, without the extension, a database or {@code --hostname}, so the node builds
     * its URLs from the headers alone (D-211).
     */
    public static SwitchyardEnvironment startXForwarded() {
        SwitchyardEnvironment environment = new SwitchyardEnvironment(E2eSettings.load(), Secrets.generate(), null);
        // no Jaeger runs here
        environment.proxyEnv = Map.of("SWITCHYARD_PROXY_HEADERS", "xforwarded", "SWITCHYARD_TRUSTED_PROXIES", "0.0.0.0/0,::/0", "QUARKUS_OTEL_SDK_DISABLED", "true");
        try {
            environment.proxy = environment.startProxy();
            environment.publicUrl = environment.proxy.publicUrl();
            GenericContainer<?> container = new GenericContainer<>(DockerImageName.parse("quay.io/keycloak/keycloak:" + E2eSettings.imageTag(environment.settings.blueVersion())))
                    .withNetwork(environment.network)
                    .withNetworkAliases("kc-blue")
                    .withEnv("KC_BOOTSTRAP_ADMIN_USERNAME", "admin")
                    .withEnv("KC_BOOTSTRAP_ADMIN_PASSWORD", environment.secrets.adminPassword())
                    .withEnv("KC_BOOTSTRAP_ADMIN_CLIENT_ID", AdminClient.CLIENT_ID)
                    .withEnv("KC_BOOTSTRAP_ADMIN_CLIENT_SECRET", environment.secrets.adminClientSecret())
                    .withEnv("KC_HEALTH_ENABLED", "true")
                    .withEnv("KC_PROXY_HEADERS", "xforwarded")
                    .withEnv("KC_SHUTDOWN_DELAY", "0")
                    .withCommand("start-dev")
                    .withExposedPorts(8080, 9000)
                    .waitingFor(Wait.forHttp("/health/ready").forPort(9000).withStartupTimeout(Duration.ofMinutes(5)));
            environment.forwardLogs(container, "keycloak-BLUE");
            environment.startKeycloakContainer(container);
            environment.blueNode = new KeycloakNode("BLUE", container, environment.secrets.adminClientSecret());
            return environment;
        } catch (RuntimeException e) {
            environment.close();
            throw e;
        }
    }

    /**
     * Starts the same environment for the developer sandbox (R-SBX-1): the proxy's public listener and the clusters'
     * admin consoles bind fixed host ports (R-SBX-7), the SPI keeps its default dispatch timeout, the Keycloak images
     * have no time offset provider (D-11), and container logs are not forwarded to the console; each component that is
     * ready is reported to {@code progress} instead (R-SBX-14).
     */
    public static SwitchyardEnvironment startSandbox(SandboxAddress address, Path rulesDirectory, Path metricsDirectory, Consumer<String> progress) {
        E2eSettings settings = E2eSettings.load();
        SwitchyardEnvironment environment = new SwitchyardEnvironment(settings, Secrets.sandbox(address.loopback()), address);
        environment.progress = progress;
        environment.sandboxRules = rulesDirectory.toAbsolutePath();
        environment.sandboxMetrics = metricsDirectory.toAbsolutePath().normalize();
        return start(environment);
    }

    private static SwitchyardEnvironment start(SwitchyardEnvironment environment) {
        try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            environment.proxyUrl = "http://" + PROXY_ALIAS + ":9000";
            environment.dispatchTimeout = environment.sandbox == null ? "2s" : null;
            Future<String> blueImage = environment.latestFeatures == null
                    ? environment.keycloakImage("BLUE", environment.settings.blueVersion())
                    : environment.keycloakImage("BLUE", environment.settings.greenVersion(), environment.latestFeatures);
            environment.blueImage = blueImage;
            environment.greenSpiJarModified = environment.spiJarModified();
            environment.greenImage = environment.latestFeatures == null
                    ? environment.keycloakImage("GREEN", environment.settings.greenVersion())
                    : blueImage;
            CompletableFuture<GenericContainer<?>> jaeger = CompletableFuture.supplyAsync(environment::startJaeger, executor);
            CompletableFuture<GenericContainer<?>> ldap = CompletableFuture.supplyAsync(environment::startLdap, executor);
            // R-SBX-24: only the sandbox runs them, the end-to-end tests do not
            CompletableFuture<GenericContainer<?>> prometheus = environment.sandbox == null
                    ? CompletableFuture.completedFuture(null)
                    : CompletableFuture.supplyAsync(environment::startPrometheus, executor);
            CompletableFuture<GenericContainer<?>> grafana = environment.sandbox == null
                    ? CompletableFuture.completedFuture(null)
                    : CompletableFuture.supplyAsync(environment::startGrafana, executor);
            CompletableFuture<ProxyNode> proxy = CompletableFuture.supplyAsync(environment::startProxy, executor);
            CompletableFuture<GenericContainer<?>> cibaStub = environment.sandbox == null
                    ? CompletableFuture.supplyAsync(() -> environment.startCibaStub(blueImage), executor)
                    : CompletableFuture.completedFuture(null);
            CompletableFuture<PostgreSQLContainer> blueDatabase = CompletableFuture.supplyAsync(() -> environment.startDatabase("db-blue"), executor);
            CompletableFuture<PostgreSQLContainer> greenDatabase = CompletableFuture.supplyAsync(() -> environment.startDatabase("db-green"), executor);
            CompletableFuture<Void> images = CompletableFuture.runAsync(() -> {
                get(blueImage);
                environment.progress.accept("Keycloak image of BLUE built");
                get(environment.greenImage);
                environment.progress.accept("Keycloak image of GREEN built");
            }, executor);
            CompletableFuture.allOf(jaeger, ldap, prometheus, grafana, proxy, cibaStub, blueDatabase, greenDatabase, images).join();
            environment.cibaStub = cibaStub.join();
            environment.jaeger = jaeger.join();
            environment.ldap = ldap.join();
            environment.proxy = proxy.join();
            environment.publicUrl = environment.sandbox == null ? environment.proxy.publicUrl() : environment.sandbox.publicUrl();
            environment.blueDatabase = blueDatabase.join();
            environment.greenDatabase = greenDatabase.join();
            environment.blueNode = environment.startKeycloak("BLUE", "BLUE", "kc-blue", blueImage, "db-blue", true);
            environment.wake();
            environment.progress.accept("Switchyard records on BLUE");
            return environment;
        } catch (RuntimeException e) {
            environment.close();
            throw e instanceof CompletionException && e.getCause() instanceof RuntimeException cause ? cause : e;
        }
    }

    /**
     * Wakes switchyard through the proxy as an operator would (D-80): it keeps the proxy's status from before, waits until
     * {@code BLUE} stores the {@code RECORDING} record, and returns, so a clone of the {@code BLUE} database carries the record to {@code GREEN}.
     */
    private void wake() {
        Await.until(Duration.ofMinutes(1), "the proxy has read the capture report of BLUE",
                () -> proxy.status().path("targets").path("BLUE").path("capture").has("state"));
        capturedBeforeWaking = proxy.status();
        proxy.capture("RECORDING");
        Await.until(Duration.ofMinutes(1), "BLUE reports a stored RECORDING record to the proxy", () -> {
            JsonNode capture = proxy.status().path("targets").path("BLUE").path("capture");
            return "RECORDING".equals(capture.path("state").asText()) && capture.path("stored").asBoolean();
        });
    }

    /**
     * The bearer token of the latest CIBA authentication request for the user, which Keycloak sent to the stub of its HTTP authentication channel;
     * a test approves the request with it at the callback endpoint.
     */
    public String cibaToken(String loginHint) {
        HttpRequest request = HttpRequest.newBuilder(URI.create("http://" + cibaStub.getHost() + ":" + cibaStub.getMappedPort(CibaChannelStub.PORT)
                + "/token?login_hint=" + URLEncoder.encode(loginHint, StandardCharsets.UTF_8))).timeout(Duration.ofSeconds(10)).GET().build();
        try (HttpClient http = HttpClient.newHttpClient()) {
            HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() != 200) {
                throw new IllegalStateException("No CIBA request for " + loginHint + ": " + response.statusCode());
            }
            return response.body();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    /** The proxy's status as it was after {@code BLUE} started and before switchyard was woken: {@code BLUE} sleeps without a record. */
    public JsonNode statusBeforeWaking() {
        return capturedBeforeWaking;
    }

    public Secrets secrets() {
        return secrets;
    }

    public String publicUrl() {
        return publicUrl;
    }

    public ProxyNode proxy() {
        return proxy;
    }

    /** The Jaeger UI and its query API, as mapped to the test JVM (D-82). */
    public String jaegerUrl() {
        return sandbox == null ? "http://" + jaeger.getHost() + ":" + jaeger.getMappedPort(JAEGER_UI_PORT) : sandbox.jaegerUrl();
    }

    public KeycloakNode blueNode() {
        return blueNode;
    }

    /** {@code GREEN}, or {@code null} while it is not running. */
    public KeycloakNode greenNode() {
        return greenNode;
    }

    /**
     * Replaces the database of {@code GREEN} with a copy of the {@code BLUE} database, made with {@code pg_dump} and
     * {@code pg_restore}; {@code GREEN} must not be running.
     */
    public void cloneBlueDatabase() {
        if (greenNode != null) {
            throw new IllegalStateException("Stop GREEN before cloning the database");
        }
        exec(blueDatabase, "pg_dump", "-Fc", "-U", DATABASE, "-f", DUMP, DATABASE);
        byte[] dump = blueDatabase.copyFileFromContainer(DUMP, InputStream::readAllBytes);
        exec(greenDatabase, "psql", "-U", DATABASE, "-d", "postgres", "-c", "DROP DATABASE " + DATABASE + " WITH (FORCE)");
        exec(greenDatabase, "createdb", "-U", DATABASE, DATABASE);
        greenDatabase.copyFileToContainer(Transferable.of(dump), DUMP);
        exec(greenDatabase, "pg_restore", "-U", DATABASE, "-d", DATABASE, "--no-owner", DUMP);
        // Without this, GREEN finds BLUE's nodes in the copied discovery table and passes their mTLS check with the copied
        // certificate, so it joins BLUE's Infinispan cluster when both versions' JGroups are compatible.
        exec(greenDatabase, "psql", "-U", DATABASE, "-d", DATABASE, "-c",
                "DELETE FROM jgroups_ping; DELETE FROM server_config WHERE server_config_key = 'crt_jgroups'");
        cloned = true;
    }

    /**
     * Starts {@code GREEN} on the cloned database; it migrates the database on startup.
     */
    public KeycloakNode startGreen() {
        return startGreen(Map.of());
    }

    /** Starts {@code GREEN} on the cloned database with the runtime options in {@code env}. */
    public KeycloakNode startGreen(Map<String, String> env) {
        if (!cloned) {
            throw new IllegalStateException("Clone the BLUE database first");
        }
        cloned = false;
        greenNode = startKeycloak("GREEN", "GREEN", "kc-green", greenImage, "db-green", false, env);
        return greenNode;
    }

    /**
     * Starts {@code GREEN} on the cloned database with the {@code stateless} feature, which needs its own image because
     * features are build options (SC-3); {@code env} adds runtime options.
     */
    public KeycloakNode startStatelessGreen(Map<String, String> env) {
        if (!cloned) {
            throw new IllegalStateException("Clone the BLUE database first");
        }
        cloned = false;
        statelessGreenImage = keycloakImage("GREEN", settings.greenVersion(), "--features=stateless");
        greenNode = startKeycloak("GREEN", "GREEN", "kc-green", statelessGreenImage, "db-green", false, env);
        return greenNode;
    }

    /**
     * Starts a second stateless node of {@code GREEN} on its database, after {@link #startStatelessGreen}; with another
     * {@code KC_CACHE_EMBEDDED_CLUSTER_NAME} in {@code env}, it forms a cache cluster of its own on the same database.
     */
    public KeycloakNode startSecondStatelessGreen(Map<String, String> env) {
        if (statelessGreenImage == null) {
            throw new IllegalStateException("Start the stateless GREEN first");
        }
        return secondGreenNode = startKeycloak("GREEN-2", "GREEN", "kc-green-2", statelessGreenImage, "db-green", false, env);
    }

    /**
     * Starts a second node of {@code BLUE} on the same database; it joins the first node's Keycloak cluster through the
     * default {@code jdbc-ping} discovery. The proxy keeps checking and delivering to the first node only.
     */
    public KeycloakNode startSecondBlueNode() {
        return startSecondBlueNode(Map.of());
    }

    /** Starts a second node of {@code BLUE} with the runtime options in {@code env}. */
    public KeycloakNode startSecondBlueNode(Map<String, String> env) {
        return secondBlueNode = startKeycloak("BLUE-2", "BLUE", "kc-blue-2", blueImage, "db-blue", false, env);
    }

    /**
     * Builds {@code GREEN}'s image again from the extension JAR as it is now, when the JAR changed since the last build, so the next
     * {@link #startGreen()} runs the current build of the extension (R-SBX-15); returns whether it rebuilt the image.
     */
    public boolean rebuildGreenImage() {
        long modified = spiJarModified();
        if (modified == greenSpiJarModified) {
            return false;
        }
        greenImage = keycloakImage("GREEN", settings.greenVersion(), null, ++greenRebuilds);
        get(greenImage);
        greenSpiJarModified = modified;
        return true;
    }

    private long spiJarModified() {
        try {
            return Files.getLastModifiedTime(settings.spiJar()).toMillis();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** Stops {@code GREEN} and starts it again on its database as it is, without a clone, as a restart of its node does. */
    public KeycloakNode restartGreen() {
        if (greenNode == null) {
            throw new IllegalStateException("GREEN does not run");
        }
        stopGreen();
        return startStoppedGreen();
    }

    /** Stops {@code BLUE} without removing its database. */
    void stopBlue() {
        if (blueNode != null) {
            GenericContainer<?> container = blueNode.container();
            synchronized (containers) {
                containers.remove(container);
                keycloakContainers.remove(container);
            }
            stopKeycloakContainer(container);
            blueNode = null;
        }
    }

    /** Starts a stopped serving node on its existing database. */
    KeycloakNode startStoppedBlue() {
        blueNode = startKeycloak("BLUE", "BLUE", "kc-blue", blueImage, "db-blue", false, Map.of());
        return blueNode;
    }

    /** Starts a stopped serving node on its existing database. */
    KeycloakNode startStoppedGreen() {
        greenNode = startKeycloak("GREEN", "GREEN", "kc-green", greenImage, "db-green", false, Map.of());
        return greenNode;
    }

    /** Stops {@code GREEN}; its database stays until the next clone. */
    public void stopGreen() {
        if (greenNode != null) {
            GenericContainer<?> container = greenNode.container();
            synchronized (containers) {
                containers.remove(container);
                keycloakContainers.remove(container);
            }
            stopKeycloakContainer(container);
            greenNode = null;
        }
    }

    /** Whether the shared directory has an entry with the user ID {@code uid}, as its administrator searches it. */
    public boolean inDirectory(String uid) {
        return exec(ldap, "ldapsearch", "-x", "-LLL", "-H", "ldap://localhost", "-D", LDAP_BIND_DN, "-w", secrets.ldapAdminPassword(), "-b", LDAP_BASE,
                "(uid=" + uid + ")", "dn").contains("dn: ");
    }

    /** Runs a query on the {@code BLUE} database and returns its rows, one per line, with {@code |} between columns. */
    public String queryBlueDatabase(String sql) {
        return exec(blueDatabase, "psql", "-U", DATABASE, "-d", DATABASE, "-tA", "-c", sql);
    }

    /** Runs a query on the {@code GREEN} database and returns its rows, one per line, with {@code |} between columns. */
    public String queryGreenDatabase(String sql) {
        return exec(greenDatabase, "psql", "-U", DATABASE, "-d", DATABASE, "-tA", "-c", sql);
    }

    /** The IDs of the containers that are running, so a test can check that closing removes them (R-SBX-6). */
    public List<String> containerIds() {
        synchronized (containers) {
            return containers.stream().map(GenericContainer::getContainerId).toList();
        }
    }

    public String networkId() {
        return network.getId();
    }

    /**
     * The proxy status and the last log lines of every container that is running, for the report of a failed test.
     */
    public String diagnostics() {
        StringBuilder out = new StringBuilder();
        if (proxy != null) {
            out.append("--- proxy /q/switchyard/status\n");
            try {
                out.append(proxy.status().toPrettyString());
            } catch (RuntimeException e) {
                out.append("unavailable: ").append(e);
            }
            out.append('\n').append(tail("proxy", proxy.logs()));
        }
        if (blueNode != null) {
            out.append(tail("BLUE", blueNode.logs()));
        }
        if (secondBlueNode != null) {
            out.append(tail("BLUE-2", secondBlueNode.logs()));
        }
        if (greenNode != null) {
            out.append(tail("GREEN", greenNode.logs()));
        }
        if (secondGreenNode != null) {
            out.append(tail("GREEN-2", secondGreenNode.logs()));
        }
        return out.toString();
    }

    private static String tail(String name, String logs) {
        String[] lines = logs.split("\n");
        int from = Math.max(0, lines.length - LOG_TAIL_LINES);
        return "--- last log lines of " + name + "\n" + String.join("\n", Arrays.copyOfRange(lines, from, lines.length)) + "\n";
    }

    /**
     * Replaces the proxy as an operator would (D-81): copies its state file out, stops it, and starts a new proxy with the
     * file and the same host ports, so the clusters' {@code --hostname} still matches. The queue in memory is lost.
     */
    public ProxyNode restartProxy() {
        GenericContainer<?> old = proxy.container();
        byte[] state = old.copyFileFromContainer(STATE_FILE, InputStream::readAllBytes);
        List<String> bindings = List.of(old.getMappedPort(8080) + ":8080", old.getMappedPort(9000) + ":9000");
        synchronized (containers) {
            containers.remove(old);
        }
        // a graceful stop, so the proxy logs the batches its shutdown discards (R-DLV-9)
        DockerClientFactory.instance().client().stopContainerCmd(old.getContainerId()).withTimeout(30).exec();
        stoppedProxyLogs = old.getLogs();
        old.stop();
        proxy = startProxy(state, bindings);
        return proxy;
    }

    /** The log of the proxy that the last {@link #restartProxy()} stopped. */
    public String stoppedProxyLogs() {
        return stoppedProxyLogs;
    }

    private ProxyNode startProxy() {
        // The image that the release publishes, from the build context of switchyard-proxy (D-143)
        Path dockerfile = settings.proxyImage().resolve("Dockerfile");
        // Testcontainers pre-fetches the base image without the ARG's default, so it gets the default as a build argument
        proxyImage = new ImageFromDockerfile("switchyard-proxy-e2e", true)
                .withDockerfile(dockerfile)
                .withBuildArg("BASE_IMAGE", baseImage(dockerfile));
        return startProxy(null, sandbox == null ? null : List.of(sandbox.binding(sandbox.publicPort(), 8080), sandbox.binding(sandbox.managementPort(), 9000)));
    }

    private ProxyNode startProxy(byte[] state, List<String> bindings) {
        GenericContainer<?> container = new GenericContainer<>(proxyImage)
                .withNetwork(network)
                .withNetworkAliases(PROXY_ALIAS)
                .withEnv("SWITCHYARD_SECRET", secrets.switchyardSecret())
                .withEnv("SWITCHYARD_INITIAL_MODE", "BLUE")
                .withEnv("SWITCHYARD_CLUSTERS_BLUE_URL", "http://kc-blue:8080")
                .withEnv("SWITCHYARD_CLUSTERS_GREEN_URL", "http://kc-green:8080")
                .withEnv("QUARKUS_SHUTDOWN_DELAY", "0s")
                .withEnv("QUARKUS_OTEL_SDK_DISABLED", "false")
                .withEnv("QUARKUS_OTEL_SERVICE_NAME", "switchyard-proxy")
                .withEnv("QUARKUS_OTEL_EXPORTER_OTLP_ENDPOINT", OTLP_ENDPOINT)
                .withEnv(proxyEnv)
                .withExposedPorts(8080, 9000)
                .waitingFor(Wait.forHttp("/q/health/ready").forPort(9000).withStartupTimeout(Duration.ofMinutes(2)));
        if (sandbox == null) {
            // the tests give up a failing batch within seconds (R-DLV-5); the sandbox keeps the defaults
            container.withEnv("SWITCHYARD_DELIVERY_REQUEST_TIMEOUT", "3s").withEnv("SWITCHYARD_DELIVERY_MAX_RETRY_TIME", "5s");
            // an empty rules file, which a test replaces and reloads (ProxyNode.replaceRules)
            container.withEnv("SWITCHYARD_RULES_FILE", ProxyNode.RULES_FILE)
                    .withCopyToContainer(Transferable.of(ProxyNode.EMPTY_RULES.getBytes(StandardCharsets.UTF_8), 0666), ProxyNode.RULES_FILE);
        } else {
            container.withEnv("SWITCHYARD_QUEUE_MEMORY_SIZE", SandboxMain.QUEUE_MEMORY_SIZE);
            // the directory, not the file, so a reload reads a file that an editor replaced on saving; relabelled for SELinux
            container.withEnv("SWITCHYARD_RULES_FILE", SANDBOX_RULES_DIRECTORY + "/" + SandboxMain.RULES_FILE_NAME)
                    .withCreateContainerCmdModifier(cmd -> cmd.getHostConfig().withBinds(new Bind(sandboxRules.toString(),
                            new Volume(SANDBOX_RULES_DIRECTORY), AccessMode.ro, SELContext.shared)));
        }
        List<String> ports = bindings == null ? new ArrayList<>() : new ArrayList<>(bindings);
        if (DEBUG) {
            // the proxy's image runs java directly, which reads the agent from this variable; a debugger attaches without suspending it
            container.withEnv("JAVA_TOOL_OPTIONS", "-agentlib:jdwp=transport=dt_socket,server=y,suspend=n,address=*:" + DEBUG_PORT);
            container.addExposedPort(DEBUG_PORT);
            if (sandbox != null) {
                ports.add(sandbox.binding(sandbox.debugPort("proxy"), DEBUG_PORT));
            }
        }
        if (!ports.isEmpty()) {
            container.setPortBindings(ports);
        }
        if (state != null) {
            container.withCopyToContainer(Transferable.of(state, 0666), STATE_FILE);
        }
        forwardLogs(container, "proxy");
        start(container);
        logDebugPort(container, "proxy");
        progress.accept("Proxy ready" + debugPortNote("proxy"));
        return new ProxyNode(container, secrets.switchyardSecret(), relativePath);
    }

    private static String baseImage(Path dockerfile) {
        try {
            return Files.readAllLines(dockerfile).stream()
                    .filter(line -> line.startsWith("ARG BASE_IMAGE="))
                    .map(line -> line.substring("ARG BASE_IMAGE=".length()).strip())
                    .findFirst()
                    .orElseThrow(() -> new IllegalStateException("No ARG BASE_IMAGE with a default in " + dockerfile));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    // D-82: all-in-one, which keeps the traces in memory
    private GenericContainer<?> startJaeger() {
        GenericContainer<?> container = new GenericContainer<>(DockerImageName.parse(settings.jaegerImage()))
                .withNetwork(network)
                .withNetworkAliases(JAEGER_ALIAS)
                .withExposedPorts(JAEGER_UI_PORT)
                .waitingFor(Wait.forHttp("/").forPort(JAEGER_UI_PORT).withStartupTimeout(Duration.ofMinutes(2)));
        if (sandbox != null) {
            container.setPortBindings(List.of(sandbox.binding(sandbox.jaegerPort(), JAEGER_UI_PORT)));
        }
        start(container);
        progress.accept("Jaeger ready");
        return container;
    }

    /**
     * Prometheus scrapes the nodes and the proxy by their network aliases and loads the rules file of {@code examples/metrics} (R-SBX-24);
     * it scrapes OpenMetrics, the only format that carries exemplars, and keeps them, the trace IDs that Grafana links to Jaeger (D-230).
     */
    private GenericContainer<?> startPrometheus() {
        GenericContainer<?> container = new GenericContainer<>(DockerImageName.parse(settings.prometheusImage()))
                .withNetwork(network)
                .withNetworkAliases(PROMETHEUS_ALIAS)
                .withCommand("--config.file=/etc/prometheus/prometheus.yaml", "--storage.tsdb.path=/prometheus", "--enable-feature=exemplar-storage")
                .withExposedPorts(PROMETHEUS_PORT)
                .withCopyToContainer(Transferable.of(prometheusConfigWithExemplars()), "/etc/prometheus/prometheus.yaml")
                .withCopyToContainer(MountableFile.forHostPath(sandboxMetrics.resolve("prometheus/switchyard-rules.yaml")), "/etc/prometheus/switchyard-rules.yaml")
                .waitingFor(Wait.forHttp("/-/ready").forPort(PROMETHEUS_PORT).withStartupTimeout(Duration.ofMinutes(2)));
        container.setPortBindings(List.of(sandbox.binding(sandbox.prometheusPort(), PROMETHEUS_PORT)));
        start(container);
        progress.accept("Prometheus ready");
        return container;
    }

    /**
     * The example's scrape configuration, scraping OpenMetrics only (D-230): Quarkus, in Keycloak and the proxy, answers with the
     * plain text format, which has no exemplars, whenever the Accept header names it, whatever its weight.
     */
    private String prometheusConfigWithExemplars() {
        try {
            String config = Files.readString(sandboxMetrics.resolve("prometheus/prometheus.yaml"));
            if (!config.contains("\nglobal:\n  scrape_interval: 5s\n")) {
                throw new IllegalStateException("No global scrape interval in " + sandboxMetrics.resolve("prometheus/prometheus.yaml"));
            }
            return config.replace("\nglobal:\n  scrape_interval: 5s\n",
                    "\nglobal:\n  scrape_interval: 5s\n  scrape_protocols: [OpenMetricsText1.0.0]\n");
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /**
     * The data sources of the sandbox's Grafana: the example's Prometheus, whose exemplars link to their traces in the Jaeger UI, and Jaeger
     * for Explore (D-230). The link opens the Jaeger UI, as Grafana's link to a data source asks for a TraceQL query, which only Tempo knows.
     */
    private String grafanaDatasources() {
        return """
            apiVersion: 1

            datasources:
              - name: Prometheus
                type: prometheus
                uid: prometheus
                access: proxy
                url: http://%s:%d
                isDefault: true
                editable: false
                jsonData:
                  timeInterval: 5s
                  # $$ keeps Grafana from reading ${...} as an environment variable
                  exemplarTraceIdDestinations:
                    - name: trace_id
                      urlDisplayLabel: Open in Jaeger
                      url: %s/trace/$${__value.raw}
              - name: Jaeger
                type: jaeger
                uid: jaeger
                access: proxy
                url: http://%s:%d
                editable: false
            """.formatted(PROMETHEUS_ALIAS, PROMETHEUS_PORT, sandbox.jaegerUrl().replaceAll("/+$", ""), JAEGER_ALIAS, JAEGER_UI_PORT);
    }

    /**
     * The example dashboard with exemplars on each query of a histogram's buckets, the queries whose samples carry trace IDs (D-230).
     */
    private String dashboardWithExemplars() {
        try {
            ObjectMapper mapper = new ObjectMapper();
            JsonNode dashboard = mapper.readTree(sandboxMetrics.resolve("grafana/switchyard.json").toFile());
            for (JsonNode panel : dashboard.path("panels")) {
                for (JsonNode target : panel.path("targets")) {
                    if (target.path("expr").asText().contains("_bucket")) {
                        ((ObjectNode) target).put("exemplar", true);
                    }
                }
            }
            return mapper.writerWithDefaultPrettyPrinter().writeValueAsString(dashboard);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /**
     * Grafana provisions the dashboard of {@code examples/metrics}; its admin password is the sandbox's (R-SBX-24).
     * Unlike the examples, the sandbox links the exemplars of Prometheus to the Jaeger UI and shows them on the dashboard's histogram queries (D-230).
     */
    private GenericContainer<?> startGrafana() {
        GenericContainer<?> container = new GenericContainer<>(DockerImageName.parse(settings.grafanaImage()))
                .withNetwork(network)
                .withNetworkAliases(GRAFANA_ALIAS)
                .withEnv("GF_SECURITY_ADMIN_PASSWORD", secrets.adminPassword())
                .withExposedPorts(GRAFANA_PORT)
                .withCreateContainerCmdModifier(cmd -> cmd.getHostConfig().withBinds(new Bind(sandboxMetrics.resolve("grafana/provisioning/dashboards").toString(),
                        new Volume("/etc/grafana/provisioning/dashboards"), AccessMode.ro, SELContext.shared)))
                .withCopyToContainer(Transferable.of(grafanaDatasources()), "/etc/grafana/provisioning/datasources/sandbox.yaml")
                .withCopyToContainer(Transferable.of(dashboardWithExemplars()), "/var/lib/grafana/dashboards/switchyard.json")
                .waitingFor(Wait.forHttp("/api/health").forPort(GRAFANA_PORT).withStartupTimeout(Duration.ofMinutes(2)));
        if (sandbox.loopback()) {
            // the fixed password "admin" makes Grafana force a change at the first login; only this machine reaches the port, so skip the login
            container.withEnv("GF_AUTH_ANONYMOUS_ENABLED", "true").withEnv("GF_AUTH_ANONYMOUS_ORG_ROLE", "Admin");
        }
        container.setPortBindings(List.of(sandbox.binding(sandbox.grafanaPort(), GRAFANA_PORT)));
        start(container);
        progress.accept("Grafana ready");
        return container;
    }

    /**
     * The shared LDAP directory (D-120): OpenLDAP from Alpine's packages, configured at start with the generated administrator
     * password and loaded with a seed LDIF generated with the user password (C-15).
     */
    private GenericContainer<?> startLdap() {
        ImageFromDockerfile image = new ImageFromDockerfile("switchyard-ldap-e2e", true)
                .withFileFromString("start.sh", readResource("/ldap/start.sh"))
                .withDockerfileFromBuilder(builder -> builder
                        .from(settings.alpineImage())
                        .run("apk add --no-cache openldap openldap-back-mdb openldap-clients")
                        .copy("start.sh", "/start.sh")
                        .run("chmod 755 /start.sh")
                        .entryPoint("/start.sh")
                        .build());
        GenericContainer<?> container = new GenericContainer<>(image)
                .withNetwork(network)
                .withNetworkAliases(LDAP_ALIAS)
                .withEnv("LDAP_BASE", LDAP_BASE)
                .withEnv("LDAP_ADMIN", LDAP_BIND_DN)
                .withEnv("LDAP_ADMIN_PASSWORD", secrets.ldapAdminPassword())
                .withCopyToContainer(Transferable.of(ldapSeed()), LDAP_SEED)
                .waitingFor(Wait.forSuccessfulCommand("ldapsearch -x -LLL -H ldap://localhost -b '' -s base namingContexts")
                        .withStartupTimeout(Duration.ofMinutes(2)));
        if (sandbox != null) {
            container.setPortBindings(List.of(sandbox.binding(sandbox.ldapPort(), 389)));
        }
        forwardLogs(container, "ldap");
        start(container);
        progress.accept("LDAP directory ready");
        return container;
    }

    private String ldapSeed() {
        StringBuilder ldif = new StringBuilder("""
                dn: %1$s
                objectClass: dcObject
                objectClass: organization
                dc: switchyard
                o: Switchyard

                dn: ou=without-import,%1$s
                objectClass: organizationalUnit
                ou: without-import

                dn: ou=with-import,%1$s
                objectClass: organizationalUnit
                ou: with-import
                """.formatted(LDAP_BASE));
        if (sandbox != null) {
            return ldif.append(ldapUser(LDAP_SANDBOX_USER, "without-import")).toString();
        }
        LDAP_WITHOUT_IMPORT_USERS.forEach(uid -> ldif.append(ldapUser(uid, "without-import")));
        LDAP_WITH_IMPORT_USERS.forEach(uid -> ldif.append(ldapUser(uid, "with-import")));
        return ldif.toString();
    }

    private String ldapUser(String uid, String ou) {
        return """

                dn: uid=%1$s,ou=%2$s,%3$s
                objectClass: inetOrgPerson
                uid: %1$s
                cn: %4$s
                sn: Directory
                mail: %1$s@ldap.example
                userPassword: %5$s
                """.formatted(uid, ou, LDAP_BASE, Character.toUpperCase(uid.charAt(0)) + uid.substring(1), secrets.userPassword());
    }

    /** The stub of CIBA's HTTP authentication channel (T-192), run with the JDK of a Keycloak image that the environment builds anyway. */
    private GenericContainer<?> startCibaStub(Future<String> image) {
        String classFile = CibaChannelStub.class.getName().replace('.', '/') + ".class";
        byte[] bytes;
        try (InputStream in = CibaChannelStub.class.getResourceAsStream("/" + classFile)) {
            bytes = in.readAllBytes();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        GenericContainer<?> container = new GenericContainer<>(DockerImageName.parse(get(image)))
                .withNetwork(network)
                .withNetworkAliases(CIBA_STUB_ALIAS)
                .withCopyToContainer(Transferable.of(bytes), "/tmp/stub/" + classFile)
                .withCreateContainerCmdModifier(cmd -> cmd.withEntrypoint("java"))
                .withCommand("-cp", "/tmp/stub", CibaChannelStub.class.getName())
                .withExposedPorts(CibaChannelStub.PORT)
                .waitingFor(Wait.forHttp("/health/ready").forPort(CibaChannelStub.PORT).withStartupTimeout(Duration.ofMinutes(2)));
        forwardLogs(container, "ciba-stub");
        start(container);
        return container;
    }

    private PostgreSQLContainer startDatabase(String alias) {
        PostgreSQLContainer database = new PostgreSQLContainer(DockerImageName.parse(settings.postgresImage()).asCompatibleSubstituteFor("postgres"))
                .withDatabaseName(DATABASE)
                .withUsername(DATABASE)
                .withPassword(secrets.databasePassword())
                .withNetwork(network)
                .withNetworkAliases(alias);
        start(database);
        progress.accept("Database " + alias + " ready");
        return database;
    }

    /**
     * A Keycloak image with the SPI and, for tests only, the time offset provider (D-11), built for PostgreSQL and health
     * checks and tracing (D-82), so the container starts with {@code --optimized}; the build runs when the returned future is first read.
     * In the sandbox, the image also has an account theme whose logo names the cluster.
     */
    private Future<String> keycloakImage(String cluster, String version) {
        return keycloakImage(cluster, version, null);
    }

    private Future<String> keycloakImage(String cluster, String version, String features) {
        return keycloakImage(cluster, version, features, 0);
    }

    /** The spans each Keycloak node buffers for export to Jaeger, eight times OpenTelemetry's default. */
    private static final int SPAN_QUEUE_SIZE = 16384;

    /** A rebuild gets a tag of its own, so the new container does not start from the image of an earlier build. */
    private Future<String> keycloakImage(String cluster, String version, String extraFeatures, int rebuild) {
        String testFeatures = sandbox == null ? testFeatures(version, extraFeatures) : extraFeatures;
        String features = relativePath.isEmpty() ? testFeatures : (testFeatures == null ? "" : testFeatures + " ") + "--http-relative-path=" + relativePath;
        String tag = E2eSettings.imageTag(version);
        String name = (sandbox == null ? "switchyard-keycloak-e2e-" + tag : "switchyard-keycloak-sandbox-" + cluster.toLowerCase(Locale.ROOT) + "-" + tag)
                + (features == null ? "" : "-" + features.replaceAll("[^a-z0-9]+", "-").replaceAll("^-|-$", ""))
                + (rebuild == 0 ? "" : ":rebuild-" + rebuild);
        ImageFromDockerfile image = new ImageFromDockerfile(name, true)
                .withFileFromPath("switchyard-spi.jar", settings.spiJar())
                // a burst of tests fills the default queue of 2,048 spans, and the exporter drops the spans that do not fit
                .withFileFromString("quarkus.properties", "quarkus.otel.bsp.max.queue.size=" + SPAN_QUEUE_SIZE + "\n");
        if (!tag.equals(version)) {
            // the tag nightly moves, so the build pulls it instead of using a cached image (R-CI-11)
            image.withBuildImageCmdModifier(cmd -> cmd.withPull(true));
        }
        if (sandbox == null) {
            image.withFileFromPath("keycloak-test-framework-remote-providers.jar", settings.timeOffsetProvider(version));
            image.withFileFromPath("switchyard-e2e-providers.jar", settings.e2eProvidersJar());
        } else {
            image.withFileFromString("theme/account/theme.properties", "parent=keycloak.v3\nlogo=switchyard-cluster.svg\n")
                    .withFileFromString("theme/account/resources/switchyard-cluster.svg", clusterLogo(cluster, version));
        }
        return image.withDockerfileFromBuilder(builder -> {
            builder.from("quay.io/keycloak/keycloak:" + tag)
                    .copy("switchyard-spi.jar", "/opt/keycloak/providers/")
                    .copy("quarkus.properties", "/opt/keycloak/conf/");
            if (!tag.equals(version)) {
                // the nightly build refuses a database that a release migrated, such as BLUE's copy, unless allowed (R-CI-11)
                builder.env("KC_SPI_DATASTORE__LEGACY__ALLOW_MIGRATE_EXISTING_DATABASE_TO_SNAPSHOT", "true");
            }
            if (sandbox == null) {
                builder.copy("keycloak-test-framework-remote-providers.jar", "/opt/keycloak/providers/");
                builder.copy("switchyard-e2e-providers.jar", "/opt/keycloak/providers/");
            } else {
                builder.copy("theme/", "/opt/keycloak/themes/" + SANDBOX_THEME + "/");
            }
            builder.run("/opt/keycloak/bin/kc.sh build --db=postgres --health-enabled=true --metrics-enabled=true --tracing-enabled=true" + (features == null ? "" : " " + features));
        });
    }

    /**
     * Merges a test's feature flag of the form {@code --features=…} with SCIM's, which is experimental in 26.6, preview in 26.7 and on by default
     * from 26.8; SCIM answers only in a realm that enables it (T-173).
     */
    private static String testFeatures(String version, String extraFeatures) {
        List<String> features = new ArrayList<>();
        if (!E2eSettings.atLeast(version, "26.8.0")) {
            features.add("scim-api");
        }
        if (extraFeatures != null) {
            features.add(extraFeatures.substring(extraFeatures.indexOf('=') + 1));
        }
        return features.isEmpty() ? null : "--features=" + String.join(",", features);
    }

    /** The cluster's colour with its name and Keycloak version, so a presenter sees which version serves the page (R-SBX-18). */
    private static String clusterLogo(String cluster, String version) {
        String color = "BLUE".equals(cluster) ? "#2b9af3" : "#3e8635";
        return """
                <svg xmlns="http://www.w3.org/2000/svg" width="220" height="36" viewBox="0 0 220 36">
                  <rect width="220" height="36" rx="6" fill="%s"/>
                  <text x="110" y="25" text-anchor="middle" font-family="sans-serif" font-size="18" font-weight="bold" fill="#fff">%s %s</text>
                </svg>
                """.formatted(color, cluster, version);
    }

    private KeycloakNode startKeycloak(String name, String cluster, String alias, Future<String> image, String databaseAlias, boolean importRealm) {
        return startKeycloak(name, cluster, alias, image, databaseAlias, importRealm, Map.of());
    }

    private KeycloakNode startKeycloak(String name, String cluster, String alias, Future<String> image, String databaseAlias, boolean importRealm,
            Map<String, String> env) {
        GenericContainer<?> container = new GenericContainer<>(DockerImageName.parse(get(image)))
                .withNetwork(network)
                .withNetworkAliases(alias)
                .withEnv("KC_BOOTSTRAP_ADMIN_USERNAME", "admin")
                .withEnv("KC_BOOTSTRAP_ADMIN_PASSWORD", secrets.adminPassword())
                .withEnv("KC_BOOTSTRAP_ADMIN_CLIENT_ID", AdminClient.CLIENT_ID)
                .withEnv("KC_BOOTSTRAP_ADMIN_CLIENT_SECRET", secrets.adminClientSecret())
                .withEnv("KC_DB_URL", "jdbc:postgresql://" + databaseAlias + ":5432/" + DATABASE)
                .withEnv("KC_DB_USERNAME", DATABASE)
                .withEnv("KC_DB_PASSWORD", secrets.databasePassword())
                .withEnv("KC_HOSTNAME", publicUrl)
                .withEnv("KC_HTTP_ENABLED", "true")
                // the proxy sends X-Forwarded-* with switchyard.proxy-headers=xforwarded, as behind a shared ingress with a relative path
                .withEnv("KC_PROXY_HEADERS", relativePath.isEmpty() ? "forwarded" : "xforwarded")
                .withEnv("KC_HTTP_METRICS_HISTOGRAMS_ENABLED", "true")
                .withEnv("KC_TRACING_ENDPOINT", OTLP_ENDPOINT)
                .withEnv("KC_TRACING_SERVICE_NAME", "keycloak-" + cluster.toLowerCase(Locale.ROOT))
                .withEnv("KC_SPI_EVENTS_LISTENER__SWITCHYARD__CLUSTER", cluster)
                .withEnv("KC_SPI_EVENTS_LISTENER__SWITCHYARD__PROXY_URL", proxyUrl)
                .withEnv("KC_SPI_EVENTS_LISTENER__SWITCHYARD__SECRET", secrets.switchyardSecret())
                .withEnv("KC_SPI_EVENTS_LISTENER__SWITCHYARD__ENCRYPTION_KEY", secrets.encryptionKey())
                .withEnv("KC_SHUTDOWN_DELAY", "0")
                // a DEBUG line per dispatched batch, with its item identifiers, and one per scheduled task that ran
                .withEnv("KC_LOG_LEVEL", "info,org.keycloak.switchyard:debug,org.keycloak.services.scheduled:debug")
                // Keycloak's expiry tasks run every 15 seconds instead of every 15 minutes, so a test sees them run with the wrapped event store
                .withEnv("KC_SPI_SCHEDULED__INTERVAL", "15")
                .withExposedPorts(8080, 9000)
                // the management interface moves under the relative path too
                .waitingFor(Wait.forHttp(relativePath + "/health/ready").forPort(9000).withStartupTimeout(Duration.ofMinutes(5)));
        container.withEnv("KC_SPI_EVENTS_LISTENER__SWITCHYARD__CAPTURE_REFRESH_INTERVAL", sandbox == null ? "5s" : "10s");
        String peerAlias = "BLUE".equals(cluster) ? "kc-green" : "kc-blue";
        container.withEnv("KC_SPI_EVENTS_LISTENER__SWITCHYARD__PEER_URL", "http://" + peerAlias + ":8080" + relativePath);
        container.withEnv(env);
        if (DEBUG) {
            // kc.sh opens the debug port without suspending; in the tests, a debugger attaches at the mapped port that the log names
            container.withEnv("DEBUG", "true").withEnv("DEBUG_PORT", "*:" + DEBUG_PORT).withEnv("DEBUG_SUSPEND", "n");
            container.addExposedPort(DEBUG_PORT);
        }
        if (sandbox != null) {
            int adminPort = "BLUE".equals(name) ? sandbox.blueAdminPort() : sandbox.greenAdminPort();
            List<String> ports = new ArrayList<>(List.of(sandbox.binding(adminPort, 8080)));
            if (DEBUG) {
                ports.add(sandbox.binding(sandbox.debugPort(name), DEBUG_PORT));
            }
            container.setPortBindings(ports);
            container.withEnv("KC_HOSTNAME_ADMIN", sandbox.adminUrl(name));
        }
        forwardLogs(container, "keycloak-" + name);
        if (dispatchTimeout != null) {
            container.withEnv("KC_SPI_EVENTS_LISTENER__SWITCHYARD__DISPATCH_TIMEOUT", dispatchTimeout);
        }
        if (cibaStub != null) {
            container.withEnv("KC_SPI_CIBA_AUTH_CHANNEL__CIBA_HTTP_AUTH_CHANNEL__HTTP_AUTHENTICATION_CHANNEL_URI",
                    "http://" + CIBA_STUB_ALIAS + ":" + CibaChannelStub.PORT + "/");
        }
        if (importRealm) {
            String realm = (sandbox == null ? withTestFederation(readResource("/realm-test.json")) : readResource("/realm-test.json"))
                    .replace("@USER_PASSWORD@", secrets.userPassword())
                    .replace("@CLIENT_SECRET@", secrets.clientSecret());
            container.withCopyToContainer(Transferable.of(realm), "/opt/keycloak/data/import/realm-test.json")
                    .withCommand("start", "--optimized", "--import-realm");
            container.withCopyToContainer(Transferable.of(readResource("/realm-ldap.json")
                    .replace("@LDAP_URL@", "ldap://" + LDAP_ALIAS + ":389")
                    .replace("@LDAP_BIND_PASSWORD@", secrets.ldapAdminPassword())
                    .replace("@CLIENT_SECRET@", secrets.clientSecret())), "/opt/keycloak/data/import/realm-ldap.json");
        } else {
            container.withCommand("start", "--optimized");
        }
        startKeycloakContainer(container);
        logDebugPort(container, "keycloak-" + name);
        KeycloakNode node = new KeycloakNode(name, container, secrets.adminClientSecret(), relativePath);
        if (sandbox != null) {
            // The admin console logs in at its realm's frontend URL; without this, it would log in through the proxy.
            node.admin().put("/master", Map.of("attributes", Map.of("frontendUrl", sandbox.adminUrl(name))));
            if (importRealm) {
                // the clone carries the setting to GREEN, whose image has its own variant of the theme
                node.admin().put("/" + REALM, Map.of("accountTheme", SANDBOX_THEME));
                node.admin().put("/" + LDAP_REALM, Map.of("accountTheme", SANDBOX_THEME));
            }
        }
        progress.accept(name + " ready" + debugPortNote(name));
        return node;
    }

    /** The sandbox names a component's fixed debug port as soon as it is ready, so a debugger can attach during the startup (R-SBX-13). */
    private String debugPortNote(String component) {
        return DEBUG && sandbox != null ? ", debugger at " + sandbox.host() + ":" + sandbox.debugPort(component) : "";
    }

    /** The sandbox prints its fixed debug ports instead (R-SBX-13). */
    private void logDebugPort(GenericContainer<?> container, String name) {
        if (DEBUG && sandbox == null) {
            LoggerFactory.getLogger(SwitchyardEnvironment.class).info("Debugger of {} at localhost:{}", name, container.getMappedPort(DEBUG_PORT));
        }
    }

    private void forwardLogs(GenericContainer<?> container, String logger) {
        if (sandbox == null) {
            container.withLogConsumer(new Slf4jLogConsumer(LoggerFactory.getLogger(logger)).withSeparateOutputStreams());
        }
    }

    private void start(GenericContainer<?> container) {
        synchronized (containers) {
            containers.add(container);
        }
        container.start();
    }

    private void startKeycloakContainer(GenericContainer<?> container) {
        synchronized (containers) {
            keycloakContainers.add(container);
        }
        start(container);
    }

    private static void stopKeycloakContainer(GenericContainer<?> container) {
        DockerClientFactory.instance().client().stopContainerCmd(container.getContainerId()).withTimeout(30).exec();
        container.stop();
    }

    private static String get(Future<String> image) {
        try {
            return image.get();
        } catch (ExecutionException e) {
            throw new IllegalStateException("Building an image failed", e.getCause());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    private static String exec(GenericContainer<?> container, String... command) {
        try {
            Container.ExecResult result = container.execInContainer(command);
            if (result.getExitCode() != 0) {
                throw new IllegalStateException(String.join(" ", command) + " failed with " + result.getExitCode() + ": " + result.getStderr());
            }
            return result.getStdout();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    // D-118: only the test images have the provider, and Keycloak refuses to import a component without one
    private static String withTestFederation(String realm) {
        try {
            ObjectNode representation = (ObjectNode) MAPPER.readTree(realm);
            representation.withObject("/components").setAll((ObjectNode) MAPPER.readTree(readResource("/realm-test-federation.json")));
            return MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(representation);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static String readResource(String name) {
        try (InputStream in = SwitchyardEnvironment.class.getResourceAsStream(name)) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    @Override
    public void close() {
        List<GenericContainer<?>> running;
        List<GenericContainer<?>> keycloak;
        synchronized (containers) {
            running = new ArrayList<>(containers);
            keycloak = new ArrayList<>(keycloakContainers);
        }
        for (int i = running.size() - 1; i >= 0; i--) {
            try {
                GenericContainer<?> container = running.get(i);
                if (keycloak.contains(container)) {
                    stopKeycloakContainer(container);
                } else {
                    container.stop();
                }
            } catch (RuntimeException e) {
                LoggerFactory.getLogger(SwitchyardEnvironment.class).warn("Unable to stop container", e);
            }
        }
        network.close();
    }
}
