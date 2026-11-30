# coding: utf-8
# 判据按上游 ext-java 的同包语义组织：测试与被测件在 Java 侧同包，
# 读内部状态不构成受保护访问；fixture 参数同名是 pytest 的注入约定。
# pylint: disable=redefined-outer-name


"""远端成员的过程输出在两条入口都出帧的判据（对外兼容 · 生态融入）。

## 它锁的是什么

远端委派期间，被委派方的每一帧过程输出都要经父 runtime 转给客户端。
修前**两条入口各丢一半**：

- 标准 A2A 入口：`remote_agent_output` 落进状态映射的兜底分支（无对应状态 → `None`），
  **整类帧被静默丢弃**，客户端在整个委派窗口里看不到任何进展
- 自定义 REST 入口：帧在，但内层只剩正文——事件名落到兜底值 `thought`、
  `data` 恒空、插件位恒空、层级路径丢了父前缀

三方对照下这两处都无依据：

- 上游为该帧专门写了映射（`openJiuwen/agent-runtime-java/service/agent-service-app/
  src/main/java/com/openjiuwen/service/app/controller/a2a/ChunkMapper.java:40-44`：
  正文作片段值、来源挂进片段元数据的 `_remote_invocation` 键）
- 存量把该帧入事件队列（`.legacy-oracle/applications/a2a_service/
  orchestrator/handlers/remote_agent_handler.py:566-568`），逐帧转发时把**远端原始帧整个**
  作为内层载荷（同文 `:964`），路径是「父路径 + 本跳标识」（同文 `:811`），
  内层各键的读法见 `.legacy-oracle/applications/a2a_service/channels/mobile_bank_channel.py:195-206`

## 两条入口对齐的对象不同，这不是不一致

标准 A2A 入口照上游（存量在这一侧没有可比对的形态——它那条队列上的帧
由自定义 REST 的投影规则消费）；自定义 REST 入口照存量。
每条出口各自对齐有基线的那一方，正是根设计对「内部取值对齐上游、对外形态对齐存量」
的分工（`internal/develop/03-architecture/L2-Low-Level-Design/agent-runtime/L2-overview.md:163`）。

## 每条判据怎样会失败

- 标准入口重新丢弃该类帧 → 第一条红
- 片段元数据不带来源 → 第二条红
- 远端帧的事件名／其余载荷／插件位在转发时被丢 → 第三条红
- 内层退回只带正文 → 第四条红
- 层级路径退回只带本跳 → 第五条红
"""
from __future__ import annotations

import asyncio
import pathlib
from typing import Any, cast

from a2a.types.a2a_pb2 import TaskArtifactUpdateEvent

from agent_runtime.adapters.inbound.a2a.chunk_mapper import REMOTE_INVOCATION_META_KEY
from agent_runtime.adapters.inbound.a2a.executor import A2AAgentExecutor
from agent_runtime.adapters.inbound.rest.mobile_bank import MobileBankChannel
from agent_runtime.application.serve import ServeOrchestrator, _remote_frame_of
from agent_runtime.domain.context import ServeRequest
from agent_runtime.domain.remote.delegation import (
    OUTCOME_COMPLETED,
    MemberOutcome,
    RemoteDelegation,
)
from agent_runtime.domain.result import QueryChunk
from agent_runtime.tests.doubles import ConformingHandler, FakeRequestContext, RecordingEventQueue

SUB_TASK_PATH_META_KEY = ServeRequest.SUB_TASK_PATH_META_KEY


#: 远端成员产出的那一帧的原始形态。事件名、其余载荷、插件位各占一样——
#: 少任何一样，对应那条断言就失去区分力。
_REMOTE_FRAME: dict[str, Any] = {
    "type": "tool_start", "content": "正在查询", "data": {"tool": "balance"}, "plugin": "bank",
}


class _DelegatingHandler(ConformingHandler):
    """产出一次远端委派的处理器替身。"""

    agent_id = "root-agent"

    async def stream_query(self, request):  # noqa: ANN001, ANN202
        if request.is_resume:
            yield QueryChunk.of_final_answer("父答")
            return
        yield QueryChunk.of_interrupt(
            delegation=RemoteDelegation(
                tool_call_id="call-1", agent_id="sub-agent", node_id="n1"
            )
        )


