# 하네스 기준선 (Stage0EngineRoutedBaselineHarnessTest의 XML)

비교 도구: `scripts/compare-harness-blocks.js A.xml B.xml [--scenarios ... --exclude-line-prefix RefinedReq:]`

| 파일 | 의미 |
|---|---|
| `harness_58eb590_run1.xml` | 이전 기준선(58eb590, 2026-10 초). 엄격 그룹 5종 EXACT_MATCH 기준이었다. |
| `harness_a34c35a_m78.xml` | 직전 기준선: a34c35a(add/search 동작어를 이름 일치에서 제외) 이후, B-78 검증 `m78`(HEAD 248cd97)의 XML. |
| `harness_b83_seed_exception_cache.xml` | **현재 기준선**: 배치 예외 시드(SR이 배치 클래스를 직접 쓰면 시드), 제약 추출 캐시, 매퍼 계약 쌍 이후(B-83, 56bf977 기준 전체 시험 `m83a`). 변경 블록은 아래 "B-82 → B-83" 표. 2026-12-28에 APC 블록 2개만 S1c(36fb2b3) 이후 값으로 바꿨다(아래 "S1c 갱신"). |
| `harness_b82_seed_c.xml` | 직전 기준선: heuristicSeeds가 배치 이름(Batch/Runner/Job/Cli)을 시드에서 빼고 점수 상위 5 + 한글 근거 전용 2개를 고르도록 바뀐 뒤(B-82, 91a5922). 변경 내용은 아래 "B-80 → B-82" 표. |
| `harness_b80_seed_score.xml` | 직전 기준선: heuristicSeeds를 점수 기반 선정으로 바꾼 뒤(B-80, dd09019). LlmOff 블록의 대체 시드가 바뀌어 survey_admin 후보 11→17, APC Transit Card 21→31, ISM Core GT 0/4→4/4. LlmOn 2종은 후보 수만 14→15, 17→25로 달라졌다(RefinedReq 줄은 같음). |
| `harness_b79_scorer_dict.xml` | 직전 기준선: 사전의 "설문" → survey 항목을 분석 점수기에만 적용한 뒤(B-79). 처음 올린 b2402bd 기준선(전역 적용)은 그 변경이 시험 5건을 깨서 되돌리며 지웠다. |

## S1c 갱신: b83 파일의 APC 블록 2개(2026-12-28)
`harness_b83_seed_exception_cache.xml`에서 `[GT Baseline: …]`부터 `[MockTelemetry: …]`까지의 블록 2개만 m84 `strat10`(36fb2b3의 코드) 결과로 바꿨다. 블록 밖의 바이트와 나머지 5블록은 그대로다. 그래서 블록 밖의 진단 로그(`=== Stage 3 Candidates ===` 등)는 이전 실행의 것이고 비교에도 쓰지 않는다.

| 블록 | Top-30 수 | 정답 생존 |
|---|---|---|
| APC Transit Card (Intent=LlmOff) | 31 → 10 | 1/5 → 5/5 |
| APC DEM Isolated (Intent=LlmOn) | 30 → 22 | 0/5 → 1/5 (ACMBTBAPC024DEM) |

- **위치:** `docs/baselines/harness_b83_seed_exception_cache.xml`, git 추적 파일(저장소 안은 LF, Windows 작업 폴더는 `core.autocrlf`로 CRLF).

| | 작업 폴더(CRLF) sha256 | 저장소 내용(LF) sha256 | git blob |
|---|---|---|---|
| 갱신 전 | `2ecec9367f0eb7d3ecf6a923cb9fd97957f00ec8587f18e94b76c0883962678a` | `5a84d1382fea8f49ec8d6c66b899bcf43830975d884cf79d7930a5c621831c72` | `d2699877` |
| 갱신 후 | `b159298ed4fe5d42e6b07019fa7244f1b3e821287bc778f5876ed063f7855638` | `728c5ddba93bc0148bdc2eb4ccf6021f3b7b877a9d50990964581da07a9a5e67` | `86bedbeb` |

- **커밋 메시지 정정:** 이 갱신은 커밋 `c5c7bb3`에 있다. 그 커밋의 메시지는 "test(eval): R-EMAIL 정답 확정(verified) …"으로 잘못 들어갔고(직전 회차의 메시지 파일을 그대로 씀), 실제 내용은 b83 APC 블록 2개 갱신이다. 이미 push되어 메시지는 고치지 않았다. R-EMAIL 정답 확정은 `dc8c17e`다.
- **DEM Isolated에서 024DEM이 시드가 된 근거:** 이름이 SR 원문에 그대로 적혀 있다. 원문은 "aCMBTBAPC024DEM.selTrcdIsInf 참조하여 …"(`Stage0EngineRoutedBaselineHarnessTest.kt:421`)이고 사용자 발화(`:425`)에도 있다.
- **전달 경로:** 모의 LLM의 정제문은 이름을 빠뜨린다 → `Stage0ClarificationEngine.kt:1503`이 원문·발화와 정제문을 비교해 빠진 식별자를 `retentionAudit.missingBeforeFix`(`:1589`)에 남긴다 → `AnalyzeInputResolver.kt:62-68`이 정제문 뒤에 `aCMBTBAPC024DEM`, `selTrcdIsInf`를 한 줄씩 붙인다 → `AgenticSeedSelector.kt:354`의 대체 경로가 `exactNameFirstSeeds`(`:369`)로 그 이름과 완전 일치하는 클래스를 첫 시드로 둔다.

