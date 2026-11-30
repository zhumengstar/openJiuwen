---
title: Sandbox 沙箱：远程代码执行客户端
description: 用 openjiuwen.service.external.sandbox 声明式启用沙箱，经 AgentCoreSandboxClientFactory 获取带治理能力的 SandboxClient，执行代码并下载产物；暴露方式（Tool / Rail / 直接调用）由业务选择
audience: ai-coding
status: verified
snippets:
  - snippets/sandbox.yml
---

# Sandbox 沙箱：远程代码执行客户端

Sandbox 为 Agent 提供远程代码执行环境：在沙箱内运行 Python 等脚本、渲染图表、
下载产物文件。与 checkpointer / Redis / 长期记忆不同，沙箱**不属于
`openjiuwen.service.middleware.*` 配置域**——它走 `openjiuwen.service.external.*`
外部服务配置域，由运行时按 `enabled` 条件装配客户端工厂：

- **能力面**：core `SandboxClient`（`com.openjiuwen.core.sysop.sandbox`）提供原子能力
  ——`code().executeCode(...)` 执行代码、`fs().downloadFile(...)` 下载文件，
  不绑定任何 Agent 类型；
- **配置/工厂面**：`AgentCoreSandboxClientFactory`（agent-runtime-java）解析
  `external.sandbox.*` 并构造带超时/重试/熔断/审计治理的 client；
- **业务面**：你注入工厂、拿 client，并选择如何暴露给 Agent（Tool / Rail / 直接调用）。

## 适用场景 / 不适用场景

| | 说明 |
| --- | --- |
| ✅ 适用 | Agent 需要执行不可信/动态生成的代码（数据分析、图表渲染、文件处理） |
| ✅ 适用 | 需要把执行产物（PNG / CSV 等）下载回本地或 workspace |
| ✅ 适用 | 多类型 Agent 共用沙箱——client 与 ReActAgent / DeepAgent / WorkflowAgent 无关 |
| ❌ 不适用 | 没有可用沙箱服务（`service-url` 指向的 jiuwenbox 服务需独立部署） |
| ❌ 不适用 | 期望框架自动把沙箱注册成 Agent 工具——框架只交付工厂与 client，暴露方式由你实现 |

**能力状态：**

| 能力 | 状态 | 说明 |
| --- | --- | --- |
| 声明式启用（`enabled` 条件装配工厂） | ✅ 已交付（runtime jar） | `enabled=false` 时工厂 Bean 不存在 |
| `SandboxClient` 代码执行 / 文件下载 | ✅ 已交付（core jar） | 经 jiuwenbox provider 实现 |
| 沙箱工具/Rail 封装 | 🔧 业务自实现 | 本节 Runtime 工厂返回 client；按「能力点 3」封装，或使用后文 Core SysOperation 路径 |

## 最小完整示例

**配置增量 + 工厂注入两段式**：在任一 agent 服务工程（装配机制见
[配置驱动 Agent](config-driven-agent.md)）的 `application.yml` 中并入
**[snippets/sandbox.yml](../snippets/sandbox.yml)** 的 `external.sandbox` 块，
然后在装配代码中经 `ObjectProvider` 取工厂：

| 工件 | 操作 | 目标位置 |
| --- | --- | --- |
| `sandbox.yml` | 合并 | `src/main/resources/application.yml`；按环境替换端点和凭据引用 |
| `AgentCoreSandboxClientFactory` 注入代码 | 新增或合并 | `service/` 的 Handler/组合根；enabled=false 时必须容忍工厂缺失 |

```java
// enabled=false 时 provider 为空——沙箱是可选项，代码必须容忍工厂缺失
@Bean
AgentHandler agentHandler(ObjectProvider<AgentCoreSandboxClientFactory> sandboxFactoryProvider) {
    ReActAgent agent = /* 构造与 configure，见各 agent 类型指南 */;

    sandboxFactoryProvider.ifAvailable(factory -> {
        SandboxClient sandbox = factory.create("default");   // 按 server-id 选取
        // 包装为工具注册到 agent（见能力点 3）
    });

    return new JiuwenCoreAgentHandler(agent);
}
```

Maven 依赖同「配置驱动 Agent」（`agent-service-adapters-agentcore`，版本对照见
[版本兼容与依赖坐标](../compatibility.md)）——工厂自动装配随该模块引入，无需额外依赖。

## 能力点逐个展开