def _real_runner(*, max_call_depth: int = 3, concurrency: int = 4, queue_limit: int = 256):
    """**真实的批次执行件**，只把最外层的成员调用器换成替身。

    ## 为什么不用执行件替身

    发起边界帧的产出点在执行件内部（`agent_runtime/adapters/outbound/remote/
    batch_runner.py` 的 `_lifecycle_start_chunk`）——它必须在**成员真正被发起**
    的那一行发，因为深度超限与预算超限的成员根本走不到那里。
    用执行件替身就把这段准入逻辑整个换掉了，判据于是测不到「谁该发、谁不该发」。

    独立复核实测过这个形态的代价：替身版判据对「跳过的成员也发了帧」零反应。
    """
    from agent_runtime.adapters.outbound.remote.batch_runner import RemoteBatchExecutor

    async def _caller(delegation, member_ctx, on_output=None, cancel_signal=None):  # noqa: ANN001, ANN202
        if on_output is not None:
            on_output(
                delegation,
                QueryChunk.of_event(
                    str(_REMOTE_FRAME["type"]),
                    content=str(_REMOTE_FRAME["content"]),
                    data=dict(_REMOTE_FRAME["data"]),
                    plugin=str(_REMOTE_FRAME["plugin"]),
                ),
            )
        return MemberOutcome(
            tool_call_id=delegation.tool_call_id,
            outcome=OUTCOME_COMPLETED,
            content="远端结果",
        )

    executor = RemoteBatchExecutor(
        _caller, concurrency=concurrency, queue_limit=queue_limit, max_call_depth=max_call_depth
    )
    # **转发能力按签名在装配期判一次**（`attach_caller` 的说明），构造时不判——
    # 不回填的话 `_caller_forwards` 恒假，过程输出一帧都不会转发。
    executor.attach_caller(_caller)
    return executor


def _is_lifecycle(chunk: QueryChunk) -> bool:
    """是不是成员的生命周期边界帧（`node_start` / `node_end`）。

    它们与过程输出走同一条帧类型，故按内层事件名区分——本判据要的是过程输出那一种。
    """
    source = chunk.data.get("source")
    return isinstance(source, dict) and (source.get("event") or source.get("type")) in ("node_start", "node_end")


def _remote_output() -> QueryChunk:
    """从**真实转发路径**取那一帧，不复刻它。

    ## 为什么不能自己构造

    上一版在这里照着转发点的写法造了一个等价的帧——于是判据绕过了被验的那一段：
    实测变异「转发只带正文」与「路径退回只带本跳」双双**不转红**。
    复刻一段代码来喂判据，等于把那段代码从考核面里摘出去。

    此处让编排层真的跑一次委派，从父流里捞出那一帧。
    """
    async def _run() -> QueryChunk:
        orchestrator = ServeOrchestrator(
            _DelegatingHandler(), batch_runner=_real_runner()
        )
        request = ServeRequest(
            conversation_id="conv-1",
            # 父路径经请求上下文传下来——`ServeOrchestrator` 在发起委派时
            # 把它填进每个委派件（`agent_runtime/application/serve.py:124-125`）。
            metadata={SUB_TASK_PATH_META_KEY: ["root-agent"]},
        )
        async for chunk in orchestrator.stream_query(request):
            if chunk.type == QueryChunk.TYPE_REMOTE_AGENT_OUTPUT and not _is_lifecycle(chunk):
                return chunk
        raise AssertionError("父流里没有远端过程输出帧——转发钩子没接上")

    return asyncio.run(_run())


def _executor_events() -> list:
    """走**真实执行器**跑一次委派，取它入队的全部事件。

    ## 为什么不直接调映射函数

    上一版这条判据直接调 `remote_output_to_artifact_event`，于是执行器里
    「这类帧走哪个分支」根本不在考核面上——实测变异「标准入口重新丢弃该类帧」
    **不转红**。映射函数是对的，而丢弃发生在它之前。
    """
    executor = A2AAgentExecutor(
        ServeOrchestrator(_DelegatingHandler(), batch_runner=_real_runner())
    )
    queue = RecordingEventQueue()
    # 替身按协议库的鸭型接入——只提供执行器真正读取的那几项，
    # 不继承其请求上下文与事件队列（继承会把判据绑死在协议库的内部结构上）。
    context = FakeRequestContext(
        user_input="查余额", task_id="t-1", metadata={SUB_TASK_PATH_META_KEY: ["root-agent"]}
    )
    asyncio.run(executor.execute(cast(Any, context), cast(Any, queue)))
    return queue.events


def _remote_artifacts(events: list) -> list:
    """取带来源标记的产物事件。**来源看的是片段的元数据**，不是产物的。

    上游把 `_remote_invocation` 交给片段构造器
    （`openJiuwen/agent-runtime-java/service/agent-service-app/src/main/java/
    com/openjiuwen/service/app/controller/a2a/ChunkMapper.java:44` 与 `:62-82`），
    上一版本判据按产物元数据找，于是「挂错层级」这件事整个不在考核面上。
    """
    def _carries_remote_mark(e: object) -> bool:
        if not isinstance(e, TaskArtifactUpdateEvent):
            return False
        return any(REMOTE_INVOCATION_META_KEY in dict(p.metadata) for p in e.artifact.parts)

    return [e for e in events if _carries_remote_mark(e)]


def test_the_standard_entrypoint_emits_an_artifact_for_it() -> None:
    """标准 A2A 入口把该帧映射成 artifact 入队，正文进片段值。

    **这条判据能失败**：让该类帧重新落进状态映射（对它返回空即丢弃）立刻转红。
    """
    artifacts = [
        e for e in _remote_artifacts(_executor_events())
        if e.artifact.parts and e.artifact.parts[0].text
    ]

    assert artifacts, (
        "标准 A2A 入口在远端委派期间一帧未发——客户端在整个委派窗口里看不到进展"
    )
    part = artifacts[0].artifact.parts[0]
    # **正文直接是片段值**，不再包一层 `{"content": …}`——照上游 `toPart`
    # 对字符串走文本片段（`ChunkMapper.java:79-81`）。
    assert part.text == "正在查询", (
        f"正文不在片段值上（客户端要多下钻一层才拿得到）：text={part.text!r}"
    )


