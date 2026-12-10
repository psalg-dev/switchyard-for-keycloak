---
theme: default
title: Upgrading Keycloak without downtime, and back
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
deck: Upgrading Keycloak without downtime
---

<SwitchyardLogo class="sy-logo-cover" />

Upgrading Keycloak without downtime, and back

Two clusters, one proxy, and a rollback that keeps your users' changes

<!--
Introduce yourself.
Who in the room has upgraded Keycloak to a new minor version? Who needed a maintenance window for it?
Target time for this talk: 26 minutes, of which the demo takes 5; it fits a slot of 30 to 40 minutes with questions.
-->

---
layout: agenda
section: Agenda
---

# Three acts

<!--
Today: why a Keycloak upgrade needs a window.
The idea: what if both versions ran at once, and how Switchyard keeps them in sync.
The way back: how long a rollback stays open.

***
**By 1:00**
-->

---
layout: section
agenda: true
section: Today
question: Why an upgrade window?
answer: The new version migrates the database
---

# Why an upgrade window?

The new version migrates the database

<!--

***
**By 1:30**
-->

---
section: Today
---

# Today: stop, migrate, and restore a backup to go back

<div class="sy-timeline">

1. **Announce** The maintenance window _days ahead_
2. **Stop** Nobody logs in _the window starts_
3. **Back up** The database _minutes_
4. **Migrate** The new version changes the schema _minutes_
5. **Verify** Then open the doors _your call_
6. **Restore** If it fails: the backup, without the changes since _the way back_

</div>

<!--
A minor or major Keycloak version migrates the database schema at its first start, so the old and the new version cannot share one database.
Rolling updates work between patch releases; for minor and major versions, the cluster stops.
The way back is the backup: every login, password change and new user since then is gone, which is why teams postpone upgrades.
-->

---
layout: statement
section: Today
---

# What if both versions ran at once?

Each on its own database, kept in sync

<!--
Blue-green deployments solve this for stateless applications; Keycloak is not stateless: users, credentials and sessions change with every login.
So two clusters need their users and sessions kept in sync, in both directions, so that either one can serve the next request.
-->

---
section: Today
---

# Instant switch, and back the same way

<div class="sy-compare">
<div>

### Today

- A maintenance window
- A rollback loses changes
- A rollback is final

</div>
<div>

### With Switchyard

- No window, users stay logged in
- A rollback keeps users' changes
- Can switch forward again

</div>
</div>

<!--
With both versions running, the upgrade is a switch of traffic: users stay logged in, and nobody waits for a window.
Going back is the same switch: the new version's changes flow back to the old one, so it stays current.
A rollback is not a downgrade: the old version still runs on its own database.
Keep the rollback open until the new version has seen a full cycle of your traffic, such as the month-end runs.
-->

---
layout: section
agenda: true
section: The idea
question: How do two versions stay in sync?
answer: An extension keeps both clusters in sync
---

# How do two versions stay in sync?

An extension keeps both clusters in sync

<!--

***
**By 5:00**
-->

---
src: ./shared/how-it-works.md
---

---
section: The idea
---

# The extension reports each user change after the commit

<div class="sy-bento">
<div class="sy-tile sy-tile-hero">

### <noto-cookie class="sy-icon" />Sessions

Logins, refreshes and offline sessions, with their IDs, so tokens stay valid on the other cluster.

</div>
<div class="sy-tile sy-tile-wide">

### <noto-bust-in-silhouette class="sy-icon" />Users

User profiles, federation links.

Role, group and organisation memberships.

Recorded user and admin events.

</div>
<div class="sy-tile">

### <noto-key class="sy-icon" />Credentials

Passwords, OTP and passkeys.

</div>
<div class="sy-tile">

### <noto-door class="sy-icon" />Logouts

Ended on both clusters.

</div>
</div>

<!--
The extension is a Keycloak provider in each node of both clusters; it reads what a transaction changed while the transaction runs, and sends it after the commit as one batch, to the proxy by default.
The send has a short timeout and fails open, so a failed send does not stop the login.
Also kept in sync: events, consents, identity provider links, and single-use records such as used action tokens, so a token used on one cluster cannot be replayed on the other.
Not kept in sync: the configuration, which the proxy freezes during the upgrade; more on that in a moment.

***
**By 6:00**
-->

---
section: The idea
---

# The proxy numbers its batches and delivers them in order

<ProxyQueue />

<!--
On the proxy route, Keycloak nodes never number batches; the proxy does, so there is one order across all nodes of a cluster.
The queue holds the batches while GREEN is not running: during the clone and the upgrade, which take minutes to hours; it spills to encrypted files on disk.
The proxy delivers a user's batches one at a time, in order, and only when the target reports ready.
GREEN marks what it applies as coming from its peer, so it never sends it back: no echo loop.
-->

