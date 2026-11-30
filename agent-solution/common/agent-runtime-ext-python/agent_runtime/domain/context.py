# coding: utf-8

"""框架无关执行输入 ServeRequest（洋葱最内层）。

A2A / HTTP 等协议对象不得穿透至此——inbound adapter 负责去协议化后构造本对象
（L2-overview §2.1 / §3.3 依赖方向）。

权威 7 字段（对齐 version-scope `CL-8da90dd80935`/60 + java `spec/dto/ServeRequest`）：
    conversation_id（兼任 session key）· tenant_id · user_id · space_id
    · messages · stream · metadata

`task` / `agent` / `state_key` / `memory_scope` 属「执行状态作用域」簇，当前**不承载**
（`CL-8da90dd80935`「由后续特性补齐」；本版决定：整簇一起补，不单加半成品字段）。
框架会话标识当前直接用 `conversation_id`（`CL-07ad0ea879f7`；跨租户碰撞的已知缺陷见
Feat-Func-002b §4.3 缺陷登记，正确修法=独立 stateKey 派生，上游未立项）。
"""

from __future__ import annotations

from dataclasses import dataclass, field
from typing import Any, Mapping, Optional, Sequence

from agent_runtime.domain.message_part import NON_TEXT_KINDS, MessagePart

#: 调用方首跳 URL 查询串在 `metadata` 里的键。
#:
#: **两端共用一个常量**：入站写、南向出站读。各写各的字面量时，改一处就断一条链路，
#: 而两边各自看都正常——本仓已因「传 A 落 B」这类不对称踩过。
CALLER_PARAMS_KEY = "caller_params"


