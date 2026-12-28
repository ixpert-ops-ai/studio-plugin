package net.ib.ixpert.ops.wuwagent.service.metagraph.consumer.discovery

import net.ib.ixpert.ops.wuwagent.agent.FileRelevanceVerifier
import net.ib.ixpert.ops.wuwagent.agent.TargetFileSpec
import net.ib.ixpert.ops.wuwagent.agent.clarify.Stage0GraphScanner
import net.ib.ixpert.ops.wuwagent.agent.eval.Llm0RankRunner
import net.ib.ixpert.ops.wuwagent.agent.eval.SurveyAdminResources
import net.ib.ixpert.ops.wuwagent.client.LLMClient
import net.ib.ixpert.ops.wuwagent.model.ChatCompletionResponse
import net.ib.ixpert.ops.wuwagent.model.ChatMessage
import net.ib.ixpert.ops.wuwagent.model.OllamaChatResponse
import net.ib.ixpert.ops.wuwagent.model.ToolDefinition
import net.ib.ixpert.ops.wuwagent.service.metagraph.builder.ResourceScanner
import net.ib.ixpert.ops.wuwagent.service.metagraph.model.GraphStatistics
import net.ib.ixpert.ops.wuwagent.service.metagraph.model.ProjectGraph
import net.ib.ixpert.ops.wuwagent.service.metagraph.model.ResourceNode
import net.ib.ixpert.ops.wuwagent.service.metagraph.model.ResourceType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume
import org.junit.Test
import java.io.File
import java.nio.file.Files

/** 그래프에는 SQL ID 등을 전부 저장하고, LLM 입력에서만 줄인다(docs/sql_cap_design.md). */
class MetadataCapTest {

    // ── 저장 ──

    /** 임시 폴더에 매퍼 하나를 두고 스캔한다. */
    private fun scanMapper(xml: String): ResourceNode? {
        val dir = Files.createTempDirectory("sqlcap").toFile()
        try {
            File(dir, "sql_sample.xml").writeText(xml, Charsets.UTF_8)
            return ResourceScanner(dir.toPath()).scan().singleOrNull()
        } finally {
            dir.deleteRecursively()
        }
    }

    private fun ResourceNode.items(key: String) = (metadata[key] as? List<*>).orEmpty().map { it.toString() }
    private fun mapper(body: String) = "<mapper namespace=\"sample\">\n$body\n</mapper>"

    @Test
    fun 항목이_20개를_넘어도_전부_저장한다() {
        val node = scanMapper(mapper((1..25).joinToString("\n") { "<select id=\"q$it\" resultType=\"R$it\">SELECT 1 FROM TB_$it</select>" }))!!
        assertEquals((1..25).map { "q$it" }, node.items("sql_id"))
        assertEquals(25, node.items("result_type").size)
        assertEquals(25, node.items("table_name").size)
    }

    @Test
    fun 한_파일의_항목이_100개를_넘어도_뒤쪽_종류가_빠지지_않는다() {
        val node = scanMapper(mapper((1..130).joinToString("\n") { "<select id=\"q$it\">SELECT 1 FROM TB_LAST</select>" } + "<sql id=\"c\"/><select id=\"z\"><include refid=\"c\"/></select>"))!!
        assertEquals(131, node.items("sql_id").size)
        assertEquals(listOf("TB_LAST"), node.items("table_name"))
        assertEquals(listOf("c"), node.items("include_ref"))
    }

    @Test
    fun XML_주석_안의_SQL은_저장하지_않는다() {
        val node = scanMapper(mapper("<select id=\"live\">SELECT 1 FROM TB_LIVE</select>\n<!-- <select id=\"dead1\">FROM TB_DEAD</select> -->\n<!--\n<update id=\"dead2\">\nUPDATE TB_DEAD\n</update>\n-->\n<delete id=\"last\">DELETE</delete>"))!!
        assertEquals(ResourceType.MYBATIS_MAPPER, node.type)
        assertEquals(listOf("live", "last"), node.items("sql_id"))
        assertEquals(listOf("TB_LIVE"), node.items("table_name"))
    }

