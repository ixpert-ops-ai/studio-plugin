package net.ib.ixpert.ops.wuwagent.agent.eval

import com.google.gson.Gson
import com.google.gson.GsonBuilder
import com.google.gson.JsonParser
import com.google.gson.reflect.TypeToken
import kotlinx.coroutines.runBlocking
import net.ib.ixpert.ops.wuwagent.agent.AnalysisSessionMemory
import net.ib.ixpert.ops.wuwagent.agent.RequirementAnalysisPipeline
import net.ib.ixpert.ops.wuwagent.agent.RequirementAnalysisResult
import net.ib.ixpert.ops.wuwagent.agent.clarify.AnalyzeInputResolver
import net.ib.ixpert.ops.wuwagent.agent.eval.Llm0RankRunner.Llm0Rank
import net.ib.ixpert.ops.wuwagent.client.LLMClient
import net.ib.ixpert.ops.wuwagent.client.OpenAIClient
import net.ib.ixpert.ops.wuwagent.model.ChatCompletionResponse
import net.ib.ixpert.ops.wuwagent.model.ChatMessage
import net.ib.ixpert.ops.wuwagent.model.ToolDefinition
import net.ib.ixpert.ops.wuwagent.service.metagraph.consumer.discovery.AgenticSeedSelector
import net.ib.ixpert.ops.wuwagent.service.metagraph.consumer.discovery.ChangeIntent
import net.ib.ixpert.ops.wuwagent.service.metagraph.consumer.discovery.FrontendKeywordRule
import net.ib.ixpert.ops.wuwagent.service.metagraph.consumer.discovery.SeedSelectionResult
import net.ib.ixpert.ops.wuwagent.service.metagraph.model.ProjectGraph
import net.ib.ixpert.ops.wuwagent.setting.SettingsState
import org.junit.Assume
import org.junit.Test
import java.io.File
import java.io.PrintStream

/**
 * 이력 커밋의 메시지 원문을 /clarify 없이 분석 파이프라인에 넣어 LLM 탐색기와 검증기의 결과를 기록한다(docs/llm0_baseline.md 23절).
 * 판정과 단언은 하지 않는다. LLM 응답 원문은 -Dhist.liveDump 폴더에만 남기고 저장소에 두지 않는다.
 *
 * 실행: -DrunLiveLlmTests=true -Dhist.liveList=<입력 JSON> -Dhist.liveOut=<결과 JSON> -Dhist.liveDump=<원문 폴더> [-Dhist.model=<모델>]
 * 입력: [{hash, message, graph, gt:[경로], runs}]. 모델 속성이 없으면 기존 평가 모델([LiveEvalTest.MODEL])이다.
 */
class HistoryLiveTest {

    private class Item(val hash: String, val message: String, val graph: String, val gt: List<String>, val runs: Int)

    /** 탐색기가 쓰는 메시지 목록(턴마다 같은 목록에 덧붙는다)을 잡아 두고, 스키마 호출까지 그대로 넘긴다. */
    private class Recorder(private val metered: MeteredLlmClient) : LLMClient by metered {
        var explorer: List<ChatMessage>? = null

        override fun chatWithTools(
            systemPrompt: String, messages: List<ChatMessage>, maxTokens: Int?, tools: List<ToolDefinition>?, toolChoice: Any?, temperature: Double?
        ): ChatCompletionResponse? {
            if (tools?.any { it.function.name == "confirm_final_seeds" } == true) explorer = messages
            return metered.chatWithTools(systemPrompt, messages, maxTokens, tools, toolChoice, temperature)
        }
    }

    /** 탐색기의 화면 판정(AgenticSeedSelector.isFrontendByStructure)과 같은 조건. 결과가 실제 후보와 같은지 실행마다 확인한다. */
    private fun frontendByStructure(g: ProjectGraph, seeds: List<String>): Boolean = seeds.any { seed ->
        val f = g.files.values.find { it.className.equals(seed, ignoreCase = true) || it.path.endsWith("/$seed.java") || it.path.endsWith("/$seed.kt") }
        val controller = f?.let { it.fileType.name == "CONTROLLER" || it.fileType.name == "REST_CONTROLLER" || it.className.endsWith("Controller") }
            ?: (seed.endsWith("Controller") || seed.endsWith("View") || seed.endsWith("Page"))
        controller || g.resourceNodes.any {
            it.path.contains(seed) && (it.type.name == "VIEW" || it.type.name == "SCRIPT" || it.path.endsWith(".jsp") || it.path.endsWith(".vue") || it.path.endsWith(".js"))
        }
    }

