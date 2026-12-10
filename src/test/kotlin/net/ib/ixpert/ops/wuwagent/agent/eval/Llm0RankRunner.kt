package net.ib.ixpert.ops.wuwagent.agent.eval

import com.google.gson.Gson
import com.google.gson.GsonBuilder
import net.ib.ixpert.ops.wuwagent.agent.ImpactReportBuilder
import net.ib.ixpert.ops.wuwagent.service.metagraph.consumer.discovery.AgenticSeedSelector
import net.ib.ixpert.ops.wuwagent.service.metagraph.consumer.discovery.DiscoveryConfig
import net.ib.ixpert.ops.wuwagent.service.metagraph.consumer.discovery.DiscoveryMetadata
import net.ib.ixpert.ops.wuwagent.service.metagraph.consumer.discovery.DiscoveryResult
import net.ib.ixpert.ops.wuwagent.service.metagraph.consumer.discovery.DomainExtractor
import net.ib.ixpert.ops.wuwagent.service.metagraph.consumer.discovery.GraphExpander
import net.ib.ixpert.ops.wuwagent.service.metagraph.consumer.discovery.RelevanceScorer
import net.ib.ixpert.ops.wuwagent.service.metagraph.consumer.discovery.ScoredFile
import net.ib.ixpert.ops.wuwagent.service.metagraph.consumer.discovery.SeedSelectionResult
import net.ib.ixpert.ops.wuwagent.service.metagraph.model.ProjectGraph
import org.junit.Assert.assertArrayEquals
import org.junit.Assume
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.PrintStream

/**
 * LLM 0회 후보 순위(docs/llm0_baseline.md): 메타그래프 JSON과 요구사항 문장만으로 운영과 같은 결정적 경로
 * (키워드 시드 AgenticSeedSelector.heuristicSeeds → GraphExpander(maxHop 3) → RelevanceScorer(30개, minScore 55))를 돌려
 * 후보 순위와 근거 사슬을 JSON으로 남긴다. IDE(Project, PSI)와 LLM을 쓰지 않는다. 운영 코드는 바꾸지 않는다.
 *
 * 프로퍼티가 없으면 모든 시험이 Assume으로 건너뛴다(기준 실행의 결과를 바꾸지 않는다).
 *  - 순위 1건:  -Dllm0.graph=<project-graph.json> (-Dllm0.srFile=<UTF-8 텍스트> | -Dllm0.sr=<문장>) [-Dllm0.seeds=A,B] [-Dllm0.limit=30] [-Dllm0.out=<결과 JSON>]
 *  - 결정성:    위와 같은 프로퍼티로 같은 입력을 3회 돌려 결과 바이트가 같은지 본다.
 *  - 시나리오:  -Dllm0.measure=true [-Dllm0.measureOut=<폴더>] → 평가 시나리오(MeasureB83Test와 같은 집합)를 (a) 자동 시드 (b) 정답 클래스 시드로 잰다.
 */
class Llm0RankRunner {

    object Llm0Rank {
        const val SCHEMA = "llm0-rank/1"
        private val gson: Gson = GsonBuilder().setPrettyPrinting().disableHtmlEscaping().serializeNulls().create()

        fun loadGraph(path: String): ProjectGraph =
            Gson().fromJson(File(path).readText(Charsets.UTF_8), ProjectGraph::class.java).normalizeLegacyCollections()

        fun headHash(): String = try {
            val p = ProcessBuilder("git", "rev-parse", "HEAD").redirectErrorStream(true).start()
            val out = p.inputStream.bufferedReader().readText().trim()
            if (p.waitFor() == 0 && out.matches(Regex("[0-9a-f]{40}"))) out else "unknown"
        } catch (e: Exception) { "unknown" }

        /** 운영 코드의 진단 println을 이 블록 안에서만 버린다. */
        fun <T> quiet(block: () -> T): T {
            val old = System.out
            System.setOut(PrintStream(ByteArrayOutputStream(), true, "UTF-8"))
            try { return block() } finally { System.setOut(old) }
        }

        class Ranked(val seed: SeedSelectionResult, val seedMode: String, val missingSeeds: List<String>, val expandedCount: Int, val scored: List<ScoredFile>, val discovery: DiscoveryResult)

