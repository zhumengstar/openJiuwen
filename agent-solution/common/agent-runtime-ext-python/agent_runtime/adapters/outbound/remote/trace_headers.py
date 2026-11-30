# coding: utf-8
"""出站 A2A 调用带上 W3C 链路头。

同一个 `traceparent` 走两条载体，两条都要，去掉任何一条都有一侧的下游串不起来：存量放在南向报文
`session_context` 的一个键里（存量 `_drive_sub_agent`，对外兼容面），上游放在出站请求的 HTTP 头里
（`agent-solution@common` 的 `TraceparentResolver.provideHeaders`，按 `A2APropagationHeaderProvider`
契约注册，跨服务链路的标准载体）。

上游 L2 `Feat-DFX-001` §2.2 把跨进程 traceparent 传播列为显式排除、`CL-3ff45bd6b82f` 写「不要求
主子 Agent 共享 trace」，而上游代码 `TraceparentResolver` 已实现跨进程传播；本模块跟已落地的实现
（DFX-001 读上游最新而非钉定提交，属用户对该特性的单项授权）。

采集失败不得影响执行（权威 `CL-cdcbfa53e0a8` 的 MUST）：钩子里任何异常都吞掉。
沿革见台账 NAR-0399。
"""
from __future__ import annotations

import logging
from typing import Any

_logger = logging.getLogger(__name__)

#: 幂等标记。装配可能被调用多次（多份应用、判据夹具），钩子链挂 N 层不会报错，
#: 只是每个请求多绕 N 次、且头被写 N 遍。按标记去重，只保留一层。
_INSTALLED = "_agent_runtime_traceparent_hook"

TRACEPARENT_HEADER = "traceparent"


def install_traceparent_header(httpx_client: Any) -> bool:
    """给出站客户端挂一个请求钩子，逐请求补 W3C 链路头。

    **逐请求求值，不能设成客户端的默认头**：链路头随执行流变化，
    设成默认头会让同一个客户端上所有请求都带第一次那个值——
    那比不带更糟，下游会把互不相关的调用挂进同一棵链路树。

    返回是否真的挂上了（已挂过或客户端不支持钩子时返回假）。
    """
    hooks = getattr(httpx_client, "event_hooks", None)
    if not isinstance(hooks, dict):
        # 注入的不是 httpx 客户端（判据替身、或宿主换了传输层）——不是错误，
        # 只是这条链路载体不可用；南向报文里的那一条不受影响。
        return False
    if getattr(httpx_client, _INSTALLED, False):
        return False

    async def _hook(request: Any) -> None:
        try:
            from opentelemetry.propagate import inject  # noqa: PLC0415
        except ImportError:
            return
        try:
            carrier: dict = {}
            inject(carrier)
            value = carrier.get(TRACEPARENT_HEADER)
            if value:
                request.headers[TRACEPARENT_HEADER] = value
        except Exception:  # noqa: BLE001  采集失败不得影响执行（CL-cdcbfa53e0a8）
            _logger.warning("出站链路头注入失败，本次调用不带该头", exc_info=True)

    hooks.setdefault("request", []).append(_hook)
    setattr(httpx_client, _INSTALLED, True)
    return True


__all__ = ["TRACEPARENT_HEADER", "install_traceparent_header"]