    private class Search(val query: String, val hint: String?, val results: Int?, val note: String?)

    /** 도구 호출과 그 결과 메시지를 짝지어 검색어별 결과 수를 센다. */
    private fun searches(messages: List<ChatMessage>): List<Search> {
        val results = messages.filter { it.role == "tool" }.associate { it.toolCallId to it.content.orEmpty() }
        return messages.flatMap { it.toolCalls.orEmpty() }.filter { it.function.name == "search_graph_nodes" }.map { call ->
            val args = try { JsonParser.parseString(call.function.arguments).asJsonObject } catch (_: Exception) { null }
            val query = args?.get("query")?.takeIf { it.isJsonPrimitive }?.asString ?: "(인자 해석 실패)"
            val hint = args?.get("domain_hint")?.takeIf { it.isJsonPrimitive }?.asString
            val res = try { JsonParser.parseString(results[call.id] ?: "null") } catch (_: Exception) { null }
            when {
                res == null || res.isJsonNull -> Search(query, hint, null, "결과 없음(응답 뒤 실행되지 않음)")
                res.isJsonArray -> Search(query, hint, res.asJsonArray.size(), null)
                res.asJsonObject.has("searchResults") -> Search(query, hint, res.asJsonObject.getAsJsonArray("searchResults").size(), null)
                else -> Search(query, hint, null, "중복 검색")
            }
        }
    }

    private fun confirmedSeeds(messages: List<ChatMessage>): List<String> =
        messages.flatMap { it.toolCalls.orEmpty() }.lastOrNull { it.function.name == "confirm_final_seeds" }?.let { call ->
            try { JsonParser.parseString(call.function.arguments).asJsonObject.getAsJsonArray("seed_classes")?.map { it.asString } } catch (_: Exception) { null }
        }.orEmpty()

