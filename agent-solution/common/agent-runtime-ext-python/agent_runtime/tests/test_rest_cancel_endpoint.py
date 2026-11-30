# coding: utf-8

"""自定义 REST 面的 cancel 端点与 404 契约（P1 对外逐字节一致）。

## 缺口

委员会领域席位提出 P-1「对外面清单锁」，并给出实测差集。其中两项经复算成立：

| 对外面 | 存量 | 我方（本文件之前） |
|---|---|---|
| `POST /v1/{channel_path}/cancel` | `dispatch.py:626` `cancel_task` | **不存在** |
| 路由未匹配的 404 形态 | `dispatch.py:641` `channel_route_not_found` | **不存在** |

存量契约（`dispatch.py:620-648` 逐字读出，非推断）：
- 路径 `POST /v1/{channel_path:path}/cancel`；
- 先用 `base_path`（去掉尾部 `/cancel`）走 `adapter_registry.match_route`；
- 匹配不到 → **404** + `{"success": false, "error": "channel_route_not_found",
  "message": "no channel route matched: {base_path}"}`；
- 匹配到 → 从 path 参数取 `conversation_id`（兼容 `conv_id`）→ `executor.cancel_task(...)`
  → **200** + `{"status": "cancel_requested"}`。

P1 的要求是**对外与存量逐字节一致**，所以这里锁的是**存量的形态**，不是我认为更好的形态：
`success: false` 这个字段名、`error` 与 `message` 的分工、`no channel route matched: ` 这个
前缀、以及 `cancel_requested` 这个字面值，都按存量原样。

## 为什么这是 P1 而不是"新功能"

存量有、我方无，就是对外面缺一块。客户端调 cancel 会拿到 FastAPI 默认的 404
（`{"detail": "Not Found"}`），与存量的 `channel_route_not_found` 形态不同——
**差异发生在错误路径上，恰恰是最不容易被发现、也最容易被当成"客户端自己的问题"的地方。**
"""
from __future__ import annotations


class _Orch:
    def __init__(self) -> None:
        self.cancelled: list[str] = []
        #: 端点调到本替身的次序，判据据它核对「置位在落终态之前」。
        self.calls: list[str] = []

    def mark_cancelled(self, conversation_id: str, **_kw) -> int:
        """同步置位，不通知——端点必须在落 Task 终态**之前**调它。

        缺了这个方法，端点会当场 `AttributeError`。**替身必须跟上端口**：
        本文件上一次的教训正是反面（替身"实现"了一个编排层根本没有的方法，
        于是取消在生产上恒为空操作，而判据一直是绿的）。
        """
        self.calls.append("mark")
        self.cancelled.append(conversation_id)
        return 1

    async def cancel_active(self, conversation_id: str) -> int:
        # 方法名必须与真实编排层一致。此前这里叫 cancel，而编排层上只有 cancel_active，
        # 于是路由用 getattr 探测失败、静默跳过，取消在生产上恒为空操作却回受理成功——
        # 而本组判据因为替身"实现"了那个不存在的方法，一直是绿的。
        self.calls.append("notify")
        self.cancelled.append(conversation_id)
        return 1


def test_stub_orchestrator_matches_real_contract():
    """替身的取消方法名必须与真实编排层一致——否则本组判据锁的是一个不存在的接口。

    这条是对上一次事故的防回归：替身曾实现 `cancel`，而编排层只有 `cancel_active`，
    路由的 getattr 探测失败即静默跳过，生产上取消恒空转，判据却全绿。

    **这条判据能失败**：把替身的方法改回 cancel，或给编排层改名，立刻转红。
    """
    from agent_runtime.application.serve import ServeOrchestrator

    stub_methods = {m for m in dir(_Orch()) if not m.startswith("_")}
    real_methods = {m for m in dir(ServeOrchestrator) if not m.startswith("_")}
    assert "cancel_active" in real_methods, "编排层的取消方法名变了，替身须同步"
    assert "cancel_active" in stub_methods, "替身未实现真实编排层的取消方法"
