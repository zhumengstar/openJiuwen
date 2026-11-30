# coding: utf-8

"""端侧工具的**请求级轨**（`CL-653e3ecd9129`／`CL-156d64d312ce`）。

## 为什么不是把工具装进能力管理器

权威两条明文：

- `CL-653e3ecd9129`（MUST）：视图须绑定到**当前服务端 Task 的执行上下文**
- `CL-156d64d312ce`：runtime **不把它注册为平台全局工具、服务端工具目录、Skill Hub、
  MCP 或 agent-middleware 工具**

`agent.ability_manager` 是进程内、跨请求共享的工具目录——装进去同时违反这两条。
后果不是抽象的：同名端侧工具的第二个并发请求会因「与服务端工具重名」被拒，
而那个「服务端工具」正是第一个请求刚装进去的；一次合法调用被判成冲突。

## 形态取自上游

`agent-solution@common` 的 `ClientToolRail`：注册轨（`:176` `registerRail`）→
每次回调先按会话标识过滤（`:98`／`:121` 调 `:289-298` 的 `belongsToCurrentRequest`）→
`beforeModelCall` 把工具面并进本次调用入参（`:114-116` `inputs.setTools(merged)`）→
注销（`:394` `unregisterRail`）。**全程不碰 `AbilityManager`。**

框架侧接口与它同构，逐项对应：

| 上游 | 框架侧 |
|---|---|
| `registerRail` / `unregisterRail` | `AgentCallbackManager.register_rail` / `unregister_rail` |
| `beforeModelCall(ctx)` | `AgentRail.before_model_call(ctx)` |
| `inputs.setTools(merged)` | `ModelCallInputs.tools` |
| `ctx.getSession().getSessionId()` | `AgentCallbackContext.session.get_session_id()` |

## 归属校验是承重的那一道

只做「注册-注销」不够：注册期间任何并发请求触发的回调都会进到本轨的方法里。
不校验归属，A 请求的工具面就会出现在 B 的模型调用入参中——**而单请求判据永远
看不见这条**，它只在两个请求的在途窗口重叠时才现形。
"""
from __future__ import annotations

import json
import logging
import math
import re
from collections.abc import Mapping
from typing import Any, Union

from agent_runtime.domain.client_tool_view import (
    ClientToolView,
    ToolNameConflict,
    merge_tool_faces,
)
from agent_runtime.domain.interrupt_anchor import (
    CLIENT_TOOL_ARGUMENTS_FIELD,
    CLIENT_TOOL_INTERRUPT_KIND,
    INTERRUPT_KIND_FIELD,
    is_blank_text,
)

#: 端侧工具中断请求的说明文字前缀，逐字取自上游 `ClientToolRail.resolveInterrupt`
#: （`"Client tool invocation required: " + toolName`）。它是等待点交互项的 `message`，
#: 两侧客户端读到的是同一句话。
_CLIENT_TOOL_MESSAGE = "Client tool invocation required: "

#: 待决调用标识命中而工具名对不上时的失败文案，逐字取自上游 `ClientToolRail.beforeToolCall`
#: （`IllegalArgumentException("Pending client tool identity mismatch")`）。上游 A2A 执行件把异常原文
#: 放进失败状态消息，两侧客户端据同一句话认出这类失败；哪个调用、登记的与实际的工具名只进日志。
PENDING_IDENTITY_MISMATCH = "Pending client tool identity mismatch"

#: 模型给端侧工具的参数不是 JSON 对象时的工具错误原文，逐字取自上游 `ClientToolRail.parseArguments`
#: （`IllegalArgumentException("Client tool arguments must be a JSON object")`）。上游在
#: `resolveInterrupt` 里解析参数、抛出即不挂起；框架把它当作这次工具调用的执行错误，以
#: `"Ability execution error: " + 原文` 的工具回复交回模型，Agent 接着推理。
CLIENT_TOOL_ARGUMENTS_NOT_AN_OBJECT = "Client tool arguments must be a JSON object"


def _reject_non_finite(literal: str) -> float:
    """`json.loads` 的 `parse_constant`：NaN、Infinity、-Infinity 一律拒收（上游 Jackson 默认同样拒收）。"""
    raise ValueError(f"非有限数字面量 {literal} 不是合法 JSON")


def _finite_float(literal: str) -> float:
    """`json.loads` 的 `parse_float`：指数溢出（如 `1e999`）解析成无穷时拒收。

    与 NaN 字面量同一后果：交互项带上非有限数，协议库序列化状态消息失败，任务永久卡死。
    """
    value = float(literal)
    if math.isinf(value):
        raise ValueError(f"数字 {literal} 超出双精度范围")
    return value


def _float_safe_int(literal: str) -> int:
    """`json.loads` 的 `parse_int`：转不成双精度的超大整数拒收——交互项经协议库写成 protobuf
    `Value.number_value`（双精度），转不过去时抛 `OverflowError`，请求落 -32603 且拿不到等待点。"""
    value = int(literal)
    try:
        float(value)
    except OverflowError as exc:
        raise ValueError(f"整数 {literal[:20]}… 超出双精度范围") from exc
    return value


