<script setup lang="ts">
import { computed, nextTick, onMounted, onUnmounted, ref, watch } from 'vue'
import { getBuildings, getBuilding, getCitySensors, type BuildingSummary, type BuildingDetail, type Space, type Transition, type CitySensorPoint, type CitySensors } from '../api/city'
import BuildingPreview from '../components/city/BuildingPreview.vue'
import SpatialPlan from '../components/city/SpatialPlan.vue'
import ResourceInspector from '../components/city/ResourceInspector.vue'
import HierarchyTree from '../components/city/HierarchyTree.vue'
import SensorReadings from '../components/city/SensorReadings.vue'
import GraphDialog from '../components/graph/GraphDialog.vue'

const buildings = ref<BuildingSummary[]>([]), detail = ref<BuildingDetail | null>(null)
const loading = ref(true), detailLoading = ref(false), error = ref(''), detailError = ref('')
const query = ref(''), selectedId = ref(''), level = ref('*')
const selectedSpace = ref<Space | null>(null), resourceUri = ref(''), connections = ref(false)
const graphDialog = ref<InstanceType<typeof GraphDialog>>()
function showRoomGraph(event: MouseEvent) {
  const space = selectedSpace.value
  if (space?.cityUri && event.currentTarget instanceof HTMLButtonElement) {
    graphDialog.value?.open(space.cityUri, space.name, event.currentTarget)
  }
}
const pathsHeading = ref<HTMLElement | null>(null)
const sensorRooms = ref<Record<string, number>>({})
const sensorPoints = ref<CitySensorPoint[]>([])
const sensors = ref<CitySensors | null>(null), sensorsLoading = ref(false), sensorsError = ref('')
const readingsRevision = ref(0)
const devicesByRoom = ref<Record<string, { uri: string; name: string }[]>>({})
const revealRevision = ref(0)
const resourceDialog = ref<HTMLDialogElement>()
const inspectedUri = ref(''), inspectedLabel = ref('')
const inspectedResources = ref<{ uri: string; name: string }[]>([])
type Destination = { uri: string; name: string; space: Space | null; kind: string | null; route: Transition[] }
const routeKinds = new Map([
  ['door', { label: '문', order: 0 }], ['window', { label: '창문', order: 1 }],
  ['entrance', { label: '출입구', order: 2 }], ['stair', { label: '계단', order: 2 }],
  ['open/portal', { label: '개방 통로', order: 2 }], ['open/touch', { label: '개방 연결', order: 2 }],
])
const selectedRouteNode = ref<Destination | null>(null)
const hoveredPath = ref<Destination | null>(null), focusedPath = ref<Destination | null>(null)
const filtered = computed(() => buildings.value.filter(b => `${b.name} ${b.id}`.toLowerCase().includes(query.value.toLowerCase())))
const totalSpaces = computed(() => buildings.value.reduce((sum, b) => sum + b.spaceCount, 0))
const previewPath = computed(() => hoveredPath.value ?? focusedPath.value)
const previewSpace = computed(() => previewPath.value?.space)
const planLevel = computed(() => previewSpace.value ? previewSpace.value.levelId ?? '?' : level.value)
const visibleSpaces = computed(() => (detail.value?.spaces ?? []).filter(s => planLevel.value === '*' || (s.levelId ?? '?') === planLevel.value))
const levelLabel = computed(() => planLevel.value === '*' ? '건물 전체' : planLevel.value === '?' ? '층 미지정' : detail.value?.levels.find(l => l.id === planLevel.value)?.label ?? '')
const highlightedFaces = computed(() => (previewSpace.value ?? selectedSpace.value)?.faces ?? [])
const modelFaces = computed(() => {
  const highlighted = new Set(highlightedFaces.value)
  const context = visibleSpaces.value.flatMap(space => space.faces ?? []).filter(face => !highlighted.has(face))
  return [...context.slice(0, 1200 - highlighted.size), ...highlighted]
})
const routeOrigin = computed(() => selectedRouteNode.value ?? selectedSpace.value)
const destinations = computed<Destination[]>(() => {
  const building = detail.value, current = routeOrigin.value?.uri
  if (!building || !current) return []

  const spaceByUri = new Map(building.spaces.map(space => [space.uri, space]))
  const originRoom = spaceByUri.get(current)?.cityUri
  const edges = new Map<string, Transition[]>()
  for (const transition of building.transitions) {
    for (const uri of [transition.source, transition.target]) {
      const list = edges.get(uri) ?? []
      list.push(transition)
      edges.set(uri, list)
    }
  }

  const next = new Map<string, Destination>()
  const visited = new Set([current])
  const queue: { uri: string; route: Transition[] }[] = [{ uri: current, route: [] }]
  for (const node of queue) {
    for (const transition of edges.get(node.uri) ?? []) {
      const fromSource: boolean = transition.source === node.uri
      const uri: string = fromSource ? transition.target : transition.source
      if (uri === current || (node.route.length > 0 && transition.kind === 'window')) continue
      const route: Transition[] = [...node.route, transition]
      const kind: string | null = route[0]?.kind ?? null
      const space = spaceByUri.get(uri) ?? null
      const stateName = fromSource ? transition.targetStateName : transition.sourceStateName
      const name = space?.cityRoomName ?? (stateName?.toLowerCase() === 'outside' ? '외부' : null)
      const sameRoom = !!originRoom && space?.cityUri === originRoom

      if (name && !sameRoom) {
        const key = JSON.stringify([space?.cityUri ?? uri, kind === 'window'])
        if (!next.has(key)) next.set(key, { uri, name, space, kind, route })
      } else if (kind !== 'window' && !visited.has(uri) && (sameRoom || space?.kind === 'TransitionSpace')) {
        visited.add(uri)
        queue.push({ uri, route })
      }
    }
  }
  return [...next.values()].sort((a, b) =>
    (routeKinds.get(a.kind ?? '')?.order ?? 3) - (routeKinds.get(b.kind ?? '')?.order ?? 3)
    || a.name.localeCompare(b.name, 'ko', { numeric: true }))
})
const format = (n: number) => n.toLocaleString('ko-KR')
let listAbort: AbortController | undefined, detailAbort: AbortController | undefined
let detailSequence = 0

