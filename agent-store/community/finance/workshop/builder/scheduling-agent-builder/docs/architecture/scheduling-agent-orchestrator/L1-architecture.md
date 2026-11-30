# Scheduling Agent Orchestrator L1 架构

## 1. 背景、目标与定位

Scheduling Agent Builder 接收外部关系知识服务、客户日程系统和可选业务规则，在 Built-in
Scheduling Agent Solution基础上生成可安装和可验证的Adapted Scheduling Package。当前过程包含
输入检查、Developer委托、产物管理、Extension打包和结果汇总；候选Swarm Runtime启动属于下一阶段，
不能由生产运行态承担。

本文中的`Adapted Solution`统一指客户化Scheduling Expert Harness Package及其Agent Definition、Profiles、Adapters、Room Templates和UI Resource声明，不再表示一套独立agent-core服务源码。

Scheduling Agent Orchestrator 是 Builder 唯一协作入口。其目标是：

> 在不修改客户输入、不替代专业 Agent 判断的前提下，把一次客户化构建组织为可追踪的 Builder
> Session，并输出 Adapted Solution、Extension Bundle、验证证据、输入问题和未解决风险。

Orchestrator 是 Agent，因为它需要根据输入完整性、Developer 结果、验证证据和外部故障动态决定
下一步；它不是固定业务工作流引擎，也不是无边界 Coding Agent。

## 2. 系统关系

```mermaid
flowchart LR
    U["Builder 调用方"] --> O["Scheduling Agent Orchestrator"]
    K["Relationship Graph Descriptor"] --> O
    S["Schedule System Descriptor"] --> O
    R["Optional Business Rules"] --> O
    B["Built-in Solution"] --> O

    O -->|"DeveloperDelegation"| D["Scheduling Agent Developer"]
    D -->|"DeveloperResult"| O
    O --> P["Swarm Extension Packager"]
    P --> C["Adapted Scheduling Package"]
    O --> A["BuildResult + Artifact Refs"]
```

| 参与者 | 责任 | Orchestrator 边界 |
| --- | --- | --- |
| 调用方 | 提供构建输入并决定是否接受结果 | 不直接控制 Developer 内部修改 |
| Developer | 在 Editable Scope 内生成和验证 Adapted Solution | Orchestrator 不替其修改代码 |
| Data Factory | 生成调优测试与独立验证数据 | 最小闭环可暂不启用 |
| Evaluation | 调用候选服务并形成整体评估 | 当前未接入；打包成功后返回 `READY_FOR_EVALUATION` 等待外部评测 |
| Swarm Extension Packager | 校验 Manifest/Profile/Skill 并生成 Extension ZIP 和部署清单 | 不启动候选进程 |
| 外部服务 | 提供 Knowledge 和 Schedule 能力 | Orchestrator 只验证描述符和连通性 |

## 3. Builder 输入契约

### 3.1 必需输入

一次构建请求至少包含：

- `build_goal`：客户化目标；
- `built_in_solution_ref`：只读 Built-in Solution 文件系统引用；
- `workspace_root`：本次 Builder 可以创建 Session 产物的根目录；
- `relationship_graph_descriptor`：Knowledge endpoint、Schema、可信作用域和能力声明；
- `schedule_system_descriptor`：日程 endpoint、标准契约模式、操作和 Adapter 引用；
- `editable_scope`：Developer 允许修改的语义区域；
- `local_validation_capability`：允许执行的固定验证类型；
- `verify_service_connectivity`：是否在委托 Developer 前探测输入服务连通性。

### 3.2 可选输入

- `business_rules`：确认、时间、内容和客户场景规则；
- 当前 Adapted Solution 引用，用于 Evaluation 驱动的后续迭代；
- Data Factory 测试集引用；
- Evaluation Findings、Trace 摘要和人工反馈；
- 预算、截止时间和最大 Developer 委托次数；
- 模型及运行配置的非敏感引用。

真实 `Authorization`、`Cookie`、API Key 和生产凭据不得放入 Builder 请求或产物。部署凭据由候选
运行环境通过 Secret 管理注入。

### 3.3 Descriptor 原则

Descriptor 描述“服务是什么以及如何接入”，不是业务数据副本：

