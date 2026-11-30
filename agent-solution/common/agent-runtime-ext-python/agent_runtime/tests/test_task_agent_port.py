# coding: utf-8

"""任务对象端口面的契约判据（Feat-DFX-002b 任务对象工厂篇 §2.3.1、§2.3.2）。

## 判什么

- `TaskAgentRejected` 的四个字段与缺省：忙冲突带专属码与可重试位，创建失败一律空码、
  无数字码、不可重试——线上错误帧直接读这四个值，缺省写错会让每一帧都带上不该有的码。
- `TaskScopedHandler` 是 `runtime_checkable` 的可选能力协议：编排器靠 `isinstance` 探测它，
  实现了两个钩子的处理器要被认出、缺一个的不能被认出（认错了会调不到钩子或调到不存在的方法）。
- `AgentFactory` **不是** `runtime_checkable` 协议：处理器构造期用
  `callable(getattr(...))` 判，而不是 `isinstance`（详设 §2.3.1 写明「端口协议不加
  `runtime_checkable`」）。判据钉住这一点，避免后来的人「顺手」加上它、把构造期的判定
  换成 `isinstance`——那只会查成员存在，不查签名。

## 分母

三个契约名字全判，没有跳过项。
"""

from __future__ import annotations

import asyncio
import inspect

import pytest

from agent_runtime.domain.context import ServeRequest
from agent_runtime.ports.task_agent import (
    AgentFactory,
    TaskAgentRejected,
    TaskScopedHandler,
)


def test_task_agent_rejected_defaults_match_the_creation_failure_shape():
    rejected = TaskAgentRejected("Agent execution failed")
    assert isinstance(rejected, Exception)
    assert rejected.message == "Agent execution failed"
    assert str(rejected) == "Agent execution failed"
    assert rejected.code == "", "创建失败必须落兜底码（空码），不得自带专属码"
    assert rejected.numeric_code is None
    assert rejected.retryable is False


def test_task_agent_rejected_busy_conflict_carries_code_and_retryable():
    rejected = TaskAgentRejected(
        "Conversation busy: another task is still running for this conversation",
        code="CONVERSATION_BUSY",
        retryable=True,
    )
    assert rejected.code == "CONVERSATION_BUSY"
    assert rejected.retryable is True
    assert rejected.numeric_code is None, "本篇产生的不带数字码"


class _CompleteHandler:
    async def prepare_task(self, request: ServeRequest) -> object:
        return object()

    async def complete_task(self, token: object) -> None:
        return None


class _MissingCompleteHandler:
    async def prepare_task(self, request: ServeRequest) -> object:
        return object()


def test_task_scoped_handler_is_detectable_by_structure():
    assert isinstance(_CompleteHandler(), TaskScopedHandler)
    assert not isinstance(_MissingCompleteHandler(), TaskScopedHandler)
    # 钩子必须是协程函数：编排器在 `finally` 里 `await` 它们，普通函数会让收尾路径直接报错。
    prepare = TaskScopedHandler.prepare_task
    complete = TaskScopedHandler.complete_task
    assert inspect.iscoroutinefunction(prepare)
    assert inspect.iscoroutinefunction(complete)


def test_agent_factory_is_not_runtime_checkable():
    """按详设不加 `runtime_checkable`：`isinstance` 对它会直接拒绝，构造期改用可调用性判定。"""
    with pytest.raises(TypeError):
        isinstance(object(), AgentFactory)

    class PlainFactory:
        @staticmethod
        def create() -> object:
            return object()

        @staticmethod
        def destroy(agent: object) -> None:  # noqa: ARG004
            return None

    class CoroutineFactory:
        async def create(self) -> object:
            return object()

        async def destroy(self, agent: object) -> None:
            return None

    # 两种形态都满足「两个方法可调用」的构造期判定（协程函数也是可调用对象）。
    for factory in (PlainFactory(), CoroutineFactory()):
        assert callable(getattr(factory, "create", None))
        assert callable(getattr(factory, "destroy", None))


def test_protocols_declare_no_framework_types():
    """端口文件的 `__all__` 只有三个名字；框架类型不上浮到端口面。"""
    import agent_runtime.ports.task_agent as module

    assert set(module.__all__) == {
        "AgentFactory",
        "TaskAgentRejected",
        "TaskScopedHandler",
    }
    # `TaskScopedHandler` 的形参类型是领域请求，不是框架对象；此处只做一次可实例化检查，
    # 证明导入本模块不需要框架已装（子进程那道判据在 test_agent_instances_import_boundary.py）。
    assert asyncio.iscoroutinefunction(_CompleteHandler().prepare_task)
