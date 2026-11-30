# coding: utf-8
# 判据按上游 ext-java 的同包语义组织：测试与被测件在 Java 侧同包，
# 读内部状态不构成受保护访问；fixture 参数同名是 pytest 的注入约定。
# pylint: disable=protected-access


"""补可干净覆盖的行为分支（远程 client 取消/任务捕获、工具中断路径、factory 构造）。

集成前沿(真 Agent+LLM 工具挂起)与抽象 raise 不在此硬凑覆盖。
"""
from __future__ import annotations

import asyncio

import pytest


def _run(coro):
    return asyncio.run(coro)


# ── RemoteAgentClient:task_id 捕获 + cancel + map task/message 分支（venv,a2a）─────
def test_remote_client_task_capture_cancel_and_ignored_payloads():
    pytest.importorskip("a2a")
    from a2a.types.a2a_pb2 import (
        TASK_STATE_WORKING,
        Message,
        StreamResponse,
        Task,
        TaskStatus,
        TaskStatusUpdateEvent,
    )

    from agent_runtime.adapters.outbound.remote.client import RemoteAgentClient
    from agent_runtime.domain.result import QueryChunk

    working = StreamResponse()
    working.status_update.CopyFrom(
        TaskStatusUpdateEvent(task_id="rt-1", status=TaskStatus(state=TASK_STATE_WORKING))
    )
    task_resp = StreamResponse()
    task_resp.task.CopyFrom(Task(id="rt-2"))
    msg_resp = StreamResponse()
    msg_resp.message.CopyFrom(Message(message_id="m1"))

    class _FakeClient:
        def __init__(self):
            self.cancelled_id = None

        @staticmethod
        async def send_message(req):
            for x in (working, task_resp, msg_resp):
                yield x

        async def cancel_task(self, req):
            self.cancelled_id = req.id

    fake = _FakeClient()
    client = RemoteAgentClient(fake)
    results = _run(_collect(client.stream("q")))
    # WORKING 与未落结局的任务对象不产结果帧（§5：不误报 completed）；消息即完成，照上游
    # `A2ARemoteAgentClient.handleOutcomeMessage`（待修清单 N92；此前钉的是消息也不产结果帧）。
    assert [(r.type, r.is_completion, r.content) for r in results] == [(QueryChunk.TYPE_CHUNK, True, "")]
    assert client.remote_task_id in ("rt-1", "rt-2")  # 捕获了远端 task id
    _run(client.cancel())
    assert fake.cancelled_id == client.remote_task_id  # 级联 CancelTask


def test_remote_client_cancel_noop_without_task_id():
    pytest.importorskip("a2a")
    from agent_runtime.adapters.outbound.remote.client import RemoteAgentClient

    class _FakeClient:
        def __init__(self):
            self.called = False

        async def cancel_task(self, req):
            self.called = True

    fake = _FakeClient()
    _run(RemoteAgentClient(fake).cancel())  # 无 task_id → 不发 CancelTask
    assert fake.called is False


async def _collect(agen):
    return [r async for r in agen]


# ── RemoteToolInvoker INTERRUPTED → session.interact 挂起（venv,openjiuwen）──────
def test_remote_tool_interrupt_suspends_via_session():
    pytest.importorskip("openjiuwen")
    import openjiuwen.core.session as s

    from agent_runtime.adapters.outbound.remote.remote_tool import RemoteToolInvoker
    from agent_runtime.domain.result import QueryChunk

    class _Coord:
        @staticmethod
        async def call(agent_id, query, *, context_id="", **_rail_kw):
            yield QueryChunk.of_interrupt(content="远端需验证码")
            yield QueryChunk.of_final_answer("续跑后完成")

    class _FakeSession:
        def __init__(self):
            self.prompted = None

        async def interact(self, prompt):
            self.prompted = prompt
            return "6217"

    fake = _FakeSession()
    token = s._current_session.set(fake)
    try:
        out = _run(RemoteToolInvoker("planner", _Coord()).invoke("q"))
    finally:
        s._current_session.reset(token)
    assert fake.prompted == "远端需验证码"  # 远端中断→挂起本地 Agent+投影提示
    assert out == "续跑后完成"


# ── ClientToolInvoker 无 session → unavailable（venv）──────────────────────────
def test_client_tool_no_session_returns_unavailable():
    pytest.importorskip("openjiuwen")
    import openjiuwen.core.session as s

    from agent_runtime.adapters.outbound.agentcore.client_tool import ClientToolInvoker

    token = s._current_session.set(None)  # 无当前会话
    try:
        out = _run(ClientToolInvoker("read_file").invoke(query="x"))
    finally:
        s._current_session.reset(token)
    assert out == "[unavailable]"


# ── factory 构造分支（venv,redis）────────────────────────────────────────────
def test_factory_constructs_standalone_and_cluster_and_errors():
    pytest.importorskip("redis")
    from agent_runtime.adapters.outbound.cache_redis.cluster import ClusterRuntimeRedisClient
    from agent_runtime.adapters.outbound.cache_redis.factory import (
        CacheConfig,
        ClusterConfig,
        build_cache_store,
    )
    from agent_runtime.adapters.outbound.cache_redis.standalone import StandaloneRuntimeRedisClient

    # standalone：client=None → 构造 redis.asyncio.Redis（不连接，仅构造）
    assert isinstance(build_cache_store(CacheConfig()).delegate, StandaloneRuntimeRedisClient)
    # cluster：构造 RedisCluster（startup_nodes）
    cfg = CacheConfig(endpoint_type="cluster", cluster=ClusterConfig(nodes=["h1:6379", "h2:6379"]))
    assert isinstance(build_cache_store(cfg).delegate, ClusterRuntimeRedisClient)
    # cluster 空 nodes → 可诊断错误
    with pytest.raises(ValueError):
        build_cache_store(CacheConfig(endpoint_type="cluster", cluster=ClusterConfig(nodes=[])))
    # 未知 endpoint_type → 可诊断错误（不静默退回）
    with pytest.raises(ValueError):
        build_cache_store(CacheConfig(endpoint_type="mystery"))


