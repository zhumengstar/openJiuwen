---
title: Interactive Agent 工程
description: Interactive Agent 工程的源码组织、运行前置与验证步骤。
audience: both
---

# Interactive Agent 工程

交互式 Agent 的协议闭环：`agent/` 是真实业务 Agent 的语义层位置，本示例刻意留空；`service/` 保存确定性交互式 `AgentHandler` 替身、REST 组合根和配置，`resources/` 保存运行配置，`tests/` 保存直接调用和 HTTP 验收。

```bash
# runtime 尚未发包，先克隆：git clone --branch common https://gitcode.com/openJiuwen/agent-solution.git
export RUNTIME_ROOT=/path/to/agent-solution/common/agent-runtime-ext-python
PYTHONPATH=src:$RUNTIME_ROOT \
  python -m pytest -q tests
```

## 配置与 `.env`

`resources/application.yml` 中的 `runtime:` 是本宿主命名空间，承载宿主旋钮，不是 runtime 的 `openjiuwen.service` 配置。本工程没有从环境变量绑定 runtime 配置。runtime 使用 `OPENJIUWEN__SERVICE` 和双下划线层级，且不自动读取 `.env`；启动方应复制 `deploy/.env.example` 为 `.env` 后显式加载。
