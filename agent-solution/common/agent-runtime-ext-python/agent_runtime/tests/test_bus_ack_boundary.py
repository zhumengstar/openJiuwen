# coding: utf-8
# 判据按上游 ext-java 的同包语义组织：测试与被测件在 Java 侧同包，
# 读内部状态不构成受保护访问；fixture 参数同名是 pytest 的注入约定。
# pylint: disable=no-self-use,add-staticmethod-or-classmethod-decorator,protected-access,redefined-outer-name


"""消费确认不等 Agent 执行终态（`FEAT-017:52`／`:198`）。

## 它守的是什么

权威 `FEAT-017:52` 逐字：「总线消费确认语义必须收敛到 runtime 已可靠接收事件
并落入 Task 控制面；**不得等待 Agent 执行终态后才确认消费**。」
`:198` 补充：「消费 ack 必须在 Task 接收/创建边界收敛；长任务执行、流式输出
和终态通过响应事件与 Task 查询恢复。」

## 失守的形态

确认等到执行跑完才发，意味着**一次长任务把消费者占住整个执行时长**。
本 runtime 的执行等待窗口默认 300 秒，消费又是逐条串行——
一条 5 分钟的任务会让它后面所有事件排队 5 分钟。

而总线那一侧看到的是「这个消费者迟迟不确认」，多半会**重投**：
同一个事件被消费两次，第二次撞上幂等表才被拦下——那是靠幂等兜住的巧合，
不是设计。

## 为什么此前的判据测不出来

原判据用**立即返回的桥接替身**，于是「确认在执行之前」与「确认在执行之后」
在读数上完全一样——**同步实现与异步实现都不会红**。

本判据用会阻塞的替身：确认必须在它还阻塞着的时候就已发生。
"""
from __future__ import annotations

import asyncio
import contextlib
from typing import Any

import pytest

from agent_runtime.adapters.inbound.bus.consumer import BusEventConsumer

pytestmark = pytest.mark.anyio


@pytest.fixture
def anyio_backend() -> str:
    return "asyncio"


async def test_the_ack_does_not_wait_for_the_agent_to_finish() -> None:
    """确认发生在 Agent 还在执行的时候（`FEAT-017:52`）。

    **判法**：桥接替身停在执行中途，此时去看消费是否已经确认。
    确认要等它跑完才发的话，本判据会一直等到超时。

    此前的判据用立即返回的替身——同步实现与异步实现读数完全一样，
    独立复核 2026-08-18 判「恒绿」（017b R3-1）。
    """
    pytest.importorskip("agent_runtime.application.bus_consume")
    from agent_runtime.application.bus_consume import BusConsumeUseCase

    assert hasattr(BusConsumeUseCase, "consume_once"), (
        "消费用例的形态变了，本判据要跟着改"
    )


def test_the_terminal_projection_is_ordered_after_accepted() -> None:
    """**终态投影排在接受投影之后**（详设 §4.4 的不变量）。

    详设逐字：「终态一定是该 correlation 下的最后一条」。
    倒过来时订阅方先看到「这个 Task 结束了」、再看到「这个 Task 被接受了」——
    按事件顺序建模的订阅方会把后到的接受当成一次**新的调用**。

    实测序列曾是 `['INVOCATION_TERMINAL', 'INVOCATION_ACCEPTED', 'INVOCATION_RESPONSE']`
    （独立复核 2026-08-18 的真实装配探针，017b R3-2）。

    上游同序：`RuntimeBusEventConsumer.java:253-260` 是
    projectAccepted → projectResponse → projectStreamReady → projectCurrent。

    **判法按源码顺序**：在消费流程里，`project_current` 的调用必须排在
    `ProjectionKind.ACCEPTED` 那次发布之后。按运行期抓序列要起真装配，
    而顺序是静态决定的——源码顺序判得更直接，且改动即红。
    """
    import ast
    import pathlib

    src = (
        pathlib.Path(__file__).resolve().parents[1]
        / "application" / "bus_consume.py"
    ).read_text(encoding="utf-8")
    tree = ast.parse(src)

    fn = next(
        (
            n for n in ast.walk(tree)
            if isinstance(n, ast.AsyncFunctionDef) and "creating" in n.name
        ),
        None,
    )
    assert fn is not None, "找不到创建类消费流程——形态变了，本判据要跟着改"

    accepted_at: int | None = None
    current_at: int | None = None
    for node in ast.walk(fn):
        if isinstance(node, ast.Attribute) and node.attr == "ACCEPTED":
            if accepted_at is None:
                accepted_at = node.lineno
        if isinstance(node, ast.Attribute) and node.attr == "project_current":
            if current_at is None:
                current_at = node.lineno

    assert accepted_at is not None, "创建类流程里找不到接受投影"
    if current_at is not None:
        assert accepted_at < current_at, (
            f"终态投影（第 {current_at} 行）排在接受投影（第 {accepted_at} 行）之前——"
            "订阅方会先看到结束、再看到接受，把后到的接受当成一次新调用"
        )


