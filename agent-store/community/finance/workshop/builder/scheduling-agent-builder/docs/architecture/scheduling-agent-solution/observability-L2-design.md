# Scheduling Agent Evaluation 可观测性 L2 详细设计

> 架构基线：Scheduling Agent 仅作为 JiuwenSwarm 原生 Package 运行，不提供独立 Runtime/A2A 入口。

## 1. 目标与范围

本文定义 Scheduling Agent Solution 面向 Evaluation 问题定位的完整可观测方案。方案以 OpenTelemetry 采集调用链，以 Langfuse 作为 Evaluation Trace 的存储、检索和可视化组件，并保留结构化日志处理进程、网络和依赖故障。

本方案作出以下选型决定：

- **Evaluation 主诊断工具：Langfuse**；
- **Trace 协议与埋点标准：OpenTelemetry/OTLP**；
- **系统诊断补充：JSON 结构化日志**；
- **第一阶段链路：Scheduling Agent沿JiuwenSwarm/openJiuwen现有OTel链路通过OTLP/HTTP导出到Langfuse**；
- **第一阶段不部署 OpenTelemetry Collector**，需要多后端转发、统一密钥、队列和高级处理时再引入；
- **Evaluation 环境使用合成数据并允许采集诊断内容，生产环境保持严格脱敏**。

本阶段范围包含Scheduling Package在JiuwenSwarm Runtime内的执行：

- `direct`、`room_host`和`room_participant` Profile调用；
- Agent、LLM、Schedule Tool、Knowledge Tool、Room Command和Notification的执行过程；
- Evaluation Run、Case、Variant 与 Trace 的关联；
- Trace 的 Console 或 Langfuse OTLP/HTTP 导出；
- Trace 与 JSON 日志的关联；
- Langfuse 部署、存储和数据保留边界。

本阶段明确不包含：

- JiuwenSwarm通用埋点本身的重新设计；
- 模型原始思维链的采集或页面展示；
- Gateway、Knowledge Service、Schedule IT System 的服务端埋点；
- Metrics 和 OTel Logs SDK 接入；
- 模型隐藏思维过程或身份凭据采集；
- Langfuse Dataset、Score 和自动评测算法本身的实现。

因此，本阶段每次Scheduling Agent调用复用Swarm invocation Trace，并为Schedule Tool、Room Command、Gateway和客户Adapter创建子Span；不为Scheduling另建一条平行Trace。

## 2. 设计原则

1. **复用 Agent Core**：使用 `openjiuwen.extensions.tracer_otel`，不在 Solution 内重写 Agent、LLM、Tool 和 Workflow 的 Span 生命周期。
2. **一次初始化**：OTel 在进程启动、Agent 创建和首次 Session 创建之前初始化并注册；请求处理路径不重复注册。
3. **业务不依赖观测**：Exporter 故障、Langfuse 不可用或单次 Span 写入失败，不得改变日程业务结果。
4. **配置错误尽早失败**：显式启用 OTel 后，协议、Endpoint 或采样率配置不合法时阻止进程启动，避免“以为已观测、实际未上报”。
5. **按环境控制内容**：生产模式只保存哈希或安全枚举；Evaluation 模式仅对合成测试数据保存经检查的 Prompt、Completion 和 Tool 业务输入输出。Authorization、Cookie、JWT、API Key 和隐藏思维过程在任何模式下都不得进入 Trace。
6. **保持入口一致**：direct、room_host和room_participant复用同一套Swarm/openJiuwen OTel注册，不在各Profile分别实现埋点。
7. **不改变业务契约**：不修改 Schedule Tool 输入输出、Room 消息和用户可见进度事件。
8. **Trace 与日志互补**：Langfuse 负责回答 Agent 如何执行，日志负责回答服务为何未能执行或为何无法上报。

## 2.1 Evaluation 诊断目标

对于任一失败 Evaluation Case，评测人员应能回答：

1. 请求是否成功进入 Scheduling Agent；
2. Agent 实际执行了多少轮模型调用；
3. 每轮模型看到了什么测试输入并返回了什么；
4. 模型选择了哪个 Tool，Tool 业务参数是否正确；
5. Tool 返回了什么结果，错误属于业务冲突、权限拒绝还是技术故障；
6. Agent 是否正确理解 Tool 结果并生成最终答复；
7. 与通过 Case 相比，失败 Case 在 Prompt、模型、Tool 路径、耗时或结果上的差异；
8. 如果 Trace 没有生成，是入口、配置、Exporter、网络还是 Langfuse 出现故障。

## 3. 现状与复用基线

Scheduling Agent 当前通过以下位置调用 Agent Core：

| 执行入口 | 当前调用方式 | 接入要求 |
| --- | --- | --- |
| Direct Profile | Swarm/openJiuwen Runner | Session 创建前已完成 OTel 注册 |
| Room Profile | Swarm/openJiuwen Runner | 与direct Profile共用注册结果 |

Agent Core `openjiuwen.extensions.tracer_otel` 已提供：

- `OtelTracerConfig`：Exporter、采样、批量上报和脱敏配置；
- `init_otel_tracer`：创建独立 `TracerProvider` 和 Tracer，不占用 OTel 全局 Provider；
- `OtelAgentHandler`：把 Agent、LLM、Tool、Prompt、Retriever 等事件转换为 Span；
- `OtelWorkflowHandler`：把 Workflow 及组件生命周期转换为 Span；
- `OtelRail`：通过 ReActAgent Rail 补齐 Agent 根 Span 和 LLM Span 生命周期；
- `TracerHandlerRegistry`：让注册后的 Handler 被后续创建的 Session Tracer 使用。

