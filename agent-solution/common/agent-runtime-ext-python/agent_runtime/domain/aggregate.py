# coding: utf-8

"""阻塞路径的结果聚合——**处理器与编排层共用的一份规则**。

## 它为什么在 `domain/`

「一条结果流的答案是什么」是**领域规则**，不含任何框架或协议绑定：
入参是 `QueryChunk` 流，出参是一个字符串（遇取消帧为带取消键的映射），规则由本项目定
（上游 SPI 只说「the aggregated query response」，不规定聚合规则）。

**先前放在 `adapters/outbound/` 顶层**，那时的消费方只有出站三个处理器。
编排层 `application/serve.py` 要复用它时，依赖方向门禁当场阻断——
`application` 不得 import `adapters`（宪法 §二 INV-1／INV-5）。
**门禁是对的**：越界的不是那次复用，是这份规则一开始就放错了层。
它下沉到领域层之后，四个处理器与编排层引的是同一份，且没有一条向外的边。
"""
from __future__ import annotations

import inspect
from typing import Any, AsyncIterator, Optional, Union

from agent_runtime.domain.result import QueryChunk, QueryResponse


def handle_stream_close_failure(close_exc: BaseException, main_exc: BaseException | None) -> None:
    """统一的流关闭失败处置策略（K2）。

    主路径成功（main_exc is None）而关闭失败：抬出关闭异常。
    主路径已在抛异常：保留主异常，关闭异常记 add_note。
    """
    if main_exc is None or isinstance(main_exc, GeneratorExit):
        # GeneratorExit 是消费方提前关闭的协议信号，不是业务失败；
        # 抬出关闭异常让更外一层（知道真正主异常的聚合件）去挂备注。
        raise close_exc
    main_exc.add_note(f"关闭源流时又抛出 {type(close_exc).__name__}")


async def aggregate_stream(chunks: AsyncIterator[QueryChunk]) -> Union[str, dict[str, Any]]:
    """把一条结果流聚合成阻塞路径的答案。

    共用方：`agentcore`／`versatile`／`hostagent`／`agentscope` 四个出站处理器与编排层
    `application/serve.py`。放在领域层：生产上有两个非流式消费方（编排器的 `query` 与
    处理器自身的 `query`），只修在其中一个上，另一个照样静默。

    规则由我方定（上游 `AgentHandler` 只说「the aggregated query response」，不规定聚合规则），
    取「不丢结果」的那一种：

    - **终答优先，没有终答就拼增量**：终答与累积的增量是同一份内容的两种投影，相加会重复；
      只发增量、不发终答的框架存在，只取终答会恒返回空答案。入站聚合
      （`adapters/inbound/rest/router.py` 的 `_aggregate`）守同一条规则。
    - **错误块抬回异常**：聚合只发生在成功路径上，静默跳过错误块会让调用方拿到一次成功的
      空调用（`CL-18eb7230f068` 禁止让异常绕过标准 Task/error 表面）。
    - **尾帧跳过**（Feat-Func-001b §2.3.1）：响应元数据尾帧不进正文聚合、不计入任何分支，
      签名与返回值不变，消费方读到的正文与尾帧引入之前逐字节相同。
    - **取消帧立即收尾并返回保留键映射**（DFX-003 §4.2.4）：取消不是失败，抛异常会被嵌入宿主的
      通用异常处理当作错误吞掉；与上游同名同形（`_cancel` 键），宿主在两种语言下读同一个键。
      取消之前已聚合的正文照上游保留，返回 `{"role": "assistant", "content": 取消之前的正文,
      "_cancel": {...}}`，正文按本函数同一条规则取；取消之后的帧不再读，取消终态不带元数据。
    - **放在领域层**：生产上有两个非流式消费方（编排器与处理器各自的 `query`），修在其中一个上，
      另一个照样静默。沿革见台账 NAR-0631。
    """
    text, _ = await _aggregate_chunks(chunks)
    return text


