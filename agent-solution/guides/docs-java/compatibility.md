---
title: 版本兼容与依赖坐标
description: 三仓代码仓地址、Java 与 Spring Boot 基线，以及从 agent-solution 发布 POM 获取依赖的方式
audience: both
---

# 版本兼容与依赖坐标

生成 `pom.xml`、判断能力可用性时，先看本页的依赖来源和运行基线。

## 版本口径（单一，避免歧义）

文档与示例随 `agent-solution` 一起发布，不单独维护一套 core、runtime、solution 版本号。
具体版本由 `agent-solution` 发布时的根 POM 统一确定；阅读或复制示例时，使用同一次发布中的
依赖关系即可。

## 代码仓与版本基线

| 产品（仓） | 代码仓地址 | 依赖关系 |
| --- | --- | --- |
| agent-core-java | `https://gitcode.com/openJiuwen/agent-core-java.git` | 由 agent-solution 根 POM 的 core 依赖项统一指定 |
| agent-runtime-java | `https://gitcode.com/openJiuwen/agent-runtime-java.git` | 由 agent-solution 根 POM 的 runtime 依赖项统一指定 |
| agent-solution（扩展模块） | `https://gitcode.com/openJiuwen/agent-solution.git` | solution 模块使用根 POM 的 `${revision}`，并统一管理 core/runtime 依赖 |

## 生成工程的依赖来源

示例和业务工程不需要从文档中拼出三仓版本。使用 `agent-solution` 提供的发布 POM，或复制与该发布
POM 同步的示例依赖；不要从其他项目的 README、缓存构件或代码仓目录名推断版本。

## 依赖一致性

应用、扩展 JAR、插件和测试使用同一次 solution 发布配套的 Core、Runtime 与扩展模块。
独立示例 POM 的 runtime artifact 版本应与发布 POM 中的 runtime 依赖一致，不能直接套用
solution 自身的 `${revision}`。构建时检查依赖树与最终运行 classpath，确保没有混入不匹配的构件。

## 运行基线

| 项 | 版本 | 来源 |
| --- | --- | --- |
| Java | 17 | 各仓 POM |
| Spring Boot | 4.0.7 | agent-runtime-java / agent-solution POM |

## 依赖坐标速查（生成 pom 用）

