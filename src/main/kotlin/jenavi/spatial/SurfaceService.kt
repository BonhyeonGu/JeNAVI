package jenavi.spatial

import com.fasterxml.jackson.annotation.JsonInclude
import com.fasterxml.jackson.annotation.JsonSetter
import com.fasterxml.jackson.annotation.Nulls
import jenavi.Ontology
import jenavi.city.CityBuildingParts
import jenavi.city.CityRepository
import jenavi.city.CityService
import jenavi.city.cityEntityName
import jenavi.sta.StaObservationRdf
import jenavi.v1.EmptyMatchException
import jenavi.v1.UnresolvedReference
import jenavi.v1.UnresolvedReferencesException
import jenavi.v1.catalogSpaces
import jenavi.v1.closestCanonicalValues
import jenavi.v1.sensorThingsEntityName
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
import java.util.concurrent.ConcurrentHashMap

data class SurfaceRequest(
    val building: String? = null, val geometryId: String? = null, val cursor: String? = null,
    val limit: Int = 5, val entityId: String? = null,
    val mode: String = "list",
    @param:JsonSetter(contentNulls = Nulls.FAIL) val entityIds: List<String>? = null,
    val sortBy: String = "area", val order: String = "desc",
)
data class SurfaceReference(val id: String, val sourceId: String)
data class SurfacePolygon(val index: Int, val rings: List<List<List<Double>>>)
data class SurfacePage<T>(
    val building: String?, val geometryId: String?, val items: List<T>, val nextCursor: String?, val crs: String? = null,
    @get:JsonInclude(JsonInclude.Include.NON_NULL) val entityId: String? = null,
    @get:JsonInclude(JsonInclude.Include.NON_NULL) val mode: String? = null,
    @get:JsonInclude(JsonInclude.Include.NON_NULL) val areaUnit: String? = null,
    @get:JsonInclude(JsonInclude.Include.NON_NULL) val volumeUnit: String? = null,
)
data class StoredMeasurementAttribute(val name: String, val value: String, val unit: String?, val source: String = "stored")
data class EntityMeasurement(val id: String, val name: String, val area: Double?, val volume: Double?,
    val closed: Boolean, val volumeReason: String?, val attributes: List<StoredMeasurementAttribute>)

@Service
class SurfaceService(private val ontology: Ontology, private val city: CityService) {
    private data class MeasurementKey(val revision: Long, val id: String, val exterior: Boolean)
    private val measurements = ConcurrentHashMap<MeasurementKey, EntityMeasurement>()
    init { ontology.onRdfReload { measurements.clear() } }

    fun list(request: SurfaceRequest): SurfacePage<*> {
        val (building, geometryId, _, limit, entityId) = request
        val (scope, position) = validateArguments(request)
        if (request.mode == "measure") return measure(request)
        val cityModel = building?.let { city.resolveBuildingReference(it).cityModelUri }
        return ontology.readTx { graph ->
            val model = graph.baseModel
            if (entityId != null && !model.containsResource(model.getResource(entityId))) {
                throw UnresolvedReferencesException(listOf(UnresolvedReference("entityId", entityId, emptyList())))
            }
            if (geometryId == null) {
                val rows = if (building != null && cityModel == null) emptyList() else
                    references(model, cityModel, entityId, after = position, limit = limit + 1)
                val items = rows.take(limit)
                SurfacePage(building, null, items, if (rows.size > limit) encodeCursor(scope, items.last().id) else null,
                    entityId = entityId)
            } else {
                val offset = position?.toIntOrNull() ?: 0
                if ((building != null && cityModel == null) ||
                    references(model, cityModel, entityId, geometry = geometryId, limit = 1).isEmpty()) {
                    val multiSurface = model.getResource("http://www.opengis.net/ont/gml#MultiSurface")
                    if (!model.contains(model.getResource(geometryId), RDF.type, multiSurface)) {
                        val resources = model.listResourcesWithProperty(RDF.type, multiSurface)
                        val suggestions = try {
                            closestCanonicalValues(geometryId, resources.toList().filter { it.isURIResource }.map { it.uri })
                        } finally { resources.close() }
                        throw UnresolvedReferencesException(listOf(UnresolvedReference("geometryId", geometryId, suggestions)))
                    }
                    throw EmptyMatchException(SurfacePage<SurfacePolygon>(building, geometryId, emptyList(), null, entityId = entityId),
                        "No surfaces matched the requested scope")
                }
                polygons(model, request, scope, offset)
            }
        }
    }

