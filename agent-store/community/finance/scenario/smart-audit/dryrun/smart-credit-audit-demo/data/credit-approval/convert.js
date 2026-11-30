const fs = require('fs');
const raw = fs.readFileSync('CR0000000001.json', 'utf-8');

// The real fix: Replace all instances of :"word" and "word" patterns within
// string values with proper Chinese quotes or escaped quotes

// Use Chinese quotes instead of ASCII quotes within content
let fixed = raw;

// Pattern: after a Chinese character, replace "text" with 「text」
// This avoids escaping hell
fixed = fixed.replace(/([：姓名号码方申请人证件女出生月薪年薪付款备注工资绩效统计期间代发奖金面积坐落权利建筑规划用途状态产权序结余额敞口单位元统中无序入账测算源发主体实缴税反推所额度贷款申请金借款])"([^"]+)"/g, '$1「$2」');

try {
  const parsed = JSON.parse(fixed);
  console.log('✓ Valid JSON!');
  fs.writeFileSync('CR0000000001.json.backup_final', raw);
  fs.writeFileSync('CR0000000001.json', fixed);
  console.log('✓ Saved with Chinese quotes');
  return;
} catch (e) {
  console.error('Chinese quotes didn\'t work:', e.message.substring(0, 100));
}

// If Chinese quotes don't work, try escaping
fixed = raw;
fixed = fixed.replace(/([：姓名号码方申请人证件女出生月薪年薪付款备注工资绩效统计期间代发奖金面积坐落权���建筑规划用途状态产权序结余额敞口单位元统中无序入账测算源发主体实缴税反推所额度贷款申请金借款])"([^"]+)"/g, function(match, prefix, content) {
  // Double backslash for JSON string
  return prefix + '\\"' + content + '\\"';
});

try {
  JSON.parse(fixed);
  console.log('✓ Valid JSON with escaping!');
  fs.writeFileSync('CR0000000001.json', fixed);
  console.log('✓ Saved');
} catch (e) {
  console.error('✗ Escaping failed too:', e.message.substring(0, 100));
}
