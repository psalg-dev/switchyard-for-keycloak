# Recipe: a new requirement or decision

Read this page before you add, restate or withdraw a requirement, a decision, an assumption, a limitation or a follow-up.
[CONTRIBUTING.md](../../../CONTRIBUTING.md#how-a-change-flows) explains the flow from spec to plan to tasks.

The [templates](../../../.spec/templates/) hold the skeletons of a feature's `spec.md`, `plan.md` and `tasks.md` and of a capability file; copy them into the new place and fill them in.

1. **Next ID**: run `java .github/scripts/CheckIds.java`; it prints the next free number of each prefix, counting retired and withdrawn IDs, which are never reused.
2. **Where it goes**:
   - a requirement (`R-*`) and an assumption (`A-*`) into the feature's `spec.md`, as an EARS sentence for a requirement;
   - a decision (`D-*`) into the feature's `plan.md` and, once the plan is approved, into [`.spec/decisions.md`](../../../.spec/decisions.md) with why, the alternatives rejected and when to revisit it; the feature's last task then folds a decision that shaped one requirement into that requirement's text in the capability file (step 8), and removes its row from the log, so the log keeps the decisions that span capabilities;
   - a deviation from an approved plan (`DV-*`) and a constitution amendment (`CA-*`) into the decision log;
   - a limitation (`L-*`) into [`.spec/known-limitations.md`](../../../.spec/known-limitations.md), a needed change in Keycloak (`KF-*`) into [`.spec/keycloak-follow-ups.md`](../../../.spec/keycloak-follow-ups.md), and a threat (`TM-*`) into the [threat model](../../threat-model.md).
3. **Restating or withdrawing** a requirement of an accepted spec: leave the accepted spec as it is, and list the requirement in the new spec's section "Restated and withdrawn from earlier specs", with `(restated)` and its new text, or `(withdrawn)` and the reason; the feature's last task then applies it to the capability file of its area, if there is one (step 8).
4. **Superseding** a decision: add the new decision, append "Superseded by" with its ID to the old one, and move the old one to the section Superseded, where it stays.
   A decision that only schedules or orders work moves there too once the work is delivered, with a note naming the spec that delivered it.
   A constitution amendment stays where it is once the constitution states its rule, as it records why the rule changed.
5. **Tests**: the plan maps each requirement to the test that verifies it.
6. **Tasks**: a feature's `tasks.md` ends with the task that reviews the living documents against the feature's commits; the coordinator keeps its handover current.
7. **Checks**: `CheckIds.java` fails on an ID defined twice in one group, on an ID in the rendered text of a user doc, and on a task list whose status does not match its boxes.
8. **Capabilities**: an area that has a file under [`.spec/capabilities/`](../../../.spec/capabilities/) has its current requirements there, and the specs of its features are `frozen`; change a requirement in the capability file, never in a frozen spec, and give a requirement that no longer holds a note such as `(withdrawn)` or `(replaced by R-X)` and keep it, so its ID still resolves.
   A new feature in such an area adds its requirements to its own spec as a delta, and its last task folds them into the capability file; `CheckIds.java` fails on a frozen spec that names no capability file or defines a requirement that the file does not (`D-278`).
