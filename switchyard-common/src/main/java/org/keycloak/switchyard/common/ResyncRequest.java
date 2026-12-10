// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.common;

import java.util.List;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;

/**
 * The body of {@code POST /admin/realms/{realm}/switchyard/resync}, which the SPI also prints for a failed dispatch (R-RSY-1, R-SPI-25).
 *
 * @param users    the IDs of users to send as they are now
 * @param sessions the sessions to send as they are now, in both their online and offline form
 * @param revokedTokens the revoked tokens to send if the source still has them (R-RSY-5); absent means none
 * @param events the stored user events to send if the source's event store still holds them (R-RSY-6); absent means none
 * @param adminEvents the stored admin events to send if the source's event store still holds them (R-RSY-6); absent means none
 * @param outbox {@code true} when the proxy asks the extension to write outbox entries for the users and sessions instead of sending them
 *        (R-RSY-11); absent means a send
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record ResyncRequest(List<String> users, List<Session> sessions, @JsonInclude(JsonInclude.Include.NON_NULL) List<RevokedToken> revokedTokens,
        @JsonInclude(JsonInclude.Include.NON_NULL) List<StoredEventRef> events,
        @JsonInclude(JsonInclude.Include.NON_NULL) List<StoredEventRef> adminEvents, @JsonInclude(JsonInclude.Include.NON_NULL) Boolean outbox) {

    public ResyncRequest(List<String> users, List<Session> sessions, List<RevokedToken> revokedTokens, List<StoredEventRef> events,
            List<StoredEventRef> adminEvents) {
        this(users, sessions, revokedTokens, events, adminEvents, null);
    }

    public ResyncRequest(List<String> users, List<Session> sessions) {
        this(users, sessions, null, null, null);
    }

    public ResyncRequest(List<String> users, List<Session> sessions, List<RevokedToken> revokedTokens) {
        this(users, sessions, revokedTokens, null, null);
    }

    /**
     * @param expiresAt epoch milliseconds
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record RevokedToken(String id, Long expiresAt) {
    }

    /**
     * @param userId the session's user, or {@code null} when the source could not find it (R-SPI-21)
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Session(String id, String userId) {
    }
}
