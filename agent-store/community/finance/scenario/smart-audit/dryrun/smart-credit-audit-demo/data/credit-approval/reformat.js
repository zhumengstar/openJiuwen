const fs = require('fs');

// Read raw content
const raw = fs.readFileSync('CR0000000001.json', 'utf-8');

// Try to manually fix by replacing specific patterns
// The pattern: within strings, "客户甲" should be \"客户甲\"
// But we need to be careful not to break structural quotes

// Strategy: replace " followed by Chinese characters followed by " with escaped version
// But only when it's clearly within content (not at line boundaries)

let fixed = raw;

// Replace patterns like 姓名"客户甲" with 姓名\"客户甲\"
// Use a regex that matches: (Chinese char or colon or other chars)"(Chinese chars)"
fixed = fixed.replace(/([：姓名号码方申请人证件女出生月薪年薪付款备注工资绩效统计期间代发奖金面积坐落权利建筑规划用途状态产人序结余额风险敞口])"([^"]+)"/g, '$1\\"$2\\"');

// Try to parse
try {
  JSON.parse(fixed);
  console.log('✓ Valid JSON!');
  fs.writeFileSync('CR0000000001.json.backup3', raw);
  fs.writeFileSync('CR0000000001.json', fixed);
  console.log('✓ Saved');
} catch (e) {
  console.error('✗ Error:', e.message);
  console.error('Position:', e.message.match(/position (\d+)/)?.[1]);
}
