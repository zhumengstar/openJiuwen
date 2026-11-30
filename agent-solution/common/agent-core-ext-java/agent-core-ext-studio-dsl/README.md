# agent-core-ext-studio-dsl

Studio 低码 DSL 的节点执行 SDK（FEAT-031）：提供 21 种 `jiuwen.*` + 3 种 `EI.*` 节点（合计 24），行为与 Python Studio `workflow_node` 1:1；失败码可区分。类库，非独立应用。

**§4 正路（运行时装对象）**：`com.openjiuwen.studio.dsl.ir.StudioIrSdk` 按 Python `IRConverter` 语义把 OBS/本地 **IR JSON**（`components`/`connections`）装配为可执行 `Workflow`。IR 离线拉取见兄弟模块 `agent-core-ext-studio-dsl-fetch`。**不做** DSL 旁路 codegen。

**§7 控制器 IR → `AgentGroupConfig`**：`StudioIrSdk.loadAgentGroup*` 从控制器 IR（`configs.agents` 嵌套子 Agent）递归装配 §5 可消费的组配置闭包（启动期配置面，不创建运行时实例），见下文「控制器 IR → AgentGroupConfig」一节。

手写 `new Flow*Node` 挂 `Workflow` 仍可用；HTTP 入口、边调度由宿主承接。

## IR → Workflow（对齐 IRConverter）

```java
import com.openjiuwen.core.workflow.Workflow;
import com.openjiuwen.studio.dsl.ir.IrAssembleResult;
import com.openjiuwen.studio.dsl.ir.StudioIrSdk;

// 本地 IR 文件 / 字符串（如 test_llm_flow_ir.json）
Workflow flow = StudioIrSdk.loadWorkflowJson(irJson);
// 或同时拿到横切配置对象（I/O 日志级别 / 流式开关 / Python 横切）
IrAssembleResult packed = StudioIrSdk.loadResultJson(irJson);
Workflow flowWithCc = packed.workflow();
var crossCutting = packed.crossCutting(); // 宿主可据此驱动 Tracer / Workflow.stream()
// 或 bundle（fetch 工具产出）
Workflow flow2 = StudioIrSdk.loadFromBundle(bundleDir, "ir/<id>.json");
// FEAT-002
var agent = StudioIrSdk.toWorkflowAgent(flow, "wf-id", "desc");
```

横切：`IrCrossCuttingAssembler` 从 IR `configs` / 节点 `configs` 抽出 `IrCrossCuttingConfig`；装配期用其驱动 end 流式（`isStreamOut` → `responseMode=streaming`）与 `addStreamConnection`（如 LLM `stream=true`）。Tracer I/O 日志级别由宿主读配置对象后接 `TracerWorkflowUtils`（本模块不重定义横切语义）。

模型映射（FEAT-031 §4 Path A）：

```java
// bundle：读 model-mapping.json；占位密钥用宿主 overlay 填实
IrAssembleResult r = StudioIrSdk.loadFromBundleResult(
        bundleDir, "ir/wf.json",
        IrModelMapping.filledPlaceholders(Set.of("model-id"), endpoint, apiKey));
var agent = StudioIrSdk.toWorkflowAgent(r.workflow(), "wf-id", "desc");
// 创建 Agent session 后、Workflow session / invoke 前：
// applyToAgentSession 深度合并 llm_extra_configs（保留其它键；model_map 按 id 覆盖）
r.modelMapping().applyToAgentSession(agentSession);
```

A2A demo（`studio-dsl-ir-a2a-bridge-demo`）经 `StudioDslModelMappingHandler` 在 `runnerSession` 内调用 `applyToAgentSession`。

节点经 `StudioSessionModelMaps` 读取 `llm_extra_configs.model_map`（Workflow global 为空时回退 Agent global）；`toSessionModelMap()` 仅是内层表，不要单独当成 `updateState` 根对象。

IR 含 `modelName` 但映射缺失 / endpoint·apiKey 为空 → `IR_MODEL_MAPPING_MISSING`。

#### 环境模型策略（`MODEL_CONFIG_STRATEGY=env`，Python parity）

对齐 Python `agent_runtime/ir_config/model_config.py:EnvVarModelConfigProvider`：置
`MODEL_CONFIG_STRATEGY=env` 后，所有 IR LLM 节点忽略资产级 extension / `model_map` 行，统一使用

| 环境变量 | 说明 | 系统属性（测试用，env 优先） |
|---|---|---|
| `IR_LLM_MODEL_NAME` | 出站 HTTP body `model` | `studio.dsl.ir-llm-model-name` |
| `IR_LLM_API_KEY` | 出站 apiKey | `studio.dsl.ir-llm-api-key` |
| `MODEL_ROUTER_API`（或 `IR_LLM_API_BASE`） | OpenAI 兼容端点 | `studio.dsl.ir-llm-api-base` |
| `IR_LLM_PROVIDER` | client provider（默认 `OpenAI`） | `studio.dsl.ir-llm-provider` |

`MODEL_CONFIG_STRATEGY` 也可用系统属性 `studio.dsl.model-config-strategy`（env 优先）。
**不设该策略时行为不变**（asset id → `model_map` 的 `model_name`，缺省回退 asset id）。
用户在网关侧只认部署模型名（如 `deepseek-v4.1-flash`）而不认 Studio 资产 UUID 时，必须开启此策略，
否则意图识别工作流的首个 LLM 调用即失败（HTTP 4xx：unknown model）。

### IAM / OAUTH 鉴权 hook（FEAT-031 §4.5.3 / L2 §4.4.1）

