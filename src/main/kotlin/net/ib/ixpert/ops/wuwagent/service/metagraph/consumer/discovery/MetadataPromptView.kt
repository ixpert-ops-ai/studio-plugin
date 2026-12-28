package net.ib.ixpert.ops.wuwagent.service.metagraph.consumer.discovery

/**
 * 리소스 노드의 metadata(SQL ID, 화면 필드 등)를 LLM 입력으로 줄이는 한 곳.
 * 그래프에는 전부 저장하고 여기서만 자른다: 요구사항·검색어와 맞는 항목을 먼저 두고(같으면 원래 순서) 생략한 개수를 적는다.
 */
object MetadataPromptView {
    /** 상세 조회에서 SQL ID를 보이는 최대 개수. 이름만으로는 구분되지 않는 ID가 많아 20개로 자르면 필요한 것이 빠진다. */
    const val SQL_ID_LIMIT = 100
    const val DEFAULT_LIMIT = 20
    private val SQL_ID_KEYS = setOf("sql_id", "anyframe_query_id")

    /** identifiers: 글에 적힌 영문 이름 전체, segments: 이름 조각과 한글을 옮긴 영문(동작어·범용어 제외). 모두 소문자. */
    class Words(val identifiers: Set<String>, val segments: Set<String>) {
        operator fun plus(o: Words) = Words(identifiers + o.identifiers, segments + o.segments)
    }

    val NONE = Words(emptySet(), emptySet())

    private val ENGLISH = Regex("[A-Za-z][A-Za-z0-9_]+")
    private val KOREAN = Regex("[가-힣]{2,}")
    private val SEGMENT = Regex("[^A-Za-z0-9]+|(?<=[a-z0-9])(?=[A-Z])|(?<=[A-Z])(?=[A-Z][a-z])")

    private fun segmentsOf(name: String): List<String> = name.split(SEGMENT).filter { it.length >= 2 }.map { it.lowercase() }

    fun words(text: String, dictionary: DomainDictionary): Words {
        val names = ENGLISH.findAll(text).map { it.value }.toList()
        val translated = KOREAN.findAll(text).flatMap { dictionary.translate(it.value) }.map { it.lowercase() }
        return Words(
            names.map { it.lowercase() }.toSet(),
            (names.flatMap { segmentsOf(it) } + translated).filter { it.length >= 2 && !GenericTranslationTokens.isGeneric(it) }.toSet()
        )
    }

    /** 이름 전체가 글에 적힌 항목 → 맞는 조각이 많은 항목 → 원래 순서. */
    fun ordered(items: List<String>, words: Words): List<String> =
        if (words.identifiers.isEmpty() && words.segments.isEmpty()) items
        else items.sortedByDescending { if (it.lowercase() in words.identifiers) Int.MAX_VALUE else segmentsOf(it).toSet().count { s -> s in words.segments } }

    /** 상세 조회용: 항목마다 상한까지만 두고, 자른 항목은 `<이름>_omitted`에 생략한 개수를 적는다. */
    fun detail(metadata: Map<String, Any>, words: Words): Map<String, Any> {
        val out = LinkedHashMap<String, Any>()
        for ((key, value) in metadata) {
            if (value !is List<*>) { out[key] = value; continue }
            val all = ordered(value.mapNotNull { it?.toString() }, words)
            val limit = if (key in SQL_ID_KEYS) SQL_ID_LIMIT else DEFAULT_LIMIT
            out[key] = all.take(limit)
            if (all.size > limit) out["${key}_omitted"] = all.size - limit
        }
        return out
    }

    /** 후보 요약용: 항목마다 [DEFAULT_LIMIT]개까지([short] 규칙). */
    fun compact(metadata: Map<String, Any>, words: Words, separatorLength: Int = 2): Map<String, Any> =
        metadata.mapValues { (_, v) -> if (v is List<*>) short(v.mapNotNull { it?.toString() }, words, DEFAULT_LIMIT, separatorLength) else v }

    /**
     * 짧은 목록용: 최대 [max]개. 넘치면 맞는 항목부터 담고 끝에 "외 N개"를 붙인다.
     * 이어 붙인 길이가 앞에서부터 [max]개를 그대로 넣었을 때의 길이를 넘지 않게 담는다(정렬과 생략 표시 때문에 LLM 입력이 늘지 않게).
     * @param separatorLength 항목 사이에 들어가는 글자 수(", "는 2, JSON 배열의 `","`는 3)
     */
    fun short(items: List<String>, words: Words, max: Int, separatorLength: Int = 2): List<String> {
        if (items.size <= max) return ordered(items, words)
        fun length(list: List<String>) = list.sumOf { it.length } + separatorLength * (list.size - 1)
        fun note(shown: Int) = "외 ${items.size - shown}개"
        val budget = length(items.take(max))
        val shown = mutableListOf<String>()
        for (item in ordered(items, words)) {
            if (shown.size == max) break
            if (length(shown + item + note(shown.size + 1)) <= budget) shown.add(item)
        }
        return if (shown.isEmpty()) items.take(max) else shown + note(shown.size)
    }
}
