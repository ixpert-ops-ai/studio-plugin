package net.ib.ixpert.ops.wuwagent.agent

import com.google.gson.Gson
import net.ib.ixpert.ops.wuwagent.client.LLMClient
import net.ib.ixpert.ops.wuwagent.model.ChatChoice
import net.ib.ixpert.ops.wuwagent.model.ChatCompletionResponse
import net.ib.ixpert.ops.wuwagent.model.ChatMessage
import net.ib.ixpert.ops.wuwagent.model.OllamaChatResponse
import net.ib.ixpert.ops.wuwagent.model.OllamaMessage
import net.ib.ixpert.ops.wuwagent.model.ToolCall
import net.ib.ixpert.ops.wuwagent.model.ToolCallFunction
import net.ib.ixpert.ops.wuwagent.model.ToolDefinition
import net.ib.ixpert.ops.wuwagent.service.metagraph.consumer.discovery.ChangeIntent
import net.ib.ixpert.ops.wuwagent.service.metagraph.consumer.discovery.DiscoveryMetadata
import net.ib.ixpert.ops.wuwagent.service.metagraph.consumer.discovery.DiscoveryResult
import net.ib.ixpert.ops.wuwagent.service.metagraph.consumer.discovery.ExpansionStep
import net.ib.ixpert.ops.wuwagent.service.metagraph.consumer.discovery.ScoredFile
import net.ib.ixpert.ops.wuwagent.service.metagraph.model.ArchitectureLayer
import net.ib.ixpert.ops.wuwagent.service.metagraph.model.ChangeRisk
import net.ib.ixpert.ops.wuwagent.service.metagraph.model.FileNode
import net.ib.ixpert.ops.wuwagent.service.metagraph.model.GraphStatistics
import net.ib.ixpert.ops.wuwagent.service.metagraph.model.ProjectGraph
import net.ib.ixpert.ops.wuwagent.service.metagraph.model.ResourceNode
import net.ib.ixpert.ops.wuwagent.service.metagraph.model.ResourceType
import net.ib.ixpert.ops.wuwagent.service.metagraph.model.RiskAssessment
import net.ib.ixpert.ops.wuwagent.service.metagraph.model.SpringFileType
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume
import org.junit.Before
import org.junit.Test
import java.io.File

/**
 * 영향도 보고서 v1 작업 단위 1(docs/impact_report_v1_design.md 7장): 대상 파일(targets)의 역할, 사유 분리, 탐색 근거 사슬, 그래프 정보.
 * 핵심 불변식: 보고서의 대상 경로·순서는 targetFiles와 같다(파일 선정을 바꾸지 않는다).
 */
class ImpactReportBuilderTest {
    private val ctl = "src/main/java/com/example/card/web/CardUseController.java"
    private val svc = "src/main/java/com/example/card/service/CardUseServiceImpl.java"
    private val dao = "src/main/java/com/example/card/dao/CardUseDao.java"
    private val daoImpl = "src/main/java/com/example/card/dao/CardUseDaoImpl.java"
    private val dto = "src/main/java/com/example/card/dto/CardUseDto.java"
    private val mapper = "src/main/resources/mapper/card/CardUseMapper.xml"

    private fun node(path: String, type: SpringFileType, layer: ArchitectureLayer, localName: String? = null, comments: List<String> = emptyList(),
                     risk: RiskAssessment = RiskAssessment(0, ChangeRisk.NOT_CALCULATED, emptyList())) =
        FileNode(path = path, packageName = "com.example.card", className = path.substringAfterLast('/').substringBeforeLast('.'),
            fileType = type, layer = layer, localName = localName, koreanComments = comments, riskAssessment = risk)

