// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.common;

import java.util.List;
import java.util.Locale;
import java.util.UUID;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonValue;

/** A node process's direct-send attempt counts at one report sequence (R-SPI-95). */
@JsonIgnoreProperties(ignoreUnknown = true)
public record DirectSendCounts(UUID incarnation, long sequence, List<Count> counts) {

    public enum Origin {
        LIVE, OUTBOX_RELAY, RESYNC;

        @JsonValue
        public String tag() {
            return name().toLowerCase(Locale.ROOT);
        }
    }

    public enum Outcome {
        ACKNOWLEDGED, REJECTED, TIMEOUT, FAILURE;

        @JsonValue
        public String tag() {
            return name().toLowerCase(Locale.ROOT);
        }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Count(Origin origin, Outcome outcome, long attempts) {
    }

    public DirectSendCounts {
        counts = counts == null ? List.of() : List.copyOf(counts);
    }
}