async function loadBuildings() {
  listAbort?.abort()
  const controller = listAbort = new AbortController()
  loading.value = true; error.value = ''
  try { const result = await getBuildings(controller.signal); if (!controller.signal.aborted) buildings.value = result.buildings }
  catch (e) { if (!controller.signal.aborted) error.value = e instanceof Error ? e.message : '건물 목록 조회 실패' }
  finally { if (!controller.signal.aborted) loading.value = false }
}
async function selectBuilding(id: string) {
  resourceDialog.value?.close()
  clearPathPreview()
  selectedRouteNode.value = null
  detailAbort?.abort(); detailAbort = new AbortController()
  const sequence = ++detailSequence
  selectedId.value = id; detail.value = null; selectedSpace.value = null; resourceUri.value = ''; connections.value = false
  detailLoading.value = true; detailError.value = ''; level.value = '*'
  try {
    const result = await getBuilding(id, detailAbort.signal)
    if (sequence !== detailSequence) return
    detail.value = result; resourceUri.value = result.cityModelUri ?? result.indoorUri
  } catch (e) { if (sequence === detailSequence) detailError.value = e instanceof Error ? e.message : '건물 조회 실패' }
  finally { if (sequence === detailSequence) detailLoading.value = false }
}
function gallery() {
  resourceDialog.value?.close()
  clearPathPreview()
  selectedRouteNode.value = null
  detailSequence++; detailAbort?.abort(); selectedId.value = ''; detail.value = null; selectedSpace.value = null; detailLoading.value = false
}
function selectSpace(space: Space) {
  clearPathPreview()
  selectedRouteNode.value = null
  level.value = space.levelId ?? '?'; selectedSpace.value = space; resourceUri.value = space.uri
  revealRevision.value++
}
async function followPath(destination: Destination) {
  if (destination.space) {
    selectSpace(destination.space)
  } else {
    clearPathPreview()
    selectedRouteNode.value = destination
    selectedSpace.value = null
    resourceUri.value = destination.uri
  }
  await nextTick()
  pathsHeading.value?.focus({ preventScroll: true })
}
function selectNode(node: { uri: string; levelId: string; space?: Space }) {
  clearPathPreview()
  selectedRouteNode.value = null
  level.value = node.levelId; selectedSpace.value = node.space ?? null; resourceUri.value = node.uri
}
async function inspectResource(uri: string, label: string, resources: { uri: string; name: string }[] = []) {
  inspectedUri.value = uri
  inspectedLabel.value = label
  inspectedResources.value = resources
  await nextTick()
  resourceDialog.value?.showModal()
}
function clearPathPreview() {
  hoveredPath.value = null
  focusedPath.value = null
}
watch([detail, () => selectedSpace.value?.cityUri, readingsRevision], ([building, room], [oldBuilding, oldRoom], onCleanup) => {
  const controller = new AbortController()
  let timer: ReturnType<typeof setTimeout> | undefined
  if (building !== oldBuilding || room !== oldRoom) sensors.value = null
  sensorsError.value = ''
  sensorsLoading.value = !!building
  onCleanup(() => { controller.abort(); clearTimeout(timer) })
  if (!building) return
  async function refresh() {
    try {
      const result = await getCitySensors(room ?? undefined, controller.signal)
      if (controller.signal.aborted) return
      sensorRooms.value = result.rooms
      sensorPoints.value = result.points
      sensors.value = result
      if (room) devicesByRoom.value[room] = result.devices.map(({ uri, name }) => ({ uri, name }))
      sensorsError.value = ''
    } catch (e) {
      if (!controller.signal.aborted) sensorsError.value = e instanceof Error ? e.message : '센서 조회 실패'
    } finally {
      if (!controller.signal.aborted) {
        sensorsLoading.value = false
        if (room) timer = setTimeout(refresh, 5000)
      }
    }
  }
  void refresh()
})
onMounted(loadBuildings)
onUnmounted(() => { detailSequence++; listAbort?.abort(); detailAbort?.abort() })
</script>

