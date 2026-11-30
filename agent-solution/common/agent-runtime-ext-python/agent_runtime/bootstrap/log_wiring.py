# coding: utf-8

"""`agent_runtime.*` 告警的日志路由助手（DEFECT-DFX-D3）。

## 它防什么

库纪律（`agent_runtime/__init__.py`）只在包根 logger 挂 NullHandler——它让
`Logger.callHandlers` 的 found 计数 ≥1，标准库的 lastResort stderr 兜底因此
被跳过，而 NullHandler 自身是 no-op：**宿主不显式配置日志时，
`agent_runtime.*` 的 WARN/ERROR 整体蒸发**。受害面恰好是全部
「能力降级/假开启防线」告警：OTel 依赖缺失降级、装配失败降级、
不支持的 OTEL_* 变量（DEFECT-DFX-D2）、trajectory.link 缺 Redis、
handler 无 set_trajectory 入口等。

uvicorn 默认 `LOGGING_CONFIG` 只配 uvicorn 系三个 logger，不配 root、不配
agent_runtime——「工厂直建 app + uvicorn 默认配置」的部署形态正落在缺口里
（`legacy_compat/entrypoint.py` 完整入口有日志装配，不受影响）。
单测看不见这个缺口：caplog 在 propagate 链上截获记录，不依赖最终 handler。

## 用法（宿主侧显式调用——库自身保持零日志配置）

- CLI 启动（`uvicorn module:app`）：部署脚本模块顶部调
  `install_agent_runtime_logging()`——uvicorn 的 dictConfig 在应用模块导入前
  已生效，本函数挂的 handler 在其后，不会被覆盖。
- 编程式启动（`uvicorn.run(...)`）：`log_config=with_agent_runtime_logging()`
  （`legacy_compat/entrypoint.py` 先例）。
"""
from __future__ import annotations

import logging
from copy import deepcopy
from typing import Optional


def install_agent_runtime_logging(level: int = logging.INFO) -> None:
    """给包根 logger 挂 stderr handler（幂等；宿主已配置则让位）。

    只动 `agent_runtime` 这一个 logger，不碰 root——这是库纪律（配置权归宿主）
    边界内给宿主的**现成接法**，不是库自行配置：已存在非 NullHandler 的
    handler 时直接返回（宿主显式配置优先）。propagate 置 False：本 handler
    已保证可见性，继续冒泡会在宿主另配 root handler 时出双份。
    """
    # 取的是包根 logger（agent_runtime）——告警路由的统一注入点，不能用
    # 模块名 logger（那管不住整棵子树的输出形态）。
    pkg = logging.getLogger("agent_runtime")
    for existing in pkg.handlers:
        if not isinstance(existing, logging.NullHandler):
            return
    handler = logging.StreamHandler()
    handler.setFormatter(logging.Formatter("%(asctime)s %(name)s %(levelname)s %(message)s"))
    pkg.addHandler(handler)
    pkg.setLevel(level)
    pkg.propagate = False


def with_agent_runtime_logging(log_config: Optional[dict] = None) -> dict:
    """把 agent_runtime logger 注入 uvicorn 风格的 dictConfig（幂等）。

    参数 log_config：既有 dictConfig 字典；None 则从
    `uvicorn.config.LOGGING_CONFIG` 深拷贝。已含 `agent_runtime` 项时不覆盖
    （宿主显式配置优先）；配置里没有可复用的 "default" handler 时自补一个
    stderr StreamHandler。
    """
    if log_config is None:
        from uvicorn.config import LOGGING_CONFIG  # noqa: PLC0415

        log_config = deepcopy(LOGGING_CONFIG)
    handlers = log_config.setdefault("handlers", {})
    if "default" not in handlers:
        handlers["default"] = {
            "class": "logging.StreamHandler",
            "stream": "ext://sys.stderr",
        }
    log_config.setdefault("loggers", {}).setdefault(
        "agent_runtime",
        {"handlers": ["default"], "level": "INFO", "propagate": False},
    )
    return log_config