    private val graph = ProjectGraph(
        generatedAt = "2026-11-18T00:00:00Z", projectRoot = "",
        files = listOf(
            node(ctl, SpringFileType.CONTROLLER, ArchitectureLayer.PRESENTATION, comments = listOf("  이용내역 조회 컨트롤러  ", "기타 주석")),
            node(svc, SpringFileType.SERVICE, ArchitectureLayer.BUSINESS, localName = "이용내역 서비스",
                risk = RiskAssessment(42, ChangeRisk.MEDIUM, listOf("호출처 5곳"))),
            node(dao, SpringFileType.REPOSITORY, ArchitectureLayer.PERSISTENCE),
            node(daoImpl, SpringFileType.REPOSITORY, ArchitectureLayer.PERSISTENCE),
            node(dto, SpringFileType.DTO, ArchitectureLayer.MODEL, comments = listOf("가".repeat(80)))
        ).associateBy { it.path },
        resourceNodes = listOf(ResourceNode(mapper, ResourceType.MYBATIS_MAPPER, "DATA_ACCESS", listOf(dao), "namespace_binding", emptyMap())),
        relationships = emptyList(), statistics = GraphStatistics()
    )

    private fun scored(path: String, via: String, hop: Int, from: String?, protection: String? = null) =
        ScoredFile(path = path, className = path.substringAfterLast('/').substringBeforeLast('.'), fileType = "X", layer = "X", score = 10,
            discoveryReason = via + (protection?.let { " [Bypass: $it]" } ?: ""), hopDistance = hop, fromPath = from,
            isProtected = protection != null, protectionReason = protection)

    private fun discovery(trace: Map<String, ExpansionStep>, scoredFiles: List<ScoredFile>) = DiscoveryResult(
        relevantFiles = scoredFiles, suggestedNewFiles = emptyList(),
        metadata = DiscoveryMetadata(seedClasses = listOf("CardUseController"), changeIntent = ChangeIntent.MODIFY, layerHint = emptyList(),
            frontendRelevant = false, totalCandidates = scoredFiles.size, filteredTo = scoredFiles.size, llmTokensUsed = 0, expansionTrace = trace))

    private val trace = mapOf(
        ctl to ExpansionStep(hop = 0, via = "SEED"),
        svc to ExpansionStep(hop = 1, via = "DEPENDS_ON", from = ctl),
        dao to ExpansionStep(hop = 2, via = "SERVICE_TO_REPO_OR_BIZ", from = svc),
        mapper to ExpansionStep(hop = 3, via = "LINKED_TO", from = dao)
    )
    // 구현체는 확장 기록에 없고 점수 단계에서 인터페이스 짝으로 더해졌다(구제 경로 표시 포함)
    private val disc = discovery(trace, listOf(
        scored(ctl, "SEED", 0, null), scored(svc, "DEPENDS_ON", 1, ctl), scored(dao, "SERVICE_TO_REPO_OR_BIZ", 2, svc),
        scored(daoImpl, "CONTRACT_PAIR", 2, dao, protection = "Seed Direct Dependency"), scored(mapper, "LINKED_TO", 3, dao)
    ))

    private fun spec(order: Int, path: String, desc: String, type: String = "MODIFY") = TargetFileSpec(order, path, type, desc)

    @Test
    fun i1_targetsKeepTheSamePathsAndOrderAsTargetFiles() {
        val targets = listOf(spec(3, mapper, "SELECT 컬럼 추가"), spec(1, dto, "필드 추가"), spec(2, svc, "Score: 12, Via: DEPENDS_ON"), spec(4, daoImpl, "경로 통과"))
        val report = ImpactReportBuilder.build(targets, graph, emptyMap(), disc, emptySet())
        assertEquals(targets.map { it.path }, report.targets.map { it.path })
        assertEquals(targets.map { it.order }, report.targets.map { it.order })
        assertEquals(1, report.schemaVersion)
    }

    @Test
    fun e1_evidenceChainRunsFromTheSeedToTheTarget() {
        val ev = ImpactReportBuilder.evidence(mapper, disc)!!
        assertTrue(ev.isSeed)
        assertEquals(3, ev.hop)
        assertEquals(listOf(
            EvidenceStep(ctl, "DEPENDS_ON", svc),
            EvidenceStep(svc, "SERVICE_TO_REPO_OR_BIZ", dao),
            EvidenceStep(dao, "LINKED_TO", mapper)
        ), ev.chain)
        assertNull(ev.bypass)
    }

