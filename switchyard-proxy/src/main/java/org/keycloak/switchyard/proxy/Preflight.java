// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.EnumMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.ext.web.client.WebClient;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;
import org.keycloak.switchyard.common.CaptureRoute;
import org.keycloak.switchyard.common.CaptureState;
import org.keycloak.switchyard.common.ClusterName;
import org.keycloak.switchyard.common.DatabaseFacts;
import org.keycloak.switchyard.common.NodeReport;
import org.keycloak.switchyard.proxy.common.CacheClusterSummary;
import org.keycloak.switchyard.proxy.common.ClusterVersions;
import org.keycloak.switchyard.proxy.common.ReadinessMonitor;
import org.keycloak.switchyard.proxy.common.StatusCode;
import org.keycloak.switchyard.proxy.common.SwitchyardConfig;
import org.keycloak.switchyard.proxy.freeze.OperatorRules;
import org.keycloak.switchyard.proxy.freeze.WriteRules;
import org.keycloak.switchyard.proxy.freeze.WriteStats;
import org.keycloak.switchyard.proxy.ingestion.CaptureMonitor;
import org.keycloak.switchyard.proxy.ingestion.NodeReports;
import org.keycloak.switchyard.proxy.queue.SpillDirectory;
import org.keycloak.switchyard.proxy.state.StateStore;

/**
 * The preflight check (R-PRE-1 … R-PRE-9, D-172, DV-2): what the nodes' reports and the clusters' preflight endpoints say about how the deployment fits Switchyard.
 * Each check has a code, a status and, unless it is {@code OK}, the next step.
 * Only {@link StatusCode#VERSION_MISMATCH}, {@link StatusCode#CLOCK_DIFFERS} and {@link StatusCode#NODE_NOT_RECORDING} are {@code ERROR}; every other check warns or, like {@link StatusCode#OUTBOX}, only informs, and blocks nothing.
 * The next step names the cluster at most, so the status page can show it; the detail names nodes, realms, workflows and versions, and only the status JSON shows it.
 */
@ApplicationScoped
public class Preflight {

    private static final Logger LOG = Logger.getLogger(Preflight.class);
    private static final String PATH = "/realms/master/switchyard/preflight";
    private static final String SUPPORTED_VERSIONS = "/META-INF/switchyard/supported-versions.json";
    private static final Duration FACTS_TIMEOUT = Duration.ofSeconds(10);

    /** The clock tolerance of R-PRE-17: a node's clock may differ by this much, plus half the time its report took. */
    static final long CLOCK_TOLERANCE_MILLIS = 2_000;
    /** A second clock reading confirms an offset only when the reports arrived this far apart (D-307). */
    static final long CLOCK_CONFIRMATION_MILLIS = 5_000;

    /** The provider IDs that Keycloak ships for the SPIs the extension wraps, and the extension's own; any other ID is a custom provider. */
    private static final Set<String> KNOWN_PROVIDERS = Set.of("jpa", "infinispan", "remote", "switchyard");
    /** Reported for the custom endpoints (R-PRE-13), not wrapped, so the check of custom providers leaves them out. */
    static final Set<String> RESOURCE_SPIS = Set.of("realm-restapi-extension", "admin-realm-restapi-extension");
    private static final String REALM_RESOURCE_SPI = "realm-restapi-extension";
    private static final String ADMIN_RESOURCE_SPI = "admin-realm-restapi-extension";
    /** The resource providers that Keycloak ships (investigation 1, D-201) and Switchyard's own. */
    private static final Set<String> SHIPPED_REALM_RESOURCES = Set.of("device", "scim", "authzen", "ssf", "switchyard");
    private static final Set<String> SHIPPED_ADMIN_RESOURCES = Set.of("clear-crl-cache", "clear-keys-cache", "clear-realm-cache", "clear-user-cache",
            "ldap-server-capabilities", "testLDAPConnection", "ui-ext", "user-storage", "ssf", "switchyard");
    private static final int MAX_KEYS_SHOWN = 20;
    private static final Pattern MINOR = Pattern.compile("^(\\d+)\\.(\\d+)(?:[.\\-+].*)?$");

    public enum Status { OK, WARN, ERROR }

    /**
     * One check: {@code cluster} is null when it concerns both or none, {@code detail} and {@code next} are null for an {@code OK} check except that
     * the direct-route clock summary includes its measured difference in {@code detail}.
     * {@code realm} is the realm of a {@code WORKFLOW_ACROSS_SWITCH} check and absent otherwise; the status page counts realms with it and never shows it (R-STA-20).
     */
    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record Check(StatusCode code, Status status, ClusterName cluster, String detail, String next, @JsonInclude(JsonInclude.Include.NON_NULL) String realm) {

        public Check(StatusCode code, Status status, ClusterName cluster, String detail, String next) {
            this(code, status, cluster, detail, next, null);
        }
    }

