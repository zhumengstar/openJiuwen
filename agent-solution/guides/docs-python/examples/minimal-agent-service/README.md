---
title: Python Agent 独立最小工程
description: Python Agent 独立最小工程的源码组织、运行前置与验证步骤。
audience: both
---

# Python Agent 独立最小工程

这是验证 Python、依赖、agent-core 语义层、runtime 装配和 A2A Card 的 working baseline，不是新的 Agent 类型。工程使用最小 ReAct + Tool 闭环；确定需求类型后，可以用 `react/`、`workflow/` 或 `deepagent/` 的语义层替换 `src/notes_agent/agent/`。

## 1. 准备 runtime

runtime 尚未发布到包索引，先从源码安装：

```bash
git clone --branch common https://gitcode.com/openJiuwen/agent-solution.git
export RUNTIME_ROOT="$PWD/agent-solution/common/agent-runtime-ext-python"
python -m venv .venv
. .venv/bin/activate
python -m pip install --upgrade pip
python -m pip install -e "${RUNTIME_ROOT}[test]"
```

## 2. 安装并测试本工程

```bash
python -m pip install -e ".[test]"
python -m pytest -q
```

测试不访问模型网络，覆盖 Tool、语义层分层、Agent 构造、资源登记、Handler 和 A2A Card。通过表示 working baseline 接线正确，不表示真实模型、Redis 或生产网络已就绪。

## 3. 启动和验证

```bash
cp deploy/.env.example deploy/.env
# 填写 LLM_API_KEY、LLM_API_BASE、LLM_MODEL 和 LLM_PROVIDER
set -a
. deploy/.env
set +a
notes-agent
```

另开终端：

```bash
curl -fsS http://127.0.0.1:18091/.well-known/agent-card.json
```

## 4. 开发时修改哪些文件

| 目标 | 修改位置 |
| --- | --- |
| Prompt、Agent 类型和 Tool 声明 | `src/notes_agent/agent/` |
| 运行资源登记、Handler 和宿主配置 | `src/notes_agent/service/configuration.py` |
| A2A/REST 组合根和启动入口 | `src/notes_agent/service/application.py` |
| Card、生命周期和 runtime 配置 | `resources/application.yml` |
| 部署变量名和非敏感默认值 | `deploy/.env.example` |
| 语义、装配和协议证据 | `tests/` |

保持依赖方向：`service/` 可以依赖 `agent/`，`agent/` 不得依赖 runtime、FastAPI、A2A SDK 或 Redis。