    private fun measure(request: SurfaceRequest): SurfacePage<EntityMeasurement> {
        val building = request.building?.let { city.resolveBuildingReference(it) }
        val revision = ontology.rdfRevision
        val buildings = city.details()
        val buildingNames = buildings.associate { (it.cityModelUri ?: it.indoorUri) to it.name }
        val roomNames by lazy { catalogSpaces(buildings) }
        return ontology.readTx { graph ->
            val model = graph.baseModel
            val ids = request.entityIds ?: listOfNotNull(request.entityId ?: building?.cityModelUri ?: building?.indoorUri)
            val unresolved = ids.mapIndexedNotNull { index, id ->
                if (model.containsResource(model.getResource(id))) null else UnresolvedReference(
                    if (request.entityIds != null) "entityIds[$index]" else "entityId", id, emptyList())
            }
            if (unresolved.isNotEmpty()) throw UnresolvedReferencesException(unresolved)
            val rows = ids.distinct().map { id ->
                val exterior = request.building != null || request.entityIds != null && model.contains(
                    model.getResource(id), RDF.type, model.getResource(CityRepository.CITY_CORE + "CityModel"))
                val key = MeasurementKey(revision, id, exterior)
                measurements[key] ?: run {
                    val refs = if (request.building != null && building?.cityModelUri == null) emptyList() else
                        references(model, if (exterior) id else null, if (exterior) null else id, limit = Int.MAX_VALUE)
                    val polygons = mutableListOf<Polygon>()
                    var reason: String? = null
                    for (reference in refs) {
                        val values = model.listObjectsOfProperty(model.getResource(reference.id), model.createProperty(GEO + "asWKT"))
                        val wkts = try { values.toList() } finally { values.close() }
                        val geometry = wkts.singleOrNull()?.takeIf { it.isLiteral }?.asLiteral()?.string?.let(SpatialGeometry::parse)
                        if (geometry !is Polygon && geometry !is MultiPolygon) {
                            reason = "MultiSurface has no unambiguous supported polygon geometry or CRS"
                            break
                        }
                        for (index in 0 until geometry.numGeometries) polygons += geometry.getGeometryN(index) as Polygon
                    }
                    val result = if (reason == null) SurfaceMeasurement.measure(polygons)
                        else GeometryMeasurement(null, null, false, reason)
                    val entity = model.getResource(id)
                    val name = buildingNames[id] ?: roomNames[id]?.name ?: if (
                        entity.hasProperty(RDF.type, model.getResource(StaObservationRdf.NS + "Thing")) ||
                        entity.hasProperty(RDF.type, model.getResource(StaObservationRdf.NS + "ObservedProperty"))
                    ) sensorThingsEntityName(entity) else cityEntityName(entity)
                    EntityMeasurement(id, name, result.area, result.volume, result.closed,
                        result.volumeReason, storedAttributes(model, id)).also { row ->
                        if (ontology.rdfRevision == revision) {
                            measurements[key] = row
                            if (ontology.rdfRevision != revision) measurements.remove(key)
                        }
                    }
                }
            }
            val value: (EntityMeasurement) -> Double? = if (request.sortBy == "volume") ({ it.volume }) else ({ it.area })
            val comparator = Comparator<EntityMeasurement> { left, right ->
                val a = value(left)
                val b = value(right)
                when { a == null && b == null -> 0; a == null -> 1; b == null -> -1
                    request.order == "desc" -> b.compareTo(a); else -> a.compareTo(b) }
            }.thenBy { it.id }
            SurfacePage(request.building, null, rows.sortedWith(comparator), null, "EPSG:5186", request.entityId,
                mode = "measure", areaUnit = "m²", volumeUnit = "m³")
        }
    }

