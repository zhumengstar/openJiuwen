---
title: Workflow Agent 工程
description: Workflow Agent 工程的源码组织、运行前置与验证步骤。
audience: both
---

# Workflow Agent 工程

DAG 编排的完整能力闭环：LLM 处理 -> 工具校验 -> 分支 -> 人工（HITL）/ 自动收尾。

```text
src/workflow_agent/agent/definition.py    # DAG 编排：Start / LLM / Tool / Branch / Questioner / End
src/workflow_agent/agent/check_tool.py    # 本地工具：风险等级判定
src/workflow_agent/service/               # 宿主配置、工作流注册、Handler、组合根
resources/application.yml                 # 卡片元数据与技能项
```

## 三处装配约束

1. **注册为工作流资源**：将 Workflow 注册到运行资源中，由 Runtime 的 `AgentCoreHandler` 根据工作流标识选择工作流执行入口。DAG 编排使用 Workflow 原生 API。
2. **工作流注册必须在事件循环内**：编译过程使用异步原语，模块导入期注册会失败，因此注册挂在组合根的 `init_hooks` 上。
3. **工具绑定用实例**：`ToolComponent(config)` 在构造期就会向运行资源要实例，只给 `tool_id` 而工具尚未注册时构造即失败；本工程用 `bind_tool(tool)` 绑实例，把顺序耦合去掉。

## 坑位

模型端点在**构造期**校验：provider 为 openai 时 `LLM_API_KEY` 与 `LLM_API_BASE` 必填，缺任一项在装配阶段即抛错，不是到调用时才失败。服务层把它翻译成一句指向 `deploy/.env.example` 的提示。

## 装配门禁

```bash
# runtime 尚未发包，先克隆：git clone --branch common https://gitcode.com/openJiuwen/agent-solution.git
export RUNTIME_ROOT=/path/to/agent-solution/common/agent-runtime-ext-python
PYTHONPATH=src:$RUNTIME_ROOT python -m pytest -q tests
```

七项：分层红线、工具阈值边界、缺端点的失败语义、服务层错误提示、DAG 可构造、工作流资源登记与执行入口择取、A2A 卡片技能项。

## 启动

```bash
cp deploy/.env.example deploy/.env && set -a; . deploy/.env; set +a
PYTHONPATH=src:$RUNTIME_ROOT python -m workflow_agent.service.application
```

HITL 分支触发后，A2A 侧表现为 input-required；恢复路径见 `docs/how-to/workflow-agent.md`。
