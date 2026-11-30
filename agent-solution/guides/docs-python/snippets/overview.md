---
title: 语义与装配增量片段（snippets）
description: Tool、Handler、Channel、配置等单文件增量，供 how-to 页面引用并并入已有的基于 `openjiuwen` agent-core 开发的 Agent 应用服务工程
audience: ai-coding
---

# 语义与装配增量片段（snippets）

本目录存放**单文件增量片段**：装配替身、协议转换、配置样例、证据模板。完整源码集在 [`examples/`](../examples/overview.md)，不在此重复。

README 不维护片段清单；新增、替换、合并或仅验收动作由对应 How-to 页面说明，本页只维护片段索引和复制规则。
| | examples/（完整源码集） | snippets/（本目录） |
|---|---|---|
| 形态 | 独立最小工程，或完整的类型/协议源码骨架 | 单文件片段（一个模块 / 一段配置） |
| 回答的问题 | 「这种 Agent 类型如何完整接线？」 | 「在已有工程上加这个能力，要加哪个文件、哪段配置？」 |
| 使用方式 | 最小工程整体复制；其他骨架按职责合入 | 按 How-to 标注的动作新增、替换、合并或仅用于验收 |

规则：

1. Python 片段是可导入的完整模块（含 import），配置片段可整段合并；但片段不是完整工程，不含入口与构建配置。
2. 仓内文件名使用 `<能力>-<工件>.<扩展名>` 便于检索。复制时按下表的**目标文件名**落盘，并按目标工程调整导入路径。
3. 每个片段至少被一篇 How-to、Quick Start 或 SPI 页引用，引用方必须说明它是“新增、替换、合并、仅验收”中的哪一种动作。

## 片段索引

| 仓内片段 | 动作与目标 | 内容 | 引用它的页面 |
|---|---|---|---|
| [handler_fixture.py](handler_fixture.py) | 仅验收；放入测试 fixture，不进入生产 Handler | 确定性流式 Handler | [framework-adapter.md](../how-to/framework-adapter.md) |
| [rest_custom_channel.py](rest_custom_channel.py) | 新增或替换 `service/protocol/channel.py` | `RestChannel` 的 `name` 与五个方法 | [custom-rest.md](../how-to/custom-rest.md) |
| [rest-error-contract.json](rest-error-contract.json) | 仅验收；不落盘 | REST 错误信封样例 | [custom-rest.md](../how-to/custom-rest.md) |
| [a2a-card-config.yml](a2a-card-config.yml) | 合并到 `resources/application.yml` | `a2a_access` Card 与技能项配置 | [a2a.md](../how-to/a2a.md) |
| [a2a-send-request.json](a2a-send-request.json) | 仅验收；不落盘 | A2A 消息提交请求体 | [a2a.md](../how-to/a2a.md)、[state-and-cache.md](../how-to/state-and-cache.md) |
| [interrupt_resume_flow.py](interrupt_resume_flow.py) | 新增为 `tests/test_resume.py` 的骨架 | 中断与续接领域调用 | [interrupt-and-resume.md](../how-to/interrupt-and-resume.md) |
| [state_task_store_memory.py](state_task_store_memory.py) | 新增单进程测试档；生产时替换真实后端 | `StateStorePort` 进程内实现 | [state-and-cache.md](../how-to/state-and-cache.md)、[middleware.md](../how-to/middleware.md) |
| [client_tool_outcome.py](client_tool_outcome.py) | 新增或合并到 `service/client_tool.py` | 客户端 Tool 结果回传 | [tools.md](../how-to/tools.md) |
| [bus_consumer.py](bus_consumer.py) | 新增或合并到 `service/bus/consumer.py` | 总线装配与共享状态注入 | [bus-events.md](../how-to/bus-events.md) |
| [framework_adapter_contract.py](framework_adapter_contract.py) | 新增为 `service/framework/translator.py` 起点 | 原生字典事件到中性事件的 translator | [framework-adapter.md](../how-to/framework-adapter.md)、[AgentHandler SPI](../spi/agent-handler.md) |
| [lifecycle_hook.py](lifecycle_hook.py) | 新增或合并到 `service/lifecycle.py` | 零参数启动钩子 | [lifecycle.md](../how-to/lifecycle.md) |
| [remote_versatile_config.py](remote_versatile_config.py) | 新增或合并到 `service/remote.py` | 远端超时与端点配置 | [versatile-agent.md](../how-to/versatile-agent.md) |
| [config-env.sh](config-env.sh) | 合并到部署启动脚本 | 环境变量覆盖与装载 | [config-driven-agent.md](../how-to/config-driven-agent.md) |
| [deployment-checklist.yml](deployment-checklist.yml) | 仅验收；作为部署记录 | 部署前后复核项 | [deployment.md](../how-to/deployment.md) |
| [verification-evidence.yml](verification-evidence.yml) | 仅验收；作为交付记录 | 分层验证证据模板 | [verification.md](../how-to/verification.md) |

所有片段都刻意省略鉴权、日志、依赖注入容器与生产密钥。
