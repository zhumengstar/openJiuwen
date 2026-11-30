# Intent Agent Developer L2 架构

## 1. 文档定位与实现边界

本文承接 [Intent Agent Developer L1 架构](./L1-architecture.md)，将公共消息、会话持久化、共享工作区、内部能力和产物运行时等架构语义落实为目标技术方案。L1 定义“必须表现为什么行为”，本 L2 定义“由哪些模块、类、方法、数据结构和运行机制实现”。

实现根目录为 `src/intent-agent-developer/`，分为两个运行时隔离的包：

- `developer/`：Developer Agent、三个 Skill、runtime 绑定和产物组装；
- `intent_agent/`：被复制进交付物的公共契约、Router SPI、配置加载和运行入口。

Router 专属算法、阈值和外部服务协议不在本文重复定义，见 [Vector Similarity Router 架构](./vector-similarity-router.md)。A2A/HTTP 传输信封和通用生命周期由 agent-runtime 定义。

## 2. 模块、类与调用关系

```mermaid
flowchart LR
    ORCH["Intent Agent Orchestrator"] -->|"A2A Message / Task"| APP["Developer A2A Adapter / AgentCard"]
    APP --> ADAPTER["Developer Public Message Adapter"]
    ADAPTER -->|"query + conversation_id"| REACT["Developer openJiuwen ReActAgent"]
    SESSION["Developer PersistenceCheckpointer"] <--> REACT
    WORKSPACE["Builder Session Workspace"] -->|"相对路径解析"| ADAPTER

    subgraph DEV["Developer Plane · developer/"]
        FACTORY["create_developer_agent"] --> DR["DeveloperAgentRuntime"]
        DR --> REACT
        REACT --> CT["RouterConfigurationSkill"]
        REACT --> AT["ArtifactAssemblySkill"]
        REACT --> OT["ConfigurationOptimizationSkill"]
        OT --> CT
        OT --> AT
        CT --> DREG["RouterDescriptorRegistry"]
        AT --> VALIDATOR["SubprocessArtifactValidator"]
        AT -->|"写入 agents/"| WORKSPACE
    end

    TEMPLATE["只读预置工程"] --> AT
    AT --> ARTIFACT["独立 IntentAgent Artifact"]

    DEPLOY_ENV["生成产物的部署运行环境"] --> DEPLOY_ADAPTER["Runtime Input Adapter<br/>非 A2A，可替换"]

    subgraph RT["IntentAgent Core Runtime · intent_agent/"]
        DEPLOY_ADAPTER --> CORE["IntentAgent.invoke"]
        CORE --> CATALOG["IntentCatalog.resolve_scope"]
        CORE --> RREG["RouterRegistry.get"]
        RREG --> ROUTER["IntentRouter.route"]
        ROUTER --> CHECK["validate_router_result"]
    end

    ARTIFACT --> RT
```

### 2.1 Developer Plane

| 文件 | 类型/入口 | 实现职责 |
|---|---|---|
| `developer/runtime.py` | `DeveloperState`、`NextAction`、`DeveloperAgentRuntime`、`create_developer_agent()` | 组装 ReActAgent，注册全部 Skill；确定性 `next_action()` 供状态驱动执行和测试 |
| `developer/skills.py` | `SkillName`、`SkillStatus`、`SkillResult`、`DeveloperSkillRegistry` | 固定 Skill 集合和统一结构化结果；注册表要求三个 Skill 恰好各一个 |
| `developer/configuration_skill.py` | `RouterConfigurationSkill` | 读取 Descriptor/Schema/模板，合并用户配置，检查必填项和占位符并返回已验证配置 |
| `developer/assembly_skill.py` | `ArtifactAssemblySkill`、`SubprocessArtifactValidator` | 创建新产物、清单和打包文件；执行构建、隔离安装、自包含加载与实际路由验证 |
| `developer/optimization_skill.py` | `ConfigurationOptimizationSkill` | 解析 Finding，限制配置路径，调用配置和组装 Skill 生成派生产物 |
| `developer/prompt.py` | `SYSTEM_PROMPT` | 约束 ReActAgent 的能力选择、只读边界、凭据处理和错误语义 |
| `developer/binding.py` | `create_runtime_app()` | 创建 `AgentApp`，绑定非流式和流式入口；公共请求只读取 Agent Message 与协议元数据，不接收外部 Skill 参数 |

