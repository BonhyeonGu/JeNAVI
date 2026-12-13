import type { ApiResponse, TableDTO } from './types'

const cityVocabulary = 'https://dataset-dl.liris.cnrs.fr/rdf-owl-urban-data-ontologies/Ontologies/CityGML/2.0/'

// Use the McpAliases.kt namespaces and the standard RDF vocabulary prefixes.
export const namespaces = {
  citygml: 'https://github.com/BonhyeonGu/resources/',
  indoorgml: 'https://paper.9bon.org/data/indoorgml/',
  sta: 'http://aidtlab.com:49711/FROST-Server/v2.0/',
  igml: 'https://paper.9bon.org/ontologies/indoorgml/1.1#',
  citylink: 'https://paper.9bon.org/ontologies/citylink/1.0#',
  sensorthings: 'https://paper.9bon.org/ontologies/sensorthings/2.0#',
  bridge: 'https://paper.9bon.org/ontologies/indoor-citygml/1.0#',
  core: cityVocabulary + 'core#',
  bldg: cityVocabulary + 'building#',
  gen: cityVocabulary + 'generics#',
  grp: cityVocabulary + 'cityobjectgroup#',
  app: cityVocabulary + 'appearance#',
  tran: cityVocabulary + 'transportation#',
  rdf: 'http://www.w3.org/1999/02/22-rdf-syntax-ns#',
  owl: 'http://www.w3.org/2002/07/owl#',
  rdfs: 'http://www.w3.org/2000/01/rdf-schema#',
  xsd: 'http://www.w3.org/2001/XMLSchema#',
  skos: 'http://www.w3.org/2004/02/skos/core#',
  geo: 'http://www.opengis.net/ont/geosparql#',
}

const type = namespaces.rdf + 'type'
const staName = namespaces.sensorthings + 'name'
const indoorName = namespaces.igml + 'name'
const observedProperty = namespaces.sensorthings + 'observedProperty'
const proximity = namespaces.sensorthings + 'proximateFeatureOfInterest'
const streamPredicate = namespaces.sensorthings + 'datastream'
const collator = new Intl.Collator('ko', { numeric: true })

export type GraphNode = { uri: string; name?: string; isClass?: boolean; group?: string; time?: string; count?: number }
export type Triple = { s: string; p: string; o: string }
export type Graph = { nodes: GraphNode[]; edges: Triple[]; hiddenLinks?: Triple[] }
type Observation = GraphNode & { time: string; types: string[] }
export type History = { count: number; observations: Observation[] }

export function localName(uri: string) {
  return uri.slice(Math.max(uri.lastIndexOf('/'), uri.lastIndexOf('#')) + 1)
}

export function prefixed(uri: string) {
  for (const [prefix, base] of Object.entries(namespaces)) {
    if (uri.startsWith(base)) return prefix + ':' + uri.slice(base.length)
  }
  if (!/^(?:[a-z][\w+.-]*:\/\/|urn:)\S+$/i.test(uri)) return uri
  return '<' + (uri.length > 58 ? uri.slice(0, 25) + '…' + uri.slice(-31) : uri) + '>'
}

export function colours(uri: string) {
  if (uri.startsWith(namespaces.indoorgml) || uri.startsWith(namespaces.igml)) {
    return { fill: '#35283b', stroke: '#d6a8e4' }
  }
  if (uri.startsWith(namespaces.sta) || uri.startsWith(namespaces.sensorthings)) {
    return { fill: '#252e3e', stroke: '#789dff' }
  }
  if (uri.startsWith(namespaces.citygml) || uri.startsWith(cityVocabulary)) {
    return { fill: '#3a2c25', stroke: '#e9a14a' }
  }
  return { fill: '#272c33', stroke: '#d0c9bc' }
}

// Keep in sync with StaSourceCollection in StaRestClient.kt.
const sourceCollections = new Set([
  'Things', 'Datastreams', 'Sensors', 'ObservedProperties', 'Observations',
  'TaskingCapabilities', 'Actuators', 'Locations', 'Features', 'FeatureTypes',
])

export function isStaEntity(uri: string) {
  if (!uri.startsWith(namespaces.sta)) return false
  const match = /^([A-Za-z]+)\(([0-9]+)\)$/.exec(uri.slice(namespaces.sta.length))
  return !!match && sourceCollections.has(match[1]!) && BigInt(match[2]!) <= 9223372036854775807n
}

export function datastreams(graph: Graph) {
  return graph.nodes.filter(node => node.uri.startsWith(namespaces.sta + 'Datastreams(')).map(node => node.uri)
}

