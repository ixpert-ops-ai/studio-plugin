package net.ib.ixpert.ops.wuwagent.agent.eval

import com.google.gson.GsonBuilder
import net.ib.ixpert.ops.wuwagent.agent.FileRelevanceVerifier
import net.ib.ixpert.ops.wuwagent.agent.TargetFileSpec
import net.ib.ixpert.ops.wuwagent.agent.clarify.Stage0GraphScanner
import net.ib.ixpert.ops.wuwagent.client.LLMClient
import net.ib.ixpert.ops.wuwagent.model.ChatCompletionResponse
import net.ib.ixpert.ops.wuwagent.model.ChatMessage
import net.ib.ixpert.ops.wuwagent.model.OllamaChatResponse
import net.ib.ixpert.ops.wuwagent.model.ToolDefinition
import net.ib.ixpert.ops.wuwagent.service.metagraph.builder.DynamicViewResolver
import net.ib.ixpert.ops.wuwagent.service.metagraph.builder.ResourceLinker
import net.ib.ixpert.ops.wuwagent.service.metagraph.builder.ResourceScanner
import net.ib.ixpert.ops.wuwagent.service.metagraph.consumer.discovery.AgenticGraphTools
import net.ib.ixpert.ops.wuwagent.service.metagraph.consumer.discovery.AgenticSeedSelector
import net.ib.ixpert.ops.wuwagent.service.metagraph.model.ProjectGraph
import org.junit.Assert.assertFalse
import org.junit.Assume
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** survey_admin 소스에서 리소스 노드만 다시 만든다(ProjectGraphBuilder의 스캔 → 연결 → 동적 뷰 순서와 같다). Java 노드는 저장된 그래프의 것을 그대로 쓴다. */
object SurveyAdminResources {
    val ROOT = File("C:/Workspace/HC_card_survey_admin/survey_admin")
    val GRAPH = File(ROOT, ".meta/project-graph.json")

    fun regenerate(graph: ProjectGraph, root: File = ROOT): ProjectGraph {
        val linked = ResourceLinker(graph.files).link(ResourceScanner(root.toPath()).scan())
        val resolver = DynamicViewResolver()
        val controllers = resolver.detectFrontControllers(graph.files.values.toList())
        val bindings = if (controllers.isEmpty()) emptyList() else resolver.resolveViewBindings(controllers, linked)
        return graph.copy(resourceNodes = linked.map { r ->
            val mine = bindings.filter { it.resourcePath == r.path }
            if (mine.isEmpty()) r else r.copy(dynamicBindings = mine, linkedTo = (r.linkedTo + mine.map { it.controllerPath }).distinct())
        })
    }
}

/**
 * SQL ID 상한(docs/sql_cap_design.md) 측정. 프로퍼티가 없으면 건너뛴다.
 *  - -Dsqlcap.out=<결과 JSON> [-Dsqlcap.graph=<그래프 JSON>]: survey_admin 시나리오별 후보 순위와 LLM 입력 글자 수
 *  - -Dsqlcap.writeGraph=<새 그래프 JSON>: 리소스 노드를 다시 만든 측정용 그래프를 새 파일로 저장한다(있는 파일은 덮어쓰지 않는다)
 */
class SqlCapMeasureTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun prop(name: String) = System.getProperty(name)?.takeIf { it.isNotBlank() }
    private val gson = GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create()

    private class Capture : LLMClient {
        var prompt = ""
        override fun chat(systemPrompt: String, userCode: String, maxTokens: Int?, onChunk: ((String) -> Unit)?): OllamaChatResponse? = null
        override fun chatWithTools(systemPrompt: String, messages: List<ChatMessage>, maxTokens: Int?, tools: List<ToolDefinition>?, toolChoice: Any?, temperature: Double?): ChatCompletionResponse? {
            prompt = messages.mapNotNull { it.content }.joinToString("\n")
            return null
        }
        override fun fetchModels(baseUrl: String, apiKey: String): List<String>? = null
    }

    private fun verifierPrompt(g: ProjectGraph, sr: String, paths: List<String>): String {
        val c = Capture()
        FileRelevanceVerifier(c, g, tmp.root.toPath()).verify(sr, paths.mapIndexed { i, p -> TargetFileSpec(i + 1, p, "MODIFY", "") })
        return c.prompt
    }

    @Test
    fun writeGraph() {
        Assume.assumeTrue(prop("sqlcap.writeGraph") != null && SurveyAdminResources.GRAPH.isFile)
        val old = Llm0RankRunner.Llm0Rank.loadGraph(SurveyAdminResources.GRAPH.path)
        val fresh = SurveyAdminResources.regenerate(old)
        val same = old.resourceNodes.zip(fresh.resourceNodes).count { (a, b) -> a == b }
        println("[SQLCAP] 리소스 노드 저장본 ${old.resourceNodes.size}개, 다시 만든 것 ${fresh.resourceNodes.size}개, 같은 노드 ${same}개, 연결이 같은 노드 ${old.resourceNodes.zip(fresh.resourceNodes).count { (a, b) -> a.path == b.path && a.linkedTo == b.linkedTo }}개")
        val out = File(prop("sqlcap.writeGraph")!!)
        assertFalse("있는 파일은 덮어쓰지 않는다: $out", out.exists())
        out.absoluteFile.parentFile.mkdirs()
        out.writeText(gson.toJson(fresh), Charsets.UTF_8)
        println("[SQLCAP] 저장 ${out.length()}바이트 (기존 ${SurveyAdminResources.GRAPH.length()}바이트)")
    }

    @Test
    fun measure() {
        Assume.assumeTrue(prop("sqlcap.out") != null)
        val g = Llm0RankRunner.Llm0Rank.loadGraph(prop("sqlcap.graph") ?: SurveyAdminResources.GRAPH.path)
        // 바꾸기 전 코드의 입력량(앞에서부터 10개, script_src는 전부 / 검색 결과는 앞에서부터 5개). R-EMAIL처럼 이전 코드로 재지 않은 문장에 쓴다.
        fun list(p: String, key: String) = (g.resourceNodes.first { it.path == p }.metadata[key] as? List<*>).orEmpty().map { it.toString() }
        fun legacyVerifier(sr: String, paths: List<String>): Int {
            val labels = listOf(Triple("inputFields", "input_field", 10), Triple("methods", "methods", 10), Triple("sqlIds", "sql_id", 10), Triple("scriptSrc", "script_src", Int.MAX_VALUE))
            return verifierPrompt(g, sr, paths).length + paths.filter { it !in g.files }.sumOf { p ->
                val now = verifierPrompt(g, sr, listOf(p)).lines()
                val node = g.resourceNodes.first { it.path == p || it.path.endsWith("/" + p.substringAfterLast('/')) }.path // 검증기의 노드 찾기와 같은 규칙
                labels.sumOf { (label, key, max) -> list(node, key).let { l -> if (l.isEmpty()) 0 else "- $label: ${l.take(max).joinToString(", ")}".length - now.first { it.startsWith("- $label: ") }.length } }
            }
        }
        val seen = HashSet<String>()
        val scenarios = EvalScenarios.loadAll().filter { it.graphKey == "survey_admin" && seen.add(it.sr) }.map { it.id to it.sr }
        val rows = scenarios.map { (id, sr) ->
            Llm0RankRunner.Llm0Rank.quiet {
                val top = Llm0RankRunner.Llm0Rank.rank(g, sr, autoSeed = AgenticSeedSelector.exactNameFirstSeeds(sr, g)).scored.map { it.path }
                val tokens = Stage0GraphScanner(g).let { s -> s.rescanUnverified(s.extractTokens(sr), emptyList()).toString() }
                linkedMapOf("id" to id, "top30" to top, "resourcesInTop30" to top.count { p -> g.resourceNodes.any { it.path == p } },
                    "verifierChars" to verifierPrompt(g, sr, top).length, "legacyVerifierChars" to legacyVerifier(sr, top), "stage0" to tokens)
            }
        }
        val srs = scenarios.map { it.second }
        val queries = srs + listOf("survey", "survey response email", "survey raw", "survey detail", "user", "push", "answer", "address", "send", "excel", "template", "type")
        val plain = com.google.gson.Gson() // 탐색기가 도구 결과를 LLM에 보낼 때와 같은 형식
        val search = queries.associateWith { q -> plain.toJson(AgenticGraphTools(g).searchGraphNodes(q)).length }
        val legacySearch = queries.associateWith { q ->
            plain.toJson(AgenticGraphTools(g).searchGraphNodes(q).map { r ->
                val p = r["path"].toString()
                if (p in g.files) r else r + ("keyMethods" to list(p, "methods").ifEmpty { list(p, "sql_id") }.take(5))
            }).length
        }
        val searchFiles =queries.associateWith { q -> AgenticGraphTools(g).searchGraphNodes(q).map { it["path"].toString() } }
        val nodes = g.resourceNodes.associate { r ->
            r.path to mapOf(
                "verifier" to srs.maxOf { verifierPrompt(g, it, listOf(r.path)).length - it.length },
                "inspect" to srs.maxOf { plain.toJson(AgenticGraphTools(g, srText = it).inspectNodeDetail(r.path)).length }
            )
        }
        val out = File(prop("sqlcap.out")!!)
        out.absoluteFile.parentFile.mkdirs()
        out.writeText(gson.toJson(linkedMapOf("scenarios" to rows, "searchChars" to search, "legacySearchChars" to legacySearch,"searchFiles" to searchFiles, "nodes" to nodes)), Charsets.UTF_8)
    }
}
