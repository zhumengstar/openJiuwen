---
title: Versatile Agent 工程
description: Versatile Agent 工程的源码组织、运行前置与验证步骤。
audience: both
---

# Versatile Agent 工程

远端 Agent 的完整能力闭环：`agent/` 保存远端 Agent 的语义身份，`service/` 保存 Versatile adapter、fake remote 和探针，`resources/` 保存远端配置，`tests/` 保存 socket/adapter 验收。

```bash
# runtime 尚未发包，先克隆：git clone --branch common https://gitcode.com/openJiuwen/agent-solution.git
export RUNTIME_ROOT=/path/to/agent-solution/common/agent-runtime-ext-python
PYTHONPATH=src:$RUNTIME_ROOT \
  python -m pytest -q tests
```

## 配置与 `.env`

`resources/application.yml` 位于示例宿主自己的 `example-host` 命名空间，不会由 `RuntimeConfig` 自动绑定。宿主读取这些值后构造 `VersatileConfig`；本探针为了使用运行时启动的随机端口，直接用 `FakeVersatileService.url_template()` 构造相同配置。runtime 不自动读取 `.env`；启动方应复制 `deploy/.env.example` 为 `.env` 后显式加载。
