export type Capability = { id: number; name: string; parameters: unknown }
export const commandLabels: Record<string, string> = { power: '전원', motor: '블라인드', level: '밝기', target_temp: '목표 온도', fan_speed: '풍량', ac_mode: '운전 모드' }
export const commandValues: Record<string, string> = { on: '켜기', off: '끄기', open: '열기', close: '닫기', stop: '정지', auto: '자동', low: '약', medium: '중', high: '강', cool: '냉방', dry: '제습', fan: '송풍', heat: '난방' }
type CommandField = {
  name: string
  label: string
  type: 'select' | 'boolean' | 'number' | 'json'
  options?: unknown[]
  min?: number
  max?: number
  unit?: string
}

function record(value: unknown): value is Record<string, unknown> {
  return value !== null && typeof value === 'object' && !Array.isArray(value)
}

export function commandFields(definition: unknown): CommandField[] {
  if (!record(definition) || !Array.isArray(definition.fields)) return []
  const fields: CommandField[] = []
  for (const field of definition.fields) {
    if (!record(field) || typeof field.name !== 'string' || !field.name) return []
    const name = field.name
    const label = commandLabels[name] ?? (typeof field.label === 'string' && field.label ? field.label : name)
    const constraint = record(field.constraint) ? field.constraint : {}
    const options = constraint.values ?? field.enum
    const type = String(field.type).toLowerCase()
    if (Array.isArray(options) && options.length) {
      fields.push({ name, label, type: 'select', options })
    } else if (type === 'boolean') {
      fields.push({ name, label, type: 'boolean' })
    } else if (['quantity', 'count', 'number', 'integer'].includes(type)) {
      const interval = Array.isArray(constraint.intervals) && constraint.intervals.length === 1
        ? constraint.intervals[0] : constraint.interval
      const min = constraint.min ?? field.min ?? (Array.isArray(interval) ? interval[0] : undefined)
      const max = constraint.max ?? field.max ?? (Array.isArray(interval) ? interval[1] : undefined)
      const unit = record(field.uom) ? field.uom.symbol ?? field.uom.code : field.unit
      fields.push({ name, label, type: 'number', min: typeof min === 'number' ? min : undefined,
        max: typeof max === 'number' ? max : undefined, unit: typeof unit === 'string' ? unit : undefined })
    } else {
      fields.push({ name, label, type: 'json' })
    }
  }
  return fields
}

function parseJson(text: string) {
  try { return JSON.parse(text) }
  catch { throw new Error('JSON 형식을 확인하세요.') }
}

export function commandParameters(fields: CommandField[], data: FormData): Record<string, unknown> {
  if (!fields.length) {
    const parameters = parseJson(String(data.get('parameters')))
    if (!record(parameters)) throw new Error('명령 매개변수를 JSON 객체로 입력하세요.')
    return parameters
  }
  const parameters: Record<string, unknown> = Object.create(null)
  for (const field of fields) {
    const raw = data.get(field.name)
    if (field.type === 'boolean') parameters[field.name] = raw !== null
    else if (typeof raw === 'string' && raw.trim()) {
      if (field.type === 'select') parameters[field.name] = field.options?.[Number(raw)]
      else if (field.type === 'number') parameters[field.name] = Number(raw)
      else parameters[field.name] = parseJson(raw)
    }
  }
  if (!Object.keys(parameters).length) throw new Error('명령 매개변수를 입력하세요.')
  return parameters
}

export async function sendCommand(device: string, capability: Capability, parameters: Record<string, unknown>) {
  if (!Number.isSafeInteger(capability.id)) throw new Error('명령 기능 번호를 확인하세요.')
  if (!window.confirm(`명령을 보내시겠습니까?\n장치: ${device}\n명령 기능: ${capability.name}\n매개변수: ${JSON.stringify(parameters)}`)) return
  const response = await fetch('/api/v1/tasks', {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ capabilityId: capability.id, parameters }),
  })
  if (!response.ok) {
    const text = await response.text()
    let message = text
    try {
      const error = JSON.parse(text)
      message = error.message || error.detail || error.error || text
    } catch { /* Preserve plain-text errors. */ }
    throw new Error(message || `HTTP ${response.status}`)
  }
  return await response.json() as { taskId: number; status: string | null }
}
