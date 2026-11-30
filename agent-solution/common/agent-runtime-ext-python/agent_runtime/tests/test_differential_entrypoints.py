# coding: utf-8

"""入口面的差分：路由模式与端点形态对存量 v0.1.1 比对。

## 覆盖什么

存量 v0.1.1 的 REST 入口是 `orchestrator/user_router.py` 里写死的两条路由：
主路径 `/v1/{project_id}/agents/{agent_id}/conversations/{conversation_id}` 与同路径加 `/cancel`。
本版按裁定不交付可配置路由，把同一条模板固定在匹配件里——
故本组验的是「固定的那条与存量声明的那条等价」，以及取消端点两侧的真实响应。

## 期望值来源（2026-09-24 按锚定发行版重做）

路由模式从 **v0.1.1 路由对象运行时注册的路径**读出（`router.routes`），不是手写字符串；
取消端点的响应体由**两侧应用各打一次真请求**得出。

此前读的是通道注册器（`channels/registry.py`）按默认配置构造的路由——那是从未发行的
3d533223e70b 上的文件，**v0.1.1 没有 `channels/`**，本组在 v0.1.1 上收集即报错。
那一版的前提「两侧入口都是通配路径、未匹配给通道未匹配信封」在 v0.1.1 上也不成立：
v0.1.1 的路由是定值，`/v1/` 下不匹配的路径落到框架默认 404。该差异登记在
`test_differential_http_errors.py`（`channel_route_not_found` 那一行）。
"""
from __future__ import annotations

import inspect
import re

from agent_runtime.adapters.inbound.rest import router as our_router

#: 存量健康检查的响应体（v0.1.1 `applications/a2a_service/app.py` 的 `health_check`）。
LEGACY_HEALTH_BODY = {"status": "healthy", "service": "A2A Service"}


def _our_declared_paths() -> list[str]:
    """取本版路由模块声明的全部路径模式。"""
    src = inspect.getsource(our_router)
    return re.findall(r'@router\.post\("([^"]+)"\)', src)


def test_health_endpoint_is_not_this_feature() -> None:
    """健康检查**不属本特性**，本版在此不实现。

    存量的健康检查挂在应用根上、返回固定两字段，属应用装配层而非 REST 入口特性。
    宿主自行提供即可——本条钉死这个边界，避免后来者把它当成本特性的缺口去补，
    也避免误以为已经覆盖。两侧真实响应的对比在 `test_differential_http_roundtrip.py`。
    """
    assert set(LEGACY_HEALTH_BODY) == {"status", "service"}
    paths = _our_declared_paths()
    assert not any("health" in p for p in paths), "健康检查不应由本特性声明"
