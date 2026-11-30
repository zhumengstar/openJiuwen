# coding: utf-8

"""`HeartbeatMiddleware` 的行为判据。

真实集成面用 `agent_runtime.bootstrap.rest_app.create_rest_app` 装出真实应用，
`HeartbeatMiddleware` 包在它外面——这样心跳帧的 seq stamping、外层信封字段
都走 `agent_runtime` 的真实产出（`router.py` 的 `_stamp_heartbeat_seq`、
`projection.py` 的 `to_agent_envelope`），本文件不重新发明一份帧形状，只验证
中间件自己新增的行为（周期 tick、超时终帧、断连即停、锁串行化）。

底层 ASGI 直连测试（无心跳帧透传、客户端断连）不经 `create_rest_app`——
分别是「中间件必须原样透传」与「必须绕开 ASGI 传输层去模拟 `http.disconnect`」，
用一个手写的最小 ASGI 应用更直接、更少偶然依赖。
"""
from __future__ import annotations

import asyncio
import json
from typing import Any

import pytest

pytest.importorskip("fastapi")

from upgrade.legacy_compat_patch.heartbeat import (
    HeartbeatMiddleware,
    Message,
    _SseFrameParser,
)

pytestmark = pytest.mark.anyio


@pytest.fixture
def anyio_backend() -> str:
    return "asyncio"


# ── 用例 0：帧解析对 ASGI 切法不敏感（一次 send ≠ 一整帧） ───────────────


def test_frame_parser_tolerates_a_frame_split_across_two_chunks() -> None:
    """状态机第 1 条的字面要求：`data: <json>\\n\\n` 可能跨好几次 ASGI send
    才拼完整，解析器必须把半截 JSON 攒住、等到分隔符出现才吐出来。

    `feed()` 返回 `(原始字节, 解析出的信封)` 元组——转发路径（Finding 1 的
    修复）既要「解析出来改 seq」又要「非心跳帧原始字节一个不能改」，两者
    都得从同一次解析里拿到，见 `_SseFrameParser` 的类文档。
    """
    envelope = {"custom_rsp_data": {"event": "heartbeat", "data": {"heartbeat_type": "initial"}}}
    frame = _encode(envelope)
    split_at = len(frame) // 2
    assert 0 < split_at < len(frame), "测试前提：这一帧长度够切成两半"

    parser = _SseFrameParser()
    assert parser.feed(frame[:split_at]) == [], "半截帧不该被当成完整帧吐出来"
    got = parser.feed(frame[split_at:])
    assert [env for _, env in got] == [envelope], f"补上后半截之后应该正好拼出这一帧：{got}"
    assert b"".join(raw for raw, _ in got) == frame, "原始字节必须完整重现，不能因为拆帧丢字节"


def test_frame_parser_splits_two_frames_delivered_in_one_chunk() -> None:
    """反过来：一次 send 里可能一口气带了不止一帧，两帧都要各自识别出来。"""
    first = {"custom_rsp_data": {"event": "heartbeat", "data": {"heartbeat_type": "initial"}}}
    second = {"custom_rsp_data": {"event": "heartbeat", "data": {"heartbeat_type": "end"}}}
    combined = _encode(first) + _encode(second)

    parser = _SseFrameParser()
    got = parser.feed(combined)
    assert [env for _, env in got] == [first, second]
    assert b"".join(raw for raw, _ in got) == combined, "两帧各自的原始字节拼回去应该等于原始输入"


# ── 用例 4：客户端断连 —— 立即停表，不再尝试 send() ──────────────────────


def _sse_start_message() -> dict:
    return {
        "type": "http.response.start",
        "status": 200,
        "headers": [(b"content-type", b"text/event-stream; charset=utf-8")],
    }


def _encode(envelope: dict) -> bytes:
    return f"data: {json.dumps(envelope, ensure_ascii=False)}\n\n".encode("utf-8")


async def test_client_disconnect_cancels_timer_and_sends_nothing_more() -> None:
    """`receive()` 一旦吐出 `http.disconnect`，中间件必须立即停表，此后哪怕
    应用还在跑，也不能再尝试任何 send()（会作用在一条已经关闭的连接上）。

    直连中间件（不经 httpx/ASGI 传输层）：`httpx.ASGITransport` 只在响应
    结束**之后**才会喂 `http.disconnect`，测不出「流中途断连」这个场景；
    这里自己手写 `receive`，在 initial 帧发出后立刻吐出断连信号。
    """
    from upgrade.legacy_compat_patch.heartbeat import _match_channel_path

    assert _match_channel_path("/v1/proj/agents/a/conversations/conv-disc") == (
        "proj",
        "a",
        "conv-disc",
    )

    initial_envelope = {
        "success": True,
        "agent_id": "a",
        "conversation_id": "conv-disc",
        "output": "",
        "error": "",
        "execution_time": 0.0,
        "custom_rsp_data": {
            "data": {
                "contract_version": "HB-CONTRACT-1.0",
                "request_id": "conv-disc",
                "heartbeat_type": "initial",
                "status": "processing",
                "timestamp": "2026-01-01T00:00:00Z",
                "source": "edp_agent",
            },
            "event": "heartbeat",
            "content": "",
            "createdTime": 0,
            "latency": "",
            "plugin": "",
        },
    }

    disconnect_seen = asyncio.Event()

    async def fake_app(scope: Any, receive: Any, send: Any) -> None:  # noqa: ARG001
        await send(_sse_start_message())
        await send(
            {"type": "http.response.body", "body": _encode(initial_envelope), "more_body": True}
        )
        message = await receive()
        assert message["type"] == "http.disconnect"
        disconnect_seen.set()
        # 断连之后应用自己再"跑"一阵——若中间件没能立刻停表，这段窗口足够
        # 让一个本不该发生的 tick（interval=0.05s）冒出来。
        await asyncio.sleep(0.2)

    async def fake_receive() -> Message:
        return {"type": "http.disconnect"}

    sent: list[Message] = []

    #: 这两个假件的签名要照 ASGI 规范标 `Message`（= `MutableMapping[str, Any]`），
    #: 不标 `dict`——`send` 落在中间件 `__call__` 的参数位上，参数是逆变的，
    #: 只收 `dict` 的函数放不进「收 MutableMapping」的位置。
    async def capturing_send(message: Message) -> None:
        sent.append(message)

    middleware = HeartbeatMiddleware(fake_app, interval_seconds=0.05, timeout_seconds=5.0)
    scope = {
        "type": "http",
        "method": "POST",
        "path": "/v1/proj/agents/a/conversations/conv-disc",
        "headers": [],
        "query_string": b"",
    }

    # 主断言：这一整趟走完不得抛异常——断连之后继续 send() 会炸在一条死连接上。
    await middleware(scope, fake_receive, capturing_send)

    assert disconnect_seen.is_set(), "应用没能看到断连信号——测试本身搭得不对"
    # 恰好两条：response.start + 一帧 initial 心跳。断连之后的 0.2s 窗口里
    # （相对 0.05s 的 tick 间隔而言足够长）不应该再多出任何一条。
    assert len(sent) == 2, f"断连之后中间件还是发了东西：{sent[2:]}"
