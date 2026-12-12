package jenavi.spatial

import com.fasterxml.jackson.annotation.JsonSetter
import com.fasterxml.jackson.annotation.Nulls
import com.fasterxml.jackson.databind.ObjectMapper
import jenavi.Ontology
import jenavi.city.CityBuildingParts
import jenavi.city.CityRepository
import jenavi.city.CityService
import jenavi.city.CityOpenings
import jenavi.city.cityEntityName
import jenavi.sta.StaObservationRdf
import jenavi.v1.UnresolvedReference
import jenavi.v1.UnresolvedReferencesException
import org.apache.jena.query.ParameterizedSparqlString
import org.apache.jena.query.QueryExecution
import org.apache.jena.query.QueryCancelledException
import org.apache.jena.rdf.model.Model
import org.locationtech.jts.geom.Coordinate
import org.locationtech.jts.geom.Geometry
import org.locationtech.jts.geom.GeometryFactory
import org.springframework.http.HttpStatus
import org.springframework.stereotype.Service
import org.springframework.web.server.ResponseStatusException
import java.net.URI
import java.util.concurrent.TimeUnit

data class ProximityRequest(
    val originId: String? = null, val coordinates: List<Double>? = null, val crs: String? = null,
    val targetType: String? = null, val building: String? = null, val dimensions: Int? = null, val limit: Int? = null,
    @param:JsonSetter(contentNulls = Nulls.FAIL) val originIds: List<String>? = null,
    @param:JsonSetter(contentNulls = Nulls.FAIL) val targetIds: List<String>? = null,
)
data class ProximityOrigin(val id: String?, val coordinates: List<Double>, val sourceIds: List<String>)
data class NearbyEntity(val id: String, val name: String, val distanceMeters: Double, val geometrySourceIds: List<String>, val representativeCoordinates: List<Double>?, val centerDistance: Double = distanceMeters)
data class NearbyReference(val id: String, val name: String)
data class NearbyPair(val origin: NearbyReference, val target: NearbyReference, val distance: Double, val centerDistance: Double = distance)
data class SkippedGeometry(val field: String, val id: String, val reason: String)
data class ProximityResponse(
    val status: String, val targetType: String?, val building: String?, val dimensions: Int,
    val origin: ProximityOrigin, val items: List<NearbyEntity>, val candidateCount: Int, val excludedCount: Int,
    val truncated: Boolean, val warnings: List<String>, val candidateLimit: Int = 1000,
    val crs: String = "EPSG:5186", val distanceUnit: String = "m",
    val method: String = "minimum straight-line distance between nearest parts of origin and target geometries; ties use envelope-centre distance, then IDs; 3D requires point origins",
    val rows: List<NearbyPair> = emptyList(), val skipped: List<SkippedGeometry> = emptyList(),
    val origins: List<ProximityOrigin> = emptyList(),
)

internal fun ProximityResponse.emptyReason(): String = when {
    origin.coordinates.isEmpty() && origins.none { it.coordinates.isNotEmpty() } ->
        "No origin has usable geometry for the requested dimensions."
    candidateCount == 0 -> "No target candidates matched the requested scope."
    excludedCount == 0 -> "No target candidates matched the requested scope after excluding the origins."
    else -> "No eligible target candidate has usable geometry for the requested CRS/dimensions."
}

