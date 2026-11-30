# Intent Ingestion Agent L2 架构设计

## 1. 设计范围

本文定义 Intent Ingestion Agent 0.1.0 的目标对象模型、模块协作和扩展边界。该 Agent
接收用户已经分层的 Intent 清单，依据缺省或用户提供的 Layer 原则检查树结构与语义
冲突，在需要业务判断时与用户交互，并只在验收通过后交付标准 Intent 清单。

本文覆盖 FEAT-001～FEAT-011。对象和接口表示目标设计；具体 Feature 只有在对应实现、
测试和交付证据完成后才视为可用。

## 2. 逻辑视图

```mermaid
flowchart LR
    U["调用方 / 用户"] --> OA["Intent Ingestion Agent"]
    OA --> S["Intent Ingestion Service"]
    S --> I["材料接入"]
    S --> P["Layer 原则"]
    S --> V["结构与语义验收"]
    S --> F["证据与建议"]
    S --> D["受控目录修订"]
    S --> R["结论与正式结果"]
    S <--> T["任务状态与本地存储"]
    OA <--> J["openJiuwen ReAct Agent / Session"]
    I <--> M["openJiuwen Model"]
    OA <--> RT["openJiuwen AgentApp / Runtime"]
```

`Intent Ingestion Agent` 负责在线交互和自然语言调用；确定性业务行为由
`Intent Ingestion Service` 完成。Runtime 只承载服务协议，不复制领域逻辑。

## 3. 目录与模块

```text
src/intent_ingestion/
├── service.py               # 确定性的意图验收领域服务
├── models.py                # 公共业务对象
├── ingestion/               # Excel、CSV 和可选材料读取
├── defaults/                # 缺省 Layer 原则
├── principles/              # Layer 原则解析
├── validation/
│   ├── structure.py         # 只读树还原和确定性结构检查
│   └── semantic/            # 候选发现和严格复核
├── intelligence/            # 智能能力端口和 openJiuwen Model 实现
├── feedback/                # 证据说明和修改建议
├── revision/                # Finding 约束下的修订草案、校验与应用
├── reporting/               # 结论聚合、正式清单和可选报告
├── storage/                 # 版本化任务和结果保存
└── runtime/                 # 在线 Agent、统一装配和 AgentApp 注册
```

首版材料读取和本地存储均只有一种实现，不建立 Reader 注册表或通用 Repository SPI。
智能分析是外部可替换能力，因此只在 `intelligence/` 保留窄接口。

## 4. 公共对象

### 4.1 输入与任务对象

| 对象 | 核心字段 | 职责 |
|---|---|---|
| `IntentRecord` | `intent_name`、`intent_description`、`layer` | 表示清单中的一行 Intent |
| `InputIssue` | 材料、位置、原因、修复方法 | 表示需要用户修复的输入问题 |
| `TaskRecord` | `work_id`、状态、当前版本、当前基线、材料引用、创建时间 | 表示可恢复任务 |
| `InputVersion` | 版本号、Intent 快照引用、父版本、创建时间 | 表示一次不可变的完整清单输入 |
| `AcceptanceBaseline` | 版本号、原则引用、配置引用、父基线、创建时间 | 表示一次明确的验收标准 |
| `ReviewRound` | 轮次、输入版本、基线版本、状态、检查结果 | 表示一次完整验收 |
| `UserDecision` | 问题引用、决定、说明、输入版本、基线版本 | 表示用户对当前问题的明确判断或补充说明 |
| `TaskState` | 任务、输入版本、基线、验收轮次、用户决议 | 表示进程重启后可完整恢复的任务状态 |

首次任务输入按版本 1 保存。提交完整修订清单会创建新版本；变更 Layer 原则必须由用户
明确确认新的 `AcceptanceBaseline`。旧结论仍可追溯，但不能作为新版本的当前结论。

### 4.2 原则与树对象

