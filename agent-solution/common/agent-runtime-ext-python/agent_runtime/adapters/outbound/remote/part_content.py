# coding: utf-8

"""从远端任务的产物里取业务结果文本，照上游 `A2aPartContent`（Feat-Func-004b §4.8）。

## 为什么单独成件

推送回调的认领（`batch_runner.py`）与同步客户端的终态查询（`client.py`）要的是同一条取值规则：
上游两处都调 `A2aPartContent.extractTaskResult`（`RemoteInvocationBatchMapper.callbackOutcome` 与
`A2ARemoteAgentClient.completeTaskOutcome`）。两件同层，互相导入会形成横向依赖，故下沉到这里，
与 `batch_context.py` 同法。

## 两种取值，不可混用

上游对**任务产物**与**状态消息**用的是两个不同的取值函数：

| 取什么 | 上游函数 | 片段 |
|---|---|---|
| 任务产物（`taskText`） | `A2aPartContent.extract` | 文本原样拼接；数据片段序列化成 JSON 拼进去 |
| 状态消息（`statusText`） | 私有的 `extractText` | 只取文本片段 |

本模块只管前者。状态消息仍只取文本片段，由调用方各自处理。

## 本 runtime 自己的内容帧：照上游读它自己的信封那样读

上游 `extract` 认得**上游自己 runtime** 的两种信封：终答信封（`type` 为 `answer`／`workflow_final`）
取业务值，流式信封（`type`、`index`、映射形态的 `payload`）跳过。本 runtime 的 A2A 入口不产这两种信封，
而是把每个内容块写成一个产物：产物元数据 `{"type": 事件名}`，唯一的数据片段是存量锁定的内容帧
`{"type": 事件名, "content": 正文, ...}`；终答块另带终答标记（`chunk_mapper.output_to_artifact_event`）。
照搬上游规则，这一帧落到「其余取整个值」，本 runtime 委派本 runtime 时断流后查终态取回的是
`{"content":"…","type":"final_answer_chunk"}` 这串 JSON，而同一远端不断流时流式路径
（`client.py` 的 `_map`）取回的是正文——回灌值取决于网络断没断。

故按上游对自家信封的同一分法，补认本 runtime 的内容帧（`_own_frame_content`）：

| 本 runtime 的内容帧 | 上游对自家信封的同位规则 | 取值 |
|---|---|---|
| 带终答标记的产物里 | 终答信封取业务值 | 帧里的 `content` |
| 不带终答标记的产物里（思考、工具、完成信号等过程帧） | 流式信封跳过 | 不参与 |

认帧的判据是**产物元数据的 `type` 与数据片段的 `type` 相同、数据片段的 `content` 是字符串，且带终答标记时
事件名是终答块的事件名**——这是本 runtime 入口写下的形态：产物元数据与帧里的事件名同源；帧的正文取自
`QueryChunk.content`，恒为字符串；终答标记只打在终答块上（`QueryChunk.is_answer`，事件名
`QueryChunk.EVENT_FINAL_ANSWER_CHUNK`）。上游 runtime（终答产物元数据只有终答标记、过程产物没有元数据）
不这样写。认不出的片段一律照上游 `extract`，上游 runtime 的产物取值不受影响。

**判据不按事件名收窄过程帧**：过程帧的事件名是开放的——本地框架翻译件把框架原生的帧类型原样作事件名
（`agentcore/stream_adapter.py` 的 `_map_output`），宿主事件与远端帧同样透传，代码里没有可枚举的集合，
按名单收窄会把本 runtime 自己的思考帧、工具帧重新序列化进结果。**已知的余量**：第三方智能体若恰好写出
同形的过程产物（产物元数据 `{"type": X}`、数据片段 `{"type": X, "content": "<文本>"}`，不带终答标记），
仍被当作本 runtime 的过程帧跳过；正文是结构化值（例如 `{"type": "chart", "content": {…}}`）的第三方产物
不在此列，照上游整体序列化。过程帧跳过后，完成信号的正文仍经
状态消息回落取到：本 runtime 的完成终态把终答（没有终答时为完成信号正文）写进状态消息
（`chunk_mapper.completed_status_event`）。

上游客户端调本 runtime 时仍按「其余取整个值」读到这串 JSON——那是入口一侧已登记的形态差异
（`chunk_mapper.output_to_artifact_event` 注释），不在本模块处理。

## 输入形态

任务对象按协议的 JSON 形态读（键 `artifacts`、`parts`、`metadata`、`text`、`data`），
即推送回调的请求体与协议库 `MessageToDict` 转出的形态。数据片段的值就是 JSON 值本身。
"""
from __future__ import annotations