    /** The checks of one run, and when it ran. */
    public record Result(Instant at, List<Check> checks) {
        /** The failed checks with the code, in the order they were found. */
        List<Check> errors(StatusCode code) {
            return checks.stream().filter(c -> c.status() == Status.ERROR && c.code() == code).toList();
        }
    }

    /** What the proxy knows of one cluster; {@code database} is null while the cluster's preflight endpoint was not read. */
    record ClusterFacts(boolean ready, String notReadyProblem, String switchyardVersion, String keycloakVersion, List<NodeReports.Entry> nodes,
            List<CacheClusterSummary> cacheClusters, DatabaseFacts database) {
    }

    /** {@code unknownWrites} are the keys of the writes that no rule matched, with their counts, and {@code operatorRules} the operator's rules (R-PRE-12, R-PRE-13). */
    record Inputs(String proxyVersion, CaptureState desired, Duration forwardTimeout, Collection<String> testedMinors, Instant now,
            Map<ClusterName, ClusterFacts> clusters, Map<String, Long> unknownWrites, List<WriteRules.Rule> operatorRules, SpillDirectory.Space spill, CaptureRoute route) {

        Inputs(String proxyVersion, CaptureState desired, Duration forwardTimeout, Collection<String> testedMinors, Instant now,
                Map<ClusterName, ClusterFacts> clusters, Map<String, Long> unknownWrites, List<WriteRules.Rule> operatorRules, SpillDirectory.Space spill) {
            this(proxyVersion, desired, forwardTimeout, testedMinors, now, clusters, unknownWrites, operatorRules, spill, CaptureRoute.PROXY);
        }

        Inputs(String proxyVersion, CaptureState desired, Duration forwardTimeout, Collection<String> testedMinors, Instant now,
                Map<ClusterName, ClusterFacts> clusters, Map<String, Long> unknownWrites, List<WriteRules.Rule> operatorRules) {
            this(proxyVersion, desired, forwardTimeout, testedMinors, now, clusters, unknownWrites, operatorRules, null);
        }

        Inputs(String proxyVersion, CaptureState desired, Duration forwardTimeout, Collection<String> testedMinors, Instant now,
                Map<ClusterName, ClusterFacts> clusters) {
            this(proxyVersion, desired, forwardTimeout, testedMinors, now, clusters, Map.of(), List.of());
        }
    }

    @Inject
    SwitchyardConfig config;

    @Inject
    NodeReports nodeReports;

    @Inject
    ClusterVersions versions;

    @Inject
    ReadinessMonitor readiness;

    @Inject
    CaptureMonitor captures;

    @Inject
    StateStore states;

    @Inject
    WriteStats writeStats;

    @Inject
    OperatorRules operatorRules;

    @Inject
    SpillDirectory spillDirectory;

    @Inject
    Vertx vertx;

    @Inject
    ObjectMapper mapper;

    @ConfigProperty(name = "quarkus.application.version")
    String proxyVersion;

    private volatile Result last;
    private volatile List<String> testedMinors;
    private WebClient client;

    @PostConstruct
    void start() {
        client = WebClient.create(vertx);
        testedMinors = readTestedMinors(mapper);
    }

    @PreDestroy
    void close() {
        client.close();
    }

    void remember(Result result) {
        last = result;
    }

    /** The result of the latest run since the proxy started, or null. */
    public Result last() {
        return last;
    }

    /** Runs the checks against both clusters, reading each ready cluster's preflight endpoint once; blocks until both have answered or timed out. */
    Result run() {
        var facts = new EnumMap<ClusterName, DatabaseFacts>(ClusterName.class);
        var reads = new EnumMap<ClusterName, Future<DatabaseFacts>>(ClusterName.class);
        for (ClusterName cluster : ClusterName.values()) {
            if (readiness.isReady(cluster)) {
                reads.put(cluster, read(cluster));
            }
        }
        reads.forEach((cluster, read) -> {
            try {
                facts.put(cluster, read.toCompletionStage().toCompletableFuture().get(FACTS_TIMEOUT.toMillis() + 1000, TimeUnit.MILLISECONDS));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } catch (ExecutionException | TimeoutException e) {
                LOG.debugf("Cannot read the preflight facts of %s: %s", cluster, e.getCause() == null ? e.toString() : e.getCause().toString());
            }
        });
        var clusters = new EnumMap<ClusterName, ClusterFacts>(ClusterName.class);
        for (ClusterName cluster : ClusterName.values()) {
            clusters.put(cluster, clusterFacts(cluster, facts.get(cluster)));
        }
        var current = states.current();
        Instant now = Instant.now();
        var result = new Result(now, evaluate(new Inputs(proxyVersion, current.capture(), config.forwardTimeout(), testedMinors, now, clusters,
                writeStats.unknown(), operatorRules.rules().map(WriteRules::rules).orElse(List.of()), spillDirectory.space(),
                current.route())));
        remember(result);
        LOG.infof("Preflight check: %d errors, %d warnings", count(result, Status.ERROR), count(result, Status.WARN));
        return result;
    }

