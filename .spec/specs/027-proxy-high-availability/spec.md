# 027 Proxy high availability

Status: idea, a conversation starter; not reviewed.

## Goal

An operator can run several proxy instances for the public traffic, so that the loss or the restart of one instance does not stop the users.
While Switchyard sleeps, and while it records without a queue, the instances are interchangeable.
In the critical phases, the drain and the recording with a queue, the instances act as one: a single sequencer, a single queue and a single hold.
Losing the sequencer still loses the changes it had queued, as a restart of the proxy does today, but the users keep being served.

The single proxy has been raised as a concern in the community's chat (user input).
This narrows `L-4` and lifts the rule that the proxy runs as one instance while Switchyard records (`D-60`, `D-130`, `CA-25`) for the public traffic.
The idea is a step beyond [026](../026-durable-replication/spec.md), whose direct route leaves the proxy with no replication in the steady state.

## The idea to discuss

Split the proxy into roles, run from the same binary and chosen by an option, so operators still get one artifact (`D-128`):

- The data plane routes the public traffic by the mode, the login markers and the freeze rules.
  It holds no queue, so any number of instances run behind a load balancer, and operators scale and restart them like any web tier.
- The control plane serves the management API and the status, runs the drain's state machine, and pushes the desired state, such as the mode, the freeze, the canary rules and the route, to every data-plane instance, which confirms the version it applies.
  A command that needs every instance, such as a cutover, waits for every confirmation, as the switch of the route waits for every node (`R-PRX-114`).
- The sequencer takes the replication batches, numbers, queues and delivers them, and tells the data plane which users and sessions still wait for a change, for the hold.
  It is needed only while replication passes through the proxy: during a drain, on the proxy route, and on Keycloak 26.6.

The control plane and the sequencer run as one instance, outside the public traffic path.
Both are singletons, and the drain's state machine decides on the queue's state, so in one process these are calls, not a protocol between instances.
A restart of that instance pauses the commands, while the data plane keeps serving users with the desired state it last received.
With the direct route in a steady mode, nothing passes through the sequencer, so its restart loses no change ([026](../026-durable-replication/spec.md)).

This needs no leader election, and the data-plane instances need no shared volume; only the control plane keeps the state file.

## Names

The data plane keeps the name **Switchyard proxy**, and the instance that runs the control plane and the sequencer is the **Switchyard controller** (user decision).
The proxy does what operators expect of a proxy, and keeps the name of today's artifact, image and docs.
Operators know a controller, as in Kubernetes, as the place that holds the desired state that others fetch and confirm, and they send it their commands, such as a cutover.
It also orders and delivers the changes, which the architecture guide explains once.
Rejected: coordinator and manager, which say less; sequencer, which names only an internal part; and the railway's yardmaster or signal box, which readers would need to learn (`D-239`).

Questions of the names:

- Every deployment runs the proxy and the controller as separate instances of one image, and the option `role=proxy|controller` has no default, so a deployment always names the role of each instance (user decision).
  Every test and every deployment then uses the same calls between the roles, so a bug in the long poll, the hold or failing open shows in the tests, not first in production; the proxies always update one by one, and the controller always with `Recreate`.
  It costs a small deployment, such as Compose or a single virtual machine, a second container, about one more JVM, which is small next to two Keycloak clusters; the docs for a small deployment change once.
  Rejected: one instance that runs both roles, as the default or as an option, which cannot update without downtime, as two such instances would write the state file at once (`L-33`), which would make operators and the docs handle two topologies and a migration between them, and whose method calls between the roles would leave the calls between instances untested in most tests.
- The nodes send their batches to the controller, so the extension's option becomes `controller-url`, and `proxy-url` is removed in the same release, as Switchyard is in preview (user decision).
  A node that still sets `proxy-url` logs an error at startup that the option is no longer read and names `controller-url`, as for a missing option or a bad encryption key, where the extension stays inactive and Keycloak starts (`R-SPI-16`, `R-CFG-8`); the release notes say so.
  Rejected: refusing to start Keycloak, which the extension does for no other configuration error.
- The controller serves no public traffic, so its regular HTTP port serves the ingestion endpoint for the nodes, the management API for operators, such as `/q/switchyard/cutover`, the status page and the calls of the proxies, each but the status page with the shared secret (user decision).
  Its management port keeps the health checks and the metrics, as each proxy's does, so the probes and the scrape configuration are the same for both roles.
  A proxy's management port then serves only its health checks and metrics, and nothing that needs the shared secret; the operations guide says which port is which, and the internal network still protects the controller's ports, as it protects the management port today.
- The metrics and the spans are renamed where their names no longer fit the role that reports them (user decision).
  Today's names say what they measure, such as `switchyard_queue_*`, `switchyard_delivery_*` and `switchyard_hold_requests_total`, not where they run, so most keep their names and move to the role that measures them: the queue, the spill and the delivery to the controller, the hold and the refused writes to each proxy.
  A metric that both roles report, such as `switchyard_mode`, needs a name for each meaning, for example the mode the controller decided and the version of the desired state each proxy applies; the dashboard and the alerts follow the renames in the same release.

