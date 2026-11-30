# Dialogue Management Builder L0 架构

## 1. 文档目的

本文描述 Dialogue Management Builder 的系统定位、开发态与运行态边界，以及它与现有 Dialogue 领域能力、Finance Builder Base 和外部部署环境的关系。模块职责与数据所有权见 [Dialogue Agent Builder L1](dialogue-builder/L1-architecture.md)。

## 2. 产品定位

Dialogue Management Builder 面向银行外呼、回访、通知和咨询等对话场景，在上线前完成 Solution 定义、资产治理、Agent Candidate 装配、受控运行、业务评测、问题归因和交付裁决。

现有 0.1.0 对话状态、风险中断、低时延、受审核话术和回放评测能力作为可复用领域资产与参考实现。Builder 将这些能力与场景资产、运行时和外部接口装配为可启动、可追溯、可验证的 Candidate。

首版使用合成或脱敏数据与模拟 Provider，不接真实电话线路，不持有生产凭据，不替代银行正式业务、合规和风险审核。

## 3. 核心架构关系

```mermaid
flowchart LR
    U[业务人员 / Agent 构造者] --> B[Dialogue Agent Builder]

    subgraph DEV[开发态]
        B --> S[Dialogue Solution]
        S --> G[资产治理与版本锁定]
        G --> A[Candidate 装配]
        A --> V[受控运行验证]
        V --> E[Dialogue Evaluation]
        E --> D[诊断与受控优化]
        D -->|新代际| A
        E --> J[交付裁决]
        D --> J
    end

    G --> SH[(共享资产)]
    G --> SC[(场景资产)]
    A --> BASE[Finance Builder Base / Candidate Backend]

    subgraph RUN[Candidate 运行态]
        C[Dialogue Agent Candidate]
        C --> M[模型]
        C --> CH[渠道接口]
        C --> P[Provider 接口]
    end

    A --> C
    V --> C
    J --> OUT[Candidate + Lock + Reports]
```

关系原则：

- **Builder 管开发和交付**：解释 Solution、锁定资产、装配、验证、评测和裁决；
- **Candidate 管对话运行**：按已锁定资产执行对话与外部能力调用；
- **部署环境管生产接入**：提供真实渠道、Provider、模型、身份和凭据；
- **审核资产是客户表达边界**：未经审核或超出 Lock 的话术、模板和语音不得成为客户输出；
- **优化受授权与预算约束**：配置和绑定可在明确边界内调整，业务内容变化必须人工审核；
- **证据按代际保留**：Solution、Lock、Candidate、Evaluation 和人工决定保持可追溯，不覆盖历史。

## 4. 顶层模块

| 模块 | 职责 | 架构文档 |
| --- | --- | --- |
| Dialogue Agent Builder | 工作台、Orchestrator、资产治理、Candidate 装配、运行验证、Evaluation、诊断优化和交付裁决 | [dialogue-builder L1](dialogue-builder/L1-architecture.md) |
| Dialogue Assets | 受审核话术、模板、语音、节点和流程版本治理 | [dialogue-assets L1](dialogue-assets/L1-architecture.md) |
| Dialogue Decision | 对话态势、结构化动作与受控话术选择 | [dialogue-decision L1](dialogue-decision/L1-architecture.md) |
| Dialogue Interruption | 全局风险事件与特殊通话中断 | [dialogue-interruption L1](dialogue-interruption/L1-architecture.md) |
| Dialogue Latency | 分层决策通道、时延预算与安全降级 | [dialogue-latency L1](dialogue-latency/L1-architecture.md) |
| Dialogue Evaluation | 回放评测、量化指标与 Bad Case 证据 | [evaluation L1](evaluation/L1-architecture.md) |
| Dialogue Workbench | 现有仿真视图和后续 Builder 分步交互 | [dialogue-workbench L1](dialogue-workbench/L1-architecture.md) |

## 5. 开发态与运行态边界

| 范围 | 持有内容 | 不持有内容 |
| --- | --- | --- |
| Builder 开发态 | Solution、资产引用、版本锁、构建任务、测试集、验收规则、优化 Proposal、交付证据 | 生产凭据、真实客户名单、真实通话录音 |
| Candidate 运行态 | 已锁定的对话资产、运行配置、公开接口和观测数据 | Builder 的修改权限、未批准资产、最终门禁答案 |
| 部署环境 | 真实 Provider、渠道、模型、身份、授权和运维配置 | Builder 内部决策状态和未交付草案 |

## 6. 交付边界

一次正式交付至少包含：

- 可启动的 Agent Candidate 与 Candidate Descriptor；
- 固定 Solution、共享资产和场景资产版本的 Lock；
- 构建、启动、健康检查、协议调用和停止证据；
- 绑定冻结测试集与验收规则的 Evaluation Report；
- Bad Case、优化代际和人工审核决定；
- `passed`、`failed` 或 `blocked` 的交付裁决。

## 7. 隐私与安全边界

- 仓库、页面、日志和交付包只使用合成或已脱敏数据；
- 外部地址和凭据由部署环境注入，不进入公开 Lock 和报告；
- 页面展示公开的结构化动作依据，不展示模型隐藏推理；
- 未审核、停用、版本不匹配或超出 Lock 的资产失败关闭；
- 话术、规则、知识和业务流程修订保持 `pending_review`，人工接受后才可进入新 Candidate。

## 8. 当前版本不包含

真实电话线路、真实客户数据、生产呼叫中心、企业级多租户与容灾、由模型自由生成客户可听文本、自动批准业务内容，以及上线后的持续运营优化。


## #50 双模式仿真增量

显式 v2 仿真会话由 Dialogue 场景自有状态、模式策略与 openJiuwen WorkflowAgent 运行。严格模式延续审核资产输出；新建自主仿真模式允许在已配置业务边界内自由表达。原 #25 的严格输出边界及历史接口保持原义。会话锁定场景快照，SQLite 保存状态与命令回执。

逻辑设计见 [双模式 L2](dialogue-decision/L2-dual-mode.md)，状态不变量见 [会话契约](contracts/dual-mode-session-v1.md)。本机单进程合成网页演练，不代表生产外呼或合规准入。
