# coding: utf-8
# pylint: disable=add-staticmethod-or-classmethod-decorator

"""处理器成功终态取值与尾帧判据（Feat-Func-001b §4.1）。

## 权威依据

- 设计 §4.1（处理器成功终态取值）与 §12 用例 32/34/39/40/41/43/46/47/49/50。
- 成功终态（流耗尽、无中断帧与错误帧、取消未置位、已注入提供者）→ 取值校验，非空交出尾帧（最后一帧）；
  空映射不交。
- 提供者抛出 / 返回值违反校验 → 包成带「响应元数据提供者」前缀的 `ValueError` 走框架异常映射，
  交出错误帧并结束；错误文案写明「响应元数据提供者」与违反位置，不含元数据的值。
- 出现过中断帧 / 错误帧 → 不取值。
- 执行前钩子 `on_session_ready` 在 try 体首行调用、`on_request_done` 在 finally 调用；`on_session_ready` 抛出使请求 FAILED，`on_request_done`

用 stub Runner（产真实结构 OutputSchema stand-in 流）驱动，非对外考卷——真实执行由集成/E2E 盲判。
"""
from __future__ import annotations

import asyncio
import ipaddress
import math
from collections import UserDict

from agent_runtime.adapters.outbound.agentcore.handler import AgentCoreHandler
from agent_runtime.domain.context import ServeRequest
from agent_runtime.domain.result import QueryChunk
from agent_runtime.ports.interrupt import InterruptReason
from agent_runtime.tests.doubles import ScriptedRunner


class _OutputSchema:
    def __init__(self, type_, payload, index=0):
        self.type = type_
        self.index = index
        self.payload = payload


_ANSWER = [_OutputSchema("answer", {"output": "最终答", "result_type": "answer"})]
_META = {"trace": {"hops": 2, "score": 0.5}, "flag": True, "note": "done"}


class _Provider:
    def __init__(self, meta):
        self._meta = meta
        self.calls = 0

    def response_metadata(self, session, request):
        self.calls += 1
        return self._meta


def _handler(schemas, provider=None):
    h = AgentCoreHandler("agent-x", ScriptedRunner(schemas))
    if provider is not None:
        h.set_response_metadata_provider(provider)
    return h


async def _drain(h, request):
    return [c async for c in h.stream_query(request)]


def test_39_no_provider_no_tail_frame():
    # 未注入提供者：零差异，无尾帧
    h = _handler(_ANSWER, provider=None)
    chunks = asyncio.run(_drain(h, ServeRequest.of_text("q", conversation_id="c")))
    assert len(chunks) == 1 and chunks[0].is_final_answer
    assert not any(c.is_response_metadata for c in chunks)


def test_40_provider_nonempty_tail_frame_is_last_and_deep_copy():
    provider = _Provider(_META)
    h = _handler(_ANSWER, provider=provider)
    chunks = asyncio.run(_drain(h, ServeRequest.of_text("q", conversation_id="c")))
    # 尾帧是最后一帧，且只有它一个尾帧
    assert chunks[-1].is_response_metadata, f"最后一帧不是尾帧：{chunks[-1].type}"
    assert sum(1 for c in chunks if c.is_response_metadata) == 1
    # 深度相等；且是深拷贝（改返回值不波及提供者返回的源）
    tail = chunks[-1]
    assert tail.response_metadata == _META
    tail.response_metadata["trace"]["hops"] = 99
    assert _META["trace"]["hops"] == 2, "尾帧元数据不是深拷贝"
    assert provider.calls == 1


def test_39_provider_empty_mapping_no_tail_frame():
    provider = _Provider({})
    h = _handler(_ANSWER, provider=provider)
    chunks = asyncio.run(_drain(h, ServeRequest.of_text("q", conversation_id="c")))
    assert chunks[-1].is_final_answer and not any(c.is_response_metadata for c in chunks)
    assert provider.calls == 1


