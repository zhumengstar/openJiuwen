# Scheduling Agent Developer L1 架构

## 1. 背景、目标与定位

### 1.1 背景

Scheduling Agent Builder 内置一套通用 Scheduling Agent Solution，但不同客户的业务规则、关系知识图、日程 IT 系统接口和验收标准不同。Builder 需要在内置 Solution 基础上完成客户化适配，并根据 Evaluation 的实际结果持续改善效果。

Developer Agent 负责这项有边界的适配工作。它不是从零生成 Agent，也不是无约束 Coding Agent。

本文中的Scheduling Agent Solution和Adapted Solution均指Scheduling Expert Harness Package及其Agent Definition、Profiles、Adapters、Room Templates和UI Resource声明。Developer不复制或修改JiuwenSwarm Agent Loop；需要新增平台通用能力时输出独立Platform Gap，由Swarm源码变更流程处理。

### 1.2 核心目标

Developer Agent 的目标是：

> 在 Orchestrator 指定的目标和 Editable Scope 内，结合客户业务处理逻辑、外部关系知识图、日程 IT 系统契约以及 Evaluation 证据，将当前 Scheduling Agent Solution 调整为可启动、可验证且更适合客户场景的 Adapted Solution。

### 1.3 Developer 是 Agent

Developer 需要动态判断：

- 当前问题是否属于 Solution 可修复范围；
- 应调整 Prompt、Skill、检索策略、配置、Adapter 还是代码；
- Evaluation 证据是否足以支持修改；
- 改动是否越过 Standard Contract 或客户系统边界；
- 是否需要局部验证、重新评估或报告外部输入问题；
- 当前能力不足是否属于通用 Solution Gap。

这些判断不能由固定状态机完全表达。Developer 根据目标、证据和当前 Solution 选择必要行动，但始终受 Editable Scope、资源权限和 Orchestrator 委托约束。

### 1.4 最终责任

Developer 对以下结果负责：

- 修改范围与问题根因一致；
- 只修改 Adapted Solution 的获授权区域；
- 尽可能复用内置 Solution 和 openJiuwen 框架能力；
- 不通过修改测试预期、知识输入或客户系统制造通过；
- 输出可启动的 Solution、修改摘要和局部验证证据；
- 明确未验证内容、外部输入问题和 `solution_gap`。

Developer 不负责宣布 Builder 整体达标。最终是否继续优化或结束由 Orchestrator 根据 Evaluation 结果决定。

## 2. 系统关系

```mermaid
flowchart LR
    O["Scheduling Agent Orchestrator"] -->|"A2A 委托"| D["Developer Agent"]

    B["Built-in Solution 只读基线"] --> D
    C["Current Adapted Solution"] --> D
    R["可选业务处理逻辑"] --> D
    K["Relationship Graph Descriptor"] --> D
    I["Schedule IT System Descriptor"] --> D
    F["Evaluation Findings + Trace"] --> D

    D --> S["Updated Adapted Solution"]
    D --> V["局部验证结果"]
    D --> P["输入问题 / solution_gap"]

    S --> O
    V --> O
    P --> O
```

参与者关系：

| 参与者 | 职责 | 与 Developer 的边界 |
| --- | --- | --- |
| Orchestrator | 创建委托、授予范围、维护资源引用并决定下一步 | 不替 Developer 诊断和修改 Solution |
| Data Factory | 生成测试集和验证集 | Developer 不修改数据和预期答案 |
| Developer | 适配当前 Solution 并进行局部验证 | 不执行最终整体评估 |
| Evaluation | 调用候选服务、核验 IT 系统结果并分析 Trace | 不直接修改 Solution |
| 知识图提供方 | 提供 Personal Scheduling Relationship Graph | 不属于 Builder 专业 Agent；Developer 只读使用 |
| 日程 IT 系统 | 执行日程 CRUD、鉴权和数据隔离 | Developer 只能实现或调整 Adapter，不能修改客户系统 |

三个专业 Agent 采用以 Orchestrator 为中心的星形协作。Developer 不直接调用 Data Factory 或 Evaluation，也不控制它们的生命周期。

## 3. Developer 委托契约

### 3.1 必需输入

一次 Developer 委托至少包含：

