# coding: utf-8

"""Versatile 远端原生帧 → 统一结果流的翻译（FEAT-002 §5.1.4）。

翻译件是**适配器内部实现**，不进契约面——它的输入是远端原生结构，进契约面会让契约
间接依赖远端协议。

## 四分支映射（权威 :125）

| 远端情形 | 统一结果流 | 终态 |
|---|---|---|
| 普通数据帧 | 增量块 | 未决 |
| ``event`` 为 ``exception`` 或 ``error`` | 错误块 + 异常传播 | 失败 |
| 流关闭且见到业务终态 | 迭代正常结束 | 完成 |
| 流关闭但无终态事件 | 见下「断流裁断」 | **不得为完成** |

## 断流裁断：一处上位内部不一致，按对标实现消解

权威 :50 对「流关闭但未见 End/terminal」只许 ``INTERRUPTED`` 或等价 input-required；
同文 :140 对**同一触发条件**许「``INTERRUPTED`` 或失败」。同篇 :125 的四分支表与 :50
一致。本篇内 2 票（:50、:125）对 1 票（:140）。

对标实现把它按**触发条件细分**，冲突随之消解——本实现照此落地：

- 见到流结束信号、但没有业务终态 → **中断**（远端在等输入，这正是 :50 说的场景）
- 完全没有任何可识别的终态信号 → **失败**，错误码 ``VERSATILE_STREAM_CLOSED_WITHOUT_TERMINAL``
  （连结束信号都没有意味着连接异常断开，报中断会让调用方一直等一个永远不来的输入）

两支合起来同时落地了 :50 与 :140 的许可域，且都不违反两处的唯一共识：**不得误报完成**。
"""
from __future__ import annotations

import json
import logging
from typing import Any

# 承载键由**产出方**定义，本件按同一份消费——两侧各写一份字面量时，改一处忘另一处即静默丢帧（本族已实证过一次）。
from agent_runtime.adapters.outbound.versatile.client import (
    NON_DICT_PAYLOAD_KEY,
    RAW_LINE_KEY,
)
from agent_runtime.adapters.outbound.versatile.config import VersatileConfig
from agent_runtime.domain.result import QueryChunk

_logger = logging.getLogger(__name__)

# 远端帧里表示"这一帧是异常"的事件名。**两个都要认**。
#
# 远端真实返回过 `{"event":"error","data":{"message":"未找到匹配的意图"}}`。只认 `exception` 时，
# 这一帧被当成普通帧走完，文本又取不到（`data` 是映射且键为 `message`，不是 `text`），
# 于是**静默丢弃**；流关闭后报的是「远端流关闭但未观察到任何终止事件」，
# 而远端真正说的是「未找到匹配的意图」。**误导性错误比没有错误更贵**。
#
# 两个事件名都是存量的对外契约，由存量判据逐字确认：
# `.legacy-oracle/applications/versatile_adapter/tests/test_versatile_proxy.py`
# 的 `test_exception_event_sets_completed_and_failed`
# 的 `test_error_event_sets_completed_and_failed`，docstring 逐字写着
# 「**event=error 帧与 exception 一致**：标记 completed + is_failed，转发前端」；
# 同文的 `test_workflow_error_event_sets_completed_and_failed` 的工作流那条同形、终态 FAILED；
# `test_end_node_sets_completed_and_passes_through` 是 `exception` 那条。
# **两条并存，不是二选一。** 沿革见台账 NAR-0449。
_ERROR_EVENTS = frozenset({"exception", "error"})


