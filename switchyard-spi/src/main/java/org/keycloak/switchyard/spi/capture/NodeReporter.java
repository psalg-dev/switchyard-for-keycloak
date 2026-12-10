// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.spi.capture;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.function.Supplier;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.persistence.EntityManager;
import org.infinispan.Cache;
import org.infinispan.factories.GlobalComponentRegistry;
import org.infinispan.manager.EmbeddedCacheManager;
import org.infinispan.notifications.Listener;
import org.infinispan.notifications.cachemanagerlistener.annotation.ViewChanged;
import org.infinispan.notifications.cachemanagerlistener.event.ViewChangedEvent;
import org.infinispan.remoting.transport.Transport;
import org.jboss.logging.Logger;
import org.keycloak.common.Version;
import org.keycloak.common.util.Time;
import org.keycloak.connections.infinispan.InfinispanConnectionProvider;
import org.keycloak.connections.jpa.JpaConnectionProvider;
import org.keycloak.connections.jpa.util.JpaUtils;
import org.keycloak.events.EventStoreProvider;
import org.keycloak.models.KeycloakSession;
import org.keycloak.models.KeycloakSessionFactory;
import org.keycloak.models.SingleUseObjectProvider;
import org.keycloak.models.UserProvider;
import org.keycloak.models.utils.KeycloakModelUtils;
import org.keycloak.provider.Provider;
import org.keycloak.provider.ProviderFactory;
import org.keycloak.provider.Spi;
import org.keycloak.storage.federated.UserFederatedStorageProvider;
import org.keycloak.switchyard.common.CaptureRecord;
import org.keycloak.switchyard.common.CaptureRoute;
import org.keycloak.switchyard.common.CaptureState;
import org.keycloak.switchyard.common.NodeReport;
import org.keycloak.switchyard.common.WireHeaders;
import org.keycloak.switchyard.spi.RateLimit;
import org.keycloak.switchyard.spi.Switchyard;
import org.keycloak.switchyard.spi.SwitchyardConfig;

/**
 * Sends the node's report to the proxy at its start, after a capture change or its notification, after a change of its cache
 * cluster's view, and at each capture refresh interval (R-CAP-12 … R-CAP-14); a failure logs at most one {@code WARN} line per minute and never reaches a request.
 */
public final class NodeReporter implements AutoCloseable {

    /** The path of the proxy's node report endpoint, below {@code proxy-url}. */
    static final String NODES_PATH = "/q/switchyard/nodes";
    /** Rows of {@code JGROUPS_PING} older than this belong to nodes that no longer run (R-CAP-14). */
    static final long STALE_SECONDS = 60;
    private static final Duration TIMEOUT = Duration.ofSeconds(5);
    /** Half the proxy's clock tolerance: a report answered later may have reached the proxy late enough to read as a clock difference. */
    static final Duration LATE = Duration.ofSeconds(1);
    static final Duration SHUTDOWN_GRACE = Duration.ofSeconds(1);
    // by name, since the revoked token SPI exists only from Keycloak 26.7 (D-41)
    private static final Set<String> WRAPPED = Set.of(UserProvider.class.getName(), UserFederatedStorageProvider.class.getName(),
            EventStoreProvider.class.getName(), SingleUseObjectProvider.class.getName(), "org.keycloak.models.RevokedTokenProvider");
    // reported, not wrapped, so the preflight check finds custom endpoints (R-PRE-13)
    private static final Set<String> RESOURCE_SPIS = Set.of("realm-restapi-extension", "admin-realm-restapi-extension");
    private static final Logger LOG = Logger.getLogger(NodeReporter.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final KeycloakSessionFactory factory;
    private final Dispatcher dispatcher;
    private final URI url;
    private final HttpClient http;
    private final PeerProbe peerProbe;
    private final Supplier<NodeReport> buildReport;
    private final Consumer<NodeReport> sendReport;
    private final Object lifecycle = new Object();
    private final ExecutorService executor = Executors.newSingleThreadExecutor(runnable -> {
        Thread thread = new Thread(runnable, "switchyard-node-report");
        thread.setDaemon(true);
        return thread;
    });
    private final AtomicBoolean queued = new AtomicBoolean();
    private final AtomicBoolean listening = new AtomicBoolean();
    private final RateLimit warnings = new RateLimit(Duration.ofMinutes(1), Clock.systemUTC());
    private volatile CaptureRoute peerCheckedRoute;
    private volatile boolean failing;
    // only on the reporter's thread
    private boolean resending;
    private boolean closing;
    private NodeReport lastReport;

    public NodeReporter(KeycloakSessionFactory factory, Dispatcher dispatcher) {
        this.factory = factory;
        this.dispatcher = dispatcher;
        this.url = URI.create(dispatcher.config().proxyUrl().toString().replaceAll("/+$", "") + NODES_PATH);
        this.peerProbe = new PeerProbe(dispatcher.config());
        this.http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).connectTimeout(TIMEOUT).build();
        this.buildReport = this::buildReport;
        this.sendReport = this::send;
    }