IR 含 `configs.plugin_dependency.hook_function.plugin_auth` / `mcp_auth` 时，执行期走固定 Java 等价实现（**不**加载 Python 路径）：

- `IamPluginAuth` → 注入 `X-Auth-Token`（或 `auth.target` 指定的 header/query keys）
- `OauthMcpAuth` → 注入 `Authorization: Bearer …`

本地凭证（任选）：环境变量 `STUDIO_DSL_IAM_*` / `STUDIO_DSL_OAUTH_*`，或系统属性 `studio.dsl.auth.iam.*` / `studio.dsl.auth.oauth.*`，或测试用 `AuthCredentialsSource.set*Override`。缺凭证 → `AUTH_HOOK_CONFIG_MISSING`；取证失败 → `AUTH_HOOK_FAILED`。普通已内联 auth/headers 的插件/MCP **不**走 hook。

### 运行保真（golden）

- `IrAssembleTopologySnapshot`：装配后拓扑 / 边 / 流式边 / 横切 / modelNames 快照
- `IrDeclarationFidelity`：对照 IR 声明（节点、连线、横切流式）
- 单测：`IrAssembleFidelityGoldenTest` + `src/test/resources/ir_golden/*.topology.json`（含混合泳道 sentinel）
- 刷新 Java golden：`mvn -pl :agent-core-ext-studio-dsl test -Dtest=IrAssembleFidelityGoldenTest#updateGoldensWhenFlagSet -Dir.golden.update=true`
- 有 Python `IRConverter` 环境时：`tools/dump_ir_assemble_golden.py --ir … --out …` 导出同 schema，人工/CI 与 Java golden diff
- 混合泳道 sentinel 行为：`MixedLaneSentinelAssembleTest`（检测边界 / 接线 / STREAM·TRANSFORM 能力 / 空帧）

子工作流：`reference.path` 经 `childIrLoader` / bundle manifest 解析；图装配用 **`LazySubWorkflowComponent`**（首次 invoke/stream 才 `assemble` 子图，对齐 Python `LazyWorkflow`）。

Loop：从 IR `connections` 注入 body 内边到 `StudioLoopGroupAssembler`。

并行：识别 `parallelBranchId` fork/join，插入 lane-done 屏障并对 join 节点 `waitForAll`（对齐 `ir_parallel_utils`）。同泳道同时有 stream 与非流式终点时，插入 `_lane_sentinel__*`（对齐 Python `_LaneSentinelComponent`）：非流式 → sentinel（batch）→ lane-done（stream）；流式节点直接 stream 到 TRANSFORM lane-done。

## 上手（手写 `new` + `Workflow`）

公开节点在包 `com.openjiuwen.studio.dsl.nodes`（如 `FlowStartNode`、`FlowSetVariableNode`、`FlowMessageNode`…），构造注入配置与协作件，再挂到 core `Workflow`：

```java
import com.openjiuwen.core.workflow.Workflow;
import com.openjiuwen.studio.dsl.exec.WorkflowVariableScope;
import com.openjiuwen.studio.dsl.flowsetvariable.FlowSetVariableConfig;
import com.openjiuwen.studio.dsl.flowstart.FlowStartConfig;
import com.openjiuwen.studio.dsl.nodes.FlowSetVariableNode;
import com.openjiuwen.studio.dsl.nodes.FlowStartNode;

WorkflowVariableScope scope = new WorkflowVariableScope();
FlowStartNode start = new FlowStartNode("start", new FlowStartConfig(Map.of(), "start"));
FlowSetVariableNode sv = new FlowSetVariableNode(
        "sv",
        FlowSetVariableConfig.fromNodeConfigs(
                Map.of("variableMapping", Map.of("greeting", "hello"))),
        scope,
        "demo-wf");

Workflow flow = new Workflow();
flow.setStartComp("start", start, Map.of(), null);
flow.addWorkflowComp("sv", sv, Map.of(), null);
flow.addConnection("start", "sv");
flow.invoke(Map.of("userFields", Map.of()), session, null);
```

全部 24 种节点均为 public `Flow*Node`（包 `com.openjiuwen.studio.dsl.nodes`），可直接 `new` 或 `fromConfigs(...)`；本模块**不再**按 IR 字符串（如 `"jiuwen.start"`）做运行时派发。

## FEAT-002 接入桥接（运行时库）

`com.openjiuwen.studio.dsl.bridge.StudioWorkflowAgentBridge` / `StudioIrSdk.toWorkflowAgent`：把已装配的 core `Workflow` 包成 `WorkflowAgent`，供 `JiuwenCoreAgentHandler` 使用。Handler 构造落在 adapters / 生成工程样板（`GeneratedAgentFactory`），本模块不依赖 `agent-service-adapters-*`。

## 依赖与构建

```xml
<dependency>
    <groupId>com.openjiuwen</groupId>
    <artifactId>agent-core-ext-studio-dsl</artifactId>
    <version>0.1.1</version>
</dependency>
```

Java 17，配套 `agent-core-java` **`0.1.15`**（与父 POM `agent-core-java.version` 一致）。该制品通常需内部 Nexus / 已安装到本地 `.m2`；公网 Maven Central 未必可解析。

```bash
mvn -f common/agent-core-ext-java/pom.xml \
  -pl :agent-core-ext-studio-dsl -am clean test
```

## 装配与测试辅助