Agent Core 的 `openjiuwen.agent_teams.observability` 已包含更丰富的 Langfuse 属性、Generation、Token Usage 和生命周期实现，但它依赖 Team Span、Team Context 和 Team Runner 生命周期，不能直接作为单 Scheduling Agent 的公共入口。Scheduling Solution 不复制该目录代码，也不直接依赖其私有状态；通用 Langfuse 属性映射应下沉到 `tracer_otel` 的公共扩展点，或由 Agent Core 提供可复用的单 Agent Handler。

当前 Solution 依赖是 `openjiuwen==0.1.16`。实施时应改为当前包实际声明的可选依赖：

```toml
"openjiuwen[observability]==0.1.16"
```

不单独散列声明 OpenTelemetry SDK 和 OTLP Exporter 版本，避免与 Agent Core 支持版本漂移。

## 4. 总体结构

```mermaid
flowchart TB
    EVAL["Evaluation Runner"] -->|"trusted evaluation_context"| RT["Swarm Runtime 请求"]
    MAIN["JiuwenSwarm AgentServer"] --> CFG["Settings / OtelSettings"]
    CFG --> BOOT["SchedulingObservability.bootstrap"]
    BOOT --> INIT["Agent Core init_otel_tracer"]
    BOOT --> REG["TracerHandlerRegistry"]
    REG --> AH["OtelAgentHandler"]
    REG --> WH["OtelWorkflowHandler"]

    MAIN --> FACTORY["create_agent"]
    FACTORY --> RAIL["为三个 Scheduling Profile 注册 OtelRail"]

    RT --> RUNNER["Runner"]
    MEMBER["Room Member 请求"] --> RUNNER
    RUNNER --> SESSION["AgentSession Tracer"]
    SESSION --> AH
    SESSION --> WH
    RAIL --> SESSION

    AH --> EXP["Console / OTLP HTTP Exporter"]
    WH --> EXP
    EXP --> LF["Langfuse OTLP endpoint"]
    LF --> CH["ClickHouse Trace Storage"]
    LF --> UI["Langfuse Trace UI"]
    EVAL <-->|"按 run_id + case_id 查询并保存 Trace 引用"| LF

    RUNNER --> LOG["JSON structured logs"]
    LOG --> STDOUT["stdout / deployment log backend"]
```

关键顺序为：

```text
读取配置
→ 初始化 OTel Tracer
→ 注册 Agent/Workflow Handler
→ 从同一Definition创建并配置三个Profile
→ 为每个 Agent 注册 OtelRail
→ 启动 JiuwenSwarm AgentServer
→ 创建请求 Session 并运行 Agent
→ Langfuse 保存 Trace
→ Evaluation 报告关联 Trace 引用
```

若 Handler 在 Session Tracer 创建之后才注册，该 Session 不会获得 OTel Handler，因此不允许延迟到第一次请求中初始化。

## 5. 代码结构与职责

建议新增：

```text
src/scheduling_agent_solution/
├── observability.py
├── evaluation_trace.py
├── diagnostic_logging.py
├── config.py
├── factory.py
└── swarm_extension/extension.py

tests/unit/
├── test_observability.py
├── test_observability_binding.py
├── test_evaluation_trace.py
└── test_diagnostic_logging.py

deploy/observability/langfuse/             # 本地/集成环境部署资产，生产可迁移至基础设施仓
├── compose.yaml
├── .env.example
└── README.md
```

### 5.1 `observability.py`

只承担适配和生命周期职责：

- 将 Solution 配置转换为 `OtelTracerConfig`；
- 调用 `init_otel_tracer`；
- 用固定名称注册 Agent/Workflow Handler；
- 防止同一进程重复初始化和重复注册；
- 为 Agent 注册 `OtelRail`；
- 测试时注销本模块注册的 Handler；
- 根据后端生成 Langfuse OTLP/HTTP Endpoint 和 Basic Auth Header；
- 输出不含 Secret 的启动状态日志。

它不得：

- 自己维护 Agent/LLM/Tool Span 状态机；
- 读取 Identity Context；
- 把 Trace 内容投影为用户可见进度；
- 捕获并吞掉 OTel 配置错误。

建议接口：

```python
@dataclass(slots=True)
class SchedulingObservability:
    enabled: bool
    _started: bool = False

    @classmethod
    def bootstrap(cls, settings: Settings) -> "SchedulingObservability": ...

    async def bind_agent(self, agent: object) -> None: ...

    def shutdown(self) -> None: ...
```

Handler 名称固定为：

```python
OTEL_AGENT_HANDLER_NAME = "scheduling_otel_agent"
OTEL_WORKFLOW_HANDLER_NAME = "scheduling_otel_workflow"
```

不得使用 Agent Core 保留名称 `tracer_agent` 或 `tracer_workflow`。

### 5.2 `evaluation_trace.py`

定义可信 Evaluation 关联上下文，不接受模型生成这些字段：

```python
class EvaluationTraceContext(BaseModel):
    model_config = ConfigDict(frozen=True, extra="forbid")

    run_id: str
    case_id: str
    dataset: str
    variant: str = "baseline"
    turn_index: int = 0
```

Swarm Evaluation 调用适配层从受信请求元数据读取该结构，并放入 `AgentSession.envs` 的固定键：

