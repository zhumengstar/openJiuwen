# JiuwenSwarm Java 技术文档

[中文](README.md) · [English](../en/README.md)

本文档按“概念与场景 → 使用流程 → 配置与执行原理 → 验证与排障”组织，
分别介绍单 Agent、集群协作和 Code 工作模式。内容面向当前 Java 实现，不将 Python 的全部能力视为已迁移。

## 阅读入口

| 文档 | 主要内容 |
| --- | --- |
| [单 Agent 模式](single-agent-mode.md) | 模型配置、流式对话、提示词、工具循环、权限及会话恢复 |
| [集群（Swarm）模式](swarm-mode.md) | 默认模板、建队、成员通信、任务调度、完成判断及恢复 |
| [Code 模式](code-mode.md) | 项目绑定、Code Runtime、子 Agent、Worktree、Git 与轮次 diff |
| [WebUI 开发与启动](../webui-development.md) | 环境准备、三项服务启动、浏览器测试和打包 |
| [Team Code 权限与生命周期](../team-code-permission-lifecycle.md) | 审批续接、资源隔离和失败判断的详细设计 |
| [Team 恢复机制](../team-resume-recovery.md) | 任务图恢复、成员队列及恢复限制 |
| [文件交付](../web-file-delivery.md) | `send_file_to_user`、附件访问与交付边界 |

## 模式之间的关系

单 Agent 与集群决定“由谁执行”；Work 与 Code 决定“使用什么工作环境”。
Code 不是与集群互斥的第三种 Agent 类型。

| 使用方式 | Web 会话 `mode` | `work_mode` | 说明 |
| --- | --- | --- | --- |
| 单 Agent 日常任务 | `agent` | `work` | 一个主 Agent 对话和调用工具 |
| 集群日常任务 | `team` | `work` | Leader 与成员共同执行 |
| 单 Agent 编码 | `agent` | `code` | Code 配置、项目工具与 Git 视图 |
| 集群编码 | `team` | `code` | 集群执行链与 Code 工作环境组合 |

内部模式解析见 [ModeMatrix](../../jiuwenswarm-common/src/main/java/com/openjiuwen/swarm/common/ModeMatrix.java)。
内部别名、规划模式枚举的存在，不代表所有通道都已实现对应入口；这三篇文档以以上四种组合为范围。

## 共同运行架构

```text
浏览器 WebUI
  → Gateway：请求路由、模型配置、项目与文件访问、Git 订阅
  → AgentServer：会话控制、运行时选择、流式事件、团队协调
  → Agent Runtime：执行请求、取消和服务运行边界
  → Agent Core：模型、Agent、工具循环、通用 rails 与 Team 能力
```

Swarm 负责将这些能力与模板、权限、项目目录、持久化和页面协议连接起来。
集群不等同于多台服务器部署；默认成员可以在同一个服务进程中运行。

当前前端位于 `jiuwenswarm-channel/web/frontend`。不需要启动 Python 后端，
也不再使用旧的外置前端补丁启动流程。启动方法及端口以 [WebUI 开发说明](../webui-development.md) 为准。
默认回环端口为 Server `18093`、Gateway `18999`、Vite `5174`。

三种模式都应先完成模型的“保存和选择”，再进行对话；“连接测试成功”不等于配置已经保存。
服务端目录选择始终指向后端主机，SSH 转发不会把 Mac 或 Windows 浏览器的本地目录变成服务端目录。
部署应保持回环访问或受控转发，不应直接作为公共多租户服务开放。

## 文档依据与兼容边界

本组文档于 **2026-10-13** 对照 Java `dev-ljy` 的
`1b07b3432c75ce544936e09bcd20af655a319f3d` 编写。
该版本 POM 声明 JDK 21、Core `0.1.17`、Runtime `0.1.4`；后续以当前 POM 为准。
依赖的发布可用性及固定源码构建方法见 [WebUI 开发说明](../webui-development.md) 和
[Core 兼容说明](../core-develop-compatibility.md)，不要覆盖共享 Maven 缓存中的同版本 JAR。

组织方式参考 [Python develop 文档目录](https://gitcode.com/openJiuwen/jiuwenswarm/tree/develop/docs)，
本次读取的 Python 提交为 `1ba578d922f6bbe4af06157e0b5eeb37678e9e5e`，主要参考
`docs/zh/对话.md`、`AgentTeam.md`、`模式系统.md` 和 `项目与会话管理.md`。

请区分三个版本边界：

- Java 行为迁移基线仍为 Python `0.2.5`，内部项目版本为 `0.2.5.beta1`。
- 仓库内前端基于 Python `v0.2.7`，不是 Python 最新 develop 的全部页面和后端能力。
- 本次参考的 Python develop 已使用 `agent.work.normal` 等三段式模式名；
  不能直接将这些名称替换到当前 Java Web 请求中。

文中的验证步骤是可复现检查方法，不代表每次编辑文档都重新进行了真实模型验收。
历史验收结果与当前运行中的服务版本也应分开核对。
