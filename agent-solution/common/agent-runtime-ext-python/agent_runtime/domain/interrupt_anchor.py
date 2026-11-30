# coding: utf-8

"""续接锚点在状态消息元数据里的落位约定，以及同一中断键里的待决调用集合与结果定向规则。

后半部分（FEAT-009 同轮多个待决的端侧工具调用）见本模块下方分节的说明：端侧工具等待点
在同一个中断键里写上游形态的交互项，待决集合与锚点都从它读出，是同一份续接约定的延伸。

## 为什么它在领域层

这两个键是**入站与出站共享的一份约定**：入站把中断的续接锚点写进
Task 状态消息的 metadata（`adapters/inbound/a2a/chunk_mapper.py`），
出站的总线投影从同一处读出来交给调用方
（`adapters/outbound/bus/task_projector.py`，`CL-a3a2249a79cf` 要求等待输入投影
带可恢复上下文引用）。

先前它定义在入站那一侧，出站直接 import 过去——同层横向依赖门禁当场阻断：
**两侧耦合在一个谁也不拥有的约定上**。谁改了那一侧的键名，
另一侧读不到锚点而不报错，症状是「调用方拿不到续接引用」，
而两处代码各自看都正常。

约定下沉之后，两侧都向内依赖同一份，没有一条横向的边。

## 键名为什么是这两个

与对标实现同名——同一个客户端可能同时对接两侧实现，
键名不一致会让「锚点是否可见」这件事在两侧表现不同。
"""
from __future__ import annotations

import math
import unicodedata
from collections.abc import Iterable, Mapping, Sequence
from dataclasses import dataclass, field
from typing import Any

from agent_runtime.domain.message_part import MessagePart

# ── 照 Java 写法取文本与判空白（`String.isBlank`、`String.valueOf`）──────────────
#
# 上游对客户端报文里的字符串一律按 Java 语义判空白（`String.isBlank`），把非字符串的值按
# `String.valueOf` 转成文本（`ClientToolRail.stringValue`，元数据经 Gson 解析、数字是双精度）。
# 端侧工具工具面、待决集合与定向键、入站片段空白判定、自定义 REST 片段限额都照此，统一放在
# 这里，不各写一份：工具面模块本就依赖本模块，放在本模块不成环。沿革见台账 NAR-0646。

#: Java `Character.isWhitespace` 认的控制符；空格类（Zs、Zl、Zp）另判，其中三个不换行空格不算。
_JAVA_WHITESPACE_CONTROLS = frozenset("\t\n\u000b\f\r\u001c\u001d\u001e\u001f")
_JAVA_NON_BREAKING_SPACES = frozenset("\u00a0\u2007\u202f")


def is_blank_text(text: str) -> bool:
    """照 Java `String.isBlank`：空串或全由 `Character.isWhitespace` 为真的字符组成。

    **不用 `str.strip`**：它把不换行空格（U+00A0、U+2007、U+202F）与 U+0085 也当空白，
    Java 不算，只由这些字符组成的文本在上游不是空白。
    凡照上游 `isBlank` 判空白的地方都用这一条：等待状态正文、总线等待投影的提示、端侧工具
    待决项与工具面的标识和名字、续接片段的定向键、入站文本片段与 URL 的空白判定。
    沿革见台账 NAR-0647。
    """
    return all(
        ch in _JAVA_WHITESPACE_CONTROLS
        or (ch not in _JAVA_NON_BREAKING_SPACES and unicodedata.category(ch) in ("Zs", "Zl", "Zp"))
        for ch in text
    )


def string_value(raw: object) -> str:
    """照上游 `ClientToolRail.stringValue`：空值取空串，其余取 `String.valueOf`。

    上游经 Gson 解析请求元数据，数字一律是双精度，数组与对象是 Java 容器，`String.valueOf` 出的是
    Java 的写法（`5` 得 "5.0"、`true` 得 "true"、`["x", 1]` 得 "[x, 1.0]"、`{"k": 1}` 得 "{k=1.0}"），
    本侧照此转成文本受理（`java_text`）。一律归空串会把名字是数字的工具判空白拒收，
    而上游照常受理。沿革见台账 NAR-0648。
    """
    if raw is None:
        return ""
    return raw if isinstance(raw, str) else java_text(raw)


def java_text(value: object) -> str:
    """Gson 解析出的值经 `String.valueOf` 的文本：布尔小写，数字按 `Double.toString`，数组与对象按 Java 容器。"""
    if value is None:
        return "null"
    if isinstance(value, bool):
        return "true" if value else "false"
    if isinstance(value, (int, float)):
        return java_double(float(value))
    if isinstance(value, list):
        return "[" + ", ".join(java_text(v) for v in value) + "]"
    if isinstance(value, dict):
        return "{" + ", ".join(f"{k}={java_text(v)}" for k, v in value.items()) + "}"
    return str(value)


