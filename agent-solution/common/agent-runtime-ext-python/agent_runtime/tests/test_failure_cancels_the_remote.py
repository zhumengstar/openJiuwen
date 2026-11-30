# coding: utf-8

"""失败终态向远端传播取消的判据（绞杀者迁移 · 状态外置）。

## 它锁的是什么

单次远端调用有四条收束路径，修前只有两条会清理远端 Task：

| 路径 | 收束形态 | 修前 | 修后 |
|---|---|---|---|
| 取消信号置位 | 提前 return | 发 CancelTask | 不变 |
| 调用超时 | 产 `REMOTE_TIMEOUT` 帧 | 发 CancelTask | 不变 |
| **断流降级全部无果** | **产 `REMOTE_UNAVAILABLE` 帧后正常收束** | **不发** | 发 CancelTask |
| **协议错误** | **原样抛出** | **不发** | 发 CancelTask 后原样重抛 |

后两条是修前的缺口，且**收束形态不同**——这是施工时被查翻的一处：
流中途的普通异常（传输故障、流解析失败）不会穿到调用编排件，
它先被断流降级件接住，三级降级（重试、重订阅、查终态）全部无果后
产出一帧 `REMOTE_UNAVAILABLE` 并**正常返回**；只有 `RemoteProtocolError`
被降级件原样抛出（`agent_runtime/adapters/outbound/remote/resilient_stream.py`
的 `stream_with_fallback`，其注释写着「协议错误不降级，原样抛出」）。

两条路径下远端 Task 都留成孤儿，直到它自己超时才收束，期间持续占用下游预算。
**同一个「孤儿远端任务」问题，超时会收拾、失败不会**——集成方无法预期哪条路径会清理。

## 期望值来源（不由被测代码推出）

- **我方自身的另外两条路径**：`agent_runtime/adapters/outbound/remote/coordinator.py`
  的 `RemoteCallCoordinator.call` 在取消信号分支与超时分支上都调 `client.cancel()`，
  注释逐字写着「级联取消」与「孤儿远端任务取消」。本条补的是第三条路径，
  形态照那两条。
- **对标未实现这条**：`openJiuwen/agent-runtime-java/service/agent-service-app/src/main/java/
  com/openjiuwen/service/app/orchestrator/RemoteInvocationCoordinatorState.java`
  的 `failBatch` 只做本地清理（标记已决、移出在册表、清队列），
  同包 `RemoteInvocationBatchCoordinator.java` 的 `logExpiredInvocations` 只记日志，
  两个权威 Java 仓 main 源码里没有向远端发 CancelTask 的实现。
  **故本条不是跟进对标**，是补齐我方自身的不对称——我方超时侧在本条引入前即有该能力。
- **权威** `Technical-AF/docs/develop/02-features/FEAT-004-*.md` 对取消传播零条款
  （既未要求也未禁止）；`FEAT-008` 把它指给 `FEAT-005` 而后者无此内容。
  故本条的依据是我方一致性，不是权威 MUST。

## 借道不吞

取消发完立刻原样重抛。批次执行件依赖异常穿出来把该成员归档为失败
（`agent_runtime/adapters/outbound/remote/batch_runner.py` 的成员失败隔离段），
吞掉它会让失败的成员被当成正常结束——那比不发取消更糟。

**这组判据必须能红**（各条注有失败条件，均已实跑变异）。
"""
from __future__ import annotations

import asyncio
from typing import Any

import pytest

from agent_runtime.adapters.outbound.remote.agent_event_rail import RemoteProtocolError
from agent_runtime.adapters.outbound.remote.config import (
    RemoteAgentConfig,
    RemoteEndpoint,
)
from agent_runtime.adapters.outbound.remote.coordinator import RemoteCallCoordinator
from agent_runtime.adapters.outbound.remote.directory import RemoteAgentDirectory
from agent_runtime.domain.remote.delegation import CATEGORY_UNAVAILABLE
from agent_runtime.domain.result import QueryChunk

_REMOTE_TASK_ID = "remote-task-77"