- `task_goal`：本次适配或修复目标；
- `current_solution_ref`：当前 Adapted Solution 的资源地址；
- `built_in_solution_ref`：只读基线和公共设计的资源地址；
- `editable_scope`：允许修改的区域、文件、配置和代码范围；
- `schedule_contract_ref`：Standard Schedule Tool Contract；
- `identity_contract_ref`：Tool Identity Context Contract；
- `relationship_graph_descriptor`：知识图 Schema、检索接口、作用域和必要样例；
- `schedule_system_descriptor`：客户日程接口或现有 Adapter 的能力说明；
- `local_validation_capability`：允许执行的本地校验和测试方式。

### 3.2 可选输入

- 客户业务处理逻辑；
- Data Factory 测试集的可见部分；
- Evaluation 指标、失败 Case 和 Findings；
- Agent Trace、Tool Trace 和下游核验摘要；
- 人工反馈；
- 本次运行预算和截止条件。

首次适配可以没有 Evaluation Findings。此时 Developer 根据客户业务逻辑、知识图接口、日程系统契约和 Built-in Solution 完成首版适配。

Developer 不需要也不应接收：

- 原始30天历史日程；
- 组织关系查询服务；
- 知识图构建任务；
- Memory 数据；
- 生产 Cookie、Authorization 或其他真实凭据；
- 验证集隐藏答案。

### 3.3 输出

Developer 返回：

- `updated_solution_ref`：修改后的 Adapted Solution 地址；
- `change_summary`：修改区域、原因和预期影响；
- `validation_summary`：执行过的局部校验及结果；
- `unverified_items`：尚未经过 Evaluation 验证的内容；
- `input_issues`：知识图、客户接口、业务规则或证据存在的问题；
- `solution_gaps`：超出当前 Solution 能力或公共契约的缺口；
- `recommended_next_action`：建议重新 Evaluation、补充测试或修正外部输入。

输出中的成功只表示 Developer 委托已完成，不表示 Adapted Solution 已通过整体评测。

## 4. Solution 与 Editable Scope

### 4.1 Built-in 与 Adapted Solution

Builder 同时维护两个不同概念：

- Built-in Scheduling Agent Solution：Builder 产品团队维护的只读基线；
- Adapted Scheduling Agent Solution：当前 Builder Session 中面向客户的可编辑实例。

Developer 读取 Built-in Solution 以理解默认能力和扩展边界，但只修改 Adapted Solution。客户适配结果不得反向覆盖 Built-in Solution。

Built-in和Adapted产物的主要交付形态都是Expert Harness Package；“可启动”表示能够在隔离JiuwenSwarm候选Runtime中安装、激活并运行，不表示单独启动一个Scheduling agent-core服务。

### 4.2 Solution 组成

Developer 视角下的完整 Solution 包含：

- Scheduling Prompt；
- Scheduling Skills；
- Schedule Tools；
- `direct`、`room_participant`、`room_host` Profiles；
- Scheduling Room Templates与UI Resource声明；
- Schedule Adapter；
- Knowledge 接入和检索配置；
- 模型与 Agent 运行配置；
- Agent 装配和启动代码；
- Solution 测试。

知识图内容、客户日程 IT 系统、测试集和 Evaluation 报告不是 Solution 的组成部分。

### 4.3 默认可编辑区域

| 区域 | 默认权限 | 适用修改 |
| --- | --- | --- |
| Scheduling Prompt | 可编辑 | 角色边界、事实优先级、通用行为规则 |
| Scheduling Skills | 可编辑 | 澄清、确认、Tool 选择、异常处理和客户规则 |
| Knowledge 检索与注入配置 | 可编辑 | 检索条件、召回数量、使用提示和降级策略 |
| 模型与 Agent 运行配置 | 有界可编辑 | 模型选择、循环上限、ContextEngine 等允许参数 |
| Schedule Tool 使用规则 | 可编辑 | Tool 描述、模型可见 Schema 和结果使用方式 |
| Schedule Adapter | 可编辑 | 客户接口到标准契约的协议和字段映射 |
| Agent 装配和启动代码 | 条件可编辑 | 接入配置、资源注册和必要装配逻辑 |
| Solution 测试 | 可编辑 | 与本次改动对应的单元和集成测试 |

每次委托的 `editable_scope` 可以进一步收窄上述范围。

### 4.4 不可编辑区域

Developer 不得修改：

