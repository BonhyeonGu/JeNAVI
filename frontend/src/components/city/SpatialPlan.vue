<script setup lang="ts">
import { computed } from 'vue'
import type { CitySensorPoint, Space, Transition } from '../../api/city'
const props = defineProps<{
  spaces: Space[]; transitions: Transition[]; allFloors: boolean; selected: string
  previewUri?: string; previewRoute?: Transition[]; showConnections: boolean
  sensorRooms?: Record<string, number>
  sensorPoints?: CitySensorPoint[]
}>()
const emit = defineEmits<{ select: [space: Space] }>()
const sensorCount = (space: Space) => space.cityUri ? props.sensorRooms?.[space.cityUri] ?? 0 : 0
const plan = computed(() => {
  const valid = props.spaces.filter(s => s.polygon.length >= 3)
  const visibleUris = new Set(props.spaces.map(s => s.uri))
  const allRoutes = props.transitions.filter(t => t.coordinates?.length >= 2 &&
    (props.allFloors || visibleUris.has(t.source) || visibleUris.has(t.target)))
  const previewRoutes = (props.previewRoute ?? []).filter(t => t.coordinates?.length >= 2)
  const points = [...valid.flatMap(s => s.polygon), ...allRoutes.flatMap(t => t.coordinates), ...previewRoutes.flatMap(t => t.coordinates)]
  if (!points.length) return { spaces: [], allRoutes: [], previewRoutes: [], sensors: [] }
  let minX = Infinity, maxX = -Infinity, minY = Infinity, maxY = -Infinity
  for (const p of points) { minX = Math.min(minX, p[0]!); maxX = Math.max(maxX, p[0]!); minY = Math.min(minY, p[1]!); maxY = Math.max(maxY, p[1]!) }
  const scale = Math.min(700 / Math.max(maxX - minX, 1), 400 / Math.max(maxY - minY, 1))
  const project = (p: number[]) => [400 + (p[0]! - (minX + maxX) / 2) * scale, 250 - (p[1]! - (minY + maxY) / 2) * scale]
  const svgPoints = (coords: number[][]) => coords.map(p => project(p).join(',')).join(' ')
  const projectRoute = (t: Transition) => ({ uri: t.uri, kind: t.kind, points: svgPoints(t.coordinates) })
  const rooms = new Map(valid.map(space => [space.cityUri, space]))
  const sensors = [...(props.sensorPoints ?? [])].sort((a, b) => Number(b.actuator) - Number(a.actuator)).flatMap(point => {
    const space = rooms.get(point.room)
    if (!space) return []
    const [x, y] = project([point.easting, point.northing])
    return [{ point, space, x, y }]
  })
  return {
    spaces: valid.map(space => ({ space, points: svgPoints(space.polygon) })),
    allRoutes: allRoutes.map(projectRoute),
    previewRoutes: previewRoutes.map(projectRoute),
    sensors,
  }
})
</script>
<template>
  <div class="plan">
    <svg
      v-if="plan.spaces.length || plan.previewRoutes.length || (showConnections && plan.allRoutes.length)"
      viewBox="0 0 800 500"
      role="group"
      aria-label="실내 공간 평면 개략도. 공간 계층에서도 선택할 수 있습니다."
    >
      <path
        v-for="n in 15"
        :key="`v${n}`"
        :d="`M${n * 50} 0V500`"
        class="grid"
      />
      <path
        v-for="n in 9"
        :key="`h${n}`"
        :d="`M0 ${n * 50}H800`"
        class="grid"
      />
      <polygon
        v-for="g in plan.spaces"
        :key="g.space.uri"
        :points="g.points"
        class="space"
        :class="{ selected: selected === g.space.uri, destination: previewUri === g.space.uri, passage: /door|transition|connection/i.test(g.space.kind) }"
        tabindex="0"
        role="button"
        :aria-label="`${g.space.name}${sensorCount(g.space) ? ` · 장치 ${sensorCount(g.space)}개 설치` : ''}`"
        :aria-pressed="selected === g.space.uri"
        @click="emit('select', g.space)"
        @keydown.enter.prevent="emit('select', g.space)"
        @keydown.space.prevent="emit('select', g.space)"
      >
        <title>{{ g.space.name }} · {{ g.space.kind }}<template v-if="sensorCount(g.space)"> · 장치 {{ sensorCount(g.space) }}개 설치</template></title>
      </polygon>
      <g
        v-if="showConnections"
        class="connections"
        aria-hidden="true"
      >
        <polyline
          v-for="route in plan.allRoutes"
          :key="route.uri"
          :points="route.points"
          :class="{ window: route.kind === 'window' }"
        />
      </g>
      <g v-if="plan.previewRoutes.length" class="route-preview" aria-label="IndoorGML 경로 미리보기">
        <polyline v-for="route in plan.previewRoutes" :key="route.uri" :points="route.points"
          :class="{ window: route.kind === 'window' }" />
      </g>
      <g v-for="sensor in plan.sensors" :key="`${sensor.point.uri}-${sensor.point.name}-${sensor.point.room}`"
        class="sensor-point" :class="{ actuator: sensor.point.actuator }"
        :transform="`translate(${sensor.x} ${sensor.y})`" tabindex="0" role="button"
        :aria-label="`${sensor.point.name} · ${sensor.point.actuator ? '액추에이터' : '센서'} · ${sensor.space.name}`"
        @click="emit('select', sensor.space)"
        @keydown.enter.prevent="emit('select', sensor.space)"
        @keydown.space.prevent="emit('select', sensor.space)">
        <title>{{ sensor.point.name }} · {{ sensor.point.actuator ? '액추에이터' : '센서' }} · {{ sensor.space.name }}</title>
        <polygon v-if="sensor.point.actuator" points="0,-10 9,5 -9,5" />
        <circle v-else r="4.5" />
      </g>
      <g transform="translate(752 24)" fill="var(--city-link)">
        <path
          d="M0 26V0M-4 8L0 0 4 8"
          fill="none"
          stroke="currentColor"
        />
        <text
          x="0"
          y="42"
          text-anchor="middle"
          font-size="11"
        >N</text>
      </g>
    </svg>
    <div v-else class="empty">
      이 높이에는 표시할 평면 기하가 없습니다.
      <br>
      아래 공간 목록에서 RDF를 확인할 수 있습니다.
    </div>
    <div class="caption">
      <span>
        <i></i>
        실내 공간
        <i class="active"></i>
        선택 공간
      </span>
      <span v-if="plan.sensors.some(({ point }) => !point.actuator)"><i class="sensor"></i>센서 설치 위치</span>
      <span v-if="plan.sensors.some(({ point }) => point.actuator)"><i class="actuator"></i>액추에이터 설치 위치</span>
      <span v-if="showConnections || plan.previewRoutes.length">IndoorGML 경로 · 점선은 창문</span>
      <span v-else>EPSG:5186 · 공간 개략도</span>
    </div>
  </div>
