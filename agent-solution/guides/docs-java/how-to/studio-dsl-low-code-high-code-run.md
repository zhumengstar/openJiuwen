---
title: 低码开发、高码运行 Studio DSL 工作流
description: 将 Studio 导出的 IR 离线拉取为 bundle，并在 Java 应用中装配、执行或暴露为 A2A 服务
audience: ai-coding
status: verified
---

# 低码开发、高码运行 Studio DSL 工作流

「低码开发、高码运行」指在 Studio 中用可视化方式编排工作流并导出 IR，再由 Java 应用在运行时把 IR 装配为 `Workflow` 或 `WorkflowAgent` 并承担依赖、密钥、服务托管与运维边界。该路径不做 DSL 代码生成，也不把 Studio 运行时嵌入业务应用。

## 适用场景 / 不适用场景

| 目标 | 选择本路径 | 不要选择本路径 |
| --- | --- | --- |
| Studio 交付固定拓扑，Java 服务负责发布与治理 | ✅ 使用 `StudioIrSdk` 运行时装配 | ❌ 期待生成一份可手改的 Java 工作流源码 |
| 需要 A2A、生命周期、配置与安全由服务工程统一管理 | ✅ 装配 `WorkflowAgent` 后接入 agent-runtime | ❌ 在 IR 中编写大量业务胶水逻辑 |
| 离线迁移 Studio 导出物 | ✅ 使用 `agent-core-ext-studio-dsl-fetch` 生成 bundle | ❌ 把 fetch 工具打进业务运行时 classpath |
| 完全自主的开放式推理循环 | ❌ 改用 `ReActAgent` / `DeepAgent` | ❌ 用固定工作流模拟自主循环 |

业务应用依赖 `com.openjiuwen:agent-core-ext-studio-dsl`；离线拉取使用独立的 `com.openjiuwen:agent-core-ext-studio-dsl-fetch` 工具。配套依赖见[兼容性与依赖坐标](../compatibility.md)。

## 最小装配契约

最小闭环是：Studio 导出 `export.jsonl` → fetch 生成 bundle → Java 装配模型映射与 Workflow → 直接调用或接入 runtime。

```java
import com.openjiuwen.core.workflow.Workflow;
import com.openjiuwen.studio.dsl.ir.IrAssembleResult;
import com.openjiuwen.studio.dsl.ir.IrModelMapping;
import com.openjiuwen.studio.dsl.ir.StudioIrSdk;

import java.nio.file.Path;
import java.util.Set;

Path bundleDir = Path.of("/absolute/path/to/bundle");
String mainIr = "ir/<metadata.id>.json";

IrModelMapping overlay = IrModelMapping.filledPlaceholders(
        Set.of("<ir-model-name>"),
        "https://<openai-compatible-endpoint>",
        System.getenv("LLM_API_KEY"),
        "OpenAI");

IrAssembleResult assembled =
        StudioIrSdk.loadFromBundleResult(bundleDir, mainIr, overlay);
Workflow workflow = assembled.workflow();
```

bundle 结构固定为：

```text
bundle/
  manifest.json
  model-mapping.json
  ir/<metadata.id>.json
```

`manifest.json` 负责 `irPathToLocal` 与子工作流映射，不作为主 IR 路径传入；主入口始终是 `bundleDir + "ir/<metadata.id>.json"`。`model-mapping.json` 初始只含占位信息，密钥必须由应用通过环境变量、配置中心或内存 overlay 注入，不能写入 IR、bundle 或仓库。

## 能力点逐个展开

### 1. 离线拉取 IR bundle

在独立工具工程的 POM 中声明 `com.openjiuwen:agent-core-ext-studio-dsl-fetch` 依赖，使用配套发布版本。fetch 输入是 Studio 导出的 JSONL 与 OBS/MinIO 只读凭证；在该工具工程目录执行：

```bash
mvn exec:java \
  -Dexec.mainClass=com.openjiuwen.studio.dsl.fetch.cli.FetchCli \
  -Dexec.args="--export export.jsonl --bundle-dir ./bundle --endpoint https://obs.example.com --bucket real-bucket --access-key ${OBS_ACCESS_KEY} --secret-key ${OBS_SECRET_KEY}"
```

成功标志是日志输出 `Fetched <n> IR object(s) → ... bundle via S3CompatibleObjectStore` 且 `BUILD SUCCESS`。本地联调可用 `--obs-root /path/to/obs-mirror` 替代 OBS 参数，但该模式仅用于测试或本地镜像。

要点：

- 默认只读取导出行 `metadata.ir_path`；加 `--release` 时只读取 `release_version.ir_path`，两者不会互相回落。
- `<metadata.id>` 是工作流主入口 ID，不要用顶层 `resource_id` 推断。
- 子工作流不在本次导出中时 fetch 只写 warning，执行到该节点才会在运行时报错。
- 不要直接执行 fetch 模块打出的 thin jar；它不包含 AWS SDK 依赖。

