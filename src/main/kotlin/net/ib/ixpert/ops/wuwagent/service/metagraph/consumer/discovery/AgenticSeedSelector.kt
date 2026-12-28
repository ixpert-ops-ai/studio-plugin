package net.ib.ixpert.ops.wuwagent.service.metagraph.consumer.discovery

import com.google.gson.Gson
import net.ib.ixpert.ops.wuwagent.client.LLMClient
import net.ib.ixpert.ops.wuwagent.model.ChatMessage
import net.ib.ixpert.ops.wuwagent.model.ToolDefinition
import net.ib.ixpert.ops.wuwagent.model.FunctionDefinition
import net.ib.ixpert.ops.wuwagent.model.FunctionParameters
import net.ib.ixpert.ops.wuwagent.model.PropertyDefinition
import net.ib.ixpert.ops.wuwagent.agent.L1ClarificationBridge
import net.ib.ixpert.ops.wuwagent.agent.TaskCancellationToken
import net.ib.ixpert.ops.wuwagent.service.metagraph.model.ProjectGraphQueryable
import net.ib.ixpert.ops.wuwagent.service.metagraph.model.FileNode

class AgenticSeedSelector(
    private val llmClient: LLMClient,
    private val projectBasePath: String? = null,
    private val clarificationBridge: L1ClarificationBridge? = null,
    // B-83 4: Stage 0에서 확인한 사실 블록(ClaimedFieldCheck.explorerFacts). null이면 종전과 같다.
    private val factsBlock: String? = null
) : SeedSelector {

    private val gson = Gson()

    override fun selectSeeds(srText: String, graph: ProjectGraphQueryable): SeedSelectionResult {
        println("\n================================================================")
        println("   [AgenticGraphExplorer] Starting Autonomous Graph Search Loop")
        println("================================================================")
        println("SR: $srText")

        val toolsEngine = AgenticGraphTools(graph, srText = srText)
        val toolDefinitions = AgenticGraphTools.DEFINITIONS

        val systemPrompt = """
            당신은 시스템의 소스코드 및 메타그래프를 능동적으로 탐색하는 전문 AI 분석 에이전트입니다.
            주어진 요구사항(SR)을 분석하여, 기능을 구현하거나 수정하는 데 반드시 필요한 핵심 Seed 클래스들을 찾아내야 합니다.
            
            당신에게는 4개의 그래프 탐색 도구가 제공됩니다:
            1. search_graph_nodes(query, domain_hint): 메타그래프에서 클래스명(약어/CamelCase), 한글 주석/로컬명, 메서드명을 3-Tier 구조 매칭으로 검색합니다.
            2. inspect_node_detail(class_name): 특정 클래스의 메서드, 주석, 호출하는 클래스(dependsOn) 및 호출받는 클래스(dependedBy)를 상세 조회합니다.
            3. expand_connected_nodes(class_name, direction, max_hops): 기준 클래스로부터 연결된 호출/참조 체인을 확장합니다.
            4. confirm_final_seeds(seed_classes, rationale): 탐색 결과를 종합하여 최종 Seed 클래스들을 확정하고 탐색을 완료합니다.
            
            [도메인 무관 상태 전이 및 턴 규율]
            - 탐색은 반드시 3단계 전이 흐름(Search -> Inspect -> Confirm)으로 진행해야 합니다:
              1단계 (Search): 요구사항(SR)의 핵심 도메인 명사를 식별하고, 이를 영어 단어로 번역하여 검색어에 반드시 포함시킵니다.
                * 코드베이스의 클래스명은 대부분 영어(CamelCase)이므로, 한글 검색어만으로는 매칭에 실패합니다. 도메인을 나타내는 명사를 영어로 옮겨 검색하세요.
                * '관리', '조회', '등록', '화면' 같은 범용 동작/보조 단어보다, 그 기능의 핵심 대상이 되는 고유 도메인 명사를 우선 번역하세요.
                * 확실히 아는 번역어만 사용하고, 시스템 고유 코드나 프로젝트 약어는 추측하여 지어내지 마세요. 그런 코드성 노드는 후속 Inspect/Expand 단계에서 의존관계를 통해 자연히 도달됩니다.
                * 검색 결과가 요구사항과 무관해 보이거나 상위 결과 점수가 모두 동일하게 낮으면, 이는 매칭 실패 신호입니다. 다른 영어 번역어나 동의어로 즉시 재검색하세요.
              2단계 (Inspect & Verify): 검색 결과 목록에서 요구사항과 관련된 유력한 핵심 후보 클래스(Service, BIZ, VO 등)를 선택하여 `inspect_node_detail` 또는 `expand_connected_nodes`로 세부 메서드/의존관계를 확인합니다.
              3단계 (Confirm): `inspect_node_detail`로 후보를 확인한 후에는 불필요한 추가 검색을 멈추고 즉시 `confirm_final_seeds`를 호출하여 핵심 업무 클래스 1~4개를 최종 확정하고 탐색을 종료하세요.
            - 요구사항(SR)에 '신규 개발', '신규 생성' 등의 표현이 있더라도, 시스템 메타그래프에 이미 존재하는 관련 기준 클래스(Controller, Service, BIZ, Repository, VO/DTO 등)를 계층에 구애받지 않고 폭넓게 Seed 후보로 확정하세요.
            - 공통 유틸리티(StringUtil, ConstantUtil 등)나 단순 로그 클래스는 Seed로 확정하지 말고, 실제 비즈니스 로직을 수행하는 서비스(Service/SVC), BIZ, VO 클래스를 Seed로 확정하세요.
            - 각 턴의 탐색 결과는 사용자에게 제시되며, 사용자가 자유로운 형식의 피드백을 줄 수 있습니다. 피드백이 오면 그 의도를 해석해 다음 도구 호출에 반영하되, 피드백이 없으면 자율적으로 탐색을 이어가세요.
            
            [도구 호출 시 설명 작성 지침]
            - 도구를 호출할 때, 이번 탐색/검색의 의도, 발견된 결과에 대한 해석, 그리고 다음에 무엇을 할 것인지에 대한 간결한 설명(1~3문장)을 assistant 메시지 텍스트로 함께 작성하세요.
        """.trimIndent()

        val messages = mutableListOf(
            // B-83 4: Stage 0에서 확인한 사실(없는 것으로 확인된 항목, 읽은 범위, 사용자 답변)이 있으면 SR 뒤에 사실 블록으로 붙인다. 사실이 없으면 종전 메시지와 바이트까지 같다.
            ChatMessage(role = "user", content = "요구사항(SR):\n$srText\n\n${if (factsBlock.isNullOrBlank()) "" else factsBlock + "\n\n"}위 요구사항을 분석하여 핵심 Seed 클래스들을 탐색하고 확정해주세요. 도메인 명사를 영어로 번역한 키워드를 포함하여 탐색을 시작하세요.")
        )

        // B-83 3: 하네스(IpsController 시드 10/10)와 IDE(Dao·DaoImpl 시드)의 입력 차이를 확정하기 위한 입력 기록. 탐색기가 받는 사용자 메시지 전문(SR과 안내문)과 시스템 프롬프트·그래프 규모의 해시를 남긴다.
        // 사용자 SR 문장은 이미 위의 "SR:" 줄에 남는 값이고, 소스 본문은 들어 있지 않다.
        println("[ExplorerInput] userMessage(${(messages.first().content ?: "").length}자)=${(messages.first().content ?: "").replace("\n", "\\n")}")
        println("[ExplorerInput] systemPromptHash=${Integer.toHexString(systemPrompt.hashCode())} graphFiles=${graph.files.size} resources=${graph.resourceNodes.size} bridge=${clarificationBridge != null} projectBasePath=${projectBasePath != null} temperature=0.0")

        val searchTool = toolDefinitions.find { it.function.name == "search_graph_nodes" }!!
        val inspectTool = toolDefinitions.find { it.function.name == "inspect_node_detail" }!!
        val expandTool = toolDefinitions.find { it.function.name == "expand_connected_nodes" }!!
        val confirmTool = toolDefinitions.find { it.function.name == "confirm_final_seeds" }!!

        val phase1Tools = listOf(searchTool, inspectTool, expandTool, confirmTool)

        var finalSeeds = listOf<String>()
        var finalRationale = "기본 탐색 완료"
        val maxTurns = 10
        var totalSearchCount = 0
        val executedQueries = mutableSetOf<String>()
        val accumulatedTopCandidates = linkedMapOf<String, Double>()

        // B-84 1: 소요 시간 분리(총 ms, 턴별 LLM ms, 사용자 카드 대기 ms). 로그 전용이다.
        val explorerStartMs = System.currentTimeMillis()
        val turnLlmMs = mutableListOf<Long>()
        val cardWaitByTurnMs = mutableMapOf<Int, Long>() // B-85 7: 턴마다 힌트 카드를 기다린 시간(합계만 찍으면 여러 카드의 합이 한 카드로 읽힌다)

        for (turn in 1..maxTurns) {
            println("\n[AgenticGraphExplorer] === TURN $turn ===")
            val llmStartMs = System.currentTimeMillis()

            val activeTools = phase1Tools // 모든 턴에서 4대 도구(검색, 상세조회, 확장, 확정) 자율 사용 허용
            val activeToolChoice = "auto" // 항상 자율 판단(auto) 유지

            val response = try {
                llmClient.chatWithTools(
                    systemPrompt = systemPrompt,
                    messages = messages,
                    maxTokens = 2048,
                    tools = activeTools,
                    toolChoice = activeToolChoice,
                    temperature = 0.0
                )
            } catch (e: Exception) {
                println("[AgenticGraphExplorer] Turn $turn Error calling LLM: ${e.message}")
                break
            }

            val turnMs = System.currentTimeMillis() - llmStartMs
            turnLlmMs.add(turnMs)
            println("[LlmCall] thread=${Thread.currentThread().name} label=탐색기 Turn $turn 메시지 ${messages.size}개, 도구 호출 ${response?.choices?.firstOrNull()?.message?.toolCalls?.size ?: 0}개, ${turnMs}ms")
            val choice = response?.choices?.firstOrNull()
            val assistantMessage = choice?.message
            if (assistantMessage == null) {
                println("[AgenticGraphExplorer] Turn $turn: No response from LLM.")
                break
            }

            messages.add(assistantMessage)

            val reasoning = assistantMessage.reasoningContent
            if (!reasoning.isNullOrBlank()) {
                println("[AgenticGraphExplorer] Turn $turn Thought:\n$reasoning")
            }
            if (!assistantMessage.content.isNullOrBlank()) {
                println("[AgenticGraphExplorer] Turn $turn Message: ${assistantMessage.content}")
            }

            val toolCalls = assistantMessage.toolCalls
            if (toolCalls.isNullOrEmpty()) {
                if (assistantMessage.content.isNullOrBlank()) {
                    // content와 tool_calls가 모두 빈 응답: 서버·스트림 오류로 분류한다(모델이 도구 없이 끝낸 것이 아니다)
                    if (TaskCancellationToken.isCancelled.get()) println("[AgenticGraphExplorer] Turn $turn: 취소로 호출이 끊겨 응답이 비었습니다(서버 오류 아님).")
                    else println("[AgenticGraphExplorer] Turn $turn: [EmptyResponse] LLM 응답이 비어 있음(content·tool_calls 없음, 서버/스트림 오류로 분류).")
                } else {
                    println("[AgenticGraphExplorer] Turn $turn: LLM finished without tool calls.")
                }
                break
            }

            var confirmed = false
            var searchExecutedInTurn = false
            var lastSearchQuery = ""
            val turnCandidates = mutableListOf<Map<String, Any>>()
            val turnDomains = mutableListOf<String>()

            for (tc in toolCalls) {
                val fnName = tc.function.name
                val argsJson = tc.function.arguments
                println("\n>>> [AgenticGraphExplorer] Tool Call: $fnName")
                println(">>> Args: $argsJson")

                val toolResultString = when (fnName) {
                    "search_graph_nodes" -> {
                        val args = gson.fromJson(argsJson, Map::class.java)
                        val q = args["query"]?.toString() ?: ""
                        val hint = args["domain_hint"]?.toString()
                        val queryKey = "${q.trim().lowercase()}::${hint?.trim()?.lowercase() ?: ""}"

                        searchExecutedInTurn = true
                        lastSearchQuery = if (lastSearchQuery.isBlank()) q else "$lastSearchQuery, $q"

                        // [가드 1] 중복 쿼리 차단 가드
                        if (executedQueries.contains(queryKey)) {
                            println("<<< [Guard 1 Warning] Duplicate search query detected: '$q' (hint: $hint)")
                            gson.toJson(mapOf(
                                "warning" to "이미 실행된 검색어입니다. 동일한 검색을 반복하지 말고, 이전 검색 결과 후보 중 관련 노드를 inspect_node_detail로 확인하거나 confirm_final_seeds를 호출하세요.",
                                "status" to "DUPLICATE_QUERY"
                            ))
                        } else {
                            executedQueries.add(queryKey)
                            totalSearchCount++
                            val res = toolsEngine.searchGraphNodes(q, hint, limit = 10)
                            println("<<< Result Count: ${res.size}")
                            res.forEachIndexed { i, r ->
                                val cName = r["className"]?.toString() ?: ""
                                val score = (r["matchScore"] as? Number)?.toDouble() ?: 0.0
                                println("    ${i+1}. $cName (${r["fileType"]}) - ${r["localName"]} (Score: $score)")
                                if (cName.isNotBlank() && score > 0) {
                                    val currentMax = accumulatedTopCandidates[cName] ?: 0.0
                                    accumulatedTopCandidates[cName] = maxOf(currentMax, score)
                                }
                            }

                            if (res.isNotEmpty()) {
                                turnCandidates.addAll(res)
                                val domains = res.map { extractDomainFromPath(it["path"]?.toString() ?: "") }.filter { it.isNotBlank() }
                                turnDomains.addAll(domains)
                            }

                            if (executedQueries.size >= 3) {
                                val topCandidatesSummary = accumulatedTopCandidates.entries
                                    .sortedByDescending { it.value }
                                    .take(5)
                                    .map { it.key }
                                val responseWithGuidance = mapOf(
                                    "searchResults" to res,
                                    "guidance" to "충분한 검색이 수행되었습니다. 지금까지 발견된 유력 후보 $topCandidatesSummary 중 핵심 클래스를 inspect_node_detail로 확인하거나 confirm_final_seeds를 호출하여 확정하세요."
                                )
                                gson.toJson(responseWithGuidance)
                            } else {
                                gson.toJson(res)
                            }
                        }
                    }
                    "inspect_node_detail" -> {
                        val args = gson.fromJson(argsJson, Map::class.java)
                        val className = args["class_name"]?.toString() ?: ""
                        val res = toolsEngine.inspectNodeDetail(className)
                        println("<<< Inspected: $className (Methods: ${(res["methods"] as? List<*>)?.size ?: 0}, DependsOn: ${(res["dependsOn_Downstream"] as? List<*>)?.size ?: 0})")
                        if (className.isNotBlank()) {
                            accumulatedTopCandidates[className] = (accumulatedTopCandidates[className] ?: 50.0) + 30.0
                        }
                        gson.toJson(res)
                    }
                    "expand_connected_nodes" -> {
                        val args = gson.fromJson(argsJson, Map::class.java)
                        val className = args["class_name"]?.toString() ?: ""
                        val dir = args["direction"]?.toString() ?: "BOTH"
                        val hops = (args["max_hops"] as? Number)?.toInt() ?: 1
                        val res = toolsEngine.expandConnectedNodes(className, dir, hops)
                        println("<<< Expanded from $className: ${res["connectedCount"]} nodes connected")
                        gson.toJson(res)
                    }
                    "confirm_final_seeds" -> {
                        val args = gson.fromJson(argsJson, Map::class.java)
                        val rawSeeds = args["seed_classes"] as? List<*>
                        val seeds = rawSeeds?.map { it.toString() } ?: emptyList()
                        val rationale = args["rationale"]?.toString() ?: ""
                        println("<<< [AgenticGraphExplorer] SEEDS CONFIRMED! (${seeds.size} classes): $seeds")
                        println("<<< Rationale: $rationale")
                        finalSeeds = seeds
                        finalRationale = rationale
                        confirmed = true
                        gson.toJson(mapOf("status" to "SUCCESS", "confirmed_count" to seeds.size))
                    }
                    else -> {
                        gson.toJson(mapOf("error" to "알 수 없는 도구: $fnName"))
                    }
                }

                messages.add(
                    ChatMessage(
                        role = "tool",
                        content = toolResultString,
                        toolCallId = tc.id
                    )
                )
            }

            // 매 턴 검색 수행 직후 (결과가 0건이어도): 검색 결과 + LLM 해석/계획을 사용자에게 공유하고 대화형 피드백 수신
            if (searchExecutedInTurn && !confirmed) {
                val explanation = assistantMessage.content ?: assistantMessage.reasoningContent ?: ""
                val distinctCandidates = turnCandidates.distinctBy { it["className"]?.toString() ?: "" }.take(10)
                val distinctDomains = turnDomains.distinct()
                val cardStartMs = System.currentTimeMillis()
                val userHint = clarificationBridge?.requestClarification(
                    turn = turn,
                    query = lastSearchQuery,
                    topCandidates = distinctCandidates,
                    domains = distinctDomains,
                    explanation = explanation
                )
                cardWaitByTurnMs[turn] = (cardWaitByTurnMs[turn] ?: 0L) + (System.currentTimeMillis() - cardStartMs)
                if (!userHint.isNullOrBlank()) {
                    println("[AgenticGraphExplorer] Turn $turn Clarification received from user: '$userHint'")
                    // 사용자가 새 힌트를 입력하면 이전 턴의 누적 점수를 감쇠하여 새 피드백 탐색 결과가 우선순위를 갖도록 조정
                    accumulatedTopCandidates.keys.toList().forEach { k ->
                        accumulatedTopCandidates[k] = (accumulatedTopCandidates[k] ?: 0.0) * 0.2
                    }
                    messages.add(
                        ChatMessage(
                            role = "user",
                            content = """
                                [사용자 피드백]
                                "$userHint"

                                사용자가 이번 탐색 결과를 보고 위와 같은 피드백을 주었습니다.
                                이 피드백의 의도를 스스로 해석하여 다음 행동(재검색, 상세 조회, 방향 전환, 또는 확정)을 판단하고 도구를 호출하세요.
                            """.trimIndent()
                        )
                    )
                }
            }

            if (confirmed) {
                println("[AgenticGraphExplorer] Exploration loop gracefully completed in Turn $turn.")
                clarificationBridge?.hideClarification()
                break
            }
        }

        val explorerTotalMs = System.currentTimeMillis() - explorerStartMs
        println(ExplorerTimingLog.line(explorerTotalMs, turnLlmMs, (1..turnLlmMs.size).map { cardWaitByTurnMs[it] ?: 0L }))
        clarificationBridge?.hideClarification()

        // "백엔드/서버/API"가 있으면 화면 확장을 하지 않고 "~화면용"은 화면 키워드로 세지 않는다(FrontendKeywordRule)
        val isExplicitFrontendByKeyword = FrontendKeywordRule.isExplicitFrontend(srText)
        val backendOnly = FrontendKeywordRule.isBackendOnly(srText) // 백엔드/서버만 말하고 화면 수정 의도가 없을 때만 화면 확장을 끈다(B-77)

        fun isFrontendByStructure(seeds: List<String>): Boolean {
            return seeds.any { seed ->
                val fileNode = graph.files.values.find { 
                    it.className.equals(seed, ignoreCase = true) || 
                    it.path.endsWith("/$seed.java") || 
                    it.path.endsWith("/$seed.kt") 
                }
                val isController = fileNode?.let { 
                    it.fileType.name == "CONTROLLER" || it.fileType.name == "REST_CONTROLLER" || it.className.endsWith("Controller") 
                } ?: (seed.endsWith("Controller") || seed.endsWith("View") || seed.endsWith("Page"))

                val isUiResource = graph.resourceNodes.any { 
                    it.path.contains(seed) && (it.type.name == "VIEW" || it.type.name == "SCRIPT" || it.path.endsWith(".jsp") || it.path.endsWith(".vue") || it.path.endsWith(".js"))
                }
                isController || isUiResource
            }
        }

        if (finalSeeds.isNotEmpty()) {
            val isFrontend = !backendOnly && (isExplicitFrontendByKeyword || isFrontendByStructure(finalSeeds))
            return SeedSelectionResult(
                seedClasses = finalSeeds,
                changeIntent = ChangeIntent.MODIFY,
                layerHint = listOf("SERVICE", "BIZ", "PRESENTATION"),
                frontendRelevant = isFrontend,
                reasoning = finalRationale,
                judgePicks = finalSeeds,
                rawCandidates = finalSeeds
            )
        }

        // [가드 2] 턴 소진 시 누적 최상위 매칭 후보 자동 Seed 채택 (Fallback 이전 방어선)
        if (accumulatedTopCandidates.isNotEmpty()) {
            val topPicks = accumulatedTopCandidates.entries
                .sortedByDescending { it.value }
                .take(3)
                .map { it.key }
            println("[AgenticGraphExplorer] Guard 2: Auto-adopting top candidates after turn limit: $topPicks")
            val isFrontend = !backendOnly && (isExplicitFrontendByKeyword || isFrontendByStructure(topPicks))
            return SeedSelectionResult(
                seedClasses = topPicks,
                changeIntent = ChangeIntent.MODIFY,
                layerHint = listOf("SERVICE", "BIZ", "PRESENTATION"),
                frontendRelevant = isFrontend,
                reasoning = "Auto-adopted top matching nodes from exploration after turn limit",
                judgePicks = topPicks,
                rawCandidates = topPicks
            )
        }

        println("[AgenticGraphExplorer] Fallback: No final seeds confirmed, applying heuristic fallback.")
        return fallbackSelection(srText, graph)
    }

    private fun fallbackSelection(srText: String, graph: ProjectGraphQueryable): SeedSelectionResult = exactNameFirstSeeds(srText, graph)

    companion object {
        private val IDENTIFIER = Regex("(?<![a-zA-Z0-9_])[a-zA-Z][a-zA-Z0-9_]{2,}")

        /**
         * 탐색기 대체 경로의 시드 선정(S1c, docs/llm0_baseline.md 8절). [heuristicSeeds]는 영문 이름을 숫자에서 잘라(aCMBTBAPC024DEM → aCMBTBAPC, DEM)
         * SR에 정확히 적은 클래스를 같은 접두사의 다른 클래스와 가리지 못한다. 그래서 SR의 숫자 포함 식별자가 클래스명·한글명(localName)과
         * 대소문자 무시로 완전 일치하면 그 노드를 SR에 나온 순서로 맨 앞에 두고, 그 식별자의 조각은 점수에 쓰지 않는다. 이때 시드는 총 5개다.
         * 일치하는 노드가 없는 식별자는 조각 방식 그대로이고, 일치가 하나도 없으면 결과가 [heuristicSeeds]와 같다.
         * [heuristicSeeds]는 ClaimedFieldCheck가 같이 쓰므로 바꾸지 않는다.
         */
        fun exactNameFirstSeeds(srText: String, graph: ProjectGraphQueryable): SeedSelectionResult {
            val exact = IDENTIFIER.findAll(srText).map { it.value }.filter { name -> name.any { it in '0'..'9' } }.distinct()
                .associateWith { name ->
                    graph.files.values.filter { it.className.equals(name, ignoreCase = true) || it.localName.equals(name, ignoreCase = true) }.map { it.className }
                }.filterValues { it.isNotEmpty() }
            if (exact.isEmpty()) return heuristicSeeds(srText, graph)

            val base = heuristicSeeds(IDENTIFIER.replace(srText) { if (it.value in exact) " " else it.value }, graph)
            val seeds = (exact.values.flatten() + base.seedClasses).distinct().take(5)
            // 화면 판정은 식별자를 빼지 않은 원문과 최종 시드로 다시 한다(heuristicSeeds와 같은 조건)
            val isFrontend = !FrontendKeywordRule.isBackendOnly(srText) &&
                (FrontendKeywordRule.isExplicitFrontend(srText) || seeds.any { it.endsWith("Controller") || it.endsWith("View") })
            return base.copy(seedClasses = seeds, frontendRelevant = isFrontend)
        }

        /** 같은 점수일 때의 업무 계층 순서: 서비스(0) → DAO·매퍼·리포지터리·컨트롤러(1) → DTO·VO·엔티티(2) → 그 밖(3). 배치(Job, Runner, Cli)는 그 밖이다. */
        internal fun seedLayerRank(className: String): Int = when {
            Regex("Service(Impl)?$|SVC(Impl)?$").containsMatchIn(className) -> 0
            Regex("(Dao|DaoImpl|Mapper|Repository|Controller)$").containsMatchIn(className) -> 1
            Regex("(Dto|VO|Vo|Entity|Request|Response)$").containsMatchIn(className) -> 2
            else -> 3
        }

        /** LLM 없이 키워드로 시드를 고른다(탐색기 대체 경로와 같은 로직이다. Stage 0 소스 확인처럼 LLM을 더 부르지 않는 곳에서 쓴다). 점수 순으로 최대 5개. */
        fun heuristicSeeds(srText: String, graph: ProjectGraphQueryable): SeedSelectionResult {
            val directEnglishTokens = Regex("[a-zA-Z]{3,}").findAll(srText).map { it.value }.toList()
            val stopWords = setOf("추가", "생성", "신규", "삭제", "제거", "수정", "변경", "기능", "항목", "목록", "조회", "화면", "출력", "관련", "처리", "동작", "적용", "로직", "기반", "부분")
            val koreanTokens = Regex("[가-힣]{2,}").findAll(srText)
                .map { it.value }
                .filter { it !in stopWords }
                .toList()
            // B-80: 시드 선택은 도메인 명사 사전(설문 → survey)도 쓴다. 이전에는 그래프 순서의 앞 5개를 시드로 잡아 배치 클래스가 자리를 차지했다.
            val dict = DomainDictionary.load(graph, domainNouns = true)
            // 범용 번역(info, data, manage 등)은 시드 근거에서 뺀다(GenericTranslationTokens)
            val translatedTokens = koreanTokens.flatMap { dict.translate(it) }.filter { it.length >= 2 && !GenericTranslationTokens.isGeneric(it) }
            val englishTokens = (directEnglishTokens + translatedTokens).distinct()
            // 번역 토큰은 짧은 조각(del, hist 등)이 이름 곳곳에 부분 일치하므로 4글자 이상만 쓰고, 사용자가 직접 쓴 영문 식별자보다 낮게 친다.
            val translatedOnly = translatedTokens.filter { it.length >= 4 && it !in directEnglishTokens }.distinct()

            // 노드마다 근거 점수를 매긴다: 사용자가 직접 쓴 영문 식별자가 이름과 맞으면 토큰당 4점, 한글 이름(localName)이 SR 단어를 품으면 단어당 3점,
            // 번역 토큰이 이름과 맞으면 토큰당 2점, 한글 주석이 SR 단어를 품으면 단어당 1점(한글 이름이 그 코드를 가장 직접 설명한다).
            // 점수가 같으면 업무 계층 순서(서비스 → DAO·컨트롤러 → DTO → 그 밖), 그다음 그래프 순서. 근거가 하나도 없는 노드는 시드가 아니다.
            class Scored(val className: String, val score: Int, val layerRank: Int, val order: Int, val nameScore: Int, val directScore: Int)
            val scored = graph.files.values.mapIndexedNotNull { order, node ->
                val directScore = 4 * directEnglishTokens.distinct().count { node.className.contains(it, ignoreCase = true) }
                val translatedScore = 2 * translatedOnly.count { node.className.contains(it, ignoreCase = true) }
                val localScore = 3 * koreanTokens.distinct().count { t -> node.localName?.contains(t) == true }
                val commentScore = koreanTokens.distinct().count { t -> node.koreanComments.any { it.contains(t) } }
                val total = directScore + translatedScore + localScore + commentScore
                if (total > 0) Scored(node.className, total, seedLayerRank(node.className), order, directScore + translatedScore, directScore) else null
            }
            // B-82 2: 배치 이름(Batch, Runner, Job, Cli)은 시드에서 뺀다. 그 뒤 점수 상위 5개 + 이름 근거 없이 한글 근거(한글명·주석)만 있는 노드 2개(그래프 순서).
            // 한글 근거 전용 자리는 이름이 안 맞아도 한글 주석으로만 닿던 정답(SR-12)을 위한 것이다. B-80의 임시 방편("그래프 순서 앞 5개")을 대체한다:
            // 15쌍 필수 정답 손실 0, 배치 시드 5 → 0(측정은 docs의 B-81, B-82).
            // 예외(B-83): 사용자가 SR에 그 클래스 이름을 직접 썼거나(직접 영문 식별자 일치) SR이 배치를 말하면(배치·batch·스케줄·job·runner) 배치 이름도 시드가 된다.
            val batchName = Regex("Batch|Runner|Job|Cli")
            val batchRequested = Regex("배치|batch|스케줄|job|runner", RegexOption.IGNORE_CASE).containsMatchIn(srText)
            val nonBatch = scored.filter { !batchName.containsMatchIn(it.className) || it.directScore > 0 || batchRequested }
            val byScore = nonBatch.sortedWith(compareByDescending<Scored> { it.score }.thenBy { it.layerRank }.thenBy { it.order })
                .map { it.className }.distinct().take(5)
            val koreanOnly = nonBatch.filter { it.nameScore == 0 }.sortedBy { it.order }.map { it.className }.distinct().take(2)
            val seeds = (byScore + koreanOnly).distinct().ifEmpty { scored.sortedBy { it.order }.map { it.className }.distinct().take(5) }

            val isCreate = srText.contains("추가") || srText.contains("생성") || srText.contains("신규")
            val isDelete = srText.contains("삭제") || srText.contains("제거")
            val isExplicitFrontend = FrontendKeywordRule.isExplicitFrontend(srText)
            val isFrontend = !FrontendKeywordRule.isBackendOnly(srText) && (isExplicitFrontend || seeds.any { it.endsWith("Controller") || it.endsWith("View") })

            return SeedSelectionResult(
                seedClasses = seeds.toList(),
                changeIntent = if (isCreate) ChangeIntent.CREATE else if (isDelete) ChangeIntent.DELETE else ChangeIntent.MODIFY,
                layerHint = listOf("SERVICE", "PRESENTATION"),
                frontendRelevant = isFrontend,
                reasoning = "Fallback: Keyword matching due to LLM failure or timeout",
                usedFallback = true
            )
        }
    }

    private fun extractDomainFromPath(path: String): String {
        val norm = path.replace('\\', '/').lowercase()
        val parts = norm.split('/').filter { it.isNotBlank() }
        val ismIdx = parts.indexOf("ism")
        if (ismIdx != -1 && ismIdx + 1 < parts.size) {
            return parts[ismIdx + 1]
        }
        val apcIdx = parts.indexOf("samsungcard")
        if (apcIdx != -1 && apcIdx + 1 < parts.size) {
            return parts[apcIdx + 1]
        }
        val mmIdx = parts.indexOf("membermarket")
        if (mmIdx != -1 && mmIdx + 1 < parts.size) {
            return parts[mmIdx + 1]
        }
        val surveyIdx = parts.indexOf("survey")
        if (surveyIdx != -1) {
            return "survey"
        }
        if (parts.size >= 2) {
            return parts[parts.size - 2]
        }
        return "root"
    }
}

