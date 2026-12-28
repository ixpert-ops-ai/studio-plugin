# SQL ID 상한 설계 (2026-12-28, 코드 변경 없음)

배경은 `docs/llm0_baseline.md` 9절이다. survey_admin 매퍼의 SQL ID 366개 중 143개가 그래프에 없다. 여기서는 저장 상한을 풀고, 줄이는 일은 LLM 입력에서만 하는 방법을 정한다.

측정값은 survey_admin 소스에 현행 정규식을 옮긴 읽기 전용 모의에서 나왔다(`C:/Workspace/graph/_audit/sqlcap_sim.js`, `sqlcap_score.js`, `sqlid_rank.js`, 저장소 밖). 현행 상한으로 돌리면 지금 그래프의 리소스 노드 73/73이 그대로 재현되므로 모의를 믿을 수 있다. 줄 번호는 이 문서를 쓴 시점의 코드 기준이다.

## 1. 결론

1. **저장:** 항목당 20개, 파일당 100개 상한을 없애고 XML 주석 안은 읽지 않는다.
2. **LLM 입력:** 탐색기의 상세 조회는 SQL ID 100개, 나머지 항목 20개. 검증기는 지금처럼 10개. 둘 다 SR과 맞는 것을 먼저 넣고 생략한 개수를 적는다.
3. **Stage 0 점수는 이번에 바꾸지 않는다.** 점수가 일치 개수만큼 더해져서 목록이 길어지면 큰 화면 파일이 유리해진다. Stage 0은 앞 20개만 읽게 해서 지금 값을 지킨다.
4. **그래프 재생성:** 리소스 노드만 다시 만드는 방법을 먼저 쓴다. IDE 없이 되고, Java 쪽이 그대로라 차이의 원인이 상한뿐이다. 배포용 그래프는 사람이 IDE에서 만든다.

## 2. 저장

| 위치 | 지금 | 변경 |
|---|---|---|
| `ResourceScanner.kt:32-33` | `maxHintsPerFile = 100`, `maxHintsPerCategory = 20` | 삭제 |
| `ResourceScanner.kt:71, 74, 80` | 상한에 닿으면 건너뜀 | 삭제 |
| `ResourceScanner.kt:117` | `distinct().take(20)` | `distinct()` |
| `ResourceScanner.kt:73, 105` | 원문 전체에서 찾음 | XML이면 `<!-- … -->`를 뺀 글에서 찾음 |

- 종류 판별(`:61`)은 원문 그대로 쓴다. 노드 수와 종류가 바뀌지 않게 하기 위해서다.
- 남는 안전 장치는 파일 크기 500KB(`:29`)와 값 길이 200자다.
- `:117`은 `FrontendDeepParser`가 넣은 state·methods·api_calls도 20개로 자르고 있다. 풀면 파서 자체 상한(30, 20, 10)이 적용되어 state가 최대 30개가 된다. 이 부분은 모의에 넣지 않았다.
- SQL 안의 `/* */` 주석은 그대로 읽는다. 이번 범위는 XML 주석뿐이다.

survey_admin에서 달라지는 개수:

| 종류.항목 | 전 | 후 | 바뀌는 파일 | 한 파일 최대 |
|---|---|---|---|---|
| 매퍼.sql_id | 223 | 365 | 9 | 64 |
| 매퍼.table_name | 199 | 395 | 9 | 69 |
| 매퍼.result_type | 79 | 91 | 5 | 13 |
| 설정.config_key | 140 | 395 | 7 | 65 |
| 스크립트.field | 144 | 260 | 12 | 40 |
| 화면.input_field | 164 | 210 | 6 | 36 |
| 화면.script_src | 80 | 83 | 1 | 23 |

- 365는 366에서 주석 처리된 1개를 뺀 값이다.
- result_type은 최대 13개인데도 늘어난다. 중복을 지우기 전에 20개로 자르기 때문이다.
- table_name은 `FROM`/`JOIN` 뒤의 대문자 낱말을 모두 받으므로(`:193-215`) 테이블이 아닌 이름이 섞일 수 있다. 얼마나 섞이는지는 확인하지 않았다.