### 2. 装配 WorkflowAgent 并接入服务托管

如果只需要进程内验证，可以直接调用 `Workflow`。要进入标准服务生命周期，则把 `Workflow` 包装为 `WorkflowAgent`，再由应用声明 `AgentHandler` Bean：

```java
import com.openjiuwen.core.application.workflow.WorkflowAgent;
import com.openjiuwen.core.workflow.Workflow;
import com.openjiuwen.service.adapters.agentcore.agentfw.JiuwenCoreAgentHandler;
import com.openjiuwen.service.spec.spi.AgentHandler;
import com.openjiuwen.studio.dsl.ir.IrAssembleResult;
import com.openjiuwen.studio.dsl.ir.StudioIrSdk;

Workflow workflow = assembled.workflow();
WorkflowAgent agent = StudioIrSdk.toWorkflowAgent(
        workflow, "<metadata.id>", "workflow description");
AgentHandler handler = new JiuwenCoreAgentHandler(agent);
```

直接调用时，先把模型映射写入公开 `AgentSession` 的 global state，再创建公开
`WorkflowSession` 执行：

```java
import com.openjiuwen.core.session.AgentSession;
import com.openjiuwen.core.session.WorkflowSession;
import com.openjiuwen.core.workflow.WorkflowOutput;
import com.openjiuwen.studio.dsl.ir.IrAssembleResult;

import java.util.Map;
import java.util.UUID;

AgentSession agentSession =
        AgentSession.createAgentSession("studio-ir-" + UUID.randomUUID(), null, null);
assembled.modelMapping().applyToAgentSession(agentSession);
WorkflowSession session = agentSession.createWorkflowSession();

WorkflowOutput output = assembled.workflow().invoke(
        Map.of("userFields", Map.of("query", "hello", "user", "user-001")),
        session,
        null);
```

A2A 服务化路径中，模型映射必须在 Agent session 创建之后、Workflow session 创建之前应用。
`JiuwenCoreAgentHandler` 不自动读取 `IrAssembleResult`。应用可继承该 Handler，启用请求级 session，
再在 `runnerSession` 返回前应用映射；用这个子类替换上面的基础 Handler：

```java
import com.openjiuwen.core.application.workflow.WorkflowAgent;
import com.openjiuwen.core.session.AgentSessionApi;
import com.openjiuwen.service.adapters.agentcore.agentfw.JiuwenCoreAgentHandler;
import com.openjiuwen.service.spec.dto.ServeRequest;
import com.openjiuwen.studio.dsl.ir.IrModelMapping;

public final class WorkflowModelHandler extends JiuwenCoreAgentHandler {
    private final IrModelMapping mapping;

    public WorkflowModelHandler(WorkflowAgent agent, IrModelMapping mapping) {
        super(agent);
        this.mapping = mapping;
    }

    @Override
    protected boolean useRequestScopedSession(ServeRequest request) {
        return true;
    }

    @Override
    protected Object runnerSession(ServeRequest request) {
        AgentSessionApi session = (AgentSessionApi) super.runnerSession(request);
        mapping.applyToAgentSession(session);
        return session;
    }
}
```

`WorkflowModelHandler` 是应用自定义类，不是框架内置类型。

### 3. 处理模型映射

模型映射的作用是把 IR 中的 `modelName` 解析为 endpoint、apiKey 和 client provider：

```java
import com.openjiuwen.studio.dsl.ir.IrModelMapping;

import java.util.Set;

IrModelMapping overlay = IrModelMapping.filledPlaceholders(
        Set.of("<ir-model-name>"),
        "https://<openai-compatible-endpoint>",
        System.getenv("LLM_API_KEY"),
        "OpenAI");
```

要点：

- `<ir-model-name>` 必须与 IR / `model-mapping.json` 中的模型 ID 完全一致。
- bundle 内映射先加载，`hostOverlay` 再覆盖同 ID 条目；不同 ID 会保留。
- endpoint、apiKey 或模型映射缺失时装配或执行会抛 `IR_MODEL_MAPPING_MISSING`。
- `toSessionModelMap()` 只返回内层模型表；直接把它作为 `updateState` 根对象是错误用法。

### 4. 运行子工作流

IR 中的 `jiuwen.workflowComposite` 通过 `reference.path` 引用子工作流。`loadFromBundleResult` 会读取 `manifest.json` 的路径映射，并在首次调用时懒装配子图，因此主图启动不会立即展开全部子工作流。

要点：

- bundle 必须同时包含父 IR 与被引用的子 IR。
- fetch 的 warning 只是提示导出缺失；运行到缺失子图时会得到 `IR_SUBWORKFLOW_MISSING`。
- 父图可并行调用多个子工作流，并在后续节点汇合结果。
- 子工作流深度由装配上下文控制，默认最大深度为 8。

### 5. 接入会话状态存储

Studio DSL 节点可能使用 conversation variables。独立进程冒烟可显式安装内存实现：

