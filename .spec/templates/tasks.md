# NNN Feature title: tasks

Status: draft; not reviewed.

Tasks implement [plan.md](plan.md) for [spec.md](spec.md), one at a time, in this order.
A task is done when its "Done when" items hold and the checks appropriate to its complexity pass: focused, isolated tests may suffice, while a more complex task may need a full verify.
A task that changes only Markdown passes `dev/ci.sh lint docs`.
At the end of each phase, `./mvnw -B verify` must pass from the repository root, with its runtime reported, before the phase's last task is marked done.
The coordinator then ticks the box, updates the handover, and commits with a first line `NNN T-n: what now holds`.
A task stops with a report when the spec, the plan or a verified fact turns out to be wrong.
A task that depends on Keycloak's internals runs in the main loop; a well-specified task with fast tests may go to a Sonnet sub-agent, which prepares the change and reports.

## Handover

Nothing done yet; next is T-n.

## Phase 1: …

- [ ] **T-n Title.**
  What changes, with the requirements it covers (`R-AREA-n`).
  Done when: the plan's tests for `R-AREA-n` pass.
  Prerequisites: …

- [ ] **T-l The maintainer accepts the feature.**
  The maintainer tries the result, as the audience will see it, and approves it or names what to change; a change becomes a task before this one.
  Done when: the maintainer has approved the feature.
  Prerequisites: all tasks before it.

- [ ] **T-m Fold into the capability files.**
  The requirements of this spec, as added, restated or withdrawn, move into their capability files; each decision that shaped one requirement moves into that requirement's **Why** and leaves the decision log; the PRFAQ, the README, the release notes and the threat model are current (see [Keeping the documents current](../../../docs/development/keeping-docs-current.md)).
  Done when: `java .github/scripts/CheckIds.java` passes, every requirement of the spec is in a capability file, and the spec, plan and tasks are `frozen`.
  Prerequisites: all other tasks.
