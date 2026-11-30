# coding: utf-8

"""FEAT-036 请求体整体大小预检：`/a2a` 入口按 `Content-Length` 回 HTTP 413。

对应权威 Func-036（A2A Part 文件与数据传输功能详设）§2.2 步骤 1（读取请求体前按
`Content-Length` 预检，缺失或大于 `max-message-bytes` 直接回 413，先于 JSON 解析）、
同节异常响应表（413 无 JSON-RPC 信封）、§4.2（预检由 `/a2a` 入口执行，不做全局过滤）、
§6.1/§6.2（`openjiuwen.service.a2a.max-message-bytes` 默认 104857600，`-1` 为应急开关）。

期望值全部取自上述条文：104857600、413、空响应体、`-1` 关闭预检。判定式照上游 Java 核心
`A2aJsonRpcController.handleJsonRpc`：上限不小于 0 时，长度未知或大于上限即 413。

## 伪造 `Content-Length` 头为什么测得准

httpx 不覆盖显式给出的 `content-length` 头，ASGI 传输把它原样放进 `scope`，报文本身仍是
几百字节。预检不在时，下游照常读完这几百字节并应答 200——所以 413 只能来自按头判定的那一步，
不会是真读了 100MB。缺头的请求用异步生成器作请求体，httpx 此时走 `transfer-encoding: chunked`。
"""

from __future__ import annotations

import pytest

pytest.importorskip("a2a", reason="裸环境无 a2a-sdk")
pytest.importorskip("httpx", reason="裸环境无 httpx")


#: 权威 §6.2 配置表 `openjiuwen.service.a2a.max-message-bytes` 的默认值（100MB）。
_AUTHORITY_DEFAULT = 104857600


# ── 一 · 默认值 ─────────────────────────────────────────────────────


def test_the_default_limit_is_the_authority_value():
    """领域常量与配置段默认值都是权威的 104857600，两处不得分叉。"""
    from agent_runtime.bootstrap.config.runtime_config import A2AConfig
    from agent_runtime.domain.part_limits import MAX_REQUEST_BODY_BYTES

    assert MAX_REQUEST_BODY_BYTES == _AUTHORITY_DEFAULT
    assert A2AConfig().max_message_bytes == _AUTHORITY_DEFAULT
