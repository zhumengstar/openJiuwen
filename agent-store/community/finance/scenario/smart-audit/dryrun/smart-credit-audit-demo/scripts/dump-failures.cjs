const fs = require('fs');
const p = process.argv[2] || '/tmp/vitest-now.json';
const r = JSON.parse(fs.readFileSync(p, 'utf-8'));
for (const f of (r.testResults || [])) {
  const failed = f.assertionResults.filter(t => t.status === 'failed');
  if (failed.length === 0) continue;
  const name = f.name.split(/[\/\\]/).pop();
  console.log('\n===== ' + name + ' (' + failed.length + ' failed) =====');
  for (const t of failed) {
    console.log('\n--- ' + (t.ancestorTitles || []).join(' > ') + ' > ' + t.title);
    const msgs = (t.failureMessages || []).join('\n');
    // print first ~1200 chars
    console.log(msgs.slice(0, 1600));
  }
}