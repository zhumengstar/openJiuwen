# coding: utf-8
# pylint: disable=protected-access,add-staticmethod-or-classmethod-decorator,huawei-redefined-outer-name  # 测试替身读内部接线与简化写法

"""阶段6 收敛裁定复现用例（lead-ruling-2，2026-10-11）。

每条被指控的严重项各写一个最小确定性用例，落在真实边界（DEV-11）：
- 用例红 = 真缺陷（进「确认」，一批改）；
- 用例绿 = 检视员说错了（进「驳回」，保留用例作证据，记 finding-dispositions.md）。

本文件只覆盖四个连续 5 轮以上的位置：
  1. handler.py::_stream_query（on_request_done 跨上下文）——详设已写成被接受的限制，预期绿（驳回）。
  2. webhook.py::_task_surface_of（64KiB 裁剪）——先复现，红则 ask 主控。
  3. response_metadata.py::on_request_done（同 1）——预期绿（驳回）。
  4. aggregate.py::_aggregate_chunks（错误帧短路清理）——先复现，复现不了驳回。
"""

from __future__ import annotations

import asyncio
import contextvars
from typing import cast

import pytest
from openjiuwen.core.common.exception.codes import StatusCode
from openjiuwen.core.common.exception.errors import ExecutionError

from agent_runtime.adapters.outbound.agentcore.handler import AgentCoreHandler
from agent_runtime.adapters.outbound.remote.member_caller import RemoteMemberCaller
from agent_runtime.application.serve import ServeOrchestrator
from agent_runtime.domain.context import ServeRequest
from agent_runtime.domain.remote.delegation import OUTCOME_COMPLETED, RemoteDelegation
from agent_runtime.domain.result import QueryChunk
from agent_runtime.ports.remote import RemoteAgentCaller

# ── 复现基建：与 test_resp_meta_handler.py 同构的最小处理器 ──────────────


class _OutputSchema:
    def __init__(self, name, payload):
        self.type = name
        self.payload = payload


_ANSWER = [_OutputSchema("answer", {"output": "最终答", "result_type": "answer"})]
_META = {"trace": {"hops": 2}, "flag": True}


def _handler(schemas, provider=None):
    h = AgentCoreHandler("agent-x", ScriptedRunner(schemas))
    if provider is not None:
        h.set_response_metadata_provider(provider)
    return h


# ── 位置 1/3：on_request_done 跨上下文（详设 2.3.1 被接受的限制，预期绿） ──

# 检视员声称：提前关闭（消费方 break / 显式 aclose）时，on_request_done 在另一任务的

def test_repro_on_request_done_early_close_called_once_no_raise():
    calls = {"ready": 0, "done": 0, "done_raised": False}
    token_var = contextvars.ContextVar("_stage6_repro_carrier", default=None)

    class _Hooks:
        def __init__(self):
            self._tok = None

        @staticmethod
        def response_metadata(session, request):
            return _META

        def on_session_ready(self, session, request):
            calls["ready"] += 1
            # 宿主设载体令牌（真实宿主会在这里 set 请求作用域载体）
            self._tok = token_var.set({"req": "A"})

        def on_request_done(self, session, request):
            calls["done"] += 1
            # 宿主复位载体。经聚合入口的显式 aclose 在调用方上下文跑，reset 成功（实测 reset_ok）。
            token_var.reset(self._tok)

    h = _handler(_ANSWER, provider=_Hooks())
    req = ServeRequest.of_text("q", conversation_id="c")

    async def _early_close():
        gen = h.stream_query(req)
        await gen.__anext__()  # 取一帧
        # 显式 aclose：在**调用方上下文**里收尾（本用例测的就是这条）。它**不是**消费方
        # break 的等价物——消费方 break 后本层不再驱动那条流，aclosing 也消不掉那条
        # （见本文件路径 2 的用例，line 524 附近两条路径的区分）。
        await gen.aclose()     # 提前关闭：显式 aclose（调用方上下文）

    # 显式 aclose 不应把钩子的异常上抛（运行时只记日志）；聚合错误出口也成功复位（实测 reset_ok）
    asyncio.run(_early_close())
    assert calls["ready"] == 1, "on_session_ready 应调一次"
    assert calls["done"] == 1, "提前关闭时 on_request_done 仍应在 finally 调一次"


# ── 位置 4：aggregate 错误帧短路（先复现，复现不了驳回） ─────────────────

# 检视员声称：错误帧提前退出时，新增关闭逻辑（aggregate.py 119–124 的外层 chunks.aclose()）

