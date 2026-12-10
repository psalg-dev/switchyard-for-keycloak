// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy.routing;

import java.util.List;

import org.keycloak.switchyard.proxy.common.KeycloakPath;
import org.keycloak.switchyard.proxy.common.KeycloakRoot;

/**
 * Recognizes the paths of the Switchyard extension's endpoints in every form Keycloak resolves to them (R-PRX-39, R-PRX-40, D-85).
 * A path matches when any of its {@link KeycloakRoot#forms forms} below Keycloak's relative path does (R-PRX-67109, R-PRX-67110).
 */
public final class ExtensionPaths {

    private static final String SEGMENT = "switchyard";

    private ExtensionPaths() {
    }

    /** Returns whether the raw path (without a query) is one of the extension's, or throws if it does not decode. */
    public static boolean matches(KeycloakRoot root, String rawPath) throws KeycloakPath.MalformedPathException {
        boolean matches = false;
        for (List<String> segments : root.forms(rawPath)) {
            matches |= matches(segments);
        }
        return matches;
    }

    private static boolean matches(List<String> segments) {
        return segments.size() >= 3 && segments.get(0).equals("realms") && segments.get(2).equals(SEGMENT)
                || segments.size() >= 4 && segments.get(0).equals("admin") && segments.get(1).equals("realms")
                        && segments.get(3).equals(SEGMENT);
    }
}