    NodeReporter(Supplier<NodeReport> buildReport, Consumer<NodeReport> sendReport) {
        this.factory = null;
        this.dispatcher = null;
        this.url = null;
        this.peerProbe = null;
        this.http = null;
        this.buildReport = buildReport;
        this.sendReport = sendReport;
    }

    /** Sends a report soon, on the reporter's own thread; a request for a report while one waits joins it. */
    public void trigger() {
        synchronized (lifecycle) {
            if (!closing && queued.compareAndSet(false, true)) {
                try {
                    executor.execute(this::run);
                } catch (RejectedExecutionException e) {
                    queued.set(false);
                }
            }
        }
    }

    private void run() {
        queued.set(false);
        try {
            synchronized (lifecycle) {
                if (closing) {
                    return;
                }
            }
            NodeReport report = buildReport.get();
            synchronized (lifecycle) {
                if (closing) {
                    return;
                }
                lastReport = report;
            }
            sendReport.accept(report);
        } catch (RuntimeException e) {
            if (dispatcher != null) {
                failed(e.toString());
            } else {
                LOG.warnf("Cannot build or send the node report: %s", e.toString());
            }
        }
    }

    private NodeReport buildReport() {
        NodeReport report = KeycloakModelUtils.runJobInTransactionWithResult(factory, this::build);
        if (shouldProbePeer(report.captureState(), report.route(), peerCheckedRoute)) {
            PeerProbe.Result probe = peerProbe.probe();
            dispatcher.peerReached(probe.reachable());
            report = report.withPeerProbe(probe.reachable(), probe.checkedAt());
            peerCheckedRoute = report.route();
        }
        return report;
    }

    static boolean shouldProbePeer(CaptureState state, CaptureRoute route, CaptureRoute lastCheckedRoute) {
        return state == CaptureState.RECORDING || route != lastCheckedRoute;
    }

    private NodeReport build(KeycloakSession session) {
        SwitchyardConfig config = dispatcher.config();
        Membership membership = membership(session, this);
        List<NodeReport.CacheCluster> shared = sharedDatabase(membership);
        CaptureRecord record = dispatcher.capture().report().record();
        return new NodeReport(config.cluster(), membership.nodeName(), record.state(), record.route(), config.peerUrl() != null, null, null,
                dispatcher.capture().refreshIntervalMillis(), membership.cacheCluster(), membership.view(), shared,
                facts(session.getKeycloakSessionFactory(), config), Time.currentTimeMillis());
    }

    record Membership(String nodeName, String cacheCluster, NodeReport.View view) {
    }

    // R-CAP-13: the members of the transport's view carry the names that the node info gives each node
    private static Membership membership(KeycloakSession session, NodeReporter reporter) {
        InfinispanConnectionProvider infinispan = session.getProvider(InfinispanConnectionProvider.class);
        String nodeName = infinispan.getNodeInfo().nodeName();
        EmbeddedCacheManager manager = cacheManager(infinispan);
        Transport transport = manager == null ? null : GlobalComponentRegistry.componentOf(manager, Transport.class);
        if (transport == null || transport.getMembers() == null) {
            return new Membership(nodeName, null, new NodeReport.View(null, List.of(nodeName)));
        }
        if (reporter.listening.compareAndSet(false, true)) {
            manager.addListener(reporter.new ViewListener());
        }
        List<String> members = transport.getMembers().stream().map(Object::toString).sorted().toList();
        return new Membership(nodeName, manager.getClusterName(), new NodeReport.View(String.valueOf(transport.getViewId()), members));
    }

    /** Reports a joined or left member at once, rather than at the next refresh interval. */
    @Listener
    public final class ViewListener {

        @ViewChanged
        public void viewChanged(ViewChangedEvent event) {
            trigger();
        }
    }

