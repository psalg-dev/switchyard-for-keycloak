---
section: How it works
clicks: 1
---

# Switchyard: two clusters, one proxy, kept in sync

<div class="sy-hiw-cols">
<HowItWorks />
<div class="sy-hiw-steps">
<div v-if="$clicks < 1" class="sy-hiw-step">

### Your users stay on BLUE

Each cluster has its own database.
The extension in every node reports logins, refreshes and logouts.

</div>
<div v-if="$clicks < 1" class="sy-hiw-step">

### Changes are replayed

Captured changes are replayed on the other cluster in both directions.
GREEN starts on a clone of BLUE's database and catches up from the queue.

</div>
<div v-if="$clicks >= 1" class="sy-hiw-step sy-hiw-green">

### Switch, and the changes flow back

The traffic goes to GREEN, and GREEN's changes flow back to BLUE the same way, so a rollback keeps them.

</div>
</div>
</div>

<!--
Each cluster has its own database. The extension reports logins, refreshes and logouts; by default, the proxy replays them on the other cluster, in both directions.
The extension is a Keycloak provider that each node of both clusters loads.
GREEN starts on a clone, a copy of BLUE's database, and catches up from the queue.
Click for the switch: the traffic goes to GREEN, and GREEN's changes flow back to BLUE the same way, so a rollback keeps them.
Once both clusters are ready, an operator can instead choose direct replication between them; the proxy still routes traffic and coordinates the switch.
-->