    @Test
    fun e2_aSeedTargetHasAnEmptyChain() {
        val ev = ImpactReportBuilder.evidence(ctl, disc)!!
        assertTrue(ev.isSeed)
        assertTrue(ev.chain.isEmpty())
    }

    @Test
    fun e3_aFileAddedAtScoringUsesTheScoreTableAndKeepsTheBypassReasonOutOfTheRelation() {
        val ev = ImpactReportBuilder.evidence(daoImpl, disc)!!
        assertTrue(ev.isSeed)
        assertEquals(EvidenceStep(dao, "CONTRACT_PAIR", daoImpl), ev.chain.last())
        assertEquals(ctl, ev.chain.first().from)
        assertEquals("Seed Direct Dependency", ev.bypass)
    }

    @Test
    fun e4_aCycleOrABrokenTraceStillEnds() {
        val a = "A.java"; val b = "B.java"
        val cyc = discovery(mapOf(a to ExpansionStep(1, "DEPENDS_ON", b), b to ExpansionStep(1, "DEPENDED_BY", a)), emptyList())
        val ev = ImpactReportBuilder.evidence(a, cyc)!!
        assertFalse(ev.isSeed)
        assertEquals(2, ev.chain.size)
        // 끊긴 기록: from의 기록이 없으면 거기서 멈추고 시드가 아니다
        val broken = discovery(mapOf(a to ExpansionStep(2, "USES_TYPE", "Missing.java")), emptyList())
        val ev2 = ImpactReportBuilder.evidence(a, broken)!!
        assertFalse(ev2.isSeed)
        assertEquals(listOf(EvidenceStep("Missing.java", "USES_TYPE", a)), ev2.chain)
        // 기록도 점수표도 없으면 근거 없음
        assertNull(ImpactReportBuilder.evidence("Nowhere.java", disc))
    }

    @Test
    fun r1_llmReasonDropsTheScoreTextAndTheBypassMark() {
        assertNull(ImpactReportBuilder.llmReason("Score: 12, Via: DEPENDS_ON"))
        assertNull(ImpactReportBuilder.llmReason("   "))
        assertEquals("SELECT 컬럼 추가", ImpactReportBuilder.llmReason("SELECT 컬럼 추가 [Bypass: Seed Direct Dependency]"))
        assertEquals("필드 추가", ImpactReportBuilder.llmReason("필드 추가"))
    }

    @Test
    fun g1_rolesGraphFieldsAndRisk() {
        val roles = mapOf(
            mapper to PathRoles.Hint(PathRoles.Role.REQUIRED, "매퍼 resultType이 CardUseDto"),
            daoImpl to PathRoles.Hint(PathRoles.Role.OPTIONAL, "기존 메서드가 DTO를 그대로 반환")
        )
        val targets = listOf(spec(1, mapper, "SELECT 컬럼 추가"), spec(2, daoImpl, "경로 통과"), spec(3, svc, "Score: 3, Via: X"), spec(4, ctl, "화면 전달"), spec(5, dto, "필드 추가"))
        val r = ImpactReportBuilder.build(targets, graph, roles, disc, setOf(dto)).targets.associateBy { it.path }

        assertEquals(TargetRole.REQUIRED, r.getValue(mapper).role)
        assertEquals("매퍼 resultType이 CardUseDto", r.getValue(mapper).roleReason)
        assertEquals(TargetRole.OPTIONAL, r.getValue(daoImpl).role)
        assertEquals(TargetRole.UNDETERMINED, r.getValue(svc).role)
        assertNull(r.getValue(svc).roleReason)
        assertNull(r.getValue(svc).llmReason)

        // 리소스(매퍼)는 리소스 유형과 계층, 클래스명은 파일 이름
        assertEquals("MYBATIS_MAPPER", r.getValue(mapper).fileType)
        assertEquals("DATA_ACCESS", r.getValue(mapper).layer)
        assertEquals("CardUseMapper", r.getValue(mapper).className)
        // 이름: localName 우선, 없으면 한글 주석 첫 줄(앞뒤 공백 제거, 60자 상한)
        assertEquals("이용내역 서비스", r.getValue(svc).programName)
        assertEquals("이용내역 조회 컨트롤러", r.getValue(ctl).programName)
        assertEquals(60, r.getValue(dto).programName!!.length)
        assertNull(r.getValue(mapper).programName)
        assertEquals("BUSINESS", r.getValue(svc).layer)
        // 위험: 계산된 것만
        assertEquals(42, r.getValue(svc).riskScore)
        assertEquals(listOf("호출처 5곳"), r.getValue(svc).riskReasons)
        assertNull(r.getValue(ctl).riskScore)
        assertTrue(r.getValue(ctl).riskReasons.isEmpty())
        // 되살린 파일 표시
        assertTrue(r.getValue(dto).pinned)
        assertFalse(r.getValue(svc).pinned)
    }

