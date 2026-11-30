# coding: utf-8

"""响应元数据的两层校验按入口施加（Feat-Func-001b，2026-10-21 主控裁定，整改批 4）。

## 判什么

1. **A2A 承载限制只在 A2A 导出时查**：「整数须能无损转为双精度」与「嵌套不超过 32 层」来自 A2A 协议库
   `Struct` 的承载能力（只有双精度数值，第 33 层解码失败）。不经该协议的入口——REST 同步、REST 流式、
   处理器的聚合 `query`——提供者返回 `2**53 + 1` 或 33 层嵌套时，执行照常成功。
2. **读取侧复制不设人为深度上限、不静默丢弃**：五种完成载体共用的 `response_metadata_of`，
   对经 JSON 编解码的 65 层与 200 层远端元数据原样读出；进程内带环的对象显式失败，不退化为空映射。

## 期望值从哪来

- 上游 Java `JiuwenCoreAgentHandler.queryViaStreaming`、`finishStream` 与 `ResponseMetadataAccessor.copyValue`
  在这些路径上原样保留元数据，不做双精度与层数限制（镜像检视 `mirror-review-FEAT-001-RESP-META-42e9bd6b3a6f`
  严重项与全量检视较重项读的上游源码）；REST 没有元数据通道（详设 001b 第 13 章），所以 REST 只看执行成败。
- 层数按「保留键的值算第 1 层」数（详设用例 32 的口径），本文件的 `_nest(n)` 构造 n 层映射。
- A2A 一侧的拒绝由 `test_12b_real_boundary_32_layer_passes_and_33_layer_fails` 与 A2A 大整数判据守，本文件不重复。
"""
from __future__ import annotations

import asyncio
import json
import sys

import pytest

from agent_runtime.adapters.a2a_wire import response_metadata_of
from agent_runtime.adapters.outbound.agentcore.handler import AgentCoreHandler
from agent_runtime.domain.context import ServeRequest
from agent_runtime.domain.result import ResponseMetadataCyclicError
from agent_runtime.tests.doubles import ScriptedRunner

#: 保留键是契约字面量（上游 Java `A2aPartContent.RESPONSE_METADATA`），抄字面量、不从被测代码读。
RESPONSE_METADATA_META_KEY = "_agentcore_response_metadata"
BIG_INT = 2**53 + 1


def _nest(n: int) -> dict:
    """n 层映射：最内层 `{"value": 1}` 算第 1 层，每包一次 `{"n": …}` 加一层。"""
    value: dict = {"value": 1}
    for _ in range(n - 1):
        value = {"n": value}
    return value


class _OutputSchema:
    def __init__(self, type_, payload, index=0):
        self.type = type_
        self.index = index
        self.payload = payload


def _runner() -> ScriptedRunner:
    """产出一个最终答。本文件判的是元数据校验施加的入口，与框架如何产出正文无关。"""
    return ScriptedRunner([_OutputSchema("answer", {"output": "answer-ok", "result_type": "answer"})])


class _Provider:
    def __init__(self, meta):
        self._meta = meta

    def response_metadata(self, session, request):
        return self._meta


def _handler(meta) -> AgentCoreHandler:
    h = AgentCoreHandler("agent-scope", _runner())
    h.set_response_metadata_provider(_Provider(meta))
    return h


_OVER_A2A_LIMITS = [
    pytest.param({"id": BIG_INT}, id="big-int"),
    pytest.param(_nest(33), id="depth-33"),
]


@pytest.mark.parametrize("meta", _OVER_A2A_LIMITS)
def test_handler_query_keeps_metadata_beyond_a2a_limits(meta) -> None:
    """处理器聚合 `query`：超出 A2A 承载限制时正常返回，元数据原样保留（大整数不改值，33 层不截）。

    怎样会失败：同上；改前实测抛 `ExecutionFailed`。
    """
    response = asyncio.run(_handler(meta).query(ServeRequest.of_text("q", conversation_id="c-scope-q")))
    assert response.metadata == meta
    if "id" in meta:
        got = response.metadata["id"] if response.metadata else None
        assert isinstance(got, int) and not isinstance(got, bool) and got == BIG_INT, got


@pytest.mark.parametrize("depth", [65, 200])
def test_read_side_copy_keeps_deep_remote_metadata(depth: int) -> None:
    """读取侧：经 JSON 编解码的 65 层、200 层远端元数据原样读出，不静默丢弃。

    怎样会失败：复制设人为深度上限（改前 `_RESPONSE_METADATA_PLAIN_COPY_MAX_DEPTH = 64`）且调用方捕获后返回空映射——
    65 层时元数据消失而成员照样判成功（全量检视 122d30c6a69b 实测）。
    """
    wire = json.loads(json.dumps({RESPONSE_METADATA_META_KEY: _nest(depth)}))
    assert response_metadata_of(wire, completed=True) == _nest(depth)


def test_read_side_copy_of_cyclic_mapping_fails_visibly() -> None:
    """读取侧：进程内带环的映射显式失败，不退化成空映射（线上解出的 JSON 不会带环，只有进程内对象会）。"""
    cyclic: dict = {"a": 1}
    cyclic["self"] = cyclic
    with pytest.raises(Exception):  # noqa: B017,PT011
        response_metadata_of({RESPONSE_METADATA_META_KEY: cyclic}, completed=True)


