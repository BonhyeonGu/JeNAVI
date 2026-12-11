package jenavi.sta

import org.apache.jena.rdf.model.Model
import java.time.Instant

internal class StaMinuteArchive(private val intervalSeconds: Long) {
    data class Previous(val uri: String, val timestamp: Instant)
    data class Write(val replaced: Previous?)

    fun bucket(timestamp: Instant): Long = Math.floorDiv(timestamp.epochSecond, intervalSeconds)

    fun store(model: Model, streamId: Long, id: Long, observation: MappedObservation): Write? {
        val sta = StaObservationRdf.NS
        val slot = model.createResource("urn:jenavi:sta2:sample:$intervalSeconds:$streamId:${bucket(observation.timestamp)}")
        val representative = model.createProperty("urn:jenavi:sta2:sample:observation")
        val previous = slot.getPropertyResourceValue(representative)?.let { old ->
            val time = old.getPropertyResourceValue(model.createProperty(sta + "phenomenonTime"))
            val timestamp = Instant.parse((time.getProperty(model.createProperty(sta + "end"))
                ?: time.getProperty(model.createProperty(sta + "inXSDDateTime"))).string)
            val oldId = old.getProperty(model.createProperty(sta + "id")).long
            if (timestamp > observation.timestamp || timestamp == observation.timestamp && oldId >= id) return null
            observationSubjects(old.uri).forEach { model.removeAll(model.createResource(it), null, null) }
            Previous(old.uri, timestamp)
        }
        slot.removeAll(representative).addProperty(representative, model.createResource(observation.uri))
        model.add(observation.model)
        return Write(previous)
    }
}

internal fun observationSubjects(uri: String) = listOf(uri, "$uri/phenomenonTime", "$uri/resultTime", "$uri/validTime")
