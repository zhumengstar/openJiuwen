# coding: utf-8
# pytest 类式判据与端口替身：判据方法与替身方法实现的是协议契约，
# 必须保持实例方法——上游 Java 侧实现接口的方法同样不能是 static（G.CLS.07 对其不成立）。
# pylint: disable=no-self-use,add-staticmethod-or-classmethod-decorator


"""协作式取消经真实链路走到对外 wire 的判据（对外兼容 · 依赖倒置）。

## 它锁的是什么

用户在批次执行期取消一轮对话时，在途的远端成员必须以**取消态**收敛，
对外发存量那一帧 `{"event":"node_end","status":"cancelled","reason":"用户取消"}`。

修前这条链路在两处同时断着：

- **触发器不在契约里**：成员调用探测 `coordinator.cancelled`，而它的声明类型
  `RemoteAgentCaller`（`agent_runtime/ports/remote.py`）只声明了 `call` 一个方法。
  照端口写出来的宿主实现没有那个属性，属性探测恒取默认值，取消被读成正常结束。
- **链路没接通**：编排层的在途流句柄（`application/active_streams.py` 的
  `StreamHandle`）只被主流消费循环用，批次这一段不看它，协调器的取消位在生产代码里
  **零调用点**。于是取消发生时远端成员照跑到完，各自归结为**完成**，
  半截内容当完整答复送出去。

## 期望值来源（三方同向，不由被测代码推出）

- **权威** `Technical-AF/docs/develop/02-features/FEAT-002-heterogeneous-agent-framework-compatibility.md`
  的「协作式取消」MUST：取消「通过 `QueryStreamObserver.isCancelled()` 轮询实现，
  adapter 在流式循环中定期检查该标志」——**标志的载体是随调用传入的参数**。
- **上游** `openJiuwen/agent-runtime-java/service/agent-service-app/src/main/java/
  com/openjiuwen/service/app/controller/a2a/client/RemoteAgentCaller.java:59-60`：
  `callOutcome(RemoteCall, QueryStreamObserver, Consumer<String>)` 的第二参正是该
  observer；同文 `:51-52` 另有 MUST「the future MUST be cancelable — the coordinator
  cancels it when the caller cancels the batch」。
- **存量** `.legacy-oracle/applications/a2a_service/orchestrator/
  handlers/remote_agent_handler.py:849-854`：`cancel_event.is_set()` 时发
  `{"event":"node_end","status":"cancelled","reason":"用户取消"}`。该 `cancel_event`
  同样是**逐次调用传入的参数**（同文 `:433-437` 按会话键取一个、发给该轮全部子调用），
  不是处理件的实例属性。

## 为什么整条链路都用真件

只有远端 client（外部世界的边界）与处理器（被托管方）是替身。协调器、单成员调用器、
批次执行件、编排层全部是生产实现，取消也从**生产的取消入口**发起
（`ServeOrchestrator.active_streams.cancel(会话标识)`，即 REST 与标准协议两个
`cancel` 端点落到的那一个）。

独立复核实测过替身版判据的代价：用一个直接返回既定落态的批次执行件替身时，
把生产侧的取消属性改名，1958 条判据一条不红——那种判据锁的是替身自己的返回值。

## 每条判据怎样会失败

- 编排层不再把在途流句柄递给批次（`serve.py` 的 `cancel_signal=handle`）→ 第一、三条红
- 批次或成员调用不再透传该标志 → 第一、三条红
- 成员调用把取消归结成完成 → 第一条红
- 协调器消费点不再检查该标志 → 第二条红（远端帧继续流出、级联取消不发）
- 取消的对外词表被改（`cancelled` / `用户取消`）→ 第一条红
"""
from __future__ import annotations

import asyncio
from typing import Any, Optional

from agent_runtime.adapters.inbound.rest.mobile_bank import MobileBankChannel
from agent_runtime.adapters.outbound.remote.batch_runner import RemoteBatchExecutor
from agent_runtime.adapters.outbound.remote.config import (
    RemoteAgentConfig,
    RemoteEndpoint,
)
from agent_runtime.adapters.outbound.remote.coordinator import RemoteCallCoordinator
from agent_runtime.adapters.outbound.remote.directory import RemoteAgentDirectory
from agent_runtime.adapters.outbound.remote.member_caller import RemoteMemberCaller
from agent_runtime.application.serve import ServeOrchestrator
from agent_runtime.domain.context import ServeRequest
from agent_runtime.domain.remote.delegation import RemoteDelegation
from agent_runtime.domain.result import QueryChunk
from agent_runtime.tests.doubles import ConformingHandler

