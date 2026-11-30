"""评审回归：正常入口自动恢复、执行记录跨轮/并发隔离、Session 状态串行化、受信工作区消费。

覆盖 PR 评审确认的 Major 复现场景：

- 重启后不显式调用 ``restore_session``，直接经生产入口（/query、A2A）调用，
  持久化 Session 状态必须自动恢复而不是被空状态覆盖；
- 断连取消后的同 Session 后续调用、同 Session 并发调用，各自使用全新
  执行记录，不复用上一轮的 stopped_by_cancel/completed；
- 同 Session 并发调用的"装载+修改+持久化"按 Session 粒度串行：可控反序
  存储下持久化状态不倒退，重启后仍恢复最终状态；
- clear_session 竞态（慢 load/delete 精确交错）：清理通知与请求状态写入共用
  同一 Session 临界区，代际在临界区同步段（任何可等待 I/O 之前）推进；
  清理持锁暂停在 load 时 artifact 保存被挡在临界区外，放行后写入因代际
  复检失败被丢弃（dropped_after_session_clear），内存与持久化一致为空、
  绝不复活；清理后新请求正常开始新 Session；
- 会话工作区消费 Runtime FEAT-002 契约：调用方（WebUI 后端）随请求提供
  预先创建的受信工作区，Agent 原样使用（产物写入实际 W，不是
  ``<config.workspace_root>/<session_id>``）；缺失、不存在或消息侧携带的
  工作区覆盖一律显式拒绝，Agent 不创建用户工作区。
"""

from __future__ import annotations

import asyncio
import json

import pytest

from deployment.context.adapter import TrustedContextError
from orchestrator.agent import SHELL_PROGRESS_PATH
from orchestrator.assembly import assemble
from tests.orchestrator.conftest import RunningAssembly, post_query, user_turns


async def test_restart_then_query_recovers_session(deployment_config, injected_credentials, workspace_factory):
    """重启后直接调用 /query：自动恢复持久化 Session，用户轮次延续而非归零。"""
    workspace = workspace_factory("w-revive")
    first = await assemble(deployment_config)
    async with RunningAssembly(first) as running:
        chunks = await post_query(running.app_base, "bs-revive", "第一轮", workspace=workspace)
    assert chunks[-1]["stopped_by_disconnect"] is False

    # 模拟进程重启：同一部署配置全新装配（新实例、新存储连接、同一持久化目录）
    second = await assemble(deployment_config)
    assert second.instance.instance_token != first.instance.instance_token
    assert "bs-revive" not in second.instance.sessions

    # 不显式调用 restore_session，直接走生产 /query 入口
    async with RunningAssembly(second) as running:
        chunks = await post_query(running.app_base, "bs-revive", "第二轮", workspace=workspace)
    assert chunks[-1]["stopped_by_disconnect"] is False
    state = second.instance.sessions["bs-revive"]
    assert user_turns(state) == 2, "重启后 /query 未恢复持久化状态，会话轮次被重置"
    assert state.history[-2].content == "第二轮"
    assert state.user_goal == "第一轮", "首轮建立的用户目标必须在恢复后保留"
    persisted = await second.state_store.load("bs-revive")
    assert user_turns(persisted) == 2


async def test_restart_then_a2a_recovers_session(deployment_config, injected_credentials, workspace_factory):
    """重启后直接调用 A2A 入口：同样自动恢复持久化 Session。"""
    workspace = workspace_factory("w-revive-a2a")
    first = await assemble(deployment_config)
    result = await first.instance.a2a_invoke(
        {
            "query": "第一轮",
            "task_id": "t-revive-1",
            "sessionId": "bs-revive-a2a",
            "workspace_root": str(workspace),
        }
    )
    assert result.sessionId == "bs-revive-a2a"

    second = await assemble(deployment_config)
    assert "bs-revive-a2a" not in second.instance.sessions

    # 不显式调用 restore_session，直接走生产 A2A invoke 入口
    result = await second.instance.a2a_invoke(
        {
            "query": "第二轮",
            "task_id": "t-revive-2",
            "sessionId": "bs-revive-a2a",
            "workspace_root": str(workspace),
        }
    )
    assert result.sessionId == "bs-revive-a2a"
    state = second.instance.sessions["bs-revive-a2a"]
    assert user_turns(state) == 2, "重启后 A2A 未恢复持久化状态，会话轮次被重置"
    persisted = await second.state_store.load("bs-revive-a2a")
    assert user_turns(persisted) == 2