    @Test
    fun CDATA_안의_글은_주석처럼_보여도_보존한다() {
        val node = scanMapper(mapper("<select id=\"a\"><![CDATA[ SELECT '<!--' FROM TB_FIRST WHERE X < 3 ]]></select>\n<select id=\"b\"><![CDATA[ SELECT '-->' FROM TB_SECOND ]]></select>\n<!-- <![CDATA[ --><select id=\"c\">FROM TB_THIRD</select><!-- ]]> -->"))!!
        assertEquals(listOf("a", "b", "c"), node.items("sql_id"))
        assertTrue(node.items("table_name").containsAll(listOf("TB_FIRST", "TB_SECOND", "TB_THIRD")))
        assertEquals("x <!-- 닫히지 않음", ResourceScanner.stripXmlComments("x <!-- 닫히지 않음"))
    }

    // ── LLM 입력 ──

    private fun graph(vararg nodes: ResourceNode) = ProjectGraph(generatedAt = "2026-12-28T00:00:00Z", projectRoot = "/r", files = emptyMap(), resourceNodes = nodes.toList(), relationships = emptyList(), statistics = GraphStatistics())
    private fun node(metadata: Map<String, Any>, path: String = "sql/sql_sample.xml") = ResourceNode(path, ResourceType.MYBATIS_MAPPER, "DATA_ACCESS", emptyList(), "", metadata)
    private fun detail(g: ProjectGraph, sr: String) = AgenticGraphTools(g, srText = sr).inspectNodeDetail("sql_sample.xml")["metadata"] as Map<*, *>

    @Test
    fun 상세_조회는_SQL_ID_100개까지_보이고_생략한_개수를_적는다() {
        val g = graph(node(mapOf("sql_id" to (1..130).map { "selectItem$it" } + "selectSurveyRawList", "table_name" to (1..23).map { "TB_$it" })))
        val m = detail(g, "survey raw 조회를 고친다")
        assertEquals(100, (m["sql_id"] as List<*>).size)
        assertEquals("요구사항과 맞는 ID가 먼저 온다", "selectSurveyRawList", (m["sql_id"] as List<*>).first())
        assertEquals(31, m["sql_id_omitted"])
        assertEquals(20, (m["table_name"] as List<*>).size)
        assertEquals(3, m["table_name_omitted"])
        val small = detail(graph(node(mapOf("sql_id" to (1..100).map { "q$it" }))), "")
        assertEquals("요구사항이 없으면 원래 순서다", (1..100).map { "q$it" }, small["sql_id"])
        assertFalse(small.containsKey("sql_id_omitted"))
    }

    @Test
    fun 이름을_그대로_적은_ID가_조각만_맞는_ID보다_먼저_온다() {
        val dict = DomainDictionary.load(graph(), domainNouns = true)
        val ids = listOf("selectSurveyDetailRaw", "getCount", "selectCount", "selectSurveyCount")
        assertEquals(listOf("selectCount", "selectSurveyDetailRaw", "selectSurveyCount", "getCount"), MetadataPromptView.ordered(ids, MetadataPromptView.words("selectCount 와 survey raw", dict)).let { r -> listOf(r[0]) + r.drop(1) })
        assertEquals(listOf("selectSurveyDetailRaw", "selectSurveyCount", "getCount", "selectCount"), MetadataPromptView.ordered(ids, MetadataPromptView.words("설문", dict)))
    }

    @Test
    fun 짧은_목록은_앞에서부터_자를_때보다_길어지지_않는다() {
        val dict = DomainDictionary.load(graph(), domainNouns = true)
        val words = MetadataPromptView.words("설문 이메일", dict)
        for (n in listOf(0, 1, 10, 11, 12, 40, 200)) for (sep in listOf(2, 3)) {
            val items = (1..n).map { if (it % 3 == 0) "selectSurveyVeryLongNameForOrdering$it" else "q$it" }
            fun len(l: List<String>) = l.sumOf { it.length } + sep * (l.size - 1)
            val s = MetadataPromptView.short(items, words, 10, sep)
            assertTrue("n=$n $s", len(s) <= len(items.take(10)))
            if (n <= 10) assertEquals(items.toSet(), s.toSet()) else assertEquals("외 ${n - (s.size - 1)}개", s.last())
        }
    }

