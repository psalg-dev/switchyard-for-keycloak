# Keeping the documents current

Read this page when a change is user- or operator-visible, and before you finish a task or a feature.
A document that no longer matches the code costs the next reader more than a missing one.

## In the same change

| When your change … | Update | How |
|---|---|---|
| Adds or changes an option, an endpoint, a code, a behaviour, a fix or an upgrade step that users or operators notice | `docs/release-notes/<next version>.md` | Add one line where the [template](release-notes-template.md) says; start the file from the template when it does not exist yet. |
| Adds or changes a trust path, an endpoint, replicated data, a limitation or a mitigation | `docs/threat-model.md` | Add or change the threat; remove threats that no longer apply. Threat IDs (`TM-*`) are never reused; a removed ID stays retired. |
| Leaves a decision that waits for users' experience | `docs/feedback.md` | Add a question phrased for operators and link it to its limitation or roadmap item; remove it once a decision answers it. |
| Changes a fact that a slide states | The slides in `docs/slides/` | Update them in the same commit, as for the release notes. |
| Adds, restates or withdraws a requirement of an area that has a capability file | `.spec/capabilities/<area>.md` | Change the requirement there, never in a frozen feature; a withdrawn one stays with a note. |

## At a feature's last task

Review these against the feature's commits before the feature is accepted, and update what the feature changed:

- the release notes, `README.md`, `docs/prfaq.md` and the slides in `docs/slides/`;
- the architecture and operations guides and `docs/reference.md`;
- the threat model;
- the capability files in `.spec/capabilities/`: fold in the feature's requirements, decisions, verification and history;
- `.spec/known-limitations.md`, `.spec/personas.md` and `.spec/roadmap.md`;
- `docs/feedback.md`;
- the developer guide and `AGENTS.md`.