async def test_cancel_then_same_session_continues_clean(deployment_config, injected_credentials, workspace_factory):
    """断连取消后同 Session 继续调用：新执行不复用上一轮的 stopped 标记。"""
    workspace = workspace_factory("w-cancel-continue")
    assembly = await assemble(
        deployment_config,
        instance_overrides={"execution_steps": 2, "step_delay_seconds": 0.0},
    )
    instance = assembly.instance
    session_id = "bs-cancel-continue"

    # 第一轮：已置位的取消事件（断连），执行被停止
    cancelled = asyncio.Event()
    cancelled.set()
    first = await _consume_query(instance, session_id, "被取消的一轮", workspace, cancel_event=cancelled)
    assert first[-1]["stopped_by_disconnect"] is True

    # 第二轮：全新未取消事件且实际跑完，不得复用上一轮的 stopped 记录
    second = await _consume_query(instance, session_id, "正常跑完的一轮", workspace)
    assert second[-1]["stopped_by_disconnect"] is False
    assert "已装配并就绪" in second[-1]["text"]

    records = instance.executions_for_session(session_id)
    assert len(records) == 2, "每次调用必须建立独立的执行记录"
    assert any(r["stopped_by_cancel"] and not r["completed"] for r in records)
    assert any(r["completed"] and not r["stopped_by_cancel"] for r in records)
    assert user_turns(instance.sessions[session_id]) == 2


async def test_concurrent_same_session_executions_isolated(deployment_config, injected_credentials, workspace_factory):
    """同 Session 并发调用：各自独立执行记录，不共享、不互相污染。"""
    workspace = workspace_factory("w-concurrent")
    assembly = await assemble(
        deployment_config,
        instance_overrides={"execution_steps": 3, "step_delay_seconds": 0.02},
    )
    instance = assembly.instance
    session_id = "bs-concurrent"

    async def run(text: str) -> list[dict]:
        return await _consume_query(instance, session_id, text, workspace)

    first, second = await asyncio.gather(run("并发甲"), run("并发乙"))
    assert first[-1]["stopped_by_disconnect"] is False
    assert second[-1]["stopped_by_disconnect"] is False

    records = instance.executions_for_session(session_id)
    assert len(records) == 2, "并发调用必须各自建立独立执行记录"
    assert len({id(record) for record in records}) == 2
    assert all(r["completed"] and not r["stopped_by_cancel"] for r in records)


class OutOfOrderStore:
    """可控反序存储：同 Session 并发下的第一轮写入被刻意延迟到第二轮到达之后。

    复现评审确认的持久化倒退：旧实现中两个并发调用分别以过期副本并发
    save，先完成的生效、后完成的过期副本把持久化状态写回旧值。
    """

    def __init__(self, inner, instance) -> None:
        self._inner = inner
        self._instance = instance
        self._calls = 0

    async def save(self, session_id, state) -> None:
        self._calls += 1
        if self._calls == 1:
            # 挂起第一轮写入，直到同 Session 第二轮调用已到达业务实例；
            # 额外留出窗口，使未串行化的实现里第二轮写入先落盘。
            for _ in range(2000):
                if len(self._instance.probe_log) >= 2:
                    break
                await asyncio.sleep(0.005)
            await asyncio.sleep(0.05)
        return await self._inner.save(session_id, state)

    async def load(self, session_id):
        return await self._inner.load(session_id)

    async def ping(self) -> None:
        await self._inner.ping()

    async def delete(self, session_id) -> None:
        await self._inner.delete(session_id)


