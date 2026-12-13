import { test } from 'node:test'
import assert from 'node:assert/strict'
import { colours, datastreams, isStaEntity, namespaces as ns, nodeTriples, prefixed,
  roomGraph, sourceEntity, streamHistory, visibleGraph } from '../src/api/staGraph.ts'
import { layout } from '../src/components/graph/layout.ts'

const room = ns.citygml + 'lab_pre#GML_room'
const building = ns.citygml + 'lab_pre#GML_building'
const cell = ns.indoorgml + 'dataset/C_room'
const state = ns.indoorgml + 'dataset/S_room'
const door = ns.indoorgml + 'dataset/B_door'
const thing = ns.sta + 'Things(98)'
const stream = ns.sta + 'Datastreams(31)'
const sensor = ns.sta + 'Sensors(69)'
const feature = ns.sta + 'Features(49)'
const location = ns.sta + 'Locations(1)'
const located = ns.citylink + 'locatedInCityObject'
const corresponds = ns.citylink + 'correspondsToCityObject'
const observed = ns.sensorthings + 'observedProperty'
const type = ns.rdf + 'type'
const thingClass = ns.sensorthings + 'Thing'
const observationClass = ns.sensorthings + 'Observation'
const signal = new AbortController().signal

function mockQuery(t, target, rows) {
  t.mock.method(globalThis, 'fetch', async (url, options) => {
    assert.equal(url, '/api/query')
    assert.equal(options.method, 'POST')
    assert.equal(options.signal, signal)
    const body = JSON.parse(options.body)
    assert.equal(body.target, target)
    assert.match(body.query, /SELECT /)
    return Response.json({ status: 'ok', data: { rows: rows(body.query) } })
  })
}

test('room, inspector and history queries reject unsafe IRI delimiters before requesting data', async t => {
  mockQuery(t, 'ontology', () => [])
  const unsafe = room + '> } #'
  await assert.rejects(roomGraph(unsafe, signal))
  await assert.rejects(nodeTriples(unsafe, signal))
  await assert.rejects(streamHistory(unsafe, signal))
  assert.equal(fetch.mock.callCount(), 0)
})