- 生产根上下文：`NodeBuildContext.root(workflowExecId, props, python, tools, resolver)`
- 单测线性链：`LinearWorkflowTestSupport.executeLinear(List<ComponentExecutable>, WorkflowVariableScope, ExecInputs)`（非生产 API）
- 单测子流/循环：`AssemblyTestSupport.subWorkflowNode` / `loopNode`（显式 `Flow*Node` 子节点列表）

生产环境按需替换协作实现（示例）：

```java
NodeBuildContext ctx = NodeBuildContext.root(
        workflowExecId,
        props,
        pythonExecutor,
        realTools,
        configs -> AssemblyTestSupport.assembleChild(workflowId, orderedChildren, ctx)); // 宿主应返回 AssembledSub

// 知识检索（全局 wiring；见下方「生产注意事项」）
KnowledgeBaseConfigProviders.setStorageProvider(obsStorage);
KnowledgeBaseConfigProviders.setSecretDecryptor(crypt);
```

### 生产注意事项

**Python 代码节点 — 勿用 `inprocess`**

默认 `StudioDslNodeProperties.localExecMode` 与 Python `LOCAL_CODE_EXEC_MODE` 对齐为 **`inprocess`**（共享系统临时目录、无租户/工作流隔离目录）。L2 D4 明确：**生产环境必须使用 `subprocess`**，或使用下文「沙箱执行」让 `exec_env=sandbox` 的节点走远程沙箱。

```java
StudioDslNodeProperties props = new StudioDslNodeProperties();
props.setLocalExecMode("subprocess"); // 生产必设
props.setPythonWorkdirRoot("/var/studio/python-workdirs"); // 建议按 tenant/workflow 隔离
NodeBuildContext ctx = NodeBuildContext.root("wf", props, null, null, null);
```

**FlowApi / Plugin — `X-Auth-Token`**

当 IR `auth.scope=USER` 且要求 `X-Auth-Token` 时，Java 与 Python 均会回落到占位值 `defaultUser|0`（常量 `FlowApiEngine.PYTHON_PARITY_AUTH_TOKEN_PLACEHOLDER`），**仅供开发/单测**。生产必须在 invoke 前通过 session 工作流参数注入真实令牌：

```java
// session 侧设置 runtime_auth_headers → apiId 或 "default" → header map
session.updateState(Map.of(
    "runtime_auth_headers",
    Map.of("default", Map.of("X-Auth-Token", realUserId + "|" + realTenantId))));
```

已注入的 `X-Auth-Token` 不会被占位值覆盖。

**知识检索 — 全局 Provider 与多租户**

`KnowledgeBaseConfigProviders` 为 **JVM 级静态** wiring（与 Python `set_kb_provider` 一致），**不能**按 `NodeBuildContext` 实例隔离。多租户宿主应：(1) 在 `KnowledgeBaseConfigProvider` 内按请求上下文路由；(2) 或节点 inline `kbConfig`；(3) 或进程/ClassLoader 隔离。

- `setProvider(null)` → 重置为 `ObsKnowledgeBaseConfigProvider`
- `setStorageProvider(null)` → 清除 storage（未配置时 `storage()` 抛错）
- 单测重置：`KnowledgeBaseConfigProviders.resetToDefaults()`

## 沙箱执行（agent-core-java sandbox）

`exec_env=sandbox` 的代码节点通过 agent-core-java 的 `SysOperation(SANDBOX)` +
`SandboxCodeOperation` 执行。模块内置桥接执行器，配置 `SECURITY_SANDBOX_SERVER` 后即可使用，
无需宿主编写 `PythonCodeExecutor`。

### 配置

环境变量优先，其次同名系统属性（`studio.dsl.sandbox.*`），最后默认值：

| 语义 | 环境变量 | 系统属性 | 默认 |
|---|---|---|---|
| 沙箱地址 | `SECURITY_SANDBOX_SERVER` | `studio.dsl.sandbox.server` | 空（不启用） |
| 沙箱类型 | `SECURITY_SANDBOX_TYPE` | `studio.dsl.sandbox.type` | `aio` |
| 隔离范围 | `SECURITY_SANDBOX_SCOPE` | `studio.dsl.sandbox.scope` | `custom` |
| 网关/执行超时（秒） | `SECURITY_SANDBOX_TIMEOUT` | `studio.dsl.sandbox.timeout-seconds` | 300 |
| 空闲回收（秒） | `SECURITY_SANDBOX_IDLE_TTL` | `studio.dsl.sandbox.idle-ttl-seconds` | 600 |
| 隔离前缀 | `STUDIO_DSL_SANDBOX_PREFIX` | `studio.dsl.sandbox.prefix` | `studio_dsl` |
| 固定 customId | `STUDIO_DSL_SANDBOX_CUSTOM_ID` | `studio.dsl.sandbox.custom-id` | 空 |
| launcher | `STUDIO_DSL_SANDBOX_LAUNCHER_TYPE` | `studio.dsl.sandbox.launcher-type` | `pre_deploy` |
| launcher 额外参数（JSON） | `STUDIO_DSL_SANDBOX_EXTRA_PARAMS` | `studio.dsl.sandbox.extra-params` | 空 |
| 网关鉴权头（JSON） | `STUDIO_DSL_SANDBOX_AUTH_HEADERS` | `studio.dsl.sandbox.auth-headers` | 空 |
| 自动安装 | `STUDIO_DSL_SANDBOX_AUTO` | `studio.dsl.sandbox.auto` | `true` |

`SECURITY_SANDBOX_SCOPE=session` 会在安装期直接报错（core 当前 SESSION 隔离不可靠），
请使用 `system` 或 `custom`。

### 隔离

