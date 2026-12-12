package jenavi.spatial

import jenavi.Ontology
import jenavi.city.CityBuildingParts
import jenavi.city.CityRepository
import jenavi.city.CityService
import jenavi.sta.StaObservationRdf
import jenavi.v1.EntityService
import org.apache.jena.ontology.OntModelSpec
import org.apache.jena.rdf.model.ModelFactory
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.locationtech.jts.geom.Coordinate
import org.locationtech.jts.geom.CoordinateFilter
import org.locationtech.jts.geom.Polygon
import java.io.StringReader

class SurfaceMeasurementTest {
    @Test
    fun `measure uses discovery names and measures exterior geometry through CityModel membership`() {
        val model = ModelFactory.createOntologyModel(OntModelSpec.OWL_MEM)
        try {
            val cityModel = "https://example.org/lab_pre#model"
            val room = "https://example.org/lab_pre#room"
            val window = "https://example.org/lab_pre#window"
            val device = "urn:test:device"
            model.read(StringReader("""
                @prefix core: <${CityRepository.CITY_CORE}> .
                @prefix bldg: <${CityBuildingParts.BLDG}> .
                @prefix grp: <${CityBuildingParts.GROUP}> .
                @prefix ig: <${CityRepository.IGML}> .
                @prefix sta: <${StaObservationRdf.NS}> .
                @prefix skos: <http://www.w3.org/2004/02/skos/core#> .
                @prefix rdfs: <http://www.w3.org/2000/01/rdf-schema#> .
                @prefix geo: <http://www.opengis.net/ont/geosparql#> .
                @prefix gml: <http://www.opengis.net/ont/gml#> .
                <https://example.org/lab/indoor> a ig:IndoorFeatures ; ig:name "Smart_City_Lab" ;
                    ig:primalSpaceFeatures <urn:test:primal> .
                <urn:test:primal> ig:cellSpaceMember <urn:test:room-cell> .
                <urn:test:room-cell> a ig:CellSpace ; ig:name "실내테스트실" ;
                    ig:externalReference <urn:test:room-reference> .
                <urn:test:room-reference> ig:uri <$room> .
                <$cityModel> a core:CityModel ; rdfs:label "P-001" ; core:CityModel.cityObjectMember <urn:test:group> .
                <urn:test:group> grp:CityObjectGroup.groupMember <urn:test:role> .
                <urn:test:role> grp:Role.groupMember <urn:test:building> .
                <urn:test:building> a bldg:Building ; bldg:AbstractBuilding.boundedBy <urn:test:wall> .
                <urn:test:wall> a bldg:WallSurface ; geo:hasGeometry <urn:test:wall-shape> .
                <urn:test:wall-shape> a gml:MultiSurface ; geo:asWKT "<EPSG:5186> POLYGON ((0 0, 4 0, 0 4, 0 0))" .
                <$room> a bldg:Room ; rdfs:label "Room ID" .
                <$window> a bldg:Window ; rdfs:label "Window ID" ; skos:altLabel "SSW2" .
                <$device> a sta:Thing ; sta:name "SMARTCITYLAB_LIGHT1" .
            """.trimIndent()), null, "TURTLE")
            val ontology = Ontology(model)
            val cities = CityService(CityRepository(ontology))
            val discovered = EntityService(ontology, cities).search().items.associate { it.id to it.name }

            val measurements = SurfaceService(ontology, cities)
                .list(SurfaceRequest(mode = "measure", entityIds = listOf(cityModel, room, window, device)))
                .items.map { it as EntityMeasurement }.associateBy { it.id }
            assertEquals(discovered, measurements.mapValues { it.value.name })
            assertEquals("Smart City Lab", measurements.getValue(cityModel).name)
            assertEquals(8.0, measurements.getValue(cityModel).area)
            assertNull(measurements.getValue(cityModel).volume)
            assertEquals("실내테스트실", measurements.getValue(room).name)
            assertEquals("SSW2", measurements.getValue(window).name)
        } finally {
            model.close()
        }
    }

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