### 2.2 IntentAgent Runtime Plane

| 文件 | 类型/入口 | 实现职责 |
|---|---|---|
| `intent_agent/contracts.py` | `IntentRequest`、`IntentResult`、`IntentError`、`IntentAgentResponse` 及枚举 | 生成后 IntentAgent 领域调用对象的校验与序列化，不定义 Builder A2A Message |
| `intent_agent/core.py` | `IntentAgent.invoke()` | 校验请求范围、选择 Router、执行超时控制、校验结果并映射技术错误 |
| `intent_agent/catalog.py` | `IntentCatalog` | 从 JSONL 加载标准意图并计算请求允许的候选集合 |
| `intent_agent/router.py` | `IntentRouter`、`RouterRegistry`、`validate_router_result()` | Router SPI、注册与公共结果后置校验 |
| `intent_agent/descriptor.py` | `RouterDescriptor`、`RouterDescriptorRegistry` | 从 Router 目录发现版本化资源和配置契约 |
| `intent_agent/schema_contract.py` | `RouterConfigContract` | 加载受支持的 JSON Schema/YAML 模板并校验 Router 配置 |
| `intent_agent/configuration.py` | `IntentAgentConfigLoader` | 加载公共配置、解析环境变量占位符并构造运行配置 |
| `intent_agent/openjiuwen_adapter.py` | `OpenJiuwenIntentAgentAdapter` | 生成产物的部署适配边界：把运行环境的 Mapping 转换为 `IntentRequest` 并序列化 `IntentAgentResponse`；不承载 A2A 或 Builder Agent 通信 |
| `intent_agent/runtime.py` | `create_agent()`、`main()` | 从产物资源创建 IntentAgent，并提供命令行/自检入口 |

`OpenJiuwenIntentAgentAdapter` 不属于 IntentAgent Core 的路由职责，只是可替换的部署适配器。当调用方能够直接构造 `IntentRequest` 时可以绕过该适配器调用 `IntentAgent.invoke()`；只有运行环境以 Mapping 或框架对象提供输入时才需要它。该适配器不得持有 Builder Session、调用其他 Agent、选择 Router 或修改路由结果。

### 2.3 公共交互与运行适配组件

| 逻辑组件 | 技术职责 |
|---|---|
| Developer Public Message Adapter | 统一 `invoke`、`stream`、AgentApp 会话调用与 A2A 的 Text/File/Data Part；从协议元数据取得 Builder `session_id`，不接受外部 Skill 参数 |
| Developer Response Presenter | 把 `SkillResult` 转换为自然语言，并将产物相对路径填入 File/Data Part；保证流式和非流式最终语义一致 |
| Developer A2A Adapter / AgentCard | 使用标准 A2A Message、`contextId` 和 Task 生命周期，不引入 `{operation, payload}` |
| Developer Session Provider | 使用 Builder `session_id` 创建、恢复或重置独立 Agent Core Session，并绑定 Developer 专属 SQLite PersistenceCheckpointer；重置入口只向 Orchestrator 的受信任会话清理流程开放 |
| Workspace Context / Resolver | 接受服务端可信注入的工作区描述，只解析工作区相对路径并限制写入 `agents/` 默认目录 |

这些组件可以合并为少量类，但公共消息转换、会话恢复和工作区边界必须保持独立可测试，不能仅依赖 System Prompt。