def test_repro_aggregate_error_frame_inner_finally_runs():
    calls = {"done": 0}

    class _Hooks:
        def __init__(self):
            self._tok = None

        @staticmethod
        def response_metadata(session, request):
            return _META

        def on_session_ready(self, session, request):
            pass

        @staticmethod
        def on_request_done(session, request):
            calls["done"] += 1

    # 错误帧 schema：result_type=error 使原生流出错误帧
    h = _handler([_OutputSchema("answer", {"output": "失败", "result_type": "error"})], provider=_Hooks())
    req = ServeRequest.of_text("q", conversation_id="c")

    async def _query():
        try:
            await h.query(req)
        except Exception:
            # 错误帧经 aggregate_response 可能抬回异常，这里不关心上抛与否，只关心收尾
            pass

    asyncio.run(_query())
    # 复现判据：错误帧经 query（外层 aclose）短路后，内层 _stream_query 的 finally
    # （on_request_done）仍应跑到——调一次。若为 0，才是「未清理」。
    assert calls["done"] == 1, f"错误帧经 query 短路后 on_request_done 未调（未清理）：{calls}"

# ── 位置 2：webhook 64KiB 裁剪（先复现，红则 ask 主控） ─────────────────

# 检视员声称：答案「余额 300」附带合法元数据 {"blob": "m"*70000}，因第 103 行的


def test_repro_webhook_short_answer_overlimit_shrinks_to_id_and_state():
    """裁定 11：短答案加超限元数据时，回调体一律收缩为标识与状态（不先去元数据）。

    接收方认领后回查补齐（§4.3，案例 53/54）。
    """
    from a2a.types.a2a_pb2 import (
        TASK_STATE_COMPLETED,
        Artifact,
        Part,
        Task,
        TaskStatus,
    )
    from google.protobuf.json_format import ParseDict
    from google.protobuf.struct_pb2 import Struct

    from agent_runtime.adapters.a2a_wire import RESPONSE_METADATA_META_KEY
    from agent_runtime.adapters.inbound.a2a.webhook import (
        TrustedWebhookSender,
        WebhookSettings,
    )

    struct = Struct()
    ParseDict({RESPONSE_METADATA_META_KEY: {"blob": "m" * 70000}}, struct)

    artifact = Artifact(artifact_id="a1", parts=[Part(text="短答案")])
    task = Task(
        id="t1", context_id="c1",
        status=TaskStatus(state=TASK_STATE_COMPLETED),
        metadata=struct,
    )
    task.artifacts.append(artifact)

    sender = TrustedWebhookSender(None, None, settings=WebhookSettings())
    body = sender._build_body("t1", TASK_STATE_COMPLETED, task)
    surface = body["result"]["task"]

    # 新行为：一律收缩，只留标识与状态
    assert surface.get("id") == "t1"
    assert surface["status"].get("state") == "TASK_STATE_COMPLETED"
    assert set(surface.keys()) == {"id", "status"}, f"收缩形态应只有 id+status：{sorted(surface)}"
    # 带 jsonrpc 和 notificationId（webhook 产出形态）
    assert "jsonrpc" in body
    assert "notificationId" in body


def test_repro_webhook_64kib_shrinks_task_dropping_answer():
    """钉住：超限一律收缩为标识与状态（不先去元数据）。

    裁定 11：超过内联上限时（无论因答案还是因元数据）一律收缩。本用例用一个无元数据、
    但表面本身超限的事件（大 artifacts）触发收缩。
    """
    from a2a.types.a2a_pb2 import TASK_STATE_COMPLETED, Artifact, Part, Task, TaskStatus

    from agent_runtime.adapters.inbound.a2a.webhook import (
        TrustedWebhookSender,
        WebhookSettings,
    )

    # 无元数据、但 artifacts 很大的 Task（表面本身超限，去掉元数据后仍超限）
    artifact = Artifact(
        artifact_id="a1",
        parts=[Part(text="x" * 70000)],
    )
    task = Task(
        id="t1",
        context_id="c1",
        status=TaskStatus(state=TASK_STATE_COMPLETED),
    )
    task.artifacts.append(artifact)

    sender = TrustedWebhookSender(None, None, settings=WebhookSettings())
    body = sender._build_body("t1", TASK_STATE_COMPLETED, task)
    task = body["result"]["task"]
    # 无元数据可去，收缩分支只留 id 与 status（标识加状态）。
    assert task.get("id") == "t1"
    assert task["status"].get("state") == "TASK_STATE_COMPLETED"
    assert "metadata" not in task
    assert "artifacts" not in task, f"收缩分支应去掉 artifacts：{sorted(task)}"


# ── 位置 4/5（member_caller）：首完成锁定被业务产物提前触发 / 迟到失败撤销 ──

# 复现需驱动真实 member_caller（不用桩替代被指控段）。_run_member 从
# test_resp_meta_remote_read 引入，喂一串帧、返回（成员结果，转发帧）。

from agent_runtime.adapters.outbound.remote.client import (
    REMOTE_RESPONSE_METADATA_FIELD,  # noqa: E402
)
from agent_runtime.tests.doubles import ScriptedRunner


