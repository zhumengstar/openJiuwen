---
status: draft
scope: data-factory-agent
package_version: 0.1.1
engineering_tag: 0.1.1
updated: 2026-08-11
aligned_with: [FEAT-009, FEAT-010, FEAT-011, FEAT-012, FEAT-013]
implementation: community/finance/workshop/builder/intent-agent-builder/src/data_factory/
---

# Data Factory Agent L2 架构

## 1. 文档范围

说明 Data Factory Agent 0.1.1 版本的内部结构与实现设计。
实现目录：`community/finance/workshop/builder/intent-agent-builder/src/data_factory/`（包版本 `0.1.1`）。

| 文档 | 内容 |
| --- | --- |
| [L1](./L1-architecture.md) | 对外：角色、交互语义、运行循环、上下文管理、协作关系、运行控制 |
| L2（本文） | 对内：组件、上下文、配置、调度、装配、流式事件、工作区治理；与 L1 每章对齐 |
| 发布边界 | [Finance Builder Release Notes](../../../../RELEASE_NOTES.md)；实现与验收以本文及测试为准 |

**事实边界（须同时成立）：**

1. 本包作为**独立进程**运行。进程入口 `python -m data_factory`，读取统一 YAML 部署配置，在同一进程内并列装配 AgentApp 和 A2A 服务端，共享同一个 `DataFactoryAgent` 业务实例（L1 §6.3）。
2. 本包**硬依赖 openjiuwen-core `0.1.16`**（Workflow 阶段编排、大模型调用、A2A 客户端/服务端、Session、Checkpointer）和 **openjiuwen-runtime-service `0.1.0`**（AgentApp、HTTP、SSE 框架、健康检查）。Python `>=3.11.4,<3.14`。本包不修改 openjiuwen-core。
3. 编排入口为 Intent Agent Orchestrator 经 A2A 发送 **Agent Message**（自然语言 + 工作区相对路径 + File Part + Data Part）；**不传 RPC 信封**（`{operation, payload}` 已移除）；**不传 `run_mode` 枚举**（由 Agent 自身 LLM 推断）；**不传 `task_id`**（以 `session_id` 为核心标识）。
4. API key（合成 LLM、质检 LLM、Agent 自身 LLM、embedding）在进程启动时从部署配置或环境变量读取，**不经 Agent Message 传递**，不通过反问索要。
5. 必须使用**持久化 Checkpointer**，不得只使用 `in_memory`；进程启动时校验 Checkpointer 类型，检测到 `in_memory` 时进程报错或以非就绪状态启动（`/health` 返回非 200）；服务重启后同一 `session_id` 必须能恢复已有上下文，恢复失败时返回明确错误，不得静默创建空上下文（L1 §5.2、FEAT-009 VER-004）。
6. **session_id 复用**：A2A contextId = Builder session_id = Agent Core Session ID；Data Factory Agent 禁止自行生成另一套 session_id（L1 §5.1）。
7. 工作区根目录由 **Workspace Context** 传递，产物写入 `testsets/` 语义目录，File Part 临时输入写入 `inputs/` 临时目录（L1 §5.5、§7.4）。
8. AgentApp 不作为 0.1.1 编排入口；`/query` 端点保留但仅供契约一致性验证测试使用；`/reset_conversation` 和 `/health` 用于运维（L1 §6.3）。

## 2. 结构

```mermaid
flowchart TB
    ORCH["Intent Agent Orchestrator"] -->|"A2A Agent Message"| A2AS["A2A 服务端"]
    A2AS -->|"流式事件\n（消息/进度/反问/状态/文件/错误）"| ORCH

    subgraph DFA_PROC["Data Factory Agent 进程"]
        APP["AgentApp\n（/query /reset_conversation /health）"]
        A2AS["A2A 服务端\n（AgentCard + A2AServer）"]
        AGENT["DataFactoryAgent\n业务实例"]

        AMR["AgentMessage\n接收与校验"]
        MIE["模式推断引擎"]
        CLQ["反问检测器"]
        CG["结论生成器"]
        SEE["流式事件发射器"]

        S1["数据合成"]
        S2["数据质检"]
        S3["样本去重"]
        S4["数据集划分"]
        SIM["相似关系识别（共享）"]

        WM["WorkspaceManager"]
        SESS["SessionStore\n+ SessionCleaner"]
    end

    APP --> AGENT
    A2AS --> AGENT
    AGENT --> AMR
    AMR --> MIE
    MIE --> CLQ
    CLQ -->|"反问"| WI["等待输入\nwaiting_input"]
    WI -->|"同 Session 补充"| AMR
    CLQ -->|"无需反问"| S1
    S1 -->|"进程内"| S2
    S2 -->|"进程内"| S3
    S3 -->|"进程内"| S4
    S3 --> SIM
    S4 --> SIM
    S4 --> CG
    CG --> SEE
    AGENT -->|"产物写入 testsets/"| WM
    A2AS -->|"File Part 落盘 inputs/"| WM
    WM --> WS["Session Workspace\ntestsets/ inputs/"]
    AGENT --> SESS

    CORE["openjiuwen-core"]
    CORE -.->|"Python 依赖"| AGENT
    RT["openjiuwen-runtime-service"]
    RT -.->|"Python 依赖"| APP
```

固定规则：

1. 工作区路径模型：`workspace_root` 为多 Session 共享父根（来源见 §5.1），按 `session_id` 隔离为 `session_root = {workspace_root}/{session_id}/`。磁盘写入路径为 `{session_root}/testsets/` 和 `{session_root}/inputs/`。**对外公开的工作区相对路径一律相对 `session_root`**：如 `testsets/main_dataset.xlsx`、`inputs/sample.xlsx`、`requirements/intent_catalog.xlsx`（均不含 `session_id` 前缀，L1 §2.4、§5.5、FEAT-011 VER-005）。跨 Session 隔离通过 `session_id` 子目录保证，不同 Session 的产物互不覆盖。
2. 产物文件写入 `{session_root}/testsets/`，路径记入 `ctx.artifacts`（工作区相对路径，如 `testsets/main_dataset.xlsx`）。
3. File Part 写入 `{session_root}/inputs/`，不直接在内存中消费，不写入 `testsets/`。
4. 配置由 Agent 从进程部署配置注入；阶段之间不传配置。上游模块只把数据与报告（及完整链路下的相近组）传给下游。
5. `similarity` **不在** `MODE_SCHEDULE` 中。去重每次调用；划分仅在 `split.enabled=true` 时复用或重算。
6. 工作区根目录由 Workspace Context 传递，不由 Data Factory Agent 自行指定。

## 3. 组件与代码位置

### 3.1 组件

| 组件 | 做什么 | 读 / 写 | 不做 |
| --- | --- | --- | --- |
| A2A 服务端 | 接收 Agent Message；返回流式事件；接收 A2A 原生取消和 Session 清理通知 | A2A 协议消息 | 业务逻辑 |
| AgentApp | 提供 `/query`（SSE，仅契约验证）、`/reset_conversation`、`/health` 端点 | HTTP 请求 | 生产编排入口 |
| DataFactoryAgent | 共享业务实例；运行循环八步；调用模式推断、反问检测、阶段调度、结论生成 | AgentSessionContext | 阶段算法 |
| AgentMessage 接收与校验 | 解析 Agent Message；拒绝禁传字段；校验 Data Part 白名单 | Agent Message | 模式推断 |
| 普通错路由诊断器 | 按文件内容识别目录、Evaluation 结果、回归集和知识样例；按 `sample_id` 与规范化 Query 生成确定性证据 | 四类工作区材料 → `wrong_route_diagnosis.json` | 修改输入资产；断言模块根因；语义近邻检索 |
| 模式推断引擎 | 使用 Agent 自身 LLM 推断运行模式 | 自然语言、附件 | 工作区写入 |
| 反问检测器 | 检测 4 类反问场景；管理等待输入状态 | AgentSessionContext、Agent Message | 模式推断 |
| 结论生成器 | 使用 Agent 自身 LLM 将结构化结果转为自然语言 | 结构化结果 | 阶段算法 |
| 流式事件发射器 | 发射六类语义事件 | 运行状态、阶段进度 | 业务逻辑 |
| WorkspaceManager | 路径解析与越界拒绝；产物写入 `testsets/`；File Part 落盘 `inputs/` | 工作区文件 | 决定产物内容 |
| Orchestrator（内部） | 经 openjiuwen Workflow 调度阶段 DAG；汇总业务问题；写终态 | AgentSessionContext | 阶段算法；不在阶段内硬编码下一跳 |
| 合成 | 候选集 + `synthesis_report` | 清单、`synthesis` | 质检/去重/划分；`context` 恒为 `""` |
| 质检 | 规则 → 模型；合格集 + `inspection_report` | 清单、待检集、`inspection` | 去重；改 `intentlist` |
| 去重 | 同意图近邻留一；跨意图近邻只记报告 | 合格集、`similarity` → 主集、报告、`similarity_result` | 重做质检 |
| 相似关系识别 | embedding + 余弦阈值 → 相近组 | `similarity` | 独立 run_mode；读合成/质检 LLM |
| 划分 | 默认只交主集；开启则分层且相近同集合 | 主集、`split`、`similarity` | 调度去重阶段 |
| 交付投影 | 按模式检查路径与报告最小列 | ctx.artifacts（相对路径字典）、issues | 改样本 |