def _set_tool_msg(inputs: Any, call_id: str, content: Any) -> None:
    """把工具回复写进模型上下文。

    **延迟导入，且全模块只此一处**：宿主框架是可选依赖，模块导入期要求它在场会让
    没装框架的宿主连导入本模块都失败；而在两个回调里各导一次同一个名字，
    上游 CodeCheck 判重复导入。两条约束叠起来只剩这一种写法。
    """
    from openjiuwen.core.foundation.llm.schema.message import ToolMessage  # noqa: PLC0415

    inputs.tool_msg = ToolMessage(tool_call_id=call_id, content=content)


_logger = logging.getLogger(__name__)


class _ResumeMismatch(ValueError):
    """续接请求无法对应到本次 pending 调用。

    涵盖权威 `CL-f449320a4aa3` 点名的几类：重复 continuation、错关联 continuation、
    恢复上下文缺失。**与「本轮不是续接」必须分开**：后者该挂起等客户端，
    前者该拒绝——对它挂起会让客户端收到同一个请求并再次提交，形成循环。
    """


class _IdentityMismatch(_ResumeMismatch):
    """待决调用标识命中而工具名对不上（上游 `Pending client tool identity mismatch`）。

    与其余几类拒绝分开，只为让失败状态消息带上上游那句原文（见 `before_tool_call`）。
    """


def _pending_map(pending: Union[str, Mapping[str, str], None]) -> Mapping[str, str]:
    """待决集合的两种来源归成一种：`{调用标识: 工具名}`。

    - **映射**：入站层从存储里的 Task 找回的待决集合（同轮可有多个，工具名已知）
    - **单个锚点**：待决集合没被记录时（旧版本写入的 Task、非端侧工具的等待点）的退化形态——
      锚点即唯一的待决标识，工具名未知记空串，身份校验随之跳过。沿革见台账 NAR-0216。
    """
    if isinstance(pending, str):
        return {pending: ""} if pending else {}
    return pending or {}


def _submitted_result(
    ctx: Any, call_id: str, pending: Union[str, Mapping[str, str], None]
) -> Any:
    """取本次调用已提交的客户端结果。

    参数 pending：本等待点上待决的调用，`{调用标识: 工具名}`；传单个锚点字符串时
        视作只有它一个待决（见 `_pending_map`）。

    **按下面的次序判别，前三步各自可能直接给出结论**：

    1. **本轮是不是一次续接** —— 看 `_resume_user_input` 键在不在。
       不在 → 返回 `None`，调用方走投影挂起。
    2. **载荷里有没有按本次 `call_id` 交回的值** —— 有 → 返回该值。
    3. **本次调用是不是本等待点上的待决调用**（`pending`）—— 不是 → 这是续接轮里
       新产生的调用，还没被投影过，返回 `None`，调用方走投影。
    4. **是待决调用、却没按标识取到值**，按载荷形态分三种：
       - 载荷是按调用标识分发的映射、但没有本次那一项 → 重复提交或错关联，
         抛 `_ResumeMismatch`，调用方拒绝；
       - 载荷是空的裸值 → 声称续接却什么都没交回，同样抛 `_ResumeMismatch`；
       - 载荷是非空的裸值 → 客户端对**唯一的**待决调用交回的不定向文本，
         它就是本次调用的结果，原样返回。

    **「是不是续接」与「取不取得到」不能合成一问，否则会漏掉错关联**：
    早先的信号是「有没有带锚点」（`raw_inputs` 非空而 `user_inputs` 为空），
    于是「`user_inputs` 非空但不含本次标识」
    这一支落到了「本轮不是续接」里——**客户端提交结果 → 收到同一个请求 → 再提交 → 成环**。
    最容易触发它的是**重复提交**：客户端重发一次已消费过的 continuation，
    本轮 `user_inputs` 里已没有该标识。

    权威 `CL-f449320a4aa3` 把这些逐条点名：「重复 continuation、错关联 continuation、
    终态 Task continuation 或恢复上下文缺失必须被拒绝或映射为标准错误，
    不得隐式创建新 Task。」

    两种载荷形态都认，与框架 `_get_user_input` 一致：`InteractiveInput`（读
    `.user_inputs`）与普通字典。
    """
    raw = getattr(ctx, "extra", None)
    if not isinstance(raw, dict) or "_resume_user_input" not in raw:
        # 第一问否：本轮不是续接。
        return None

    payload = raw.get("_resume_user_input")
    inputs_map = getattr(payload, "user_inputs", payload)
    if isinstance(inputs_map, dict) and call_id in inputs_map:
        return inputs_map[call_id]

    # 第二问否。再看第三问：本次标识在不在本等待点的**待决集合**里。
    #
    # **不在 → 这是续接轮里新产生的调用**，还没被投影过，自然取不到值。权威
    # `CL-c5ddbb41fd92` 允许续接轮「再次请求客户端工具」，拒绝它会让多轮端侧工具协作
    # 在第二轮就断，故返回 `None` 让调用方走投影。上游同一判据：
    # `ClientToolRail.resolveInterrupt` 对不在 `pendingCallsById` 里的调用一律投影。
    #
    # **判据是集合成员，不是「等于唯一的锚点」**：同轮多个待决调用时，锚点只是其中
    # 最后一个的标识。按锚点判会把前面的待决调用当成新调用再投影一次——
    # 客户端刚交了它的结果又收到同一个请求，成环。
    #
    # 框架自己的模型可作对照：`harness/rails/interrupt/interrupt_base.py` 的
    # `_get_user_input` 取不到匹配时返回 `None` 而不抛，并把这种情形定义为「first time」。
    # 沿革见台账 NAR-0217。
    if call_id not in _pending_map(pending):
        return None

    # 是待决调用却没从映射里取到值，按载荷形态分两种，不能合并成一种处理。
    #
    # **(a) 载荷带了按调用标识分发的映射，而本次调用不在其中**：客户端说了
    # 要续接哪一次，却没交回这一次的结果 → 重复提交或错关联 → 拒绝。
    # 权威 `CL-b950b9d6f5bc` 要求校验「提交结果与 pending 调用集合的对应关系」。
    # 判据：`test_a_resume_without_a_recovery_anchor_is_rejected_not_reprojected`。
    #
    # **(b) 载荷是裸值**：客户端对**唯一的**待决调用交回一段不定向的文本。
    # `AgentCoreHandler._build_resume_inputs` 对不定向续接回 `{"query": <文本>}`，
    # 框架把该文本原样放进 `ctx.extra["_resume_user_input"]`；上游对单个待决的不定向
    # 续接同样只传纯文本（其特性说明「单 pending：一个普通 TextPart 可以省略
    # `metadata.toolCallId`」）。此时**待决集合只有这一项，它本身就指明了文本属于
    # 哪一次调用**，对应关系已经成立，裸值就是这次调用的结果。多个待决时不会走到
    # 这一支：入站层交来不定向的裸值而待决不止一个，出站适配件在恢复框架执行之前
    # 已经拒绝（`check_result_targets`，上游 `ClientToolRail.convertTargetedResults`）。
    # 按调用标识定向交回时载荷是 `InteractiveInput`，走的是上面的映射命中一支。
    #
    # 两种合并成拒绝的后果：框架承接工具中断时 `inner_id = outer_id = tc.id`，锚点恒等于
    # 调用标识，而载荷恒为裸文本，于是每一次合法续接都被判非法、转
    # `request_force_finish({"status": "failed"})`，端侧工具只有去程、没有回程。
    # 沿革见台账 NAR-0218。
    if isinstance(inputs_map, dict):
        raise _ResumeMismatch(
            f"续接请求无法对应到本次工具调用（{call_id}）——"
            "本请求带了按调用标识分发的结果映射，却没有本次调用的那一项："
            "可能是重复提交或错关联"
        )
    if not inputs_map:
        # **裸值但是空的 → 什么都没交回，仍然拒绝。** 判据
        # `test_a_resume_key_present_with_empty_payload_is_still_a_resume` 钉的就是
        # 这一支（权威 `FEAT-009:97`），且它是变异验证逼出来的——不留这个分支，
        # 「键在而值为空」这一维就没有判据覆盖了。
        raise _ResumeMismatch(
            f"续接请求无法对应到本次工具调用（{call_id}）——"
            "本请求声称续接该调用，交回的却是空载荷"
        )
    return inputs_map