## 3. LLM 입력

| 위치 | 지금 | 변경 |
|---|---|---|
| `AgenticSeedSelector.kt:781` `inspectNodeDetail` | metadata 전체 | sql_id·anyframe_query_id 100개, 나머지 항목 20개 |
| `AgenticSeedSelector.kt:714` 검색 결과 `keyMethods` | 앞 5개 | 검색어와 맞는 것부터 5개 |
| `FileRelevanceVerifier.kt:547, 551, 555` | 앞 10개 | SR과 맞는 것부터 10개 |
| `FileRelevanceVerifier.kt:559` script_src | 전부 | 10개 |

- **정렬:** 이름을 조각으로 나눠(`selectSurveyRawList` → select, survey, raw, list) SR 낱말과 맞는 조각이 많은 순, 같으면 원본 순서. 낱말은 SR의 영문 식별자, 사전으로 옮긴 한글 낱말, 탐색기가 이번 분석에서 쓴 검색어다.
- **생략 표시:** 자른 항목마다 `"sql_id_omitted": 12` 또는 `… 외 12개`를 붙인다. 모델이 목록을 전부로 오해하지 않게 하기 위해서다.
- **공통 함수:** 정렬과 자르기는 한 곳(`MetadataPromptView`, 신규)에 두고 세 곳이 같이 쓴다. LLM을 부르지 않는 순수 함수다.
- **SR 전달:** `AgenticGraphTools`는 SR을 모른다. 생성자에 `srText: String? = null`을 더하고 `AgenticSeedSelector.kt:31`에서 넘긴다. null이면 원본 순서다.

**상세 조회를 20개가 아니라 100개로 두는 이유:** 정렬만으로는 필요한 ID가 앞에 오지 않는다. R-EMAIL이 찾는 `selectSurveyRawList`의 위치는 `sql_survey.xml` 64개 중 다음과 같다.

| 정렬 낱말 | 위치 |
|---|---|
| 원본 순서 | 54 |
| survey | 33 |
| survey, detail, response, answer | 34 |
| survey, raw (탐색기가 raw로 검색했을 때) | 1 |

64개 중 41개가 이름에 survey를 갖고 있어 구분이 되지 않는다. 64개를 모두 넣어도 1,264자이므로 자르지 않는 편이 낫다. 이 파일의 metadata 전체는 1,222자에서 2,641자가 된다. 검증기는 파일 여러 개를 한 번에 넣으므로 10개를 유지하며, 이 경우 `selectSurveyRawList`가 보인다고 보장할 수 없다.

프롬프트 파일과 temperature는 바꾸지 않는다. 다만 LLM이 받는 도구 결과가 달라지므로 LLM을 켠 측정이 필요하다.

호출하는 곳이 없어 고치지 않는 코드: `LlmCandidateSelector.kt:395-397`, `ToolService.kt:125-136, 208-214`(둘 다 metadata를 자르지 않고 쓴다). 다시 쓰게 되면 같은 함수를 거쳐야 한다.

## 4. 연결과 점수가 바뀌는 범위

| 소비 지점 | 읽는 항목 | survey_admin에서 바뀌는 것 |
|---|---|---|
| `ResourceLinker.kt:68, 100, 154` | base_url, namespace, api_url, form_action | **없음**(연결이 바뀌는 노드 0개) |
| `FrameworkDetector.kt:55` | anyframe_query_id가 있는지만 | 없음 |
| `Stage0GraphScanner.kt:115` 식별자 실재 확인 | input_field | 20번째 뒤의 필드도 "있음"으로 판정 |
| `Stage0GraphScanner.kt:264-267` 점수 | input_field, field, methods, parameter_type | 아래 표. 앞 20개만 읽게 해 막는다 |
| `AgenticSeedSelector.kt:694-697` 검색 +25 | sql_id, input_field, methods | 아래 표 |

ISM과 APC도 저장된 api_url·form_action이 20개인 노드는 없어 연결이 크게 바뀔 것으로 보이지 않는다. 다만 상한은 중복을 지우기 전에 적용되므로, 저장된 개수가 20개보다 적어도 잘렸을 수 있다. 소스가 없어 ISM과 APC에서는 확인하지 못했다.

