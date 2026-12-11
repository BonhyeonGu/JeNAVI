package jenavi.mcp

import jenavi.readSparql
import org.apache.jena.query.Dataset
import org.apache.jena.query.QuerySolution
import org.apache.jena.rdf.model.RDFNode
import org.apache.jena.sparql.service.ServiceExecutorRegistry
import org.apache.jena.sparql.syntax.ElementService
import org.apache.jena.sparql.syntax.ElementSubQuery
import org.apache.jena.sparql.syntax.ElementVisitorBase
import org.apache.jena.sparql.syntax.ElementWalker

internal fun querySparql(dataset: Dataset, text: String, maxRows: Int, maxValueChars: Int,
                         bindings: QuerySolution? = null): Map<String, Any> =
    readSparql(McpAliases.sparqlPrologue + text, dataset, bindings) { query, execution ->
        require(query.isSelectType || query.isAskType) { "Use SELECT or ASK. Use describe_entity to inspect an RDF entity." }
        val localOnly = object : ElementVisitorBase() {
            override fun visit(element: ElementService) {
                throw IllegalArgumentException("SERVICE is unavailable. Use GRAPH to query the stored graphs.")
            }
            override fun visit(element: ElementSubQuery) {
                element.query.queryPattern?.let { ElementWalker.walk(it, this) }
            }
        }
        query.queryPattern?.let { ElementWalker.walk(it, localOnly) }
        ServiceExecutorRegistry.set(execution.context, ServiceExecutorRegistry())
        if (query.isAskType) return@readSparql mapOf("type" to "ask", "value" to execution.execAsk())

        val results = execution.execSelect()
        val variables = results.resultVars
        val rows = mutableListOf<Map<String, Map<String, Any>>>()
        var characters = 0
        var valuesTruncated = false
        var responseLimitReached = false
        while (rows.size < maxRows && results.hasNext()) {
            val solution = results.nextSolution()
            val row = buildMap {
                variables.forEach { name -> solution.get(name)?.let { put(name, rdfBinding(it, maxValueChars)) } }
            }
            characters += row.entries.sumOf { (name, term) -> name.length + term.values.sumOf { it.toString().length } }
            if (characters > 65536) {
                require(rows.isNotEmpty()) { "A result row is too large. Select fewer variables or lower maxValueChars." }
                responseLimitReached = true
                break
            }
            valuesTruncated = valuesTruncated || row.values.any { it["truncated"] == true }
            rows.add(row)
        }
        mapOf("type" to "select", "variables" to variables, "bindings" to rows,
            "truncated" to (responseLimitReached || results.hasNext()), "valuesTruncated" to valuesTruncated)
    }

internal fun rdfBinding(node: RDFNode, maxValueChars: Int): Map<String, Any> = buildMap {
    val value = when {
        node.isLiteral -> {
            val literal = node.asLiteral()
            put("type", "literal")
            literal.datatypeURI?.let { put("datatype", it) }
            literal.language.takeIf { it.isNotEmpty() }?.let { put("language", it) }
            literal.lexicalForm
        }
        node.isURIResource -> {
            put("type", "uri")
            node.asResource().uri
        }
        node.isAnon -> {
            put("type", "bnode")
            node.asResource().id.labelString
        }
        else -> {
            put("type", "triple")
            node.toString()
        }
    }
    put("value", value.take(maxValueChars))
    if (value.length > maxValueChars) {
        put("truncated", true)
        put("originalLength", value.length)
    }
}
