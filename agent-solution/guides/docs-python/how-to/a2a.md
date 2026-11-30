---
title: A2A 跨智能体调用机制
description: 用 create_a2a_app 把 Handler 暴露为标准 A2A 服务——Card、Task、流式事件与 Artifact 的装配与 wire 验收合成一页
audience: ai-coding
status: verified
examples: ../examples/a2a/
snippets: ../snippets/a2a-card-config.yml、../snippets/a2a-send-request.json
---

# A2A 跨智能体调用机制

## 适用场景 / 不适用场景

**适用**：Agent 需要被其他 Agent 或标准 A2A 客户端发现、提交 Task、查询状态、消费流式事件并读取 Artifact。服务暴露基本与 Agent 类型无关——ReAct、Workflow、DeepAgent、Versatile 对接都走同一条暴露路径。

**不适用**：

- 调用方已有固定业务 JSON / SSE 协议 —— 用 [自定义 REST 入口](custom-rest.md)，不要把业务 body 塞进 A2A parser。
- 只测 Handler 语义 —— 直接用确定性替身，不必启动 A2A 应用。
- 需要新增协议字段 —— 扩展 inbound adapter 与 wire 判据，不要在 Handler 里拼字段。

## 最小完整示例

完整源码：[`examples/a2a/`](../examples/a2a/README.md)（协议闭环，确定性替身）；接真实 `openjiuwen` agent-core Agent 的形态见 [`examples/react/`](../examples/react/README.md)。

配套 Snippet 的动作是：将 [`a2a-card-config.yml`](../snippets/a2a-card-config.yml) **合并**到 `resources/application.yml`；[`a2a-send-request.json`](../snippets/a2a-send-request.json) **仅用于 wire 验收**，不作为运行时代码落盘。

```python
from agent_runtime.bootstrap.a2a_app import create_a2a_app

app = create_a2a_app(
    handler,
    name="a2a-demo",
    description="A minimal runtime A2A service",
    url="http://127.0.0.1:8080/a2a",   # 公开回连地址；留空即按请求地址推导
    config=load_runtime_config(),      # 卡片元数据、技能项与能力位从配置来
)
```

ASGI server、模型与宿主配置由部署层提供。Handler 只产领域 chunk，A2A Task 与 event 由入口投影。

## 能力点逐个展开

### Card

Card 的名称、描述、版本、公开 URL、skills、输入输出模态与 capabilities 都可以来自配置或显式参数。优先级：**显式关键字参数 > `config` / `access` 配置 > 安全默认值**。

`skills=[]` 与省略 `skills` 不是一回事：前者是「我声明这个 Agent 没有技能」，会盖掉配置；后者才表示「本参数没有意见，用配置的」。无技能的 Card 不应被远端工具安装链当作可调用工具集合。

`url` 留空不是缺省成 localhost，而是按当前请求地址推导。硬编码 localhost 会让按卡片回连的对端连错地方。

### TaskStore

不注入 `task_store` 时用协议库的进程内实现，适合本地验收。多副本或需要重启恢复必须注入共享实现。不要在 Handler 里维护第二份 Task 字典，否则 Task API 与执行状态会分裂。

### Executor 桥接

入口把 message 转成 `ServeRequest`，executor 调用 `handler.stream_query`，再把 `QueryChunk` 投影为 A2A event：

- 终答必须先以内容 chunk 出现，再让流正常结束；
- `interrupt` 进入 `input-required`；
- `error` 进入 `failed`；
- 其余 chunk 继续 `working`。

### 多模态 Part 与兼容语义

A2A message 支持四种互斥内容：`text`、`raw`、`url`、`data`。runtime 将每个 wire Part 转为框架中立的 `MessagePart`，保留顺序、`filename`、`media_type` 和 `metadata`；`raw` 在领域层是已解码的 `bytes`，不是 base64 字符串。协议 SDK 类型不能穿透到 Handler 或 Agent 语义层。

完整 Part 集合挂在每条 `ServeRequest.messages[]` 的 `parts` 键上。纯文本请求仍沿用只有 `role` 和 `content` 的既有消息形态；不要以“总能读到 parts”作为业务前提。续接轮携带的非文本 Part 会附在本轮追加消息上，不因 `for_resume` 丢失。

协议卫生限制在进入 Handler 前执行：

| 项目 | 当前限制 |
| --- | --- |
| Part 数量 | 每个请求最多 100 个 |
| `raw` | base64 必须合法；解码后单个不超过 10 MiB |
| `text` / `data` | 单个 UTF-8 或序列化尺寸不超过 1 MiB |
| `filename` | 最长 255 个字符 |
| `metadata` | 单个 Part 序列化后不超过 16 KiB |
| `url` | 非空，且只允许 HTTP/HTTPS |

