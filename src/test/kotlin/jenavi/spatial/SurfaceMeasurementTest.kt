package jenavi.spatial

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.locationtech.jts.geom.Coordinate
import org.locationtech.jts.geom.CoordinateFilter
import org.locationtech.jts.geom.Polygon

class SurfaceMeasurementTest {
    @Test
    fun `six oriented squares enclose a unit cube at projected coordinates`() {
        val faces = transformedCube { point ->
            point.x += 374420
            point.y += 283070
            point.z += 50
        }
        val result = SurfaceMeasurement.measure(faces)
        assertEquals(6.0, result.area)
        assertEquals(1.0, result.volume)
        assertTrue(result.closed)
        assertNull(result.volumeReason)
    }

    @Test
    fun `a missing face leaves the cube open`() {
        val result = SurfaceMeasurement.measure(cube().dropLast(1))
        assertEquals(5.0, result.area)
        assertNull(result.volume)
        assertFalse(result.closed)
        assertNotNull(result.volumeReason)
    }

    @Test
    fun `reversed and duplicate faces do not enclose a valid volume`() {
        val faces = cube()
        for (invalid in listOf(faces.drop(1) + faces.first().reverse(), faces + faces.first())) {
            val result = SurfaceMeasurement.measure(invalid)
            assertNull(result.volume)
            assertFalse(result.closed)
            assertNotNull(result.volumeReason)
        }
    }

    @Test
    fun `oppositely oriented disconnected shells do not report a volume difference`() {
        val reversed = transformedCube { point ->
            point.x = 2 * point.x + 3
            point.y *= 2
            point.z *= 2
        }.map(Polygon::reverse)
        val result = SurfaceMeasurement.measure(cube() + reversed)
        assertEquals(30.0, result.area)
        assertNull(result.volume)
        assertFalse(result.closed)
        assertEquals("Surfaces form disconnected shells", result.volumeReason)
    }

    @Test
    fun `an extruded self intersecting face cannot enclose a volume`() {
        val points = listOf("0 0", "3 3", "0 2", "2 0", "0 0")
        val bottom = points.reversed().joinToString(",") { "$it 0" }
        val top = points.joinToString(",") { "$it 1" }
        val walls = points.zipWithNext { a, b -> "$a 0,$b 0,$b 1,$a 1,$a 0" }
        val faces = (listOf(bottom, top) + walls).map { polygon("POLYGON Z (($it))") }
        val result = SurfaceMeasurement.measure(faces)
        assertNull(result.volume)
        assertFalse(result.closed)
        assertEquals("A surface has invalid polygon topology", result.volumeReason)
    }

    @Test
    fun `vertical polygon area subtracts a hole with the same winding as the exterior`() {
        val panel = polygon("POLYGON Z ((0 0 0,0 3 0,0 3 3,0 0 3,0 0 0)," +
            "(0 1 1,0 2 1,0 2 2,0 1 2,0 1 1))")
        val result = SurfaceMeasurement.measure(listOf(panel))
        assertEquals(8.0, result.area)
        assertNull(result.volume)
        assertFalse(result.closed)
    }

    @Test
    fun `concave polygon uses its planar area when elevation is absent`() {
        val face = polygon("POLYGON ((0 0,2 0,2 1,1 1,1 2,0 2,0 0))")
        val result = SurfaceMeasurement.measure(listOf(face))
        assertEquals(3.0, result.area)
        assertNull(result.volume)
        assertFalse(result.closed)
        assertEquals("Surfaces are missing elevation", result.volumeReason)
    }

    private fun cube() = listOf(
        "0 0 0,0 1 0,1 1 0,1 0 0,0 0 0",
        "0 0 1,1 0 1,1 1 1,0 1 1,0 0 1",
        "0 0 0,1 0 0,1 0 1,0 0 1,0 0 0",
        "1 0 0,1 1 0,1 1 1,1 0 1,1 0 0",
        "1 1 0,0 1 0,0 1 1,1 1 1,1 1 0",
        "0 1 0,0 0 0,0 0 1,0 1 1,0 1 0",
    ).map { polygon("POLYGON Z (($it))") }

    private fun transformedCube(transform: (Coordinate) -> Unit) = cube().onEach { polygon ->
        polygon.apply(CoordinateFilter(transform))
        polygon.geometryChanged()
    }

    private fun polygon(wkt: String) = SpatialGeometry.parse("<EPSG:5186> $wkt") as Polygon
}