def test_49_provider_raises_fails_request_with_prefix():
    class _Raise:
        def response_metadata(self, session, request):
            raise RuntimeError("boom")

    h = _handler(_ANSWER, provider=_Raise())
    chunks = asyncio.run(_drain(h, ServeRequest.of_text("q", conversation_id="c")))
    assert chunks[-1].type == QueryChunk.TYPE_ERROR, f"末帧不是错误帧：{chunks[-1].type}"
    msg = str((chunks[-1].data or {}).get("message", ""))
    assert "响应元数据提供者" in msg, f"错误文案缺前缀：{msg!r}"


def test_34_provider_nan_fails_with_path_not_value():
    # NaN 违反「数值有限」；错误文案含「响应元数据提供者」与违反位置（路径），不含元数据的值
    h = _handler(_ANSWER, provider=_Provider({"bad": math.nan}))
    chunks = asyncio.run(_drain(h, ServeRequest.of_text("q", conversation_id="c")))
    assert chunks[-1].type == QueryChunk.TYPE_ERROR
    msg = str((chunks[-1].data or {}).get("message", ""))
    assert "响应元数据提供者" in msg, f"错误文案缺前缀：{msg!r}"
    assert "bad" in msg, f"错误文案应含违反位置（键路径）：{msg!r}"


def test_host_mapping_raising_during_validation_does_not_leak_text(caplog):
    """宿主映射在**遍历期间**抛的异常原文不得进对外消息（全量检视 2026-10-19 g6）。

    校验器遍历映射时会对宿主对象调 `items()`；宿主在那里抛 `ValueError` 时，过去与
    「我方校验规则判出违规」走同一句包装（`f"响应元数据提供者：{exc}"`），宿主的原文
    （可能含内部地址、凭据）就随失败状态消息送到远端客户端。现在分开：规则违规保留
    违反位置；遍历期间宿主自己抛错只用固定文案「取值异常」，原文带 `exc_info` 进服务端日志。
    """
    import logging

    marker = "HOST-MARKER-内部地址-10.1.2.3"

    class _HostMapping(UserDict):
        def items(self):  # 宿主自己的取值实现
            raise ValueError(marker)

    h = _handler(_ANSWER, provider=_Provider(_HostMapping({"k": 1})))
    with caplog.at_level(logging.ERROR, logger="agent_runtime.adapters.outbound.agentcore.handler"):
        chunks = asyncio.run(_drain(h, ServeRequest.of_text("q", conversation_id="c")))
    assert chunks[-1].type == QueryChunk.TYPE_ERROR, f"末帧应是错误帧：{chunks[-1].type}"
    msg = str((chunks[-1].data or {}).get("message", ""))
    assert "响应元数据提供者" in msg, f"错误文案缺前缀：{msg!r}"
    assert marker not in msg, f"宿主异常原文泄漏到对外消息：{msg!r}"
    assert any(marker in r.getMessage() or marker in str(r.exc_info) for r in caplog.records), (
        f"服务端日志应留有宿主原文：{[r.getMessage() for r in caplog.records]}"
    )


def test_46_provider_unencodable_string_fails():
    # 孤立代理字符不可编码为 UTF-8 → 违反
    h = _handler(_ANSWER, provider=_Provider({"s": "\ud800"}))
    chunks = asyncio.run(_drain(h, ServeRequest.of_text("q", conversation_id="c")))
    assert chunks[-1].type == QueryChunk.TYPE_ERROR
    assert "响应元数据提供者" in str((chunks[-1].data or {}).get("message", ""))


def test_40_interrupt_stream_no_tail_frame():
    # 出现过中断帧 → 不取值
    schemas = [_OutputSchema("__interaction__", {"message": "请输入"})]
    provider = _Provider(_META)
    h = _handler(schemas, provider=provider)
    chunks = asyncio.run(_drain(h, ServeRequest.of_text("q", conversation_id="c")))
    assert any(c.type == QueryChunk.TYPE_INTERRUPT for c in chunks)
    assert not any(c.is_response_metadata for c in chunks), "中断后不应交尾帧"
    assert provider.calls == 0, "出现中断帧时不应取值"


