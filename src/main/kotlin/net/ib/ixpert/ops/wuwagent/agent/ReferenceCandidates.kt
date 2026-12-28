package net.ib.ixpert.ops.wuwagent.agent

import net.ib.ixpert.ops.wuwagent.service.metagraph.consumer.discovery.DiscoveryResult

/**
 * 분석이 대체 경로(탐색기·검증기 실패)로 끝났을 때 "다시 시도" 안내 아래에 보이는 참고 후보(화면 표시 전용).
 * 결과가 아니다: 결과 객체, 마지막 결과(lastResult), 계약에 넣지 않으므로 /implement와 /restore가 쓸 수 없다.
 * 필수/선택 판정과 AI 사유는 붙이지 않고, 그래프 탐색이 남긴 선정 근거만 사용자 말로 보인다.
 */
object ReferenceCandidates {
    const val TITLE = "AI 검증을 완료하지 못한 참고 후보"
    const val LIMIT = 10

    /**
     * @param ranked 탐색 순위 순의 후보(Stage 3에 보내기 전 목록)
     * @param remaining 대체 경로로 끝난 시점에 남아 있는 파일(카드에서 뺀 파일과 검증기가 뺀 파일은 없다). ranked에 없는 파일은 뒤에 붙는다.
     * @param excluded 사용자가 제외한 파일
     * @return 보일 후보가 없으면 null
     */
    fun text(ranked: List<TargetFileSpec>, remaining: List<TargetFileSpec>, excluded: Set<String>, discovery: DiscoveryResult): String? {
        val left = remaining.map { it.path }.toSet()
        val shown = (ranked.filter { it.path in left } + remaining)
            // 신규 파일 제안은 그래프에 없는 파일이라 선정 근거가 없다(탐색기·검증기가 실패하면 기본 제안이 그대로 남는다)
            .filter { it.type != "CREATE" && it.type != "신규" && it.path !in excluded }
            .distinctBy { it.path }
        if (shown.isEmpty()) return null
        return buildString {
            appendLine("**$TITLE**")
            append("AI가 확정한 결과가 아니라서 관련 없는 파일이 섞여 있을 수 있습니다. 코드 수정에는 쓰이지 않습니다.")
            if (shown.size > LIMIT) append(" 전체 ${shown.size}개 중 순위가 높은 ${LIMIT}개입니다.")
            appendLine()
            appendLine()
            shown.take(LIMIT).forEachIndexed { i, spec -> appendLine("${i + 1}. `${spec.path}` - ${reason(spec.path, discovery)}") }
        }
    }

    /** 탐색이 이 파일에 닿은 마지막 한 칸(어느 파일과 어떤 관계인지). */
    internal fun reason(path: String, discovery: DiscoveryResult): String {
        val evidence = ImpactReportBuilder.evidence(path, discovery) ?: return "사용자가 지정했거나 탐색 근거가 남지 않은 파일"
        val step = evidence.chain.lastOrNull()
        if (step == null) {
            if (!evidence.isSeed) return "탐색 근거가 남지 않은 파일"
            return if (discovery.metadata.usedFallback) "요구사항에 적힌 이름·용어와 맞아 시작점으로 고른 파일" else "탐색기가 시작점으로 고른 파일"
        }
        val from = "`${step.from.substringAfterLast('/')}`"
        return when (step.relation.substringBefore(" [")) {
            "DEPENDED_BY", "SERVICE_TO_CONTROLLER", "BIZ_TO_SERVICE", "REPO_TO_SERVICE", "INJECTION_FALLBACK", "API_ENDPOINT_FALLBACK" -> "$from 파일을 사용하는 쪽"
            "DEPENDS_ON", "SERVICE_TO_REPO_OR_BIZ", "BIZ_TO_DOWNSTREAM" -> "$from 파일이 사용하는 쪽"
            "USED_BY_TYPE" -> "$from 파일을 타입으로 쓰는 쪽"
            "USES_TYPE" -> "$from 파일이 타입으로 쓰는 쪽"
            "SAME_PACKAGE" -> "$from 파일과 같은 패키지"
            "CONTRACT_PAIR" -> "$from 파일과 짝(인터페이스·구현·매퍼)"
            "KEYWORD_FALLBACK" -> "요구사항의 화면 키워드와 이름이 맞는 파일"
            else -> "$from 파일과 연결된 파일" // RESOURCE_LINK, RESOURCE_REVERSE_LINK, LINKED_TO
        }
    }
}