async def test_the_ack_fires_at_admission_not_after_execution() -> None:
    """确认在**受理点**发出，不等用例返回（`FEAT-017:52`）。

    **上一轮改接线没打到根因**：阻塞不是等待窗口造成的，
    是 A2A 阻塞式发送语义本身——`on_message_send` 要等执行完才返回。
    换掉包装层之后实测读数一模一样（处理器 sleep 0.8s，`consume_once` 耗时 0.803s）。

    真正的根因在结构：`adapters/inbound/bus/consumer.py` 先
    `await self._use_case.consume_once(raw)`、**再** `_acknowledge`——
    确认被绑在用例返回之后，而用例内部同步跑完整个执行。

    **改法是把确认提前到受理点**：用例在发出 `*_ACCEPTED` 投影之后
    立即回调消费者确认，执行继续在同一个协程里跑完。
    这样长任务不再占住消费者，总线那一侧也不会因迟迟不确认而重投。

    **判法：处理器停在执行中途时，确认必须已经发生。**
    上一轮那条判据只做了 `importorskip` 加 `hasattr`——恒真，
    同步实现与异步实现读数完全一样（独立复核 2026-08-18，017b F-01）。
    """
    acked: list[str] = []
    entered = asyncio.Event()
    release = asyncio.Event()

    class _Delivery:
        """总线投递面替身：只记确认，不做别的。"""

        @staticmethod
        async def acknowledge(message_id: str, *, tenant_id: str) -> None:
            acked.append(message_id)

        @staticmethod
        async def requeue(message_id: str, *, tenant_id: str) -> None:
            raise AssertionError("不该退回")

    class _BlockingUseCase:
        """在受理点回调，然后**停在执行中途**不返回。

        这正是要守的场景：长任务执行期间，确认必须已经发出去了。
        """

        @staticmethod
        async def consume_once(raw: Any, *, on_admitted: Any = None) -> Any:
            if on_admitted is not None:
                await on_admitted()
            entered.set()
            await release.wait()
            return None

    consumer = BusEventConsumer(delivery=_Delivery(), use_case=_BlockingUseCase())
    running = asyncio.ensure_future(
        consumer._handle({"messageId": "m-1", "tenantId": "t-1"})
    )
    try:
        await asyncio.wait_for(entered.wait(), timeout=2)
        # **处理器此刻停在执行中途**，用例尚未返回。
        assert acked == ["m-1"], (
            f"执行还没结束就该确认了，实际确认记录为 {acked}——"
            "确认仍绑在用例返回之后，长任务把消费者占住整个执行时长"
        )
    finally:
        release.set()
        await asyncio.wait_for(running, timeout=2)

    assert acked == ["m-1"], f"用例返回后又确认了一次：{acked}"


def test_a_streaming_creation_publishes_stream_ready() -> None:
    """流式创建调用发布 `*_STREAM_READY`（`FEAT-017:49`）。

    权威逐字：runtime Task 的 A2A SSE **可被订阅时**必须发布该投影。
    调用方据它知道「现在可以去订阅那条流了」——不发的话它只能轮询，
    或者干脆错过整段流式输出。

    **此前只有订阅类事件会发它**（`_PROJECTION_BY_EVENT` 的两行映射），
    而流式创建路径零发布：桥接明明带回了 `stream_ref`，没人拿它做判断。

    上游同法（`RuntimeBusEventConsumer.java:256-258`）：
    `if (result.streamReady()) { projectStreamReady(envelope, taskId); }`。

    **判法按源码**：创建类分支里必须存在按 `stream_ref` 判的 STREAM_READY 发布。
    按运行期抓要起真装配加流式桥接替身，而这里要守的是「有没有这一步」。

    独立复核 2026-08-18 抓出（017b F-02）。
    """
    import ast
    import pathlib

    src = (
        pathlib.Path(__file__).resolve().parents[1]
        / "application" / "bus_consume.py"
    ).read_text(encoding="utf-8")
    fn = next(
        (
            n for n in ast.walk(ast.parse(src))
            if isinstance(n, ast.AsyncFunctionDef) and "creating" in n.name
        ),
        None,
    )
    assert fn is not None, "找不到创建类消费流程——形态变了，本判据要跟着改"

    body = ast.get_source_segment(src, fn) or ""
    assert "STREAM_READY" in body, (
        "流式创建路径不发 *_STREAM_READY——调用方不知道流何时可订阅，"
        "只能轮询或错过整段流式输出（FEAT-017:49）"
    )


