<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import type { CitySensors, CitySensorStream } from '../../api/city'
import ActuatorCommand from './ActuatorCommand.vue'
import { commandLabels as labels, commandValues as values } from '../../api/commands'

const emit = defineEmits<{ refresh: [] }>()
const props = defineProps<{ sensors: CitySensors | null; loading: boolean; error: string; spaceName?: string }>()
type Change = { previous: string; mark: string; label: string }
const changes = ref(new Map<string, Map<string, Change>>())
const lastReadings = new Map<string, CitySensorStream>()
const activeTab = ref<'sensor' | 'actuator'>('sensor')
const deviceGroups = computed(() => [
  { id: 'sensor', label: '센서', devices: props.sensors?.devices.filter(device => device.streams.length || !device.capabilities.length) ?? [] },
  { id: 'actuator', label: '액추에이터', devices: props.sensors?.devices.filter(device => device.capabilities.length) ?? [] },
] as const)
function moveTab(event: KeyboardEvent) {
  if (!['ArrowLeft', 'ArrowRight', 'Home', 'End'].includes(event.key)) return
  event.preventDefault()
  const next = event.key === 'Home' ? 'sensor' : event.key === 'End' ? 'actuator'
    : activeTab.value === 'sensor' ? 'actuator' : 'sensor'
  activeTab.value = next
  ;(event.currentTarget as HTMLElement).querySelector<HTMLElement>(`#sta-tab-${next}`)?.focus()
}
const taskStatuses: Record<string, string> = {
  created: '대기', running: '실행 중', completed: '완료', rejected: '거부', failed: '실패',
}
function commandText(parameters: Record<string, unknown> | null): string {
  if (!parameters || !Object.keys(parameters).length) return '명령 내용 없음'
  return Object.entries(parameters).map(([key, value]) => {
    const text = typeof value === 'string' && labels[key] ? (values[value] ?? value) : valueText(value)
    const unit = typeof value === 'number' ? (key === 'level' ? '%' : key === 'target_temp' ? '°C' : '') : ''
    return `${labels[key] ?? key} ${text}${unit}`
  }).join(' · ')
}

const statusText: Record<CitySensors['status'], string> = {
  disabled: '원격 관측 수집이 꺼져 있습니다.',
  waiting: '원격 관측을 기다리고 있습니다.',
  connected: '원격 관측 수신 중',
  auth_required: '원격 STA 인증 설정이 필요합니다.',
  unavailable: '원격 STA 연결을 확인하고 있습니다.',
}
function fields(result: unknown): [string, unknown][] {
  return result !== null && typeof result === 'object' && !Array.isArray(result)
    ? Object.entries(result) : [['result', result]]
}
function valueText(value: unknown): string {
  if (value === null || value === undefined) return '—'
  return typeof value === 'object' ? JSON.stringify(value) : String(value)
}
function displayFields(result: unknown, key: string) {
  const changed = changes.value.get(key)
  return fields(result).map(([field, value]) => ({ field, value, change: changed?.get(field) }))
}
watch(() => props.sensors?.devices, devices => {
  if (!devices?.length) return
  const nextChanges = new Map(changes.value)
  for (const stream of devices.flatMap(device => device.streams)) {
    if (!stream.time) continue
    const prior = lastReadings.get(stream.uri)
    lastReadings.set(stream.uri, stream)
    if (!prior) continue
    const priorFields = new Map(fields(prior.result))
    const updated = new Map<string, Change>()
    for (const [field, value] of fields(stream.result)) {
      if (!priorFields.has(field)) continue
      const old = priorFields.get(field)
      if (valueText(old) === valueText(value)) {
        const lastChange = nextChanges.get(stream.uri)?.get(field)
        if (lastChange) updated.set(field, lastChange)
        continue
      }
      const numeric = typeof old === 'number' && typeof value === 'number'
      updated.set(field, {
        previous: valueText(old),
        mark: numeric ? (value > old ? '↑' : '↓') : '•',
        label: numeric ? (value > old ? '상승' : '하락') : '변경',
      })
    }
    if (updated.size) nextChanges.set(stream.uri, updated)
    else nextChanges.delete(stream.uri)
  }
  changes.value = nextChanges
})
function observationTime(value: string): string {
  const date = new Date(value)
  return Number.isNaN(date.getTime()) ? value : date.toLocaleString('ko-KR')
}
</script>