```python
SESSION_EVALUATION_TRACE_CONTEXT_KEY = "scheduling.evaluation_trace_context"
```

该上下文不得进入模型消息、ToolCard、Checkpoint 或日程 Adapter。普通用户请求没有该上下文，仍可生成运行 Trace，但不带 Evaluation 标签。

### 5.3 `diagnostic_logging.py`

提供请求级 `ContextVar` 日志上下文，最小字段为：

```text
service
transport
session_id
evaluation.run_id
evaluation.case_id
evaluation.variant
trace_id（取得后）
event
status
error.category
duration_ms
```

日志只写 stdout，由部署平台采集；第一阶段不引入独立日志数据库。日志不得写 Prompt、Completion、Tool Payload、Identity Context 和 Langfuse Secret。

### 5.4 `config.py`

在 `Settings` 中组合 OTel 配置。配置模型负责类型约束和交叉校验，不在启动脚本中手写字符串判断。

### 5.5 `factory.py`

Profile Provider增加可选的`observability`绑定。Agent完成基础配置后调用公共`bind_agent(agent)`；三个Profile都执行绑定，但进程级Handler只注册一次。

### 5.6 `swarm_extension/extension.py`

Extension 在创建 Profile 之前调用 `SchedulingObservability.bootstrap(settings)`，并让同一 AgentServer 内的 Profile 复用实例。AgentServer 退出时先停止接收业务请求，再关闭观测资源。

## 6. 配置设计

建议环境变量：

| 环境变量 | 默认值 | 规则 |
| --- | --- | --- |
| `SCHEDULING_OTEL_ENABLED` | `false` | 本地和测试默认关闭，部署显式开启 |
| `SCHEDULING_OBSERVABILITY_BACKEND` | `langfuse` | `langfuse` 或 `generic_otlp` |
| `SCHEDULING_OTEL_EXPORTER` | `otlp` | `otlp` 或 `console` |
| `SCHEDULING_OTEL_ENDPOINT` | 空 | `otlp` 时必填；不得包含凭据 |
| `SCHEDULING_OTEL_PROTOCOL` | `http` | Langfuse 必须为 `http`；通用 OTLP 可用 `grpc` |
| `SCHEDULING_OTEL_HEADERS` | 空 JSON | OTLP 鉴权 Header JSON，按 Secret 处理 |
| `SCHEDULING_OTEL_SERVICE_NAME` | `scheduling-agent-solution` | 稳定服务名，不拼接用户 ID |
| `SCHEDULING_OTEL_SERVICE_VERSION` | 当前包版本 | 发布版本 |
| `SCHEDULING_OTEL_SAMPLE_RATE` | `1.0` | `0.0` 到 `1.0` |
| `SCHEDULING_OTEL_SCHEDULE_DELAY_MS` | `5000` | BatchSpanProcessor 上报周期 |
| `SCHEDULING_OTEL_EXPORT_TIMEOUT_MS` | `30000` | Export 超时 |
| `SCHEDULING_OTEL_MAX_BATCH_SIZE` | `512` | 最大批量 Span 数 |
| `SCHEDULING_OTEL_MAX_ATTR_LENGTH` | `40960` | 与 Langfuse 内容展示兼容的属性上限 |
| `SCHEDULING_TRACE_CONTENT_MODE` | `redacted` | `redacted` 或 `evaluation` |
| `SCHEDULING_EVALUATION_ALLOW_CONTENT` | `false` | Evaluation 内容采集二次安全开关 |
| `LANGFUSE_BASE_URL` | 空 | Cloud 或自托管 Langfuse 根地址 |
| `LANGFUSE_PUBLIC_KEY` | 空 | Langfuse Project Public Key |
| `LANGFUSE_SECRET_KEY` | 空 | Langfuse Project Secret Key，必须由 Secret 管理器注入 |

内容采集策略：

```text
redacted:
  redact_prompts = true
  redact_completions = true
  tool inputs/outputs = hash or safe summary

evaluation:
  仅允许合成测试身份和合成日程数据
  redact_prompts = false
  redact_completions = false
  tool business inputs/outputs = sanitized plaintext
  credentials and hidden reasoning = always dropped
```

`evaluation` 模式必须同时满足：

```text
SCHEDULING_TRACE_CONTENT_MODE=evaluation
SCHEDULING_EVALUATION_ALLOW_CONTENT=true
```

否则启动失败，不允许只因误配一个变量就上传内容。生产部署策略必须禁止第二个开关。

`SCHEDULING_OTEL_HEADERS` 解析为 `SecretStr` 包装的配置值，转换给 Agent Core 后不得记录原文。配置校验规则：

- `enabled=false` 时不导入 OTel 扩展、不注册 Handler；
- `exporter=console` 时忽略 Endpoint 和 Headers，仅用于本地人工验证；
- `exporter=otlp` 时 Endpoint 必填；
- Headers 必须是字符串到字符串的 JSON 对象；
- HTTP Endpoint 是否补 `/v1/traces` 复用 Agent Core 行为；
- `backend=langfuse` 时只允许 OTLP/HTTP，Endpoint 为 `${LANGFUSE_BASE_URL}/api/public/otel`；
- Langfuse Header 由服务端将 Public Key 和 Secret Key 组成 Basic Auth，并加入 `x-langfuse-ingestion-version: 4`；
- Langfuse Key 不进入 `SCHEDULING_OTEL_HEADERS` 明文示例，不打印最终 Header；
- 配置错误不得静默回退为 Console。