    private static EmbeddedCacheManager cacheManager(InfinispanConnectionProvider infinispan) {
        for (String name : InfinispanConnectionProvider.ALL_CACHES_NAME) {
            try {
                Cache<Object, Object> cache = infinispan.getCache(name, false);
                if (cache != null) {
                    return cache.getCacheManager();
                }
            } catch (RuntimeException e) {
                LOG.debugf("No embedded cache %s: %s", name, e.toString());
            }
        }
        return null;
    }

    // R-CAP-14: in a transaction of its own, so that a failed read cannot touch the report's transaction
    private List<NodeReport.CacheCluster> sharedDatabase(Membership membership) {
        List<Row> rows;
        try {
            rows = KeycloakModelUtils.runJobInTransactionWithResult(factory, NodeReporter::readMembershipTable);
        } catch (RuntimeException e) {
            LOG.debugf("Cannot read the table JGROUPS_PING: %s", e.toString());
            rows = null;
        }
        return cacheClusters(rows, Time.currentTime() - STALE_SECONDS, membership);
    }

    record Row(String name, String cacheCluster, Long lastUpdate) {
    }

    /** The rows of {@code JGROUPS_PING}, or {@code null} without the column {@code last_update}, as in 26.6. */
    private static List<Row> readMembershipTable(KeycloakSession session) {
        EntityManager em = session.getProvider(JpaConnectionProvider.class).getEntityManager();
        String table = JpaUtils.getTableNameForNativeQuery("JGROUPS_PING", em);
        return em.<Connection, List<Row>>callWithConnection(connection -> {
            try (Statement statement = connection.createStatement(); ResultSet result = statement.executeQuery("SELECT * FROM " + table)) {
                ResultSetMetaData meta = result.getMetaData();
                int name = column(meta, "name");
                int cluster = column(meta, "cluster_name");
                int lastUpdate = column(meta, "last_update");
                if (name < 0 || cluster < 0 || lastUpdate < 0) {
                    return null;
                }
                List<Row> rows = new ArrayList<>();
                while (result.next()) {
                    long value = result.getLong(lastUpdate);
                    rows.add(new Row(result.getString(name), result.getString(cluster), result.wasNull() ? null : value));
                }
                return rows;
            }
        });
    }

    private static int column(ResultSetMetaData meta, String name) throws SQLException {
        for (int i = 1; i <= meta.getColumnCount(); i++) {
            if (name.equalsIgnoreCase(meta.getColumnName(i))) {
                return i;
            }
        }
        return -1;
    }

    /**
     * The cache clusters of the fresh rows with their members, sorted by name; without rows, or without the column {@code last_update}
     * ({@code rows} is {@code null}), only the node's own cache cluster (R-CAP-14).
     */
    static List<NodeReport.CacheCluster> cacheClusters(List<Row> rows, long cutoffSeconds, Membership membership) {
        Map<String, TreeSet<String>> clusters = new TreeMap<>();
        if (rows != null) {
            rows.stream()
                    .filter(row -> row.name() != null && row.cacheCluster() != null && row.lastUpdate() != null && row.lastUpdate() >= cutoffSeconds)
                    .forEach(row -> clusters.computeIfAbsent(row.cacheCluster(), key -> new TreeSet<>()).add(row.name()));
        }
        if (clusters.isEmpty()) {
            return membership.cacheCluster() == null ? List.of()
                    : List.of(new NodeReport.CacheCluster(membership.cacheCluster(), membership.view().members()));
        }
        return clusters.entrySet().stream().map(entry -> new NodeReport.CacheCluster(entry.getKey(), List.copyOf(entry.getValue()))).toList();
    }

    // R-PRE-6, R-PRE-7, R-PRE-13: the providers of each wrapped SPI and of the two resource SPIs, and the wrapped SPIs whose default provider is not Switchyard's wrapper
    private NodeReport.Facts facts(KeycloakSessionFactory sessionFactory, SwitchyardConfig config) {
        Map<String, List<String>> providers = new TreeMap<>();
        List<String> bypassed = new ArrayList<>();
        for (Spi described : sessionFactory.getSpis().stream()
                .filter(s -> WRAPPED.contains(s.getProviderClass().getName()) || RESOURCE_SPIS.contains(s.getName()))
                .sorted(Comparator.comparing(Spi::getName)).toList()) {
            Class<? extends Provider> spi = described.getProviderClass();
            String name = described.getName();
            providers.put(name, sessionFactory.getProviderFactoriesStream(spi).map(ProviderFactory::getId).sorted().toList());
            if (RESOURCE_SPIS.contains(name)) {
                continue;
            }
            ProviderFactory<?> selected = sessionFactory.getProviderFactory(spi);
            if (selected == null || !Switchyard.PROVIDER_ID.equals(selected.getId())) {
                bypassed.add(name);
            }
        }
        return facts(dispatcher.cipher().keyId(), config.dispatchTimeout().toMillis(), providers, bypassed,
                config.directApplyWindow().toMillis());
    }

