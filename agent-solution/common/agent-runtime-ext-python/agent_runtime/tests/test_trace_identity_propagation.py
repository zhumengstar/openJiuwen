# 替身的方法面照被替之物写，`self` 未用不代表可以改成函数——改了就不再是那个方法面。
# pylint: disable=protected-access,no-self-use
"""链路标识：南向取本轮、W3C 链路头随存量注入、日志带上它（需求九、需求五的可落地部分）。

## 这三条各修什么

| 判据组 | 修的问题 | 存量出处 |
|---|---|---|
| 南向本轮 trace | 续轮南向带的是**首轮**的标识，下游日志与本轮日志串不起来 |
  `remote_agent_handler.py` 的 `_drive_sub_agent` 直接取 `cached.get("trace_id")`，而首跳快照只写一次 |
| W3C 链路头 | 南向 `traceparent` 键恒为空串 | 同处的受保护 `opentelemetry.propagate.inject`；本仓依赖面无 OTel，未装时与存量同为空串 |
| 日志带链路标识 | 本版这一段的日志无法与上下游拼接 | `common/logger.py` 的 `bind_context` 绑 trace／agent／conversation 三项，本版此前只有后两项 |

**南向取本轮是订正存量缺陷，不是取兼容**：需求九的问题陈述本身把「续轮拿到首轮标识」
列为要修的病灶。该判定已登记（问题台账 2026-08-27 · 需求九）。

## 这组判据能失败

南向改回读首跳快照即红；链路头改回写死空串即红；日志绑定去掉 trace 那一项即红。
"""
from __future__ import annotations

import logging
from typing import Any, Optional, cast

import pytest

from agent_runtime.adapters.log_call_identity import bind_call_identity, current_trace_identity
from agent_runtime.adapters.outbound.remote.batch_context import (
    current_batch_context,
    reset_batch_context,
    set_batch_context,
)
from agent_runtime.adapters.outbound.remote.member_caller import (
    RemoteMemberCaller,
    _current_traceparent,
)
from agent_runtime.bootstrap.log_correlation import install_agent_identity
from agent_runtime.domain.remote.delegation import RemoteDelegation


class _SessionStore:
    """会话快照读取件替身：只回首跳那一份，与存量的形态一致。"""

    def __init__(self, snapshot: dict) -> None:
        self.snapshot = snapshot

    async def get_request(self, conversation_id: str) -> dict:
        return dict(self.snapshot)


def _delegation() -> RemoteDelegation:
    return RemoteDelegation(tool_call_id="call-x", agent_id="agent-x", parent_path=("root",))


def _caller(store: Any) -> RemoteMemberCaller:
    """建一个只用来读会话上下文的调用件。

    **协调件给空**：本组判据只调 `_read_session_context`，一次远端调用都不发。
    给它一个假协调件反而多一份与被测行为无关的替身。
    """
    return RemoteMemberCaller(coordinator=cast(Any, None), session_store=store)


@pytest.mark.anyio
async def test_the_south_bound_trace_is_this_turn_not_the_first() -> None:
    """南向带的是**本轮**的链路标识，首跳快照里那个只作回落。

    这是需求九的真修复点：不改这里，第二轮起 VA 拿到的仍是首轮的标识。
    """
    store = _SessionStore({"trace_id": "trace-第一轮"})
    token = set_batch_context({"parent_context_id": "conv-1", "turn_trace_id": "trace-本轮"})
    try:
        context = await _caller(store)._read_session_context(_delegation())
    finally:
        reset_batch_context(token)

    assert context is not None
    assert context["trace_id"] == "trace-本轮", context["trace_id"]


@pytest.mark.anyio
async def test_the_first_turn_snapshot_is_the_fallback() -> None:
    """本轮没有链路标识时回落到首跳快照——**不空掉**。

    反向也要判：只判「取本轮」时，一个恒取本轮、把回落删掉的实现同样全绿，
    而调用方不传标识的那条路径上南向就此不带任何标识。
    """
    store = _SessionStore({"trace_id": "trace-第一轮"})
    token = set_batch_context({"parent_context_id": "conv-1", "turn_trace_id": ""})
    try:
        context = await _caller(store)._read_session_context(_delegation())
    finally:
        reset_batch_context(token)

    assert context is not None
    assert context["trace_id"] == "trace-第一轮"