- 默认 `custom`，`customId` 取代码节点的 `tenantId`；每个租户一个沙箱容器。
- `tenantId` 为空时该请求回落 `system` 共享容器。
- 设置 `STUDIO_DSL_SANDBOX_CUSTOM_ID` 后所有租户共用一个容器（仅建议单租户部署使用）。

### 显式 API

```java
SandboxSettings settings = SandboxSettings.builder()
        .server("http://sandbox:8321")
        .sandboxType("jiuwenbox")
        .containerScope(ContainerScope.CUSTOM)
        .timeoutSeconds(300)
        .idleTtlSeconds(600)
        .build();
SandboxPythonCodeExecutors.install(settings);

// 或仅安装一次环境配置：
SandboxPythonCodeExecutors.installFromEnvironment();
```

显式 `PythonCodeRunners.setSandboxExecutor(executor)` 仍然有效且优先级最高。
`SandboxPythonCodeExecutors.disableAutoInstall()` 可关闭隐式安装（测试或手工接线场景）。

### 外部沙箱（connect）

模块依赖 `agent-core-ext-sandbox`，安装时会调用 `ExternalSandboxes.registerAll()` 发现
classpath 上的 `SandboxConnectorFactory`。使用已启动的外部沙箱：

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

`connect` 模式不会创建或删除沙箱，`sandbox_id` 必须由 `extraParams` 显式提供；
`container_scope=session` 会被拒绝。

### 安全与生命周期

- 沙箱模式只传 `envWhitelist` 命中的环境变量，且剔除 `SECRET`/`TOKEN`/`KEY` 等敏感键；
  `inheritEnv=true` 不生效。
- 未配置沙箱时保持 fail-closed：`exec_env=sandbox` 直接报错，不静默本地执行。
- 沙箱容器由 core 网关按 `idleTtlSeconds` 回收，模块不注册 JVM shutdown hook。
  需要主动释放时可直接调用 core：

```java
SandboxGatewayClient.release(isolationKey, "delete");
```

### 错误映射

| 情况 | causeCode |
|---|---|
| 超时 | `PYTHON_TIMEOUT` |
| 非零退出码 | `PYTHON_NON_ZERO` |
| 网关/连接/stdout 解析失败 | `PYTHON_IO` |
| 未配置执行器 | `NODE_CONFIG_INVALID` |

`PYTHON_TIMEOUT` 无论 strict 与否都会抛错；其他错误在 `STUDIO_DSL_SANDBOX_STRICT=false`
时回退本地执行器（现有 `FlowCodeEngine` 语义）。

## 内置节点（24）

| 组 | IR 类型（节选） |
| --- | --- |
| 控制 | `start` / `end` / `branch` / `loop` / `aggregate` / `subWorkflow` / `setVariable` / `exception` |
| 模型 | `LLMComponent` / `intentDetection` / `extractor` / `knowledgeRetrieval` |
| 交互 | `input` / `message` / `card` / `questioner`；`EI.qa`（L2） |
| 外部 | `code`（仅 Python，`main(args)->dict`）/ `plugin` / `mcp` / `agent` / `streamTransform`；`EI.ParamOutput` / `EI.ComplexIntentDetection`（L2） |

FEAT-031 正式 MUST 为 21 种 `jiuwen.*`；3 种 `EI.*` 为 L2 扩展验收范围。内置节点在模块内固定注册，不可覆盖；自定义节点 / Java SPI 不在本特性范围。

## 多 Agent 控制器运行时（FEAT-031 §5，包 `multiagent`）

Studio runtime（Python）`jiuwen/multi_agent` 层次化 Agent 组（1 主 + N 子 + 1 控制 Agent）的 Java 承载，落在本模块 `com.openjiuwen.studio.dsl.multiagent`。不提供 Spring 自动装配（D13）；组/成员由调用方经 Java API 构造；状态持久化后端由 FEAT-003 承接（本切片只定义 `AgentGroupState` 结构与 save/restore 契约）。

```java
AgentGroupConfig config = AgentGroupConfig.builder()
        .groupId("g1").groupName("...").description("...")
        .mainAgent(AgentConfig.builder().id("main")
                .factory(cfg -> new MyAgent(cfg))      // 底层 agent（Python member_class(config) 等价）
                .build())
        .agents(List.of(subCfg1, subCfg2))
        .groupSettings(GroupSettings.of(5, 300))       // maxConcurrentAgents, timeout(s)
        .maxAgentCalls(10)
        .build();
HierarchicalAgentGroup group = new HierarchicalAgentGroup(config);
group.start();
Iterator<Object> frames = group.astream(inputs, session);
try {
    while (frames.hasNext()) { /* STREAM 数据帧 / ERROR 帧 */ }
} finally {
    // 正常耗尽会自动清理；提前弃用时显式关闭以停止在途派发（AutoCloseable）
    if (frames instanceof AutoCloseable closeable) {
        closeable.close();
    }
}
AgentGroupState state = group.getState();               // 中断时 astream 内已保存；按 conversationId 落 FEAT-003
// 跨重启恢复：新组实例 group2.start(state)（或同实例重启）→ LIFO 续跑最近中断 Agent
```

关键语义（与 Python oracle 逐行对齐，详见 L2 §3；有意的偏差见下文「有意偏差」清单）：

