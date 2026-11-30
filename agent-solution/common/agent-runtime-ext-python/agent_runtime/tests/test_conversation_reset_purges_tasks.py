# coding: utf-8
"""会话重置清掉会话名下的 Task（agent-runtime-java #129 在 Python 上的判定；照上游 2f141994）。

判据分三层：清理件本身（翻页、去重、影子推导、失败语义）、编排器的次序与未注入形态、装配与端到端后果。
期望值来自独立来源：上游 `collectResetTaskIds` 的文字规则与详设 `Feat-Func-004` §3.6，不从被测实现推。
"""
from __future__ import annotations

import asyncio
from types import SimpleNamespace
from typing import Any

import pytest

pytest.importorskip("a2a")
from a2a.auth.user import User  # noqa: E402
from a2a.server.context import ServerCallContext  # noqa: E402
from a2a.server.tasks import InMemoryTaskStore  # noqa: E402
from a2a.types.a2a_pb2 import (  # noqa: E402
    TASK_STATE_COMPLETED,
    TASK_STATE_INPUT_REQUIRED,
    ListTasksResponse,
    Task,
    TaskStatus,
)

from agent_runtime.adapters.call_context import system_call_context  # noqa: E402
from agent_runtime.adapters.inbound.a2a.conversation_cleanup import (
    TaskStoreConversationCleanup,  # noqa: E402
)
from agent_runtime.adapters.shadow import shadow_task_id  # noqa: E402
from agent_runtime.application.serve import ServeOrchestrator  # noqa: E402
from agent_runtime.ports.conversation_cleanup import (  # noqa: E402
    ConversationTaskCleanup,
    ConversationTaskCleanupError,
)
from agent_runtime.tests.doubles import ConformingHandler  # noqa: E402

CONV = "conv-reset"
OTHER = "conv-other"
AGENT = "local-agent"


def _task(task_id: str, context_id: str = CONV, state: Any = TASK_STATE_COMPLETED) -> Task:
    return Task(id=task_id, context_id=context_id, status=TaskStatus(state=state))


def _shadow_of(parent_id: str) -> Task:
    """影子 Task 的真实形态：只设标识、会话标识为空（`batch_runner._new_shadow`）。"""
    return Task(id=shadow_task_id(parent_task_id=parent_id, agent_id=AGENT))


async def _seed(store: Any, count: int) -> "list[str]":
    ctx = system_call_context()
    ids = [f"t-{i}" for i in range(count)]
    for task_id in ids:
        await store.save(_task(task_id), ctx)
    await store.save(_task("parent-1", state=TASK_STATE_INPUT_REQUIRED), ctx)
    await store.save(_shadow_of("parent-1"), ctx)
    await store.save(_task("other-1", context_id=OTHER), ctx)
    return ids + ["parent-1", shadow_task_id(parent_task_id="parent-1", agent_id=AGENT)]


async def _get(store: Any, task_id: str) -> Any:
    return await store.get(task_id, system_call_context())


# ───────────── 清理件：真实存储 ─────────────

@pytest.mark.parametrize("count", [0, 49, 50, 51, 101], ids=["0", "P-1", "P", "P+1", "2P+1"])
def test_inmemory_store_all_conversation_tasks_gone_including_shadow(count: int) -> None:
    """内存档：任务数跨过默认页大小 50 的各取值，重置后每个标识 get 都为空，对照会话完好。翻页循环只有本档能走到。"""
    async def run() -> None:
        store = InMemoryTaskStore()
        ids = await _seed(store, count)
        cleanup = TaskStoreConversationCleanup(store, local_agent_id=AGENT)
        deleted = await cleanup.purge_conversation_tasks(CONV)
        assert deleted == len(ids), (deleted, len(ids))
        for task_id in ids:
            assert await _get(store, task_id) is None, task_id
        assert (await _get(store, "other-1")) is not None
        assert await cleanup.purge_conversation_tasks(CONV) == 0, "重复重置：0 条、不报错"
    asyncio.run(run())


