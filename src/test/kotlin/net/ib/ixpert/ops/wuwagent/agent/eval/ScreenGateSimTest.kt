package net.ib.ixpert.ops.wuwagent.agent.eval

import com.google.gson.GsonBuilder
import net.ib.ixpert.ops.wuwagent.agent.eval.Llm0RankRunner.Llm0Rank
import net.ib.ixpert.ops.wuwagent.service.metagraph.consumer.discovery.AgenticSeedSelector
import net.ib.ixpert.ops.wuwagent.service.metagraph.consumer.discovery.DiscoveryConfig
import net.ib.ixpert.ops.wuwagent.service.metagraph.consumer.discovery.DomainDictionary
import net.ib.ixpert.ops.wuwagent.service.metagraph.consumer.discovery.DomainExtractor
import net.ib.ixpert.ops.wuwagent.service.metagraph.consumer.discovery.ExpansionStep
import net.ib.ixpert.ops.wuwagent.service.metagraph.consumer.discovery.FrontendKeywordRule
import net.ib.ixpert.ops.wuwagent.service.metagraph.consumer.discovery.GenericTranslationTokens
import net.ib.ixpert.ops.wuwagent.service.metagraph.consumer.discovery.GraphExpander
import net.ib.ixpert.ops.wuwagent.service.metagraph.consumer.discovery.NameWordMatch
import net.ib.ixpert.ops.wuwagent.service.metagraph.consumer.discovery.RelevanceScorer
import net.ib.ixpert.ops.wuwagent.service.metagraph.consumer.discovery.ScoredFile
import net.ib.ixpert.ops.wuwagent.service.metagraph.model.ProjectGraph
import net.ib.ixpert.ops.wuwagent.service.metagraph.model.ResourceType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume
import org.junit.Test
import java.io.File

/**
 * 화면 확장과 점수 기준의 모의 측정(docs/llm0_baseline.md 11절). 운영 코드는 바꾸지 않는다.
 * 실행: -Dllm0.screen=true [-Dllm0.screenOut=<폴더>] → screen_sim.json. 프로퍼티가 없으면 건너뛴다. holdout은 읽지 않는다.
 *
 * 화면 확장은 운영에서 꺼진 시나리오(frontendRelevant=false)만 바꾼다. 이미 켜진 시나리오는 운영의 확장을 그대로 쓴다.
 */
class ScreenGateSimTest {

    /** [topN]: Controller를 찾을 상위 후보 수(시드는 항상 포함). [srWords]: 파일 이름이나 경로가 SR 낱말과 겹치는 것만. */
    internal enum class Screen(val label: String, val topN: Int = 0, val srWords: Boolean = false) {
        OFF("끔"), ALL("전부 켬"),
        LINKED_10("Controller 직접 연결(상위10)", 10), LINKED_30("Controller 직접 연결(상위30)", 30),
        WORDS_10("직접 연결+SR 낱말(상위10)", 10, true), WORDS_30("직접 연결+SR 낱말(상위30)", 30, true),
        /** 참고용: 점수에서 떨어진 Controller까지 포함해 확장에 든 모든 Controller를 본다. */
        WORDS_ALL("확장된 모든 Controller 연결+SR 낱말", Int.MAX_VALUE, true)
    }

    internal class Sim(val ranked: Llm0Rank.Ranked, val added: List<String>)

    /** 2번 소스 확인에서 "수정 필요"로 확인된, 운영이 놓친 정답 9개(docs/llm0_baseline.md 10절). */
    private val confirmed = mapOf(
        "D1" to listOf("survey_list.jsp", "survey_write.jsp", "survey.list.js", "survey.write.js"),
        "SR-01" to listOf("ips_common.js"),
        "S2" to listOf("AdminController.java", "Member.java", "AuthService.java"),
        "SR-05" to listOf("OrganizationService.java")
    )

