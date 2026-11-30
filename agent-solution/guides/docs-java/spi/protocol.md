---
title: Java 协议外观 SPI
description: 用 CustomRestProtocolAdapter 兼容既有 REST、JSON、错误信封和 SSE，同时保留 runtime 的执行与 Task 语义
audience: both
---

# Java 协议外观 SPI

协议外观 SPI 用于兼容企业已有 URL、请求/响应 JSON、鉴权上下文、错误信封或 SSE 表达。它不改变 Agent 执行引擎，不接管 runtime 的 Task 状态机。

## 扩展对象

Java 的公开入口是 `com.openjiuwen.service.app.custom.rest.CustomRestProtocolAdapter`，由
`agent-service-app-custom-rest` 提供。不要为改 URL/JSON 去实现新的 `AgentHandler`。

adapter 负责：

- 将宿主请求映射为 runtime 公开请求模型；
- 将非流式结果、流式 chunk 和公开失败描述映射为宿主协议；
- 保留 conversation/task/tenant 等必要关联；
- 明确断连和取消如何传播；
- 对敏感 header、token 和错误详情做最小暴露。

## 注册与分层

协议 adapter 位于 `service/` 下，通过 Spring Bean 和 `custom-rest.query-path` 装配。它可以依赖 runtime spec，但不能进入 `agent/` 包，也不能直接调用模型、Tool 或第三方 Agent SDK。完整接线见 [自定义 REST](../how-to/custom-rest.md)。

## 专属契约测试

除 [通用契约矩阵](contract-testing.md) 外，至少覆盖：

| 场景 | 断言 |
| --- | --- |
| 请求映射 | 文本、会话、用户、租户和 metadata 不丢失、不越权 |
| 非流式 | 成功结果和公开错误能稳定映射 |
| 流式 | chunk 顺序、终态、断连和取消语义正确 |
| 重复请求 | 幂等键或 task 标识按宿主协议处理 |
| 敏感信息 | 凭据不进入响应、日志或业务 DTO |
| Wire | 直接用原始 HTTP/SSE 客户端验收，不只调用 adapter 方法 |

## API 锚点

- `com.openjiuwen.service.app.custom.rest.CustomRestProtocolAdapter`
- `com.openjiuwen.service.spec.dto.ServeRequest`
- `com.openjiuwen.service.spec.dto.QueryResponse`
- `com.openjiuwen.service.spec.dto.QueryChunk`
- `com.openjiuwen.service.spec.dto.AgentFailureDescriptor`

## See also

- [自定义 REST](../how-to/custom-rest.md)
- [AgentHandler SPI](agent-handler.md)
- [契约测试](contract-testing.md)
- [runtime-ext API](../api/runtime-ext.md)
