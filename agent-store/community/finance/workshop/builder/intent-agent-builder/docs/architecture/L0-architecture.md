# IntentAgent Builder L0 架构

## 1. 整体定义

IntentAgent Builder 是一个用于构造 Intent Agent 的工具链。它以用户已有的意图设计
和预先设定的验收目标为基础，通过流程编排 Loop 组织意图定义、数据工厂、Agent 开发
和 Agent 测试与分析，最终交付符合要求且可以部署的 Intent Agent 代码包。

工具链包含流程编排 Loop，以及四个可独立调用的核心 Agent：

- **流程编排 Loop**：确定当前需要完成的工作，调用相应 Agent，并根据处理结果推进或
  调整流程；
- **意图定义**：按照缺省或用户提供的分层原则，校验已经分层的 Intent 清单，并检测
  Intent 之间的冲突；
- **数据工厂**：根据 Intent 清单和用户样例合成数据，并检查数据质量和数据冲突；
- **Agent 开发**：根据标准 Intent 清单生成配置并组装 Intent Agent；优化时，根据当前
  Intent Agent 和测试归因分析报告调整配置；
- **Agent 测试与分析**：使用一个 Intent Agent 在一个或多个测试集上执行评测，按可量化
  验收规则判断是否达标，并可按需分析 Bad Case；该 Agent 只输出评测与归因结果，不提供
  优化建议。

### 1.1 整体职责

IntentAgent Builder 的目标是构建达到预设验收目标、可以独立部署的 Intent Agent
代码包。

## 2. 总体架构

用户可以独立调用任一核心 Agent，也可以选择任一核心 Agent 作为流程起点。
“意图定义—数据工厂—Agent 开发—Agent 测试与分析”仅表示一种常见的模块调用顺序，
不限定实际流程的起点、调用范围或执行顺序。

四个核心 Agent 彼此独立。流程编排 Loop 根据用户目标、已有材料、任务状态和处理结果
选择需要调用的 Agent，并将其编排成适合当前任务的动态工作流。流程编排 Loop 同时负责
准备每次调用所需的输入、保存处理结果，并将一个 Agent 的结果转换为后续 Agent 可以
使用的材料。

Agent 测试与分析完成归因分析后，流程编排 Loop 可以根据问题原因重新调用意图定义、
数据工厂或 Agent 开发，完成针对性调整，再继续测试和迭代。Agent 测试与分析不直接
修改 Intent Agent，也不提供优化建议。

任务状态由 Intent Agent Orchestrator 统一管理，包括当前工作、已有材料、各 Agent 的
处理结果、需要用户确认的问题、验收目标和迭代次数。缺少材料或必须由用户判断业务
问题时，流程编排 Loop 直接向用户提出请求。

## 3. 完整动态编排流程

完整动态编排流程包含意图定义、数据工厂、Agent 开发和 Agent 测试与分析四个核心
Agent。流程编排 Loop 根据任务状态和处理结果确定实际调用顺序，并在需要时重新调用
已经执行过的 Agent。

### 3.1 输入

完整动态编排流程的输入由四个核心 Agent 完成各自工作所需的材料组成：

| 核心 Agent | 所需输入 |
| --- | --- |
| 意图定义 | 已经分层的 Intent 清单；可选的用户分层原则；用户修订后的清单或补充说明 |
| 数据工厂 | 标准 Intent 清单；用户样例和可选的已有数据；数据数量、分布、格式和质量要求 |
| Agent 开发 | 标准 Intent 清单；Intent Agent 构建要求和可选工具；优化阶段还需要当前 Intent Agent 和测试归因分析报告 |
| Agent 测试与分析 | 一个待测 Intent Agent；一个或多个测试集；可量化验收规则；可选的 Bad Case 分析、诊断信息和历史比较材料 |

用户可以在启动流程时提供已有材料，也可以在相应 Agent 执行前补充。流程编排 Loop
根据任务状态确认下一项工作需要哪些输入；材料不足时，向用户说明缺少的内容及其用途。
每项材料的格式和校验要求由接收该材料的核心 Agent 定义。

### 3.2 输出

完整动态编排流程的输出是达到预先设定的验收目标、可以独立部署的 Intent Agent
代码包。四个核心 Agent 在处理过程中产生的结果用于后续编排和验收，不作为本流程的
最终交付物。

未包含全部四个核心 Agent 的动态编排流程，以及单独调用某个核心 Agent 的场景，按照
第 4 章对应模块的职责和输入输出执行。

## 4. 模块职责与输入输出

### 4.1 流程编排 Loop

流程编排 Loop 是 Intent Agent Orchestrator 管理动态编排流程的核心机制。

**职责**