Evaluation 环境示例：

```dotenv
SCHEDULING_OTEL_ENABLED=true
SCHEDULING_OBSERVABILITY_BACKEND=langfuse
SCHEDULING_OTEL_EXPORTER=otlp
SCHEDULING_OTEL_PROTOCOL=http
SCHEDULING_OTEL_SAMPLE_RATE=1.0
SCHEDULING_TRACE_CONTENT_MODE=evaluation
SCHEDULING_EVALUATION_ALLOW_CONTENT=true
LANGFUSE_BASE_URL=http://127.0.0.1:3000
LANGFUSE_PUBLIC_KEY=pk-lf-example
LANGFUSE_SECRET_KEY=__YOUR_API_KEY__
```

## 7. Span 模型

### 7.1 预期层级

```text
agent.scheduling-agent                         INTERNAL
├── llm.<model>                               CLIENT
├── tool.QuerySchedulesTool                   INTERNAL
├── tool.GetScheduleTool                      INTERNAL
├── tool.CreateScheduleTool                   INTERNAL
├── tool.UpdateScheduleTool                   INTERNAL
├── tool.DeleteScheduleTool                   INTERNAL
├── tool.RetrieveSchedulingContextTool        INTERNAL
└── tool.RequestTeamDiscussionTool            INTERNAL
```

若 Agent Core 内部触发 Workflow 事件，则附加 `openjiuwen.workflow.*` Span。Solution 不根据类名手工重建父子关系。

### 7.2 标准属性

直接复用 Agent Core 已输出的属性：

| 属性族 | 用途 |
| --- | --- |
| `gen_ai.*` | 模型、chat/execute_tool 操作和 Tool 名称 |
| `openjiuwen.agent.*` | Agent 名称、调用类型、脱敏后的输入输出 |
| `openjiuwen.workflow.*` | Workflow、组件、状态和耗时 |
| `openjiuwen.trace.id` | Agent Core Trace 标识 |
| `openjiuwen.session.id` | Session 标识 |
| `openjiuwen.invoke_id` | Agent Core 调用节点标识 |
| `openjiuwen.status` | 完成、中断或错误状态 |

为支持 Evaluation 检索，需要在根 Span 及相关子 Span 写入以下低基数或受控属性：

| 属性 | 来源 | 用途 |
| --- | --- | --- |
| `session.id` | `evaluation.run_id` | Langfuse 规范键；把同一 Evaluation Run 的 Case Trace 聚合到一个 Session |
| `langfuse.trace.name` | 固定 `scheduling-evaluation` | 稳定 Trace 名称 |
| `langfuse.trace.tags` | `evaluation`、dataset、variant | Langfuse 筛选 |
| `langfuse.observation.metadata.evaluation.run_id` | 受信上下文 | Run 精确关联 |
| `langfuse.observation.metadata.evaluation.case_id` | 受信上下文 | Case 精确关联 |
| `langfuse.observation.metadata.evaluation.variant` | 受信上下文 | Prompt/模型版本对比 |
| `langfuse.observation.metadata.evaluation.turn_index` | 受信上下文 | 多轮 Case 定位 |
| `deployment.environment.name` | 部署配置 | 区分 evaluation/staging/production |
| `service.version` | 包版本 | 回归版本定位 |

Langfuse 要求需要筛选的 Trace 级上下文传播到相关 Span；因此不能只把 Case ID 写在最后一个根 Span。Agent Core 通用 `tracer_otel` 需要提供公开的 `span_attribute_provider(session)` 或等价扩展点，让 Handler 创建每个 Span 时从当前 Session 读取安全属性。Scheduling Solution 不读取 Handler 私有 `_span_manager` 强行改属性。

以下信息在任何模式下都禁止作为属性：

- Authorization、Cookie、JWT、模型 API Key、OTLP Header；
- 工号、用户 ID、Agent Token；
- Room 消息原文和成员意见原文。

`evaluation` 模式可以记录合成数据中的用户输入、Prompt、Completion、日程标题、时间、Tool 输入输出；记录前仍执行字段级 Sanitizer，递归删除键名匹配 `authorization`、`cookie`、`token`、`secret`、`api_key`、`password` 的字段。模型 `reasoning_content`、隐藏思维过程和系统内部推理事件始终丢弃。

### 7.3 Evaluation Run、Case 与 Trace 的对应关系

```text
Evaluation Run (run_id)
├── Case A (case_id)
│   ├── turn 0 → Trace A-0
│   └── turn 1 → Trace A-1
├── Case B
│   └── turn 0 → Trace B-0
└── Case C
    └── turn 0 → Trace C-0
```

- 一次 Agent 调用产生一条 Trace；
- 多轮 Evaluation Case 可以产生多条 Trace，不强行维持一条跨请求长 Trace；
- `session.id=run_id` 聚合本次 Run；
- `case_id + turn_index` 唯一定位 Case 内调用；
- Evaluation 结果保存 `run_id/case_id/turn_index`，运行结束后通过 Langfuse API 查询对应 Trace ID 并回填 Trace URL；
- 一个 Case 未产生 Trace 时，Evaluation 将其标记为 `TRACE_MISSING`，转而使用同关联字段查询结构化日志。

Evaluation 请求中的关联结构属于可信元数据。模型不能生成或覆盖 `run_id`、`case_id`、`variant`，业务 Tool 也不接收这些字段。