| 对象 | 核心字段 | 职责 |
|---|---|---|
| `LayerDefinition` | 层级编号、名称、定义 | 表示原则 Markdown 中的一层 |
| `LayerPrinciples` | 来源、层级定义列表 | 表示本任务采用的 Layer 原则 |
| `LayerNode` | 名称、路径、深度、子节点 | 表示只读 Layer Tree 节点 |
| `LayerTreeSummary` | 隐式根标记、根路径、节点数、各层节点数 | 提供结构检查摘要 |
| `StructureFinding` | 类型、Intent、路径、规则、证据 | 表示确定性结构问题 |
| `StructureCheckResult` | 原则、根节点、摘要、问题列表 | 表示一次只读结构检查的稳定结果 |

系统使用一个不属于业务 Intent 的隐式任务根节点组织多个一级节点。业务树可为二层、
三层、四层或其他由原则定义的深度；父节点本身也可以是可识别 Intent。

### 4.3 语义、反馈和结果对象

| 对象 | 核心字段 | 职责 |
|---|---|---|
| `SemanticCandidate` | 候选 Intent、候选类型、发现证据 | 第一阶段发现的疑似冲突 |
| `SemanticFinding` | 类型、相关 Intent、路径、证据、理由、状态 | 第二阶段复核结果 |
| `CoverageSummary` | 检查范围、完成范围、未执行范围、依赖状态 | 证明语义检查是否完整 |
| `SemanticCheckResult` | 总体状态、两阶段覆盖、候选与 Finding | 表示一次语义检查结果 |
| `FindingFeedback` | 问题引用、位置、证据、解释、建议、是否需用户判断 | 面向用户的说明 |
| `SuggestedAction` | 修改对象、候选动作、依据、预期效果、确认事项 | 表示只供用户判断的非执行建议 |
| `AcceptanceResult` | 结论、运行状态、当前版本、当前基线、活动与已解决问题 | 当前证据的纯聚合结果 |
| `ReviewRoundResult` | 任务、结构结果、语义结果、反馈和当前结论 | 表示一次内部证据一致的完整验收轮次 |
| `FormalResultRef` | 清单路径、格式、SHA-256、可选报告路径 | 指向通过后保存的正式输出 |
| `CatalogChange` | Finding、动作、修改前后 Intent、理由 | 表示一项可审计的目录变更 |
| `CatalogRevisionProposal` | 草案标识、源版本、变更列表 | 表示待确定性校验的修订草案 |
| `CatalogRevisionAudit` | 尝试标识、源版本、Finding、状态、失败原因、可选草案 | 表示一次不可变的修订尝试审计记录 |
| `CatalogRevisionResult` | 草案、目标版本、复验结果 | 表示一次受控修订的完整结果 |

`SemanticFinding.status` 取 `conflict`、`not_conflict` 或 `needs_review`。
`AcceptanceResult.conclusion` 取 `not_accepted`、`needs_review` 或 `passed`。运行失败
通过 `run_status=failed` 单独记录，此时业务结论为空，不能转换成 `passed`。

## 5. 核心接口

### 5.1 领域服务

```python
class IntentIngestionService:
    def create_task(
        self,
        intent_list,
        *,
        layer_principles=None,
        agent_config=None,
        task_description=None,
    ) -> TaskRecord: ...

    def get_task(self, work_id: str) -> TaskRecord: ...
    def check_structure(self, work_id: str) -> StructureCheckResult: ...
    async def check_semantic_conflicts(
        self, work_id: str
    ) -> SemanticCheckResult: ...
    async def run_review_round(
        self, work_id: str
    ) -> ReviewRoundResult: ...
    async def run_revision_round(
        self,
        work_id: str,
        intent_list,
        *,
        layer_principles=None,
        agent_config=None,
        confirm_baseline_change: bool = False,
    ) -> ReviewRoundResult: ...
    async def explain_findings(
        self, work_id: str, finding_ids=None
    ) -> FeedbackResult: ...
    def resume_task(self, work_id: str) -> TaskState: ...
    async def submit_revision(
        self,
        work_id: str,
        intent_list,
        *,
        layer_principles=None,
        agent_config=None,
        confirm_baseline_change: bool = False,
    ) -> TaskState: ...
    # 批量形态：一次原子登记多条裁决；任一项非法整批不落盘；同批内
    # 同一 finding 不得重复；绑定 note（note + finding_id）对称拒绝。
    async def record_decisions(
        self,
        *,
        decisions: Sequence[Mapping[str, Any]],
        fallback_note: str = "",
    ) -> TaskState: ...
    async def record_decision(
        self,
        *,
        decision: str,
        note: str,
        finding_id: str | None = None,
    ) -> TaskState: ...
    async def revise_confirmed_findings(
        self,
        work_id: str,
        *,
        finding_ids: Sequence[str] | None = None,
    ) -> CatalogRevisionResult: ...
    def stop_task(self, work_id: str, reason: str) -> TaskState: ...
    def get_acceptance_result(
        self, work_id: str, *, include_report: bool = False
    ) -> AcceptanceResult: ...
```

