// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy.common;

import io.vertx.httpproxy.ProxyRequest;

/**
 * The path and query of a request's target as Vert.x parses them, without the scheme and authority of an absolute-form target,
 * so the proxy classifies, holds and routes by the path that Keycloak serves (D-67306).
 */
public final class RequestTarget {

    private RequestTarget() {
    }

    /** The raw path, as {@code HttpServerRequest.path()} gives it. */
    public static String path(ProxyRequest request) {
        return request.proxiedRequest().path();
    }

    /** The raw query, or {@code null} without one. */
    public static String query(ProxyRequest request) {
        return request.proxiedRequest().query();
    }

    /** The target in origin form, path and query, which the proxy sends upstream. */
    public static String originForm(ProxyRequest request) {
        String query = query(request);
        return query == null ? path(request) : path(request) + "?" + query;
    }
}