Developer A2A Adapter 只提供被 Orchestrator 调用的服务端入口。Developer 不配置指向 Intent Ingestion、Data Factory 或 Evaluation 的 A2A Client，也不定义调用这些专业 Agent 的 Tool。上游材料只由 Orchestrator 在 A2A Message 中以工作区相对路径、File Part 或资源地址转交；Workspace Resolver 负责读取，Developer 不根据产物来源建立反向通信。

`invoke`、`stream` 和 AgentApp 会话接口继续作为 Developer 的框架能力保留，并与 A2A 复用 Public Message Adapter、Response Presenter 和 Session Provider；它们用于独立集成、契约测试和诊断，不在 `0.1.1` 系统图中表示为 WebUI 或终端用户的生产业务入口。

## 3. Agent、Prompt 与 Skill 实现

### 3.1 ReActAgent 组装

`create_developer_agent(template_root, config, session_provider, workspace_context)` 执行以下固定组装：

1. 从 `template_root/src/intent-agent-developer/intent_agent/routers` 调用 `RouterDescriptorRegistry.discover()`；
2. 创建 `RouterConfigurationSkill`、`ArtifactAssemblySkill` 和复用前两者的 `ConfigurationOptimizationSkill`；
3. 由 `DeveloperSkillRegistry` 校验 Skill 集合完整且无重复；
4. `DeveloperAgentRuntime.create_react_agent()` 创建 id 为 `intent-agent-developer` 的 `ReActAgent`；
5. `react_config()` 深拷贝调用方模型配置，只强制覆盖版本化 `SYSTEM_PROMPT`；
6. 每个 Skill 被包装为 `LocalFunction`，ToolCard 标记 `stateless=False` 并注册到能力管理器。

具体模型供应商、模型版本、采样参数和凭据不在代码中固定，由注入的 `ReActAgentConfig`/部署配置决定。工厂必须注入持久化 Session Provider 和 Workspace Context；模型必须通过 Tool 调用使用确定性能力，不能直接替代 Schema、路径解析和文件验证。

### 3.2 内部 Tool 契约

| Tool id / SkillName | 输入对象 | 输出 | 关键实现约束 |
|---|---|---|---|
| `intent-agent-developer-configure_router` / `configure_router` | `ConfigurationRequest` | `ConfigurationOutput` 或 `NEEDS_INPUT/ERROR` | 只读取所选 Router Descriptor、Schema 和模板；拒绝未解析占位符和未知字段 |
| `intent-agent-developer-assemble_artifact` / `assemble_artifact` | `AssemblyRequest` | `ArtifactOutput` 或 `ERROR` | 目标必须是可创建的新产物；模板与源输入只读；验证失败不交付成功 |
| `intent-agent-developer-optimize_config` / `optimize_config` | `OptimizationRequest` | `OptimizationOutput` 或 `ERROR` | Finding 只能修改允许路径；复用配置校验和产物组装，不形成第二套规则 |

所有 Tool 统一返回 `SkillResult(status, output, missing_inputs, error)`：`NEEDS_INPUT` 必须包含缺失项，`ERROR` 必须包含安全错误信息。`DeveloperAgentRuntime._tool_result()` 把 dataclass 输出转为可序列化 Mapping。

上述 Tool id、`ConfigurationRequest`、`AssemblyRequest`、`OptimizationRequest` 以及其中的 `router_type`、`mode`、路径和配置字段只允许在 Agent 内部使用。Public Message Adapter 不得从外部 Message `data` 直接构造这些 Tool 参数；ReActAgent 必须先理解自然语言和资源材料，信息不足时由 Response Presenter 生成追问。

### 3.3 状态驱动的确定性选择

`DeveloperState` 保存 `router_type`、`mode`、`standard_intents_jsonl`、`router_config`、`artifact_path`、`evaluation_materials` 和 `skill_results`。`next_action()` 使用以下规则：

