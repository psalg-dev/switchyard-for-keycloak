// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.common;

import java.util.Locale;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonValue;

/** The destination a cluster uses for captured changes (R-SPI-88, D-304). */
public enum CaptureRoute {
    PROXY,
    DIRECT;

    @JsonValue
    public String wireValue() {
        return name().toLowerCase(Locale.ROOT);
    }

    @JsonCreator
    public static CaptureRoute fromWireValue(String value) {
        if (value == null) {
            return PROXY;
        }
        return switch (value.toLowerCase(Locale.ROOT)) {
            case "proxy" -> PROXY;
            case "direct" -> DIRECT;
            default -> throw new IllegalArgumentException("Unknown capture route: " + value);
        };
    }
}
