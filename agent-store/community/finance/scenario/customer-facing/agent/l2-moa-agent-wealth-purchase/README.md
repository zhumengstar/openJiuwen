# l2-moa-agent-wealth-purchase

基于社区 MOA 基座（`agent-solution` v0.1.3 / `com.openjiuwen:moa-agent:0.1.3`）构建的 **L2 理财购买智能体**，用本地 Skill 引擎编排「推荐 → 换一批 → 选品 → 资金筹划 → 购买」全链路，并通过 A2A 调用下游 `versatile-*` 业务智能体、通过沙箱脚本调用 MCP 服务。

- 不修改基座源码与配置：业务差异全部沉淀在本工程的 `application.yml`、`assets/config/*`、`assets/skills/*`
- 模型信息脱敏：密钥、网关地址、模型名只通过环境变量注入
- 既可由 L1 入口智能体 [l1-moa-agent](../l1-moa-agent) 通过 A2A 调用，也可直连调试

---

## 1. 在组网中的位置

```text
调用方（前端 / custom-rest / SSE）
        │
        ▼
┌────────────────────────────────────┐
│ L1  l1-moa-agent  :18092            │
│  意图识别 + 分发（不承载本地 Skill）│
└───────────────┬────────────────────┘
                │ A2A（streaming）
                ▼
┌──────────────────────────────────────────────────────┐
│ L2  l2-moa-agent-wealth-purchase  :18090（联调用 18091）│
│  · 候选绑定：cap.skill.finance.purchase（kind=SKILL） │
│  · Skill 引擎：8 个 operation（A2A / SCRIPT）         │
│  · 沙箱（jiuwenbox）内执行 Python 脚本 / MCP 调用      │
└───────────────┬──────────────────────────────────────┘
                │ A2A
                ▼
   versatile-account / transfer / wealth / creditcard / general
   （本地 Mock：18093–18097）
```

L1 的候选 `intent` 为 `理财组合办理`，与本工程候选 `cap.skill.finance.purchase` 的 `intent` 一致，使委派到 L2 后直接命中，不再二次仲裁。

---

## 2. 能力清单（8 个 operation）

| operation | 类型 | 下游 / 脚本 | 说明 | 确认 |
|---|---|---|---|---|
| `recommend` | A2A | `versatile-wealth`（`action=recommend`） | 首次推荐理财产品 | 否 |
| `refine` | SCRIPT | `interact_finance_rec_skill/scripts/call_mcp.py` | 「换一批」/ 按偏好重推荐，走 MCP | 否 |
| `refine_bind` | A2A（internal） | `versatile-wealth`（`action=refine_bind`） | 核实筛选产品与办理卡，输入取自 `refine` | 否 |
| `select` | SCRIPT | `product_select_skill/scripts/validate_selection.py` | 校验所选产品/金额是否在推荐范围内 | 否 |
| `wealth_balance` | A2A | `versatile-account`（`action=wealth_balance`） | 查询尾号指定卡的可用余额 | 否 |
| `default_balance` | A2A | `versatile-account`（`action=default_balance`） | 查询默认卡余额 | 否 |
| `transfer` | A2A | `versatile-transfer`（`action=transfer`） | 理财卡余额不足时补足资金 | **是** |
| `purchase` | A2A | `versatile-wealth`（`action=purchase`） | 购买所选产品，终态操作 | **是** |

执行驱动来自 [entry/SKILL.md](assets/skills/entry/SKILL.md)：先推荐，再用 `ask_user` 收集选择/金额/筛选条件；换一批走 refine；选品走 select；资金不足时查询余额并按需转账；最后确认购买。购买是否成功以真实业务回执为准（`terminal: true`、`max-calls: 1`）。

---

## 3. 目录结构

