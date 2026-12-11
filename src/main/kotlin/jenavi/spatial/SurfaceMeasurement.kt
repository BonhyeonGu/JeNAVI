package jenavi.spatial

import org.locationtech.jts.geom.Coordinate
import org.locationtech.jts.geom.LineString
import org.locationtech.jts.geom.Polygon
import kotlin.math.abs
import kotlin.math.hypot

internal data class GeometryMeasurement(val area: Double?, val volume: Double?, val closed: Boolean, val volumeReason: String?)

internal object SurfaceMeasurement {
    private data class Point(val x: Double, val y: Double, val z: Double) : Comparable<Point> {
        operator fun plus(other: Point) = Point(x + other.x, y + other.y, z + other.z)
        operator fun minus(other: Point) = Point(x - other.x, y - other.y, z - other.z)
        fun dot(other: Point) = x * other.x + y * other.y + z * other.z
        fun cross(other: Point) = Point(y * other.z - z * other.y, z * other.x - x * other.z, x * other.y - y * other.x)
        fun length() = hypot(hypot(x, y), z)

        override fun compareTo(other: Point): Int {
            if (x != other.x) return x.compareTo(other.x)
            if (y != other.y) return y.compareTo(other.y)
            return z.compareTo(other.z)
        }
    }

    private data class Edge(val start: Point, val end: Point)
    private data class EdgeUse(val face: Int, val forward: Boolean, var paired: Boolean = false)

    fun measure(polygons: List<Polygon>): GeometryMeasurement {
        if (polygons.isEmpty()) return unavailable(null, "No usable polygon geometry")
        val edges = HashMap<Edge, EdgeUse>()
        val components = IntArray(polygons.size) { it }
        val projectionAxes = IntArray(polygons.size)
        fun componentOf(face: Int): Int {
            var current = face
            while (components[current] != current) {
                components[current] = components[components[current]]
                current = components[current]
            }
            return current
        }
        var shellOrigin: Point? = null
        var area = 0.0
        var signedVolume = 0.0
        var volumeReason: String? = null
        for ((index, polygon) in polygons.withIndex()) {
            val coordinates = listOf(polygon.exteriorRing.coordinates) +
                List(polygon.numInteriorRing) { polygon.getInteriorRingN(it).coordinates }
            if (coordinates.any { ring -> ring.size < 4 || ring.any { !it.x.isFinite() || !it.y.isFinite() } }) {
                return unavailable(null, "Invalid polygon coordinates")
            }
            val hasZ = coordinates.all { ring -> ring.all { it.z.isFinite() } }
            val rings = coordinates.map { ring -> ring.map { point(it, hasZ) } }
            if (rings.any { it.first() != it.last() }) return unavailable(null, "Polygon ring is not closed in 3D")

            val faceOrigin = rings.first().first()
            val ringNormals = rings.map { twiceAreaVector(it, faceOrigin) }
            val normal = ringNormals.first()
            val normalLength = normal.length()
            val faceArea = (normalLength - ringNormals.drop(1).sumOf { it.length() }) / 2
            if (!faceArea.isFinite() || faceArea < 0) return unavailable(null, "Invalid polygon area")
            area += faceArea
            if (volumeReason != null) continue
            if (!hasZ) {
                volumeReason = "Surfaces are missing elevation"
                continue
            }
            if (faceArea == 0.0 || rings.any { ring -> ring.any { point ->
                    val offset = point - faceOrigin
                    abs(offset.dot(normal)) / normalLength > 1e-6 + offset.length() * 1e-9
                } }) {
                volumeReason = "A surface is degenerate or nonplanar"
                continue
            }
            val reference = shellOrigin ?: faceOrigin.also { shellOrigin = it }
            projectionAxes[index] = when {
                abs(normal.x) >= maxOf(abs(normal.y), abs(normal.z)) -> 0
                abs(normal.y) >= abs(normal.z) -> 1
                else -> 2
            }
            // For a planar face, the divergence integral uses its oriented area vector and plane offset.
            signedVolume += (faceOrigin - reference).dot(normal) / normalLength * faceArea / 3
            for ((ringIndex, ring) in rings.withIndex()) {
                val forward = ringIndex == 0 || ringNormals[ringIndex].dot(normal) < 0
                for (i in 0 until ring.lastIndex) {
                    val start = ring[i]
                    val end = ring[i + 1]
                    if (start == end) continue
                    val ascending = start < end
                    val edge = if (ascending) Edge(start, end) else Edge(end, start)
                    val direction = ascending == forward
                    val previous = edges[edge]
                    if (previous == null) edges[edge] = EdgeUse(index, direction)
                    else if (previous.paired || previous.face == index || previous.forward == direction) {
                        volumeReason = "Surfaces do not form a consistently oriented closed shell"
                        break
                    } else {
                        previous.paired = true
                        components[componentOf(index)] = componentOf(previous.face)
                    }
                }
                if (volumeReason != null) break
            }
        }
        if (!area.isFinite()) return unavailable(null, "Invalid polygon area")
        if (volumeReason != null) return unavailable(area, volumeReason)
        if (edges.isEmpty() || edges.values.any { !it.paired }) return unavailable(area, "Surfaces do not form a closed shell")
        val component = componentOf(0)
        if (polygons.indices.any { componentOf(it) != component }) {
            return unavailable(area, "Surfaces form disconnected shells")
        }
        if (polygons.indices.any { !validProjectedFace(polygons[it], projectionAxes[it]) }) {
            return unavailable(area, "A surface has invalid polygon topology")
        }
        if (!signedVolume.isFinite() || signedVolume == 0.0) return unavailable(area, "Surfaces enclose no measurable volume")
        return GeometryMeasurement(area, abs(signedVolume), true, null)
    }

    private fun validProjectedFace(polygon: Polygon, dropAxis: Int): Boolean {
        fun project(ring: LineString) = polygon.factory.createLinearRing(ring.coordinates.map {
            when (dropAxis) {
                0 -> Coordinate(it.y, it.z)
                1 -> Coordinate(it.x, it.z)
                else -> Coordinate(it.x, it.y)
            }
        }.toTypedArray())
        val shell = project(polygon.exteriorRing)
        val holes = Array(polygon.numInteriorRing) { project(polygon.getInteriorRingN(it)) }
        return polygon.factory.createPolygon(shell, holes).isValid
    }

    private fun twiceAreaVector(ring: List<Point>, origin: Point): Point {
        var sum = Point(0.0, 0.0, 0.0)
        for (i in 0 until ring.lastIndex) {
            sum += (ring[i] - origin).cross(ring[i + 1] - origin)
        }
        return sum
    }

    private fun point(coordinate: Coordinate, hasZ: Boolean) =
        Point(zeroNormalized(coordinate.x), zeroNormalized(coordinate.y), if (hasZ) zeroNormalized(coordinate.z) else 0.0)

    private fun zeroNormalized(value: Double) = if (value == 0.0) 0.0 else value

    private fun unavailable(area: Double?, reason: String) = GeometryMeasurement(area, null, false, reason)
}
