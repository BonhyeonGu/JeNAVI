package jenavi.sta

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import jakarta.annotation.PreDestroy
import jenavi.Ontology
import org.apache.jena.graph.NodeFactory
import org.apache.jena.graph.compose.Union
import org.apache.jena.query.Dataset
import org.apache.jena.query.DatasetFactory
import org.apache.jena.rdf.model.Model
import org.apache.jena.rdf.model.ModelFactory
import org.apache.jena.rdf.model.RDFNode
import org.apache.jena.rdf.model.Resource
import org.apache.jena.sparql.core.DatasetGraphMapLink
import org.apache.jena.system.Txn
import org.apache.jena.tdb2.TDB2Factory
import org.apache.jena.tdb2.sys.TDBInternal
import org.apache.jena.vocabulary.RDF
import org.apache.sis.referencing.CRS
import org.apache.sis.referencing.CommonCRS
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.boot.context.event.ApplicationReadyEvent
import org.springframework.context.event.EventListener
import org.springframework.stereotype.Service
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.TreeMap
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

internal const val FROST_CANONICAL_BASE = "http://aidtlab.com:49711/FROST-Server/v2.0"

data class StaRoomReadings(
    val rooms: Map<String, Int>, val devices: List<StaDeviceReading>, val status: String,
    val points: List<StaSensorPoint>
)
data class StaSensorPoint(
    val uri: String, val room: String, val name: String, val easting: Double, val northing: Double,
    val actuator: Boolean
)
data class StaDeviceReading(
    val uri: String, val name: String, val streams: List<StaStreamReading>, val capabilities: List<String>,
    val lastTask: StaTaskReading? = null, val lastCompletedTask: StaTaskReading? = null,
    val capabilityDetails: List<StaCapabilityDetail> = emptyList()
)
data class StaCapabilityDetail(val id: Long, val name: String, val parameters: JsonNode?)
data class StaCollectionStatus(val enabled: Boolean, val status: String, val actuation: Map<String, String>? = null,
    val archiveIntervalSeconds: Long? = null, val memoryWindowSeconds: Long? = null)
data class StaStreamReading(
    val uri: String, val name: String, val result: JsonNode?, val time: String?, val units: Map<String, String>
)
data class StaLatestObservation(val uri: String, val result: JsonNode, val time: Instant)

