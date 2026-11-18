# ImpactReport v1 설계 (초안)

`/analyze` 결과를 구조화된 영향도 보고서로 남기는 설계다. 2026-11-18 작성, 구현 전.
관련 문서: [산출물 양식 채우기 설계](deliverable_export_design.md) 4장, [산출물 표준안](deliverable_templates_standard.md) 2장.

## 1. 목적과 범위

**목적:** 분석 파이프라인이 이미 계산하지만 화면용 문자열로만 남기거나 버리는 정보를 하나의 구조로 남긴다. 사용처는 네 곳이다.
- 결과 화면
- `/implement` 입력
- 평가(`LiveEvalTest`)
- 산출물 내보내기(변경영향 분석서)

**v1에서 하는 것:**
- 이미 계산된 값(필수/선택, LLM 사유, 탐색 근거)을 필드로 저장한다.
- 그래프에서 결정적으로 얻을 수 있는 값(프로그램명, 계층, 데이터 영향, 연관 영향, 등급 제안)을 더한다.

**v1에서 하지 않는 것:**
- **파일 선정은 바꾸지 않는다.** 보고서의 대상 파일 목록은 `RequirementAnalysisResult.targetFiles`와 경로와 순서가 같아야 한다(불변식, 6장).
- 새 LLM 호출을 넣지 않는다. 위험, 테스트 범위, 이행 순서 같은 [AI] 칸은 v2다.
- 결과 화면 문구는 바꾸지 않는다. 화면이 보고서를 읽도록 바꾸는 것은 별도 작업이다.

## 2. 현재 상태 (코드 확인 결과)

| 정보 | 지금 있는 곳 | 문제 |
|---|---|---|
| 필수/선택 | `PathRoles.classify` 반환값(`RequirementAnalysisPipeline.kt:502` 지역 변수 `pathRoles`) | 결과 객체에 남지 않음 |
| LLM 사유 | Stage 3 검증 결과의 `TargetFileSpec.description` | 탐색 단계에서는 같은 필드에 `"Score: n, Via: ..."`가 들어감(`:273`) |
| 탐색 근거 | `ScoredFile.hopDistance`, `fromPath`, `discoveryReason`, `DiscoveryMetadata.expansionTrace`(경로 → `ExpansionStep(hop, via, from)`) | 결과 객체에 남지 않음 |
| 프로그램명, 계층 | 그래프 `FileNode.koreanComments`, `localName`, `layer`, `fileType`, `anyframeRole` | 결과와 연결되지 않음 |
| 매퍼의 SQL ID, 테이블 | 그래프 `ResourceNode.metadata`(`sql_id`, `table_name`, `parameter_type`, `result_type`) | 매퍼 단위로만 있음(SQL ID별 테이블 없음). `table_name`에 `ROWNUM` 같은 잡음이 섞임 |
| Anyframe 테이블 | 관계 `MAPS_TO_TABLE`, `DemMethodInfo.sqlId` | 결과와 연결되지 않음 |
| 연관 영향 | `MetaImpactAnalyzer.analyze`(역방향 BFS, `/impact` 명령이 사용) | `/analyze`에서는 계산하지 않음. Java 파일만 따라가고 JSP/JS 리소스는 따라가지 않음 |
| 가정, 미해결 질문 | `ClarifyIntent.unresolvedItems`, `unconfirmedExclusions`, `RequirementAnalysisResult.confirmItems`, `ClaimedFieldCheck` 결과와 `decisionBlock` | 여러 곳에 흩어져 있음 |
| 변경 위험 | 그래프 `FileNode.riskAssessment`(점수, 등급, 사유) | 결과와 연결되지 않음 |

**그래프가 다루지 않는 영역:** 그래프 빌더 코드에서 다음을 추출하는 부분을 찾지 못했다.
- 배치: `@Scheduled`, Job 등 별도 추출 없음. 이름 휴리스틱(`Batch|Runner|Job`)만 있음
- 대외 전문 레이아웃
- 공통 코드 테이블 사용처
- DB 객체(프로시저, 뷰). 리소스 유형에는 `SQL_MIGRATION`만 있음

보고서는 이 영역을 "분석 범위 밖"으로 명시해야 한다(3.6).

## 3. 스키마

필드마다 출처가 고정되어 있어 값마다 출처 래퍼를 두지 않는다. 출처는 각 필드 주석의 [자동]/[AI]로 표시한다. 사람이 고친 값의 추적은 v2(SrRecord)에서 한다.

