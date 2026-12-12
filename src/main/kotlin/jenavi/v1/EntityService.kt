package jenavi.v1

import jenavi.Ontology
import jenavi.city.BuildingDetail
import jenavi.city.CityOpenings
import jenavi.city.CityService
import jenavi.sta.StaObservationRdf
import org.apache.jena.rdf.model.Model
import org.apache.jena.rdf.model.RDFNode
import org.apache.jena.rdf.model.Resource
import org.apache.jena.vocabulary.RDF
import org.apache.jena.vocabulary.RDFS
import org.springframework.http.HttpStatus
import org.springframework.stereotype.Service
import org.springframework.web.server.ResponseStatusException

@Service
class EntityService(
    private val ontology: Ontology,
    private val cities: CityService
) {
    internal val referenceCities: CityService get() = cities

    fun search(
        q: String? = null, type: String? = null, id: String? = null,
        building: String? = null, floor: String? = null, space: String? = null,
        limit: Int = 50, offset: Int = 0
    ): EntityPage {
        if (type != null && type !in TYPES) bad("type must be building, space, device, sensor, actuator, metric, door or window")
        if (limit !in 1..100 || offset !in 0..100000) bad("limit must be 1..100 and offset 0..100000")
        if (listOf(q, id, building, floor, space).any { it != null && (it.isBlank() || it.length > 2048) }) {
            bad("Search values must be nonblank and at most 2048 characters")
        }

        val selectedBuildingId = building?.let { cities.resolveBuildingReference(it).id }
        val buildings = cities.details()
        val items = catalogItems(buildings)

        val query = q?.let(::normalizeSearchText)
        val filtered = items.asSequence()
            .filter { type == null || type in it.kinds }
            .filter { id == null || it.id == id || id in it.aliases }
            .filter { item -> space == null || item.id == space || item.installedSpaces.any { it.id == space } ||
                item.relatedSpaces.any { it.id == space || space in it.indoorIds } }
            .filter { item ->
                if (selectedBuildingId != null && item.kinds.any { it == "door" || it == "window" } &&
                    item.building?.id != selectedBuildingId) return@filter false
                if (building == null && floor == null) true
                else {
                    val contexts = listOf(EntitySpace(item.id, item.name, item.building, item.floor)) +
                        item.installedSpaces + item.observedTargets + item.relatedSpaces
                    contexts.any { context ->
                        (selectedBuildingId == null || context.building?.id == selectedBuildingId) &&
                            (floor == null || listOfNotNull(context.floor?.id, context.floor?.name).any { it.equals(floor, true) })
                    }
                }
            }
            .mapNotNull { item ->
                val rank = if (query == null) 0 else matchRank(item, query) ?: return@mapNotNull null
                item to rank
            }
            .sortedWith(compareBy<Pair<EntityItem, Int>> { it.second }.thenBy { it.first.name }.thenBy { it.first.id })
            .map { it.first }.toList()
        val hints = if (query != null && filtered.isEmpty()) emptyMatchHints(items, type, query) else null
        val coverage = if (filtered.isEmpty() && space != null && (type == "door" || type == "window")) {
            buildingIdForSpace(buildings, space)?.let { buildingId ->
                val openings = items.filter { type in it.kinds && it.building?.id == buildingId }
                OpeningCoverage(openings.count { it.relatedSpaces.isNotEmpty() }, openings.size)
            }
        } else null
        return EntityPage(filtered.drop(offset).take(limit), filtered.size, limit, offset,
            offset.toLong() + limit < filtered.size, hints, coverage)
    }

    private fun buildingIdForSpace(buildings: List<BuildingDetail>, space: String): String? =
        buildings.firstOrNull { building -> building.spaces.any { it.cityUri == space || it.uri == space } }?.id
            ?: buildings.firstOrNull { CityOpenings.belongsTo(space, it.cityModelUri) }?.id

    internal fun catalogItems(buildings: List<BuildingDetail>): List<EntityItem> {
        val spaces = catalogSpaces(buildings)
        val items = mutableListOf<EntityItem>()
        buildings.forEach { data ->
            items += EntityItem(data.cityModelUri ?: data.indoorUri, data.name, listOf("building"),
                building = EntityReference(data.id, data.name),
                sources = listOfNotNull(data.cityModelUri, data.indoorUri), aliases = listOf(data.id))
        }
        spaces.values.forEach { space ->
            items += EntityItem(space.id, space.name, listOf("space"), building = space.building,
                floor = space.floor, sources = (listOf(space.id) + space.indoorIds).distinct(),
                aliases = space.indoorIds)
        }
        ontology.readTx { ontologyModel ->
            val model = ontologyModel.baseModel
            items += openingEntities(model, spaces, buildings)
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
        return items
    }

    private fun matchRank(item: EntityItem, query: String): Int? =
        (listOf(item.name, item.id) + item.aliases).mapNotNull { value ->
            val text = normalizeSearchText(value)
            when {
                text == query -> 0
                text.startsWith(query) -> 1
                query in text -> 2
                else -> null
            }
        }.minOrNull()

    private fun emptyMatchHints(items: List<EntityItem>, type: String?, query: String): EntitySearchHints {
        fun rankedFamilies(names: Sequence<String>) = names
            .map { name -> name to normalizeSearchText(name) }
            .groupBy { (_, normalized) ->
                normalized.trimEnd(Char::isDigit).ifEmpty { normalized }
            }
            .toSortedMap().values
            .map { family ->
                // Unrelated short names should not outrank longer families just because of their length.
                val distance = family.minOf { (_, name) ->
                    editDistance(query, name).toDouble() / maxOf(query.length, name.length, 1)
                }
                family.map { it.first }.sorted() to distance
            }
            .sortedWith(compareBy<Pair<List<String>, Double>> { it.second }.thenBy { it.first.size == 1 })
        val families = if (type == null) {
            val devices = items.asSequence()
                .filter { "device" in it.kinds || "sensor" in it.kinds || "actuator" in it.kinds }
                .map { it.name }.toSet()
            val others = items.asSequence().map { it.name }.filterNot { it in devices }.distinct()
            rankedFamilies(devices.asSequence()) + rankedFamilies(others)
        } else {
            rankedFamilies(items.asSequence().filter { type in it.kinds }.map { it.name }.distinct())
        }
        val available = buildList {
            for ((family, _) in families) {
                val remaining = 50 - size
                if (remaining == 0) break
                // Keep numbered families together if they fit in the response.
                if (family.size <= remaining) addAll(family)
                else if (isEmpty()) addAll(family.take(50))
            }
        }
        val metrics = items.asSequence().filter { "metric" in it.kinds }.map { it.name }.distinct().sorted().toList()
        return EntitySearchHints(available, metrics,
            "Room names are Korean; building, device and metric names are English.")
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

    private fun label(resource: Resource) = sensorThingsEntityName(resource)

    private fun reference(resource: Resource) = EntityReference(resource.uri, label(resource))
    private fun bad(message: String): Nothing = throw ResponseStatusException(HttpStatus.BAD_REQUEST, message)

    private companion object {
        const val STA = StaObservationRdf.NS
        const val CITYLINK = "https://paper.9bon.org/ontologies/citylink/1.0#"
        val TYPES = setOf("building", "space", "device", "sensor", "actuator", "metric", "door", "window")
    }
}

internal fun catalogSpaces(buildings: List<BuildingDetail>): Map<String, EntitySpace> =
    buildings.flatMap { building ->
        val buildingRef = EntityReference(building.id, building.name)
        building.spaces.filter { it.cityRoomName != null || it.kind == "CellSpace" }
            .groupBy { it.cityUri ?: it.uri }
            .map { (uri, cells) ->
                val first = cells.first()
                val level = building.levels.firstOrNull { it.id == first.levelId }
                EntitySpace(uri, first.cityRoomName ?: first.name, buildingRef,
                    level?.let { EntityReference(it.id, it.label) }, cells.map { it.uri }.sorted())
            }
    }.associateBy { it.id }

internal fun sensorThingsEntityName(resource: Resource): String =
    listOf(StaObservationRdf.NS + "name", RDFS.label.uri).firstNotNullOfOrNull { predicate ->
        resource.getProperty(resource.model.getProperty(predicate))?.`object`?.takeIf { it.isLiteral }?.asLiteral()?.string
    } ?: resource.uri