```text
l2-moa-agent-wealth-purchase/
├── pom.xml
├── assets/
│   ├── config/
│   │   ├── skill-local.yml              # agent-id、下游 A2A、候选包、Skill 引擎与 8 个 operation
│   │   └── candidate-pack-skill.yaml    # 候选目录（理财走本地 SKILL，其余为 A2A 能力）
│   └── skills/
│       ├── entry/SKILL.md               # 入口编排说明
│       ├── contracts/*.yml              # 各 operation 的入参/出参契约
│       ├── product_recommend_skill/     # 推荐结果归一化脚本
│       ├── interact_finance_rec_skill/  # 换一批（MCP 调用 + 绑定结果归一化）
│       ├── product_select_skill/        # 选品/金额校验脚本
│       └── fund_planning_skill/         # 余额、转账、购买前后资金处理脚本
├── docs/
│   ├── 操作手册.md                       # 端口、验收步骤、SSE 事件、判据
│   └── setup_env_with_trae_prompt.md
├── mock/
│   ├── mock_versatile_server.py         # 18093–18097 下游 A2A Mock（SSE）
│   └── mock_mcp_server.py               # 8322 MCP SSE Mock（换一批产品）
├── shell/
│   ├── start.ps1
│   └── .env.example
├── src/main/java/com/openjiuwen/finance/wealthpurchase/
│   └── L2MoaWealthPurchaseApplication.java
└── src/main/resources/
    └── application.yml
```

---

## 4. 配置说明

配置分层：基座默认值 → `application.yml`（端口/模型/沙箱/编排预算）→ `assets/config/skill-local.yml`（agent-id/远端/候选包/operations）。

### 4.1 `application.yml` 关键项

| 配置项 | 值 | 说明 |
|---|---|---|
| `server.port` | `${MOA_AGENT_PORT:18090}` | 服务端口 |
| `spring.application.name` | `l2-moa-agent-wealth-purchase` | 也用于 workspace 路径 |
| `spring.config.import` | `file:./assets/config/skill-local.yml` | 缺失时启动失败 |
| `openjiuwen.service.llm.*` | 全部环境变量占位 | 密钥不落配置文件 |
| `openjiuwen.service.a2a.streaming` | `true` | 支持 SSE |
| `openjiuwen.service.external.sandbox.enabled` | `${OPENJIUWEN_SANDBOX_ENABLED:true}` | SCRIPT 类 operation 依赖沙箱 |
| `sandbox.servers[0].service-url` | `${...:http://127.0.0.1:8321}` | jiuwenbox 网关 |
| `sandbox.servers[0].sandbox-type` | `jiuwenbox` | 沙箱类型 |
| `sandbox.servers[0].container-scope` | `SESSION` | 会话级容器 |
| `sandbox.timeout-ms` | `30000` | 脚本执行超时 |
| `moa.skill-agent.workspace` | `./target/workspaces/<app>/skill` | Skill 资产运行时副本目录 |
| `moa.skill-agent.script-timeout-seconds` | `${MOA_SKILL_SCRIPT_TIMEOUT_SECONDS:30}` | 单个脚本超时 |
| `moa.orchestration.*` | 分析 15s / 仲裁 30s / max-tokens 1024 / max-iterations 100 | 编排预算 |
| `openjiuwen.service.custom-rest.query-path` | `/v1/{project_id}/agents/{agent_id}/conversations/{conversation_id}` | 对外 HTTP 入口 |

> 相对路径以进程工作目录为基准，请从工程根目录启动（`shell/start.ps1` 已处理）。

### 4.2 `skill-local.yml` 关键项

- `openjiuwen.service.agent-id: ${MOA_AGENT_ID:finance-moa-agent}`：A2A AgentCard 标识。
- `openjiuwen.service.a2a.remote-agents`：5 个下游地址，`name` 会被候选 `adapter` 与 operation `adapter` 引用。
- `moa.orchestration.candidate-pack`：指向 `candidate-pack-skill.yaml`。
- `moa.skill-agent.enabled: true`、`root: ./assets/skills`、`entry: entry`：启用本地 Skill。
- `operations`：8 个 operation 的 `type`、`adapter`、`query-template`、脚本、绑定与确认策略。

### 4.3 候选目录 `candidate-pack-skill.yaml`

理财诉求由本地 Skill 承接：

