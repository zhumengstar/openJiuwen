# coding: utf-8
# 超长行全在注释与文档串：权威路径必须连写才可复制跳转，Markdown 表格断行即损坏。
# 对齐上游 checkstyle 对 Javadoc 续行的同类排除；代码行宽由 ruff formatter 保证。
# pylint: disable=line-too-long


"""领域结果表面 QueryResponse / QueryChunk（洋葱最内层，零框架依赖）。

adapter 把各框架的原生输出归一为本模型，application/inbound 只认本模型，不认
任何框架私有类型（依赖倒置：外层依赖内层抽象）。

权威（L2-overview §2.1 · Feat-Func-002b §2.4 · java `spec/dto`）：
- `QueryChunk{type, data}` —— **仅两字段**；
  `type ∈ {chunk, interrupt, error, remote_agent_output, cancel}` 为 **String 常量**
  （非 enum，对齐上游 `QueryChunk` 的
  `TYPE_CHUNK/TYPE_INTERRUPT/TYPE_REMOTE_AGENT_OUTPUT/TYPE_ERROR/TYPE_CANCEL`）。
  `remote_agent_output` 由根设计 `L2-overview §2.1` 登记为 active，同节明写「该取值不得删除」；
  缺它本模型就无法表达上游能表达的一类事实（远端智能体的业务输出及其来源出处）。
- `QueryResponse{result, conversation_id}` —— 非流式 query 的聚合响应。
- **成功完成不是 chunk 类型，而是流正常结束**（`StopAsyncIteration` ≡ java
  `onComplete()`）——不得臆造 `COMPLETED` 类型（002 §2.4 红线）。终答作为
  **内容 chunk** 投递后结束（002 §4.1），不得被终止标记吞掉。
- **对外信封兼容锚**：QueryChunk 不承载存量信封字段；存量信封
  （`event_type`/`content`/`plugin`/`data`）由 access-layer 的 wire 投影从
  `data` 载荷重建（002 §2.4）。沿革见台账 NAR-0665。
"""
from __future__ import annotations

import json
from collections.abc import Mapping
from dataclasses import dataclass, field
from typing import Any, Optional, cast

from agent_runtime.domain.interrupt_anchor import PendingToolCall
from agent_runtime.domain.remote.delegation import RemoteDelegation

#: 取消原因的日志格式（详设 §4.2.3 第 637 行：信息级一条，含会话标识与原因，不截断）。
#: **措辞只在这里定义一次**：三个取消帧拦截点各自调用，不得另写一句——同一件事在日志里
#: 出现两种说法，按日志排查的人得先猜哪句是真的。
CANCEL_REASON_LOG = "执行方请求取消：会话=%s 原因=%s"


@dataclass(frozen=True)
class QueryResponse:
    """非流式 query 的聚合响应（对齐 java `spec/dto/QueryResponse`）。"""

    result: Any = None
    conversation_id: str = ""
    #: 一次成功响应的结构化元数据（Feat-Func-001b §2.3.2，对齐上游 `spec/dto/QueryResponse`
    #: 的同名字段）。可空；缺省 `None`；`None` 与 `{}` 等价，均表示「无」；缺失时对外零差异。
    metadata: Optional[dict[str, Any]] = None


@dataclass(frozen=True)
class ResponseMetadataPayload:
    """响应元数据尾帧的载荷（Feat-Func-001b §2.3.2）。

    **独立类型不是裸映射**：尾帧的识别以载荷类型为准、不以事件名为准——框架原生
    事件的类型名经适配器原样透传为 `event_type`，名为 `response_metadata` 的原生事件
    因此不会被误认为尾帧（框架原生事件构造不出这个类型）。

    流内至多一个且是最后一帧；仅元数据非空时存在；永不越过编排层
    （编排层在处理器边界拦下，见 `application/serve.py`）。
    """

    metadata: Mapping[str, Any]