def test_the_part_kind_follows_the_upstream_dispatch() -> None:
    """片段类型照上游 `toPart` 分派——**字符串先尝试解析成 JSON**。

    上游 `openJiuwen/agent-runtime-java/service/agent-service-app/src/main/java/
    com/openjiuwen/service/app/controller/a2a/ChunkMapper.java:62-74`：
    字符串先过 `parseStructuredJson`（`:77`），解析结果是映射／列表／数字／布尔
    则走 `DataPart`（`:70-71`），其余走 `TextPart`（`:72-73`）。

    上一版对所有字符串一律走文本片段，漏了第一步：被委派方回一段 JSON 文本时，
    Java runtime 上客户端拿到结构化片段、本版上拿到一段文本——同一份客户端
    换个 runtime 取法就不同。

    **这条判据能失败**：去掉 JSON 解析那一步立刻转红。
    """
    from agent_runtime.adapters.inbound.a2a.chunk_mapper import _remote_output_part

    # 只有**对象与数组**走结构化片段
    assert _remote_output_part('{"a": 1}').data.WhichOneof("kind") == "struct_value"
    assert _remote_output_part("[1, 2]").data.WhichOneof("kind") == "list_value"

    # **数字、布尔、字符串字面量回落成带原文的文本片段**——上游那道闸门
    # （`ChunkMapper.java:84-88` 的 `parseStructuredJson`）只放行 Map 与 List。
    # 上一版把这三样锁成了数据片段，与上游相反，而判据的文档仍写「照上游分派」：
    # **判据把错的期望锁住之后，它会挡下正确的修法**。
    for literal in ("纯文本", "42", "true", "null", '"quoted"'):
        part = _remote_output_part(literal)
        assert part.text == literal, (
            f"{literal!r} 应回落成带**原文**的文本片段，实得 "
            f"{part.text!r} / data:{part.data.WhichOneof('kind')}"
        )

    # 输入**本来就不是字符串**时，数字与布尔才走数据片段——上游 `:68` 的三元
    # 表达式在非字符串输入上把 `structured` 直接取为输入本身，`:70` 才轮得到它们。
    assert _remote_output_part(42).data.WhichOneof("kind") == "number_value"
    assert _remote_output_part(True).data.WhichOneof("kind") == "bool_value"


def test_the_artifact_carries_the_invocation_source() -> None:
    """来源挂在片段元数据的 `_remote_invocation` 键上——键名逐字取自上游。

    **这条判据能失败**：不挂来源、或换个键名立刻转红。
    """
    events = _executor_events()
    artifacts = [e for e in events if isinstance(e, TaskArtifactUpdateEvent)]
    assert artifacts, "执行器一个产物事件都没入队"
    tagged = _remote_artifacts(events)
    assert tagged, (
        "没有任何片段带来源键——远端输出要么没出帧，要么来源挂错了层级："
        f"{[[sorted(dict(p.metadata)) for p in e.artifact.parts] for e in artifacts]}"
    )
    part_meta = dict(tagged[0].artifact.parts[0].metadata)
    assert REMOTE_INVOCATION_META_KEY in part_meta, (
        f"来源没挂在片段元数据上——按 Java runtime 写的客户端读不到：{sorted(part_meta)}"
    )
    source = dict(part_meta[REMOTE_INVOCATION_META_KEY])
    assert source.get("toolCallId") == "call-1", f"来源里没有关联键：{source}"
    assert source.get("target") == "sub-agent", f"来源里没有被调方标识：{source}"


def test_the_forwarded_frame_keeps_the_remote_event_shape() -> None:
    """转发不丢远端帧的事件名、其余载荷与插件位。

    这三样在出站客户端已经解析出来，丢在转发点之后就再也补不回来。

    **这条判据能失败**：让转发只带正文立刻转红。
    """
    frame = _remote_frame_of(
        QueryChunk.of_event("tool_start", content="正在查询", data={"tool": "balance"}, plugin="bank")
    )

    assert frame.get("type") == "tool_start", f"事件名丢了：{frame}"
    assert frame.get("content") == "正在查询", f"正文丢了：{frame}"
    assert frame.get("plugin") == "bank", f"插件位丢了：{frame}"
    assert frame.get("tool") == "balance", (
        f"其余载荷丢了或多包了一层——存量的原始帧是平的：{frame}"
    )


def _projected(chunk: QueryChunk) -> dict[str, Any]:
    envelope = MobileBankChannel().format_event(
        chunk, agent_id="agent-x", conversation_id="conv-1", elapsed=0.1
    )
    assert envelope is not None, "远端输出在自定义 REST 出口上一帧未发"
    return envelope["custom_rsp_data"]