```yaml
candidates:
  - id: cap.skill.finance.purchase
    name: 理财购买
    description: 根据客户需求推荐和选择理财产品，完成资金筹划与购买
    utterances: [买理财, 我要买理财, 购买理财]
    keywords: [买理财, 购买理财, 理财选品购买]
    risk: LOW
    kind: SKILL
    versatile: { adapter: skill-agent, intent: 理财组合办理 }
```

其余候选（余额查询、换卡、还款、转账、天气等）为 `kind: AGENT`，直接 A2A 到对应 `versatile-*`。

配置契约：

| 契约 | 规则 |
|---|---|
| `kind: SKILL` | `adapter` 必须等于 `moa.skill-agent.agent-id`（默认 `skill-agent`），注意它与 `openjiuwen.service.agent-id` 是两个不同配置项 |
| `kind: AGENT` | `adapter` 必须等于 `remote-agents[].name` |
| 唯一性 | 候选 `id` 不重复；`(adapter, intent)` 不重复 |
| 理财入口 | 理财类诉求唯一命中 `cap.skill.finance.purchase`，不要再增加重复的理财 A2A 候选 |
| `intent` 对齐 | L1 候选的 `intent` 与本候选一致（`理财组合办理`）；operation 中的 `intent`（`理财选品购买`）是下发给 `versatile-wealth` 的意图，两者层级不同 |

---

## 5. 环境变量

| 变量 | 必填 | 默认 | 说明 |
|---|---|---|---|
| `LLM_PROVIDER` | 否 | `__YOUR_LLM_PROVIDER__` | 模型提供方 |
| `LLM_API_KEY` | **是** | - | 模型密钥，禁止写入配置文件 |
| `LLM_API_BASE` | **是** | - | OpenAI 兼容网关地址（以 `/v1` 结尾） |
| `LLM_MODEL` | **是** | - | 模型名称 |
| `LLM_SSL_VERIFY` | 否 | `true` | 是否校验 TLS |
| `LLM_HEADER_USERID` / `LLM_HEADER_TOKEN` | 否 | 空 | 网关要求 `userId`/`token` 请求头时使用 |
| `MOA_AGENT_PORT` | 否 | `18090` | 服务端口 |
| `MOA_AGENT_ID` | 否 | `finance-moa-agent` | A2A AgentCard 标识 |
| `SKILL_ASSET_ROOT` / `SKILL_ENTRY` | 否 | `./assets/skills` / `entry` | Skill 资产根目录与入口 |
| `SKILL_AGENT_WORKSPACE` | 否 | `./target/workspaces/<app>/skill` | Skill 运行时工作区 |
| `MOA_SKILL_SCRIPT_TIMEOUT_SECONDS` | 否 | `30` | 单个脚本超时 |
| `OPENJIUWEN_SANDBOX_ENABLED` | 否 | `true` | 是否启用沙箱 |
| `OPENJIUWEN_SANDBOX_SERVICE_URL` | 否 | `http://127.0.0.1:8321` | jiuwenbox 网关 |
| `OPENJIUWEN_SANDBOX_TIMEOUT_MS` | 否 | `30000` | 沙箱调用超时 |
| `OPENJIUWEN_SANDBOX_SERVER_ID` | 否 | `default` | 沙箱服务 ID |
| `MCP_MASTER_URL` | 换一批必填 | - | 容器内 MCP SSE 地址，如 `http://__YOUR_IP_ADDRESS__:__YOUR_PORT__/sse` |
| `MCP_ACCESS_TOKEN` / `MCP_APP_NAME` | 换一批必填 | - | MCP 鉴权与应用名 |
| `VERSATILE_ACCOUNT_URL` | 否 | `http://127.0.0.1:18094` | 账户域下游 |
| `VERSATILE_TRANSFER_URL` | 否 | `http://127.0.0.1:18095` | 转账域下游 |
| `VERSATILE_WEALTH_URL` | 否 | `http://127.0.0.1:18096` | 财富域下游 |
| `VERSATILE_CREDITCARD_URL` | 否 | `http://127.0.0.1:18097` | 信用卡域下游 |
| `VERSATILE_GENERAL_URL` | 否 | `http://127.0.0.1:18093` | 兜底域下游 |
| `WEALTH_WORKFLOW_INTENT` | 否 | `理财选品购买` | 下发给 `versatile-wealth` 的意图 |

