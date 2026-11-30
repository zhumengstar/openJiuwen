# 安全扫描报告（SECURITY_SCAN_REPORT）

- 项目：smart-credit-audit-demo（Next.js 信贷审核演示）
- 日期：2026-09-14
- 目的：提交 openJiuwen agent-store 开源仓前的敏感信息检查与脱敏确认

## 扫描范围

- 源码：`app/`、`components/`、`lib/`、`hooks/`、`stores/`、`types/`、`e2e/`、`tests/`、`__tests__/`、`scripts/`
- 数据资产：`data/`（OCR 流水数据）、`lib/data/db.json`、`public/data/bank-flow/source.html`、`supabase/`（schema + seed）
- 配置：`.env.example`、`.env.local`、`next.config.ts`、`package.json`、`playwright.config.ts`、`vitest.config.ts`
- 文档：`README.md` 及各级 `*.md`
- 排除：`node_modules/`、`.next/`、`.git/`、`package-lock.json`

## 扫描类别与结果

| 类别 | 模式 | 结果 |
|------|------|------|
| 员工工号（已全部脱敏） | `s00xxxxxx`、`0051xxxx`、`00xxxxxx` | 未发现（仅存在于已删除的临时日志） |
| API 密钥 | `sk-`、`AKIA`、`eyJ`（JWT）、`Bearer` | 未发现 |
| 密码/密钥字段 | `password`、`secret`、`api_key` | 仅代码变量名与环境变量占位符，无硬编码值 |
| 个人邮箱（演示虚构） | 邮箱正则 | 仅 `*@example.com` 虚构演示邮箱，无任何真实客户邮箱 |
| 内网 IP（已全部脱敏） | `10.x`、`172.16-31.x`、`192.168.x` | 未发现 |
| 内网域名（已全部脱敏） | 公司域名、真实云端点 | 未发现；云端点统一为 `*.example-cloud.com` 虚构域 + `process.env` 注入 |
| 真实银行名（演示虚构） | 示例银行A/示例银行B 等 | 未发现真实银行；流水中银行均为构造的虚构名「示例银行A」「示例支付B」，不含任何真实金融机构 |
| 真实公司名 | `*有限公司` | 均为虚构演示名（示例科技、示例科技服务、示例贸易等）；2026-09-15 复检：已将「中建科创科技→示例科创科技」「星链付→示例支付」「百度云代银行→示例银行」等撞真实企业字号/品牌的演示名全部替换 |
| 身份证号 | 18 位身份证正则 | 未发现真实号码；`db.json` 中为打码值 `000000********0000` |
| 手机号 | `1[3-9]\d{9}` | 未发现 |
| 银行卡号 | 16-19 位卡号 | 未发现真实卡号；均为打码值 `00000000****0000000` 或构造演示序列 |

## 关键确认

1. `.env.example` 与 `.env.local` 内容一致，全部为 `__YOUR_*__` 占位符，无任何真实凭据；`.gitignore` 已含 `.env*` 规则（保留 `!.env.example`）。
2. `lib/api/workflow/mock-workflow-data.ts`、`loan-rule-workflow-config.ts`、`token-manager.ts` 中 IAM / ModelArts 端点与凭据全部走 `process.env`，默认值仅 `__YOUR_MODELARTS_HOST__` / `__YOUR_PROJECT_ID__` 等占位符。
3. `supabase/seed.sql`、`seed-fixed.sql`、`lib/data/db.json` 中姓名、邮箱、证件号、账号均为虚构或打码演示值。
4. `public/data/bank-flow/source.html` 银行流水模板已脱敏（银行名虚构、账号打码、交易对手为虚构公司）。
5. 临时产物（`*_*.json`/`_*.txt`/`_*.js`、`.codex-*`、运行日志、测试失败清单、`.guideline.docx` 等）已清理，不入库。

## 结论

敏感项检出：**0**。代码库符合开源提交要求，可提交 openJiuwen agent-store。

## 建议

1. 提交前执行一次 `git status` 复核，确认 `node_modules/`、`.next/`、`.env.local` 未被跟踪。
2. 保留 `.gitignore` 中 `.env*`、日志与临时产物规则，防止后续开发回退。
3. 后续新增演示数据沿用「虚构名 + 打码证件号/账号」规范；真实云平台配置仅通过 `.env.local` 注入。
4. 建议仓库侧配置 `gitleaks` / `trufflehog` 预提交钩子，形成长期防护。