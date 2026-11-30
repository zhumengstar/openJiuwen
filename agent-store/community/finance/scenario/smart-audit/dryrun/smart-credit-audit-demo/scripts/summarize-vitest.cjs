const fs = require('fs');
const p = process.argv[2] || '/tmp/vitest-now.json';
const r = JSON.parse(fs.readFileSync(p, 'utf-8'));
console.log('Test Files: total', r.numTotalTestFiles, 'passed', r.numPassedTestFiles, 'failed', r.numFailedTestFiles);
console.log('Tests: total', r.numTotalTests, 'passed', r.numPassedTests, 'failed', r.numFailedTests);
const byFile = {};
for (const f of (r.testResults || [])) {
  const name = f.name.split(/[\/\\]/).pop();
  byFile[name] = {
    passed: f.assertionResults.filter(t => t.status === 'passed').length,
    failed: f.assertionResults.filter(t => t.status === 'failed').length,
  };
}
const entries = Object.entries(byFile).filter(x => x[1].failed > 0).sort((a, b) => b[1].failed - a[1].failed);
for (const [name, c] of entries) {
  console.log(name, 'failed', c.failed, 'passed', c.passed);
}
