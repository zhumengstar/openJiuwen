# l1-moa-agent

基于社区 MOA 基座（`agent-solution` v0.1.3 / `com.openjiuwen:moa-agent:0.1.3`）构建的 **L1 入口智能体**，只负责**意图识别与分发**：识别用户诉求后，通过 A2A 将「理财购买」类请求委派给 L2 智能体 [l2-moa-agent-wealth-purchase](../l2-moa-agent-wealth-purchase) 执行。

- 不承载本地 Skill，不启用沙箱：`moa.skill-agent.enabled: false`
- 不修改基座源码与配置：业务差异全部沉淀在本工程的 `application.yml` 与 `assets/config/*`
- 模型信息脱敏：密钥、网关地址、模型名只通过环境变量注入

---

## 1. 在组网中的位置

```text
调用方（前端 / custom-rest / SSE）
        │
        ▼
┌──────────────────────────────┐
│ L1  l1-moa-agent  :18092      │
│  · 候选匹配（pack.yaml）      │
│  · 意图路由（FAST/SLOW/...）  │
│  · A2A 委派（remote-agents）  │
└──────────────┬───────────────┘
               │ A2A（streaming）
               ▼
┌──────────────────────────────┐
│ L2  l2-moa-agent-wealth-purchase :18091
│  · 本地 Skill 引擎（推荐/换一批/选品/余额/购买）
│  · 下游 versatile-* A2A 业务智能体
│  · 沙箱内的 MCP 脚本调用
└──────────────────────────────┘
```

L1 自身只做两件事：

1. **候选匹配**：`assets/config/pack.yaml` 中唯一的候选 `cap.agent.wealth.purchase` 命中「我要买理财」等诉求；
2. **分发**：候选 `kind: AGENT`，`versatile.adapter = l2-moa-agent-wealth-purchase`，该名称与 `assets/config/remote-agents.yml` 中 `remote-agents[].name` 一致，框架据此走 A2A 委派。

L2 返回的 `todolist_*`、`interrupt_start`（选择卡/确认卡）、`final_answer_chunk`、`task_completed` 等 SSE 事件会经 L1 透传给调用方，多轮会话（推荐 → 换一批 → 选品 → 确认购买）由 L2 维持。

---

## 2. 目录结构

```text
l1-moa-agent/
├── pom.xml                                  # Maven 工程定义（依赖 MOA 基座）
├── assets/
│   └── config/
│       ├── remote-agents.yml                # L2 远端地址 + 候选包路径
│       └── pack.yaml                        # 候选目录（意图 → 子智能体）
├── shell/
│   ├── start.ps1                            # Windows 启动脚本（构建 + 启动）
│   └── .env.example                         # 本地环境变量模板（复制后填写）
├── src/main/java/com/openjiuwen/finance/l1agent/
│   └── L1MoaAgentApplication.java           # 唯一启动类
└── src/main/resources/
    └── application.yml                      # 端口、模型、A2A、custom-rest、编排参数
```

---

## 3. 关键配置

### 3.1 候选目录 `assets/config/pack.yaml`

```yaml
candidates:
  - id: cap.agent.wealth.purchase
    name: 理财购买
    description: 理财产品推荐与购买全流程（推荐、换一批、选品、资金筹划、购买），由理财购买子智能体办理
    utterances: [我要买理财, 我要购买理财, 买理财, 购买理财, 推荐理财产品, 理财产品推荐, 帮我选个理财]
    keywords: [理财, 基金, 财富, 买理财, 购买理财, 理财购买, 选理财]
    risk: LOW
    kind: AGENT
    versatile: { adapter: l2-moa-agent-wealth-purchase, intent: 理财组合办理 }
```

- `kind: AGENT`：表示委派给远端子智能体（走 A2A），不是本地 Skill。
- `adapter` 必须与 `remote-agents.yml` 中的 `name` 完全一致。
- `intent: 理财组合办理` 与 L2 入口候选 `cap.skill.finance.purchase` 的 `intent` 保持一致，使下游直接命中，避免二次歧义仲裁。
- 同一诉求只保留一个候选；如果同时存在 AGENT 与 SKILL 候选，可能触发仲裁或路由抢断。

### 3.2 远端地址 `assets/config/remote-agents.yml`

```yaml
openjiuwen:
  service:
    a2a:
      remote-agents:
        - name: l2-moa-agent-wealth-purchase
          url: ${L2_WEALTH_PURCHASE_URL:http://127.0.0.1:18091}
          streaming: true
          timeout-seconds: ${L2_WEALTH_PURCHASE_TIMEOUT_SECONDS:300}

moa:
  orchestration:
    candidate-pack: ${MOA_CANDIDATE_PACK:./assets/config/pack.yaml}
```