```kotlin
data class ImpactReport(
    val schemaVersion: Int = 1,
    val meta: ReportMeta,
    val requirement: RequirementSection,
    val targets: List<ImpactTarget>,          // targetFiles와 같은 경로·순서(불변식)
    val newFiles: List<NewTarget>,            // CREATE 제안
    val removed: List<RemovedCandidate>,      // 기존 removedCandidates 그대로
    val data: List<DataImpact>,
    val related: List<RelatedImpact>,
    val grade: GradeSuggestion,
    val coverage: Coverage
)
```

### 3.1 ReportMeta [자동]
| 필드 | 출처 |
|---|---|
| `analyzedAt` | 분석 시각 |
| `graphGeneratedAt`, `frameworkType` | 그래프 |
| `model` | LLM 클라이언트 설정 |
| `sourceAvailable` | 프로젝트 루트에서 소스를 읽을 수 있었는가(그래프만 있는 프로젝트는 false) |
| `incomplete`, `usedFallback` | 기존 결과 값 |

### 3.2 RequirementSection
| 필드 | 출처 | 원천 |
|---|---|---|
| `original` | [사람] | `ClarifyIntent.originalRequirement` 또는 입력 원문 |
| `refined` | [AI] | `ClarifyIntent.refinedRequirement` |
| `items: List<ReqItem>` | [자동]/[AI] | 아래 |

`ReqItem(kind, text, origin, answered)`
- `kind`: `FACT`(확인한 사실) / `ASSUMPTION`(가정) / `OPEN_QUESTION`(미해결 질문)
- `origin`: `UNRESOLVED_ITEM`, `UNCONFIRMED_EXCLUSION`, `CLAIMED_FIELD`, `DECISION_BLOCK`, `CONFIRM_ITEM` 중 하나
- 흩어진 다섯 출처를 이 하나의 목록으로 모은다. 같은 문장이 여러 출처에서 오면 하나로 합친다.

### 3.3 ImpactTarget
| 필드 | 출처 | 원천 |
|---|---|---|
| `order`, `path`, `changeType` | [자동] | `TargetFileSpec` |
| `className`, `programName` | [자동] | 그래프. 이름은 `localName` → `koreanComments` 첫 줄 → 클래스명 순 |
| `layer`, `fileType`, `anyframeRole` | [자동] | 그래프 |
| `role`, `roleReason` | [자동] | `PathRoles`. 판정 못 하면 `UNDETERMINED` |
| `llmReason` | [AI] | Stage 3 사유. `"Score:"`/`"Via:"` 문자열은 제외 |
| `evidence: Evidence` | [자동] | 아래 |
| `riskScore`, `riskReasons` | [자동] | 그래프 `riskAssessment`(계산 안 된 경우 null) |
| `pinned` | [자동] | 사용자가 되살린 파일 여부 |

`Evidence(isSeed, hop, chain: List<EvidenceStep>)`, `EvidenceStep(from, relation, to)`
- `expansionTrace`를 `from`을 따라 시드까지 거슬러 올라가 사슬로 복원한다.
- 예: 시드 `CardUseController` → `DEPENDS_ON` → `CardUseServiceImpl` → `SERVICE_TO_REPO` → `CardUseMapper`
- 분석서의 "근거(그래프 경로)" 칸이 이 사슬을 문자열로 보여준다.

### 3.4 NewTarget
`suggestedPath`, `fileType`, `reason`([AI]), `referencePattern`. 기존 `NewFileProposal`을 그대로 옮긴다.

### 3.5 DataImpact
| 필드 | 출처 | 원천 |
|---|---|---|
| `table` | [자동] | 매퍼 `table_name`(잡음 제거) 또는 `MAPS_TO_TABLE` |
| `sqlIds` | [자동] | 매퍼 `sql_id`, Anyframe `DemMethodInfo.sqlId` |
| `mapperPath` | [자동] | 대상 파일 중 매퍼, 또는 대상 DAO와 `namespace_binding`으로 연결된 매퍼 |
| `columns` | [자동] | 소스가 있을 때만: `ClaimedFieldCheck`가 읽은 매퍼 XML |
| `crud` | [자동] | 소스가 있을 때만: SQL 문 종류(select/insert/update/delete) |
| `precision` | [자동] | `MAPPER_LEVEL`(그래프만, 매퍼 단위) / `SQL_LEVEL`(소스로 SQL ID별 확인) |