    /** The version mismatches and the clock differences of both clusters from what the proxy already knows, without reading the preflight endpoints. */
    List<Check> blockingChecks() {
        var clusters = new EnumMap<ClusterName, ClusterFacts>(ClusterName.class);
        for (ClusterName cluster : ClusterName.values()) {
            clusters.put(cluster, clusterFacts(cluster, null));
        }
        var current = states.current();
        var in = new Inputs(proxyVersion, current.capture(), config.forwardTimeout(), testedMinors, Instant.now(), clusters, Map.of(), List.of(), null, current.route());
        return Stream.concat(versionChecks(in).stream(), clocks(in).stream()).filter(c -> c.status() == Status.ERROR).toList();
    }

    private static long count(Result result, Status status) {
        return result.checks().stream().filter(c -> c.status() == status).count();
    }

    private ClusterFacts clusterFacts(ClusterName cluster, DatabaseFacts database) {
        var problem = captures.observed(cluster).problem();
        var live = nodeReports.reports(cluster).stream().filter(e -> !e.silent()).toList();
        return new ClusterFacts(readiness.isReady(cluster), problem, versions.switchyard(cluster), versions.keycloak(cluster), live,
                nodeReports.summary(cluster), database);
    }

    private Future<DatabaseFacts> read(ClusterName cluster) {
        String url = config.clusters().of(cluster).url().toString().replaceAll("/+$", "") + PATH;
        return client.getAbs(url).putHeader("Authorization", "Bearer " + config.secret()).timeout(FACTS_TIMEOUT.toMillis()).send()
                .map(response -> {
                    if (response.statusCode() != 200) {
                        throw new IllegalStateException("HTTP " + response.statusCode());
                    }
                    try {
                        return mapper.readValue(response.bodyAsBuffer().getBytes(), DatabaseFacts.class);
                    } catch (IOException e) {
                        throw new IllegalStateException("unreadable facts: " + e);
                    }
                });
    }