### 1. 声明式启用与条件装配

- 工厂 Bean 仅在 `openjiuwen.service.external.sandbox.enabled=true` 时由自动配置创建；
  `enabled` 缺省/false 时 Bean 不存在——因此注入点必须用 `ObjectProvider` 而非直接注入。
- 自动配置带 `@ConditionalOnMissingBean`：声明自己的
  `AgentCoreSandboxClientFactory` Bean 即可整体替换默认实现。
- `enabled=true` 时 `servers` 必须非空（启动期校验，见「坑位与排错」）。
- 一律走工厂拿 client：工厂注入超时/重试/熔断/审计等治理能力，绕过工厂
  直接构造的裸 client 不含这些能力（原则见
  [MCP / RESTful API Tool 指南](mcp-and-service-api.md)）。

### 2. SandboxClient：执行代码与下载文件

```java
// 执行代码：参数为 (code, language, timeoutSeconds, environment, options)
ExecuteCodeResult r = sandbox.code().executeCode(code, "python", timeoutSeconds, null, null);

// 下载文件：参数为 (sourcePath, localPath, overwrite, createParentDirs,
//                  preservePermissions, chunkSize, options)
DownloadFileResult d = sandbox.fs().downloadFile(remotePath, localPath, true, true, false, 65536, null);
```

- `factory.create()` 使用默认配置的 server；`factory.create(serverId)` 按
  `servers[].server-id` 显式选取。
- client 是普通 Java 对象，不以任何 Agent 类型为前提；共享前必须确认隔离范围。
  仅在明确允许共享沙箱且客户端未绑定某个会话隔离键时共享，不能据此跨会话复用 SESSION 级操作实例。

### 3. 暴露给 Agent 的三条路径（按场景自选）

| 路径 | 做法 | 适用场景 |
| --- | --- | --- |
| 注册为 Tool | 将沙箱调用封装为工具方法（匹配 `LocalFunction` 签名），两步注册进 Agent（注册机制见 [Tool 指南](tools.md)） | Agent 推理时自主决定何时执行代码 |
| 挂 Rail | 实现 rail，在 Agent 推理流程的固定钩子点自动触发沙箱调用 | 每轮固定动作（如报告生成前自动渲染图表） |
| 业务直接调用 | 业务代码直接调 `sandbox.code().executeCode(...)`，结果作为输入传给 Agent | 沙箱是内部辅助能力，不暴露给 LLM |

> 以上 Runtime client 调用路径的 Tool/Rail 由宿主装配；
> 三条路径可组合（如 Tool 为主、Rail 做兜底校验）。

### 4. 直接使用 SysOperation 的 SESSION 隔离

直接使用 `com.openjiuwen.core.sysop.SysOperation` 且选择 SESSION 级沙箱隔离时，
`{session_id}` 从实际执行线程的 `LoggingUtils.getSessionId()` 解析。
只设置 `SessionContextHolder` 不足以确定沙箱隔离键。自行调度线程时，应在执行操作的线程上
绑定日志会话 ID，并在 `finally` 中恢复原值；线程池任务不能依赖提交线程的上下文自动传递。

```java
import com.openjiuwen.core.common.logging.LoggingUtils;

String previousSessionId = LoggingUtils.getSessionId();
try {
    LoggingUtils.setSessionId(sessionId);
    // 在本线程创建并调用本会话的 SysOperation 操作实例。
} finally {
    LoggingUtils.setSessionId(previousSessionId);
}
```

操作实例会缓存已解析隔离键的 gateway client。首次调用后仅切换线程会话 ID，不能使同一个
操作实例自动重新绑定；按会话或调用创建和持有操作实例，避免将绑定对象放入全局缓存。
若应用继续把执行转交其他线程，应在那个线程完成绑定、调用及恢复。

### 5. 接入已有沙箱产品

需要把已有沙箱服务接到 Core 的 Shell、文件和代码操作时，引入
`com.openjiuwen:agent-core-ext-sandbox`，实现 `SandboxConnectorFactory` 与 `SandboxConnector`。
在启动期调用 `com.openjiuwen.agents.sandbox.registry.ExternalSandboxes.register(factory)`，
或在插件 JAR 中声明 ServiceLoader 并调用 `registerAll()`，再选择 `connect` launcher 和自己注册的 sandbox type。
这是接入已有环境的连接器；注册本身不会申请或部署远端环境。