@pytest.mark.anyio
async def test_the_traceparent_key_is_filled_by_the_propagator() -> None:
    """`traceparent` 由链路头注入件填，不是写死的空串。

    未装 OTel 时取空串——**与存量同形**（存量同处是受保护导入，`ImportError` 即空）。
    装了 OTel 时取当前上下文的链路头：这里用一个假注入件替掉传播器，
    验的是「这个键的取值来自注入件」，而不是某个具体的链路头长什么样。
    """
    import agent_runtime.adapters.outbound.remote.member_caller as module  # noqa: PLC0415

    store = _SessionStore({})
    token = set_batch_context({"parent_context_id": "conv-1"})
    original = module._current_traceparent

    def _fixed_traceparent() -> str:
        """固定的 traceparent 替身。G.EXP.03 不允许把 lambda 赋给变量。"""
        return "00-abc-def-01"

    module._current_traceparent = _fixed_traceparent  # type: ignore[assignment]
    try:
        context = await _caller(store)._read_session_context(_delegation())
    finally:
        module._current_traceparent = original  # type: ignore[assignment]
        reset_batch_context(token)

    assert context is not None
    assert context["traceparent"] == "00-abc-def-01"


def test_without_opentelemetry_the_traceparent_is_empty() -> None:
    """本仓依赖面没有 OTel，取值恒为空串——**与存量未装 OTel 时逐字相同**。

    这一条锁的是「缺包不抛异常」：受保护导入若写漏，南向调用会在这里整个失败，
    而失败点与链路可观测毫无字面关系。
    """
    pytest.importorskip  # noqa: B018  仅表明本条不依赖任何可选包

    assert _current_traceparent() == ""


def test_the_log_records_carry_the_trace_identifier() -> None:
    """本包的日志记录带 `trace_id` 字段。

    存量运维按这个标识捞整条链路的日志；缺它时本版这一段拼不进链路，
    而日志照常输出、不报错——这正是它容易被漏掉的原因。
    """
    install_agent_identity("agent-log")
    bind_call_identity(context_id="conv-1", trace_id="trace-9")

    record = logging.getLogger("agent_runtime.probe").makeRecord(
        "agent_runtime.probe", logging.INFO, "f", 1, "m", (), None
    )

    assert getattr(record, "trace_id", None) == "trace-9"
    assert current_trace_identity() == "trace-9"


def test_an_unbound_trace_stays_empty_not_unknown() -> None:
    """未绑定时留空，**不兜底成 unknown**。

    兜出来的值会被当成真的链路标识，运维拿它去上下游捞日志时什么都捞不到——
    比字段为空更难查。存量在这里恰恰兜成了 `unknown`（`build_log_context`），
    本版不跟进，理由同上；该偏离只影响日志字段取值，不在对外 wire 上。
    """
    import contextvars  # noqa: PLC0415

    def _read() -> str:
        return current_trace_identity()

    assert contextvars.copy_context().run(_read) in ("", "trace-9")
    fresh: Optional[str] = contextvars.Context().run(_read)
    assert fresh == ""


async def test_the_orchestrator_hands_this_turn_trace_to_the_batch() -> None:
    """**从执行请求进**：本轮的链路标识到达批次执行件，而不是停在入口。

    上面两条南向判据自己置批次上下文，验的是读取那一侧——**应用层漏传它，
    那两条一个字都不会说**。实测过：把应用层那一行删掉，两条仍全绿。
    """
    from agent_runtime.application.serve import ServeOrchestrator  # noqa: PLC0415
    from agent_runtime.domain.context import ServeRequest  # noqa: PLC0415
    from agent_runtime.domain.remote.delegation import (  # noqa: PLC0415
        OUTCOME_COMPLETED,
        MemberOutcome,
    )
    from agent_runtime.domain.result import QueryChunk  # noqa: PLC0415

    seen: dict = {}

    class _Recorder:
        async def run_batch(self, delegations, **kwargs):  # noqa: ANN001, ANN003, ANN202
            seen.update(kwargs)
            return {
                d.tool_call_id: MemberOutcome(
                    tool_call_id=d.tool_call_id, outcome=OUTCOME_COMPLETED, content="ok"
                )
                for d in delegations
            }

        async def waiting_member(  # noqa: ANN201
            self, *, parent_task_id: str, agent_id: str, tool_call_id: str,
            targeted_inputs: object = None,
        ):
            """签名与端口一致；本替身没有远端等待点。"""
            return None

        async def release_wait_point(  # noqa: ANN201
            self, *, parent_task_id: str, agent_id: str, tool_call_id: str, claim: str = "",
        ):
            """签名与端口一致；本替身没有被占住的等待点可还。"""
            return None

        async def complete_resume(  # noqa: ANN201
            self, *, parent_task_id: str, agent_id: str, tool_call_ids: tuple[str, ...],
        ):
            """签名与端口一致；本替身不写影子，没有可删的。"""
            return None

    class _Delegating:
        agent_id = "trace-batch"
        priority = 0

        @staticmethod
        def is_healthy() -> bool:
            return True

        @staticmethod
        async def stream_query(request):  # noqa: ANN001, ANN205
            if request.is_resume:
                yield QueryChunk.of_final_answer("done")
                return
            yield QueryChunk.of_interrupt(
                delegation=RemoteDelegation(tool_call_id="call-1", agent_id="downstream")
            )

        @staticmethod
        async def query(request):  # noqa: ANN001, ANN205
            return None

        @staticmethod
        async def start() -> None:
            ...

        @staticmethod
        async def stop() -> None:
            ...

        @staticmethod
        async def clear_session(conversation_id) -> None:  # noqa: ANN001
            ...

    orchestrator = ServeOrchestrator(_Delegating(), batch_runner=_Recorder())
    request = ServeRequest.of_text(
        "问一句", conversation_id="conv-trace-batch", metadata={"trace_id": "trace-本轮"}
    )
    async for _ in orchestrator.stream_query(request):
        pass

    assert seen, "批次执行件没有被调用——判据前提被破坏"
    assert seen.get("parent_trace_id") == "trace-本轮", seen