<template>
  <section class="readings" aria-labelledby="sta-device-title" :aria-busy="loading">
    <header>
      <h2 id="sta-device-title">STA 2.0:장치 현황</h2>
      <span>{{ spaceName ?? '공간을 선택하세요' }}</span>
    </header>
    <p v-if="sensors" class="collection-status" role="status"><i :class="{ connected: sensors.status === 'connected' }"></i>{{ statusText[sensors.status] }}</p>
    <p v-if="error" class="feedback" role="status">{{ error }} 자동으로 다시 확인합니다.</p>
    <p v-if="loading && !sensors" class="feedback" role="status">센서 관측값을 불러오고 있습니다…</p>
    <p v-else-if="!spaceName" class="feedback">평면도나 공간 계층에서 방을 선택하면 최근 관측값을 확인할 수 있습니다.</p>
    <p v-else-if="!sensors || !sensors.devices.length" class="feedback">이 공간에 설치 위치로 연결된 장치가 없습니다.</p>
    <div v-if="sensors?.devices.length" class="device-tabs" role="tablist" aria-label="장치 종류" @keydown="moveTab">
      <button v-for="group in deviceGroups" :id="`sta-tab-${group.id}`" :key="group.id"
        type="button" role="tab" :aria-selected="activeTab === group.id"
        :aria-controls="`sta-panel-${group.id}`" :tabindex="activeTab === group.id ? 0 : -1"
        @click="activeTab = group.id">{{ group.label }} <span>{{ group.devices.length }}</span></button>
    </div>
    <section v-for="group in deviceGroups" :id="`sta-panel-${group.id}`" :key="group.id"
      class="device-group" role="tabpanel" :aria-labelledby="`sta-tab-${group.id}`"
      :hidden="activeTab !== group.id || !sensors?.devices.length">
      <template v-if="(activeTab === group.id || group.id === 'actuator') && sensors?.devices.length">
      <p v-if="!group.devices.length" class="command-note">이 공간에 연결된 {{ group.label }}가 없습니다.</p>
      <p v-else-if="group.id === 'actuator'" class="command-note">FROST 명령 처리 상태 기준입니다.</p>
      <div class="device-grid">
        <article v-for="device in group.devices" :key="device.uri" class="device">
          <h3>{{ device.name }}</h3>
          <details v-if="group.id === 'actuator'" class="capabilities">
            <summary>명령 기능 {{ device.capabilities.length }}개</summary>
            <ActuatorCommand v-for="capability in device.capabilityDetails" :key="capability.id"
              :device="device.name" :capability="capability" @sent="emit('refresh')" />
            <span v-if="!device.capabilityDetails?.length">{{ device.capabilities.join(' · ') }}</span>
          </details>
          <div v-if="group.id === 'actuator'" class="task">
            <template v-if="device.lastTask">
              <div class="task-heading"><span>마지막 명령</span><strong :class="{ failed: device.lastTask.status === 'failed' }">{{ taskStatuses[device.lastTask.status] ?? device.lastTask.status }}</strong></div>
              <p class="command">{{ commandText(device.lastTask.parameters) }}</p>
              <time v-if="device.lastTask.creationTime" :datetime="device.lastTask.creationTime">{{ observationTime(device.lastTask.creationTime) }}</time>
            </template>
            <p v-else class="command-note">수신한 명령 기록 없음</p>
            <div v-if="device.lastCompletedTask && device.lastCompletedTask.id !== device.lastTask?.id" class="completed-task">
              <span>마지막 완료 명령</span>
              <p class="command">{{ commandText(device.lastCompletedTask.parameters) }}</p>
              <time v-if="device.lastCompletedTask.creationTime" :datetime="device.lastCompletedTask.creationTime">{{ observationTime(device.lastCompletedTask.creationTime) }}</time>
            </div>
          </div>
          <section v-for="stream in group.id === 'sensor' ? device.streams : []" :key="stream.uri" class="stream">
            <div class="stream-heading">
              <h4>{{ stream.name }}</h4>
              <time v-if="stream.time" :datetime="stream.time">{{ observationTime(stream.time) }}</time>
            </div>
            <p v-if="stream.time === null" class="feedback">아직 수신한 관측값이 없습니다.</p>
            <dl v-else>
              <div v-for="{ field, value, change } in displayFields(stream.result, stream.uri)"
                :key="field" :class="{ changed: !!change }">
                <dt>{{ field }}</dt>
                <dd>{{ valueText(value) }}<span v-if="stream.units[field]" class="unit"> {{ stream.units[field] }}</span></dd>
                <small v-if="change" class="change-note">
                  <span aria-hidden="true">{{ change.mark }}</span> {{ change.label }} · 이전 {{ change.previous }}
                </small>
              </div>
            </dl>
          </section>
        </article>
      </div>
      </template>
    </section>
  </section>