    private fun runOnce(item: Item, run: Int, attempt: Int, g: ProjectGraph, metered: MeteredLlmClient, proxy: UsageProxy, dump: File): Pair<Map<String, Any?>, Boolean> {
        metered.reset(); metered.phase = "analyze"
        proxy.phase = "analyze"; proxy.scenarioId = item.hash + (if (attempt > 1) "_retry" else ""); proxy.run = run
        AnalysisSessionMemory.reset(); RequirementAnalysisPipeline.lastResult = null
        val client = Recorder(metered)
        val sr = item.message
        val input = AnalyzeInputResolver.resolve(rawInput = sr, inMemoryIntent = null)
        val firstCall = proxy.calls.size
        val log = File(dump, "${item.hash}_run${run}_try$attempt.log")
        val old = System.out
        val t0 = System.currentTimeMillis()
        var error: String? = null
        val result: RequirementAnalysisResult? = PrintStream(log.outputStream().buffered(), true, "UTF-8").use { ps ->
            System.setOut(ps)
            try {
                runBlocking {
                    RequirementAnalysisPipeline(client).analyze(primaryReq = input.effectiveRequirement, projectGraph = g, clarifyIntent = null, analyzeInput = input) { }
                }
            } catch (e: Throwable) {
                error = e.javaClass.simpleName + ": " + e.message.orEmpty().take(200); null
            } finally { System.setOut(old) }
        }
        val ms = System.currentTimeMillis() - t0
        proxy.awaitIdle(60_000)
        val out = log.readText(Charsets.UTF_8)
        val messages = client.explorer.orEmpty()

        val confirmed = confirmedSeeds(messages)
        val guard2 = Regex("Guard 2: .*?: \\[(.*)]").find(out)?.groupValues?.get(1)?.split(", ").orEmpty()
        val route = when {
            confirmed.isNotEmpty() -> "LLM 확정"
            guard2.isNotEmpty() -> "가드 2(검색 상위 자동 채택)"
            else -> "대체 경로"
        }
        val calls = proxy.calls.drop(firstCall)
        val explorerCalls = calls.filter { it.stage.contains("시드 선정") }
        val verifierCalls = calls.filter { it.stage.contains("Stage3") }
        val stopReason = when {
            confirmed.isNotEmpty() -> null
            out.contains("Error calling LLM") -> "호출 예외"
            out.contains("[EmptyResponse]") -> "빈 응답"
            out.contains("No response from LLM") -> "응답 없음"
            out.contains("LLM finished without tool calls") -> "도구 호출 없이 끝냄"
            else -> "턴 10회를 모두 씀"
        }
        val badVerifier = verifierCalls.lastOrNull()?.let { c -> (c.httpStatus ?: 0) !in 200..299 || (c.responseChars ?: 0) == 0 || (c.contentChars ?: 0) + (c.toolArgChars ?: 0) == 0 } ?: false
        val serverError = stopReason in setOf("호출 예외", "빈 응답", "응답 없음") || badVerifier || error != null || metered.records.lastOrNull()?.outcome in setOf("timeout", "exception")

        // 검증기에 보낸 후보: 파이프라인이 찍는 목록 그대로(신규 제안 포함)
        val candidates = out.substringAfter("=== Stage 3 Candidates ===", "").substringBefore("==========================").lines().map { it.trim() }.filter { it.isNotEmpty() }

        // 확장 결과: 같은 시드로 운영의 확장·점수 코드를 다시 부른다
        val srTrim = sr.trim()
        val seeds = if (confirmed.isNotEmpty()) confirmed else guard2
        val seedResult = if (seeds.isEmpty()) AgenticSeedSelector.exactNameFirstSeeds(srTrim, g) else SeedSelectionResult(
            seedClasses = seeds, changeIntent = ChangeIntent.MODIFY, layerHint = listOf("SERVICE", "BIZ", "PRESENTATION"),
            frontendRelevant = !FrontendKeywordRule.isBackendOnly(srTrim) && (FrontendKeywordRule.isExplicitFrontend(srTrim) || frontendByStructure(g, seeds)),
            reasoning = "재계산", judgePicks = seeds, rawCandidates = seeds
        )
        val ranked = Llm0Rank.rank(g, sr, autoSeed = seedResult)
        val inGraph = g.files.keys + g.resourceNodes.map { it.path }
        val replayMatches = ranked.scored.map { it.path } == candidates.filter { it in inGraph }

        val runner = Llm0RankRunner()
        fun hits(paths: Collection<String>) = item.gt.filter { gt -> paths.any { runner.exactMatch(EvalGt(path = gt), it) } }
        val finals = result?.targetFiles.orEmpty().map { it.path }
        val seedPaths = g.files.values.filter { n -> seedResult.seedClasses.any { it.equals(n.className, ignoreCase = true) } }.map { it.path } +
            g.resourceNodes.map { it.path }.filter { p -> seedResult.seedClasses.any { it == p.substringAfterLast('/') } }
        val seedHits = hits(seedPaths)
        val expandedHits = hits(ranked.expanded.keys)
        val candidateHits = hits(candidates)
        val finalHits = hits(finals)
        val stages = item.gt.associateWith { gt ->
            when (gt) {
                in finalHits -> "유지"
                in candidateHits -> "검증기가 제거"
                in expandedHits -> "상위 30 밖"
                else -> if (seedHits.isNotEmpty()) "확장에서 빠짐" else "탐색기가 못 찾음"
            }
        }
        val removed = result?.removedCandidates.orEmpty()
        val row = linkedMapOf(
            "hash" to item.hash, "run" to run, "attempt" to attempt, "ms" to ms, "error" to error, "serverError" to serverError,
            "route" to route, "stopReason" to stopReason, "turns" to explorerCalls.size,
            "searches" to searches(messages), "tools" to messages.flatMap { it.toolCalls.orEmpty() }.groupingBy { it.function.name }.eachCount(),
            "seeds" to seedResult.seedClasses, "seedsNotInGraph" to ranked.missingSeeds, "seedHits" to seedHits,
            "gt" to item.gt, "candidates" to candidates.size, "candidateHits" to candidateHits, "replayMatches" to replayMatches,
            "expanded" to ranked.expandedCount, "expandedHits" to expandedHits,
            "final" to finals, "finalHits" to finalHits, "finalNoise" to finals.count { p -> item.gt.none { runner.exactMatch(EvalGt(path = it), p) } },
            "stages" to stages,
            "removedGt" to item.gt.filter { stages[it] == "검증기가 제거" }.map { gt ->
                val r = removed.firstOrNull { runner.exactMatch(EvalGt(path = gt), it.path) }
                mapOf("path" to gt, "source" to r?.source?.name, "rank" to r?.stageRank, "reason" to r?.reason)
            },
            "verifierFallback" to Regex("대체 경로=(true|false)").findAll(out).lastOrNull()?.groupValues?.get(1),
            "calls" to calls.map { c -> linkedMapOf("stage" to c.stage, "status" to c.httpStatus, "finish" to c.finishReason, "ms" to c.totalMs, "requestChars" to c.requestChars,
                "promptTokens" to c.promptTokens, "completionTokens" to c.completionTokens, "chunks" to c.sseChunks, "usage" to c.usageNote) }
        )
        return row to serverError
    }

