# Versatile 工作流调用特性

## 特性概述

EDPAgent 是 Agent 运行时，不内置工作流引擎。理财产品购买、转账、开户等复杂业务流程，通过 `call_versatile` 工具委托给外部 Versatile 工作流执行。

该设计带来的优势：

- **职责分离**：Agent 负责意图理解、任务规划和交互协调；Versatile 负责业务流程执行。
- **复用现有系统**：已有业务工作流可直接接入，无需在 Agent 中重写。
- **中断续传**：工作流需要用户补充信息时可中断，用户回复后从断点恢复。

## 调用模式

| 模式 | 说明 | 主要配置 | 适用场景 |
|------|------|----------|----------|
| REST 直连 | 调用 Versatile REST API，通过 URL 模板和参数组装请求 | `edpa.agent.versatile.url` | 已部署 Versatile REST 服务的常规接入 |
| A2A 适配 | 通过 A2A 协议调用 Versatile A2A 适配器 | `edpa.agent.versatile.adapter-a2a-url` | 已提供 A2A 适配器的 Versatile 服务 |
| A2A 网关路由 | 按 `query_intent` 映射到网关 `agentId`，通过 SSE 流式调用 | `edpa.agent.a2a-gateway.*` | 低码工作流经 A2A 网关统一接入 |

默认使用 REST 直连。A2A 网关路由默认关闭，开启后接管 `call_versatile` 的远端调用；REST 直连和 A2A 适配保持原有行为不变。

## 工具参数说明

`call_versatile` 的输入参数：

| 参数 | 类型 | 必填 | 说明 |
|------|------|------|------|
| `query_description` | string | 是 | 委托任务描述，用于 Versatile 理解任务目的 |
| `query_intent` | string | 是 | 委托意图，用于 REST/A2A 路由；网关模式下用于解析目标 `agentId` |
| `query_response_analysis_scripts` | array | 否 | 响应归一化脚本列表，用于标准化 Versatile 返回结果 |
| `response_template_keys` | array | 否 | 响应话术模板 key，从 `SKILL.yaml` 或 `scriptconfig.yaml` 中获取 |
| `notice_context` | object | 否 | 非中断话术上下文，用于工作流执行过程中的状态提示 |
| `input_key` | string | 否 | 从 ToolDataChannel 读取前序数据的 key，用于跨工具数据传递 |
| 其他业务参数 | 任意 | 否 | 随请求传递给 Versatile 工作流 |

## A2A 网关路由模式

> 特性编号：Feat-Func-028，v0.1.2 新增。
> 详细设计：`agent-solution-docs/develop/03-architecture/L2-Low-Level-Design/edpa/Feat-Func-028-versatile-a2a-gateway-packing-and-chunk-routing.md`

网关路由模式的调用链路为：

```text
client -> EDPAgent -> A2A gateway -> low-code workflow
```

开关行为：

- `edpa.agent.a2a-gateway.enabled=false`（默认）：不注册网关专用 Bean，`call_versatile` 继续使用 REST 直连或既有 A2A 适配路径。
- `edpa.agent.a2a-gateway.enabled=true`：配置了 `target.intent-mapping` 时按 `query_intent` 精确映射目标 `agentId`，调用 `POST /a2a/{agentId}` 的 `SendStreamingMessage` 方法，并以 SSE 流式消费响应；`intent-mapping` 为空（target 未配置）时跳过意图解析，改调 `baseUrl + json-rpc-path` 拼接的网关 session-start 端点。URL 解析默认直接取 `openjiuwen.service.a2a.remote-agents` 配置中 `name` 匹配 `agentId` 的条目 `url`，即原 `remote-agents` 解析方式；置 `resolve-json-rpc-url-from-remote-agents=false` 时改回 `baseUrl + json-rpc-path` 拼接。

### 配置示例

```yaml
edpa:
  agent:
    a2a-gateway:
      enabled: ${EDPA_A2A_GATEWAY_ENABLED:false}
      base-url: http://127.0.0.1
      json-rpc-path: /a2a/{agentCard}
      resolve-json-rpc-url-from-remote-agents: true
      token: ${A2A_GATEWAY_TOKEN}
      userid-source-header: userid
      call-timeout-seconds: 300
      target:
        intent-mapping:
          wealth_recommendation: wealth-workflow
          risk_analysis: risk-workflow
```

配置说明：