### 3.2 状态与终态

状态语义（对应 L1 §5.4）：

| 状态 | 说明 | 进入条件 |
| --- | --- | --- |
| 运行（`running`） | 任务执行中，持续返回进度事件 | Agent Message 受理后 |
| 等待输入（`waiting_input`） | 已发起反问，等待用户补充 | 反问检测触发 |
| 完成（`completed`） | 执行已停止 | 所有阶段完成 / 短路终止 |
| 失败（`failed`） | 发生不可恢复的执行错误 | LLM/embedding 调用失败 / 入口校验失败 |
| 取消（`cancelled`） | 取消请求已被接受，任务因此停止 | A2A 原生取消信号到达 |

状态转换路径：
- `running` → `waiting_input`（反问触发）→ `running`（用户补充后恢复）
- `running` → `completed`（正常完成 / 短路终止）
- `running` → `failed`（不可恢复错误）
- `running` → `cancelled`（取消信号）
- `waiting_input` → `cancelled`（取消信号）
- `waiting_input` → `failed`（等待期间内部错误，如检测 LLM 调用失败）

"完成"状态进一步区分业务结果（仅在 `completed` 时）：

| 业务结果 | 说明 |
| --- | --- |
| `success` | 结果可正常使用 |
| `completed_with_issues` | 存在业务问题（数量不足、划分比例不可行、质检合格集为空），需先读报告再决定是否使用产物 |

调度：`orchestration/graphs.py` 按 `run_mode` 构建 openjiuwen `Workflow`；阶段封装为 `StageNode`（`WorkflowComponent`）。V0 为 DAG：`full_pipeline` 在 inspection 后用条件边短路（`empty_qualified` → end）；图内预留 `iteration` / `max_iterations` 供后续 synth↔inspect 环，**本版不启用回边**。阶段不决定下一跳。

终态落账顺序（Workflow 返回后由 `DataFactoryAgent` 写入）：

1. Workflow / 阶段未捕获异常 → `failed`（payload 含 `error` / `error_type`），结束。
2. 否则若取消信号 → `cancelled`。
3. 否则若业务问题列表非空 → `completed` + `completed_with_issues`。
4. 否则 → `completed` + `success`。

### 3.3 包路径

根路径：`community/finance/workshop/builder/intent-agent-builder/src/data_factory/`。

| 子路径 | 角色 |
| --- | --- |
| `boundary/` | AgentMessage 接收与校验（`agent_message.py`、`validation.py`）、反问检测（`clarifying.py`） |
| `diagnosis/` | 普通错路由多证据关联与只读报告 |
| `agent.py` | `DataFactoryAgent` 业务实例（运行循环、模式推断调用、结论生成调用） |
| `a2a/` | A2A 服务端接线（`server.py`）、AgentCard 声明（`runtime_serve.py`） |
| `context/` | `AgentSessionContext`、`SessionStore`、`SessionCleaner`（`session.py`） |
| `workspace/` | `WorkspaceManager`、路径解析与越界拒绝（`manager.py`） |
| `streaming/` | 流式事件类型定义与发射器（`events.py`） |
| `orchestration/` | `graphs`/`nodes`/`workflow_runner`（openjiuwen Workflow） |
| `stages/` | `STAGES`、`MODE_SCHEDULE`（无 similarity） |
| `synthesis/` | 合成 |
| `inspection/` | 质检 |
| `similarity/` | embedding、引擎 |
| `dedupe/` | 去重 |
| `split/` | 划分 |
| `delivery/` | 交付投影 |
| `constants.py` | 运行模式、拒绝码、状态、会话状态、提示词默认值 |
| `core_bridge.py` | openjiuwen-core LLM 调用桥接 |
| `envconfig.py` | 部署配置加载（YAML → `DeploymentConfig`） |
| `mapping.py` | 字段映射 |

测试：`community/finance/workshop/builder/intent-agent-builder/tests/data_factory/`。
安装入口：`pip install -e ".[data-factory,test]"`（`pyproject.toml`）。

## 4. Agent Session 与运行上下文

### 4.1 AgentSessionContext

替代 0.1.0 的 `TaskContext`。以 `session_id` 为核心标识，不以 `task_id` 为核心。

```text
AgentSessionContext
├── session_id                    # = A2A contextId = Builder session_id
├── status                        # running | waiting_input | completed | failed | cancelled
├── result                        # None | success | completed_with_issues
├── run_mode                      # 推断得出，缺省 full_pipeline
├── agent_message                 # 当前 AgentMessage（最近一次接收）
├── history                       # 消息上下文历史（同 Session 内多次交互）
├── config                        # 非密钥配置（来自 Agent Message Data Part + 内置默认）
│   ├── synthesis | inspection | dedupe | split
│   └── similarity
├── artifacts                     # key → 工作区相对路径
├── similarity_result             # None | §4.4
├── clarifying_question           # None | { scenario, items[] }
├── result_payload                # 结构化结果摘要（供结论生成使用）
├── created_at / completed_at
```

与 0.1.0 `TaskContext` 的关键差异：
- `task_id` 移除，以 `session_id` 为唯一标识。
- `task_status` / `task_result` 改为 `status` / `result`。
- `work_dir` 移除，工作区根目录从 Workspace Context 获取。
- `agent_message` 和 `history` 新增，支持自然语言交互和同 Session 多次交互。
- `clarifying_question` 新增，支持反问状态管理。
- API key 不存入上下文，从进程部署配置或环境变量读取。

配置注入（`_inject_for_stage`）：

- synthesis / inspection / dedupe / split：同名配置块
- dedupe / split：另加 `similarity`（缺省 `{}`）
- API key 不从 `config` 注入，从 `DeploymentConfig` 读取

### 4.2 Agent Message 接收与校验

`AgentMessage` 数据结构（`boundary/agent_message.py`）：

```text
AgentMessage:
  natural_language: str           # 自然语言需求描述
  workspace_paths: list[str]      # 工作区相对路径引用
  file_parts: list[FilePart]      # File Part（文件名 + 字节内容）
  data_part: dict[str, Any]       # Data Part（非密钥配置项）
```

A2A 协议字段到 `AgentMessage` 的映射（L1 §1.9 指定"A2A 字段映射"由 L2 定义）。以下为逻辑字段映射，实际 A2A 协议字段名以 openjiuwen-core `A2AServer` 实际暴露为准，适配层（`a2a/server.py`）负责从协议消息中提取：

| 逻辑字段 | AgentMessage 字段 | 说明 |
| --- | --- | --- |
| A2A 消息文本字段（如 `message.text`） | `natural_language` | 自然语言文本 |
| A2A File Part（`message.parts` 中 type=file） | `file_parts` | A2A File Part → `FilePart(filename, bytes)` |
| A2A Data Part（`message.parts` 中 type=data） | `data_part` | A2A Data Part → `dict[str, Any]` |
| A2A 消息中的路径引用（由适配层从消息元数据或正文中提取） | `workspace_paths` | 工作区相对路径列表（相对 `session_root`） |
| A2A Task `context_id` | `session_id`（传入 `handle_agent_message` 参数） | A2A contextId = Builder session_id |

接收与校验流程（`AgentMessageValidator.validate(message: AgentMessage) -> ValidationResult`）：