    /** SR 낱말: 직접 쓴 영문(3글자 이상)과 한글 낱말의 번역(4글자 이상, 범용 번역 제외). 시드 선정(heuristicSeeds)과 같은 규칙이다. */
    private fun srWords(sr: String, g: ProjectGraph): List<String> {
        val dict = DomainDictionary.load(g, domainNouns = true)
        val direct = Regex("[a-zA-Z]{3,}").findAll(sr).map { it.value }.toList()
        val translated = Regex("[가-힣]{2,}").findAll(sr).flatMap { dict.translate(it.value) }.filter { it.length >= 4 && !GenericTranslationTokens.isGeneric(it) }
        return (direct + translated).distinct()
    }

    /** 프로젝트 이름이 든 앞부분(예: survey_admin/)은 모든 파일에 겹치므로 소스 루트 뒤만 본다. */
    private fun pathInSource(path: String): String {
        val p = path.replace('\\', '/')
        return if (p.contains("webapp/")) p.substringAfterLast("webapp/") else p.substringAfterLast("src/")
    }

    /**
     * [body]: SR 본문(운영의 primaryReq). 겹침 판정의 낱말은 여기서만 뽑는다. [srRaw]는 보조 요구사항까지 합친 문장이고, 운영에서는 둘이 같다.
     * WORDS_ALL(R2, docs/llm0_baseline.md 19절)은 백엔드 전용 SR이면 화면을 더하지 않는다. 판정은 운영 규칙(FrontendKeywordRule.isBackendOnly)이다.
     */
    internal fun simulate(g: ProjectGraph, srRaw: String, screen: Screen, minScore: Int, body: String = srRaw): Sim = Llm0Rank.quiet {
        val sr = srRaw.trim()
        val base = AgenticSeedSelector.exactNameFirstSeeds(sr, g)
        val seed = if (screen == Screen.ALL) base.copy(frontendRelevant = true) else base
        fun score(expanded: Map<String, ExpansionStep>): List<ScoredFile> =
            RelevanceScorer(g, fileLimit = 30, minScore = minScore).scoreAndFilter(sr, expanded, seed).take(30)
        val expanded = LinkedHashMap(GraphExpander(g, DomainExtractor(g.files), DiscoveryConfig(maxHop = 3)).expand(seed, sr))
        val added = ArrayList<String>()
        val backendOnly = screen == Screen.WORDS_ALL && FrontendKeywordRule.isBackendOnly(sr)
        if (screen.topN > 0 && !base.frontendRelevant && !backendOnly) {
            fun isController(path: String) = g.files[path]?.fileType?.name in setOf("CONTROLLER", "REST_CONTROLLER")
            val candidates = if (screen == Screen.WORDS_ALL) expanded.keys.toList() else score(expanded).take(screen.topN).map { it.path }
            val controllers = (g.files.values.filter { it.className in seed.seedClasses }.map { it.path } + candidates)
                .filter { isController(it) }.toCollection(LinkedHashSet())
            val words = if (screen.srWords) srWords(body.trim(), g) else emptyList()
            for (r in g.resourceNodes) {
                if (r.type != ResourceType.VIEW && r.type != ResourceType.SCRIPT) continue
                val from = r.linkedTo.firstOrNull { it in controllers } ?: continue
                if (r.path in expanded || (screen.srWords && words.none { NameWordMatch.containsWord(pathInSource(r.path), it) })) continue
                expanded[r.path] = ExpansionStep(hop = 1, via = "LINKED_TO", from = from)
                added.add(r.path)
            }
        }
        // 근거 사슬(discovery)은 운영 경로의 rank()와 같은 방식으로 만든다
        val scored = score(expanded)
        val like = Llm0Rank.rank(g, sr, autoSeed = seed)
        val discovery = like.discovery.copy(
            relevantFiles = scored,
            metadata = like.discovery.metadata.copy(totalCandidates = expanded.size, filteredTo = scored.size, expansionTrace = expanded)
        )
        Sim(Llm0Rank.Ranked(seed, "auto", like.missingSeeds, expanded.size, scored, discovery, expanded), added)
    }