@pytest.mark.parametrize("count", [0, 51, 101], ids=["0", "P+1", "2P+1"])
def test_redis_store_tasks_and_context_index_gone(count: int) -> None:
    """Redis 档（fakeredis）：Task 与会话索引键 `a2a:task-context:v2:*` 一并消失，只剩对照会话的键。"""
    fakeredis = pytest.importorskip("fakeredis")
    import fakeredis.aioredis  # noqa: PLC0415

    from agent_runtime.adapters.inbound.a2a.task_store import RedisTaskStore  # noqa: PLC0415
    from agent_runtime.adapters.outbound.cache_redis.standalone import (
        StandaloneRuntimeRedisClient,  # noqa: PLC0415
    )

    async def run() -> None:
        client = fakeredis.aioredis.FakeRedis()
        store = RedisTaskStore(StandaloneRuntimeRedisClient(client))
        ids = await _seed(store, count)
        deleted = await TaskStoreConversationCleanup(store, local_agent_id=AGENT).purge_conversation_tasks(CONV)
        assert deleted == len(ids)
        for task_id in ids:
            assert await _get(store, task_id) is None, task_id
        assert (await _get(store, "other-1")) is not None
        # 前缀下还有索引就绪标志 `…:ready`，它不是索引项
        index_keys = [k async for k in client.scan_iter(match="a2a:task-context:v2:*") if not k.endswith(b":ready")]
        assert len(index_keys) == 1, index_keys
        assert index_keys[0].decode().endswith(":other-1"), index_keys
    asyncio.run(run())


# ───────────── 清理件：脚本化存储（次序与失败语义） ─────────────

class _ScriptedStore:
    """按脚本逐页返回；记录 list 与 delete 的调用次序。"""

    def __init__(self, pages: "list[Any]", *, delete_fail_on: "str | None" = None) -> None:
        self._pages = list(pages)
        self.calls: list[str] = []
        self.tokens: list[str] = []
        self._delete_fail_on = delete_fail_on
        #: 影子推导要先 `get`：这里登记哪些推出来的影子「存在」。
        self.existing: set[str] = set()

    async def list(self, request: Any, context: Any) -> Any:
        self.calls.append("list")
        self.tokens.append(request.page_token)
        page = self._pages.pop(0)
        if isinstance(page, Exception):
            raise page
        return page

    async def get(self, task_id: str, context: Any) -> Any:
        self.calls.append(f"get:{task_id}")
        return _task(task_id) if task_id in self.existing else None

    async def delete(self, task_id: str, context: Any) -> None:
        if task_id == self._delete_fail_on:
            raise RuntimeError("delete boom")
        self.calls.append(f"delete:{task_id}")


def _page(ids: "list[str] | None", next_token: str = "") -> Any:
    if ids is None:
        # protobuf 的 repeated 字段不会是 None：这一形态只会来自自定义存储，用普通对象模拟
        return SimpleNamespace(tasks=None, next_page_token=next_token)
    return ListTasksResponse(tasks=[_task(i) for i in ids], next_page_token=next_token)


def _purge(store: Any) -> int:
    return asyncio.run(TaskStoreConversationCleanup(store, local_agent_id=AGENT).purge_conversation_tasks(CONV))


def test_collects_every_page_before_deleting_and_dedups() -> None:
    """三页：父 Task；空页带标记；父 Task 加影子。list 三次都在任何 delete 之前，delete 恰两次。"""
    shadow = shadow_task_id(parent_task_id="parent-1", agent_id=AGENT)
    store = _ScriptedStore([_page(["parent-1"], "p2"), _page([], "p3"), _page(["parent-1", shadow])])
    assert _purge(store) == 2
    assert store.calls == ["list", "list", "list", f"delete:{shadow}", "delete:parent-1"], store.calls
    assert store.tokens == ["", "p2", "p3"]


def test_shadow_without_context_id_is_found_by_derivation_only_when_it_exists() -> None:
    """影子 Task 不带会话标识、列举不到：按父 Task 推出标识，`get` 到才删；推不到的父 Task 不空删。"""
    shadow = shadow_task_id(parent_task_id="parent-1", agent_id=AGENT)
    store = _ScriptedStore([_page(["parent-1", "lonely"])])
    store.existing = {shadow}
    assert _purge(store) == 3  # 两个父 Task 加一个存在的影子
    assert store.calls == [
        "list", f"get:{shadow}", f"get:{shadow_task_id(parent_task_id='lonely', agent_id=AGENT)}",
        f"delete:{shadow}", "delete:parent-1", "delete:lonely",
    ], store.calls


