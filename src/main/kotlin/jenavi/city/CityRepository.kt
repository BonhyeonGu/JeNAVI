package jenavi.city

import jenavi.Ontology
import org.apache.jena.rdf.model.Model
import org.apache.jena.rdf.model.Resource
import org.apache.jena.rdf.model.Statement
import org.apache.jena.rdf.model.StmtIterator
import org.apache.jena.vocabulary.RDF
import org.springframework.stereotype.Repository

internal data class BuildingData(
    val id: String, val sourceName: String, val indoorUri: String, val cityModelUri: String?,
    val spaces: List<CitySpace>, val transitions: List<CityTransition>,
    val levels: List<CityLevel>, val previewFaces: List<List<List<Double>>>
)

internal data class BuildingReference(
    val id: String, val name: String, val cityModelUri: String?, val indoorUri: String
)

internal fun displayName(sourceName: String) = sourceName.replace('_', ' ').trim()

/** All Jena access stays inside the ontology read transaction; only detached values leave it. */
@Repository
class CityRepository(private val ontology: Ontology) {
    internal fun buildingReferences(): List<BuildingReference> = ontology.readTx { ontologyModel ->
        val model = ontologyModel.baseModel
        val cityModels = cityModels(model)
        typed(model, IGML + "IndoorFeatures").map { building ->
            val id = datasetId(building)
            BuildingReference(id, displayName(literal(building, "name") ?: id), cityModels[id]?.uri, building.uri)
        }.sortedBy { it.id }
    }

    internal fun readResource(uri: String): CityResourceDetail = ontology.readTx { ontologyModel ->
        val model = ontologyModel.baseModel
        val resource = model.getResource(uri)
        val (outgoing, outgoingTruncated) = boundedRows(model.listStatements(resource, null, null as org.apache.jena.rdf.model.RDFNode?), false)
        val (incoming, incomingTruncated) = boundedRows(model.listStatements(null, null, resource), true)
        CityResourceDetail(uri, outgoing, incoming, outgoingTruncated, incomingTruncated, RESOURCE_LIMIT)
    }

    private fun boundedRows(iterator: StmtIterator, incoming: Boolean): Pair<List<CityResourceRow>, Boolean> {
        val rows = mutableListOf<CityResourceRow>()
        return try {
            while (rows.size < RESOURCE_LIMIT && iterator.hasNext()) rows += resourceRow(iterator.nextStatement(), incoming)
            // Consume only one lookahead statement, never materialize a resource's full neighborhood.
            val truncated = iterator.hasNext()
            if (truncated) iterator.nextStatement()
            rows.sortedWith(compareBy<CityResourceRow> { it.property }.thenBy { it.value }) to truncated
        } finally { iterator.close() }
    }

    private fun resourceRow(statement: Statement, incoming: Boolean): CityResourceRow {
        val node = if (incoming) statement.subject else statement.`object`
        if (node.isLiteral) {
            val literal = node.asLiteral()
            val value = literal.lexicalForm
            return CityResourceRow(statement.predicate.uri, value.take(2000), null, literal.datatypeURI, value.length > 2000)
        }
        val resource = node.asResource()
        return CityResourceRow(statement.predicate.uri,
            if (resource.isURIResource) resource.uri else "_:${resource.id.labelString}",
            resource.uri, null, false)
    }

    internal fun readBuildings(id: String? = null, includeRoomNames: Boolean = id != null): List<BuildingData> = ontology.readTx { ontologyModel ->
        // The imported statements are sufficient; inference over the city geometry is unnecessary.
        val model = ontologyModel.baseModel
        val indoor = typed(model, IGML + "IndoorFeatures").filter { id == null || datasetId(it) == id }
        if (indoor.isEmpty()) return@readTx emptyList()
        val cityModels = cityModels(model)
        indoor.map { building ->
            val faceGroups = mutableListOf<List<List<List<Double>>>>()
            val spaces = resources(building, "primalSpaceFeatures")
                .flatMap { resources(it, "cellSpaceMember") }.distinctBy { it.uri }
                .map { space ->
                    val shape = CityGeometry.parse(literal(space, "cellSpaceGeometry"))
                    faceGroups += shape.faces
                    val state = resources(space, "duality").firstOrNull()
                    val elevation = shape.elevation ?: CityGeometry.parse(state?.let { literal(it, "geometry") }).elevation
                    val kind = resourceTypes(space).filter { it.startsWith(IGML) }
                        .map { it.removePrefix(IGML) }.sortedBy { if (it == "CellSpace") 1 else 0 }.firstOrNull() ?: "CellSpace"
                    val external = resources(space, "externalReference").asSequence()
                        .mapNotNull { text(it, "uri") }.firstOrNull()
                    val name = literal(space, "name") ?: space.localName
                    val roomName = if (!includeRoomNames) null else external?.let {
                        cityRoomName(model.getResource(it), name)
                    }
                    CitySpace(space.uri, name, kind, null, elevation, shape.polygon, external, state?.uri,
                        if (id == null) emptyList() else shape.faces, roomName)
                }.sortedBy { it.uri }
            val stateToSpace = spaces.mapNotNull { space -> space.stateUri?.let { it to space.uri } }.toMap()
            val layers = resources(building, "multiLayeredGraph")
                .flatMap { resources(it, "spaceLayers") }.flatMap { resources(it, "spaceLayerMember") }
            val states = layers.flatMap { resources(it, "nodes") }.flatMap { resources(it, "stateMember") }
            val stateUris = states.map { it.uri }.toSet() + stateToSpace.keys
            val graphTransitions = layers.flatMap { resources(it, "edges") }.flatMap { resources(it, "transitionMember") }
            val transitions = (graphTransitions + stateUris.flatMap { resources(model.getResource(it), "connects") })
                .distinctBy { it.uri }.mapNotNull { transition ->
                    val endpoints = resources(transition, "connects").distinctBy { it.uri }
                    if (endpoints.size != 2 || endpoints.any { it.uri !in stateUris }) return@mapNotNull null
                    val (a, b) = endpoints.sortedBy { stateToSpace[it.uri] ?: it.uri }
                    val source = stateToSpace[a.uri]
                    val target = stateToSpace[b.uri]
                    val name = literal(transition, "name")
                    val kind = if (name == "entrance") {
                        literal(transition, "description")?.removePrefix("entrance via ")?.substringBefore(':')
                            ?.takeIf { it == "door" || it == "window" } ?: name
                    } else name
                    CityTransition(transition.uri, source ?: a.uri, target ?: b.uri,
                        literal(transition, "weight")?.toDoubleOrNull()?.takeIf(Double::isFinite),
                        if (source == null) literal(a, "name") ?: a.localName else null,
                        if (target == null) literal(b, "name") ?: b.localName else null, kind,
                        CityGeometry.transitionLine(literal(transition, "geometry")))
                }.sortedBy { it.uri }
            val parts = CityBuildingParts.read(cityModels[datasetId(building)], spaces)
            BuildingData(datasetId(building), literal(building, "name") ?: datasetId(building),
                building.uri, cityModels[datasetId(building)]?.uri, parts.spaces, transitions, parts.levels,
                sampleFaces(faceGroups))
        }.sortedBy { it.id }
    }