这些方法可以被在线 Agent 组合调用，也可以由科技人员直接在 Python 中调用。接口以
业务能力划分，不暴露 HTTP、A2A 或页面协议。

### 5.2 智能能力端口

```python
class CandidateDiscoveryPort(Protocol):
    async def discover(
        self,
        intents: list[IntentRecord],
        tree,
        config,
    ) -> tuple[list[SemanticCandidate], CoverageSummary]: ...


class ConflictReviewPort(Protocol):
    async def review(
        self,
        candidates: list[SemanticCandidate],
        intents: list[IntentRecord],
        tree,
        config,
    ) -> tuple[list[SemanticFinding], CoverageSummary]: ...


class SuggestionPort(Protocol):
    async def suggest(self, finding: SemanticFinding) -> SuggestedAction | None: ...


class CatalogRevisionPort(Protocol):
    async def propose(
        self,
        intents: Sequence[IntentRecord],
        findings: Sequence[FindingFeedback],
        *,
        source_version: int,
        source_baseline: int,
    ) -> CatalogRevisionProposal: ...
```

端口不限定具体厂商、模型、Prompt 或阈值。首版提供
`OpenJiuwenCandidateDiscoverer` 和 `OpenJiuwenConflictReviewer`，两者复用同一个
openJiuwen v0.1.16 `Model`；`OpenJiuwenCatalogReviser` 使用同一模型生成受约束的变更草案。
所有模型结果在解析 JSON 后执行领域对象和当前任务边界校验。科技人员仍可注入
其他实现。候选发现或复核不完整时，受影响范围必须标记为 `needs_review`。

### 5.3 在线 Agent 与 Runtime

```python
class IntentIngestionAgent:
    async def handle(
        self,
        message: str,
        attachments: list | None = None,
        data: dict | None = None,
        *,
        conversation_id: str | None = None,
    ) -> AgentResponse: ...
```

在线 Agent 接收自然语言、附件和结构化输入，并把请求映射到领域服务方法。显式
`operation` 和常用操作表达采用确定性映射；无法确定操作时，由部署时配置的 openJiuwen
`ReActAgent` 解释为受限的操作 JSON。ReAct Agent 不注册 Shell 或文件系统能力，领域
规则也不写入 Prompt。`conversation_id` 对应 openJiuwen `Session`，用于在连续调用中
关联当前任务。

`runtime/factory.py` 是正式装配入口。它根据部署配置创建并注入 openJiuwen `Model`、
两阶段语义检查实现、`ReActAgent`、领域服务、任务存储目录和允许读取的材料目录。
未配置材料目录的真实 Agent 不得注册到 Runtime；响应只返回任务内材料引用，不返回
服务端绝对路径。openJiuwen v0.1.16 会在 INFO 级别记录完整模型输入输出，因此正式
装配缺省在整个进程内关闭模型内容日志，只有部署配置明确允许时才启用。
既有 `start` 只创建任务；新增 `accept` 用于创建任务并在一次请求内完成首轮验收。
两者共用输入材料契约，`accept` 返回 `ReviewRoundResult`，不生成正式交付文件。
`continue` 附带完整修订清单时调用 `run_revision_round()`，同样返回
`ReviewRoundResult`；只提交人工判断、补充说明或恢复任务时，继续返回 `TaskState`。
`revise` 只读取当前版本已经确认的 Finding，生成并校验修订草案；草案合法时形成新输入
版本并立即执行完整复验，返回 `CatalogRevisionResult`。