<template>
  <section class="city-explorer">
    <template v-if="!selectedId">
      <header class="catalog-header">
        <div><span class="eyebrow">CITYGML × INDOORGML</span><h1>건물 컬렉션</h1></div>
        <div class="metrics" aria-label="데이터 요소 개수">
          <div><strong>{{ loading ? '—' : format(buildings.length) }}</strong><span>건물</span></div>
          <div><strong>{{ loading ? '—' : format(totalSpaces) }}</strong><span>실내 공간</span></div>
        </div>
      </header>
      <div class="catalog-bar">
        <input v-model="query" class="search" type="search" aria-label="건물 검색" placeholder="건물 이름으로 검색" />
      </div>
      <div v-if="loading" class="status" role="status">적재된 건물과 실내 공간을 읽고 있습니다…</div>
      <div v-else-if="error" class="status" role="alert">{{ error }}<button class="action" @click="loadBuildings">다시 시도</button></div>
      <div v-else-if="!filtered.length" class="status">
        {{ buildings.length ? '검색 조건에 맞는 건물이 없습니다.' : '적재된 건물 데이터가 없습니다. 데이터 임포트 상태를 확인해주세요.' }}
        <button v-if="buildings.length" class="action" @click="query = ''">검색 초기화</button>
      </div>
      <div v-else class="building-grid">
        <button v-for="(building, index) in filtered" :key="building.id" class="building-card" @click="selectBuilding(building.id)">
          <div class="card-top"><span>{{ String(index + 1).padStart(2, '0') }}</span></div>
          <BuildingPreview :footprints="building.preview" :faces="building.previewFaces" :name="building.name" />
          <div class="card-body">
            <h2>{{ building.name }}</h2>
            <div class="card-stats"><span>공간 <b>{{ format(building.spaceCount) }}</b></span><span>연결 <b>{{ format(building.transitionCount) }}</b></span><span class="card-arrow" aria-hidden="true">↗</span></div>
          </div>
        </button>
      </div>
      <footer class="catalog-footer"><span>IndoorGML 실내 입체 개략도</span><RouterLink :to="{ name: 'Browser' }">범용 온톨로지 브라우저 ↗</RouterLink></footer>
    </template>
    <template v-else>
      <button class="return" @click="gallery">← 건물 컬렉션</button>
      <div v-if="detailLoading" class="status" role="status">건물의 공간과 연결을 구성하고 있습니다…</div>
      <div v-else-if="detailError" class="status" role="alert">{{ detailError }}<button class="action" @click="selectBuilding(selectedId)">다시 시도</button></div>
      <template v-else-if="detail">
        <header class="building-header">
          <div><h1>{{ detail.name }}</h1></div>
          <div class="metrics">
            <div><strong>{{ detail.levels.length }}</strong><span>층 그룹</span></div>
            <div><strong>{{ format(detail.spaceCount) }}</strong><span>실내 공간</span></div>
            <div><strong>{{ format(detail.transitionCount) }}</strong><span>공간 연결</span></div>
          </div>
        </header>
        <div class="workspace">
          <HierarchyTree :key="detail.id" :building="detail" :selected-uri="resourceUri" :selected-level="level" :selected-space="selectedSpace" :reveal-revision="revealRevision" :devices-by-room="devicesByRoom" @select="selectNode" @inspect="inspectResource" />
          <section class="paths" aria-labelledby="paths-title">
            <header>
              <h2 id="paths-title" ref="pathsHeading" tabindex="-1">IndoorGML:이동경로</h2>
              <p v-if="routeOrigin">{{ routeOrigin.name }}에서</p>
            </header>
            <ul v-if="destinations.length">
              <li v-for="destination in destinations" :key="JSON.stringify([destination.uri, destination.kind])">
                <button type="button" @pointerenter="hoveredPath = destination" @pointerleave="hoveredPath = null"
                  @focus="focusedPath = destination" @blur="focusedPath = null" @click="followPath(destination)">
                  <span>{{ routeKinds.get(destination.kind ?? '')?.label ?? '연결' }} → {{ destination.name }}<small>{{ destination.space ? detail.levels.find(l => l.id === destination.space?.levelId)?.label ?? '층 미지정' : 'IndoorGML 이동 노드' }}<template v-if="destination.route.length > 1"> · 중간 공간 {{ destination.route.length - 1 }}곳 경유</template></small></span>
                </button>
              </li>
            </ul>
            <p v-else class="paths-empty">{{ routeOrigin ? '직접 연결된 공간이 없습니다.' : '공간을 선택하면 연결된 공간이 표시됩니다.' }}</p>
          </section>
          <section class="spatial-column" aria-label="선택한 공간 도면">
            <div class="panel-title">
              <div><h2>{{ selectedSpace?.name ?? levelLabel }}</h2><span>{{ selectedSpace ? `${levelLabel} · ` : '' }}{{ visibleSpaces.length }}개 공간</span></div>
              <button v-if="selectedSpace?.cityUri" type="button" class="graph-link"
                aria-haspopup="dialog" @click="showRoomGraph">그래프로 보기</button>
              <label class="connection-toggle"><input v-model="connections" type="checkbox" />IndoorGML 모든 경로 표시</label>
            </div>
            <SpatialPlan :spaces="visibleSpaces" :transitions="detail.transitions" :all-floors="planLevel === '*'" :selected="selectedSpace?.uri ?? ''" :preview-uri="previewSpace?.uri" :preview-route="previewPath?.route" :show-connections="connections" :sensor-rooms="sensorRooms" :sensor-points="sensorPoints" @select="selectSpace" />
            <div class="model-panel">
              <BuildingPreview :footprints="[]" :faces="modelFaces" :highlighted="highlightedFaces" :name="levelLabel" />
            </div>
            <p v-if="previewPath" class="destination-preview">미리보기 · {{ previewPath.name }}<template v-if="previewPath.route.some(edge => !edge.coordinates?.length)"> · 일부 구간에 원본 경로 좌표가 없습니다.</template></p>
          </section>
          <SensorReadings :sensors="selectedSpace?.cityUri ? sensors : null" :loading="sensorsLoading && !!selectedSpace?.cityUri" :error="sensorsError" :space-name="selectedSpace?.name" @refresh="readingsRevision++" />
        </div>
        <footer class="workspace-note">층 이름과 소속은 CityGML의 CityObjectGroup 관계를 따릅니다.</footer>
      </template>
    </template>
    <GraphDialog ref="graphDialog" />
    <dialog ref="resourceDialog" class="resource-dialog" aria-labelledby="resource-dialog-title" @close="inspectedUri = ''">
      <header class="dialog-header">
        <h2 id="resource-dialog-title">{{ inspectedLabel }}</h2>
        <form method="dialog"><button class="dialog-close" autofocus aria-label="RDF 팝업 닫기">닫기 ×</button></form>
      </header>
      <label v-if="inspectedResources.length > 1" class="resource-choice">
        센서
        <select v-model="inspectedUri">
          <option v-for="resource in inspectedResources" :key="resource.uri" :value="resource.uri">{{ resource.name }}</option>
        </select>
      </label>
      <ResourceInspector v-if="inspectedUri" v-model:uri="inspectedUri" />
    </dialog>
  </section>
