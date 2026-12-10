// 사용: node scripts/baseline/diff_msgs.js <기준 JSON> <비교 JSON>
// 실패 집합과 (유형, 메시지, 위치) 차이를 출력한다. 차이가 있으면 exit 1, 없으면 exit 0.
const fs = require("fs");
const [baseFile, newFile] = process.argv.slice(2);
if (!baseFile || !newFile) { console.error("사용: node diff_msgs.js <기준 JSON> <비교 JSON>"); process.exit(2); }
const a = JSON.parse(fs.readFileSync(baseFile, "utf8"));
const b = JSON.parse(fs.readFileSync(newFile, "utf8"));
let diff = 0;
for (const k of Object.keys(a.failures)) {
  if (!(k in b.failures)) { console.log("기준에만: " + k); diff++; continue; }
  const x = a.failures[k], y = b.failures[k];
  if (x.type !== y.type || x.message !== y.message || x.at !== y.at) { console.log("메시지 다름: " + k); diff++; }
}
for (const k of Object.keys(b.failures)) if (!(k in a.failures)) { console.log("비교에만: " + k); diff++; }
console.log("기준 failed=" + a.failed + " 비교 failed=" + b.failed + " 차이=" + diff);
process.exit(diff ? 1 : 0);
