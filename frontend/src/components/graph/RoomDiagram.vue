<script setup lang="ts">
import { computed, onMounted, onUnmounted, ref, shallowRef, watch } from 'vue'
import { colours, prefixed, type Graph, type GraphNode } from '../../api/staGraph'
import { layout } from './layout'

const props = defineProps<{ graph: Graph; room: string; selected: string; expanded: Set<string> }>()
const emit = defineEmits<{ select: [node: GraphNode] }>()
const diagram = shallowRef(layout(props.graph, props.room))
const groups = computed(() => new Set(props.graph.nodes.filter(n => n.group).map(n => n.uri)))
const opening = ref(true)
const interval = 2600 / Math.max(1, ...diagram.value.nodes.map(n => n.hop))
const timer = window.setTimeout(() => { opening.value = false }, 3100)
onUnmounted(() => window.clearTimeout(timer))
const camera = ref(diagram.value.bounds)
const viewBox = computed(() => {
  const { x, y, width, height } = camera.value
  return [x, y, width, height].join(' ')
})
const svg = ref<SVGSVGElement>()
onMounted(() => {
  const { width, height } = svg.value!.getBoundingClientRect()
  const scale = Math.max(12.01 / 13, Math.min(width / camera.value.width, height / camera.value.height))
  camera.value = { x: -width / (2 * scale), y: -height / (2 * scale), width: width / scale, height: height / scale }
})

const hover = ref<string>()
const chosen = ref(false)
const focus = computed(() => hover.value ?? (chosen.value ? props.selected : undefined))
const neighbours = computed(() => {
  const adjacent = new Set([focus.value])
  for (const edge of diagram.value.edges) {
    if (edge.s === focus.value) adjacent.add(edge.o)
    if (edge.o === focus.value) adjacent.add(edge.s)
  }
  return adjacent
})
function select(node: GraphNode) {
  if (!node.group) chosen.value = true
  emit('select', node)
}
function edgeStyle(edge: Edge) {
  const lit = edge.s === focus.value || edge.o === focus.value
  return { cross: edge.label.startsWith('citylink:'), type: edge.label === 'rdf:type', lit, dim: !!focus.value && !lit }
}
const tooltip = ref<{ text: string; x: number; y: number }>()
watch(() => props.graph, graph => {
  diagram.value = layout(graph, props.room, diagram.value)
  tooltip.value = undefined
})

function fit() { camera.value = diagram.value.bounds }
function zoom(factor: number, event?: WheelEvent) {
  const { x, y, width, height } = camera.value
  const ratio = diagram.value.bounds.width / width
  const scale = ratio / Math.min(30, Math.max(.2, ratio * factor))
  const matrix = svg.value?.getScreenCTM()
  const anchor = event && matrix
    ? new DOMPoint(event.clientX, event.clientY).matrixTransform(matrix.inverse())
    : { x: x + width / 2, y: y + height / 2 }
  camera.value = {
    x: anchor.x + (x - anchor.x) * scale, y: anchor.y + (y - anchor.y) * scale,
    width: width * scale, height: height * scale,
  }
}
let drag: { id: number; x: number; y: number; start: typeof camera.value } | undefined
function startPan(e: PointerEvent) {
  if (e.button === 0 && e.isPrimary) drag = { id: e.pointerId, x: e.clientX, y: e.clientY, start: camera.value }
}
function pan(e: PointerEvent) {
  const canvas = svg.value
  if (!canvas || drag?.id !== e.pointerId) return
  const dx = e.clientX - drag.x, dy = e.clientY - drag.y
  if (Math.hypot(dx, dy) < 4 && !canvas.hasPointerCapture(e.pointerId)) return
  canvas.setPointerCapture(e.pointerId)
  tooltip.value = undefined
  const scale = canvas.getScreenCTM()!.a
  camera.value = { ...drag.start, x: drag.start.x - dx / scale, y: drag.start.y - dy / scale }
}
type Edge = (typeof diagram.value.edges)[number]
function triple(edge: Edge) {
  if (groups.value.has(edge.s) || groups.value.has(edge.o)) return
  return [edge.s, edge.p, edge.o].map(prefixed).join(' ')
}
function show(edge: Edge, e: MouseEvent | FocusEvent) {
  const text = triple(edge)
  if (!text || drag) return
  const box = (e.currentTarget as SVGElement).getBoundingClientRect()
  const x = e instanceof MouseEvent ? e.clientX : box.left + box.width / 2
  const y = e instanceof MouseEvent ? e.clientY : box.top + box.height / 2
  tooltip.value = { text, x: Math.max(10, Math.min(x - 240, innerWidth - 490)), y }
}
</script>