</template>

<style scoped>
.readings { min-width: 0; container-type: inline-size; border-inline-start: 1px solid var(--city-border); overflow-wrap: anywhere; background: var(--domain-sta); }
.readings header { padding: 10px 10px; border-bottom: 1px solid var(--city-border); }
.readings h2 { font-size: 14px; font-weight: 500; margin: 0 0 3px; line-height: 24px; }
.readings header span { display: block; }
.readings header span,.feedback,.stream time,.task time { color: var(--city-muted); font-size: 11px; line-height: 1.4; }
.feedback { margin: 8px 10px; }
.collection-status { display: flex; align-items: center; gap: 6px; margin: 7px 10px; font-size: 11px; color: var(--city-muted); line-height: 1.4; }
.collection-status i { width: 6px; height: 6px; flex: none; border-radius: 50%; background: var(--city-muted); }
.collection-status i.connected { background: var(--city-accent); }
.device-tabs { display: flex; gap: 4px; margin: 0 8px 8px; border-bottom: 1px solid var(--city-border); }
.device-tabs button { padding: 5px 9px; border: 0; border-bottom: 2px solid transparent; background: transparent; color: var(--city-muted); cursor: pointer; font: inherit; font-size: 11px; }
.device-tabs button[aria-selected=true] { color: var(--city-text); border-bottom-color: var(--city-accent); }
.device-tabs button:focus-visible { outline: 2px solid var(--city-focus); outline-offset: -2px; }
.device-tabs span { margin-left: 3px; font-variant-numeric: tabular-nums; }
.device-group { padding: 0 8px 10px; }
.device-grid { display: grid; grid-template-columns: repeat(3,minmax(0,1fr)); gap: 6px; align-items: start; }
.device { min-width: 0; border: 1px solid var(--city-border); border-radius: 6px; padding: 8px; background: var(--city-panel); }
.device h3 { font-size: 11px; font-weight: 500; margin: 0 0 5px; line-height: 1.4; }
.capabilities { color: var(--city-link); font-size: 10px; margin: 0 0 6px; line-height: 1.4; }
.capabilities summary { cursor: pointer; }
.task-heading { display: flex; flex-wrap: wrap; gap: 4px; justify-content: space-between; font-size: 10px; color: var(--city-muted); }
.task-heading strong { color: var(--city-link); font-weight: 500; }
.task-heading strong.failed { color: #f0a1a1; }
.command { font-size: 12px; line-height: 1.4; margin: 4px 0; }
.command-note,.completed-task > span { font-size: 10px; line-height: 1.4; color: var(--city-muted); margin: 0 0 6px; }
.completed-task { margin-top: 6px; padding-top: 6px; border-top: 1px solid var(--city-border); }
.stream + .stream { margin-top: 10px; }
.stream-heading { display: flex; justify-content: space-between; align-items: baseline; flex-wrap: wrap; gap: 3px 6px; margin-bottom: 4px; }
.stream h4 { color: var(--city-link); font-size: 10px; font-weight: 400; margin: 0; }
.stream dl { display: grid; grid-template-columns: repeat(2,minmax(0,1fr)); gap: 3px 7px; margin: 0; }
.stream dl div { padding: 3px 0; min-width: 0; border-bottom: 1px solid var(--city-border); }
.stream dl .changed { border-bottom-color: var(--city-accent); }
.change-note { display: block; color: var(--city-accent); font-size: 10px; line-height: 1.4; }
.stream dt { color: var(--city-muted); font-size: 10px; margin-bottom: 1px; }
.stream dd { font-size: 15px; margin: 0; font-variant-numeric: tabular-nums; line-height: 1.3; }
.unit { color: var(--city-muted); font-size: 10px; }
@container (max-width: 419px) { .device-grid { grid-template-columns: repeat(2,minmax(0,1fr)); } }
@container (max-width: 319px) { .device-grid { grid-template-columns: 1fr; } }
</style>