openJiuwen Runtime 仓库以 v0.1.1 为核验基线，其中可安装的
`openjiuwen-runtime-service` 包版本为 0.1.0。`AgentApp` 注册同一个
`IntentIngestionAgent` 实例，并通过标准消息的 `data` 字段传递结构化参数。
Python 直调和 Runtime 调用必须产生语义一致的状态和错误。本模块不实现独立 HTTP/A2A
Adapter、客户端 SDK、认证或网关。

## 6. 关键处理流程

### 6.1 首次验收

```mermaid
sequenceDiagram
    participant C as 调用方
    participant A as Intent Ingestion Agent
    participant S as Domain Service
    participant P as Principles/Validation
    participant I as Intelligence Ports
    participant T as Task Store

    C->>A: 自然语言 + Intent 清单 + 可选原则
    A->>S: create_task(...)
    S->>T: 保存版本 1 和验收基线
    A->>S: run_review_round(work_id)
    S->>S: check_structure(work_id)
    S->>P: 解析原则并构造只读树
    S->>S: 执行语义冲突检查
    S->>I: 全量候选发现与严格复核
    S->>S: 基于同一语义结果生成反馈
    S->>T: 保存 ReviewRound
    S-->>A: ReviewRoundResult
    A-->>C: 当前结论、证据、建议或待确认项
```

结构失败时仍可返回已确定的问题，但不产生语义通过结论。智能依赖异常时保留确定性
结构结果，语义总体状态为待确认或失败。一次完整验收轮次只调用一次候选发现和一次严格
复核；反馈必须复用该轮语义 Finding，不能为展示建议重新调用智能服务。

严格复核对聚合入口与具体子功能采用统一判定规则：聚合入口承接未指定具体功能或多项组合
需求、明确子功能可以稳定直达具体 Intent 时，二者可以在扁平目录中共存，该可执行分流不
构成冲突。只有同一条用户请求依据现有描述仍可能同时命中两者时，才判定为冲突；证据不足时
返回 `needs_review`。该规则同时用于首次验收和修订后的完整复验。

### 6.2 人工修订与复验

用户只在 Agent 请求业务判断时提交明确决议。提交修订时必须提供完整 Intent 清单。
`run_revision_round()` 先保存新的输入版本；若同时改变 Layer 原则或 Agent 配置，则只
在用户显式确认后保存新的验收基线。随后，服务对新版本执行一次完整结构与语义检查，
复用该轮 Finding 生成反馈并聚合结论，最后返回 `ReviewRoundResult`。

既有 `submit_revision()` 委托 `run_revision_round()` 完成相同处理，但继续返回
`TaskState`，以兼容原有 Python 调用方。一次修订轮次只调用一次候选发现和一次严格
复核，不为反馈展示重复调用智能能力。无效修订或未确认的基线变化不得推进输入版本或
基线版本。任务停止后保留状态，并拒绝新的修订和验收轮次。

### 6.3 受控目录修订

调用方先对当前轮 Finding 提交 `confirm` 决议，再显式调用 `revise`。领域服务只选择与当前
输入版本和基线一致的已确认 Finding，并把这些 Finding 所引用的当前 Intent 记录和对应反馈
交给修订端口；未被 Finding 引用的目录记录不进入模型修订上下文。完整目录仍由领域服务持有，
作为草案一致性、引用范围和版本推进的校验依据。端口返回逐项变更草案，不直接写任务文件。

