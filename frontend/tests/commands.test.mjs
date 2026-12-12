import { test } from 'node:test'
import assert from 'node:assert/strict'
import { commandFields, commandParameters, sendCommand } from '../src/api/commands.ts'

const device = 'SMARTCITYLAB_LIGHT2'
const capability = {
  id: 10002, name: 'UNIQON_LIGHT_CONTROLLER_LIGHT2',
  parameters: { type: 'DataRecord', fields: [
    { name: 'power', type: 'Category', constraint: { values: ['on', 'off'] } },
    { name: 'level', type: 'Quantity', uom: { symbol: '%' }, constraint: { min: 0, max: 100 } },
  ] },
}

test('stored choices, numeric bounds, units and zero values survive confirmation and submission', async t => {
  const fields = commandFields(capability.parameters)
  assert.deepEqual(fields[0].options, ['on', 'off'])
  assert.deepEqual(fields[1], { name: 'level', label: '밝기', type: 'number', min: 0, max: 100, unit: '%' })
  const data = new FormData()
  data.set('power', '1')
  data.set('level', '0')
  const parameters = commandParameters(fields, data)
  assert.deepEqual({ ...parameters }, { power: 'off', level: 0 })
  const task = { taskId: 42, status: 'Running' }
  const fetch = t.mock.method(globalThis, 'fetch', async (url, init) => {
    assert.equal(url, '/api/v1/tasks')
    assert.equal(init.method, 'POST')
    assert.deepEqual(init.headers, { 'Content-Type': 'application/json' })
    assert.deepEqual(JSON.parse(init.body), { capabilityId: 10002, parameters: { power: 'off', level: 0 } })
    return Response.json(task, { status: 202 })
  })
  globalThis.window = { confirm: message => {
    for (const part of [device, capability.name, JSON.stringify(parameters)]) assert.ok(message.includes(part))
    return false
  } }
  t.after(() => { delete globalThis.window })
  await sendCommand(device, capability, parameters)
  assert.equal(fetch.mock.callCount(), 0)
  window.confirm = () => true
  assert.deepEqual(await sendCommand(device, capability, parameters), task)
  assert.equal(fetch.mock.callCount(), 1)
})

test('boolean switches and JSON fields preserve types, missing definitions require JSON objects', () => {
  const fields = commandFields({ fields: [{ name: 'enabled', type: 'Boolean' }, { name: 'settings', type: 'DataArray' }] })
  const data = new FormData()
  data.set('settings', '[1,2]')
  assert.deepEqual({ ...commandParameters(fields, data) }, { enabled: false, settings: [1, 2] })
  data.set('enabled', 'on')
  assert.equal(commandParameters(fields, data).enabled, true)
  data.set('parameters', '[]')
  assert.throws(() => commandParameters(commandFields(null), data), /JSON/)
  data.set('parameters', '{"motor":"stop"}')
  assert.deepEqual(commandParameters([], data), { motor: 'stop' })
})

test('server reasons are displayed verbatim without retries', async t => {
  globalThis.window = { confirm: () => true }
  t.after(() => { delete globalThis.window })
  const errors = [
    [503, 'Command API is not configured'], [401, 'Command bearer token required'],
    [403, 'Command requests require HTTPS or a loopback connection'],
    [400, 'Plane rejected command parameters against the capability definition'],
  ]
  const fetch = t.mock.method(globalThis, 'fetch', async () => {
    const [status, message] = errors[fetch.mock.callCount()]
    return Response.json({ message }, { status })
  })
  for (const [, message] of errors) {
    await assert.rejects(sendCommand(device, capability, { power: 'off' }), { message })
  }
  assert.equal(fetch.mock.callCount(), errors.length)
})