```text
缺 router.type / mode / standard_intents.jsonl -> NEEDS_INPUT
否则 router_config 为空                         -> configure_router
否则 artifact_path 为空                        -> assemble_artifact
否则 evaluation_materials 非空                  -> optimize_config
否则                                             -> complete
```

ReActAgent 可以依据对话选择 Tool；上述规则为无歧义输入下的可测试基线。任何模型选择都仍受 Skill 自身 `missing_inputs()`、Schema 和写入边界校验约束。

## 4. 数据结构、存储与产物

### 4.1 Developer 状态与持久化

`DeveloperState` 使用冻结 dataclass，Skill 输出使用不可变结果对象。正式运行使用 Developer 独立的 Agent Core `PersistenceCheckpointer`，以 Builder `session_id` 作为本 Agent 的 Core Session ID；不得使用 `in_memory` 作为正式配置，也不得访问其他 Agent 的数据库。

单实例部署使用独立 SQLite 文件 `{runtime_state_root}/intent-agent-developer/intent-agent-developer.db`。数据库沿用 Agent Core 原生 Key/Value Checkpointer 结构，不新增 Developer 业务表。Session Provider 必须在执行结束时提交状态、对相同 `session_id` 复用上下文、在服务重启后恢复，并在恢复失败时显式报错而非静默创建空上下文。

Session State 只保存消息历史、上下文压缩状态、当前业务阶段、确认结果、待补充输入、小型结构化配置和工作区相对路径。文件字节、完整标准意图集、代码包、评测材料和大体量日志不得写入 Checkpointer。本期不配置 LongTermMemory。

Session Provider 必须提供幂等的 `reset(session_id)` 管理入口；内部可以调用 openJiuwen Agent/Checkpointer 的 Session 释放或删除能力，清除该 `session_id` 的全部 Developer Checkpoint Key。调用前必须确认 Developer 在该 Session 下不存在执行中任务并完成事件订阅释放；目标不存在时按重置成功处理，存储失败时返回明确管理错误并保留可重试状态。该入口不得注册为 Agent Tool，不得从 Prompt、Skill、公共 Message Data、A2A 业务请求或 Builder Session 删除事件自动调用。独立 Checkpointer 是删除隔离的前置条件，禁止对共享 Checkpointer 直接执行仅按 `session_id` 前缀的全量删除。

WebUI 后端拥有用户可见会话删除流程，但只与 Orchestrator 协作。用户确认后，WebUI 向 Orchestrator 的受信任管理入口提交一次带清理请求关联 id 的会话清理请求；Orchestrator 阻止该 Builder Session 接收新任务、取消仍在执行的下游 A2A Task，并以同一 `session_id` 分别调用四个专业 Agent 的 Runtime/AgentApp Session 重置接口。Orchestrator 汇总下游结果并对失败项幂等重试；全部专业 Agent 成功后再重置自身 Session，并向 WebUI 返回最终结果。WebUI 不直接发现或调用四个专业 Agent。

Developer 的 `reset(session_id)` 只清理 Developer Agent Session 状态，结果返回 Orchestrator；它不调用其他 Agent，也不删除 Builder Session 工作区、标准意图、评测材料、临时目录或 `agents/` 下的交付产物。工作区及产物删除由 WebUI 根据用户的独立选择处理。本期不提供 Checkpoint TTL 或后台自动清理。

`developer.binding` 只转换自然语言、File/Data Part 与资源引用；`conversation_id`、REST `session_id` 和 A2A `contextId` 统一归一为 Builder `session_id`，并作为协议元数据传给 Session Provider，不写入领域 Tool 参数。Message 或 request 中的业务 Data Part 只能作为 Agent 可理解的业务材料，不能直接映射为 Skill 调用参数。

### 4.2 Router 契约资源

