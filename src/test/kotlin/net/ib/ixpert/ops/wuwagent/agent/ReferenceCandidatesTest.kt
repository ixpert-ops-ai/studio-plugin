package net.ib.ixpert.ops.wuwagent.agent

import net.ib.ixpert.ops.wuwagent.agent.clarify.model.ClarifyIntent
import net.ib.ixpert.ops.wuwagent.client.LLMClient
import net.ib.ixpert.ops.wuwagent.model.ChatChoice
import net.ib.ixpert.ops.wuwagent.model.ChatCompletionResponse
import net.ib.ixpert.ops.wuwagent.model.ChatMessage
import net.ib.ixpert.ops.wuwagent.model.OllamaChatResponse
import net.ib.ixpert.ops.wuwagent.model.OllamaMessage
import net.ib.ixpert.ops.wuwagent.model.ToolCall
import net.ib.ixpert.ops.wuwagent.model.ToolCallFunction
import net.ib.ixpert.ops.wuwagent.model.ToolDefinition
import net.ib.ixpert.ops.wuwagent.service.metagraph.model.ArchitectureLayer
import net.ib.ixpert.ops.wuwagent.service.metagraph.model.FileNode
import net.ib.ixpert.ops.wuwagent.service.metagraph.model.GraphStatistics
import net.ib.ixpert.ops.wuwagent.service.metagraph.model.ProjectGraph
import net.ib.ixpert.ops.wuwagent.service.metagraph.model.SpringFileType
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** 대체 경로로 끝난 분석의 "다시 시도" 안내 아래에 참고 후보를 보인다. 결과(표, lastResult, /implement, /restore)에는 섞이지 않는다. */
class ReferenceCandidatesTest {

    /** explorer·verifier: true면 정상 도구 호출, false면 도구 없는 응답, null이면 호출 실패. onCall은 호출마다 먼저 실행한다. */
    private class Stub(val explorer: Boolean?, val verifier: Boolean?, val seeds: List<String>, val onCall: () -> Unit = {}) : LLMClient {
        private fun call(name: String, args: String) =
            ChatCompletionResponse("x", listOf(ChatChoice(0, ChatMessage("assistant", null, toolCalls = listOf(ToolCall("t", "function", ToolCallFunction(name, args)))), "tool_calls")))
        private val noTool = ChatCompletionResponse("x", listOf(ChatChoice(0, ChatMessage("assistant", "도구 없이 끝냅니다"), "stop")))

        override fun chat(systemPrompt: String, userCode: String, maxTokens: Int?, onChunk: ((String) -> Unit)?): OllamaChatResponse =
            OllamaChatResponse(model = "stub", createdAt = "", message = OllamaMessage("assistant", "{}"), done = true)