1. **解析**：从 A2A 消息中提取自然语言文本、工作区相对路径、File Part、Data Part。
2. **禁传字段检查**：A2A 消息的结构化字段和元数据中包含 `operation`、`run_mode`、`work_id` 等内部领域参数时**拒绝并返回明确错误**（拒绝码 `FORBIDDEN_FIELD`）。检测面限于 A2A 协议的结构化字段和 Data Part 键名，**不扫描**自然语言正文（L1 §2.3、FEAT-010 VER-001）。
3. **Data Part 白名单检查**：Data Part 中包含 API key、连接字符串、服务端绝对路径等凭据或未约定内部参数时**拒绝并返回明确错误**（拒绝码 `FORBIDDEN_DATA_PART`）。白名单允许项包括合成条数、划分比例、阈值等非密钥参数，以及 `lineage_operation`、`diagnosis_operation` 的固定值；两类操作字段互斥。
4. **File Part 接收**：File Part 写入 `inputs/` 临时目录（写入逻辑由 `WorkspaceManager` 实现，FEAT-011）。
5. **路径格式校验**：工作区相对路径格式校验（不做文件存在性检查，存在性在运行循环步骤 4 输入校验中完成）。扩展名白名单检查（如仅允许 `.xlsx`）在步骤 4 入口 schema 校验中完成，步骤 5 仅校验路径不包含越界尝试（如 `../`）。

```text
ValidationResult:
  ok: bool
  code: str | None        # FORBIDDEN_FIELD | FORBIDDEN_DATA_PART | INVALID_PATH
  message: str | None
```

**自然语言与 Data Part 冲突时的优先级**：同一参数在自然语言和 Data Part 中均有提供且值不一致时，以 Data Part 中的结构化值为准（L1 §2.3）。

### 4.3 进程配置与 API key 注入

API key 从进程部署配置或环境变量读取，不从 Agent Message 传递（L1 §4.8、§7.3、§8.2）。

| 模型 | 配置位置 | 何时需要 | 检查时机 |
| --- | --- | --- | --- |
| Agent 自身 LLM | 部署配置 `agent_llm` | 始终需要 | 运行循环步骤 1 |
| 合成 LLM | 部署配置 `synthesis_llm` | 会跑合成时 | 运行循环步骤 5 |
| 质检 LLM | 部署配置 `inspection_llm` | 会跑质检时 | 运行循环步骤 5 |
| embedding | 部署配置 `embedding` | 会跑相似关系识别时 | 运行循环步骤 5 |

- `generator` / `checker` 默认 `llm`。
- 运行时 embedding：`provider=mock` 时使用 `MockEmbedding`（测试桩）；否则使用 `HttpEmbedding`，API key 缺失时直接 `failed`，不降级为 `MockEmbedding`（L1 §4.8、§8.1）。
- API key 缺失时直接 `failed`，不通过反问索要。
- `dataset_split` 且 `split.enabled=false`：不要求 embedding key。
- `generator=llm` / `checker=llm` 时，若 openjiuwen-core 不可用（如 `ImportError`），进程启动失败或以 `failed` 终止，不得静默回退为裸 HTTP 调用（FEAT-001 VER-006）。

### 4.4 `similarity_result`

```text
None | {
  status: "computed",
  groups: [ { group_id: "G1", sample_ids: ["R1", "R2", ...] }, ... ],
  vectors: [ [...], ... ],                 # 与参与计算的样本同序；供去重 centroid 使用
  input_fingerprint: "<sha256 前 16 位>",
  config_fingerprint: "<sha256 前 16 位>",
  produced_by: "dedupe" | "split"
}
```

- `groups` 仅含成员数 ≥ 2 的组；已计算且无近邻时为 `[]`。
- `None` = 尚未计算。**不得**用 `groups == []` 表示尚未计算。
- `vectors` 供**去重**阶段 `same_intent_strategy=centroid` 使用。划分复用 `similarity_result` 时 `vectors` 字段仍存在但不被使用（划分仅用 `groups`）。划分复用的是 `groups`（相近同集合），**不**使用 centroid 策略。

划分复用条件：`status == "computed"` 且输入指纹、配置指纹均一致 → 复用；否则重算并覆盖。

指纹：
- 输入：样本 id 列表 + query 列表
- 配置：`threshold`、`embedding.provider`、`embedding.model`（无 api_key）

### 4.5 Session 清理协议

（L1 §5.3 指定"通知协议和消息格式由 L2 定义"）

Intent Agent Orchestrator 通过 A2A 控制消息通知 Data Factory Agent 清理指定 `session_id` 的 Agent Session。通知经 A2A 协议的控制面消息送达（A2A Task 的 `message.parts` 中 type=data 的控制消息，非业务 Agent Message），由 `a2a/server.py` 接收后调用 `SessionCleaner.cleanup()`。

通知消息格式：

```json
{
  "type": "session_cleanup",
  "session_id": "<session_id>"
}
```

响应格式：

```json
{
  "ok": true,
  "session_id": "<session_id>",
  "cleaned": true
}
```

清理行为（`SessionCleaner.cleanup(session_id: str) -> CleanupResult`）：

1. 清理 Agent Session 的内部上下文（消息历史、运行状态等）。
2. 清理持久化 Checkpointer 中该 `session_id` 的 Session State。
3. **不删除**工作区文件（含 `testsets/` 产物和 `inputs/` 临时文件），依据 L1 §5.3「不删除工作区文件」、L1 §5.5「含 `inputs/` 临时文件」、FEAT-009 #9 / VER-007。
4. 清理操作幂等：对已不存在的 `session_id` 不报错，返回 `cleaned: false`。

Data Factory Agent 宕机或清理失败时，Orchestrator 不阻塞其他子 Agent 的清理。

**过期 Session State 清理策略**（L1 §5.3 指定"持久化 Checkpointer 中残留的过期 Session State 由 L2 定义的清理策略处理"）：

- 持久化 Checkpointer 中的过期 Session State（未收到清理通知的）通过定期扫描清理：默认每 24 小时扫描一次，清理超过 7 天未活跃的 Session State。
- 扫描周期和保留时长通过部署配置项 `session_gc_interval_hours` 和 `session_retention_hours` 配置（见 §5.1）。

**Agent Session 重置**（`/reset_conversation`）：

- 只清理指定 Agent Session 的内部上下文（消息历史、运行状态）。
- 不删除 `testsets/` 产物文件。
- 不删除 `inputs/` 临时文件。
- 不影响其他 Agent 的 Agent Session。
- 不删除 Builder Session。

### 4.6 `inputs/` 临时文件清理策略

（L1 §5.5 指定"inputs/ 临时文件的任务结束后清理策略由 L2 定义"）

| 事件 | `inputs/` 文件处理 | `testsets/` 文件处理 |
| --- | --- | --- |
| 任务完成（`success` / `completed_with_issues` / `failed` / `cancelled`） | 保留 | 保留 |
| Agent Session 重置（`/reset_conversation`） | 保留 | 保留 |
| Agent Session 清理（Orchestrator 通知） | 保留 | 保留 |
| 进程重启 | 保留 | 保留 |

设计依据：同一 Agent Session 内可能有多次交互（如反问恢复、续旧任务），用户可能在后续消息中引用之前上传的文件；因此任务完成后不删除 `inputs/` 文件。Session 清理时也不删除 `inputs/` 文件（L1 §5.3「不删除工作区文件」、L1 §5.5「含 `inputs/` 临时文件」）。工作区文件生命周期由用户决定，Agent 不管理文件清理（L1 §5.5）。

### 4.7 样本数据集字段与意图清单

**标准意图清单**（L1 §4.10）：

| 字段名 | 是否必需 | 含义 |
| --- | --- | --- |
| `intent_name` | 必需 | 正式意图名称；全局唯一 |
| `intent_description` | 必需 | Intent 的业务含义、适用范围和排除边界 |

意图清单可通过工作区相对路径引用（如 `requirements/intent_catalog.xlsx`），公开格式为 `.xlsx`（L1 §4.11）。

**样本数据集字段**（L1 §4.11）：