def test_read_side_copy_beyond_recursion_limit_fails_visibly() -> None:
    """读取侧：合法深层嵌套超出解释器递归上限时显式失败（CyclicError），不退化成空映射、不判成成功。

    深度取解释器递归上限（`sys.getrecursionlimit()`），不取依赖环境默认值的硬编码层数——
    普通映射拷贝是递归拷贝、每层占用的栈帧是实现细节，判据取「上限本身」而非某个经验层数
    （详设 796 行：深度受解释器递归上限约束，超出在入口显式失败，不静默丢弃、不判成成功）。
    线上解出的 JSON 不会带环，但合法嵌套够深时仍受递归上限约束。

    失败形态：拷贝被引入人为深度上限或 `except Exception → 空映射` 的捕获
    （全量检视所称「静默丢弃」的形态）时，此深度下元数据消失而成员照常判成功——本用例转红。
    """
    depth = sys.getrecursionlimit()
    wire = json.loads(json.dumps({RESPONSE_METADATA_META_KEY: _nest(depth)}))
    with pytest.raises(ResponseMetadataCyclicError):
        response_metadata_of(wire, completed=True)


# ── 严重项（镜像检视 cf7185656d87）：异步提供者返回前请求已取消，聚合 query 仍交出元数据 ────────────────
#
# 详设 001b「失败、中断、取消的执行不导出」（行为不可变）。Java `JiuwenCoreAgentHandler.canExportResponseMetadata`
# 在取值前查取消；Java 的提供者同步执行，取值期间没有空档。Python 的提供者可以是协程，取值等待期间可能被取消，
# 所以等待返回后还要再查一次。


class _GatedAsyncProvider:
    def __init__(self) -> None:
        self.entered = asyncio.Event()
        self.release = asyncio.Event()

    async def response_metadata(self, session, request):
        self.entered.set()
        await self.release.wait()
        return {"must_not_export_after_cancel": True}


def test_handler_query_does_not_export_metadata_when_cancelled_during_async_provider() -> None:
    """处理器聚合 query：提供者等待期间请求被取消，返回值里不带元数据。"""
    from agent_runtime.ports.interrupt import InterruptReason

    async def _run():
        provider = _GatedAsyncProvider()
        h = AgentCoreHandler("agent-scope", _runner())
        h.set_response_metadata_provider(provider)
        task = asyncio.create_task(h.query(ServeRequest.of_text("q", conversation_id="c-cancel")))
        await asyncio.wait_for(provider.entered.wait(), 10)
        await h.on_interrupt("c-cancel", InterruptReason.USER_REQUEST)
        provider.release.set()
        return await asyncio.wait_for(task, 10)

    response = asyncio.run(_run())
    assert not response.metadata, f"取消之后不得导出元数据：{response.metadata}"


# ── 递归遍历的承载边界：1500 层必须显式失败，200 层必须原样读出（lead-0515）──────────
#
# 四个遍历与上游 Java 同形（`ResponseMetadataAccessor.copyMap`／`copyValue` 互相递归），
# 不开人为层数上限，超出解释器承载时在入口转成显式失败。判据的环境前提是 CPython 默认
# `sys.getrecursionlimit() == 1000`（判据不自行改这个值）。


def _deep_metadata(depth: int) -> dict:
    """depth 层映射（`{"a": …}`），最内层叶子是 1。"""
    value: dict = {"a": 1}
    for _ in range(depth - 1):
        value = {"a": value}
    return value


def _depth_of(node: object) -> int:
    seen = 0
    while isinstance(node, dict) and "a" in node:
        node = node["a"]
        seen += 1
    return seen


def test_handler_query_1500_layers_fails_explicitly() -> None:
    """处理器聚合 `query`：1500 层按提供者缺陷显式失败，不静默截断。"""
    # 处理器把规则违规按「提供者缺陷」翻译成带固定前缀的失败，再进失败终态（ExecutionFailed）；
    # 文案逐字钉住「超深按规则违规处理」，否则改写退回 RecursionError 时这条判据仍会绿。
    with pytest.raises(RuntimeError, match="响应元数据提供者：响应元数据超出可处理深度：无法校验"):
        asyncio.run(
            _handler(_deep_metadata(1500)).query(
                ServeRequest.of_text("q", conversation_id="c-scope-deep")
            )
        )


def test_for_resume_1500_layers_fails_explicitly() -> None:
    """续跑请求构造：1500 层在深拷贝处显式失败（不逸出 `RecursionError`、不静默丢层）。"""
    from agent_runtime.domain.result import ResponseMetadataRuleViolation

    base = ServeRequest.of_text("续跑", conversation_id="c-resume-deep")
    with pytest.raises(ResponseMetadataRuleViolation):
        base.for_resume(remote_response_metadata={"call-1": _deep_metadata(1500)})


def test_rest_sse_1500_layers_fails_explicitly() -> None:
    """REST SSE 帧规范化：1500 层显式失败，不吞、不挂住。"""
    from agent_runtime.adapters.inbound.wire_values import WireNormalizationError, rest_json_safe

    with pytest.raises(WireNormalizationError):
        rest_json_safe({"data": _deep_metadata(1500)})


# ── 200 层：四个入口都原样读出（逐值、逐键类型）─────────────────────────────


def test_handler_query_200_layers_read_back() -> None:
    response = asyncio.run(
        _handler(_deep_metadata(200)).query(
            ServeRequest.of_text("q", conversation_id="c-scope-200")
        )
    )
    assert response.metadata is not None, "成功响应必须带回元数据"
    assert _depth_of(response.metadata["a"]) == 199, "元数据层数被截断"


def test_for_resume_200_layers_read_back() -> None:
    base = ServeRequest.of_text("续跑", conversation_id="c-resume-200")
    resumed = base.for_resume(remote_response_metadata={"call-1": _deep_metadata(200)})
    assert _depth_of(resumed.remote_response_metadata["call-1"]["a"]) == 199


def test_rest_sse_200_layers_read_back() -> None:
    from agent_runtime.adapters.inbound.wire_values import rest_json_safe

    out = rest_json_safe({"data": _deep_metadata(200)})
    assert _depth_of(out["data"]) == 200