```java
import com.openjiuwen.studio.dsl.store.ConversationValsStores;

ConversationValsStores.setDefault(ConversationValsStores.memoryStore());
```

运行在 agent-runtime 服务中且容器提供 `RuntimeRedisClient` 时，应安装 Redis 访问：

```java
import com.openjiuwen.service.spec.spi.RuntimeRedisClient;
import com.openjiuwen.studio.dsl.config.StudioDslRedisAccess;

StudioDslRedisAccess.install(redisClient);
```

内存实现只用于单进程测试；多副本生产服务不要依赖它共享会话状态。

### 6. 使用横切配置与观测

`IrAssembleResult.crossCutting()` 暴露 IR 装配期抽取的横切配置，例如流式输出与 I/O trace 级别。宿主应读取该对象驱动 runtime 的流式调用和日志桥，而不是在业务代码中重新解析 IR 的 `configs`。

要点：

- `isStreamOut` 会反映为端流式输出配置。
- `nodeConfigs()` 是脱敏后的节点配置投影，可用于排障，不要当作可回写 IR 的配置来源。
- `ioLogLevel` 只有在请求 `StreamMode.TRACE` 时才生效，详见下一节。

#### 节点 I/O 与 TRACE 流模式

`agent-core-java` 只在 `streamModes == null` 或包含 `StreamMode.TRACE` 时创建 Workflow `Tracer`；`Workflow.invoke(...)` 默认是 OUTPUT-only，不把 TRACE 节点 I/O 交付给调用方，也不保证 Workflow 根 / 组件 span 完整。需要把观测作为契约时，改用 `Workflow.stream(..., modes)`，或让 runtime 的 `executeAgentStreaming` 收到含 TRACE 的 modes。

`IrCrossCuttingIoTrace.ensureTraceModes` 只在 IR 的 `ioLogLevel` 非 OFF 时补上 TRACE。若 IR 没有开 I/O 日志、但需要 OTel span，调用方必须自己把 `StreamMode.TRACE` 加入 modes，不要依赖该方法：

```java
import com.openjiuwen.core.session.stream.StreamMode;
import com.openjiuwen.core.workflow.WorkflowChunk;
import com.openjiuwen.studio.dsl.ir.IrCrossCuttingIoTrace;
import com.openjiuwen.studio.dsl.ir.StudioDslIoTraceAppLog;

import java.util.Iterator;
import java.util.List;

List<StreamMode> modes = IrCrossCuttingIoTrace.ensureTraceModes(
        assembled.crossCutting(), List.of(StreamMode.OUTPUT));
Iterator<WorkflowChunk> stream =
        assembled.workflow().stream(inputs, session, null, modes);
while (stream.hasNext()) {
    WorkflowChunk chunk = stream.next();
    StudioDslIoTraceAppLog.emit(chunk, assembled.crossCutting());
}
```

应用日志桥使用固定 logger `com.openjiuwen.studio.dsl.io`，按 INFO 输出 `[studio-dsl][ioLog] ...`，包含 `componentId`、`invokeId`、`inputs`、`outputs`，便于在 host.log / `docker logs` 中检索。runtime 的流式入口可直接包装成 `Iterator<Object>`，在应用自定义的 `JiuwenCoreAgentHandler` 子类中覆写：

```java
@Override
protected Iterator<Object> executeAgentStreaming(
        Map<String, Object> inputs, Object session, List<StreamMode> streamModes) {
    List<StreamMode> modes =
            IrCrossCuttingIoTrace.ensureTraceModes(crossCutting, streamModes);
    Iterator<Object> source = super.executeAgentStreaming(inputs, session, modes);
    return StudioDslIoTraceAppLog.loggingIterator(source, crossCutting);
}
```

> ⚠️ TRACE chunk 属于诊断数据，不要在业务路径里把 `StudioDslIoTraceAppLog` 的输出当作结果来源；业务结果仍取 OUTPUT / 端流式 chunk。

#### 接入 OTel 链路追踪（tracerotel）

`agent-core-java` 自带 `com.openjiuwen.extensions.tracerotel`，把 core Tracer 的 Agent / Workflow 事件转换为 OTel span。宿主在装配根初始化一次 provider 并注册 handler；注册后新建的每个 `Tracer` 都会自动加载 handler：

```java
import com.openjiuwen.core.session.tracer.TracerHandlerRegistry;
import com.openjiuwen.extensions.tracerotel.OtelAgentHandler;
import com.openjiuwen.extensions.tracerotel.OtelTracerConfig;
import com.openjiuwen.extensions.tracerotel.OtelTracerSetup;
import com.openjiuwen.extensions.tracerotel.OtelWorkflowHandler;
import io.opentelemetry.api.trace.Tracer;

OtelTracerConfig otelConfig = OtelTracerConfig.builder()
        .exporterType("otlp")
        .exporterEndpoint("http://otel-collector:4317")
        .protocol("grpc")          // grpc→4317；http→4318，自动补 /v1/traces
        .serviceName("studio-dsl-service")
        .sampleRate(0.2)
        .redactionEnabled(true)
        .maxAttrLength(4096)
        .build();

Tracer otelTracer = OtelTracerSetup.initOtelTracer(otelConfig);
TracerHandlerRegistry.registerHandler("otel_agent", new OtelAgentHandler(otelTracer, otelConfig));
TracerHandlerRegistry.registerHandler("otel_workflow", new OtelWorkflowHandler(otelTracer, otelConfig));
```

