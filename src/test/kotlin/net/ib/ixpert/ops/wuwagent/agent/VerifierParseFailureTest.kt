package net.ib.ixpert.ops.wuwagent.agent

import com.intellij.openapi.diagnostic.DefaultLogger
import com.intellij.openapi.diagnostic.Logger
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
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** 검증기(Stage 3) 응답을 해석하지 못하면 검증 안 된 후보를 정상 결과로 내지 않고 "다시 시도" 안내와 참고 후보로 끝낸다. */
class VerifierParseFailureTest {

    @get:Rule
    val tmp = TemporaryFolder()

    /** 응답에만 있는 글. 로그에 응답 원문이 남는지 확인한다. */
    private val secret = "RAW_RESPONSE_MARK"
    private val logs = mutableListOf<String>()
    private lateinit var originalFactory: Logger.Factory

    /** 시험용 기본 로거는 error를 예외로 바꿔 운영과 흐름이 달라진다. 검증기 로거만 기록용으로 바꾼다. */
    private inner class Recorder(category: String) : DefaultLogger(category) {
        override fun warn(message: String?, t: Throwable?) { logs.add("WARN $message ${t?.message.orEmpty()}") }
        override fun error(message: String?, t: Throwable?, vararg details: String?) { logs.add("ERROR $message ${t?.message.orEmpty()}") }
    }

    @Before
    fun setUp() {
        clean()
        originalFactory = Logger.getFactory()
        val original = originalFactory
        Logger.setFactory(Logger.Factory { category -> if (category.contains("FileRelevanceVerifier")) Recorder(category) else original.getLoggerInstance(category) })
    }

    @After
    fun tearDown() {
        Logger.setFactory(originalFactory)
        clean()
    }

    private fun clean() {
        AnalysisSessionMemory.reset()
        RequirementAnalysisPipeline.lastResult = null
        TaskCancellationToken.beginScope()
    }

    /** 탐색기는 정상이고 검증기는 args를 도구 인자로(content면 본문으로) 돌려준다. {F}는 첫 후보 이름으로 바뀐다. */
    private class Stub(val args: String, val finish: String, val content: Boolean, val seeds: List<String>) : LLMClient {
        override fun chat(systemPrompt: String, userCode: String, maxTokens: Int?, onChunk: ((String) -> Unit)?): OllamaChatResponse =
            OllamaChatResponse(model = "stub", createdAt = "", message = OllamaMessage("assistant", "{}"), done = true)