每个 Router 目录通过 `router-descriptor.yaml` 声明稳定 `router_type` 及资源路径；`RouterDescriptor.from_directory()` 解析它，`RouterConfigContract.from_descriptor()` 加载 `config.schema.json` 和 `config.template.yaml`。Registry 按 `router_type` 提供唯一 Descriptor，未知或重复类型均失败。

### 4.3 产物结构与版本

`ArtifactAssemblySkill.assemble()` 创建独立产物，不覆盖预置工程或基线。Public Adapter/Workspace Resolver 必须把内部 `artifact_root` 确定为当前会话工作区的 `agents/` 默认目录，调用方不能提交任意服务端绝对路径。产物至少包含公共 `intent_agent` 代码、已选 Router、配置、标准意图、依赖/打包描述、README、Artifact Manifest 和验证结果。产物 id 由 UTC 时间生成，冲突时追加递增后缀；文件快照使用 SHA-256，优化流程以基线哈希校验基线未被修改，并在 Manifest 中记录基线产物 id。

凭据只能以 `${ENV_NAME}` 形式存在；`SubprocessArtifactValidator._validation_environment()` 仅为隔离自检构造受控环境。真实凭据不得进入产物、Manifest、日志或 Skill 响应。

会话结束不自动删除 `agents/` 下的文件。Developer 不提供 TTL 或自动清理；下载、移动、导出和删除由用户通过 WebUI 后端明确发起。跨会话默认不共享文件，用户显式导入或提供可访问资源时除外。

### 4.4 Developer 公共消息契约

Developer 的逻辑公共输入为 `query + attachments/resources`：

- query：生产编排中由 Orchestrator 转交的用户自然语言目标；独立集成或契约测试可直接提供同一语义的 query；
- attachments/resources：工作区相对路径、HTTP/HTTPS URL、文件 URI、A2A File Part、文件字节或必要 Data Part；
- Builder `session_id`：只作为 REST/runtime 元数据或 A2A `contextId`，不进入业务消息；
- A2A `taskId`：只表示本次协议任务，不作为 Session 或工作区标识。

逻辑输出以自然语言为主；产物通过 File/Data Part 和工作区相对路径同时表达。`invoke` 一次返回最终公共响应，`stream` 持续返回文本/进度 Part 并在完成时给出与 `invoke` 一致的最终语义。精确 DTO、Part 编码和 HTTP 路径由公共接口契约/Runtime 适配设计定义，L2 不创建 Developer 私有消息信封。

### 4.5 生成后 IntentAgent 领域调用契约

生成后 IntentAgent 面向业务运行调用方提供一次意图识别的领域调用契约，精确字段由 `intent_agent/contracts.py` 定义：

- `IntentRequest(query, context, candidate_intents, excluded_intents)`；
- `IntentResult(route, intents, confidence, reason)`；
- `IntentError(code, message, retryable)`；
- `IntentAgentResponse(status, result, error)`。

`SUCCESS` 必须且只能包含 result，`ERROR` 必须且只能包含 error。`GATE` 恰有一个意图；`LOOP` 至少一个意图和兼容原因；`NO_MATCH` 不包含意图且属于成功业务结果。领域契约若独立成文，应以该文档和代码的版本一致性测试替代在多个 L1 中复制字段。

该契约位于生成产物内部的运行入口与 Router Core 之间，不用于 Orchestrator 调用 Developer：

- Developer 的外部输入输出使用 A2A Message 或等价的 Text/File/Data Part；
- A2A Task 状态由 A2A 协议表达，不使用 `IntentAgentResponse.status` 表达；
- `IntentRequest.context` 是业务意图识别所需的有限对话上下文，不是 Builder Agent Session；
- `candidate_intents` 和 `excluded_intents` 是运行期路由范围，不是 Developer Skill 参数；
- `IntentAgentResponse` 只封装一次路由调用的结果或技术错误，不封装 Developer 的追问、产物或任务生命周期。

## 5. 关键流程与并发控制

### 5.1 Developer 公共请求流程