内容字段必须且只能出现一个。Part 违规返回 JSON-RPC `-32602`，错误信息指出字段位置但不回显大块或敏感内容。

### 请求体大小预检

`POST /a2a` 在 JSON 解析前按 `Content-Length` 预检整个请求体，默认上限为 100 MiB。头缺失、不是合法整数或超过上限时返回 HTTP 413 空体，不包装 JSON-RPC error；这与通过 HTTP 200 返回的 JSON-RPC 参数错误是两条不同路径。配置 `openjiuwen.service.a2a.max_message_bytes` 可以覆盖上限，负值表示关闭预检。

### 终态回调

`a2a.push_notifications=true` 只是启用条件之一。单实例应用还需注入
`push_config_store`、`push_sender`、`push_callback_cache`、`push_callback_authorizer`，以及满足 `CallbackBackfiller` 契约的 `batch_runner`；
装配完整后 Card 才声明 `pushNotifications`。
`a2a.callback_allowed_hosts` 是受信任回调主机清单，默认空。宿主构造
`WebhookSettings(allowed_hosts=...)` 时传入该清单，并让回调注册与投递使用同一设置。
清单只写精确主机名或地址，不写 URL 或通配符；命中项允许访问非公网地址，且不限制端口。
列表通过配置文件提供，不能用环境变量字符串代替。

### Task 与 Artifact 的验收维度

不能只断言 POST 返回 200。必须保存 task id，检查状态序列、终态、Artifact 内容与 mime type、流式事件顺序；交互型 Agent 还要检查 `input-required` 之后的恢复请求。

### 两入口共存

同进程同时暴露 A2A 与 REST 时，REST 应复用 A2A 应用的 `app.state.orchestrator` 与同一个 TaskStore；否则远端委派、等待登记、续接与排水各自维护私有状态。

## 配置项参考

- **`openjiuwen.service.a2a_access.public_url`**：卡片对外声明的可达地址。留空即按请求地址推导。
- **`openjiuwen.service.a2a_access.json_rpc_path`**：JSON-RPC 挂载路径，默认 `/a2a`。
- **`openjiuwen.service.a2a_access.description` / `version`**：卡片描述与版本，默认版本 `1.0.0`。
- **`openjiuwen.service.a2a_access.capabilities.streaming`**：流式能力位，默认 `true`。完成回调开关位于 **`openjiuwen.service.a2a.push_notifications`**，默认 `false`，不放在 `capabilities` 下。
- **`openjiuwen.service.a2a_access.skills[]`**：技能项，字段为 `id` / `name` / `description` / `tags` / `examples` / `input_modes` / `output_modes`。
- **`openjiuwen.service.a2a_access.default_input_modes` / `default_output_modes`**：卡片级默认模态；两处都空即不输出该字段。
- **`openjiuwen.service.a2a.max_message_bytes`**：A2A JSON-RPC 请求体的 `Content-Length` 预检上限，默认 100 MiB；负值关闭预检。
- **函数参数 `task_store` / `task_observer` / `readiness` / `init_hooks`**：共享状态、状态投影、就绪视图与启动钩子。

## 坑位与排错

**注意：配置里写了不等于运行时生效。** `create_rest_app` 不会自行读 `application.yml`，`create_a2a_app` 也只消费宿主传入的 `config`。验证要沿着 `ConfigLoader -> 宿主 -> 工厂` 检查消费链。

| 现象 | 检查 |
|---|---|
| Card URL 是 localhost | `url` 参数、`a2a_access.public_url`、反向代理公开地址 |
| Task 不结束 | Handler 的流是否正常结束、TaskStore 是否可写 |
| Artifact 为空 | 终答是否为内容 chunk、终态是否过早发送 |
| HTTP 200 但响应体包含 JSON-RPC error | 检查 `error.code`：参数错误通常是 `-32602`，信封错误是 `-32600`，非法 JSON 是 `-32700`，版本不支持是 `-32009` |
| HTTP 413 且响应体为空 | 检查 `Content-Length` 是否缺失、非法或超过 `a2a.max_message_bytes`；这一步发生在 JSON 解析前 |
| 多模态请求到 Handler 后只剩文本 | 检查 adapter 是否读取 `messages[].parts`，以及是否错误地把协议 SDK Part 当成领域对象 |
| 返回 404 | 入口挂载路径或反向代理前缀不一致 |
| 两入口状态不一致 | 是否共享 orchestrator 与 TaskStore |
| 重启后 Task 丢失 | 是否仍在用进程内 TaskStore |

## 端到端校验

以下命令从 `guides/docs-python` 文档根目录执行，并假设 `BASE_URL` 已指向服务地址。