### 3.3 主配置 `src/main/resources/application.yml`

| 配置项 | 值 | 说明 |
|---|---|---|
| `server.port` | `${MOA_AGENT_PORT:18092}` | 服务端口 |
| `spring.application.name` | `l1-moa-agent` | 应用名，也用于 workspace 路径 |
| `spring.config.import` | `file:./assets/config/remote-agents.yml` | 文件缺失时启动失败，避免无分发目标静默运行 |
| `openjiuwen.service.agent-id` | `${MOA_AGENT_ID:l1-moa-agent}` | A2A AgentCard 标识 |
| `openjiuwen.service.llm.*` | 全部环境变量占位 | 密钥不落配置文件 |
| `openjiuwen.service.a2a.streaming` | `true` | 支持 SSE 流式透传 |
| `openjiuwen.service.a2a.skills` | `todo_intent_delegate` | AgentCard 对外声明的能力：意图识别与分发 |
| `openjiuwen.service.custom-rest.query-path` | `/v1/{project_id}/agents/{agent_id}/conversations/{conversation_id}` | 对外 HTTP 入口 |
| `openjiuwen.service.a2a-gateway.enabled` | `${A2A_GATEWAY_ENABLED:false}` | 默认直连 L2；如经网关可开启并配置 base-url/token |
| `moa.skill-agent.enabled` | `false` | L1 不承载本地 Skill |
| `moa.orchestration.*` | 分析 15s / 仲裁 30s / max-tokens 1024 / max-iterations 100 | 编排预算，可按需覆盖 |

> `file:./...` 是相对进程工作目录的路径，请从工程根目录启动（`shell/start.ps1` 已处理）。

---

## 4. 环境变量

| 变量 | 必填 | 默认 | 说明 |
|---|---|---|---|
| `LLM_PROVIDER` | 否 | `__YOUR_LLM_PROVIDER__` | 模型提供方 |
| `LLM_API_KEY` | **是** | - | 模型密钥，禁止写入配置文件 |
| `LLM_API_BASE` | **是** | - | OpenAI 兼容网关地址（以 `/v1` 结尾） |
| `LLM_MODEL` | **是** | - | 模型名称 |
| `LLM_SSL_VERIFY` | 否 | `true` | 是否校验 TLS |
| `LLM_HEADER_USERID` / `LLM_HEADER_TOKEN` | 否 | 空 | 网关要求 `userId`/`token` 请求头时使用，空值不发送 |
| `MOA_AGENT_PORT` | 否 | `18092` | 服务端口 |
| `MOA_AGENT_ID` | 否 | `l1-moa-agent` | A2A AgentCard 标识 |
| `L2_WEALTH_PURCHASE_URL` | 否 | `http://127.0.0.1:18091` | L2 理财购买智能体地址 |
| `L2_WEALTH_PURCHASE_TIMEOUT_SECONDS` | 否 | `300` | 委派 L2 的超时 |
| `MOA_CANDIDATE_PACK` | 否 | `./assets/config/pack.yaml` | 候选目录覆盖 |
| `A2A_GATEWAY_ENABLED` / `A2A_GATEWAY_BASE_URL` / `A2A_GATEWAY_TOKEN` | 否 | `false` / 空 | 走 A2A 网关时配置 |

---

## 5. 构建与启动

### 5.1 前置条件

- JDK 17+
- Maven 3.9.x（`mvn` 已在 PATH，或设置 `MAVEN_HOME`）
- MOA 基座已安装到本地仓库：

```bash
mvn -pl common/agents/moa-agent -am install -DskipTests
```

- L2 智能体已启动（默认 `http://127.0.0.1:18091`）

### 5.2 配置本地密钥

```powershell
Copy-Item shell\.env.example shell\.env.local.ps1
# 编辑 shell/.env.local.ps1 填入 LLM_API_KEY / LLM_API_BASE / LLM_MODEL
```

`shell/.env.local.ps1` 已被 `.gitignore` 忽略，请勿提交。

### 5.3 启动

```powershell
# 构建并启动（默认端口 18092）
powershell -ExecutionPolicy Bypass -File .\shell\start.ps1

# 跳过构建，直接启动已有 jar
powershell -ExecutionPolicy Bypass -File .\shell\start.ps1 -SkipBuild

# 指定端口
powershell -ExecutionPolicy Bypass -File .\shell\start.ps1 -Port 18092 -SkipBuild
```

