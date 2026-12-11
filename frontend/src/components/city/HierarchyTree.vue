<script setup lang="ts">
import { computed, nextTick, ref, watch } from 'vue'
import type { BuildingDetail, Space } from '../../api/city'

type ResourceLink = { uri: string; name: string }
type Node = { id: string; label: string; uri: string; levelId: string; depth: number; parent?: string; count?: number; space?: Space; children?: Node[]; inspect?: boolean; resources?: ResourceLink[]; domain?: 'citygml' | 'indoorgml' | 'sta' }
const props = defineProps<{ building: BuildingDetail; selectedUri: string; selectedLevel: string; selectedSpace: Space | null; revealRevision: number; devicesByRoom: Record<string, ResourceLink[]> }>()
const emit = defineEmits<{
  select: [node: { uri: string; levelId: string; space?: Space }]
  inspect: [uri: string, label: string, resources?: ResourceLink[]]
}>()
const expanded = ref(new Set(['building']))
const focused = ref('building')
const tree = ref<HTMLElement>()
const root = computed<Node>(() => {
  const spaces = (levelId: string): Node[] => props.building.spaces
    .filter(space => (space.levelId ?? '?') === levelId)
    .map((space): Node => ({
      id: space.uri, label: space.name, uri: space.uri, levelId, depth: 2, parent: levelId, space,
      children: [
        ...(space.cityUri ? [{ id: `${space.uri}:city`, label: 'CityGML', uri: space.cityUri, levelId, depth: 3, parent: space.uri, space, inspect: true, domain: 'citygml' as const }] : []),
        ...(space.cityUri && props.devicesByRoom[space.cityUri]?.length ? [{
          id: `${space.uri}:sta`, label: 'STA 2.0', uri: props.devicesByRoom[space.cityUri]![0]!.uri,
          levelId, depth: 3, parent: space.uri, space, inspect: true, resources: props.devicesByRoom[space.cityUri], domain: 'sta' as const,
        }] : []),
        ...(space.stateUri ? [{ id: `${space.uri}:state`, label: 'IndoorGML', uri: space.stateUri, levelId, depth: 3, parent: space.uri, space, inspect: true, domain: 'indoorgml' as const }] : []),
      ],
    }))
  const floors: Node[] = props.building.levels.map(level => ({
    id: level.id, label: level.label, uri: level.uri ?? '', levelId: level.id, depth: 1,
    parent: 'building', count: level.spaceCount, children: spaces(level.id),
  }))
  const unassigned = spaces('?')
  if (unassigned.length) floors.push({ id: '?', label: '층 미지정', uri: '', levelId: '?', depth: 1, parent: 'building', count: unassigned.length, children: unassigned })
  return {
    id: 'building', label: props.building.name, uri: props.building.cityModelUri ?? props.building.indoorUri,
    levelId: '*', depth: 0, count: props.building.spaceCount,
    children: [...floors, { id: 'indoor', label: 'IndoorGML 실내 모델', uri: props.building.indoorUri, levelId: '*', depth: 1, parent: 'building', inspect: true }],
  }
})
const visible = computed(() => {
  const rows: Node[] = []
  function visit(node: Node) {
    rows.push(node)
    if (expanded.value.has(node.id)) node.children?.forEach(visit)
  }
  visit(root.value)
  return rows
})
const positions = computed(() => {
  const result = new Map<string, { position: number; size: number }>()
  function visit(siblings: Node[]) {
    siblings.forEach((node, index) => {
      result.set(node.id, { position: index + 1, size: siblings.length })
      if (node.children) visit(node.children)
    })
  }
  visit([root.value])
  return result
})
function toggle(node: Node) {
  focused.value = node.id
  const next = new Set(expanded.value)
  if (next.has(node.id)) next.delete(node.id)
  else if (node.space) {
    expanded.value = new Set(['building', node.levelId, node.id])
    return
  } else next.add(node.id)
  expanded.value = next
}
function select(node: Node) {
  if (node.inspect) {
    focused.value = node.id
    emit('inspect', node.uri, node.label, node.resources)
    return
  }
  if (node.children?.length) toggle(node)
  else focused.value = node.id
  emit('select', node)
}
async function focus(id: string) {
  focused.value = id
  await nextTick()
  const index = visible.value.findIndex(node => node.id === id)
  tree.value?.querySelectorAll<HTMLElement>('[role="treeitem"]')[index]?.focus()
}
function key(event: KeyboardEvent, node: Node, index: number) {
  if (!['ArrowUp', 'ArrowDown', 'ArrowLeft', 'ArrowRight', 'Home', 'End', 'Enter', ' '].includes(event.key)) return
  event.preventDefault()
  if (event.key === 'ArrowDown') focus(visible.value[Math.min(index + 1, visible.value.length - 1)]!.id)
  if (event.key === 'ArrowUp') focus(visible.value[Math.max(index - 1, 0)]!.id)
  if (event.key === 'Home') focus('building')
  if (event.key === 'End') focus(visible.value[visible.value.length - 1]!.id)
  if (event.key === 'ArrowRight' && node.children?.length) {
    if (!expanded.value.has(node.id)) toggle(node)
    else focus(node.children[0]!.id)
  }
  if (event.key === 'ArrowLeft') {
    if (node.children?.length && expanded.value.has(node.id)) toggle(node)
    else if (node.parent) focus(node.parent)
  }
  if (event.key === 'Enter' || event.key === ' ') select(node)
}
watch([() => props.selectedSpace, () => props.revealRevision], ([space]) => {
  if (space) expanded.value = new Set(['building', space.levelId ?? '?', space.uri])
})
</script>