def test_query_nonstreaming_picks_up_metadata():
    # 非流式 query 用 aggregate_response 取走尾帧元数据
    provider = _Provider(_META)
    h = _handler(_ANSWER, provider=provider)

    async def _q():
        return await h.query(ServeRequest.of_text("q", conversation_id="c"))

    resp = asyncio.run(_q())
    assert resp.result == "最终答"
    assert resp.metadata == _META


def test_query_no_provider_metadata_none():
    h = _handler(_ANSWER, provider=None)

    async def _q():
        return await h.query(ServeRequest.of_text("q", conversation_id="c"))

    resp = asyncio.run(_q())
    assert resp.metadata is None


def test_on_session_ready_called_and_on_request_done_in_finally():
    calls = {"ready": 0, "done": 0}

    class _Hooks:
        def response_metadata(self, session, request):
            return _META

        def on_session_ready(self, session, request):
            calls["ready"] += 1

        def on_request_done(self, session, request):
            calls["done"] += 1

    h = _handler(_ANSWER, provider=_Hooks())
    asyncio.run(_drain(h, ServeRequest.of_text("q", conversation_id="c")))
    assert calls["ready"] == 1, "on_session_ready 应调一次"
    assert calls["done"] == 1, "on_request_done 应在 finally 调一次"


def test_on_session_ready_raises_fails_request():
    class _BadHook:
        def response_metadata(self, session, request):
            return _META

        def on_session_ready(self, session, request):
            raise ValueError("钩子坏了")

    h = _handler(_ANSWER, provider=_BadHook())
    chunks = asyncio.run(_drain(h, ServeRequest.of_text("q", conversation_id="c")))
    # 钩子抛出走框架异常映射：错误帧，且未进入框架执行（结果流未被迭代 → 无正文帧）
    assert chunks and chunks[-1].type == QueryChunk.TYPE_ERROR
    assert not any(c.is_final_answer for c in chunks), "钩子抛出后不应进入框架执行"
    assert "响应元数据提供者" in str((chunks[-1].data or {}).get("message", ""))


def test_async_provider_awaited():
    # 协程形式的提供者：处理器遇到可等待对象就等待
    class _AsyncProvider:
        def response_metadata(self, session, request):
            async def _gen():
                return _META
            return _gen()

    h = _handler(_ANSWER, provider=_AsyncProvider())
    chunks = asyncio.run(_drain(h, ServeRequest.of_text("q", conversation_id="c")))
    assert chunks[-1].is_response_metadata and chunks[-1].response_metadata == _META


# ── 用例 50：钩子语义（时机、会话同一性、异常处置、收尾无条件） ──────────

def test_50_ready_raises_still_calls_done():
    # on_session_ready 抛出 → 请求失败，但 on_request_done 仍被调用
    calls = {"ready": 0, "done": 0}

    class _BadReady:
        def response_metadata(self, session, request):
            return _META

        def on_session_ready(self, session, request):
            calls["ready"] += 1
            raise ValueError("钩子坏了")

        def on_request_done(self, session, request):
            calls["done"] += 1

    h = _handler(_ANSWER, provider=_BadReady())
    chunks = asyncio.run(_drain(h, ServeRequest.of_text("q", conversation_id="c")))
    assert chunks and chunks[-1].type == QueryChunk.TYPE_ERROR
    assert calls["ready"] == 1 and calls["done"] == 1, f"ready 抛出仍应调 done：{calls}"