import json
from typing import Any, Optional, TypeGuard

from agent_runtime.adapters.a2a_wire import TERMINAL_RESULT_META_KEY
from agent_runtime.domain.agent_event import AGENT_EVENT_KEY
from agent_runtime.domain.interrupt_anchor import is_blank_text
from agent_runtime.domain.result import QueryChunk

#: 智能体核心的终答信封类型，逐字取上游 `AgentCoreEnvelopeText.FINAL_ENVELOPE_TYPES`。
_FINAL_ENVELOPE_TYPES = frozenset({"answer", "workflow_final"})

#: 信封里业务值的候选键，按上游 `AgentCoreEnvelopeText.firstValue` 的次序。
_BUSINESS_VALUE_KEYS = ("content", "delta", "output", "response")

#: 本 runtime 内容帧的事件名键与正文键，产出方为 `chunk_mapper.output_to_artifact_event`
#: （帧 `{"type": 事件名, "content": 正文, ...}`，产物元数据 `{"type": 事件名}`）。
#: **不是上游常量**：上游没有这种帧，见模块文档「本 runtime 自己的内容帧」。
_OWN_FRAME_TYPE_KEY = "type"
_OWN_FRAME_CONTENT_KEY = "content"

#: 「没有取到值」的标记。**不用 None**：None 本身可以是一个取到的业务值以外的东西，
#: 上游用 `Optional.empty()` 区分，这里用专用对象区分。
_ABSENT = object()


def task_result_text(task: Any, *, sort_keys: bool = False) -> str:
    """任务的业务结果文本，照上游 `A2aPartContent.extractTaskResult`；没有产物时为空串。

    - 元数据带 `agentEvent` 的产物（远端事件投射）跳过；
    - 带终答标记 `_agentcore_terminal` 的产物存在时只取它（多个时取最后一个），否则把其余产物依次拼接；
    - 每个产物的片段照上游 `A2aPartContent.extract` 取（`business_parts_text`），**本 runtime 自己的内容帧除外**：
      终答产物里的取正文，过程产物里的跳过（`_own_frame_content`，见模块文档）；
    - 未带标记的产物，取出的整段内容本身是智能体核心的终答信封（`type` 为 `answer`／`workflow_final`）时，
      取信封里的业务值、当作终答候选，与带标记的产物一样后到者为准，不再并入拼接（上游
      `AgentCoreEnvelopeText.terminalText(artifactContent)`；权威 L2 `Feat-Func-004` 结果选择第 3 步
      「兼容 AgentCore `answer/workflow_final` 终态信封」）。较老的 runtime 在文本片段里写原始信封，
      缺这一步时回的是整串 JSON，或与前面的过程文本拼成一段。

    参数 sort_keys：数据片段序列化时是否按键排序。协议库 protobuf 的映射不保证键序，
    取自 protobuf 对象时传真，让同一份值总产同一串（与 `client.py` 里终答数据片段的序列化同法）；
    取自 JSON 请求体时键序就是报文里的次序，与上游按解析次序序列化一致，不排序。
    """
    if not isinstance(task, dict):
        return ""
    artifacts = task.get("artifacts")
    if not isinstance(artifacts, list):
        return ""
    collected: list[str] = []
    terminal: Optional[str] = None
    for artifact in artifacts:
        if not isinstance(artifact, dict):
            continue
        metadata = artifact.get("metadata")
        metadata = metadata if isinstance(metadata, dict) else {}
        if AGENT_EVENT_KEY in metadata:
            continue
        is_terminal = metadata.get(TERMINAL_RESULT_META_KEY) is True
        text = _artifact_text(artifact.get("parts"), metadata, is_terminal, sort_keys=sort_keys)
        if is_terminal:
            terminal = text
            continue
        enveloped = _terminal_text(text, sort_keys=sort_keys)
        if enveloped is not None:
            terminal = enveloped
            continue
        collected.append(text)
    return terminal if terminal is not None else "".join(collected)