<template>
  <aside class="hierarchy">
    <header><h2>CityGML:공간계층</h2><span>건물 / 층 그룹 / 공간</span></header>
    <div ref="tree" class="tree" role="tree" aria-label="건물 공간 계층">
      <div
        v-for="(node, index) in visible" :key="node.id" class="tree-row"
        role="treeitem" :aria-level="node.depth + 1"
        :aria-posinset="positions.get(node.id)?.position" :aria-setsize="positions.get(node.id)?.size"
        :aria-expanded="node.children?.length ? expanded.has(node.id) : undefined"
        :aria-selected="node.uri ? selectedUri === node.uri : node.id === '?' && selectedLevel === '?' && !selectedSpace && !selectedUri"
        :tabindex="focused === node.id ? 0 : -1"
        :style="{ paddingLeft: `${10 + node.depth * 15}px` }"
        :title="node.label" @click="select(node)" @keydown="key($event, node, index)"
        @focus="focused = node.id"
      >
        <button v-if="node.children?.length" class="disclosure" tabindex="-1"
          :aria-label="`${node.label} ${expanded.has(node.id) ? '접기' : '펼치기'}`"
          @click.stop="toggle(node)">{{ expanded.has(node.id) ? '▾' : '▸' }}</button>
        <span v-else class="leaf" aria-hidden="true">·</span>
        <span class="node-label" :data-domain="node.domain">{{ node.label }}</span>
        <span v-if="node.count !== undefined" class="count">{{ node.count }}</span>
      </div>
    </div>
    <p>화살표로 이동·펼치기, Enter로 선택</p>
  </aside>
</template>

<style scoped>
.hierarchy { min-width: 0; border-inline-start: 1px solid var(--city-border); background: var(--domain-citygml); }
header { padding: 18px 16px; border-bottom: 1px solid var(--city-border); }
h2 { font-size: 16px; font-weight: 500; margin: 0 0 7px; }
header span, p { font-size: 12px; color: var(--city-muted); }
.tree { max-height: 640px; overflow: auto; padding: 7px 0; }
.tree-row { display: flex; gap: 6px; align-items: center; min-height: 38px; padding-right: 12px; cursor: pointer; font-size: 13px; border-left: 2px solid transparent; }
.tree-row:hover { background: var(--city-hover); }
.tree-row[aria-selected=true] { background: var(--city-selected); border-left-color: var(--city-accent); color: var(--city-text); }
.tree-row:focus-visible { outline: 2px solid var(--city-accent); outline-offset: -2px; }
.disclosure, .leaf { width: 19px; flex: none; text-align: center; }
.disclosure { padding: 5px 0; border: 0; background: none; color: var(--city-link); cursor: pointer; font-size: 15px; }
.node-label { min-width: 0; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.node-label[data-domain] { padding: 3px 8px; border: 1px solid var(--city-border); border-radius: 4px; }
.node-label[data-domain="citygml"] { background: var(--domain-citygml); }
.node-label[data-domain="indoorgml"] { background: var(--domain-indoorgml); }
.node-label[data-domain="sta"] { background: var(--domain-sta); }
.count { margin-left: auto; font-size: 11px; color: var(--city-muted); }
p { border-top: 1px solid var(--city-border); padding: 12px 14px; margin: 0; line-height: 1.6; }
@media(max-width: 800px) { .tree { max-height: 320px; } }
</style>