服务确定性检查每项变更的 `finding_id`、理由、修改前内容和修改后内容，拒绝未确认或过期
Finding、当前目录之外的对象、同一对象重复修改、前置内容不匹配、重复结果和空变更。通过
检查后先保存状态为 `accepted` 的审计记录，再把应用后的完整目录保存为新输入版本，并立即
运行结构和语义复验。模型未形成结构化草案时保存不含草案的 `failed` 记录；结构化草案未通过
确定性校验时保存包含草案、逐项变更和失败原因的 `rejected` 记录。两类失败均不推进当前版本。
复验未通过的新版本仍保留以便追溯，但不能生成正式结果或传给下游作为标准目录。

### 6.4 正式结果

汇总器只读取当前输入版本和当前验收基线下的有效结果与用户决议。存在阻塞问题、待确认
问题、未完成检查或运行失败时，不生成正式清单。只有 `passed` 才按当前输入格式保存
标准 Intent 清单；显式的确认或否定只影响所关联的语义 Finding，确定性结构问题不能
被人工决议覆盖。

验收报告由调用方通过 `include_report=true` 显式请求。报告绑定当前输入版本、当前
验收基线和最新验收轮次，包含运行状态、结论、原因、结构检查是否通过及问题数、语义
检查的 Intent 数量、候选发现覆盖、严格复核覆盖，以及带证据的活动与已解决 Finding。
报告字段从已保存的
当前轮次读取，不重新执行专业检查。缺省不生成报告，逐轮审阅历史不属于交付物。

## 7. 持久化与通信

```text
{storage_root}/tasks/{work_id}/
├── task.json
├── intents.jsonl                 # 兼容 FEAT-001 的首个快照
├── versions/
│   └── v{version}/
│       ├── intents.jsonl
│       └── version.json
├── baselines/
│   └── b{baseline}/baseline.json
├── rounds/
│   └── r{round}.json
├── decisions/
│   └── decisions.json
├── revisions/
│   └── {attempt_id}.json       # accepted/rejected/failed 修订尝试审计
├── materials/
└── results/
    └── {version}-{baseline}/
        ├── intents.csv | intents.xlsx
        └── acceptance-report.json   # 可选
```

模块间使用 Python 方法和上述公共对象通信。本地存储通过临时文件加原子替换更新单个
任务，并在单进程内按 `work_id` 串行化修订、轮次、用户决议、停止和正式结果写入；
失败重试前会隔离未提交的孤立目录。首版不承诺多进程并发写同一任务。跨进程服务通信
由 openJiuwen Runtime 负责。
FEAT-001 创建的旧任务在首次恢复时按输入版本 1、验收基线 1 解释，无需单独迁移。
每轮结果同时绑定输入版本和基线版本；用户确认或否定必须引用当前 Finding，无法关联的
内容只保存为补充说明。停止任务会保留全部文件，并拒绝新的修订、决议和验收轮次。
FEAT-002 的结构检查只读取任务中的 `intents.jsonl` 和原则材料，结果随方法返回而不
写入任务目录；版本化检查结果由后续多轮任务能力统一保存。
FEAT-003 同样只返回候选、覆盖摘要和复核结果。智能端口返回的路径必须属于当前清单，
原始名称和描述不得被改写；响应越界、阶段异常或配置缺失均安全降级为
`needs_review`。
FEAT-004 根据 Finding 内容生成稳定 `finding_id` 和反馈。结构问题使用确定性模板；
确认的语义冲突可使用 `SuggestionPort` 或缺省模板，证据不足与待人工判断的问题不生成
伪确定性方案。反馈调用不修改清单、不保存决议，也不把 Finding 标记为已解决。
FEAT-006 的聚合器不重新运行结构或语义检查，只读取当前版本和基线的最新轮次。
覆盖不完整时结论为待确认，依赖或执行失败时单独返回失败状态。只有 `passed` 才在
`results/v{version}-b{baseline}/` 保存与输入格式一致的清单；报告缺省不生成。
FEAT-007 使用 `AgentResponse` 统一直接调用和 Runtime 调用的结果。预期输入问题返回
`input_required` 和修复动作；意外集成异常只返回异常类型和检查建议，不回显原始异常
文本。Runtime 绑定只注册查询钩子，HTTP 与 A2A 传输能力由 openJiuwen 提供。
FEAT-008 使用 `accept` operation 执行首次完整验收，返回当前任务、输入和基线版本、
结构结果、语义覆盖、问题反馈和当前结论。`start` 继续只创建任务；无效清单不会创建
任务，自定义原则在首轮执行时无效则返回可操作错误并保留可恢复任务标识。`accept`
不会生成正式标准清单，正式结果仍由 FEAT-006 的通过门禁控制。
FEAT-009 使用 `run_revision_round()` 把完整修订保存、结构检查、语义检查、反馈和
结论组织为同一轮结果。在线 `continue` 附带修订清单时返回该完整结果；人工判断、
补充说明和无附件恢复继续使用原有任务状态响应。既有 `submit_revision()` 的签名和
返回类型保持不变，任务持久化格式也不变。
FEAT-010 只在当前结论为 `passed` 时保存正式清单；输出格式跟随当前输入版本。
`include_report=true` 时，可选报告增量包含当前轮次的结构检查摘要、候选覆盖和严格
复核覆盖，并保留带证据的 Finding。该 Feature 不新增方法、结果组件、持久化目录或
逐轮审阅历史交付。
FEAT-011 使用 `revise_confirmed_findings()` 生成带 Finding 关联的修订草案，并为成功、被拒绝和
未形成结构化草案的尝试保存不可变审计记录；只有草案确定性校验通过时才创建新输入版本。
新版本复用既有完整验收和正式结果门禁；原始版本、草案、变更前后内容及失败原因保持可追溯。
在线 Agent 使用显式 `revise` operation 暴露该能力。