@dataclass(frozen=True)
class QueryChunk:
    """流式增量帧：仅 `{type, data}`（对齐 java `spec/dto/QueryChunk`）。

    - `chunk`：原生增量输出（含**终答**内容帧）；
    - `interrupt`：需用户输入 / 远端继续（→ Task INPUT_REQUIRED）；
    - `error`：异常 / 不可恢复（→ Task FAILED）；
    - `remote_agent_output`：远端智能体的业务输出，携带来源出处。**状态语义与
      `chunk` 相同**——根设计 `L2-overview §2.1` 的第 1 条附带约束：上游流式分支
      只对 `error` 与 `interrupt` 开特殊处理，其余类型走同一兜底路径、保持 WORKING
      （上游 `A2AAgentExecutor.handleStreamingChunk`、`A2AAgentExecutor.streamChunkFailure`）。

    载荷一律进 `data`：内容帧放 `event_type`/`content`/`plugin`/`data` 等存量
    信封重建所需字段；错误帧放 `message`/`code`/`kind`；中断帧放 `content`/
    `interaction_id`。顶层不新增字段（兼容锚）。沿革见台账 NAR-0666。
    """

    TYPE_CHUNK = "chunk"
    TYPE_INTERRUPT = "interrupt"
    #: 远端智能体的业务输出（上游 `QueryChunk.java` 的 `TYPE_REMOTE_AGENT_OUTPUT`）。
    #: 载荷两段：`content` 为业务输出正文，`projection` 携带批次标识、委托关联键与目标名。
    TYPE_REMOTE_AGENT_OUTPUT = "remote_agent_output"
    TYPE_ERROR = "error"
    #: 取消帧：执行方请求终止，runtime 据此把 Task 迁到取消终态（DFX-003 §4.2.3）。
    #: 取值与上游 `QueryChunk.TYPE_CANCEL` 一致。原因**只进日志**：不进审计记录、
    #: 不上 wire、不截断（详设 §4.2.3）。
    TYPE_CANCEL = "cancel"

    #: 终态语义的两个事件名（Feat-Func-002b §4.4）。**终答与完成信号是两种块**，靠事件名
    #: 区分——与上游同法（Java 在消费端按信封类型判终答，`QueryChunk` 无终答字段）、
    #: 与存量同名（存量的终答事件是 `final_answer_chunk`、完成信号是 `completed`）。
    #: 翻译件与投影件都从这里取，不各自写死。
    EVENT_FINAL_ANSWER_CHUNK = "final_answer_chunk"
    EVENT_COMPLETED = "completed"
    #: 响应元数据尾帧的事件名（Feat-Func-001b §2.3.1）。**只是事件名**——尾帧的识别
    #: 以载荷类型（`ResponseMetadataPayload`）为准，不以本事件名为准。
    EVENT_RESPONSE_METADATA = "response_metadata"

    type: str = TYPE_CHUNK
    data: dict[str, Any] = field(default_factory=dict)

    # ── 构造器（意图清晰、防错配 type 与载荷）──────────────────────────
    @classmethod
    def of_chunk(cls, data: dict[str, Any] | None = None) -> "QueryChunk":
        """原生增量输出帧。data 承载存量信封重建所需字段。"""
        return cls(type=cls.TYPE_CHUNK, data=dict(data or {}))

    @classmethod
    def of_event(
        cls,
        event_type: str,
        *,
        content: str = "",
        data: dict[str, Any] | None = None,
        plugin: str = "",
    ) -> "QueryChunk":
        """语义事件内容帧（存量 `format_event` 信封的上游）。

        `event_type` 是 Agent 原生语义事件名（thought / tool_start /
        final_answer_chunk 等），由 adapter 内部翻译件从框架原生流归一而来；
        access-layer channel 据此投影为对外 wire 形态。
        """
        payload: dict[str, Any] = {"event_type": event_type, "content": content, "plugin": plugin}
        if data:
            payload["data"] = dict(data)
        return cls(type=cls.TYPE_CHUNK, data=payload)

    @classmethod
    def of_final_answer(
        cls, content: str = "", *, event_type: str = EVENT_FINAL_ANSWER_CHUNK
    ) -> "QueryChunk":
        """**终答块**：普通内容块，事件名默认为存量的 `final_answer_chunk`。

        默认事件名是终答（`EVENT_FINAL_ANSWER_CHUNK`）：调用方绝大多数就是在说「这是最终答案」
        ——参考宿主、E2E 服务端、判据替身皆然。**完成信号必须显式传 `event_type=EVENT_COMPLETED`**
        （宿主 completed 事件、远端 COMPLETED 状态正文、终态查询回落这四处）。
        默认名不取 `final_answer`：`is_answer` 与 `is_completion` 都不认它，漏改的调用点会让
        A2A 完成态没有正文。

        002 §4.1 红线：终答必须作为内容 chunk 投递，**不得**被终止标记吞掉；
        完成语义由「流正常结束」表达，而非某种 COMPLETED 帧。沿革见台账 NAR-0667。
        """
        return cls(
            type=cls.TYPE_CHUNK,
            data={"event_type": event_type, "content": content, "plugin": ""},
        )

    @classmethod
    def of_completion(cls, content: str = "") -> "QueryChunk":
        """**完成信号**：宿主 `completed` 事件、远端 COMPLETED 状态正文、终态查询回落。

        它是普通内容块（事件名 `completed`），不是终态——完成仍由流正常结束表达
        （`CL-2d5412e99179`：COMPLETED 不在 `QueryChunk` 数据模型中）。对外：REST 流式不出帧
        （存量 `completed → return None`），阻塞式与 A2A 只把正文当最低优先级回落。
        """
        return cls(
            type=cls.TYPE_CHUNK,
            data={"event_type": cls.EVENT_COMPLETED, "content": content, "plugin": ""},
        )

    @classmethod
    def of_response_metadata(cls, metadata: Mapping[str, Any]) -> "QueryChunk":
        """响应元数据尾帧（Feat-Func-001b §2.3.1）：`type=chunk`，事件名 `response_metadata`。

        载荷为 `ResponseMetadataPayload`。

        **编排层拦截**：处理器在成功终态交出，编排层在处理器边界拦下，
        经 **A2A** 编排出口才对外可见（完成事件与任务快照的保留键）。**REST 出口不外带**：
        REST 响应面没有元数据字段，`adapters/inbound/rest/` 下无一处引用事件名
        `response_metadata`，注入非空元数据后 REST 最终响应仍为 `{"success":true,"answer":"…"}`。
        公开 `Handler.stream_query` 直接消费时尾帧在（不拦截）。空元数据不应成帧（调用方先判空），
        入参为空映射时抛 `ValueError`——成帧与否是调用方的判定，不是帧形态的默认值。
        沿革见台账 NAR-0668。
        """
        if not metadata:
            raise ValueError("空元数据不应成帧")
        return cls(
            type=cls.TYPE_CHUNK,
            data={
                "event_type": cls.EVENT_RESPONSE_METADATA,
                "content": "",
                "plugin": "",
                "response_metadata": ResponseMetadataPayload(dict(metadata)),
            },
        )

    @classmethod
    def of_interrupt(
        cls, *, content: str = "", interaction_id: str = "",
        delegation: Optional[RemoteDelegation] = None,
        pending_call: Optional[PendingToolCall] = None,
        interaction: Optional[dict[str, Any]] = None,
        public_interrupt: Optional[dict[str, Any]] = None,
    ) -> "QueryChunk":
        """交互式中断帧（→ Task INPUT_REQUIRED）；runtime 不解释业务语义（FEAT-008）。

        `interaction_id`：框架续跑锚点（agent-core `InteractionOutput.id`）——续接时作
        `ResumeInput.recovery_point_id` 交回；空=非 id 绑定（raw_inputs 路径）。

        `delegation`：远端委派载荷（FEAT-004 §4.2）。**仍是 interrupt 帧**——编排层据此
        把委派拦下自己处理，不投影给用户；纯用户交互中断此字段为空，照常上线。

        「委派不另立类型」只是局部约束，与 `remote_agent_output`（远端智能体执行中产出的
        业务输出）是两件事；类型集合以根设计 `L2-overview §2.1` 的登记为准。

        `pending_call`：本帧是**端侧工具调用的中断**时，那次调用的标识与工具名（FEAT-009）。
        入站层据它把同一轮的多个待决调用合成**一个**等待点、并把待决集合记进 Task——
        续接时靠这份集合逐个对号（权威 `FEAT-009` 能力表「runtime 恢复校验」要求的
        「提交结果与 pending 调用集合的对应关系」）。其他中断此字段为空，形态不变。

        `interaction`：本帧**不是**端侧工具中断时，框架适配件按上游交互项形态写好的那一项
        （`JiuwenCoreAgentHandler.toInterruptData`：`type`／`index`／`payload`，以及有才写的
        `message`／`context`／`toolCallId`／`toolName`）。一轮只有这一个中断时，入站层把它整份写进
        中断键、正文取其 `message`；同一轮有多个中断时，把各帧的交互项合成一个批量信封写进中断键。
        不认识框架交互载荷的产出方不填：只有它一个时中断键只写锚点，与其他中断同轮时入站层按提示文本
        与锚点补一个最小交互项。

        `public_interrupt`：编排层已按上游写好的**整份中断值**，入站层原样放进中断键、不再合成。
        目前只有远端批次有成员等输入时用（上游 `RemoteInvocationBatchMapper.publicInterrupt`：
        `{type, state, message, items: [{toolCallId, toolName?, message}]}`），一个批次只出这一帧。
        沿革见台账 NAR-0669。
        """
        # 值类型有多种（文本、委派载荷、待决调用），不标注时静态检查按首次赋值锁成字符串字典。
        data: dict[str, Any] = {"content": content, "interaction_id": interaction_id}
        if delegation is not None:
            data["delegation"] = delegation
        if pending_call is not None:
            data["pending_call"] = pending_call
        if interaction is not None:
            data["interaction"] = dict(interaction)
        if public_interrupt is not None:
            data["public_interrupt"] = dict(public_interrupt)
        return cls(type=cls.TYPE_INTERRUPT, data=data)

    @property
    def delegation(self) -> Optional[RemoteDelegation]:
        """远端委派载荷；非委派中断为 ``None``（编排层据此分流）。"""
        return cast("Optional[RemoteDelegation]", self._field("delegation"))

    @property
    def pending_call(self) -> Optional[PendingToolCall]:
        """端侧工具调用中断的待决调用；其他帧为 ``None``（入站层据此合成等待点）。"""
        value = self._field("pending_call") if self.type == self.TYPE_INTERRUPT else None
        return value if isinstance(value, PendingToolCall) else None

    @property
    def interaction(self) -> Optional[dict[str, Any]]:
        """一般中断帧上框架适配件写好的交互项；没有、或不是中断帧为 ``None``。"""
        value = self._field("interaction") if self.type == self.TYPE_INTERRUPT else None
        return dict(value) if isinstance(value, dict) else None

    @property
    def public_interrupt(self) -> Optional[dict[str, Any]]:
        """编排层写好的整份中断值（见 `of_interrupt`）；没有、或不是中断帧为 ``None``。"""
        value = self._field("public_interrupt") if self.type == self.TYPE_INTERRUPT else None
        return dict(value) if isinstance(value, dict) else None

    @classmethod
    def of_remote_agent_output(
        cls,
        content: object,
        *,
        batch_id: str = "",
        tool_call_id: str = "",
        target: str = "",
        source: dict[str, Any] | None = None,
        sub_task_path: tuple[str, ...] | list[str] = (),
        agent_event: dict[str, Any] | None = None,
        artifact_id: str = "",
    ) -> "QueryChunk":
        """远端智能体的业务输出帧（上游 `TYPE_REMOTE_AGENT_OUTPUT`）。

        参数 agent_event：FEAT-027 的生产者标签，记「这一帧由哪个下游产出、
            经了哪些跳」。成员帧上的标签由投射轨贴，编排层重建对外帧时
            不透传就在那一跳丢掉——对外表现是「帧到了，只是看不出是谁产的」。
        参数 artifact_id：投射轨改写过的产物标识，多跳链路上上游凭它把这一帧
            对回下游那次产出。

        **两者并在载荷顶层而非塞进 `source`**：`source` 是下游原始帧的完整副本，
        往里塞我方加的键会让「原始帧」这个语义失真。

        **用具名参数而非一个泛用的附加字典**：后者什么键都能塞，
        调用方拼错键名不会有任何东西报警。

        **载荷形态照上游产出点**（`openJiuwen/agent-runtime-java/service/agent-service-app/
        src/main/java/com/openjiuwen/service/app/orchestrator/RemoteInvocationBatchCoordinator.java` 的 `MemberEventObserver`
        的 `forwardRemoteOutput`）：`data` 两段——`content` 是业务输出正文，
        `projection` 是来源出处，含 `kind` / `batchId` / `toolCallId` / `target` 四键。

        **内部取值对齐上游、对外形态对齐存量，二者分开判定**（根设计
        `internal/develop/03-architecture/L2-Low-Level-Design/agent-runtime/L2-overview.md` 的 `§2.1` 的第 2 条附带约束）：上游把
        `projection` 挂进片段元数据（`ChunkMapper.java` 的 `ChunkMapper`），而存量对远端进度
        走它自己的归一事件体系（`applications/a2a_service/orchestrator/handlers/
        remote_agent_handler.py` 的 `sub_task` 事件）。**本工厂只定领域载荷，
        不定对外投射**——投射由各入站适配器按存量形态各自决定。

        **与「完成」区分**：成功由流正常结束表达，不存在「完成」类型的结果块
        （根设计同处第 3 条附带约束）。

        ## `source` 与 `sub_task_path`：领域层持完整语义，投射由适配层各自决定

        上游的产出点只放 `content` 与 `projection` 两段——**它的对外出口不需要更多**
        （`ChunkMapper.java` 的 `ChunkMapper` 只读这两键，把 `projection` 挂进片段元数据）。
        而存量对外的 `sub_task` 帧把**远端原始帧整个**作为内层载荷，带着事件名、
        其余键、插件位（`applications/a2a_service/orchestrator/handlers/
        remote_agent_handler.py` 的 `_run_one_sub_agent` 逐帧转发 `frame`；内层字段的读法见
        `.legacy-oracle/applications/a2a_service/channels/mobile_bank_channel.py` 的 `_extract_inner_meta`），
        路径则是「父路径 + 本跳标识」（`openJiuwen/agent-runtime/applications/a2a_service/orchestrator/handlers/remote_agent_handler.py` 的 `_emit_sub_task`）。

        两侧要的东西不同，而**领域层可以同时承载**——按根设计
        `internal/develop/03-architecture/L2-Low-Level-Design/agent-runtime/L2-overview.md` 的 `§1.1` 的冲突判定第 3 项，
        「领域层可持有完整语义、由适配层按出口分别投射」者不构成原则冲突。
        故此处收下这两项，A2A 出口照上游只投 `content` + `projection`，
        自定义 REST 出口照存量投完整内层。

        **它们不改上游那两键的形态**：上游消费方只读 `content` 与 `projection`，
        多出的键被忽略。丢掉它们才是有损——远端帧的事件名与其余载荷
        在 `adapters/outbound/remote/client.py` 已经解析出来，
        不带进来就只能在投射时落到兜底值。
        """
        projection = {
            "kind": cls.TYPE_REMOTE_AGENT_OUTPUT,
            "batchId": batch_id,
            "toolCallId": tool_call_id,
            "target": target,
        }
        payload: dict[str, Any] = {
            "content": content if content is not None else "",
            "projection": projection,
        }
        if source:
            payload["source"] = dict(source)
        if sub_task_path:
            payload["sub_task_path"] = [str(p) for p in sub_task_path]
        if agent_event:
            payload["agentEvent"] = agent_event
        if artifact_id:
            payload["artifactId"] = artifact_id
        return cls(type=cls.TYPE_REMOTE_AGENT_OUTPUT, data=payload)

    @classmethod
    def of_error(
        cls,
        message: str,
        *,
        code: str = "",
        kind: str = "",
        numeric_code: Optional[int] = None,
        retryable: Optional[bool] = None,
    ) -> "QueryChunk":
        """错误帧（→ Task FAILED）。`code` 保留框架/远端原生错误码（002 §2.1）。

        `numeric_code` 与 `retryable` 是框架异常自带的数字码与可重试位，对应上游
        `AgentFailureDescriptor` 的 `numericCode`／`isRetryable`（上游由
        `JiuwenCoreAgentHandler.structuredFailure` 从框架异常取出）。**只在给了值时写键**：
        其余错误帧的产出点没有这两项的来源，它们的载荷保持原样，读取侧据「缺键」
        判定没有数字码、不可重试，与上游「数字码为空不编码、可重试位缺省为假」同档。
        """
        payload: dict[str, Any] = {"message": message, "code": code}
        if kind:
            payload["kind"] = kind
        if numeric_code is not None:
            payload["numeric_code"] = numeric_code
        if retryable is not None:
            payload["retryable"] = retryable
        return cls(type=cls.TYPE_ERROR, data=payload)

    @classmethod
    def of_cancel(cls, reason: str = "") -> "QueryChunk":
        """取消帧（→ Task 取消终态）。`reason` 缺省为空串。

        原因只进日志：它不进审计记录、不上 wire、不截断（详设 §4.2.3），因此这里不做
        任何长度处理——截断是上 wire 侧的事，本帧不上 wire。
        """
        return cls(type=cls.TYPE_CANCEL, data={"reason": reason})

    # ── 只读投影（消费侧便利，不新增字段）──────────────────────────────
    def _field(self, key: str, default: object = None) -> object:
        """按键读载荷；载荷不是映射时一律取缺省值。

        帧的产出方不止本仓（宿主自写的处理器也产帧），上游契约允许取消帧载荷是裸字符串
        （`cancel_reason`）。各投影直接 `self.data.get` 时，这种帧一经编排层判「是不是尾帧」
        就抛 `AttributeError`，取消分支变成内部错误（DFX-003b T06）。
        """
        data = self.data
        return data.get(key, default) if isinstance(data, Mapping) else default

    @property
    def is_cancel(self) -> bool:
        """本帧是否为取消帧（DFX-003 §4.2.3）。"""
        return self.type == self.TYPE_CANCEL

    @property
    def cancel_reason(self) -> str:
        """取消帧携带的原因；非取消帧为空串（原因只进日志，不对外）。

        **提取规则照上游 `A2AAgentExecutor.cancelReason`**（详设 §4.2.3）：
        数据本身是字符串则取它；是映射且 `reason` 键的值不是空值（缺键或 `None` 都算空）
        则取其 `str()` 文本（空串原样）；其余一律空串。不截断。

        上游契约允许载荷是裸字符串，按映射取值会在那种帧上抛 `AttributeError`——取消分支抛异常，
        正是详设点名要避免的「不炸、不静默吞」的反面。沿革见台账 NAR-0670。
        """
        if self.type != self.TYPE_CANCEL:
            return ""
        data = self.data
        if isinstance(data, str):
            return data
        if isinstance(data, Mapping):
            value = data.get("reason", None)
            if value is None:
                return ""
            return str(value)
        return ""

    @property
    def is_final_answer(self) -> bool:
        """`is_answer` 的旧名，**同义**。

        完成信号**不**算终答：二者由事件名区分，不共用一个 `final` 标记——共用时投影层区分
        不开，只能一刀切吞掉。旧名保留只为不动 15 份冻结的差分判据，语义与 `is_answer`
        完全相同。沿革见台账 NAR-0671。
        """
        return self.is_answer

    @property
    def is_answer(self) -> bool:
        """终答块：有正文的最终回答，对外出帧（REST 流式走兜底、A2A 作带终态标记的 artifact）。"""
        return self.type == self.TYPE_CHUNK and self.event_type == self.EVENT_FINAL_ANSWER_CHUNK

    @property
    def is_completion(self) -> bool:
        """完成信号：宿主 `completed` 事件或远端 COMPLETED 状态正文。

        正文只作回落；**「对外不出帧」是 REST 展示规则，不是所有通道**——A2A 侧由
        `chunk_mapper` 按事件名投影（`test_resp_meta_a2a_export` 等锁住），REST 流式才跳过该帧
        （存量 `completed → return None`）。沿革见台账 NAR-0672。
        """
        return self.type == self.TYPE_CHUNK and self.event_type == self.EVENT_COMPLETED

    @property
    def response_metadata(self) -> Optional[dict[str, Any]]:
        """尾帧载荷的元数据（Feat-Func-001b §2.3.1）；非尾帧为 ``None``。

        **识别以载荷类型为准**：只在 `data["response_metadata"]` 是
        `ResponseMetadataPayload` 实例时返回映射。名为 `response_metadata` 的框架原生
        事件带的是别的载荷，不会被误认为尾帧。
        """
        payload = self._field("response_metadata")
        if not isinstance(payload, ResponseMetadataPayload):
            return None
        # **复制成普通容器**（镜像评审 3351d38e9 警告二 + 262e23ddb 较重项二）：只复制顶层时，
        # 嵌套容器与原帧共引用，拿到的那份改一笔就波及帧里留着的值；`copy.deepcopy` 遇只读
        # 映射（如 MappingProxyType）又会抛 `TypeError`，把成功执行转成失败。改用递归复制。
        return cast("dict[str, Any]", response_metadata_plain_copy(payload.metadata))

    @property
    def is_response_metadata(self) -> bool:
        """是否响应元数据尾帧（与 `response_metadata` 同一判据）。"""
        return isinstance(self._field("response_metadata"), ResponseMetadataPayload)

    @property
    def event_type(self) -> str:
        return str(self._field("event_type", "")) if self.type == self.TYPE_CHUNK else ""

    @property
    def content(self) -> str:
        return str(self._field("content", ""))

    @property
    def plugin(self) -> str:
        return str(self._field("plugin", ""))

    @property
    def message(self) -> str:
        """错误帧诊断消息（type=error 时有效）。"""
        return str(self._field("message", "")) if self.type == self.TYPE_ERROR else ""

    @property
    def code(self) -> str:
        """错误帧原生错误码（type=error 时有效）。"""
        return str(self._field("code", "")) if self.type == self.TYPE_ERROR else ""

    @property
    def numeric_code(self) -> Optional[int]:
        """错误帧的框架数字码（type=error 时有效）；没有时为 None。

        **布尔不算数字**：Python 的布尔是整数的子类，不排除就会把一个误写的
        真假值当成数字码 1／0 编上线。
        """
        if self.type != self.TYPE_ERROR:
            return None
        value = self._field("numeric_code")
        if isinstance(value, bool) or not isinstance(value, int):
            return None
        return value

    @property
    def retryable(self) -> bool:
        """错误帧的可重试位（type=error 时有效）；缺键或非布尔真值一律为假。

        只认布尔真值，照上游解码 `retryable instanceof Boolean && value`：
        字符串 `"true"` 之类不算可重试。
        """
        return self.type == self.TYPE_ERROR and self._field("retryable") is True

    @property
    def interaction_id(self) -> str:
        """中断帧续跑锚点（type=interrupt 时有效）。"""
        return str(self._field("interaction_id", "")) if self.type == self.TYPE_INTERRUPT else ""


