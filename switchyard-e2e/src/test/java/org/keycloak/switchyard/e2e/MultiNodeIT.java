// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.e2e;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.keycloak.switchyard.e2e.SharedEnvironment.REALM_PATH;
import static org.keycloak.switchyard.e2e.SharedEnvironment.TIMEOUT;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.regex.Pattern;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * Two {@code BLUE} nodes in one Keycloak cluster change the same user or session at the same moment, and after the queue has
 * drained, {@code GREEN} shows the same users and sessions as {@code BLUE} (R-E2E-5, R-SPK-2).
 * <p>
 * Only the Maven profile {@code extended} runs it (D-50); {@code -Dmultinode.runs} sets the runs per scenario.
 * The report goes to the test output and to {@code target/multi-node/report.txt}.
 */
class MultiNodeIT {

    private static final Pattern TWO_MEMBERS = Pattern.compile("ISPN000094: Received new cluster view .*\\(2\\)");
    private static final Pattern SEVERAL_MEMBERS = Pattern.compile("ISPN000094: Received new cluster view .*\\([2-9]\\)");

    private static SwitchyardEnvironment environment;
    private static KeycloakNode first;
    private static KeycloakNode second;
    private static String clientSecret;

    @BeforeAll
    static void start() {
        environment = SwitchyardEnvironment.startWithProxy();
        first = environment.blueNode();
        second = environment.startSecondBlueNode(Map.of("KC_SPI_EVENTS_LISTENER__SWITCHYARD__CAPTURE_REFRESH_INTERVAL", "60s"));
        Await.until(TIMEOUT, "both BLUE nodes form one cluster", () -> TWO_MEMBERS.matcher(second.logs()).find());
        environment.cloneBlueDatabase();
        // a short refresh interval on GREEN, so the proxy counts its node as not reporting after 10 seconds
        environment.startGreen(Map.of("KC_SPI_EVENTS_LISTENER__SWITCHYARD__CAPTURE_REFRESH_INTERVAL", "5s"));
        clientSecret = environment.secrets().clientSecret();
        awaitDelivered();
    }

    @AfterAll
    static void stop() {
        if (environment != null) {
            environment.close();
        }
    }

    // R-CAP-1: a capture record stored through one node reaches the other node by the cluster notification, long before its refresh;
    // the proxy keeps sending its desired state, so the change goes through the proxy
    @Test
    void captureStateReachesEveryNodeOfTheCluster() throws IOException {
        try {
            environment.proxy().capture("SLEEPING");
            JsonNode report = capture(second);
            assertTrue(report.get("refreshIntervalMillis").asLong() >= 60_000, "the notification, not the refresh, must carry the record");
            Await.until(Duration.ofSeconds(10), "the second BLUE node sleeps", () -> "SLEEPING".equals(capture(second).get("record").get("state").asText()));
            assertFalse(capture(second).get("stored").asBoolean(), "sleeping removes the record (R-CAP-1)");
        } finally {
            environment.proxy().capture("RECORDING");
            Await.until(Duration.ofSeconds(10), "the second BLUE node records again", () -> "RECORDING".equals(capture(second).get("record").get("state").asText()));
        }
    }

    // R-CAP-12 … R-CAP-14: each BLUE node reports the same view with both members, and its cache cluster as the one on its database
    @Test
    void eachNodeReportsTheSameView() {
        Await.until(Duration.ofSeconds(30), "both BLUE nodes report one view with both members", () -> {
            JsonNode nodes = environment.proxy().status().path("targets").path("BLUE").path("nodes");
            return nodes.size() == 2 && nodes.get(0).path("view").equals(nodes.get(1).path("view"))
                    && nodes.get(0).path("view").path("members").size() == 2;
        });
        JsonNode nodes = environment.proxy().status().path("targets").path("BLUE").path("nodes");
        List<String> names = List.of(nodes.get(0).get("name").asText(), nodes.get(1).get("name").asText());
        for (JsonNode node : nodes) {
            assertFalse(node.get("silent").asBoolean());
            assertEquals("RECORDING", node.get("captureState").asText());
            assertEquals(names, new ObjectMapper().convertValue(node.path("view").path("members"), List.class));
            assertEquals(nodes.get(0).get("cacheCluster"), node.get("cacheCluster"));
            JsonNode shared = node.get("sharedDatabase");
            assertEquals(1, shared.size(), shared.toString());
            assertEquals(node.get("cacheCluster"), shared.get(0).get("name"));
            assertEquals(node.path("view").path("members"), shared.get(0).get("members"));
        }
        assertEquals(1, environment.proxy().status().path("targets").path("GREEN").path("nodes").size());
    }

