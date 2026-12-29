package net.ib.ixpert.ops.wuwagent.agent.eval

import com.google.gson.Gson
import com.google.gson.GsonBuilder
import com.google.gson.reflect.TypeToken
import net.ib.ixpert.ops.wuwagent.agent.eval.Llm0RankRunner.Llm0Rank
import net.ib.ixpert.ops.wuwagent.agent.eval.ScreenGateSimTest.Screen
import net.ib.ixpert.ops.wuwagent.service.metagraph.consumer.discovery.AgenticSeedSelector
import net.ib.ixpert.ops.wuwagent.service.metagraph.consumer.discovery.FrontendKeywordRule
import net.ib.ixpert.ops.wuwagent.service.metagraph.model.ProjectGraph
import org.junit.Assert.assertEquals
import org.junit.Assume
import org.junit.Test
import java.io.File
import java.security.MessageDigest

/**
 * 이력 커밋(개발용)의 후보 순위를 조건 R0~R5로 잰다(docs/llm0_baseline.md 17절). 운영 코드는 바꾸지 않는다.
 * 실행: -Dhist.rankList=<입력 JSON> -Dhist.rankOut=<결과 JSON> [-Dhist.conds=R0,R2]. 프로퍼티가 없으면 건너뛴다.
 * 입력: [{hash, message, graph(그래프 경로), graph2(같은 소스로 다시 만든 그래프, 선택), gt:[경로]}]
 */
class HistoryRankTest {

    private class Item(val hash: String, val message: String, val graph: String, val graph2: String?, val gt: List<String>)

    private enum class Cond(val screen: Screen, val minScore: Int) {
        R0(Screen.OFF, 55), R1(Screen.ALL, 55), R2(Screen.WORDS_ALL, 55), R3(Screen.OFF, 50), R4(Screen.OFF, 45), R5(Screen.WORDS_ALL, 45)
    }

    private fun production(g: ProjectGraph, sr: String): String =
        Llm0Rank.toJson("", g, sr, Llm0Rank.rank(g, sr, autoSeed = AgenticSeedSelector.exactNameFirstSeeds(sr.trim(), g)), "")

    @Test
    fun 이력_커밋_순위() {
        val listFile = System.getProperty("hist.rankList")
        Assume.assumeTrue("-Dhist.rankList가 있을 때만 실행", !listFile.isNullOrBlank())
        val out = File(requireNotNull(System.getProperty("hist.rankOut")) { "-Dhist.rankOut이 필요하다" })
        val wanted = System.getProperty("hist.conds")?.split(",")?.map { Cond.valueOf(it.trim()) } ?: Cond.entries
        fun sha(text: String) = MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
        val items: List<Item> = Gson().fromJson(File(listFile!!).readText(Charsets.UTF_8), object : TypeToken<List<Item>>() {}.type)
        val sim = ScreenGateSimTest()
        val runner = Llm0RankRunner()

        // 1. 모두 끈 모의(R0)가 운영과 바이트 단위로 같은지, 그래프를 새로 읽어 다시 돌려도 같은지 전부 먼저 본다. 다르면 측정하지 않는다.
        for (it in items) {
            val g = Llm0Rank.loadGraph(it.graph)
            val prod = production(g, it.message)
            assertEquals("${it.hash}: R0 모의가 운영과 다르다", prod, Llm0Rank.toJson("", g, it.message, sim.simulate(g, it.message, Screen.OFF, 55).ranked, ""))
            assertEquals("${it.hash}: 두 번째 실행이 다르다", prod, production(Llm0Rank.loadGraph(it.graph), it.message))
            // 다시 만든 그래프는 생성 시각만 다를 수 있다
            if (it.graph2 != null) {
                val g2 = Llm0Rank.loadGraph(it.graph2)
                fun noTime(json: String, graph: ProjectGraph) = json.replace("\"generatedAt\": \"${graph.generatedAt}\"", "\"generatedAt\": \"\"")
                assertEquals("${it.hash}: 다시 만든 그래프의 결과가 다르다", noTime(prod, g), noTime(production(g2, it.message), g2))
            }
        }

        // 2. 측정
        val rows = items.map { item ->
            val g = Llm0Rank.loadGraph(item.graph)
            val gts = item.gt.map { EvalGt(path = it) }
            fun hits(list: List<String>) = gts.filter { gt -> list.any { runner.exactMatch(gt, it) } }.map { it.path!! }
            val r0 = sim.simulate(g, item.message, Screen.OFF, 55).ranked
            val top0 = r0.scored.map { it.path }
            val conds = wanted.associate { c ->
                val s = sim.simulate(g, item.message, c.screen, c.minScore)
                val top = s.ranked.scored.map { it.path }
                c.name to linkedMapOf(
                    "hit30" to hits(top), "hit10" to hits(top.take(10)), "returned" to top.size,
                    "noise" to top.count { p -> gts.none { runner.exactMatch(it, p) } },
                    "in30" to hits(top) - hits(top0).toSet(), "out30" to hits(top0) - hits(top).toSet(),
                    "in10" to hits(top.take(10)) - hits(top0.take(10)).toSet(), "out10" to hits(top0.take(10)) - hits(top.take(10)).toSet(),
                    // 순위, 점수, 근거 사슬까지 든 결과 전체의 해시. 코드를 바꾸기 전후가 같은지 볼 때 쓴다
                    "addedScreens" to s.added.size, "sha256" to sha(Llm0Rank.toJson("", g, item.message, s.ranked, "")), "top" to top
                )
            }
            val (all, diag) = Llm0Rank.scoreAll(g, item.message, r0)
            linkedMapOf(
                "hash" to item.hash, "files" to g.files.size, "resources" to g.resourceNodes.size, "framework" to g.frameworkType.name,
                "gt" to item.gt, "gtNotInGraph" to gts.filter { runner.resolveGt(g, it).isEmpty() }.map { it.path },
                "seeds" to r0.seed.seedClasses, "gateOnInProd" to r0.seed.frontendRelevant, "backendOnly" to FrontendKeywordRule.isBackendOnly(item.message.trim()), "expanded" to r0.expandedCount,
                "conditions" to conds,
                "misses" to gts.filter { it.path !in hits(top0) }.map { runner.classifyMiss(g, item.message, r0, all, diag, it) }
            )
        }
        out.parentFile?.mkdirs()
        out.writeText(GsonBuilder().setPrettyPrinting().disableHtmlEscaping().serializeNulls().create()
            .toJson(linkedMapOf("schema" to "hist-rank/1", "head" to Llm0Rank.headHash(), "rows" to rows)) + "\n", Charsets.UTF_8)
    }
}