| 配置项 | 默认值 | 说明 |
|--------|--------|------|
| `enabled` | `false` | 网关路由总开关，修改后重启生效 |
| `base-url` | 无 | 网关基础地址，开启后必填 |
| `json-rpc-path` | `/a2a/{agentCard}` | JSON-RPC 路径模板，`{agentCard}` 会被 `agentId` 替换 |
| `resolve-json-rpc-url-from-remote-agents` | `true` | URL 解析方式：`true`（默认）取 `openjiuwen.service.a2a.remote-agents` 配置中 `name` 匹配 `agentId` 的条目 `url`，即原 `remote-agents` 解析方式，未配置或未收录该 agent 时回退拼接；`false` 用 `baseUrl` + `json-rpc-path` 拼接。注意：本模式直接将该 `url` 作为 JSON-RPC 端点使用，而 SDK 原 `remote-agents` 用该 url 拉取 AgentCard（`/.well-known/agent-card.json`）；部署时请确认 `url` 是远端 JSON-RPC 端点（或与 AgentCard 发现地址一致），否则 JSON-RPC 请求会发到错误的发现地址 |
| `token` | 无 | 服务级认证凭据，以 `token` Header 发送，开启后必填 |
| `userid-source-header` | `userid` | 入站 Header 源字段名，透传时输出为小写 `userid` Header |
| `call-timeout-seconds` | `300` | 单次远端调用超时时间，单位秒 |
| `target.intent-mapping` | `{}` | `query_intent` 到 `agentId` 的精确映射；映射值集合即网关模式可调用的全部目标。为空时跳过意图解析，改调 `baseUrl` + `json-rpc-path` 拼接的网关 session-start 端点 |

### 调用流程

```text
call_versatile(query_intent)
  -> VersatileDelegateRail
  -> 解析 intent-mapping，得到 agentId
  -> 组装 A2A Message：TextPart + FilePart/DataPart
  -> POST /a2a/{agentId}（SendStreamingMessage，SSE）
  -> A2A gateway
  -> low-code workflow
```

`intent-mapping` 为空（target 未配置）时跳过解析分支，`{agentId}` 不存在，URL 为 `baseUrl + json-rpc-path` 原样拼接：

```text
call_versatile(query_intent)
  -> VersatileDelegateRail
  -> 组装 A2A Message：TextPart + FilePart/DataPart
  -> POST baseUrl + json-rpc-path（网关 session-start 端点，SSE）
  -> A2A gateway
  -> low-code workflow
```

关键规则：

- 仅使用 `query_intent` 去除首尾空白后的值精确匹配 `intent-mapping`；`agent_name`、`query_description`、业务域和上游显式目标均不参与解析。
- 配置了 `intent-mapping` 时，`query_intent` 为空、未命中映射或映射值为空，前置拒绝并返回 `EDPA_A2A_GATEWAY_TARGET_MISSING`，不会发起远端调用，也不会回退其他解析策略。
- `intent-mapping` 为空时不执行上述解析也不拒绝，URL 直接取 `baseUrl + json-rpc-path` 原样拼接的网关 session-start 端点；此时若 `json-rpc-path` 仍为默认模板（含 `{agentCard}` 占位），无法生成合法 URL，调用快速失败。
- 网关模式不拉取真实 AgentCard，会为每个 `agentId` 构造临时 AgentCard，协议绑定固定为 `JSONRPC` 并声明 streaming 能力；`resolve-json-rpc-url-from-remote-agents=true` 时 JSON-RPC URL 直接取 `openjiuwen.service.a2a.remote-agents` 配置中 `name` 匹配条目的 `url`。
- `agentId`、`base-url` 和 `token` 均为调用前置条件，任一缺失时直接失败。

### 请求契约

网关模式会把 `call_versatile` 参数拆分为文本、附件和结构化数据，不再把所有参数扁平化为一个 JSON 字符串：

1. **TextPart**：`query_description`（缺省回退 `query`）作为自然语言任务描述。
2. **FilePart**：`url`、`raw` 类型附件保持原生 Part 类型，按原顺序追加，不转换为文本。
3. **DataPart**：`data` 类型附件排在 FilePart 之后；最后追加业务参数结构化数据。`query_intent` 会归一化为 `intent` 键。

以下参数仅由 rail 内部使用，不会透传给远端工作流：`query_response_analysis_scripts`、`response_template_keys`、`notice_context`。