- **控制循环**：选择 → 派发 → 分类 → 动作；`while calls <= max_agent_calls` + 尾部 `calls > max`（恰好允许 `max + 1` 次调用）；无 finish/interrupt 的脚本会循环到上限并产出「达到最大调用次数上限」错误帧。
- **选择优先级**：handoff 上下文（消费即清除，目标 agent 不会收到）> 中断栈 LIFO > 主 Agent 兜底 > None。
- **中断**：入栈去重 + `calls--`（不消耗计数）；组 astream 收到 INTERRUPT 即保存状态、终止迭代并停止在途派发，并把中断事实投影为一个标准交互帧（`OutputSchema("__interaction__")`，payload 为携带客户端提示的 `InteractionOutput`）——下游 FEAT-002/FEAT-008 表面将其映射为 A2A `INPUT_REQUIRED`，避免任务被静默置为 COMPLETED。
- **循环检测**：仅「立即重复尾子串」（任意长度）；该分支在 execute 循环内不可达（`while calls <= max` 在计数超上限前已退出——Python 同样不可达，代码仅为 parity 保留）；`selectWithCycleCheck` 可独立调用。
- **流式**：每次派发独立 `StreamHandler`（`STREAM_END_FRAME` 哨兵）；帧超时默认 300s，经系统属性/环境变量 `STUDIO_DSL_MULTI_AGENT_STREAM_TIMEOUT_SECONDS` 覆盖（旧键 `STREAM_FRAME_TIMEOUT` 在新键缺省时仍兼容生效）；派发失败会主动停流唤醒消费者（L2 §2.3「future 异常 + 中止」）。
- **历史隔离**：控制 Agent 聚合 `messageContext`，派发前按 `agent_id` 过滤回灌 `runtime_context.agent_workflow_context.workflow_chat_history`；7000 中间消息按 `agent_id` 替换历史段（过滤键为 `answer[0].agent_id`，未标记条目也会被清理，与 oracle 一致）并回写聚合历史。
- **干预钩子**：`runner.addInterventionHandler`（`onSend` 改写，失败仅日志不中断）。
- **失败表面**：细分原因以 `MultiAgentReasonCode` 承载（Python `MULTI_AGENT_*` 103200–103303 + 104008 对齐），抛出的 `BaseError` 统一为 `StatusCode.AGENT_GROUP_EXECUTION_ERROR`(132002) 并附 `reason_code` / `reason_code_value` 参数（D11，不改 core StatusCode）；流式错误帧 payload 另附稳定 `reason` 判别字段（超限=`MAX_AGENT_CALLS_EXCEEDED`、成员派发失败=`AGENT_DISPATCH_FAILED`、成员迭代处理失败=`MESSAGE_PROCESSING_FAILED`，均为无码契约字面量，见枚举注释；成员失败帧另附失败成员 `agentId`，与 `reason` 同层，便于调用方定位成员；RunSpace 泵线程兜底日志带 `MULTI_AGENT_RUN_SPACE_EXECUTION_ERROR [103231]` 前缀）。
- **FEAT-002 接入**：`new JiuwenCoreAgentHandler(new MultiAgentGroupHandlerAdapter(group))`（宿主侧组装）；桥接签名按 L2 §4.10 为 `invoke/stream(Object, AgentSessionApi)`（serve 运行时反射的就是该签名），运行时传入的普通会话会按 conversationId+state 适配为组会话；组经 `BaseGroup.invoke/stream` 呈现为 agent-like，runtime 不感知多 Agent 组。

### 有意偏差

对照 Python oracle 的加固与修正（javadoc 均已标注）：

- **帧超时不阻塞错误帧**：派发任务 join 有 5s 上限，超时即放弃（cancel 泵线程）；超时/异常错误帧先于清理返回（Python 先 yield 错误帧再 await）。
- **stop 后可重启**：`start()` 重开上次 `stop()` 关闭的队列（L2 §3.1 恢复路径）；`stop(false)` 不持有 runner monitor 等待排空（避免泵线程死锁）。
- **count 随快照持久化（对齐 L2 契约，偏差于 oracle）**：`AgentGroupState.saveAgentGroupState`/`toDict` 写入 `current_agent_calls_count`，跨重启恢复保留已消耗预算（Feature §5.2/§5.5.7、L2 §3.7/§4.6/§5.4；oracle `group_state.py` 的保存路径不写该键）；旧快照缺该键时 `fromDict` 回落到 0（向后兼容）。
- **哨兵不进快照**：队列快照跳过 shutdown 哨兵（Python 会把 None 序列化进去并在恢复时崩溃）；恢复时防御性跳过哨兵信封，避免 103201 假派发。
- **修复性偏差**：`force_default_workflow` 初始化 false（Python NameError 潜在 bug）；派发失败主动停流（L2 §2.3）；Message/StreamData 序列化无损（Python 退化为字符串）；handoff_context 在 selectAgent 消费故目标 agent 收不到；`updateMessageContext` 按 oracle 无条件过滤（Java 原实现仅在 agent_id 非空时清理）；成员 `loadState` 失败中止整个恢复（oracle 同样中止）；detail 渲染转义 `$`/`\`（Python 无此问题）。
- **流式泄漏防护**：`astream` 返回的迭代器实现 `AutoCloseable`，INTERRUPT/内部失败/弃用时关闭控制迭代器（停 StreamHandler、有界 join/cancel 在途派发），成员不响应中断时仅泄漏 daemon 泵线程。

边界：节点执行（§3）不在本切片；控制器 IR→`AgentGroupConfig` 装配由 §7 承接（见下文）；成员底层 agent 经 `AgentConfig.factory`（`Function<AgentConfig, MemberAgent>`）由调用方提供。Redis 统一接入见下文「Redis（FEAT-003）」。

## 控制器 IR → AgentGroupConfig（FEAT-031 §7，包 `ir.controller`）

Studio 控制器 IR（`configs.agents` 递归嵌套 + `configs.workflows` 挂载）在**应用启动阶段**装配为 §5 可消费的 `AgentGroupConfig` 配置闭包：只创建配置对象，不创建/启动/恢复运行时实例。入口在 `StudioIrSdk`（复用 §4 门面，不另建 SDK），装配逻辑在 `com.openjiuwen.studio.dsl.ir.controller`。

```java
import com.openjiuwen.studio.dsl.ir.StudioIrSdk;
import com.openjiuwen.studio.dsl.ir.controller.ControllerIrAssembleContext;
import com.openjiuwen.studio.dsl.ir.controller.ControllerIrSource;
import com.openjiuwen.studio.dsl.multiagent.config.AgentGroupConfig;