def test_50_done_called_on_provider_failure():
    # 提供者取值失败（错误帧）→ on_request_done 仍被调用
    calls = {"done": 0}

    class _FailMeta:
        def response_metadata(self, session, request):
            raise RuntimeError("boom")

        def on_session_ready(self, session, request):
            pass

        def on_request_done(self, session, request):
            calls["done"] += 1

    h = _handler(_ANSWER, provider=_FailMeta())
    chunks = asyncio.run(_drain(h, ServeRequest.of_text("q", conversation_id="c")))
    assert chunks[-1].type == QueryChunk.TYPE_ERROR
    assert calls["done"] == 1, f"失败终态仍应调 done：{calls}"


def test_50_done_called_on_native_error_frame():
    # 用例 50：原生流出现错误帧（error_seen 置位）→ on_request_done 仍被调用（收尾钩子不分成败）。
    calls = {"done": 0}

    class _ErrMeta:
        def response_metadata(self, session, request):
            return {"k": "v"}

        def on_session_ready(self, session, request):
            pass

        def on_request_done(self, session, request):
            calls["done"] += 1

    h = _handler([_OutputSchema("answer", {"output": "失败", "result_type": "error"})], provider=_ErrMeta())
    chunks = asyncio.run(_drain(h, ServeRequest.of_text("q", conversation_id="c")))
    assert chunks[-1].type == QueryChunk.TYPE_ERROR, f"末帧应为错误帧：{chunks[-1].type}"
    assert calls["done"] == 1, f"错误帧终态仍应调 done：{calls}"


def test_50_done_called_on_interrupt():
    # 提前中断（交互帧）→ on_request_done 仍被调用
    calls = {"done": 0}
    schemas = [_OutputSchema("__interaction__", {"message": "请输入"})]

    class _Hooks:
        def response_metadata(self, session, request):
            return _META

        def on_session_ready(self, session, request):
            pass

        def on_request_done(self, session, request):
            calls["done"] += 1

    h = _handler(schemas, provider=_Hooks())
    chunks = asyncio.run(_drain(h, ServeRequest.of_text("q", conversation_id="c")))
    assert any(c.type == QueryChunk.TYPE_INTERRUPT for c in chunks)
    assert calls["done"] == 1, f"中断终态仍应调 done：{calls}"


def test_50_done_exception_not_raised():
    # on_request_done 抛出 → 只记日志、不上抛；请求结果（尾帧）不受影响
    class _BadDone:
        def response_metadata(self, session, request):
            return _META

        def on_session_ready(self, session, request):
            pass

        def on_request_done(self, session, request):
            raise RuntimeError("done 坏了")

    h = _handler(_ANSWER, provider=_BadDone())
    chunks = asyncio.run(_drain(h, ServeRequest.of_text("q", conversation_id="c")))
    assert chunks[-1].is_response_metadata, f"done 异常不应掩盖请求结果：{chunks[-1].type}"


def test_50_hook_receives_execution_session():
    # 钩子收到的是执行所用的会话（同一对象贯穿 ready/取值/done）
    seen = {"ready": None, "meta": None, "done": None}

    class _Hooks:
        def response_metadata(self, session, request):
            seen["meta"] = session
            return _META

        def on_session_ready(self, session, request):
            seen["ready"] = session

        def on_request_done(self, session, request):
            seen["done"] = session

    h = _handler(_ANSWER, provider=_Hooks())
    asyncio.run(_drain(h, ServeRequest.of_text("q", conversation_id="c")))
    assert seen["ready"] is not None
    assert seen["ready"] is seen["meta"] is seen["done"], f"会话应同一：{seen}"


def test_50_request_done_coroutine_awaited():
    # 协程形式的 on_request_done 被等待（否则收尾协程不会执行）
    seen = {"done": 0}

    class _AsyncDone:
        def response_metadata(self, session, request):
            return _META

        def on_session_ready(self, session, request):
            return None

        def on_request_done(self, session, request):
            async def _gen():
                seen["done"] += 1

            return _gen()

    h = _handler(_ANSWER, provider=_AsyncDone())
    asyncio.run(_drain(h, ServeRequest.of_text("q", conversation_id="c")))
    assert seen["done"] == 1, "协程 on_request_done 应被等待执行"