SUB_TASK_PATH_META_KEY = ServeRequest.SUB_TASK_PATH_META_KEY

#: 本轮的会话标识。取消按会话维度发起（`serve.py` 的 `_key`）。
_CONVERSATION = "conv-cancel-1"


class _RemoteClientDouble:
    """远端 A2A 客户端替身——**链路上唯一的外部世界边界**。

    产两帧业务输出。可选地在第一帧之后回调一次，供判据在「批次执行期」这个
    确切时点发起取消：取消发生在批次开始之前是另一回事（编排层在
    `serve.py` 进批次前已判过一次），本判据要的正是它之后。
    """

    def __init__(self, *, after_first_chunk: Optional[Any] = None) -> None:
        self._after_first_chunk = after_first_chunk
        self.cancelled = False

    async def stream(self, message, *, context_id="", metadata=None, **_kw):  # noqa: ANN001, ANN003, ANN201
        yield QueryChunk.of_event("thought", content="前半截")
        if self._after_first_chunk is not None:
            self._after_first_chunk()
        # 让出一次，使取消置位在下一次消费点之前生效。
        await asyncio.sleep(0)
        yield QueryChunk.of_event("thought", content="后半截")
        yield QueryChunk.of_completion()  # 远端完成：真实传输件对 COMPLETED 产完成信号（待修清单 N93）

    async def cancel(self) -> None:
        self.cancelled = True


class _DelegatingHandler(ConformingHandler):
    """产出一次远端委派的处理器替身。"""

    agent_id = "root-agent"

    async def stream_query(self, request):  # noqa: ANN001, ANN202
        if request.is_resume:
            yield QueryChunk.of_final_answer("父答")
            return
        yield QueryChunk.of_interrupt(
            delegation=RemoteDelegation(
                tool_call_id="call-1", agent_id="planner", node_id="n1"
            )
        )


def _run(*, cancel_midway: bool) -> tuple[list[dict[str, Any]], _RemoteClientDouble]:
    """跑一轮完整链路，返回自定义 REST 出口上的全部帧与那个远端客户端替身。

    `cancel_midway` 为真时，在远端产出第一帧之后经**生产的取消入口**取消本会话。
    """
    async def _go() -> tuple[list[dict[str, Any]], _RemoteClientDouble]:
        orchestrator: ServeOrchestrator

        def _cancel_now() -> None:
            orchestrator.active_streams.cancel(_CONVERSATION)

        client = _RemoteClientDouble(
            after_first_chunk=_cancel_now if cancel_midway else None
        )
        coordinator = RemoteCallCoordinator(
            RemoteAgentConfig(
                endpoints=(RemoteEndpoint("planner", "https://planner/a2a/"),)
            ),
            _directory(),
            lambda url, **_: client,
        )
        member_caller = RemoteMemberCaller(coordinator)
        executor = RemoteBatchExecutor(member_caller)
        executor.attach_caller(member_caller)
        orchestrator = ServeOrchestrator(_DelegatingHandler(), batch_runner=executor)

        request = ServeRequest(
            conversation_id=_CONVERSATION,
            metadata={SUB_TASK_PATH_META_KEY: ["root-agent"]},
        )
        channel = MobileBankChannel()
        frames: list[dict[str, Any]] = []
        async for chunk in orchestrator.stream_query(request):
            envelope = channel.format_event(
                chunk, agent_id="agent-x", conversation_id=_CONVERSATION, elapsed=0.1
            )
            if envelope is not None:
                frames.append(envelope["custom_rsp_data"])
        return frames, client

    return asyncio.run(_go())


def _directory() -> RemoteAgentDirectory:
    d = RemoteAgentDirectory()
    d.mark_available("planner", "https://planner/a2a/", [{"id": "plan"}])
    return d