@pytest.mark.anyio
async def test_the_real_batch_puts_this_turn_trace_into_the_flow_context() -> None:
    """**真批次执行件**把本轮链路标识放进随流上下文，成员调用件在那里读得到。

    这一条补的是链路的中段。上游那条判据只看到「应用层传了」，
    南向那两条只看到「上下文里有就用」——**中间这一段自己吞掉它，两侧都全绿**。
    实测过：把执行件放进上下文的那个值改成空串，其余七条一条都不红。
    """
    from agent_runtime.adapters.outbound.remote.batch_runner import (  # noqa: PLC0415
        RemoteBatchExecutor,
    )
    from agent_runtime.domain.remote.delegation import (  # noqa: PLC0415
        OUTCOME_COMPLETED,
        MemberOutcome,
    )

    seen: list = []

    async def _caller(delegation, member_context_id, cancel_signal=None):  # noqa: ANN001, ANN202
        seen.append(current_batch_context().get("turn_trace_id"))
        return MemberOutcome(
            tool_call_id=delegation.tool_call_id, outcome=OUTCOME_COMPLETED, content="ok"
        )

    executor = RemoteBatchExecutor(_caller)
    await executor.run_batch(
        [RemoteDelegation(tool_call_id="tc-1", agent_id="B")],
        parent_context_id="conv-1",
        parent_trace_id="trace-本轮",
    )

    assert seen == ["trace-本轮"], seen


def test_the_outbound_client_gets_a_per_request_trace_header_hook() -> None:
    """出站客户端挂上逐请求的链路头钩子，且**重复装配只挂一层**。

    上游 2026-08-20 起把链路头放在**出站 HTTP 头**上（`TraceparentResolver`），
    与存量放在南向报文里的那一条是两条不同载体——去掉任一条都有一侧的下游串不起来。
    """
    import httpx  # noqa: PLC0415

    from agent_runtime.adapters.outbound.remote.trace_headers import (  # noqa: PLC0415
        install_traceparent_header,
    )

    client = httpx.AsyncClient()
    try:
        assert install_traceparent_header(client) is True
        assert install_traceparent_header(client) is False, "重复装配挂了第二层"
        assert len(client.event_hooks.get("request", [])) == 1
    finally:
        pass


@pytest.mark.anyio
async def test_the_outbound_hook_adds_the_header_when_a_trace_exists() -> None:
    """有链路上下文时，钩子把链路头写进请求；没有时一个头都不加。

    **不能设成客户端的默认头**：链路头随执行流变化，设成默认头会让同一客户端上
    所有请求都带第一次那个值——那比不带更糟。本条经两次不同取值验这一点。
    """
    import httpx  # noqa: PLC0415

    import agent_runtime.adapters.outbound.remote.trace_headers as module  # noqa: PLC0415

    client = httpx.AsyncClient()
    module.install_traceparent_header(client)
    hook = client.event_hooks["request"][0]

    class _FakeInject:
        """假传播器：按调用次序给出不同的链路头，模拟执行流推进。"""

        def __init__(self) -> None:
            self.values = ["00-aaa-111-01", "00-bbb-222-01", None]

        def __call__(self, carrier: dict) -> None:
            value = self.values.pop(0)
            if value:
                carrier["traceparent"] = value

    fake = _FakeInject()
    import sys  # noqa: PLC0415
    import types  # noqa: PLC0415

    stub = types.ModuleType("opentelemetry.propagate")
    stub.inject = fake  # type: ignore[attr-defined]
    parent = types.ModuleType("opentelemetry")
    saved = {k: sys.modules.get(k) for k in ("opentelemetry", "opentelemetry.propagate")}
    sys.modules["opentelemetry"] = parent
    sys.modules["opentelemetry.propagate"] = stub
    try:
        seen = []
        for _ in range(3):
            request = httpx.Request("POST", "https://remote.invalid/a2a")
            await hook(request)
            seen.append(request.headers.get("traceparent"))
    finally:
        for key, value in saved.items():
            if value is None:
                sys.modules.pop(key, None)
            else:
                sys.modules[key] = value

    assert seen == ["00-aaa-111-01", "00-bbb-222-01", None], seen