#: 线上安全校验的嵌套深度上限（Feat-Func-001b §2.3.1）：映射与列表的层数，
#: 保留键的值本身算第 1 层。取值即真实 A2A 边界（`create_a2a_app`）的承载上限：
#: 32 层 SendMessage 与 GetTask 可往返，33 层在 protobuf 解码处失败
#: （`Exceeded upb_DecodeOptions_MaxDepth`）。带环映射由本闸挡下，抛 `ValueError`
#: 而不是 `RecursionError`。沿革见台账 NAR-0673。
_RESPONSE_METADATA_MAX_DEPTH = 32


def response_metadata_plain_copy(
    value: object, *, _memo: "dict[int, tuple[object, object, bool]] | None" = None
) -> object:
    """把响应元数据尾帧的载荷复制成**普通容器**，不靠 pickle。

    映射（含只读 `Mapping`）→ 新 `dict`、列表 → 新 `list`、元组 → 新 `tuple`、标量原样。
    `copy.deepcopy` 遇只读映射会抛 `TypeError`——把一次成功执行转成失败，所以自己复制。

    **递归遍历，与上游同形**（DP-5：`ResponseMetadataAccessor.copyMap`／`copyValue` 互相递归，
    深度受线程栈限制）。不带任何人为层数上限（#4 的成因是早期那道上限会静默丢层）；
    超出解释器承载时在入口转成 `ResponseMetadataCyclicError`，与带环同路显式失败，不静默丢弃。

    环检测：memo 值含源引用（防 id 回收复用）和进行中标志。命中「进行中」即环，抛
    `ResponseMetadataCyclicError`。命中「完成」返回同一副本（别名共享保留）。
    """
    try:
        return _plain_copy_recursive(value, _memo=_memo)
    except RecursionError as _too_deep:
        raise ResponseMetadataCyclicError(
            "响应元数据超出可遍历深度：plain-copy 无法复制"
        ) from _too_deep