        override fun chatWithTools(systemPrompt: String, messages: List<ChatMessage>, maxTokens: Int?, tools: List<ToolDefinition>?, toolChoice: Any?, temperature: Double?): ChatCompletionResponse? {
            if (systemPrompt.contains("당신은 시스템의 소스코드 및 메타그래프를"))
                return tool("confirm_final_seeds", "{\"seed_classes\":[${seeds.joinToString(",") { "\"$it\"" }}],\"rationale\":\"테스트 확정\"}", "tool_calls")
            if (!systemPrompt.contains("당신은 코드 변경 범위 검증자입니다.")) return null
            return if (content) ChatCompletionResponse("x", listOf(ChatChoice(0, ChatMessage("assistant", args), finish))) else tool("submit_verification", args, finish)
        }

        private fun tool(name: String, a: String, f: String) =
            ChatCompletionResponse("x", listOf(ChatChoice(0, ChatMessage("assistant", null, toolCalls = listOf(ToolCall("t", "function", ToolCallFunction(name, a)))), f)))

        override fun fetchModels(baseUrl: String, apiKey: String): List<String>? = emptyList()
    }

    private val names = listOf("SurveyServiceImpl", "SurveyDto", "SurveyDaoImpl", "ReportDao")
    private fun pathOf(n: String) = "com/example/$n.java"
    private val req = "SurveyServiceImpl SurveyDto SurveyDaoImpl 응답자 이메일 마스킹 수정"

    private fun run(args: String, finish: String = "tool_calls", content: Boolean = false): Pair<RequirementAnalysisResult, String> {
        val graph = ProjectGraph(
            generatedAt = "2026-12-28T00:00:00Z", projectRoot = tmp.root.absolutePath,
            files = names.associate { pathOf(it) to FileNode(path = pathOf(it), packageName = "com.example", className = it, fileType = SpringFileType.SERVICE, layer = ArchitectureLayer.SERVICE) },
            relationships = emptyList(), statistics = GraphStatistics()
        )
        val out = StringBuilder()
        val intent = ClarifyIntent(originalRequirement = req, refinedRequirement = req, graphHash = "test")
        val r = kotlinx.coroutines.runBlocking {
            RequirementAnalysisPipeline(null, Stub(args, finish, content, listOf("SurveyServiceImpl", "SurveyDto")), true).analyze(primaryReq = req, projectGraph = graph, clarifyIntent = intent) { out.append(it) }
        }
        return r to out.toString()
    }

    private fun contracts(): Map<String, String> =
        File(tmp.root, ".wuwagent").walkTopDown().filter { it.isFile }.associate { it.relativeTo(tmp.root).path to it.readText() }

    private fun assertRetry(args: String, cause: String, finish: String = "tool_calls", content: Boolean = false) {
        clean()
        logs.clear()
        val previous = RequirementAnalysisResult(summary = "이전 결과", targetFiles = listOf(TargetFileSpec(1, "com/example/Old.java", "MODIFY", "이전")), warnings = "", rawResponse = "")
        RequirementAnalysisPipeline.lastResult = previous
        val before = contracts()
        val (r, out) = run(args, finish, content)
        assertTrue("검증 안 된 후보가 정상 결과로 나왔다: ${r.targetFiles.map { it.path }}", r.incomplete)
        assertTrue(r.targetFiles.isEmpty())
        assertTrue(out, out.contains(IncompleteAnalysisNotice.text()) && out.contains(ReferenceCandidates.TITLE))
        assertFalse(out, out.contains("| 순번 |") || out.contains("/implement"))
        assertSame("마지막 결과는 그대로다", previous, RequirementAnalysisPipeline.lastResult)
        assertEquals("계약 파일은 그대로다", before, contracts())
        assertEquals("원인은 로그 한 줄이다: $logs", 1, logs.size)
        assertTrue(logs.toString(), logs.single().contains("원인=$cause"))
        assertFalse("응답 원문을 남기지 않는다: $logs", logs.toString().contains(secret))
    }

    private fun assertNormal(args: String, finish: String = "tool_calls", content: Boolean = false): RequirementAnalysisResult {
        clean()
        val (r, out) = run(args, finish, content)
        assertFalse(out, r.incomplete)
        assertTrue(out, out.contains("| 순번 |"))
        assertFalse(out, out.contains(IncompleteAnalysisNotice.TITLE) || out.contains(ReferenceCandidates.TITLE))
        assertSame(r, RequirementAnalysisPipeline.lastResult)
        return r
    }

    @Test
    fun 깨진_JSON이면_안내와_참고_후보로_끝낸다() {
        assertRetry("""{"requiredFiles":[{"file":"SurveyDto.java" "reason":"$secret"}],"removedFiles":[]}""", "해석 실패")
        assertRetry("""{"requiredFiles":[{"file":"SurveyDto.java" "reason":"$secret"}],"removedFiles":[]}""", "해석 실패", finish = "stop", content = true)
    }

    @Test
    fun 잘린_JSON이면_안내와_참고_후보로_끝낸다() {
        val cut = """{"requiredFiles":[{"file":"SurveyDto.java","reason":"$secret"""
        assertRetry(cut, "잘림")
        assertRetry(cut, "잘림", finish = "length")
    }

    @Test
    fun JSON이지만_판정_목록을_읽을_수_없으면_안내와_참고_후보로_끝낸다() {
        assertRetry("""{"requiredFiles":"SurveyDto.java $secret","removedFiles":[]}""", "해석 실패")
        assertRetry("""{"reasoning":"$secret"}""", "해석 실패")
    }

    @Test
    fun 복구할_수_있는_JSON은_정상_결과다() {
        val body = """{"requiredFiles":[{"file":"SurveyDto.java","reason":"이메일 필드 추가"}],"removedFiles":["SurveyServiceImpl.java","SurveyDaoImpl.java","ReportDao.java"],"reasoning":"1) 확인"}"""
        for (r in listOf(assertNormal("```json\n$body\n```"), assertNormal("검증 결과입니다.\n```json\n$body\n```", finish = "stop", content = true), assertNormal(body, finish = "length")))
            assertEquals(listOf(pathOf("SurveyDto")), r.targetFiles.map { it.path })
    }

    @Test
    fun 관련_파일이_0개라고_정상_판정하면_실패로_처리하지_않는다() {
        assertNormal("""{"requiredFiles":[],"removedFiles":["SurveyServiceImpl.java","SurveyDto.java","SurveyDaoImpl.java","ReportDao.java"],"reasoning":"1) 관련 없음"}""")
        assertTrue(logs.toString(), logs.none { it.contains("원인=") })
    }

    @Test
    fun 정상_응답은_결과와_계약을_남긴다() {
        val r = assertNormal("""{"requiredFiles":[{"file":"SurveyDto.java","reason":"이메일 필드 추가"}],"removedFiles":["SurveyServiceImpl.java","SurveyDaoImpl.java","ReportDao.java"],"reasoning":"1) 확인"}""")
        assertEquals(listOf(pathOf("SurveyDto")), r.targetFiles.map { it.path })
        assertTrue("정상 결과는 계약을 남긴다(실패 시 불변 확인이 헛돌지 않는지)", contracts().isNotEmpty())
        // 옛 형식. 전에는 후보 4개 중 SurveyDto만 판정한 응답에서 1개만 남기를 기대했다. 판정하지 않은 후보를 "제외됨"으로 지우는 것이
        // 잘못이라, 이제 현재 형식처럼 판정이 빠진 후보도 유지한다(판정 누락 표시는 FileRelevanceVerifierCompactTest c7~c10).
        val old = assertNormal("""{"fileVerdicts":[{"filePath":"${pathOf("SurveyDto")}","verdict":"REQUIRED","reason":"이메일 필드 추가"}],"reasoning":"1) 확인"}""")
        assertEquals(names.map { pathOf(it) }.toSet(), old.targetFiles.map { it.path }.toSet())
    }
}
