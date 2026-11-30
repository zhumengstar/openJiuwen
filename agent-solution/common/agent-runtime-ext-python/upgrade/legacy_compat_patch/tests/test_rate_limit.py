# coding: utf-8
"""RateLimitMiddleware 的行为测试。

高风险面是那段 Lua 脚本（`upgrade/legacy_compat_patch/rate_limit.py` 里的
`_RATE_LIMIT_ATOMIC_LUA`，逐字节复制自
`.legacy-oracle/applications/a2a_service/api/dispatch.py:96-161`）——它做的
是「读窗口内计数 + 判定 + 登记」一整套原子操作，任何一步搬错都不会在
Python 侧的类型检查/单元测试里报出来，只会在真实并发场景下表现为限流
名额算错。因此本文件**必须**用 `fakeredis` 的真实 `EVAL`（依赖 `lupa` 提供
Lua 运行时）跑这段脚本本体，而不是另写一份「看起来等价」的 Python 版限流
逻辑再测——那样测的是我方对脚本的理解，不是脚本本身。

`lupa` 缺失时**直接让整个文件收集失败**（不用 `importorskip` 静默跳过）：
静默跳过会让「全绿」这句话看起来包含了 Lua 脚本的验证，而实际上一条都没跑。
"""

from __future__ import annotations

import json

try:
    import lupa  # noqa: F401  (仅探测可用性，fakeredis 内部会自己用它)
except ImportError as exc:  # pragma: no cover - 取决于环境
    raise RuntimeError(
        "缺少 lupa（fakeredis 执行真实 Lua EVAL 依赖它）。"
        "请在本仓 venv 里 `pip install lupa` 后重跑——"
        "本文件的核心目的就是跑通那段限流 Lua 脚本本体，"
        "不允许因缺依赖而静默跳过这部分测试。"
    ) from exc


from upgrade.legacy_compat_patch.rate_limit import (
    RateLimitMiddleware,
)


def _path(agent_id: str, conversation_id: str, project_id: str = "proj1") -> str:
    return f"/v1/{project_id}/agents/{agent_id}/conversations/{conversation_id}"


async def _echo_downstream_app(scope, receive, send) -> None:  # noqa: ANN001
    """把它收到的完整 body 原样回显——用来证明放行请求时下游能读到完整 body。"""
    assert scope["type"] == "http"
    body = b""
    while True:
        message = await receive()
        if message.get("type") == "http.request":
            body += message.get("body", b"") or b""
            if not message.get("more_body", False):
                break
        else:
            break
    payload = json.dumps(
        {"downstream_saw": body.decode("utf-8", errors="replace"), "len": len(body)}
    ).encode("utf-8")
    await send(
        {
            "type": "http.response.start",
            "status": 200,
            "headers": [(b"content-type", b"application/json")],
        }
    )
    await send({"type": "http.response.body", "body": payload})


# ── 7. 分片 body（多条 http.request 消息）在直连 ASGI 层也能完整回放 ──
async def test_chunked_body_replay_direct_asgi():
    """httpx 的 ASGITransport 会把 body 打包成单个 http.request 消息发送，
    永远不会走到 `_BufferedReceive` 里「按 more_body 循环收多条消息」那条
    分支。这里绕开 httpx，直接手搭一个分两条消息（more_body=True 再 False）
    发送的 ASGI receive，逼真复现真实反向代理/HTTP 服务器分片投递 body 的
    情形，验证缓冲重放逻辑在这条分支上也是完整、不丢字节的。
    """
    agent_id, conversation_id = "agentG", "conv-chunked"
    path = _path(agent_id, conversation_id)
    body_obj = {
        "input": {"query": "chunked-body-check"},
        "conversation_id": conversation_id,
        "agent_id": agent_id,
        "stream": False,
    }
    body_bytes = json.dumps(body_obj).encode("utf-8")
    assert len(body_bytes) > 4  # 保证真的能切成两段非空 chunk
    split = len(body_bytes) // 2
    chunk_a, chunk_b = body_bytes[:split], body_bytes[split:]

    messages = [
        {"type": "http.request", "body": chunk_a, "more_body": True},
        {"type": "http.request", "body": chunk_b, "more_body": False},
    ]
    message_iter = iter(messages)

    async def scripted_receive():
        return next(message_iter)

    scope = {
        "type": "http",
        "method": "POST",
        "path": path,
        "headers": [(b"content-type", b"application/json")],
    }
    sent_messages: list = []

    async def capture_send(message):
        sent_messages.append(message)

    app = RateLimitMiddleware(_echo_downstream_app, redis_client=None)
    await app(scope, scripted_receive, capture_send)

    response_body_message = next(
        m for m in sent_messages if m["type"] == "http.response.body"
    )
    payload = json.loads(response_body_message["body"])
    assert payload["len"] == len(body_bytes)
    assert payload["downstream_saw"] == body_bytes.decode("utf-8")