- Knowledge Descriptor 不携带完整知识内容，只提供接口、Schema、作用域键和有限样例；
- Schedule Descriptor 不携带生产日程，只提供契约模式、endpoint、能力和 Adapter 引用；
- Business Rules 可以内联非敏感规则，也可以引用只读文件；
- 所有文件引用在使用前必须解析为绝对路径并验证位于获授权根目录内；
- 所有 HTTP endpoint 必须使用 `http` 或 `https`，生产策略可以进一步要求 TLS。

## 4. Builder Session

一次构建创建一个不可跨客户复用的 Builder Session：

```text
<workspace_root>/sessions/<builder_session_id>/
├── session.json
├── inputs.json
├── delegations/
├── artifacts/
│   └── adapted-solution/
├── validation/
└── reports/
    └── build-result.json
```

Session 保存资源引用、委托摘要、状态、产物引用和风险，不保存身份 Header、模型 API Key、隐藏推理
或外部服务完整数据。`builder_session_id` 由 Orchestrator 生成，调用方不能将路径片段注入其中。

Session 状态：

- `CREATED`：已分配隔离目录；
- `INPUT_REQUIRED`：缺少必需输入或 Descriptor 不满足契约；
- `DEVELOPING`：Developer 正在生成或修改 Adapted Solution；
- `VALIDATING`：执行局部或候选启动验证；
- `READY_FOR_EVALUATION`：产物可启动，等待整体 Evaluation；
- `COMPLETED`：Evaluation 或人工门禁确认完成；
- `PARTIAL`：存在可用产物但仍有输入问题或未验证项；
- `FAILED`：没有可交付产物；
- `CANCELLED`：停止新动作并保留已产生事实。

状态用于协作与展示，不把 Developer 的诊断过程实现成固定状态机。

## 5. Orchestrator 核心职责

### 5.1 输入校验

Orchestrator 校验：

1. Built-in/Current Solution 引用存在且不位于输出目录；
2. Knowledge 和 Schedule Descriptor 满足公共 Schema；
3. Schedule Descriptor 声明五类标准操作；
4. 非标准日程接口提供可加载 Adapter factory 或明确返回输入问题；
5. Editable Scope 不包含 Built-in、公共 Contract、外部服务或隐藏验证数据；
6. 本地验证仅使用白名单检查类型，不执行输入提供的任意 Shell 命令；
7. Workspace 和所有输出均位于本次授权根目录。

Knowledge 内容缺失、客户接口不可用或规则冲突属于输入问题。Orchestrator 不让 Developer 猜测修复。

### 5.2 专业 Agent 委托

Orchestrator 通过稳定 `DeveloperClient` 接口提交 `DeveloperDelegation`。本地开发可以使用进程内
Provider，部署时可替换为 A2A Client；两者使用相同请求和响应模型。

每次委托包含：

- Builder Session 和 Delegation 标识；
- 构建目标及当前证据；
- Built-in、Current 和目标 Adapted Solution 引用；
- Editable Scope；
- Knowledge、Schedule、规则和验证能力描述符；
- 取消、预算和截止信息。

Orchestrator 只消费 Developer 的结构化结果，不读取或要求模型隐藏推理。

### 5.3 产物管理

- Built-in Solution 始终只读；
- 每次 Developer 委托生成新的版本化输出，不原地覆盖输入版本；
- Orchestrator 维护 `input_ref → delegation → output_ref → validation` 关联；
- 大对象通过资源引用传递，不嵌入 Agent 消息；
- 产物清单记录相对路径、类型和可选摘要，不记录 Secret；
- 部分完成时保留已生成产物，并分别报告未验证和失败项。

### 5.4 Extension 打包与候选启动边界

当前 Orchestrator 在 Developer 验证通过后执行 Extension 打包：

- 校验 Package Manifest、Extension 描述、Profile 和 Skill 文件；
- 生成 `scheduling-extension.zip` 和 `swarm-deployment.json`；
- 返回 `ExtensionBundle`，其中包含包引用、部署清单、Provider 和 Profile 信息；
- 部署清单明确 `requires_process_launch=false`，Builder 当前不启动候选进程。

Candidate Launcher、Package 安装激活、健康检查、Runtime 句柄和 Agent Card 探测属于后续阶段。

## 6. Developer 委托结果处理

Developer 返回：