| 字段名 | 含义 | 空值约束 | `.xlsx` 编码 |
| --- | --- | --- | --- |
| `query` | 当前轮需要识别的用户表达 | 不允许空 | 非空文本单元格 |
| `context` | 当前表达之前的对话上文 | 无上文时为空 | 空单元格表示无上文 |
| `intentlist` | 本条样本对应的意图列表 | 不允许空列表（≥1） | 合法 JSON 数组字符串，如 `["查余额"]`；不接受 Python `repr`（如 `['查余额']`）或单引号替换旁路 |

表头固定为 `query,context,intentlist`。公开格式为 `.xlsx`。

`intentlist` 元素顺序不作为"相同意图"判定依据（按意图名集合比较）。`intentlist` 为 `[]`、非数组、或 `query` 为空，均视为不满足公开契约（处理方式见 §11.7 异常矩阵）。

## 5. 配置

### 5.1 部署配置

统一 YAML 文件，进程启动时加载（`envconfig.py` → `DeploymentConfig`）。

```text
DeploymentConfig:
  listen_address: str              # 进程监听地址（如 "0.0.0.0:8080"）
  static_service_address: str      # 对外服务地址
  persistence_root: str            # 持久化状态根目录（Checkpointer 存储）
  workspace_root: str              # 共享工作区根目录（多 Session 父根）。来源优先级：同进程 Runtime 父根注入 / `DF_WORKSPACE_CONTEXT_ROOT` / DeploymentConfig YAML。跨进程 A2A 以 `contextId = builder_session_id` + 上述共享父根解析 `{parent}/{session_id}/`；宿主绝对路径仅允许受信调用方（webui-backend / orchestrator）经 TrustedBuilderContext 进程内注入会话工作区 W1，不得作为普通 Agent Message metadata 的可信输入。公共 Workspace Context 仅交换相对 locator（finance_builder_base / Runtime FEAT-002）。父根缺失时进程启动失败（L1 §5.5、FEAT-009 #11）。
  session_gc_interval_hours: 24    # 过期 Session State 扫描周期
  session_retention_hours: 168     # Session State 保留时长（7 天）
  synthesis_llm:                   # 合成 LLM 配置
    api_key: str
    model: str
    base_url: str | None
    timeout_sec: 120             # LLM 调用超时（秒），默认 120
    max_retries: 3               # 最大重试次数，默认 3
  inspection_llm:                # 质检 LLM 配置
    api_key: str
    model: str
    base_url: str | None
    timeout_sec: 120
    max_retries: 3
  agent_llm:                     # Agent 自身 LLM 配置（独立于合成/质检）
    api_key: str
    model: str
    base_url: str | None
    timeout_sec: 120
    max_retries: 3
  embedding:                       # embedding 配置（去重与划分共用）
    provider: str | None
    api_key: str
    base_url: str | None
    model: str | None
    timeout_sec: 120              # embedding 调用超时（秒），默认 120
    max_retries: 3                # 最大重试次数，默认 3
    batch_size: int | None
  prompts:                         # 提示词配置（均可选，缺省使用内置默认）
    synthesis: str | None
    inspection: str | None
    mode_inference: str | None
    conclusion_output: str | None
```

API key 从部署配置 YAML 读取或从环境变量读取，不经 Agent Message 传递（L1 §4.8、§8.2）。

### 5.2 `synthesis`

非密钥配置来自 Agent Message Data Part 或工作区内配置文件，缺省使用内置默认。

```text
{
  default_target_count: 5,                 # 别名 target_count
  per_intent_targets: { "<name>": <int> }, # 别名 intent_targets
  style: {
    name: "plain",
    description: "使用简洁、直接的口语句式，不含敬语堆叠"
  },
  prompt: null | string,                   # null → 内置默认系统提示（开发者配置，不通过 Data Part 传入，L1 §4.8）
  max_query_chars: 20,                     # 别名 max_query_length
  generator: "llm" | "mock" | "shortfall"  # 默认 llm；非法 → llm。开发者配置（测试桩），不通过 Data Part 传入（L1 §3.2）
}
```

合成 LLM 的 API key、model、base_url 从部署配置 `synthesis_llm` 读取。

默认系统提示要点（全文见 `synthesis/config.py`）：手机银行 App 口语；嵌入句式；每条 ≤ `max_query_chars`；紧扣意图；只输出 query；条间有差异；不编造完整卡号/证件号。

字数硬约束作用于 `LlmGenerator`：空串丢弃；超长丢弃、不截断。mock / shortfall 保留做测试桩用，不做字数过滤。

任意图实际条数 < 目标 → `shortfall` → `synthesis_shortfall` → `completed_with_issues`；**不停**后续阶段。

**三种条数语义**（FEAT-002）：

| 术语 | 含义 |
| --- | --- |
| 目标条数（target_count） | 合成配置解析后，向生成器（LLM/mock）发出的每个意图应生成条数 |
| 生成条数（generated_count） | 生成器实际返回的、进入候选样本集落盘前的样本数（按意图计） |
| 最终交付条数（delivered_count） | 本阶段写出候选样本集后，按意图统计的落盘条数 |

配置中的「每意图条数」表示目标条数，不是「最终一定恰好落盘这么多」的保证。

### 5.3 `inspection`

```text
{
  completeness_description: "<字符串>",  # 别名 explanatory_description
  prompt: null | string,
  checker: "llm" | "mock"                # 默认 llm；别名 generator；非法 → llm。开发者配置（测试桩），不通过 Data Part 传入（L1 §3.2）
}
```

质检 LLM 的 API key、model、base_url 从部署配置 `inspection_llm` 读取。

默认 `completeness_description` 原文：

> 表达完整指：用户当前轮 query 是一句可独立理解的请求或陈述，不因明显截断、占位残缺或仅有语气词而无法判断其业务意图。若 query 以未完成的半截话结束、仅含省略号/占位符、或缺少理解意图所必需的关键对象且无法从字面补全，则判为不完整。

顺序：规则 → 模型；规则失败则不调模型。不修改 `intentlist`。

| 原因码 | 产生位置 |
| --- | --- |
| `rule_intent_miss` | 规则：`intentlist` 空或不在清单 |
| `model_incomplete` | 模型：不完整 |
| `model_intent_mismatch` | 模型：意图不符；或模型未给有效 reason 时的回落 |

合格集为 0：阶段正常结束；`inspection_empty_qualified`；编排 `stop=True`，不再跑去重与划分。

### 5.4 去重与相似

```text
dedupe: {
  same_intent_strategy: "shortest" | "centroid"   # 默认 shortest
}

similarity: {
  threshold: 0.85,
  embedding: {
    provider: <提供方字符串>,
    base_url: null | string,
    model: null | string,              # 进入 config_fingerprint
    timeout: null | int,              # 进入 config_fingerprint（实际从 DeploymentConfig.embedding.timeout_sec 读取）
    batch_size: null | int,
    aliases: { "<query>": "<canon>" }  # 仅 MockEmbedding 测试桩
  }
}
```

`similarity.embedding` 中的 `api_key` 不从业务 config 读取，统一从 `DeploymentConfig.embedding.api_key` 读取（L1 §4.8：凭据不经 Agent Message 传递）。`provider`、`base_url`、`model`、`timeout`、`batch_size` 同样从 `DeploymentConfig.embedding` 读取（L1 §4.8：embedding 配置为进程部署配置），不经 Agent Message Data Part 传入。业务 config 中仅 `threshold` 为用户可配置项（L1 §3.2）；`aliases` 仅用于 `MockEmbedding` 测试桩。

去重与划分共用同一套相似关系识别配置及同一 embedding，不得各自再配一套（L1 §4.8）。

去重并列规则（L1 §4.6.3 指定"并列规则见 L2"）：

- `shortest` 策略：当多条样本的 `query` Unicode 字符数相同时，保留 `sample_id` 最小的一条（`R{n}` 中 `n` 最小）。
- `centroid` 策略（L1 §4.6.3 指定"见 L2"）：计算组内所有样本 embedding 向量的质心（均值向量），保留欧氏距离最小的一条；距离相同时保留 `sample_id` 最小的一条；无 `vectors` 时回落 `shortest`。

| `same_intent_strategy` | 行为 | reason |
| --- | --- | --- |
| `shortest`（默认） | 最短 `query`；并列更小 `sample_id` | `same_intent_near_dup_keep_shortest` |
| `centroid` | 离组内质心欧氏距离最近；无 `vectors` 则回落 shortest | `same_intent_near_dup_keep_centroid` |