## B-82 → B-83에서 달라진 블록(2026-11-03)
7블록 중 3블록(APC Transit Card, survey_admin LlmOff, ISM Core)은 EXACT_MATCH이고 4블록(Ablation-a, survey_admin LlmOn, Ablation-b, APC DEM Isolated)이 달라졌다(정답 손실 없음).

| 블록 | 변화 | 원인 |
|---|---|---|
| Ablation-a (survey_admin LlmOff refined + 5 identifier lines) | 시드에 `AlimtalkTemplateBatchRepository` 추가(6 → 7개), Top-30 수 같음 | SR의 식별자 줄이 그 클래스를 직접 쓰므로 배치 이름 제외의 예외(B-83, 직접 영문 식별자 일치)가 적용됨 |
| survey_admin (Intent=LlmOn) | Top-30 18 → 19 | 같은 예외·계약 쌍 변경으로 후보 1개 증가 |
| Ablation-b, APC DEM Isolated (LlmOn) | MockTelemetry의 `Clarify_Constraints` 호출 3 → 2 | 제약 추출 캐시(확정 때 답변 직후 결과 재사용) |

## B-80 → B-82(시드에서 배치 이름 제외)에서 달라진 블록(2026-11-03)
전체 7블록이 모두 달라졌다(LlmOn 블록도 탐색기 대체 경로의 시드를 쓴다). 대체 시드가 배치 클래스를 더는 포함하지 않아서이며 정답 손실은 없다(15쌍 필수 정답 손실 0, 측정은 `MeasureB82Test`/`SeedDesignB81Test`).

| 블록 | Top-30 수(전 → 후) | 시드 변화 |
|---|---|---|
| APC Transit Card (Intent=LlmOff) | 31 → 31 | #2가 ACMBTBAPC006DEM(54, Seed Class 보호) → ACMBTBAPC008DEM(62) |
| survey_admin (Intent=LlmOff) | 17 → 13 | 배치 시드 제거 |
| Ablation-a | 17 → 13 | SurveyPartExport*·AlimtalkTemplateBatch* 제거, SurveyDto·SurveyQImgDto·ReviewDto 추가 |
| ISM Core (Intent=LlmOff) | 30 → 16 | 후보 잡음 감소 |
| survey_admin (Intent=LlmOn) | 15 → 18 | |
| Ablation-b | 15 → 18 | SurveyPartExportCli → ClosingLinkDto, ReviewDto |
| APC DEM Isolated (Intent=LlmOn) | 25 → 30 | |

## a34c35a 기준선에서 달라진 블록(2026-10-29, B-79)
`survey_admin (Intent=LlmOff)`와 `Ablation-a (survey_admin LlmOff refined + 5 identifier lines)` 두 블록의 Top-30이 12개 → 11개이고, 차이는 한 파일뿐이다.

| 순번(전) | 파일 | 점수·경로(전) | 현재 |
|---|---|---|---|
| #5 | `address/dao/AddressDaoImpl.java` `[FP]` | 55, `SERVICE_TO_REPO_OR_BIZ` | 빠짐 |

나머지는 순번이 한 칸씩 당겨졌다(정답 `★[GT]` sql_survey.xml #4, SurveyServiceImpl #10 → #9). 정답 파일은 그대로다. 원인: `add`(추가의 번역)가 부분 문자열로 Address*에 약한 점수 10.7을 줘 점수 55로 살아 있던 것이 45로 내려가 탈락(a34c35a).
다른 5개 블록(APC Transit Card, ISM Core, Ablation-b, 제외 그룹 2종)은 이전 기준선과 같다.

## 직전(a34c35a) → 현재(B-79, 점수기 전용 설문 사전)에서 달라진 블록
survey_admin 4개 블록(`survey_admin (Intent=LlmOff)`, `Ablation-a`, `Ablation-b`, `survey_admin (Intent=LlmOn)`)의 **점수만** 달라졌고 후보 집합과 순서 규칙은 같다(후보 추가·삭제 0). 정답(★GT)은 모두 그대로다. APC Transit Card, ISM Core, APC DEM Isolated는 같다.
- LlmOff와 Ablation-a: Top-30 11개 그대로. 정답 점수 sql_survey.xml 5 → 15, SurveyServiceImpl 65 → 75. 같은 survey 패키지의 후보 점수 +10(SurveyDaoImpl 70 → 80, SurveyDto 75 → 85, SurveyDao 40 → 50, ReviewDto 65 → 75 등), 배치의 SurveyPartExportRunner 60 → 70(이름에 survey가 있어서).
- Ablation-b와 LlmOn: Top-30 14개 그대로. sql_survey.xml 0 → 10, SurveyDaoImpl 65 → 75, SurveyPartExportRunner 60 → 70.
- 원인: 사전에 "설문"이 없어 SR 이름 일치 근거가 비어 있던 것이 점수기에서 채워졌다(DomainDictionary.kt DOMAIN_TERMS, RelevanceScorer.kt).