        fun rank(graph: ProjectGraph, srRaw: String, givenSeeds: List<String>? = null, limit: Int = 30): Ranked = quiet {
            val sr = srRaw.trim()
            val auto = AgenticSeedSelector.heuristicSeeds(sr, graph)
            val seed = if (givenSeeds.isNullOrEmpty()) auto
                else auto.copy(seedClasses = givenSeeds.distinct(), reasoning = "지정 시드(llm0.seeds 또는 정답 클래스)", usedFallback = false)
            val known = graph.files.values.map { it.className }.toSet() + graph.resourceNodes.map { it.path.substringAfterLast('/') }.toSet()
            val missing = seed.seedClasses.filter { it !in known }
            val expanded = GraphExpander(graph, DomainExtractor(graph.files), DiscoveryConfig(maxHop = 3)).expand(seed, sr)
            val scored = RelevanceScorer(graph, fileLimit = limit, minScore = 55).scoreAndFilter(sr, expanded, seed).take(limit)
            val discovery = DiscoveryResult(
                relevantFiles = scored, suggestedNewFiles = emptyList(),
                metadata = DiscoveryMetadata(
                    seedClasses = seed.seedClasses, changeIntent = seed.changeIntent, layerHint = seed.layerHint,
                    frontendRelevant = seed.frontendRelevant, totalCandidates = expanded.size, filteredTo = scored.size,
                    llmTokensUsed = 0, expansionTrace = expanded, reasoning = seed.reasoning, usedFallback = seed.usedFallback
                )
            )
            Ranked(seed, if (givenSeeds.isNullOrEmpty()) "auto" else "given", missing, expanded.size, scored, discovery)
        }

        /** 시드마다 요구사항의 어떤 낱말이 이름·한글명·주석에 닿았는지(참고용 재계산. 선정 점수 자체는 heuristicSeeds가 정한다). */
        private fun seedBasis(graph: ProjectGraph, sr: String, seeds: List<String>): List<Map<String, Any?>> {
            val english = Regex("[a-zA-Z]{3,}").findAll(sr).map { it.value }.distinct().toList()
            val korean = Regex("[가-힣]{2,}").findAll(sr).map { it.value }.distinct().toList()
            return seeds.map { name ->
                val node = graph.files.values.firstOrNull { it.className == name }
                if (node == null) linkedMapOf("className" to name, "inGraph" to graph.resourceNodes.any { it.path.substringAfterLast('/') == name })
                else linkedMapOf(
                    "className" to name,
                    "path" to node.path,
                    "englishInName" to english.filter { node.className.contains(it, ignoreCase = true) },
                    "koreanInLocalName" to korean.filter { node.localName?.contains(it) == true },
                    "koreanInComments" to korean.filter { t -> (node.koreanComments ?: emptyList()).any { it.contains(t) } }
                )
            }
        }

        fun toJson(graphPath: String, graph: ProjectGraph, srRaw: String, r: Ranked, head: String): String {
            val sr = srRaw.trim()
            val candidates = r.scored.mapIndexed { i, f ->
                val ev = ImpactReportBuilder.evidence(f.path, r.discovery)
                linkedMapOf<String, Any?>(
                    "rank" to i + 1,
                    "path" to f.path,
                    "className" to f.className,
                    "layer" to f.layer,
                    "score" to f.score,
                    "via" to f.discoveryReason,
                    "hop" to f.hopDistance,
                    "from" to f.fromPath,
                    "protected" to f.isProtected,
                    "protectionReason" to f.protectionReason,
                    "chainFromSeed" to (ev?.isSeed ?: false),
                    "chain" to (ev?.chain ?: emptyList()).map { linkedMapOf("from" to it.from, "relation" to it.relation, "to" to it.to) }
                )
            }
            val byLayer = r.scored.groupingBy { it.layer }.eachCount().toSortedMap()
            val root = linkedMapOf<String, Any?>(
                "schema" to SCHEMA,
                "head" to head,
                "graph" to linkedMapOf(
                    "path" to graphPath.replace('\\', '/'),
                    "generatedAt" to graph.generatedAt,
                    "frameworkType" to graph.frameworkType.name,
                    "files" to graph.files.size,
                    "resources" to graph.resourceNodes.size
                ),
                "sr" to sr,
                "seeds" to linkedMapOf(
                    "mode" to r.seedMode,
                    "classes" to r.seed.seedClasses,
                    "missingInGraph" to r.missingSeeds,
                    "reasoning" to r.seed.reasoning,
                    "usedFallback" to r.seed.usedFallback,
                    "changeIntent" to r.seed.changeIntent.name,
                    "frontendRelevant" to r.seed.frontendRelevant,
                    "basis" to seedBasis(graph, sr, r.seed.seedClasses)
                ),
                "candidates" to candidates,
                "totals" to linkedMapOf(
                    "expanded" to r.expandedCount,
                    "returned" to r.scored.size,
                    "protected" to r.scored.count { it.isProtected },
                    "byLayer" to byLayer
                )
            )
            return gson.toJson(root) + "\n"
        }
    }

