<script setup lang="ts">
import { computed, nextTick, onBeforeUnmount, ref, shallowRef } from 'vue'
import { datastreams, roomGraph, streamHistory, visibleGraph, type Graph, type GraphNode, type History } from '../../api/staGraph'
import NodeInspector from './NodeInspector.vue'
import RoomDiagram from './RoomDiagram.vue'

const dialog = ref<HTMLDialogElement>()
const room = shallowRef<GraphNode>()
const graph = shallowRef<Graph>()
const expanded = ref(new Set<string>())
const selectedUri = ref('')
const histories = shallowRef<Record<string, History>>({})
const visible = computed(() => graph.value && visibleGraph(graph.value, histories.value, expanded.value))
const selected = computed(() => visible.value?.nodes.find(node => node.uri === selectedUri.value) ?? room.value)
const loading = ref(false)
const error = ref('')
const historyError = ref(false)
let controller: AbortController | undefined
let timer: number | undefined
let opener: HTMLButtonElement | undefined
let scrollX = 0
let scrollY = 0

function stop() {
  window.clearInterval(timer)
  controller?.abort()
  controller = undefined
}

function close() {
  if (dialog.value?.open) return
  stop()
  graph.value = undefined
  room.value = undefined
  if (window.scrollX !== scrollX || window.scrollY !== scrollY) window.scrollTo(scrollX, scrollY)
  opener?.focus({ preventScroll: true })
  opener = undefined
}

function select(node: GraphNode) {
  if (!node.group) {
    selectedUri.value = node.uri
    return
  }
  if (expanded.value.has(node.group)) expanded.value.delete(node.group)
  else expanded.value.add(node.group)
  // A group marker is a display control, so show the room instead of stale entity JSON.
  selectedUri.value = room.value!.uri
  if (controller) void refresh(controller.signal, true)
}

const pending = new Set<string>()
const failed = new Set<string>()
async function refresh(signal: AbortSignal, missingOnly = false) {
  if (!visible.value || !dialog.value?.open || signal.aborted) return
  const streams = datastreams(visible.value)
  await Promise.all(streams.map(async uri => {
    if (pending.has(uri) || (missingOnly && histories.value[uri])) return
    pending.add(uri)
    try {
      const history = await streamHistory(uri, signal)
      if (signal.aborted) return
      failed.delete(uri)
      const old = histories.value[uri]
      if (old?.count === history.count && old.observations.length === history.observations.length &&
          history.observations.every((item, i) => item.uri === old.observations[i]?.uri)) return
      if (old?.observations.some(n => n.uri === selectedUri.value) &&
          !history.observations.some(n => n.uri === selectedUri.value)) {
        selectedUri.value = history.observations[0]?.uri ?? uri
      }
      histories.value = { ...histories.value, [uri]: history }
    } catch {
      if (!signal.aborted) failed.add(uri)
    } finally {
      if (!signal.aborted) pending.delete(uri)
    }
  }))
  if (!signal.aborted) historyError.value = streams.some(uri => failed.has(uri))
}

async function load(selectedRoom: GraphNode) {
  stop()
  controller = new AbortController()
  const { signal } = controller
  loading.value = true
  error.value = ''
  historyError.value = false
  pending.clear()
  failed.clear()
  expanded.value.clear()
  histories.value = {}
  selectedUri.value = selectedRoom.uri
  try {
    const result = await roomGraph(selectedRoom.uri, signal)
    if (signal.aborted || !dialog.value?.open) return
    graph.value = result
    await refresh(signal)
    if (!signal.aborted) timer = window.setInterval(() => void refresh(signal), 10_000)
  } catch (failure) {
    if (!signal.aborted) error.value = failure instanceof Error ? failure.message : '공간을 불러오지 못했습니다.'
  } finally {
    if (!signal.aborted) loading.value = false
  }
}

async function open(uri: string, name: string, button: HTMLButtonElement) {
  if (!dialog.value || opener) return
  const selectedRoom: GraphNode = { uri, name }
  room.value = selectedRoom
  opener = button
  scrollX = window.scrollX
  scrollY = window.scrollY
  await nextTick()
  if (!dialog.value) return
  dialog.value.showModal()
  void load(selectedRoom)
}

onBeforeUnmount(stop)
defineExpose({ open })
</script>

<template>
  <dialog ref="dialog" class="graph-dialog" aria-labelledby="graph-dialog-title" @close="close" @cancel="stop">
    <div v-if="room" class="graph-content">
      <header>
        <div>
          <h2 id="graph-dialog-title">{{ room.name }}</h2>
          <p v-if="historyError" role="status">일부 저장된 관측값을 불러오지 못했습니다. 자동으로 다시 확인합니다.</p>
        </div>
        <form method="dialog" @submit="stop">
          <button type="submit" aria-label="그래프 닫기" autofocus>닫기 ×</button>
        </form>
      </header>
      <p v-if="loading" class="notice" role="status">연결된 데이터를 불러오고 있습니다…</p>
      <p v-else-if="error" class="notice" role="alert">{{ error }} <button type="button" @click="load(room)">다시 시도</button></p>
      <div v-else-if="visible && selected" class="graph-workspace">
        <div class="graph-main">
          <RoomDiagram :room="room.uri" :graph="visible" :expanded="expanded" :selected="selected.uri" @select="select" />
        </div>
        <NodeInspector :node="selected" />
      </div>
    </div>
  </dialog>
</template>

<style scoped>
.graph-dialog {
  --line: #303b46;
  --panel: #141b22;
  --soft: #a9b6c3;
  --mint: #70d9c2;
  box-sizing: border-box;
  width: 96vw;
  height: 92dvh;
  max-width: none;
  max-height: none;
  padding: 0;
  border: 1px solid #475767;
  border-radius: 14px;
  overflow: hidden;
  background: #0e1319;
  color: #eef3f7;
  font-family: Pretendard, "Noto Sans KR", system-ui, sans-serif;
}
.graph-dialog::backdrop { background: rgb(0 0 0 / .76); }
.graph-content { display: grid; height: 100%; grid-template-rows: auto minmax(0, 1fr); }
header { display: flex; align-items: start; justify-content: space-between; gap: 16px; padding: 14px 18px; }
h2 { font-size: clamp(18px, 2vw, 26px); line-height: 1.3; margin: 0; overflow-wrap: anywhere; }
p { color: var(--soft); font-size: 13px; line-height: 1.55; margin: 3px 0 0; }
button { border: 1px solid #475767; border-radius: 7px; background: var(--panel); color: inherit; padding: 6px 12px; font: inherit; cursor: pointer; white-space: nowrap; }
button:hover { border-color: var(--mint); color: var(--mint); }
button:focus-visible { outline: 2px solid var(--mint); outline-offset: 3px; }
.notice { align-self: center; text-align: center; padding: 18px; }
.graph-workspace { display: grid; grid-template-columns: minmax(0, 1fr) clamp(250px, 23vw, 390px); gap: 12px; min-height: 0; padding: 0 12px 12px; }
.graph-main { min-width: 0; overflow: auto; overscroll-behavior: contain; }
.graph-workspace > aside { grid-template-columns: 1fr; grid-template-rows: auto minmax(0, 1fr) minmax(0, 1fr); }
@media (max-width: 760px) {
  .graph-workspace { display: flex; flex-direction: column; overflow: auto; overscroll-behavior: contain; }
  .graph-main { flex: none; height: 70dvh; }
  .graph-workspace > aside { flex: none; min-height: 560px; grid-template-rows: auto 1fr 1fr; }
}
</style>