def _nested_str(frame: dict, key: str) -> str:
    """取节点属性：**先看顶层，再看 `data` 与 `custom_rsp_data.data`**。

    ## 为什么不能只看顶层

    真实帧把节点属性放在**载荷里**，不在顶层——存量测试里的形态逐字是
    `{"event":"message","data":{"node_type":"End","is_finished":true}}`
    （`.legacy-oracle/applications/versatile_adapter/tests/
    test_versatile_proxy.py` 的 `test_end_node_sets_completed_and_passes_through`，同目录
    `test_runner_stream.py` 的 `test_controller_complete_flow_with_end_node` 与
    `test_controller_flow_with_workflow_result_node` 同形）。

    存量对整个报文串做正则匹配（`versatile_controller.py` 的
    `re.search` 直接在 chunk 字符串上找 `"node_type"` 与 `"End"`），**不受嵌套层级影响**；
    只看顶层 `frame.get("node_type")` 则**对真实帧恒取不到**。

    后果是业务终态**永远识别不出来**，每条流关闭时都抛「远端流关闭但未观察到任何终止事件」——**与错
    误事件名那条是同一种误导性错误**，它把排查方向指向连接，而远端其实正常跑完了。
    连带失效的还有结果提取：`result_extraction` 按节点名与节点类型匹配，
    两个值都取不到时那条规则不生效。

    ## 为什么不照抄整串正则

    存量在**字符串**上匹配，会把恰好含 `"node_type":"End"` 字样的**业务文本**也命中。
    本实现在**已解析的结构**上按层级取，语义更准且不会误命中——
    两者在真实帧上的读数一致，差别只在那种病态输入上。沿革见台账 NAR-0450。
    """
    top = frame.get(key)
    if isinstance(top, str) and top:
        return top
    data = frame.get("data")
    if isinstance(data, dict):
        value = data.get(key)
        if isinstance(value, str) and value:
            return value
    custom = frame.get("custom_rsp_data")
    if isinstance(custom, dict):
        nested = custom.get("data")
        if isinstance(nested, dict):
            value = nested.get(key)
            if isinstance(value, str) and value:
                return value
    return ""


def _error_message(frame: dict) -> str:
    """取错误帧的诊断文案。

    **`data` 是映射且键为 `message`**——两种错误事件名下的载荷都是这个形态，
    由存量判据逐字确认（`test_versatile_proxy.py` 的
    `test_exception_event_sets_completed_and_failed`、`test_error_event_sets_completed_and_failed`、
    `test_workflow_error_event_sets_completed_and_failed` 三处的
    `{"data": {"message": ...}}`）。把 `frame.get("data")` 直接字符串化，读到的是整个映射的字面量，
    而不是那句话。

    取值顺序：顶层 `message` → `data.message` → `data` 本身 → 兜底文案。沿革见台账 NAR-0451。
    """
    top = frame.get("message")
    if top:
        return str(top)
    data = frame.get("data")
    if isinstance(data, dict) and data.get("message"):
        return str(data["message"])
    if data:
        return str(data)
    return "远端执行异常"


#: 远端低码工作流的三类**控制帧**：存量一律吞掉、不投给客户端。
#:
#: 形态与断言都取自存量判据：
#: `.legacy-oracle/applications/versatile_adapter/tests/test_runner_stream.py`
#: 的 `test_workflow_intent_matched_skips_filtered_types`
#: 的 docstring 逐字写着「workflow adapter：按 intent 匹配；
#: **finish/runCompleted/dialogId 帧被吞**」，同一用例给出三行真实样例；
#: 同目录 `test_versatile_proxy.py` 的 `wf` 参数化断言三者全吞，
#: **且只有 `finish` 与 `runCompleted` 标记完成**（`ctx.completed is
#: (skip_type in {"finish", "runCompleted"})`）。
#:
#: 三类都不认识时会当普通帧投给客户端——存量吞的帧我方出，是对外形态差异；
#: 且 `finish`/`runCompleted` 不被当作结束信号，流关闭时会误报「远端流关闭但未观察到任何终止事件
#: 」——与 `error` 事件名那条是同一种误导性错误。沿革见台账 NAR-0452。
_SKIP_TYPES = frozenset({"finish", "runCompleted", "dialogId"})

#: 三类里**表示远端不再发帧**的那两个，与 `event: "end"` 同档。
_SKIP_TYPES_MEANING_END = frozenset({"finish", "runCompleted"})

# 远端**流结束信号**：表示远端不再发帧了，但不代表业务跑完。
_EVENT_END = "end"
# 远端**业务终态**：End 类型的节点，代表工作流真的走到了终点。
_NODE_TYPE_END = "End"

# 这两者必须分开识别，这正是消解上位 :50 与 :140 分歧的支点：
#   有业务终态           → 完成
#   有结束信号无业务终态 → 中断（远端在等输入）
#   两者都没有           → 失败（连接异常断开）
# 只认业务终态会把「等输入」误判成「连接断了」，只认结束信号会把「连接断了」误判成「等输入」。

STREAM_CLOSED_WITHOUT_TERMINAL = "VERSATILE_STREAM_CLOSED_WITHOUT_TERMINAL"


