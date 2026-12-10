// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.spi;

import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

import io.micrometer.core.instrument.Metrics;
import org.jboss.logging.Logger;
import org.keycloak.Config;
import org.keycloak.cluster.ClusterProvider;
import org.keycloak.connections.jpa.JpaConnectionProvider;
import org.keycloak.events.Event;
import org.keycloak.events.EventListenerProvider;
import org.keycloak.events.EventListenerProviderFactory;
import org.keycloak.events.admin.AdminEvent;
import org.keycloak.models.KeycloakSession;
import org.keycloak.models.KeycloakSessionFactory;
import org.keycloak.models.utils.KeycloakModelUtils;
import org.keycloak.provider.Provider;
import org.keycloak.storage.configuration.ServerConfigStorageProvider;
import org.keycloak.switchyard.spi.capture.CaptureContext;
import org.keycloak.switchyard.spi.capture.CaptureSwitch;
import org.keycloak.switchyard.spi.capture.Dispatcher;
import org.keycloak.switchyard.spi.capture.NodeReporter;
import org.keycloak.switchyard.spi.capture.OutboxRelay;
import org.keycloak.switchyard.spi.capture.SessionRowListener;
import org.keycloak.timer.TimerProvider;

/**
 * The {@code switchyard} event listener, global for all realms; it also holds the configuration that the apply endpoint uses (R-CFG-3, R-CFG-6).
 */
public final class SwitchyardEventListenerProviderFactory implements EventListenerProviderFactory {

    private static final Logger LOG = Logger.getLogger(SwitchyardEventListenerProviderFactory.class);

    private Optional<SwitchyardConfig> config = Optional.empty();
    private Dispatcher dispatcher;
    private NodeReporter reporter;
    private OutboxRelay relay;
    private TimerProvider timer;
    private final AtomicBoolean closing = new AtomicBoolean();

    @Override
    public void init(Config.Scope scope) {
        config = SwitchyardConfig.read(scope);
        dispatcher = config.map(Dispatcher::new).orElse(null);
    }

    public Optional<SwitchyardConfig> config() {
        return config;
    }

    /** The node's dispatcher, which the resync endpoint shares for its guard (R-RSY-2); empty without a configuration. */
    public Optional<Dispatcher> dispatcher() {
        return Optional.ofNullable(dispatcher);
    }

    @Override
    public EventListenerProvider create(KeycloakSession session) {
        return new EventListenerProvider() {
            @Override
            public void onEvent(Event event) {
                // Without a complete configuration, capture nothing (R-SPI-16).
                if (dispatcher != null) {
                    CaptureContext.record(session, dispatcher, event);
                }
            }

            @Override
            public void onEvent(AdminEvent event, boolean includeRepresentation) {
                if (dispatcher != null) {
                    CaptureContext.record(session, dispatcher, event);
                }
            }

            @Override
            public void close() {
                if (dispatcher != null) {
                    CaptureContext.closed(session);
                }
            }
        };
    }

    @Override
    public void postInit(KeycloakSessionFactory factory) {
        if (dispatcher != null) {
            dispatcher.metrics(SwitchyardMetrics.of(Metrics.globalRegistry));
            purgeOtherClusters(factory, dispatcher);
            reporter = new NodeReporter(factory, dispatcher);
            startCapture(factory, dispatcher.capture(), reporter);
            // R-SML-3, D-184
            SessionRowListener.register(factory, dispatcher);
            if (dispatcher.outbox().durable()) {
                relay = OutboxRelay.start(factory, dispatcher);
            }
        }
    }

    // R-SPI-87: a clone made while Switchyard records inherits the source's entries; a failure leaves them, as the relay never sends them
    private static void purgeOtherClusters(KeycloakSessionFactory factory, Dispatcher dispatcher) {
        try {
            int purged = KeycloakModelUtils.runJobInTransactionWithResult(factory, session -> dispatcher.outbox().purgeOtherClusters(session));
            if (purged > 0) {
                LOG.infof("Switchyard deleted %d outbox entries of the other cluster, which this database inherited", purged);
            }
        } catch (RuntimeException e) {
            LOG.warnf("Cannot delete the outbox entries of the other cluster: %s", e.toString());
        }
    }

    // R-CAP-2, D-74, D-75: read before Keycloak serves requests, on the notification of another node, and every refresh interval;
    // R-CAP-12: report the node to the proxy at the same times and after each change
    private void startCapture(KeycloakSessionFactory factory, CaptureSwitch capture, NodeReporter reporter) {
        KeycloakModelUtils.runJobInTransaction(factory, capture::read);
        capture.onChange(reporter::trigger);
        reporter.trigger();
        Runnable reread = () -> {
            if (closing.get()) {
                return;
            }
            try {
                KeycloakModelUtils.runJobInTransaction(factory, capture::read);
            } catch (RuntimeException e) {
                LOG.warnf("Cannot read the capture record %s: %s", CaptureSwitch.KEY, e.toString());
            }
            reporter.trigger();
        };
        timer = KeycloakModelUtils.runJobInTransactionWithResult(factory, session -> {
            session.getProvider(ClusterProvider.class).registerListener(CaptureSwitch.TASK_KEY, event -> reread.run());
            TimerProvider provider = session.getProvider(TimerProvider.class);
            provider.schedule(reread, capture.refreshIntervalMillis(), CaptureSwitch.TASK_KEY);
            return provider;
        });
        LOG.infof("Switchyard on this node is %s", capture.report());
    }

    // R-CAP-2: the record is read in postInit, after the database has its schema
    @Override
    public Set<Class<? extends Provider>> dependsOn() {
        return Set.of(ServerConfigStorageProvider.class, ClusterProvider.class, JpaConnectionProvider.class, TimerProvider.class);
    }

    // D-27: Keycloak sends every realm's user and admin events to a global listener, as the model events of D-20
    @Override
    public boolean isGlobal() {
        return true;
    }

    @Override
    public void close() {
        closing.set(true);
        if (timer != null) {
            try {
                timer.cancelTask(CaptureSwitch.TASK_KEY);
                timer.cancelTask(OutboxRelay.TASK_KEY);
            } catch (RuntimeException e) {
                LOG.warnf("Cannot cancel Switchyard's timer tasks: %s", e.toString());
            }
        }
        if (reporter != null) {
            reporter.close(relay);
        } else if (relay != null) {
            relay.close();
        }
    }

    @Override
    public String getId() {
        return Switchyard.PROVIDER_ID;
    }
}