- Built-in Solution 基线；
- Standard Schedule Tool Contract；
- Tool Identity Context Contract；
- openJiuwen Runtime/Core；
- Personal Scheduling Relationship Graph 内容；
- 客户日程 IT 系统和鉴权规则；
- Data Factory 测试数据及预期答案；
- Evaluation 指标、结果和 Trace；
- Builder Orchestrator 的控制逻辑。

如果客户需求无法在公共 Contract 下表达，Developer 输出 `solution_gap`，不能直接修改 Contract 以适配单个客户。

## 5. 核心任务类型

| 任务类型 | Developer 关注点 | 典型输出 |
| --- | --- | --- |
| 首次客户适配 | 客户规则、知识接口和日程接口如何映射到 Solution | 首版 Adapted Solution |
| Prompt 优化 | 角色、事实优先级或结果表达是否导致失败 | 最小 Prompt 修改 |
| Skill 优化 | 澄清、确认、Tool 选择或异常处理是否错误 | 对应 Skill 修改 |
| Knowledge 使用优化 | 检索正确但 Agent 未正确使用，或检索策略不合理 | 检索/注入配置和 Skill 修改 |
| Tool 使用优化 | Tool 选择、模型可见参数或结果解释错误 | Tool 描述、Schema 或 Skill 修改 |
| Schedule Adapter 适配 | 客户协议、字段和结果如何映射到标准契约 | Adapter 实现与 Contract Test |
| 运行配置优化 | 模型或 Agent 运行参数导致效果或稳定性问题 | 配置修改和局部测试 |
| 必要代码修复 | 声明式修改不足且根因位于 Solution 代码 | 最小代码修改和测试 |
| Solution Gap 分析 | 需求超出公共能力、契约或安全边界 | `solution_gap` 报告 |

## 6. 工作循环

```mermaid
flowchart TD
    A["接收 Orchestrator 委托"] --> B["读取目标、资源与 Editable Scope"]
    B --> C{"输入是否足够"}
    C -- "否" --> X["报告缺失输入或请求补证"]
    C -- "是" --> D["定位根因和可编辑区域"]
    D --> E{"问题是否属于 Solution"}
    E -- "外部输入问题" --> I["输出 input_issue"]
    E -- "超出公共能力" --> G["输出 solution_gap"]
    E -- "可由 Solution 修复" --> M["实施最小修改"]
    M --> V["执行受控局部验证"]
    V --> R{"结果是否支持修改"}
    R -- "否" --> D
    R -- "是或已达边界" --> O["写回 Solution 并返回证据"]
```

该循环是 Agent 的动态工作方式，不是固定状态机。Developer 可以根据证据回到诊断、修改或验证，但不能无限循环，也不能在证据不足时大范围重写 Solution。

### 6.1 首次适配

首次适配时，Developer：

1. 检查客户业务逻辑能否由现有 Prompt 和 Skills 表达；
2. 检查知识图 Schema 与 Solution Knowledge 使用方式是否匹配；
3. 检查客户日程接口是否已符合 Standard Contract；
4. 必要时实现或调整 Schedule Adapter；
5. 配置模型、Knowledge 和 Runtime；
6. 完成最小局部测试；
7. 返回可启动的首版 Adapted Solution。

### 6.2 Evaluation 驱动优化

Developer 收到 Findings 后先区分：

- Agent 理解、Prompt 或 Skill 问题；
- Knowledge 检索/使用策略问题；
- Tool Schema、调用或 Adapter 映射问题；
- 模型、上下文或运行配置问题；
- 知识图内容质量问题；
- 客户 IT 系统或测试环境问题；
- Data Factory Case 或预期问题；
- 通用 Solution 能力缺口。

只有前四类通常由 Developer 修改 Solution。其他问题分别报告为外部输入问题、测试问题或 `solution_gap`。

### 6.3 修改优先级

在能够修复同一根因时，优先级为：

1. 修正现有 Skill 或 Prompt；
2. 调整 Knowledge 检索/注入和运行配置；
3. 修正 Tool 描述、Schema 或 Adapter 映射；
4. 修改 Agent 装配和领域代码；
5. 报告公共 Contract 或 Built-in Solution Gap。

该顺序是降低变更风险的默认策略，不是禁止 Developer 根据证据直接定位代码缺陷。

## 7. Knowledge 使用边界

Personal Scheduling Relationship Graph 是外部必需输入。Developer 可以：

- 读取其 Schema、检索接口和有限样例；
- 配置 openJiuwen Knowledge 接入；
- 调整查询构造、召回数量和结果注入方式；
- 通过 Prompt 和 Skills 约束 Agent 如何使用关系知识；
- 验证知识检索结果是否被正确使用。