test('room traversal uses bounded batches with real links, shared classes and no literal nodes', async t => {
  const role = ns.citygml + 'lab_pre#CG2_role'
  const floor = ns.citygml + 'lab_pre#CG2_floor'
  const seen = []
  mockQuery(t, 'ontology', query => {
    assert.doesNotMatch(query, /abstractGenericAttribute|hasGeometry|lod4MultiSurface|externalReference|coordinate/)
    seen.push(query)
    if (seen.length === 1) {
      assert.ok(query.includes('VALUES ?o { <' + room + '> }'))
      return [
        [building, ns.bldg + 'AbstractBuilding.interiorRoom', room],
        [role, ns.grp + 'Role.groupMember', room],
        [cell, corresponds, room],
        [thing, located, room],
        [feature, ns.citylink + 'representsCityObject', room],
      ]
    }
    if (seen.length === 2) {
      assert.ok(query.includes('VALUES ?o { <' + role + '> }'))
      assert.ok(query.includes(ns.grp + 'CityObjectGroup.groupMember'))
      assert.ok(query.includes('VALUES ?s { <' + cell + '> }'))
      assert.ok(query.includes('VALUES ?o { <' + cell + '> }'))
      assert.ok(query.includes('VALUES ?o { <' + thing + '> }'))
      assert.ok(query.includes('VALUES ?o { <' + feature + '> }'))
      assert.ok(query.includes('FILTER(isIRI(?o))'))
      assert.ok(query.includes('FILTER(isIRI(?s))'))
      assert.ok(!query.includes(building))
      return [
        [cell, ns.igml + 'duality', state],
        [floor, ns.grp + 'CityObjectGroup.groupMember', role],
        [state, ns.igml + 'duality', cell],
        [cell, ns.igml + 'partialboundedBy', door],
        [thing, ns.sensorthings + 'hasLocation', location],
        [stream, ns.sensorthings + 'thing', thing],
        [stream, ns.sensorthings + 'proximateFeatureOfInterest', feature],
        [stream, ns.sensorthings + 'proximateFeatureOfInterest', feature],
      ]
    }
    if (seen.length === 3) {
      assert.ok(query.includes('VALUES ?s { <' + stream + '> }'))
      for (const forbidden of [state, door, location, feature, building, floor]) assert.ok(!query.includes(forbidden))
      return [[stream, ns.sensorthings + 'sensor', sensor]]
    }
    assert.ok(query.includes('isLiteral(?o)'))
    return [
      [room, type, ns.bldg + 'Room'],
      [cell, type, ns.igml + 'GeneralSpace'],
      [cell, ns.igml + 'name', '실내테스트실'],
      [thing, ns.sensorthings + 'name', 'SMARTCITYLAB_INDOOR_TESTROOM'],
      [thing, type, thingClass],
      [stream, type, ns.sensorthings + 'Datastream'],
    ]
  })
  const graph = await roomGraph(room, signal)
  assert.equal(seen.length, 4)
  assert.deepEqual(graph.nodes[0], { uri: room })
  assert.deepEqual(graph.nodes.find(node => node.uri === cell), { uri: cell, name: '실내테스트실' })
  assert.deepEqual(graph.nodes.find(node => node.uri === thing), { uri: thing, name: 'SMARTCITYLAB_INDOOR_TESTROOM' })
  assert.ok(graph.nodes.some(node => node.uri === ns.bldg + 'Room' && node.isClass))
  assert.ok(!graph.nodes.some(node => node.uri === '실내테스트실'))
  assert.deepEqual(datastreams(graph), [stream])
  assert.ok(graph.edges.some(edge => edge.s === cell && edge.p === corresponds && edge.o === room))
  assert.ok(graph.edges.some(edge => edge.s === state && edge.p === ns.igml + 'duality' && edge.o === cell))
  assert.equal(graph.edges.filter(edge => edge.s === stream && edge.o === feature).length, 1)
  assert.ok(graph.edges.some(e => e.s === floor && e.p === ns.grp + 'CityObjectGroup.groupMember' && e.o === role))
  const city = layout(graph, room).nodes.filter(n => !n.isClass && n.column === 0).sort((a, b) => a.y - b.y)
  const order = city.map(n => n.uri)
  assert.ok(order.includes(floor) && order.includes(role))
  assert.equal(Math.abs(order.indexOf(floor) - order.indexOf(role)), 1)
})

test('grouping shows three sorted neighbours, keeps shared types and toggles directions independently', () => {
  const names = ['Z', 'E', 'C', 'B', 'A']
  const devices = names.map((name, i) => ({ uri: ns.sta + 'Things(' + (i + 1) + ')', name }))
  const properties = names.slice(1).map((name, i) => ({ uri: ns.sta + 'ObservedProperties(' + (i + 1) + ')', name }))
  const graph = {
    nodes: [{ uri: room }, ...devices, { uri: thingClass, isClass: true }, { uri: stream }, ...properties],
    edges: [
      ...devices.map(({ uri }) => ({ s: uri, p: located, o: room })),
      ...devices.map(({ uri }) => ({ s: uri, p: type, o: thingClass })),
      { s: stream, p: ns.sensorthings + 'thing', o: devices[4].uri },
      ...properties.map(({ uri }) => ({ s: stream, p: observed, o: uri })),
    ],
  }
  const collapsed = visibleGraph(graph, {}, new Set())
  const namesOf = (nodes, family) => nodes.filter(node => node.uri.startsWith(ns.sta + family + '(')).map(node => node.name).sort()
  assert.deepEqual(namesOf(collapsed.nodes, 'Things'), ['A', 'B', 'C'])
  assert.deepEqual(namesOf(collapsed.nodes, 'ObservedProperties'), ['A', 'B', 'C', 'E'])
  assert.equal(collapsed.edges.filter(edge => edge.p === type).length, 3)
  assert.equal(collapsed.nodes.filter(node => node.uri === thingClass).length, 1)
  const devicesToggle = collapsed.nodes.find(node => node.group && node.name === '+2 citylink:locatedInCityObject')
  assert.ok(devicesToggle)
  assert.ok(!collapsed.nodes.some(node => node.group && node.name.includes('observedProperty')))

  const expanded = visibleGraph(graph, {}, new Set([devicesToggle.group]))
  assert.deepEqual(namesOf(expanded.nodes, 'Things'), [...names].sort())
  assert.deepEqual(namesOf(expanded.nodes, 'ObservedProperties'), ['A', 'B', 'C', 'E'])
  assert.equal(expanded.edges.filter(edge => edge.p === type).length, 5)
  assert.ok(expanded.nodes.some(node => node.group === devicesToggle.group && node.name === '−2 citylink:locatedInCityObject'))
  assert.deepEqual(visibleGraph(graph, {}, new Set()), collapsed)
})