启动脚本会：加载 `.env.local.ps1` → 校验模型变量 → 可选执行 `mvn clean package` → 切到工程根目录执行 `java -jar target\l1-moa-agent-0.1.0.jar`。

也可以手动构建与启动：

```bash
mvn clean package -DskipTests
java -jar target/l1-moa-agent-0.1.0.jar
```

启动成功的日志特征：Spring Boot `Started L1MoaAgentApplication`，并发现下游 `l2-moa-agent-wealth-purchase`。

---

## 6. 调用方式

HTTP 入口（`custom-rest`）：

```text
POST http://127.0.0.1:18092/v1/{project_id}/agents/l1-moa-agent/conversations/{conversation_id}?type=controller&workspace_id=demo_workspace_1
Content-Type: application/json
Accept: text/event-stream
```

请求体：

```json
{
  "role_name": "user",
  "input": { "query": "我要买理财" },
  "agent_id": "l1-moa-agent",
  "role_id": "user",
  "stream": true,
  "conversation_id": "conv-l1-001",
  "timeout": "180",
  "custom_data": {
    "inputs": {
      "query": "我要买理财",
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

> Windows PowerShell 直接用 `curl -d '中文 JSON'` 容易乱码并报 `The request body is not valid JSON`。建议把 JSON 写入 UTF-8（无 BOM）临时文件后 `--data-binary @file`。

多轮验收（同一 `conversation_id`，仅替换 `query`）：

| 轮次 | query | 预期 |
|---|---|---|
| 1 | 我要买理财 | L1 命中理财购买候选 → A2A 委派 L2 → 产品列表 + 选择卡 |
| 2 | 换一批 | L2 换一批 → 新一批产品 + 选择卡 |
| 3 | 就买理财产品3，按最低起购金额买 | L2 选品校验 + 余额查询 + 购买确认卡 |
| 4 | 确认 | L2 执行购买 → 回执 → `TASK_STATE_COMPLETED` |

---

## 7. 日志与排障

L1 正常分发时只应出现匹配与路由日志，不应出现本地 Skill 执行：

```text
[MOA-MATCH] candidateCount=1 matches=[{id=cap.agent.wealth.purchase,adapter=l2-moa-agent-wealth-purchase,intent=理财组合办理,kind=AGENT,risk=LOW}]
[MOA-ROUTE] path=FAST reason=SINGLE
[MOA-EXEC] action=prepare candidate=cap.agent.wealth.purchase ...
```

| 现象 | 排查方向 |
|---|---|
| 启动报缺少 `openjiuwen.service.llm.api-key` | 未注入 `LLM_API_KEY/LLM_API_BASE/LLM_MODEL` |
| 启动报找不到 `./assets/config/remote-agents.yml` | 未从工程根目录启动 |
| 候选未命中 / 直接回复兜底 | 检查 `pack.yaml` 的 utterances/keywords，确认候选包路径生效 |
| 命中了但下游无响应 | L2 是否启动、`L2_WEALTH_PURCHASE_URL` 是否正确、`adapter` 与 `remote-agents[].name` 是否一致；可先访问 `<L2>/a2a` 或 `<L2>/.well-known/agent-card.json` |
| 多个候选被仲裁或串到其它能力 | 同一诉求只保留一个候选，并保持 L1/L2 的 `intent` 一致 |
| 端口被占用 | 用 `MOA_AGENT_PORT` 或 `-Port` 换端口，并保证 L1/L2 端口不同 |
| 需要看更详细路由过程 | `logging.level.com.moaagent.agent: DEBUG` |

完整构建方法（含基座安装、L2 配置、Skill 资产、SSE 事件说明）见：[MOA-Agent 构建指南](../docs/MOA-Agent构建指南.md)。

---

## 8. 扩展新意图

1. 在 `assets/config/remote-agents.yml` 增加下游智能体：

```yaml
- name: l2-moa-agent-xxx
  url: ${L2_XXX_URL:http://127.0.0.1:1808x}
  streaming: true
  timeout-seconds: 300
```

2. 在 `assets/config/pack.yaml` 增加一个 `kind: AGENT` 候选，`adapter` 与上面的 `name` 保持一致；
3. 候选的 `utterances/keywords` 与其它候选保持区分度，`id` 与 `(adapter, intent)` 不得重复；
4. 重启 L1 验证匹配与分发日志。

无需修改任何 Java 代码。
