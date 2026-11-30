# coding: utf-8

"""内建默认通道 MobileBankChannel（存量定制通道收编为首个 RestChannel 实例）。

对外行为与存量逐字节一致（L2-overview §5 对外锁）；对内是 TO-BE 洋葱的 inbound
adapter，只做"结果 → 对外信封"的投影，不承载执行 / 状态 / 错误分类语义（那些归
application 与标准入口）。

出向投影 format_event + 入向映射 parse_request/build_context + 执行前 4xx 错误信封
format_error 均已落地（后者对齐存量 dispatch.py 各 response_content）。versatile_proxy
（Feat-Func-002b《远端服务代理》）/ sub_task（workflow）不属本 openJiuwen agent 对外路径，各自切片承接。
"""

from __future__ import annotations

from collections.abc import Iterable, Mapping
from typing import Any

from agent_runtime.adapters.inbound.rest.channel import (
    MultipartBody,
    RestChannel,
    SyncOutcome,
)
from agent_runtime.adapters.inbound.rest.form_values import parse_form_value
from agent_runtime.adapters.inbound.rest.parsed import ParsedRestRequest
from agent_runtime.adapters.inbound.rest.projection import (
    to_agent_envelope,
    to_sub_task_envelope,
)
from agent_runtime.adapters.inbound.rest.sync_envelope import (
    legacy_sync_envelope,
    wait_payload_fields,
)
from agent_runtime.domain.agent_event import AGENT_EVENT_KEY
from agent_runtime.domain.context import CALLER_PARAMS_KEY, ServeRequest
from agent_runtime.domain.message_part import (
    KIND_DATA,
    KIND_RAW,
    KIND_TEXT,
    MessagePart,
)
from agent_runtime.domain.result import QueryChunk
from agent_runtime.domain.task.state_machine import TaskState

#: 同步信封 `event` 位的词汇：`task_` 前缀加 A2A 状态名的小写。**这是我方宿主侧的命名选择**，
#: 借用了 `agent-solution` 的 `common/example/` 下宿主示例的写法（`STATUS_EVENT_MAP` 七态全映射），
#: 示例不在对标范围内、不构成权威依据；七态全映射是为了本版真会出现的 `WORKING`（协作式取消）
#: 与 `CANCELED`（调用方主动取消）都有名字，不落兜底。
_SYNC_EVENT_BY_STATE = {
    TaskState.SUBMITTED: "task_submitted",
    TaskState.WORKING: "task_working",
    TaskState.COMPLETED: "task_completed",
    TaskState.INPUT_REQUIRED: "task_input_required",
    TaskState.FAILED: "task_failed",
    TaskState.CANCELED: "task_canceled",
    TaskState.REJECTED: "task_rejected",
}
_SYNC_EVENT_DEFAULT = "task_result"


