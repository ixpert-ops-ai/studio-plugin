package net.ib.ixpert.ops.wuwagent.action

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.project.Project
import net.ib.ixpert.ops.wuwagent.agent.AgentContext
import net.ib.ixpert.ops.wuwagent.agent.ChatAgent
import net.ib.ixpert.ops.wuwagent.agent.DocGenerateAgent
import net.ib.ixpert.ops.wuwagent.agent.ExplainAgent
import net.ib.ixpert.ops.wuwagent.agent.FindAgent
import net.ib.ixpert.ops.wuwagent.agent.ImpactAgent
import net.ib.ixpert.ops.wuwagent.agent.IntentAnalyzer
import net.ib.ixpert.ops.wuwagent.agent.QueryValidationAgent
import net.ib.ixpert.ops.wuwagent.agent.TaskAgent
import net.ib.ixpert.ops.wuwagent.agent.TaskCancellationToken
import net.ib.ixpert.ops.wuwagent.agent.TaskPipeline
import net.ib.ixpert.ops.wuwagent.agent.UnitTestReportAgent
import net.ib.ixpert.ops.wuwagent.service.EditorApplyService
import net.ib.ixpert.ops.wuwagent.service.WuwLlmService
import net.ib.ixpert.ops.wuwagent.service.EditorDiffService
import net.ib.ixpert.ops.wuwagent.ui.bridge.JcefBridge

/**
 * Webview(React)에서 넘어오는 JSQuery 명령을 수신하여
 * 알맞은 Agent로 라우팅합니다.
 *
 * 명령어 구조 (혼합 방식):
 * - /explain  → ExplainAgent 직접 실행
 * - /chat     → ChatAgent 직접 실행
 * - /task     → TaskAgent (IntentAnalyzer → Pipeline)
 * - /apply    → EditorApplyService로 코드 에디터 적용
 * - (기타)    → 알 수 없는 명령어 에러 반환
 */
class WebviewActionRouter(private val project: Project) {
    private val logger = Logger.getInstance(WebviewActionRouter::class.java)

    /** 카드 응답을 기다리는 확정 흐름의 제약 추출(B-84 0). 새 /clarify가 오면 진행 중 추출을 정리한다. */
    @Volatile private var pendingDeferred: net.ib.ixpert.ops.wuwagent.agent.clarify.Stage0ClarificationEngine.DeferredClarifyIntent? = null

    private fun buildAttachedFileContext(filesJson: String): String {
        if (filesJson.isBlank()) return ""
        return try {
            val entries = Regex("""\{"name":"([^"]+)","path":"([^"]+)"\}""").findAll(filesJson)
            val blocks = entries.mapNotNull { match ->
                val name = match.groupValues[1]
                val path = match.groupValues[2].replace("\\\\", "\\")
                val vFile = com.intellij.openapi.vfs.LocalFileSystem.getInstance().findFileByPath(path)
                    ?: return@mapNotNull null
                val content = ApplicationManager.getApplication().runReadAction(
                    com.intellij.openapi.util.Computable {
                        com.intellij.openapi.fileEditor.FileDocumentManager.getInstance()
                            .getDocument(vFile)?.text
                    }
                ) ?: return@mapNotNull null
                "// 파일: $name\n```\n$content\n```"
            }.toList()
            if (blocks.isEmpty()) "" else "[첨부 파일]\n${blocks.joinToString("\n\n")}"
        } catch (e: Exception) {
            logger.warn("Router: 첨부 파일 읽기 실패", e)
            ""
        }
    }

