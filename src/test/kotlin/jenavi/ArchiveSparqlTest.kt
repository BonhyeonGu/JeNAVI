package jenavi

import jenavi.contracts.QueryResult
import org.apache.jena.query.Dataset
import org.apache.jena.query.DatasetFactory
import org.apache.jena.system.Txn
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.mockito.Mockito.mock

class ArchiveSparqlTest {
    private val queries = OntQuery(mock(Ontology::class.java), cache = false)

    private fun fixture(block: (Dataset) -> Unit) {
        val dataset = DatasetFactory.createTxnMem()
        try {
            Txn.executeWrite(dataset) {
                val model = dataset.defaultModel
                model.createResource("urn:observation:old").addLiteral(model.createProperty("urn:time"), "2020-01-01T00:00:00Z")
                val commands = dataset.getNamedModel("urn:commands")
                commands.createResource("urn:task:1").addLiteral(commands.createProperty("urn:status"), "completed")
            }
            Txn.executeRead(dataset) { block(dataset) }
        } finally {
            dataset.close()
        }
    }

    @Test
    fun `query dispatch recognizes reads and leaves updates on ontology route`() {
        assertTrue(queries.isReadQuery("PREFIX ex: <urn:> SELECT ?s WHERE { ?s ?p ?o }"))
        assertTrue(queries.isReadQuery("ASK { GRAPH <urn:jenavi:archive> { ?s ?p ?o } }"))
        assertFalse(queries.isReadQuery("INSERT DATA { <urn:s> <urn:p> <urn:o> }"))
        assertFalse(queries.isReadQuery("CLEAR ALL"))
    }

    @Test
    fun `archive reads old observations and named command graphs`() = fixture { dataset ->
        val old = queries.runArchiveSparql("SELECT ?time WHERE { <urn:observation:old> <urn:time> ?time }", dataset).result as QueryResult.Table
        assertEquals(listOf(listOf("2020-01-01T00:00:00Z")), old.rows)
        val task = queries.runArchiveSparql("ASK { GRAPH <urn:commands> { <urn:task:1> <urn:status> \"completed\" } }", dataset).result as QueryResult.Bool
        assertTrue(task.value)
        val graph = queries.runArchiveSparql("CONSTRUCT { ?s ?p ?o } WHERE { GRAPH <urn:commands> { ?s ?p ?o } }", dataset).result as QueryResult.Graph
        try { assertEquals(1L, graph.model.size()) } finally { graph.model.close() }
    }

    @Test
    fun `archive rejects writes and external dataset loading`() = fixture { dataset ->
        assertThrows(IllegalArgumentException::class.java) { queries.runArchiveSparql("CLEAR ALL", dataset) }
        assertThrows(IllegalArgumentException::class.java) {
            queries.runArchiveSparql("SELECT * FROM <https://example.invalid/data> WHERE { ?s ?p ?o }", dataset)
        }
        assertEquals(1L, dataset.defaultModel.size())
    }

    @Test
    fun `oversize results fail explicitly and a page stays queryable`() = fixture { dataset ->
        val values = (0..10000).joinToString(" ")
        val query = "SELECT ?value WHERE { VALUES ?value { $values } } ORDER BY ?value"
        val error = assertThrows(IllegalArgumentException::class.java) { queries.runArchiveSparql(query, dataset) }
        assertTrue(error.message!!.contains("LIMIT and OFFSET"))
        val page = queries.runArchiveSparql("$query LIMIT 1 OFFSET 10000", dataset).result as QueryResult.Table
        assertEquals(listOf(listOf("10000")), page.rows)
    }
}