def _plain_copy_recursive(
    value: object, *, _memo: "dict[int, tuple[object, object, bool]] | None" = None
) -> object:
    """把响应元数据尾帧的载荷复制成**普通容器**，不靠 pickle。

    映射（含只读 `Mapping`）→ 新 `dict`、列表 → 新 `list`、元组 → 新 `tuple`、标量原样。
    `copy.deepcopy` 遇到只读映射会抛 `TypeError`——把一次成功执行转成失败，所以改用递归复制。

    环检测：memo 值含源引用（防 id 回收复用）和进行中标志。
    命中「进行中」即环，抛 `ResponseMetadataCyclicError`（带环的对象在 JSON 里不合法，
    显式失败优于静默丢弃）。命中「完成」返回同一副本（别名共享保留）。不设深度上限。
    沿革见台账 NAR-0674。
    """
    if _memo is None:
        _memo = {}
    if isinstance(value, Mapping):
        _vid = id(value)
        if _vid in _memo:
            if _memo[_vid][2]:
                raise ResponseMetadataCyclicError(
                    "响应元数据存在循环引用：plain-copy 无法复制"
                )
            return _memo[_vid][1]
        _nmap: dict = {}
        _memo[_vid] = (value, _nmap, True)
        for _key, _child in value.items():
            _nmap[_key] = response_metadata_plain_copy(_child, _memo=_memo)
        _memo[_vid] = (value, _nmap, False)
        return _nmap
    if isinstance(value, list):
        _vid = id(value)
        if _vid in _memo:
            if _memo[_vid][2]:
                raise ResponseMetadataCyclicError(
                    "响应元数据存在循环引用：plain-copy 无法复制"
                )
            return _memo[_vid][1]
        _nlist: list = []
        _memo[_vid] = (value, _nlist, True)
        for _item in value:
            _nlist.append(response_metadata_plain_copy(_item, _memo=_memo))
        _memo[_vid] = (value, _nlist, False)
        return _nlist
    if isinstance(value, tuple):
        _vid = id(value)
        if _vid in _memo:
            if _memo[_vid][2]:
                raise ResponseMetadataCyclicError(
                    "响应元数据存在循环引用：plain-copy 无法复制"
                )
            return _memo[_vid][1]
        _ntup: list = []
        _memo[_vid] = (value, _ntup, True)
        for _item in value:
            _ntup.append(response_metadata_plain_copy(_item, _memo=_memo))
        _nres = tuple(_ntup)
        _memo[_vid] = (value, _nres, False)
        return _nres
    return value


