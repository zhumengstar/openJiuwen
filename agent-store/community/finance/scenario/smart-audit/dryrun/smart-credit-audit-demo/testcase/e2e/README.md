# E2E 端到端测试（需服务已启动）

本目录存放依赖 dev server 运行的端到端连通性测试用例。

## 用例

### `verify-api-connectivity.mjs` — API 连通性验证（L1）

对运行中的 dev server（`http://localhost:3000`，mock 模式）打 4 类路由，共 17 项断言：

| 分组 | 用例 | 预期 |
|---|---|---|
| 数据路由 | `GET /api/credit-approval/CR2601290001..0010` | 10× 200 + 三段数据齐全 |
| 决策路由 | `POST .../decision` 三态（approved/rejected/adjusted） | 3× 200 + `success:true` |
| 拒绝原因 | `POST .../generate-rejection-reason`（带异常/空异常） | 含「不予批准」/「未发现异常」 |
| 边界 | `CRbad`→400 / `CR9999999999`→404 | 状态码正确 |

**运行**：
```bash
# 1. 启 dev server（mock 模式）
node node_modules/next/dist/bin/next dev -p 3000
# 2. 跑 E2E（另开终端，在 dryrun 根目录 smart-credit-audit-demo/ 下）
node testcase/e2e/verify-api-connectivity.mjs
```
**预期**：`通过: 17 失败: 0` → 退出码 0。

## 环境要求

- `.env.local`：`NEXT_PUBLIC_USE_MOCK_WORKFLOW=true`、`NEXT_PUBLIC_USE_LOCAL_DB=true`
- 端口 3000 未占用
- 完整验证报告见 dryrun 根目录 `VERIFICATION_REPORT.md`（L0 数据有效性 134 PASS / L1 API 连通 17/17 / L2 mock 引擎 / L3 页面 10×200）。