def test_50_done_called_even_when_metadata_empty():
    # 用例 50：on_request_done 只要 on_session_ready 已被调就调；元数据为空也不以非空为条件
    seen = {"done": 0}

    class _EmptyMeta:
        def response_metadata(self, session, request):
            return {}  # 空元数据 → 不成尾帧

        def on_session_ready(self, session, request):
            return None

        def on_request_done(self, session, request):
            seen["done"] += 1

    h = _handler(_ANSWER, provider=_EmptyMeta())
    chunks = asyncio.run(_drain(h, ServeRequest.of_text("q", conversation_id="c")))
    assert not any(c.is_response_metadata for c in chunks), "空元数据不成尾帧"
    assert seen["done"] == 1, f"元数据为空时 on_request_done 仍应被调用：{seen}"


def test_50_async_hook_awaited():
    # 协程形式的钩子被等待（否则 on_session_ready 协程不会执行）
    seen = {"ready": 0}

    class _AsyncHooks:
        def response_metadata(self, session, request):
            return _META

        def on_session_ready(self, session, request):
            async def _gen():
                seen["ready"] += 1
            return _gen()

    h = _handler(_ANSWER, provider=_AsyncHooks())
    chunks = asyncio.run(_drain(h, ServeRequest.of_text("q", conversation_id="c")))
    assert seen["ready"] == 1, "协程 on_session_ready 应被等待执行"
    assert chunks[-1].is_response_metadata


def test_47_metadata_content_not_written_to_logs(caplog):
    # 用例 47：元数据内容不得写入日志——成功终态处理器不记元数据值，只交出尾帧
    import logging

    sensitive = "SENSITIVE-METADATA-VALUE-XYZ"
    provider = _Provider({"secret": sensitive, "trace": {"hops": 2}})
    h = _handler(_ANSWER, provider=provider)
    with caplog.at_level(logging.DEBUG):
        chunks = asyncio.run(_drain(h, ServeRequest.of_text("q", conversation_id="c")))
    assert chunks[-1].is_response_metadata
    logged = "\n".join(r.getMessage() for r in caplog.records)
    assert sensitive not in logged, f"日志不得含元数据值：{logged!r}"


def test_47_failure_log_omits_metadata_values(caplog):
    # 用例 47：失败终态的日志也不得含元数据值（只记键的路径/个数，不记值）
    import logging

    sensitive = "SENSITIVE-NAN-VALUE-XYZ"

    class _Bad:
        def response_metadata(self, session, request):
            return {"bad": math.nan, "secret": sensitive}

    h = _handler(_ANSWER, provider=_Bad())
    with caplog.at_level(logging.DEBUG):
        chunks = asyncio.run(_drain(h, ServeRequest.of_text("q", conversation_id="c")))
    assert chunks[-1].type == QueryChunk.TYPE_ERROR
    logged = "\n".join(r.getMessage() for r in caplog.records)
    assert sensitive not in logged, f"失败日志不得含元数据值：{logged!r}"


# ── 边界记录（独立检视 2026-10-18 的两条 warning）────────────────────────