- 그래프만 있는 프로젝트(ISM, APC)는 `MAPPER_LEVEL`이다. 테이블은 나오지만 SQL ID별 테이블, 컬럼, CRUD는 비어 있다.
- `table_name` 잡음 제거: SQL 키워드와 의사 컬럼(`ROWNUM`, `DUAL`, `SYSDATE` 등) 제외 목록을 둔다. 목록은 평가 사례로 보강한다.

### 3.6 RelatedImpact와 Coverage
`RelatedImpact(kind, name, location, impactType, via: List<EvidenceStep>)`
- `kind`: `SCREEN`, `API`, `SCRIPT`, `BATCH`, `OTHER`
- `impactType`: `DIRECT`(대상 파일이 바로 쓰임) / `INDIRECT`

계산 방법(결정적):
1. 필수와 판정 없음 대상에서 `MetaImpactAnalyzer.analyze`(깊이 3)로 역방향 추적한다. 선택(경로 통과) 대상은 제외한다.
2. 도달한 컨트롤러의 `apiEndpoints`를 `API`로 넣는다.
3. 그 엔드포인트의 `returnedViewNames`와 `VIEW` 리소스(`linkedTo`, `dynamicBindings`)를 `SCREEN`으로 넣는다.
4. `SCRIPT` 리소스 중 해당 URL을 호출하는 것을 넣는다.
5. 이름이 `Batch|Runner|Job`인 클래스에 도달하면 `BATCH`로 넣되, 이름 휴리스틱임을 `via`에 표시한다.
6. 대상 파일 자신은 제외하고, 개수 상한(예: 30)을 두고 깊이 순으로 자른다.

`Coverage(outOfScope: List<String>, notes: List<String>)`
- v1 기본값: `["대외 전문", "공통 코드", "DB 객체(프로시저·뷰)"]`, 배치는 "이름 기반 부분 지원"
- 분석서의 연관 영향 표에 "분석 범위 밖" 행으로 그대로 나간다.

### 3.7 GradeSuggestion [자동]
`GradeSuggestion(grade: HIGH|MEDIUM|LOW, hits: List<String>)`
- 상: 분석 범위 안의 배치 영향, 또는 신규 테이블·컬럼(DDL)이 필요한 것으로 판정된 경우
- 중: SQL(매퍼) 변경, 또는 화면·API 2개 이상
- 하: 그 밖
- 엑셀 양식의 수식과 같은 규칙이다. `hits`에 어떤 규칙이 걸렸는지 남긴다.
- DDL 필요 여부는 v1에서 `ClaimedFieldCheck`의 "새로 저장" 판정이 있을 때만 참으로 본다.

## 4. 어디서 만드는가

- **`agent/ImpactReportBuilder`(새 object, LLM 호출 없음).** `PathRoles`, `ClaimedFieldCheck`처럼 analyze 기능 영역의 결정적 도우미와 같은 위치다. `service/`를 고치지 않아 소유 경계 안에 머문다. `MetaImpactAnalyzer`는 호출만 한다.
- **입력:** 파이프라인 안에서 이미 있는 값들
  - `discoveryResult`(relevantFiles, metadata, suggestedNewFiles)
  - `validatedTargetFiles`, `verificationOutput`
  - `pathRoles`, `claimFindings`
  - `removedCandidates`, `clarifyIntent`
  - `projectGraph`, `projectRoot`
- **연결 지점:** `RequirementAnalysisPipeline.analyze`에서 `pathRoles` 계산 직후(`:502` 근처). 만든 보고서를 `RequirementAnalysisResult.impactReport: ImpactReport? = null`(새 선택 필드)에 담는다.
- **실패 처리:** 빌더 예외는 경고 로그만 남기고 `impactReport = null`로 진행한다. 기존 `PathRoles`, `ReasonGuard`와 같은 방식이다. 보고서가 실패해도 분석 결과는 그대로 나간다.
- **대체 경로:** `incomplete` 결과(대체 경로로 끝남)에는 보고서를 만들지 않는다.
- **직렬화:** Gson은 Kotlin 기본값을 적용하지 않는다(`EvalScenarios.kt` 주석과 같은 이유). 저장하고 다시 읽을 필드는 널 허용으로 두고 접근자로 기본값을 준다.

## 5. 화면과 다른 사용처 (v1 이후)

