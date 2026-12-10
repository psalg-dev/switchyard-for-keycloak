// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.spi.outbox;

import org.keycloak.switchyard.common.ClusterName;

/** Chooses the cluster's outbox by the presence of Keycloak's outbox entity, which 26.7 added (R-SPI-84, D-41). */
public final class Outboxes {

    static final String ENTITY = "org.keycloak.models.jpa.entities.OutboxEntryEntity";

    private Outboxes() {
    }

    public static Outbox of(ClusterName cluster) {
        return of(cluster, Outboxes.class.getClassLoader());
    }

    static Outbox of(ClusterName cluster, ClassLoader loader) {
        try {
            Class.forName(ENTITY, false, loader);
        } catch (ClassNotFoundException | LinkageError e) {
            return NoOutbox.INSTANCE;
        }
        // loaded only where the entity exists, as the SPI compiles against a stub that the JAR leaves out
        return new JpaOutbox(cluster);
    }
}
