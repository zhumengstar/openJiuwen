# coding: utf-8
# 判据按上游 ext-java 的同包语义组织：测试与被测件在 Java 侧同包，
# 读内部状态不构成受保护访问；fixture 参数同名是 pytest 的注入约定。
# pylint: disable=protected-access


"""调用深度的传递链路（Feat-Func-004b §6.3.1.1）。

## 判什么

深度**不是**运行时自己维护的计数器，而是每一跳从入站报文的
`session_context.sub_task_path` 读出来的，其长度即当前深度。链路有四段，
断任一段深度就恒定不变、收敛永不触发，**而且不报错**：

| 段 | 断掉的后果 |
|---|---|
| 入站读出路径 | 深度恒 0，本节点永不收敛 |
| 路径进委派 | 南向拿不到父路径 |
| 编排传深度 | 实参恒 0——**本版此前正是断在这里** |
| 南向累加路径 | 下游深度恒 1，每一跳都以为自己是第一跳 |

第三段是实证：判定逻辑早已写好并有判据，但唯一调用点不传 `call_depth`，
实参恒为 0，判定永不触发。**只测判定逻辑的判据发现不了这种缺陷**——
它测的是「给定深度时判得对不对」，不是「深度到底传没传到」。

## 期望值来源

边界取自存量冻结断言 `applications/a2a_service/tests/framework_parallel/
test_dispatch.py` 的 `test_dispatch_respects_max_call_depth_without_emitting_nodes`：
上限设 1、入站路径 `("A",)`（长度 1）时**整批跳过**，跳过原因 `max_call_depth`。
即**路径长度达到上限即拒绝**，非「超过才拒绝」。
"""
from __future__ import annotations

import asyncio

import pytest

from agent_runtime.adapters.inbound.a2a.protocol_adapter import (
    SUB_TASK_PATH_META_KEY,
    to_execution_context,
)
from agent_runtime.adapters.outbound.remote.batch_runner import RemoteBatchExecutor
from agent_runtime.domain.context import ServeRequest
from agent_runtime.domain.remote.delegation import (
    OUTCOME_COMPLETED,
    OUTCOME_SKIPPED,
    SKIP_REASON_MAX_DEPTH,
    MemberOutcome,
    RemoteDelegation,
)
from agent_runtime.tests.doubles import ConformingHandler, FakeRequestContext

#: 存量冻结的边界：上限 1、入站路径长度 1 → 整批跳过。
LEGACY_BOUNDARY_LIMIT = 1
LEGACY_BOUNDARY_PATH = ("A",)


class _Part:
    def __init__(self, data=None) -> None:
        self.data = data


class _Message:
    def __init__(self, parts) -> None:
        self.parts = parts


def _context(message=None) -> FakeRequestContext:
    """裸测用的请求上下文（与适配器消费的方法面一致）。"""
    return FakeRequestContext(user_input="查询", message=message)


# ── 第一段：入站读出路径 ────────────────────────────────────


def test_inbound_reads_path_from_session_context() -> None:
    """入站从数据片段的会话上下文读出层级路径。

    **这条判据能失败**：不读该片段时路径为空，深度恒 0。
    """
    ctx = to_execution_context(
        _context(_Message([_Part({"session_context": {"sub_task_path": ["A", "B"]}})]))
    )
    assert ctx.metadata[SUB_TASK_PATH_META_KEY] == ("A", "B")
    assert ctx.sub_task_path == ("A", "B")


def test_inbound_without_path_is_treated_as_first_hop() -> None:
    """报文不带路径时按**首跳**处理，不抛错。

    路径缺失既可能是纯本版部署（无人写入，§13 已登记），也可能确实是首跳。
    两者都不该让调用失败——按空处理的后果是「这一跳被当成首跳」，比拒绝服务轻。
    """
    assert to_execution_context(_context()).sub_task_path == ()
    assert to_execution_context(_context(_Message([_Part(None)]))).sub_task_path == ()


def test_inbound_tolerates_unconvertible_data_part() -> None:
    """数据片段转不成映射时按取不到处理，不让整次调用失败。"""
    assert to_execution_context(_context(_Message([_Part(object())]))).sub_task_path == ()


def test_path_key_lives_in_domain_not_adapter() -> None:
    """键定义在**领域层**，适配层只引用。

    内层（application）也要读它；键定义在适配层会让依赖方向倒过来
    ——那正是洋葱架构禁止的。

    **这条判据能失败**：把键搬回适配层立刻转红。
    """
    assert SUB_TASK_PATH_META_KEY is ServeRequest.SUB_TASK_PATH_META_KEY


# ── 第四段：南向累加 ────────────────────────────────────────