class _Delegation:
    agent_id = "remote"
    tool_call_id = "tc-1"
    tool_name = "call"
    arguments = {"query": "查"}
    parts = ()
    remote_task_id = ""
    sub_task_path = ()


def _drive_member(frames):
    forwarded = []

    def on_output(delegation, chunk):
        forwarded.append(chunk)

    class _Coordinator:
        @staticmethod
        def call(agent_id, message, *, context_id, metadata, on_remote_task_id,
                 cancel_signal=None, event_rail=None, **extra):
            async def _gen():
                for frame in frames:
                    yield frame
            return _gen()

    member_caller = RemoteMemberCaller(_Coordinator())
    outcome = asyncio.run(member_caller(_Delegation(), "ctx-1", on_output=on_output))
    return outcome, forwarded


# 位置 4：业务产物 DataPart type=completed 不触发首完成锁定（修后应绿）。

def test_repro_data_part_completed_does_not_trigger_lock():
    # 走真实转换路径：DataPart(type=completed) 经 client._map 映射为 remote_output（非 completed）
    from a2a.types.a2a_pb2 import Artifact as _Artifact
    from a2a.types.a2a_pb2 import Part as _Part
    from a2a.types.a2a_pb2 import StreamResponse as _SR
    from a2a.types.a2a_pb2 import TaskArtifactUpdateEvent as _ArtifactEv

    from agent_runtime.adapters.outbound.remote.client import RemoteAgentClient

    resp = _SR()
    part = _Part()
    part.data.struct_value.fields["type"].string_value = "completed"
    part.data.struct_value.fields["content"].string_value = "intermediate"
    resp.artifact_update.CopyFrom(
        _ArtifactEv(task_id="t", context_id="c",
                    artifact=_Artifact(parts=[part]))
    )
    client = RemoteAgentClient(None)
    mapped = client._map(resp, task_text_of=lambda: "", task_metadata=None)
    assert mapped is not None, "DataPart 应映射为非 None"
    assert not mapped.is_completion, (
        f"DataPart type=completed 不得触发 is_completion：type={mapped.type}"
    )
    # 映射后的事件名应是 remote_output（非 completed）
    ev = (mapped.data or {}).get("event_type", "")
    assert ev in ("", "remote_output"), f"映射后事件名应为 remote_output：{ev}"

    # 真完成帧：正文 real-result、带元数据
    real_completion = QueryChunk.of_completion("real-result")
    real_completion.data[REMOTE_RESPONSE_METADATA_FIELD] = {"m": "real"}

    outcome, _forwarded = _drive_member([mapped, real_completion])
    # 修后断言：业务产物不触发落定，真完成帧锁定元数据与正文。
    assert outcome.response_metadata == {"m": "real"}, (
        f"业务产物提前触发落定或真完成帧未锁定：元数据={outcome.response_metadata}"
    )


# 位置 5：落定之后迟到失败／中断帧不改写结果与元数据（修后应绿）。

def test_repro_late_error_after_completion():
    # COMPLETED（带元数据）后接 FAILED 与 INTERRUPT
    completion = QueryChunk.of_completion("first")
    completion.data[REMOTE_RESPONSE_METADATA_FIELD] = {"m": "first"}
    failure = QueryChunk.of_error("late-failure", code="ERR")
    interrupt = QueryChunk.of_interrupt(content="late-interrupt")

    outcome, _forwarded = _drive_member([completion, failure, interrupt])
    # 修后断言：落定后迟到失败／中断帧不改写结果与元数据（照 Java：已完成的
    # CompletableFuture 对后续异常是空操作）。结果仍是 first、元数据仍是 {"m":"first"}。
    assert outcome.response_metadata == {"m": "first"}, (
        f"落定后迟到失败/中断撤销了元数据：{outcome.response_metadata}"
    )


# 位置 6（新，full-final）：首完成锁定未覆盖异常出口。

def test_repro_exception_after_completion_keeps_metadata():
    forwarded = []

    def on_output(delegation, chunk):
        forwarded.append(chunk)

    class _Coordinator:
        @staticmethod
        def call(agent_id, message, *, context_id, metadata, on_remote_task_id,
                 cancel_signal=None, event_rail=None, **extra):
            async def _gen():
                completion = QueryChunk.of_completion("first")
                completion.data[REMOTE_RESPONSE_METADATA_FIELD] = {"m": "first"}
                yield completion
                raise RuntimeError("stream error after completion")
            return _gen()

    member_caller = RemoteMemberCaller(_Coordinator())
    outcome = asyncio.run(member_caller(_Delegation(), "ctx-1", on_output=on_output))
    # 复现判据：完成帧已锁定元数据后抛异常，元数据应保留（不丢）。
    # 红 = 异常出口未保留元数据（确认）；绿 = 保留（驳回）。
    assert outcome.response_metadata == {"m": "first"}, (
        f"异常出口未保留已锁定元数据：{outcome.response_metadata}"
    )


