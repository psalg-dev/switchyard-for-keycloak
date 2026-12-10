// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy.queue;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.quarkus.runtime.Startup;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.http.PoolOptions;
import io.vertx.ext.web.client.HttpResponse;
import io.vertx.ext.web.client.WebClient;
import io.vertx.ext.web.client.WebClientOptions;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import org.keycloak.switchyard.common.ClusterName;
import org.keycloak.switchyard.common.LogValues;
import org.keycloak.switchyard.common.ResyncRequest;
import org.keycloak.switchyard.proxy.common.HttpClients;
import org.keycloak.switchyard.proxy.common.RateLimitedLog;
import org.keycloak.switchyard.proxy.common.ReadinessMonitor;
import org.keycloak.switchyard.proxy.common.SwitchyardConfig;
import org.keycloak.switchyard.proxy.queue.SwitchyardEventStore.ParkedKey;

/**
 * Asks a cluster to resync the keys parked while it was behind its spill, once it has caught up (R-RSY-7, R-RSY-9, D-227).
 * One thread per cluster reads the keys from the store's key file, off the event loop and outside the store's lock, and sends one request at a time:
 * per realm, in order, without a key twice in a request, in requests of at most the extension's maximum.
 * The keys it has read stay in its buffer until their request is answered, as the store counts answered keys and never reads a key twice.
 * It also asks the source cluster of a dropped batch to write the batch's users and sessions to its outbox (R-DLV-20).
 * Those requests wait in memory, so a restart of the proxy loses them; the log line of the dropped batch names the request to send by hand.
 */
@Startup
@ApplicationScoped
public class ParkedKeyResync {

    /** The extension's default maximum of entries per resync request. */
    static final int DEFAULT_REQUEST_SIZE = 100;
    private static final int BUFFER_SIZE = 1000;
    private static final Logger LOG = Logger.getLogger(ParkedKeyResync.class);

    /** What became of a request the proxy asked for (R-MET-24). */
    public enum Outcome {
        ACCEPTED, RETRIED, FAILED
    }

    private final Vertx vertx;
    private final SwitchyardConfig config;
    private final SwitchyardEventStore store;
    private final ReadinessMonitor readiness;
    private final ObjectMapper mapper;
    private final Map<ClusterName, Run> runs = new EnumMap<>(ClusterName.class);
    private final RateLimitedLog failureLog = new RateLimitedLog(LOG);
    private WebClient client;
    private volatile boolean closed;

    @Inject
    public ParkedKeyResync(Vertx vertx, SwitchyardConfig config, SwitchyardEventStore store, ReadinessMonitor readiness, ObjectMapper mapper) {
        this.vertx = vertx;
        this.config = config;
        this.store = store;
        this.readiness = readiness;
        this.mapper = mapper;
        for (ClusterName cluster : ClusterName.values()) {
            runs.put(cluster, new Run(cluster));
        }
    }

    @PostConstruct
    public void start() {
        var options = new WebClientOptions();
        client = WebClient.wrap(HttpClients.create(vertx, options, new PoolOptions().setHttp1MaxSize(1), config.connection().maxLifetime(),
                config.delivery().requestTimeout()), options);
        readiness.onReady(this::wake);
        for (Run run : runs.values()) {
            run.thread.start();
        }
    }

