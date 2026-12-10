// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy;

import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;

import io.vertx.core.Vertx;
import io.vertx.core.http.HttpServer;
import org.keycloak.switchyard.common.CaptureState;
import org.keycloak.switchyard.common.ClusterName;

/** A stub cluster with a capture endpoint like the SPI's (R-WIRE-12) that the test can start late and stop. */
public final class FakeCluster {

    private final Vertx vertx;
    private final ClusterName name;
    private final int port;
    private final String prefix;
    private HttpServer server;
    public volatile CaptureState state;
    volatile boolean stored;
    public volatile boolean acceptsCapture = true;
    /** The {@code outbox} member of the capture report as JSON, or empty for a cluster without an outbox. */
    public volatile String outbox = "";
    /** The capture endpoint answers once this completes. */
    public volatile CompletableFuture<Void> hold = CompletableFuture.completedFuture(null);
    /** With a prefix, the apply endpoint answers {@code 204} once this completes. */
    public volatile CompletableFuture<Void> applyHold = CompletableFuture.completedFuture(null);
    /** A capture write is stored and answered once this completes, so a test can apply an older write late. */
    public volatile CompletableFuture<Void> postHold = CompletableFuture.completedFuture(null);
    public final java.util.concurrent.atomic.AtomicInteger postsArrived = new java.util.concurrent.atomic.AtomicInteger();
    public final List<CaptureState> posts = new CopyOnWriteArrayList<>();
    /** The route of the record, as the extension keeps it, and the route of each post, empty when the body had none. */
    public volatile String route = "proxy";
    public final List<String> routePosts = new CopyOnWriteArrayList<>();
    /** What a delivery of a batch to {@code /switchyard/apply} is answered with; 404 unless a test sets it. */
    public volatile int applyStatus = 404;
    public final java.util.concurrent.atomic.AtomicInteger applies = new java.util.concurrent.atomic.AtomicInteger();
    public final List<ResyncCall> resyncs = new CopyOnWriteArrayList<>();
    /** Method and target of every request but the capture endpoint's. */
    public final List<String> requests = new CopyOnWriteArrayList<>();
    /** The body of the last request in {@link #requests}. */
    public volatile String lastBody;
    public volatile Function<ResyncCall, CompletableFuture<ResyncAnswer>> resyncAnswer = call -> CompletableFuture.completedFuture(new ResyncAnswer(202, ""));

    /** A request to the resync endpoint of the extension (R-RSY-8). */
    public record ResyncCall(String realm, String authorization, String body) {
    }

    public record ResyncAnswer(int status, String body) {
    }

    public FakeCluster(Vertx vertx, ClusterName name, int port, CaptureState state, boolean stored) {
        this(vertx, name, port, state, stored, "");
    }

    /** Serves the extension's endpoints below {@code prefix}, Keycloak's relative path, such as {@code /my-keycloak}. */
    public FakeCluster(Vertx vertx, ClusterName name, int port, CaptureState state, boolean stored, String prefix) {
        this.vertx = vertx;
        this.prefix = prefix;
        this.name = name;
        this.port = port;
        this.state = state;
        this.stored = stored;
    }

    public void start() throws Exception {
        server = vertx.createHttpServer().requestHandler(request -> {
            request.body().onSuccess(body -> {
                // like Keycloak with a relative path, nothing answers outside the prefix
                String path = prefix.isEmpty() ? request.path() : request.path().startsWith(prefix + "/") ? request.path().substring(prefix.length()) : "";
                if (!path.equals("/realms/master/switchyard/capture")) {
                    lastBody = body.toString();
                    requests.add(request.method().name() + " " + request.uri());
                }
                var resync = java.util.regex.Pattern.compile("/realms/([^/]+)/switchyard/resync").matcher(path);
                if (request.method().name().equals("POST") && resync.matches()) {
                    ResyncCall call = new ResyncCall(java.net.URLDecoder.decode(resync.group(1), java.nio.charset.StandardCharsets.UTF_8),
                            request.getHeader("Authorization"), body.toString());
                    resyncs.add(call);
                    resyncAnswer.apply(call).whenComplete((answer, failure) -> {
                        if (failure != null) {
                            request.connection().close();
                        } else {
                            request.response().setStatusCode(answer.status()).end(answer.body());
                        }
                    });
                    return;
                }
                if (!prefix.isEmpty() && request.method().name().equals("POST") && path.matches("/realms/[^/]+/switchyard/apply")) {
                    applyHold.thenRun(() -> request.response().setStatusCode(204).end());
                    return;
                }
                if (request.method().name().equals("POST") && path.equals("/realms/master/switchyard/apply")) {
                    applies.incrementAndGet();
                    request.response().setStatusCode(applyStatus).end();
                    return;
                }
                if (!path.equals("/realms/master/switchyard/capture")) {
                    request.response().setStatusCode(404).end();
                    return;
                }
                Runnable answerRequest = () -> {
                    if (request.method().name().equals("POST")) {
                        var posted = body.toJsonObject();
                        CaptureState postedState = CaptureState.valueOf(posted.getString("state"));
                        posts.add(postedState);
                        routePosts.add(posted.getString("route", ""));
                        if (acceptsCapture) {
                            state = postedState;
                            stored = true;
                            route = posted.getString("route", route);
                        }
                    }
                    String record = stored ? "{\"state\":\"" + state + "\",\"storedAt\":1,\"route\":\"" + route + "\"}" : "{\"state\":\"" + state + "\"}";
                    String answer = "{\"cluster\":\"" + name + "\",\"record\":" + record + ",\"stored\":" + stored
                            + (stored ? ",\"ageMillis\":5" : "") + ",\"refreshIntervalMillis\":60000" + outbox + "}";
                    hold.thenRun(() -> request.response().putHeader("Content-Type", "application/json").end(answer));
                };
                if (request.method().name().equals("POST")) {
                    postsArrived.incrementAndGet();
                    postHold.thenRun(answerRequest);
                } else {
                    answerRequest.run();
                }
            });
        }).listen(port).toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
    }

    public int port() {
        return server.actualPort();
    }

    public void stop() throws Exception {
        if (server != null) {
            server.close().toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
            server = null;
        }
    }
}