- 根据用户选择和任务状态确定下一项工作；
- 确认当前工作需要的材料，并在材料不足时向用户提出要求；
- 动态调用四个核心 Agent，记录输入、输出和任务状态；
- 在不同 Agent 之间转换和传递所需材料；
- 根据测试归因分析确定需要重新执行的工作，并组织相关 Agent 重新运行；
- 达到验收目标后，交付可以部署的 Intent Agent 代码包。

**主要输入**

- 用户选择的工作或整体交付目标；
- 预先设定的验收目标；
- 用户已经提供的材料和确认结果；
- 四个核心 Agent 返回的处理结果；
- 当前任务状态。

**主要输出**

- 对四个核心 Agent 的调用请求；
- 需要用户补充的材料或确认的业务问题；
- 更新后的任务状态；
- 达到验收目标后的 Intent Agent 代码包。

### 4.2 意图定义

意图定义对应 Intent Ingestion Agent。

**职责**

- 读取用户已经完成分层的 Intent 清单；
- 按照缺省或用户提供的分层原则校验 Intent 的层级；
- 检测 Intent 名称和描述之间的语义冲突；
- 展示冲突位置、判断依据和修改建议；
- 对用户修订后的 Intent 清单重新执行校验。

**主要输入**

- 包含 Intent 名称、描述和层级的 Excel 或 CSV 清单；
- 可选的用户分层原则；未提供时使用缺省分层原则；
- 用户修订后的 Intent 清单或补充说明。

**主要输出**

- 分层校验结果；
- Intent 冲突及其判断依据和修改建议；
- 校验通过的标准 Intent 清单。

### 4.3 数据工厂

数据工厂对应 Data Factory Agent。

**职责**

- 根据标准 Intent 清单、用户样例和数据要求合成数据；
- 检查数据的完整性、分布和格式；
- 检测合成数据之间或合成数据与已有数据之间的冲突；
- 输出可供 Agent 开发和测试使用的数据集。

**主要输入**

- 标准 Intent 清单；
- 用户样例和可选的已有数据；
- 数据数量、分布、格式和质量要求。

**主要输出**

- 合成并经过检查的数据集；
- 数据质量检查结果；
- 数据冲突及其处理结果。

### 4.4 Agent 开发

Agent 开发对应 Intent Agent Developer。

**职责**

- 根据标准 Intent 清单和构建要求生成合理的 Intent Agent 配置；
- 使用生成的配置组装可以运行的 Intent Agent；
- 在优化阶段，根据测试归因分析报告调整当前 Intent Agent 的配置；
- 输出可供 Agent 测试与分析使用的 Intent Agent。

**主要输入**

- 标准 Intent 清单；
- Intent Agent 构建要求和可选工具；
- 优化阶段使用的当前 Intent Agent；
- 优化阶段使用的测试归因分析报告。

**主要输出**

- 可以运行和测试的 Intent Agent；
- 实际生效的 Intent Agent 配置；
- 优化前后的配置变化。

### 4.5 Agent 测试与分析

Agent 测试与分析对应 Evaluation Agent，是 `0.1.1` 的计划交付模块。

**职责**

- 使用一个 Intent Agent 在一个或多个测试集上执行评测；
- 分测试集计算指标，并按引用这些指标的可量化验收规则判断是否达标；
- 按需启用 Bad Case 分析；类别级分析使用基础评测结果，模块级归因还需要架构描述和已约定的
  诊断信息；
- 只输出测试与归因结果，不修改 Intent Agent，也不提供优化建议。

**主要输入**

- 一个待测 Intent Agent；
- 一个或多个测试集和可量化验收规则；
- 可选的 Bad Case 分析开关；
- 模块级 Bad Case 归因分析所需的架构描述和已约定诊断信息；
- 可选的历史比较材料。

**主要输出**

- 分测试集指标、逐样本评测结果和整体验收结论；
- 启用 Bad Case 分析时生成的类别级分析，以及条件满足时生成的模块级归因分析；
- 满足可比条件时生成的历史比较结果。

## 5. L1 架构

- [Intent Agent Orchestrator（L1）](./intent-agent-orchestrator/L1-architecture.md)
- 意图定义（L1 架构文档待合入）
- [数据工厂（Data Factory Agent L1）](./data-factory-agent/L1-architecture.md)
- Intent Agent Developer（L1 架构待对应模块补充）
- [Evaluation Agent（L1）](./evaluation-agent/L1-architecture.md)
- [Runtime（Runtime L1）](./runtime/L1-architecture.md)
- [Builder Agent 行为契约](../../../base/docs/architecture/contracts/agent-behavior.md)
- [Builder Session 契约](../../../base/docs/architecture/contracts/builder-session.md)
- [统一 WebUI（WebUI L1）](./webui/L1-architecture.md)