def test_southbound_path_appends_target_to_parent() -> None:
    """南向写出的路径是**父路径 + 本次目标**，不是单元素。

    写死单元素时下游算出的深度恒为 1，每一跳都以为自己是第一跳——
    深度收敛在整条链路上静默失效。

    **这条判据能失败**：改回单元素立刻转红。
    """
    d = RemoteDelegation(
        tool_call_id="tc-1", agent_id="C", parent_path=("A", "B")
    )
    assert d.sub_task_path == ("A", "B", "C")


def test_first_hop_path_is_single_element() -> None:
    """首跳（无父路径）写出的路径就是单元素——**这才是单元素成立的唯一情形**。"""
    assert RemoteDelegation(tool_call_id="tc-1", agent_id="C").sub_task_path == ("C",)


@pytest.mark.anyio
async def test_member_caller_sends_composed_path() -> None:
    """南向报文里的路径取合成值，不是委派目标标识本身。

    这条锁的是「合成规则真的被南向用上了」——领域层算对了但传输层没用，
    报文里仍是单元素。
    """
    from agent_runtime.adapters.outbound.remote.member_caller import RemoteMemberCaller

    class _Store:
        """会话存储端口的替身。**两个方法都要有**——只实现被本例用到的那个时，
        它不满足端口协议，静态检查会拦下（端口把这条依赖边变成可见的）。"""

        @staticmethod
        async def get_request(conversation_id):
            return {"headers": {"h": "1"}, "params": {}, "trace_id": "t", "body": {}}

        @staticmethod
        async def put_request_if_absent(conversation_id, snapshot, *, ttl_s):
            return True

    # 本判据只驱动 `_read_session_context`，那条路径不碰调用器；传 `None` 是有意的，
    # 抑制只加在这一行（`coordinator` 的类型此前是裸 `Any`，收紧后静态检查才看得见）。
    caller = RemoteMemberCaller(
        coordinator=None,  # type: ignore[arg-type]
        session_store=_Store(),
        parent_conversation_id="conv-1",
    )
    ctx = await caller._read_session_context(  # noqa: SLF001  直取被测方法，不经传输
        RemoteDelegation(tool_call_id="tc-1", agent_id="C", parent_path=("A", "B"))
    )
    # **先断言取到了**：该方法在读不到会话快照时返回空。不判空时这条判据会崩在
    # 下标上，失败信息是「不能对空取下标」——看不出真正的原因是快照没读到。
    assert ctx is not None, "未读到会话上下文，南向报文将不带该片段"
    assert ctx["sub_task_path"] == ["A", "B", "C"]
    # 其余四字段仍在——路径这一项的改动不得动到报文的字段集
    # 存量 `_drive_sub_agent` 组装的是七键（另两键：本会话标识、W3C 链路头），
    # 首稿抄成五键；2026-08-26 用户裁定存量功能特性不能丢，按存量补齐。
    assert set(ctx) == {
        "headers", "params", "trace_id", "body", "sub_task_path", "session_id", "traceparent",
    }


# ── 第三段：编排把深度传到判定 ──────────────────────────────


def test_depth_reaches_the_check_at_legacy_boundary() -> None:
    """入站路径长度**达到**上限即整批跳过，原因为最大调用深度。

    存量冻结的边界：上限 1、路径 `("A",)` → 整批跳过
    （`test_dispatch.py` 的 `test_dispatch_respects_max_call_depth_without_emitting_nodes`）。
    注意是「达到即拒」，不是「超过才拒」。

    **这条判据能失败**：编排层不传深度（实参恒 0）立刻转红——
    那正是本版此前的状态，而只测判定逻辑的判据对此毫无反应。
    """
    dispatched: list[str] = []

    async def _caller(delegation, member_context_id, cancel_signal=None):
        dispatched.append(delegation.agent_id)
        return MemberOutcome(
            tool_call_id=delegation.tool_call_id, outcome=OUTCOME_COMPLETED, content="ok"
        )

    executor = RemoteBatchExecutor(_caller, max_call_depth=LEGACY_BOUNDARY_LIMIT)
    outcomes = asyncio.run(
        executor.run_batch(
            [
                RemoteDelegation(tool_call_id="tc-1", agent_id="B"),
                RemoteDelegation(tool_call_id="tc-2", agent_id="C"),
            ],
            call_depth=len(LEGACY_BOUNDARY_PATH),
        )
    )
    assert dispatched == [], "达到深度上限时一个都不该发起"
    assert [outcome.outcome for outcome in outcomes.values()] == [OUTCOME_SKIPPED, OUTCOME_SKIPPED]
    assert [outcome.skip_reason for outcome in outcomes.values()] == [
        SKIP_REASON_MAX_DEPTH,
        SKIP_REASON_MAX_DEPTH,
    ]