```bash
curl -fsS "$BASE_URL/.well-known/agent-card.json"
RESPONSE=$(curl -sS -X POST "$BASE_URL/a2a" \
  -H 'A2A-Version: 1.0' \
  -H 'content-type: application/json' \
  -d @snippets/a2a-send-request.json)
printf '%s\n' "$RESPONSE"
TASK_ID=$(printf '%s\n' "$RESPONSE" | jq -r '.result.task.id')
curl -sS -X POST "$BASE_URL/a2a" \
  -H 'A2A-Version: 1.0' \
  -H 'content-type: application/json' \
  -d "{\"jsonrpc\":\"2.0\",\"id\":\"2\",\"method\":\"GetTask\",\"params\":{\"id\":\"$TASK_ID\"}}"
```

同步 `SendMessage` 的成功响应以 `result.task` 包装 Task，而不是返回裸 Task；最小形态如下。实际的 `id`、时间戳、Artifact 内容随请求变化。

```json
{
  "jsonrpc": "2.0",
  "id": "1",
  "result": {
    "task": {
      "id": "<task-id>",
      "status": {"state": "TASK_STATE_COMPLETED"},
      "artifacts": [{"metadata": {"type": "final_answer_chunk"}}]
    }
  }
}
```

`TASK_ID` 应为非空值；`GetTask` 返回同一个 `result.task`。JSON-RPC 层错误仍是 HTTP 200，成功与否应检查 `result` 或 `error.code`，不能只看 curl 退出码。记录 Card 原文、提交响应、Task 状态序列、Artifact、事件原始字节、退出码与环境。每次改动至少重跑一次同步提交与一次流式提交。

## API 锚点（包内符号，按依赖可查）

- `agent_runtime.bootstrap.a2a_app.create_a2a_app`
- `agent_runtime.ports.handler.AgentHandler`
- `agent_runtime.domain.result.QueryChunk` / `QueryResponse`
- `agent_runtime.domain.message_part.MessagePart`
- `agent_runtime.domain.part_limits`
- `agent_runtime.adapters.inbound.a2a.card` / `protocol_adapter`
- `agent_runtime.adapters.inbound.a2a.message_size` / `part_rules`
- `agent_runtime.bootstrap.config.runtime_config.A2AAccessConfig`

## 出站认证与 TLS

调用需要认证或独立证书的远端 Agent 时，宿主先构造 `OutboundSecurity`，再传给
`build_remote_batch_runner_with_init(..., security=security)`；使用多实例托管时可传
`create_hosted_a2a_app(..., security=security)`。返回的远端初始化钩子仍需挂入应用生命周期。

```python
from agent_runtime.adapters.outbound.security.outbound_security import OutboundSecurity
from agent_runtime.bootstrap.config.runtime_config import RuntimeConfig
from agent_runtime.ports.external_auth import ExternalAuthenticator
from agent_runtime.ports.outbound_security import CredentialDecryptor


def build_outbound_security(config: RuntimeConfig,
                            authenticator: ExternalAuthenticator,
                            decryptor: CredentialDecryptor) -> OutboundSecurity:
    return OutboundSecurity(global_tls=config.security.tls,
                            authenticator=authenticator, decryptor=decryptor)
```

远端端点的 `tls.enabled` 控制是否使用目标 TLS；`ref: global` 读取 `security.tls`，
`ref: inline` 使用端点自己的材料。PEM 与 PKCS12 的证书库类型、文件、口令和主机名校验须匹配；
PKCS12 需要安装 Runtime 的 `tls` extra。仅配置 TLS 字段却未装配安全组件，会在启动时失败。
安全组件持有的专用客户端应随宿主生命周期 `await security.aclose()`，不要每个请求重复创建连接池。

这些配置作用于 Runtime 的远端 A2A 调用；Core 模型客户端的证书配置属于另一条连接链。
认证器与解密器的实现义务见 [基础设施 SPI](../spi/infrastructure.md)。

## 同进程托管多个 Agent

按 [Runtime API](../api/agent-runtime-python.md) 使用 `HostedAgentDefinitions` 与
`create_hosted_a2a_app`。注册 ID 决定实例路由与存储作用域，Card 的展示名不能用来替代路由 ID。
验收时分别访问实例 Card、实例 JSON-RPC、默认入口与实例清单，并检查相同会话 ID 在不同实例下的状态不串用。
当前该入口不支持数据库 TaskStore 档或工具护栏开关，启用这些组合会被明确拒绝。

## See also

- [自定义 REST 入口](custom-rest.md)
- [取消、中断与续接](interrupt-and-resume.md)
- [A2A 入站 API](../api/agent-runtime-python.md)
- [协议、流式与兼容性架构](../architecture/02-agent-runtime-python技术架构.md)