## 8. 公共约束

- Intent 清单核心字段为 `intent_name`、`intent_description`、`layer`；
- 首版 Agent 配置只接受已公开字段及其枚举值；无效配置不得进入验收任务；
- 自定义原则使用 Markdown 表格声明连续层级；无效时不得静默回退缺省原则；
- Layer Tree 必须单父、无环、路径唯一，且深度不超过本次原则；
- 同义或重复、描述边界重叠、层级或维度不一致是首版语义检查范围；
- 合理父子关系或共享词语本身不构成冲突；
- 未确认的建议不自动执行，业务边界由用户最终判断；已确认 Finding 可进入受控修订；
- 固定替身只验证契约，不能替代真实智能质量验证；
- 任何不完整、异常或不确定状态都不能产生正式通过结果。

## 9. Feature 验证映射

| Feature | 主要验证对象 | 最小验收 |
|---|---|---|
| FEAT-001 | 输入与任务创建 | Excel/CSV、错误输入、缺省材料、任务查询 |
| FEAT-002 | 原则和树结构 | 二至四层原则、缺父、空段、超深、同名异路 |
| FEAT-003 | 语义冲突 | 三类冲突、合理相似、覆盖摘要、安全降级 |
| FEAT-004 | 证据和建议 | 可追溯说明、证据不足、不自动执行 |
| FEAT-005 | 多轮任务 | 重启恢复、输入版本、基线、决议和停止 |
| FEAT-006 | 汇总和结果 | 三态聚合、运行失败分离、正式输出门禁 |
| FEAT-007 | Agent 与 Runtime | Python 直调、AgentApp、异常与脱敏 |
| FEAT-008 | 首次用户旅程 | 一次请求、缺省/自定义原则、异常不伪通过 |
| FEAT-009 | 修订用户旅程 | 人工决议、完整修订、基线变化和停止 |
| FEAT-010 | 正式交付旅程 | 首次/修订通过、CSV/XLSX、可选报告、非通过门禁 |
| FEAT-011 | 受控目录修订 | 已确认 Finding、变更审计、越界拒绝、新版本复验、A2A 调用 |

每个 Feature 的具体测试命令、路径和证据归其 `plan-and-task.md` 管理。实现完成后必须
运行 Intent Ingestion 全量回归；CodeGraph 影响分析按该 Feature 已接受的治理决定执行，
若获得人工豁免则在验证证据中明确记录。
