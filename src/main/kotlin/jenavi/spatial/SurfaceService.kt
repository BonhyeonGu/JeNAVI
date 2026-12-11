package jenavi.spatial

import com.fasterxml.jackson.annotation.JsonInclude
import jenavi.Ontology
import jenavi.city.CityBuildingParts
import jenavi.city.CityRepository
import jenavi.city.CityService
import org.apache.jena.query.ParameterizedSparqlString
import org.apache.jena.query.QueryExecution
import org.apache.jena.rdf.model.Model
import org.apache.jena.vocabulary.RDF
import org.locationtech.jts.geom.LineString
import org.locationtech.jts.geom.MultiPolygon
import org.locationtech.jts.geom.Polygon
import org.springframework.http.HttpStatus
import org.springframework.stereotype.Service
import org.springframework.web.server.ResponseStatusException
import java.net.URI
import java.nio.charset.StandardCharsets.UTF_8
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.TimeUnit

data class SurfaceRequest(
    val building: String? = null, val geometryId: String? = null, val cursor: String? = null,
    val limit: Int = 5, val entityId: String? = null,
)
data class SurfaceReference(val id: String, val sourceId: String)
data class SurfacePolygon(val index: Int, val rings: List<List<List<Double>>>)
data class SurfacePage<T>(
    val building: String?, val geometryId: String?, val items: List<T>, val nextCursor: String?, val crs: String? = null,
    @get:JsonInclude(JsonInclude.Include.NON_NULL) val entityId: String? = null,
)

@Service
class SurfaceService(private val ontology: Ontology, private val city: CityService) {
    fun list(request: SurfaceRequest): SurfacePage<*> {
        val (building, geometryId, cursor, limit, entityId) = request
        requireValid((building != null) xor (entityId != null), "Supply exactly one of building or entityId")
        requireValid(building == null || building.isNotBlank() && building.length <= ID_LIMIT,
            "building must contain 1 to $ID_LIMIT characters")
        requireValid(entityId == null || validIri(entityId), "entityId must be an absolute RDF IRI")
        requireValid(limit in 1..20, "limit must be between 1 and 20")
        requireValid(geometryId == null || validIri(geometryId), "geometryId must be an absolute RDF IRI")
        val buildingIri = building?.takeIf(::validIri)
        val datasetModel = building?.takeUnless(::validIri)?.let {
            city.building(it)?.cityModelUri ?: notFound("Building dataset has no associated CityGML model")
        }
        val selection = building ?: "\u0000entity\u0000$entityId"
        val scope = Base64.getUrlEncoder().withoutPadding().encodeToString(MessageDigest.getInstance("SHA-256")
            .digest("$selection\u0000${geometryId.orEmpty()}".toByteArray(UTF_8)))
        val position = cursor?.let { decodeCursor(it, scope) }
        return ontology.readTx { graph ->
            val model = graph.baseModel
            val entity = buildingIri?.let(model::getResource)
            val root = entity?.takeIf { it.hasProperty(RDF.type, model.getResource(CityBuildingParts.BLDG + "Building")) }?.uri
            val cityModel = datasetModel ?: entity?.takeIf {
                it.hasProperty(RDF.type, model.getResource(CityRepository.CITY_CORE + "CityModel"))
            }?.uri
            if (entityId != null && !model.containsResource(model.getResource(entityId))) notFound("RDF entity not found")
            if (building != null && root == null && cityModel == null) notFound("CityGML building or model not found")
            if (geometryId == null) {
                requireValid(position == null || validIri(position), "Invalid surface cursor")
                val rows = references(model, root, cityModel, entityId, after = position, limit = limit + 1)
                val items = rows.take(limit)
                SurfacePage(building, null, items, if (rows.size > limit) encodeCursor(scope, items.last().id) else null,
                    entityId = entityId)
            } else {
                if (references(model, root, cityModel, entityId, geometry = geometryId, limit = 1).isEmpty()) {
                    notFound("MultiSurface was not found in the selected geometry scope")
                }
                val offset = position?.toIntOrNull() ?: 0
                requireValid(position == null || offset > 0, "Invalid polygon cursor")
                polygons(model, request, scope, offset)
            }
        }
    }

