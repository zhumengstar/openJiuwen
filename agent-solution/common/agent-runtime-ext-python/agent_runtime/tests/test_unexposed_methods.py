# coding: utf-8

"""推送配置管理方法的不暴露层——**纵深那一层**的判据。

## 为什么单独立一组

线级判据从协议入口进，只能验到「对外表面对不对」。本组验两件线级验不到的事：

- **该拦的都拦了、不该拦的照常转发**——线级只覆盖得到协议库当前分派的那几个方法名，
  而覆写集合写多了（把不该拦的拦掉）线级不一定看得见。
- **协议库新增同族方法时装配期就报错**。这是本层唯一能自证失效的机制：漏掉一个方法
  是静默的，那个方法会照常可用，线上没有任何信号。
"""
from __future__ import annotations

import pytest

pytest.importorskip("a2a")

from a2a.utils.errors import PushNotificationNotSupportedError  # noqa: E402

from agent_runtime.adapters.inbound.a2a.unexposed_methods import (  # noqa: E402
    UNEXPOSED_PUSH_CONFIG_METHODS,
    UNEXPOSED_PUSH_CONFIG_WIRE_METHODS,
    UnexposedPushConfigHandler,
)


class _Reachable:
    """会记录被调到的处理器——**穿透即留痕**，不是靠断言没抛来推断。"""

    def __init__(self) -> None:
        self.reached: list[str] = []

    def __getattr__(self, name: str):
        async def _call(*_args, **_kwargs):
            self.reached.append(name)
            return "穿透了"

        return _call


@pytest.mark.parametrize("method", UNEXPOSED_PUSH_CONFIG_METHODS)
@pytest.mark.anyio
async def test_handler_layer_blocks_each_method(method: str) -> None:
    """处理器层对每个回调配置管理方法都抛回调不支持，**且不触达内层**。

    两件事都要断：只断抛出的话，「先转发再抛」也能过——那样副作用已经发生了
    （配置已经写进存储，再抛也收不回来）。

    **这条判据能失败**：任一方法改为转发即转红（内层被触达）。
    """
    inner = _Reachable()
    wrapped = UnexposedPushConfigHandler(inner)
    with pytest.raises(PushNotificationNotSupportedError):
        await getattr(wrapped, method)(None, None)
    assert inner.reached == [], f"{method} 触达了内层：{inner.reached}"


@pytest.mark.anyio
async def test_handler_layer_forwards_everything_else() -> None:
    """未列入不暴露的方法照常转发。

    **反面判据**：只测「该拦的拦住了」证明不了这层正确——一个全拦的实现同样通过，
    而它会把整个协议入口打死。
    """
    inner = _Reachable()
    wrapped = UnexposedPushConfigHandler(inner)
    assert await wrapped.on_send_message(None, None) == "穿透了"
    assert inner.reached == ["on_send_message"]


def test_no_push_config_method_escapes_the_unexposed_set() -> None:
    """协议库分派的回调配置方法**没有一个漏在覆写集合之外**。

    判「有没有漏网的」，不判「有没有命中的」：后者只要还剩一个名字对，
    改错另一个也照样绿——实测过，把复数名写成权威文档里的单数形式，
    「至少命中一个」的判据不转红，而线上那个方法已经拦空了。

    权威文档与协议库对其中一个方法的写法不一致（文档单数、协议库复数）。
    **拦截按协议库的真实键名**，按文档的写法去拦是空操作，而空操作没有任何信号。

    协议库将来新增同族方法时，这条会**主动转红**——那正是要的：新方法默认属于
    「当前版本不暴露」，要暴露须是一次显式决定。

    **这条判据能失败**：不暴露集合里任一线上方法名写错或漏写即转红。
    """
    from a2a.server.routes.jsonrpc_dispatcher import JsonRpcDispatcher

    registered = {
        name for name in JsonRpcDispatcher.METHOD_TO_MODEL
        if "PushNotificationConfig" in name
    }
    assert registered, "协议库分派表里一个回调配置方法都没有——键面已变，请核对库版本"
    escaped = registered - set(UNEXPOSED_PUSH_CONFIG_WIRE_METHODS)
    assert not escaped, (
        f"协议库分派了这些回调配置方法，而它们不在覆写集合里：{sorted(escaped)}——线上可调用。"
        f"覆写集合现为 {list(UNEXPOSED_PUSH_CONFIG_WIRE_METHODS)}"
    )


def test_assembly_refuses_when_the_library_adds_a_method() -> None:
    """协议库新增同族方法时，**装配期就报错**，不让它静默地在线上可用。

    这是本层唯一能自证失效的机制：漏掉一个方法不会有任何信号——那个方法照常可用，
    对外看起来一切正常。装配期核对把它变成一次显式失败。

    **这条判据能失败**：去掉核对即转红。
    """
    from a2a.server.routes.jsonrpc_dispatcher import JsonRpcDispatcher

    original = JsonRpcDispatcher.METHOD_TO_MODEL
    JsonRpcDispatcher.METHOD_TO_MODEL = dict(original)
    JsonRpcDispatcher.METHOD_TO_MODEL["PatchTaskPushNotificationConfig"] = object
    try:
        with pytest.raises(RuntimeError, match="未覆写|线上可调用"):
            UnexposedPushConfigHandler(_Reachable())
    finally:
        JsonRpcDispatcher.METHOD_TO_MODEL = original