ControllerIrAssembleContext ctx = ControllerIrAssembleContext.builder()
        .irSource(new ControllerIrSource.BundleControllerIrSource(bundleDir))                 // 子 Agent / 子 Workflow 引用解析
        .build();
// bundle 入口：主 IR 按 agentId 在 manifest 中定位（用户只知主 Agent agentId）；未显式给 irSource 时自动装配；自动注入 bundle 模型映射用于 Workflow 挂载校验
AgentGroupConfig group = StudioIrSdk.loadAgentGroupFromBundle(bundleDir, "main-agent-id", ctx);
// 或内存 IR / JSON 字符串：
AgentGroupConfig g2 = StudioIrSdk.loadAgentGroup(rootIrMap, ctx);
AgentGroupConfig g3 = StudioIrSdk.loadAgentGroupJson(irJson, ctx);
// 装配元数据（诊断 / 测试）：
ControllerIrAssembleResult r = StudioIrSdk.loadAgentGroupResult(rootIrMap, ctx);
r.referencePaths(); // 按装配顺序记录的 IR 引用路径
```

关键语义（对齐 §7 L2 §3；有意偏差见下文）：

- **递归与保护**：后序递归（子 Agent 先装配、根 Agent 最后为主 Agent）；进入节点按序判定：深度超限 → `CONTROLLER_IR_DEPTH_EXCEEDED`，规范化 `ir_path` 祖先链重入 → `CONTROLLER_IR_CYCLE`（真引用环，带完整引用链），`agentId` 已在全局登记集合（enter 时登记、含根、覆盖进行中与已完成）→ `CONTROLLER_AGENT_ID_INVALID`（同一 ID 不得代表多个配置对象，含根子冲突与链上同 ID 异 IR 重入）；`maxDepth` 缺省 64。**成员 id 取子 IR 的 `agentId`**（Python `_recursive_create` 语义）：父 `configs.agents[].id` 只是引用句柄（Studio 导出为 `sub_controller_<uuid>`），与子 IR `agentId` 不一致**不失败**；子 IR 缺 `agentId` → `CONTROLLER_IR_REFERENCE_MISSING`。oracle 无循环检测/深度限制/ID 唯一性检查，均为 Java 新增保护。
- **父级覆盖**：父 `configs.agents[*]` 仅覆盖子 `description` / `intent` / `mode`（`mode` 仍须为 `Controller`，且只写入子 `AgentMetadata.mode`——oracle `ir_converter.py` 递归装配后 `child_config.metadata.mode = child.get("mode", ...)` 语义）；**子 IR 自身 `configs.mode` 必须为 `Controller`**（装配层对根与子统一强校验，非 Controller → `CONTROLLER_IR_MODE_INVALID`，`planMode` 恒为 `Controller`；oracle 不校验子 IR mode，Java 强校验为新增约束）；输入 IR 只读（深拷贝 + 覆盖只写新建 Java 对象，`ControllerIrInputImmutabilityTest` 锁定）。
- **Workflow 挂载**：`workflow_type` 四值分类（`Start`→startWorkflow / `End`→endWorkflow / `Default`→defaultWorkflow / `IntentIdentification`→intentWorkflows 以该条 `id` 为 configName），其余（含缺省 `Normal`）进入 `workflows`（GENERAL 槽）；Start/End/Default 重复声明失败；`global_intents` 中 `handler_type=Workflow` 且 `handler.ir_path` 存在 → `globalWorkflows`；`action_after_completion` 三态保留，缺省**显式填充 `Continue`**（对齐 oracle，不沿用 `WorkflowConfig` 字段默认 `WaitUserInput`），非法值 → `CONTROLLER_WORKFLOW_ACTION_INVALID`；挂载前委托 §4 `StudioIrSdk.validateIr` 校验（schema + 模型映射强校验，不构建 Workflow 图；可执行 `Workflow` 仅运行期现装配）。
- **模型映射**：IR 声明 `modelConfig` → 结构校验（非对象 / 缺非空 `modelName` → `CONTROLLER_MODEL_MAPPING_MISSING`）后按合并映射执行 `IrModelMapping.requireResolved` **装配期强校验**（条目缺失或 endpoint/apiKey 空白 → `CONTROLLER_MODEL_MAPPING_MISSING`，定位 Agent 与模型名、不回退默认模型；与 workflow 挂载校验同机制）；装配结果为**非敏感白名单投影**（仅 `modelName` / `modelType` / `type` / `hyperParameters`，endpoint/apiKey 等在投影时丢弃），运行期经 `StudioModelConfigs` 从会话 `model_map` 按 `modelName` 解析客户端；未声明 → `model=null` 不失败（对齐 oracle）。bundle 入口映射按 **bundle 映射 → `context.modelMapping()` → hostOverlay** 逐级 merge（按 model id 覆盖；`StudioIrSdkHostOverlayTest` 锁定），显式传入的 context 映射不再被丢弃。
- **插件 / MCP**：单项转换失败使整次装配失败（`CONTROLLER_PLUGIN_ASSEMBLE_FAILED` / `CONTROLLER_MCP_ASSEMBLE_FAILED`，定位 Agent + 插件/MCP id/name），不静默跳过；条目按敏感键黑名单**递归清洗**（authorization / token / apiKey 及变体 / secret / password / credential / endpoint / url / headers 等 19 键，键名归一后匹配、嵌套 Map/List 递归），敏感值不进装配结果（L2 §6.3）。
- **组配置**：`groupId`=根 `agentId`、`mainAgent`=根配置、`agents`=后序全闭包（子先根后）；`maxAgentCalls` 顶层缺省 10（装配路径显式传值，不经 `STUDIO_DSL_MULTI_AGENT_MAX_AGENT_CALLS` 回退；直接 Java builder 路径显式值必须 `>=1`，否则 `IllegalArgumentException`，该环境变量键解析失败或值 `<=0` 时回落 10 并 WARN）；`groupSettings=GroupSettings.defaults()`；`AgentConfig.factory` 保持未设置（宿主在实例化阶段提供）。
- **错误表面**：统一 `ControllerIrAssembleException`（14 错误码，六类可诊断失败：加载/校验/模型映射/Workflow 装配/插件 MCP 转换/组装配），`locate()` 结构化定位字段（`agentId`/`agentPath`/`irPath`/`referencePath`）经装配器汇聚点填充；敏感信息（endpoint 密钥、token、header 值）不进 message，亦不进装配结果对象（modelConfig 白名单投影 + plugins/mcps 递归清洗）。
- **版本**：静态清单 `{"0.6.0"}`（`ControllerIrVersionSupport`；oracle 由环境变量提供，Java 侧为设计差异）。

### 与 oracle 的有意差异

- **模型映射装配期强校验**：oracle 挂载 Workflow 与控制器 Agent 模型时只加载不查映射（执行期才失败）；Java 挂载期用 §4 校验、Agent 级 `modelConfig` 用 `IrModelMapping.requireResolved` 同机制校验，配置加载即失败。
- **Controller-only 强校验子 IR `configs.mode`**：oracle 允许 ReAct 子 Agent 进入控制器组（父引用 mode 仅覆盖 `metadata.mode`）；Java 装配层对根与子 Agent 统一要求 `Controller`，非 Controller → `CONTROLLER_IR_MODE_INVALID` 拒绝装配。
- **插件 / MCP 转换失败强失败**：oracle `continue` 静默跳过；Java 整次装配失败。
- **`handler_type` / `intent_identification.type` 未知值强失败**：oracle 未知 `handler_type` 降级 TEXT（`parse_global_intents_from_ir` 的 `TEXT或其他类型` 分支）、未知 intent type 回退 `DEFAULT`；Java 显式声明的非法值（`global_intents[].handler_type` 非 `Workflow`/`Text`、`intent_identification.type` 非 `WORKFLOW`/`API`/`DEFAULT`）→ `CONTROLLER_IR_SCHEMA_INVALID` 装配即失败，缺失字段保留 oracle 缺省语义（TEXT / DEFAULT）。
- **`chatHistoryMaxTurn` 缺省 20**（与 Java `ControllerConfig` 既有默认一致；oracle 读取缺省 15）；循环检测 / 深度限制为 Java 新增保护。
- **`configs.mode` 值域 `{ReAct, Controller}`**:oracle `typeList` 为 6 种(`types.py:20`,含 PlanExecute/ToolUse/RAG 子 Agent)。Java 运行期仅实现 ReAct/Controller 两种控制循环,装配期 fail-fast 拒绝其余值(避免把失败推迟到运行期),错误信息列出支持值;如需 PlanExecute 等子 Agent 运行期支持另行立项。
- **Controller 成员 `get_tools` / `_inject_skills_if_needed` / `_setup_trace_manager` 未接线**:oracle `Agent.astream` 在执行前解析插件/MCP、注入技能与追踪(`agent.py:330-382`);Java v1 宿主注入 `ControllerWorkflowExecutor` SPI、插件/MCP handler 未接线(同 05-③-9 已登记项),`update_plugins/update_mcps` 公开 API 不引入(宿主不直接持有成员 ControllerAgent)。

边界：控制循环、handoff、中断恢复、状态持久化、流式执行 → §5 `multiagent` 运行时消费；DSL→控制器 IR 转换 → Studio 后端；OBS 在线拉取 → fetch 模块。bundle 布局（`manifest.json` 的 `irPathToLocal` / `model-mapping.json`）与 §4 一致。

### 恢复轮（questioner 中断后的多轮执行）

控制器工作流在 questioner 节点挂起后（`TASK_STATE_INPUT_REQUIRED`），下一轮请求按下列契约继续：

| 项 | 行为 |
|---|---|
| 工作流图恢复 | `WorkflowGraphControllerWorkflowExecutor` 为同一会话沿用**稳定 workflow session id**（`session.getSessionId()`）；core checkpointer 按 `sessionId + workflowId` 恢复图状态、loop 簿记与 `NodeSession` 状态（含 questioner 的 node state / `questionerState`），图从挂起点续跑而不是整图重放。用户回复仍以 `InteractiveInput` seed 送达（`{inputs: InteractiveInput, ...}` 混合信封）。 |
| 意图复用 | Python 平台恢复轮带 `inputs.intent=LATEST`（`workflow_req_params.intent` → `INTENT` → planner `LATEST` 分支，再以 `task_queue.get_latest_intent()` 覆盖）；Java 的 A2A/serve 适配没有该参数通道，`IntentionDetectModule` 以**最新用户输入是 JSON 对象/数组**判定恢复轮，复用 task queue 尾部 pending 工作流的意图（`latestIntent`），不再重跑意图识别工作流/LLM 分类。自然语言输入仍走正常意图识别，允许用户切换业务。 |
| Start 会话变量 | `preDefinedFields` 中 `object` 变量（如 `payer` / `payer_ext`）：整体 `default_value`（JSON 字符串按 `json.loads` 解析）优先，空默认时才从子字段默认值组装（Python `_assemble_object_default`）；无 `default_value` 的 `id=memory` 包装项仍平铺子 schema。 |
| Branch 记忆引用 | 表达式中的 `${MEMORY_VARIABLE.*}` / `${node_start.memory.*}`：未设值、或中间/末端值为 `null` 时求值为 `None`（Python 语义），不按 H9「未解析引用」抛 `EXPRESSION_EVAL_ERROR`（该错误仅用于 `node_*` / `userFields` 等常规引用缺失）。 |

离线 dryrun 回放（`dryrun-obs`）时，Python 侧用例脚本在恢复轮显式携带 `"inputs": {"intent": "LATEST"}`；Java A2A 回放只发送 `query` 文本，因此依赖上面的结构化输入判据。业务工作流的后续推进还依赖会话记忆（`MEMORY_VARIABLE.payCarList` 等）与请求携带的对话历史；A2A 入口不传 `conversation_history`，LLM 节点的 history 为空——这是入口能力差异，不是恢复语义本身。

## Redis（FEAT-003 / Python 对齐）

会话变量（Start / SetVariable）、Questioner trace、KB 图片/文件缓存 **统一**经 `RuntimeRedisClient`：

```java
import com.openjiuwen.studio.dsl.config.StudioDslRedisAccess;
// 宿主 bootstrap（与 EDPA 可共用同一 RuntimeRedisClient Bean）：
StudioDslRedisAccess.install(runtimeRedisClient);
```

- 连接创建归 agent-runtime 适配层（`openjiuwen.service.middleware.redis.*`），**本模块不建连**。
- 未 `install` 即取用 → `IllegalStateException`（`STUDIO-DSL-REDIS-CLIENT-UNAVAILABLE`）。
- **禁止**依赖空白 `REDIS_HOST` / `studio.dsl.redis.host` 自建 Jedis。
- 单测：`StudioDslRedisAccess.install(new StudioFakeRedisClient())`，或 `ConversationValsStores.setDefault(memoryStore())`。
- Questioner trace：SPI 无 rpush，每条 trace 用独立 key `…:e:{ts}:{uuid}` 做 `setex` 原子追加；`getAll` 用 `scanIter`+`mget`；同 JVM 固定条纹锁；旧 base key LIST（WRONGTYPE）则 DEL，旧 JSON 数组 blob 仍可读。

## 宿主契约（`contract`）

| 接口 | 用途 | 注入方式 | 默认（`create()`） |
| --- | --- | --- | --- |
| `PythonCodeExecutor` | 代码节点 Python 执行 | `NodeBuildContext.root(..., python, ...)` | `SubprocessPythonCodeExecutor` |
| `ToolRegistry` | Plugin `apiId` 查 Tool | `NodeBuildContext.root(..., tools, ...)` | `EmptyToolRegistry`（查不到） |
| `SubWorkflowResolver` | 嵌套子流 → `StudioSubWorkflowAssembler.AssembledSub` | `NodeBuildContext.root(..., resolver)` | 未配置则 `SUBWORKFLOW_REF_INVALID` |
| `KnowledgeBaseConfigProvider` | KB 连接/库配置 | `KnowledgeBaseConfigProviders.setProvider`（JVM 全局） | `ObsKnowledgeBaseConfigProvider` |
| `KnowledgeStorageProvider` | OBS/存储读 KB JSON | `KnowledgeBaseConfigProviders.setStorageProvider`（JVM 全局） | 未配置则失败（除非节点 inline `kbConfig`） |
| `SecretDecryptor` | 解密 OBS 中 SECRET 参数 | `KnowledgeBaseConfigProviders.setSecretDecryptor` | 不解密，原样使用 |

节点创建由宿主直接构造 public `Flow*Node`（或装配方 `StudioSubWorkflowAssembler` / `StudioLoopGroupAssembler`）；宿主扩展 SPI 不在本特性范围。

## 边界

**做**：公开 `Flow*Node` 执行、变量作用域、嵌套深度、多模态透传、`NodeCauseCode` 失败表面。

**不做**：IR 字符串派发、图调度、IR 引用解析、协议入口、远端 MCP/Agent/KB 真实现（由宿主注入 `contract` 或环境配置）。

### 出站 URL 信任边界（SSRF）

`FlowApi` / `MCP` / `SSE` 等节点会对 IR 配置中的 URL 做出站校验（默认拒绝私网/环回；可通过 `studio.dsl.outbound.allowPrivate=true` 放宽，**仅限开发/单测**）。

- **信任假设**：URL 来自宿主已校验的工作流 IR，本模块不再做 DSL 级引用解析或二次鉴权。
- **宿主职责**：生产环境应在网络层隔离出站（防火墙 / egress proxy / 专用 VPC），并限制谁可发布含外部 URL 的工作流。
- **单测**：Surefire 默认设置 `studio.dsl.outbound.allowPrivate=true`，以便 mock `localhost` 端点。