    // R-CAP-11, R-CAP-16 (scenario step 2): the status counts every node of each cluster as recording; a GREEN node that stops
    // reporting counts as not reporting after two refresh intervals and refuses a cutover
    @Test
    void aNodeThatStopsReportingRefusesTheCutover() {
        Await.until(Duration.ofSeconds(30), "every node of both clusters records", () -> {
            JsonNode targets = environment.proxy().status().path("targets");
            return allRecord(targets.path("BLUE"), 2) && allRecord(targets.path("GREEN"), 1);
        });
        KeycloakNode green = environment.greenNode();
        String greenName = environment.proxy().status().path("targets").path("GREEN").path("nodes").get(0).get("name").asText();
        try {
            green.pause();
            Await.until(Duration.ofSeconds(30), "the GREEN node counts as not reporting", () -> {
                JsonNode cacheClusters = environment.proxy().status().path("targets").path("GREEN").path("cacheClusters");
                return cacheClusters.size() == 1 && !cacheClusters.get(0).get("reporting").asBoolean()
                        && List.of(greenName).equals(new ObjectMapper().convertValue(cacheClusters.get(0).get("notReporting"), List.class));
            });
            IllegalStateException refused = assertThrows(IllegalStateException.class, () -> environment.proxy().cutover("GREEN"));
            assertTrue(refused.getMessage().contains("returned 409"), refused.getMessage());
            JsonNode switchStep = null;
            for (JsonNode step : environment.proxy().status().path("advice")) {
                if ("SWITCH".equals(step.get("code").asText())) {
                    switchStep = step;
                }
            }
            assertNotNull(switchStep);
            assertTrue(switchStep.get("blockedBy").toString().contains("{\"code\":\"NODE_NOT_RECORDING\",\"cluster\":\"GREEN\"}"),
                    switchStep.toString());
        } finally {
            green.unpause();
            Await.until(Duration.ofSeconds(60), "the GREEN node reports again", () -> allRecord(environment.proxy().status().path("targets").path("GREEN"), 1));
            awaitDelivered();
        }
        assertEquals("BLUE", environment.proxy().status().get("mode").asText());
    }

    private static boolean allRecord(JsonNode target, int nodes) {
        JsonNode cacheClusters = target.path("cacheClusters");
        return cacheClusters.size() == 1 && cacheClusters.get(0).get("members").asInt() == nodes
                && cacheClusters.get(0).get("recording").asInt() == nodes && cacheClusters.get(0).get("notReporting").isEmpty()
                && cacheClusters.get(0).get("otherState").isEmpty() && !cacheClusters.get(0).get("split").asBoolean();
    }