---

## 6. 依赖服务与端口

| 端口 | 服务 | 说明 |
|---|---|---|
| 18090 | L2（默认） | 本工程默认端口 |
| 18091 | L2（联调实例） | 与旧进程端口冲突时使用 |
| 18093–18097 | `mock_versatile_server.py` | versatile-general/account/transfer/wealth/creditcard Mock |
| 8321 | jiuwenbox 网关 | SCRIPT 类 operation 的沙箱入口 |
| 8322 | `mock_mcp_server.py`（容器内） | 「换一批」MCP Mock，需用容器 IP 访问 |

本地 Mock 说明：

- `mock/mock_versatile_server.py` 一次启动 5 个端口，返回确定性的业务结果，便于无真实后端时跑通全链路。
- `mock/mock_mcp_server.py` 需在 jiuwenbox 容器内运行（或在容器可达的网络中），暴露 MCP 工具 `get-finance-productslist`；沙箱网络隔离，**127.0.0.1 在容器内不可达**，必须使用容器 eth0 IP。

---

## 7. 构建与启动

### 7.1 前置条件

- JDK 17+
- Maven 3.9.x（`mvn` 已在 PATH，或设置 `MAVEN_HOME`）
- MOA 基座已安装到本地仓库：

```bash
mvn -pl common/agents/moa-agent -am install -DskipTests
```

- Python 3.10+（运行 Mock 与脚本）
- Docker + jiuwenbox（SCRIPT 类 operation）

### 7.2 配置本地密钥

```powershell
Copy-Item shell\.env.example shell\.env.local.ps1
# 编辑 shell/.env.local.ps1：填 LLM_*，以及 MCP_MASTER_URL / MCP_ACCESS_TOKEN / MCP_APP_NAME
```

`shell/.env.local.ps1` 已被 `.gitignore` 忽略，请勿提交。

### 7.3 启动顺序

```powershell
# 1) 下游业务 Mock（无需模型）
python .\mock\mock_versatile_server.py

# 2) 确认沙箱就绪（jiuwenbox 网关 8321）
#    并按需在容器内启动 MCP Mock（8322）

# 3) 启动 L2（构建 + 启动）
powershell -ExecutionPolicy Bypass -File .\shell\start.ps1 -Port 18091

# 4) 跳过构建直接启动
powershell -ExecutionPolicy Bypass -File .\shell\start.ps1 -Port 18091 -SkipBuild
```

也可手动构建启动：

```bash
mvn clean package -DskipTests
java -jar target/l2-moa-agent-wealth-purchase-0.1.0.jar
```

启动成功日志特征：`Started L2MoaWealthPurchaseApplication`、5 个 remote agent 被发现、Skill 资产加载完成。

---

## 8. 调用与验收

### 8.1 直连 L2

```text
POST http://127.0.0.1:18091/v1/{project_id}/agents/finance-moa-agent/conversations/{conversation_id}?type=controller&workspace_id=demo_workspace_1
Content-Type: application/json
Accept: text/event-stream
```

请求体：

```json
{
  "role_name": "user",
  "input": { "query": "推荐理财产品" },
  "agent_id": "finance-moa-agent",
  "role_id": "user",
  "stream": true,
  "conversation_id": "conv-test-002",
  "timeout": "180",
  "custom_data": {
    "inputs": {
      "query": "推荐理财产品",
      "intent": "LATEST",
      "clientIP": "127.0.0.1",
      "userAgent": "XXMobilePhone",
      "wap_sessionId": "COEWRAND",
      "wapbCookieList": "XXWAPB_BETA_VER=betea",
      "wap_grayFlag": "XXGRAY",
      "wap_userName": "test"
    }
  }
}
```

### 8.2 经 L1 调用

把上面的地址换成 L1（`18092`、`agent_id=l1-moa-agent`），L1 完成意图识别后 A2A 委派到本工程，SSE 事件原样透传。