def java_double(value: float) -> str:
    """返回项目支持的 Java 17 `Double.toString` 文本，含负零与非有限值。

    独立以整数比值和舍入区间计算，不依赖外部 Java，也不用 Python 的最短表示。
    17 的旧窄整数溢出行为同样保留：取数学上更近的值也会改变任务、工具或远端 agent 标识。
    验证 oracle 为 OpenJDK 17.0.20+8，不由本实现生成期望。
    """
    if not math.isfinite(value):
        if math.isnan(value):
            return "NaN"
        return "Infinity" if value > 0 else "-Infinity"
    sign = "-" if math.copysign(1.0, value) < 0 else ""
    magnitude = abs(value)
    if magnitude == 0:
        return sign + "0.0"
    numerator, denominator = magnitude.as_integer_ratio()
    binary_exponent = math.frexp(magnitude)[1] - 1
    if denominator == 1 and binary_exponent <= 62:
        # 17 的整数路径按二进制间距决定十进制舍弃位，半值向上。
        discarded = max(0, len(str(1 << max(0, binary_exponent - 54))) - 1)
        quantum = 10 ** discarded
        integer = str((numerator + quantum // 2) // quantum * quantum)
        digits, exponent = integer.rstrip("0"), len(integer) - 1
    else:
        digits, exponent = _fraction_digits(magnitude, numerator, denominator, binary_exponent)
    if -3 <= exponent < 7:
        if exponent >= 0:
            whole = digits[:exponent + 1].ljust(exponent + 1, "0")
            fraction = digits[exponent + 1:]
        else:
            whole, fraction = "0", "0" * (-exponent - 1) + digits
        return f"{sign}{whole}.{fraction or '0'}"
    return f"{sign}{digits[0]}.{digits[1:] or '0'}E{exponent}"


def _fraction_digits(value: float, numerator: int, denominator: int, binary_exponent: int) -> tuple[str, int]:
    """在每个十进制精度上判断上下两个候选是否落在 Java 17 的舍入区间。

区间半径通常是半 ULP，二的整数次幂两侧都缩为四分之一 ULP。
指数的旧线性估计影响最小次正规数的两位取舍，故不能改为精确 log10。
所有比较以整数做；仅选初始指数时使用 binary64，与 17 相同。
"""
    mantissa = math.frexp(value)[0] * 2
    exponent = math.floor(
        (mantissa - 1.5) * 0.289529654 + 0.176091259 + binary_exponent * 0.301029995663981
    )
    radius_exponent = max(binary_exponent - 53, -1075)
    if numerator & (numerator - 1) == 0:
        radius_exponent -= 1
    radius_numerator = 1 << max(0, radius_exponent)
    radius_denominator = 1 << max(0, -radius_exponent)
    decimal_scale = 10 ** max(0, -exponent)
    scaled_value = numerator * decimal_scale * radius_denominator
    divisor = denominator * 10 ** max(0, exponent) * radius_denominator
    radius = radius_numerator * denominator * decimal_scale
    common_twos = min(_trailing_zeros(n) for n in (scaled_value, divisor, radius))
    scaled_value >>= common_twos
    divisor >>= common_twos
    radius >>= common_twos

    # Java 17 在能容纳值及十倍分母时选 32/64 位运算。这会使临界的
    # remainder + radius 溢出并拒绝向上舍入（例如 3.5302079177782963e25）。
    value_bits = (numerator >> _trailing_zeros(numerator)).bit_length() + _trailing_zeros(scaled_value)
    if exponent < 0:
        value_bits += (5 ** -exponent).bit_length()
    required_bits = max(value_bits, (10 * divisor).bit_length())
    width = 32 if required_bits < 32 else 64 if required_bits < 64 else 0
    precision = 1 if -3 <= exponent < 8 else 2
    while True:
        factor = 10 ** (precision - 1)
        coefficient, remainder = divmod(scaled_value * factor, divisor)
        remainder *= 10
        tolerance = radius * factor * 10
        difference = 2 * remainder - 10 * divisor
        below = remainder < tolerance
        above = remainder + tolerance >= 10 * divisor
        if width:
            tolerance = _signed(tolerance, width)
            below = remainder < tolerance if tolerance > 0 else True
            above = _signed(remainder + tolerance, width) > 10 * divisor if tolerance > 0 else True
            difference = _signed(difference, width)
        if below or above:
            round_up = difference > 0 or (difference == 0 and coefficient % 2)
            if above and (not below or round_up):
                coefficient += 1
            digits = str(coefficient)
            return digits.rstrip("0"), exponent - precision + len(digits)
        precision += 1


def _trailing_zeros(value: int) -> int:
    return (value & -value).bit_length() - 1


def _signed(value: int, width: int) -> int:
    half = 1 << (width - 1)
    return (value + half) % (half * 2) - half


#: 续接锚点在状态消息 metadata 里的键。
INTERRUPT_METADATA_KEY = "_interrupt"

#: 锚点对象内承载恢复点标识的字段名。
RECOVERY_POINT_FIELD = "recovery_point_id"


# ── 等待点上的待决调用集合与结果定向（FEAT-009「runtime 恢复校验」）────────────────
#
# 权威 `FEAT-009` 能力表「runtime 恢复校验」一行要求校验「提交结果与 **pending 调用集合**
# 的对应关系」，§5.3 要求「只补充 client-tool pending 集合与目标关联校验」。集合语义
# 与规则照上游：扩展实现 `agent-runtime-ext-java` 的 `ClientToolRail`（`parsePending`／
# `convertTargetedResults`）与核心实现的 `A2AProtocolAdapter`（`extractText`）。
#
# **为什么放在这里、不放在端侧工具的领域模块**：待决集合写在中断键里（单个待决时中断键
# 就是那个交互项，多个时是 `items`），定向结果写在续接消息的片段元数据里——两者都是**等待点的续接约定**，
# 入站写、入站读回、出站据它校验与对号，与本模块开头那两个键是同一类东西。上游同样把
# 片段定向放在入站的协议适配件里（它对远端委派批次与端侧工具通用），而工具请求与结果的
# 表示（`client_tool.py`）只属框架适配层，入站层不认。
# 本段只放**规则**，协议承载（状态消息元数据、消息片段元数据）由入站适配层取值后交进来。

#: 中断项的类别标记值——上游 `ClientToolRail` 的 `CLIENT_TOOL_KIND`。
CLIENT_TOOL_INTERRUPT_KIND = "client_tool"

#: 类别标记所在的键。上游写在中断项的 `context` 段；本框架的中断请求没有 `context`
#: 字段，轨把同名键写进中断请求的 `metadata`，入站写中断项时再放回 `context` 段。
INTERRUPT_KIND_FIELD = "_interrupt_kind"

#: 待决调用项在中断元数据里的字段名，与上游 `_interrupt.items[]` 及其成员键同名——
#: 同一个客户端可能同时对接两侧实现，键名不一致会让「待决集合是否可读」在两侧表现不同。
PENDING_ITEMS_FIELD = "items"
PENDING_ITEM_CALL_ID_FIELD = "toolCallId"
PENDING_ITEM_TOOL_NAME_FIELD = "toolName"
PENDING_ITEM_CONTEXT_FIELD = "context"

#: 交互项（上游称 interaction）其余几个键与取值，逐字取自上游核心实现
#: `JiuwenCoreAgentHandler` 的 `toInterruptData`／`extractInteractionData`／`normalizeInterrupts`：
#: 类别常量 `INTERACTION_TYPE`、框架流输出序号、框架原始交互载荷、给人读的说明文字。
INTERACTION_TYPE_FIELD = "type"
INTERACTION_TYPE = "__interaction__"
INTERACTION_INDEX_FIELD = "index"
INTERACTION_PAYLOAD_FIELD = "payload"
INTERACTION_MESSAGE_FIELD = "message"

#: 同一轮多个交互项时外层信封的说明文字，上游 `normalizeInterrupts` 的原文。
INTERACTION_BATCH_MESSAGE = "interaction batch"
#: 远端成员等输入的公开中断外层的状态键与取值（上游 `RemoteInvocationBatchMapper.publicInterrupt`）。
REMOTE_INPUT_STATE_FIELD = "state"
REMOTE_INPUT_STATE = "input_required"

#: 端侧工具交互项 `context` 段里承载调用参数（已解析的 JSON 对象）的键，
#: 上游 `ClientToolRail.resolveInterrupt` 写进中断请求 `context` 的同名键。
#: 本框架的中断请求没有 `context` 字段，轨把它与类别标记一起写进中断请求的 `metadata`。
CLIENT_TOOL_ARGUMENTS_FIELD = "arguments"

#: 续接消息里文本片段的**定向键**：片段元数据里带它，这段文本就是那一次调用的结果。
#: 与上游核心实现 `A2AProtocolAdapter.extractText` 读的键同名。
RESULT_TARGET_METADATA_KEY = "toolCallId"

#: 对不上号时的对外文案，逐字取自上游 `ClientToolRail.convertTargetedResults` 的异常文本
#: ——上游 A2A 执行件把这类异常的原文放进失败状态消息，两侧客户端据同一段文本认得出这类失败。
#: **整句就是全部文案，不追加明细**：上游两处抛出点用的都是这一句，缺了哪些、多了哪些只进日志。
RESULT_TARGET_MISMATCH = "Client tool result targets do not match pending calls"

#: 定向与不定向片段混用时的异常原文，逐字取自上游 `A2AProtocolAdapter.extractText`
#: （`IllegalArgumentException("REMOTE_TOOL_INPUT_TARGET_MIXED")`）。上游协议库把它包进
#: 对外的内部错误正文，客户端据这段文本认出这类拒绝，故不另加说明文字。
RESULT_TARGET_MIXED = "REMOTE_TOOL_INPUT_TARGET_MIXED"

#: 同一个等待点上端侧工具交互项与其他类别的交互项（用户交互、远端委派）同时出现时的失败原因，
#: 逐字取自上游扩展实现 `ClientToolRail.parsePending`
#: （`IllegalArgumentException("Mixed interrupt kinds are not supported")`）。上游在**续接时**解析
#: 待决集合才抛出，A2A 执行件经 `failAndDrain` 把这段原文放进失败状态消息，两侧客户端据同一段
#: 文本认出这类失败；本侧同样在续接时由 `parse_pending_items` 抛出、入站执行器落失败终态。
MIXED_INTERRUPT_KINDS = "Mixed interrupt kinds are not supported"

#: 续接时端侧工具的定向结果与护栏权限确认的终局同时存在（Feat-DFX-003b §4.6.4/T89）：
#: 两者都经 `keyed_results` 回灌，无法逐条区分来源，合并放行会把一类当成另一类。
MIXED_PENDING_KINDS = "Mixed client tool results and permission confirmations are not supported"

#: 同一个等待点上两个端侧工具交互项的调用标识相同时的失败原因前缀，逐字取自上游扩展实现
#: `ClientToolRail.addPending`（`IllegalArgumentException("Duplicate pending toolCallId: " + toolCallId)`），
#: 后接那个重复的标识。上游写等待点时不去重：框架把一轮的工具中断按调用顺序收成列表
#: （agent-core `ReActAgent.collectToolInterrupts`），`JiuwenCoreAgentHandler.normalizeInterrupts`
#: 原样逐项写进批量信封；续接时解析待决集合才拒绝，A2A 执行件经 `failAndDrain` 把原文放进
#: 失败状态消息。本侧写出与拒绝的时机照此：写出不去重，续接时由 `parse_pending_items` 抛出。
DUPLICATE_PENDING_CALL_ID = "Duplicate pending toolCallId: "

#: 中断值带列表形态的 `items` 却一项都没有时的失败原因，逐字取自上游 `ClientToolRail.parsePending`
#: （`IllegalArgumentException("_interrupt.items must not be empty")`）。
PENDING_ITEMS_EMPTY = "_interrupt.items must not be empty"

#: 中断值在场却不是对象时的失败原因，逐字取自上游 `ClientToolRail.parsePending`
#: （`IllegalArgumentException("_interrupt must be an object")`）。经 A2A 续接时走不到这一支：
#: 上游 `A2AAgentExecutor.interruptFrom` 只把对象形态的存储值交下来，本侧
#: `chunk_mapper.pending_calls_from_task` 同样先滤掉；它只拦直接交进来的非对象值。
INTERRUPT_NOT_OBJECT = "_interrupt must be an object"

#: 调用标识或工具名为空白时的失败原因后缀，照上游 `ClientToolRail.requireText`
#: （`IllegalArgumentException(field + " must not be blank")`），前接字段名
#: （`toolCallId`／`toolName`，即 `PENDING_ITEM_CALL_ID_FIELD`／`PENDING_ITEM_TOOL_NAME_FIELD`）。
BLANK_FIELD_SUFFIX = " must not be blank"


class ResultTargetMixed(ValueError):
    """续接消息里一部分文本片段带了定向键、另一部分没带。

    上游同一情形报 `REMOTE_TOOL_INPUT_TARGET_MIXED`（`A2AProtocolAdapter.extractText`）：
    没带定向键的那段文本属于哪次调用无从判断，**猜一个等于把它当成某次调用的答案**。
    上游在执行器第一步抛出、协议库把它包成内部错误（`-32603`）并把任务收成失败；
    入站执行器照此抛内部错误（`executor.py` 的 `_execute`），业务处理器不启动。
    """


class ResultTargetMismatch(ValueError):
    """交回的结果与待决调用集合对不上：缺项、多出未知标识，或多个待决却交回一段不定向的文本。

    上游同一情形抛 `Client tool result targets do not match pending calls`
    （`ClientToolRail.convertTargetedResults`），发生在恢复框架执行**之前**——
    权威 `FEAT-009` 能力表「runtime 恢复校验」：非法请求必须在恢复 Agent/core 前被拒绝。

    **异常文本恒为上游原文**，它会原样进失败状态消息，客户端按整句比对识别这类失败；
    对不上号的明细放在 `detail`，只供日志用，不拼进原文。沿革见台账 NAR-0649。
    """

    def __init__(self, detail: str = "") -> None:
        super().__init__(RESULT_TARGET_MISMATCH)
        self.detail = detail


class PendingItemsMalformed(ValueError):
    """中断元数据里的待决调用项形态不合法（标识或工具名缺失、标识重复、类别混杂）。

    上游 `ClientToolRail.parsePending` 对这几种情形一律拒绝。待决项只由 runtime 自己写入，
    其中两种在正常路径上就会写出、续接时才被拒绝，与上游同一时机：同一轮端侧工具中断与
    其他中断混在一个等待点上，以及模型在同一轮给两次调用发出相同的调用标识（见
    `DUPLICATE_PENDING_CALL_ID`）。标识或工具名缺失只在存储里的 Task 被改坏时出现。
    一律按拒绝处理而不是猜。

    **异常文本恒为上游原文**（本模块 `MIXED_INTERRUPT_KINDS` 起的几个常量）：入站执行器把它
    原样放进失败状态消息，两侧客户端据同一段文本认出这类失败。
    """


@dataclass(frozen=True)
class PendingToolCall:
    """一次待决的端侧工具调用：调用实例标识 + 工具名，以及投影给客户端所需的其余几项。

    **标识与工具名承重，也只有这两项参与相等判断**：标识回答「结果回填到哪一次调用」，
    工具名用于续接时的身份校验——上游 `ClientToolRail.beforeToolCall` 在待决标识命中
    但工具名不一致时拒绝，否则一个工具的产出会被当作另一个工具的答案交回执行链路。

    其余四项只用于写出交互项（`to_item`），不构成这次调用的身份：
    `arguments` 是模型给这次调用的参数，`message` 是中断请求的说明文字，
    `index` 是框架流输出序号，`payload` 是框架原始交互载荷（已转成 JSON 原生值）。
    """

    tool_call_id: str
    tool_name: str
    arguments: Mapping[str, Any] = field(default_factory=dict, compare=False)
    message: str = field(default="", compare=False)
    index: int | None = field(default=None, compare=False)
    payload: object = field(default=None, compare=False)

    def to_item(self) -> dict[str, Any]:
        """编码为一个端侧工具交互项，形态照上游 `JiuwenCoreAgentHandler.toInterruptData`。

        键与取值逐项对位：`type` 恒为 `__interaction__`；`index` 与 `payload` 恒写
        （上游对这两项不判空）；`message` 有才写；`context` 为 `{_interrupt_kind, arguments}`，
        即上游 `ClientToolRail.resolveInterrupt` 写进中断请求的那一段；
        `toolCallId`／`toolName` 由框架从工具调用上提到顶层。
        """
        item: dict[str, Any] = {
            INTERACTION_TYPE_FIELD: INTERACTION_TYPE,
            INTERACTION_INDEX_FIELD: self.index,
            INTERACTION_PAYLOAD_FIELD: self.payload,
        }
        if self.message:
            item[INTERACTION_MESSAGE_FIELD] = self.message
        item[PENDING_ITEM_CONTEXT_FIELD] = {
            INTERRUPT_KIND_FIELD: CLIENT_TOOL_INTERRUPT_KIND,
            CLIENT_TOOL_ARGUMENTS_FIELD: dict(self.arguments),
        }
        item[PENDING_ITEM_CALL_ID_FIELD] = self.tool_call_id
        item[PENDING_ITEM_TOOL_NAME_FIELD] = self.tool_name
        return item


def interaction_batch(items: Sequence[Mapping[str, Any]]) -> dict[str, Any]:
    """同一个等待点上的交互项 → 中断键的值（上游 `JiuwenCoreAgentHandler.normalizeInterrupts`）。

    - 只有一个 → **交互项本身**，不包一层 `items`
    - 多于一个 → `{type: __interaction__, message: "interaction batch", items: [完整交互项]}`，
      顺序即中断产生的顺序

    上游把一轮的中断**不分类别**收齐后经这一个规则合成，端侧工具交互项与其他交互项
    （用户交互、部署方审批）走同一条；类别混杂的信封照样写出，到续接解析待决集合时才拒绝
    （`parse_pending_items`）。上游的等待状态消息直接把这个值放进中断键
    （`A2AAgentExecutor.statusMessage`），不另写锚点。
    """
    if not items:
        raise ValueError("等待点至少有一个交互项")
    if len(items) == 1:
        return dict(items[0])
    return {
        INTERACTION_TYPE_FIELD: INTERACTION_TYPE,
        INTERACTION_MESSAGE_FIELD: INTERACTION_BATCH_MESSAGE,
        PENDING_ITEMS_FIELD: [dict(item) for item in items],
    }


def client_tool_interrupt(calls: Sequence[PendingToolCall]) -> dict[str, Any]:
    """同一个等待点上的端侧工具调用 → 中断键的值：各调用的交互项经 `interaction_batch` 合成。

    续接不靠锚点，靠待决集合与调用标识（上游同样不写锚点）。
    """
    if not calls:
        raise ValueError("端侧工具等待点至少有一个待决调用")
    return interaction_batch([call.to_item() for call in calls])


def _is_client_tool_item(item: object) -> bool:
    """中断项是不是端侧工具项——按类别标记判，与上游 `isClientToolItem` 同一判据。"""
    if not isinstance(item, Mapping):
        return False
    context = item.get(PENDING_ITEM_CONTEXT_FIELD)
    return isinstance(context, Mapping) and context.get(INTERRUPT_KIND_FIELD) == CLIENT_TOOL_INTERRUPT_KIND


def parse_pending_items(items: object) -> dict[str, str]:
    """待决项列表 → 有序的 `{调用标识: 工具名}`（上游 `ClientToolRail.parsePending` 的列表形态）。

    规则与次序逐条照上游，异常文本都是上游原文（入站执行器把它原样放进失败状态消息）：

    - 列表为空 → 拒绝，`PENDING_ITEMS_EMPTY`
    - 一项都不是端侧工具项 → 空集合：那是别的等待（用户交互、远端委派），不归本特性
    - 混杂 → 拒绝，`MIXED_INTERRUPT_KINDS`
    - 全部是端侧工具项 → 逐项收进集合（`_add_pending`）：标识或工具名空白、标识重复 → 拒绝

    **只收列表**：上游在 `items` 是列表时才进这一支（`interrupt.get("items") instanceof List`），
    不是列表就落到「顶层是不是端侧工具项」，没有「必须是列表」这一条拒绝；本函数唯一的
    调用方 `pending_calls_of` 同样只在列表形态时调进来。传进非列表是调用方违约，抛
    `TypeError`，不作为对外的待决项拒绝。
    """
    if not isinstance(items, (list, tuple)):
        raise TypeError(f"parse_pending_items 只收列表，收到 {type(items).__name__}")
    if not items:
        raise PendingItemsMalformed(PENDING_ITEMS_EMPTY)
    flags = [_is_client_tool_item(item) for item in items]
    if not any(flags):
        return {}
    if not all(flags):
        raise PendingItemsMalformed(MIXED_INTERRUPT_KINDS)
    pending: dict[str, str] = {}
    for item in items:
        _add_pending(pending, item)
    return pending


def _add_pending(pending: dict[str, str], item: Mapping[Any, Any]) -> None:
    """把一个端侧工具项收进集合（上游 `ClientToolRail.addPending`）。

    次序与判定照上游：先判调用标识、再判工具名（两者都空白时报的是标识那一条），
    再判标识重复。**收进集合的是原值、不修剪**：上游 `requireText` 判空白后返回原值，
    带首尾空白的标识在上游就是那个带空白的键，修剪后会与客户端定向交回的键对不上。
    """
    call_id = _require_text(string_value(item.get(PENDING_ITEM_CALL_ID_FIELD)), PENDING_ITEM_CALL_ID_FIELD)
    tool_name = _require_text(string_value(item.get(PENDING_ITEM_TOOL_NAME_FIELD)), PENDING_ITEM_TOOL_NAME_FIELD)
    if call_id in pending:
        raise PendingItemsMalformed(f"{DUPLICATE_PENDING_CALL_ID}{call_id}")
    pending[call_id] = tool_name


def _require_text(value: str, field_name: str) -> str:
    """照上游 `ClientToolRail.requireText`：空白按 Java `String.isBlank`（`is_blank_text`）判，
    拒绝文案为字段名接 `BLANK_FIELD_SUFFIX`，不空白则原样返回。"""
    if is_blank_text(value):
        raise PendingItemsMalformed(f"{field_name}{BLANK_FIELD_SUFFIX}")
    return value


def pending_calls_of(interrupt: object) -> dict[str, str]:
    """中断键的值 → 有序的 `{调用标识: 工具名}`（上游 `ClientToolRail.parsePending`）。

    分支次序照上游，两种写出形态与旧版本写入的形态都认：

    - 带列表形态的 `items` → 按 `parse_pending_items` 的规则逐项取（多个待决；
      也包括旧版本写入的 `{recovery_point_id, items}`，单个待决时同样是一项的列表）
    - 否则顶层本身是端侧工具项 → 单元素集合（单个待决的交互项）
    - 否则 → 空集合：不是端侧工具的等待（只有锚点的等待点、用户交互、远端委派）

    缺席（None）→ 空集合；在场却不是映射 → 拒绝，`INTERRUPT_NOT_OBJECT`（上游同两支）。
    经 A2A 续接走不到后一支：入站层照上游 `A2AAgentExecutor.interruptFrom` 先把非对象的
    存储值当作缺席（`chunk_mapper.pending_calls_from_task`），端到端结果是照常续接。
    沿革见台账 NAR-0650。
    """
    if interrupt is None:
        return {}
    if not isinstance(interrupt, Mapping):
        raise PendingItemsMalformed(INTERRUPT_NOT_OBJECT)
    items = interrupt.get(PENDING_ITEMS_FIELD)
    if isinstance(items, (list, tuple)):
        return parse_pending_items(items)
    if not _is_client_tool_item(interrupt):
        return {}
    pending: dict[str, str] = {}
    _add_pending(pending, interrupt)
    return pending


def recovery_point_of(interrupt: object) -> str:
    """中断键的值 → 续跑锚点；没有返回空串。

    - 带 `recovery_point_id` → 取它（非端侧工具的等待点，以及旧版本写入的端侧工具等待点）
    - 端侧工具等待点不写这个键（上游没有），锚点由调用标识给出：单个待决取它自己的
      `toolCallId`，多个待决取最后一项的——框架承接工具中断时以工具调用标识作交互标识
      （agent-core `interrupt/handler.py` 的 `_handle_tool_interrupt_exception`：
      `inner_id = outer_id = tc.id`），故这与旧版本写进 `recovery_point_id` 的是同一个值

    形态不符一律返回空串、不抛出：锚点缺失可降级为非绑定续接，抛出会让整条续接失败。

    调用标识取文本与待决集合同一写法（`string_value`，上游 `stringValue`）：按
    `str(... or "")` 取时，标识为 `0` 的锚点读成空串、待决集合里却是那个标识，两者对不上。
    沿革见台账 NAR-0651。
    """
    if not isinstance(interrupt, Mapping):
        return ""
    anchor = interrupt.get(RECOVERY_POINT_FIELD)
    if anchor:
        return str(anchor)
    if _is_client_tool_item(interrupt):
        return string_value(interrupt.get(PENDING_ITEM_CALL_ID_FIELD))
    items = interrupt.get(PENDING_ITEMS_FIELD)
    if isinstance(items, (list, tuple)) and items and _is_client_tool_item(items[-1]):
        return string_value(items[-1].get(PENDING_ITEM_CALL_ID_FIELD))
    last = _last_mapping(items)
    if interrupt.get(REMOTE_INPUT_STATE_FIELD) == REMOTE_INPUT_STATE and last is not None:
        # 远端成员等输入的公开中断（上游 `RemoteInvocationBatchMapper.publicInterrupt`）不写锚点键：
        # 取最后一个等输入成员的调用标识，与旧版本逐成员暴露时写进 `recovery_point_id` 的
        # 是同一个值。
        # 续接找成员靠批次快照（`waiting_member`），锚点只让入口把下一条消息判成续接。
        # 沿革见台账 NAR-0652。
        return string_value(last.get(PENDING_ITEM_CALL_ID_FIELD))
    return ""


def _last_mapping(items: object) -> "Mapping[Any, Any] | None":
    """列表形态的 `items` 里最后一项，是映射才返回；空列表、不是列表或末项不是映射时为 None。"""
    if not isinstance(items, (list, tuple)) or not items:
        return None
    last = items[-1]
    return last if isinstance(last, Mapping) else None


def targeted_results(parts: Iterable[MessagePart]) -> dict[str, str]:
    """续接消息的文本片段 → `{调用标识: 结果文本}`（上游 `A2AProtocolAdapter.extractText`）。

    - 只看文本片段；片段元数据里带**字符串且不空白**的定向键的，按标识**原值**归组。
      空白照上游 `!toolCallId.isBlank()` 判（`is_blank_text`），不用 `str.strip`：只由不换行空格
      （U+00A0、U+2007、U+202F）或 U+0085 组成的键，上游算定向；按 `str.strip` 判会把它
      算不定向，单待决时当成那一次调用的结果放行、多待决时报成混用
    - **同一标识的多段按出现顺序拼接**——上游同样拼接，不当作重复提交
    - 一个片段都没带定向键 → 空映射：这是不定向的续接，交给单待决规则去判
    - 部分带、部分不带 → `ResultTargetMixed`

    沿革见台账 NAR-0653。
    """
    grouped: dict[str, list[str]] = {}
    every_targeted = True
    for part in parts:
        if not part.is_text:
            continue
        target = part.metadata.get(RESULT_TARGET_METADATA_KEY)
        if isinstance(target, str) and not is_blank_text(target):
            grouped.setdefault(target, []).append(part.text)
        else:
            every_targeted = False
    if grouped and not every_targeted:
        raise ResultTargetMixed(RESULT_TARGET_MIXED)
    return {call_id: "".join(texts) for call_id, texts in grouped.items()}


def check_result_targets(pending: Mapping[str, str], targets: Mapping[str, Any]) -> None:
    """校验交回的结果与待决调用集合一一对应（上游 `ClientToolRail.convertTargetedResults`）。

    - 没有待决集合 → 不校验（不是端侧工具续接）
    - 没有定向结果：单个待决 → 放行，那段文本就是它的结果；**多个待决 → 拒绝**，
      一段不定向的文本无从判断属于哪一次调用
    - 有定向结果：**标识集合必须与待决集合完全相等**——缺项（只交一部分）、
      多出未知标识，一律拒绝。上游扩展的特性说明原话「多 pending 必须一次提交完整结果集合」
    """
    if not pending:
        return
    if not targets:
        if len(pending) > 1:
            raise ResultTargetMismatch(
                f"有 {len(pending)} 个待决的端侧工具调用，续接却没有按调用标识定向提交结果"
            )
        return
    if set(targets) != set(pending):
        missing = sorted(set(pending) - set(targets))
        unknown = sorted(set(targets) - set(pending))
        raise ResultTargetMismatch(f"缺少 {missing or '无'}，未知 {unknown or '无'}")


# ---------------------------------------------------------------------------
# 护栏权限中断种类（Feat-DFX-003b §2.3.1）
# ---------------------------------------------------------------------------

#: 中断项 context._interrupt_kind 的取值，跨模块契约。
#: 放在领域层，让出站适配层与应用层都能引用而不互相导入。
INTERRUPT_KIND_TOOL_PERMISSION_ASK = "tool_permission_ask"


def permission_pending_of(interrupt: object) -> dict[str, str]:
    """中断键的值 → {toolCallId: context._interrupt_kind}。

    单个待决在顶层，同轮多个在 items 列表下。
    - 项不是映射或缺 toolCallId 则跳过
    - 项没有种类标记时种类取空串
    - 缺席或非映射返回空映射
    - 纯函数，不做类别混杂校验（端侧工具项与其它种类混杂由 pending_calls_of 拒绝）
    """
    if not isinstance(interrupt, Mapping):
        return {}
    items = interrupt.get("items")
    if items is not None and isinstance(items, list):
        pending: dict[str, str] = {}
        for item in items:
            if not isinstance(item, Mapping):
                continue
            call_id = item.get(PENDING_ITEM_CALL_ID_FIELD)
            if not isinstance(call_id, str) or not call_id:
                continue
            pending[call_id] = _kind_of(item)
        return pending
    # 单个待决在顶层。
    call_id = interrupt.get(PENDING_ITEM_CALL_ID_FIELD)
    if not isinstance(call_id, str) or not call_id:
        return {}
    return {call_id: _kind_of(interrupt)}


def _kind_of(item: Mapping) -> str:
    """中断项的种类标记：**在 `context` 段里**（`context._interrupt_kind`）。

    上游 `ClientToolRail` 与 `RemoteA2aInterruptRail` 都把标记写进中断项的 `context`
    （本框架侧对应轨的 `metadata`，`stream_adapter._interaction_item` 原样搬进 `context`）。
    只读项顶层时**种类恒为空串**——§4.6.2 第二条校验（"挂起的须是权限确认"）
    永远判不过，用户点了允许、系统当普通续接（判据 T87）。

    顶层仍认：旧写法留下的中断值（以及直接交进来的手工形态）把标记放在项上，
    两种都读，`context` 优先。非字符串一律当空串，让第二条校验能判出委托类、端侧工具类。
    沿革见台账 NAR-0654。
    """
    context = item.get(PENDING_ITEM_CONTEXT_FIELD)
    if isinstance(context, Mapping):
        kind = context.get(INTERRUPT_KIND_FIELD)
        if isinstance(kind, str) and kind:
            return kind
    kind = item.get(INTERRUPT_KIND_FIELD)
    return kind if isinstance(kind, str) else ""