def validate_response_metadata(value: object) -> dict[str, Any]:
    """通用合法性校验：所有入口（A2A、REST、REST SSE、普通 query）都查。

    规则（Feat-Func-001b §2.3.1）：

    - 入参必须是映射；所有层级的键必须是可编码为 UTF-8 的字符串；
    - 叶子值只许 `None`、`bool`、`int`、有限的 `float`、可编码为 UTF-8 的 `str`；
    - 容器只许映射、列表、元组（元组归一为列表）；
    - 带环的映射拒绝（遍历用 id memo 检测）；超出递归承载显式失败（不静默丢弃）。

    返回深拷贝的普通字典；违反时抛 `ValueError`。
    A2A 承载限制（整数无损转双精度、嵌套 ≤ 32 层）由 `check_a2a_capacity` 单独查，
    只在 A2A 导出时调（DP-5：Java 在 REST/query 路径上不做这两项限制）。
    """
    if not isinstance(value, Mapping):
        raise ResponseMetadataRuleViolation(f"响应元数据必须是映射，实得 {type(value).__name__}")
    # 顶层节点经校验必为映射，逐层展开后仍是普通 dict（`_validate_response_metadata_node`
    # 的 Mapping 分支），故此处可安全收窄为 `dict[str, Any]`。
    try:
        return cast("dict[str, Any]", _validate_response_metadata_node(value, (), 1))
    except RecursionError as _too_deep:
        # 递归承载上限不是规则违规（那是 A2A 承载闸的事），但也不能作为 `RecursionError`
        # 逸出成内部错误：按提供者缺陷通路显式失败。
        raise ResponseMetadataRuleViolation(
            "响应元数据超出可处理深度：无法校验"
        ) from _too_deep


