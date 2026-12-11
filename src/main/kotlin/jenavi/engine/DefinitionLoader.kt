package jenavi.engine

import jenavi.Ontology
import jenavi.frost.FrostClient
import org.apache.jena.rdf.model.Model
import org.apache.jena.vocabulary.RDF
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component

/**
 * FROST의 센서 정의를 STA 1.3 ABox로 적재하고 관측치 처리를 위한 레지스트리를 채운다.
 */
@Component
class DefinitionLoader(
    private val registry: MetadataRegistry,
    private val frost: FrostClient,
    private val ontology: Ontology,
) {
    private val logger = LoggerFactory.getLogger(DefinitionLoader::class.java)
    private val S = Metadata.STA

    fun loadReal(): Int {
        registry.clear()
        val comps = frost.listMdsComponents()
        ontology.writeTx { m ->
            comps.forEach { c ->
                val metas = c.ops.indices.map { i -> Metadata(c.ops[i], c.uoms.getOrElse(i) { "?" }) }
                registry.loadEdges(c.id, metas)
                buildDefs(m, thingId = c.thingId ?: "t${c.id}", thingName = c.thingName ?: c.name ?: "Thing ${c.id}",
                    mds = c.id, mdsName = c.name ?: "MDS ${c.id}", metas = metas.distinct())
            }
        }
        logger.info("Real definitions loaded: {} MDS", comps.size)
        return comps.size
    }

    /** Thing -> MultiDatastream -> per-MDS IndexPoint(+공유 op/uom 개체) 정적 정의. */
    private fun buildDefs(m: Model, thingId: String, thingName: String, mds: String, mdsName: String, metas: List<Metadata>) {
        fun p(l: String) = m.createProperty(S + l)
        fun c(l: String) = m.createResource(S + l)

        val thing = m.createResource(Metadata.thingUri(thingId))
        thing.addProperty(RDF.type, c("Thing")).addProperty(p("hasName"), thingName)

        val mdsRes = m.createResource(Metadata.mdsUri(mds))
        mdsRes.addProperty(RDF.type, c("MultiDatastream")).addProperty(p("hasName"), mdsName)
        thing.addProperty(p("hasMultiDatastream"), mdsRes)

        metas.forEach { meta ->
            val opRes = m.createResource(meta.opUri()).addProperty(RDF.type, c("ObservedProperty")).addProperty(p("hasName"), meta.op)
            val uomRes = m.createResource(meta.uomUri()).addProperty(RDF.type, c("UnitOfMeasurement")).addProperty(p("hasName"), meta.uom)
            val ip = m.createResource(Metadata.indexPointUri(mds, meta)).addProperty(RDF.type, c("IndexPoint"))
            ip.addProperty(p("isIndexPointByMultiDatastream"), mdsRes)
            ip.addProperty(p("pointToObservedProperty"), opRes)
            ip.addProperty(p("pointToUnitOfMeasurement"), uomRes)
            mdsRes.addProperty(p("hasIndexPoint"), ip)
        }
    }
}