test('parallel Thing and Feature paths retain a collapse marker after either group opens', () => {
  const devices = Array.from({ length: 6 }, (_, i) => ns.sta + 'Things(' + i + ')')
  const streams = devices.map((_, i) => ns.sta + 'Datastreams(' + i + ')')
  const graph = {
    nodes: [room, feature, ...devices, ...streams].map(uri => ({ uri })),
    edges: [
      { s: feature, p: ns.citylink + 'representsCityObject', o: room },
      ...devices.flatMap((o, i) => [
        { s: o, p: located, o: room },
        { s: streams[i], p: ns.sensorthings + 'thing', o },
        { s: streams[i], p: ns.sensorthings + 'proximateFeatureOfInterest', o: feature },
      ]),
    ],
  }
  const open = new Set()
  const collapsed = visibleGraph(graph, {}, open)
  const markers = collapsed.nodes.filter(n => n.group)
  assert.deepEqual(markers.map(n => n.name).sort(), ['+3 citylink:locatedInCityObject', '+3 sensorthings:proximateFeatureOfInterest'])
  assert.equal(collapsed.nodes.filter(n => devices.includes(n.uri)).length, 3)
  for (const marker of markers) {
    open.add(marker.group)
    const expanded = visibleGraph(graph, {}, open)
    assert.equal(expanded.nodes.filter(n => devices.includes(n.uri)).length, 6)
    const toggle = expanded.nodes.find(n => n.group === marker.group)
    assert.equal(toggle.name, marker.name.replace('+', '−'))
    open.delete(toggle.group)
    assert.deepEqual(visibleGraph(graph, {}, open), collapsed)
  }
})

test('room markers count only Things still hidden after following shared actuators and feature streams', () => {
  const things = Array.from({ length: 22 }, (_, i) => ns.sta + 'Things(' + (i + 1) + ')')
  const actuator = ns.sta + 'Actuators(1)'
  const edges = [
    ...things.map(s => ({ s, p: located, o: room })),
    { s: feature, p: ns.citylink + 'representsCityObject', o: room },
    ...things.slice(0, 4).flatMap((o, i) => {
      const s = ns.sta + 'TaskingCapabilities(' + i + ')'
      return [{ s, p: ns.sensorthings + 'thing', o }, { s, p: ns.sensorthings + 'actuator', o: actuator }]
    }),
    ...things.slice(4, 8).flatMap((o, i) => {
      const s = ns.sta + 'Datastreams(' + i + ')'
      return [{ s, p: ns.sensorthings + 'thing', o }, { s, p: ns.sensorthings + 'proximateFeatureOfInterest', o: feature }]
    }),
  ]
  const nodes = [...new Set([room, ...edges.flatMap(e => [e.s, e.o])])].map(uri => ({ uri }))
  const graph = { nodes, edges }
  const check = (visible, count) => {
    const shown = visible.nodes.filter(n => things.includes(n.uri)).map(n => n.uri)
    assert.equal(shown.length, count)
    assert.deepEqual(visible.edges.filter(e => e.p === located && e.o === room && things.includes(e.s))
      .map(e => e.s).sort(), shown.sort())
  }
  const collapsed = visibleGraph(graph, {}, new Set())
  check(collapsed, 8)
  const toggle = collapsed.nodes.find(n => n.group)
  assert.equal(toggle.name, '+14 citylink:locatedInCityObject')
  const expanded = visibleGraph(graph, {}, new Set([toggle.group]))
  check(expanded, 22)
  assert.equal(expanded.nodes.find(n => n.group === toggle.group).name, '−14 citylink:locatedInCityObject')

  const allReachable = visibleGraph({ nodes, edges: edges.filter(e => !things.slice(8).includes(e.s)) }, {}, new Set())
  check(allReachable, 8)
  assert.ok(!allReachable.nodes.some(n => n.group))
  const oneRemaining = visibleGraph({ nodes, edges: edges.filter(e => !things.slice(9).includes(e.s)) }, {}, new Set())
  check(oneRemaining, 9)
  assert.ok(!oneRemaining.nodes.some(n => n.group))
})