class ResponseMetadataRuleViolation(ValueError):
    """我方校验规则判出的响应元数据违规（消息带违反位置、不含元数据的值）。

    **为什么要单独一个类型**：校验要遍历映射，遍历会对宿主自己的
    `items()`／`__getitem__` 取值，宿主可能在那里抛 `ValueError`（原文常含内部地址、凭据）。
    两类异常若都按 `ValueError` 处理，宿主原文就会随失败状态消息外发给远端客户端。
    调用方据此分开走：规则违规保留违反位置；遍历期间宿主自己抛错只用固定文案，原文进服务端日志。
    沿革见台账 NAR-0675。
    """


class ResponseMetadataCyclicError(ValueError):
    """`response_metadata_plain_copy` 判出的循环引用（消息固定，不含元数据的值）。

    **为什么要单独一个类型**（lead-0394）：复制失败有两种来源——进程内构造的带环对象
    （JSON 里不合法，须显式失败），与宿主映射自己的 `items()`／`keys()` 抛 `ValueError`
    （宿主缺陷，字面无法区分）。按异常文字分流太脆，改一句措辞就让带环静默变成功。
    故 plain-copy 的五处带环 raise 一律抛本类；调用方只捕本类走「显式失败」，
    其余 `ValueError` 走「元数据按空、正文保留」。
    """


