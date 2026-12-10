# NNN Feature title: technical plan

Status: draft; not reviewed.

This plan implements [spec.md](spec.md) within the rules of the [constitution](../../constitution.md).
Decisions continue at the next free `D-n` of `java .github/scripts/CheckIds.java` and go into [decisions.md](../../decisions.md) once accepted.

## Spec changes

Changes to the spec that writing the plan found, or "none".

## Versions

The libraries and Keycloak versions the feature adds or depends on, or "none".

## Design

How the feature is built, by module (`switchyard-common`, `switchyard-spi`, `switchyard-proxy`): components, data, flows.
Name each class or file that changes, and check each module's boundary against `C-1`.

## Decisions

- **D-n** The decision.
  Why: …
  Alternatives rejected: …
  Revisit: …

A decision that spans requirements or features gets a row in [the decision log](../../decisions.md) once the plan is approved; one that shaped a single requirement moves into that requirement's **Why** in the last task.
A change to the constitution is a `CA-n` in the log.

## Requirement → verification mapping

| Requirement | Verified by |
|---|---|
| `R-AREA-n` | `SomeTest`: what it shows |

Follow [Testing](../../../docs/development/testing.md): add only the tests that the requirements need, and say where each runs.

## Documents to update

The user docs, the release notes, the threat model and the capability files that the feature touches, as [Keeping the documents current](../../../docs/development/keeping-docs-current.md) lists them.

## Risks

- …