<template>
  <section class="diagram" :class="{ opening }">
    <svg ref="svg" :viewBox="viewBox" aria-label="RDF" role="group"
      @wheel.prevent="zoom(Math.exp(-$event.deltaY * .0015), $event)"
      @pointerdown="startPan" @pointermove="pan" @pointerup="drag = undefined"
      @pointercancel="drag = undefined" @pointerleave="drag = undefined">
      <defs>
        <marker id="arrow" viewBox="0 0 8 8" refX="7" refY="4" markerWidth="6" markerHeight="6" orient="auto">
          <path d="M0 0L8 4L0 8Z" fill="#a3abb7" />
        </marker>
      </defs>
      <g v-for="type in [false, true]" :key="String(type)" :class="{ 'class-links': type }">
        <path v-for="edge in diagram.edges.filter(e => (e.label === 'rdf:type') === type)" :key="edge.id" :d="edge.path" class="line"
          :class="edgeStyle(edge)" :style="{ '--delay': edge.hop * interval + 'ms' }" marker-end="url(#arrow)" />
      </g>
      <path v-for="edge in diagram.edges.filter(e => e.label === 'rdf:type' && edgeStyle(e).lit)" :key="edge.id" :d="edge.path" class="highlight"
        :class="edgeStyle(edge)"
        :style="{ '--delay': edge.hop * interval + 'ms' }" marker-end="url(#arrow)" />
      <g v-for="edge in diagram.edges" :key="edge.id" class="edge"
        :class="edgeStyle(edge)"
        :style="{ '--delay': edge.hop * interval + 'ms' }"
        :tabindex="triple(edge) ? 0 : undefined" :aria-label="triple(edge)"
        @mouseenter="show(edge, $event)" @mouseleave="tooltip = undefined"
        @focus="show(edge, $event)" @blur="tooltip = undefined">
        <path :d="edge.path" class="hit" />
        <rect :x="edge.x - edge.width / 2" :y="edge.y - edge.height / 2" :width="edge.width" :height="edge.height" rx="4" />
        <text :x="edge.x" :y="edge.y">{{ edge.label }}</text>
      </g>
      <g v-for="node in diagram.nodes" :key="node.uri" class="node"
        :class="{ active: chosen && selected === node.uri, dim: focus && !neighbours.has(node.uri), group: node.group, observation: node.time, schema: node.isClass }"
        :data-uri="node.uri" :transform="`translate(${node.x} ${node.y})`"
        :style="{ '--delay': node.hop * interval + 'ms', '--tone': colours(node.uri).stroke, '--fill': colours(node.uri).fill }"
        role="button" tabindex="0" :aria-label="[node.label, node.detail].join(' ')"
        :aria-expanded="node.group ? expanded.has(node.group) : undefined"
        @mouseenter="hover = node.uri" @mouseleave="hover = undefined"
        @click="select(node)" @keydown.enter.prevent="select(node)" @keydown.space.prevent="select(node)">
        <title>{{ node.group ? node.label : node.uri }}</title>
        <rect :x="-node.width / 2" :y="-node.height / 2" :width="node.width" :height="node.height" rx="8" />
        <text v-for="(line, i) in node.lines" :key="i" :y="16 - node.height / 2 + i * 17">{{ line }}</text>
        <text v-if="node.detail" class="detail" :y="16 - node.height / 2 + node.lines.length * 17">{{ node.detail }}</text>
        <text v-if="node.count != null" :key="'count' + node.count" class="count" :y="node.height / 2 - 16">저장된 관측값 {{ node.count.toLocaleString('ko-KR') }}개</text>
      </g>
    </svg>
    <div class="controls">
      <button type="button" aria-label="확대" @click="zoom(1.5)">+</button>
      <button type="button" aria-label="축소" @click="zoom(1 / 1.5)">−</button>
      <button type="button" @click="fit">전체 보기</button>
    </div>
    <code v-if="tooltip" role="tooltip" :style="{ left: tooltip.x + 'px', top: tooltip.y + 'px',
      transform: tooltip.y > 240 ? 'translateY(calc(-100% - 14px))' : 'translateY(14px)' }">{{ tooltip.text }}</code>
  </section>