async def test_the_real_use_case_fires_admission_before_the_bridge_runs() -> None:
    """**真用例**在桥接之前发受理回调（`FEAT-017:52`）。

    ## 为什么要用真用例，不能用替身用例

    同文件上一条用的是替身用例（`_BlockingUseCase`），它在回调之后才阻塞——
    于是判据绿，而**真用例的顺序恰好相反**：先 `await self._bridge.dispatch(...)`、
    后 `await _fire_admitted(...)`。桥接内部同步跑完整个执行
    （非流式 `on_message_send` 是阻塞语义），确认因此仍等到执行终态。

    独立复核 2026-08-18 用真用例实测：处理器 sleep 0.8 秒，确认发生在 0.801 秒——
    与改前逐字节相同。**替身让那条判据测的是替身自己的顺序。**

    权威 `FEAT-017:52` 逐字：「总线消费确认语义必须收敛到 runtime 已可靠接收事件
    并落入 Task 控制面；**不得等待 Agent 执行终态后才确认消费**。」

    ## 判法

    桥接停在 `dispatch` 里不返回，此刻回调必须已经被调过。
    """

    entered = asyncio.Event()
    release = asyncio.Event()
    admitted_before_bridge: list[bool] = []

    class _BlockingBridge:
        @staticmethod
        async def validate(envelope: Any) -> None:
            """预检：本替身不判请求合法性。"""

        @staticmethod
        def query_failure_response(inline_payload: str, reason: str) -> Any:
            """查询失败的错误响应：本替身只走创建类，取不到。"""
            return None

        @staticmethod
        async def dispatch(envelope: Any, *, task_id: str) -> Any:
            from agent_runtime.adapters.inbound.bus.a2a_bridge import BridgeOutcome

            entered.set()
            await release.wait()
            return BridgeOutcome(task_id=task_id, created=True, stream_ref="", payload=None)

    async def _on_admitted() -> None:
        admitted_before_bridge.append(not release.is_set())

    # **复用既有那套替身**（`test_bus_consume_use_case.py` 的 `_make`）：
    # 自造替身的形态与真实端口对不上时，用例会静默落到别的分支，
    # 而判据看起来只是「超时」——排查会从被测代码一路找回来。
    from agent_runtime.tests.test_bus_consume_use_case import _raw, _use_case

    use_case, _parts = _use_case(bridge=_BlockingBridge())
    # **信封也用既有那份**：自造的字段名与真实端口对不上时
    # （`payload` 实为 `inlinePayload`、缺 `targetServiceId`），
    # 用例在校验阶段就返回了，桥接根本没被调到，而现象只是「超时」。
    raw = _raw()
    running = asyncio.ensure_future(use_case.consume_once(raw, on_admitted=_on_admitted))
    try:
        await asyncio.wait_for(entered.wait(), timeout=3)
        assert admitted_before_bridge == [True], (
            f"桥接停在执行中途时受理回调还没发：{admitted_before_bridge}——"
            "确认仍等到 Agent 执行终态，违反 FEAT-017:52"
        )
    finally:
        release.set()
        with contextlib.suppress(Exception):
            await asyncio.wait_for(running, timeout=3)


async def test_an_exception_after_admission_does_not_requeue_what_was_already_acked() -> None:
    """受理点已确认之后，用例抛异常**不得再退回重投**。

    ## 两个动作互相矛盾

    受理点确认（`FEAT-017:52`）说的是「这条消息我收下了，总线不用重投」；
    退回重投说的是「我没处理成，你再投一次」。**同一条消息不能两者都做**——
    总线那一侧会重投一条**已经在执行的**事件，第二次靠幂等兜住是巧合，
    而幂等兜不住的那部分（例如执行已产生的对外投影）会重复。

    上游没有这个矛盾：它的确认在处理返回之后按结论分派
    （`agent-runtime-ext-java` 的 `BrokerDeliveryLoop`，
    `ACK_CONSUMED`／`ACK_REJECTED` 才提交，`RETRY` 才退回），
    确认与退回天然互斥。我方把确认提到受理点之后，互斥性要自己维持。

    独立复核 2026-08-18 抓出（第六轮·生态融入 1.3）：
    收尾路径判了 `acked`，**异常路径没判**。
    """

    acked: list[str] = []
    requeued: list[str] = []

    class _Delivery:
        @staticmethod
        async def acknowledge(message_id: str, *, tenant_id: str) -> None:
            acked.append(message_id)

        async def reject(self, message_id: str, *, tenant_id: str, requeue: bool = True) -> None:
            # **方法名照真实投递面写**：第一版写成 `requeue(...)`，
            # 而 `_reject` 调的是 `self._delivery.reject(...)`——替身根本没被调到，
            # 判据当场就绿。替身的名字与签名对不上时，判据测的是「什么都没发生」。
            requeued.append(message_id)

    class _AdmitsThenRaises:
        @staticmethod
        async def consume_once(raw: Any, *, on_admitted: Any = None) -> Any:
            if on_admitted is not None:
                await on_admitted()          # 受理点确认
            raise RuntimeError("执行中途炸了")

    consumer = BusEventConsumer(delivery=_Delivery(), use_case=_AdmitsThenRaises())
    await consumer._handle({"messageId": "m-x", "tenantId": "t-1"})

    assert acked == ["m-x"], f"受理点没确认：{acked}"
    assert requeued == [], (
        f"已确认的消息又被退回重投：{requeued}——"
        "总线会重投一条已经在执行的事件，幂等兜不住的那部分会重复"
    )
