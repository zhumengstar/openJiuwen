"""Agent 运行取消登记。

同步运行（`POST /api/agent/runs`、A2A SendMessage）在请求线程里经
`asyncio.run` 执行 SDK；取消入口是另一个请求线程。这里保存 **run_id →
线程安全的取消回调**，取消请求只负责把取消投递到持有该运行事件循环的线程
（`loop.call_soon_threadsafe`），不直接触碰 SDK 对象。

与 `api.agent._stream_tasks` 的分工：流式任务仍由原注册表管理（其归属与
D-CANCEL-OWNER 语义不变）；本模块补的是同步/非流式运行的生命周期，二者都
由 `/api/agent/runs/{run_id}/cancel` 统一入口处理。
"""

from __future__ import annotations

import threading
from collections.abc import Callable

_lock = threading.Lock()
_cancels: dict[str, Callable[[], None]] = {}


def register(run_id: str, cancel: Callable[[], None]) -> None:
    """登记某 run 的取消回调（同一 run 重复登记以最后一次为准）。"""
    if not run_id:
        return
    with _lock:
        _cancels[run_id] = cancel


def unregister(run_id: str) -> None:
    if not run_id:
        return
    with _lock:
        _cancels.pop(run_id, None)


def request_cancel(run_id: str) -> bool:
    """向运行线程投递取消；返回是否确有在途运行被投递（不代表已终止）。"""
    if not run_id:
        return False
    with _lock:
        cancel = _cancels.get(run_id)
    if cancel is None:
        return False
    try:
        cancel()
    except Exception:  # 运行已结束/循环已关闭：取消投递失败不升级为业务错误
        return False
    return True


def active(run_id: str) -> bool:
    with _lock:
        return run_id in _cancels


def reset() -> None:
    """测试隔离：清空登记表。"""
    with _lock:
        _cancels.clear()