    private fun references(model: Model, root: String?, cityModel: String?, entityId: String?, after: String? = null,
                           geometry: String? = null, limit: Int): List<SurfaceReference> {
        val rootPattern = if (root == null) "?cityModel core:CityModel.cityObjectMember/(grp:CityObjectGroup.groupMember|grp:Role.groupMember)* ?root ."
            else "VALUES ?root { ?selectedRoot }"
        val ownerPattern = if (entityId != null) "VALUES ?owner { ?selectedEntity }" else """
              $rootPattern ?root a bldg:Building .
              ?root bldg:AbstractBuilding.consistsOfBuildingPart* ?part .
              ?part a ?partType . VALUES ?partType { bldg:Building bldg:BuildingPart }
              ?part bldg:AbstractBuilding.boundedBy? ?owner .
              FILTER(?owner = ?part || EXISTS {
                ?owner a ?surfaceType .
                VALUES ?surfaceType { bldg:WallSurface bldg:RoofSurface bldg:GroundSurface
                    bldg:OuterFloorSurface bldg:OuterCeilingSurface bldg:ClosureSurface }
              })
        """.trimIndent()
        val query = ParameterizedSparqlString("""
            PREFIX core: <${CityRepository.CITY_CORE}>
            PREFIX bldg: <${CityBuildingParts.BLDG}>
            PREFIX grp: <${CityBuildingParts.GROUP}>
            PREFIX geo: <$GEO>
            PREFIX gml: <http://www.opengis.net/ont/gml#>
            SELECT ?id (MIN(STR(?owner)) AS ?sourceId) WHERE {
              $ownerPattern
              ?owner geo:hasGeometry ?id .
              ?id a gml:MultiSurface; geo:asWKT ?wkt .
              FILTER(isIRI(?id) && isIRI(?owner) && isLiteral(?wkt))
              ${if (after == null) "" else "FILTER(STR(?id) > ?after)"}
              ${if (geometry == null) "" else "FILTER(?id = ?selectedGeometry)"}
            } GROUP BY ?id ORDER BY STR(?id) LIMIT $limit
        """.trimIndent())
        root?.let { query.setIri("selectedRoot", it) }
        cityModel?.let { query.setIri("cityModel", it) }
        entityId?.let { query.setIri("selectedEntity", it) }
        after?.let { query.setLiteral("after", it) }
        geometry?.let { query.setIri("selectedGeometry", it) }
        return QueryExecution.model(model).query(query.asQuery()).timeout(5, TimeUnit.SECONDS).build().use { execution ->
            val rows = execution.execSelect()
            buildList { while (rows.hasNext()) rows.next().let { add(SurfaceReference(it.getResource("id").uri, it.getLiteral("sourceId").string)) } }
        }
    }

    private fun polygons(model: Model, request: SurfaceRequest, scope: String, offset: Int): SurfacePage<SurfacePolygon> {
        val id = checkNotNull(request.geometryId)
        val values = model.listObjectsOfProperty(model.getResource(id), model.createProperty(GEO + "asWKT"))
        val wkt = try {
            val value = if (values.hasNext()) values.next() else invalidGeometry("MultiSurface has no WKT")
            if (!value.isLiteral || values.hasNext()) invalidGeometry("MultiSurface must have one unambiguous WKT value")
            value.asLiteral().lexicalForm
        } finally { values.close() }
        if (wkt.length > 8_000_000) invalidGeometry("MultiSurface WKT is too large to page")
        val geometry = SpatialGeometry.parse(wkt)
        if (geometry !is MultiPolygon && geometry !is Polygon) invalidGeometry("MultiSurface has no supported polygon geometry or CRS")
        requireValid(offset < geometry.numGeometries, "Polygon cursor is beyond the end of this MultiSurface")
        val items = mutableListOf<SurfacePolygon>()
        var vertices = 0
        for (i in offset until minOf(offset + request.limit, geometry.numGeometries)) {
            val polygon = geometry.getGeometryN(i) as Polygon
            if (polygon.numPoints > VERTEX_LIMIT && items.isEmpty()) invalidGeometry("A single polygon exceeds the page vertex budget")
            if (vertices + polygon.numPoints > VERTEX_LIMIT) break
            val rings = listOf(polygon.exteriorRing) + List(polygon.numInteriorRing, polygon::getInteriorRingN)
            items += SurfacePolygon(i, rings.map(::coordinates))
            vertices += polygon.numPoints
        }
        val next = offset + items.size
        return SurfacePage(request.building, id, items,
            if (next < geometry.numGeometries) encodeCursor(scope, next.toString()) else null, "EPSG:5186", request.entityId)
    }

    private fun coordinates(ring: LineString) = ring.coordinates.map {
        if (it.z.isNaN()) listOf(it.x, it.y) else listOf(it.x, it.y, it.z)
    }

    private fun encodeCursor(scope: String, position: String): String =
        Base64.getUrlEncoder().withoutPadding().encodeToString("$scope:$position".toByteArray(UTF_8))

    private fun decodeCursor(cursor: String, scope: String): String {
        requireValid(cursor.length in 1..12000, "Invalid cursor")
        val value = runCatching { String(Base64.getUrlDecoder().decode(cursor), UTF_8) }.getOrNull().orEmpty()
        requireValid(value.startsWith("$scope:") && value.length > scope.length + 1, "Cursor must match the selected building or entity and geometryId")
        return value.substring(scope.length + 1)
    }

    private fun validIri(value: String): Boolean = value.length in 1..ID_LIMIT &&
        runCatching { URI(value).isAbsolute }.getOrDefault(false)

    private fun requireValid(condition: Boolean, message: String) {
        if (!condition) throw ResponseStatusException(HttpStatus.BAD_REQUEST, message)
    }

    private fun notFound(message: String): Nothing = throw ResponseStatusException(HttpStatus.NOT_FOUND, message)
    private fun invalidGeometry(message: String): Nothing = throw ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY, message)

    private companion object {
        const val GEO = "http://www.opengis.net/ont/geosparql#"
        const val ID_LIMIT = 2048
        const val VERTEX_LIMIT = 1500
    }
}
