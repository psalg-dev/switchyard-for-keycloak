// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy.common;

import java.net.URI;
import java.util.ArrayList;
import java.util.List;

/**
 * Keycloak's relative path, the path of both cluster URLs (R-CFG-6717, D-67303), and the paths of requests below it (R-PRX-67109, R-PRX-67110).
 * The proxy forwards a request's path unchanged, so both clusters serve Keycloak on the same path.
 */
public record KeycloakRoot(List<String> segments) {

    /** Keycloak served at {@code /}, without a relative path. */
    public static final KeycloakRoot ROOT = new KeycloakRoot(List.of());

    public KeycloakRoot {
        segments = List.copyOf(segments);
    }

    /** Takes the relative path from the cluster URLs, or throws when they differ or one is not plain segments. */
    public static KeycloakRoot of(URI blue, URI green) {
        List<String> blueSegments = segments("switchyard.clusters.blue.url", blue);
        List<String> greenSegments = segments("switchyard.clusters.green.url", green);
        if (!blueSegments.equals(greenSegments)) {
            throw new IllegalStateException("switchyard.clusters.blue.url has the path " + path(blueSegments) + " and switchyard.clusters.green.url has "
                    + path(greenSegments) + "; both clusters must serve Keycloak on the same path, as the proxy forwards a request's path unchanged");
        }
        return new KeycloakRoot(blueSegments);
    }

    private static List<String> segments(String option, URI url) {
        String raw = url.getRawPath() == null ? "" : url.getRawPath().replaceAll("/+$", "");
        List<String> segments = new ArrayList<>();
        boolean plain = url.getRawQuery() == null && url.getRawFragment() == null;
        if (!raw.isEmpty()) {
            for (String segment : raw.substring(1).split("/", -1)) {
                plain &= !segment.isEmpty() && !segment.equals(".") && !segment.equals("..") && segment.indexOf('%') < 0 && segment.indexOf(';') < 0;
                segments.add(segment);
            }
        }
        if (!plain) {
            throw new IllegalStateException(option + " must have a path of plain segments without a query or fragment, as Keycloak's --http-relative-path, such as /my-keycloak; it is " + url);
        }
        return segments;
    }

    private static String path(List<String> segments) {
        return "/" + String.join("/", segments);
    }

    /** The forms of {@link KeycloakPath#forms}, each without the root's segments where it begins with them; any other form stays as it is. */
    public List<List<String>> forms(String rawPath) throws KeycloakPath.MalformedPathException {
        return KeycloakPath.forms(rawPath).stream().map(this::below).toList();
    }

    private List<String> below(List<String> form) {
        return form.size() >= segments.size() && form.subList(0, segments.size()).equals(segments) ? form.subList(segments.size(), form.size()) : form;
    }

    /** The raw path without the root's raw prefix, where the path is the prefix or continues it with a slash (D-67302). */
    public String strip(String rawPath) {
        if (segments.isEmpty()) {
            return rawPath;
        }
        String prefix = path(segments);
        if (rawPath.equals(prefix)) {
            return "";
        }
        return rawPath.startsWith(prefix + "/") ? rawPath.substring(prefix.length()) : rawPath;
    }
}
