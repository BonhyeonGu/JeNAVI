package jenavi.v1

import jenavi.Ontology
import jenavi.city.CityService
import org.apache.jena.rdf.model.Model
import org.apache.jena.rdf.model.RDFNode
import org.apache.jena.rdf.model.Resource
import org.apache.jena.vocabulary.RDF
import org.apache.jena.vocabulary.RDFS
import org.springframework.http.HttpStatus
import org.springframework.stereotype.Service
import org.springframework.web.server.ResponseStatusException
import java.util.Locale

@Service
class EntityService(
    private val ontology: Ontology,
    private val cities: CityService
) {
    fun search(
        q: String? = null, type: String? = null, id: String? = null,
        building: String? = null, floor: String? = null, space: String? = null,
        limit: Int = 50, offset: Int = 0
    ): EntityPage {
        if (type != null && type !in TYPES) bad("type must be building, space, device, sensor, actuator or metric")
        if (limit !in 1..100 || offset !in 0..100000) bad("limit must be 1..100 and offset 0..100000")
        if (listOf(q, id, building, floor, space).any { it != null && (it.isBlank() || it.length > 2048) }) {
            bad("Search values must be nonblank and at most 2048 characters")
        }

        val buildings = cities.details()
        val catalog = buildings.associateBy { it.id }
        val spaces = buildings.flatMap { data ->
            val summary = catalog.getValue(data.id)
            val buildingRef = EntityReference(summary.id, summary.name)
            data.spaces.filter { it.cityRoomName != null || it.kind == "CellSpace" }
                .groupBy { it.cityUri ?: it.uri }
                .map { (uri, cells) ->
                    val first = cells.first()
                    val level = data.levels.firstOrNull { it.id == first.levelId }
                    EntitySpace(uri, first.cityRoomName ?: first.name, buildingRef,
                        level?.let { EntityReference(it.id, it.label) }, cells.map { it.uri }.sorted())
                }
        }.associateBy { it.id }
        val items = mutableListOf<EntityItem>()
        buildings.forEach { data ->
            val summary = catalog.getValue(data.id)
            items += EntityItem(data.cityModelUri ?: data.indoorUri, summary.name, listOf("building"),
                building = EntityReference(data.id, summary.name),
                sources = listOfNotNull(data.cityModelUri, data.indoorUri), aliases = listOf(data.id))
        }
        spaces.values.forEach { space ->
            items += EntityItem(space.id, space.name, listOf("space"), building = space.building,
                floor = space.floor, sources = (listOf(space.id) + space.indoorIds).distinct(),
                aliases = space.indoorIds)
        }
        ontology.readTx { ontologyModel ->
            val model = ontologyModel.baseModel
            val streams = typed(model, "Datastream").groupBy { resources(it, STA + "thing").firstOrNull()?.uri }
            val capabilities = typed(model, "TaskingCapability").groupBy { resources(it, STA + "thing").firstOrNull()?.uri }
            val devices = typed(model, "Thing").map { thing ->
                val installed = resources(thing, CITYLINK + "locatedInCityObject")
                    .map { resolveSpace(it, spaces) }.distinctBy { it.id }.sortedBy { it.id }
                val deviceStreams = streams[thing.uri].orEmpty().map { stream ->
                    val targets = resources(stream, STA + "proximateFeatureOfInterest")
                        .flatMap { feature -> resources(feature, CITYLINK + "representsCityObject") }
                        .map { resolveSpace(it, spaces) }.distinctBy { it.id }
                    EntityStream(stream.uri, label(stream), resources(stream, STA + "observedProperty").map(::reference), targets)
                }.sortedBy { it.id }
                val deviceCapabilities = capabilities[thing.uri].orEmpty().map { capability ->
                    EntityCapability(capability.uri, label(capability),
                        resources(capability, STA + "actuator").firstOrNull()?.let(::reference),
                        literal(capability, STA + "taskingParameters"),
                        resources(capability, STA + "actuatableProperty").map(::reference))
                }.sortedBy { it.id }
                val targets = deviceStreams.flatMap { it.observedTargets }.distinctBy { it.id }
                val kinds = buildList {
                    add("device")
                    if (deviceStreams.isNotEmpty()) add("sensor")
                    if (deviceCapabilities.isNotEmpty()) add("actuator")
                }
                EntityItem(thing.uri, label(thing), kinds, literal(thing, STA + "description"),
                    installedSpaces = installed, observedTargets = targets, streams = deviceStreams,
                    capabilities = deviceCapabilities,
                    sources = (listOf(thing.uri) + deviceStreams.map { it.id } + deviceCapabilities.map { it.id }).distinct(),
                    missing = buildList {
                        if (installed.isEmpty()) add("installation_space")
                        if (deviceStreams.any { it.observedTargets.isEmpty() }) add("observed_target_space")
                    })
            }
            items += devices
            typed(model, "ObservedProperty").forEach { metric ->
                val measuring = devices.filter { device -> device.streams.any { stream -> stream.metrics.any { it.id == metric.uri } } }
                val metricStreams = measuring.flatMap { it.streams }.filter { stream ->
                    stream.metrics.any { it.id == metric.uri }
                }.distinctBy { it.id }
                items += EntityItem(metric.uri, label(metric), listOf("metric"), literal(metric, STA + "description"),
                    installedSpaces = measuring.flatMap { it.installedSpaces }.distinctBy { it.id },
                    observedTargets = metricStreams.flatMap { it.observedTargets }.distinctBy { it.id },
                    streams = metricStreams,
                    sources = listOf(metric.uri))
            }
        }

        val buildingIds = catalog.values.filter { summary ->
            building == null || listOfNotNull(summary.id, summary.name, summary.cityModelUri, summary.indoorUri)
                .any { it.equals(building, ignoreCase = true) }
        }.map { it.id }.toSet()
        val filtered = items.asSequence()
            .filter { type == null || type in it.kinds }
            .filter { id == null || it.id == id || id in it.aliases }
            .filter { item -> space == null || item.id == space || item.installedSpaces.any { it.id == space } }
            .filter { item -> q == null || (listOf(item.name, item.id) + item.aliases).any { normalize(it).contains(normalize(q)) } }
            .filter { item ->
                if (building == null && floor == null) true
                else {
                    val contexts = listOf(EntitySpace(item.id, item.name, item.building, item.floor)) +
                        item.installedSpaces + item.observedTargets
                    contexts.any { context ->
                        (building == null || context.building?.id in buildingIds) &&
                            (floor == null || listOfNotNull(context.floor?.id, context.floor?.name).any { it.equals(floor, true) })
                    }
                }
            }
            .sortedWith(compareBy<EntityItem> { it.name }.thenBy { it.id }).toList()
        return EntityPage(filtered.drop(offset).take(limit), filtered.size, limit, offset, offset.toLong() + limit < filtered.size)
    }

    private fun resolveSpace(resource: Resource, spaces: Map<String, EntitySpace>): EntitySpace =
        spaces[resource.uri] ?: EntitySpace(resource.uri, label(resource), null, null)

    private fun typed(model: Model, type: String): List<Resource> {
        val iterator = model.listResourcesWithProperty(RDF.type, model.createResource(STA + type))
        return try { iterator.toList().filter { it.isURIResource } } finally { iterator.close() }
    }

    private fun resources(resource: Resource, property: String): List<Resource> {
        val iterator = resource.listProperties(resource.model.createProperty(property))
        return try { iterator.toList().map { it.`object` }.filter(RDFNode::isURIResource).map(RDFNode::asResource) }
        finally { iterator.close() }
    }

    private fun literal(resource: Resource, property: String): String? =
        resource.getProperty(resource.model.createProperty(property))?.`object`?.takeIf { it.isLiteral }?.asLiteral()?.string

    private fun label(resource: Resource) = literal(resource, STA + "name")
        ?: literal(resource, RDFS.label.uri) ?: resource.uri

    private fun reference(resource: Resource) = EntityReference(resource.uri, label(resource))
    private fun normalize(text: String) = text.lowercase(Locale.ROOT).replace(Regex("\\s+"), "")
    private fun bad(message: String): Nothing = throw ResponseStatusException(HttpStatus.BAD_REQUEST, message)

    private companion object {
        const val STA = "https://paper.9bon.org/ontologies/sensorthings/2.0#"
        const val CITYLINK = "https://paper.9bon.org/ontologies/citylink/1.0#"
        val TYPES = setOf("building", "space", "device", "sensor", "actuator", "metric")
    }
}