        override fun chatWithTools(systemPrompt: String, messages: List<ChatMessage>, maxTokens: Int?, tools: List<ToolDefinition>?, toolChoice: Any?, temperature: Double?): ChatCompletionResponse? {
            val isExplorer = systemPrompt.contains("당신은 시스템의 소스코드 및 메타그래프를")
            if (!isExplorer && !systemPrompt.contains("당신은 코드 변경 범위 검증자입니다.")) return null
            onCall()
            return when (if (isExplorer) explorer else verifier) {
                // 검증기는 호출 예외를 잡아 logger.error로 남긴 뒤 응답 없음(null)으로 처리한다. 시험용 로거는 logger.error를 오류로 던지므로 응답 없음으로 대신한다.
                null -> if (isExplorer) throw java.io.IOException("Connection reset") else null
                false -> noTool
                true -> if (isExplorer) call("confirm_final_seeds", "{\"seed_classes\":[${seeds.joinToString(",") { "\"$it\"" }}],\"rationale\":\"테스트 확정\"}")
                else {
                    val cands = Stage3Prompt.candidates(messages.mapNotNull { it.content }.joinToString("\n"))
                    call("submit_verification", "{\"requiredFiles\":[${cands.joinToString(",") { "{\"n\":${it.first},\"reason\":\"AI가 적은 구체적인 사유\"}" }}],\"removedFiles\":[],\"reasoning\":\"1) 검증\"}")
                }
            }
        }

        override fun fetchModels(baseUrl: String, apiKey: String): List<String>? = emptyList()
    }

    private fun pathOf(n: String) = "com/example/$n.java"
    private fun graph(names: List<String>) = ProjectGraph(
        generatedAt = java.time.Instant.now().toString(), projectRoot = "/test/root",
        files = names.associate { pathOf(it) to FileNode(path = pathOf(it), packageName = "com.example", className = it, fileType = SpringFileType.SERVICE, layer = ArchitectureLayer.SERVICE) },
        relationships = emptyList(), statistics = GraphStatistics()
    )

    private val names = listOf("SurveyServiceImpl", "SurveyDto", "SurveyDaoImpl", "ReportDao", "ZetaService")
    private val req = "SurveyServiceImpl SurveyDto SurveyDaoImpl 응답자 이메일 마스킹 수정"

    private fun run(stub: Stub, names: List<String> = this.names, requirement: String = req, excluded: List<String> = emptyList(), incompleteOnFallback: Boolean = true): Pair<RequirementAnalysisResult, String> {
        val out = StringBuilder()
        val intent = if (excluded.isEmpty()) null else ClarifyIntent(originalRequirement = "", refinedRequirement = requirement, excludedFiles = excluded, graphHash = "test")
        val result = kotlinx.coroutines.runBlocking {
            RequirementAnalysisPipeline(null, stub, incompleteOnFallback).analyze(primaryReq = requirement, projectGraph = graph(names), clarifyIntent = intent) { out.append(it) }
        }
        return result to out.toString()
    }

    /** 참고 후보 목록의 줄("1. `경로` - 근거"). 제목이 없으면 빈 목록. */
    private fun items(out: String): List<String> =
        out.substringAfter(ReferenceCandidates.TITLE, "").lines().filter { Regex("""^\d+\. `""").containsMatchIn(it) }

    private fun assertNoticeOnly(out: String) {
        assertTrue(out, out.contains(IncompleteAnalysisNotice.text()))
        assertFalse(out, out.contains(ReferenceCandidates.TITLE))
    }

    private fun assertReferenceList(r: RequirementAnalysisResult, out: String) {
        assertTrue(r.incomplete)
        assertTrue("결과 객체에는 후보를 넣지 않는다", r.targetFiles.isEmpty() && r.removedCandidates.isNullOrEmpty() && r.impactReport == null)
        assertTrue("기존 안내 다음에 참고 후보가 온다", out.indexOf(IncompleteAnalysisNotice.text()) in 0 until out.indexOf(ReferenceCandidates.TITLE))
        assertTrue(out, items(out).isNotEmpty())
        for (word in listOf("| 순번 |", "/implement", "Score:", "Via:", "Bypass", "Fallback", "필수", "선택", "AI가 적은 구체적인 사유")) assertFalse("$word\n$out", out.contains(word))
    }

    @Before @After
    fun clean() {
        AnalysisSessionMemory.reset()
        RequirementAnalysisPipeline.lastResult = null
        TaskCancellationToken.beginScope()
    }

    @Test
    fun 탐색기가_실패하면_안내_아래에_경로와_근거를_보인다() {
        for (explorer in listOf(false, null)) {
            val (r, out) = run(Stub(explorer, true, emptyList()))
            assertReferenceList(r, out)
            assertTrue(out, items(out).any { it.contains("`${pathOf("SurveyServiceImpl")}` - 요구사항에 적힌 이름·용어와 맞아 시작점으로 고른 파일") })
        }
    }

    @Test
    fun 검증기가_실패하면_탐색기가_고른_파일의_근거를_보인다() {
        for (verifier in listOf(false, null)) {
            val (r, out) = run(Stub(true, verifier, listOf("SurveyServiceImpl")))
            assertReferenceList(r, out)
            assertEquals("1. `${pathOf("SurveyServiceImpl")}` - 탐색기가 시작점으로 고른 파일", items(out).first())
            assertTrue(out, items(out).drop(1).all { it.endsWith(" - `SurveyServiceImpl.java` 파일과 같은 패키지") })
        }
    }

    @Test
    fun 후보가_없으면_기존_안내만_낸다() {
        // 그래프와 맞는 낱말이 없어 시드가 0개다. 신규 파일 기본 제안(CREATE)은 남아 있어도 보이지 않는다.
        assertNoticeOnly(run(Stub(false, false, emptyList()), requirement = "qqqq").second)
    }

    @Test
    fun 열_개가_넘으면_순위가_높은_열_개만_보인다() {
        val many = (1..12).map { "Alpha${'A' + it}Service" }
        val (r, out) = run(Stub(true, false, many), names = many)
        assertReferenceList(r, out)
        assertEquals(10, items(out).size)
        assertEquals((1..10).toList(), items(out).map { it.substringBefore(".").toInt() })
        assertTrue(out, out.contains("전체 12개 중 순위가 높은 10개입니다."))
    }

    @Test
    fun 사용자가_제외한_파일은_넣지_않는다() {
        val (r, out) = run(Stub(false, false, emptyList()), excluded = listOf(pathOf("SurveyDto")))
        assertReferenceList(r, out)
        assertFalse(out, items(out).any { it.contains("SurveyDto") })
        assertNoticeOnly(run(Stub(false, false, emptyList()), excluded = names.map { pathOf(it) }).second)
    }

    @Test
    fun 사용자가_취소하면_참고_후보를_보이지_않는다() {
        assertNoticeOnly(run(Stub(false, false, emptyList()) { TaskCancellationToken.cancel() }).second)
        // 취소한 뒤 다른 분석이 시작돼 새 취소 범위가 생겨도 취소한 분석에는 보이지 않는다
        TaskCancellationToken.beginScope()
        assertNoticeOnly(run(Stub(false, false, emptyList()) { TaskCancellationToken.cancel(); TaskCancellationToken.beginScope() }).second)
    }

    @Test
    fun 마지막_결과는_바뀌지_않아_되살리기와_구현이_참고_후보를_쓸_수_없다() {
        val previous = RequirementAnalysisResult(summary = "이전 결과", targetFiles = listOf(TargetFileSpec(1, "com/example/Old.java", "MODIFY", "이전")), warnings = "", rawResponse = "")
        RequirementAnalysisPipeline.lastResult = previous
        val (r, out) = run(Stub(false, false, emptyList()))
        assertReferenceList(r, out)
        assertSame(previous, RequirementAnalysisPipeline.lastResult)
        val restored = RequirementAnalysisPipeline.restore(listOf(pathOf("SurveyServiceImpl")))
        assertTrue("참고 후보는 되살리기 대상이 아니다", restored.restored.isEmpty())
        assertSame(previous, RequirementAnalysisPipeline.lastResult)
    }

    @Test
    fun 정상_경로와_project_없는_실행의_출력은_그대로다() {
        val ok = Stub(true, true, listOf("SurveyServiceImpl", "SurveyDto"))
        val (r, out) = run(ok)
        assertFalse(r.incomplete)
        assertTrue(out, out.contains("| 순번 |"))
        assertFalse(out, out.contains(ReferenceCandidates.TITLE) || out.contains(IncompleteAnalysisNotice.TITLE))
        assertSame(r, RequirementAnalysisPipeline.lastResult)
        val (r2, out2) = run(Stub(false, false, emptyList()), incompleteOnFallback = false)
        assertFalse(r2.incomplete)
        assertFalse(out2, out2.contains(ReferenceCandidates.TITLE))
    }
}