</template>
<style scoped>
.plan {
  --sensor-marker: #789dff;
  --actuator-marker: #58cde4;
  background: var(--city-panel);
  border-block: 1px solid var(--city-border);
  overflow: hidden;
}
.plan svg {
  display: block;
  width: 100%;
  min-height: 260px;
  max-height: 570px;
}
.grid {
  stroke: var(--city-link);
  stroke-width: .5;
  opacity: .07;
}
.space {
  fill: var(--city-space);
  stroke: #827e75;
  stroke-width: 1;
  cursor: pointer;
  transition: fill .15s;
}
.space.passage {
  fill: #494741;
  stroke: #a29a88;
}
.space:hover,.space:focus {
  fill: var(--city-space-hover);
  outline: none;
  stroke: var(--city-focus);
  stroke-width: 2;
}
.space.selected {
  fill: var(--city-accent);
  stroke: var(--city-focus);
  stroke-width: 2.5;
}
.space.destination {
  fill: #bc8634;
  stroke: #ffe4a3;
  stroke-width: 3;
}
.connections,.route-preview {
  pointer-events: none;
}
.connections polyline,.route-preview polyline {
  fill: none;
  stroke: #c7bead;
  stroke-width: 1.8;
  stroke-linecap: round;
  stroke-linejoin: round;
}
.route-preview polyline {
  stroke: #ffe4a3;
  stroke-width: 3.5;
}
.connections .window,.route-preview .window { stroke-dasharray: 5 4; }
.caption {
  display: flex;
  justify-content: space-between;
  gap: 12px;
  padding: 14px 18px;
  border-top: 1px solid var(--city-border);
  color: var(--city-muted);
  font-size: 12px;
  flex-wrap: wrap;
}
.caption i {
  display: inline-block;
  width: 8px;
  height: 8px;
  background: var(--city-space);
  border: 1px solid var(--city-accent);
  margin: 0 5px 0 8px;
}
.caption .active {
  background: var(--city-accent);
}
.caption .sensor {
  background: var(--sensor-marker);
  border-color: var(--sensor-marker);
  border-radius: 50%;
}
.caption .actuator {
  background: var(--actuator-marker);
  border-color: var(--actuator-marker);
  clip-path: polygon(50% 0, 100% 100%, 0 100%);
}
.sensor-point { color: var(--sensor-marker); fill: currentColor; stroke: var(--city-panel); stroke-width: 1.5; cursor: pointer; }
.sensor-point.actuator { color: var(--actuator-marker); }
.sensor-point:hover,.sensor-point:focus { stroke: currentColor; fill: var(--city-panel); stroke-width: 2; outline: none; }
.empty {
  padding: 90px 22px;
  text-align: center;
  color: var(--city-muted);
  line-height: 2;
}
</style>
