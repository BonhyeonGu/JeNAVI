package jenavi.spatial

import org.apache.sis.referencing.CRS
import org.apache.sis.referencing.CommonCRS
import org.locationtech.jts.geom.Coordinate
import org.locationtech.jts.geom.CoordinateFilter
import org.locationtech.jts.geom.Geometry
import org.locationtech.jts.geom.GeometryFactory
import org.locationtech.jts.io.WKTReader
import org.locationtech.jts.operation.distance3d.Distance3DOp

/** Metric geometry in the stored CityGML convention: EPSG:5186 easting, northing, optional Z. */
internal object SpatialGeometry {
    private val factory = GeometryFactory()
    private val projection by lazy {
        CRS.findOperation(CommonCRS.WGS84.normalizedGeographic(), CRS.forCode("EPSG:5186"), null).mathTransform
    }

    private fun crsKind(crs: String): String? = when (crs.trim().removeSurrounding("<", ">")) {
        "EPSG:5186", "http://www.opengis.net/def/crs/EPSG/0/5186" -> "metric"
        "OGC:CRS84", "CRS84", "http://www.opengis.net/def/crs/OGC/1.3/CRS84" -> "geographic"
        else -> null
    }

    fun point(coordinates: List<Double>, crs: String): Coordinate? {
        if (coordinates.size !in 2..3 || coordinates.any { !it.isFinite() }) return null
        val kind = crsKind(crs) ?: return null
        val x = coordinates[0]
        val y = coordinates[1]
        val z = coordinates.getOrNull(2) ?: Double.NaN
        if (kind == "metric") return Coordinate(x, y, z)
        if (x !in -180.0..180.0 || y !in -90.0..90.0) return null
        return runCatching {
            val northEast = DoubleArray(2)
            projection.transform(doubleArrayOf(x, y), 0, northEast, 0, 1)
            // SIS follows EPSG north/east axis order, while our stored CityGML uses east/north.
            Coordinate(northEast[1], northEast[0], z).takeIf { it.x.isFinite() && it.y.isFinite() }
        }.getOrNull()
    }

    /** Unqualified WKT is rejected rather than guessing its coordinate system. */
    fun parse(wkt: String): Geometry? {
        val text = wkt.trim()
        if (!text.startsWith("<")) return null
        val end = text.indexOf('>')
        if (end < 0) return null
        val crs = text.substring(1, end)
        if (crsKind(crs) == null) return null
        return runCatching {
            // PolyhedralSurface and MultiPolygon have the same WKT ring nesting.
            val body = text.substring(end + 1).trim().replaceFirst(Regex("^POLYHEDRALSURFACE\\b", RegexOption.IGNORE_CASE), "MULTIPOLYGON")
            val shape = WKTReader(factory).read(body)
            if (shape.isEmpty) return null
            shape.apply(CoordinateFilter { coordinate ->
                val values = if (coordinate.z.isNaN()) listOf(coordinate.x, coordinate.y)
                    else listOf(coordinate.x, coordinate.y, coordinate.z)
                val transformed = point(values, crs) ?: throw IllegalArgumentException("Invalid coordinate")
                coordinate.x = transformed.x
                coordinate.y = transformed.y
            })
            shape.geometryChanged()
            shape
        }.getOrNull()
    }

    /** Envelope midpoint, not a guaranteed interior point or a volume centroid. */
    fun center(geometry: Geometry, dimensions: Int): Coordinate? {
        if (dimensions !in 2..3 || geometry.isEmpty) return null
        val coordinates = geometry.coordinates
        if (coordinates.any { !it.x.isFinite() || !it.y.isFinite() }) return null
        if (dimensions == 3 && coordinates.any { !it.z.isFinite() }) return null
        val envelope = geometry.envelopeInternal
        val z = if (dimensions == 3) coordinates.minOf { it.z } / 2 + coordinates.maxOf { it.z } / 2 else Double.NaN
        return Coordinate(envelope.minX / 2 + envelope.maxX / 2, envelope.minY / 2 + envelope.maxY / 2, z)
    }

    fun geometry(point: Coordinate): Geometry = factory.createPoint(point.copy())

    /** Straight-line minimum distance to the stored geometry, never a traversable route length. */
    fun distance(origin: Coordinate, target: Geometry, dimensions: Int): Double? {
        if (dimensions !in 2..3 || target.isEmpty || !origin.x.isFinite() || !origin.y.isFinite()) return null
        val coordinates = target.coordinates
        if (coordinates.any { !it.x.isFinite() || !it.y.isFinite() }) return null
        if (dimensions == 3 && (!origin.z.isFinite() || coordinates.any { !it.z.isFinite() })) return null
        return runCatching {
            if (dimensions == 3) Distance3DOp.distance(geometry(origin), target) else geometry(origin).distance(target)
        }.getOrNull()?.takeIf { it.isFinite() && it >= 0 }
    }
}