跨意图近邻：主集全留，只记报告。

样本 id（进程内）：`R{n}`（数据行从 1 起）。合格集可不含 `sample_id`。
**对外交付**的主集 / train / val / test **表头仅** `query,context,intentlist`；`sample_id` 不落盘。

去重步骤：调 `run_similarity`（写入含 `vectors` 的 `similarity_result`）→ 同意图按策略留一 → 跨意图记报告 → 写主集与去重报告。

### 5.5 `split`

```text
{
  enabled: false,
  ratios: { train: 0.6, val: 0.2, test: 0.2 }  # val 别名 validation
}
```

`enabled=false`：不调相似识别；交主集 + 划分报告（说明未开启）。

`enabled=true`：

1. 按 §4.4 复用或重算 `similarity_result`（重算 `produced_by=split`）
2. 可行性：`target[k]=floor(N*ratio[k])`；若某 `ratio>0` 且 `target=0`，或 `sum(targets)=0`，或最大原子单元 > `max(targets)` → 不可行
3. 不可行：不写三套集；`split_ratio_infeasible`；仍交主集 + 报告
4. 可行：相近组为原子单元；stratum = 单元内意图名并集（多意图样本不拆到单个意图）；按 `(size 降序, min sample_id)` 分配；余数 train→val→test 各 +1；写出三套集 + 报告

### 5.6 Agent 自身 LLM 与提示词配置

Agent 自身 LLM 独立于合成/质检 LLM，选型标准为指令遵循和推理能力（L1 §4.8）。四类提示词均为开发者配置类，内置默认值，支持开发者通过部署配置覆盖。

| 提示词 | 配置位置 | 何时需要 | 变量 | 默认值位置 |
| --- | --- | --- | --- | --- |
| 合成提示词 | 部署配置 `prompts.synthesis` | 会跑合成时 | 句式名称、句式描述、最大字符数 | `synthesis/config.py` |
| 质检提示词 | 部署配置 `prompts.inspection` | 会跑质检时 | 意图清单文本、完整性判定说明 | `inspection/config.py` |
| 模式推断提示词 | 部署配置 `prompts.mode_inference` | 始终需要 | Agent Message 自然语言内容、可用运行模式列表 | `constants.py` |
| 结论输出提示词 | 部署配置 `prompts.conclusion_output` | 始终需要 | 结构化结果（样本数量、过滤统计、文件路径、异常状态） | `constants.py` |

### 5.7 提示词变量合法性校验

来源于用户输入的变量在注入提示词前必须做合法性校验（L1 §4.8）：

| 变量 | 校验规则 | 校验失败处理 |
| --- | --- | --- |
| 最大字符数（`max_query_chars`） | 正整数，范围 1-200 | 使用内置默认值 20 |
| 句式名称 | 非空字符串 | 使用内置默认 "plain" |
| 句式描述 | 非空字符串 | 使用内置默认描述 |
| 完整性判定说明 | 非空字符串 | 使用内置默认说明 |

必需输入缺失（如意图清单引用未提供）不由变量校验处理，由反问机制处理（见 §10）。

### 5.8 配置参数合法性校验

来源于用户输入的配置参数在注入阶段前必须做合法性校验：

| 参数 | 校验规则 | 校验失败处理 |
| --- | --- | --- |
| 合成条数（`default_target_count`） | 正整数 | 使用内置默认值 5 |
| 相似度阈值（`threshold`） | 0-1 浮点数 | 使用内置默认 0.85 |
| 划分比例（`ratios`） | 各比例 ≥ 0 且总和 = 1.0 | 不划分，标记 `completed_with_issues`（L1 §1.8） |
| 去重保留策略（`same_intent_strategy`） | `shortest` 或 `centroid` | 使用内置默认 `shortest` |

### 5.9 提示词注入防护

Agent 自身 LLM 解析的自然语言内容、合成和质检 LLM 输入的意图清单与样本内容均视为不可信数据（L1 §7.3）。提示词使用结构化分隔符将系统指令与用户数据隔离，不在提示词中拼接用户数据为可执行指令。

## 6. 运行循环与模式调度

### 6.1 八步运行循环

`DataFactoryAgent.handle_agent_message(message: AgentMessage, session_id: str) -> AsyncIterator[StreamingEvent]` 的运行循环（对应 L1 §4.1）：

**确定性前置操作**：完成 Agent Message 校验和 Session 恢复后，若
`diagnosis_operation="diagnose_wrong_routes"`，则在步骤 1 前执行只读诊断。
输入按文件内容识别，必须恰好包含一个当前 Intent CSV、一个 Evaluation
`result.jsonl`、一个带 `samples` 的回归 JSON 和一个知识 JSONL。诊断按
`sample_id` 关联逐样本结果与 Query，只对 `matched=false` 且同时具有 expected /
predicted 标签的普通错路由统计规范化后的完全相同 Query 知识证据。缺失、歧义
或不可解析输入返回 `status=unknown` 和明确 issue，不回退到通用 pipeline。

报告包含来源 digest、错路由计数、混淆对、相关 Intent 知识覆盖、完全相同
Query 的 expected/predicted/conflict/missing 分类和有界案例；案例只保存
`sample_id`、标签与规范化 Query 的 SHA256，不保存 Query 原文。该结果是观察
证据，不是模块级根因，不修改任何输入或 manifest。完全相同 Query 未命中只表示
该方法无法归因，不构成知识缺陷证据；报告必须禁止把 Evaluation Query 复制进
知识样例，并明确自动数据修改不被授权。

1. **凭据检查**：检查 Agent 自身 LLM 的 API key 是否就绪（来源见 §4.3）；不就绪时直接 `failed`，不反问。
2. **目标理解**：使用 Agent 自身 LLM 解析 Agent Message 的自然语言内容，识别数据准备需求和引用的文件资源。若 LLM 无法确定续旧 vs 新建或附件用途，触发反问（见 §10.1 `continue_or_new` / `attachment_conflict` 场景）。
3. **运行模式推断**：使用 Agent 自身 LLM 和模式推断提示词，根据消息内容推断运行模式（见 §6.2）；模式不清时默认 `full_pipeline`，不反问。
4. **输入校验**：检查该模式所需输入是否齐备（意图清单引用、输入样本集等）；不齐备时发起反问（见 §10），**跳过后续 schema 校验**；反问恢复后重新执行步骤 4 时再走完整校验。齐备时进一步做入口 schema 校验：意图清单校验 `intent_name`、`intent_description` 字段存在性（L1 §4.10）；样本集校验 `query`、`context`、`intentlist` 字段存在性和 `intentlist` 可解析为非空 JSON 数组（L1 §4.11）。整表不可解析或字段不满足约束时直接 `failed`（L1 §8.1）——发射错误事件并终止，**不进入步骤 5-8**；质检阶段执行中发现行级字段违约由质检过滤（见 §11.7 异常矩阵）。
5. **阶段凭据检查**：检查该模式所需阶段 LLM/embedding 的 API key 是否就绪（来源见 §4.3）；不就绪时直接 `failed`，不反问。
6. **阶段调度**：按运行模式调度内部阶段执行，执行过程中持续返回流式进度事件。
7. **结果观察**：观察各阶段返回的事实（路径、数量、异常）；根据事实决定是继续、短路终止还是标记问题。
8. **自然语言输出**：使用 Agent 自身 LLM 和结论输出提示词，将结构化结果转换为自然语言结论 + File Part 返回。

**反问恢复**：步骤 2 或步骤 4 发起反问后，任务进入 `waiting_input` 状态。用户补充信息到达后，Agent 从步骤 2 重新开始（重新理解包含补充信息在内的完整 Agent Message），不跳过已执行步骤。

**短路终止与输出**：步骤 7 触发短路终止（如质检合格集为空）时，跳过后续阶段调度，直接进入步骤 8 输出自然语言结论（含问题说明），标记 `completed_with_issues`。

**内部工具**（L1 §4.5 指定"具体工具名称和方法签名由 L2 定义"）：