    /** The minor releases that Switchyard's tests cover, from the supported-versions file that the build copies into the proxy (R-PRE-4). */
    static List<String> readTestedMinors(ObjectMapper mapper) {
        try (InputStream in = Preflight.class.getResourceAsStream(SUPPORTED_VERSIONS)) {
            if (in == null) {
                throw new IllegalStateException("The tested Keycloak versions are missing from the proxy's JAR");
            }
            JsonNode supported = mapper.readTree(in).path("supported");
            var minors = new ArrayList<String>();
            supported.forEach(node -> minors.add(node.asText()));
            return List.copyOf(minors);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** The {@code major.minor} of a Keycloak version, or null if it has none. */
    static String minorOf(String version) {
        if (version == null) {
            return null;
        }
        Matcher match = MINOR.matcher(version.trim());
        return match.matches() ? match.group(1) + "." + match.group(2) : null;
    }

    /** All checks, in the order of the specification; a check that finds nothing reports one {@code OK} entry. */
    static List<Check> evaluate(Inputs in) {
        var checks = new ArrayList<Check>();
        checks.addAll(versionChecks(in));
        checks.addAll(nodesRecording(in));
        checks.addAll(clusterReady(in));
        checks.addAll(keyIds(in));
        checks.addAll(sharedMembers(in));
        checks.addAll(clocks(in));
        checks.addAll(testedVersions(in));
        checks.addAll(dispatchTimeouts(in));
        checks.addAll(providers(in));
        checks.addAll(customEndpoints(in));
        checks.addAll(unknownWrites(in));
        checks.addAll(bypassedWrappers(in));
        checks.addAll(databases(in));
        checks.addAll(userManagedAccess(in));
        checks.addAll(workflows(in));
        checks.addAll(ssfPollStreams(in));
        checks.addAll(unreadable(in));
        checks.addAll(spillSpace(in));
        checks.addAll(outbox(in));
        return List.copyOf(checks);
    }

    private static List<Check> outcome(StatusCode code, List<Check> problems) {
        return problems.isEmpty() ? List.of(new Check(code, Status.OK, null, null, null)) : problems;
    }

    private static Check problem(StatusCode code, Status status, ClusterName cluster, String detail, String next) {
        return new Check(code, status, cluster, detail, next);
    }

    private static String names(Collection<String> values) {
        return String.join(", ", new TreeSet<>(values));
    }

    private static List<ClusterName> clusters() {
        return List.of(ClusterName.values());
    }

    private static List<Check> versionChecks(Inputs in) {
        var problems = new ArrayList<Check>();
        for (ClusterName cluster : clusters()) {
            ClusterFacts facts = in.clusters().get(cluster);
            var details = new ArrayList<String>();
            for (NodeReports.Entry entry : facts.nodes()) {
                NodeReport.Facts nodeFacts = entry.report().facts();
                if (nodeFacts != null && nodeFacts.switchyardVersion() != null && !nodeFacts.switchyardVersion().equals(in.proxyVersion())) {
                    details.add("node " + entry.report().nodeName() + " of " + cluster + " runs Switchyard " + nodeFacts.switchyardVersion()
                            + ", the proxy " + in.proxyVersion());
                }
            }
            // an extension without per-node reports shows only in the versions of its answers
            if (details.isEmpty() && facts.ready() && facts.switchyardVersion() != null && !facts.switchyardVersion().equals(in.proxyVersion())) {
                details.add("the extension of " + cluster + " runs Switchyard " + facts.switchyardVersion() + ", the proxy " + in.proxyVersion());
            }
            if (!details.isEmpty()) {
                problems.add(problem(StatusCode.VERSION_MISMATCH, Status.ERROR, cluster, String.join("; ", details),
                        "run the Switchyard release of the proxy on every node of " + cluster
                                + ": install the extension of the proxy's release, or the proxy of the extension's release, then run the preflight check again"));
            }
        }
        return outcome(StatusCode.VERSION_MISMATCH, problems);
    }

    /** The condition of the cutover's refusal (R-CAP-11); it applies once Switchyard records, since sleeping nodes do not record. */
    private static List<Check> nodesRecording(Inputs in) {
        var problems = new ArrayList<Check>();
        if (in.desired() == CaptureState.RECORDING) {
            for (ClusterName cluster : clusters()) {
                var summaries = in.clusters().get(cluster).cacheClusters();
                if (summaries.stream().anyMatch(CacheClusterSummary::hasNodesNotRecording)) {
                    var nodes = summaries.stream().flatMap(s -> s.nodesNotRecording().stream()).collect(Collectors.toSet());
                    problems.add(problem(StatusCode.NODE_NOT_RECORDING, Status.ERROR, cluster, "nodes that do not record or do not report: " + names(nodes),
                            "wake Switchyard on " + cluster + ", start or fix those nodes and wait until they report RECORDING, then run the preflight check again"));
                }
            }
        }
        return outcome(StatusCode.NODE_NOT_RECORDING, problems);
    }

    private static List<Check> clusterReady(Inputs in) {
        var problems = new ArrayList<Check>();
        for (ClusterName cluster : clusters()) {
            ClusterFacts facts = in.clusters().get(cluster);
            if (!facts.ready()) {
                problems.add(problem(StatusCode.CLUSTER_NOT_READY, Status.WARN, cluster,
                        cluster + " is not ready" + (facts.notReadyProblem() == null ? "" : ": " + facts.notReadyProblem()),
                        "start " + cluster + " and wait until it answers on its capture endpoint, then run the preflight check again"));
            }
        }
        return outcome(StatusCode.CLUSTER_NOT_READY, problems);
    }

    private static List<Check> keyIds(Inputs in) {
        var byKey = new TreeMap<String, Set<String>>();
        for (ClusterName cluster : clusters()) {
            for (NodeReports.Entry entry : in.clusters().get(cluster).nodes()) {
                NodeReport.Facts facts = entry.report().facts();
                if (facts != null && facts.keyId() != null) {
                    byKey.computeIfAbsent(facts.keyId(), k -> new TreeSet<>()).add(cluster + "/" + entry.report().nodeName());
                }
            }
        }
        if (byKey.size() < 2) {
            return outcome(StatusCode.KEY_ID_DIFFERS, List.of());
        }
        var parts = new ArrayList<String>();
        byKey.forEach((key, nodes) -> parts.add("key " + key + ": " + String.join(", ", nodes)));
        return List.of(problem(StatusCode.KEY_ID_DIFFERS, Status.WARN, null, "the nodes use different encryption keys, " + String.join("; ", parts),
                "give every node of both clusters the same encryption key, see the encryption key in the operations guide, then run the preflight check again"));
    }

    private static List<Check> sharedMembers(Inputs in) {
        var members = new EnumMap<ClusterName, Set<String>>(ClusterName.class);
        for (ClusterName cluster : clusters()) {
            var set = new TreeSet<String>();
            for (NodeReports.Entry entry : in.clusters().get(cluster).nodes()) {
                set.add(entry.report().nodeName());
                if (entry.report().view() != null) {
                    set.addAll(entry.report().view().members());
                }
            }
            members.put(cluster, set);
        }
        var shared = new TreeSet<>(members.get(ClusterName.BLUE));
        shared.retainAll(members.get(ClusterName.GREEN));
        if (shared.isEmpty()) {
            return outcome(StatusCode.CLUSTERS_SHARE_MEMBER, List.of());
        }
        return List.of(problem(StatusCode.CLUSTERS_SHARE_MEMBER, Status.WARN, null, "BLUE and GREEN report the same members: " + names(shared),
                "give the nodes of BLUE and GREEN different names and separate their cache clusters, so the clusters do not form one, then run the preflight check again"));
    }

    private static List<Check> clocks(Inputs in) {
        var problems = new ArrayList<Check>();
        for (ClusterName cluster : clusters()) {
            var off = new ArrayList<String>();
            var confirmed = new ArrayList<String>();
            for (NodeReports.Entry entry : in.clusters().get(cluster).nodes()) {
                long skew = clockSkew(entry.report().sentAt(), entry.receivedAt());
                if (clockOff(skew, entry.tookMillis())) {
                    String node = entry.report().nodeName() + " (" + Math.round(skew / 1000.0) + " s)";
                    off.add(node);
                    NodeReports.ClockReading previous = entry.previousReport();
                    if (previous != null
                            && Duration.between(previous.receivedAt(), entry.receivedAt()).toMillis() >= CLOCK_CONFIRMATION_MILLIS
                            && clockOff(clockSkew(previous.sentAt(), previous.receivedAt()), previous.tookMillis())) {
                        confirmed.add(node);
                    }
                }
            }
            if (!off.isEmpty()) {
                boolean isError = !confirmed.isEmpty();
                problems.add(problem(StatusCode.CLOCK_DIFFERS, isError ? Status.ERROR : Status.WARN, cluster,
                        "the clocks of these nodes differ from the proxy's: " + String.join(", ", off)
                                + (isError ? "" : "; a second report received at least 5 seconds later is needed to confirm the difference"),
                        isError ? "synchronize the clocks of the nodes of " + cluster + " and of the proxy, for example with NTP, then run the preflight check again"
                                : "wait at least 5 seconds for another node report, then run the preflight check again"));
            }
        }
        if (in.route() == CaptureRoute.DIRECT) {
            return directClockDifference(in, problems);
        }
        return outcome(StatusCode.CLOCK_DIFFERS, problems);
    }

    /** R-PRE-18: on the direct route, the largest difference between the clocks of the nodes of both clusters must stay within half of the smallest apply window reported. */
    private static List<Check> directClockDifference(Inputs in, List<Check> problems) {
        long min = Long.MAX_VALUE;
        long max = Long.MIN_VALUE;
        long window = Long.MAX_VALUE;
        int nodes = 0;
        var missingWindows = new ArrayList<String>();
        for (ClusterName cluster : clusters()) {
            for (NodeReports.Entry entry : in.clusters().get(cluster).nodes()) {
                long offset = clockSkew(entry.report().sentAt(), entry.receivedAt()) - entry.tookMillis() / 2;
                min = Math.min(min, offset);
                max = Math.max(max, offset);
                nodes++;
                var facts = entry.report().facts();
                if (facts != null && facts.directApplyWindowMillis() > 0) {
                    window = Math.min(window, facts.directApplyWindowMillis());
                } else {
                    missingWindows.add(entry.report().nodeName());
                }
            }
        }
        if (nodes < 2) {
            return outcome(StatusCode.CLOCK_DIFFERS, problems);
        }
        long difference = max - min;
        var result = new ArrayList<>(problems);
        if (!missingWindows.isEmpty()) {
            result.add(problem(StatusCode.CLOCK_DIFFERS, Status.ERROR, null,
                    "the clocks of the nodes of BLUE and GREEN differ by up to " + difference + " ms; these nodes do not report a positive direct apply window: "
                            + String.join(", ", missingWindows),
                    "update the Switchyard extension so every live node reports its direct apply window, or choose the proxy route, then run the preflight check again"));
        } else if (difference > window / 2) {
            result.add(problem(StatusCode.CLOCK_DIFFERS, Status.ERROR, null,
                    "the clocks of the nodes of BLUE and GREEN differ by up to " + difference + " ms, more than half of the direct apply window of " + window + " ms",
                    "synchronize the clocks of the nodes of both clusters, for example with NTP, or choose the proxy route, then run the preflight check again"));
        } else {
            result.add(new Check(StatusCode.CLOCK_DIFFERS, Status.OK, null, "the clocks of the nodes of BLUE and GREEN differ by up to " + difference + " ms", null));
        }
        return result;
    }

    private static long clockSkew(long sentAt, Instant receivedAt) {
        return receivedAt.toEpochMilli() - sentAt;
    }

    private static boolean clockOff(long skew, long tookMillis) {
        return Math.abs(skew) > CLOCK_TOLERANCE_MILLIS + tookMillis / 2;
    }

    private static List<Check> testedVersions(Inputs in) {
        var problems = new ArrayList<Check>();
        for (ClusterName cluster : clusters()) {
            ClusterFacts facts = in.clusters().get(cluster);
            var reported = new TreeSet<String>();
            for (NodeReports.Entry entry : facts.nodes()) {
                if (entry.report().facts() != null && entry.report().facts().keycloakVersion() != null) {
                    reported.add(entry.report().facts().keycloakVersion());
                }
            }
            if (reported.isEmpty() && facts.keycloakVersion() != null) {
                reported.add(facts.keycloakVersion());
            }
            for (String version : reported) {
                String minor = minorOf(version);
                if (minor == null || !in.testedMinors().contains(minor)) {
                    problems.add(problem(StatusCode.UNTESTED_VERSION, Status.WARN, cluster, cluster + " runs Keycloak " + version
                            + ", a minor release that no Switchyard test covers; the tested minor releases are " + String.join(", ", in.testedMinors()),
                            "test the upgrade with " + cluster + " on a copy first, or run a tested minor release; Switchyard captures on any version as on a tested one"));
                }
            }
        }
        return outcome(StatusCode.UNTESTED_VERSION, problems);
    }

    /**
     * R-PRE-18: whether each cluster writes outbox entries (Keycloak 26.7 and later) or only logs a change it cannot send.
     * Informational: the entry is {@code OK} with a detail and no next step, so the status page leaves it out; a cluster without a known version has none.
     */
    private static List<Check> outbox(Inputs in) {
        var checks = new ArrayList<Check>();
        for (ClusterName cluster : clusters()) {
            ClusterFacts facts = in.clusters().get(cluster);
            String version = facts.keycloakVersion();
            for (NodeReports.Entry entry : facts.nodes()) {
                if (version == null && entry.report().facts() != null) {
                    version = entry.report().facts().keycloakVersion();
                }
            }
            String minor = minorOf(version);
            if (minor == null) {
                continue;
            }
            String detail = hasOutbox(minor)
                    ? cluster + " runs Keycloak " + version + ": a change that a node cannot send waits in Keycloak's outbox table"
                    : cluster + " runs Keycloak " + version + ", which has no outbox table: a change that a node cannot send is only logged with its resync request";
            checks.add(new Check(StatusCode.OUTBOX, Status.OK, cluster, detail, null));
        }
        return checks.isEmpty() ? List.of(new Check(StatusCode.OUTBOX, Status.OK, null, null, null)) : checks;
    }

    static boolean hasOutbox(String minor) {
        String[] parts = minor.split("\\.");
        int major = Integer.parseInt(parts[0]);
        int minorNumber = Integer.parseInt(parts[1]);
        return major > 26 || major == 26 && minorNumber >= 7;
    }

    private static List<Check> dispatchTimeouts(Inputs in) {
        var problems = new ArrayList<Check>();
        for (ClusterName cluster : clusters()) {
            var tooShort = new ArrayList<String>();
            for (NodeReports.Entry entry : in.clusters().get(cluster).nodes()) {
                NodeReport.Facts facts = entry.report().facts();
                if (facts != null && facts.dispatchTimeoutMillis() <= in.forwardTimeout().toMillis()) {
                    tooShort.add(entry.report().nodeName() + " (" + facts.dispatchTimeoutMillis() + " ms)");
                }
            }
            if (!tooShort.isEmpty()) {
                problems.add(problem(StatusCode.DISPATCH_TIMEOUT_TOO_SHORT, Status.WARN, cluster, "the dispatch timeout of these nodes does not exceed the proxy's forward timeout of "
                        + in.forwardTimeout().toMillis() + " ms: " + String.join(", ", tooShort),
                        "raise --spi-events-listener--switchyard--dispatch-timeout on the nodes of " + cluster + " above switchyard.forward-timeout of the proxy, then run the preflight check again"));
            }
        }
        return outcome(StatusCode.DISPATCH_TIMEOUT_TOO_SHORT, problems);
    }

    private static List<Check> providers(Inputs in) {
        var problems = new ArrayList<Check>();
        for (ClusterName cluster : clusters()) {
            var custom = new TreeMap<String, Set<String>>();
            for (NodeReports.Entry entry : in.clusters().get(cluster).nodes()) {
                if (entry.report().facts() != null) {
                    entry.report().facts().providers().entrySet().stream().filter(e -> !RESOURCE_SPIS.contains(e.getKey()))
                            .forEach(e -> e.getValue().stream().filter(id -> !KNOWN_PROVIDERS.contains(id))
                            .forEach(id -> custom.computeIfAbsent(e.getKey(), k -> new TreeSet<>()).add(id)));
                }
            }
            if (!custom.isEmpty()) {
                var parts = new ArrayList<String>();
                custom.forEach((spi, ids) -> parts.add(spi + ": " + names(ids)));
                problems.add(problem(StatusCode.CUSTOM_PROVIDER, Status.WARN, cluster, "custom providers of the SPIs that the extension wraps, " + String.join("; ", parts),
                        "read the custom extensions section of the operations guide: a custom provider may write what Switchyard does not capture; on " + cluster + " check that each one is captured or does not matter"));
            }
        }
        return outcome(StatusCode.CUSTOM_PROVIDER, problems);
    }

    private static List<Check> bypassedWrappers(Inputs in) {
        var problems = new ArrayList<Check>();
        for (ClusterName cluster : clusters()) {
            var bypassed = new TreeSet<String>();
            for (NodeReports.Entry entry : in.clusters().get(cluster).nodes()) {
                if (entry.report().facts() != null) {
                    bypassed.addAll(entry.report().facts().bypassedWrappers());
                }
            }
            if (!bypassed.isEmpty()) {
                problems.add(problem(StatusCode.WRAPPER_BYPASSED, Status.WARN, cluster, "an option of Keycloak bypasses the extension's wrapper of: " + names(bypassed),
                        "on " + cluster + " select the provider of the extension for these SPIs, or accept that their changes are not captured, see the custom extensions section of the operations guide"));
            }
        }
        return outcome(StatusCode.WRAPPER_BYPASSED, problems);
    }

    private static List<Check> databases(Inputs in) {
        var problems = new ArrayList<Check>();
        for (ClusterName cluster : clusters()) {
            DatabaseFacts database = in.clusters().get(cluster).database();
            if (database != null && database.databaseVendor() != null && !database.databaseVendor().toLowerCase(Locale.ROOT).contains("postgres")) {
                problems.add(problem(StatusCode.DATABASE_NOT_TESTED, Status.WARN, cluster,
                        cluster + " runs on " + database.databaseVendor() + (database.databaseVersion() == null ? "" : " " + database.databaseVersion()),
                        "Switchyard's tests run on PostgreSQL only: try the upgrade with " + cluster + " on a copy of your database first"));
            }
        }
        return outcome(StatusCode.DATABASE_NOT_TESTED, problems);
    }

    private static List<Check> userManagedAccess(Inputs in) {
        var problems = new ArrayList<Check>();
        for (ClusterName cluster : clusters()) {
            DatabaseFacts database = in.clusters().get(cluster).database();
            if (database != null) {
                var realms = database.realms().stream().filter(DatabaseFacts.Realm::userManagedAccess).map(DatabaseFacts.Realm::name).toList();
                if (!realms.isEmpty()) {
                    problems.add(problem(StatusCode.USER_MANAGED_ACCESS, Status.WARN, cluster, "realms of " + cluster + " that allow user-managed access: " + names(realms),
                            "while Switchyard records, the proxy refuses the writes that change the resources users own, the permissions they share, the requests they receive and the user-managed policies, and permission requests made at the token endpoint during the window are lost; tell the users of these realms, see what Switchyard replicates in the operations guide"));
                }
            }
        }
        return outcome(StatusCode.USER_MANAGED_ACCESS, problems);
    }

    private static List<Check> workflows(Inputs in) {
        var problems = new ArrayList<Check>();
        for (ClusterName cluster : clusters()) {
            DatabaseFacts database = in.clusters().get(cluster).database();
            if (database == null) {
                continue;
            }
            for (DatabaseFacts.Realm realm : database.realms()) {
                for (DatabaseFacts.Workflow workflow : realm.workflows()) {
                    var reasons = new ArrayList<String>();
                    var types = new TreeSet<String>();
                    for (DatabaseFacts.Reason reason : workflow.reasons()) {
                        reasons.add(switch (reason.code()) {
                            case DELAYED_STEP -> {
                                if (reason.stepType() != null) {
                                    types.add(reason.stepType());
                                }
                                yield "step " + (reason.position() == null ? "" : reason.position() + " ") + (reason.stepType() == null ? "" : "of type " + reason.stepType() + " ")
                                        + "runs after " + reason.detail();
                            }
                            case SCHEDULE -> "its schedule.after is " + reason.detail() + ", so it activates on each cluster";
                            case SCHEDULED_STEPS -> "steps wait in the workflow state, including failed ones, which either cluster runs again";
                        });
                    }
                    String steps = types.isEmpty() ? "a step of this workflow" : "a step of type " + String.join(", ", types);
                    problems.add(new Check(StatusCode.WORKFLOW_ACROSS_SWITCH, Status.WARN, cluster,
                            "realm " + realm.name() + ", workflow " + workflow.name() + ": " + String.join("; ", reasons) + ", so a step may run twice or not at all across a switch",
                            "decide whether " + steps + " may run twice, or not at all, after a switch, and accept it or change the workflow before the window; "
                                    + "disabling the workflow does not help, since a disabled workflow still lacks its state on the other cluster after a switch, "
                                    + "see what users and operators may notice in the operations guide",
                            realm.name()));
                }
            }
        }
        return outcome(StatusCode.WORKFLOW_ACROSS_SWITCH, problems);
    }

    private static List<Check> ssfPollStreams(Inputs in) {
        var problems = new ArrayList<Check>();
        for (ClusterName cluster : clusters()) {
            DatabaseFacts database = in.clusters().get(cluster).database();
            if (database == null) {
                continue;
            }
            for (DatabaseFacts.Realm realm : database.realms()) {
                for (String client : realm.ssfPollClients()) {
                    problems.add(problem(StatusCode.SSF_POLL_STREAM, Status.WARN, cluster,
                            "realm " + realm.name() + " of " + cluster + " has an SSF stream that delivers by poll to the receiver " + client
                                    + ", so the security event tokens pending on the cluster that a switch drains from never reach it",
                            "tell the owner of the receiver about the switch; the owner decides whether the receiver needs to sync again after it"));
                }
            }
        }
        return outcome(StatusCode.SSF_POLL_STREAM, problems);
    }

    /** The spill directory's free space and its spill files against the maximum (R-PRE-16); the directory serves both clusters, so the check names none. */
    private static List<Check> spillSpace(Inputs in) {
        SpillDirectory.Space space = in.spill();
        String next = "give the spill directory a volume of at least switchyard.queue.max-size, or lower the option, then run the preflight check again";
        if (space != null && space.error() != null) {
            return List.of(problem(StatusCode.SPILL_SPACE_LOW, Status.WARN, null,
                    "the proxy cannot read the free space of the spill directory " + space.directory() + ": " + space.error(), next));
        }
        if (space != null && saturatedAdd(space.usable(), space.files()) < space.maxSize()) {
            return List.of(problem(StatusCode.SPILL_SPACE_LOW, Status.WARN, null,
                    "the spill directory " + space.directory() + " has " + space.usable() + " bytes of free space and its spill files take " + space.files()
                            + " bytes, below switchyard.queue.max-size of " + space.maxSize() + " bytes, so a full disk could fail writes of the spill",
                    next));
        }
        return List.of(new Check(StatusCode.SPILL_SPACE_LOW, Status.OK, null, null, null));
    }

    private static long saturatedAdd(long a, long b) {
        long sum = a + b;
        return sum < 0 ? Long.MAX_VALUE : sum;
    }

    private static List<Check> unknownWrites(Inputs in) {
        if (in.unknownWrites().isEmpty()) {
            return List.of(new Check(StatusCode.UNKNOWN_WRITES, Status.OK, null, null, null));
        }
        var keys = new TreeSet<>(in.unknownWrites().keySet());
        var shown = keys.stream().limit(MAX_KEYS_SHOWN).map(k -> k + " (" + in.unknownWrites().get(k) + ")").toList();
        String detail = "the proxy counted writes that no rule matches since it started: " + String.join("; ", shown)
                + (keys.size() > MAX_KEYS_SHOWN ? "; and " + (keys.size() - MAX_KEYS_SHOWN) + " more keys, see the status JSON" : "");
        return List.of(problem(StatusCode.UNKNOWN_WRITES, Status.WARN, null, detail,
                "Switchyard refuses these writes while it records: add a rule to the rules file that opens or freezes each key, and reload it, see the rules file in the operations guide"));
    }

    /** The providers of the two resource SPIs that Keycloak does not ship and no operator's rule names, per cluster (R-PRE-13). */
    private static List<Check> customEndpoints(Inputs in) {
        var problems = new ArrayList<Check>();
        for (ClusterName cluster : clusters()) {
            var custom = new TreeSet<String>();
            for (NodeReports.Entry entry : in.clusters().get(cluster).nodes()) {
                if (entry.report().facts() == null) {
                    continue;
                }
                var providers = entry.report().facts().providers();
                providers.getOrDefault(REALM_RESOURCE_SPI, List.of()).stream()
                        .filter(id -> !SHIPPED_REALM_RESOURCES.contains(id) && !named(in.operatorRules(), false, id)).forEach(id -> custom.add("/realms/{realm}/" + id));
                providers.getOrDefault(ADMIN_RESOURCE_SPI, List.of()).stream()
                        .filter(id -> !SHIPPED_ADMIN_RESOURCES.contains(id) && !named(in.operatorRules(), true, id)).forEach(id -> custom.add("/admin/realms/{realm}/" + id));
            }
            if (!custom.isEmpty()) {
                problems.add(problem(StatusCode.CUSTOM_ENDPOINT, Status.WARN, cluster, "custom resource providers of " + cluster + ": " + String.join(", ", custom),
                        "Switchyard refuses writes to these endpoints while it records: add a rule to the rules file that opens or freezes each provider's path, and reload it, "
                                + "see the rules file in the operations guide"));
            }
        }
        return outcome(StatusCode.CUSTOM_ENDPOINT, problems);
    }

    /** Whether a rule's pattern has the provider ID as its provider segment: after {@code realms/{realm}}, or after {@code admin/realms/{realm}}. */
    private static boolean named(List<WriteRules.Rule> rules, boolean admin, String id) {
        int at = admin ? 3 : 2;
        for (WriteRules.Rule rule : rules) {
            var pattern = rule.pattern();
            if (pattern.size() > at && pattern.get(at).equals(id) && pattern.get(admin ? 1 : 0).equals("realms") && (!admin || pattern.get(0).equals("admin"))) {
                return true;
            }
        }
        return false;
    }

    private static List<Check> unreadable(Inputs in) {
        var problems = new ArrayList<Check>();
        for (ClusterName cluster : clusters()) {
            ClusterFacts facts = in.clusters().get(cluster);
            if (facts.ready() && facts.database() == null) {
                problems.add(problem(StatusCode.PREFLIGHT_UNREADABLE, Status.WARN, cluster,
                        "the preflight endpoint of " + cluster + " did not answer with its facts, so the checks of its database, its realms and its workflows did not run",
                        "check the proxy's log, that the extension of " + cluster + " has the proxy's Switchyard release and that the realm master answers, then run the preflight check again"));
            }
        }
        return outcome(StatusCode.PREFLIGHT_UNREADABLE, problems);
    }
}
