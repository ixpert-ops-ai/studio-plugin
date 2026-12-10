#!/bin/bash
# m84 기준 실행: 서버 의존 14개 클래스를 뺀 전체 시험 → 실패 메시지 수집·비교 → 하네스 7블록 비교.
# 사용(저장소 어디서든): bash scripts/baseline/run_m84.sh <tag>
#   결과: build/baseline/<tag>/ (run.log, msgs.json, harness.xml, test-results XML 사본)
#   기준: scripts/baseline/msgs_strat0.json(실패 메시지), docs/baselines/harness_b83_seed_exception_cache.xml(하네스)
#   NODE 환경변수로 node 실행 파일을 지정할 수 있다(기본: PATH의 node).
#   웹뷰 빌드는 건너뛴다(커밋된 src/main/resources/webview/index.html 사용).
set -u
TAG="${1:?사용: run_m84.sh <tag>}"
NODE="${NODE:-node}"
REPO="$(git rev-parse --show-toplevel)" || exit 9
cd "$REPO" || exit 9
B="scripts/baseline"
OUT="build/baseline/$TAG"
mkdir -p "$OUT"
echo "HEAD: $(git log --oneline -1)"; git status --porcelain
echo "##### start $(date +%H:%M:%S)"
./gradlew.bat test --rerun -I "$B/exclude_live_server_classes.init.gradle" \
  -x installWebviewDependencies -x buildWebview -x copyWebviewToResources > "$OUT/run.log" 2>&1
echo "gradle exit=$? (실패 시험이 있으면 1이 정상)"
grep -E "^e: |tests completed|BUILD" "$OUT/run.log" | head -5
"$NODE" "$B/collect_msgs.js" "$OUT/msgs.json"
mkdir -p "$OUT/xml" && cp build/test-results/test/*.xml "$OUT/xml/"
cp build/test-results/test/TEST-net.ib.ixpert.ops.wuwagent.agent.clarify.Stage0EngineRoutedBaselineHarnessTest.xml "$OUT/harness.xml"
"$NODE" -e '
const fs=require("fs");const d="build/test-results/test/";let t=0,f=0,s=0,n=0;
for(const x of fs.readdirSync(d).filter(x=>x.includes(".agent.clarify.")&&x.endsWith(".xml"))){const h=fs.readFileSync(d+x,"utf8").match(/<testsuite [^>]*>/)[0];n++;t+=+h.match(/tests="(\d+)"/)[1];f+=(+h.match(/failures="(\d+)"/)[1])+(+h.match(/errors="(\d+)"/)[1]);s+=+h.match(/skipped="(\d+)"/)[1]}
console.log("clarify 패키지: suites="+n+" tests="+t+" failures="+f+" skipped="+s)'
echo "##### 실패 메시지 diff (기준 $B/msgs_strat0.json 대 $TAG)"
"$NODE" "$B/diff_msgs.js" "$B/msgs_strat0.json" "$OUT/msgs.json"; echo "diff exit=$?"
echo "##### 하네스 7블록 (기준 b83 대 $TAG)"
"$NODE" scripts/compare-harness-blocks.js docs/baselines/harness_b83_seed_exception_cache.xml "$OUT/harness.xml" | cut -c1-170
echo "compare exit=${PIPESTATUS[0]}"
echo "##### END $(date +%H:%M:%S)"