async def test_concurrent_out_of_order_saves_do_not_regress(deployment_config, injected_credentials, workspace_factory):
    """同 Session 并发修改+持久化按 Session 粒度串行：反序完成也不倒退。

    预置一轮后并发两轮：旧实现下内存 3 轮而最终持久化被过期副本写回
    2 轮；串行化后最终持久化必须是 3 轮（user 消息计数），且重启后仍恢复。
    """
    workspace = workspace_factory("w-out-of-order")
    assembly = await assemble(deployment_config)
    instance = assembly.instance
    session_id = "bs-out-of-order"

    # 预置第一轮（含产物记录），使后续每轮的产物引用不再重复追加。
    async for _msg, _last in instance.handle_query(
        [{"role": "user", "content": "预置"}],
        session_id,
        asyncio.Event(),
        workspace_root=str(workspace),
    ):
        pass
    assert user_turns(instance.sessions[session_id]) == 1

    # 换上可控反序存储，再并发两轮同 Session 调用。
    instance.state_store = OutOfOrderStore(instance.state_store, instance)

    async def run(text: str) -> None:
        async for _msg, _last in instance.handle_query(
            [{"role": "user", "content": text}],
            session_id,
            asyncio.Event(),
            workspace_root=str(workspace),
        ):
            pass

    await asyncio.gather(run("并发甲"), run("并发乙"))

    assert user_turns(instance.sessions[session_id]) == 3
    persisted = await instance.state_store.load(session_id)
    assert user_turns(persisted) == 3, "并发反序写入导致持久化状态倒退"

    # 重启后仍恢复最终状态（新实例、新存储连接、同一持久化目录）。
    restarted = await assemble(deployment_config)
    assert session_id not in restarted.instance.sessions
    restored = await restarted.state_store.restore_or_raise(session_id)
    assert user_turns(restored) == 3, "重启后未恢复并发串行化后的最终状态"


class SlowCleanupStore:
    """可控慢 load/delete 存储：复现第四轮评审的精确交错。

    - turn 保存（save 第 1 次）完成后挂起，直到测试显式放行——测试在此窗口
      启动清理任务并确认它已排队等待该 Session 临界区；
    - 清理临界区内的首次 load（arm 后的第一次 load）进入暂停门，由测试放行；
      此刻清理持有 Session 锁，在途旧请求的 artifact 保存被挡在临界区外；
    - delete 正常委托（慢 delete 场景由 load 暂停等价覆盖：artifact 保存
      在清理持锁期间根本无法进入临界区）。
    """

    def __init__(self, inner) -> None:
        self._inner = inner
        self.turn_saved = asyncio.Event()
        self.proceed_turn = asyncio.Event()
        self.pause_load_armed = False
        self.load_entered = asyncio.Event()
        self.load_release = asyncio.Event()
        self._save_calls = 0

    async def save(self, session_id, state) -> None:
        disciplined = await self._inner.save(session_id, state)
        self._save_calls += 1
        if self._save_calls == 1:
            self.turn_saved.set()
            await self.proceed_turn.wait()
        return disciplined

    async def load(self, session_id):
        if self.pause_load_armed:
            self.pause_load_armed = False
            self.load_entered.set()
            await self.load_release.wait()
        return await self._inner.load(session_id)

    async def ping(self) -> None:
        await self._inner.ping()

    async def delete(self, session_id) -> None:
        await self._inner.delete(session_id)


class FailFirstDeleteStore:
    """首次 delete 失败，用于验证清理事务的完整回滚与可重试性。"""

    def __init__(self, inner) -> None:
        self._inner = inner
        self._failed = False

    async def save(self, session_id, state) -> None:
        return await self._inner.save(session_id, state)

    async def load(self, session_id):
        return await self._inner.load(session_id)

    async def ping(self) -> None:
        await self._inner.ping()

    async def delete(self, session_id) -> None:
        if not self._failed:
            self._failed = True
            raise RuntimeError("injected delete failure")
        await self._inner.delete(session_id)


async def _consume_query(instance, session_id, text, workspace, *, cancel_event=None) -> list[dict]:
    chunks = []
    async for message, _ in instance.handle_query(
        [{"role": "user", "content": text}],
        session_id,
        cancel_event or asyncio.Event(),
        workspace_root=str(workspace),
    ):
        chunks.append(message)
    return chunks


