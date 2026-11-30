# coding: utf-8

"""远端经线路送来的结局如何回灌给本地智能体：终态、流内错误、断流后查终态（FEAT-004，待修清单 N63、N71、N72、N77、N79、N88、N89、N90、N91、N92、N93、N94、N97）。

## 判什么

远端 A2A 智能体以某种方式结束一次委派，本地智能体被恢复时拿到的回灌值：

1. 远端以取消、拒绝终态结束 → 结构化失败，类别照上游 `resultCategory`（N63）；
2. 远端受理后在流里回 JSON-RPC 错误 → 不当断流进降级，照上游按原文归限流、协议错误或不可用（N72）；
3. 断流后按远端任务标识查终态取回的数据片段 → 整数照 JSON 原样，不因 protobuf 变成浮点（N71）。
4. 远端以要求鉴权结束 → 与要求输入同归等待，父任务停在要求输入、成员可续接（N77）。
5. 远端状态消息由多个片段组成 → 取全部文本片段依次拼接，不只取第一个（N77）。
6. 断流后重订阅时远端回 JSON-RPC 错误 → 照上游归限流或不可用、文案抹掉前缀与地址，不向远端发取消（N77）。
7. 同上，错误码是协议库认得、构造成具名异常的那几个 → 同样归类，不当瞬时故障重试；参数不合法（-32602）除外，
   协议库服务端以它拒绝订阅已结束的任务，与「不支持」一样立即落到查终态取回结果（N79、N88）。
8. 断流后查终态时远端回 JSON-RPC 错误 → 按远端原文归类回灌，不吞成「无法恢复」；「不支持」除外（N89）。
9. 断流后查到的远端任务落在失败、取消、拒绝或中断态 → 与流不断时同一个结局，不发取消（N90）。
10. 远端以任务对象或消息作答（流式首帧，或卡片不声明流式时的应答）→ 照上游逐态给出结局（N92）。
11. 远端流正常结束而没给终态 → 成员失败、类别不可用，不论之前产出过什么（N93）。
12. 远端流了普通产物后完成 → 回灌产物的业务文本，状态消息文本只在没有产物时回落（N94）。
13. 流式时远端以任务对象报告状态 → 父流上同样投一帧下游状态，非流式应答不投（N97）。

## 装配

父侧是生产装配：`create_a2a_app` + `build_remote_coordinator` + `build_remote_batch_runner`，经 httpx 走真实
JSON-RPC 客户端。远端这一侧按脚本回事件流——远端是别人的服务，它送来什么由它决定，脚本只替它说话；
卡片取自真 `create_a2a_app`。唯一的替身是本地智能体：委派一次，续接时记下回灌值。

## 期望值从哪来（不由被测代码推出）

上游 `openJiuwen/agent-runtime-java` `origin/develop`（41e8543b）
`service/agent-service-app/src/main/java/com/openjiuwen/service/app/`：

- `controller/a2a/client/A2ARemoteAgentClient.completeTaskOutcome`：终态非完成时结果文本取状态消息文本，
  空白取任务产物文本；`completeOutcomeOnStreamEnd` 把流内错误原样 `completeExceptionally`；
- `orchestrator/RemoteInvocationBatchMapper.applyOutcome`：非完成终态 `fail(FAILED, resultCategory(state),
  文本空白则 "Remote task did not complete")`；异常按 `isRateLimited`／`isProtocolFailure` 归
  `REMOTE_RATE_LIMITED`／`REMOTE_PROTOCOL_ERROR`，其余 `REMOTE_UNAVAILABLE`，文案 `safeMessage`；
- `resultCategory`：`TASK_STATE_FAILED` 为 `REMOTE_BUSINESS_FAILURE`，其余为 `"REMOTE_" + 状态名去前缀`；
- `toolResult`：`{ok:false, code, message, remoteAgentId}`，有远端自报失败描述时另带 `remoteError`；
- a2a-java-sdk 1.0.0.Final `JsonUtil` 以 `ToNumberPolicy.LONG_OR_DOUBLE` 读数字（类文件核实）：`7` 读成整数，
  `A2aPartContent.extract` 以 Gson 写回 `7`。
"""
from __future__ import annotations

import functools

import pytest

pytest.importorskip("a2a", reason="裸环境无 a2a-sdk")
pytest.importorskip("httpx", reason="裸环境无 httpx")
pytest.importorskip("sse_starlette", reason="裸环境无 sse-starlette")

from a2a.server.tasks import InMemoryTaskStore  # noqa: E402

from agent_runtime.adapters.outbound.remote import coordinator as coordinator_module  # noqa: E402
from agent_runtime.adapters.outbound.remote import resilient_stream  # noqa: E402


@pytest.fixture
def no_backoff(monkeypatch: pytest.MonkeyPatch) -> list[float]:
    """降级件的退避照形状发生、不真等（与 `test_first_delivery_transport_resend.py` 同法）。"""
    recorded: list[float] = []

    async def _record(seconds: float) -> None:
        recorded.append(seconds)

    monkeypatch.setattr(
        coordinator_module, "stream_with_fallback",
        functools.partial(resilient_stream.stream_with_fallback, sleep=_record),
    )
    return recorded


# ── 三 · 数据片段里的整数照 JSON 原样回灌（待修清单 N71）────────────────────


# ── 七 · 状态消息的文本取全部文本片段（待修清单 N77）────────────────────


# ── 十五 · 流式时任务对象同样投状态帧（待修清单 N97）──────────────────────────


def test_the_continuation_entry_refuses_a_request_handler_without_the_active_task_registry() -> None:
    """续跑入口依赖协议库请求处理器的私有在途任务登记表；缺了它在构造时就拒绝，不等第一个回调落定。

    协议库（钉在 `a2a-sdk==1.0.0`）没有不带消息重入任务的公开入口，只能取私有字段 `_active_task_registry`。
    期望：真实的 `DefaultRequestHandlerV2` 照常构造；没有该字段的处理器构造即抛 `TypeError`。
    怎样会失败：检查放在续跑时（修前形态）——构造照常通过，升级协议库后字段改名要到第一个推送回调落定、
    在后台任务里 `getattr` 失败才暴露，只留一行错误日志。
    """
    from a2a.server.agent_execution import AgentExecutor
    from a2a.server.request_handlers import DefaultRequestHandlerV2
    from a2a.types.a2a_pb2 import AgentCard

    from agent_runtime.adapters.call_context import system_call_context
    from agent_runtime.adapters.inbound.a2a.executor import A2ATaskContinuation

    class _Executor(AgentExecutor):
        async def execute(self, context, event_queue) -> None:  # noqa: ANN001
            return None

        async def cancel(self, context, event_queue) -> None:  # noqa: ANN001
            return None

    store = InMemoryTaskStore()
    handler = DefaultRequestHandlerV2(agent_executor=_Executor(), task_store=store, agent_card=AgentCard(name="p"))
    A2ATaskContinuation(handler, store, system_call_context)

    class _NoRegistry:
        pass

    with pytest.raises(TypeError):
        A2ATaskContinuation(_NoRegistry(), store, system_call_context)