    @Test
    fun 이력_커밋_LLM_실행() {
        Assume.assumeTrue("-DrunLiveLlmTests=true일 때만 실행", System.getProperty("runLiveLlmTests") == "true")
        val listFile = System.getProperty("hist.liveList")
        Assume.assumeTrue("-Dhist.liveList가 있을 때만 실행", !listFile.isNullOrBlank())
        val out = File(requireNotNull(System.getProperty("hist.liveOut")) { "-Dhist.liveOut이 필요하다" })
        val dump = File(requireNotNull(System.getProperty("hist.liveDump")) { "-Dhist.liveDump가 필요하다" }).apply { mkdirs() }
        val model = System.getProperty("hist.model")?.takeIf { it.isNotBlank() } ?: LiveEvalTest.MODEL
        val server = EvalServerCheck.check(LiveEvalTest.SERVER, model)
        println("[HIST] ${server.message}")
        Assume.assumeTrue("실행하지 않음: ${server.message}", server.modelListed)

        val items: List<Item> = Gson().fromJson(File(listFile!!).readText(Charsets.UTF_8), object : TypeToken<List<Item>>() {}.type)
        // 모델만 바꾼다. 나머지는 OpenAIClient가 IDE 밖에서 쓰는 값과 같다(온도 0.1, 서버 주소)
        val metered = MeteredLlmClient(OpenAIClient(settingsOverride = {
            SettingsState.State().apply { apiType = SettingsState.ApiType.OPENAI_COMPATIBLE; openaiServerUrl = LiveEvalTest.SERVER; this.model = model; temperature = 0.1f }
        }), 300)
        val proxy = UsageProxy(LiveEvalTest.SERVER, dump)
        val gson = GsonBuilder().setPrettyPrinting().disableHtmlEscaping().serializeNulls().create()
        val rows = ArrayList<Map<String, Any?>>()
        // 도중에 멈춰도 끝난 실행은 남도록 실행마다 쓴다
        fun save() { out.parentFile?.mkdirs(); out.writeText(gson.toJson(linkedMapOf("schema" to "hist-live/1", "head" to Llm0Rank.headHash(), "server" to LiveEvalTest.SERVER, "model" to model, "rows" to rows)) + "\n", Charsets.UTF_8) }
        proxy.start(); proxy.install()
        try {
            for (item in items) {
                val g = Llm0Rank.loadGraph(item.graph)
                for (run in 1..item.runs) {
                    val (row, serverError) = runOnce(item, run, 1, g, metered, proxy, dump)
                    rows.add(row); save()
                    if (serverError) { rows.add(runOnce(item, run, 2, g, metered, proxy, dump).first); save() }
                    println("[HIST] ${item.hash} run $run 끝(서버 오류=$serverError)")
                }
            }
        } finally { proxy.uninstall(); proxy.stop() }
    }
}