    @Test
    fun g2_aGsonGraphWithMissingCollectionsDoesNotBreakTheBuilder() {
        // Gson은 Kotlin 기본값을 적용하지 않는다: koreanComments, riskAssessment 등이 null로 들어온다
        val json = """{"generatedAt":"x","projectRoot":"","files":{"$svc":{"path":"$svc","className":"CardUseServiceImpl","fileType":"SERVICE","layer":"BUSINESS"}},"relationships":[],"statistics":{}}"""
        val g = Gson().fromJson(json, ProjectGraph::class.java)
        val t = ImpactReportBuilder.build(listOf(spec(1, svc, "사유")), g, emptyMap(), null, emptySet()).targets.single()
        assertEquals("CardUseServiceImpl", t.className)
        assertNull(t.programName)
        assertNull(t.riskScore)
        assertTrue(t.riskReasons.isEmpty())
        assertNull(t.evidence)
    }

    @Test
    fun p1_restoreAppendsToTheReportInTheSameOrder() {
        val base = RequirementAnalysisResult(
            summary = "", warnings = "", rawResponse = "",
            targetFiles = listOf(spec(1, mapper, "SELECT 컬럼 추가")),
            removedCandidates = listOf(RemovedCandidate(daoImpl, RemovedSource.STAGE3_IMPLICIT, 2)),
            impactReport = ImpactReportBuilder.build(listOf(spec(1, mapper, "SELECT 컬럼 추가")), graph, emptyMap(), disc, emptySet())
        )
        RequirementAnalysisPipeline.lastResult = base
        val out = RequirementAnalysisPipeline.restore(listOf(daoImpl)).result!!
        assertEquals(out.targetFiles.map { it.path }, out.impactReport!!.targets.map { it.path })
        val restored = out.impactReport!!.targets.last()
        assertTrue(restored.pinned)
        assertEquals(TargetRole.UNDETERMINED, restored.role)
        // 보고서가 없던 결과는 되살려도 없다
        assertNull(ImpactReportBuilder.appendRestored(null, listOf(spec(9, dto, "x"))))
    }

    // ── 실제 파이프라인(모의 LLM, 로컬 survey_admin 그래프가 있을 때만): 결과에 보고서가 붙고 불변식과 PathRoles 판정이 그대로다 ──
    private class Stub : LLMClient {
        override fun chat(systemPrompt: String, userCode: String, maxTokens: Int?, onChunk: ((String) -> Unit)?): OllamaChatResponse =
            OllamaChatResponse(model = "stub", createdAt = "", message = OllamaMessage("assistant", "{}"), done = true)

        private fun call(name: String, args: String) =
            ChatCompletionResponse("x", listOf(ChatChoice(0, ChatMessage("assistant", null, toolCalls = listOf(ToolCall("t", "function", ToolCallFunction(name, args)))), "tool_calls")))