def test_depth_below_limit_dispatches_normally() -> None:
    """未达上限时照常发起——收敛不得误伤正常链路。"""
    dispatched: list[str] = []

    async def _caller(delegation, member_context_id, cancel_signal=None):
        dispatched.append(delegation.agent_id)
        return MemberOutcome(
            tool_call_id=delegation.tool_call_id, outcome=OUTCOME_COMPLETED, content="ok"
        )

    executor = RemoteBatchExecutor(_caller, max_call_depth=3)
    asyncio.run(
        executor.run_batch(
            [RemoteDelegation(tool_call_id="tc-1", agent_id="B")], call_depth=2
        )
    )
    assert dispatched == ["B"]


# ── 第二段：路径进委派（端到端一跳）────────────────────────


@pytest.mark.anyio
async def test_orchestrator_threads_inbound_path_into_delegations() -> None:
    """编排层把入站路径写进每个委派，并按其长度传深度。

    这条把四段串起来验一跳：入站报文 → 执行请求 → 委派 → 批次。

    **这条判据能失败**：编排层不注入父路径时，委派写出的路径退化为单元素。
    """
    from agent_runtime.application.serve import ServeOrchestrator

    seen: dict = {}

    class _Batch:
        @staticmethod
        async def run_batch(delegations, **kwargs):
            seen["depth"] = kwargs.get("call_depth")
            seen["paths"] = [d.sub_task_path for d in delegations]
            return {
                d.tool_call_id: MemberOutcome(
                    tool_call_id=d.tool_call_id, outcome=OUTCOME_COMPLETED, content="ok"
                )
                for d in delegations
            }

        @staticmethod
        async def waiting_member(  # noqa: ANN201
            *, parent_task_id: str, agent_id: str, tool_call_id: str,
            targeted_inputs: object = None,
        ):
            """签名与端口一致；本替身没有远端等待点。"""
            return None

        @staticmethod
        async def release_wait_point(  # noqa: ANN201
            *, parent_task_id: str, agent_id: str, tool_call_id: str, claim: str = "",
        ):
            """签名与端口一致；本替身没有被占住的等待点可还。"""
            return None

        @staticmethod
        async def complete_resume(  # noqa: ANN201
            *, parent_task_id: str, agent_id: str, tool_call_ids: tuple[str, ...],
        ):
            """签名与端口一致；本替身不写影子，没有可删的。"""
            return None

    class _Handler(ConformingHandler):
        """只覆写身份与产出；其余方法面由合规基类给出。"""

        agent_id = "self"

        async def stream_query(self, request):
            from agent_runtime.domain.result import QueryChunk

            if ServeRequest.RESUME_META_KEY in request.metadata:  # 回灌续轮：直接终答
                yield QueryChunk.of_final_answer("完成")
                return
            yield QueryChunk.of_interrupt(
                delegation=RemoteDelegation(
                    tool_call_id="tc-1", agent_id="C", node_id="n-1"
                )
            )

    ctx = to_execution_context(
        _context(_Message([_Part({"session_context": {"sub_task_path": ["A", "B"]}})]))
    )
    orchestrator = ServeOrchestrator(_Handler(), batch_runner=_Batch())
    _ = [c async for c in orchestrator.stream_query(ctx)]

    assert seen["depth"] == 2, "深度须为入站路径的长度"
    assert seen["paths"] == [("A", "B", "C")], "委派写出的路径须是父路径加本次目标"


@pytest.mark.anyio
async def test_stream_end_does_not_clear_framework_session() -> None:
    """一轮流式结束**不清框架侧会话**。

    会话要跨轮保留：误清的后果是多轮对话第二轮起丢上下文，而每一轮自身
    看起来都正常——没有报错、没有异常帧，只是模型不记得上一轮说过什么。

    **这条判据能失败**：在流式收尾处调一次清理即转红。此前替身的清理是空实现，
    误清被静默吸收，全套判据零告警。
    """
    from agent_runtime.application.serve import ServeOrchestrator

    handler = ConformingHandler()
    orchestrator = ServeOrchestrator(handler, batch_runner=None)
    ctx = to_execution_context(_context(_Message([_Part(None)])))
    _ = [c async for c in orchestrator.stream_query(ctx)]

    cleared = [c for c in handler.calls if c.startswith("clear_session")]
    assert cleared == [], f"一轮结束不该清会话，实得 {cleared}"
    # **停机同理**：生命周期由装配处掌管，一轮请求结束不得触发。误停之后
    # 后续请求打到一个已释放的处理器上，故障点离原因很远。
    assert "stop" not in handler.calls, f"一轮结束不该停处理器，实得 {handler.calls}"
    assert "start" not in handler.calls, "单轮请求不该触发启动——启动归装配处"