class MobileBankChannel(RestChannel):
    """RestChannel 的内建默认实现。name 固定 'mobile_bank'。

    同步信封（Feat-Func-022b §4.7、§8.1）：成功、取消、执行中为两键
    `{"success": true, "answer": …}`，与存量逐字节一致；执行失败为
    `{"success": false, "answer": …, "error": …}`——对存量的有意偏离（用户裁定：存量失败
    仍返回成功真值是缺陷，新版本修正）。中断态在基础键之后带 `message`（中断正文，同为用户
    裁定的缺陷修正）——**默认通道也带**，与失败态带 `error` 同构。
    `sync_state_fields`（用户裁定）：默认 `False`；`True` 时在基础键之后追加
    `state`（`TASK_STATE_` 前缀的 A2A 状态名）、`event`（七态词汇，见上），中断时再追加
    `message`（中断正文）、批量时追加 `items`，其余有交互值时追加 `_interrupt`。
    基础键的取值与键序在任何形态下都不动。
    这是宿主装配时对通道对象的选择，不是配置项（022b §6.1「开关即装配」）。沿革见台账 NAR-0115。
    """

    name = "mobile_bank"

    def __init__(self, *, sync_state_fields: bool = False) -> None:
        self._sync_state_fields = bool(sync_state_fields)

    def format_response(self, outcome: SyncOutcome) -> dict[str, Any]:
        """同步结果 → 对外 JSON 信封（`RestChannel.format_response`）。"""
        body = legacy_sync_envelope(outcome)
        if not self._sync_state_fields:
            return body
        # message、items 或 _interrupt 要排在状态位之后，不能就地留着。
        #
        # 基础信封在中断时自带 `message`，而本通道开关开时键序为 `success`／`answer`／
        # （失败 `error`）／`state`／`event`／`message`／（可选 `items` 或 `_interrupt`）。
        # 就地追加 `state` 与 `event` 会把它们排在 `message` 之后，本通道的对外形态因而变样——
        # 先摘出交互字段，加完状态位后依次放回；单个完整值占 _interrupt 位。沿革见台账 NAR-0116。
        message = body.pop("message", None)
        items = body.pop("items", None)
        interrupt = body.pop("_interrupt", None)
        body["state"] = f"TASK_STATE_{outcome.state.name}"
        body["event"] = _SYNC_EVENT_BY_STATE.get(outcome.state, _SYNC_EVENT_DEFAULT)
        if message:
            body["message"] = message
        if items is not None:
            body["items"] = items
        if interrupt is not None:
            body["_interrupt"] = interrupt
        return body

    def format_event(
        self,
        result: QueryChunk,
        *,
        agent_id: str,
        conversation_id: str,
        elapsed: float,
    ) -> dict[str, Any] | None:
        """QueryChunk → 对外 agent 信封。

        投影规则（对齐存量 mobile_bank_channel.format_event 的对外形态）：
          - `error` / `interrupt`：归一为 interrupt_start 帧，success=False（error）/
            True（interrupt），error 仅 error 帧承载；
          - `chunk`：按其语义事件名投影为 agent event（**含终答内容帧**）；
          - 完成不出帧：完成=流正常结束（002 §2.4），终态由 Task 状态承载。
        """
        # **完成信号不出帧，终答块照常出帧**（Feat-Func-002b §4.4）。
        #
        # 存量 `format_event` 只对 `event_type == "completed"` 返回 None；终答在存量是
        # `final_answer_chunk`，走兜底分支出帧，前端靠随后的 `final_answer_end` 感知回答结束。
        # 两种块靠事件名分开，不靠同时盖着两者的旧标记 `is_final_answer`：确定性 Workflow
        # 没有中间事件，唯一的输出就是终答，一起吞掉即 0 字节空流。
        # 这里只吞完成信号，终答块落到下面的兜底分支。沿革见台账 NAR-0117。
        if result.is_completion:
            return None

        if result.type == QueryChunk.TYPE_ERROR:
            msg = result.message
            return to_agent_envelope(
                event_type="interrupt_start",
                content=msg,
                data={},
                agent_id=agent_id,
                conversation_id=conversation_id,
                elapsed=elapsed,
                success=False,
                error=msg,
            )

        if result.type == QueryChunk.TYPE_REMOTE_AGENT_OUTPUT:
            # **远端成员的过程输出逐帧投射为 `sub_task` 帧**，与存量同形：存量
            # `remote_agent_handler.py` 的 `_run_one_sub_agent` 对远端每个 artifact 帧调一次
            # `_emit_sub_task(turn_ctx, path, "agent", frame)`，属子智能体族（`_drive_sub_agent`）。
            #
            # 存量 `_emit_sub_task` 产出
            # `{"type": "sub_task", "data": {sub_task_path, node_kind, data}}`，
            # 逐帧那处把**远端原始帧整个**作为内层 `data`。本处同构：内层取远端原始帧整个，
            # 路径取父路径 + 本跳（我方一层委派时父路径为空），`node_kind` 取 `agent`。
            # 内层取窄会让事件名落到兜底值 `thought`、`data` 与插件位恒空；路径只取本跳会丢掉
            # 父前缀，下游按路径长度算出的深度恒为 1。
            #
            # 远端帧与路径由领域帧带过来（`QueryChunk.of_remote_agent_output`
            # 的 `source` 与 `sub_task_path`）。取不到时回落到只带正文——那是
            # 未经批次转发的合成帧，不该让投射失败。沿革见台账 NAR-0118。
            projection = result.data.get("projection") or {}
            target = str(projection.get("target") or "")
            path = result.data.get("sub_task_path")
            if not isinstance(path, list) or not path:
                path = [target] if target else []
            source = result.data.get("source")
            inner = source if isinstance(source, dict) and source else {"content": result.content}
            # FEAT-027 的多跳事件标签（`CL-a478580fcc48`：私有 SSE 出口须保留 agentEvent 的
            # 公共字段与语义）。**挂进内层 `data` 位，不动冻结的四键**——冻结面是
            # `custom_rsp_data` 的键集（`frozen_contract_facts.SUB_TASK_CUSTOM_RSP_DATA_FIELDS`），
            # `data` 的内容不在其内，故两条要求可兼得，不构成对外兼容与遵从上位的冲突。
            label = result.data.get(AGENT_EVENT_KEY)
            if isinstance(label, dict):
                inner = {**inner, AGENT_EVENT_KEY: label}
            return to_sub_task_envelope(
                sub_task_path=[str(p) for p in path],
                node_kind="agent",
                inner=inner,
                agent_id=agent_id,
                conversation_id=conversation_id,
                elapsed=elapsed,
            )

        if result.type == QueryChunk.TYPE_CANCEL:
            # **取消帧不出帧**（Feat-DFX-003b §4.2.2 第 8 行）：不这么写它会落到下面的兜底
            # 分支，产出一个事件名为空的信封——对外出现一个既非错误也非中断、正文为空的
            # 帧，客户端无从判断这一轮发生了什么。取消的可观察形态是「流在已发出的帧之后
            # 结束」加外置 Task 的取消态，与客户端取消那一路一致。
            return None

        if result.type == QueryChunk.TYPE_INTERRUPT:
            content = result.content
            # 批量等待点沿用 data.items；单个等待点的完整交互值放 data._interrupt，
            # 不用可读正文替代审批参数（022b §4.7）。
            return to_agent_envelope(
                event_type="interrupt_start",
                content=content,
                data=wait_payload_fields(result.interaction),
                agent_id=agent_id,
                conversation_id=conversation_id,
                elapsed=elapsed,
                success=True,
                error="",
            )

        # sub_task：走子任务信封（Feat-Func-022b §4.1 第 5 条）。
        # **必须在兜底之前**——它的外层结构与智能体信封不同（内层四键），
        # 落到兜底分支会被当成普通事件包成六字段内层。
        if result.event_type == "sub_task":
            payload = result.data.get("data")
            payload = payload if isinstance(payload, dict) else {}
            return to_sub_task_envelope(
                sub_task_path=payload.get("sub_task_path") or [],
                node_kind=str(payload.get("node_kind") or "agent"),
                inner=payload.get("data"),
                agent_id=agent_id,
                conversation_id=conversation_id,
                elapsed=elapsed,
            )

        # chunk（内容帧，含终答）
        payload = result.data.get("data")
        payload = dict(payload) if isinstance(payload, dict) else {}
        # **自带嵌套载荷时用内层整体替换外层**（Feat-Func-022b §4.2 第 3 步）：
        # 存量兜底分支弹出 content/plugin 后，若剩余里还有 `data` 键且为字典，
        # 就用它替换整个载荷——外层的其余同级字段随之丢弃，不是与内层合并。
        # 漏这一步会多套一层，`tool_end` 这类自带 data 的事件即与存量不一致。
        nested = payload.get("data")
        if isinstance(nested, dict):
            payload = nested
        return to_agent_envelope(
            event_type=result.event_type,
            content=result.content,
            data=payload,
            agent_id=agent_id,
            conversation_id=conversation_id,
            elapsed=elapsed,
            plugin=result.plugin,
        )

    #: multipart 表单里承担分发语义、**不转片段**的字段名（详设 §4.9「控制字段不转片段」）。
    #:
    #: 会话标识、智能体标识、流式开关本就不是「消息内容」，而是分发语义。
    #: `input` 是主输入在请求体里的嵌套键：入口层把表单的主输入归一进它（详设 §4.9）。
    #: 主输入已进查询文本，再转一个片段会让同一段内容在 `last_user_query()` 与
    #: `last_user_parts()` 里各出现一次，业务 Agent 无从判断该用哪个。入口交来的
    #: 表单字段已不含归一后的主输入，这一项只对客户端自带的同名字段起作用。
    _CONTROL_FIELDS = frozenset(
        {"conversation_id", "conv_id", "agent_id", "stream", "input"}
    )

    # ── 入向映射（北 HTTP → ParsedRestRequest → ServeRequest）──────
    def parse_request(
        self,
        body: Any,
        *,
        path_params: Any,
        headers: Any = None,
        params: Any = None,
    ) -> ParsedRestRequest:
        if not isinstance(body, dict):
            raise ValueError("request body must be a dict")
        path_params = path_params or {}
        headers = headers or {}
        params = params or {}
        conversation_id = str(
            path_params.get("conversation_id")
            or path_params.get("conv_id")
            or body.get("conversation_id")
            or ""
        )
        agent_id = str(path_params.get("agent_id") or body.get("agent_id") or "")
        if not conversation_id:
            raise ValueError("conversation_id is required")
        if not agent_id:
            raise ValueError("agent_id is required")
        query = self._extract_query(body)
        return ParsedRestRequest(
            conversation_id=conversation_id,
            agent_id=agent_id,
            query=query,
            body=body,
            headers=headers,
            params=params,
            stream=bool(body.get("stream", True)),
            trace_id=self._extract_trace_id(body, headers),
            # 路径里的项目标识即本入口的租户（理由见 ParsedRestRequest.tenant_id）。
            tenant_id=str(path_params.get("project_id") or ""),
            # multipart 的文件与表单字段转中立片段；JSON 请求恒为空元组（§4.9）。
            # **只认 multipart 请求体上挂的文件与表单原文，不读请求体的字典内容**：请求体里
            # 控制字段以外的业务字段一旦被当作表单字段，JSON 请求里取值为数字或 JSON 文本的
            # 字段都会转出片段，交给框架的输入随之多出一项——JSON 路径就不再一字不变。
            parts=(
                self._to_parts(body.files, body.form_fields)
                if isinstance(body, MultipartBody)
                else ()
            ),
        )

    @classmethod
    def _to_parts(
        cls, files: Iterable[Iterable[Any]], form_fields: Mapping[str, str]
    ) -> tuple[MessagePart, ...]:
        """multipart 的文件与表单字段转中立片段（FEAT-036 R-RT-4，详设 §4.9）。

        **次序：文件在前、字段在后，各自保序。** 照上游——它把文件与普通字段分两个
        通道承接，其宿主适配样例也是先转文件、再转字段。权威对这条路只要求
        「转成片段后进同一链路」，未规定两者的相对位置。

        **文件字段到手即是解码后的字节**，这条路上没有 base64 这个概念（与标准入口不同）。

        **控制字段不转片段**（`_CONTROL_FIELDS`）：分发语义那几项本就不是「消息内容」，
        主输入所在的嵌套键也在其中——它已进查询文本，转了会让同一段内容出现两次。
        **按字段名判，不按取值判**：按取值比对主输入会在「某个字段恰好与指令同文」时
        误跳一条合法片段，而字段名是客户端自己给的、稳定。

        **字段一半只读表单原文 `form_fields`，从不读请求体的字典内容**：请求体对 JSON
        请求是客户端的原始报文，对 multipart 请求是表单字段并入后的结果，单看字典分不出
        字段来自哪条路；且字典里的取值已按 JSON 解析过，看不出原文是不是 JSON。
        两者都只在 multipart 请求体上才有（`MultipartBody`），JSON 请求不进本方法，
        片段为空元组，由 `build_context` 按纯文本退化处理。

        **这条通道上「数据片段」只有 multipart 一个来源**，JSON 请求的嵌套字典不转片段。
        护栏确认应答按详设 `Feat-DFX-003b` §4.6.1 是**数据片段**
        `data.guardrail_confirm = {tool_call_id, action, feedback}`（与上游同一形态），
        所以它在这条通道上**只能经 multipart 普通表单字段到达**：字段值是整份数据段的
        JSON，解析后成为 `kind=data` 片段。JSON 体提交的确认从来不会成为片段——整条消息
        退化为纯文本，`GuardrailConfirmationHandoff` 取不到载荷，请求按普通续接或新请求处理
        （§4.6.4「无 `guardrail_confirm` 即普通请求」）。这是通道的片段来源决定的，
        不是确认专用的排除；判据 `test_rest_permission_pending_order.py` 按 multipart 构造确认。

        只带纯文本字段的 multipart 请求，其 text 片段同样送到业务 Agent：`build_context`
        以 `text_parts_are_content=True` 调 `ServeRequest.of_parts`，只在一个片段都没有时才
        退化为纯文本构造（FEAT-036 R-RT-4）。沿革见台账 NAR-0119。
        """
        parts: list[MessagePart] = []
        for item in files:
            field_name, filename, media_type, data = item
            parts.append(
                MessagePart(
                    kind=KIND_RAW,
                    raw=bytes(data or b""),
                    filename=str(filename or ""),
                    media_type=str(media_type or ""),
                    # 字段名是客户端给的语义标签，业务 Agent 靠它分辨哪个文件是什么。
                    metadata={"field_name": str(field_name or "")},
                )
            )
        for key, value in form_fields.items():
            if key in cls._CONTROL_FIELDS:
                continue
            text = value if isinstance(value, str) else str(value)
            # **能不能按 JSON 解析，照上游 `parseJsonOrPlainText` 判**（`parse_form_value`）：
            # 解析失败一律退回原文、转 text 片段，请求照常受理。嵌套过深也是解析失败——
            # 上游的深度超限异常是其解析异常的子类，同样退回原文，不回 400。沿革见台账 NAR-0120。
            parsed_as_json, decoded = parse_form_value(text)
            if parsed_as_json:
                parts.append(MessagePart(kind=KIND_DATA, data=decoded))
            else:
                parts.append(MessagePart(kind=KIND_TEXT, text=text))
        return tuple(parts)

    def build_context(self, parsed: ParsedRestRequest) -> ServeRequest:
        # 去协议化：ParsedRestRequest → 框架无关执行上下文。conversation=session；trace_id 入
        # metadata（关联/可观测）；stream 是入向路由控制、不进领域上下文。
        user_id = self._extract_user(parsed.headers)
        # **调用方的 URL 查询串随请求带下去**：南向 Versatile 出站要把它原样拼到
        # 打给远端的 URL 上（存量 `versatile_proxy.py` 的 `dispatch_stream` 与上游扩展仓
        # `VersatileHttpClient` 都这么做）。只落在会话快照里的话，直连 Versatile 那一跳取不到它。
        # 沿革见台账 NAR-0121。
        metadata = {
            "trace_id": parsed.trace_id,
            "agent_id": parsed.agent_id,
            CALLER_PARAMS_KEY: dict(parsed.params or {}),
            # **原始请求体随请求带下去**：存量把它交给宿主 Agent（`context["body"]`），
            # 宿主 Agent 从 `custom_data` 等字段取业务载荷；本版按关联事实透传，不解释。
            ServeRequest.REQUEST_BODY_META_KEY: dict(parsed.body or {}),
        }
        # **带片段走 `of_parts`，不带片段退化为 `of_text`**（FEAT-036 R-RT-4，详设 §4.9）。
        # 退化不是「写一个空的片段键」：纯文本兼容那条 MUST 的判据钉的是纯文本请求首条消息的
        # 键集恰为角色与内容两项，多一个空键即转红。JSON 请求与只带控制字段的 multipart 请求
        # 都走这一支。带片段时**文本片段也是内容**（`text_parts_are_content`）：它们来自
        # 主查询以外的表单字段，只带文本字段时也要送到业务 Agent，照上游 `CustomRestA2ABridge`。
        #
        # **两支各自显式传参，不用字典展开**：展开会把关键字的类型推成宽泛的对象，
        # 类型信息在展开处丢失，类型检查在每个形参上各报一条。
        # 租户那一项是权威 `CL-1468a0b8a111` 的 MUST：缺了它租户隔离不成立，而报文看不出来。
        # 沿革见台账 NAR-0122。
        if parsed.parts:
            return ServeRequest.of_parts(
                parsed.query,
                parsed.parts,
                conversation_id=parsed.conversation_id,
                user_id=user_id,
                tenant_id=parsed.tenant_id,
                stream=parsed.stream,
                metadata=metadata,
                text_parts_are_content=True,
            )
        return ServeRequest.of_text(
            parsed.query,
            conversation_id=parsed.conversation_id,
            user_id=user_id,
            tenant_id=parsed.tenant_id,
            stream=parsed.stream,
            metadata=metadata,
        )

    # 执行前 4xx 错误信封（对齐存量 api/dispatch.py 各 response_content，逐字节一致）。
    # stage → (error code, message 模板)；{detail} 注入异常/明细。
    #: 执行前错误的六类规格（Feat-Func-022b §2.3.4）。键是发生阶段，值是对外的
    #: `error` 位与 `message` 模板。**模板逐字对齐存量**——文案是对外契约的一部分，
    #: 改一个标点即破坏兼容。
    _ERROR_SPECS = {
        "content_type": ("unsupported_media_type", "请求数据格式需为 application/json"),
        "json_parse": ("invalid_json", "请求 body 非合法 JSON 格式：{detail}"),
        # multipart 解析失败，含解析器按限额拒绝超大文件或超多字段（详设 §4.9）。
        # **错误码取上游同名值**：上游把容器级解析失败映射为稳定的 `invalid_multipart`，
        # 两侧客户端看到同一个码。**这是本入口自己的 4xx 信封**，不是 JSON-RPC
        # 的参数错误码——那是标准协议入口的表面，两条入口的错误面本就各归各。
        # **文案整句由入口给**：入口一律传上游固定文案 `Failed to resolve the multipart request`
        # （`router.MULTIPART_RESOLVE_FAILED`），此处不再加中文前缀，客户端看到的与上游逐字相同。
        "multipart_parse": ("invalid_multipart", "{detail}"),
        "body_type": ("invalid_body", "请求 body 必须是 JSON 对象（dict）"),
        "parse": ("invalid_request", "{detail}"),
        # 通道转出的片段违反协议层限额（总数、单片段大小、文件名、元数据等，详设 §4.9）。
        # **错误码与文案前缀取上游同名值**（`CustomRestA2ABridge.validateParts`）：存量没有
        # 片段这一概念、没有可对齐的存量码，故照上游；`{detail}` 是两条入站共用的违规描述。
        "part_limits": ("invalid_custom_request", "Invalid parts: {detail}"),
        # 通道未匹配：分发与取消两端点共用同一形态，`detail` 位是请求路径。
        "channel_route": ("channel_route_not_found", "no channel route matched: {detail}"),
        # 准入拒绝（503，详设 Feat-DFX-002b §2.3.3）：码与文案逐字取上游
        # `CustomRestFailure(503, "concurrent_limit_reached", "Concurrent task limit reached")`。
        # `detail` 位是入口传入的失败描述句子（`router.ADMISSION_REJECTED_DETAIL`），
        # 模板直接取它——对外 `message` 就是那一句，码与文案各有唯一来源。
        "admission": ("concurrent_limit_reached", "{detail}"),
        # 会话里已有不能接续的 Task（409，上游 `CustomRestA2ATaskResolver.resolveTaskId`）：阶段名即对外码，
        # `detail` 位是上游逐字文案（`task_binding.ConversationTaskConflict`）。
        "conversation_busy": ("conversation_busy", "{detail}"),
        "conversation_not_resumable": ("conversation_not_resumable", "{detail}"),
        "conversation_task_conflict": ("conversation_task_conflict", "{detail}"),
        "conversation_task_ambiguous": ("conversation_task_ambiguous", "{detail}"),
        # 起轮前任务存储不可用（503）：码与文案逐字取上游 `CustomRestA2ATaskResolver.loadTasks` 的
        # `CustomRestFailure(503, "task_store_unavailable", "The task store is unavailable")`。
        "task_store_unavailable": ("task_store_unavailable", "{detail}"),
        # 同步投影返回空：与上游 `CustomRestA2ABridge.projectTask` 同一错误码，500。
        "response_projection": (
            "adapter_execution_failed",
            "the custom response could not be projected: {detail}",
        ),
    }

    def format_error(self, error: Any, *, stage: str) -> dict[str, Any]:
        """入口错误信封：{success:False, error:<code>, message:<msg>}（存量形态；
        执行前各阶段的 4xx/503 等拒绝都经它成形，含满额准入拒绝）。
        """
        code, template = self._ERROR_SPECS.get(stage, ("invalid_request", "{detail}"))
        return {"success": False, "error": code, "message": template.format(detail=error)}

    @staticmethod
    def _extract_query(body: dict[str, Any]) -> str:
        # 对齐存量 mobile_bank_channel._extract_query：input.query 优先，其次 custom_data.inputs.query。
        if isinstance(body.get("input"), dict):
            query = body["input"].get("query", "")
            if query:
                return str(query)
        if isinstance(body.get("custom_data"), dict):
            inputs = body["custom_data"].get("inputs", {})
            if isinstance(inputs, dict):
                return str(inputs.get("query", "") or "")
        return ""

    @staticmethod
    def _extract_trace_id(body: dict[str, Any], headers: dict[str, Any]) -> str:
        # 对齐存量：body 优先、其次 headers，键 trace_id/traceid/x-trace-id/x-request-id。
        keys = ("trace_id", "traceid", "x-trace-id", "x-request-id")
        for key in keys:
            value = body.get(key)
            if value:
                return str(value)
        for key in keys:
            value = headers.get(key) or headers.get(key.upper())
            if value:
                return str(value)
        return ""

    @staticmethod
    def _extract_user(headers: dict[str, Any]) -> str:
        # 存量身份 header（frozen_facts：x-user-id / cust-userid）。
        for key in ("x-user-id", "cust-userid"):
            value = headers.get(key) or headers.get(key.upper())
            if value:
                return str(value)
        return ""