test('only supported canonical source entities have a JSON inspector', () => {
  for (const collection of ['Things', 'Datastreams', 'Sensors', 'ObservedProperties', 'Observations',
    'TaskingCapabilities', 'Actuators', 'Locations', 'Features', 'FeatureTypes']) {
    assert.equal(isStaEntity(ns.sta + collection + '(1)'), true)
  }
  for (const suffix of ['Tasks(1)', 'featuretypes(1)', 'Things(1)/Locations', 'Things(9223372036854775808)']) {
    assert.equal(isStaEntity(ns.sta + suffix), false)
  }
})

test('observation labels include the local date only for other days', () => {
  const today = new Date()
  today.setHours(11, 15, 18, 0)
  const earlier = new Date(today)
  earlier.setDate(today.getDate() - 1)
  const label = date => layout({ nodes: [{ uri: room, time: date.toISOString(), name: 'value' }], edges: [] }, room).nodes[0].detail
  assert.equal(label(today), 'value · 11:15:18')
  assert.equal(label(earlier), 'value · ' + (earlier.getMonth() + 1) + '. ' + earlier.getDate() + '. 11:15:18')
})

test('prefixing covers the MCP and standard RDF namespaces and preserves domain colours', () => {
  assert.deepEqual(Object.keys(ns), [
    'citygml', 'indoorgml', 'sta', 'igml', 'citylink', 'sensorthings', 'bridge', 'core', 'bldg', 'gen', 'grp', 'app', 'tran', 'rdf',
    'owl', 'rdfs', 'xsd', 'skos', 'geo',
  ])
  for (const [prefix, base] of Object.entries(ns)) assert.equal(prefixed(base + 'test'), prefix + ':test')
  assert.equal(prefixed('http://www.w3.org/2002/07/owl#NamedIndividual'), 'owl:NamedIndividual')
  assert.equal(prefixed('http://www.w3.org/2000/01/rdf-schema#label'), 'rdfs:label')
  assert.equal(prefixed('http://www.w3.org/2001/XMLSchema#dateTime'), 'xsd:dateTime')
  assert.equal(prefixed('http://www.w3.org/2004/02/skos/core#prefLabel'), 'skos:prefLabel')
  assert.equal(prefixed('http://www.opengis.net/ont/geosparql#hasGeometry'), 'geo:hasGeometry')
  assert.equal(prefixed(thing), 'sta:Things(98)')
  assert.equal(prefixed(thingClass), 'sensorthings:Thing')
  assert.equal(prefixed('https://unfamiliar.org/short'), '<https://unfamiliar.org/short>')
  const long = 'https://unfamiliar.org/' + 'x'.repeat(100) + '/last'
  assert.match(prefixed(long), /^<https:\/\/unfamiliar\.org\/.*….*\/last>$/)
  assert.ok(prefixed(long).length < long.length)
  assert.equal(prefixed('실내테스트실'), '실내테스트실')
  assert.equal(isStaEntity(thing), true)
  assert.equal(isStaEntity(thingClass), false)
  for (const uri of [room, ns.bldg + 'Room', ns.grp + 'Role']) {
    assert.deepEqual(colours(uri), { fill: '#3a2c25', stroke: '#e9a14a' })
  }
  for (const uri of [thing, thingClass]) assert.deepEqual(colours(uri), { fill: '#252e3e', stroke: '#789dff' })
  assert.equal(colours(cell).fill, '#35283b')
  assert.deepEqual(colours(cell), colours(ns.igml + 'GeneralSpace'))
})

