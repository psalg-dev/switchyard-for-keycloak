// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.spi.outbox;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;
import org.keycloak.switchyard.common.ClusterName;

class OutboxesTest {

    @Test
    void theEntitysClassChoosesTheOutbox() {
        assertInstanceOf(JpaOutbox.class, Outboxes.of(ClusterName.BLUE));
        // Keycloak 26.6 has no outbox entity
        assertSame(NoOutbox.INSTANCE, Outboxes.of(ClusterName.BLUE, new ClassLoader(null) {
        }));
    }

    @Test
    void anOwnerKeyThatDoesNotFitItsColumnIsHashed() {
        String uuid = "8a7c1e2b-3d4f-4a5b-9c6d-7e8f9a0b1c2d";
        assertEquals("user:" + uuid, OwnerKeys.user(uuid));
        assertEquals("session:" + uuid, OwnerKeys.session(uuid));
        String federated = OwnerKeys.user("f:" + uuid + ":uid=a-rather-long-name,ou=people");
        assertTrue(federated.startsWith("user#"), federated);
        assertEquals(5 + 43, federated.length());
        assertEquals("single-use:".length() + 43, OwnerKeys.singleUse("short").length());
        assertTrue(OwnerKeys.singleUse("x".repeat(500)).length() <= OwnerKeys.MAX_LENGTH);
    }
}
