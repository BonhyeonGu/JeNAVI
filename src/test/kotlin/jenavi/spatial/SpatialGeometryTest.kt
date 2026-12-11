package jenavi.spatial

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.locationtech.jts.geom.Coordinate

class SpatialGeometryTest {
    private val metric = "<http://www.opengis.net/def/crs/EPSG/0/5186> "

    @Test
    fun `vertical window has a true surface distance in three dimensions`() {
        val window = SpatialGeometry.parse(metric + "POLYGON Z ((10 -1 0, 10 1 0, 10 1 2, 10 -1 2, 10 -1 0))")!!
        assertEquals(10.0, SpatialGeometry.distance(Coordinate(0.0, 0.0, 1.0), window, 3)!!, 1e-9)
        assertEquals(3.0, SpatialGeometry.distance(Coordinate(10.0, 0.0, 5.0), window, 3)!!, 1e-9)
        assertEquals(0.0, SpatialGeometry.distance(Coordinate(10.0, 0.0, 5.0), window, 2)!!, 1e-9)
    }

    @Test
    fun `missing elevation is unavailable in 3D rather than ground level`() {
        val flat = SpatialGeometry.parse(metric + "LINESTRING (0 0, 10 0)")!!
        assertNull(SpatialGeometry.distance(Coordinate(5.0, 2.0, 3.0), flat, 3))
        assertNull(SpatialGeometry.center(flat, 3))
        assertEquals(2.0, SpatialGeometry.distance(Coordinate(5.0, 2.0), flat, 2)!!, 1e-9)
        val elevated = SpatialGeometry.parse(metric + "POINT Z (0 0 4)")!!
        assertNull(SpatialGeometry.distance(Coordinate(0.0, 0.0), elevated, 3))
    }

    @Test
    fun `CRS84 projection uses east north ordering and preserves altitude`() {
        val point = SpatialGeometry.point(listOf(127.0, 38.0, 12.5), "OGC:CRS84")!!
        assertEquals(200000.0, point.x, 0.01)
        assertEquals(600000.0, point.y, 0.01)
        assertEquals(12.5, point.z)
        val parsed = SpatialGeometry.parse("<http://www.opengis.net/def/crs/OGC/1.3/CRS84> POINT Z (127 38 12.5)")!!
        assertEquals(point.x, parsed.coordinate.x, 1e-9)
        assertEquals(point.y, parsed.coordinate.y, 1e-9)
        assertEquals(point.z, parsed.coordinate.z, 1e-9)
    }

    @Test
    fun `metric coordinates remain unchanged and unknown CRS is rejected`() {
        assertEquals(Coordinate(123.0, 456.0, 7.0), SpatialGeometry.point(listOf(123.0, 456.0, 7.0), "EPSG:5186"))
        assertNull(SpatialGeometry.point(listOf(123.0, 45.0), "EPSG:4326"))
        assertNull(SpatialGeometry.point(listOf(181.0, 45.0), "OGC:CRS84"))
        assertNull(SpatialGeometry.point(listOf(Double.NaN, 45.0), "EPSG:5186"))
        assertNull(SpatialGeometry.parse("POINT (1 2)"))
        assertNull(SpatialGeometry.parse("<unknown> POINT (1 2)"))
        assertNull(SpatialGeometry.parse(metric + "POINT EMPTY"))
    }

    @Test
    fun `center reports the envelope midpoint with optional elevation`() {
        val shape = SpatialGeometry.parse(metric + "POLYHEDRALSURFACE Z (((0 0 2, 10 0 2, 10 4 6, 0 0 2)))")!!
        val center = SpatialGeometry.center(shape, 3)!!
        assertEquals(5.0, center.x)
        assertEquals(2.0, center.y)
        assertEquals(4.0, center.z)
        assertTrue(SpatialGeometry.center(shape, 2)!!.z.isNaN())
    }
}