### 7.4 Trace 与用户进度的关系

`progress.py` 中的 `agent.tool_started`、`agent.tool_completed` 等事件用于产品界面展示；OTel Span 用于后端诊断。二者来源可以是同一次 Tool 执行，但不得相互转换或互相依赖：

- OTel 关闭时，用户进度仍正常发送；
- 用户进度发送失败时，OTel Span 仍正常结束；
- Trace 不保存产品界面文案；
- 用户进度不暴露 `trace_id`、Span ID 或内部异常堆栈。

### 7.5 Langfuse 数据展示预期

| Langfuse 对象 | Scheduling 含义 | 主要内容 |
| --- | --- | --- |
| Trace | 一次 Agent 调用 | 请求、最终结果、状态、总耗时 |
| Generation | 一次 LLM 调用 | 模型、Prompt、Completion、Token、耗时、错误 |
| Tool Observation | 一次 Tool 调用 | Tool 名、Sanitized 输入输出、状态、耗时 |
| Span | Prompt、Retriever、Workflow 等内部节点 | 层级、状态和耗时 |
| Session | 一次 Evaluation Run | Run 下所有 Case Trace |

通用 `tracer_otel` 当前能输出基础 `gen_ai.*` 属性，但完整的 Langfuse Generation 展示、Token Usage 和 `langfuse.*` 映射需要通过 Agent Core 公共能力补齐。可以复用 `agent_teams.observability` 中已经验证的语义约定和序列化逻辑，但必须抽取为单 Agent 可用的公共实现，不能从 Scheduling Solution 导入 Team 私有模块。

### 7.6 Trace 与结构化日志分工

| 问题 | 首选证据 |
| --- | --- |
| Agent 为什么选了某个 Tool | Langfuse Trace |
| 哪轮 LLM 开始偏离 | Langfuse Generation |
| Tool 输入或结果是否错误 | Langfuse Tool Observation |
| Agent 是否错误解释 Tool 结果 | Langfuse Trace |
| 服务启动失败、依赖缺失 | JSON 日志 |
| Langfuse 鉴权、Endpoint、网络失败 | JSON 日志 |
| 请求未进入 Runner | 入口 JSON 日志 |
| Trace 丢失或 Exporter 丢弃 | Exporter JSON 日志 |

日志和 Trace 使用相同的 `run_id/case_id/turn_index/session_id`。取得 OTel Trace ID 后也写入后续日志，但日志不能成为 Prompt、Completion 或 Tool Payload 的第二份存储。

## 8. Langfuse 部署与数据存储

### 8.1 组件选择

Evaluation 环境优先使用自托管 Langfuse，使测试 Prompt、Completion 和日程数据保持在受控网络内。快速 PoC 也可以使用 Langfuse Cloud，但必须完成数据分类和外发审批。

自托管 Langfuse 的职责边界：

```text
Langfuse Web       UI、查询和项目管理
Langfuse Worker    异步处理写入事件
ClickHouse         Trace、Observation、Generation、Score 主存储
PostgreSQL         用户、项目、配置等事务数据
Redis/Valkey       队列和缓存
S3/Blob Storage    大对象、多模态内容和导出数据
```

第一阶段只写 Trace/Observation，不要求 Scheduling Agent 使用 Langfuse Prompt Management、Dataset 或 Score API。

### 8.2 配置位置

| 配置 | 建议位置 | 所有者 |
| --- | --- | --- |
| OTel 开关、采样、内容模式 | `scheduling-agent-solution/.env` | Scheduling Agent 部署 |
| Langfuse Base URL、Project Key | Secret 管理器注入 Scheduling Agent | Evaluation 平台管理员 |
| Langfuse 容器和端口 | `deploy/observability/langfuse/compose.yaml` | 本地/集成环境 |
| Langfuse 数据库、对象存储 Secret | `deploy/observability/langfuse/.env`，不提交 Git | 基础设施管理员 |
| 生产 Helm/Terraform | 独立基础设施仓 | 平台团队 |
| Trace 保留与清理策略 | ClickHouse/Langfuse 部署配置 | Evaluation 平台管理员 |

`.env.example` 只保留占位符，不提交 Public/Secret Key、数据库密码和对象存储凭据。

### 8.3 数据保留

建议 Evaluation Project 默认保留 30 天；包含临时敏感测试数据的 Project 缩短为 7 天。清理以 Langfuse/ClickHouse 的受支持机制执行，不由 Scheduling Agent 调用数据库删除。

生产前必须确定：

- Project 访问成员和角色；
- 数据保留天数；
- ClickHouse、PostgreSQL 和对象存储备份策略；
- 是否允许 Cloud；
- 测试数据是否全部为合成数据；
- 删除某次 Evaluation Run 的操作流程。

### 8.4 是否使用 OpenTelemetry Collector

第一阶段采用直连：

```text
Scheduling Agent
→ HTTP/protobuf
Langfuse /api/public/otel/v1/traces
```

满足以下任一条件时引入 Collector：

- 同一 Trace 需要同时写 Langfuse 与 Jaeger/Tempo；
- 不希望 Scheduling Agent 持有 Langfuse Project Secret；
- 需要统一重试、限流、队列、采样或属性转换；
- 多个 Agent 服务统一接入；
- 需要在出口统一过滤敏感字段。

引入后 Agent 只配置 Collector Endpoint，Langfuse Endpoint 与 Basic Auth 移到 Collector 配置；Scheduling 埋点代码和 Evaluation 关联契约不变。