```mermaid
sequenceDiagram
    participant Caller as Business Runtime Caller
    participant Adapter as Public Message Adapter
    participant Session as Session Provider
    participant Agent as ReActAgent
    participant Tool as Registered Skill Tool
    participant Deterministic as Schema/File/Build Logic

    Caller->>Adapter: query + File/Data Part + session metadata
    Adapter->>Adapter: 校验消息、资源引用与工作区边界
    Adapter->>Session: 用 Builder session_id 创建或恢复
    Session-->>Adapter: Developer Agent Session
    Adapter->>Agent: invoke 或 stream（公共消息）
    Agent->>Tool: 选择一个已注册能力
    Tool->>Deterministic: invoke_tool(validated inputs)
    Deterministic-->>Tool: SkillResult
    Tool-->>Agent: serializable result
    alt 缺少输入
        Agent-->>Adapter: 面向用户的追问
    else 完成或失败
        Agent-->>Adapter: 自然语言结果 + 产物引用
    end
    Adapter->>Session: 提交消息、阶段与相对路径
    Adapter-->>Caller: invoke 最终响应 / stream Part
```

Public Message Adapter 必须对 `invoke`、`stream`、AgentApp 会话调用和 A2A 复用同一消息归一化逻辑；非流式调用一次返回最终公共响应，流式调用持续返回公共 Part，并在结束时形成相同最终语义。取消信号必须传播到 Agent、Skill 和长时间运行的 subprocess，完成或中断后均提交可恢复的 Session 状态。

### 5.2 产物创建与验证

```mermaid
sequenceDiagram
    participant Skill as ArtifactAssemblySkill
    participant FS as Authorized Target
    participant Build as Subprocess Build
    participant Venv as Fresh Virtualenv
    participant Runtime as Artifact IntentAgent

    Skill->>FS: 校验目标并复制公共骨架/已选 Router
    Skill->>FS: 写配置、标准意图、Manifest、打包描述
    Skill->>Build: 构建 wheel
    Build-->>Skill: 构建结果
    Skill->>Venv: 创建隔离环境并安装 wheel/声明依赖
    Venv->>Runtime: 从产物加载配置、目录和 Router
    Runtime->>Runtime: 执行一次实际路由
    Runtime-->>Skill: 自检响应
    Skill->>FS: 写入完整性和验证结果
```

所有 subprocess 都使用参数列表和显式工作目录；任一必需步骤失败即返回 `ERROR`。临时验证目录不构成成功产物，完整性验证结果必须与同一次交付绑定。

### 5.3 IntentAgent 调用流程

```mermaid
sequenceDiagram
    participant Caller
    participant Core as IntentAgent.invoke
    participant Catalog
    participant Registry
    participant Router
    participant Validator as validate_router_result

    Caller->>Core: IntentRequest（领域调用，非 A2A Message）
    Core->>Catalog: resolve_scope(request)
    Catalog-->>Core: allowed intents
    Core->>Registry: get(router_type)
    Registry-->>Core: selected router
    Core->>Router: route(request, mode, config, catalog)
    Note over Core,Router: asyncio.wait_for，默认 30 秒
    Router-->>Core: IntentResult
    Core->>Validator: 公共语义与允许范围校验
    Validator-->>Core: validated result
    Core-->>Caller: IntentAgentResponse
```

每个 `IntentAgent.invoke()` 串行调用一个 Router；Router 内部并发属于 Router 专项设计。`timeout_seconds` 构造参数必须大于 0，默认 30 秒；Core 不自动重试，调用方只能根据 `IntentError.retryable` 和自身策略决定是否重试，避免重复副作用。

## 6. 错误、重试与降级实现

### 6.1 Developer 错误