def test_shadow_is_deleted_before_its_parent_so_a_failed_shadow_delete_can_be_retried() -> None:
    """影子只能由父 Task 推出：第一次重置删影子失败时父 Task 必须还在，第二次重置才能再推出影子并删掉。

    反例（镜像检视 2026-10-30）：先删父后删影子，影子删除失败后父已不在，后续重置列举不到父、推不出影子，
    却返回成功，影子永久残留。
    """
    shadow = shadow_task_id(parent_task_id="parent-1", agent_id=AGENT)

    class _FailShadowOnce(_ScriptedStore):
        def __init__(self) -> None:
            super().__init__([])
            self.present: set[str] = {"parent-1", shadow}
            self.failed_once = False

        async def list(self, request: Any, context: Any) -> Any:
            self.calls.append("list")
            return _page([t for t in ("parent-1",) if t in self.present])

        async def get(self, task_id: str, context: Any) -> Any:
            return _task(task_id) if task_id in self.present else None

        async def delete(self, task_id: str, context: Any) -> None:
            if task_id == shadow and not self.failed_once:
                self.failed_once = True
                raise ConnectionError("redis gone")
            self.calls.append(f"delete:{task_id}")
            self.present.discard(task_id)

    store = _FailShadowOnce()
    with pytest.raises(ConversationTaskCleanupError, match=f"删除 Task {shadow} 失败"):
        _purge(store)
    assert store.present == {"parent-1", shadow}, "影子删除失败时父 Task 不得已被删掉"
    assert _purge(store) == 2
    assert store.present == set(), store.present
    assert store.calls == ["list", "list", f"delete:{shadow}", "delete:parent-1"], store.calls


@pytest.mark.parametrize("token", ["", "  "], ids=["empty", "blank"])
def test_blank_next_token_ends_paging(token: str) -> None:
    store = _ScriptedStore([_page(["a"], token)])
    assert _purge(store) == 1
    assert store.calls.count("list") == 1


def test_repeated_page_token_raises_and_deletes_nothing() -> None:
    store = _ScriptedStore([_page(["a"], "p2"), _page(["b"], "p2"), _page(["c"], "p2")])
    with pytest.raises(ConversationTaskCleanupError, match="重复返回同一页标记"):
        _purge(store)
    assert not [c for c in store.calls if c.startswith("delete")]


def test_later_page_failure_propagates_and_deletes_nothing() -> None:
    store = _ScriptedStore([_page(["a"], "p2"), RuntimeError("page 2 boom")])
    with pytest.raises(ConversationTaskCleanupError, match="按会话列举 Task 失败") as info:
        _purge(store)
    assert isinstance(info.value.__cause__, RuntimeError)
    assert not [c for c in store.calls if c.startswith("delete")]


@pytest.mark.parametrize("pages", [[None], [_page(None)], [_page([""])]], ids=["page-none", "tasks-none", "empty-id"])
def test_malformed_page_raises_and_deletes_nothing(pages: "list[Any]") -> None:
    store = _ScriptedStore(pages)
    with pytest.raises(ConversationTaskCleanupError):
        _purge(store)
    assert not [c for c in store.calls if c.startswith("delete")]


def test_delete_failure_propagates_and_stops() -> None:
    store = _ScriptedStore([_page(["a", "b"])], delete_fail_on="a")
    with pytest.raises(ConversationTaskCleanupError, match="删除 Task a 失败"):
        _purge(store)
    assert "delete:b" not in store.calls


def test_store_that_cannot_list_by_conversation_warns_and_deletes_nothing(caplog: pytest.LogCaptureFixture) -> None:
    """数据库档声明不能按会话列举：不静默报成功——告警、返回 0、不调 list 不调 delete。"""
    class _NoList(_ScriptedStore):
        LISTS_CONVERSATION_TASKS = False

    store = _NoList([_page(["a"])])
    with caplog.at_level("WARNING"):
        assert _purge(store) == 0
    assert store.calls == []
    assert any("不支持按会话列举" in r.getMessage() for r in caplog.records)