## 9. 执行时序

### 9.1 启动

```mermaid
sequenceDiagram
    participant Main
    participant Settings
    participant Obs as SchedulingObservability
    participant Registry as TracerHandlerRegistry
    participant Factory
    participant Agent

    Main->>Settings: from_env()
    Main->>Obs: bootstrap(settings)
    alt OTel enabled
        Obs->>Obs: init_otel_tracer(config)
        Obs->>Registry: register scheduling handlers
    end
    Main->>Factory: create_agent(..., observability=Obs)
    Factory->>Agent: configure/register tools/skills
    Factory->>Obs: bind_agent(agent)
    Obs->>Agent: register_rail(OtelRail)
    Factory-->>Main: agent
    Main->>Main: start JiuwenSwarm AgentServer
```

### 9.2 请求

```mermaid
sequenceDiagram
    participant Entry as Direct/Room Profile
    participant Session
    participant Runner
    participant Rail as OtelRail
    participant Handler as OTel Handlers
    participant Exporter
    participant Langfuse
    participant Eval as Evaluation Runner

    Entry->>Session: create AgentSession + evaluation_context
    Entry->>Runner: run_agent(_streaming)
    Runner->>Rail: before_invoke
    Rail->>Handler: on_chain_start
    Runner->>Rail: before_model_call
    Rail->>Handler: on_llm_start
    Handler->>Exporter: enqueue LLM Span
    Runner->>Handler: Tool/Workflow lifecycle events
    Handler->>Exporter: enqueue child Spans
    Runner->>Rail: after_invoke / exception
    Rail->>Handler: on_chain_end / on_chain_error
    Handler->>Exporter: enqueue root Span
    Exporter->>Langfuse: OTLP/HTTP batch
    Runner-->>Entry: result
    Eval->>Langfuse: query run_id + case_id + turn_index
    Langfuse-->>Eval: Trace ID / Trace URL
```

## 10. 异常与降级

| 场景 | 行为 |
| --- | --- |
| 显式启用但缺少 OTel 依赖 | 启动失败，提示安装 `openjiuwen[observability]` |
| OTLP Endpoint 或配置非法 | 启动失败，不回退 Console |
| Handler 名称重复 | 视为重复初始化缺陷，启动失败 |
| Langfuse 暂时不可用 | Exporter 自身重试/丢弃，业务请求继续，JSON 日志记录限频错误 |
| Langfuse 返回 401/403 | 业务请求继续；Evaluation 健康检查失败并阻止开始新 Run |
| Evaluation 内容模式未通过双开关 | 启动失败 |
| Sanitizer 发现凭据字段 | 删除字段并记录安全计数，不记录字段值 |
| 单次 Handler 写 Span 失败 | 复用 Core Handler 的异常隔离，业务继续 |
| Agent/LLM/Tool 异常 | 对应 Span 标记 ERROR 并记录脱敏异常；业务仍按原语义返回 |
| 请求取消 | 根 Span/Workflow Span 标记中断或结束，不改变取消结果 |
| OTel 关闭 | 不注册 Handler/Rail，当前行为保持不变 |

业务路径不得通过 `except Exception: pass` 隐藏初始化错误。运行期 Exporter 错误通过限频日志报告，日志不得包含 Headers 或 Payload。

## 11. 并发与生命周期约束

Agent Core 当前的 `TracerHandlerRegistry` 注册的是 Handler 实例，`Tracer.init()` 会向 Handler 写入当前 `trace_id/session_id`；`OtelRail` 也维护进行中的 LLM Span 栈。Scheduling Agent 又会复用 Agent 实例处理并发请求。因此，实现前必须把“两个 Session 并发运行时 Trace 不串线”作为兼容性门禁，而不能只验证单请求 Demo。

验收要求：

- 两个并发 Session 的 `openjiuwen.session.id` 不互换；
- 各自根 Span 下只出现本请求的 LLM/Tool Span；
- 一个请求异常不结束另一个请求的 Span；
- direct与Room Profile并发运行时Span不串线；
- Span Manager 在请求结束后无残留。

如果 `openjiuwen==0.1.16` 未通过该门禁，应先在 Agent Core 将 Handler/Rail 的可变执行态改为 Session/ContextVar 隔离，或提供 Handler Factory，让每个 Tracer 获得独立 Handler。不得在 Scheduling Agent 中使用全局锁串行化所有请求，也不得复制一套 Core Handler 代码规避问题。

关闭方面，当前 `init_otel_tracer()` 只返回 Tracer，没有公开 `TracerProvider.shutdown()` 句柄。Solution 不访问 `_tracer_provider` 等私有属性。第一阶段 `shutdown()` 负责注销自身 Handler；批量 Exporter 的强制 flush 依赖 Agent Core/SDK 正常退出机制。若部署要求严格保证关机前 Flush，应先由 Agent Core 暴露稳定的生命周期句柄，再由 Solution 调用公开的 `force_flush/shutdown`。

## 12. 测试设计

### 12.1 单元测试