test('layout signs shortest instance hops by domain and places classes above the instance columns', () => {
  const role = ns.citygml + 'lab_pre#GroupRole'
  const capability = ns.sta + 'TaskingCapabilities(2)'
  const actuator = ns.sta + 'Actuators(3)'
  const featureType = ns.sta + 'FeatureTypes(1)'
  const properties = Array.from({ length: 5 }, (_, i) => ns.sta + 'ObservedProperties(' + (i + 1) + ')')
  const graph = {
    nodes: [
      room, building, role, cell, door, state, thing, feature, stream, location, capability, actuator, sensor,
      featureType, ...properties,
    ].map(uri => ({ uri })).concat([{ uri: thingClass, isClass: true }, { uri: ns.bldg + 'Room', isClass: true }]),
    edges: [
      { s: building, p: ns.bldg + 'AbstractBuilding.interiorRoom', o: room },
      { s: role, p: ns.grp + 'Role.groupMember', o: room },
      { s: cell, p: corresponds, o: room },
      { s: cell, p: ns.igml + 'duality', o: state },
      { s: cell, p: ns.igml + 'partialboundedBy', o: door },
      { s: thing, p: located, o: room },
      { s: feature, p: ns.citylink + 'representsCityObject', o: room },
      { s: stream, p: ns.sensorthings + 'proximateFeatureOfInterest', o: feature },
      { s: stream, p: ns.sensorthings + 'thing', o: thing },
      { s: capability, p: ns.sensorthings + 'thing', o: thing },
      { s: capability, p: ns.sensorthings + 'actuator', o: actuator },
      { s: thing, p: ns.sensorthings + 'hasLocation', o: location },
      { s: feature, p: ns.sensorthings + 'featureType', o: featureType },
      { s: stream, p: ns.sensorthings + 'sensor', o: sensor },
      ...properties.map(uri => ({ s: stream, p: observed, o: uri })),
      { s: thing, p: type, o: thingClass },
      { s: room, p: type, o: ns.bldg + 'Room' },
    ],
  }
  const visible = visibleGraph(graph, {}, new Set())
  const initial = layout(visible, room)
  const byUri = new Map(initial.nodes.map(node => [node.uri, node]))
  for (const [column, uris] of [
    [-2, [door, state]], [-1, [cell]], [0, [room, building, role]], [1, [thing, feature]],
    [2, [stream, location, featureType, capability]], [3, [sensor, actuator, ...properties.slice(0, 3)]],
  ]) {
    for (const uri of uris) assert.equal(byUri.get(uri)?.column, column, uri)
  }
  assert.equal(byUri.get(room).y, 0)
  const pitch = byUri.get(thing).x - byUri.get(room).x
  assert.ok(pitch > 0)
  for (const node of initial.nodes.filter(node => !node.isClass)) {
    assert.equal(node.x, byUri.get(room).x + node.column * pitch)
  }
  const classes = initial.nodes.filter(node => node.isClass)
  assert.equal(new Set(classes.map(node => node.y)).size, 1)
  const firstDataRow = Math.min(...initial.nodes.filter(node => !node.isClass).map(node => node.y - node.height / 2))
  assert.ok(classes.every(node => node.y + node.height / 2 < firstDataRow))
  assert.equal(byUri.get(ns.bldg + 'Room').x, byUri.get(room).x)
  assert.equal(byUri.get(thingClass).x, byUri.get(thing).x)

  const toggle = initial.nodes.find(node => node.group)
  assert.equal(toggle.column, 3)
  const expanded = layout(visibleGraph(graph, {}, new Set([toggle.group])), room, initial)
  assert.ok(properties.every(uri => expanded.nodes.some(node => node.uri === uri && node.column === 3)))
  for (const node of expanded.nodes.filter(node => !node.isClass && node.column !== 3)) {
    const previous = byUri.get(node.uri)
    assert.deepEqual([node.x, node.y], [previous.x, previous.y], node.uri)
  }
})

