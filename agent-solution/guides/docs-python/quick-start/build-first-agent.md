---
title: Quick Start：开发并运行第一个基于 openjiuwen agent-core 的 Agent
description: 从环境准备到运行 ReAct Agent，完成最小服务化并执行一次会触发 Tool 的真实请求。
audience: both
---

# Quick Start：开发并运行第一个基于 openjiuwen agent-core 的 Agent

目标是在一个最小 ReAct 服务工程里完成“模型判断 -> 调用本地 Tool -> 返回终答”的闭环。这里已经包含最小服务化和访问验证；装配门禁不需要模型凭据，最后一次真实请求需要可访问的模型网关。

## Step 1：准备环境和工程

先从[兼容性基线](../compatibility.md)确认 Python、agent-core、runtime commit 和协议依赖，再准备 runtime 源码、虚拟环境和文档示例路径：

```bash
git clone --branch common https://gitcode.com/openJiuwen/agent-solution.git
export RUNTIME_ROOT="$PWD/agent-solution/common/agent-runtime-ext-python"
export DOCS_ROOT=/path/to/agent-solution/guides/docs-python

python3 -m venv .venv
. .venv/bin/activate
python -m pip install --upgrade pip setuptools wheel
python -m pip install --editable "${RUNTIME_ROOT}[test]"
```

复制整个独立最小工程：

```bash
cp -R "$DOCS_ROOT/examples/minimal-agent-service" ./first-agent
cd first-agent
python -m pip install --editable ".[test]"
```

本 runtime 尚未发布到包索引，所以必须从源码安装。最小工程已经带上构建配置、`agent/`、`service/`、资源、部署样例和测试；不要再拼接单独的 `pyproject.toml`。版本、依赖和 Windows 环境的完整说明见[构建 Python 运行环境](../how-to/build-environment.md)与[兼容性基线](../compatibility.md)。

## Step 2：运行 ReAct Agent 装配门禁

```bash
PYTHONPATH=src:$RUNTIME_ROOT python -m pytest -q tests
```

门禁覆盖语义层不反向依赖 runtime、Tool 执行体、Agent 资源登记、Handler 解析和 A2A Card 技能项。此时不要求模型凭据；通过表示工程接线正确，不表示真实模型已经可用。

需要理解关键代码时按下面顺序阅读：

1. `src/notes_agent/agent/definition.py`：构造 ReAct Agent，并把 Tool Card 加入能力声明。
2. `src/notes_agent/service/configuration.py`：登记 Tool 执行体和 Agent，再构造 `AgentCoreHandler`。
3. `src/notes_agent/service/application.py`：用 `create_a2a_app` 暴露服务。

完整接口和两步 Tool 注册规则见 [ReAct 指南](../how-to/react-agent.md)。

## Step 3：启动并完成一次真实调用

复制环境样例，填写模型网关，再显式装载：

```bash
cp deploy/.env.example deploy/.env
# 编辑 deploy/.env，填写 LLM_API_KEY、LLM_API_BASE、LLM_MODEL 和 LLM_PROVIDER
set -a
. deploy/.env
set +a
PYTHONPATH=src:$RUNTIME_ROOT python -m notes_agent.service.application
```

另开终端验证 Card：

```bash
curl -fsS http://127.0.0.1:18091/.well-known/agent-card.json
```

再提交一个会触发文本统计 Tool 的请求：

```bash
curl -sS -X POST http://127.0.0.1:18091/a2a \
  -H 'A2A-Version: 1.0' \
  -H 'content-type: application/json' \
  -d '{"jsonrpc":"2.0","id":"1","method":"SendMessage","params":{"message":{"messageId":"m1","contextId":"c1","role":"ROLE_USER","parts":[{"text":"请调用工具统计 hello world 的字符数"}]}}}'
```

完成判据：装配测试通过；Card 中存在 `analyze_text` 技能；请求返回 JSON-RPC `result`；模型执行过程中调用文本统计 Tool，并给出终答。前三项证明 working baseline 与 wire 接线，最后一项才证明真实模型链路。模型不可达属于环境问题，不应通过修改 runtime 掩盖。

## 下一步

- 增加自己的 Tool：[Tool 指南](../how-to/tools.md)
- 固定步骤和分支：[Workflow 指南](../how-to/workflow-agent.md)
- 目标导向长任务：[DeepAgent 指南](../how-to/deepagent.md)
- 将已有 Agent 接入现有服务并对外集成：[已有 Agent 的服务化发布与对外集成](publish-agent-service.md)
- 返回三条路径：[Quick Start 总览](overview.md)
