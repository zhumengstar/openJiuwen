---
name: "skill-find"
description: "技能发现与使用指南——帮助你发现、选择和使用系统中的可用技能和工具。当你不确定有哪些技能可用，或需要找到适合当前任务的工具时使用。"
model_role: "main"
source: builtin
---

# 技能发现与使用指南

本技能指导你如何发现、选择和使用系统中的可用技能。

## 技能分类

系统中的技能按用途分为三大类，**只在对应场景下调用**：

### 分析类（知识库分析、文档处理）
用于知识库内容的检索、分析、总结、报告生成等任务。
- deep-research — 深度研究方法论
- chunked-analysis — 分组分析方法论
- precise-qa — 精确问答
- sql-query — SQL 查询最佳实践
- 以及其他分析型技能（对比分析、实体提取、文档摘要等）

### 编程类（Superpowers 开发工作流）
**仅在用户要求编写代码、修复 bug、代码审查、创建功能等编程任务时调用。**
普通分析、搜索、问答等任务**绝不要**调用这些技能。
- brainstorming — 编码前的需求探索和设计
- writing-plans — 编写实现计划
- executing-plans — 执行实现计划
- subagent-driven-development — 子Agent驱动开发
- dispatching-parallel-agents — 并行Agent分发
- test-driven-development — 测试驱动开发
- systematic-debugging — 系统化调试
- requesting-code-review — 请求代码审查
- receiving-code-review — 接收代码审查反馈
- verification-before-completion — 完成前验证
- finishing-a-development-branch — 完成开发分支
- using-git-worktrees — Git worktree 隔离工作区
- writing-skills — 编写新技能
- coding-assistant — 代码编写助手
- code-review — 多角度代码审查
- skillify — 过程捕获为技能

### 领域类（插件提供的专业领域技能）
**仅在用户任务明确属于该领域时调用。**
- judicial-analysis 插件的技能（证据链、时间线重建、实体网络等）— 仅在公检法案件分析场景下使用

## 判断标准

| 用户意图 | 调用的技能类别 | 示例 |
|---------|-------------|------|
| 分析文档/知识库 | 分析类 | "帮我分析这份报告"、"这些数据有什么趋势" |
| 写代码/修bug/做功能 | 编程类 | "帮我写一个函数"、"这个bug怎么修"、"重构这段代码" |
| 特定领域任务 | 对应领域插件技能 | "分析这起案件的证据链" |
| 不确定用什么 | 先 skill_search 查看 | |

**重要原则：不要"大炮打蚊子"——分析文档时不要调 coding-assistant，写代码时不要调 deep-research。**

## 发现技能

1. **skill_search** — 搜索所有已注册的本地技能
2. **skill_hub_search** — 搜索 SkillHub 远程技能注册中心
3. **tool_discover** — 搜索所有可用的工具
4. **list_skills** — 列出当前已注册的自定义技能

## 使用技能

使用 **skill_invoke** 调用技能：
- skill_invoke(skill_name="deep-research", input="分析 XX 技术的发展趋势")
- 技能会提供专业的方法论指导，帮助更高效地完成任务

## 安装远程技能

- **skill_hub_search** — 搜索 SkillHub
- **skill_hub_install** — 下载并安装

## 创建技能

如果现有技能不满足需求，使用 **skill_create** 创建自定义技能。

## 创建工具

如果需要全新的能力，使用 **tool_create** 创建自定义工具。