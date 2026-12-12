<script setup lang="ts">
import { computed, ref } from 'vue'
import { commandFields, commandParameters, commandValues, sendCommand, type Capability } from '../../api/commands'

const props = defineProps<{ device: string; capability: Capability }>()
const emit = defineEmits<{ sent: [] }>()
const fields = computed(() => commandFields(props.capability.parameters))
const sending = ref(false)
const result = ref('')
const failed = ref(false)

async function submit(event: SubmitEvent) {
  if (sending.value) return
  const data = new FormData(event.currentTarget as HTMLFormElement)
  sending.value = true
  try {
    const task = await sendCommand(props.device, props.capability, commandParameters(fields.value, data))
    if (!task) return
    failed.value = false
    result.value = `명령 번호 ${task.taskId} · 상태 ${task.status ?? '미확인'}`
    emit('sent')
  } catch (error) {
    failed.value = true
    result.value = error instanceof Error && !(error instanceof TypeError)
      ? error.message : '명령 결과를 확인할 수 없습니다. 다시 보내기 전에 마지막 명령을 확인하세요.'
  } finally {
    sending.value = false
  }
}
</script>

<template>
  <form @submit.prevent="submit">
    <fieldset :disabled="sending">
      <legend>{{ capability.name }}</legend>
      <label v-for="field in fields" :key="field.name">
        <span>{{ field.label }}{{ field.unit ? ` (${field.unit})` : '' }}</span>
        <select v-if="field.type === 'select'" :name="field.name">
          <option value="">선택 안 함</option>
          <option v-for="(option, index) in field.options" :key="index" :value="index">
            {{ typeof option === 'string' ? commandValues[option] ?? option : option }}
          </option>
        </select>
        <input v-else-if="field.type === 'boolean'" :name="field.name" type="checkbox" role="switch" />
        <input v-else-if="field.type === 'number'" :name="field.name" type="number"
          :min="field.min" :max="field.max" step="any" />
        <textarea v-else :name="field.name" rows="2" placeholder="JSON"></textarea>
      </label>
      <label v-if="!fields.length">명령 매개변수 (JSON)
        <textarea name="parameters" rows="3" required placeholder="{}"></textarea>
      </label>
      <button type="submit" :disabled="sending">{{ sending ? '보내는 중…' : '명령 보내기' }}</button>
    </fieldset>
    <div aria-live="polite" :class="{ failed }">{{ sending ? '보내는 중…' : result }}</div>
  </form>
</template>

<style scoped>
form { margin: 8px 0; color: var(--city-text); font-size: 11px; }
fieldset { margin: 0; padding: 0; border: 0; min-width: 0; }
legend { color: var(--city-link); padding: 0; max-width: 100%; }
label { display: block; margin: 6px 0; }
input, select, textarea, button { box-sizing: border-box; width: 100%; padding: 4px; font: inherit; color: inherit; background: var(--city-panel); border: 1px solid var(--city-border); border-radius: 4px; }
input[type=checkbox] { width: auto; vertical-align: middle; accent-color: var(--city-accent); }
button { cursor: pointer; border-color: var(--city-accent); }
button:disabled { cursor: wait; opacity: .65; }
:focus-visible { outline: 2px solid var(--city-focus); }
[aria-live]:not(:empty) { margin-top: 5px; color: var(--city-accent); }
[aria-live].failed { color: #f0a1a1; }
</style>