@Service
class StaObservationService(
    private val ontology: Ontology,
    private val mapper: ObjectMapper,
    @Value("\${STA2_REST_BASE:http://aidtlab.com:49711/FROST-Server/v2.0}") private val restBase: String,
    @Value("\${STA2_USERNAME:}") private val username: String,
    @Value("\${STA2_PASSWORD:}") private val password: String,
    @Value("\${STA2_ALLOW_INSECURE_HTTP:false}") private val allowInsecureHttp: Boolean,
    @Value("\${STA2_POLL_SECONDS:15}") private val pollSeconds: Long,
    @Value("\${STA2_ARCHIVE_DIR:_db/sta2-observations}") private val archivePath: String,
    @Value("\${STA2_HISTORY_FROM:2026-11-19}") historyDate: String = "2026-11-19",
    @Value("\${STA2_START_ON_BOOT:true}") private val startOnBoot: Boolean = true,
    @Value("\${STA2_PLANE_BASE:}") private val planeBase: String = "",
    @Value("\${STA2_PLANE_USERNAME:}") private val planeUsername: String = "",
    @Value("\${STA2_PLANE_PASSWORD:}") private val planePassword: String = "",
    @Value("\${STA2_PLANE_ALLOW_INSECURE_HTTP:false}") private val planeAllowInsecureHttp: Boolean = false,
    @Value("\${STA2_ARCHIVE_INTERVAL_SECONDS:0}") private val archiveIntervalSeconds: Long = 0
) {
    private data class Reading(val id: Long, val result: JsonNode, val time: String, val timestamp: Instant)
    private data class Progress(val cursor: Long, val latest: Reading)
    private data class ArchivedReading(val id: Long, val time: String, val timestamp: Instant, val observation: Resource)
    private data class Stream(val uri: String, val id: Long)
    private data class Backfill(val through: Long, val after: Long? = null, val complete: Boolean = false)
    private class CollectionRun {
        var task: ScheduledFuture<*>? = null
        var pendingTaskAfter: Long? = null
    }

    private val logger = LoggerFactory.getLogger(javaClass)
    private val executor = Executors.newScheduledThreadPool(2) { work ->
        Thread(work, "sta2-observation-poller").apply { isDaemon = true }
    }
    private val states = ConcurrentHashMap<String, Progress>()
    private val backfills = mutableMapOf<String, Backfill>()
    private val historyFrom = LocalDate.parse(historyDate).atStartOfDay(ZoneId.of("Asia/Seoul")).toInstant()
    private val historyGraph = "urn:jenavi:sta2:history:$historyFrom"
    private val minuteArchive = if (archiveIntervalSeconds == 0L) null else StaMinuteArchive(archiveIntervalSeconds.also { require(it > 0) })
    private val actuation = StaActuationArchive(ontology, mapper, FROST_CANONICAL_BASE, historyFrom)
    private val actuationSync = ConcurrentHashMap(mapOf(
        "definitions" to "waiting", "tasks" to "waiting",
        "reportedState" to if (planeBase.isBlank()) "unconfigured" else "waiting"
    ))
    internal var clock: Clock = Clock.systemUTC()
    private val liveObservations = TreeMap<Instant, MutableSet<String>>()
    private val archiveLock = ReentrantLock()
    private val archiveStore = lazy { TDB2Factory.connectDataset(Files.createDirectories(Path.of(archivePath)).toString()) }
    private val archive: Dataset by archiveStore
    private val sta = StaObservationRdf.NS
    private val locationProjection by lazy {
        CRS.findOperation(CommonCRS.WGS84.normalizedGeographic(), CRS.forCode("EPSG:5186"), null).mathTransform
    }
    private val installedIn = "https://paper.9bon.org/ontologies/citylink/1.0#locatedInCityObject"
    @Volatile private var collection = StaCollectionStatus(false, "disabled")
    @Volatile private var activeRun: CollectionRun? = null
    @Volatile private var restored = false

    @EventListener(ApplicationReadyEvent::class)
    fun loadArchive() {
        executor.scheduleWithFixedDelay({
            runCatching { expireWindow() }.onFailure {
                logger.warn("STA 2.0 memory window expiry failed ({})", it.javaClass.simpleName)
            }
        }, 15, 15, TimeUnit.SECONDS)
        if (startOnBoot) enable() else executor.execute {
            runCatching { restore() }.onFailure {
                logger.warn("STA 2.0 observation archive could not be restored ({})", it.javaClass.simpleName)
            }
        }
    }

    fun collectionStatus() = collection

    /** Reads one Task straight from STA without archiving it; the poller archives Tasks only every STA2_POLL_SECONDS. */
    fun liveTask(id: Long): StaTaskReading? {
        val row = client.task(id) ?: return null
        val task = StaActuationRdf.task(row, FROST_CANONICAL_BASE)
        return try { readTaskInModel(task, id, mapper) } finally { task.close() }
    }

    internal fun sourceEntity(collection: StaSourceCollection, id: Long): String? {
        val sourceClient = try { client } catch (_: IllegalArgumentException) {
            throw StaAuthenticationException("STA source is not configured")
        }
        return sourceClient.source(collection, id)
    }

    fun apiStatus() = collection.copy(actuation = actuationSync.toSortedMap(), archiveIntervalSeconds = archiveSamplingInterval(),
        memoryWindowSeconds = MEMORY_WINDOW_SECONDS)

    internal fun historyStart(): Instant = historyFrom
    internal fun archiveSamplingInterval(): Long? = archiveIntervalSeconds.takeIf { it > 0 }

    internal fun <T> readArchive(block: (Model) -> T): T =
        readArchiveDataset { block(it.defaultModel) }

    internal fun <T> readArchiveDataset(block: (Dataset) -> T): T =
        Txn.calculateRead(archive) { block(archive) }

    internal fun <T> readCombinedDataset(block: (Dataset) -> T): T {
        archiveLock.lock()
        var lockHeld = true
        try {
            return readArchiveDataset { saved ->
                ontology.readTx { live ->
                    // Acquire both read views before letting the collector replace a sample in either store.
                    archiveLock.unlock()
                    lockHeld = false
                    val disk = saved.asDatasetGraph()
                    val combined = DatasetGraphMapLink(Union(live.graph, disk.defaultGraph))
                    disk.listGraphNodes().forEachRemaining { name -> combined.addGraph(name, disk.getGraph(name)) }
                    combined.addGraph(NodeFactory.createURI("urn:jenavi:ontology"), live.graph)
                    combined.addGraph(NodeFactory.createURI("urn:jenavi:archive"), disk.defaultGraph)
                    block(DatasetFactory.wrap(combined))
                }
            }
        } finally {
            if (lockHeld) archiveLock.unlock()
        }
    }

    fun latestObservations(): Map<String, StaLatestObservation> = states.mapValues { (stream, progress) ->
        val reading = progress.latest
        StaLatestObservation(stream.substringBeforeLast("/Datastreams(") + "/Observations(" + reading.id + ")",
            reading.result.deepCopy(), reading.timestamp)
    }

    fun enable(): StaCollectionStatus = archiveLock.withLock {
        if (activeRun == null) {
            val run = CollectionRun()
            activeRun = run
            collection = StaCollectionStatus(true, "waiting")
            run.task = executor.scheduleWithFixedDelay({ poll(run) }, 0, pollSeconds.coerceAtLeast(1), TimeUnit.SECONDS)
        }
        collection
    }

    fun disable(): StaCollectionStatus = archiveLock.withLock {
        val run = activeRun
        activeRun = null
        collection = StaCollectionStatus(false, "disabled")
        run?.task?.cancel(true)
        collection
    }

    @PreDestroy
    fun stop() {
        disable()
        executor.shutdownNow()
        archiveLock.withLock {
            // The TDB2 dataset close method leaves the shared file handles open.
            if (archiveStore.isInitialized()) TDBInternal.expel(archive.asDatasetGraph())
        }
    }

    // The observation archive survives the general ontology reset.
    fun restore() = archiveLock.withLock {
        val store = archive
        expireWindow()
        val recent = ModelFactory.createDefaultModel()
        val control = ModelFactory.createDefaultModel()
        val restoredTimes = TreeMap<Instant, MutableSet<String>>()
        val cutoff = clock.instant().minusSeconds(MEMORY_WINDOW_SECONDS)
        try {
            Txn.executeRead(store) {
                val saved = store.defaultModel
                val cursors = mutableMapOf<String, Long>()
                val latest = mutableMapOf<String, ArchivedReading>()
                val idProperty = saved.createProperty(sta + "id")
                val resultProperty = saved.createProperty(sta + "result")
                val phenomenonTime = saved.createProperty(sta + "phenomenonTime")
                val end = saved.createProperty(sta + "end")
                val instant = saved.createProperty(sta + "inXSDDateTime")
                val it = saved.listStatements(null, saved.createProperty(sta + "datastream"), null as RDFNode?)
                try {
                    while (it.hasNext()) {
                        val link = it.nextStatement()
                        val observation = link.subject
                        val id = observation.getProperty(idProperty).string.toLong()
                        val timeNode = observation.getPropertyResourceValue(phenomenonTime)
                        val time = (timeNode.getProperty(end) ?: timeNode.getProperty(instant)).string
                        val timestamp = Instant.parse(time)
                        if (timestamp < historyFrom) continue
                        if (!restored) {
                            val streamUri = link.resource.uri
                            cursors[streamUri] = maxOf(cursors[streamUri] ?: id, id)
                            val previous = latest[streamUri]
                            if (previous == null || timestamp > previous.timestamp ||
                                (timestamp == previous.timestamp && id > previous.id)) {
                                latest[streamUri] = ArchivedReading(id, time, timestamp, observation)
                            }
                        }
                        if (timestamp >= cutoff) {
                            observationSubjects(observation.uri).forEach { uri ->
                                val statements = saved.listStatements(saved.createResource(uri), null, null as RDFNode?)
                                try {
                                    recent.add(statements)
                                } finally {
                                    statements.close()
                                }
                            }
                            restoredTimes.getOrPut(timestamp) { mutableSetOf() }.add(observation.uri)
                        }
                    }
                } finally {
                    it.close()
                }
                latest.forEach { (uri, reading) ->
                    val result = mapper.readTree(reading.observation.getProperty(resultProperty).string)
                    val graph = store.getNamedModel(historyGraph)
                    val liveAfter = if (minuteArchive == null) null else graph.getResource(uri)
                        .getProperty(graph.createProperty(HISTORY_LIVE_AFTER))?.long
                    states[uri] = Progress(maxOf(cursors.getValue(uri), liveAfter ?: 0), Reading(reading.id, result, reading.time, reading.timestamp))
                }
                actuation.copyStored(store, control)
            }
            ontology.writeTx {
                it.add(recent)
                actuation.overlay(it.baseModel, control)
            }
            liveObservations.clear()
            liveObservations.putAll(restoredTimes)
            restored = true
            expireWindow()
            logger.info("STA 2.0 archive restored: {} observations in the {}s memory window, {} stream checkpoints",
                liveObservations.values.sumOf { it.size }, MEMORY_WINDOW_SECONDS, states.size)
        } finally {
            recent.close()
            control.close()
        }
    }

    internal fun expireWindow() = archiveLock.withLock {
        val expired = liveObservations.headMap(clock.instant().minusSeconds(MEMORY_WINDOW_SECONDS), false)
        if (expired.isNotEmpty()) {
            ontology.writeTx { model ->
                expired.values.forEach { uris ->
                    uris.forEach { uri ->
                        observationSubjects(uri).forEach { subject ->
                            model.removeAll(model.createResource(subject), null, null)
                        }
                    }
                }
            }
            expired.clear()
        }
    }

    private val client by lazy {
        StaRestClient(URI.create(restBase), mapper, username.takeIf(String::isNotBlank),
            password.takeIf(String::isNotEmpty), allowInsecureHttp)
    }

    private val plane by lazy {
        planeBase.takeIf(String::isNotBlank)?.let { base ->
            StaReportedStateClient(URI.create(base), mapper, planeUsername.takeIf(String::isNotBlank),
                planePassword.takeIf(String::isNotEmpty), planeAllowInsecureHttp)
        }
    }

    private fun poll(run: CollectionRun) {
        try {
            if (!restored) restore()
            if (activeRun !== run) return
            val streams = client.datastreams().map { id -> Stream("$FROST_CANONICAL_BASE/Datastreams($id)", id) }
            var failed = false
            for (stream in streams) {
                if (activeRun !== run || Thread.currentThread().isInterrupted) return
                try {
                    sync(run, stream)
                } catch (e: StaAuthenticationException) {
                    throw e
                } catch (e: InterruptedException) {
                    throw e
                } catch (e: Exception) {
                    if (collection.status != "unavailable") {
                        logger.warn("STA 2.0 Datastream {} sync failed ({})", stream.id, e.javaClass.simpleName)
                    }
                    failed = true
                }
            }
            updateStatus(run, when {
                failed -> "unavailable"
                streams.isEmpty() -> "waiting"
                else -> "connected"
            })
            syncActuation(run)
            for (stream in streams) {
                if (!running(run)) return
                try {
                    backfill(run, stream)
                } catch (e: StaAuthenticationException) {
                    throw e
                } catch (e: InterruptedException) {
                    throw e
                } catch (e: Exception) {
                    logger.warn("STA 2.0 Datastream {} history backfill failed ({})", stream.id, e.javaClass.simpleName)
                }
            }
        } catch (_: StaAuthenticationException) {
            updateStatus(run, "auth_required")
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        } catch (e: Exception) {
            if (collection.status != "unavailable") logger.warn("STA 2.0 poll failed ({})", e.javaClass.simpleName)
            updateStatus(run, "unavailable")
        }
    }

    private fun syncActuation(run: CollectionRun) {
        controlSync(run, "definitions") {
            val definitions = StaActuationRdf.definitions(client.actuationDefinitions(), FROST_CANONICAL_BASE)
            try {
                archiveLock.withLock { if (running(run)) actuation.persist(archive, definitions) }
            } finally {
                definitions.close()
            }
        }
        controlSync(run, "tasks") {
            syncTasks(run)
        }
        if (planeBase.isNotBlank()) controlSync(run, "reportedState") {
            val reports = checkNotNull(plane).states()
            archiveLock.withLock { if (running(run)) actuation.states(archive, reports, clock.instant()) }
        }
    }

    private fun controlSync(run: CollectionRun, name: String, sync: () -> Unit) {
        if (!running(run)) return
        val status = try {
            sync()
            "connected"
        } catch (e: InterruptedException) {
            throw e
        } catch (e: StaAuthenticationException) {
            "auth_required"
        } catch (e: Exception) {
            if (actuationSync[name] != "unavailable") {
                logger.warn("STA 2.0 {} sync failed ({})", name, e.javaClass.simpleName)
            }
            "unavailable"
        }
        if (running(run) && actuationSync.put(name, status) != status) logger.info("STA 2.0 {} sync: {}", name, status)
    }

    private fun syncTasks(run: CollectionRun) {
        var cursor = actuation.cursor(archive)
        for (page in 0 until MAX_PAGES_PER_POLL) {
            if (!running(run)) return
            val rows = client.tasks(historyFrom, cursor)
            if (rows.isEmpty()) break
            val incoming = ModelFactory.createDefaultModel()
            try {
                for (row in rows) {
                    val id = observationId(row)
                    require(cursor?.let { id > it } != false) { "Task IDs are not in increasing order" }
                    val task = StaActuationRdf.task(row, FROST_CANONICAL_BASE)
                    try {
                        incoming.add(task)
                    } finally {
                        task.close()
                    }
                    cursor = id
                }
                archiveLock.withLock { if (running(run)) actuation.persist(archive, incoming, cursor) }
            } finally {
                incoming.close()
            }
        }
        if (!running(run)) return
        val pending = actuation.pendingTasks(archive)
        val after = run.pendingTaskAfter
        val ordered = if (after == null) pending else pending.filter { it > after } + pending.filter { it <= after }
        for (id in ordered.take(10)) {
            if (!running(run)) return
            run.pendingTaskAfter = id
            val row = client.task(id) ?: continue
            require(observationId(row) == id) { "Task refresh returned a different ID" }
            val task = StaActuationRdf.task(row, FROST_CANONICAL_BASE)
            try {
                archiveLock.withLock { if (running(run)) actuation.persist(archive, task) }
            } finally {
                task.close()
            }
        }
    }

    private fun sync(run: CollectionRun, stream: Stream) {
        repeat(MAX_PAGES_PER_POLL) {
            if (!running(run)) return
            val cursor = states[stream.uri]?.cursor
            val rows = client.observations(stream.id, cursor, historyFrom)
            if (rows.isEmpty()) return
            if (!persist(run, stream, rows, cursor)) return
            if (cursor != null && rows.size < PAGE_SIZE) return
        }
    }

    private fun backfill(run: CollectionRun, stream: Stream) {
        val through = states[stream.uri]?.cursor ?: return
        var checkpoint = archiveLock.withLock {
            if (!running(run)) return
            backfills.getOrPut(stream.uri) { savedBackfill(stream) ?: Backfill(through) }
        }
        repeat(MAX_PAGES_PER_POLL) {
            if (checkpoint.complete || !running(run)) return
            val rows = client.history(stream.id, historyFrom, checkpoint.after, checkpoint.through,
                pageSize = if (minuteArchive == null) PAGE_SIZE else SAMPLED_HISTORY_PAGE_SIZE)
            val after = rows.lastOrNull()?.let(::observationId) ?: checkpoint.after
            val next = Backfill(checkpoint.through, after, rows.isEmpty() || after == checkpoint.through)
            if (!persist(run, stream, rows, checkpoint.after, next)) return
            checkpoint = next
            if (next.complete) logger.info("STA 2.0 Datastream {} history backfilled from {} through ID {}",
                stream.id, historyFrom, next.through)
        }
    }

    private fun savedBackfill(stream: Stream): Backfill? = Txn.calculateRead(archive) {
        val graph = archive.getNamedModel(historyGraph)
        val subject = graph.getResource(stream.uri)
        subject.getProperty(graph.createProperty(HISTORY_THROUGH))?.long?.let { through ->
            Backfill(through, subject.getProperty(graph.createProperty(HISTORY_AFTER))?.long,
                subject.getProperty(graph.createProperty(HISTORY_COMPLETE))?.boolean == true)
        }
    }

    private fun persist(
        run: CollectionRun, stream: Stream, rows: List<JsonNode>, after: Long?, checkpoint: Backfill? = null
    ): Boolean {
        var previousId = after
        val identified = rows.map { row ->
            val id = observationId(row)
            require(previousId?.let { id > it } != false && (checkpoint == null || id <= checkpoint.through)) {
                "Observation IDs are outside the requested ordered page"
            }
            previousId = id
            id to row
        }
        minuteArchive?.let { return persistSampled(run, stream, identified, checkpoint, it) }
        val missing = if (checkpoint == null || identified.isEmpty()) identified else readArchive { graph ->
            val predicate = graph.createProperty(sta + "datastream")
            val datastream = graph.createResource(stream.uri)
            identified.filterNot { (id, _) ->
                graph.contains(graph.createResource("$FROST_CANONICAL_BASE/Observations($id)"), predicate, datastream)
            }
        }
        val batch = ModelFactory.createDefaultModel()
        val recent = ModelFactory.createDefaultModel()
        val timestamps = mutableListOf<Pair<Instant, String>>()
        try {
            val readings = missing.map { (id, row) ->
                val observation = StaObservationRdf.parse(stream.uri, row)
                try {
                    require(observation.timestamp >= historyFrom) { "Observation predates the configured history start" }
                    batch.add(observation.model)
                    if (observation.timestamp >= clock.instant().minusSeconds(MEMORY_WINDOW_SECONDS)) {
                        recent.add(observation.model)
                        timestamps.add(observation.timestamp to observation.uri)
                    }
                    Reading(id, observation.result, observation.time, observation.timestamp)
                } finally {
                    observation.model.close()
                }
            }
            archiveLock.withLock {
                if (!running(run)) return false
                Txn.executeWrite(archive) {
                    archive.defaultModel.add(batch)
                    if (checkpoint != null) writeBackfill(stream, checkpoint)
                }
                if (!recent.isEmpty) ontology.writeTx { it.add(recent) }
                timestamps.forEach { (timestamp, uri) ->
                    liveObservations.getOrPut(timestamp) { mutableSetOf() }.add(uri)
                }
                readings.forEach { record(stream.uri, it) }
                if (checkpoint != null) backfills[stream.uri] = checkpoint
                expireWindow()
                return true
            }
        } finally {
            batch.close()
            recent.close()
        }
    }

    private fun persistSampled(run: CollectionRun, stream: Stream, rows: List<Pair<Long, JsonNode>>,
                               checkpoint: Backfill?, sampler: StaMinuteArchive): Boolean {
        val readings = rows.map { (id, row) ->
            val timestamp = StaObservationRdf.timestamp(row)
            require(timestamp >= historyFrom) { "Observation predates the configured history start" }
            Reading(id, requireNotNull(row.get("result")), timestamp.toString(), timestamp) to row
        }
        val candidates = readings.groupBy { (reading, _) -> sampler.bucket(reading.timestamp) }.values.map { group ->
            group.maxWith(compareBy({ it.first.timestamp }, { it.first.id }))
        }
        val recent = ModelFactory.createDefaultModel()
        val admitted = mutableListOf<Pair<Instant, String>>()
        val replaced = mutableListOf<StaMinuteArchive.Previous>()
        val cutoff = clock.instant().minusSeconds(MEMORY_WINDOW_SECONDS)
        try {
            archiveLock.withLock {
                if (!running(run)) return false
                Txn.executeWrite(archive) {
                    for ((reading, row) in candidates) {
                        val observation = StaObservationRdf.parse(stream.uri, row)
                        try {
                            val written = sampler.store(archive.defaultModel, stream.id, reading.id, observation) ?: continue
                            written.replaced?.takeIf { liveObservations[it.timestamp]?.contains(it.uri) == true }?.let(replaced::add)
                            if (reading.timestamp >= cutoff) {
                                recent.add(observation.model)
                                admitted.add(reading.timestamp to observation.uri)
                            }
                        } finally {
                            observation.model.close()
                        }
                    }
                    if (checkpoint != null) writeBackfill(stream, checkpoint)
                    else rows.lastOrNull()?.let { writeHistoryValue(stream, HISTORY_LIVE_AFTER, it.first) }
                }
                if (replaced.isNotEmpty() || !recent.isEmpty) ontology.writeTx { model ->
                    for (previous in replaced) {
                        val uris = liveObservations[previous.timestamp] ?: continue
                        if (uris.remove(previous.uri)) observationSubjects(previous.uri).forEach {
                            model.removeAll(model.createResource(it), null, null)
                        }
                        if (uris.isEmpty()) liveObservations.remove(previous.timestamp)
                    }
                    model.add(recent)
                }
                admitted.forEach { (timestamp, uri) -> liveObservations.getOrPut(timestamp) { mutableSetOf() }.add(uri) }
                readings.forEach { (reading, _) -> record(stream.uri, reading) }
                if (checkpoint != null) backfills[stream.uri] = checkpoint
                expireWindow()
                return true
            }
        } finally {
            recent.close()
        }
    }

    private fun writeBackfill(stream: Stream, checkpoint: Backfill) {
        writeHistoryValue(stream, HISTORY_THROUGH, checkpoint.through)
        writeHistoryValue(stream, HISTORY_AFTER, checkpoint.after)
        writeHistoryValue(stream, HISTORY_COMPLETE, checkpoint.complete)
    }

    private fun writeHistoryValue(stream: Stream, predicate: String, value: Any?) {
        val graph = archive.getNamedModel(historyGraph)
        val property = graph.createProperty(predicate)
        val subject = graph.getResource(stream.uri).removeAll(property)
        if (value != null) subject.addProperty(property, graph.createTypedLiteral(value))
    }

    private fun running(run: CollectionRun) = activeRun === run && !Thread.currentThread().isInterrupted

    private fun record(uri: String, reading: Reading) {
        states.compute(uri) { _, previous ->
            val latest = previous?.latest
            val current = if (latest != null && (latest.timestamp > reading.timestamp ||
                    (latest.timestamp == reading.timestamp && latest.id > reading.id))) latest else reading
            Progress(maxOf(previous?.cursor ?: reading.id, reading.id), current)
        }
    }

    private fun updateStatus(run: CollectionRun, value: String) = archiveLock.withLock {
        if (activeRun === run && collection.status != value) {
            collection = StaCollectionStatus(true, value)
            logger.info("STA 2.0 observation sync: {}", value)
        }
    }

    fun roomReadings(room: String?): StaRoomReadings = ontology.readTx { model ->
        val placement = model.createProperty(installedIn)
        val thingProperty = model.createProperty(sta + "thing")
        val parameterDefinitions = model.createProperty(sta + "taskingParameters")
        val capabilityClass = model.createResource(sta + "TaskingCapability")
        val capabilities = model.listResourcesWithProperty(RDF.type, capabilityClass).toList()
            .mapNotNull { capability ->
                val thing = capability.getProperty(thingProperty)?.takeIf { it.`object`.isURIResource }?.resource
                thing?.let { it.uri to capability }
            }.groupBy({ it.first }, { it.second })
        val rooms = model.listStatements(null, placement, null as RDFNode?).toList()
            .filter { it.`object`.isURIResource && it.subject.hasProperty(RDF.type, model.createResource(sta + "Thing")) }
            .groupBy { it.resource.uri }
        val devices = rooms[room].orEmpty()
            .map { it.subject }
            .map { thing ->
                val streams = model.listResourcesWithProperty(thingProperty, thing).toList()
                    .filter { it.isURIResource && it.hasProperty(RDF.type, model.createResource(sta + "Datastream")) }
                    .map { definition ->
                        val latest = states[definition.uri]?.latest
                        StaStreamReading(definition.uri, definition.label(model), latest?.result, latest?.time, units(model, definition))
                    }.sortedBy { it.name }
                val deviceCapabilities = capabilities[thing.uri].orEmpty()
                val details = deviceCapabilities.mapNotNull { capability ->
                    val id = capability.uri?.let(::taskingCapabilityId) ?: return@mapNotNull null
                    val parameters = capability.getProperty(parameterDefinitions)
                        ?.takeIf { it.`object`.isLiteral }?.string?.let { stored ->
                            runCatching { mapper.readTree(stored) }.getOrNull()
                                ?.takeUnless { it.isMissingNode } ?: mapper.nodeFactory.textNode(stored)
                        }
                    StaCapabilityDetail(id, capability.label(model), parameters)
                }.sortedWith(compareBy<StaCapabilityDetail> { it.name }.thenBy { it.id })
                val commands = deviceCapabilities.flatMap { capability ->
                    val tasks = model.listResourcesWithProperty(model.createProperty(sta + "taskingCapability"), capability)
                    try { tasks.toList().mapNotNull { readTaskResource(it, mapper, includeLog = false) } }
                    finally { tasks.close() }
                }.sortedWith(compareByDescending<StaTaskReading> { it.creationTime?.let(Instant::parse) }.thenByDescending { it.id })
                StaDeviceReading(thing.uri, thing.label(model), streams, deviceCapabilities.map { it.label(model) }.sorted(),
                    commands.firstOrNull(), commands.firstOrNull { it.status == "completed" }, details)
            }.sortedBy { it.name }
        val points = rooms.flatMap { (roomUri, placements) ->
            placements.flatMap { placement ->
                sensorPoints(model, placement.subject, roomUri, capabilities.containsKey(placement.subject.uri))
            }
        }
        StaRoomReadings(rooms.mapValues { (_, placements) -> placements.size }, devices, collection.status, points)
    }

    private fun sensorPoints(model: Model, thing: Resource, room: String, actuator: Boolean): List<StaSensorPoint> {
        val location = model.createProperty(sta + "location")
        return thing.listProperties(model.createProperty(sta + "hasLocation")).toList().mapNotNull { link ->
            if (!link.`object`.isURIResource) return@mapNotNull null
            val geometry = link.resource.getProperty(location)?.takeIf { it.`object`.isLiteral }?.string
                ?: return@mapNotNull null
            val point = runCatching { mapper.readTree(geometry) }.getOrNull() ?: return@mapNotNull null
            if (point.path("type").asText() != "Point") return@mapNotNull null
            val coordinates = point.path("coordinates")
            val longitude = coordinates.path(0).takeIf { it.isNumber }?.asDouble() ?: return@mapNotNull null
            val latitude = coordinates.path(1).takeIf { it.isNumber }?.asDouble() ?: return@mapNotNull null
            if (longitude !in -180.0..180.0 || latitude !in -90.0..90.0) return@mapNotNull null

            // EPSG:5186 emits northing first. The CityGML/IndoorGML dataset uses easting first.
            val northEast = DoubleArray(2)
            locationProjection.transform(doubleArrayOf(longitude, latitude), 0, northEast, 0, 1)
            StaSensorPoint(link.resource.uri, room, thing.label(model), northEast[1], northEast[0], actuator)
        }
    }

    private fun Resource.label(model: Model): String =
        getProperty(model.createProperty(sta + "name"))?.string ?: uri

    private fun units(model: Model, definition: Resource): Map<String, String> {
        val encoding = definition.getProperty(model.createProperty(sta + "resultType"))?.string ?: return emptyMap()
        val resultType = runCatching { mapper.readTree(encoding) }.getOrNull() ?: return emptyMap()
        return resultType.path("fields").mapNotNull { field ->
            val unit = field.path("uom").let { it.path("symbol").asText(it.path("code").asText()) }
            val name = field.path("name").asText()
            if (unit.isBlank() || name.isBlank()) null else name to unit
        }.toMap()
    }

    private companion object {
        const val MEMORY_WINDOW_SECONDS = 86400L
        const val PAGE_SIZE = 100
        const val SAMPLED_HISTORY_PAGE_SIZE = 1000
        const val MAX_PAGES_PER_POLL = 4
        const val HISTORY_THROUGH = "urn:jenavi:sta2:history:through"
        const val HISTORY_AFTER = "urn:jenavi:sta2:history:after"
        const val HISTORY_COMPLETE = "urn:jenavi:sta2:history:complete"
        const val HISTORY_LIVE_AFTER = "urn:jenavi:sta2:history:liveAfter"

        fun observationId(row: JsonNode): Long = (row.get("id") ?: row.get("@iot.id"))?.let {
            if (it.isIntegralNumber || it.isTextual) it.asText().toLongOrNull() else null
        }?.takeIf { it >= 0 } ?: throw IllegalArgumentException("Expected a numeric Observation ID")
    }
}