注册名可自定义，但不能与内置的 `tracer_agent` / `tracer_workflow` 重名；必须在本进程第一次执行 Agent / Workflow 前完成注册。调试时把 `exporterType` 改为 `console` 即可在日志中看到 span。

服务化场景优先使用 agent-runtime 的 OTel 自动装配（`openjiuwen.service.otel.enabled=true`）；本节示例适用于独立装配或没有 runtime 中间件的进程，同一进程不要再用自动装配初始化第二套 provider / handler。

span 语义：

- Workflow 顶层、组件、子工作流按 `invoke_id` / `parent_node_id` 构成父子树，属性使用 `openjiuwen.workflow.*`；`openjiuwen.trace.id` 关联 core Tracer 的 UUID，便于和应用日志对齐。
- 组件类型含 `LLM` / `IntentDetection` / `Questioner` 时记为 CLIENT span，`gen_ai.operation.name="chat"`，附带 `gen_ai.request.model`、prompt / completion 与 token 用量；含 `Tool` 时记为 INTERNAL span，`gen_ai.operation.name="execute_tool"`；其余组件为 INTERNAL span。
- `GraphInterrupt` 只标记 `interrupted`，不置 OTel ERROR；`BaseError` 和其他异常置 ERROR，并写入 `openjiuwen.error`。
- `redactionEnabled=true` 时 prompt / completion 以 SHA-256 摘要上报，`maxAttrLength` 负责截断普通字符串属性。生产环境不要为了「看得全」关掉脱敏或无限放大属性长度。

Workflow 维度 span 依赖已初始化并收到 TRACE 的 Workflow `Tracer`，因此必须满足上一节的 TRACE 条件：仅用 `Workflow.invoke` 不保证产生 Workflow 根 / 组件 span（Agent 级 `Tracer` 可能另行产生 LLM / Tool span）；`ensureTraceModes` 只在 IR `ioLogLevel` 非 OFF 时补 TRACE。IR 未开 I/O 日志但需要完整 span 时，显式加 `StreamMode.TRACE`。

生命周期：

- `OtelTracerSetup.initOtelTracer` 在 otlp 模式使用 BatchSpanProcessor，并注册一次性 JVM shutdown hook；长驻服务保持 provider，不要在请求线程里关闭。
- 停机前或测试断言前调用 `OtelTracerSetup.forceFlushOtelTracer()` 排空待导出 span；应用主动停止时调用 `OtelTracerSetup.shutdownOtelTracer()`，它会 flush 再关闭，并在 collector 不可达时按上限等待，不会无限挂起。
- 同一 JVM 只初始化一次；不要绕过 `OtelTracerSetup` 自行 `GlobalOpenTelemetry.set()`，否则 span processor 与脱敏策略会和框架脱节。

### 7. 使用沙箱执行 Python code 节点

IR 中 Python code 组件的 `configs.exec_env` 决定执行环境：`local` 走本地 subprocess / inprocess，`sandbox` 交给 `agent-core-java` 的 `SysOperation(SANDBOX)` + `SandboxCodeOperation`。`agent-core-ext-studio-dsl` 内置桥接执行器，并强依赖 `agent-core-ext-sandbox`，因此既能用内置 `aio` / `jiuwenbox` provider，也能 `connect` 已启动的外部沙箱。

最小配置是设置沙箱地址；第一个 `exec_env=sandbox` 节点会隐式安装执行器：

```bash
SECURITY_SANDBOX_SERVER=http://sandbox:8321
SECURITY_SANDBOX_TYPE=jiuwenbox   # 连 jiuwenbox 服务时用 jiuwenbox；默认为 aio
```

需要确定性启动或非环境变量配置时，显式安装：

```java
import com.openjiuwen.core.sysop.config.ContainerScope;
import com.openjiuwen.studio.dsl.python.SandboxPythonCodeExecutors;
import com.openjiuwen.studio.dsl.python.SandboxSettings;

SandboxSettings settings = SandboxSettings.builder()
        .server("http://sandbox:8321")
        .sandboxType("jiuwenbox")
        .containerScope(ContainerScope.CUSTOM)
        .timeoutSeconds(300)
        .idleTtlSeconds(600)
        .build();
SandboxPythonCodeExecutors.install(settings);

// 或只按环境变量安装一次
SandboxPythonCodeExecutors.installFromEnvironment();
```