def test_db_task_store_declares_it_cannot_list_by_conversation() -> None:
    from agent_runtime.adapters.inbound.a2a.task_store_db import DbTaskStore  # noqa: PLC0415

    assert DbTaskStore.LISTS_CONVERSATION_TASKS is False


# ───────────── 编排器 ─────────────

class _Cleanup:
    def __init__(self, fail: bool = False) -> None:
        self.calls: list[str] = []
        self._fail = fail

    async def purge_conversation_tasks(self, conversation_id: str, *, call_context: Any = None) -> int:
        self.calls.append(conversation_id)
        if self._fail:
            raise ConversationTaskCleanupError("purge boom")
        return 3


class _OrderHandler(ConformingHandler):
    def __init__(self, order: "list[str]") -> None:
        super().__init__()
        self._order = order

    async def clear_session(self, conversation_id: str) -> None:
        self._order.append("clear_session")
        await super().clear_session(conversation_id)


def test_reset_runs_cancel_clear_then_purge_in_java_order() -> None:
    order: list[str] = []
    cleanup = _Cleanup()
    orig = cleanup.purge_conversation_tasks

    async def _purge_recording(conversation_id: str, *, call_context: Any = None) -> int:
        order.append("purge")
        return await orig(conversation_id, call_context=call_context)

    cleanup.purge_conversation_tasks = _purge_recording  # type: ignore[method-assign]
    assert isinstance(cleanup, ConversationTaskCleanup)
    orch = ServeOrchestrator(_OrderHandler(order), conversation_cleanup=cleanup)
    asyncio.run(orch.reset_conversation(CONV))
    assert order == ["clear_session", "purge"], order
    assert cleanup.calls == [CONV]


def test_reset_without_cleanup_keeps_previous_behavior() -> None:
    handler = ConformingHandler()
    orch = ServeOrchestrator(handler)
    assert orch.conversation_cleanup is None
    asyncio.run(orch.reset_conversation(CONV))
    assert f"clear_session:{CONV}" in handler.calls


def test_reset_propagates_cleanup_failure_instead_of_reporting_success() -> None:
    orch = ServeOrchestrator(ConformingHandler(), conversation_cleanup=_Cleanup(fail=True))
    with pytest.raises(ConversationTaskCleanupError, match="purge boom"):
        asyncio.run(orch.reset_conversation(CONV))


# ───────────── 装配与端到端后果 ─────────────

def test_assembled_orchestrator_cleanup_holds_the_raw_store_shared_with_batch_runner() -> None:
    """装配产出的编排器所持清理件，拿的是实例的原始任务存储（不是对外视图）。"""
    from agent_runtime.adapters.inbound.a2a.shadow_filter import (
        OutwardTaskStoreView,  # noqa: PLC0415
    )
    from agent_runtime.bootstrap.a2a_app import create_a2a_app  # noqa: PLC0415

    app = create_a2a_app(ConformingHandler(), name="x", description="d", version="1")
    cleanup = app.state.orchestrator.conversation_cleanup
    assert isinstance(cleanup, TaskStoreConversationCleanup)
    assert cleanup.store is app.state.task_store
    assert not isinstance(cleanup.store, OutwardTaskStoreView)


def test_after_reset_rest_binding_no_longer_judges_the_conversation_continuable() -> None:
    """端到端后果：重置前 REST 绑定件判该会话可续接；重置后判不可续接（None）。"""
    from agent_runtime.adapters.inbound.rest.task_binding import RestTaskBinding  # noqa: PLC0415
    from agent_runtime.bootstrap.a2a_app import create_a2a_app  # noqa: PLC0415

    async def run() -> None:
        app = create_a2a_app(ConformingHandler(), name="x", description="d", version="1")
        store = app.state.task_store
        await store.save(_task("parent-1", state=TASK_STATE_INPUT_REQUIRED), system_call_context())
        binding = RestTaskBinding(store)
        assert await binding.recovery_point(CONV) is not None, "前提：重置前可续接"
        await app.state.orchestrator.reset_conversation(CONV)
        assert await RestTaskBinding(store).recovery_point(CONV) is None
        assert await store.get("parent-1", system_call_context()) is None
    asyncio.run(run())