def test_the_rest_projection_keeps_the_full_inner_payload() -> None:
    """自定义 REST 出口的内层载荷与存量同形：事件名、正文、其余键、插件位都在。

    存量的内层由 `payload.pop("type"/"content"/"plugin")` 取三样、剩余进 `data`
    （`.legacy-oracle/applications/a2a_service/channels/mobile_bank_channel.py:195-206`）。

    **这条判据能失败**：内层退回只带正文立刻转红——那时事件名会落到兜底值 `thought`。
    """
    inner = _projected(_remote_output())["data"]

    # 对外键是 `event`——投射件把远端帧的 `type` 落到这个位置
    # （存量同名，见 `.legacy-oracle/applications/a2a_service/channels/mobile_bank_channel.py:199`）。
    assert inner.get("event") == "tool_start", (
        f"内层事件名不是远端原始帧的那个：{inner}"
    )
    assert inner.get("content") == "正在查询", f"内层正文丢了：{inner}"
    assert inner.get("plugin") == "bank", f"内层插件位丢了：{inner}"
    assert (inner.get("data") or {}).get("tool") == "balance", (
        f"内层其余载荷丢了：{inner}"
    )


def test_the_standard_entrypoint_does_not_emit_lifecycle_frames() -> None:
    """生命周期边界帧**不上标准 A2A 出口**——那一族是存量自定义 REST 的形态。

    上游 Java 两仓零此类帧（`agent-runtime-java` 与 `agent-solution` 全仓
    `--include=*.java` 搜 `node_start` / `node_end` 零命中）。不滤掉的话，
    每次委派在本出口多出 2N 个正文为空、彼此不可区分的产物事件——
    那一侧既不像存量（存量的 A2A 面带全载荷），也不像上游（上游没有）。

    **这条判据能失败**：让生命周期帧也走标准出口的产物映射立刻转红。
    """
    artifacts = _remote_artifacts(_executor_events())

    empty = [e for e in artifacts if not e.artifact.parts[0].text]
    assert not empty, (
        f"标准 A2A 出口上出现了 {len(empty)} 个正文为空的远端产物——"
        "生命周期帧漏到了这一侧"
    )
    assert len(artifacts) == 1, (
        f"一次委派在标准出口上应只有 1 个远端产物（那一帧过程输出），实得 {len(artifacts)}"
    )


def _rest_frames() -> list[dict[str, Any]]:
    """一次委派在自定义 REST 出口上的全部帧（按产出顺序）。"""
    async def _run() -> list[dict[str, Any]]:
        orchestrator = ServeOrchestrator(
            _DelegatingHandler(), batch_runner=_real_runner()
        )
        request = ServeRequest(
            conversation_id="conv-1",
            metadata={SUB_TASK_PATH_META_KEY: ["root-agent"]},
        )
        channel = MobileBankChannel()
        frames: list[dict[str, Any]] = []
        async for chunk in orchestrator.stream_query(request):
            envelope = channel.format_event(
                chunk, agent_id="agent-x", conversation_id="conv-1", elapsed=0.1
            )
            if envelope is not None:
                frames.append(envelope["custom_rsp_data"])
        return frames

    return asyncio.run(_run())


def test_the_rest_entrypoint_emits_the_lifecycle_boundary() -> None:
    """自定义 REST 出口对每个成员发一对 `node_start` / `node_end`。

    存量对子智能体族发这两个边界事件（`.legacy-oracle/applications/
    a2a_service/orchestrator/handlers/remote_agent_handler.py` 的 `_emit_sub_task`，
    13 个产出点分属 `_run_one_workflow` 与 `_run_one_sub_agent`）。
    依赖 `node_end` 判子智能体是否收敛的集成方，在没有它时一帧都收不到。

    **这条判据能失败**：把生命周期帧的产出整段删掉立刻转红——
    上一版正是这个形态：产出方是新写的，而全仓 1935 条判据与八道门禁对它零反应。
    """
    inners = [f["data"] for f in _rest_frames() if f.get("event") == "sub_task"]
    events = [i.get("event") for i in inners if isinstance(i, dict)]

    assert events.count("node_start") == 1, f"成员发起边界缺失：{events}"
    assert events.count("node_end") == 1, f"成员收敛边界缺失：{events}"
    assert events.index("node_start") < events.index("node_end"), (
        f"边界帧顺序不对：{events}"
    )

    # **词表与键集照存量**，不是领域层那一套。存量成功态是 `done`（不是 `completed`），
    # 且 `node_end` 带情境键、不带 `entity_name`
    # （`.legacy-oracle/applications/a2a_service/orchestrator/handlers/
    # remote_agent_handler.py:867` 与 `:816` 对照）。
    start = next(i for i in inners if (i.get("event") or i.get("type")) == "node_start")
    end = next(i for i in inners if (i.get("event") or i.get("type")) == "node_end")
    assert start.get("entity_name") == "sub-agent", f"发起帧缺被调方标识：{start}"
    assert end.get("status") == "done", (
        f"收敛帧的落态不是存量的词（存量成功态是 done）：{end}"
    )
    assert "entity_name" not in end, (
        f"收敛帧带了 `entity_name`——存量的 node_end 一处都没有它：{end}"
    )
    assert "content" in end, f"收敛帧缺情境键 `content`：{end}"


