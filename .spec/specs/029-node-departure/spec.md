# 029 Orderly node departure

Status: accepted; frozen.

## Goal

When a Keycloak process shuts down cleanly, the proxy learns that its node has departed instead of waiting for its report to become silent.
An operator can proceed with a cutover or a direct route without a departed node unnecessarily holding it back, while a node whose departure was not received remains visible under the existing rules.

Personas: the administrator new to Switchyard, who prepares a switch, and the on-call SRE, who needs the status and refusals to reflect the nodes that can still make changes.

## Scope

In scope:

- An orderly shutdown message from a configured extension, including a separate Keycloak import process that runs alongside a regular node without joining its cache cluster.
- The proxy's treatment of the departing process, including a restart under the same node name and a departure it cannot confirm.
- A real Keycloak test of shutdown and of the import process, and the Kubernetes example's smoke test.

Out of scope:

- Suppressing capture or reporting in import processes: an import may change data that the extension captures (user input).
- Permitting realm imports during the migration window; the preconditions of `C-14` and `D-213` stay in force.
- A guarantee that a process killed abruptly or a process unable to reach the proxy can report its departure.
- A transactional account of in-flight work, or a guarantee against a report that arrives after its process's departure: the report can temporarily reappear until the existing silent-node and removal rules take effect (user input).
- A change to what Switchyard captures, the direct-route safety checks, or the rules for cache-cluster membership.

## Terms

- **Process**: one running Keycloak instance with the extension, whether it serves requests or runs a command such as an import.
- **Orderly departure**: a message that the extension sends when its process shuts down cleanly, which is an approximate status signal rather than a barrier for in-flight work.

## Requirements

### [Capture](../../capabilities/capture.md)

- **R-CAP-19** WHEN a configured Keycloak process shuts down orderly, THE extension SHALL attempt to notify the proxy of that process's departure, including when the process has no cache cluster.
  The attempt SHALL be bounded and a failure SHALL NOT prevent Keycloak from shutting down.
  Why: an import process can report independently of the serving node and then exit, leaving no shared cache view that can report its departure.
- **R-CAP-20** WHEN the proxy receives an authenticated orderly departure, THE proxy SHALL promptly remove the node report only if it belongs to the departing process, from the status and from the checks that use node reports, without changing the accumulated direct-send totals of `R-STA-34`.
  A node that another live report still names as a member SHALL remain subject to the existing checks for an expected node that has not reported.
- **R-CAP-21** WHEN sending an orderly departure, THE extension SHALL make a bounded best-effort attempt to let in-flight work and earlier node-report requests finish, and SHALL still attempt the departure if they have not finished within that bound.
  Why: node reports are periodic, not a transactional record of work, so the maintainer accepts a departure concurrent with either request rather than requiring an indefinite wait (user input).
  An earlier report may arrive after the departure and temporarily reappear; a later report from another process or the existing silent-node and removal rules address it.
- **R-CAP-22** IF a departure is not received, THEN THE proxy SHALL retain the existing treatment of a node that stops reporting, including the silent-node timeout and removal by the rules of `R-CAP-16` and `R-STA-26`.
  IF a departure has a missing or wrong secret, THEN THE proxy SHALL reject it and change no node report.

## Restated and withdrawn from earlier specs

- **R-CAP-15** (restated) WHEN the proxy receives a per-node report, THE proxy SHALL keep it in memory until a newer one of the node replaces it, an orderly departure removes it (`R-CAP-20`), or the rules of `R-STA-26` remove it, and count a node whose last report is older than two capture refresh intervals as not reporting; IF the report has a missing or wrong secret, THEN it SHALL answer `401` and keep nothing.

## Assumptions

- **A-87** Keycloak calls the extension's shutdown lifecycle for both a serving node and a separate import process.
  Verified by: `NodeDepartureIT` observes both processes report and depart on Keycloak 26.6.4 and 26.8.2, with each import running alongside a serving process while Switchyard sleeps.

## Ideas for the plan

- Use a process identity to prevent a delayed departure from removing a replacement's report, without waiting indefinitely for in-flight requests or retaining tombstones.
- Exercise an import process and a serving node at the same time without treating the import as a member of the serving node's cache cluster.

## Open questions

- None.