class _FailingRemoteClient:
    """远端客户端替身——**链路上唯一的外部世界边界**。

    先产一帧业务输出（好让远端任务标识被捕获到，与真实链路同序），
    再抛一个非超时的异常。

    `remote_task_id` 是真实客户端在收到远端首帧后填上的属性
    （`agent_runtime/adapters/outbound/remote/client.py` 的 `A2ARemoteClient`），
    取消要用它——没有它 `cancel()` 直接返回，那样本判据会变成恒真。
    """

    def __init__(self, *, exc: BaseException | None = None) -> None:
        self.remote_task_id = _REMOTE_TASK_ID
        self.cancelled_with: list[str] = []
        self._exc = exc or RuntimeError("远端传输故障")

    async def stream(self, message, *, context_id="", metadata=None, **_kw):  # noqa: ANN001, ANN003, ANN201
        yield QueryChunk.of_event("thought", content="前半截")
        await asyncio.sleep(0)
        raise self._exc

    async def cancel(self) -> None:
        self.cancelled_with.append(self.remote_task_id)


class _BusinessErrorClient:
    """产一帧**下游自己报的业务错误**后正常收束的替身。

    这类错误帧与断流降级产的 `REMOTE_UNAVAILABLE` 形态相同（都是 `type=error`），
    但语义相反：远端已经自行收束、给出了它的错误结论，任务不是孤儿。
    """

    def __init__(self, *, code: str = "AGENT_BUSINESS_ERROR") -> None:
        self.remote_task_id = _REMOTE_TASK_ID
        self.cancelled_with: list[str] = []
        self._code = code

    async def stream(self, message, *, context_id="", metadata=None, **_kw):  # noqa: ANN001, ANN003, ANN201
        yield QueryChunk.of_event("thought", content="前半截")
        yield QueryChunk.of_error("下游业务规则不满足", code=self._code)

    async def cancel(self) -> None:
        self.cancelled_with.append(self.remote_task_id)


class _CleanRemoteClient:
    """正常收束的替身：产两帧就结束，不抛。"""

    def __init__(self) -> None:
        self.remote_task_id = _REMOTE_TASK_ID
        self.cancelled_with: list[str] = []

    @staticmethod
    async def stream(message, *, context_id="", metadata=None, **_kw):  # noqa: ANN001, ANN003, ANN201
        yield QueryChunk.of_event("thought", content="前半截")
        yield QueryChunk.of_event("thought", content="后半截")

    async def cancel(self) -> None:
        self.cancelled_with.append(self.remote_task_id)


def _directory() -> RemoteAgentDirectory:
    d = RemoteAgentDirectory()
    d.mark_available("planner", "https://planner/a2a/", [{"id": "plan"}])
    return d


def _coordinator(client: Any, *, cancel_on_failure: bool = True) -> RemoteCallCoordinator:
    return RemoteCallCoordinator(
        RemoteAgentConfig(
            endpoints=(RemoteEndpoint("planner", "https://planner/a2a/"),),
            cancel_on_failure=cancel_on_failure,
        ),
        _directory(),
        lambda url, **_: client,
    )


async def _drain(coordinator: RemoteCallCoordinator, client: Any) -> list[QueryChunk]:
    got: list[QueryChunk] = []
    async for chunk in coordinator.call("planner", "问一句", context_id="conv-1"):
        got.append(chunk)
    return got


def test_an_unrecoverable_stream_cancels_the_remote_task() -> None:
    """**断流降级全部无果时，向远端发 CancelTask。**

    这条路径**不抛异常**——降级件产出一帧 `REMOTE_UNAVAILABLE` 后正常收束。
    初版判据按「抛异常」写，跑出来才发现形态不是那样；那正是为什么判据要实跑，
    而不是照着对实现的想象写。

    断言取消带着远端任务标识，且错误帧照旧产出（取消不得改变对外面）。

    失败条件（实测）：去掉调用编排件消费点里那个按错误码判定的取消分支，
    `cancelled_with` 为空，本条转红。
    """
    client = _FailingRemoteClient()
    coordinator = _coordinator(client)

    frames = asyncio.run(_drain(coordinator, client))

    assert [f.code for f in frames if f.type == QueryChunk.TYPE_ERROR] == [
        CATEGORY_UNAVAILABLE
    ], "对外面应照旧产出一帧远端不可达"
    assert client.cancelled_with == [_REMOTE_TASK_ID], (
        "远端不可达时未发取消——远端任务会被留成孤儿，直到它自己超时"
    )