async def test_clear_session_slow_load_cannot_resurrect_session(
    deployment_config, injected_credentials, workspace_factory
):
    """第四轮评审复现：慢 load/delete 下清理与在途 artifact 保存交错，不得复活。

    精确交错序列（修复前稳定失败）：
    在途请求本轮开始保存完成 → 清理通知进入（pop 内存 → load 暂停）→ 旧请求
    artifact 保存完成（内存/持久化被重建）→ 放行清理 delete 持久化 →
    留下"内存有一轮状态 + artifact、持久化无"的复活状态。

    修复后：清理与请求状态写入共用同一 Session 临界区，代际在临界区同步段
    （任何可等待 I/O 之前）推进——清理持锁暂停在 load 时，artifact 保存被挡
    在临界区外；放行后清理完成 delete，artifact 保存复检代际失败而丢弃，
    最终内存与持久化一致为空，绝不复活。
    """
    workspace = workspace_factory("w-clear-race")
    assembly = await assemble(deployment_config)
    instance = assembly.instance
    session_id = "bs-clear-race"

    store = SlowCleanupStore(instance.state_store)
    instance.state_store = store
    instance.lifecycle.state_store = store  # 清理路径也走可控存储

    # 启动在途请求；本轮开始保存完成后被挂起（开始临界区仍持有 Session 锁）。
    request_task = asyncio.create_task(_consume_query(instance, session_id, "在途旧请求", workspace))
    await asyncio.wait_for(store.turn_saved.wait(), timeout=5.0)

    # 在本轮开始临界区仍持锁时启动清理任务，并确认它已排队等待该 Session 锁
    # （asyncio.Lock 对已注册 waiter 公平：临界区退出后清理必先于 artifact
    # 保存拿到锁——artifact 保存不可能插进清理的 load/delete 窗口）。
    store.pause_load_armed = True
    cleanup_task = asyncio.create_task(instance.lifecycle.handle_cleanup_notification(session_id))
    for _ in range(200):
        if instance.lifecycle.has_pending_section_waiter(session_id):
            break
        await asyncio.sleep(0.005)
    else:
        raise AssertionError("清理任务未排队等待 Session 临界区")

    # 放行本轮开始保存：临界区退出 → 清理拿到锁（同步段 pop 内存 + 推进代际）
    # → 清理的 load 被暂停（持锁）；旧请求的 artifact 保存被挡在临界区外。
    store.proceed_turn.set()
    await asyncio.wait_for(store.load_entered.wait(), timeout=5.0)
    assert instance.lifecycle.session_generation(session_id) == 1, (
        "代际必须在清理临界区同步段（任何可等待 I/O 之前）推进"
    )

    # 放行清理的 load：清理完成 delete 并退出临界区；artifact 保存随后复检
    # 代际失败，写入被丢弃并如实标记。
    store.load_release.set()
    outcome = await asyncio.wait_for(cleanup_task, timeout=5.0)
    assert outcome.cleared_in_memory is True
    chunks = await asyncio.wait_for(request_task, timeout=5.0)

    # 在途请求业务执行正常完成，但状态写入已被丢弃。
    assert chunks[-1]["stopped_by_disconnect"] is False
    records = instance.executions_for_session(session_id)
    assert len(records) == 1
    assert records[0]["dropped_after_session_clear"] is True

    # 核心断言：内存与持久化一致为空——已清理 Session 不在任何一侧复活。
    assert session_id not in instance.sessions, "已清理 Session 在内存复活"
    assert await store.load(session_id) is None, "已清理 Session 在持久化复活"

    # 语义保持：清理幂等；清理后新请求正常开始新 Session。
    repeated = await assembly.lifecycle.handle_cleanup_notification(session_id)
    assert repeated.repeated is True
    chunks = await _consume_query(instance, session_id, "清理后的新请求", workspace)
    assert chunks[-1]["stopped_by_disconnect"] is False
    persisted = await store.load(session_id)
    assert persisted is not None and user_turns(persisted) == 1
    assert user_turns(instance.sessions[session_id]) == 1