---
section: Challenge
---

# If the queue outgrows memory, spill to disk

<ProxySpill />

<!--
The queue of the cluster that serves no traffic grows for as long as an operator needs to build it, hours for a large database.
Beyond the memory size, the proxy writes the batches to encrypted files, up to a maximum for memory and files together.
Once a batch for a target spills, every later batch for that target follows it until the spill is read back, so memory holds the lowest numbers and no batch passes another.
The files are scratch space, not a store: the proxy deletes them at its start, so they need no format that survives a version and no recovery.
Only the cluster that serves no traffic spills, and the switch waits until its spill is read back.

***
**By 9:00**
-->

---
section: Challenge
---

# Send directly; retry failed sends from an outbox

<div class="sy-cats">
<div>

### Direct route

- Once both clusters are ready, nodes can send to each other
- The proxy still routes traffic and coordinates the switch

</div>
<div>

### Outbox

- Failed sends can wait in the source cluster's database
- A relay thread retries when the destination is ready

</div>
</div>

<div class="sy-note">

The outbox needs Keycloak 26.7 or later; 26.6 logs resync instructions.

</div>

<!--
The proxy route is the default and keeps changes while the other cluster starts.
Once both clusters are ready, the operator can choose direct replication: each node sends to the other cluster without the proxy in the replication path.
The proxy still carries user traffic and, during a switch, the changes too, so its hold can see them.
On Keycloak 26.7 and later, a failed send can be stored in an outbox in the source cluster's database, on either route; a relay thread in each node retries it when the destination is ready.
An entry that keeps failing becomes a dead letter for an administrator to inspect, and a failure to write the outbox is logged for resync.
On 26.6 there is no outbox, so a failed send is logged with resync instructions.
-->

---
section: Challenge
---

# Both clusters must agree, so send state in one order

<div class="sy-bento">
<div class="sy-tile sy-tile-hero">

### <noto-input-numbers class="sy-icon" />One sequencer

The proxy numbers batches on its route

</div>
<div class="sy-tile sy-tile-wide">

### <noto-camera class="sy-icon" />State, not changes

The next batch heals one that went missing

</div>
<div class="sy-tile">

### <noto-locked class="sy-icon" />A row lock

Nodes of one cluster send in commit order

</div>
<div class="sy-tile">

### <noto-hourglass-not-done class="sy-icon" />A hold

A request waits for its own batch

</div>
</div>

<!--
On the proxy route, the proxy is the single sequencer and delivers batches that share a user or a session in order, the others in parallel.
Two nodes of one cluster can commit in one order and reach the proxy in the other: after the commit, the extension locks the user's rows, reads them and sends the batch, so the order at the proxy matches the order of the snapshots.
A batch carries the user's or session's state, not the change, so a later batch repairs whatever an earlier one missed; the price is that the last write wins.
While draining, a refresh can reach GREEN before the batch of its session: the proxy reads the user and the session from the request and holds it until that batch is delivered, at most the hold timeout.
Each wait has a limit; when it runs out, Switchyard lets the request go on, counts it, and a later change or a resync heals it: availability before consistency, but never silently.
-->

---
section: Challenge
---

# During the upgrade, refuse configuration edits

<div class="sy-code-note">

```http {1,2}
PUT /admin/realms/acme/clients/7c1f…
HTTP/1.1 409 Conflict

{"errorMessage": "This change is paused
  while Keycloak is being upgraded; …
  (reference 3f9a2c1d)"}
```

<div class="sy-note">

Rules per Keycloak version decide each admin write.

Unknown endpoints fail closed.

</div>
</div>

<!--
While Switchyard records, the proxy refuses writes to realm settings, clients, roles, groups, organizations, identity providers and flows; users and sessions stay open.
So nobody has to police the freeze: an admin who tries an edit gets a refusal with a reference that the proxy's log explains.
Why at the proxy, not inside Keycloak: Keycloak writes structural data itself during logins, such as a client's registered nodes, so a wrapper inside would break logins; and the proxy sees every request in one place, independent of Keycloak's internals, which change between versions.
Extensions' own endpoints: the operator classifies them in a rules file as open or frozen; unknown writes are refused.
The price: traffic that bypasses the proxy is not checked, so all admin traffic goes through it during the upgrade.
-->

---
section: The idea
clicks: 4
---

# The switch drains for a minute, and users don't notice

<SwitchCycle />

<!--
New logins go to GREEN at once; a login that started on BLUE finishes there, for a minute by default.
A request that depends on a batch still in the queue waits for it, at most the hold timeout, so it finds its session on GREEN.
The proxy refuses a switch to a cluster that is not ready or has a backlog.

