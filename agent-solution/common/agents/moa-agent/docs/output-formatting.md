# 输出语义与前端报文定制

业务事件与最终前端报文分开处理。业务使用点提供结构化内容，协议出口统一格式化：

```text
业务 Rail / ServiceLeadOutCoordinator
  → OutputEvent(type, fields)
  → EventEmitters → OutputSchema(custom, index, payload)
  → 现有运行时 A2A DataPart
  → MoaCustomRestAdapter 解包、可见性过滤
  → FrontendResponseFormatter
  → HTTP body / SSE data
```

`OutputEvent` 保存稳定的语义类型及内容、data、交互字段，并对嵌套数据做快照。
`EventEmitters` 和本地 Skill 事件转发统一调用 `OutputEvent.toOutputSchema`；使用点无需创建
OutputSchema 或拼接 A2A/HTTP 报文。框架中用于恢复工具中断的 `interaction` OutputSchema
属于执行控制协议，继续由执行流程生成。

## 格式化 SPI

注册 `FrontendResponseFormatter` Bean 可以定制所有 Custom REST 输出，包括正常流、非流式 Task
结果及错误响应。业务自动配置应声明 `before = MoaCustomRestConfiguration.class`。

`Request` 包含已通过可见性过滤的 `OutputEvent`、成功标识、错误说明、默认 SSE 类型、传输 metadata
和 HTTP `Context`。`Response` 指定实际展示的 event/content、完整响应 body 和 SSE 类型。
body 可以使用任意可 JSON 序列化的结构，无需保留 `custom_rsp_data` 外层。
event/content 描述展示信息；业务交互记录在格式化之前独立产生，不读取格式化后的报文。

```java
FrontendResponseFormatter formatter = request -> {
    if (request.output().semantic().is(FrontendEventType.SERVICE_LEAD_OUT)) {
        Object content = request.output().content();
        return new FrontendResponseFormatter.Response("message", content,
                Map.of("event", "message", "content", content), request.sseType());
    }
    return new DefaultFrontendResponseFormatter().format(request);
};
```

默认实现保持现有七字段 envelope 和 `custom_rsp_data`，其 `envelope(request, data)` 方法也可用于
只调整内层事件的业务实现。结构化 content 不强转为字符串；事件扩展数据放在 data 中。
格式化发生在可见性过滤之后，不会因更换格式化器而重新暴露被隐藏的模型输出。

本 SPI 定制 Custom REST 前端出口，不改变原生 A2A 任务状态、DataPart 协议或中断恢复标识。
OutputSchema 是运行时内部传输容器，不作为客户前端协议的扩展点；A2A 仍承载内部语义输出，
因此调用方与被调用方业务处理不依赖前端 event 的命名。原生 A2A 的协议级封装仍由现有运行时负责。
非流式 Task 的内容选择沿用适配器原有行为；格式化 SPI 不额外汇总其全部 artifacts。

## 业务流程中的交互记录

`ConversationInteractionListener` 接收 MOA 的业务对话快照，与 HTTP/A2A 封装无关：

```text
ConversationInteractionRail.beforeInvoke → 用户输入（路由前）
EventEmitters / 本地 Skill 对外转发 → 逐条语义输出
ConversationInteractionRail.afterInvoke → 最终回答兜底
                  ↓
ConversationInteractionPublisher → ConversationInteractionListener
```

每个公开主 Agent 安装交互 Rail，记录用户输入原文、请求 metadata、最新用户消息的
`messageMetadata`，以及确认/澄清问题、逐项任务结果、最终回答、服务带出等语义输出。
内部 think 事件和远端工具中断不作为人机对话保存；显式最终回答已记录时，不重复记录同一返回值。
操作完成通知仍由 `OperationCompletionListener` 承担，不把每条内部操作结果自动当作对外回答。

输出的 `event/content` 来自业务语义；`metadata.moa.output` 保存完整 `OutputEvent`，
同时保留请求及当前应答元数据。任务输出另存 `todoId` 和该任务的 `responseMetadata`，
便于业务读取远端携带的数据。所有记录对嵌套内容做不可变快照，监听器异常不影响其他监听器或输出。
记录不包含最终 HTTP body、A2A part、传输分片标记或协议适配失败，亦不表示客户端已确认接收。
仅在 runtime 内转发、未进入当前 MOA 业务流程的远端流式片段不在此记录范围内。

业务通过 `interaction.semanticOutput()` 读取服务带出语义，从
`output.data().get("serviceLeadOut")` 获取关联信息和下游服务的 `declineResponse`。
即使前端将其显示成 message、卡片或自定义格式，历史判断仍使用原始语义数据。
Custom REST 适配器和 `FrontendResponseFormatter` 只负责报文展示，不重复发布交互。

## 原生 Handler 与轮次关联