出站 Header 规则：

| Header | 必填 | 说明 |
|--------|------|------|
| `token` | 是 | 来自 `edpa.agent.a2a-gateway.token`，仅通过 HTTP Header 传输 |
| `userid` | 否 | 从入站 Header 中按 `userid-source-header` 大小写不敏感查找；缺失或为空时不发送 |

认证信息不会写入 Message、Part、Task、Artifact 或业务 metadata。

### 流式响应处理

EDPAgent 消费 `SendStreamingMessage` 返回的 SSE 事件流：

| 状态 | 处理方式 |
|------|----------|
| `WORKING` | 透传状态事件，等待后续事件 |
| `INPUT_REQUIRED` | 提取状态消息文本，进入既有中断续传链路 |
| `COMPLETED` | 收敛终态任务快照、流式累积内容或状态消息，形成成功结果 |
| `FAILED` | 状态消息优先于流式累积内容和任务快照，形成失败结果 |

Artifact chunk 的归属按 Part 内容字段判断：只要 `text`、`data` 或 `file` 任一内容非空，就交给 EDPAgent 提取业务结果；全部为空时原样透传给前端展示，不补写为业务结果。流式文本按 `artifactId` 累积，`append=true` 时追加，其他更新整体替换。

### 错误码

| 错误码 | 场景 |
|--------|------|
| `EDPA_A2A_GATEWAY_TARGET_MISSING` | 已配置 `intent-mapping` 时，`query_intent` 为空、未命中映射或映射值为空（`intent-mapping` 为空时不触发，改走 session-start 端点） |
| `EDPA_A2A_GATEWAY_QUERY_MIXED` | 信封形状合法，但 `query` 不是字符串 |
| `EDPA_A2A_GATEWAY_UNSUPPORTED_PART_KIND` | 附件 `kind` 不是 `url`/`raw`/`data`，或 `url`/`bytesBase64` 为空 |
| 超时 / 流提前结束 | SSE 未收到终态时调用失败，不会伪造完成结果 |

## 工作流程

```text
用户请求
  -> Agent 规划任务
  -> 调用 call_versatile
  -> VersatileDelegateRail 拦截
  -> 按配置选择 REST 直连 / A2A 适配 / A2A 网关路由
  -> 调用 Versatile 工作流
  -> 结果归一化处理
  -> 写入 ToolDataChannel
  -> 需要用户交互时触发 ask_user，否则更新 todo 并结束
```

## 中断续传机制

工作流执行过程中如需用户补充信息（例如输入转账金额、确认购买操作），会触发中断：

1. Versatile 返回需要交互的状态。
2. `VersatileInterruptRail` 自动构造 `ask_user` 调用。
3. Agent 通过 SSE 向用户推送追问消息。
4. 用户回复后，Agent 携带回复内容重新调用 `call_versatile`。
5. Versatile 从断点恢复执行。

中断状态通过 Redis 持久化，服务重启后仍可恢复。

## REST 与 A2A 适配配置

在 `engine/src/main/resources/application.yml` 中配置：

```yaml
edpa:
  agent:
    versatile:
      # REST API 地址模板，支持 {workflow_id}、{conversation_id} 路径变量
      url: ${EDP_AGENT_VERSATILE_URL:http://localhost:30001/v1/0/agent-manager/workflows/{workflow_id}/conversations/{conversation_id}}

      # A2A 适配器地址
      adapter-a2a-url: ${EDP_AGENT_VERSATILE_A2A_URL:http://localhost:8191}

      # 调用超时时间
      timeout: ${EDP_AGENT_VERSATILE_TIMEOUT:30s}

      # URL 路径变量默认值
      url-variables:
        workflow_id: mock_workflow

      # 默认查询参数
      query-params:
        type: controller
        workspace_id: "10"

      # 默认请求头
      headers:
        content-type: application/json
        stream: "true"
```

Docker 示例：

```bash
docker run -d \
  -e EDP_AGENT_VERSATILE_URL=http://versatile-server:30001/v1/0/agent-manager/workflows/{workflow_id}/conversations/{conversation_id} \
  -e EDP_AGENT_VERSATILE_TIMEOUT=60s \
  edp-agent-java:latest
```

## 使用示例

### 示例 1：调用理财推荐工作流

