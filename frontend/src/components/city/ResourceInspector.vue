<script setup lang="ts">
import { computed, onUnmounted, ref, watch } from 'vue'
import { getCityResource, type CityResource, type CityResourceRow } from '../../api/city'
const props = defineProps<{ uri: string }>()
const emit = defineEmits<{ 'update:uri': [uri: string] }>()
const current = ref(''), history = ref<string[]>([]), data = ref<CityResource | null>(null)
const busy = ref(false), error = ref(''), direction = ref<'outgoing' | 'incoming'>('outgoing')
const expanded = ref(new Set<number>())
let sequence = 0
let controller: AbortController | undefined
function name(uri: string) { return uri.split(/[#/]/).filter(Boolean).pop() || uri }
async function load(uri: string) {
  const request = ++sequence
  controller?.abort()
  controller = new AbortController()
  current.value = uri
  emit('update:uri', uri)
  data.value = null; error.value = ''; expanded.value = new Set(); busy.value = true
  try {
    const response = await getCityResource(uri, controller.signal)
    if (request !== sequence) return
    data.value = response
  } catch (e) { if (request === sequence) error.value = e instanceof Error ? e.message : '속성 조회 실패' }
  finally { if (request === sequence) busy.value = false }
}
function open(uri: string) { history.value.push(current.value); direction.value = 'outgoing'; load(uri) }
function back() { const uri = history.value.pop(); if (uri) load(uri) }
watch(() => props.uri, uri => {
  // Local RDF navigation already loaded this URI; preserve its back trail.
  if (uri === current.value) return
  history.value = []
  direction.value = 'outgoing'
  if (uri) load(uri)
}, { immediate: true })
onUnmounted(() => { sequence++; controller?.abort() })
watch(direction, () => { expanded.value = new Set() })
const rows = computed(() => data.value?.[direction.value] ?? [])
const relationshipsTruncated = computed(() => direction.value === 'outgoing'
  ? data.value?.outgoingTruncated : data.value?.incomingTruncated)
function target(row: CityResourceRow) { return row.link || null }
function toggle(index: number) { const next = new Set(expanded.value); if (next.has(index)) next.delete(index); else next.add(index); expanded.value = next }
</script>
<template>
  <aside class="inspector">
    <header>
      <span class="eyebrow">KNOWLEDGE INSPECTOR</span>
      <h2>온톨로지 탐색</h2>
      <p>관계를 따라 데이터의 다음 노드로 이동하세요.</p>
    </header>
    <div v-if="current" class="target">
      <button
        v-if="history.length"
        class="back"
        @click="back"
      >
        ← 이전 노드
        <span>{{ history.length }}</span>
      </button>
      <strong>{{ name(current) }}</strong>
      <code>{{ current }}</code>
      <RouterLink :to="{ name: 'Browser', query: { uri: current } }" class="browser">범용 브라우저에서 열기 ↗</RouterLink>
    </div>
    <div
      v-if="busy"
      class="status"
      role="status"
    >리소스 관계를 읽고 있습니다…</div>
    <div
      v-else-if="error"
      class="status"
      role="alert"
    >
      {{ error }}
      <button @click="load(current)">다시 시도</button>
    </div>
    <template v-else-if="data">
      <div class="tabs">
        <button :aria-pressed="direction === 'outgoing'" @click="direction = 'outgoing'">
          이 리소스의 속성
          <span>{{ data.outgoing.length }}{{ data.outgoingTruncated ? '+' : '' }}</span>
        </button>
        <button :aria-pressed="direction === 'incoming'" @click="direction = 'incoming'">
          들어오는 관계
          <span>{{ data.incoming.length }}{{ data.incomingTruncated ? '+' : '' }}</span>
        </button>
      </div>
      <div class="properties">
        <p v-if="relationshipsTruncated" class="truncation-note">
          관계가 많아 {{ data.limit }}개까지 표시합니다. 전체는 범용 브라우저에서 확인하세요.
        </p>
        <div
          v-for="(row, index) in rows"
          :key="index"
          class="property"
        >
          <span class="property-name" :title="row.property">{{ name(row.property) }}</span>
          <button
            v-if="target(row)"
            class="resource"
            @click="open(target(row)!)"
          >
            {{ name(row.value) }}
            <span>↗</span>
          </button>
          <template v-else>
            <p class="literal">{{ row.value.length > 220 && !expanded.has(index) ? row.value.slice(0, 220) + '…' : row.value }}</p>
            <button
              v-if="row.value.length > 220"
              class="expand"
              @click="toggle(index)"
            >{{ expanded.has(index) ? '접기' : `값 펼치기 (${row.value.length.toLocaleString()}자)` }}</button>
            <p v-if="row.truncated" class="truncation-note">
              긴 값의 일부만 표시합니다. 전체 값은 범용 브라우저에서 확인하세요.
            </p>
          </template>
        </div>
        <p v-if="!rows.length" class="status">표시할 관계가 없습니다.</p>
      </div>
    </template>
    <p v-else-if="!current" class="status">공간 또는 데이터 모델을 선택하세요.</p>
  </aside>
</template>
<style scoped>
.inspector {
  background: var(--city-surface);
  border-inline-start: 1px solid var(--city-border);
  overflow: hidden;
  min-width: 0;
  align-self: start;
}
.truncation-note {
  color: var(--city-link);
  font-size: 12px;
  line-height: 1.8;
  margin: 12px 0;
}
header {
  padding: 23px 22px 18px;
  border-bottom: 1px solid var(--city-border);
}
.eyebrow {
  color: var(--city-muted);
  font-size: 12px;
  letter-spacing: 2px;
}
h2 {
  font-size: 20px;
  font-weight: 600;
  margin: 9px 0;
}
header p {
  font-size: 14px;
  color: var(--city-muted);
  line-height: 1.7;
  margin: 0;
}
.target {
  padding: 18px 22px;
  background: var(--city-panel);
}
.target strong {
  display: block;
  overflow-wrap: anywhere;
  font-size: 15px;
}
.target code {
  display: block;
  font-size: 12px;
  line-height: 1.7;
  color: var(--city-muted);
  overflow-wrap: anywhere;
  max-height: 66px;
  overflow: auto;
  margin: 10px 0;
}
.browser {
  font-size: 14px;
  color: var(--city-link);
  text-decoration: none;
}
.back {
  display: block;
  margin: 0 0 16px;
  color: var(--city-link);
  font-size: 14px;
}
.back span {
  margin-left: 8px;
  color: var(--city-muted);
}
.tabs {
  display: flex;
  border-bottom: 1px solid var(--city-border);
  padding: 0 12px;
}
.tabs button {
  flex: 1;
  padding: 15px 4px;
  color: var(--city-muted);
  font-size: 14px;
  border-bottom: 2px solid transparent;
}
.tabs button[aria-pressed=true] {
  color: var(--city-text);
  border-color: var(--city-accent);
}
.tabs span {
  font-size: 12px;
  margin-left: 4px;
  color: var(--city-muted);
}
.properties {
  max-height: 650px;
  overflow: auto;
  padding: 0 22px;
}
.property {
  border-bottom: 1px solid var(--city-border);
  padding: 14px 0;
}
.property-name {
  font-size: 12px;
  color: var(--city-muted);
  display: block;
  margin-bottom: 7px;
  overflow-wrap: anywhere;
}
.resource {
  color: var(--city-link);
  text-align: left;
  display: flex;
  gap: 10px;
  justify-content: space-between;
  width: 100%;
  font-size: 14px;
  overflow-wrap: anywhere;
}
.resource span {
  flex: none;
  color: var(--city-muted);
}
.literal {
  margin: 0;
  color: var(--city-text);
  white-space: pre-wrap;
  overflow-wrap: anywhere;
  font-size: 14px;
  line-height: 1.7;
}
.expand {
  font-size: 12px;
  color: var(--city-link);
  margin-top: 8px;
}
.status {
  padding: 24px 22px;
  font-size: 14px;
  line-height: 1.8;
  color: var(--city-muted);
  overflow-wrap: anywhere;
}
.status button {
  display: block;
  color: var(--city-link);
  margin-top: 12px;
}
button {
  background: none;
  border: 0;
  cursor: pointer;
}
button:focus-visible,a:focus-visible {
  outline: 2px solid var(--city-focus);
  outline-offset: 4px;
}
</style>
