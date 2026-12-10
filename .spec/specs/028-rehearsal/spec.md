# 028 Rehearsal

Status: idea, a conversation starter; not reviewed.

## Goal

An operator can rehearse a migration on production data before the first switch, without the users noticing.
Switchyard records `BLUE` and delivers to `GREEN` as for a migration, but never switches, and the operator discards `GREEN` afterwards, for the next rehearsal or the real migration.

A rehearsal shows:

- whether `GREEN` migrates and starts on the production data;
- how long the clone, the queue and the drain take;
- whether a session from `BLUE` continues on `GREEN`;
- what the synchronous send adds to each login, measured on the real bytes instead of derived from the counts of the metrics ([011](../011-metrics/spec.md));
- and whom the freeze would stop during the real migration.

Today, a rehearsal in production would freeze structural edits on `BLUE`, which administrators notice, and ends in a switch or in a discarded recording that the procedure does not foresee.

## The idea to discuss

A configuration option of the proxy and the extension, rather than a capture state, so the same commands act differently or are refused:

- The proxy refuses the switch and the cutover, and the hold and the drain only measure.
- `GREEN` captures and sends its changes, such as its testers' logins, as it would after a switch, and `BLUE` receives them but never applies them, so the way back is exercised and measured while `BLUE` stays untouched.
- The freeze refuses nothing, but logs and counts what it would refuse, by rule and caller, so the operator learns ahead of the migration whom the freeze will stop.
- The proxy delivers `BLUE`'s entries to `GREEN`, which applies them.

An option set at start, rather than a state that a command changes, cannot turn a rehearsal into a migration by mistake.

## Questions

- How do testers reach `GREEN`?
  Likely through [canary routing](../012-canary/spec.md), by a cookie or chosen user IDs, as their changes reach `BLUE` only to be discarded.
- How does the status show `GREEN`'s drift from the structural edits on `BLUE` that the freeze let through, for example "3 structural edits since the clone", so testers read a failure on `GREEN` correctly?
- How does the proxy refuse to run when it and the nodes disagree on the option?
- How does the operator reset the proxy's queue and state for the next rehearsal?
- Does the report of the freeze also belong in preflight, which counts unknown writes today (`R-PRE-12`)?

## Cost

- The option in every check of the capture state, the switch and the freeze.
- The same load on Keycloak's requests as recording, since the extension does the same work.
- It touches capture, routing, the freeze, the status, preflight and the docs.

## Replaces

The roadmap's idea of a `SIMULATING` capture state, in which the proxy accepted and discarded the batches.
A rehearsal measures the same sends on real deliveries, and also shows a session continuing on `GREEN`.
