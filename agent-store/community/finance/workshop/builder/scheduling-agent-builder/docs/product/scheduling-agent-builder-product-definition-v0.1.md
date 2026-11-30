# Scheduling Agent Builder 产品定义 V0.1

> 文档类型：Scheduling Agent Builder 产品定义<br>
> 版本：V0.1<br>
> 日期：2026-08-21<br>
> 上位文档：[Scheduling Agent Builder 产品构想 V0.1](./scheduling-agent-builder-product-concept-v0.1.md)

## 1. 文档目的

本文将 Scheduling Agent Builder 产品构想转化为明确的产品对象、生命周期、工作区、输入输出、客户化模型和首版能力，作为后续 Builder MVP PRD、交互设计和系统架构的产品输入。

Builder的直接客户和核心操作者是各公司的开发人员。他们使用Builder接入本公司已有系统，构建、评测、发布和持续优化供企业员工和领导层使用的Scheduling Agent。

## 2. 产品组成

Builder由六类产品能力组成：

| 产品层 | 主要职责 |
| --- | --- |
| 项目与目标 | 管理客户项目、建设目标、范围和验收标准 |
| 集成与配置 | 接入企业日程、身份、知识、消息和协作系统 |
| Agent开发 | 基于Built-in Solution形成客户化Candidate Version |
| 测试与评测 | 管理数据集、候选运行、Evaluation Run和Finding |
| 版本与发布 | 审核、交付、发布、灰度和回滚Release Version |
| 运营与运维 | 观察运行效果、诊断问题并形成下一轮优化输入 |

Builder不直接服务最终用户的日程请求。最终用户运行态属于Scheduling Agent产品，Builder负责该Agent的生产和治理。

## 3. Builder用户角色

| 用户角色 | 产品任务 |
| --- | --- |
| 企业Agent开发人员 | 开发、调试和优化Agent |
| 企业系统集成人员 | 接入本公司日程、身份、知识和消息系统 |
| 企业测试/评测人员 | 建立数据集、执行评测并审核结果 |
| 企业发布和平台人员 | 审核版本并发布到内部目标环境 |
| 企业运营人员 | 观察员工和领导层的使用效果并发现改进机会 |
| 企业运维/安全人员 | 保证稳定、安全、审计和可恢复 |

企业内的Agent产品经理可以定义用户场景、业务规则和验收标准，但Builder的直接操作主体以开发人员为主。同一个开发人员可以承担多个角色，产品仍按任务职责组织能力。

## 4. 核心产品对象

| 产品对象 | 定义 |
| --- | --- |
| Customer Project | 某家企业或内部业务场景的Agent建设空间 |
| Build Objective | 本轮希望Builder完成的具体建设或优化目标 |
| Built-in Solution | 平台维护的通用Scheduling Agent基线 |
| Customer Integration | 企业日程、身份、知识和消息等接入定义 |
| Customer Rule Set | 企业业务、交互、安全和验收规则集合 |
| Dataset | 用于测试、验证或回归的一组场景和期望 |
| Candidate Version | 正在开发和评测、尚未发布的Agent版本 |
| Candidate Runtime | 安全运行Candidate Version的隔离环境 |
| Evaluation Run | 对指定版本和Dataset执行的一次评测 |
| Finding | 由评测或运行证据支持的问题或改进机会 |
| Developer Plan | 针对Finding形成的受约束修改方案 |
| Release Version | 通过门禁并可交付或发布的Agent版本 |
| Runtime Evidence | 运行任务产生的脱敏结果、Trace和反馈 |
| Optimization Objective | 基于Runtime Evidence创建的改进目标 |

Customer Project、Build Objective、Session、Candidate Version和Release Version是不同产品对象，不使用同一个“任务”概念代替。

## 5. 客户化建设生命周期

### 5.1 建设主流程