</template>

<style scoped>
.diagram { position: relative; height: 100%; background: #10161e; border-radius: 12px; box-shadow: inset 0 0 0 1px var(--line); }
svg { width: 100%; height: 100%; display: block; touch-action: none; user-select: none; cursor: grab; }
svg:active { cursor: grabbing; }
text { dominant-baseline: central; text-anchor: middle; font: 13px ui-monospace, Consolas, monospace; }
.node { cursor: pointer; fill: var(--tone); outline: none; }
.node rect { fill: var(--fill); stroke: var(--tone); stroke-width: 1.5; }
.node.schema rect { fill: #10161e; }
.node.group rect { stroke-dasharray: 5 3; }
.node.active rect { stroke-width: 3; }
.node:is(:hover,:focus-visible) rect { stroke: white; stroke-width: 3; }
.detail, .count { font: 12px system-ui, sans-serif; }
.detail { fill: #e4e9f2; }
.edge { color: #a3abb7; cursor: help; outline: none; }
.edge text { fill: currentColor; font-size: 10px; }
.edge rect { fill: #10161e; }
.line { fill: none; stroke: currentColor; color: #a3abb7; opacity: .55; stroke-width: 1.25; }
.hit { fill: none; stroke: transparent; stroke-width: 12; pointer-events: stroke; }
.cross { color: var(--city-link, #d0c9bc); }
.line.cross { stroke-width: 2; }
.edge:not(.cross,.lit) :is(rect,text) { visibility: hidden; }
.dim { opacity: .25; }
.class-links { opacity: .15; }
.line.type { opacity: 1; }
.highlight { fill: none; stroke: #c9d6e6; stroke-width: 1.5; }
.line.lit { opacity: 1; }
.edge:is(:hover,:focus-visible) { color: white; }
.controls { position: absolute; right: 10px; bottom: 10px; display: flex; gap: 4px; }
button { color: #e6edf5; background: #1a2531; border: 1px solid #455364; border-radius: 6px; min-width: 32px; height: 32px; cursor: pointer; }
button:hover { background: #324052; }
code { position: fixed; z-index: 2; pointer-events: none; background: #080e15; padding: 12px; border: 1px solid #516172; border-radius: 8px; width: min(480px, calc(100vw - 20px)); box-sizing: border-box; overflow-wrap: anywhere; }
@media (prefers-reduced-motion: no-preference) {
  .node { transition: transform .38s ease, opacity .18s; }
  .line, .hit { transition: d .38s ease, opacity .18s; }
  .edge :is(rect,text) { transition: x .38s ease, y .38s ease; }
  .node, .edge, .line, .count { animation: reveal .4s backwards; }
  .opening :is(.node,.edge,.line) { animation-delay: var(--delay); }
  .observation rect { animation: pop .45s ease-out; }
}
@keyframes reveal { from { opacity: 0; } }
@keyframes pop { from { transform: scale(.7); stroke: white; } }
</style>
