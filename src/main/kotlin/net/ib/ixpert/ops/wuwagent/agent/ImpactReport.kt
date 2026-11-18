package net.ib.ixpert.ops.wuwagent.agent

import net.ib.ixpert.ops.wuwagent.service.metagraph.consumer.discovery.DiscoveryResult
import net.ib.ixpert.ops.wuwagent.service.metagraph.consumer.discovery.ExpansionStep
import net.ib.ixpert.ops.wuwagent.service.metagraph.model.ChangeRisk
import net.ib.ixpert.ops.wuwagent.service.metagraph.model.ProjectGraph

/**
 * 영향도 보고서 v1(docs/impact_report_v1_design.md). 분석이 이미 계산한 값을 화면 문자열이 아닌 구조로 남긴다.
 * 작업 단위 1: 대상 파일(targets)만 채운다. 데이터 영향·연관 영향·등급 등은 다음 단위에서 더한다.
 *
 * 불변식: targets의 경로와 순서는 RequirementAnalysisResult.targetFiles와 같다. 보고서는 파일 선정을 바꾸지 않는다.
 * 필드의 출처는 필드마다 고정이다([자동] = 그래프·규칙, [AI] = LLM 사유).
 */
data class ImpactReport(
    val schemaVersion: Int = 1,
    val targets: List<ImpactTarget>
)

/** [자동] PathRoles 판정. 판정 규칙이 적용되지 않은 파일은 UNDETERMINED. */
enum class TargetRole { REQUIRED, OPTIONAL, UNDETERMINED }

/** 탐색 근거 한 칸: from에서 relation 관계로 to에 도달했다(경로는 그래프 상대 경로). */
data class EvidenceStep(val from: String, val relation: String, val to: String)

/**
 * [자동] 탐색 근거. chain은 시드에서 대상까지 순서대로다(대상이 시드면 빈 목록).
 * isSeed: 사슬이 시드에서 시작한다(중간에 끊기면 false). bypass: 점수 미달인데 명시적 지목으로 구제된 경우 그 사유.
 */
data class Evidence(
    val isSeed: Boolean,
    val hop: Int?,
    val chain: List<EvidenceStep>,
    val bypass: String? = null
)

data class ImpactTarget(
    val order: Int,                 // [자동] TargetFileSpec.order(의존성 정렬 순서)
    val path: String,               // [자동]
    val changeType: String,         // [자동] MODIFY / CREATE / DELETE
    val className: String?,         // [자동] 그래프
    val programName: String?,       // [자동] 그래프 localName, 없으면 한글 주석 첫 줄
    val layer: String?,             // [자동] 그래프
    val fileType: String?,          // [자동] 그래프(리소스는 리소스 유형)
    val anyframeRole: String?,      // [자동] 그래프(Anyframe만)
    val role: TargetRole,           // [자동] PathRoles
    val roleReason: String?,        // [자동] PathRoles 사유
    val llmReason: String?,         // [AI] Stage 3 사유. 내부 점수 문구("Score: n, Via: ...")는 넣지 않는다
    val evidence: Evidence?,        // [자동] 탐색 근거. Stage 3가 추가했거나 되살린 파일처럼 탐색을 거치지 않았으면 null
    val riskScore: Int?,            // [자동] 그래프 riskAssessment(계산 안 됐으면 null)
    val riskReasons: List<String>,  // [자동]
    val pinned: Boolean             // [자동] 사용자가 되살린 파일
)

/** LLM 호출 없이 파이프라인의 중간 결과에서 보고서를 만든다. 실패는 호출 쪽에서 잡고 보고서 없이 진행한다. */
object ImpactReportBuilder {
    private const val MAX_CHAIN = 12
    private const val PROGRAM_NAME_MAX = 60

    fun build(
        targets: List<TargetFileSpec>,
        graph: ProjectGraph,
        pathRoles: Map<String, PathRoles.Hint>,
        discovery: DiscoveryResult?,
        pinnedPaths: Set<String>
    ): ImpactReport = ImpactReport(targets = targets.map { target(it, graph, pathRoles[it.path], discovery, it.path in pinnedPaths) })

    /** 되살리기(restore)로 targetFiles 뒤에 붙은 파일을 보고서에도 같은 순서로 붙인다(불변식 유지). 보고서가 없으면 그대로 null. */
    fun appendRestored(report: ImpactReport?, added: List<TargetFileSpec>): ImpactReport? {
        if (report == null || added.isEmpty()) return report
        return report.copy(targets = report.targets + added.map { spec ->
            ImpactTarget(
                order = spec.order, path = spec.path, changeType = spec.type,
                className = spec.path.substringAfterLast('/').substringBeforeLast('.'),
                programName = null, layer = null, fileType = null, anyframeRole = null,
                role = TargetRole.UNDETERMINED, roleReason = null, llmReason = llmReason(spec.description),
                evidence = null, riskScore = null, riskReasons = emptyList(), pinned = true
            )
        })
    }

