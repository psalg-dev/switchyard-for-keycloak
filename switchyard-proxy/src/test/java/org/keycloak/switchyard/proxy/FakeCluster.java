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
    /** The capture endpoint answers once this completes. */
    public volatile CompletableFuture<Void> hold = CompletableFuture.completedFuture(null);
    /** With a prefix, the apply endpoint answers {@code 204} once this completes. */
    public volatile CompletableFuture<Void> applyHold = CompletableFuture.completedFuture(null);
    public final List<CaptureState> posts = new CopyOnWriteArrayList<>();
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
                if (!path.equals("/realms/master/switchyard/capture")) {
                    request.response().setStatusCode(404).end();
                    return;
                }
                if (request.method().name().equals("POST")) {
                    CaptureState posted = CaptureState.valueOf(body.toJsonObject().getString("state"));
                    posts.add(posted);
                    if (acceptsCapture) {
                        state = posted;
                        stored = true;
                    }
                }
                String record = stored ? "{\"state\":\"" + state + "\",\"storedAt\":1}" : "{\"state\":\"" + state + "\"}";
                String answer = "{\"cluster\":\"" + name + "\",\"record\":" + record + ",\"stored\":" + stored
                        + (stored ? ",\"ageMillis\":5" : "") + ",\"refreshIntervalMillis\":60000}";
                hold.thenRun(() -> request.response().putHeader("Content-Type", "application/json").end(answer));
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
