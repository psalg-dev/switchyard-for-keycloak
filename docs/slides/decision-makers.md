---
theme: default
title: Keycloak upgrades without downtime and with a real rollback
colorSchema: auto
aspectRatio: 16/9
canvasWidth: 1280
fonts:
  provider: none
  sans: Barlow
  serif: Barlow Condensed
  mono: JetBrains Mono
mdc: true
addons:
  - "@/brand"
layout: cover
deck: Keycloak upgrades without downtime and with a real rollback
---

<SwitchyardLogo class="sy-logo-cover" />

Keycloak upgrades without downtime and with a real rollback

For those who approve Keycloak upgrades and their risks

<!--
Introduce yourself.
Switchyard is a community project for Keycloak, the open source identity and access management server that your applications use for logins.
Target time for this deck: 13 minutes; it fits a slot of 10 to 20 minutes, with the rest for questions.
-->

---
section: The answer
layout: statement
---

# Switchyard makes a Keycloak&nbsp;upgrade less risky

No maintenance window, and rollback keeps users and sessions

<!--
This is the answer; the rest of the deck gives the three reasons for it.
Today, a minor or major Keycloak upgrade needs a maintenance window, and a rollback restores a backup and loses everything since.
With Switchyard, the upgrade is a switch of traffic between two clusters, and the rollback is the same switch back.

***
**By 0:30**
-->

---
layout: agenda
section: Agenda
---

# Three areas to assess

<!--
Risk: is an upgrade with Switchyard safer than today's?
Effort: what does it take, and who decides when?
Fit: does it fit your deployment, and what does it not do?

***
**By 1:30**
-->

---
section: Risk
agenda: true
question: Is it safer than today’s upgrade?
answer: No downtime, and rollback keeps users and sessions
---

# Today, a failed upgrade costs a restore and your users' data

<div class="sy-compare">
<div>

### Today

- An announced maintenance window
- Nobody logs in while Keycloak is down
- A rollback restores a backup
- Changes since the backup are lost

</div>
<div>

### With Switchyard

- No maintenance window
- Users stay logged in
- A rollback is one call, for days
- Changes on the new version stay

</div>
</div>

<!--
Today: a minor or major Keycloak version migrates the database schema, so the old and the new version cannot run side by side, and the upgrade needs downtime.
If the new version misbehaves, the way back is a restore of the backup: logins, password changes and new users since then are gone.
With Switchyard, the old version keeps running on its own database until you decide it is no longer needed, and the changes made on the new version flow back to it.
A rollback is not a downgrade: it switches the traffic back to the old cluster, which still runs the old version.
If asked about Keycloak's rolling updates: between patch releases, they may be enough; minor and major versions migrate the schema, so they need a second cluster.

***
**By 2:00**
-->

---
src: ./shared/how-it-works.md
---

---
src: ./shared/timeline.md
section: Effort
agenda: true
question: What does it take, and when?
answer: Prepare at your pace, switch in an instant
---

---
section: Effort
---

# Your pipeline can run each step

<div class="sy-shot-note">
<div>

<Screenshot src="screenshots/status-preflight-passed.webp" alt="The status page's preflight check before the switch: all checks passed; BLUE and GREEN both ready, recording on every node, with no pending batches" />

```text
POST /q/switchyard/cutover   {"mode":"GREEN"}
POST /q/switchyard/cutover   {"mode":"BLUE"}
```

</div>
<div class="sy-note">

The proxy checks both clusters before each step and refuses a step that would fail.

One call switches, one call rolls back.

The status page, metrics and alerts show progress and problems.

</div>
</div>

<!--
Effort is not only time; it is also how much of the upgrade a person has to do by hand.
The preflight check reads what both clusters and their databases report, before every wake and every switch; it refuses a switch to a cluster that is not ready or does not record every change, and warns about what could surprise you, as on this status page.
The switch and the rollback are calls to the proxy's management API, secured by a shared secret, so the same pipeline or runbook that deploys Keycloak today can run them.
The status page and the status JSON show where the upgrade stands; the metrics come with a Grafana dashboard and example alerts, such as for replication lag.
The steps stay the team's decision: the go for the switch and the final go are calls a person or an approval in the pipeline makes.
-->

---
section: Fit
agenda: true
question: Does it fit your deployment?
answer: Keycloak 26.6 to 26.8, with a settings freeze
---

# It fits upgrades between Keycloak 26.6, 26.7 and 26.8