def _terminal_text(content: str, *, sort_keys: bool) -> Optional[str]:
    """整段内容是终答信封时的业务值文本；不是时返回 None（上游 `AgentCoreEnvelopeText.terminalText`）。

    取值规则与片段级的同一个函数（`_terminal_value`）：先按 JSON 解析成映射，`type` 是终答类型才算；
    信封里取不到业务值时取原文本身。取到的值是字符串原样返回，否则序列化成紧凑 JSON（上游 `stringify`）。
    空串与不是 JSON 的文本解析不出映射，返回 None——本 runtime 过程帧跳过后的空串不会被误当成终答。
    """
    value = _terminal_value(content)
    if value is _ABSENT:
        return None
    return value if isinstance(value, str) else _to_json(value, sort_keys=sort_keys)


def _artifact_text(parts: Any, metadata: dict, is_terminal: bool, *, sort_keys: bool) -> str:
    """一个产物的业务内容：本 runtime 的内容帧按 `_own_frame_content` 取，其余片段逐个照上游 `extract`。

    上游 `extract` 逐片段取值后直接拼接，故逐片段调 `business_parts_text` 再拼接与整列调用等价。
    """
    if not isinstance(parts, list):
        return ""
    frame_type = metadata.get(_OWN_FRAME_TYPE_KEY)
    if not isinstance(frame_type, str) or not frame_type:
        return business_parts_text(parts, sort_keys=sort_keys)
    content: list[str] = []
    for part in parts:
        own = _own_frame_content(part, frame_type, is_terminal)
        content.append(own if own is not None else business_parts_text([part], sort_keys=sort_keys))
    return "".join(content)


def _own_frame_content(part: Any, frame_type: str, is_terminal: bool) -> Optional[str]:
    """片段是本 runtime 的内容帧时给出它的取值（终答产物里取正文、过程产物里为空串）；不是时返回 None。

    判据三条，都取自本 runtime 入口（`chunk_mapper.output_to_artifact_event`）写下的形态：

    - 数据片段是映射，其 `type` 与产物元数据的 `type` 相同——入口两处写的是同一个事件名；
    - `content` 是字符串——入口写的是 `QueryChunk.content`，恒为字符串。正文是结构化值的
      同形产物（例如第三方写的 `{"type": "chart", "content": {…}}`）不是本 runtime 写的，
      照上游 `extract` 整体序列化；
    - 带终答标记时事件名是 `QueryChunk.EVENT_FINAL_ANSWER_CHUNK`——入口只给终答块打标记
      （`QueryChunk.is_answer`）。

    过程帧的事件名是开放集合，不按名单收窄，余量见模块文档。正文为空串时由调用方回落状态消息。
    """
    if not isinstance(part, dict):
        return None
    frame = part.get("data")
    if not _is_own_frame_shape(frame, frame_type):
        return None
    if is_terminal and frame_type != QueryChunk.EVENT_FINAL_ANSWER_CHUNK:
        return None
    return frame[_OWN_FRAME_CONTENT_KEY] if is_terminal else ""


def _is_own_frame_shape(frame: Any, frame_type: str) -> TypeGuard[dict[str, Any]]:
    """数据片段是映射、其 `type` 与产物元数据的 `type` 相同、`content` 是字符串。

    返回类型写成类型守卫：判真时调用方可直接按映射取值，静态检查据此收窄 `frame`。
    """
    return (
        isinstance(frame, dict)
        and frame.get(_OWN_FRAME_TYPE_KEY) == frame_type
        and isinstance(frame.get(_OWN_FRAME_CONTENT_KEY), str)
    )


