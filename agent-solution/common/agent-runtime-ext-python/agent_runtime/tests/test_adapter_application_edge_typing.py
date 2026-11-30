# coding: utf-8

"""适配层与应用层之间那条边的类型判据（依赖倒置：依赖边要能被静态检查看见）。

## 这组判据防的是什么

`agent_runtime/adapters/inbound/rest/router.py` 的装配函数原本三个参数全是裸 `Any`：

    def build_rest_router(channel: Any, orchestrator: Any, *, session_store: Any = None)

而同仓 `agent_runtime/ports/session.py:24-26` 刚因同样理由把会话存储收成协议，
原话逐字是「此前两侧的参数类型是裸 `Any`——**静态检查看不见这条依赖边**，
换实现时没有任何兜底，方法名写错要到运行期才知道」。
同一个函数的另外两个参数没跟上，而通道的协议已经存在、只是没被用作标注。

## 同族的一处：端口声明过的成员用属性探测取

`agent_runtime/application/serve.py` 原本写 `getattr(self._handler, "agent_id", "") or ""`
——而 `agent_id` 是端口 `agent_runtime/ports/handler.py` 声明的数据成员，
装配期的 `require()` 已校验处理器提供了它。探测落空时静默取空串，
**而这个值是影子任务的定位键之一：它一变，批次快照就找不回来，且无任何信号**。

改为直接取之后，一个不满足端口的测试替身当场暴露（它压根没有 `agent_id`）——
**替身比真实实现宽松，测出来的就是假绿**，这正是探测在掩盖的东西。

## 每条判据怎样会失败

- 装配函数的任一参数退回裸 `Any` → 第一条红
- 编排层改回属性探测 → 第二条读到不满足端口的处理器被静默接受
"""
from __future__ import annotations

import inspect
import typing

from agent_runtime.adapters.inbound.rest.router import build_rest_router


def test_the_router_factory_types_every_parameter() -> None:
    """装配函数的三个参数都有具体类型标注，没有裸 `Any`。

    裸 `Any` 让静态检查看不见这条依赖边——换实现时没有任何兜底，
    方法名写错要到运行期才知道。

    **这条判据能失败**：把任一参数改回 `Any` 立刻转红。
    """
    hints = typing.get_type_hints(build_rest_router)
    parameters = inspect.signature(build_rest_router).parameters

    for name in ("channel", "orchestrator", "session_store"):
        assert name in parameters, f"装配函数少了参数 {name}"
        annotation = hints.get(name)
        assert annotation is not None, f"参数 {name} 没有类型标注"
        assert annotation is not typing.Any, f"参数 {name} 仍是裸 Any——静态检查看不见这条边"
        # `Optional[X]` 展开后不得是 `Optional[Any]`
        args = typing.get_args(annotation)
        assert typing.Any not in args, f"参数 {name} 的标注里含裸 Any：{annotation}"


def test_direct_consumers_of_a_port_declare_it_instead_of_bare_any() -> None:
    """**直接消费某个端口的构造参数**不得是裸 `Any`。

    装配入口的 `require()` 会按端口校验注入物，但那不替代类型声明：
    直接消费方不声明类型时，**静态检查看不见这条依赖边**，换实现时方法名写错
    要到运行期才知道——与本文件第一条判据同一条理由，只是位置不同。

    两处此前漏了（外部审计报作 L-9）：`RemoteMemberCaller.__init__` 的
    `coordinator`（实际消费 `RemoteAgentCaller`）与 `SharedSessionStore.__init__`
    的 `redis`（实际消费 `RuntimeRedisClient`），而同一次收紧里 `session_store` 做了。

    **这条判据能失败**：把任一参数改回 `Any` 立刻转红。
    """
    from agent_runtime.adapters.outbound.remote.member_caller import (  # noqa: PLC0415
        RemoteMemberCaller,
    )
    from agent_runtime.adapters.outbound.session.shared_keys import (  # noqa: PLC0415
        SharedSessionStore,
    )

    cases = (
        (RemoteMemberCaller, "coordinator", "RemoteAgentCaller"),
        (SharedSessionStore, "redis", "RuntimeRedisClient"),
    )
    for klass, param, expected in cases:
        hints = typing.get_type_hints(klass.__init__)
        annotation = hints.get(param)
        assert annotation is not None, f"{klass.__name__}.{param} 没有类型标注"
        assert annotation is not typing.Any, (
            f"{klass.__name__}.{param} 是裸 Any——它直接消费 {expected}，这条依赖边对静态检查不可见"
        )
        assert typing.Any not in typing.get_args(annotation), (
            f"{klass.__name__}.{param} 的标注里含裸 Any：{annotation}"
        )
        assert getattr(annotation, "__name__", "") == expected, (
            f"{klass.__name__}.{param} 声明的是 {annotation}，而它实际消费的是 {expected}"
        )


def test_orchestrator_does_not_probe_for_a_declared_port_member() -> None:
    """编排层直接取端口声明的成员，不做属性探测——不满足端口的处理器当场暴露。

    此前用 `getattr(..., "agent_id", "")` 探测，落空取空串。而该值是影子任务的
    定位键之一——**它一变，批次快照就找不回来，且没有任何信号**。
    端口声明过的成员用探测取，等于在契约之外又留了一条「可以没有」的路。

    **这条判据能失败**：改回属性探测立刻转红——缺成员的处理器会被静默接受。
    """
    import asyncio  # noqa: PLC0415

    from agent_runtime.application.serve import ServeOrchestrator  # noqa: PLC0415
    from agent_runtime.domain.context import ServeRequest  # noqa: PLC0415
    from agent_runtime.domain.remote.delegation import RemoteDelegation  # noqa: PLC0415
    from agent_runtime.domain.result import QueryChunk  # noqa: PLC0415

    class _MissingAgentId:
        """**缺 `agent_id` 的处理器**——端口声明了它，本替身没有。"""

        @staticmethod
        async def stream_query(request):  # noqa: ANN001, ANN202
            yield QueryChunk.of_interrupt(
                delegation=RemoteDelegation(
                    tool_call_id="c1", agent_id="remote", node_id="n1"
                )
            )

    class _Runner:
        @staticmethod
        async def complete_resume(  # noqa: ANN205
            *, parent_task_id: str, agent_id: str, tool_call_ids: tuple[str, ...],
        ):
            """签名与端口一致；本替身不写影子，没有可删的。"""
            return None

        @staticmethod
        async def run_batch(delegations, **_kwargs):  # noqa: ANN001, ANN003, ANN201
            return {}

    # **故意传一个不满足端口的处理器**——本判据测的就是它会不会被静默接受。
    # 静态抑制只加在这一行，不放宽全局：判据的意图是传错东西。
    orchestrator = ServeOrchestrator(_MissingAgentId(), batch_runner=_Runner())  # type: ignore[arg-type]

    async def _drive() -> None:
        async for _ in orchestrator.stream_query(ServeRequest(conversation_id="c1")):
            pass

    try:
        asyncio.run(_drive())
    except AttributeError as exc:
        assert "agent_id" in str(exc)
        return
    raise AssertionError(
        "缺 `agent_id` 的处理器被静默接受了——编排层仍在用属性探测取端口声明的成员，"
        "落空时取到空串，而那个值是影子任务的定位键之一"
    )
