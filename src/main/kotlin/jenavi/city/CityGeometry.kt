package jenavi.city

import kotlin.math.abs

/** A bounded reader for the dataset's WKT subset, not a general WKT implementation. */
internal object CityGeometry {
    data class Shape(val polygon: List<List<Double>> = emptyList(), val elevation: Double? = null,
        val faces: List<List<List<Double>>> = emptyList())
    private val header = Regex("^(POLYHEDRALSURFACE|POLYGON|POINT)\\s+Z\\s*", RegexOption.IGNORE_CASE)
    private val whitespace = Regex("\\s+")
    private val line = Regex("^LINESTRING\\s*(Z)?\\s*\\(([^()]*)\\)$", RegexOption.IGNORE_CASE)

    fun transitionLine(value: String?): List<List<Double>> {
        if (value == null || value.length > 1_000_000) return emptyList()
        val wkt = value.trim().let { if (it.startsWith("<")) it.substringAfter('>', "").trim() else it }
        val match = line.matchEntire(wkt) ?: return emptyList()
        val dimensions = if (match.groups[1] == null) 2 else 3
        return match.groupValues[2].split(',').map { point(it, dimensions) ?: return emptyList() }
            .takeIf { it.size >= 2 }.orEmpty()
    }

    fun parse(value: String?): Shape {
        if (value == null || value.length > 1_000_000) return Shape()
        val wkt = value.trim().let { if (it.startsWith("<")) it.substringAfter('>', "").trim() else it }
        val match = header.find(wkt) ?: return Shape()
        val kind = match.groupValues[1].uppercase()
        val body = wkt.substring(match.range.last + 1).trim()
        if (kind == "POINT") {
            if (!body.startsWith('(') || !body.endsWith(')')) return Shape()
            return Shape(elevation = point(body.substring(1, body.length - 1))?.get(2))
        }
        // The first ring in each face is its outer boundary; interior rings are skipped.
        val ringDepth = if (kind == "POLYGON") 2 else 3
        var depth = 0
        var start = -1
        var outerSeen = false
        var best: Shape? = null
        val faces = mutableListOf<List<List<Double>>>()
        for ((index, char) in body.withIndex()) {
            when (char) {
                '(' -> {
                    depth++
                    if (depth == ringDepth - 1) outerSeen = false
                    if (depth == ringDepth && !outerSeen) { start = index + 1; outerSeen = true }
                    if (depth > ringDepth) return Shape()
                }
                ')' -> {
                    if (depth == ringDepth && start >= 0) {
                        val ring = body.substring(start, index).split(',').map { point(it) ?: return Shape() }
                        start = -1
                        if (ring.size >= 4 && ring.first() == ring.last()) {
                            // Oversized rings are omitted rather than simplified into invented surfaces.
                            if (faces.size < 1200 && ring.size <= 128) faces += ring
                            val z = ring.first()[2]
                            val origin = ring.first()
                            val area = ring.zipWithNext().sumOf { (a, b) ->
                                (a[0] - origin[0]) * (b[1] - origin[1]) - (b[0] - origin[0]) * (a[1] - origin[1])
                            }
                            if (ring.all { abs(it[2] - z) <= 0.02 } && abs(area) > 0.000001 &&
                                (best == null || z < best.elevation!!)) {
                                best = Shape(ring.map { it.take(2) }, z)
                            }
                        }
                    }
                    depth--
                    if (depth < 0) return Shape()
                }
                else -> if (depth == 0 && !char.isWhitespace()) return Shape()
            }
        }
        return if (depth == 0) (best ?: Shape()).copy(faces = faces) else Shape()
    }

    private fun point(text: String, dimensions: Int = 3): List<Double>? {
        val parts = text.trim().split(whitespace)
        if (parts.size != dimensions) return null
        return parts.map { it.toDoubleOrNull()?.takeIf(Double::isFinite) ?: return null }
    }
}