def _validate_response_metadata_node(node: object, path: tuple[object, ...], depth: int) -> object:
    """通用合法性：展开一个节点；形态非法或带环时抛 `ValueError`。

    递归遍历（辅助函数 + memo），带环用 id memo 检测（源引用防 id 回收复用）；
    超出解释器承载时由入口转成显式失败。
    不查深度、不查整数无损——那是 A2A 承载限制（`check_a2a_capacity`）。
    """
    # memo: id → (源引用, 副本, 进行中?)
    # 进行中=True 表示正在遍历该节点（环）；False 表示已完成（别名共享）
    _memo: dict[int, tuple[object, object, bool]] = {}

    def _traverse_one(n: object, p: tuple[object, ...]) -> object:
        if isinstance(n, Mapping):
            _cid = id(n)
            if _cid in _memo:
                if _memo[_cid][2]:
                    raise ResponseMetadataRuleViolation(
                        f"响应元数据存在循环引用：位置 {_response_metadata_path_text(p)}"
                    )
                return _memo[_cid][1]
            _new_map: dict[str, Any] = {}
            _memo[_cid] = (n, _new_map, True)
            items = list(n.items())  # 宿主遍历异常原样传播（handler 据此走"取值异常"路径）
            for key, _child in items:
                if not isinstance(key, str) or not _utf8_encodable(key):
                    raise ResponseMetadataRuleViolation(
                        "响应元数据的键必须是可编码为 UTF-8 的字符串：位置 "
                        f"{_response_metadata_path_text(p + (key,))}"
                    )
            for key, child in items:
                _new_map[key] = _traverse_one(child, p + (key,))
            _memo[_cid] = (n, _new_map, False)
            return _new_map
        if isinstance(n, (list, tuple)):
            _cid = id(n)
            if _cid in _memo:
                if _memo[_cid][2]:
                    raise ResponseMetadataRuleViolation(
                        f"响应元数据存在循环引用：位置 {_response_metadata_path_text(p)}"
                    )
                return _memo[_cid][1]
            _new_list: list = []
            _memo[_cid] = (n, _new_list, True)
            for i, child in enumerate(n):
                _new_list.append(_traverse_one(child, p + (i,)))
            _memo[_cid] = (n, _new_list, False)
            return _new_list
        return _validate_response_metadata_leaf(n, p)

    return _traverse_one(node, path)