# 位置 7（新，full-final-012）：classify 的 response_metadata=dict(...) 只浅拷贝外层，

def test_repro_classify_shallow_copy_shares_nested():
    from agent_runtime.application.remote_batch import RemoteMemberOutcomeRules

    nested = {"a": {"b": 1}}

    outcome = RemoteMemberOutcomeRules.classify(
        _Delegation(), [], None, None, "result",
        terminal_seen=True, answer="result", response_metadata=nested,
    )
    # 复现判据：若 classify 只浅拷贝外层，修改 nested["a"]["b"] 会波及已归类的
    # 成员结果；若深拷贝，则不波及。红 = 浅拷贝（确认）；绿 = 深拷贝（驳回）。
    nested["a"]["b"] = 99
    actual = outcome.response_metadata.get("a", {}).get("b") if outcome.response_metadata else None
    assert actual != 99, f"classify 浅拷贝：嵌套对象与输入共享，修改波及成员结果：{outcome.response_metadata}"


# 位置 8（新，full-final-013 critical）：handler 异常包装绕过非流式错误过滤。

def test_repro_handler_valueerror_leaks_internal_detail(caplog):
    import logging as _logging

    class _BadProvider:
        @staticmethod
        def response_metadata(session, request):
            raise RuntimeError("SECRET_TOKEN=abc123 internal db://x")

        def on_session_ready(self, session, request):
            pass

        def on_request_done(self, session, request):
            pass

    h = _handler(_ANSWER, provider=_BadProvider())
    req = ServeRequest.of_text("q", conversation_id="c")

    # 非流式：query 内部把错误帧聚合。若错误帧的 message 含内部详情，即泄漏。
    with caplog.at_level(_logging.ERROR, logger="agent_runtime.adapters.outbound.agentcore.handler"):
        chunks = asyncio.run((lambda: _collect_error_frame(h, req))())
    leaked = any("SECRET_TOKEN=abc123" in str((c.data or {}).get("message", "")) for c in chunks)
    # 异常在日志的 traceback 里（exc_info），不在 message 里；用 format 把整条记录（含
    # traceback）展开再查哨兵。
    in_log = any(
        "SECRET_TOKEN=abc123" in (r.message or "") or "SECRET_TOKEN=abc123" in (r.exc_text or "")
        for r in caplog.records
    )
    # 修后断言：内部详情不在外露状态消息（不含哨兵）、但在服务端日志（含哨兵）。
    assert not leaked, "内部异常详情进入对外 FAILED 状态消息（泄漏）"
    assert in_log, "内部异常详情未进服务端日志（宿主排查困难）"


async def _collect_error_frame(h, req):
    out = []
    async for c in h.stream_query(req):
        out.append(c)
    return out


# 位置 9（新，full-final-013 major）：首完成锁定未覆盖协作式取消出口。

def test_repro_late_cooperative_cancel_after_completion():
    class _CancelSignal:
        cancelled = True

    class _Coordinator:
        @staticmethod
        def call(agent_id, message, *, context_id, metadata, on_remote_task_id,
                 cancel_signal=None, event_rail=None, **extra):
            async def _gen():
                completion = QueryChunk.of_completion("first")
                completion.data[REMOTE_RESPONSE_METADATA_FIELD] = {"m": "first"}
                yield completion
            return _gen()

    member_caller = RemoteMemberCaller(_Coordinator())
    outcome = asyncio.run(member_caller(_Delegation(), "ctx-1", on_output=lambda _d, _c: None,
                                cancel_signal=_CancelSignal()))
    # 复现判据：完成帧已到、取消信号置位后，结果与元数据应保留（已落定不被抹掉）。
    # 红 = 取消抹掉了成功结果/元数据（确认）；绿 = 保留（驳回）。
    assert outcome.response_metadata == {"m": "first"}, (
        f"迟到协作式取消抹掉了已锁定元数据：{outcome.response_metadata}"
    )


# 位置 10（新，lead-ruling-5）：落定后不转发后到的帧（重复完成帧）。