</template>

<style scoped>
.city-explorer {
  --domain-citygml: #3a2c25;
  --domain-indoorgml: #35283b;
  --domain-sta: #252e3e;
  --city-surface: #222222;
  --city-panel: #171717;
  --city-border: #41403c;
  --city-hover: #2d2c29;
  --city-selected: #362c21;
  --city-accent: #e9a14a;
  --city-text: #e4e0d7;
  --city-muted: #ada89d;
  --city-link: #d0c9bc;
  --city-focus: #f5ead9;
  --city-ink: #201a14;
  --city-space: #383734;
  --city-space-hover: #55514a;
  color: var(--city-text); padding: 10px 10px 30px; font-family: Inter,Pretendard,"Noto Sans KR",system-ui,sans-serif; }
.city-explorer * { box-sizing: border-box; }
button,input { font: inherit; }
button { cursor: pointer; }
a { color: var(--city-link); text-decoration: none; }
button:focus-visible,a:focus-visible,input:focus-visible { outline: 2px solid var(--city-focus); outline-offset: 3px; }
.catalog-header,.building-header { display: flex; justify-content: space-between; align-items: center; gap: 24px; padding: 12px 0 24px; border-bottom: 1px solid var(--city-border); }
.eyebrow { color: var(--city-link); font-size: 12px; letter-spacing: 1.6px; }
h1 { font-size: 28px; font-weight: 500; margin: 10px 0 0; overflow-wrap: anywhere; }
.metrics { display: flex; gap: 30px; flex: none; }
.metrics div { display: flex; align-items: baseline; gap: 9px; }
.metrics strong { font-size: 27px; font-weight: 400; }
.metrics span { color: var(--city-muted); font-size: 12px; }
.catalog-bar { display: flex; align-items: center; justify-content: space-between; gap: 20px; margin: 22px 0; }
.search { width: 250px; min-width: 0; background: var(--city-panel); border: 1px solid var(--city-border); border-radius: 2px; color: var(--city-text); padding: 11px 14px; font-size: 14px; }
.building-grid { display: grid; grid-template-columns: repeat(4,minmax(0,1fr)); gap: 18px; }
.building-card { display: block; text-align: left; background: var(--city-panel); border: 0; border-bottom: 1px solid var(--city-border); overflow: hidden; color: var(--city-text); transition: background .15s,border-color .15s; padding: 0; min-width: 0; }
.building-card:hover { background: var(--city-hover); border-color: var(--city-accent); }
.card-top { display: flex; justify-content: space-between; padding: 16px 18px 0; font-size: 12px; color: var(--city-link); }
.card-body { padding: 16px 18px; border-top: 1px solid var(--city-border); }
.card-body h2 { font-size: 16px; font-weight: 500; line-height: 1.5; overflow-wrap: anywhere; margin: 0 0 12px; }
.card-stats { display: flex; align-items: center; gap: 16px; font-size: 12px; color: var(--city-muted); }
.card-stats b { font-weight: 500; color: var(--city-text); margin-left: 4px; }
.card-arrow { margin-left: auto; font-size: 18px; color: var(--city-link); }
.catalog-footer { display: flex; justify-content: space-between; gap: 20px; font-size: 12px; color: var(--city-muted); padding-top: 25px; }
.status { padding: 70px 24px; color: var(--city-link); display: flex; justify-content: center; align-items: center; gap: 16px; flex-wrap: wrap; line-height: 1.8; }
.action { border: 1px solid var(--city-accent); background: var(--city-selected); color: var(--city-link); padding: 8px 14px; border-radius: 6px; }
.return { border: 0; background: none; color: var(--city-link); padding: 3px 0; font-size: 13px; margin-bottom: 3px; }
.building-header { padding: 2px 0 8px; margin-bottom: 10px; gap: 12px; }
.building-header h1 { font-size: 20px; margin-top: 2px; }
.building-header .metrics { gap: 16px; }
.building-header .metrics strong { font-size: 20px; }
.workspace { display: grid; grid-template-columns: minmax(154px,.5fr) minmax(159px,.52fr) minmax(0,1.15fr) minmax(448px,1.55fr); gap: 12px; align-items: start; }
.paths { min-width: 0; border-inline-start: 1px solid var(--city-border); overflow-wrap: anywhere; background: var(--domain-indoorgml); }
.paths header { padding: 10px 10px; border-bottom: 1px solid var(--city-border); }
.paths h2 { margin: 0; font-size: 14px; font-weight: 500; line-height: 24px; }
.paths h2:focus-visible { outline: 2px solid var(--city-focus); outline-offset: 3px; }
.paths p { color: var(--city-link); font-size: 14px; line-height: 1.5; }
.paths header p { margin: 7px 0 0; font-size: 12px; line-height: 18px; }
.paths-empty { margin: 14px 16px; }
.paths ul { list-style: none; margin: 0; padding: 6px; }
.paths button { display: flex; gap: 8px; align-items: center; justify-content: space-between; width: 100%; padding: 9px 10px; border: 0; background: none; color: inherit; font-size: 14px; text-align: left; }
.paths button:hover,.paths button:focus-visible { background: var(--city-hover); }
.paths small { display: block; margin-top: 4px; color: var(--city-link); font-size: 13px; }
.spatial-column { min-width: 0; }
.model-panel svg { display: block; width: 100%; max-height: 360px; background: var(--city-panel); border-block-end: 1px solid var(--city-border); }
.panel-title { display: flex; justify-content: space-between; gap: 8px; align-items: flex-start; flex-wrap: wrap; margin: 0; padding: 10px 0; }
.panel-title h2 { font-size: 16px; font-weight: 500; margin: 0 0 7px; line-height: 24px; }
.panel-title span { display: block; font-size: 12px; line-height: 18px; color: var(--city-muted); }
.panel-title .graph-link { font: inherit; font-size: 12px; color: var(--city-accent); padding: 4px 0; border: 0; background: transparent; cursor: pointer; }
.panel-title .graph-link:hover { text-decoration: underline; }
.workspace :deep(.hierarchy > header),.paths header,.panel-title,.workspace :deep(.readings > header) { min-height: 64px; }
.workspace :deep(.hierarchy > header) { padding: 10px 10px; }
.workspace :deep(.hierarchy > header h2) { line-height: 24px; }
.workspace :deep(.hierarchy > header span) { display: block; line-height: 18px; }
.connection-toggle { font-size: 12px; color: var(--city-link); display: flex; align-items: center; gap: 5px; white-space: nowrap; }
.connection-toggle input { accent-color: var(--city-accent); }
.workspace-note { color: var(--city-muted); font-size: 12px; line-height: 1.8; margin-top: 22px; }
.destination-preview { color: #ffe4a3; font-size: 14px; overflow-wrap: anywhere; }
.resource-dialog { width: min(780px,calc(100vw - 32px)); max-height: calc(100dvh - 48px); padding: 0; border: 1px solid var(--city-border); color: var(--city-text); background: var(--city-surface); }
.resource-dialog::backdrop { background: rgb(0 0 0 / .72); }
.dialog-header { display: flex; align-items: center; justify-content: space-between; gap: 20px; padding: 18px 22px; border-bottom: 1px solid var(--city-border); }
.dialog-header h2 { font-size: 18px; font-weight: 500; margin: 0; }
.dialog-close { background: transparent; color: var(--city-text); border: 1px solid var(--city-border); padding: 6px 10px; }
.resource-dialog :deep(.inspector > header) { display: none; }
.resource-dialog :deep(.properties) { max-height: none; }
.resource-choice { display: flex; align-items: center; gap: 12px; padding: 14px 22px; font-size: 13px; }
.resource-choice select { width: 100%; min-width: 0; background: var(--city-panel); color: var(--city-text); border: 1px solid var(--city-border); padding: 8px; }
@media(max-width:1200px) {
  .building-grid { grid-template-columns: repeat(3,minmax(0,1fr)); }
  .workspace { grid-template-columns: minmax(220px,.7fr) minmax(0,1.5fr); }
  .workspace>.spatial-column,.workspace>:last-child { grid-column: 1 / -1; }
  .metrics { gap: 20px; }
}
@media(max-width:800px) {
  .building-grid { grid-template-columns: repeat(2,minmax(0,1fr)); }
  .catalog-bar { align-items: stretch; flex-direction: column; }
  .search { width: 100%; }
  .workspace { grid-template-columns: 1fr; }
  .catalog-header,.building-header { align-items: flex-start; flex-direction: column; gap: 16px; }
  .building-header { gap: 6px; }
}
@media(max-width:500px) {
  .city-explorer { padding: 0 0 25px; }
  .building-grid { grid-template-columns: 1fr; }
  h1 { font-size: 25px; }
  .metrics { flex-wrap: wrap; gap: 18px; }
  .metrics strong { font-size: 23px; }
  .catalog-footer { flex-direction: column; gap: 10px; }
}
@media(prefers-reduced-motion:reduce) { .building-card { transition: none; } }
</style>
