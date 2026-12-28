package net.ib.ixpert.ops.wuwagent.agent.eval

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * B-48 D1 정답 확정(사용자, 2026-10-16): SurveyServiceImpl.java와 survey.write.js는 required, 나머지 6개는 role을 유지하되 출처에 "사용자 미확인"을 표시한다.
 * 2026-12-28(사용자): 미확인 6개 중 알림톡 DTO 2개를 reference로 바꿨다. 필수는 8개에서 6개가 됐다.
 * 같은 날 실제 구현 커밋(7c92105)과 대조해 SurveyDao, SurveyDaoImpl, SurveyDto를 required로 더했다. 필수는 9개다.
 */
class EvalScenariosD1GtTest {

    private val d1 = com.google.gson.Gson().fromJson(
        javaClass.getResource("/eval/scenarios.json")!!.readText(Charsets.UTF_8), EvalScenarioFile::class.java
    ).scenarios!!.first { it.id == "D1" }

    @Test
    fun d1ConfirmedFilesAreRequiredWithSource() {
        val gt = d1.gtOrEmpty()
        assertEquals(11, gt.size)
        assertEquals("알림톡 DTO 2개만 참고용", listOf("AlimtalkChnlDto.java", "AlimtalkTmplDto.java"), gt.filter { it.isReference() }.map { it.label() })
        assertEquals("나머지 9개는 required", 9, gt.count { it.countsForRecall() })
        assertEquals("구현 커밋 대조로 더한 3개", listOf("SurveyDao.java", "SurveyDaoImpl.java", "SurveyDto.java"),
            gt.filter { it.countsForRecall() && it.reason?.contains("사용자 확정(2026-12-28)") == true }.map { it.label() })
        val confirmed = gt.filter { it.reason?.contains("사용자 확정(2026-10-16)") == true }.map { it.label() }
        assertEquals(listOf("survey.write.js", "SurveyServiceImpl.java"), confirmed)
        val unchecked = gt.filter { it.reason?.contains("사용자 미확인") == true }.map { it.label() }
        assertEquals(listOf("survey_list.jsp", "survey_write.jsp", "survey.list.js", "sql_survey.xml"), unchecked)
        assertTrue(d1.mustNotAppearOrEmpty().isEmpty())
    }
}