def test_cleanup_resolves_local_agent_id_the_same_way_as_the_shadow_writer() -> None:
    """处理器身份为空串时影子键是 `shadow::<父>`：清理件须按编排器同一规则解析身份，重置后影子不残留。"""
    from agent_runtime.bootstrap.a2a_app import create_a2a_app  # noqa: PLC0415

    class _BlankIdHandler(ConformingHandler):
        agent_id = ""

    async def run() -> None:
        app = create_a2a_app(_BlankIdHandler(), name="svc", description="d", version="1")
        store, orchestrator = app.state.task_store, app.state.orchestrator
        assert orchestrator.local_agent_id == ""
        ctx = system_call_context()
        await store.save(_task("parent-1", state=TASK_STATE_INPUT_REQUIRED), ctx)
        shadow = shadow_task_id(parent_task_id="parent-1", agent_id="")
        await store.save(Task(id=shadow), ctx)
        await orchestrator.reset_conversation(CONV)
        assert await store.get(shadow, ctx) is None, "空身份下影子应按同一规则推出并删除"
        assert await store.get("parent-1", ctx) is None

    asyncio.run(run())


# ───────────── 认证属主分区（!996 Committer 复现） ─────────────

class _NamedUser(User):
    """已认证用户：协议库内存存储按 `user_name` 分属主分区（`a2a/server/owner_resolver.py` 的 `resolve_user_scope`）。"""

    def __init__(self, name: str) -> None:
        self._name = name

    @property
    def is_authenticated(self) -> bool:
        return True

    @property
    def user_name(self) -> str:
        return self._name


def _alice() -> ServerCallContext:
    return ServerCallContext(user=_NamedUser("alice"))


async def _seed_alice(store: Any) -> None:
    await store.save(_task("t-auth", state=TASK_STATE_INPUT_REQUIRED), _alice())
    await store.save(_shadow_of("t-auth"), _alice())


def test_purge_with_the_request_context_clears_the_authenticated_owner_partition() -> None:
    """Committer 复现：认证属主 alice 写入的 Task，按 alice 的上下文清理后按 alice 的上下文读不到（父与影子）。"""

    async def run() -> None:
        store = InMemoryTaskStore()
        await _seed_alice(store)
        cleanup = TaskStoreConversationCleanup(store, local_agent_id=AGENT)
        assert await cleanup.purge_conversation_tasks(CONV, call_context=_alice()) == 2
        assert await store.get("t-auth", _alice()) is None
        assert await store.get(shadow_task_id(parent_task_id="t-auth", agent_id=AGENT), _alice()) is None

    asyncio.run(run())


def test_reset_conversation_hands_the_request_context_to_the_assembled_cleanup() -> None:
    """装配产出的编排器：`reset_conversation(call_context=alice)` 清掉 alice 分区里该会话的 Task。"""
    from agent_runtime.bootstrap.a2a_app import create_a2a_app  # noqa: PLC0415

    async def run() -> None:
        app = create_a2a_app(ConformingHandler(), name="x", description="d", version="1")
        store = app.state.task_store
        await store.save(_task("t-auth", state=TASK_STATE_INPUT_REQUIRED), _alice())
        await app.state.orchestrator.reset_conversation(CONV, call_context=_alice())
        assert await store.get("t-auth", _alice()) is None

    asyncio.run(run())


def test_default_context_that_lists_nothing_warns_instead_of_passing_silently(caplog: pytest.LogCaptureFixture) -> None:
    """漏传上下文（认证宿主的典型错误）：默认分区里列到 0 条，记告警；alice 的 Task 仍在，返回 0 不代表已清理。"""

    async def run() -> int:
        store = InMemoryTaskStore()
        await _seed_alice(store)
        cleanup = TaskStoreConversationCleanup(store, local_agent_id=AGENT)
        purged = await cleanup.purge_conversation_tasks(CONV)
        assert await store.get("t-auth", _alice()) is not None
        return purged

    with caplog.at_level("WARNING"):
        assert asyncio.run(run()) == 0
    assert any("未传调用上下文" in r.getMessage() for r in caplog.records)
