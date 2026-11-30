"""写回原子性回归（PR #22 二轮 Major 2）：copy-on-write 下失败不留残留。

所有写回路径（本轮开始、本轮结束/取消、等待输入、产物引用）都在深拷贝候选
上更新，持久化成功后才原子替换缓存。Store 失败与纪律入口失败两种注入下，
缓存内容、状态字段、持久化值三者均须与失败前一致。
"""

from __future__ import annotations

import asyncio

import pytest

from orchestrator.agent import SHELL_PROGRESS_PATH
from orchestrator.assembly import assemble
from orchestrator.session.state import (
    MAX_STATE_BYTES,
    PendingQuestion,
    SessionStateDisciplineError,
    SessionStatus,
)
from tests.orchestrator.conftest import user_turns


class FailOnSaveStore:
    """可控失败存储：第 ``fail_on`` 次（1 基）save 抛错，其余透传。"""

    def __init__(self, inner, fail_on: int) -> None:
        self._inner = inner
        self._fail_on = fail_on
        self._calls = 0

    async def save(self, session_id, state):
        self._calls += 1
        if self._calls == self._fail_on:
            raise RuntimeError("injected save failure")
        return await self._inner.save(session_id, state)

    async def load(self, session_id):
        return await self._inner.load(session_id)

    async def ping(self) -> None:
        await self._inner.ping()

    async def delete(self, session_id) -> None:
        await self._inner.delete(session_id)


async def _run_query(instance, session_id, text, workspace, cancel_event=None):
    messages = []
    async for message, _ in instance.handle_query(
        [{"role": "user", "content": text}],
        session_id,
        cancel_event or asyncio.Event(),
        workspace_root=str(workspace),
    ):
        messages.append(message)
    return messages


async def test_begin_turn_store_failure_leaves_cache_and_store_untouched(
    deployment_config, injected_credentials, workspace_factory
):
    """本轮开始写回存储失败：缓存内容/状态字段/持久化值保持失败前的已提交状态。"""
    workspace = workspace_factory("w-atomic-begin")
    assembly = await assemble(deployment_config)
    instance = assembly.instance
    session_id = "bs-atomic-begin"

    # 先成功一轮，建立已提交基线
    await _run_query(instance, session_id, "第一轮", workspace)
    baseline_memory = instance.sessions[session_id].model_dump(mode="json")
    baseline_persisted = await instance.state_store.load(session_id)

    # 换上"下一次 save 失败"的存储，再发一轮：开始写回失败
    instance.state_store = FailOnSaveStore(instance.state_store, fail_on=1)
    with pytest.raises(RuntimeError, match="injected save failure"):
        await _run_query(instance, session_id, "失败的第二轮", workspace)

    # 三方一致：缓存、状态字段、持久化值都保持基线（不含失败的第二轮）
    after_memory = instance.sessions[session_id]
    assert after_memory.model_dump(mode="json") == baseline_memory
    assert after_memory.status is SessionStatus.WAITING_INPUT
    assert user_turns(after_memory) == 1
    assert await instance.state_store.load(session_id) == baseline_persisted


async def test_turn_end_write_back_failure_keeps_last_committed_state(
    deployment_config, injected_credentials, workspace_factory
):
    """本轮结束写回（第 3 次 save）失败：保持开始/产物写回后的已提交状态。"""
    workspace = workspace_factory("w-atomic-end")
    assembly = await assemble(deployment_config)
    instance = assembly.instance
    session_id = "bs-atomic-end"

    # 新会话的一轮 /query 三次写回：开始（1）、产物（2）、结束（3）
    instance.state_store = FailOnSaveStore(instance.state_store, fail_on=3)
    with pytest.raises(RuntimeError, match="injected save failure"):
        await _run_query(instance, session_id, "结束写回失败的一轮", workspace)

    committed = instance.sessions[session_id]
    # 缓存与持久化一致停留在"结束写回前"的已提交状态：运行中 + 产物引用在
    assert committed.status is SessionStatus.RUNNING
    assert [ref.locator for ref in committed.artifact_refs] == [SHELL_PROGRESS_PATH]
    persisted = await instance.state_store.load(session_id)
    assert persisted is not None
    assert persisted.model_dump(mode="json") == committed.model_dump(mode="json")


async def test_artifact_write_back_failure_keeps_begin_committed_state(
    deployment_config, injected_credentials, workspace_factory
):
    """产物引用写回（第 2 次 save）失败：保持开始写回的已提交状态。"""
    workspace = workspace_factory("w-atomic-artifact")
    assembly = await assemble(deployment_config)
    instance = assembly.instance
    session_id = "bs-atomic-artifact"

    instance.state_store = FailOnSaveStore(instance.state_store, fail_on=2)
    with pytest.raises(RuntimeError, match="injected save failure"):
        await _run_query(instance, session_id, "产物写回失败的一轮", workspace)

    committed = instance.sessions[session_id]
    assert committed.status is SessionStatus.RUNNING
    assert committed.artifact_refs == [], "失败的产物写回不得在缓存残留"
    persisted = await instance.state_store.load(session_id)
    assert persisted is not None
    assert persisted.model_dump(mode="json") == committed.model_dump(mode="json")


async def test_request_user_input_store_failure_leaves_state_untouched(
    deployment_config, injected_credentials, workspace_factory
):
    """等待输入写回存储失败：待答问题/状态/停止位置均不残留。"""
    workspace = workspace_factory("w-atomic-waiting")
    assembly = await assemble(deployment_config)
    instance = assembly.instance
    session_id = "bs-atomic-waiting"

    await _run_query(instance, session_id, "建立会话", workspace)
    baseline_memory = instance.sessions[session_id].model_dump(mode="json")
    baseline_persisted = await instance.state_store.load(session_id)

    instance.state_store = FailOnSaveStore(instance.state_store, fail_on=1)
    with pytest.raises(RuntimeError, match="injected save failure"):
        await instance.request_user_input(session_id, [PendingQuestion(question="请提供测试集")])

    after_memory = instance.sessions[session_id]
    assert after_memory.model_dump(mode="json") == baseline_memory
    assert after_memory.pending_questions == []
    assert after_memory.stop_position == "round-end"
    assert await instance.state_store.load(session_id) == baseline_persisted


async def test_discipline_failure_leaves_cache_and_store_untouched(
    deployment_config, injected_credentials, workspace_factory
):
    """纪律入口失败（体积超限）：缓存与持久化保持失败前的已提交状态。"""
    workspace = workspace_factory("w-atomic-discipline")
    assembly = await assemble(deployment_config)
    instance = assembly.instance
    session_id = "bs-atomic-discipline"

    await _run_query(instance, session_id, "建立会话", workspace)
    baseline_memory = instance.sessions[session_id].model_dump(mode="json")
    baseline_persisted = await instance.state_store.load(session_id)

    oversized = PendingQuestion(question="x" * (MAX_STATE_BYTES + 1024))
    with pytest.raises(SessionStateDisciplineError) as excinfo:
        await instance.request_user_input(session_id, [oversized])
    assert excinfo.value.detail.code == "orchestrator.session_state_too_large"

    after_memory = instance.sessions[session_id]
    assert after_memory.model_dump(mode="json") == baseline_memory
    assert after_memory.pending_questions == []
    assert await instance.state_store.load(session_id) == baseline_persisted