    /** Round-robin keeps each source space represented before adding more faces. */
    private fun sampleFaces(groups: List<List<List<List<Double>>>>): List<List<List<Double>>> {
        val iterators = groups.map { it.iterator() }
        val result = mutableListOf<List<List<Double>>>()
        while (result.size < 1200 && iterators.any { it.hasNext() }) {
            for (iterator in iterators) {
                if (result.size < 1200 && iterator.hasNext()) result += iterator.next()
            }
        }
        return result
    }

    private fun datasetId(resource: Resource) = resource.uri.substringBeforeLast('/').substringAfterLast('/')

    private fun cityModels(model: Model) = typed(model, CITY_CORE + "CityModel").associateBy {
        it.uri.substringBefore('#').substringAfterLast('/').removeSuffix("_pre")
    }

    private fun typed(model: Model, type: String): List<Resource> {
        val iterator = model.listResourcesWithProperty(RDF.type, model.getResource(type))
        return try { iterator.toList().filter { it.isURIResource } } finally { iterator.close() }
    }

    private fun resources(subject: Resource, predicate: String): List<Resource> {
        val iterator = subject.listProperties(subject.model.createProperty(IGML + predicate))
        return try { iterator.toList().mapNotNull { it.`object`.takeIf { node -> node.isURIResource }?.asResource() } }
        finally { iterator.close() }
    }

    private fun resourceTypes(subject: Resource): List<String> {
        val iterator = subject.listProperties(RDF.type)
        return try { iterator.toList().mapNotNull { it.`object`.takeIf { node -> node.isURIResource }?.asResource()?.uri } }
        finally { iterator.close() }
    }

    private fun literal(subject: Resource, predicate: String): String? =
        subject.getProperty(subject.model.createProperty(IGML + predicate))?.`object`
            ?.takeIf { it.isLiteral }?.asLiteral()?.lexicalForm

    private fun cityRoomName(room: Resource, indoorName: String): String? {
        val model = room.model
        if (!room.hasProperty(RDF.type, model.getResource(CityBuildingParts.BLDG + "Room"))) return null
        val label = model.createProperty("http://www.w3.org/2004/02/skos/core#altLabel")
        val value = model.createProperty(CITY_GENERICS + "StringAttribute.value")
        val attributes = room.listProperties(model.createProperty(CITY_CORE + "AbstractCityObject.abstractGenericAttribute"))
        var longName: String? = null
        try {
            while (attributes.hasNext()) {
                val node = attributes.nextStatement().`object`
                if (!node.isResource) continue
                val attribute = node.asResource()
                val name = attribute.getProperty(value)?.`object`?.takeIf { it.isLiteral }
                    ?.asLiteral()?.lexicalForm?.takeIf { it.isNotBlank() } ?: continue
                when (attribute.getProperty(label)?.`object`?.takeIf { it.isLiteral }?.asLiteral()?.lexicalForm) {
                    "Identity_Data.Name" -> return name
                    "ifc_longname" -> longName = name
                }
            }
        } finally { attributes.close() }
        return longName ?: indoorName
    }

    private fun text(subject: Resource, predicate: String): String? =
        subject.getProperty(subject.model.createProperty(IGML + predicate))?.`object`?.let {
            when { it.isURIResource -> it.asResource().uri; it.isLiteral -> it.asLiteral().lexicalForm; else -> null }
        }

    companion object {
        private const val RESOURCE_LIMIT = 100
        internal const val IGML = "https://paper.9bon.org/ontologies/indoorgml/1.1#"
        internal const val CITY_CORE = "https://dataset-dl.liris.cnrs.fr/rdf-owl-urban-data-ontologies/Ontologies/CityGML/2.0/core#"
        internal const val CITY_GENERICS = "https://dataset-dl.liris.cnrs.fr/rdf-owl-urban-data-ontologies/Ontologies/CityGML/2.0/generics#"
    }
}