def test_a_depth_capped_member_emits_no_frames_at_all() -> None:
    """深度超限的成员**一帧都不发**——含发起边界。

    ## 名副其实：这条走真实执行件，不是验零件

    上一版同名判据只调 `_lifecycle_end_frame` 这个零件，于是「发起边界照发」
    这件事整个不在考核面上——独立复核实测到跳过成员仍得 2 帧。
    本条经真实执行件跑一次深度超限的批次，数它在父流上产出了几帧。

    本仓两处自己写着这条规则：
    `agent_runtime/adapters/outbound/remote/batch_runner.py:224`
    「超限时不发起该委托、不产生生命周期事件，记入跳过清单」；
    `agent_runtime/application/remote_batch.py:83`「存量对超深项不产事件」。
    存量亦然——超限成员只进跳过清单（`.legacy-oracle/applications/
    a2a_service/orchestrator/handlers/remote_agent_handler.py:418`／`:429`）。

    **这条判据能失败**：把发起边界移回批次入口（对全部 pending 发）立刻转红。
    """
    async def _run() -> list[QueryChunk]:
        orchestrator = ServeOrchestrator(
            _DelegatingHandler(),
            # 深度上限设 1，而请求带了一层父路径 → 本次委派已达上限，整批不发起。
            batch_runner=_real_runner(max_call_depth=1),
        )
        request = ServeRequest(
            conversation_id="conv-1",
            metadata={SUB_TASK_PATH_META_KEY: ["root-agent"]},
        )
        return [c async for c in orchestrator.stream_query(request)]

    remote = [
        c for c in asyncio.run(_run())
        if c.type == QueryChunk.TYPE_REMOTE_AGENT_OUTPUT
    ]

    assert not remote, (
        "深度超限的成员产出了远端帧——本仓两处自陈「不产生生命周期事件」："
        f"{[c.data.get('source') for c in remote]}"
    )


def test_a_timed_out_member_reports_the_incumbent_word() -> None:
    """成员超时的收敛落态是 `timeout`，不是 `failed`。

    存量把这两种分成两个落态：`.legacy-oracle/applications/a2a_service/
    orchestrator/handlers/remote_agent_handler.py:881` 对超时报 `timeout`、
    `:895` 对其他异常报 `failed`。归成一类之后，按存量词表分流的集成方分不出这两种。

    **这条判据能失败**：把超时并回失败落态立刻转红。
    """
    from agent_runtime.adapters.inbound.rest.projection import project_end_frame
    from agent_runtime.application.serve import _lifecycle_end_frame
    from agent_runtime.domain.remote.delegation import (
        CATEGORY_TIMEOUT,
        CATEGORY_UNAVAILABLE,
        OUTCOME_FAILED,
    )

    domain_timeout = _lifecycle_end_frame(
        MemberOutcome(
            tool_call_id="c1", outcome=OUTCOME_FAILED, error_code=CATEGORY_TIMEOUT
        )
    )
    assert domain_timeout is not None, "超时落态没有产出收敛帧"
    timed_out = project_end_frame(domain_timeout)
    assert timed_out["status"] == "timeout", (
        f"超时的收敛落态不是存量的 timeout：{timed_out}"
    )

    domain_other = _lifecycle_end_frame(
        MemberOutcome(
            tool_call_id="c2", outcome=OUTCOME_FAILED, error_code=CATEGORY_UNAVAILABLE
        )
    )
    assert domain_other is not None, "失败落态没有产出收敛帧"
    other = project_end_frame(domain_other)
    assert other["status"] == "failed", f"非超时失败的落态不该是 timeout：{other}"


