# coding: utf-8

"""openJiuwen(agent-core) 三形态共享的 OutputSchemaToChunk。

agent-core ReAct/DeepAgent/Workflow 原生流统一为 OutputSchema{type,index,payload}
（Feat-Func-002b《本地框架适配》 §1.2），故共享此**内部翻译件**：OutputSchema 流 → QueryChunk 流。

映射源自**真实 agent-core 发射点**（openJiuwen/agent-core，非 spring-ai-ascend）：
  - react_agent.py 的 _railed_model_call  llm_reasoning/llm_output  payload={content, result_type}
      → 流式增量：OUTPUT（event_type=原生 type，content=payload.content）
  - react_agent.py 的 _inner_invoke  终态 answer  payload={output, result_type∈{answer,error}}
      → result_type=="answer"→COMPLETED(output)；否则→FAILED(output)
  - session/interaction/interaction.py 的 wait_user_inputs  __interaction__(INTERACTION)  payload=交互载荷
      → INTERRUPTED（透传提示，不解释业务，FEAT-008）
  - workflow  workflow_final → COMPLETED
  - 无 type 的帧 → 显式过滤（Feat-Func-002b《本地框架适配》 §7，不以空 COMPLETED 掩盖）

注意：llm_output/llm_reasoning 的 payload 内虽含 result_type="answer"，但它们 type≠"answer"、
是流式增量，故为 chunk 增量——只有 type=="answer" 才是终答。duck-typed 消费 schema.type/.payload，
不 import agent-core（生态绑定隔离；agent-core 未必在装配现场）。
"""
from __future__ import annotations

import json
import logging
from typing import Any, AsyncIterator

from agent_runtime.domain.interrupt_anchor import (
    CLIENT_TOOL_ARGUMENTS_FIELD,
    CLIENT_TOOL_INTERRUPT_KIND,
    INTERACTION_INDEX_FIELD,
    INTERACTION_MESSAGE_FIELD,
    INTERACTION_PAYLOAD_FIELD,
    INTERACTION_TYPE,
    INTERACTION_TYPE_FIELD,
    INTERRUPT_KIND_FIELD,
    PENDING_ITEM_CALL_ID_FIELD,
    PENDING_ITEM_CONTEXT_FIELD,
    PENDING_ITEM_TOOL_NAME_FIELD,
    PendingToolCall,
    is_blank_text,
)
from agent_runtime.domain.result import QueryChunk

_logger = logging.getLogger(__name__)

_ANSWER = "answer"
_INTERACTION = "__interaction__"  # 对齐 agent-core session/interaction 的 INTERACTION 常量
_WORKFLOW_FINAL = "workflow_final"
_RESULT_TYPE_ANSWER = "answer"


def _raw_payload(payload: Any) -> Any:
    """框架原始交互载荷 → JSON 原生值，照原样保留在交互项的 `payload` 里。

    上游交互项同样带着原始载荷（`toInterruptData` 的 `payload`），权威详设要求链路原样
    保存它、客户端不解析其内部结构。框架载荷是 pydantic 模型，按它自己的 JSON 模式转出；
    其余形态原样交出，由写入中断键的一侧做 wire 规范化。
    """
    dump = getattr(payload, "model_dump", None)
    if callable(dump):
        return dump(mode="json")
    return payload