| 사용처 | v1 | 이후 |
|---|---|---|
| 결과 화면 | 변경 없음 | 표를 보고서에서 그리기, 연관 영향과 분석 범위 밖 표시 |
| `/implement` | 변경 없음 | `lastResult.impactReport`의 근거와 데이터 영향을 구현 프롬프트에 사용 |
| 평가 | 보고서 JSON을 실행별로 덤프 | 등급·연관 영향 정답 추가 |
| 산출물 | 없음 | SrRecord의 `impact`로 그대로 사용 |

## 6. 테스트

**불변식(가장 중요)**
- `report.targets.map { it.path } == result.targetFiles.map { it.path }`(순서 포함)
- 보고서를 켜도 끄도 `targetFiles`, `removedCandidates`, 화면 문자열이 같다. `ResultGoldenB85Test` 같은 기존 골든 테스트가 그대로 통과해야 한다.

**단위(LLM 없음, stub 파이프라인 또는 빌더 직접 호출)**
- 필수/선택/판정 없음이 `PathRoles` 결과와 같다.
- `llmReason`에 `"Score:"`/`"Via:"`가 섞이지 않는다.
- 근거 사슬이 시드까지 이어지고, 순환이 있어도 끝난다.
- 매퍼 `table_name`의 `ROWNUM` 등이 빠진다. 그래프만 있으면 `precision = MAPPER_LEVEL`이고 컬럼과 CRUD가 비어 있다.
- 연관 영향: 컨트롤러 엔드포인트와 화면이 나오고, 대상 파일 자신과 선택(경로 통과) 대상에서 출발한 것은 빠진다. 상한이 지켜진다.
- 등급 규칙 세 가지가 각각 걸린다.
- 빌더 예외 시 `impactReport == null`이고 결과는 정상이다.

**그래프 기반(라이브 LLM 없음)**
- survey_admin(소스 있음)과 ISM(그래프만) 그래프로 고정된 대상 목록을 넣어 보고서를 만들고, 스냅숏과 비교한다.

## 7. 작업 단위 (커밋 단위)

| 순서 | 내용 | 확인 |
|---|---|---|
| 1 | 스키마와 빌더 뼈대, `targets`(역할, 사유 분리, 근거 사슬, 그래프 이름·계층·위험), 결과에 필드 추가 | 불변식, 기존 골든 테스트. **구현됨(2026-11-18)**: `agent/ImpactReport.kt`, `ImpactReportBuilderTest` 10건 통과. 되살리기(`restore`)도 보고서에 같은 순서로 붙인다 |
| 2 | `requirement.items` 통합, `newFiles`, `removed`, `meta` | 단위 테스트 |
| 3 | `data`(그래프 매퍼 메타데이터, 소스가 있으면 SQL 단위) | ISM/survey_admin 스냅숏 |
| 4 | `related`와 `coverage` | 스냅숏, 상한 |
| 5 | `grade` | 규칙 단위 테스트 |
| 6 | `LiveEvalTest`에서 보고서 JSON 덤프 | 보고서 파일 생성 확인 |

## 8. 열린 문제

- **SQL ID별 테이블:** 그래프의 매퍼 메타데이터는 매퍼 단위라서, 그래프만 있는 프로젝트에서는 "이 SQL이 이 테이블을 쓴다"를 알 수 없다. 그래프 빌더에서 SQL ID별로 저장하도록 바꿀지는 `service/metagraph` 담당과 협의가 필요하다.
- **화면 연결 신뢰도:** JSP 연결은 `returnedViewNames`와 `dynamicBindings`(신뢰도 값 있음)에 의존한다. 신뢰도가 낮은 연결을 보고서에 넣을지, 기준값을 어떻게 둘지 정해야 한다.
- **연관 영향 상한과 순서:** 공통 서비스에서 출발하면 역추적이 폭발할 수 있다. 상한 30과 깊이 3은 잠정값이고, 평가 사례로 조정한다.
- **배치·전문·공통 코드:** 그래프 빌더 확장 없이는 v1에서 "범위 밖"으로만 표시된다. 금융 SM에서 이 공백은 크다. 그래프 쪽 로드맵에 넣을지 결정이 필요하다.
- **`MetaImpactAnalyzer` 재사용:** `/impact`와 같은 코드를 쓰게 되므로, 동작을 바꿀 때 두 기능에 함께 영향이 간다.
