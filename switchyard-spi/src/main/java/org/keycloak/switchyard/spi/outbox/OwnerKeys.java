// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.spi.outbox;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Base64;

/**
 * The owner keys of outbox entries, which name the entity in {@code OWNER_ID} and a session's user in {@code CONTAINER_ID}; both columns
 * hold 64 characters, so a key that does not fit, such as one of a federated user without import, carries a hash of the ID (R-SPI-74, the
 * plan's investigation 4).
 */
public final class OwnerKeys {

    /** The length of {@code OWNER_ID} and {@code CONTAINER_ID}. */
    static final int MAX_LENGTH = 64;

    private OwnerKeys() {
    }

    public static String user(String userId) {
        return key("user", userId);
    }

    /** A session's key, the same for its online and offline row, as the race guard locks both by the ID. */
    public static String session(String sessionId) {
        return key("session", sessionId);
    }

    public static String token(String tokenId) {
        return key("token", tokenId);
    }

    public static String event(String eventId) {
        return key("event", eventId);
    }

    /** A single-use key is always hashed, as it can be long and may carry data of the request. */
    public static String singleUse(String key) {
        return "single-use:" + sha256(key);
    }

    static String key(String prefix, String id) {
        String plain = prefix + ":" + id;
        return plain.length() <= MAX_LENGTH ? plain : prefix + "#" + sha256(id);
    }

    private static String sha256(String value) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
            return Base64.getUrlEncoder().withoutPadding().encodeToString(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