    @Test
    fun 화면_확장과_점수_기준_모의() {
        Assume.assumeTrue("-Dllm0.screen=true일 때만 실행", System.getProperty("llm0.screen") == "true")
        assertTrue("holdout을 읽으면 안 된다", !EvalScenarios.includeHoldout())
        val graphPaths = EvalScenarios.graphPaths()
        Assume.assumeTrue("평가 그래프 파일이 모두 있을 때만 실행", graphPaths.values.all { File(it).isFile })
        val graphs = HashMap<String, ProjectGraph>()
        val match = Llm0RankRunner()
        val seen = HashSet<String>()
        val scenarios = EvalScenarios.loadAll().filter { seen.add(it.graphKey + "|" + it.sr) && it.gtOrEmpty().any { gt -> gt.countsForRecall() } }

        // 1. 모두 끈 모의가 운영과 바이트 단위로 같은지 전부 먼저 본다. 하나라도 다르면 측정하지 않는다.
        for (sc in scenarios) {
            val g = graphs.getOrPut(sc.graphKey) { Llm0Rank.loadGraph(graphPaths.getValue(sc.graphKey)) }
            val prod = Llm0Rank.rank(g, sc.sr, autoSeed = AgenticSeedSelector.exactNameFirstSeeds(sc.sr.trim(), g))
            assertEquals("${sc.id}: 모두 끈 모의가 운영과 다르다", Llm0Rank.toJson("", g, sc.sr, prod, ""), Llm0Rank.toJson("", g, sc.sr, simulate(g, sc.sr, Screen.OFF, 55).ranked, ""))
        }

        // 2. 측정
        val rows = ArrayList<Map<String, Any?>>()
        for (sc in scenarios) {
            val g = graphs.getValue(sc.graphKey)
            val gts = sc.gtOrEmpty().filter { it.countsForRecall() }
            fun hits(list: List<String>) = gts.filter { gt -> list.any { match.exactMatch(gt, it) } }.map { it.label().substringAfterLast('/') }
            // 이름만 같은 다른 파일(js/mobile/ips_common.js)을 세지 않도록 정답 판정(완전 일치)을 거친 것만 센다
            fun confirmedHits(list: List<String>) = hits(list).filter { it in (confirmed[sc.id] ?: emptyList()) }
            val prod = simulate(g, sc.sr, Screen.OFF, 55).ranked.scored.map { it.path }
            for (screen in Screen.entries) for (min in listOf(55, 50, 45)) {
                val s = simulate(g, sc.sr, screen, min)
                val top = s.ranked.scored.map { it.path }
                val h30 = hits(top); val h10 = hits(top.take(10)); val p30 = hits(prod); val p10 = hits(prod.take(10))
                rows.add(linkedMapOf(
                    "id" to sc.id, "graph" to sc.graphKey, "screen" to screen.name, "label" to screen.label, "minScore" to min,
                    "gateOnInProd" to AgenticSeedSelector.exactNameFirstSeeds(sc.sr.trim(), g).frontendRelevant,
                    "required" to gts.size, "hit30" to h30.size, "hit10" to h10.size, "returned" to top.size,
                    "noise" to top.count { c -> gts.none { match.exactMatch(it, c) } },
                    "in30" to (h30 - p30.toSet()), "out30" to (p30 - h30.toSet()), "in10" to (h10 - p10.toSet()), "out10" to (p10 - h10.toSet()),
                    "confirmed30" to confirmedHits(top), "confirmed10" to confirmedHits(top.take(10)),
                    "mustNotAppear" to top.filter { c -> sc.mustNotAppearOrEmpty().any { match.exactMatch(it, c) } },
                    "addedScreens" to s.added.size, "newFiles" to (top - prod.toSet()), "goneFiles" to (prod - top.toSet())
                ))
            }
        }
        val out = File(System.getProperty("llm0.screenOut") ?: "build/llm0/screen")
        out.mkdirs()
        File(out, "screen_sim.json").writeText(
            GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create().toJson(linkedMapOf("schema" to "llm0-screen/1", "head" to Llm0Rank.headHash(), "scenarios" to scenarios.size, "rows" to rows)) + "\n", Charsets.UTF_8
        )
    }
}
