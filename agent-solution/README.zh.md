# openJiuwen agent-solution

[中文版](README.zh.md) | [English Version](README.md)

## 简介

对于第一次接触 openJiuwen 的开发者，可以先把它理解为三种典型的开发方式：

- **低代码智能体**：使用 Agent Studio，通过可视化方式快速搭建 Agent 和 Workflow；
- **复杂任务智能体**：使用 JiuwenSwarm，通过自然语言驱动多智能体协作完成复杂任务；
- **企业级智能体**：使用 Agent Solution，面向企业业务系统构建可长期运行、可治理、可集成的智能体。

三种方式面向不同场景，但底层都建立在 openJiuwen 的 Agent Core 能力之上。

> **上层开发范式不同，运行方式不同，底层共享 Agent Core 的核心能力。**

```mermaid
flowchart TB
    D["开发者"]
    D --> S["低代码智能体<br/>Agent Studio"]
    D --> W["复杂任务智能体<br/>JiuwenSwarm"]
    D --> E["企业级智能体<br/>Agent Solution"]
    S --> C["Agent Core"]
    W --> C
    E --> R["Enterprise Runtime"]
    R --> C
    C --> M["Model / Tool / Workflow / Memory"]
```

## 企业级智能体：从“会回答”走向“能交付”

企业级智能体面对的问题与普通个人助手不同。

企业真正关心的不只是：

> Agent 能不能给出一个正确回答？

还包括：

- 能否持续推进一个业务任务；
- 能否连接 CRM、ERP、数据库、Workflow 等企业系统；
- 能否支持 Python、Java、低代码和远端 Agent 等异构技术栈；
- 能否处理中断、恢复、异步执行和长任务；
- 能否在多个 Agent、人员和系统之间协同；
- 能否满足权限、审计、隔离、SLA 和生产运维要求；
- 最终结果能否被验证和验收。

因此，企业级智能体的重点不只是 Agent 本身，而是围绕 Agent 建立一套完整的**企业运行体系**。

```text
业务应用 / 企业系统
        ↓
Gateway / Client
        ↓
Enterprise Runtime
        ↓
Task / State / A2A
        ↓
Agent Core / Workflow
        ↓
Tool / Adapter / Remote Agent
        ↓
企业业务系统
```

## Agent Solution 解决什么问题

Agent Solution 面向企业级 Agent 开发与运行。

它并不是重新定义一套 Agent Core，而是在 Core 之上补齐企业生产环境需要的能力。

### Agent Core：定义 Agent 如何执行

Agent Core 负责智能体内部的开发与执行能力，包括：

- Agent 与 Workflow；
- 模型调用；
- Tool / Skill 调用；
- 上下文和记忆；
- 流式、异步和并行执行；
- 中断与恢复；
- 调试与可观测能力。

它主要回答：

> **一个 Agent / Workflow 内部如何运行？**

### Enterprise Runtime：让 Agent 成为企业运行单元

Runtime 负责把已经开发好的 Agent 放进企业生产环境，包括：

- 标准 Agent Service 入口；
- Task 生命周期；
- Streaming / Async 调用；
- 中断与恢复；
- A2A 远端 Agent 调用；
- 状态管理；
- 多租户与运行隔离；
- 生产级扩展与治理。

它主要回答：

> **一个 Agent 如何被企业系统可靠调用，并持续完成工作？**

### Adapter：连接异构能力

企业环境通常不会只有一种 Agent。实际系统中可能同时存在 Python Agent、Java Agent、低代码 Workflow、第三方 Agent、REST 服务和企业内部系统。

Adapter 将这些不同执行单元接入统一运行链路，使企业 Runtime 不需要理解每一种底层实现细节。

### Gateway / Client：连接业务应用

Gateway / Client 面向业务应用提供稳定调用入口，屏蔽底层 Runtime、协议和物理部署差异。

业务应用主要关注：

- 调用哪个 Agent；
- 当前调用状态；
- 是否需要继续输入；
- 最终结果是什么。

## 快速开始

快速上手指南详见 [guides/README.md](https://gitcode.com/openJiuwen/agent-solution/blob/common/guides/README.md)

## 参与贡献

欢迎通过 Issue、Pull Request 或设计讨论参与 openJiuwen agent-solution 的演进。提交贡献前请阅读 [CONTRIBUTING.md](CONTRIBUTING.md)。

## 开源许可证

本项目依据 [Apache License 2.0](LICENSE) 授权。