/**
 * 그래프 툴콜 에이전트를 위한 4대 탐색 도구 엔진 및 3-Tier 구조 매처
 */
class AgenticGraphTools(
    private val graph: ProjectGraphQueryable,
    // B-82 8: 검색 사전에 도메인 명사(설문 → survey)를 넣을지. 기본 false는 종전 동작이다(측정용 선택지).
    private val domainNouns: Boolean = false,
    // 요구사항: metadata를 줄일 때 맞는 항목을 먼저 보이는 데만 쓴다(검색 점수에는 쓰지 않는다)
    private val srText: String = ""
) {
    companion object {
        private val STRUCTURAL_STOPWORDS = setOf(
            "response", "request", "service", "impl", "vo", "dto", "controller", "repository",
            "mapper", "dao", "biz", "svo", "bvo", "dvo", "dem", "dqm", "util", "helper",
            "config", "entity", "model", "api", "app", "bo", "src", "main", "java", "com", "sc", "chn", "aps", "apc"
        )

        val DEFINITIONS: List<ToolDefinition> = listOf(
            ToolDefinition(
                type = "function",
                function = FunctionDefinition(
                    name = "search_graph_nodes",
                    description = "메타그래프에서 클래스명(약어/CamelCase), 한글 주석/로컬명, 메서드명, API 엔드포인트 URL을 검색하여 상위 관련 노드 목록을 조회합니다.",
                    parameters = FunctionParameters(
                        type = "object",
                        properties = mapOf(
                            "query" to PropertyDefinition(
                                type = "string",
                                description = "검색 키워드 (예: 'sspy otc', '삼성페이 서명', 'otc 서명', 'PointHistory', '/api/point')"
                            ),
                            "domain_hint" to PropertyDefinition(
                                type = "string",
                                description = "특정 패키지/도메인 경로 힌트 (선택 사항, 예: 'mm05', 'st.pstat', 'py01')"
                            )
                        ),
                        required = listOf("query")
                    )
                )
            ),
            ToolDefinition(
                type = "function",
                function = FunctionDefinition(
                    name = "inspect_node_detail",
                    description = "특정 클래스 노드의 상세 메타데이터(한글 주석, 메서드 목록, API 엔드포인트, 입출력 VO, 호출하는 클래스 dependsOn, 호출받는 클래스 dependedBy)를 상세 조회합니다.",
                    parameters = FunctionParameters(
                        type = "object",
                        properties = mapOf(
                            "class_name" to PropertyDefinition(
                                type = "string",
                                description = "조회할 클래스명 (예: 'APCMMSspyLkSVCImpl', 'PDsbUseController')"
                            )
                        ),
                        required = listOf("class_name")
                    )
                )
            ),
            ToolDefinition(
                type = "function",
                function = FunctionDefinition(
                    name = "expand_connected_nodes",
                    description = "특정 클래스 노드로부터 그래프 엣지(호출/참조 관계)를 따라 연결된 상하위 노드 체인을 확장 탐색합니다.",
                    parameters = FunctionParameters(
                        type = "object",
                        properties = mapOf(
                            "class_name" to PropertyDefinition(
                                type = "string",
                                description = "기준 클래스명"
                            ),
                            "direction" to PropertyDefinition(
                                type = "string",
                                description = "확장 방향: DOWNSTREAM, UPSTREAM, BOTH",
                                enum = listOf("DOWNSTREAM", "UPSTREAM", "BOTH")
                            ),
                            "max_hops" to PropertyDefinition(
                                type = "integer",
                                description = "탐색할 최대 홉 수 (기본 1, 최대 2)"
                            )
                        ),
                        required = listOf("class_name")
                    )
                )
            ),
            ToolDefinition(
                type = "function",
                function = FunctionDefinition(
                    name = "confirm_final_seeds",
                    description = "요구사항(SR) 구현에 필요한 핵심 수정 대상 및 참조 진입점 Seed 클래스들을 최종 확정하고 탐색을 완료합니다.",
                    parameters = FunctionParameters(
                        type = "object",
                        properties = mapOf(
                            "seed_classes" to PropertyDefinition(
                                type = "array",
                                items = PropertyDefinition(type = "string"),
                                description = "최종 확정된 Seed 클래스명 목록"
                            ),
                            "rationale" to PropertyDefinition(
                                type = "string",
                                description = "해당 클래스들을 Seed로 선정한 근거와 구현 역할. 클래스당 한 문장 이하로 간결하게 작성"
                            )
                        ),
                        required = listOf("seed_classes", "rationale")
                    )
                )
            )
        )
    }

    private fun splitCamelCase(text: String): List<String> {
        return text.replace(Regex("([a-z])([A-Z])"), "$1 $2")
            .replace(Regex("([A-Z])([A-Z][a-z])"), "$1 $2")
            .lowercase()
            .split(Regex("[^a-z0-9]"))
            .filter { it.isNotBlank() && it !in STRUCTURAL_STOPWORDS }
    }

    private val dictionary by lazy { DomainDictionary.load(graph, domainNouns) }

    private val viewDictionary by lazy { DomainDictionary.load(graph, domainNouns = true) }

    /** 요구사항과 지금까지의 검색어. metadata에서 먼저 보일 항목을 고른다. */
    private var focus: MetadataPromptView.Words? = null
    private fun focus(query: String = ""): MetadataPromptView.Words {
        val base = focus ?: MetadataPromptView.words(srText, viewDictionary)
        return (if (query.isBlank()) base else base + MetadataPromptView.words(query, viewDictionary)).also { focus = it }
    }

    fun searchGraphNodes(query: String, domainHint: String? = null, limit: Int = 10): List<Map<String, Any>> {
        val focusWords = focus(query)
        val rawTokens = query.lowercase().split(Regex("[^a-z0-9가-힣]")).filter { it.isNotBlank() }
        val directEnglishTokens = rawTokens.filter { it.matches(Regex("[a-z0-9]+")) }
        val koreanTokens = rawTokens.filter { it.matches(Regex("[가-힣]+")) }
        val translatedTokens = koreanTokens.flatMap { dictionary.translate(it) }.filter { it.length >= 2 }
        val englishTokens = (directEnglishTokens + translatedTokens).distinct()

        val scoredFiles = graph.files.values.mapNotNull { node ->
            var score = 0.0
            val className = node.className
            val classSegments = splitCamelCase(className)
            val pathLower = node.path.lowercase()
            val localName = node.localName ?: ""
            val comments = node.koreanComments?.joinToString(" ") ?: ""
            val methods = node.methods ?: emptyList()
            val methodSegments = methods.flatMap { splitCamelCase(it.name) }
            val apiEndpoints = node.apiEndpoints ?: emptyList()
            val apiSegments = apiEndpoints.flatMap { ep ->
                splitCamelCase(ep.path) + splitCamelCase(ep.handlerMethod)
            }

            // Tier 1: CamelCase / 약어 / API 엔드포인트 일치
            for (eng in englishTokens) {
                if (eng.length < 2) continue
                if (classSegments.any { it == eng }) {
                    score += 100.0
                } else if (classSegments.any { it.contains(eng) }) {
                    score += 60.0
                } else if (className.lowercase().contains(eng)) {
                    score += 40.0
                }

                if (methodSegments.any { it == eng }) {
                    score += 50.0
                } else if (methodSegments.any { it.contains(eng) }) {
                    score += 30.0
                }

                if (apiSegments.any { it == eng }) {
                    score += 40.0
                } else if (apiSegments.any { it.contains(eng) }) {
                    score += 20.0
                }
            }

            // Tier 2: 한글 주석 / 로컬명 일치
            for (kor in koreanTokens) {
                if (kor.length < 2) continue
                if (localName.contains(kor)) {
                    score += 50.0
                }
                if (comments.contains(kor)) {
                    score += 25.0
                }
            }

            // Tier 3: 도메인/패키지 힌트 스코프
            if (!domainHint.isNullOrBlank()) {
                val hintClean = domainHint.lowercase().trim()
                if (pathLower.contains(hintClean)) {
                    score += 30.0
                }
            }

            if (score > 0) {
                val keyMethods = node.methods?.map { it.name }?.take(5) ?: emptyList()
                val apiSummary = node.apiEndpoints?.take(3)?.map { "${it.httpMethod} ${it.path}" } ?: emptyList()
                val resultMap = mutableMapOf<String, Any>(
                    "className" to node.className,
                    "path" to node.path,
                    "fileType" to node.fileType.name,
                    "localName" to (node.localName ?: "주석 없음"),
                    "keyMethods" to keyMethods,
                    "matchScore" to score
                )
                if (apiSummary.isNotEmpty()) {
                    resultMap["apiEndpoints"] = apiSummary
                }
                Pair(resultMap, score)
            } else null
        }

        val scoredResources = graph.resourceNodes.mapNotNull { rNode ->
            var score = 0.0
            val path = rNode.path
            val fileName = path.substringAfterLast('/')
            val nameWithoutExt = fileName.substringBeforeLast('.')
            val fileSegments = splitCamelCase(nameWithoutExt) + fileName.lowercase().split(Regex("[^a-z0-9]")).filter { it.isNotBlank() }
            val pathLower = path.lowercase()

            val meta = rNode.metadata
            val metaInputFields = (meta?.get("input_field") as? List<*>)?.mapNotNull { it?.toString() } ?: emptyList()
            val metaMethods = (meta?.get("methods") as? List<*>)?.mapNotNull { it?.toString() } ?: emptyList()
            val metaSqlIds = (meta?.get("sql_id") as? List<*>)?.mapNotNull { it?.toString() } ?: emptyList()

            for (eng in englishTokens) {
                if (eng.length < 2) continue
                if (fileSegments.any { it == eng }) {
                    score += 90.0
                } else if (fileSegments.any { it.contains(eng) }) {
                    score += 50.0
                } else if (fileName.lowercase().contains(eng)) {
                    score += 35.0
                }

                if (metaInputFields.any { it.contains(eng, ignoreCase = true) } ||
                    metaMethods.any { it.contains(eng, ignoreCase = true) } ||
                    metaSqlIds.any { it.contains(eng, ignoreCase = true) }) {
                    score += 25.0
                }
            }

            if (!domainHint.isNullOrBlank()) {
                val hintClean = domainHint.lowercase().trim()
                if (pathLower.contains(hintClean)) {
                    score += 30.0
                }
            }

            if (score > 0) {
                val resultMap = mutableMapOf<String, Any>(
                    "className" to fileName,
                    "path" to rNode.path,
                    "fileType" to rNode.type.name,
                    "localName" to "${rNode.layer} 리소스 (${rNode.type})",
                    "keyMethods" to MetadataPromptView.short(metaMethods.ifEmpty { metaSqlIds }, focusWords, 5, separatorLength = 3),
                    "matchScore" to score
                )
                Pair(resultMap, score)
            } else null
        }

        val allScored = (scoredFiles + scoredResources).sortedByDescending { it.second }
        return allScored.take(limit).map { it.first }
    }

    fun inspectNodeDetail(className: String): Map<String, Any> {
        val node = graph.files.values.find { it.className == className || it.path.endsWith("/$className.java") }
        if (node != null) {
            val downstream = node.dependsOn.mapNotNull { depPath ->
                graph.files[depPath]?.let { "${it.className} (${it.fileType.name})" } ?: depPath.substringAfterLast('/')
            }

            val upstream = graph.files.values.filter { it.dependsOn.contains(node.path) }.map {
                "${it.className} (${it.fileType.name})"
            }

            val methodDetails = node.methods?.map {
                mapOf(
                    "name" to it.name,
                    "returnType" to it.returnType,
                    "parameters" to it.parameters
                )
            } ?: emptyList()

            val apiDetails = node.apiEndpoints?.map {
                mapOf(
                    "httpMethod" to it.httpMethod,
                    "path" to it.path,
                    "handlerMethod" to it.handlerMethod
                )
            } ?: emptyList()

            val result = mutableMapOf<String, Any>(
                "className" to node.className,
                "path" to node.path,
                "fileType" to node.fileType.name,
                "localName" to (node.localName ?: ""),
                "koreanComments" to (node.koreanComments ?: emptyList()),
                "methods" to methodDetails,
                "dependsOn_Downstream" to downstream,
                "dependedBy_Upstream" to upstream
            )
            if (apiDetails.isNotEmpty()) {
                result["apiEndpoints"] = apiDetails
            }
            return result
        }

        val rNode = graph.resourceNodes.find { 
            it.path.endsWith(className) || 
            it.path.substringAfterLast('/') == className ||
            it.path.substringAfterLast('/').substringBeforeLast('.') == className
        }
        if (rNode != null) {
            return mutableMapOf<String, Any>(
                "className" to rNode.path.substringAfterLast('/'),
                "path" to rNode.path,
                "fileType" to rNode.type.name,
                "layer" to rNode.layer,
                "localName" to "${rNode.layer} 리소스 (${rNode.type})",
                "linkedTo" to rNode.linkedTo,
                "metadata" to MetadataPromptView.detail(rNode.metadata ?: emptyMap(), focus())
            )
        }

        return mapOf("error" to "노드를 찾을 수 없습니다: $className")
    }

    fun expandConnectedNodes(className: String, direction: String = "BOTH", maxHops: Int = 1): Map<String, Any> {
        val rootNode = graph.files.values.find { it.className == className }
            ?: return mapOf("error" to "기준 노드를 찾을 수 없습니다: $className")

        val result = mutableSetOf<FileNode>()
        var currentFrontier = setOf(rootNode)
        val visitedPaths = mutableSetOf(rootNode.path)
        val actualHops = maxHops.coerceIn(1, 2)

        for (hop in 1..actualHops) {
            val nextFrontier = mutableSetOf<FileNode>()
            for (curr in currentFrontier) {
                if (direction == "DOWNSTREAM" || direction == "BOTH") {
                    for (depPath in curr.dependsOn) {
                        val target = graph.files[depPath]
                        if (target != null && !visitedPaths.contains(target.path)) {
                            visitedPaths.add(target.path)
                            nextFrontier.add(target)
                            result.add(target)
                        }
                    }
                }
                if (direction == "UPSTREAM" || direction == "BOTH") {
                    for (candidate in graph.files.values) {
                        if (candidate.dependsOn.contains(curr.path) && !visitedPaths.contains(candidate.path)) {
                            visitedPaths.add(candidate.path)
                            nextFrontier.add(candidate)
                            result.add(candidate)
                        }
                    }
                }
            }
            currentFrontier = nextFrontier
        }

        return mapOf(
            "rootClass" to rootNode.className,
            "connectedCount" to result.size,
            "connectedNodes" to result.map { node ->
                mapOf(
                    "className" to node.className,
                    "fileType" to node.fileType.name,
                    "localName" to (node.localName ?: ""),
                    "path" to node.path
                )
            }
        )
    }
}