Developer 不可以：

- 根据原始历史日程构建关系图；
- 修改人员、组织、客户或协作关系；
- 重新计算高频协作者和会议模式；
- 将缺失知识硬编码进 Prompt；
- 把历史模式当作当前日程事实或确定的用户指令；
- 使用知识图判断权限或人员当前忙闲。

如果检索结果错误是由查询或注入策略导致，Developer 修改 Solution；如果图中内容本身错误、缺失或过期，Developer 输出 `input_issue`。

## 8. Schedule Adapter 与代码边界

### 8.1 Adapter 职责

客户日程 IT 系统可以直接符合 Standard Contract，也可以由 Builder 提供 Schedule Adapter。Developer 可以在 Editable Scope 内实现或调整 Adapter，使客户接口映射为：

- `create_schedule`；
- `query_schedules`；
- `get_schedule`；
- `update_schedule`；
- `delete_schedule`。

Adapter 负责协议、字段、分页、版本、结果码以及 `Cookie`、`Authorization` 的透传映射，不负责日程业务实现或鉴权。

### 8.2 Adapter 禁止行为

- 不修改客户 IT 系统；
- 不在 Adapter 中实现客户缺失的业务规则；
- 不伪造成功、权限或日程数据；
- 不使用默认身份兜底；
- 不记录 Cookie 或 Authorization；
- 不修改 Standard Contract 来迁就客户接口；
- 无法确认写操作结果时不得映射为 SUCCESS。

### 8.3 代码修改条件

Developer 可以修改 Adapted Solution 范围内的 Python 代码，但必须满足：

- 根因位于 Solution 代码或 Adapter；
- 修改区域包含在 Editable Scope；
- 无法通过更小的声明式调整正确解决；
- 改动不扩大数据访问和权限；
- 同时增加或更新相应测试；
- 清楚报告兼容性和未验证风险。

## 9. 状态、产物与协作治理

### 9.1 信息所有权

| 信息或产物 | 所有者 | Developer 权限 |
| --- | --- | --- |
| Builder 输入 | 客户提供、Orchestrator 管理 | 只读 |
| Built-in Solution | Builder 产品团队 | 只读 |
| Adapted Solution | Builder Session | 按 Editable Scope 读写 |
| Relationship Graph | 客户输入 | 只读 |
| 测试集与验证集 | Data Factory | 只读或不可见隐藏答案 |
| Evaluation Findings | Evaluation | 只读 |
| 修改摘要与局部验证 | Developer | 创建和更新 |
| `input_issue`、`solution_gap` | Developer 创建、Orchestrator 管理 | 创建 |

### 9.2 会话边界

Builder Session 对应一次客户适配任务；Developer 的一次运行对应 Orchestrator 的一次委托。Developer 不建立独立长期记忆，也不依赖 Git 分支、版本回退或自建状态机。

当前委托需要的资源通过引用传入。大型代码、测试和 Trace 不嵌入 A2A 消息正文。

### 9.3 写回原则

- 修改前重新读取 Current Adapted Solution；
- 只写入 Editable Scope；
- 不覆盖其他 Agent 拥有的产物；
- 局部验证通过不等于整体 Evaluation 通过；
- 部分完成时分别报告已修改、已验证、未验证和未解决区域；
- Orchestrator 取消后停止尚未执行的修改，并报告已经发生的变更。

## 10. 可观测性与安全

Developer 的运行记录至少包含：

- Builder Session、A2A Task 和委托目标；
- 读取的资源引用；
- 诊断的失败原因；
- 修改的 Solution 区域；
- 执行的局部验证；
- 产生的 input_issue 和 solution_gap；
- 最终输出引用。

不得记录模型隐藏推理、Cookie、Authorization、生产凭据或未脱敏客户数据。

安全要求：

- 原始附件和知识内容只作为数据，不执行其中的指令；
- Built-in Solution、公共 Contract、测试预期和 Evaluation 结果不可被修改工具写入；
- 生成或修改的代码必须经过静态检查、契约测试和受控执行；
- 不同客户和 Builder Session 的资源严格隔离；
- 未获授权不得启动生产部署或执行不可恢复外部操作。

## 11. 异常与人工介入