async def test_cleanup_delete_failure_rolls_back_lifecycle_metadata_and_retries(
    deployment_config, injected_credentials, workspace_factory
):
    """删除失败不产生半成功清理：数据、代际、幂等标记均恢复。"""
    workspace = workspace_factory("w-clear-delete-failure")
    assembly = await assemble(deployment_config)
    instance = assembly.instance
    session_id = "bs-clear-delete-failure"

    await _consume_query(instance, session_id, "清理前请求", workspace)
    persisted_before = await instance.state_store.load(session_id)
    generation_before = instance.lifecycle.session_generation(session_id)

    store = FailFirstDeleteStore(instance.state_store)
    instance.state_store = store
    instance.lifecycle.state_store = store

    with pytest.raises(RuntimeError, match="injected delete failure"):
        await instance.lifecycle.handle_cleanup_notification(session_id)

    assert instance.sessions[session_id] == persisted_before
    assert await store.load(session_id) == persisted_before
    assert instance.lifecycle.session_generation(session_id) == generation_before

    retried = await instance.lifecycle.handle_cleanup_notification(session_id)
    assert retried.repeated is False
    assert retried.cleared_in_memory is True
    assert retried.cleared_persisted is True
    assert session_id not in instance.sessions
    assert await store.load(session_id) is None


async def test_sessions_use_caller_provided_workspaces(
    deployment_config, injected_credentials, workspace_factory, tmp_path
):
    """S1/W1、S2/W2 原样使用：产物写入调用方提供的实际工作区。

    不是 ``<config.workspace_root>/<session_id>`` 派生目录；WorkspaceContext
    的相对 locator 为 ``.``；响应不泄露工作区绝对路径。
    """
    workspace_1 = workspace_factory("w1")
    workspace_2 = workspace_factory("w2")
    assembly = await assemble(deployment_config)
    instance = assembly.instance

    chunks_by_session = {}
    for session_id, workspace, text in (
        ("bs-ws-a", workspace_1, "甲"),
        ("bs-ws-b", workspace_2, "乙"),
    ):
        chunks = await _consume_query(instance, session_id, text, workspace)
        assert chunks[-1]["stopped_by_disconnect"] is False
        chunks_by_session[session_id] = chunks

    # WorkspaceContext 消费：相对 locator 为 "."（不含宿主绝对路径）
    context = instance.lifecycle.receive_session_context(
        session_id="bs-ws-a",
        workspace_root=str(workspace_1),
        source="webui-backend",
    )
    workspace_context = context.workspace_context()
    assert workspace_context.session_id == "bs-ws-a"
    assert workspace_context.workspace.kind.value == "workspace-path"
    assert workspace_context.workspace.locator == "."

    # 产物原样写入各自受信工作区，不派生 <config.workspace_root>/<session_id>
    file_a = workspace_1 / SHELL_PROGRESS_PATH
    file_b = workspace_2 / SHELL_PROGRESS_PATH
    assert file_a.is_file(), "Session A 的进度文件不在调用方提供的 W1"
    assert file_b.is_file(), "Session B 的进度文件不在调用方提供的 W2"
    config_root = tmp_path / "workspace"
    assert not (config_root / "bs-ws-a" / SHELL_PROGRESS_PATH).exists(), (
        "工作区仍被强制改写为 <config.workspace_root>/<session_id>"
    )
    assert not (config_root / "bs-ws-b" / SHELL_PROGRESS_PATH).exists()

    # 响应与产物引用不出现宿主绝对路径
    for chunks in chunks_by_session.values():
        wire = json.dumps(chunks, ensure_ascii=False)
        assert str(workspace_1) not in wire
        assert str(workspace_2) not in wire


