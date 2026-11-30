# 测试用例有效性 + 软件连通性 验证报告

> 验证日期：2026-07-24 ｜ 验证对象：`data/credit-approval/CR2601290001.json` ~ `CR2601290010.json`（10 组测试用例）
> 验证模式：分层全量 + 仅 mock 模式（不连真实云平台）

## 结论

| 层 | 证明内容 | 结果 |
|---|---|---|
| **L0 数据有效性** | 10 条用例符合 `CreditApprovalData` schema + 语义自洽 | **134 项断言全 PASS** |
| **L1 API 连通性** | 数据/决策/拒绝原因/边界 4 类路由对 10 条用例可达且响应正确 | **17/17 PASS** |
| **L2 AI 工作流(mock)** | mock SSE 引擎产出事件 + token 路由凭据 guard | **PASS**（引擎探针 + 静态确认） |
| **L3 页面连通性** | 10 条用例页面路由可达（SSR 200 + 含申请人/审核点文本） | **10/10 PASS** |
| L3 E2E 基线 | 浏览器级页面+mock AI+决策链路 | **SKIP**（浏览器未安装，用户选择不装） |

**总判定：10 组测试用例有效；软件"数据 → API → 页面 → mock AI 引擎"链路连通。** 真实云平台链路按用户选择未实测。

---

## L0 — 数据有效性（静态，134 项断言）

脚本：`testcase/ut/verify-test-cases.mjs` ｜ 用法：`node testcase/ut/verify-test-cases.mjs`

逐条断言（每条 13+ 项）：
1. 编号 `/^CR\d{10}$/` 且与文件名一致
2. 顶层 `applicationSummary` / `ruleJudgment{summary,auditPoints,exceptionRules}` / `materialReview` 齐全
3. `summary.totalRules === passedRules + exceptionRules`
4. `exceptionRules.length === summary.exceptionRules`
5. 每条异常 `severity ∈ {严重,警告,提示}`，`audit_point ∈ 4 标准审核点`
6. `materialReview.passedMaterials <= totalMaterials`；各 `category.passedCount <= totalCount`；`passedMaterials` = 各类目 `passedCount` 之和
7. `applicationTerm` 正整数、`applicationAmount` 正数

```
========== L0 数据有效性校验 ==========
通过: 134   失败: 0
✓ 10 条用例全部有效
```

> 过程中发现并修复 1 项：TC07 征信异常的 `audit_point` 原写「信用历史类」（材料分类名，非 4 个 AI 审核维度），已改归「资产与负债状况核实」，重新校验通过。这正是用例校验本身的价值——拦下了一处语义不自洽。

## L1 — API 连通性（dev server，17/17）

脚本：`testcase/e2e/verify-api-connectivity.mjs` ｜ 服务：`http://localhost:3000`（mock 模式）

### 数据路由（10 条全绿）
`GET /api/credit-approval/CR2601290001..0010` → 200 + 三段（applicationSummary/ruleJudgment/materialReview）齐全 + 编号回填正确。
```
✓ GET CR2601290001  —  status=200 sections=true numMatch=true
... (CR2601290002~0010 同) ...
✓ GET CR2601290010  —  status=200 sections=true numMatch=true
```

### 决策路由（三态全绿）
`POST /api/credit-approval/[id]/decision` → 200 + `success:true`
```
✓ POST TC01 approved   —  status=200 success=true
✓ POST TC02 rejected   —  status=200 success=true   (带 reason)
✓ POST TC03 adjusted   —  status=200 success=true   (带 overrideReason + adjustedAmount)
```

### 拒绝原因路由（文案命中）
`POST /api/credit-approval/[id]/generate-rejection-reason`
```
✓ POST 带异常(TC02 exceptionRules) → 含「不予批准」   reason含不予批准=true
✓ POST 空异常([])                → 含「未发现异常」   reason含未发现异常=true
```

### 边界（状态码正确）
```
✓ GET /api/credit-approval/CRbad        → 400   (编号格式不符)
✓ GET /api/credit-approval/CR9999999999  → 404   (不存在)
```

## L2 — AI 工作流连通性（mock 模式）

