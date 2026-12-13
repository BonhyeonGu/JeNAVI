<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { colours, isStaEntity, localName, nodeTriples, prefixed, sourceEntity, type GraphNode } from '../../api/staGraph'

const props = defineProps<{ node: GraphNode }>()
const hasSource = computed(() => !props.node.isClass && !props.node.group && isStaEntity(props.node.uri))
const rowLimit = 200
const source = ref<Record<string, unknown>>()
const triples = ref<Awaited<ReturnType<typeof nodeTriples>>>()
const sourceError = ref('')
const tripleError = ref('')
const keyName = (key: string) => key.replace(/^@iot\./, '')
const entries = computed(() => Object.entries(source.value ?? {}))
const shared = computed(() => {
  const properties = new Set(triples.value?.map(row => localName(row.predicate)))
  return entries.value.map(([key]) => keyName(key)).filter(key => properties.has(key))
})
const ordered = computed(() => {
  const rank = (predicate: string) => {
    const index = shared.value.indexOf(localName(predicate))
    return index === -1 ? shared.value.length : index
  }
  if (!shared.value.length) return triples.value?.slice(0, rowLimit)
  return triples.value?.slice().sort((a, b) => rank(a.predicate) - rank(b.predicate)).slice(0, rowLimit)
})

watch(() => props.node.uri, (uri, _, onCleanup) => {
  const controller = new AbortController()
  const { signal } = controller
  onCleanup(() => controller.abort())
  source.value = undefined
  triples.value = undefined
  sourceError.value = tripleError.value = ''
  if (hasSource.value) {
    sourceEntity(uri, signal).then(json => {
      if (!signal.aborted) source.value = json
    }).catch(e => {
      if (!signal.aborted) sourceError.value = e.message
    })
  }
  nodeTriples(uri, signal, props.node.time ? 'archive' : 'ontology').then(rows => {
    if (!signal.aborted) triples.value = rows
  }).catch(e => {
    if (!signal.aborted) tripleError.value = e.message
  })
}, { immediate: true })
</script>

<template>
  <aside id="graph-inspector" tabindex="-1" :style="{ '--node': colours(node.uri).stroke }" aria-label="선택한 데이터 비교">
    <header>
      <h2 v-if="node.name">{{ node.name }}</h2>
      <code class="kind" :title="node.uri">{{ prefixed(node.uri) }}</code>
    </header>
    <section v-if="hasSource">
      <h3>STA 원본 <span>(FROST JSON)</span></h3>
      <p v-if="sourceError" class="error" role="status">{{ sourceError }}</p>
      <p v-else-if="!source" role="status">원본을 불러오고 있습니다…</p>
      <div v-else :key="node.uri" class="scroll json" tabindex="0" aria-label="STA 원본 내용">
        <code>{</code>
        <div v-for="([key, value], index) in entries" :key="key" class="json-row">
          <code><span :class="{ match: shared.includes(keyName(key)) }">{{ JSON.stringify(key) }}</span>: {{ JSON.stringify(value, null, 2) }}{{ index + 1 < entries.length ? ',' : '' }}</code>
        </div>
        <code>}</code>
      </div>
    </section>
    <section>
      <h3>RDF 트리플 <span v-if="triples">{{ triples.length.toLocaleString('ko-KR') }}개</span></h3>
      <p v-if="tripleError" class="error" role="status">{{ tripleError }}</p>
      <p v-else-if="!triples" role="status">트리플을 불러오고 있습니다…</p>
      <p v-else-if="!triples.length">저장된 트리플이 없습니다.</p>
      <div v-else :key="node.uri" class="scroll" tabindex="0" aria-label="선택한 데이터의 속성과 값">
        <dl>
          <div v-for="({ predicate, value, isIri }, index) in ordered" :key="index">
            <dt><code :title="predicate" :class="{ match: shared.includes(localName(predicate)) }">{{ prefixed(predicate) }}</code></dt>
            <dd><code :title="value">{{ isIri ? prefixed(value) : value }}</code></dd>
          </div>
        </dl>
        <p v-if="triples.length > rowLimit">외 {{ (triples.length - rowLimit).toLocaleString('ko-KR') }}개</p>
      </div>
    </section>
  </aside>
</template>

<style scoped>
aside {
  background: var(--panel); border: 1px solid var(--line); border-radius: 13px; min-width: 0;
  display: grid; grid-template-rows: auto minmax(0, 1fr) minmax(0, 1fr); overflow: hidden;
  overflow-wrap: anywhere; font-size: 13px; color: var(--soft);
}
header { padding: 18px 18px 14px; border-top: 3px solid var(--node); }
.kind { color: var(--node); font-size: 13px; font-weight: 600; }
h2, h3 { margin: 0; color: #f2f6f9; }
h2 { margin: 6px 0 3px; line-height: 1.35; font-size: 19px; }
code { font-family: ui-monospace, Consolas, monospace; font-size: 12.5px; line-height: 1.55; }
p { margin: 0; line-height: 1.6; }
.match { color: #ffda92; background: #493a23; border-radius: 3px; padding: 1px 3px; }
section { display: flex; flex-direction: column; min-height: 0; padding: 14px 0 0; border-top: 1px solid var(--line); }
header + section:last-child { grid-row: 2 / -1; }
h3 { font-size: 15px; margin: 0 16px 10px; }
h3 span { font-size: 12px; font-weight: 400; color: var(--soft); }
section > p { padding: 6px 16px 14px; }
dl { margin: 0; }
.error { color: #ffa691; }
.scroll { padding: 0 16px 14px; overflow: auto; margin: 0; scrollbar-color: #455564 transparent; }
.scroll:focus-visible { outline: 2px solid var(--mint); outline-offset: -3px; }
.json-row { padding: 2px 0 2px 12px; }
.json-row code { white-space: pre-wrap; }
.json-row span, dt { color: #a7c9ee; }
dd { margin: 3px 0 0; color: #d6e0eb; }
dl > div { padding: 7px 0; }
dl > div + div { border-top: 1px solid var(--line); }
@media (min-width: 1180px) {
  aside { contain: size; }
}
@media (max-width: 1179px) {
  aside { grid-template-columns: 1fr 1fr; grid-template-rows: auto 340px; }
  header { grid-column: 1 / -1; }
  section + section { border-left: 1px solid var(--line); }
}
@media (max-width: 650px) {
  aside { grid-template-columns: 1fr; grid-template-rows: auto auto auto; }
  section:not(:only-of-type) .scroll { max-height: 290px; }
}
</style>