function isIri(value: string) {
  return /^[a-z][a-z0-9+.-]*:/i.test(value) && !/[\s<>"{}|^`\\\x00-\x1f]/u.test(value)
}

function iri(value: string) {
  if (!isIri(value)) throw new Error('올바른 식별자가 아닙니다.')
  return '<' + value + '>'
}

async function select(query: string, signal: AbortSignal, target: 'ontology' | 'archive' = 'ontology') {
  const response = await fetch('/api/query', {
    method: 'POST', signal, headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ query, target }),
  })
  if (!response.ok) throw new Error('그래프 조회에 실패했습니다 (HTTP ' + response.status + ').')
  const { data } = await response.json() as ApiResponse<TableDTO>
  if (!data?.rows) throw new Error('조회 결과를 읽을 수 없습니다.')
  return data.rows
}

type Direction = 'in' | 'out'
type Links = [anchors: string[], direction: Direction, predicates: string[], kinds?: string[]]

async function links(groups: Links[], signal: AbortSignal): Promise<Triple[]> {
  const patterns = groups.flatMap(([anchors, direction, predicates, kinds]) => {
    if (anchors.length === 0) return []
    const start = direction === 'in' ? '?o' : '?s'
    const end = direction === 'in' ? '?s' : '?o'
    const typePattern = kinds
      ? 'VALUES ?kind { ' + kinds.map(iri).join(' ') + ' } ' + end + ' a ?kind . '
      : ''
    return ['{ VALUES ' + start + ' { ' + [...new Set(anchors)].map(iri).join(' ') + ' } '
      + 'VALUES ?p { ' + predicates.map(iri).join(' ') + ' } ?s ?p ?o . '
      + typePattern + 'FILTER(isIRI(' + end + ')) }']
  })
  if (!patterns.length) return []
  const rows = await select('SELECT DISTINCT ?s ?p ?o WHERE { ' + patterns.join(' UNION ') + ' }', signal)
  return rows.flatMap(([s, p, o]) => s && p && o && isIri(s) && isIri(p) && isIri(o) ? [{ s, p, o }] : [])
}

export async function roomGraph(room: string, signal: AbortSignal): Promise<Graph> {
  const { citylink, igml, bldg, grp, sensorthings } = namespaces
  const locationLink = citylink + 'locatedInCityObject'
  const featureLink = citylink + 'representsCityObject'
  const cellLink = citylink + 'correspondsToCityObject'
  const roomLinks = await links([[[room], 'in', [
    locationLink, featureLink, cellLink, bldg + 'AbstractBuilding.interiorRoom', grp + 'Role.groupMember',
  ]]], signal)
  const sources = (predicate: string) => roomLinks.filter(edge => edge.p === predicate).map(edge => edge.s)
  const cells = sources(cellLink)
  const things = sources(locationLink)
  const features = sources(featureLink)
  const branches = await links([
    [sources(grp + 'Role.groupMember'), 'in', [grp + 'CityObjectGroup.groupMember']],
    [cells, 'out', [igml + 'duality', igml + 'partialboundedBy']],
    [cells, 'in', [igml + 'duality', igml + 'cellSpaceMember']],
    [things, 'out', [sensorthings + 'hasLocation']],
    [things, 'in', [sensorthings + 'thing'], [sensorthings + 'Datastream', sensorthings + 'TaskingCapability']],
    [features, 'out', [sensorthings + 'featureType']],
    [features, 'in', [proximity], [sensorthings + 'Datastream']],
  ], signal)
  const relatedBranches = branches
    .filter(edge => edge.p === sensorthings + 'thing' || edge.p === proximity)
    .map(edge => edge.s)
  const leaves = await links([[relatedBranches, 'out', [
    sensorthings + 'sensor', observedProperty, proximity, sensorthings + 'actuator',
  ]]], signal)
  const edges = new Map<string, Triple>()
  const nodes = new Map<string, GraphNode>([[room, { uri: room }]])
  function add(edge: Triple) {
    edges.set(JSON.stringify([edge.s, edge.p, edge.o]), edge)
    if (!nodes.has(edge.s)) nodes.set(edge.s, { uri: edge.s })
    if (!nodes.has(edge.o)) nodes.set(edge.o, { uri: edge.o })
    if (edge.p === type) nodes.get(edge.o)!.isClass = true
  }
  for (const edge of [...roomLinks, ...branches, ...leaves]) add(edge)

  const metadata = await select('SELECT DISTINCT ?s ?p ?o WHERE { VALUES ?s { '
    + [...nodes.keys()].map(iri).join(' ') + ' } VALUES ?p { '
    + [type, staName, indoorName].map(iri).join(' ') + ' } ?s ?p ?o . '
    + 'FILTER(IF(?p = ' + iri(type) + ', isIRI(?o), isLiteral(?o))) } ORDER BY ?s ?p ?o', signal)
  for (const [s, p, o] of metadata) {
    if (!s || !p || !o || !nodes.has(s)) continue
    if (p === type && isIri(o)) add({ s, p, o })
    if ((p === staName || p === indoorName) && nodes.get(s)!.name === undefined) nodes.get(s)!.name = o
  }
  const root = nodes.get(room)!
  return {
    nodes: [root, ...[...nodes.values()].filter(node => node !== root).sort((a, b) => collator.compare(a.uri, b.uri))],
    edges: [...edges.values()].sort((a, b) => collator.compare(a.s, b.s) || collator.compare(a.p, b.p) || collator.compare(a.o, b.o)),
  }
}