def test_repro_duplicate_completion_frame_not_forwarded() -> None:
    def _now():
        from datetime import datetime, timezone
        return datetime.now(timezone.utc)

    first = QueryChunk.of_completion("first")
    first.data[REMOTE_RESPONSE_METADATA_FIELD] = {"m": "first"}
    second = QueryChunk.of_completion("second")

    forwarded: list[QueryChunk] = []
    frames = [_now(), first, second]  # noqa: F841 占位，实际驱动用 _drive_member

    class _Coordinator:
        @staticmethod
        def call(agent_id, message, *, context_id, metadata, on_remote_task_id,
                 cancel_signal=None, event_rail=None, **extra):
            async def _gen():
                yield first
                yield second
            return _gen()

    # 替身只实现被调到的那一个方法，形参面比端口窄；mypy 只认端口，故按端口收窄。
    member_caller = RemoteMemberCaller(cast(RemoteAgentCaller, _Coordinator()))

    def _on_output(delegation, chunk):
        forwarded.append(chunk)

    asyncio.run(member_caller(
        cast(RemoteDelegation, _Delegation()), "ctx-1", on_output=_on_output,
    ))
    # 修后断言：首完成帧转发（1 次），重复完成帧不转发（共 1 次）。
    # 红 = 重复完成帧仍被转发（2 次）；绿 = 只转发首帧（1 次）。
    assert len(forwarded) == 1, (
        f"重复完成帧仍被转发（应为 1 次，实得 {len(forwarded)}）"
    )
    assert forwarded[0].is_completion and forwarded[0].content == "first"


# 位置 11（新，lead-ruling-5 第三节）：serve 层专属用例——错误帧使 query 提前退出，

def test_repro_serve_error_frame_early_exit_hook_context():
    """serve 层专属见证：错误帧经 query/stream_query 使流提前结束，钩子在消费方同任务执行。

    两条路径分开断言（镜像评审 2026-10-19 指出原说明与第二条的断言相反）：

    1. `ServeOrchestrator.query`（错误帧 schema，`result_type=error`，完整消费）：收尾钩子
       调一次，且在与消费方同一任务上下文里执行 —— 令牌 `reset` 成功（`reset_ok` 为真）。
       编排层用 `contextlib.aclosing` 包住嵌套生成器后，这条路径的复位不再依赖终结器。
    2. `stream_query` 取到首帧后 `break`（等价于消费方中断）：收尾钩子同样调一次，
       但执行时已在另一个任务上下文，跨任务 `reset` 抛错被宿主吞掉 —— `reset_ok` 为假。
       这条**不是** aclosing 能消除的：`break` 之后本层不再驱动那条流。

    也就是说：本用例钉住的是「钩子必然执行一次」与两条路径的复位时机差异，
    不主张两条路径都在消费方同任务复位。详设 §2.3.1 的「提前关闭」段由 lead 订正。
    """
    import threading

    calls = {"done": 0, "reset_ok": False, "hook_task": None}
    token_var = contextvars.ContextVar("_serve_repro_carrier", default=None)

    class _Hooks:
        def __init__(self):
            self._tok = None

        @staticmethod
        def response_metadata(session, request):
            return _META

        def on_session_ready(self, session, request):
            self._tok = token_var.set({"req": "A", "set_task": threading.current_thread().name})

        def on_request_done(self, session, request):
            calls["done"] += 1
            calls["hook_task"] = threading.current_thread().name
            # 读回设变量时的值；reset 应成功（同任务）
            try:
                token_var.reset(self._tok)
                calls["reset_ok"] = True
            except ValueError:
                calls["reset_ok"] = False

    # 错误帧 schema（result_type=error）
    error_schema = [_OutputSchema("answer", {"output": "失败", "result_type": "error"})]
    h = _handler(error_schema, provider=_Hooks())
    orch = ServeOrchestrator(h)
    req = ServeRequest.of_text("q", conversation_id="c")

    async def _run():
        # 路径 1：query（聚合，错误帧使流提前结束）
        try:
            await orch.query(req)
        except Exception:
            pass  # 错误帧抬回异常，这里只关心钩子是否跑到

    asyncio.run(_run())
    # 断言：钩子执行了、reset 不抛（reset_ok 才是判别项）
    assert calls["done"] == 1, f"收尾钩子应调一次：{calls}"
    # 详设 2.3.1：错误帧使流提前结束后，aclosing 确保同任务内 reset 成功
    assert calls["reset_ok"], f"aclosing 后同任务 reset 应成功：{calls}"

    # 路径 2：stream_query 首帧后 break（等价于消费方中断）
    calls2 = {"done": 0, "reset_ok": False}

    class _Hooks2:
        def __init__(self):
            self._tok = None

        @staticmethod
        def response_metadata(session, request):
            return _META

        def on_session_ready(self, session, request):
            self._tok = token_var.set({"req": "B"})

        def on_request_done(self, session, request):
            calls2["done"] += 1
            try:
                token_var.reset(self._tok)
                calls2["reset_ok"] = True
            except ValueError:
                calls2["reset_ok"] = False

    h2 = _handler(error_schema, provider=_Hooks2())
    orch2 = ServeOrchestrator(h2)

    async def _run2():
        gen = orch2.stream_query(req)
        async for _ in gen:
            break  # 首帧后 break（消费方中断）

    asyncio.run(_run2())
    assert calls2["done"] == 1, f"收尾钩子应调一次：{calls2}"
    # 错误帧使流提前结束后，钩子在另一任务上下文跑，reset 跨任务失败
    assert not calls2["reset_ok"], f"跨任务 reset 应失败：{calls2}"