***
**By 14:00**
-->

---
section: Demo
---

# Each step of the upgrade is one call to the proxy

<div class="sy-code-note">

```http
POST /q/switchyard/capture   {"state":"RECORDING"}
POST /q/switchyard/preflight
POST /q/switchyard/cutover   {"mode":"GREEN"}
POST /q/switchyard/cutover   {"mode":"BLUE"}
POST /q/switchyard/capture   {"state":"SLEEPING"}
```

<div class="sy-note">

Start recording, check, switch, roll back, and stop recording.

The proxy refuses a switch that is not safe.

</div>
</div>

<!--
All calls go to the proxy's management port, with the shared secret as bearer token; a script or a pipeline runs the upgrade with them.
Recording starts before the clone, so GREEN catches up on everything that changed since.
The preflight check runs again with every request that starts a switch, and the proxy answers 409 with the reason if a cluster is not ready, does not record or has a backlog.
The switch drains for 60 seconds by default; the field drain in the body changes it.
The rollback is the same call with the other cluster; recording stops once the old cluster is gone.
The demo's scripts make exactly these calls.

***
**By 15:00**
-->

---
section: Demo
---

# Demo: a user stays logged in across the switch

1. Log in to the account console on BLUE
2. Start GREEN on a clone, on the new version
3. Run the preflight check, switch to GREEN, and reload
4. Change the user profile on GREEN
5. Roll back to BLUE, and find the change

<!--
Before the talk: start the sandbox with dev/sandbox.sh, and open the account console and Grafana in two tabs.
1. Open http://localhost:8080/realms/switchyard/account/ and log in as alice with password; the logo shows BLUE and its version.
2. Type rebuild-green in the sandbox console; while it starts, show the queue in Grafana; wait for "GREEN is running."
3. Run dev/preflight.sh: all checks pass; run dev/cutover.sh GREEN 5s, then reload the account console: still logged in, the logo shows GREEN.
4. Change the last name and save.
5. Run dev/cutover.sh BLUE 0s, then reload: still logged in on BLUE, with the new last name.
If the demo fails, the next slides show each step.
-->

---
section: Demo
---

# Preparation: the preflight check before the switch

<div class="sy-shot-note">

<div class="sy-shot-pair">

<Screenshot src="screenshots/status-preparation.webp" alt="The status page's preflight check while GREEN catches up: one warning, GREEN not ready, with its next step; BLUE OK, GREEN with 1930 pending batches" />

<Screenshot src="screenshots/status-preflight-passed.webp" alt="The preflight check before the switch: all checks passed; BLUE and GREEN both ready, recording on every node, with no pending batches" />

</div>
<div class="sy-note">

The proxy checks both clusters before every switch.

While GREEN catches up, the check says what is missing and what to do; once it passes, the switch can go.

</div>
</div>

<!--
Only if the live demo failed; skip it otherwise.
The preflight check on the status page while GREEN catches up, from the slides-media run, step 04-status-green-running: GREEN was not ready at its last run, and 1930 batches still wait for it.
Each finding names its next step; here: wait until GREEN answers, then run the check again.
Below, the run the proxy made when the switch was requested, step 06-status-green: all checks passed.
It reads what both clusters and their databases report, and lists what could surprise you during the upgrade.
It refuses a wake or a switch for a node on another Switchyard release or a confirmed clock difference, and a switch for a node that does not record.
On the direct route it also checks the nodes' clocks against each other and needs their apply windows; every other finding is a warning that blocks nothing.
-->

---
section: Demo
---

# Logged in on BLUE, still logged in on GREEN

<div class="sy-shot-note">
<div class="sy-shot-pair">

<Screenshot src="screenshots/account-blue-top.webp" alt="The account console before the switch, logged in as Alice, its badge showing BLUE 26.6.4" />

<Screenshot src="screenshots/account-green-top.webp" alt="The account console after the switch, still logged in as Alice, its badge showing GREEN 26.8.2" />

</div>
<div class="sy-note">

Before the switch, BLUE serves Alice.

After it, GREEN serves the same session, on the new version, without a new login.

</div>
</div>

<!--
Only if the live demo failed; skip it otherwise.
The account console before and after the switch, from the slides-media run, steps 02-account-blue and 05-account-green.
The badge in the corner names the cluster and its version; the reload after the switch reached GREEN with the same cookie.
-->

---
section: Demo
---

# The status page after the switch

<div class="sy-shot-note">

<Screenshot src="screenshots/status-green.webp" alt="The proxy's status page: mode GREEN, overall OK, and the advice that BLUE is ready with no pending batches, so the switch back is possible" />

