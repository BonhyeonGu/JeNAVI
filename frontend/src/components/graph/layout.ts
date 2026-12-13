import { namespaces, prefixed, type Graph, type GraphNode, type Triple } from '../../api/staGraph.ts'

type Point = { x: number; y: number }
type Size = { width: number; height: number }
type Rectangle = Point & Size

export type Placed = GraphNode & Rectangle & { column: number; hop: number; label: string; lines: string[]; detail?: string }
export type Edge = Triple & Rectangle & { id: string; hop: number; label: string; path: string }
export type Layout = { nodes: Placed[]; edges: Edge[]; pitch: number; bounds: Rectangle }

function observationTime(timestamp: string) {
  const date = new Date(timestamp)
  const clock = date.toLocaleTimeString('en-GB', { hour12: false })
  return date.toDateString() === new Date().toDateString()
    ? clock : `${date.getMonth() + 1}. ${date.getDate()}. ${clock}`
}

function describe(node: GraphNode, hop: number): Placed {
  const label = node.group ? node.name ?? '' : prefixed(node.uri)
  const time = node.time && observationTime(node.time)
  const detail = time ? [node.name, time].filter(Boolean).join(' · ') : node.group ? undefined : node.name
  const stream = node.count != null || /\/Datastreams\(/.test(node.uri)
  // Match the SVG's 13px monospace label and 12px detail, leaving a gutter on both sides.
  const split = Math.ceil(label.length / 2)
  const lines = label.length > 40 ? [label.slice(0, split), label.slice(split)] : [label]
  const labelWidth = Math.max(...lines.map(line => Array.from(line).reduce((width, c) => width + (c.codePointAt(0)! < 256 ? 8 : 13), 0)))
  const detailWidth = Array.from(detail ?? '').reduce((width, c) => width + (c.codePointAt(0)! < 256 ? 9 : 12), 0)
  return {
    ...node, column: 0, x: 0, y: 0, hop, label, lines, detail,
    width: Math.max(76, labelWidth + 24, detailWidth + 24, time ? 236 : 0, stream ? 190 : 0),
    height: 32 + (lines.length - 1) * 17 + (detail ? 17 : 0) + (stream ? 17 : 0),
  }
}

const compare = new Intl.Collator('ko', { numeric: true }).compare
function byName(a: Placed, b: Placed) {
  return compare(a.name ?? a.uri, b.name ?? b.uri) || compare(a.uri, b.uri)
}

// Type links must not provide shortcuts between otherwise unrelated branches.
function layers(graph: Graph, room: string) {
  const neighbours = new Map(graph.nodes.map(n => [n.uri, new Set<string>()]))
  const instances = new Map<string, string[]>()
  // Folding an edge must not push a shared neighbour into a more distant column.
  for (const { s, p, o } of [...graph.edges, ...(graph.hiddenLinks ?? [])]) {
    if (!neighbours.has(s) || !neighbours.has(o)) continue
    if (p === namespaces.rdf + 'type') {
      if (!instances.has(o)) instances.set(o, [])
      instances.get(o)!.push(s)
    } else {
      neighbours.get(s)?.add(o)
      neighbours.get(o)?.add(s)
    }
  }
  const hops = new Map([[room, 0]])
  for (const [uri, hop] of hops) {
    for (const next of neighbours.get(uri) ?? []) {
      if (!hops.has(next)) hops.set(next, hop + 1)
    }
  }
  for (const [uri, members] of instances) {
    hops.set(uri, 1 + Math.min(...members.map(member => hops.get(member) ?? 0)))
  }
  return { neighbours, instances, hops }
}

function column(node: Placed) {
  if (node.uri.startsWith(namespaces.indoorgml)) return -node.hop
  if (node.uri.startsWith(namespaces.sta)) return node.hop
  return 0
}

function stack(items: Placed[], parents: Map<string, Placed>) {
  const owner = (node: Placed) => parents.get(node.uri)
  items.sort((a, b) => {
    const left = owner(a), right = owner(b)
    if (left && right && left !== right) return left.y - right.y || byName(left, right)
    if (a.time && b.time) return Date.parse(b.time) - Date.parse(a.time) || compare(b.uri, a.uri)
    return Number(!!a.time) - Number(!!b.time) || Number(!!a.group) - Number(!!b.group) || byName(a, b)
  })
  let y = 0, readings = 0
  for (const [i, node] of items.entries()) {
    const previous = items[i - 1]
    const same = previous && owner(previous) === owner(node)
    if (previous) y += same && previous.time && node.time ? 56 : 88
    node.y = y
    if (node.time) {
      readings++
      const next = items[i + 1]
      if (!next?.time || owner(next) !== owner(node)) {
        // Keep three slots even while a new stream is filling its history.
        y += (3 - readings) * 56
        readings = 0
      }
    }
  }
  for (const item of items) item.y -= y / 2
}

// Pool colliding class centres, keeping each block centred on its instances' target positions.
function classRow(classes: Placed[], top: number) {
  const blocks: { items: Placed[]; start: number; width: number }[] = []
  for (const node of classes.sort((a, b) => a.x - b.x || byName(a, b))) {
    node.y = top - 100
    let block = { items: [node], start: node.x - node.width / 2, width: node.width }
    while (blocks.length) {
      const left = blocks[blocks.length - 1]!
      const shift = left.width + 24
      if (left.start + shift <= block.start) break
      blocks.pop()
      const items = left.items.concat(block.items)
      const start = (left.start * left.items.length + (block.start - shift) * block.items.length) / items.length
      block = { items, start, width: shift + block.width }
    }
    blocks.push(block)
  }
  for (const block of blocks) {
    let x = block.start
    for (const node of block.items) {
      node.x = x + node.width / 2
      x += node.width + 24
    }
  }
}

function curve(a: Placed, b: Placed, widths: Map<number, number>) {
  if (b.isClass) {
    const start = a.y - a.height / 2 - 2, end = b.y + b.height / 2 + 2
    // Share the vertical run within a column, then fan out just under the class row.
    return { x: a.x + a.width / 2 + 40, y: start - 10,
      path: `M${a.x} ${start} V${end + 70} C${a.x} ${end + 30} ${b.x} ${end + 40} ${b.x} ${end}` }
  }
  if (a.x === b.x) {
    const sign = Math.sign(b.y - a.y)
    const start = a.y + sign * (a.height / 2 + 2), end = b.y - sign * (b.height / 2 + 2)
    const mid = (start + end) / 2
    return { x: (a.x + b.x) / 2, y: mid,
      path: `M${a.x} ${start} C${a.x} ${mid} ${b.x} ${mid} ${b.x} ${end}` }
  }
  const sign = Math.sign(b.x - a.x)
  const start = a.x + sign * (a.width / 2 + 2), end = b.x - sign * (b.width / 2 + 2)
  // Identical control points for each column gap keep sibling curves from crossing.
  const from = a.x + sign * (widths.get(a.column)! / 2 + 2)
  const to = b.x - sign * (widths.get(b.column)! / 2 + 2)
  const mid = (from + to) / 2
  return { x: mid, y: (a.y + b.y) / 2,
    path: `M${start} ${a.y} H${from} C${mid} ${a.y} ${mid} ${b.y} ${to} ${b.y} H${end}` }
}

function labelPosition(edge: Edge, occupied: Rectangle[]) {
  const { x, y } = edge
  for (let i = 0; ; i++) {
    const offset = Math.ceil(i / 2) * (i % 2 ? -1 : 1)
    edge.y = y + offset * 22
    for (const dx of [0, -6, 6, -12, 12, -24, 24]) {
      edge.x = x + dx
      if (occupied.every(other => Math.abs(other.x - edge.x) >= (other.width + edge.width) / 2 + 3 ||
          Math.abs(other.y - edge.y) >= (other.height + edge.height) / 2 + 3)) return
    }
  }
}

export function layout(graph: Graph, room: string, previous?: Layout): Layout {
  const { neighbours, instances, hops } = layers(graph, room)
  const nodes = graph.nodes.map(node => describe(node, hops.get(node.uri) ?? 1))
  const index = new Map(nodes.map(node => [node.uri, node]))
  const data = nodes.filter(n => !n.isClass)
  const parents = new Map<string, Placed>()
  const columns = new Map<number, Placed[]>()
  // Keep the pitch stable when expanding a set of neighbours.
  const pitch = previous?.pitch ?? Math.max(532, ...data.map(n => n.width + 60))
  const peers = new Map<string, Placed>()
  const folded = graph.hiddenLinks ?? []
  for (const node of data) {
    if (node.uri === room) continue
    // A reverse toggle on a shared sensor represents Datastreams, not a fourth hop.
    if (node.group) {
      const link = graph.edges.find(e => e.s === node.uri || e.o === node.uri)!
      const reverse = link.s === node.uri
      const sibling = graph.edges.find(e => e !== link && e.p === link.p &&
        (reverse ? e.o === link.o : e.s === link.s))
      if (sibling) peers.set(node.uri, index.get(reverse ? sibling.s : sibling.o)!)
    }
    node.column = column(peers.get(node.uri) ?? node)
    node.x = node.column * pitch
    if (!columns.has(node.column)) columns.set(node.column, [])
    columns.get(node.column)!.push(node)
  }
  const city = columns.get(0) ?? []
  const groupLinks = graph.edges.filter(e => e.p === namespaces.grp + 'CityObjectGroup.groupMember')
  const floors = new Set(groupLinks.map(e => e.s))
  const offset = [0, 0]
  city.filter(n => !floors.has(n.uri)).sort(byName).forEach((node, i) => {
    const side = i % 2
    const members = groupLinks.filter(e => e.o === node.uri).map(e => index.get(e.s)!).sort(byName)
    for (const item of [node, ...members]) {
      offset[side] = offset[side]! + 96
      item.y = (side ? 1 : -1) * offset[side]
    }
  })
  for (const [col, items] of [...columns].sort(([a], [b]) => Math.abs(a) - Math.abs(b))) {
    if (!col) continue
    for (const item of items) {
      const peer = peers.get(item.uri) ?? item
      const candidates = [...neighbours.get(peer.uri) ?? []].map(uri => index.get(uri)!)
        .filter(other => other.hop < peer.hop && !other.group)
        .sort((a, b) => a.y - b.y || byName(a, b))
      const linked = candidates.filter(n => !folded.some(e =>
        (e.s === peer.uri && e.o === n.uri) || (e.o === peer.uri && e.s === n.uri)))
      const ordered = linked.length ? linked : candidates
      const parent = ordered.find(n => n.uri.startsWith(namespaces.sta + 'Things('))
        ?? ordered[Math.floor(ordered.length / 2)]
      if (parent) parents.set(item.uri, parent)
    }
    stack(items, parents)
  }
  const classes = nodes.filter(n => n.isClass)
  for (const node of classes) {
    const members = instances.get(node.uri) ?? []
    node.x = members.reduce((sum, uri) => sum + index.get(uri)!.x, 0) / (members.length || 1)
  }
  classRow(classes, Math.min(...data.map(n => n.y - n.height / 2)))
  const widths = new Map<number, number>()
  for (const node of data) widths.set(node.column, Math.max(widths.get(node.column) ?? 0, node.width))
  const edges: Edge[] = graph.edges.map(triple => {
    const a = index.get(triple.s)!, b = index.get(triple.o)!
    const label = prefixed(triple.p)
    return { ...triple, ...curve(a, b, widths), id: JSON.stringify([triple.s, triple.p, triple.o]), label,
      hop: Math.max(a.hop, b.hop), width: label.length * 6.1 + 12, height: 17 }
  })
  const occupied: Rectangle[] = [...nodes]
  const priority = (e: Edge) => e.p.startsWith(namespaces.citylink) ? 0 : e.p === namespaces.rdf + 'type' ? 2 : 1
  for (const edge of edges.sort((a, b) => priority(a) - priority(b))) {
    labelPosition(edge, occupied)
    occupied.push(edge)
  }
  const x = Math.min(...occupied.map(r => r.x - r.width / 2)) - 32
  const y = Math.min(...occupied.map(r => r.y - r.height / 2)) - 32
  const width = Math.max(...occupied.map(r => r.x + r.width / 2)) + 32 - x
  const height = Math.max(...occupied.map(r => r.y + r.height / 2)) + 32 - y
  return { nodes, edges, pitch, bounds: { x, y, width, height } }
}