class VersatileStreamState:
    """一条流的翻译状态。

    **每条流一个实例**，不跨流复用——跨帧状态（是否见过终态）若被两条流共享会互相污染。
    """

    __slots__ = ("_seen_terminal", "_seen_end_signal", "_extracted", "_texts")

    def __init__(self) -> None:
        self._seen_terminal = False   # 见过业务终态（End 节点）
        self._seen_end_signal = False  # 见过流结束信号（但未必有业务终态）
        self._extracted: str | None = None  # 命中提取规则的业务结果
        self._texts: list[str] = []  # 累积的增量文本，提取规则未命中时作兜底

    @property
    def has_terminal(self) -> bool:
        return self._seen_terminal

    @property
    def has_end_signal(self) -> bool:
        return self._seen_end_signal or self._seen_terminal

    def result_payload(self) -> str:
        """完成时的业务结果。提取命中则用它，否则用累积文本。"""
        if self._extracted is not None:
            return self._extracted
        return "".join(self._texts)

    # ── 状态迁移 ────────────────────────────────────────────
    #
    # **迁移由本对象自己承担，翻译器不直接写字段**：字段是 `__slots__` 私有面，
    # 翻译器越过它写，等于把「见过终态」这条语义拆到两个文件里维护。

    def mark_end_signal(self) -> None:
        """记下「远端不再发帧」。不代表跑完——是否跑完看有没有见过业务终态。"""
        self._seen_end_signal = True

    def mark_terminal(self) -> None:
        """记下业务终态（End 节点）。终态必然意味着远端不再发帧，故两个标记一并置上。"""
        self._seen_terminal = True
        self._seen_end_signal = True

    def set_extracted(self, text: str) -> None:
        """记下命中提取规则的业务结果。**只影响完成载荷的组装，不改变终态语义**（权威 :127）。"""
        self._extracted = text

    def append_text(self, text: str) -> None:
        """累积一段增量文本，提取规则未命中时作兜底。"""
        self._texts.append(text)


