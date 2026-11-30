---
title: RestChannel SPI 二开指导
description: 在复用 runtime 执行、Task 和生命周期的前提下，自定义业务 REST 与 SSE 外观。
audience: both
status: verified
snippets: ../snippets/rest_custom_channel.py
---

# RestChannel SPI 二开指导

`RestChannel` 只负责自定义 REST 的外观：URL 参数、请求字段、执行上下文、JSON/SSE 事件和错误信封。它不调用模型、不维护 Task、不处理生命周期，也不构造 A2A 事件。

标准 Agent 发现与 Task API 使用 A2A；只有调用方已有固定业务协议时才实现本 SPI。

先按 [SPI 二次开发](../quick-start/extend-openjiuwen.md)确认默认通道和配置无法满足，再选择本扩展点；URL、JSON 或 SSE 的小差异不应演变成第二套执行链。

## 当前 Runtime 契约

| 方法 | 输入与输出 | 实现义务 |
|---|---|---|
| `name` | 通道标识 | 提供稳定的通道名称 |
| `parse_request` | HTTP body、path、header、query -> 通道内部结构 | 区分非法 JSON、缺字段、媒体类型和业务校验失败 |
| `build_context` | 通道内部结构 -> `ServeRequest` | 映射会话、租户和 trace，不把认证信息写入用户消息 |
| `format_event` | `QueryChunk` -> JSON/SSE data 或空 | 保留事件顺序、终答、中断和错误语义 |
| `format_error` | 执行前异常 -> 错误信封 | 提供稳定 code、message、trace，不泄漏调用栈或敏感信息 |
| `format_response` | `SyncOutcome` -> 同步响应 | 投影结果、Task 状态、会话和错误，不另做业务执行 |

完整类型签名以 `agent_runtime.adapters.inbound.rest.channel.RestChannel` 为准。

## 装配方式

```python
from agent_runtime.bootstrap.rest_app import create_rest_app

# CustomChannel 是应用实现；handler 与两个 store 由宿主提供。

app = create_rest_app(
    handler,
    channel=CustomChannel(),
    session_store=session_store,
    task_store=task_store,
)
```

省略 `channel` 时 runtime 使用默认的 `MobileBankChannel`；只有自定义业务协议时才需要显式传入自己的通道。A2A 与 REST 共存时要共享 orchestrator 和 TaskStore，Channel 不应维护第二份状态。

使用默认通道时，路径为 `/v1/{project_id}/agents/{agent_id}/conversations/{conversation_id}`，请求体从 `input.query` 或 `custom_data.inputs.query` 读取用户问题，`stream` 默认是 `true`。路径中的 `agent_id` 和 `conversation_id` 是必需字段。

默认通道还读取 body 的 `trace_id`、`traceid`、`x-trace-id`、`x-request-id`，以及请求头的 `x-user-id`、`cust-userid`；追踪字段优先使用 body 值。自定义 `RestChannel` 可以定义不同的字段映射，但必须在自己的契约测试中明确记录。

[`rest_custom_channel.py`](../snippets/rest_custom_channel.py) 应**新增或替换**为工程的 `service/protocol/channel.py`，再按业务协议补全；完整协议闭环见 [REST 示例](../examples/rest/README.md)。

## 契约测试

1. 合法与非法 body、path、header、query 映射。
2. 流式事件顺序、媒体类型、换行和正常关闭语义的原始字节；runtime 不发送 `[DONE]` 哨兵帧。
3. 同步成功、中断、失败和取消的 `SyncOutcome` 投影。
4. 错误信封脱敏，状态码与业务 code 一致。
5. 客户端断开后停止消费并释放上游执行。
6. 与 A2A 共存时 Task、会话和续接状态一致。

## API 锚点

- `agent_runtime.adapters.inbound.rest.channel.RestChannel` / `SyncOutcome`
- `agent_runtime.bootstrap.rest_app.create_rest_app`
- `agent_runtime.domain.context.ServeRequest`
- `agent_runtime.domain.result.QueryChunk`

## See also

- [自定义 REST 指南](../how-to/custom-rest.md)
- [SPI 二次开发七步法](../quick-start/extend-openjiuwen.md)
- [通用契约测试矩阵](contract-testing.md)
- [已有 Agent 的服务化发布与对外集成](../quick-start/publish-agent-service.md)
- [A2A 指南](../how-to/a2a.md)
- [agent-runtime API](../api/agent-runtime-python.md)