# 位置 12（新，lead-ruling-5 更正段）：重订阅得到的帧不转发、不改写结果。

def test_repro_resubscribe_frames_not_forwarded_after_completion() -> None:
    first = QueryChunk.of_completion("first")
    first.data[REMOTE_RESPONSE_METADATA_FIELD] = {"m": "first"}
    # 重订阅得到的帧（from-subscribe 完成帧）
    from_sub = QueryChunk.of_completion("from-subscribe")

    class _Coordinator:
        @staticmethod
        def call(agent_id, message, *, context_id, metadata, on_remote_task_id,
                 cancel_signal=None, event_rail=None, **extra):
            async def _gen():
                yield first
                # 连接异常后重订阅（004b 既有行为），得到 from-subscribe 帧
                yield from_sub
            return _gen()

    member_caller = RemoteMemberCaller(cast(RemoteAgentCaller, _Coordinator()))

    forwarded: list[QueryChunk] = []

    def _on_output(delegation, chunk):
        forwarded.append(chunk)

    outcome = asyncio.run(member_caller(
        cast(RemoteDelegation, _Delegation()), "ctx-1", on_output=_on_output,
    ))
    # 断言：首完成帧转发，重订阅的 from-subscribe 完成帧不转发（锁定后不转发后到帧）。
    # 重订阅本身是 004b 既有行为（resilient_stream.stream_with_fallback），本 MR 不改。
    contents = [c.content for c in forwarded]
    assert contents == ["first"], (
        f"重订阅的 from-subscribe 完成帧不应转发（应只转发 first，实得 {contents}）"
    )
    assert outcome.response_metadata == {"m": "first"}, (
        f"重订阅不应改写已锁定元数据：{outcome.response_metadata}"
    )


# 位置 13（新，lead-ruling-5 第四节）：completed_status_event 大整数被静默改值。

def test_repro_completed_status_event_large_int_changed():
    """钉住详设第 13 章登记的传输面精度限制。

    最终入口判据：整数须能无损转为双精度（int(float(n)) == n），否则校验拒绝。
    本用例断言的是协议库结构体（protobuf double）把 9007199254740993 截成
    9007199254740992——这是底层序列化限制，不是本层校验规则。
    Java 侧 Gson 不丢精度，这是已登记的差异（详设 §13 限制表）。
    """
    from agent_runtime.adapters.a2a_wire import RESPONSE_METADATA_META_KEY
    from agent_runtime.adapters.inbound.a2a.chunk_mapper import completed_status_event

    # 检视员原输入：2^53+1（超过双精度整数范围）
    big = 9007199254740993  # 2**53 + 1
    ev = completed_status_event(
        task_id="t1", context_id="c1", answer="done",
        response_metadata={"id": big},
    )
    # 直接调 completed_status_event 不做承载检查（承载检查在 A2A 执行器发完成事件之前）：
    # 直接调 completed_status_event 不经 executor 的承载检查：
    # 大整数写入 protobuf Struct 后截断为双精度（已登记的传输面限制）
    from google.protobuf.json_format import MessageToDict
    d = MessageToDict(ev.metadata)
    actual = d.get(RESPONSE_METADATA_META_KEY, {}).get("id")
    assert actual == 9007199254740992.0, (
        f"大整数截断不符合已登记行为：{big} → {actual}"
    )


# 位置 14（新，lead-ruling-5 第四节）：completed_status_event 非字典映射被导出成字符串。

def test_repro_completed_status_event_non_dict_mapping_not_string():
    from collections import UserDict

    from google.protobuf.json_format import MessageToDict

    from agent_runtime.adapters.a2a_wire import RESPONSE_METADATA_META_KEY
    from agent_runtime.adapters.inbound.a2a.chunk_mapper import completed_status_event

    ev = completed_status_event(
        task_id="t1", context_id="c1", answer="done",
        response_metadata={"nested": UserDict({"value": 1})},
    )
    if ev.metadata:
        d = MessageToDict(ev.metadata)
        actual = d.get(RESPONSE_METADATA_META_KEY, {}).get("nested")
    else:
        actual = None
    # 红 = 被导成字符串（确认）；绿 = 按映射导出（驳回）。
    assert isinstance(actual, dict), (
        f"非字典映射被导出成字符串而非映射：{actual!r}"
    )


# ── W1 红绿证明：内层生成器 aclose 在消费方任务里收尾 ──────────────────────