    private fun prop(name: String): String? = System.getProperty(name)?.takeIf { it.isNotBlank() }

    private fun srFromProps(): String? = prop("llm0.srFile")?.let { File(it).readText(Charsets.UTF_8) } ?: prop("llm0.sr")

    private fun seedsFromProps(): List<String>? = prop("llm0.seeds")?.split(",")?.map { it.trim() }?.filter { it.isNotEmpty() }

    @Test
    fun rankOne() {
        val graphPath = prop("llm0.graph")
        val sr = srFromProps()
        Assume.assumeTrue("-Dllm0.graph와 -Dllm0.sr(또는 -Dllm0.srFile)가 있을 때만 실행", graphPath != null && sr != null)
        val graph = Llm0Rank.loadGraph(graphPath!!)
        val limit = prop("llm0.limit")?.toIntOrNull() ?: 30
        val json = Llm0Rank.toJson(graphPath, graph, sr!!, Llm0Rank.rank(graph, sr, seedsFromProps(), limit), Llm0Rank.headHash())
        val out = File(prop("llm0.out") ?: "build/llm0/rank.json")
        out.parentFile?.mkdirs()
        out.writeText(json, Charsets.UTF_8)
    }

    @Test
    fun sameInputThreeTimesGivesIdenticalBytes() {
        val graphPath = prop("llm0.graph")
        val sr = srFromProps()
        Assume.assumeTrue("-Dllm0.graph와 -Dllm0.sr(또는 -Dllm0.srFile)가 있을 때만 실행", graphPath != null && sr != null)
        val head = Llm0Rank.headHash()
        val seeds = seedsFromProps()
        val runs = (1..3).map {
            // 매번 그래프를 새로 읽어 객체 재사용으로 같아지는 경우를 배제한다
            val g = Llm0Rank.loadGraph(graphPath!!)
            Llm0Rank.toJson(graphPath, g, sr!!, Llm0Rank.rank(g, sr, seeds), head).toByteArray(Charsets.UTF_8)
        }
        assertArrayEquals("1회와 2회 결과가 다르다", runs[0], runs[1])
        assertArrayEquals("1회와 3회 결과가 다르다", runs[0], runs[2])
    }

    // ── 평가 시나리오 측정(MeasureB83Test.d_comment_variants와 같은 집합: 기본 loadAll, 그래프+문장 중복 제거, 필수 정답이 있는 것) ──

    private fun norm(p: String) = p.replace('\\', '/')

    /**
     * 경로 완전 일치(경로 구분자 경계 기준): 정답(path, 없으면 name. 앞의 '/'는 뗀다)이 후보 경로와 같거나 '/정답'으로 끝나면 적중.
     * 확장자 없는 이름 정답(예: SurveyDao)은 파일 이름의 확장자를 뗀 값과 정확히 같아야 한다. 부분 문자열(SurveyDao ⊂ SurveyDaoImpl)은 적중이 아니다.
     */
    private fun exactMatch(gt: EvalGt, candidate: String): Boolean {
        val c = norm(candidate)
        val g = norm(gt.path ?: gt.name ?: return false).trimStart('/')
        if (g.isEmpty()) return false
        if (c == g || c.endsWith("/$g")) return true
        return !g.contains('/') && !g.contains('.') && c.substringAfterLast('/').substringBeforeLast('.') == g
    }

    /** 부분 문자열: 경로가 정답 이름(없으면 정답 경로)을 대소문자 무시하고 포함. */
    private fun substringMatch(gt: EvalGt, candidate: String): Boolean = candidate.contains(gt.name ?: gt.path ?: "\u0000", ignoreCase = true)