`PythonCodeRunners.setSandboxExecutor(...)` 优先级高于自动安装；`SandboxPythonCodeExecutors.disableAutoInstall()` 可关闭隐式安装（测试或手工接线），`STUDIO_DSL_SANDBOX_AUTO=false` 等价。

隔离与路由：

- 默认 `custom` 隔离，`customId` 取代码节点的 `tenantId`，每个租户一个沙箱容器；`tenantId` 为空时该请求回落 `system` 共享容器。
- `STUDIO_DSL_SANDBOX_CUSTOM_ID` 固定后所有租户共用一个容器，仅建议单租户部署。
- `SECURITY_SANDBOX_SCOPE=session` 在安装期直接报错，不要使用。

`connect` 外部沙箱（沙箱已在别处启动，只借用执行能力）：

```java
SandboxSettings settings = SandboxSettings.builder()
        .server("http://external-sandbox:9000")
        .sandboxType("my-sandbox")
        .launcherType("connect")
        .containerScope(ContainerScope.SYSTEM)
        .extraParams(Map.of("sandbox_id", "sb-123"))
        .build();
SandboxPythonCodeExecutors.install(settings);
```

`connect` 不创建、不删除沙箱，`sandbox_id` 必须由 `extraParams` 显式提供；connector 通过 ServiceLoader 发现，需保证对应 `SandboxConnectorFactory` 在 classpath 上。

#### 沙箱二次开发（接入新沙箱类型）

内置 `aio` / `jiuwenbox` 和已有 connector 都不满足时，不需要改 studio-dsl，也不需要直接实现 core 的 shell / fs / code Provider；实现 `agent-core-ext-sandbox` 的连接器 SPI 即可。最小实现只需 `exec`：

```java
import com.openjiuwen.agents.sandbox.spi.Capability;
import com.openjiuwen.agents.sandbox.spi.CommandOutput;
import com.openjiuwen.agents.sandbox.spi.CommandSpec;
import com.openjiuwen.agents.sandbox.spi.ConnectSpec;
import com.openjiuwen.agents.sandbox.spi.SandboxConnector;
import com.openjiuwen.agents.sandbox.spi.SandboxConnectorFactory;

import java.util.Set;
import java.util.concurrent.CompletableFuture;

public final class MySandboxConnectorFactory implements SandboxConnectorFactory {
    @Override
    public String sandboxType() {
        return "my-sandbox";                 // 仅允许 [a-z0-9-]
    }

    @Override
    public void validate(ConnectSpec spec) {
        spec.requireString("endpoint");      // 只校验配置，不发起网络请求
    }

    @Override
    public SandboxConnector create(ConnectSpec spec) {
        return new MySandboxConnector(spec.requireString("endpoint"));
    }
}

final class MySandboxConnector implements SandboxConnector {
    private final String endpoint;

    MySandboxConnector(String endpoint) {
        this.endpoint = endpoint;
    }

    @Override
    public Set<Capability> capabilities() {
        return Set.of();                     // 不声明原生能力，文件/代码由框架用 shell 补齐
    }

    @Override
    public CompletableFuture<CommandOutput> exec(CommandSpec spec) {
        // 调用沙箱 API 执行 spec.command()，把 cwd/env/timeoutSeconds 一并传给沙箱
        return CompletableFuture.failedFuture(
                new UnsupportedOperationException("Implement the external sandbox API call"));
    }
}
```

还需要：

1. 在 `META-INF/services/com.openjiuwen.agents.sandbox.spi.SandboxConnectorFactory` 声明工厂类。
2. 启动时注册 connector。`SandboxPythonCodeExecutors.install(...)` 会调用 `ExternalSandboxes.registerAll()`；若只使用 core `SysOperation`，需自行调用一次。
3. 按「connect 外部沙箱」配置 `launcherType=connect`、`sandboxType=my-sandbox`，并在 `extraParams` 中提供 `sandbox_id` 与 connector 自己的连接参数（如 `endpoint`）。

连接器约定：

- connector 被同一沙箱的 shell / fs / code 三个 Provider 共享，必须线程安全。
- `capabilities()` 必须如实声明；声明了但调用失败不会降级到 shell 补齐。
- 命令非零退出码通过 `CommandOutput.exitCode` 返回，不算异常；框架级失败抛 `SandboxConnectorException`，`Kind` 取 `BAD_REQUEST` / `UNAUTHORIZED` / `SANDBOX_NOT_RUNNING` / `TIMEOUT` / `UNAVAILABLE` / `UNSUPPORTED`。
- 不声明文件能力时，shell 补齐依赖沙箱镜像提供 `sh`、`base64`、`mkdir`、`dirname`、GNU `find`，以及 `python3` / `node` / `bash`（可用 `extra_params.interpreters` 覆盖）。

