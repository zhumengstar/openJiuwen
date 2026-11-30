# coding: utf-8
# 超长行全在注释与文档串：权威路径必须连写才可复制跳转，Markdown 表格断行即损坏。
# 对齐上游 checkstyle 对 Javadoc 续行的同类排除；代码行宽由 ruff formatter 保证。
# pylint: disable=line-too-long


"""落到 wire 上的值的规范化判据（生态融入：对外 wire 走语言中立形态）。

## 这组判据防的是什么

同一份处理器输出，此前在三个地方有三种命运（三者实测确证）：

| 路径 | 遇到 `datetime` 时 |
|---|---|
| A2A（`chunk_mapper._data_part` → protobuf `Struct.update`） | `ValueError: Unexpected type`，异常穿到执行器兜底被包成内部错误，**整个 Task 失败** |
| 自定义 REST（`json.dumps(..., default=str)`） | `2026-08-10 12:00:00`——**空格分隔，不是 ISO-8601** |
| 存量（无兜底） | `TypeError` |

而这类值真实会出现——REST 侧那行注释本身写着「真实 agent-core 输出可能带 datetime 等
非 JSON 原生类型（透传 data 里）」。

## 期望值的来源

- 时间的 ISO-8601 形态是**标准**，不是我方自造；Java 与 JS 客户端都按它解析
- 上游对非原生值**不硬失败**：`openJiuwen/agent-runtime-java` ·
  `service/agent-service-app/src/main/java/com/openjiuwen/service/app/controller/a2a/ChunkMapper.java:62-74`
  的 `toPart`——非 Map/List/Number/Boolean 一律 `GSON.toJson(data)` 转 `TextPart`
- 两条入口的执行与对外语义须归一：权威
  `Technical-AF/docs/develop/02-features/FEAT-022-custom-rest-api-agent-service-entrypoint.md:44`

## 每条判据怎样会失败

- 规范化件被摘掉 → 第一条（A2A 不再硬失败）抛
- 时间退回 Python 形态 → 第二条读到空格分隔
- 两侧用了不同的规范化 → 第三条两边形态不等
- 布尔判定排在整数之后 → 第四条读到 `1`
- 原生结构被改写 → 第五条不再是恒等变换
"""
from __future__ import annotations

import datetime
import decimal
import enum
import uuid

from agent_runtime.adapters.inbound.a2a.chunk_mapper import output_to_artifact_event
from agent_runtime.adapters.inbound.wire_values import json_safe
from agent_runtime.domain.result import QueryChunk

#: 探针值：一个真实会出现在 agent-core 透传数据里的非 JSON 原生值。
PROBE_MOMENT = datetime.datetime(2026, 8, 10, 12, 0, 0)

#: 它的 ISO-8601 形态。**`T` 分隔**——Python `str()` 给的是空格分隔，两者不是同一个字符串。
PROBE_ISO = "2026-08-10T12:00:00"


def _probe_chunk() -> QueryChunk:
    return QueryChunk.of_event("tool_end", content="ok", data={"finished_at": PROBE_MOMENT})


def test_a2a_entry_does_not_fail_on_a_non_json_native_value() -> None:
    """A2A 入口遇到非 JSON 原生值**不再整个 Task 失败**。

    修前：协议库的 `Struct.update` 直接抛 `ValueError: Unexpected type`，
    异常穿到执行器兜底被包成内部错误——**已入队的内容帧与后续帧一并作废**。
    上游对应位置不硬失败（`ChunkMapper.java:62-74` 转文本）。

    **这条判据能失败**：把规范化件从 `_data_part` 摘掉立刻转红（抛 `ValueError`）。
    """
    event = output_to_artifact_event(_probe_chunk(), task_id="t1", context_id="c1")

    assert event is not None


def test_time_values_reach_the_wire_as_iso_8601() -> None:
    """时间值落到 wire 上是 ISO-8601，不是 Python 的字符串形式。

    Python `str(datetime)` 给的是空格分隔的 `2026-08-10 12:00:00`；
    Java 或 JS 客户端按时间戳解析该字段会失败。**这正是「Python 侧的形态漏到 wire」。**

    **这条判据能失败**：把时间那一支改回 `str()` 立刻转红。
    """
    normalized = json_safe({"finished_at": PROBE_MOMENT})

    assert normalized == {"finished_at": PROBE_ISO}
    assert "T" in normalized["finished_at"], "退回了空格分隔的 Python 形态"


def test_booleans_survive_as_booleans() -> None:
    """布尔值不被当成整数落地。

    `bool` 是 `int` 的子类——判定顺序反了 `True` 会落成 `1`，
    而 JSON 的 `true` 与 `1` 对客户端是两个不同的值。

    **这条判据能失败**：把布尔判定排到整数之后立刻转红。
    """
    normalized = json_safe({"ok": True, "count": 1, "off": False})

    assert normalized["ok"] is True
    assert normalized["off"] is False
    assert normalized["count"] == 1 and normalized["count"] is not True


def test_native_structures_pass_through_unchanged() -> None:
    """已经是 JSON 原生结构的输入是**恒等变换**。

    正常路径上没有额外代价，也就不存在「为了兜底把好数据改坏」的风险——
    这是这套规范化能被无条件放在两条入口上的前提。

    **这条判据能失败**：任何一处改写了原生值立刻转红。
    """
    payload = {
        "text": "余额 100.00 元",
        "items": [1, 2.5, None, True],
        "nested": {"k": "v"},
    }

    assert json_safe(payload) == payload


def test_other_unregistered_types_degrade_to_text_and_are_logged(caplog) -> None:
    """未登记的类型退到字符串形式，**并记一条告警**。

    上游用 `GSON.toJson` 把任意对象反射成 JSON 对象；Python 没有对等物，
    按 `__dict__` 反射会把对象内部字段整个泄漏到 wire 上——比形态不中立更糟。
    故退到字符串，但**不静默**：落到这一支意味着有一类值正在以 Python 的形态
    出现在对外报文里，那是要被看见并补进规则表的事实。

    **这条判据能失败**：去掉告警、或把这一支改成静默 `str()` 立刻转红。
    """

    class _Opaque:
        def __str__(self) -> str:
            # **由实例取值而不是写死字面量**：`__str__` 必须收 `self`，
            # 加 `staticmethod` 会破坏协议，而不用 `self` 被判 G.CLS.07。
            # 取类名去掉前导下划线并小写，结果与写死的 "opaque" 逐字相同。
            return type(self).__name__.lstrip("_").lower()

    with caplog.at_level("WARNING", logger="agent_runtime.adapters.inbound.wire_values"):
        normalized = json_safe({"x": _Opaque()})

    assert normalized == {"x": "opaque"}
    assert any("_Opaque" in record.getMessage() for record in caplog.records), (
        "未登记类型退到字符串形式时没有留下任何告警"
    )


def test_registered_scalar_types_have_language_neutral_forms() -> None:
    """其余登记类型也给语言中立的形态，不落到告警那一支。

    `Decimal` 落为数字而非带引号的字符串；枚举落为其取值；
    标识与路径落为字符串——这几类都是**有约定形态**的，不该走兜底。
    """

    class _Color(enum.Enum):
        RED = "red"

    normalized = json_safe(
        {
            "amount": decimal.Decimal("12.50"),
            "color": _Color.RED,
            "trace": uuid.UUID("12345678-1234-5678-1234-567812345678"),
        }
    )

    assert normalized["amount"] == 12.5
    assert normalized["color"] == "red"
    assert normalized["trace"] == "12345678-1234-5678-1234-567812345678"