<div class="sy-note">

GREEN serves, all is OK.

The advice names the next step: BLUE is ready, so the way back is one call.

</div>
</div>

<!--
Only if the live demo failed; skip it otherwise.
The proxy's status page after the switch, from the slides-media run, step 06-status-green.
The advice names the next step with its command; the switch back to BLUE needs no new clone, since GREEN's changes reached BLUE all along.
-->

---
section: Demo
---

# Changed on GREEN, still there on BLUE

<div class="sy-shot-note">
<div class="sy-shot-pair">

<Screenshot src="screenshots/account-green-changed.webp" alt="The account console on GREEN 26.8.2 after Alice changed her last name: the masthead shows Alice Smith" />

<Screenshot src="screenshots/account-blue-again.webp" alt="The account console on BLUE 26.6.4 after the rollback, still logged in, the masthead showing Alice Smith" />

</div>
<div class="sy-note">

Alice changes her last name on GREEN.

After the rollback, BLUE shows it at the top right, in the same session.

</div>
</div>

<!--
Only if the live demo failed; skip it otherwise.
The account console after the change on GREEN and after the rollback, from the slides-media run, steps 07-account-green-changed and 08-account-blue-again.
GREEN's change reached BLUE all along, so the rollback loses nothing; the run checks that BLUE shows the new last name.
-->

---
section: Demo
---

<div class="sy-shot">

<Screenshot bare src="screenshots/replication-lag.webp" alt="Replication lag to GREEN from just before the switch until after the rollback: the 99th percentile at about 25 ms during both switches, and no data while GREEN serves" />

Replication lag stays at about 25 ms, through the switch and back

</div>

<!--
The panel Replication lag from the slides-media run, for the target GREEN, from 30 seconds before the switch.
While GREEN starts, the queue holds what it misses, and the lag rises to a second; the range leaves that out, so the scale shows the switches.
Even the 99th percentile stays at about 25 ms, through both switches.
The gap in the middle is the time GREEN serves: then the changes go to BLUE, not to GREEN.
-->

---
layout: section
agenda: true
section: The way back
question: How long can I roll back?
answer: For days, until the final go
---

# How long can I roll back?

For days, until the final go

<!--

***
**By 21:30**
-->

---
src: ./shared/timeline.md
---

---
section: Fit
---

# What Switchyard asks of you, and what it is not

<div class="sy-cats">
<div>

### <noto-snowflake class="sy-icon" />Frozen by its proxy

- Realm settings
- Clients and roles
- Groups and orgs
- Flows and IdPs

</div>
<div>

### <noto-hammer-and-wrench class="sy-icon" />Needs

- Its extension on both
- A database clone
- All traffic via its proxy
- No direct DB writes

</div>
<div>

### <noto-no-entry class="sy-icon" />Is not

- Multi-region
- Permanent
- Active-active
- A config sync

</div>
</div>

<!--
Frozen: Switchyard syncs users and sessions, not the configuration; the proxy refuses edits to realm settings, clients, roles, groups, organizations, identity providers and flows while it records.
Not synced: user-managed access and workflows.
The proxy is a single instance while Switchyard records, by design.
Needs: the Switchyard extension in each Keycloak of both clusters; GREEN starts from a clone of BLUE's database taken after BLUE records; browsers, applications and admins all go through the proxy; users change through Keycloak, its APIs and its user federations, not directly in the database, and periodic LDAP syncs run only on the active cluster.
Not multi-region: each change reaches the other cluster before the request completes; not permanent: it runs for an upgrade; not active-active: each user is served by one cluster at a time.
Supported: Keycloak 26.6, 26.7 and 26.8, each path tested every night.

***
**By 23:15**
-->

---
layout: agenda
section: Summary
recap: true
---

# Upgrade Keycloak without a window, and keep the way back

<!--
Today: the new version migrates the database, so the cluster stops and a rollback restores a backup.
The idea: two clusters on their own databases, an extension that keeps them in sync, and a proxy that coordinates the switch.
The way back: the same switch, with users' changes kept.

***
**By 24:45**
-->

---
layout: cover
---

<SwitchyardLogo class="sy-logo-end" />

# Try it in the sandbox

<div />

[github.com/ahus1/switchyard-for-keycloak](https://github.com/ahus1/switchyard-for-keycloak#switchyard)

In preview: tell us what breaks and [what you need](https://github.com/ahus1/switchyard-for-keycloak/blob/main/docs/feedback.md).

<!--
The sandbox runs both clusters, the proxy, Prometheus, Grafana and Jaeger on one machine with one command.
The feedback page lists the questions where your experience decides what Switchyard does next.

***
**By 25:15**, end by 26:15
-->