此路径与上面的 Runtime `external.sandbox` 客户端工厂各有装配责任。
Core `SysOperation` 可以把操作暴露为工具；Runtime 工厂返回的裸 `SandboxClient` 仍需宿主选择工具封装。
连接器共享、能力声明及失败契约见 [基础设施 SPI](../spi/infrastructure.md)。

## 配置项参考

- **openjiuwen.service.external.sandbox.enabled**：默认 `false`；`true` 才装配工厂 Bean。
- **openjiuwen.service.external.sandbox.timeout-ms**：单次调用超时（毫秒），默认 30000，必须 > 0。
- **openjiuwen.service.external.sandbox.servers[]**：沙箱服务端点清单，`enabled=true` 时必填。
  - **server-id**：端点标识，`factory.create(serverId)` 按它选取。
  - **service-url**：沙箱服务地址（jiuwenbox 服务需独立部署）。
  - **sandbox-type**：默认 `jiuwenbox`，不能为空。
  - **launcher-type**：默认 `pre_deploy`。
  - **on-stop**：默认 `delete`。
  - **root-path**：默认 `.`。
  - **idle-ttl-seconds**：空闲回收 TTL（秒），可选。

## 坑位与排错

> ⚠️ **`enabled=true` 但 `servers` 为空**：启动期抛
> `IllegalArgumentException: Sandbox servers must not be empty when sandbox is
> enabled`。修复：补齐 `servers` 清单或关闭 `enabled`。

> ⚠️ **`sandbox-type` 配成空串**：启动期抛
> `IllegalArgumentException: Sandbox sandbox-type must not be blank`。
> 不配置时默认 `jiuwenbox`，不要显式置空。

> ⚠️ **`timeout-ms` 配成 0 或负数**：配置绑定期抛 `IllegalArgumentException`
> （值必须 > 0）。

> ⚠️ **直接 `@Autowired` 工厂而 `enabled=false`**：容器中没有该 Bean，启动失败。
> 必须用 `ObjectProvider<AgentCoreSandboxClientFactory>` 注入并判空。

> ⚠️ **绕过工厂直接构造 client**：裸 client 不含超时/重试/熔断/审计治理能力，
> 生产环境不要这样做（见 [安全与外部调用](security.md)）。

## 端到端校验

1. 准备可达的沙箱服务（jiuwenbox，默认 `http://127.0.0.1:8321`），将其地址配入
   `service-url`。
2. 启动应用，确认启动日志无 sandbox 装配异常（`servers` 空、`sandbox-type` 空等
   会在启动期直接暴露）。
3. 通过你封装的路径（Tool/Rail/业务调用）执行一次代码：
   `executeCode("print('hello')", "python", 30, null, null)`，
   断言返回的 `ExecuteCodeResult` 标准输出含 `hello`。
4. 如启用了文件产物：执行生成文件的脚本后用 `fs().downloadFile(...)` 拉回本地，
   断言文件存在且内容完整。
5. SESSION 隔离下让两个会话依次复用执行线程，使用各自操作实例，断言沙箱和文件互不串用，
   并确认成功、失败和取消后日志会话 ID 都恢复；另验证应用缓存不会复用其他会话的绑定 client。

## API 锚点

- 客户端工厂：`com.openjiuwen.service.adapters.agentcore.external.AgentCoreSandboxClientFactory`（`create()` / `create(serverId)`）
- 配置绑定：`com.openjiuwen.service.adapters.agentcore.external.AgentCoreExternalProperties`（前缀 `openjiuwen.service.external`）
- 沙箱客户端：`com.openjiuwen.core.sysop.sandbox.SandboxClient`（`code()` / `fs()`）
- 结果类型：`com.openjiuwen.core.sysop.result.ExecuteCodeResult` / `DownloadFileResult`
- 完整片段：[../snippets/sandbox.yml](../snippets/sandbox.yml)（本工程自有）

## See also

- [安全与外部调用](security.md)：外部服务的认证、TLS 和凭证边界
- [Tool 指南](tools.md)：工具两步注册机制
- [中间件配置](middleware.md)：checkpointer / Redis / 长期记忆（`middleware.*` 配置域，与沙箱分属两处）
- [配置驱动 Agent](config-driven-agent.md)：agent 构造/注册与 handler 装配的三层职责
- [版本兼容与依赖坐标](../compatibility.md)：artifact 版本基线与坐标速查
