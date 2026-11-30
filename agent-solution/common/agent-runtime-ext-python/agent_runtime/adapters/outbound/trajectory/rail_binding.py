# coding: utf-8

"""TrajectoryRailBinding：按请求注册/注销轨迹 rail（DFX-001 批一）。

形态照仓内 `ClientToolBinding` 先例（`adapters/outbound/agentcore/client_tool.py` 的 `ClientToolBinding`）：
**注册一条轨，关闭即注销**——不注销的后果不是资源泄漏，而是跨请求污染：
轨留在实例上，下一个请求的事件会被它再发一份（重复上报 + 轨迹树断裂）。

**conversation_id 缺失降级**：该请求不启用轨迹 + WARN（保正确性优先，
不产生串扰 span——归属校验失去判别力时宁可没有轨迹）。
"""
from __future__ import annotations

import logging
from typing import Any, Optional

_logger = logging.getLogger(__name__)

#: 框架实例上承载回调管理器的属性名，按真实框架实例上的取值排序。
#:
#: 真实 `ReActAgent` 上是 `agent_callback_manager`；只认 `callback_manager` 时取值恒为空，
#: 每次绑定都走「无回调管理器」的降级分支，轨静默不生效。沿革见台账 NAR-0215。
#: 端侧工具绑定（`adapters/outbound/agentcore/client_tool.py`）与本模块共用这一份。
_CALLBACK_MANAGER_ATTRS = ("agent_callback_manager", "callback_manager")


class TrajectoryRailBinding:
    """一次请求的轨迹绑定：注册一条会话过滤委托 rail，关闭即注销（幂等）。"""

    def __init__(self, target: Any, rail: Any) -> None:
        self._target = target
        self._rail = rail
        self._closed = False

    async def close(self) -> None:
        """注销本次绑定的轨。幂等——请求路径上的清理常写在两处。"""
        if self._closed or self._rail is None:
            self._closed = True
            return
        self._closed = True
        await unregister_rail_quietly(
            self._target, self._rail, _logger, "轨迹轨注销失败，可能影响后续请求的轨迹"
        )


def callback_manager_of(target: Any) -> Optional[Any]:
    """取框架实例的回调管理器；拿不到就返回 None 让调用方降级。

    **按方法面判而不是按类型判**：宿主可能传进来任何实现，只要它有注册与注销
    这一对入口就够用。判类型会把合法的替代实现拒之门外。
    """
    for attr in _CALLBACK_MANAGER_ATTRS:
        manager = getattr(target, attr, None)
        if manager is not None and hasattr(manager, "register_rail"):
            return manager
    return None


async def unregister_rail_quietly(
    target: Any, rail: Any, logger: logging.Logger, failure_message: str
) -> None:
    """从框架实例的回调管理器上注销一条请求级轨。

    拿不到回调管理器即无事可做；注销失败不该让请求收尾失败，只按调用方给的
    记录器与文案记一条警告。
    """
    manager = callback_manager_of(target)
    if manager is None:
        return
    try:
        await manager.unregister_rail(rail, target)
    except Exception as exc:  # noqa: BLE001  ——注销失败不该让请求收尾失败
        #: 只记类型：框架回调管理器的异常正文不归本侧控制，可能带插件给的敏感值。
        logger.warning("%s（%s）", failure_message, type(exc).__name__)


async def bind_trajectory_rail(
    target: Any,
    *,
    conversation_id: str,
    rail_factory: Any,
) -> TrajectoryRailBinding:
    """把一次调用的轨迹能力绑成一条请求级轨（异步入口：register_rail 是协程）。

    参数 target：框架 agent 实例（回调管理器挂在它上面）。
    参数 conversation_id：本次调用的会话标识（轨的归属校验键）；
        **为空即降级**——不注册、不启用轨迹（返回空绑定）。
    参数 rail_factory：`(conversation_id) -> rail` 的构造回调（由装配层给，
        产出绑定本请求会话的 SessionFilteredRail）。
    """
    if not conversation_id:
        _logger.warning("conversation_id 缺失，本请求不启用轨迹（降级）")
        return TrajectoryRailBinding(target, None)

    manager = callback_manager_of(target)
    if manager is None:
        _logger.warning("框架实例无回调管理器，本请求不启用轨迹")
        return TrajectoryRailBinding(target, None)

    try:
        rail = rail_factory(conversation_id)
    except Exception:  # noqa: BLE001  ——轨构造失败=本请求无轨迹，绝不上抛
        # **就地兜住**：轨构造失败只意味着本请求不启用轨迹。调用方 `handler.stream_query` 在这次调用外
        # 另有 `except Exception` 降级，就地兜住让失败停在轨迹这一层、日志点明是轨构造。rail_factory 的
        # 引擎形态探测（assembly 的 `_span_manager` 取值）本就承认 AttributeError 可逸出。
        _logger.warning("轨迹轨构造失败，本请求不启用轨迹", exc_info=True)
        return TrajectoryRailBinding(target, None)
    if rail is None:
        return TrajectoryRailBinding(target, None)

    try:
        await manager.register_rail(rail, target)
    except Exception:  # noqa: BLE001  ——注册失败=本请求无轨迹，不影响执行
        _logger.warning("轨迹轨注册失败，本请求不启用轨迹", exc_info=True)
        return TrajectoryRailBinding(target, None)
    return TrajectoryRailBinding(target, rail)