type Neighbours = { owner: string; predicate: string; direction: Direction; edges: Triple[] }

export function visibleGraph(graph: Graph, histories: Record<string, History>, expanded: ReadonlySet<string>): Graph {
  if (!graph.nodes.length) return graph

  const nodes = new Map(graph.nodes.map(node => [node.uri, node]))
  const groups = new Map<string, Neighbours>()
  for (const edge of graph.edges) {
    if (edge.p === type) continue
    for (const [owner, direction] of [[edge.s, 'out'], [edge.o, 'in']] as const) {
      const key = 'group:' + JSON.stringify([owner, edge.p, direction])
      let group = groups.get(key)
      if (!group) {
        group = { owner, predicate: edge.p, direction, edges: [] }
        groups.set(key, group)
      }
      group.edges.push(edge)
    }
  }

  const folded = new Map<string, Triple[]>()
  for (const [key, { direction, edges }] of groups) {
    if (edges.length <= 4) continue
    const neighbour = (edge: Triple) => nodes.get(direction === 'in' ? edge.s : edge.o)!
    const sorted = [...edges].sort((a, b) => {
      const first = neighbour(a), second = neighbour(b)
      return collator.compare(first.name ?? first.uri, second.name ?? second.uri) || collator.compare(first.uri, second.uri)
    })
    folded.set(key, sorted.slice(3))
  }

  const instances = graph.edges.filter(edge => edge.p !== type)
  const hidden = new Set<Triple>()
  for (const [key, tail] of folded) {
    if (!expanded.has(key)) for (const edge of tail) hidden.add(edge)
  }

  // Walk to a fixed point without using shared classes as paths between instances.
  function walk(exclude: Set<Triple>) {
    const adjacency = new Map<string, Set<string>>()
    for (const edge of instances) {
      if (exclude.has(edge)) continue
      const { s, o } = edge
      if (!adjacency.has(s)) adjacency.set(s, new Set())
      if (!adjacency.has(o)) adjacency.set(o, new Set())
      adjacency.get(s)!.add(o)
      adjacency.get(o)!.add(s)
    }
    const seen = new Set([graph.nodes[0]!.uri])
    for (const node of seen) {
      for (const neighbour of adjacency.get(node) ?? []) seen.add(neighbour)
    }
    return seen
  }

  function missing(group: Neighbours, visible: Set<string>) {
    return group.edges.filter(edge => !visible.has(group.direction === 'in' ? edge.s : edge.o))
  }

  // An alternate route can leave just one hidden neighbour. Include it instead of showing +1.
  function resolve(exclude: Set<Triple>) {
    let seen = walk(exclude)
    while (true) {
      let changed = false
      for (const key of folded.keys()) {
        const group = groups.get(key)!
        if (!seen.has(group.owner)) continue
        const remaining = missing(group, seen)
        if (remaining.length === 1 && exclude.delete(remaining[0]!)) changed = true
      }
      if (!changed) return seen
      seen = walk(exclude)
    }
  }

  const reachable = resolve(new Set(hidden))
  // Restoring every link between reachable endpoints cannot expose another node.
  const edges = instances.filter(edge => reachable.has(edge.s) && reachable.has(edge.o))
  for (const [key, tail] of folded) {
    const group = groups.get(key)!
    const { owner, predicate, direction } = group
    if (!reachable.has(owner)) continue
    // For an open group, count what would disappear if just this group closed.
    const open = expanded.has(key)
    const visible = open ? resolve(new Set([...hidden, ...tail])) : reachable
    const count = missing(group, visible).length
    if (!open && !count) continue
    nodes.set(key, { uri: key, group: key, name: (open ? '−' : '+') + (count || tail.length) + ' ' + prefixed(predicate) })
    reachable.add(key)
    edges.push(direction === 'in' ? { s: key, p: predicate, o: owner } : { s: owner, p: predicate, o: key })
  }
  for (const edge of graph.edges) {
    if (edge.p === type && reachable.has(edge.s)) {
      reachable.add(edge.o)
      edges.push(edge)
    }
  }
  for (const [stream, history] of Object.entries(histories)) {
    const node = nodes.get(stream)
    if (!node || !reachable.has(stream)) continue
    nodes.set(stream, { ...node, count: history.count })
    for (const observation of history.observations.slice(0, 3)) {
      nodes.set(observation.uri, observation)
      reachable.add(observation.uri)
      edges.push({ s: observation.uri, p: streamPredicate, o: stream })
      for (const cls of observation.types) {
        if (!nodes.has(cls)) nodes.set(cls, { uri: cls, isClass: true })
        reachable.add(cls)
        edges.push({ s: observation.uri, p: type, o: cls })
      }
    }
  }
  const hiddenLinks = [...hidden].filter(e => !reachable.has(e.s) || !reachable.has(e.o))
  return { nodes: [...nodes.values()].filter(node => reachable.has(node.uri)), edges, hiddenLinks }
}


