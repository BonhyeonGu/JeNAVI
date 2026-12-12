import type { Capability } from './commands'

export type Level = { id: string; label: string; elevation: number | null; spaceCount: number; uri: string | null }
export type Footprint = { polygon: number[][]; elevation: number }
export type BuildingSummary = {
  id: string; name: string
  cityModelUri: string | null; indoorUri: string; spaceCount: number; transitionCount: number
  levels: Level[]; preview: Footprint[]; previewFaces: number[][][]
}
export type Space = {
  uri: string; name: string; kind: string; levelId: string | null; elevation: number | null
  polygon: number[][]; cityUri: string | null; stateUri: string | null; faces: number[][][]
  cityRoomName: string | null
}
export type Transition = {
  uri: string; source: string; target: string; weight: number | null
  sourceStateName: string | null; targetStateName: string | null; kind: string | null; coordinates: number[][]
}
export type BuildingDetail = BuildingSummary & { spaces: Space[]; transitions: Transition[] }
export type CityResourceRow = {
  property: string
  value: string
  link: string | null
  datatype: string | null
  truncated: boolean
}
export type CityResource = {
  uri: string
  outgoing: CityResourceRow[]
  incoming: CityResourceRow[]
  outgoingTruncated: boolean
  incomingTruncated: boolean
  limit: number
}
export type CitySensorStream = {
  uri: string
  name: string
  result: unknown | null
  time: string | null
  units: Record<string, string>
}
export type CitySensorPoint = {
  uri: string; room: string; name: string; easting: number; northing: number; actuator: boolean
}
export type CityTaskReading = {
  id: number
  capabilityId: number
  status: string
  parameters: Record<string, unknown> | null
  creationTime: string | null
  runLog: unknown | null
}
export type CitySensors = {
  rooms: Record<string, number>
  points: CitySensorPoint[]
  devices: {
    uri: string; name: string; streams: CitySensorStream[]; capabilities: string[]
    capabilityDetails: Capability[]
    lastTask?: CityTaskReading | null
    lastCompletedTask?: CityTaskReading | null
  }[]
  status: 'disabled' | 'waiting' | 'connected' | 'auth_required' | 'unavailable'
}
async function get<T>(path: string, signal?: AbortSignal): Promise<T> {
  const response = await fetch(`/api/city${path}`, { signal })
  if (!response.ok) throw new Error(`데이터를 불러오지 못했습니다 (HTTP ${response.status}).`)
  return response.json()
}
export const getBuildings = (signal?: AbortSignal) => get<{ buildings: BuildingSummary[] }>('/buildings', signal)
export const getBuilding = (id: string, signal?: AbortSignal) => get<BuildingDetail>(`/buildings/${encodeURIComponent(id)}`, signal)
export const getCityResource = (uri: string, signal?: AbortSignal) =>
  get<CityResource>(`/resource?uri=${encodeURIComponent(uri)}`, signal)
export const getCitySensors = (room?: string, signal?: AbortSignal) =>
  get<CitySensors>(`/sensors${room ? `?room=${encodeURIComponent(room)}` : ''}`, signal)