```text
创建Customer Project
→ 定义Build Objective
→ 选择Built-in Solution
→ 配置Customer Integration
→ 输入Customer Rule Set
→ 验证接入能力和边界
→ 生成Candidate Version
→ 启动Candidate Runtime
→ 生成或导入Dataset
→ 执行Evaluation Run
→ 分析Finding和Trace
→ 形成Developer Plan
→ 生成新Candidate Version
→ 通过验收门禁
→ 发布或导出Release Version
```

### 5.2 运行反馈流程

```text
Release Version运行
→ 产生Runtime Evidence
→ 运营或开发发现问题
→ 创建Optimization Objective
→ 将代表性案例转化为可复现评测用例
→ 构建和评测新Candidate Version
→ 通过门禁后灰度发布或放弃修改
```

### 5.3 Build Objective状态

| 阶段 | 产品含义 |
| --- | --- |
| 草稿 | 建设目标尚未提交 |
| 输入校验 | 检查系统、规则、身份和数据是否满足构建条件 |
| 构建中 | 正在形成或调整Candidate Version |
| 候选运行 | 正在准备隔离运行环境 |
| 评测中 | 正在运行Dataset并收集证据 |
| 等待处理 | 需要开发人员补充输入、审核计划或处理阻塞 |
| 优化中 | 正在根据Finding形成新候选版本 |
| 等待验收 | 候选版本已达到发布审核条件 |
| 已交付 | 已形成Release Version和完整交付物 |
| 已取消 | 用户终止本轮建设，保留已完成产物和证据 |
| 失败 | 无法继续且已给出明确原因和恢复方式 |

Build Objective需要支持查看状态、暂停、恢复、取消和导出，不因浏览器关闭或服务重启丢失已经确认的产物。

## 6. 项目与目标工作区

项目工作区维护企业开发团队共同使用的产品事实：

- 企业和业务场景；
- 目标Scheduling Agent和目标用户；
- 本轮建设范围；
- Built-in Solution基线版本；
- Customer Integration状态；
- Customer Rule Set；
- Dataset和验收标准；
- 当前Build Objective、风险、阻塞和产物；
- Candidate Version和Release Version关系。

项目概览需要回答：当前在构建什么、处于哪个阶段、缺少什么输入、最近一次评测结果是什么、下一步需要谁处理。

## 7. 开发态产品定义

开发态面向企业Agent开发人员，围绕Agent行为和场景结果组织，而不是提供无边界通用代码编辑器。

核心能力包括：

- 查看Agent能力和组成；
- 查看或编辑允许客户化的Prompt、Skill、Tool和配置；
- 查看Developer Plan的目标、依据、修改范围和风险；
- 对生成的修改进行Diff审核；
- 单步运行或执行完整用户场景；
- 查看模型、Tool、Adapter和外部系统Trace；
- 从失败现场创建Finding或评测用例；
- 比较Built-in、Candidate和Release版本。

Developer Agent只能在明确白名单内提出和执行修改。Secret、生产发布权限、客户最终鉴权和安全硬约束不进入自动修改范围。

## 8. 开发者配置态产品定义

开发者配置态面向企业系统集成人员和平台人员。

### 8.1 Customer Integration

- 日程系统服务和能力声明；
- 身份上下文与可信调用方式；
- 组织、人员和关系知识；
- 消息与Agent协作通道；
- 测试租户、测试身份和测试数据引用；
- 开发、测试和生产环境差异；
- 非敏感配置和Secret引用。

### 8.2 Customer Rule Set

- 工作时间、节假日和时区；
- 创建、修改、取消前的确认规则；
- 标题、地点、时长和会议规范；
- 冲突、拒绝、超时和异常处理规则；
- 不同角色、组织和场景的权限边界；
- 回复内容和敏感信息限制；
- 客户验收场景和指标。

### 8.3 配置分层

| 类型 | 产品处理方式 |
| --- | --- |
| 业务目标描述 | 作为产品和Agent行为输入 |
| 结构化策略 | 由Builder校验并注入运行配置 |
| 客户系统硬规则 | 由客户系统最终执行，Builder不替代 |
| Secret | 仅保存引用，不进入模型和构建产物 |

### 8.4 接入验证