@dataclass(frozen=True)
class ServeRequest:
    """一次 Agent 调用的框架中立输入（协议中立执行请求）。

    每请求独立、不共享可变状态（L2-overview §9.2 横切并发不变量）。
    """

    conversation_id: str = ""
    tenant_id: str = ""
    user_id: str = ""
    space_id: str = ""
    messages: list[dict[str, Any]] = field(default_factory=list)
    #: 直接构造缺省为真，同上游 DTO `ServeRequest` 的字段缺省；工厂 `of_text`／`of_parts` 缺省为假，
    #: 同上游 `A2AProtocolAdapter.toServeRequest` 的 `setStream(false)`（流式路径由调用方显式传真）。
    #: 它决定执行失败时对外文案按流式还是非流式判（待修清单 N127）。
    stream: bool = True
    metadata: dict[str, Any] = field(default_factory=dict)
    #: 远端成功响应的元数据（Feat-Func-001b §2.3.2）：键 = `toolCallId`，值 = 该调用的元数据映射。
    #: **内部字段**：不接收外部入参（外部请求体里的同名键不得写入它），只在 `for_resume` 的
    #: 同名参数传入时填充；不进 `metadata`、`_resume` 载荷、请求快照、日志表示，
    #: 故在 `repr` 与相等性比较中隐藏。构造期深拷贝（与 `messages`／`metadata` 同一道防线）。
    remote_response_metadata: dict[str, Any] = field(
        default_factory=dict, repr=False, compare=False
    )

    def __post_init__(self) -> None:
        """构造期把两个可变容器**换成本对象自己的副本**。

        `frozen=True` 只挡给字段重新赋值，不挡容器内改，也挡不住构造方继续改它传进来的
        列表或字典（`ServeRequest(messages=lst)` 之后 `lst.append(...)`）。本类与根设计 §9.2
        的横切并发不变量要求「每请求独立、**不共享可变状态**」，故在构造期切断共享。

        不换成不可变容器：那会改变对外的类型契约（消费方与既有判据都按 `list` / `dict` 写），
        而当前没有消费方就地改这两个容器；要改类型契约时再一并深冻。沿革见台账 NAR-0640。
        """
        object.__setattr__(self, "messages", list(self.messages))
        object.__setattr__(self, "metadata", dict(self.metadata))
        # 深拷贝（与上面两层浅拷贝不同）：值是两层及以上的嵌套映射，
        # 构造方若还握着自己的内层字典，浅拷贝拦不住他们就地改掉请求里的内容。
        object.__setattr__(
            self, "remote_response_metadata", _deep_copy_mapping(self.remote_response_metadata)
        )

    # ── 派生便利（不新增字段，只读投影）────────────────────────────────
    def _last_message_with_content(self) -> Optional[dict[str, Any]]:
        """本轮主消息的选择器，语义逐步照上游 `ServeRequest.lastMessageWithContent()`。

        **三步，顺序不可换**：

        1. 倒序找 `role` 非空、等于 `user`（忽略大小写）且 `content` 非 `None` 的第一条
        2. 找不到才回退——**只看最后一条**，且仅当它的 `content` 非 `None`
        3. 再不成返回 `None`

        ## 每一步都决定取值

        - **不看 `role`**：messages 带对话历史且最后一条是 assistant 时，取到智能体自己
          上一轮的回复；
        - 判 `if content` 而不是 `content is not None`：最后一条 user 消息内容为空串时
          会继续往前找，而上游取它；
        - 回退时倒序找**第一条有内容的**而不是**只看最后一条**：无任何 user 消息且末条
          无内容时会往前捞。

        第一处后果最重：`adapters/outbound/agentcore/handler.py` 用本方法的返回值组装喂给
        框架的 `query`——取错即把智能体自己上一轮的回复当成用户本轮输入送回框架。
        另有三处把它用作续接的 `user_supplement`（两条 REST 路径与 A2A 执行器）。

        **本方法是两个公开投影的唯一选择器**，与上游同构——上游的
        `lastUserQuery()` 与 `lastUserMessageMetadata()` 同样都走它。
        两个投影各自倒序扫描、判据还不同时（一个找有内容的、一个找带映射 metadata 的），
        **同一次调用里正文与元数据可能来自两条不同的消息**。沿革见台账 NAR-0641。
        """
        for message in reversed(self.messages):
            if not isinstance(message, dict):
                continue
            role = message.get("role")
            content = message.get("content")
            if role is not None and str(role).lower() == "user" and content is not None:
                return message
        if self.messages:
            last = self.messages[-1]
            if isinstance(last, dict) and last.get("content") is not None:
                return last
        return None

    def last_user_query(self) -> str:
        """当前主输入文本（对齐 java `lastUserQuery()`）。

        adapter 以此取「本轮用户输入」，避免各处自行解析 messages。
        选择规则见 `_last_message_with_content`。
        """
        message = self._last_message_with_content()
        return "" if message is None else str(message.get("content"))

    def last_user_message_metadata(self) -> dict[str, Any]:
        """`last_user_query()` 选中的**那一条**消息的 metadata（对齐 java
        `lastUserMessageMetadata()`）。

        **返回防御性副本、且只保留字符串键**——与上游同（其实现构造新的
        `LinkedHashMap` 并过滤非 String 键）。返回原字典的引用会让调用方
        改一下就污染了请求对象，而本类是冻结数据类，不可变是它的承诺。
        """
        message = self._last_message_with_content()
        if message is None:
            return {}
        raw = message.get("metadata")
        if not isinstance(raw, dict):
            return {}
        return {key: value for key, value in raw.items() if isinstance(key, str)}

    def last_user_parts(self) -> list[MessagePart]:
        """`last_user_query()` 选中的**那一条**消息携带的完整 Part 集合（FEAT-036 R-RT-2）。

        走同一个 `_last_message_with_content()` 选择器，保证正文、元数据与 Part 出自同一条消息。
        **返回防御性副本**（与 `last_user_message_metadata()` 同）：本类是冻结数据类，返回原列表
        的引用会让调用方一次 `append` 就污染请求对象；元素是不可变值对象，不必深拷贝。

        没有携带 Part 的消息（纯文本调用即是）返回空列表。**空列表不等于「没有输入」**
        ——纯文本调用的内容在 `last_user_query()` 里，见 `of_parts` 的说明。沿革见台账 NAR-0642。
        """
        message = self._last_message_with_content()
        if message is None:
            return []
        raw = message.get(self.MESSAGE_PARTS_KEY)
        if not isinstance(raw, (list, tuple)):
            return []
        return [part for part in raw if isinstance(part, MessagePart)]

    # ── 便利构造（inbound adapter 去协议化用）──────────────────────────
    #: 任务标识在 `metadata` 中的键。协议侧已有该标识，去协议化时以**关联事实**的形态
    #: 透传（与 `agent` 同构），不作为「状态作用域」簇的 `task` 字段提前落地——
    #: 那一簇要整簇补齐、不单加半成品字段（FEAT-002 §2 能力表）。
    TASK_ID_META_KEY = "task_id"
    #: 层级路径在 `metadata` 中的键。**其长度即本节点的当前调用深度**
    #: （Feat-Func-004b §6.3.1.1）——深度不是运行时自己维护的计数器，
    #: 而是每一跳从入站报文的会话上下文读出来的。
    SUB_TASK_PATH_META_KEY = "sub_task_path"
    #: 入站原始请求体在 `metadata` 中的键。存量把它原样交给宿主 Agent
    #: （`context["body"]`），宿主 Agent 按自己的字段约定从中取业务载荷；本版同样以
    #: 关联事实的形态透传（FEAT-002 §2「metadata 透传 Map」），领域层不解释其内容。
    REQUEST_BODY_META_KEY = "request_body"

    #: 完整 Part 集合在**单条消息**里的键（FEAT-036 R-RT-2）。
    #:
    #: **不是 `metadata` 的键，也不是 `ServeRequest` 的第 8 个字段**。三条理由：
    #:
    #: 1. Part 是**每条消息**的事实，不是每次请求的事实——多轮 `messages` 里每条消息
    #:    各有各的 Part，放请求级字段表达不了。
    #: 2. `messages` 的元素类型本就是 `dict[str, Any]`，加键不改字段契约、不改类型契约；
    #:    而权威 7 字段受 `CL-8da90dd80935` 约束，「状态作用域」簇要整簇一起补、
    #:    不单加半成品字段，本文件开头已定此纪律。
    #: 3. 与上游 draft 详设的落点 `ServeRequest.messages[].parts` 同构（生态融入）。
    MESSAGE_PARTS_KEY = "parts"

    # ── 续接投影（续接不新增 SPI 方法，走 stream_query）────────────
    RESUME_META_KEY = "_resume"
    #: 定向续轮输入在 `metadata` 中的键：委托关联键 → 该成员这一轮的输入文本。
    #:
    #: 与上游 `runtime.remoteToolInputs` 同义（上游 `A2AProtocolAdapter` 的 `trustedMetadata` 写、
    #: `RemoteInvocationBatchCoordinator` 的 `targetedInputs` 读）：**只由入站适配层从本轮消息的
    #: 文本片段解析出来写入**，客户端在 metadata 里带同名键一律剔除（上游 L2 `Feat-Func-019` §6.3
    #: 第 4 条：外部同名字段不可信且不得生效）。键名取本仓 metadata 键的下划线惯例。
    REMOTE_TOOL_INPUTS_META_KEY = "remote_tool_inputs"
    #: 客户端按调用标识**定向**交回的端侧工具结果在 `metadata` 中的键（FEAT-009）。
    #:
    #: 与上游核心实现同名（`A2AProtocolAdapter` 的 `REMOTE_TOOL_INPUTS`）：入站层从消息片段的
    #: 定向键归组得出，**客户端在自己的元数据里带同名键一律不采信**——与 `_resume` 一样
    #: 属控制键，由入站层剔除后按片段重建。与上一个键取自同一批片段、归组规则相同：本键只在
    #: 原 Task 上有端侧工具待决调用时由入站执行器读取，上一个键只供远端委派批次的定向续轮读取。
    TARGETED_RESULTS_META_KEY = "runtime.remoteToolInputs"

    def with_task_id(self, task_id: str) -> "ServeRequest":
        """派生一份带任务标识的请求。标识为空时返回本对象，不做无谓的复制。

        ## 为什么是派生而不是就地写

        本类 `frozen=True`，且「每请求独立、不共享可变状态」是横切并发不变量
        （L2-overview §9.2）。就地改 `metadata` 会让同一个字典被两条执行流看见。

        ## 谁用它

        入站适配层在**本轮 Task 落定之后**调用：自定义 REST 入口的 Task 由会话绑定件
        在 `begin_turn` 里建立或复用，而执行上下文在那之前就构造好了。协议入口那一侧
        不需要它——`protocol_adapter` 在去协议化时标识就已在手
        （`adapters/inbound/a2a/protocol_adapter.py` 的 `to_execution_context`）。

        没有它时，这条入口的 `task_id` 恒空，远端委派的
        `agentEvent.source.taskId`（权威 `CL-e49b448ba3bb`）无从取值，
        整条投射轨在私有出口上一路建不出来。
        """
        if not task_id:
            return self
        meta = dict(self.metadata)
        meta[self.TASK_ID_META_KEY] = task_id
        return ServeRequest(
            conversation_id=self.conversation_id,
            tenant_id=self.tenant_id,
            user_id=self.user_id,
            space_id=self.space_id,
            messages=self.messages,
            stream=self.stream,
            metadata=meta,
            # 保留远端元数据（Feat-Func-001b §4.5.1）：派生不改它，构造期深拷贝已切断共享。
            remote_response_metadata=self.remote_response_metadata,
        )

    def with_permission_pending(self, pending: dict) -> "ServeRequest":
        """派生一份带上待决权限确认清单的请求（Feat-DFX-003b §4.6.4/T87）。

        入站层在 `begin_turn` **之前**从存储的 Task 读出清单，再交给编排层做来路校验的
        第三条（确认指向的调用须属于待决清单）。清单是服务端事实，客户端带来的同名键
        一律不采信——入站层从存储重建，不经客户端片段。

        空清单返回本对象：没有可受理的确认，带一个空映射与不带的语义相同。
        """
        if not pending:
            return self
        meta = dict(self.metadata)
        block = dict(meta.get(self.RESUME_META_KEY) or {})
        block["permission_pending"] = dict(pending)
        meta[self.RESUME_META_KEY] = block
        return ServeRequest(
            conversation_id=self.conversation_id,
            tenant_id=self.tenant_id,
            user_id=self.user_id,
            space_id=self.space_id,
            messages=self.messages,
            stream=self.stream,
            metadata=meta,
        )

    def for_resume(
        self,
        *,
        user_supplement: str = "",
        recovery_point_id: str = "",
        keyed_results: dict | None = None,
        parts: Sequence[MessagePart] = (),
        pending_calls: dict | None = None,
        permission_pending: dict | None = None,
        confirmations: dict | None = None,
        remote_response_metadata: Optional[Mapping[str, Mapping[str, Any]]] = None,
    ) -> "ServeRequest":
        """派生**续接请求**：把续接输入投影进 metadata，重走 `stream_query`。

        复用 `ServeRequest`、不新增 `AgentHandler.resume` SPI（上位规格 FEAT-008 §6
        明禁在该特性名义下新增或修改 SPI）。批量回灌形态对齐上游
        `A2AEnabledServeOrchestrator.buildBatchResumeRequest`。
        adapter 在 `stream_query` 内识别本标记，译为框架原生续接输入
        （agent-core `InteractiveInput`：有 recovery_point_id 走 user_inputs[id]，
        否则 raw_inputs）。

        `parts`（FEAT-036 R-RT-1）：三个投影共用的选择器选的是最后一条有内容的用户消息，即本方法
        追加的那一条，所以续接轮的 Part 必须随它走，否则业务侧取不到。规则与 `of_parts` 同源：

        - **带非文本 Part、或本轮请求自己就把文本片段当内容带着时才写 `parts` 键**：A2A 纯文本
          续接追加的仍是两键消息（FEAT-036 纯文本兼容）；自定义 REST 入口只带文本表单字段的
          续接轮，文本片段随追加的消息走（FEAT-036 R-RT-4）。
        - **只带文件、没有补充文本的续接也要追加消息**，`content` 写空串：跳过即丢 Part，
          写 `None` 会被选择器整条跳过。沿革见台账 NAR-0643。
        """
        meta = dict(self.metadata)
        if keyed_results:
            # **回灌续接不再携带定向输入**：定向输入已被远端续轮消费，回灌那一轮是续本地智能体，
            # 带着它下去，下游读到的是一份已经用过的输入（上游 `A2AEnabledServeOrchestrator` 的
            # `buildBatchResumeRequest` 同处 `metadata.remove("runtime.remoteToolInputs")`）。
            meta.pop(self.REMOTE_TOOL_INPUTS_META_KEY, None)
        meta[self.RESUME_META_KEY] = {
            "user_supplement": user_supplement,
            "recovery_point_id": recovery_point_id,
            # 多键回灌（FEAT-004 §4.3 单次批量回灌）：全批一个映射，一次恢复
            "keyed_results": dict(keyed_results or {}),
            # 本等待点上待决的端侧工具调用（FEAT-009）：非空时 keyed_results 是客户端
            # 按调用标识定向交回的结果，出站适配件据此校验并逐个对号；编排层也据此不去查
            # 远端委派批次
            "pending_calls": dict(pending_calls or {}),
        }
        # **只在非空时写**：空值写成空映射会让派生前后的 metadata 形状变一分，
        # 而既有判据与对外字节按「没有这两项」写的。
        if permission_pending:
            meta[self.RESUME_META_KEY]["permission_pending"] = dict(permission_pending)
        if confirmations:
            meta[self.RESUME_META_KEY]["confirmations"] = {
                str(key): dict(value) for key, value in confirmations.items()
            }
        # 无补充文本时此处写作 `messages = self.messages`，传出去的是同一个列表对象——
        # **但派生出的请求不会与本请求共享它**：`__post_init__` 在构造期复制两个可变容器，
        # 那是本类「不共享可变状态」的**唯一一道防线**。
        #
        # 此处曾加过一次 `list(...)` 作第二道。变异验证读出它是冗余的——把它删掉时
        # 判据一条不红，因为构造期那道已经兜住。**冗余的防线比没有防线更坏**：
        # 它让读代码的人以为这里承重，于是构造期那道被改掉时没人觉得有风险。
        messages = self.messages
        part_list = list(parts or ())
        #: **本轮请求自己就把文本片段当内容带着时，文本片段也随追加的消息走**：自定义 REST
        #: 入口的表单字段在构造期即以片段保留（`of_parts` 的 `text_parts_are_content`），
        #: 只带文本字段的续接轮也不能在这里丢掉它们，与首轮同一要求。A2A 纯文本消息在构造期
        #: 已退化、本轮请求不带片段，续接追加的消息形状照旧只有角色与内容两项。
        #: 沿革见台账 NAR-0644。
        carries_parts = any(part.kind in NON_TEXT_KINDS for part in part_list) or (
            bool(part_list) and bool(self.last_user_parts())
        )
        if user_supplement or carries_parts:
            appended: dict[str, Any] = {"role": "user", "content": user_supplement or ""}
            if carries_parts:
                appended[self.MESSAGE_PARTS_KEY] = part_list
            messages = [*self.messages, appended]
        return ServeRequest(
            conversation_id=self.conversation_id,
            tenant_id=self.tenant_id,
            user_id=self.user_id,
            space_id=self.space_id,
            messages=messages,
            stream=self.stream,
            metadata=meta,
            # **不继承被续接请求上的值，只取显式传入的映射**（Feat-Func-001b §2.3.3）：
            # 上一轮的远端元数据不自动跟到这一轮；批次回灌时由编排层显式传入本轮落定的那份。
            # 缺省 `None` 归一为空映射（构造期深拷贝已切断共享）。
            remote_response_metadata=dict(remote_response_metadata or {}),
        )

    def with_last_message_content(
        self, *, content: str, parts: Sequence[MessagePart] = ()
    ) -> "ServeRequest":
        """派生一份「最后一条主消息的正文与片段已替换」的请求（确认载荷剥除后写回）。

        **替换的正是 `last_user_query()` / `last_user_parts()` 选中的那一条**——
        另选一条就会让正文与片段来自两条不同的消息，那是本类文档记过的事故。

        没有主消息时原样返回（无载荷可剥的请求不该因这一层改变形状）。
        """
        target = self._last_message_with_content()
        if target is None:
            return self
        messages: list[dict[str, Any]] = []
        replaced = False
        for message in self.messages:
            if message is target and not replaced:
                replaced = True
                new_message = dict(message)
                new_message["content"] = content
                if parts:
                    new_message[self.MESSAGE_PARTS_KEY] = list(parts)
                else:
                    # 片段被全部剥掉时不留下空列表——没有片段的纯文本消息本来就是
                    # 两键形状，留一个空键会改变对外可观察的报文形态。
                    new_message.pop(self.MESSAGE_PARTS_KEY, None)
                messages.append(new_message)
            else:
                messages.append(message)
        return ServeRequest(
            conversation_id=self.conversation_id,
            tenant_id=self.tenant_id,
            user_id=self.user_id,
            space_id=self.space_id,
            messages=messages,
            stream=self.stream,
            metadata=self.metadata,
        )

    @property
    def task_id(self) -> str:
        """本次请求关联的任务标识；未关联任务时为空串。

        远端委派批次据此定位承载批次快照的影子任务（Feat-Func-004b §5.1）。
        取自 `metadata`，不是本对象的字段——见 `TASK_ID_META_KEY` 的说明。
        """
        value = self.metadata.get(self.TASK_ID_META_KEY, "")
        return str(value) if value else ""

    @property
    def sub_task_path(self) -> tuple[str, ...]:
        """本节点的入站层级路径；未携带时为空元组。

        取自 `metadata`，与任务标识同构——它是协议侧带来的关联事实，
        不是「状态作用域」簇的字段（那一簇要整簇补齐，见 `TASK_ID_META_KEY` 的说明）。

        **取不到按首跳处理，不阻断**：路径缺失既可能是纯本版部署（无人写入），
        也可能确实是首跳。两者都不该让调用失败。
        """
        raw = self.metadata.get(self.SUB_TASK_PATH_META_KEY)
        if isinstance(raw, (list, tuple)):
            return tuple(str(p) for p in raw)
        return ()

    @property
    def request_body(self) -> dict:
        """入站原始请求体；未携带时为空映射。

        与 `sub_task_path` 同构：协议侧带来的关联事实，不是状态字段。取不到不阻断——
        纯本版部署里没有人写它，宿主 Agent 按空处理。
        """
        raw = self.metadata.get(self.REQUEST_BODY_META_KEY)
        return dict(raw) if isinstance(raw, dict) else {}

    @property
    def is_resume(self) -> bool:
        """是否续接请求（adapter 据此走框架原生续接路径）。"""
        return isinstance(self.metadata.get(self.RESUME_META_KEY), dict)

    @property
    def resume_keyed_results(self) -> dict:
        """批量回灌映射（远端委派批次结果）；空=非批次续接。"""
        r = self.metadata.get(self.RESUME_META_KEY)
        value = r.get("keyed_results") if isinstance(r, dict) else None
        return dict(value) if isinstance(value, dict) else {}

    @property
    def resume_pending_calls(self) -> dict:
        """本等待点上待决的端侧工具调用 `{调用标识: 工具名}`；空=不是端侧工具续接或未记录。"""
        r = self.metadata.get(self.RESUME_META_KEY)
        value = r.get("pending_calls") if isinstance(r, dict) else None
        return dict(value) if isinstance(value, dict) else {}

    @property
    def resume_permission_pending(self) -> dict:
        """本等待点上待决的护栏权限确认 `{调用标识: 中断种类}`（Feat-DFX-003b）。

        空映射 = 不是权限确认的续接、或入站层没记到。**不采信客户端同名键**：
        由入站层从存储里的 Task 中断元数据重建后经 `for_resume` 写进来。
        """
        r = self.metadata.get(self.RESUME_META_KEY)
        value = r.get("permission_pending") if isinstance(r, dict) else None
        return dict(value) if isinstance(value, dict) else {}

    @property
    def resume_confirmations(self) -> dict:
        """受理成功后的确认终局映射 `{调用标识: {approved, feedback, cancel}}`。

        编排器把它作为恢复输入的待决确认交给框架（§4.6.5）；不受理时为空。
        """
        r = self.metadata.get(self.RESUME_META_KEY)
        value = r.get("confirmations") if isinstance(r, dict) else None
        return {str(k): dict(v) for k, v in value.items()} if isinstance(value, dict) else {}

    @property
    def resume_user_supplement(self) -> str:
        r = self.metadata.get(self.RESUME_META_KEY)
        return str(r.get("user_supplement", "")) if isinstance(r, dict) else ""

    @property
    def resume_recovery_point_id(self) -> str:
        r = self.metadata.get(self.RESUME_META_KEY)
        return str(r.get("recovery_point_id", "")) if isinstance(r, dict) else ""

    @property
    def remote_tool_inputs(self) -> dict[str, str]:
        """本轮的定向续轮输入（委托关联键 → 输入文本，保持定向片段首次出现的顺序）；没有时为空映射。

        返回副本：本类冻结，返回原映射会让调用方改一下就污染请求对象。
        """
        raw = self.metadata.get(self.REMOTE_TOOL_INPUTS_META_KEY)
        if not isinstance(raw, dict):
            return {}
        return {str(key): str(value) for key, value in raw.items()}

    @classmethod
    def of_text(
        cls,
        text: str,
        *,
        conversation_id: str = "",
        tenant_id: str = "",
        user_id: str = "",
        space_id: str = "",
        stream: bool = False,
        metadata: dict[str, Any] | None = None,
    ) -> "ServeRequest":
        """单条文本输入 → ServeRequest（messages 归一为 [{role:user, content:text}]）。"""
        return cls(
            conversation_id=conversation_id,
            tenant_id=tenant_id,
            user_id=user_id,
            space_id=space_id,
            messages=[{"role": "user", "content": text}] if text else [],
            stream=stream,
            metadata=dict(metadata) if metadata else {},
        )

    @classmethod
    def of_parts(
        cls,
        text: str,
        parts: Sequence[MessagePart],
        *,
        conversation_id: str = "",
        tenant_id: str = "",
        user_id: str = "",
        space_id: str = "",
        stream: bool = False,
        metadata: dict[str, Any] | None = None,
        text_parts_are_content: bool = True,
    ) -> "ServeRequest":
        """文本 + 完整 Part 集合 → ServeRequest（FEAT-036 R-RT-1／R-RT-2）。

        `text` 是本轮的主输入文本（多个文本片段已由调用方按协议库的语义拼好），`parts` 是
        **保序的**完整片段集合（`CL-a185fca14c7a`「必须完整保留每个 Part 的顺序和内容」）。

        **退化为 `of_text`**：没有任何片段，或 `text_parts_are_content=False`（A2A 入口）且不带
        `NON_TEXT_KINDS` 片段时，直接交给 `of_text`，纯文本请求的 `messages[0]` 键集恰为
        `{"role","content"}`，连 `parts` 键都不出现（`CL-4d738197e7e7` 纯文本兼容，判据 §4.3）。
        判的是有没有非文本片段，不是有没有片段：纯文本调用在 wire 上本来就带一个 text Part。

        **`text_parts_are_content` 缺省为真**：自定义 REST 入口的文本片段来自主查询以外的表单
        字段，不是 `text` 的另一种写法，退化会把它们整份丢掉；上游 `CustomRestA2ABridge` 同样把
        TextPart 原样交进消息。缺省取真，宿主照接入指南自写、在 `build_context` 里直接调本方法的
        REST 通道才不丢字段。A2A 入口显式传假：那里的文本片段就是 `text` 本身的另一种写法。
        代价是 A2A 纯文本调用的 `last_user_parts()` 返回空列表、文本只在 `last_user_query()` 里：
        纯文本形状零变化是 MUST（`CL-4d738197e7e7`），Part 集合的保序完整（`CL-a185fca14c7a`）
        落在携带了非文本 Part 的请求上。

        **`content` 恒为字符串，无文本时写空串而不是 `None`**：选择器要求 `content is not None`，
        写 `None` 会让纯文件请求（只有 raw／url／data）整条被跳过、表现得像一次空请求。
        agent-core 执行路径上没有对空 `query` 的硬拒绝；runtime 既不替业务 Agent 合成 `query`
        （合成即是替业务方臆造意图），也不因此拒绝请求（FEAT 没给 runtime 这个权力）。
        沿革见台账 NAR-0645。
        """
        part_list = list(parts or [])
        if not part_list or (
            not text_parts_are_content and not any(part.kind in NON_TEXT_KINDS for part in part_list)
        ):
            return cls.of_text(
                text,
                conversation_id=conversation_id,
                tenant_id=tenant_id,
                user_id=user_id,
                space_id=space_id,
                stream=stream,
                metadata=metadata,
            )
        message: dict[str, Any] = {
            "role": "user",
            "content": text or "",
            cls.MESSAGE_PARTS_KEY: part_list,
        }
        return cls(
            conversation_id=conversation_id,
            tenant_id=tenant_id,
            user_id=user_id,
            space_id=space_id,
            messages=[message],
            stream=stream,
            metadata=dict(metadata) if metadata else {},
        )


