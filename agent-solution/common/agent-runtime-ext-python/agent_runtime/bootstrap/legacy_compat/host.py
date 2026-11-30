# coding: utf-8
"""存量形态的宿主：参考宿主的装配 + 按存量导入名装载的宿主 Agent。

## 它在两种方式里的位置

| 方式 | 宿主 | 处理器从哪来 |
|---|---|---|
| SDK 方式 | 集成方自己的进程 | 集成方实现 `AgentHandler`（对位 Java 的 `EdpaExtHandler`） |
| 存量方式 | **本模块**（由 `python -m agent_runtime.bootstrap.legacy_compat` 起） | `host_agent.py` 按 `agents.EDPAgent` 装载 |

存量方式只是绞杀者迁移的过渡形态：升级方先按它跑通，宿主 Agent 给出自己的处理器后切
SDK 方式，本模块随之下线。

## 与参考宿主的关系

**只多一样东西**：处理器。共享存储、配置文件、协议入口、Skill Hub 装饰、健康与探测端点
全部沿用 `deploy/host_app.py` 的 `create_app`——两种方式的对外形态因此逐字相同，
差的只是背后是谁在执行。

`RUNTIME_BACKEND` 设了值时不装载宿主 Agent，改用参考宿主的内建两档（替身／透传工作流）。
这是给验证留的口：部署级端到端可以在没有宿主 Agent 的环境里验部署契约本身。
"""

from __future__ import annotations

import importlib
import logging
import os
from typing import Any, Mapping, Optional

from agent_runtime.bootstrap.legacy_compat.host_agent import build_legacy_agent_handler

_logger = logging.getLogger(__name__)

#: 参考宿主的后端选择变量。设了值即表示「不装载宿主 Agent，用内建后端」。
BACKEND_ENV = "RUNTIME_BACKEND"

#: 宿主 Agent 的服务身份：存量用 `DPA_AGENT_ID` 标识它；未设时沿用参考宿主的默认身份。
AGENT_ID_ENV = "DPA_AGENT_ID"


def uses_builtin_backend(env: Optional[Mapping[str, str]] = None) -> bool:
    """`RUNTIME_BACKEND` 有值即用参考宿主的内建后端，不装载宿主 Agent。"""
    source: Mapping[str, str] = os.environ if env is None else env
    return bool(source.get(BACKEND_ENV, "").strip())


def legacy_agent_id(env: Optional[Mapping[str, str]] = None, *, default: str) -> str:
    """宿主 Agent 的服务身份：存量的 `DPA_AGENT_ID`，未设时用参考宿主默认身份。"""
    source: Mapping[str, str] = os.environ if env is None else env
    return source.get(AGENT_ID_ENV, "").strip() or default


def build_handler(
    env: Optional[Mapping[str, str]] = None, *, default_agent_id: str
) -> Optional[Any]:
    """存量方式的处理器；`RUNTIME_BACKEND` 有值时返回空，交回参考宿主按内建后端装。"""
    if uses_builtin_backend(env):
        _logger.info("RUNTIME_BACKEND 已设置，按参考宿主的内建后端装配，不装载宿主 Agent")
        return None
    handler = build_legacy_agent_handler(
        agent_id=legacy_agent_id(env, default=default_agent_id), env=env
    )
    _logger.info("按存量导入名装载宿主 Agent：agent_id=%s", handler.agent_id)
    return handler


def create_app() -> Any:
    """兼容入口的默认宿主工厂。

    参考宿主模块 `host_app` 在 `deploy/` 下、不在发行包内——须让 `deploy/` 在 `PYTHONPATH` 上。
    不承接项的告警由入口 `build_app` 在装配前发出，这里不再重复。沿革见台账 NAR-0600。
    """
    host_app = importlib.import_module("host_app")
    handler = build_handler(default_agent_id=getattr(host_app, "AGENT_ID", ""))
    return host_app.create_app(handler=handler)


__all__ = ["AGENT_ID_ENV", "BACKEND_ENV", "build_handler", "create_app", "uses_builtin_backend"]