- OTel 关闭时不导入、不初始化、不注册、不绑定 Rail；
- Console 和 OTLP 配置正确映射为 `OtelTracerConfig`；
- OTLP 缺 Endpoint、非法协议、非法采样率和非法 Header JSON 拒绝启动；
- Langfuse 后端拒绝 gRPC；
- Langfuse Endpoint 自动使用 `/api/public/otel/v1/traces`；
- Basic Auth 和 `x-langfuse-ingestion-version: 4` 正确生成且不出现在日志；
- `redacted` 模式对 Prompt、Completion 和 Tool Payload 脱敏；
- `evaluation` 内容模式没有二次开关时拒绝启动；
- Sanitizer 在两种模式下都删除凭据和隐藏推理字段；
- Evaluation Context 只能从受信元数据绑定，不进入模型和 Tool 输入；
- `bootstrap()` 只允许成功执行一次；
- 三个Profile均绑定Rail，但Handler只注册一次；
- `shutdown()` 只注销 Scheduling 自己注册的 Handler，不调用 `TracerHandlerRegistry.clear()`；
- 配置和启动日志不包含 Secret。

测试使用依赖注入或 monkeypatch 替换 `init_otel_tracer` 和 Registry，不连接真实 Langfuse。

### 12.2 组件测试

使用 OTel In-Memory Span Exporter 和假的 LLM/Adapter，从 Direct 与 Room Profile 分别执行请求，验证：

- 存在一个 Agent 根 Span；
- LLM Span 为根 Span 子节点且 `SpanKind.CLIENT`；
- Schedule Tool Span 为根 Span 子节点；
- 成功、Tool 异常、LLM 异常和取消均关闭 Span；
- `redacted` 模式下 Prompt、Completion 和 Tool 输入输出中不存在可识别原文；
- Identity Context、Authorization 和 Cookie 从未出现在任意 Span 属性或 Event 中。

另外验证 Langfuse 兼容属性：

- LLM Span 被识别为 Generation；
- Tool Span 被识别为 Tool Observation；
- `session.id` 等于 Evaluation Run ID；
- `run_id/case_id/variant/turn_index` 出现在所有需要筛选的 Span；
- Evaluation 模式能看到合成 Prompt、Completion 和 Tool 业务数据；
- 生产脱敏模式看不到这些内容；
- Token Usage 存在时准确映射，不允许自行估算 Token 或成本。

### 12.3 并发测试

至少并发运行：

1. 两个 Direct Session；
2. 一个 Direct Session 和一个 room_host Session；
3. 一个direct Session和一个room_participant Session；
4. 一条成功请求和一条异常请求。

按第 11 节门禁验证 Trace、Session 和父子关系完全隔离。该组测试是上线阻断项。

### 12.4 人工验证

先用 Console 验证 Span，再用本地 Langfuse 验证最终展示。Langfuse 配置示例：

```dotenv
SCHEDULING_OTEL_ENABLED=true
SCHEDULING_OBSERVABILITY_BACKEND=langfuse
SCHEDULING_OTEL_EXPORTER=otlp
SCHEDULING_OTEL_PROTOCOL=http
SCHEDULING_TRACE_CONTENT_MODE=evaluation
SCHEDULING_EVALUATION_ALLOW_CONTENT=true
LANGFUSE_BASE_URL=http://127.0.0.1:3000
```

启动 Scheduling Agent，使用同一 `run_id` 完成查询成功、Tool 业务冲突、Tool 技术失败、模型失败和多轮澄清各一个 Case。在 Langfuse 中按 Session 打开整个 Run，再逐个检查 Case Trace。人工验证只使用测试账号和合成日程。

联调检查 Service、Trace、Generation、Tool Observation、错误状态、Token、采样、内容模式和脱敏；不要求启动或修改 Swarm。

### 12.5 Evaluation 诊断验收用例

至少准备以下确定性 Case：

| Case | 注入问题 | Langfuse 应呈现 |
| --- | --- | --- |
| `wrong_tool_selection` | 模型选择错误 Tool | LLM 输出与实际 Tool 分支 |
| `invalid_tool_arguments` | 时间或 ID 参数错误 | Tool 输入和校验失败 |
| `adapter_business_conflict` | 日程版本冲突 | Tool 正常结束但业务结果为冲突 |
| `adapter_timeout` | 下游超时 | Tool ERROR、异常类别和耗时 |
| `llm_failure` | 模型调用异常 | Generation ERROR，根 Trace 失败 |
| `incorrect_final_explanation` | Tool 正确、最终解释错误 | Tool 输出与最终 Completion 可对照 |
| `multi_turn_clarification` | 目标不唯一 | 同 Case 多个 turn Trace 聚合在同一 Run |
| `trace_export_failure` | Langfuse 不可达 | 业务继续，日志可按 Case 定位上报失败 |

## 13. 分阶段实施

### 阶段零：Agent Core 公共能力门禁

Scheduling 实施前先确认或补齐 Agent Core 通用 `tracer_otel`：

1. Handler 和 Rail 可变状态按 Session/ContextVar 隔离，并发不串线；
2. 提供公开的 Provider 生命周期句柄，支持 `force_flush()` 和 `shutdown()`；
3. 提供 Session 级安全属性提供器，把 Evaluation Context 写入所有相关 Span；
4. 提供单 Agent 可复用的 Langfuse Observation/Generation 属性映射；
5. 复用统一 Sanitizer，任何内容模式都先删除凭据和隐藏推理；
6. 暴露 In-Memory Exporter 测试注入点。

优先把`agent_teams.observability`中通用的Langfuse语义、Token Usage和序列化能力抽取到公共模块，而不是在Scheduling中复制。阶段零允许修改Swarm/openJiuwen公共扩展点，但不得在Scheduling Package维护私有观测框架。