    private class Capture : LLMClient {
        var prompt = ""
        override fun chat(systemPrompt: String, userCode: String, maxTokens: Int?, onChunk: ((String) -> Unit)?): OllamaChatResponse? = null
        override fun chatWithTools(systemPrompt: String, messages: List<ChatMessage>, maxTokens: Int?, tools: List<ToolDefinition>?, toolChoice: Any?, temperature: Double?): ChatCompletionResponse? {
            prompt = messages.mapNotNull { it.content }.joinToString("\n")
            return null
        }
        override fun fetchModels(baseUrl: String, apiKey: String): List<String>? = null
    }

    @Test
    fun 검증기_입력은_맞는_ID를_먼저_넣고_생략한_개수를_적는다() {
        val g = graph(node(mapOf("sql_id" to (1..30).map { "selectSomethingElse$it" } + "selectSurveyRawList")))
        val c = Capture()
        FileRelevanceVerifier(c, g, File("없는_폴더").toPath()).verify("survey raw 조회를 고친다", listOf(TargetFileSpec(1, "sql/sql_sample.xml", "MODIFY", "")))
        val line = c.prompt.lines().single { it.startsWith("- sqlIds: ") }
        assertTrue(line, line.startsWith("- sqlIds: selectSurveyRawList, "))
        assertTrue(line, Regex(", 외 \\d+개$").containsMatchIn(line))
        assertTrue(line, line.length <= ("- sqlIds: " + (1..10).joinToString(", ") { "selectSomethingElse$it" }).length)
    }

    @Test
    fun clarify는_앞_20개만_읽어_목록이_길어져도_점수가_그대로다() {
        fun scan(n: Int): String {
            val g = graph(ResourceNode("views/survey_write.jsp", ResourceType.VIEW, "PRESENTATION", emptyList(), "", mapOf("input_field" to (1..n).map { "survey_item_$it" })))
            val s = Stage0GraphScanner(g)
            return s.rescanUnverified(s.extractTokens("survey_item_1 survey"), emptyList()).toString()
        }
        assertEquals(scan(20), scan(40))
    }

    // ── survey_admin ──

    @Test
    fun 다시_만든_survey_admin_그래프에서_selectSurveyRawList를_찾는다() {
        Assume.assumeTrue(SurveyAdminResources.GRAPH.isFile)
        val old = Llm0RankRunner.Llm0Rank.loadGraph(SurveyAdminResources.GRAPH.path)
        val g = SurveyAdminResources.regenerate(old)
        val target = "selectSurveyRawList"
        val mapper = g.resourceNodes.single { it.path.endsWith("mysql/sql_survey.xml") }
        assertTrue(target in mapper.items("sql_id"))
        assertFalse("기존 그래프에는 없다", target in old.resourceNodes.single { it.path == mapper.path }.items("sql_id"))
        for (query in listOf("survey raw", target)) {
            val hit = AgenticGraphTools(g).searchGraphNodes(query).firstOrNull { it["path"] == mapper.path }
            assertTrue("$query: 검색 결과에 매퍼가 없다", hit != null)
            assertTrue("$query: ${hit!!["keyMethods"]}", target in (hit["keyMethods"] as List<*>))
        }
        val sr = "기존 설문조사 상세 조회 기능에 응답자 이메일 정보도 같이 내려주도록 백엔드를 수정해주세요"
        val meta = AgenticGraphTools(g, srText = sr).inspectNodeDetail(mapper.path)["metadata"] as Map<*, *>
        assertTrue(target in (meta["sql_id"] as List<*>))
        assertEquals("리소스 노드와 연결은 그대로다", old.resourceNodes.map { it.path to it.linkedTo }, g.resourceNodes.map { it.path to it.linkedTo })
    }
}