    fun handleCommand(command: String, payload: Map<String, String>) {
        ApplicationManager.getApplication().invokeLater {
            val bridge = JcefBridge.getInstance(project)
            val editor = FileEditorManager.getInstance(project).selectedTextEditor
            var textBody = payload["text"] ?: ""
            var targetCommand = command

            // 방어 로직: /clarify 또는 /analyze 명령어가 /chat 등으로 감싸여 들어온 경우 복구 라우팅
            if (targetCommand == "/chat" || targetCommand == "/task") {
                if (textBody.startsWith("/clarify ") || textBody == "/clarify") {
                    targetCommand = "/clarify"
                    textBody = textBody.removePrefix("/clarify").trim()
                } else if (textBody.startsWith("/analyze ") || textBody == "/analyze" || textBody.startsWith("/analyze!")) {
                    targetCommand = "/analyze"
                    if (textBody.startsWith("/analyze!")) {
                        textBody = "!" + textBody.removePrefix("/analyze!").trim()
                    } else {
                        textBody = textBody.removePrefix("/analyze").trim()
                    }
                }
            }

            logger.info("Router: 수신 명령어='$command', 실행 명령어='$targetCommand'")

            when (targetCommand) {
                // ── 직접 라우팅 ──────────────────────────────
                "/explain" -> {
                    logger.info("Router: /explain 분기")
                    if (editor == null) {
                        bridge.sendMessage("explain", "활성화된 에디터가 없어 Explain을 실행할 수 없습니다.")
                        return@invokeLater
                    }
                    val messageId = "msg_${System.currentTimeMillis()}"
                    // 🛎 즉시 자리 만들기 (로딩 표시 유도)
                    bridge.sendMessage("explain_start", "🔍 코드 구조를 분석하고 있습니다...", messageId)

                    val context = AgentContext(project, editor, textBody, command = "/explain",
                        attachedFilesJson = payload["files"] ?: "")
                    ExplainAgent().execute(
                        context, 
                        onSuccess = { res ->
                            ApplicationManager.getApplication().invokeLater {
                                bridge.sendMessage("explain", res, messageId)
                            }
                        },
                        onChunk = { chunk ->
                            ApplicationManager.getApplication().invokeLater {
                                bridge.sendMessageChunk(messageId, chunk)
                            }
                        },
                        onError = { errorMsg ->
                            ApplicationManager.getApplication().invokeLater {
                                // "__cancelled__" 는 /cancel 핸들러에서 이미 task_cancelled 전송 완료 → 중복 방지
                                if (errorMsg != "__cancelled__") {
                                    bridge.sendMessage("error", errorMsg, messageId)
                                }
                            }
                        }
                    )
                }

                // ── 요구사항 기반 파일 추출 (Phase 2a) ────────
                // ── 요구사항 대화형 구체화 (Stage 0: /clarify) ────────
                "/clarify" -> {
                    logger.info("Router: /clarify 분기")
                    val messageId = "clarify_${System.currentTimeMillis()}"
                    val initialRequirement = textBody.trim()

                    if (initialRequirement.isBlank()) {
                        bridge.sendMessage("error", "구체화할 요구사항을 입력해주세요. (예: `/clarify 설문 발송 채널에 브랜드메시지 추가`)", messageId)
                        return@invokeLater
                    }

                    // 이전 대화가 정제문 확인 카드에서 응답을 기다리고 있으면 정리한다(이전 분석은 시작하지 않는다). 그 흐름의 진행 중 제약 추출도 취소한다(B-84 0).
                    pendingDeferred?.cancel?.invoke()
                    pendingDeferred = null
                    net.ib.ixpert.ops.wuwagent.agent.JcefRefinedRequirementConfirmationBridge.supersedePending(project.locationHash)
                    println("[RefineGate] /clarify 수신 messageId=$messageId → 대기 중인 정제문 카드 정리를 호출했습니다(이전 분석은 시작하지 않음)")

                    TaskCancellationToken.beginScope() // 새 /clarify 세션도 새 취소 범위(B-78)
                    bridge.sendMessage("analyze_start", "🔍 프로젝트 코드 구조를 바탕으로 요구사항을 구체화하고 있습니다...", messageId)

                    ApplicationManager.getApplication().executeOnPooledThread {
                        try {
                            val graphLoader = project.getService(net.ib.ixpert.ops.wuwagent.service.metagraph.consumer.GraphLoader::class.java)
                            val projectGraph = graphLoader.loadGraph(level1Only = true) ?: throw IllegalStateException("메타그래프를 찾을 수 없습니다. 먼저 /metagraph 명령어로 그래프를 생성해주세요.")

                            // 신규 /clarify 세션 시작 시 이전 세션 오염 방지를 위해 previousContract 격리 (null)
                            val previousContract: net.ib.ixpert.ops.wuwagent.agent.clarify.model.Stage0TransitionContract? = null
                            net.ib.ixpert.ops.wuwagent.agent.AnalysisSessionMemory.reset()

                            val scanner = net.ib.ixpert.ops.wuwagent.agent.clarify.Stage0GraphScanner(projectGraph)
                            val llmClient = try {
                                net.ib.ixpert.ops.wuwagent.service.WuwLlmService.getClient()
                            } catch (e: Exception) {
                                null
                            }
                            val engine = net.ib.ixpert.ops.wuwagent.agent.clarify.Stage0ClarificationEngine(scanner, projectGraph, llmClient, deferTaskSummary = true, projectRoot = java.io.File(project.basePath ?: "").takeIf { it.isDirectory })
                            val turnResult = engine.initSession(initialRequirement, previousContract)

                            net.ib.ixpert.ops.wuwagent.agent.clarify.AnalyzeSessionManager.saveSession(
                                project,
                                initialRequirement,
                                engine,
                                turnResult.state,
                                turnResult
                            )

                            // 작업 요약은 턴 응답을 기다리게 하지 않고 따로 만들어 같은 카드에 채운다(턴 번호로 짝을 맞춘다)
                            val summaryTurn = scheduleTaskSummary(bridge, engine, turnResult.state, messageId, project)
                            val payload = mapOf(
                                "originalRequirement" to initialRequirement,
                                "summaryTurn" to summaryTurn,
                                "items" to turnResult.state.items,
                                "openQuestion" to turnResult.openQuestion,
                                "isExhausted" to turnResult.isExhausted,
                                "isReadyForStage1" to turnResult.isReadyForStage1,
                                "taskSummary" to turnResult.taskSummary,
                                "excludedFiles" to engine.exclusionView(turnResult.state).excludedFiles,
                                "pendingExclusions" to engine.exclusionView(turnResult.state).pendingExclusions,
                                "dialogueHistory" to turnResult.state.dialogueHistory
                            )
                            val jsonPayload = com.google.gson.Gson().toJson(payload)
                            ApplicationManager.getApplication().invokeLater {
                                bridge.sendMessage("analyze_clarify", jsonPayload, messageId)
                            }
                        } catch (e: Exception) {
                            logger.error("Clarify Error", e)
                            ApplicationManager.getApplication().invokeLater {
                                bridge.sendMessage("error", "요구사항 구체화 중 오류가 발생했습니다: ${e.message}", messageId)
                            }
                        }
                    }
                }

                // ── 요구사항 기반 파일 영향도 분석 (Stage 1~3: /analyze) ────────
                "/analyze" -> {
                    logger.info("Router: /analyze 분기")
                    val messageId = "analyze_${System.currentTimeMillis()}"
                    val rawInput = textBody.trim()
                    executeAnalyzePipeline(project, bridge, rawInput, messageId, null)
                }

                // ── 웹뷰 화면 진단(카드 수신·렌더 결과)을 로그로 남긴다 ──
                "/uiLog" -> {
                    logger.info("[WebviewUi] " + (payload["text"] ?: "").take(400))
                }

                // ── 분석 미완료 뒤 "다시 시도": 보관한 인텐트(제외 파일, 제약, 정제문)로 같은 분석을 다시 시작한다 ──
                "/analyze-retry" -> {
                    logger.info("Router: /analyze-retry 분기")
                    val messageId = "analyze_${System.currentTimeMillis()}"
                    val entry = net.ib.ixpert.ops.wuwagent.agent.clarify.IncompleteAnalysisStore.get(payload["retryKey"])
                    val requirement = textBody.trim()
                    when {
                        entry != null -> executeAnalyzePipeline(project, bridge, entry.rawInput, messageId, entry.intent)
                        requirement.isNotBlank() -> executeAnalyzePipeline(project, bridge, requirement, messageId, null)
                        else -> bridge.sendMessage("error", "다시 시도할 요구사항을 찾지 못했습니다. 요구사항을 다시 입력해 주세요.", messageId)
                    }
                }

                // ── 요구사항 구체화 확인 (Stage 0 -> Stage 1) ────────
                "/clarify-confirm", "/analyze-confirm" -> {
                    logger.info("Router: /clarify-confirm or /analyze-confirm 분기")
                    // 이미 확인 카드 대기나 분석 시작 중이면 두 번째 확인은 무시한다(세션은 첫 확인에서 이미 닫혔다)
                    if (net.ib.ixpert.ops.wuwagent.agent.JcefRefinedRequirementConfirmationBridge.isHandoffActive(project.locationHash)) {
                        logger.info("Router: 정제문 확인이 진행 중이라 두 번째 확인을 무시합니다")
                        println("[RefineGate] /clarify-confirm 두 번째 확인을 무시했습니다(확인 진행 중) project=${project.locationHash}")
                        return@invokeLater
                    }
                    val messageId = "analyze_${System.currentTimeMillis()}"
                    net.ib.ixpert.ops.wuwagent.agent.ConfirmClock.start()
                    println("[RefineGate] /clarify-confirm 수신 messageId=$messageId")
                    
                    val session = net.ib.ixpert.ops.wuwagent.agent.clarify.AnalyzeSessionManager.getSession(project)
                    if (session == null) {
                        bridge.sendMessage("error", "분석 세션이 만료되었거나 유효하지 않습니다. `/clarify`를 다시 실행해주세요.", messageId)
                        return@invokeLater
                    }
                    
                    // 파싱
                    val jsonPayload = textBody.trim()
                    val gson = com.google.gson.Gson()
                    val payloadMap = try {
                        gson.fromJson(jsonPayload, Map::class.java) as? Map<String, Any> ?: emptyMap()
                    } catch (e: Exception) {
                        emptyMap<String, Any>()
                    }

                    val rawVerdicts = payloadMap["verdictUpdates"] as? Map<String, String> ?: emptyMap()
                    val rawReasons = payloadMap["rejectionReasonUpdates"] as? Map<String, String> ?: emptyMap()
                    val userStatement = payloadMap["userStatement"] as? String
                    val isCompletionDeclared = payloadMap["isCompletionDeclared"] as? Boolean ?: false

                    val verdictUpdates = rawVerdicts.mapValues { (_, v) ->
                        try { net.ib.ixpert.ops.wuwagent.agent.clarify.model.Verdict.valueOf(v) } catch (e: Exception) { net.ib.ixpert.ops.wuwagent.agent.clarify.model.Verdict.PENDING }
                    }
                    val rejectionReasonUpdates = rawReasons.mapValues { (_, r) ->
                        try { net.ib.ixpert.ops.wuwagent.agent.clarify.model.RejectionReason.valueOf(r) } catch (e: Exception) { net.ib.ixpert.ops.wuwagent.agent.clarify.model.RejectionReason.FILE_MISMATCH }
                    }

                    val userInput = net.ib.ixpert.ops.wuwagent.agent.clarify.Stage0ClarificationEngine.UserInput(
                        verdictUpdates = verdictUpdates,
                        rejectionReasonUpdates = rejectionReasonUpdates,
                        userStatement = userStatement,
                        isCompletionDeclared = isCompletionDeclared
                    )

                    // B-87 가: 분석 시작이 실패하면 확정 처리 전 상태로 되돌린다(같은 글을 다시 보내도 중복되지 않게)
                    val checkpoint = net.ib.ixpert.ops.wuwagent.agent.clarify.ConfirmCheckpoint(session)
                    val turnResult = session.engine.processTurn(session.currentState, userInput)
                    session.currentState = turnResult.state
                    session.lastTurnResult = turnResult
                    checkpoint.applied()

                    if (!isCompletionDeclared && !turnResult.isReadyForStage1) {
                        // 다음 턴 대화 진행
                        val summaryTurn = scheduleTaskSummary(bridge, session.engine, turnResult.state, messageId, project)
                        val nextPayload = mapOf(
                            "originalRequirement" to session.initialRequirement,
                            "summaryTurn" to summaryTurn,
                            "items" to turnResult.state.items,
                            "openQuestion" to turnResult.openQuestion,
                            "isExhausted" to turnResult.isExhausted,
                            "isReadyForStage1" to turnResult.isReadyForStage1,
                            "taskSummary" to turnResult.taskSummary,
                            "excludedFiles" to session.engine.exclusionView(turnResult.state).excludedFiles,
                            "pendingExclusions" to session.engine.exclusionView(turnResult.state).pendingExclusions,
                            "dialogueHistory" to turnResult.state.dialogueHistory
                        )
                        ApplicationManager.getApplication().invokeLater {
                            bridge.sendMessage("analyze_clarify", gson.toJson(nextPayload), messageId)
                        }
                        return@invokeLater
                    }
                    // 정제문 생성(LLM 호출, 수 초~1분)과 이어지는 확인 카드는 EDT를 막지 않게 백그라운드에서 한다(EDT에서 네트워크를 쓰면 IDE가 멈춘다).
                    // 확인 진행 표지는 백그라운드로 넘기기 전에 세워, 정제문을 만드는 동안 들어온 두 번째 확인도 무시되게 한다.
                    net.ib.ixpert.ops.wuwagent.agent.clarify.ClarifyConfirmHandoff.start(
                        net.ib.ixpert.ops.wuwagent.agent.clarify.ClarifyConfirmHandoff.Steps(
                            invalidateSummary = { session.engine.summaryScheduler.invalidate() },
                            beginHandoff = { net.ib.ixpert.ops.wuwagent.agent.JcefRefinedRequirementConfirmationBridge.beginHandoff(project.locationHash) },
                            // Stage 1 전이용 ClarifyIntent 생성 및 저장 (ClarificationContract는 Analyze에서 생산)
                            buildIntent = {
                                // B-84 0: 정제문까지만 기다린다(제약 추출은 같은 시각에 시작해 카드 응답 때 기다린다)
                                val deferred = session.engine.buildClarifyIntentDeferred(turnResult.state)
                                val intentBuild = deferred.early
                                println("[RefineGate] rid=${Integer.toHexString(intentBuild.intent.originalRequirement.hashCode())} 정제문 생성 완료(확정 버튼 경로, ${net.ib.ixpert.ops.wuwagent.agent.ConfirmClock.sinceText()}) messageId=$messageId 원문 ${intentBuild.intent.originalRequirement.length}자, 정제문 ${net.ib.ixpert.ops.wuwagent.agent.clarify.RefinedRequirementGate.shownRefined(intentBuild.intent).length}자, 앞80자: ${net.ib.ixpert.ops.wuwagent.agent.clarify.RefinedRequirementGate.shownRefined(intentBuild.intent).take(80).replace("\n", " ")}")
                                deferred
                            },
                            removeSession = { net.ib.ixpert.ops.wuwagent.agent.clarify.AnalyzeSessionManager.removeSession(project) },
                            // 분석 시작에 실패하면 같은 세션을 되돌려 사용자가 같은 정제문으로 다시 확정할 수 있게 한다
                            restoreSession = { net.ib.ixpert.ops.wuwagent.agent.clarify.AnalyzeSessionManager.restoreSession(project, session) },
                            rollbackState = { checkpoint.rollback() },
                            continueAfterClarify = { deferred -> continueAfterClarify(project, bridge, deferred, messageId) },
                            onFailure = { e ->
                                logger.error("Clarify confirm error", e)
                                ApplicationManager.getApplication().invokeLater {
                                    bridge.sendMessage("error", "분석을 시작하지 못했습니다: ${e.message}", messageId)
                                }
                            },
                            endHandoff = { net.ib.ixpert.ops.wuwagent.agent.JcefRefinedRequirementConfirmationBridge.endHandoff(project.locationHash) }
                        ),
                        runInBackground = { task -> ApplicationManager.getApplication().executeOnPooledThread { task() } }
                    )
                }

                // ── 요구사항 대화형 발화 처리 (Stage 0: /clarify-utterance) ────────
                "/clarify-utterance" -> {
                    logger.info("Router: /clarify-utterance 분기")
                    val messageId = "clarify_utt_${System.currentTimeMillis()}"
                    val utterance = textBody.trim()

                    val session = net.ib.ixpert.ops.wuwagent.agent.clarify.AnalyzeSessionManager.getSession(project)
                    if (session == null) {
                        bridge.sendMessage("error", "분석 세션이 만료되었거나 유효하지 않습니다. `/clarify`를 다시 실행해주세요.", messageId)
                        return@invokeLater
                    }

                    ApplicationManager.getApplication().executeOnPooledThread {
                        try {
                            val turnResult = session.engine.processUtterance(session.currentState, utterance)
                            session.currentState = turnResult.state
                            session.lastTurnResult = turnResult
                            // 발화 처리 완료도 활동이다: 세션 유효 시간은 마지막 활동부터 센다
                            net.ib.ixpert.ops.wuwagent.agent.clarify.AnalyzeSessionManager.touch(project)

                            if (!turnResult.isReadyForStage1) {
                                val summaryTurn = scheduleTaskSummary(bridge, session.engine, turnResult.state, messageId, project)
                                val nextPayload = mapOf(
                                    "originalRequirement" to session.initialRequirement,
                                    "summaryTurn" to summaryTurn,
                                    "items" to turnResult.state.items,
                                    "openQuestion" to turnResult.openQuestion,
                                    "isExhausted" to turnResult.isExhausted,
                                    "isReadyForStage1" to turnResult.isReadyForStage1,
                                    "taskSummary" to turnResult.taskSummary,
                                    "excludedFiles" to session.engine.exclusionView(turnResult.state).excludedFiles,
                                    "pendingExclusions" to session.engine.exclusionView(turnResult.state).pendingExclusions,
                                    "echoBackMessage" to turnResult.echoBackMessage,
                                    "dialogueHistory" to turnResult.state.dialogueHistory
                                )
                                val gson = com.google.gson.Gson()
                                ApplicationManager.getApplication().invokeLater {
                                    bridge.sendMessage("analyze_clarify", gson.toJson(nextPayload), messageId)
                                }
                                return@executeOnPooledThread
                            }
                            session.engine.summaryScheduler.invalidate()

                            // COMPLETE 상태 전이: ClarifyIntent 생성 및 저장
                            val deferred = session.engine.buildClarifyIntentDeferred(turnResult.state)
                            val intentBuild = deferred.early
                            println("[RefineGate] rid=${Integer.toHexString(intentBuild.intent.originalRequirement.hashCode())} 정제문 생성 완료(발화 완료 경로) messageId=$messageId 원문 ${intentBuild.intent.originalRequirement.length}자, 정제문 ${net.ib.ixpert.ops.wuwagent.agent.clarify.RefinedRequirementGate.shownRefined(intentBuild.intent).length}자, 앞80자: ${net.ib.ixpert.ops.wuwagent.agent.clarify.RefinedRequirementGate.shownRefined(intentBuild.intent).take(80).replace("\n", " ")}")
                            net.ib.ixpert.ops.wuwagent.agent.JcefRefinedRequirementConfirmationBridge.beginHandoff(project.locationHash)
                    net.ib.ixpert.ops.wuwagent.agent.clarify.AnalyzeSessionManager.removeSession(project)

                            continueAfterClarify(project, bridge, deferred, messageId)
                        } catch (e: Exception) {
                            logger.error("Clarify utterance error", e)
                            ApplicationManager.getApplication().invokeLater {
                                bridge.sendMessage("error", "발화 처리 중 오류가 발생했습니다: ${e.message}", messageId)
                            }
                        }
                    }
                }

                // ── Scope Selection Events ────────
                "scopeSelection/submit" -> {
                    val payload = com.google.gson.Gson().fromJson(textBody.trim(), Map::class.java)
                    val selectedPaths = (payload["selectedPaths"] as? List<*>)?.mapNotNull { it as? String } ?: emptyList()
                    val result = net.ib.ixpert.ops.wuwagent.service.metagraph.consumer.discovery.ScopeSelectionResult(
                        selectedPaths = selectedPaths,
                        totalFileCount = 0, // UI already handled warning
                        warnings = emptyList()
                    )
                    net.ib.ixpert.ops.wuwagent.agent.ScopeSelectionBridge.completeScopeSelection(project, result)
                }

                "scopeSelection/cancel" -> {
                    net.ib.ixpert.ops.wuwagent.agent.ScopeSelectionBridge.cancelScopeSelection(project)
                }

                "scopeSelection/confirmSuggestions" -> {
                    val payload = com.google.gson.Gson().fromJson(textBody.trim(), Map::class.java)
                    val acceptedPaths = (payload["acceptedPaths"] as? List<*>)?.mapNotNull { it as? String } ?: emptyList()
                    net.ib.ixpert.ops.wuwagent.agent.ScopeSelectionBridge.completeDependencyConfirmation(project, acceptedPaths)
                }

                // ── L1 Domain Clarification Events ────────
                "l1Clarification/submit" -> {
                    val payload = com.google.gson.Gson().fromJson(textBody.trim(), Map::class.java)
                    val userHint = payload["userHint"]?.toString()
                    val projectId = payload["projectId"]?.toString() ?: project.locationHash
                    net.ib.ixpert.ops.wuwagent.agent.JcefL1ClarificationBridge.completeClarification(projectId, userHint)
                }

                "l1Clarification/cancel" -> {
                    val payload = com.google.gson.Gson().fromJson(textBody.trim(), Map::class.java)
                    val projectId = payload["projectId"]?.toString() ?: project.locationHash
                    net.ib.ixpert.ops.wuwagent.agent.JcefL1ClarificationBridge.cancelClarification(projectId)
                }

                // ── 정제문 확인 카드 응답 (분석 시작 전) ────────
                "refinedConfirmation/submit" -> {
                    val payload = com.google.gson.Gson().fromJson(textBody.trim(), Map::class.java)
                    val projectId = payload["projectId"]?.toString() ?: project.locationHash
                    // editedText가 있으면 "수정한 내용으로 분석", 없으면 "이대로 분석"
                    val editedText = payload["editedText"] as? String
                    val requestId = payload["requestId"] as? String
                    println("[RefineGate] 웹뷰 응답 수신: submit ${if (editedText == null) "이대로 분석" else "수정(" + editedText.length + "자)"} projectId=$projectId requestId=${requestId ?: "-"}")
                    // B-85 1 F: 지금 기다리는 요청의 응답일 때만 처리한다(오래된 카드의 응답은 무시하고 로그만 남긴다)
                    net.ib.ixpert.ops.wuwagent.agent.JcefRefinedRequirementConfirmationBridge.completeConfirmation(projectId, requestId, editedText)
                }

                "refinedConfirmation/cancel" -> {
                    val payload = com.google.gson.Gson().fromJson(textBody.trim(), Map::class.java)
                    val projectId = payload["projectId"]?.toString() ?: project.locationHash
                    val requestId = payload["requestId"] as? String
                    println("[RefineGate] 웹뷰 응답 수신: cancel projectId=$projectId requestId=${requestId ?: "-"}")
                    net.ib.ixpert.ops.wuwagent.agent.JcefRefinedRequirementConfirmationBridge.cancelConfirmation(projectId, requestId)
                }

                // ── Stage 3 User Confirmation Events ────────
                "stage3Confirmation/submit" -> {
                    val payload = com.google.gson.Gson().fromJson(textBody.trim(), Map::class.java)
                    val selectedPaths = (payload["selectedPaths"] as? List<*>)?.mapNotNull { it as? String }
                    val projectId = payload["projectId"]?.toString() ?: project.locationHash
                    net.ib.ixpert.ops.wuwagent.agent.JcefStage3ConfirmationBridge.completeConfirmation(projectId, selectedPaths)
                }

                "stage3Confirmation/cancel" -> {
                    val payload = com.google.gson.Gson().fromJson(textBody.trim(), Map::class.java)
                    val projectId = payload["projectId"]?.toString() ?: project.locationHash
                    net.ib.ixpert.ops.wuwagent.agent.JcefStage3ConfirmationBridge.cancelConfirmation(projectId)
                }

                // ── 빠진 후보 되살리기 (LLM 호출 없음, lastResult와 세션 메모리만 갱신) ────────
                "/restore" -> {
                    logger.info("Router: /restore 분기")
                    // 웹뷰가 requestId(결과 메시지 id)를 주면 같은 id로 응답해 그 결과 메시지의 목록을 갱신하게 한다.
                    val messageId = payload["requestId"]?.takeIf { it.isNotBlank() } ?: "restore_${System.currentTimeMillis()}"
                    // 본문: {"paths": ["..."]} 또는 ["..."]
                    val paths: List<String> = try {
                        val el = com.google.gson.JsonParser.parseString(textBody.trim())
                        val arr = if (el.isJsonArray) el.asJsonArray else el.asJsonObject.getAsJsonArray("paths")
                        arr.map { it.asString }
                    } catch (e: Exception) {
                        emptyList()
                    }
                    val outcome = net.ib.ixpert.ops.wuwagent.agent.RequirementAnalysisPipeline.restore(paths)
                    bridge.sendMessage("analyze_restore", RemovedCandidatesMessages.restoreReplyPayload(outcome), messageId)
                }

                // ── 자동 코드 작성 스텁 (Phase 2b) ────────
                "/implement" -> {
                    logger.info("Router: /implement 분기")
                    val messageId = "implement_${System.currentTimeMillis()}"
                    
                    val cachedResult = net.ib.ixpert.ops.wuwagent.agent.RequirementAnalysisPipeline.lastResult
                    if (cachedResult == null || cachedResult.targetFiles.isEmpty()) {
                        bridge.sendMessage("chat_start", "", messageId)
                        bridge.sendMessage("error", "분석된 타겟 파일이 없습니다. 먼저 `/analyze 요구사항`을 실행해주세요.", messageId)
                        return@invokeLater
                    }
                    
                    bridge.sendMessage("chat_start", "🚀 **Phase 2b 코드 수정 (의사코드 생성)**\n타겟 파일 소스 코드를 분석하여 수정을 시작합니다...", messageId)
                    
                    ApplicationManager.getApplication().executeOnPooledThread {
                        try {
                            val client = WuwLlmService.getClient()
                            val mdRoot = java.nio.file.Paths.get(project.basePath ?: "", "docs")
                            val sourceRoot = java.nio.file.Paths.get(project.basePath ?: "")
                            val graphLoader = project.getService(net.ib.ixpert.ops.wuwagent.service.metagraph.consumer.GraphLoader::class.java)
                            val projectGraph = graphLoader.loadGraph() ?: throw IllegalStateException("메타그래프를 찾을 수 없습니다. 먼저 `/metagraph`를 실행해주세요.")
                            val service = net.ib.ixpert.ops.wuwagent.agent.ImplementService(client, projectGraph, mdRoot, mdRoot, sourceRoot)
                            
                            service.implement(cachedResult.summary, cachedResult.targetFiles) { chunk ->
                                ApplicationManager.getApplication().invokeLater {
                                    bridge.sendMessageChunk(messageId, chunk)
                                }
                            }
                            
                            val extraText = "\n\n💡 변경 지시서를 확인하고 코드를 반영해주세요."
                            // B-87 (다)-1c: 안내 청크 → chat 순서를 지킨다(chat을 즉시 보내면 큐에 든 청크가 chat 뒤에 도착한다)
                            ApplicationManager.getApplication().invokeLater {
                                ResultMessageSender(BridgeResultSink(bridge)).finishImplement(messageId, extraText)
                            }
                        } catch (e: Exception) {
                            logger.error("ImplementationPipeline Error", e)
                            ApplicationManager.getApplication().invokeLater {
                                bridge.sendMessage("error", "코드 생성 중 오류가 발생했습니다: ${e.message}", messageId)
                            }
                        }
                    }
                }

                // ── 단위 테스트 코드 일괄 생성 (Phase 2c) ────────
                "/test-all" -> {
                    logger.info("Router: /test-all 분기")
                    val messageId = "test_${System.currentTimeMillis()}"
                    val trimmedQuery = textBody.removePrefix("/test-all").trim()

                    ApplicationManager.getApplication().executeOnPooledThread {
                        try {
                            if (trimmedQuery.isBlank() && net.ib.ixpert.ops.wuwagent.agent.TestGenerationPipeline.lastImplementContext == null) {
                                ApplicationManager.getApplication().invokeLater {
                                    bridge.sendMessage("chat_start", "", messageId)
                                    bridge.sendMessage("error", "⚠️ 테스트를 생성할 컨텍스트가 없습니다.\n먼저 `/implement`를 실행하거나, `/test-all 클래스명`으로 특정 클래스를 지정하세요.", messageId)
                                }
                                return@executeOnPooledThread
                            }

                            ApplicationManager.getApplication().invokeLater {
                                bridge.sendMessage("chat_start", "🧪 **단위 테스트 자동 생성**을 시작합니다...", messageId)
                            }

                            val client = WuwLlmService.getClient()
                            val pipeline = net.ib.ixpert.ops.wuwagent.agent.TestGenerationPipeline(project, client)

                            val target = if (trimmedQuery.isBlank()) null else trimmedQuery
                            pipeline.execute(explicitTarget = target) { chunk ->
                                ApplicationManager.getApplication().invokeLater {
                                    bridge.sendMessageChunk(messageId, chunk)
                                }
                            }

                            ApplicationManager.getApplication().invokeLater {
                                bridge.sendMessage("chat", "", messageId)
                            }
                        } catch (e: Exception) {
                            logger.error("TestGenerationPipeline Error", e)
                            ApplicationManager.getApplication().invokeLater {
                                bridge.sendMessage("error", "테스트 생성 중 오류가 발생했습니다: ${e.message}", messageId)
                            }
                        }
                    }
                }

                // ── 분석 문서 MD 생성 (디렉토리 선택 → 일괄 분석) ────────
                "/doc" -> {
                    logger.info("Router: /doc 분기 → 디렉토리 선택 다이얼로그")
                    val messageId = "doc_${System.currentTimeMillis()}"

                    // 네이티브 디렉토리 선택 다이얼로그
                    val descriptor = com.intellij.openapi.fileChooser.FileChooserDescriptorFactory
                        .createSingleFolderDescriptor()
                    descriptor.title = "분석 대상 디렉토리 선택"
                    descriptor.description = "하위 폴더의 모든 소스 파일을 분석하여 Markdown 문서를 생성합니다."

                    val projectBase = com.intellij.openapi.vfs.LocalFileSystem.getInstance()
                        .findFileByPath(project.basePath ?: "")

                    com.intellij.openapi.fileChooser.FileChooser.chooseFile(
                        descriptor, project, projectBase
                    ) { selectedDir ->
                        // 소스 파일 수집
                        val files = net.ib.ixpert.ops.wuwagent.service.MarkdownFileService
                            .collectSourceFiles(selectedDir)

                        if (files.isEmpty()) {
                            bridge.sendMessage("error", "선택한 디렉토리에 분석 가능한 소스 파일이 없습니다.")
                            return@chooseFile
                        }

                        // 시작 알림
                        bridge.sendMessage("explain_start",
                            "📄 ${files.size}개 파일의 분석 문서를 생성합니다...", messageId)

                        // step_noti 인덱스
                        var notiIdx = 0

                        DocGenerateAgent().executeBatch(
                            project = project,
                            files = files,
                            onStepProgress = { fileName, current, total, status ->
                                val notiId = "${messageId}_noti_${notiIdx++}"
                                ApplicationManager.getApplication().invokeLater {
                                    bridge.sendMessage(
                                        "step_noti",
                                        "$current/$total $fileName",
                                        notiId,
                                        mapOf("status" to status)
                                    )
                                }
                            },
                            onComplete = { summary ->
                                ApplicationManager.getApplication().invokeLater {
                                    bridge.sendMessage("explain", summary, messageId)
                                }
                            },
                            onError = { errorMsg ->
                                ApplicationManager.getApplication().invokeLater {
                                    bridge.sendMessage("error", errorMsg, messageId)
                                }
                            }
                        )
                    }
                }

                // ── RAG 특화 분석 문서 생성 (FAQ 포함) ────────
                "/ragdoc" -> {
                    logger.info("Router: /ragdoc 분기 → 디렉토리 선택 다이얼로그")
                    val messageId = "rag_${System.currentTimeMillis()}"

                    val descriptor = com.intellij.openapi.fileChooser.FileChooserDescriptorFactory
                        .createSingleFolderDescriptor()
                    descriptor.title = "RAG 전용 분석 대상 디렉토리 선택"
                    descriptor.description = "하위 폴더의 모든 소스 파일을 분석하여 FAQ가 포함된 RAG용 Markdown 문서를 생성합니다."

                    val projectBase = com.intellij.openapi.vfs.LocalFileSystem.getInstance()
                        .findFileByPath(project.basePath ?: "")

                    com.intellij.openapi.fileChooser.FileChooser.chooseFile(
                        descriptor, project, projectBase
                    ) { selectedDir ->
                        val files = net.ib.ixpert.ops.wuwagent.service.MarkdownFileService
                            .collectSourceFiles(selectedDir)

                        if (files.isEmpty()) {
                            bridge.sendMessage("error", "선택한 디렉토리에 분석 가능한 소스 파일이 없습니다.")
                            return@chooseFile
                        }

                        bridge.sendMessage("explain_start",
                            "📄 ${files.size}개 파일의 RAG 분석 문서를 생성합니다...", messageId)

                        var notiIdx = 0
                        DocGenerateAgent().executeBatch(
                            project = project,
                            files = files,
                            command = "/ragdoc",
                            onStepProgress = { fileName, current, total, status ->
                                val notiId = "${messageId}_noti_${notiIdx++}"
                                ApplicationManager.getApplication().invokeLater {
                                    bridge.sendMessage(
                                        "step_noti",
                                        "$current/$total $fileName",
                                        notiId,
                                        mapOf("status" to status)
                                    )
                                }
                            },
                            onComplete = { summary ->
                                ApplicationManager.getApplication().invokeLater {
                                    bridge.sendMessage("explain", summary, messageId)
                                }
                            },
                            onError = { errorMsg ->
                                ApplicationManager.getApplication().invokeLater {
                                    bridge.sendMessage("error", errorMsg, messageId)
                                }
                            }
                        )
                    }
                }

                // ── MetaGraph 기반 영향도 분석 (Phase 2d) ───────
                "/impact" -> {
                    logger.info("Router: /impact 분기")
                    val messageId = "impact_${System.currentTimeMillis()}"
                    
                    // 1. 타겟 파일 경로 결정 (인자 우선 -> 현재 에디터 차선)
                    var targetPath = textBody.removePrefix("/impact").trim()
                    if (targetPath.isBlank()) {
                        targetPath = editor?.virtualFile?.path ?: ""
                    }
                    
                    if (targetPath.isBlank()) {
                        bridge.sendMessage("error", "분석 대상 파일을 지정하거나 에디터에서 파일을 열어주세요.")
                        return@invokeLater
                    }

                    // 2. 프로젝트 상대 경로로 변환
                    val projectBasePath = project.basePath ?: ""
                    val relativePath = if (targetPath.startsWith(projectBasePath)) {
                        targetPath.removePrefix(projectBasePath).removePrefix("/").removePrefix("\\")
                    } else {
                        targetPath
                    }.replace("\\", "/")

                    bridge.sendMessage("explain_start", "🔍 `${relativePath}`의 변경 파급 효과를 분석하고 있습니다...", messageId)
                    
                    ApplicationManager.getApplication().executeOnPooledThread {
                        try {
                            val graphLoader = project.getService(net.ib.ixpert.ops.wuwagent.service.metagraph.consumer.GraphLoader::class.java)
                            val projectGraph = graphLoader.loadGraph() ?: throw IllegalStateException("메타그래프를 찾을 수 없습니다. 먼저 `/metagraph` 명령어로 그래프를 생성해주세요.")
                            
                            val impactResult = net.ib.ixpert.ops.wuwagent.service.metagraph.consumer.MetaImpactAnalyzer.analyze(projectGraph, relativePath)
                            val formattedReport = net.ib.ixpert.ops.wuwagent.service.metagraph.consumer.ImpactGraphFormatter.format(impactResult)
                            
                            ApplicationManager.getApplication().invokeLater {
                                bridge.sendMessage("explain", formattedReport, messageId)
                            }
                        } catch (e: Exception) {
                            logger.error("MetaImpact Error", e)
                            ApplicationManager.getApplication().invokeLater {
                                bridge.sendMessage("error", "영향 분석 중 오류가 발생했습니다: ${e.message}", messageId)
                            }
                        }
                    }
                }

                // ── 프로젝트 메타 그래프 생성 ────────────────
                "/metagraph" -> {
                    logger.info("Router: /metagraph 분기 → 프로젝트 메타 그래프 생성")
                    val messageId = "metagraph_${System.currentTimeMillis()}"
                    val progressId = "${messageId}_progress"

                    com.intellij.openapi.application.ApplicationManager.getApplication().invokeLater {
                        val settings = net.ib.ixpert.ops.wuwagent.setting.SettingsState.getInstance()

                        val descriptor = com.intellij.openapi.fileChooser.FileChooserDescriptorFactory.createSingleFolderDescriptor().apply {
                            title = "Select Project Root for MetaGraph"
                            description = "메타그래프를 생성할 최상위 디렉토리를 선택하세요."
                        }
                        
                        val selectedDir = com.intellij.openapi.fileChooser.FileChooser.chooseFile(descriptor, project, project.baseDir)
                        if (selectedDir == null) {
                            bridge.sendMessage("error", "분석이 취소되었습니다.", messageId)
                            return@invokeLater
                        }
                        
                        bridge.sendMessage("explain_start", "🗺️ 프로젝트 구조를 분석하고 있습니다...", messageId)

                        val builder = net.ib.ixpert.ops.wuwagent.service.metagraph.ProjectGraphBuilder(project, selectedDir)
                        builder.buildGraphAsync(
                            onProgress = { statusMsg ->
                                com.intellij.openapi.application.ApplicationManager.getApplication().invokeLater {
                                    bridge.sendMessage("step_noti", statusMsg, progressId)
                                }
                            },
                            onComplete = { graph ->
                            val stats = graph.statistics
                            val summary = buildString {
                                appendLine("# 📊 프로젝트 메타 그래프 생성 완료")
                                appendLine()
                                appendLine("## 분석 결과 요약")
                                appendLine("| 항목 | 수량 |")
                                appendLine("| :--- | ---: |")
                                appendLine("| 대상 프레임워크 | ${graph.frameworkType.displayName} |")
                                appendLine("| 전체 파일 | ${stats.totalFiles}개 |")
                                appendLine("| Controller | ${stats.controllers}개 |")
                                appendLine("| Service | ${stats.services}개 |")
                                appendLine("| Repository/Mapper | ${stats.repositories}개 |")
                                appendLine("| Entity | ${stats.entities}개 |")
                                appendLine("| Configuration | ${stats.configs}개 |")
                                appendLine("| DTO/VO | ${stats.dtos}개 |")
                                appendLine("| View | ${stats.views}개 |")
                                appendLine("| Component/Filter | ${stats.components}개 |")
                                appendLine("| Utils | ${stats.utils}개 |")
                                appendLine("| 기타 | ${stats.others}개 |")
                                appendLine("| 관계 (Relationships) | ${stats.totalRelationships}개 |")
                                appendLine()
                                appendLine("📁 저장 위치: `.meta/project-graph.json`")
                            }
                            ApplicationManager.getApplication().invokeLater {
                                bridge.sendMessage("step_noti", "완료되었습니다.", progressId, mapOf("status" to "completed"))
                                bridge.sendMessage("explain", summary, messageId)
                            }
                        },
                        onError = { errorMsg ->
                            ApplicationManager.getApplication().invokeLater {
                                bridge.sendMessage("step_noti", "오류 발생: $errorMsg", progressId, mapOf("status" to "failed"))
                                bridge.sendMessage("error", errorMsg, messageId)
                            }
                        }
                    )
                    }
                }

                "/openTabs" -> {
                    logger.info("Router: /openTabs 분기")
                    val openFiles = FileEditorManager.getInstance(project).openFiles
                    val jsonArray = openFiles.joinToString(separator = ",", prefix = "[", postfix = "]") { vFile ->
                        val name = vFile.name.replace("\\", "\\\\").replace("\"", "\\\"")
                        val path = vFile.path.replace("\\", "\\\\").replace("\"", "\\\"")
                        """{"name":"$name","path":"$path"}"""
                    }
                    bridge.sendMessage("openTabs", jsonArray)
                }

                "/chat" -> {
                    logger.info("Router: /chat 분기")
                    val messageId = "msg_${System.currentTimeMillis()}"
                    // 🛎 즉시 자리 만들기 (로딩 표시 유도)
                    bridge.sendMessage("chat_start", "💬 답변을 준비 중입니다...", messageId)

                    val context = AgentContext(project, editor, textBody, command = "/chat")
                    ChatAgent().execute(
                        context, 
                        onSuccess = { res ->
                            ApplicationManager.getApplication().invokeLater {
                                bridge.sendMessage("chat", res, messageId)
                            }
                        },
                        onChunk = { chunk ->
                            ApplicationManager.getApplication().invokeLater {
                                bridge.sendMessageChunk(messageId, chunk)
                            }
                        },
                        onError = { errorMsg ->
                            ApplicationManager.getApplication().invokeLater {
                                // "__cancelled__" 는 /cancel 핸들러에서 이미 task_cancelled 전송 완료 → 중복 방지
                                if (errorMsg != "__cancelled__") {
                                    bridge.sendMessage("error", errorMsg, messageId)
                                }
                            }
                        }
                    )
                }

                "/find" -> {
                    logger.info("Router: /find 분기")
                    val messageId = "msg_${System.currentTimeMillis()}"
                    // 🛎 즉시 자리 만들기 (로딩 표시 유도)
                    bridge.sendMessage("chat_start", "🔍 프로젝트 내 검색 중입니다...", messageId)

                    val context = AgentContext(project, editor, textBody, command = "/find")
                    FindAgent().execute(
                        context,
                        onSuccess = { res ->
                            ApplicationManager.getApplication().invokeLater {
                                bridge.sendMessage("chat", res, messageId)
                            }
                        },
                        onChunk = { chunk ->
                            ApplicationManager.getApplication().invokeLater {
                                bridge.sendMessageChunk(messageId, chunk)
                            }
                        },
                        onError = { errorMsg ->
                            ApplicationManager.getApplication().invokeLater {
                                // "__cancelled__" 는 /cancel 핸들러에서 이미 task_cancelled 전송 완료 → 중복 방지
                                if (errorMsg != "__cancelled__") {
                                    bridge.sendMessage("error", errorMsg, messageId)
                                }
                            }
                        }
                    )
                }

                // ── TaskAgent (오케스트레이터) ────────────────
                "/task" -> {
                    logger.info("Router: /task 분기 → TaskAgent 시작")
                    val messageId = "task_${System.currentTimeMillis()}"
                    val fileContext = buildAttachedFileContext(payload["files"] ?: "")
                    val enhancedText = if (fileContext.isNotBlank()) "$textBody\n\n$fileContext" else textBody

                    // editor == null: Chat 폴백만 허용 (코드 처리 파이프라인은 에러 안내)
                    if (editor == null) {
                        val hasCtx = (payload["files"]?.isNotBlank() == true)
                        val nullEditorPipeline = IntentAnalyzer.analyze(enhancedText, WuwLlmService.getClient(), hasEditorContext = hasCtx)
                        ApplicationManager.getApplication().invokeLater {
                            bridge.sendMessage("task_start", "", messageId)
                        }
                        val nullCtx = AgentContext(project, null, enhancedText, command = "/task",
                            attachedFilesJson = payload["files"] ?: "")
                        when (nullEditorPipeline) {
                            TaskPipeline.Chat -> {
                                ChatAgent().execute(nullCtx,
                                    onSuccess = { res -> ApplicationManager.getApplication().invokeLater {
                                        bridge.sendMessage("chat", res, messageId) } },
                                    onChunk = { chunk -> ApplicationManager.getApplication().invokeLater {
                                        bridge.sendMessageChunk(messageId, chunk) } },
                                    onError = { err -> ApplicationManager.getApplication().invokeLater {
                                        if (err != "__cancelled__") bridge.sendMessage("error", err, messageId) } }
                                )
                            }
                            TaskPipeline.ExplainTask -> {
                                // @파일 첨부 있으면 editor 없이도 ExplainAgent 실행 가능
                                ExplainAgent().execute(nullCtx,
                                    onSuccess = { res -> ApplicationManager.getApplication().invokeLater {
                                        bridge.sendMessage("explain", res, messageId) } },
                                    onChunk = { chunk -> ApplicationManager.getApplication().invokeLater {
                                        bridge.sendMessageChunk(messageId, chunk) } },
                                    onError = { err -> ApplicationManager.getApplication().invokeLater {
                                        if (err != "__cancelled__") bridge.sendMessage("error", err, messageId) } }
                                )
                            }
                            else -> {
                                // Improve, Review 등: @파일만으로는 에디터 diff 기능 동작 불가 → 안내
                                ApplicationManager.getApplication().invokeLater {
                                    bridge.sendMessage(
                                        subType = "task_step",
                                        content = "활성화된 에디터가 없어 작업을 실행할 수 없습니다. 파일을 열거나 @파일을 선택해주세요.",
                                        messageId = messageId,
                                        meta = mapOf("applyable" to "false", "isSuccess" to "true")
                                    )
                                    bridge.sendMessage("task_success", "완료되었습니다.", messageId)
                                }
                            }
                        }
                        return@invokeLater
                    }

                    // 이하: editor != null 보장
                    val context = AgentContext(project, editor, enhancedText, command = "/task",
                        attachedFilesJson = payload["files"] ?: "")

                    // @ 첨부 파일이 있으면 첫 번째 파일 경로, 없으면 에디터 파일 경로 (Improve Diff 버튼용)
                    val firstAttachedFilePath: String = run {
                        val filesJson = payload["files"] ?: ""
                        if (filesJson.isBlank()) ""
                        else Regex(""""path":"([^"]+)"""").find(filesJson)
                            ?.groupValues?.get(1)?.replace("\\\\", "\\") ?: ""
                    }
                    val improveFilePath = firstAttachedFilePath.ifBlank { editor.virtualFile?.path ?: "" }
                    // 선택 범위 Diff 수정용: 백그라운드 실행 전 EDT에서 선택 상태 선제 캡처
                    // (ImproveAction 방식과 동일 — 이후 스레드에서 selection이 해제될 수 있음)
                    val selectedEditorText = if (editor.selectionModel.hasSelection())
                        editor.selectionModel.selectedText ?: "" else ""

                    // 🛎 즉시 시작 알림 (UI 스레드 큐로 보냄)
                    ApplicationManager.getApplication().invokeLater {
                        bridge.sendMessage("task_start", "✅ 의도를 분석하고 있습니다...", messageId)
                    }

                    // Step 시작 시 즉각 UI 피드백
                    val stepNotiIdx = intArrayOf(0)
                    val onStepStart = { stepLabel: String, stepMsgId: String, isApplyable: Boolean ->
                        logger.info("Router: Step 시작 알림 → $stepLabel (stepMsgId=$stepMsgId, isApplyable=$isApplyable)")
                        val notiId = "${messageId}_noti_${stepNotiIdx[0]}"
                        stepNotiIdx[0]++
                        ApplicationManager.getApplication().invokeLater {
                            bridge.sendMessage("step_noti", stepLabel, notiId, mapOf("status" to "started"))
                            when {
                                stepMsgId == messageId ->
                                    bridge.sendMessage("task_progress", "⚙️ $stepLabel LLM 응답 대기 중...", stepMsgId)
                                !isApplyable && !stepMsgId.endsWith("_s3") ->
                                    // Step2: Diff 버튼용 filePath 포함
                                    bridge.sendMessage(
                                        "task_start", "⚙️ $stepLabel LLM 응답 대기 중...", stepMsgId,
                                        mapOf(
                                            "filePath"     to improveFilePath,
                                            "hasSelection" to "false"
                                        )
                                    )
                                !isApplyable ->
                                    // Step3(안정성 평가) 등: filePath 없이 새 말풍선만 생성
                                    bridge.sendMessage("task_start", "⚙️ $stepLabel LLM 응답 대기 중...", stepMsgId)
                                else ->
                                    bridge.sendMessage("task_progress", "⚙️ $stepLabel LLM 응답 대기 중...", messageId)
                            }
                        }
                    }

                    // Step 완료 시 결과 전송 (stepMsgId: Step별 독립 말풍선 ID)
                    val stepNotiDoneIdx = intArrayOf(0)
                    val onStep = { stepLabel: String, result: TaskPipeline.StepResult, isApplyable: Boolean, stepMsgId: String ->
                        logger.info("Router: Task Step 완료 → $stepLabel (applyable=$isApplyable, success=${result.isSuccess}, scope=${result.applyScope})")
                        val notiId = "${messageId}_noti_${stepNotiDoneIdx[0]}"
                        stepNotiDoneIdx[0]++
                        ApplicationManager.getApplication().invokeLater {
                            bridge.sendMessage(
                                "step_noti", stepLabel, notiId,
                                mapOf("status" to if (result.isSuccess) "completed" else "failed")
                            )
                        }

                        when {
                            isApplyable && result.isSuccess -> {
                                // ── 코드 말풍선 (Step 2 성공) ──────────────────────────
                                // 별도 messageId로 새 말풍선 생성 → 텍스트 말풍선과 완전 분리
                                val codeMessageId = "${messageId}_code"
                                ApplicationManager.getApplication().invokeLater {
                                    bridge.sendMessage(
                                        subType = "task_code",
                                        content = "",
                                        messageId = codeMessageId,
                                        meta = mapOf(
                                            "stepLabel" to stepLabel,
                                            "applyable" to "true",
                                            "originalCode" to result.originalCode.orEmpty(),
                                            "modifiedCode" to result.modifiedCode.orEmpty(),
                                            "extractedCode" to result.extractedCode,
                                            "applyScope" to result.applyScope,
                                            "isSuccess" to "true"
                                        )
                                    )
                                }
                            }
                            isApplyable && !result.isSuccess -> {
                                // ── Step2 에러: Step1 말풍선 유지 + 별도 에러 카드 ──────
                                // Step1 말풍선의 로딩 상태만 종료하고 내용은 건드리지 않는다.
                                // 에러는 새 messageId(_err)로 별도 카드 생성.
                                val errMessageId = "${messageId}_err"
                                ApplicationManager.getApplication().invokeLater {
                                    bridge.sendMessage("task_success", "완료되었습니다.", messageId)
                                    bridge.sendMessage("task_start", "", errMessageId)
                                    bridge.sendMessage("error", result.llmResponse, errMessageId)
                                }
                            }
                            else -> {
                                // Step2 선택 범위 케이스: 원본 풀코드에서 선택 범위를 개선 코드로 교체
                                // → 3-way Diff용 modifiedFullCode 생성 (ImproveAction과 동일 방식)
                                // Step3(안정성 평가) 및 @파일 케이스(applyScope ≠ "선택 영역") 제외
                                val modifiedFullCode = if (
                                    result.applyScope == "선택 영역" &&
                                    stepMsgId != messageId &&
                                    !stepMsgId.endsWith("_s3") &&
                                    result.isSuccess &&
                                    selectedEditorText.isNotBlank()
                                ) {
                                    val fullCode = ApplicationManager.getApplication().runReadAction(
                                        com.intellij.openapi.util.Computable { editor.document.text }
                                    )
                                    val improvedCode = EditorApplyService.extractCodeBlock(result.llmResponse)
                                        .takeIf { it.isNotBlank() } ?: result.llmResponse
                                    fullCode.replaceFirst(selectedEditorText, improvedCode)
                                } else ""

                                ApplicationManager.getApplication().invokeLater {
                                    val meta = mutableMapOf(
                                        "stepLabel" to stepLabel,
                                        "applyable" to "false",
                                        "isSuccess" to result.isSuccess.toString()
                                    )
                                    if (modifiedFullCode.isNotBlank()) meta["modifiedFullCode"] = modifiedFullCode
                                    bridge.sendMessage(
                                        subType = "task_step",
                                        content = result.llmResponse,
                                        messageId = stepMsgId,
                                        meta = meta
                                    )
                                }
                            }
                        }
                    }

                    // IntentAnalyzer 키워드 매핑 (LLM 호출 없이 즉시 반환)
                    val client = WuwLlmService.getClient()
                    val hasEditorContext = editor.document.text.isNotBlank() || (payload["files"]?.isNotBlank() == true)
                    val detectedPipeline = IntentAnalyzer.analyze(enhancedText, client, hasEditorContext = hasEditorContext)
                    when (detectedPipeline) {

                        TaskPipeline.ExplainTask -> {
                            val hasFiles = (payload["files"] ?: "").isNotBlank()
                            val hasContent = editor.document.text.isNotBlank()
                            if (!hasFiles && !hasContent) {
                                bridge.sendMessage("explain", "설명할 코드가 없습니다. 파일을 열거나 @파일을 선택해주세요.", messageId)
                            } else {
                                ExplainAgent().execute(context,
                                    onSuccess = { res ->
                                        ApplicationManager.getApplication().invokeLater {
                                            bridge.sendMessage("explain", res, messageId)
                                        }
                                    },
                                    onChunk = { chunk ->
                                        ApplicationManager.getApplication().invokeLater {
                                            bridge.sendMessageChunk(messageId, chunk)
                                        }
                                    },
                                    onError = { errorMsg ->
                                        ApplicationManager.getApplication().invokeLater {
                                            if (errorMsg != "__cancelled__") bridge.sendMessage("error", errorMsg, messageId)
                                        }
                                    }
                                )
                            }
                        }

                        TaskPipeline.Impact -> {
                            ImpactAgent().execute(context,
                                onSuccess = { res ->
                                    ApplicationManager.getApplication().invokeLater {
                                        bridge.sendMessage("explain", res, messageId)
                                    }
                                },
                                onChunk = { chunk ->
                                    ApplicationManager.getApplication().invokeLater {
                                        bridge.sendMessageChunk(messageId, chunk)
                                    }
                                },
                                onError = { errorMsg ->
                                    ApplicationManager.getApplication().invokeLater {
                                        bridge.sendMessage("error", errorMsg, messageId)
                                    }
                                }
                            )
                        }

                        TaskPipeline.QueryValidation -> {
                            QueryValidationAgent().execute(context,
                                onSuccess = { res ->
                                    ApplicationManager.getApplication().invokeLater {
                                        bridge.sendMessage("explain", res, messageId)
                                    }
                                },
                                onChunk = { chunk ->
                                    ApplicationManager.getApplication().invokeLater {
                                        bridge.sendMessageChunk(messageId, chunk)
                                    }
                                },
                                onError = { errorMsg ->
                                    ApplicationManager.getApplication().invokeLater {
                                        bridge.sendMessage("error", errorMsg, messageId)
                                    }
                                }
                            )
                        }

                        TaskPipeline.UnitTestReport -> {
                            UnitTestReportAgent().execute(context,
                                onSuccess = { res ->
                                    ApplicationManager.getApplication().invokeLater {
                                        bridge.sendMessage("explain", res, messageId)
                                    }
                                },
                                onChunk = { chunk ->
                                    ApplicationManager.getApplication().invokeLater {
                                        bridge.sendMessageChunk(messageId, chunk)
                                    }
                                },
                                onError = { errorMsg ->
                                    ApplicationManager.getApplication().invokeLater {
                                        if (errorMsg != "__cancelled__") {
                                            bridge.sendMessage("error", errorMsg, messageId)
                                        }
                                    }
                                }
                            )
                        }

                        TaskPipeline.DocGenerate -> {
                            DocGenerateAgent().execute(context,
                                onSuccess = { res ->
                                    ApplicationManager.getApplication().invokeLater {
                                        bridge.sendMessage("explain", res, messageId)
                                    }
                                },
                                onChunk = { chunk ->
                                    ApplicationManager.getApplication().invokeLater {
                                        bridge.sendMessageChunk(messageId, chunk)
                                    }
                                },
                                onError = { errorMsg ->
                                    ApplicationManager.getApplication().invokeLater {
                                        if (errorMsg != "__cancelled__") {
                                            bridge.sendMessage("error", errorMsg, messageId)
                                        }
                                    }
                                }
                            )
                        }

                        TaskPipeline.Chat -> {
                            // Chat 폴백: TaskAgent 재분석 없이 ChatAgent 직접 호출
                            ChatAgent().execute(context,
                                onSuccess = { res -> ApplicationManager.getApplication().invokeLater {
                                    bridge.sendMessage("chat", res, messageId) } },
                                onChunk = { chunk -> ApplicationManager.getApplication().invokeLater {
                                    bridge.sendMessageChunk(messageId, chunk) } },
                                onError = { errorMsg -> ApplicationManager.getApplication().invokeLater {
                                    if (errorMsg != "__cancelled__") bridge.sendMessage("error", errorMsg, messageId) } }
                            )
                        }

                        else -> {
                            // 4순위: Improve 파이프라인인데 코드 컨텍스트가 없으면 안내 메시지로 즉시 종료
                            val needsCode = detectedPipeline == TaskPipeline.Improve
                            val hasFiles   = (payload["files"] ?: "").isNotBlank()
                            val hasContent = editor.document.text.isNotBlank()
                            if (needsCode && !hasFiles && !hasContent) {
                                val noCodeMsg = "개선할 코드가 없습니다. 파일을 열거나 @파일을 선택해주세요."
                                bridge.sendMessage(
                                    subType  = "task_step",
                                    content  = noCodeMsg,
                                    messageId = messageId,
                                    meta     = mapOf("applyable" to "false", "isSuccess" to "true")
                                )
                                bridge.sendMessage("task_success", "완료되었습니다.", messageId)
                            } else {
                                val agent = TaskAgent(messageId, onStep, onStepStart)
                                agent.execute(
                                    context,
                                    onSuccess = { _ ->
                                        ApplicationManager.getApplication().invokeLater {
                                            bridge.sendMessage("task_success", "완료되었습니다.", messageId)
                                        }
                                    },
                                    onChunk = null,
                                    onError = { errorMsg ->
                                        ApplicationManager.getApplication().invokeLater {
                                            bridge.sendMessage("error", errorMsg, messageId)
                                        }
                                    }
                                )
                            }
                        }
                    }
                }

                // ── Apply: 에디터에 코드 쓰기 ────────────────
                "/apply" -> {
                    logger.info("Router: /apply 분기 → EditorApplyService")
                    val messageId = payload["id"] ?: ""
                    val scope = payload["scope"] ?: ""
                    val original = payload["original"] ?: ""
                    val result = EditorApplyService.apply(project, textBody, scope, original)
                    
                    if (result.startsWith("[오류]")) {
                        bridge.sendMessage("task_progress", result, messageId)
                    } else {
                        bridge.sendMessage("apply_success", result, messageId)
                    }
                }

                // ── Diff: IDE 내장 Diff 창 띄우기 (블록 단위 적용 << 지원) ─────────────
                "/viewDiff" -> {
                    val filePath = payload["filePath"] ?: ""

                    if (filePath.isNotBlank()) {
                        // ── filePath 기반 경로: Improve Step2 Diff 버튼 ──────────────────
                        // Step2 LLM 응답(SEARCH/REPLACE 또는 풀코드)을 원본 파일에 적용하여 Diff 표시
                        logger.info("Router: /viewDiff (filePath 기반) → $filePath")
                        val localFs = com.intellij.openapi.vfs.LocalFileSystem.getInstance()
                        val vFile = localFs.findFileByPath(filePath)
                        if (vFile == null) {
                            bridge.sendMessage("error", "파일을 찾을 수 없습니다: $filePath")
                            return@invokeLater
                        }
                        // 닫혀 있으면 다시 열기
                        FileEditorManager.getInstance(project).openFile(vFile, false)
                        val document = com.intellij.openapi.fileEditor.FileDocumentManager.getInstance().getDocument(vFile)
                        if (document == null) {
                            bridge.sendMessage("error", "파일 내용을 읽을 수 없습니다.")
                            return@invokeLater
                        }
                        val originalText = document.text
                        // SEARCH/REPLACE 적용 → 실패 시 코드 블록 추출 → 최후엔 원문 그대로
                        val rightFullText = EditorApplyService.applySearchReplace(originalText, textBody)
                            ?: EditorApplyService.extractCodeBlock(textBody).takeIf { it.isNotBlank() }
                            ?: textBody
                        EditorDiffService.showDiff(project, vFile, rightFullText, "AI 코드 개선 제안 (${vFile.name})")
                        return@invokeLater
                    }

                    // ── 기존 scope 기반 경로 ───────────────────────────────────────────
                    val original = payload["original"] ?: ""
                    val modified = payload["modified"] ?: ""
                    val scope    = payload["scope"] ?: "File"

                    if (original == modified && original.isNotBlank()) {
                        logger.warn("Router: /viewDiff 무시됨 → original과 modified가 완벽히 동일합니다.")
                        bridge.sendMessage("task_progress", "⚠️ 원본과 개선된 코드가 동일하여 Diff를 열 수 없습니다.")
                        return@invokeLater
                    }

                    val fileEditorManager = FileEditorManager.getInstance(project)
                    val targetFile = fileEditorManager.openFiles.firstOrNull { it.name == scope }
                        ?: fileEditorManager.selectedTextEditor?.virtualFile

                    if (targetFile == null) {
                        logger.warn("Router: /viewDiff 대상을 찾을 수 없음 (scope=$scope)")
                        bridge.sendMessage("error", "적용 대상 파일($scope)을 찾을 수 없어 Diff 뷰어를 열 수 없습니다.")
                        return@invokeLater
                    }

                    val document = com.intellij.openapi.fileEditor.FileDocumentManager.getInstance().getDocument(targetFile)
                    if (document == null) {
                        bridge.sendMessage("error", "해당 파일의 내용을 읽을 수 없습니다.")
                        return@invokeLater
                    }

                    val fullOriginalText = document.text
                    val rightFullText = if (original.isNotBlank() && original != modified) {
                        fullOriginalText.replaceFirst(original, modified)
                    } else {
                        modified
                    }

                    EditorDiffService.showDiff(project, targetFile, rightFullText, "AI 코드 개선 제안 ($scope)")
                }

                // [이전 코드 백업 - 선택 영역 SimpleDiff 2-way 비교, 드래그 케이스도 3-way Diff로 대체됨]
                // "/viewDiffSimple" -> {
                //     logger.info("Router: /viewDiffSimple 분기 → SimpleDiffRequest")
                //     val originalCode = payload["originalCode"] ?: ""
                //     // SEARCH/REPLACE 적용 시도 → 코드 블록 추출 → 원문 순으로 fallback
                //     val rightText = EditorApplyService.applySearchReplace(originalCode, textBody)
                //         ?: EditorApplyService.extractCodeBlock(textBody).takeIf { it.isNotBlank() }
                //         ?: textBody
                //     val factory = com.intellij.diff.DiffContentFactory.getInstance()
                //     val request = com.intellij.diff.requests.SimpleDiffRequest(
                //         "AI 코드 개선 제안 (선택 영역)",
                //         factory.create(originalCode),
                //         factory.create(rightText),
                //         "원본 선택 코드",
                //         "개선된 코드"
                //     )
                //     com.intellij.diff.DiffManager.getInstance().showDiff(project, request)
                // }

                // ── Undo: IDE 기본 Undo 실행 (단축키 Ctrl+Z와 동일) ──────────────
                "/undo" -> {
                    logger.info("Router: /undo 분기 → IDE 기본 Undo (UndoManager) 실행")
                    val messageId = payload["id"] ?: ""
                    
                    val fileEditorManager = com.intellij.openapi.fileEditor.FileEditorManager.getInstance(project)
                    val selectedEditor = fileEditorManager.selectedEditor
                    
                    if (selectedEditor != null) {
                        val undoManager = com.intellij.openapi.command.undo.UndoManager.getInstance(project)
                        if (undoManager.isUndoAvailable(selectedEditor)) {
                            // Undo는 EDT에서 실행되어야 함
                            ApplicationManager.getApplication().invokeLater {
                                undoManager.undo(selectedEditor)
                                logger.info("Router: Undo 실행 성공")
                                bridge.sendMessage("undo_success", "에디터 적용 사항이 취소되었습니다. (Undo)", messageId)
                            }
                        } else {
                            logger.warn("Router: Undo 불가능한 상태")
                            bridge.sendMessage("error", "취소(Undo)할 내역이 없습니다.", messageId)
                        }
                    } else {
                        bridge.sendMessage("error", "활성화된 에디터를 찾을 수 없습니다.")
                    }
                }

                // ── SaveMarkdown: 분석 텍스트를 Markdown 파일로 저장 ──────────
                "/saveMarkdown" -> {
                    logger.info("Router: /saveMarkdown → 파일 저장 다이얼로그 실행")
                    val content = payload["content"] ?: textBody
                    if (content.isBlank()) {
                        bridge.sendMessage("error", "저장할 내용이 없습니다.")
                        return@invokeLater
                    }
                    ApplicationManager.getApplication().invokeLater {
                        val descriptor = com.intellij.openapi.fileChooser.FileSaverDescriptor(
                            "분석 결과 저장",
                            "Markdown 파일로 저장합니다.",
                            "md"
                        )
                        val dialog = com.intellij.openapi.fileChooser.FileChooserFactory.getInstance()
                            .createSaveFileDialog(descriptor, project)
                        val projectBase = com.intellij.openapi.vfs.LocalFileSystem.getInstance()
                            .findFileByPath(project.basePath ?: "")
                        val result = dialog.save(projectBase, "analysis_result.md")
                        if (result != null) {
                            try {
                                // 사용자가 선택한 외부 파일이므로 VFS 대신 java.io.File 로 직접 쓴다.
                                // (VfsUtil.saveText 는 write-action 요구 → EDT 에서 예외 → 빈 파일 남음)
                                val file = result.file
                                file.parentFile?.mkdirs()
                                file.writeText(content, Charsets.UTF_8)
                                com.intellij.openapi.vfs.LocalFileSystem.getInstance().refreshAndFindFileByIoFile(file)
                                logger.info("Router: Markdown 저장 완료 → ${file.absolutePath} (${content.length}자)")
                            } catch (e: Exception) {
                                logger.error("Router: Markdown 저장 실패", e)
                                bridge.sendMessage("error", "파일 저장 중 오류가 발생했습니다: ${e.message}")
                            }
                        }
                    }
                }

                // ── Cancel: 실행 중인 요청 취소 ──────────────
                "/cancel" -> {
                    // activeMessageId를 먼저 읽어둔 뒤 cancel — 취소 후에는 null로 초기화되므로 순서 중요
                    val activeId = TaskCancellationToken.activeMessageId
                    logger.info("Router: /cancel → TaskCancellationToken.cancel() (activeMessageId=$activeId)")
                    TaskCancellationToken.cancel()
                    bridge.sendMessage("task_cancelled", "⛔ 작업이 취소되었습니다.", activeId)
                }

                // ── Settings: 네이티브 설정 창 열기 ──────────────
                "/openSettings" -> {
                    logger.info("Router: /openSettings → ShowSettingsUtil 실행")
                    com.intellij.openapi.options.ShowSettingsUtil.getInstance().showSettingsDialog(project, "iXpert AI Assistant")
                }

                "/openWelcome" -> {
                    logger.info("Router: /openWelcome → WelcomeDialog 표시")
                    ApplicationManager.getApplication().invokeLater {
                        net.ib.ixpert.ops.wuwagent.ui.WelcomeDialog(project).show()
                    }
                }

                // ── Alert: WebView에서 네이티브 메시지 박스 띄우기 ──────────────
                "/alert" -> {
                    val title = payload["title"] ?: "iXpert AI Assistant"
                    val msg = payload["message"] ?: textBody
                    val type = payload["type"] ?: "info"
                    
                    logger.info("Router: /alert 수신 (type=$type, title=$title)")
                    if (type == "error") {
                        com.intellij.openapi.ui.Messages.showErrorDialog(project, msg, title)
                    } else {
                        com.intellij.openapi.ui.Messages.showInfoMessage(project, msg, title)
                    }
                }

                // ── Test Connection: Ollama 서버 연결 테스트 ──────────────
                "/testConnection" -> {
                    val settings = net.ib.ixpert.ops.wuwagent.setting.SettingsState.getInstance().state
                    val defaultUrl = when (settings.apiType) {
                        net.ib.ixpert.ops.wuwagent.setting.SettingsState.ApiType.OLLAMA -> settings.ollamaServerUrl
                        net.ib.ixpert.ops.wuwagent.setting.SettingsState.ApiType.AIPRO -> settings.aiproServerUrl
                        else -> settings.openaiServerUrl
                    }
                    val baseUrl = payload["baseUrl"] ?: defaultUrl
                    val apiKey = payload["apiKey"] ?: settings.effectiveApiKey()
                    logger.info("Router: /testConnection 실행 (baseUrl=$baseUrl)")
                    net.ib.ixpert.ops.wuwagent.service.WuwLlmService.testConnection(null, baseUrl, apiKey)
                }

                // ── Fetch Models: 모델 리스트 조회 ──────────────
                "/fetchModels" -> {
                    val settings = net.ib.ixpert.ops.wuwagent.setting.SettingsState.getInstance().state
                    val defaultUrl = when (settings.apiType) {
                        net.ib.ixpert.ops.wuwagent.setting.SettingsState.ApiType.OLLAMA -> settings.ollamaServerUrl
                        net.ib.ixpert.ops.wuwagent.setting.SettingsState.ApiType.AIPRO -> settings.aiproServerUrl
                        else -> settings.openaiServerUrl
                    }
                    val baseUrl = payload["baseUrl"] ?: defaultUrl
                    val apiKey = payload["apiKey"] ?: settings.effectiveApiKey()
                    logger.info("Router: /fetchModels 실행 (baseUrl=$baseUrl)")
                    
                    ApplicationManager.getApplication().executeOnPooledThread {
                        val models = net.ib.ixpert.ops.wuwagent.agent.SettingsAgent.fetchModelsSilent(baseUrl, apiKey)
                        ApplicationManager.getApplication().invokeLater {
                            if (models != null) {
                                bridge.sendMessage("fetched_models", models.joinToString(","))
                            } else {
                                bridge.sendMessage("fetched_models_error", "모델 조회 실패")
                            }
                        }
                    }
                }

                // ── Change Model: 즉시 모델명 변경 ──────────────
                "/changeModel" -> {
                    val targetModel = payload["model"]
                    if (targetModel.isNullOrBlank()) {
                        bridge.sendMessage("fetched_models_error", "변경할 모델명이 없습니다.")
                        return@invokeLater
                    }
                    val settings = net.ib.ixpert.ops.wuwagent.setting.SettingsState.getInstance().state
                    settings.model = targetModel
                    logger.info("Router: 모델 변경 성공 → $targetModel")

                    com.intellij.openapi.project.ProjectManager.getInstance().openProjects.forEach { p ->
                        net.ib.ixpert.ops.wuwagent.ui.bridge.JcefBridge.getInstance(p).sendMessage("selected_model", targetModel)
                    }
                }

                // ── Chat History: 대화 저장 ──────────────
                "/saveChat" -> {
                    val id = payload["id"] ?: return@invokeLater
                    val title = payload["title"] ?: ""
                    val messages = payload["messages"] ?: "[]"
                    println("saveChat 수신: id=$id, title=$title")
                    ApplicationManager.getApplication().executeOnPooledThread {
                        net.ib.ixpert.ops.wuwagent.service.ChatHistoryService.saveChat(id, title, messages)
                    }
                }

                // ── Chat History: 마지막 채팅 자동 복원 ──────────────
                "/loadLastChat" -> {
                    println("loadLastChat 수신됨")
                    ApplicationManager.getApplication().executeOnPooledThread {
                        val json = net.ib.ixpert.ops.wuwagent.service.ChatHistoryService.loadLastChat()
                        println("loadLastChat 결과: ${if (json != null) "성공 (${json.length}bytes)" else "없음"}")
                        if (json != null) {
                            ApplicationManager.getApplication().invokeLater {
                                bridge.sendMessage("chat_loaded", json)
                            }
                        }
                    }
                }

                // ── Chat History: 대화 불러오기 ──────────────
                "/loadChat" -> {
                    val id = payload["id"] ?: return@invokeLater
                    println("loadChat 수신: id=$id")
                    ApplicationManager.getApplication().executeOnPooledThread {
                        val json = net.ib.ixpert.ops.wuwagent.service.ChatHistoryService.loadChat(id)
                        println("loadChat 파일 읽기 결과: ${if (json != null) "성공 (${json.length}bytes)" else "파일 없음"}")
                        ApplicationManager.getApplication().invokeLater {
                            if (json != null) {
                                println("loadChat bridge 전송: chat_loaded")
                                bridge.sendMessage("chat_loaded", json)
                            } else {
                                bridge.sendMessage("error", "채팅 기록을 불러올 수 없습니다.")
                            }
                        }
                    }
                }

                // ── Chat History: 대화 목록 조회 ──────────────
                "/listChats" -> {
                    ApplicationManager.getApplication().executeOnPooledThread {
                        val json = net.ib.ixpert.ops.wuwagent.service.ChatHistoryService.listChats()
                        ApplicationManager.getApplication().invokeLater {
                            bridge.sendMessage("chat_list", json)
                        }
                    }
                }

                // ── Chat History: 대화 삭제 ──────────────
                "/deleteChat" -> {
                    val id = payload["id"] ?: return@invokeLater
                    ApplicationManager.getApplication().executeOnPooledThread {
                        net.ib.ixpert.ops.wuwagent.service.ChatHistoryService.deleteChat(id)
                    }
                }

                // ── Open In Editor: 파일 경로로 IDE 에디터 열기 ──────────────
                "/openInEditor" -> {
                    val filePath = payload["filePath"] ?: textBody
                    logger.info("Router: /openInEditor → $filePath (line=${payload["line"]})")
                    if (filePath.isBlank()) {
                        bridge.sendMessage("error", "파일 경로가 없습니다.")
                        return@invokeLater
                    }
                    val fileObj = java.io.File(filePath)
                    val resolvedPath = if (fileObj.isAbsolute) {
                        fileObj.absolutePath
                    } else {
                        java.io.File(project.basePath ?: "", filePath).absolutePath
                    }.replace('\\', '/')

                    val lfs = com.intellij.openapi.vfs.LocalFileSystem.getInstance()
                    val vFile = lfs.findFileByPath(resolvedPath) ?: lfs.refreshAndFindFileByPath(resolvedPath)
                    if (vFile == null) {
                        logger.warn("Router: 파일을 찾을 수 없음 → $resolvedPath (raw: $filePath)")
                        com.intellij.openapi.ui.Messages.showInfoMessage(
                            project,
                            "파일을 찾을 수 없습니다:\n$filePath",
                            "iXpert AI Assistant"
                        )
                        return@invokeLater
                    }

                    val requestedLine = payload["line"]?.toIntOrNull()
                    val lineCount = if (requestedLine != null && requestedLine > 0) {
                        ApplicationManager.getApplication().runReadAction(
                            com.intellij.openapi.util.Computable {
                                com.intellij.openapi.fileEditor.FileDocumentManager.getInstance().getDocument(vFile)?.lineCount
                            }
                        )
                    } else null

                    if (requestedLine != null && requestedLine > 0 && lineCount != null && requestedLine <= lineCount) {
                        // OpenFileDescriptor는 0-based 라인 번호를 받음
                        com.intellij.openapi.fileEditor.OpenFileDescriptor(project, vFile, requestedLine - 1, 0).navigate(true)
                    } else {
                        FileEditorManager.getInstance(project).openFile(vFile, true)
                    }
                }

                else -> {
                    logger.warn("Router: 정의되지 않은 명령어 수신 → $command")
                    bridge.sendMessage("error", "알 수 없는 명령어: $command")
                }
            }
        }
    }

    /** 작업 요약(화면 표시 전용)을 턴 응답과 따로 만들어 같은 카드에 채운다. 새 턴·확정이 오면 이전 요약은 폐기된다. */
    private fun scheduleTaskSummary(
        bridge: JcefBridge,
        engine: net.ib.ixpert.ops.wuwagent.agent.clarify.Stage0ClarificationEngine,
        state: net.ib.ixpert.ops.wuwagent.agent.clarify.model.Stage0State,
        messageId: String,
        project: Project? = null
    ): Int {
        fun send(payload: Map<String, Any>) {
            val json = com.google.gson.Gson().toJson(payload)
            // 요약 전송도 활동이다: 세션 유효 시간은 마지막 활동부터 센다
            project?.let { net.ib.ixpert.ops.wuwagent.agent.clarify.AnalyzeSessionManager.touch(it) }
            ApplicationManager.getApplication().invokeLater {
                bridge.sendMessage("analyze_clarify_summary", json, messageId)
            }
        }
        return engine.summaryScheduler.schedule(
            state,
            fail = { turn -> send(mapOf("turn" to turn, "failed" to true)) }
        ) { turn, summary -> send(mapOf("turn" to turn, "taskSummary" to summary)) }
    }

    /**
     * 정제문이 만들어진 뒤 분석을 시작하기 전의 흐름: 정제문 확인 카드 → 저장 → Stage 1 분석.
     * 카드 응답이 없거나(대기 시간 초과) 브리지가 없으면 정제문을 그대로 쓰고 이전과 같이 진행한다. 취소하면 분석을 시작하지 않고 안내만 보낸다.
     * 응답을 기다리므로 EDT가 아닌 스레드에서 불러야 한다.
     */
    private fun continueAfterClarify(
        project: Project,
        bridge: JcefBridge,
        deferred: net.ib.ixpert.ops.wuwagent.agent.clarify.Stage0ClarificationEngine.DeferredClarifyIntent,
        messageId: String
    ) {
        // 카드는 정제문만 있는 인텐트로 보내고, 제약 추출 완료는 카드 응답 뒤(complete)에 기다린다(B-84 0). 추출 실패 안내도 그때 정해진다.
        val intentBuild = deferred.early
        var constraintNotice: String? = null
        pendingDeferred = deferred
        val projectBase = java.io.File(project.basePath ?: "")
        println("[RefineGate] rid=${Integer.toHexString(intentBuild.intent.originalRequirement.hashCode())} 브리지 판정: project null=false, 브리지 null=false → 카드 요청 messageId=$messageId")
        try {
            net.ib.ixpert.ops.wuwagent.agent.clarify.RefinedRequirementGate.handoff(
                intent = intentBuild.intent,
                // 카드 요청 식별자(rid + messageId): 응답이 지금 기다리는 요청의 것인지 가린다(B-85 1 F)
                bridge = net.ib.ixpert.ops.wuwagent.agent.JcefRefinedRequirementConfirmationBridge(
                    project, requestId = "${Integer.toHexString(intentBuild.intent.originalRequirement.hashCode())}:$messageId"
                ),
                save = { clarifyIntent ->
                    try {
                        val savedFile = net.ib.ixpert.ops.wuwagent.agent.clarify.ClarifyIntentStore.saveIntent(projectBase, clarifyIntent)
                        logger.info("Clarify intent saved to: ${savedFile.absolutePath}")
                    } catch (e: Exception) {
                        logger.warn("Clarify intent save failed (recording only): ${e.message}")
                    }
                },
                // 곧바로 Stage 1 (/analyze) 영향도 분석 파이프라인 자동 실행 (executeAnalyzePipeline 내부의 AnalyzeInputResolver.resolve 위임)
                analyze = { clarifyIntent ->
                    executeAnalyzePipeline(project, bridge, clarifyIntent.originalRequirement, messageId, clarifyIntent, constraintNotice)
                },
                decisionNote = deferred.decisionNote,
                complete = { edited ->
                    val waitStartMs = System.currentTimeMillis()
                    val done = deferred.complete(edited)
                    constraintNotice = done.constraintNotice
                    println("[RefineGate] 카드 응답 뒤 제약 추출 대기 ${System.currentTimeMillis() - waitStartMs}ms (${net.ib.ixpert.ops.wuwagent.agent.ConfirmClock.sinceText()})")
                    done.intent
                },
                // 오류가 아닌 안내 메시지(error 형식을 쓰지 않는다)
                onCancelled = {
                    deferred.cancel()
                    println("[RefineGate] rid=${Integer.toHexString(intentBuild.intent.originalRequirement.hashCode())} 취소 → 분석을 시작하지 않고 안내(analyze_notice)만 보냅니다")
                    ApplicationManager.getApplication().invokeLater {
                        bridge.sendMessage("analyze_notice", "분석을 취소했습니다.", "analyze_notice_${System.currentTimeMillis()}")
                    }
                }
                // onSuperseded: 새 /clarify가 이 확인을 대신했다. 분석도 안내도 없다(기본 동작)
            )
        } finally {
            if (pendingDeferred === deferred) pendingDeferred = null
            net.ib.ixpert.ops.wuwagent.agent.JcefRefinedRequirementConfirmationBridge.endHandoff(project.locationHash)
        }
    }

    private fun executeAnalyzePipeline(
        project: Project,
        bridge: JcefBridge,
        rawInput: String,
        messageId: String,
        inMemoryClarifyIntent: net.ib.ixpert.ops.wuwagent.agent.clarify.model.ClarifyIntent?,
        // 최종 제약 추출 실패 안내(이 세션에서 아직 알리지 않았을 때만 있다). 분석 결과 맨 앞에 한 줄로 보인다.
        constraintNotice: String? = null
    ) {
        // 분석마다 새 취소 범위를 쓴다: 앞선 /cancel(분석이 없을 때 눌린 정지 버튼 등)이 이 분석의 LLM 호출을 모두 끊지 않게 한다(B-78)
        TaskCancellationToken.beginScope()
        bridge.sendMessage("analyze_start", "🔍 프로젝트 코드 구조를 바탕으로 영향받는 파일 분석을 시작합니다...", messageId)
        constraintNotice?.let { bridge.sendMessageChunk(messageId, it + "\n\n") }

        ApplicationManager.getApplication().executeOnPooledThread {
            try {
                val graphLoader = project.getService(net.ib.ixpert.ops.wuwagent.service.metagraph.consumer.GraphLoader::class.java)
                val projectGraph = graphLoader.loadGraph(level1Only = true) ?: throw IllegalStateException("메타그래프를 찾을 수 없습니다. 먼저 /metagraph 명령어로 그래프를 생성해주세요.")

                val projectBase = java.io.File(project.basePath ?: "")

                // 1. 입력 및 인텐트 계약 확정 (Clarify 메모리 인계 시에만 소비, 단독 /analyze 시 사용자 입력 100% 최우선 보장 및 디스크 stale intent 무시)
                val resolvedInput = net.ib.ixpert.ops.wuwagent.agent.clarify.AnalyzeInputResolver.resolve(
                    rawInput = rawInput,
                    inMemoryIntent = inMemoryClarifyIntent
                )
                val clarifyIntent = resolvedInput.effectiveIntent
                val initialRequirement = resolvedInput.effectiveRequirement
                println("[RefineGate] rid=${Integer.toHexString((inMemoryClarifyIntent?.originalRequirement ?: rawInput).hashCode())} 분석 시작 직전 SR(${initialRequirement.length}자, ${if (inMemoryClarifyIntent != null) "clarify 경유" else "/analyze 직접"}): ${initialRequirement.take(80).replace("\n", " ")}")

                // 2. 단독 실행 시 stale contract 무차별 유입 방지 (previousContract = null 격리)
                val previousContract: net.ib.ixpert.ops.wuwagent.agent.clarify.model.Stage0TransitionContract? = null

                val client = net.ib.ixpert.ops.wuwagent.service.WuwLlmService.getClient()
                val pipeline = net.ib.ixpert.ops.wuwagent.agent.RequirementAnalysisPipeline(project, client)

                val result = kotlinx.coroutines.runBlocking {
                    pipeline.analyze(
                        primaryReq = initialRequirement, 
                        secondaryReq = "", 
                        projectGraph = projectGraph,
                        clarifyIntent = clarifyIntent,
                        previousContract = previousContract,
                        projectRoot = projectBase,
                        analyzeInput = resolvedInput
                    ) { chunk ->
                        ApplicationManager.getApplication().invokeLater {
                            bridge.sendMessageChunk(messageId, chunk)
                        }
                    }
                }

                ApplicationManager.getApplication().invokeLater {
                    // 탐색기·검증기 대체 경로로 끝났다: 결과 표와 /implement 안내 없이 안내와 "다시 시도"만 보낸다
                    // B-87 (다)-1c: chat·analyze_removed·analyze_incomplete는 청크와 같은 invokeLater 큐로 보낸다(ResultMessageSender)
                    val resultSender = ResultMessageSender(BridgeResultSink(bridge))
                    if (result.incomplete) {
                        resultSender.finishIncomplete(
                            messageId,
                            com.google.gson.Gson().toJson(
                                buildMap<String, String> {
                                    put("requirement", result.retryRequirement ?: initialRequirement)
                                    // 같은 인텐트(제외 파일, 제약, 정제문)로 다시 시작하도록 인텐트를 메모리에 보관하고 키를 보낸다(인텐트 없이 시작한 분석은 키 없음)
                                    if (inMemoryClarifyIntent != null) {
                                        put("retryKey", net.ib.ixpert.ops.wuwagent.agent.clarify.IncompleteAnalysisStore.put(rawInput, inMemoryClarifyIntent))
                                    }
                                }
                            )
                        )
                        return@invokeLater
                    }
                    var resultExtraText: String? = null
                    if (result.targetFiles.isNotEmpty()) {
                        var extraText = ""
                        
                        val hasCorrections = result.targetFiles.any { it.description.contains("[AI 교정") || it.description.contains("[경고") }
                        if (hasCorrections) {
                            extraText += "\n\n> 🤖 **TargetFileValidator 자동 교정 결과**\n"
                            extraText += "> LLM의 환각이 감지되어 실제 프로젝트 메타그래프 기반으로 아래와 같이 안전하게 교정되었습니다.\n\n"
                            extraText += "| 순서 | 파일 경로 | 유형 | 작업 내용 |\n"
                            extraText += "|:---:|:---|:---:|:---|\n"
                            result.targetFiles.forEach { file ->
                                extraText += "| ${file.order} | ${file.path} | **${file.type}** | ${net.ib.ixpert.ops.wuwagent.agent.AnalysisResultWording.description(file.description)} |\n"
                            }
                        }

                        // 거부 항목 요약 노출
                        if (previousContract != null && previousContract.rejectedExistingRefs.isNotEmpty()) {
                            extraText += "\n\n> 🚫 **사용자 거부로 배제된 파일 (${previousContract.rejectedExistingRefs.size}건)**\n"
                            previousContract.rejectedExistingRefs.forEach { rej ->
                                extraText += "> - `${rej.filePath}`\n"
                            }
                        }

                        // 경고(확인 안 됨)가 있으면 /implement 안내 앞에 확인 요청 한 줄(/implement 자체를 막지는 않는다)
                        if (result.confirmItems.isNotEmpty()) {
                            extraText += "\n\n> ⚠️ **" + net.ib.ixpert.ops.wuwagent.agent.ClaimedFieldCheck.implementCaution(result.confirmItems) + "**"
                        }
                        // 답으로 해소된 항목의 ℹ️ 안내는 분석 요약의 경고 자리(RequirementAnalysisPipeline)에서 한 번만 보인다(B-79)
                        extraText += "\n\n---\n**" + net.ib.ixpert.ops.wuwagent.agent.ClaimedFieldCheck.implementHint(result.confirmItems) + "**"
                        resultExtraText = extraText
                    }
                    // 추가 본문 청크 → chat(스트리밍 종료 신호) → analyze_removed 순서를 지킨다. 빠진 후보 목록은 마크다운 출력을 바꾸지 않는 별도 메시지이고, 목록이 비었거나 없으면 보내지 않는다.
                    resultSender.finishResult(messageId, resultExtraText, RemovedCandidatesMessages.analyzeRemovedPayload(result.removedCandidates))
                }
            } catch (e: Exception) {
                logger.error("RequirementAnalysisPipeline Error", e)
                ApplicationManager.getApplication().invokeLater {
                    bridge.sendMessage("error", "요구사항 분석 중 오류가 발생했습니다: ${e.message}", messageId)
                }
            }
        }
    }
}

/**
 * 웹뷰로 보내는 "빠진 후보" 메시지 본문. 순서는 백엔드가 만든 그대로(USER_EXCLUDED 먼저, 나머지는 카드 순위 순)이고 화면에서 다시 정렬하지 않는다.
 */
object RemovedCandidatesMessages {
    private val gson = com.google.gson.Gson()

    /** analyze_removed 본문: {"candidates":[{"path","source","stageRank"(없으면 생략),"reason"(없으면 생략)}]}. 목록이 없거나 비면 null(메시지를 보내지 않는다, 옛 결과 호환). */
    fun analyzeRemovedPayload(candidates: List<net.ib.ixpert.ops.wuwagent.agent.RemovedCandidate>?): String? =
        if (candidates.isNullOrEmpty()) null else gson.toJson(mapOf("candidates" to candidates))

    /** analyze_restore 본문: 되살린 경로, 무시한 경로, 남은 후보 목록(되살린 뒤의 최종 상태). */
    fun restoreReplyPayload(outcome: net.ib.ixpert.ops.wuwagent.agent.RestoreOutcome): String =
        gson.toJson(
            mapOf(
                "restored" to outcome.restored,
                "ignored" to outcome.ignored,
                "removedCandidates" to (outcome.result?.removedCandidates ?: emptyList())
            )
        )
}