| 来源 | 实现响应 | 是否继续 |
|---|---|---|
| Skill 必填输入缺失 | 内部为 `SkillStatus.NEEDS_INPUT`；Presenter 转为自然语言追问，不对外暴露字段字典 | 补充后用原 session 继续 |
| Descriptor/Schema/配置无效 | `SkillStatus.ERROR` + 安全错误 | 修正输入或契约后重新执行配置 Skill |
| 目标冲突、路径越界、组装失败 | `SkillStatus.ERROR` | 不覆盖；改用新授权目标后重试 |
| 构建/隔离安装/自检失败 | `SkillStatus.ERROR`，产物不标成功 | 修复确定原因后重新生成新产物 |
| Finding 越权、证据不足或冲突 | ERROR 或带未解决项的结果 | 人工确认或转交 Evaluation/Router 所有者 |
| Session 恢复失败 | 公共错误说明无法恢复，不静默创建空 Session | 修复 Checkpointer/状态后重试或由用户明确新建任务 |
| Developer Session 重置失败 | Developer 管理接口向 Orchestrator 返回明确失败；不得报告本 Agent 已重置，也不得触发其他 Agent 或工作区清理 | 保持可识别的失败状态，由 Orchestrator 幂等重试并将未完成项汇总给 WebUI |
| runtime 导入/注册失败 | 内部 `RuntimeBindingError(stage, reason, action)`，公共响应只给安全说明 | 安装兼容 runtime 或修正注册配置 |

Developer 不在模型层实现盲目自动重试。幂等重试应由调用方/runtime 或明确的确定性实现控制，并记录原失败；重试次数与退避参数保持配置化。

### 6.2 IntentAgent 错误映射

`IntentAgent.invoke()` 使用边界异常映射：

| 异常/条件 | `IntentErrorCode` | retryable |
|---|---|---|
| 非 `IntentRequest` 或候选范围非法 | `INVALID_REQUEST` | false |
| Router 未注册或配置异常 | `INVALID_CONFIG` | false |
| `asyncio.wait_for` 超时 | `ROUTER_TIMEOUT` | true |
| Router 未知异常 | `ROUTER_EXECUTION_FAILED` | false |
| Router 返回结果违反公共契约 | `INVALID_ROUTER_RESPONSE` | false |

技术异常不得转换为 `NO_MATCH`。未知异常在边界被消毒为稳定消息，详细堆栈只能进入受控内部日志。

## 7. 可观测性与安全实现

### 7.1 可观测性

目标实现通过统一 Builder `session_id` 关联 Runtime 调用和 Developer Agent Session，通过 A2A `taskId` 区分协议任务，通过 SkillName/SkillResult 观察内部能力，通过 Artifact Manifest/文件哈希关联产物身份、基线派生关系和验证结果。公共响应不得暴露 SkillResult；生成后的 IntentAgent 只暴露稳定业务结果或错误，不暴露 Router 内部中间数据。

实现和后续增强应记录：运行关联 id、所选 Skill、Router Type、Descriptor/Schema 版本、产物 id、基线 id/hash、验证阶段与结论、耗时和错误类别。Developer Session 重置审计只记录 Orchestrator 传递的清理请求关联 id、Developer Agent id、`session_id`、请求时间和成功/失败结论，不记录被删除的消息内容。不得记录 Prompt 内部推理、凭据值、完整敏感输入或未脱敏堆栈。具体日志字段和指标名称属于运维文档；引入不兼容字段前应补接口/可观测性契约。

### 7.2 安全控制

- `SYSTEM_PROMPT` 明确只读对象、写入边界和凭据占位符规则；
- Tool/Skill 的确定性校验是最终安全边界，不能只依赖 Prompt；
- Descriptor 将可用 Router 和资源路径限制在发现根目录；Schema 拒绝未知配置字段；
- Assembly 只复制公共骨架和已选 Router，快照校验输入未被修改；
- Workspace Resolver 只接受服务端可信注入的 Session Workspace，产物默认写入 `agents/`，拒绝绝对路径注入、路径穿越和越界符号链接；
- 配置加载时才解析环境变量，序列化和报告保持占位符；
- Runtime Adapter 只负责类型转换，不放宽公共请求或响应约束。

