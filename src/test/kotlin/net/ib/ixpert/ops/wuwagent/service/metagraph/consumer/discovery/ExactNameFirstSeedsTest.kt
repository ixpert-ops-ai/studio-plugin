package net.ib.ixpert.ops.wuwagent.service.metagraph.consumer.discovery

import net.ib.ixpert.ops.wuwagent.service.metagraph.model.ArchitectureLayer
import net.ib.ixpert.ops.wuwagent.service.metagraph.model.FileNode
import net.ib.ixpert.ops.wuwagent.service.metagraph.model.GraphStatistics
import net.ib.ixpert.ops.wuwagent.service.metagraph.model.ProjectGraph
import net.ib.ixpert.ops.wuwagent.service.metagraph.model.SpringFileType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** S1c: 탐색기 대체 경로의 시드 선정(AgenticSeedSelector.exactNameFirstSeeds). SR에 적은 숫자 포함 이름과 완전 일치하는 노드를 맨 앞에 둔다. */
class ExactNameFirstSeedsTest {

    private fun graph(vararg nodes: Pair<String, String?>): ProjectGraph = ProjectGraph(
        generatedAt = "now", projectRoot = "root", relationships = emptyList(), statistics = GraphStatistics(),
        files = nodes.associate { (name, local) ->
            "src/$name.java" to FileNode(
                path = "src/$name.java", packageName = "sample", className = name, localName = local,
                fileType = SpringFileType.SERVICE, layer = ArchitectureLayer.BUSINESS
            )
        }
    )

    /** 이름 조각(ABCTB, DEM)이 모두 같고 010~014는 한글명까지 맞아, 조각 방식으로는 024가 상위 5개에서 밀리는 그래프. 099는 조각만 맞는다. */
    private val sample = graph(
        "ABCTB010DEM" to "회원기본", "ABCTB011DEM" to "회원이력", "ABCTB012DEM" to "회원상세", "ABCTB013DEM" to "회원주소", "ABCTB014DEM" to "회원등급",
        "ABCTB024DEM" to "발급정보", "ABCTB099DEM" to null
    )

    private fun seeds(sr: String, g: ProjectGraph = sample) = AgenticSeedSelector.exactNameFirstSeeds(sr, g).seedClasses

    @Test
    fun exactNameComesFirstAndItsFragmentsAreNotScored() {
        val sr = "ABCTB024DEM 참조하여 회원 정보 보여주기"
        assertFalse("전제: 조각 방식은 024를 놓친다", "ABCTB024DEM" in AgenticSeedSelector.heuristicSeeds(sr, sample).seedClasses)
        val result = seeds(sr)
        assertEquals("ABCTB024DEM", result.first())
        assertEquals(5, result.size)
        // 조각(ABCTB, DEM)만 맞는 노드는 근거가 없으므로 시드가 아니다
        val onlyExact = seeds("ABCTB024DEM 보여주기")
        assertEquals(listOf("ABCTB024DEM"), onlyExact)
    }

    @Test
    fun matchIgnoresCaseOnClassNameAndLocalName() {
        assertEquals("ABCTB024DEM", seeds("aBCTB024dem.selectOne 회원 보여주기").first())
        val g = graph("OrderService" to "주문", "PayGateway" to "Pay01Gate")
        assertEquals("PayGateway", seeds("pay01gate 주문 보여주기", g).first())
    }

    @Test
    fun unknownNameKeepsFragmentScoring() {
        val sr = "ABCTB777DEM 회원 보여주기"
        assertEquals(AgenticSeedSelector.heuristicSeeds(sr, sample), AgenticSeedSelector.exactNameFirstSeeds(sr, sample))
        // 있는 이름과 없는 이름이 섞이면 없는 이름의 조각만 점수에 남는다
        val mixed = seeds("ABCTB024DEM, XYZ777QQ 보여주기", graph("ABCTB024DEM" to null, "ABCTB099DEM" to null, "XYZService" to null))
        assertEquals(listOf("ABCTB024DEM", "XYZService"), mixed)
    }

    @Test
    fun requirementWithoutDigitsIsUnchanged() {
        for (sr in listOf("회원 정보 보여주기", "ABCTB DEM 회원 화면 수정", "서버에서 발급정보 삭제", "qwerty 처리"))
            assertEquals(sr, AgenticSeedSelector.heuristicSeeds(sr, sample), AgenticSeedSelector.exactNameFirstSeeds(sr, sample))
    }

    @Test
    fun moreThanFiveExactNamesKeepRequirementOrder() {
        val order = listOf("ABCTB099DEM", "ABCTB014DEM", "ABCTB010DEM", "ABCTB024DEM", "ABCTB012DEM", "ABCTB011DEM")
        assertEquals(order.take(5), seeds(order.joinToString(", ") + " 회원 보여주기"))
        assertTrue(seeds(order.joinToString(" ")).size == 5)
    }
}
