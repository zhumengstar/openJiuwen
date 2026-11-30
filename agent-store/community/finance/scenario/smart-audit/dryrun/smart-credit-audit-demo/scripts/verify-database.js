/**
 * 快速验证脚本（JavaScript 版本）
 * 验证数据库 Schema、种子数据和类型定义文件是否正确创建
 */

const fs = require('fs');
const path = require('path');

const GREEN = '\x1b[32m';
const RED = '\x1b[31m';
const RESET = '\x1b[0m';

function check(condition, message) {
  if (condition) {
    console.log(`${GREEN}✓${RESET} ${message}`);
    return true;
  } else {
    console.log(`${RED}✗${RESET} ${message}`);
    return false;
  }
}

console.log('\n=== 数据库文件验证 ===\n');

let allPassed = true;

// 1. 检查文件存在
console.log('1. 检查文件存在：');
allPassed = check(fs.existsSync(path.join(__dirname, '..', 'supabase', 'schema.sql')), 'schema.sql 存在') && allPassed;
allPassed = check(fs.existsSync(path.join(__dirname, '..', 'supabase', 'seed.sql')), 'seed.sql 存在') && allPassed;
allPassed = check(fs.existsSync(path.join(__dirname, '..', 'types', 'database.ts')), 'database.ts 存在') && allPassed;

// 2. 检查 Schema 内容
console.log('\n2. 检查 Schema 定义：');
const schema = fs.readFileSync(path.join(__dirname, '..', 'supabase', 'schema.sql'), 'utf-8');
const tables = ['roles', 'users', 'stages', 'statuses', 'applications', 'material_types', 'materials', 'material_files', 'ocr_results', 'validation_results', 'operation_logs', 'rejection_reasons', 'notifications'];
tables.forEach(table => {
  allPassed = check(schema.includes(`CREATE TABLE ${table}`), `表 ${table} 已定义`) && allPassed;
});

// 3. 检查种子数据
console.log('\n3. 检查种子数据：');
const seed = fs.readFileSync(path.join(__dirname, '..', 'supabase', 'seed.sql'), 'utf-8');
allPassed = check(seed.includes('客户甲'), '包含主演示数据（客户甲）') && allPassed;
allPassed = check(seed.includes('CR0000000002'), '包含申请编号 CR0000000002') && allPassed;
allPassed = check(seed.includes('MJU'), '包含用户 MJU') && allPassed;
allPassed = check(seed.includes('RFV'), '包含用户 RFV') && allPassed;
allPassed = check(seed.includes('银行流水_第1页.jpg'), '包含银行流水文件') && allPassed;
allPassed = check(seed.includes('示例银行A'), '包含 OCR 解析数据') && allPassed;
allPassed = check(seed.includes('图片清晰度校验'), '包含校验结果') && allPassed;

// 4. 检查类型定义
console.log('\n4. 检查 TypeScript 类型：');
const types = fs.readFileSync(path.join(__dirname, '..', 'types', 'database.ts'), 'utf-8');
allPassed = check(types.includes('export interface Database'), '导出 Database 接口') && allPassed;
allPassed = check(types.includes('export type Application'), '导出 Application 类型') && allPassed;
allPassed = check(types.includes('export type Material'), '导出 Material 类型') && allPassed;
allPassed = check(types.includes('ApplicationWithRelations'), '定义关联查询类型') && allPassed;

// 5. 统计
console.log('\n=== 统计信息 ===\n');
const tableCount = (schema.match(/CREATE TABLE/g) || []).length;
const indexCount = (schema.match(/CREATE INDEX/g) || []).length;
const insertCount = (seed.match(/INSERT INTO/g) || []).length;
const applicationRecords = (seed.match(/CR\d{10}/g) || []).length;
console.log(`Schema: ${tableCount} 张表, ${indexCount} 个索引`);
console.log(`Seed: ${insertCount} 条 INSERT 语句`);
console.log(`Seed: ${applicationRecords} 条申请记录`);
console.log(`Types: ${types.split('\n').length} 行代码`);

// 最终结果
console.log('\n=== 验证结果 ===\n');
if (allPassed) {
  console.log(`${GREEN}所有检查通过！数据库文件创建成功。${RESET}\n`);
  process.exit(0);
} else {
  console.log(`${RED}部分检查失败，请检查上述错误。${RESET}\n`);
  process.exit(1);
}