const preferredValues = [
  { key: 'temperature', label: '온도', unit: '℃' },
  { key: 'co2', label: 'CO₂', unit: 'ppm' },
  { key: 'humidity', label: '습도', unit: '%' },
  { key: 'occupancy', label: '인원', unit: '명' },
]
const readingNumber = new Intl.NumberFormat('ko-KR', { maximumSignificantDigits: 6, useGrouping: false })

function numeric(value: unknown): value is number {
  return typeof value === 'number' && Number.isFinite(value)
}

function summary(raw: string) {
  try {
    const value: unknown = JSON.parse(raw)
    if (numeric(value)) return readingNumber.format(value)
    if (value && typeof value === 'object') {
      const fields = Object.entries(value)
      for (const { key, label, unit } of preferredValues) {
        const reading = fields.find(([name]) => name === key)?.[1]
        if (numeric(reading)) return `${label} ${readingNumber.format(reading)} ${unit}`
      }
      const first = fields.find(([, reading]) => numeric(reading))
      if (first) return `${first[0]} ${readingNumber.format(first[1])}`
    }
  } catch { /* Malformed results have no numeric reading. */ }
  return '표시할 수치 없음'
}

export async function streamHistory(stream: string, signal: AbortSignal): Promise<History> {
  const datastream = iri(stream)
  const [latest, totals] = await Promise.all([
    // Look up the result after choosing the latest observations in the stored archive.
    select(`PREFIX sensorthings: <${namespaces.sensorthings}>
      SELECT ?o ?t ?result ?type WHERE {
        { SELECT ?o ?t WHERE {
          ?o sensorthings:datastream ${datastream} ; sensorthings:phenomenonTime/sensorthings:inXSDDateTime ?t .
        } ORDER BY DESC(?t) DESC(?o) LIMIT 3 }
        OPTIONAL { ?o sensorthings:result ?result }
        OPTIONAL { ?o a ?type FILTER(isIRI(?type)) }
      } ORDER BY DESC(?t) DESC(?o)`, signal, 'archive'),
    select(`SELECT (COUNT(?o) AS ?n) WHERE { ?o ${iri(streamPredicate)} ${datastream} }`, signal, 'archive'),
  ])
  const observations = new Map<string, Observation>()
  for (const [uri, time, value, cls] of latest) {
    if (!uri || !time) continue
    let observation = observations.get(uri)
    if (!observation) {
      observation = { uri, name: summary(value ?? ''), time, types: [] }
      observations.set(uri, observation)
    }
    if (cls && isIri(cls) && !observation.types.includes(cls)) observation.types.push(cls)
  }
  const count = Number(totals[0]?.[0])
  if (!Number.isSafeInteger(count) || count < 0) throw new Error('저장된 관측값 수를 읽을 수 없습니다.')
  return { count, observations: [...observations.values()].slice(0, 3) }
}

export async function nodeTriples(uri: string, signal: AbortSignal, target: 'archive' | 'ontology' = 'ontology') {
  const rows = await select(`SELECT ?p ?o (isIRI(?o) AS ?isIri) WHERE { ${iri(uri)} ?p ?o } ORDER BY ?p ?o`, signal, target)
  return rows.map(([predicate = '', value = '', iriTerm]) => ({ predicate, value, isIri: iriTerm === 'true' }))
}

export async function sourceEntity(uri: string, signal: AbortSignal): Promise<Record<string, unknown>> {
  const response = await fetch('/api/sta2/source?' + new URLSearchParams({ uri }), { signal })
  if (!response.ok) {
    const body = await response.text()
    let message = body
    try { message = JSON.parse(body).message || body } catch { /* Plain text from the server. */ }
    throw new Error(message || `HTTP ${response.status}`)
  }
  return response.json()
}
