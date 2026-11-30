# UT 单元测试（不依赖服务运行）

本目录存放不依赖 dev server 运行的单元级测试用例与校验脚本。

## 用例

### `verify-test-cases.mjs` — 测试用例数据有效性静态校验（L0）

对 `data/credit-approval/CR2601290001.json` ~ `CR2601290010.json` 共 10 组信贷审批测试用例做 schema + 语义自洽校验，共 134 项断言：

1. 编号 `/^CR\d{10}$/` 且与文件名一致
2. 顶层 `applicationSummary` / `ruleJudgment{summary,auditPoints,exceptionRules}` / `materialReview` 齐全
3. `summary.totalRules === passedRules + exceptionRules`
4. `exceptionRules.length === summary.exceptionRules`
5. 每条异常 `severity ∈ {严重,警告,提示}`，`audit_point ∈ 4 标准审核点`
6. `materialReview` 计数自洽（passedMaterials = 各类目 passedCount 之和）
7. `applicationTerm` 正整数、`applicationAmount` 正数

**运行**（在 dryrun 根目录 `smart-credit-audit-demo/` 下）：
```bash
node testcase/ut/verify-test-cases.mjs
```
**预期**：`通过: 134 失败: 0` → 退出码 0。

### `probe-mock-sse.ts` — mock SSE 引擎探针（L2，不依赖网络）

直接调用 `lib/api/workflow/mock-workflow-data.ts` 的 `mockSSEStream()`，验证 mock 模式（`NEXT_PUBLIC_USE_MOCK_WORKFLOW=true`）下 4 路 AI 审核的 SSE 引擎可产出事件，不依赖云平台网络。

**运行**（需 tsx）：
```bash
node_modules/.bin/tsx testcase/ut/probe-mock-sse.ts
```
**预期**：`启用的审核点数: 4` + `mockSSEStream 产出 N 个事件` + `MOCK_SSE_OK`。

## 10 组测试用例矩阵

详见 dryrun 根目录 `TEST_CASES.md`：覆盖决策三态（通过/拒绝/风险覆盖）、4 路 AI 审核维度、个人+企业信贷、材料审核、边界值。