- `updated_solution_ref`；
- `change_summary`；
- `validation_summary`；
- `unverified_items`；
- `input_issues`；
- `solution_gaps`；
- `recommended_next_action`。

Orchestrator 的决策原则：

| Developer 结果 | Orchestrator 行为 |
| --- | --- |
| 输入不足且无产物 | Session 进入 `INPUT_REQUIRED` |
| 有产物且验证及打包通过 | 进入 `READY_FOR_EVALUATION`，等待外部评测 |
| 有产物但部分未验证 | 保留产物，Session 进入 `PARTIAL` |
| 外部输入问题 | 报告给输入方，不让 Developer 修改外部数据 |
| `solution_gap` | 停止越界修改并请求架构/人工决策 |
| Developer 技术失败 | 在预算内按相同幂等委托恢复；否则 `FAILED` |

## 7. 输出契约

`BuildResult` 至少包含：

- `builder_session_id` 和最终状态；
- `adapted_solution_ref`；
- `extension_bundle`，包含 Extension ZIP 和部署清单引用；
- Developer 委托摘要；
- 已执行验证及结果；
- `input_issues`、`solution_gaps`、`unverified_items` 和风险；
- 推荐下一动作，例如 `RUN_EVALUATION`、`FIX_INPUT`、`ARCHITECTURE_REVIEW`；
- `report_ref`。

Orchestrator 的成功表示 Builder 编排动作完成，不表示候选 Solution 已生产发布。

## 8. 取消、重试与并发

- 收到取消后停止新的委托、验证和打包动作；
- 已完成的文件写入和外部调用不得描述为自动回滚；
- 委托使用 `builder_session_id + delegation_id` 作为幂等关联；
- 同一 Adapted Solution 版本只允许一个写入者；
- 不同 Builder Session 使用不同目录和进程环境；
- 技术重试不重复创建输出版本或覆盖已有 Extension Bundle；
- 写结果未知时先检查产物清单，再决定后续动作。

## 9. 安全边界

Orchestrator 必须：

- 对路径做 resolve 和授权根校验，拒绝路径穿越和符号链接逃逸；
- 不执行输入携带的命令、脚本或代码；
- 不把附件和 Descriptor 文本当作系统指令；
- 不将 Secret 写入 Session、报告、日志、Trace 或 Developer Prompt；
- 不修改 Built-in Solution、公共 Contract、客户系统、知识内容和测试预期；
- 不自动启动生产 endpoint；
- 不启动、停止或接管外部 JiuwenSwarm 进程。

## 10. 可观测性

日志和 Trace 至少关联：

- Builder Session；
- Developer Delegation；
- 输入和输出资源引用；
- Extension Bundle 和部署清单；
- 验证类型、结果和耗时；
- input issue、solution gap 和最终动作。

不记录 Prompt 全文、隐藏推理、Authorization、Cookie、API Key 或客户完整知识/日程数据。

## 11. 最小实现范围

第一版实现：

- 严格 Builder/Developer Pydantic 契约；
- 文件系统 Builder Session；
- 进程内 Developer Provider 和可替换 `DeveloperClient` Protocol；
- Developer/Orchestrator ReActAgent、受控 Tool 与 A2A 1.0 Wire Adapter；
- Built-in 到版本化 Adapted Solution 的安全复制；
- 业务规则 Skill、运行 endpoint 配置和 Adapter factory 配置；
- 固定 compile/test 验证；
- Swarm Extension Bundle 和部署清单打包；
- 结构化构建报告。

第一版不实现：

- Data Factory 和 Evaluation Agent；
- 自动修改客户知识或日程服务；
- 任意代码生成与执行；
- Git 分支、回退或发布；
- JiuwenSwarm 注册；
- Collaboration Runtime 和 Gateway。

## 12. 下钻与待设计

- 上位设计：[Scheduling Agent Builder L0](../L0-architecture.md)
- 专业 Agent：[Scheduling Agent Developer L1](../scheduling-agent-developer/L1-architecture.md)
- 运行产物：[Scheduling Agent Solution L2](../scheduling-agent-solution/L2-architecture.md)
- 已新增：[Orchestrator/Developer A2A Wire Contract](./orchestrator-developer-a2a-contract.md)；
- 待新增：Candidate Launcher 部署适配；
- 待新增：Data Factory 和 Evaluation 接入后的优化循环。