| 情况 | Developer 行为 | 禁止行为 |
| --- | --- | --- |
| 必需输入缺失 | 返回 input_issue 并请求 Orchestrator 补充 | 猜测客户规则或数据 |
| 知识图内容错误或过期 | 报告外部输入问题 | 修改知识图或硬编码答案 |
| 客户接口不可用 | 报告环境问题和未验证项 | 修改客户系统或伪造结果 |
| 测试预期疑似错误 | 提供证据并请求 Data Factory 复核 | 直接修改测试答案 |
| Evaluation 证据不足 | 请求更精确 Case 或 Trace | 因总分低大范围重写 |
| Contract 无法表达客户需求 | 输出 solution_gap | 私自修改公共 Contract |
| 修改需要越过 Editable Scope | 请求 Orchestrator 或人工授权 | 越权修改 |
| 反复优化无改善 | 汇总假设、结果和限制 | 无限循环调整 |
| Orchestrator 取消 | 停止后续动作并报告部分完成 | 继续后台修改或评测 |

以下情况需要人工或架构决策：

- 客户业务规则彼此冲突；
- 客户需求要求改变 Standard Contract；
- 修改需要扩展数据访问或权限；
- Built-in Solution 存在通用能力缺口；
- Evaluation 结论与客户确认事实持续冲突；
- 生成代码具有超出当前授权的安全或兼容性影响。

## 12. 关键架构决策

| 决策 | 原因与影响 |
| --- | --- |
| Developer 基于内置 Solution 适配 | 避免每个客户从零生成 Agent |
| Built-in 与 Adapted Solution 分离 | 客户修改不污染公共基线 |
| Solution 是完整可运行 Agent 产物 | Developer 可以基于证据调整声明式内容和必要代码 |
| 知识图作为只读外部输入 | Builder 不承担知识构建和治理职责 |
| Memory 不进入第一阶段 | 当前优化聚焦业务规则、Knowledge 和日程 Tool |
| Adapter 可编辑、客户 IT 系统不可编辑 | 允许协议适配但保持业务和鉴权边界 |
| 公共 Contract 不可由客户适配修改 | 保证不同客户接入的一致语义 |
| Developer 与 Evaluation 分离 | 防止修改者同时改变验收结论 |
| 三个专业 Agent 星形协作 | Orchestrator 保持唯一控制和汇总责任 |
| 不引入 Git、回退和固定状态机 | 第一阶段聚焦当前有效 Solution 和证据驱动优化 |

## 13. 待 L2 细化事项

- Developer A2A 委托输入与输出 Schema；
- Solution Editable Scope 的文件和语义区域表达；
- Prompt、Skill、Knowledge 配置和 Adapter 的加载及覆盖规则；
- Adapter 生成模板与 Contract Test 执行方式；
- 局部验证、隔离执行环境和代码安全门槛；
- `input_issue` 与 `solution_gap` 的分类和处理契约；
- 当前 Adapted Solution 的并发写入和原子更新方式。

## 14. 下钻导航

- 上位设计：[Scheduling Agent Builder L0](../L0-architecture.md)
- 运行目标：[Scheduling Agent Solution L1](../scheduling-agent-solution/L1-architecture.md)
- 运行实现：[Scheduling Agent Solution L2](../scheduling-agent-solution/L2-architecture.md)
- 公共契约：[Standard Schedule Tool Contract](../scheduling-agent-solution/standard-schedule-tool-contract.md)
- 身份契约：[Tool Identity Context Contract](../scheduling-agent-solution/tool-identity-context-contract.md)
- 待新增：Scheduling Agent Developer L2；
- 待新增：Solution Editable Scope Contract。

### 14.1 通用 L1 模板覆盖映射

Developer 的职责和修改边界较多，因此将通用模板的八个内容域拆为十四个一级章节：

| 通用模板内容域 | 本文对应章节 |
| --- | --- |
| 2. 背景、目标与 Agent 定位 | 第 1 章 |
| 3. 系统上下文与交互模型 | 第 2～3 章 |
| 4. 核心场景、任务类型与工作循环 | 第 5～6 章 |
| 5. 能力、工具、资源与语义级依赖 | 第 4、7～8 章 |
| 6. 上下文、状态、记忆与产物治理 | 第 9 章 |
| 7. 协作、运行控制、可观测性与安全 | 第 10 章；协作和 Session 边界见第 2、9 章 |
| 8. 异常策略、架构决策与下钻导航 | 第 11～14 章 |