| 需要的能力 | Maven 坐标 | 版本来源 | 说明 |
| --- | --- | --- | --- |
| 服务托管骨架（任何 agent 服务必需） | `com.openjiuwen:agent-service-app` | solution 发布 POM | REST `/v1/query`、A2A 端点、生命周期与自动配置 |
| 本地 core agent 托管（ReAct / Workflow / DeepAgent） | `com.openjiuwen:agent-service-adapters-agentcore` | solution 发布 POM | 传递引入 core/runtime 基础模块，含中间件自动配置 |
| 远端 A2A 工具注入 / SkillHub | `com.openjiuwen:agent-service-adapters-agentcore-ext` | solution 发布 POM | ext handler 与 SkillHub 注入链路 |
| Runtime 动态注册发现 | `com.openjiuwen:agent-service-app-direct-registry` | solution 发布 POM | 统一注册中心目录与实例注册 |
| 动态发现部署检查 | `com.openjiuwen:agent-service-app-registry-deployment-guard` | solution 发布 POM | 发现开关开启但目录源缺失时阻止启动 |
| SkillHub SPI | `com.openjiuwen:agent-service-spec-ext` | solution 发布 POM | 自定义 `SkillHubCatalogProvider` 时直接使用 |
| 自定义 REST 协议入口 | `com.openjiuwen:agent-service-app-custom-rest` | solution 发布 POM | `CustomRestProtocolAdapter` 桥接 |
| Versatile 工作流对接 | `com.openjiuwen:agent-service-adapters-versatile` | solution 发布 POM | `VersatileAgentHandler` |
| react-rails 认知 rail | `com.openjiuwen:agent-core-ext-react-rails` | solution 发布 POM | 纯 Java，无 Spring 依赖 |
| Tool Guardrail | `com.openjiuwen:agent-core-ext-tool-guardrail` | solution 发布 POM | 工具调用前后策略校验、凭据解密与审计扩展 |
| 外部沙箱连接器 | `com.openjiuwen:agent-core-ext-sandbox` | solution 发布 POM | 将已有沙箱接到 Core Shell、文件和代码操作 |
| Intent Suite | `com.openjiuwen:agent-core-ext-intent-suite` | solution 发布 POM | 意图目录、匹配、结果动作与任务数量识别策略 |
| Studio DSL 运行时 | `com.openjiuwen:agent-core-ext-studio-dsl` | solution 发布 POM | Studio DSL/IR 装配、执行与宿主能力接口 |
| Studio DSL 离线拉取 | `com.openjiuwen:agent-core-ext-studio-dsl-fetch` | solution 发布 POM | 迁移期生成 IR bundle，不进入业务运行时 classpath |
| 直连 core SDK（不经 runtime 托管） | `com.openjiuwen:agent-core-java` | solution 发布 POM | 经 runtime adapter 传递引入时通常无需重复声明 |
| 长期记忆实现 | `com.openjiuwen:agent-core-memory-java` | 与发布 POM 的 Core 配套 | `com.openjiuwen.memory.LongTermMemory` 等记忆实现 |
| 知识库与检索实现 | `com.openjiuwen:agent-core-retrieval-java` | 与发布 POM 的 Core 配套 | `com.openjiuwen.retrieval` 下知识库、检索与后端实现 |
| Runtime 接入 Agent Bus | `com.openjiuwen:agent-service-bus-consumer` | solution 发布 POM | 将 Bus deliver 事件桥接到 Runtime A2A/Task |
| Agent Gateway | `com.openjiuwen:agent-gateway` | solution 发布 POM | A2A 北向治理与 DIRECT/BUS 转发；Java 17 |
| Event Bus 纯 Java 契约 | `com.openjiuwen:event-bus-spi` | solution 发布 POM | 信封、状态和值类型、转发端口 |
| Event Bus Spring SDK | `com.openjiuwen:event-bus-sdk` | solution 发布 POM | RocketMQ、JDBC outbox/inbox 与角色自动装配 |
| Event Bus 测试替身 | `com.openjiuwen:event-bus-testkit` | solution 发布 POM | 仅用于 test scope |
| Event Bus Relay | `com.openjiuwen:event-bus-relay` | solution 发布 POM | 独立 Relay 进程 |
| 注册发现中心 | `com.openjiuwen:registry-discovery-center` | solution 发布 POM | Card 发现、实例路由与 PostgreSQL RLS；Java 17 |
| JVM Agent Client | `com.openjiuwen:agent-client-sdk-for-jvm` | solution 发布 POM | Gateway/Runtime 调用、事件投影与本地工具 |

> Maven 依赖片段不在每篇 how-to 中重复维护；能力页只标明 artifactId，版本统一由 `agent-solution` 发布 POM 管理。

## 其他模块坐标（仅供全景参考）

以下模块属于三仓全景（见 [agent-solution 技术架构](architecture/03-agent-solution技术架构.md)），
但不是本开发指导的当前任务入口。只有明确采用对应产品时才引入：

| Maven 坐标 | 版本来源 | Java | 模块归属 |
| --- | --- | --- | --- |
| `com.openjiuwen:agent-service-adapters-agentscope` | solution 发布 POM | 17 | runtime-ext（AgentScope 适配） |
| `com.openjiuwen:pev` / `edp-agent-java` / `edpa-alpha` / `adapter-versatile-agent-java` | 各自发布说明 | 17 | agents（具体 Agent 实现，源码未完全开放） |

## 使用注意

- 版本号只在 `agent-solution` 发布 POM 中维护；本文不复制一份会过期的 core/runtime/solution 版本表。
- 需要确认某个能力是否随本次发布提供时，查看对应发布 POM 和该发布的 API 文档；不要仅凭源码目录或其他项目的示例判断。