        override fun chatWithTools(systemPrompt: String, messages: List<ChatMessage>, maxTokens: Int?, tools: List<ToolDefinition>?, toolChoice: Any?, temperature: Double?): ChatCompletionResponse? {
            if (systemPrompt.contains("당신은 시스템의 소스코드 및 메타그래프를"))
                return call("confirm_final_seeds", "{\"seed_classes\":[\"SurveyServiceImpl\",\"SurveyDaoImpl\",\"SurveyDto\",\"sql_survey.xml\"],\"rationale\":\"테스트\"}")
            if (!systemPrompt.contains("당신은 코드 변경 범위 검증자입니다.")) return null
            val user = messages.mapNotNull { it.content }.joinToString("\n")
            val keep = listOf("SurveyServiceImpl.java", "SurveyDto.java", "sql_survey.xml", "SurveyDaoImpl.java")
            val cands = Stage3Prompt.candidates(user)
            val req = cands.filter { c -> keep.any { c.second.endsWith("/$it") } }.joinToString(",") { "{\"n\":${it.first},\"reason\":\"수정이 필요한 구체적인 사유\"}" }
            val removed = cands.filter { c -> keep.none { c.second.endsWith("/$it") } }.joinToString(",") { it.first.toString() }
            return call("submit_verification", "{\"requiredFiles\":[$req],\"removedFiles\":[$removed],\"reasoning\":\"요약\"}")
        }

        override fun fetchModels(baseUrl: String, apiKey: String): List<String>? = emptyList()
    }

    @Before @After
    fun clean() {
        AnalysisSessionMemory.reset()
        RequirementAnalysisPipeline.lastResult = null
    }

    @Test
    fun p2_thePipelineAttachesTheReportWithoutChangingTheResult() {
        val root = File("C:/Workspace/HC_card_survey_admin/survey_admin")
        Assume.assumeTrue("로컬 그래프 파일 없음", File(root, ".meta/project-graph.json").isFile)
        val g = Gson().fromJson(File(root, ".meta/project-graph.json").readText(Charsets.UTF_8), ProjectGraph::class.java).normalizeLegacyCollections()
        val sr = "설문 응답 테이블에 이메일 컬럼을 추가하여 수집하고, 관리자 설문 상세 조회 시 응답자 이메일을 앞 2자리와 도메인만 노출되도록 마스킹 처리하여 반환하도록 백엔드를 수정한다."
        val result = kotlinx.coroutines.runBlocking {
            RequirementAnalysisPipeline(null, Stub(), true).analyze(primaryReq = sr, secondaryReq = "", projectGraph = g, clarifyIntent = null, projectRoot = root) { }
        }
        val report = assertNotNullAndGet(result.impactReport)
        assertEquals(result.targetFiles.map { it.path }, report.targets.map { it.path })
        assertEquals(4, report.targets.size)
        // PathRoles 판정이 보고서에 그대로 남는다(SummaryRoleMarkB85Test p1과 같은 사례: SurveyDaoImpl은 선택)
        assertEquals(TargetRole.OPTIONAL, report.targets.single { it.path.endsWith("/SurveyDaoImpl.java") }.role)
        // Stage 3 사유가 남고 점수 문구는 없다
        assertTrue(report.targets.all { it.llmReason == null || !it.llmReason!!.startsWith("Score:") })
        assertTrue(report.targets.any { it.llmReason == "수정이 필요한 구체적인 사유" })
        // 탐색을 거친 파일은 근거가 있다
        assertTrue(report.targets.any { it.evidence != null })
        assertTrue(report.targets.all { it.className != null })
        assertTrue(report.targets.filter { it.path.endsWith(".java") }.all { it.layer != null && it.fileType != null })
    }

    private fun <T> assertNotNullAndGet(v: T?): T { assertNotNull("보고서가 없음", v); return v!! }
}