| 工具 | 方法签名 | 职责 | 所属步骤 |
| --- | --- | --- | --- |
| `AgentMessageValidator` | `validate(message) -> ValidationResult` | 禁传字段检查、Data Part 白名单 | 步骤 2 前 |
| `ModeInferenceEngine` | `infer(natural_language, file_parts) -> RunMode` | 运行模式推断 | 步骤 3 |
| `ClarifyingQuestionDetector` | `detect(context, message) -> Optional[ClarifyingQuestion]` | 反问检测 | 步骤 2、4 |
| `ConclusionGenerator` | `generate(structured_result, run_mode) -> str` | 自然语言结论生成 | 步骤 8 |
| `StreamingEventEmitter` | `emit(event: StreamingEvent) -> None` | 流式事件发射 | 步骤 6-8 |
| `WorkspaceManager` | `write_artifact(session_id, filename, data) -> str` | 产物写入 `testsets/`（返回工作区相对路径，不含 `session_id` 前缀） | 步骤 6 |
| `WorkspaceManager` | `write_file_part(session_id, file_part) -> str` | File Part 落盘 `inputs/`（返回工作区相对路径，不含 `session_id` 前缀） | 步骤 2 前 |
| `WorkspaceManager` | `validate_path(path) -> bool` | 路径越界拒绝 | 步骤 2、4 |
| `diagnose_wrong_routes` | `diagnose_wrong_routes(sources) -> dict` | 联合四类材料生成只读、无 Query 原文的诊断报告 | 通用八步前 |
| `SessionCleaner` | `cleanup(session_id) -> CleanupResult` | Agent Session 清理 | §4.5 |

### 6.2 模式推断实现

`ModeInferenceEngine.infer(natural_language: str, file_parts: list) -> RunMode`

使用 Agent 自身 LLM 和模式推断提示词，将自然语言内容和可用运行模式列表作为输入，输出推断的运行模式。

判定规则（L1 §4.3）：

| 判定条件 | 推断结果 | 示例 |
| --- | --- | --- |
| 消息明确提到只跑某一阶段 | 对应单阶段模式 | "这批样本只跑质检" → `data_inspection` |
| 消息描述完整数据准备流程 | `full_pipeline` | "用这个意图清单从零合成数据并划分" → `full_pipeline` |
| 消息未明确指定单阶段，也未明确描述完整流程 | `full_pipeline`（默认），在结论中说明 | "帮我准备一份训练数据" → `full_pipeline` |

附件不能单独决定运行模式。消息中附带的样本集等专属输入仅作为"已明确声明单阶段意图"的佐证；如果消息文本本身没有声明单阶段意图，即使附带了专属输入也不推断为单阶段模式。

### 6.3 模式调度表

| `run_mode` | 阶段顺序 |
| --- | --- |
| `full_pipeline` | synthesis → inspection → dedupe → split |
| `data_synthesis` | synthesis |
| `data_inspection` | inspection |
| `sample_dedupe` | dedupe |
| `dataset_split` | split |

单阶段只跑上表阶段。

**唯一会 `stop` 后续阶段的业务条件：** `inspection_empty_qualified`。
`synthesis_shortfall`、`split_ratio_infeasible` 只记问题，不 `stop`。

### 6.4 短路与终态

| 条件 | 处理 |
| --- | --- |
| 所有阶段正常完成 | `completed` + `success` |
| 质检合格集为空 | 短路终止后续阶段，`completed` + `completed_with_issues` |
| 主数据集规模不满足划分比例 | 继续完成（不划分），`completed` + `completed_with_issues` |
| LLM/embedding 调用不可恢复失败 | `failed` |
| 取消信号到达 | `cancelled` |
| 输入信息不足 | 进入 `waiting_input`，发起反问 |

### 6.5 按运行模式的输入必需性

（对应 L1 §3.3）

| 用户输入 | `full_pipeline` | `data_synthesis` | `data_inspection` | `sample_dedupe` | `dataset_split` |
| --- | --- | --- | --- | --- | --- |
| 标准意图清单 | 必需 | 必需 | 必需 | 不需要 | 不需要 |
| 待检样本集 | 不需要（链路内由合成产出） | 不需要 | 必需 | 不需要 | 不需要 |
| 待去重样本集 | 不需要（链路内由质检产出） | 不需要 | 不需要 | 必需 | 不需要 |
| 待划分主数据集 | 不需要（链路内由去重产出） | 不需要 | 不需要 | 不需要 | 必需 |
| 合成配置 | 按需 | 按需 | 不需要 | 不需要 | 不需要 |
| 质检配置 | 按需 | 不需要 | 按需 | 不需要 | 不需要 |
| 去重配置 | 按需 | 不需要 | 不需要 | 按需 | 不需要 |
| 划分配置 | 按需（默认不划分） | 不需要 | 不需要 | 不需要 | 按需（默认不划分） |

- **按需**：本模式会用到该项时再传。未传时使用内置默认（见 §5）。
- **不需要**：本模式不用该项；传入可忽略。
- 完整链路中，各阶段样本在同一次任务内自动衔接，调用方无需再传中间数据集。
- 开发者配置类参数（合成 LLM、质检 LLM、Agent 自身 LLM、embedding、各类提示词）的必需性见 §4.3，不经 Agent Message 传递。

### 6.6 内部模块接口

四个阶段模块与共享相似关系识别运行在同一进程内，通过进程内调用衔接，不使用 A2A（L1 §4.7）。完整链路下的主要传递：

| 上游 | 下游 | 主要传递内容 |
| --- | --- | --- |
| 数据合成 | 数据质检 | 候选样本集 |
| 数据质检 | 样本去重 | 合格样本集、质检报告 |
| 样本去重 | 相似关系识别 | 待识别样本集；取得相近组 |
| 样本去重 | 数据集划分 | 主数据集、去重报告；完整链路下可附带相近组 |
| 数据集划分 | 相似关系识别 | 当无现成相近组时，传入主数据集以生成相近组 |
| 数据集划分 | （任务结果，经 Agent 对外返回） | 主数据集；若开启划分则含训练集、验证集、测试集 |

单阶段模式下，由 Agent 直接将输入交给对应模块；模块产出再经 Agent 对外返回，不隐式串联未请求的其他阶段模块。单阶段划分需要相近组时，可调用相似关系识别共享能力，仍不调度样本去重模块。

## 7. 流式事件

### 7.1 六类语义事件

（对应 L1 §2.5，L1 §6.3 指定"事件 JSON 格式由 L2 定义"）

`StreamingEventEmitter`（`streaming/events.py`）发射六类语义事件：

| 语义 | 类型字段 | 说明 |
| --- | --- | --- |
| 消息 | `message` | 面向用户或上游 Agent 的文本增量 |
| 进度 | `progress` | 当前阶段、已完成数量和总量 |
| 反问 | `clarifying_question` | 需要用户补充材料或确认的事项 |
| 状态 | `status` | 运行、等待输入、完成、失败、取消 |
| 文件或数据 | `file` | 工作区相对路径 |
| 错误 | `error` | 不含敏感信息的技术错误摘要和可执行处理建议 |

### 7.2 事件 JSON 格式

```json
// 消息事件
{"type": "message", "content": "<文本增量>"}

// 进度事件
{"type": "progress", "stage": "<synthesis|inspection|dedupe|split>", "completed": <int>, "total": <int>, "detail": "<可选描述>"}

// 反问事件
{"type": "clarifying_question", "scenario": "<missing_required_input|resource_unreachable|continue_or_new|attachment_conflict>", "items": [{"field": "<字段名>", "reason": "<说明>"}]}

// 状态事件
{"type": "status", "status": "<running|waiting_input|completed|failed|cancelled>", "result": "<success|completed_with_issues|null>"}

// 文件或数据事件
{"type": "file", "path": "<工作区相对路径>"}

// 错误事件
{"type": "error", "code": "<错误码>", "message": "<不含敏感信息的摘要>", "suggestion": "<可执行处理建议>"}
```

错误事件不得包含完整 Prompt、模型内部推理、凭据、完整敏感用户原文或服务端绝对工作目录（L1 §7.1、§7.3）。

### 7.3 非流式（invoke）行为

非流式调用（`DataFactoryAgent.invoke(message: AgentMessage, session_id: str) -> InvocationResult`）：

- 本轮执行完成后一次性返回自然语言结论 + File Part。
- 若执行过程中触发反问，立即返回反问事项（不阻塞等待补充），任务进入 `waiting_input` 状态（L1 §2.5）。