def test_a_protocol_error_cancels_the_remote_and_is_re_raised() -> None:
    """**协议错误发完取消后原样穿出。**

    协议错误是降级件唯一原样抛出的那一类（重来多少次都一样，降级无意义）。
    它穿到调用编排件的失败分支，那里发取消、再原样重抛。

    批次执行件依赖异常穿出来把该成员归档为失败。吞掉它会让失败的成员被当成
    正常结束——那比不发取消更糟：调用方拿到一个「成功」的空结果。
    断言异常的**类型与文案都不变**：包一层新异常同样能穿出去，
    但会让批次执行件记的日志指向包装类而不是真实故障。

    失败条件（实测）：把失败分支末尾的 `raise` 改成 `return`，
    `pytest.raises` 落空，本条转红；去掉该分支的 `await client.cancel()`，
    `cancelled_with` 为空，本条也转红。
    """
    client = _FailingRemoteClient(
        exc=RemoteProtocolError("远端帧不合契约：缺 event 字段")
    )
    coordinator = _coordinator(client)

    with pytest.raises(RemoteProtocolError) as caught:
        asyncio.run(_drain(coordinator, client))

    assert str(caught.value) == "远端帧不合契约：缺 event 字段", "异常文案被改写了"
    assert client.cancelled_with == [_REMOTE_TASK_ID], "协议错误路径未发取消"


def test_the_switch_turns_the_new_cancel_off() -> None:
    """**开关关掉后行为与本条引入前逐字一致：不发取消，异常照样穿出。**

    这是绞杀者迁移对本条的要求——新增的出站动作须能独立关掉，
    不必回滚整个版本。远端若对重复或意外的取消请求处理不当，这是唯一的退路。

    失败条件（实测）：把失败分支的 `if self._config.cancel_propagation_enabled and ...:` 改成 `if True:`，
    关掉开关后仍发取消，本条转红。
    """
    client = _FailingRemoteClient()
    coordinator = _coordinator(client, cancel_on_failure=False)

    frames = asyncio.run(_drain(coordinator, client))

    assert [f.code for f in frames if f.type == QueryChunk.TYPE_ERROR] == [
        CATEGORY_UNAVAILABLE
    ], "关掉开关不得改变对外面"
    assert client.cancelled_with == [], "开关关掉后不得再发取消"

    protocol_client = _FailingRemoteClient(exc=RemoteProtocolError("不合契约"))
    with pytest.raises(RemoteProtocolError):
        asyncio.run(_drain(_coordinator(protocol_client, cancel_on_failure=False), protocol_client))
    assert protocol_client.cancelled_with == [], "协议错误路径的取消也受同一个开关管"


def test_a_clean_call_does_not_cancel_anything() -> None:
    """**正常收束不发取消。**

    新增的分支不得溢出到成功路径——对远端多发一次 CancelTask，
    轻则日志噪音，重则远端把一个已完成的任务再走一遍取消流程。

    失败条件（实测）：把 `await client.cancel()` 从 `except` 分支挪进 `finally`，
    正常路径也会发取消，本条转红。
    """
    client = _CleanRemoteClient()
    coordinator = _coordinator(client)

    frames = asyncio.run(_drain(coordinator, client))

    assert len(frames) == 2, "正常路径应产出两帧"
    assert client.cancelled_with == [], "正常收束不得发取消"


def test_a_business_error_frame_does_not_trigger_a_cancel() -> None:
    """**下游自己报的业务错误不触发取消。**

    它与断流降级产的那一帧形态相同（都是 `type=error`），语义却相反：
    远端已经自行收束、给出了它的错误结论，任务不是孤儿。对一个已终结的任务
    再发 CancelTask 是重复动作——轻则日志噪音，重则远端把它再走一遍取消流程。

    所以取消的判定要看**错误码**，不是「是不是错误帧」。

    失败条件（实测）：把消费点里的 `and result.code == CATEGORY_UNAVAILABLE`
    去掉（只判 `type == TYPE_ERROR`），业务错误帧也会触发取消，本条转红。
    **这条判据是变异验证补出来的**——去掉那个错误码判定时前五条全绿，
    说明「按错误码判定」这件事当时没有任何判据在守。
    """
    client = _BusinessErrorClient()
    coordinator = _coordinator(client)

    frames = asyncio.run(_drain(coordinator, client))

    assert [f.code for f in frames if f.type == QueryChunk.TYPE_ERROR] == [
        "AGENT_BUSINESS_ERROR"
    ], "业务错误帧应原样穿出"
    assert client.cancelled_with == [], (
        "下游自己报的业务错误不得触发取消——那个任务已经自行收束了"
    )