/** Reads graph geometry, never dereferences RDF identifiers or infers device heights. */
@Service
class ProximityService(private val ontology: Ontology, private val city: CityService, private val mapper: ObjectMapper) {
    fun nearby(request: ProximityRequest): ProximityResponse {
        val type = request.targetType?.lowercase()
        check(type == null || type in setOf("window", "door", "room", "sensor", "building"), "Unsupported targetType")
        check(listOf(request.originId, request.originIds, request.coordinates).count { it != null } == 1,
            "Supply exactly one of originId, originIds or coordinates")
        check((type != null) xor (request.targetIds != null), "Supply exactly one of targetType or targetIds")
        val limit = request.limit ?: request.originIds?.size ?: 5
        check(limit in 1..50, "limit must be between 1 and 50")
        check(request.coordinates != null || request.crs == null, "crs applies only to coordinate origins")
        val dimensions = request.dimensions ?: request.coordinates?.size ?: 2
        check(dimensions == 2 || dimensions == 3, "dimensions must be 2 or 3")
        val references = buildList {
            request.originId?.let { add("originId" to it) }
            for ((field, ids) in listOf("originIds" to request.originIds, "targetIds" to request.targetIds)) {
                if (ids == null) continue
                check(ids.size in 1..50, "$field must contain 1 to 50 entity IDs")
                ids.forEachIndexed { index, id -> add("$field[$index]" to id) }
            }
        }
        references.forEach { (field, id) ->
            check(id.isNotBlank() && id.length <= 2048 && runCatching { URI(id).isAbsolute }.getOrDefault(false),
                "$field must be an absolute RDF IRI of at most 2048 characters")
        }
        val inputPoint = request.coordinates?.let {
            check(it.size in 2..3 && it.all(Double::isFinite), "coordinates must contain two or three finite numbers")
            check(dimensions <= it.size, "3D distance requires an explicit height")
            check(!request.crs.isNullOrBlank(), "crs is required for coordinates")
            SpatialGeometry.point(it, request.crs!!) ?: bad("Unsupported CRS or invalid coordinates")
        }
        val scope = request.building?.let { city.resolveBuildingReference(it) }
        val stem = CityOpenings.modelStem(scope?.cityModelUri)
        val buildings = if (type == "building" || references.isNotEmpty()) city.buildingReferences()
            .mapNotNull { building -> building.cityModelUri?.let { it to building.name } }.toMap() else emptyMap()
        return ontology.readTx { ontologyModel ->
            val model = ontologyModel.baseModel
            fun name(id: String) = buildings[id] ?: cityEntityName(model.getResource(id))
            val unresolved = references.filter { !model.containsResource(model.getResource(it.second)) }
                .map { (field, id) -> UnresolvedReference(field, id, emptyList()) }
            if (unresolved.isNotEmpty()) throw UnresolvedReferencesException(unresolved)
            val skipped = linkedSetOf<SkippedGeometry>()
            val candidates = request.targetIds?.mapIndexedNotNull { index, id ->
                val inScope = when {
                    request.building == null -> true
                    stem == null -> false
                    id == scope?.cityModelUri -> true
                    id.startsWith(stem) -> true
                    else -> model.listObjectsOfProperty(model.getResource(id),
                        model.getProperty("https://paper.9bon.org/ontologies/citylink/1.0#locatedInCityObject"))
                        .let { nodes -> try { nodes.toList().any { it.isURIResource && it.asResource().uri.startsWith(stem) } }
                            finally { nodes.close() } }
                }
                if (inScope) id else {
                    skipped += SkippedGeometry("targetIds[$index]", id, "Target is outside the requested building scope.")
                    null
                }
            }?.distinct() ?: when {
                scope != null && stem == null -> emptyList()
                type == "building" -> buildings.keys.filter { scope == null || it == scope.cityModelUri }.sorted()
                else -> candidates(model, type!!, stem)
            }
            var truncated = candidates.size > CANDIDATE_LIMIT
            val excludedTargets = mutableSetOf<String>()
            val cache = mutableMapOf<String, List<Shape>>()
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            fun load(id: String): List<Shape> = cache.getOrPut(id) {
                val remainingMs = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime())
                if (remainingMs <= 0) throw QueryCancelledException()
                shapes(model, id, remainingMs, id in buildings)
            }
            val origins = mutableListOf<ProximityOrigin>()
            var originSourcesTruncated = false
            val rows = mutableListOf<NearbyPair>()
            var items = emptyList<NearbyEntity>()
            var examined = 0
            val originIds = request.originIds ?: listOf(request.originId)
            try {
                for ((index, originId) in originIds.withIndex()) {
                    val originShapes = originId?.let(::load).orEmpty()
                    val originGeometry = inputPoint?.let(SpatialGeometry::geometry)
                        ?: originShapes.takeIf { it.isNotEmpty() }?.let { GeometryFactory().buildGeometry(it.map(Shape::geometry)) }
                    check(dimensions != 3 || originGeometry == null || originGeometry.dimension == 0,
                        "dimensions 3 requires a point origin; non-point origin geometry is supported only with dimensions 2")
                    val originPoint = originGeometry?.let { SpatialGeometry.center(it, dimensions) }
                    val sources = originShapes.map(Shape::source).distinct()
                    if (sources.size > 5) originSourcesTruncated = true
                    origins += ProximityOrigin(originId, originPoint?.let { coordinateList(it, dimensions) }.orEmpty(),
                        sources.take(5))
                    if (originPoint == null) {
                        skipped += SkippedGeometry(if (request.originIds == null) "originId" else "originIds[$index]",
                            originId!!, "Origin has no usable geometry for the requested dimensions")
                        continue
                    }
                    val originEntities = originShapes.map { it.entity }.toSet() + listOfNotNull(originId)
                    val collected = mutableListOf<NearbyEntity>()
                    for (id in candidates.take(CANDIDATE_LIMIT).filter { it !in originEntities }) {
                        if (System.nanoTime() >= deadline) { truncated = true; break }
                        val geometries = try { load(id) }
                            catch (_: QueryCancelledException) { truncated = true; break }
                        examined++
                        val usable = geometries.mapNotNull { shape ->
                            if (System.nanoTime() >= deadline) throw QueryCancelledException()
                            val targetCenter = SpatialGeometry.center(shape.geometry, dimensions)
                            val distance = if (targetCenter == null) null else if (dimensions == 2) {
                                runCatching { originGeometry.distance(shape.geometry) }.getOrNull()
                                    ?.takeIf { it.isFinite() && it >= 0 }
                            } else originGeometry.coordinates.mapNotNull { point ->
                                SpatialGeometry.distance(point, shape.geometry, dimensions)
                            }.minOrNull()
                            distance?.let { shape to it }
                        }
                        if (usable.isEmpty() || usable.size != geometries.size) {
                            excludedTargets += id
                            request.targetIds?.indexOf(id)?.let { targetIndex ->
                                skipped += SkippedGeometry("targetIds[$targetIndex]", id,
                                    "Target has no usable geometry for the requested CRS/dimensions")
                            }
                            continue
                        }
                        val nearest = usable.minBy { it.second }
                        val targetCenter = SpatialGeometry.center(GeometryFactory().buildGeometry(usable.map { it.first.geometry }), dimensions)!!
                        val centerDistance = SpatialGeometry.distance(originPoint, SpatialGeometry.geometry(targetCenter), dimensions)!!
                        collected += NearbyEntity(id, name(id), nearest.second, listOf(nearest.first.source),
                            coordinateList(targetCenter, dimensions), centerDistance)
                    }
                    val sorted = collected.sortedWith(compareBy<NearbyEntity> { it.distanceMeters }.thenBy { it.centerDistance }.thenBy { it.id })
                    if (request.originIds == null) items = sorted.take(limit)
                    else sorted.firstOrNull()?.let { target ->
                        rows += NearbyPair(NearbyReference(originId!!, name(originId)),
                            NearbyReference(target.id, target.name), target.distanceMeters, target.centerDistance)
                    }
                    if (System.nanoTime() >= deadline) { truncated = true; break }
                }
            } catch (_: QueryCancelledException) { truncated = true }
            val ranked = rows.sortedWith(compareBy<NearbyPair> { it.distance }.thenBy { it.centerDistance }.thenBy { it.origin.id }.thenBy { it.target.id }).take(limit)
            val excluded = excludedTargets.size
            val warnings = mutableListOf("Distances are geometric, not walkable routes. Stored geometry/location does not establish current device position.")
            if (request.coordinates == null) warnings += "Representative coordinates are geometry envelope midpoints used only for centre-distance ties, not closest points."
            if (originSourcesTruncated) warnings += "Origin provenance lists at most five geometry sources."
            if (stem != null) warnings += "Building scope is its associated CityGML dataset; sensors are scoped by CityLink installation links."
            if (dimensions == 3) warnings += "3D uses stored Z values without vertical datum conversion; missing Z is excluded."
            if (excluded > 0) warnings += "$excluded candidates lacked geometry compatible with the requested CRS/dimensions."
            if (truncated) warnings += "Candidate count or five-second processing budget exceeded; only $examined origin-target pairs examined. Results do not establish the globally nearest object. Narrow building scope."
            val status = if (truncated) "partial" else if (items.isEmpty() && ranked.isEmpty()) "no_results" else "ok"
            val response = ProximityResponse(status,
                type, request.building, dimensions,
                origins.firstOrNull() ?: ProximityOrigin(request.originId, emptyList(), emptyList()),
                items, minOf(candidates.size, CANDIDATE_LIMIT), excluded, truncated, warnings,
                rows = ranked, skipped = skipped.toList(), origins = if (request.originIds != null) origins else emptyList())
            if (status == "no_results") response.copy(warnings = warnings + response.emptyReason()) else response
        }
    }

    private fun candidates(model: Model, type: String, stem: String?): List<String> {
        if (type == "door" || type == "window") return CityOpenings.ids(model, type, stem, CANDIDATE_LIMIT + 1)
        val body = if (type == "sensor") "?stream a sta:Datastream; sta:thing ?id . ?id a sta:Thing ."
        else "?id a ?targetClass ."
        val scope = if (stem == null) "" else if (type == "sensor")
            "?id link:locatedInCityObject ?room . FILTER(STRSTARTS(STR(?room), ?stem))" else "FILTER(STRSTARTS(STR(?id), ?stem))"
        val query = query("SELECT DISTINCT ?id WHERE { $body $scope FILTER(isIRI(?id)) } ORDER BY ?id LIMIT ${CANDIDATE_LIMIT + 1}")
        if (type != "sensor") query.setIri("targetClass", BLDG + type.replaceFirstChar { it.uppercase() })
        if (stem != null) query.setLiteral("stem", stem)
        return select(model, query) { it.getResource("id").uri }
    }

    private data class Shape(val source: String, val geometry: Geometry, val entity: String)
    private fun shapes(model: Model, id: String, timeoutMs: Long, cityModel: Boolean): List<Shape> {
        // IndoorGML externalReference/uri may be a literal; STR/IRI normalizes both encodings.
        val owners = if (cityModel) """
            ?origin core:CityModel.cityObjectMember/(grp:CityObjectGroup.groupMember|grp:Role.groupMember)* ?entity .
            ?entity a bldg:Building .
        """ else """
            { BIND(?origin AS ?entity) }
            UNION { ?origin (ig:duality)?/ig:externalReference/ig:uri ?linked . BIND(IRI(STR(?linked)) AS ?entity) }
        """
        val query = query("""
            SELECT DISTINCT ?entity ?source ?wkt ?json WHERE {
              { $owners }
              { { ?entity (bldg:AbstractBuilding.consistsOfBuildingPart|bldg:AbstractBuilding.boundedBy)*/geo:hasGeometry ?source . ?source geo:asWKT ?wkt }
                UNION { ?entity sta:hasLocation ?source . ?source sta:location ?json } }
            } LIMIT 10001
        """.trimIndent()).also { it.setIri("origin", id) }
        val rows = select(model, query, timeoutMs) { row ->
            val geometry = row.get("wkt")?.takeIf { it.isLiteral }?.asLiteral()?.string?.let(SpatialGeometry::parse)
                ?: row.get("json")?.takeIf { it.isLiteral }?.asLiteral()?.string?.let { json ->
                    val point = runCatching { mapper.readTree(json) }.getOrNull()
                    val values = point?.path("coordinates")
                    if (point?.path("type")?.asText() != "Point" || values == null || !values.isArray || values.size() !in 2..3 || values.any { !it.isNumber }) null
                    else SpatialGeometry.point(values.map { it.asDouble() }, "OGC:CRS84")?.let(SpatialGeometry::geometry)
                }
            geometry?.let { Shape(row.get("source").toString(), it, row.getResource("entity").uri) }
        }
        // Never silently compute a distance to an incomplete building shell.
        return if (rows.size > 10000 || rows.any { it == null }) emptyList() else rows.filterNotNull()
    }

    private fun query(body: String) = ParameterizedSparqlString("""
        PREFIX core: <${CityRepository.CITY_CORE}>
        PREFIX grp: <${CityBuildingParts.GROUP}>
        PREFIX bldg: <$BLDG>
        PREFIX geo: <http://www.opengis.net/ont/geosparql#>
        PREFIX sta: <${StaObservationRdf.NS}>
        PREFIX link: <https://paper.9bon.org/ontologies/citylink/1.0#>
        PREFIX ig: <https://paper.9bon.org/ontologies/indoorgml/1.1#>
        $body
    """.trimIndent())

    private fun <T> select(model: Model, query: ParameterizedSparqlString, timeoutMs: Long = 3000, map: (org.apache.jena.query.QuerySolution) -> T): List<T> =
        QueryExecution.model(model).query(query.asQuery()).timeout(timeoutMs, TimeUnit.MILLISECONDS).build().use { execution ->
            val rows = execution.execSelect()
            buildList { while (rows.hasNext()) add(map(rows.next())) }
        }

    private fun coordinateList(point: Coordinate, dimensions: Int) = if (dimensions == 3) listOf(point.x, point.y, point.z) else listOf(point.x, point.y)
    private fun check(condition: Boolean, message: String) { if (!condition) bad(message) }
    private fun bad(message: String): Nothing = throw ResponseStatusException(HttpStatus.BAD_REQUEST, message)

    companion object {
        private const val CANDIDATE_LIMIT = 1000
        private const val BLDG = "https://dataset-dl.liris.cnrs.fr/rdf-owl-urban-data-ontologies/Ontologies/CityGML/2.0/building#"
    }
}