**검색 +25** (있으면 한 번만 더하므로 목록이 길어도 25점을 넘지 않는다):

| 낱말 | 맞는 노드 전 → 후 | 새로 받는 파일 |
|---|---|---|
| survey, email, send, excel | 변화 없음 | |
| raw | 2 → 3 | `mysql/sql_survey.xml` |
| user, detail, push | 14 → 16, 4 → 6, 2 → 4 | `mssql/sql_app.xml`, `oracle/sql_app.xml` |
| answer | 6 → 8 | `survey_terms.jsp`, `survey_write.jsp` |
| address | 0 → 1 | `survey_write.jsp` |

**Stage 0 일치 개수** (일치마다 1.0~5.0점이 더해지고 상한이 없다. 낱말 조각 일치로 센 근사값이다):

| 낱말 | 일치 수 전 → 후 | 바뀌는 노드 |
|---|---|---|
| survey | 8 → 22 | 4 |
| type | 5 → 12 | 3 |
| send | 7 → 8 | 1 |
| email, message, channel | 변화 없음 | |

그래서 `Stage0GraphScanner.kt:264-266`에 `take(20)`을 둔다. 더 넓게 읽을지는 점수 상한과 함께 따로 정한다. `:115`는 넓게 읽는 편이 맞으므로 자르지 않는다.

## 5. 예상 그래프 크기

| 그래프 | 지금 | 예상 | 근거 |
|---|---|---|---|
| survey_admin | 572,584바이트 | 약 594,000바이트(+21,652, 3.8%) | 모의로 계산 |
| ISM | 16.4MB | +0.6MB 안팎(4% 이하) | 추정. 20개로 찬 항목 208개(table_name 117, config_key 70, sql_id 21)가 모두 5배가 되고 값 하나가 35바이트라고 가정한 값 |
| APC | 23.5MB | 거의 그대로 | 매퍼 노드가 없고 20개로 찬 항목이 28개뿐(그중 스크립트 methods 10개는 파서 자체 상한도 20이라 늘지 않음) |
| member_market | 0.5MB | 계산하지 않음 | 매퍼 노드가 없음 |

## 6. survey_admin 그래프를 다시 만드는 방법

### 가. 리소스 노드만 (IDE 없이, 측정용으로 권장)

`ResourceScanner`는 폴더 경로만, `ResourceLinker`는 Java 노드만 받는다. 둘 다 PSI를 쓰지 않는다. 그래서 저장된 그래프를 읽어 Java 노드는 그대로 두고 리소스 노드만 다시 만들 수 있다.

1. 시험 폴더에 도구를 하나 둔다. 그래프 읽기 → 스캔 → 연결 → `DynamicViewResolver` → `ProjectGraphBuilder.kt:216-247`과 같은 순서로 합침 → 저장소 밖 새 폴더에 저장.
2. **먼저 상한을 풀기 전 코드로 돌려** 지금 그래프와 리소스 노드 73개가 같은지 확인한다. 다르면 멈춘다.
3. 상한을 푼 코드로 돌려 저장하고, 4절의 차이만 나오는지 확인한다.

### 나. 전체 (사람이 IDE에서 실행, 배포용)

원본 폴더와 그래프는 건드리지 않고 복사본에서 한다.

