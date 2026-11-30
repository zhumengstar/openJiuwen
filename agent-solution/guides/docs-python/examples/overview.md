---
title: Python Examples 与最小工程
description: 区分独立 working baseline、Agent 类型骨架和协议闭环骨架，并说明它们与 Snippets 的边界
audience: both
---

# Python Examples 与最小工程

`examples/` 回答“从哪个完整接线起点开始”。其中只有 `minimal-agent-service/` 是自带构建配置、可以整体复制和安装的独立 working baseline；其余目录是已验证的类型或协议源码骨架。要向已有工程增加单项能力，使用 [Snippets](../snippets/overview.md)，不要复制另一个完整工程。

README 只提示先选起点；示例能否整体复制、是否可直接安装、复制后要改哪些职责文件，以本页为准。
## 三类起点

| 起点 | 解决的问题 | 使用方式 | 不证明什么 |
| --- | --- | --- | --- |
| [独立最小工程](minimal-agent-service/README.md) | Python、依赖、分层、资源登记、Handler 与 A2A Card 能否组成 working baseline | 整个目录复制为新工程，再改包名和语义层 | 不证明真实模型、Redis 或生产网络可用 |
| Agent 类型骨架 | ReAct、Workflow、DeepAgent 或 Versatile 的语义和服务接线怎样组织 | 将目标目录的 `src/`、`resources/`、`deploy/`、`tests/` 按职责并入工程 | 不自动提供独立构建配置 |
| 协议闭环骨架 | A2A、REST、交互续接等真实 wire 怎样验收 | 复用其服务装配与测试，替换确定性 Handler | 确定性替身不证明真实 Agent 或模型可用 |

`minimal-agent-service` 使用最小 ReAct + Tool 语义只是为了形成可执行闭环，不代表它是新的 Agent 类型。完成基线验证后，按 [Agent 类型选型](../how-to/agent-development-path.md)替换 `agent/` 中的语义实现。

## 标准目录与分层

```text
<project>/
├── pyproject.toml
├── src/<business_package>/
│   ├── agent/                  # Agent 语义、Tool、Rail、Workflow；不依赖 runtime
│   └── service/                # 资源登记、Handler、协议接线和组合根
├── resources/application.yml
├── deploy/.env.example
└── tests/
```

完整职责和依赖红线见[工程目录结构](../conventions/project-structure.md)。复制后必须同步修改包名、相对导入、启动入口、Agent 标识、Card、技能项、部署变量和测试断言。

## 独立 working baseline

[minimal-agent-service/](minimal-agent-service/README.md) 包含 `pyproject.toml`、语义层、服务层、资源、部署样例和测试。推荐先原样运行：

```bash
cd examples/minimal-agent-service
python -m pip install --editable ".[test]"
python -m pytest -q
```

通过后再修改：

| 目标 | 位置 |
| --- | --- |
| Prompt、Agent 类型、Tool、Rail | `src/notes_agent/agent/` |
| 资源登记、Handler 与宿主配置 | `src/notes_agent/service/configuration.py` |
| A2A/REST 入口和组合根 | `src/notes_agent/service/application.py` |
| Card、生命周期和 runtime 配置 | `resources/application.yml` |
| 部署变量 | `deploy/.env.example` |
| 语义、装配和协议证据 | `tests/` |

版本坐标只从[兼容性基线](../compatibility.md)读取；最小工程的 `pyproject.toml` 是唯一随本指南维护的可复制依赖文件。

## Agent 类型骨架

| 目录 | 能力闭环 | 对应 How-to | 当前门禁 |
| --- | --- | --- | --- |
| [react/](react/README.md) | ReAct 推理循环与本地 Tool 两步注册 | [ReAct](../how-to/react-agent.md) | 7 项 |
| [workflow/](workflow/README.md) | Workflow DAG、结构化输出、分支和收尾 | [Workflow](../how-to/workflow-agent.md) | 7 项 |
| [deepagent/](deepagent/README.md) | DeepAgent 长任务、工作区与完成判定 Rail | [DeepAgent](../how-to/deepagent.md) | 7 项 |
| [versatile/](versatile/README.md) | 远端工作流作为 Agent 参与编排 | [Versatile](../how-to/versatile-agent.md) | 18 项 |

这些目录包含完整源码和测试，但不各自复制 `pyproject.toml`。在仓内使用已安装环境和 `PYTHONPATH=src:$RUNTIME_ROOT python -m pytest -q tests` 验证；生成独立工程时以最小工程为底座，再合入所选类型骨架。

## 协议闭环骨架

| 目录 | 验收对象 | 对应 How-to | 当前门禁 |
| --- | --- | --- | --- |
| [a2a/](a2a/README.md) | A2A Card、Task、事件和状态存储 | [A2A](../how-to/a2a.md) | 33 项 |
| [rest/](rest/README.md) | 自定义 REST、SSE 与错误信封 | [Custom REST](../how-to/custom-rest.md) | 12 项 |
| [interactive/](interactive/README.md) | 中断、补充输入、恢复和真实 HTTP/SSE 往返 | [Interrupt/Resume](../how-to/interrupt-and-resume.md) | 12 项 |
| [deepseek/](deepseek/README.md) | 模型配置形态与 REST 宿主装配 | [安装与运行](../how-to/setup-and-run.md) | 12 项 |

这些目录的 `agent/` 可以刻意为空：确定性替身实现的是 runtime `AgentHandler`，属于 `service/handler.py`，不能为了填目录而放进语义层。

## Examples 与 Snippets

| 判断问题 | 选择 |
| --- | --- |
| 需要新建工程并先获得可运行基线 | 复制 `minimal-agent-service/` |
| 需要替换 Agent 类型或复用协议测试闭环 | 合入对应 Example |
| 已有工程，只增加一个 Handler、Channel、配置段或测试工件 | 按 How-to 标注动作使用 Snippet |

Snippet 的目标路径只是推荐落点；落盘前必须判断动作是“新增、替换、合并、仅验收”中的哪一种。完整映射见[增量片段索引](../snippets/overview.md)。

## 验证分层

```text
unit/semantic → assembly → contract（有 SPI 时）→ wire → deploy → upgrade rerun
```

示例测试不访问真实模型；测试数量以实际命令输出为准。验证各层证明什么见[验证指南](../how-to/verification.md)。

## See also

- [Python Quick Start](../quick-start/overview.md)
- [工程目录结构](../conventions/project-structure.md)
- [How-to 总览](../how-to/overview.md)
- [Snippets](../snippets/overview.md)