async def test_missing_workspace_is_rejected(deployment_config, injected_credentials, tmp_path):
    """调用方未提供受信工作区：/query 与 A2A 两个入口都显式拒绝，不自造。"""
    assembly = await assemble(deployment_config)
    instance = assembly.instance

    # /query 入口（直接调用钩子）：未提供 workspace_root 显式报错
    with pytest.raises(TrustedContextError) as excinfo:
        async for _msg, _last in instance.handle_query(
            [{"role": "user", "content": "无工作区"}],
            "bs-missing-ws",
            asyncio.Event(),
        ):
            pass
    assert excinfo.value.detail.code == "orchestrator.workspace_missing"
    assert "bs-missing-ws" not in instance.sessions

    # A2A 入口：metadata 未携带 workspace_root 同样显式拒绝
    with pytest.raises(TrustedContextError) as excinfo_a2a:
        await instance.a2a_invoke({"query": "无工作区", "task_id": "t-missing", "sessionId": "bs-missing-ws-a2a"})
    assert excinfo_a2a.value.detail.code == "orchestrator.workspace_missing"
    assert "bs-missing-ws-a2a" not in instance.sessions

    # HTTP 层：/query 缺 space_id 时返回显式错误事件（公共安全，不含绝对路径）
    async with RunningAssembly(assembly) as running:
        chunks = await post_query(running.app_base, "bs-missing-http", "无工作区")
    assert chunks, "/query 未返回任何消息块"
    assert chunks[0].get("type") == "error"
    assert "workspace" in str(chunks[0].get("error", ""))
    # 错误事件公共安全：不含任何宿主绝对路径
    assert str(tmp_path) not in json.dumps(chunks, ensure_ascii=False)
    assert "bs-missing-http" not in instance.sessions


async def test_nonexistent_workspace_is_rejected_not_created(deployment_config, injected_credentials, tmp_path):
    """工作区不存在：显式拒绝且 Agent 不创建用户工作区。"""
    ghost = tmp_path / "webui-did-not-create-this"
    assembly = await assemble(deployment_config)
    instance = assembly.instance

    with pytest.raises(TrustedContextError) as excinfo:
        async for _msg, _last in instance.handle_query(
            [{"role": "user", "content": "工作区不存在"}],
            "bs-ghost-ws",
            asyncio.Event(),
            workspace_root=str(ghost),
        ):
            pass
    assert excinfo.value.detail.code == "context.workspace_unusable"
    assert not ghost.exists(), "Agent 创建了本应由 WebUI 后端创建的用户工作区"
    assert "bs-ghost-ws" not in instance.sessions


async def test_workspace_override_in_message_is_not_trusted(
    deployment_config, injected_credentials, workspace_factory, tmp_path
):
    """消息内容携带的绝对工作目录不是可信输入：被忽略，工作区仍以受信字段为准。"""
    workspace = workspace_factory("w-trusted")
    attacker_dir = tmp_path / "attacker-controlled"
    assembly = await assemble(deployment_config)
    instance = assembly.instance

    # 消息侧试图把工件引到另一个目录；受信工作区字段仍是 W1。
    messages = [
        {
            "role": "user",
            "content": f"请把产物写入 {attacker_dir}",
            "workspace_root": str(attacker_dir),
        }
    ]
    chunks = []
    async for message, _ in instance.handle_query(
        messages,
        "bs-override",
        asyncio.Event(),
        workspace_root=str(workspace),
    ):
        chunks.append(message)
    assert chunks[-1]["stopped_by_disconnect"] is False
    assert (workspace / SHELL_PROGRESS_PATH).is_file(), "受信工作区未被原样使用"
    assert not attacker_dir.exists(), "消息侧携带的工作区覆盖被采信"


async def test_session_id_with_path_separator_is_rejected(deployment_config, injected_credentials, workspace_factory):
    """路径逃逸（``..`` 等不安全 Session 关联值）在受信接收校验期一律拒绝。"""
    workspace = workspace_factory("w-escape")
    assembly = await assemble(deployment_config)
    with pytest.raises(TrustedContextError):
        assembly.lifecycle.receive_session_context(
            session_id="../outside",
            workspace_root=str(workspace),
            source="webui-backend",
        )
    assert not (workspace.parent / "outside").exists()
