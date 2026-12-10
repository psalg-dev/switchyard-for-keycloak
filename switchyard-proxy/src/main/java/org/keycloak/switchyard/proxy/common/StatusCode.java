// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy.common;

/**
 * The stable codes of the status JSON and of every refusal (R-STA-15, D-175): a script matches a code across releases, never free text.
 * A code serializes as its name; a code is never renamed or reused, and its meaning is documented on the reference page,
 * which a test checks against this enum.
 */
public enum StatusCode {

    /** The cluster's extension and the proxy come from different Switchyard releases. */
    VERSION_MISMATCH(Kind.STATE),
    /** A node's clock differs from the proxy's by more than the tolerance, which refuses a wake and the start of a cutover (R-PRE-17). */
    CLOCK_DIFFERS(Kind.REFUSAL),
    /** The cluster does not answer on its capture endpoint while Switchyard needs it. */
    NOT_READY(Kind.STATE),
    /** The cluster could not apply one or more batches. */
    FAILED_BATCHES(Kind.STATE),
    /** The cluster reports another capture state than the desired one. */
    CAPTURE_DIFFERS(Kind.STATE),
    /** Batches are queued for the cluster. */
    PENDING_BATCHES(Kind.STATE),
    /** The cluster's outbox has entries that wait to be sent (R-STA-8). */
    OUTBOX_PENDING(Kind.STATE),
    /** The cluster's outbox has dead letters, entries that failed for good (R-STA-8). */
    OUTBOX_DEAD_LETTERS(Kind.STATE),
    /** A node of the cluster does not report the desired capture state, or has not reported. */
    NODES_DIFFER(Kind.STATE),
    /** The nodes of a cache cluster of the cluster report different views. */
    SPLIT_VIEW(Kind.STATE),
    /** A switch is draining: logins that began on the drained-from cluster can finish there until the drain's deadline. */
    DRAINING(Kind.STATE),
    /** A drain ended and the closing step sends nothing to the drained-from cluster while it waits to switch. */
    CLOSING(Kind.STATE),
    /** The closing step waits for requests in flight to the drained-from cluster. */
    REQUESTS_IN_FLIGHT(Kind.STATE),

    /** A resync batch came from a cluster that the mode does not route to. */
    RESYNC_WRONG_MODE(Kind.REFUSAL),
    /** The requested mode cannot follow the current one. */
    TRANSITION_NOT_ALLOWED(Kind.REFUSAL),
    /** A cluster does not answer on its capture endpoint. */
    CLUSTER_NOT_READY(Kind.REFUSAL),
    /** A cluster reports the capture state SLEEPING, so a switch would lose changes. */
    CLUSTER_NOT_RECORDING(Kind.REFUSAL),
    /** A member of a reported view of a cluster does not report RECORDING or has not reported. */
    NODE_NOT_RECORDING(Kind.REFUSAL),
    /** The batches queued for the target cluster at the request were not applied within the entry step's 10 seconds. */
    BACKLOG(Kind.REFUSAL),
    /** A batch queued for the target cluster was accepted more than 10 seconds before the request. */
    BACKLOG_TOO_OLD(Kind.REFUSAL),
    /** A target has spilled batches, parked keys or a resync of them in progress, so a switch would lose or reorder changes. */
    BACKLOG_SPILLED(Kind.REFUSAL),
    /** The outbox of a cluster has an entry, a dead letter included, which a cutover and the closing step of a drain wait for (R-PRX-112). */
    OUTBOX_NOT_EMPTY(Kind.REFUSAL),
    /** A cluster's capture record or one of its nodes does not use the proxy route, which a cutover needs (R-PRX-111). */
    ROUTE_NOT_PROXY(Kind.REFUSAL),
    /** The entry step of another cutover request is running. */
    ENTRY_STEP_RUNNING(Kind.REFUSAL),
    /** Another request changed the mode first. */
    MODE_CHANGED_CONCURRENTLY(Kind.REFUSAL),
    /** The capture state cannot change while draining. */
    CAPTURE_CHANGE_WHILE_DRAINING(Kind.REFUSAL),
    /** The direct route needs both clusters ready and every node reaching the other cluster (R-PRX-110). */
    ROUTE_NOT_READY(Kind.REFUSAL),
    /** A queue still holds a batch when the bound of the switch to the direct route ended, so the route stays proxy (R-PRX-114). */
    QUEUE_NOT_EMPTY(Kind.REFUSAL),
    /** A live node does not report the route direct when the bound of the switch ended, so the route stays proxy (R-PRX-114). */
    ROUTE_NOT_CONFIRMED(Kind.REFUSAL),
    /** A choice of the route direct waits for the queues and the nodes, so another choice of the route and a cutover wait (R-PRX-114). */
    ROUTE_CHANGE_RUNNING(Kind.REFUSAL),
    /** A queue cannot be purged while draining. */
    PURGE_WHILE_DRAINING(Kind.REFUSAL),
    /** The queue of the cluster that the mode routes to cannot be purged. */
    PURGE_ROUTED_TARGET(Kind.REFUSAL),
    /** The queue of a ready cluster cannot be purged. */
    PURGE_READY_TARGET(Kind.REFUSAL),
    /** The state file cannot be written, so the proxy keeps the previous state (503). */
    STATE_FILE_NOT_WRITABLE(Kind.REFUSAL),
    /** The queue of the target cluster is full (503). */
    QUEUE_FULL(Kind.REFUSAL),
    /** A write that changes structure, which Switchyard does not replicate, while Switchyard records. */
    STRUCTURAL_FREEZE(Kind.REFUSAL),
    /** A write to the UMA resources, permissions and policies of users, which Switchyard does not replicate, while Switchyard records. */
    UMA_FREEZE(Kind.REFUSAL),
    /** A write that no rule classifies, refused while Switchyard records. */
    UNKNOWN_WRITE(Kind.REFUSAL),
    /** The rules file is invalid or cannot be read, so the reload keeps the rules in use (400). */
    RULES_INVALID(Kind.REFUSAL),
    /** The option of the rules file is not set, so there is nothing to reload. */
    RULES_FILE_NOT_SET(Kind.REFUSAL),