class OutputSchemaToChunk:
    """OutputSchema 流 → QueryChunk 流（openJiuwen 三形态共享的**内部翻译件**）。

    决策A：翻译不是 SPI——不实现任何 port，仅供本 adapter 内部复用
    （Feat-Func-002b §3.1/§3.2：翻译件位于 adapter 内部、不在 ports）。
    """

    async def adapt(self, native_stream: AsyncIterator) -> AsyncIterator[QueryChunk]:
        async for schema in native_stream:
            result = self.map_one(schema)
            if result is not None:
                yield result

    def map_one(self, schema: Any) -> QueryChunk | None:
        """单个 OutputSchema → QueryChunk；无法识别为有效帧时返回 None（过滤）。"""
        schema_type = getattr(schema, "type", None)
        payload = getattr(schema, "payload", None)

        if schema_type == _ANSWER:
            return self._map_answer(payload)
        if schema_type == _WORKFLOW_FINAL:
            return QueryChunk.of_final_answer(
                self._serialize_completed(payload),
                event_type=QueryChunk.EVENT_FINAL_ANSWER_CHUNK,
            )
        if schema_type == _INTERACTION:
            delegation = self._delegation_of(payload)
            if delegation is not None:
                # 远端委派（FEAT-004 §4.2）：交编排层拦截处理，**不**作用户可读文本投影
                # ——投影出去用户会看到一坨内部载荷，且撞 FEAT-008 的用户交互边界。
                return QueryChunk.of_interrupt(
                    interaction_id=self._interaction_id(payload), delegation=delegation
                )
            index = getattr(schema, "index", None)
            pending_call = self._pending_call_of(payload, index)
            return QueryChunk.of_interrupt(
                content=self._interaction_content(payload),
                interaction_id=self._interaction_id(payload),
                pending_call=pending_call,
                # 端侧工具中断的交互项由待决调用写出（`PendingToolCall.to_item`），其余中断在这里写好：
                # 同一轮有多个中断时，入站层把它们合成一个等待点（上游 `normalizeInterrupts`）。
                interaction=None if pending_call is not None else self._interaction_item(payload, index),
            )
        if schema_type is None:
            # 无 type 的帧显式过滤（不以空 COMPLETED 掩盖，§7）。
            #
            # **必须记日志**：过滤本身是对的——把认不出的帧当内容投出去会污染对外流；
            # 但静默过滤会让「框架产出了预期外的形态」这件事在运行期完全不可见，
            # 表现为结果莫名少了一段，而没有任何线索指向这里。
            #
            # **只记结构不记内容**：帧载荷可能含业务文本或凭据。属性名与类型足够定位
            # 是哪种帧被丢了，内容进日志则是一处泄漏面。
            _logger.warning(
                "框架产出无类型标记的帧，已过滤：帧类型=%s 可见属性=%s",
                type(schema).__name__,
                sorted(a for a in dir(schema) if not a.startswith("_"))[:8],
            )
            return None
        return self._map_output(str(schema_type), payload)

    # ── 终态 answer：由 result_type 分 COMPLETED / FAILED ─────────────────
    @classmethod
    def _map_answer(cls, payload: Any) -> QueryChunk:
        output = cls._text(payload, "output")
        result_type = payload.get("result_type", "") if isinstance(payload, dict) else ""
        if result_type == _RESULT_TYPE_ANSWER:
            return QueryChunk.of_final_answer(output, event_type=QueryChunk.EVENT_FINAL_ANSWER_CHUNK)
        return QueryChunk.of_error(output)  # error 或其它 result_type 一律 FAILED

    # ── 流式增量 → OUTPUT（event_type=原生 type 透传，存量兼容 pass-through）──
    @staticmethod
    def _map_output(schema_type: str, payload: Any) -> QueryChunk:
        # 对齐存量 mobile_bank format_event 的提取：content/plugin 拆出（plugin 承载 tool_* 工具名，
        # response_wrapper.py）、含嵌套 data 则以其为 data、result_type 元字段剔除——使
        # QueryChunk(chunk) → format_event 产出与存量信封一致。
        content, plugin, data = "", "", {}
        if isinstance(payload, dict):
            rest = dict(payload)
            content = str(rest.pop("content", "") or "")
            plugin = str(rest.pop("plugin", "") or "")
            rest.pop("result_type", None)  # agent-core 元字段，不入对外 data
            nested = rest.pop("data", None)
            data = nested if isinstance(nested, dict) else rest
        elif payload is not None:
            content = str(payload)
        return QueryChunk.of_event(
            event_type=schema_type, content=content, data=data, plugin=plugin
        )

    # ── 交互载荷 → 提示文本（透传，不解释业务，FEAT-008）──────────────────
    @staticmethod
    def _interaction_content(payload: Any) -> str:
        # 真实 agent-core 形态（interaction.py）：主路径 payload=InteractionOutput{id,value}
        # （pydantic BaseModel，:45/:86）；user_latest_input 路径 (node_id, value) tuple（:59）。
        value = payload
        if isinstance(payload, tuple) and len(payload) == 2:
            value = payload[1]
        elif not isinstance(payload, (tuple, dict, str)) and hasattr(payload, "value"):
            value = payload.value  # InteractionOutput.value
        # **pydantic 模型先转字典再走下面的取值**：框架承接中断后产出的交互载荷
        # 是 `ToolCallInterruptRequest` 对象（`single_agent/interrupt/response.py`），
        # 既不是 dict 也不是 tuple——不转就落到末尾的 `str(value)`，
        # **客户端收到的是 pydantic 的 repr 串**（`message='...' payload_schema={} ...`），
        # 里面虽有工具名与参数，但客户端要靠解析 repr 才拿得到，那不是契约。
        if hasattr(value, "model_dump") and callable(value.model_dump):
            value = value.model_dump()

        # value 是交互内容（Any）：透传为可读文本，不解释业务语义（FEAT-008）。
        if isinstance(value, dict):
            # **端侧工具的中断载荷整体序列化，不走文本键提前返回**：它带
            # `tool_name`／`tool_call_id`／`tool_args`，客户端据这三项才知道调哪个工具、
            # 用什么参数、结果回填到哪。只取 `message` 会把三项全丢掉——
            # 而 `message` 是人读的说明文字，不是可执行的请求。
            # 判别按**字段面**而不是按类型名：宿主可能传等价结构。
            if value.get("tool_name") and value.get("tool_call_id") is not None:
                return json.dumps(value, ensure_ascii=False, sort_keys=True, default=str)
            for key in ("content", "message", "prompt"):
                if value.get(key):
                    return str(value[key])
            # 无文本键的结构化交互载荷（如 FEAT-009 端侧工具投影 {client_tool,args,call_id}）：
            # 完整序列化透传，不丢数据——否则 client 收不到工具请求就无法回传 outcome。
            return json.dumps(value, ensure_ascii=False, sort_keys=True) if value else ""
        return str(value or "")

    @staticmethod
    def _delegation_of(payload: Any) -> Any:
        """从交互载荷里识别远端委派；非委派 → None（走用户交互中断路径）。"""
        # **导的是出站层的公共件，不是 `remote` 适配器包**：委派识别规则由两个适配器
        # 共用，属于任何一侧都会让另一侧反向依赖（见 `delegation_codec` 的模块说明）。
        from agent_runtime.adapters.outbound.delegation_codec import parse_delegation

        value = payload
        if isinstance(payload, tuple) and len(payload) == 2:
            value = payload[1]
        elif not isinstance(payload, (tuple, dict, str)) and hasattr(payload, "value"):
            value = payload.value
        # **委派中断轨产出的是框架的中断请求对象，标记在它的元数据里**
        # （`remote/delegation_rail.py`：执行工具前的回调返回中断，框架把请求包成
        # `ToolCallInterruptRequest` 交到这里）。只认顶层字典时，走对了通道的委派
        # 仍会被当成用户交互中断投影出去。沿革见台账 NAR-0259。
        if hasattr(value, "model_dump") and callable(value.model_dump):
            value = value.model_dump()
        delegation = parse_delegation(value)
        if delegation is None and isinstance(value, dict):
            delegation = parse_delegation(value.get("metadata"))
        return delegation

    @staticmethod
    def _pending_call_of(payload: Any, index: Any = None) -> PendingToolCall | None:
        """交互载荷是**端侧工具调用的中断**时，取出那次调用；否则 None。

        **按类别标记判，不按字段面判**：框架承接任何工具中断后产出的载荷都带
        `tool_call_id`／`tool_name`（例如执行前确认一类的中断），只有端侧工具轨在
        中断请求的 `metadata` 里写了类别标记。按字段面判会把别的中断也记成
        「等客户端交回工具结果」，续接时要求客户端为一个它从未收到过的工具请求交结果。
        标记的取值与上游 `ClientToolRail` 写进中断项 `context._interrupt_kind` 的一致。

        除标识与工具名外，一并取出写交互项所需的几项，取法照上游核心实现
        `JiuwenCoreAgentHandler.toInterruptData`：`index` 是框架流输出序号（参数 index，
        取自输出帧），`payload` 是框架原始交互载荷，`message` 取中断请求的说明文字，
        参数取轨写进中断请求 `metadata` 的 `arguments`（上游写在 `context` 段）。
        """
        value = payload
        if isinstance(payload, tuple) and len(payload) == 2:
            value = payload[1]
        elif not isinstance(payload, (tuple, dict, str)) and hasattr(payload, "value"):
            value = payload.value
        if isinstance(value, dict):
            metadata = value.get("metadata")
            call_id = value.get("tool_call_id")
            tool_name = value.get("tool_name")
            message = value.get("message")
        else:
            metadata = getattr(value, "metadata", None)
            call_id = getattr(value, "tool_call_id", None)
            tool_name = getattr(value, "tool_name", None)
            message = getattr(value, "message", None)
        if not isinstance(metadata, dict) or metadata.get(INTERRUPT_KIND_FIELD) != CLIENT_TOOL_INTERRUPT_KIND:
            return None
        if not call_id or not tool_name:
            return None
        arguments = metadata.get(CLIENT_TOOL_ARGUMENTS_FIELD)
        return PendingToolCall(
            tool_call_id=str(call_id),
            tool_name=str(tool_name),
            arguments=dict(arguments) if isinstance(arguments, dict) else {},
            message=str(message or ""),
            index=index if isinstance(index, int) else None,
            payload=_raw_payload(payload),
        )

    @staticmethod
    def _interaction_item(payload: Any, index: Any = None) -> dict[str, Any]:
        """一般交互中断 → 上游形态的交互项（`JiuwenCoreAgentHandler.toInterruptData`／
        `extractInteractionData`／`extractToolCallData`）。

        键与取法逐项对位：`type` 恒为 `__interaction__`；`index` 为框架流输出序号、`payload`
        为框架原始交互载荷，两项恒写；交互值是非空文本时它就是 `message`；交互值是中断请求时，
        `message` 取说明文字、`context` 取中断请求的上下文段、`toolCallId`／`toolName` 取工具调用
        的标识与工具名——都是**有才写**。本框架的中断请求没有 `context` 字段，同一段内容在
        `metadata` 里（端侧工具轨写类别标记与参数的也是它，见 `_pending_call_of`），故以非空的
        `metadata` 作 `context`；上游判的是「不为 null」，本框架的默认值是空字典，空即视为没有。
        """
        item: dict[str, Any] = {
            INTERACTION_TYPE_FIELD: INTERACTION_TYPE,
            INTERACTION_INDEX_FIELD: index if isinstance(index, int) else None,
            INTERACTION_PAYLOAD_FIELD: _raw_payload(payload),
        }
        value = payload
        if isinstance(payload, tuple) and len(payload) == 2:
            value = payload[1]
        elif not isinstance(payload, (tuple, dict, str)) and hasattr(payload, "value"):
            value = payload.value
        if isinstance(value, str):
            # 上游 `extractInteractionData` 以 `!message.isBlank()` 判：只由不换行空格组成的交互文本在
            # 上游不算空白、照写 `message`，状态正文随之取它。空白判定用 Java 口径（`is_blank_text`）。
            if not is_blank_text(value):
                item[INTERACTION_MESSAGE_FIELD] = value
            return item
        if isinstance(value, dict):
            fields = value
        elif hasattr(value, "model_dump") and callable(value.model_dump):
            fields = {key: getattr(value, key, None) for key in ("message", "metadata", "tool_call_id", "tool_name")}
        else:
            return item
        message = fields.get("message")
        if isinstance(message, str) and message:
            item[INTERACTION_MESSAGE_FIELD] = message
        context = fields.get("metadata")
        if isinstance(context, dict) and context:
            item[PENDING_ITEM_CONTEXT_FIELD] = dict(context)
        for source, target in (
            ("tool_call_id", PENDING_ITEM_CALL_ID_FIELD), ("tool_name", PENDING_ITEM_TOOL_NAME_FIELD),
        ):
            found = fields.get(source)
            if found:
                item[target] = str(found)
        return item

    @staticmethod
    def _interaction_id(payload: Any) -> str:
        # 续跑锚点 id：InteractionOutput.id（pydantic）/ (node_id, value) tuple 取 node_id /
        # dict 取 "id"。用作 ResumeInput.recovery_point_id（id 绑定续接 user_inputs[id]）。
        if isinstance(payload, tuple) and len(payload) == 2:
            return str(payload[0] or "")
        if isinstance(payload, dict):
            return str(payload.get("id", "") or "")
        return str(getattr(payload, "id", "") or "")

    @staticmethod
    def _text(payload: Any, key: str) -> str:
        if isinstance(payload, dict):
            return str(payload.get(key, "") or "")
        return str(payload or "")

    @staticmethod
    def _serialize_completed(payload: Any) -> str:
        # workflow_final：payload 是端节点输出的键控 dict（workflow.py 的 stream_process 里的 get_outputs()），
        # §4.1「output=payload（整个 payload）」——完整序列化不丢数据（对外 wire 形态待部署级 E2E 核）。
        if isinstance(payload, (dict, list)):
            return json.dumps(payload, ensure_ascii=False, sort_keys=True)
        return str(payload or "")