    private fun target(spec: TargetFileSpec, graph: ProjectGraph, hint: PathRoles.Hint?, discovery: DiscoveryResult?, pinned: Boolean): ImpactTarget {
        val node = graph.files[spec.path]
        val resource = if (node == null) graph.resourceNodes.firstOrNull { it.path == spec.path } else null
        // Gson으로 읽은 그래프는 기본값을 적용하지 않아 null일 수 있다(FileNode의 TODO 주석과 같은 이유)
        @Suppress("SENSELESS_COMPARISON", "UNNECESSARY_SAFE_CALL")
        val risk = node?.riskAssessment?.takeIf { it != null && it.changeRisk != null && it.changeRisk != ChangeRisk.NOT_CALCULATED }
        @Suppress("UNNECESSARY_SAFE_CALL", "USELESS_ELVIS")
        val comments: List<String> = node?.koreanComments ?: emptyList()
        @Suppress("UNNECESSARY_SAFE_CALL", "USELESS_ELVIS")
        val riskReasons: List<String> = risk?.riskReasons ?: emptyList()
        return ImpactTarget(
            order = spec.order,
            path = spec.path,
            changeType = spec.type,
            className = node?.className ?: spec.path.substringAfterLast('/').substringBeforeLast('.'),
            programName = node?.localName?.trim()?.takeIf { it.isNotEmpty() }
                ?: comments.firstOrNull { it.isNotBlank() }?.trim()?.take(PROGRAM_NAME_MAX),
            layer = node?.layer?.name ?: resource?.layer?.takeIf { it.isNotBlank() },
            fileType = node?.fileType?.name ?: resource?.type?.name,
            anyframeRole = node?.anyframeRole?.name,
            role = when (hint?.role) {
                PathRoles.Role.REQUIRED -> TargetRole.REQUIRED
                PathRoles.Role.OPTIONAL -> TargetRole.OPTIONAL
                null -> TargetRole.UNDETERMINED
            },
            roleReason = hint?.reason,
            llmReason = llmReason(spec.description),
            evidence = discovery?.let { evidence(spec.path, it) },
            riskScore = risk?.riskScore,
            riskReasons = riskReasons,
            pinned = pinned
        )
    }

    /** Stage 3 사유만 남긴다. 탐색 단계의 점수 문구는 사유가 아니므로 null, 구제 경로 표시는 지운다(AnalysisResultWording과 같은 규칙). */
    internal fun llmReason(description: String): String? {
        if (description.isBlank()) return null
        val worded = AnalysisResultWording.description(description)
        if (worded == AnalysisResultWording.NO_REASON) return null
        return worded.trim().takeIf { it.isNotEmpty() }
    }

    private val BYPASS = Regex("""\s*\[Bypass:[^\]]*]""")

    /**
     * 확장 기록(expansionTrace, 경로 → (hop, via, from))을 from을 따라 시드까지 거슬러 올라가 시드 → 대상 순서의 사슬로 만든다.
     * 대상의 기록이 없으면 점수표(ScoredFile)의 hop·via·from을 쓴다(인터페이스·구현 짝처럼 점수 단계에서 더해진 파일). 둘 다 없으면 null.
     * 순환이나 끊긴 기록에서도 끝난다(방문 표시, 길이 상한).
     */
    internal fun evidence(path: String, discovery: DiscoveryResult): Evidence? {
        val trace = discovery.metadata.expansionTrace
        val scored = discovery.relevantFiles.firstOrNull { it.path == path }
        val first: ExpansionStep = trace[path]
            ?: scored?.let { ExpansionStep(hop = it.hopDistance, via = BYPASS.replace(it.discoveryReason, "").trim(), from = it.fromPath) }
            ?: return null
        val reversed = mutableListOf<EvidenceStep>()
        val visited = mutableSetOf(path)
        var current = path
        var step: ExpansionStep? = first
        var reachedSeed = false
        while (step != null && reversed.size < MAX_CHAIN) {
            if (step.via == "SEED") { reachedSeed = true; break }
            val from = step.from ?: break
            reversed.add(EvidenceStep(from = from, relation = step.via, to = current))
            if (!visited.add(from)) break
            current = from
            step = trace[from]
        }
        val bypass = scored?.takeIf { it.discoveryReason.contains("[Bypass") }?.protectionReason
        return Evidence(isSeed = reachedSeed, hop = scored?.hopDistance ?: first.hop, chain = reversed.reversed(), bypass = bypass)
    }
}