test('a reverse group on a shared sensor occupies the column of its Datastreams', () => {
  const streams = Array.from({ length: 5 }, (_, i) => ns.sta + 'Datastreams(' + (i + 1) + ')')
  const things = streams.map((_, i) => ns.sta + 'Things(' + (i + 1) + ')')
  const graph = {
    nodes: [room, sensor, ...streams, ...things].map(uri => ({ uri })),
    edges: streams.flatMap((s, i) => [
      { s: things[i], p: located, o: room },
      { s, p: ns.sensorthings + 'thing', o: things[i] },
      { s, p: ns.sensorthings + 'sensor', o: sensor },
    ]),
  }
  const visible = visibleGraph(graph, {}, new Set())
  const result = layout(visible, room)
  const toggle = result.nodes.find(n => n.name === '+2 sensorthings:sensor')
  assert.equal(toggle.column, 2)
  assert.equal(result.nodes.find(n => n.uri === sensor).column, 3)
})

test('column order groups children by vertical parent position, then by name and IRI', () => {
  const firstThing = ns.sta + 'Things(20)'
  const secondThing = ns.sta + 'Things(10)'
  const firstA = ns.sta + 'Datastreams(8)'
  const firstB = ns.sta + 'Datastreams(9)'
  const firstZ = ns.sta + 'Datastreams(3)'
  const secondA = ns.sta + 'Datastreams(1)'
  const graph = {
    nodes: [
      { uri: room }, { uri: secondThing, name: 'Second' }, { uri: firstThing, name: 'First' },
      { uri: firstZ, name: 'Zoo' }, { uri: firstB, name: 'Alpha' },
      { uri: secondA, name: 'Aardvark' }, { uri: firstA, name: 'Alpha' },
    ],
    edges: [
      { s: secondThing, p: located, o: room },
      { s: firstThing, p: located, o: room },
      ...[firstZ, firstB, firstA].map(s => ({ s, p: ns.sensorthings + 'thing', o: firstThing })),
      { s: secondA, p: ns.sensorthings + 'thing', o: secondThing },
    ],
  }
  const result = layout(graph, room)
  const orderedUris = column => result.nodes.filter(node => node.column === column)
    .sort((left, right) => left.y - right.y).map(node => node.uri)
  assert.deepEqual(orderedUris(1), [firstThing, secondThing])
  assert.deepEqual(orderedUris(2), [firstA, firstB, firstZ, secondA])
})

