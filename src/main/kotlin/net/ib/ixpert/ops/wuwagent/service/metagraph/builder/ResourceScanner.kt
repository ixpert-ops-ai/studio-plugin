package net.ib.ixpert.ops.wuwagent.service.metagraph.builder

import net.ib.ixpert.ops.wuwagent.service.metagraph.model.ResourceNode
import net.ib.ixpert.ops.wuwagent.service.metagraph.model.ResourceType
import java.io.File
import java.nio.file.Path

class ResourceScanner(private val projectRoot: Path) {

    // 스캔할 확장자 (화이트리스트)
    private val targetExtensions = setOf(
        "xml", "js", "ts", "tsx", "jsp", "html", "vue",
        "properties", "yml", "yaml", "sql"
    )

    // 제외할 파일 패턴 (라이브러리 파일)
    private val excludeFilePatterns = setOf(
        Regex(""".*\.min\.js$"""),
        Regex(""".*\.bundle\.js$"""),
        Regex(""".*jquery.*\.js$""", RegexOption.IGNORE_CASE),
        Regex(""".*bootstrap.*""", RegexOption.IGNORE_CASE),
        Regex(""".*polyfill.*""", RegexOption.IGNORE_CASE),
        Regex(""".*\.d\.ts$"""),
        Regex(""".*pom\.xml$"""),
        Regex(""".*web\.xml$""")
    )

    // 크기 제한
    // 항목 수는 자르지 않는다(뒤쪽 SQL ID가 그래프에서 사라졌다). LLM 입력으로 쓸 때 MetadataPromptView가 줄인다.
    private val maxFileSizeBytes = 500_000L  // 500KB

    companion object {
        /** XML 주석을 지운다. CDATA 안의 `<!--`는 주석이 아니므로 그대로 둔다. 닫히지 않은 주석도 그대로 둔다. */
        internal fun stripXmlComments(text: String): String {
            val out = StringBuilder(text.length)
            var i = 0
            while (i < text.length) {
                val comment = text.indexOf("<!--", i)
                if (comment < 0) break
                val cdata = text.indexOf("<![CDATA[", i)
                if (cdata in 0 until comment) {
                    val end = text.indexOf("]]>", cdata).let { if (it < 0) text.length else it + 3 }
                    out.append(text, i, end)
                    i = end
                    continue
                }
                val end = text.indexOf("-->", comment + 4)
                if (end < 0) break
                out.append(text, i, comment).append(' ')
                i = end + 3
            }
            return out.append(text, i, text.length).toString()
        }
    }

    fun scan(): List<ResourceNode> {
        return projectRoot.toFile().walkTopDown()
            .onEnter { dir -> !ScanExclusionUtil.shouldExclude(dir.name, dir.path) }
            .filter { file ->
                file.isFile
                && file.extension in targetExtensions
                && file.length() < maxFileSizeBytes
                && isNotExcludedFile(file)
            }
            .mapNotNull { file -> scanFile(file) }
            .toList()
    }

    private fun isNotExcludedFile(file: File): Boolean {
        return excludeFilePatterns.none { it.matches(file.name) }
    }

    private fun scanFile(file: File): ResourceNode? {
        val content = try {
            file.readText(Charsets.UTF_8)
        } catch (e: Exception) {
            return null
        }

        if (content.length > maxFileSizeBytes) return null

        val type = classifyType(file, content)
        if (type == ResourceType.UNKNOWN) return null

        val patterns = ScanProfiles.getProfileForExtension(file.extension)
        if (patterns.isEmpty()) return null

        // 종류는 원문으로 판별하고(위), 항목은 XML 주석을 뺀 글에서 찾는다
        val body = if (file.extension.equals("xml", ignoreCase = true)) stripXmlComments(content) else content
        val hints = mutableMapOf<String, MutableList<String>>()

        patterns.forEach { pattern ->
            pattern.regex.findAll(body).forEach inner@{ match ->
                val value = match.groupValues[pattern.groupIndex].trim()
                if (value.isEmpty() || value.length > 200) return@inner
                hints.getOrPut(pattern.category) { mutableListOf() }.add(value)
            }
        }

        // 힌트가 하나도 없으면 노드 미생성 (단, CONFIG 파일은 힌트 없어도 생성될 수 있으나 여기선 힌트 필수)
        if (hints.isEmpty() && type != ResourceType.CONFIG) return null

        // P6: Frontend Resource Deep Parsing 연동
        if (type == ResourceType.SCRIPT || type == ResourceType.VIEW) {
            val extensionLower = file.extension.lowercase()
            if (extensionLower == "vue" || extensionLower == "js" || extensionLower == "ts" || extensionLower == "tsx") {
                val deepMetadata = net.ib.ixpert.ops.wuwagent.service.metagraph.analyzer.FrontendDeepParser.parse(content)
                deepMetadata.forEach { (key, list) ->
                    val categoryList = hints.getOrPut(key) { mutableListOf() }
                    categoryList.addAll(list)
                }
            }
        }

        // 테이블 매칭 후처리 (탐욕적 매칭 보완)
        if (hints.containsKey("table_name")) {
            val initialTables = hints["table_name"] ?: emptyList()
            hints["table_name"] = extractAdditionalTables(body, initialTables).toMutableList()
        }

        val relativePath = projectRoot.relativize(file.toPath()).toString().replace("\\", "/")
        val localName = extractLocalName(file, content, type, relativePath)

        return ResourceNode(
            path = relativePath,
            type = type,
            layer = classifyLayer(type, relativePath),
            linkedTo = emptyList(),
            linkType = "",
            metadata = hints.mapValues { it.value.distinct() },
            localName = localName
        )
    }