def test_w1_aclosing_reset_ok_at_raise():
    """W1 红绿：6 处 aclosing 全包裹，抬出 ExecutionFailed 时 reset_ok=True。

    变异：把 stream_query→_relay 那处 (第 240 行) 的 aclosing 换成裸迭代，本用例转红。
    """

    class _State:
        done = 0
        reset_ok = None
        events = []

    _state = _State()
    _var = contextvars.ContextVar("_w1_tmp", default=None)

    class _Hooks:
        def __init__(self):
            self._tok = None

        @staticmethod
        def response_metadata(session, request):
            return _META

        def on_session_ready(self, session, request):
            self._tok = _var.set("request-A")
            _state.events.append("ready")

        def on_request_done(self, session, request):
            _state.done += 1
            try:
                _var.reset(self._tok)
                _state.reset_ok = True
                _state.events.append("done+reset-ok")
            except ValueError:
                _state.reset_ok = False
                _state.events.append("done+reset-fail")

    h = _handler([_OutputSchema("answer", {"output": "失败", "result_type": "error"})], provider=_Hooks())
    orch = ServeOrchestrator(h)
    req = ServeRequest.of_text("q", conversation_id="c")
    seen = {}

    async def go():
        try:
            await orch.query(req)
        except Exception as e:
            seen["exc"] = type(e).__name__
            seen["at_raise"] = list(_state.events)
            seen["var_at_raise"] = _var.get()
        await asyncio.sleep(0.05)
        seen["after_loop_turn"] = list(_state.events)

    asyncio.run(go())
    assert seen["at_raise"] == ["ready", "done+reset-ok"], seen


def test_repro_readside_protobuf_int_precision():
    """读侧大整数精度：经协议库解析入口，9007199254740993 在进入本侧代码前已变 9007199254740992.0。

    这是协议库解析层的限制，本侧代码无法恢复原值。
    推送回调路径（本侧自己读 JSON 字典）整数精确；流/GetTask 路径（经协议库）双精度。
    """

    # 协议库自己的解析入口：用 struct_pb2.Value 直接设 number_value
    # number_value 是 double，设入时截断
    from google.protobuf import struct_pb2
    val = struct_pb2.Value()
    val.number_value = 9007199254740993  # 设入时截断为 double
    # 读回：已是 9007199254740992.0
    assert val.number_value == 9007199254740992.0, (
        f"协议库 number_value 应为 9007199254740992.0，实得 {val.number_value}"
    )
    # 通用校验放行（int 不查无损）；A2A 承载拒绝
    from agent_runtime.domain.result import check_a2a_capacity, validate_response_metadata
    assert validate_response_metadata({"key": 9007199254740993})["key"] == 9007199254740993
    with pytest.raises(ValueError, match="双精度"):
        check_a2a_capacity({"key": 9007199254740993})


def test_f1_framework_error_sanitization_on_session_ready():
    """F1: on_session_ready 抛真实框架 ExecutionError，对外错误帧不含标记串。

    变异：handler.py 两处 `from None` 改回 `from exc` 即红。
    """

    marker = "INNER-ADDR-192-168-1-42-SECRET"

    class _Provider:
        @staticmethod
        def response_metadata(session, request):
            return {"k": "v"}

        def on_session_ready(self, session, request):
            raise ExecutionError(StatusCode.AGENT_TOOL_EXECUTION_ERROR, error_msg=marker)

    h = _handler(_ANSWER, provider=_Provider())
    orch = ServeOrchestrator(h)
    req = ServeRequest.of_text("q", conversation_id="c")

    async def go():
        frames = []
        async for c in orch.stream_query(req):
            frames.append(c)
        return frames

    frames = asyncio.run(go())
    errs = [c for c in frames if c.type == QueryChunk.TYPE_ERROR]
    text = " ".join(str((c.data or {}).get("message", "")) + str(c.content) for c in errs)
    assert errs, f"应有错误帧：{frames}"
    assert marker not in text, f"对外错误帧不应含内部标记串：{text}"


def test_f1_framework_error_sanitization_response_metadata():
    """F1: response_metadata 抛真实框架 ExecutionError，对外错误帧不含标记串。

    变异：handler.py 两处 `from None` 改回 `from exc` 即红。
    """

    marker = "INNER-ADDR-192-168-1-42-SECRET"

    class _Provider:
        @staticmethod
        def response_metadata(session, request):
            raise ExecutionError(StatusCode.AGENT_TOOL_EXECUTION_ERROR, error_msg=marker)

        def on_session_ready(self, session, request):
            pass

    h = _handler(_ANSWER, provider=_Provider())
    orch = ServeOrchestrator(h)
    req = ServeRequest.of_text("q", conversation_id="c")

    async def go():
        frames = []
        async for c in orch.stream_query(req):
            frames.append(c)
        return frames

    frames = asyncio.run(go())
    errs = [c for c in frames if c.type == QueryChunk.TYPE_ERROR]
    text = " ".join(str((c.data or {}).get("message", "")) + str(c.content) for c in errs)
    assert errs, f"应有错误帧：{frames}"
    assert marker not in text, f"对外错误帧不应含内部标记串：{text}"