def test_the_application_layer_holds_no_incumbent_wire_values() -> None:
    """**application 层的源码里不出现存量的对外取值**——这条是结构性的，不看某一次产出。

    ## 为什么需要一条看源码的判据

    上一版的强制力只有一条键名断言，且它只作用于 `_lifecycle_end_frame()` 的产出。
    独立复核实测：把整套词表写回 application 层、键名改成 `wire_status`，
    **全量判据 + 全部门禁退出码 0**——因为那条断言看不见任何绕过它的写法。

    分层不是「某个函数的产出对不对」，是「这一层有没有持有那些取值」，
    故本条直接读源码。依据是根设计 `internal/develop/03-architecture/L2-Low-Level-Design/agent-runtime/L2-overview.md:326` 的裁定：
    切口落在「碰不碰外部世界」，对外词表属适配层。

    ## 扫的是**整层**，不是其中一个文件

    上一版只读 `agent_runtime/application/serve.py`。独立复核实测：把整套词表搬进
    同层的 `remote_batch.py` 再在 `serve.py` 里 import 使用，**十五道门禁 + 1958 条
    判据一条不红**。判据自述写的是「**这一层**有没有持有那些取值」，
    而它实际扫的是这一层的一个文件——与本轮那几个门禁洞同形。

    ## 取词元用 AST，不用文本匹配

    上一版的词元清单是 `'"done"'` 这样的**双引号字面量**，单引号写法整个不在射程内。
    改为解析源码、遍历全部字符串常量：引号写法、拼接前的分段、f-string 的字面部分
    都能取到，而注释与文档字符串天然不进（`ast.Constant` 只收真正的字符串表达式，
    模块／类／函数的 docstring 单独剔除）。

    **这条判据能失败**：把任一存量落态取值写回 application 层**任一文件**立刻转红。
    """
    import ast

    # 存量 `node_end` 的四个对外落态与两个对外键名。
    forbidden = {"done", "timeout", "cancelled", "status", "reason"}

    layer = pathlib.Path("agent_runtime/application")
    scanned = sorted(layer.rglob("*.py"))
    assert len(scanned) >= 3, (
        f"application 层只扫到 {len(scanned)} 个文件——路径不对或过滤失效。"
        "零文件的绿与全覆盖的绿在输出上无法分辨"
    )

    def _docstring_nodes(tree: ast.AST) -> set[int]:
        """文档字符串的 id 集合——它们提到存量取值是合法的（要写清依据）。"""
        found: set[int] = set()
        for node in ast.walk(tree):
            if not isinstance(
                node, (ast.Module, ast.ClassDef, ast.FunctionDef, ast.AsyncFunctionDef)
            ):
                continue
            body = getattr(node, "body", None)
            if not body:
                continue
            first = body[0]
            if isinstance(first, ast.Expr) and isinstance(first.value, ast.Constant) \
                    and isinstance(first.value.value, str):
                found.add(id(first.value))
        return found

    offenders: list[str] = []
    for path in scanned:
        tree = ast.parse(path.read_text(encoding="utf-8"))
        docstrings = _docstring_nodes(tree)
        for node in ast.walk(tree):
            if not isinstance(node, ast.Constant) or not isinstance(node.value, str):
                continue
            if id(node) in docstrings:
                continue
            if node.value in forbidden:
                offenders.append(
                    f"{path.as_posix()}:{node.lineno} 出现 {node.value!r}"
                )

    assert not offenders, (
        "application 层持有了存量的对外取值：\n    "
        + "\n    ".join(offenders)
        + "\n对外词表属适配层（根设计 L2-overview.md:326 的分层裁定），"
        "投射规则应落在 agent_runtime/adapters/inbound/rest/projection.py"
    )


def test_the_end_status_vocabulary_matches_the_incumbent() -> None:
    """`node_end` 的落态词表与存量**四个取值齐平**，情境键也照存量分。

    存量的四个取值与各自的情境键
    （`.legacy-oracle/applications/a2a_service/orchestrator/handlers/
    remote_agent_handler.py`，`_run_one_sub_agent` 的全部 5 个 `node_end` 产出点）：

    | 落态 | 产出点 | 情境键 |
    |---|---|---|
    | `done` | `:867` | `content` |
    | `timeout` | `:881` | `error` |
    | `failed` | `:895` | `error` |
    | `cancelled` | `:840`、`:854` | `reason` |

    **取消经这条路，但只有协作式那一种**：`cancel_signal` 置位时流正常结束、
    消费侧仍在，成员调用把它归结为取消落态并返回，与其余三个落态走同一条
    批次落定路径与同一处投射。宿主级撤销（`asyncio.CancelledError`）则不进这张表——
    它是控制流信号，原样抛出且**对外一帧不发**（撤销拆掉了消费侧，帧到不了）。

    协作式那一条到对外 wire 的完整链路由
    `agent_runtime/tests/test_cooperative_cancel_reaches_the_wire.py` 经生产件锁住。
    早先此处写「取消不在这张表里……由 member_caller 在抛出前直接送出」，
    并引 `test_cancellation_propagates_and_still_emits_the_boundary` 为证——
    那条判据全仓不存在，且出站直接发帧那处已被删除。该陈述属已被推翻的旧模型。

    **这条判据能失败**：任一落态并回别的取值、或情境键取错立刻转红。
    """
    from agent_runtime.adapters.inbound.rest.projection import project_end_frame
    from agent_runtime.application.serve import _lifecycle_end_frame
    from agent_runtime.domain.remote.delegation import (
        CATEGORY_TIMEOUT,
        CATEGORY_UNAVAILABLE,
        OUTCOME_FAILED,
    )

    cases = (
        (OUTCOME_COMPLETED, "", "done", "content"),
        (OUTCOME_FAILED, CATEGORY_TIMEOUT, "timeout", "error"),
        (OUTCOME_FAILED, CATEGORY_UNAVAILABLE, "failed", "error"),
    )
    for outcome_kind, code, status, context_key in cases:
        # **两段各验各的**：application 层产领域落态，适配层投射成存量词表。
        # 词表在适配层是分层裁定的结果（根设计 `L2-overview.md:326`），
        # 上一版把它写在 application 层、适配层退化为透传。
        domain_frame = _lifecycle_end_frame(
            MemberOutcome(tool_call_id="c", outcome=outcome_kind, error_code=code)
        )
        assert domain_frame is not None, f"{outcome_kind}/{code} 没有产出收敛帧"
        assert domain_frame["outcome"] == outcome_kind, (
            f"application 层不该改写落态：{domain_frame}"
        )
        assert "status" not in domain_frame, (
            f"存量的对外词表出现在了 application 层：{domain_frame}"
        )

        frame = project_end_frame(domain_frame)
        assert frame["status"] == status, (
            f"{outcome_kind}/{code} 的落态是 {frame['status']!r}，存量是 {status!r}"
        )
        assert context_key in frame, (
            f"{status} 的情境键应是 {context_key!r}，实得 {sorted(frame)}"
        )