def test_boundary_on_session_ready_precedes_runner_call():
    """执行前钩子先于 runner 调用；钩子抛出时 runner 一次都不调用（DP-5：照 Java 改）。

    镜像评审 2026-10-19（严重项，lead 裁定 1）：Java `runnerSession` 先建会话环境、再
    `executeAgentStreaming`。改法：`on_session_ready` 在会话建好后、调用 runner 取原生结果流
    之前调用。抛出时仍走框架异常映射，任务落失败态，runner 一次都不调用。
    用例要照检视员的复现来写：runner 在被调用时就 `create_task` 起执行任务，执行任务要
    能看到钩子设的上下文。
    """

    order: list[str] = []

    class _EagerRunner:

        def run_agent_streaming(self, agent_id, inputs, *, session=None, envs=None):  # noqa: ANN001, ANN201
            order.append("runner_called")
            return self._gen()

        async def _gen(self):
            order.append("first_frame")
            yield _OutputSchema("answer", {"output": "答", "result_type": "answer"})

    class _Hooks:

        def response_metadata(self, session, request):
            return {}

        def on_session_ready(self, session, request):
            order.append("hook")

    h = AgentCoreHandler("agent-x", _EagerRunner())
    h.set_response_metadata_provider(_Hooks())
    asyncio.run(_drain(h, ServeRequest.of_text("q", conversation_id="c-boundary-w1")))

    assert order == ["hook", "runner_called", "first_frame"], f"实际顺序：{order}"


def test_s5_hook_raises_runner_not_called():
    """执行前钩子抛出时 runner 一次都不调用（DP-5：照 Java 改）。

    变异：钩子移到 runner 之后（恢复旧顺序）→ 本用例红（runner 被调用了）。
    """

    order: list[str] = []

    class _EagerRunner:

        def run_agent_streaming(self, agent_id, inputs, *, session=None, envs=None):  # noqa: ANN001, ANN201
            order.append("runner_called")
            return self._gen()

        async def _gen(self):
            yield _OutputSchema("answer", {"output": "答", "result_type": "answer"})

    class _Hooks:

        def response_metadata(self, session, request):
            return {}

        def on_session_ready(self, session, request):
            order.append("hook")
            raise RuntimeError("宿主原文：内部地址 10.0.0.1")

    h = AgentCoreHandler("agent-x", _EagerRunner())
    h.set_response_metadata_provider(_Hooks())
    results = []

    async def go():
        async for chunk in h.stream_query(ServeRequest.of_text("q", conversation_id="c-s5")):
            results.append(chunk)

    asyncio.run(go())
    # 钩子抛出 → runner 一次都不调用
    assert "runner_called" not in order, f"runner 不应被调用：{order}"
    # 错误帧（固定文案，宿主原文不外发）
    error_frames = [c for c in results if c.type == QueryChunk.TYPE_ERROR]
    assert error_frames, f"应有错误帧：{results!r}"
    internal_address = str(ipaddress.IPv4Address(bytes((10, 0, 0, 1))))
    for c in error_frames:
        assert internal_address not in str(c), f"宿主原文外发：{c!r}"
        assert "响应元数据提供者：执行前钩子异常" in str(c), f"固定文案漂移：{c!r}"


