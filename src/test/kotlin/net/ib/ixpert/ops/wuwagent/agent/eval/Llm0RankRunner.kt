package net.ib.ixpert.ops.wuwagent.agent.eval

import com.google.gson.Gson
import com.google.gson.GsonBuilder
import net.ib.ixpert.ops.wuwagent.agent.ImpactReportBuilder
import net.ib.ixpert.ops.wuwagent.service.metagraph.consumer.discovery.AgenticSeedSelector
import net.ib.ixpert.ops.wuwagent.service.metagraph.consumer.discovery.DiscoveryConfig
import net.ib.ixpert.ops.wuwagent.service.metagraph.consumer.discovery.DiscoveryMetadata
import net.ib.ixpert.ops.wuwagent.service.metagraph.consumer.discovery.DiscoveryResult
import net.ib.ixpert.ops.wuwagent.service.metagraph.consumer.discovery.DomainDictionary
import net.ib.ixpert.ops.wuwagent.service.metagraph.consumer.discovery.DomainExtractor
import net.ib.ixpert.ops.wuwagent.service.metagraph.consumer.discovery.ExpansionStep
import net.ib.ixpert.ops.wuwagent.service.metagraph.consumer.discovery.FrontendKeywordRule
import net.ib.ixpert.ops.wuwagent.service.metagraph.consumer.discovery.GenericTranslationTokens
import net.ib.ixpert.ops.wuwagent.service.metagraph.consumer.discovery.GraphExpander
import net.ib.ixpert.ops.wuwagent.service.metagraph.consumer.discovery.RelevanceScorer
import net.ib.ixpert.ops.wuwagent.service.metagraph.consumer.discovery.ScoredFile
import net.ib.ixpert.ops.wuwagent.service.metagraph.consumer.discovery.SeedSelectionResult
import net.ib.ixpert.ops.wuwagent.service.metagraph.consumer.discovery.calculateInfrastructureThreshold
import net.ib.ixpert.ops.wuwagent.service.metagraph.model.FileNode
import net.ib.ixpert.ops.wuwagent.service.metagraph.model.ProjectGraph
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertTrue
import org.junit.Assume
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.PrintStream

