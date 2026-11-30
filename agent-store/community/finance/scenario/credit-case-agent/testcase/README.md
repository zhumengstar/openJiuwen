# 测试说明

本目录存放信贷案件场景的验收入口说明。测试脚本随**源代码仓库**维护，不在此重复存放，避免出现两份不同步的测试资产。

## 验证方式

### 1. 服务可用性冒烟

启动 DryRun（见 [`../dryrun/README.md`](../dryrun/README.md)）后执行：

```bash
# 登录（mock 账号，凭据见本地 .env；返回 200 并写入 HttpOnly Cookie）
curl -s -c cookies.txt -X POST http://127.0.0.1:8710/api/auth/login \
  -H "Content-Type: application/json" \
  -d '{"username":"demo_analyst","password":"<AUTH_PASSWORD>"}'

# 后端健康检查：期望 ok=true、agentReady=true（需带登录 Cookie）
curl -s -b cookies.txt http://127.0.0.1:8710/api/health

# 案件清单
curl -s -b cookies.txt http://127.0.0.1:8710/api/cases

# 单案九段状态
curl -s -b cookies.txt http://127.0.0.1:8710/api/cases/CS-2026-001/state
```

### 2. AG-UI 官方客户端联调

前端目录内置官方客户端冒烟脚本：

```bash
cd ../dryrun/frontend
node scripts/smoke-agui-client.mjs
```

### 3. A2A 协议验证

```bash
# AgentCard
curl -s http://127.0.0.1:8710/.well-known/agent-card.json

# JSON-RPC 调用（需 A2A-Version: 1.0）
curl -s -X POST http://127.0.0.1:8710/a2a \
  -H "Content-Type: application/json" \
  -H "A2A-Version: 1.0" \
  -d '{"jsonrpc":"2.0","id":"1","method":"SendMessage","params":{"message":{"role":"user","parts":[{"kind":"text","text":"查询 CS-2026-001 当前风险"}]}}}'
```

### 4. 业务闭环验证要点

| 验证点 | 期望结果 |
|--------|----------|
| 发起调查对话 | 前端出现工具调用与逐步结论，结束后证据/假设列表新增 |
| 版本报告 | 生成报告后版本号递增，历史报告内容不随后续写入变化 |
| 审批条件豁免 | 豁免后条件状态更新，审计记录新增对应条目 |
| 放款门禁 | 条件未满足时拒绝放款并给出原因 |
| 审计链校验 | 案件链与全局链均返回 valid |
| 场景重置 | 重置后回到种子状态，运行中任务返回 409 |

## 覆盖范围

场景侧只保留可手工复现的验收步骤；大规模回归套件（同秒投影、金额证据绑定、审批门禁等数百项断言）在源代码仓库内以脚本形式维护并逐版本执行。