<div class="sy-cats">
<div>

### Fits

- Version upgrades
- Database moves
- Platform moves

</div>
<div>

### Needs

- A settings freeze
- A database each
- One proxy

</div>
<div>

### Is not

- Multi-region
- Permanent
- Active-active

</div>
</div>

<div class="sy-note">

Frozen by Switchyard's proxy, which refuses the edits: realm settings, clients, roles and the rest of the configuration.\
Not synced: user-managed access and workflows.

</div>

<!--
Supported: upgrades between Keycloak 26.6, 26.7 and 26.8, and between 26.8 patch releases.
Version upgrades: minor and major Keycloak versions; the same switch moves Keycloak to a new database version, another database host or another platform.
A database each: each cluster runs on its own database; the new one starts on a clone of the old one.
Changes made directly in the database, rather than through Keycloak, reach the other cluster only with a resync.
The freeze: during the upgrade, realm settings, clients, client scopes, roles, groups, organizations, identity providers and authentication flows must not change, as Switchyard syncs users and sessions, not the configuration; the proxy refuses such edits, so the team does not have to police the freeze.
The proxy is a single point of failure for public traffic during the upgrade, by design; it runs as one instance while Switchyard records.
A restart loses changes queued for the other cluster; on the optional direct route, an empty proxy queue has no changes to lose, but public traffic still stops until the proxy returns.
On Keycloak 26.7 and later, a failed send can be retried from the cluster's outbox; on 26.6, the extension logs how to resync.
Switchyard is not multi-region: each change reaches the other cluster before the request completes, so the latency between regions would slow every login.
It is not permanent: it runs for an upgrade, as the freeze is too restrictive for longer; and it is not active-active, as each user and session is served by one cluster at a time.
The README's Limitations section lists these; the operations guide lists all of them.

***
**By 6:30**
-->

---
section: Evidence
---

# Each supported upgrade path is tested every night

<div class="sy-bento">
<div class="sy-tile sy-tile-hero">

### Tested end-to-end

- 26.6 to 26.8
- 26.6 to 26.7
- 26.7 to 26.8
- 26.8.0 to 26.8.2

</div>
<div class="sy-tile sy-tile-wide">

### Kept in sync

Users, sessions and events

</div>
<div class="sy-tile">

### Status

Preview releases

</div>
<div class="sy-tile">

### Open source

Apache 2.0

</div>
</div>

<!--
Every night, the CI tests each path from the version the old cluster runs to the version the new one runs; the exact versions are 26.6.4, 26.7.5, 26.8.0 and 26.8.2, and the release notes list them for each release.
Users include those of a user federation, such as LDAP, with their credentials, roles, groups, organizations, consents and identity provider links; sessions include offline sessions and logouts.
Single-use records, such as used action tokens, are kept in sync too, so a token used on one cluster cannot be replayed on the other.
Status: Switchyard is under active development, and its first releases go to preview users; it is not yet meant for production.
Open source: the code is under the Apache License 2.0; Switchyard is a separate project from Keycloak, and the Keycloak project does not ship it.
Between upgrades it sleeps: install it once; it costs nothing until you wake it for the next upgrade.

***
**By 9:00**
-->

---
layout: agenda
section: Summary
recap: true
---

# Switchyard makes a Keycloak&nbsp;upgrade less risky

<!--
Back to the answer from the start, with the three arguments that carry it.
Risk: no maintenance window, and a rollback keeps what users changed on the new version.
Effort: the team prepares while users keep working in their applications; the switch is instant, and the rollback stays open for days.
Fit: Keycloak 26.6, 26.7 and 26.8, with a freeze on the configuration while both clusters run.
And each upgrade path is tested every night.

***
**By 11:00**
-->

---
layout: cover
---

<SwitchyardLogo class="sy-logo-end" />

# Rehearse an upgrade in your test environment

<div />

Start with the sandbox: [github.com/ahus1/switchyard-for-keycloak](https://github.com/ahus1/switchyard-for-keycloak#switchyard)

In preview: tell us what breaks and [what you need](https://github.com/ahus1/switchyard-for-keycloak/blob/main/docs/feedback.md).

<!--
The ask: let your team rehearse one upgrade with Switchyard in a test environment, with your own realms and upgrade path.
The sandbox runs both clusters and the proxy on one machine; the operations guide has the checklist for a test environment.
The feedback page lists the questions where your experience decides what Switchyard does next.

***
**By 11:30**, end by 12:30
-->