class _ThreeMemberHandler(ConformingHandler):
    agent_id = "root-agent"

    async def stream_query(self, request):  # noqa: ANN001, ANN202
        if request.is_resume:
            yield QueryChunk.of_final_answer("父答")
            return
        for i in range(3):
            yield QueryChunk.of_interrupt(
                delegation=RemoteDelegation(
                    tool_call_id=f"call-{i}", agent_id=f"sub-{i}", node_id=f"n{i}"
                )
            )


def test_a_batch_level_abort_still_closes_every_member() -> None:
    """批次整体异常时，每个已发起的成员**仍各得一个收敛边界**。

    存量的 `node_end` 发在每个成员自己的执行函数里
    （`.legacy-oracle/applications/a2a_service/orchestrator/handlers/
    remote_agent_handler.py:895`），故批次层面的异常同样落到每个成员上。
    不发的话，靠 `node_end` 判子智能体是否收敛的集成方会一直等下去。

    **这条判据能失败**：批次异常时不补收敛边界立刻转红。
    """
    class _PartialThenExplode:
        """**三个成员里只发起一个**，随后整批失败。

        「已发起」与「在 pending 里」是两回事——上一版对全部 pending 发收敛帧，
        于是一个成员发起、三个成员收敛。判据用单委托的替身测不到这个差，
        本条因此必须多委托、且只对其中一个发发起边界。
        """

        @staticmethod
        async def run_batch(delegations, *, on_member_output=None, **_kwargs):  # noqa: ANN001, ANN003, ANN201
            first = list(delegations)[0]
            if on_member_output is not None:
                on_member_output(
                    first,
                    QueryChunk.of_event(
                        "node_start", content="", data={"entity_name": first.agent_id}
                    ),
                )
            raise RuntimeError("批次整体失败")

        @staticmethod
        async def waiting_member(  # noqa: ANN201
            *, parent_task_id: str, agent_id: str, tool_call_id: str,
            targeted_inputs: object = None,
        ):
            """签名与端口一致；本替身没有远端等待点。"""
            return None

        @staticmethod
        async def release_wait_point(  # noqa: ANN201
            *, parent_task_id: str, agent_id: str, tool_call_id: str, claim: str = "",
        ):
            """签名与端口一致；本替身没有被占住的等待点可还。"""
            return None

        @staticmethod
        async def complete_resume(  # noqa: ANN201
            *, parent_task_id: str, agent_id: str, tool_call_ids: tuple[str, ...],
        ):
            """签名与端口一致；本替身不写影子，没有可删的。"""
            return None

    async def _run() -> list[QueryChunk]:
        orchestrator = ServeOrchestrator(
            _ThreeMemberHandler(), batch_runner=_PartialThenExplode()
        )
        request = ServeRequest(conversation_id="conv-1")
        got: list[QueryChunk] = []
        try:
            async for chunk in orchestrator.stream_query(request):
                got.append(chunk)
        except RuntimeError:
            pass  # 异常照常抛出，本轮仍以失败终态结束
        return got

    frames = []
    for c in asyncio.run(_run()):
        if c.type != QueryChunk.TYPE_REMOTE_AGENT_OUTPUT:
            continue
        if isinstance(c.data.get("source"), dict):
            frames.append(c.data["source"])
    starts = [f for f in frames if (f.get("event") or f.get("type")) == "node_start"]
    ends = [f for f in frames if (f.get("event") or f.get("type")) == "node_end"]

    assert len(starts) == 1, f"前提被破坏：应只有一个成员被发起，实得 {len(starts)}"
    assert len(ends) == 1, (
        f"收敛帧数与发起帧数不符——从未发起的成员也发了收敛边界："
        f"{len(starts)} 起 {len(ends)} 收"
    )
    # **验的是领域落态，不是对外词表**——上一版断言 `ends[0]["status"] == "failed"`，
    # 而那个 `status` 键正是 application 层不该持有的存量取值：
    # **判据把违规固化成了期望值**，改对之后反而转红。
    assert ends[0].get("outcome") == "failed", (
        f"批次异常的收敛帧不是领域落态：{ends[0]}"
    )
    assert "status" not in ends[0], (
        f"存量的对外词表出现在了 application 层产出的帧里：{ends[0]}"
    )
    assert ends[0].get("content"), (
        f"批次异常的收敛帧没带异常原文——存量该位是 `str(exc)`：{ends[0]}"
    )