    private static JsonNode capture(KeycloakNode node) {
        try {
            return new ObjectMapper().readTree(SharedEnvironment.capture(node, "master", environment.secrets().switchyardSecret(), null).body());
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** One user or session that a run touched, and the actions of the run. */
    /** {@code firstNames}, when not empty, are the distinct values the racing writes set; both writes must then succeed (R-TST-12). */
    private record Run(String userId, Runnable onFirst, Runnable onSecond, List<String> firstNames) {

        Run(String userId, Runnable onFirst, Runnable onSecond) {
            this(userId, onFirst, onSecond, List.of());
        }
    }

    private interface Scenario {
        Run prepare();
    }

    @Test
    void concurrentChangesOnTwoNodesOfOneCluster() {
        int runs = Integer.getInteger("multinode.runs", 20);
        Map<String, Scenario> scenarios = new LinkedHashMap<>();
        scenarios.put("profile update on both nodes", this::profileOnBoth);
        scenarios.put("password change on one node, profile update on the other", this::passwordAndProfile);
        scenarios.put("refresh of one session on both nodes", this::refreshOnBoth);
        scenarios.put("logout on one node, refresh on the other", this::logoutAndRefresh);

        StringBuilder report = new StringBuilder();
        report.append("Multi-node test: BLUE on Keycloak ").append(E2eSettings.load().blueVersion())
                .append(", ").append(runs).append(" concurrent runs per scenario\n");
        List<String> failures = new ArrayList<>();
        for (Map.Entry<String, Scenario> scenario : scenarios.entrySet()) {
            Result result = run(scenario.getKey(), scenario.getValue(), runs);
            report.append(result.report());
            if (result.differing() > 0 || result.failed() > 0 || result.failedWrites() > 0 || result.otherValues() > 0) {
                failures.add(scenario.getKey() + ": " + result.differing() + " runs with differences, " + result.failed() + " failed batches, "
                        + result.failedWrites() + " failed writes, " + result.otherValues() + " runs with a value no write set");
            }
        }
        System.out.println(report);
        write(report.toString());
        assertEquals(List.of(), failures, report.toString());
        assertEquals("BLUE", environment.proxy().status().get("mode").asText());
        assertFalse(SEVERAL_MEMBERS.matcher(environment.greenNode().logs()).find(), "GREEN joined BLUE's Infinispan cluster");
    }

    private record Result(int differing, long failed, int failedWrites, int otherValues, String report) {
    }

    private Result run(String name, Scenario scenario, int runs) {
        long failedBefore = failed();
        List<Run> done = new ArrayList<>();
        Map<String, Integer> outcomes = new TreeMap<>();
        int failedWrites = 0;
        try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int i = 0; i < runs; i++) {
                Run run = scenario.prepare();
                done.add(run);
                CountDownLatch latch = new CountDownLatch(1);
                Future<String> a = executor.submit(() -> outcome(latch, run.onFirst()));
                Future<String> b = executor.submit(() -> outcome(latch, run.onSecond()));
                latch.countDown();
                String outcome = "first " + a.get() + ", second " + b.get();
                outcomes.merge(outcome, 1, Integer::sum);
                if (!run.firstNames().isEmpty() && !outcome.equals("first ok, second ok")) {
                    failedWrites++;
                }
            }
        } catch (Exception e) {
            throw new IllegalStateException(name, e);
        }
        awaitDelivered();

        Map<String, Integer> differences = new TreeMap<>();
        int differing = 0;
        int otherValues = 0;
        List<String> examples = new ArrayList<>();
        for (Run run : done) {
            String userId = run.userId();
            // BLUE's database holds the write that committed last; GREEN must end with the same, so the order of the batches matches the commits
            if (!run.firstNames().isEmpty() && !run.firstNames().contains(first.admin().get(REALM_PATH + "/users/" + userId).path("firstName").asText())) {
                otherValues++;
            }
            Map<String, String> blue = state(first, userId);
            Map<String, String> green = state(environment.greenNode(), userId);
            boolean differs = false;
            for (String key : blue.keySet()) {
                if (!blue.get(key).equals(green.get(key))) {
                    differences.merge(key, 1, Integer::sum);
                    differs = true;
                    if (examples.size() < 3) {
                        examples.add(key + ": BLUE " + blue.get(key) + " / GREEN " + green.get(key));
                    }
                }
            }
            if (differs) {
                differing++;
            }
        }
        long failed = failed() - failedBefore;
        StringBuilder out = new StringBuilder("\n").append(name).append('\n');
        out.append("  runs: ").append(runs).append(", runs with differences: ").append(differing)
                .append(", failed batches: ").append(failed).append(", failed writes: ").append(failedWrites)
                .append(", runs with a value no write set: ").append(otherValues).append('\n');
        out.append("  differences by kind: ").append(differences.isEmpty() ? "none" : differences).append('\n');
        out.append("  outcomes: ").append(outcomes).append('\n');
        examples.forEach(example -> out.append("  example: ").append(example).append('\n'));
        return new Result(differing, failed, failedWrites, otherValues, out.toString());
    }