## When the sequencer is lost during a drain

The data plane fails open: it ends the drain early and routes every user to the drained-to cluster, as the operator asked for.
Operators most likely want this, as users keep signing in and the upgrade or the rollback goes on.
What it costs:

- The batches that the sequencer had queued but not delivered are lost in both directions, as on a restart today (`L-4`), and the users and sessions they touched need a resync; a sign-out among them does not hold on the drained-to cluster until then.
- Logins in progress on the drained-from cluster start over.
- Without the hold, a user may reach the drained-to cluster before a change still on its way.
- Nodes that cannot reach the sequencer write outbox entries on Keycloak 26.7 and later (`R-SPI-72`), which the relay sends once a destination answers, and log the resync body on 26.6.

## Questions

- Where is the state that all instances must agree on?
  The mode, the freeze, the canary rules and the readiness of each cluster are small and rarely change; the queue, the `seqId` and the spill are large and change with every batch.
- How does the data plane tell a lost sequencer from a slow one, and how long does it wait before it fails open?
- How does the control plane's desired state reach every data-plane instance, and what does an instance do that starts while the control plane is down?
  The leading idea is a long poll, as in Kubernetes watches or Consul's blocking queries: each instance asks for the desired state with its instance ID and the version it applies, and the control plane answers at once with a newer version, or holds the request until the version changes or a timeout passes.
  The next request acknowledges what the instance applied, so the control plane knows the instances it saw within the timeout and the version of each, which a switch waits for.
  A failed request is retried with a backoff, which is plain polling, so there is no second path to test; it is plain HTTP through an ordinary Service, needs no permissions on the Kubernetes API, and works the same on Compose and virtual machines.
  It is rejected to push to the instances found through a headless Service, whose DNS answers lag and miss a pod that starts between two lookups, or through EndpointSlices, which need permissions and Kubernetes.
  An instance's readiness depends only on having received a desired state, not on reaching the control plane, so that its loss does not take every instance out of the traffic.
  An instance that cannot reach the control plane during a drain acts on its stale state for a bounded time and then fails open to the drained-to cluster.
- The hold asks the controller (user input).
  The proxy first checks the freeze, then routes, then extracts the users' and sessions' IDs from the request, as the single proxy does today; with IDs, it asks the controller whether a batch for these keys is still on its way to the target cluster, and the controller answers at once, or when the batch is delivered.
  The freeze, the mode and the markers come from the desired state, so only the hold needs the controller, and only while it is active: the desired state carries that flag, set during a drain and on the proxy route, so the steady state makes no call.
  During a drain almost every request carries an ID, so each pays one round trip within the cluster, about a millisecond over a connection kept open; the controller holds the answer, not a thread.
  Each call has a timeout, after which the proxy forwards the request, as when the sequencer is lost.
  The batches go from the nodes to the controller, never through a proxy, so the controller sees a batch that arrived before the proxy asks, as the single proxy does today.
  The call holds no lock: it takes the keys and the target cluster and returns an answer, so [017](../017-in-flight-hold/spec.md) can make that answer a lease on the keys, which the proxy releases when the response returns and which expires when a proxy dies, as several proxies can send requests for the same user to both clusters during a drain.
- A new configuration rolls out by restarts.
  The proxies restart one by one, as they hold no queue.
  The controller restarts in a steady mode, where the direct route leaves its queue empty ([026](../026-durable-replication/spec.md)), so it loses nothing and the proxies keep serving with the desired state they last received; a restart during a drain fails open, so the operations guide advises against it.
  Which options a proxy reads itself and which reach it with the desired state, such as the freeze rules, decides which role an operator restarts for a change.
- The controller is replaced with `Recreate`, so the old instance stops before the new one starts, and no two instances write the state file at once, which lifts `L-33` (user input).
  The Kubernetes example replaces the single proxy with a rolling update today, so users are served during the update (`R-K8S-3`); the proxies keep the rolling update and write no state file, and the controller can stop first, as the proxies keep serving with the desired state they last received.
  The controller's state volume then needs only `ReadWriteOnce` instead of today's `ReadWriteMany`, as one pod mounts it at a time, and the proxies need no volume; a highly available controller on the [roadmap](../../roadmap.md#not-scheduled) would need a shared volume again for its election (user input).

## Out of scope

- Instances of different Switchyard versions (`C-2`).
- A third-party data plane, such as Envoy, as an alternative to Switchyard's own proxy: its xDS can push the desired state, and its external processing can run the markers and the hold; a later version may offer it once the roles are split.
- A queue that survives the loss of the sequencer, and a highly available control plane with an election among several instances; the [roadmap](../../roadmap.md#not-scheduled) keeps them for when an operator cannot accept losing the queue during a drain.
- Scaling the sequencer's throughput; the data plane scales with its instances, but the goal is availability.
