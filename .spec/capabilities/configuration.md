# Configuration

Status: living; moved from the specs 001 to 006, 009, 013, 015, 018 and 67026 (`D-278`).

This is the current contract of the options operators set for the Switchyard extension and the proxy: their names and defaults, how each component validates them and refuses to start or to run without the ones it needs, how they handle the shared secret and the encryption key, the operator's rules file, and the reference of the options.
Its code home is `SwitchyardConfig` in the package `org.keycloak.switchyard.spi` of `switchyard-spi`, which reads the extension's Keycloak SPI options and reports the unknown ones, the provider ID in `Switchyard` and the factories that register it, and `SwitchyardConfig`, the `@ConfigMapping` with the prefix `switchyard`, in the package `org.keycloak.switchyard.proxy.common` of `switchyard-proxy`, with the proxy's check of unknown options and its rules file; [the reference](../../docs/reference.md#options-of-the-extension) lists every option for operators.
It collects the configuration requirements (`R-CFG-*`) of [001](../specs/001-walking-skeleton/spec.md), [002](../specs/002-single-upgrade/spec.md), [003](../specs/003-multi-node/spec.md), [004](../specs/004-operating/spec.md), [005](../specs/005-completeness/spec.md), [006](../specs/006-federated-users/spec.md), [009](../specs/009-hardening/spec.md), [013](../specs/013-completeness/spec.md), [015](../specs/015-security-gaps/spec.md), [018](../specs/018-queue-spill/spec.md), [026](../specs/026-durable-replication/spec.md) and [67026](../specs/67026-context-path/spec.md), as they hold now, with the latest restatement of each.
These specs keep requirements of other capabilities and stay as they are.
A change to these requirements edits this file; a requirement that no longer holds stays here with a note, such as "(withdrawn)" or "(replaced by `R-CFG-n`)", and none of these means it is live.
A **Why** under a requirement holds the decision that shaped it, with its ID, so the ID in the code still resolves.

## Goal

An operator configures each component once, with options named and validated the same way on every start, and a mistake shows at the start, not during an upgrade: a missing secret, a short secret, a bad encryption key, a misspelt or removed option, or an invalid rules file stops the component or switches it off with a line that names the option.
The shared secret and the encryption key never leave the components in a log line, the status or an error response, and the proxy compares the secret in constant time.

Personas: the [administrator](../personas.md#administrator-new-to-switchyard), who sets the options before the first wake and must succeed the first time (`D-128`), the [on-call SRE](../personas.md#on-call-sre), who reads the line that names a wrong option, and the [security reviewer](../personas.md#security-reviewer), who checks how the secret and the key are handled.

## Scope

In scope: the options of the extension and the proxy, their defaults and validation, the refusal to start on a missing, short or unknown option, the handling of the shared secret and the encryption key, the provider ID of the extension, the seams behind which the proxy keeps its state, the operator's rules file and its reload, and the message of a refusal.

Out of scope:

- What the extension does without its secret, cluster name or proxy URL, `R-SPI-16`, which the [capture](capture.md#configuration) holds.
- What each option controls, such as the hold, the drain, the delivery's retries, the trusted proxies, the queue's spill and the status page, which belong to the proxy's behaviour (`R-PRX-*`, `R-DLV-*`, `R-STA-*`).
- The classification of writes by the rules and the body of a refusal (`R-PRX-53` … `R-PRX-60`), which belong to the freeze; this file holds only the rules file and the option of the message.
- The format and the key ID of encrypted items, which [Wire format](wire-format.md) holds (`R-WIRE-*`, `D-97`, `D-108`).
- The `WARN` line for a URL with `http` (`R-LOG-3`), which belongs to the log lines (`R-LOG-*`).
- Quarkus's own options, such as `quarkus.otel.*` for tracing (`D-79`, [observability](observability.md#decisions)).

## Requirements

### Proxy options

- **R-CFG-1** (restated, 009) THE proxy SHALL take as configuration the public and management ports, one base URL per cluster and no management base URL, the shared secret, the forward timeout, the delivery concurrency limit per target, the token request body limit, the initial mode, the trusted proxy addresses (single addresses and CIDR ranges, none by default), the type of the forwarded headers (`R-CFG-15`), the maximum size of the queue per target (`R-CFG-16`), the hold timeout (`2s` by default) and the maximum number of held requests per target (`1000` by default).
  Why no management base URL: the proxy derives a cluster's readiness from the extension's capture report it already reads on each tick, so one request answers both questions, and the option `management-url` is removed; the proxy refuses to start with it and names the replacement (`R-CFG-9`, `D-158`).
  Rejected: a separate readiness request to the extension; keeping `/health/ready` when a management URL is set.
  Revisit: if a load balancer in front of a cluster cannot exclude unready nodes.
- **R-CFG-2** IF the proxy has no shared secret configured, THEN THE PROXY SHALL refuse to start.
- **R-CFG-7** (restated, 009) THE proxy SHALL take as configuration the state directory, which defaults to `data` relative to the proxy's working directory, whether the state file is enabled, which it is by default, the drain time (`R-PRX-42`), the maximum retry time (`R-DLV-5`), the connections' maximum lifetime (`R-PRX-48`) and whether the status page requires the secret (`R-STA-12`), in addition to `R-CFG-1`; THE extension SHALL take the capture refresh interval and no default capture state.
  Why no default capture state: the proxy keeps the desired capture state and sets it on each cluster, so the option was a second source of truth.
- **R-CFG-15** THE proxy SHALL take the type of the forwarded headers, for those it reads from a trusted proxy (`R-PRX-17`) and those it sends (`R-PRX-61`), from the option `switchyard.proxy-headers`, `forwarded` (default) or `xforwarded`, named after Keycloak's `--proxy-headers`, whose value it must match; it replaces `switchyard.trusted-proxy-headers` without an alias, and the proxy SHALL refuse to start with the old option, naming the new one (`R-CFG-9`).
  Why one option: one type for both directions keeps it simple and consistent; whether the proxy reads these headers at all is set by `switchyard.trusted-proxies`, so a proxy that faces the internet lists none, names the peer as the client and still sends the configured type to Keycloak, whose mapping of the type to Quarkus's options `A-71` records (user input).
  Why no alias: Switchyard may still break compatibility in this early phase (user input).
- **R-CFG-16** THE proxy SHALL take `switchyard.queue.memory-size`, the bytes of the batches in memory per target, `64M` by default and accepting values down to `1K`, so tests force the spill with a few batches; and `switchyard.queue.spill-directory`, `spill` relative to its working directory by default; and `switchyard.queue.max-size` SHALL default to `2G`, up from `64M`.
  It offers no way to resize the queue at runtime.
  What the maximum bounds, the memory and the spill files together, is the queue's (`D-233`).
- **R-CFG-6717** THE proxy SHALL take Keycloak's relative path from the path of `switchyard.clusters.blue.url` and `switchyard.clusters.green.url`, without a trailing slash, with `/` when it is empty; IF the two paths differ, or a path has a query, a fragment, a percent-encoded character, a dot segment, an empty segment or a `;`, THEN THE proxy SHALL refuse to start with a message naming the URLs.
  A path of several segments, such as `/apps/my-keycloak`, is allowed.
  Why from the URLs and not a new option: the proxy already sends its deliveries, capture reads, preflight reads and resyncs to these URLs, so they carry the path anyway (`A-6784`), and a second place to set it could disagree with them.
  Why refuse different paths: the proxy forwards a request's path unchanged (`R-PRX-67111`), so a cluster on another path would answer `404` to every request after a switch (`A-6783`).
  Why one bean, `KeycloakRoot` in `….proxy.common`, built once from the two URLs and checked at start, which the rules that read a path take as a parameter (`D-67303`): the URLs already carry the path for the proxy's own calls, and a parameter keeps the rules static and testable without a global.
  Rejected: a static field set at start, as the proxy's tests share one JVM across profiles.

### Extension options

- **R-CFG-3** (restated, 009) THE extension SHALL take as Keycloak SPI options its cluster name (`BLUE` or `GREEN`), the base URL of the proxy's management interface, such as `https://proxy:9000`, to which it adds the path of each endpoint itself, the shared secret, the dispatch timeout, the maximum number of entries in a resync request, and the encryption key, a base64-encoded 256-bit key; it takes no previous key (`D-97`).
  The race guard is always on and has no option (003, `D-31`, in [capture](capture.md#capture-context-and-dispatch)).
  Why the base URL: the endpoints' paths are fixed by Switchyard, and the per-node reports need a second endpoint on the same proxy.
  Why no previous key: the operator rotates the key while Switchyard sleeps with empty queues, when no batch needs the old key (`D-97`, in [wire format](wire-format.md#envelope)).
  What the extension does without the secret, the cluster name or the proxy URL is `R-SPI-16`, in the [capture](capture.md#configuration).
- **R-CFG-6** THE SPI SHALL register both its event listener, as a global listener that receives the events of every realm (`D-27`, in [capture](capture.md#sessions-from-events)), and its apply endpoint under the provider ID `switchyard`.
- **R-CFG-8** IF the SPI has no encryption key configured, or the configured key is not a base64-encoded 256-bit key, THEN THE SPI SHALL capture nothing, reject every inbound batch, and log an `ERROR` line at startup that names the option, as for a missing secret (`C-11`, `CA-18`).
- **R-CFG-17** THE extension SHALL take the options `outbox-send-timeout`, `outbox-max-retry-time` and `direct-apply-window`, and the base URL of the other cluster's apply endpoint, which the direct route needs and its check of `R-PRX-110` reports missing.

### Unknown and removed options

- **R-CFG-9** WHEN the proxy starts with a property `switchyard.*` or an environment variable `SWITCHYARD_*` that maps to no option, THE proxy SHALL refuse to start, naming each unknown option and the closest valid one, and for an option that a release removed or renamed, its replacement.
  How: SmallRye Config refuses an unknown property from a system property or a file without naming a closest one, and lets an unknown variable pass, so the proxy turns off its check with `quarkus.config.mapping.validate-unknown=false`, which keeps Quarkus's warning for unknown `quarkus.*` properties, and checks the names under `switchyard.` that do not come from the environment, and the variables under `SWITCHYARD_`, itself at startup, by edit distance ([009 plan](../specs/009-hardening/plan.md), investigation 4).
- **R-CFG-10** THE extension SHALL report its unknown options `spi-events-listener--switchyard--*`, and name the replacement of a removed one such as `ingestion-url`, as far as Keycloak lets a provider see them; without support, the plan drops this requirement rather than working around it.
  How: Keycloak's `Config.Scope.getPropertyNames()` lists every option of the extension's scope, also those without metadata, from the command line, the environment and `keycloak.conf`, verified in 26.6.4, 26.7.5 and 26.8.2; it omits the legacy form with single dashes, which the extension finds in the root scope's names, so the requirement stays as specified, and the extension logs one `WARN` line per unknown option ([009 plan](../specs/009-hardening/plan.md), investigation 5).

### Secrets and keys

- **R-CFG-4** (restated, 006) THE SYSTEM SHALL compare shared secrets in constant time, and never write them, the encryption keys, `secretData`, `credentialData`, single-use keys, notes, or the details, IP addresses or representations of stored events to logs, status output or error responses (`C-11`).
  A stored identity provider token counts as credential material under this rule (`A-16`).
- **R-CFG-11** WHEN the proxy or the extension starts with a shared secret shorter than 32 bytes in UTF-8, THE component SHALL refuse to start, naming the option and the minimum; the secret is compared as text and never decoded.
  Why 32: enough for a random secret, and the guides' `openssl rand -hex 32` gives 64 characters; each component keeps its own constant, since the secret shares only the number with the encryption key's length.

### State seams

- **R-CFG-5** THE PROXY SHALL keep queued batches behind a `SwitchyardEventStore` interface, `seqId` assignment behind a sequencer interface, and the cutover mode behind a mode store interface that changes the mode only by compare-and-set, each with an in-memory implementation (`C-12`).

### Operator's rules and the refusal's message

- **R-CFG-12** WHERE the operator sets the option of the rules file, THE proxy SHALL read from that YAML file a list of rules, each with a path pattern, optional methods, defaulting to all writes, a category, open or frozen, and for a frozen rule an optional status between `400` and `599`, an optional message, which then replaces the configured message of a refusal (`R-CFG-14`), and an optional media type and body, which the proxy then sends instead of the body of `R-PRX-59`, so a client gets a refusal in its own format, with each `{reference}` in the body replaced by the reference of `R-LOG-8`.
  The file SHALL also hold named responses, each with these fields, which a frozen rule names instead of setting them itself, so several rules share one response; a rule SHALL set either a response's name or its own fields, not both.
  A path pattern matches the normalized path, with `{name}` for one segment and `**` at its end for any rest.
  Why YAML: the proxy's properties, with their indexed keys, suit a list of rules poorly (user decision).
  Why a rule's own response: an operator can answer a client in its own format; without one, the refusal keeps the JSON body that the consoles and scripts parse (user decision).
  Why named responses: the proxy validates a name when it loads the file, while YAML parsers support anchors on objects and merge keys unevenly, and aliases allow a file that expands without bound (user decision); so the file is parsed with `jackson-dataformat-yaml`, with anchors and aliases rejected and a size limit of 1 MiB (`D-194`).
  Rejected: SmallRye Config's YAML, since the rules are a list of objects, not configuration properties (`D-194`).
  Revisit: if operators need to share more than a response between rules (`D-194`).
- **R-CFG-13** WHEN the proxy starts with a rules file that does not parse or holds an invalid rule, such as a rule that names an unknown response or sets both a name and its own fields, THE proxy SHALL not start and SHALL name the rule and the error; WHEN the operator calls the authenticated reload of the management interface, THE proxy SHALL read the file again and use it only if it is valid, otherwise keep the rules it has and answer `400` with the rule and the error.
  WHEN the proxy uses a reloaded rules file, THE proxy SHALL log an `INFO` line that names the rules added, removed or changed.
  WHEN the proxy uses a reloaded rules file, THE proxy SHALL reset the throttling of the warnings about unknown writes (`R-LOG-4`), so the next unknown write of each key is logged at once and the operator sees whether the new rules cover it; the counts of `R-STA-18` are not reset.
  Why an explicit, authenticated reload: a half-saved file never takes effect, as it could when the proxy watched the file; an operator usually changes the rules while Switchyard sleeps and during a window only in an emergency, which the reload serves, because restarting the proxy while Switchyard records loses its queue (`L-4`, user input).
  Why `INFO`: a reload asks nothing of an administrator, and the line shows when and why a rule opened a write that lets the clusters drift (user input).
  The reload answers `RULES_INVALID` and `RULES_FILE_NOT_SET` as codes of their own, so a script can tell a bad file from a missing option (`D-202`, `D-175`).
  Rejected: one code for both (`D-202`).
- **R-CFG-14** THE proxy SHALL take the message of a refusal from the option `switchyard.freeze.message`, defaulting to "This change is paused while Keycloak is being upgraded; try again later or contact your administrator", so an operator can name a contact or a time.
  Where the message goes, and why a refusal's body holds only it and a reference, is the freeze's (`R-PRX-59`, `D-205`).

## Decisions

Decisions that shape no single requirement.
Those that do are under their requirement.

- `D-181` A future idea, not scheduled, splits the shared secret in two: one between the extension and the proxy, for batches, per-node reports, the apply, capture and preflight endpoints and the resync, and one for operators on the proxy's management interface, for the status JSON, cutover, capture changes, purge, the preflight check and clearing the timeline.
  Why: the two have different capabilities: the first lets a holder post batches and per-node reports, though forging or altering an item also needs the encryption key (`TM-1`), while the second switches traffic, puts Switchyard to sleep and drops queued changes; an operator's script or a CI job then never holds the secret that the Keycloak nodes hold, and a Keycloak node never holds one that switches traffic.
  Rejected: one secret as today; OAuth tokens that Keycloak issues, because Keycloak is what is being migrated, so the management calls would depend on the clusters they switch between.
  Revisit: with the security review before the repository is public or when operators ask for separate credentials.

The reference page lists every option of both components, and a unit test per component checks it against the options (`D-159`, `R-CI-19` in [CI and release](ci-and-release.md#ci)).

## Assumptions

- **A-16** A stored identity provider token is credential material: it is copied like `secretData` and never logged (`R-CFG-4`).
- **A-6783** `BLUE` and `GREEN` of one deployment run with the same relative path, as clients reach both on one public URL (`R-CFG-6717`).
- **A-6784** The proxy's calls to Keycloak append their paths to the cluster URL and so already work on a relative path: the deliveries, the capture reads, from which a cluster's readiness comes, the preflight reads and the resyncs (`Deliverer`, `CaptureMonitor`, `Preflight` and `ParkedKeyResync`, checked by the 67026 plan).

## Verification

| Requirements | Verified by |
|---|---|
| `R-CFG-1`, `R-CFG-2` | `ConfigTest`, `SecretTest` (proxy), `TrustedProxiesTest`, `HoldTest`, `RoutingTest` |
| `R-CFG-3`, `R-CFG-8` | `SwitchyardConfigTest` (extension, unit: missing, malformed and short keys, the proxy URL), `ItemCipherTest` (no key in messages), `CaptureIT`, `ApplyIT` |
| `R-CFG-4` | `SecretTest`, `SwitchyardConfigTest`, `ItemCipherTest`, `WireContractTest` (`BatchSummary`), `ShutdownReportTest`, `DispatcherTest` |
| `R-CFG-5` | the store tests, such as `InMemoryEventStoreTest` |
| `R-CFG-6` | `CaptureIT`, `ApplyIT` |
| `R-CFG-7` | `ConfigTest`, `CaptureStateTest`, `ReferencePageTest` (proxy and extension) |
| `R-CFG-9`, `R-CFG-15` | `ConfigTest` (unknown and removed options as properties and as variables, `switchyard.proxy-headers` and the old option refused), `ReferencePageTest` |
| `R-CFG-10`, `R-CFG-11` | `SwitchyardConfigTest`, `ConfigTest`, `SecretTest` |
| `R-CFG-12`, `R-CFG-13` | `WriteRulesTest` (format, validation errors, named responses, anchors refused), `RulesReloadTest` (proxy, Quarkus test: `200`, `400`, `409`, `401`, the `INFO` diff, the throttling reset, a failed start), `ReferencePageTest` |
| `R-CFG-14` | `WriteGateTest` (the configured or the rule's message) |
| `R-CFG-16` | `ConfigTest`, `SpillStartTest` |
| `R-CFG-17` | `SwitchyardConfigTest` |
| `R-CFG-6717`, `A-6783` | `KeycloakRootTest` (equal paths, a trailing slash, no path, several segments, the refusal of different paths naming both options, of a query, a fragment and malformed segments); a start of the proxy with `/auth` and `/my-keycloak`, by hand, refused |
| `A-6784` | `ContextPathTest` (a batch delivered to `/my-keycloak/realms/{realm}/switchyard/apply`, the clusters ready through their capture reads below the path), `ContextPathIT` |

## History

- [001](../specs/001-walking-skeleton/spec.md) added the options of both components, the refusal without a secret, the constant-time comparison, the state seams and the provider ID (`R-CFG-1` to `R-CFG-6`).
- [002](../specs/002-single-upgrade/spec.md) restated `R-CFG-1` with the trusted proxies, the header type and the queue's maximum size, and `R-CFG-3` with the resync's maximum entries.
- [003](../specs/003-multi-node/spec.md) restated `R-CFG-1` with the hold's options, `R-CFG-3` without a switch for the guard (`D-31`), and `R-CFG-4` with single-use keys and notes.
- [004](../specs/004-operating/spec.md) added the state directory and the capture options (`R-CFG-7`).
- [005](../specs/005-completeness/spec.md) restated `R-CFG-4` with stored events.
- [006](../specs/006-federated-users/spec.md) restated `R-CFG-3` and `R-CFG-4` with the encryption key (`D-97`) and added `R-CFG-8`.
- [009](../specs/009-hardening/spec.md) restated `R-CFG-1` without a management URL (`D-158`), `R-CFG-3` with the proxy's base URL and `R-CFG-7` with the drain, retry, connection and status options and without a default capture state, and added the checks of unknown options and of the secret's length (`R-CFG-9` to `R-CFG-11`).
- [013](../specs/013-completeness/spec.md) added `switchyard.proxy-headers` (`R-CFG-15`).
- [015](../specs/015-security-gaps/spec.md) added the rules file, its reload and the refusal's message (`R-CFG-12` to `R-CFG-14`), with `D-194`, `D-202` and `D-205`.
- [018](../specs/018-queue-spill/spec.md) added the spill's options and the queue's new maximum (`R-CFG-16`).
- [026](../specs/026-durable-replication/spec.md) added the extension's options of the outbox and the direct route (`R-CFG-17`).
- [67026](../specs/67026-context-path/spec.md) took Keycloak's relative path from the cluster URLs (`R-CFG-6717`), with `D-67303`, folded in above.