def _end_frame(frames: list[dict[str, Any]]) -> dict[str, Any]:
    """取那一帧收敛边界的**内层载荷**。

    存量的子任务帧是两层：外层 `{event: sub_task, sub_task_path, node_kind, data}`，
    生命周期语义在内层 `data` 里（`{event: node_end, status, ...}`）。
    在外层找 `node_end` 恒取不到——外层的 `event` 永远是 `sub_task`。
    """
    inners = [f.get("data") for f in frames]
    ends = [
        inner for inner in inners
        if isinstance(inner, dict) and inner.get("event") == "node_end"
    ]
    assert len(ends) == 1, f"一个成员应恰有一帧收敛边界，实得 {len(ends)}：{frames}"
    return ends[0]


def test_cooperative_cancel_lands_as_cancelled_on_the_wire() -> None:
    """批次执行期取消 → 对外收敛边界是存量那一帧取消，不是完成。

    **这是本组的主判据**：它一条同时锁住编排层的递交、批次与成员调用的透传、
    成员调用的归结、以及对外词表四段。任一段断开，落态都会回到 `done`。
    """
    frames, _ = _run(cancel_midway=True)
    end = _end_frame(frames)

    assert end.get("status") == "cancelled", (
        f"批次执行期取消后，对外收敛边界的落态应是 `cancelled`，实得 {end.get('status')!r}。"
        f"落成 `done` 意味着集成方收到一个成功信号与一段半截文本，无从知道这一轮被取消过。"
        f"整帧：{end}"
    )
    assert end.get("reason") == "用户取消", (
        f"取消帧的情境键应是存量的 `reason: 用户取消`，实得 {end!r}"
    )


def test_the_same_path_without_cancel_lands_as_done() -> None:
    """同一条链路不取消时落 `done`——锁住「是标志决定落态」这一条因果。

    没有这条对照，主判据可以被一个恒发取消帧的实现骗过去。
    """
    frames, client = _run(cancel_midway=False)
    end = _end_frame(frames)

    assert end.get("status") == "done", (
        f"未取消的成员应以完成态收敛，实得 {end.get('status')!r}：{end}"
    )
    assert client.cancelled is False, "未取消时不该向远端发级联取消"


def test_cancel_cascades_to_the_remote() -> None:
    """取消经协调器的消费点级联到远端——远端任务不被留成孤儿。

    权威对承诺强度的限定是「至少阻止 runtime 继续消费」，级联属尽力而为；
    但本仓的协调器实现承诺发它（`coordinator.py` 消费点的 `await client.cancel()`），
    这条判据锁住那个承诺不被悄悄撤掉。
    """
    _, client = _run(cancel_midway=True)
    assert client.cancelled is True, (
        "取消后应向远端发级联取消，实测未发——远端任务会被留成孤儿"
    )


def test_the_signal_reaches_the_port_boundary() -> None:
    """取消标志确实穿到了端口那一层，且穿过去的是**同一个对象**而非它的当时取值。

    ## 为什么单独锁这一条

    上面三条都从对外落态反推，而落态还受成员调用的归结逻辑影响。这一条直接钉在
    端口边界上：编排层递交、批次透传、成员调用透传，三段任一断开它都转红，
    与归结逻辑无关。

    ## 为什么断「同一个对象」

    传取值而非对象时，取值在传参那一刻恒为假——取消发生在批次开始之后的那一整类
    情形会被静默排除，而那恰是唯一需要它的情形。此时上面三条仍可能因别的原因转红，
    唯独这一条指得出真正的断点。
    """
    seen: list[Any] = []

    async def _go() -> None:
        orchestrator: ServeOrchestrator

        class _Recording:
            """记录端口收到的取消标志的协调件——**按端口的方法面写**，不多不少。"""

            async def call(  # noqa: ANN201
                self, agent_id, message, *, context_id="", metadata=None,  # noqa: ANN001
                session_context=None, on_remote_task_id=None, cancel_signal=None,  # noqa: ANN001
                event_rail=None, parts=(), task_id="",  # noqa: ANN001
            ):
                seen.append(cancel_signal)
                yield QueryChunk.of_final_answer("远端结果")
                yield QueryChunk.of_completion()  # 远端完成：真实传输件对 COMPLETED 产完成信号（待修清单 N93）

        member_caller = RemoteMemberCaller(_Recording())
        executor = RemoteBatchExecutor(member_caller)
        executor.attach_caller(member_caller)
        orchestrator = ServeOrchestrator(_DelegatingHandler(), batch_runner=executor)
        request = ServeRequest(
            conversation_id=_CONVERSATION,
            metadata={SUB_TASK_PATH_META_KEY: ["root-agent"]},
        )
        async for _ in orchestrator.stream_query(request):
            pass
        # 流结束后句柄已注销，但判据持有的仍是同一个对象，可据它验证身份。
        assert seen, "端口一次都没被调到"

    asyncio.run(_go())

    assert seen and seen[0] is not None, (
        "端口收到的取消标志是 None——编排层、批次或成员调用之中有一段没有透传它。"
        "此时协作式取消在生产上全程失效，且没有任何信号"
    )
    assert hasattr(seen[0], "cancelled"), (
        f"穿到端口的应是取消标志对象本身（带 `cancelled` 成员），实得 {seen[0]!r}——"
        "传取值会把「取消发生在批次开始之后」这一整类情形静默排除"
    )