class VersatileFrameTranslator:
    """把远端原生帧翻译成统一结果块。无跨帧状态——状态由外部的 State 持有。"""

    def __init__(self, config: VersatileConfig) -> None:
        self._config = config

    def translate(self, frame: dict[str, Any], state: VersatileStreamState) -> QueryChunk | None:
        """翻译一帧。返回 None 表示该帧不产出结果块（如纯控制帧）。

        抛出 ``VersatileRemoteError`` 表示远端报错——**失败由异常驱动**，
        不能只发一个错误块就继续消费（发完错误帧仍继续读流会让失败静默丢失）。
        """
        raw = frame.get(RAW_LINE_KEY)
        if raw is not None:
            # 非 JSON 行（SSE 字段行 event:/id:/retry: 落在这里）。
            # **作为原始数据帧投递**，与存量的默认分支一致——存量对所有不匹配已知模式的行
            # 都返回一个原样承载该行的数据事件，前端可能已依赖它们的到达。对标的行为相反
            # （丢弃），但对外兼容是六原则之首。该差异已登记（详设 §11、§13）。
            return QueryChunk.of_event("versatile_raw", content=raw)

        payload = frame.get(NON_DICT_PAYLOAD_KEY)
        if payload is not None:
            # **顶层不是对象的 JSON 帧**（数组、字符串、数字）：客户端把它包成
            # `{"_payload": …}` 交上来，本翻译器不得整帧静默丢弃。
            #
            # 存量的行为是透传：`versatile_controller.py` 的 `_process_chunk` 的默认路径对所有不匹配
            # 已知模式的行都返回一个原样承载该行的数据事件，它甚至不做 JSON 解析。
            # 我方解析了，就更不该因为「解析出来不是对象」而丢掉内容。
            #
            # 与上面 `_raw_line` 那支同一条理由，只是触发点不同：那支是解析不了，
            # 这支是解析了但不是对象。两支都归到原始数据帧，前端看到的形态一致。
            # 沿革见台账 NAR-0453。
            return QueryChunk.of_event(
                "versatile_raw", content=json.dumps(payload, ensure_ascii=False)
            )

        frame_type = str(frame.get("type") or "")
        if frame_type in _SKIP_TYPES:
            # 控制帧：不投给客户端（照存量）。其中两类同时是「远端不再发帧」的信号——
            # 不认它们会让流关闭时误报「未观察到任何终止事件」。
            if frame_type in _SKIP_TYPES_MEANING_END:
                state.mark_end_signal()
            return None

        if frame.get("event") in _ERROR_EVENTS:
            message = _error_message(frame)
            # **错误码也在载荷里**：存量构造的错误帧是
            # `{"event":"error","data":{"code":"","message":...}}`
            #（`.legacy-oracle/applications/versatile_adapter/adapters/
            # versatile_a2a_gateway.py` 的 `_handle_status_update` 三处同形）。
            # 只看顶层时**错误码恒为空**，而它是错误分类的锚点。
            # 与节点属性那处是同一族问题（见 `_nested_str` 的说明）。沿革见台账 NAR-0454。
            code = _nested_str(frame, "code")
            raise VersatileRemoteError(message, code=code)

        node_type = _nested_str(frame, "node_type")
        node_name = _nested_str(frame, "node_name")

        if frame.get("event") == _EVENT_END:
            # 流结束信号：远端不再发帧。是否算跑完，取决于此前有没有见过业务终态。
            state.mark_end_signal()

        if node_type == _NODE_TYPE_END:
            state.mark_terminal()
            return None  # 终态由流的结束表达，不产出数据块

        text = self._frame_text(frame)

        rule = self._config.result_extraction
        if rule.node_name and node_name == rule.node_name and node_type == rule.node_type:
            state.set_extracted(text)
        if text:
            state.append_text(text)
            return QueryChunk.of_event("versatile_chunk", content=text, plugin=node_name)
        return None

    @staticmethod
    def _frame_text(frame: dict[str, Any]) -> str:
        """按远端的两级路径取文本：先 custom_rsp_data/data，再 data。

        这两条路径在权威 :49 里被记为「当前为硬编码」，对标实现已引入可配置规则表、
        硬编码路径退化为规则表为空时的兜底。本实现取兜底路径，规则化留待需要时再加。
        """
        custom = frame.get("custom_rsp_data")
        if isinstance(custom, dict) and "data" in custom:
            return str(custom["data"] or "")
        data = frame.get("data")
        if isinstance(data, str):
            return data
        if isinstance(data, dict) and "text" in data:
            return str(data["text"] or "")
        if isinstance(data, dict) and "content" in data:
            # **普通内容帧的载荷键是 `content`**：远端真实形态是
            # `{"type":"text","data":{"content":"hello"}}` 与
            # `{"type":"rawData","data":{"content":"x"}}`
            #（`.legacy-oracle/applications/versatile_adapter/tests/
            # test_runner_stream.py` 的 `test_workflow_intent_matched_skips_filtered_types` 断言
            # 「5 帧输入 → **2 帧透传**（rawData + text）」）。
            #
            # 不取这个键时文本恒为空 → 本方法返回空串 → 调用处 `return None`，
            # **内容帧被静默丢弃**。判据：南向真实往返探针 `deploy/southbound_probe.py`。
            # 沿革见台账 NAR-0456。
            return str(data["content"] or "")
        if isinstance(data, dict) and "message" in data:
            # 错误帧的载荷用 `message` 承载文案（见 `_error_message`）。
            # 不取它时这类帧的文本恒为空——内容静默丢失。
            return str(data["message"] or "")
        return str(frame.get("text") or "")

    @staticmethod
    def on_stream_closed(state: VersatileStreamState) -> QueryChunk | None:
        """流关闭时的收口：返回终答块 / 中断块，或抛异常表示失败。

        **「完成由流结束表达」与「终答作为内容块投递」是两件事**，不可混为一谈：
        前者说的是不存在 COMPLETED 这种类型；后者要求最终答案本身仍要作为一个内容帧
        送达调用方。把两者混起来（正常完成时什么都不发）会让调用方收到流结束却拿不到
        最后一句回答——这个坑在部署级 E2E 里被抓到过，单测层面测不出来。
        """
        if state.has_terminal:
            # 终答仍是**增量类型**的内容块，附终答标记；完成依旧由随后的流结束表达。
            return QueryChunk.of_final_answer(state.result_payload(), event_type=QueryChunk.EVENT_FINAL_ANSWER_CHUNK)
        if state.has_end_signal:
            # 见到结束信号但没有业务终态：远端在等输入（权威 :50 的场景）
            _logger.info("Versatile 流结束但无业务终态，判为中断等待输入")
            return QueryChunk.of_interrupt(content="Remote agent requires input")
        # 连结束信号都没有：连接异常断开，报中断会让调用方等一个永不到来的输入
        raise VersatileRemoteError(
            "远端流关闭但未观察到任何终止事件",
            code=STREAM_CLOSED_WITHOUT_TERMINAL,
        )


class VersatileRemoteError(RuntimeError):
    """远端执行失败。``code`` 保留远端原生错误码（权威 :39 MUST）。"""

    def __init__(self, message: str, *, code: str = "") -> None:
        super().__init__(message)
        self.code = code