def test_a_budget_capped_member_emits_no_frames_either() -> None:
    """**并发预算与队列都满**的成员同样一帧都不发——不只是深度超限那一支。

    两条准入是两段独立的代码：深度在 `run_batch` 入口整批退出，
    预算在 `RemoteBatchAdmission.admit` 的准入里逐个拦。
    上一版只验了深度那一支，于是「预算拦下的成员也发了帧」不在考核面上——
    独立复核实测：把发起边界搬回批次入口对全部成员发，全量判据全绿。

    **队列已满的成员落态是失败**（照上游判过载），它们在结果字典里、却从没被发起。
    所以这条判据现在同时守两处：发起边界不对它们发，编排层的收敛边界也不对它们发
    （按「真的被发起过」判，不按落态判）。

    **这条判据能失败**：把发起边界搬回批次入口（对全部 pending 发），
    或编排层对全部失败落态发 `node_end`，立刻转红。
    """
    async def _run() -> list[dict[str, Any]]:
        orchestrator = ServeOrchestrator(
            _ThreeMemberHandler(),
            # 并发预算 1、队列显式配 0 → 三个成员里只有一个被发起，其余两个当场判过载失败。
            # **队列必须显式关**：默认 256 时三个都会被发起，这条判据的前提就不成立了。
            batch_runner=_real_runner(concurrency=1, queue_limit=0),
        )
        request = ServeRequest(conversation_id="conv-1")
        frames: list[dict[str, Any]] = []
        async for chunk in orchestrator.stream_query(request):
            source = chunk.data.get("source") if chunk.data else None
            if chunk.type == QueryChunk.TYPE_REMOTE_AGENT_OUTPUT and isinstance(source, dict):
                frames.append(source)
        return frames

    frames = asyncio.run(_run())
    starts = [f for f in frames if (f.get("event") or f.get("type")) == "node_start"]
    ends = [f for f in frames if (f.get("event") or f.get("type")) == "node_end"]

    assert len(starts) == len(ends), (
        f"发起与收敛的帧数不等——被预算拦下的成员也发了边界帧："
        f"{len(starts)} 起 {len(ends)} 收"
    )
    # 期望值由手算：预算 1 加队列 0，三个里恰好一个被发起。
    assert len(starts) == 1, (
        f"前提被破坏：预算 1、队列 0 时应恰有一个成员被发起（实得 {len(starts)}）"
    )


def test_a_skipped_member_emits_no_end_frame() -> None:
    """**超限未发起的成员一帧都不发**——存量把它拦在派发之外。

    存量的 `_handle_sub_agent_dispatch`（`.legacy-oracle/applications/
    a2a_service/orchestrator/handlers/remote_agent_handler.py:399` 起）
    只把超限成员记进跳过清单（`:418`／`:429`），不进 `dispatched`，故零帧。
    等客户端输入的成员同理不发收敛帧——那是**假收敛信号**，该成员并没有收敛。

    **这条判据能失败**：对这两种落态也发 `node_end` 立刻转红。
    """
    from agent_runtime.application.serve import _lifecycle_end_frame
    from agent_runtime.domain.remote.delegation import (
        OUTCOME_PENDING_INPUT,
        OUTCOME_SKIPPED,
    )

    for outcome_kind in (OUTCOME_SKIPPED, OUTCOME_PENDING_INPUT):
        frame = _lifecycle_end_frame(
            MemberOutcome(tool_call_id="call-1", outcome=outcome_kind)
        )
        assert frame is None, f"{outcome_kind} 落态发了收敛帧：{frame}"
    assert _lifecycle_end_frame(None) is None, "拿不到落态时不该发帧"


def test_the_rest_projection_keeps_the_display_flag() -> None:
    """远端帧带 `display` 时，内层顶层也带它——**取值不 pop**，与存量同形。

    存量 `.legacy-oracle/applications/a2a_service/channels/mobile_bank_channel.py:200-207` 的
    `_extract_inner_meta` 用 `frame.get("display")` 取值（不 pop），故它同时留在
    `data` 里；再由 `.legacy-oracle/applications/a2a_service/common/response_wrapper.py:193-202`
    作为 `display=` 传出。

    这是**条件触发的偏离**——只在远端帧带该键时出现，恒定形态的判据看不见它。

    **这条判据能失败**：不提取 `display` 立刻转红。
    """
    frame = dict(_REMOTE_FRAME)
    frame["display"] = True
    inner = _projected(
        QueryChunk.of_remote_agent_output(
            frame["content"],
            batch_id="task-1",
            tool_call_id="call-1",
            target="sub-agent",
            source=frame,
            sub_task_path=("root-agent", "sub-agent"),
        )
    )["data"]

    assert inner.get("display") is True, (
        f"内层顶层缺 `display` 键——存量在同一帧上带它：{inner}"
    )
    assert (inner.get("data") or {}).get("display") is True, (
        f"`display` 应同时留在 `data` 里（存量取值不 pop）：{inner}"
    )


def test_the_rest_projection_keeps_the_parent_path_prefix() -> None:
    """层级路径是「父路径 + 本跳标识」，不是只有本跳。

    只带本跳会让下游按路径长度算出的深度恒为 1，整条链路的深度收敛全部失效且不报错。

    **这条判据能失败**：路径退回只带本跳立刻转红。
    """
    path = _projected(_remote_output())["sub_task_path"]

    assert path == ["root-agent", "sub-agent"], (
        f"层级路径丢了父前缀：{path}"
    )
