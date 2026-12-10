// 사용: node scripts/baseline/collect_msgs.js <결과 JSON 경로>
// build/test-results/test/*.xml(저장소 루트에서 실행)에서 실패 testcase의 유형·메시지(400자)·시험 소스 위치를 모아 JSON으로 저장한다.
// 키는 "<클래스>#<메서드>". 형식은 scripts/baseline/msgs_strat0.json과 같다.
const fs = require("fs");
const path = require("path");
const outFile = process.argv[2];
if (!outFile) { console.error("사용: node collect_msgs.js <결과 JSON 경로>"); process.exit(2); }
const d = "build/test-results/test/";
const out = {};
let total = 0, skipped = 0;
for (const f of fs.readdirSync(d).filter(f => f.endsWith(".xml")).sort()) {
  const x = fs.readFileSync(d + f, "utf8");
  for (const m of x.matchAll(/<testcase name="([^"]*)" classname="([^"]*)"[^>]*?(\/>|>([\s\S]*?)<\/testcase>)/g)) {
    total++;
    const body = m[4] || "";
    if (/<skipped/.test(body)) skipped++;
    const fm = body.match(/<(failure|error)(?: message="([^"]*)")?(?: type="([^"]*)")?/);
    if (fm) {
      const stack = (body.match(/<(?:failure|error)[^>]*>([\s\S]*?)<\/(?:failure|error)>/) || [])[1] || "";
      const at = (stack.split("\n").find(l => /^\s*at net\.ib\.ixpert.*Test/.test(l)) || "").trim();
      out[m[2] + "#" + m[1]] = { type: fm[3] || "", message: (fm[2] || "").replace(/&#10;/g, "\n").slice(0, 400), at };
    }
  }
}
fs.mkdirSync(path.dirname(outFile), { recursive: true });
fs.writeFileSync(outFile, JSON.stringify({ total, skipped, failed: Object.keys(out).length, failures: out }, null, 1));
console.log(`testcases=${total} failed=${Object.keys(out).length} skipped=${skipped} -> ${outFile}`);
