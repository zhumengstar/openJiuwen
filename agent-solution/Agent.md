# Agent.md

本文件为本仓库的最小项目上下文，供 AI 编码助手与新成员快速了解项目。详细内容以 [README.zh.md](README.zh.md)（中文）/ [README.md](README.md)（英文）及各模块文档为准。

## 项目背景

**openJiuwen agent-solution** 是 openJiuwen 面向 Agent 应用集成场景及行业通用场景的扩展方案仓库。

本仓不重复实现 HTTP 接入、A2A 协议、远端 card 发现与通信、会话编排等运行时能力，这些能力由 `agent-runtime-java` 提供；Agent 执行内核由 `agent-core-java` 提供。本仓在其之上交付各类扩展模块、具体 Agent 实现与配套示例。

## common 分支的上游依赖

当前 `common` 分支的根 `pom.xml` 使用以下上游依赖：

| 上游仓库 | 源码分支 | `common` 使用的 Maven 版本 |
| --- | --- | --- |
| [agent-core-java](https://gitcode.com/openJiuwen/agent-core-java/tree/930) | `930` | `0.1.16` |
| [agent-runtime-java](https://gitcode.com/openJiuwen/agent-runtime-java/tree/develop) | `develop` | `0.1.3` |

本地构建 `common` 前，先从对应上游分支构建并安装依赖构件；安装顺序为 Core、Runtime，再构建 Solution。上游分支或版本变化时，应同步更新本表与根 `pom.xml`。

## 仓库结构

| 路径 | 说明 |
| --- | --- |
| `README.md` / `README.zh.md` | 仓库主文档（英 / 中），含快速开始与各版本发布说明 |
| `pom.xml` | 根聚合 pom，可一条命令构建纳入管理的扩展与智能体 jar |
| `common/` | 全部扩展工程、Agent 实现与示例，各工程相互独立、分别构建 |
| `releasenotes/` | 各版本发布说明（中英文）与版本管理规则（[ReleaseManagement.zh.md](releasenotes/ReleaseManagement.zh.md) / [ReleaseManagement.md](releasenotes/ReleaseManagement.md)） |
| `CONTRIBUTING.md` | 贡献指引 |

## common 模块

| 模块 | 技术 | 说明 |
| --- | --- | --- |
| `common/agent-bus` | Java / Maven | 总线与入口平面：`agent-gateway`（A2A 入口网关）、`event-bus`（转发总线）、`registry-discovery-center`（注册发现中心），均可独立部署 |
| `common/agent-client` | Java / Maven | 智能体客户端 SDK（`agent-client-sdk-for-jvm`），封装服务调用、本地工具协同与流式展示 |
| `common/agent-core-ext-java` | Java / Maven | `agent-core-java` 的纯 SDK 扩展：`react-rails`（ReAct 认知护栏）、`intent-suite`（意图套件）、`studio-dsl`（Studio DSL 节点扩展） |
| `common/agent-runtime-ext-java` | Java / Maven | 运行时扩展：Custom REST 入口、Versatile / AgentScope / AgentCore-ext 等 adapter、`agent-service-bus-consumer` 等 |
| `common/agent-runtime-ext-python` | Python | 嵌入宿主的 Agent 托管运行时 SDK |
| `common/agent-evolve` | Python / uv | 智能体自进化：`evoagent`（自进化元 Agent）、`evoagent-adapter`（sidecar 适配）、`toolkits` |
| `common/agents` | Java / Python | 具体 Agent 实现：`edp-agent-java`、`edp-agent-python`、`edpa-alpha`、`pev`、`versatile-agent-java` |
| `common/example` | Java | 配套示例工程，演示各扩展模块的接入与接线方式 |