### mock SSE 引擎（探针 PASS）
脚本：`testcase/ut/probe-mock-sse.ts` ｜ 用法：`node_modules/.bin/tsx testcase/ut/probe-mock-sse.ts`
mock 模式（`NEXT_PUBLIC_USE_MOCK_WORKFLOW=true`）下，4 路 AI 审核由前端 `lib/api/workflow/mock-workflow-data.ts` 的 `mockSSEStream` 纯客户端产出，不走网络。探针直接调用引擎：
```
启用的审核点数: 4
mockSSEStream 产出 5 个事件，首个事件字段: event,data,createdTime
MOCK_SSE_OK
```
证明：mock 引擎可正确产出 SSE 事件（`event/data/createdTime` 字段），4 个审核点全部启用。

### token 路由凭据 guard（静态确认 PASS）
[app/api/workflow/token/route.ts:23-28](app/api/workflow/token/route.ts#L23) 存在 guard：
```ts
if (!IAM_CONFIG.password || !IAM_CONFIG.username || !IAM_CONFIG.domain) {
  return NextResponse.json(
    { error: 'IAM credentials not configured (HW_IAM_DOMAIN/USERNAME/PASSWORD env vars missing)' },
    { status: 500 }
  )
}
```
凭据缺失时直接返回 500 + 明确错误，不把空口令发往 IAM。仅 mock 模式不实测真实 IAM（遵用户选择）。

## L3 — 页面级连通性（10/10）

### 10 条用例页面可达（curl 200 + 关键文本）
`GET /credit-approval/CR26012900XX` → 200，HTML 含申请人姓名/审核点标题（SSR 渲染）。
```
CR2601290001 -> 200 34547B   (含「客户丙」「借款人主体资格」)
CR2601290002 -> 200 34171B
CR2601290003 -> 200 34055B
CR2601290004 -> 200 34322B
CR2601290005 -> 200 33788B
CR2601290006 -> 200 33798B
CR2601290007 -> 200 34331B
CR2601290008 -> 200 34365B
CR2601290009 -> 200 33824B
CR2601290010 -> 200 34138B
```

### E2E 基线 — SKIP
`node_modules/@playwright/test` 已装（v1.58.0），但浏览器二进制缺失（`ms-playwright/chromium_headless_shell-1208` 不存在），`browserType.launch` 失败。遵用户"不装新浏览器"选择，E2E 降级为 curl 退证（上方 10×200）。浏览器级"mock AI 卡片流式渲染 + 决策对话框交互"未实测，但其数据来源（API）与 mock 引擎均已分别证明。

---

## 过程中的环境修复（已记录，非测试用例缺陷）

dev server 启动与页面渲染遇到 3 处环境不兼容（node_modules 在 Linux 上安装、Windows 运行缺原生二进制）：

1. **`next` shim 缺 .cmd** → `node_modules/.bin/next` 只有 unix shim，Windows 下 `npm run dev` 找不到。改用 `node node_modules/next/dist/bin/next dev` 直调。
2. **`@next/swc-win32-x64-msvc` 缺失** → Next 16 运行时现下 Windows SWC 二进制（~40MB，81s）到本地缓存后可用。
3. **`lightningcss` 缺 Windows 原生 .node**（Tailwind v4 CSS 引擎，挡所有页面 500）→ 补装 `lightningcss-win32-x64-msvc` 后，将 `lightningcss.win32-x64-msvc.node` 拷到 `node_modules/lightningcss/` 期望路径 + 清 `.next` 缓存，页面恢复 200。

这三项均为部署环境与 node_modules 安装平台不一致所致，与测试用例、软件数据/逻辑链路无关。修复后 L1/L3 全绿。

## 复现命令

```bash
cd "项目根"
# 1. 确保 .env.local: NEXT_PUBLIC_USE_MOCK_WORKFLOW=true, NEXT_PUBLIC_USE_LOCAL_DB=true
# 2. 启 dev server（Windows 下 next shim 缺 .cmd 时直调 node bin）
node node_modules/next/dist/bin/next dev -p 3000

# L0
node testcase/ut/verify-test-cases.mjs

# L1
node testcase/e2e/verify-api-connectivity.mjs

# L2 mock 引擎
node_modules/.bin/tsx testcase/ut/probe-mock-sse.ts

# L3 页面
curl -s -o /dev/null -w "%{http_code}\n" http://localhost:3000/credit-approval/CR2601290001
```

## 产出文件
- `testcase/ut/verify-test-cases.mjs` — L0 校验脚本
- `testcase/e2e/verify-api-connectivity.mjs` — L1 API 连通性脚本
- `testcase/ut/probe-mock-sse.ts` — L2 mock 引擎探针
- `VERIFICATION_REPORT.md` — 本报告
- `.env.local` 临时切 mock（验证用，未入仓）