```text
InvocationResult:
  status: str               # waiting_input | completed | failed | cancelled（非流式仅返回终态或反问状态，不含 running；L1 §2.5）
  conclusion: str | None    # 自然语言结论（completed 时有值）
  result: str | None         # success | completed_with_issues（completed 时有值）
  file_parts: list[str]      # 工作区相对路径
  clarifying_question: dict | None  # 反问事项（waiting_input 时有值）
```

分钟级长任务必须提供实际进度（流式模式下），不能只在结束时返回一个最终 chunk。

## 8. 产物与工作区治理

### 8.1 语义目录

`WorkspaceManager`（`workspace/manager.py`）管理工作区文件写入：

| 目录 | 写入内容 | 写入方 |
| --- | --- | --- |
| `testsets/` | 主数据集、训练集/验证集/测试集、阶段报告 | WorkspaceManager（由阶段调用） |
| `inputs/` | File Part 临时文件 | WorkspaceManager（由 A2A 服务端调用） |

不写入 `requirements/`、`agents/` 等其他 Agent 的语义目录（L1 §7.4）。

Agent 可读取当前 Builder Session 工作区内其他 Agent 已生成的资料（如 `requirements/` 下的意图清单），但不修改。

### 8.2 路径越界拒绝

`WorkspaceManager.validate_path(path: str) -> bool`

- 越界判定基准为 `session_root`（`{workspace_root}/{session_id}/`），**不是** `workspace_root` 父根。
- 工作区路径解析必须拒绝越界路径（如 `../` 尝试逃逸 `session_root`）；禁止逃逸至其他 `session_id` 子树（如 `../<other_session_id>/testsets/`）。
- 必须拒绝越界符号链接（符号链接解析后的绝对目标须落在同一 `session_root` 内）。
- 对外只返回工作区相对路径（相对 `session_root`），不返回服务端绝对路径（L1 §2.4、§5.5、§7.3）。

### 8.3 产物覆盖策略

- 同一 Agent Session 内重跑相同任务时，产物以最新执行结果覆盖旧文件，不自动派生版本号。
- 跨 Agent Session 的产物覆盖策略由上层编排决定，Data Factory Agent 不主动覆盖其他 Session 的产物。

### 8.4 产物清单

| 产物键 | 阶段 | 格式 |
| --- | --- | --- |
| `candidate_samples`、`synthesis_report` | 合成 | `.xlsx` |
| `qualified_samples`、`inspection_report` | 质检 | `.xlsx` |
| `main_dataset`、`dedupe_report` | 去重 | `.xlsx` |
| `train_dataset` / `val_dataset` / `test_dataset`、`split_report` | 划分 | `.xlsx` |
| `similarity_result` | 上下文 | 不对外交文件 |

### 8.5 `delivery` 结构

```text
{
  run_mode, paths, missing_required, optional_split_paths,
  reports_ok, report_checks, business_issue_kinds, unknown_issue_kinds
}
```

| mode | 必需键 |
| --- | --- |
| `data_synthesis` | `candidate_samples`, `synthesis_report` |
| `data_inspection` | `qualified_samples`, `inspection_report` |
| `sample_dedupe` | `main_dataset`, `dedupe_report` |
| `dataset_split` | `main_dataset`, `split_report` |
| `full_pipeline` | 上述 7 键 |
| `full_pipeline` + `inspection_empty_qualified` | 缩为合成+质检 4 键 |

可选：`train_dataset` / `val_dataset` / `test_dataset`（开启且可行时）。

### 8.6 报告最小内容

| 报告 | 最小内容 |
| --- | --- |
| `synthesis_report` | `per_intent`：intent_name, target_count, generated_count, delivered_count, reason |
| `inspection_report` | `failures`（row_id, stage, reason_code）；`summary`；`reason_counts` |
| `dedupe_report` | `same_intent`（group_id, kept, dropped, reason）；`cross_intent`（group_id, sample_a/b, intent_a/b）；`summary` |
| `split_report` | `summary`：enabled, feasible, reason, main_count, ratio_*, target_*, actual_*；不可行含 suggestion |

业务问题 kind（仅三种）：`synthesis_shortfall`、`inspection_empty_qualified`、`split_ratio_infeasible`。

## 9. 装配与部署

### 9.1 进程装配

（对应 L1 §6.3，L1 指定"具体方法签名、A2A 服务端装配方式由 L2 定义"）

在同一进程内并列装配 AgentApp 和 A2A 服务端，共享同一个 `DataFactoryAgent` 业务实例：

```python
# __main__.py（伪代码）
def main():
    config = load_deployment_config("config.yaml")  # envconfig.py
    agent = DataFactoryAgent(config)

    # A2A 服务端（编排入口）
    a2a_server = A2AServer(
        agent=agent,
        agent_card=build_agent_card(),
        listen_address=config.listen_address
    )

    # AgentApp（运维端点）
    app = AgentApp(
        agent=agent,
        persistence_root=config.persistence_root
    )

    # 共享同一个业务实例
    serve(a2a_server, app)
```

### 9.2 A2A 服务端装配

`a2a/server.py` 使用 agent-core `A2AServer` / `AgentCard` 接线：

- `AgentCard` 声明 Agent 能力（data_factory_agent）、服务地址、支持流式。
- `A2AServer` 接收 Agent Message，调用 `DataFactoryAgent.handle_agent_message()`。
- 流式返回通过 A2A 流式协议（SSE）。
- A2A 原生 Task 取消信号传播到 `DataFactoryAgent` 的后台执行线程。
- Session 清理通知通过 A2A 控制消息接收，调用 `SessionCleaner.cleanup()`。

### 9.3 AgentApp 端点

| 端点 | 用途 | 说明 |
| --- | --- | --- |
| `/query` | SSE 流式查询 | 仅供契约一致性验证测试使用，不用于生产编排（L1 §6.3） |
| `/reset_conversation` | Agent Session 重置 | 清理指定 Agent Session 的内部上下文，不删除工作区文件。请求参数：`session_id` 通过 HTTP 请求头 `X-Session-Id` 传递（FEAT-009 US-007） |
| `/health` | 健康检查 | 返回 200（就绪）或非 200（未就绪） |

### 9.4 部署形态

- 作为独立进程运行（L1 §6.4）。
- 部署配置使用统一 YAML 文件，声明进程监听地址、静态服务地址、持久化状态根目录和共享工作区根目录（见 §5.1）。
- 必须提供健康检查；Intent Agent Orchestrator 必须能够识别下游未就绪并返回明确错误。
- 多机或远端部署需要独立 Workspace Service，另立需求。

### 9.5 取消传播

（对应 L1 §6.5）

- A2A 原生 Task 取消信号到达时，`DataFactoryAgent` 接收取消信号并传播到后台执行线程。
- 取消停止执行，但不自动删除已写入的工作区文件和 Agent Session。
- 取消信号在各阶段边界检查。

### 9.6 断连恢复

（对应 L1 §6.6）

- 客户端断开后，Intent Agent Orchestrator 可通过 A2A Task 恢复或凭约定相对路径直接读取 `testsets/` 下已写入的产物。
- 公共接口不提供 `query_status` 和 `get_result` 操作，外部不轮询任务状态。

### 9.7 运行控制范围

本期支持的运行控制：取消（见 §9.5）、断连恢复（见 §9.6）、反问等待与恢复（见 §10）。

本期不支持暂停/恢复（pause/resume）操作：任务一旦开始执行，只能正常完成、短路终止、失败终止或被取消，不能中途暂停后继续。反问等待不等于暂停——反问时任务处于 `waiting_input` 状态，由用户补充信息驱动恢复（L1 §6.7）。

## 10. 反问机制

### 10.1 反问场景与检测方式

（对应 L1 §4.9）

`ClarifyingQuestionDetector.detect(context: AgentSessionContext, message: AgentMessage) -> Optional[ClarifyingQuestion]`

| 场景 | 检测方式 | 是否使用 LLM | 反问场景码 |
| --- | --- | --- | --- |
| 必需输入缺失 | 按运行模式检查必需输入是否齐备（§6.5） | 否（确定性规则匹配） | `missing_required_input` |
| 资源不可达 | 检查工作区相对路径指向的文件是否存在且可读 | 否（文件系统检查） | `resource_unreachable` |
| 续旧 vs 新建不明 | 检查 Agent Session 是否有历史任务；若有，使用 Agent 自身 LLM 判断新消息是否明确引用续旧或新建；LLM 无法确定时反问 | 是（意图理解） | `continue_or_new` |
| 附件用途冲突 | 检查附件数量；若 >1 且无法从上下文推断各自用途，使用 Agent 自身 LLM 尝试推断；仍无法确定时反问 | 是（用途推断） | `attachment_conflict` |

