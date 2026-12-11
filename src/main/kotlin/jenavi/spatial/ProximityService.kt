package jenavi.spatial

import com.fasterxml.jackson.databind.ObjectMapper
import jenavi.Ontology
import jenavi.city.CityService
import jenavi.sta.StaObservationRdf
import jenavi.v1.EmptyMatchException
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
    val targetType: String, val building: String? = null, val dimensions: Int? = null, val limit: Int = 5,
)
data class ProximityOrigin(val id: String?, val coordinates: List<Double>, val sourceIds: List<String>)
data class NearbyEntity(val id: String, val name: String, val distanceMeters: Double, val geometrySourceIds: List<String>, val representativeCoordinates: List<Double>?)
data class ProximityResponse(
    val status: String, val targetType: String, val building: String?, val dimensions: Int,
    val origin: ProximityOrigin, val items: List<NearbyEntity>, val candidateCount: Int, val excludedCount: Int,
    val truncated: Boolean, val warnings: List<String>, val candidateLimit: Int = 1000,
    val crs: String = "EPSG:5186", val distanceUnit: String = "m",
    val method: String = "origin coordinate or geometry envelope midpoint to nearest target geometry; straight-line distance",
)

/** Reads graph geometry, never dereferences RDF identifiers or infers device heights. */
@Service
class ProximityService(private val ontology: Ontology, private val city: CityService, private val mapper: ObjectMapper) {
    fun nearby(request: ProximityRequest): ProximityResponse {
        val type = request.targetType.lowercase()
        check(type in setOf("window", "door", "room", "sensor", "building"), "Unsupported targetType")
        check((request.originId != null) xor (request.coordinates != null), "Supply exactly one of originId or coordinates")
        check(request.limit in 1..50, "limit must be between 1 and 50")
        check(request.originId == null || request.crs == null, "crs applies only to coordinate origins")
        val dimensions = request.dimensions ?: request.coordinates?.size ?: 2
        check(dimensions == 2 || dimensions == 3, "dimensions must be 2 or 3")
        request.originId?.let { check(runCatching { URI(it).isAbsolute }.getOrDefault(false), "originId must be an absolute RDF IRI") }
        val inputPoint = request.coordinates?.let {
            check(it.size in 2..3 && it.all(Double::isFinite), "coordinates must contain two or three finite numbers")
            check(dimensions <= it.size, "3D distance requires an explicit height")
            check(!request.crs.isNullOrBlank(), "crs is required for coordinates")
            SpatialGeometry.point(it, request.crs!!) ?: bad("Unsupported CRS or invalid coordinates")
        }
        val stem = request.building?.let {
            city.resolveBuildingReference(it).cityModelUri?.substringBefore('#')?.plus("#")
        }
        return ontology.readTx { ontologyModel ->
            val model = ontologyModel.baseModel
            if (request.originId != null && !model.containsResource(model.getResource(request.originId))) {
                throw UnresolvedReferencesException(listOf(UnresolvedReference("originId", request.originId, emptyList())))
            }
            val originShapes = request.originId?.let { shapes(model, it) }.orEmpty()
            val unavailableOrigin = "Origin has no usable geometry for the requested dimensions"
            val originPoint = inputPoint ?: originShapes.takeIf { it.isNotEmpty() }?.let {
                SpatialGeometry.center(GeometryFactory().buildGeometry(it.map(Shape::geometry)), dimensions)
            } ?: throw EmptyMatchException(ProximityResponse("no_results", type, request.building, dimensions,
                ProximityOrigin(request.originId, emptyList(), originShapes.map(Shape::source).distinct().take(5)),
                emptyList(), 0, 0, false, listOf(unavailableOrigin)), unavailableOrigin)
            val candidates = if (request.building != null && stem == null) emptyList() else candidates(model, type, stem)
            var truncated = candidates.size > CANDIDATE_LIMIT
            var excluded = 0
            var examined = 0
            val collected = mutableListOf<NearbyEntity>()
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            val originEntities = originShapes.map { it.entity }.toSet() + listOfNotNull(request.originId)
            for (id in candidates.take(CANDIDATE_LIMIT).filter { it !in originEntities }) {
                val remainingMs = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime())
                if (remainingMs <= 0) { truncated = true; break }
                val geometries = try { shapes(model, id, remainingMs) }
                    catch (_: QueryCancelledException) { truncated = true; break }
                examined++
                val usable = geometries.mapNotNull { shape -> SpatialGeometry.distance(originPoint, shape.geometry, dimensions)?.let { shape to it } }
                if (usable.isEmpty() || usable.size != geometries.size) { excluded++; continue }
                val nearest = usable.minBy { it.second }
                collected += NearbyEntity(id, name(model, id), nearest.second, listOf(nearest.first.source),
                    SpatialGeometry.center(GeometryFactory().buildGeometry(usable.map { it.first.geometry }), dimensions)?.let { coordinateList(it, dimensions) })
            }
            val items = collected.sortedWith(compareBy<NearbyEntity> { it.distanceMeters }.thenBy { it.id }).take(request.limit)
            val warnings = mutableListOf("Distances are geometric, not walkable routes. Stored geometry/location does not establish current device position.")
            if (request.originId != null) warnings += "Entity origin uses its geometry envelope midpoint; this need not lie inside the entity. Target representativeCoordinates likewise denote envelope midpoints, not closest points."
            if (stem != null) warnings += "Building scope is its associated CityGML dataset; sensors are scoped by CityLink installation links."
            if (dimensions == 3) warnings += "3D uses stored Z values without vertical datum conversion; missing Z is excluded."
            if (excluded > 0) warnings += "$excluded candidates lacked geometry compatible with the requested CRS/dimensions."
            if (originShapes.size > 5) warnings += "Origin provenance lists at most five geometry sources."
            if (truncated) warnings += "Candidate count or five-second processing budget exceeded; only $examined candidates examined. Results do not establish the globally nearest object. Narrow building scope."
            if (items.isEmpty()) warnings += "No usable target geometry was found in the examined candidates."
            ProximityResponse(if (truncated) "partial" else if (items.isEmpty()) "no_results" else "ok", type, request.building, dimensions,
                ProximityOrigin(request.originId, coordinateList(originPoint, dimensions), originShapes.map(Shape::source).distinct().take(5)),
                items, minOf(candidates.size, CANDIDATE_LIMIT), excluded, truncated, warnings)
        }
    }

    private fun candidates(model: Model, type: String, stem: String?): List<String> {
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
    private fun shapes(model: Model, id: String, timeoutMs: Long = 3000): List<Shape> {
        // IndoorGML externalReference/uri may be a literal; STR/IRI normalizes both encodings.
        val query = query("""
            SELECT DISTINCT ?entity ?source ?wkt ?json WHERE {
              { { BIND(?origin AS ?entity) }
                UNION { ?origin (ig:duality)?/ig:externalReference/ig:uri ?linked . BIND(IRI(STR(?linked)) AS ?entity) } }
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

    private fun name(model: Model, id: String): String {
        val resource = model.getResource(id)
        for (predicate in listOf(StaObservationRdf.NS + "name", "http://www.w3.org/2004/02/skos/core#altLabel", "http://www.w3.org/2000/01/rdf-schema#label")) {
            resource.getProperty(model.createProperty(predicate))?.`object`?.takeIf { it.isLiteral }?.asLiteral()?.string?.let { return it }
        }
        return resource.localName ?: id
    }

    private fun query(body: String) = ParameterizedSparqlString("""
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