- 服务连通性检查；
- 能力和Schema验证；
- 身份与权限隔离验证；
- Contract Test；
- 正常和异常结果映射；
- 写操作测试环境和恢复能力验证。

## 9. 评测态产品定义

### 9.1 Dataset管理

Dataset包含：

- 用户输入和必要上下文；
- 测试身份引用；
- 基础日程和外部系统状态；
- 期望业务结果；
- 允许和禁止的Agent行为；
- 事实核验方法；
- 评测标签和优先级。

测试数据不得直接保存真实凭据，写操作用例必须运行在隔离测试租户或可安全恢复的环境。

### 9.2 Evaluation Run

评测同时验证：

- 用户意图和目标理解；
- 多轮补充和指代消歧；
- Tool选择与参数；
- 当前身份和数据隔离；
- 客户系统事实与Agent结论一致性；
- 写操作确认、并发、幂等和不确定结果处理；
- 多人协调状态和最终结论；
- 发起人Agent向参与人Agent发起询问并接收用户决定的协同过程；
- 参与人用户在Agent循环中的“参加/不参加”决策中断；
- “忙碌→等待回复→空闲/不参加”的状态变化，以及未回复时保持等待回复；
- 参加结果先回复、个人冲突日程后处理且不增加协同表状态的正确顺序；
- 参与人回复超时后停止等待、汇总已有回复且未回复单元格保持等待回复；
- 隐私披露和安全规则；
- 回复的可理解性和任务完成情况。

### 9.3 评测结果

评测结果至少提供：

- 总体和分场景结果；
- 相对基线版本的提升与回退；
- 失败案例和稳定错误分类；
- 从结果到Trace的定位入口；
- 自动指标、事实核验和人工审核结果；
- 是否满足Release门禁。

### 9.4 Finding

每个Finding需要包含：

- 问题描述；
- 影响场景；
- 支持证据；
- 问题归属；
- 严重程度；
- 推荐处理方式；
- 关联Developer Plan和验证结果。

问题归属至少区分Agent、Adapter、客户输入和外部系统，Builder不越界修复客户系统问题。

## 10. 发布态产品定义

### 10.1 Release门禁

Release Version发布前需要展示：

- 相对上一版本的变更摘要；
- 核心场景和回归评测结果；
- 安全与权限评测结果；
- 已知限制和未解决风险；
- 目标环境配置差异；
- 审核人和审核记录。

### 10.2 发布动作

- 导出Release交付物；
- 发布到目标环境或对接企业发布平台；
- 设置灰度范围；
- 暂停或恢复版本；
- 回滚到已验证版本；
- 查看发布和配置变更历史。

### 10.3 Release交付物

- Agent定义和版本信息；
- Prompt、Skill和Tool组成；
- Adapter或集成绑定；
- Customer Rule Set和运行配置；
- 用户授权和安全策略；
- 目标环境配置模板；
- Dataset、评测结果和验收报告；
- 已知限制和风险；
- 部署、升级和回滚说明；
- 产物完整性与来源记录。

## 11. 运营态产品定义

运营态用于观察企业员工和领导层使用Scheduling Agent产生的业务效果：

- Agent激活和使用情况；
- 个人日程与多人协调场景分布；
- 从Objective创建到形成最终结果的漏斗；
- 任务完成、超时、拒绝和人工接管情况；
- 不同组织、用户群和Agent版本的效果；
- 高频失败意图和用户反馈；
- 可转化为Optimization Objective的场景机会。

运营态只使用满足企业授权和脱敏要求的数据，不展示凭据、内部堆栈和不必要的私人日程信息。

## 12. 运维态产品定义

运维态用于保证Agent稳定、安全和可恢复：

- Agent、模型、Tool、Adapter和客户服务健康度；
- 请求、Session、Scheduling Objective和Release Version关联；
- 端到端Trace和错误分类；
- 超时、重试、结果未知和失败任务恢复；
- 资源、成本和容量；
- 发布、配置和权限变更审计；
- 敏感信息脱敏和数据保留；
- 从运行问题创建可复现测试和Finding；
- 定位版本并执行暂停或回滚。