不反问的场景：
- API key 缺失 → 直接 `failed`。
- 运行模式不清 → 默认 `full_pipeline`，在结论中说明。

反问事件生成是确定性逻辑（不额外调用 LLM）；反问触发判断在运行循环步骤 2 和步骤 4 中完成，其中"续旧 vs 新建"和"附件用途冲突"的判断可能使用 Agent 自身 LLM（L1 §4.4）。

### 10.2 反问事件

反问事件通过流式事件中的"反问"语义事件返回（见 §7.2）。反问事件通道由 FEAT-010 提供，反问触发时机和内容由 FEAT-013 决定。

### 10.3 等待输入状态管理

发起反问后：

1. 任务状态转为 `waiting_input`。
2. 发射"状态"事件（`{"type": "status", "status": "waiting_input", "result": null}`）。
3. 发射"反问"事件（含具体补充事项）。
4. Agent Session 上下文保存 `clarifying_question` 字段。
5. 持久化 Checkpointer 保存当前状态（重启后可恢复）。

### 10.4 恢复路径

用户补充信息到达后（必须在同一 Agent Session、同一 `session_id` 内）：

1. 任务状态转回 `running`。
2. Agent 从运行循环步骤 2 重新开始（重新理解包含补充信息在内的完整 Agent Message），不跳过已执行步骤。
3. 清除 `clarifying_question` 字段。

## 11. 主流程

### 11.1 完整链路成功（划分开启且可行）

Agent Message（自然语言 + 意图清单引用）→ 凭据检查 → 目标理解 → 推断 `full_pipeline` → 输入校验 → 阶段凭据检查 → 合成 → 质检 → 去重 → 划分（复用）→ 结论生成 → `completed` + `success`。

产物写入 `testsets/`，通过工作区相对路径返回。

### 11.2 单阶段

Agent Message（自然语言"只跑质检" + 待检样本集）→ 推断 `data_inspection` → 质检 → 结论生成 → `completed` + `success`。未请求阶段未被调用。

### 11.3 反问恢复

Agent Message（缺意图清单）→ 目标理解 → 输入校验发现缺失 → 反问 → `waiting_input` → 同 Session 补充 → 从步骤 2 重新执行 → 结论生成 → `completed`。

### 11.4 取消

任务运行中 → A2A 取消信号 → 后台线程停止 → `cancelled`。产物不丢失，Agent Session 不删除。

### 11.5 流式进度

流式调用中持续返回进度事件（如"合成中：3/10 意图完成"），不是只在结束时收到一个最终 chunk。事件格式见 §7.2。

### 11.6 Session 清理

Orchestrator 发送 Session 清理通知 → Agent Session 内部上下文和持久化状态被清理 → 工作区文件（含 `testsets/` 和 `inputs/`）均保留。清理协议见 §4.5。

### 11.7 异常处理矩阵

（对应 L1 §8.1）

| 场景 | 处理 |
| --- | --- |
| 意图清单引用缺失 | 发起反问 |
| 意图清单格式不可解析 | `failed` |
| 输入样本集未提供 | 发起反问 |
| 资源不可达（引用的文件不存在或不可读） | 发起反问 |
| 附件用途冲突（多文件用途无法推断） | 发起反问 |
| 续旧 vs 新建不明 | 发起反问 |
| 运行模式不清 | 默认 `full_pipeline`，在结论中说明（不反问） |
| 附件格式错误（文件可读但扩展名不支持或内容损坏无法解析） | `failed`（告知具体解析错误） |
| 附件可解析但字段不满足约束（如 intentlist 为空数组、query 为空） | 入口校验阶段发现→`failed`；质检阶段执行中发现→质检过滤 |
| LLM 调用失败（合成/质检/Agent 自身） | `failed` |
| embedding 服务不可用 | `failed`（不降级为跳过去重） |
| 质检合格集为空 | 短路终止后续阶段，`completed_with_issues` |
| 主数据集规模不满足划分比例 | 继续完成（不划分），`completed_with_issues` |
| 取消信号到达 | `cancelled` |
| 进程重启后恢复失败 | 返回明确错误，不静默创建空上下文 |

公共事件、普通日志和报告不得包含完整 Prompt、模型内部推理、凭据、完整敏感用户原文或服务端绝对工作目录。

## 12. Feature 对照

| Feature | L2 章节 |
| --- | --- |
| FEAT-009（进程部署） | §1、§2、§3.1（A2A 服务端、AgentApp、DataFactoryAgent）、§3.3（包路径）、§4.3（API key 注入）、§4.5（Session 清理）、§5.1（部署配置）、§9（装配与部署） |
| FEAT-010（Agent Message 交互） | §3.1（AgentMessage 接收与校验、模式推断引擎、结论生成器、流式事件发射器）、§4.2（Agent Message 接收与校验）、§5.6（Agent 自身 LLM 与提示词）、§5.7（提示词变量校验）、§5.8（配置参数校验）、§5.9（注入防护）、§6.1（运行循环）、§6.2（模式推断）、§7（流式事件） |
| FEAT-011（工作区输出） | §3.1（WorkspaceManager）、§3.3（`workspace/`）、§4.6（inputs/ 清理）、§8（产物与工作区治理） |
| FEAT-012（端到端验收） | §11（主流程）、§7（流式事件）、§13（测试客户端） |
| FEAT-013（反问机制） | §4.1（`clarifying_question` 字段）、§6.1（运行循环步骤 2/4）、§10（反问机制） |

## 13. Mock 与远程

| 能力 | 默认路径 | Mock（测试桩） |
| --- | --- | --- |
| 合成 | 真实远程 LLM（`generator=llm`） | `mock` / `shortfall` |
| 质检模型步 | 真实远程 LLM（`checker=llm`） | `mock` |
| Agent 自身 LLM | 真实远程 LLM（部署配置 `agent_llm`） | `agent_llm.provider=mock` → `MockLLM` |
| Embedding | 真实远程 embedding 服务 | `MockEmbedding`（仅 `provider=mock`） |
| 去重保留 | `shortest` / `centroid` | 不依赖远程 |
| 相似识别 | dedupe / 开启划分内部调用 | 无独立 mode |

端到端验收（FEAT-012）使用 A2A 测试客户端模拟 Orchestrator 契约调用方，不依赖真实 Intent Agent Orchestrator。

## 14. 修订记录

| 日期 | 说明 |
| --- | --- |
| 2026-07-30 | 0.1.0 定稿：骨架、架构师审改、审计整改（对外表头去 `sample_id`、emb key 条件化） |
| 2026-07-31 | 0.1.0 Workflow：改 openjiuwen Workflow（V0 DAG + inspection 短路）；A2A serve 接线 |
| 2026-08-11 | **0.1.1 全面更新**：移除 RPC 信封、`A2AOperationAdapter`、`TaskContext`、`task_id`、`artifacts/` 目录；新增 Agent Message 交互、模式推断、自然语言结论、反问机制、流式六类事件、`WorkspaceManager`、`AgentSessionContext`、`SessionCleaner`、持久化 Checkpointer、部署配置 YAML；对齐 L1 §1-§8 与 FEAT-009~013 |
| 2026-08-11 | **检视整改（八轮）**：修正 embedding 无 key 回落、划分比例默认值、Session 清理不删工作区文件；新增 A2A 字段映射表、per-session 路径模型（`session_root`）、入口 schema 校验、LLM 超时重试配置、openjiuwen-core 不可用行为、三种条数语义、`intentlist` Python repr 禁止；统一 `timeout_sec` 命名；标注 `generator`/`checker`/`prompt` 为开发者配置；Mermaid 图补反问分支；81 处交叉引用校验通过 |
| 2026-08-28 | 新增普通错路由只读结构化诊断：以 `diagnosis_operation="diagnose_wrong_routes"` 联合 Evaluation、回归集、知识样例与当前目录；报告不含完整 Query，不调用模型，不修改数据或 lineage |