### 阶段一：Swarm-native Scheduling Trace与日志

1. 增加 `openjiuwen[observability]` 依赖和 OTel 配置模型；
2. 新增 `observability.py`，完成一次初始化、Handler 注册和关闭 Flush；
3. 新增 `evaluation_trace.py`，从受信元数据绑定 Run/Case 上下文；
4. 新增 `diagnostic_logging.py`，统一 JSON 日志关联字段；
5. 三个Scheduling Profile注册并发安全的`OtelRail`；
6. 完成单元、组件和并发门禁测试；
7. 使用 Console 和 In-Memory Exporter 验证。

阶段一完成标准：direct、room_host和room_participant均可产出不串线的统一Trace；日志可按Run/Case关联；关闭OTel后不影响现有行为。

### 阶段二：Langfuse Evaluation 闭环

1. 部署独立 Langfuse Evaluation Project；
2. Scheduling Agent沿Swarm/openJiuwen OTel链路通过OTLP/HTTP导出到Langfuse；
3. 完成 Langfuse Generation、Tool Observation 和 Session 展示映射；
4. Evaluation Runner 传入 `run_id/case_id/variant/turn_index`；
5. Evaluation 报告回填 Trace ID/URL；
6. 跑通第 12.5 节诊断 Case；
7. 验证 `redacted` 与 `evaluation` 两种内容模式。

阶段二完成标准：评测人员可以从失败 Case 一步定位到 Langfuse，并区分模型、Tool、Adapter、编排和 Trace 上报问题。

### 阶段三：Scheduling 下游 Trace

阶段二稳定后，再为 Scheduling Agent 到 Knowledge Service、Schedule IT System 和 Collaboration Gateway 的 HTTP/WSS 客户端增加 CLIENT Span 与 W3C Trace Context 注入。下游是否继续同一条 Trace，取决于下游服务是否实现提取和服务端 Span。

阶段三把Gateway、Knowledge Service和Schedule IT System纳入同一Swarm invocation的分布式Trace；平台通用埋点的进一步演进单独设计和排期。

### 阶段四：Metrics 与日志平台关联

在 Trace 稳定后再评估请求量、LLM/Tool 耗时、错误率等低基数 Metrics，并把 stdout JSON 日志接入统一日志平台。OTel Metrics/Logs SDK 不与阶段一同时引入。

## 14. 验收标准

- `SCHEDULING_OTEL_ENABLED=false` 时，所有现有 Scheduling 测试通过且行为不变；
- `console` 和 `otlp` 两种 Exporter 可配置；
- Langfuse 使用 OTLP/HTTP，Basic Auth 和 Ingestion Version Header 正确且不泄露；
- direct、room_host和room_participant均被覆盖；
- Agent 根 Span、LLM Span、Tool Span 的父子关系正确；
- 成功、异常、取消均无未结束 Span；
- 并发Session和不同Profile之间不串Trace；
- `redacted` 模式不出现用户原文和日程敏感字段；`evaluation` 模式只包含合成测试内容；两种模式都不出现任何凭据和隐藏推理；
- Evaluation Run、Case、Variant 和 Turn 可在 Langfuse 准确检索；
- LLM 显示为 Generation，Tool 显示为 Tool Observation；
- Evaluation 报告能关联 Trace ID/URL，Trace 缺失时能转查结构化日志；
- Langfuse 不可用不影响日程请求，但阻止开始无法观测的新 Evaluation Run；
- 显式启用但配置错误时进程启动失败并给出安全、可操作的错误信息；
- 不修改 Gateway 协议和 Schedule Tool 契约；Swarm 只补公共观测扩展点。

## 15. 最终组件清单

| 组件 | 是否新增 | 部署位置 | 作用 |
| --- | --- | --- | --- |
| Agent Core `tracer_otel` | 扩展 | Python 依赖 | Agent/LLM/Tool/Workflow Span |
| Scheduling `observability.py` | 新增 | Scheduling 进程 | 初始化、配置、注册、关闭 |
| Evaluation Trace Context | 新增 | Scheduling Session | Run/Case/Variant 关联 |
| OTel BatchSpanProcessor | 复用 | Scheduling 进程内存 | 异步批量发送，不持久化 |
| OTLP/HTTP Exporter | 复用 | Scheduling 进程 | 向 Langfuse 上报 |
| Langfuse Web/Worker | 新增部署 | Evaluation 环境 | Trace 接收、处理、查询和 UI |
| ClickHouse | Langfuse 依赖 | Evaluation 环境 | Trace/Observation 持久化 |
| PostgreSQL | Langfuse 依赖 | Evaluation 环境 | 项目和事务数据 |
| Redis/Valkey | Langfuse 依赖 | Evaluation 环境 | 队列和缓存 |
| S3/Blob | 按部署启用 | Evaluation 环境 | 大对象和导出 |
| JSON stdout logs | 新增规范 | Scheduling 进程 | 启动、网络、Exporter 故障诊断 |
| OTel Collector | 第一阶段不引入 | 后续可选 | 多后端转发和统一治理 |

## 16. 参考

- [Langfuse OpenTelemetry 接入](https://langfuse.com/integrations/native/opentelemetry)
- [Langfuse Observability 入门](https://langfuse.com/docs/observability/get-started)
- [Langfuse 自托管架构](https://langfuse.com/self-hosting)
- Agent Core `openjiuwen.extensions.tracer_otel`
- Agent Core `openjiuwen.agent_teams.observability`