1. `survey_admin` 폴더를 다른 곳에 복사한다. **전체 경로에 `test`, `build`, `bin`, `lib`, `out`, `target`, `dist` 같은 폴더 이름이 있으면 안 된다.** 스캔 제외 규칙이 전체 경로를 보기 때문에(`ScanExclusionUtil.kt`) 리소스가 0개가 된다.
2. 복사본의 `.meta` 폴더를 지운다.
3. 상한을 푼 브랜치에서 `./gradlew runIde`를 실행하고, 열린 IDE에서 복사본을 연다. 인덱싱과 의존성 불러오기가 끝날 때까지 기다린다. 덜 끝나면 Java 관계가 빠질 수 있다.
4. 우클릭 메뉴에서 **Generate Project MetaGraph**를 누르고 복사본의 최상위 폴더를 고른다.
5. "프레임워크 자동 감지 결과" 창이 뜬다. 지금 그래프의 `frameworkType`과 같은 값을 고른다. 이 값은 IDE 설정에도 저장된다.
6. 완료 창이 뜨면 `<복사본>/.meta/project-graph.json`이 결과다. 복사본에 `.gitignore`가 없으면 새로 생긴다.
7. 지금 그래프와 비교한다. `files`와 `relationships`가 다르면 상한이 아니라 Java 분석 쪽 변화다(지금 그래프는 2026-09-15 생성). 이 차이는 따로 기록하고 섞어서 해석하지 않는다.

ISM과 APC는 소스가 이 PC에 없어 가, 나 모두 할 수 없다. 두 그래프는 다시 만들 때까지 지금 상한이 적용된 상태로 남는다.

## 7. 수정할 파일

| 파일 | 내용 |
|---|---|
| `service/metagraph/builder/ResourceScanner.kt:32-33, 71-80, 105, 117` | 상한 삭제, XML 주석 제외 |
| `service/metagraph/consumer/discovery/MetadataPromptView.kt` (신규) | 정렬, 자르기, 생략 개수 |
| `service/metagraph/consumer/discovery/AgenticSeedSelector.kt:31, 477-481, 714, 781` | SR 전달, 새 함수 사용 |
| `agent/FileRelevanceVerifier.kt:485, 515, 536-562` | SR 전달, 새 함수 사용 |
| `agent/clarify/Stage0GraphScanner.kt:264-266` | 앞 20개만 읽기 |

## 8. 시험

**새로 쓸 시험**

1. SQL ID 25개인 매퍼에서 25개가 모두 저장된다.
2. 한 파일의 힌트가 100개를 넘어도 뒤쪽 항목이 빠지지 않는다.
3. XML 주석 안의 SQL ID는 저장되지 않고, 여러 줄 주석도 같다. 매퍼 전체가 주석이어도 오류가 나지 않는다.
4. 주석을 빼도 노드 종류와 개수가 같다.
5. SR 낱말과 맞는 ID가 먼저 오고, 같은 점수는 원본 순서다. SR이 없으면 원본 순서다.
6. 100개를 넘으면 자르고 생략 개수를 적는다. 넘지 않으면 생략 표시가 없다.
7. 검증기 프롬프트도 같은 규칙으로 10개와 생략 개수를 낸다.
8. Stage 0 점수가 input_field 20개일 때와 40개일 때(앞 20개가 같으면) 같다.
9. 같은 입력을 두 번 돌리면 결과가 같다.

**바뀌는 기존 시험:** `ResourceScannerTest.kt:49`는 api_url이 20개 이하인지 본다. 상한이 없어지므로 "빠짐없이 저장되는지"로 바꾼다.

**회귀 확인**

- 지금 그래프로 m84: 실패 42건 그대로, 메시지 diff 0. 저장 쪽 변경은 이미 만들어진 그래프를 읽는 시험에 영향이 없어야 한다.
- 새 survey_admin 그래프로 LLM-0 재측정: 필수 정답이 줄지 않아야 한다. 하네스 survey_admin 블록이 바뀌면 원인을 적고 승인받은 뒤 기준선을 갱신한다.
- LLM을 켜고 R-EMAIL을 몇 번 돌려 `sql_survey.xml`이 후보에 드는지 본다. 이 변경의 효과는 여기서만 확인된다.

## 9. 순서

1. LLM 입력 정렬·상한과 Stage 0의 `take(20)`. 지금 그래프에서는 최대 20개라 상세 조회 개수가 그대로다.
2. 저장 상한 해제와 XML 주석 제외.
3. 6절 가로 새 그래프를 만들어 측정.
4. 결과가 좋으면 6절 나로 배포용 그래프 생성과 기준선 갱신.

1을 먼저 하는 이유는 저장부터 풀면 그 사이에 자르지 않은 목록이 프롬프트로 들어가기 때문이다.
