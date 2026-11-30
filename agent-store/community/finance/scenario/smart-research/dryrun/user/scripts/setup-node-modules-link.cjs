/**
 * 框架环境准备(npm postinstall 自动执行)。
 *
 * 在 dryrun/node_modules 创建 junction(Windows)/ symlink(其他平台)指向 dryrun/user/node_modules,
 * 让 dryrun/<agent>/ 下的碎片能解析 bare import(react/antd/@ant-design/icons 等)。
 *
 * 碎片在 user/ 的兄弟目录,TS/vite 的 bare import 解析从源文件往上找 node_modules,
 * 找不到 user 的兄弟 node_modules → 必须在 dryrun/ 层挂一个链接兜底。
 * 一个 dryrun/node_modules 链接覆盖所有现在+未来的碎片。
 *
 * 幂等:已存在则跳过。Windows junction 无需管理员权限。
 */
const fs = require('fs');
const path = require('path');

const dryrunDir = path.resolve(__dirname, '..', '..');          // dryrun/
const userNodeModules = path.resolve(__dirname, '..', 'node_modules'); // dryrun/user/node_modules
const linkPath = path.join(dryrunDir, 'node_modules');           // dryrun/node_modules

if (fs.existsSync(linkPath)) {
  console.log('[setup] dryrun/node_modules 已存在,跳过');
  process.exit(0);
}
if (!fs.existsSync(userNodeModules)) {
  console.warn('[setup] dryrun/user/node_modules 不存在,跳过(请先 npm install)');
  process.exit(0);
}
try {
  const type = process.platform === 'win32' ? 'junction' : 'dir';
  fs.symlinkSync(userNodeModules, linkPath, type);
  console.log(`[setup] 已创建 dryrun/node_modules → user/node_modules (${type})`);
} catch (e) {
  console.warn('[setup] 创建链接失败,碎片 bare import 可能无法解析:', e.message);
  console.warn('      可手动执行:见 dryrun/<agent>/README.md');
}