    /** Batches for a cluster failed or were rejected: fix the cause and resync. */
    RESYNC(Kind.ADVICE),
    /** Wake Switchyard before an upgrade. */
    WAKE(Kind.ADVICE),
    /** Purge the queue of a cluster that will not return. */
    PURGE_QUEUE(Kind.ADVICE),
    /** Remove the proxy once Keycloak's login timeout has passed since the sleep. */
    REMOVE_PROXY(Kind.ADVICE),
    /** Clone the database of the serving cluster and start the other cluster on it. */
    CLONE_DATABASE(Kind.ADVICE),
    /** Switch the traffic to the other cluster. */
    SWITCH(Kind.ADVICE),
    /** Put Switchyard to sleep once the rollback is no longer needed. */
    SLEEP(Kind.ADVICE),
    /** End the drain of the switch now. */
    FINISH_SWITCH(Kind.ADVICE),
    /** Return to the cluster that the draining switch left. */
    RETURN(Kind.ADVICE),

    /** The nodes of the clusters use different encryption key IDs. */
    KEY_ID_DIFFERS(Kind.CHECK),
    /** A member of a reported view appears in both clusters. */
    CLUSTERS_SHARE_MEMBER(Kind.CHECK),
    /** A cluster runs a Keycloak minor release that no Switchyard test covers. */
    UNTESTED_VERSION(Kind.CHECK),
    /** An enabled workflow could run twice or not at all across a switch. */
    WORKFLOW_ACROSS_SWITCH(Kind.CHECK),
    /** A realm allows user-managed access, which Switchyard does not replicate. */
    USER_MANAGED_ACCESS(Kind.CHECK),
    /** The proxy counted writes that no rule matches, which it refuses while Switchyard records. */
    UNKNOWN_WRITES(Kind.CHECK),
    /** A node loads a resource provider that Keycloak does not ship and no rule names. */
    CUSTOM_ENDPOINT(Kind.CHECK),
    /** A realm has an SSF stream that delivers by poll. */
    SSF_POLL_STREAM(Kind.CHECK),
    /** Whether a cluster writes outbox entries (Keycloak 26.7 and later) or only logs a change it cannot send; informational. */
    OUTBOX(Kind.CHECK),
    /** The spill directory's free space plus its spill files is below the queue's maximum. */
    SPILL_SPACE_LOW(Kind.CHECK),
    /** A node loads a provider of a wrapped SPI that Keycloak and Switchyard do not ship. */
    CUSTOM_PROVIDER(Kind.CHECK),
    /** An option bypasses a wrapper of the extension. */
    WRAPPER_BYPASSED(Kind.CHECK),
    /** A cluster's database is not PostgreSQL, on which Switchyard's tests run. */
    DATABASE_NOT_TESTED(Kind.CHECK),
    /** A cluster's dispatch timeout does not exceed the proxy's forward timeout. */
    DISPATCH_TIMEOUT_TOO_SHORT(Kind.CHECK),
    /** The preflight endpoint of a ready cluster did not answer with its facts. */
    PREFLIGHT_UNREADABLE(Kind.CHECK);

    /**
     * What a code tells; an advice code names a step the operator can take next, see {@link org.keycloak.switchyard.proxy.Advice} (D-174),
     * and a check code names a preflight check, see {@link org.keycloak.switchyard.proxy.Preflight}; a check also uses the state and refusal codes of the same condition.
     */
    public enum Kind { STATE, REFUSAL, ADVICE, CHECK }

    private final Kind kind;

    StatusCode(Kind kind) {
        this.kind = kind;
    }

    public Kind kind() {
        return kind;
    }
}
