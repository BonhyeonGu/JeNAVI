package jenavi.city

import jenavi.sta.StaObservationRdf
import org.apache.jena.query.ParameterizedSparqlString
import org.apache.jena.query.QueryExecution
import org.apache.jena.rdf.model.Model
import org.apache.jena.rdf.model.Resource
import org.apache.jena.vocabulary.RDFS
import java.util.concurrent.TimeUnit

internal object CityOpenings {
    fun modelStem(cityModelUri: String?): String? = cityModelUri?.substringBefore('#')?.plus("#")

    fun ids(model: Model, type: String, stem: String? = null, limit: Int? = null): List<String> {
        require(type == "door" || type == "window")
        val query = ParameterizedSparqlString("""
            SELECT DISTINCT ?id WHERE {
                ?id a ?openingClass . FILTER(isIRI(?id))
                ${if (stem == null) "" else "FILTER(STRSTARTS(STR(?id), ?stem))"}
            } ORDER BY ?id ${limit?.let { "LIMIT $it" }.orEmpty()}
        """.trimIndent()).apply {
            setIri("openingClass", CityBuildingParts.BLDG + type.replaceFirstChar { it.uppercase() })
            stem?.let { setLiteral("stem", it) }
        }
        return QueryExecution.model(model).query(query.asQuery()).timeout(3000, TimeUnit.MILLISECONDS).build().use {
            val rows = it.execSelect()
            buildList { while (rows.hasNext()) add(rows.next().getResource("id").uri) }
        }
    }

    fun belongsTo(id: String, cityModelUri: String?): Boolean = modelStem(cityModelUri)?.let(id::startsWith) == true
}

internal fun cityEntityName(resource: Resource): String {
    for (predicate in listOf(StaObservationRdf.NS + "name", "http://www.w3.org/2004/02/skos/core#altLabel", RDFS.label.uri)) {
        resource.getProperty(resource.model.getProperty(predicate))?.`object`
            ?.takeIf { it.isLiteral }?.asLiteral()?.string?.let { return it }
    }
    return resource.localName ?: resource.uri
}
