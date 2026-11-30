---
title: Agent Solution Java 用户手册导览
description: openJiuwen 社区行业智能体 java 版的用户指南入口
audience: both
---

# Agent Solution Java 用户手册导览

本目录提供 Java 版 Agent 的版本说明、快速上手、任务指南、示例和 API/SPI 参考。本页用于帮助你选择下一步要看的文档。

## 推荐阅读顺序

目录按字母排序时不代表阅读顺序。第一次进入时，建议按下面的编号走：

1. **确认依赖来源**：先看 [版本兼容与依赖坐标](compatibility.md)，确认 Java、Spring Boot 和 `agent-solution` 发布 POM 的依赖关系。
2. **快速上手**：再看 [Quick Start 总览](quick-start/overview.md)，选择从零开发、已有 Agent 服务化或 SPI 二开路径。
3. **按场景开发**：需要增加具体能力时，从 [How-to 总览](how-to/overview.md) 进入对应任务页。
4. **复制代码起点**：需要完整骨架看 [示例与最小工程](examples/overview.md)，只叠加单项能力看 [Snippets 索引](snippets/overview.md)。
5. **查可用接口**：直接调用框架能力看 [API 总览](api/overview.md)，需要扩展框架能力时看 [SPI 总览](spi/overview.md)。
6. **确认工程写法**：落代码前核对 [工程规范](conventions/project-conventions.md) 和 [目录结构](conventions/project-structure.md)。
7. **理解设计背景**：需要判断核心仓库、调用链或机制边界时，再看 [架构总览](architecture/00-OpenJiuwen技术架构总览.md)。

## 先选你的路径

| 当前目标 | 入口 | 你要先完成什么 |
| --- | --- | --- |
| 从零开发 Agent | [开发并运行第一个 Agent](quick-start/build-first-agent.md) | 跑通一个可验证的 Agent 服务 |
| 已有 Agent，需要服务化 | [已有 Agent 服务化](quick-start/publish-agent-service.md) | 把已有 Agent 接入服务入口，对外提供调用接口 |
| 默认能力不够，需要扩展框架能力 | [SPI 二次开发](quick-start/extend-openjiuwen.md) | 找到最合适的扩展点，补齐实现与测试 |

不确定选哪条时，先回到 [Quick Start 总览](quick-start/overview.md)。如果要接入 AgentScope 或自研执行引擎，请看 [接入异构 Java Agent 框架](quick-start/integrate-framework.md)。

## 跑通一个最小工程

开始写业务代码前，先选择一个可运行起点：

| 场景 | 起点 | 最小动作 |
| --- | --- | --- |
| 第一次确认服务能启动和调用 | [独立最小工程](examples/minimal-agent-service/) | 先执行 `mvn test` 和 `mvn package` |
| 已有工程，需要 Agent 类型骨架 | [完整示例索引](examples/overview.md) | 选择 ReAct、Workflow、DeepAgent 或 Versatile 示例 |
| 已有服务，只增加一项能力 | [Snippets 索引](snippets/overview.md) | 按对应 How-to 页说明新增、替换或合并片段 |

详细说明请进入 [示例与最小工程](examples/overview.md) 或 [Snippets 索引](snippets/overview.md) 查看。

## 目录分工

| 目录/文件 | 回答的问题 |
| --- | --- |
| [compatibility.md](compatibility.md) | 应使用哪些版本、坐标和运行前置？ |
| [quick-start/](quick-start/overview.md) | 如何沿最短路径第一次成功？ |
| [how-to/](how-to/overview.md) | 如何完成一个具体开发任务？ |
| [examples/](examples/overview.md) | 哪个完整骨架可以复制？ |
| [snippets/](snippets/overview.md) | 在已有工程上叠加哪个文件或配置片段？ |
| [api/](api/overview.md) | 哪些公开类型可以直接调用？ |
| [spi/](spi/overview.md) | 默认能力不足时实现哪个扩展点？ |
| [conventions/](conventions/project-conventions.md) | 哪些分层、依赖方向、代码生成和目录规则不能越过？ |
| [architecture/](architecture/00-OpenJiuwen技术架构总览.md) | 核心仓库和运行链路是什么关系？ |

## 源码仓库（排查实现时使用）

开发时请以 `agent-solution` 发布 POM 中的依赖关系为准；源码仓库只用于维护者排查实现细节。

- [agent-core-java](https://gitcode.com/openJiuwen/agent-core-java)
- [agent-runtime-java](https://gitcode.com/openJiuwen/agent-runtime-java)
- [agent-solution](https://gitcode.com/openJiuwen/agent-solution)