    private fun storedAttributes(model: Model, id: String): List<StoredMeasurementAttribute> {
        val attributes = model.listObjectsOfProperty(model.getResource(id), model.getProperty(CityRepository.CITY_CORE + "AbstractCityObject.abstractGenericAttribute"))
        val nodes = try { attributes.toList() } finally { attributes.close() }
        val generics = CityRepository.CITY_CORE.substringBeforeLast('/') + "/generics#"
        return nodes.filter { it.isResource }.flatMap { node ->
            val statements = node.asResource().listProperties()
            val properties = try { statements.toList() } finally { statements.close() }
            val names = properties.filter { it.predicate.uri in setOf("http://www.w3.org/2004/02/skos/core#altLabel",
                "http://www.w3.org/2004/02/skos/core#prefLabel", "http://www.w3.org/2000/01/rdf-schema#label") }
                .mapNotNull { it.`object`.takeIf { value -> value.isLiteral }?.asLiteral()?.string }
                .filter { it in setOf("Dimensions.Area", "Dimensions.Volume") }.distinct()
            val units = properties.filter { it.predicate.uri in setOf(generics + "MeasureAttribute.uom",
                "http://qudt.org/schema/qudt/unit", "http://www.ontology-of-units-of-measure.org/resource/om-2/hasUnit") }
                .map { if (it.`object`.isLiteral) it.string else it.`object`.toString() }.distinct().ifEmpty { listOf(null) }
            val values = properties.filter { it.predicate.uri.startsWith(generics) && it.predicate.uri.endsWith(".value") && it.`object`.isLiteral }
            names.flatMap { name -> values.flatMap { value -> units.map { unit -> StoredMeasurementAttribute(name, value.string, unit) } } }
        }.distinct().sortedWith(compareBy<StoredMeasurementAttribute> { it.name }.thenBy { it.value }.thenBy { it.unit })
    }

    private fun references(model: Model, cityModel: String?, entityId: String?, after: String? = null,
                           geometry: String? = null, limit: Int): List<SurfaceReference> {
        val ownerPattern = if (entityId != null) "VALUES ?owner { ?selectedEntity }" else """
              ?cityModel core:CityModel.cityObjectMember/(grp:CityObjectGroup.groupMember|grp:Role.groupMember)* ?root .
              ?root a bldg:Building .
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

    private fun invalidGeometry(message: String): Nothing = throw ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY, message)

    companion object {
        private const val GEO = "http://www.opengis.net/ont/geosparql#"
        private const val ID_LIMIT = 2048
        private const val VERTEX_LIMIT = 1500

        internal fun validateArguments(request: SurfaceRequest, validateEntityIris: Boolean = true): Pair<String, String?> {
            val (building, geometryId, cursor, limit, entityId) = request
            requireValid(request.mode in setOf("list", "measure"), "mode must be list or measure")
            requireValid(listOf(building, entityId, request.entityIds).count { it != null } == 1, "Supply exactly one of building, entityId or entityIds")
            requireValid(building == null || building.isNotBlank() && building.length <= ID_LIMIT,
                "building must contain 1 to $ID_LIMIT characters")
            requireValid(!validateEntityIris || entityId == null || validIri(entityId), "entityId must be an absolute RDF IRI")
            requireValid(request.sortBy in setOf("area", "volume") && request.order in setOf("asc", "desc"), "Invalid measurement sortBy or order")
            if (request.mode == "measure") {
                requireValid(geometryId == null && cursor == null, "geometryId and cursor apply only to list mode")
                request.entityIds?.let { ids -> requireValid(ids.size in 1..50 && (!validateEntityIris || ids.all(::validIri)), "entityIds must contain 1 to 50 absolute RDF IRIs") }
                return "" to null
            }
            requireValid(request.entityIds == null, "entityIds requires measure mode")
            requireValid(limit in 1..20, "limit must be between 1 and 20")
            requireValid(geometryId == null || validIri(geometryId), "geometryId must be an absolute RDF IRI")
            val selection = building ?: "\u0000entity\u0000$entityId"
            val scope = Base64.getUrlEncoder().withoutPadding().encodeToString(MessageDigest.getInstance("SHA-256")
                .digest("$selection\u0000${geometryId.orEmpty()}".toByteArray(UTF_8)))
            val position = cursor?.let { decodeCursor(it, scope) }
            if (geometryId == null) requireValid(position == null || validIri(position), "Invalid surface cursor")
            else requireValid(position == null || (position.toIntOrNull() ?: 0) > 0, "Invalid polygon cursor")
            return scope to position
        }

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
    }
}
