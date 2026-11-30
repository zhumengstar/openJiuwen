---
title: Quick Start：已有 Agent 的服务化发布与对外集成
description: 将已经完成语义验证的 `openjiuwen` agent-core Agent 接入现有服务，通过 A2A、REST、状态与部署边界对外提供能力。
audience: both
---

# Quick Start：已有 Agent 的服务化发布与对外集成

本路径假设基于 `openjiuwen` agent-core 开发的 Agent 应用（包括 ReAct Agent、Workflow 和 DeepAgent）已经完成语义验证，且已有工程或服务组合根。它不是从零创建 Agent 的必经步骤；如果还没有 Agent，先走[开发并运行第一个 Agent](build-first-agent.md)。目标是把已有 Agent 接入现有服务，复用 agent-runtime 的 Handler、Task、取消和生命周期，不重新创建 Agent 或重复实现最小服务闭环。

首次运行前，请先按[构建 Python 运行环境](../how-to/build-environment.md)创建并激活虚拟环境，按[版本兼容与依赖要求](../compatibility.md)安装 agent-core、runtime 和协议依赖。

## Step 1：确认已有资源与 Handler 接线

确认现有工程已经满足以下接线，不要在本路径重新创建 Agent：

- 已验证的 ReAct Agent、Workflow 或 DeepAgent 仍由通用 `AgentCoreHandler` 托管，不为每种 Agent 另写适配器；
- Agent、Workflow 和 Tool 已按各自的运行资源入口登记，登记返回值已检查；
- Handler 指向正确的已验证资源，现有工程没有新增第二套推理循环、Task 状态机或协议编排；
- 需要调整时只修改现有组合根的依赖注入和配置，不复制 `agent/` 语义定义。

工作流继续使用 Workflow 资源的登记入口，Handler 的职责不变。若只是第一次创建并访问 Agent，应返回 [开发并运行第一个 Agent](build-first-agent.md)，而不是从本页重新搭建资源。

如果现有执行引擎不是 `openjiuwen` agent-core，停止本路径并进入[接入异构 Agent 框架](integrate-framework.md)。

## Step 2：选择对外协议

| 调用方 | 入口 | 组合根 | 验收重点 |
|---|---|---|---|
| 其他 Agent 或标准 A2A 客户端 | A2A | `create_a2a_app(handler, ...)` | Card、Task、状态序列、Artifact、流式事件 |
| 已有固定 JSON、鉴权头或 SSE 协议的业务系统 | 自定义 REST | `create_rest_app(handler, channel=...)` | 路由、字段映射、SSE framing、错误信封 |

A2A 最小组合根：

```python
from agent_runtime.bootstrap.a2a_app import create_a2a_app

# handler、agent_id 与 load_runtime_config 由服务工程提供。

app = create_a2a_app(
    handler,
    name=agent_id,
    config=load_runtime_config(),
)
```

自定义 REST 最小组合根：

```python
from agent_runtime.bootstrap.rest_app import create_rest_app

# handler、自定义通道与共享 store 由服务工程提供。

app = create_rest_app(
    handler,
    channel=custom_channel,
    session_store=session_store,
    task_store=task_store,
)
```

两种入口在同一进程共存时，必须共享 orchestrator 和 TaskStore，避免状态与续接分裂。协议和配置细节分别见 [A2A 指南](../how-to/a2a.md)与[自定义 REST 指南](../how-to/custom-rest.md)。

## Step 3：按现有服务边界启动并验收

先运行目标示例的装配门禁，再启动应用模块：

```bash
export RUNTIME_ROOT=/path/to/agent-solution/common/agent-runtime-ext-python
PYTHONPATH=src:$RUNTIME_ROOT python -m pytest -q tests
PYTHONPATH=src:$RUNTIME_ROOT python -m <package>.service.application
```

A2A 至少验证：

```bash
curl -fsS "$BASE_URL/.well-known/agent-card.json"
curl -sS -X POST "$BASE_URL/a2a" \
  -H 'A2A-Version: 1.0' \
  -H 'content-type: application/json' \
  -d '{"jsonrpc":"2.0","id":"1","method":"SendMessage","params":{"message":{"messageId":"m1","contextId":"c1","role":"ROLE_USER","parts":[{"text":"hello"}]}}}'
```

自定义 REST 至少验证：

```bash
curl -N -X POST "$BASE_URL/v1/<project>/agents/<agent_id>/conversations/<conversation_id>" \
  -H 'content-type: application/json' \
  -d '{"input":{"query":"hello"}}'
```

完成判据不是只有 HTTP 200。A2A 要检查 Card、Task 终态、Artifact 和事件顺序；JSON-RPC 错误可能以 HTTP 200 返回，不能只看 `curl` 退出码。REST 要检查媒体类型、原始 SSE 字节、终答和错误信封；流正常关闭即表示结束，不发送 `[DONE]` 哨兵帧。完整验收分层见[验证指南](../how-to/verification.md)。

## 下一步

- 配置怎样到达运行行为：[配置驱动装配](../how-to/config-driven-agent.md)
- Task 与状态后端怎么选择：[Task 状态与缓存](../how-to/state-and-cache.md)
- 如何接入宿主并部署服务：[部署指南](../how-to/deployment.md)
- 可 import 的组合根与领域类型：[runtime API](../api/agent-runtime-python.md)
- 返回三条路径：[Quick Start 总览](overview.md)