    private static String outcome(CountDownLatch latch, Runnable action) throws InterruptedException {
        latch.await();
        try {
            action.run();
            return "ok";
        } catch (RuntimeException e) {
            String message = String.valueOf(e.getMessage());
            return "error " + message.substring(0, Math.min(40, message.length()));
        }
    }

    private Run profileOnBoth() {
        String userId = createUser().id();
        String path = REALM_PATH + "/users/" + userId;
        ObjectNode onFirst = user(first, path);
        ObjectNode onSecond = user(second, path);
        String firstName = "First-" + UUID.randomUUID();
        String secondName = "Second-" + UUID.randomUUID();
        onFirst.put("firstName", firstName);
        onSecond.put("firstName", secondName);
        return new Run(userId, () -> first.admin().put(path, onFirst), () -> second.admin().put(path, onSecond), List.of(firstName, secondName));
    }

    private Run passwordAndProfile() {
        String userId = createUser().id();
        String path = REALM_PATH + "/users/" + userId;
        ObjectNode onSecond = user(second, path);
        String secondName = "Second-" + UUID.randomUUID();
        onSecond.put("firstName", secondName);
        Map<String, Object> password = Map.of("type", "password", "value", "pw-" + UUID.randomUUID(), "temporary", false);
        return new Run(userId, () -> first.admin().put(path + "/reset-password", password), () -> second.admin().put(path, onSecond), List.of(secondName));
    }

    private Run refreshOnBoth() {
        SharedEnvironment.TestUser user = createUser();
        String refreshToken = login(user).get("refresh_token").asText();
        return new Run(user.id(), () -> browser(first).refresh(refreshToken, clientSecret), () -> browser(second).refresh(refreshToken, clientSecret));
    }

    private Run logoutAndRefresh() {
        SharedEnvironment.TestUser user = createUser();
        String refreshToken = login(user).get("refresh_token").asText();
        return new Run(user.id(), () -> browser(first).logout(refreshToken, clientSecret), () -> browser(second).refresh(refreshToken, clientSecret));
    }

    private static SharedEnvironment.TestUser createUser() {
        return SharedEnvironment.createUser(first);
    }

    private static JsonNode login(SharedEnvironment.TestUser user) {
        return browser(first).login(user.username(), user.password(), clientSecret);
    }

    private static Browser browser(KeycloakNode node) {
        return new Browser(environment.publicUrl(), node.baseUrl());
    }

    private static ObjectNode user(KeycloakNode node, String path) {
        ObjectNode user = (ObjectNode) node.admin().get(path);
        user.remove("access");
        return user;
    }

    /**
     * The state of a user that both clusters must agree on: the representation, the credentials, the online sessions with
     * their clients, and separately the sessions' start and last access times.
     */
    private static Map<String, String> state(KeycloakNode node, String userId) {
        AdminClient admin = node.admin();
        String path = REALM_PATH + "/users/" + userId;
        Map<String, String> state = new TreeMap<>();
        JsonNode user = admin.get(path);
        if (user != null) {
            ((ObjectNode) user).remove("access");
        }
        state.put("user", String.valueOf(user));
        state.put("credentials", String.valueOf(admin.get(path + "/credentials")));
        List<String> sessions = new ArrayList<>();
        List<String> times = new ArrayList<>();
        JsonNode list = admin.get(path + "/sessions");
        if (list != null) {
            list.forEach(session -> {
                sessions.add(session.get("id").asText() + " " + session.path("clients"));
                times.add(session.get("id").asText() + " start " + session.get("start").asLong() + " lastAccess " + session.get("lastAccess").asLong());
            });
        }
        state.put("sessions", sessions.stream().sorted().toList().toString());
        state.put("session times", times.stream().sorted().toList().toString());
        return state;
    }

    private static long failed() {
        return environment.proxy().status().get("targets").get("GREEN").get("failed").asLong();
    }

    private static void awaitDelivered() {
        SharedEnvironment.awaitDelivered(environment);
    }

    private static void write(String report) {
        try {
            Path file = Path.of("target", "multi-node", "report.txt");
            Files.createDirectories(file.getParent());
            Files.writeString(file, report);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