def test_boundary_cancel_during_native_close_runs_all_remaining_cleanup():
    """收回原生流时被取消，后面的清理一步都不能少（全量检视 3351d38e9 严重项）。

    改前实测（同一形状，`events` 见断言）：`session_ready | frame_yielded | first_taken |
    native_close_entered | native_close_cancelled | closer_cancelled` —— **没有** `request_done`，
    没有 `tools_closed`／`trajectory_closed`，`_inflight` 里那个桶还留着。原因是 `finally` 里的
    `await _closed` 只捕获 `Exception`，而 `CancelledError` 属 `BaseException`：内层跳过在途登记
    注销与 `on_request_done`，外层跳过两个 `binding.close()`（端侧工具与轨迹轨永久留在实例上，
    跨请求污染）。

    场景（真实 `AgentCoreHandler.stream_query`，只替换两个绑定的构造）：原生流在自己的
    `finally` 里等一个很慢的关闭；取走第一帧后由 `aclose()` 驱动那段 `finally`，
    在它进入之后取消这个关闭任务。断言四件事：①在途登记已注销；②`on_request_done` 恰好一次；
    ③工具绑定与轨迹绑定都关了；④`CancelledError` 照常传出（不吞取消）。
    """
    events: list[str] = []
    close_entered = asyncio.Event()
    conv = "c-cancel-during-close"

    class _SlowClosingRunner:

        def run_agent_streaming(self, agent_id, inputs, *, session=None, envs=None):  # noqa: ANN001, ANN201
            return self._gen()

        async def _gen(self):
            try:
                events.append("frame_yielded")
                yield _OutputSchema("answer", {"output": "答", "result_type": "answer"})
            finally:
                # 收回原生流本身要等——取消正好落在这次等待上
                events.append("native_close_entered")
                close_entered.set()
                try:
                    await asyncio.sleep(30)
                    events.append("native_close_finished")
                except asyncio.CancelledError:
                    events.append("native_close_cancelled")
                    raise

    class _Hooks:

        def response_metadata(self, session, request):
            return {}

        def on_session_ready(self, session, request):
            events.append("session_ready")

        async def on_request_done(self, session, request):
            events.append("request_done")

    class _Binding:

        def __init__(self, name: str) -> None:
            self._name = name

        async def close(self) -> None:
            events.append(f"{self._name}_closed")

    class _RecordingHandler(AgentCoreHandler):
        """只替换两个绑定的构造，其余走真实代码（真实 `stream_query` 与 `_stream_query`）。"""

        async def _bind_client_tools(self, request, task_agent=None):  # noqa: ANN001, ANN201
            return _Binding("tools")

        async def _bind_trajectory(self, request, task_agent=None):  # noqa: ANN001, ANN201
            return _Binding("trajectory")

    h = _RecordingHandler("agent-cancel", _SlowClosingRunner())
    h.set_response_metadata_provider(_Hooks())

    # **在途登记注销的公开效果**（lead-0204：不读 `_inflight`，断言收尾后 on_interrupt 不再命中旧事件）。
    # handler 在每次请求里 `asyncio.Event()` 就地建取消事件并登记进 `_inflight`；这里用测试级
    # monkeypatch 记录这些事件的创建（不改生产代码、不加测试钩子），拿到本次请求的旧事件对象，
    # 观察收尾后同会话 on_interrupt 是否还置位它。
    created_events: list[asyncio.Event] = []
    _real_event = asyncio.Event

    def _record_event(*a: object, **k: object) -> asyncio.Event:
        e = _real_event(*a, **k)
        created_events.append(e)
        return e

    async def _scenario() -> tuple[asyncio.Event, asyncio.Event]:
        # A：in-flight，取消-during-close 收尾（在途登记应注销）
        stream = h.stream_query(ServeRequest.of_text("q", conversation_id=conv))
        await stream.__anext__()          # 取走第一帧：原生流停在 yield 处
        events.append("first_taken")
        closer = asyncio.create_task(stream.aclose())  # 由 aclose 驱动那段 finally
        await close_entered.wait()
        closer.cancel()                   # 取消落在 `await _closed` 这次等待上
        try:
            await closer
        except asyncio.CancelledError:
            events.append("closer_cancelled")   # ④ 取消照旧传出，不被清理路径吞掉
        else:
            raise AssertionError("CancelledError 必须传出，不得被清理路径吞掉")
        # A 的收尾断言（在 B 之前，避免 B 的钩子重复计数）
        assert events[-1] == "closer_cancelled", f"事件序列：{events}"
        assert "request_done" in events, f"收尾钩子被跳过：{events}"
        assert events.count("request_done") == 1, f"收尾钩子应恰好一次：{events}"
        assert "tools_closed" in events, f"端侧工具绑定未关（会跨请求污染）：{events}"
        assert "trajectory_closed" in events, f"轨迹绑定未关（会重复上报）：{events}"
        assert len(created_events) == 1, f"A 应恰好登记一个取消事件：{created_events}"
        a_event = created_events[0]
        # B：同会话新的在途请求（其事件是唯一应被 on_interrupt 命中的；对照，避免 on_interrupt 恒为
        # 空操作时假绿）
        close_entered.clear()
        stream_b = h.stream_query(ServeRequest.of_text("q", conversation_id=conv))
        await stream_b.__anext__()
        assert len(created_events) == 2, f"B 应再登记一个取消事件：{created_events}"
        b_event = created_events[1]
        await h.on_interrupt(conv, InterruptReason.USER_REQUEST)
        b_closer = asyncio.create_task(stream_b.aclose())
        await close_entered.wait()
        b_closer.cancel()
        try:
            await b_closer
        except asyncio.CancelledError:
            pass
        return a_event, b_event

    asyncio.Event = _record_event
    try:
        a_event, b_event = asyncio.run(_scenario())
    finally:
        asyncio.Event = _real_event

    # ① 在途登记已注销（公开效果）：收尾后 on_interrupt 命中在途 B 的取消事件、不命中 A 的旧事件。
    # 若 A 的桶还留在 `_inflight`，on_interrupt 会把 A 的旧事件一并 set 掉——正如下方断言的红态。
    assert b_event.is_set(), "on_interrupt 应命中在途请求 B 的取消事件"
    assert not a_event.is_set(), "收尾后 on_interrupt 仍命中 A 的旧事件（在途登记未注销）"