def business_parts_text(parts: Any, *, sort_keys: bool = False) -> str:
    """片段列表里的业务内容，照上游 `A2aPartContent.extract`；没有业务片段时为空串。

    - 文本片段：原样拼接（空白也拼，上游按片段类型判，不看内容）；
    - 数据片段：值为空跳过；是智能体核心的终答信封就取其中的业务值；是流式信封（有 `type`、
      `index` 与映射形态的 `payload`）而不是终答就跳过；其余取整个值。取到的值是字符串就原样拼接，
      否则序列化成紧凑 JSON（上游 `GsonBuilder().disableHtmlEscaping()`：不转义非 ASCII 与 HTML 字符，
      映射里值为空的成员不输出）；
    - 其余片段（文件等）不参与。
    """
    if not isinstance(parts, list):
        return ""
    content: list[str] = []
    for part in parts:
        if not isinstance(part, dict):
            continue
        text = part.get("text")
        if isinstance(text, str):
            content.append(text)
            continue
        data = part.get("data")
        if data is None:
            continue
        value = _terminal_value(data)
        if value is _ABSENT:
            if _is_stream_envelope(data):
                continue
            value = data
        content.append(value if isinstance(value, str) else _to_json(value, sort_keys=sort_keys))
    return "".join(content)


def _terminal_value(data: Any) -> Any:
    """终答信封里的业务值；不是终答信封时返回 `_ABSENT`（上游 `AgentCoreEnvelopeText.terminalValue`）。

    字符串先按 JSON 解析成映射再判；是终答信封却取不到业务值时，取原字符串本身。
    映射是终答信封却取不到业务值时返回 `_ABSENT`——上游此时同样返回空，由调用方按普通数据处理。
    """
    if isinstance(data, str):
        try:
            envelope = json.loads(data)
        except (ValueError, RecursionError):
            # 嵌套极深的文本让 json.loads 抛 RecursionError（不是 ValueError）；它同样不是终答信封，
            # 按普通数据处理。不接住会一路抛到推送回调认领，成员停在要求输入、远端结果丢失。
            return _ABSENT
        if not isinstance(envelope, dict) or not _is_terminal(envelope):
            return _ABSENT
        value = _business_value(envelope)
        return data if value is _ABSENT else value
    if isinstance(data, dict) and _is_terminal(data):
        return _business_value(data)
    return _ABSENT


def _is_terminal(envelope: dict) -> bool:
    kind = envelope.get("type")
    return isinstance(kind, str) and kind in _FINAL_ENVELOPE_TYPES


def _is_stream_envelope(data: Any) -> bool:
    """上游 `AgentCoreEnvelopeText.isStreamEnvelope`：`type` 是字符串、有 `index` 键、`payload` 是映射。"""
    return (
        isinstance(data, dict)
        and isinstance(data.get("type"), str)
        and "index" in data
        and isinstance(data.get("payload"), dict)
    )


def _business_value(envelope: dict) -> Any:
    """上游 `AgentCoreEnvelopeText.businessValue`：先在 `payload` 里找，找不到再在信封本身找。"""
    payload = envelope.get("payload")
    if isinstance(payload, dict):
        found = _first_value(payload)
        if found is not _ABSENT:
            return found
    return _first_value(envelope)


def _first_value(mapping: dict) -> Any:
    for key in _BUSINESS_VALUE_KEYS:
        value = mapping.get(key)
        if value is None or (isinstance(value, str) and is_blank_text(value)):
            continue
        return value
    return _ABSENT


def _to_json(value: Any, *, sort_keys: bool) -> str:
    return json.dumps(
        _without_null_members(value), ensure_ascii=False, separators=(",", ":"), sort_keys=sort_keys
    )


def _without_null_members(value: Any) -> Any:
    """去掉映射里值为空的成员，逐层下钻；列表里的空值保留。

    上游用 Gson 的默认配置序列化，它对映射成员的空值不输出键（未开 `serializeNulls`），
    对数组元素的空值照写 `null`。
    """
    if isinstance(value, dict):
        return {key: _without_null_members(item) for key, item in value.items() if item is not None}
    if isinstance(value, list):
        return [_without_null_members(item) for item in value]
    return value


__all__ = ["business_parts_text", "task_result_text"]