def check_a2a_capacity(value: object) -> None:
    """A2A 承载限制：整数无损转双精度 + 嵌套 ≤ 32 层。

    只在 A2A 执行器发完成事件之前查（`adapters/inbound/a2a/executor.py` 的调用处），违反即任务失败；
    `chunk_mapper.completed_status_event` 本身不查。
    违反时抛 `ResponseMetadataRuleViolation`，文案与通用校验一致。
    """
    if not isinstance(value, Mapping):
        return  # 通用校验已保证是映射
    # 迭代查深度 + 整数
    _stack: list[tuple[object, tuple[object, ...], int]] = [(value, (), 1)]
    while _stack:
        cur, cur_path, cur_depth = _stack.pop()
        if isinstance(cur, Mapping):
            if cur_depth > _RESPONSE_METADATA_MAX_DEPTH:
                raise ResponseMetadataRuleViolation(
                    f"响应元数据嵌套过深：位置 {_response_metadata_path_text(cur_path)}"
                )
            for key, child in cur.items():
                _stack.append((child, cur_path + (key,), cur_depth + 1))
        elif isinstance(cur, (list, tuple)):
            if cur_depth > _RESPONSE_METADATA_MAX_DEPTH:
                raise ResponseMetadataRuleViolation(
                    f"响应元数据嵌套过深：位置 {_response_metadata_path_text(cur_path)}"
                )
            for i, child in enumerate(cur):
                _stack.append((child, cur_path + (i,), cur_depth + 1))
        elif isinstance(cur, int) and not isinstance(cur, bool):
            try:
                if int(float(cur)) != cur:
                    raise ResponseMetadataRuleViolation(
                        f"响应元数据的整数无法无损转为双精度：位置 {_response_metadata_path_text(cur_path)}"
                    ) from None
            except OverflowError:
                raise ResponseMetadataRuleViolation(
                    f"响应元数据的整数溢出双精度：位置 {_response_metadata_path_text(cur_path)}"
                ) from None


def _validate_response_metadata_leaf(value: object, path: tuple[object, ...]) -> str | int | float | bool | None:
    """叶子值校验；违反抛 `ResponseMetadataRuleViolation`（消息给键路径、不含值）。

    参数 value：待校验的叶子值（str/int/float/bool/None 之外的类型视为违反）。
    参数 path：键路径（用于错误消息定位，如 ("a", 0, "b")）。
    """
    where = _response_metadata_path_text(path)
    if value is None or isinstance(value, bool):
        return value
    if isinstance(value, int):
        return value
    if isinstance(value, float):
        if not _is_finite(value):
            raise ResponseMetadataRuleViolation(f"响应元数据的数值必须有限：位置 {where}")
        return value
    if isinstance(value, str):
        if not _utf8_encodable(value):
            raise ResponseMetadataRuleViolation(f"响应元数据的字符串不可编码为 UTF-8：位置 {where}")
        return value
    raise ResponseMetadataRuleViolation(f"响应元数据的叶子值类型不受支持：位置 {where}")


def _response_metadata_path_text(path: tuple[object, ...]) -> str:
    """键路径的展示形态；根路径显示 `<根>`。

    每步经 json.dumps(ensure_ascii=True) 转义，孤立代理等不可编码字符
    变成 \\ud800 形态，确保错误消息自身始终可编码为 UTF-8。
    """
    if not path:
        return "<根>"
    return "/".join(json.dumps(str(step), ensure_ascii=True) for step in path)


def _utf8_encodable(text: str) -> bool:
    """字符串可否编码为 UTF-8（孤立代理字符抛 `UnicodeEncodeError`，判为假）。"""
    try:
        text.encode("utf-8")
    except UnicodeEncodeError:
        return False
    return True


def _is_finite(number: float) -> bool:
    import math  # noqa: PLC0415  模块级导入不得加在 `QueryResponse.result` 之上（arch 基线按行号记该字段）

    return math.isfinite(number)
