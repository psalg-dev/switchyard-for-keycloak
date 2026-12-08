# Code map

Read this page before a change that touches code you have not worked on, to find the module and package it belongs in.
The [architecture guide](../architecture.md) explains the concepts; this page says where they live.

## Modules and packages

| Module | Package or folder | What it holds |
|---|---|---|
| `switchyard-common` | `org.keycloak.switchyard.common` | The wire contracts: the batch, its header and envelope, one record per item type, and the snapshots they carry. Pure Java, without Keycloak, Quarkus or Vert.x, since both the extension and the proxy use it. |
| `switchyard-spi` | `org.keycloak.switchyard.spi` | The extension's entry: the event listener's factory, the options, the item cipher, the meters in `SwitchyardMetrics` and the wrapping of Keycloak's providers. Keycloak dependencies are `provided`, and only `switchyard-common` is shaded into the JAR. |
| | `….spi.capture` | Capture inside Keycloak's transaction: the request's context, the snapshots read before commit, the race guard's row lock, the dispatch to the proxy after commit, the capture state, the node reports, the resync of failed batches and tracing. |
| | `….spi.user` | The wrapped user provider and federated storage, and the proxies of the user models they return, which record every write. |
| | `….spi.singleuse` | The wrapped single-use object and revoked token providers, and the keys they replicate. |
| | `….spi.events` | The wrapped event store, which mirrors stored events. |
| | `….spi.apply` | The endpoint that applies a peer's batch, and one writer per kind of data, with the echo-loop guard. |
| | `….spi.resync` | The admin endpoint that resends batches Keycloak could not send. |
| | `src/stub/java` | Interfaces of newer Keycloak versions that the extension compiles against and leaves out of its JAR. |
| `switchyard-proxy` | `org.keycloak.switchyard.proxy` | What reads or wires every capability: the management routes, the preflight check, the status response and its advice, the bean producers, the recorder of the lifecycle and the build info meter in `ProxyMetrics`; each capability package registers its own meters in a metrics class, such as `QueueMetrics`. [The proxy's packages](#the-proxys-packages) lists the classes of each package and the imports allowed between them. |
| | `….proxy.common` | What several capabilities use: the options, the HTTP clients, the readiness of the clusters, the sequencer's interface, the bearer secrets, and tracing. |
| | `….proxy.state` | The persisted state, with the facts that several capabilities read, such as whether the first round of capture reports is done, its timeline, and the readiness check that the state is read. |
| | `….proxy.queue` | The queue, its delivery to each cluster in order, and its spill: the indexes, chains and ended futures in `InMemoryEventStore`, the files in `SegmentFiles`, their encryption in `SpillCipher`, a record's plaintext in `SpillPayload`, the directory in `SpillDirectory` and the resync of parked keys in `ParkedKeyResync`. |
| | `….proxy.freeze` | The write gate that enforces the freeze, with the built-in and the operator's rules, and the readiness check that the freeze is decided. |
| | `….proxy.routing` | The public routing and the markers, the trusted `Forwarded` headers, the hold in `RequestHold` that waits on the queue, and the cutover with its check. |
| | `….proxy.ingestion` | The ingestion and the sequencer, and the capture reports of the nodes. |
| `switchyard-e2e` | `src/main/…/e2e` | The container environment of the tests and of the [developer sandbox](../sandbox.md): Keycloak nodes, the proxy, the secrets, and a stub of CIBA's authentication channel. |
| | `src/test/…/e2e` | The end-to-end tests, one class per area, and their helpers ([testing](testing.md)). |
| `switchyard-e2e-providers` | `org.keycloak.switchyard.e2e.providers` | Providers that the tests deploy into Keycloak, such as a user federation without import and a test endpoint. |
| `switchyard-dist` | | The distribution ZIP with the JARs, the examples, the docs and the SBOMs. |

Outside the modules, `dev/` holds the sandbox and the operators' scripts, `examples/` the Compose and Kubernetes examples and, in `examples/metrics/`, the Grafana dashboard, the example alerts and the Prometheus configuration, and `.github/scripts/` the scripts of CI.

## The proxy's packages

The proxy has one package per capability, a package `common` for what several capabilities use, and the root package `org.keycloak.switchyard.proxy` that wires them.
A capability's readiness check sits in its package, and each test sits in the package of the class it tests; the test support that several packages use sits in the root test package.

| Package | Classes | May import |
|---|---|---|
| `common` | `KeycloakPath`, `KeycloakRoot`, `RequestTarget`, `Mode`, `StatusCode`, `QueuedBatch`, `ClusterVersions`, `CacheClusterSummary`, `Sequencer`, `ReadinessMonitor`, `HttpClients`, `SwitchyardConfig`, `UnknownOptions`, `RateLimitedLog`, `BearerAuth`, `BearerCaller`, `Tracing`, `ObservedCapture`, `Blocker` | no other package of the proxy |
| `state` | `StateStore`, `FileStateStore`, `InMemoryStateStore`, `Timeline`, `StateReadiness`, `StateMetrics` | `common` |
| `queue` | `SwitchyardEventStore`, `InMemoryEventStore`, `Deliverer`, `DeliveryWorker`, `FailedBatch`, `SegmentFiles`, `SpillCipher`, `SpillDirectory`, `SpillPayload`, `SpillCorruptException`, `ShutdownReport`, `TargetStats`, `ParkedKeyResync`, `QueueMetrics` | `common`, `state` |
| `freeze` | `WriteGate`, `WriteRules`, `ScimMembersPatch`, `WriteStats`, `OperatorRules`, `FreezeReadiness`, `FreezeMetrics` | `common`, `state` |
| `routing` | `PublicRoutes`, `Routing`, `Markers`, `ForwardedParser`, `TrustedProxies`, `ExtensionPaths`, `RequestHold`, `CutoverCheck`, `CutoverRun`, `Cutover`, `ForcedCutover`, `RoutingReadiness`, `RoutingMetrics` | `common`, `state`, `queue`, `freeze` |
| `ingestion` | `Ingestion`, `InMemorySequencer`, `CaptureMonitor`, `NodeReports`, `IngestionMetrics` | `common`, `state`, `queue`, `freeze`, `routing` |
| the root package | `ManagementRoutes`, `Preflight`, `StatusResponse`, `Advice`, `StateBeans`, `LifecycleRecorder`, `ProxyMetrics` | every package |

The packages are layers in the table's order: each imports only the packages its row lists, which come before it, so no capability imports the root package and the packages have no cycles.
A capability's meters sit in its package's metrics class, which its classes inject to count.
When a package needs a fact that a package after it in the order learns, that package records the fact in the state store, which both read, as `CaptureMonitor` in `ingestion` records the first round of capture reports that `WriteGate` in `freeze` waits for.
`ArchitectureTest` in the proxy's root test package checks these rules as one layered rule, and its message names the importing and the imported class.

When a change needs an import that the table does not allow, ask the maintainer, with the classes and the reason, whether the code moves or the rule changes.
Don't weaken the test, and don't move code only to pass it, without that answer.

## One captured change, end to end

A user who changes a profile field on `BLUE`, followed through the packages; the [architecture guide](../architecture.md#how-a-change-travels) explains each step.

1. `….spi.user`: the user model's proxy records the write in the request's context.
2. `….spi.capture`: before commit, the snapshot reader reads the user and the guard takes the row lock; after commit, the dispatcher sends one batch to the proxy.
3. `….common`: the batch carries the item, encrypted, with its envelope in the clear.
4. `….proxy.ingestion` and `….proxy.queue`: the ingestion gives the batch its sequence number and queues it for `GREEN`; the delivery sends it in order once `GREEN` is ready.
5. `….spi.apply`: `GREEN`'s apply endpoint decrypts the item and the user writer applies it, flagged so it is not captured again.