## 13. Agent客户化模型

### 13.1 平台统一部分

- Scheduling Agent核心原则和基础语义；
- 身份、Secret和多租户隔离边界；
- 写操作安全底线；
- 评测、版本和审计框架；
- 不允许越过的安全规则。

### 13.2 客户可配置部分

- 服务和能力绑定；
- 工作时间、节假日和时区；
- 查询和写操作确认策略；
- 日程字段、会议规范和通知偏好；
- 组织知识和人员解析方式；
- Agent回复风格和披露范围；
- 客户验收指标和场景权重。

### 13.3 客户需开发或适配部分

- 非标准日程接口Adapter；
- 企业特有身份和可信调用适配；
- 企业特有知识或消息通道适配；
- 无法通过配置表达的确定性业务扩展。

### 13.4 禁止自动修改部分

- Secret和真实凭据；
- 客户系统最终鉴权；
- 多租户数据隔离；
- 安全审计关闭策略；
- 生产发布权限；
- Release门禁的最终审核结论。

## 14. 异常和阻塞处理

| 问题类型 | 示例 | 产品行为 |
| --- | --- | --- |
| 输入不完整 | 缺少服务、身份、规则或验收数据 | 标明缺失项并暂停在输入阶段 |
| Agent问题 | 意图理解错误、错误调用工具 | 形成Finding并进入Agent优化 |
| Adapter问题 | 字段或结果码映射错误 | 修复Adapter并重新运行Contract Test |
| 客户输入问题 | 规则矛盾、知识缺失、测试身份无效 | 明确报告并等待企业开发人员修正 |
| 外部系统问题 | 服务不可用、权限配置错误 | 提供诊断证据，不让Developer Agent越界修改 |
| 候选环境失败 | 资源不足或启动失败 | 保留Build Objective并支持恢复 |
| 评测中断 | 模型或依赖暂时不可用 | 保留已完成Case和证据，支持续跑 |
| 发布门禁失败 | 回归或安全指标不达标 | 阻止Release并展示失败依据 |

## 15. V0.1产品范围

### 15.1 包含

- 创建Customer Project和Build Objective；
- 填写目标用户、日程场景和验收目标；
- 配置一个企业日程测试系统和身份方式；
- 输入少量Customer Rule Set；
- 执行连接、Schema和Contract Test；
- 基于一个Built-in Solution生成Candidate Version；
- 启动隔离Candidate Runtime；
- 管理并运行个人日程和多人协调Dataset；
- 查看Evaluation Run、失败Finding和关键Trace；
- 根据一个真实Finding形成Developer Plan并生成新候选版本；
- 比较前后版本结果；
- 审核并导出Release Version；
- 查看完成闭环所需的最小运行状态和审计信息。

### 15.2 不包含

- 任意领域Agent构建；
- 完整可视化工作流编排；
- 无限制在线代码生成和修改；
- 自动修改企业生产系统；
- 完全无人审核的自动发布；
- 大规模在线实验和商业化计费；
- 首版同时支持大量异构企业系统；
- 完整运营数据平台和通用运维平台。

## 16. 产品级验收标准

V0.1达到产品定义需要满足：

1. 企业开发人员能够创建项目并明确本轮Agent建设目标；
2. 能够接入一个企业日程测试系统，并完成身份和能力契约验证；
3. 能够基于Built-in Solution形成可追踪的Candidate Version；
4. 能够在隔离环境运行个人日程和多人协调场景；
5. 评测能够核验任务结果、工具行为、外部事实和安全边界；
6. 开发人员能够从失败结果定位到关键Trace并形成Finding；
7. 能够围绕Finding完成一次受约束修改并验证效果；
8. Candidate Version、Dataset、Evaluation Run和修改证据能够关联；
9. 通过门禁后能够形成内容完整、来源明确的Release Version；
10. 构建失败或中断后能够保留产物、解释原因并从安全阶段恢复。