    /** MeasureB83Test와 같은 판정: harness-contains는 포함, 그 밖은 경로 끝 일치. 11/18 값 재현용. */
    private fun b83Match(sc: EvalScenario, gt: EvalGt, candidate: String): Boolean =
        if (sc.matchMode() == "harness-contains") candidate.contains(gt.name ?: gt.path ?: "", ignoreCase = true)
        else norm(candidate).endsWith(norm(gt.path ?: ""))

    /** 정답 파일의 시드 이름: Java/Kotlin은 클래스 이름(확장자 제외), 그 밖(XML, JSP, JS)은 파일 이름(GraphExpander가 자원 시드를 파일 이름으로 찾는다). */
    private fun seedNameOf(gt: EvalGt): String {
        val file = norm(gt.path ?: gt.name ?: "").substringAfterLast('/')
        return if (file.endsWith(".java") || file.endsWith(".kt")) file.substringBeforeLast('.') else file
    }

    @Test
    fun measureScenarios() {
        Assume.assumeTrue("-Dllm0.measure=true일 때만 실행", prop("llm0.measure") == "true")
        val paths = EvalScenarios.graphPaths()
        Assume.assumeTrue("평가 그래프 파일이 모두 있을 때만 실행", paths.values.all { File(it).isFile })
        val graphs = HashMap<String, ProjectGraph>()
        fun graphOf(key: String) = graphs.getOrPut(key) { Llm0Rank.loadGraph(paths.getValue(key)) }
        val head = Llm0Rank.headHash()
        val outDir = File(prop("llm0.measureOut") ?: "build/llm0/measure")
        outDir.mkdirs()
        val seen = HashSet<String>()
        val rows = mutableListOf<Map<String, Any?>>()
        for (sc in EvalScenarios.loadAll().filter { seen.add(it.graphKey + "|" + it.sr) }) {
            val gts = sc.gtOrEmpty().filter { it.countsForRecall() }
            if (gts.isEmpty()) continue
            val g = graphOf(sc.graphKey)
            for (mode in listOf("auto", "gt")) {
                val seeds = if (mode == "gt") gts.map { seedNameOf(it) } else null
                val r = Llm0Rank.rank(g, sc.sr, seeds)
                File(outDir, "${sc.id}_$mode.json").writeText(Llm0Rank.toJson(paths.getValue(sc.graphKey), g, sc.sr, r, head), Charsets.UTF_8)
                val paths30 = r.scored.map { it.path }
                val paths10 = paths30.take(10)
                fun hits(list: List<String>, m: (EvalGt, String) -> Boolean) = gts.count { gt -> list.any { m(gt, it) } }
                fun noise(m: (EvalGt, String) -> Boolean) = paths30.count { c -> gts.none { m(it, c) } }
                val exact: (EvalGt, String) -> Boolean = { gt, c -> exactMatch(gt, c) }
                val sub: (EvalGt, String) -> Boolean = { gt, c -> substringMatch(gt, c) }
                val b83: (EvalGt, String) -> Boolean = { gt, c -> b83Match(sc, gt, c) }
                rows.add(linkedMapOf(
                    "id" to sc.id, "graph" to sc.graphKey, "mode" to mode, "gtMatch" to sc.matchMode(), "required" to gts.size,
                    "seeds" to r.seed.seedClasses, "missingSeeds" to r.missingSeeds, "returned" to paths30.size,
                    "exact" to linkedMapOf("hit30" to hits(paths30, exact), "hit10" to hits(paths10, exact), "noise" to noise(exact)),
                    "substring" to linkedMapOf("hit30" to hits(paths30, sub), "hit10" to hits(paths10, sub), "noise" to noise(sub)),
                    "b83" to linkedMapOf("hit30" to hits(paths30, b83), "hit10" to hits(paths10, b83), "noise" to noise(b83))
                ))
            }
        }
        val gson = GsonBuilder().setPrettyPrinting().disableHtmlEscaping().serializeNulls().create()
        File(outDir, "summary.json").writeText(gson.toJson(linkedMapOf("schema" to "llm0-measure/1", "head" to head, "rows" to rows)) + "\n", Charsets.UTF_8)
    }
}