    // R-STA-9: the versions of the extension's build and of Keycloak, which the proxy's preflight compares (R-STA-10)
    static NodeReport.Facts facts(String keyId, long dispatchTimeoutMillis, Map<String, List<String>> providers, List<String> bypassed,
            long directApplyWindowMillis) {
        return new NodeReport.Facts(Switchyard.VERSION, Version.VERSION, keyId, dispatchTimeoutMillis, providers, bypassed, directApplyWindowMillis);
    }

    private void send(NodeReport built) {
        // stamped when the request is made, not when the report was built, so a slow build is no clock difference
        NodeReport report = built.withSentAt(Time.currentTimeMillis()).withDirectSends(dispatcher.directSends());
        HttpRequest request = HttpRequest.newBuilder(url)
                .timeout(TIMEOUT)
                .header("Content-Type", "application/json")
                .header("Authorization", "Bearer " + dispatcher.config().secret())
                .header(WireHeaders.KEYCLOAK_VERSION, Version.VERSION)
                .header(WireHeaders.SWITCHYARD_VERSION, Switchyard.VERSION)
                .POST(HttpRequest.BodyPublishers.ofString(json(report)))
                .build();
        long started = System.nanoTime();
        try {
            HttpResponse<Void> response = http.send(request, HttpResponse.BodyHandlers.discarding());
            // R-SPI-80: any answer shows the proxy reachable for the outbox relay
            dispatcher.reached(true);
            if (response.statusCode() / 100 != 2) {
                failed("the proxy responded " + response.statusCode());
                return;
            }
        } catch (IOException e) {
            dispatcher.reached(false);
            failed(e.getClass().getSimpleName() + (e.getMessage() == null ? "" : ": " + e.getMessage()));
            return;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            failed("interrupted");
            return;
        }
        if (failing) {
            failing = false;
            LOG.infof("The node report of %s reaches the proxy again", report.nodeName());
        }
        LOG.debugf("Sent the node report %s", report);
        resending = resend(Duration.ofNanos(System.nanoTime() - started), resending);
        if (resending) {
            trigger();
        }
    }

    // R-CAP-6719: a stalled proxy reads a report that waited in its socket as a clock difference until the next one, a refresh interval later
    // ponytail: a stall past TIMEOUT fails the send and still waits for the refresh interval; resend after a timeout too if operators hit it
    static boolean resend(Duration took, boolean resent) {
        return !resent && took.compareTo(LATE) > 0;
    }

    private void failed(String reason) {
        failing = true;
        if (warnings.allow("report")) {
            LOG.warnf("Cannot send the node report to %s: %s", url, reason);
        } else {
            LOG.debugf("Cannot send the node report to %s: %s", url, reason);
        }
    }

    private static String json(Object value) {
        try {
            return MAPPER.writeValueAsString(value);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    @Override
    public void close() {
        close(null);
    }

    /** Stops both workers, waits at most one shared grace period, and sends the cached departure. */
    public void close(OutboxRelay relay) {
        NodeReport departure;
        synchronized (lifecycle) {
            if (closing) {
                return;
            }
            closing = true;
            departure = lastReport;
            executor.shutdown();
        }
        if (relay != null) {
            relay.stop();
        }
        long deadline = System.nanoTime() + SHUTDOWN_GRACE.toNanos();
        boolean interrupted = false;
        try {
            awaitStopped(Math.max(0, deadline - System.nanoTime()));
            if (relay != null) {
                relay.awaitStopped(Math.max(0, deadline - System.nanoTime()));
            }
        } catch (InterruptedException e) {
            interrupted = true;
        }
        try {
            if (departure != null) {
                sendReport.accept(departure.asDeparture());
            }
        } catch (RuntimeException e) {
            LOG.warnf("Cannot send the node departure: %s", e.toString());
        } finally {
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    void awaitStopped(long timeoutNanos) throws InterruptedException {
        executor.awaitTermination(timeoutNanos, TimeUnit.NANOSECONDS);
    }
}
