# coding: utf-8
"""legacy_compat_patch —— agent_runtime 之外的存量行为补丁包。

`agent_runtime/` 是 TO-BE runtime SDK，按 H-SERVE-6 等 MUST 级宿主义务，
不得自己产生限流拒绝帧或心跳保活帧（`agent_runtime/tests/test_runtime_injects_no_keepalive.py`
即断言运行时向 SSE 流零注入）。存量 `a2a_service` 却确有这两项对外可观察行为
（入口限流、流式保活），因此按 wire 级兼容目标（对外字节形态与存量一致，
存量自身的 bug 除外）实现为**纯外部 ASGI 中间件**，包裹宿主用
`agent_runtime.bootstrap.rest_app.create_rest_app` /
`agent_runtime.bootstrap.a2a_app.create_a2a_app` 建好的 ASGI app，
不修改、不依赖 `agent_runtime/` 内部实现。
"""

from __future__ import annotations