# ── S1 同类清尾（full-review 20261019 较重项一）：member_caller 的 deepcopy 与 M2 同类 ──


def test_repro_completion_nested_readonly_mapping_keeps_body():
    """首完成帧元数据是嵌套只读映射（MappingProxyType）。

    复现：member_caller 用 `copy.deepcopy(dict(_meta))` 复制元数据，嵌套
    MappingProxyType 让 deepcopy 抛 TypeError，崩在 `status_text = chunk.content`
    之前，正文丢失却按已完成归类（实测 completed/空正文/空元数据）。修后：正文保留、
    嵌套归一成普通 dict。
    """
    from types import MappingProxyType

    completion = QueryChunk.of_completion("authoritative-answer")
    completion.data[REMOTE_RESPONSE_METADATA_FIELD] = {
        "trace": MappingProxyType({"hops": 2}),
    }
    outcome, _forwarded = _drive_member([completion])
    # 复现判据：嵌套只读映射不得吞掉正文，元数据应归一成普通 dict。
    # 红 = 正文被 deepcopy 崩溃吞掉（空）或元数据未归一；绿 = 正文保留 + 嵌套 dict。
    assert outcome.content == "authoritative-answer", (
        f"正文被元数据复制崩溃吞掉：{outcome.content!r}"
    )
    assert outcome.response_metadata == {"trace": {"hops": 2}}, (
        f"元数据未归一成普通 dict：{outcome.response_metadata!r}"
    )
    # 完成归类不变（仅「保正文」不够：正文在、归类翻失败同样无守护）。
    assert outcome.outcome == OUTCOME_COMPLETED, (
        f"应仍为完成归类（不是失败/取消）：{outcome.outcome!r}"
    )
    # 嵌套应是普通 dict（不是只读映射）：`isinstance(x, dict)` 对 MappingProxyType 为假，
    # 故能分辨 plain-copy（归一）与浅拷贝 dict(...)（嵌套仍是只读映射）。
    assert isinstance(outcome.response_metadata.get("trace"), dict), (
        f"嵌套应归一成普通 dict（不是只读映射）："
        f"{type(outcome.response_metadata.get('trace')).__name__}"
    )


def test_repro_completion_host_metadata_keys_raises_keeps_body():
    """首完成帧元数据是宿主映射、遍历它抛错（详设案例 57 同类，落点在成员调用处）。

    修后：复制包 try/except，宿主抛错时元数据按空、正文保留、完成归类不变。
    """
    from collections.abc import Mapping

    class _BadMeta(Mapping):
        def __iter__(self):
            raise RuntimeError("host __iter__ raised")

        def __getitem__(self, key):
            raise RuntimeError("host __getitem__ raised")

        def __len__(self):
            raise RuntimeError("host __len__ raised")

    completion = QueryChunk.of_completion("authoritative-answer")
    completion.data[REMOTE_RESPONSE_METADATA_FIELD] = _BadMeta()
    outcome, _forwarded = _drive_member([completion])
    # 复现判据：宿主遍历元数据抛错不得吞掉正文；元数据按空处理、完成归类不变。
    assert outcome.content == "authoritative-answer", (
        f"宿主元数据遍历异常吞掉正文：{outcome.content!r}"
    )
    assert outcome.response_metadata == {}, (
        f"宿主遍历异常时元数据应按空处理：{outcome.response_metadata!r}"
    )
    # 完成归类不变（仅「保正文」不够：正文在、归类翻失败同样无守护）。
    assert outcome.outcome == OUTCOME_COMPLETED, (
        f"应仍为完成归类（不是失败/取消）：{outcome.outcome!r}"
    )


def test_plain_copy_helper_cycle_and_depth_guard():
    """共用 plain-copy 助手的环守卫（S1）：自引用不 RecursionError、带环抛 ValueError。

    助手改公开（response_metadata_plain_copy）后，除访问器外还被 member_caller /
    remote_batch / a2a_wire / delegation 复用到未预校验的宿主/对端映射，需有环守卫。
    不设深度上限（2026-10-21 订正）：合规映射不论多深都原样复制，深层断言见相邻用例。
    """
    from agent_runtime.domain.result import response_metadata_plain_copy

    # 自引用映射：环检测抛 ValueError（带环的对象在 JSON 里不合法，显式失败）
    self_ref: dict = {}
    self_ref["self"] = self_ref
    with pytest.raises(ValueError, match="循环引用"):
        response_metadata_plain_copy(self_ref)
    # 200 层：不设深度上限，正常复制
    deep = {"v": 1}
    cursor = deep
    for _ in range(200):
        cursor = {"n": cursor}
    out = response_metadata_plain_copy(cursor)
    assert isinstance(out, dict)
