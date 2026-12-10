<!-- Switchyard in one picture: the proxy sends traffic to the active cluster and, by default, replays its changes on the other (D-251).
     The slide's click is the switch: GREEN becomes active and the changes flow back to BLUE; the slide sets clicks: 1.
     The queue stays out of this overview, so the slide that numbers the batches introduces it. -->
<script setup lang="ts">
import { computed } from 'vue'
import { useSlideContext } from '@slidev/client'

const { $clicks } = useSlideContext()
const green = computed(() => $clicks.value >= 1)
// a line from a to b, drawn from b to a once GREEN is active, so its arrow and its flow turn around
const seg = (a: string, b: string, fwd: boolean) => fwd ? `M${a} L${b}` : `M${b} L${a}`
</script>

<template>
  <svg class="sy-hiw" viewBox="-4 -4 808 552" role="img" aria-label="Browsers and applications reach the Switchyard proxy, which sends their traffic to BLUE, the current version, and replays BLUE's changes on GREEN, the new version on a clone. After the switch, it sends the traffic to GREEN and replays GREEN's changes on BLUE">
    <defs>
      <marker id="sy-hiw-arrow" viewBox="0 0 10 10" refX="9" refY="5" markerWidth="7" markerHeight="7" orient="auto"><path d="M0,0 L10,5 L0,10 z" class="head" /></marker>
    </defs>
    <rect class="box" x="290" y="0" width="220" height="84" rx="14" /><text x="400" y="36">Browsers and</text><text x="400" y="68">applications</text>
    <line class="line" x1="400" y1="84" x2="400" y2="136" />
    <rect class="box" x="290" y="140" width="220" height="400" rx="14" /><text class="name" x="400" y="190">Switchyard</text><text class="name" x="400" y="222">proxy</text>
    <text class="small" x="400" y="430">replays changes</text><text class="small" x="400" y="458">on the other cluster</text><text class="small" x="400" y="486">by default</text>
    <path class="line" :class="{ off: green }" d="M290,270 L180,270" /><text class="lbl" x="235" y="256">traffic</text>
    <path class="line" :class="{ off: !green }" d="M510,270 L620,270" /><text class="lbl" x="565" y="256">traffic</text>
    <path class="line flow" :d="seg('160,370', '640,370', !green)" /><text class="lbl" x="225" y="356">changes</text><text class="lbl" x="575" y="356">changes</text>
    <g class="cluster blue" :class="{ on: !green }"><rect x="0" y="140" width="180" height="400" rx="14" /><text class="name" x="90" y="190">BLUE</text><text class="small" x="90" y="222">current version</text>
      <rect class="node" x="15" y="310" width="150" height="120" rx="8" /><text x="90" y="372">Keycloak</text><text class="small lbl" x="90" y="405">with extension</text></g>
    <g class="cluster green" :class="{ on: green }"><rect x="620" y="140" width="180" height="400" rx="14" /><text class="name" x="710" y="190">GREEN</text><text class="small" x="710" y="222">new version,</text><text class="small" x="710" y="250">on a clone</text>
      <rect class="node" x="635" y="310" width="150" height="120" rx="8" /><text x="710" y="372">Keycloak</text><text class="small lbl" x="710" y="405">with extension</text></g>
  </svg>
</template>

<style scoped>
.sy-hiw { display: block; width: 100%; max-height: 24rem; margin-top: 0.6rem; font-family: inherit; }
.sy-hiw text { fill: var(--sy-text); font-size: 26px; text-anchor: middle; }
.sy-hiw .small { font-size: 23px; fill: var(--sy-muted); }
.sy-hiw .lbl { font-size: 21px; }
.sy-hiw .tiny { font-size: 19px; fill: var(--sy-muted); }
.sy-hiw .name { font-size: 28px; font-weight: 600; }
.sy-hiw .line { stroke: var(--sy-text); stroke-width: 2.5; fill: none; marker-end: url(#sy-hiw-arrow); transition: stroke 0.4s; }
.sy-hiw .line.off { stroke: var(--sy-rule); marker-end: none; }
.sy-hiw .flow { stroke-dasharray: 10 8; animation: sy-flow 0.9s linear infinite; }
@keyframes sy-flow { from { stroke-dashoffset: 18; } to { stroke-dashoffset: 0; } }
@media (prefers-reduced-motion: reduce) { .sy-hiw .flow { animation: none; } }
.sy-hiw .head { fill: var(--sy-text); }
.sy-hiw .box { fill: var(--sy-code-bg); stroke: var(--sy-muted); stroke-width: 2; }
.sy-hiw .node { fill: var(--sy-bg); stroke: var(--sy-muted); stroke-width: 2; }
.sy-hiw .slot { fill: var(--sy-bg); stroke: var(--sy-text); stroke-width: 2; }
.sy-hiw .db { fill: var(--sy-bg); stroke: var(--sy-muted); stroke-width: 2; }
.sy-hiw .cluster { opacity: 0.5; transition: opacity 0.4s; }
.sy-hiw .cluster.on { opacity: 1; }
.sy-hiw .cluster > rect:first-child { stroke-width: 2.5; transition: stroke-width 0.4s; }
.sy-hiw .cluster.on > rect:first-child { stroke-width: 6; }
.sy-hiw .blue > rect:first-child { fill: var(--sy-blue-tint); stroke: var(--sy-blue); }
.sy-hiw .blue > text.name { fill: var(--sy-link); }
.sy-hiw .green > rect:first-child { fill: var(--sy-green-tint); stroke: var(--sy-green-stroke); }
.sy-hiw .green > text.name { fill: var(--sy-heading); }
</style>
