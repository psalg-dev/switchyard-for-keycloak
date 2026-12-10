// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.spi.capture;

import org.keycloak.switchyard.common.CaptureRecord;
import org.keycloak.switchyard.common.CaptureState;

/** Sets a dispatcher's capture state for tests outside this package. */
public final class CaptureStates {

    private CaptureStates() {
    }

    public static void recording(Dispatcher dispatcher) {
        dispatcher.capture().update(new CaptureRecord(CaptureState.RECORDING, 0L));
    }
}
