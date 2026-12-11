package jenavi.mcp

import jenavi.readSparql
import jenavi.sta.StaObservationService
import org.apache.jena.query.Dataset
import org.apache.jena.query.ParameterizedSparqlString
import org.springframework.stereotype.Component
import java.net.URI

/** A bounded description of the stored graph, without inferring missing units or physical meaning. */
@Component
class McpEntityInspector(private val sta: StaObservationService) {
    fun properties(id: String, limit: Int): Map<String, Any> {
        require(runCatching { URI(id).isAbsolute }.getOrDefault(false)) { "id must be an absolute RDF IRI" }
        require(limit in 1..100) { "limit must be between 1 and 100" }
        return sta.readCombinedDataset { dataset ->
            val predicates = select(dataset, id, limit, """
                SELECT DISTINCT ?predicate ?direction ?datatype WHERE {
                    { ?entity ?predicate ?term . BIND("outgoing" AS ?direction) }
                    UNION { ?term ?predicate ?entity . BIND("incoming" AS ?direction) }
                    BIND(IF(isLiteral(?term), DATATYPE(?term), ?unbound) AS ?datatype)
                } ORDER BY ?direction ?predicate ?datatype
            """.trimIndent())
            val attributes = select(dataset, id, limit, """
                PREFIX core: <${CITY}core#>
                PREFIX skos: <http://www.w3.org/2004/02/skos/core#>
                PREFIX rdfs: <http://www.w3.org/2000/01/rdf-schema#>
                SELECT DISTINCT ?name ?datatype ?unit WHERE {
                    ?entity core:AbstractCityObject.abstractGenericAttribute ?attribute .
                    ?attribute ?valuePredicate ?term .
                    FILTER(STRSTARTS(STR(?valuePredicate), "${CITY}generics#") && STRENDS(STR(?valuePredicate), ".value"))
                    ?attribute (skos:altLabel|skos:prefLabel|rdfs:label) ?name .
                    BIND(IF(isLiteral(?term), DATATYPE(?term), ?unbound) AS ?datatype)
                    OPTIONAL {
                        ?attribute (<${CITY}generics#MeasureAttribute.uom>|<http://qudt.org/schema/qudt/unit>|<http://www.ontology-of-units-of-measure.org/resource/om-2/hasUnit>) ?unit
                    }
                } ORDER BY ?name ?datatype ?unit
            """.trimIndent())
            // Not "properties": that key holds raw STA payloads, which alias compaction skips.
            mapOf("id" to id, "found" to predicates.items.isNotEmpty(), "predicates" to predicates,
                "genericAttributes" to attributes, "notes" to listOf(
                    "Property names and stored datatypes only. Each section has its own limit; increase limit if truncated.",
                    "Use attributeName with a discovered generic attribute name to read its value. Use the details view to follow relations.",
                    "Absent units remain unknown."
                ))
        }
    }

    fun describe(id: String, limit: Int, attributeName: String? = null): Map<String, Any> {
        require(runCatching { URI(id).isAbsolute }.getOrDefault(false)) { "id must be an absolute RDF IRI" }
        require(limit in 1..100) { "limit must be between 1 and 100" }
        require(attributeName == null || attributeName.isNotBlank() && attributeName.length <= 256) {
            "attributeName must contain 1 to 256 characters"
        }
        return sta.readCombinedDataset { dataset ->
            val relationLimit = if (attributeName == null) limit else 1
            val outgoing = select(dataset, id, relationLimit, "SELECT ?predicate ?value WHERE { ?entity ?predicate ?value }")
            val incoming = select(dataset, id, relationLimit, "SELECT ?subject ?predicate WHERE { ?subject ?predicate ?entity }")
            val attributes = select(dataset, id, limit, """
                PREFIX core: <${CITY}core#>
                PREFIX skos: <http://www.w3.org/2004/02/skos/core#>
                PREFIX rdfs: <http://www.w3.org/2000/01/rdf-schema#>
                SELECT ?attribute ?name ?valuePredicate ?value ?unitPredicate ?unit WHERE {
                    ?entity core:AbstractCityObject.abstractGenericAttribute ?attribute .
                    ?attribute ?valuePredicate ?value .
                    FILTER(STRSTARTS(STR(?valuePredicate), "${CITY}generics#") && STRENDS(STR(?valuePredicate), ".value"))
                    OPTIONAL { ?attribute (skos:altLabel|skos:prefLabel|rdfs:label) ?name }
                    ${if (attributeName == null) "" else "FILTER(STR(?name) = ?requestedName)"}
                    OPTIONAL {
                        ?attribute ?unitPredicate ?unit .
                        FILTER(?unitPredicate IN (
                            <${CITY}generics#MeasureAttribute.uom>,
                            <http://qudt.org/schema/qudt/unit>,
                            <http://www.ontology-of-units-of-measure.org/resource/om-2/hasUnit>
                        ))
                    }
                }
                ORDER BY DESC(STRSTARTS(COALESCE(STR(?name), ""), "Dimensions.")) ?name ?attribute ?valuePredicate ?value
            """.trimIndent(), attributeName)
            val description = mapOf(
                "id" to id,
                "found" to (outgoing.items.isNotEmpty() || incoming.items.isNotEmpty()),
                "outgoing" to outgoing,
                "incoming" to incoming,
                "genericAttributes" to attributes,
                "notes" to listOf(
                    "Reads the combined ontology and stored archive. Each section has its own row limit.",
                    "Follow URI values and subjects with describe_entity. Blank nodes have dataset-local labels.",
                    "CityGML generic attribute names and values are flattened here; absent units are unknown, not assumed metres or square metres.",
                    "Value previews are limited to $LITERAL_LIMIT characters. Check the coordinate reference system and units before calculating."
                )
            )
            if (attributeName == null) description else description - setOf("outgoing", "incoming")
        }
    }

    data class Section(val items: List<Map<String, Map<String, Any>>>, val truncated: Boolean)

    private fun select(dataset: Dataset, id: String, limit: Int, sparql: String, attributeName: String? = null): Section {
        val query = ParameterizedSparqlString("$sparql LIMIT ${limit + 1}")
        query.setIri("entity", id)
        attributeName?.let { query.setLiteral("requestedName", it) }
        return readSparql(query.toString(), dataset) { _, execution ->
            val result = execution.execSelect()
            val rows = mutableListOf<Map<String, Map<String, Any>>>()
            while (result.hasNext() && rows.size <= limit) {
                val solution = result.nextSolution()
                rows += result.resultVars.mapNotNull { variable ->
                    solution.get(variable)?.let { variable to rdfBinding(it, LITERAL_LIMIT) }
                }.toMap()
            }
            Section(rows.take(limit), rows.size > limit)
        }
    }

    private companion object {
        const val CITY = "https://dataset-dl.liris.cnrs.fr/rdf-owl-urban-data-ontologies/Ontologies/CityGML/2.0/"
        const val LITERAL_LIMIT = 256
    }
}
