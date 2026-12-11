<script setup lang="ts">
import { computed } from 'vue'
import type { Footprint } from '../../api/city'

const props = defineProps<{ footprints: Footprint[]; faces?: number[][][]; highlighted?: number[][][]; name: string }>()
// Orthographic solid projection keeps real Z coordinates and paints far faces first.
const shapes = computed(() => {
  const source = props.faces?.length
    ? props.faces
    : props.footprints.map(f => f.polygon.map(p => [p[0]!, p[1]!, f.elevation]))
  const faces = source.filter(face => face.length >= 3 && face.every(p => p.length >= 3 && p.every(Number.isFinite)))
  if (!faces.length) return []
  let minX = Infinity, maxX = -Infinity, minY = Infinity, maxY = -Infinity, minZ = Infinity
  for (const face of faces) for (const p of face) {
    minX = Math.min(minX, p[0]!); maxX = Math.max(maxX, p[0]!)
    minY = Math.min(minY, p[1]!); maxY = Math.max(maxY, p[1]!)
    minZ = Math.min(minZ, p[2]!)
  }
  const cx = (minX + maxX) / 2, cy = (minY + maxY) / 2
  const highlights = new Set(props.highlighted)
  const project = (p: number[]) => [(p[0]! - cx - p[1]! + cy) * .707, (p[0]! - cx + p[1]! - cy) * .354 - (p[2]! - minZ) * .866]
  const projected = faces.map(face => {
    // Newell normal supports non-triangular source rings with repeated endpoints.
    let nx = 0, ny = 0, nz = 0, depth = 0
    for (let i = 0; i < face.length; i++) {
      const a = face[i]!, b = face[(i + 1) % face.length]!
      nx += (a[1]! - b[1]!) * (a[2]! + b[2]!)
      ny += (a[2]! - b[2]!) * (a[0]! + b[0]!)
      nz += (a[0]! - b[0]!) * (a[1]! + b[1]!)
      depth += (a[0]! - cx + a[1]! - cy) - (a[2]! - minZ) * .82
    }
    const horizontal = Math.abs(nz) > Math.hypot(nx, ny) * 2
    const highlighted = highlights.has(face)
    const side = Math.abs(nx) > Math.abs(ny)
    const fill = highlighted
      ? horizontal ? '#e9a14a' : side ? '#bc762f' : '#935822'
      : horizontal ? '#a6a298' : side ? '#69655d' : '#45423d'
    return { points: face.map(project), depth: depth / face.length, fill, highlighted }
  })
  let left = Infinity, right = -Infinity, top = Infinity, bottom = -Infinity
  for (const face of projected) for (const p of face.points) {
    left = Math.min(left, p[0]!); right = Math.max(right, p[0]!)
    top = Math.min(top, p[1]!); bottom = Math.max(bottom, p[1]!)
  }
  const scale = Math.min(254 / Math.max(right - left, 1), 169 / Math.max(bottom - top, 1))
  return projected.sort((a, b) => b.depth - a.depth).map(face => ({
    fill: face.fill,
    highlighted: face.highlighted,
    points: face.points.map(p => `${150 + (p[0]! - (left + right) / 2) * scale},${106 + (p[1]! - (top + bottom) / 2) * scale}`).join(' '),
  }))
})
</script>

<template>
  <svg viewBox="0 0 300 225" role="img" :aria-label="`${name}의 실내 입체 형상`">
    <path d="M0 162L150 87 300 162M0 192L150 117 300 192M45 225L195 150M0 132L150 207 300 132"
      fill="none" stroke="currentColor" opacity=".08" />
    <ellipse cx="150" cy="183" rx="98" ry="17" fill="#101010" opacity=".3" />
    <polygon v-for="(shape, index) in shapes" :key="index" :points="shape.points" :fill="shape.fill"
      :class="{ 'highlighted-face': shape.highlighted }"
      :opacity="highlighted?.length && !shape.highlighted ? .38 : 1"
      :stroke="shape.highlighted ? '#f5ead9' : '#b8b2a6'" stroke-opacity=".65" stroke-width=".45" stroke-linejoin="round" />
    <text v-if="!shapes.length" x="150" y="106" text-anchor="middle" fill="#ada89d" font-size="12">기하 정보 없음</text>
  </svg>
</template>
