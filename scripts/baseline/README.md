# m84 기준 실행

m84는 서버 의존 시험 14개 클래스를 뺀 전체 시험을 돌리고 두 가지를 확인하는 절차다. 하나는 실패 메시지가 기준과 같은지, 다른 하나는 하네스 7블록이 b83 기준과 같은지다. 작업용 임시 폴더(TEMP)에 의존하지 않는다. 모든 입력과 기준은 이 폴더와 `docs/baselines/`에 있고, 결과는 `build/baseline/<tag>/`에 남는다.

## 실행

```
bash scripts/baseline/run_m84.sh <tag>
```

- Git Bash에서 실행한다(저장소 어디서든 가능). node가 PATH에 없으면 `NODE=<node.exe 경로>`를 앞에 붙인다.
- 약 8분 걸린다. 웹뷰 빌드는 건너뛰고 커밋된 `src/main/resources/webview/index.html`을 쓴다.
- 결과: `build/baseline/<tag>/run.log`, `msgs.json`, `harness.xml`, `xml/`(시험 결과 XML 사본)

| 파일 | 역할 |
|---|---|
| `run_m84.sh` | 전체 절차(시험 → 메시지 수집 → 메시지 diff → clarify 집계 → 하네스 7블록 비교) |
| `exclude_live_server_classes.init.gradle` | 제외할 서버 의존 시험 14개 클래스(Gradle init 스크립트, 빌드 파일은 수정하지 않음) |
| `collect_msgs.js` | `build/test-results/test/*.xml`의 실패 유형·메시지(400자)·시험 소스 위치를 JSON으로 저장 |
| `diff_msgs.js` | 두 메시지 JSON의 실패 집합과 (유형, 메시지, 위치)를 비교. 차이가 있으면 exit 1 |
| `msgs_strat0.json` | 실패 메시지 기준(strat0, HEAD `0fdaad1`) |

하네스 기준은 `docs/baselines/harness_b83_seed_exception_cache.xml`이고, 비교 도구는 `scripts/compare-harness-blocks.js`다.

## 기대값 (HEAD `3934a4a` 이후)

| 항목 | 기대값 |
|---|---|
| 전체 / 실패 / 건너뜀 | 879 / 42 / 33 |
| clarify 패키지 | 343 / 1 / 3 (tests / failures / skipped) |
| 실패 메시지 diff (기준 `msgs_strat0.json`) | 차이 0, exit 0 |
| 하네스 7블록 (기준 b83) | 7개 모두 EXACT_MATCH, exit 0 |

- gradle exit 1은 정상이다. 기존 실패 42건이 남아 있기 때문이다.
- 시험을 추가하면 전체 수는 바뀌지만 실패 집합은 바뀌지 않아야 한다. 실패 집합이 바뀌면 그 사실과 원인을 기록하고, 기준을 바꿀 때만 `msgs_strat0.json`을 새 기준으로 교체한다.

## 건수 이력

| 시점 | 전체 | 실패 | 건너뜀 | 비고 |
|---|---|---|---|---|
| `a386899` 무렵 m84 | 866 | 42 | 30 | 메시지 기준 파일은 TEMP 정리로 유실 |
| strat0 (`0fdaad1`) | 876 | 42 | 30 | +10은 `0fdaad1`에서 추가된 `agent.ImpactReportBuilderTest` 10건(`a386899..0fdaad1` 사이 src/test 변경은 이 파일 하나) |
| strat1·2 (`3934a4a` 내용) | 879 | 42 | 33 | +3은 `agent.eval.Llm0RankRunner`(프로퍼티 없으면 모두 건너뜀) |

## 제외 14개 클래스

실 서버(vLLM)를 호출해 시간 초과나 네트워크 실패를 내는 클래스들이다. `PipelineE2ETest`는 HTTP 시간 제한이 없어 전체 실행을 멈출 수 있다(backlog B-17). 목록은 `exclude_live_server_classes.init.gradle`에 있다.