class ClientToolRail:
    """一次请求的端侧工具轨。

    持有本次调用的会话标识与工具视图两个值，**不持有任何跨请求状态**：轨对象
    本身随请求栈存活，注销后即可回收。
    """

    #: 回调执行优先级。**框架按数值大的先跑**——`openjiuwen/core/runner/callback/framework.py`
    #: 的注册排序是 `sort(key=lambda x: x.priority, reverse=True)`。
    #: 取 70 与上游同值（`ClientToolRail` 构造末尾 `setPriority(70)`）。沿革见台账 NAR-0219。
    priority: int = 70

    def __init__(
        self,
        conversation_id: str,
        view: ClientToolView,
        resume_anchor: str = "",
        pending_calls: Mapping[str, str] | None = None,
        wait_kinds: Mapping[str, str] | None = None,
    ) -> None:
        self._conversation_id = conversation_id
        self._view = view
        # **挂在别的等待机制上的调用**（Feat-DFX-003b T90）：本等待点上种类已知、又不是端侧工具的
        # 待决项（典型是权限确认 `tool_permission_ask`）。`wait_kinds` 是入站层从存储里的 Task
        # 解析出的 `{调用标识: 中断种类}`（`ServeRequest.resume_permission_pending`，全种类）。
        #
        # 这些调用的恢复输入**不是交给本轨的**：确认终局与端侧工具结果走同一个按调用标识定向的
        # `InteractiveInput`，同一个调用标识上本轨读到的是确认终局。照上游框架
        # `InterruptRailSupport.userInput`（agent-core-java）：调用挂起在别的 Rail 上，本 Rail 读到的
        # 恢复输入为空，于是走「首次调用」——投影给客户端。Python 框架没有这层按 Rail 定向，
        # 在本轨按待决种类补上。种类为空的项（旧版写入、无种类标记）不排除，仍按锚点退化形态处理。
        self._foreign_waits = frozenset(
            call_id for call_id, kind in (wait_kinds or {}).items()
            if kind and kind != CLIENT_TOOL_INTERRUPT_KIND
        )
        # **本等待点上待决的调用**，`{调用标识: 工具名}`——上游 `ClientToolRail` 的
        # `pendingCallsById`，同样从原 Task 的中断元数据解析出来。
        #
        # 两个来源，取前者，前者缺才退化到后者：
        #
        # - `pending_calls`：入站层从存储里的 Task 找回的待决集合，落在
        #   `ServeRequest.resume_pending_calls`。**同轮多个待决调用靠它逐个对号**
        # - `resume_anchor`：入站层从 Task 中断键找回的续跑锚点（`recovery_point_of`），
        #   落在 `ServeRequest.resume_recovery_point_id`。待决集合没被记录时（更早写入、
        #   中断键里只有锚点的 Task）它是唯一的待决标识
        #
        # 两者**都在请求边界上就可得**。**为什么不是轨自持的集合**：轨是请求级的，
        # `stream_query` 每次新建一条；续接是一次新请求、新轨，自持集合必然是空的——
        # 用它判重复提交，生产路径上永远判不出来。判据曾因手工摆状态而全绿，
        # 那是生产中不存在的形态。
        self._pending: dict[str, str] = dict(pending_calls or _pending_map(resume_anchor))

    def _belongs_to_current_request(self, ctx: Any) -> bool:
        """回调是否属于本轨对应的那一次请求。

        对齐上游 `ClientToolRail.belongsToCurrentRequest`：取回调上下文的会话标识
        与本轨的会话标识比对。

        **无会话标识一律判否**——认它等于放弃归属这一维，那样任何一个拿不到会话的
        回调都会被本轨改写工具面。上游同样先判 `ctx.getSession() == null` 即返回 false。
        """
        session = getattr(ctx, "session", None)
        if session is None:
            return False
        # **会话标识是方法不是属性**：框架侧 `openjiuwen/core/session/agent.py`
        # 的 `Session.get_session_id()` 才是取值入口。按属性取不到值，归属校验恒判否，
        # 工具面在真实运行时就不会并进去。
        # 属性形态仍作兜底：宿主可能传进只有属性的替代实现。沿革见台账 NAR-0220。
        getter = getattr(session, "get_session_id", None)
        sid = getter() if callable(getter) else getattr(session, "session_id", None)
        if not sid:
            return False
        if sid == self._conversation_id:
            return True
        # **派生子会话也算本次请求**：深度型智能体会把会话派生成
        # `<conversationId>_<序号>`，只做全等比对会让这类部署下的工具面全部落空。
        # 形态照上游 `ClientToolRail` 的 `derivedSessionPattern`
        # （`Pattern.compile("^" + quote(conversationId) + "_[0-9]+$")`）。
        return bool(re.fullmatch(re.escape(self._conversation_id) + r"_[0-9]+", sid))

    async def before_model_call(self, ctx: Any) -> None:
        """把本次调用的客户端工具面并进模型调用入参。

        **服务端工具在前、客户端追加在后**——次序由领域层的 `merge_tool_faces`
        统一决定（规则落领域层，适配层只负责取值与写回）。次序不是排版：
        模型选工具受列表次序影响，把调用方声明的工具插到前面等于让一次调用
        改变部署方工具的相对优先级。
        """
        if self._view.is_empty() or not self._belongs_to_current_request(ctx):
            return

        inputs = getattr(ctx, "inputs", None)
        if inputs is None or not hasattr(inputs, "tools"):
            return

        current = list(inputs.tools or [])
        server_names = tuple(getattr(t, "name", t) for t in current)
        try:
            merged_names = merge_tool_faces(server_names, self._view)
        except ToolNameConflict as exc:
            # **冲突时整份不合并，入参保持原样**。
            #
            # 不抛出：框架的回调分发**吞掉回调里的异常**（回调抛出后
            # `AgentCallbackManager.execute` 记录并继续，调用方收不到）。抛一个没人接的
            # 异常，效果等同于什么都没做，却会让读代码的人以为这次调用被拒了。
            #
            # 安全目标由「不合并」达成：服务端工具不会被同名的客户端声明顶掉，
            # 模型这一轮就是看不到端侧工具。诊断留在日志里，运维据它知道
            # 客户端声明了一个撞车的名字。沿革见台账 NAR-0221。
            _logger.error("端侧工具面与本次调用的服务端工具重名，本轮不合并：%s", exc)
            return

        # 已在入参里的原样保留（框架构造的工具对象）；本轨新增的以**标准工具卡片**
        # 追加——卡片带名字、描述与入参面，模型据它决定调不调、怎么传参。
        # 追加名字字符串是不够的：模型拿不到描述与入参结构，这个工具等于没声明。
        #
        # **卡片的执行体永远不会被调用**：同一条轨的 `before_tool_call` 在框架真去
        # 执行之前就把调用拦下、转成对客户端的投影。复用替身构造而不是另造一份声明，
        # 是为了让「声明什么」与「投影什么」出自同一处——两处各写一份必然漂移。
        from agent_runtime.adapters.outbound.agentcore.client_tool import (  # noqa: PLC0415
            build_client_tool,
        )

        # **先整份算完、再一次写回**：冲突由上面的 `merge_tool_faces` 抛出，此处只可能
        # 因构造失败而中断。边算边往 `inputs.tools` 里追加时，中途失败会留下一份
        # 既不是部署方装的、也不是调用方声明的半合并工具面，而没有任何一处会报错。
        appended = []
        for name in merged_names[len(current):]:
            spec = self._view.get(name)
            stand_in = build_client_tool(
                name,
                description=spec.description if spec else "",
                input_schema=dict(spec.parameters) if spec and spec.parameters else None,
            )
            # **并进入参的是 `ToolInfo` 不是 `ToolCard`**：框架的消费面读 `.type`／
            # `.function`，那是 `ToolInfo` 的字段面；`ToolCard` 没有它们，但自带
            # `tool_info()` 转换——**框架提供这个方法本身就说明两者不能互换**。
            # 放卡片进去的后果是任何携带端侧工具的调用在模型调用那一步抛
            # `AttributeError`，整条请求失败。
            appended.append(stand_in.card.tool_info())
        inputs.tools = current + appended

    async def before_tool_call(self, ctx: Any) -> None:
        """模型选中端侧工具时**拦下它，投影给客户端**，把回来的结果作为工具结果。

        对齐上游 `ClientToolRail.beforeToolCall`（`:119-142`）：先按会话归属过滤、
        判入参形态，取调用标识与工具名；既不是待决调用、也不是本次视图里的工具就直接放行
        （那是别人的调用，拦下它会让那个工具永远调不通）；命中则校验标识与身份——
        待决调用取客户端交回的那一份作工具结果，新调用转投影。

        **短路真实执行靠置 `ctx.extra["_skip_tool"]`**：框架先 `ctx.extra.pop("_skip_tool")`，
        取到真值才返回已填的 `tool_result`；只填结果不置开关，框架照常执行并覆盖它。这正是 `CL-267d37b669fb`（runtime 不直接访问客户端本地工具）
        在调用这一侧的落地形态——服务端根本没有这个工具的执行体。

        **异常分类照样是工具结果**（`CL-3f973a8c79a7`）：拒绝、超时、不可用等由
        `ClientToolOutcome` 归一为带分类前缀的文本交回，不抛出、不置任务失败——
        抛出会把「客户端说这事干不了」变成「服务端故障」，两者在 Task 状态上是不同的终态。
        """
        if (self._view.is_empty() and not self._pending) or not self._belongs_to_current_request(ctx):
            return
        extra = getattr(ctx, "extra", None)
        if isinstance(extra, dict) and extra.get("_skip_tool"):
            # **先跑的 Rail 已经替这次调用定了结果**（拒绝、取消）：本轨不再介入。照上游框架
            # `InterruptRailSupport.evaluate` 的第一句（`_skip_tool` 已置即返回）。权限 Rail 优先级
            # 高于本轨，用户在确认处拒绝之后，本轨若照常投影，客户端会被要求执行一个用户刚拒绝的工具。
            return

        inputs = getattr(ctx, "inputs", None)
        if inputs is None:
            # 与 `before_model_call` 同法：入参缺失时本轨不介入。
            # **显式守卫而非靠下一句的空名兜底**——两者语义相同，但只有显式的这句
            # 能让类型检查器知道后面几处对 `inputs` 的写入是安全的。
            return
        tool_name = getattr(inputs, "tool_name", "") or ""
        tool_call = getattr(inputs, "tool_call", None)
        call_id = getattr(tool_call, "id", "") or ""
        # **待决调用不看工具视图**：续接轮里框架会把上一轮挂起的调用重新执行一遍，
        # 客户端这一轮可能不再声明工具面——上游 `ClientToolRail.beforeToolCall` 的
        # `isPendingCall` 同样独立于 `isNewVisibleCall`。只看视图的话，那次调用会落进
        # 框架的常规执行路径，而服务端根本没有它的执行体。
        pending_name = self._pending.get(call_id) if call_id else None
        # **工具名为空的待决项不算「认得出的待决调用」**：那是只有锚点、没有待决集合时的
        # 退化形态（`_pending_map`），锚点可能指向任何一种等待——部署方审批轨挂起的服务端
        # 工具、框架的问用户工具，都会留下一个锚点。上游的待决集合只从端侧工具中断项解析
        # （`parsePending`），工具名恒非空，`beforeToolCall` 只在「是待决调用或是可见的端侧
        # 工具」时才接手。按「锚点命中」接手时，客户端续接若重发工具面，别的等待点上那次
        # 调用就被本轨拦下：服务端工具不执行、模型收到的工具回复是用户的原话，其他轨的决定
        # 被覆盖。锚点退化形态只在调用的工具就在本次工具面里时才接手——那正是旧版端侧工具
        # 等待点能续接的唯一方式（续接时重发工具面）。沿革见台账 NAR-0222。
        if not pending_name and (not tool_name or self._view.get(tool_name) is None):
            # 既不是待决调用、也不是本轨可见的工具——放行。**不是错误**：同一个 Agent 上
            # 同时挂着部署方装的服务端工具，它们的调用与本轨无关。
            return

        if not call_id:
            raise ValueError(
                f"端侧工具调用缺调用标识（工具 {tool_name}）——"
                "标识是结果回填的唯一依据，缺了它客户端交回的结果无从对应到任何一次调用"
            )
        called_name = getattr(tool_call, "name", "") or ""
        if called_name and called_name != tool_name:
            raise ValueError(
                f"端侧工具调用身份不一致：调用记的是 {called_name}、入参声明的是 {tool_name}——"
                "放行会让一个工具的产出被当作另一个工具的答案交回执行链路"
            )

        # ── 续接轮：客户端已把结果交回来，取它、不再投影（`CL-4c243bf7817d`／`:37`）──
        #
        # 键名取自框架 `core/single_agent/interrupt/state.py` 的 `RESUME_USER_INPUT_KEY`，
        # 框架按 `tool_call_id` 对号（`harness/rails/interrupt/interrupt_base.py`
        # 的 `_get_user_input`，支持 `InteractiveInput` 与 dict 两种形态）。
        #
        # **不读它的后果**：同一个工具请求被再投影一次，客户端刚做完又被要求做一遍，
        # Task 永远推进不下去——本能力就只有去程、没有回程。
        #
        # **必须按标识对号**：同一轮里可能有多个在途调用，取第一个值会把 A 的结果
        # 当成 B 的答案交回执行链路，那比不实现续接更坏——它静默给出错误答案。
        from openjiuwen.core.runner.callback.errors import AbortError  # noqa: PLC0415

        from agent_runtime.domain.client_tool import (  # noqa: PLC0415
            ClientToolOutcome,
            ClientToolRequest,
        )

        try:
            if pending_name and pending_name != tool_name:
                # **待决标识命中而工具名对不上 → 拒绝**（上游 `ClientToolRail.beforeToolCall`
                # 的 `Pending client tool identity mismatch`）。放行会让客户端为 A 工具
                # 交回的结果被当作 B 工具的答案交回执行链路。工具名未知（锚点退化形态）
                # 时不校验——那时没有可比的依据。
                _logger.warning(
                    "待决调用 %s 登记的工具是 %s，续接时执行的却是 %s",
                    call_id, pending_name, tool_name,
                )
                raise _IdentityMismatch(PENDING_IDENTITY_MISMATCH)
            # 挂在别的等待机制上的调用（权限确认等）：同一调用标识上的恢复输入是交给那边的，
            # 本轨按「首次调用」处理、投影给客户端，不把它当客户端交回的工具结果（T90）。
            submitted = (
                None if call_id in self._foreign_waits
                else _submitted_result(ctx, call_id, self._pending)
            )
        except _ResumeMismatch as exc:
            # **拒绝表达成「终止循环并带回失败结果」，不是抛异常**（`CL-f449320a4aa3`）。
            #
            # 抛异常到不了对外面：框架的回调分发捕获 `AbortError` 后
            # `raise e.cause` 剥掉外壳，而 `ability_manager` 只特判
            # `ToolInterruptException`，其余异常一律转成
            # `Ability execution error: …` 的工具错误消息**喂回模型**——
            # Agent 循环继续、Task 多半推进为 COMPLETED，
            # 对外表现是「非法请求被当成一次正常对话」。
            #
            # 框架给了正确的表达方式：`rail/base.py` 的 `request_force_finish(result)`
            # ——「terminate and return *result* immediately」，
            # 且在 before 钩子里调用时被装饰的方法体直接跳过。
            #
            # **挂起同样不行**：挂起等于重投，客户端会进入循环。
            _logger.warning(
                "端侧工具 %s 的续接请求无法对应到本次调用，已终止本轮：%s",
                tool_name, exc,
            )
            # **入口在 `ctx` 上而不是轨自身**：框架把 `request_force_finish`
            # 定义在 `AgentCallbackContext`（`rail/base.py` 的 `request_force_finish`），
            # 也就是传进钩子的这个上下文。
            finish: dict[str, Any] = {
                "status": "failed",
                "error": f"端侧工具 {tool_name} 的续接请求无法对应到本次调用",
                "reason": str(exc),
            }
            if isinstance(exc, _IdentityMismatch):
                # **失败文案照上游**：框架把强制结束结果里的 `output` 作终答正文、`result_type`
                # 作结果类别写出（`ReActAgent` 写终态流的那一段），类别不是 `answer` 即落失败终态。
                # 不带这两项时正文为空，客户端只见失败、不见原因。沿革见台账 NAR-0223。
                finish.update(output=str(exc), result_type="error")
            ctx.request_force_finish(finish)
            return
        if submitted is not None:
            # **变量名不叫 `parsed`**：本方法后段已有一个 `parsed` 承载
            # 工具参数的 JSON 解析结果、且会被赋 `None`，同名会让类型检查
            # 按首次赋值定型后在那里冲突。
            submitted_outcome = ClientToolOutcome.from_raw(submitted)
            if submitted_outcome.raw_status:
                # 可观测埋点（`CL-9bb3e58896b9` 七项事实里的「结果接收」）：对外仍按
                # 执行失败归一、前缀是 `[failed]`，故这条日志是唯一能回答
                # 「客户端当时发的是什么分类」的痕迹。
                _logger.warning(
                    "端侧工具 %s 的短路回填结果分类不在闭集内，已按执行失败归一：原值前 80 字符 %r",
                    tool_name, submitted_outcome.raw_status[:80],
                )
            outcome = submitted_outcome.as_tool_result()
            # 回填形态照框架的 `_skip_tool`：一次填齐三样，缺一样都不生效。
            inputs.tool_result = outcome
            _set_tool_msg(inputs, call_id, outcome)
            extra = getattr(ctx, "extra", None)
            if extra is not None:
                extra["_skip_tool"] = True
            return

        # **参数是 JSON 文本不是字典**：框架的 `ToolCall.arguments` 类型为 `str`，
        # `ToolCallInputs.tool_args` 承的就是它。只按字典判时真实运行时一律落到 `{}`，
        # 投影发给客户端的参数恒为空，客户端拿不到该用什么参数调工具。
        #
        # **不是 JSON 对象就不挂起，照上游报工具错误**（`ClientToolRail.parseArguments`）：
        # 没给参数或只有空白（照 Java `isBlank`，`is_blank_text`）→ 空对象；
        # 解析不了、解析出 JSON null、数组或标量 → 拒绝。权威详设 FEAT-009 §2.3.4
        # （Task 等待投影）：等待点只承诺投影合法的 JSON 对象，不可解析或非对象的参数沿用
        # 框架的标准工具错误。沿革见台账 NAR-0224。
        args = getattr(inputs, "tool_args", None)
        if isinstance(args, str):
            try:
                # NaN、Infinity、-Infinity 字面量不是合法 JSON：Python 默认照收成浮点，写进交互项后协议库
                # 序列化状态消息失败，任务永久卡在要求输入且读不出；上游 Jackson 默认拒收，按不是 JSON
                # 对象报工具错误。这里同样拒收；指数溢出成无穷的数（1e999）与转不成双精度的超大整数
                # 后果相同，一并拒收（`_finite_float`、`_float_safe_int`）。
                parsed = (
                    json.loads(
                        args,
                        parse_constant=_reject_non_finite,
                        parse_float=_finite_float,
                        parse_int=_float_safe_int,
                    )
                    if not is_blank_text(args) else {}
                )
            except (TypeError, ValueError, RecursionError):
                # 嵌套极深的参数串抛 RecursionError：上游 Jackson 超出嵌套上限抛 `StreamConstraintsException`
                # （`JsonProcessingException` 的子类），`parseArguments` 同样报「不是 JSON 对象」。
                parsed = None
            args = parsed
        elif args is None:
            args = {}
        if not isinstance(args, dict):
            # **包进 `AbortError` 才传得出回调层**（下文挂起处同一条理由）：框架剥壳后抛出原文，
            # `ability_manager` 把非中断异常写成 `Ability execution error: …` 的工具回复交回模型，
            # 与上游框架 `AbilityManager` 对轨抛出的异常同一处置。
            _logger.warning("端侧工具 %s 的参数不是 JSON 对象，按工具错误交回模型：调用 %s", tool_name, call_id)
            raise AbortError(
                f"端侧工具 {tool_name} 的参数不是 JSON 对象",
                cause=ValueError(CLIENT_TOOL_ARGUMENTS_NOT_AN_OBJECT),
            )
        request = ClientToolRequest(
            tool_name=tool_name,
            args=dict(args),
            call_id=call_id,
        )
        # **显式取出再判空，而不是挂 type: ignore**：上文虽已确认 `inputs` 非空
        # （`tool_name` 是从它取的），但类型检查器看不到那层窄化。挂忽略注释会把
        # 「这里我知道非空」与「这里将来可能真的为空」混成同一种沉默。
        session = getattr(ctx, "session", None)
        if session is None or inputs is None:
            return
        # **`interact` 不返回结果，它抛异常挂起**（框架 `session/agent.py` 的 `interact`
        # 调 `wait_user_inputs`：先看有没有已提交的结果，没有就 `raise AgentInterrupt`
        # 并落检查点）。首次调用拿不到值、以异常挂起，续接时才直接返回已提交的结果。
        #
        # **挂起要抛 `ToolInterruptException`，两层原因缺一不可**：
        #
        # 其一，回调框架的 `trigger` 只放行 `AbortError`
        # （`runner/callback/framework.py` 的 `except AbortError: ... raise e.cause`），
        # 其余一律 `except Exception` 吞掉并记日志——所以要包进 `AbortError` 才传得出回调层。
        #
        # 其二，传出去之后 `ability_manager.py` 的结果归并段**只特判
        # `ToolInterruptException` 这一个子类**：命中才算中断，父类 `AgentInterrupt`
        # 落到下面的 `error_msg = f"Ability execution error: ..."`。
        # `ToolInterruptException` 是 `AgentInterrupt` 的子类，**框架特意收窄到子类**。
        #
        # 只做其一的净效果是「不挂起、报执行错误」——与什么都没做一样。沿革见台账 NAR-0225。
        from openjiuwen.core.single_agent.interrupt.exception import (  # noqa: PLC0415
            ToolInterruptException,
        )
        from openjiuwen.core.single_agent.interrupt.response import (  # noqa: PLC0415
            InterruptRequest,
        )

        try:
            raw = await session.interact(request.to_projection())
        except ToolInterruptException:
            # 已经是框架认的中断类型，原样上抛——包一层反而要靠 `cause` 还原。
            raise
        except Exception as exc:  # noqa: BLE001  挂起与失败都要转成框架认的中断
            interrupt = ToolInterruptException(
                InterruptRequest(
                    message=_CLIENT_TOOL_MESSAGE + tool_name,
                    # **`metadata` 就是上游中断请求的 `context` 段**，内容照上游
                    # `ClientToolRail.resolveInterrupt` 逐键写：类别标记与已解析的调用参数。
                    # 调用标识与工具名不写在这里——框架从工具调用上取（`from_tool_call`），
                    # 与上游 `ToolCallInterruptRequest.fromToolCall` 相同。
                    #
                    # **类别标记是承重的**：框架承接任何工具中断后产出的载荷都带调用标识
                    # 与工具名，入站层只凭这个标记认出「这是等客户端交回工具结果的调用」，
                    # 进而把同一轮的多个待决调用合成一个等待点、记下待决集合。
                    # **参数同样承重**：它进交互项的 `context.arguments`，客户端据它执行工具。
                    metadata={
                        INTERRUPT_KIND_FIELD: CLIENT_TOOL_INTERRUPT_KIND,
                        CLIENT_TOOL_ARGUMENTS_FIELD: dict(request.args),
                    },
                ),
                tool_call=tool_call,
            )
            raise AbortError(
                f"端侧工具 {tool_name} 等待客户端结果", cause=interrupt
            ) from exc

        # 走到这里说明是**续接**：客户端已提交结果，`interact` 直接返回它。
        resumed = ClientToolOutcome.from_raw(raw)
        if resumed.raw_status:
            # 同上：闭集之外的分类在此留痕，对外归一形态不变。
            _logger.warning(
                "端侧工具 %s 的续接结果分类不在闭集内，已按执行失败归一：原值前 80 字符 %r",
                tool_name, resumed.raw_status[:80],
            )
        inputs.tool_result = resumed.as_tool_result()

        # **短路开关是 `ctx.extra["_skip_tool"]`，不是填 `tool_result`**：框架侧
        # `openjiuwen/core/single_agent/ability_manager.py` 的
        # `_railed_execute_single_tool_call` 先 `ctx.extra.pop("_skip_tool")`，
        # 取到真值才 `return ctx.inputs.tool_result`；否则照常走真实执行并用其结果覆盖。
        #
        # 只填 `tool_result` 的后果不是「没生效」而是更坏：**投影已经发给客户端、
        # 用户已经做完了工具**，服务端却又执行了一遍并用自己的结果盖掉——客户端做了功、
        # 用户等了一轮，全被丢弃。且服务端根本没有这个工具的执行体，那一遍多半以失败告终。
        #
        # 这条与权威 `CL-267d37b669fb`（runtime 不直接访问客户端本地工具）直接相关：
        # 不置这个开关，服务端就在「尝试自己执行客户端工具」。
        # **短路返回的是两个值**：框架取到开关后
        # `return ctx.inputs.tool_result, ctx.inputs.tool_msg`。只填第一个，
        # 第二个是 `None`——**工具回复不进模型上下文**，模型看不到这次调用的结果，
        # 下一轮推理等于工具没被调用过。

        _set_tool_msg(inputs, call_id, inputs.tool_result)

        extra = getattr(ctx, "extra", None)
        if extra is not None:
            extra["_skip_tool"] = True

    def get_callbacks(self) -> dict:
        """向框架声明本轨挂哪些事件——**两个都要**。

        框架的 `register_rail` 按本方法的返回注册回调。少声明工具调用那一项，
        工具面会正常出现在模型入参里而调用永远不被拦截：**看得见但调不动**，
        且模型入参那组判据照样全绿。

        **本类不继承框架的轨基类**，而是自己提供框架会用到的成员：本方法、
        `callback_priority` 与 `priority`。继承要在模块顶层导入框架类型，那会让本模块
        不能裸导（既有纪律：框架绑定一律在函数体内导入，未装该框架的部署仍须能导入本模块）。
        鸭子类型的代价是框架每多用一个成员，这里就要跟着补一个：openjiuwen 0.1.19 起
        `register_rail` 对每个事件调 `callback_priority`，此前只读 `priority`。
        """
        from openjiuwen.core.single_agent.rail.base import AgentCallbackEvent  # noqa: PLC0415

        return {
            AgentCallbackEvent.BEFORE_MODEL_CALL: self.before_model_call,
            AgentCallbackEvent.BEFORE_TOOL_CALL: self.before_tool_call,
        }

    def callback_priority(self, event: object) -> int:
        """某个事件的回调排在链上哪一位：每个事件都取 `priority`。

        与框架基类 `AgentRail.callback_priority` 的默认语义相同。openjiuwen 0.1.19 起
        `register_rail` 按事件调本方法取优先级，缺这个成员时注册直接 `AttributeError`，
        请求以内部错误失败。
        """
        del event
        return self.priority