def _deep_copy_mapping(value: object) -> object:
    """构造期深拷贝 `remote_response_metadata`（Feat-Func-001b §2.3.2）。

    **只拷容器层、标量按引用**：值是 JSON 形态的嵌套映射（叶子只许标量，产出端已过
    `validate_response_metadata`），没有需要 `copy.deepcopy` 全力的用户对象；标量本就
    不可变，按引用即安全。拷贝的是「构造方还握着的容器」，不是值的类型系统。

    **递归遍历，与上游同形**（DP-5）：不带人为层数上限。超出解释器承载时在入口转成
    `ResponseMetadataRuleViolation`，按提供者缺陷通路显式失败——不静默丢元数据，
    也不让 `RecursionError` 逸出成内部错误。

    语义与递归版逐字相同，**刻意不共用 `response_metadata_plain_copy`**：
    - 这里**不做环检测**（输入已过校验与 plain-copy，无环）；
    - **不保留别名**（对同一源引用逐处各复制一份，构造期隔离正是要这个）；
    - 元组归一为 `list`（plain-copy 保持 `tuple`，两者契约不同）。
    """
    try:
        return _deep_copy_recursive(value)
    except RecursionError as _too_deep:
        from agent_runtime.domain.result import ResponseMetadataRuleViolation

        raise ResponseMetadataRuleViolation(
            "响应元数据超出可处理深度：无法深拷贝"
        ) from _too_deep


def _deep_copy_recursive(value: object) -> object:
    if isinstance(value, Mapping):
        return {key: _deep_copy_recursive(item) for key, item in value.items()}
    if isinstance(value, (list, tuple)):
        return [_deep_copy_recursive(item) for item in value]
    return value