test('archive queries keep the latest three, use actual RDF types and update the count', async t => {
  const resultCases = [
    ['{"humidity":55,"occupancy":1,"co2":581,"temperature":24.25}', '온도 24.25 ℃'],
    ['{"humidity":55,"temperature":null,"co2":581}', 'CO₂ 581 ppm'],
    ['{"occupancy":3,"humidity":55.25}', '습도 55.25 %'],
    ['{"occupancy":0,"exit_count":1}', '인원 0 명'],
    ['{"occupied":false,"co":0,"tvoc":5}', 'co 0'],
  ]
  const rows = resultCases.map(([raw], i) => [
    ns.sta + 'Observations(' + (100 - i) + ')', '2026-12-11T19:0' + (5 - i) + ':43Z', raw, observationClass,
  ])
  let queryRows = rows.slice(0, 3)
  let count = 35240
  mockQuery(t, 'archive', query => {
    assert.ok(query.includes('<' + stream + '>'))
    assert.doesNotMatch(query, /sensorthings:name|\?name/)
    if (query.includes('COUNT(?o)')) return [[String(count)]]
    assert.match(query, /sensorthings:phenomenonTime\/sensorthings:inXSDDateTime \?t/)
    assert.match(query, /ORDER BY DESC\(\?t\).* LIMIT 3/)
    assert.match(query, /\?o a \?type/)
    return queryRows
  })
  const current = await streamHistory(stream, signal)
  assert.equal(current.count, count)
  assert.deepEqual(current.observations.map(reading => reading.name), resultCases.slice(0, 3).map(([, name]) => name))
  const incoming = ns.sta + 'Observations(101)'
  queryRows = [[incoming, '2026-12-11T19:06:43Z', '{"temperature":25}', observationClass], ...rows.slice(0, 2)]
  count++
  const updated = await streamHistory(stream, signal)
  assert.equal(updated.count, 35241)
  assert.deepEqual(updated.observations.map(reading => reading.uri), [incoming, ...current.observations.slice(0, 2).map(reading => reading.uri)])
  assert.equal(updated.observations[0].time, queryRows[0][1])
  const otherStream = ns.sta + 'Datastreams(32)'
  const base = {
    nodes: [{ uri: room }, { uri: thing }, { uri: stream }, { uri: otherStream }, { uri: sensor }],
    edges: [
      { s: thing, p: located, o: room },
      { s: stream, p: ns.sensorthings + 'thing', o: thing },
      { s: otherStream, p: ns.sensorthings + 'thing', o: thing },
      { s: stream, p: ns.sensorthings + 'sensor', o: sensor },
    ],
  }
  const otherReading = { ...current.observations[0], uri: ns.sta + 'Observations(200)' }
  const otherHistory = { count: 1, observations: [otherReading] }
  const original = visibleGraph(base, { [stream]: current, [otherStream]: otherHistory }, new Set())
  const graph = visibleGraph(base, { [stream]: updated, [otherStream]: otherHistory }, new Set())
  assert.equal(graph.nodes.find(node => node.uri === stream).count, 35241)
  assert.ok(graph.nodes.some(node => node.uri === observationClass && node.isClass))
  assert.ok(graph.edges.some(edge => edge.s === incoming && edge.p === type && edge.o === observationClass))
  assert.ok(graph.edges.some(edge => edge.s === incoming && edge.p === ns.sensorthings + 'datastream' && edge.o === stream))

  const initialLayout = layout(original, room)
  assert.deepEqual(layout(original, room), initialLayout)
  const updatedLayout = layout(graph, room, initialLayout)
  const before = new Map(initialLayout.nodes.map(node => [node.uri, [node.x, node.y]]))
  const after = new Map(updatedLayout.nodes.map(node => [node.uri, [node.x, node.y]]))
  const previousGroup = current.observations.map(node => before.get(node.uri))
  assert.ok(previousGroup[0][1] < previousGroup[1][1] && previousGroup[1][1] < previousGroup[2][1])
  assert.deepEqual(updated.observations.map(node => after.get(node.uri)), previousGroup)
  const changedGroup = new Set(updated.observations.map(node => node.uri))
  for (const [uri, position] of after) {
    if (!changedGroup.has(uri)) assert.deepEqual(position, before.get(uri), uri)
  }

  queryRows = rows.slice(-2)
  const fallback = await streamHistory(stream, signal)
  assert.deepEqual(fallback.observations.map(reading => reading.name), resultCases.slice(-2).map(([, name]) => name))
  queryRows = []
  count = 0
  assert.deepEqual(await streamHistory(stream, signal), { count: 0, observations: [] })
})

test('inspector distinguishes a resource from a literal containing the same text', async t => {
  mockQuery(t, 'ontology', query => {
    assert.match(query, /isIRI\(\?o\)/)
    return [[type, thingClass, 'true'], [ns.sensorthings + 'name', thingClass, 'false']]
  })
  const [resource, literal] = await nodeTriples(thing, signal)
  assert.equal(resource.isIri, true)
  assert.equal(literal.isIri, false)
  assert.equal(literal.value, resource.value)
})

test('source reads a single encoded IRI and propagates the server message', async t => {
  const json = { name: 'KICT_WHT', 'Datastreams@navigationLink': stream }
  let failed = false
  t.mock.method(globalThis, 'fetch', async (url, options) => {
    const request = new URL(url, 'https://fixture.invalid')
    assert.equal(request.pathname, '/api/sta2/source')
    assert.deepEqual([...request.searchParams], [['uri', stream]])
    assert.equal(options.method ?? 'GET', 'GET')
    assert.equal(options.signal, signal)
    return failed ? Response.json({ message: 'FROST returned HTTP 500' }, { status: 502 }) : Response.json(json)
  })
  assert.deepEqual(await sourceEntity(stream, signal), json)
  failed = true
  await assert.rejects(sourceEntity(stream, signal), { message: 'FROST returned HTTP 500' })
})