MOA 直接使用 runtime 的 `JiuwenCoreAgentExtHandler`，不提供 Handler 子类、装饰器或替换 Handler 的
BeanPostProcessor。Custom REST、原生 Query 和 A2A 进入同一业务记录链路。
主 Agent 与子 Skill 的原生工具中断由 Core TaskLoop 完成本轮返回，MOA 不安装自定义 `EventHandler`。
部署须使用包含结构化中断轮次完成修复的 Core 构建；本轮返回中断不表示业务任务已完成，后续输入继续通过 checkpoint 恢复。
部署需开启 `openjiuwen.service.agentcore.request-context.enabled=true`，由 runtime 提供原始请求快照。

每次用户输入生成独立 requestId，同一输入下的多个输出共享 requestId，按 sequence 排序。
用户确认或补充形成新轮次，即使回复文本相同也不合并。runtime 的远端工具结果回调沿用原轮次，
不重复保存原用户输入。checkpoint 只保存轮次身份和序号；监听器与完整历史不进入 checkpoint。
本地子 Skill 不继承父交互上下文，仅在其输出转发给父请求时记录，避免内部执行被当作新用户输入。

业务可通过监听器按 Agent、租户、用户和会话保留有界顺序列表，无需额外索引或存储 SPI。
拒绝路由只扫描紧邻上一输入轮次，读取最后一条有效带出；缺少本轮输入、上一轮无带出或已过期时
继续普通路由，不向更早轮次回溯。业务可在监听器中自行扩展历史文件持久化。

后续协议级报文观察和 A2A TextPart/DataPart 格式定制应由 agent-runtime 提供独立扩展点。
本次不增加 OutputEvent/OutputSchema 到原生 A2A 报文的转换 SPI。

## A2A SPI 提供前的临时事件名映射

业务无需注册 `FrontendResponseFormatter`，框架默认实现负责 Custom REST 外层封装。
`ServiceLeadOutCoordinator` 在输出时使用 `toOutputSchema(index, "message")` 重载，将 payload 的
event 设置为 message，并用 `moa.semanticType` 保留 service_lead_out 语义。content 为空时用展示项的
hint/title 生成文字，并把同一文案记录进带出上下文。其他事件沿用原来名称。

此重载保留原 data；它只更改事件名称，不选择 TextPart/DataPart，也不隐藏 token、declineResponse。
由于映射发生在 OutputSchema 层，原生 A2A DataPart 的 payload 和 Custom REST 内层都会改变；
A2A 协议封装类型、状态流转和中断恢复不变。`OutputEvent.semantic()` 恢复原始语义事件，
交互记录的 `moa.output` 保存恢复后的快照，实际报文仍保存 message。
业务的交互历史记录因此无需依赖前端事件名。
agent-runtime 正式 SPI 落地后，可将映射迁回协议出口，移除调用点的临时 eventName 参数。

## A2A 展示事件与终态结果

当前前端的文字展示入口为 `artifactUpdate.artifact.parts[].data.payload.content`。
框架 `RequestRoutingPolicy` 返回 REPLY 时，路由轨道显式发布一次 `final_answer_chunk`：

```json
{
  "data": {
    "type": "custom",
    "index": 0,
    "payload": {
      "event": "final_answer_chunk",
      "content": "当前请求已处理。"
    }
  }
}
```

直接回复跳过模型调用，不会触发 `ThinkingEventRail.afterModelCall`，因此不能依靠模型终答轨道
补发这条展示事件。此规则属于框架 REPLY 契约，不依赖 demo 中的否定识别或业务文案。
`custom_rest` 将同一事件解包为 `custom_rsp_data.event/content`。应答元数据仍通过完成态的
`_agentcore_response_metadata` 导出，不混入展示 payload。

展示事件和原生终答同时存在：展示事件面向前端，终答保留给远端调用结果提取及任务汇总。
终答可能是 TextPart，也可能是包含 `deep_agent_result.output` 的 DataPart，当前前端不把它作为文字展示入口。
不能为了减少显示次数而删除远端原始终答或响应元数据。

| 观察到的事件 | 含义与前端处理 |
| --- | --- |
| 远端 custom/final_answer_chunk 与同正文 TextPart | 同一正文的展示事件与机器终答；聊天区域展示前者 |
| `agentEvent.type=status`、正文 completed | 远端执行完成状态；更新状态，不显示为聊天正文 |
| custom/todo_end、data.result | L1 规划任务的状态及结果快照；更新任务卡，不重复展示 data.result |
| custom/message、moa.semanticType=service_lead_out | L1 单独生成的后续服务建议；展示 payload.content |

如果还需减少线上传输的冗余，应在展示投影层区分来源和语义。Runtime 的 `RemoteProjectionHook`
可以隐藏投影而保持原始聚合 Task 不变；应在确认同一来源任务已有展示事件时再隐藏重复的终答投影，
避免丢掉只提供终答的下游内容。L1 的最终回答与 L2 的透传正文也需要明确展示责任，不能仅凭文字相同
跨任务、跨轮次全局去重。本次仅补齐 REPLY 展示事件，未改远端投影或任务状态事件。
