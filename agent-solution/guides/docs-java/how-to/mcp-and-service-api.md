---
title: 为 Java Agent 接入 MCP 与 RESTful API Tool
description: 在 agent-core-java 中选择 MCP Tool 或 RESTful API Tool，并明确参数、认证、超时和响应边界
audience: both
status: verified
---

# 为 Java Agent 接入 MCP 与 RESTful API Tool

MCP Tool 适合复用 MCP Server 暴露的工具和资源，RESTful API Tool 适合把一个 HTTP API 描述成 core Tool；二者都属于 Agent 语义层能力，出站认证和网络策略仍由宿主负责。

## 适用场景 / 不适用场景

| 需求 | 选择 |
| --- | --- |
| 对接已有 MCP Server，动态发现工具 | `McpClient` / `McpClientFactory` |
| 对固定 HTTP API 定义 URL、方法和参数映射 | `RestfulApi` / `RestfulApiCard` |
| 需要统一企业认证、代理和审计 | 在 runtime/solution 层提供认证和网络适配，不把凭证写入 Tool schema |

## 最小完整示例

```java
McpClient client = McpClientFactory.create(serverConfig);
client.connect();
List<Object> tools = client.listTools();
Object result = client.callTool("search", Map.of("query", query));
client.disconnect();
```

`RestfulApi` 通过 `RestfulApiCard` 描述固定接口；完整字段以该 Card 的公开 getter/setter 为准，不要用一个任意 `Map` 替代 Card 的参数契约。

## 能力点逐个展开

### MCP 客户端生命周期

`com.openjiuwen.core.foundation.tool.mcp.McpClient` 提供 connect/disconnect、listTools、listResources、readResource、callTool 和 getToolInfo。实现可使用 Stdio、SSE、Streamable HTTP 等 provider；连接失败、超时和关闭必须进入应用的资源管理路径。
接入新的 MCP transport 时实现 `McpClientProvider`，提供稳定 `typeName()` 和
`create(McpServerConfig)`，再使用 `ServiceLoader` 服务描述文件，或在首次
`McpClientFactory.create(...)` 前调用 `McpClientFactory.register(...)`。第三方 SDK 类型不得泄漏进 Agent Tool 契约。

如果 transport 本身不变，只需要在 runtime 宿主统一增加出站认证、TLS、代理或审计，提供 `AgentCoreMcpClientDecoratorFactory` Bean 包装 core client；不要再实现一套 `McpClientProvider`。远端工具接入采用 MCP 或标准 A2A。

### RESTful API Tool

`com.openjiuwen.core.foundation.tool.service_api.RestfulApi` 继承 core `Tool`，由 `RestfulApiCard` 描述 URL、HTTP 方法、参数位置、超时和响应解析。`ApiParamLocation`、`ApiParamMapper` 和 parser registry 用于把结构化 Tool 输入转换成请求，响应体大小和解析失败应有明确错误处理。

### 认证与安全

不要把 API key 写到 `RestfulApiCard` 示例或源码；使用 runtime 的 `ExternalAuthenticator`、部署 secret 或应用注入的认证层。对 MCP、REST、Sandbox 统一执行目标白名单、TLS 校验、超时和响应大小限制。

## 配置项参考

- **MCP Server 配置**：使用 `McpServerConfig` 声明 server path、transport 和连接选项。
- **REST URL/方法/参数映射**：通过 `RestfulApiCard` 和 `ApiParamMapper` 声明，保持输入 schema 与实际 API 一致。
- **超时和最大响应**：按接口风险设置有限值；不要用“无限等待”掩盖下游不可用。
- **凭证**：只从环境变量、secret provider 或 `ExternalAuthenticator` 获取。

## 坑位与排错

> ⚠️ `McpClient.listTools()`、`callTool()` 和 REST Tool 的结果类型在 core API 中包含 `Object`/集合，这是扩展协议 payload 的边界，不代表可以用任意 `Map` 绕过已有 ToolCard/schema 契约。

正确：先依据工具 schema 校验输入，再调用；对结果按协议类型或明确的业务 DTO 解码。

错误：把下游任意 JSON 直接当作固定 `Map<String, Object>`，或把未经校验的 URL/凭证交给 Tool。

## 端到端校验

1. 对 MCP 连接、发现、调用和断开做离线契约测试。
2. 对 REST Tool 验证 query/path/header/body 参数位置和响应解析。
3. 模拟超时、超大响应、非 2xx、无效 JSON 和 TLS 失败。
4. 检查日志中不会出现认证材料和完整敏感请求体。

## API 锚点

- `com.openjiuwen.core.foundation.tool.mcp.McpClient`
- `com.openjiuwen.core.foundation.tool.mcp.McpClientFactory`
- `com.openjiuwen.core.foundation.tool.mcp.McpClientProvider`
- `com.openjiuwen.core.foundation.tool.mcp.McpServerConfig`
- `com.openjiuwen.core.foundation.tool.service_api.RestfulApi`
- `com.openjiuwen.core.foundation.tool.service_api.RestfulApiCard`
- `com.openjiuwen.core.foundation.tool.service_api.ApiParamLocation`
- `com.openjiuwen.core.foundation.tool.service_api.ApiParamMapper`
- `com.openjiuwen.service.spec.security.ExternalAuthenticator`
- `com.openjiuwen.service.adapters.agentcore.external.AgentCoreMcpClientDecoratorFactory`

## See also

- [Tool 定义与注册](tools.md)
- [安全与外部调用](security.md)
- [Sandbox 沙箱](sandbox.md)
- [基础设施 SPI](../spi/infrastructure.md)
