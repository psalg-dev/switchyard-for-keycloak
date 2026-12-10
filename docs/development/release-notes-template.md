<!-- markdownlint-disable-file MD041 -- the release's title comes from GitHub, so the notes start with their sections, as in docs/release-notes/ -->
<!--
Template for docs/release-notes/<version>.md (R-REL-8).
Copy it when the first change of a new release needs a line, and remove these comments only where they no longer help; GitHub hides them in the release's body.
Write for operators: what changes for them and what they do, one sentence per line, and link the guide that holds the rest as ../operations.md#section, which the release workflow turns into a link to the repository.
Leave out IDs of the specs, such as R-* or D-*; readers of a release don't know them.
-->

## Highlights

<!--
Three to five items a first-time reader decides on, each in the order why, what, how:
the bold title and the first sentence say why it matters, the value for users or operators, such as less downtime, less risk or less work;
the next sentence says what they observe, the behaviour that delivers it;
the last says how they start, with a link to the guide.
A capability alone ("can now ...") hides both the value and the behaviour.
-->

- **The value, as a title:** Why it matters to users or operators.
  What they observe that delivers it.
  How they start, see [the guide](../operations.md).

## Upgrading

<!--
Every release has this section.
Keep the first sentence while no change needs an action; otherwise replace it with "Do this before you upgrade:" and list each action.
Below "Good to know", list what changes for scripts, dashboards or settings without blocking an upgrade.
-->

No action is needed: upgrade Switchyard while it sleeps, as the [operations guide](../operations.md#upgrade-switchyard) describes.

Good to know:

- What changes for a script, a dashboard or a setting, and what to do about it.

## Security

<!--
Only in a release that fixes a vulnerability of Switchyard, or a known vulnerability of a bundled dependency that affects Switchyard; otherwise remove the section.
Changes of the security posture, such as a new trust path, go under Details, for security reviewers.
-->

- **GHSA-xxxx-xxxx-xxxx** (CVE-YYYY-NNNNN, severity): the impact in one sentence; affects versions x.y.z to x.y.z; see the [advisory](https://github.com/ahus1/switchyard-for-keycloak/security/advisories).

## Details

Each group says what changes for you; the linked guides hold the full behaviour, the refusal codes and the status fields.

<!--
Group each line by the persona it concerns (Progressive Disclosure), and remove empty groups.
Say what changes and what the reader does, then link the guide; leave the fine print to the guide.
-->

### For administrators

- What changes when installing, configuring or running an upgrade, see [the guide](../operations.md).

### For on-call SREs

- What the status, the verdicts, the refusals, the metrics or the alerts now show, and what to do about it.

### For security reviewers

- A new trust path, endpoint, stored data or default, see the [threat model](../threat-model.md).

### For application owners

- What applications and their users may notice, see [the page for application owners](../applications.md).

## Fixes

<!--
What was wrong, as users or operators saw it, and what happens now.
-->

- What failed before, and what happens now.

## Known issues

<!--
What happens, when, and what to do; link the known limitations for the rest.
-->

- The [known limitations](https://github.com/ahus1/switchyard-for-keycloak/blob/main/.spec/known-limitations.md) list the rest.