# ── 快而有价值的行为分支补覆盖 ──────────────────────────────────────────────
def test_chunk_mapper_canceled_and_nonterminal():
    pytest.importorskip("a2a")
    from a2a.types.a2a_pb2 import TASK_STATE_CANCELED

    from agent_runtime.adapters.inbound.a2a.chunk_mapper import (
        canceled_status_event,
        result_to_status_event,
    )
    from agent_runtime.domain.result import QueryChunk

    ev = canceled_status_event(task_id="t", context_id="c")
    assert ev.status.state == TASK_STATE_CANCELED
    # 非终态 kind（OUTPUT）→ 无状态事件
    assert result_to_status_event(QueryChunk.of_event("x"), task_id="t", context_id="c") is None


def test_continuation_can_continue():
    from agent_runtime.domain.task.state_machine import TaskState
    from agent_runtime.domain.waiting.continuation import can_continue

    assert can_continue(TaskState.INPUT_REQUIRED) is True
    assert can_continue(TaskState.WORKING) is False
    assert can_continue(TaskState.AUTH_REQUIRED) is False


def test_tools_skill_without_id_still_contributes_description():
    from agent_runtime.adapters.outbound.remote.directory import RemoteAgentEntry
    from agent_runtime.adapters.outbound.remote.tools import card_to_tool

    # 一个 Card 一个工具后：工具名来自 Card，skill 只贡献描述，故缺 id 不再被整条丢弃
    entry = RemoteAgentEntry(agent_id="x", url="u", skills=[{"description": "无标识"}, {"id": "ok"}])
    tool = card_to_tool(entry)
    assert tool["name"] == "x"
    assert "无标识" in tool["description"]


def test_standalone_set_with_ttl():
    pytest.importorskip("redis")
    fakeredis = pytest.importorskip("fakeredis")
    import fakeredis.aioredis

    from agent_runtime.adapters.outbound.cache_redis.standalone import StandaloneRuntimeRedisClient

    async def run():
        client = fakeredis.aioredis.FakeRedis()
        s = StandaloneRuntimeRedisClient(client)
        await s.set("k", b"v", ttl_s=120)
        return await client.pttl("k")

    assert 0 < _run(run()) <= 120_000


def test_webhook_non_terminal_event_no_post():
    pytest.importorskip("a2a")
    from a2a.types.a2a_pb2 import TASK_STATE_WORKING, TaskStatus, TaskStatusUpdateEvent

    from agent_runtime.adapters.inbound.a2a.webhook import TrustedWebhookSender, WebhookSettings

    class _Http:
        def __init__(self):
            self.calls = 0

        async def post(self, *a, **k):
            self.calls += 1

    http = _Http()
    sender = TrustedWebhookSender(http, None, settings=WebhookSettings(enabled=True))
    working = TaskStatusUpdateEvent(task_id="t", status=TaskStatus(state=TASK_STATE_WORKING))
    _run(sender.send_notification("t", working))  # 非终态 → 不投递
    assert http.calls == 0


def test_completed_status_carries_answer_text():
    # 部署级 A2A 往返暴露：COMPLETED 终答(completed_output)必须随终态上线，否则 client 丢答案。
    pytest.importorskip("a2a")
    from agent_runtime.adapters.inbound.a2a.chunk_mapper import (
        completed_status_event,
        result_to_status_event,
    )
    from agent_runtime.domain.result import QueryChunk

    # 完成=流正常结束（002 §2.4）：终答内容帧不产 status（返 None，走 artifact）
    assert result_to_status_event(
        QueryChunk.of_final_answer("余额为 6312.58 元"), task_id="t", context_id="c"
    ) is None
    # 终态由 executor 在流结束后补，且**终答随终态上线**（否则 client 丢答案）
    ev = completed_status_event(task_id="t", context_id="c", answer="余额为 6312.58 元")
    assert ev.status.message.parts[0].text == "余额为 6312.58 元"
    # 空答不塞 message（保持纯状态帧）
    ev0 = completed_status_event(task_id="t", context_id="c", answer="")
    assert not ev0.status.message.parts


def test_remote_request_sets_user_role():
    # 部署级 A2A 往返暴露：出站消息缺 ROLE_USER 被真实服务端校验拒（InvalidParams）。
    pytest.importorskip("a2a")
    from a2a.types.a2a_pb2 import Role

    from agent_runtime.adapters.outbound.remote.client import RemoteAgentClient

    req = RemoteAgentClient._build_request("查余额", "ctx-1", {})
    assert req.message.role == Role.ROLE_USER
    assert req.message.parts[0].text == "查余额"


def test_handler_start_forwards_to_runner():
    class _Runner:
        def __init__(self):
            self.started = False

        async def start(self):
            self.started = True

    from agent_runtime.adapters.outbound.agentcore.handler import ReActAgentHandler

    r = _Runner()
    _run(ReActAgentHandler("x", r).start())
    assert r.started is True