> Windows PowerShell 直接 `curl -d '中文 JSON'` 易乱码并报 `The request body is not valid JSON`，建议把 JSON 写入 UTF-8（无 BOM）临时文件后用 `--data-binary @file`。

### 8.3 四轮验收（同一 `conversation_id`）

| 轮次 | query | 预期 |
|---|---|---|
| 1 | 推荐理财产品 | `recommend`(A2A) → 稳盈财富1号/2号 + 选择卡 |
| 2 | 换一批 | `refine`(SCRIPT/MCP) → `refine_bind`(A2A) → 理财产品3/理财产品4 + 选择卡 |
| 3 | 就买理财产品3，按最低起购金额买 | `select`(SCRIPT) → `wealth_balance`(A2A) → 购买确认卡（WF003 / 1000.00） |
| 4 | 确认 | `purchase`(A2A，risk HIGH) → 购买回执 → `TASK_STATE_COMPLETED` |

状态：等待用户输入为 `TASK_STATE_INPUT_REQUIRED`，成功终态为 `TASK_STATE_COMPLETED`。

---

## 9. 日志与排障

L2 正常执行的关键日志：

```text
[MOA-MATCH] matches=[{id=cap.skill.finance.purchase,adapter=skill-agent,intent=理财组合办理,kind=SKILL,risk=LOW}]
[MOA-BIND]  outcome=BOUND selected={id=cap.skill.finance.purchase,...}
[SKILL-ACTION] operation=recommend action=start type=A2A → adapter=versatile-wealth
```

| 现象 | 排查方向 |
|---|---|
| 启动报缺少 `openjiuwen.service.llm.api-key` | 未注入 `LLM_API_KEY/LLM_API_BASE/LLM_MODEL` |
| 启动报找不到 `./assets/config/skill-local.yml` | 未从工程根目录启动 |
| 「换一批」失败，日志 `stage=parse_output errorType=JsonParseException` | 沙箱把脚本 **stdout 整体当 JSON** 解析：脚本日志必须写 stderr，stdout 只输出 `json.dumps(result)` |
| 修改 `assets/skills/**` 后不生效 | Skill 资产在启动时复制到 `target/workspaces/<app>/skill`，删除 `target/workspaces` 后重启 |
| MCP 调用超时 / 连接拒绝 | `MCP_MASTER_URL` 必须是沙箱容器可达的容器 IP（不能用 `127.0.0.1`），并确认 8322 已监听 |
| 理财诉求被其他候选抢走 | 理财入口只保留一个 SKILL 候选；检查 `(adapter,intent)` 是否重复 |
| 委派到 L2 后二次仲裁 | L1 候选 `intent` 与 L2 候选 `intent` 保持一致（`理财组合办理`） |
| 购买/转账未出确认卡 | `confirmation-required: true` 或候选 `risk: HIGH` 才会中断确认 |
| 端口被占用 | 用 `-Port` / `MOA_AGENT_PORT` 换端口 |
| 需要看详细 Skill 执行 | `logging.level.com.moaagent.agent: DEBUG`，关注 `[SKILL-ACTION]`、`stage=execute/parse_output` |

更多验收细节（SSE 事件、判据、curl 示例）见 [docs/操作手册.md](docs/操作手册.md)；基座构建方法见 [MOA-Agent 构建指南](../docs/MOA-Agent构建指南.md)。

---

## 10. 扩展能力

1. 新增下游 A2A 智能体：在 `assets/config/skill-local.yml` 的 `openjiuwen.service.a2a.remote-agents` 增加 `name/url`；
2. 新增 operation：在同一文件的 `moa.skill-agent.operations` 增加配置，指定 `type`（A2A / SCRIPT）、`adapter`、`query-template`、脚本与 `contract-file`，并在 `assets/skills/contracts` 增加契约；
3. 如需要新的用户入口候选：在 `candidate-pack-skill.yaml` 增加候选（本地编排用 `kind: SKILL`）；
4. 如新增 SCRIPT：在 `assets/skills/<name>_skill/scripts` 增加脚本，确保 **stdout 只输出 JSON**、日志走 stderr；
5. 删除 `target/workspaces` 后重启验证。

无需修改任何 Java 代码。