    @PreDestroy
    public void close() {
        closed = true;
        for (Run run : runs.values()) {
            run.thread.interrupt();
        }
        for (Run run : runs.values()) {
            try {
                run.thread.join(2000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        if (client != null) {
            client.close();
        }
    }

    /** Whether a run of the cluster's parked keys lasts, during which the ingest accepts the cluster's resync batches (R-RSY-3). */
    public boolean running(ClusterName cluster) {
        return runs.get(cluster).running;
    }

    /** The resync requests the cluster's run has asked for, by outcome (R-MET-24). */
    public long resyncs(ClusterName cluster, Outcome outcome) {
        return runs.get(cluster).counts.get(outcome).get();
    }

    /**
     * Asks the source cluster's extension to write outbox entries for the users and sessions of a batch the proxy dropped (R-DLV-20, R-RSY-11).
     * Revoked tokens and events are left out, as the extension refuses them with the flag; a batch without users and sessions asks for nothing.
     */
    public void requestOutbox(ClusterName source, String realm, ResyncRequest resync) {
        List<String> users = resync.users() == null ? List.of() : List.copyOf(resync.users());
        List<ResyncRequest.Session> sessions = resync.sessions() == null ? List.of() : List.copyOf(resync.sessions());
        if (users.isEmpty() && sessions.isEmpty()) {
            return;
        }
        Run run = runs.get(source);
        run.outbox.add(new OutboxRequest(realm, users, sessions));
        run.wake.release();
    }

    /** Asks for a pass of the cluster's thread now, rather than at its next poll. */
    public void wake(ClusterName cluster) {
        runs.get(cluster).wake.release();
    }

    /** Sets the state the ingest reads; a run does it itself, and a test that checks the ingest does it for a run that is not there. */
    public void setRunning(ClusterName cluster, boolean running) {
        runs.get(cluster).running = running;
    }

    private final class Run implements Runnable {
        final ClusterName cluster;
        final Thread thread;
        final Semaphore wake = new Semaphore(0);
        final Map<Outcome, AtomicLong> counts = new EnumMap<>(Outcome.class);
        final List<ParkedKey> buffer = new ArrayList<>();
        final ConcurrentLinkedQueue<OutboxRequest> outbox = new ConcurrentLinkedQueue<>();
        long generation;
        volatile boolean running;
        int size = DEFAULT_REQUEST_SIZE;

        Run(ClusterName cluster) {
            this.cluster = cluster;
            for (Outcome outcome : Outcome.values()) {
                counts.put(outcome, new AtomicLong());
            }
            this.thread = new Thread(this, "parked-key-resync-" + cluster);
            this.thread.setDaemon(true);
        }

        @Override
        public void run() {
            try {
                while (!closed) {
                    try {
                        pass();
                        outboxPass();
                    } catch (InterruptedException e) {
                        throw e;
                    } catch (RuntimeException e) {
                        LOG.errorf(e, "The resync of the parked keys of cluster %s failed unexpectedly", cluster);
                    }
                    pause(config.delivery().pollInterval().toMillis());
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } finally {
                running = false;
            }
        }

        /** Sends the pending outbox requests in order until one has to wait for its retry, or the cluster is not ready (R-DLV-20). */
        void outboxPass() throws InterruptedException {
            OutboxRequest head;
            while (!closed && (head = outbox.peek()) != null) {
                long now = System.nanoTime();
                boolean ready = readiness.isReady(cluster);
                if (head.last != 0 && ready && head.wasReady) {
                    head.counted += now - head.last;
                }
                head.last = now;
                head.wasReady = ready;
                if (!ready || now - head.notBefore < 0) {
                    return;
                }
                Answer answer = post(new Request(head.realm, outboxBody(head), List.of()));
                if (answer.accepted) {
                    counts.get(Outcome.ACCEPTED).incrementAndGet();
                    outbox.poll();
                    continue;
                }
                if (answer.maxEntries > 0 && head.users.size() + head.sessions.size() > answer.maxEntries) {
                    outbox.poll();
                    split(head, answer.maxEntries);
                    continue;
                }
                head.attempts++;
                counts.get(Outcome.RETRIED).incrementAndGet();
                Duration backoff = backoff(head.attempts);
                if (head.counted >= config.delivery().maxRetryTime().toNanos()) {
                    LOG.warnf("Gave up asking cluster %s for outbox entries after %s with %s: realm %s; to resync, send %s", cluster,
                            config.delivery().maxRetryTime(), answer.error, LogValues.quote(head.realm, 64), outboxBody(head));
                    counts.get(Outcome.FAILED).incrementAndGet();
                    outbox.poll();
                    continue;
                }
                if (!failureLog.warn(cluster + " outbox request " + answer.kind, "The request for outbox entries of cluster %s failed with %s, retrying in %d ms",
                        cluster, answer.kind, backoff.toMillis())) {
                    LOG.debugf("The request for outbox entries of %s failed with %s, retrying in %s", cluster, answer.error, backoff);
                }
                head.notBefore = System.nanoTime() + backoff.toNanos();
                return;
            }
        }

        /** Replaces a request that is too large for the extension with requests of at most {@code max} entries, ahead of the others. */
        private void split(OutboxRequest request, int max) {
            List<OutboxRequest> parts = new ArrayList<>();
            for (int i = 0; i < request.users.size(); i += max) {
                parts.add(new OutboxRequest(request.realm, request.users.subList(i, Math.min(request.users.size(), i + max)), List.of()));
            }
            for (int i = 0; i < request.sessions.size(); i += max) {
                parts.add(new OutboxRequest(request.realm, List.of(), request.sessions.subList(i, Math.min(request.sessions.size(), i + max))));
            }
            List<OutboxRequest> rest = new ArrayList<>(outbox);
            outbox.clear();
            outbox.addAll(parts);
            outbox.addAll(rest);
        }

        private String outboxBody(OutboxRequest request) {
            try {
                return mapper.writeValueAsString(new ResyncRequest(request.users, request.sessions, null, null, null, Boolean.TRUE));
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        }

        /** Waits for a wake-up or the time, whichever comes first. */
        void pause(long millis) throws InterruptedException {
            if (wake.tryAcquire(Math.max(1, millis), TimeUnit.MILLISECONDS)) {
                wake.drainPermits();
            }
        }

        private boolean mayRun() {
            return !closed && readiness.isReady(cluster) && !store.behindSpill(cluster);
        }

        /** Resyncs the keys that are parked until none is left, or the cluster spills again, or it is not ready. */
        void pass() throws InterruptedException {
            if (buffer.isEmpty() && store.stats(cluster).parkedKeys() == 0) {
                return;
            }
            if (!mayRun()) {
                return;
            }
            size = DEFAULT_REQUEST_SIZE;
            running = true;
            try {
                while (mayRun()) {
                    if (!fill()) {
                        if (buffer.isEmpty() && store.stats(cluster).parkedKeys() == 0) {
                            return;
                        }
                        // the writer has not written the keys yet
                        pause(config.delivery().pollInterval().toMillis());
                        continue;
                    }
                    send();
                }
            } finally {
                running = false;
            }
        }

        /** Reads keys into the buffer; whether it holds any. */
        private boolean fill() {
            var read = store.readParkedKeys(cluster, BUFFER_SIZE - buffer.size());
            if (read.generation() != generation) {
                // the key file was lost with its keys, which the store has counted as lost
                buffer.clear();
                generation = read.generation();
            }
            buffer.addAll(read.keys());
            return !buffer.isEmpty();
        }

        /** Sends the first realm's keys of the buffer until the extension answers, or the request is given up. */
        private void send() throws InterruptedException {
            int attempts = 0;
            long counted = 0;
            while (true) {
                if (!mayRun()) {
                    if (closed || store.behindSpill(cluster)) {
                        return;
                    }
                    // not ready: the time does not count
                    pause(config.delivery().pollInterval().toMillis());
                    continue;
                }
                if (store.parkedKeysGeneration(cluster) != generation) {
                    // a purge dropped the keys: the buffer holds keys that are no longer owed
                    buffer.clear();
                    return;
                }
                Request request = request();
                if (request == null) {
                    return;
                }
                Answer answer = post(request);
                if (answer.accepted) {
                    complete(request, Outcome.ACCEPTED);
                    return;
                }
                if (answer.maxEntries > 0) {
                    size = Math.min(size, answer.maxEntries);
                    LOG.infof("Cluster %s takes at most %d entries per resync request", cluster, size);
                    continue;
                }
                attempts++;
                counts.get(Outcome.RETRIED).incrementAndGet();
                Duration backoff = backoff(attempts);
                if (!failureLog.warn(cluster + " resync " + answer.kind, "The resync of parked keys of cluster %s failed with %s, retrying in %d ms", cluster,
                        answer.kind, backoff.toMillis())) {
                    LOG.debugf("The resync of %d keys of %s failed with %s, retrying in %s", request.indices.size(), cluster, answer.error, backoff);
                }
                long remaining = backoff.toNanos();
                while (remaining > 0 && !closed) {
                    boolean before = readiness.isReady(cluster);
                    long slice = Math.min(remaining, Math.max(1, config.delivery().pollInterval().toNanos()));
                    long started = System.nanoTime();
                    pause(TimeUnit.NANOSECONDS.toMillis(slice));
                    long elapsed = System.nanoTime() - started;
                    if (before && readiness.isReady(cluster)) {
                        counted += elapsed;
                        remaining -= elapsed;
                    }
                    if (counted >= config.delivery().maxRetryTime().toNanos()) {
                        break;
                    }
                    if (store.behindSpill(cluster)) {
                        return;
                    }
                }
                if (counted >= config.delivery().maxRetryTime().toNanos()) {
                    LOG.warnf("Gave up resyncing parked keys of cluster %s after %s with %s: realm %s; to resync, send %s", cluster,
                            config.delivery().maxRetryTime(), answer.error, LogValues.quote(request.realm, 64), request.body);
                    complete(request, Outcome.FAILED);
                    return;
                }
            }
        }

        private void complete(Request request, Outcome outcome) {
            counts.get(outcome).incrementAndGet();
            for (int i = request.indices.size() - 1; i >= 0; i--) {
                buffer.remove((int) request.indices.get(i));
            }
            // the duplicates that the request skipped count as answered with it
            store.answeredParkedKeys(cluster, generation, request.indices.size());
        }

        /** The first realm's keys in the buffer, in order, at most {@code size} different ones; the duplicates are consumed with the request. */
        private Request request() {
            if (buffer.isEmpty()) {
                return null;
            }
            String realm = buffer.getFirst().realm();
            Set<ParkedKey> distinct = new LinkedHashSet<>();
            List<Integer> indices = new ArrayList<>();
            for (int i = 0; i < buffer.size(); i++) {
                ParkedKey key = buffer.get(i);
                if (!key.realm().equals(realm)) {
                    continue;
                }
                if (!distinct.contains(key) && distinct.size() >= size) {
                    break;
                }
                distinct.add(key);
                indices.add(i);
            }
            List<String> users = new ArrayList<>();
            List<ResyncRequest.Session> sessions = new ArrayList<>();
            for (ParkedKey key : distinct) {
                if (key.sessionId() == null) {
                    users.add(key.userId());
                } else {
                    sessions.add(new ResyncRequest.Session(key.sessionId(), key.userId()));
                }
            }
            String body;
            try {
                body = mapper.writeValueAsString(new ResyncRequest(users, sessions));
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
            return new Request(realm, body, indices);
        }

        private Answer post(Request request) throws InterruptedException {
            try {
                String realm = URLEncoder.encode(request.realm, StandardCharsets.UTF_8).replace("+", "%20");
                String url = config.clusters().of(cluster).url().toString().replaceAll("/+$", "") + "/realms/" + realm + "/switchyard/resync";
                HttpResponse<Buffer> response = client.postAbs(url)
                        .putHeader("Authorization", "Bearer " + config.secret())
                        .putHeader("Content-Type", "application/json")
                        .timeout(config.delivery().requestTimeout().toMillis())
                        .sendBuffer(Buffer.buffer(request.body, "UTF-8"))
                        .toCompletionStage().toCompletableFuture().get();
                int status = response.statusCode();
                if (status >= 200 && status < 300) {
                    return Answer.ACCEPTED;
                }
                if (status == 400) {
                    try {
                        JsonNode json = mapper.readTree(response.bodyAsBuffer().getBytes());
                        if ("too_many".equals(json.path("error").asText()) && json.path("maxEntries").asInt() > 0) {
                            return new Answer(false, json.get("maxEntries").asInt(), "400", "HTTP 400 too_many");
                        }
                    } catch (Exception e) {
                        // an answer that is not the extension's is a failure like any other
                    }
                }
                return new Answer(false, 0, String.valueOf(status), "HTTP " + status);
            } catch (InterruptedException e) {
                throw e;
            } catch (Exception e) {
                Throwable cause = e instanceof java.util.concurrent.ExecutionException && e.getCause() != null ? e.getCause() : e;
                return new Answer(false, 0, cause.getClass().getSimpleName(), String.valueOf(cause));
            }
        }

        private Duration backoff(int attempt) {
            Duration max = config.delivery().maxBackoff();
            Duration delay = config.delivery().initialBackoff();
            for (int i = 1; i < attempt && delay.compareTo(max) < 0; i++) {
                delay = delay.multipliedBy(2);
            }
            return delay.compareTo(max) > 0 ? max : delay;
        }
    }

    /** The users and sessions of one dropped batch; the fields after them are the state of its retries, which only the cluster's thread touches. */
    private static final class OutboxRequest {
        final String realm;
        final List<String> users;
        final List<ResyncRequest.Session> sessions;
        int attempts;
        long counted;
        long last;
        long notBefore;
        boolean wasReady;

        OutboxRequest(String realm, List<String> users, List<ResyncRequest.Session> sessions) {
            this.realm = realm;
            this.users = users;
            this.sessions = sessions;
        }
    }

    private record Request(String realm, String body, List<Integer> indices) {
    }

    private record Answer(boolean accepted, int maxEntries, String kind, String error) {
        static final Answer ACCEPTED = new Answer(true, 0, "", "");
    }
}