```json
{
  "name": "call_versatile",
  "arguments": {
    "query_description": "根据用户需求推荐理财产品",
    "query_intent": "理财产品推荐",
    "response_template_keys": ["product_recommend_success", "product_recommend_empty"]
  }
}
```

### 示例 2：带输入数据的购买流程

```json
{
  "name": "call_versatile",
  "arguments": {
    "query_description": "执行理财产品购买",
    "query_intent": "产品购买确认",
    "input_key": "selected_product",
    "notice_context": {
      "message": "正在为您办理购买手续，请稍候..."
    },
    "query_response_analysis_scripts": [
      "def normalize(result):\n    if result.get('status') == 'need_confirm':\n        return {'need_user_input': True, 'fields': ['amount']}\n    return result"
    ]
  }
}
```

### 示例 3：通过网关调用工作流

假设启用 A2A 网关路由，并且配置：

```yaml
deep-agent:
  a2a-gateway:
    enabled: true
    base-url: http://127.0.0.1
    token: ${A2A_GATEWAY_TOKEN}
    target:
      intent-mapping:
        wealth_recommendation: wealth-workflow
```

调用：

```json
{
  "name": "call_versatile",
  "arguments": {
    "query_description": "根据用户需求推荐理财产品",
    "query_intent": "wealth_recommendation",
    "riskLevel": "R3",
    "input_key": "customer_profile"
  }
}
```

该请求会路由到 `POST /a2a/wealth-workflow`，`riskLevel` 和 `input_key` 读取到的数据作为业务参数传递给低码工作流。

### 示例 4：Mock 服务器测试

仓库提供 Mock Versatile 服务器，位于 `mock/` 目录：

```bash
cd mock
pip install -r requirements.txt
python versatile_main.py
```

Mock 服务器内置以下模拟工作流：

- `wealth_recommend.json`：理财推荐
- `product_buy.json`：产品购买
- `balance_query.json`：余额查询
- `transfer_round1.json`：转账第一轮
- `transfer_confirmed.json`：转账确认
- `fund_recommend.json`：基金推荐

## 调用次数限制

在 `actrule.yaml` 中配置 `call_versatile` 调用次数上限，防止死循环：

```yaml
actrule:
  tool_limits:
    call_versatile: 50  # 单会话最多调用 50 次
```

## 注意事项

1. **超时设置**：生产环境建议将 `EDPA_AGENT_VERSATILE_TIMEOUT` 设置为 60s 或更长；复杂工作流可能耗时较久。网关模式应同时评估 `edpa.agent.a2a-gateway.call-timeout-seconds`。
2. **幂等性**：工作流应保证幂等性，网络重试时不能重复执行业务操作。
3. **中断处理**：中断状态保存在 Redis Checkpoint 中，TTL 由 `EDPA_REDIS_CHECKPOINTER_TTL` 控制（默认 60 分钟），超时后无法续传。
4. **结果归一化**：不同工作流返回格式可能不同，建议使用 `query_response_analysis_scripts` 统一格式，便于后续 Skill 和话术处理。
5. **Mock 与生产隔离**：`mock_workflow` 仅用于本地测试，生产环境应配置真实 `workflow_id` 或网关 `intent-mapping`。
6. **并发限制**：当前版本同一时间只能执行一个 Versatile 调用；中断等待用户输入期间不计入执行中。
7. **网关兼容性**：A2A 网关必须支持 `SendStreamingMessage` 和 SSE 响应。若采用 `intent-mapping` 精确映射部署，启用网关路由前请确认所有 `query_intent` 都已配置映射，否则对应调用会被前置拒绝；若采用 `intent-mapping` 为空的 session-start 端点模式，请把 `json-rpc-path` 配置为网关的 session-start 具体路径（保留默认模板含 `{agentCard}` 占位时调用会快速失败）。

## 代码参考

- `engine/src/main/java/com/openjiuwen/edp/tools/CallVersatileTool.java`
- `engine/src/main/java/com/openjiuwen/edp/rail/VersatileDelegateRail.java`
- `engine/src/main/java/com/openjiuwen/edp/a2a/gateway/`
- `engine/src/main/java/com/openjiuwen/edp/autoconfigure/EdpaA2aGatewayAutoConfiguration.java`
- `engine/src/main/java/com/openjiuwen/edp/config/EdpaA2aGatewayProperties.java`
- `engine/src/main/resources/application.yml`
- `engine/src/test/java/com/openjiuwen/edp/a2a/gateway/`