def test_boundary_cooperative_cancel_closes_native_stream_before_request_done():
    """协作式取消时原生流必须在收尾钩子之前关闭（镜像评审 2026-10-18 warning，实测为红）。

    `interruptible` 在自己的 finally 里关源流。**正常耗尽时那句 finally 会执行**
    （镜像评审 2026-10-19 实测：含 finally 的源流经真实 `interruptible` 消费，输出
    `["one", "source_finally", "loop_finished"]`），要等终结器驱动的是**提前退出**这条路——
    协作式取消就是它。修复前实测顺序 `['request_done', 'native_closed']`：宿主在
    `on_request_done` 里已复位请求上下文，原生资源的 `finally` 还没执行。
    修复：`_stream_query` 用 `aclosing` 包住 `interruptible` 那层生成器，关闭在本块退出时
    确定发生。

    变异范围说清：**本用例走协作式取消路径，去掉 `aclosing` 本用例转红**（已实测）；
    正常耗尽的路径不受这条影响（耗尽时 finally 本就执行），那条的原生流收回由
    `_stream_query` 的 `finally` 无条件负责，另有 `test_boundary_*` 与 e 组用例钉住。
    """

    order: list[str] = []
    release = asyncio.Event()

    class _HangingRunner:

        def run_agent_streaming(self, agent_id, inputs, *, session=None, envs=None):  # noqa: ANN001, ANN201
            return self._gen()

        async def _gen(self):
            try:
                yield _OutputSchema("answer", {"output": "答", "result_type": "answer"})
                await release.wait()
            finally:
                order.append("native_closed")

    class _Hooks:

        def response_metadata(self, session, request):
            return {}

        def on_session_ready(self, session, request):
            return None

        def on_request_done(self, session, request):
            order.append("request_done")

    h = AgentCoreHandler("agent-x", _HangingRunner())
    h.set_response_metadata_provider(_Hooks())

    async def _drive():
        agen = h.stream_query(ServeRequest.of_text("q", conversation_id="c-boundary-w2"))
        first = await agen.__anext__()
        await h.on_interrupt("c-boundary-w2", InterruptReason.USER_REQUEST)
        release.set()
        rest = [chunk async for chunk in agen]
        return [first, *rest]

    chunks = asyncio.run(_drive())
    assert chunks, f"取消前应先产出首帧：{chunks}"

    assert "native_closed" in order, f"原生流未被关闭：{order}"
    assert "request_done" in order, f"收尾钩子未被调：{order}"
    assert order.index("native_closed") < order.index("request_done"), (
        f"收尾钩子跑在原生 finally 之前：{order}"
    )
