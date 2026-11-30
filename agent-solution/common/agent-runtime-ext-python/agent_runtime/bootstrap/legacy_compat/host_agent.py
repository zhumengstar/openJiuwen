# coding: utf-8
"""按存量导入名装载宿主 Agent，接到 runtime 的执行契约上。

## 它解决什么

存量 `applications/a2a_service` 用三处硬编码把宿主 Agent 接进服务：
`app.py` 的 `from agents.EDPAgent import initialize` 在启动钩子里调一次；
`orchestrator/executor.py` 惰性 `from agents.EDPAgent import agent_stream`，每次请求调
`agent_stream(query=, conv_id=, cascade_result=, context={"body": 原始请求体, "is_sub_agent": …})`，
迭代 `{"type", "data"}` 形态的 dict 事件。

本版的对位是通用桥 `adapters/outbound/hostagent/dict_event_handler.py`——它不知道任何具体
Agent，只把「`initialize` + 产 dict 事件流的 `agent_stream`」接到 `AgentHandler` SPI。
本模块补的是那一层**存量形态的胶水**：

| 存量 | 本版 |
|---|---|
| 导入名 `agents.EDPAgent`（代码原位不动） | 同一导入名，可用 `RUNTIME_LEGACY_AGENT` 改 |
| 启动钩子调 `initialize()` | 作为桥的 `init_hook`，由 runtime 生命周期在启动阶段调一次 |
| `agent_stream(query=, conv_id=, cascade_result=, context=)` | 从 `ServeRequest` 派生同一组实参 |
| `context["body"]` = 原始请求体 | `ServeRequest.request_body`（入站按关联事实透传） |
| `context["is_sub_agent"]` = 有无子任务路径 | `bool(ServeRequest.sub_task_path)` |

## 边界

- **`agents.EDPAgent` 的 import 只出现在本模块**：它是兼容外观（发行包排除），
  领域层、应用层与 `adapters/outbound/hostagent` 都不知道具体 Agent。
- **不解释事件、不改顺序**：事件形状的翻译在桥里，逐条对齐存量 `format_event`。
- `cascade_result` 恒为空：存量用它承载子 Agent 批次回灌的续轮，本版的委派回灌走
  远端协作面（Feat-Func-004b），本模块不复刻存量的编排分支。中断续接不经它——
  同会话再发一条即续接，宿主 Agent 依会话标识自行恢复（与存量同构）。
"""

from __future__ import annotations

import importlib
import os
from typing import Any, AsyncIterator, Callable, Mapping, Optional

from agent_runtime.adapters.outbound.hostagent.dict_event_handler import DictEventStreamHandler
from agent_runtime.domain.context import ServeRequest

#: 宿主 Agent 的导入名。默认与存量 `app.py` 的导入名相同，代码放在原位即可。
DEFAULT_LEGACY_AGENT_MODULE = "agents.EDPAgent"

#: 覆盖导入名的环境变量。取本版前缀，不占用存量的命名空间。
LEGACY_AGENT_MODULE_ENV = "RUNTIME_LEGACY_AGENT"

#: 存量 `agents/EDPAgent/__init__.py` 导出的两个名字。
INITIALIZE_ATTR = "initialize"
AGENT_STREAM_ATTR = "agent_stream"

Importer = Callable[[str], Any]


def legacy_agent_module_name(env: Optional[Mapping[str, str]] = None) -> str:
    """本次要装载的宿主 Agent 导入名。"""
    source: Mapping[str, str] = os.environ if env is None else env
    return source.get(LEGACY_AGENT_MODULE_ENV, "").strip() or DEFAULT_LEGACY_AGENT_MODULE


def resolve_legacy_agent(
    module_name: str = DEFAULT_LEGACY_AGENT_MODULE,
    *,
    importer: Importer = importlib.import_module,
) -> tuple[Any, Any]:
    """按导入名取 `(initialize, agent_stream)`。

    两种失败各报各的原因——导入失败多半是落位或 `PYTHONPATH` 的问题，
    缺属性则是那个包不是存量约定的形态；报错混在一起会让人在错的地方找。
    """
    try:
        module = importer(module_name)
    except ImportError as exc:
        raise ImportError(
            f"导入宿主 Agent {module_name!r} 失败：{exc}。"
            f"存量的落位是 applications/a2a_service/agents/EDPAgent/，"
            f"让 a2a_service 目录在 PYTHONPATH 上；或用 {LEGACY_AGENT_MODULE_ENV} 指向别的导入名。"
        ) from exc
    missing = [name for name in (INITIALIZE_ATTR, AGENT_STREAM_ATTR) if not hasattr(module, name)]
    if missing:
        raise AttributeError(
            f"宿主 Agent {module_name!r} 缺少 {', '.join(missing)}——"
            f"存量约定它导出 {INITIALIZE_ATTR} 与 {AGENT_STREAM_ATTR} 两个名字。"
        )
    return getattr(module, INITIALIZE_ATTR), getattr(module, AGENT_STREAM_ATTR)


def legacy_stream_kwargs(
    *, query: str, conversation_id: str, metadata: Mapping[str, Any]
) -> dict[str, Any]:
    """把桥交来的三元组派生成存量 `agent_stream` 的实参。

    纯函数，判据直接核它；实参名与存量执行器的调用逐字相同。
    """
    body = metadata.get(ServeRequest.REQUEST_BODY_META_KEY)
    path = metadata.get(ServeRequest.SUB_TASK_PATH_META_KEY)
    return {
        "query": query,
        "conv_id": conversation_id,
        "cascade_result": None,
        "context": {
            "body": dict(body) if isinstance(body, dict) else {},
            "is_sub_agent": bool(path),
        },
    }


def adapt_agent_stream(
    agent_stream: Callable[..., AsyncIterator[dict]],
) -> Callable[..., AsyncIterator[dict]]:
    """把存量形态的 `agent_stream` 包成桥要的 `stream_factory(query=, conversation_id=, metadata=)`。"""

    def factory(
        *, query: str, conversation_id: str, metadata: Mapping[str, Any]
    ) -> AsyncIterator[dict]:
        return agent_stream(
            **legacy_stream_kwargs(query=query, conversation_id=conversation_id, metadata=metadata)
        )

    return factory


def build_legacy_agent_handler(
    *,
    agent_id: str,
    module_name: Optional[str] = None,
    env: Optional[Mapping[str, str]] = None,
    importer: Importer = importlib.import_module,
) -> DictEventStreamHandler:
    """装出一个按存量约定驱动宿主 Agent 的处理器。

    `initialize` 作桥的启动钩子——runtime 生命周期在启动阶段调它一次，与存量在
    启动钩子里调一次同构；启动失败即中止启动，不带病进流量。
    """
    name = module_name or legacy_agent_module_name(env)
    initialize, agent_stream = resolve_legacy_agent(name, importer=importer)

    async def init_hook() -> None:
        await initialize()

    return DictEventStreamHandler(
        agent_id=agent_id,
        stream_factory=adapt_agent_stream(agent_stream),
        init_hook=init_hook,
    )


__all__ = [
    "AGENT_STREAM_ATTR",
    "DEFAULT_LEGACY_AGENT_MODULE",
    "INITIALIZE_ATTR",
    "LEGACY_AGENT_MODULE_ENV",
    "adapt_agent_stream",
    "build_legacy_agent_handler",
    "legacy_agent_module_name",
    "legacy_stream_kwargs",
    "resolve_legacy_agent",
]