若发现路径逃逸、明文凭据、模板/基线被修改、Manifest 与文件哈希不一致，必须停止验证和交付。

## 8. 追踪、验证与待下钻项

### 8.1 L1 到实现追踪

| L1 结论 | L2/实现落点 | 主要验证 |
|---|---|---|
| 动态选择、确定执行 | `DeveloperAgentRuntime` + 三个 Skill | Developer runtime/Skill 单元测试 |
| 自然语言与资源驱动的公共接口 | Public Message Adapter + Response Presenter | 直接/Runtime/A2A 契约一致性测试 |
| 同 Session 重启恢复、显式重置且状态隔离 | Session Provider + Developer 独立 SQLite PersistenceCheckpointer | 重启恢复、幂等重置、执行中拒绝重置、重置不影响工作区或其他 Agent、失败重试测试 |
| 单机会话共享工作区 | Workspace Resolver + `agents/` 默认目录 | 相对路径、路径穿越、跨 Session 隔离、生命周期测试 |
| 只修改开放配置 | `RouterConfigContract`、`RouterConfigurationSkill` | configuration/schema contract 测试 |
| 新产物且基线只读 | `ArtifactAssemblySkill`、文件快照和 Manifest | assembly/module e2e 测试 |
| 优化受证据约束 | `ConfigurationOptimizationSkill` | optimization Skill/Tool 测试 |
| Developer/Runtime 隔离 | 产物仅包含 `intent_agent` 所需资源并做隔离安装 | artifact e2e 验证 |
| `NO_MATCH` 与技术错误分离 | `contracts.py`、`IntentAgent.invoke()` | core/router/contract 测试 |
| Router 可扩展且公共契约稳定 | `IntentRouter`、两个 Registry | descriptor/router 测试 |

测试目录为 `tests/intent-agent-developer/`。架构变更至少应运行该目录测试，并检查 Mermaid、相对链接和 Markdown 格式。

### 8.2 下钻文档

- L1 语义：[Intent Agent Developer L1](./L1-architecture.md)
- Router 内部实现：[Vector Similarity Router](./vector-similarity-router.md)
- 发布边界：[Finance Builder Release Notes](../../../../RELEASE_NOTES.md)
- 使用方式：[Intent Agent Developer 使用指南](../../guides/intent-agent-developer-usage.md)
- 部署与发布：[部署文档](../../deployment/README.md)、[0.1.0 发布资料](../../releases/0.1.0/README.md)

### 8.3 实现与验证约束

1. Public Message Adapter 不得将外部 `data` 直接映射为 Skill 参数；
2. `invoke`、`stream`、AgentApp 会话调用和 A2A Adapter/AgentCard 必须复用同一消息语义，并通过调用形式一致性测试；
3. Developer 必须注入独立 SQLite PersistenceCheckpointer，并验证同 Session 复用、重启恢复和恢复失败；
4. Session Provider 必须提供仅供 Orchestrator 受信任会话清理流程调用的幂等重置入口，并验证不会删除工作区、产物或其他 Agent 状态；
5. Workspace Context/Resolver 必须将产物限定到 `agents/` 相对路径，并覆盖路径穿越和跨 Session 隔离测试；
6. 取消信号必须传播到 Agent、Skill 和 subprocess；取消后的未交付临时目录不得作为产物返回；
7. 生成后 IntentAgent 与 Developer Tool 的精确 Schema 和版本兼容规则在独立接口契约中定义；
8. 重试、超时和熔断参数必须来自统一配置，Manifest、验证报告和关联字段使用版本化 Schema。

仅模型、Prompt 文案、内部重构或超时参数变化且行为语义不变时更新 L2/配置；职责、所有权、协作、失败策略或风险边界变化时必须同时重新评估 L1。