连接器中的 `exec` 需接入实际沙箱 API；该骨架在未实现时明确失败。完整注册与实现义务见[外部沙箱连接器 SPI](../spi/infrastructure.md#外部沙箱连接器-spi)，宿主执行器选择见[Studio DSL SPI](../spi/studio-dsl.md)。

配置项（环境变量优先，其次 `studio.dsl.sandbox.*` 系统属性）：

| 语义 | 环境变量 | 系统属性 | 默认 |
| --- | --- | --- | --- |
| 沙箱地址 | `SECURITY_SANDBOX_SERVER` | `studio.dsl.sandbox.server` | 空（不启用） |
| 沙箱类型 | `SECURITY_SANDBOX_TYPE` | `studio.dsl.sandbox.type` | `aio` |
| 隔离范围 | `SECURITY_SANDBOX_SCOPE` | `studio.dsl.sandbox.scope` | `custom` |
| 网关/执行超时（秒） | `SECURITY_SANDBOX_TIMEOUT` | `studio.dsl.sandbox.timeout-seconds` | `300` |
| 空闲回收（秒） | `SECURITY_SANDBOX_IDLE_TTL` | `studio.dsl.sandbox.idle-ttl-seconds` | `600` |
| 隔离前缀 | `STUDIO_DSL_SANDBOX_PREFIX` | `studio.dsl.sandbox.prefix` | `studio_dsl` |
| 固定 customId | `STUDIO_DSL_SANDBOX_CUSTOM_ID` | `studio.dsl.sandbox.custom-id` | 空 |
| launcher | `STUDIO_DSL_SANDBOX_LAUNCHER_TYPE` | `studio.dsl.sandbox.launcher-type` | `pre_deploy` |
| launcher 额外参数（JSON） | `STUDIO_DSL_SANDBOX_EXTRA_PARAMS` | `studio.dsl.sandbox.extra-params` | 空 |
| 网关鉴权头（JSON） | `STUDIO_DSL_SANDBOX_AUTH_HEADERS` | `studio.dsl.sandbox.auth-headers` | 空 |
| 自动安装 | `STUDIO_DSL_SANDBOX_AUTO` | `studio.dsl.sandbox.auto` | `true` |

安全与错误语义：

- 沙箱模式只传 `envWhitelist` 命中的环境变量，并剔除名字含 `SECRET` / `TOKEN` / `KEY` 的键；`inheritEnv=true` 不生效。不要指望宿主环境变量能整体带进沙箱。
- 未配置沙箱地址时默认 fail-closed：`exec_env=sandbox` 的节点直接失败，不会静默回退本地执行。只有显式设置 `studio.dsl.sandbox.strict=false` 或 `ALLOW_LOCAL_CODE_EXEC=true` 才会回退本地，生产环境不要开启。
- 执行失败统一映射为 `NodeCauseCode`：网关超时或沙箱 `exitCode=124` → `PYTHON_TIMEOUT`；非零退出 → `PYTHON_NON_ZERO`；网关返回码非 0、stdout 非 JSON、调用被打断 → `PYTHON_IO`；沙箱模式未安装执行器 → `NODE_CONFIG_INVALID`。按错误码区分「用户代码失败」和「基础设施失败」。
- 沙箱容器由 core 网关按 `idleTtlSeconds` 回收；模块不注册 JVM shutdown hook，需要立即释放时可调用 `com.openjiuwen.core.sysop.sandbox.SandboxGatewayClient.release(isolationKey, "delete")`。

宿主应在 IR 的代码节点设置 `exec_env=sandbox` 并完成执行器装配。环境变量只提供连接设置，不会自动把 `exec_env=local` 的节点改成沙箱执行。

## 配置项参考

### fetch CLI

- **--export**：Studio 导出的 JSONL 文件路径。必填。
- **--bundle-dir**：输出 bundle 根目录。必填。
- **--endpoint**：OBS/MinIO 的 S3 兼容 endpoint。OBS 模式必填，或通过 `FETCH_OBS_ENDPOINT` 提供。
- **--bucket**：真实对象存储桶名。OBS 模式必填，或通过 `FETCH_OBS_BUCKET` 提供。
- **--access-key / --secret-key**：只读对象存储凭证。OBS 模式必填，或通过 `FETCH_OBS_ACCESS_KEY` / `FETCH_OBS_SECRET_KEY` 提供。
- **--region**：S3 region。可选，默认 `us-east-1`，也可用 `FETCH_OBS_REGION`。
- **--release**：只使用 `release_version.ir_path`。可选；默认只使用 `metadata.ir_path`。
- **--obs-root**：本地对象存储镜像根目录。仅联调使用，不能与 OBS 参数混用。

### Java 运行时

- **agent-core-ext-studio-dsl**：业务运行时依赖，提供 `StudioIrSdk` 与节点执行 SDK。
- **agent-core-ext-sandbox**：`agent-core-ext-studio-dsl` 的传递依赖，提供沙箱 connector / `connect` launcher；业务应用无需单独声明，但自定义外部沙箱 connector 需由应用提供实现。
- **agent-core-ext-studio-dsl-fetch**：仅运维 / 迁移期使用，不进入业务应用运行时 classpath。
- **LLM_API_KEY**：示例约定的模型密钥环境变量。应用可改用配置中心或 Spring 属性，但不要写入源码或 IR。
- **LLM_BASE_URL / LLM_MODEL / LLM_PROVIDER**：示例约定的模型 endpoint、模型名和 provider。生产应用应使用自己的受管配置。
- **SECURITY_SANDBOX_* / STUDIO_DSL_SANDBOX_***：`exec_env=sandbox` 代码节点的沙箱配置，完整列表见「7. 使用沙箱执行 Python code 节点」。
- **OTEL_EXPORTER_OTLP_ENDPOINT / OTEL service 配置**：示例约定；实际以 `OtelTracerConfig` 的显式配置为准，OTel 依赖由 agent-core 传递引入，如应用自行管理版本需与 core 保持一致。

其余 `StudioDslNodeProperties` 属性属于节点执行配置。`subprocess` 只隔离进程，不限制文件、网络或系统权限；执行不受信任的代码应使用具备相应权限隔离的沙箱。

## 坑位与排错

> ⚠️ **把「高码运行」误解为生成 Java 源码**：❌ 期待 IDE 中出现工作流 Java 代码；✅ IR 在运行时装配为对象，拓扑事实来源仍是 Studio IR。

> ⚠️ **把 fetch 模块加入业务依赖**：❌ 业务应用依赖 `agent-core-ext-studio-dsl-fetch`；✅ 迁移机器执行 fetch 生成 bundle，业务运行时只依赖 `agent-core-ext-studio-dsl`。

> ⚠️ **主 IR 路径传错**：❌ 传入 `manifest.json`；✅ 传入 `bundle/ir/<metadata.id>.json`。

> ⚠️ **模型映射不完整**：❌ 只填 endpoint 不填 apiKey 或 client provider；✅ 用 overlay 覆盖所有 IR `modelName`，并保留 bundle 中不同 ID 的映射。

> ⚠️ **A2A 应用映射时机错误**：❌ 只在启动期构造 `WorkflowAgent` 后不再处理映射；✅ 在 Agent session 创建后、Workflow session 创建前调用 `applyToAgentSession`。

> ⚠️ **多副本使用内存 conversation store**：❌ 生产多副本共享状态依赖 `ConversationValsStores.memoryStore()`；✅ 安装 runtime 提供的 Redis client。

> ⚠️ **沙箱节点未配置却期待本地兜底**：❌ 设了 `exec_env=sandbox` 但没配 `SECURITY_SANDBOX_SERVER`，或反过来打开 `ALLOW_LOCAL_CODE_EXEC=true` 让生产流量落回本地；✅ 显式配置沙箱地址并保持 strict 默认值。

> ⚠️ **沙箱环境变量带不过去**：❌ 依赖 `inheritEnv=true` 把宿主机密钥整体传进沙箱；✅ 把需要的非敏感变量列入 `envWhitelist`，敏感键会被主动剔除。

> ⚠️ **只在 invoke 路径找 span**：❌ 用 `Workflow.invoke` 执行后抱怨没有完整的 Workflow span / 节点 I/O；✅ 使用 `Workflow.stream` 或 runtime 流式入口，并在 modes 中包含 `StreamMode.TRACE`。

常见错误：

| 错误码 / 现象 | 处理 |
| --- | --- |
| `FETCH_IR_PATH_MISSING` | 检查导出行是否包含所选 `ir_path` 字段；确认是否需要 `--release` |
| `FETCH_WORKFLOW_ID_CONFLICT` | 不同 `metadata.id` 被净化成同名文件，检查导出内容并联系 Studio 修正 |
| `IR_SUBWORKFLOW_MISSING` | 检查 `manifest.json` 是否包含子工作流映射，并重新导出 / fetch |
| `IR_MODEL_MAPPING_MISSING` | 检查 IR `modelName`、bundle `model-mapping.json` 与 overlay |
| `NODE_CONFIG_INVALID`（提到 `SECURITY_SANDBOX_SERVER`） | `exec_env=sandbox` 但未安装执行器；配置沙箱地址或显式调用 `SandboxPythonCodeExecutors.install` |
| `PYTHON_TIMEOUT` | 沙箱网关超时或沙箱返回 `exitCode=124`；检查 `SECURITY_SANDBOX_TIMEOUT`、沙箱负载和代码耗时 |
| `PYTHON_NON_ZERO` | 用户代码非零退出；看节点 stderr，通常是代码异常或依赖缺失 |
| `PYTHON_IO` | 网关返回码非 0、stdout 非 JSON 或调用被打断；按基础设施故障排查 |
| trace 中没有 span / 没有 `[studio-dsl][ioLog]` | 确认走的是 stream 路径且 modes 含 `StreamMode.TRACE`；`ensureTraceModes` 只在 IR `ioLogLevel` 非 OFF 时生效 |
| `NoClassDefFoundError: AwsCredentials` | 不要执行 fetch thin jar；使用 Maven exec 或自行组装完整运行环境 |

## 端到端校验

1. **fetch 校验**：检查 `bundle/manifest.json`、`bundle/model-mapping.json` 和 `bundle/ir/<id>.json` 均存在；读取 manifest warnings，确认子工作流没有缺失。
2. **装配校验**：调用 `StudioIrSdk.loadFromBundleResult`，确认 `workflow()` 非空，并记录 `workflowId`、模型表和流式配置。
3. **直接执行校验**：按本页调用 `assembled.workflow().invoke(...)`，确认返回输出符合主 IR 的 End 节点定义。
4. **子工作流校验**：准备包含父图与两个并行子图的 bundle，确认子图都执行、结果正确汇合且 End 输出符合预期。
5. **A2A 校验**：使用自定义 Handler 启动服务，读取 `/.well-known/agent-card.json`，再发起 A2A 流式请求；确认任务进入执行态并完成，输出与直接执行一致。
6. **安全校验**：确认源码、bundle 和日志中没有明文 API Key；执行不受信任的 Python 代码时验证沙箱的文件、网络与进程权限。
7. **沙箱校验**：准备可达的沙箱服务，设置 `SECURITY_SANDBOX_SERVER` 后执行含 `exec_env=sandbox` 的 code 节点；确认输出正确、日志出现 `studio-dsl sandbox executor installed`，并确认网关侧按租户创建 / 复用了容器。同时验证沙箱不可用时节点明确失败，不回退本地执行。
8. **OTel 校验**：用 console exporter 或测试 exporter 跑一次带 `StreamMode.TRACE` 的流式调用，确认 Workflow 根 span、组件 span 与 LLM/Tool 子 span 的父子关系和 `openjiuwen.*` / `gen_ai.*` 属性；模拟 `GraphInterrupt` 与异常分支，确认状态区分正确；停机前 `forceFlushOtelTracer()` 后检查 span 已导出。

## API 锚点

- 装配入口：`com.openjiuwen.studio.dsl.ir.StudioIrSdk`
- 装配结果：`com.openjiuwen.studio.dsl.ir.IrAssembleResult`
- 装配上下文：`com.openjiuwen.studio.dsl.ir.IrAssembleContext`
- 模型映射：`com.openjiuwen.studio.dsl.ir.IrModelMapping`
- 横切配置：`com.openjiuwen.studio.dsl.ir.IrCrossCuttingConfig`
- 节点执行上下文：`com.openjiuwen.studio.dsl.exec.NodeBuildContext`
- 节点执行属性：`com.openjiuwen.studio.dsl.config.StudioDslNodeProperties`
- Redis 访问：`com.openjiuwen.studio.dsl.config.StudioDslRedisAccess`
- 会话值存储：`com.openjiuwen.studio.dsl.store.ConversationValsStores`
- I/O trace 桥接：`com.openjiuwen.studio.dsl.ir.IrCrossCuttingIoTrace`、`com.openjiuwen.studio.dsl.ir.StudioDslIoTraceAppLog`
- 沙箱设置与安装：`com.openjiuwen.studio.dsl.python.SandboxSettings`、`com.openjiuwen.studio.dsl.python.SandboxPythonCodeExecutors`
- 沙箱核心：`com.openjiuwen.core.sysop.SysOperation`、`com.openjiuwen.core.sysop.config.SandboxGatewayConfig`、`com.openjiuwen.core.sysop.config.SandboxLauncherConfig`
- 沙箱连接器 SPI：`com.openjiuwen.agents.sandbox.spi.SandboxConnectorFactory`、`com.openjiuwen.agents.sandbox.spi.SandboxConnector`、`com.openjiuwen.agents.sandbox.registry.ExternalSandboxes`
- OTel 配置与初始化：`com.openjiuwen.extensions.tracerotel.OtelTracerConfig`、`com.openjiuwen.extensions.tracerotel.OtelTracerSetup`
- OTel Handler：`com.openjiuwen.extensions.tracerotel.OtelAgentHandler`、`com.openjiuwen.extensions.tracerotel.OtelWorkflowHandler`
- Tracer Handler 注册：`com.openjiuwen.core.session.tracer.TracerHandlerRegistry`
- Workflow 与 Agent：`com.openjiuwen.core.workflow.Workflow`、`com.openjiuwen.core.application.workflow.WorkflowAgent`
- Runtime Handler：`com.openjiuwen.service.adapters.agentcore.agentfw.JiuwenCoreAgentHandler`

## See also

- [WorkflowAgent](workflow-agent.md)
- [A2A](a2a.md)
- [配置驱动 Agent](config-driven-agent.md)
- [Sandbox 沙箱](sandbox.md)
- [外部沙箱连接器 SPI](../spi/infrastructure.md#外部沙箱连接器-spi)
- [观测](observability.md)