/**
 * LLM 0회 후보 순위(docs/llm0_baseline.md): 메타그래프 JSON과 요구사항 문장만으로 운영과 같은 결정적 경로
 * (키워드 시드 AgenticSeedSelector.exactNameFirstSeeds → GraphExpander(maxHop 3) → RelevanceScorer(30개, minScore 55))를 돌려
 * 후보 순위와 근거 사슬을 JSON으로 남긴다. IDE(Project, PSI)와 LLM을 쓰지 않는다. 운영 코드는 바꾸지 않는다.
 *
 * 프로퍼티가 없으면 모든 시험이 Assume으로 건너뛴다(기준 실행의 결과를 바꾸지 않는다).
 *  - 순위 1건:  -Dllm0.graph=<project-graph.json> (-Dllm0.srFile=<UTF-8 텍스트> | -Dllm0.sr=<문장>) [-Dllm0.seeds=A,B] [-Dllm0.limit=30] [-Dllm0.out=<결과 JSON>]
 *  - 결정성:    위와 같은 프로퍼티로 같은 입력을 3회 돌려 결과 바이트가 같은지 본다.
 *  - 시나리오:  -Dllm0.measure=true [-Dllm0.measureOut=<폴더>] → 평가 시나리오(MeasureB83Test와 같은 집합)를 (a) 자동 시드 (b) 정답 클래스 시드
 *              (c) 진입점 정답 1개 시드로 재고, (d) (a)에서 놓친 필수 정답의 원인을 분류한다(summary.json의 misses).
 *              모의: -Dllm0.p1=3,5,10(공용 DEM 승급 중단), -Dllm0.s1=true(숫자가 든 식별자를 통째로 비교하는 시드. p1과 함께 주면 S1+P1도 잰다.
 *              S1c 모의와 운영 exactNameFirstSeeds의 바이트 비교도 여기서 한다). 측정의 auto 모드는 이전 값과 비교하려고 S1c 이전의 heuristicSeeds를 쓴다.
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

        class Ranked(
            val seed: SeedSelectionResult, val seedMode: String, val missingSeeds: List<String>, val expandedCount: Int,
            val scored: List<ScoredFile>, val discovery: DiscoveryResult, val expanded: Map<String, ExpansionStep>
        )

        /** 운영 heuristicSeeds의 영문 토큰 규칙. 숫자에서 끊긴다: aCMBTBAPC024DEM → aCMBTBAPC, DEM. */
        val TOKEN_CURRENT = Regex("[a-zA-Z]{3,}")
        /** S1: 숫자가 든 식별자를 통째로 한 토큰으로 본다: aCMBTBAPC024DEM. 숫자가 없는 낱말은 운영 규칙과 같다. */
        val TOKEN_S1 = Regex("[a-zA-Z][a-zA-Z0-9]{2,}")

        /**
         * S1 모의(운영 코드는 바꾸지 않는다): AgenticSeedSelector.heuristicSeeds를 옮겨 적고 영문 토큰 규칙만 [englishToken]으로 바꾼다.
         * [TOKEN_CURRENT]를 주면 결과가 운영과 같아야 한다(재현 확인용. measureScenarios가 시나리오마다 검사한다).
         */
        fun simulatedSeeds(srRaw: String, graph: ProjectGraph, englishToken: Regex): SeedSelectionResult {
            val sr = srRaw.trim()
            return simulate(sr, graph, englishToken.findAll(sr).map { it.value }.toList(), sr, emptyList())
        }

        /** SR에 나온 순서의 숫자 포함 식별자(3글자 이상)와, 클래스명·한글명(localName)이 그 식별자와 대소문자 무시로 완전 일치하는 노드의 클래스명. */
        fun digitIdentifiers(srRaw: String, graph: ProjectGraph): List<Pair<String, List<String>>> =
            Regex("(?<![a-zA-Z0-9_])[a-zA-Z][a-zA-Z0-9_]{2,}").findAll(srRaw).map { it.value }.filter { t -> t.any { it in '0'..'9' } }.distinct()
                .map { t -> t to graph.files.values.filter { it.className.equals(t, ignoreCase = true) || it.localName.equals(t, ignoreCase = true) }.map { it.className }.distinct() }
                .toList()

        /**
         * S1c 모의: 숫자 포함 식별자가 노드와 완전 일치하면 그 노드를 시드 맨 앞에 두고 그 식별자의 조각은 점수에서 뺀다(시드는 총 5개).
         * 일치하는 노드가 없는 식별자는 운영의 조각 방식 그대로다. 완전 일치가 하나도 없으면 결과가 운영과 같다(한글 근거 전용 2개 포함 최대 7개).
         */
        fun simulatedSeedsS1c(srRaw: String, graph: ProjectGraph): SeedSelectionResult {
            val sr = srRaw.trim()
            val matched = digitIdentifiers(sr, graph).filter { it.second.isNotEmpty() }
            if (matched.isEmpty()) return simulatedSeeds(sr, graph, TOKEN_CURRENT)
            val names = matched.map { it.first }.toSet()
            // 식별자 낱말 단위로 보면서 일치한 식별자는 건너뛰고 나머지만 운영 규칙으로 자른다
            val words = Regex("[a-zA-Z0-9_]+").findAll(sr).map { it.value }.filter { it !in names }.toList()
            return simulate(sr, graph, words.flatMap { w -> TOKEN_CURRENT.findAll(w).map { it.value }.toList() }, words.joinToString(" ") + " " + Regex("[가-힣]+").findAll(sr).joinToString(" ") { it.value },
                matched.flatMap { it.second }.distinct())
        }

        private fun simulate(sr: String, graph: ProjectGraph, direct: List<String>, batchText: String, exactFirst: List<String>): SeedSelectionResult = quiet {
            val stopWords = setOf("추가", "생성", "신규", "삭제", "제거", "수정", "변경", "기능", "항목", "목록", "조회", "화면", "출력", "관련", "처리", "동작", "적용", "로직", "기반", "부분")
            val korean = Regex("[가-힣]{2,}").findAll(sr).map { it.value }.filter { it !in stopWords }.toList()
            val dict = DomainDictionary.load(graph, domainNouns = true)
            val translated = korean.flatMap { dict.translate(it) }.filter { it.length >= 2 && !GenericTranslationTokens.isGeneric(it) }
                .filter { it.length >= 4 && it !in direct }.distinct()
            class Scored(val className: String, val score: Int, val layerRank: Int, val order: Int, val nameScore: Int, val directScore: Int)
            val scored = graph.files.values.mapIndexedNotNull { order, node ->
                val directScore = 4 * direct.distinct().count { node.className.contains(it, ignoreCase = true) }
                val translatedScore = 2 * translated.count { node.className.contains(it, ignoreCase = true) }
                val localScore = 3 * korean.distinct().count { t -> node.localName?.contains(t) == true }
                val commentScore = korean.distinct().count { t -> node.koreanComments.any { it.contains(t) } }
                val total = directScore + translatedScore + localScore + commentScore
                if (total > 0) Scored(node.className, total, AgenticSeedSelector.seedLayerRank(node.className), order, directScore + translatedScore, directScore) else null
            }
            val batchName = Regex("Batch|Runner|Job|Cli")
            val batchRequested = Regex("배치|batch|스케줄|job|runner", RegexOption.IGNORE_CASE).containsMatchIn(batchText)
            val nonBatch = scored.filter { !batchName.containsMatchIn(it.className) || it.directScore > 0 || batchRequested }
            val byScore = nonBatch.sortedWith(compareByDescending<Scored> { it.score }.thenBy { it.layerRank }.thenBy { it.order })
                .map { it.className }.distinct().take(5)
            val koreanOnly = nonBatch.filter { it.nameScore == 0 }.sortedBy { it.order }.map { it.className }.distinct().take(2)
            val scoredSeeds = (byScore + koreanOnly).distinct().ifEmpty { scored.sortedBy { it.order }.map { it.className }.distinct().take(5) }
            val seeds = if (exactFirst.isEmpty()) scoredSeeds else (exactFirst + scoredSeeds).distinct().take(5)
            val isFrontend = !FrontendKeywordRule.isBackendOnly(sr) &&
                (FrontendKeywordRule.isExplicitFrontend(sr) || seeds.any { it.endsWith("Controller") || it.endsWith("View") })
            // 토큰 규칙과 무관한 값(changeIntent, layerHint, reasoning, usedFallback)은 운영 결과를 그대로 쓴다
            AgenticSeedSelector.heuristicSeeds(sr, graph).copy(seedClasses = seeds, frontendRelevant = isFrontend)
        }

        fun rank(graph: ProjectGraph, srRaw: String, givenSeeds: List<String>? = null, limit: Int = 30, autoSeed: SeedSelectionResult? = null): Ranked = quiet {
            val sr = srRaw.trim()
            val auto = autoSeed ?: AgenticSeedSelector.heuristicSeeds(sr, graph)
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
            Ranked(seed, if (givenSeeds.isNullOrEmpty()) "auto" else "given", missing, expanded.size, scored, discovery, expanded)
        }

        /** block의 표준 출력을 버리지 않고 문자열로 돌려준다(진단용). */
        fun <T> captured(block: () -> T): Pair<T, String> {
            val old = System.out
            val buf = ByteArrayOutputStream()
            System.setOut(PrintStream(buf, true, "UTF-8"))
            try { return block() to buf.toString("UTF-8") } finally { System.setOut(old) }
        }

        /**
         * 확장 후보 전부의 점수와 순위(점수 하한·개수 제한 없이). 상위 30에서 빠진 후보가 점수 미달인지 개수 밖인지 가리는 진단용.
         * 두 번째 값: 클래스 이름 → 점수기의 항목별 분해 줄([SCORE-DIAG], RelevanceScorer가 출력).
         */
        fun scoreAll(graph: ProjectGraph, srRaw: String, r: Ranked): Pair<List<ScoredFile>, Map<String, String>> {
            val (list, out) = captured {
                RelevanceScorer(graph, fileLimit = Int.MAX_VALUE, minScore = Int.MIN_VALUE).scoreAndFilter(srRaw.trim(), r.expanded, r.seed)
            }
            val diag = LinkedHashMap<String, String>()
            for (line in out.lineSequence()) if (line.startsWith("[SCORE-DIAG] ")) {
                val rest = line.removePrefix("[SCORE-DIAG] ")
                diag[rest.substringBefore(' ')] = rest.substringAfter(' ')
            }
            return list to diag
        }

        /**
         * P1 모의(운영 코드는 바꾸지 않는다): RelevanceScorer의 "DEM/DQM → 호출 BIZ 2등급 승급"(RelevanceScorer.kt:446-462)을
         * 호출 BIZ가 [sharedBizThreshold]개를 넘는 공용 DEM에서는 하지 않았다고 보고 다시 정렬한다.
         *  - 승급 사실은 점수기 로그("Promoted caller BIZ X ... for protected DEM Y")로 정확히 찾는다.
         *  - 같은 BIZ가 시드 SVCImpl의 직접 의존이면(:482-498 승급 대상) 보호를 유지한다.
         *  - 정렬 기준은 운영과 같다(:545-549: 보호 등급 → 점수 내림 → hop → 시드 이름 낱말 일치 → riskScore). 보호를 푼 BIZ는 4등급.
         * [sharedBizThreshold]가 Int.MAX_VALUE면 아무것도 풀지 않으므로 결과가 운영 상위 [limit]과 같아야 한다(재현 확인용).
         */
        class P1Result(val top: List<ScoredFile>, val demoted: List<String>, val sharedDems: Int)

        fun rankP1(graph: ProjectGraph, srRaw: String, r: Ranked, sharedBizThreshold: Int, limit: Int = 30): P1Result {
            val (full, out) = captured {
                RelevanceScorer(graph, fileLimit = Int.MAX_VALUE, minScore = 55).scoreAndFilter(srRaw.trim(), r.expanded, r.seed)
            }
            val promo = Regex("CONTRACT PAIR: Promoted caller BIZ (\\S+) to Tier 2 for protected DEM (\\S+)")
            val demByBiz = LinkedHashMap<String, String>()
            for (m in promo.findAll(out)) demByBiz.putIfAbsent(m.groupValues[1], m.groupValues[2])
            fun bizCallers(demClass: String): Int {
                val dem = graph.files.values.firstOrNull { it.className == demClass } ?: return 0
                return dem.dependedBy.count { it.endsWith("BIZ.java") }
            }
            val seedSvcImplDeps = r.seed.seedClasses.filter { it.endsWith("SVCImpl") }
                .flatMap { c -> graph.files.values.filter { it.className == c }.flatMap { it.dependsOn } }.toSet()
            val demoted = ArrayList<String>()
            val adjusted = full.map { sf ->
                val dem = demByBiz[sf.className]
                if (sf.protectionReason == "Seed Direct Dependency" && dem != null && bizCallers(dem) > sharedBizThreshold && sf.path !in seedSvcImplDeps) {
                    demoted.add(sf.className)
                    sf.copy(isProtected = false, protectionReason = null)
                } else sf
            }
            fun tier(p: String?) = when (p) {
                "Seed Class", "Judge Pick", "Frontend Hint" -> 1
                "Seed Direct Dependency", "Resource Reverse Link" -> 2
                "Frontend Resource" -> 3
                else -> 4
            }
            fun tokens(path: String) = Regex("(?<=[a-z])(?=[A-Z])|(?<=[A-Z])(?=[A-Z][a-z])|[^a-zA-Z0-9]+")
                .split(path.substringAfterLast('/').substringBeforeLast('.')).map { it.lowercase() }.filter { it.length >= 2 }
            val seedTokens = adjusted.filter { tier(it.protectionReason) == 1 }.flatMap { tokens(it.path) }.toSet()
            val top = adjusted.sortedWith(compareBy<ScoredFile> { tier(it.protectionReason) }
                .thenByDescending { it.score }
                .thenBy { it.hopDistance }
                .thenByDescending { sf -> tokens(sf.path).count { it in seedTokens } }
                .thenBy { graph.files[it.path]?.riskAssessment?.riskScore ?: 0 })
                .take(limit)
            return P1Result(top, demoted, demByBiz.values.distinct().count { bizCallers(it) > sharedBizThreshold })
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
        val json = Llm0Rank.toJson(graphPath, graph, sr!!, Llm0Rank.rank(graph, sr, seedsFromProps(), limit, AgenticSeedSelector.exactNameFirstSeeds(sr.trim(), graph)), Llm0Rank.headHash())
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
            Llm0Rank.toJson(graphPath, g, sr!!, Llm0Rank.rank(g, sr, seeds, autoSeed = AgenticSeedSelector.exactNameFirstSeeds(sr.trim(), g)), head).toByteArray(Charsets.UTF_8)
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
    internal fun exactMatch(gt: EvalGt, candidate: String): Boolean {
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

    /** 정답이 가리키는 그래프 노드(완전 일치 기준). 이름이 같은 노드가 여럿이면 모두(경로순). */
    internal class GtNode(val path: String, val isResource: Boolean, val kind: String, val layer: String)

    internal fun resolveGt(g: ProjectGraph, gt: EvalGt): List<GtNode> =
        (g.files.values.filter { exactMatch(gt, it.path) }.map { GtNode(it.path, false, it.fileType.name, it.layer.name) } +
            g.resourceNodes.filter { exactMatch(gt, it.path) }.map { GtNode(it.path, true, it.type.name, it.layer) })
            .sortedBy { it.path }

    /** 진입점 우선순위: Controller → 화면(JSP·JS) → Service → 그 밖의 업무 계층 → 데이터 접근 → Mapper XML → 나머지. */
    private fun entryRank(n: GtNode): Int = when {
        !n.isResource && (n.kind == "CONTROLLER" || n.kind == "REST_CONTROLLER") -> 0
        n.isResource && (n.kind == "VIEW" || n.kind == "SCRIPT") -> 1
        !n.isResource && n.kind == "SERVICE" -> 2
        !n.isResource && (n.layer == "BUSINESS" || n.layer == "SERVICE" || n.kind == "BIZ") -> 3
        !n.isResource && (n.kind == "REPOSITORY" || n.kind == "MAPPER" || n.layer == "PERSISTENCE" || n.layer == "DATA") -> 4
        n.isResource && n.kind == "MYBATIS_MAPPER" -> 5
        else -> 6
    }

    /** 무방향 그래프 거리(의존·피의존·타입 참조·자원 연결). 시드 해소는 GraphExpander와 같다(클래스 이름 첫 일치, 자원은 파일 이름). */
    private fun distances(g: ProjectGraph, seeds: List<String>, limit: Int = 8): Map<String, Int> {
        val adj = HashMap<String, MutableSet<String>>()
        fun link(a: String, b: String) { adj.getOrPut(a) { LinkedHashSet() }.add(b); adj.getOrPut(b) { LinkedHashSet() }.add(a) }
        for (f in g.files.values) for (o in f.dependsOn + f.dependedBy + (f.usesTypes ?: emptyList()) + (f.usedByTypes ?: emptyList())) link(f.path, o)
        for (r in g.resourceNodes) for (o in r.linkedTo) link(r.path, o)
        val start = seeds.mapNotNull { s ->
            g.files.values.find { it.className == s }?.path ?: g.resourceNodes.find { it.path.substringAfterLast('/') == s || it.path == s }?.path
        }
        val dist = HashMap<String, Int>()
        var frontier = start.distinct()
        frontier.forEach { dist[it] = 0 }
        var d = 0
        while (frontier.isNotEmpty() && d < limit) {
            d++
            val next = ArrayList<String>()
            for (p in frontier) for (q in adj[p] ?: emptySet()) if (q !in dist) { dist[q] = d; next.add(q) }
            frontier = next
        }
        return dist
    }

    /**
     * 자동 시드에서 상위 30에 못 든 필수 정답의 원인 분류(완전 일치 기준).
     *  ① 그래프에 노드 없음  ② 확장으로 못 닿음(규칙 차단 / hop 초과 / 관계 없음)  ③ 후보였으나 점수로 잘림(점수 미달 / 30개 밖)
     *  ④ 자원(JSP·JS·XML) 연결 끊김(연결 0 / 연결된 Java 미도달 / 화면 확장 조건 불충족)
     */
    /** GraphExpander.isGodService와 같은 판정(하향 데이터 접근 의존 > 5). private이라 진단용으로 옮겨 적었다. */
    private fun isGodServiceLike(g: ProjectGraph, n: FileNode): Boolean {
        val isService = n.fileType.name == "SERVICE" || n.className.endsWith("ServiceImpl") || n.className.endsWith("Service")
        if (!isService) return false
        return n.dependsOn.count { p ->
            val d = g.files[p]
            if (d != null) d.fileType.name == "REPOSITORY" || d.fileType.name == "DATA_ACCESS" || d.className.endsWith("Dao") || d.className.endsWith("DaoImpl") ||
                d.className.endsWith("Mapper") || d.className.endsWith("DEM") || d.className.endsWith("DQM")
            else p.endsWith("Dao") || p.endsWith("Mapper") || p.endsWith("DEM") || p.endsWith("DQM")
        } > 5
    }

    /** 확장 결과에 든 이웃 중 정답 노드와 간선이 있는 것과, 그 간선에 걸리는 확장 조건 값(도메인·인프라·God Service). */
    private fun blockedNeighbors(g: ProjectGraph, r: Llm0Rank.Ranked, target: String): List<Map<String, Any?>> {
        val dx = DomainExtractor(g.files)
        val infraThreshold = calculateInfrastructureThreshold(g.files.values, 90, 3)
        val seedDomains = r.seed.seedClasses.mapNotNull { c -> g.files.values.find { it.className == c }?.let { dx.getDomain(it.path) } }.toSortedSet()
        val t = g.files[target] ?: return emptyList()
        val tInfra = t.dependedBy.size + (t.usedByTypes?.size ?: 0)
        return r.expanded.entries.sortedBy { it.key }.mapNotNull { (p, step) ->
            val v = g.files[p] ?: return@mapNotNull null
            val edges = buildList {
                if (target in v.dependsOn) add("DEPENDS_ON")
                if (target in v.dependedBy) add("DEPENDED_BY")
                if (target in (v.usesTypes ?: emptyList())) add("USES_TYPE")
                if (target in (v.usedByTypes ?: emptyList())) add("USED_BY_TYPE")
            }
            if (edges.isEmpty()) null else linkedMapOf(
                "neighbor" to p, "neighborType" to v.fileType.name, "neighborHop" to step.hop, "neighborVia" to step.via, "edges" to edges,
                "targetType" to t.fileType.name, "targetDomain" to dx.getDomain(target), "neighborDomain" to dx.getDomain(p), "seedDomains" to seedDomains,
                "targetInfra" to "$tInfra/$infraThreshold", "neighborGodService" to isGodServiceLike(g, v)
            )
        }
    }

    internal fun classifyMiss(g: ProjectGraph, sr: String, r: Llm0Rank.Ranked, all: List<ScoredFile>, diag: Map<String, String>, gt: EvalGt): Map<String, Any?> {
        val nodes = resolveGt(g, gt)
        val base = linkedMapOf<String, Any?>("gt" to (gt.path ?: gt.name))
        if (nodes.isEmpty()) return base + mapOf("category" to "1_NO_NODE", "detail" to "완전 일치 노드 없음")
        val inExpanded = nodes.filter { it.path in r.expanded }
        if (inExpanded.isNotEmpty()) {
            val n = inExpanded.first()
            val idx = all.indexOfFirst { it.path == n.path }
            val sf = all.getOrNull(idx)
            val step = r.expanded.getValue(n.path)
            val detail = when {
                sf == null -> "점수 단계에서 제외(점수 없음)"
                sf.score < 55 -> "점수 미달(${sf.score} < 55)"
                else -> "30개 밖(전체 ${idx + 1}위, 점수 ${sf.score})"
            }
            val cls = g.files[n.path]?.className
            return base + mapOf("category" to "3_CUT_BY_SCORE", "detail" to detail, "node" to n.path,
                "hop" to step.hop, "via" to step.via, "from" to step.from, "score" to sf?.score, "rankAll" to if (idx >= 0) idx + 1 else null,
                "protection" to sf?.protectionReason, "protectedAhead" to if (idx > 0) all.take(idx).count { it.isProtected } else 0,
                "scoreDiag" to cls?.let { diag[it] })
        }
        val dist = distances(g, r.seed.seedClasses)
        fun distOf(p: String) = dist[p]
        if (nodes.all { it.isResource }) {
            val n = nodes.first()
            val res = g.resourceNodes.first { it.path == n.path }
            val linkedReached = res.linkedTo.filter { it in r.expanded }
            val detail = when {
                res.linkedTo.isEmpty() -> "연결 0(linkedTo 없음, ${res.type})"
                linkedReached.isEmpty() -> "연결된 Java ${res.linkedTo.size}개 모두 미도달(${res.type})"
                else -> "연결된 Java 도달했으나 화면 확장 조건 불충족(${res.type}, frontendRelevant=${r.seed.frontendRelevant})"
            }
            return base + mapOf("category" to "4_RESOURCE_LINK", "detail" to detail, "node" to n.path, "distance" to distOf(n.path))
        }
        val java = nodes.filter { !it.isResource }.minByOrNull { distOf(it.path) ?: Int.MAX_VALUE }!!
        val d = distOf(java.path)
        val detail = when {
            d == null -> "관계 없음(시드와 8단계 안에 연결 없음)"
            d > 3 -> "hop 초과(거리 $d)"
            else -> "규칙 차단(거리 $d: 도메인 필터·계층 규칙·인프라 컷)"
        }
        return base + mapOf("category" to "2_NOT_REACHED", "detail" to detail, "node" to java.path, "kind" to java.kind, "distance" to d,
            "neighbors" to blockedNeighbors(g, r, java.path))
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
        val misses = mutableListOf<Map<String, Any?>>()
        val p1Thresholds = prop("llm0.p1")?.split(",")?.mapNotNull { it.trim().toIntOrNull() } ?: emptyList()
        val p1Mismatch = mutableListOf<String>()
        val s1 = prop("llm0.s1") == "true"
        val s1Mismatch = mutableListOf<String>()
        val s1cMismatch = mutableListOf<String>()
        for (sc in EvalScenarios.loadAll().filter { seen.add(it.graphKey + "|" + it.sr) }) {
            val gts = sc.gtOrEmpty().filter { it.countsForRecall() }
            if (gts.isEmpty()) continue
            val g = graphOf(sc.graphKey)
            // (c) 진입점 1개: 그래프에 노드가 있는 정답 중 entryRank가 가장 앞선 것(같으면 시나리오의 정답 순서)
            val entry = gts.mapIndexedNotNull { i, gt -> resolveGt(g, gt).minByOrNull { entryRank(it) }?.let { Triple(i, gt, it) } }
                .minWithOrNull(compareBy({ entryRank(it.third) }, { it.first }))
            for (mode in listOf("auto", "gt", "entry")) {
                if (mode == "entry" && entry == null) continue
                val seeds = when (mode) {
                    "gt" -> gts.map { seedNameOf(it) }
                    "entry" -> listOf(seedNameOf(entry!!.second))
                    else -> null
                }
                // entry 모드의 적중은 시드로 준 정답을 뺀 나머지 필수 정답만 센다(잡음은 모든 정답 기준)
                val targets = if (mode == "entry") gts.filter { it !== entry!!.second } else gts
                val r = Llm0Rank.rank(g, sc.sr, seeds)
                File(outDir, "${sc.id}_$mode.json").writeText(Llm0Rank.toJson(paths.getValue(sc.graphKey), g, sc.sr, r, head), Charsets.UTF_8)
                val paths30 = r.scored.map { it.path }
                val paths10 = paths30.take(10)
                fun hits(list: List<String>, m: (EvalGt, String) -> Boolean) = targets.count { gt -> list.any { m(gt, it) } }
                fun noise(m: (EvalGt, String) -> Boolean) = paths30.count { c -> gts.none { m(it, c) } }
                val exact: (EvalGt, String) -> Boolean = { gt, c -> exactMatch(gt, c) }
                val sub: (EvalGt, String) -> Boolean = { gt, c -> substringMatch(gt, c) }
                val b83: (EvalGt, String) -> Boolean = { gt, c -> b83Match(sc, gt, c) }
                rows.add(linkedMapOf(
                    "id" to sc.id, "graph" to sc.graphKey, "mode" to mode, "gtMatch" to sc.matchMode(), "required" to gts.size,
                    "targets" to targets.size,
                    "entry" to if (mode == "entry") linkedMapOf("gt" to (entry!!.second.path ?: entry.second.name), "node" to entry.third.path, "kind" to entry.third.kind) else null,
                    "seeds" to r.seed.seedClasses, "missingSeeds" to r.missingSeeds, "returned" to paths30.size,
                    "exact" to linkedMapOf("hit30" to hits(paths30, exact), "hit10" to hits(paths10, exact), "noise" to noise(exact)),
                    "substring" to linkedMapOf("hit30" to hits(paths30, sub), "hit10" to hits(paths10, sub), "noise" to noise(sub)),
                    "b83" to linkedMapOf("hit30" to hits(paths30, b83), "hit10" to hits(paths10, b83), "noise" to noise(b83))
                ))
                // P1 모의(-Dllm0.p1=3,5,10): 공용 DEM의 호출 BIZ 승급을 하지 않았을 때. 재현 확인(아무것도 풀지 않으면 운영 상위 30과 같음)을 함께 본다.
                if (p1Thresholds.isNotEmpty() && (mode == "auto" || mode == "entry")) {
                    val same = Llm0Rank.rankP1(g, sc.sr, r, Int.MAX_VALUE).top.map { it.path } == paths30
                    if (!same) p1Mismatch.add("${sc.id}_$mode")
                    for (t in p1Thresholds) {
                        val p = Llm0Rank.rankP1(g, sc.sr, r, t)
                        val p30 = p.top.map { it.path }
                        val p10 = p30.take(10)
                        rows.add(linkedMapOf(
                            "id" to sc.id, "graph" to sc.graphKey, "mode" to "${mode}_p1_$t", "gtMatch" to sc.matchMode(), "required" to gts.size,
                            "targets" to targets.size, "reproduces" to same, "demoted" to p.demoted.size, "sharedDems" to p.sharedDems, "returned" to p30.size,
                            "exact" to linkedMapOf(
                                "hit30" to targets.count { gt -> p30.any { exactMatch(gt, it) } },
                                "hit10" to targets.count { gt -> p10.any { exactMatch(gt, it) } },
                                "noise" to p30.count { c -> gts.none { exactMatch(it, c) } }
                            ),
                            "top30" to p30
                        ))
                    }
                }
                // S1 모의(-Dllm0.s1=true): 숫자가 든 식별자를 통째로 비교한 자동 시드. S1 단독과 S1+P1(임계값별)을 나눠 남긴다.
                if (s1 && mode == "auto") {
                    if (Llm0Rank.simulatedSeeds(sc.sr, g, Llm0Rank.TOKEN_CURRENT) != r.seed) s1Mismatch.add(sc.id)
                    val rs = Llm0Rank.rank(g, sc.sr, autoSeed = Llm0Rank.simulatedSeeds(sc.sr, g, Llm0Rank.TOKEN_S1))
                    val s30 = rs.scored.map { it.path }
                    if (Llm0Rank.rankP1(g, sc.sr, rs, Int.MAX_VALUE).top.map { it.path } != s30) p1Mismatch.add("${sc.id}_auto_s1")
                    fun s1Row(name: String, list: List<String>, extra: Map<String, Any?>, rs: Llm0Rank.Ranked) = rows.add(linkedMapOf<String, Any?>(
                        "id" to sc.id, "graph" to sc.graphKey, "mode" to name, "gtMatch" to sc.matchMode(), "required" to gts.size, "targets" to targets.size,
                        "seeds" to rs.seed.seedClasses, "seedsChanged" to (rs.seed.seedClasses != r.seed.seedClasses),
                        "frontendRelevant" to listOf(r.seed.frontendRelevant, rs.seed.frontendRelevant), "expanded" to rs.expandedCount, "returned" to list.size,
                        "exact" to linkedMapOf("hit30" to hits(list, exact), "hit10" to hits(list.take(10), exact), "noise" to list.count { c -> gts.none { exactMatch(it, c) } }),
                        "gtRanks" to gts.associate { gt -> (gt.path ?: gt.name) to (list.indexOfFirst { exactMatch(gt, it) } + 1) }, // 0 = 상위 30 밖
                        "top30" to list
                    ) + extra)
                    s1Row("auto_s1", s30, emptyMap(), rs)
                    for (t in p1Thresholds) Llm0Rank.rankP1(g, sc.sr, rs, t).let { p ->
                        s1Row("auto_s1_p1_$t", p.top.map { it.path }, mapOf("demoted" to p.demoted.size, "sharedDems" to p.sharedDems), rs)
                    }
                    // S1c: 완전 일치 노드 우선 + 없는 이름은 조각 방식 유지
                    val rc = Llm0Rank.rank(g, sc.sr, autoSeed = Llm0Rank.simulatedSeedsS1c(sc.sr, g))
                    File(outDir, "${sc.id}_s1c_sim.json").writeText(Llm0Rank.toJson(paths.getValue(sc.graphKey), g, sc.sr, rc, head), Charsets.UTF_8)
                    s1Row("auto_s1c", rc.scored.map { it.path }, mapOf("digitIdentifiers" to Llm0Rank.digitIdentifiers(sc.sr, g).toMap()), rc)
                    // 운영(탐색기 대체 경로)의 시드 선정으로 돌린 결과가 S1c 모의와 바이트 단위로 같아야 한다
                    val rp = Llm0Rank.rank(g, sc.sr, autoSeed = AgenticSeedSelector.exactNameFirstSeeds(sc.sr.trim(), g))
                    File(outDir, "${sc.id}_s1c_prod.json").writeText(Llm0Rank.toJson(paths.getValue(sc.graphKey), g, sc.sr, rp, head), Charsets.UTF_8)
                    s1Row("auto_prod", rp.scored.map { it.path }, emptyMap(), rp)
                    if (rp.seed != rc.seed || Llm0Rank.toJson("", g, sc.sr, rp, head) != Llm0Rank.toJson("", g, sc.sr, rc, head)) s1cMismatch.add(sc.id)
                }
                // (d) 자동 시드에서 놓친 필수 정답 분류
                if (mode == "auto") {
                    val (all, diag) = Llm0Rank.scoreAll(g, sc.sr, r)
                    for (gt in gts.filter { gt -> paths30.none { exactMatch(gt, it) } }) {
                        misses.add(linkedMapOf<String, Any?>("id" to sc.id, "graph" to sc.graphKey) + classifyMiss(g, sc.sr, r, all, diag, gt))
                    }
                }
            }
        }
        val gson = GsonBuilder().setPrettyPrinting().disableHtmlEscaping().serializeNulls().create()
        File(outDir, "summary.json").writeText(gson.toJson(linkedMapOf("schema" to "llm0-measure/2", "head" to head, "rows" to rows, "misses" to misses)) + "\n", Charsets.UTF_8)
        assertTrue("P1 모의가 운영 순위를 재현하지 못함: $p1Mismatch", p1Mismatch.isEmpty())
        assertTrue("S1 모의가 운영 시드 선정을 재현하지 못함(운영 토큰 규칙): $s1Mismatch", s1Mismatch.isEmpty())
        assertTrue("S1c 모의와 운영(exactNameFirstSeeds)의 결과가 다름: $s1cMismatch", s1cMismatch.isEmpty())
    }
}