    private fun extractLocalName(file: File, content: String, type: ResourceType, relativePath: String): String? {
        if (type != ResourceType.VIEW) return null

        val lowerPath = relativePath.lowercase().replace("\\", "/")
        if (lowerPath.contains("/common/") || lowerPath.contains("/layout/") || lowerPath.contains("/auth/") || lowerPath.contains("/login")) {
            return null
        }

        // 1순위: 문서 순서상 첫 번째 <h1~3> 헤딩
        val hMatch = Regex("""<h[1-3][^>]*>([\s\S]*?)<\/h[1-3]>""", RegexOption.IGNORE_CASE).find(content)
        if (hMatch != null) {
            val text = hMatch.groupValues[1].replace(Regex("""<[^>]+>"""), "").trim()
            val kor = Regex("""[가-힣\s]+""").findAll(text).map { it.value.trim() }.filter { it.length >= 2 }.joinToString(" ").trim()
            if (kor.length in 2..30 && !kor.contains("\${")) {
                return kor
            }
        }

        // 2순위 (폴백): <title>
        val titleMatch = Regex("""<title[^>]*>([\s\S]*?)<\/title>""", RegexOption.IGNORE_CASE).find(content)
        if (titleMatch != null) {
            val text = titleMatch.groupValues[1].replace(Regex("""<[^>]+>"""), "").trim()
            val kor = Regex("""[가-힣\s]+""").findAll(text).map { it.value.trim() }.filter { it.length >= 2 }.joinToString(" ").trim()
            if (kor.length in 2..30 && !kor.contains("\${") && !kor.contains("Hyundai", ignoreCase = true)) {
                return kor
            }
        }

        return null
    }

    private fun classifyType(file: File, content: String): ResourceType {
        return when (file.extension.lowercase()) {
            "xml" -> {
                when {
                    file.name == "AndroidManifest.xml" -> ResourceType.CONFIG
                    content.contains("<mapper") && content.contains("namespace") -> ResourceType.MYBATIS_MAPPER
                    content.contains("<queryService") -> ResourceType.MYBATIS_MAPPER // Anyframe
                    content.contains("<beans") || content.contains("<bean ") -> ResourceType.SPRING_XML
                    content.contains("<configuration") && content.contains("<mappers") -> ResourceType.MYBATIS_CONFIG
                    content.contains("<configuration") && content.contains("<appender") -> ResourceType.CONFIG
                    else -> ResourceType.UNKNOWN
                }
            }
            "js", "ts", "tsx" -> {
                val hasApiCall = content.contains("$.ajax") || content.contains("fetch(") || content.contains("axios") || content.contains("queryService.")
                val hasDomManipulation = content.contains("getElementById") || content.contains("$(\"#") || content.contains("document.querySelector")
                if (hasApiCall || hasDomManipulation) ResourceType.SCRIPT else ResourceType.UNKNOWN
            }
            "jsp", "html", "vue" -> ResourceType.VIEW
            "properties", "yml", "yaml" -> ResourceType.CONFIG
            "sql" -> ResourceType.SQL_MIGRATION
            else -> ResourceType.UNKNOWN
        }
    }

    private fun classifyLayer(type: ResourceType, path: String): String {
        return when (type) {
            ResourceType.MYBATIS_MAPPER -> "DATA_ACCESS"
            ResourceType.CONFIG -> "INFRASTRUCTURE"
            ResourceType.SQL_MIGRATION -> "DATA_ACCESS"
            ResourceType.SCRIPT, ResourceType.VIEW -> "PRESENTATION"
            ResourceType.SPRING_XML -> when {
                path.contains("security") -> "INFRASTRUCTURE"
                path.contains("context") -> "INFRASTRUCTURE"
                else -> "INFRASTRUCTURE"
            }
            else -> "UNKNOWN"
        }
    }

    private fun extractAdditionalTables(content: String, initialTables: List<String>): List<String> {
        val fromBlocks = Regex("""(?:FROM|JOIN)\s+(.+?)(?:WHERE|ORDER|GROUP|HAVING|LIMIT|;|<)""",
            setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
            .findAll(content)
            .map { it.groupValues[1] }

        val tablePattern = Regex("""[A-Z][A-Z0-9_]{2,}""")
        val allTables = mutableSetOf<String>()
        allTables.addAll(initialTables)

        fromBlocks.forEach { block ->
            tablePattern.findAll(block).forEach { match ->
                val candidate = match.value
                if (candidate.uppercase() !in SQL_RESERVED_WORDS) {
                    allTables.add(candidate)
                }
            }
        }
        return allTables.toList()
    }

    private val SQL_RESERVED_WORDS = setOf(
        "SELECT", "FROM", "WHERE", "AND", "OR", "NOT", "IN",
        "EXISTS", "BETWEEN", "LIKE", "NULL", "ORDER", "GROUP",
        "HAVING", "LIMIT", "OFFSET", "INNER", "OUTER", "LEFT",
        "RIGHT", "CROSS", "ASC", "DESC", "INSERT", "INTO",
        "VALUES", "UPDATE", "SET", "DELETE", "CREATE", "ALTER",
        "DROP", "TABLE", "INDEX", "VARCHAR", "INTEGER", "DATE"
    )
}
