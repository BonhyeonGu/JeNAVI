package jenavi.v1

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import jenavi.Ontology
import jenavi.city.CityService
import jenavi.sta.StaObservationRdf
import jenavi.sta.StaObservationService
import org.apache.jena.datatypes.xsd.XSDDatatype
import org.apache.jena.query.ParameterizedSparqlString
import org.apache.jena.query.QueryExecution
import org.apache.jena.rdf.model.Model
import org.apache.jena.rdf.model.Resource
import org.apache.jena.vocabulary.RDF
import org.apache.jena.vocabulary.RDFS
import org.springframework.http.HttpStatus
import org.springframework.stereotype.Service
import org.springframework.web.server.ResponseStatusException
import java.math.BigDecimal
import java.math.MathContext
import java.math.RoundingMode
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.concurrent.TimeUnit

@Service
class ObservationService(
    private val ontology: Ontology,
    private val observations: StaObservationService,
    private val city: CityService,
    private val mapper: ObjectMapper
) {
    internal var clock: Clock = Clock.systemUTC()
    private data class Field(
        val stream: String, val thing: String, val name: String, val metric: String,
        val key: String, val unit: String?, val installed: List<ObservationPlace>,
        val observed: List<ObservationPlace>, val scalar: Boolean
    )
    private data class Reading(val uri: String, val time: Instant, val result: JsonNode)
    private data class History(val rows: Map<String, List<Reading>>, val truncated: Boolean)
    private data class ObservationInterval(val from: Instant?, val to: Instant?, val pageFrom: Instant?)
    private val sta = StaObservationRdf.NS
    private val citylink = "https://paper.9bon.org/ontologies/citylink/1.0#"

    fun query(request: ObservationRequest): ObservationResponse {
        validate(request)
        val now = clock.instant()
        val historical = request.mode in setOf("series", "assessment", "aggregate")
        val (from, to, pageFrom) = interval(request, now, historical)
        val freshnessLimit = if (historical) request.maxAgeSeconds else request.lookbackSeconds ?: request.maxAgeSeconds
        val archived = historical && (request.pageFrom != null || from!! < now.minusSeconds(86400))
        val scopedSpaces = if (request.building != null || request.floor != null) {
            val buildings = request.building?.let { id ->
                listOf(city.resolveBuilding(id))
            } ?: city.details()
            buildings.flatMap { building ->
                val floorIds = building.levels.filter {
                    it.id.equals(request.floor, true) || it.label.equals(request.floor, true)
                }.map { it.id }.toSet()
                building.spaces.filter { request.floor == null || it.levelId in floorIds }
                    .flatMap { listOfNotNull(it.cityUri, it.uri) }
            }.toSet()
        } else null
        val fields = ontology.readTx { definitions(it.baseModel, request, scopedSpaces) }
        if (request.mode == "aggregate") return aggregate(request, fields, from!!, to!!, now)
        val streams = fields.map { it.stream }.distinct()
        if (streams.size > 100) bad("Narrow the scope to at most 100 Datastreams")
        if (request.mode == "ranking" && fields.map { it.metric }.distinct().size > 1) {
            bad("Ranking requires a single ObservedProperty. Select its metric URI from the matching definitions.")
        }
        val pageTo = if (historical && request.mode == "series" && streams.isNotEmpty()) {
            val seconds = observations.archiveSamplingInterval()?.takeIf { it > 0 }?.coerceAtMost(86400) ?: 60L
            val buckets = minOf(1000, 10000 / streams.size)
            val end = (Math.floorDiv(pageFrom!!.epochSecond, seconds) + buckets) * seconds
            minOf(to!!, Instant.ofEpochSecond(end).minusNanos(1))
        } else to.takeIf { historical }
        val history = if (historical && streams.isNotEmpty()) {
            history(streams, pageFrom!!, pageTo!!)
        }
            else History(emptyMap(), false)
        val latest = observations.latestObservations()
        val items = fields.map { field ->
            val rows = history.rows[field.stream].orEmpty()
            val cached = latest[field.stream]?.let { Reading(it.uri, it.time, it.result) }
            val graphLatest = rows.lastOrNull()
            val reading = if (historical) graphLatest else cached
            item(field, reading, rows, request, now, freshnessLimit)
        }
        val rankable = items.filter { it.value is Number && it.freshness == "fresh" && it.unit != null }
        if (request.mode == "ranking" && request.groupBy == null) validateRankingUnits(rankable)
        val ordered = if (request.mode == "ranking") {
            val sorted = rankable.sortedWith(compareBy<ObservationItem> { (it.value as Number).toDouble() }.thenBy { it.thing })
            if (request.order == "desc") sorted.reversed() else sorted
        } else items.sortedWith(compareBy<ObservationItem> { it.name }.thenBy { it.field })
        val limitations = mutableListOf(
            "Installation space and measured space are separate relationships. Missing measured-space links remain unknown.",
            "Freshness uses phenomenon time. Device receipt time is not tracked by this API."
        )
        if (freshnessLimit == null) limitations += "Freshness threshold is unspecified; age is reported and ranking excludes unassessed freshness."
        if (historical) limitations += "History uses one SPARQL query joining in-memory Datastream definitions and TDB2 observations. Backfill coverage is unverified; collection outages may leave gaps."
        if (historical) observations.archiveSamplingInterval()?.let { seconds ->
            limitations += "History retains the latest observation per Datastream in each ${seconds}s bucket. Statistics describe the retained samples."
        }
        val nextFrom = if (pageTo != null && pageTo < to!! && !history.truncated && items.none { it.samplesTruncated })
            pageTo.plusNanos(1).toString() else null
        if (nextFrom != null) limitations += "This response covers pageFrom through pageTo. Repeat the request with pageFrom set to nextFrom to read the next page."
        if (history.truncated) limitations += "An observation read or scan limit was reached; history and assessments are incomplete. Narrow the scope or time range."
        if (historical && request.expectedIntervalSeconds == null) limitations += "Expected interval is unspecified; continuity and missing-sample detection are unknown."
        if (request.mode == "assessment") limitations += "items[].assessment.exceedingSamples counts threshold matches in the requested interval. items[].value and time give the latest sample within that interval."
        if (request.mode == "assessment" && request.threshold == null) limitations += "No threshold supplied; risk cannot be assessed."
        val response = ObservationResponse(request.mode, now.toString(), from?.toString(), to?.toString(), freshnessLimit, request.expectedIntervalSeconds,
            observations.collectionStatus().status, items.size, minOf(ordered.size, request.limit),
            ordered.size > request.limit || history.truncated, items.count { it.freshness == "missing" },
            items.count { it.freshness == "stale" }, if (request.mode == "ranking") items.size - rankable.size else 0,
            limitations, ordered.take(request.limit).map { row ->
                if ((history.truncated || archived) && row.assessment != null) row.copy(assessment = row.assessment.copy(
                    status = "unknown", explanation = if (history.truncated) "Observation read or scan limit reached; narrow the requested range."
                    else "Archive backfill coverage is unverified; comparison counts describe only available samples."
                )) else row
            }, historyCoverage = if (!historical) null else if (history.truncated) "truncated" else "unverified",
            pageFrom = pageFrom?.toString(), pageTo = pageTo?.toString(), nextFrom = nextFrom)
        if (request.groupBy == null) return response
        val groups = rankSpaces(rankable, request.order)
        return response.copy(items = emptyList(), groupBy = "space", groups = groups.take(request.limit),
            unplaced = rankable.filter { it.observedSpaces.isEmpty() && it.installedSpaces.isEmpty() }.map { it.name }.distinct().sorted(),
            returnedFields = minOf(groups.size, request.limit), truncated = groups.size > request.limit,
            limitations = limitations.drop(1) + "Groups use observed space, falling back to installed space only when no observed space is stored. " +
                "Each linked space receives the matching sensor fields. Means are ranked before rounding to two decimal places; min and max retain their precision.")
    }

    private fun validateRankingUnits(items: List<ObservationItem>) {
        if (items.map { it.unit }.distinct().size > 1) {
            bad("Matching observations use incompatible units. Narrow the metric or device scope.")
        }
    }

    private fun rankSpaces(items: List<ObservationItem>, order: String): List<ObservationSpaceGroup> {
        val groups = items.flatMap { item ->
            item.observedSpaces.ifEmpty { item.installedSpaces }.map { space -> space to item }
        }.groupBy { it.first.id }.values.map { members ->
            val readings = members.map { it.second }
            validateRankingUnits(readings)
            val values = readings.map { (it.value as Number).toDouble() }
            val observed = readings.count { it.observedSpaces.isNotEmpty() }
            val mean = values.fold(BigDecimal.ZERO) { sum, value -> sum + BigDecimal.valueOf(value) }
                .divide(BigDecimal.valueOf(values.size.toLong()), MathContext.DECIMAL128).toDouble()
            ObservationSpaceGroup(members.first().first, mean, values.min(), values.max(), readings.distinctBy { it.thing }.size,
                ObservationSpaceBasis(observed, readings.size - observed), readings.map { it.name }.distinct().sorted(), readings.first().unit!!)
        }
        val comparator = if (order == "desc") compareByDescending<ObservationSpaceGroup> { it.mean }
            else compareBy { it.mean }
        return groups.sortedWith(comparator.thenBy { it.space.id }).map {
            it.copy(mean = BigDecimal.valueOf(it.mean).setScale(2, RoundingMode.HALF_UP).toDouble())
        }
    }

    internal fun validateArguments(request: ObservationRequest) {
        validate(request)
        interval(request, clock.instant(), request.mode in setOf("series", "assessment", "aggregate"))
    }

    private fun interval(request: ObservationRequest, now: Instant, historical: Boolean): ObservationInterval {
        val historyStart = if (historical) observations.historyStart() else null
        val from = when {
            request.lookbackSeconds != null -> {
                if (historyStart != null && request.lookbackSeconds > Duration.between(historyStart, now).seconds) {
                    bad("lookbackSeconds extends before the configured history start.")
                }
                now.minusSeconds(request.lookbackSeconds)
            }
            historical -> parseTime(request.from, "from") ?: now.minusSeconds(1800)
            else -> null
        }
        val to = if (historical || request.lookbackSeconds != null) parseTime(request.to, "to") ?: now else null
        if (historical && (from!! < historyStart!! || to!! > now || from >= to)) {
            bad("History requires historyStart <= from < to <= now.")
        }
        val pageFrom = if (historical) parseTime(request.pageFrom, "pageFrom") ?: from else null
        if (pageFrom != null && (pageFrom < from!! || pageFrom > to!!)) bad("pageFrom must be within from and to.")
        return ObservationInterval(from, to, pageFrom)
    }

    private fun validate(request: ObservationRequest) {
        if (request.groupBy != null && (request.groupBy != "space" || request.mode != "ranking")) {
            bad("groupBy must be space and applies only to ranking")
        }
        if (request.aggregation != null && request.mode != "aggregate") bad("aggregation requires aggregate mode")
        if (request.mode !in setOf("latest", "ranking", "series", "assessment", "aggregate")) bad("mode must be latest, ranking, series, assessment or aggregate")
        if (request.limit !in 1..100) bad("limit must be between 1 and 100")
        if (request.order !in setOf("asc", "desc")) bad("order must be asc or desc")
        if (listOfNotNull(request.metric, request.thing, request.space, request.building, request.floor).any { it.isBlank() || it.length > 2048 }) bad("Filters must contain 1 to 2048 characters")
        if (request.maxAgeSeconds != null && request.maxAgeSeconds !in 1..86400) bad("maxAgeSeconds must be between 1 and 86400")
        if (request.expectedIntervalSeconds != null && request.expectedIntervalSeconds !in 1..3600) bad("expectedIntervalSeconds must be between 1 and 3600")
        if (request.mode == "ranking" && request.metric == null) bad("ranking requires metric")
        if (request.mode == "ranking" && request.maxAgeSeconds == null && request.lookbackSeconds == null) {
            bad("ranking requires a freshness window: lookbackSeconds or maxAgeSeconds")
        }
        if (request.mode !in setOf("series", "assessment", "aggregate") && (request.from != null || request.to != null)) bad("from and to apply to series, assessment and aggregate")
        if (request.pageFrom != null && request.mode != "series") bad("pageFrom applies to series")
        request.lookbackSeconds?.let { seconds ->
            if (request.mode == "latest") bad("lookbackSeconds applies to ranking and historical modes")
            if (seconds < 1) bad("lookbackSeconds must be positive")
            if (request.mode == "ranking" && seconds > 86400) {
                bad("lookbackSeconds must be at most 86400 for ranking")
            }
            if (request.from != null || request.to != null || request.pageFrom != null) {
                bad("Use lookbackSeconds without from, to or pageFrom. To continue a series, use the resolved from, to and nextFrom without lookbackSeconds.")
            }
        }
        request.threshold?.let {
            if (request.mode != "assessment") bad("threshold applies to assessment")
            if (request.metric == null) bad("threshold requires metric")
            if (it.operator !in setOf("gt", "gte", "lt", "lte") || !it.value.isFinite() || it.unit.isBlank() || it.source.isBlank() || it.source.length > 1000) {
                bad("threshold requires a comparison operator, finite value, unit and source")
            }
        }
        request.aggregation?.groups?.forEach { group ->
            if ((group.space == null) == group.things.isEmpty() || group.things.size > 100 ||
                (group.things + listOfNotNull(group.space)).any { it.isBlank() || it.length > 2048 }) {
                bad("Each aggregation group requires either space or things")
            }
        }
    }

    private fun aggregate(request: ObservationRequest, fields: List<Field>, from: Instant, to: Instant, now: Instant): ObservationResponse {
        val options = request.aggregation ?: ObservationAggregationRequest()
        if (request.metric == null || options.bucketSeconds !in 1..86400 || options.groups.size > 100) bad("Aggregation requires a metric, bucketSeconds in 1..86400 and at most 100 groups")
        val groups = options.groups.ifEmpty { listOf(ObservationGroup(things = fields.map { it.thing }.distinct())) }
        val selections = groups.map { group ->
            fields.filter { field ->
                if (group.space != null) (field.installed + field.observed).any { it.id == group.space }
                else field.thing in group.things
            }
        }
        if (groups.zip(selections).any { (group, selected) ->
                selected.isEmpty() || group.things.any { thing -> selected.none { it.thing == thing } }
            }) {
            val results = groups.zip(selections).map { (group, selected) -> ObservationGroupResult(group, selected.size, null, null) }
            val response = ObservationResponse("aggregate", now.toString(), from.toString(), to.toString(), request.maxAgeSeconds,
                request.expectedIntervalSeconds, observations.collectionStatus().status, selections.flatten().distinct().size, 0,
                false, 0, 0, 0, emptyList(), emptyList(), historyCoverage = "unverified",
                aggregation = ObservationAggregation("no_common_buckets", options.bucketSeconds, 0, null, results,
                    "No common buckets can be formed from the selected fields."))
            throw EmptyMatchException(response, "Aggregation group has no matching fields", HttpStatus.BAD_REQUEST)
        }
        val selected = selections.flatten().distinct()
        val units = selected.map { normalizedUnit(it.unit) }.distinct()
        if (selected.map { it.metric }.distinct().size != 1 || units.size != 1 || units.single() == null) bad("Aggregation requires one metric and compatible known units")
        val streams = selected.map { it.stream }.distinct()
        if (streams.size > 100) bad("Narrow aggregation to at most 100 Datastreams")
        val history = history(streams, from, to.minusNanos(1))
        val buckets = selected.associateWith { field ->
            val values = mutableMapOf<Long, Double>()
            history.rows[field.stream].orEmpty().forEach { reading ->
                val value = normalizedValue(fieldValue(field, reading.result), field.unit)
                if (value is Number && value.toDouble().isFinite()) values[Math.floorDiv(reading.time.epochSecond, options.bucketSeconds)] = value.toDouble()
            }
            values
        }
        val common = buckets.values.map { it.keys.toSet() }.reduce { a, b -> a.intersect(b) }.sorted()
        val status = when { history.truncated -> "truncated"; common.isEmpty() -> "no_common_buckets"; else -> "available_samples" }
        val results = groups.zip(selections).map { (group, members) ->
            val means = common.map { bucket -> members.map { buckets.getValue(it).getValue(bucket) }.average() }
            val valid = means.isNotEmpty() && !history.truncated
            ObservationGroupResult(group, members.size, if (valid) means.average() else null, if (valid) means.sum() else null)
        }
        return ObservationResponse("aggregate", now.toString(), from.toString(), to.toString(), request.maxAgeSeconds,
            request.expectedIntervalSeconds, observations.collectionStatus().status, selected.size, 0, history.truncated,
            buckets.values.count { it.isEmpty() }, 0, 0,
            listOf("Statistics cover available archived samples; backfill coverage is unverified.",
                "Interval includes from and excludes to. Sum is the sum of group bucket means. No values are imputed."),
            emptyList(), historyCoverage = if (history.truncated) "truncated" else "unverified",
            aggregation = ObservationAggregation(status, options.bucketSeconds, if (history.truncated) 0 else common.size,
                units.single(), results, "Latest numeric sample per field in each UTC epoch-aligned bucket; intersect all selected fields; average fields per group per bucket, then average common buckets."))
    }

    private fun definitions(model: Model, request: ObservationRequest, buildingSpaces: Set<String>?): List<Field> {
        val requestedMetric = request.metric?.let(::normalizeSearchText)
        val streams = model.listResourcesWithProperty(RDF.type, model.createResource(sta + "Datastream"))
        try {
            return streams.toList().flatMap { stream ->
                val thing = resource(stream, sta + "thing") ?: return@flatMap emptyList()
                if (request.thing != null && request.thing != thing.uri) return@flatMap emptyList()
                val installed = places(thing, citylink + "locatedInCityObject")
                val measured = resource(stream, sta + "proximateFeatureOfInterest")?.let { places(it, citylink + "representsCityObject") }.orEmpty()
                val related = installed + measured
                if (request.space != null && related.none { it.id == request.space }) return@flatMap emptyList()
                if (buildingSpaces != null && related.none { it.id in buildingSpaces }) return@flatMap emptyList()
                val resultType = literal(stream, sta + "resultType")?.let { runCatching { mapper.readTree(it) }.getOrNull() }
                    ?: return@flatMap emptyList()
                val properties = stream.listProperties(model.createProperty(sta + "observedProperty"))
                val propertyUris = try { properties.toList().filter { it.`object`.isURIResource }.map { it.resource.uri }.toSet() }
                    finally { properties.close() }
                val record = resultType.path("fields")
                val definitions = if (record.isArray) record.toList() else listOf(resultType)
                definitions.mapNotNull { field ->
                    val key = field.path("name").asText(if (record.isArray) "" else "result")
                    val metric = field.path("definition").asText().takeIf { it in propertyUris }
                        ?: if (propertyUris.size == 1 && !record.isArray) propertyUris.single() else return@mapNotNull null
                    val metricName = literal(model.getResource(metric), sta + "name")
                    if (key.isBlank() || (requestedMetric != null && request.metric != metric &&
                            requestedMetric != normalizeSearchText(key) && requestedMetric != metricName?.let(::normalizeSearchText))) return@mapNotNull null
                    val unit = field.path("uom").let { it.path("symbol").asText(it.path("code").asText()) }.takeIf { it.isNotBlank() }
                    Field(stream.uri, thing.uri, literal(thing, sta + "name") ?: thing.uri, metric, key, unit, installed, measured, !record.isArray)
                }
            }
        } finally { streams.close() }
    }

    private fun history(streams: List<String>, from: Instant, to: Instant): History = observations.readCombinedDataset { dataset ->
        val variables = streams.indices.joinToString(" ") { "?stream$it" }
        val query = ParameterizedSparqlString("""
            PREFIX sta: <$sta>
            SELECT ?stream ?observation ?time ?result WHERE {
                VALUES ?stream { $variables }
                GRAPH <urn:jenavi:ontology> { ?stream a sta:Datastream . }
                GRAPH <urn:jenavi:archive> {
                    ?observation a sta:Observation ; sta:datastream ?stream ; sta:result ?result ;
                        sta:phenomenonTime ?instant .
                    ?instant (sta:inXSDDateTime|sta:end) ?time .
                }
                FILTER (?time >= ?from && ?time <= ?to)
            } ORDER BY ?time ?observation LIMIT 10001
        """.trimIndent())
        streams.forEachIndexed { index, uri -> query.setIri("stream$index", uri) }
        query.setLiteral("from", from.toString(), XSDDatatype.XSDdateTime)
        query.setLiteral("to", to.toString(), XSDDatatype.XSDdateTime)
        QueryExecution.dataset(dataset).query(query.asQuery()).timeout(10, TimeUnit.SECONDS).build().use { execution ->
            val results = execution.execSelect()
            val rows = mutableMapOf<String, MutableList<Reading>>()
            var count = 0
            while (results.hasNext() && count < 10000) {
                val row = results.nextSolution()
                val result = runCatching { mapper.readTree(row.getLiteral("result").string) }.getOrNull()
                if (result != null) rows.getOrPut(row.getResource("stream").uri) { mutableListOf() }
                    .add(Reading(row.getResource("observation").uri, Instant.parse(row.getLiteral("time").string), result))
                count++
            }
            History(rows, results.hasNext())
        }
    }

    private fun item(field: Field, reading: Reading?, rows: List<Reading>, request: ObservationRequest, now: Instant,
                     freshnessLimit: Long?): ObservationItem {
        val raw = reading?.let { fieldValue(field, it.result) }
        val value = normalizedValue(raw, field.unit)
        val unit = normalizedUnit(field.unit)
        val age = reading?.let { Duration.between(it.time, now).seconds }
        val freshness = when {
            reading == null || value == null -> "missing"
            age!! < 0 -> "future"
            freshnessLimit == null -> "unknown"
            reading.time.isBefore(now.minusSeconds(freshnessLimit)) -> "stale"
            else -> "fresh"
        }
        val samples = rows.map { ObservationSample(it.uri, it.time.toString(), normalizedValue(fieldValue(field, it.result), field.unit)) }
        val gaps = request.expectedIntervalSeconds?.takeIf { rows.size >= 2 }?.let { expected ->
            rows.zipWithNext().count { (a, b) -> Duration.between(a.time, b.time).seconds > expected * 2 }
        }
        val assessment = if (request.mode == "assessment") assess(samples, freshness, unit, request.threshold) else null
        return ObservationItem(field.thing, field.name, field.stream, field.metric, field.key, unit, field.unit,
            value, reading?.time?.toString(), reading?.uri, freshness, age, field.installed, field.observed,
            if (request.mode == "series") samples.take(1000) else emptyList(), samples.size,
            request.mode == "series" && samples.size > 1000, if (samples.size >= 2) samples.map { it.value }.distinct().size == 1 else null,
            gaps, assessment)
    }

    private fun assess(samples: List<ObservationSample>, freshness: String, unit: String?, threshold: ObservationThreshold?): ObservationAssessment {
        if (threshold == null) return ObservationAssessment("unknown", null, 0, null, "No threshold and source supplied.")
        val expectedUnit = normalizedUnit(threshold.unit)
        if (unit == null || unit != expectedUnit) return ObservationAssessment("unknown", threshold, 0, null, "Threshold unit is incompatible with this measurement.")
        val cutoff = normalizedValue(mapper.valueToTree(threshold.value), threshold.unit) as Double
        val numeric = samples.filter { it.value is Number }
        val exceeding = numeric.filter {
            val value = (it.value as Number).toDouble()
            when (threshold.operator) { "gt" -> value > cutoff; "gte" -> value >= cutoff; "lt" -> value < cutoff; else -> value <= cutoff }
        }
        val status = when {
            freshness != "fresh" || numeric.size != samples.size || numeric.isEmpty() -> "unknown"
            exceeding.isNotEmpty() -> "threshold_exceeded"
            else -> "within_supplied_threshold"
        }
        val span = if (exceeding.isEmpty()) null else Duration.between(
            Instant.parse(exceeding.first().time), Instant.parse(exceeding.last().time)).seconds
        return ObservationAssessment(status, threshold, exceeding.size, span,
            "Comparison uses the caller-supplied threshold. Span is between sampled exceedances and does not establish continuous exposure.")
    }

    private fun fieldValue(field: Field, result: JsonNode): JsonNode? = if (field.scalar) result else result.get(field.key)

    private fun normalizedValue(value: JsonNode?, unit: String?): Any? {
        if (value == null || value.isNull) return null
        if (value.isNumber) {
            val number = value.asDouble().takeIf(Double::isFinite) ?: return null
            return when (unit?.trim()) { "K" -> number - 273.15; "°F", "[degF]" -> (number - 32) * 5 / 9; else -> number }
        }
        if (value.isTextual) return value.asText()
        if (value.isBoolean) return value.asBoolean()
        return null
    }

    private fun normalizedUnit(unit: String?): String? = when (val symbol = unit?.trim()?.takeIf { it.isNotEmpty() }) {
        "Cel", "°C", "K", "°F", "[degF]" -> "°C"
        "[ppm]", "ppm" -> "ppm"
        else -> symbol
    }

    private fun places(subject: Resource, predicate: String): List<ObservationPlace> {
        val links = subject.listProperties(subject.model.createProperty(predicate))
        try { return links.toList().filter { it.`object`.isURIResource }.map {
            ObservationPlace(it.resource.uri, placeName(it.resource))
        }.distinctBy { it.id } } finally { links.close() }
    }
    private fun placeName(place: Resource): String? {
        literal(place, RDFS.label.uri)?.let { return it }
        val cityBase = "https://dataset-dl.liris.cnrs.fr/rdf-owl-urban-data-ontologies/Ontologies/CityGML/2.0/"
        val attributes = place.listProperties(place.model.createProperty(cityBase + "core#AbstractCityObject.abstractGenericAttribute"))
        var fallback: String? = null
        try {
            while (attributes.hasNext()) {
                val attribute = attributes.nextStatement().`object`.takeIf { it.isResource }?.asResource() ?: continue
                val value = literal(attribute, cityBase + "generics#StringAttribute.value") ?: continue
                when (literal(attribute, "http://www.w3.org/2004/02/skos/core#altLabel")) {
                    "Identity_Data.Name" -> return value
                    "ifc_longname" -> fallback = value
                }
            }
        } finally { attributes.close() }
        return fallback ?: literal(place, sta + "name")
    }
    private fun resource(subject: Resource, predicate: String): Resource? =
        subject.getProperty(subject.model.createProperty(predicate))?.`object`?.takeIf { it.isURIResource }?.asResource()
    private fun literal(subject: Resource, predicate: String): String? =
        subject.getProperty(subject.model.createProperty(predicate))?.`object`?.takeIf { it.isLiteral }?.asLiteral()?.string
    private fun parseTime(value: String?, name: String): Instant? =
        value?.let { runCatching { Instant.parse(it) }.getOrElse { bad("$name must be an ISO-8601 instant with a timezone") } }
    private fun bad(message: String): Nothing = throw ResponseStatusException(HttpStatus.BAD_REQUEST, message)
}