def test_a_caller_that_only_takes_kwargs_is_refused_at_wiring() -> None:
    """装配期拒收「只有 `**kwargs`、不显式声明取消标志」的调用器。

    ## 为什么 `**kwargs` 必须判为不接受

    独立复核用一个带 `**kwargs` 的调用器装上去，走完真实链路到出口，
    对外帧是 `{"event":"node_end","status":"done","content":"半截"}`——
    **与本组要修的那个缺陷修前一字不差**。签名带 `**kwargs` 只说明「不会因为多一个
    参数而抛」，不说明「拿到之后会看它」；必需契约要的是后者，而它在签名层面不可证。

    这一条与转发钩子（`on_output`）的判法**相反**，分野在缺失的后果：
    钩子被忽略只少几帧过程输出，取消标志被忽略产生错误的对外落态。
    """
    import pytest

    async def _kwargs_only_caller(delegation, member_ctx, **_kw):  # noqa: ANN001, ANN003, ANN202
        return None

    executor = RemoteBatchExecutor(_kwargs_only_caller)
    with pytest.raises(TypeError) as caught:
        executor.attach_caller(_kwargs_only_caller)
    assert "cancel_signal" in str(caught.value), (
        f"拒收理由里应点名缺的是哪个参数，实得：{caught.value}"
    )


def test_an_explicitly_declaring_caller_is_accepted() -> None:
    """显式声明取消标志的调用器照常装上——锁住上一条不是「一律拒收」。

    没有这条对照，把校验写成无条件抛同样能让上一条通过。
    """
    async def _declaring_caller(delegation, member_ctx, *, cancel_signal=None):  # noqa: ANN001, ANN202
        return None

    executor = RemoteBatchExecutor(_declaring_caller)
    executor.attach_caller(_declaring_caller)  # 不抛即通过


def test_the_stream_handle_satisfies_the_port_protocol() -> None:
    """编排层的在途流句柄满足端口那份取消标志协议。

    ## 它锁的是端口声明与生产实参之间那条缝

    `CancellationSignal` 声明的成员名一改（如 `cancelled` → `is_cancelled`），
    `StreamHandle` 立刻不再满足它——而在此判据之前，改端口成员名
    **1963 条判据一条不红**：那份协议只是类型注解与文档，产品代码里零个
    `isinstance` 检查点，没有任何东西看着「端口声明的名字」与「生产实际读的名字」
    是不是同一个。

    与 `authority` 门禁的方向互补：那道守的是「生产探测的属性、端口有没有声明」，
    本条守的是反方向——端口声明了，生产上唯一的实参还满不满足它。
    """
    from agent_runtime.application.active_streams import StreamHandle
    from agent_runtime.ports.remote import CancellationSignal

    handle = StreamHandle("conv-x")
    assert isinstance(handle, CancellationSignal), (
        "在途流句柄不再满足 `CancellationSignal`——端口声明的成员名与句柄提供的对不上。"
        "它是生产上唯一被递进批次的取消标志实参，对不上即协作式取消全程失效"
    )