class _NoCancelClient:
    """只满足 `stream` 的客户端——**`cancel` 不在必需的方法面上**。

    注入的客户端由宿主提供，它只需能出流。真实踩过的形态：
    某个替身没有 `cancel`，新增的取消动作抛 `AttributeError`，
    把原始的协议错误盖掉了。
    """

    def __init__(self) -> None:
        self.remote_task_id = _REMOTE_TASK_ID

    @staticmethod
    async def stream(message, *, context_id="", metadata=None, **_kw):  # noqa: ANN001, ANN003, ANN201
        yield QueryChunk.of_event("thought", content="前半截")
        await asyncio.sleep(0)
        raise RemoteProtocolError("远端帧不合契约")


class _ExplodingCancelClient:
    """`cancel` 会抛的客户端：远端拒绝取消、网络又断了这类情形。"""

    def __init__(self) -> None:
        self.remote_task_id = _REMOTE_TASK_ID
        self.attempts = 0

    @staticmethod
    async def stream(message, *, context_id="", metadata=None, **_kw):  # noqa: ANN001, ANN003, ANN201
        yield QueryChunk.of_event("thought", content="前半截")
        await asyncio.sleep(0)
        raise RemoteProtocolError("远端帧不合契约")

    async def cancel(self) -> None:
        self.attempts += 1
        raise ConnectionResetError("取消请求发不出去")


def test_a_failing_cancel_does_not_replace_the_original_error() -> None:
    """**取消失败不得改变对外报的错误。**

    取消是清理动作，不是本次调用的结果。两种失败形态都要罩住：
    客户端**没有** `cancel` 方法，以及 `cancel` **抛异常**。

    这条是施工中实测踩出来的：新增取消后，一个只实现了 `stream` 的替身让
    `AttributeError` 盖掉了原始的协议错误，错误码从「下游违约」
    （`REMOTE_PROTOCOL_ERROR`）变成「下游联不上」（`REMOTE_UNAVAILABLE`），
    集成方据此去查下游健康状态，而真正的问题是它发的帧不合契约。

    失败条件（实测）：把 `_cancel_best_effort` 换回直接 `await client.cancel()`，
    第一种形态抛 `AttributeError`、第二种抛 `ConnectionResetError`，
    两者都不是 `RemoteProtocolError`，本条转红。
    """
    for client in (_NoCancelClient(), _ExplodingCancelClient()):
        coordinator = _coordinator(client)

        with pytest.raises(RemoteProtocolError) as caught:
            asyncio.run(_drain(coordinator, client))

        assert str(caught.value) == "远端帧不合契约", (
            f"{type(client).__name__}：取消失败盖掉了原始错误"
        )

    # 抛异常那一个确实被调用过——否则本条会退化成「没调用所以没出错」。
    exploding = _ExplodingCancelClient()
    with pytest.raises(RemoteProtocolError):
        asyncio.run(_drain(_coordinator(exploding), exploding))
    assert exploding.attempts == 1, "取消应被尝试过一次"


def test_cooperative_cancellation_is_not_caught_by_the_failure_branch() -> None:
    """**`CancelledError` 不走失败分支。**

    它继承自 `BaseException`，`except Exception` 抓不到它——这是设计而非疏漏：
    协作式取消由取消信号那条分支处理，两者混在一起会让宿主的
    `wait_for`／`task.cancel()`／`asyncio.timeout` 三种形态收到错误的语义。

    本条断言的是**它确实没被失败分支处理**：`CancelledError` 原样穿出，
    且失败分支的取消动作没有被触发（真实的取消传播走另一条路径）。

    失败条件（实测）：把失败分支的 `except Exception` 改成 `except BaseException`，
    `CancelledError` 被它接住并发一次取消，`cancelled_with` 非空，本条转红。
    """
    client = _FailingRemoteClient(exc=asyncio.CancelledError())
    coordinator = _coordinator(client)

    with pytest.raises(asyncio.CancelledError):
        asyncio.run(_drain(coordinator, client))

    assert client.cancelled_with == [], "CancelledError 不该被失败分支接住"
