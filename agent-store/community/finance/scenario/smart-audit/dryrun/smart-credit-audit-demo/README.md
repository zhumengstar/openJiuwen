# 智能信贷审核可运行样板

> 本文件是 **DryRun（可运行样板）** 资产的 README。
> 当 `scenario/<scenario-name>/dryrun/<sub-project>/` 有实质内容（非仅 `.gitkeep`）时提供本文件。

| 中文名称 | 智能信贷审核可运行样板 |
| ---- | -------------------- |
| 英文名称 | smart-credit-audit-demo |

Next.js 全栈演示「材料录入 → 材料审核 → 信贷审批 → 规则配置」全流程，接入云平台 ModelArts 多模态大模型做 AI 流式审核，支持完全离线 mock 与真实 AI 两种模式。

## 基本功能

- 材料录入：客户经理新建贷款申请、补件上传
- 材料审核：三列工作台（材料导航 / 文档预览 SVG 红框高亮 / OCR 解析 + 校验结论双 Tab），点 OCR 单元格联动高亮扫描件，校验失败可触发 bad→good case 切换与驳回重拍
- 信贷审批：IAM Token 预载 → 4 路并行 AI 流式审核（借款人主体资格 / 收入交叉验证 / 资产负债核实 / 偿债能力）→ 规则判定 → 三态决策（直接通过 / 风险覆盖强制填理由 / 拒绝 AI 生成原因）
- 规则配置：上传政策文件 → AI 流式解析审核要点与规则 → 业务专家编辑 / 启用
- 角色串联：客户经理（MJU）→ 录审专员（RFV）→ 审批专家（YHN）→ 业务专家（员工甲），顶栏可手动切换

## 业务场景

| 维度 | 说明 |
|------|------|
| 演示对象 | 销售 Demo / 内部联调 / 验收 |
| 对应场景 | [`../`](../) `smart-audit` |
| 依赖 Agent | 本目录内嵌（Next.js API 路由编排，无独立 `../agent/`） |

## 架构概览

```
浏览器(Next.js App Router / React 19)  →  Next.js API Routes(/api/workflow)
                                        →  云平台 ModelArts Workflow(SSE 流式) + IAM Token
                                        →  Supabase / 本地 db.json(双模式数据)
                                        →  workshop/skills/smart-audit(智能信贷审核 Skill)
```

## 快速开始

```bash
# 1. 配置：复制环境变量模板，按需填值（完全离线演示可保持模板默认值）
cp .env.example .env.local

# 2. 安装依赖（Node ≥ 20 / npm ≥ 10）
npm install

# 3. 启动开发服务器（端口 3000）
npm run dev

# 4. 验收：浏览器打开 http://localhost:3000
#    典型路径：首页 → 客户经理工作台 → 新建申请 → /material-review/CR0000000002 → /credit-approval/CR0000000001
```

### 运行模式（由 `.env.local` 两个开关决定）

| 模式 | `USE_LOCAL_DB` | `USE_MOCK_WORKFLOW` | 说明 |
|------|-----------------|----------------------|------|
| A 完全离线演示（推荐） | `true` | `true` | 数据走本地 JSON / `db.json`，4 路 AI 审核走 mock SSE，无需任何网络与云凭据 |
| B 真实 AI 审核 | `true` | `false` | AI 审核走真实云平台 ModelArts（需 IAM Token + ModelArts + OBS 网络可达） |
| C Supabase 生产 | `false` | `false` | 业务数据走 Supabase（需先建 12 张表，见 `SUPABASE_SETUP_GUIDE.md`） |

模式 B 网络要求：需能访问云端 IAM 公网域名、`MODELARTS_BASE_URL` 与凭证文档 OBS 桶；不可达时 AI 卡片显示 error，其余页面不受影响。

## 目录说明

| 路径 | 说明 |
|------|------|
| `app/` | Next.js App Router 页面与 API 路由（含 `credit-approval/`⭐AI 流式审核、`material-review/`、`rule-configuration/`、`api/workflow/`stream+token 代理） |
| `components/` | React 组件（credit-approval / material-review / homepage / dashboard / layout / ui 等） |
| `lib/api/` | 数据访问与 ModelArts 集成（`workflow/workflow-client` / `sse-parser` / `xml-parser` / `mock-workflow-data`） |
| `lib/hooks/` | 4 个流式审核 Hook + Token 预加载 + 规则生成 |
| `lib/stores/` | Zustand 状态（auth / notification / streaming-audit-* 等） |
| `stores/` | 顶层 Zustand（use-highlight-store / use-material-case-store） |
| `data/` | 本地演示数据（审批数据 / 银行流水好坏案例 / OCR 表格数据） |
| `public/materials/bank-flow/` | 凭证图片放置目录（**需使用者自行放置 6 张 JPG**，仓库不携带） |
| `types/` | TypeScript 类型定义（含 Supabase 数据库类型） |

## 配置与安全

- 敏感配置仅放 `.env.local`（参考已入库的 `.env.example`，`cp .env.example .env.local` 后填值）；`.env.local` 已被 `.gitignore` 忽略，禁止提交密钥
- 云端 IAM 凭据（`HW_IAM_*`）、Supabase 凭据、ModelArts / OBS 内部端点一律由 `process.env` 注入，源码默认值为 `<...>` 占位符，不硬编码口令与内部地址
- 演示 PII（身份证 / 银行卡 / 手机号 / 姓名）均为构造的无效占位值，统一掩码（身份证 `000000********0000`、银行账号 `00000000****0000000`、手机号 `138****0000`），按 JR/T 0171-2020 处理
- ⚠️ 仓库不携带任何银行流水 / 凭证图片；`public/materials/bank-flow/` 下需自行放置 6 张演示 JPG（好案例 3 张清晰 + 坏案例 3 张反光，文件名须与代码引用完全一致，详见该目录 README）
- 经 `harness-gate-scan` / `finance-code-check` 扫描：身份证 / 银行卡 / 手机号三类正则 PII 命中数为 0；遗留可选项（生产化时处理）：API 路由缺 CSRF 防护与审计日志

### 常用脚本

```bash
npm run dev               # 开发服务器
npm run build             # 生产构建
npm run test              # Vitest 单测
npm run test:coverage     # 单测 + 覆盖率
npm run test:e2e          # Playwright E2E
npm run extract-bank-flow # 从原始材料提取银行流水数据到 data/
```

## 相关资产

| 类型 | 路径 |
|------|------|
| 场景 | [`../../README.md`](../../README.md) |
| DryRun 目录 | [`../README.md`](../README.md) |
| Agent | 本目录内嵌（无独立 `../../agent/`） |
| workshop Skill | [`../../../../workshop/skills/smart-audit/`](../../../../workshop/skills/smart-audit/)（智能信贷审核 `audit-credit-smart-credit-*`） |