async def aggregate_response(
    chunks: AsyncIterator[QueryChunk], conversation_id: str
) -> QueryResponse:
    """把一条结果流聚合成非流式响应（Feat-Func-001b §2.3.1）：正文与元数据同出一遍。

    正文取 `aggregate_stream` 的同一份规则（终答优先、无终答拼增量、错误块抬回异常、
    尾帧跳过），元数据取自流内至多一个且是最后一帧的响应元数据尾帧（`QueryChunk`
    的 `is_response_metadata` 同一判据）。流只能迭代一遍，所以两者由同一个共享内核
    单遍产出：`aggregate_stream` 取其正文，本函数用正文与元数据构造 `QueryResponse`。

    判据是本函数能取到元数据，不是 `aggregate_stream` 的返回值（后者形态不变）。
    没有尾帧或元数据为空时 `metadata` 为 `None`（与 `QueryResponse` 的缺省同义）。
    """
    text, metadata = await _aggregate_chunks(chunks)
    return QueryResponse(
        result=text,
        conversation_id=conversation_id,
        metadata=metadata or None,
    )


async def _aggregate_chunks(chunks: AsyncIterator[QueryChunk]) -> tuple[Any, Optional[dict[str, Any]]]:
    """`aggregate_stream` 与 `aggregate_response` 的共享内核：单遍产出正文与元数据。

    提前退出（错误帧、上游异常）时显式关闭源流，驱动它的 `finally` 收尾
    （含响应元数据收尾钩子）；不关闭则钩子延迟到生成器回收任务才跑，离开
    请求上下文后载体令牌无法复位（独立探针复现过「was created in a
    different Context」）。
    """
    texts: list[str] = []
    final: str | None = None
    completion: str | None = None
    metadata: Optional[dict[str, Any]] = None
    main_exc = None
    try:
        async for chunk in chunks:
            if chunk.type == QueryChunk.TYPE_ERROR:
                raise ExecutionFailed(str((chunk.data or {}).get("message", "")))
            if chunk.type == QueryChunk.TYPE_CANCEL:
                # **排在尾帧与正文判断之前**（详设 §4.2.2 第 18 行）：取消之后这一轮不再有产出；
                # 取消之前已聚合的正文照上游保留在 `content`（`JAVA:GuardrailCancelSignal.onQuery`
                # 复制原结果全部键再加取消键）；取消终态不带元数据。
                return {
                    "role": "assistant",
                    "content": _answer_of(final, completion, texts),
                    "_cancel": {"reason": chunk.cancel_reason},
                }, None
            if chunk.is_response_metadata:
                # 尾帧：不进正文聚合。流内至多一个且是最后一帧，后到者覆盖（不会发生）。
                metadata = chunk.response_metadata
                continue
            if chunk.is_answer:
                # 终答块（Feat-Func-002b §4.4）：优先级最高，后到的完成信号不覆盖它。
                final = chunk.content
            elif chunk.is_completion:
                # 完成信号：正文只作回落，且不进增量拼接——它不是产出的一段。
                if chunk.content and final is None:
                    completion = chunk.content
            elif chunk.type == QueryChunk.TYPE_CHUNK:
                texts.append(chunk.content)
    except BaseException as exc:
        main_exc = exc
        raise
    finally:
        _aclose = getattr(chunks, "aclose", None)
        if callable(_aclose):
            try:
                _closed = _aclose()
                if inspect.isawaitable(_closed):
                    await _closed
            except Exception as close_exc:  # noqa: BLE001
                handle_stream_close_failure(close_exc, main_exc)
    return _answer_of(final, completion, texts), metadata


def _answer_of(final: Optional[str], completion: Optional[str], texts: list[str]) -> str:
    """一轮的正文：终答优先，其次完成信号的正文，再次拼增量（取消那一轮的 `content` 同用这条）。"""
    if final is not None:
        return final
    return completion if completion is not None else "".join(texts)


class ExecutionFailed(RuntimeError):
    """一次执行以错误帧收尾（阻塞路径上由聚合件抬回异常）。

    **流式路径不经过这里**：那一侧的错误帧就是对外语义（→ Task FAILED），
    抬成异常反而会让出流层把它读成链路失败。**同一份产出，两条路径的
    正确形态不同**。
    """
