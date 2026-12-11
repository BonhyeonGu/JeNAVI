package jenavi.engine

import org.springframework.stereotype.Component
import java.util.concurrent.ConcurrentHashMap

/**
 * 공유 메타데이터 개체 (op, uom). 이종 MDS라도 같은 (op, uom)이면 동일 ObservedProperty/UoM 개체를
 * 참조한다(uniform individual identification). 2차 융합의 그룹 키.
 */
data class Metadata(val op: String, val uom: String) {
    fun label(): String = "$op/$uom"
    fun opUri(): String = STA + "ObservedProperty/" + san(op)
    fun uomUri(): String = STA + "UnitOfMeasurement/" + san(uom)

    companion object {
        const val STA = "https://paper.9bon.org/ontologies/sensorthings/1.3#"
        fun san(s: String): String = s.replace(Regex("[^A-Za-z0-9._-]"), "_")

        fun thingUri(id: String) = "${STA}Thing/$id"
        fun mdsUri(mds: String) = "${STA}MultiDatastream/$mds"
        fun obsUri(mds: String, obsId: String) = "${STA}Observation/$mds/$obsId"
        fun resUri(mds: String, obsId: String, i: Int) = "${STA}Result/$mds/$obsId/$i"

        /** IndexPoint는 OWL상 (MultiDatastream, metadata) 단위 = per-MDS. */
        fun indexPointUri(mds: String, meta: Metadata): String =
            "${STA}IndexPoint/$mds/${san(meta.op)}_${san(meta.uom)}"
    }
}

/**
 * 비정상(non-stationary) 파티션 자료구조.
 * edge: (mdsId, resultIndex) -> Metadata. 런타임 insert/delete/reroute가 이 연구의 심장.
 * (단위 드리프트 = reroute = delete + insert.)
 */
@Component
class MetadataRegistry {
    private val edges = ConcurrentHashMap<Pair<String, Int>, Metadata>()

    fun resolve(mdsId: String, idx: Int): Metadata? = edges[mdsId to idx]

    fun insertEdge(mdsId: String, idx: Int, meta: Metadata) { edges[mdsId to idx] = meta }
    fun deleteEdge(mdsId: String, idx: Int) { edges.remove(mdsId to idx) }
    fun rerouteEdge(mdsId: String, idx: Int, newMeta: Metadata) { edges[mdsId to idx] = newMeta }

    /** 센서 정의를 다시 로드하기 전에 초기화한다. */
    @Synchronized
    fun clear() { edges.clear() }

    /** 한 MDS의 컴포넌트(op/uom, result index 순)를 통째로 적재 (실제 FROST 로드용). */
    @Synchronized
    fun loadEdges(mdsId: String, metas: List<Metadata>) {
        metas.forEachIndexed { i, m -> edges[mdsId to i] = m }
    }

    fun size(): Int = edges.size
    fun isEmpty(): Boolean = edges.isEmpty()

    /** 이 metadata를 공급하는 서로 다른 MDS 수 = 2차 융합 코호트 크기. */
    fun cohortMdsCount(meta: Metadata): Int =
        edges.entries.asSequence().filter { it.value == meta }.map { it.key.first }.distinct().count()

    /** 구별되는 metadata(op,uom) 수 = k. */
    fun distinctMetaCount(): Int = edges.values.distinct().size
}
